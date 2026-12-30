package com.example.engine.capability

import android.util.Log
import com.example.engine.scene.CompiledEffect

/**
 * XACA A01 — standalone XACA runtime constants.
 *
 * XACA is the exclusive filter execution runtime in both debug and release builds. There is no
 * feature flag to disable XACA or re-enter legacy filter activation/tier fallback.
 */
object XacaRuntime {
    const val EXCLUSIVE_XACA_ENABLED: Boolean = true
}

/**
 * XACA activation diagnostics. Every decision line records package id/schema, actual runtime path,
 * planId, variantId and failure/rejection reason (or `-`).
 */
object XacaRuntimeDiagnostics {
    const val TAG = "XacaActivation"

    fun log(
        site: String,
        packageId: String?,
        packageSchema: String?,
        runtimePath: String,
        planId: String? = null,
        variantId: String? = null,
        fallbackReason: String? = null,
        enabled: Boolean = XacaRuntime.EXCLUSIVE_XACA_ENABLED
    ) {
        Log.i(
            TAG,
            "XACA xacaEnabled=$enabled packageId=${packageId ?: "-"} " +
                "packageSchema=${packageSchema ?: "-"} runtimePath=$runtimePath " +
                "planId=${planId ?: "-"} variantId=${variantId ?: "-"} " +
                "fallbackReason=${fallbackReason ?: "-"} site=$site"
        )
    }
}

/**
 * Immutable runtime snapshot published atomically by the repository after genuine GPU readiness.
 *
 * - Normal camera operates without a filter or execution plan ([EMPTY], [isNormal] == true).
 * - Active filter execution always carries a compiled [effect] bound to an immutable
 *   [executionPlan] ([isXacaPlan] == true).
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
    val isXacaPlan: Boolean get() = effect != null && executionPlan != null
    val isNormal: Boolean get() = effect == null && executionPlan == null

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
