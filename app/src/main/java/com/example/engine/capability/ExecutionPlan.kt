package com.example.engine.capability

import com.example.engine.contract.PreservedSemantics
import com.example.engine.contract.RuntimeControlDeclaration
import com.example.engine.contract.VariantStatus
import com.example.engine.scene.CompiledBudgets

/**
 * XACA X4.1 — immutable ExecutionPlan and pure resolver inputs/results.
 *
 * X4.1 is selection only: nothing in the render, preload, installer, governor or tracking paths
 * reads these types yet. Legacy packages keep their existing path; a package without an xfilter/4
 * visual contract resolves to [PlanUnsupportedReason.LEGACY_PACKAGE_NO_VISUAL_CONTRACT].
 */

/**
 * Deterministic identity of an [ExecutionPlan].
 *
 * [planId] is derived only from stable resolution inputs (package/version, compiled contract,
 * selected variant/execution/assets, budgets, compatibility keys and stable capability facts). It
 * never includes wall-clock timestamps, provenance timestamps, or activation generation.
 */
data class PlanIdentity(
    val planId: String,
    val contractHash: String
)

/**
 * Immutable, activation-scoped plan produced by [ExecutionPlanResolver].
 *
 * [identity] is deterministic for a given set of resolution inputs. [activationGeneration] is
 * assigned by the activation owner (X4.2+) and is deliberately excluded from [PlanIdentity] and
 * [planId]; use [withActivationGeneration] to bind a generation while keeping the same identity.
 */
data class ExecutionPlan(
    val identity: PlanIdentity,
    val activationGeneration: Long,
    val packageId: String,
    val packageVersion: String,
    val variantId: String,
    val variantStatus: VariantStatus,
    val productionCompatible: Boolean,
    val selectedAssets: List<String>,
    val requiredEffects: List<String>,
    val preserve: PreservedSemantics,
    /** Effective execution for every required effect: universal base with variant overrides. */
    val execution: Map<String, String>,
    val budgets: CompiledBudgets,
    val compatibilityKeys: CapabilityCompatibilityKeys,
    /**
     * X5.4: immutable certified runtime control policy carried by the plan. Only engine-approved
     * appearance-preserving controls (currently post-node reduced-resolution scale) may appear;
     * runtime state changes which certified controls are active, never this list or the authored
     * visual contract.
     */
    val runtimeControls: List<RuntimeControlDeclaration> = emptyList()
) {
    val planId: String get() = identity.planId
    val contractHash: String get() = identity.contractHash

    /** Bind an activation generation without changing the deterministic identity. */
    fun withActivationGeneration(generation: Long): ExecutionPlan = copy(activationGeneration = generation)
}

/**
 * Optional measured/estimated resource evidence for one candidate variant.
 *
 * Every reading uses the X2 [CapabilityReading] provenance. Missing or unavailable readings are
 * unknown: they are never interpreted as zero cost and never assumed to satisfy a budget.
 */
data class VariantResourceEvidence(
    val variantId: String,
    val frameMsP95: CapabilityReading<Float>? = null,
    val activationMs: CapabilityReading<Float>? = null,
    val packageBytes: CapabilityReading<Long>? = null,
    val textureDim: CapabilityReading<Int>? = null,
    val triangles: CapabilityReading<Int>? = null,
    val skinnedTriangles: CapabilityReading<Int>? = null,
    val drawCalls: CapabilityReading<Int>? = null,
    val targets: CapabilityReading<Int>? = null,
    val renderTargetBytes: CapabilityReading<Long>? = null,
    val nodes: CapabilityReading<Int>? = null,
    val behaviors: CapabilityReading<Int>? = null
)

/** Explicit execution mode: experimental variants are never eligible in [PRODUCTION]. */
enum class PlanExecutionMode { PRODUCTION, DEBUG_TESTING }

data class ExecutionPlanResolverOptions(
    val mode: PlanExecutionMode = PlanExecutionMode.PRODUCTION,
    /**
     * Optional headroom margin a non-universal variant must beat against the universal baseline:
     * variant cost must be below `universalCost * (1 - ratio)`. Ratio is clamped to `[0, 1]`.
     */
    val requiredVariantImprovementRatio: Float = 0f
)

enum class PlanUnsupportedReason {
    LEGACY_PACKAGE_NO_VISUAL_CONTRACT,
    INVALID_VISUAL_CONTRACT,
    MISSING_DECLARED_BUDGETS,
    REQUIRED_CAPABILITY_UNSATISFIED,
    NO_COMPATIBLE_VARIANT
}

/** Explainable evaluation of one contract variant; never affects selection by itself. */
data class PlanCandidateEvaluation(
    val variantId: String,
    val status: VariantStatus,
    val eligibleByMode: Boolean,
    val requiredCapabilitiesSatisfied: Boolean,
    val budgetsSatisfied: Boolean,
    val contractPreserved: Boolean,
    val knownFrameMsP95: Float?,
    val rejectionReasons: List<String>,
    val viable: Boolean
)

sealed class PlanResolution {
    data class Selected(
        val plan: ExecutionPlan,
        val selectionReason: String,
        val candidates: List<PlanCandidateEvaluation>
    ) : PlanResolution()

    data class Unsupported(
        val reason: PlanUnsupportedReason,
        val explanation: String,
        val candidates: List<PlanCandidateEvaluation> = emptyList()
    ) : PlanResolution()
}
