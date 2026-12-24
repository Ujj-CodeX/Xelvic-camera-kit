package com.example.engine.render

import android.opengl.GLES30
import com.example.engine.perception.MultiFaceSupport

/**
 * Category 10 W2 (P-W2.0): conservative animation capacity negotiation.
 *
 * Phase 5 limits (8 morph targets, 32 skin joints) remain the defaults so every existing package
 * keeps its exact behaviour. Expanded capacity (16 targets, 48 joints) is **capability-gated**:
 * it requires both the verification gate ([HIGH_CAPACITY_VERIFIED]) and a runtime
 * `GL_MAX_VERTEX_UNIFORM_VECTORS` probe. Until hardware verification flips the gate (and the
 * shader `uJoints` palette is expanded with it), every negotiation resolves to the conservative
 * limits.
 *
 * The morph workload guard bounds per-face work (`vertices × targets`) and is divided by the
 * configured face-instance count so multi-face rendering does not multiply morph cost past the
 * engine-wide budget ([MAX_MORPH_VERTEX_TARGETS]).
 */
data class AnimationCapacity(
    val maxMorphTargets: Int,
    val maxJoints: Int,
    /** Per-face morph workload allowance (`vertices × targets`) for this face count. */
    val maxMorphVertexTargets: Int,
    /** Face instances the workload allowance was divided by (1..[MultiFaceSupport.MAX_SUPPORTED_FACES]). */
    val maxFaceInstances: Int
) {
    companion object {
        const val DEFAULT_MAX_MORPH_TARGETS = 8
        const val DEFAULT_MAX_JOINTS = 32
        const val HIGH_MAX_MORPH_TARGETS = 16
        const val HIGH_MAX_JOINTS = 48

        /** Engine-wide per-mesh morph workload budget across all face instances. */
        const val MAX_MORPH_VERTEX_TARGETS = 32_000

        /** Minimum `GL_MAX_VERTEX_UNIFORM_VECTORS` needed for a 48-joint palette + model uniforms. */
        const val REQUIRED_VERTEX_UNIFORM_VECTORS_AT_48 = 208

        /**
         * Expanded capacity stays gated until hardware verification: the 48-joint shader palette
         * expansion and the device uniform probe must be validated on real hardware first.
         */
        const val HIGH_CAPACITY_VERIFIED = false

        val CONSERVATIVE = AnimationCapacity(
            maxMorphTargets = DEFAULT_MAX_MORPH_TARGETS,
            maxJoints = DEFAULT_MAX_JOINTS,
            maxMorphVertexTargets = MAX_MORPH_VERTEX_TARGETS,
            maxFaceInstances = 1
        )

        /**
         * Resolves the effective capacity for a load. [uniformVectorProbe] is only invoked when
         * [highCapacityVerified] is true, so the gated-off default never touches GL.
         */
        fun negotiate(
            faceInstances: Int = 1,
            uniformVectorProbe: () -> Int = { probeVertexUniformVectors() },
            highCapacityVerified: Boolean = HIGH_CAPACITY_VERIFIED
        ): AnimationCapacity {
            val faces = faceInstances.coerceIn(1, MultiFaceSupport.MAX_SUPPORTED_FACES)
            val expanded = highCapacityVerified &&
                uniformVectorProbe() >= REQUIRED_VERTEX_UNIFORM_VECTORS_AT_48
            return AnimationCapacity(
                maxMorphTargets = if (expanded) HIGH_MAX_MORPH_TARGETS else DEFAULT_MAX_MORPH_TARGETS,
                maxJoints = if (expanded) HIGH_MAX_JOINTS else DEFAULT_MAX_JOINTS,
                maxMorphVertexTargets = MAX_MORPH_VERTEX_TARGETS / faces,
                maxFaceInstances = faces
            )
        }

        /** True only when the verification gate is open and the runtime uniform probe passes. */
        fun isHighCapacityAvailable(): Boolean =
            HIGH_CAPACITY_VERIFIED &&
                probeVertexUniformVectors() >= REQUIRED_VERTEX_UNIFORM_VECTORS_AT_48

        private var probedVertexUniformVectors: Int = -1

        /**
         * Measure-once `GL_MAX_VERTEX_UNIFORM_VECTORS` probe. Returns `0` (unknown) when no GL
         * context is current and does not cache that miss, so a later active context can probe.
         */
        fun probeVertexUniformVectors(): Int {
            if (probedVertexUniformVectors >= 0) return probedVertexUniformVectors
            if (!GlContextGuard.isCurrent()) return 0
            val vectors = try {
                val out = IntArray(1)
                GLES30.glGetIntegerv(GLES30.GL_MAX_VERTEX_UNIFORM_VECTORS, out, 0)
                out[0]
            } catch (_: Throwable) {
                0
            }
            if (vectors > 0) probedVertexUniformVectors = vectors
            return vectors
        }

        internal fun resetProbeForTest() {
            probedVertexUniformVectors = -1
        }
    }
}
