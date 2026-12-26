# Xelvic Low-End Performance Correction — WS-1 + WS-2 + WS-3 + WS-4 + WS-6 + WS-7 Delivery

- **Date:** 2026-12-26 (WS-1, WS-2, WS-4 and WS-7 added in same-day follow-up deliveries)
- **Plan:** `docs/low_end_performance_correction_plan.md`
- **Scope delivered:** **WS-1** (entry-device capability classification), **WS-2** (bottleneck-aware
  governor arbitration), **WS-3** (telemetry signal integrity: buffer-acquisition timing,
  CPU/GPU/present attribution, per-filter epoch isolation, time-bounded telemetry windows),
  **WS-4** (capability-scoped post-processing resolution scaling), the **instrumentation-only
  portion of WS-6** (expose camera analysis arrival rate, completed tracker rate,
  inference/conversion latency, result age, provider-defer counters) and **WS-7** (switch-time
  warm-up, resource upload ordering and activation responsiveness).
- **Explicitly not delivered:** WS-5 (adaptive render-scale lever / pass skipping), the WS-7
  UI/HWUI priority re-evaluation (deferred per plan until WS-4/WS-5 GPU relief; no queue-wait
  workaround added), and the WS-6 **policy** items (analysis-stream investigation, queue-depth/async
  overlap). No global render-resolution change, tracking-cadence change or device capture was made.

---

## 0c. WS-7 — switch-time warm-up, resource upload ordering and activation responsiveness

**Files:** `engine/render/XelvicGlSurfaceView.kt`, `engine/capture/CameraSession.kt` (unchanged API
used), `engine/pkg/PackagePreloader.kt`, `engine/render/TextureCache.kt`,
`ui/CameraScreen.kt`, `app/src/test/java/com/example/Category9LowEndWs7SwitchWarmupUnitTest.kt`
(new, 3 tests).

