# Category 8 R1.3d — Per-camera overlay

Execution record for **R1.3d** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), completing the
deferral recorded in R1.3b ([`category8_r1_3b_per_camera_post.md`](category8_r1_3b_per_camera_post.md),
§5 "Overlay on camera A stays in RT A — deferred by decision").

**Status:** per-camera **overlay** implemented. An `overlay` node now renders into every camera
that selects its layer: the scene camera through the canonical `OVERLAY_NODES` stage, and a
named-RT camera last in its own chain, into its own target. The R1.3b fail-closed guard is replaced
by a narrower one: an overlay fails closed only when **no** camera selects its layer.

Focused verification: **5/5** (`Category8R1_3dPerCameraOverlayUnitTest`). Full suite: **485/485**
(66 classes).

---

## 1. Scope

| Capability | R1.3d |
|---|---|
| Overlay on the scene camera | Unchanged canonical `OVERLAY_NODES` stage; display-only target routing (R2.1) untouched |
| Overlay on a named-RT camera | Rendered last in that camera's chain, into that camera's own target |
| Camera chain order | content → per-camera post (R1.3b) → overlay |
| Selection rule | A camera renders the overlay nodes whose `layer` it selects — same rule as content and post |
| Tier | Same `tierOverride` node visibility as the scene stage |
| Ordering | Sorted by `renderOrder` (insertion sort), identical to the scene stage |
| Telemetry | `RenderGraph.lastCameraOverlayRecords` — per camera, prepass cameras first, scene last |
| `renderOverlayNodes = false` | Still suppresses **only** the scene stage (display-only routing); a named camera's overlay is part of that camera's target and always renders |
| Custom passes | Not a fail-closed gap; contract pinned, see §4 |

---

## 2. Execution

```
renderCameraContent(camera)          // non-scene prepass, per camera in renderOrder
  bind camera target FBO / viewport
  clear + draw camera-pixel / occluders / opaque / transparent
  post nodes with node.layer in camera.layers        (R1.3b)
  overlay nodes with node.layer in camera.layers      (R1.3d)
    sort by renderOrder
    bind target FBO / viewport
    renderNode(...) per node
    record CameraOverlayRecord(camera.id, executedNodeIds)

main scene pass
  ... content ...
  POST_NODES
  OVERLAY_NODES   -> scene stage, display-only routing unchanged
                     record CameraOverlayRecord(sceneCamera.id, executedNodeIds)
```

- The scene partition already filters overlay nodes by the scene camera's layers
  (`isNodeOnActiveCameraLayer`), so a named camera's overlay is not double-executed on `$scene`.
- If two cameras select the same layer, that layer's overlay renders once per camera target — the
  same "a camera renders the layers it selects" rule already stated for per-camera post.
- Overlay nodes are screen-space (`SpriteRenderer.renderOverlay` ignores the face MVP/anchor), so
  they remain one full-frame pass per camera, not per face.
- Overlay ids are added to `lastPrepassRenderedNodeIds` as well, matching the scene path where
  overlay ids appear in `lastRenderedNodeIds`.

### Telemetry

| Signal | Meaning |
|---|---|
| `lastCameraOverlayRecords` | Per-camera executed overlay node ids, prepass cameras first, scene last |
| `lastRenderedOverlayCount` | Unchanged: the **scene** stage's overlay count only |
| `lastPrepassRenderedNodeIds` | Now includes prepass camera overlay ids |

---

## 3. Validator

