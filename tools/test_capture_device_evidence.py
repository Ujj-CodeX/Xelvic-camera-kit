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
import json
import shutil
import subprocess
import tempfile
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


class MetaContractTest(unittest.TestCase):
    """P5.0: complete meta is scoreable; missing or legacy values are explicit UNSCORED."""

    PROPS = {
        "ro.product.model": "Pixel 7",
        "ro.build.fingerprint": "google/panther/panther:14/AP2A/123456:user/release-keys",
        "ro.build.version.sdk": "34",
        "ro.soc.model": "Tensor G2",
        "ro.hardware.chipname": None,
        "ro.board.platform": "gs201",
    }
    SETTINGS = {
        "screen_brightness": "128",
        "screen_brightness_mode": "0",
        "min_refresh_rate": "60.0",
        "peak_refresh_rate": "60.0",
        "airplane_mode_on": "1",
    }
    BATTERY = "Current Battery Service state:\n  AC powered: false\n  USB powered: true\n  level: 80\n  status: 2\n"
    THERMAL = "Thermal Status: 0\n"
    MEMINFO = "MemTotal:        8000000 kB\nMemFree:         1000000 kB\n"

    def _fake_optional(self, overrides=None):
        overrides = overrides or {}

        def fake(args):
            if "getprop" in args:
                key = args[-1]
                if key in overrides:
                    return overrides[key]
                value = self.PROPS.get(key)
                return None if value is None else value + "\n"
            if "settings" in args and "get" in args:
                key = args[-1]
                if key in overrides:
                    return overrides[key]
                return self.SETTINGS.get(key, "null\n")
            if "dumpsys" in args and "battery" in args:
                return overrides.get("battery", self.BATTERY)
            if "dumpsys" in args and "thermalservice" in args:
                return overrides.get("thermalservice", self.THERMAL)
            if "cat" in args and "/proc/meminfo" in args:
                return overrides.get("meminfo", self.MEMINFO)
            if "nproc" in args:
                return overrides.get("nproc", "8\n")
            if "wm" in args:
                return "Physical size: 1080x2400\n"
            return None

        return fake

    def _write_meta(self, out_dir, scenario="steady", device_class="mid", overrides=None):
        fake_apk = {
            "exists": True, "size": 1234, "mtime": "2026-12-21T12:00:00", "sha256": "a" * 64,
        }
        with mock.patch.object(capture, "run_optional", side_effect=self._fake_optional(overrides)), \
                mock.patch.object(capture, "_apk_identity", return_value=fake_apk), \
                mock.patch.object(capture, "_git_head", return_value="b" * 40):
            meta = capture.write_meta(
                ["adb"], out_dir, "com.aistudio.xelvic.krvpmz", scenario,
                30, 0, (), device_class=device_class,
            )
        return meta, json.loads((Path(out_dir) / "meta.json").read_text(encoding="utf-8"))

    def test_complete_meta_is_scoreable_and_self_consistent(self):
        with tempfile.TemporaryDirectory() as tmp:
            meta, written = self._write_meta(tmp, scenario="coldstart", device_class="entry")
        self.assertEqual(capture.META_SCHEMA, written["schema"])
        self.assertEqual("entry", written["device_class"])
        self.assertEqual("cold", written["conditions"]["start_mode"])
        self.assertEqual(128, written["conditions"]["brightness"])
        self.assertEqual(0, written["conditions"]["auto_brightness_mode"])
        self.assertEqual(60.0, written["conditions"]["refresh_min_hz"])
        self.assertEqual(60.0, written["conditions"]["refresh_max_hz"])
        self.assertEqual(1, written["conditions"]["airplane_mode"])
        self.assertEqual(80, written["conditions"]["battery_level"])
        self.assertTrue(written["conditions"]["battery_charging"])
        self.assertEqual(0, written["conditions"]["thermal_start"])
        self.assertEqual("Tensor G2", written["device"]["soc"])
        self.assertEqual(8000000, written["device"]["ram_total_kb"])
        self.assertEqual(8, written["device"]["cpu_cores"])
        self.assertEqual("a" * 64, written["build"]["apk_sha256"])
        self.assertEqual("b" * 40, written["build"]["git_commit"])
        self.assertTrue(written["scoreable"])
        self.assertEqual([], written["unscored_reasons"])
        self.assertEqual([], capture.validate_meta(written))
        self.assertTrue(written["preconditions"]["satisfied"])
        self.assertEqual([], written["preconditions"]["violations"])
        self.assertEqual("limited", written["scene_control"])
        self.assertIsNone(written["input_script"])
        self.assertEqual(meta, written)

    def test_missing_device_class_is_explicitly_unscored(self):
        with tempfile.TemporaryDirectory() as tmp:
            _, written = self._write_meta(tmp, device_class=None)
        self.assertIsNone(written["device_class"])
        self.assertFalse(written["scoreable"])
        self.assertIn("device_class is missing or not one of entry/mid/flagship", written["unscored_reasons"])

    def test_missing_condition_is_null_and_unscored_not_defaulted(self):
        with tempfile.TemporaryDirectory() as tmp:
            _, written = self._write_meta(tmp, overrides={"screen_brightness": "null\n"})
        self.assertIn("brightness", written["conditions"])
        self.assertIsNone(written["conditions"]["brightness"])
        self.assertEqual("warm", written["conditions"]["start_mode"])
        self.assertFalse(written["scoreable"])
        self.assertIn("conditions.brightness is null", written["unscored_reasons"])
        self.assertEqual(80, written["conditions"]["battery_level"])

    def test_missing_battery_and_thermal_readings_are_unscored(self):
        with tempfile.TemporaryDirectory() as tmp:
            _, written = self._write_meta(
                tmp, overrides={"battery": "", "thermalservice": "", "nproc": "", "meminfo": ""},
            )
        self.assertIsNone(written["conditions"]["battery_level"])
        self.assertIsNone(written["conditions"]["battery_charging"])
        self.assertIsNone(written["conditions"]["thermal_start"])
        self.assertIsNone(written["device"]["ram_total_kb"])
        self.assertIsNone(written["device"]["cpu_cores"])
        self.assertFalse(written["scoreable"])
        for reason in (
            "conditions.battery_level is null",
            "conditions.battery_charging is null",
            "conditions.thermal_start is null",
            "device.ram_total_kb is missing or invalid",
            "device.cpu_cores is missing or invalid",
        ):
            self.assertIn(reason, written["unscored_reasons"])

    def test_legacy_meta_is_reported_as_unscored_legacy_evidence(self):
        legacy = {
            "package": "com.aistudio.xelvic.krvpmz",
            "scenario": "steady",
            "started": "2026-12-12T12:13:20",
            "duration_s": 30,
            "warmup_s": 0,
            "segments_s": [],
            "device": {"model": "M2101K6G", "fingerprint": "xiaomi/foo", "sdk": "33"},
            "apk": {"path": "x", "exists": True, "size": 1, "mtime": "2026-12-12"},
        }
        reasons = capture.validate_meta(legacy)
        self.assertEqual(1, len(reasons))
        self.assertIn("legacy evidence", reasons[0])
        self.assertIn("device_class", reasons[0])

    def test_parsers_extract_or_return_none(self):
        self.assertEqual({"level": 80, "charging": True}, capture.parse_battery(self.BATTERY))
        self.assertEqual({"level": None, "charging": None}, capture.parse_battery(None))
        self.assertEqual(0, capture.parse_thermal_start(self.THERMAL))
        self.assertIsNone(capture.parse_thermal_start("no status line"))
        self.assertEqual(8000000, capture.parse_mem_total_kb(self.MEMINFO))
        self.assertIsNone(capture.parse_mem_total_kb(""))


