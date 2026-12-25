package com.example.engine.render

import android.opengl.GLES30
import com.example.engine.pkg.FaceRegions
import com.example.engine.scene.FacialTransferContourPlan
import com.example.engine.scene.FacialTransfer
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState

/**
 * Category 10 W4.6: reusable per-face contour runtime. One instance is allocated per tracked
 * face slot and overwritten every frame; no heap allocation happens in the render loop.
 *
 * [plan] is the immutable destination geometry compiled onto the material. [sourceOuter] /
 * [sourceInner] hold the live camera-texture UV positions (`bottom-left` origin) of the mapped
 * landmark loops for the current face; the shader warps between the destination contour and
 * these live source contours.
 */
class FacialTransferContourFrame {
    var plan: FacialTransferContourPlan? = null
    val sourceOuter = FloatArray(FacialTransferContour.MAX_POINTS * 2)
    val sourceInner = FloatArray(FacialTransferContour.MAX_POINTS * 2)
    var outerCount: Int = 0
    var innerCount: Int = 0
    var srcCenterU: Float = 0f
    var srcCenterV: Float = 0f
    var srcInnerCenterU: Float = 0f
    var srcInnerCenterV: Float = 0f
    var valid: Boolean = false
    internal val ptScratch = FloatArray(2)
}

/**
 * Category 10 W4.6: contour-driven deformable 2D transfer geometry.
 *
 * Destination contour vertices are authored in the target's local UV (top-left origin) in the
 * same loop order as the source landmark loop; each frame the corresponding source contour is
 * computed from the already-smoothed live landmarks. The fragment shader maps destination
 * triangles to source triangles (piecewise-linear warp), so the live expression deformation
 * (blink, jaw opening, smile, pout) flows into the sampled camera pixels while the destination
 * character-space anchors never move. No new ML model, render target or CPU readback is involved.
 */
object FacialTransferContour {

    const val MAX_POINTS = FacialTransfer.MAX_CONTOUR_POINTS

    /** Source landmark loop for the outer contour. */
    fun outerLoop(source: String): IntArray = when (source.trim().lowercase()) {
        FacialTransferFrame.LEFT_EYE -> FaceRegions.LEFT_EYE_CONTOUR
        FacialTransferFrame.RIGHT_EYE -> FaceRegions.RIGHT_EYE_CONTOUR
        else -> FaceRegions.LIPS_OUTER
    }

    /** Optional inner contour loop (mouth aperture only). */
    fun innerLoop(source: String): IntArray? =
        if (source.trim().lowercase() == FacialTransferFrame.MOUTH) FaceRegions.MOUTH_INNER else null

    /**
     * Fills [frame] from [faceState]'s smoothed landmarks. Returns false (and marks the frame
     * invalid) when landmarks are missing/invalid, which is the authored-texture fallback.
     *
     * [captureScreen] follows the existing fixed-canvas conventions: destination local UV shares
     * the camera-copy screen axes (no quad-mirror reflection), and a non-mirrored view remaps
     * contour correspondence by half-turn reversal `(N/2 - i) mod N` so on-screen anatomical
     * ordering is preserved. Ordinary anchored sprites/models use the single-stage front mirror
     * reflection of the source contour about its centre, matching legacy halfU semantics.
     */
    fun computeInto(
        frame: FacialTransferContourFrame,
        plan: FacialTransferContourPlan?,
        faceState: FaceState?,
        source: String,
        landmarksOverride: FloatArray? = null,
        captureScreen: Boolean = false
    ): Boolean {
        frame.valid = false
        if (plan == null || faceState == null) return false
        val lm = landmarksOverride ?: faceState.landmarks ?: return false
        if (lm.size < 468 * 3) return false
        val outerLoop = outerLoop(source)
        val outerCount = outerLoop.size
        if (plan.outer.size != outerCount * 2 || outerCount > MAX_POINTS) return false

        val mirrored = FacialTransferFrame.isViewMirroredInX(faceState)
        val flipSourceU = mirrored && !captureScreen
        val reverseOrder = captureScreen && !mirrored

        var sumU = 0f
        var sumV = 0f
        var i = 0
        while (i < outerCount) {
            val srcIdx = if (reverseOrder) (outerCount / 2 - i + outerCount) % outerCount else i
            val idx = outerLoop[srcIdx] * 3
            if (idx + 1 >= lm.size) return false
            val u = lm[idx]
            val v = lm[idx + 1]
            val z = if (idx + 2 < lm.size) lm[idx + 2] else 0f
            if (!u.isFinite() || !v.isFinite() || !z.isFinite()) return false
            FacePoseAdapter.mapLandmarkToViewWithPoseDelta(
                u = u, v = v, z = z,
                faceState = faceState,
                viewWidth = 1f, viewHeight = 1f,
                outPt = frame.ptScratch
            )
            val vx = frame.ptScratch[0]
            val vy = frame.ptScratch[1]
            if (!vx.isFinite() || !vy.isFinite()) return false
            frame.sourceOuter[i * 2] = vx
            frame.sourceOuter[i * 2 + 1] = vy
            sumU += vx
            sumV += vy
            i++
        }
        val outerCenterU = sumU / outerCount
        val outerCenterV = sumV / outerCount
        applyOrientation(frame.sourceOuter, outerCount, flipSourceU, outerCenterU, outerCenterV)
        frame.srcCenterU = outerCenterU
        frame.srcCenterV = 1f - outerCenterV
        frame.outerCount = outerCount

        val planInner = plan.inner
        val innerLoop = innerLoop(source)
        frame.innerCount = 0
        if (planInner != null) {
            if (innerLoop == null || planInner.size != innerLoop.size * 2 ||
                innerLoop.size > MAX_POINTS) return false
            val innerCount = innerLoop.size
            var innerSumU = 0f
            var innerSumV = 0f
            i = 0
            while (i < innerCount) {
                val srcIdx = if (reverseOrder) (innerCount / 2 - i + innerCount) % innerCount else i
                val idx = innerLoop[srcIdx] * 3
                if (idx + 1 >= lm.size) return false
                val u = lm[idx]
                val v = lm[idx + 1]
                val z = if (idx + 2 < lm.size) lm[idx + 2] else 0f
                if (!u.isFinite() || !v.isFinite() || !z.isFinite()) return false
                FacePoseAdapter.mapLandmarkToViewWithPoseDelta(
                    u = u, v = v, z = z,
                    faceState = faceState,
                    viewWidth = 1f, viewHeight = 1f,
                    outPt = frame.ptScratch
                )
                val vx = frame.ptScratch[0]
                val vy = frame.ptScratch[1]
                if (!vx.isFinite() || !vy.isFinite()) return false
                frame.sourceInner[i * 2] = vx
                frame.sourceInner[i * 2 + 1] = vy
                innerSumU += vx
                innerSumV += vy
                i++
            }
            val innerCenterRawU = innerSumU / innerCount
            val innerCenterRawV = innerSumV / innerCount
            // Mirror the whole source shape about the outer contour centre, so inner/outer
            // relative placement mirrors together under a front-facing mirrored sprite.
            applyOrientation(frame.sourceInner, innerCount, flipSourceU, outerCenterU, outerCenterV)
            frame.srcInnerCenterU = if (flipSourceU) 2f * outerCenterU - innerCenterRawU else innerCenterRawU
            frame.srcInnerCenterV = 1f - innerCenterRawV
            frame.innerCount = innerCount
        }

        frame.plan = plan
        frame.valid = true
        return true
    }

