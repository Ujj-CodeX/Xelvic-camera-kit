package com.example.engine.render

/**
 * Category 10 W2 (P-W2.5): per-face/per-node animation pose state.
 *
 * `ModelRenderer` previously wrote evaluated TRS and matrices into the shared [GlbLoader.GlbNode]
 * objects owned by the cached [GlbLoader.GlbModel], so a second face (or a later node using the
 * same asset) overwrote the pose the first face had rendered with — and the TAA velocity pass read
 * whatever the last colour-pass face left behind. This snapshot holds the same evaluated data in
 * flat, reusable arrays; one instance is owned per (faceIndex, compiled node index) by
 * [RenderGraph] and passed into [GlbPoseEvaluator], [ModelRenderer] and [GlbSkinning].
 *
 * Arrays are allocated once per state (when a model is first drawn for that face/node) and never
 * per frame.
 */
class GlbPoseState(val nodeCount: Int) {
    val currentTranslation = FloatArray(nodeCount * 3)
    val currentRotation = FloatArray(nodeCount * 4) { if (it % 4 == 3) 1f else 0f }
    val currentScale = FloatArray(nodeCount * 3) { 1f }
    val localMatrix = FloatArray(nodeCount * 16)
    val worldMatrix = FloatArray(nodeCount * 16)
    val rootRelativeMatrix = FloatArray(nodeCount * 16)
    /** R5: previous-frame world matrices for the rigid TAA velocity pass. */
    val previousWorldMatrix = FloatArray(nodeCount * 16)

    // Category 10 W2 (P-W2.4): reusable weighted clip-blend accumulators (zero per-frame alloc).
    val accTranslation = FloatArray(nodeCount * 3)
    val accRotation = FloatArray(nodeCount * 4)
    val accScale = FloatArray(nodeCount * 3)
    /** Per-node accumulated weights: `[node*3]` translation, `[+1]` rotation, `[+2]` scale. */
    val accWeight = FloatArray(nodeCount * 3)
}
