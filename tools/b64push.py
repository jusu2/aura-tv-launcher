#!/usr/bin/env python3
"""Upload a file to the TV with adb."""
import sys
from adb_target import main

if __name__ == "__main__":
    if len(sys.argv) != 3:
        print("usage: b64push.py LOCAL REMOTE", file=sys.stderr)
        sys.exit(2)
    sys.exit(main(["push", sys.argv[1], sys.argv[2]]))
