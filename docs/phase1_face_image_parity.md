# Phase 1 — 2D Face Image parity

Execution record for **Phase 1** of the *Geometry & Head Binding* audit
([`docs/geometry_head_binding_audit.html`](geometry_head_binding_audit.html), Section 06), built on the
Phase 0 contract ([`phase0_contract_lock.md`](phase0_contract_lock.md)).

Phase 1 makes the 2D Face Image (`node.sprite@1`) behave like the documented Snap object on every
control a creator can set. It adds no geometry, anchor or occluder behaviour and changes nothing for
packages that do not set the new fields (the Phase 0 baseline remains byte-identical and asserted).

## Scope and status

| # | Control | Implementation |
|---|---|---|
| 1 | **Align to Camera** (`full` / `yAxis`) | `CompiledNode.alignToCamera`, parsed by `Compiler.parseAlignToCamera`, applied by `SceneEvaluator.applyBillboard` |
| 2 | **Stretch Mode** (`stretch` / `fit` / `contain` / `cover` / `tile`) | `CompiledAsset.width/height` (compile-time header read via `ImageDimensions`), `SpriteRenderer.computeSpriteLayout` |
| 3 | **Pivot Presets** | `CompiledNode.PIVOT_PRESETS` / `pivotForPreset`, mapped onto the existing continuous `[0..1]²` `spritePivot` |
| 4 | **Flip H/V** | `spriteFlipH` / `spriteFlipV`, applied as a mirrored UV window (GL) and an equivalent canvas/raster mirror (CPU) |
| 5 | **Overlay / SoftLight blend** | `SpriteRenderer.glBlendModeFor` + exact-equation CPU mirror in `OffscreenRenderer.blendSinglePixel` |
| 6 | **Local rotation** | `Compiler.parseNodeRotation` (`transform.rotation`: degrees, Euler XYZ, or quaternion), composed into the sprite's local matrix |
| 7 | **Reference package** | `app/src/main/assets/filters/ref_face_image_parity` exercises every control |
| 8 | **Capability registry** | `blend.overlay@1` and `blend.softLight@1` re-advertised (Phase 0 withheld them) |

## 1. Align to Camera

`alignToCamera` accepts `"off"` (default), `"full"` (spherical billboard) and `"yAxis"` (cylindrical
billboard). `true` aliases `full`; `"billboard"`, `"spherical"`, `"cylinder"`, `"y"` are accepted
spellings. Unknown values fail `PackageValidator` and `Compiler`.

`SceneEvaluator` composes a billboard root node as `B · L_pivot`, where `L_pivot` is the node's local
rotation/scale/pivot-offset and `B` is:

- `full` — identity basis, so the quad is screen-facing.
- `yAxis` — a rotation about camera +Y by `atan2(pose[8], pose[10])`, the head's yaw read from the
  pose matrix's forward (+Z) column. There is no Euler reconstruction, so pitch ±90° cannot produce
  gimbal lock.

The engine's scene layer renders **in camera space** (the view is identity; `FacePoseAdapter`
composes the pose and `createCameraProjection` applies the only projection/mirror). There is no
separate view-rotation matrix to thread into `SceneEvaluator`, so the camera-space basis above *is*
the view-facing basis. The live GL path and `OffscreenRenderer` both evaluate the same
`SceneEvaluator` matrices, so the billboard orientation cannot diverge between preview and still.

The anchor is **face-local** and is mapped through the head pose (`M · anchor`), not added to the
pose translation. The pivot offset is added in the billboard basis (`M · anchor + B · pivotOffset`),
so a non-centre pivot keeps its named corner on the anchor. The previous draft added only the
translation, which made a billboarded sticker slide off its anchor at oblique yaw and also dropped a
non-centre pivot; regression tests check ±40° yaw, ±30° pitch, full roll and the pivot offset.

Billboard applies to root nodes. A child node is still composed from its parent's world matrix (a
billboard child is future work; no reference package uses one).

## 2. Stretch Mode

Intrinsic texture dimensions are read from the PNG/JPEG header at compile time (`ImageDimensions`)
and stored on `CompiledAsset`, so aspect is available to `SceneEvaluator` before the GL thread draws.
Unsupported/unreadable formats keep `0×0` and fall back to `stretch`.

