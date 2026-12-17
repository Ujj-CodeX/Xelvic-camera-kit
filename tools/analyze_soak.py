#!/usr/bin/env python3
"""Summarize a Category 9 soak capture into `baseline.json` + `baseline.md`.

Input: a directory produced by
`python tools/capture_device_evidence.py --scenario soak`.

The report is deliberately honest about its source:
- Frame percentiles are medians of the in-app `XelvicPhase0` report windows, not a replacement for
  the 30 s Perfetto traces (which need `trace_processor_shell`).
- Headroom lead/correlation is the P3.2 evidence study: it reports what the capture contains and
  never enables a policy.
- An unavailable signal becomes `NOT RUN`, never `PASS`.
"""

from __future__ import annotations

import argparse
import json
import math
import re
import statistics
from pathlib import Path


REPORT_MARKER = "Phase 0 telemetry"
REPORT_INTERVAL_S = 2.0  # XelvicPhase0 default log cadence


def _f(match, group: int = 1) -> float | None:
    if not match:
        return None
    try:
        return float(match.group(group))
    except (TypeError, ValueError):
        return None


def parse_reports(text: str) -> list[dict]:
    blocks = text.split(REPORT_MARKER)[1:]
    reports = []
    for block in blocks:
        frame = re.search(r"frameIntervalMs p50=([\d.]+) p95=([\d.]+) p99=([\d.]+)", block)
        thermal = re.search(r"thermalStatus=(\d+)\(([^)]+)\)", block)
        headroom = re.search(r"headroom=([\d.]+|n/a)", block)
        pss = re.search(r"residentRamMb=([\d.]+|n/a)", block)
        owner = re.search(r"renderOwnerTargetBytes=(\d+|n/a)", block)
        bottleneck = re.search(r"bottleneck=(\w+)", block)
        cadence = re.search(r"cadenceMs=([\d.]+|n/a)", block)
        reclaim = re.search(r"availability pageScanReclaim = (\w+)", block)
        kswapd = re.search(r"pgscanKswapdDelta=(\d+|n/a)", block)
        direct = re.search(r"pgscanDirectDelta=(\d+|n/a)", block)
        reports.append({
            "frame_p50": _f(frame, 1),
            "frame_p95": _f(frame, 2),
            "frame_p99": _f(frame, 3),
            "thermal_code": int(thermal.group(1)) if thermal else None,
            "thermal_label": thermal.group(2) if thermal else None,
            "headroom": _f(headroom, 1),
            "pss_mb": _f(pss, 1),
            "owner_bytes": int(owner.group(1)) if owner and owner.group(1) != "n/a" else None,
            "bottleneck": bottleneck.group(1) if bottleneck else None,
            "cadence_ms": _f(cadence, 1),
            "reclaim_available": reclaim.group(1) if reclaim else "UNAVAILABLE",
            "kswapd_delta": int(kswapd.group(1)) if kswapd and kswapd.group(1) != "n/a" else None,
            "direct_delta": int(direct.group(1)) if direct and direct.group(1) != "n/a" else None,
        })
    return reports


def _median(values: list[float | None]) -> float | None:
    present = [v for v in values if v is not None]
    return statistics.median(present) if present else None


def _segment(reports: list[dict], offset_s: int, trace: str | None) -> dict:
    bottleneck_counts: dict[str, int] = {}
    for r in reports:
        if r["bottleneck"]:
            bottleneck_counts[r["bottleneck"]] = bottleneck_counts.get(r["bottleneck"], 0) + 1
    return {
        "offset_s": offset_s,
        "trace": trace,
        "report_count": len(reports),
        "frame_p50_ms": _median([r["frame_p50"] for r in reports]),
        "frame_p95_ms": _median([r["frame_p95"] for r in reports]),
        "frame_p99_ms": _median([r["frame_p99"] for r in reports]),
        "thermal_code": reports[-1]["thermal_code"] if reports else None,
        "headroom_mean": _median([r["headroom"] for r in reports]),
        "pss_mb_max": max((r["pss_mb"] for r in reports if r["pss_mb"] is not None), default=None),
        "owner_bytes_last": reports[-1]["owner_bytes"] if reports else None,
        "cadence_ms": _median([r["cadence_ms"] for r in reports]),
        "bottleneck_counts": bottleneck_counts,
        "reclaim_available": reports[-1]["reclaim_available"] if reports else "UNAVAILABLE",
        "kswapd_delta_sum": sum((r["kswapd_delta"] or 0) for r in reports) if reports else 0,
        "direct_delta_sum": sum((r["direct_delta"] or 0) for r in reports) if reports else 0,
    }


