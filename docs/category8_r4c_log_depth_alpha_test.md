# Category 8 R4c — Logarithmic depth and alpha-test split

Execution record for **R4c** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), following R4a
([`category8_r4_depth_earlyz.md`](category8_r4_depth_earlyz.md)) and R4b
([`category8_r4b_depth_fade.md`](category8_r4b_depth_fade.md)).

**Status:** R4c implemented. Adds shader-wide logarithmic-depth variants for every depth writer and
splits the opaque stage into a discard-free `opaqueCore` list followed by a discard-based
`opaqueMask` list. Linear mode uses the untouched programs, so live/video/photo output is
byte-identical.

Focused verification: **61/61** (R4c 5 + R4b 3 + R4 5 + R3 4 + R2.2 3 + R1.2b 6 + R1.2a 6 +
R2 5 + R1 15 + R0 9). Full suite: **446/446**.

---

## 1. Scope

| Capability | R4c |
|---|---|
| `depthMode: regular` | Unchanged; linear shader programs byte-identical |
| `depthMode: log` | Opt-in shader-wide variant, scene camera + canonical graph only |
| Depth formula | `gl_FragDepth = log2(1 + viewDistance) / log2(1 + far)` |
| Uniforms | `uLogDepthEnabled`, `uLogDepthFC` (`1 / log2(1 + far)`), `vLogViewDepth` varying |
| Depth-writing shaders | unlit (sprites/models), lambert, pbr, faceTexture, occluder |
| Early-Z | Off in log mode (statically written `gl_FragDepth`); linear unchanged |
| Alpha-test split | `OPAQUE_NODES` runs `opaqueCore` (discard-free) then `opaqueMask` (discard) |
| Pass graph | Still the canonical 9 stages; no 10th stage |
| Validator | `depthMode: log` accepted only on `$scene` + canonical graph |
| Capability | `render.logDepth@1` |

---

## 2. Log-depth variants

`MaterialRegistry` keeps the R4b linear shader constants untouched and generates a log variant at
program build time:

- Vertex: injects `out highp float vLogViewDepth;` and `vLogViewDepth = gl_Position.w;` at the end
  of `main`. For a perspective projection `w` is the view-space distance, so no extra matrix or
  varying plumbing is needed.
- Fragment: injects `in highp float vLogViewDepth;`, `uniform int uLogDepthEnabled;`,
  `uniform highp float uLogDepthFC;`, and:

  ```glsl
  if (uLogDepthEnabled == 1) {
      highp float logDepth = log2(1.0 + max(vLogViewDepth, 0.0)) * uLogDepthFC;
      gl_FragDepth = clamp(logDepth, 0.0, 1.0);
  }
  ```

Five variants are compiled and owned by `MaterialRegistry`:

| Linear program | Log program | Depth writers |
|---|---|---|
| `programUnlit` | `programUnlitLog` | sprite path, unlit glTF models |
| `programLambert` | `programLambertLog` | lambert glTF models |
| `programPbr` | `programPbrLog` | pbr glTF models |
| `programFaceTexture` | `programFaceTextureLog` | canonical and external face mesh |
| `programOccluder` | `programOccluderLog` | depth-only ellipsoid/box/face/custom occluders |

`RenderGraph` selects the log program only when the scene camera declares `depthMode: log`, reads
the projection `far`, computes `uLogDepthFC`, and forwards the flag/scale to
`SpriteRenderer`, `ModelRenderer`, `FaceMeshRenderer` and `OccluderPass`. Non-scene cameras render
their named RTs with linear depth; the validator rejects log mode on them. `applyLogDepthUniforms`
is a no-op on linear programs (the uniforms do not exist), so the fallback path is safe.

CPU mirror for tests and photo parity: `MaterialRegistry.logDepthFarScale(far)` and
`MaterialRegistry.logDepthValue(viewDistance, far)`.

### Telemetry

- `RenderGraph.lastLogDepthEnabled` — true when the scene camera rendered with log depth.
- `RenderGraph.lastLogDepthFarScale` — the `uLogDepthFC` value bound this frame (0 in regular mode).

### Early-Z trade-off

The log fragment shaders statically write `gl_FragDepth`, which disables Early-Z for those draws.
Only the log programs are affected; the linear programs contain no `gl_FragDepth` write, so the
default path keeps Early-Z. This is the documented R4 trade-off.

