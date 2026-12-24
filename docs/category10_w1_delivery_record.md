# Xelvic Category 10 — W1 Delivery Record (P-W1.0 + P-W1.1 + P-W1.2)

- **Date:** 2026-12-24
- **Scope:** `docs/category10_w1_multiface_photo_plan.md` **P-W1.0**, **P-W1.1** and **P-W1.2**.
- **Status:** W1 delivered and focused headless checks green. No device run, no full JVM suite, no
  renderer-architecture change (reuses the existing `RenderGraph.render(additionalInstances=...)`
  path).
- **Plan safeguards addressed in the plan document before implementation:**
  1. **Photo/live runtime isolation** — still evaluation/render must use photo-owned
     `effect.newRuntimeInstance()` copies for primary and additional faces; the live preview
     `CompiledEffect` is never reset or mutated on the photo worker.
  2. **Unique face indices after filtering** — invalid detections are dropped and survivors are
     re-indexed compactly `0..n-1` in detection order.
  3. **Stage-wise CPU rendering order** — CPU fallback draws stage-major, face-minor matching
     `RenderGraph` (camera-pixel → opaque → transparent, per face), then post once.
  4. **Primary-only landmark-driven post limitation** — recorded explicitly: post runs once and
     landmark-driven post follows the primary face, matching existing live behaviour; per-face
     landmark post is out of W1.

## Delivered P-W1.0

| Change | File |
|---|---|
| Additive `detectStillImageFaces(...)` with a default that calls `detectStillImage(...)` exactly once and returns a one-element list — every existing provider and test fake stays single-face | `app/src/main/java/com/example/engine/perception/FaceGeometryProvider.kt:108-121` |
| Still landmarker created with `setNumFaces(MultiFaceSupport.MAX_SUPPORTED_FACES)` (two-face cap, same policy as live) | `app/src/main/java/com/example/engine/perception/MediaPipeFaceGeometryProvider.kt:2156` |
| `detectStillImageFaces` returns up to the cap in detection order with unique `faceIndex`, per-face pose matrix (`facialTransformationMatrixes()[i]`) and blendshapes (`faceBlendshapes()[i]`); `detectStillImage` remains a slot-0 wrapper | `MediaPipeFaceGeometryProvider.kt:2170-2305` |

## Delivered P-W1.1

| Change | File |
|---|---|
| `processStillPhoto` accepts additive `stillInferenceOverrideMulti` (precedence: multi override → single override wrapped as one element → `faceProvider.detectStillImageFaces` → no-face); validates each snapshot with the single `isValidStillSnapshot` rule, drops invalid poses, caps at `MultiFaceSupport.MAX_SUPPORTED_FACES`, then assigns compact unique `faceIndex` `0..n-1` in detection order | `app/src/main/java/com/example/engine/photo/StillPipeline.kt` |
| `buildAuthoritativePhotoFaceState(..., faceIndex)` builds one authoritative state per valid face with the same `DownsampleTransform`, crop/aspect/FOV and single-stage mirror | `StillPipeline.kt` |
| Photo evaluation runs on **photo-owned runtime copies** (`effect.newRuntimeInstance()`) with `activeTier` set from the one resolved tier and an independent `createPhotoEvaluator`/`AnchorResolver` per face; the caller's live `CompiledEffect` is never reset or evaluated on the photo worker | `StillPipeline.kt` |
| Additive `PhotoResult.additionalFaceStates` / `additionalSettledPhotoReports` defaults; `freshFaceState` and `settledPhotoReport` stay primary | `StillPipeline.kt` |
| `renderStillPhoto` stays the single-face compatibility entry; rendering still receives only the primary photo-owned runtime (P-W1.2 pending) | `StillPipeline.kt` |

**Focused test change:** `StillPipelineStep9UnitTest.test3` now asserts the live preview trigger stays
armed while the photo report shows triggers disarmed, matching photo/live isolation (previously it
asserted the live effect was mutated by the photo run).

## Delivered P-W1.2

| Change | File |
|---|---|
| `renderToPhoto` / `renderCpuFallback` accept additive `additionalInstances: List<FaceRenderInstance> = emptyList()`; visible instances only, capped at `MAX_SUPPORTED_FACES - 1` (primary is slot 0) | `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt` |
| **EGL path:** `renderViaEglOffscreen` restores resources for each instance and forwards `additionalInstances` to `renderGraph.render(...)` (existing per-face camera-pixel/occluder/opaque/transparent stages, post once, overlay excluded, `allowTemporalFrame=false`); `renderedNodeCount` includes additional instances | `OffscreenRenderer.kt` |
| **CPU fallback:** stage-major, face-minor order matching `RenderGraph` — camera-pixel (all faces) → opaque (all faces) → transparent (all faces), per-face sorting inside each stage, standalone custom recolor per face, then post once with the primary face state; shared projection from the first visible face; overlay excluded on still capture; a visible additional face draws even when the primary is invisible | `OffscreenRenderer.kt` |
| `StillPipeline` forwards `additionalInstances` built from the per-face photo-owned runtime/evaluator (P-W1.1) to `renderToPhoto` | `app/src/main/java/com/example/engine/photo/StillPipeline.kt` |
| Focused tests: `Category10W1MultiFaceRenderUnitTest` (new, 5) — both faces drawn/counted, cap 2 + invisible skip, visible-additional with invisible primary, StillPipeline forwarding, single-face CPU output unchanged | `app/src/test/java/com/example/Category10W1MultiFaceRenderUnitTest.kt` |

## Verification performed (focused, headless)

| Check | Result |
|---|---|
| Gradle `Category10W1MultiFaceRenderUnitTest` (new, P-W1.2) | **5/5 passed** |
| Gradle `Category10W1StillMultiFaceUnitTest` (P-W1.1) | **5/5 passed** |
| Gradle `Category10W1StillProviderContractUnitTest` (P-W1.0) | **2/2 passed** |
| Gradle `StillPipelineStep9UnitTest` | **9/9 passed** |
| Gradle `Category9Bug06StillCaptureParityUnitTest` | **6/6 passed** |
| Gradle `PostProcessingStep10UnitTest` | **7/7 passed** |
| Gradle `GovernorPreloadStep6UnitTest` | **19/19 passed** |
| Gradle `Category8R2LiveCaptureOverlayUnitTest` | **5/5 passed** |
| Gradle `Category8R1_3cAdditionalFacePrepassUnitTest` | **2/2 passed** |
| Gradle `Phase6MultiFaceGateUnitTest` | **8/8 passed** |
| `python tools/check_hardcoding.py` | **PASSED** |
| Full Gradle suite / device runs | **Not run in this pass** |

## Not claimed

EGL multi-face still output is verified headlessly (forwarding/cap/stage flags) but **not on a
device**; the recorded limitation that landmark-driven post follows the primary face only remains;
no device or performance claim is made.
