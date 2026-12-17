#!/usr/bin/env python3
"""Regression tests for the device-evidence capture tool.

Host-only: nothing here needs a device or adb. Run with:

    python -m unittest discover -s tools -p "test_*.py" -v      # or
    python tools/test_capture_device_evidence.py

The bug these lock out
----------------------
`dumpsys SurfaceFlinger --latency <layer>` failed with

    /system/bin/sh: syntax error: unexpected '('

because the layer name `SurfaceView[...](BLAST)#474684` was handed to `adb shell` unquoted. adb does
not execute the program itself: it passes a command string to the device's `/system/bin/sh`, which
parsed the parenthesis as shell syntax. Parentheses, brackets, spaces and `#` all appear in real
SurfaceFlinger layer names, so this is not an exotic input.
"""

from __future__ import annotations

import importlib.util
import shutil
import subprocess
import unittest
from pathlib import Path
from unittest import mock

_MODULE_PATH = Path(__file__).resolve().parent / "capture_device_evidence.py"
_spec = importlib.util.spec_from_file_location("capture_device_evidence", _MODULE_PATH)
capture = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(capture)


# Names taken from a real device's `dumpsys SurfaceFlinger --list` and from the device-2 Perfetto
# trace, plus the hostile cases. Every one must survive the remote shell as a single word.
LAYER_NAMES = [
    "SurfaceView[com.aistudio.xelvic.krvpmz/com.example.MainActivity]#1(BLAST Consumer)1",
    "SurfaceView[com.aistudio.xelvic.krvpmz/com.example.MainActivity](BLAST)#474684",
    "com.aistudio.xelvic.krvpmz/com.example.MainActivity#0",
    "name with spaces",
    "parens(inside)here",
    "brackets[0][1]",
    "hash#tail",
    "dollar$sign",
    "back`tick`",
    'double"quote',
    "single'quote",
    "back\\slash",
    "semi;colon",
    "pipe|and>redirect<",
    "star*glob?mark",
    "amp&ersand",
    "new\nline",
    "",
]


