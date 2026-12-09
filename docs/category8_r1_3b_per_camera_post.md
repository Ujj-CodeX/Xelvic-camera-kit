# Category 8 R1.3b — Per-camera post

Execution record for **R1.3b** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), following R1.3
([`category8_r1_3_orthographic.md`](category8_r1_3_orthographic.md)).

**Status:** per-camera **post** implemented. A non-scene camera's layer-filtered post nodes run
after its content, into its own target. The canonical `POST_NODES` stage remains the scene
camera's post. Per-camera overlay was deferred here and is delivered by R1.3d
([`category8_r1_3d_per_camera_overlay.md`](category8_r1_3d_per_camera_overlay.md)).

Focused: R1.3b **2/2**, with R1.3 4 + R1.2b 6 + post-processing 16 green. Full suite: **455/455**.

---

## 1. Scope

| Capability | R1.3b |
|---|---|
| Non-scene camera post | Layer-filtered `post` nodes run after that camera's content |
| Target | The camera's own named RT (bound before `PostRenderer.renderPass`) |
| Scene camera post | Unchanged canonical `POST_NODES` stage |
| Ordering | content → (resolve, if MSAA) → post → next camera; scene camera last |
| Tier | Same `tierOverride` node visibility and post-param resolution per camera |
| Ping-pong | Per-target-size cache (scene + up to 3 named RTs), LRU-bounded |
| Post node `layer` | Accepted by the post-node schema |
| Overlay | Deferred at R1.3b; delivered by R1.3d |
| Custom passes | Still scene-camera only (deferred) |

Named RTs do not use MSAA in R3 (validator rejects MSAA on non-`$scene` targets), so no resolve
step exists between their content and post.

---

## 2. Execution

```
renderCameraContent(camera)          // non-scene prepass, per camera in renderOrder
  bind camera target FBO / viewport
  clear + draw camera-pixel / occluders / opaque / transparent
  collect visible post nodes with node.layer in camera.layers
  sort by renderOrder
  bind target FBO; PostRenderer.renderPass(effect, nodes, targetW, targetH)
  record CameraPostRecord(camera.id, executedNodeIds)

main scene pass
  ... content ...
  POST_NODES stage -> PostRenderer.renderPass(scene post nodes)
  record CameraPostRecord(sceneCamera.id, executedNodeIds)
```

- The scene partition already filters post nodes by the scene camera's layers, so a post node on a
  non-scene layer is not double-executed on the scene target.
- If two cameras select the same layer, that layer's post nodes run once per camera target — the
  intended "a camera renders the layers it selects" semantics.

### Ping-pong ownership

`PostRenderer` keeps one RGBA8 ping-pong pair per distinct `(width, height)`, bounded to
`MAX_PING_PONG_TARGETS = 4` (scene + up to 3 named RTs) and evicted LRU. Selecting a cached pair is
allocation-free; a new target size allocates once and is reused. `release`/`init` clear the cache
and queue deletion of every pair. Same-size cameras safely share a pair because each `renderPass`
first copies the target into the ping-pong before applying effects.

### Telemetry

`RenderGraph.lastCameraPostRecords: List<CameraPostRecord>` — execution order is prepass cameras
then the scene camera; each record lists the node ids that actually executed. `PostRenderer.lastExecutedPasses`
reflects the scene stage because it runs last.

---

## 3. Validator changes

- `post` nodes may declare `layer` (previously rejected as an unknown field).
- An `overlay` node whose layer is not selected by the scene camera failed closed with
  "per-camera overlay is deferred (R1.3)" instead of being silently skipped. *(Superseded by R1.3d:
  the guard is now "not selected by any camera".)*
- No new capability: this extends `render.multiCamera@1` semantics.

---

## 4. Tests

`Category8R1_3bPerCameraPostUnitTest` (2 tests):

| Test | Covers |
|---|---|
| `nonSceneCamera_runsOnlyItsLayerPostIntoItsOwnTarget` | ui camera runs only ui posts in renderOrder; scene runs only its post; content routing unchanged; public post telemetry stays scene |
| `overlayOutsideSceneCameraLayer_failsClosed` *(now `overlayOnNoCameraLayer_failsClosed`, R1.3d)* | Deferred per-camera overlay rejected at R1.3b; R1.3d accepts a camera-selected overlay and rejects only the unselected case |

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R1_3bPerCameraPostUnitTest" `
  --tests "com.example.Category8R1_3OrthographicUnitTest" `
  --tests "com.example.Category8R1_2bMultiCameraUnitTest" `
  --tests "com.example.PostProcessingStep10UnitTest" `
  --tests "com.example.ChunkG0PassGraphRtPoolAndBindingUnitTest" `
  --console=plain --offline
```

Expected focused: **24/24**. Full suite expected **455/455** (previous 453 + 2 R1.3b tests).

---

## 5. Acceptance mapping

| Criterion | R1.3b status |
|---|---|
| Post on camera A affects only RT A | Met in execution/binding; pixel isolation is a device golden |
| Overlay on camera A stays in RT A | Deferred by decision; non-scene overlay now fails closed |
| Two-camera + per-camera post composite golden | Execution ordering met; device golden gate |
| RT budget/count; no cross-target leakage | Named RTs stay in `RtPool`; ping-pong cache bounded to 4; device visual gate |
| Tier disable/scale per camera | Same `tierOverride` visibility/param path as the scene; covered by existing tier tests + device gate |

---

## 6. Risks / device gates

- Ping-pong memory: up to four full-resolution RGBA8 pairs; size-cached, LRU-bounded.
- Multiple full-screen post chains cost scales per camera; governor demotion is not yet per-camera.
- Pixel isolation and composite goldens (camera A post must not tint the scene or other RTs).
- Custom passes and per-camera overlay remain future work at R1.3b. **Per-camera overlay is now
  delivered by R1.3d**; custom passes were never fail-closed (target-scoped `$rt:` writes), and
  R1.3d pins that contract.

---

## 7. Source map

| Change | File |
|---|---|
| Per-camera post collection/render + telemetry | `engine/render/RenderGraph.kt` |
| Per-size ping-pong cache + LRU release | `engine/render/PostRenderer.kt` |
| `layer` on post nodes | `engine/render/PostRenderer.kt` |
| Deferred per-camera overlay guard | `engine/pkg/PackageValidator.kt` |
| Tests | `app/src/test/java/com/example/Category8R1_3bPerCameraPostUnitTest.kt` |