#!/usr/bin/env python3
"""Host-only tests for the Phase 5 matrix runner; no device or adb is needed."""

from __future__ import annotations

import importlib.util
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

_TOOLS = Path(__file__).resolve().parent
_MATRIX_PATH = _TOOLS / "run_phase5_matrix.py"
_spec = importlib.util.spec_from_file_location("run_phase5_matrix", _MATRIX_PATH)
matrix = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(matrix)
capture = matrix.capture


def complete_meta(scenario: str, device_class: str, **overrides) -> dict:
    meta = {
        "schema": capture.META_SCHEMA,
        "package": "com.aistudio.xelvic.krvpmz",
        "scenario": scenario,
        "started": "2026-12-21T12:00:00",
        "duration_s": 30,
        "warmup_s": 0,
        "segments_s": [],
        "device_class": device_class,
        "device": {
            "model": "Pixel 7", "fingerprint": "google/panther/panther:14/AP2A/123456:user/release-keys",
            "sdk": "34", "soc": "Tensor G2", "hardware_chipname": None, "board_platform": "gs201",
            "ram_total_kb": 8000000, "cpu_cores": 8, "wm_size": None, "battery": None,
        },
        "conditions": {
            "brightness": 128, "auto_brightness_mode": 0,
            "refresh_min_hz": 60.0, "refresh_max_hz": 60.0, "airplane_mode": 1,
            "battery_level": 80, "battery_charging": True, "thermal_start": 0,
            "start_mode": "cold" if scenario == "coldstart" else "warm",
        },
        "preconditions": {"satisfied": True, "violations": []},
        "scene_control": "limited",
        "input_script": None,
        "build": {
            "apk_sha256": "a" * 64, "apk_mtime": "2026-12-21T12:00:00", "git_commit": "b" * 40,
        },
        "apk": {
            "path": "x", "exists": True, "size": 1,
            "mtime": "2026-12-21T12:00:00", "sha256": "a" * 64,
        },
        "scoreable": True,
        "unscored_reasons": [],
    }
    meta.update(overrides)
    return meta


class MatrixPlanTest(unittest.TestCase):
    def test_documented_order_and_optional_display30(self):
        base = [step["name"] for step in matrix.build_steps(False)]
        self.assertEqual(["coldstart", "steady", "recovery", "steady-warm", "soak"], base)
        with_display = [step["name"] for step in matrix.build_steps(True)]
        self.assertEqual(
            ["coldstart", "steady", "recovery", "steady-warm", "steady-display30", "soak"],
            with_display,
        )
        warm = [step for step in matrix.build_steps(False) if step["name"] == "steady-warm"][0]
        self.assertEqual("warm", warm["label"])
        self.assertEqual(matrix.WARM_SETTLE_S, warm["settle_s"])

    def test_capture_command_carries_class_label_and_script(self):
        step = matrix.build_steps(False)[3]
        command = matrix.build_capture_command(
            step, Path("bundle"), "mid", package="com.example.app",
            serial="SER1", input_script=Path("input.txt"),
        )
        self.assertIn("--device-class", command)
        self.assertEqual("mid", command[command.index("--device-class") + 1])
        self.assertEqual("warm", command[command.index("--label") + 1])
        self.assertEqual("com.example.app", command[command.index("--package") + 1])
        self.assertEqual("SER1", command[command.index("--serial") + 1])
        self.assertEqual("input.txt", command[command.index("--input-script") + 1])
        self.assertTrue(command[command.index("--out") + 1].endswith("steady-warm"))

    def test_dry_run_needs_no_device(self):
        completed = subprocess.run(
            [sys.executable, str(_MATRIX_PATH), "--device-class", "mid", "--dry-run"],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )
        self.assertEqual(0, completed.returncode, completed.stderr)
        self.assertIn("coldstart -> steady -> recovery -> steady-warm -> soak", completed.stdout)
        self.assertIn("--device-class mid", completed.stdout)