    private fun applyOrientation(
        pts: FloatArray,
        count: Int,
        flipU: Boolean,
        pivotU: Float,
        pivotV: Float
    ) {
        var i = 0
        while (i < count) {
            val base = i * 2
            if (flipU) pts[base] = 2f * pivotU - pts[base]
            // View coordinates are top-down; the camera-source texture is bottom-up.
            pts[base + 1] = 1f - pts[base + 1]
            i++
        }
    }
}

/**
 * Category 10 W4.6: uploads contour transfer uniforms for a draw. No allocation; every call sets
 * `uTransferMode` (0 = legacy frame path, 1 = deformable contour path) so a program reused across
 * draws cannot leak one mode into the next.
 */
object FacialTransferContourBinder {

    private val DEST_CONTOUR = "uTransferDestContour"
    private val SRC_CONTOUR = "uTransferSrcContour"
    private val DEST_INNER = "uTransferDestInner"
    private val SRC_INNER = "uTransferSrcInner"

    fun bind(program: Int, frame: FacialTransferContourFrame?) {
        val active = frame != null && frame.valid && frame.plan != null && frame.outerCount > 0
        val modeLoc = GLES30.glGetUniformLocation(program, "uTransferMode")
        if (modeLoc >= 0) GLES30.glUniform1i(modeLoc, if (active) 1 else 0)
        if (!active) return
        val plan = frame!!.plan!!
        val outerCount = frame.outerCount
        val innerCount = frame.innerCount

        uploadArray(program, DEST_CONTOUR, plan.outer, outerCount)
        uploadArray(program, SRC_CONTOUR, frame.sourceOuter, outerCount)
        uploadArray(program, DEST_INNER, plan.inner, innerCount)
        uploadArray(program, SRC_INNER, frame.sourceInner, innerCount)

        val destCenter = GLES30.glGetUniformLocation(program, "uTransferDestCenter")
        if (destCenter >= 0) GLES30.glUniform2f(destCenter, plan.centerU, plan.centerV)
        val srcCenter = GLES30.glGetUniformLocation(program, "uTransferSrcCenter")
        if (srcCenter >= 0) GLES30.glUniform2f(srcCenter, frame.srcCenterU, frame.srcCenterV)
        val destInnerCenter = GLES30.glGetUniformLocation(program, "uTransferDestInnerCenter")
        if (destInnerCenter >= 0) GLES30.glUniform2f(destInnerCenter, plan.innerCenterU, plan.innerCenterV)
        val srcInnerCenter = GLES30.glGetUniformLocation(program, "uTransferSrcInnerCenter")
        if (srcInnerCenter >= 0) GLES30.glUniform2f(srcInnerCenter, frame.srcInnerCenterU, frame.srcInnerCenterV)
        val scaleLoc = GLES30.glGetUniformLocation(program, "uTransferDestScale")
        if (scaleLoc >= 0) GLES30.glUniform1f(scaleLoc, plan.scale)
        val colorMatchLoc = GLES30.glGetUniformLocation(program, "uTransferColorMatch")
        if (colorMatchLoc >= 0) GLES30.glUniform1f(colorMatchLoc, plan.colorMatch)
        val countLoc = GLES30.glGetUniformLocation(program, "uTransferContourCount")
        if (countLoc >= 0) GLES30.glUniform1i(countLoc, outerCount)
        val innerCountLoc = GLES30.glGetUniformLocation(program, "uTransferInnerCount")
        if (innerCountLoc >= 0) GLES30.glUniform1i(innerCountLoc, innerCount)
    }

    private fun uploadArray(program: Int, name: String, data: FloatArray?, count: Int) {
        if (data == null || count <= 0) return
        val loc = GLES30.glGetUniformLocation(program, "$name[0]")
        if (loc >= 0) GLES30.glUniform2fv(loc, count, data, 0)
    }
}
