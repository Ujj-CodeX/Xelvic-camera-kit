package com.example.engine.capability

import com.example.engine.scene.CompiledEffect

/**
 * XACA X4.2 — deterministic, ExecutionPlan-driven selective asset selection.
 *
 * This is pure selection logic: it computes which compiled asset ids a preload should decode/upload
 * for one selected plan. It does not load bytes, build GPU resources, activate a plan, or touch
 * runtime rendering. Legacy packages use [legacyFullLoad] and keep loading every declared asset.
 */
data class SelectivePreloadPlan(
    val packageId: String,
    val variantId: String?,
    val planId: String?,
    val assetIds: List<String>,
    val legacyFullLoad: Boolean
)

sealed class SelectivePreloadResult {
    data class Ready(val plan: SelectivePreloadPlan) : SelectivePreloadResult()
    data class Invalid(val reason: String) : SelectivePreloadResult()
}

object SelectivePreloadPlanner {

    /** Legacy xfilter/3 behaviour: every declared asset is staged, in compiled asset-map order. */
    fun legacyFullLoad(effect: CompiledEffect): SelectivePreloadPlan = SelectivePreloadPlan(
        packageId = effect.packageId,
        variantId = null,
        planId = null,
        assetIds = effect.assets.keys.sorted(),
        legacyFullLoad = true
    )

    /**
     * Resolves the authoritative executable closure required by [plan] against the compiled
     * xfilter/4 [effect] via [ExecutionPlanBinder].
     *
     * Assets belonging only to unselected variants or unused declarations are excluded, and
     * unsupported `plan.execution` mappings or undeclared asset references fail closed.
     */
    fun forExecutionPlan(plan: ExecutionPlan, effect: CompiledEffect): SelectivePreloadResult =
        when (val bound = ExecutionPlanBinder.bind(plan, effect)) {
            is ExecutionPlanBindingResult.Bound -> SelectivePreloadResult.Ready(bound.preloadPlan)
            is ExecutionPlanBindingResult.Invalid -> SelectivePreloadResult.Invalid(bound.reason)
        }
}
