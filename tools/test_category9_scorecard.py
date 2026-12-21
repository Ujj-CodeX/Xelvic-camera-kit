#!/usr/bin/env python3
"""Host-only tests for tools/category9_scorecard.py (Phase 5 P5.3)."""

from __future__ import annotations

import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

_TOOLS = Path(__file__).resolve().parent
_SCORECARD_PATH = _TOOLS / "category9_scorecard.py"
_spec = importlib.util.spec_from_file_location("category9_scorecard", _SCORECARD_PATH)
scorecard = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(scorecard)
capture = scorecard.capture


def conditions_ok(scenario: str = "steady") -> dict:
    return {
        "brightness": 128, "auto_brightness_mode": 0,
        "refresh_min_hz": 60.0, "refresh_max_hz": 60.0, "airplane_mode": 1,
        "battery_level": 80, "battery_charging": True, "thermal_start": 0,
        "start_mode": "cold" if scenario == "coldstart" else "warm",
    }


def complete_meta(scenario: str, device_class: str = "mid", input_script=True) -> dict:
    conditions = conditions_ok(scenario)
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
            "model": "Pixel 7",
            "fingerprint": "google/panther/panther:14/AP2A/123456:user/release-keys",
            "sdk": "34", "soc": "Tensor G2", "hardware_chipname": None,
            "board_platform": "gs201", "ram_total_kb": 8000000, "cpu_cores": 8,
            "wm_size": None, "battery": None,
        },
        "conditions": conditions,
        "preconditions": capture.evaluate_preconditions(conditions),
        "scene_control": "limited",
        "input_script": {"path": "input.txt", "actions": 2} if input_script else None,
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


def phase0_report(
    *, p50=16.0, p95=17.0, p99=20.0, pss=120.0, thermal=0, owner=0,
    engine=12_582_912, reclaim="MEASURED", kswapd=0, direct=0, lat=None,
    availability_lat="UNAVAILABLE",
) -> str:
    lines = [
        "Phase 0 telemetry (monotonic FrameClock domain)",
        f"  availability pageScanReclaim = {reclaim}",
        f"  availability latMs = {availability_lat}",
        f"  frameIntervalMs p50={p50:.2f} p95={p95:.2f} p99={p99:.2f}",
        "  displayHz=60.00 cadenceMs=16.67 missedVsyncRatio=0.00",
        f"  thermalStatus={thermal}(LABEL) headroom=n/a",
        f"  residentRamMb={pss:.2f} javaHeapMb=10.00 nativeHeapMb=20.00 scope=WHOLE_PROCESS",
        f"  engineOwnedGpuBytes={engine} rtPoolBytes={engine} textureCacheBytes=0",
        f"  renderOwnerTargetBytes={owner}",
        f"  pgscanKswapdDelta={kswapd} pgscanDirectDelta={direct} underReclaim=false",
        "  bottleneck=HEALTHY evidence=frame 16.0ms within cadence 16.7ms",
    ]
    if lat is not None and availability_lat == "MEASURED":
        within = "true" if lat < 650 else "false"
        lines.append(f"  latMs={lat:.2f} budgetMs=650.0 withinBudget={within} state=MEASURED")
    else:
        lines.append("  latMs=n/a budgetMs=650.0 withinBudget=n/a state=NOT_ARMED")
    return "\n".join(lines) + "\n"


def gov_line(message: str, timestamp: str | None = None) -> str:
    prefix = (timestamp + "  1 1 W ") if timestamp else ""
    return prefix + "PerformanceGovernor: " + message + "\n"


