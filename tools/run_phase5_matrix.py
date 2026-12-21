#!/usr/bin/env python3
"""Run the Category 9 Phase 5 scripted device matrix for one device class.

Order (category9_phase5_implementation_plan.md §3, P5.1):

    coldstart -> steady -> recovery -> warm steady -> [display30] -> soak

Every step delegates to `tools/capture_device_evidence.py`, writes its own scenario directory under
the bundle directory, and the bundle ends with one `bundle.json`. A failed or UNSCORED step stops
the matrix and leaves the bundle unscored; it is never reported as success.

This tool refuses to interleave device classes in one bundle directory. The camera scene cannot be
scripted from adb; the bundle always records `scene_control=limited`. Optional `--input-script`
controls UI input only.

Headless tests cover step ordering, refusal and bundle-manifest validation with no device.
"""

from __future__ import annotations

import argparse
import datetime as _dt
import json
import subprocess
import sys
import time
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import capture_device_evidence as capture  # noqa: E402

CAPTURE_SCRIPT = TOOLS_DIR / "capture_device_evidence.py"
WARM_SETTLE_S = 60
MATRIX_LIMITATIONS = ("scene_control=limited",)
MATRIX_SCHEMA = "xelvic.category9.matrix/1"


class MatrixError(RuntimeError):
    pass


def build_steps(include_display30: bool = False, warm_settle_s: int = WARM_SETTLE_S) -> list[dict]:
    """Return the ordered matrix steps in the documented order."""
    steps = [
        {"name": "coldstart", "scenario": "coldstart", "label": "", "settle_s": 0, "display30": False},
        {"name": "steady", "scenario": "steady", "label": "", "settle_s": 0, "display30": False},
        {"name": "recovery", "scenario": "recovery", "label": "", "settle_s": 0, "display30": False},
        {"name": "steady-warm", "scenario": "steady", "label": "warm", "settle_s": warm_settle_s,
         "display30": False},
    ]
    if include_display30:
        steps.append({
            "name": "steady-display30", "scenario": "steady", "label": "display30",
            "settle_s": 0, "display30": True,
        })
    steps.append({"name": "soak", "scenario": "soak", "label": "", "settle_s": 0, "display30": False})
    return steps


def build_capture_command(
    step: dict,
    bundle_dir: Path,
    device_class: str,
    *,
    capture_script: Path = CAPTURE_SCRIPT,
    package: str | None = None,
    serial: str | None = None,
    input_script: Path | None = None,
) -> list[str]:
    command = [
        sys.executable,
        str(capture_script),
        "--scenario", step["scenario"],
        "--out", str(Path(bundle_dir) / step["name"]),
        "--device-class", device_class,
    ]
    if step.get("label"):
        command += ["--label", step["label"]]
    if package:
        command += ["--package", package]
    if serial:
        command += ["--serial", serial]
    if input_script:
        command += ["--input-script", str(input_script)]
    return command


def check_no_interleaved_class(bundle_dir: Path, device_class: str) -> None:
    """Refuse to add runs of a different class to a bundle directory that already has evidence."""
    bundle_path = bundle_dir / "bundle.json"
    if bundle_path.is_file():
        try:
            bundle = json.loads(bundle_path.read_text(encoding="utf-8"))
            existing = bundle.get("device_key", {}).get("device_class") if isinstance(bundle, dict) else None
        except (OSError, json.JSONDecodeError, AttributeError):
            existing = None
        if existing != device_class:
            raise MatrixError(
                f"refusing to interleave device classes: existing bundle class is {existing!r}, "
                f"requested {device_class!r}"
            )
    for meta_path in sorted(bundle_dir.glob("*/meta.json")):
        try:
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            raise MatrixError(
                f"refusing to interleave device classes: cannot read existing {meta_path}"
            ) from None
        existing = meta.get("device_class") if isinstance(meta, dict) else None
        if existing != device_class:
            raise MatrixError(
                f"refusing to interleave device classes: {meta_path.parent.name} is {existing!r}, "
                f"requested {device_class!r}"
            )


def _default_command_runner(command: list[str]):
    return subprocess.run(command, check=False)


def _run_adb_shell(adb: list[str], shell_args: list[str], adb_runner=None):
    command = adb + ["shell"] + shell_args
    if adb_runner is not None:
        return adb_runner(command)
    return subprocess.run(
        command, check=False, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
    )


