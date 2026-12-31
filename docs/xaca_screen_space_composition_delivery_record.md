# XACA Screen-Space Composition — Delivery Record

Reference Audit: [`docs/xaca_screen_space_composition_audit.md`](./xaca_screen_space_composition_audit.md)

---

## SS-P1: Face-Tracking Dependency Analysis (SS-05) & Scoped Face-Independent Lifecycle (SS-07)

**Status:** Complete (JVM unit tests & `:app:assembleDebug` verified; on-device gates pending)

### Implemented Changes
- **`app/src/main/java/com/example/engine/scene/FaceTrackingDependencyAnalyzer.kt`** *(new)*: Fail-closed transitive analyzer deriving `requiresPose`, `requiresLandmarks`, `requiredLandmarkCount`, `requiresBlendshapes`, `requiresIris`, `requestedBlendshapes`, `nodeFollowsFaceLifecycle`, and `hasFaceIndependentNodes` from nodes, materials, `PassGraph`, `MaskExpr`, `SignalBus`, `BehaviorRunner`, morph/joint bindings, parent chains, and bound `ExecutionPlan` tokens. Any unknown dependency conservatively retains tracking.
- **`app/src/main/java/com/example/engine/scene/CompiledEffect.kt`**: Added `nodeFollowsFaceLifecycle`, `hasFaceIndependentNodes`, `requiresFaceTracking`, `isNodeFaceIndependent(index)`, `effectiveNodeFollowsFaceLifecycle()`, and `effectiveHasFaceIndependentNodes()`.
- **`app/src/main/java/com/example/engine/pkg/Compiler.kt`**: Replaced heuristic `slotMap.keys` and hardcoded `TRACKER_LANDMARK_COUNT` with `FaceTrackingDependencyAnalyzer.analyze(...)`.
- **`app/src/main/java/com/example/engine/capability/ExecutionPlanBinder.kt`**: Re-derives tracking flags and lifecycle masks from the actual bound `ExecutionPlan` closure (`boundNodes`, `boundMaterials`, `boundPassGraph`, `boundCapabilityTokens`).
- **`app/src/main/java/com/example/engine/capture/CameraSession.kt`**: Skips `provider.submit(frame)` (closing `ImageProxy` once), disables `computeDenseFlow` and tracker outputs, resets stale face state, and drops late in-flight snapshots only when `effect != null && !effect.requiresFaceTracking`. Preserves multi-face resumption without tracker restart, normal-camera (`effect == null`) behavior, and pinned recording requirements.
- **`app/src/main/java/com/example/engine/scene/BehaviorRunner.kt`**: Scoped face fade and `!faceState.isVisible` hiding to face-dependent nodes via optional `nodeFollowsFaceLifecycle: BooleanArray? = null` while still honoring `hiddenNodes`.
- **`app/src/main/java/com/example/engine/render/CompositionSurface.kt`**: Scoped `awaitingFreshCameraTracking` across camera switches so pure face-independent and hybrid effects keep rendering face-independent content while face-dependent nodes retain BUG-09 suppression; removed hardcoded `isGlobalPost` override.
- **`app/src/main/java/com/example/engine/render/RenderGraph.kt`**: Aligned no-face entry gating, scene partitioning, and `nonSceneCameras` execution with `effect.isNodeFaceIndependent(i)`.

### Verification Results (SS-P1)
- `:app:assembleDebug`: **PASSED**
- `:app:testDebugUnitTest`: **53 / 53 passed** (0 failures, 0 errors, 0 skipped):
  - `SsP1TrackingAndLifecycleUnitTest`: 7/7
  - `Category9Bug09CameraTransformUnitTest`: 10/10
  - `X5A05RecordingSessionPinUnitTest`: 5/5
  - `X4PlanActivationSwitchingUnitTest`: 7/7
  - `ChunkPrimitives2Cf1BeautyUnitTest`: 11/11
  - `X5A12LifecycleAndRecordingFixesUnitTest`: 3/3
  - `PackagePipelineStep3UnitTest`: 10/10

---

## SS-P2: Unified `ScreenLayoutSolver`, Internal Ownership Model & Stage 7b Capture-Integrated Composition

