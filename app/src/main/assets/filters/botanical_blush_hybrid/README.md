# Botanical Blush Hybrid (v2.0.0)
Independent successor to botanical_blush; both can coexist. Copy this directory into app/src/main/assets/filters/ or import its ZIP through the package installer.
- Three instances of one Blender-authored layered 3D dahlia (one primitive, one embedded texture). Stable weighted forehead/temple anchors; no eyelid anchors. Face-depth-only occluder, with package-local forward offset; no global occlusion changes.
- Independent cheek and forehead decal nodes, each canonical 468 UV, with ASTC LDR + same-stem PNG fallback. The main blossoms are not face-mesh art.
- One cheek recolor and one bilateral pass; A/B half-scale, C quarter-scale; no glow, warp, LUT or additional camera passes.
- Thumbnail is a design concept, not a device rendering. Actual placement, scale, shading, pose tracking and frame time must be checked on device. Does not implement hair/real-glasses occlusion; BUG-04 engine changes are not assumed.
- Suggested device checks: frontal, yaw +/-20/40 deg, pitch +/-15 deg, smile/blink, preview/capture and all tiers. If anchors need tuning, change only the package anchors, scale or local offsets.
