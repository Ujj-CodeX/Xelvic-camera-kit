# XACA X5.1 — End-to-End XACA Activation and Immutable Execution-Plan Runtime Integration

- **Date:** 2026-12-28
- **Branch:** `XACA` (no new branch, `main` untouched)
- **Scope:** X5.1 only — wire plan-aware activation into `FilterRepository`, `CameraScreen` and rendering/capture entry points for `xfilter/4`, with the XACA feature flag **OFF by default**; atomic snapshot publication after GPU readiness; plan/EGL-generation-scoped cache identity; plan snapshot pinning for preview/still/video/additional faces; existing-telemetry plan identity; temporary test-only fixture and tier-override audit.
- **Not in X5.1:** removing/globally retiring governor tiers, tuning tracking algorithms, enabling uncertified visual controls, changing bundled production manifests, X5.2+, or modifying `main`.

## 1. Files delivered

### New production files

- `app/src/main/java/com/example/engine/capability/XacaRuntime.kt`
  - `XacaFeatureFlags.executionPlanActivationEnabled` — **default `false`**.
  - `RuntimeExecutionSnapshot(filterId, packageId, effect, executionPlan, activationGeneration, epoch)` — immutable package + effect + plan identity published together (legacy snapshots have `executionPlan = null`, generation `0`).
  - `PlanCacheIdentity(packageId, packageVersion, planId, variantId, textureMaxSize, contextGeneration)` — plan/resource/EGL-generation cache key.

### Modified production files

- `app/src/main/java/com/example/engine/pkg/ExecutionPlanActivation.kt`
  - Ticket/active record carry plan cache identity and selected asset paths (optional defaults keep X4.3 callers compatible).
- `app/src/main/java/com/example/engine/pkg/PackagePreloader.kt`
  - `SwitchResult.Preparing(activationGeneration, packageId)`.
  - Plan cache keyed by `PlanCacheIdentity`; `getPreloadedForPlan`, `getPlanCacheSize`, per-package eviction after successful replacement, old asset-path GL invalidation only after the replacement commits.
  - Superseded pending preparations and failed preparations invalidate their staged/uploaded asset paths (excluding paths still owned by the active plan); EGL generation checked before/after staging; `cancelPendingPlanActivation(reason, textureCache)` for cancellation/descheduling; stale upload tasks discarded on supersede/fail/cancel/pause.
  - Existing legacy `preloadSync`/`switchFilter` paths remain unchanged.
- `app/src/main/java/com/example/engine/render/TextureCache.kt`
  - `invalidateAssets(paths)` evicts cached/staged entries for replaced-plan paths; GL texture deletions are queued through `GlResourceOwner`.
- `app/src/main/java/com/example/repository/FilterRepository.kt`
  - Atomic `activeSnapshot: StateFlow<RuntimeExecutionSnapshot>` published under a lock together with legacy `activeEffect`/`selectedFilterId` (epoch increments per publication).
  - `selectFilter`: legacy path preserved when the flag is OFF or the package has no `visualContract`; for `xfilter/4` + flag ON resolves an `ExecutionPlan` from the wired capability snapshot, prepares selective GPU uploads and returns `SwitchResult.Preparing` **without** changing the active package/effect/plan.
  - `onPreloadFrameStepped(currentContextGeneration)`: GL-frame hook after `PackagePreloader.stepGlUploads`; commits a pending plan only when the preloader reports genuine readiness for the current EGL context generation, otherwise preserves the previous snapshot and records `lastSwitchError` (rollback).
  - `pendingPlanFilterId`, `cancelPendingPlanActivation`, cancellation on legacy selection/deselect, rapid-switch supersede; plan path defers `putPreloaded` until activation; `certificationEvidence` compile hook; `registerInstalledPackageForTest` internal test registration helper (no bundled manifest touched).
  - Provider hooks (`capabilitySnapshotProvider`, `textureCacheProvider`, `planTextureMaxSizeProvider`, `planResolverOptions`) default to production/no-cache; `CameraScreen` wires real providers once the GL view exists.
- `app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt`
  - `activeRuntimeSnapshot`/`activeExecutionPlan`/`applyRuntimeSnapshot`; surface propagation (`activeRuntimeSnapshot` to transparent-overlay and single-scene surfaces); legacy direct `activeEffect` assignment clears stale plan identity.
  - `onAfterPreloadStep` callback invoked after `stepGlUploads` with the current EGL context generation; frame reads one snapshot; `Phase0Telemetry` plan identity updated on package/plan change; video recording pins the active snapshot at start.
- `app/src/main/java/com/example/engine/render/CompositionSurface.kt`
  - `activeRuntimeSnapshot` on the `CompositionSurface` interface/base; `frameExecutionPlan` captured once at frame start; preview `renderFrame`/`renderFrameMulti` consume the same snapshot effect/plan for primary and additional face runtimes.
- `app/src/main/java/com/example/ui/CameraScreen.kt`
  - Collects `activeSnapshot`; applies it to `XelvicGlSurfaceView`; wires `textureCacheProvider`, plan texture cap, capability snapshot provider (view `deviceIntelligence` fallback) and `onAfterPreloadStep` callback; still capture reads the snapshot at shutter request and passes it to `CameraController`.
- `app/src/main/java/com/example/camera/CameraController.kt` + `app/src/main/java/com/example/engine/photo/StillPipeline.kt`
  - `capturePhoto(..., runtimeSnapshot)` pins the snapshot at capture request submission; `processStillPhoto(runtimeSnapshot)` records pinned `planId`, `contractHash`, `variantId`, `activationGeneration` in `PhotoResult` (all faces share the pinned snapshot).
- `app/src/main/java/com/example/engine/capture/VideoRecorderPipeline.kt`
  - `pinExecutionSnapshot(snapshot)` and `RecordingResult` plan identity fields populated from the snapshot pinned at recording start.
- `app/src/main/java/com/example/engine/debug/Phase0Telemetry.kt`
  - Existing telemetry epoch/report now carries `executionPlan planId=… contractHash=… variant=… activationGeneration=…` via `setExecutionPlanIdentity`; reset on `beginEpoch`. No separate telemetry stack.

### Tests and fixture

- `app/src/test/resources/xaca/xfilter4_runtime_temporary.json`
  - Temporary test-only xfilter/4 fixture (`xaca_runtime_tmp_pkg`); copied into a test package directory at runtime. Not added to bundled production assets.
