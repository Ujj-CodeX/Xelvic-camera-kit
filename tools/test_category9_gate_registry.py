#!/usr/bin/env python3
"""Host-only cross-check of tools/category9_gate_ids.json (Phase 5 P5.2)."""

from __future__ import annotations

import json
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
GATE_FILE = REPO_ROOT / "tools" / "category9_gate_ids.json"

EXPECTED_IDS = [
    "C9-LAT",
    "C9-FRAME-P95",
    "C9-RAM",
    "C9-RT-BYTES",
    "C9-THERMAL-KNEE",
    "C9-NO-OSCILLATION",
    "C9-AA-SHED",
    "C9-ANALYSIS-SHED",
    "C9-SOAK",
    "C9-RECLAIM",
    "C9-PENDING-BUFFER",
    "C9-INSTR-OVERHEAD",
]
GROUPS = {"LATENCY", "FRAME_BUDGET", "MEMORY", "THERMAL", "STABILITY", "ADAPTATION", "PREREQUISITE"}
AUTOMATION = {"HEADLESS_ONLY", "CI_AND_DEVICE", "DEVICE_ONLY", "BLOCKED"}
JVM_SOURCE_ROOTS = [
    REPO_ROOT / "app" / "src" / "test" / "java",
    REPO_ROOT / "app" / "src" / "test" / "kotlin",
    REPO_ROOT / "app" / "src" / "androidTest" / "java",
]


def load_gates() -> dict:
    return json.loads(GATE_FILE.read_text(encoding="utf-8"))


def gate_by_id(doc: dict, gate_id: str) -> dict:
    return next(gate for gate in doc["gates"] if gate["id"] == gate_id)


class GateRegistryTest(unittest.TestCase):
    def test_schema_and_exact_ids(self):
        doc = load_gates()
        self.assertEqual("xelvic.category9.gates/1", doc["schema"])
        self.assertEqual(EXPECTED_IDS, [gate["id"] for gate in doc["gates"]])
        self.assertEqual(len(EXPECTED_IDS), len(set(EXPECTED_IDS)))

    def test_every_gate_is_well_formed_and_groups_are_covered(self):
        doc = load_gates()
        seen_groups = set()
        for gate in doc["gates"]:
            self.assertIn(gate["group"], GROUPS, gate["id"])
            seen_groups.add(gate["group"])
            self.assertIn(gate["automation"], AUTOMATION, gate["id"])
            self.assertTrue(gate["source_scenario"], gate["id"])
            self.assertIsInstance(gate["thresholds"], dict, gate["id"])
            self.assertTrue(gate["thresholds"], f"{gate['id']} has no thresholds")
            self.assertIsInstance(gate["ci_tests"], list, gate["id"])
            self.assertIsInstance(gate["prerequisites"], list, gate["id"])
            if gate["automation"] in ("CI_AND_DEVICE", "HEADLESS_ONLY"):
                self.assertTrue(gate["ci_tests"], f"{gate['id']} has no CI test")
            if gate["automation"] == "BLOCKED":
                self.assertTrue(gate["prerequisites"], f"{gate['id']} names no prerequisite")
        self.assertEqual(GROUPS, seen_groups)

    def test_ci_links_resolve_to_real_tests(self):
        doc = load_gates()
        for gate in doc["gates"]:
            for test in gate["ci_tests"]:
                if test.endswith(".py"):
                    self.assertTrue((REPO_ROOT / test).is_file(), f"{gate['id']}: missing {test}")
                else:
                    self.assertTrue(test.startswith("com.example."), test)
                    class_name = test.rsplit(".", 1)[1]
                    suffix = class_name.replace(".", "/")
                    candidates = [
                        root / "com" / "example" / f"{suffix}.kt"
                        for root in JVM_SOURCE_ROOTS
                    ] + [
                        root / "com" / "example" / f"{suffix}.java"
                        for root in JVM_SOURCE_ROOTS
                    ]
                    self.assertTrue(
                        any(path.is_file() for path in candidates),
                        f"{gate['id']}: JVM test class {test} has no source file",
                    )

    def test_blocked_gates_are_the_known_two(self):
        doc = load_gates()
        blocked = [gate["id"] for gate in doc["gates"] if gate["automation"] == "BLOCKED"]
        self.assertEqual(["C9-PENDING-BUFFER", "C9-INSTR-OVERHEAD"], blocked)
        self.assertEqual(["buffer-queue-depth-signal"],
                         gate_by_id(doc, "C9-PENDING-BUFFER")["prerequisites"])
        self.assertEqual(["instrumentation-off-build"],
                         gate_by_id(doc, "C9-INSTR-OVERHEAD")["prerequisites"])

    def test_canonical_thresholds(self):
        doc = load_gates()
        self.assertEqual(
            {"lat_ms_max": 650}, gate_by_id(doc, "C9-LAT")["thresholds"]
        )
        self.assertEqual(
            {
                "p95_ms_max_mid": 33.0, "p95_ms_max_flagship": 16.6,
                "entry_min_fps_min": 15.0, "target_fps": 30.0,
            },
            gate_by_id(doc, "C9-FRAME-P95")["thresholds"],
        )
        self.assertEqual({"resident_ram_mb_max": 150}, gate_by_id(doc, "C9-RAM")["thresholds"])
        self.assertEqual({"rt_bytes_max_mb": 128}, gate_by_id(doc, "C9-RT-BYTES")["thresholds"])
        self.assertEqual(
            {"p99_delta_max_vsync": 1}, gate_by_id(doc, "C9-THERMAL-KNEE")["thresholds"]
        )
        self.assertEqual(
            {"dwell_ms": 3000, "stability_window_ms": 60000},
            gate_by_id(doc, "C9-NO-OSCILLATION")["thresholds"],
        )
        self.assertEqual(
            {"msaa_samples_after_shed": 1}, gate_by_id(doc, "C9-AA-SHED")["thresholds"]
        )
        self.assertEqual(
            {
                "analysis_sizes_px": [320, 256, 224],
                "default_floor_px": 320,
                "default_floor_deferred": True,
            },
            gate_by_id(doc, "C9-ANALYSIS-SHED")["thresholds"],
        )
        self.assertEqual(
            {"soak_p99_ratio_max": 1.10, "segments_s": [0, 120, 300, 480, 600]},
            gate_by_id(doc, "C9-SOAK")["thresholds"],
        )
        self.assertEqual(
            {"monotonic_reclaim_is_fail": True}, gate_by_id(doc, "C9-RECLAIM")["thresholds"]
        )
        self.assertEqual(
            {"max_oscillation": 0}, gate_by_id(doc, "C9-PENDING-BUFFER")["thresholds"]
        )
        self.assertEqual(
            {"cpu_p95_overhead_pct_max": 2.0, "golden_hash_identical": True},
            gate_by_id(doc, "C9-INSTR-OVERHEAD")["thresholds"],
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
