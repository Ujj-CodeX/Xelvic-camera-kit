package com.example.engine.scene

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Unified, deterministic, GL-free screen-space layout solver (SS-P2).
 *
 * Computes viewport pixel bounds, NDC bounds, MVP matrix, and signed UV window for:
 * - `COVER` (authored `canvasAspect` sub-rect superset of [CaptureScreenRect], or asset-aspect cover),
 * - `CONTAIN` (authored `canvasAspect` or asset-aspect letterbox/pillarbox without clipping),
 * - `STRETCH` (normalized rect mapped directly onto the safe box),
 * - `ANCHOR` (9-preset edge/corner placement with deterministic units, intrinsic aspect, and offsets),
 * - safe margins (explicit [SafeMargins], default 3%/5% inset, or merged display cutout margins),
 * - explicit mirroring policies (`NEVER`, `MATCH_CAMERA`, `ALWAYS`) plus `flipH`/`flipV`.
 *
 * Both [solve] (immutable, test-friendly) and [solveInto] (zero-allocation GL hot path) execute
 * identical arithmetic so Live Preview, Video Recording, and future Still/CPU paths stay in parity.
 */
object ScreenLayoutSolver {

    data class SolvedScreenLayout(
        val dstLeftPx: Float,
        val dstTopPx: Float,
        val dstRightPx: Float,
        val dstBottomPx: Float,
        val ndcLeft: Float,
        val ndcRight: Float,
        val ndcTop: Float,
        val ndcBottom: Float,
        /** Signed UV window `(u0, v0, uScale, vScale)` compatible with `uUvRect`. */
        val u0: Float,
        val v0: Float,
        val uScale: Float,
        val vScale: Float,
        val isMirroredHorizontally: Boolean,
        val isMirroredVertically: Boolean
    ) {
        val dstWidthPx: Float get() = dstRightPx - dstLeftPx
        val dstHeightPx: Float get() = dstBottomPx - dstTopPx
        val u1: Float get() = u0 + uScale
        val v1: Float get() = v0 + vScale

        fun writeMvp(
            out16: FloatArray,
            extraOffsetX: Float = 0f,
            extraOffsetY: Float = 0f,
            extraScaleX: Float = 1f,
            extraScaleY: Float = 1f,
            extraRotZRad: Float = 0f
        ) {
            writeMvpFromNdc(
                ndcLeft = ndcLeft,
                ndcRight = ndcRight,
                ndcBottom = ndcBottom,
                ndcTop = ndcTop,
                out16 = out16,
                extraOffsetX = extraOffsetX,
                extraOffsetY = extraOffsetY,
                extraScaleX = extraScaleX,
                extraScaleY = extraScaleY,
                extraRotZRad = extraRotZRad
            )
        }
    }

    /** Mutable zero-allocation output container for the GL render thread. */
    class MutableSolvedScreenLayout {
        var dstLeftPx: Float = 0f
        var dstTopPx: Float = 0f
        var dstRightPx: Float = 0f
        var dstBottomPx: Float = 0f
        var ndcLeft: Float = -1f
        var ndcRight: Float = 1f
        var ndcTop: Float = 1f
        var ndcBottom: Float = -1f
        var u0: Float = 0f
        var v0: Float = 0f
        var uScale: Float = 1f
        var vScale: Float = 1f
        var isMirroredHorizontally: Boolean = false
        var isMirroredVertically: Boolean = false

        fun toImmutable(): SolvedScreenLayout = SolvedScreenLayout(
            dstLeftPx = dstLeftPx,
            dstTopPx = dstTopPx,
            dstRightPx = dstRightPx,
            dstBottomPx = dstBottomPx,
            ndcLeft = ndcLeft,
            ndcRight = ndcRight,
            ndcTop = ndcTop,
            ndcBottom = ndcBottom,
            u0 = u0,
            v0 = v0,
            uScale = uScale,
            vScale = vScale,
            isMirroredHorizontally = isMirroredHorizontally,
            isMirroredVertically = isMirroredVertically
        )

        fun writeMvp(
            out16: FloatArray,
            extraOffsetX: Float = 0f,
            extraOffsetY: Float = 0f,
            extraScaleX: Float = 1f,
            extraScaleY: Float = 1f,
            extraRotZRad: Float = 0f
        ) {
            writeMvpFromNdc(
                ndcLeft = ndcLeft,
                ndcRight = ndcRight,
                ndcBottom = ndcBottom,
                ndcTop = ndcTop,
                out16 = out16,
                extraOffsetX = extraOffsetX,
                extraOffsetY = extraOffsetY,
                extraScaleX = extraScaleX,
                extraScaleY = extraScaleY,
                extraRotZRad = extraRotZRad
            )
        }
    }

