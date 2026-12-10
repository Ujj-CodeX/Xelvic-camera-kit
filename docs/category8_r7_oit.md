# Category 8 R7 — Four-layer order-independent transparency (OIT)

Execution record for **R7**, the phase that completes the R6 remainder item **A6.1** of the Snap
Category 6 audit ([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1). R6
shipped with OIT as a documented, deliberate remainder
([`category8_r6_hardening.md`](category8_r6_hardening.md), §6); R7 implements it.

**Status:** R7 implemented. Four-layer depth-peel OIT, opt-in per scene camera via
`cameras[].oitLayers`. When no camera opts in, transparency keeps the untouched R0
`renderOrder` + z sort, so the OIT-off baseline is unchanged by construction.

> **Device correction (2026-12-09):** the first physical-device run failed every peel variant to
> compile — the injected `uniform vec2 uOitInvViewport;` landed before the shader's own default
> float precision. It is now `uniform highp vec2`, and OIT fails closed when a peel variant is
> missing. See [`category8_device_regression_p1.md`](category8_device_regression_p1.md) §1–2.

Focused verification: **7/7** (`Category8R7OitUnitTest`). Full suite: **480/480** (64 + 1 classes).

---

## 1. Scope

| Capability | R7 |
|---|---|
| Opt-in | `renderGraph.cameras[].oitLayers: [layerName…]` (non-empty = on) |
| Layer budget | 4 (`OitPolicy.MAX_LAYERS`) |
| Peel targets | 4 × (RGBA8 colour + D24 depth), allocated at the scene viewport size |
| Peel reference | Pass 0 peels against the sampleable scene depth texture; pass `i` against layer `i-1` |
| Peel rule | Pass 0 keeps `z < prev - bias`; pass `i>0` keeps `z > prev + bias` |
| Shader variants | Fragment-only injection on unlit / lambert / pbr (`programUnlitOit` …) |
| Composite | Farthest→nearest, `GL_SRC_ALPHA`/`GL_ONE_MINUS_SRC_ALPHA` (`over`) |
| Eligibility | Node type `model`/`sprite`, blend not additive/multiply/screen/overlay/softlight, `node.layer ∈ oitLayers` |
| Fallback | OIT off, unavailable, or targets unallocated → the R0 sorted pass runs unchanged |
| Validator | `oitLayers` accepted only on `$scene`, canonical graph, `depthTexture: true`, no `depthMode: log` |
| Capability | `render.oit@1` |

---

## 2. Depth-peel design

Four layer targets are allocated lazily for the current scene viewport and are released when the
size, the scene depth texture, or the GL context changes.

Each pass renders the eligible transparent props into its own layer target with:

- blending **off** — a layer stores one fragment per pixel, not an accumulation;
- depth test **on** (`GL_LESS`) with depth writes **on** — the nearest kept fragment wins and its
  window depth becomes the next pass's reference;
- culling left to the material, so a single-sided translucent prop contributes its visible surface,
  exactly as the sorted pass did. OIT changes *which* translucent pixels survive, not which faces
  exist.

The fragment shader discards everything the pass does not own (`MaterialRegistry.buildOitFragmentShader`):

```glsl
if (uOitEnabled == 1) {
    float oitPrev = texture(uOitPrevDepth, gl_FragCoord.xy * uOitInvViewport).r;
    if (uOitPass == 0) {
        if (gl_FragCoord.z >= oitPrev - 1e-5) discard;   // keep only what is in front of the opaque scene
    } else {
        if (gl_FragCoord.z <= oitPrev + 1e-5) discard;   // keep only what is strictly behind the last layer
    }
}
```

The strict inequality in `i>0` is what makes the peel correct: the surface written into layer `i-1`
compares equal to the reference it just wrote, so it is discarded and cannot be peeled twice. The
bias absorbs the 24-bit quantization of the layer depth targets, where a re-drawn fragment can read
back marginally nearer than it wrote. `OitPolicy.keepFragment` is the CPU mirror of this rule and is
asserted directly by the tests.

**Composite.** `OitRenderer.composite` walks the layers from farthest (index 3) to nearest (index 0)
with `src * a + dst * (1 - a)`, which reproduces the exact back-to-front sum for straight-alpha
layers and leaves opaque pixels untouched wherever no layer wrote. Layer targets hold straight
(non-premultiplied) alpha, matching what the material fragment shaders output.

The composite binds the framebuffer the scene pass is currently drawing into — the MSAA target when
MSAA is active, otherwise the resolve target — so an active MSAA resolve cannot overwrite the
composited result.

---

## 3. When a node is peeled

`OitPolicy.isEligibleNode` requires all three of:

1. **Type** — `model` or `sprite`. These are the two render paths that carry peel variants. Face
   mesh, eye colour, recolor and overlay nodes are overlay surfaces; they keep the sorted pass.
2. **Blend** — anything except `additive`/`multiply`/`screen`/`overlay`/`softlight`. Those blend
   equations are not order-dependent in the same way, and the peel pass renders with blending
   disabled, so peeling them would *change* their result. They stay in the sorted pass with their
   own GL blend state.
3. **Layer** — `node.layer ∈ cameras[].oitLayers`. A prop on any other layer keeps the R0 sort,
   which is what makes the feature genuinely opt-in per layer rather than per scene.

Eligible props are rendered once per peel layer and are then **skipped** by the sorted
`TRANSPARENT_NODES` pass; ineligible props still render there, after the composite.

---

## 4. RenderGraph wiring

- The peel runs inside the existing `TRANSPARENT_NODES` stage — no new pass stage is added, so the
  canonical 9-stage graph is unchanged.
- Activation (`lastOitActive`) requires: an explicit scene camera with a non-empty `oitLayers`, and
  a non-zero scene depth texture id. It does not require the targets to allocate successfully —
  that is decided by `OitRenderer.ensureTargets` on the GL thread.
- If the targets cannot be allocated (no GL context, unsupported format, FBO incomplete), the peel
  is skipped, `lastOitResolved` stays false, and the sorted pass renders every transparent node —
  the same code path as a package that never opted in.
- Layer targets, the composite program and the fullscreen quad are registered with
  `GlResourceOwner` and released by `release`; `onContextLost` drops every id and the targets are
  rebuilt on the next frame.

---

## 5. Validator and capability

`renderGraph.cameras[].oitLayers` accepts an array of at most four layer names. Non-empty arrays
fail closed unless:

- the camera target is `$scene`;
- the manifest declares no custom `passes` array (canonical 9-stage graph);
- the `$scene` target declares `depthTexture: true` (the peel's first reference layer) — which also
  excludes MSAA on `$scene`, since R4 rejects that combination;
- the camera does not use `depthMode: log` (log programs write `gl_FragDepth`, while the peel
  compares `gl_FragCoord.z`).

Each entry must be a non-empty, unique, declared layer that the camera itself renders. An explicit
empty array means "off" and is accepted.

`render.oit@1` is advertised in `CapabilityRegistry`.

---

## 6. Telemetry

| Signal | Meaning |
|---|---|
| `RenderGraph.lastOitActive` | The scene camera opted in and the scene depth texture exists |
| `RenderGraph.lastOitResolved` | The peel ran and composited this frame |
| `RenderGraph.lastOitDrawCount` | Eligible-transparent draws issued across all peel passes |
| `RenderDiagnostics.oitLayers` | Layers composited this frame (0 when OIT is off or fell back) |

The HUD line gains an `OIT: 4L` / `OIT: off` field next to the AA and TAA entries.

---

## 7. Tests

`Category8R7OitUnitTest` (7 tests):

| Test | Covers |
|---|---|
| `oit_parsesValidatesAndAdvertises` | `oitLayers` compiles into the camera, validator accepts, `render.oit@1` |
| `oitValidatorFailsClosedOnUnsupportedCombinations` | depthTexture, canonical, 4-layer cap, duplicates, empty name, undeclared layer, unselected layer, log depth, MSAA, non-scene target |
| `oitPolicy_peelsOnlySelectedLayersWithOrderDependentBlends` | Node-type, blend and layer eligibility; empty opt-in peels nothing |
| `oitPolicy_assignsNearestSurfaceFirstWithoutRepeeling` | Layer assignment nearest→farthest; a peeled surface is not peeled again |
| `oitLayerBudget_isCappedAtFour` | `resolveLayerCount` clamps to 0–4 |
| `renderGraph_activatesOitOnlyWithExplicitCameraAndSceneDepth` | Activation gate, headless fallback, diagnostics honesty |
| `renderGraph_leavesTheR0SortedBaselineUntouchedWhenOitIsOff` | OIT-off renders the same transparent props through the sorted pass |

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R7OitUnitTest" `
  --console=plain --offline
```

Expected focused: **7/7**. Full suite expected **480/480** (previous 473 + 7 R7 tests).

---

## 8. Acceptance mapping

| Criterion (A6.1) | R7 status |
|---|---|
| OIT resolves overlapping transparent props order-independently | Met — depth peel, 4 layers, composite independent of node order; device gate `R7-oit` |
| OIT-off output matches the R0 baseline | Met — `oitLayers` absent/empty leaves the sorted path untouched; no shader or target is selected |
| Opt-in per render target (`oitLayers`) | Met — per camera, per layer; non-selected layers keep the sorted pass |
| Four-layer budget | Met — `OitPolicy.MAX_LAYERS = 4`, enforced by the validator |
| `render.oit@1` advertised | Met |

---

## 9. Remaining risks / device gates

- **Peel correctness on hardware** is the load-bearing unknown: the discard test, 24-bit depth
  quantization and the epsilon, and layer-target FBO completeness are all GPU behaviours. Gate
  `R7-oit` covers order-independence, the ≤ 4 layer budget and the OIT-off golden comparison.
- **Cost.** Four extra RGBA8 + D24 targets at the scene resolution plus up to `4 × eligible props`
  draws. Bandwidth and frame time are unmeasured; the feature is opt-in per layer for that reason.
- **No OIT + TAA interaction testing.** Transparent props carry velocity alpha 0, so TAA already
  excludes them from history; the combination is allowed but unmeasured on device.
- A convex single-sided translucent prop contributes one peeled surface per silhouette, matching the
  sorted pass. Peeling front *and* back surfaces would need culling disabled for the peel and would
  change OIT-on output beyond the audit contract.

---

## 10. Source map

| Change | File |
|---|---|
| Peel policy: layer budget, eligibility, discard mirror | `engine/render/OitPolicy.kt` |
| Layer targets, peel state, composite | `engine/render/OitRenderer.kt` |
| Peel shader variants and uniform binding | `engine/render/MaterialRegistry.kt` |
| Peel passes, eligibility partition, telemetry, HUD field | `engine/render/RenderGraph.kt` |
| Peel params on the draw paths | `engine/render/SpriteRenderer.kt`, `ModelRenderer.kt` |
| `oitLayers` gates | `engine/pkg/PackageValidator.kt` |
| `render.oit@1` | `engine/pkg/CapabilityRegistry.kt` |
| Gate `R7-oit` | `engine/render/DeviceGoldenGates.kt` |
| Tests | `app/src/test/java/com/example/Category8R7OitUnitTest.kt` |
