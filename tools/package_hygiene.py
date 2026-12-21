#!/usr/bin/env python3
"""Category 9 Phase 6 (P6.0): run validate_package.py over every package in a directory.

Prints a compact per-package WARN summary and exits non-zero only when a package fails
validation (errors). Warnings are advisory and never fail the run.
"""

import contextlib
import importlib.util
import io
import os
import sys
from pathlib import Path

_TOOLS = Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location("validate_package", _TOOLS / "validate_package.py")
vp = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(vp)


def package_dirs(root):
    return sorted(
        Path(root).iterdir()
        if Path(root).is_dir() else [],
        key=lambda p: p.name,
    )


def run_all(root):
    """Validate every package directory under [root]. Returns (failed, total, warnings)."""
    failed = 0
    total = 0
    warning_lines = []
    for directory in package_dirs(root):
        if not (directory / "manifest.json").is_file():
            continue
        total += 1
        buffer = io.StringIO()
        with contextlib.redirect_stdout(buffer):
            rc = vp.validate_package(str(directory))
        output = buffer.getvalue().splitlines()
        warnings = [line for line in output if line.startswith("Warning: ")]
        errors = [line for line in output if line.startswith("Error: ")]
        if rc != 0:
            failed += 1
            print(f"[FAIL] {directory.name}")
            for line in errors or output:
                print(f"  {line}")
        else:
            print(f"[OK]   {directory.name}: {len(warnings)} warning(s)")
            for line in warnings:
                print(f"  {line}")
        warning_lines.extend(warnings)
    if total == 0:
        print(f"No packages found under {root}")
        return 1, 0, []
    print(f"Authoring hygiene: {total - failed}/{total} packages valid, "
          f"{len(warning_lines)} warning(s), {failed} failure(s)")
    return failed, total, warning_lines


def main(argv):
    if len(argv) < 2:
        print("Usage: python package_hygiene.py <filters_dir>")
        return 1
    failed, total, _warnings = run_all(argv[1])
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