- `app/src/test/java/com/example/X5XacaRuntimeIntegrationUnitTest.kt` (6 Robolectric tests):
  - flag defaults OFF and legacy behaviour preserved (including flag-OFF xfilter/4 falls back to legacy);
  - end-to-end plan activation publishes atomically only after GPU uploads drain; selected plan assets (`tex_main`, material `tex_normal`) consumed, unused/alt assets not uploaded; cache identity includes version/plan/variant/texture setting/EGL generation; legacy switch back works;
  - rapid switching supersedes stale generations, legacy selection cancels pending plan tasks, upload failure rolls back preserving previous snapshot/effect;
  - `XelvicGlSurfaceView.applyRuntimeSnapshot` propagates snapshot/plan and `Phase0Telemetry.report()` carries plan identity; direct legacy effect clears stale plan identity;
  - `StillPipeline` pins supplied plan snapshot at capture request and returns pinned identity;
  - `PlanCacheIdentity`/`TextureCache.invalidateAssets` prevent cross-plan asset reuse.

## 2. Verification

| Check | Command / scope | Result |
|---|---|---|
| Focused X2–X5.1 + capture/telemetry regression tests | `:app:testDebugUnitTest --offline --tests com.example.X5XacaRuntimeIntegrationUnitTest --tests com.example.X4PlanActivationSwitchingUnitTest --tests com.example.X4SelectivePreloadAndInstallerSafeguardsUnitTest --tests com.example.X4ExecutionPlanResolverUnitTest --tests com.example.X3XFilter4ContractUnitTest --tests com.example.X2DeviceCapabilityFoundationUnitTest --tests com.example.GovernorPreloadStep6UnitTest --tests com.example.Category9LowEndWs7SwitchWarmupUnitTest --tests com.example.LifecyclePauseResumeUnitTest --tests com.example.PackagePipelineStep3UnitTest --tests com.example.Category10W1StillMultiFaceUnitTest --tests com.example.Category9Bug06StillCaptureParityUnitTest --tests com.example.Category9LowEndWs3InstrumentationUnitTest --tests com.example.Category9Phase0InstrumentationUnitTest` | **153/153 passed, 0 failures** (X5.1 6, X4.3 7, X4.2 8, X4.1 12, X3 9, X2 8, GovernorPreloadStep6 19, WS-7 3, Lifecycle 7, PackagePipelineStep3 10, W1 still multi-face 5, BUG-06 still parity 6, WS-3 instrument 12, Phase0 instrument 41) |
| Package validation (bundled corpus) | `python tools/package_hygiene.py app/src/main/assets/filters` | **25/25 packages valid, 22 warnings, 0 failures** (unchanged; temporary fixture is test-only) |
| Debug build | `:app:assembleDebug --offline` | **BUILD SUCCESSFUL** (25s, 36 up-to-date); `app/build/outputs/apk/debug/app-debug.apk` produced (148,508,952 bytes) |

No full-suite run and no device test were performed. The four documented pre-existing `Category9Bug09CameraTransformUnitTest` failures remain open/unmasked.

## 3. Remaining direct `activeTier` / `tierOverrides` audit (X5.3 ownership)

**Visual-contract enforcement is NOT complete yet.** X5.1 publishes and pins the immutable plan and identity, but legacy tier/override decisions can still reach rendering and capture. The following direct reads/writes remain and are owned by **X5.3** (runtime controller split / remove global visual-tier decisions from ordinary runtime):

- **Governor / legacy resolver writers** — `PerformanceGovernor.kt:676,685,705` (`publishQualityPlan` writes `effect.activeTier`), `TierPolicy.kt:58,96-106,129-130` (`applyEffectiveTier`/tier resolution). X5.3: retire `activeTier` as ordinary product selector; keep only legacy adapter/pinned-plan builder.
- **Preview render consumers** — `CompositionSurface.kt:522,579,700,738,1597` (legacy tier resolve, `tierOverrides[activeTier]`, additional-face `activeTier` copy), `RenderGraph.kt:1091,1791,1841,1955,2385,3127` (tier override, GLB LOD by `activeTier`), `PostRenderer.kt:2669,2711,2722,2747` (post params/visibility overrides), `RecolorPass.kt:902,1174`, `ModelRenderer.kt:177,651,730,770` (GLB LOD), `SceneEvaluator.kt:158` (node visibility override). X5.3: route through the pinned plan/frame snapshot and remove legacy visual overrides from XACA execution.
- **Still/photo consumers** — `StillPipeline.kt:410,423,592,595` (tier resolve, photo runtime `activeTier`, `tierOverrides[effectiveTier.tierId]`), `OffscreenRenderer.kt:847,1039,1117,1136,1349,1363,1962-1966` (tier resolution, per-face overrides, CPU GLB LOD). X5.3: consume pinned plan only for XACA; keep legacy path behind the compatibility adapter.
- **Governor/QualityPlan telemetry and safety path** — `QualityPlan`/`PerformanceGovernor` remain the legacy per-frame quality snapshot in X5.1; X5.3 owns replacing their visual decisions with certified controls while preserving thermal/memory/lifecycle safety.

## 4. Deviations and limitations

- **Feature flag OFF by default:** legacy xfilter/3 and flag-OFF xfilter/4 continue through the existing synchronous switch/preload path. The plan path is active only when `XacaFeatureFlags.executionPlanActivationEnabled` is explicitly enabled.
- **Temporary fixture only:** the test-only xfilter/4 fixture lives under `app/src/test/resources/xaca/` and is copied into test filesystem directories; no bundled production manifest changed and no production xfilter/4 package is shipped.
- **Still/video plan identity pinning vs full enforcement:** still capture pins the snapshot at request time and reports plan identity per result; video pins the active snapshot at recording start and reports plan identity, but video frames still record the live scene FBO and still/photo rendering still resolves legacy tier config (X5.3 ownership). Preview reads one snapshot per frame for primary and additional faces.
- **Runtime provider timing:** `CameraScreen` wires the real `TextureCache`/capability providers after the GL view is created; an xfilter/4 selection before providers exist fails closed and rolls back, preserving the previous working filter.
- **Resource eviction semantics:** previous working plan resources are retained until the replacement activation commits; stale-path texture deletion is then queued through `GlResourceOwner` so queued GL work drains first. Explicit in-flight consumer reference counting for external still/video EGL work is not added beyond existing generation/ownership guards and snapshot/disk retention.
- **Plan cache/staging isolation:** plan identity includes package/version, plan id, variant, texture cap and EGL generation; superseded/failed plan staged assets are invalidated, and stale upload tasks are discarded. Physical package assets remain on disk (no plan-scoped extraction).
- **Telemetry:** plan identity is added to the existing `Phase0Telemetry` report/epoch; transient telemetry/attribution is not yet joined per-frame to plan changes beyond the epoch report (X5.2/X8 work).
- **No device verification:** all results are host/Robolectric only; no device PASS is claimed.

## 5. Unresolved dependencies and outstanding hardware gates

