# Phase 6 — Shared-effect multi-face instancing

Implementation record for **Phase 6** of the *Geometry & Head Binding* audit
([`docs/geometry_head_binding_audit.html`](geometry_head_binding_audit.html), Section 06).

The product requirement is **multi-face tracking with shared-effect instancing**: the same selected
`CompiledEffect` and 3D assets are attached independently to every detected face. There is no
per-face effect selection and no multi-effect compositor.

## Architecture

| Layer | Shared | Per face |
|---|---|---|
| `CompiledEffect` | nodes, materials, assets, pass graph, anchors, masks, policies | `signalBus`, `behaviorRunner`, `propertySlots` |
| Signal | `SignalPipeline` implementation | pose/blendshape/face-width filters, prediction, lifecycle |
| Scene | node definitions | `SceneEvaluator` world matrices/visibility |
| Render | camera-frame, clear-depth, post, final-output stages | camera-pixel, occluder, opaque/transparent, face-anchored overlay draws |
| GL resources | programs, textures, one live face-mesh/occluder VBO | updated/drawn sequentially per face |

`CompiledEffect.newRuntimeInstance()` shares static compiled data by reference and creates a fresh
`SignalBus`, `BehaviorRunner` and `PropertySlots`. `SceneEvaluator` is allocated per face.

## Detection and identity

MediaPipe returns `List<List<NormalizedLandmark>>` with no tracking ID. `FaceIdentityTracker` assigns
persistent slots (`faceIndex` 0/1) by nearest normalised centroid + face-box size, so temporal
filters follow the same physical face even when MediaPipe reorders its list. Missing slots receive a
no-face snapshot and run the existing HOLD/FADING lifecycle.

The provider emits all faces of one inference frame through `setBatchListener`; the single
`setListener` contract is preserved by a default adapter.

## Render execution

`RenderGraph.render(...additionalInstances=...)` executes the pass graph once:

- `CAMERA_FRAME`, `CLEAR_DEPTH`, `POST_NODES`, `FINAL_OUTPUT`: once.
- `CAMERA_PIXEL_PASSES`: faceMesh/eyeColor/recolor per face.
- `OCCLUDERS`: per face.
- `OPAQUE_NODES`: per face (depth resolves overlap).
- `TRANSPARENT_NODES`: per-face sorted by render order/depth.
- `OVERLAY_NODES`: once. `SpriteRenderer.renderOverlay` is screen-space and does not consume the
  face MVP/anchor, so duplicating it per face would double-blend the same full-frame image.

`RegionMaskPass` keeps one landmark smoother per `faceIndex`, so mask history does not cross faces.

## Deliberate limits

- `maxFaces = 2` in this version; per-face effect selection is intentionally unsupported.
- The MediaPipe landmarker is created with the engine maximum (2) up front because `setNumFaces`
  is fixed at creation and filter switching must not recreate it. `ProviderConfig.maxFaces` controls
  how many results are published: 1 before an effect is active, 2 while a shared effect renders.
- Dense optical flow follows the primary face only; it adapts filter cutoffs, not geometry.
- Full-frame post runs once. Landmark-driven post (`post.warp`, skin mask) currently follows the
  first visible face.
- Still-photo capture remains single-face (`StillPipeline`/`OffscreenRenderer` take one `FaceState`).
- `CameraSession` requests `maxFaces = 2` only while an effect is active; default `ProviderConfig`
  stays 1 and the single-face render path is unchanged.

## Tests

`Phase6MultiFaceGateUnitTest` covers the enabled gate, snapshot/state `faceIndex`, identity
assignment across reordered detections, static/runtime sharing in `newRuntimeInstance()`, and
independent per-face states in `MultiFaceSignalChain`.
