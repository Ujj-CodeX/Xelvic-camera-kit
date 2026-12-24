# Xelvic Category 10 — W1 (G5) Implementation Plan
## Shared-Effect Multi-Face Still-Photo Parity


- **Date:** 2026-12-24
- **Authoritative scope:** `docs/category10_filter_asset_audit.md` §4 **W1** and gap **G5**; reconciled against the Phase 6 shared-effect multi-face architecture (`docs/phase6_multiface_decision.md`) and the BUG-06 still-photo projection contract.
- **Status:** **Planning only.** No source, test, build or device change was made. No behaviour below is implemented or claimed.
- **Preserved contracts:** single-face photo path byte-identical; `MultiFaceSupport.MAX_SUPPORTED_FACES = 2`; `xfilter/3` schema and `photo` policy (`clips: settle`, `triggers: disarmed`, `timeSec`, `seed`); D4 single plan snapshot; BUG-06 crop/aspect/FOV/single-stage mirror; BUG-04 settled attachment pose; Category 8 R0–R7 still rules (MSAA fallback, no TAA history, capture semantics, overlay excluded); no per-face effect selection; `FaceGeometryProvider.detectStillImage` contract for every existing provider/test fake.

---

## 0. Reconciliation: what exists and what is missing

| Layer | Live path (Phase 6, works) | Still path (today) | Gap |
|---|---|---|---|
| Inference | `MediaPipeFaceGeometryProvider` creates landmarker with `setNumFaces(MultiFaceSupport.MAX_SUPPORTED_FACES)` (`MediaPipeFaceGeometryProvider.kt:1842-1898`), parses every face | Still landmarker created with `.setNumFaces(1)` (`MediaPipeFaceGeometryProvider.kt:2143-2165`); `detectStillImage` reads only `landmarksList[0]`, `facialTransformationMatrixes()[0]`, `faceBlendshapes()[0]` (`:2168-2270`) | Provider returns one snapshot only |
| Provider contract | `setBatchListener` default adapter preserves single-face providers (`FaceGeometryProvider.kt:70-79`) | `detectStillImage` single snapshot (`FaceGeometryProvider.kt:88-107`) | No multi-face still entry point |
| State build | `MultiFaceSignalChain` per-slot pipeline; `CameraSession` per-face states (`CameraSession.kt:226-302`) | `StillPipeline.buildAuthoritativePhotoFaceState` builds one `FaceState` (`StillPipeline.kt:540-625`), `faceIndex` left default 0 | No per-face authoritative states |
| Evaluation | `CompositionSurface.renderFrameMulti` creates per-face `effect.newRuntimeInstance()` + `SceneEvaluator` (`CompositionSurface.kt:632-786`); evaluates each face (`:722-736`) | `evaluateCompiledEffectForPhoto` resets/evals the single effect + photo-local evaluator (`StillPipeline.kt:494-538`) | No per-face runtime/evaluator for extra faces |
| Render | `RenderGraph.render(additionalInstances = ...)` runs camera-pixel/occluders/opaque/transparent per face, post/camera-frame once (`RenderGraph.kt:643-763,1148-1151,1272-1300,1397`) | `OffscreenRenderer.renderToPhoto`/`renderViaEglOffscreen` pass one face (`OffscreenRenderer.kt:738-781,797-920`); CPU fallback draws one face (`:936-1288`) | No additional instances forwarded or drawn on CPU |
| Result | n/a | `PhotoResult.freshFaceState` single (`StillPipeline.kt:140-156`) | No additional states/reports |

**What must not be duplicated:** Phase 6 already provides `CompiledEffect.newRuntimeInstance()` (`CompiledEffect.kt:75-83`), `BehaviorRunner.freshCopy()` (`BehaviorRunner.kt:145-205`), `PropertySlots.freshCopy()` (`PropertySlots.kt:104-110`), `FaceRenderInstance` (`FaceRenderInstance.kt`), `RenderGraph.render(additionalInstances=...)` per-face stages, per-`faceIndex` `RegionMaskPass` smoother (`RegionMaskPass.kt:391-393`), and the `MultiFaceSupport` cap. W1 reuses all of them; no new renderer path.

---

## 1. Scope and invariants

