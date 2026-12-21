#!/usr/bin/env python3
"""Capture Xelvic Category 9 device evidence, failing loudly on an empty or wrong capture.

Why this exists
---------------
The `device_2_test/` capture set contained a file named `memory.txt` whose entire contents were:

    No process found for: com.example

`com.example` is the *namespace*, not the `applicationId` (`com.aistudio.xelvic.krvpmz`). The dump
produced an error string, the redirection wrote it to a file, and nothing failed. The same class of
bug was fixed once in the Perfetto config generator (a hardcoded `atrace_apps` pointing at the wrong
process, producing a trace with no `Xelvic#*` sections at all); the ad-hoc capture commands were
never given the same treatment. A capture that silently contains nothing is worse than no capture,
because it is indistinguishable from a capture that found nothing wrong.

That set also lost two things that no amount of analysis could recover: the cold-start window (the
logcat buffer held only the last ~122 s, so the app had already drawn 7601 frames before the first
retained line) and any instrumentation-off comparison. Both are structural, so this tool shapes the
run rather than just issuing commands.

Scenarios
---------
No single capture satisfies every acceptance gate. Each scenario produces its own directory.

    steady      App already running. The default. Settles throughput, pacing, attribution, the
                governor ladder under real pressure, and the resident-RAM composition.
    coldstart   App force-stopped first, logcat and the trace running *before* launch. The only
                scenario that can measure LAT.
    recovery    Drives the memory-pressure latch deterministically with `am send-trim-memory`, then
                backgrounds and foregrounds the app to exercise the only clear path. Needs the
                engine's own "Memory pressure latched" line to confirm the latch actually landed.
    soak        10-minute sustained run: settles, then captures 30 s Perfetto windows at
                t = 0/2/5/8/10 min with point-in-time memory/thermal snapshots. Produces
                `segments.json` for `tools/analyze_soak.py`.

Usage
-----
    adb devices                                    # exactly one device, or use --serial
    python tools/capture_device_evidence.py --scenario steady --device-class mid
    python tools/capture_device_evidence.py --scenario coldstart --duration 45 --device-class entry
    python tools/capture_device_evidence.py --scenario recovery --duration 90 --device-class mid

`--device-class` is required for a scoreable run; without it the capture still runs but meta.json
and any bundle built from it are explicitly UNSCORED. `--input-script <file>` optionally replays
timed `keyevent`/`tap`/`swipe` lines during the capture window; the camera scene remains unscripted
and meta records `scene_control: "limited"`. The multi-scenario runner is
`tools/run_phase5_matrix.py`.

Exit status is non-zero on any failure. Only `adb` is needed; no third-party Python packages.
"""

from __future__ import annotations

import argparse
import datetime as _dt
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
GRADLE_FILE = REPO_ROOT / "app" / "build.gradle.kts"
PERFETTO_CONFIG = REPO_ROOT / "tools" / "perfetto_phase0.cfg"

# Written by `dumpsys meminfo <pkg>` when the package name does not match a live process.
NO_PROCESS_MARKER = "No process found"

# The engine's own latch line, emitted by ThermalMonitor. Its presence is how we know the trim we
# sent actually reached the app — `am send-trim-memory` failing quietly would otherwise look exactly
# like a device that was never under pressure.
LATCH_MARKER = "Memory pressure latched"

# The governor's promotion line. Recovery is only demonstrated if this appears after the clear.
PROMOTION_MARKER = "Promoted ("

# `/data/misc/perfetto-configs/` is the directory the perfetto tracing service is permitted to read.
# A config pushed to `/data/local/tmp` can be staged and pushed successfully and still be rejected when
# the service opens it, which presents as a capture that configures nothing rather than as a push
# failure. This path is the device-validated one.
REMOTE_CFG = "/data/misc/perfetto-configs/perfetto.cfg"
REMOTE_TRACE = "/data/misc/perfetto-traces/xelvic.pftrace"

SCENARIOS = ("steady", "coldstart", "recovery", "soak")
DEFAULT_DURATION = {"steady": 30, "coldstart": 45, "recovery": 90, "soak": 630}
SOAK_SEGMENTS_S = (0, 120, 300, 480, 600)
SOAK_TRACE_S = 30
SOAK_WARMUP_S = 60

# Phase 5 P5.0 evidence contract. A meta.json predating these keys is legacy evidence and is
# reported UNSCORED, never silently upgraded to a scoreable run.
DEVICE_CLASSES = ("entry", "mid", "flagship")
META_SCHEMA = "xelvic.category9.meta/2"
BUNDLE_SCHEMA = "xelvic.category9.bundle/1"
FINGERPRINT_PREFIX_LEN = 16
REQUIRED_CONDITION_FIELDS = (
    "brightness",
    "auto_brightness_mode",
    "refresh_min_hz",
    "refresh_max_hz",
    "airplane_mode",
    "battery_level",
    "battery_charging",
    "thermal_start",
    "start_mode",
)
# Documented fixed conditions (category9_device_validation_procedure.md §2.1). Recorded as
# violations, never silently corrected.
PRECONDITION_BRIGHTNESS = 128
PRECONDITION_MIN_BATTERY = 50
_INPUT_TOKEN = re.compile(r"^[A-Za-z0-9_.:-]+$")


def die(message: str) -> "NoReturn":  # type: ignore[valid-type]
    print(f"\nERROR: {message}", file=sys.stderr)
    raise SystemExit(1)


def find_adb() -> str:
    """Locate adb: PATH first, then the Android SDK install.

    adb is routinely installed but absent from PATH, and failing there is a false negative — the
    tooling is present, only the shell is not pointing at it.
    """
    on_path = shutil.which("adb")
    if on_path:
        return on_path

    exe = "adb.exe" if os.name == "nt" else "adb"
    candidates: list[Path] = []
    for env in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(env)
        if root:
            candidates.append(Path(root) / "platform-tools" / exe)
    if os.name == "nt":
        local = os.environ.get("LOCALAPPDATA")
        if local:
            candidates.append(Path(local) / "Android" / "Sdk" / "platform-tools" / exe)
    for candidate in candidates:
        if candidate.is_file():
            return str(candidate)

    die("adb not found. Install Android platform-tools, or set ANDROID_HOME, or put adb on PATH.")


