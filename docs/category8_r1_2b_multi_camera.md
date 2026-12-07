# Category 8 R1.2b — Multi-camera execution and RT chaining

Execution record for **R1.2b** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), following R1.2a
([`category8_r1_2_resource_binding.md`](category8_r1_2_resource_binding.md)).

**Status:** R1.2b implemented; focused gate green (41/41). Full-suite rerun pending. One camera
targets `$scene`; additional perspective cameras render their layers into declared named RTs before
the scene pass. A custom pass on the scene camera can read `$rt:<cameraTarget>` and write `$scene`.

---

## 1. Execution model

```
for each non-scene camera (sorted by renderOrder):
    acquire $rt:<target> (declared format/scale/depth)
    clear colour/depth per target/camera
    render CAMERA_PIXEL -> OCCLUDERS -> OPAQUE -> TRANSPARENT for camera.layers

scene camera ($scene):
    render its layers as before (CAMERA_FRAME -> ... -> FINAL)
    POST / OVERLAY / CUSTOM run once and may read the prepass RTs
```

- `$scene` remains the pool-owned RGBA8 + D24 target from R1.2a.
- Non-scene targets are pool-owned named RTs using the declared `resolutionScale`, `format` and
  `depthBuffer`.
- RT chaining is expressed by a custom pass on the scene camera:
  `reads: ["$rt:ui_rt"], writes: "$scene"`.
- Post/overlay execute once on the scene camera; per-camera post/overlay is not implemented.
- Non-scene prepass renders every visible shared-effect face (primary + additional instances) as
  of R1.3c ([`category8_r1_3c_additional_face_prepass.md`](category8_r1_3c_additional_face_prepass.md)).

### Example

```json
"renderGraph": {
  "layers": ["default", "ui"],
  "renderTargets": [
    { "id": "ui_rt", "format": "rgba8", "resolutionScale": 1.0,
      "depthBuffer": "forceOn", "clearColor": "color" }
  ],
  "cameras": [
    { "id": "ui_cam", "layers": ["ui"], "target": "ui_rt",
      "renderOrder": 0, "clearColor": "color" },
    { "id": "main_cam", "layers": ["default"], "target": "$scene", "renderOrder": 1 }
  ]
}
```

---

## 2. Validation changes

| Rule | Result |
|---|---|
| Up to 4 cameras | Accepted |
| Exactly one camera must target `$scene` | Enforced |
| Camera target may be `$scene` or a declared RT id (optionally `$rt:`-prefixed) | Accepted |
| Camera target must be a declared rgba8 RT | r8 rejected |
| Non-scene camera `clearColor` must be `none` or `color` | `background`/`texture` rejected |
| Scene camera `clearColor` must be `background` | Other modes rejected (R2) |
| Orthographic cameras | Still rejected (deferred) |
| Per-camera `depthTarget`, `maskTexture`, mip level, OIT, ray tracing | Still rejected |
| Camera count > 4 | Rejected |

`render.multiCamera@1` is now advertised. Orthographic and per-camera post/overlay are deliberately
not advertised.

---

## 3. Tests

`Category8R1_2bMultiCameraUnitTest` (6 tests):

| Test | Covers |
|---|---|
| `compiler_selectsSceneCameraAndNonSceneCamerasByTarget` | `sceneCamera` / `nonSceneCameras` |
| `nonSceneCamera_rendersItsLayersIntoTheNamedRt_andScenePassChainsIt` | Prepass RT + `$rt` → `$scene` chain |
| `sceneCamera_doesNotRenderNonSceneLayersAndViceVersa` | Layer isolation across cameras |
| `validator_rejectsNoSceneCameraOrMultipleSceneCameras` | Exactly one `$scene` camera |
| `validator_rejectsUndeclaredCameraTargetAndR8Target` | Target refs/format |
| `validator_rejectsNonSceneCameraBackgroundClearAndCameraBudget` | Non-scene clear + camera cap |

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R1_2bMultiCameraUnitTest" `
  --tests "com.example.Category8R1_2ResourceBindingUnitTest" `
  --tests "com.example.Category8R2LiveCaptureOverlayUnitTest" `
  --tests "com.example.Category8R1RenderResourcesUnitTest" `
  --tests "com.example.Category8R0ContractLockUnitTest" `
  --console=plain --offline
```

Expected focused: R1.2b **6/6**, R1.2a **6/6**, R2 **5/5**, R1 **15/15**, R0 **9/9** (41 total).
Full suite expected **426/426** (previous 420 + 6 R1.2b tests).

**Focused result: BUILD SUCCESSFUL (41/41).** Full-suite result pending.

---

## 4. Not in R1.2b

| Item | Phase |
|---|---|
| Orthographic cameras | Deferred |
| Per-camera post/overlay | Deferred |
| Per-camera depth targets | R4 |
| Non-scene prepass for additional faces | R1.3/R5 |
| Frame pacing / device golden for the extra prepass | R2.2 |

---

## 5. Source map

| Change | File |
|---|---|
| `sceneCamera` / `nonSceneCameras` / camera cap | `engine/render/RenderResources.kt` |
| Per-camera target parse + clear defaults | `engine/pkg/RenderResourcesCompiler.kt` |
| Multi-camera validation / one `$scene` camera | `engine/pkg/PackageValidator.kt` |
| Prepass execution + RT lease + telemetry | `engine/render/RenderGraph.kt` |
| `render.multiCamera@1` | `engine/pkg/CapabilityRegistry.kt` |
| Tests | `app/src/test/java/com/example/Category8R1_2bMultiCameraUnitTest.kt` |

R0/R1/R2 regression gates remain. Device golden must verify that the prepass draws each layer to
the expected RT and that the chained composite matches the single-camera output when layers are
combined.