**In scope:** still inference returns up to the existing cap; `StillPipeline` builds one authoritative `FaceState` per face; each additional face gets an independent runtime copy (`newRuntimeInstance()`) and a photo-local `SceneEvaluator`/`AnchorResolver`; `OffscreenRenderer` forwards `FaceRenderInstance`s to `RenderGraph` on the EGL path and draws them in the same stage order on the CPU fallback; additive result fields.

**Invariants (must hold after implementation):**
1. **Single-face identity.** One valid face → no runtime copies allocated, no additional list, the exact same call sequence and output bitmap as today.
2. **Cap.** At most `MultiFaceSupport.MAX_SUPPORTED_FACES = 2` faces total (primary + 1 additional). Extra detections are dropped, not partially rendered.
3. **Per-face state isolation.** Additional faces never share `signalBus`, `behaviorRunner`, `propertySlots`, `SceneEvaluator`, `AnchorResolver` or `SceneEvaluator` damping state with the primary or each other.
4. **One plan, one projection.** All still faces share the single `QualityPlan`/`tierConfig` snapshot and the single photo projection (same crop aspect, FOV, near/far, single-stage front-camera mirror) as live. No per-face tier resolution.
5. **Once-only stages.** Camera frame, base photo, MSAA resolve, post and overlay semantics are unchanged: post runs once (primary face state, same as live), overlay is excluded (R2 capture semantics).
6. **Determinism.** Same synthetic inputs → identical primary bitmap and identical additional-face geometry/masks across repeated runs.
7. **Photo/live runtime isolation.** The `effect` passed by `CameraController` is the live preview `CompiledEffect`; the photo worker must never reset, step, or mutate its `signalBus`, `behaviorRunner`, `propertySlots` or `activeTier` while the GL thread uses it. The still path therefore evaluates and renders on **photo-owned runtime copies** (`effect.newRuntimeInstance()`) for the primary **and** every additional face, sets the resolved tier on those copies only, and passes the photo primary copy to `renderToPhoto`. Static compiled data (nodes, materials, assets, pass graph, anchors, masks) stays shared by reference. `evaluateCompiledEffectForPhoto` is called only on photo-owned copies, never on the caller's live effect.
8. **Unique face indices after filtering.** Invalid detections are dropped before states are built; surviving faces are then re-indexed compactly `0..n-1` in detection order (primary = 0, additional = 1). Raw detection indices are never reused, so a dropped slot cannot leave a gap or duplicate `faceIndex` in `FaceState`/`FaceRenderInstance`/`RegionMaskPass` smoothers. Per-face provider arrays (matrices/blendshapes) are still read by the original detection index before filtering.
9. **Stage-wise CPU order.** The CPU fallback draws **stage-major, face-minor** exactly like `RenderGraph`: camera-pixel passes for the primary then each additional face, opaque nodes for the primary then each additional face, transparent nodes for the primary then each additional face, standalone custom recolor passes per face in the same stage, then post once. It must never finish all stages for one face before starting the next, or later faces would overwrite earlier faces' depth/overlay order.
10. **Primary-only landmark-driven post (documented limitation).** Full-frame post executes once, and landmark-driven post nodes (`post.warp`, skin-mask beauty) follow the primary face state only. This matches the existing live behaviour (`docs/phase6_multiface_decision.md`) and is preserved for preview/photo parity; per-face landmark-driven post is **not** part of W1 and stays a recorded limitation.

---

## 2. Workstreams

### P-W1.0 — Provider contract (additive)

**`perception/FaceGeometryProvider.kt`**
- Add `fun detectStillImageFaces(bitmap, rotationDegrees, isFrontCamera, timestampNs): List<FaceGeometrySnapshot>` whose **default implementation calls `detectStillImage(...)` exactly once and returns `listOf(snapshot)`**. This keeps every existing provider, test fake and call-count assertion unchanged.
- Keep `detectStillImage` unchanged and documented as the single-face entry point.