def run(args: list[str], *, capture: bool = True) -> str:
    """Run a command, returning stdout. Raises on non-zero exit."""
    try:
        completed = subprocess.run(
            args, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True
        )
    except FileNotFoundError:
        die(f"'{args[0]}' not found on PATH. Install platform-tools and put adb on PATH.")
    except subprocess.CalledProcessError as exc:
        detail = (exc.stderr or exc.stdout or "").strip()
        die(f"command failed ({exc.returncode}): {' '.join(args)}\n{detail}")
    return completed.stdout if capture else ""


# Characters a POSIX shell treats literally when they appear unquoted in a word.
_SHELL_SAFE = re.compile(r"^[A-Za-z0-9_@%+=:,./-]+$")


def shq(value: str) -> str:
    """Quote one argument for the device's `/system/bin/sh`.

    `adb shell` does not run a program: it hands a command string to the remote shell. Layer names are
    device-supplied text rather than identifiers — `SurfaceView[...]#1(BLAST Consumer)1` and
    `SurfaceView[...](BLAST)#474684` both appear — so an unquoted `(` is a shell syntax error
    (`/system/bin/sh: syntax error: unexpected '('`) and an unquoted `#` starts a comment. Either way
    the command fails, or silently targets a different name.

    Package names, intent categories and trim levels all match the safe set, so this passes them
    through unchanged and the existing capture contracts keep their exact behaviour.
    """
    if value and _SHELL_SAFE.fullmatch(value):
        return value
    # POSIX single quotes: everything is literal, and an embedded quote is closed, escaped, reopened.
    return "'" + value.replace("'", "'\\''") + "'"


def run_optional(args: list[str]) -> str | None:
    """Run a supplementary command, returning None instead of aborting the capture on failure.

    Used only for best-effort evidence. Required evidence goes through [run], which dies loudly.
    """
    try:
        completed = subprocess.run(
            args, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True
        )
    except (FileNotFoundError, subprocess.CalledProcessError):
        return None
    return completed.stdout


def resolve_package(explicit: str | None) -> str:
    """Resolve the applicationId, never guessing.

    Priority: --package, then $XELVIC_PACKAGE, then the applicationId in app/build.gradle.kts. The
    namespace is deliberately *not* a fallback — conflating the two is the defect this guards.
    """
    if explicit:
        return explicit.strip()
    from_env = os.environ.get("XELVIC_PACKAGE", "").strip()
    if from_env:
        return from_env

    if not GRADLE_FILE.is_file():
        die(f"cannot resolve the package: {GRADLE_FILE} is missing. Pass --package.")
    match = re.search(r'applicationId\s*=\s*"([^"]+)"', GRADLE_FILE.read_text(encoding="utf-8"))
    if not match:
        die(f"cannot resolve the package: no `applicationId = \"...\"` in {GRADLE_FILE.name}.")
    return match.group(1)


def require_device(adb: list[str]) -> None:
    state = run(adb + ["get-state"]).strip()
    if state != "device":
        die(f"adb reports device state '{state}'; expected 'device'. Check authorisation and cabling.")


def verify_config_names(package: str) -> None:
    """The trace config must name the same process we are about to require.

    If it does not, the capture contains kernel and system tracks only: every `Xelvic#*` section is
    silently absent and nothing fails. That is precisely the `atrace_apps` bug.
    """
    if not PERFETTO_CONFIG.is_file():
        die(f"missing trace config: {PERFETTO_CONFIG}")
    match = re.search(r'atrace_apps:\s*"([^"]+)"', PERFETTO_CONFIG.read_text(encoding="utf-8"))
    if not match:
        die(f"{PERFETTO_CONFIG.name} has no `atrace_apps` entry - engine spans would not be captured")
    configured = match.group(1)
    if configured != package:
        die(
            f"trace config targets '{configured}' but this run targets '{package}'.\n"
            "        Regenerate tools/perfetto_phase0.cfg from PerfettoConfig.build(...) for this "
            "package;\n        a capture taken with the mismatch contains no Xelvic#* sections."
        )


def require_running(package: str, adb: list[str]) -> None:
    pid = run(adb + ["shell", "pidof", package]).strip()
    if not pid:
        die(
            f"'{package}' is not running. Start it first, or use --scenario coldstart which starts it.\n"
            "        If you passed the namespace (com.example) instead of the applicationId, that is\n"
            "        the mistake this check exists to catch."
        )
    print(f"  package '{package}' running as pid {pid}")


def require_installed(package: str, adb: list[str]) -> None:
    path = run(adb + ["shell", "pm", "path", package]).strip()
    if "package:" not in path:
        die(f"'{package}' is not installed on the device: {path or 'no output'}")


def write_checked(path: Path, text: str, what: str) -> None:
    """Write an artefact, refusing to keep one that carries the wrong-package marker."""
    if not text.strip():
        die(f"{what} came back empty - the capture is not usable")
    if NO_PROCESS_MARKER in text:
        die(
            f"{what} reports '{NO_PROCESS_MARKER}'.\n"
            "        The package resolved but the dump found no process: the capture would have\n"
            "        written an error string to a file and gone unnoticed."
        )
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    print(f"  wrote {path.name} ({len(text)} bytes)")


def write_optional(path: Path, text: str, what: str) -> None:
    """Write a supplementary artefact; record why it is empty rather than failing the run."""
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text if text.strip() else f"({what}: no output on this device)\n", encoding="utf-8")
    print(f"  wrote {path.name} ({len(text)} bytes)")


