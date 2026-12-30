# XACA Current Local Pipeline Inspection

**Date:** 29 December 2026 (IST)  
**Repository:** `Ujj-CodeX/Xelvic-camera-kit` (local workspace: `xelvic/`)  
**Branch:** `XACA`  
**HEAD Revision:** `8ac932b8bcf474ea21c8c96a18dde8567bcd0a30` (`feat(xaca): enable debug execution-plan activation with runtime diagnostics, legacy fallback preservation and activation regression tests`)  
**Reference Baseline:** `docs/XACA_Pipeline_Deep_Audit.md`  
**Mode:** Read-only source & working-tree inspection. No runtime code modified, no builds/tests executed, no commits or branch changes made.

---

## 1. Repository & Local Working-Tree Delta vs. Reference Audit

HEAD matches the exact commit audited in `docs/XACA_Pipeline_Deep_Audit.md`, with **four local working-tree changes**:

| Git Status | Path | Concrete Effect in Local Worktree |
|---|---|---|
| `M` | `app/src/main/java/com/example/repository/FilterRepository.kt` (L66–72) | Changes `planResolverOptions` default from `ExecutionPlanResolverOptions()` (`PRODUCTION`) to `PlanExecutionMode.DEBUG_TESTING` when `BuildConfig.DEBUG`, and `PlanExecutionMode.PRODUCTION` in release. Enables `rose_bloom_xaca`'s `experimental` universal variant to resolve in debug builds only. |
| `??` | `app/src/main/assets/filters/rose_bloom_xaca/` (`manifest.json`, `preview.jpg`, `assets/rose_bloom.glb`) | Adds the **only** bundled `xfilter/4` package (`id: "rose_bloom_xaca"`, 1 variant `universal` with `status: "experimental"`, `assets: ["flower_asset"]`, 7 required effects, no `runtimeControls`). `preview_thumb` is declared in top-level `assets` but not referenced by `universal.assets` or `requiredEffects`, so `SelectivePreloadPlanner` selects only `["flower_asset"]`. |
| `D` | `app/src/main/assets/filters/round_glasses/` (`manifest.json`, `preview.jpg`, `assets/glasses.glb`) | Removes one legacy bundled filter package. |
| `??` | `docs/XACA_Pipeline_Deep_Audit.md` | Reference audit document. |

**Key takeaway on local delta:** Standalone XACA migration has **not** landed in the local worktree. The local edits only enable debug-build selection of one experimental `xfilter/4` asset (`rose_bloom_xaca`). Every architectural gap and defect from `8ac932b` remains present, and one additional reachable switch-path starvation defect (**A10-B**) was confirmed in the XACA warm-up/upload interaction.

---

## 2. End-to-End Execution Pipeline Trace (Current Local Source)

### 2.1 Debug vs. Release Reachability Summary

| Stage | Debug Build (`BuildConfig.DEBUG == true`) | Release Build (`BuildConfig.DEBUG == false`) |
|---|---|---|
| `XacaFeatureFlags.executionPlanActivationEnabled` (`XacaRuntime.kt:15-24`) | Defaults `true`, runtime-togglable | Defaults `false`; setter clamps `value && BuildConfig.DEBUG` -> **always `false`** |
| `FilterRepository.planResolverOptions.mode` (`FilterRepository.kt:66-72`) | `PlanExecutionMode.DEBUG_TESTING` | `PlanExecutionMode.PRODUCTION` |
| Bundled catalog (`app/src/main/assets/filters/`) | 1 `xfilter/4` (`rose_bloom_xaca`), 22 `xfilter/3`, 4 schema-less (`furry_glasses_filter`, `heart_mood_filter`, `periwinkle_forehead`, `sunflower_forehead`); default selection at startup is `sunflower_forehead` (`FilterRepository.kt:232-235`) | Same catalog; even `rose_bloom_xaca` takes the **legacy** path (`fallbackReason=flag_disabled`) |

### 2.2 Stage-by-Stage Source Trace (Transforms, Ownership & Lifecycle)

1. **Camera Opening & CameraX Binding**
   - `CameraScreen.kt:694-714` creates `PreviewView` (`PERFORMANCE` / `FILL_CENTER`) and `XelvicGlSurfaceView`, binds `CameraInputSurface`, sets default `pathMode = CompositionMode.SINGLE_SCENE_GL` (`CameraScreen.kt:308`), and invokes `cameraController.start(preview)`.
   - `CameraController.kt:835-985` binds `Preview`, `ImageCapture`, and `ImageAnalysis` under a shared `ViewPort` when available, incrementing `bindGeneration` and publishing `(isFront, displayRotation, generation)` via `onCameraConfigChanged` (`CameraController.kt:967`, wired at `CameraScreen.kt:699-706`).
   - In `SINGLE_SCENE_GL` (`CameraController.kt:599-605`), `Preview.surfaceProvider` is redirected to `cameraInputSurface.createSurfaceProvider(...)` (OES `SurfaceTexture`), while `PreviewView` remains `View.VISIBLE` underneath.
2. **CameraX Transforms & Frame Ingestion**
   - **OES Preview Path:** `CameraInputSurface.computeSingleOwnerInputMatrix` (`CameraInputSurface.kt:292-360`) computes a 4×4 UV matrix combining `rawSurfaceTransform16`, `FILL_CENTER` aspect crop, mirror, and rotation, setting `uMirrorX = 0` in `SingleSceneCompositionSurface`. **However, lines 299–302 explicitly contain the temporary pre-BUG-09 A/B revert.**
   - **Analysis Path:** `CameraController.kt:854-924` drops frames from superseded `bindGeneration`, extracts `imageProxy.cropRect` upright dimensions, and computes `imageToViewTransform` via `CoordinateTransform` (only in `TRANSPARENT_OVERLAY`) or `FacePoseAdapter.computeManualFillCenterImageToViewTransform` (in `SINGLE_SCENE_GL`, using `cropAspect` and `viewAspect`).
3. **MediaPipe Tracking & SignalPipeline**
   - `CameraController.kt:907-916` submits `AnalysisFrame` to `CameraSession.submitAnalysisFrame` -> `MediaPipeFaceGeometryProvider` (max 2 faces when an effect is active, 1 when Normal; `CameraSession.kt:691-718`).
   - `MediaPipeFaceGeometryProvider.kt:3685-3695` attaches `DenseFlowPipeline.resultFor(timestampNs)` strictly for `faceIndex == 0` when `computeDenseFlowEnabled` is true (active effect present).
   - `MultiFaceSignalChain.kt:18-105` maintains independent `SignalPipeline` instances per slot (0 and 1): separate `PoseFilter` (1€), blendshape 1€ filters, `faceWidthFilter`, `LatencyCompensator`, and `FaceLifecycle`. Slot 1 is skipped entirely on the GL thread when `hasActiveSecondaryFace() == false` (`XelvicGlSurfaceView.kt:1221-1231`).
   - `SignalPipeline.kt:48-80`: `isPredictionEnabled = true`, `isRegionRigidityEnabled = false`, `isFlowMotionAdaptationEnabled = true`.
4. **Filter Selection & XACA Activation**
   - Carousel tap (`CameraScreen.kt:1300-1314`) calls `FilterRepository.selectFilter(filterId)` synchronously on the main thread.
   - If `!xacaEnabled || effectForPlan?.visualContract == null` (`FilterRepository.kt:287`): cancels any pending plan, runs synchronous legacy `preloader.switchFilter(...)`, publishes `RuntimeExecutionSnapshot(executionPlan = null, activationGeneration = 0L)`, and launches background `preloader.preloadCarouselNeighbors(...)`.
   - If `xacaEnabled && effectForPlan?.visualContract != null` (`FilterRepository.kt:366-456`):
     1. Cancels prior pending plan.
     2. Resolves `ExecutionPlanResolver.resolve(...)` **without `resourceEvidence`** (`FilterRepository.kt:381-388`) using `glSurfaceView?.deviceIntelligence?.stableSnapshot` (`CameraScreen.kt:691-694`).
     3. Fails closed if `textureCacheProvider()` is null (`FilterRepository.kt:399-407` — note: prevents XACA selection before surface creation).
     4. Calls `preloader.preparePlanActivation(...)` **synchronously** (`FilterRepository.kt:412-418`), which validates/compiles, computes `SelectivePreloadPlanner.forExecutionPlan(...)`, decodes/stages selected textures via `textureCache.preloadDecodeToStaging(...)`, and enqueues generation-tagged `GpuPreloadTask`s (`PackagePreloader.kt:638-731`).
     5. Stores `pendingPlanSelection` under `pendingLock` and returns `SwitchResult.Preparing`.
5. **Selective GPU Loading & Atomic Commit**
   - On each GL frame (`XelvicGlSurfaceView.kt:1199-1215`), unless `governor.isEmergencyWorkloadSuspended`, calls `preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 1, prioritizePackageId = warmupPrioritizePkg)` followed by `onAfterPreloadStep(contextGeneration)` -> `FilterRepository.onPreloadFrameStepped(contextGeneration)`.
   - `PackagePreloader.stepGlUploads` (`PackagePreloader.kt:475-561`): warms shaders, drains generic `textureCache.stepFrameUploads(1)` when `prioritizePackageId == null`, then drains `pendingGpuTasks` up to budget (1/frame). For plan tasks (`activationGeneration > 0`), textures call `textureCache.getOrLoad(...)` and models call `renderGraph.preloadModelOnGlThread(task.assetId, File(task.localPath))` verified by `renderGraph.isModelLoaded(task.assetId)`.
   - `FilterRepository.onPreloadFrameStepped` (`FilterRepository.kt:464-526`): calls `preloader.activatePreparedPlan(...)` outside `pendingLock`, then checks `stillCurrent`, clears `pendingPlanSelection`, and publishes `RuntimeExecutionSnapshot` atomically to `_activeSnapshot`, `_activeEffect`, and `_selectedFilterId`.
