#!/usr/bin/env python3
"""Evaluate a Category 9 Phase 5 evidence bundle into `scorecard.json` + `scorecard.md`.

No adb call and no device is required. Inputs are either a bundle directory containing
`bundle.json` (from `tools/run_phase5_matrix.py`) or a single scenario directory containing
`meta.json` for a partial scorecard. Gate IDs and thresholds come from
`tools/category9_gate_ids.json`; soak parsing is reused from `tools/analyze_soak.py`.

Status vocabulary per gate: PASS, FAIL, NOT RUN, BLOCKED. A legacy or incomplete input is UNSCORED
at the scorecard level and no gate is PASS. An unavailable signal is NOT RUN, never PASS. A blocked
prerequisite stays BLOCKED, never PASS. Exit status is non-zero only when at least one gate is FAIL
(including a baseline regression), matching "a regression in any gate fails the run".
"""

from __future__ import annotations

import argparse
import datetime as _dt
import json
import math
import re
import statistics
import sys
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import analyze_soak  # noqa: E402
import capture_device_evidence as capture  # noqa: E402

GATE_FILE = TOOLS_DIR / "category9_gate_ids.json"
SCORECARD_SCHEMA = "xelvic.category9.scorecard/1"
PASS = "PASS"
FAIL = "FAIL"
NOT_RUN = "NOT RUN"
BLOCKED = "BLOCKED"
UNSCORED = "UNSCORED"
FRAME_METRIC_KEYS = ("frame_p95_ms", "frame_p99_ms", "p99_first_ms", "p99_last_ms")
STANDARD_MATRIX = ["coldstart", "steady", "recovery", "steady-warm", "soak"]
UNRESOLVED_ITEMS = [
    {"id": "BUG-01", "category": "bug",
     "status": "Fix in tree, headless tested; device acceptance pending",
     "phase5_treatment": "Release blocker note on every scorecard; device runs tagged to the fix build",
     "scorecard_gates": []},
    {"id": "BUG-02", "category": "bug",
     "status": "P4.1 half/quarter beauty in tree; device A/B pending",
     "phase5_treatment": "P4.8 A/B remains a device gate; no code change",
     "scorecard_gates": []},
    {"id": "BUG-03", "category": "bug",
     "status": "0.39 FW package calibration in tree; device visual acceptance pending",
     "phase5_treatment": "Recorded as pending; not re-calibrated",
     "scorecard_gates": []},
    {"id": "BUG-04", "category": "bug",
     "status": "Rigid anchor + opt-in adaptive damping in tree; device acceptance pending",
     "phase5_treatment": "Tracked; opt-in status unchanged",
     "scorecard_gates": []},
    {"id": "BUG-05", "category": "bug",
     "status": "Headless fix in tree; device verification outstanding",
     "phase5_treatment": "Tracked; part of BUG-02 A/B device check",
     "scorecard_gates": []},
    {"id": "BUG-06", "category": "bug",
     "status": "Headless fixes in tree; device acceptance pending",
     "phase5_treatment": "Tracked; still/photo parity remains Category 8 device-gate scope",
     "scorecard_gates": []},
    {"id": "BUG-07", "category": "not_applicable",
     "status": "No repository bug record or code reference found (no bug_07 document)",
     "phase5_treatment": "Explicitly recorded as not present in the current backlog; not a Phase-5 gate",
     "scorecard_gates": []},
    {"id": "BUG-08", "category": "not_applicable",
     "status": "No repository bug record or code reference found (no bug_08 document)",
     "phase5_treatment": "Explicitly recorded as not present in the current backlog; not a Phase-5 gate",
     "scorecard_gates": []},
    {"id": "BUG-09", "category": "bug",
     "status": "Headless fixes in tree; 4 known Category9Bug09CameraTransformUnitTest failures from the temporary pre-BUG-09 A/B baseline; real CameraX/HAL acceptance outstanding",
     "phase5_treatment": "Tracked; CI full-suite failures retained and unmasked; recovery/steady runs record lens-switch behaviour",
     "scorecard_gates": []},
    {"id": "S2-1", "category": "deferred",
     "status": "Floor separated; 256/224 reachable only when configured lower; default 320 deferred pending calibration",
     "phase5_treatment": "C9-ANALYSIS-SHED proves the configured floor; default-below-320 is not claimed",
     "scorecard_gates": ["C9-ANALYSIS-SHED"]},
    {"id": "P98", "category": "deferred",
     "status": "Step 5 preview-quality flag only; no render consumer",
     "phase5_treatment": "Recorded as known gap; not a Phase-5 gate",
     "scorecard_gates": []},
    {"id": "P4.6b", "category": "deferred",
     "status": "Beauty occlusion gate opt-in and disabled by default until device validation",
     "phase5_treatment": "Tracked; no enablement in Phase 5",
     "scorecard_gates": []},
    {"id": "RT-TRIM-ACCOUNTING", "category": "deferred",
     "status": "Temp-pool trim only; named targets and full RT byte accounting remain limitations",
     "phase5_treatment": "C9-RT-BYTES records measured owner bytes and the limitation",
     "scorecard_gates": ["C9-RT-BYTES"]},
    {"id": "CAT8-DEVICE", "category": "hardware_gate",
     "status": "Category 8 device verification outstanding",
     "phase5_treatment": "Blocks C9-AA-SHED device half and OIT cost claims",
     "scorecard_gates": ["C9-AA-SHED"]},
    {"id": "D2/D11/D12", "category": "hardware_gate",
     "status": "Instrumentation-off build absent",
     "phase5_treatment": "C9-INSTR-OVERHEAD stays BLOCKED",
     "scorecard_gates": ["C9-INSTR-OVERHEAD"]},
    {"id": "D3", "category": "hardware_gate",
     "status": "Disjoint handling needs an induced GPU clock change; not exercised",
     "phase5_treatment": "Not a pass/fail gate; scorecard records measured values and 'not exercised'",
     "scorecard_gates": []},
    {"id": "D6", "category": "hardware_gate",
     "status": "30 Hz display pin never run",
     "phase5_treatment": "Optional display30 scenario recorded; absence is a limitation, not PASS",
     "scorecard_gates": ["C9-FRAME-P95"]},
    {"id": "D9", "category": "hardware_gate",
     "status": "pageScanReclaim UNAVAILABLE on the MIUI reference device",
     "phase5_treatment": "C9-RECLAIM stays NOT RUN; requires readable counters",
     "scorecard_gates": ["C9-RECLAIM"]},
    {"id": "D10", "category": "hardware_gate",
     "status": "Thermal knee needs an observed transition; no induced transition run",
     "phase5_treatment": "C9-THERMAL-KNEE stays NOT RUN unless a transition occurs",
     "scorecard_gates": ["C9-THERMAL-KNEE"]},
    {"id": "P4.2-RENDERDOC", "category": "hardware_gate",
     "status": "RenderDoc/AGI transient load-store check not run on device",
     "phase5_treatment": "Outstanding hardware gate; headless invalidation tests remain the CI half",
     "scorecard_gates": []},
    {"id": "R6-ASTC-PARITY", "category": "hardware_gate",
     "status": "ASTC-vs-PNG device parity not run",
     "phase5_treatment": "Outstanding hardware gate; headless ASTC validation remains the CI half",
     "scorecard_gates": []},
    {"id": "P4.6a-OVERDRAW", "category": "hardware_gate",
     "status": "Device overdraw/UI cost check not run",
     "phase5_treatment": "Outstanding hardware gate; no overdraw claim",
     "scorecard_gates": []},
    {"id": "C9-PENDING-BUFFER", "category": "gap",
     "status": "No buffer-queue depth signal; GLSurfaceView exposes no queue depth",
     "phase5_treatment": "C9-PENDING-BUFFER stays BLOCKED, never PASS",
     "scorecard_gates": ["C9-PENDING-BUFFER"]},
    {"id": "SCRIPTED-CAMERA-MOTION", "category": "gap",
     "status": "No deterministic camera source; scripted UI input only",
     "phase5_treatment": "C9-FRAME-P95 records limited scene control and withholds PASS without scripted input",
     "scorecard_gates": ["C9-FRAME-P95"]},
]

