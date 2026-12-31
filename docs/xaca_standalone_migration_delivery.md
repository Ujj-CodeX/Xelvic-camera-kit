# XACA Standalone Migration (A01) — Final Verification Delivery

- **Branch:** `XACA` (uncommitted working tree; no commit or push performed)
- **Date:** 2026-12-30
- **Scope:** Final verification of A01 (standalone XACA migration). No A04 rework, no unrelated changes,
  no hardware/device run.

## 1. Resumed-session fixes (21 failures → 0)

The implementation and test compilation were already complete from the prior session. The remaining
21 JVM failures were resolved as follows:

| Group | Root cause | Resolution |
|---|---|---|
| 17 tests (`Category8R0ContractLockUnitTest` ×2, `GeneralityStep5ConformanceTest` ×5, `Phase0ContractLockUnitTest` ×3, `PostProcessingStep10UnitTest` ×1, `SnapParityAuditFixesUnitTest` ×1, `StillPipelineStep9UnitTest` ×2, `Category9Phase6ReplayHarnessUnitTest` ×2, `ChunkPrimitives2Cf1BeautyUnitTest` ×1) | `round_glasses` legacy assets were absent when the prior run executed (since restored on disk, unchanged and tracked) | Re-ran unchanged; all pass |
| `Category9Phase2BudgetContractUnitTest` ×2 | Old xfilter/3 assumption that removing `budgets` never changes validity/warnings; xfilter/4 now mandates a non-empty typed `budgets` object and experimental variants legitimately emit `xaca.variant.experimental` | Test now applies the exact-equality zero-regression check to xfilter/3 only; for xfilter/4 it asserts the package validates with budgets and fails closed without them with the mandatory-budgets reason. Warning assertion forbids any budget warning and allows only `xaca.variant.experimental:` warnings. Budget validation was not weakened |
| `X5XacaDebugActivationDiagnosticsUnitTest` ×1 | Assertions expected obsolete path names, and the view's planless guard only covered `visualContract != null` effects, so a legacy xfilter/3 planless snapshot activated | Test path assertions reconciled to the actual production strings (`xaca_rejected_non_catalog_package`, `xaca_rejected_missing_plan`). `XelvicGlSurfaceView.applyRuntimeSnapshot` now fails closed on **any** non-null effect without an `ExecutionPlan` (legacy xfilter/3 included), preserving the previous valid snapshot; `fallbackReason=missing_execution_plan` |
| `X5XacaRuntimePerformanceControlsUnitTest` ×1 | Test expected a planless xfilter/4 snapshot to clear control state, but fail-closed rejection preserves the active plan | Test now verifies a rejected planless snapshot preserves the active plan and pinned control state, and explicit Normal (`RuntimeExecutionSnapshot.EMPTY`) clears both |

## 2. Verification results (exact, run once after fixes)

| Check | Command | Result |
|---|---|---|
| Full JVM suite | `gradle :app:testDebugUnitTest --offline` | **BUILD SUCCESSFUL — 1056 tests, 142 classes, 0 failures, 0 errors, 0 skipped** |
| Python tool suite | `python -m unittest discover -s tools -p "test_*.py"` | **OK — 92 tests passed** |
| Hardcoding check | `python tools/check_hardcoding.py` | **PASSED** — zero filter-specific identifiers in engine sources |
| Package validation (all manifests) | `python tools/validate_package.py app/src/main/assets/filters/<each>` | **26/26 valid, 0 failures** |
| XACA contract check | `python tools/xaca_contract_check.py app/src/main/assets/filters/rose_bloom_xaca` | **valid** — 1 warning (`xaca.variant.experimental: variant 'universal'`) |
| Package hygiene | `python tools/package_hygiene.py app/src/main/assets/filters` | **26/26 valid, 23 warnings (`budget.orphanFile` only), 0 failures** |
| Debug build | `gradle :app:assembleDebug --offline` | **BUILD SUCCESSFUL** — `app/build/outputs/apk/debug/app-debug.apk` (148,975,136 bytes) |
| Release compilation | `gradle :app:compileReleaseKotlin --offline` | **BUILD SUCCESSFUL** |