class RunBundleContractTest(unittest.TestCase):
    """P5.0: bundle.json carries device key, build, ordered runs, conditions and limitations."""

    def _meta(self, scenario="steady", device_class="mid", sha="a" * 64):
        fingerprint = "google/panther/panther:14/AP2A/123456:user/release-keys"
        return {
            "schema": capture.META_SCHEMA,
            "package": "com.aistudio.xelvic.krvpmz",
            "scenario": scenario,
            "started": "2026-12-21T12:00:00",
            "duration_s": 30,
            "warmup_s": 0,
            "segments_s": [],
            "device_class": device_class,
            "device": {
                "model": "Pixel 7", "fingerprint": fingerprint, "sdk": "34",
                "soc": "Tensor G2", "hardware_chipname": None, "board_platform": "gs201",
                "ram_total_kb": 8000000, "cpu_cores": 8, "wm_size": None, "battery": None,
            },
            "conditions": {
                **{key: 1 for key in capture.REQUIRED_CONDITION_FIELDS},
                "start_mode": "cold" if scenario == "coldstart" else "warm",
            },
            "build": {"apk_sha256": sha, "apk_mtime": "2026-12-21T12:00:00", "git_commit": "b" * 40},
            "apk": {"path": "x", "exists": True, "size": 1, "mtime": "2026-12-21T12:00:00", "sha256": sha},
            "scoreable": True,
            "unscored_reasons": [],
        }

    def _write_run(self, root, name, meta):
        run_dir = root / name
        run_dir.mkdir(parents=True)
        (run_dir / "meta.json").write_text(json.dumps(meta), encoding="utf-8")
        return run_dir

    def test_complete_bundle_is_scoreable_and_ordered(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cold = self._write_run(root, "coldstart", self._meta("coldstart"))
            steady = self._write_run(root, "steady", self._meta("steady"))
            bundle = capture.write_bundle(root, [cold, steady], limitations=["scene_control=limited"])
            written = json.loads((root / "bundle.json").read_text(encoding="utf-8"))
        self.assertEqual(capture.BUNDLE_SCHEMA, written["schema"])
        self.assertEqual(["coldstart", "steady"], [r["scenario"] for r in written["runs"]])
        self.assertEqual(["coldstart", "steady"], [r["dir"] for r in written["runs"]])
        self.assertEqual("mid", written["device_key"]["device_class"])
        self.assertEqual("Pixel 7", written["device_key"]["model"])
        self.assertEqual("google/panther/p", written["device_key"]["fingerprint_prefix"])
        self.assertEqual("a" * 64, written["build"]["apk_sha256"])
        self.assertEqual(["scene_control=limited"], written["limitations"])
        self.assertIn("brightness", written["conditions_summary"])
        self.assertTrue(written["scoreable"])
        self.assertEqual([], written["unscored_reasons"])
        self.assertEqual([], capture.validate_bundle(written))
        self.assertEqual(bundle, written)

    def test_legacy_run_makes_bundle_unscored(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            legacy_dir = root / "legacy"
            legacy_dir.mkdir()
            (legacy_dir / "meta.json").write_text(json.dumps({
                "package": "com.aistudio.xelvic.krvpmz", "scenario": "steady",
                "device": {"model": "M2101K6G"}, "apk": {"exists": True},
            }), encoding="utf-8")
            capture.write_bundle(root, [legacy_dir])
            written = json.loads((root / "bundle.json").read_text(encoding="utf-8"))
        self.assertFalse(written["scoreable"])
        self.assertFalse(written["runs"][0]["scoreable"])
        self.assertTrue(any("legacy evidence" in r for r in written["unscored_reasons"]))

    def test_mixed_build_or_device_makes_bundle_unscored(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            first = self._write_run(root, "one", self._meta("steady"))
            second = self._write_run(root, "two", self._meta("soak", sha="c" * 64))
            capture.write_bundle(root, [first, second])
            written = json.loads((root / "bundle.json").read_text(encoding="utf-8"))
        self.assertFalse(written["scoreable"])
        self.assertTrue(any("build identity differs" in r for r in written["unscored_reasons"]))

    def test_missing_meta_is_explicitly_unscored(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            empty = root / "empty"
            empty.mkdir()
            capture.write_bundle(root, [empty])
            written = json.loads((root / "bundle.json").read_text(encoding="utf-8"))
        self.assertFalse(written["scoreable"])
        self.assertEqual(["meta.json is missing"], written["runs"][0]["unscored_reasons"])


class PreconditionAndInputContractTest(unittest.TestCase):
    """P5.1: preconditions are recorded as violations; input scripts are parsed and replayed."""

    def test_preconditions_record_violations_without_changing_conditions(self):
        conditions = {
            "brightness": 64,
            "auto_brightness_mode": 1,
            "refresh_min_hz": 60.0,
            "refresh_max_hz": 120.0,
            "airplane_mode": 0,
            "battery_level": 40,
            "battery_charging": False,
            "thermal_start": 0,
            "start_mode": "warm",
        }
        result = capture.evaluate_preconditions(conditions)
        self.assertFalse(result["satisfied"])
        joined = " | ".join(result["violations"])
        for fragment in ("brightness=64", "auto_brightness_mode=1", "not pinned",
                         "airplane_mode=0", "battery_level=40"):
            self.assertIn(fragment, joined)
        self.assertEqual(64, conditions["brightness"])

    def test_preconditions_accept_pinned_display30_as_pinned(self):
        conditions = {
            "brightness": 128, "auto_brightness_mode": 0,
            "refresh_min_hz": 30.0, "refresh_max_hz": 30.0, "airplane_mode": 1,
            "battery_level": 50, "battery_charging": True, "thermal_start": 0, "start_mode": "warm",
        }
        self.assertTrue(capture.evaluate_preconditions(conditions)["satisfied"])

    def test_input_script_parses_supported_actions_and_comments(self):
        actions = capture.parse_input_script(
            "# sweep the UI\n"
            "0 keyevent KEYCODE_WAKEUP\n"
            "250 tap 540 1200 # tap\n"
            "100 swipe 540 1600 540 900 400\n"
            "50 swipe 1 2 3 4\n"
        )
        self.assertEqual([
            (0, ["input", "keyevent", "KEYCODE_WAKEUP"]),
            (250, ["input", "tap", "540", "1200"]),
            (100, ["input", "swipe", "540", "1600", "540", "900", "400"]),
            (50, ["input", "swipe", "1", "2", "3", "4"]),
        ], actions)

    def test_input_script_rejects_invalid_lines(self):
        for text in (
            "",
            "tap 1 2\n",
            "-1 tap 0 0\n",
            "0 tap 1\n",
            "0 swipe 1 2 3\n",
            "0 swipe 1 2 3 4 0\n",
            "0 keyevent BAD;KEY\n",
            "0 unknown 1\n",
        ):
            with self.subTest(text=text):
                with self.assertRaises(ValueError):
                    capture.parse_input_script(text)

    def test_input_script_replay_reports_executed_and_failed(self):
        commands = []

        def runner(command):
            commands.append(command)
            return None if len(commands) == 2 else ""

        script = capture.InputScript(
            ["adb"], [(0, ["input", "tap", "1", "1"]), (10, ["input", "tap", "1", "1"])],
            command_runner=runner, sleeper=lambda _s: None,
        )
        result = script.replay()
        self.assertEqual({"executed": 1, "failed": 1}, result)
        self.assertEqual([["adb", "shell", "input", "tap", "1", "1"]] * 2, commands)

    def test_input_script_replay_honours_stop(self):
        executed = []
        script = capture.InputScript(
            ["adb"], [(1000, ["input", "keyevent", "KEYCODE_HOME"])],
            command_runner=lambda command: executed.append(command) or "",
            sleeper=lambda _s: True,
        )
        self.assertEqual({"executed": 0, "failed": 0}, script.replay())
        self.assertEqual([], executed)


if __name__ == "__main__":
    unittest.main(verbosity=2)