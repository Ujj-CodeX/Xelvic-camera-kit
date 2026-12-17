# Xelvic Category 9 — Consolidated Device Validation Procedure
## Preparation for W10 (resident-RAM composition) and W11 (verification re-capture)

- **Date:** 2026-12-12
- **Scope:** the device procedure that closes the evidence gaps identified in `category9_phase0_phase1_device2_evidence_audit.md`. Preparation only — no deferred requirement is implemented here.
- **Tooling:** `tools/capture_device_evidence.py` (scenario runner), `tools/perfetto_phase0.cfg` (generated from `PerfettoConfig.build`).
- **Status:** procedure ready, and **partially executed since it was written.** Nine capture sets exist under `device_evidence/20261212-*` — seven `steady`, one `coldstart` (complete, with a trace and `meminfo_before/after`) and one `recovery` that issued `am send-trim-memory` but retained no `Memory pressure latched` line and no `meminfo_mid/after`. One `steady` set is complete (61 MB trace, `meminfo_before/mid/after`, `surfaceflinger_latency`, `thermal_before/mid/after`).
- **Status, precisely:** the *runner* has run; the *gates* have not been evaluated against the output, and the `recovery` scenario did not capture enough to evaluate D7/D13. "Never run" is no longer a true description of W10/W11 — see `category9_phase2_implementation_plan.md` §1.4 (rev. 3).

---

## 0. The one thing to get right

**No single capture satisfies every acceptance gate.** The `device_2_test/` set proved this the expensive way: one 30 s trace plus a logcat dump that had wrapped proved enough to find eight defects and not enough to verify a single one of them. Three of its failures were structural rather than accidental:

- the cold-start window was gone before the first retained logcat line (the app had drawn 7601 frames), so **LAT was never measurable**;
- `logcat -d` after the fact cannot overlap an earlier Perfetto window, so frame-time and app-side evidence could not be correlated where it mattered;
- a single build cannot be compared againsta itself, so **D2/D11/D12 were never measurable at all**.

This procedure therefore defines a **matrix of runs**, each shaped for the question it answers, and §6 states plainly which gates no run in this matrix can satisfy.

---

## 1. Coverage verification of the capture tool

Verified against `tools/capture_device_evidence.py` before this document was written. "Before" is the state W8 left it in.

| # | Requirement | Before | Now | Evidence in tool |
|---|---|---|---|---|
| 1 | **Cold-start LAT** | **Not covered.** The tool required a running app (`pidof`) and started the trace after three dumps, so the activation window could not exist. | **Covered** — `--scenario coldstart` | `am force-stop` → logcat stream → `dumpsys` → trace started → `monkey` launch. Nothing the app does is unrecorded. |
| 2 | **Instrumentation ON/OFF** | **Not covered, and not coverable in-app.** `FrameTracing.isEnabled` is `Trace.isEnabled()` — the *system* atrace setting, not an engine switch. `Phase0Telemetry.isLoggingEnabled` gates only the report string. The GPU timer, PSS sampler and pacing monitor always run. | **Still not covered — prerequisite** | See §6.1. Requires a build with instrumentation compiled out; that is a decision, not a script change. |
| 3 | **Cold / warm scenarios** | **Not covered.** One mode only: whatever state the app happened to be in. | **Covered as a pair** — `coldstart` (fresh process) vs `steady` after a settled warm-up | §3 runs 1 and 4. `pm clear` for a true cold start is deliberately manual — it destroys app data. |
| 4 | **Governor recovery** | **Not covered.** A 30 s window on a settled app cannot show promotion, and nothing in the tool could induce the latch. | **Covered** — `--scenario recovery` | `am send-trim-memory RUNNING_LOW` latches pressure deterministically; the tool **polls logcat for the engine's own `Memory pressure latched` line** and aborts if it never appears. Then `KEYCODE_HOME` → relaunch to exercise `CameraController.onResume`, the only clear path. |
| 5 | **Overlapping Perfetto / Logcat** | **Not covered — logcat was never captured at all.** | **Covered by construction** | `Logcat.start()` runs `logcat -c` then streams to a host file *before* the trace starts; the trace runs with `--background` so its window strictly contains the event. |
| 6 | **Process-memory capture** | **Partial.** One `dumpsys meminfo` taken before the trace, i.e. not at steady state, and never re-checked after. | **Covered** — pre / mid / post | `snapshot(before/mid/after)` for `steady`; `before` for the others. Every write is validated for non-empty and for the `No process found` marker. |

**Four further gaps found while verifying, all now closed:**

