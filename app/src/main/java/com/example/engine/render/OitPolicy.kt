package com.example.engine.render

/**
 * R7 four-layer OIT policy (completes the R6 OIT item).
 *
 * OIT is opt-in per scene camera (`cameras[].oitLayers` non-empty), canonical graph, with a
 * sampleable scene depth texture. Only alpha-blended transparent props are peeled; additive/
 * multiply/screen/overlay/soft-light props keep the sorted pass so their blend equations are
 * preserved.
 */
object OitPolicy {

    const val MAX_LAYERS = 4

    private val NON_OIT_BLENDS = setOf("additive", "add", "multiply", "screen", "overlay", "softlight")

    /**
     * Node types whose render paths carry the peel shader variants. Everything else that happens to
     * be alpha-blended (face mesh, overlays) is a non-rigid overlay surface: it keeps the sorted
     * pass so its own blend equation and draw order are preserved.
     */
    private val OIT_NODE_TYPES = setOf("model", "sprite")

    fun isRequested(camera: CompiledCamera): Boolean = camera.oitLayers.isNotEmpty()

    fun resolveLayerCount(requested: Int): Int = requested.coerceIn(0, MAX_LAYERS)

    /** True when a material's blend mode participates in the OIT peel. */
    fun isEligibleBlend(blend: String?): Boolean =
        (blend ?: "alpha").lowercase() !in NON_OIT_BLENDS

    /**
     * True when a renderable node participates in the peel: it has a peel variant, its blend is an
     * order-dependent alpha blend, and it renders on one of the scene camera's `oitLayers`.
     */
    fun isEligibleNode(
        type: String,
        blend: String?,
        layer: String,
        oitLayers: Set<String>
    ): Boolean = type in OIT_NODE_TYPES && layer in oitLayers && isEligibleBlend(blend)

    /**
     * True when the peel variant a node will actually bind compiled.
     *
     * The peel pass disables blending and writes depth, and a linear program has no `uOitEnabled`
     * uniform, so it performs no discard: rendering a node whose variant is missing would write it
     * undisrupted into every layer and then drop it from the sorted pass. Such a node must stay in
     * the sorted pass instead.
     *
     * A `model` with no material resolves to `pbr@1` at draw time when its GLB is PBR
     * (`ModelRenderer.hasActiveGlbPbr`), which is not known at partition time, so both variants are
     * required for the unlit case.
     */
    fun isProgramAvailable(
        type: String,
        templateId: String?,
        unlitOit: Int,
        lambertOit: Int,
        pbrOit: Int
    ): Boolean = when {
        type == "sprite" -> unlitOit != 0
        templateId == "pbr@1" -> pbrOit != 0 || lambertOit != 0
        templateId == "lambert@1" -> lambertOit != 0
        else -> unlitOit != 0 && pbrOit != 0
    }

    /**
     * CPU mirror of the peel discard test: pass 0 keeps fragments nearer than the opaque depth;
     * later passes keep fragments *strictly* farther than the previous layer's peeled depth, so a
     * surface already peeled into layer `i-1` cannot be peeled again into layer `i`.
     *
     * The bias absorbs the 24-bit quantization of the layer depth targets, where an exactly
     * re-drawn fragment can read back slightly nearer than it wrote.
     */
    fun keepFragment(
        pass: Int,
        fragmentZ: Float,
        previousLayerDepth: Float,
        bias: Float = 1e-5f
    ): Boolean = if (pass == 0) {
        fragmentZ < previousLayerDepth - bias
    } else {
        fragmentZ > previousLayerDepth + bias
    }
}