class Logcat:
    """Streams logcat to a host file for the whole run.

    Not `logcat -d` afterwards: on the device-2 run that produced a window starting mid-session with
    7601 frames already drawn, because the buffer held only its last ~122 s. Streaming from before
    the interesting event is the only way the logcat and Perfetto windows overlap by construction.
    """

    def __init__(self, adb: list[str], path: Path):
        self.adb, self.path, self.proc, self.handle = adb, path, None, None

    def start(self) -> None:
        run(self.adb + ["logcat", "-c"], capture=False)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.handle = self.path.open("w", encoding="utf-8", errors="replace")
        self.proc = subprocess.Popen(
            self.adb + ["logcat", "-v", "threadtime"],
            stdout=self.handle,
            stderr=subprocess.DEVNULL,
        )
        # Give the stream a moment to attach before anything interesting happens.
        time.sleep(1.5)
        print(f"  logcat streaming -> {self.path.name}")

    def _terminate(self) -> None:
        """Stop the child and close the file, exactly once, and never raise.

        Idempotent on purpose: it runs on the failure path too, where the process may already be gone
        and the handle already closed.
        """
        if self.proc is not None:
            if self.proc.poll() is None:
                self.proc.terminate()
                try:
                    self.proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    self.proc.kill()
                    self.proc.wait()
            self.proc = None
        if self.handle is not None:
            try:
                self.handle.close()
            except OSError:
                pass
            self.handle = None

    def abort(self) -> None:
        """Terminate without inspecting the output. Safe on any exit path."""
        self._terminate()

    # `start()` is called explicitly, because when the stream begins is scenario-dependent. The
    # context manager exists solely to guarantee termination: a `die()` -> SystemExit raised between
    # start and stop would otherwise leave an orphaned `adb logcat` on the host, holding the device's
    # log socket and polluting the next run.
    def __enter__(self) -> "Logcat":
        return self

    def __exit__(self, *_exc) -> bool:
        self._terminate()
        return False

    def stop(self) -> str:
        self._terminate()
        if not self.path.is_file() or self.path.stat().st_size == 0:
            die("logcat produced nothing - the run has no app-side evidence")
        text = self.path.read_text(encoding="utf-8", errors="replace")
        print(f"  logcat captured {len(text)} bytes")
        return text


def _parse_int(value: str | None) -> int | None:
    if value is None:
        return None
    try:
        return int(str(value).strip())
    except (TypeError, ValueError):
        return None


def _parse_float(value: str | None) -> float | None:
    if value is None:
        return None
    try:
        return float(str(value).strip())
    except (TypeError, ValueError):
        return None


def _settings_value(adb: list[str], namespace: str, key: str) -> str | None:
    """Read a settings value; an unset (`null`) or failed read is None, never a fake value."""
    output = run_optional(adb + ["shell", "settings", "get", namespace, key])
    if output is None:
        return None
    value = output.strip()
    if not value or value.lower() == "null":
        return None
    return value


def parse_battery(text: str | None) -> dict:
    """Extract just the level/charging contract from `dumpsys battery`; missing stays None."""
    if not text:
        return {"level": None, "charging": None}
    level_match = re.search(r"(?m)^\s*level:\s*(\d+)", text)
    status_match = re.search(r"(?m)^\s*status:\s*(\d+)", text)
    powered_values = [
        m.group(1).lower()
        for m in re.finditer(r"(?m)^\s*(?:AC|USB|Wireless) powered:\s*(true|false)", text, re.I)
    ]
    level = int(level_match.group(1)) if level_match else None
    charging: bool | None
    if powered_values and "true" in powered_values:
        charging = True
    elif status_match:
        # BatteryManager: 2 = CHARGING, 5 = FULL.
        charging = int(status_match.group(1)) in (2, 5)
    elif powered_values:
        charging = False
    else:
        charging = None
    return {"level": level, "charging": charging}


def parse_thermal_start(text: str | None) -> int | None:
    """Parse the `Thermal Status: <code>` line; absent/unreadable is None."""
    if not text:
        return None
    match = re.search(r"(?m)^\s*Thermal Status:\s*(\d+)", text)
    return int(match.group(1)) if match else None


def parse_mem_total_kb(text: str | None) -> int | None:
    if not text:
        return None
    match = re.search(r"(?m)^MemTotal:\s*(\d+)\s*kB", text)
    return int(match.group(1)) if match else None


def _sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _apk_identity(apk: Path) -> dict:
    if not apk.is_file():
        return {"exists": False, "size": None, "mtime": None, "sha256": None}
    return {
        "exists": True,
        "size": apk.stat().st_size,
        "mtime": _dt.datetime.fromtimestamp(apk.stat().st_mtime).isoformat(),
        "sha256": _sha256_file(apk),
    }


def _git_head(repo_root: Path = REPO_ROOT) -> str | None:
    """Record the build commit when the capture is taken from a git checkout; never invent one."""
    if not (repo_root / ".git").exists():
        return None
    try:
        completed = subprocess.run(
            ["git", "-C", str(repo_root), "rev-parse", "HEAD"],
            check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )
    except (FileNotFoundError, subprocess.CalledProcessError):
        return None
    commit = completed.stdout.strip()
    return commit if re.fullmatch(r"[0-9a-fA-F]{7,64}", commit) else None


def evaluate_preconditions(conditions: object) -> dict:
    """Record whether the documented fixed conditions are pinned; never alter the device state."""
    block = conditions if isinstance(conditions, dict) else {}
    violations: list[str] = []
    if block.get("brightness") != PRECONDITION_BRIGHTNESS:
        violations.append(
            f"brightness={block.get('brightness')} (expected {PRECONDITION_BRIGHTNESS})"
        )
    if block.get("auto_brightness_mode") != 0:
        violations.append(
            f"auto_brightness_mode={block.get('auto_brightness_mode')} (expected 0/off)"
        )
    min_hz = block.get("refresh_min_hz")
    max_hz = block.get("refresh_max_hz")
    if not isinstance(min_hz, (int, float)) or not isinstance(max_hz, (int, float)) \
            or min_hz <= 0 or min_hz != max_hz:
        violations.append(
            f"refresh rate is not pinned (min_refresh_hz={min_hz}, refresh_max_hz={max_hz})"
        )
    if block.get("airplane_mode") != 1:
        violations.append(f"airplane_mode={block.get('airplane_mode')} (expected 1/on)")
    level = block.get("battery_level")
    if not isinstance(level, int) or level < PRECONDITION_MIN_BATTERY:
        violations.append(
            f"battery_level={level} (expected >= {PRECONDITION_MIN_BATTERY})"
        )
    if block.get("start_mode") not in ("cold", "warm"):
        violations.append("start_mode is missing or not cold/warm")
    return {
        "satisfied": not violations,
        "violations": violations,
        "expectations": {
            "brightness": PRECONDITION_BRIGHTNESS,
            "auto_brightness_mode": 0,
            "refresh_pinned": True,
            "airplane_mode": 1,
            "min_battery_level": PRECONDITION_MIN_BATTERY,
        },
    }


