# Category 8 R4 — Depth and Early-Z (R4a)

Execution record for **R4a** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1).

**Status:** R4a implemented; focused verification pending. Sampleable D24/D24S8 depth on `$scene`,
`depthBuffer forceOn/Off`, `$depth` custom-pass reads and front-to-back opaque sorting. Log-depth
shader variants and alpha-test/Early-Z cleanup remain **R4b**.

---

## 1. Scope

| Capability | R4a |
|---|---|
| `depthBuffer: auto/forceOn/forceOff` on `$scene` | Honoured by the pool target |
| Sampleable depth texture (D24) | `RtPool` depth-texture attachment; `sceneDepthTexId` |
| D24S8 combined depth/stencil | `stencil: true` on `$scene` |
| `$depth` pass reference | Parsed and resolved to the scene depth texture; telemetry |
| Front-to-back opaque order | Opaque nodes sort by camera-space z (near first) |
| Occluder depth-only behavior | Unchanged (R0 parity) |
| Log depth | **R4b** |
| Alpha-test / discard Early-Z cleanup | **R4b** |

`depthTexture`/`stencil` are accepted only on the `$scene` target; `depthTexture` + MSAA is rejected
in R4a. `depthMode: logarithmic` remains rejected.

---

## 2. Execution details

- `CompiledRenderTarget.depthBuffer` selects `withDepth`; `depthTexture` selects a
  `GL_DEPTH_COMPONENT24` texture instead of a renderbuffer; `stencil` selects
  `GL_DEPTH24_STENCIL8` and the depth/stencil attachment point.
- `CompositionSurface.ensureSceneFbo` builds the `$scene` target from those flags and exposes
  `currentSceneDepthTextureId`.
- `RenderGraph.render(..., sceneDepthTexId)` forwards the depth texture to custom passes.
- `PostRenderer` resolves `$depth` and records `lastResolvedDepthSource` /
  `lastResolvedDepthTextureId`; an unresolved `$depth` read fails closed on GL.
- Opaque nodes are insertion-sorted front-to-back by `worldMatrices[14]` (nearer first), with
  `renderOrder` as the tie-break, in both the main pass and the multi-camera prepass.

---

## 3. Tests

`Category8R4DepthEarlyZUnitTest` (5 tests):

| Test | Covers |
|---|---|
| `rtPool_depthTextureAndStencilAttachments_areRecorded` | Depth texture vs RBO, D24S8, byte accounting |
| `sceneDepthControls_parseAndValidate` | forceOff/forceOn, texture/stencil, validator gates, capabilities |
| `depthReference_resolvesTheSceneDepthTexture` | `$depth` parse/resolution telemetry |
| `renderGraph_forwardsSceneDepthTextureToCustomPasses` | RenderGraph → PostRenderer wiring |
| `opaqueNodes_renderFrontToBackByCameraSpaceZ` | Opaque sort order |

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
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

Expected focused: R4 **5** + R3 4 + R2.2 3 + R1.2b 6 + R1.2a 6 + R2 5 + R1 15 + R0 9 = **53/53**.
Full suite expected **438/438** (previous 433 + 5 R4 tests).

---

## 4. Acceptance mapping

| Criterion | R4a status |
|---|---|
| A4.1 `depthBuffer forceOff/forceOn` | **Met in code** (device gate) |
| A4.2 Depth texture sampleable by passes | **Partial** — texture/allocation/binding available; no allow-listed effect consumes it yet |
| A4.3 Log depth finite/monotonic 0.1–1000 | **R4b** |
| A4.4 Opaque overdraw reduction ≥20% | Front-to-back sort met; device counter gate |
| A4.5 No discard in opaque shaders / Early-Z | **R4b** (alpha-test discard remains) |
| A4.6 Occluder parity | Met (unchanged) |

---

## 5. R4b / next

- Logarithmic depth (requires a shader depth write; conflicts with Early-Z, so opt-in).
- Alpha-test split / discard-free opaque pass.
- A depth-consuming allow-listed post effect to exercise `$depth` end-to-end.
- Device Early-Z counters and overdraw measurement.

---

## 6. Source map

| Change | File |
|---|---|
| D24 / D24S8 formats | `engine/render/GlDepthFormat.kt` |
| Depth texture / stencil attachment | `engine/render/RtPool.kt` |
| `$depth` grammar | `engine/render/PassGraph.kt` |
| `$depth` resolution + telemetry | `engine/render/PostRenderer.kt` |
| `sceneDepthTexId` forwarding | `engine/render/RenderGraph.kt` |
| `$scene` depth config + `currentSceneDepthTextureId` | `engine/render/CompositionSurface.kt` |
| Front-to-back opaque sort | `engine/render/RenderGraph.kt` |
| Validator depth gates | `engine/pkg/PackageValidator.kt` |
| `render.depthTexture@1`, `render.depthStencil@1` | `engine/pkg/CapabilityRegistry.kt` |
| Tests | `app/src/test/java/com/example/Category8R4DepthEarlyZUnitTest.kt` |