Focused re-runs of all 11 previously failing suites were green before the full-suite run.

## 3. Headless coverage

- `X5A01StandaloneXacaMigrationUnitTest` — exclusive XACA in debug/release (`EXCLUSIVE_XACA_ENABLED == true`, no feature flags, `PlanExecutionMode.PRODUCTION` default); production catalog excludes legacy xfilter/3 and experimental variants and admits certified xfilter/4; no legacy tier fields on compiled effects; Normal works plan-free; planless snapshots fail closed in view, composition surface, render graph and still pipeline.
- `X5XacaDebugActivationDiagnosticsUnitTest` — structured `XacaActivation` diagnostics for legacy rejection, preparing, active, preview and GPU-not-ready rollback transitions.
- `X5XacaRuntimePerformanceControlsUnitTest` — plan-bound runtime control pinning for capture/recording, preservation across rejected planless snapshots, clearing on Normal.
- `Category9Phase2BudgetContractUnitTest` — xfilter/3 zero-regression, xfilter/4 mandatory budgets, budget parsing and warning contract.

## 4. Remaining hardware gates (not executed; no device used)

1. On-device debug and release activation of a certified xfilter/4 package (with engine-approved certification evidence) through `FilterRepository` → `XelvicGlSurfaceView`, confirming preview renders and diagnostics log `xaca_plan_preparing` → `xaca_plan_active` → `xaca_plan_preview`.
2. On-device rejection of legacy xfilter/3 packages and planless snapshots (preview must keep the previous valid output and emit the corresponding diagnostics).
3. On-device Normal camera operation without a plan across preview, still photo and video recording.
4. On-device GPU-readiness rollback path (missing/unready texture cache) preserving the active output.
5. On-device verification that the experimental `rose_bloom_xaca` variant stays out of the production catalog, and that the production catalog remains Normal-only until certified xfilter/4 packages are installed.
6. On-device confirmation of preview/photo/video parity under a bound `ExecutionPlan`, plus performance/thermal/recording evidence for the XACA path (no GPU cost or device performance claims are made from headless runs).

## 5. Rose Bloom local QA admission + live preview aspect correction (2026-12-30)

### 5.1 Rose Bloom local QA admission

- **Root cause:** the standalone catalog runs `PlanExecutionMode.PRODUCTION`, which correctly rejects experimental variants; the bundled `rose_bloom_xaca` declares only an `experimental` `universal` variant, so the carousel had no entries.
- **Change:** `FilterRepository.admitExperimentalPackageForLocalQa(packageId)` explicitly admits a named package by resolving only that package with the existing `PlanExecutionMode.DEBUG_TESTING` experimental-variant gate. The repository's `planResolverOptions.mode` stays `PRODUCTION`; legacy packages, uncertified certified-status packages, and all other packages remain excluded; the method is refused in release builds (`BuildConfig.DEBUG == false`). `MainActivity` invokes admission for `rose_bloom_xaca` only in debug builds.
- No new renderer, carousel path or capability override was added: carousel selection/deselection uses the existing `selectFilterAsync` / `deselectFilter`, `DeviceIntelligence` → `ExecutionPlanResolver` → `SelectivePreload` → `ExecutionPlanBinder` → GPU readiness → atomic activation → `RenderGraph`; preview/photo/video continue consuming the same pinned `ExecutionPlan` snapshot and `RuntimeVisualConfig`. Rose Bloom manifest, assets and authored visual contract were not modified.
- **Added test:** `X5A11RoseBloomLocalQaAdmissionUnitTest` verifies default production catalog stays empty, explicit admission exposes only `rose_bloom_xaca`, resolver mode remains `PRODUCTION`, legacy packages stay excluded, async preparation stages the bound plan, and Normal deselection cancels the pending activation.

### 5.2 Live camera preview stretching