**`perception/MediaPipeFaceGeometryProvider.kt`**
- Still landmarker `.setNumFaces(MultiFaceSupport.MAX_SUPPORTED_FACES)` (`:2156`) — matches the live landmarker's engine-maximum policy; only one still landmarker is created and reused (`stillLock`).
- Implement `detectStillImageFaces`:
  - Iterate `result.faceLandmarks()` up to `MultiFaceSupport.effectiveMaxFaces(...)` (2); skip empty entries.
  - For each index `i`, build landmarks, pose matrix via `calibratePoseMatrix` using `facialTransformationMatrixes()[i]` when present, and blendshapes from `faceBlendshapes()[i]` when present.
  - Assign `faceIndex = i` (detection order; `landmarksList[0]` stays primary slot 0, preserving single-face selection).
  - `imageWidth/Height`, `rotationDegrees`, `isFrontCamera`, `projectionParams = stillProjParams` identical for every face.
  - Empty/error path returns the existing no-face snapshot shape as a one-element list (or empty list); the no-face policy in `StillPipeline` stays authoritative.
- `detectStillImage` becomes a thin wrapper returning `detectStillImageFaces(...).firstOrNull() ?: noFace(...)` so any direct caller keeps the exact old result (slot 0).

**Acceptance:** a provider overriding only `detectStillImage` is still invoked once; `StillPipelineStep9UnitTest` count assertions unchanged; `detectStillImageFaces` returns ≤2 snapshots with distinct `faceIndex` and per-face pose/blendshapes.

### P-W1.1 — `StillPipeline` per-face states and evaluation

**`photo/StillPipeline.kt`**
- Add an optional multi-face inference override at the end of `processStillPhoto` parameters:
  `stillInferenceOverrideMulti: ((Bitmap, Int, Boolean, Long) -> List<FaceGeometrySnapshot>)? = null`.
  Precedence: `stillInferenceOverrideMulti` → `stillInferenceOverride` (wrapped as one-element list, unchanged semantics) → `faceProvider.detectStillImageFaces(...)` → no-face.
- Validate each snapshot with the existing `hasValidPose` rule (finite pose + `PoseDecomposer.isValidPoseMatrix`); drop invalid entries; keep detection order. After filtering, **re-index survivors compactly** (`faceIndex = 0` for the primary, `1` for the next valid face) so a dropped detection never leaves a gap or duplicate index; pass the compact index into `buildAuthoritativePhotoFaceState`.
- Build authoritative states:
  - Primary = first valid snapshot via the existing `buildAuthoritativePhotoFaceState(...)` (add `faceIndex` parameter defaulting to 0; output for slot 0 identical).
  - Additional = next valid snapshots up to `MAX_SUPPORTED_FACES - 1`, each through the same `buildAuthoritativePhotoFaceState` with its own snapshot and compact `faceIndex`, same `DownsampleTransform`, same `captureTimestampNs`.
- Evaluate on **photo-owned runtime copies** (photo/live isolation):
  - Primary: `photoPrimaryEffect = effect.newRuntimeInstance()`, set `photoPrimaryEffect.activeTier` from the resolved tier, `createPhotoEvaluator(photoPrimaryEffect)`, and `evaluateCompiledEffectForPhoto(photoPrimaryEffect, primaryState, photoEvaluator, governor, tierConfig)`.
  - Additional: for each additional state, `runtimeEffect = effect.newRuntimeInstance()`, set `runtimeEffect.activeTier = effectiveTier.tierId`, create its own `createPhotoEvaluator(runtimeEffect)`, and call `evaluateCompiledEffectForPhoto(runtimeEffect, state, evaluator, governor, tierConfig)` — passing the same `tierConfig` so D4 holds.
  - The caller's live `effect` is never reset or evaluated on the photo worker; `evaluateCompiledEffectForPhoto` is called only on the fresh copies. Never call it twice on the same `CompiledEffect`.
- Render: build `additionalInstances: List<FaceRenderInstance>` (empty for single face) from `(runtimeEffect, state, evaluator)` and pass the photo primary copy plus `additionalInstances` to `offscreenRenderer.renderToPhoto(...)`. The live `effect` must not be passed to the renderer for the photo path.
- Result: add additive defaults at the end of `PhotoResult`:
  - `additionalFaceStates: List<FaceState> = emptyList()`
  - `additionalSettledPhotoReports: List<BehaviorRunner.PhotoEvaluationReport> = emptyList()`
  `freshFaceState` stays the primary state; `faceDetected` is true when ≥1 valid face; `settledPhotoReport` stays primary.
- `renderStillPhoto` (legacy compatibility entry) stays single-face; documented as such. `CameraController` needs no change (additive fields).

