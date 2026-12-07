# Category 8 R4b — Depth-consuming pass and Early-Z audit

Execution record for **R4b** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), following R4a
([`category8_r4_depth_earlyz.md`](category8_r4_depth_earlyz.md)).

**Status:** R4b implemented; focused verification pending. Adds the allow-listed
`post.depthFade@1` effect that samples `$depth`, closing the A4.2 end-to-end gap. Log-depth shader
variants move to **R4c**.

---

## 1. Depth-consuming effect

`post.depthFade@1` / `pass.depthFade@1`:

- Params: `near` (0..1), `far` (0.01..1), `amount` (0..1), `intensity`.
- Custom pass example:
  ```json
  { "id": "depth_fade", "stage": "custom", "template": "post.depthFade@1",
    "reads": ["$scene", "$depth"], "writes": "$scene",
    "params": { "near": 0.1, "far": 0.9, "amount": 0.5 } }
  ```
- `PostRenderer` binds the resolved scene depth texture to texture unit 3 and sets
  `uDepthTex/uHasDepthTex/uDepthNear/uDepthFar`.
- `lastResolvedDepthSource` / `lastResolvedDepthTextureId` remain the JVM-assertable telemetry.
- Capabilities: `post.depthFade@1`, `pass.depthFade@1`.

---

## 2. Early-Z audit (opaque path)

- `blend: "opaque"` materials compile to `uAlphaMode = 0`; `MaterialRegistry`'s `discard` is guarded
  by `uAlphaMode == 1`, so the **opaque path contains no discard**.
- `RecolorPass` discard runs in `CAMERA_PIXEL_PASSES`, before depth/occluders — not the opaque pass.
- No `gl_FragDepth` writes exist in the current shaders.
- Alpha-test (`uAlphaMode == 1`) still uses `discard`; splitting it into a dedicated alpha-test
  pass is R4c if a package needs strict Early-Z on alpha-tested geometry.
- Opaque nodes are front-to-back sorted from R4a, maximizing Early-Z hits.

---

## 3. Why log depth is R4c

Logarithmic depth requires `gl_FragDepth`, which **disables Early-Z** on every depth-writing shader.
It must be added as a coherent, opt-in shader-wide variant (model/face-mesh/occluder/sprite/recolor)
with a documented Early-Z trade-off. R4b therefore keeps `depthMode: logarithmic` rejected rather
than silently ignoring it.

---

## 4. Tests

`Category8R4bDepthFadeUnitTest` (3 tests):

| Test | Covers |
|---|---|
| `depthFade_isRegisteredWithDepthParams` | Registry/defaults/capabilities |
| `depthFade_resolvesSceneColourAndDepthTextures` | `$scene` + `$depth` resolution and effect execution |
| `renderGraph_forwardsSceneDepthToDepthFadePass` | RenderGraph → PostRenderer depth wiring |

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R4bDepthFadeUnitTest" `
  --tests "com.example.Category8R4DepthEarlyZUnitTest" `
  --tests "com.example.Category8R3MsaaUnitTest" `
  --tests "com.example.Category8R2_2CaptureResolutionUnitTest" `
  --tests "com.example.Category8R1_2bMultiCameraUnitTest" `
  --tests "com.example.Category8R1_2ResourceBindingUnitTest" `
  --tests "com.example.Category8R2LiveCaptureOverlayUnitTest" `
  --tests "com.example.Category8R1RenderResourcesUnitTest" `
  --tests "com.example.Category8R0ContractLockUnitTest" `
  --console=plain --offline
```

Expected focused: R4b **3** + R4 5 + R3 4 + R2.2 3 + R1.2b 6 + R1.2a 6 + R2 5 + R1 15 + R0 9 =
**56/56**. Full suite expected **441/441** (previous 438 + 3 R4b tests).

Device gates: `depthFade` visual output against the scene depth, D24S8 readback, Early-Z enabled on
the opaque pass, overdraw counters.

---

## 5. Remaining

| Item | Phase | Status |
|---|---|---|
| Logarithmic depth shader variant | R4c | Done — [`category8_r4c_log_depth_alpha_test.md`](category8_r4c_log_depth_alpha_test.md) |
| Alpha-test split / discard-free alpha-tested geometry | R4c | Done — same record |
| TAA + velocity | R5 | Pending |
| OIT / FP16 / ASTC / sRGB / telemetry / GLES guard | R6 | Pending |

---

## 6. Source map

| Change | File |
|---|---|
| `depthFade` registry/params/shader | `engine/render/PostRenderer.kt` |
| Depth texture binding to unit 3 | `engine/render/PostRenderer.kt` |
| `post.depthFade@1`, `pass.depthFade@1` | `engine/pkg/CapabilityRegistry.kt` |
| Tests | `app/src/test/java/com/example/Category8R4bDepthFadeUnitTest.kt` |