- **Root cause:** in `CameraViewportGeometry.computeOesInputMatrix`, when the HAL camera transform is baked into the raw `SurfaceTexture` matrix (`hasCameraTransform == true`) and CameraX supplies a non-full `cropRect` (ViewPort crop), the crop transform was applied **before** the raw SurfaceTexture matrix. The crop rectangle was therefore applied in upright pre-rotation coordinates instead of the raw buffer pixel domain, cropping the wrong raw axis and producing a non-uniform scale in live preview. Still photos were unaffected because they reconcile JPEG/crop/EXIF separately.
- **Fix:** `computeOesInputMatrix` now composes `rawSurfaceTransform16 * contentAdjust` first and applies the `cropAdjust` transform after it, so `cropRect` maps in raw buffer coordinates. FILL_CENTER scaling, single-stage mirroring, rotation handling and the full-frame path are unchanged. Added a regression assertion in `X5A07UnifiedCameraGeometryUnitTest` (`hasCameraTransformWithNonFullCropMapsCropOnRawBufferAxes`) and updated the BUG-09 asymmetric-crop mental model in `Category9Bug09CameraTransformUnitTest` to the raw-buffer crop domain (single crop/scale/mirror assertions preserved).

### 5.3 Verification (run 2026-12-30, no device used)

| Check | Result |
|---|---|
| Focused JVM suites (18 classes: X5A01–X5A08, X5A10, X5A10b, X5A11, X5XacaDebugActivationDiagnostics, X5XacaRuntimeIntegration, X5XacaRuntimePerformanceControls, Category9Bug09CameraTransform, StillPipelineStep9, ChunkB0PathBAndPassOrder, Category9Phase2BudgetContract) | **BUILD SUCCESSFUL — 113 tests, 0 failures, 0 errors, 0 skipped** |
| Hardcoding check (`python tools/check_hardcoding.py`) | **PASSED** |
| `assembleDebug` | **BUILD SUCCESSFUL** — `app/build/outputs/apk/debug/app-debug.apk` (148,661,304 bytes) |

### 5.4 Remaining device-validation requirements (not claimed as accepted)

1. Launch debug APK from Android Studio and confirm Rose Bloom appears in the carousel; select, switch away/back, and Normal deselection.
2. Confirm Rose Bloom renders all authored effects (7 required effects, textured plumeria GLB accessory, skin/blush/lip/tint/glow) through the XACA pipeline, and confirm `XacaActivation` logs show `xaca_qa_admitted` → `xaca_plan_preparing` → `xaca_plan_active` → `xaca_plan_preview`.
3. Confirm preview/photo/video parity under the pinned plan (framing, mirroring, crop, colors, multi-face behavior, rollback on GPU-not-ready).
4. Confirm live Normal preview natural proportions (FILL_CENTER) on front/rear cameras, portrait/landscape rotations, and on-device `cropRect` values (check `XelvicBug09Xform` diagnostic line), plus still photo and video geometry parity.
5. Confirm release behavior is unchanged: no QA admission, production catalog excludes experimental/legacy packages until certified evidence is supplied.

## 6. Device regressions: filtered video black + lifecycle black screen (2026-12-30)

### 6.1 Root causes identified

**Live preview / recording frame-available loss (`CameraInputSurface`):**
- `SurfaceTextureCameraInputSurface.updateOptions` cleared `pendingAvailableFrames` whenever any geometry field changed. The recording capture-size switch (`sceneRenderWidth/Height` moving from display size to encoder size) and resume layout updates both trigger a viewport change. Clearing the pending signal without consuming it can leave `SurfaceTexture` permanently un-signalled (a queued buffer whose callback was swallowed), so `readFrame()` never calls `updateTexImage()`/`recordFrame()` again; the camera texture freezes/goes black while filter rendering still runs. Fixed: geometry changes clear stale `frameRing` entries only, never an unconsumed frame-available signal.
- `SurfaceTextureCameraInputSurface.attachToGlContext` and the `readFrame` attach/update catch paths set `stAttachedToGl=true` on failure. A reattachment race after `ON_STOP -> ON_START/ON_RESUME` (new `SurfaceTexture`/released context) then permanently marked a dead attachment as live and every `updateTexImage()` failed silently. Fixed: fail closed (`stAttachedToGl=false`, `attachedFlag=false`) and retry attachment on the next frame; `readFrame` returns null until a genuinely attached texture exists.
- `RenderGraph` `POST_NODES` relied on the ambient draw-framebuffer binding captured by `PostRenderer.renderPass`. A node/mask pass leaving another FBO bound could send post output away from the scene target (recording blits the offline scene FBO, not screen FBO 0). Fixed: bind the resolved scene target explicitly before post rendering.
- `VideoRecorderPipeline` encoder blit inherited arbitrary GL state from the filtered pass chain and only checked GL errors after clearing them. Fixed: reset color mask/scissor/blend/depth state, set `GL_READ_BUFFER=COLOR_ATTACHMENT0`, detect/report a blit GL error instead of silently swapping a black frame, and restore the previous viewport (not the capture viewport) after the blit.

