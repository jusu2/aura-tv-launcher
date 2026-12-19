"""Connect to the TV specified by TV_HOST using Android platform-tools."""
import os
import subprocess
import sys


def target():
    host = os.environ.get("TV_HOST", "").strip()
    if not host:
        raise RuntimeError("Set TV_HOST to the TV IP address or adb serial")
    serial = host + ":5555" if ":" not in host and "." in host and not host.endswith("._tcp") else host
    probe = subprocess.run(["adb", "-s", serial, "get-state"], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if probe.returncode != 0 or probe.stdout.strip() != "device":
        connected = subprocess.run(["adb", "connect", serial], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        if connected.returncode != 0:
            raise RuntimeError("Could not connect to TV: " + connected.stderr.strip())
        check = subprocess.run(["adb", "-s", serial, "get-state"], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        if check.returncode != 0 or check.stdout.strip() != "device":
            raise RuntimeError("TV is not available or adb authorization is pending: " + serial)
    return serial


def main(args):
    try:
        serial = target()
        return subprocess.call(["adb", "-s", serial] + args)
    except (OSError, RuntimeError) as error:
        print(str(error), file=sys.stderr)
        return 1
