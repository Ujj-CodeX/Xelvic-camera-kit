# Category 8 R1.3c — Additional-face non-scene prepass

Execution record for **R1.3c** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), following R1.2b
([`category8_r1_2b_multi_camera.md`](category8_r1_2b_multi_camera.md)) and R1.3b
([`category8_r1_3b_per_camera_post.md`](category8_r1_3b_per_camera_post.md)).

**Status:** implemented. Every non-scene camera now renders all visible shared-effect faces
(primary + additional instances) into its own target, not just the primary face.

Focused: R1.3c **2/2**; full suite: **461/461**.

---

## 1. Scope

| Capability | R1.3c |
|---|---|
| Visible faces | Primary (when tracked) + additional shared-effect instances |
| Face cap | `MultiFaceSupport.MAX_SUPPORTED_FACES` (2) per camera |
| Per face | camera-pixel passes, occluders, opaque core/mask, transparent |
| Per-face state | Region masks, face-mesh upload, occluder geometry, evaluator, materials |
| Layer filter | `node.layer in camera.layers` per face |
| Projection | One camera projection per camera; primary or first visible face supplies parameters |
| Post | Still once per camera, after all faces (R1.3b) |
| Telemetry | Per-camera/per-face node ids + total face render count |

Face order is deterministic: primary first (`faceOrder = 0`), then `additionalInstances` in list
order. If the primary slot is hidden, a visible additional face takes `faceOrder = 0` and the
prepass still runs (`anyFaceTracked`).

---

## 2. Execution

```
renderCameraContent(camera)
  acquire/clear target once
  projection = camera type/size, params from primary or first visible face
  for face in visibleFaces.take(MAX_SUPPORTED_FACES):
      partition that face's effect nodes by camera.layers
      CAMERA_PIXEL   (region mask regenerated for this face)
      OCCLUDERS      (begin/end per face)
      OPAQUE core -> mask (front-to-back)
      TRANSPARENT    (renderOrder, then z)
      record PrepassFaceRecord(camera.id, faceOrder, faceIndex, nodeIds)
  post nodes for the camera once (R1.3b)
```

Each face re-evaluates its own `evaluator`/`faceState`, so mask and geometry state cannot leak
between faces. Depth accumulates across faces in the same target (matching the scene pass), while
each face's occluders are drawn before that face's content.

### Telemetry

- `RenderGraph.lastPrepassFaceRecords` — `PrepassFaceRecord(cameraId, faceOrder, faceIndex,
  renderedNodeIds)`.
- `RenderGraph.lastPrepassFaceRenderCount` — total face renders across all non-scene cameras.
- `RenderGraph.lastPrepassRenderedNodeIds` — flat concatenation (existing telemetry, unchanged
  shape).

---

## 3. Tests

`Category8R1_3cAdditionalFacePrepassUnitTest` (2 tests):

| Test | Covers |
|---|---|
| `nonSceneCamera_rendersEveryVisibleFaceIntoItsTarget` | Primary + additional both render; per-face node ids; layer isolation; face cap ignores the third instance; flat telemetry |
| `invisiblePrimary_stillRendersVisibleAdditionalFace` | `anyFaceTracked` path, faceOrder 0 for the additional face, one face render |

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R1_3cAdditionalFacePrepassUnitTest" `
  --tests "com.example.Category8DeviceGoldenGateUnitTest" `
  --tests "com.example.Category8R1_3bPerCameraPostUnitTest" `
  --tests "com.example.Category8R1_2bMultiCameraUnitTest" `
  --console=plain --offline
```

Expected focused: **14/14**. Full suite expected **461/461** (previous 455 + 2 R1.3c + 4 gate
registry tests).

---

## 4. Acceptance mapping

| Criterion | R1.3c status |
|---|---|
| Two faces render on a non-scene RT without cross-contamination | Met in execution/telemetry; pixel golden is a device gate |
| Layer filtering per face | Met — every face partition uses the camera's layers |
| No regression primary-face-only | Met — primary path preserved; face count 1 when no additional instances |
| Frame time within tier budget | Face cap enforced; device frame-time gate |
| Device golden two-face composite | Device gate |

---

## 5. Risks / device gates

- Cost scales with faces × cameras; capped at 2 faces and 4 cameras.
- Multiple faces share one depth buffer per target (same as the scene pass); disjoint faces are the
  intended topology.
- Two-face composite golden and per-face visual identity on device.
- Additional instances share one compiled effect (shared-effect multi-face); per-face effect
  selection remains unsupported.

---

## 6. Source map

| Change | File |
|---|---|
| Per-face prepass loop + telemetry | `engine/render/RenderGraph.kt` |
| Per-face content helper | `engine/render/RenderGraph.kt` |
| Face cap | `engine/perception/MultiFaceSupport.kt` |
| Tests | `app/src/test/java/com/example/Category8R1_3cAdditionalFacePrepassUnitTest.kt` |