def make_bundle(
    root: Path,
    *,
    device_class: str = "mid",
    lat: float | None = 120.0,
    steady_p95: float = 17.0,
    steady_p99: float = 20.0,
    soak_first: float = 20.0,
    soak_last: float = 20.0,
    thermal_transition: bool = True,
    reclaim: str = "MEASURED",
    prerequisites=("category8-device-verification",),
    include_recovery: bool = True,
    include_soak: bool = True,
    include_coldstart: bool = True,
    trace_p95: float | None = None,
    aa_shed: bool = True,
) -> Path:
    root.mkdir(parents=True, exist_ok=True)
    dirs = []

    if include_coldstart:
        run = root / "coldstart"
        run.mkdir(exist_ok=True)
        (run / "meta.json").write_text(
            json.dumps(complete_meta("coldstart", device_class)), encoding="utf-8"
        )
        (run / "logcat.txt").write_text(
            phase0_report(lat=lat, availability_lat="MEASURED" if lat is not None else "UNAVAILABLE"),
            encoding="utf-8",
        )
        dirs.append(run)

    steady = root / "steady"
    steady.mkdir(exist_ok=True)
    (steady / "meta.json").write_text(
        json.dumps(complete_meta("steady", device_class)), encoding="utf-8"
    )
    steady_log = "".join(
        phase0_report(p95=steady_p95, p99=steady_p99, pss=120.0) for _ in range(3)
    )
    (steady / "logcat.txt").write_text(steady_log, encoding="utf-8")
    (steady / "meminfo_after.txt").write_text(
        "   100,000 K: Native Heap\n    20,000 K: EGL mtrack\n   TOTAL PSS: 122,880 K\n",
        encoding="utf-8",
    )
    if trace_p95 is not None:
        (steady / "trace_metrics.json").write_text(
            json.dumps({"frame_p95_ms": trace_p95}), encoding="utf-8"
        )
    dirs.append(steady)

    if include_recovery:
        recovery = root / "recovery"
        recovery.mkdir(exist_ok=True)
        (recovery / "meta.json").write_text(
            json.dumps(complete_meta("recovery", device_class)), encoding="utf-8"
        )
        recovery_log = phase0_report()
        recovery_log += gov_line("Memory pressure latched: level=15 (RUNNING_LOW) lowMemory=false")
        recovery_log += gov_line("Memory pressure: released 1024 bytes of pooled render targets")
        recovery_log += gov_line("Degraded Step 1b (demote:frameP95=50.0ms): analysis long edge -> 256px")
        recovery_log += gov_line("Degraded Step 1b (demote:frameP95=50.0ms): analysis long edge -> 224px")
        if aa_shed:
            recovery_log += gov_line("Degraded Step 1c (demote:frameP95=50.0ms): TAA disabled")
            recovery_log += gov_line("Degraded Step 1c (demote:frameP95=50.0ms): MSAA disabled")
            recovery_log += gov_line("Degraded Step 1d (demote:frameP95=50.0ms): OIT peel disabled")
            recovery_log += gov_line(
                "Degraded Step 2 (demote:frameP95=50.0ms): package tier -> B at 123456"
            )
        (recovery / "logcat.txt").write_text(recovery_log, encoding="utf-8")
        dirs.append(recovery)

    if include_soak:
        soak = root / "soak"
        soak.mkdir(exist_ok=True)
        (soak / "meta.json").write_text(
            json.dumps(complete_meta("soak", device_class)), encoding="utf-8"
        )
        reports = []
        for index in range(10):
            thermal = 2 if (thermal_transition and index >= 5) else 0
            p99 = soak_first if index < 5 else soak_last
            reclaim_line = reclaim
            kswapd = 5 if index == 0 else 0
            if reclaim_line == "UNAVAILABLE":
                kswapd = "n/a"
            reports.append(phase0_report(
                p99=p99, thermal=thermal, reclaim=reclaim_line, kswapd=kswapd,
                direct="n/a" if reclaim_line == "UNAVAILABLE" else 0,
            ))
        (soak / "logcat.txt").write_text("".join(reports), encoding="utf-8")
        dirs.append(soak)

    capture.write_bundle(
        root, dirs, limitations=["scene_control=limited"],
        extra={"prerequisites_satisfied": list(prerequisites)},
    )
    return root


def statuses(result: dict) -> dict:
    return {gate["id"]: gate["status"] for gate in result["gates"]}


