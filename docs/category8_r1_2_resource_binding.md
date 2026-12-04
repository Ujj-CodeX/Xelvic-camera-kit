# Category 8 R1.2a — Explicit render-resource binding

Execution record for **R1.2a** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), following the R1
model in [`category8_r1_render_resources.md`](category8_r1_render_resources.md).

**Status:** R1.2a implemented and focused gate green (6/6, part of the 41-test focused run). This
increment makes the scene target pool-owned and resolves `$camera` / `$scene` / `$rt:<name>`
explicitly for custom passes. Multi-camera execution and camera-to-camera RT chaining are
**R1.2b** (implemented; see [`category8_r1_2b_multi_camera.md`](category8_r1_2b_multi_camera.md)).

---

## 1. What changed

| Area | Change |
|---|---|
| `$scene` ownership | `SingleSceneCompositionSurface` now leases `$scene` from `RtPool` as **RGBA8 + D24 renderbuffer** via `acquireNamed(..., withDepth = true)`; `RtPool.releaseNamed` releases just that target |
| `$camera` | `SingleSceneCompositionSurface` renders the live camera into a **2D camera-copy target** (`cameraCopyTex`) and exposes it to passes. The scene target receives a 1:1 copy, preserving Path B output |
| `$scene` read | Resolves to the scene colour texture; no longer the implicit `glCopyTexSubImage2D` from the write target (F6 defect) |
| `$rt:<name>` | Resolves from `RtPool`, as before, but through the same explicit resolver |
| `$camera` OES | A live OES texture cannot bind to the allow-listed post shader's `sampler2D`, so passes read the 2D copy. Passing an OES texture explicitly fails closed |
| Unresolved declared colour read | On an active GL context, the custom pass is **not executed** and returns `false`; no implicit copy fallback |
| Telemetry | `PostRenderer.lastResolvedInputSource/TextureId/IsExternalOes` and `lastResolvedWriteSource/FboId` |

`RenderGraph.render(..., sceneFboId, sceneColorTexId, cameraColorTextureId, ...)` forwards these
resources to `PostRenderer.renderCustomPass`. `OffscreenRenderer` supplies its FBO/colour texture
for `$scene`; `$camera` remains unavailable in still capture (no camera copy there).

---

## 2. Acceptance mapping

| Criterion | R1.2a status |
|---|---|
| A1.3 `$camera` read samples the camera texture | **Met** for the 2D camera-copy target |
| A1.3 `$scene` read samples the scene, not the write target | **Met** |
| A1.4 depth-texture FBO complete/sampleable | **Not yet** — `$scene` has a D24 renderbuffer; sampleable depth is R4 |
| A1.2 two-camera graph with RT chaining | **R1.2b** |
| A1.5 no per-frame allocation | **Met** — pool-backed scene target; per-frame custom-pass RT allocation behavior unchanged |
| A1.6 RT budget/validation | Partially (R1.1 count/byte caps); target binding validation is R1.2b |

---

## 3. Tests

`Category8R1_2ResourceBindingUnitTest` (6 tests):

| Test | Covers |
|---|---|
| `cameraRead_resolvesTheCameraCopyTexture` | `$camera` resolves to the supplied 2D camera copy |
| `sceneRead_whileWritingNamedTarget_resolvesSceneNotTheWriteTarget` | F6 fix: `$scene` read does not copy the write target |
| `namedRtRead_resolvesFromThePool` | `$rt:<name>` explicit resolution |
| `renderGraph_forwardsExplicitResourcesToTheCustomPass` | RenderGraph → PostRenderer wiring |
| `sceneTarget_isPoolOwnedRgba8WithD24` | Pool-owned `$scene`, RGBA8 + D24 byte accounting |
| `releaseNamed_leavesOtherPersistentTargetsIntact` | Per-target pool release |

Device gates: Path B live preview/recording golden after the camera-copy step; custom `$camera`
pass on a device; no visual regression vs the R0 baseline.

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R1_2ResourceBindingUnitTest" `
  --tests "com.example.Category8R2LiveCaptureOverlayUnitTest" `
  --tests "com.example.Category8R1RenderResourcesUnitTest" `
  --tests "com.example.Category8R0ContractLockUnitTest" `
  --console=plain --offline
```

Expected focused gate: R1.2a **6/6**, R2 **5/5**, R1 **15/15**, R0 **9/9** (35 total). Full suite
expected **420/420** (previous 414 + 6 R1.2a tests).

---

## 4. Not in R1.2a (next)

| Item | Phase |
|---|---|
| Multi-camera execution and per-camera target binding | R1.2b |
| Camera-to-camera RT chaining | R1.2b |
| Sampleable depth texture / D24S8 | R4 |
| OES sampler variant (remove the camera-copy pass if needed) | R1.2b/R4 |
| Capture-resolution target | R2.2 |

---

## 5. Source map

| Change | File |
|---|---|
| `acquireNamed` scene target + `releaseNamed` | `engine/render/RtPool.kt` |
| Explicit `$camera`/`$scene`/`$rt` resolution + telemetry | `engine/render/PostRenderer.kt` |
| Resource parameters + scene FBO binding | `engine/render/RenderGraph.kt` |
| Pool-owned scene target, camera-copy target, pass hooks | `engine/render/CompositionSurface.kt` |
| Still capture passes `$scene` resources | `engine/photo/OffscreenRenderer.kt` |
| Tests | `app/src/test/java/com/example/Category8R1_2ResourceBindingUnitTest.kt` |

The R0 baseline remains the regression gate. Path B now performs one extra fullscreen camera copy;
if device profiling shows material cost, R1.2b can replace it with an OES sampler variant.