def parse_input_script(text: str) -> list[tuple[int, list[str]]]:
    """Parse a timed input script: `<delay_ms> <keyevent|tap|swipe> ...` per line.

    Blank lines and `#` comments are ignored. Tokens are validated and passed as argv to
    `adb shell input ...`, never interpreted by a host shell.
    """
    actions: list[tuple[int, list[str]]] = []
    for line_no, raw in enumerate(text.splitlines(), 1):
        line = raw.split("#", 1)[0].strip()
        if not line:
            continue
        parts = line.split()
        if len(parts) < 2:
            raise ValueError(f"line {line_no}: expected '<delay_ms> <action> ...'")
        try:
            delay_ms = int(parts[0])
        except ValueError:
            raise ValueError(f"line {line_no}: delay_ms must be an integer") from None
        if delay_ms < 0:
            raise ValueError(f"line {line_no}: delay_ms must be non-negative")
        action = parts[1].lower()
        if action == "keyevent":
            if len(parts) != 3 or not _INPUT_TOKEN.fullmatch(parts[2]):
                raise ValueError(f"line {line_no}: expected 'keyevent <KEYCODE>'")
            shell_args = ["input", "keyevent", parts[2]]
        elif action == "tap":
            if len(parts) != 4:
                raise ValueError(f"line {line_no}: expected 'tap <x> <y>'")
            try:
                x, y = int(parts[2]), int(parts[3])
            except ValueError:
                raise ValueError(f"line {line_no}: tap coordinates must be integers") from None
            if x < 0 or y < 0:
                raise ValueError(f"line {line_no}: tap coordinates must be non-negative")
            shell_args = ["input", "tap", str(x), str(y)]
        elif action == "swipe":
            if len(parts) not in (6, 7):
                raise ValueError(
                    f"line {line_no}: expected 'swipe <x1> <y1> <x2> <y2> [duration_ms]'"
                )
            try:
                values = [int(token) for token in parts[2:]]
            except ValueError:
                raise ValueError(f"line {line_no}: swipe values must be integers") from None
            if len(values) == 5 and values[4] <= 0:
                raise ValueError(f"line {line_no}: swipe duration must be positive")
            if any(v < 0 for v in values[:4]):
                raise ValueError(f"line {line_no}: swipe coordinates must be non-negative")
            shell_args = ["input", "swipe"] + [str(v) for v in values]
        else:
            raise ValueError(
                f"line {line_no}: unknown action '{parts[1]}' (expected keyevent, tap or swipe)"
            )
        actions.append((delay_ms, shell_args))
    if not actions:
        raise ValueError("input script has no actions")
    return actions


def load_input_script(path: Path) -> list[tuple[int, list[str]]]:
    return parse_input_script(Path(path).read_text(encoding="utf-8"))


class InputScript:
    """Replay a timed input script during a capture window in a daemon thread."""

    def __init__(self, adb: list[str], actions: list[tuple[int, list[str]]],
                 command_runner=None, sleeper=time.sleep):
        self.adb = adb
        self.actions = list(actions)
        self.command_runner = command_runner or (lambda command: run_optional(command))
        self.sleeper = sleeper
        self._stop_event = threading.Event()
        self._thread: threading.Thread | None = None
        self._result = {"executed": 0, "failed": 0}
        self._lock = threading.Lock()

    def replay(self, should_stop=None, sleeper=None) -> dict:
        delay_fn = sleeper or self.sleeper
        executed = 0
        failed = 0
        for delay_ms, shell_args in self.actions:
            if should_stop is not None and should_stop():
                break
            if delay_ms > 0:
                if delay_fn(delay_ms / 1000.0):
                    break
            if should_stop is not None and should_stop():
                break
            if self.command_runner(self.adb + ["shell"] + shell_args) is None:
                failed += 1
            else:
                executed += 1
        return {"executed": executed, "failed": failed}

    def start(self) -> None:
        if self._thread is not None:
            return
        self._stop_event.clear()
        self._thread = threading.Thread(target=self._run, name="xelvic-input-script", daemon=True)
        self._thread.start()

    def _run(self) -> None:
        if self.sleeper is time.sleep:
            result = self.replay(should_stop=self._stop_event.is_set, sleeper=self._stop_event.wait)
        else:
            result = self.replay(should_stop=self._stop_event.is_set)
        with self._lock:
            self._result = result

    def stop(self) -> dict:
        if self._thread is None:
            return dict(self._result)
        self._stop_event.set()
        self._thread.join(timeout=5.0)
        self._thread = None
        with self._lock:
            return dict(self._result)


def validate_meta(meta: object) -> list[str]:
    """Return scoreability issues for one run's meta.json; empty means scoreable.

    Legacy meta (pre-P5.0) is explicitly UNSCORED rather than being quietly treated as complete.
    A missing value is reported, never defaulted to a passing value.
    """
    if not isinstance(meta, dict):
        return ["legacy evidence: meta.json is not a JSON object"]
    if meta.get("schema") != META_SCHEMA:
        missing = [key for key in ("schema", "device_class", "conditions", "build") if key not in meta]
        return [f"legacy evidence: missing P5.0 contract fields ({', '.join(missing) or 'schema'})"]

    reasons: list[str] = []
    for key in ("package", "scenario", "started"):
        if not isinstance(meta.get(key), str) or not meta.get(key, "").strip():
            reasons.append(f"{key} is missing")
    if not isinstance(meta.get("duration_s"), int) or meta.get("duration_s", 0) <= 0:
        reasons.append("duration_s is missing or invalid")
    if meta.get("device_class") not in DEVICE_CLASSES:
        reasons.append("device_class is missing or not one of entry/mid/flagship")

    device = meta.get("device")
    if not isinstance(device, dict):
        reasons.append("device block is missing")
    else:
        for key in ("model", "fingerprint", "sdk"):
            if not isinstance(device.get(key), str) or not device.get(key, "").strip():
                reasons.append(f"device.{key} is missing")
        if not any(
            isinstance(device.get(key), str) and device.get(key, "").strip()
            for key in ("soc", "hardware_chipname", "board_platform")
        ):
            reasons.append("device SoC identity is missing (soc/hardware_chipname/board_platform all null)")
        ram = device.get("ram_total_kb")
        if not isinstance(ram, int) or ram <= 0:
            reasons.append("device.ram_total_kb is missing or invalid")
        cores = device.get("cpu_cores")
        if not isinstance(cores, int) or cores <= 0:
            reasons.append("device.cpu_cores is missing or invalid")

    conditions = meta.get("conditions")
    if not isinstance(conditions, dict):
        reasons.append("conditions block is missing")
    else:
        for key in REQUIRED_CONDITION_FIELDS:
            if key not in conditions:
                reasons.append(f"conditions.{key} is missing")
            elif conditions[key] is None:
                reasons.append(f"conditions.{key} is null")
        if conditions.get("start_mode") not in (None, "cold", "warm"):
            reasons.append("conditions.start_mode is not cold/warm")

    build = meta.get("build")
    if not isinstance(build, dict):
        reasons.append("build block is missing")
    else:
        if not isinstance(build.get("apk_sha256"), str) or not build.get("apk_sha256", "").strip():
            reasons.append("build.apk_sha256 is missing (APK was not built or hashed)")
        if not isinstance(build.get("apk_mtime"), str) or not build.get("apk_mtime", "").strip():
            reasons.append("build.apk_mtime is missing")
        if "git_commit" not in build:
            reasons.append("build.git_commit field is missing (may be null outside a checkout)")
    apk = meta.get("apk")
    if isinstance(apk, dict) and apk.get("exists") is False:
        reasons.append("apk.exists is false")
    return reasons


