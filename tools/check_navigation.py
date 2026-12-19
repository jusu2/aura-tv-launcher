#!/usr/bin/env python3
"""Replay remote navigation on a chosen TV; assert focus/title restoration and save measured evidence.

This opens Home/settings and sends remote keys. Keep the remote idle during the run.
Does not change wallpaper, display mode, launcher settings or system services.
"""
import argparse
import json
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

from adb_target import target
from measure_perf import shell, process_cpu, cpu_usage, frame_durations, summary, android_frame_summary

PACKAGE = 'com.gathin.tvhome'


def ui(serial):
    shell(serial, 'uiautomator dump /sdcard/aura-navigation.xml')
    return ET.fromstring(shell(serial, 'cat /sdcard/aura-navigation.xml'))


def text_by_id(tree, name):
    return next((n.get('text', '') for n in tree.iter('node')
                 if n.get('resource-id') == PACKAGE + ':id/' + name), '')


def focused_card(tree):
    return next((n for n in tree.iter('node') if n.get('resource-id') == PACKAGE + ':id/card'
                 and n.get('focused') == 'true'), None)


def center(bounds):
    values = [int(x) for x in re.findall(r'-?\d+', bounds)]
    if len(values) != 4:
        raise ValueError('Invalid focus bounds: ' + bounds)
    left, top, right, bottom = values
    if right <= left or bottom <= top:
        raise ValueError('Focused item has no visible area')
    return ((left + right) / 2, (top + bottom) / 2)


def require_home(tree, expected_title=None, expected_center=None, expected_description=None):
    card = focused_card(tree)
    if card is None:
        raise AssertionError('Focus did not return to an application tile')
    actual = center(card.get('bounds', ''))
    if expected_description and card.get('content-desc') != expected_description:
        raise AssertionError('Focus returned to a different application')
    # Header/shelf measurement may shift the row slightly after activity recreation.
    if expected_center and (abs(actual[0] - expected_center[0]) > 4 or abs(actual[1] - expected_center[1]) > 16):
        raise AssertionError(f'Focus moved: {actual} != {expected_center}')
    if expected_title is not None and text_by_id(tree, 'heroName') != expected_title:
        raise AssertionError('Shelf title no longer matches the starting app after reversal')
    return actual



def require_no_shelf(tree):
    focused = next((n for n in tree.iter('node') if n.get('focused') == 'true'), None)
    if focused is None or focused.get('resource-id') == PACKAGE + ':id/card':
        raise AssertionError('Focus did not leave the application tiles')
    shelf_ids = {PACKAGE + ':id/' + name for name in ('heroName', 'heroMeta', 'heroDots')}
    if any(n.get('resource-id') in shelf_ids for n in tree.iter('node')):
        raise AssertionError('Application information remained visible without tile focus')


