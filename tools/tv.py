#!/usr/bin/env python3
"""Run a shell command, or newline-separated commands from stdin, on the TV."""
import sys
from adb_target import main

if __name__ == "__main__":
    if len(sys.argv) != 2:
        print("usage: tv.py COMMAND | tv.py --batch", file=sys.stderr)
        sys.exit(2)
    command = sys.stdin.read() if sys.argv[1] == "--batch" else sys.argv[1]
    sys.exit(main(["shell", command]))