| Gap | Why it mattered | Fix |
|---|---|---|
| No device-presence check | `adb` with zero devices reports the error but the tool pushed on to `pidof`, producing a confusing failure | `adb get-state` must return `device` |
| No installed-package check | `coldstart` force-stops a package that may not exist, then "succeeds" by launching nothing | `pm path <pkg>` must resolve |
| No trace-validity check | A short or empty trace was pulled silently | Remote size must be ≥ 100 kB, else abort with the diagnostic |
| No SurfaceFlinger layer data | H5 (the 4-slot queue) had no present-time evidence | `dumpsys SurfaceFlinger --list` + `--latency` for the matching layer, recorded as supplementary |

**Device-facing paths: exercised, not yet trusted.** The 2026-12-12 runs did call `adb get-state`, `SurfaceFlinger --latency`, the `perfetto --background` invocation and the `meminfo` snapshots — the evidence sets contain their output, so "never run" is no longer accurate. What remains unproven is the *result*, not the call: `adb get-state` gates a run that then produced nine directories; `SurfaceFlinger --latency` produced 7.7 KB of slots in the complete `steady` set; the trace path produced a 61 MB `device.pftrace`. The `recovery` scenario is the outlier — `am send-trim-memory` was issued, but no `Memory pressure latched` line survived in its logcat and no `meminfo_mid/after` was written, so **that** path is still unvalidated end to end. The tool refuses to proceed if the latch does not appear rather than assuming it worked, which is the property that matters for re-running it.

---

## 2. Prerequisites

### 2.1 Environment pinning (once per session, before run 1)

The audit's §10.3 conditions. Record the values in the run directory so the evidence is self-describing.

```bash
adb shell settings put system screen_brightness_mode 0
adb shell settings put system screen_brightness 128
adb shell settings put system peak_refresh_rate 60.0
adb shell settings put system min_refresh_rate 60.0
adb shell settings put global airplane_mode_on 1
adb shell am broadcast -a android.intent.action.AIRPLANE_MODE
adb shell svc power stayon true
adb shell dumpsys display | grep -i "mActiveSfDisplayMode"
adb shell dumpsys battery | grep -E "level|status"     # require level >= 50
```

**Do not interleave device classes.** One device class per session; switching classes mid-session mixes thermal history into the frame data.

### 2.2 Build under test

```bash
"$GD/gradle.bat" :app:assembleDebug --offline
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Record the commit and the APK's build time in the run directory. The `device_2_test/` set could not establish whether it contained the selection-gated LAT arming because the commit (16:46) post-dated the capture (16:14); do not repeat that.

### 2.3 Decisions required before the affected gates can run

| Gate | Blocker | Owner action |
|---|---|---|
| D2, D11, D12 | No instrumentation-off build exists (§6.1) | Decide the shape: build variant, buildConfigField, or a documented temporary revert |
| D6 | Panel was never pinned to 30 Hz | Run 6 below |
| D9 | `/proc/vmstat` unreadable on this device class | Needs a device where it is readable — see §6.3 |

---

## 3. The run matrix

Each row is an independent invocation producing its own `device_evidence/<timestamp>-<scenario>/`.

| # | Command | Settles | Duration |
|---|---|---|---|
| 1 | `--scenario coldstart` | **D4** (LAT < 650 ms), **W3** (probe state names its own gap), **H2**, and the cold half of **H6** | 45 s |
| 2 | `--scenario steady` | **D1, D5, D7, D8, D13**; **W1** (p95 tracking), **W2** (CPU residual), **W5** (verdict vocabulary), **W10** (RAM composition), **H1, H3, H4, H5** | 30 s |
| 3 | `--scenario recovery` | **C4 / W6** (latch → ladder → clear → promotion), **H1** (reset is the lens switch) | 90 s |
| 4 | `--scenario steady --label warm` after a 60 s settled warm-up | Warm half of **H6**; cold-vs-warm comparison against run 1 | 30 s |
| 5 | `--scenario steady --label off` on the instrumentation-off build | **D2, D11, D12** — paired against run 2 | 30 s |
| 6 | `--scenario steady --label display30` after pinning the panel to 30 Hz | **D6** (`DISPLAY_CAPPED` must be identified, not read as overload) | 30 s |

Runs 1–4 are executable today. Runs 5–6 need the decisions in §2.3.

**Run order matters.** Run 1 first (cold, lowest thermal), then 2, then 3, then 4. Run 6 last, because pinning the panel changes the display state that run 2's D5 check reads.

---

## 4. Exact procedure

### Run 1 — cold start (LAT)

```bash
# True cold start: destroys app data. Do this only on a test build.
adb shell pm clear com.aistudio.xelvic.krvpmz
adb logcat -c
python tools/capture_device_evidence.py --scenario coldstart --duration 45
```

What the tool does: verifies the package is installed, force-stops it, clears and streams logcat, takes a pre-snapshot, starts Perfetto **in the background**, launches the app, waits out the window, pulls the trace, stops logcat, and aborts if `XelvicPhase0` never appears.

**Pass for D4:** the first `XelvicPhase0` report carrying `latMs=` must show a finite value `< 650.00` with `withinBudget=true`, and `availability latMs = MEASURED`. If it shows `n/a`, `state=` names why: `NOT_ARMED` means the selection-gated arming never fired; `AWAITING_FIRST_FRAME` means it armed but no frame followed.

### Run 2 — steady state (the main run)

```bash
adb shell monkey -p com.aistudio.xelvic.krvpmz -c android.intent.category.LAUNCHER 1
# let it settle 30 s, then:
python tools/capture_device_evidence.py --scenario steady --duration 30
```

**Passes:**

- **D1** — `availability gpuFrameMs = MEASURED`, `samples=` growing by ~1 per frame.
- **D5** — `displayHz` within ±2 Hz of `mActiveSfDisplayMode` from §2.1.
- **D7** — trace has `Xelvic#frame`, thread-state and CPU-residency data; **and** `missedVsyncRatio` now agrees with the trace's gap-based miss rate (this is the clause that failed last time).
- **D8** — `residentRamMb ≤ 150`, plus `meminfo_mid.txt`/`meminfo_after.txt` carrying the per-category PSS breakdown that W10 needs.
- **W1** — app `frameIntervalMs` p95/p99 track the trace's `Xelvic#frame` p95/p99.
- **W2** — `bufferAcquireMs` absorbs the dequeue wait and `cpuFrameMs` tracks `Xelvic#renderFrame`.