- **X5.2/X5.3 dependencies:** retire/redirect all direct `activeTier`/`tierOverrides` reads/writes listed in §3; extract tracking cadence/analysis ownership; certified same-look control policy; ensure XACA visual-contract enforcement is not bypassed by legacy tier decisions.
- **X6+ dependencies:** perception freshness/tracking calibration, beauty/neck work, SDK/catalog/trust and full XACA verification matrix remain unstarted.
- **Hardware gates (all outstanding; device diagnostic baseline captured, formal acceptance pending):** scoreable baseline comparison, controlled visual-parity/contract review, real-EGL GPU readiness/upload latency, EGL context-loss recovery, preview/photo/video capture parity, multi-face tracking isolation, 10-minute thermal/memory soak, filter-switch LAT/memory checks, and Category 8/9/10 device gates. Known BUG-09 failures remain documented/unmasked.

---

# X5.2 Preflight and Independent TrackingPolicy / SafetyController Extraction

- **Date:** 2026-12-28
- **Branch:** `XACA` (no new branch, `main` untouched)
- **Scope:** preflight verification, then X5.2 only — mechanical extraction of independent `TrackingPolicy` and `SafetyController`. No tracker tuning, visual tier removal, manifest/effect changes, smoothing/prediction/ML changes, or X5.3 work.

## 1. Preflight findings (no concrete correctness defect found)

1. **Plan-switch GPU resource invalidation vs in-flight photo/video consumers — PASS.**
   - `TextureCache.invalidateAssets` is called only after a replacement activation commits; superseded/failed preparations invalidate only their own staged paths (excluding paths still owned by the active plan).
   - Still capture (`StillPipeline`/`OffscreenRenderer`) owns its own EGL context/textures (`CameraController` passes no shared preview context), pins the capture snapshot at request time, and reads package asset files, which plan switching does not delete. Preview `RenderGraph` fetches effect textures through `textures.getOrLoad` after the frame-boundary deletion drain, so a current-frame old snapshot can reload from disk instead of holding a dangling handle (observed single-frame reload cost, not a correctness defect).
   - Video records the live scene FBO and holds no independent references to effect textures; encoder/blit resources are owned by `VideoRecorderPipeline` and lifecycle-interrupted/finalized on stop/surface-destroy. No reference-counting infrastructure was added.
2. **Context-generation recovery ownership — PASS.**
   - `CompositionSurface`/`RenderGraph`/`GlResourceOwner` remain the generation/ownership guards; `TextureCache` purges entries by `contextGeneration`; X5.1 plan cache identity includes the EGL generation and pending plan activations fail closed on context change; `OffscreenRenderer` uses an isolated context; video lifecycle interruption finalizes recording and restores composition mode.

## 2. X5.2 files delivered

### New production files

- `app/src/main/java/com/example/engine/perception/TrackingPolicy.kt`
  - Owns tracker cadence (`15..30 Hz`), analysis size/floor, iris analysis configuration/requirement, warm-up-gated tracker telemetry inputs (measured tracker rate, camera arrival rate, result age, conversion + inference cost), recent bottleneck cause, and the existing degradation/promotion/safety-floor tracker steps.
  - Preserves existing rules mechanically: GPU-only overload (`GPU_BOUND`) never triggers tracker degradation; `CPU_BOUND`/`TRACKER_WAIT` or opt-in tracker-cost throttle (disabled by default) drive tracker steps; cadence/analysis promotion order and IRIS size/floor behaviour unchanged.
- `app/src/main/java/com/example/engine/runtime/SafetyController.kt`
  - Owns thermal status/action level derivation, emergency suspension latch, thermal floor latch, memory-pressure latch/recovery evaluation, and resource-trim request callback; registers as the `ThermalMonitor.Listener`.
  - Preserves existing thermal hysteresis inputs and status mapping (NONE/GRADED/HEAVY/FLOOR/SUSPEND) and device-latch persistence across session resets.

### Modified production files

- `app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt`
  - Delegates tracker cadence/analysis/iris/telemetry state and operations to `TrackingPolicy` (`trackingPolicy`); delegates thermal/memory/emergency/floor-latch/trim ownership to `SafetyController` (`safetyController`).
  - Retains existing public delegate properties/methods (`targetTrackerCadenceHz`, `targetAnalysisSizePx`, `minAnalysisLongEdgePx`, `irisAnalysisSizePx`, `thermalStatus`, `thermalActionLevel`, `isEmergencyWorkloadSuspended`, `isMemoryPressed`, `onMemoryTrimRequested`, reset/HUD helpers) so existing callers and regression contracts remain compatible.
  - Existing visual ladder coordination is unchanged; thermal visual steps and floor still execute in the same order/latches (visual tier removal / FLOOR visual behaviour remains X5.3).
- `app/src/main/java/com/example/engine/capture/CameraSession.kt`
  - Passes the already-measured `measuredCameraArrivalRateHz` into tracker telemetry input; no new sampling.

### Tests

- `app/src/test/java/com/example/X5TrackingSafetyPolicyUnitTest.kt` (6 Robolectric tests):
  - TrackingPolicy consumes camera arrival/tracker age/inference cost/bottleneck and preserves GPU-only no-tracker-degradation; warm-up gating of age/cost.
  - Opt-in tracker-cost throttle thresholds (age, conversion+inference, warm-up, disabled default).
  - Cadence/analysis degrade/promote bounds (15–30 Hz, analysis floor, safety floor clamp, floor setter).
  - IRIS analysis transitions and severe-thermal guard.
  - SafetyController owns thermal/emergency/floor/memory latch/trim callback and reset sync.
  - Governor delegates tracker and safety ownership to the independent controllers.

### Unchanged

- MediaPipe, two-face support (`MAX_SUPPORTED_FACES = 2`), prediction/smoothing/LatencyCompensator 80 ms ceiling, bundled manifests, visual effect parameters, installer/preloader, X5.1 activation wiring, `XacaFeatureFlags` (still OFF by default), `main`.

## 3. X5.2 verification

| Check | Command / scope | Result |
|---|---|---|
| Focused tracking/safety/governor + X5.1/lifecycle/multi-face regression tests | `:app:testDebugUnitTest --offline` with `X5TrackingSafetyPolicyUnitTest`, `Category9LowEndWs2GovernorArbitrationUnitTest`, `Category9Phase3ThermalPolicyUnitTest`, `GovernorWarmupAndFloorUnitTest`, `GovernorPhase1ClosureUnitTest`, `GovernorPreloadStep6UnitTest`, `Category9Phase2RuntimeArbitrationUnitTest`, `GovernorResetDeviceEnvironmentUnitTest`, `ChunkPrimitives1Fm1Ec1UnitTest`, `Category9LowEndWs4CapabilityPostScaleUnitTest`, `X5XacaRuntimeIntegrationUnitTest`, `LifecyclePauseResumeUnitTest`, `Category9LowEndWs7SwitchWarmupUnitTest`, `Category10W1StillMultiFaceUnitTest` | **141/141 passed, 0 failures** (X5.2 6, WS-2 governor 14, Phase3 thermal 14, WarmupAndFloor 6, Phase1Closure 8, PreloadStep6 19, Phase2 arbitration 30, ResetDeviceEnvironment 13, Fm1Ec1 4, WS-4 post scale 6, X5.1 runtime 6, Lifecycle 7, WS-7 warmup 3, W1 still multi-face 5) |
| Debug build | `:app:assembleDebug --offline` | **BUILD SUCCESSFUL** (25s, 36 up-to-date); `app/build/outputs/apk/debug/app-debug.apk` produced (148,508,844 bytes) |