class ShellQuotingTest(unittest.TestCase):
    """`shq` must make any layer name safe for a POSIX shell, and change nothing else."""

    def test_identifiers_are_passed_through_unchanged(self):
        # Package names, intent categories and trim levels must keep their exact current behaviour,
        # or the W8 capture contracts shift underneath us.
        for value in (
            "com.aistudio.xelvic.krvpmz",
            "RUNNING_LOW",
            "android.intent.category.LAUNCHER",
            "--latency",
            "12345",
        ):
            self.assertEqual(value, capture.shq(value))

    def test_hostile_names_are_quoted(self):
        for name in LAYER_NAMES:
            if capture._SHELL_SAFE.match(name or ""):
                continue
            self.assertNotEqual(name, capture.shq(name), f"{name!r} must be quoted")

    def test_every_layer_name_round_trips_through_a_real_shell(self):
        """The strongest form of the test: hand it to sh and require the identical string back."""
        sh = shutil.which("sh")
        if not sh:
            self.skipTest("no POSIX sh on PATH to verify the round-trip")

        for name in LAYER_NAMES:
            quoted = capture.shq(name)
            completed = subprocess.run(
                [sh, "-c", f"printf '%s' {quoted}"],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            self.assertEqual(
                0, completed.returncode,
                f"{name!r} quoted as {quoted!r} is not valid shell syntax: {completed.stderr.strip()}",
            )
            self.assertEqual(
                name, completed.stdout,
                f"{name!r} quoted as {quoted!r} did not survive the shell intact",
            )

    def test_the_reportedly_failing_name_is_no_longer_a_syntax_error(self):
        name = "SurfaceView[com.aistudio.xelvic.krvpmz/com.example.MainActivity](BLAST)#474684"
        sh = shutil.which("sh")
        if not sh:
            self.skipTest("no POSIX sh on PATH to verify the round-trip")

        # Unquoted, this is the exact failure the user hit.
        broken = subprocess.run(
            [sh, "-c", f"true --latency {name}"], stderr=subprocess.PIPE, text=True
        )
        self.assertNotEqual(0, broken.returncode)
        self.assertIn("syntax error", broken.stderr.lower())

        # Quoted, the shell accepts it and yields the name as one word.
        completed = subprocess.run(
            [sh, "-c", f"printf '%s' --latency {capture.shq(name)}"],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )
        self.assertEqual(0, completed.returncode, completed.stderr)
        self.assertEqual(f"--latency{name}", completed.stdout)


class SurfaceFlingerProbeTest(unittest.TestCase):
    """The probe must quote the layer name and must not abort the capture when it fails."""

    def _run_probe(self, listing, latency_failure):
        issued = []

        def fake_run(args):
            issued.append(args)
            if "--list" in " ".join(args):
                return listing
            return None if latency_failure else "15000000\t0\t1\n"

        with mock.patch.object(capture, "run_optional", side_effect=fake_run), \
                mock.patch.object(capture, "write_optional") as writer:
            capture.surfaceflinger_latency(["adb"], Path("."), "com.aistudio.xelvic.krvpmz")
        return issued, writer

    def test_layer_name_is_quoted_as_one_word(self):
        layer = "SurfaceView[com.aistudio.xelvic.krvpmz/com.example.MainActivity](BLAST)#474684"
        issued, _ = self._run_probe(layer + "\n", latency_failure=False)

        latency_calls = [c for c in issued if any("--latency" in a for a in c)]
        self.assertTrue(latency_calls, "the latency probe was never issued")
        self.assertIn(
            capture.shq(layer), latency_calls[0][-1],
            "the layer name must reach the remote shell quoted",
        )
        self.assertNotIn(
            " --latency " + layer, latency_calls[0][-1],
            "the raw, unquoted name must never be handed to the device shell",
        )

    def test_a_failing_latency_command_does_not_abort_the_capture(self):
        # Supplementary evidence: an unavailable dump must be recorded, never fatal.
        _, writer = self._run_probe("SurfaceView[com.a/v]#1\n", latency_failure=True)
        writer.assert_called_once()

    def test_no_matching_layer_is_recorded_not_fatal(self):
        _, writer = self._run_probe("some.other.package/Layer#0\n", latency_failure=False)
        writer.assert_called_once()


class W8W9ContractTest(unittest.TestCase):
    """The capture contracts W8/W9 established must survive this change unchanged."""

    def test_package_resolves_to_the_application_id_never_the_namespace(self):
        self.assertEqual("com.aistudio.xelvic.krvpmz", capture.resolve_package(None))
        self.assertNotEqual("com.example", capture.resolve_package(None))

    def test_config_must_name_the_capture_package(self):
        capture.verify_config_names("com.aistudio.xelvic.krvpmz")  # must not raise
        with self.assertRaises(SystemExit):
            capture.verify_config_names("com.example")

    def test_trace_config_still_requests_the_w9_diagnostic_category(self):
        text = capture.PERFETTO_CONFIG.read_text(encoding="utf-8")
        self.assertIn('atrace_categories: "surfaceflinger"', text)

    def test_trace_config_still_uses_repeated_atrace_categories(self):
        text = capture.PERFETTO_CONFIG.read_text(encoding="utf-8")
        self.assertIn('atrace_categories: "sched"\n', text)
        self.assertNotIn('atrace_categories: "sched" "freq"', text)

    def test_wrong_package_marker_is_still_rejected(self):
        with self.assertRaises(SystemExit):
            capture.write_checked(Path("unused.txt"), "No process found for: com.example", "dumpsys meminfo")

    def test_every_scenario_is_known_and_has_a_default_duration(self):
        self.assertEqual({"steady", "coldstart", "recovery", "soak"}, set(capture.SCENARIOS))
        for scenario in capture.SCENARIOS:
            self.assertIn(scenario, capture.DEFAULT_DURATION)
        self.assertGreaterEqual(capture.DEFAULT_DURATION["soak"], 600)
        self.assertEqual((0, 120, 300, 480, 600), capture.SOAK_SEGMENTS_S)


if __name__ == "__main__":
    unittest.main(verbosity=2)