def _returncode(result) -> int:
    if isinstance(result, int):
        return result
    return int(getattr(result, "returncode", 1))


def _setting_get(adb: list[str], key: str, adb_runner=None) -> str | None:
    result = _run_adb_shell(adb, ["settings", "get", "system", key], adb_runner)
    if _returncode(result) != 0:
        return None
    output = getattr(result, "stdout", "") or ""
    value = output.strip()
    return None if not value or value.lower() == "null" else value


def _setting_restore(adb: list[str], key: str, value: str | None, adb_runner=None) -> bool:
    if value is None:
        shell_args = ["settings", "delete", "system", key]
    else:
        shell_args = ["settings", "put", "system", key, value]
    return _returncode(_run_adb_shell(adb, shell_args, adb_runner)) == 0


def pin_display30(adb: list[str], adb_runner=None) -> dict:
    """Pin the panel to 30 Hz, returning the previous setting values for restoration."""
    saved = {
        key: _setting_get(adb, key, adb_runner)
        for key in ("min_refresh_rate", "peak_refresh_rate")
    }
    for key in ("peak_refresh_rate", "min_refresh_rate"):
        result = _run_adb_shell(adb, ["settings", "put", "system", key, "30.0"], adb_runner)
        if _returncode(result) != 0:
            restore_display(adb, saved, adb_runner)
            raise MatrixError(f"failed to pin display refresh ({key})")
    return saved


def restore_display(adb: list[str], saved: dict, adb_runner=None) -> bool:
    restored = True
    for key in ("peak_refresh_rate", "min_refresh_rate"):
        if key not in saved:
            continue
        restored = _setting_restore(adb, key, saved[key], adb_runner) and restored
    return restored