KNOWN_TEST_FAILURES = [
    {
        "test_class": "com.example.Category9Bug09CameraTransformUnitTest",
        "suite": "Category9Bug09CameraTransformUnitTest",
        "known_failures": 4,
        "status": "known failing; retained and unmasked",
        "cause": "Temporary pre-BUG-09 device A/B baseline restored in CameraInputSurface.kt (commit 19d34e2)",
        "phase5_treatment": "CI runs the full layer unfiltered with no continue-on-error; tracked under BUG-09; no fix in P5.6",
        "tracked_by": "BUG-09",
    }
]


def _positive(value) -> float | None:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    number = float(value)
    return number if math.isfinite(number) and number > 0 else None


def load_gate_rules() -> list[dict]:
    doc = json.loads(GATE_FILE.read_text(encoding="utf-8"))
    if doc.get("schema") != "xelvic.category9.gates/1":
        raise ValueError("unexpected category9_gate_ids.json schema")
    return list(doc.get("gates", []))


def _load_run(run_dir: Path, scenario: str | None = None) -> dict:
    run_dir = Path(run_dir)
    meta = None
    meta_path = run_dir / "meta.json"
    if meta_path.is_file():
        try:
            parsed = json.loads(meta_path.read_text(encoding="utf-8"))
            meta = parsed if isinstance(parsed, dict) else None
        except (OSError, json.JSONDecodeError):
            meta = None
    logcat_path = run_dir / "logcat.txt"
    text = logcat_path.read_text(encoding="utf-8", errors="replace") if logcat_path.is_file() else ""
    return {
        "dir": run_dir,
        "dir_name": run_dir.name,
        "scenario": scenario or (meta.get("scenario") if meta else None),
        "meta": meta,
        "logcat": text,
        "logcat_exists": logcat_path.is_file(),
        "reports": analyze_soak.parse_reports(text) if text else [],
    }


def _build_identity(meta: dict | None) -> dict | None:
    if not isinstance(meta, dict):
        return None
    build = meta.get("build") if isinstance(meta.get("build"), dict) else {}
    return {
        "apk_sha256": build.get("apk_sha256"),
        "apk_mtime": build.get("apk_mtime"),
        "git_commit": build.get("git_commit"),
    }