**Status:** Complete (JVM unit tests & `:app:assembleDebug` verified; on-device gates pending)

### Implemented Changes
- **`app/src/main/java/com/example/engine/scene/CompiledScreenComposition.kt`** *(new)*: Internal screen-space ownership model (`ScreenCompositionTarget.CAPTURE | DISPLAY_ONLY`, `ScreenCompositionStage.PRE_POST | POST_POST | DISPLAY_AFTER_PRESENT`, `ScreenLifecycleScope.ALWAYS | FACE`, `ScreenMirrorPolicy.NEVER | MATCH_CAMERA | ALWAYS`, `ScreenLayoutMode.COVER | CONTAIN | STRETCH | ANCHOR`, `ScreenAnchorPreset`, `ScreenSizeUnits`, `SafeMargins`, `ScreenLayoutSpec`, `CompiledScreenComposition`) with deterministic lowering helpers for legacy `overlay` and `captureScreenRect`.
- **`app/src/main/java/com/example/engine/scene/ScreenLayoutSolver.kt`** *(new)*: Unified, deterministic, GL-free layout solver (`solve` + zero-allocation `solveInto`) supporting `cover` (both authored `canvasAspect` superset of `CaptureScreenRect` and asset-aspect cover), `contain`, `stretch`, 9-preset `anchor` with deterministic size units and intrinsic aspect preservation, safe margins (default 3%/5%, explicit, and merged runtime cutout margins), and explicit mirroring policies (`NEVER`, `MATCH_CAMERA`, `ALWAYS`) plus `flipH`/`flipV`.
- **`app/src/main/java/com/example/engine/scene/CompiledEffect.kt` & `FaceTrackingDependencyAnalyzer.kt` & `Compiler.kt`**:
  - Added optional `screenComposition: CompiledScreenComposition? = null` and `effectiveScreenComposition(materials)` on `CompiledNode`.
  - Lowered legacy `overlay` and `captureScreenRect` nodes into `screenComposition` at compile time without exposing public manifest capabilities.
  - Preserved SS-P1 conservative dependency analysis for `ScreenLifecycleScope.ALWAYS` vs `FACE`.
- **`app/src/main/java/com/example/engine/render/SpriteRenderer.kt`**:
  - Delegated `computeOverlayPlacement` to `ScreenLayoutSolver.solve` for single-source layout math.
  - Added `renderScreenSpace(...)` reusing the existing unit-quad VAO and unlit shader (`materials.programUnlit`) with zero extra render targets, copies, or readbacks.
- **`app/src/main/java/com/example/engine/render/PassGraph.kt` & `RenderGraph.kt` & `CompositionSurface.kt`**:
  - Added Stage 7b (`PassStageKind.CAPTURE_SCREEN_NODES` / `RenderGraph.RenderPass.CAPTURE_SCREEN_NODES`), executing strictly after `POST_NODES` and before `OVERLAY_NODES` directly into the resolved `$scene` FBO (included in Live + `VideoRecorderPipeline`, excluded from display-only overlay target).
  - Kept the exact 9-stage canonical `lastPassOrder` unchanged for legacy packages with zero `POST_POST` capture screen-space nodes.
  - Guaranteed global screen-space nodes (`PRE_POST`, `POST_POST`, `DISPLAY_ONLY`, `captureScreenRect`, `overlay`) render once per frame, never per additional face (`renderNodeStageInstance`, `renderPrepassFace`).
  - Fixed SS-08 intrinsic asset dimension preference (`asset?.width` / `asset?.height` over tier-capped `texEntry`) on overlay and screen-space sprite draws.
  - Preserved `renderOverlayOnly` and `SingleSceneCompositionSurface` display-only ownership for both legacy `overlay` and `DISPLAY_ONLY` screen-space nodes.

### Scope Boundaries Preserved
- No public manifest capability exposure (`compose.screenSpace@1`, `lifecycle.faceIndependent@1` deferred to SS-P3).
- No `StillPipeline` / `OffscreenRenderer` still-capture integration (SS-P3).
- No SS-P4 optimizations (`cameraCopyFbo` removal, `overlayFbo` removal, `RtMemoryBudget` edits, or uniform caching).

