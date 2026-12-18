# BUG-05 — Scaled post pass corruption (viewport, mask binding/orientation)

- **Date:** 2026-12-18
- **Status:** **Headless fix complete and green.** Device verification outstanding.
- **Scope:** P4.1 scaled beauty path (`PostRenderer.renderPass` reduced-resolution temp + full-res
  composite). No filter package, tier-policy, or BUG-01/03/04 changes.

## 1. Symptoms and reproduction

`Category9Bug05ScaledPostViewportUnitTest` (software GLES shadow, 128×96 asymmetric source with a
bright top-right quadrant and a top-left checkerboard mask probe) failed two assertions:

1. `scaledOutputIsMaskAlignedWhenMaskIsSupplied` — line 334: top-left (`mask=1`) did not differ
   from the base.
2. `oneX_zeroPointFiveX_and_zeroPointTwoFiveX_preserveAsymmetricContent` — line 213: at scale 0.5
   the maximum block difference from the 1.0× reference was **34.270752**.

## 2. Verified causes and fixes

### 2.1 Destination viewport / framebuffer ownership (production)

`drawGlPostNode` inherited the caller's full-resolution viewport when drawing into the reduced
`RtPool` temp FBO, cropping/stretching the fullscreen quad. The working-tree fix now binds
`GL_FRAMEBUFFER` and explicitly sets viewport, depth/blend/cull/color-mask state, program and
quad VAO on every post draw. Verified in the software-GL draw records:

- scaled `POST` draw: 64×48 FBO, viewport `[0, 0, 64, 48]`;
- `COMPOSITE` draw: 128×96 FBO, viewport `[0, 0, 128, 96]`.

### 2.2 Mask binding and orientation (production + test harness)

- **Orientation:** the mask target is uploaded top-down (`RegionMaskPass` GPU upload uses
  `uFlipY = -1`), matching `FS_POST`'s `viewUv = (x, 1 - v)` sample. `FS_SCALED_COMPOSITE`
  sampled `uMaskTex` with the scene's bottom-up `vTexCoord`; it now samples the same `viewUv`.
- **Binding:** `renderPass` only acquired a skin/region mask when `faceState.isVisible`. With a
  supplied/pre-populated `$mask:skin` target in `RtPool` (and during face fade-out on device), the
  composite received `maskTexId = 0` and applied the effect unmasked. A debug run confirmed the
  composite bound textures `[base, effect, 0]`. `renderPass` now also binds an existing named
  `$mask:<id>` target when the face state is not visible (`evaluateMaskToRtPool` still skips
  re-evaluation while `!faceState.isVisible`). Debug run after the fix: composite binds
  `[base, effect, mask]`, and effect leakage into the mask=0 top-right quadrant drops from
  ~1.21 to ~0.19 average absolute diff (residual is bilinear mask-edge bleed at the quadrant edge).
- **Test-harness causes:**
  - The failing probe `(20, 76)` sat at the centre of an 8-pixel checkerboard cell. A radius-2
    bilateral on that cell changes luma by only ~1/255 (below the test's `> 2` tolerance), so the
    probe could not detect the effect even when it was applied. The probe now uses `(20, h - 24)`
    on a checkerboard cell edge (~26/255 change).
  - The mask=0 quadrants were flat, making `assertUnchanged` vacuous. The top-right (mask=0)
    quadrant now carries the same checkerboard and its unchanged probe sits on a cell edge, so
    ignoring the mask fails the unchanged assertions. This strengthens, rather than loosens, the
    test.

### 2.3 Max block difference at 0.5× / 0.25× (test metric)

The 34.270752 value is the expected GL_LINEAR reconstruction of a hard quadrant corner, not a
crop/stretch:

- The temp and pool textures use `GL_LINEAR`; sampling a half-resolution temp at full-resolution
  pixel centres bilinearly blends one reduced texel across the quadrant edge. At the corner block
  `(64, 48)` one pixel picks up cross-fade in both axes (~25% dark in x and y), giving ~34.6 luma
  block difference in an exact float model of the same pipeline (matching the harness's 34.270752);
  the 0.25× corner behaves the same way (~39 luma in the model).
- `meanBlockDiff` was 0.78 (0.5×) and 1.88 (0.25×), well inside the existing `< 6` assertion.

The test now compares against the **bilinearly reconstructed 1.0× reference** at the same scale
(reduce by bilinear sampling at reduced texel centres, upsample back with bilinear filtering — the
same GL_LINEAR path the renderer uses). This isolates alignment from expected resampling blur and
is stricter for alignment:

- kept: `meanBlockDiff vs 1.0× < 6`;
- added/stricter: `mean diff vs GL_LINEAR reconstruction < 2` and `max block diff vs
  GL_LINEAR reconstruction < 10` at both 0.5× and 0.25× (the raw-vs-1.0× `max < 30` assertion is
  replaced by these reconstruction assertions).

## 3. Verification

| Check | Result |
|---|---|
| `Category9Bug05ScaledPostViewportUnitTest` (focused) | **4/4 pass** |
| Full `:app:testDebugUnitTest` | **744 tests, 88 classes, 0 failures, 0 errors, 0 skipped** |
| `:app:assembleDebug` | **BUILD SUCCESSFUL** |
| `python -I tools/check_hardcoding.py` | **PASSED** |

Files changed in this completion pass:

- `app/src/main/java/com/example/engine/render/PostRenderer.kt` — existing named mask target is
  bound when supplied even if `faceState.isVisible` is false (in addition to the already-present
  `FS_SCALED_COMPOSITE` `viewUv` mask sample and `drawGlPostNode` destination-state ownership).
- `app/src/test/java/com/example/Category9Bug05ScaledPostViewportUnitTest.kt` — corrected mask
  probe/source and resampling-aware alignment metric as described above.

Preserved working-tree changes: `PostRenderer` viewport/framebuffer/mask-flip fixes, BUG-01/03/04
work, RenderGraph/P4.1 scaled path, and all other modified/untracked files.

## 4. Unresolved device gates

Headless software-GL verification does not establish on-device behavior. Still open:

1. **Hardware GL mask orientation:** confirm on device that `$mask:*` GPU upload (`uFlipY = -1`) and
   `FS_SCALED_COMPOSITE` `viewUv` align on real drivers (no vertical mirror of the skin/region mask).
2. **Hardware GL_LINEAR scaled round-trip:** visually confirm 0.5×/0.25× beauty output at Tier B/C
   (no crop/stretch, acceptable edge softness at face-mask boundaries).
3. **RenderDoc/AGI pass inspection:** confirm reduced temp viewport/FBO, one post draw plus one
   composite, temp invalidation after the composite, and no full-res fallback draw during steady
   state.
4. **Face fade-out behavior:** confirm binding the retained previous mask target on invisible-face
   frames is the desired visual behavior on device.
5. **BUG-02 performance A/B remains outstanding:** no device GPU/frame-p95 claim is made.
6. **Existing gates unchanged:** BUG-01 lifecycle, BUG-03 eyewear calibration (0.39 FW) and BUG-04
   rigid attachment device acceptance remain outstanding; ASTC parity and R6 device gates remain
   outstanding.
