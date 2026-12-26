# Xelvic Low-End Performance Audit & Correction Plan

- **Date:** 2026-12-25
- **Scope:** Evidence-driven performance audit of the current engine using
  `device_evidence/device_comparison.zip` (extracted under `device_evidence/device_comparison/`) and the
  Category 9 records. **Audit and planning only:** no source, test, package, tool or config file was
  modified; no full test suite was run; no additional device capture was taken.
- **Build audited:** git `5c20ff30686ca03bd93e08c220ce7cfa7cb9047a`, APK sha256
  `c2444615f643c412de5d16dd1728960cb47c441044d4e2418955e32b4105beea`, same APK in both captures.
- **Device:** POCO 23076PC4BI (`sky_p_in`), Android 13 / MIUI V14.0.5.0.TMWINXM, SoC SM4450
  (Snapdragon 4 Gen 2 class, Adreno 6xx), 8 cores, 3,563,040 KiB RAM, 1080x2460 @ 60 Hz panel.
- **Method:** decoded both Perfetto `device.pftrace` files directly (ftrace `print`/atrace sections,
  scheduler, CPU/GPU clock events) and joined them to logcat telemetry using the trace `clock_snapshot`
  (boot↔realtime) mapping. Span pairing was done per thread in timestamp order; two-slice `queueBuffer`
  / `dequeueBuffer` / `eglSwapBuffers` nesting is preserved as recorded.
- **Records read:** `category9_final_verification.md`, `category9_phase5_delivery_record.md`,
  `category9_phase6_delivery_record.md`, `category9_phase4_implementation_plan.md` (P4.1–P4.6),
  `category9_phase0_phase1_device2_evidence_audit.md` (§6–§7), plus the engine sources cited below.

---

## 1. Executive summary