### Verification Results (SS-P2)
- `:app:assembleDebug`: **PASSED**
- `:app:testDebugUnitTest`: **45 / 45 passed** (0 failures, 0 errors, 0 skipped):
  - `SsP2ScreenSpaceCompositionUnitTest`: 7/7
  - `SsP1TrackingAndLifecycleUnitTest`: 7/7
  - `Category10CaptureScreenSpriteUnitTest`: 2/2
  - `Category8R0ContractLockUnitTest`: 9/9
  - `Category8R2LiveCaptureOverlayUnitTest`: 5/5
  - `Category8R1_3dPerCameraOverlayUnitTest`: 5/5
  - `Category10W1MultiFaceRenderUnitTest`: 5/5
  - `X5A09OverlayConfigOwnershipUnitTest`: 5/5

---

## SS-P3: Versioned `compose.screenSpace@1`, Still-Capture Parity, Python Validator Parity & SS-10 Alignment

**Status:** Complete (Kotlin unit tests, Python parity tests, 29/29 bundled package validation & `:app:assembleDebug` verified; on-device hardware gates pending)

### Implemented Changes
- **`app/src/main/java/com/example/engine/scene/ScreenSpaceManifestContract.kt`** *(new)*: Strict fail-closed validator & parser for `compose.screenSpace@1` (`space: "screen"`, `composition`, `screenLayout` on `type: "sprite"` in `xfilter/4`) and `lifecycle.faceIndependent@1` (`photo.noFacePolicy: "renderFaceIndependent"`).
- **`app/src/main/java/com/example/engine/pkg/CapabilityRegistry.kt`**: Registered `"compose.screenSpace@1"` and `"lifecycle.faceIndependent@1"`.
- **`app/src/main/java/com/example/engine/pkg/PackageValidator.kt`** & **`XFilter4ContractValidator.kt`**: Enforced `ScreenSpaceManifestContract.validationError` fail-closed across both package validation and standalone `xfilter/4` contract checks.
- **`app/src/main/java/com/example/engine/scene/CompiledEffect.kt`**, **`Compiler.kt`**, **`FaceTrackingDependencyAnalyzer.kt`**, **`ExecutionPlanBinder.kt`**:
  - Added `CompiledPhotoPolicy.noFacePolicy` (`"skipAllAndRetake"` default | `"renderFaceIndependent"`).
  - Parsed `space: "screen"` sprite nodes in `Compiler` while preserving legacy `overlay` and `captureScreenRect` lowering unchanged.
  - Bound `"compose.screenSpace@1"` (and compatibility `"sprite.captureScreen@1"`) in `ExecutionPlanBinder` with `:asset=<assetId>` rebinding and unused-asset closure trimming; fails closed on face-space sprites or non-image assets.
- **`app/src/main/java/com/example/engine/render/SpriteRenderer.kt`** & **`OffscreenRenderer.kt`** & **`StillPipeline.kt`**:
  - Added `SpriteRenderer.applyScreenSpaceToBitmap(...)` sharing `ScreenLayoutSolver` math, intrinsic aspect ratio, explicit mirroring policies, flipbook, particles, and all 7 blend modes with GL.
  - Bound `xfilter/4` `ExecutionPlan` before still face inference; skipped face inference completely (`usedFreshInference = false`, `inferenceBitmapBytes = 0`) when `!boundEffect.requiresFaceTracking`.
  - Supported opt-in `photo.noFacePolicy: "renderFaceIndependent"` while preserving default `NoFaceRetake` behavior.
  - Unified `OffscreenRenderer.renderCpuFallback` to render global `PRE_POST` and `POST_POST` (`CAPTURE_SCREEN_NODES`) capture screen-space sprites once per frame (including multi-face and no-face), exclude `DISPLAY_ONLY` nodes from still capture, and fail closed with `FailureCode.CONTRACT_FIDELITY_VIOLATION` when required capture screen-space assets or GPU-only features are unavailable on CPU fallback.