No full-suite run, package validation run (no manifests/assets changed), or device run was performed. The four documented pre-existing `Category9Bug09CameraTransformUnitTest` failures remain open and unmasked.

## 4. Deviations and limitations

- **Mechanical extraction, not tuning:** camera arrival rate is now recorded by `TrackingPolicy` from existing telemetry, but existing decision thresholds/behaviour are unchanged; using arrival/freshness for new policy is X6 work. No smoothing/prediction/ML changes.
- **Compatibility facade retained:** `PerformanceGovernor` keeps its existing public tracker/safety properties as delegates for callers and tests; underlying state/ownership lives in `TrackingPolicy` and `SafetyController`. Some production call sites still use the governor facade.
- **Thermal visual ladder not removed:** SafetyController owns thermal/memory/emergency/floor-latch state and trim actions, but the governor still coordinates the legacy visual ladder and thermal FLOOR's visual-tier steps. Removing ordinary visual tier demotion / FLOOR visual behaviour and completing capture-plan consumption remain X5.3.
- **XACA flag OFF:** no runtime activation change; legacy packages and default behaviour are preserved.
- **Preflight observation:** a same-frame reload of an old-plan texture can occur if a plan commits mid-frame after the deletion drain; it is safe (reloaded from disk) and not a correctness defect; no refcount infrastructure was added.

## 5. Unresolved dependencies and outstanding hardware gates

- **X5.3:** remove/redirect direct `activeTier`/`tierOverrides` reads (audit in X5.1 §3), replace ordinary visual-tier demotion/FLOOR visual route with separate safety + certified controls, complete still/video capture plan enforcement.
- **X6+:** perception freshness/tracking tuning using the extracted TrackingPolicy, delegate A/B, beauty/neck work, X9 SDK/trust/catalog.
- **Hardware gates (all outstanding; diagnostic baseline captured, formal acceptance pending):** scoreable baseline, visual parity/contract review, real-EGL readiness/upload/context-loss behavior, thermal/memory soak and emergency transitions on device, multi-face tracking, capture parity, switch LAT/memory, Category 8/9/10 device gates. No device PASS is claimed.

---

# X5.3 — Immutable ExecutionPlan-Driven Visual Configuration Ownership

- **Date:** 2026-12-28
- **Branch:** `XACA` (no new branch, `main` untouched)
- **Resume state verified before continuing:** the interrupted previous session had partially modified `TierPolicy.kt`, `PerformanceGovernor.kt`, `PostRenderer.kt`, `RecolorPass.kt`, and `SceneEvaluator.kt`; `RenderGraph.kt` was unchanged in git (pre-session timestamp), so the timed-out RenderGraph refactor had not executed. `CompositionSurface.kt`, `StillPipeline.kt`, `OffscreenRenderer.kt`, and `ModelRenderer.kt` still had the X5.1/X5.2 state only. X5.3 was completed from that diff without repeating completed work.
- **Scope:** X5.3 only — complete immutable execution-plan/visual-configuration ownership, remove direct legacy tier dependencies (`activeTier` / `tierOverrides`) from the XACA runtime path, keep the legacy adapter for xfilter/3, and make preview/additional faces/still capture/video consume their pinned visual snapshots.

## 1. Files changed in X5.3

### `engine/governor/TierPolicy.kt`
- `EffectiveTierConfig` helpers: `isNodeVisible(index, baseVisible)`, `isBehaviorEnabled(behaviorId)`, `postParamOverride(nodeId, key)`, `materialOpacityOverride(materialId)`; `isNodeVisibleInTier(nodeIndex, baseVisible, EffectiveTierConfig?)` overload.
- `xacaPinnedConfig()` — immutable authored XACA visual snapshot (`tierId = "A"`, no show/hide, no disabled behaviors/passes, no pass/param/device scales, no MSAA/TAA/OIT disable, `textureMaxSize = 1024`).
- Legacy adapter boundary helpers: `legacyVisualOverride(effect)`, `legacyTierId(effect)`, `setLegacyActiveTier(effect, tierId)`, `legacyResolvedConfig(effect, maxTex)`, `legacyAppliedConfig(effect, maxTex)`. `applyEffectiveTier` now writes `activeTier` only through `setLegacyActiveTier`.

### `engine/governor/PerformanceGovernor.kt`
- Added `isXacaPinnedPlanMode` + `setXacaPinnedPlanMode(active)` (resets legacy visual selectors on entering pinned mode, clears the published plan epoch, preserves independent tracking/safety state).
- `qualityPlanFor` / `publishQualityPlan` return `TierPolicy.xacaPinnedConfig()` in pinned mode and do not rewrite `effect.activeTier`; `currentQualityPlan` does not write `activeTier` in pinned mode.
- Pinned runtime overload path: tracker steps still run through `TrackingPolicy` (CPU/tracker contention), then `degradeOneStep` returns without AA/OIT/tier/texture/occluder/preview demotion.
- Pinned thermal safety paths: `applyXacaSafetyFloor` (FLOOR/SUSPEND: tracker floor + floor latch, no visual changes) and `degradeXacaHeavySafetyStep` (HEAVY: tracker steps only). Pinned `promoteOneStep` restores only tracker policy state. Safety latches/emergency suspension remain unchanged.
- Legacy (mode off) tier ladder, `activeTier` publication, and thermal FLOOR visual behavior remain intact through the `TierPolicy` adapter.

### `engine/render/CompositionSurface.kt`
- Added `resolveFrameVisualConfig(effect, runtimeSnapshot, governor)`: plan-backed snapshots (`executionPlan != null`) sync governor pinned mode, publish the quality-plan epoch, and return `TierPolicy.xacaPinnedConfig()` directly; legacy snapshots keep the governor/QualityPlan path with `TierPolicy.legacyAppliedConfig` fallback.
- Primary and additional-face evaluators receive the resolved config (`SceneEvaluator.evaluate(..., tierConfig = effectiveTier)`).
- No-face global post/overlay visibility reads `effectiveTier` instead of `effect.tierOverrides[effect.activeTier]`.
- Additional-face `activeTier` copy now runs only on the legacy path; pinned XACA does not mutate runtime-copy `activeTier`.
- `resolveSceneMsaaSamples` fallback honors `frameExecutionPlan` (pinned config) or `TierPolicy.legacyResolvedConfig`.
- CPU scene compositor fallback receives `frameTierConfig`.

