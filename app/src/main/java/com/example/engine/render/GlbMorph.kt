package com.example.engine.render

import com.example.engine.scene.MorphBinding

/**
 * Phase 5: CPU morph-target evaluation. Position deltas are applied on upload / in the CPU still
 * path (the audit allows either shader or upload application), so no per-frame allocation is
 * required beyond the caller-provided output array.
 */
object GlbMorph {

    /**
     * Resolves the per-target weights into [out]: glTF `mesh.weights` defaults overridden by the
     * node's `morphWeights` bindings (`signal * scale + offset`, clamped 0..1).
     * Returns the number of targets that should be applied (bounded by the mesh and [out]).
     */
    fun computeWeights(
        mesh: GlbLoader.GlbMesh,
        bindings: List<MorphBinding>,
        signalSlots: FloatArray,
        out: FloatArray
    ): Int {
        val defaults = mesh.defaultMorphWeights
        var n = minOf(defaults.size, out.size)
        for (i in 0 until n) out[i] = defaults[i]
        for (i in n until out.size) out[i] = 0f

        for (i in bindings.indices) {
            val b = bindings[i]
            if (b.targetIndex !in out.indices) continue
            val slotValue = if (b.signalSlot in signalSlots.indices) signalSlots[b.signalSlot] else 0f
            out[b.targetIndex] = (slotValue * b.scale + b.offset).coerceIn(0f, 1f)
        }
        return minOf(mesh.morphTargets.size, out.size)
    }

    /**
     * Writes `base + Σ weight[t] * target[t].positionDelta` into [out]. [weights] must hold at
     * least the applied target count. Returns the number of targets applied.
     */
    fun computePositions(
        mesh: GlbLoader.GlbMesh,
        weights: FloatArray,
        out: FloatArray
    ): Int {
        val base = mesh.cpuPositions
        val size = minOf(base.size, out.size)
        System.arraycopy(base, 0, out, 0, size)
        if (out.size > size) java.util.Arrays.fill(out, size, out.size, 0f)

        val targetCount = minOf(mesh.morphTargets.size, weights.size)
        for (t in 0 until targetCount) {
            val w = weights[t]
            if (w == 0f) continue
            val deltas = mesh.morphTargets[t].positionDeltas
            val n = minOf(size, deltas.size)
            for (i in 0 until n) out[i] += w * deltas[i]
        }
        return targetCount
    }
}