def device_key_from_meta(meta: dict) -> dict:
    device = meta.get("device") if isinstance(meta.get("device"), dict) else {}
    fingerprint = device.get("fingerprint")
    return {
        "device_class": meta.get("device_class"),
        "model": device.get("model"),
        "fingerprint_prefix": (
            fingerprint[:FINGERPRINT_PREFIX_LEN]
            if isinstance(fingerprint, str) and fingerprint else None
        ),
    }


def _bundle_build_identity(meta: dict) -> dict:
    build = meta.get("build") if isinstance(meta.get("build"), dict) else {}
    return {
        "apk_sha256": build.get("apk_sha256"),
        "apk_mtime": build.get("apk_mtime"),
        "git_commit": build.get("git_commit"),
    }


def _summarise_conditions(condition_blocks: list[dict]) -> dict:
    summary: dict = {}
    for key in REQUIRED_CONDITION_FIELDS:
        values: list = []
        for block in condition_blocks:
            value = block.get(key) if isinstance(block, dict) else None
            if value not in values:
                values.append(value)
        if not values:
            summary[key] = None
        elif len(values) == 1:
            summary[key] = values[0]
        else:
            summary[key] = values
    return summary


def validate_bundle(bundle: object) -> list[str]:
    """Return scoreability issues for a bundle.json; empty means the bundle is scoreable."""
    if not isinstance(bundle, dict):
        return ["bundle is not a JSON object"]
    if bundle.get("schema") != BUNDLE_SCHEMA:
        return [f"bundle schema is not {BUNDLE_SCHEMA}"]
    reasons: list[str] = []
    runs = bundle.get("runs")
    if not isinstance(runs, list) or not runs:
        reasons.append("bundle has no runs")
    else:
        for index, run in enumerate(runs):
            if not isinstance(run, dict):
                reasons.append(f"run[{index}] is not an object")
                continue
            if not run.get("scoreable", False):
                reasons.append(f"run[{index}] is unscored")
            if not run.get("scenario"):
                reasons.append(f"run[{index}] has no scenario")
            if not run.get("dir"):
                reasons.append(f"run[{index}] has no directory")
    device_key = bundle.get("device_key")
    if not isinstance(device_key, dict):
        reasons.append("device_key is missing")
    else:
        if device_key.get("device_class") not in DEVICE_CLASSES:
            reasons.append("device_key.device_class is missing or invalid")
        if not device_key.get("model"):
            reasons.append("device_key.model is missing")
        if not device_key.get("fingerprint_prefix"):
            reasons.append("device_key.fingerprint_prefix is missing")
    build = bundle.get("build")
    if not isinstance(build, dict) or not build.get("apk_sha256"):
        reasons.append("build.apk_sha256 is missing")
    if not isinstance(bundle.get("conditions_summary"), dict):
        reasons.append("conditions_summary is missing")
    if not isinstance(bundle.get("limitations"), list):
        reasons.append("limitations list is missing")
    return reasons


def write_bundle(
    bundle_dir: Path,
    run_dirs: list[Path],
    limitations: list[str] | None = None,
    extra_unscored_reasons: list[str] | None = None,
    extra: dict | None = None,
) -> dict:
    """Write bundle.json for an ordered set of scenario directories.

    The bundle records the device key, build identity, per-run scoreability, a conditions summary
    and explicit limitations. It never copies or edits the scenario directories, and a legacy or
    incomplete run makes the bundle UNSCORED instead of silently passing.
    """
    bundle_dir = Path(bundle_dir)
    runs: list[dict] = []
    reasons: list[str] = []
    device_key: dict | None = None
    build_identity: dict | None = None
    condition_blocks: list[dict] = []

    for run_dir in run_dirs:
        run_path = Path(run_dir)
        try:
            relative = run_path.resolve().relative_to(bundle_dir.resolve()).as_posix()
        except ValueError:
            relative = os.path.relpath(run_path, bundle_dir).replace(os.sep, "/")
        meta_path = run_path / "meta.json"
        if not meta_path.is_file():
            run_reasons = ["meta.json is missing"]
            runs.append({
                "scenario": None, "dir": relative, "scoreable": False, "unscored_reasons": run_reasons,
            })
            reasons.append(f"run {relative}: meta.json is missing")
            continue
        try:
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            run_reasons = [f"meta.json is unreadable: {exc}"]
            runs.append({
                "scenario": None, "dir": relative, "scoreable": False, "unscored_reasons": run_reasons,
            })
            reasons.append(f"run {relative}: meta.json is unreadable")
            continue

        run_reasons = validate_meta(meta)
        scenario = meta.get("scenario") if isinstance(meta, dict) else None
        runs.append({
            "scenario": scenario,
            "dir": relative,
            "scoreable": not run_reasons,
            "unscored_reasons": run_reasons,
        })
        if run_reasons:
            reasons.extend(f"run {relative}: {reason}" for reason in run_reasons)
            continue

        key = device_key_from_meta(meta)
        build = _bundle_build_identity(meta)
        if device_key is None:
            device_key = key
            build_identity = build
        elif key != device_key:
            reasons.append(f"run {relative}: device key differs from the first run")
        elif build != build_identity:
            reasons.append(f"run {relative}: build identity differs from the first run")
        condition_blocks.append(meta.get("conditions", {}))

    if extra_unscored_reasons:
        reasons.extend(extra_unscored_reasons)
    bundle = {
        "schema": BUNDLE_SCHEMA,
        "created": _dt.datetime.now().isoformat(timespec="seconds"),
        "device_key": device_key,
        "build": build_identity,
        "runs": runs,
        "conditions_summary": _summarise_conditions(condition_blocks),
        "limitations": list(limitations or []),
        "scoreable": True,
        "unscored_reasons": [],
    }
    if extra:
        bundle.update(extra)
    issue_reasons = validate_bundle(bundle)
    bundle["scoreable"] = not issue_reasons and not reasons
    bundle["unscored_reasons"] = list(dict.fromkeys(reasons + issue_reasons))
    bundle_dir.mkdir(parents=True, exist_ok=True)
    (bundle_dir / "bundle.json").write_text(json.dumps(bundle, indent=2), encoding="utf-8")
    status = "scoreable" if bundle["scoreable"] else "UNSCORED"
    print(f"  wrote bundle.json ({status})")
    for reason in bundle["unscored_reasons"]:
        print(f"    unscored: {reason}")
    return bundle