### `engine/scene/SceneEvaluator.kt`
- `evaluate(..., tierConfig: EffectiveTierConfig? = null)`: node visibility uses the supplied resolved config; null falls back to `TierPolicy.legacyVisualOverride(effect)`.

### `engine/render/PostRenderer.kt`
- Optional `tierConfig` on `renderPass`, `resolveDynamicPostParams`, and `applyPostNodesToBitmap`.
- Tier parameter/visibility/pass enablement reads `tierConfig.paramOverrides` / `tierConfig.hideNodes` etc.; null falls back to the legacy adapter.

### `engine/render/RecolorPass.kt`
- Optional `tierConfig` on `renderNode` and `applyNodeToBitmap`; parameter overrides use `tierConfig.paramOverrides`; null falls back to the legacy adapter.

### `engine/render/RenderGraph.kt`
- Removed direct `effect.tierOverrides[...]` / `effect.activeTier` reads from the render path:
  - no frame-start `tierOverride` lookup; all node/occluder/instance visibility uses resolved `effectiveTier` / `frameTier`;
  - `renderCameraContent`, `renderPrepassFace`, `renderCameraPixelInstance`, `renderNodeStageInstance`, `renderOccluderInstance` take `EffectiveTierConfig` instead of `TierOverride?`;
  - `renderOverlayOnly` sets `activeFrameTierConfig` and uses resolved config;
  - `resolveFrameTier` legacy fallback uses `TierPolicy.legacyAppliedConfig`;
  - `resolveMaterialOpacity` reads `frameTier.materialOpacityOverride(mat.id)` (removed `effect.tierOverrides[effect.activeTier]`);
  - GLB LOD for TAA velocity and model draws uses resolved `frameTierId()` (`activeFrameTierConfig.tierId`, fallback `"A"`), not `effect.activeTier`;
  - `post.renderPass` (scene and non-scene cameras) receives `tierConfig = effectiveTier / frameTier`; `recolor.renderNode` calls receive the resolved config;
  - TAA velocity visibility uses `taaFrameTierConfig` instead of a `TierOverride?`.

### `engine/photo/StillPipeline.kt`
- `processStillPhoto`: when the pinned `runtimeSnapshot` carries an `ExecutionPlan`, the capture uses `TierPolicy.xacaPinnedConfig()` and does not call `governor.currentQualityPlan`; legacy captures keep the existing plan/tier path with `TierPolicy.legacyResolvedConfig` fallback.
- Photo runtime copies write `activeTier` only on the legacy path.
- `evaluateCompiledEffectForPhoto` uses `effectiveTier.disabledBehaviors` / `hideNodes` directly (removed `effect.tierOverrides[...]` lookup), passes `tierConfig` to `SceneEvaluator.evaluate`, and uses `TierPolicy.legacyAppliedConfig` fallback.

### `engine/photo/OffscreenRenderer.kt`
- Still sample/MSAA, capture-screen-rect CPU path, and main CPU fallback resolve through supplied `tierConfig` or `TierPolicy.legacyResolvedConfig` (removed `tierFromActiveTier(effect.activeTier)` fallbacks).
- CPU fallback node visibility (including additional faces and record counting), standalone recolor, post application, and overlay visibility use `effectiveTier` (removed all `effect.tierOverrides[...]` reads) and pass `tierConfig` to `RecolorPass.applyNodeToBitmap` / `PostRenderer.applyPostNodesToBitmap`.
- `drawCpuModelNode` takes the resolved `activeTier` id from `effectiveTier.tierId` instead of reading `effect.activeTier`.

### `engine/render/XelvicGlSurfaceView.kt` (partial X5.3 state verified/completed)
- `syncXacaPinnedPlanMode()` derives governor pinned mode from the active snapshot/flag; preview and recording frame paths consume the recording-pinned snapshot/effect; telemetry plan identity follows the snapshot.
- `ModelRenderer.kt` API unchanged; its `activeTier` parameter now receives the resolved frame tier id from `RenderGraph` / `OffscreenRenderer` rather than `effect.activeTier`.

### Tests
- New `app/src/test/java/com/example/X5XacaVisualConfigurationOwnershipUnitTest.kt` (9 Robolectric tests):
  - pinned config immutability/helpers and legacy config behavior;
  - pinned governor plan ignores legacy overrides and never rewrites `activeTier`;
  - pinned ordinary overload blocks visual demotion while tracker policy still degrades;
  - pinned thermal HEAVY/FLOOR change only tracker safety state; emergency suspension remains immediate;
  - disabling pinned mode restores legacy tier resolution/activeTier behavior;
  - `SceneEvaluator`, `PostRenderer` (params + visibility), `StillPipeline` (pinned vs legacy capture), and photo evaluation consume resolved config while legacy adapter fallback remains;
  - pinned still capture preserves authored post node despite tier C `hideNodes`.

## 2. X5.3 verification

| Check | Command / scope | Result |
|---|---|---|
| Focused X5.3 + X5.1/X5.2 + governor/rendering/capture regressions | `:app:testDebugUnitTest --offline` with `X5XacaVisualConfigurationOwnershipUnitTest`, `X5XacaRuntimeIntegrationUnitTest`, `X5TrackingSafetyPolicyUnitTest`, `Category9LowEndWs2GovernorArbitrationUnitTest`, `Category9Phase3ThermalPolicyUnitTest`, `GovernorWarmupAndFloorUnitTest`, `GovernorPhase1ClosureUnitTest`, `GovernorPreloadStep6UnitTest`, `GovernorResetDeviceEnvironmentUnitTest`, `Category9Phase2RuntimeArbitrationUnitTest`, `Category9LowEndWs4CapabilityPostScaleUnitTest`, `Category9Phase4PostScaleUnitTest`, `Category9Phase4BeautyCoverageUnitTest`, `Category10W1StillMultiFaceUnitTest`, `Category10W1MultiFaceRenderUnitTest`, `Category9Bug06StillCaptureParityUnitTest`, `Category8R2LiveCaptureOverlayUnitTest`, `Category8R2_2CaptureResolutionUnitTest`, `Category8R3_1StillPhotoMsaaUnitTest`, `PostProcessingStep10UnitTest`, `ChunkPrimitives2Cf1BeautyUnitTest`, `ChunkB0PathBAndPassOrderUnitTest`, `X4PlanActivationSwitchingUnitTest`, `X4SelectivePreloadAndInstallerSafeguardsUnitTest`, `PackagePipelineStep3UnitTest`, `LifecyclePauseResumeUnitTest` | **224/224 passed, 0 failures** (X5.3 9, X5.1 6, X5.2 6, WS-2 14, Phase3 thermal 14, WarmupAndFloor 6, Phase1Closure 8, PreloadStep6 19, ResetDeviceEnvironment 13, Phase2 arbitration 30, WS-4 6, Phase4 post scale 4, beauty coverage 7, W1 still multi-face 5, W1 render 5, BUG-06 still parity 6, R2 overlay 5, R2.2 resolution 3, R3.1 still MSAA 3, PostProcessing 7, 2Cf1 beauty 11, B0 pass order 5, X4 activation 7, X4 selective/installer 8, PipelineStep3 10, Lifecycle 7) |
| Hardcoding check | `python tools/check_hardcoding.py` | **PASSED** — zero filter-specific identifiers in engine sources |
| Debug build | `:app:assembleDebug --offline` | **BUILD SUCCESSFUL** (18s, 36 up-to-date); `app/build/outputs/apk/debug/app-debug.apk` produced (148,510,663 bytes) |