6. **UI Application, SceneEvaluator & RenderGraph**
   - `CameraScreen.kt:529-560` (`LaunchedEffect`) and `717-719` (`AndroidView.update`) push `activeSnapshot` to `glSurfaceView.applyRuntimeSnapshot(...)` and call `cameraController.applyEffectRequirements(effective)`.
   - `XelvicGlSurfaceView.kt:1176-1187` chooses `runtimeSnapshot` (preferring `videoRecorder.pinnedExecutionSnapshot` **only if `effect != null`**), assigns `compositionSurface.activeRuntimeSnapshot` and `activeRuntimeControlState`, and calls `compositionSurface.renderFrame(...)` or `renderFrameMulti(...)`.
   - `BaseCompositionSurface.resolveFrameVisualConfig` (`CompositionSurface.kt:802-830`):
     - **Planned XACA frame:** puts governor in pinned mode (`setXacaPinnedPlanMode(true)`), binds plan to `RuntimePerformanceController`, starts from `TierPolicy.xacaPinnedConfig()`, and applies only certified `plan.runtimeControls` via `RuntimeControlConfigApplier.apply(...)`.
     - **Legacy frame:** disables pinned mode, publishes governor `QualityPlan` (or `TierPolicy.legacyAppliedConfig`).
   - `CompositionSurface.kt:727-790`: creates per-face `AdditionalFaceRuntime` copies, steps `SignalBus` -> `BehaviorRunner` -> `SceneEvaluator.evaluate(..., effectiveTier)`, then invokes `RenderGraph.render(...)`.
   - **Pass 1 Background (`SingleSceneCompositionSurface`, `CompositionSurface.kt:1770-1820`):** allocates/resizes `sceneFbo`, `cameraCopyFbo`, and optional `msaaSceneFbo`; renders OES camera -> `cameraCopyFbo` (`$camera` source for custom passes & facial transfer) -> copies `cameraCopyTex` -> `sceneDrawFbo`.
   - **Passes 2–7 (`RenderGraph.render`):** occluders, camera/pixel ops (`recolor`, `eyeColor`), opaque/transparent 3D meshes (`faceMesh`, `model`, `sprite`, optional 4-layer OIT / MSAA / TAA), GPU `PostRenderer` (`bilateral`, `colorGrade`, `softFocus`, etc.) with `BeautyOcclusionGate` and `BeautyCoverageGate`.
7. **Live Preview, Display-Only Overlay & Video Capture**
   - `SingleSceneCompositionSurface.onAfterRenderGraph` (`CompositionSurface.kt:1877-1990`):
     1. Resolves MSAA (`renderGraph.resolveSceneMsaaIfNeeded()`).
     2. If effect has `overlay` nodes, renders into `overlayFbo` via `renderGraph.renderOverlayOnly(...)` (**omitting `tierConfig` and `governor`** -> A09).
     3. Blits `sceneColorTex` to FBO 0 (display) and alpha-blends `overlayColorTex` on top (never into `sceneFbo`).
     4. If `videoRecorder.state == RECORDING`, feeds `sceneFbo`/`sceneColorTex` + calibrated `sensorTimestampNs` (`FrameClock.elapsedRealtimeNs()` base shared with AAC audio) into `VideoRecorderPipeline.recordGlSceneFboFrame(...)` -> EGL encoder input `Surface` -> `MediaCodec` -> `MediaMuxer`.
8. **Still Photo Capture & Final Media Save**
   - `CameraScreen.kt:429-486` pins `activeSnapshot` and `runtimeControlState` at shutter, reads `previewViewRef?.bitmap` and preview aspect, and calls `cameraController.capturePhoto(...)`.
   - `CameraController.kt:995-1095` freezes `bindGeneration` and `isFront`, runs `ImageCapture.takePicture` on `photoWorkerExecutor`, decodes JPEG via `imageProxyToRawBitmap` (ignoring `image.cropRect`; allocating a blank `ARGB_8888` bitmap if decode returns `null`), and falls back to `previewBitmap` if `takePicture` fails.
   - `StillPipeline.processStillPhoto` (`StillPipeline.kt:220-526`): rotates upright unmirrored, center-crops to `targetAspectRatio`, downsamples for **fresh still inference** (ignoring preview pose; up to 2 faces), mirrors once for front camera, resolves pinned XACA `EffectiveTierConfig` (+ certified `runtimeControlState`), allocates isolated photo-owned `CompiledEffect` & `SceneEvaluator` per face, evaluates deterministic photo policy (`photo.timeSec`, `photo.seed`), and renders via `OffscreenRenderer.renderToPhoto(...)` (dedicated EGL offscreen FBO + `cameraSourceTexId`, or silent CPU fallback on EGL failure).
   - **Save:** `CameraScreen.kt:471-484` saves `result.bitmap` unconditionally via `MediaStoreSaver.saveBitmap` (ignoring `backendUsed`, `facialTransferUnavailable`, and `null` URI save failures). Video manual stop (`CameraScreen.kt:364-391`) rejects `res.errorMessage != null` before `MediaStoreSaver.saveVideo`; **lifecycle auto-stop (`CameraScreen.kt:640-644`) does not check `autoResult.errorMessage`**.
9. **Background / Resume & GL Context Recovery**
   - `CameraLifecycleObserver.kt:80-175` enforces `ON_PAUSE` (stop Choreographer/analysis/preload, keep GL), `ON_STOP` (auto-stop recording, pause preloader — failing pending plan activations — release GL on GL thread via bounded `CountDownLatch` before `super.onPause()`, 45 s idle tracker close), `ON_START`/`ON_RESUME` (resume preloader/textures/analysis, single GL restore via `onSurfaceCreated` -> `RenderGraph.onContextRecreated`), and strict 5-step `dispose()`.
   - `RenderGraph.onContextRecreated` (`RenderGraph.kt:658-695`) increments context generation, re-uploads `TextureCache`, and calls `restoreEffectResourcesOnGlThread(activeEffect, tierMaxTexSize)` which loads **every** asset in `effect.assets.values` (bypassing `SelectivePreloadPlan`).

---

## 3. Verification of Required Audit Domains

### 3.1 Exclusive XACA Execution & Remaining Legacy Dependencies
- **Not exclusive:** Release builds cannot enter XACA at all (`XacaFeatureFlags.kt:19-24`). Debug builds ship 26 legacy packages alongside 1 experimental `xfilter/4` package (`rose_bloom_xaca`) and auto-select legacy `sunflower_forehead` at startup (`FilterRepository.kt:232-235`).
- **Reachable legacy runtime dependencies (production code, excluding tests):**
  - `FilterRepository.kt:286-364`: full synchronous legacy switch + carousel neighbor preload path.
  - `CameraScreen.kt:532-550`: legacy snapshot synthesis (`legacy_preview_synthesized`).
  - `CompositionSurface.kt:735, 821-829, 1637`: governor `QualityPlan` / `TierPolicy.legacyAppliedConfig` / `setLegacyActiveTier` / `legacyResolvedConfig`.
  - `PerformanceGovernor.kt:765-797`: writes `effect.activeTier` when `!isXacaPinnedPlanMode`.
  - `RenderGraph.kt:1791`: `resolveFrameTier` fallback -> `TierPolicy.legacyAppliedConfig` (actively hit by `renderOverlayOnly` at `CompositionSurface.kt:1891-1897` even on XACA frames!).
  - `StillPipeline.kt:427, 440, 609`, `OffscreenRenderer.kt:846, 1036, 1114`: legacy tier config fallbacks when `tierConfig == null` or non-XACA.
  - `PostRenderer.kt:2676, 2722`, `RecolorPass.kt:905, 1180`, `SceneEvaluator.kt:161`: legacy override fallbacks when `tierConfig == null`.
  - `CameraScreen.kt:272-282`: `warmupResourceReady` queries legacy `PackagePreloader.isWarmupReady` (`stageHistory`), which XACA never populates.
  - `app/src/main/java/com/example/legacy/StickerRenderer.kt` & `app/src/main/java/com/example/engine/pkg/LegacyAdapters.kt`: `LegacyAdapters` is reachable for compiling schema-less / pre-v3 bundled filters; `StickerRenderer` is isolated legacy code.

### 3.2 GPU Resource Identity, Ownership & Lifecycle
- **Textures (`TextureCache.kt:126-195`):** Keyed by `"$assetPath@$maxSize"` (or `"$assetPath@LUT"`) plus `contextGeneration` check. Because `assetPath` is an absolute filesystem path inside `filesDir/filters/<packageId>/...`, cross-package texture collisions are avoided, and `invalidateAssets(assetPaths)` queues deletions via `GlResourceOwner.queueDeleteTexture`. Bounded by `maxEntries = 32` and `maxTotalBytes = 32 MB` LRU.
- **GLB Models (`RenderGraph.kt:207-208, 715-757, 1978-1992, 2972-2986, 3083-3096`):** Keyed solely by **package-local `assetId: String`** + `contextGeneration` across **all four sites** (`preloadModelOnGlThread`, `getOrLoadModelForVelocity`, external `faceMesh` GLB, and `model` draw).
  - Cross-package local ID collision (`"glasses"` / `"flower"` in two packages) causes early return in `preloadModelOnGlThread`, false `true` from `isModelLoaded`, and wrong-model draws.
  - All three lazy draw sites (`RenderGraph.kt:1985, 2980, 3092`) cache an empty `GlbLoader.GlbModel(emptyList(), ...)` on load failure, permanently poisoning that `assetId` for the context generation and making `isModelLoaded(assetId)` falsely return `true`.
  - `loadedGlbModels` has **no per-package eviction, no LRU bound, no byte accounting, and no invalidation** on plan replacement (unlike `TextureCache.invalidateAssets`); models remain resident until `onContextRecreated`/`onSurfaceDestroyed`/`release`.
  - No resource lease mechanism protects active textures or GLBs from invalidation while a recording or capture snapshot holds them.

### 3.3 Actual Execution-Plan & Variant Enforcement
Grep across the entire `app/src/main/java` tree confirms the exact enforcement boundary of `ExecutionPlan`:
- **`plan.execution` (`Map<String, String>`):** Validated in `ExecutionPlanResolver.kt:73, 117, 351-360`, hashed into `planId` (`578-582`), and checked for non-blank keys in `SelectivePreloadPlan.kt:70`. **Zero renderers, evaluators, pass graphs, or offscreen renderers ever read `plan.execution`.** Selecting a second variant with a different `execution` mapping cannot switch shader/pass/node implementation today.
- **`plan.selectedAssets`:** Used only in `SelectivePreloadPlan.kt:81-86` to build the initial `preparePlanActivation` upload queue. Not enforced by `RenderGraph.restoreEffectResourcesOnGlThread` (`680-695`), `OffscreenRenderer` (`914-916`), or lazy draw lookups (`RenderGraph.kt:2970-3105`).
- **`plan.variantId`:** Used for `PlanCacheIdentity`, diagnostics logs, and telemetry/capture metadata (`StillPipeline.kt:225`, `VideoRecorderPipeline.kt:1029, 1096`). Does not select draw bindings.
- **`plan.runtimeControls`:** **Genuinely enforced** end-to-end via `RuntimePerformanceController` (`RuntimePerformanceController.kt:107, 266`) -> `RuntimeControlConfigApplier.apply(...)` -> `EffectiveTierConfig.passScaleOverrides` in both live/video (`CompositionSurface.kt:817-819`) and still capture (`StillPipeline.kt:417-423`). However, `rose_bloom_xaca` declares no `runtimeControls`.

### 3.4 Tracking Stability & Multi-Face Isolation
- **Multi-face isolation is well-preserved:**
  - `MediaPipeFaceGeometryProvider` + `FaceIdentityTracker` assign stable slots `0..1`.
  - `MultiFaceSignalChain.kt:18-156` gives each face an independent `SignalPipeline` (filters, prediction, lifecycle); slot 1 tombstone fades cleanly without freezing.
  - `CompositionSurface.kt:727-765, 832-845` gives each secondary face its own `CompiledEffect.newRuntimeInstance()` and `SceneEvaluator`.
  - `RenderGraph.kt:215-232` keys `poseStates` by `"${effect.packageId}|$faceIndex|$nodeIndex"`, preventing animation/skinning/TAA velocity cross-talk between faces or nodes sharing a GLB.
  - `StillPipeline.kt:431-477` allocates independent photo-owned `CompiledEffect` and `SceneEvaluator` per detected face (up to 2).