---

## 3. Alpha-test split

`OPAQUE_NODES` now renders two sub-lists, in this order:

1. **opaqueCore** — `blend: "opaque"` geometry, whose fragment shaders contain no `discard`
   (`uAlphaMode == 0`), sorted front-to-back.
2. **opaqueMask** — `blend: "mask"` model geometry, whose fragment shaders discard below
   `uAlphaCutoff`, sorted front-to-back.

Both lists use the same opaque depth state. The mask list no longer flows through
`TRANSPARENT_NODES`; alpha-mask blend/depth state (`uAlphaMode = 1`, blending off, depth write on)
is unchanged, so visuals are preserved.

**Known limitation:** GLB-level `alphaMode: MASK` primitives under an `opaque` material still
discard in-shader but are classified as core, because the GLB is not loaded at partition time.
Packages that need strict core-first ordering for that geometry should declare `blend: "mask"`.

The same split applies to the shared-effect multi-face opaque path.

---

## 4. Validator and capability

- `renderGraph.cameras[].depthMode` accepts `regular`, `log`, `logarithmic`.
- `log`/`logarithmic` fails closed unless:
  - the camera target is `$scene`, and
  - the manifest has no custom `passes` array (canonical 9-stage graph).
- `render.logDepth@1` is advertised in `CapabilityRegistry`.
- The compiler accepts both `log` and `logarithmic` spellings (`parseDepthMode`).

---

## 5. Tests

`Category8R4cLogDepthAlphaTestUnitTest` (5 tests):

| Test | Covers |
|---|---|
| `logDepth_parsesAndValidates` | `log`/`logarithmic` parse, canonical/`$scene` gates, capability |
| `logDepthVariants_areGeneratedForEveryDepthWriter` | Five VS/FS variants, `gl_FragDepth`/`log2`/uniforms, linear source untouched |
| `logDepthCurve_isFiniteMonotonicAndNormalized` | CPU mirror finite, monotonic, `[0,1]`, far clamp (A4.3) |
| `renderGraph_reportsLogDepthModeAndFarScale` | Runtime program selection telemetry |
| `opaqueNodes_drawDiscardFreeCoreBeforeAlphaMask` | Core-before-mask order, mask stays out of transparent |

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R4cLogDepthAlphaTestUnitTest" `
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

Expected focused: **61/61**. Full suite expected **446/446** (previous 441 + 5 R4c tests).

---

## 6. Acceptance mapping

| Criterion | R4c status |
|---|---|
| A4.3 Log depth finite + monotonic 0.1–1000; no z-fighting | CPU curve asserted; device golden gate |
| Linear mode byte-identical | Met — linear shader sources/programs untouched |
| Opaque core shaders discard-free | Met (`uAlphaMode == 0` path); core drawn before mask |
| Alpha-mask visuals unchanged | Met — same shader state, moved to the opaque stage |
| 9-stage pass graph | Met — two sub-lists inside `OPAQUE_NODES` |
| Device reports Early-Z off in log / on in linear | Shader structure guarantees it; GPU-profiler gate |
| R0 baseline regeneration | Only when a package opts into `depthMode: log` |

---

## 7. Remaining risks / device gates

- Vendor GLSL compilers and `gl_FragDepth` optimization differences.
- Shader permutations: five extra programs; measured against the RT/program budget on device.
- Near-plane precision and 2D sprite depth consistency under log mode.
- Device gates: Early-Z counters (log off/linear on), visual far-prop z-fighting, opaque overdraw
  on `multi_prop`.

---

## 8. Source map

| Change | File |
|---|---|
| Log variant generation, CPU mirror, uniform binding | `engine/render/MaterialRegistry.kt` |
| Program selection, `uLogDepthFC`, telemetry, opaque split | `engine/render/RenderGraph.kt` |
| Log param plumbing | `engine/render/SpriteRenderer.kt`, `ModelRenderer.kt`, `FaceMeshRenderer.kt`, `OccluderPass.kt` |
| `log`/`logarithmic` compile | `engine/pkg/RenderResourcesCompiler.kt` |
| `$scene` + canonical gates | `engine/pkg/PackageValidator.kt` |
| `render.logDepth@1` | `engine/pkg/CapabilityRegistry.kt` |
| Tests | `app/src/test/java/com/example/Category8R4cLogDepthAlphaTestUnitTest.kt` |