def run_sequence(serial, folder, name, commands, delay, budget):
    shell(serial, 'dumpsys gfxinfo ' + PACKAGE + ' reset')
    pid = shell(serial, 'pidof ' + PACKAGE).strip()
    if not pid.isdecimal():
        raise RuntimeError('Expected one running launcher process')
    command = 'cat /proc/' + pid + '/stat'
    hz = int(shell(serial, 'getconf CLK_TCK').strip())
    before = process_cpu(shell(serial, command))
    started = time.monotonic()
    for keys in commands:
        shell(serial, 'input keyevent ' + keys)
        time.sleep(delay)
    # Include the last transition's settling cost, not just key dispatch.
    time.sleep(.7)
    after = process_cpu(shell(serial, command))
    cpu = cpu_usage(before, after, time.monotonic() - started, hz)
    gfx = shell(serial, 'dumpsys gfxinfo ' + PACKAGE + ' framestats')
    memory = shell(serial, 'dumpsys meminfo ' + PACKAGE)
    folder.joinpath(name + '-gfx.txt').write_text(gfx)
    folder.joinpath(name + '-memory.txt').write_text(memory)
    frames = frame_durations(gfx)
    if not frames:
        raise AssertionError('No rendered frames recorded for ' + name)
    match = re.search(r'TOTAL PSS:\s+(\d+)', memory)
    return {'cpu': cpu, 'recent_frames': summary(frames, budget),
            'android_frames': android_frame_summary(gfx),
            'pss_kib': int(match.group(1)) if match else None}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--frame-budget-ms', type=float, default=33.33)
    args = parser.parse_args()
    if args.frame_budget_ms <= 0:
        parser.error('Frame budget must be positive')
    serial = target()
    args.output.mkdir(parents=True, exist_ok=True)
    report = {'serial': serial, 'scenarios': {}, 'checks': [], 'failures': [],
              'note': 'No screen recording. CPU is Aura only. Video content and system load can vary.'}
    try:
        report['build'] = shell(serial, 'dumpsys package ' + PACKAGE)
        report['display'] = shell(serial, 'dumpsys display')
        shell(serial, 'am start -a android.intent.action.MAIN -c android.intent.category.HOME -n ' + PACKAGE + '/.MainActivity')
        time.sleep(1)
        shell(serial, 'input keyevent 22 21')  # leave touch mode, then return to the first tile
        time.sleep(1)
        initial = ui(serial)
        args.output.joinpath('initial-ui.xml').write_text(ET.tostring(initial, encoding='unicode'))
        origin = require_home(initial)
        description = focused_card(initial).get('content-desc')
        title = text_by_id(initial, 'heroName')
        report['title_visible'] = bool(title)
        def check_home(name):
            try:
                snapshot = ui(serial)
                args.output.joinpath(name + '.xml').write_text(ET.tostring(snapshot, encoding='unicode'))
                require_home(snapshot, title, origin, description)
                report['checks'].append(name)
            except AssertionError as error:
                report['failures'].append(name + ': ' + str(error))

        # Leaving the Dock must hide all app-only content; returning must restore the same app.
        shell(serial, 'input keyevent 19')
        time.sleep(.4)
        header = ui(serial)
        args.output.joinpath('header-focus.xml').write_text(ET.tostring(header, encoding='unicode'))
        require_no_shelf(header)
        report['checks'].append('non_app_focus_hides_shelf')
        shell(serial, 'input keyevent 20')
        time.sleep(.6)
        check_home('header_return_restores_focus_and_title')

        # One isolated A -> B -> A also catches stale delayed callbacks hidden by a long replay.
        shell(serial, 'input keyevent 22 21')
        time.sleep(.7)
        check_home('single_reversal_preserves_focus_and_title')
        # A -> B -> A in one command exercises cancellation before the outgoing title fade completes.
        report['scenarios']['reversal'] = run_sequence(serial, args.output, 'reversal',
                ['22 21'] * 14, .18, args.frame_budget_ms)
        check_home('rapid_reversal_preserves_focus_and_title')
        # Dwell on the next row long enough to finish both the scroll and focus transition.
        report['scenarios']['cross_row'] = run_sequence(serial, args.output, 'cross-row',
                ['20', '19'] * 8, .4, args.frame_budget_ms)
        check_home('cross_row_returns_to_original_tile')
        shell(serial, 'am start -a ' + PACKAGE + '.action.LAUNCHER_SETTINGS -n ' + PACKAGE + '/.MainActivity')
        settings = ui(serial)
        if not text_by_id(settings, 'dockTransparencyChoice'):
            raise AssertionError('Launcher settings did not open')
        report['transparency'] = text_by_id(settings, 'dockTransparencyChoice')
        shell(serial, 'input keyevent 4')
        time.sleep(.8)
        check_home('settings_return_restores_focus_and_title')
        report['passed'] = not report['failures']
    except (AssertionError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        report['passed'] = False
        report['error'] = str(error)
        raise
    finally:
        args.output.joinpath('report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2))
        print(json.dumps({'passed': report.get('passed'), 'checks': report['checks'],
                          'scenarios': report['scenarios'], 'failures': report['failures']}, ensure_ascii=False, indent=2))

    if not report.get('passed'):
        raise SystemExit(1)


if __name__ == '__main__':
    main()
