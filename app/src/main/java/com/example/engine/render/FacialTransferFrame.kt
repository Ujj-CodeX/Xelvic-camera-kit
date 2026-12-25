package com.example.engine.render

import com.example.engine.pkg.FaceRegions
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState

/**
 * Category 10 W4 (P-W4.2): live landmark-driven source-UV frame for facial texture transfer onto
 * character assets (PNG sprites and GLB meshes).
 *
 * For the declared region (`left_eye`, `right_eye`, `mouth`) the frame is computed every frame
 * from the **live tracked landmarks** of that region's contour loop, mapped to view space with the
 * same pose-delta projection used by the mask/recolor paths. The frame is expressed in camera
 * texture UV (bottom-left origin, matching the GPU camera-source texture):
 * `[centerU, centerV, halfU, halfV]` with `halfV` carrying the top-down → bottom-up Y flip, so the
 * shader computes `srcUV = center + (destLocal - 0.5) * 2 * half` directly.
 *
 * The destination coordinate (`destLocal`) is the character's own authored UV (`vLocalUv` for
 * PNG sprites, `vTexCoord` for GLB meshes), so the destination mapping is stable while the source
 * frame follows the face as it moves. The caller passes the per-face smoothed landmarks (the same
 * [RegionMaskPass] smoother used by the transfer mask).
 */
object FacialTransferFrame {

    const val LEFT_EYE = "left_eye"
    const val RIGHT_EYE = "right_eye"
    const val MOUTH = "mouth"

    /** Full contour loop for the declared region (complete eye opening / outer mouth). */
    fun regionLoop(source: String): IntArray = when (source.trim().lowercase()) {
        LEFT_EYE -> FaceRegions.LEFT_EYE_CONTOUR
        RIGHT_EYE -> FaceRegions.RIGHT_EYE_CONTOUR
        else -> FaceRegions.LIPS_OUTER
    }

    /**
     * Per-face mask cache/target key: keeps two faces' transfer masks isolated. The primary face
     * keeps the historical unsuffixed id so single-face packages and behaviors are unchanged.
     */
    fun maskIdFor(regionMaskId: String, faceIndex: Int): String =
        if (faceIndex <= 0) "transfer_$regionMaskId" else "transfer_${regionMaskId}_f$faceIndex"

    /**
     * Computes the live landmark frame for [source], or `null` when the face has no usable
     * landmarks. Returns `[centerU, centerV, halfU, halfV]` in camera-texture UV.
     *
     * [landmarksOverride] lets the renderer pass the per-face smoothed landmarks owned by
     * [RegionMaskPass]; when null, [faceState]'s own landmarks are used.
     *
     * The frame is expressed in the camera-source texture's UV space (bottom-left origin):
     * - `centerV` / `halfV` include the top-down view → bottom-up texture Y flip.
     * - `halfU` is negated for the front camera: the destination character texture is rendered
     *   under the same front-camera X mirror as the camera copy, so its authored U axis runs
     *   opposite to the camera-source U axis on screen. The landmark projection already applies
     *   the single-stage mirror (via `imageToViewTransform`), so this is the only axis alignment
     *   applied here — never a second camera-content mirror.
     */
    fun compute(
        faceState: FaceState?,
        source: String,
        landmarksOverride: FloatArray? = null
    ): FloatArray? {
        val fs = faceState ?: return null
        val lm = landmarksOverride ?: fs.landmarks ?: return null
        if (lm.size < 468 * 3) return null
        val loop = regionLoop(source)
        val pt = FloatArray(2)
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        var count = 0
        for (idx in loop) {
            val base = idx * 3
            if (base + 1 >= lm.size) continue
            val x = lm[base]
            val y = lm[base + 1]
            val z = if (base + 2 < lm.size) lm[base + 2] else 0f
            if (!x.isFinite() || !y.isFinite() || !z.isFinite()) continue
            FacePoseAdapter.mapLandmarkToViewWithPoseDelta(
                u = x, v = y, z = z,
                faceState = faceState,
                viewWidth = 1f, viewHeight = 1f,
                outPt = pt
            )
            if (!pt[0].isFinite() || !pt[1].isFinite()) continue
            if (pt[0] < minX) minX = pt[0]
            if (pt[0] > maxX) maxX = pt[0]
            if (pt[1] < minY) minY = pt[1]
            if (pt[1] > maxY) maxY = pt[1]
            count++
        }
        if (count == 0) return null
        val centerX = (minX + maxX) * 0.5f
        val centerY = (minY + maxY) * 0.5f
        val halfX = ((maxX - minX) * 0.5f).coerceAtLeast(0.01f)
        val halfY = ((maxY - minY) * 0.5f).coerceAtLeast(0.01f)
        // View space is top-down; the camera-source texture is bottom-up (FBO convention).
        // When the landmark view mapping mirrors X (front camera baked into imageToViewTransform,
        // or the fallback isFrontCamera flip), the destination UV axis displayed on screen runs
        // opposite to the camera-source U axis (the camera copy is already mirrored), so the
        // frame's U extent flips sign. This aligns U only and never mirrors the camera content
        // a second time.
        val halfU = if (isViewMirroredInX(fs)) -halfX else halfX
        return floatArrayOf(centerX, 1f - centerY, halfU, -halfY)
    }

    /**
     * True when the landmark-to-view mapping flips the horizontal axis: a normalized
     * `imageToViewTransform` whose X row has negative scale (single-stage mirror baked in), or
     * the fallback `isFrontCamera` flip when no normalized transform is present.
     */
    fun isViewMirroredInX(faceState: FaceState): Boolean {
        val m = faceState.imageToViewTransform
        if (FacePoseAdapter.isNormalizedImageToViewTransform(m)) return m!![0] < 0f
        return faceState.isFrontCamera
    }
}
