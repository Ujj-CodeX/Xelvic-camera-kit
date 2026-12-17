#!/usr/bin/env python3
"""Host-only tests for tools/analyze_soak.py."""

from __future__ import annotations

import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

_MODULE_PATH = Path(__file__).resolve().parent / "analyze_soak.py"
_spec = importlib.util.spec_from_file_location("analyze_soak", _MODULE_PATH)
analyze = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(analyze)


def report(p99: float, thermal: int, headroom: str, pss: float, reclaim: str = "UNAVAILABLE", kswapd: int = 0) -> str:
    return (
        "Phase 0 telemetry (monotonic FrameClock domain)\n"
        "  availability pageScanReclaim = " + reclaim + "\n"
        f"  frameIntervalMs p50=16.00 p95=17.00 p99={p99:.2f}\n"
        "  displayHz=60.00 cadenceMs=16.67 missedVsyncRatio=0.00\n"
        f"  thermalStatus={thermal}(LABEL) headroom={headroom}\n"
        f"  residentRamMb={pss:.2f} javaHeapMb=10.00 nativeHeapMb=20.00 scope=WHOLE_PROCESS\n"
        "  renderOwnerTargetBytes=0\n"
        f"  pgscanKswapdDelta={kswapd} pgscanDirectDelta=0 underReclaim=false\n"
        "  bottleneck=HEALTHY evidence=frame 16.0ms within cadence 16.7ms\n"
    )


class AnalyzeSoakTest(unittest.TestCase):

    def _run_dir(self) -> Path:
        tmp = Path(tempfile.mkdtemp(prefix="xelvic-soak-"))
        reports = []
        for i in range(10):
            headroom = "0.50" if i == 1 else "n/a"
            reports.append(report(20 + (i // 2) * 2, 2 if i >= 5 else 0, headroom, 140.0))
        (tmp / "logcat.txt").write_text("".join(reports), encoding="utf-8")
        (tmp / "segments.json").write_text(
            json.dumps([{"offset_s": o, "trace": f"t{o}.pftrace"} for o in (0, 120, 300, 480, 600)]),
            encoding="utf-8",
        )
        (tmp / "meminfo_t600_after.txt").write_text(
            "   100,000 K: Native Heap\n    50,000 K: EGL mtrack\n   TOTAL PSS: 200,000 K\n",
            encoding="utf-8",
        )
        return tmp

    def test_emits_segments_gates_and_headroom_evidence(self):
        result = analyze.analyze(self._run_dir())
        self.assertEqual(5, len(result["segments"]))
        self.assertEqual("NOT RUN", result["gates"]["D9"]["status"])
        self.assertEqual("PASS", result["gates"]["D8"]["status"])
        self.assertEqual("FAIL", result["gates"]["D14"]["status"])
        self.assertEqual("PASS", result["gates"]["D10"]["status"])
        self.assertEqual(1, len(result["headroom"]["transitions"]))
        self.assertEqual(6.0, result["headroom"]["transitions"][0]["lead_s"])
        self.assertIsNotNone(result["memory"]["unattributed_mb"])
        self.assertIn("UNAVAILABLE signals are NOT RUN", result["limitations"][2])

    def test_unavailable_reclaim_is_never_a_pass(self):
        result = analyze.analyze(self._run_dir())
        self.assertNotEqual("PASS", result["gates"]["D9"]["status"])

    def test_meminfo_decomposition_reports_unattributed(self):
        mem = analyze.parse_meminfo(self._run_dir() / "meminfo_t600_after.txt")
        self.assertAlmostEqual(195.3125, mem["total_pss_mb"], places=3)
        self.assertAlmostEqual(146.484375, mem["categories_mb"], places=3)
        self.assertAlmostEqual(48.828125, mem["unattributed_mb"], places=3)


if __name__ == "__main__":
    unittest.main(verbosity=2)
