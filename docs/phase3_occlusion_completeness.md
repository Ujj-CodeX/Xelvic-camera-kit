# Phase 3 — Occlusion completeness

Execution record for **Phase 3** of the *Geometry & Head Binding* audit
([`docs/geometry_head_binding_audit.html`](geometry_head_binding_audit.html), Section 06), built on
Phase 0–2.

Phase 3 closes the visible occlusion gaps without changing the nine-stage pass order, the depth-only
colour mask, the procedural ellipsoid LODs or the ear/temple box adapter.

## 1. Deterministic, restorable GL state

`OccluderPass.beginPass` now captures the incoming state and forces a deterministic depth-only
state:

| State | During the occluder pass |
|---|---|
| Depth test | enabled |
| Depth func | `GL_LEQUAL` |
| Depth mask | enabled (depth write) |
| Colour mask | all channels off |
| Blend | disabled |
| Cull face | disabled (both sides write depth) |
| Front face | `FacePoseAdapter.glFrontFaceForCamera(frontFacing)` |

`endPass` restores **depth func, depth test, depth mask, colour mask, blend enable, cull enable,
cull mode and front face** from the captured snapshot. This removes the previous leak where an
occluder inherited the depth func/blend/cull state of the preceding node.

Telemetry is exposed for the JVM state-assertion test:
`lastDepthFuncBefore/During/After`, `lastDepthTestBefore/During/After`,
`lastBlendEnabledBefore/During/After`, `lastCullFaceEnabledBefore/During/After`,
`lastCullFaceModeBefore/After`, `lastDepthMaskBefore/During/After`,
`lastFrontFaceBefore/During/After`, `lastColorMaskBefore/During/After`.

## 2. Nose-bridge occluder

New occluder shape `"noseBridge"`: a small depth-only **box** (the existing box mesh) anchored to
the `nose_bridge` anchor. The compiler supplies default full-size radii
`[0.18, 0.22, 0.14]` FW when `radiiFW` is absent, and requires `anchor: "nose_bridge"`.

The audit allowed either a nose sub-region of the canonical mesh or a small box anchored to the
bridge; the box keeps Phase 3 additive and avoids pre-empting Phase 4's per-part geometry work. A
prop mounted on the nose in the same face-local frame sits in front of the box's front face, so the
relationship is pose-invariant (verified across pitch −60°, 0°, +60°).

## 3. Custom glTF occluder mesh

New occluder shape `"customMesh"`:

```json
{
  "id": "custom_occ",
  "type": "occluder",
  "shape": "customMesh",
  "anchor": "forehead",
  "asset": "occ_mesh",
  "material": "mat_occ"
}
```

with an asset of `"type": "model"` and a material `{ "template": "occluder@1" }`.

- `GlbLoader` parses the asset; `OccluderPass.renderCustomMesh` caches the loaded model per asset
  path and draws every mesh depth-only with the node MVP.
- The geometry is treated as asset-local: glTF node TRS inside the occluder asset is intentionally
  not applied (an occluder mesh is authored in its own local frame). Documented limitation.
- `PackageValidator` and `Compiler` fail closed when the asset is missing/not a model or when the
  material is not `occluder@1`.
- GL resources are tracked through `GlResourceOwner` and released with the pass.

`MaterialRegistry.isTemplateSupported` and the validator's supported-template set now include
`occluder@1`.

## 4. Unified depth format

`GlDepthFormat.INTERNAL_FORMAT = GL_DEPTH_COMPONENT24` and `BYTES_PER_PIXEL = 4` are the single
source of truth used by:

- the live surface (`XelvicGlSurfaceView`),
- the scene composition surface (`CompositionSurface`),
- the render-target pool (`RtPool`, including its memory accounting),
- the offscreen photo FBO (`OffscreenRenderer`).

`RtPool.resolveTargetRef` and its `ResolvedTarget` return type were **removed**: the audit flagged
its `$scene` depth lease as dead (no call site). Named targets are still acquired through
`acquireNamed`, which is what `RenderGraph`/`RegionMaskPass` actually use.

## 5. Velocity flag

Explicitly **out of scope**. There is no TAA/velocity buffer in the engine, so a
`writeVelocity`/`discardVelocity` flag would be inert. Per the audit's default recommendation it is
not added until TAA is scheduled.

## 6. Tests

`Phase3OcclusionCompletenessUnitTest` covers:

- forced state during the pass and exact restoration on `endPass` (both camera mirror modes);
- `noseBridge` validation, default radii, anchor contract, and pose-invariant prop/occluder
  relative placement across pitch extremes;
- a custom-mesh occluder manifest validates/compiles, loads its glTF geometry through `GlbLoader`,
  and fails closed on a missing/wrong-type asset or wrong material template;
- unknown occluder shapes fail closed while a missing shape keeps the historical ellipsoid default;
- the unified D24 format and 4-byte depth accounting;
- capability advertising.

Existing `FaceMeshOccluderParityUnitTest`, pass-order, and render-graph tests remain the regression
guard for the nine-stage order and face-mesh occluder parity.

## Acceptance criteria (audit Section 06, Phase 3)

| Criterion | Status |
|---|---|
| Optical parity: glasses temples and crown backs disappear behind the head at ±40° yaw with no forehead clipping | Geometry/state paths implemented; **on-device capture outstanding** |
| Nose-bridge test: a prop placed on the nose is correctly occluded across pitch extremes | Covered by `Phase3OcclusionCompletenessUnitTest` (pose-invariant relative placement, ±60°) |
| A custom-mesh occluder package validates, renders, and is covered by a regression test | Covered — validator/compiler + GlbLoader geometry-load test |
| Depth state is identical before and after every occluder draw; a GL-state assertion test passes | Covered — captured/restored telemetry test |
| Live, photo and video paths share one depth format; `FaceMeshOccluderParityUnitTest` stays green | D24 via `GlDepthFormat` in live/pool/photo; full-suite run pending |

## Deliberate non-goals

- No change to the nine-stage pass order, the depth-only colour mask, the ellipsoid LODs, or the
  ear/temple box adapter.
- No glTF node-hierarchy TRS for custom occluder meshes.
- No TAA velocity flag.
- Device capture at ±40° yaw remains a release gate; JVM tests prove contracts and math only.