| Area | Change |
|---|---|
| Switch-path warm-up (governor + latency probe) | The `activeEffect` package-change branch now captures one `switchNowNs` and uses it for the WS-2 `resetForLensSwitch`, the WS-3 telemetry epoch, the LAT `markPackageReady` arm, and a new `cameraSession?.triggerWarmup(isGpuDelegateSwitch = false, reason = "filterSwitch:<id>", nowElapsedNs = switchNowNs)`. The switch path itself now starts the documented 3 s warm-up on both the governor and the latency probe at the exact activation generation/instant; a same-package recomposition still does nothing. Single isolated >100 ms hitch handling and WS-2 urgency/sustained-overload behaviour are unchanged. |
| Bounded first-frame texture upload | `TextureCache.getOrLoad` previously drained the **entire** staged upload queue (every preloaded neighbour's textures) whenever the requested key was staged — on the switch frame. It now uploads only the requested staged key (`uploadStagedKeyOnGlThread`); unrelated staged entries stay queued for the existing one-per-frame `stepFrameUploads` budget. Shared upload logic is factored into `uploadStagedOnGlThread`; output and cache accounting are unchanged. |
| Warm-up-aware preload ordering | `PackagePreloader.stepGlUploads` gains `prioritizePackageId` (default null = original FIFO). During the governor warm-up window the view passes the newly selected Lens's package id: only that package's pending GPU tasks are drained (its own textures go through the bounded per-key `getOrLoad`), the generic staged-upload drain is skipped, and preloaded neighbour packages wait — their uploads stay off the switch frames. After warm-up the normal FIFO resumes. |
| Generation-scoped warm-up readiness (D7) | `PackagePreloader.isWarmupReady(packageId, currentContextGeneration)` returns true only when `GPU_RESOURCES_BUILT` and `SHADERS_WARMED` were built for the current context generation (an unwarmed `-1` context is never ready). `CameraScreen`'s `warmupResourceReady` probe now uses it with `warmedContextGeneration`, so a GPU stage left over from a previous EGL context cannot end warm-up early. |
| Contracts preserved | LAT < 650 ms semantics and the activation generation guard untouched (the switch still arms at selection; an in-flight frame from the previous generation cannot close it); S3-4 reset/WS-1–WS-4 contracts untouched; tracking continuity (no camera/tracker restart, no cadence change); GL-thread ownership unchanged; no SurfaceView buffer-queue or thread-priority change. |

**Verification (focused, headless):**
- New `Category9LowEndWs7SwitchWarmupUnitTest` **3/3 pass**: switch starts a 3 s warm-up on governor + latency probe at the activation generation (recomposition does not re-arm; rapid switch re-arms with the new package; old-generation frame cannot close activation; no stale transition text); first-frame `getOrLoad` uploads only its own staged texture and leaves the neighbour queued; warm-up drains only the selected package's task, readiness is generation-scoped (ready only for the warmed generation), and normal FIFO completes the neighbour afterwards.
- Focused regression set (13 classes: WS-7 + Governor preload Step6 / warm-up & floor / reset device environment / Phase1 closure / lighting E1 + Phase4 mipmap/ASTC + FaceMesh texture Step8 + Lifecycle pause/resume + WS-1 + WS-2 + WS-4 + Phase0 instrumentation) → **151 tests, 0 failures**.
- `:app:assembleDebug` → **BUILD SUCCESSFUL**. No full-suite run (per scope).

**Device gates outstanding:** 12-switch tour shows no RenderInspector warning with max > 50 ms after the first switch settles; HWUI `queueBuffer` max < 50 ms and GL `queueBuffer` p95 < 33 ms on heavy filters; first frames after each switch do not lower steady-state governor decisions (warm-up isolates single hitches, sustained overload still demotes per WS-2); LAT/activation responsiveness measured on device. The UI/HWUI-priority re-evaluation is deliberately deferred until WS-5 GPU relief exists.

---

## 0b. WS-4 — capability-scoped post-processing resolution scaling

**Files:** `engine/governor/PerformanceGovernor.kt`, `engine/governor/TierPolicy.kt`,
`engine/render/PostRenderer.kt`, `engine/render/RenderGraph.kt`,
`app/src/test/java/com/example/Category9LowEndWs4CapabilityPostScaleUnitTest.kt` (new, 6 tests).

| Area | Change |
|---|---|
| Capability-scoped overlay | `PerformanceGovernor.applyRenderCostOverlays(effect, config)` now also folds a post-scale overlay into the resolved `EffectiveTierConfig` when (a) the capability class is entry/low — RAM/core entry, an `ENTRY` GPU starting tier, or a lowered ceiling — **and** (b) the last evaluation saw a fresh `GPU_BOUND` attribution (`gpuBoundOverlayActive`, updated every `evaluate`, cleared on stale/absent attribution and reset). Capable devices (Tier A start and ceiling) are never overlaid. It never raises an authored scale, never touches non-allow-listed effects (colorGrade/warp/vignette stay full-res), and never changes tier, texture cap, AA/OIT, scene/post target resolution or tracker cadence. |
| Allow-listed caps | `bilateral`/`skinSoften` capped at 0.5, `softFocus` capped at 0.25 (`TierPolicy.capabilityPostScaleCap`), preserving any lower authored value. Caps are written into `passScaleOverrides` keyed by node id, so the existing P4.1 plan/render path applies them unchanged (half/quarter temp + full-res masked composite, full-res texel step for source-space radius, BUG-05 viewport/composite safeguards untouched). |
| Device-gated blur | `blur` is added as a **device-gated** scalable effect (`PostRenderer.DEVICE_GATED_SCALABLE_POST_EFFECTS`), never via the global allow-list. Its scale is carried in a new overlay-only `EffectiveTierConfig.deviceGatedPassScales` map (never parsed from manifests), and `RenderGraph.resolvePostScales` reads only that map for blur. Result: an authored blur override is ignored on capable devices; blur is capped at 0.5 only on entry/low capability + fresh `GPU_BOUND`, and a `deviceGatedBlurScalingEnabled` kill switch (default true) disables even that. Visual parity sign-off remains outstanding before any wider blur enablement. |
| Parity & contracts | The overlay lives in the same `config` consumed by `publishQualityPlan`/`currentQualityPlan`/`qualityPlanFor`, so preview, still photo and offscreen see one immutable snapshot per epoch (D4); overlay changes mint a new epoch with the same tier (no spring rebase); losing `GPU_BOUND` reverts to authored scales on a new epoch. No manifest/schema change; `light_lens` and other packages gain the bilateral/softFocus caps automatically on entry devices without editing their tiers. |

**Verification (focused, headless):**
- New `Category9LowEndWs4CapabilityPostScaleUnitTest` **6/6 pass**: capable device stays byte-identical under GPU_BOUND; entry device caps bilateral 0.5 / softFocus 0.25 and renders half/quarter plans while colorGrade stays full-res and cadence stays 30 Hz; entry-GPU profile is capability-scoped and the blur kill switch restores full-res blur; authored scales are never raised, authored blur overrides never scale blur on capable devices; stale/absent attribution applies no overlay; epoch identity, preview/still/offscreen snapshot parity and revert are preserved.
- Focused regression set (14 classes: WS-4 + P4.1 post scale + BUG-05 scaled-post viewport + ChunkPrimitives2Cf1Beauty + Category8 R0 contract lock + Governor live-path AA / Phase1 closure / Preload Step6 / Warmup&Floor + Phase2 runtime arbitration + W4 tier policy + WS-1 + WS-2 + Phase4 invalidation) → **131 tests, 0 failures**.
- `:app:assembleDebug` → **BUILD SUCCESSFUL**. No full-suite run (per scope).

**Device gates outstanding:** side-by-side visual A/B sign-off at full-res vs 0.5/0.25 for `ref_natural_beauty`, `botanical_blush`, `ref_beauty`, `rainbow_daydream` (`dream_blur`) and `light_lens` (no objectionable softening, halos, edge bleed or mask-boundary artefacts); GL binding parity for the device-gated blur cap; device A/B performance targets (entry: steady ≥ 30 FPS / gpu p95 ≤ 33 ms for the beauty filters, `rainbow_daydream` ≥ 25 FPS; capable device unchanged). No device-performance claim is made.

---

## 0a. WS-2 — bottleneck-aware governor arbitration

**Files:** `engine/governor/PerformanceGovernor.kt`, `engine/render/XelvicGlSurfaceView.kt`,
`app/src/test/java/com/example/Category9LowEndWs2GovernorArbitrationUnitTest.kt` (new, 12 tests);
two existing test fixtures updated (see below).

| Area | Change |
|---|---|
| Bottleneck-aware ladder | `degradeOneStep` takes a fresh `LoadCause`. **CPU_BOUND / TRACKER_WAIT** (and the existing opt-in tracker-cost path): tracker steps first, then the normal render ladder. **GPU_BOUND**: skips tracker cadence/analysis-size and sheds only GPU-relief steps (applicable AA → OIT → tier → texture → occluders → preview). **UNKNOWN** (stale, wrong-epoch or unavailable attribution): same render-cost ladder, **never tracker cadence** — tracker steps are selected only on demonstrated tracker/CPU contention (fresh CPU_BOUND/TRACKER_WAIT attribution or the opt-in tracker-cost overload). The governor never guesses GPU-bound, and missing/stale attribution can no longer lower tracker cadence. Thermal FLOOR/SUSPEND/HEAVY ordering is untouched. |
| No-op skipping | New `RenderCostApplicability(hasTaa, hasMsaa, hasOit)`; the view derives it per Lens from `$scene` anti-aliasing (`AntiAliasingMode.TAA`, `MsaaPolicy.resolveSamples(..., taaActive = false)`) and `sceneCamera.oitLayers`, and sets it in the `activeEffect` setter. Inert AA/OIT steps are skipped (no wasted dwell, no fake demotion log). Defaults are all `true` for headless callers. Step 1b was already a no-op check at the floor; step 2/3/4/5 unchanged. |
| Fresh, epoch-scoped attribution | `reportFrameAttribution` gains `loadCause` and `sessionGeneration`; a report from a previous session generation is dropped, and the cause must be ≤ `ATTRIBUTION_FRESHNESS_MS` (3 s) to steer the ladder. Display-capped suppression additionally requires the matching generation. `sessionGeneration` increments on every reset. |
| Overload threshold | New `OVERLOAD_CADENCE_MULTIPLIER = 1.9f`: with a measured cadence the effective budget is capped at `cadence × 1.9` (31.67 ms at 60 Hz, inside the 33.33 ms 30 FPS boundary), while the panel-period floor (`cadence × 1.10`) and the declared `maxFrameMsP95` base cap are preserved. With no cadence the legacy 40 / 34 ms thresholds are byte-identical. Display-capped suppression and the 3 s dwell / 1.5 s demote hysteresis are unchanged. |
| Rapid filter switching | New `resetForLensSwitch(nowMs, packageId)` (used by the view's `activeEffect` package-change branch): full session reset that also clears package-scoped `packageMinTier`, frame budget, published plan, attribution and transition reason (S3-4); satisfies the dwell at the switch (the switch is the change); starts the documented 3 s filter-switch warm-up; and, when the previous Lens was overloaded (frame p95 over budget, thermal MODERATE+, or memory pressure), carries a **bounded** one-shot urgency credit that pre-seeds the 1.5 s demote delay for the first sustained overloaded window of the new Lens (`SWITCH_URGENCY_WINDOW_MS = 3000 ms`, expires unused). |
| Warm-up reconciliation | Warm-up still ignores a single isolated >100 ms compile hitch and suppresses tracker-age inputs/promotion; sustained render overload is still measured and demoted during warm-up. Because the switch satisfies the dwell, a heavy filter entered from a healthy one acts ~1.5 s after sustained overload starts (inside 2.5 s); one entered while the device is already overloaded acts within ~one frame window. |
| Recovery | `isAtMaxQuality` now also requires AA/OIT not to be shed, so an AA-only demotion is no longer mistaken for max quality and is restored by the normal promotion path after warm-up/backoff. |
| Thread-safe handoff (D-07) | `reset`, `resetForLensSwitch`, `evaluate`, `recordFrameDuration`, `updateTrackerTelemetry`, `startWarmup`, `reportFrameAttribution`, `applyDeviceProfile`, `publishQualityPlan` are synchronized on the governor monitor (same lock order `this → qualityPlanLock`); `currentTier`, `targetTrackerCadenceHz`, `targetAnalysisSizePx`, `maxTextureSize` are `@Volatile` for analysis-thread readers. |

**Budget documented (acceptance):** clean-session heavy entry = 1.5 s demote hysteresis after the overload window forms (dwell satisfied at the switch; ~1.6–2.0 s total at 50–60 ms frames, < 2.5 s); carried-urgency entry = one frame window (~0.1–0.5 s). A healthy new Lens never demotes; expired urgency does not pre-seed the delay.

**Verification (focused, headless):**
- New `Category9LowEndWs2GovernorArbitrationUnitTest` **14/14 pass**: 12-switch tour with 1–5 s dwells (heavy filters step within 2.5 s, light filters untouched), switch reset leaks nothing and drops old-generation attribution, urgency expiry, inert AA/OIT skipping, only-requested AA shed, GPU vs CPU/TRACKER_WAIT arbitration, stale-attribution fallback (render ladder, cadence untouched), unknown-attribution fallback (no cadence reduction without measured contention, including high age/cost with the opt-in throttle off), measured tracker-cost contention under unknown attribution (cadence reaches 15 Hz), 60 Hz threshold + 32 ms overload + display-capped suppression, demote-delay hysteresis, warm-up hitch vs sustained slowness, promotion recovery, concurrent reset/record.
- Regression set (16 classes): `Category9LowEndWs2GovernorArbitrationUnitTest`, `GovernorAndLightingE1UnitTest`, `GovernorLivePathAaUnitTest`, `GovernorPhase1ClosureUnitTest`, `GovernorPreloadStep6UnitTest`, `GovernorResetDeviceEnvironmentUnitTest`, `GovernorWarmupAndFloorUnitTest`, `Category9Phase2RuntimeArbitrationUnitTest`, `Category9Phase2DeviceCapabilityUnitTest`, `Category9Phase3ThermalPolicyUnitTest`, `Category10W4PerformanceTierPolicyUnitTest`, `Category9LowEndWs1DeviceClassificationUnitTest`, `Category9LowEndWs3InstrumentationUnitTest`, `ChunkPrimitives1Fm1Ec1UnitTest`, `LatencyProbeUnitTest`, `DebugAdditionsUnitTest` → **166 tests, 0 failures**. Extra cadence/plan classes (`Category10W4VerificationGatesUnitTest`, `Category9Phase4PostScaleUnitTest`) → 9/9.
- `:app:assembleDebug` → **BUILD SUCCESSFUL**. No full-suite rerun (per scope).
- **Existing fixtures updated** because WS-2 intentionally changes their assumption: `GovernorPhase1ClosureUnitTest.packageChangeResetsGovernorButRecompositionDoesNot` now uses the applicable package-tier demotion (its manifest requests no AA/OIT, so those inert steps are now skipped); `Category9LowEndWs1DeviceClassificationUnitTest.contentFloorStillWinsOverEntryStartingTier` now re-applies the floor after `reset()` because reset clears package-scoped `packageMinTier` (S3-4). After the UNKNOWN-fallback fix, fixtures that deliberately walk the tracker-first ladder now report fresh `LoadCause.CPU_BOUND` at the trigger (`GovernorPreloadStep6UnitTest`, `GovernorWarmupAndFloorUnitTest`, `GovernorAndLightingE1UnitTest`, `GovernorPhase1ClosureUnitTest`, `Category9Phase3ThermalPolicyUnitTest`, `LatencyProbeUnitTest`) — they encode measured CPU/tracker contention, which the new contract requires for a cadence step.

**Device gates outstanding:** replay of the 12-switch tour on the POCO — governor transitions align to heavy filters, logged steps are applicable to the active path (no inert AA/OIT on 2D filters), no tracker-cadence demotion during GPU-bound-only intervals, no stale demotion after returning to a light filter, no oscillation across 60 s, frame-p95 improvement on `rainbow_daydream`, `ref_natural_beauty`, `botanical_blush`, `light_lens`; display-capped suppression still holds at panel cadence; G-3.

---

## 0. WS-1 — entry-device capability classification

**Files:** `engine/governor/ThermalMonitor.kt`, `engine/governor/DeviceProfile.kt`,
`engine/governor/PerformanceGovernor.kt`,
`app/src/test/java/com/example/Category9LowEndWs1DeviceClassificationUnitTest.kt` (new, 7 tests);
plan WS-1 acceptance criteria updated in `low_end_performance_correction_plan.md`.

| Area | Change |
|---|---|
| RAM boundary | `ThermalMonitor.LOW_END_TOTAL_RAM_MAX_BYTES = 4_000_000_000L` (4 GB-class usable RAM; a 4 GB device reports ~3.6–3.9 GB). Replaces the 3.6e9 threshold that missed the POCO's 3,648,552,960 bytes. Pure `ThermalMonitor.isEntryDevice(totalRamBytes, cores, isLowRamDevice)` keeps RAM independent of core count (an 8-core entry SoC is not masked). KDoc corrected: entry devices start at Tier B, not C. |
| Ceiling vs starting tier | RAM/core entry classification and the new `GpuClass.ENTRY` profile only select **initial** Tier B (starting tier + entry starting analysis size/texture cap). `ceilingTier` stays Tier A, so Tier A remains attainable by promotion. `applyDeviceProfile(ENTRY)` is one-way and never rewrites `currentTier` or a published plan (D6); `reset()` re-derives the runtime tier from the starting tier and promotion can climb B→A. |
| GPU family tables | Broad prefixes `"adreno (tm) 6"` and `"mali-g"` removed. `ENTRY` = exact tokens Adreno 610/612/613/616/619 and Mali-G31/G51/G52/G57. `HIGH` = exact capable tokens (Adreno 640/642/650/660/662/670/675/680/685/690, Adreno 7xx/8xx, Mali-G76/G77/G78/G610/G615/G620/G710/G715/G720, Immortalis, PowerVR Rogue GE9/GT, Apple GPU, Xclipse) — reporting only. `LOW` (old weak families) unchanged and still the only class that lowers `ceilingTier` one-way to B. Everything else is `UNKNOWN` (no-op). |
| Contracts preserved | Content floors still win over the entry starting tier (`minTier:"A"` composes to A); the cap note appears only for a `LOW`-capped ceiling; capable-device capability is byte-identical for HIGH/UNKNOWN profiles; QualityPlan, tier overrides, `xfilter/3` and rendering untouched. |

**Verification:** focused run `Category9LowEndWs1DeviceClassificationUnitTest` +
`Category9Phase2DeviceCapabilityUnitTest` + `Category10W4PerformanceTierPolicyUnitTest` +
`Category9Phase2RuntimeArbitrationUnitTest` → **55/55 pass**; `:app:assembleDebug` → **BUILD SUCCESSFUL**.
No full-suite rerun (per scope).

**Device gates outstanding:** POCO reset logs `tier=B cadence=30Hz`; `maxAttainableTier()==A` and
sustained headroom promotes to Tier A; Tier B filters (`ref_natural_beauty`, `botanical_blush`,
`ref_beauty`, `cartoon_puff_lite`) use their authored Tier B scales while at B (trace + tier line);
flagship capture remains Tier A unchanged; steady FPS improvement vs baseline.

---

## 1. What changed (WS-3 + WS-6)

### WS-3 — telemetry signal integrity

| Area | Change | Files |
|---|---|---|
| Time-bounded windows | New `TimedRollingStats(capacity, windowNs)` — nearest-rank percentiles over at most `capacity` samples from the last `windowNs`, evicted on `add`. Used for `cpuFrameMs`, `bufferAcquireMs`, `presentWaitMs`, `snapshotReadbackMs`, `resultAgeMs`, `conversionMs`, `inferenceMs`, GPU frame time, and frame-pacing intervals. Default window 1.5 s (`Phase0Telemetry.DEFAULT_STATS_WINDOW_MS`), so a 2 s report no longer describes the previous ~12 s at 10 FPS. `RollingStats` is unchanged (existing tests still pin it). | `engine/debug/InstrumentationSupport.kt`, `Phase0Telemetry.kt`, `GpuFrameTimer.kt`, `FramePacingMonitor.kt` |
| Buffer-acquisition timing (D-04) | `Phase0Telemetry.onFrameStart()` now opens the trace section only and makes **no GL call**. The GPU timer is opened by a new `Phase0Telemetry.beginGpuFrame(nowNs)` which `XelvicGlSurfaceView.onDrawFrame` calls **inside** the timed interval, immediately before `glClear(GL_DEPTH_BUFFER_BIT)`. The timed interval (`bufferAcquireMs`) therefore encloses the frame's first GL calls (query drain/`glGenQueries`/`glBeginQuery` + depth clear), which is what triggers `dequeueBuffer`. `cpuFrameMs = frameWallMs − bufferAcquireMs − snapshotReadbackMs` now excludes the dequeue wait. | `Phase0Telemetry.kt`, `XelvicGlSurfaceView.kt` |
| Present/queue wait | `presentWaitMs` = wall-clock gap between the previous `onDrawFrame` return and this frame's start (time the GL thread spends outside the frame, typically blocked in `eglSwapBuffers`/`queueBuffer`). Gaps > 1000 ms (pause/resume) are dropped, never recorded. Best-effort, no GL-extension dependency; reported as its own line and fed to attribution. | `XelvicGlSurfaceView.kt`, `Phase0Telemetry.kt`, `BottleneckAttributor.kt` |
| CPU/GPU/present attribution | `AttributionInputs` gains `presentWaitMs` + `presentWaitAvailability` (NaN/`UNAVAILABLE` is not evidence). `PRESENT_LIMITED` fires when **either** the measured dequeue wait **or** the measured present wait is ≥ `PRESENT_LIMIT_SHARE` (0.5) of the frame interval. `evidence=` now carries CPU/GPU/present numbers on `CPU_BOUND`, `GPU_BOUND`, `PRESENT_LIMITED` and `UNKNOWN`. Thresholds are unchanged policy constants. | `BottleneckAttributor.kt`, `Phase0Telemetry.kt` |
| Per-filter epoch isolation (O-04) | `Phase0Telemetry.beginEpoch(packageId, nowNs)` clears every rolling window/attribution/pacing state (telemetry only) and increments `epochId`; the report header is tagged `epoch=<n> lens=<packageId> windowMs=<ms>`. Called from the `activeEffect` package-change branch (same guard as the governor reset). All telemetry mutators are `@Synchronized`, since the main thread starts an epoch while the GL thread records frames. | `Phase0Telemetry.kt`, `XelvicGlSurfaceView.kt` |
| `UNAVAILABLE` vs `0` | New metrics follow the existing rule: `n/a` / `UNAVAILABLE` until a real sample/provider exists. `trackerAgeMs` attribution input is now the result-age p95 over the window (NaN when no tracking frame was recorded), so `TRACKER_WAIT` can fire on real evidence and never on a missing sample. | `Phase0Telemetry.kt`, `BottleneckAttributor.kt` |

### WS-6 — instrumentation only

| Metric | Source | Report field |
|---|---|---|
| Camera analysis arrival rate | `CameraSession.measuredCameraArrivalRateHz` — accepted analysis frames in `submitAnalysisFrame` (pre-throttle, pre-provider gate), 500 ms window, reset on tracking reset | `tracker ... cameraArrivalHz=` |
| Completed tracker rate | existing `CameraSession.measuredTrackerRateHz` | `tracker ... measuredHz=` |
| Target cadence | `governor.targetTrackerCadenceHz` | `tracker ... targetHz=` |
| Provider cadence deferrals | `MediaPipeFaceGeometryProvider.providerCadenceDeferredCount` (via new `FaceGeometryProvider` default member, surfaced by `CameraSession`) | `providerCadenceDeferred=` |
| Skipped-before-conversion | existing `FaceGeometryProvider.framesSkippedBeforeConversionCount` | `skippedBeforeConversion=` |
| Session pre-filter throttles | existing `CameraSession.sessionCadenceThrottledCount` | `sessionCadenceThrottled=` |
| Provider frames dropped | `MediaPipeFaceGeometryProvider.framesDroppedCount` (new interface default) | `framesDropped=` |
| Inference in flight | `MediaPipeFaceGeometryProvider.inferenceInFlight` (single-in-flight gate; new interface default) | `inferenceInFlight=` |
| Conversion / inference latency | per-frame values from the rendered `FaceState` (only when positive) | `trackerLatencyMs conversion p50/p95= inference p50/p95=` |
| Result age | `resultAgeMs` at render, only while `lifecycle == TRACKING` | `trackerLatencyMs resultAge p50/p95=` |

All of the above are read-only observations; none feeds the governor, tracking algorithms or the
renderer. `Phase0Telemetry` receives them through an injected `trackerTelemetryProvider` (null →
`n/a` / `UNAVAILABLE`, never 0).

### Contracts preserved

- **Rendering output:** only instrumentation ordering changed (`gpu.beginFrame` moved a few statements
  later, still before `glClear`). No shader, pass, scale, target or plan change.
- **Governor policy:** no threshold, ladder, dwell, budget or cadence value changed. The governor still
  consumes only `DISPLAY_CAPPED` from attribution; `PRESENT_LIMITED`/`TRACKER_WAIT` remain telemetry.
  `drawCpuDurationMs` and `recordFrameDuration` inputs are untouched.
- **Tracking algorithms:** no model, delegate, cadence gate or damping change; `CameraSession` only adds
  counters/getters.
- **QualityPlan / Category 8–10:** `QualityPlan.kt`, `RenderGraph`, `PostRenderer`, `StillPipeline`,
  `xfilter/3` schema and package validators are untouched.

### Files modified

- `app/src/main/java/com/example/engine/debug/InstrumentationSupport.kt`
- `app/src/main/java/com/example/engine/debug/Phase0Telemetry.kt`
- `app/src/main/java/com/example/engine/debug/GpuFrameTimer.kt`
- `app/src/main/java/com/example/engine/debug/FramePacingMonitor.kt`
- `app/src/main/java/com/example/engine/debug/BottleneckAttributor.kt`
- `app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt`
- `app/src/main/java/com/example/engine/capture/CameraSession.kt`
- `app/src/main/java/com/example/engine/perception/FaceGeometryProvider.kt`
- `app/src/main/java/com/example/engine/perception/MediaPipeFaceGeometryProvider.kt`
- `app/src/test/java/com/example/Category9LowEndWs3InstrumentationUnitTest.kt` (new, 12 tests)

---

## 2. Verification run (2026-12-26, headless JVM, Gradle 9.3.1 + Android Studio JBR, `--offline`)

| Run | Result |
|---|---|
| `:app:testDebugUnitTest --tests Category9LowEndWs3InstrumentationUnitTest --tests Category9Phase0InstrumentationUnitTest --tests Category9Phase2RuntimeArbitrationUnitTest --tests GovernorWarmupAndFloorUnitTest` | 89 tests completed, 1 failed on first run (`timedRollingStatsIsEmptyAfterTheWindowPasses` — test assumed a NaN sample triggers eviction; fixed to assert NaN is not recorded and a later valid sample evicts). Re-run of the new class: **BUILD SUCCESSFUL, 12/12** |
| `:app:testDebugUnitTest` (full JVM suite) | **907 tests completed, 4 failed** — all 4 in `Category9Bug09CameraTransformUnitTest` (`asymmetricCropAndNonSquareViewportMapCenterAndStayInsideCrop`, `inputTransformHandlesAllRotationsAndFrontRearMirroring`, `landscapeBufferPortraitViewportWithCameraTransformAndRotatedSurfaceTexture`, `asymmetricCropRectComposesOnceWithLandscapeRotatedBufferAndCameraTransform`). They also fail when that class is run **in isolation**, exercise `CameraInputSurface.computeSingleOwnerInputMatrix` (not modified here), and no WS-3/WS-6 code path is involved: **pre-existing, unrelated**. |
| `:app:assembleDebug` | **BUILD SUCCESSFUL**; `app/build/outputs/apk/debug/app-debug.apk` produced (148,017,696 bytes) |

New tests cover: time-bounded eviction and expiry (window + capacity), telemetry time-bounded p95,
no GL call in `onFrameStart` / GPU query opened by `beginGpuFrame` inside the acquisition interval,
present-wait reporting and `PRESENT_LIMITED` classification, CPU/GPU/present evidence text, missing
present wait not treated as zero, epoch reset + report tagging, tracker telemetry present and
unavailable (n/a) states, tracker latency/result-age availability and percentiles, and
`CameraSession` camera-arrival rate + provider counter pass-through.

---

## 3. Outstanding device gates

No device capture was taken. The following remain **NOT RUN / device-pending**:

| Gate (plan §8) | Criterion to verify on device |
|---|---|
| **G-4 Telemetry truth** | Capture-1 baseline `bufferAcquireMs` p50 within ±1 ms / p95 within ±2 ms of trace `dequeueBuffer`; baseline verdict no longer `CPU_BOUND` (expected `PRESENT_LIMITED` or healthy/cadence); capture-2 heavy-filter snapshots `GPU_BOUND` with swap/queue (`presentWaitMs`) evidence in `evidence=`; per-epoch reports match trace steady stats within one 1.5 s window; `presentWaitMs` plausibility vs trace `eglSwapBuffers`/`queueBuffer` on `ref_natural_beauty` (~85 ms expected) and ~1–2 ms on `cartoon_puff_lite` |
| **G-5 Tracker instrumentation** | Report shows `targetHz`, `measuredHz`, `cameraArrivalHz`, `providerCadenceDeferred`, `inferenceInFlight`, conversion/inference/result-age p50/p95 per epoch; the 14.5 Hz ceiling is attributed to camera stream vs provider single-in-flight gate; result-age p95 ≤ 120 ms; LAT unchanged |
| **Epoch isolation** | Logcat after each filter switch shows `epoch=N lens=<packageId>` and the first report of the new epoch carries only new-filter frames (no 12 s mixed-window p95) |
| **G-1/G-2/G-3/G-6/G-7/G-8/G-9/G-10** | Unchanged from the plan; owned by WS-1/2/4/5/7 and the full device verification programme — not touched by this delivery |

Notes for the device pass:
- `presentWaitMs` is a **proxy**: it measures the inter-frame gap outside `onDrawFrame`, which on
  `GLSurfaceView` is normally `eglSwapBuffers`/`queueBuffer` blocking, but can include scheduling delay.
  Compare it against trace swap/queue spans before treating it as a gate.
- `missedVsyncRatio` in `FramePacingMonitor` is still a 120-frame window; only interval percentiles are
  time-bounded.
- `measuredTrackerRateHz` still initialises to `30.0f` (pre-existing) until the first 500 ms window
  completes; `measuredCameraArrivalRateHz` initialises to `0f`. A fresh-epoch report before the first
  window may therefore show the initial values — read them after one report interval.
- `TRACKER_WAIT` (result-age p95 > 120 ms) and `PRESENT_LIMITED` via `presentWaitMs` are new possible
  telemetry verdicts; the governor still only reads `DISPLAY_CAPPED`, so governor behaviour is unchanged.

---

## 4. Deferred (explicitly out of scope)

- WS-6 policy: cadence demotion gated on measured rate / tracker cost; analysis-stream / queue-depth /
  async overlap investigation; any change to the 15–30 Hz contract or delegate default.
- WS-5 adaptive render scale / pass skipping, and the WS-7 UI/HWUI-priority re-evaluation (deferred until WS-5 GPU relief).
- Full suite is **903/907** green; the 4 `Category9Bug09CameraTransformUnitTest` failures are
  pre-existing and unrelated to this scope and should be triaged separately.