No full-suite run and no device test were performed. The four documented pre-existing `Category9Bug09CameraTransformUnitTest` failures remain open/unmasked.

## 3. Remaining direct `activeTier` / `tierOverrides` audit

Audited with repository-wide grep of `app/src/main/java` after X5.3. No direct `effect.activeTier` or `effect.tierOverrides[effect.activeTier]` reads/writes remain in the XACA runtime path; remaining references are legitimate legacy/compatibility boundaries:

- **`engine/governor/TierPolicy.kt`** — the single legacy adapter boundary: `resolveEffectiveTier` (legacy xfilter/3 tier resolution from `tierOverrides`), `legacyVisualOverride`, `legacyTierId`, `setLegacyActiveTier`, `legacyResolvedConfig`, `legacyAppliedConfig`, `applyEffectiveTier`. Used only by the legacy path (flag OFF / non-plan package) and legacy fallbacks.
- **`engine/pkg/Compiler.kt`** — compile-time construction of `TierOverride` map from manifest `tiers`; not runtime.
- **`engine/scene/CompiledEffect.kt`** — data-class declaration of `activeTier` / `tierOverrides` and `newRuntimeInstance()` copy; compatibility state only, not read for XACA visual decisions (XACA consumers receive `EffectiveTierConfig`).
- **`PerformanceGovernor.kt`** — legacy ladder writes go through `TierPolicy.legacyTierId`/`setLegacyActiveTier`; pinned mode bypasses them and guards `currentQualityPlan`/`publishQualityPlan`.
- **`CompositionSurface.kt`** — legacy branch calls `TierPolicy.legacyAppliedConfig` and copies `activeTier` onto additional-face runtimes only when `runtimeSnapshot?.executionPlan == null`; pinned XACA never mutates or reads `activeTier`.
- **`RenderGraph.kt`** — legacy fallback `TierPolicy.legacyAppliedConfig` only when neither `tierConfig` nor governor plan exists; `frameTierId()` passes the resolved config tier id to `ModelRenderer` (`activeTier` parameter is a resolved-tier string, not `effect.activeTier`).
- **`StillPipeline.kt` / `OffscreenRenderer.kt`** — legacy fallbacks only when no pinned plan/`tierConfig` was supplied; pinned capture passes `xacaPinnedConfig()`.
- **`PostRenderer.kt` / `RecolorPass.kt` / `SceneEvaluator.kt`** — `TierPolicy.legacyVisualOverride(effect)` only when `tierConfig == null` (existing direct callers/tests); all XACA/runtime callers pass the resolved config.
- **`ModelRenderer.kt`** — `activeTier: String` parameter retained for GLB LOD filtering; callers supply the resolved frame tier id, not mutable `effect.activeTier`.

## 4. Deviations and limitations

- **XACA still opt-in:** `XacaFeatureFlags.executionPlanActivationEnabled` remains `false` by default. Plan-backed XACA visual config applies only to snapshots carrying an `ExecutionPlan`; legacy xfilter/3 and flag-OFF behavior are unchanged.
- **Pinned XACA visual configuration has no runtime certified controls:** `xacaPinnedConfig()` is fixed authored visual configuration (full texture cap, AA/OIT enabled, no overrides). Ordinary runtime overload only drives the independent `TrackingPolicy`; thermal HEAVY/FLOOR in pinned mode drive tracker safety only (FLOOR latches `lastAppliedThermalAction`); emergency suspension remains a separate immediate latch. No certified same-look AA/OIT/post-scale policy or X5.4 tracking changes were added.
- **Surface/governor pinned-mode synchronization:** `CompositionSurface` synchronizes `governor.setXacaPinnedPlanMode(...)` from the snapshot being rendered and still publishes the quality-plan epoch for telemetry; `XelvicGlSurfaceView` also syncs on snapshot/effect application. A standalone surface test with a governor receives the same synchronization even without the view.
- **Video:** recording pins the active snapshot at start and the frame loop renders the pinned effect/plan snapshot (partial X5.3 state verified); video still records the live scene FBO as in X5.1, not an independent second render. Legacy pinned snapshots continue through the legacy path.
- **Additional faces:** share the resolved `EffectiveTierConfig` and evaluators in preview/still; legacy `activeTier` copy remains only on the legacy adapter path.
- **Unit-test coverage limitations:** pinned XACA GL/EGL preview/multi-face frame rendering and real video recording are not exercised headlessly (no headless GPU); they are covered by compilation plus headless SceneEvaluator/PostRenderer/StillPipeline/governor/Offscreen CPU-fallback tests and the existing X5.1 activation tests. No device verification was performed.

## 5. Unresolved dependencies and outstanding hardware gates

- **X5.4+ (not started):** certified same-look control policy and further runtime-controller work; X6 tracking tuning; X7 beauty/neck work; X8 device verification matrix; X9 SDK/trust/catalog.
- **Outstanding hardware gates (all unrun; no device PASS claimed):** controlled visual parity/contract review for pinned XACA packages, scoreable baseline comparison, real-EGL preview/additional-face/recording behavior with pinned snapshots, thermal HEAVY/FLOOR/emergency transitions on device, memory/lifecycle/context-loss soak, multi-face tracking isolation, preview/photo/video capture parity, filter-switch LAT/memory, and Category 8/9/10 device gates. Pre-existing BUG-09 failures remain documented/unmasked.

---

# X5.4 — Certified Appearance-Preserving Runtime Performance Controls

