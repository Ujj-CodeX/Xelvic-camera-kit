package com.example.engine.render

import com.example.engine.pkg.UvRegistry
import com.example.engine.signal.FaceState

/**
 * P4.6a: conservative empty / fully-off-screen coverage gate for mask-driven beauty post passes
 * (`skinSoften`, `bilateral`, and mask-scoped `softFocus`).
 *
 * The gate skips a pass only when the beauty region is **provably** empty:
 * - the mask weight is zero;
 * - the face is not visible and no mask target has been supplied;
 * - the face is visible but carries no usable landmarks; or
 * - the mask expression's conservative CPU view bounds lie entirely outside the viewport.
 *
 * Unknown coverage (unbounded mask expressions such as `Invert`, missing mask machinery, or an
 * already-supplied mask target with unknown GL contents) always draws. No GPU readback is used.
 */
internal object BeautyCoverageGate {
    const val REASON_FACE_NOT_VISIBLE = "faceNotVisible"
    const val REASON_MASK_EMPTY = "maskEmpty"
    const val REASON_MASK_WEIGHT_ZERO = "maskWeightZero"
    const val REASON_OFFSCREEN = "offscreen"

    fun skipReason(
        expr: RegionMaskPass.MaskExpr,
        faceState: FaceState?,
        regionMask: RegionMaskPass,
        maskWeight: Float,
        maskTargetPresent: Boolean,
        boundsScratch: FloatArray
    ): String? {
        if (maskWeight <= 0f) return REASON_MASK_WEIGHT_ZERO
        val state = faceState
        if (state == null) {
            return if (maskTargetPresent) null else REASON_FACE_NOT_VISIBLE
        }
        if (!state.isVisible) {
            // BUG-05: an already-supplied mask target (pre-populated or face fade-out) has
            // unknown contents on GL, so only skip when no mask target exists at all.
            return if (maskTargetPresent) null else REASON_FACE_NOT_VISIBLE
        }
        val lm = state.landmarks
        if (lm == null || lm.size < UvRegistry.VERTEX_COUNT * 3) return REASON_MASK_EMPTY
        if (!regionMask.computeMaskViewBounds(expr, state, boundsScratch)) return null
        val minX = boundsScratch[0]
        val minY = boundsScratch[1]
        val maxX = boundsScratch[2]
        val maxY = boundsScratch[3]
        if (maxX < 0f || minX > 1f || maxY < 0f || minY > 1f) return REASON_OFFSCREEN
        return null
    }
}
