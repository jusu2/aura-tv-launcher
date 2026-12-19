#!/usr/bin/env python3
"""Read recent launcher frame timings and memory on a connected TV via adb."""
import argparse
import csv
import json
import math
import re
import subprocess
import sys
import time

from adb_target import target


def frame_durations(text):
    durations = []
    for block in text.split("---PROFILEDATA---")[1::2]:
        rows = [line.strip() for line in block.splitlines() if line.strip()]
        if not rows or "IntendedVsync" not in rows[0] or "FrameCompleted" not in rows[0]:
            continue
        for row in csv.DictReader(rows):
            try:
                if int(row["Flags"]) != 0:
                    continue
                duration = (int(row["FrameCompleted"]) - int(row["IntendedVsync"])) / 1_000_000.0
                if duration >= 0:
                    durations.append(duration)
            except (KeyError, ValueError, TypeError):
                continue
    return durations


def android_frame_summary(text):
    """Keep Android's jank classification separate from FrameCompleted threshold timings."""
    def match(pattern):
        found = re.search(pattern, text)
        return int(found.group(1)) if found else None
    return {"frames": match(r"Total frames rendered: (\d+)"),
            "janky_frames": match(r"Janky frames: (\d+)"),
            "p95_ms": match(r"95th percentile: (\d+)ms")}


def percentile(values, fraction):
    if not values:
        return None
    values = sorted(values)
    return values[max(0, math.ceil(fraction * len(values)) - 1)]


def summary(frames, budget):
    return {"frames": len(frames), "frame_budget_ms": budget,
            "p50_ms": percentile(frames, 0.50), "p95_ms": percentile(frames, 0.95),
            "p99_ms": percentile(frames, 0.99),
            "over_budget_percent": round(100 * sum(x > budget for x in frames) / len(frames), 2) if frames else None}


def shell(serial, command):
    result = subprocess.run(["adb", "-s", serial, "shell", command], capture_output=True, text=True)
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or "adb shell failed")
    return result.stdout


def process_cpu(stat):
    """Linux stat: comm may contain spaces or parentheses; fields start after its last ')'."""
    end = stat.rfind(")")
    if end < 0:
        raise ValueError("missing process name in /proc stat")
    fields = stat[end + 1:].split()
    return {"pid": int(stat.split("(", 1)[0]), "started": int(fields[19]),
            "ticks": int(fields[11]) + int(fields[12])}


def cpu_usage(before, after, seconds, ticks_per_second):
    if (before["pid"], before["started"]) != (after["pid"], after["started"]):
        raise ValueError("process restarted during CPU measurement")
    ticks = after["ticks"] - before["ticks"]
    if seconds <= 0 or ticks_per_second <= 0 or ticks < 0:
        raise ValueError("invalid CPU measurement interval")
    cpu_ms = ticks * 1000 / ticks_per_second
    return {"elapsed_seconds": round(seconds, 3), "cpu_ms": round(cpu_ms, 2),
            "one_core_percent": round(cpu_ms / (seconds * 10), 3),
            "note": "Process CPU only; 100% means one logical CPU. Media/system processes are separate."}


def sample_cpu(serial, package, seconds):
    pid = shell(serial, "pidof " + package).strip()
    if not pid.isdecimal():
        raise ValueError("expected one running package process")
    ticks_per_second = int(shell(serial, "getconf CLK_TCK").strip())
    command = "cat /proc/" + pid + "/stat"
    before = process_cpu(shell(serial, command))
    started = time.monotonic()
    time.sleep(seconds)
    after = process_cpu(shell(serial, command))
    return cpu_usage(before, after, time.monotonic() - started, ticks_per_second)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--package", default="com.gathin.tvhome")
    parser.add_argument("--frame-budget-ms", type=float, default=16.67, help="display frame budget, e.g. 20 for 50 Hz")
    parser.add_argument("--reset", action="store_true", help="reset frame counters before a new measurement")
    parser.add_argument("--launch", action="store_true", help="bring the launcher to the foreground and report its start time")
    parser.add_argument("--cpu-seconds", type=float, default=0, help="sample process CPU for 1 to 60 seconds before collecting frames/memory")
    args = parser.parse_args()
    if args.frame_budget_ms <= 0:
        parser.error("frame budget must be positive")
    if not (args.cpu_seconds == 0 or 1 <= args.cpu_seconds <= 60):
        parser.error("CPU sample must be 0 (off) or between 1 and 60 seconds")
    if not re.fullmatch(r"[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+", args.package):
        parser.error("invalid package name")
    try:
        serial = target()
        if args.reset:
            shell(serial, "dumpsys gfxinfo " + args.package + " reset")
        launch = shell(serial, "am start -W -n " + args.package + "/.MainActivity") if args.launch else None
        cpu = sample_cpu(serial, args.package, args.cpu_seconds) if args.cpu_seconds else None
        gfx = shell(serial, "dumpsys gfxinfo " + args.package + " framestats")
        memory = shell(serial, "dumpsys meminfo " + args.package)
        result = {"serial": serial, "package": args.package,
                  "recent_frames": summary(frame_durations(gfx), args.frame_budget_ms),
                  "android_frames": android_frame_summary(gfx),
                  "memory_report": memory.strip()}
        if launch is not None:
            result["launch_report"] = launch.strip()
        if cpu is not None:
            result["cpu"] = cpu
        print(json.dumps(result, ensure_ascii=False, indent=2))
        if not result["recent_frames"]["frames"]:
            print("No valid frames found; open the launcher and navigate before measuring.", file=sys.stderr)
    except (OSError, RuntimeError, ValueError, IndexError) as error:
        print(str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