def write_meta(
    adb: list[str],
    out_dir: Path,
    package: str,
    scenario: str,
    duration_s: int,
    warmup_s: int,
    segments_s: tuple[int, ...] = (),
    device_class: str | None = None,
    input_script: dict | None = None,
) -> dict:
    """Machine-readable run identity; the prior ad-hoc sets could not say which build produced them.

    P5.0 adds the evidence contract: device class, hardware identity, pinned condition snapshot and
    build identity. P5.1 adds recorded preconditions and optional scripted-input metadata. Missing
    platform values are written as null and listed in `unscored_reasons`; they are never replaced
    with a default that could look like a passing measurement.
    """
    def prop(name: str) -> str | None:
        value = run_optional(adb + ["shell", "getprop", name])
        if value is None:
            return None
        stripped = value.strip()
        return stripped or None

    out_dir = Path(out_dir)

    apk = REPO_ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
    apk_info = _apk_identity(apk)
    battery_text = (run_optional(adb + ["shell", "dumpsys", "battery"]) or "").strip() or None
    battery = parse_battery(battery_text)
    thermal_text = run_optional(adb + ["shell", "dumpsys", "thermalservice"])
    thermal_start = parse_thermal_start(thermal_text)
    conditions = {
        "brightness": _parse_int(_settings_value(adb, "system", "screen_brightness")),
        "auto_brightness_mode": _parse_int(_settings_value(adb, "system", "screen_brightness_mode")),
        "refresh_min_hz": _parse_float(_settings_value(adb, "system", "min_refresh_rate")),
        "refresh_max_hz": _parse_float(_settings_value(adb, "system", "peak_refresh_rate")),
        "airplane_mode": _parse_int(_settings_value(adb, "global", "airplane_mode_on")),
        "battery_level": battery["level"],
        "battery_charging": battery["charging"],
        "thermal_start": thermal_start,
        "start_mode": "cold" if scenario == "coldstart" else "warm",
    }
    device = {
        "model": prop("ro.product.model"),
        "fingerprint": prop("ro.build.fingerprint"),
        "sdk": prop("ro.build.version.sdk"),
        "wm_size": (run_optional(adb + ["shell", "wm", "size"]) or "").strip() or None,
        "battery": battery_text,
        "soc": prop("ro.soc.model"),
        "hardware_chipname": prop("ro.hardware.chipname"),
        "board_platform": prop("ro.board.platform"),
        "ram_total_kb": parse_mem_total_kb(run_optional(adb + ["shell", "cat", "/proc/meminfo"])),
        "cpu_cores": _parse_int(run_optional(adb + ["shell", "nproc"])),
    }
    build = {
        "apk_sha256": apk_info["sha256"],
        "apk_mtime": apk_info["mtime"],
        "git_commit": _git_head(),
    }
    meta = {
        "schema": META_SCHEMA,
        "package": package,
        "scenario": scenario,
        "started": _dt.datetime.now().isoformat(timespec="seconds"),
        "duration_s": duration_s,
        "warmup_s": warmup_s,
        "segments_s": list(segments_s),
        "device_class": device_class,
        "device": device,
        "conditions": conditions,
        "preconditions": evaluate_preconditions(conditions),
        "scene_control": "limited",
        "input_script": input_script,
        "build": build,
        "apk": {
            "path": str(apk),
            "exists": apk_info["exists"],
            "size": apk_info["size"],
            "mtime": apk_info["mtime"],
            "sha256": apk_info["sha256"],
        },
        "scoreable": True,
        "unscored_reasons": [],
    }
    reasons = validate_meta(meta)
    meta["scoreable"] = not reasons
    meta["unscored_reasons"] = reasons
    (out_dir / "meta.json").write_text(json.dumps(meta, indent=2), encoding="utf-8")
    print(f"  wrote meta.json ({'scoreable' if meta['scoreable'] else 'UNSCORED'})")
    for reason in reasons:
        print(f"    unscored: {reason}")
    return meta

def snapshot(adb: list[str], out_dir: Path, tag: str, package: str) -> None:
    """Everything that is a point-in-time reading rather than a stream."""
    write_checked(out_dir / f"meminfo_{tag}.txt", run(adb + ["shell", "dumpsys", "meminfo", package]),
                  f"dumpsys meminfo ({tag})")
    write_checked(out_dir / f"thermal_{tag}.txt", run(adb + ["shell", "dumpsys", "thermalservice"]),
                  f"thermal state ({tag})")