- **Documented scope limits:** Dense optical flow is primary-face-only (`MediaPipeFaceGeometryProvider.kt:3687-3691`) and active only when an effect is loaded (`CameraSession.kt:698-723`). `SignalPipeline.isRegionRigidityEnabled` defaults `false` (`SignalPipeline.kt:66`).

### 3.5 Preview / Photo / Video Appearance & Transformation Consistency
- **Preview ↔ Video:** Share the exact rendered `sceneColorTex` from `SingleSceneCompositionSurface` (`CompositionSurface.kt:1930-1940, 1972-1979`), with display-only `overlay` nodes cleanly isolated on FBO 0 (`1883-1903, 1945-1947`).
- **Preview ↔ Still:** Still intentionally re-renders from `ImageCapture` JPEG with fresh inference and isolated runtimes. Remaining consistency gaps:
  - Temporary pre-BUG-09 revert in `CameraInputSurface.kt:299-302` leaves preview/analysis/still without a single unified viewport transform owner (A07).
  - `CameraController.imageProxyToRawBitmap` (`1090-1095`) ignores `image.cropRect` before `StillPipeline.centerCropWithOffsets` (`252`) applies center crop (A07).
  - Silent EGL->CPU fallback (which drops GPU facial transfer and MSAA), `PreviewView.bitmap` fallback under `SINGLE_SCENE_GL`, blank-bitmap JPEG decode fallback, and unchecked `MediaStoreSaver` return values can silently alter or lose saved output (A08).

### 3.6 Concurrency, Filter Switching, Context Recovery & Workload
- **Activation race (A06):** Two separate `pendingLock` regions around `activatePreparedPlan`, and `PackagePreloader` mutates `activePlanActivation` + invalidates textures before repository staleness verification.
- **Recording state isolation (A05):** Normal pin bypassed (`XelvicGlSurfaceView.kt:1182`); carousel/camera-flip/import UI unlocked during recording; `CameraScreen.kt:550` mutates live tracker requirements while recording; async `startVideoRecorderOnCurrentThread` pins off-main.
- **Switch-path cost & XACA starvation (A10 / A10-B):** Synchronous UI-thread validation/compilation/decode staging in `selectFilter`; count-only 1 upload/frame; GLB parsing on GL thread; and **newly proven starvation defect (A10-B)**: `CameraScreen.kt:272-282` `warmupResourceReady` queries legacy `stageHistory` that XACA plan uploads deliberately never update (`PackagePreloader.kt:498-531`), keeping `governor.isInWarmup` true for 3 s after any XACA activation and causing `XelvicGlSurfaceView.kt:1203` (`warmupPrioritizePkg = activeEffect?.packageId`) to **starve** any subsequent XACA filter's GPU uploads until the warm-up timer expires.
- **Context recovery:** `CameraLifecycleObserver` + `XelvicGlSurfaceView.onStop` bounded latch prevent context-less GL calls, and `RenderGraph.onContextRecreated` rebuilds shaders/textures/models on a new context generation — but restores **all** `effect.assets.values` instead of the active plan's selective closure (A03) and relies on bare `assetId` keys (A02).

### 3.7 Preservation of Existing Category 8 / 9 / 10 Capabilities

| Category | Capability | Current Local Status | Source Evidence |
|---|---|---|---|
| **Cat 8** | R1 `RenderResources` / `PassGraph` / `RtPool` / multi-camera | **Preserved** | `RenderGraph.kt`, `CompositionSurface.kt:1785-1810`, `SelectivePreloadPlan.kt:177-184` |
| **Cat 8** | R2 Display-only overlay excluded from video & still | **Preserved** (minor config bypass -> A09) | `CompositionSurface.kt:1883-1903`, `OffscreenRenderer.kt:832, 926` |
| **Cat 8** | R3/R3.1 MSAA, R4 Depth/Early-Z, R5 TAA, R7 OIT | **Preserved** (in XACA pinned mode `xacaPinnedConfig()` sets `disableMsaa/Taa/Oit = false`, honoring authored settings) | `TierPolicy.kt:65-77`, `CompositionSurface.kt:1633-1643`, `OffscreenRenderer.kt:841-850` |
| **Cat 9** | P0/WS3 Telemetry, `Phase0Telemetry`, `GpuFrameTimer`, `ReplayHarness`, Golden Gates | **Preserved** (plan identity carried on snapshots/telemetry) | `DeviceIntelligence.kt:79-160`, `XelvicGlSurfaceView.kt:345` |
| **Cat 9** | P2 Budgets & `PackageBudgets.validateContent` | **Preserved** (`xfilter/4` enforces declared budgets in `ExecutionPlanResolver`) | `FilterRepository.kt:178-186`, `ExecutionPlanResolver.kt:80-85, 456-507` |
| **Cat 9** | P3 Thermal/memory safety (`SafetyController`, emergency suspend, thermal floor, memory trim) | **Preserved** (decoupled from visual tiers; emergency suspend works in XACA mode) | `SafetyController.kt:1-101`, `XelvicGlSurfaceView.kt:1165-1197` |
| **Cat 9** | P3 BUG-01 Lifecycle & `GlContextGuard` / `GlResourceOwner` | **Preserved** | `CameraLifecycleObserver.kt:1-269`, `XelvicGlSurfaceView.kt:899-937` |
| **Cat 9** | P4 Beauty occlusion/coverage gates, ASTC/mipmaps, FB invalidation, post-scale | **Preserved** (post-scale in XACA gated by certified `runtimeControls`) | `RenderGraph.kt:56, 874`, `TextureCache.kt:225-248`, `RuntimePerformanceController.kt:245-289` |
| **Cat 9** | BUG-09 Camera transform matrix | **Fixed & Unified** (A07 unified `CameraViewportGeometry`; all 10/10 BUG-09 tests passing; physical-device HAL matrix acceptance remains open) | `CameraViewportGeometry.kt`, `CameraInputSurface.kt`, `CameraController.kt`, `StillPipeline.kt` |
| **Cat 9** | WS-7 Switch warm-up prioritization | **Preserved** (A10-B fixed for XACA; legacy WS-7 preserved) | `CameraScreen.kt:279-294`, `XelvicGlSurfaceView.kt:1439-1449`, `PackagePreloader.kt:224-305, 550-715` |
| **Cat 10** | W1 Multi-face live & still parity (up to 2 faces) | **Preserved** | `MultiFaceSignalChain.kt`, `CompositionSurface.kt:727-765`, `StillPipeline.kt:431-489` |
| **Cat 10** | W2 GLB animation capacity, morphs, skinning, per-face `poseStates` isolation | **Preserved** | `RenderGraph.kt:197-232, 3106-3130` |
| **Cat 10** | W4 Facial texture transfer (`cameraCopyTex` / `cameraSourceTexId`, `FacialTransferPolicy`) | **Preserved** (in XACA pinned mode `xacaPinnedConfig()` keeps authored strength; CPU fallback still drops transfer -> A08) | `FacialTransferPolicy.kt:29-69`, `RenderGraph.kt:85-145, 3107-3115`, `OffscreenRenderer.kt:883-885, 932` |
| **Cat 10** | `CaptureScreenRect` sprite capture-screen mapping | **Preserved** | `RenderGraph.kt:91-97, 133-140` |

---

## 4. Prioritized Defect & Reconciliation Summary (A01–A12)

| ID | Classification | Priority | Summary |
|---|---|---|---|
| **A01** | **CONFIRMED** | P0 (Migration Gate) | XACA still debug-only; release clamped off; legacy catalog/default/snapshot synthesis active. |
| **A02** | **FIXED** *(local A02 delivery)* | P0 (Correctness) | Physical-identity `GlbModelCache` across preload, readiness, draw, external `faceMesh`, TAA velocity & context restore; failed/empty loads rejected; lease-safe & in-flight-safe eviction wired. |
| **A03** | **FIXED** *(local A03 delivery)* | P0 (Architecture) | `ExecutionPlanBinder` binds `plan.execution` to concrete node/material/post/pass/asset implementations and trims `CompiledEffect.assets` to the authoritative closure across preload, live, multi-face, video, still & EGL recovery. |
| **A06** | **FIXED** *(local A06 delivery)* | P1 (Concurrency) | Unified `activationTransactionLock` atomic generation validation, preloader commit, pending clearing & snapshot publication; lease-aware post-publish texture & GLB retirement. |
| **A05** | **FIXED** *(local A05 delivery)* | P1 (Concurrency) | Atomic `RecordingSessionPin` (including explicit Normal, control state, camera geometry, GLB+texture leases) captured at start boundary; filter/import/camera-flip locked across `STARTING`/`RECORDING`/`STOPPING`; tracker follows pinned effect; full lease & state cleanup on stop/failure/cancel/auto-stop. |
| **A07** | **FIXED** *(local A07 delivery; physical-device HAL verification required)* | P1 (Geometry) | Unified `CameraViewportGeometry` across OES preview/video, MediaPipe analysis, and still capture; resolved both BUG-09 device-regression root causes (oriented crop swap & `TransformationInfo.isMirroring()`); reconciled JPEG EXIF + `ImageProxy.cropRect` + HAL pre-rotation/pre-crop; all 10/10 `Category9Bug09CameraTransformUnitTest` + 5/5 A07 matrix tests passing. |
| **A08** | **FIXED** *(local A08 delivery)* | P1 (Output Integrity) | Explicit `CaptureOutcome` (`Success`/`NoFaceRetake`/`Failed`); removed blank JPEG fabrication & `SINGLE_SCENE_GL` `PreviewView.bitmap` fallback; XACA CPU fallback gated strictly on full required visual-contract fidelity (no missing assets/facial transfer/GPU-only post/occluder/passes); validated `MediaStoreSaver` writes with pending-entry cleanup & unified manual/auto-stop video finalization. |
| **A10** | **FIXED** *(local A10-B + A10 delivery)* | P1 (Switch Latency) | **A10-B + A10 FIXED:** off-UI/off-GL async preparation (`selectFilterAsync` + dedicated `Xelvic-PlanPrep` executor with generation-aware cancellation across validation, SHA-256 hashing, compile, bind, texture decode & GLB CPU parsing); GLB CPU parse split (`parseCpu` -> `GlbModelCache.stageParsed` -> GL-thread `uploadParsedOnGlThread`); measured time-budgeted GL upload scheduling (`DEFAULT_MAX_UPLOAD_BUDGET_NS = 2 ms` + count cap + `UploadStepMetrics`); A10-B pending XACA upload priority & context-scoped warm-up readiness preserved. |
| **A04** | **CONFIRMED** | P2 (Adaptation) | `FilterRepository` omits `resourceEvidence` when resolving plans; universal-only fallback with no measured cost selection. |
| **A09** | **FIXED** *(local A09 delivery)* | P2 (Config Ownership) | `SingleSceneCompositionSurface` passes the frame's immutable `frameTierConfig` and bound `frameExecutionPlan` into `renderOverlayOnly`; legacy tier fallback eliminated for all XACA overlay rendering while preserving intentional R2 display-only overlay exclusion from photo and video capture. |
| **A11** | **NOT APPLICABLE** | — (Tracked Scope) | Intentional tracking feature/scope state (not a source defect); real tracking A/B accuracy/latency is **DEVICE TEST REQUIRED**. |
| **A12** | **DEVICE TEST REQUIRED** | Release Gate | Real hardware GPU/CPU frame times, encoder fps/bitrate, visual parity, and 10-minute thermal/memory soak unmeasured. |

