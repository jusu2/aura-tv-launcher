#!/usr/bin/env python3
"""Verify every class and method rule in app/src/main/baseline-prof.txt matches compiled bytecode.

Prevents silent ART AOT profile rot after refactors, package moves, or Kotlin `internal` name mangling.
"""

from __future__ import annotations

import fnmatch
import os
import re
import subprocess
import sys
from pathlib import Path

CLASS_RE = re.compile(r"^[HSPL]*L([^;]+);$")
METHOD_RE = re.compile(r"^[HSPL]*L([^;]+);->([^(]+)\(([^)]*)\)(.+)$")
SIG_LINE_RE = re.compile(r"^\s*descriptor:\s*(\([^)]*\).+)$")
DECL_NAME_RE = re.compile(r"\s([A-Za-z0-9_$<>]+)\([^)]*\);?\s*$")


def parse_rule(line: str) -> tuple[str, str, str | None, str | None] | None:
    stripped = line.strip()
    if not stripped or stripped.startswith("#"):
        return None
    m = METHOD_RE.match(stripped)
    if m:
        return ("method", m.group(1), m.group(2), f"({m.group(3)}){m.group(4)}")
    c = CLASS_RE.match(stripped)
    if c:
        return ("class", c.group(1), None, None)
    raise ValueError(f"Unrecognized baseline-prof rule: {stripped}")


def parse_javap_methods(javap_output: str) -> list[tuple[str, str]]:
    """Extract (method_name, jvm_descriptor) pairs from `javap -s -p` output."""
    methods: list[tuple[str, str]] = []
    last_name: str | None = None
    for raw in javap_output.splitlines():
        sig = SIG_LINE_RE.match(raw)
        if sig and last_name is not None:
            methods.append((last_name, sig.group(1).strip()))
            last_name = None
            continue
        if "(" in raw and ")" in raw and not raw.strip().startswith("descriptor:"):
            decl = DECL_NAME_RE.search(raw)
            if decl:
                last_name = decl.group(1)
            else:
                last_name = None
    return methods


def method_matches(
    rule_name: str, rule_desc: str, actual_methods: list[tuple[str, str]]
) -> bool:
    for name, desc in actual_methods:
        if fnmatch.fnmatchcase(name, rule_name) and fnmatch.fnmatchcase(desc, rule_desc):
            return True
    return False


def verify_profile(profile_path: Path, classes_dir: Path, javap_bin: str = "javap") -> tuple[int, list[str]]:
    if not profile_path.is_file():
        return 0, [f"Profile not found: {profile_path}"]
    if not classes_dir.is_dir():
        return 0, [f"Compiled classes directory not found: {classes_dir}"]

    errors: list[str] = []
    cache: dict[str, list[tuple[str, str]]] = {}
    checked = 0

    for lineno, raw in enumerate(profile_path.read_text(encoding="utf-8").splitlines(), start=1):
        try:
            parsed = parse_rule(raw)
        except ValueError as exc:
            errors.append(f"L{lineno}: {exc}")
            continue
        if parsed is None:
            continue
        checked += 1
        kind, internal_cls, method_name, method_desc = parsed
        class_file = classes_dir / f"{internal_cls}.class"
        if not class_file.is_file():
            errors.append(f"L{lineno}: Missing class bytecode for L{internal_cls};")
            continue
        if kind == "class":
            continue

        assert method_name is not None and method_desc is not None
        if internal_cls not in cache:
            proc = subprocess.run(
                [javap_bin, "-s", "-p", str(class_file)],
                capture_output=True,
                text=True,
                check=False,
            )
            if proc.returncode != 0:
                errors.append(f"L{lineno}: javap failed for L{internal_cls};: {proc.stderr.strip()}")
                cache[internal_cls] = []
                continue
            cache[internal_cls] = parse_javap_methods(proc.stdout)

        if not method_matches(method_name, method_desc, cache[internal_cls]):
            errors.append(
                f"L{lineno}: No bytecode match for L{internal_cls};->{method_name}{method_desc}"
            )
    return checked, errors


def main(argv: list[str]) -> int:
    repo_root = Path(__file__).resolve().parent.parent
    profile = Path(argv[1]) if len(argv) > 1 else repo_root / "app/src/main/baseline-prof.txt"
    classes = (
        Path(argv[2])
        if len(argv) > 2
        else repo_root / "app/build/tmp/kotlin-classes/sideload"
    )
    java_home = os.environ.get("JAVA_HOME")
    javap = str(Path(java_home) / "bin" / "javap") if java_home else "javap"
    checked, errors = verify_profile(profile, classes, javap)
    if errors:
        for err in errors:
            print(f"FAIL: {err}", file=sys.stderr)
        print(f"Baseline profile verification failed ({len(errors)} errors across {checked} rules).", file=sys.stderr)
        return 1
    print(f"OK: {checked}/{checked} baseline-prof.txt rules matched compiled bytecode 100%.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