- **Date:** 2026-12-28
- **Branch:** `XACA` (no new branch, `main` untouched)
- **Scope:** X5.4 only — implement explicit, manifest-driven, engine-certified appearance-preserving runtime performance controls. The first supported control family is the engine's existing reduced-resolution post effect allow-list. No global Tier A/B/C visual degradation, required-effect removal, uncertified control, tracker tuning, beauty work, or X6+ work was added.

## 1. Files changed in X5.4

### `engine/contract/XFilter4Contract.kt`
- `RuntimeControlKind { POST_SCALE }` — the only supported appearance-preserving control kind.
- `RuntimeControlDeclaration(id, kind, nodeIds, scale, certification, evidenceApproved, productionCompatible)`.
- `CompiledVisualContract.runtimeControls: List<RuntimeControlDeclaration> = emptyList()` (optional; existing xfilter/4 contracts unchanged when omitted).

### `engine/pkg/XFilter4ContractValidator.kt`
- `visualContract` now accepts optional `runtimeControls`; strict fields `id`, `kind`, `nodes`, `scale`, `certification`; unknown fields/kinds fail closed.
- Only `kind: "postScale"` is accepted. Each target node must be a declared `post` node, belong to a `requiredEffects` entry, and use the existing engine scalable post allow-list (`PostRenderer.SCALABLE_POST_EFFECTS`: `skinSoften`, `bilateral`, `softFocus`). Scale must be an explicitly supported snapped value (`0.25` or `0.5`).
- A control requires full certification metadata, at least one reference fixture, and a matching engine-approved `CertificationEvidenceRegistry` entry. Package-declared metadata alone fails closed (`runtimeControl '<id>' claims certified status without approved engine evidence`). No experimental/uncertified control path exists.
- Duplicate control IDs, blank IDs/nodes, unknown nodes, non-post nodes, unsupported effects, unsupported scales, and malformed certification all fail closed.
- Refactored certification parsing to share validation between variants and runtime controls while preserving existing variant error strings.

### `engine/capability/ExecutionPlan.kt` + `engine/capability/ExecutionPlanResolver.kt`
- Immutable `ExecutionPlan.runtimeControls` (unmodifiable list), default empty; `withActivationGeneration` retains it.
- Resolver defensively rejects malformed/unapproved controls (`INVALID_VISUAL_CONTRACT`) and carries approved controls into the selected plan.
- `contractHash` and `planId` canonical inputs include runtime controls and their certification metadata, so adding/changing a control changes deterministic identity; activation generation still does not.

### `engine/runtime/RuntimePerformanceController.kt` (new)
- `RuntimePerformanceEvidence(frameP95Overloaded, gpuBound, inWarmup, safetyFloorOrSuspended, memoryPressured)`.
- Immutable `RuntimeControlState(planId, activationGeneration, activeControlIds, activeScales, reason)`.
- `RuntimePerformanceController`:
  - binds per-plan/per-activation-generation state; a new plan/generation or session reset returns to authored inactive state;
  - activates only after sustained overload (default 1,500 ms of frame-p95 overload or fresh `GPU_BOUND`) and recovers only after sustained headroom (default 3,000 ms), preventing flip-flop;
  - warm-up, thermal floor/suspension, emergency latch, and memory pressure freeze transitions (active controls are held, not flipped);
  - global `enabled` kill switch immediately reverts to authored config; cached immutable state avoids per-frame allocation.
- `RuntimeControlConfigApplier.apply(base, plan, state)`:
  - plan declarations are the source of truth; only approved, supported controls named in state can apply; forged scale values/unknown ids/mismatched plan id or activation generation are ignored;
  - modifies only `passScaleOverrides` (multiple controls on one node take the minimum scale; existing authored scales are never raised);
  - all visibility/show/hide, disabled behaviors/passes, parameter overrides, AA/OIT, texture cap, and device-gated scale fields are returned unchanged.

### `engine/governor/PerformanceGovernor.kt`
- Owns `runtimePerformanceController` with facades `setRuntimeControlPlan(plan)` and `runtimeControlStateFor(plan)`.
- `evaluate(nowMs)` observes measured evidence independently of the legacy ladder: display-cap-suppressed frame-p95 overload, fresh `GPU_BOUND` attribution, warm-up, thermal FLOOR/SUSPEND/emergency, and memory pressure.
- `setXacaPinnedPlanMode` mode transitions and `reset()` clear runtime-control plan/state. Legacy xfilter/3 ladder and legacy WS-4 overlay behavior are unchanged; XACA pinned mode remains free of global tier demotion.

### `engine/render/CompositionSurface.kt`
- Added `activeRuntimeControlState` (optional pinned control state, used for recording).
- `resolveFrameVisualConfig` in plan-backed XACA mode applies certified controls to `TierPolicy.xacaPinnedConfig()` via `RuntimeControlConfigApplier`, using the view-provided pinned state or the governor's state for that plan; legacy branch clears any runtime-control plan.

### `engine/render/XelvicGlSurfaceView.kt` + `engine/capture/VideoRecorderPipeline.kt`
- Added `captureRuntimeControlState()` for the still-capture shutter boundary.
- Video recording pins the certified runtime-control state at recording start (`pinRuntimeControlState`) and the frame loop renders recording frames with that pinned state; live preview uses the governor's current state for the frame's plan.

### `engine/photo/StillPipeline.kt` + `engine/camera/CameraController.kt` + `engine/ui/CameraScreen.kt`
- `CameraScreen` reads/pins runtime-control state at the shutter request; `CameraController.capturePhoto` pins it before capture/worker suspension; `StillPipeline.processStillPhoto` applies it to the pinned plan's authored config (all faces share the resulting effective tier config). If no state was pinned, it falls back to the governor state only when the plan/activation generation matches; otherwise authored config is used.

### `engine/pkg/PackagePreloader.kt` + `repository/FilterRepository.kt`
- `PackagePreloader.certificationEvidence` (default `EMPTY`) is used by preload/plan-prepare manifest validation and compilation; `FilterRepository.certificationEvidence` setter keeps it in sync. This ensures approved runtime controls (and certified variants) survive plan activation while default behavior remains unchanged.

### Python parity, fixture, tests
- `tools/validate_package.py`: mirrors `runtimeControls` strict validation/approval (kinds, required-effect post nodes, existing scalable effect allow-list, 0.25/0.5 scale, certification metadata/engine approval, duplicate/unknown failures).
- `tools/test_xaca_contract.py`: 2 new tests (10 total) covering approved/unapproved/wrong-hash/version controls and declaration fail-closed cases.
- `app/src/test/resources/xaca/xfilter4_runtime_controls.json` — synthetic test-only fixture (not bundled production content).
- `app/src/test/java/com/example/X5XacaRuntimePerformanceControlsUnitTest.kt` (8 Robolectric tests): approval/schema validation; immutable plan + deterministic identity; controller hysteresis/recovery; safety/warm-up/memory freezing, plan reset, kill switch; min-scale/no-raise/forged-state defenses; governor observation with thermal FLOOR and emergency suspension still operational; still/video capture-boundary pinning.