---

## 5. Detailed Reconciliation of Findings A01–A12

### A01 — XACA Is Not Yet the Sole Production Runtime
- **Classification:** **CONFIRMED**
- **Exact File/Line Evidence:**
  - `app/src/main/java/com/example/engine/capability/XacaRuntime.kt:15-24` (`executionPlanActivationEnabled = BuildConfig.DEBUG`, setter clamps `value && BuildConfig.DEBUG`).
  - `app/src/main/java/com/example/repository/FilterRepository.kt:66-72` (local diff enables `DEBUG_TESTING` only in debug; release stays `PRODUCTION`), `L232-235` (defaults startup to legacy `sunflower_forehead`), `L286-364` (legacy synchronous `switchFilter` + neighbor preload).
  - `app/src/main/java/com/example/ui/CameraScreen.kt:532-550` (synthesizes legacy snapshot when `executionPlan == null`).
  - `app/src/main/java/com/example/engine/render/CompositionSurface.kt:802-830` (dual planned vs. legacy visual config path).
  - `app/src/main/java/com/example/engine/governor/TierPolicy.kt:65-77` (`xacaPinnedConfig()` returns compatibility `EffectiveTierConfig(tierId = "A", ...)`).
  - `app/src/main/assets/filters/`: 26 non-`xfilter/4` packages vs. 1 experimental `xfilter/4` package (`rose_bloom_xaca`).
- **Reachable Root Cause:** Standalone migration has not replaced the feature flag, legacy package corpus, or dual-path runtime wiring.
- **Affected Pipeline Stage:** Repository catalog initialization, filter selection, XACA activation, and frame visual-config resolution.
- **User-Visible Consequence:** Release builds never execute XACA; debug builds default to a legacy filter and silently fall back to legacy tier behavior for 26 of 27 bundled filters.
- **Existing Test Coverage:** `X5XacaDebugActivationDiagnosticsUnitTest.kt` (`debugBuildEnablementIsDebugOnlyAndTogglable`, `debugActivationPathIsReachableAndDiagnosticsRecordPathPlanAndFallbacks`), `X5XacaRuntimeIntegrationUnitTest.kt` (`featureFlagDefaultsOffAndLegacyBehaviourIsPreserved` — explicitly asserts flag-off legacy behavior).
- **Missing Tests & Precise Correction:** Remove the `BuildConfig.DEBUG` clamp once `xfilter/4` migration is ready; unify debug and release on one validated `xfilter/4` activation path; keep Normal plan-free; exclude unmigrated/unsupported packages from the usable catalog; delete legacy snapshot synthesis and mutable tier overrides while preserving `SafetyController`, thermal/memory guards, and `TrackingPolicy`. Add release-mode resolution/activation tests and catalog gating tests.

---

### A02 — GLB Cache Identity Is Asset-Local, Not Resource-Global (Plus Poisoned Empty-Model Caching & Missing Lifecycle Eviction)
- **Classification:** **FIXED** *(delivered on local `XACA` branch; verified via focused JVM/Robolectric tests + `:app:assembleDebug`)*
- **Delivered Implementation:**
  - `app/src/main/java/com/example/engine/render/GlbModelCache.kt`: new GLB GPU cache keyed by physical resource identity `ResourceKey(canonicalPath, byteLength, lastModifiedMs)` + EGL `contextGeneration`. Rejects `null` or empty-mesh (`meshes.isEmpty()`) loads without caching them as usable, drops dead handles without GL deletes on `onContextLost()`, bounds residency (`maxResidentModels = 16`), and blocks eviction while leased (`setLease`/`releaseLease`) or used in the current/previous frame (`frameCounter - 1`), draining pending evictions safely at `beginFrame()` via `GlResourceOwner`.
  - `app/src/main/java/com/example/engine/render/RenderGraph.kt`: replaced bare `assetId` maps (`loadedGlbModels`/`loadedGlbGenerations`) with `modelCache` across `preloadModelOnGlThread`, `isModelResourceLoaded`, `getLoadedModelCount`, `onContextRecreated`, `markSurfaceLost`, `release`, `render` (`modelCache.beginFrame()`), TAA velocity lookup, external `faceMesh` GLB lookup (also passing physical `externalMeshKey` to `faceMesh.configureExternalMesh`), and `model` draw (skipping when `glbModel == null`). Added `modelFilesFor(...)` and `evictModelResources(...)`.
  - `app/src/main/java/com/example/engine/pkg/PackagePreloader.kt`: switched model readiness check in `stepGlUploads` to `preloadModelOnGlThread(...) && renderGraph.isModelResourceLoaded(task.localPath)`; queued retired model paths on supersession/failure/cancellation/replacement commit and drained them on the GL thread in `stepGlUploads` via `renderGraph.evictModelResources(...)` (excluding active/pending paths).
  - `app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt`: holds active-effect and pinned-recording model leases on `renderGraph.modelCache` across live switching and recording start/stop/auto-stop.
  - `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt`: holds a capture model lease around `restoreEffectResourcesOnGlThread` + `renderGraph.render` + `glFinish` (primary + additional faces) released in `finally`.
- **Verification Evidence:**
  - New regression suite `app/src/test/java/com/example/X5A02GlbResourceIdentityUnitTest.kt` (5/5 passed): cross-package same local asset ID isolation, failed/empty model rejection & plan-activation rollback, EGL context loss/recreation reload, lease + in-flight frame eviction protection with `GlResourceOwner` deletion queueing, and A→B→A plan switch retirement & reload.
  - Focused regression run (53/53 passed, `BUILD SUCCESSFUL`) + `:app:assembleDebug` (`BUILD SUCCESSFUL`): `X5A02GlbResourceIdentityUnitTest`, `X4PlanActivationSwitchingUnitTest`, `X5XacaRuntimeIntegrationUnitTest`, `X5XacaDebugActivationDiagnosticsUnitTest`, `Phase5GlbMorphSkinningUnitTest`, `Category10W2PoseIsolationUnitTest`, `Category8R5TaaUnitTest`, `Phase4FaceMeshGeometryUnitTest`, `LifecyclePauseResumeUnitTest`.

---

### A03 — Selective Preload Does Not Constrain Restore, Photo, or Execution Dispatch End-to-End
- **Classification:** **FIXED** *(delivered on local `XACA` branch preserving A02; verified via focused JVM/Robolectric tests, hardcoding check & `:app:assembleDebug`)*
- **Delivered Implementation:**
  - `app/src/main/java/com/example/engine/capability/ExecutionPlanBinder.kt`: authoritative ExecutionPlan binder (`BoundExecutionClosure`, `BoundEffectImplementation`, `ExecutionPlanBindingResult`). Validates every `plan.execution[effectId]` token (single or `+`-compounded) against concrete `CapabilityRegistry`-supported node (`node.*@1`), post (`post.*@1`), recolor/pass (`pixel.recolor@1`, `pass.*@1`), and material (`material.*@1`) implementations with optional `:asset=<assetId>` variant rebindings. Rebinds `CompiledNode` (`modelAssetId`, `spriteAssetId`, `faceMeshExternalAssetId`, `postEffect`, `postAssetId`), `CompiledMaterial` (`template`, `mapAssetId`, pruning unused PBR maps on `unlit@1`/`lambert@1`/`occluder@1`), and `PassGraph` (`PassNode.templateId`, `assetId`). Computes the closure from bound targets using type-specific node asset fields, trims `CompiledEffect.assets` strictly to `closure.requiredAssetIds`, and fails closed before activation on unknown mappings, incompatible node/material/pass targets, undeclared assets, wrong asset types, or `:asset=` targets absent from `plan.selectedAssets`.
  - `app/src/main/java/com/example/engine/scene/CompiledEffect.kt`: carries immutable `executionClosure: BoundExecutionClosure?` (preserved across `newRuntimeInstance()` for multi-face and still-photo runtimes).
  - `app/src/main/java/com/example/engine/capability/SelectivePreloadPlan.kt`: delegates `forExecutionPlan(...)` directly to `ExecutionPlanBinder.bind(...)` (single source of truth).
  - `app/src/main/java/com/example/engine/pkg/PackagePreloader.kt`: `preparePlanActivation(...)` and `preloadSync(..., executionPlan)` bind via `ExecutionPlanBinder.bind(...)` before any staging/GPU upload and store/activate the bound `CompiledEffect`.
  - `app/src/main/java/com/example/engine/render/RenderGraph.kt`: enforces `effect.executionClosure` inside `restoreEffectResourcesOnGlThread(...)` and records bound plan/variant/drawn model/sprite/material template observability per frame (`lastBoundExecutionPlanId`, `lastBoundVariantId`, `lastDrawnModelAssetIds`, `lastDrawnSpriteAssetIds`, `lastDrawnMaterialTemplates`).
  - `app/src/main/java/com/example/engine/render/CompositionSurface.kt`: `resolveBoundEffectForFrame(...)` guarantees both `renderFrame` and `renderFrameMulti` (and therefore live preview, multi-face, and video recording via shared `sceneFbo`) execute the bound closure and fail closed on invalid bindings.
  - `app/src/main/java/com/example/engine/photo/StillPipeline.kt`: defensively binds `pinnedPlan` before instantiating per-face photo-owned `newRuntimeInstance()` copies so `OffscreenRenderer` (restore + render + CPU fallback) never loads unselected assets or diverges from the pinned variant.
- **Verification Evidence:**
  - New regression suite `app/src/test/java/com/example/X5A03ExecutablePlanClosureUnitTest.kt` (4/4 passed): 2-variant (`universal` vs `lite`) differing upload sets & actual draw bindings (`prop_hd`/`pbr@1`/`bilateral` vs `prop_lite`/`unlit@1`/`skinSoften` with pruned `normal_hd`), unselected assets never reloading during EGL context recovery / multi-face instancing / 2-face still photo, fail-closed rejection of unsupported mappings & undeclared/unselected/wrong-type assets before activation, and real `rose_bloom_xaca` binding excluding `preview_thumb`.
  - Updated pre-A03 placeholder `"impl_*"` fixtures and full-asset-table assertions in `app/src/test/resources/xaca/xfilter4_runtime_temporary.json`, `X4PlanActivationSwitchingUnitTest.kt`, `X4SelectivePreloadAndInstallerSafeguardsUnitTest.kt`, and `X5XacaRuntimeIntegrationUnitTest.kt`.
  - Hardcoding check across all A03 production files: **0 package/filter-specific matches**.
  - Focused regression run (all 15 suites passed, `BUILD SUCCESSFUL`) + `:app:assembleDebug` (`BUILD SUCCESSFUL`). *(Note: `StillPipelineStep9UnitTest` tests 2 and 9 remain blocked only by the pre-existing uncommitted deletion of `round_glasses/`, unrelated to A03; the other 7 tests in that class and all 6 tests in `Category9Bug06StillCaptureParityUnitTest` passed.)*