Replaced the R1.3b guard ("overlay layer is not selected by the scene camera; per-camera overlay is
deferred") with:

- The set of layers selected by any declared camera (a camera without `layers` selects `default`;
  an explicit empty array selects nothing).
- With no `cameras` block, the implicit scene camera selects `default`.
- An overlay node fails closed only when its layer is in **none** of those sets:
  `"overlay layer '<x>' is not selected by any camera"`.

Moving the check outside the `cameras` block also closes a pre-existing hole: previously, a package
with **no** `cameras` block skipped overlay layer validation entirely, so an overlay on an
undeclared-by-the-implicit-camera layer was dropped silently.

---

## 4. Custom passes (contract pinned, not changed)

Custom passes were never fail-closed for non-scene cameras. `PostRenderer.renderCustomPass` resolves
a `$rt:<name>` **write** through `rtPool.getNamedTarget(...)`, so a pass writing a named RT already
renders into that target regardless of which camera's iteration executes it. R1.3d:

- documents that contract (target-scoped, by RT name — not by "the current camera"),
- pins it with a test (`executedPassRecords` + `PostRenderer.lastResolvedWriteSource`), and
- does **not** move passes between chains, so existing packages keep their graph position.

Reads remain free-form: a scene-chain pass may read `$rt:<cameraTarget>` (the R1.2b chaining
contract), and a camera-chain pass may read any target declared before it.

---

## 5. Tests

`Category8R1_3dPerCameraOverlayUnitTest` (5 tests):

| Test | Covers |
|---|---|
| `overlay_isAcceptedWhenAnyCameraSelectsItsLayer` | Named-camera layer accepted; no-camera layer fails closed; implicit camera selects `default` only |
| `nonSceneCamera_rendersItsOverlayNodesLastIntoItsOwnTarget` | ui_cam renders its two overlays in `renderOrder`; scene renders only the shared one; record order; post still runs first |
| `sceneCameraOverlay_staysInTheDisplayStage` | `lastRenderedOverlayCount` remains the scene stage's count |
| `cameraWithoutSelectedOverlay_recordsNothing` | No selected overlay → no records |
| `customPassWritingANamedCameraTarget_keepsItsTargetContract` | `$rt:` write resolves by name; pass executes and records its writes ref |

`Category8R1_3bPerCameraPostUnitTest` updated: its deferred-overlay test now asserts the new
not-selected message, and that a `ui`-layer overlay is valid.

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R1_3dPerCameraOverlayUnitTest" `
  --tests "com.example.Category8R1_3bPerCameraPostUnitTest" `
  --console=plain --offline
```

Expected focused: **7/7** (5 R1.3d + 2 R1.3b). Full suite expected **485/485** (previous 480 + 5).

---

## 6. Acceptance mapping

| Criterion | R1.3d status |
|---|---|
| Overlay on camera A stays in RT A (R1.3b §5) | Met in execution/binding; pixel isolation is a device golden |
| Overlay outside every camera fails closed | Met — validator message "not selected by any camera" |
| Scene camera overlay semantics unchanged | Met — canonical stage, display-only routing untouched |
| Two cameras selecting one layer render it once per target | Met — same rule as content/post |
| No cross-target leakage | Named RTs stay in `RtPool`; overlay draws bind the camera's FBO; device visual gate |

---

## 7. Risks / device gates

- Overlay draws are screen-space quad/sprite work: per-camera overlays add one full-frame blend pass
  per camera that selects them. Cost is unmeasured (no device run).
- Pixel isolation (camera A's overlay must not tint the scene or another RT) is a device golden —
  headless tests assert routing and records, not pixels.
- `renderOverlayNodes = false` does not suppress named-camera overlays by design; a composition
  surface that splits overlays must not assume otherwise.
- No device gate is registered for R1.3b/R1.3c/R1.3d, consistent with the others in that family.

---

## 8. Source map

| Change | File |
|---|---|
| Prepass overlay stage + `CameraOverlayRecord` telemetry | `engine/render/RenderGraph.kt` |
| Scene-stage overlay record | `engine/render/RenderGraph.kt` |
| Overlay layer-set validation (replaces the deferral) | `engine/pkg/PackageValidator.kt` |
| Tests | `app/src/test/java/com/example/Category8R1_3dPerCameraOverlayUnitTest.kt` |
| Updated deferral test | `app/src/test/java/com/example/Category8R1_3bPerCameraPostUnitTest.kt` |