**Lifecycle black screen:**
- On resume with `preserveEGLContextOnPause=true`, Android `GLSurfaceView` recreates the EGL surface and, when the view size did not change, invokes `Renderer.onSurfaceChanged(gl, 0, 0)` (its GLThread leaves `w/h=0` when `mSizeChanged` is false). `XelvicGlSurfaceView.onSurfaceChanged` coerced `0→1`, collapsing `viewportWidth/Height` and both surfaces' `surfaceWidth/Height`/renderGraph viewport to **1×1** — a black/1-pixel frame after minimizing and reopening. Fixed: non-positive callbacks preserve the previous valid viewport dimensions; real size callbacks still update normally.
- GL resource restoration after `ON_STOP` only called `PackagePreloader.syncActivePlanReadinessAfterContextRestore` in the still-allocated context-loss branch, never on the post-release restore path (onSurfaceCreated else / lazy renderFrame restore). Fixed: `BaseCompositionSurface` invokes an `onGlResourcesRestored` hook on every genuine restoration, wired by `XelvicGlSurfaceView` to refresh active-plan readiness for the new context generation.

### 6.2 Changes
- `engine/capture/CameraInputSurface.kt`: preserve pending frame availability on geometry updates; fail-closed attach/update retry.
- `engine/render/XelvicGlSurfaceView.kt`: ignore non-positive `onSurfaceChanged` sizes; wire GL restoration readiness hook.
- `engine/render/CompositionSurface.kt`: `onGlResourcesRestored` callback on ensure/context-recreate paths.
- `engine/render/RenderGraph.kt`: explicit scene target bind before `POST_NODES`.
- `engine/capture/VideoRecorderPipeline.kt`: deterministic blit GL state, read buffer, error detection and viewport restoration.
- `app/src/test/java/com/example/X5A12LifecycleAndRecordingFixesUnitTest.kt`: 3 focused regressions (0×0 resume viewport preservation, restoration hook invocation, pending frame signal preservation across geometry update).

No tracker, MediaPipe, governor policy, filter appearance/quality, or A01–A11 contract semantics were modified.

### 6.3 Verification (run 2026-12-30, headless; no device used)

| Check | Result |
|---|---|
| Focused regression suites (lifecycle, recording pin, geometry, capture-resolution, multi-face render, Rose QA, X5A12) | **BUILD SUCCESSFUL** |
| Full JVM suite | **BUILD SUCCESSFUL — 1061 tests across 144 classes, 0 failures, 0 errors, 0 skipped** |
| Hardcoding check (`python tools/check_hardcoding.py`) | **PASSED** |
| `assembleDebug` | **BUILD SUCCESSFUL** — `app/build/outputs/apk/debug/app-debug.apk` (148,661,304 bytes) |

### 6.4 Remaining device-validation requirements (not claimed as accepted)

1. With Rose Bloom active, record video front/rear, face tracked and not tracked: confirm preview stays live, MP4 is non-black, and preview/photo/video framing and filter appearance agree; check logcat for `lastEglFailure` absence.
2. Minimize/reopen (Home -> recents) repeatedly with Normal, Rose Bloom, and during/after recording: confirm large valid preview, no 1×1 collapse, camera frames resume, active plan renders, and no `GL surface/context` errors; verify governor warm-up exits after restore.
3. Rotate/background-cycle and verify photo/video still capture after resume.
4. Confirm no regression to A01–A11 safeguards and no black frame during camera switch / recording start.