---

### A04 — Capability Evidence Not Supplied to ExecutionPlanResolver
- **Classification:** **CONFIRMED**
- **Exact File/Line Evidence:**
  - `app/src/main/java/com/example/repository/FilterRepository.kt:381-388` (calls `ExecutionPlanResolver.resolve(...)` omitting `resourceEvidence`).
  - `app/src/main/java/com/example/engine/capability/ExecutionPlanResolver.kt:42-49` (defaults `resourceEvidence = emptyList()`), `L175-186` (conservatively picks `universal` when `universalCost == null`).
  - `app/src/main/java/com/example/engine/capability/DeviceIntelligence.kt:79-160` (`captureTransient(...)` exists and reads `Phase0Telemetry`, but is only called for telemetry diagnostics at `XelvicGlSurfaceView.kt:345`, never mapped into per-variant `VariantResourceEvidence`).
  - `app/src/main/assets/filters/rose_bloom_xaca/manifest.json:398-415` (only `universal` variant, no certified `runtimeControls`).
- **Reachable Root Cause:** Resolver supports cost-driven variant selection and fail-closed unknown handling, but the repository call site supplies no measured/provenanced `VariantResourceEvidence`.
- **Affected Pipeline Stage:** XACA plan resolution.
- **User-Visible Consequence:** Even if a package ships a certified lower-cost equivalent variant, the production resolver always falls back to `universal` when `universal` is viable; expensive packages without certified `runtimeControls` retain full authored workload.
- **Existing Test Coverage:** `X4ExecutionPlanResolverUnitTest.kt:101, 409` tests cost-based selection with synthetic `VariantResourceEvidence` in unit tests; `X2DeviceCapabilityFoundationUnitTest.kt:192` tests transient capture. **No integration test** connects measured/provenanced variant evidence to `FilterRepository.selectFilter`.
- **Precise Correction:** Feed provenanced per-variant `VariantResourceEvidence` (static census + validated measured device telemetry, keeping unknowns `UNAVAILABLE`) into `ExecutionPlanResolver.resolve(...)`, and author certified equivalent variants / approved `runtimeControls` where needed without weakening required visual contracts.

---

### A05 — Recording Pin Does Not Fully Isolate Recording State (Normal Bypass, Live Mutation & Missing Resource Leases)
- **Classification:** **FIXED** *(delivered on local `XACA` branch preserving A02/A03/A06; verified via focused unit tests, hardcoding check & `:app:assembleDebug`)*
- **Delivered Implementation:**
  - `app/src/main/java/com/example/engine/capture/VideoRecorderPipeline.kt`: added `RecordingSessionPhase` (`IDLE`, `STARTING`, `RECORDING`, `STOPPING`), `PinnedCameraGeometry`, `RecordingSessionPin` (explicit `isExplicitNormal` when `effect == null`), `pinnedSession`, `pinSession(pin)`, and `clearSessionPin()`.
  - `app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt`: added `recordingLifecycleLock`, `recordingPhase`, `activeRecordingPin`, `isRecordingLocked`, `beginRecordingSession(cameraGeometry)` (atomically captures snapshot including explicit Normal, certified `RuntimeControlState`, camera geometry, and GLB + texture leases BEFORE sync or async codec init), `abortStartingRecordingSession(sessionId)`, and `resolveFrameExecutionState()` (strictly honors active recording pin including explicit Normal without ever falling back to mutable `activeRuntimeSnapshot` or `activeEffect`). Updated `startVideoRecording`, `startVideoRecorderOnCurrentThread`, `onVideoRecordingStarted`, `stopVideoRecording`, and `finalizeActiveRecordingOnLifecycleInterruption` (handling lifecycle cancel during `STARTING` as well as `RECORDING`) to release leases and clear pins cleanly in all exit paths.
  - `app/src/main/java/com/example/camera/CameraController.kt`: tracks `recordingPhase` and `isRecordingMutationLocked` across `STARTING`/`RECORDING`/`STOPPING`; blocks `toggleCamera(...)` while locked; pins tracker requirements (`pinTrackerRequirementsForRecording`) to the pinned rendered effect so live `applyEffectRequirements(...)` calls cannot drift tracker outputs during recording, and automatically restores `latestLiveEffectForTracker` on stop, failure, cancellation, or `onRecordingAutoStopped()`. Captures `PinnedCameraGeometry` and calls `view.beginRecordingSession(...)` synchronously on the caller thread before dispatching `recordingInitExecutor`.
  - `app/src/main/java/com/example/repository/FilterRepository.kt`: added `recordingMutationGuard` gating `selectFilter(...)`, `deselectFilter()`, and `installFromUri(...)` to fail closed while recording is active.
  - `app/src/main/java/com/example/ui/CameraScreen.kt`: wired `filterRepository.recordingMutationGuard`, added `isStoppingVideoRecording` and `isRecordingControlsLocked`, disabled/guarded carousel selection, Normal deselection, package import, and camera switch buttons across `STARTING`/`RECORDING`/`STOPPING`, and synchronized `cameraController.onRecordingAutoStopped()` on lifecycle interruption.
- **Verification Evidence:**
  - New regression suite `app/src/test/java/com/example/X5A05RecordingSessionPinUnitTest.kt` (5/5 passed): explicit Normal recording pin never falling back to mutable live filter, filtered recording retaining snapshot/controls/geometry/leased GLB+textures against eviction until stop, async start boundary pin + start-failure & `onStop` lifecycle-cancel lease/pin cleanup, filter/deselect/import/camera-flip lock across recording with clean unlock on end, and tracker requirements following pinned effect and restoring to live state after auto-stop.
  - Hardcoding check across A05 production files: **0 matches**.
  - Focused regression run (77/77 passed across 10 suites: `X5A05RecordingSessionPinUnitTest`, `X5A06ActivationTransactionConcurrencyUnitTest`, `X5A03ExecutablePlanClosureUnitTest`, `X5A02GlbResourceIdentityUnitTest`, `X5XacaRuntimeIntegrationUnitTest`, `X5XacaDebugActivationDiagnosticsUnitTest`, `X5XacaVisualConfigurationOwnershipUnitTest`, `X5XacaRuntimePerformanceControlsUnitTest`, `VideoRecorderPipelineRecordingUnitTest`, `LifecyclePauseResumeUnitTest`) + `:app:assembleDebug` (`BUILD SUCCESSFUL`).

---

### A06 — Plan Activation Check/Commit Race Window & Premature Resource Invalidation
- **Classification:** **FIXED** *(delivered on local `XACA` branch preserving A02/A03; verified via deterministic concurrency tests, hardcoding check & `:app:assembleDebug`)*
- **Delivered Implementation:**
  - `app/src/main/java/com/example/repository/FilterRepository.kt`: unified `pendingLock` and `activeSnapshotLock` into a single `activationTransactionLock` with monotonic `selectionSequence` (strict total lock order `activationTransactionLock -> preloader.activationLock`, never held across disk I/O, compile, decode, or GL uploads). `onPreloadFrameStepped(...)` now executes generation validation, `preloader.commitPreparedPlan(...)`, matching pending-state clearing, and atomic `RuntimeExecutionSnapshot` publication inside ONE critical section; stale preparations finishing after a newer selection/deselection self-cancel without overwriting `pendingPlanSelection`; `deselectFilter()` and legacy switches atomically clear active plan ownership and retire old resources strictly after snapshot publication.
  - `app/src/main/java/com/example/engine/pkg/PackagePreloader.kt`: added `PlanCommitOutcome` + `commitPreparedPlan(...)` (commits readiness/context/generation atomically without premature invalidation), `retirePlanResources(...)` (re-checks active/pending ownership under `activationLock` before retiring textures and queueing GL-thread model evictions), `isGenerationLatest(...)`, `cancelActivationGeneration(...)` (cancels only a specific superseded generation without touching newer ones), and `clearActivePlanForExternalSwitch()`. `stepGlUploads(...)` drains deferred lease-blocked texture invalidations (`textureCache.drainPendingInvalidations()`) alongside GLB model evictions on the GL thread.
  - `app/src/main/java/com/example/engine/render/TextureCache.kt`: added lease-aware invalidation (`setLease`, `releaseLease`, `isLeased`, `hasPendingInvalidation`, `drainPendingInvalidations`) so leased textures (active effect / in-flight recording) are deferred instead of prematurely evicted and drain safely on the GL thread after lease release.
  - `app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt`: holds active-effect and pinned-recording texture leases on `renderGraph.textures` alongside the A02 GLB model leases.
- **Verification Evidence:**
  - New deterministic barrier-driven concurrency suite `app/src/test/java/com/example/X5A06ActivationTransactionConcurrencyUnitTest.kt` (5/5 passed): rapid A→B→C switching with post-prepare barrier, deselection during commit boundary, stale completion during concurrent switch preserving newer pending selection & active resources, post-publish retirement respecting active texture & GLB leases + GL-thread drain on release, and EGL context loss right before commit rolling back cleanly.
  - Hardcoding check across A06 production files: **0 matches**.
  - Focused regression suite + `:app:assembleDebug`: **BUILD SUCCESSFUL** (61/61 passed across 10 suites: `X5A06ActivationTransactionConcurrencyUnitTest`, `X5A03ExecutablePlanClosureUnitTest`, `X5A02GlbResourceIdentityUnitTest`, `X4PlanActivationSwitchingUnitTest`, `X4SelectivePreloadAndInstallerSafeguardsUnitTest`, `X5XacaRuntimeIntegrationUnitTest`, `X5XacaDebugActivationDiagnosticsUnitTest`, `X5XacaVisualConfigurationOwnershipUnitTest`, `X5XacaRuntimePerformanceControlsUnitTest`, `LifecyclePauseResumeUnitTest`; plus 18/19 in `GovernorPreloadStep6UnitTest` where the sole failure is the pre-existing `round_glasses/` deletion).

---