class MatrixExecutionTest(unittest.TestCase):
    def _fake_runner(self, calls, *, fail_on=None, bad_meta_on=None):
        def runner(command):
            calls.append(command)
            out_dir = Path(command[command.index("--out") + 1])
            scenario = command[command.index("--scenario") + 1]
            device_class = command[command.index("--device-class") + 1]
            if fail_on and out_dir.name == fail_on:
                return 1
            out_dir.mkdir(parents=True, exist_ok=True)
            meta = complete_meta(scenario, device_class)
            if bad_meta_on and out_dir.name == bad_meta_on:
                meta["conditions"]["brightness"] = None
            (out_dir / "meta.json").write_text(json.dumps(meta), encoding="utf-8")
            return 0
        return runner

    def test_success_writes_ordered_scoreable_bundle(self):
        calls = []
        settles = []
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            code = matrix.run_matrix(
                root, "mid", command_runner=self._fake_runner(calls),
                sleeper=settles.append, warm_settle_s=60,
            )
            bundle = json.loads((root / "bundle.json").read_text(encoding="utf-8"))
            for name in ("coldstart", "steady", "recovery", "steady-warm", "soak"):
                self.assertTrue((root / name / "meta.json").is_file(), name)
        self.assertEqual(0, code)
        self.assertEqual(
            ["coldstart", "steady", "recovery", "steady-warm", "soak"],
            [run["dir"] for run in bundle["runs"]],
        )
        self.assertEqual(["coldstart", "steady", "recovery", "steady", "soak"],
                         [run["scenario"] for run in bundle["runs"]])
        self.assertTrue(bundle["scoreable"])
        self.assertEqual([], bundle["unscored_reasons"])
        self.assertEqual([], capture.validate_bundle(bundle))
        self.assertEqual(60, settles[0])
        self.assertIn("scene_control=limited", bundle["limitations"])
        self.assertEqual(
            ["coldstart", "steady", "recovery", "steady-warm", "soak"],
            bundle["matrix"]["expected_steps"],
        )
        self.assertEqual(bundle["matrix"]["expected_steps"], bundle["matrix"]["completed_steps"])
        self.assertIsNone(bundle["matrix"]["failed_step"])

    def test_failed_step_stops_and_marks_bundle_unscored(self):
        calls = []
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            code = matrix.run_matrix(
                root, "mid", command_runner=self._fake_runner(calls, fail_on="recovery"),
                sleeper=lambda _s: None,
            )
            bundle = json.loads((root / "bundle.json").read_text(encoding="utf-8"))
        self.assertEqual(1, code)
        ranks = [Path(call[call.index("--out") + 1]).name for call in calls]
        self.assertEqual(["coldstart", "steady", "recovery"], ranks)
        self.assertFalse(bundle["scoreable"])
        self.assertEqual("recovery", bundle["matrix"]["failed_step"])
        self.assertEqual(["coldstart", "steady"], bundle["matrix"]["completed_steps"])
        self.assertTrue(any("step recovery failed" in r for r in bundle["unscored_reasons"]))

    def test_unscored_meta_is_not_treated_as_success(self):
        calls = []
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            code = matrix.run_matrix(
                root, "mid", command_runner=self._fake_runner(calls, bad_meta_on="steady"),
                sleeper=lambda _s: None,
            )
            bundle = json.loads((root / "bundle.json").read_text(encoding="utf-8"))
        self.assertEqual(1, code)
        self.assertEqual("steady", bundle["matrix"]["failed_step"])
        self.assertFalse(bundle["scoreable"])
        self.assertTrue(any("meta is unscored" in r for r in bundle["unscored_reasons"]))

    def test_refuses_to_interleave_device_classes(self):
        calls = []
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            existing = root / "steady"
            existing.mkdir(parents=True)
            (existing / "meta.json").write_text(
                json.dumps(complete_meta("steady", "mid")), encoding="utf-8"
            )
            with self.assertRaises(matrix.MatrixError):
                matrix.run_matrix(
                    root, "entry", command_runner=self._fake_runner(calls),
                    sleeper=lambda _s: None,
                )
        self.assertEqual([], calls)

    def test_existing_bundle_class_also_blocks_other_class(self):
        calls = []
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "bundle.json").write_text(json.dumps({
                "schema": capture.BUNDLE_SCHEMA,
                "device_key": {"device_class": "flagship", "model": "X", "fingerprint_prefix": "x"},
            }), encoding="utf-8")
            with self.assertRaises(matrix.MatrixError):
                matrix.run_matrix(
                    root, "mid", command_runner=self._fake_runner(calls),
                    sleeper=lambda _s: None,
                )
        self.assertEqual([], calls)

    def test_display30_pins_and_restores_refresh(self):
        calls = []
        adb_commands = []

        def adb_runner(command):
            adb_commands.append(command)
            joined = " ".join(command)
            if "settings get system min_refresh_rate" in joined:
                return subprocess.CompletedProcess(command, 0, "60.0\n", "")
            if "settings get system peak_refresh_rate" in joined:
                return subprocess.CompletedProcess(command, 0, "60.0\n", "")
            return subprocess.CompletedProcess(command, 0, "", "")

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            code = matrix.run_matrix(
                root, "mid", include_display30=True,
                command_runner=self._fake_runner(calls),
                adb=["adb"], adb_runner=adb_runner,
                sleeper=lambda _s: None,
            )
            bundle = json.loads((root / "bundle.json").read_text(encoding="utf-8"))
        self.assertEqual(0, code)
        self.assertIn("steady-display30", bundle["matrix"]["completed_steps"])
        shell_commands = [cmd[2:] for cmd in adb_commands]
        self.assertIn(["settings", "put", "system", "peak_refresh_rate", "30.0"], shell_commands)
        self.assertIn(["settings", "put", "system", "min_refresh_rate", "30.0"], shell_commands)
        self.assertIn(["settings", "put", "system", "peak_refresh_rate", "60.0"], shell_commands)
        self.assertIn(["settings", "put", "system", "min_refresh_rate", "60.0"], shell_commands)
        self.assertLess(
            shell_commands.index(["settings", "put", "system", "min_refresh_rate", "30.0"]),
            shell_commands.index(["settings", "put", "system", "peak_refresh_rate", "60.0"]),
        )

    def test_display30_pin_failure_stops_and_restores(self):
        calls = []
        adb_commands = []

        def adb_runner(command):
            adb_commands.append(command)
            joined = " ".join(command)
            if "settings get system min_refresh_rate" in joined:
                return subprocess.CompletedProcess(command, 0, "60.0\n", "")
            if "settings get system peak_refresh_rate" in joined:
                return subprocess.CompletedProcess(command, 0, "60.0\n", "")
            if "settings put system peak_refresh_rate 30.0" in joined:
                return subprocess.CompletedProcess(command, 0, "", "")
            if "settings put system min_refresh_rate 30.0" in joined:
                return subprocess.CompletedProcess(command, 1, "", "denied")
            return subprocess.CompletedProcess(command, 0, "", "")

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            code = matrix.run_matrix(
                root, "mid", include_display30=True,
                command_runner=self._fake_runner(calls),
                adb=["adb"], adb_runner=adb_runner,
                sleeper=lambda _s: None,
            )
            bundle = json.loads((root / "bundle.json").read_text(encoding="utf-8"))
        self.assertEqual(1, code)
        self.assertEqual("steady-display30", bundle["matrix"]["failed_step"])
        self.assertFalse(bundle["scoreable"])
        # The prior values were restored after the failed pin.
        shell_commands = [cmd[2:] for cmd in adb_commands]
        self.assertIn(["settings", "put", "system", "peak_refresh_rate", "60.0"], shell_commands)


if __name__ == "__main__":
    unittest.main(verbosity=2)