`SpriteRenderer.computeSpriteLayoutInto` is the single geometry/UV source used by `SceneEvaluator`,
the GL sprite draw and the offscreen CPU fallback.

| Mode | Geometry (`sizeScaleX/Y`) | UV window |
|---|---|---|
| `stretch` (default) | exact `widthFW × heightFW` box | full `[0..1]²` |
| `fit` / `contain` | one axis shrinks uniformly so the image fits inside the box | full |
| `cover` | exact box | overflowing axis cropped symmetrically |
| `tile` | exact box | one tile tall; `uScale > 1` repeats horizontally; a single tile wider than the box is centre-cropped |

**Correction made in this phase:** an earlier draft scaled the geometry *and* narrowed the UV
window for `cover`, applying the correction twice and stretching the visible crop. `cover` now keeps
the declared box and only crops UVs; this is asserted by `Phase1FaceImageParityUnitTest` in both the
pure layout and the CPU fallback.

The GL draw receives the uploaded (tier-capped) texture dimensions for the flipbook half-texel inset
and the compiled intrinsic dimensions for the stretch layout (`layoutTexWidth/layoutTexHeight`), so a
downsampled upload cannot change the aspect used for fit/cover/tile.

## 3. Pivot presets

`pivotPreset` maps a named anchor point onto the continuous pivot. The numeric `pivot` array remains
the escape hatch and is used when no preset is supplied.

| Preset | Numeric pivot |
|---|---|
| `top_left` / `top_center` / `top_right` | `(0,1)` / `(0.5,1)` / `(1,1)` |
| `center_left` / `center` / `center_right` | `(0,0.5)` / `(0.5,0.5)` / `(1,0.5)` |
| `bottom_left` / `bottom_center` / `bottom_right` | `(0,0)` / `(0.5,0)` / `(1,0)` |

Names are case-insensitive and accept `-`, `_` or spaces (`top-left`, `middle`, `topleft`). The
preset and the numeric form produce identical world matrices (asserted).

`SceneEvaluator` folds the pivot offset into the sprite's local translation, so the anchor point
(the named corner) stays on the declared anchor while the quad centre shifts around it. The
offscreen CPU path derives the drawn rectangle's centre and half-extents from all four projected
quad edges, which is equivalent to its previous projected-origin/edge computation for an unrotated
quad and stays symmetric under perspective and local rotation. A regression test checks that
`top_left` places the anchor at the top-left corner and that a preset matches its numeric pivot
exactly.

## 4. Flip H/V

`flipH` / `flipV` (or `flip.horizontal` / `flip.vertical`) mirror the UV window: `u0 += uScale;
uScale = -uScale`, and the same for V. Geometry and pivot are untouched, so flip composes with every
stretch mode. GL renders the negative-scale UV window; the CPU path mirrors the canvas and mirrors
local UV sampling in the rasterizer. Flip parity is asserted end-to-end through the CPU fallback.

## 5. Overlay and SoftLight

GL ES 3.0 fixed-function blending cannot express the W3C Overlay/SoftLight formulas (both need a
per-channel destination read), so the sprite path uses documented approximations:

| Mode | GL factors | Equation (premultiplied source) |
|---|---|---|
| `overlay` | `(GL_SRC_COLOR, GL_ONE_MINUS_SRC_ALPHA)` | `out = (src·α)² + dst·(1−α)` |
| `softLight` | `(GL_DST_COLOR, GL_ONE)` | `out = dst·(1 + src·α)` |

`SpriteRenderer.blendOverlay` / `blendSoftLight` are the same equations in straight-alpha 0..1, and
`OffscreenRenderer.blendSinglePixel` uses them for the CPU fallback, including the matching alpha
equations. A bit-exact Overlay/SoftLight needs a destination-sampling pass and remains out of scope;
the `faceTexture@1` shader keeps its true W3C implementation. `CapabilityRegistry` advertises both
modes again because the sprite and CPU paths now implement them.

## 6. Local rotation

`transform.rotation` was previously parsed as identity. It now accepts:

