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
    python tools/capture_device_evidence.py --scenario steady
    python tools/capture_device_evidence.py --scenario coldstart --duration 45
    python tools/capture_device_evidence.py --scenario recovery --duration 90

Exit status is non-zero on any failure. Only `adb` is needed; no third-party Python packages.
"""

from __future__ import annotations

import argparse
import datetime as _dt
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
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


def write_meta(
    adb: list[str],
    out_dir: Path,
    package: str,
    scenario: str,
    duration_s: int,
    warmup_s: int,
    segments_s: tuple[int, ...] = (),
) -> None:
    """Machine-readable run identity; the prior ad-hoc sets could not say which build produced them."""
    def prop(name: str) -> str | None:
        value = run_optional(adb + ["shell", "getprop", name])
        return value.strip() if value is not None else None

    apk = REPO_ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
    meta = {
        "package": package,
        "scenario": scenario,
        "started": _dt.datetime.now().isoformat(timespec="seconds"),
        "duration_s": duration_s,
        "warmup_s": warmup_s,
        "segments_s": list(segments_s),
        "device": {
            "model": prop("ro.product.model"),
            "fingerprint": prop("ro.build.fingerprint"),
            "sdk": prop("ro.build.version.sdk"),
            "wm_size": (run_optional(adb + ["shell", "wm", "size"]) or "").strip() or None,
            "battery": (run_optional(adb + ["shell", "dumpsys", "battery"]) or "").strip() or None,
        },
        "apk": {
            "path": str(apk),
            "exists": apk.is_file(),
            "size": apk.stat().st_size if apk.is_file() else None,
            "mtime": _dt.datetime.fromtimestamp(apk.stat().st_mtime).isoformat() if apk.is_file() else None,
        },
    }
    (out_dir / "meta.json").write_text(json.dumps(meta, indent=2), encoding="utf-8")
    print("  wrote meta.json")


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
    args = parser.parse_args()

    scenario = args.scenario
    duration_s = args.duration if args.duration is not None else DEFAULT_DURATION[scenario]
    if duration_s <= 0:
        parser.error("--duration must be positive")
    if scenario == "recovery" and duration_s < 90:
        parser.error("recovery requires at least 90 seconds")
    if scenario == "soak" and duration_s < 600:
        parser.error("soak requires at least 600 seconds of post-warm-up window")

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
    )

    # Point-in-time readings that do not depend on the scenario.
    write_checked(out_dir / "display.txt", run(adb + ["shell", "dumpsys", "display"]), "dumpsys display")
    surfaceflinger_latency(adb, out_dir, package)

    logcat = Logcat(adb, out_dir / "logcat.txt")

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
            stop_trace(adb, out_dir, deadline)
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
            (out_dir / "segments.json").write_text(json.dumps(marks, indent=2), encoding="utf-8")
            print("  wrote segments.json")
            snapshot(adb, out_dir, "after", package)
            text = logcat.stop()

        else:  # steady
            require_running(package, adb)
            logcat.start()
            snapshot(adb, out_dir, "before", package)
            deadline = start_trace(adb, duration_s)
            time.sleep(duration_s // 2)
            snapshot(adb, out_dir, "mid", package)
            stop_trace(adb, out_dir, deadline)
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