### A07 — Camera and Still Crop/Rotation Ownership Incomplete (Known Pre-BUG-09 Revert Live)
- **Classification:** **FIXED** *(local A07 delivery; physical-device Camera2/HAL acceptance still **DEVICE TEST REQUIRED**)*
- **Root-Cause Investigation of Temporary BUG-09 Revert (`ac45c2d`):**
  1. **Axis-swap bug when `hasCameraTransform == true`:** The previous BUG-09 fix computed `swapDims` from `targetRotationDegrees` instead of the total buffer-to-display orientation swap (CameraX `PreviewTransformation.getRotatedViewportSize()` swaps on `rotationDegrees`, i.e., `hasRot90Or270InRawSt xor is90Or270(targetRotation)`). On portrait phones (`hasCameraTransform=true`, landscape sensor, `rotationDegrees=90/270`, `targetRotation=0`), `swapDims` evaluated `false`, over-zooming the preview.
  2. **Front-camera mirror bug:** The reverted pre-BUG-09 code guessed mirroring from `det2x2(rawSt) > 0` (which misclassified 180° and non-Y-flipped 90° transforms), whereas the previous BUG-09 fix ignored CameraX 1.5.0 `TransformationInfo.isMirroring()` (double-mirroring HALs whose `SurfaceTexture` matrix already carries front-camera horizontal mirror).
- **Delivered Implementation:**
  - `app/src/main/java/com/example/engine/capture/CameraViewportGeometry.kt` (new): single authoritative immutable descriptor (`CameraViewportGeometry`, `NormalizedCropRect`, `FillCenterScale`, `StillCaptureGeometry`, `PixelCropBox`) shared across OES preview/video, MediaPipe analysis, and still capture. Computes exact `orientedCropDimensions` (`hasRot90Or270InRawSt xor is90Or270(targetRot)` when `hasCameraTransform == true`), metadata-driven single-stage mirror (`mirrorH != sourceTransformMirroredH`), single-stage `FILL_CENTER` scaling, and `reconcileStillCaptureGeometry(...)` (reconciling `ImageProxy.cropRect`, `imageInfo.rotationDegrees`, decoded JPEG dimensions, EXIF orientation, HAL pre-rotated JPEGs, and HAL pre-cropped JPEGs without double rotation, double crop, or double mirror).
  - `app/src/main/java/com/example/engine/capture/CameraInputSurface.kt`: added `sourceTransformMirroredH` populated from `transformationInfo.isMirroring()`, replaced the temporary pre-BUG-09 revert in `computeSingleOwnerInputMatrix` with `CameraViewportGeometry.fromInputOptions(options).computeOesInputMatrix(...)`, and exposed `currentViewportGeometry()`.
  - `app/src/main/java/com/example/engine/signal/FacePoseAdapter.kt`: delegated `computeManualFillCenterImageToViewTransform` to `CameraViewportGeometry.computeFillCenterImageToViewTransform(...)`.
  - `app/src/main/java/com/example/camera/CameraController.kt`: wired `ImageAnalysis` to `CameraViewportGeometry.forAnalysisFrame(...)`, and updated `capturePhoto` (`decodeImageProxyWithExif`) to read JPEG EXIF orientation and reconcile `ImageProxy.cropRect` + sensor rotation + decoded dimensions via `CameraViewportGeometry.reconcileStillCaptureGeometry(...)`.
  - `app/src/main/java/com/example/engine/photo/StillPipeline.kt`: added reconciled `sourceCropRect` and `exifOrientation` handling (applying raw-buffer `cropRect` once before upright rotation, using exact lossless 90/180/270 pixel rotation in `prepareUprightUnmirroredBitmap`, and delegating `centerCropWithOffsets` to `CameraViewportGeometry.computeFillCenterPixelCrop`).
  - `app/src/main/java/com/example/engine/capture/VideoRecorderPipeline.kt` & `app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt`: froze `viewportGeometry: CameraViewportGeometry?` inside `PinnedCameraGeometry` at the recording-start boundary.
- **Verification Evidence:**
  - New regression matrix `app/src/test/java/com/example/X5A07UnifiedCameraGeometryUnitTest.kt` (5/5 passed): front/rear x all 4 rotations (0/90/180/270) x full & asymmetric `cropRect` x non-9:16 viewports (1:1, 4:3, 3:4, 20:9, 16:9 landscape) x off-centre landmarks OES/analysis parity; Camera2 HAL `hasCameraTransform` + `isMirroring` across all 4 display rotations; all 5 JPEG EXIF / HAL pre-rotation / pre-crop reconciliation cases; pixel-level marker + off-centre face 2D/3D parity across rotations, front/rear, asymmetric crop & non-9:16 viewports in `StillPipeline`; and video recording pin `CameraViewportGeometry` capture.
  - All **10/10** `Category9Bug09CameraTransformUnitTest` tests now pass with **zero** weakened assertions.
  - Focused regression run: **52/52 passed, 0 failures** (`Category9Bug09CameraTransformUnitTest` 10, `X5A07UnifiedCameraGeometryUnitTest` 5, `Category9Bug06StillCaptureParityUnitTest` 6, `Category10W1StillMultiFaceUnitTest` 5, `Category8R2_2CaptureResolutionUnitTest` 3, `Category8R3_1StillPhotoMsaaUnitTest` 3, `X5A05RecordingSessionPinUnitTest` 5, `X5A06ActivationTransactionConcurrencyUnitTest` 5, `X5A10AsyncPrepAndUploadBudgetUnitTest` 5, `X5A10bSwitchWarmupPriorityUnitTest` 5).
  - Hardcoding check across modified A07 production files: **0 matches**.
  - `:app:assembleDebug --offline --no-daemon`: **BUILD SUCCESSFUL**.
- **Remaining Physical-Device Acceptance Requirements (Unrun — Device Test Required):**
  1. Real CameraX 1.5.0 `TransformationInfo` delivery (`hasCameraTransform`, `isMirroring`, `cropRect`, `rotationDegrees`, `targetRotation`) on physical Android devices (Samsung / Pixel / MediaTek / Qualcomm HALs) across **front & rear** lenses and **0° / 90° / 180° / 270°** device rotations (including `XelvicBug09Xform` log verification).
  2. Live visual framing, aspect ratio, mirror orientation, and off-centre face anchor parity (PNG sprite, 3D GLB, beauty, facial-transfer, and 2-face) across **live OES preview**, **recorded MP4 video**, and **saved JPEG still photos** on non-9:16 phone displays (e.g. 20:9 / 19.5:9 / foldable square).
  3. Vendor JPEG HAL validation confirming `reconcileStillCaptureGeometry` on devices that emit unrotated EXIF-tagged JPEGs, pre-rotated JPEGs, and HAL-cropped `ViewPort` JPEGs without double rotation, double crop, or double mirror.
  4. Rapid front/rear camera switching and orientation change during preview and between captures (verifying zero stale-frame relabeling and immediate re-alignment).

---

### A08 — Silent Still/Video Fallback & Save Policy Can Fabricate or Degrade Output Without Explicit Decision
- **Classification:** **FIXED** *(delivered on local `XACA` branch preserving A02/A03/A05/A06/A07/A10-B/A10; verified via focused failure-injection & capture-integrity tests, hardcoding check & `:app:assembleDebug`)*
- **Delivered Implementation:**
  - `app/src/main/java/com/example/engine/render/PostRenderer.kt`: exposed `PostRenderer.CPU_SUPPORTED_POST_EFFECTS` (`colorGrade`, `blur`, `skinSoften`, `bilateral`, `softFocus`, `warp`, `colorMatrix`, `vignette`, `lut`, `grain`, `sharpen`, explicitly excluding GPU-only `depthFade`).
  - `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt`: added `lastMissingAssetNodeIds` tracking across CPU sprite, `faceMesh`, `model`, and `captureScreenRect` drawers; for contract-backed (`visualContract != null`) XACA effects, missing/undecodable declared sprite, faceMesh, or GLB assets return `-1L` immediately instead of silently drawing placeholder ovals/circles or claiming the node rendered.
  - `app/src/main/java/com/example/engine/photo/StillPipeline.kt`: added `FailureCode` (`JPEG_DECODE_FAILED`, `CAMERA_CAPTURE_FAILED`, `STALE_CAMERA_GENERATION`, `PREVIEW_FALLBACK_UNAVAILABLE`, `INVALID_EXECUTION_PLAN`, `CONTRACT_FIDELITY_VIOLATION`, `RENDER_FAILED`), sealed `CaptureOutcome` (`Success`, `NoFaceRetake`, `Failed`), `PhotoResult.captureFailureReason` / `captureFailureCode` / `isSaveable` / `toCaptureOutcome()`, rejected invalid `ExecutionPlanBinder.bind` plans with `INVALID_EXECUTION_PLAN`, and added `validateXacaCpuFallbackFidelity(...)` permitting XACA `CPU_FALLBACK` only when every required visual-contract effect, asset, pass, and node remains supported and actually rendered (rejecting unavailable facial transfer, GPU-only `depthFade`/custom passes, `occluder` depth masking, missing required assets, or unrendered required nodes with `CONTRACT_FIDELITY_VIOLATION`). Preserved intentional no-face capture policy as `CaptureOutcome.NoFaceRetake`.
  - `app/src/main/java/com/example/camera/CameraController.kt`: removed fabricated blank JPEG fallback in `decodeImageProxyWithExif` (returns `null` on empty/corrupt JPEG); added `jpegDecoderForTest`, `processCapturedImageProxy`, and `capturePhotoOutcome(...)` returning explicit `CaptureOutcome` (forbidding `PreviewView.bitmap` fallback in `SINGLE_SCENE_GL` with `PREVIEW_FALLBACK_UNAVAILABLE`, and never masking `JPEG_DECODE_FAILED`, `STALE_CAMERA_GENERATION`, `INVALID_EXECUTION_PLAN`, or `CONTRACT_FIDELITY_VIOLATION` with preview fallback); kept `capturePhoto(...)` as a compatibility wrapper returning `null` on `Failed`.
  - `app/src/main/java/com/example/util/MediaStoreSaver.kt`: added sealed `SaveResult` (`Saved(uri, bytesWritten)` / `Failed(reason, cause)`), `saveBitmapResult(...)`, `saveVideoResult(...)`, and unified `finalizeAndSaveVideoRecording(context, recordingResult)`. Uses `CountingOutputStream` to validate `bitmap.compress(...) == true && bytesWritten > 0` and exact `bytesCopied == expectedBytes > 0` before clearing `IS_PENDING = 0`, deletes failed pending MediaStore entries (`resolver.delete(uri, null, null)`) or partial legacy files on any I/O or write failure, and rejects errored/empty manual or auto-stopped videos while deleting invalid files before touching MediaStore.
  - `app/src/main/java/com/example/ui/CameraScreen.kt`: unified `handleFinalizedVideoResult(...)` across both manual `stopAndSaveVideoRecording` and `onVideoRecordingAutoStopped`; updated `triggerPhotoCapture(...)` to pass `previewBitmap = null` in `SINGLE_SCENE_GL`, consume `capturePhotoOutcome(...)` (`Success` / `NoFaceRetake` / `Failed`), validate `MediaStoreSaver.saveBitmapResult(...)`, and never save or report success for failed captures or failed MediaStore writes.