def _pearson(xs: list[float], ys: list[float]) -> float | None:
    if len(xs) < 3 or len(xs) != len(ys):
        return None
    mx, my = statistics.mean(xs), statistics.mean(ys)
    num = sum((x - mx) * (y - my) for x, y in zip(xs, ys))
    dx = math.sqrt(sum((x - mx) ** 2 for x in xs))
    dy = math.sqrt(sum((y - my) ** 2 for y in ys))
    return None if dx == 0 or dy == 0 else num / (dx * dy)


def headroom_study(reports: list[dict]) -> dict:
    transitions = []
    for i in range(1, len(reports)):
        before = reports[i - 1]["thermal_code"]
        after = reports[i]["thermal_code"]
        if before is None or after is None or after <= before:
            continue
        # Last finite headroom before the transition and its distance from it.
        lead_samples = None
        last_headroom = None
        for j in range(i - 1, -1, -1):
            if reports[j]["headroom"] is not None:
                last_headroom = reports[j]["headroom"]
                lead_samples = i - 1 - j
                break
        transitions.append({
            "sample_index": i,
            "from": before,
            "to": after,
            "last_headroom": last_headroom,
            "lead_s": None if lead_samples is None else lead_samples * REPORT_INTERVAL_S,
        })
    pairs = [
        (r["headroom"], r["frame_p95"])
        for r in reports
        if r["headroom"] is not None and r["frame_p95"] is not None
    ]
    return {
        "transitions": transitions,
        "correlation_headroom_vs_frame_p95": _pearson(
            [p[0] for p in pairs], [p[1] for p in pairs]
        ),
        "note": "evidence only; no policy consumes headroom",
    }


def parse_meminfo(path: Path | None) -> dict:
    if path is None or not path.is_file():
        return {"path": None, "total_pss_mb": None, "categories_mb": None, "unattributed_mb": None}
    text = path.read_text(encoding="utf-8", errors="replace")
    total = re.search(r"TOTAL PSS:\s*([\d,]+)\s*K", text)
    total_mb = int(total.group(1).replace(",", "")) / 1024.0 if total else None
    categories: dict[str, float] = {}
    for line in text.splitlines():
        m = re.match(r"^\s*([\d,]+)\s+K:\s*(.+?)\s*$", line)
        if m:
            categories[m.group(2)] = int(m.group(1).replace(",", "")) / 1024.0
    category_sum = sum(categories.values()) if categories else None
    return {
        "path": path.name,
        "total_pss_mb": total_mb,
        "categories_mb": category_sum,
        "unattributed_mb": None if total_mb is None or category_sum is None else total_mb - category_sum,
        "top_categories": dict(sorted(categories.items(), key=lambda kv: kv[1], reverse=True)[:8]),
    }


def evaluate_gates(segments: list[dict], reports: list[dict], meminfo: dict) -> dict:
    gates = {}

    first = segments[0] if segments else None
    last = segments[-1] if segments else None
    if first and last and first["frame_p99_ms"] and last["frame_p99_ms"]:
        ratio = last["frame_p99_ms"] / first["frame_p99_ms"]
        gates["D14"] = {
            "status": "PASS" if ratio <= 1.10 else "FAIL",
            "p99_first_ms": first["frame_p99_ms"],
            "p99_last_ms": last["frame_p99_ms"],
            "ratio": ratio,
            "note": "logcat report-window medians; Perfetto traces remain the authoritative p99",
        }
    else:
        gates["D14"] = {"status": "NOT RUN", "reason": "fewer than two segments with p99"}

    pss_max = max((s["pss_mb_max"] for s in segments if s["pss_mb_max"] is not None), default=None)
    gates["D8"] = (
        {"status": "PASS" if pss_max <= 150 else "FAIL", "resident_ram_mb_max": pss_max,
         "decomposition": meminfo}
        if pss_max is not None else
        {"status": "NOT RUN", "reason": "residentRamMb unavailable"}
    )

    if all(r["reclaim_available"] == "UNAVAILABLE" for r in reports) or not reports:
        gates["D9"] = {"status": "NOT RUN", "reason": "pageScanReclaim UNAVAILABLE"}
    else:
        sums = [s["kswapd_delta_sum"] + s["direct_delta_sum"] for s in segments]
        monotonic = all(sums[i] <= sums[i + 1] for i in range(len(sums) - 1))
        gates["D9"] = {
            "status": "FAIL" if monotonic and any(v > 0 for v in sums) else "PASS",
            "segment_deltas": sums,
            "note": "monotonic rising reclaim across segments is a failure",
        }

    transitions = [
        i for i in range(1, len(reports))
        if reports[i]["thermal_code"] is not None
        and reports[i - 1]["thermal_code"] is not None
        and reports[i]["thermal_code"] > reports[i - 1]["thermal_code"]
    ]
    if not transitions:
        gates["D10"] = {"status": "NOT RUN", "reason": "no thermal transition in the capture"}
    else:
        i = transitions[-1]
        pre = [r["frame_p99"] for r in reports[max(0, i - 5):i] if r["frame_p99"] is not None]
        post = [r["frame_p99"] for r in reports[i:i + 5] if r["frame_p99"] is not None]
        cadence = next((r["cadence_ms"] for r in reports if r["cadence_ms"]), None) or 16.7
        if pre and post:
            delta = statistics.median(post) - statistics.median(pre)
            gates["D10"] = {
                "status": "PASS" if delta <= cadence else "FAIL",
                "transition_index": i,
                "pre_p99_ms": statistics.median(pre),
                "post_p99_ms": statistics.median(post),
                "delta_ms": delta,
                "one_vsync_ms": cadence,
            }
        else:
            gates["D10"] = {"status": "NOT RUN", "reason": "p99 unavailable around transition"}
    return gates