- a number — rotation about Z in degrees (the natural 2D control);
- `[x, y, z]` — Euler XYZ degrees, composed as `qz · qy · qx`;
- `[x, y, z, w]` — a quaternion, normalized; a degenerate quaternion is rejected;
- `{"x": deg, "y": deg, "z": deg}` — the legacy Euler object form.

The quaternion is composed with behaviour-driven rotation slots exactly as before, and with a
billboard it stays in the screen-space local frame (head roll does not leak in).

## 7. Reference package

`app/src/main/assets/filters/ref_face_image_parity/manifest.json` is a real bundled package with
eight sprite nodes: `fit`, `cover`, `tile`, flip H+V with 15° local rotation, full billboard, Y-axis
billboard, Overlay blend, and SoftLight blend. It requires `blend.overlay@1` and
`blend.softLight@1` so capability negotiation is exercised too. `Phase1FaceImageParityUnitTest`
validates and compiles it and asserts each node's resolved control.

## 8. Tests

`Phase1FaceImageParityUnitTest` (Robolectric) covers:

- full billboard facing + `M · anchor` tracking at ±40° yaw, ±30° pitch and roll, including pitch
  ±90° for the Y-axis mode (no NaN / gimbal lock);
- stretch geometry/UV for every mode against a known 2:1 and 1:2 aspect;
- flip window composition;
- pivot preset ↔ numeric equivalence (world matrices identical);
- `transform.rotation` number / Euler / quaternion parsing and matrix composition;
- default values preserve the historical behaviour, and unknown values fail closed;
- Overlay/SoftLight GL factors, pure CPU equations, and end-to-end CPU-fallback pixels;
- CPU fit/cover box aspect, pivot corner placement, and flip parity;
- capability re-advertising and the reference package.

The Phase 0 baseline test was updated only for the intentional capability change
(`blend.overlay@1` / `blend.softLight@1` are now advertised). No reference package's compiled
configuration changes, so the committed baseline file is untouched.

### Test evidence (JVM/Robolectric, `:app:testDebugUnitTest --offline`)

- Focused Phase 1 suite: **20 tests, 0 failures**.
- Full suite: **42 classes / 339 tests, 0 failures, 0 errors, 0 skipped** (Phase 0 was 41 / 319).

One defect was found and fixed during this verification: `eulerDegreesToQuaternion` had the
`qz · qy` components transposed, so an Euler `[0, 0, 90]` produced a Y-axis rotation instead of a
Z-axis rotation. The corrected ZYX composition is covered by both the array and legacy-object forms.

## Acceptance criteria (audit Section 06, Phase 1)

| Criterion | Status |
|---|---|
| A reference package exercises every new control; visible on device and in the still path | Reference package added and asserted in the CPU still path; **on-device capture still outstanding** (see below) |
| GL and `OffscreenRenderer` CPU paths agree on size, pivot, flip and blend within one pixel / one blend step | Met — 20/20 `Phase1FaceImageParityUnitTest` (pure layout, CPU fallback pixels) |
| Packages that do not set the new fields render bit-identically to the Phase 0 baseline | Met — defaults are `stretch`, no flip, `align: off`, identity rotation; Phase 0 baseline unchanged and asserted |
| Billboard stable under ±40° yaw and full roll; no gimbal lock at pitch extremes | Met — billboard tests at ±40° yaw, ±30° pitch, roll, and pitch ±90° |

**Test-environment limit (unchanged):** the suite runs on the JVM/Robolectric with GL calls stubbed.
Passing tests prove the contracts and math, not GPU rendering. One device capture at the listed
angles is still required before Phase 1 is marked device-complete.

## Deliberate non-goals

- No destination-sampling pass for bit-exact Overlay/SoftLight.
- No billboard support for child nodes.
- No change to the flipbook/particle path, the unit quad, the anchor-offset path or the
  opacity/visibility pipeline.
- The CPU rasterizer used for Overlay/SoftLight does not rotate its sample grid; rotation is applied
  by the Canvas path for the other blend modes. A rotated Overlay/SoftLight sprite is therefore an
  approximation in the CPU fallback (the GL path is exact for the documented equations).
- The CPU fallback keeps its pre-existing 12 px minimum half-extent: sprites smaller than roughly
  24 px are enlarged in the fallback. That guard predates Phase 1 and is not changed here; the
  parity tests use sizes above it.