**Acceptance:** one face → `additionalFaceStates.isEmpty()`, same evaluation order and result as before; two faces → two states with correct per-face translation/landmarks/blendshapes/faceWidth/projection, independent `propertySlots` and behavior state; three detections → exactly two states; primary evaluation result unaffected by additional faces.

### P-W1.2 — `OffscreenRenderer` multi-instance rendering

**`photo/OffscreenRenderer.kt`**
- Add `additionalInstances: List<FaceRenderInstance> = emptyList()` at the end of `renderToPhoto`, forwarded to `renderViaEglOffscreen` and `renderCpuFallback`. Existing call sites and positional arguments stay valid.
- **EGL path:** pass `additionalInstances` to `renderGraph.render(...)` (`:857-875`). `RenderGraph` already draws camera-pixel nodes, occluders, opaque and transparent nodes per instance and camera-frame/post once; do not modify `RenderGraph`. Keep `allowTemporalFrame = false`, MSAA resolve, capture semantics and overlay exclusion unchanged.
  - Guard: only pass instances with `faceState.isVisible && faceState.fadeWeight >= 0.001f`, capped to `MAX_SUPPORTED_FACES - 1`; an empty list takes the exact current code path.
  - `countVisibleRenderNodes` counts the primary plus each additional instance's visible nodes (same rule, per instance's own effect/evaluator).