def analyze(run_dir: Path) -> dict:
    logcat = run_dir / "logcat.txt"
    if not logcat.is_file():
        raise SystemExit(f"missing {logcat}")
    reports = parse_reports(logcat.read_text(encoding="utf-8", errors="replace"))
    segments_json = run_dir / "segments.json"
    marks = json.loads(segments_json.read_text(encoding="utf-8")) if segments_json.is_file() else [
        {"offset_s": i * 120, "trace": None} for i in range(5)
    ]
    count = max(1, len(marks))
    chunks = [reports[i * len(reports) // count:(i + 1) * len(reports) // count] for i in range(count)]
    segments = [
        _segment(chunk, marks[i].get("offset_s", i * 120), marks[i].get("trace"))
        for i, chunk in enumerate(chunks)
    ]
    meminfo_path = next(
        (p for p in sorted(run_dir.glob("meminfo_*after.txt"), reverse=True) if p.is_file()),
        None,
    )
    meminfo = parse_meminfo(meminfo_path)
    return {
        "run": str(run_dir),
        "report_count": len(reports),
        "segments": segments,
        "headroom": headroom_study(reports),
        "memory": meminfo,
        "gates": evaluate_gates(segments, reports, meminfo),
        "limitations": [
            "frame percentiles are medians of in-app report windows, not trace-processor output",
            "headroom is evidence only; no policy consumes it",
            "UNAVAILABLE signals are NOT RUN, never PASS",
        ],
    }


def render_markdown(result: dict) -> str:
    lines = [
        "# Category 9 soak baseline",
        "",
        f"- Run: `{result['run']}`",
        f"- Reports parsed: {result['report_count']}",
        "",
        "| Segment | p50 ms | p95 ms | p99 ms | thermal | headroom | PSS MB | owner bytes |",
        "|---|---:|---:|---:|---|---:|---:|---:|",
    ]
    for s in result["segments"]:
        lines.append(
            f"| t={s['offset_s']}s | {_fmt(s['frame_p50_ms'])} | {_fmt(s['frame_p95_ms'])} | "
            f"{_fmt(s['frame_p99_ms'])} | {s['thermal_code']} | {_fmt(s['headroom_mean'])} | "
            f"{_fmt(s['pss_mb_max'])} | {s['owner_bytes_last']} |"
        )
    lines += ["", "## Gates", ""]
    for name, gate in result["gates"].items():
        lines.append(f"- **{name}:** {gate.get('status')} {_compact(gate)}")
    lines += ["", "## Headroom (P3.2 evidence)", ""]
    study = result["headroom"]
    lines.append(f"- Correlation (headroom vs frame p95): {_fmt(study['correlation_headroom_vs_frame_p95'])}")
    if study["transitions"]:
        for t in study["transitions"]:
            lines.append(
                f"- transition {t['from']}->{t['to']} at sample {t['sample_index']}: "
                f"last headroom {_fmt(t['last_headroom'])}, lead {_fmt(t['lead_s'])}s"
            )
    else:
        lines.append("- NO TRANSITION")
    lines += ["", "## Limitations", ""] + [f"- {x}" for x in result["limitations"]]
    return "\n".join(lines) + "\n"


def _fmt(value) -> str:
    return "n/a" if value is None else f"{value:.2f}" if isinstance(value, float) else str(value)


def _compact(value) -> str:
    return json.dumps(value, sort_keys=True, default=str)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", required=True, help="soak evidence directory")
    parser.add_argument("--out", help="output directory (default: the run directory)")
    args = parser.parse_args()
    run_dir = Path(args.run)
    result = analyze(run_dir)
    out_dir = Path(args.out) if args.out else run_dir
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "baseline.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    (out_dir / "baseline.md").write_text(render_markdown(result), encoding="utf-8")
    print(f"wrote {out_dir / 'baseline.json'}")
    print(f"wrote {out_dir / 'baseline.md'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
