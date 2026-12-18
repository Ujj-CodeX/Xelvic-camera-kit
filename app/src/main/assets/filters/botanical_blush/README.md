# Botanical Blush v1.0.0

Standalone Xelvic `xfilter/3` package. Extract `botanical_blush/` into `app/src/main/assets/filters/`, or use the package ZIP installer if available. No engine changes, GLB, custom shader, external model, or hair tracker required.

## Visual contract
- Original generated dusty-pink floral motifs, ivory blooms, petals and olive sprigs packed into a 1024x1024 RGBA texture. The canonical MediaPipe 468 UVs are pinned to SHA-256 `f94390be44716e3c4f06383feb8152028883c2fe6c59ebe96b3b55851fab401f` as read from the current repository. The texture is cut inward from the face mesh boundary and has eye/lip protection; the existing shader also protects those regions.
- The flowers follow the deforming facial mesh, not individual hairs. Their natural size, exact position, yaw and expression appearance still require real device calibration. `preview.jpg` is an AI concept preview, not a device screenshot.
- Parameter defaults: smoothing 0.22, detail preservation 0.93, cheek blush 0.105 (intensity 0.80), lip tint 0.055 (intensity 0.72), nose warmth 0.028 (intensity 0.65). No face warp, glow, whitening or grading pass. Only one bilateral beauty pass, A full resolution, B/C half resolution. Face fade and reacquisition reuse the existing package behavior contract.

## P4.5 ASTC path
- `assets/botanical_face.astc` is a genuine 4x4 LDR ASTC texture encoded with the Arm astc encoder Python binding v0.1.12 (quality 98), not a constant-colour approximation. It is premultiplied to match the existing faceTexture shader and Android's raster decode.
- The same-stem `assets/botanical_face.png` is the original straight-alpha raster fallback. It is deliberately undeclared (mirrors `ref_astc_texture` sibling fallback convention). TextureCache selects it for unsupported ASTC or lower texture caps. A/B/C requested caps: 1024/512/256. At B/C the oversized ASTC falls back to raster, as designed. Actual device caps may be lower.
- PNG SHA-256: `0626d9bf27f449bc83022b3a640f3ccd8ff69390dde752f7890eb92f6b00c91e`.
- Offline ASTC encode/decode comparison over nontransparent artwork on a synthetic skin tone: mean absolute RGB channel difference 1.97/255, p95 7/255; not device parity. ASTC payload 1,048,576 bytes vs 4,194,304 base-level RGBA8 bytes (75% base-level GPU texture storage reduction, excluding raster mipmaps).

## Validation and device acceptance
- Repository's Python `tools/validate_package.py` passes. Android/Kotlin compile and real GL runtime not executed in this environment.
- Run on high-cap ASTC-supported hardware and a low-tier/unsupported path. Verify upload path via TextureCache logs or GL capture; the bundled package alone does not prove which path ran. Inspect frontal and yaw +/-20 and +/-40 degrees with smile/blink, verify no eye/lip overlays, edge colour halos, excessive blur or tracking jumps. Check capture/preview consistency and 10 filter switches / background-foreground cycles. Compare appearance on high-res PNG vs ASTC (an A/B manifest can switch the single texture asset path to `.png` and update SHA-256 and bytes from actual file). No engine performance claims until measured.