- **Verification Evidence:**
  - New failure-injection & capture-integrity suite `app/src/test/java/com/example/X5A08CaptureIntegrityAndSavePolicyUnitTest.kt` (5/5 passed): corrupt/empty JPEG decode failing explicitly without fabricating a blank bitmap; `SINGLE_SCENE_GL` rejecting `PreviewView.bitmap` fallback while `TRANSPARENT_OVERLAY` permits explicit fallback; XACA CPU fallback permitting faithful `sprite + colorGrade` while rejecting `facialTransfer`, GPU-only `depthFade`, and missing required sprite asset with `CONTRACT_FIDELITY_VIOLATION`; intentional no-face policy preserved as `CaptureOutcome.NoFaceRetake`; and `MediaStoreSaver` write verification, failed pending-entry deletion on `openFile` failure, and unified manual/auto-stop video finalization error & empty-file cleanup.
  - Focused regression run: **88/88 passed, 0 failures** across 15 suites (`X5A08CaptureIntegrityAndSavePolicyUnitTest` 5, `X5A07UnifiedCameraGeometryUnitTest` 5, `Category9Bug09CameraTransformUnitTest` 10, `Category9Bug06StillCaptureParityUnitTest` 6, `Category10W1StillMultiFaceUnitTest` 5, `Category10W4VerificationGatesUnitTest` 5, `X5XacaVisualConfigurationOwnershipUnitTest` 9, `X5XacaRuntimePerformanceControlsUnitTest` 8, `X5XacaRuntimeIntegrationUnitTest` 6, `X5A02GlbResourceIdentityUnitTest` 5, `X5A03ExecutablePlanClosureUnitTest` 4, `X5A05RecordingSessionPinUnitTest` 5, `X5A06ActivationTransactionConcurrencyUnitTest` 5, `X5A10AsyncPrepAndUploadBudgetUnitTest` 5, `X5A10bSwitchWarmupPriorityUnitTest` 5); also verified 7/9 in `StillPipelineStep9UnitTest` (the 2 failures are solely the pre-existing uncommitted `round_glasses/` deletion).
  - Hardcoding check across all 6 modified A08 production files: **0 matches**.
  - `:app:assembleDebug --offline --no-daemon`: **BUILD SUCCESSFUL**.

---

### A09 — Display-Only Overlay Path Re-Resolves Visual Config via Legacy Adapter
- **Classification:** **FIXED** *(delivered on local `XACA` branch preserving A02/A03/A05/A06/A07/A08/A10-B/A10; verified via focused config-ownership & overlay parity tests, hardcoding check & `:app:assembleDebug`)*
- **Delivered Implementation:**
  - `app/src/main/java/com/example/engine/render/CompositionSurface.kt`: updated `SingleSceneCompositionSurface.onAfterRenderGraph` (via `renderDisplayOnlyOverlayPass`) to pass the exact immutable frame visual configuration (`tierConfig = frameTierConfig`) and bound plan (`executionPlan = frameExecutionPlan`) into `renderGraph.renderOverlayOnly(...)`, and aligned the live preview CPU diagnostic compositor's `tierMaxTexSize` with `frameTierConfig?.textureMaxSize ?: 1024`. Preserved R2 display-only separation (`separatesOverlayTarget = true`, `renderOverlayNodes = false` on the capture/video `sceneFbo` pass; overlay composited strictly onto display FBO 0).
  - `app/src/main/java/com/example/engine/render/RenderGraph.kt`: extended `renderOverlayOnly(...)` with `executionPlan: ExecutionPlan? = null` enforcing the bound `ExecutionPlanBinder` closure (zero-allocation fast path when already bound; fail-closed on invalid plans). Updated `resolveFrameTier(...)` to eliminate legacy `TierPolicy.legacyAppliedConfig` / mutable `activeTier` fallback whenever an effect is XACA (`executionPlan != null || effect.executionClosure != null || effect.visualContract != null`), resolving immutable `TierPolicy.xacaPinnedConfig()` (+ certified plan `RuntimeControlConfigApplier` state when supplied) while keeping legacy `xfilter/3` fallback intact. Added overlay config/plan/asset observability (`lastSceneOverlayCount`, `lastOverlayOnlyPassCount`, `lastOverlayTierConfig`, `lastOverlayUsedLegacyTierFallback`, `lastOverlayBoundPlanId`, `lastOverlayBoundVariantId`, `lastDrawnOverlayAssetIds`).
- **Verification Evidence:**
  - New regression suite `app/src/test/java/com/example/X5A09OverlayConfigOwnershipUnitTest.kt` (5/5 passed): `SingleSceneCompositionSurface` 1-face and multi-face frames passing exact immutable `frameTierConfig` (with certified `RuntimeControlState`) and bound `frameExecutionPlan` into `renderOverlayOnly`; complete elimination of legacy Tier C `hideNodes`/`activeTier` fallback for XACA even when `tierConfig == null` under governor CRITICAL thermal stress (contrasted with preserved legacy `xfilter/3` behavior); 2-variant (`universal` vs `lite`) bound overlay asset dispatch + fail-closed invalid-plan rejection; and preserved Category 8 R2 display-only overlay exclusion from still photo (`StillPipeline`) and video/capture scene target (`renderOverlayNodes = false`).
  - Focused regression run: **83/83 passed, 0 failures** across 15 suites (`X5A09OverlayConfigOwnershipUnitTest` 5, `Category8R2LiveCaptureOverlayUnitTest` 5, `X5XacaVisualConfigurationOwnershipUnitTest` 9, `X5XacaRuntimePerformanceControlsUnitTest` 8, `X5XacaRuntimeIntegrationUnitTest` 6, `X5A02GlbResourceIdentityUnitTest` 5, `X5A03ExecutablePlanClosureUnitTest` 4, `X5A05RecordingSessionPinUnitTest` 5, `X5A06ActivationTransactionConcurrencyUnitTest` 5, `X5A07UnifiedCameraGeometryUnitTest` 5, `X5A08CaptureIntegrityAndSavePolicyUnitTest` 5, `X5A10AsyncPrepAndUploadBudgetUnitTest` 5, `X5A10bSwitchWarmupPriorityUnitTest` 5, `Category10W1StillMultiFaceUnitTest` 5, `Category9Bug06StillCaptureParityUnitTest` 6).
  - Hardcoding check across modified A09 production files (`RenderGraph.kt`, `CompositionSurface.kt`): **0 matches**.
  - `:app:assembleDebug --offline --no-daemon`: **BUILD SUCCESSFUL**.

---

### A10 — Synchronous Selection-Boundary Preparation, Count-Only GL Upload Budget, and XACA Warm-Up Upload Starvation (Sub-Finding A10-B)
- **Classification:** **FIXED** *(local A10-B + remaining A10 delivery)*
- **A10-B Delivery Record (Completed & Preserved):**
  - `app/src/main/java/com/example/engine/pkg/PackagePreloader.kt`, `app/src/main/java/com/example/ui/CameraScreen.kt`, `app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt`: pending XACA activation uploads strictly preempt old active-filter warm-up and neighbor preload queues, stale generations are discarded/retired, and warm-up readiness is live-context/generation-aware for genuinely ready XACA plans (`syncActivePlanReadinessAfterContextRestore`) while preserving legacy WS-7 warm-up safeguards (`X5A10bSwitchWarmupPriorityUnitTest`, 5 tests).
- **Remaining A10 Delivery Record (Completed & Preserving A02/A03/A05/A06/A10-B):**
  - **GLB CPU Parse / GL Upload Split (`GlbLoader.kt`, `GlbModelCache.kt`, `RenderGraph.kt`):**
    - Split `GlbLoader` into pure CPU `parseCpu(file, isCancelled): ParsedGlb?` (file read, GLB header/chunk validation, JSON parsing, embedded/URI bitmap decoding, accessor/skin/morph extraction, vertex & skin interleaving, cooperative cancellation + bitmap recycling on abort, zero OpenGL calls) and bound-GL-thread `uploadParsedOnGlThread(parsed): GlbModel?` (VAO/VBO/IBO and GL texture uploads only); `load(file)` delegates cleanly through both.
    - Extended `GlbModelCache` with bounded CPU-staged parsed payloads (`stageParsed`, `hasStagedParsed`, `stagedParsedCount`, `discardStaged`, `parsedUploader`, `stagedUploadCount`, `directLoaderCallCount`) keyed by physical `ResourceKey` and recycled on cancellation/context-loss/teardown.
    - Wired `RenderGraph.modelCache` with `parsedUploader = { glbLoader.uploadParsedOnGlThread(it) }` and added thread-safe `parseModelOnCpuThread` / `stageParsedModelFromCpu` / `discardStagedModels` helpers.
  - **Off-UI/Off-GL Async Preparation & Generation-Aware Cancellation (`PackagePreloader.kt`, `FilterRepository.kt`, `CameraScreen.kt`):**
    - Added isolated `planPrepExecutor` (`"Xelvic-PlanPrep"`, separate from carousel-neighbor `ioExecutor`), atomic `reserveActivationGeneration`, `isGenerationCurrent`, and `prepareReservedPlanActivation` running manifest validation, SHA-256 asset hashing, compilation, `ExecutionPlanBinder.bind`, texture decode staging, and GLB CPU parsing + staging with cooperative generation-cancellation checks between every phase and full staged texture + parsed GLB cleanup on cancellation/failure.
    - Added non-blocking `FilterRepository.selectFilterAsync(filterId)` (wired from `CameraScreen.kt` carousel click alongside `glbModelCacheProvider`) preserving A05 recording locks, A06 atomic commit transactions, resource leases, and old-filter continuity while async CPU preparation runs in the background.
  - **Bounded, Measured GL-Thread Upload Scheduling (`PackagePreloader.kt`, `XelvicGlSurfaceView.kt`):**
    - Added `DEFAULT_MAX_UPLOAD_BUDGET_NS = 2_000_000L` (2.0 ms), injectable `nanoTimeProvider`, and `UploadStepMetrics` (`lastUploadStepMetrics`) in `PackagePreloader.stepGlUploads(...)`: guarantees at least 1 upload per frame for forward progress, then stops immediately once elapsed GL upload time reaches `maxUploadBudgetNs`, while preserving A10-B pending XACA priority and legacy WS-7 fallback.
    - Updated `XelvicGlSurfaceView.onDrawFrame` to pass `maxUploadBudgetNs = PackagePreloader.DEFAULT_MAX_UPLOAD_BUDGET_NS` with `maxUploadsPerFrame = if (preloader?.hasPendingActivationUploads() == true) 2 else 1`.
  - **Verification:**
    - Added `app/src/test/java/com/example/X5A10AsyncPrepAndUploadBudgetUnitTest.kt` (5 tests: off-caller-thread async CPU preparation + GL-thread pre-parsed GLB consumption, generation-aware mid-prep cancellation & cleanup, rapid async `A -> B -> C` switching, measured time-budgeted GL upload scheduling preserving forward progress & A10-B priority, and corrupt GLB / SHA-256 failure cleanup preserving active filter & leases).
    - Focused unit tests: **90/90 passed, 0 failures** (`X5A10AsyncPrepAndUploadBudgetUnitTest` 5, `X5A10bSwitchWarmupPriorityUnitTest` 5, `Category9LowEndWs7SwitchWarmupUnitTest` 3, `X5A05RecordingSessionPinUnitTest` 5, `X5A06ActivationTransactionConcurrencyUnitTest` 5, `X5A03ExecutablePlanClosureUnitTest` 4, `X5A02GlbResourceIdentityUnitTest` 5, `X4PlanActivationSwitchingUnitTest` 7, `X5XacaRuntimeIntegrationUnitTest` 6, `X5XacaDebugActivationDiagnosticsUnitTest` 2, `LifecyclePauseResumeUnitTest` 7, `Phase5GlbMorphSkinningUnitTest` 9, `Category10W2AnimationCapacityUnitTest` 10, `Category10W2MorphNormalsUnitTest` 3, `Category10W2JointBindingUnitTest` 5, `Category10W2PoseIsolationUnitTest` 4, `Category10W2CpuParityUnitTest` 5).
    - Hardcoding check on modified A10 production files: **0 matches**.
    - `:app:assembleDebug --offline --no-daemon`: **BUILD SUCCESSFUL**.

