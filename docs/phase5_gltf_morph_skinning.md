# Phase 5 — glTF morph targets and skinning

Execution record for **Phase 5** of the *Geometry & Head Binding* audit
([`docs/geometry_head_binding_audit.html`](geometry_head_binding_audit.html), Section 06), built on
Phase 0–4.

Phase 5 gives head-attached glTF props blendshape morphing and skeletal binding, plus a targeted
glTF conformance pass. The GGX/Smith/Fresnel BRDF, ACES, IBL, TRS animation player and manifest LOD
tiers are untouched.

## 1. Morph targets

`GlbLoader` now parses:

- `primitive.targets` `POSITION` deltas (clipped to [GlbLoader.MAX_MORPH_TARGETS] = 8);
- `mesh.weights` defaults;
- `mesh.extras.targetNames`.

`ModelRenderer` applies weighted position deltas **on upload** (the audit permits shader or upload
application) into a separate dynamic position VBO, so only positions are rewritten per frame. The
CPU helper [GlbMorph.computePositions] writes into a reusable array; weights are resolved by
[GlbMorph.computeWeights] into a reusable per-mesh array — no per-frame heap allocation.

Manifest binding:

```json
"morphWeights": [
  { "target": 0, "signal": "face.blend.jawOpen", "scale": 1.0, "offset": 0.0 },
  { "target": 1, "signal": "face.blend.mouthSmileLeft", "scale": 0.5 }
]
```

- Signals are resolved to the existing `SignalBus` slots; `face.blend.*` names also add the
  blendshape to the tracker's requested set.
- Unknown signals, targets outside 0..7, more than 8 bindings, non-model nodes and non-finite
  scale/offset fail validation/compilation.
- `NORMAL`/`TANGENT` morph deltas are parsed only where needed for validation; position morphing is
  the applied path.

## 2. Skinning

`GlbLoader` now parses:

- `skins` (`joints`, `inverseBindMatrices`);
- `JOINTS_0` (ubyte/ushort) and `WEIGHTS_0` (float or normalized ubyte/ushort);
- node `skin` index.

`GlbMesh` uploads JOINTS_0/WEIGHTS_0 into a separate interleaved skin VBO; the PBR and Lambert
vertex shaders add attributes 3/4 and a `uJoints[32]` palette. `ModelRenderer`:

1. computes each glb node's **root-relative** matrix (`rootRelativeMatrix`) alongside its
   model-space world matrix;
2. builds `jointRootRelative * inverseBindMatrix` per joint into a reusable palette;
3. uploads the palette with `uHasSkin = 1`.

`GlbSkinning.computePalette`, `skinPosition` and `skinNormal` are the shared CPU math used by the
tests and available for other fallbacks. The acceptance's two-bone case (e.g. fox ears) is the
ordinary N-bone path with two weighted joints.

## 3. glTF conformance pass

| Item | Status |
|---|---|
| Sparse accessors | Implemented for float accessors and index accessors (base bufferView optional) |
| Samplers | Parsed and applied per image on upload (NEAREST/LINEAR + mipmap variants; CLAMP/REPEAT/MIRROR) |
| TEXCOORD_1 | Retained (Phase 4 `cpuTexCoordSets`); the static PBR path still samples UV0 |
| uint32 indices | Preserved as `IntArray`; IBO uses `GL_UNSIGNED_INT` when values exceed 16 bits |
| Matrix-authored nodes | Parsed into `GlbNode.baseMatrix`; used as the local matrix (TRS animation on a matrix node is not applied) |
| URI images | `data:` URIs and relative-file URIs are decoded |
| TANGENT / COLOR_0 | Not consumed; no shader path needs them |
| Primitive modes other than triangles | Still unsupported |

## 4. Budgets

- **Joints:** engine cap **32** (a GLES 3.0 matrix-palette budget, safely inside Snap's <100
  guidance). The loader clips joint lists and sets `GlbModel.jointBudgetExceeded`.
- **Morph targets:** cap **8**; the loader clips and sets `GlbModel.morphBudgetExceeded`.
- **Manifest bindings:** `CompiledNode.MAX_MORPH_BINDINGS = 8`, validated by the Compiler and
  `PackageValidator`.

## 5. Tests

`Phase5GlbMorphSkinningUnitTest` covers:

- morph weight resolution and position deltas (including defaults);
- compile-time morph binding resolution, blendshape request propagation and fail-closed cases;
- a synthetic two-bone glTF skin: JOINTS/WEIGHTS/IBM parsing, joint palette composition, blended
  position and normal skinning;
- synthetic GLB conformance fixtures: sparse accessor override, uint32 index preservation,
  sampler mapping and matrix-authored nodes;
- joint/morph budget clipping;
- Phase 5 capability advertising.

The fixtures are synthetic GLB files written by the test; no device/GL context is required.

## Acceptance criteria (audit Section 06, Phase 5)

| Criterion | Status |
|---|---|
| A two-bone prop tracks left/right forehead regions independently | Skinning pipeline + blended two-bone math covered; on-device capture outstanding |
| A morph-target prop follows jawOpen or mouthSmile* with no per-frame allocation | Met in the GL/EGL path via upload-time morphing and reusable buffers; focused tests cover the math and binding |
| Conformance fixtures for sparse accessors, samplers and uint32 indices load correctly | Met — synthetic GLB fixtures |
| Static PBR oracle tests and TRS animation tests remain green | Full-suite run pending |
| Joint and morph counts validated against the package budget | Met — loader caps/flags + compiler binding budget |

## Deliberate limitations

- The documented CPU model fallback still draws the static mesh (no morph/skin); the still-photo
  EGL path uses the GL pipeline and does apply both.
- Skinning applies to PBR/Lambert materials; unlit skinned meshes are not skinned.
- TANGENT/COLOR_0 are not consumed, and non-triangle primitive modes remain unsupported.
- Sparse JOINTS_0/WEIGHTS_0 accessors are not expanded (sparse POSITION and indices are).
- Device capture at the listed angles remains a release gate.
