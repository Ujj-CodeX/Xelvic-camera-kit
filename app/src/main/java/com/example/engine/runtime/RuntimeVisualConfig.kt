package com.example.engine.runtime

import com.example.engine.capability.ExecutionPlan
import kotlin.math.abs

/**
 * XACA A01 — immutable visual execution configuration resolved strictly from a pinned
 * [ExecutionPlan] and certified [RuntimeControlState].
 *
 * Replaces legacy Tier A/B/C appearance selection, `TierPolicy`, `QualityPlan`, `activeTier`,
 * `tierOverrides`, and `minTier`. Contains zero tier ids, zero show/hide node overrides, zero
 * disabled-behavior/pass lists, zero parameter overrides, and zero AA/OIT/occluder visual demotion.
 *
 * - [textureMaxSize] comes from the active [ExecutionPlan.budgets.maxTextureDim] bounded by
 *   measured device capability (or [DEFAULT_TEXTURE_MAX_SIZE] when the plan declares no cap).
 * - [passScaleOverrides] comes exclusively from engine-approved, certified
 *   [ExecutionPlan.runtimeControls] currently active in [RuntimeControlState].
 */
data class RuntimeVisualConfig(
    val planId: String?,
    val variantId: String?,
    val textureMaxSize: Int = DEFAULT_TEXTURE_MAX_SIZE,
    val passScaleOverrides: Map<String, Float> = emptyMap()
) {
    /**
     * Resolves the certified runtime post scale for [nodeId] (or [effectName]) in `{0.25f, 0.5f, 1.0f}`.
     * Returns `1.0f` unless an approved certified runtime control explicitly scales that target.
     */
    fun resolvePostScale(nodeId: String, effectName: String = ""): Float {
        val raw = passScaleOverrides[nodeId]
            ?: effectName.takeIf { it.isNotEmpty() }?.let { passScaleOverrides[it] }
            ?: 1.0f
        return snapPostScale(raw)
    }

    companion object {
        const val DEFAULT_TEXTURE_MAX_SIZE: Int = 1024
        const val MIN_TEXTURE_MAX_SIZE: Int = 64

        /**
         * Plan-free authored configuration used only for planless/Normal helper paths or direct
         * low-level renderer tests. Never carries tier ids or tier overrides.
         */
        val AUTHORED_DEFAULT = RuntimeVisualConfig(
            planId = null,
            variantId = null,
            textureMaxSize = DEFAULT_TEXTURE_MAX_SIZE,
            passScaleOverrides = emptyMap()
        )

        /**
         * Snaps a finite scale factor to the discrete RT pool steps `{0.25f, 0.5f, 1.0f}`.
         * Non-finite or out-of-range values resolve safely to `1.0f`.
         */
        fun snapPostScale(raw: Float): Float {
            if (!raw.isFinite() || raw <= 0f || raw >= 0.75f) return 1.0f
            return if (abs(raw - 0.25f) <= abs(raw - 0.5f)) 0.25f else 0.5f
        }

        /**
         * Derives the texture size bound from [plan]'s declared `budgets.maxTextureDim`, bounded
         * by [deviceMaxTextureSize] when measured (`> 0`).
         */
        fun resolveTextureMaxSize(
            plan: ExecutionPlan,
            deviceMaxTextureSize: Int? = null
        ): Int {
            val budgetDim = plan.budgets.maxTextureDim
                ?.takeIf { it >= MIN_TEXTURE_MAX_SIZE }
                ?: DEFAULT_TEXTURE_MAX_SIZE
            val deviceCap = deviceMaxTextureSize?.takeIf { it >= MIN_TEXTURE_MAX_SIZE }
            return if (deviceCap != null) minOf(budgetDim, deviceCap) else budgetDim
        }

        /**
         * Builds the immutable frame/capture [RuntimeVisualConfig] from [plan] and optional
         * certified [controlState] (+ optional measured [deviceMaxTextureSize]).
         */
        fun fromExecutionPlan(
            plan: ExecutionPlan,
            controlState: RuntimeControlState? = null,
            deviceMaxTextureSize: Int? = null
        ): RuntimeVisualConfig {
            val base = RuntimeVisualConfig(
                planId = plan.planId,
                variantId = plan.variantId,
                textureMaxSize = resolveTextureMaxSize(plan, deviceMaxTextureSize),
                passScaleOverrides = emptyMap()
            )
            return RuntimeControlConfigApplier.apply(base, plan, controlState)
        }
    }
}