The two captures are **not a like-for-like A/B**: the first is a steady 30 s window on one legacy 2D
filter (`cartoon_puff_lite`, inferred from the first switch in the second capture's logcat); the second
is a 40 s tour through 12 modern pass-graph filters (2D beauty and hybrid 3D/2D). The 58.3 → 35.2 FPS
drop is real as a *tour average*, but the per-filter steady range is **10.1–60.0 FPS**, and the two
filters that produce the worst numbers are full-resolution beauty chains running on **Tier A**.

| Investigated symptom | Verdict | Primary evidence |
|---|---|---|
| GPU p95 87.32 ms | **Confirmed reading**; bimodal tail, untraced snapshot | Last telemetry snapshot 15:24:08.642 (gpu p50 7.48, p95 87.32, `GPU_BOUND`), 2.77 s after switch to `light_lens`; trace ended 15:23:59.12. `ref_natural_beauty` in-trace steady is GPU ≈84 ms p95 (swap p50 85.7 ms) |
| Rendered FPS 58.3 → 35.2 | **Confirmed** (frame counter and traces) | 2227/38.213 s = 58.28 FPS; 1425/40.439 s = 35.24 FPS. Traces: 1740/29.89 s = 58.2 FPS; 1067/29.89 s = 35.7 FPS |
| 12 governor resets during filter switching | **Confirmed defect** | 12 `FilterRepository: Switched` lines and 12 `PerformanceGovernor: Reset` lines; only **one** ladder step in 40 s (Step 1a at 15:23:32.735, 4.59 s after reset) |
| Tracker cadence 30 → 24 Hz during GPU-bound overload | **Confirmed as a target change; no runtime effect observed** | Step 1a log fires once; trace `Xelvic#yuvConvert` = 432 (capture 1) / 437 (capture 2) ≈ **14.5 Hz** in both, matching the camera ImageReader counter (432/437 acquisitions); target 24 Hz was reset to 30 Hz 1.08 s later |
| QueueBuffer delays reaching 189 ms | **Confirmed; not the GL thread's queue** | Worst 189.8 ms at 15:23:44.197 on HWUI RenderThread (tid 29433, `MainActivity` window), matching RenderInspector `max=189 ms` at 15:23:48.153; GL-thread `queueBuffer` max 100.7 ms (p50 82 ms in `ref_natural_beauty`). It is GPU backpressure from full-resolution beauty |
| Full-resolution beauty and hybrid at 1080×2460 | **Confirmed** | RT budget live 32.5–36.5 MB @1080x2460 (reference 25.4–28.5 MB @1080x1920), `renderOwnerTargetBytes=0`, all post targets full-res except authored `passScaleOverrides`; `ref_natural_beauty` 10.1 FPS, `botanical_blush_hybrid` 26.3 FPS |

**Root-cause chain (all confirmed in code + runtime evidence):**

1. The POCO is classified **not low-end** (RAM 3.6486 GB > 3.6e9-byte threshold; 8 cores > 4; the Adreno
   6xx prefix is in the *HIGH* GPU family list), so `PerformanceGovernor.reset()` logs
   `tier=A cadence=30Hz` on every switch. Tier A carries no `passScaleOverrides` for
   `ref_natural_beauty`, `botanical_blush`, `ref_beauty` or `light_lens`, so the authored P4.1
   half/quarter beauty path is **dormant on the only tier that runs** (D-01).
2. Every filter switch calls `governor.reset()`, which clears the frame window and load-derived
   demotion state and restarts the 3 s dwell + 1.5 s demotion delay (4.5 s minimum to act). The median
   switch dwell is **3.13 s**: in 8 of 11 intervals the governor is reset before its 4.5 s minimum, and
   of the 3 intervals longer than 4.5 s only `rainbow_daydream` exceeded the 40 ms budget (D-02).
3. The ladder is **bottleneck-blind**: its first action during `GPU_BOUND` is tracker cadence (Step 1a)
   while the tracker runs on the **CPU delegate**; analysis size (Step 1b) is a no-op at defaults
   (320 == floor 320); TAA/MSAA/OIT (Steps 1c/1d) are **inert** (`renderOwnerTargetBytes=0` for every
   snapshot); Step 2 (tier A→B) is 7 steps ≈ **31.5 s** of continuous >40 ms overload away. The 40 ms
   budget also treats 26–39 ms p95 (e.g. `botanical_blush` at 31.5 FPS) as acceptable (D-03).
4. There is **no engine-level render-resolution or GPU-shed lever** for post-heavy 2D filters; the only
   GPU cost control is package-authored tier pass scale for three allow-listed beauty effects
   (`skinSoften`, `bilateral`, `softFocus`). `blur` (`dream_blur`, radius 5.8 in `rainbow_daydream`) is
   full-res; `isPreviewQualityReduced` has no renderer consumer (O-01/O-02).
5. Telemetry's `bufferAcquireMs` is measured **after** `onFrameStart()` has already made the first GL
   call (`gpu.beginFrame()` → `glGenQueries`/`glBeginQuery`), which is what dequeues the buffer. It
   therefore reads 0.01 ms while the trace shows `dequeueBuffer` p50 13.0 ms in capture 1 nested in
   `Xelvic#frame`. `cpuFrameMs` includes that wait and the baseline is mislabelled `CPU_BOUND`
   (real `Xelvic#renderFrame` p50 0.62 ms / p95 2.43 ms) (D-04).

**Not defects (deliberate or contextual):** the governor's preservation of thermal/memory latches across
reset (Phase 0 contract); Tier A staying at 1.0 until visual sign-off (Phase 4 P4.1); P4.6b occlusion
gate and Step 5 preview-quality flag being opt-in/off; the 15 Hz tracker floor and 30 Hz ceiling; the
128 MB RT contract; `queueBuffer` blocking being backpressure rather than a BufferQueue bug.

---

## 2. Evidence base and measurement caveats

### 2.1 Trace windows vs logcat windows

| Capture | Logcat telemetry window | Trace window (local time) | Switches covered |
|---|---|---|---|
| `first_capture` (steady, `cartoon_puff_lite`) | 15:20:57.177 – 15:21:35.390 (20 snapshots) | 15:20:58.26 – 15:21:28.15 (29.89 s) | none |
| `second_capture` (switch tour) | 15:23:28.203 – 15:24:08.642 (21 snapshots) | 15:23:29.23 – 15:23:59.12 (29.89 s) | 9 of 12 |

The second trace ends at 15:23:59.12: the switch to `ref_face_paint` (FilterRepository 15:24:01.478,
lens switch/reset 15:24:01.523), the switch to `light_lens` (15:24:05.870 / reset 15:24:05.941), the
final QueueBuffer warnings (15:24:01.522, 15:24:08.157) and the 87.32 ms snapshot (15:24:08.642) are
**outside the trace**. The first trace ends
7.2 s before the last telemetry snapshot.

### 2.2 Telemetry windows are rolling 120-frame windows, not 2-second windows

`Phase0Telemetry` keeps `RollingStats(120)` (`Phase0Telemetry.kt:52,85`). A snapshot printed every 2 s
therefore describes the last 120 frames: ~2.1 s at 58 FPS, ~12 s at 10 FPS. At low FPS a snapshot mixes
the previous and current filter, so p50 can stay at 7–8 ms while p95 carries the new filter's 84 ms
frames. Per-filter truth therefore comes from the trace; logcat snapshots are read only as context.

### 2.3 Trace-level measurement limits

- `Xelvic#pass:*` spans are **CPU command-submission** spans (`System.nanoTime` around the pass block),
  not GPU time. Per-pass GPU time is not available anywhere (Phase 4 plan limitation 1). The single
  frame-level GPU signal is the `GL_TIME_ELAPSED` query reported in logcat `gpuFrameMs`; the trace's
  "GPU completion" counter carries only fence counts (0–4), not durations.
- The `surfaceflinger` category captures BufferQueue/HWUI `queueBuffer`, `dequeueBuffer`,
  `eglSwapBuffers`, `waitForever`; it does not identify which post shader consumed the GPU.
- The GPU clock timeline (`gpu_cc_gx_gfx3d_clk_src`) is present and is used below; CPU/GPU frequency
  events are out of global order in the file and were sorted before analysis.
- `RenderInspector: QueueBuffer time out` log lines are SurfaceFlinger's per-window messages; the
  189 ms peak belongs to `MainActivity`'s HWUI window (tid 29433), not the GL `SurfaceView` (tid 29438).

### 2.4 Capture metadata limitations

Both `meta.json` files report `device_class=null`, `scoreable=false`, and
`preconditions.satisfied=false`: brightness 35 (expected 128), refresh rate not pinned
(`refresh_min_hz=null`, max 60.0), airplane mode off, USB charging. Both captures share process PID
29406 and the same APK; logcat begins after process start, so GL renderer, device profile application
and initial filter selection are not logged. The first capture's active filter is inferred from the
second capture's first switch line (`cartoon_puff_lite -> rainbow_daydream`); the ~2-minute gap between
captures is unobserved (frames went 10972 → 16104 over ~113 s, ≈45 FPS average).

Thermal: `ThermalHalWrapper: ThermalHAL not initialized` appears 6,326 times; every snapshot reports
`thermalStatus=0(NONE) headroom=n/a`, `pgscan*=n/a`. CPU (big cores 2208 MHz) and GPU clocks
(605 MHz max in capture 1; 765/850/955 MHz in capture 2, **pinned at 955 MHz** from 15:23:44.287 to
15:23:48.329) show no frequency throttling. No thermal conclusion can be drawn on this device.

---

## 3. Timeline: filter switches, resets, telemetry, trace

Times are local (device clock). `Δ prev` is the dwell since the previous switch; `Reset` is the
`PerformanceGovernor: Reset` line at the same instant (all log `tier=A cadence=30Hz thermal=0
memPressure=false`).

| Switch time | New filter | Δ prev | Trace steady FPS (trace) | Trace `queueBuffer` p50 / p95 ms (GL 29438) | Trace `eglSwap` p50 / p95 ms | Telemetry snapshots inside this interval (time: gpu p50/p95, fi p50/p95, bottleneck) |
|---|---|---|---|---|---|---|
| 15:23:28.144 | `rainbow_daydream` | — | 14.3 | 50.2 / 61.6 | 51.3 / 62.9 | 28.203: 44.71/51.74, 50.12/66.83, GPU_BOUND; 30.281: 46.35/65.77, 57.86/86.61, GPU; 32.280: 52.36/68.37, 66.83/86.61, GPU |
| 15:23:33.785 | `botanical_blush_hybrid` | 5.64 | 26.3 | 24.9 / 34.0 | 26.3 / 34.6 | 34.312: 59.09/69.46, 67.26/83.58, GPU; 36.319: 44.52/68.37, 63.01/83.54, GPU |
| 15:23:36.914 | `ref_astc_texture` | 3.13 | 58.3 (0.84 s all frames) | — | — | — |
| 15:23:37.722 | `botanical_blush` | 0.81 | 31.5 | 19.6 / 26.2 | 20.9 / 27.8 | 38.336: 28.36/43.96, 33.82/50.14, GPU; 40.363: 23.48/36.31, 33.41/50.12, GPU; 42.361: 26.34/36.84, 33.41/50.12, GPU |
| 15:23:42.541 | `ref_realistic_eyewear` | 4.82 | 60.0 | 2.2 / 7.8 | 3.7 / 8.0 | — |
| 15:23:44.105 | `ref_natural_beauty` | 1.56 | **10.1** | **82.0 / 88.5** | **85.7 / 92.3** | 44.450: 8.03/36.28, 19.07/50.12, GPU; 46.471: 8.03/83.86, 19.07/108.59, GPU; 48.478: 8.24/84.15, 25.28/116.95, GPU |
| 15:23:47.909 | `approved_rectangular_eyewear` | 3.80 | 57.8 | 1.1 / 8.2 | 1.8 / 8.8 | 50.477: 9.62/75.64, 18.41/93.84, GPU; 52.486: 9.09/10.50, 16.72/26.18, CPU_BOUND |
| 15:23:53.784 | `ref_face_image_parity` | 5.88 | 59.2 | 0.9 / 2.8 | 1.5 / 3.3 | 54.501: 8.60/10.85, 16.71/33.40, UNKNOWN |
| 15:23:55.431 | `multi_prop` | 1.65 | 58.6 | 1.1 / 7.6 | 1.8 / 8.2 | 56.529: 7.64/9.18, 16.71/24.14, CPU_BOUND; 58.526: 8.02/9.57, 16.72/30.47, CPU_BOUND |
| 15:23:58.547 | `ref_beauty` | 3.12 | 30.2 (0.53 s traced) | — | — | 00.552: 19.02/22.92, 27.28/50.11, UNKNOWN |
| 15:24:01.478 (reset 01.523) | `ref_face_paint` | 2.93 | not traced | — | — | 02.580: 20.22/23.22, 33.41/50.12, UNKNOWN; 04.580: 7.34/11.59, 16.71/27.27, CPU_BOUND |
| 15:24:05.870 (reset 05.941) | `light_lens` | 4.39 | not traced | — | — | 06.617: 6.97/12.34, 16.71/65.21, UNKNOWN; **08.642: 7.48/87.32, 17.83/116.01, GPU_BOUND** |

**Governor events:** exactly one degradation line in the whole capture:
`15:23:32.735 Degraded Step 1a (demote:frameP95=83.5ms): tracker cadence -> 24Hz`, which is 4.59 s
after the 15:23:28.148 reset (dwell 3.0 s + demote delay 1.5 s + ~0.09 s evaluation cadence). The next
reset (15:23:33.818) restores cadence 30 Hz 1.08 s later. `botanical_blush` (≈32 ms frames) and
`botanical_blush_hybrid` (≈38 ms) never exceed the 40 ms budget; `ref_natural_beauty` (≈99 ms) only lasts
3.80 s, less than the 4.5 s minimum; `light_lens` is untraced. Zero `Promoted` lines; zero thermal or
memory-pressure events.

**RenderInspector warnings (10):** 15:23:31.331 (count 48, avg 35, max 106), 36.343 (57, 19, 69),
36.963 (6, 24, 62), 38.312 (17, 21, 44), 40.222 (16, 17, 46), 42.538 (16, 17, 39), **48.153 (34, 54,
189)**, 01.522 (51, 18, 52), 01.634 (2, 26, 29), 08.157 (14, 58, 103 ms).

**Worst GL-thread stalls (trace):** `eglSwapBuffers` max 102.2 ms at 15:23:44.814, 100.5 ms at
44.186; `queueBuffer` max 100.7 ms at 44.816 (first frames of `ref_natural_beauty`).
**Worst HWUI stalls (trace):** `queueBuffer` on tid 29433: 189.8 ms at 15:23:44.197, 177.5 ms at
45.526, 136.2 ms at 47.966 — all inside the `ref_natural_beauty` interval and its exit.

---

## 4. Findings

### 4.1 Governor and tier policy

**D-01 — Entry-tier device is classified as high-end (confirmed defect, high).**
`ThermalMonitor.detectLowEndDevice` (`ThermalMonitor.kt:55-72`) returns low-end only if
`isLowRamDevice`, `totalMem <= 3_600_000_000` bytes, or `cores <= 4`. This device reports
3,563,040 KiB = **3,648,552,960 bytes**, which is 48.5 MB above the threshold, and 8 cores. Every reset
log confirms the consequence: `tier=A cadence=30Hz`. `DeviceProfile.classify`
(`DeviceProfile.kt:89-111`) only flags pre-2018 GPU families as LOW; any renderer containing
`adreno (tm) 6` is classified HIGH, so an SM4450/Adreno 6xx entry SoC cannot lower the ceiling either.
The KDoc in `ThermalMonitor.kt:51-53` also says low-end devices start at Tier C while the code starts
them at Tier B. Impact: Tier A is the only tier ever rendered for 13 filters; P4.1 scale overrides
authored under B/C are never selected for `ref_natural_beauty`, `botanical_blush`, `ref_beauty` and
`cartoon_puff_lite`; `light_lens` has no scale override in any tier.

**D-02 — Every filter switch resets the session and restarts the dwell, so the ladder cannot act
(confirmed defect, high).** `XelvicGlSurfaceView.activeEffect` setter (`XelvicGlSurfaceView.kt:146-154`)
calls `governor.reset()` whenever the package id changes. `reset()` (`PerformanceGovernor.kt:991-1063`)
sets `lastChangeTimeMs = nowMs` (line 1040), clears `frameWindowCount`/`frameWindowIndex` (1030-1031),
resets p95 to 16.6 ms (1033-1034), sets `targetTrackerCadenceHz = 30` (1001), and clears
`warmupUntilMs = 0` (1044). `evaluate()` refuses any change until `dwellWindowMs` (3 s, line 1235), then
requires `demoteDelayMs` (1.5 s) of continuous overload (1260-1262). With 12 switches over 40 s (11 dwells:
5.64, 3.13, 0.81, 4.82, 1.56, 3.80, 5.88, 1.65, 3.12, 2.93, 4.39 s; median 3.13 s), only three dwells
exceed 4.5 s, and only `rainbow_daydream` both exceeded it and exceeded the 40 ms budget. The single
observed step (`24 Hz`) was discarded 1.08 s later. No warm-up is started on a filter switch even though
the class KDoc (`PerformanceGovernor.kt:30-33`) and `CameraSession.triggerWarmup` describe a 3 s
filter-switch warm-up; `triggerWarmup` has no filter-change caller.

**D-03 — The ladder is bottleneck-blind and mostly inert for this render path (confirmed defect,
high).** `degradeOneStep` (`PerformanceGovernor.kt:1344-1483`) executes in fixed priority:
1a tracker cadence 30→24→20→15 (1364-1374), 1b analysis size (1376-1388), 1c TAA then MSAA (1392-1405),
1d OIT (1416-1422), 2 tier A→B→C (1424-1447), 3 texture cap (1449-1456), 4 occluder segments
(1458-1471), 5 preview quality (1473-1480). Against the evidence:

- During `GPU_BOUND` (`gpu p95 > 25 ms`, `BottleneckAttributor.kt:86,187`) the first action is tracker
  cadence. The tracker defaults to the **CPU delegate** (`CameraController.kt:285`,
  `ProviderConfig.useGpu=false`, `FaceGeometryProvider.kt:27`), so it does not reduce GPU load; the
  measured analysis stream is already ≈14.5 Hz (see 4.2), below the 24/20 Hz targets and just below the
  15 Hz floor.
- Step 1b is a no-op at defaults: `DEFAULT_MIN_ANALYSIS_LONG_EDGE_PX = 320`
  (`PerformanceGovernor.kt:135`) equals the non-iris starting size 320 (line 282); on a low-end device
  the 224 starting size is coerced up to the same 320 floor (lines 298-300, 1002-1003).
- Steps 1c/1d set TAA/MSAA/OIT flags, but `renderOwnerTargetBytes=0` in all 41 snapshots across both
  captures (`Phase0Telemetry.kt:70,193-195`; `XelvicGlSurfaceView.kt:193-195`) — no TAA, MSAA or OIT
  targets exist for any of the 13 filters. These three steps consume dwells without touching GPU cost.
- Consequently Step 2 (the only step that activates the authored half/quarter overrides) is up to
  **7 steps × 4.5 s ≈ 31.5 s** of uninterrupted >40 ms overload away from a clean session.
- `maxFrameP95Ms` is 40 ms (line 91; `refreshFrameBudget` 412-426 yields `max(40, cadence*1.10)` = 40 ms
  at 60 Hz). `botanical_blush` at 31.5 FPS (≈32 ms frames) is therefore classified below overload and is
  never demoted; `botanical_blush_hybrid` at 26.3 FPS is borderline. The governor is designed to permit
  ~25–33 FPS without action.
- `reset()` runs on the main thread while `evaluate()` / `recordFrameDuration()` run on the GL thread
  and `CameraSession` reads `targetTrackerCadenceHz` on the analysis thread; the touched fields
  (`currentTier`, `targetTrackerCadenceHz`, `lastChangeTimeMs`, `frameWindowCount`, …) are not
  `@Volatile` or synchronized. This is a static data-race risk (D-07, medium), not observed as a failure
  in these captures.

### 4.2 Tracker cadence and signal pipeline

**D-05 — The 30→24 Hz demotion has no measurable runtime effect and the real rate is not observable
(confirmed defect/measurement gap, medium-high).** Trace evidence, both captures:

| Measure | Capture 1 (target 30 Hz) | Capture 2 (target 30→24 Hz at 32.735, reset 33.818) |
|---|---|---|
| `Xelvic#yuvConvert` spans / 30 s | 432 → **14.48 Hz** | 437 → **14.62 Hz** |
| Inter-conversion gap p50 / p90 | 69.7 / 87.3 ms | 67.5 / 80.2 ms |
| Camera `ImageReader-640x360…` acquisitions (counter 0 events) | 432 | 437 |
| Per-second `yuvConvert` around the demotion | — | 15:23:31: 14, 32: 16, 33: 14, 34: 15 — no step |

The camera analysis ImageReader delivers ~14.5 frames/s in both captures (AE/low-light or CameraX
`KEEP_ONLY_LATEST` pacing; not distinguishable from this evidence) and the provider's single-in-flight
inference gate (`isInferenceInFlight`, `MediaPipeFaceGeometryProvider.kt:2727-2731, 2741-2765`) and
session pre-filter (`CameraSession.kt:995-1017`) sit above it. `measuredTrackerRateHz`
(`CameraSession.kt:227-234`) is computed but never logged; `providerCadenceDeferredCounter` and
per-frame `inferenceMs` are not in the capture. Therefore (a) the 30→24 Hz target change cannot be shown
to affect anything, (b) target 24/20 Hz is above the stream's achievable 14.5 Hz, and (c) the cadence
step cannot help a GPU-bound frame because the tracker is on CPU. Signal pipeline itself shows no
render-thread contention: `Xelvic#yuvConvert` p50 0.57–0.76 ms, `Xelvic#renderFrame` p50 0.62 ms
(capture 1) and 2.5–14.6 ms per filter (capture 2); all heavy-filter stalls are in
`eglSwapBuffers`/`queueBuffer` waiting on the GPU (`ref_natural_beauty`: `renderFrame` p50 12.2 ms vs
swap p50 85.7 ms).

### 4.3 Render resolution, post-processing and hybrid path

**Measured cost by filter (trace steady, first 1.2 s after each switch excluded; "Tier A plan" is the
resolved post chain from the manifest with `TierPolicy.snapPostScale` and the P4.1 allow-list):**

| Filter (Tier A runtime) | Post chain at Tier A (scaled only if allow-listed) | Other nodes | Steady FPS | `renderFrame` p50/p95 | `eglSwap` p50/p95 | `queueBuffer` p50/p95 |
|---|---|---|---|---|---|---|
| `cartoon_puff_lite` (capture 1, legacy schema, no pass spans) | `soft_skin`(bilateral 1.0), `main_shape`(warp), `eye_boost`(warp) | none | 58.2 (cadence) | 0.62 / 2.43 | 1.52 / 5.37 | 1.10 / 4.36 |
| `rainbow_daydream` | `skin_smooth`(bilateral **0.5**), `dream_blur`(blur **1.0**), `dream_glow`(softFocus **0.25**), `warm_grade`(colorGrade 1.0) | 2 occluder, 1 recolor, 1 model, 12 sprite | **14.3** | 14.6 / 30.1 | 51.3 / 62.9 | 50.2 / 61.6 |
| `botanical_blush_hybrid` | `skin_smooth`(bilateral 0.5) | 1 occluder, 1 recolor, 2 faceMesh, 3 model | **26.3** | 7.5 / 17.1 | 26.3 / 34.6 | 24.9 / 34.0 |
| `ref_astc_texture` | none | 1 sprite | 58.3 | — | — | — |
| `botanical_blush` | `skin_smooth`(bilateral **1.0**) | 3 recolor, 1 faceMesh | **31.5** | 8.7 / 17.7 | 20.9 / 27.8 | 19.6 / 26.2 |
| `ref_realistic_eyewear` | none | 2 occluder, 3 model | 60.0 | 4.6 / 10.3 | 3.7 / 8.0 | 2.2 / 7.8 |
| `ref_natural_beauty` | `skin_bilateral_smooth`(bilateral **1.0**), `skin_tone_balance`(colorGrade 1.0), `nose_highlight`(colorGrade 1.0), `soft_skin_glow`(softFocus **1.0**), `subtle_nose_shape`(warp 1.0) | 2 recolor | **10.1** | 12.2 / 27.0 | 85.7 / 92.3 | 82.0 / 88.5 |
| `approved_rectangular_eyewear` | none | 2 occluder, 1 model | 57.8 | 4.0 / 12.7 | 1.8 / 8.8 | 1.1 / 8.2 |
| `ref_face_image_parity` | none | 8 sprite | 59.2 | 2.6 / 4.5 | 1.5 / 3.3 | 0.9 / 2.8 |
| `multi_prop` | none | 1 model, 2 sprite | 58.6 | 2.7 / 9.1 | 1.8 / 8.2 | 1.1 / 7.6 |
| `ref_beauty` | `beauty_skin_soften`(skinSoften **1.0**), `beauty_warm_grade`(colorGrade 1.0) | none | 30.2 (0.53 s) | — | — | — |
| `ref_face_paint` | none | 1 faceMesh | not traced | — | — | — |
| `light_lens` | `face_subtle_morph`(warp 1.0), `skin_bilateral_smooth`(bilateral **1.0**), `light_soft_focus`(softFocus **1.0**), `light_tone_grade`(colorGrade 1.0), `portrait_vignette`(vignette 1.0) | 2 recolor | not traced | — | — | — |

**O-01 — Full-resolution Tier A beauty chains are the dominant GPU cost (confirmed optimization
opportunity / policy gap, high).** The Tier B overrides that P4.1 was built for exist for
`ref_natural_beauty` (bilateral 0.5, softFocus 0.25), `botanical_blush` (bilateral 0.5), `ref_beauty`
(skinSoften 0.5) and `cartoon_puff_lite` (bilateral 0.5), and Tier C for `rainbow_daydream` (unscaled
but reduced params). None are reached (D-01 + D-02 + D-03). `rainbow_daydream` already gets half/quarter
scaling at Tier A but its `dream_blur` (`effect: "blur"`, radius 5.8, amount 0.79) is **not in the
allow-list** (`PostRenderer.kt:97-104`: `skinSoften`, `bilateral`, `softFocus` only) and runs at
1080×2460; `warm_grade` is full-res too. `light_lens` has no `passScaleOverrides` in A, B or C.
`colorGrade`, `warp`, `vignette`, `lut`, `grain`, `sharpen` are always full-res by design.

**O-02 — No engine-level GPU-shed lever or render-scale exists (confirmed structural gap, high).**
Scene (`$scene`), ping-pong and post targets are viewport-sized: the RT model logs 32,545,800–
36,531,000 B live @1080x2460 vs 25,401,600–28,512,000 B reference @1080x1920, `declared=none`,
`overDeclaredAtLive=false`, `overEngineCapAtLive=false`; `rtPoolBytes` 27,232,200 B. The only scale
inputs are package `passScaleOverrides` for allow-listed post nodes (`RenderGraph.kt:1716-1738`,
`PostRenderer.kt:1822-1856`) and declared named-RT `resolutionScale`. `isPreviewQualityReduced`
(Step 5, `PerformanceGovernor.kt:619,1474-1480`) is a boolean with **no renderer consumer** (grep of
`app/src/main/java` shows only governor reads/writes); `allowPreviewQualityReduction=false` by default.
There is no knob in `applyRenderCostOverlays` (`PerformanceGovernor.kt:607-616`) beyond
`disableTaa/disableMsaa/disableOit` — the three knobs that are inert for these filters.

**O-03 — Fixed pass-graph overhead and hybrid path (optimization opportunity, medium; GPU cost not
directly measurable).** Every modern filter executes the full pass list every frame: `clear_depth`,
`occluders`, `opaque_nodes`, `transparent_nodes`, `camera_frame`, `camera_pixel_passes`, `post_nodes`,
`final_output` each appear 1067–1068 times in 1067 frames (`overlay_nodes` 1002), including
2D-only `ref_natural_beauty` / `ref_beauty` which have no 3D nodes. CPU dispatch is small
(`post_nodes` p50 0.04 / p95 4.70 ms; `camera_pixel_passes` 0.02 / 6.44; `opaque_nodes` 0.33 / 2.95;
`transparent_nodes` 0.22 / 2.12; `occluders` 0.19 / 0.98), so the saving is unproven GPU-side (full-res
FBO binds/clears/blits and empty draws), but `botanical_blush_hybrid` reaches only 26.3 FPS with half-res
bilateral, versus 57–60 FPS for 3D-only eyewear filters at full resolution — the hybrid scene/post
combination is a distinct cost centre worth a RenderDoc/AGI pass.

### 4.4 Signal pipeline and telemetry integrity

**D-04 — `bufferAcquireMs` measures the wrong GL call; the baseline is misattributed as CPU-bound
(confirmed defect, high for measurement/policy).** In `XelvicGlSurfaceView.onDrawFrame`, the trace
section and GPU timer open first: `phase0Telemetry.onFrameStart()` (`XelvicGlSurfaceView.kt:904`) →
`tracing.begin("Xelvic#frame"); gpu.beginFrame()` (`Phase0Telemetry.kt:139-142`). `beginFrame()` issues
`glGenQueries` + `glBeginQuery` (`AndroidTelemetryBackends.kt:176-180`, `GpuFrameTimer.kt:84`), which is
the first GL call on the new frame and is what dequeues the back buffer. The timed block is the later
`glClear(GL_DEPTH_BUFFER_BIT)` (`XelvicGlSurfaceView.kt:945-947`). Trace nesting proves the order in
capture 1: `Xelvic#frame` starts at +1.00 ms, `dequeueBuffer` runs +1.13…+14.81 ms, `Xelvic#renderFrame`
starts +15.04 ms. Consequences:

- Logcat reports `bufferAcquireMs p50=0.01 p95=0.01` in **all 41 snapshots** while the trace shows GL
  `dequeueBuffer` p50 **13.01 ms** / p95 18.34 ms (capture 1) and p50 4.74 / p95 15.99 / max 40.08 ms
  (capture 2).
- `cpuFrameMs = frameWallMs - bufferAcquireMs - snapshotReadbackMs` (`XelvicGlSurfaceView.kt:1124-1125`)
  therefore still contains the dequeue wait: capture 1 `cpuFrameMs` p50 14.1–15.1 ms matches
  `onDrawFrame` p50 14.76 ms, while real CPU submission `Xelvic#renderFrame` is p50 **0.62 ms** / p95
  **2.43 ms** and GPU time is p50 7.2–8.1 / p95 10.0–11.1 ms.
- `BottleneckAttributor` (`BottleneckAttributor.kt:85-107`) takes `cpuDrawMs = cpuFrameStats.p95()`:
  capture 1 is labelled `CPU_BOUND` in every snapshot (`cpuDraw 22.0ms > 70% of frame 26.3ms`), and its
  `PRESENT_LIMITED` branch (requires `bufferAcquireMs >= 0.5 × frame`) is unreachable because the
  signal is ≈0. The capture is actually at panel cadence, limited by the present path
  (`dequeueBuffer` 13 ms of a 14.7 ms frame, 58.3 FPS), not by CPU work.
- Capture 2's `CPU_BOUND` snapshots (15:23:52–15:23:58) are likewise inflated by `dequeueBuffer`
  (p95 16 ms) and do not indicate CPU saturation: GL `renderFrame` p95 is 17.7 ms and the big cores run
  at 2208 MHz.

The other attribution thresholds are documented policy (`GPU_BOUND_MS = 25`, `CPU_SHARE = 0.70`,
`TRACKER_AGE_MS = 120`). Their interaction with the rolling 120-frame window means `UNKNOWN` appears
whenever gpu p95 is 12–25 ms while frame p95 is 33–65 ms (15:23:54.501, 15:24:00.552, 15:24:06.617),
and `GPU_BOUND` persists ~2 s after leaving `ref_natural_beauty` because the window still holds its
frames (15:23:48.478–50.477).

**O-04 — Telemetry is not segmented by filter epoch (observability opportunity, medium).** There is no
per-package reset or epoch tag in the log report (`resetSession()` exists at `Phase0Telemetry.kt:366`
but has no caller). Per-filter attribution is impossible from logcat alone; the plan's acceptance
therefore requires either epoch-tagged reports or a window reset on package change (telemetry-only).

### 4.5 Existing optimizations: activation status at runtime

| Optimization (source) | Runtime status in these captures | Evidence |
|---|---|---|
| P4.1 half/quarter beauty + canonical post scale (`RenderGraph.kt:1716`, `PostRenderer.kt:1822`) | **Partially active** — active only where Tier A declares it: `rainbow_daydream` (bilateral 0.5, softFocus 0.25), `botanical_blush_hybrid` (bilateral 0.5). **Inactive** for `ref_natural_beauty`, `botanical_blush`, `ref_beauty`, `cartoon_puff_lite` (overrides exist only in B/C); `light_lens` has no override in any tier | Reset logs `tier=A`; no Step 2 line; manifest-derived Tier A plan table (4.3) |
| P4.1 full-resolution composite of scaled result (BUG-02/BUG-05 fixes) | Active only when a scale < 1 is active (same two filters) | Code path `PostRenderer.kt:1013, 2318-2450`; no runtime toggle |
| P4.6a empty/off-screen beauty coverage skip | Code path present; no log/counter; coverage not observable | `PostRenderer.kt:1782-1805`; no trace section for skip |
| P4.6b one-frame-late occlusion gate | **Not active** (opt-in, disabled by default) | `PostRenderer.kt:1720-1721`; default null |
| AA shed — TAA/MSAA (Step 1c, R6) | **Inert** for all 13 filters (no TAA/MSAA targets) | `renderOwnerTargetBytes=0` in all snapshots |
| OIT peel shed (Step 1d, S3-1) | **Inert** (no OIT layers/targets) | `renderOwnerTargetBytes=0`; manifests have no `oitLayers` |
| Step 1b analysis-size reduction | **Structurally dead at defaults** (starting 320 = floor 320; low-end 224 coerced to 320) | `PerformanceGovernor.kt:135, 282, 298-300, 1376-1388` |
| Step 5 preview-quality reduction (P98) | **Flag only** — no renderer consumer, off by default | `PerformanceGovernor.kt:1474-1480`; grep |
| Display-capped frame-p95 suppression (P2.4) | Inactive (cadence 16.66 ms, frames not display-capped) | `displayCadenceMs`; snapshots |
| Thermal floor / heavy / suspend (Phase 3 P3.1) | Untested; thermal HAL unavailable, status 0 throughout | logcat `ThermalHalWrapper` errors |
| Memory-pressure latch/recovery (Phase 3) | Not exercised (no trims/lowmemorykiller lines) | logcat |
| Texture cache eviction / residency (P4.5 mipmaps/ASTC) | `textureCacheBytes` grows 1.31 → 15.12 MB across the 12 filters; `engineOwnedGpuBytes` 28.5 → 42.35 MB; no eviction logged. `ref_astc_texture` ships `badge.astc` + `badge.png`; which path uploaded is not logged; filter runs at 58.3 FPS so not a bottleneck | telemetry `engineOwnedGpuBytes` lines; `ls assets` |
| BUG-01 / 03 / 04 / 05 / 06 / 09 fixes | In tree; their paths are not exercised/observable in these captures | prior records; no filter-switch photo/video capture |

### 4.6 Signal-pipeline note

`SignalPipeline` / `LatencyCompensator` run off the GL thread or inside `renderFrame`; the trace shows
`Xelvic#renderFrame` p50 0.62 ms (capture 1) and 2.5–14.6 ms per filter steady (capture 2), always
below one 60 Hz period, while the frame is lost in `eglSwapBuffers`/`queueBuffer` wait on the GPU
(up to 85.7 ms p50). No signal-pipeline CPU or allocation bottleneck is evidenced. The one
signal-side issue is the cadence contract described in D-05: the tracker consumes ~14.5 analysis
frames/s regardless of the 30/24 Hz target, and the governor's `resultAgeMs` / `conversion+inference`
inputs are not logged, so tracker-cost attribution cannot be verified in this evidence set.

---

## 5. Classification summary

### Confirmed defects

| ID | Severity | Defect | Key locations |
|---|---|---|---|
| D-01 | High | Entry device classified high-end (RAM threshold 3.6e9 bytes vs 3.6486e9; 8 cores; Adreno 6xx prefix = HIGH) → Tier A only; P4.1 B/C overrides dormant | `ThermalMonitor.kt:55-72`; `DeviceProfile.kt:57-111` |
| D-02 | High | Filter switch calls `reset()`, wiping load state + frame window and restarting 3 s dwell + 1.5 s delay; 12 resets, 1 step; no filter-switch warm-up despite KDoc | `XelvicGlSurfaceView.kt:146-154`; `PerformanceGovernor.kt:991-1063, 1234-1299` |
| D-03 | High | Ladder is bottleneck-blind and inert on this path: GPU-bound → cadence (CPU tracker) first; Step 1b dead; TAA/MSAA/OIT steps inert; Step 2 is ~31.5 s away; 40 ms budget permits ~25–33 FPS | `PerformanceGovernor.kt:88-115, 1344-1483`; `BottleneckAttributor.kt:85-107` |
| D-04 | High (measurement/policy) | `bufferAcquireMs` measures the GL call after `gpu.beginFrame()` already dequeued; reads 0.01 ms vs 13 ms trace; `cpuFrameMs` and `CPU_BOUND` verdicts corrupted; `PRESENT_LIMITED` unreachable | `XelvicGlSurfaceView.kt:904, 945-947, 1124-1125`; `Phase0Telemetry.kt:139-142`; `GpuFrameTimer.kt:76-99` |
| D-05 | Medium-High | Tracker cadence demotion (30→24 Hz) has no measurable effect: stream ≈14.5 Hz in both captures; CPU delegate; rate/defer counters not logged; 15 Hz floor at/below achieved rate | `CameraSession.kt:227-234, 995-1017`; `MediaPipeFaceGeometryProvider.kt:2727-2765`; `CameraController.kt:285` |
| D-06 | Medium (symptom) | UI HWUI `queueBuffer` up to 189.8 ms / 10 RenderInspector warnings on `MainActivity` window during `ref_natural_beauty`; GL `queueBuffer` max 100.7 ms | trace 15:23:44.197–48.153; logcat RenderInspector |
| D-07 | Medium (static) | `reset()` (main thread) races with GL-thread `evaluate()`/`recordFrameDuration()` and analysis-thread reads on non-volatile fields | `XelvicGlSurfaceView.kt:151`; `PerformanceGovernor.kt:991-1063` |

### Optimization opportunities (not defects by themselves)

| ID | Priority | Opportunity | Evidence |
|---|---|---|---|
| O-01 | High | Authorize/apply half/quarter scaling at the tier that actually runs (capability-scoped Tier A overlay or fixing tier to B); extend P4.1 allow-list to `blur` (`dream_blur`) after visual sign-off | 4.3 table; `PostRenderer.kt:97-104`; P4.1 plan §3 |
| O-02 | High | Add a real, reversible GPU-shed lever to the quality plan (post-scale cap for allow-listed effects and/or scene `renderScale`) driven by `GPU_BOUND`, with hysteresis and backoff; keep it off on capable devices | no render-scale knob; Step 5 flag has no consumer; `applyRenderCostOverlays` only AA/OIT |
| O-03 | Medium | Skip provably empty pass stages (clear/occluders/opaque/transparent/overlay/depth) for 2D-only filters; profile hybrid path with RenderDoc/AGI | all 8 pass spans run for every modern filter; hybrid 26.3 FPS |
| O-04 | Medium | Epoch-tagged / per-filter telemetry segmentation; time-bounded p95 windows; log measured tracker rate, camera FPS range, inference/defer counters | rolling 120-frame mixing; no rate logs |
| O-05 | Low | Texture-cache residency/eviction review (1.31→15.12 MB across 12 filters) | telemetry `engineOwnedGpuBytes` |
| O-06 | Medium | Investigate why analysis stream is ≈14.5 Hz (camera AE/stream vs provider single-in-flight); if camera can deliver 30 Hz, raise effective tracking cadence within the existing 15–30 Hz contract | 4.2 table |
| O-07 | Low | Shader-level optimisation of full-screen colour/warp/vignette chain and blur kernel (separable/downscaled sampling) with visual equivalence gate | full-res pass counts |

### Measurement limitations

| ID | Limitation |
|---|---|
| L-01 | `device_class=null`, `scoreable=false`; preconditions violated (brightness 35 vs 128, refresh unpinned, airplane off, USB charging) |
| L-02 | Both captures are the same process (PID 29406) and APK; first capture is not a cold/clean baseline; its filter is inferred; startup/renderer/device-profile logs are absent; 2-minute gap unobserved |
| L-03 | Trace windows (29.9 s) do not cover the full telemetry span (38–40 s): the last 2 switches, `light_lens`, the final QueueBuffer warning (15:24:08.157) and the 87.32 ms snapshot (15:24:08.642) are untraced |
| L-04 | Telemetry percentiles are over rolling 120 frames; at 10 FPS the window is ~12 s and mixes filters; snapshot p50 can stay low while p95 reflects the new filter |
| L-05 | No per-pass GPU timing; pass spans are CPU dispatch; trace "GPU completion" is a fence-count counter; per-pass GPU attribution is inferred from manifest/tier config + steady A/B, not measured |
| L-06 | RenderInspector warnings refer to the `MainActivity` HWUI window (RenderThread tid 29433), not the GL `SurfaceView` |
| L-07 | Tracker `measuredTrackerRateHz`, camera FPS range, `inferenceMs`, cadence-defer counters and per-frame `resultAgeMs` are not logged |
| L-08 | Thermal HAL not initialized (6,326 errors); thermal status always 0, headroom `n/a`, pgscan `n/a`; CPU/GPU clocks at max, so no thermal throttle is indicated, but it cannot be measured |
| L-09 | No instrumentation-off build was captured; instrumentation overhead is unquantified (`C9-INSTR-OVERHEAD`) |
| L-10 | The 87.32 ms snapshot is a bimodal tail (p50 7.48 ms, p95 87.32 ms) with no trace; it is consistent with the `ref_natural_beauty`-class full-res beauty cost on `light_lens` (same 5-node full-res chain) and may also include switch-time compile/upload work — not confirmed |

---

## 6. Constraints that every workstream must preserve

1. **Visual realism / look:** no change to rendered output at full quality; any scale reduction is
   limited to the P4.1 allow-list (`skinSoften`, `bilateral`, `softFocus`, and `blur` only after visual
   sign-off), uses existing `0.5`/`0.25` snapping, and keeps the full-resolution composite over the
   untouched base. Tier A full-res remains the default for capable devices.
2. **Tracking responsiveness:** 15 Hz floor / 30 Hz ceiling, single cadence gate, prediction/LAT
   compensator, BUG-04/06 damping fixes and BUG-09 camera-transform baseline are unchanged; no
   tracker-algorithm or model change in these workstreams.
3. **Preview/photo/video parity (D4/D5/D7):** preview, still-photo and offscreen render from the same
   immutable `QualityPlan` epoch (`QualityPlan.kt`, `StillPipeline.kt:387`, `OffscreenRenderer`
   `tierConfig`); tier changes keep the spring rebase; video engages `SINGLE_SCENE_GL`; any new scale
   knob is a field of the plan/overlay so all paths see one value per epoch.
4. **Category 8 R0–R7:** render baseline, resource binding, per-camera post, capture resolution, MSAA
   resolve, depth early-Z/fade/log-depth, TAA history invalidation, hardening and the 128 MB RT contract
   (`RenderGraphContract.MAX_RT_BYTES_1080P`; `RtMemoryBudget`) are unchanged; golden outputs for
   unscaled renders stay byte-identical.
5. **Category 9 contracts:** Phase 0 five decisions (landmark contract, head_center, fail-closed anchors,
   eyeLine, softLight); D4 single-plan, D5 spring rebase, D6 capability/runtime/content-floor planes,
   D7 warm-up; S3-4 per-Lens session state; Phase 3 thermal/memory ordering and latches; Phase 4 P4.1–
   P4.6 semantics; Phase 5 gate registry/scorecard (`C9-*`); Phase 6 authoring hygiene and replay.
6. **Category 10 and packages:** `xfilter/3` schema unchanged; no new required manifest keys; existing
   `passScaleOverrides` already cover allow-listed node ids; `minTier` content floor still wins over any
   runtime/capability tier; package budgets/hygiene validators stay green.
7. **BUG-01–06 / BUG-09 fixes** and the `tier=B` starting-tier contract for low-end devices are kept.

---

## 7. Prioritized correction workstreams

Each workstream is independently implementable, testable and revertible. Dependencies are stated; none
requires another's code to be written first except where noted.

### WS-0 (P0 prerequisite) — Scoreable evidence and acceptance harness

- **Gap:** L-01/L-02/L-03/L-04/L-07/L-09; the exact reported numbers cannot all be scored against
  gates.
- **Work:**
  - Capture with `--device-class entry`, pinned 60 Hz (`refresh_min_hz`), brightness 128, airplane on,
    and record GL renderer/device profile/reset lines at process start (capture-tool change only, no
    engine change).
  - Ensure trace window brackets all 12 switches (trace ≥ tour length + margin) or shorten the tour;
    keep telemetry epoch-tagged (see WS-3/O-04).
  - Log `measuredTrackerRateHz`, camera FPS range, `inferenceMs`/`conversionMs`, cadence-defer counters
    (WS-6), and keep `gpuFrameMs`/`frames`/`renderFrame` aligned.
- **Acceptance:** metadata `scoreable=true`; trace covers 100 % of switches and the worst snapshot;
  every reported symptom has a trace-backed and telemetry-backed value; a second capture on a capable
  device confirms Tier A stay-A behaviour. *No capture is taken in this audit.*

### WS-1 (P0) — Capability classification for entry-tier devices (fixes D-01)

- **Problem:** 3.65 GB / 8-core / Adreno 6xx device runs Tier A; Tier B/C overrides never execute.
- **Proposed change (implemented — see `low_end_performance_correction_delivery.md`):**
  - Align `detectLowEndDevice` with byte-accurate RAM accounting: compare `totalMem` to the 4 GB-class
    usable-RAM boundary (`LOW_END_TOTAL_RAM_MAX_BYTES = 4_000_000_000`, covering the 3.6–3.9 GB a 4 GB
    device reports) independently of core count, so an 8-core entry SoC is not masked by its core count;
    fix the KDoc (entry devices start at Tier B, not C).
  - **Separate the capability ceiling from initial quality-tier selection.** RAM/core entry
    classification and a positively matched entry-tier GPU family (`GpuClass.ENTRY`, exact tokens such
    as Adreno 610/612/613/616/619 and Mali-G31/G51/G52/G57) only select **starting** Tier B (with the
    entry starting analysis size / texture cap). They never lower `ceilingTier`, so Tier A remains
    attainable by promotion on sustained headroom. `reset()` re-derives the runtime tier from the
    starting tier as before, and promotion can climb from B to A.
  - Correct the overly broad GPU-family tables: replace family prefixes (`"adreno (tm) 6"`, `"mali-g"`)
    with exact model tokens. Capable families (`HIGH`: Adreno 640/642/650/660/662/670/675/680/685/690,
    Adreno 7xx/8xx, Mali-G76/G77/G78/G610/G615/G620/G710/G715/G720, Immortalis, PowerVR Rogue GE9/GT,
    Apple GPU, Xclipse) are reporting-only; anything unrecognised stays `UNKNOWN` (no-op).
  - Keep the one-way capability safeguard: only a positively matched weak pre-2018 GPU family
    (`GpuClass.LOW`: Mali-400/450/T7xx/T8xx, Adreno 304–506, PowerVR Rogue GE8) lowers `ceilingTier`
    to Tier B, once, never upward; an `ENTRY` or `HIGH` profile can never raise it. Nothing rewrites
    the runtime tier or a published plan mid-session (D6).
  - Align the runtime class with the Category 9 `device_class` taxonomy (entry/mid/flagship) so capture
    metadata and runtime policy share one definition.
- **Non-goals:** no change on flagship/mid devices; no raising of any ceiling; no change to `minTier`
  content floor; no change to tier override semantics; `xfilter/3` untouched; no rendering change.
- **Acceptance criteria (updated for the ceiling/starting-tier separation):**
  - Unit: the 3,648,552,960-byte / 8-core fixture classifies entry (`isEntryDevice == true`) and the
    inclusive 4,000,000,000-byte boundary is entry while 4,000,000,001 bytes / 8 cores is not; a 12 GB
    flagship stays A; Adreno 613 / Mali-G57 classify `ENTRY`, Adreno 640 / Mali-G76 classify `HIGH`,
    broad-prefix matches such as Adreno 615 / Mali-G71 classify `UNKNOWN` (never HIGH), and weak
    families classify `LOW`; an entry device starts at Tier B with `ceilingTier == A` and
    `maxAttainableTier() == A`, and promotes to Tier A on sustained headroom; `applyDeviceProfile(ENTRY)`
    lowers only the starting tier (no retroactive runtime-tier rewrite) and leaves the ceiling at A;
    ceiling lowering by `LOW` is one-way and `ENTRY`/`HIGH` cannot raise it; content floor
    `minTier:"A"` still wins over the entry starting tier; the documented cap note appears only for a
    `LOW`-capped ceiling; capable-device capability is unchanged for HIGH/UNKNOWN profiles.
  - Device: POCO reset logs `tier=B cadence=30Hz`; `maxAttainableTier()==A` and sustained headroom
    promotes the device to Tier A; while at Tier B `ref_natural_beauty`, `botanical_blush`, `ref_beauty`
    and `cartoon_puff_lite` run with their authored Tier B scales (trace + tier line); flagship capture
    remains Tier A with no scale change; steady FPS on those filters improves vs this baseline.

### WS-2 (P0) — Governor session model and GPU-aware ladder (fixes D-02, D-03, D-07)

- **Status:** **implemented** — see `low_end_performance_correction_delivery.md` §0a.
- **Problem:** resets wipe the ladder every switch; GPU-bound overload triggers only CPU tracker
  cadence; inert steps gate the useful step; 40 ms budget permits ~25 FPS.
- **Implemented change:**
  - Separate "session reset on content change" from "load state": `resetForLensSwitch` keeps the
    Phase 0/Phase 3 device latches (thermal/memory) preserved exactly as before, clears all
    package-scoped state (frame budget, `packageMinTier`, published plan, attribution, transition
    reason) under a bumped session generation, satisfies the dwell at the switch, carries a **bounded**
    one-shot urgency credit (3 s expiry) when the previous Lens was overloaded, and starts the
    documented 3 s **warm-up** (single isolated >100 ms hitch ignored; sustained slowness not hidden).
  - Bottleneck-aware arbitration via fresh `LoadCause` attribution: `CPU_BOUND`/`TRACKER_WAIT`
    (and the opt-in tracker-cost path) select tracker steps first; `GPU_BOUND` selects only
    applicable GPU-relief steps (AA → OIT → tier → texture → occluders → preview). Stale,
    previous-epoch or absent attribution is `UNKNOWN` and falls back to the applicable render-cost
    ladder **without** touching tracker cadence: tracker steps require demonstrated tracker/CPU
    contention, never merely missing or stale attribution.
  - Applicability: `RenderCostApplicability` (set by the view from `$scene` anti-aliasing and
    `sceneCamera.oitLayers`) makes inert TAA/MSAA/OIT steps skipped; thermal SEVERE/FLOOR/SUSPEND
    paths are untouched (Phase 3 contract).
  - Frame budget: `OVERLOAD_CADENCE_MULTIPLIER = 1.9f` caps the measured-cadence budget at
    `cadence × 1.9` (31.67 ms at 60 Hz, inside the 33.33 ms 30 FPS boundary); no-cadence stays
    40 / 34 ms; package `maxFrameMsP95` and display-capped suppression are preserved. (The governor's
    own frame window stays a 60-frame window; the telemetry windows are time-bounded by WS-3.)
  - Thread-safe handoff: governor mutators are synchronized on the governor monitor and the
    cross-thread tier/cadence/size fields are `@Volatile` (D-07); attribution is generation-scoped.
- **Non-goals:** no change to the 15 Hz floor / 30 Hz ceiling values, promotion backoff schedule,
  warm-up resource-ready probe (D7), display-capped suppression, or Phase 3 severe/floor ordering; no
  change to thermal/memory latch clearing rules.
- **Acceptance criteria (updated):**
  - Headless (fake clock): a 12-switch tour with 1–5 s dwells yields ≥1 applicable GPU-relief step on
    each heavy filter within 2.5 s of entry — clean-session entry acts ~1.5 s after sustained overload
    (dwell satisfied at the switch, demote hysteresis preserved); carried-urgency entry acts within
    ~one frame window; healthy filters are never demoted and urgency expires after 3 s; no step
    targets an inert knob; `GPU_BOUND` never triggers Step 1a before a GPU knob; stale/previous-epoch
    attribution falls back to the legacy order; `botanical_blush`-class 32 ms frames are evaluated
    against the new 60 Hz budget; display-capped suppression, demote-delay hysteresis, promotion
    backoff, S3-4 no-leak and concurrent reset/record tests pass.
  - Device: replay of the 12-switch sequence shows governor transitions aligned to heavy filters
    (logged steps applicable to the active path), no stale demotion after returning to a light filter,
    no oscillation across 60 s, tier/log output explains each transition; frame-p95 improvement on
    `rainbow_daydream`, `ref_natural_beauty`, `botanical_blush`, `light_lens` without tracker cadence
    reduction during GPU-bound intervals.

### WS-3 (P1) — Telemetry signal integrity (fixes D-04; supports O-04, L-04)

- **Problem:** `bufferAcquireMs` reads ~0.01 ms because the buffer is acquired in `onFrameStart()`'s GPU
  query setup; `cpuFrameMs` includes the wait; baseline mislabelled `CPU_BOUND`; `PRESENT_LIMITED`
  unreachable; rolling windows mix filters.
- **Proposed change (design only):**
  - Reorder or split instrumentation so the first GL call that dequeues the back buffer is inside the
    timed acquisition interval (e.g. time from a pre-GL point covering query setup + clear, subtract
    only the genuine engine work, or open the GPU query after the timed first GL call and close before
    swap). Verify against the trace that `bufferAcquireMs` tracks `dequeueBuffer` p50/p95.
  - Report present/queue wait separately (swap/queueBuffer blocking, best-effort via existing signal)
    and include it as attribution evidence, without making telemetry depend on GL internals that do not
    exist on every driver.
  - Segment/report telemetry per package epoch (tag with package id/epoch or reset rolling windows on
    package change) and document p95 window semantics; keep `UNAVAILABLE` vs `0` semantics intact.
  - Keep attribution thresholds as policy constants; expose CPU/GPU/present evidence in the existing
    `evidence=` line.
- **Non-goals:** telemetry must not change rendering or governor policy inputs beyond correcting the
  measured values (governor continues to use frame interval for demotion); no new GL extension
  requirement; no change to Phase 0 availability reporting semantics.
- **Acceptance criteria:**
  - Headless: ordering unit test with a fake backend asserts the timed interval encloses the first
    dequeuing call; `cpuFrameMs` excludes it; attribution unit tests for present-limited vs CPU vs GPU
    vs unknown.
  - Device (re-capture per WS-0): capture-1 baseline `bufferAcquireMs` p50 within ±1 ms of trace
    `dequeueBuffer` p50 (~13 ms), p95 within ±2 ms; baseline verdict is `PRESENT_LIMITED`/`HEALTHY`-
    class evidence rather than `CPU_BOUND`; capture-2 heavy-filter snapshots labelled `GPU_BOUND` with
    swap/queue evidence; per-filter epoch reports match trace steady stats within one window.

### WS-4 (P1) — Post-processing GPU cost at the tier that runs (fixes O-01; depends on WS-1 for Tier B coverage)

- **Status:** **implemented** — see `low_end_performance_correction_delivery.md` §0b. Visual sign-off
  and device performance gates remain outstanding; blur scaling stays device-gated until then.
- **Problem:** Tier A full-resolution chains (`ref_natural_beauty` 10.1 FPS, `rainbow_daydream` 14.3
  FPS, `botanical_blush` 31.5 FPS, `ref_beauty` ~30 FPS, `light_lens` 87 ms tail) and full-res `blur`.
- **Implemented change:**
  - The governor's `applyRenderCostOverlays(effect, config)` carries a capability-scoped post-scale
    overlay: when the device capability is entry/low (RAM/core entry, `ENTRY` GPU starting tier, or a
    lowered ceiling) **and** attribution is fresh `GPU_BOUND`, allow-listed post passes are capped at
    0.5 (`bilateral`/`skinSoften`) and 0.25 (`softFocus`), never raising an authored lower scale.
    Overlay lives in the immutable `QualityPlan` config (D4), visible to preview/photo/offscreen alike;
    capable devices (A start/ceiling) and non-allow-listed effects are untouched.
  - `blur` is added as a device-gated scalable effect: its scale lives in an overlay-only
    `deviceGatedPassScales` map (never authored by packages) and is honored only through that map,
    with a governor kill switch (`deviceGatedBlurScalingEnabled`). It is capped at 0.5 only on
    entry/low capability + fresh `GPU_BOUND`; capable devices keep full-res blur even if a manifest
    authors a blur override. Wider blur enablement waits for visual parity sign-off.
  - `light_lens` and other packages receive the bilateral/softFocus caps automatically on entry
    devices; no manifest/schema change. Non-allow-listed effects stay full-res.
- **Non-goals:** no change to high-end Tier A output; no expansion beyond vetted allow-list; no change
  to `passScaleOverrides` parsing/testing; P4.6a mask-skip logic untouched; BUG-05 viewport/composite
  contracts preserved.
- **Acceptance criteria:**
  - Headless: plan resolution tests show expected scales per capability/tier/overlay; D4 epoch identity
    and D5 spring-rebase behaviour; preview/still/offscreen report identical effective scale for the
    same epoch; existing P4.1/BUG-02/BUG-05 tests still pass.
  - Visual: A/B screenshots at full-res vs 0.5/0.25 for `ref_natural_beauty`, `botanical_blush`,
    `ref_beauty`, `rainbow_daydream` (`dream_blur`), `light_lens`; no objectionable softening, halos,
    edge bleed or mask boundary artefacts; sign-off recorded.
  - Device A/B (entry): steady FPS ≥ 30 (frame p95 ≤ 33 ms after 2 s settle) and `gpuFrameMs` p95 ≤
    33 ms for `ref_natural_beauty`, `botanical_blush`, `ref_beauty`, `light_lens`; `rainbow_daydream`
    ≥ 25 FPS; visual parity in still photo and recorded video; capable device unchanged (Tier A
    full-res, same frame times within noise).

### WS-5 (P1) — Adaptive render-scale lever and hybrid/pass overhead (fixes O-02, O-03)

- **Problem:** no GPU-shed control in the plan for 2D/hybrid post; `$scene`/post targets and all 8 pass
  stages run full-res every frame; hybrid 26.3 FPS.
- **Proposed change (design only):**
  - Add a governor overlay knob for render resolution (e.g. `renderScale` ∈ {1.0, 0.75, 0.5} for the
    scene/post chain, or a post-scale cap) applied through the `QualityPlan`, only for allow-listed
    effects/targets, only under `GPU_BOUND` (WS-2/WS-3 signals), with hysteresis/backoff and a floor;
    keep 1.0 default and never go below the visual-review floor. Preserve the RT budget model and
    `resolutionScale` semantics for named RTs.
  - Skip provably empty pass stages (no visible nodes for occluders/opaque/transparent/overlay; skip
    depth clear/attachment when an effect has no 3D/depth content) with the same pass-enabled/tier
    machinery; keep `clear_depth` semantics whenever any depth consumer exists (Category 8 R4/R4b/R4c).
  - Profile `botanical_blush_hybrid` / `rainbow_daydream` (RenderDoc/AGI, P4.2/P4.6a hardware-gate
    style) to split downsampled bilateral/softFocus vs scene/overlay passes before choosing further
    cuts.
- **Non-goals:** no scaling of non-allow-listed 3D geometry/anchors; no change to MSAA/TAA/OIT
  ordering or depth/log-depth behaviour; no change to R0 golden output at 1.0; no change to still-photo
  capture resolution (R2) or video recorder contract.
- **Acceptance criteria:**
  - Headless: pass-skip planner never omits a stage with visible nodes or depth consumers; golden
    full-scale render equivalence; RT model ≤ contract at every scale; plan/overlay epoch tests.
  - Device: hybrid filter ≥ 45 FPS steady at 1080×2460 (or GPU p95 ≤ 25 ms); 2D heavy filters meet WS-4
    targets without tracker cadence demotion; on a capable device the lever never engages and frame
    times/output are unchanged; RenderDoc/AGI capture shows no pass omitted that contributes pixels;
    photo/video parity holds.

### WS-6 (P2) — Tracker cadence effectiveness and instrumentation (fixes D-05; supports O-06)

- **Problem:** actual analysis cadence ≈14.5 Hz in both captures; 30→24 Hz target has no observable
  effect; not clear whether camera stream (~14.5 fps) or provider gating limits it; tracker CPU delegate.
- **Proposed change (design only):**
  - Log `measuredTrackerRateHz` (already computed), camera analysis frame arrivals (ImageReader/capture
    timestamps), provider defer/in-flight counters and `inferenceMs`/`conversionMs` in the 2 s report,
    tagged per epoch.
  - Policy (with WS-2): cadence demotion applies only when the measured rate is above the next target
    and the cause is tracker cost/CPU contention; never as the first response to GPU-bound overload.
  - Investigate the analysis stream: if the camera can deliver 24–30 fps but provider single-in-flight
    inference caps at ~15 fps, consider queue depth/async overlap or analysis stream configuration
    (within the 15–30 Hz contract) so effective cadence can reach 24–30 Hz on capable scenes; if the
    camera AE/stream itself is 15 fps, record the FPS range and document the ceiling honestly.
- **Non-goals:** no model/algorithm change, no new delegate default without separate validation, no
  change to the 15 Hz floor/30 Hz ceiling, LAT/prediction compensator or BUG-04/06 fixes.
- **Acceptance criteria:**
  - Device: report shows target, measured rate, camera arrival rate and inference ms per epoch; the
    cause of the 14.5 Hz ceiling is attributed (camera vs provider) in the evidence; after WS-2 a
    GPU-bound interval does not lower target cadence unless tracker cost is the cause; if cadence can be
    raised, measured tracking rate improves with no increase in result age p95 above 120 ms, no LAT
    regression and no visual tracking regression (replay/review).

### WS-7 (P2) — Switch-time transition and UI responsiveness (fixes D-06 / D-02 warm-up half)

- **Status:** **implemented** — see `low_end_performance_correction_delivery.md` §0c. The UI/HWUI
  priority re-evaluation remains deferred until WS-5 GPU relief; no queue-wait workaround was added.
- **Problem:** worst QueueBuffer stalls (HWUI 189.8/177.5/136.2 ms; GL 100.7 ms) and RenderInspector
  warnings cluster in the first frames of `ref_natural_beauty` and heavy-filter switches; filter switch
  does not start warm-up despite the KDoc.
- **Implemented change:**
  - The `activeEffect` package-change path starts the documented 3 s warm-up on the governor and the
    latency probe via `CameraSession.triggerWarmup(reason = "filterSwitch:<id>")` at the same instant
    and activation generation as the LAT arm; single isolated >100 ms hitch handling is unchanged.
  - First-frame texture upload is bounded: `TextureCache.getOrLoad` uploads only the requested staged
    key instead of draining the whole staged queue. During the warm-up window
    `PackagePreloader.stepGlUploads(prioritizePackageId = <selected>)` drains only the selected Lens's
    pending GPU tasks; preloaded neighbour uploads wait until warm-up ends.
  - Warm-up readiness (D7) is generation-scoped: `PackagePreloader.isWarmupReady` requires the GPU
    stages to belong to the current warmed context generation.
  - UI/HWUI priority vs the GL render thread is left untouched (re-evaluate only after WS-5 GPU relief).
- **Non-goals:** no change to LAT<650 ms semantics, activation timer generation guard, S3-4 reset
  contract, or SurfaceView buffer queue configuration.
- **Acceptance criteria:**
  - Headless: filter switch invokes warm-up with 3 s window and the correct generation; no stale
    transition text/backoff carried across packages.
  - Device: 12-switch tour shows no RenderInspector warning with max > 50 ms after the first switch
    settles; HWUI `queueBuffer` max < 50 ms and GL `queueBuffer` p95 < 33 ms on heavy filters; first
    frames after each switch do not lower steady-state governor decisions (warm-up isolates single
    hitches, sustained overload still demotes per WS-2).

---

## 8. Global acceptance criteria (device gates for the correction programme)

Evaluated on the POCO 23076PC4BI (or equivalent `device_class=entry`) and one capable reference:

| Gate | Criterion |
|---|---|
| G-1 Tour throughput | Same 12-switch, 40 s tour: average rendered FPS ≥ 45 (baseline 35.2); no steady filter below 30 FPS after 2 s settle (baseline minimum 10.1) |
| G-2 Beauty GPU | `ref_natural_beauty`, `botanical_blush`, `ref_beauty`, `light_lens`: `gpuFrameMs` p95 ≤ 33 ms and no GPU p95 > 40 ms after settle; `rainbow_daydream` ≥ 25 FPS; `botanical_blush_hybrid` ≥ 45 FPS |
| G-3 Governor behaviour | On each heavy filter, first applicable GPU-relief transition within 2.5 s of entry; zero inert steps; zero tracker-cadence demotion during GPU-bound-only overload; no oscillation over 60 s; S3-4 no-leak test passes |
| G-4 Telemetry truth | `bufferAcquireMs` matches trace `dequeueBuffer` p50 ±1 ms / p95 ±2 ms; capture-1 baseline is not `CPU_BOUND`; heavy filters are `GPU_BOUND` with present-wait evidence; per-epoch reports match trace steady stats |
| G-5 Tracker | `measuredTrackerRateHz`, camera arrival rate and inference ms logged; target vs achieved explained; 15–30 Hz contract preserved; result age p95 ≤ 120 ms; LAT unchanged/within budget; no tracking regression |
| G-6 UI responsiveness | No RenderInspector `QueueBuffer time out` with max > 50 ms during the settled tour; HWUI `queueBuffer` max < 50 ms; GL `queueBuffer` p95 < 33 ms on heavy filters |
| G-7 Visual realism | Side-by-side visual review sign-off for every newly scaled effect/filter; no halos, seam/mask bleed or objectionable softening; full-quality (Tier A, scale 1.0) output unchanged on capable device |
| G-8 Parity | For the same epoch, preview, still photo and recorded video use the same `QualityPlan` (tier, texture cap, scales, AA/OIT); still-photo and video frames match the preview look; BUG-05 viewport/mask tests pass |
| G-9 Contracts | Category 8 R0–R7 device golden gates pass unchanged; 128 MB RT contract and `RtMemoryBudget` within limits at all scales; `xfilter/3` unchanged; Category 10 package validation/hygiene pass; Category 9 targeted governor/telemetry/phase tests updated and green (full suite is the workstream verification run, not part of this audit) |
| G-10 Scoreability | Capture metadata `device_class=entry` (and capable reference), preconditions satisfied, trace spans all switches and the worst snapshot; scorecard publishes PASS/FAIL/NOT RUN with no promotions of NOT RUN |

---

## 9. Open decisions (product/owner, not defects)

1. **Frame budget policy (decided in WS-2):** 26–31 ms p95 (32–38 FPS) is not overload; with a
   measured cadence the sustained-overload threshold is `cadence × 1.9` (31.67 ms at 60 Hz, inside
   the 33.33 ms 30 FPS boundary). With no measured cadence the legacy 40 / 34 ms contract is kept.
2. **Tier A scaling sign-off:** P4.1 intentionally left Tier A at 1.0 pending visual sign-off. The
   choice between (a) fixing device classification to Tier B, (b) capability-scoped Tier A scale
   overlay for allow-listed effects, and (c) authoring new Tier A overrides is a product/visual call.
3. **`light_lens` authoring:** it has 5 full-res post nodes and no `passScaleOverrides` in any tier;
   authoring should decide its scalable chain (bilateral/softFocus) and Tier B details.
4. **Tracker cadence role:** confirm that tracker cadence is never a GPU-overload remedy (tracker CPU
   delegate) and define which cost signals may reduce it under the 15–30 Hz contract.
5. **Hybrid depth of cut:** whether empty-stage pass skipping (O-03) is acceptable before a RenderDoc
   pass confirms GPU savings, or only after.

---

## 10. Not claimed

- No source, test, package or configuration change was made; no full test suite or build was run.
- No additional device capture was taken; all device numbers come from the two existing captures.
- The 87.32 ms snapshot and the last two filter switches are not trace-attributed (trace ended
  15:23:59.12); the attribution to `light_lens`/full-res beauty is probabilistic, based on its
  manifest chain and the traced `ref_natural_beauty` class.
- Per-pass GPU times were not measured; pass-level attribution is from the tier/allow-list plan and
  steady-state correlation, not GPU counters.
- No thermal or memory-pressure conclusion is drawn (thermal HAL unavailable; no pressure events).
- Thresholds proposed as acceptance gates (e.g. ≥30 FPS steady, ≤33 ms GPU p95, ≥45 FPS hybrid/average)
  are planning targets to be confirmed against the first clean entry-class baseline; they are not
  calibrated device gates until captured and recorded in the Category 9 scorecard.
