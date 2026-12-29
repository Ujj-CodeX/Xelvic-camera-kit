package com.example.engine.capability

import android.util.Log
import com.example.BuildConfig
import com.example.engine.scene.CompiledEffect

/**
 * XACA runtime integration flag.
 *
 * Temporary debug verification default: debug builds enable plan activation by default; release
 * builds remain OFF and the setter clamps to false outside debug, so production can never enter the
 * plan path implicitly. xfilter/3 packages still take the legacy path even when enabled, because
 * they have no xfilter/4 visual contract.
 */
object XacaFeatureFlags {
    /** Compile-time build-type default (debug = enabled, release = disabled). */
    val debugBuildDefaultEnabled: Boolean
        get() = BuildConfig.DEBUG

    @Volatile
    var executionPlanActivationEnabled: Boolean = BuildConfig.DEBUG
        set(value) {
            field = value && BuildConfig.DEBUG
        }
}

/**
 * Temporary X5 activation-verification diagnostics. Every decision line records: XACA enabled,
 * package id/schema, actual runtime path, planId, variantId and fallback reason (or `-`).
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
        enabled: Boolean = XacaFeatureFlags.executionPlanActivationEnabled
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