## 2. X5.4 verification

| Check | Command / scope | Result |
|---|---|---|
| Focused X5.4 + X2–X5.3 + governor/rendering/capture/package regressions | `:app:testDebugUnitTest --offline` with `X5XacaRuntimePerformanceControlsUnitTest`, `X5XacaVisualConfigurationOwnershipUnitTest`, `X5XacaRuntimeIntegrationUnitTest`, `X5TrackingSafetyPolicyUnitTest`, `X3XFilter4ContractUnitTest`, `X4ExecutionPlanResolverUnitTest`, `X4PlanActivationSwitchingUnitTest`, `X4SelectivePreloadAndInstallerSafeguardsUnitTest`, `X2DeviceCapabilityFoundationUnitTest`, `Category9LowEndWs4CapabilityPostScaleUnitTest`, `Category9LowEndWs2GovernorArbitrationUnitTest`, `Category9Phase3ThermalPolicyUnitTest`, `GovernorWarmupAndFloorUnitTest`, `GovernorPhase1ClosureUnitTest`, `GovernorPreloadStep6UnitTest`, `GovernorResetDeviceEnvironmentUnitTest`, `Category9Phase2RuntimeArbitrationUnitTest`, `Category9Phase4PostScaleUnitTest`, `Category9Phase4BeautyCoverageUnitTest`, `Category10W1StillMultiFaceUnitTest`, `Category10W1MultiFaceRenderUnitTest`, `Category9Bug06StillCaptureParityUnitTest`, `Category8R2LiveCaptureOverlayUnitTest`, `Category8R3_1StillPhotoMsaaUnitTest`, `PostProcessingStep10UnitTest`, `ChunkPrimitives2Cf1BeautyUnitTest`, `PackagePipelineStep3UnitTest`, `LifecyclePauseResumeUnitTest`, `Category10W4PerformanceTierPolicyUnitTest`, `Category9LowEndWs7SwitchWarmupUnitTest` | **261/261 passed, 0 failures** (X5.4 8, X5.3 9, X5.1 6, X5.2 6, X3 9, X4 resolver 12, X4 activation 7, X4 selective 8, X2 8, WS-4 6, WS-2 14, Phase3 thermal 14, WarmupAndFloor 6, Phase1Closure 8, PreloadStep6 19, ResetDeviceEnvironment 13, Phase2 arbitration 30, Phase4 post scale 4, beauty coverage 7, W1 still 5, W1 render 5, BUG-06 6, R2 overlay 5, R3.1 still MSAA 3, PostProcessing 7, 2Cf1 beauty 11, PipelineStep3 10, Lifecycle 7, W4 performance tier 5, WS-7 warmup 3) |
| Python XACA contract parity | `python tools/test_xaca_contract.py` | **10/10 passed** |
| Package validation (bundled corpus) | `python tools/package_hygiene.py app/src/main/assets/filters` | **25/25 packages valid, 22 warnings, 0 failures** (unchanged) |
| Hardcoding check | `python tools/check_hardcoding.py` | **PASSED** — zero filter-specific identifiers in engine sources |
| Debug build | `:app:assembleDebug --offline` | **BUILD SUCCESSFUL** (32s, 36 up-to-date); `app/build/outputs/apk/debug/app-debug.apk` produced (148,516,053 bytes) |

No full-suite run and no device test were performed. The four documented pre-existing `Category9Bug09CameraTransformUnitTest` failures remain open/unmasked.

## 3. Deviations and limitations

- **Only one control kind is implemented:** certified `postScale` on the existing engine scalable post allow-list (`skinSoften`, `bilateral`, `softFocus`) at `0.25` or `0.5`. AA/OIT/texture/occluder/visibility/pass/behavior/parameter controls are deliberately not implemented as ordinary runtime controls; `blur` remains legacy device-gated only and is not accepted as an X5.4 runtime control. General pass fusion/ROI/draw-skip controls remain absent.
- **No fabricated visual-equivalence certification:** the engine-approved evidence registry defaults to empty everywhere (`CertificationEvidenceRegistry.EMPTY`); no bundled package uses `xfilter/4` or declares runtime controls; no production control is therefore active by default. The new fixture and tests use synthetic evidence only. Real per-package/effect visual A/B approval remains an X8/release-tooling gate.
- **Legacy compatibility:** xfilter/3 packages, legacy tier resolution, legacy WS-4 capability post-scale behavior, and existing `XacaFeatureFlags.executionPlanActivationEnabled = false` default remain unchanged. Runtime controls only apply through plan-backed XACA configuration.
- **Activation bounds:** overload requires sustained evidence (1,500 ms default) and recovery sustained headroom (3,000 ms); warm-up/thermal floor/suspension/emergency/memory pressure freeze transitions; the controller exposes a kill switch. Ordinary overload continues to drive only the independent `TrackingPolicy`; the legacy Tier A/B/C ladder is never reintroduced for XACA.
- **Capture consistency boundary:** still capture pins runtime-control state at shutter request; video pins it at recording start and uses that state for recording frames. Direct `StillPipeline` callers without a pinned state fall back to governor state only for the same plan/activation generation, otherwise authored config. CPU fallback photo rendering applies post effects without the GL scaled-temp path (existing CPU-path limitation), so actual scaled GL post output parity is not verified here.
- **Telemetry:** plan identity telemetry from X5.1 is unchanged; active control IDs/scales are exposed through `RuntimeControlState`/governor APIs but are not separately reported in `Phase0Telemetry` yet (no second telemetry stack; future telemetry extension).
- **Preloader evidence sync:** `PackagePreloader.certificationEvidence` defaults to empty and is synchronized from `FilterRepository`; pre-existing callers constructing `PackagePreloader()` directly keep empty evidence as before.

## 4. Unresolved dependencies and outstanding hardware gates

- **Not started (out of scope):** X6 tracking calibration/freshness work, X7 beauty/neck migration, X8 device matrix/scorecards/certification evidence issuance, X9 SDK/trust/catalog.
- **Outstanding hardware gates (all unrun; no device PASS claimed):** real per-package/effect visual equivalence sign-off and engine-approved evidence for any runtime control; actual GL scaled post rendering under a pinned XACA plan; preview/additional-face/still/video capture parity with pinned control state on device; thermal FLOOR/HEAVY/emergency and memory-pressure behavior during active controls; measurable performance benefit versus authored full-resolution post; 10-minute soak and resource/lifecycle checks; all Category 8/9/10 device gates. Pre-existing BUG-09 failures remain documented/unmasked.