### Run 3 — governor recovery

```bash
python tools/capture_device_evidence.py --scenario recovery --duration 90
```

The tool latches pressure itself and **refuses to continue if the engine does not log the latch**. It then backgrounds and foregrounds the app to exercise `CameraController.onResume`, and looks for `Memory pressure cleared` and a subsequent `Promoted (`.

**Pass:** the logcat shows `Memory pressure latched: level=… (RUNNING_LOW)` → one or more `Degraded Step …` → `Memory pressure cleared (foreground boundary)` → `Promoted (…)`. If the clear happens but no promotion follows, that is a finding, not a tool failure — the run is long enough to tell the difference.

### Run 4 — warm comparison

```bash
# app already running and left alone for 60 s
python tools/capture_device_evidence.py --scenario steady --duration 30 --label warm
```

Compare its `Xelvic#frame` max against run 1's. If the 125 ms-class frame from `device_2_test/` reappears only on the cold run, that supports H6 (first-use shader compile / texture upload).

### Run 5 — instrumentation off (blocked)

```bash
# after the OFF build is installed
python tools/capture_device_evidence.py --scenario steady --duration 30 --label off
```

**Pass for D2/D11:** `cpuFrameMs` p95 on vs off within 2 %; and for D12, a golden-image hash identical between the two builds.

### Run 6 — display-capped

```bash
adb shell settings put system peak_refresh_rate 30.0
adb shell settings put system min_refresh_rate 30.0
adb shell dumpsys display | grep -i mActiveSfDisplayMode    # confirm 30 Hz
python tools/capture_device_evidence.py --scenario steady --duration 30 --label display30
```

**Pass for D6:** `bottleneck=DISPLAY_CAPPED`, not an overload verdict.

---

## 5. Analysis after each run

### 5.1 Logcat (no trace processor needed)

```bash
cd device_evidence/<run>
grep "XelvicPhase0" logcat.txt | grep -E \
  "frameIntervalMs|gpuFrameMs|bufferAcquireMs|cpuFrameMs|latMs|bottleneck|residentRamMb|engineOwnedGpuBytes"
grep -E "PerformanceGovernor|ThermalMonitor|Lens switch" logcat.txt
```

Read the `availability` block first. A metric marked `UNAVAILABLE` now prints `n/a`, never `0` — if you see a numeric value next to an `UNAVAILABLE` availability, that is a regression of W4.

### 5.2 The trace

The trace processor is not vendored in the repo. Any current build works:

```bash
TP=trace_processor_shell        # or the path you downloaded
$TP -q frame_p95.sql device.pftrace
```