- **SS-10 Recording & Still Aspect-Ratio Parity**:
  - **`app/src/main/java/com/example/engine/render/CompositionSurface.kt`**: Added `SingleSceneCompositionSurface.computeFillCenterTexMatrix(...)` to present encoder-aligned `sceneColorTex` onto FBO 0 with aspect-preserving `FILL_CENTER` UVs whenever aligned recording aspect differs from display surface aspect by `> 1e-3`.
  - **`app/src/main/java/com/example/camera/CameraController.kt`**: Defaulted `capturePhotoOutcome(targetAspectRatio = null)` to the live `cameraInputSurface.options` viewport aspect ratio (falling back to `9:16` only when unset).
- **Python Validator Parity & Authoring Contract**:
  - **`tools/validate_package.py`**: Added `screen_space_composition_error(manifest)` mirroring Kotlin `ScreenSpaceManifestContract.validationError` 1:1, wired into both `validate_xfilter4_contract` (`xaca_contract_check.py`) and `validate_package`.
  - **`tools/test_screen_space_contract.py`** *(new)*: 7 Python parity tests.
  - **`docs/xaca_screen_space_authoring_contract.md`** *(new)*: Exact normative authoring contract for `compose.screenSpace@1`, `lifecycle.faceIndependent@1`, coexistence rules, `ExecutionPlan` bindings, and CPU fallback fidelity.

### Scope Boundaries Preserved
- No filter-specific code, legacy tier profiles, or weakened validation.
- No SS-P4 GPU optimizations (`cameraCopyFbo` removal, `overlayFbo` removal, `RtMemoryBudget` edits, or uniform caching).

### Verification Results (SS-P3)
- **`:app:assembleDebug`**: **PASSED** (`BUILD SUCCESSFUL`)
- **`:app:testDebugUnitTest`**: **54 / 54 passed** (0 failures, 0 errors, 0 skipped):
  - `SsP3EndToEndScreenSpaceUnitTest`: 7/7
  - `SsP2ScreenSpaceCompositionUnitTest`: 7/7
  - `SsP1TrackingAndLifecycleUnitTest`: 7/7
  - `StillPipelineStep9UnitTest`: 9/9
  - `Category10CaptureScreenSpriteUnitTest`: 2/2
  - `Category8R2LiveCaptureOverlayUnitTest`: 5/5
  - `Category10W1MultiFaceRenderUnitTest`: 5/5
  - `X5A09OverlayConfigOwnershipUnitTest`: 5/5
  - `X4PlanActivationSwitchingUnitTest`: 7/7
- **Python validator & contract parity**:
  - `python -m unittest tools/test_screen_space_contract.py tools/test_xaca_contract.py`: **17 / 17 passed** (`OK`)
  - `python tools/validate_package.py` across all bundled `app/src/main/assets/filters/*`: **29 / 29 valid** (`0` failed)

---

## SS-P4: GPU, Render Target & Budget Efficiency Optimizations (`SS-11` – `SS-14`)

**Status:** Complete (all 14 audit findings `SS-01` – `SS-14` implemented; JVM tests & `:app:assembleDebug` verified; on-device hardware gates pending)

### Implemented Changes
- **SS-11 (Lazy `cameraCopyFbo` & single-pass camera draw)**:
  - **`app/src/main/java/com/example/engine/scene/FaceTrackingDependencyAnalyzer.kt`**, **`CompiledEffect.kt`**, **`Compiler.kt`**, **`ExecutionPlanBinder.kt`**: Computed `requiresCameraCopy` accurately from referenced materials (`facialTransfer`, `faceTransfer@1`, camera-blended `faceTexture@1` with `multiply`/`softLight`/`screen`), custom `PassGraph` `$camera` reads, and referenced `LuminanceKey("$camera")` masks (ignoring unreferenced built-in masks).
  - **`app/src/main/java/com/example/engine/render/CompositionSurface.kt`**: In `SingleSceneCompositionSurface.executePass1Background`, allocate and populate `cameraCopyFbo` only when `effect.effectiveRequiresCameraCopy() == true`. When false (Normal camera, global post, standard sprites/models, non-transfer screen-space composition), release any idle `cameraCopyFbo` and draw the OES camera directly into `sceneDrawFbo` in a single pass (~8.3 MB @ 1080p + 1 fullscreen pass saved).