def run_matrix(
    bundle_dir: Path,
    device_class: str,
    *,
    include_display30: bool = False,
    package: str | None = None,
    serial: str | None = None,
    input_script: Path | None = None,
    capture_script: Path = CAPTURE_SCRIPT,
    command_runner=None,
    adb: list[str] | None = None,
    adb_runner=None,
    sleeper=time.sleep,
    warm_settle_s: int = WARM_SETTLE_S,
    limitations: list[str] | None = None,
) -> int:
    """Execute the matrix and write bundle.json. Returns 0 only when every step is scoreable."""
    if device_class not in capture.DEVICE_CLASSES:
        raise MatrixError(
            f"device_class must be one of {', '.join(capture.DEVICE_CLASSES)}; got {device_class!r}"
        )
    if warm_settle_s < 0:
        raise MatrixError("warm_settle_s must be non-negative")
    bundle_dir = Path(bundle_dir)
    if bundle_dir.exists():
        check_no_interleaved_class(bundle_dir, device_class)
    bundle_dir.mkdir(parents=True, exist_ok=True)

    steps = build_steps(include_display30, warm_settle_s)
    run_dirs = [bundle_dir / step["name"] for step in steps]
    runner = command_runner or _default_command_runner
    adb_cmd = adb
    if include_display30 and adb_cmd is None:
        try:
            adb_cmd = [capture.find_adb()] + (["-s", serial] if serial else [])
        except SystemExit as exc:
            raise MatrixError("cannot pin display30: adb not available") from exc

    bundle_limitations = list(MATRIX_LIMITATIONS)
    bundle_limitations.append("input_script=present" if input_script else "input_script=absent")
    if include_display30:
        bundle_limitations.append("display30 pin restored after capture")
    if limitations:
        bundle_limitations.extend(limitations)

    completed: list[str] = []
    failed_step: str | None = None
    failure_reason: str | None = None

    for step, run_dir in zip(steps, run_dirs):
        if step["settle_s"] > 0:
            print(f"  settling {step['settle_s']}s before {step['name']}")
            sleeper(step["settle_s"])
        saved: dict | None = None
        try:
            if step["display30"]:
                saved = pin_display30(adb_cmd or [], adb_runner)
            command = build_capture_command(
                step, bundle_dir, device_class, capture_script=capture_script,
                package=package, serial=serial, input_script=input_script,
            )
            print(f"  running step {step['name']}: {' '.join(str(arg) for arg in command)}")
            result = runner(command)
            code = _returncode(result)
            if code != 0:
                failure_reason = f"capture exited {code}"
                failed_step = step["name"]
            else:
                meta_path = run_dir / "meta.json"
                if not meta_path.is_file():
                    failure_reason = "meta.json is missing after capture"
                    failed_step = step["name"]
                else:
                    try:
                        meta = json.loads(meta_path.read_text(encoding="utf-8"))
                    except (OSError, json.JSONDecodeError) as exc:
                        meta = None
                        failure_reason = f"meta.json is unreadable: {exc}"
                        failed_step = step["name"]
                    if meta is not None:
                        meta_reasons = capture.validate_meta(meta)
                        if meta_reasons:
                            failure_reason = "meta is unscored: " + "; ".join(meta_reasons)
                            failed_step = step["name"]
                        else:
                            completed.append(step["name"])
        except MatrixError as exc:
            failure_reason = str(exc)
            failed_step = step["name"]
        finally:
            if step["display30"] and saved is not None:
                if not restore_display(adb_cmd or [], saved, adb_runner):
                    if failed_step is None:
                        failed_step = step["name"]
                        failure_reason = "display30 pin could not be restored"
                    else:
                        failure_reason = f"{failure_reason}; display30 pin could not be restored"
        if failed_step is not None:
            break

    extra_reasons: list[str] = []
    if failed_step is not None:
        extra_reasons.append(f"step {failed_step} failed: {failure_reason}")
    mobile_matrix = {
        "schema": MATRIX_SCHEMA,
        "device_class": device_class,
        "expected_steps": [step["name"] for step in steps],
        "completed_steps": completed,
        "failed_step": failed_step,
        "include_display30": include_display30,
    }
    bundle = capture.write_bundle(
        bundle_dir,
        run_dirs,
        limitations=bundle_limitations,
        extra_unscored_reasons=extra_reasons,
        extra={"matrix": mobile_matrix},
    )
    if failed_step is not None or not bundle.get("scoreable", False):
        if failed_step is not None:
            print(f"Matrix failed at {failed_step}: {failure_reason}", file=sys.stderr)
        return 1
    print(f"Matrix complete; bundle scoreable at {bundle_dir}")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--device-class", required=True, choices=capture.DEVICE_CLASSES)
    parser.add_argument("--serial", help="adb device serial, when more than one device is attached")
    parser.add_argument("--package", help="applicationId (default: resolved by the capture tool)")
    parser.add_argument("--input-script", help="optional UI input script passed to every capture step")
    parser.add_argument("--out", help="bundle directory (default: device_evidence/<timestamp>-phase5-<class>)")
    parser.add_argument("--include-display30", action="store_true",
                        help="include the optional 30 Hz refresh-pinned steady capture")
    parser.add_argument("--warm-settle", type=int, default=WARM_SETTLE_S,
                        help=f"seconds to settle before the warm steady run (default {WARM_SETTLE_S})")
    parser.add_argument("--dry-run", action="store_true", help="print the ordered steps and exit")
    args = parser.parse_args()

    if args.warm_settle < 0:
        parser.error("--warm-settle must be non-negative")
    input_path = Path(args.input_script) if args.input_script else None
    if input_path is not None and not input_path.is_file():
        parser.error(f"--input-script does not exist: {input_path}")

    stamp = _dt.datetime.now().strftime("%Y%m%d-%H%M%S")
    bundle_dir = Path(args.out) if args.out else (
        capture.REPO_ROOT / "device_evidence" / f"{stamp}-phase5-{args.device_class}"
    )
    steps = build_steps(args.include_display30, args.warm_settle)
    if args.dry_run:
        print(f"Device class: {args.device_class}  |  bundle: {bundle_dir}")
        print("Order: " + " -> ".join(step["name"] for step in steps))
        for step in steps:
            command = build_capture_command(
                step, bundle_dir, args.device_class, package=args.package, serial=args.serial,
                input_script=input_path,
            )
            print("  " + " ".join(str(arg) for arg in command))
        return 0

    try:
        return run_matrix(
            bundle_dir,
            args.device_class,
            include_display30=args.include_display30,
            package=args.package,
            serial=args.serial,
            input_script=input_path,
            warm_settle_s=args.warm_settle,
        )
    except MatrixError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