    @JvmOverloads
    fun solve(
        layout: ScreenLayoutSpec,
        viewportWidth: Int,
        viewportHeight: Int,
        assetWidth: Int = viewportWidth,
        assetHeight: Int = viewportHeight,
        mirrorPolicy: ScreenMirrorPolicy = ScreenMirrorPolicy.NEVER,
        isFrontCamera: Boolean = false,
        runtimeSafeMargins: SafeMargins? = null
    ): SolvedScreenLayout {
        val out = MutableSolvedScreenLayout()
        solveInto(
            out = out,
            layout = layout,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            assetWidth = assetWidth,
            assetHeight = assetHeight,
            mirrorPolicy = mirrorPolicy,
            isFrontCamera = isFrontCamera,
            runtimeSafeMargins = runtimeSafeMargins
        )
        return out.toImmutable()
    }

    @JvmOverloads
    fun solveInto(
        out: MutableSolvedScreenLayout,
        layout: ScreenLayoutSpec,
        viewportWidth: Int,
        viewportHeight: Int,
        assetWidth: Int = viewportWidth,
        assetHeight: Int = viewportHeight,
        mirrorPolicy: ScreenMirrorPolicy = ScreenMirrorPolicy.NEVER,
        isFrontCamera: Boolean = false,
        runtimeSafeMargins: SafeMargins? = null
    ) {
        val vw = viewportWidth.coerceAtLeast(1).toFloat()
        val vh = viewportHeight.coerceAtLeast(1).toFloat()
        val aw = (if (assetWidth > 0) assetWidth else viewportWidth.coerceAtLeast(1)).toFloat()
        val ah = (if (assetHeight > 0) assetHeight else viewportHeight.coerceAtLeast(1)).toFloat()
        val assetAspect = aw / ah

        // 1. Safe-area target box in top-left pixel coordinates.
        val margins = layout.resolvedSafeMargins(runtimeSafeMargins)
        val boxLeft = vw * margins.left
        val boxTop = vh * margins.top
        val boxRight = (vw * (1f - margins.right)).coerceAtLeast(boxLeft + 1f)
        val boxBottom = (vh * (1f - margins.bottom)).coerceAtLeast(boxTop + 1f)
        val boxW = boxRight - boxLeft
        val boxH = boxBottom - boxTop
        val boxAspect = boxW / boxH

        var dstLeft: Float
        var dstTop: Float
        var dstRight: Float
        var dstBottom: Float
        var u0 = 0f
        var v0 = 0f
        var uScale = 1f
        var vScale = 1f

        when (layout.mode) {
            ScreenLayoutMode.COVER -> {
                val ca = layout.canvasAspect
                if (ca != null) {
                    // Authored canvas center-cover (exact mathematical superset of CaptureScreenRect).
                    val sx = max(1f, ca / boxAspect)
                    val sy = max(1f, boxAspect / ca)
                    val canvasW = boxW * sx
                    val canvasH = boxH * sy
                    val canvasLeft = boxLeft + (boxW - canvasW) * 0.5f
                    val canvasTop = boxTop + (boxH - canvasH) * 0.5f
                    dstLeft = canvasLeft + layout.rectX * canvasW
                    dstTop = canvasTop + layout.rectY * canvasH
                    dstRight = dstLeft + layout.rectWidth * canvasW
                    dstBottom = dstTop + layout.rectHeight * canvasH
                } else {
                    // Asset-aspect cover inside the normalized sub-box (matches legacy overlay cover).
                    dstLeft = boxLeft + layout.rectX * boxW
                    dstTop = boxTop + layout.rectY * boxH
                    val subW = (layout.rectWidth * boxW).coerceAtLeast(1f)
                    val subH = (layout.rectHeight * boxH).coerceAtLeast(1f)
                    dstRight = dstLeft + subW
                    dstBottom = dstTop + subH
                    val subAspect = subW / subH
                    if (assetAspect > subAspect) {
                        uScale = (subAspect / assetAspect).coerceIn(1e-5f, 1f)
                        u0 = (1f - uScale) * 0.5f
                    } else if (assetAspect < subAspect) {
                        vScale = (assetAspect / subAspect).coerceIn(1e-5f, 1f)
                        v0 = (1f - vScale) * 0.5f
                    }
                }
            }

            ScreenLayoutMode.CONTAIN -> {
                val ca = layout.canvasAspect
                if (ca != null) {
                    // Authored canvas fit inside the safe box without clipping in any orientation.
                    val canvasW: Float
                    val canvasH: Float
                    if (ca > boxAspect) {
                        canvasW = boxW
                        canvasH = boxW / ca
                    } else {
                        canvasH = boxH
                        canvasW = boxH * ca
                    }
                    val canvasLeft = boxLeft + (boxW - canvasW) * 0.5f
                    val canvasTop = boxTop + (boxH - canvasH) * 0.5f
                    dstLeft = canvasLeft + layout.rectX * canvasW
                    dstTop = canvasTop + layout.rectY * canvasH
                    dstRight = dstLeft + layout.rectWidth * canvasW
                    dstBottom = dstTop + layout.rectHeight * canvasH
                } else {
                    // Asset-aspect contain inside the normalized sub-box (matches legacy overlay contain).
                    val subLeft = boxLeft + layout.rectX * boxW
                    val subTop = boxTop + layout.rectY * boxH
                    val subW = (layout.rectWidth * boxW).coerceAtLeast(1f)
                    val subH = (layout.rectHeight * boxH).coerceAtLeast(1f)
                    val subAspect = subW / subH
                    val drawW: Float
                    val drawH: Float
                    if (assetAspect > subAspect) {
                        drawW = subW
                        drawH = subW / assetAspect
                    } else {
                        drawH = subH
                        drawW = subH * assetAspect
                    }
                    dstLeft = subLeft + (subW - drawW) * 0.5f
                    dstTop = subTop + (subH - drawH) * 0.5f
                    dstRight = dstLeft + drawW
                    dstBottom = dstTop + drawH
                }
            }

            ScreenLayoutMode.STRETCH -> {
                dstLeft = boxLeft + layout.rectX * boxW
                dstTop = boxTop + layout.rectY * boxH
                dstRight = dstLeft + layout.rectWidth * boxW
                dstBottom = dstTop + layout.rectHeight * boxH
            }

            ScreenLayoutMode.ANCHOR -> {
                val unitW: Float
                val unitH: Float
                when (layout.sizeUnits) {
                    ScreenSizeUnits.VIEWPORT_MIN -> {
                        val m = min(vw, vh)
                        unitW = m; unitH = m
                    }
                    ScreenSizeUnits.VIEWPORT_MAX -> {
                        val m = max(vw, vh)
                        unitW = m; unitH = m
                    }
                    ScreenSizeUnits.VIEWPORT_WIDTH -> {
                        unitW = vw; unitH = vw
                    }
                    ScreenSizeUnits.VIEWPORT_HEIGHT -> {
                        unitW = vh; unitH = vh
                    }
                    ScreenSizeUnits.SAFE_MIN -> {
                        val m = min(boxW, boxH)
                        unitW = m; unitH = m
                    }
                    ScreenSizeUnits.SAFE_WIDTH -> {
                        unitW = boxW; unitH = boxW
                    }
                    ScreenSizeUnits.SAFE_HEIGHT -> {
                        unitW = boxH; unitH = boxH
                    }
                }
                val reqW = (layout.sizeWidth * unitW).coerceAtLeast(1f)
                val reqH = (layout.sizeHeight * unitH).coerceAtLeast(1f)
                val drawW: Float
                val drawH: Float
                if (layout.preserveAspect) {
                    val reqAspect = reqW / reqH
                    if (assetAspect > reqAspect) {
                        drawW = reqW
                        drawH = reqW / assetAspect
                    } else {
                        drawH = reqH
                        drawW = reqH * assetAspect
                    }
                } else {
                    drawW = reqW
                    drawH = reqH
                }

                val baseLeft = when (layout.anchor) {
                    ScreenAnchorPreset.TOP_LEFT,
                    ScreenAnchorPreset.CENTER_LEFT,
                    ScreenAnchorPreset.BOTTOM_LEFT -> boxLeft
                    ScreenAnchorPreset.TOP_CENTER,
                    ScreenAnchorPreset.CENTER,
                    ScreenAnchorPreset.BOTTOM_CENTER -> boxLeft + (boxW - drawW) * 0.5f
                    ScreenAnchorPreset.TOP_RIGHT,
                    ScreenAnchorPreset.CENTER_RIGHT,
                    ScreenAnchorPreset.BOTTOM_RIGHT -> boxRight - drawW
                }
                val baseTop = when (layout.anchor) {
                    ScreenAnchorPreset.TOP_LEFT,
                    ScreenAnchorPreset.TOP_CENTER,
                    ScreenAnchorPreset.TOP_RIGHT -> boxTop
                    ScreenAnchorPreset.CENTER_LEFT,
                    ScreenAnchorPreset.CENTER,
                    ScreenAnchorPreset.CENTER_RIGHT -> boxTop + (boxH - drawH) * 0.5f
                    ScreenAnchorPreset.BOTTOM_LEFT,
                    ScreenAnchorPreset.BOTTOM_CENTER,
                    ScreenAnchorPreset.BOTTOM_RIGHT -> boxBottom - drawH
                }
                dstLeft = baseLeft + layout.offsetX * unitW
                dstTop = baseTop + layout.offsetY * unitH
                dstRight = dstLeft + drawW
                dstBottom = dstTop + drawH
            }
        }

        // 2. Explicit mirroring policy + texture flip flags.
        val mirrorByPolicy = when (mirrorPolicy) {
            ScreenMirrorPolicy.NEVER -> false
            ScreenMirrorPolicy.MATCH_CAMERA -> isFrontCamera
            ScreenMirrorPolicy.ALWAYS -> true
        }
        if (mirrorByPolicy) {
            // Mirror placement horizontally around the viewport centerline so off-center or
            // anchored graphics mirror symmetrically with the camera image.
            val mirroredLeft = vw - dstRight
            val mirroredRight = vw - dstLeft
            dstLeft = mirroredLeft
            dstRight = mirroredRight
        }
        val effectiveFlipH = mirrorByPolicy xor layout.flipH
        val effectiveFlipV = layout.flipV
        if (effectiveFlipH) {
            u0 += uScale
            uScale = -uScale
        }
        if (effectiveFlipV) {
            v0 += vScale
            vScale = -vScale
        }

        // 3. Convert top-left pixel bounds to OpenGL NDC (Y-up, [-1, +1]).
        val ndcLeft = (dstLeft / vw) * 2f - 1f
        val ndcRight = (dstRight / vw) * 2f - 1f
        val ndcTop = 1f - (dstTop / vh) * 2f
        val ndcBottom = 1f - (dstBottom / vh) * 2f

        out.dstLeftPx = dstLeft
        out.dstTopPx = dstTop
        out.dstRightPx = dstRight
        out.dstBottomPx = dstBottom
        out.ndcLeft = ndcLeft
        out.ndcRight = ndcRight
        out.ndcTop = ndcTop
        out.ndcBottom = ndcBottom
        out.u0 = u0
        out.v0 = v0
        out.uScale = uScale
        out.vScale = vScale
        out.isMirroredHorizontally = effectiveFlipH
        out.isMirroredVertically = effectiveFlipV
    }