class Category9ScorecardTest(unittest.TestCase):
    def test_all_pass_bundle(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_bundle(Path(tmp) / "bundle")
            result, exit_code = scorecard.score_path(root)
            written = json.loads((root / "scorecard.json").read_text(encoding="utf-8"))
            markdown = (root / "scorecard.md").read_text(encoding="utf-8")
        self.assertEqual(0, exit_code)
        self.assertEqual(result, written)
        self.assertEqual("PASS", result["status"])
        self.assertTrue(result["scoreable"])
        self.assertEqual([], result["unscored_reasons"])
        by_id = statuses(result)
        for gate_id in (
            "C9-LAT", "C9-FRAME-P95", "C9-RAM", "C9-RT-BYTES", "C9-THERMAL-KNEE",
            "C9-NO-OSCILLATION", "C9-AA-SHED", "C9-ANALYSIS-SHED", "C9-SOAK", "C9-RECLAIM",
        ):
            self.assertEqual("PASS", by_id[gate_id], gate_id)
        self.assertEqual("BLOCKED", by_id["C9-PENDING-BUFFER"])
        self.assertEqual("BLOCKED", by_id["C9-INSTR-OVERHEAD"])
        self.assertIn("# Category 9 Phase 5 scorecard", markdown)
        self.assertIn("C9-PENDING-BUFFER", markdown)
        self.assertIn("Limitations", markdown)

    def test_lat_fail_fails_exit_code(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_bundle(Path(tmp) / "bundle", lat=700.0)
            result, exit_code = scorecard.score_path(root)
        self.assertEqual(1, exit_code)
        self.assertEqual("FAIL", statuses(result)["C9-LAT"])
        self.assertEqual("FAIL", result["status"])

    def test_soak_p99_fail(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_bundle(Path(tmp) / "bundle", soak_first=20.0, soak_last=30.0)
            result, exit_code = scorecard.score_path(root)
        self.assertEqual(1, exit_code)
        self.assertEqual("FAIL", statuses(result)["C9-SOAK"])
        self.assertEqual("FAIL", result["status"])

    def test_missing_thermal_transition_is_not_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_bundle(Path(tmp) / "bundle", thermal_transition=False)
            result, _ = scorecard.score_path(root)
        gate = next(g for g in result["gates"] if g["id"] == "C9-THERMAL-KNEE")
        self.assertEqual("NOT RUN", gate["status"])
        self.assertIn("no thermal transition", gate["reason"])
        self.assertEqual("INCOMPLETE", result["status"])

    def test_miui_reclaim_unavailable_is_not_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_bundle(Path(tmp) / "bundle", reclaim="UNAVAILABLE")
            result, _ = scorecard.score_path(root)
        gate = next(g for g in result["gates"] if g["id"] == "C9-RECLAIM")
        self.assertEqual("NOT RUN", gate["status"])
        self.assertIn("UNAVAILABLE", gate["reason"])
        self.assertEqual("INCOMPLETE", result["status"])

    def test_pending_buffer_and_instr_overhead_are_blocked_and_never_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_bundle(Path(tmp) / "bundle")
            result, _ = scorecard.score_path(root)
        by_id = statuses(result)
        self.assertEqual("BLOCKED", by_id["C9-PENDING-BUFFER"])
        self.assertEqual("BLOCKED", by_id["C9-INSTR-OVERHEAD"])

    def test_aa_shed_blocked_without_category8_prerequisite(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_bundle(Path(tmp) / "bundle", prerequisites=())
            result, _ = scorecard.score_path(root)
        gate = next(g for g in result["gates"] if g["id"] == "C9-AA-SHED")
        self.assertEqual("BLOCKED", gate["status"])
        self.assertIn("category8-device-verification", gate["reason"])

    def test_legacy_meta_is_unscored_and_no_gate_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp)
            (run / "meta.json").write_text(json.dumps({
                "package": "com.aistudio.xelvic.krvpmz", "scenario": "steady",
                "device": {"model": "M2101K6G"}, "apk": {"exists": True},
            }), encoding="utf-8")
            (run / "logcat.txt").write_text(phase0_report(), encoding="utf-8")
            result, exit_code = scorecard.score_path(run)
        self.assertEqual(0, exit_code)
        self.assertEqual("UNSCORED", result["status"])
        self.assertFalse(result["scoreable"])
        self.assertTrue(any("legacy evidence" in r for r in result["unscored_reasons"]))
        for gate in result["gates"]:
            self.assertEqual("NOT RUN", gate["status"])

    def test_baseline_frame_metric_regression_fails_even_when_under_threshold(self):
        with tempfile.TemporaryDirectory() as tmp:
            first = make_bundle(Path(tmp) / "first")
            baseline_result, baseline_exit = scorecard.score_path(first)
            self.assertEqual(0, baseline_exit)
            baseline = json.loads((first / "scorecard.json").read_text(encoding="utf-8"))
            second = make_bundle(Path(tmp) / "second", steady_p95=30.0)
            result, exit_code = scorecard.score_path(second, baseline=baseline)
        self.assertEqual(1, exit_code)
        gate = next(g for g in result["gates"] if g["id"] == "C9-FRAME-P95")
        self.assertEqual("FAIL", gate["status"])
        self.assertTrue(gate.get("baseline_regression"))
        self.assertEqual("PASS", gate.get("original_status"))
        self.assertIn("baseline regression", gate["reason"])
        self.assertTrue(any(r["gate"] == "C9-FRAME-P95" for r in result["regressions"]))
        self.assertEqual("FAIL", result["status"])

    def test_baseline_pass_to_not_run_is_regression(self):
        with tempfile.TemporaryDirectory() as tmp:
            first = make_bundle(Path(tmp) / "first")
            scorecard.score_path(first)
            baseline = json.loads((first / "scorecard.json").read_text(encoding="utf-8"))
            partial = Path(tmp) / "partial"
            partial.mkdir()
            (partial / "meta.json").write_text(
                json.dumps(complete_meta("steady")), encoding="utf-8"
            )
            (partial / "logcat.txt").write_text(phase0_report(), encoding="utf-8")
            (partial / "meminfo_after.txt").write_text(
                "   TOTAL PSS: 122,880 K\n", encoding="utf-8"
            )
            result, exit_code = scorecard.score_path(partial, baseline=baseline)
        self.assertEqual(1, exit_code)
        gate = next(g for g in result["gates"] if g["id"] == "C9-LAT")
        self.assertEqual("FAIL", gate["status"])
        self.assertEqual("NOT RUN", gate.get("original_status"))
        self.assertTrue(gate.get("baseline_regression"))

    def test_partial_single_run_marks_missing_scenarios_not_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp)
            (run / "meta.json").write_text(
                json.dumps(complete_meta("steady")), encoding="utf-8"
            )
            (run / "logcat.txt").write_text(
                phase0_report() + gov_line("Degraded Step 1a (demote:x): tracker cadence -> 24Hz"),
                encoding="utf-8",
            )
            (run / "meminfo_after.txt").write_text(
                "   100,000 K: Native Heap\n   TOTAL PSS: 122,880 K\n", encoding="utf-8"
            )
            result, exit_code = scorecard.score_path(run)
        self.assertEqual(0, exit_code)
        by_id = statuses(result)
        self.assertEqual("PASS", by_id["C9-FRAME-P95"])
        self.assertEqual("PASS", by_id["C9-RAM"])
        self.assertEqual("PASS", by_id["C9-RT-BYTES"])
        self.assertEqual("NOT RUN", by_id["C9-LAT"])
        self.assertEqual("NOT RUN", by_id["C9-SOAK"])
        self.assertEqual("INCOMPLETE", result["status"])

    def test_trace_metrics_override_is_used_and_labeled(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_bundle(Path(tmp) / "bundle", steady_p95=50.0, trace_p95=12.0)
            result, _ = scorecard.score_path(root)
        gate = next(g for g in result["gates"] if g["id"] == "C9-FRAME-P95")
        self.assertEqual("PASS", gate["status"])
        self.assertEqual("trace_metrics.json", gate["source"])
        self.assertEqual(12.0, gate["metrics"]["frame_p95_ms"])



class ScorecardPublicationContractTest(unittest.TestCase):
    """P5.4: scorecard.md carries the full per-device publication header and blocks."""

    def test_markdown_carries_publication_sections(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_bundle(Path(tmp) / "bundle")
            result, _ = scorecard.score_path(root)
            markdown = (root / "scorecard.md").read_text(encoding="utf-8")
        self.assertIn(f"- Date: {result['date']}", markdown)
        self.assertIn("Device key: class=mid model=Pixel 7 fingerprint_prefix=google/panther/p", markdown)
        self.assertIn("Build: apk_sha256=" + "a" * 64, markdown)
        self.assertIn("## Conditions", markdown)
        self.assertIn("| brightness | 128 | pinned/recorded |", markdown)
        self.assertIn("## Run matrix", markdown)
        self.assertIn("Expected: coldstart, steady, recovery, steady-warm, soak", markdown)
        self.assertIn("Not run: steady-warm", markdown)
        self.assertIn("## Gates", markdown)
        self.assertIn("Measured vs criterion", markdown)
        self.assertIn("latMs=120.00 ms vs < 650 ms", markdown)
        self.assertIn("residentRamMb=120.00 MB vs <= 150 MB", markdown)
        self.assertIn("## Unresolved bugs and gaps (tracked, not fixed)", markdown)
        self.assertIn("BUG-01", markdown)
        self.assertIn("BUG-09", markdown)
        self.assertIn("S2-1", markdown)
        self.assertIn("## Limitations", markdown)
        self.assertIn("10-minute capture", markdown)
        self.assertIn("directional only", markdown)
        self.assertIn("Category 8 device verification", markdown)
        self.assertEqual(result["conditions"]["missing"], [])
        self.assertTrue(result["conditions"]["pinned"])
        self.assertEqual(["steady-warm"], result["run_matrix"]["not_run"])
        self.assertTrue(result["unresolved_bugs"])

    def test_missing_condition_is_flagged_in_markdown(self):
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp)
            meta = complete_meta("steady")
            meta["conditions"]["brightness"] = None
            (run / "meta.json").write_text(json.dumps(meta), encoding="utf-8")
            (run / "logcat.txt").write_text(phase0_report(), encoding="utf-8")
            result, _ = scorecard.score_path(run)
            markdown = (run / "scorecard.md").read_text(encoding="utf-8")
        self.assertIn("brightness", result["conditions"]["missing"])
        self.assertFalse(result["conditions"]["pinned"])
        self.assertIn("| brightness | null | MISSING |", markdown)
        self.assertIn("Missing conditions: brightness", markdown)

    def test_partial_run_matrix_lists_not_run_scenarios(self):
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp)
            (run / "meta.json").write_text(
                json.dumps(complete_meta("steady")), encoding="utf-8"
            )
            (run / "logcat.txt").write_text(phase0_report(), encoding="utf-8")
            result, _ = scorecard.score_path(run)
            markdown = (run / "scorecard.md").read_text(encoding="utf-8")
        self.assertEqual(["steady"], result["run_matrix"]["present"])
        self.assertEqual(
            ["coldstart", "recovery", "steady-warm", "soak"],
            result["run_matrix"]["not_run"],
        )
        self.assertIn("Not run: coldstart, recovery, steady-warm, soak", markdown)

    def test_each_device_class_produces_its_own_scorecard(self):
        for device_class, p95 in (("entry", 17.0), ("mid", 17.0), ("flagship", 15.0)):
            with self.subTest(device_class=device_class), tempfile.TemporaryDirectory() as tmp:
                root = make_bundle(
                    Path(tmp) / "bundle", device_class=device_class, steady_p95=p95,
                )
                result, exit_code = scorecard.score_path(root)
                markdown = (root / "scorecard.md").read_text(encoding="utf-8")
                self.assertEqual(0, exit_code)
                self.assertEqual(device_class, result["device_key"]["device_class"])
                self.assertEqual("PASS", statuses(result)["C9-FRAME-P95"])
                self.assertIn(f"class={device_class}", markdown)

    def test_publication_folder_contains_only_readme_until_device_runs_exist(self):
        root = Path(__file__).resolve().parent.parent
        folder = root / "docs" / "device_scorecards"
        self.assertTrue(folder.is_dir())
        files = sorted(path.name for path in folder.rglob("*") if path.is_file())
        self.assertEqual(["README.md"], files)
        readme = (folder / "README.md").read_text(encoding="utf-8")
        self.assertIn("One scorecard per device key", readme)
        self.assertIn("Three classes, not one", readme)
        self.assertIn("2026-12-12", readme)
        self.assertIn("BLOCKED", readme)



class BacklogReconciliationTest(unittest.TestCase):
    """P5.6: backlog, known BUG-09 failures, deferred items and hardware status in scorecard."""

    def test_unresolved_backlog_includes_bugs_07_08_deferred_and_hardware(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_bundle(Path(tmp) / "bundle")
            result, _ = scorecard.score_path(root)
            markdown = (root / "scorecard.md").read_text(encoding="utf-8")
        items = {item["id"]: item for item in result["unresolved_bugs"]}
        for bug in ("BUG-01", "BUG-02", "BUG-03", "BUG-04", "BUG-05", "BUG-06",
                    "BUG-07", "BUG-08", "BUG-09"):
            self.assertIn(bug, items)
        self.assertEqual("not_applicable", items["BUG-07"]["category"])
        self.assertEqual("not_applicable", items["BUG-08"]["category"])
        self.assertIn("no repository bug record", items["BUG-07"]["status"].lower())
        self.assertIn("4 known Category9Bug09CameraTransformUnitTest failures",
                      items["BUG-09"]["status"])
        self.assertIn("S2-1", result["deferred_features"])
        self.assertIn("P4.6b", result["deferred_features"])
        for gate_id in ("CAT8-DEVICE", "D2/D11/D12", "D3", "D6", "D9", "D10",
                        "P4.2-RENDERDOC", "R6-ASTC-PARITY", "P4.6a-OVERDRAW"):
            self.assertIn(gate_id, result["outstanding_hardware_gates"])
        gate_ids = {gate["id"] for gate in result["gates"]}
        for item in result["unresolved_bugs"]:
            for gate_id in item.get("scorecard_gates", []):
                self.assertIn(gate_id, gate_ids, item["id"])
            self.assertTrue(item.get("phase5_treatment"), item["id"])
        self.assertIn("## Known test failures (retained, not masked)", markdown)
        self.assertIn("Category9Bug09CameraTransformUnitTest", markdown)
        self.assertIn("| BUG-07 | not_applicable |", markdown)
        self.assertIn("## Hardware validation prerequisites", markdown)

    def test_known_bug09_failure_is_recorded_unmasked(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_bundle(Path(tmp) / "bundle")
            result, _ = scorecard.score_path(root)
        self.assertEqual(1, len(result["known_test_failures"]))
        failure = result["known_test_failures"][0]
        self.assertEqual("com.example.Category9Bug09CameraTransformUnitTest",
                         failure["test_class"])
        self.assertEqual(4, failure["known_failures"])
        self.assertEqual("BUG-09", failure["tracked_by"])
        self.assertIn("unmasked", failure["status"])
        self.assertIn("no continue-on-error", failure["phase5_treatment"].lower())
        self.assertIn("A/B baseline", failure["cause"])

    def test_hardware_validation_prerequisites_reconcile_with_gate_statuses(self):
        with tempfile.TemporaryDirectory() as tmp:
            satisfied_root = make_bundle(Path(tmp) / "satisfied")
            satisfied, _ = scorecard.score_path(satisfied_root)
            blocked_root = make_bundle(Path(tmp) / "blocked", prerequisites=())
            blocked, _ = scorecard.score_path(blocked_root)
        sat = {item["prerequisite"]: item for item in satisfied["hardware_validation"]}
        blk = {item["prerequisite"]: item for item in blocked["hardware_validation"]}
        self.assertEqual("SATISFIED", sat["category8-device-verification"]["status"])
        self.assertEqual(
            [{"id": "C9-AA-SHED", "status": "PASS"}],
            sat["category8-device-verification"]["affected_gates"],
        )
        self.assertEqual("OUTSTANDING", blk["category8-device-verification"]["status"])
        self.assertEqual(
            [{"id": "C9-AA-SHED", "status": "BLOCKED"}],
            blk["category8-device-verification"]["affected_gates"],
        )
        self.assertEqual("OUTSTANDING", sat["instrumentation-off-build"]["status"])
        self.assertEqual("OUTSTANDING", sat["buffer-queue-depth-signal"]["status"])
        self.assertEqual("BLOCKED", statuses(satisfied)["C9-INSTR-OVERHEAD"])
        self.assertEqual("BLOCKED", statuses(satisfied)["C9-PENDING-BUFFER"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
