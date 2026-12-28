package com.example.engine.capability

import com.example.engine.scene.CompiledEffect

/**
 * XACA X5.1 runtime integration flag. OFF by default: legacy xfilter/3 and the existing governor
 * tier path remain the default experience until a release explicitly enables plan activation.
 */
object XacaFeatureFlags {
    @Volatile
    var executionPlanActivationEnabled: Boolean = false
}

/**
 * Immutable runtime snapshot published atomically by the repository after genuine GPU readiness.
 * The package, compiled effect and pinned [ExecutionPlan] always travel together; legacy packages
 * have `executionPlan == null` and `activationGeneration == 0`.
 */
data class RuntimeExecutionSnapshot(
    val filterId: String?,
    val packageId: String?,
    val effect: CompiledEffect?,
    val executionPlan: ExecutionPlan?,
    val activationGeneration: Long,
    val epoch: Long = 0L
) {
    val planId: String? get() = executionPlan?.planId
    val contractHash: String? get() = executionPlan?.contractHash
    val variantId: String? get() = executionPlan?.variantId
    val isXacaPlan: Boolean get() = executionPlan != null

    companion object {
        val EMPTY = RuntimeExecutionSnapshot(null, null, null, null, 0L, 0L)
    }
}

/**
 * Plan/resource-scoped cache identity: package/version, deterministic plan id, variant, texture
 * resource setting and EGL context generation. Prevents cross-plan effect/asset reuse and stale
 * upload tasks, and makes an EGL generation change a cache miss.
 */
data class PlanCacheIdentity(
    val packageId: String,
    val packageVersion: String,
    val planId: String,
    val variantId: String,
    val textureMaxSize: Int,
    val contextGeneration: Int
) {
    override fun toString(): String =
        "$packageId@$packageVersion#$planId/$variantId@max$textureMaxSize/g$contextGeneration"

    companion object {
        fun of(plan: ExecutionPlan, textureMaxSize: Int, contextGeneration: Int): PlanCacheIdentity =
            PlanCacheIdentity(
                packageId = plan.packageId,
                packageVersion = plan.packageVersion,
                planId = plan.planId,
                variantId = plan.variantId,
                textureMaxSize = textureMaxSize,
                contextGeneration = contextGeneration
            )
    }
}
