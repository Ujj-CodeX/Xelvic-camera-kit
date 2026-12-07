# Category 8 R1.3 — Orthographic cameras

Execution record for **R1.3** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), following R1.2b
([`category8_r1_2b_multi_camera.md`](category8_r1_2b_multi_camera.md)).

**Status:** R1.3 implemented. Explicit cameras may declare `type: "orthographic"` with an
`orthographicSize`; projection selection runs per camera for both the scene camera and the
non-scene named-RT prepass. Perspective remains the default and is unchanged.

Focused: R1.3 **4/4**, with R1 15 + R1.2b 6 + R4c 5 green. Full suite: **453/453**.

---

## 1. Scope

| Capability | R1.3 |
|---|---|
| `type: orthographic` | Accepted on scene and named-RT cameras |
| `orthographicSize` | Vertical world-space extent; default `1.0` |
| Projection | `left/right = ±size*aspect/2`, `top/bottom = ±size/2`, near/far from the camera |
| Front camera | X mirrored once, same convention as perspective |
| Per-camera projection | Scene camera and every non-scene prepass camera use their own type/size |
| Perspective path | Unchanged |
| Capability | `render.orthographic@1` |

`orthographicSize` on a perspective camera fails closed. `depthMode: log` is rejected for
orthographic cameras (log depth is driven by `gl_Position.w`, which is `1` under ortho).

---

## 2. Projection

`FacePoseAdapter.createOrthographicProjection(size, aspect, near, far, frontFacing, out)` fills:

```
out[0]  = ±1 / (size*aspect/2)     // + when rear, − when front (single X mirror)
out[5]  =  1 / (size/2)
out[10] = -2 / (far - near)
out[14] = -(far + near) / (far - near)
out[15] =  1
```

The symmetric frustum has no offset terms. `w` stays `1`, so there is no perspective divide:
points at different depths share the same NDC x/y scale. `glFrontFaceForCamera(frontFacing)`
remains the single winding authority, matching the perspective mirror.

`RenderGraph.buildCameraProjection` selects the path per camera:

```
compiled camera (explicit, scene or named RT)
  type == ORTHOGRAPHIC -> createOrthographicProjection(size, aspect, near, far)
  otherwise            -> createCameraProjection(fov, aspect, near, far)   // existing path
implicit camera        -> existing perspective path (pre-R1 byte-identical)
```

The scene camera uses the viewport aspect; each non-scene camera uses its target's
`width/height`, so capture-resolution changes keep the intended framing.

### Telemetry

- `RenderGraph.lastSceneProjectionType`
- `RenderGraph.lastCameraProjections` — `CameraProjectionRecord(cameraId, type, orthographicSize)`
  for the scene camera and every prepass camera this frame.

---

## 3. Validator and capability

- `renderGraph.cameras[].type` accepts `perspective`, `orthographic`.
- `orthographicSize` must be finite and `> 0`, and is only accepted on orthographic cameras.
- `near < far` validation is unchanged.
- `render.orthographic@1` is advertised.

---

## 4. Tests

`Category8R1_3OrthographicUnitTest` (4 tests):

| Test | Covers |
|---|---|
| `orthographicCamera_parsesAndValidates` | Parse/default/size bounds, perspective coupling, log rejection, capability |
| `orthographicProjection_hasNoPerspectiveDivideAndHonorsAspectAndSize` | w=1, depth-independent x/y, aspect/size bounds, depth range, front mirror |
| `orthographicSceneCamera_rendersAndReportsItsProjection` | Scene-camera execution + projection telemetry |
| `perspectivePlusOrthographic_rendersEachCameraWithItsOwnProjection` | Two-camera graph: perspective scene + ortho named RT, per-camera records |

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R1_3OrthographicUnitTest" `
  --tests "com.example.Category8R1RenderResourcesUnitTest" `
  --tests "com.example.Category8R1_2bMultiCameraUnitTest" `
  --tests "com.example.Category8R4cLogDepthAlphaTestUnitTest" `
  --console=plain --offline
```

Expected focused: **30/30**. Full suite expected **453/453** (previous 449 + 4 R1.3 tests).

---

## 5. Acceptance mapping

| Criterion | R1.3 status |
|---|---|
| 2D layer ortho renders without perspective distortion | Met — w=1, depth-independent NDC x/y (unit test); device visual gate |
| 3D perspective + 2D ortho two-camera graph composites | Met — per-camera projection + existing `$rt` chaining test |
| Aspect/size honoured; no mirror/offset regressions | Met — symmetric frustum, aspect in horizontal extent, single X mirror |
| Device golden for a 2D overlay/UI layer | Device gate |

---

## 6. Risks / device gates

- Coordinate conventions: `orthographicSize` is a vertical world extent; packages authored for
  perspective FOV may need a size tuned to their anchor scale.
- Anchor/projection assumptions: anchor placement is projection-independent (world matrices), so
  ortho only changes the final mapping; a device golden should confirm 2D layout intent.
- Aspect handling on capture-resolution changes: aspect is derived per target; verify at 720p and
  1080p.
- Front-camera mirror and winding for 2D layers.

---

## 7. Source map

| Change | File |
|---|---|
| `orthographicSize` field + contract | `engine/render/RenderResources.kt` |
| Parse/default/bounds | `engine/pkg/RenderResourcesCompiler.kt` |
| Validator allow/coupling/log gate | `engine/pkg/PackageValidator.kt` |
| Orthographic projection + mirror | `engine/signal/FacePoseAdapter.kt` |
| Per-camera selection + telemetry | `engine/render/RenderGraph.kt` |
| `render.orthographic@1` | `engine/pkg/CapabilityRegistry.kt` |
| Tests | `app/src/test/java/com/example/Category8R1_3OrthographicUnitTest.kt` |