---

### A11 — Tracking Feature State & Primary-Only Dense Flow Scope
- **Classification:** **NOT APPLICABLE** *(not a source defect; documented intentional limitation — real-world tracking accuracy, lag, and rigidity A/B evaluation is **DEVICE TEST REQUIRED**)*
- **Exact File/Line Evidence:**
  - `app/src/main/java/com/example/engine/signal/SignalPipeline.kt:48-80` (`isPredictionEnabled = true`, `isRegionRigidityEnabled = false`, `isFlowMotionAdaptationEnabled = true`).
  - `app/src/main/java/com/example/engine/capture/CameraSession.kt:698-723` (`computeDenseFlow = false` when Normal, `true` with active effect; `maxFaces = MultiFaceSupport.MAX_SUPPORTED_FACES` on active effect).
  - `app/src/main/java/com/example/engine/perception/MediaPipeFaceGeometryProvider.kt:3687-3691` (`denseFlow` attached only when `faceIndex == 0 && computeDenseFlowEnabled`).
  - `app/src/main/java/com/example/engine/signal/MultiFaceSignalChain.kt:18-105` (independent per-face `SignalPipeline` instances; slot 1 falls back cleanly to standard raw-input-derivative 1€ filtering without flow).
- **Root Cause / Assessment:** Matches documented design. No contradiction of a runtime invariant exists in source.
- **Affected Pipeline Stage:** MediaPipe perception and SignalPipeline pose filtering.
- **User-Visible Consequence:** Secondary face (slot 1) uses standard 1€ pose filtering without optical-flow motion adaptation; region-rigidity gate remains opt-in (`false`).
- **Existing Test Coverage:** `DenseFlowF2UnitTest.kt`, `FaceRegionRigidityUnitTest.kt`, `RegionRigidityGateIntegrationUnitTest.kt`, `AdaptiveHorizonF8UnitTest.kt`, `PredictionWiringUnitTest.kt`, `Phase6MultiFaceGateUnitTest.kt`, `Category9Bug04RigidAttachmentUnitTest.kt`, `Category9Bug04TrackingLatencyUnitTest.kt`.
- **Precise Next Action:** Treat as a dedicated hardware A/B tracking evaluation (detector age, prediction horizon, rest jitter, fast-motion lag, yaw/pitch/roll/mirror, 2-face loss/reacquire, rigid GLB stability) separate from standalone XACA fixes.

---

### A12 — Real Output Quality, Frame Pacing & Thermal/Memory Workload (Hardware Gate)
- **Classification:** **DEVICE TEST REQUIRED**
- **Exact File/Line Evidence (Preserved Foundations Verified in Source):**
  - `app/src/main/java/com/example/engine/render/CompositionSurface.kt:1930-1940, 1972-1979`: live preview and `VideoRecorderPipeline` share `sceneColorTex`/`sceneFbo` with calibrated `FrameClock.elapsedRealtimeNs()` timestamps.
  - `CompositionSurface.kt:1785-1810`: separate `cameraCopyFbo`/`cameraCopyTex` feeds `$camera` custom passes and Category 10 W4 facial transfer (must only be elided when static pass-usage analysis proves no reader consumes `$camera`).
  - `app/src/main/java/com/example/engine/debug/`: `Phase0Telemetry`, `GpuFrameTimer`, `FramePacingMonitor`, `Category9GoldenGates`, `ReplayHarness` remain intact.
- **Affected Pipeline Stage:** Full end-to-end runtime on physical Android hardware.
- **What Remains Unproven by Source Inspection:** Actual GPU/CPU frame times, `dequeueBuffer` pacing, encoder fps/bitrate, selection-to-first-frame latency, visual parity across preview/photo/video (Normal, natural beauty, `rose_bloom_xaca`, facial-transfer character, 2-face), and 10-minute thermal/memory soak.
- **Existing Test Coverage:** `Category8DeviceGoldenGateUnitTest.kt`, `Category9DeviceGoldenGateUnitTest.kt`, `Category9Phase0InstrumentationUnitTest.kt`, `Category9Phase6ReplayHarnessUnitTest.kt` (JVM/Robolectric gate logic only; no recorded hardware run for current local worktree).
- **Precise Acceptance Protocol:** Run Category 9 evidence capture on target hardware across Normal, beauty, `rose_bloom_xaca`, and facial-transfer filters (front/rear, 0/90/180/270°, 1 & 2 faces, rapid switches, background/resume context recovery, 10-minute soak). Report any unmeasured metric as `NOT RUN`, never `0` or `PASS`.

---

## 6. File-Level Evidence Matrix

| File | Verified Lines | Relevant Findings / Domains |
|---|---|---|
| `app/src/main/java/com/example/engine/capability/XacaRuntime.kt` | L15–24, 57–104 | A01 (debug-only flag clamp), `RuntimeExecutionSnapshot`, `PlanCacheIdentity` |
| `app/src/main/java/com/example/repository/FilterRepository.kt` | L66–72 (dirty), 232–235, 286–364, 381–418, 464–526 | A01, A04, A06, A10 |
| `app/src/main/java/com/example/engine/capability/ExecutionPlanResolver.kt` | L42–49, 73, 175–186, 305–360 | A03, A04, Cat 9 budgets |
| `app/src/main/java/com/example/engine/capability/SelectivePreloadPlan.kt` | L70–86, 177–199 | A03 |
| `app/src/main/java/com/example/engine/pkg/PackagePreloader.kt` | L215–245, 475–561, 611–731, 842–866, 1118–1174 | A02, A03, A05, A06, A10, A10-B |
| `app/src/main/java/com/example/engine/render/RenderGraph.kt` | L207–232, 658–757, 1784–1840, 1978–1992, 2972–2986, 3083–3130 | A02, A03, A09, A10, Cat 8/10 preservation |
| `app/src/main/java/com/example/engine/render/TextureCache.kt` | L126–195, 225–248 | Texture identity/invalidation, Cat 9 ASTC/mipmaps |
| `app/src/main/java/com/example/engine/render/CompositionSurface.kt` | L727–845, 1628–1643, 1770–1820, 1877–1990 | A01, A03, A09, A12, Cat 8/10 preservation |
| `app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt` | L440–475, 899–975, 1165–1235 | A05, A10, A10-B, Cat 9 safety & lifecycle |
| `app/src/main/java/com/example/ui/CameraScreen.kt` | L272–282, 364–391, 429–486, 529–560, 640–644, 688–719, 767, 808–820, 1299–1315 | A01, A05, A08, A10, A10-B |
| `app/src/main/java/com/example/camera/CameraController.kt` | L599–605, 661–710, 854–985, 995–1095 | A05, A07, A08 |
| `app/src/main/java/com/example/engine/capture/CameraInputSurface.kt` | L292–360 | A07 (pre-BUG-09 temporary revert) |
| `app/src/main/java/com/example/engine/capture/CameraSession.kt` | L335–357, 682–723 | A10-B (warm-up trigger), A11 |
| `app/src/main/java/com/example/engine/perception/MediaPipeFaceGeometryProvider.kt` | L3685–3695 | A11 (primary-only dense flow) |
| `app/src/main/java/com/example/engine/signal/SignalPipeline.kt` & `MultiFaceSignalChain.kt` | `SignalPipeline:48-80`, `MultiFaceSignalChain:18-156` | A11, Cat 10 W1 multi-face isolation |
| `app/src/main/java/com/example/engine/photo/StillPipeline.kt` | L220–265, 412–526 | A07, A08, Cat 10 W1 still parity |
| `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt` | L807–935, 1066–1095, 1439–1449 | A03, A08, Cat 8/10 preservation |
| `app/src/main/java/com/example/util/MediaStoreSaver.kt` | L16–90 | A08 (unchecked compress/save integrity) |
| `app/src/main/java/com/example/engine/runtime/RuntimePerformanceController.kt` & `SafetyController.kt` | Full files | A04, Cat 9 safety preservation |
| `app/src/main/java/com/example/engine/governor/TierPolicy.kt` & `FacialTransferPolicy.kt` | `TierPolicy:65-115`, `FacialTransferPolicy:29-69` | A01, A09, Cat 10 W4 preservation |
| `app/src/main/assets/filters/rose_bloom_xaca/manifest.json` | L1–416 (untracked) | Local `xfilter/4` experimental package |

---

## 7. Recommended Closure Order (Minimal Fix Scopes)

1. **A02 + A03 (Resource Identity & Executable Plan Closure):** Physical GLB resource keys + reject empty cached models + GLB memory/eviction accounting + plan-scoped executable closure enforced across preload, context restore, `OffscreenRenderer`, and draw/variant dispatch.
2. **A06 + A05 (Transaction Boundaries & Recording Isolation):** Single atomic activation commit/publish boundary with post-commit resource retirement; explicit `RecordingPin` (including Normal) captured synchronously at record start, UI/lens/tracker locks, and GPU resource leases.
3. **A10 + A10-B (Switch Responsiveness & XACA Upload Starvation):** Fix A10-B immediately (prioritize pending XACA plan uploads over warm-up/neighbors; update `warmupResourceReady` for XACA plans); move CPU validation/decode/GLB parse off UI/GL threads with time-bounded GL upload work.
4. **A07 + A08 + A09 (Capture Geometry, Output Integrity & Overlay Ownership):** Propagate `frameTierConfig` to `renderOverlayOnly` (A09); close capture outcome/fallback/save gates and auto-stop error check (A08); establish single shared viewport transform descriptor and resolve BUG-09 matrix with device verification (A07).
5. **A01 + A04 (Standalone XACA Cutover & Evidence-Driven Selection):** Wire provenanced `VariantResourceEvidence` into `ExecutionPlanResolver` (A04), migrate/gate the usable catalog to `xfilter/4`, remove the debug-only clamp and legacy dual runtime path (A01) while keeping all Cat 8/9/10 safety and rendering foundations intact.
6. **A11 + A12 (Dedicated Tracking A/B & Integrated Device Acceptance):** Execute controlled hardware benchmarks and 10-minute soak before production sign-off.