def surfaceflinger_latency(adb: list[str], out_dir: Path, package: str) -> None:
    """The layer's present timing, for the queue-stall question (H5).

    Supplementary: a device that does not expose the layer (or an Android build with a different
    `--latency` shape) should not fail an otherwise good run, so this is recorded, not required.
    """
    listing = run_optional(adb + ["shell", "dumpsys", "SurfaceFlinger", "--list"])
    if listing is None:
        write_optional(out_dir / "surfaceflinger_latency.txt", "", "SurfaceFlinger --list")
        return
    layers = [line.strip() for line in listing.splitlines() if package in line]
    if not layers:
        write_optional(out_dir / "surfaceflinger_latency.txt", "", "no layer matched the package")
        return
    # Prefer the SurfaceView: that is the buffer queue the GL thread blocks on.
    ordered = sorted(layers, key=lambda name: (0 if "SurfaceView" in name else 1, len(name)))
    blocks = []
    for name in ordered[:2]:
        # The layer name is arbitrary device text and goes through the remote shell, so it is quoted
        # as one word. A failure here is recorded, not fatal: this probe is supplementary, and a
        # capture that aborts because a diagnostic dump was unavailable is a worse capture.
        latency = run_optional(adb + ["shell", "dumpsys SurfaceFlinger --latency " + shq(name)])
        blocks.append(f"# layer: {name}\n" + (latency if latency is not None else "(no output / command failed)\n"))
    write_optional(out_dir / "surfaceflinger_latency.txt", "\n".join(blocks), "SurfaceFlinger --latency")


def start_trace(adb: list[str], duration_s: int) -> float:
    """Stage a per-run config without changing the checked-in generator contract."""
    if duration_s <= 0:
        die("trace duration must be positive")
    config = PERFETTO_CONFIG.read_text(encoding="utf-8")
    pattern = r"(?m)^([ \t]*duration_ms[ \t]*:[ \t]*)[0-9]+"
    if len(re.findall(pattern, config)) != 1:
        die("expected exactly one duration_ms in the Perfetto config")
    config = re.sub(pattern, lambda m: m.group(1) + str(duration_s * 1000), config)
    with tempfile.TemporaryDirectory(prefix="xelvic-perfetto-") as temp:
        local_cfg = Path(temp) / "perfetto.cfg"
        local_cfg.write_text(config, encoding="utf-8")
        run(adb + ["push", str(local_cfg), REMOTE_CFG], capture=False)
    run(adb + ["shell", "rm", "-f", REMOTE_TRACE], capture=False)
    # Explicit textproto config and CLI duration flags are mutually exclusive.
    run(adb + ["shell", "perfetto", "--txt", "-c", REMOTE_CFG,
               "-o", REMOTE_TRACE, "--background"], capture=False)
    deadline = time.monotonic() + duration_s
    print(f"  perfetto tracing for {duration_s}s (background)")
    return deadline


def stop_trace(adb: list[str], out_dir: Path, deadline: float, filename: str = "device.pftrace") -> None:
    # Wait only for the remaining capture window, plus finalization margin.
    time.sleep(max(0.0, deadline - time.monotonic()) + 5)
    size = run(adb + ["shell", "stat", "-c", "%s", REMOTE_TRACE]).strip()
    if not size.isdigit() or int(size) < 100_000:
        die(f"trace missing or implausibly small ({size!r} bytes)")
    trace_path = out_dir / filename
    run(adb + ["pull", REMOTE_TRACE, str(trace_path)], capture=False)
    if not trace_path.is_file() or trace_path.stat().st_size != int(size):
        die("pulled trace size does not match device trace")
    print(f"  wrote {filename} ({trace_path.stat().st_size} bytes)")


def wait_for_logcat_marker(text_path: Path, marker: str, timeout_s: float, what: str) -> bool:
    """Poll the streaming logcat file for a marker, so a no-op command cannot pass silently."""
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        try:
            if marker in text_path.read_text(encoding="utf-8", errors="replace"):
                return True
        except OSError:
            pass
        time.sleep(1.0)
    return False