- **SS-12 (Direct FBO 0 display-only overlay rendering)**:
  - **`app/src/main/java/com/example/engine/render/CompositionSurface.kt`**: In `SingleSceneCompositionSurface.onAfterRenderGraph`, render display-only overlay/screen nodes directly onto FBO 0 immediately after presenting `sceneColorTex` and release any idle `overlayFbo` (~8.3 MB @ 1080p, 1 clear, and 1 fullscreen blend pass saved) while keeping `$scene` / `VideoRecorderPipeline` completely free of display-only pixels.
- **SS-13 (Accurate `RtMemoryBudget` static modeling)**:
  - **`app/src/main/java/com/example/engine/render/RtMemoryBudget.kt`** & **`PackageValidator.kt`**: Stopped budgeting phantom post ping-pong and `$mask:regions` (~8.8 MB @ 1080p) on canonical graphs without post or camera-pixel nodes; added optional `cameraCopyRequested` / `cameraCopyBytes` budgeted iff the manifest actually reads `$camera`.
- **SS-14 (Per-program cached uniform locations)**:
  - **`app/src/main/java/com/example/engine/render/SpriteRenderer.kt`**: Added per-program `UniformLocations` cache with fast single-pointer last-program hit across `render`, `renderOverlay`, and `renderScreenSpace`, invalidated on `init()` and `release()` (GL context recreation).

### Verification Results (SS-P4)
- **`:app:assembleDebug`**: **PASSED** (`BUILD SUCCESSFUL`)
- **`:app:testDebugUnitTest`**: **103 / 103 passed** (0 failures, 0 errors, 0 skipped):
  - `SsP4EfficiencyAndBudgetUnitTest`: 4/4
  - `SsP3EndToEndScreenSpaceUnitTest`: 7/7
  - `SsP2ScreenSpaceCompositionUnitTest`: 7/7
  - `SsP1TrackingAndLifecycleUnitTest`: 7/7
  - `Category9Phase2BudgetContractUnitTest`: 25/25
  - `Category9Phase2RuntimeArbitrationUnitTest`: 30/30
  - `Category9Phase3OwnerTargetsUnitTest`: 8/8
  - `Category8R1_2ResourceBindingUnitTest`: 6/6
  - `Category8R2LiveCaptureOverlayUnitTest`: 5/5
  - `Category9Phase3Bug01LifecycleUnitTest`: 4/4

---

## Outstanding Hardware Gates (SS-P1 – SS-P4)
1. **Live lens-switch parity**: Verify front ↔ rear switching with pure global-post/screen-space, hybrid face + screen-space, and pure face-tracked filters (no blanking of face-independent layers; zero stale face-attachment flash).
2. **Low-end CPU/GPU/thermal verification**: Profile physical Android hardware to confirm:
   - zero MediaPipe `FaceLandmarker` and dense-flow work on pure face-independent preview & stills, plus instant multi-face resumption;
   - zero `cameraCopyFbo` allocation/pass on Normal camera & non-`$camera`-reading filters, with clean restore when switching to `facialTransfer` / `softLight` `faceTexture@1` / `$camera` passes;
   - direct FBO 0 display-only overlay rendering with identical visual output, zero GL errors across context loss/recreation, and strict exclusion from recorded MP4s.
3. **Preview / Video / Still visual parity (EGL + CPU fallback)**: Confirm `prePost` + `post` + `postPost` (`CAPTURE_SCREEN_NODES`) match across live preview, recorded MP4 (`VideoRecorderPipeline`), EGL still capture, and forced CPU fallback, while `displayOnly` nodes stay strictly excluded from Video and Still outputs.
4. **Recording aspect-ratio & orientation parity (SS-10)**: Verify on 20:9 / non-16px-aligned display resolutions during video recording that `sceneColorTex` presentation on FBO 0 shows zero stretch while encoded MP4 and still photos preserve identical framing and mirroring policies (`never` vs `matchCamera`).
5. **Multi-face & bundled filter regression sweep**: Confirm global screen-space layers render once with 2+ faces across preview/video/still and cycle all 29 bundled XACA filter packages on physical Android hardware.
