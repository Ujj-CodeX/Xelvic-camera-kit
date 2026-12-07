package com.example.engine.render

import com.example.engine.scene.CompiledEffect

/**
 * R3 MSAA policy.
 *
 * Only the `$scene` target is multisampled in this phase. The target's `antialiasing`/`msaaSamples`/
 * `msaaStrategy` select the requested sample count; `whenRequired` disables MSAA when the scene
 * camera has no 3D geometry (models, face mesh or occluders), matching Snap's "MSAA only for 3D
 * cameras" guidance.
 */
object MsaaPolicy {
    const val MIN_SAMPLES = 2
    const val MAX_SAMPLES = 4

    fun resolveSamples(
        effect: CompiledEffect,
        tierDisablesMsaa: Boolean = false,
        /**
         * R5: when the target requests TAA and TAA is active, MSAA stays off. When TAA is demoted
         * (tier/capability), the target's MSAA sample request is used as the fallback.
         */
        taaActive: Boolean = true
    ): Int {
        if (tierDisablesMsaa) return 1
        val target = effect.renderResources.renderTargets[CompiledRenderResources.SCENE_TARGET]
            ?: return 1
        if (target.antiAliasing == AntiAliasingMode.TAA && taaActive) return 1
        if (target.antiAliasing != AntiAliasingMode.MSAA &&
            target.antiAliasing != AntiAliasingMode.TAA
        ) {
            return 1
        }
        val requested = if (target.msaaSamples in MIN_SAMPLES..MAX_SAMPLES) {
            target.msaaSamples
        } else {
            MAX_SAMPLES
        }
        if (target.msaaStrategy == MsaaStrategy.WHEN_REQUIRED && !has3DContent(effect)) {
            return 1
        }
        return requested
    }

    fun has3DContent(effect: CompiledEffect): Boolean {
        val layers = effect.renderResources.sceneCamera.layers
        return effect.nodes.any { node ->
            node.layer in layers && when (node.type) {
                "model", "faceMesh", "occluder" -> true
                else -> false
            }
        }
    }
}
