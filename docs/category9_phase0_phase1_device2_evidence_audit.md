# Xelvic Category 9 × Snap Category 7 — Device 2 Evidence Audit
## Phase 0 (Instrumentation Truth) and implemented Phase 1 (Governor Correctness Closure)

**Scope:** source-backed audit of the `device_2_test/` capture set against the current tree, strictly covering Xelvic Category 9 × Snap Category 7 — Phase 0 in full and only those Phase 1 items that are implemented and reachable.

- **Date:** 2026-12-11
- **Evidence root:** `device_2_test/` — `device2.pftrace` (87.45 MB), `complete_logcat.txt`, `phase0_device.log`, `display.txt`, `thermal_before.txt`, `thermal_after.txt`, `memory.txt`
- **Code baseline audited:** working tree at `31998ef` (`Cat 9`) plus the uncommitted Category 8 R7 / device-regression work already in the tree — i.e. the same baseline `docs/category9_phase0_instrumentation.md` records.
- **Method:** Perfetto Trace Processor v59.1 (`trace_processor_shell`) against `device2.pftrace`; UTF-16→UTF-8 normalisation of the text evidence; source verification by direct read of the current tree.
- **Status:** **Read-only audit. No source file was modified. No fix was applied. No progression to Phases 2–6.** The only artefact created is this report.
- **Preserved contracts:** the Phase 0 five decisions, all Category 8 R0–R7 render contracts and formats, the D4/D5/D6/D7 governor rules, and every accepted deviation recorded in `docs/category8_snap6_render_audit.md` are assumed intact and are **not** reopened.

### Evidence convention

`file.kt:line` for Xelvic assertions. Perfetto measurements are cited as `trace:` with the exact query result. Logcat assertions carry the wall-clock timestamp and process/thread. Every material claim below is **source-backed or measurement-backed**; anything not so backed is marked **[HYPOTHESIS]** with the observation that would settle it. The distinction is maintained throughout and summarised in §9.

### Evidence-set validity (established before any conclusion)

| Property | Result | How established |
|---|---|---|
| `Xelvic#*` sections present in the trace | **Yes** | `atrace_apps` correctly resolved to `com.aistudio.xelvic.krvpmz`; **13,423** `Xelvic#*` slices across 12 distinct section names |
| Trace data loss | **None** | `traced_buf_bytes_overwritten = 0`, `ftrace_cpu_dropped_events_* = 0`, `traced_buf_buffer_size = 83,886,080` |
| Trace duration | 29.73 s | `min(ts)` → `max(ts+dur)` = 2,902,269,404.825 → 2,902,299,136.045 ms |
| Logcat retained window | **16:14:10.077 → 16:16:11.719 (~122 s)** | first/last retained line |
| Logcat completeness | **Incomplete** | `frames=7601` on the *first* retained report — ~7,600 frames (~150 s at ≈52 fps) had already been drawn before the buffer's oldest line. The cold start and the LAT window are **evicted**. |
| Trace config acceptance on device | **Yes** | capture succeeded under the checked-in config; Perfetto reports one config warning (§3.11) |

This is a good evidence set: the trace is lossless and section-complete, the telemetry stream is 61 reports long, and the governor's own ladder is logged. Its one material gap is the evicted cold start.

---

## 1. Verdict at a glance

Phase 0 is **real on hardware**. The instrumentation layer works: GPU timer queries produce a sample per frame, trace sections land in Perfetto under the correct process, PSS and engine-owned GPU bytes are reported, the display cadence estimate agrees with the panel, and — decisively — the trace is kernel-truth and lossless. The Phase-0 concern that motivated the whole programme ("no instrument can see the actual bottleneck", audit S1-2) is **answered**: this audit can now attribute the bottleneck, and does, in §5.

Phase 1's implemented items are **not merely present in code — they are exercised on this device.** The governor log shows the ladder walking `1a → 1c(TAA) → 1c(MSAA) → 1d(OIT) → 2(B) → 2(C) → 4(12×18) → 4(8×12)`. S1-1 (live-path AA) and S3-1 (OIT ladder step) are therefore device-confirmed, which no prior report could claim.

Against that, the capture exposes **one defect of the highest severity, four of high severity, and a set of gate failures** that mean Phase 0's own acceptance criteria are largely unmet on this device:

1. **The governor's overload signal is clamped and cannot report jank.** `XelvicGlSurfaceView.kt:828` takes `minOf(perFrameVsyncMs, glDeltaMs)`. Whenever a frame runs long, the vsync-normalised term stays at one period and `minOf` selects it, so the report is pinned to ≈16.7 ms. On this capture the app's own signal read `p95 = 16.72 ms` while the trace measured 66 frames over 25 ms, a 125.3 ms worst frame, and 11.7 % of frames missing vsync. This is a **policy-signal** defect, not a telemetry nicety: `frameIntervalMs` is exactly what is fed to `governor.recordFrameDuration` at `XelvicGlSurfaceView.kt:978`.
2. **`cpuFrameMs` is not CPU time.** Its span (`:805`→`:992`) contains `glClear` at `:857`, which forces the driver to acquire the next back buffer. The trace shows `dequeueBuffer` as a direct child of `Xelvic#frame` in **1432 of 1432 frames**, averaging **9.62 ms** and consuming **66 %** of the frame section. `cpuFrameMs` therefore carries a buffer-starvation wait, and is unusable as the D2/D11 comparator.
3. **Memory pressure pinned the governor at the degraded floor and it never recovered.** 14 `Degraded` events, **0 `Promoted` events**, while the frame p95 returned to 16.7 ms and stayed there for the final 64 s.
4. **LAT was never measured.** `latMs=n/a` in all 61 reports. D4 — the only hard activation budget in the reference — is unverifiable from this run.
5. **`residentRamMb` is 252.4–277.9 MB against a 150 MB gate** (D8 fail) — and 69.1 % of the figure it reports is unattributed, so the overshoot has no identified owner. The attributor's `MEMORY_RECLAIM` verdict is also emitted with an evidence string that contradicts itself.

Bottom line: **Phase 0 built the right instruments and they work; the two numbers the governor actually consumes are both wrong.** Phase 1's correctness work is done and device-proven. The next bounded piece of work is not new measurement — it is repairing the two derived quantities and letting the pressure latch clear.

---

## 2. Reference and prior-art reconstruction

Reconstructed from the existing artefacts, not restated from scratch:

| Artefact | Role here |
|---|---|
| `docs/categories/Xelvic_Codebase_Complete_File_Categorization_and_Pipeline_Map.pdf` | Category 9 definition (`engine/governor/` + `engine/debug/`, files 69–74) |
| `docs/categories/Xelvic_Snap_Kit_PDF_Categorization_Single_Page (1).pdf` | Category 7 definition (rows #24 `Runtime-package-arc.pdf`, #25 `gpu tips.pdf`, #26 `benchmarking.pdf`) |
| `docs/research/*` | Primary Snap/Android material behind Cat-7 (#24/#25/#26), cited via the OCR line anchors already established in the audit |
| `docs/category9_snap7_performance_audit.md` | The 100-capability matrix (P01–P100), severity items S1-1…S4, the Phase 0–6 roadmap |
| `docs/category9_phase0_instrumentation.md` | Phase 0 delivery, its §5 limitations, its §8 D1–D14 acceptance criteria, its §9 logcat/config addendum |
| `docs/category8_*.md` | Category 8 R0–R7 contracts and the outstanding Category-8 device verification, treated as baseline |

Two carried-forward constraints govern this audit and are honoured:

- **Documented-capability parity, not internal identity.** Snap never publishes a governor; Xelvic's tier ladder, hysteresis and telemetry schema are audited for internal correctness and for whether they deliver the documented outcome.
- **Category 8 device verification is outstanding** and remains the prerequisite for the AA/OIT device gates (audit §10.4). That is a *dependency*, not a finding of this audit — but it bounds how far the AA/OIT observations in §6.2 may be pressed.

---

## 3. Confirmed defects

Each item states the defect, the exact source location, the causal execution path, and the device evidence. None of these is a hypothesis.

### 3.1 C1 — `minOf()` clamps the frame-interval signal; real jank is erased before the governor sees it — **critical**

**Location.** `app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt:816-838`, decisive line **`:828`**.

```kotlin
816:  val glDeltaMs = if (lastFrameTimeNs > 0L && nowElapsedNs > lastFrameTimeNs) { ... }
821:  val frameIntervalMs = when {
823:      val rawVsyncDeltaMs = (vsyncNs - lastConsumedVsyncNs).toFloat() / 1_000_000f
824:      val spanFrames = (glFramesSinceLastVsync + 1).coerceAtLeast(1)
825:      val perFrameVsyncMs = rawVsyncDeltaMs / spanFrames.toFloat()
...
828:      if (lastFrameTimeNs > 0L) minOf(perFrameVsyncMs, glDeltaMs) else perFrameVsyncMs
```

**Causal path.** `onDrawFrame` computes two independent estimates of the frame interval. `glDeltaMs` (`:816`) is the true elapsed time between consecutive GL frames — it *does* capture jank. `perFrameVsyncMs` (`:825`) is the main-thread Choreographer vsync delta divided by the number of GL frames drawn in that interval; when the GL thread is the thing that is late, `spanFrames` collapses to 1 and this term stays at one display period (≈16.7 ms). Line `:828` then selects **the smaller of the two**. A 125 ms frame therefore reports as 16.7 ms.

The comment at `:812-815` explains the normalisation was introduced so "a delayed Main-Thread Choreographer callback never double-counts already-rendered 60fps GL frames and falsely demotes tracker cadence to 15 Hz" — the intent was to suppress a false *positive*. The `minOf` converts that into a systematic false *negative*.

**Why this is a policy defect, not telemetry.** `frameIntervalMs` is the governor's frame input: `governor.recordFrameDuration(durationMs = frameIntervalMs, …)` at `XelvicGlSurfaceView.kt:978`. The governor's overload test is `frameTimeP95Ms > 40 ms` and its promotion headroom is 34 ms. With `minOf` in place the reported p95 sits at **16.72 ms** — roughly half the promotion threshold — so the governor's own frame-time trigger is largely inert and its promotion logic systematically over-promotes.

**Device evidence.**

| Quantity | App-reported | Trace-measured |
|---|---|---|
| frame interval / frame duration p95 | **16.72 ms** (`XelvicPhase0` report, all 61 reports) | **24.36 ms** (`Xelvic#frame` durations) |
| frame gap p95 | — | **50.18 ms** |
| frames over one vsync (16.69 ms) | — | 411 / 1432 = **28.7 %** |
| missed-vsync ratio (1.5× cadence = 25.04 ms) | **0.02 – 0.03** | 168 / 1431 = **11.7 %** |
| worst frame | p99 never exceeded 116.52 ms | **125.29 ms**, of which 111.82 ms in `Xelvic#renderFrame` |
| frames > 25 / 50 / 80 ms | — | 66 / 9 / 1 |

The single 125.29 ms frame — with `Xelvic#pass:opaque_nodes` at 107.52 ms — is the clearest single proof: under `minOf`, that frame contributes **16.7 ms** to the governor's 60-sample window.

**One honest qualification.** The clamp is not total. During the memory-stall episodes both terms are large (the *main* thread is stalled too), which is why the app reported p95 = 97.8–108.6 ms at 16:14:35–41 and 16:14:55–16:15:05 and the governor did demote once on `frameP95=97.8ms` (16:14:58.142). The defect is that GL-thread-only jank — the common case — is invisible.

---

### 3.2 C2 — `cpuFrameMs` includes a blocking buffer acquisition and is not a CPU measure — **high**

**Location.** `XelvicGlSurfaceView.kt:805` (`val drawStartNano = System.nanoTime()`) → `:992` (`val cpuFrameMs = (System.nanoTime() - drawStartNano) / 1_000_000f`). `GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT)` sits at **`:857`**, inside the span.

**Causal path.** The span correctly excludes `eglSwapBuffers` — `GLSurfaceView` performs the swap in `GLThread` after `onDrawFrame` returns, and there is no swap call in `XelvicGlSurfaceView`. But it *includes* the first buffer-touching GL call, and on this driver that call is what acquires the next back buffer: the engine blocks in `dequeueBuffer` until `BufferQueueProducer` hands over a free slot. That wait is charged to `cpuFrameMs`.

**Device evidence.** `dequeueBuffer` appears as a **direct child of `Xelvic#frame`** on `GLThread 92` in **1432 of 1432 frames** — total 13,776.08 ms, mean **9.62 ms**, max 24.20 ms. It opens ~130 µs after the frame section begins, immediately after the GPU-timer availability queries and around the `glClear`. Distribution of the 2,864 dequeue slices (each logical dequeue is traced as an outer+inner pair, hence 2×1432): **61.8 % between 8 and 16.69 ms**, 5.8 % between 16.69 and 33.4 ms, only 10.1 % under 1 ms.

`Xelvic#frame` totals 20,759.08 ms, of which `dequeueBuffer` is 13,776.08 ms (**66 %**) and `Xelvic#renderFrame` is 4,785.97 ms (23 %). **The engine's own render work is a small minority of the span named "frame".**

**Consequences.** `cpuFrameMs p95 = 19.02–25.99 ms` across the capture is not a CPU cost and cannot be compared against a 16.7 ms CPU budget. Both device criteria that use it as the comparator — D2 ("GPU timing never stalls a frame": `cpuFrameMs` p95 on vs off within 2 %) and D11 ("trace overhead < 1 %": same comparator) — are measured on a contaminated quantity and cannot be concluded from this run.


---

### 3.3 C3 — `MEMORY_RECLAIM` is emitted with an evidence string that contradicts it — **high**

**Location.** `engine/debug/BottleneckAttributor.kt:67` (verdict) versus `:93-103` (evidence).

**Causal path.** `classify` returns `MEMORY_RECLAIM` when `isMemoryPressured || isUnderReclaim`. The evidence text is built independently and prints `reclaim=false` whenever `reclaimAvailability == MEASURED` and `isUnderReclaim` is false. When the latched memory-pressure flag alone is set, the two disagree.

**Device evidence.** 11 of 61 reports read:

```
bottleneck=MEMORY_RECLAIM evidence=memory pressure=true, reclaim=false
```

with `pgscanKswapdDelta=0 pgscanDirectDelta=0` on the same line. The verdict's own justification states that the condition it is asserting is **not** occurring. A reader — or a future policy that consumes the verdict — cannot tell whether a reclaim is in progress.

**A second, compounding reporting defect.** In the same line, `pageScanReclaim` availability is `UNAVAILABLE` on this device (§3.8), yet the deltas print as `0`. An unavailable metric rendered as a measurement of zero is precisely the failure mode `category9_phase0_instrumentation.md` §5.6 set out to avoid.

---

### 3.4 C4 — the memory-pressure latch pinned the governor at the degraded floor; recovery never happened — **high**

**Location.** latch: `engine/governor/ThermalMonitor.kt:219-249`; clear path: `camera/CameraController.kt:409-410` (foreground only); Phase-0 preservation: `PerformanceGovernor.reset()` per `docs/category9_phase0_instrumentation.md` §4.

**Device evidence — the complete governor log (14 events, all `Degraded`, zero `Promoted`):**

```
16:14:44.097  Degraded Step 1a (demote:memPressure=true): tracker cadence -> 24Hz
16:14:48.736  Degraded Step 1a (demote:memPressure=true): tracker cadence -> 24Hz
16:14:53.253  Degraded Step 1a (demote:memPressure=true): tracker cadence -> 20Hz
16:14:58.142  Degraded Step 1a (demote:frameP95=97.8ms): tracker cadence -> 24Hz
16:15:08.118  Degraded Step 1a (demote:memPressure=true): tracker cadence -> 24Hz
16:15:12.634  Degraded Step 1a (demote:memPressure=true): tracker cadence -> 20Hz
16:15:17.160  Degraded Step 1a (demote:memPressure=true): tracker cadence -> 15Hz
16:15:21.698  Degraded Step 1c (demote:memPressure=true): TAA disabled
16:15:26.235  Degraded Step 1c (demote:memPressure=true): MSAA disabled
16:15:30.743  Degraded Step 1d (demote:memPressure=true): OIT peel disabled
16:15:35.290  Degraded Step 2  (demote:memPressure=true): package tier -> B at 2902346052
16:15:39.787  Degraded Step 2  (demote:memPressure=true): package tier -> C at 2902350567
16:15:44.311  Degraded Step 4  (demote:memPressure=true): occluder segments -> 12x18
16:15:48.845  Degraded Step 4  (demote:memPressure=true): occluder segments -> 8x12
```

Promotion **is** logged (`PerformanceGovernor.kt:1070,1084,1102,1110,1120,1135,1147,1155,1161` — `Log.i(TAG, "Promoted (…)")`). Zero such lines exist in the retained window. From 16:15:07 to 16:16:11 — **64 seconds** — every report reads `bottleneck=HEALTHY evidence=frame 16.7ms within cadence 16.7ms`, while the governor sat at tier C, 15 Hz tracker, TAA off, MSAA off, OIT peel off, occluders 8×12.

**Reading.** 13 of 14 demotions cite `memPressure=true`, not frame time. The latch never cleared, because its only production clear path is `CameraController.onResume()` (`:409-410`) — the foreground boundary — and the app stayed in the foreground. This is exactly the behaviour `category9_phase0_instrumentation.md` §4 describes and intends; the capture simply shows its user-visible cost: **a permanently degraded Lens on a device whose frame times have already recovered.**

**Two anomalies inside the ladder worth recording:**

- **The tracker-cadence ladder is not monotonic.** It steps `24 → 24 → 20 → 24 → 24 → 20 → 15`. A re-entry at 24 Hz after 20 Hz had been reached means cadence was restored to 30 Hz in between.
  **[HYPOTHESIS]** The Phase-1 S3-4 fix (`governor.reset()` at `XelvicGlSurfaceView.kt:145`, fired on a `packageId` change) reset the *session* ladder while the *device-environment* latch was preserved by design — so a Lens switch re-enters at 30 Hz and the still-true pressure immediately re-drives it down. That would make the observed sequence a direct, device-visible demonstration that the §4 change works as specified. **Observation that would settle it:** a log of the Lens switches (`activeEffect` changes) correlated to these four timestamps, or a repeat run with no Lens switch, in which the ladder should be strictly monotonic.
- **Step 3 (texture cap) and Step 5 (preview quality) never fired**, and the ladder stopped at Step 4 (8×12). That is consistent with Step 5 being gated on `allowPreviewQualityReduction` (default off), and with Step 3's own guard.
- **Step 1b (analysis long edge) never fired in 14 demotions.** This is direct device corroboration of audit **S2-1** — `minAnalysisLongEdgePx` defaults to 320, equal to the high size, so the step is a no-op at defaults (`PerformanceGovernor.kt:49`, `:899-911`). The ladder visibly skipped the one step that would have reduced CV cost.

---

### 3.5 C5 — the device is present/buffer-starved, not CPU- or GPU-bound — **high** (attribution finding)

This is the bottleneck attribution the Phase-0 programme existed to make possible. All four candidate attributions were tested and three are excluded by measurement.

| Candidate | Test | Result | Excluded? |
|---|---|---|---|
| GPU-bound | reference signature: GPU completion > 25 ms | `gpuFrameMs` p50 **8.02 ms**, p95 **10.73 ms** | **Yes** — 2.3× under threshold |
| CPU-bound | thread runnable/running saturation | `GLThread 92` Running 27.0 % + R 7.2 % + R+ 3.1 %; main thread 17.1 %; `CameraAnalysisE` 2.5 %; `XelvicDispatchT` 2.2 % | **Yes** — nothing is saturated |
| Thermally throttled | thermal status + core frequency | thermal status 0 before *and* after; SLM 31.2–32.6 °C; battery 30–31 °C; big cores 35.5 % of time at max 2208 MHz with **no low-frequency floor** | **Yes** |
| **Present / buffer-starved** | buffer-queue blocking | `dequeueBuffer` 9.62 ms mean inside every frame (66 % of `Xelvic#frame`); **67.6 % of dequeues block > 8 ms**; `eglSwapBuffers` 6.07 ms mean / 110.63 ms max; `queueBuffer` contains `waitForever` and `Trace HWC release fence N` children; single `SurfaceView` BufferQueue with **four slots** in rotation | **Confirmed** |

Supporting: `GLThread 92` is **62.6 % sleeping** across a 29.73 s trace — the frame loop is idle-dominated. `CameraAnalysisE` is 95.8 % sleeping, so the MediaPipe/CV workload is definitively **not** a bottleneck on this device at this configuration.

For reference, the audit's capability rows P47/P48/P72 attributed this discrimination to missing instrumentation. It is now **available and decisive**.

---

### 3.6 C6 — `latMs` was never produced; D4 is unverifiable from this run — **high**

**Location.** `engine/debug/ActivationTimer.kt:63-67` (arm) and `:74-79` (complete); arming call site `XelvicGlSurfaceView.kt:144-147`, guarded by `if (previousPackageId != value?.packageId)`; completing call site `:1022`.

**Device evidence.** All **61** reports read `latMs=n/a budgetMs=650.0 withinBudget=false`, and availability `latMs = UNAVAILABLE`, from 16:14:10.991 to 16:16:11.719.

**Why this is conclusive rather than merely "unobserved".** `availability` becomes `MEASURED` once `activationNs >= 0` and there is **no production path that resets it** — `ActivationTimer.reset()` (`:81-85`) is reached only through `Phase0Telemetry.resetSession()`, which has no non-test caller. So a timer that had ever armed *and* presented would read a value in every subsequent report. It reads `n/a` in all of them.

**Therefore:** in this session `markPackageReady` was never followed by a frame. Cause candidates, cleanly separated by the existing `state` enum (`ActivationTimer.kt:42-47`) which `report()` does not surface:
- `NOT_ARMED` — the `previousPackageId != value?.packageId` guard (`:144`) never passed, i.e. no observed Lens change;
- `AWAITING_FIRST_FRAME` — armed, but every subsequent frame failed `nowNs > readyNs` (`:76`).

**[HYPOTHESIS]** Given the cold start is evicted from logcat and `frames=7601` on the first retained report, the most likely mechanism is that the Lens was selected during startup — before or at the moment frames began — and the one-frame-late completion condition was never satisfied. **Observation that would settle it:** rerun with `adb logcat` streaming from before `am start` (not `-d` after), so the arming instant is captured; or surface `ActivationTimer.state` in `report()`, which is a one-line telemetry addition and would make the distinction self-evident.

**This is the single most consequential gate failure.** LAT < 650 ms is the reference's only *hard* activation budget (`Runtime_package_arc.txt:20-23`, p.001) and the reason P01 was rated Absent. Phase 0 built the instrument correctly; it produced no number.

---

### 3.7 C7 — `residentRamMb` is 1.7–1.8× the gate — **high**

**Location.** `engine/debug/ProcessMemorySampler.kt:78-80` (`totalPssKb / 1024.0f`) ← `AndroidTelemetryBackends.kt:28-37` (`Debug.MemoryInfo.getTotalPss`). Availability `MEASURED`.

**Device evidence.** Across all 61 reports `residentRamMb` ranged **252.4 → 277.9 MB** (mean **266.5 MB**), against a D8 gate of **≤ 150 MB** — 1.7–1.9× the gate. No report approached it. Over the session PSS trended slightly *up* — 252.84 MB at 16:14:12 → 271.43 MB at 16:16:11 — while the governor was demoting quality.

**The instrument cannot decompose its own headline number.** The report carries exactly three PSS figures: total, java heap and native heap. Averaged over the 61 reports those are 266.5 MB, 17.4 MB and 65.0 MB, leaving **184.1 MB — 69.1 % of the reported PSS — unattributed**. Nothing in the telemetry, and nothing in this evidence set, identifies who holds it.

This matters more than the raw overshoot. A gate that fails at 266 MB against a 150 MB bar is only actionable if the 184 MB has an owner, and on this evidence it does not. The engine's own estimated GPU bytes (`engineOwnedGpuBytes`, 22.6 → 26.6 MB across the session) are far too small to account for the gap, so the engine's render allocations are not the story — but what is, the report cannot say. The plausible owners (GL mtrack / EGL surfaces, code and stack, the CameraX and encoder pipelines) are precisely the ones it does not break out.

**The breakdown that would answer this is what C10 lost.** The intended capture included a `dumpsys meminfo` for the app, whose per-category PSS lines are exactly this decomposition. `memory.txt` contains only `No process found for: com.example`. So the finer memory evidence was destroyed by the same wrong-package defect as everything else in that file, and W10's composition question is answerable only from a new capture — not from anything already on disk.

**Scope note, stated to avoid over-claiming.** Snap's 150 MB is a *Lens-package* RAM target measured inside Snapchat (`Runtime_package_arc.txt:51-52`, p.002), and the audit correctly recorded that Xelvic's construct is its own. The finding is therefore: **Xelvic's own D8 gate fails on this device class by a wide margin** — not "Snap parity is violated".

---

### 3.8 C8 — `pageScanReclaim` is `UNAVAILABLE`; D9 is unverifiable and the zeros are not measurements — **medium**

**Location.** `AndroidTelemetryBackends.kt:51-81` (`File("/proc/vmstat")`, `canRead()` gate), `ProcessMemorySampler.kt:115-134` (delta sampler, `vmstatUnavailable` latch at `:122-125`), availability at `:71-76`.

**Device evidence.** Availability `pageScanReclaim = UNAVAILABLE` in all 61 reports, consistent with the audit's prediction (`category9_phase0_instrumentation.md` §5.6) that `/proc/vmstat` may be unreadable on a locked-down kernel. This device is a MIUI build; the latch is permanent once set.

**Defect (as opposed to limitation).** The metric is *reported as* `pgscanKswapdDelta=0 pgscanDirectDelta=0` alongside `underReclaim=false` — numbers that read as measurements. Combined with C3, that is how the self-contradicting `MEMORY_RECLAIM` line is produced. The stated contract ("never as zero") is not met by the printed line, even though the availability field is correct.

---

### 3.9 C9 — engine-owned GPU bytes rose ~4 MB while the governor shed quality — **medium**

**Location.** `ProcessMemorySampler.kt:109`; sources wired at `XelvicGlSurfaceView.kt:175-176` (`renderGraph.rtPool.totalAllocatedBytes` + `renderGraph.textures.totalBytes`).

**Device evidence.** `engineOwnedGpuBytes` rose monotonically-ish from **22,586,896** (16:14:10.991) to **26,572,096** (16:16:11.719) — **+3.99 MB / +17.6 %** — while the governor walked all the way to tier C (texture cap 256) at 16:15:39.787.

**[HYPOTHESIS]** Two readings are consistent with the data and this audit cannot separate them from the evidence available: (a) `TierPolicy`'s texture-cap eviction (`RenderGraph.kt:788-792` → `TextureCache.evictOversized`) frees cache entries but the RT pool and/or new uploads grow faster, so the *sum* rises; or (b) the tier→C demotion never actually reached the texture-cap path because the package declares no `textureMaxSize` override, leaving the cap unlowered. **Observation that would settle it:** split the two counters in `report()` — `rtPool.totalAllocatedBytes` and `textures.totalBytes` are already separately available and are currently summed into one line.

---

### 3.10 C10 — the ad-hoc memory capture used the wrong package name — **medium**

**Location.** `device_2_test/memory.txt`, in full:

```
No process found for: com.example
```

The app's real `applicationId` is `com.aistudio.xelvic.krvpmz` (`tools/perfetto_phase0.cfg`; trace process pid 14856, threads `o.xelvic.krvpmz`, `GLThread 92`).

**Significance.** This is the **same class of defect** the Phase-0 §9.2 addendum identified and fixed for the Perfetto config (the hardcoded `atrace_apps: "com.example"` that would have silently produced a trace with no `Xelvic#*` sections and nothing failing). The generator was fixed; the ad-hoc capture script was not, and it failed silently here — `memory.txt` is a 72-byte file containing only the error. **The memory evidence in this set is therefore absent, and the only reason it was noticed is that the file was inspected.**

---

### 3.11 C11 — trace config sets `write_into_file` without `flush_period_ms` — **low**

**Location.** `tools/perfetto_phase0.cfg` (`write_into_file: true`, no `flush_period_ms`), generated by `FrameTracing.kt:152-190` (`PerfettoConfig`).

**Device evidence.** Perfetto Trace Processor reports it as a **trace error**:

```
config_write_into_file_no_flush: 1 | The trace was collected with the `write_into_file`
option set but *without* `flush_period_ms` being set.
```

The capture survived intact here (`traced_buf_bytes_overwritten = 0`), so this is a robustness issue, not a data-loss finding: an aborted or crashed session would lose the trace. Note the config is asserted byte-identical to its generator (`checkedInPerfettoConfigMatchesTheGenerator`), so the fix must be made in `PerfettoConfig`, not the file.

---

## 4. Verification of the Phase 1 acceptance criteria

Phase 1's acceptance criteria are from `category9_snap7_performance_audit.md` §9 ("Phase 1 — Governor correctness and closure"). Only items the audit records as implemented are assessed.

| Item | Delivered in code | Device-exercised | Evidence |
|---|---|---|---|
| **(a)** thread the plan into every AA decision (S1-1) | **Yes** | **Yes** | `RenderGraph.kt:562` accepts `tierConfig`; `:717,723` derive `tierDisablesTaa` from the resolved plan; `resolveFrameTier` (`:1454-1464`) falls back to `governor.currentQualityPlan(effect)?.config`; live call sites `CompositionSurface.kt:512,659` pass it; `ensureSceneMsaa` now resolves *after* publish (`:423` → `:432` → `:435`). **Logcat: `Step 1c … TAA disabled` (16:15:21.698) and `MSAA disabled` (16:15:26.235).** |
| **(b)** OIT ladder step above the package-tier step (S3-1) | **Yes** | **Yes** | `PerformanceGovernor.kt:993-999`, ordered after AA and the `allowVisualTierDemotion` gate, before package-tier demotion; latched `governorDisableOit` (`:325`), folded in `applyRenderCostOverlays` (`:334-343`); consumed at `RenderGraph.kt:766-772`. **Logcat: `Step 1d … OIT peel disabled` (16:15:30.743), immediately before `Step 2 … tier -> B`.** |
| **(c)** make Step 5 real or remove it | **No** | n/a | `isPreviewQualityReduced` still has no `engine/render/` consumer. `Step 5` never logged. The audit's P98/S3-1 verdict **stands unchanged**. |
| **(d)** separate `minAnalysisLongEdgePx` from the high size | **No** | **Negatively confirmed** | Still `PerformanceGovernor.kt:49`. **`Step 1b` never logged in 14 demotions** — the step is a live no-op, exactly as audit S2-1 predicts. |
| **(e)** call `governor.reset()` at the session boundary (S3-4) | **Yes** | **Probably** | Single production site `XelvicGlSurfaceView.kt:145`. See §3.4 bullets: the non-monotonic cadence re-entry is *consistent with* a reset firing, but is not by itself proof. |
| **(f)** `RtPool` trim on memory pressure (S2-3) | **Yes** | Not observable | `RtPool.trimToFraction` (`RtPool.kt:259-278`), called from `XelvicGlSurfaceView.kt:382-388`. Trims **temp targets only** — `namedTargets` (MSAA/TAA/OIT attachments) are untouched. |

**Phase-1 acceptance statement by statement:**

- *"a JVM test proves that a sustained overload at the max-quality state disables TAA then MSAA on the live path…"* — **met in code and exceeded on device.** `GovernorLivePathAaUnitTest` (4 tests) plus the logcat ladder above.
- *"a test proves the OIT step fires before the package-tier step"* — `GovernorPhase1ClosureUnitTest`; **corroborated on device** by event order at 16:15:30.743 (1d) preceding 16:15:35.290 (2).
- *"a test proves analysis size reaches 256 then the configured floor"* — **not met**, because item (d) was not implemented. Device evidence agrees.
- *"a test proves memory pressure reduces RT bytes as well as texture bytes"* — **met only for the temporary pool**; `namedTargets` remain outside the trim path.
- *"the existing suite stays green"* — 72 test files present; `Category9Phase0InstrumentationUnitTest` (24), `GovernorPhase1ClosureUnitTest` (8), `GovernorResetDeviceEnvironmentUnitTest` (6), `GovernorLivePathAaUnitTest` (4) among them. Unit-level claim stands; not re-run in this audit.

**Net:** Phase 1 did what it claimed for (a), (b), (e), (f); (c) and (d) remain open exactly as the prior audit recorded. Nothing in the device evidence contradicts the Phase-1 implementation.

---

## 5. D1–D13 gate verification

Criteria as written in `category9_phase0_instrumentation.md` §8. "Verified from this evidence" means the capture alone decides it; "not exercised" means the run does not contain the condition the gate requires.

| # | Criterion | Verdict | Basis |
|---|---|---|---|
| **D1** | GPU timing genuinely available | **PASS** | `gpuFrameMs = MEASURED`; `samples` grew 7,599 → 13,862 against `frames` 7,601 → 13,864 — **one sample per frame**, i.e. 99.99 % coverage; `p50 = 8.02`, `p95 = 10.73` ms; `disjointDiscards = 0`. The capability probe, the async one-frame-late read and the disjoint guard all demonstrably work. |
| **D2** | GPU timing never stalls a frame | **INCONCLUSIVE — instrument invalid** | The A/B (instrumentation on vs off) comparison was not performed. The designated comparator `cpuFrameMs` is contaminated (§3.2), so it cannot isolate instrumentation cost even if the A/B existed. |
| **D3** | Disjoint handling correct | **NOT EXERCISED** | `disjointDiscards = 0` in all 61 reports; no forced GPU clock change was made. The 0 is the *expected* value on a stable device, so it neither passes nor fails the gate. |
| **D4** | LAT < 650 ms | **FAIL (unverifiable)** | `latMs = n/a` in all 61 reports (§3.6). `withinBudget = false` is printed, but it is the default of an absent measurement, not a measured overrun. |
| **D5** | Cadence estimate matches the panel | **PASS** | Reported `displayHz = 59.92`; `dumpsys display` gives `mActiveSfDisplayMode = DisplayMode{… refreshRate=60.000004 …}`. Δ = 0.08 Hz, inside ±2 Hz. |
| **D6** | `DISPLAY_CAPPED` correctly identified | **NOT EXERCISED** | The panel was never pinned to 30 Hz. It is a 90/60/49/30 Hz panel with `primaryRefreshRateRange=[30 60]`, so the test is *possible* on this device and was simply not run. Note the corollary: because the panel ran at 60 Hz, the audit's predicted "healthy 30 Hz device reads ≈33 ms" failure mode is **not** what happened here — see §7. |
| **D7** | Frame pacing visible in Perfetto | **PARTIAL PASS** | Frame-time curve: **present** (`Xelvic#frame`, 1432 samples). Per-thread state: **present** (7 app threads with state residency). CPU residency: **present** (`cpufreq` tracks for cores 6/7, `cpuidle` for cores 0–7). **But the gate's second clause fails**: "missed-vsync ratio matches the visible jank" — 0.02–0.03 reported vs **11.7 %** measured (§3.1). |
| **D8** | Resident RAM ≤ 150 MB | **FAIL** | 252.4–277.9 MB (mean 266.5), all 61 reports; 69.1 % of it unattributed by the instrument (§3.7). |
| **D9** | No memory-reclaim ramp | **UNVERIFIABLE** | `pageScanReclaim = UNAVAILABLE`; the printed zeros are not measurements (§3.8). |
| **D10** | Thermal transition attributable | **NOT EXERCISED** | Thermal status 0 (`NONE`) before *and* after; 31.2–32.6 °C; **zero `Xelvic#thermal` sections** in the trace. No transition occurred, so attribution could not be tested. |
| **D11** | Trace overhead < 1 % | **NOT MEASURED** | No on/off capture pair. `traceSections` reached **43,097** sections over 13,864 frames (≈3.1 sections/frame), which makes the < 1 % claim plausible but not established. |
| **D12** | Instrumentation does not change output | **NOT VERIFIED on device** | No golden-image hash was taken on device. The headless evidence (`category9_phase0_instrumentation.md` §4.1: golden-output, pass-order and `lastExecutedPassRecords` assertions green; 554/554) stands, and this audit found nothing in the trace contradicting it — but the gate as written is a device check. |
| **D13** | Attribution is trustworthy | **FAIL** | Two independent failures. (i) The attributor reported `HEALTHY` for 64 s while the trace shows sustained buffer starvation and the governor was demoting on pressure (§3.4). (ii) `MEMORY_RECLAIM` is emitted with `reclaim=false` and zero deltas (§3.3). The gate's "says `UNKNOWN` rather than guessing" clause is not honoured — it asserts a specific, contradicted cause. |
| D14 | Soak stability | **NOT RUN** | Requires the Phase-3 protocol. |

**Score: 2 pass (D1, D5), 1 partial (D7), 2 fail (D4, D8), 1 fail-and-inconclusive (D13), 1 inconclusive (D2), 5 not exercised/unverifiable (D3, D6, D9, D10, D11), 1 not verified on device (D12).**

**The Category-9 gate registry does not exist.** `engine/render/DeviceGoldenGates.kt` defines **16 gates, all Category-8** (`Phase` enum tops out at `R7`); there is no Category-9 phase, no D1–D13 entry, and the registry is a **description-only data structure** whose structural integrity is unit-checked and whose device half is executed by hand. So the D-gates above are prose, not machine-executed gates — which is itself audit item P66, still open.

---

## 6. Category 8 dependency findings

Category 8 is not re-scoped here; these are only the couplings that the device evidence makes causally relevant.

### 6.1 The AA/OIT shed path is now real, and its verification is blocked upstream

The governor demonstrably reached `TAA disabled`, `MSAA disabled`, `OIT peel disabled`, `tier -> B`, `tier -> C` (§3.4). Before Phase 1, S1-1 meant the first two of those were bookkeeping no-ops on the live path. **That is fixed and now device-observed.** However, `category8_device_golden_gates.md` and audit §10.4 make Category-8 device verification a **prerequisite for the AA/OIT device gates** — "a governor gate that sheds AA cannot be validated on a renderer whose AA is itself unverified on device." The ladder firing proves the *policy→render* wiring is live; it does **not** prove the shed MSAA resolve or TAA history actually stopped costing bandwidth, because no independent Category-8 device gate has yet confirmed the AA path itself. **This is the correct place to stop, and it is a dependency, not a defect.**

### 6.2 OIT had no ladder step; it now has one and it fires

`OitPolicy` remains opt-in per camera and is still absent from the audit's §4.7 integration table as a governor output. Phase 1 added `Step 1d` (§4, item b) and the capture shows it firing at 16:15:30.743, ordered after AA and before package-tier — matching the specified priority exactly. Audit row **P89 moves from Absent to implemented-and-device-exercised**.

### 6.3 `RtPool` trim reaches only the temporary pool

`RtPool.trimToFraction` (`RtPool.kt:259-278`) iterates `tempPool` only, skips `inUse` candidates, and never touches `namedTargets`. The Phase-0 report already records this correctly (`category9_phase0_instrumentation.md` §7.5) and corrects the audit's earlier claim that `RtPool` holds the MSAA/TAA/OIT attachments. **The correction is accurate** and is confirmed here. Consequence: the memory-pressure response still frees the cheaper class of GPU memory first — audit S2-3 is *narrowed*, not closed.

### 6.4 The RT budget remains compile-time only

`engineOwnedGpuBytes` is telemetry; nothing in `governor/` or `engine/render/` reads it to make a decision (audit P87/P95). The 128 MB contract is enforced by `PackageValidator` at package-compile time. The observed 22.6 → 26.6 MB is far below it, so no device pressure on this contract was demonstrated either way.

---

## 7. Frame pacing, GPU latency, QueueBuffer stalls, memory provenance, degradation/recovery

### 7.1 Frame pacing

| Measure | App-reported | Trace-measured | Ratio |
|---|---|---|---|
| Interval/duration p50 | 16.66–16.71 ms | 13.85 ms (`Xelvic#frame`) / 16.50 ms (gap p50) | — |
| p95 | **16.72 ms** | **24.36 ms** (duration) / **50.18 ms** (gap) | 1.5× / 3.0× |
| p99 | 33.42 ms | 45.92 ms (duration) / 101.33 ms (gap) | 1.4× / 3.0× |
| Max | ≤ 116.52 ms | **125.29 ms** | — |
| Missed-vsync ratio | **0.02–0.03** | **11.7 %** (168 / 1431 gaps > 25.04 ms) | ≈ 4–6× |
| Frames over one vsync | — | 411 / 1432 = 28.7 % | — |

Delivered cadence: 1432 `Xelvic#frame` in 29.73 s = **48.2 fps**, not the 60 fps the signal implies.

**The audit's §4.2 prediction and the device reality differ in an important way, and both are worth recording.** The audit predicted failure mode (i): "a device whose display caps at 30 Hz reports ≈33 ms … stalls promotion." That mode was **not** exercised — this panel ran at 60 Hz (D6 not run). What the device shows is failure mode (ii): on a 60 Hz panel the proxy reads a healthy 16.72 ms while real cadence janks. `minOf` (§3.1) is the mechanism, and it was not identified as a defect by the prior audit — the audit named `frameIntervalMs` as "a display-cadence interval, not FPT", correctly, but treated the normalisation as benign.

### 7.2 GPU latency spikes

`gpuFrameMs` is stable and low throughout: p50 7.84–8.08 ms, p95 10.53–10.73 ms, `disjointDiscards = 0`, no upward trend across the capture. **There are no GPU latency spikes on this device.** There is also **no per-pass GPU timing** — `GpuFrameTimer` issues one `GL_TIME_ELAPSED` query around the whole frame between `onFrameStart` and `onFrameEnd`, with a single `activeQuery` — so the 107.52 ms `Xelvic#pass:opaque_nodes` outlier in the worst frame is a **CPU command-submission** measurement (`PassExecutionRecord.durationMs`, `System.nanoTime`), not a GPU cost, and cannot be attributed to GPU work from this evidence. That keeps audit **P47 partially open**: frame-level GPU timing landed; per-pass did not.

### 7.3 QueueBuffer stalls

The stall is **on dequeue, not on enqueue**:

| Slice (GLThread 92) | Count | Total | Mean | Max |
|---|---|---|---|---|
| `dequeueBuffer` (2,864 slices = 1,432 logical pairs) | 2,864 | 27,471.38 ms | 9.59 ms | 24.20 ms |
| ├─ nested directly in `Xelvic#frame` | 1,432 | **13,776.08 ms** | **9.62 ms** | 24.20 ms |
| `queueBuffer` | 2,864 | 15,192.98 ms | 5.30 ms | 108.11 ms |
| `eglSwapBuffers` | 1,432 | 8,694.69 ms | 6.07 ms | 110.63 ms |
| `waitForever` | 1,432 | 5,967.62 ms | 4.17 ms | 107.34 ms |

`dequeueBuffer` distribution: 10.1 % < 1 ms, 5.8 % 1–4 ms, 16.4 % 4–8 ms, **61.8 % 8–16.69 ms**, 5.8 % 16.69–33.4 ms. `queueBuffer` is mostly fast (1,465 of 2,864 under 1 ms) with a 126-slice tail above 33.4 ms.

Structure: a single `SurfaceView[com.aistudio.xelvic.krvpmz/com.example.MainActivity]#1` BufferQueue, slots 0–3 each observed ~358 times (4-slot rotation). Children of `queueBuffer` include `waitForever` and `Trace HWC release fence N`, i.e. the producer waits on the display pipeline's release fence.

**Reading.** With a four-slot queue the app should rarely block; blocking 8–16.69 ms on 61.8 % of frames means the pipeline is not retiring buffers at the rate the app submits them, and **`GLThread 92` is asleep 62.6 % of the time as a direct result.** This is the measured, device-side justification for the Android Frame Pacing API that audit rows **P53 / P62** list as Absent — the reference's `benchmarking.txt:330-355` describes precisely this symptom ("an overstuffed buffer makes pending buffer draws oscillate 1↔2").

**[HYPOTHESIS]** The four-slot rotation suggests the queue is over-provisioned for this workload (extra slots add latency without relieving the stall if the bottleneck is downstream buffer release). The audit's §5.3 notes the engine cannot see queue depth from `GLSurfaceView`, so this cannot be confirmed in-app; it would need a SurfaceFlinger/BLAST-side read. **Settling observation:** a trace with the `surfaceflinger` trace category enabled, or `dumpsys SurfaceFlinger --latency` for the app's layer.

### 7.4 Memory-pressure provenance

The provenance is **external to the app and genuine**:

```
12-10 16:15:00.692  28189 28189 I lowmemorykiller: Kill 'com.instagram.android' (14167),
    uid 10307, oom_score_adj 905 to free 175340kB rss, 101828kB swap; reason: cw
```

A background app was killed by `lmkd` at 16:15:00.692 — inside the third jank episode (16:14:55–16:15:05). Additional `onTrimMemory()` callbacks fired at 16:15:00.915–16:15:00.943 for several other processes (pids 29744, 13579). The trace's process table still lists pid 14167 with 40 threads, consistent with the kill occurring during the capture.

The app's own latch source is not visible: the Xelvic process (14856) logs no `onTrimMemory`, and `ThermalMonitor`'s `ComponentCallbacks2` path does not log. **[HYPOTHESIS]** The latch came from a system `TRIM_MEMORY_*` broadcast to the app during the same system-wide pressure event. **Settling observation:** log the trim level in `ThermalMonitor`'s callback — it is currently silent, which is why the latch's origin cannot be read from evidence.

**Three jank episodes correlate with the latched flag:**

| Episode | Window | App `frameIntervalMs` | Verdict |
|---|---|---|---|
| E1 | ~16:14:24–26 | p50 15.67, p95 23.40, p99 50.14 | MEMORY_RECLAIM |
| E2 | 16:14:34–42 | p50 16.70, **p95 98.65 → 100.62**, p99 103.72 | MEMORY_RECLAIM ×4 |
| E3 | 16:14:54–16:15:06 | p50 16.71 → **83.56**, **p95 94.43 → 108.61**, p99 116.52 | MEMORY_RECLAIM ×6 |

E2 and E3 are ~100 ms p95 stalls lasting 8 s and 12 s, bracketing the LMK kill. **All three are outside the trace window** (the trace's worst frame is 125.29 ms and it contains only 66 frames > 25 ms and 9 > 50 ms), so the two evidence streams do not overlap on the worst behaviour. That is a coverage limitation of this evidence set, stated plainly.

`underReclaim = false` in every report and `pgscan*` unavailable (§3.8) — so **reclaim was never measured**, and the reference's `kswapd`-frequency signal (`benchmarking.txt:399-405`) remains unobtained on this device.

### 7.5 Governor degradation and recovery

Degradation: **14 steps, fully logged, reaching the floor region** (§3.4). Recovery: **zero promotions in 64 s of healthy frames.** The dominant trigger was `memPressure=true` (13 of 14), not frame time (1 of 14, at 16:14:58.142 with `frameP95=97.8ms`).

Two consequences worth separating:

1. **Correct-by-design, costly-in-practice.** `category9_phase0_instrumentation.md` §4 deliberately made `reset()` preserve the memory-pressure latch, because clearing it on a Lens switch "silently released the pressure latch and the new Lens restarted at full quality." The capture shows the other edge of that decision: on a device that stays memory-pressured, the governor degrades to the floor and **cannot come back** until the app is backgrounded and resumed. Neither the audit nor the Phase-0 doc states the recovery gate explicitly in user-visible terms, and the device data makes it concrete.
2. **The frame-based recovery path is untestable while the latch holds.** Because memory pressure is itself an overload condition, the promotion logic never gets a clear window. So the 64-second healthy period could not exercise promotion at all.

Thermal was never a factor: status 0 before and after, 31.2–32.6 °C, big cores spending 35.5 % of the trace at their 2208 MHz maximum with no low-frequency residency. **Audit S2-2 (thermal depth) was not exercised and no thermal finding is asserted.**

---

## 8. Snap-level capability gaps that remain

Assessed only where Phase 0/1 touched them or where this capture changes the evidence.

| ID | Snap capability | Prior state | State after this audit |
|---|---|---|---|
| P47 | GPU completion timing (`gpu_tips.txt:75-78`, C1) | Absent | **Partial — frame-level only.** Available and working (`gpuFrameMs`), but **no per-pass GPU timing**, so "which pass is expensive" (C3 tooling) remains unanswerable. The 107.52 ms pass outlier is CPU dispatch time and cannot substitute. |
| P53 | Android Frame Pacing API (`benchmarking.txt:353-355`) | Absent | **Absent, now with measured justification.** 67.6 % of frames block > 8 ms on `dequeueBuffer`; this is the exact symptom the API addresses. |
| P62 | Overstuffed-buffer / pending-buffer detection (`:330-348`) | Absent | **Absent, now with measured structure.** Single SurfaceView, 4 slots, heavy dequeue blocking. The engine still cannot see queue depth. |
| P67 | CPU frequency/state residency (`:236-245`, `:406-430`) | Absent | **Available in Perfetto, still not in-app.** `cpufreq` (cores 6/7) and `cpuidle` (cores 0–7) tracks are present; `report()` does not surface them. |
| P92 | Predictive thermal headroom | HUD-only | **Unchanged.** Not exercised; no thermal transition occurred. |
| P64 / P65 / P66 | Soak protocol / harness / per-device gate | Absent | **Unchanged, and now the binding constraint.** D1–D13 exist only as prose; `DeviceGoldenGates` is Category-8-only and description-only. Without a registry these gates cannot regress-test. |
| P100 | Declared `budgets` enforced | Absent | **Unchanged.** Not re-tested. |
| P78 | Dynamic scene/target resolution | Absent | **Unchanged.** |
| P88 | Governor AA demotion reaches the live path | Absent | **Closed.** Implemented (`RenderGraph.kt:717,723`; `CompositionSurface.kt:512,659`) and device-exercised (§3.4). |
| P89 | OIT participates in the ladder | Absent | **Closed.** `Step 1d` fires at 16:15:30.743. |
| P98 | `isPreviewQualityReduced` has a real effect | Absent | **Still Absent.** `Step 5` never fired; no `engine/render/` consumer exists. |
| P99 | Governor session reset | Absent | **Has one production call site** (`XelvicGlSurfaceView.kt:145`); device behaviour consistent (§3.4). |
| P76 / S2-1 | Adaptive analysis resolution reachable below 320 | Partial | **Still Partial, negatively confirmed on device.** `Step 1b` never fired in 14 demotions. |
| P74 / S2-3 | Memory pressure trims RT memory | Partial | **Narrowed.** Temp pool trims (`RtPool.kt:259-278`); `namedTargets` (MSAA/TAA/OIT) still untrimmed. |
| P01 / D4 | LAT < 650 ms measured | Absent | **Instrument built, no number produced** (§3.6). |
| P03 / D8 | Resident RAM ≤ 150 MB | Partial | **Measured and failing** at 252.4–277.9 MB, with 69.1 % of the reported PSS unattributed. |

---

## 9. Confirmed findings vs hypotheses

### Confirmed

| # | Finding | Evidence class |
|---|---|---|
| C1 | `minOf` at `XelvicGlSurfaceView.kt:828` clamps the governor's frame signal; app p95 16.72 ms vs trace p95 24.36 ms / gap p95 50.18 ms / 11.7 % missed vsync | source + trace + logcat |
| C2 | `cpuFrameMs` (`:805`→`:992`) includes a blocking `dequeueBuffer` (9.62 ms mean, 66 % of `Xelvic#frame`, 1432/1432 frames) | source + trace |
| C3 | `MEMORY_RECLAIM` emitted with `reclaim=false` and zero deltas | source (`BottleneckAttributor.kt:67` vs `:93-103`) + logcat ×11 |
| C4 | Governor reached the floor (tier C, 15 Hz, AA off, OIT off, occluders 8×12) and logged **0 promotions** in 64 s of healthy frames; 13/14 demotions cite `memPressure=true` | logcat (14 events) + logcat (61 reports) |
| C5 | Bottleneck is present/buffer-starvation; GPU (p95 10.73 ms) and CPU (max 27 % running) excluded; thermal (status 0, ≤32.6 °C) excluded | trace + thermal dumps |
| C6 | `latMs` never produced in 61 reports; reset path has no production caller, so this is conclusive for the session | logcat + source |
| C7 | `residentRamMb` 252.4–277.9 MB against a 150 MB gate, **69.1 % of it unattributed** by the instrument | logcat |
| C8 | `pageScanReclaim` unavailable on this device; zeros printed as if measured | logcat + source |
| C9 | `engineOwnedGpuBytes` rose 22.59 → 26.57 MB while the governor demoted to tier C | logcat |
| C10 | `memory.txt` captured nothing — wrong package (`com.example`) | evidence file + config |
| C11 | `write_into_file` without `flush_period_ms`; Perfetto reports it as an error | Perfetto stats + `tools/perfetto_phase0.cfg` |
| C12 | `Step 1b` never fired in 14 demotions — device confirmation of audit S2-1 | logcat |
| C13 | No Category-9 gates exist; `DeviceGoldenGates` is Category-8-only and description-only | source |
| C14 | Phase 1 items (a), (b), (e), (f) delivered; (c) and (d) not | source + logcat |

### Hypotheses (explicitly not confirmed)

| # | Hypothesis | Supporting observation | What would settle it |
|---|---|---|---|
| H1 | The non-monotonic cadence ladder (20→24 twice) is the Phase-1 `reset()` call site firing on Lens switches | `reset()` preserves the pressure latch by design; the sequence restarts at 30→24 | Log `activeEffect` package changes, or repeat with no Lens switch (ladder should be strictly monotonic) |
| H2 | LAT never armed because the Lens was selected at startup, before/at the first frame | cold start evicted (first retained report already at `frames=7601`); `AWAITING_FIRST_FRAME` fits | Stream logcat from before `am start`; or surface `ActivationTimer.state` in `report()` |
| H3 | The `engineOwnedGpuBytes` rise is RT-pool growth outpacing texture-cap eviction | tier→C logged, yet the summed counter rose | Split `rtPool.totalAllocatedBytes` and `textures.totalBytes` into two report lines (both already available) |
| H4 | The app's memory-pressure latch came from a system `TRIM_MEMORY_*` during the same system-wide event that killed pid 14167 | LMK kill at 16:15:00.692 inside E3; other processes logged `onTrimMemory` at that instant | Log the trim level in `ThermalMonitor`'s callback (currently silent) |
| H5 | The 4-slot buffer queue is over-provisioned, adding latency without relieving the dequeue stall | 61.8 % of dequeues block 8–16.69 ms despite 4 slots; `GLThread` 62.6 % sleeping | SurfaceFlinger-side trace or `dumpsys SurfaceFlinger --latency` |
| H6 | The 125.29 ms worst frame is first-use shader compilation / texture upload, not steady-state rendering | `Xelvic#pass:opaque_nodes` 107.52 ms on that one frame only; `Xelvic#renderFrame` mean is 3.34 ms | Correlate against a cold-vs-warm capture, or a shader-compile trace section |

---

## 10. Evidence-quality limitations

Stated so no reader over-reads this audit.

1. **The cold start is evicted.** Logcat begins at 16:14:10.077 with `frames=7601` already drawn. LAT, activation, first-load and warm-up behaviour are **outside the retained window**. This is the single largest gap.
2. **The trace and the worst jank do not overlap.** The 29.73 s trace contains no frame above 125.29 ms and only 66 above 25 ms, whereas logcat records two ~8–12 s episodes at ~100 ms p95. The trace window is a comparatively healthy stretch.
3. **No A/B pairs.** D2, D11 and D12 all require an instrumentation-on/off or Phase-0-on/off comparison. None was captured.
4. **Single device, single class.** `category9_snap7_performance_audit.md` §10.3 requires entry-level, mid-range and flagship, never interleaved. This is **one** device (1080×2460, 90 Hz-capable panel capped to 60, MIUI build, Qualcomm platform, 8 cores). No cross-device claim is made.
5. **Thermal conditions were not scripted to the audit's §10.3 conditions** — brightness/auto-brightness/airplane-mode state is not recorded beyond the `dumpsys` dumps, and no cold-vs-warm start pair was taken (`thermal_before`/`thermal_after` are identical, both `Thermal Status: 0`).
6. **`memory.txt` is empty of data** (C10), so the memory evidence is logcat + telemetry only.
7. **Governor internal state is not in the trace.** Only the 14 `Log.w` ladder events and the Phase-0 report are available; tier, back-off and `timeToPromotionMs` are HUD-only and were not captured.
8. **`cpufreq` covers cores 6–7 only.** Whether that is a kernel limitation or ring-buffer eviction is not determinable from the trace; no LITTLE-cluster frequency claim is made.
9. **`Xelvic#encodeFeed` never appears** and there are no `Xelvic#thermal` sections — recording was not active and no thermal transition occurred. So the encoder path and the thermal section are **untested**, and the attributor's `ENCODER_BOUND` branch was never reachable.
10. **`Xelvic#analyze`, `#faceInference`, `#smooth`, `#encodeDrain`, `#swap`, `#latency`** remain reserved-but-unemitted, exactly as `category9_phase0_instrumentation.md` §3.1/§7.7 documents.

---

## 11. Targeted corrections

**Audit only — these are findings and their intended targets, not applied changes, and they deliberately stop short of any architectural or Phase-2–6 work.**

Ordered by what the device evidence makes unavoidable.

1. **Repair the frame-interval derivation** — `XelvicGlSurfaceView.kt:816-838`, specifically `:828`. The normalisation at `:824-825` exists for a good reason (it prevents double-counting a delayed Choreographer callback) and should be kept; the fault is `minOf` selecting the optimistic term. Any correction must (i) preserve the anti-double-count behaviour, (ii) never report a longer interval than was actually observed, and (iii) leave the D4 single-plan and hysteresis semantics untouched. A device re-run must show app-reported p95 tracking the trace's `Xelvic#frame` p95 within a stated tolerance. **This is upstream of every other governor judgement** — the audit's own §8.5 dependency ordering applies.
2. **Separate the CPU measure from the buffer wait** — the `cpuFrameMs` span at `:805`→`:992` should exclude the buffer acquisition, or a distinct "blocked-on-buffer" metric should be reported alongside. Until then D2 and D11 cannot be assessed. Note the second, smaller issue the source read surfaced: on still-photo snapshot frames the span also contains a blocking `GLES30.glFinish()` (`:1113`, `:1117`), so the "CPU command time" framing is overstated for those frames even after the dequeue is removed.
3. **Make `ActivationTimer`'s state visible** — surface `ActivationTimer.state` (`ActivationTimer.kt:42-47`) in `report()`. The enum already distinguishes `NOT_ARMED` from `AWAITING_FIRST_FRAME`; the report currently collapses both to `UNAVAILABLE`, which is why C6/H2 cannot be resolved from the evidence. This is telemetry-surface only and is the cheapest path to closing D4.
4. **Stop printing unavailable metrics as zero** — `Phase0Telemetry.kt:199` prints `pgscan*Delta=0` when `pageScanReclaim` is `UNAVAILABLE`. Print the availability, not a number (C8). The availability field is already correct; only the printed line contradicts it.
5. **Fix the `MEMORY_RECLAIM` evidence contract** — `BottleneckAttributor.kt:67` vs `:93-103`. Either the verdict should distinguish "pressure latched" from "reclaim active", or the evidence string should lead with the condition that actually fired. As written, D13 cannot pass.
6. **Decide the memory-pressure recovery policy explicitly** — C4 shows a device at the floor for 64 s with healthy frames because the latch clears only at `CameraController.onResume()` (`:409-410`). The Phase-0 §4 decision to preserve the latch across `reset()` is correct and should not be reverted; what is missing is any *recovery* path while pressure persists. This is a policy question for the owner, not a mechanical fix, and it must not be resolved by weakening the latch.
7. **Log the trim event in `ThermalMonitor`'s `ComponentCallbacks2`** — currently silent, which is why H4 (latch provenance) is unresolvable. One line, and it makes the whole memory-response chain auditable from logcat.
8. **Split `engineOwnedGpuBytes` into its two components in `report()`** — both are already wired (`XelvicGlSurfaceView.kt:175-176`). Resolves H3/C9.
9. **Fix the ad-hoc capture scripts to resolve the package name at runtime** — C10 is the same defect class the Perfetto generator already fixed. `memory.txt` failed silently and produced a 72-byte file.
10. **Add `flush_period_ms` to `PerfettoConfig`** — C11. The checked-in cfg is asserted byte-identical to its generator, so the generator must change, not the file.
11. **Create the Category-9 gate registry** — C13. Without machine-executed D-gates, none of the above can regress-test. This is audit Phase 5 and is named here only as the reason the current gate set cannot protect itself.
12. **Make the memory instrument able to decompose its own headline number** — C7. §3.7 records that 69.1 % of the `residentRamMb` it reports is unattributed, so D8 fails at 266.5 MB without an identified owner. This audit's correction list originally omitted C7 because the defect looked like a *value* and not a *measurement*; §3.7 now shows it is both. The decomposition itself comes from a `dumpsys meminfo` the app already has access to under the C10 capture — the point here is that the engine's own three-figure PSS line cannot answer the question the gate asks, whatever the value turns out to be.

---

## 12. What this capture does and does not license

**It licenses:**

- Calling Phase 0's instrument layer **device-verified and working** — D1 and D5 pass cleanly, the trace is lossless, and the `atrace_apps` fix is confirmed on hardware.
- Calling Phase 1 items (a), (b), (e) and (f) **implemented and, for (a) and (b), device-exercised** — the AA and OIT shed paths now reach the renderer on the live path.
- A **definitive bottleneck attribution** for this device: present/buffer-starved, not CPU-bound, not GPU-bound, not thermally throttled.
- Confirming audit **S2-1** on hardware: the analysis-resolution step is a live no-op.
- Confirming that the governor's **frame-time trigger is largely inert** as currently fed, with the exact line (`XelvicGlSurfaceView.kt:828`) and a measured 4–6× under-report of missed vsync.

**It does not license:**

- Any claim about LAT, thermal depth, soak behaviour, cross-device scaling, decoder/encoder cost, or the 1↔2 pending-buffer oscillation.
- Any claim that Phase 0's acceptance criteria are met — **D4, D8 and D13 fail and D2 is inconclusive** on this evidence.
- Any claim that the AA/OIT shed is *cost-effective*, because Category-8 device verification remains the outstanding prerequisite (audit §10.4).
- Any generalisation beyond one device class, or any calibration of thresholds introduced in Phases 1–3.

**No further device testing is requested by this audit.** The failures above are resolvable from source plus the evidence already in hand; the two runs that would genuinely extend coverage — a cold-start capture streamed from before launch (H2/D4) and a capture with the `surfaceflinger` category enabled (H5/P62) — are named where they would settle a specific hypothesis, not posed as a prerequisite for acting on C1–C3.

---

*Prepared as a read-only audit. No source file was modified, no fix applied, and no Phase 2–6 work was started or scoped.*
