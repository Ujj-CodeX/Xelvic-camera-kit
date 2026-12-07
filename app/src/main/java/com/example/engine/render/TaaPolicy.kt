package com.example.engine.render

import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.CompiledMaterial
import com.example.engine.scene.CompiledNode

/**
 * R5 TAA policy.
 *
 * TAA is opt-in per `$scene` render target (`antialiasing: "taa"`), canonical graph, perspective
 * scene camera and a sampleable scene depth texture. It is live/video only (still capture passes
 * `temporalFrame = false`). Snap documents TAA as rigid-transform-only; Xelvic therefore accumulates
 * only opaque rigid model pixels and leaves face mesh, sprites, skinned/morph geometry and
 * occluders outside the history (velocity alpha = 0).
 */
object TaaPolicy {

    /** History colour contribution once the history is valid. */
    const val HISTORY_WEIGHT = 0.9f

    /** Relative linear-depth difference that rejects a reprojected history sample. */
    const val DEPTH_REJECT_RATIO = 0.02f

    /** Node tags that explicitly opt a node out of TAA/velocity writing. */
    private val NON_RIGID_TAGS = setOf("taaexclude", "nonrigid", "skinned", "morphed")

    /** True when the `$scene` target asks for TAA. */
    fun isRequested(effect: CompiledEffect): Boolean {
        val target = effect.renderResources.renderTargets[CompiledRenderResources.SCENE_TARGET]
            ?: return false
        return target.antiAliasing == AntiAliasingMode.TAA
    }

    /**
     * Effective TAA decision for this frame. [runtimeAvailable] is the half-float render-target
     * capability check performed on the GL thread; [temporalFrame] is false for still capture.
     */
    fun isActive(
        effect: CompiledEffect,
        tierDisablesTaa: Boolean,
        temporalFrame: Boolean = true,
        runtimeAvailable: Boolean = true
    ): Boolean = isRequested(effect) && !tierDisablesTaa && temporalFrame && runtimeAvailable

    /**
     * Whether a node is a rigid-velocity candidate before the GLB is loaded. Skinned/morph meshes
     * are additionally rejected per primitive by the velocity pass.
     */
    fun isRigidVelocityCandidate(
        node: CompiledNode,
        materials: Map<String, CompiledMaterial>
    ): Boolean {
        if (node.type != "model") return false
        if (node.tags.any { it.lowercase() in NON_RIGID_TAGS }) return false
        val mat = ModelRenderer.resolvePrimaryModelMaterial(node, materials) ?: return false
        return mat.blend.equals("opaque", ignoreCase = true) && mat.depthWrite
    }

    /** Halton sequence value in (0,1) for [index] (0-based) and [base]. */
    fun halton(index: Int, base: Int): Float {
        if (base < 2) return 0f
        var i = index.coerceAtLeast(0) + 1
        var fraction = 1f
        var result = 0f
        while (i > 0) {
            fraction /= base
            result += fraction * (i % base)
            i /= base
        }
        return result
    }

    /** Deterministic subpixel jitter in [-0.5, 0.5] pixels. */
    fun jitterPixels(frameIndex: Int): FloatArray = floatArrayOf(
        halton(frameIndex, 2) - 0.5f,
        halton(frameIndex, 3) - 0.5f
    )

    /** CPU mirror of the shader's window-depth linearisation. */
    fun linearizeDepth(windowDepth: Float, near: Float, far: Float): Float {
        val z = windowDepth * 2f - 1f
        val denominator = (far + near) - z * (far - near)
        return if (kotlin.math.abs(denominator) < 1e-6f) far else (2f * near * far) / denominator
    }

    /** Projects a world point through [m] and returns NDC x, y and clip w. */
    fun projectToNdc(m: FloatArray, x: Float, y: Float, z: Float): FloatArray {
        val cx = m[0] * x + m[4] * y + m[8] * z + m[12]
        val cy = m[1] * x + m[5] * y + m[9] * z + m[13]
        val cw = m[3] * x + m[7] * y + m[11] * z + m[15]
        val safeW = if (kotlin.math.abs(cw) < 1e-6f) 1f else cw
        return floatArrayOf(cx / safeW, cy / safeW, cw)
    }

    /**
     * Screen-space velocity in NDC for a world point between two view-projections
     * (`current - previous`), matching the velocity shader convention.
     */
    fun screenSpaceDelta(
        currentViewProjection: FloatArray,
        previousViewProjection: FloatArray,
        x: Float,
        y: Float,
        z: Float
    ): FloatArray {
        val current = projectToNdc(currentViewProjection, x, y, z)
        val previous = projectToNdc(previousViewProjection, x, y, z)
        return floatArrayOf(current[0] - previous[0], current[1] - previous[1])
    }
}