def stop_input_script(script: InputScript | None, out_dir: Path, summary: dict | None) -> None:
    if script is None:
        return
    result = script.stop()
    payload = {**(summary or {}), "result": result}
    (out_dir / "input_script.json").write_text(json.dumps(payload, indent=2), encoding="utf-8")
    print(f"  input script: {result['executed']} executed, {result['failed']} failed")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--scenario", choices=SCENARIOS, default="steady")
    parser.add_argument("--duration", type=int, help="trace window in seconds (default per scenario)")
    parser.add_argument(
        "--warmup",
        type=int,
        default=SOAK_WARMUP_S,
        help="soak only: seconds to settle before t=0 (default 60)",
    )
    parser.add_argument("--package", help="applicationId (default: resolved from build.gradle.kts)")
    parser.add_argument("--serial", help="adb device serial, when more than one device is attached")
    parser.add_argument("--out", help="output directory (default: device_evidence/<timestamp>-<scenario>)")
    parser.add_argument("--label", default="", help="free-text tag, e.g. 'instrumentation-off'")
    parser.add_argument(
        "--device-class",
        choices=DEVICE_CLASSES,
        help="device class for scoreability (entry|mid|flagship); omitted => UNSCORED",
    )
    parser.add_argument(
        "--input-script",
        help="optional timed keyevent/tap/swipe script replayed during the capture window",
    )
    args = parser.parse_args()

    scenario = args.scenario
    duration_s = args.duration if args.duration is not None else DEFAULT_DURATION[scenario]
    if duration_s <= 0:
        parser.error("--duration must be positive")
    if scenario == "recovery" and duration_s < 90:
        parser.error("recovery requires at least 90 seconds")
    if scenario == "soak" and duration_s < 600:
        parser.error("soak requires at least 600 seconds of post-warm-up window")

    input_actions: list[tuple[int, list[str]]] | None = None
    input_meta: dict | None = None
    if args.input_script:
        if scenario == "recovery":
            parser.error("--input-script is not supported with recovery (it drives HOME/relaunch itself)")
        try:
            input_actions = load_input_script(Path(args.input_script))
        except (OSError, ValueError) as exc:
            parser.error(f"--input-script: {exc}")
        input_meta = {"path": str(Path(args.input_script)), "actions": len(input_actions)}

    adb_bin = find_adb()
    package = resolve_package(args.package)
    print(f"Scenario: {scenario}  |  target: {package}  |  window: {duration_s}s")

    verify_config_names(package)
    adb = [adb_bin] + (["-s", args.serial] if args.serial else [])
    require_device(adb)

    stamp = _dt.datetime.now().strftime("%Y%m%d-%H%M%S")
    suffix = f"-{args.label}" if args.label else ""
    out_dir = Path(args.out) if args.out else REPO_ROOT / "device_evidence" / f"{stamp}-{scenario}{suffix}"
    out_dir.mkdir(parents=True, exist_ok=True)
    print(f"Writing evidence to {out_dir}")
    write_meta(
        adb = adb,
        out_dir = out_dir,
        package = package,
        scenario = scenario,
        duration_s = duration_s,
        warmup_s = args.warmup if scenario == "soak" else 0,
        segments_s = SOAK_SEGMENTS_S if scenario == "soak" else (),
        device_class=args.device_class,
        input_script=input_meta,
    )

    # Point-in-time readings that do not depend on the scenario.
    write_checked(out_dir / "display.txt", run(adb + ["shell", "dumpsys", "display"]), "dumpsys display")
    surfaceflinger_latency(adb, out_dir, package)

    logcat = Logcat(adb, out_dir / "logcat.txt")
    input_script = InputScript(adb, input_actions) if input_actions else None

    with logcat:
        if scenario == "coldstart":
            require_installed(package, adb)
            # The whole point: nothing interesting may happen before the streams are running.
            run(adb + ["shell", "am", "force-stop", package], capture=False)
            logcat.start()
            # A force-stopped package has no live process to sample.
            write_optional(out_dir / "meminfo_before.txt", "", "coldstart: process intentionally stopped")
            write_checked(out_dir / "thermal_before.txt", run(adb + ["shell", "dumpsys", "thermalservice"]), "thermal state (before)")
            deadline = start_trace(adb, duration_s)
            print("  launching app (cold)")
            run(adb + ["shell", "monkey", "-p", package, "-c", "android.intent.category.LAUNCHER", "1"],
                capture=False)
            if input_script is not None:
                input_script.start()
            stop_trace(adb, out_dir, deadline)
            stop_input_script(input_script, out_dir, input_meta)
            snapshot(adb, out_dir, "after", package)
            text = logcat.stop()

        elif scenario == "recovery":
            require_running(package, adb)
            logcat.start()
            snapshot(adb, out_dir, "before", package)
            deadline = start_trace(adb, duration_s)

            # Latch memory pressure deterministically. This is the only way to exercise the latch and
            # its single clear path without waiting for the system to run out of memory.
            print("  latching memory pressure (am send-trim-memory RUNNING_LOW)")
            run(adb + ["shell", "am", "send-trim-memory", package, "RUNNING_LOW"], capture=False)
            if not wait_for_logcat_marker(out_dir / "logcat.txt", LATCH_MARKER, 20, "pressure latch"):
                die(
                    "the trim was sent but the engine never logged a pressure latch.\n"
                    "        `am send-trim-memory` may be unavailable on this build, or the level was not\n"
                    "        treated as genuine pressure. Without the latch there is no degradation and no\n"
                    "        recovery to observe - do not treat this run as evidence."
                )
            print("  latch confirmed; letting the ladder run")
            time.sleep(min(30, duration_s // 3))

            # The only production clear path is CameraController.onResume, i.e. the foreground boundary.
            print("  backgrounding then foregrounding to clear the latch")
            run(adb + ["shell", "input", "keyevent", "KEYCODE_HOME"], capture=False)
            time.sleep(3)
            run(adb + ["shell", "monkey", "-p", package, "-c", "android.intent.category.LAUNCHER", "1"],
                capture=False)
            time.sleep(3)
            if not wait_for_logcat_marker(out_dir / "logcat.txt", "Memory pressure cleared", 20, "clear"):
                print("  NOTE: no clear observed - the latch may persist; that is itself a finding")
            if wait_for_logcat_marker(out_dir / "logcat.txt", PROMOTION_MARKER, 5, "promotion"):
                print("  promotion observed after the clear")
            else:
                print("  NOTE: no promotion observed yet; the run may need to be longer")

            stop_trace(adb, out_dir, deadline)
            snapshot(adb, out_dir, "after", package)
            text = logcat.stop()

        elif scenario == "soak":
            require_running(package, adb)
            logcat.start()
            snapshot(adb, out_dir, "before", package)
            warmup_s = args.warmup
            print(f"  settling for {warmup_s}s before t=0")
            time.sleep(max(0, warmup_s))
            if input_script is not None:
                input_script.start()

            start = time.monotonic()
            marks = []
            for offset_s in SOAK_SEGMENTS_S:
                delay = start + offset_s - time.monotonic()
                if delay > 0:
                    time.sleep(delay)
                tag = f"t{offset_s:03d}"
                print(f"  soak segment {tag} ({offset_s}s)")
                snapshot(adb, out_dir, f"{tag}_before", package)
                deadline = start_trace(adb, SOAK_TRACE_S)
                trace_name = f"device_{tag}.pftrace"
                stop_trace(adb, out_dir, deadline, filename=trace_name)
                snapshot(adb, out_dir, f"{tag}_after", package)
                marks.append({
                    "offset_s": offset_s,
                    "trace": trace_name,
                    "wall": _dt.datetime.now().isoformat(timespec="seconds"),
                })
            stop_input_script(input_script, out_dir, input_meta)
            (out_dir / "segments.json").write_text(json.dumps(marks, indent=2), encoding="utf-8")
            print("  wrote segments.json")
            snapshot(adb, out_dir, "after", package)
            text = logcat.stop()

        else:  # steady
            require_running(package, adb)
            logcat.start()
            snapshot(adb, out_dir, "before", package)
            deadline = start_trace(adb, duration_s)
            if input_script is not None:
                input_script.start()
            time.sleep(duration_s // 2)
            snapshot(adb, out_dir, "mid", package)
            stop_trace(adb, out_dir, deadline)
            stop_input_script(input_script, out_dir, input_meta)
            snapshot(adb, out_dir, "after", package)
            text = logcat.stop()

    # A capture with no XelvicPhase0 line is not evidence about the engine, whatever else it holds.
    if "XelvicPhase0" not in text:
        die("no XelvicPhase0 telemetry in the logcat - the app did not run instrumented during the window")
    print("  XelvicPhase0 telemetry present")
    if "PerformanceGovernor" not in text:
        print("  NOTE: no PerformanceGovernor lines - no degradation/promotion occurred in this window")

    print(f"\nCapture complete. Nothing was written that failed its own sanity check.\nEvidence: {out_dir}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