- **CPU fallback:** keep the existing stage order, but iterate **stage-major, face-minor** to match `RenderGraph`: for each stage (camera-pixel nodes → opaque nodes → transparent nodes, with standalone custom recolor passes in the camera-pixel stage), draw the primary face first, then each additional instance in order. Factor the per-stage draw into private helpers (`drawCpuCameraPixelNodes`, `drawCpuOpaqueNodes`, `drawCpuTransparentNodes` or one helper taking the stage) so no stage is run to completion for one face before the next face enters that stage.
  - Sorting stays per face inside its stage (primary sorted, then additional sorted), matching `RenderGraph`'s per-instance stage blocks.
  - The shared `nodeMvp`/`viewProjMatrix` scratch is reused sequentially; `lastPhotoFrameContext` is set once.
  - Keep post (`applyPostNodesToBitmap`) and its single application after all faces, with the primary `faceState` (matches live: post runs once, landmark-driven post follows the first visible face — recorded limitation, not fixed in W1).
  - Keep `if (!faceState.isVisible ...) return` behavior: skip the whole scene only if the primary and every additional face is invisible; a visible additional face with an invisible primary should still draw (mirrors `RenderGraph`'s `anyFaceTracked`); do not alter the primary-only branch output.
  - `renderOverlayNodes = false` for still capture stays; overlay list remains skipped.
  - `viewProjMatrix` is computed once from the primary visible state (all still faces share projection parameters and `isFrontCamera`); assert/assume equal `ProjectionParams` across faces. No per-face projection matrix is introduced (live uses one shared matrix too, `RenderGraph.kt:760-793`).
  - The shared `renderGraph.faceMesh` / `renderGraph.recolor` scratch is used sequentially per face, as on live; no concurrent access on the photo worker.

**Acceptance:** single-face CPU and EGL output byte-identical to current; two faces draw both instances in the same stage order as live; `renderedNodeCount` reflects both; post applied once; no overlay in photo; no new GL resources.

---

## 3. Pitfalls to avoid (pipeline safety checklist)

| Risk | Guard |
|---|---|
| Second face overwrites primary's slots/behaviors/signals | Mandatory `effect.newRuntimeInstance()` per additional face; never reuse the primary `CompiledEffect` |
| Additional evaluation resets primary effect | `evaluateCompiledEffectForPhoto` receives the runtime copy only; primary evaluated once, first |
| Tier drift between faces | One `tierConfig`/`effectiveTier` snapshot; runtime copies' `activeTier` set from it; no `resolveEffectiveTier` per face |
| Shared `SceneEvaluator`/`AnchorResolver` scratch or damping | `createPhotoEvaluator(runtimeEffect)` per face (own `AnchorResolver` + damping state) |
| Double post/overlay/camera-frame | Post and camera-frame remain once; overlay excluded on still |
| Mirror/projection applied twice | Single shared photo projection; per-face states carry the same `projectionParams`; no new mirror |
| Existing fakes/providers break | `detectStillImageFaces` default delegates once to `detectStillImage`; `stillInferenceOverride` wrapped as one-element list |
| `PhotoResult`/`renderToPhoto` signature breaks callers/tests | New parameters appended with defaults; existing positional calls unchanged |
| Single-face output changes | No runtime copy / no additional list when one face; CPU helper refactor keeps exact call order; golden/byte parity test |
| Multi-face inference cost/leak | Still landmarker `setNumFaces(2)` only; no extra bitmap; states/runtime copies are small; capped at 2 |
| Memory telemetry under-reports | Additional states are heap objects only (no bitmap); no change to `inferenceBitmapBytes`/`outputBitmapBytes` semantics |

---

## 4. Focused verification plan (headless)

| Test | Asserts |
|---|---|
| `Category10W1MultiFacePhotoUnitTest` (new, Robolectric/JVM) | two-face synthetic override → primary + one additional state, correct `faceIndex`, per-face translation/landmarks/faceWidth, identical `projectionParams`; three faces → capped at 2 |
| Single-face regression | one-face override → `additionalFaceStates.isEmpty()`; primary bitmap and `freshFaceState` unchanged vs baseline fixture |
| Per-face runtime isolation | two faces with different blendshapes/pose and a `map` behavior → each runtime's `signalBus`/`propertySlots`/`SceneEvaluator` matrices differ and the primary's values equal the single-face run |
| CPU fallback parity | two sprite/model faces at distinct positions render both on `renderCpuFallback`; primary-only output identical to pre-change; `renderedNodeCount` includes both; post applied once |
| EGL/GL forwarding | `renderToPhoto` passes `additionalInstances` to `RenderGraph.render` (recorded via a spy/argument capture or software-GLES shadow where available); no change to MSAA/TAA/overlay flags |
| Provider adapter | a fake overriding only `detectStillImage` is called once via `detectStillImageFaces`; existing `StillPipelineStep9UnitTest` count assertion stays green |
| No-face policy | zero valid snapshots → unchanged `NO_FACE_DETECTED` result/notification |
| Determinism | repeated `processStillPhoto` with identical synthetic inputs yields identical output bitmaps |

Focused Gradle runs only (`--tests`); no full-suite or device execution in the implementation pass unless requested. Existing related suites to keep green: `StillPipelineStep9UnitTest`, `Category9Bug06StillCaptureParityUnitTest`, `Phase6MultiFaceGateUnitTest`, `Category8R1_3cAdditionalFacePrepassUnitTest`, `Category8R2LiveCaptureOverlayUnitTest`, `Category8R3_1StillPhotoMsaaUnitTest`, `PostProcessingStep10UnitTest`, `GovernorPreloadStep6UnitTest`.

---

## 5. File impact and sequencing

| Path | Action |
|---|---|
| `app/src/main/java/com/example/engine/perception/FaceGeometryProvider.kt` | **Modified** — additive `detectStillImageFaces` default |
| `app/src/main/java/com/example/engine/perception/MediaPipeFaceGeometryProvider.kt` | **Modified** — still landmarker `setNumFaces(MAX_SUPPORTED_FACES)`; multi-result still parsing |
| `app/src/main/java/com/example/engine/photo/StillPipeline.kt` | **Modified** — multi snapshot validation, per-face states, per-face runtime/evaluator evaluation, additive `PhotoResult` fields |
| `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt` | **Modified** — additive `additionalInstances` on `renderToPhoto`/`renderViaEglOffscreen`/`renderCpuFallback`; CPU per-instance draw helper; visible-node count |
| `app/src/test/java/com/example/Category10W1MultiFacePhotoUnitTest.kt` | **New** — focused tests in §4 |
| `RenderGraph.kt`, `CompositionSurface.kt`, `CompiledEffect.kt`, `BehaviorRunner.kt`, `SceneEvaluator.kt`, `MultiFaceSupport.kt`, `CameraController.kt`, `xfilter/3`, tools | **Unchanged** — reuse Phase 6 architecture; cap and schema untouched |

**Sequence:** P-W1.0 provider contract → P-W1.1 `StillPipeline` states/evaluation → P-W1.2 `OffscreenRenderer` EGL + CPU forwarding → focused tests. Device visual acceptance for EGL multi-face stills remains a separate device gate (Category 8 device verification is still outstanding); W1 makes no device claim.
