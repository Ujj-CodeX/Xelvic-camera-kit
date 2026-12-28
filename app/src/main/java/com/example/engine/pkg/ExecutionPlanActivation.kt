package com.example.engine.pkg

import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.PlanCacheIdentity
import com.example.engine.scene.CompiledEffect

/**
 * XACA X4.3 — GPU-ready, generation-safe activation state for an xfilter/4 ExecutionPlan.
 *
 * Activation generation is assigned monotonically per preparation request and is separate from the
 * deterministic [ExecutionPlan.planId]. The plan is pinned with that generation for the whole
 * activation; newer requests supersede older pending ones and stale generations can never activate.
 */
enum class PlanActivationState {
    AWAITING_GPU_UPLOAD,
    READY_FOR_ACTIVATION,
    ACTIVATED,
    FAILED,
    SUPERSEDED
}

data class PlanActivationTicket(
    val activationGeneration: Long,
    val packageId: String,
    val plan: ExecutionPlan,
    val requiredAssetIds: List<String>,
    val state: PlanActivationState,
    val preparedContextGeneration: Int,
    val readyContextGeneration: Int? = null,
    val remainingGpuUploads: Int = 0,
    val failureReason: String? = null,
    val cacheKey: PlanCacheIdentity? = null
) {
    val planId: String get() = plan.planId
    val contractHash: String get() = plan.contractHash
    val variantId: String get() = plan.variantId
}

sealed class PlanPreparationResult {
    data class Prepared(
        val ticket: PlanActivationTicket,
        val effect: CompiledEffect
    ) : PlanPreparationResult()

    data class Failed(
        val activationGeneration: Long,
        val packageId: String,
        val reason: String
    ) : PlanPreparationResult()
}

sealed class PlanActivationResult {
    data class Pending(
        val activationGeneration: Long,
        val packageId: String,
        val remainingGpuUploads: Int
    ) : PlanActivationResult()

    data class Activated(
        val activeEffect: CompiledEffect,
        val plan: ExecutionPlan,
        val trackerFlags: PackagePreloader.TrackerOutputFlags,
        val activationGeneration: Long,
        val cameraRestarted: Boolean = false,
        val trackerRestarted: Boolean = false
    ) : PlanActivationResult()

    data class RolledBack(
        val preservedEffect: CompiledEffect?,
        val failedPackageId: String,
        val activationGeneration: Long,
        val failureReason: String
    ) : PlanActivationResult()
}

data class ActivePlanActivation(
    val activationGeneration: Long,
    val packageId: String,
    val plan: ExecutionPlan,
    val effect: CompiledEffect,
    val trackerFlags: PackagePreloader.TrackerOutputFlags,
    val cacheKey: PlanCacheIdentity? = null,
    val assetPaths: List<String> = emptyList()
)