def load_input(path: Path) -> dict:
    path = Path(path)
    bundle_path = path / "bundle.json"
    if bundle_path.is_file():
        try:
            bundle = json.loads(bundle_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            return {
                "input_kind": "bundle",
                "scoreable": False,
                "unscored_reasons": [f"bundle.json is unreadable: {exc}"],
                "device_key": None,
                "build": None,
                "conditions_summary": None,
                "prerequisites_satisfied": set(),
                "limitations": [],
                "runs": [],
            }
        eligible_reasons: list[str] = []
        if isinstance(bundle, dict):
            raw_unscored = bundle.get("unscored_reasons")
            if isinstance(raw_unscored, list):
                eligible_reasons.extend(str(reason) for reason in raw_unscored)
            if not bundle.get("scoreable", False):
                eligible_reasons.append("bundle is marked unscored")
            issues = capture.validate_bundle(bundle)
            if bundle.get("scoreable", False) and issues:
                eligible_reasons.extend(issues)
            # Legacy/unscored bundles are reported UNSCORED even if their reasons list is empty.
            if not bundle.get("scoreable", False) and not eligible_reasons:
                eligible_reasons.append("bundle is not scoreable")
        else:
            eligible_reasons.append("bundle.json is not a JSON object")
        reasons = list(dict.fromkeys(eligible_reasons))
        runs: list[dict] = []
        if isinstance(bundle, dict) and isinstance(bundle.get("runs"), list):
            for entry in bundle["runs"]:
                if not isinstance(entry, dict):
                    continue
                relative = entry.get("dir")
                if not isinstance(relative, str) or not relative:
                    continue
                runs.append(_load_run(path / relative, scenario=entry.get("scenario")))
        prereqs = bundle.get("prerequisites_satisfied") if isinstance(bundle, dict) else None
        limitations = bundle.get("limitations") if isinstance(bundle, dict) else None
        return {
            "input_kind": "bundle",
            "scoreable": isinstance(bundle, dict) and bool(bundle.get("scoreable")) and not reasons,
            "unscored_reasons": reasons,
            "device_key": bundle.get("device_key") if isinstance(bundle, dict) else None,
            "build": bundle.get("build") if isinstance(bundle, dict) else None,
            "conditions_summary": bundle.get("conditions_summary") if isinstance(bundle, dict) else None,
            "prerequisites_satisfied": set(prereqs) if isinstance(prereqs, list) else set(),
            "limitations": [str(item) for item in limitations] if isinstance(limitations, list) else [],
            "matrix": bundle.get("matrix") if isinstance(bundle, dict) and isinstance(bundle.get("matrix"), dict) else None,
            "runs": runs,
        }

    meta_path = path / "meta.json"
    if meta_path.is_file():
        try:
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            return {
                "input_kind": "single_run",
                "scoreable": False,
                "unscored_reasons": [f"meta.json is unreadable: {exc}"],
                "device_key": None,
                "build": None,
                "conditions_summary": None,
                "prerequisites_satisfied": set(),
                "limitations": ["partial scorecard: single scenario directory"],
                "runs": [],
            }
        reasons = capture.validate_meta(meta)
        run = _load_run(path)
        prereqs = meta.get("prerequisites_satisfied") if isinstance(meta, dict) else None
        return {
            "input_kind": "single_run",
            "scoreable": not reasons,
            "unscored_reasons": reasons,
            "device_key": capture.device_key_from_meta(meta) if isinstance(meta, dict) else None,
            "build": _build_identity(meta),
            "conditions_summary": meta.get("conditions") if isinstance(meta, dict) else None,
            "prerequisites_satisfied": set(prereqs) if isinstance(prereqs, list) else set(),
            "limitations": ["partial scorecard: single scenario directory"],
            "matrix": None,
            "runs": [run],
        }

    raise ValueError(f"no bundle.json or meta.json found in {path}")


def _load_trace_metrics(run_dir: Path) -> dict:
    path = Path(run_dir) / "trace_metrics.json"
    if not path.is_file():
        return {}
    try:
        parsed = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return {}
    return parsed if isinstance(parsed, dict) else {}


def _select_run(runs: list[dict], scenario: str) -> dict | None:
    candidates = [
        run for run in runs
        if run.get("scenario") == scenario and isinstance(run.get("meta"), dict)
    ]
    if not candidates:
        return None
    if scenario == "steady":
        for run in candidates:
            name = str(run.get("dir_name", "")).lower()
            if name == "steady" or not any(token in name for token in ("warm", "display30")):
                return run
    return candidates[0]


def _gate_result(rule: dict, status: str, reason: str, evidence: dict | None = None,
                 metrics: dict | None = None, source: str = "report_window") -> dict:
    return {
        "id": rule["id"],
        "group": rule["group"],
        "automation": rule["automation"],
        "status": status,
        "reason": reason,
        "evidence": evidence or {},
        "metrics": metrics or {},
        "source": source,
        "thresholds": rule.get("thresholds", {}),
    }


def _snippet(lines: list[str], needle: str) -> str | None:
    for line in lines:
        if needle in line:
            return line.strip()[:240]
    return None


def _logcat_time_ms(line: str) -> float | None:
    match = re.search(r"(\d{2})-(\d{2})\s+(\d{2}):(\d{2}):(\d{2})\.(\d+)", line)
    if not match:
        return None
    day = int(match.group(2))
    hours = int(match.group(3))
    minutes = int(match.group(4))
    seconds = float(f"{match.group(5)}.{match.group(6)}")
    return (day * 86400 + hours * 3600 + minutes * 60 + seconds) * 1000.0


def _governor_lines(run: dict) -> list[tuple[int, str]]:
    lines = []
    for index, line in enumerate(run.get("logcat", "").splitlines()):
        if "PerformanceGovernor" in line:
            lines.append((index, line))
    return lines


def _evaluate_lat(rule: dict, ctx: dict) -> dict:
    run = _select_run(ctx["runs"], "coldstart")
    if run is None:
        return _gate_result(rule, NOT_RUN, "coldstart scenario not in bundle", source="report_window")
    text = run["logcat"]
    if not text:
        return _gate_result(rule, NOT_RUN, "coldstart logcat is missing", source="report_window")
    blocks = text.split(analyze_soak.REPORT_MARKER)[1:]
    if not blocks:
        return _gate_result(rule, NOT_RUN, "coldstart has no Phase 0 telemetry report")
    availability = "absent"
    state = "absent"
    lines = text.splitlines()
    for block in blocks:
        avail_match = re.search(r"availability latMs = (\w+)", block)
        lat_match = re.search(
            r"latMs=([\d.]+|n/a)\s+budgetMs=([\d.]+|n/a)\s+withinBudget=(\w+|n/a)\s+state=(\w+)",
            block,
        )
        if avail_match:
            availability = avail_match.group(1)
        if lat_match:
            state = lat_match.group(4)
            value_text = lat_match.group(1)
            if value_text != "n/a" and state == "MEASURED" and availability == "MEASURED":
                value = float(value_text)
                limit = float(rule["thresholds"]["lat_ms_max"])
                status = PASS if value < limit else FAIL
                reason = (
                    f"latMs={value:.2f} ms within < {limit:.0f} ms hard budget"
                    if status == PASS else
                    f"latMs={value:.2f} ms exceeds < {limit:.0f} ms hard budget"
                )
                return _gate_result(
                    rule, status, reason,
                    evidence={
                        "lat_ms": value, "budget_ms": limit,
                        "availability": availability, "state": state,
                        "snippet": _snippet(lines, "latMs="),
                    },
                    metrics={"lat_ms": value},
                    source="report_window",
                )
    return _gate_result(
        rule, NOT_RUN,
        f"latMs unavailable (availability={availability}, state={state}); not a pass",
        evidence={"availability": availability, "state": state},
    )


def _evaluate_frame_p95(rule: dict, ctx: dict) -> dict:
    run = _select_run(ctx["runs"], "steady")
    if run is None:
        return _gate_result(rule, NOT_RUN, "steady scenario not in bundle")
    meta = run["meta"]
    preconditions = meta.get("preconditions")
    if not isinstance(preconditions, dict):
        preconditions = capture.evaluate_preconditions(meta.get("conditions"))
    if not preconditions.get("satisfied"):
        violations = preconditions.get("violations") or ["conditions incomplete"]
        return _gate_result(
            rule, NOT_RUN,
            "conditions not pinned; PASS withheld: " + "; ".join(str(v) for v in violations),
            evidence={"preconditions": preconditions},
        )
    if not meta.get("input_script"):
        return _gate_result(
            rule, NOT_RUN,
            "scripted input not recorded (scene_control=limited); PASS withheld",
            evidence={"scene_control": meta.get("scene_control", "limited")},
        )
    reports = run["reports"]
    if not reports:
        return _gate_result(rule, NOT_RUN, "XelvicPhase0 reports missing from steady logcat")
    trace = _load_trace_metrics(run["dir"])
    p95 = _positive(trace.get("frame_p95_ms"))
    source = "trace_metrics.json"
    if p95 is None:
        p95_values = [r["frame_p95"] for r in reports if r["frame_p95"] is not None]
        if not p95_values:
            return _gate_result(rule, NOT_RUN, "frameIntervalMs p95 unavailable")
        p95 = float(statistics.median(p95_values))
        source = "report_window"
    p99_values = [r["frame_p99"] for r in reports if r["frame_p99"] is not None]
    p99 = _positive(trace.get("frame_p99_ms"))
    if p99 is None and p99_values:
        p99 = max(p99_values)
    device_class = (ctx.get("device_key") or {}).get("device_class")
    thresholds = rule["thresholds"]
    evidence = {
        "device_class": device_class,
        "report_count": len(reports),
        "frame_p95_ms": p95,
        "source": source,
        "note": "report-window medians; Perfetto trace output is authoritative",
    }
    if device_class == "mid":
        limit = float(thresholds["p95_ms_max_mid"])
        status = PASS if p95 <= limit else FAIL
        reason = f"p95={p95:.2f} ms vs <= {limit:.1f} ms (mid)"
        return _gate_result(rule, status, reason, evidence=evidence,
                            metrics={"frame_p95_ms": p95}, source=source)
    if device_class == "flagship":
        limit = float(thresholds["p95_ms_max_flagship"])
        status = PASS if p95 <= limit else FAIL
        reason = f"p95={p95:.2f} ms vs <= {limit:.1f} ms (flagship)"
        return _gate_result(rule, status, reason, evidence=evidence,
                            metrics={"frame_p95_ms": p95}, source=source)
    if device_class == "entry":
        if p99 is None:
            return _gate_result(
                rule, NOT_RUN, "frame p99 unavailable for entry-level min FPS estimate",
                evidence=evidence, source=source,
            )
        min_fps = 1000.0 / p99
        floor = float(thresholds["entry_min_fps_min"])
        target = float(thresholds["target_fps"])
        status = PASS if min_fps > floor else FAIL
        evidence.update({"frame_p99_ms": p99, "min_fps_estimated": min_fps,
                         "target_fps": target})
        reason = (
            f"estimated min FPS={min_fps:.2f} (from worst p99={p99:.2f} ms) vs > {floor:.1f}; "
            f"{target:.0f} FPS target recorded"
        )
        return _gate_result(rule, status, reason, evidence=evidence,
                            metrics={"frame_p99_ms": p99}, source=source)
    return _gate_result(rule, NOT_RUN, f"device_class unavailable/invalid: {device_class!r}",
                        evidence=evidence, source=source)


def _find_meminfo(runs: list[dict]) -> dict:
    for run in runs:
        directory = Path(run["dir"])
        candidates = sorted(directory.glob("meminfo_*after.txt"), reverse=True)
        if not candidates:
            candidates = sorted(directory.glob("meminfo_*.txt"), reverse=True)
        if candidates:
            return analyze_soak.parse_meminfo(candidates[0])
    return analyze_soak.parse_meminfo(None)


def _evaluate_ram(rule: dict, ctx: dict) -> dict:
    relevant = [
        run for run in ctx["runs"]
        if run.get("scenario") in ("steady", "soak") and isinstance(run.get("meta"), dict)
    ]
    if not relevant:
        return _gate_result(rule, NOT_RUN, "no steady or soak scenario in bundle")
    values = [
        report["pss_mb"] for run in relevant for report in run["reports"]
        if report["pss_mb"] is not None
    ]
    if not values:
        return _gate_result(rule, NOT_RUN, "residentRamMb unavailable")
    max_pss = max(values)
    limit = float(rule["thresholds"]["resident_ram_mb_max"])
    decomposition = _find_meminfo(relevant)
    if max_pss > limit:
        return _gate_result(
            rule, FAIL, f"residentRamMb max={max_pss:.2f} MB exceeds <= {limit:.0f} MB",
            evidence={"resident_ram_mb_max": max_pss, "decomposition": decomposition},
        )
    if decomposition.get("total_pss_mb") is None and decomposition.get("categories_mb") is None:
        return _gate_result(
            rule, NOT_RUN,
            "residentRamMb present but PSS decomposition (meminfo) is missing; PASS withheld",
            evidence={"resident_ram_mb_max": max_pss, "decomposition": decomposition},
        )
    return _gate_result(
        rule, PASS, f"residentRamMb max={max_pss:.2f} MB <= {limit:.0f} MB",
        evidence={
            "resident_ram_mb_max": max_pss,
            "decomposition": decomposition,
            "note": "PSS scope is whole-process as reported by Phase 0",
        },
    )


def _evaluate_rt_bytes(rule: dict, ctx: dict) -> dict:
    engine_values: list[int] = []
    owner_values: list[int] = []
    trim_lines: list[str] = []
    for run in ctx["runs"]:
        if run.get("scenario") not in ("steady", "soak", "recovery"):
            continue
        for match in re.finditer(r"engineOwnedGpuBytes=(\d+)", run.get("logcat", "")):
            engine_values.append(int(match.group(1)))
        for report in run["reports"]:
            if report.get("owner_bytes") is not None:
                owner_values.append(int(report["owner_bytes"]))
        for line in run.get("logcat", "").splitlines():
            if "Memory pressure: released" in line:
                trim_lines.append(line.strip()[:240])
    if not engine_values:
        return _gate_result(
            rule, NOT_RUN,
            "engineOwnedGpuBytes unavailable; render-target byte contract cannot be evaluated",
            evidence={"owner_target_values": owner_values[:5]},
        )
    limit_mb = float(rule["thresholds"]["rt_bytes_max_mb"])
    limit_bytes = limit_mb * 1024 * 1024
    max_bytes = max(engine_values + owner_values)
    max_mb = max_bytes / (1024 * 1024)
    status = PASS if max_bytes <= limit_bytes else FAIL
    reason = (
        f"render-target bytes max={max_mb:.2f} MB vs <= {limit_mb:.0f} MB"
        if status == PASS else
        f"render-target bytes max={max_mb:.2f} MB exceeds <= {limit_mb:.0f} MB"
    )
    return _gate_result(
        rule, status, reason,
        evidence={
            "engine_owned_gpu_bytes_max": max(engine_values),
            "owner_target_bytes_max": max(owner_values) if owner_values else None,
            "max_mb": max_mb,
            "limit_mb": limit_mb,
            "pressure_trim_events": trim_lines[:5],
            "note": "named-target accounting is partial; temp-pool trim only",
        },
        metrics={"rt_bytes_mb": max_mb},
    )


def _soak_analysis(ctx: dict) -> tuple[dict | None, str | None]:
    if "_soak_cache" in ctx:
        cached = ctx["_soak_cache"]
        return cached[0], cached[1]
    run = _select_run(ctx["runs"], "soak")
    if run is None:
        result = (None, "soak scenario not in bundle")
    elif not run["logcat"]:
        result = (None, "soak logcat is missing")
    else:
        try:
            result = (analyze_soak.analyze(Path(run["dir"])), None)
        except SystemExit:
            result = (None, "soak logcat is missing")
        except (OSError, ValueError, KeyError) as exc:
            result = (None, f"soak analysis failed: {exc}")
    ctx["_soak_cache"] = result
    return result


def _evaluate_thermal_knee(rule: dict, ctx: dict) -> dict:
    analyzed, error = _soak_analysis(ctx)
    if analyzed is None:
        return _gate_result(rule, NOT_RUN, error or "soak analysis unavailable")
    gate = analyzed["gates"].get("D10", {})
    status = gate.get("status", NOT_RUN)
    if status not in (PASS, FAIL, NOT_RUN):
        status = NOT_RUN
    if status == NOT_RUN:
        return _gate_result(rule, NOT_RUN, gate.get("reason", "thermal transition not captured"),
                            evidence=gate)
    threshold = rule["thresholds"].get("p99_delta_max_vsync", 1)
    reason = (
        f"thermal transition p99 delta={gate.get('delta_ms', 0):.2f} ms <= "
        f"{threshold} vsync ({gate.get('one_vsync_ms', 0):.2f} ms)"
        if status == PASS else
        f"thermal transition p99 delta={gate.get('delta_ms', 0):.2f} ms exceeds "
        f"{threshold} vsync ({gate.get('one_vsync_ms', 0):.2f} ms)"
    )
    return _gate_result(rule, status, reason, evidence=gate)


def _evaluate_soak(rule: dict, ctx: dict) -> dict:
    analyzed, error = _soak_analysis(ctx)
    if analyzed is None:
        return _gate_result(rule, NOT_RUN, error or "soak analysis unavailable")
    segments = analyzed.get("segments", [])
    if len(segments) < 2:
        return _gate_result(rule, NOT_RUN, "fewer than two soak segments with p99")
    first = segments[0].get("frame_p99_ms")
    last = segments[-1].get("frame_p99_ms")
    source = "report_window"
    soak_run = _select_run(ctx["runs"], "soak")
    if soak_run is not None:
        trace = _load_trace_metrics(soak_run["dir"])
        trace_first = _positive(trace.get("soak_p99_first_ms"))
        trace_last = _positive(trace.get("soak_p99_last_ms"))
        if trace_first is not None and trace_last is not None:
            first, last, source = trace_first, trace_last, "trace_metrics.json"
    if first is None or last is None or first <= 0:
        return _gate_result(rule, NOT_RUN, "fewer than two soak segments with p99")
    ratio = last / first
    limit = float(rule["thresholds"]["soak_p99_ratio_max"])
    status = PASS if ratio <= limit else FAIL
    reason = (
        f"soak p99 t10/t0 ratio={ratio:.3f} <= {limit:.2f}"
        if status == PASS else
        f"soak p99 t10/t0 ratio={ratio:.3f} exceeds {limit:.2f}"
    )
    return _gate_result(
        rule, status, reason,
        evidence={
            "p99_first_ms": first, "p99_last_ms": last, "ratio": ratio, "segments": len(segments),
            "note": "logcat report-window medians; Perfetto traces remain the authoritative p99",
        },
        metrics={"p99_first_ms": first, "p99_last_ms": last},
        source=source,
    )


def _evaluate_reclaim(rule: dict, ctx: dict) -> dict:
    analyzed, error = _soak_analysis(ctx)
    if analyzed is None:
        return _gate_result(rule, NOT_RUN, error or "soak analysis unavailable")
    gate = analyzed["gates"].get("D9", {})
    status = gate.get("status", NOT_RUN)
    if status not in (PASS, FAIL, NOT_RUN):
        status = NOT_RUN
    if status == NOT_RUN:
        return _gate_result(rule, NOT_RUN, gate.get("reason", "pageScanReclaim unavailable"),
                            evidence=gate)
    reason = (
        f"segment reclaim deltas={gate.get('segment_deltas')} do not rise monotonically"
        if status == PASS else
        f"segment reclaim deltas={gate.get('segment_deltas')} rise monotonically"
    )
    return _gate_result(
        rule, status, reason,
        evidence={**gate, "monotonic_reclaim_is_fail":
                  rule["thresholds"].get("monotonic_reclaim_is_fail", True)},
    )


def _evaluate_oscillation(rule: dict, ctx: dict) -> dict:
    logs = [
        run for run in ctx["runs"]
        if run.get("scenario") in ("steady", "soak", "recovery")
        and run.get("logcat_exists") and run.get("logcat")
    ]
    if not logs:
        return _gate_result(rule, NOT_RUN, "no governor log available")
    events: list[dict] = []
    for run in logs:
        for _, line in _governor_lines(run):
            message = line.split("PerformanceGovernor", 1)[1].lstrip(": ").strip()
            if message.startswith("Degraded"):
                kind = "DEMOTE"
            elif message.startswith("Promoted"):
                kind = "PROMOTE"
            else:
                continue
            events.append({
                "run": run["scenario"],
                "type": kind,
                "time_ms": _logcat_time_ms(line),
                "line": message[:200],
            })
    window = float(rule["thresholds"].get("stability_window_ms", 60000))
    violations = []
    for index in range(len(events) - 2):
        a, b, c = events[index:index + 3]
        if a["type"] == b["type"] or b["type"] == c["type"]:
            continue
        if a["time_ms"] is not None and b["time_ms"] is not None and c["time_ms"] is not None:
            if c["time_ms"] - a["time_ms"] <= window:
                violations.append({"index": index, "span_ms": c["time_ms"] - a["time_ms"],
                                   "events": [a, b, c]})
        else:
            violations.append({"index": index, "span_ms": None, "events": [a, b, c]})
    if violations:
        return _gate_result(
            rule, FAIL,
            f"alternating demote/promote/demote cycle within {window:.0f} ms",
            evidence={"events": events[:20], "violations": violations[:5],
                      "dwell_ms": rule["thresholds"].get("dwell_ms")},
        )
    return _gate_result(
        rule, PASS,
        f"{len(events)} governor transition(s); no alternating cycle within {window:.0f} ms",
        evidence={
            "events": events[:20],
            "dwell_ms": rule["thresholds"].get("dwell_ms"),
            "stability_window_ms": window,
            "note": "headless 41/30 ms borderline proof is linked in the registry",
        },
    )


def _evaluate_aa_shed(rule: dict, ctx: dict) -> dict:
    for run in ctx["runs"]:
        if run.get("scenario") not in ("recovery", "steady", "soak"):
            continue
        lines = run.get("logcat", "").splitlines()
        taa = [i for i, line in enumerate(lines)
               if ("Degraded Step 1c" in line or "Degraded Thermal heavy" in line)
               and "TAA disabled" in line]
        msaa = [i for i, line in enumerate(lines)
                if ("Degraded Step 1c" in line or "Degraded Thermal heavy" in line)
                and "MSAA disabled" in line]
        if not taa and not msaa:
            continue
        if not taa or not msaa:
            return _gate_result(
                rule, NOT_RUN, "AA shed incomplete: TAA/MSAA not both observed",
                evidence={"scenario": run["scenario"],
                          "taa_disabled": bool(taa), "msaa_disabled": bool(msaa)},
            )
        if msaa[0] < taa[0]:
            return _gate_result(
                rule, FAIL, "MSAA disabled before TAA",
                evidence={"scenario": run["scenario"],
                          "taa_line": lines[taa[0]].strip()[:200],
                          "msaa_line": lines[msaa[0]].strip()[:200]},
            )
        oit = [i for i, line in enumerate(lines)
               if ("Degraded Step 1d" in line or "Degraded Thermal heavy" in line)
               and "OIT peel disabled" in line]
        tier = [i for i, line in enumerate(lines)
                if ("Degraded Step 2" in line or "Degraded Thermal heavy" in line)
                and "package tier ->" in line]
        if tier and (not oit or oit[0] > tier[0]):
            return _gate_result(
                rule, FAIL, "package tier demoted before the OIT step",
                evidence={"scenario": run["scenario"],
                          "tier_line": lines[tier[0]].strip()[:200],
                          "oit_line": lines[oit[0]].strip()[:200] if oit else None},
            )
        return _gate_result(
            rule, PASS,
            "TAA then MSAA shed on the live path; OIT step precedes package-tier demotion",
            evidence={
                "scenario": run["scenario"],
                "taa_line": lines[taa[0]].strip()[:200],
                "msaa_line": lines[msaa[0]].strip()[:200],
                "oit_line": lines[oit[0]].strip()[:200] if oit else None,
                "tier_line": lines[tier[0]].strip()[:200] if tier else None,
                "note": "headless proof pins MSAA samples=1 and TAA inactive; device cost A/B remains",
            },
        )
    return _gate_result(rule, NOT_RUN, "no AA shed event in capture")


def _evaluate_analysis_shed(rule: dict, ctx: dict) -> dict:
    observed: list[list] = []
    for run in ctx["runs"]:
        if run.get("scenario") not in ("recovery", "steady", "soak"):
            continue
        for match in re.finditer(r"analysis long edge -> (\d+)px", run.get("logcat", "")):
            observed.append([str(run["scenario"]), int(match.group(1))])
    if not observed:
        return _gate_result(rule, NOT_RUN, "no analysis-size shed event in capture")
    sizes = [size for _, size in observed]
    idx256 = sizes.index(256) if 256 in sizes else -1
    idx224 = sizes.index(224, idx256 + 1) if idx256 >= 0 and 224 in sizes[idx256 + 1:] else -1
    thresholds = rule["thresholds"]
    if idx224 >= 0:
        return _gate_result(
            rule, PASS, "analysis long edge reached 256 px then 224 px",
            evidence={
                "observed": observed,
                "analysis_sizes_px": thresholds.get("analysis_sizes_px"),
                "default_floor_px": thresholds.get("default_floor_px"),
                "default_floor_deferred": thresholds.get("default_floor_deferred"),
            },
        )
    if set(sizes).issubset({320}):
        reason = "default floor 320 deferral: 256/224 not observed"
    else:
        reason = f"analysis ladder did not reach 256 then 224 (observed={sizes})"
    return _gate_result(
        rule, NOT_RUN, reason,
        evidence={
            "observed": observed,
            "default_floor_px": thresholds.get("default_floor_px"),
            "default_floor_deferred": thresholds.get("default_floor_deferred"),
        },
    )


_HANDLERS = {
    "C9-LAT": _evaluate_lat,
    "C9-FRAME-P95": _evaluate_frame_p95,
    "C9-RAM": _evaluate_ram,
    "C9-RT-BYTES": _evaluate_rt_bytes,
    "C9-THERMAL-KNEE": _evaluate_thermal_knee,
    "C9-NO-OSCILLATION": _evaluate_oscillation,
    "C9-AA-SHED": _evaluate_aa_shed,
    "C9-ANALYSIS-SHED": _evaluate_analysis_shed,
    "C9-SOAK": _evaluate_soak,
    "C9-RECLAIM": _evaluate_reclaim,
}


def evaluate_gate(rule: dict, ctx: dict) -> dict:
    if rule.get("automation") == "BLOCKED":
        prereqs = [str(p) for p in rule.get("prerequisites", []) if str(p).strip()]
        reason = "blocked by prerequisite: " + ", ".join(prereqs) if prereqs else "blocked"
        return _gate_result(rule, BLOCKED, reason, source="registry")
    prerequisites = [str(p) for p in rule.get("prerequisites", []) if str(p).strip()]
    satisfied = ctx.get("prerequisites_satisfied", set())
    missing = [p for p in prerequisites if p not in satisfied]
    if missing:
        return _gate_result(
            rule, BLOCKED,
            "blocked: prerequisite(s) not satisfied: " + ", ".join(missing),
            evidence={"prerequisites": prerequisites, "satisfied": sorted(satisfied)},
            source="registry",
        )
    handler = _HANDLERS.get(rule.get("id"))
    if handler is None:
        return _gate_result(rule, NOT_RUN, f"no evaluator registered for {rule.get('id')}")
    return handler(rule, ctx)


def _counts(gates: list[dict]) -> dict:
    counts = {PASS: 0, FAIL: 0, NOT_RUN: 0, BLOCKED: 0}
    for gate in gates:
        status = gate.get("status")
        if status in counts:
            counts[status] += 1
    return counts


def _overall_status(gates: list[dict], scoreable: bool) -> str:
    if not scoreable:
        return UNSCORED
    counts = _counts(gates)
    if counts[FAIL] > 0:
        return FAIL
    if counts[NOT_RUN] > 0:
        return "INCOMPLETE"
    if counts[PASS] > 0:
        return PASS
    return "INCOMPLETE"


def _conditions_block(ctx: dict) -> dict:
    summary = ctx.get("conditions_summary") if isinstance(ctx.get("conditions_summary"), dict) else {}
    values: dict = {}
    missing: list[str] = []
    varying: list[str] = []
    for key in capture.REQUIRED_CONDITION_FIELDS:
        if key not in summary or summary.get(key) is None:
            values[key] = None
            missing.append(key)
        elif isinstance(summary.get(key), list):
            values[key] = summary[key]
            # start_mode is intentionally cold for coldstart and warm for the running scenarios.
            if key != "start_mode":
                varying.append(key)
        else:
            values[key] = summary.get(key)
    violations: list[str] = []
    for run in ctx.get("runs", []):
        meta = run.get("meta")
        if not isinstance(meta, dict):
            continue
        preconditions = meta.get("preconditions")
        if isinstance(preconditions, dict):
            for violation in preconditions.get("violations", []) or []:
                text = str(violation)
                if text not in violations:
                    violations.append(text)
        elif preconditions is None and "preconditions block missing" not in violations:
            violations.append("preconditions block missing")
    return {
        "summary": values,
        "missing": missing,
        "varying": varying,
        "precondition_violations": violations,
        "pinned": not missing and not varying and not violations,
    }


def _run_matrix(ctx: dict) -> dict:
    matrix = ctx.get("matrix") if isinstance(ctx.get("matrix"), dict) else None
    runs = ctx.get("runs", [])
    present = []
    for run in runs:
        if not isinstance(run.get("meta"), dict):
            continue
        label = (str(run.get("dir_name")) if ctx.get("input_kind") == "bundle"
                 else str(run.get("scenario")))
        if label and label not in present:
            present.append(label)
    if matrix is not None:
        expected = [str(step) for step in matrix.get("expected_steps", []) if str(step).strip()]
        completed = [str(step) for step in matrix.get("completed_steps", []) if str(step).strip()]
        failed_step = matrix.get("failed_step")
        include_display30 = bool(matrix.get("include_display30", False))
    else:
        include_display30 = any("display30" in name.lower() for name in present)
        expected = list(STANDARD_MATRIX) + (["steady-display30"] if include_display30 else [])
        completed = [label for label in present if label in expected]
        failed_step = None
    not_run = [step for step in expected if step not in present]
    return {
        "expected": expected,
        "present": present,
        "completed": completed,
        "not_run": not_run,
        "failed_step": failed_step,
        "include_display30": include_display30,
    }


def _measured_vs_criterion(gate: dict) -> str:
    status = gate.get("status")
    if status in (BLOCKED, NOT_RUN):
        return "not measured (blocked)" if status == BLOCKED else "not measured"
    gate_id = gate.get("id")
    evidence = gate.get("evidence") if isinstance(gate.get("evidence"), dict) else {}
    metrics = gate.get("metrics") if isinstance(gate.get("metrics"), dict) else {}
    thresholds = gate.get("thresholds") if isinstance(gate.get("thresholds"), dict) else {}

    def number(value) -> str:
        return f"{value:.2f}" if isinstance(value, (int, float)) else str(value)

    if gate_id == "C9-LAT" and evidence.get("lat_ms") is not None:
        return f"latMs={number(evidence['lat_ms'])} ms vs < {thresholds.get('lat_ms_max')} ms"
    if gate_id == "C9-FRAME-P95":
        if metrics.get("frame_p95_ms") is not None:
            device_class = evidence.get("device_class")
            limit = (thresholds.get("p95_ms_max_mid") if device_class == "mid"
                     else thresholds.get("p95_ms_max_flagship"))
            return f"p95={number(metrics['frame_p95_ms'])} ms vs <= {limit} ms ({device_class})"
        if metrics.get("frame_p99_ms") is not None:
            p99 = metrics["frame_p99_ms"]
            min_fps = 1000.0 / p99 if p99 else 0.0
            return (
                f"p99={number(p99)} ms -> est min FPS={number(min_fps)} vs > "
                f"{thresholds.get('entry_min_fps_min')}; target {thresholds.get('target_fps')} FPS"
            )
    if gate_id == "C9-RAM" and evidence.get("resident_ram_mb_max") is not None:
        return (
            f"residentRamMb={number(evidence['resident_ram_mb_max'])} MB vs <= "
            f"{thresholds.get('resident_ram_mb_max')} MB"
        )
    if gate_id == "C9-RT-BYTES" and evidence.get("max_mb") is not None:
        return f"RT bytes={number(evidence['max_mb'])} MB vs <= {thresholds.get('rt_bytes_max_mb')} MB"
    if gate_id == "C9-THERMAL-KNEE" and evidence.get("delta_ms") is not None:
        return (
            f"p99 delta={number(evidence['delta_ms'])} ms vs <= "
            f"{thresholds.get('p99_delta_max_vsync')} vsync ({number(evidence.get('one_vsync_ms'))} ms)"
        )
    if gate_id == "C9-NO-OSCILLATION":
        events = evidence.get("events") if isinstance(evidence.get("events"), list) else []
        window = thresholds.get("stability_window_ms", 60000)
        return (
            f"{len(events)} transition(s) vs no alternating cycle within {window} ms "
            f"(dwell {thresholds.get('dwell_ms')} ms)"
        )
    if gate_id == "C9-AA-SHED":
        if status == PASS:
            return "TAA->MSAA shed; OIT before package tier; live MSAA samples=1 / TAA inactive (headless)"
        return "AA shed sequence violated or incomplete"
    if gate_id == "C9-ANALYSIS-SHED":
        observed = evidence.get("observed") if isinstance(evidence.get("observed"), list) else []
        sizes = [item[1] for item in observed if isinstance(item, list) and len(item) > 1]
        return f"observed analysis sizes {sizes} vs reach 256 then 224"
    if gate_id == "C9-SOAK" and evidence.get("ratio") is not None:
        return f"p99 ratio={number(evidence['ratio'])} vs <= {thresholds.get('soak_p99_ratio_max')}"
    if gate_id == "C9-RECLAIM" and evidence.get("segment_deltas") is not None:
        return f"segment deltas={evidence.get('segment_deltas')} vs non-monotonic"
    if metrics:
        return _compact(metrics, 160) + " vs " + _compact(thresholds, 120)
    return "n/a"


def _evidence_reference(gate: dict) -> str:
    source = str(gate.get("source", "") or "")
    evidence = gate.get("evidence") if isinstance(gate.get("evidence"), dict) else {}
    if isinstance(evidence.get("snippet"), str) and evidence["snippet"]:
        detail = evidence["snippet"]
    elif evidence:
        detail = _compact(evidence, 180)
    else:
        detail = ""
    return " | ".join(part for part in (source, detail) if part)


def apply_baseline(result: dict, baseline: dict) -> None:
    """Apply PASS->non-PASS and >10% frame-metric regression rules in place."""
    if not isinstance(baseline, dict):
        raise ValueError("baseline must be a JSON object")
    base_key = baseline.get("device_key")
    current_key = result.get("device_key")
    if isinstance(base_key, dict) and isinstance(current_key, dict) and base_key != current_key:
        result["limitations"].append("baseline device key differs; regression comparison skipped")
        return
    base_gates = baseline.get("gates")
    if isinstance(base_gates, list):
        mapping = {g.get("id"): g for g in base_gates if isinstance(g, dict)}
    elif isinstance(base_gates, dict):
        mapping = base_gates
    else:
        return
    tolerance = 1.10
    for gate in result["gates"]:
        if gate.get("id") == "C9-SOAK":
            candidate = _positive(gate.get("thresholds", {}).get("soak_p99_ratio_max"))
            if candidate is not None:
                tolerance = candidate
            break
    regressions: list[dict] = []
    for gate in result["gates"]:
        base = mapping.get(gate.get("id"))
        if not isinstance(base, dict) or base.get("status") != PASS:
            continue
        if gate.get("status") != PASS:
            original = gate.get("status")
            gate["baseline_status"] = PASS
            gate["baseline_regression"] = True
            gate["original_status"] = original
            gate["status"] = FAIL
            gate["reason"] = f"{gate.get('reason', '')}; baseline regression: PASS -> {original}"
            regressions.append({
                "gate": gate.get("id"), "kind": "status",
                "baseline": PASS, "current": original,
            })
            continue
        base_metrics = base.get("metrics") if isinstance(base.get("metrics"), dict) else {}
        current_metrics = gate.get("metrics") if isinstance(gate.get("metrics"), dict) else {}
        for key in FRAME_METRIC_KEYS:
            baseline_value = _positive(base_metrics.get(key))
            current_value = _positive(current_metrics.get(key))
            if (baseline_value is not None and current_value is not None
                    and current_value > baseline_value * tolerance):
                original = gate.get("status")
                gate["baseline_status"] = PASS
                gate["baseline_regression"] = True
                gate["original_status"] = original
                gate["status"] = FAIL
                gate["reason"] = (
                    f"{gate.get('reason', '')}; baseline regression: {key} "
                    f"{current_value:.2f} > {tolerance:.2f}x baseline {baseline_value:.2f}"
                )
                regressions.append({
                    "gate": gate.get("id"), "kind": "metric", "metric": key,
                    "baseline": baseline_value, "current": current_value,
                    "tolerance": tolerance,
                })
                break
    result["regressions"] = regressions
    result["counts"] = _counts(result["gates"])
    result["status"] = _overall_status(result["gates"], bool(result.get("scoreable")))


def _hardware_validation(rules: list[dict], gates: list[dict], ctx: dict) -> list[dict]:
    status_by_id = {gate["id"]: gate["status"] for gate in gates}
    satisfied = ctx.get("prerequisites_satisfied", set())
    prereq_map: dict[str, list[str]] = {}
    for rule in rules:
        for prerequisite in rule.get("prerequisites", []):
            key = str(prerequisite)
            if key.strip():
                prereq_map.setdefault(key, []).append(rule["id"])
    return [
        {
            "prerequisite": prerequisite,
            "status": "SATISFIED" if prerequisite in satisfied else "OUTSTANDING",
            "affected_gates": [
                {"id": gate_id, "status": status_by_id.get(gate_id)}
                for gate_id in gate_ids
            ],
        }
        for prerequisite, gate_ids in sorted(prereq_map.items())
    ]


def build_scorecard(input_path: Path, baseline: dict | None = None) -> dict:
    ctx = load_input(Path(input_path))
    rules = load_gate_rules()
    if not ctx["scoreable"]:
        reasons = ctx["unscored_reasons"] or ["input is not scoreable"]
        gates = [
            _gate_result(
                rule, NOT_RUN,
                "UNSCORED: " + "; ".join(reasons[:3]),
                evidence={"unscored_reasons": reasons[:5]},
                source="unscored",
            )
            for rule in rules
        ]
    else:
        ctx["runs"] = ctx["runs"]
        gates = [evaluate_gate(rule, ctx) for rule in rules]
    limitations = list(dict.fromkeys(
        list(ctx.get("limitations", [])) + [
            "frame percentiles come from in-app XelvicPhase0 report windows unless "
            "trace_metrics.json supplies validated inputs; Perfetto trace output is authoritative",
            "UNAVAILABLE signals are NOT RUN; BLOCKED gates never PASS",
            "scene_control=limited: the camera scene cannot be scripted",
            "named-target render-target accounting is partial; memory-pressure trim covers the "
            "temp pool and owner-scoped idle targets",
            "soak gate uses a 10-minute capture (segments 0/2/5/8/10 min), not the reference's "
            "45-50 min drift window",
            "thresholds are not calibrated before a device run establishes a per-device baseline; "
            "reference FPS/precision magnitudes are directional only (game renderer, not a "
            "camera pipeline)",
            "Category 8 device verification remains a prerequisite for AA/OIT device gates",
        ]
    ))
    created = _dt.datetime.now().isoformat(timespec="seconds")
    conditions = _conditions_block(ctx)
    run_matrix = _run_matrix(ctx)
    hardware_validation = _hardware_validation(rules, gates, ctx)
    result = {
        "schema": SCORECARD_SCHEMA,
        "created": created,
        "date": created[:10],
        "input": str(Path(input_path)),
        "input_kind": ctx["input_kind"],
        "status": _overall_status(gates, ctx["scoreable"]),
        "scoreable": ctx["scoreable"],
        "unscored_reasons": ctx["unscored_reasons"],
        "device_key": ctx["device_key"],
        "build": ctx["build"],
        "conditions_summary": ctx["conditions_summary"],
        "conditions": conditions,
        "run_matrix": run_matrix,
        "runs": [
            {"scenario": run.get("scenario"), "dir": str(run.get("dir"))}
            for run in ctx["runs"]
        ],
        "gates": gates,
        "counts": _counts(gates),
        "regressions": [],
        "baseline": None,
        "limitations": limitations,
        "unresolved_bugs": UNRESOLVED_ITEMS,
        "known_test_failures": KNOWN_TEST_FAILURES,
        "deferred_features": [
            item["id"] for item in UNRESOLVED_ITEMS if item["category"] == "deferred"
        ],
        "outstanding_hardware_gates": [
            item["id"] for item in UNRESOLVED_ITEMS if item["category"] == "hardware_gate"
        ],
        "hardware_validation": hardware_validation,
    }
    if baseline is not None and ctx["scoreable"]:
        result["baseline"] = "supplied"
        apply_baseline(result, baseline)
    return result


def _md_escape(value: object) -> str:
    return str(value).replace("|", "\\|").replace("\n", " ")


def _compact(value: object, limit: int = 420) -> str:
    text = json.dumps(value, sort_keys=True, default=str)
    return text if len(text) <= limit else text[:limit - 3] + "..."


def render_markdown(result: dict) -> str:
    device = result.get("device_key") or {}
    build = result.get("build") or {}
    counts = result.get("counts", {})
    conditions = result.get("conditions") or {}
    run_matrix = result.get("run_matrix") or {}
    lines = [
        "# Category 9 Phase 5 scorecard",
        "",
        f"- Date: {result.get('date')}",
        f"- Input: `{result.get('input')}` ({result.get('input_kind')})",
        f"- Overall status: **{result.get('status')}**",
        f"- Counts: PASS={counts.get(PASS, 0)} FAIL={counts.get(FAIL, 0)} "
        f"NOT RUN={counts.get(NOT_RUN, 0)} BLOCKED={counts.get(BLOCKED, 0)}",
        f"- Device key: class={device.get('device_class')} model={device.get('model')} "
        f"fingerprint_prefix={device.get('fingerprint_prefix')}",
        f"- Build: apk_sha256={build.get('apk_sha256')} apk_mtime={build.get('apk_mtime')} "
        f"git_commit={build.get('git_commit')}",
        "",
    ]
    if not result.get("scoreable", False):
        lines += ["## Unscored", ""]
        for reason in result.get("unscored_reasons", []):
            lines.append(f"- {reason}")
        lines.append("")

    lines += ["## Conditions", ""]
    summary = conditions.get("summary") if isinstance(conditions.get("summary"), dict) else {}
    if summary:
        lines += ["| Condition | Value | Status |", "|---|---|---|"]
        for key in capture.REQUIRED_CONDITION_FIELDS:
            value = summary.get(key)
            if value is None:
                status = "MISSING"
                rendered = "null"
            elif isinstance(value, list):
                status = "per-run" if key == "start_mode" else "VARIES"
                rendered = ", ".join(str(item) for item in value)
            else:
                status = "pinned/recorded"
                rendered = str(value)
            lines.append(f"| {key} | {_md_escape(rendered)} | {status} |")
    else:
        lines.append("- No conditions summary recorded (all pinned conditions MISSING).")
    if conditions.get("missing"):
        lines.append(f"- Missing conditions: {', '.join(conditions['missing'])}")
    if conditions.get("varying"):
        lines.append(f"- Varying conditions across runs: {', '.join(conditions['varying'])}")
    if conditions.get("precondition_violations"):
        lines.append("- Precondition violations (recorded, not corrected): "
                     + "; ".join(str(v) for v in conditions["precondition_violations"]))
    lines.append(f"- Pinned: {bool(conditions.get('pinned', False))}")

    lines += ["", "## Run matrix", ""]
    lines.append(f"- Expected: {', '.join(run_matrix.get('expected', [])) or 'none'}")
    lines.append(f"- Present: {', '.join(run_matrix.get('present', [])) or 'none'}")
    lines.append(f"- Completed: {', '.join(run_matrix.get('completed', [])) or 'none'}")
    lines.append(f"- Not run: {', '.join(run_matrix.get('not_run', [])) or 'none'}")
    lines.append(f"- Failed step: {run_matrix.get('failed_step')}")

    lines += [
        "",
        "## Gates",
        "",
        "| Gate | Status | Measured vs criterion | Evidence reference | Reason |",
        "|---|---|---|---|---|",
    ]
    for gate in result.get("gates", []):
        lines.append(
            f"| {gate.get('id')} | {gate.get('status')} | "
            f"{_md_escape(_measured_vs_criterion(gate))} | "
            f"{_md_escape(_evidence_reference(gate))} | "
            f"{_md_escape(gate.get('reason', ''))} |"
        )
    if result.get("regressions"):
        lines += ["", "## Baseline regressions", ""]
        for regression in result["regressions"]:
            lines.append(f"- {_compact(regression, 500)}")

    lines += ["", "## Hardware validation prerequisites", ""]
    hardware = result.get("hardware_validation", [])
    if hardware:
        lines += ["| Prerequisite | Status | Affected gates |", "|---|---|---|"]
        for entry in hardware:
            affected = ", ".join(
                f"{gate.get('id')}={gate.get('status')}"
                for gate in entry.get("affected_gates", [])
            )
            lines.append(
                f"| {_md_escape(entry.get('prerequisite'))} | {_md_escape(entry.get('status'))} | "
                f"{_md_escape(affected)} |"
            )
    else:
        lines.append("- No prerequisites recorded.")
    lines.append(f"- Deferred features tracked: {', '.join(result.get('deferred_features', [])) or 'none'}")
    lines.append(
        "- Outstanding hardware gates tracked: "
        f"{', '.join(result.get('outstanding_hardware_gates', [])) or 'none'}"
    )

    lines += ["", "## Unresolved bugs and gaps (tracked, not fixed)", ""]
    lines += ["| Item | Category | Status | Phase-5 treatment | Scorecard gates |", "|---|---|---|---|---|"]
    for item in result.get("unresolved_bugs", []):
        lines.append(
            f"| {_md_escape(item.get('id'))} | {_md_escape(item.get('category'))} | "
            f"{_md_escape(item.get('status'))} | {_md_escape(item.get('phase5_treatment'))} | "
            f"{_md_escape(', '.join(item.get('scorecard_gates', [])) or '-')} |"
        )

    lines += ["", "## Known test failures (retained, not masked)", ""]
    failures = result.get("known_test_failures", [])
    if failures:
        lines += ["| Suite | Known failures | Status | Cause | Tracked by |", "|---|---:|---|---|---|"]
        for failure in failures:
            lines.append(
                f"| {_md_escape(failure.get('suite'))} | {failure.get('known_failures')} | "
                f"{_md_escape(failure.get('status'))} | {_md_escape(failure.get('cause'))} | "
                f"{_md_escape(failure.get('tracked_by'))} |"
            )
    else:
        lines.append("- No known test failures recorded.")

    lines += ["", "## Limitations", ""]
    lines += [f"- {item}" for item in result.get("limitations", [])]
    return "\n".join(lines) + "\n"

def score_path(input_path: Path, out_dir: Path | None = None,
               baseline: dict | None = None) -> tuple[dict, int]:
    result = build_scorecard(Path(input_path), baseline)
    out = Path(out_dir) if out_dir else Path(input_path)
    out.mkdir(parents=True, exist_ok=True)
    (out / "scorecard.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    (out / "scorecard.md").write_text(render_markdown(result), encoding="utf-8")
    exit_code = 1 if any(gate.get("status") == FAIL for gate in result["gates"]) else 0
    return result, exit_code


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--bundle", required=True,
                        help="bundle directory (bundle.json) or single scenario directory (meta.json)")
    parser.add_argument("--out", help="output directory (default: the input directory)")
    parser.add_argument("--baseline", help="prior scorecard.json for regression comparison")
    args = parser.parse_args()
    baseline = None
    if args.baseline:
        try:
            baseline = json.loads(Path(args.baseline).read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            print(f"ERROR: cannot read baseline {args.baseline}: {exc}", file=sys.stderr)
            return 2
    try:
        result, exit_code = score_path(Path(args.bundle), Path(args.out) if args.out else None, baseline)
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2
    out = Path(args.out) if args.out else Path(args.bundle)
    print(f"status={result['status']} counts={result['counts']}")
    for gate in result["gates"]:
        if gate["status"] in (FAIL, NOT_RUN, BLOCKED):
            print(f"  {gate['id']}: {gate['status']} - {gate['reason']}")
    print(f"wrote {out / 'scorecard.json'}")
    print(f"wrote {out / 'scorecard.md'}")
    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