    /**
     * Composes a solved UV window `(u0, v0, uScale, vScale)` with a flipbook cell rectangle
     * `(cellU0, cellV0, cellUScale, cellVScale)` into `outRect4` for `uUvRect`.
     */
    @JvmOverloads
    fun composeUvWithFlipbook(
        solved: MutableSolvedScreenLayout,
        flipbookRect4: FloatArray,
        outRect4: FloatArray = FloatArray(4)
    ): FloatArray {
        outRect4[0] = flipbookRect4[0] + solved.u0 * flipbookRect4[2]
        outRect4[1] = flipbookRect4[1] + solved.v0 * flipbookRect4[3]
        outRect4[2] = solved.uScale * flipbookRect4[2]
        outRect4[3] = solved.vScale * flipbookRect4[3]
        return outRect4
    }

    /**
     * Writes a column-major 4x4 NDC MVP matrix for the unit `[-0.5, +0.5]` sprite quad.
     * Supports optional 2D behavior deltas (NDC offset, scale multiplier, Z rotation in radians).
     */
    fun writeMvpFromNdc(
        ndcLeft: Float,
        ndcRight: Float,
        ndcBottom: Float,
        ndcTop: Float,
        out16: FloatArray,
        extraOffsetX: Float = 0f,
        extraOffsetY: Float = 0f,
        extraScaleX: Float = 1f,
        extraScaleY: Float = 1f,
        extraRotZRad: Float = 0f
    ) {
        val cx = (ndcLeft + ndcRight) * 0.5f + extraOffsetX
        val cy = (ndcBottom + ndcTop) * 0.5f + extraOffsetY
        val sx = (ndcRight - ndcLeft) * extraScaleX
        val sy = (ndcTop - ndcBottom) * extraScaleY

        out16.fill(0f)
        if (extraRotZRad == 0f) {
            out16[0] = sx
            out16[5] = sy
            out16[10] = 1f
            out16[12] = cx
            out16[13] = cy
            out16[15] = 1f
        } else {
            val c = cos(extraRotZRad)
            val s = sin(extraRotZRad)
            // M = T(cx, cy) * Rz(theta) * S(sx, sy)
            out16[0] = c * sx
            out16[1] = s * sx
            out16[4] = -s * sy
            out16[5] = c * sy
            out16[10] = 1f
            out16[12] = cx
            out16[13] = cy
            out16[15] = 1f
        }
    }
}