```sql
-- D7 / W1: is the reported interval honest?
select count(*) n,
  (select printf('%.2f',dur/1e6) from (select dur from slice where name='Xelvic#frame' order by dur)
     limit 1 offset (select count(*)*95/100 from slice where name='Xelvic#frame')) p95_frame_ms
from slice where name='Xelvic#frame';
```

```sql
-- W2: is the CPU residual engine work, or still the buffer wait?
select
 (select printf('%.2f',avg(dur)/1e6) from slice s join slice p on s.parent_id=p.id
    where p.name='Xelvic#frame' and s.name='dequeueBuffer') dequeue_in_frame_ms,
 (select printf('%.2f',avg(dur)/1e6) from slice s join slice p on s.parent_id=p.id
    where p.name='Xelvic#frame' and s.name='Xelvic#renderFrame') render_ms,
 (select printf('%.2f',avg(dur)/1e6)
    from slice where name='Xelvic#frame') frame_ms;
```

**W2 passes if** `dequeue_in_frame_ms + render_ms ≈ frame_ms` still, **and** the app's `cpuFrameMs` p50 ≈ `render_ms` rather than `frame_ms`. If `cpuFrameMs` still tracks the frame total, the `glClear`-triggers-the-dequeue assumption was wrong and the bracket is misplaced.

### 5.3 Verifying the trace covers what you think

Check the window before trusting anything:

```sql
select printf('%.1f', (max(ts+dur)-min(ts))/1e6) trace_seconds from slice;
select count(*) xelvic_frames from slice where name='Xelvic#frame';
```

If `trace_seconds` does not match the requested duration, `-t` did not override the config's `duration_ms: 30000` and the long scenarios were truncated. The tool already refuses an implausibly small trace; this check catches a short-but-plausible one.

---

## 6. What no run in this matrix can settle

Stated so that a green result is not over-read.

### 6.1 D2 / D11 / D12 — instrumentation on vs off

**Impossible with the current build.** There is no engine-side disable: `FrameTracing.isEnabled` reflects the system atrace state, and the GPU timer, memory sampler and pacing monitor run unconditionally. These gates compare a build against itself with instrumentation compiled out, which does not exist. **This is the one prerequisite that is a decision, not tooling** (§2.3), and it is deliberately not implemented here.

### 6.2 D3 — disjoint handling

Requires an induced GPU clock change. There is no safe scripting for it, and a forced-change run would perturb the thermal baseline of every other run. `disjointDiscards=0` on a stable device is the expected value and neither passes nor fails the gate.

### 6.3 D9 — no memory-reclaim ramp

`pageScanReclaim` is `UNAVAILABLE` on this device class: `/proc/vmstat` is unreadable under MIUI. No amount of correct capture fixes that. D9 needs a device where the counters are readable, or an alternative reclaim signal. Reporting `0` is exactly the C8 defect W4 removed.

### 6.4 D10 — thermal transition attributable

Needs a real thermal transition. Scripting one means a sustained load soak with thermal coupling, which is Phase 3 scope (audit §9). The `steady` run records `dumpsys thermalservice` before/after and will show whether a transition happened to occur, but cannot induce one.

### 6.5 D14 — soak stability

Phase 3. Not attempted.

### 6.6 AA/OIT shed cost-effectiveness

Even with a passing ladder in run 3 or 2, the governor demonstrably *reaching* `TAA disabled` / `MSAA disabled` / `OIT peel disabled` proves the wiring. It does not prove the shed AA path actually stops costing bandwidth, because **Category-8 device verification remains the outstanding prerequisite** (audit §10.4). Do not read a green ladder as a green AA path.

### 6.7 Cross-device claims

One device class per session (§2.1). `category9_snap7_performance_audit.md` §10.3 requires entry-level, mid-range and flagship, never interleaved. A single class licenses no generalisation.

---

## 7. Run record

Fill one per invocation. Without it the evidence set is again undateable — the `device_2_test/` set cannot say which build produced it.

```
Run:            <n>  <scenario>  <label>
Date/time:
Commit:         <git rev-parse HEAD>
APK built:      <timestamp of app-debug.apk>
Device:         <model>  <android version>  <build fingerprint>
Core count:
Panel:          <active mode / Hz>
Brightness:     <value>   Auto-brightness: off
Battery:        <level %>  <charging state>
Airplane mode:  on
Thermal before: <status / temps>
Thermal after:  <status / temps>
Output dir:     device_evidence/<dir>
Result:         <pass / fail / inconclusive>   Notes:
```