package com.example.engine.capability

import com.example.engine.contract.CapabilityOperator
import com.example.engine.contract.CapabilityRequirement
import com.example.engine.contract.CapabilityType
import com.example.engine.contract.CertificationMetadata
import com.example.engine.contract.CompiledVariant
import com.example.engine.contract.CompiledVisualContract
import com.example.engine.contract.PreservedSemantics
import com.example.engine.contract.RuntimeControlDeclaration
import com.example.engine.contract.RuntimeControlKind
import com.example.engine.contract.VariantStatus
import com.example.engine.debug.MetricAvailability
import com.example.engine.scene.CompiledBudgets
import java.security.MessageDigest

/**
 * XACA X4.1 — pure, deterministic ExecutionPlan resolver.
 *
 * Inputs are the X3 compiled visual contract (+ package identity/budgets) and the X2 device
 * capability snapshot (+ optional measured/estimated resource evidence). There are no Android
 * imports, no hardware calls, no filter-specific or device-model-specific branches, and no side
 * effects, so the resolver is testable on a plain JVM.
 *
 * Selection rules:
 *  1. Contract structure must preserve required effects and semantics; otherwise unsupported.
 *  2. Package budgets must be declared (xfilter/4 contract requirement).
 *  3. Top-level capability requirements must be verifiably satisfied; unknown readings are not
 *     treated as satisfied.
 *  4. A variant is viable only when its mode status, capability requirements, declared budgets and
 *     effective execution preserve all required effects.
 *  5. Universal-first: the universal variant is the baseline. A non-universal variant is selected
 *     only when it is viable and its known frame cost beats the universal baseline's known cost
 *     (with the optional headroom ratio). Unknown cost is never treated as zero.
 *  6. If universal is not viable, compatible variants are ranked by known cost ascending (unknown
 *     cost last, never zero), then by stable variant id.
 */
object ExecutionPlanResolver {

    const val UNIVERSAL_VARIANT_ID = "universal"

    fun resolve(
        packageId: String,
        packageVersion: String = "",
        contract: CompiledVisualContract?,
        budgets: CompiledBudgets,
        snapshot: DeviceCapabilitySnapshot,
        resourceEvidence: List<VariantResourceEvidence> = emptyList(),
        options: ExecutionPlanResolverOptions = ExecutionPlanResolverOptions()
    ): PlanResolution {
        if (contract == null) {
            return PlanResolution.Unsupported(
                PlanUnsupportedReason.LEGACY_PACKAGE_NO_VISUAL_CONTRACT,
                "Package '$packageId' has no xfilter/4 visual contract; keep the existing legacy path"
            )
        }
        if (!contract.preserve.allPreserved) {
            return invalidContract(
                "visual contract must preserve conditional visibility, animations, triggers, " +
                    "face lifecycle, user parameters and multiFace"
            )
        }
        if (contract.requiredEffects.isEmpty()) {
            return invalidContract("visual contract requiredEffects must not be empty")
        }
        val requiredEffectIds = contract.requiredEffects.map { it.id }
        if (requiredEffectIds.any { it.isBlank() } || requiredEffectIds.distinct().size != requiredEffectIds.size) {
            return invalidContract("visual contract requiredEffects ids must be non-empty and unique")
        }
        val universal = contract.variants.firstOrNull { it.id == UNIVERSAL_VARIANT_ID }
            ?: return invalidContract("visual contract has no '$UNIVERSAL_VARIANT_ID' variant")
        for (effectId in requiredEffectIds) {
            if (universal.execution[effectId].isNullOrBlank()) {
                return invalidContract(
                    "universal variant does not provide execution for required effect '$effectId'"
                )
            }
        }
        if (!budgets.isDeclared) {
            return PlanResolution.Unsupported(
                PlanUnsupportedReason.MISSING_DECLARED_BUDGETS,
                "xfilter/4 package '$packageId' requires a declared budgets block"
            )
        }
        // X5.4: any runtime control carried by the plan must be a supported, engine-approved
        // declaration. Fail closed instead of silently filtering or applying an unproven control.
        val runtimeControlError = validateRuntimeControls(contract.runtimeControls)
        if (runtimeControlError != null) {
            return invalidContract(runtimeControlError)
        }

        val topLevelFailures = evaluateRequirements(contract.capabilityRequirements, snapshot)
        if (topLevelFailures.isNotEmpty()) {
            return PlanResolution.Unsupported(
                PlanUnsupportedReason.REQUIRED_CAPABILITY_UNSATISFIED,
                "Required capabilities not satisfied: ${topLevelFailures.joinToString("; ")}"
            )
        }

        val evidenceByVariant = resourceEvidence
            .sortedBy { it.variantId }
            .associateBy { it.variantId }

        val candidates = contract.variants.map { variant ->
            val reasons = ArrayList<String>()
            val eligible = isEligibleByMode(variant, options.mode, reasons)

            val capabilityFailures = evaluateRequirements(variant.capabilityRequirements, snapshot)
            if (capabilityFailures.isNotEmpty()) reasons += capabilityFailures

            val budgetFailures = budgetViolations(budgets, evidenceByVariant[variant.id])
            reasons += budgetFailures

            val effective = effectiveExecution(universal, variant)
            val missingEffects = requiredEffectIds.filter { effective[it].isNullOrBlank() }
            val preserved = missingEffects.isEmpty()
            if (!preserved) {
                reasons += "contract.requiredEffects: effective execution misses ${missingEffects.joinToString(", ")}"
            }

            val knownCost = finiteCost(evidenceByVariant[variant.id]?.frameMsP95)
            Candidate(
                variant = variant,
                evaluation = PlanCandidateEvaluation(
                    variantId = variant.id,
                    status = variant.status,
                    eligibleByMode = eligible,
                    requiredCapabilitiesSatisfied = capabilityFailures.isEmpty(),
                    budgetsSatisfied = budgetFailures.isEmpty(),
                    contractPreserved = preserved,
                    knownFrameMsP95 = knownCost,
                    rejectionReasons = reasons,
                    viable = eligible && capabilityFailures.isEmpty() && budgetFailures.isEmpty() && preserved
                )
            )
        }

        val evaluations = candidates.map { it.evaluation }
        val viable = candidates.filter { it.evaluation.viable }
        if (viable.isEmpty()) {
            val details = evaluations.joinToString("; ") { eval ->
                "${eval.variantId}: ${eval.rejectionReasons.joinToString("; ")}"
            }
            return PlanResolution.Unsupported(
                PlanUnsupportedReason.NO_COMPATIBLE_VARIANT,
                "No compatible variant for package '$packageId' in mode ${options.mode}: $details",
                evaluations
            )
        }

        val universalCandidate = viable.firstOrNull { it.variant.id == UNIVERSAL_VARIANT_ID }
        val selected: Candidate
        val reason: String
        if (universalCandidate != null) {
            val universalCost = universalCandidate.evaluation.knownFrameMsP95
            val ratio = options.requiredVariantImprovementRatio
                .takeIf { it.isFinite() }
                ?.coerceIn(0f, 1f) ?: 0f
            val challengers = if (universalCost == null) {
                emptyList()
            } else {
                val threshold = universalCost * (1f - ratio)
                viable
                    .filter { it.variant.id != UNIVERSAL_VARIANT_ID }
                    .filter { candidate ->
                        val cost = candidate.evaluation.knownFrameMsP95
                        cost != null && cost < threshold
                    }
                    .sortedWith(
                        compareBy<Candidate> { it.evaluation.knownFrameMsP95!! }
                            .thenBy { it.variant.id }
                    )
            }
            if (challengers.isNotEmpty()) {
                selected = challengers.first()
                val cost = selected.evaluation.knownFrameMsP95!!
                reason = "Variant '${selected.variant.id}' selected: known frame cost $cost ms " +
                    "beats universal baseline $universalCost ms (headroom ratio $ratio)"
            } else {
                selected = universalCandidate
                reason = if (universalCost == null) {
                    "Universal variant selected as the conservative baseline: cost evidence is " +
                        "unknown and unknown is not treated as zero"
                } else {
                    "Universal variant selected: universal-first baseline is preferred " +
                        "(no compatible variant has a known lower cost)"
                }
            }
        } else {
            val ordered = viable.sortedWith(
                compareBy<Candidate> { if (it.evaluation.knownFrameMsP95 == null) 1 else 0 }
                    .thenBy { it.evaluation.knownFrameMsP95 ?: 0f }
                    .thenBy { it.variant.id }
            )
            selected = ordered.first()
            val cost = selected.evaluation.knownFrameMsP95
            reason = if (cost != null) {
                "Universal variant is not viable; selected '${selected.variant.id}' with the " +
                    "lowest known frame cost $cost ms"
            } else {
                "Universal variant is not viable; selected '${selected.variant.id}' by stable " +
                    "variant id (cost evidence unknown is not treated as zero)"
            }
        }

        val chosen = selected.variant
        val effective = effectiveExecution(universal, chosen)
        val contractHash = contractHash(contract)
        val identity = PlanIdentity(
            planId = computePlanId(
                packageId = packageId,
                packageVersion = packageVersion,
                contractHash = contractHash,
                variant = chosen,
                requiredEffectIds = requiredEffectIds,
                preserve = contract.preserve,
                execution = effective,
                budgets = budgets,
                compatibilityKeys = snapshot.compatibilityKeys,
                snapshot = snapshot,
                runtimeControls = contract.runtimeControls
            ),
            contractHash = contractHash
        )
        val plan = ExecutionPlan(
            identity = identity,
            activationGeneration = 0L,
            packageId = packageId,
            packageVersion = packageVersion,
            variantId = chosen.id,
            variantStatus = chosen.status,
            productionCompatible = chosen.productionCompatible,
            selectedAssets = java.util.Collections.unmodifiableList(ArrayList(chosen.assets)),
            requiredEffects = java.util.Collections.unmodifiableList(ArrayList(requiredEffectIds)),
            preserve = contract.preserve,
            execution = effective,
            budgets = budgets,
            compatibilityKeys = snapshot.compatibilityKeys,
            runtimeControls = java.util.Collections.unmodifiableList(ArrayList(contract.runtimeControls))
        )
        return PlanResolution.Selected(plan, reason, evaluations)
    }

    /** Deterministic SHA-256 of the compiled visual contract content. */
    fun contractHash(contract: CompiledVisualContract): String {
        val canonical = Canonical()
        canonical.field("requiredEffects.count", contract.requiredEffects.size.toString())
        contract.requiredEffects.forEachIndexed { i, effect ->
            canonical.field("requiredEffects[$i].id", effect.id)
            canonical.list("requiredEffects[$i].nodes", effect.nodes)
            canonical.list("requiredEffects[$i].passes", effect.passes)
            canonical.list("requiredEffects[$i].materials", effect.materials)
            canonical.list("requiredEffects[$i].assets", effect.assets)
            canonical.list("requiredEffects[$i].parameters", effect.parameters)
        }
        canonical.field("preserve.conditionalVisibility", contract.preserve.conditionalVisibility.toString())
        canonical.field("preserve.animations", contract.preserve.animations.toString())
        canonical.field("preserve.triggers", contract.preserve.triggers.toString())
        canonical.field("preserve.faceLifecycle", contract.preserve.faceLifecycle.toString())
        canonical.field("preserve.userParameters", contract.preserve.userParameters.toString())
        canonical.field("preserve.multiFace", contract.preserve.multiFace.toString())
        canonical.list(
            "capabilityRequirements",
            contract.capabilityRequirements.map { canonicalRequirement(it) }
        )
        canonical.field("runtimeControls.count", contract.runtimeControls.size.toString())
        canonical.list("runtimeControls", contract.runtimeControls.map { canonicalRuntimeControl(it) })
        canonical.field("variants.count", contract.variants.size.toString())
        contract.variants.forEachIndexed { i, variant ->
            canonical.field("variants[$i].id", variant.id)
            canonical.field("variants[$i].status", variant.status.name)
            canonical.list("variants[$i].assets", variant.assets)
            canonical.field("variants[$i].execution.count", variant.execution.size.toString())
            variant.execution.toSortedMap().entries.forEachIndexed { j, entry ->
                canonical.field("variants[$i].execution[$j].key", entry.key)
                canonical.field("variants[$i].execution[$j].value", entry.value)
            }
            canonical.list(
                "variants[$i].capabilityRequirements",
                variant.capabilityRequirements.map { canonicalRequirement(it) }
            )
            canonical.field("variants[$i].evidenceApproved", variant.evidenceApproved.toString())
            canonical.field("variants[$i].productionCompatible", variant.productionCompatible.toString())
            canonical.field(
                "variants[$i].certification",
                variant.certification?.let { canonicalCertification(it) } ?: "<none>"
            )
        }
        return sha256Hex(canonical.toString())
    }

    // ---------------------------------------------------------------------------------------------
    // Candidate evaluation
    // ---------------------------------------------------------------------------------------------

    private data class Candidate(
        val variant: CompiledVariant,
        val evaluation: PlanCandidateEvaluation
    )

    private fun invalidContract(explanation: String): PlanResolution.Unsupported =
        PlanResolution.Unsupported(PlanUnsupportedReason.INVALID_VISUAL_CONTRACT, explanation)

    /** X5.4: fail closed on unsupported/unapproved runtime controls in a compiled contract. */
    private fun validateRuntimeControls(controls: List<RuntimeControlDeclaration>): String? {
        val seen = HashSet<String>()
        for (control in controls) {
            if (control.id.isBlank()) return "runtimeControl id must be non-empty"
            if (!seen.add(control.id)) return "duplicate runtimeControl id '${control.id}'"
            if (!control.evidenceApproved || !control.productionCompatible) {
                return "runtimeControl '${control.id}' lacks approved engine evidence"
            }
            if (control.kind != RuntimeControlKind.POST_SCALE) {
                return "runtimeControl '${control.id}' kind ${control.kind} is not supported"
            }
            if (control.nodeIds.isEmpty() || control.nodeIds.any { it.isBlank() }) {
                return "runtimeControl '${control.id}' must declare non-empty node ids"
            }
            if (control.scale != 0.25f && control.scale != 0.5f) {
                return "runtimeControl '${control.id}' scale ${control.scale} is not a supported scale"
            }
        }
        return null
    }

    private fun isEligibleByMode(
        variant: CompiledVariant,
        mode: PlanExecutionMode,
        reasons: MutableList<String>
    ): Boolean = when (variant.status) {
        VariantStatus.EXPERIMENTAL -> {
            if (mode == PlanExecutionMode.DEBUG_TESTING) {
                true
            } else {
                reasons += "mode.production: experimental variant '${variant.id}' is only allowed " +
                    "in explicit DEBUG_TESTING mode"
                false
            }
        }
        VariantStatus.CERTIFIED -> {
            if (variant.productionCompatible && variant.evidenceApproved) {
                true
            } else {
                reasons += "certification: certified variant '${variant.id}' lacks approved engine evidence"
                false
            }
        }
    }

    private fun effectiveExecution(
        universal: CompiledVariant,
        variant: CompiledVariant
    ): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        merged.putAll(universal.execution)
        merged.putAll(variant.execution)
        val sorted = java.util.TreeMap<String, String>()
        sorted.putAll(merged)
        return java.util.Collections.unmodifiableMap(sorted)
    }

    private fun evaluateRequirements(
        requirements: List<CapabilityRequirement>,
        snapshot: DeviceCapabilitySnapshot
    ): List<String> = requirements.mapNotNull { requirement ->
        val reading = capabilityReading(snapshot, requirement.key)
            ?: return@mapNotNull "capability '${requirement.key}' is not a known snapshot key"
        val actual = if (reading.availability == MetricAvailability.UNAVAILABLE) {
            null
        } else {
            val raw = reading.valueOrNull
            if (raw is GpuCapabilityClass) raw.name else raw
        }
        if (actual == null) {
            return@mapNotNull "capability '${requirement.key}' is unavailable " +
                "(${reading.availability.name.lowercase()}; unknown is not treated as satisfied)"
        }
        if (!satisfies(requirement, actual)) {
            return@mapNotNull "capability '${requirement.key}' ${describe(requirement)} " +
                "not satisfied by '$actual'"
        }
        null
    }

    private fun capabilityReading(
        snapshot: DeviceCapabilitySnapshot,
        key: String
    ): CapabilityReading<*>? = when (key) {
        "gpu.renderer" -> snapshot.graphics.renderer
        "gpu.vendor" -> snapshot.graphics.vendor
        "gpu.gpuClass" -> snapshot.graphics.gpuClass
        "gpu.requiredGlEsVersion" -> snapshot.graphics.requiredGlEsVersion
        "compute.cpuCoreCount" -> snapshot.compute.cpuCoreCount
        "compute.lowRamDevice" -> snapshot.compute.lowRamDevice
        "compute.entryDeviceClass" -> snapshot.compute.entryDeviceClass
        "compute.inferenceDelegate" -> snapshot.compute.inferenceDelegate
        "memory.totalRamBytes" -> snapshot.memory.totalRamBytes
        "memory.memoryClassMb" -> snapshot.memory.memoryClassMb
        "camera.hasCamera" -> snapshot.cameraDisplay.hasCamera
        "camera.displayMaxRefreshHz" -> snapshot.cameraDisplay.displayMaxRefreshHz
        "thermal.statusApiSupported" -> snapshot.thermal.thermalStatusApiSupported
        "thermal.headroomApiSupported" -> snapshot.thermal.thermalHeadroomApiSupported
        else -> null
    }

    private fun describe(requirement: CapabilityRequirement): String {
        val op = when (requirement.operator) {
            CapabilityOperator.EQ -> "=="
            CapabilityOperator.NE -> "!="
            CapabilityOperator.GE -> ">="
            CapabilityOperator.LE -> "<="
            CapabilityOperator.GT -> ">"
            CapabilityOperator.LT -> "<"
            CapabilityOperator.IN -> "in"
        }
        return "$op ${canonicalValue(requirement.value)}"
    }

    private fun satisfies(requirement: CapabilityRequirement, actual: Any): Boolean {
        if (requirement.operator == CapabilityOperator.IN) {
            val expectedList = requirement.value as? List<*> ?: return false
            return expectedList.any { expected -> scalarEquals(requirement.type, expected, actual) }
        }
        if (!comparableValue(requirement.type, requirement.value) ||
            !comparableValue(requirement.type, actual)
        ) {
            return false
        }
        return when (requirement.operator) {
            CapabilityOperator.EQ -> scalarEquals(requirement.type, requirement.value, actual)
            CapabilityOperator.NE -> !scalarEquals(requirement.type, requirement.value, actual)
            CapabilityOperator.GE -> (scalarCompare(requirement.type, actual, requirement.value) ?: return false) >= 0
            CapabilityOperator.LE -> (scalarCompare(requirement.type, actual, requirement.value) ?: return false) <= 0
            CapabilityOperator.GT -> (scalarCompare(requirement.type, actual, requirement.value) ?: return false) > 0
            CapabilityOperator.LT -> (scalarCompare(requirement.type, actual, requirement.value) ?: return false) < 0
            CapabilityOperator.IN -> false
        }
    }

    private fun comparableValue(type: CapabilityType, value: Any?): Boolean = when (type) {
        CapabilityType.INT -> value is Number && !isFloatingNonIntegral(value)
        CapabilityType.FLOAT -> value is Number && value.toFloat().isFinite()
        CapabilityType.BOOLEAN -> value is Boolean
        CapabilityType.STRING -> value is String
    }

    private fun isFloatingNonIntegral(value: Number): Boolean {
        if (value is Float || value is Double) {
            val d = value.toDouble()
            return !d.isFinite() || d != kotlin.math.floor(d)
        }
        return false
    }

    private fun scalarEquals(type: CapabilityType, expected: Any?, actual: Any?): Boolean {
        return when (type) {
            CapabilityType.INT ->
                expected is Number && actual is Number &&
                    !isFloatingNonIntegral(expected) && !isFloatingNonIntegral(actual) &&
                    expected.toLong() == actual.toLong()
            CapabilityType.FLOAT -> {
                val e = (expected as? Number)?.toFloat() ?: return false
                val a = (actual as? Number)?.toFloat() ?: return false
                e.isFinite() && a.isFinite() && e == a
            }
            CapabilityType.BOOLEAN -> expected is Boolean && actual is Boolean && expected == actual
            CapabilityType.STRING -> expected is String && actual is String && expected == actual
        }
    }

    private fun scalarCompare(type: CapabilityType, expected: Any?, actual: Any?): Int? {
        return when (type) {
            CapabilityType.INT -> {
                val e = expected as? Number ?: return null
                val a = actual as? Number ?: return null
                if (isFloatingNonIntegral(e) || isFloatingNonIntegral(a)) return null
                e.toLong().compareTo(a.toLong())
            }
            CapabilityType.FLOAT -> {
                val e = (expected as? Number)?.toDouble() ?: return null
                val a = (actual as? Number)?.toDouble() ?: return null
                if (!e.isFinite() || !a.isFinite()) return null
                e.compareTo(a)
            }
            CapabilityType.BOOLEAN, CapabilityType.STRING -> null
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Declared budget enforcement
    // ---------------------------------------------------------------------------------------------

    /**
     * Checks only measurements that are actually available. An unavailable reading is unknown: it
     * is not treated as zero and does not by itself prove a budget violation.
     */
    private fun budgetViolations(
        budgets: CompiledBudgets,
        evidence: VariantResourceEvidence?
    ): List<String> {
        if (evidence == null) return emptyList()
        val violations = ArrayList<String>()

        fun checkInt(budget: Int?, reading: CapabilityReading<Int>?, key: String) {
            if (budget == null) return
            val value = reading?.takeIf { it.isAvailable }?.valueOrNull ?: return
            if (value > budget) {
                violations += "budget.$key exceeded (measured $value > declared $budget)"
            }
        }

        fun checkLong(budget: Long?, reading: CapabilityReading<Long>?, key: String) {
            if (budget == null) return
            val value = reading?.takeIf { it.isAvailable }?.valueOrNull ?: return
            if (value > budget) {
                violations += "budget.$key exceeded (measured $value > declared $budget)"
            }
        }

        fun checkFloat(budget: Float?, reading: CapabilityReading<Float>?, key: String) {
            if (budget == null) return
            val value = reading?.takeIf { it.isAvailable }?.valueOrNull ?: return
            if (!value.isFinite()) return
            if (value > budget) {
                violations += "budget.$key exceeded (measured $value > declared $budget)"
            }
        }

        checkInt(budgets.maxNodes, evidence.nodes, "maxNodes")
        checkInt(budgets.maxBehaviors, evidence.behaviors, "maxBehaviors")
        checkLong(budgets.maxPackageBytes, evidence.packageBytes, "maxPackageBytes")
        checkInt(budgets.maxTextureDim, evidence.textureDim, "maxTextureDim")
        checkInt(budgets.maxTriangles, evidence.triangles, "maxTriangles")
        checkInt(budgets.maxSkinnedTriangles, evidence.skinnedTriangles, "maxSkinnedTriangles")
        checkInt(budgets.maxDrawCalls, evidence.drawCalls, "maxDrawCalls")
        checkInt(budgets.maxTargets, evidence.targets, "maxTargets")
        checkLong(budgets.maxRenderTargetBytes, evidence.renderTargetBytes, "maxRenderTargetBytes")
        checkFloat(budgets.maxFrameMsP95, evidence.frameMsP95, "maxFrameMsP95")
        checkFloat(budgets.maxActivationMs, evidence.activationMs, "maxActivationMs")
        return violations
    }

    private fun finiteCost(reading: CapabilityReading<Float>?): Float? {
        val value = reading?.takeIf { it.isAvailable }?.valueOrNull ?: return null
        return value.takeIf { it.isFinite() && it >= 0f }
    }

    // ---------------------------------------------------------------------------------------------
    // Deterministic identity
    // ---------------------------------------------------------------------------------------------

    private fun computePlanId(
        packageId: String,
        packageVersion: String,
        contractHash: String,
        variant: CompiledVariant,
        requiredEffectIds: List<String>,
        preserve: PreservedSemantics,
        execution: Map<String, String>,
        budgets: CompiledBudgets,
        compatibilityKeys: CapabilityCompatibilityKeys,
        snapshot: DeviceCapabilitySnapshot,
        runtimeControls: List<RuntimeControlDeclaration>
    ): String {
        val canonical = Canonical()
        canonical.field("package.id", packageId)
        canonical.field("package.version", packageVersion)
        canonical.field("contract.hash", contractHash)
        canonical.field("runtimeControls.count", runtimeControls.size.toString())
        canonical.list("runtimeControls", runtimeControls.map { canonicalRuntimeControl(it) })
        canonical.field("variant.id", variant.id)
        canonical.field("variant.status", variant.status.name)
        canonical.field("variant.productionCompatible", variant.productionCompatible.toString())
        canonical.list("variant.assets", variant.assets)
        canonical.list("requiredEffects", requiredEffectIds)
        canonical.field("preserve.conditionalVisibility", preserve.conditionalVisibility.toString())
        canonical.field("preserve.animations", preserve.animations.toString())
        canonical.field("preserve.triggers", preserve.triggers.toString())
        canonical.field("preserve.faceLifecycle", preserve.faceLifecycle.toString())
        canonical.field("preserve.userParameters", preserve.userParameters.toString())
        canonical.field("preserve.multiFace", preserve.multiFace.toString())
        canonical.field("execution.count", execution.size.toString())
        execution.toSortedMap().entries.forEachIndexed { i, entry ->
            canonical.field("execution[$i].key", entry.key)
            canonical.field("execution[$i].value", entry.value)
        }
        canonical.field("budgets.maxNodes", budgets.maxNodes?.toString())
        canonical.field("budgets.maxBehaviors", budgets.maxBehaviors?.toString())
        canonical.field("budgets.maxPackageBytes", budgets.maxPackageBytes?.toString())
        canonical.field("budgets.maxTextureDim", budgets.maxTextureDim?.toString())
        canonical.field("budgets.maxTriangles", budgets.maxTriangles?.toString())
        canonical.field("budgets.maxSkinnedTriangles", budgets.maxSkinnedTriangles?.toString())
        canonical.field("budgets.maxDrawCalls", budgets.maxDrawCalls?.toString())
        canonical.field("budgets.maxTargets", budgets.maxTargets?.toString())
        canonical.field("budgets.maxRenderTargetBytes", budgets.maxRenderTargetBytes?.toString())
        canonical.field("budgets.maxFrameMsP95", budgets.maxFrameMsP95?.let { canonicalFloat(it) })
        canonical.field("budgets.maxActivationMs", budgets.maxActivationMs?.let { canonicalFloat(it) })
        canonical.field("compat.engineVersion", compatibilityKeys.engineVersion)
        canonical.field("compat.packageSchemaVersion", compatibilityKeys.packageSchemaVersion)
        canonical.field("compat.modelVersion", compatibilityKeys.modelVersion)
        canonical.field("compat.topologyId", compatibilityKeys.topologyId)
        canonical.field("compat.osSdkInt", compatibilityKeys.osSdkInt.toString())
        canonical.field("compat.glRenderer", compatibilityKeys.glRenderer)
        canonical.field("compat.glVendor", compatibilityKeys.glVendor)
        canonical.field("compat.deviceModel", compatibilityKeys.deviceModel)
        canonical.field("compat.socModel", compatibilityKeys.socModel)
        canonical.field("compat.appVersionCode", compatibilityKeys.appVersionCode.toString())
        canonical.field("snapshot.schemaVersion", snapshot.schemaVersion.toString())
        snapshotReadings(snapshot).forEach { (key, rendered) ->
            canonical.field("snapshot.$key", rendered)
        }
        return sha256Hex(canonical.toString())
    }

    private fun snapshotReadings(snapshot: DeviceCapabilitySnapshot): List<Pair<String, String>> {
        fun render(reading: CapabilityReading<*>): String {
            if (reading.availability == MetricAvailability.UNAVAILABLE) {
                return "${reading.availability.name}:unknown"
            }
            val value = reading.valueOrNull ?: return "${reading.availability.name}:unknown"
            val rendered = when (value) {
                is GpuCapabilityClass -> value.name
                is Float -> canonicalFloat(value)
                else -> value.toString()
            }
            return "${reading.availability.name}:$rendered"
        }

        return listOf(
            "gpu.renderer" to render(snapshot.graphics.renderer),
            "gpu.vendor" to render(snapshot.graphics.vendor),
            "gpu.gpuClass" to render(snapshot.graphics.gpuClass),
            "gpu.requiredGlEsVersion" to render(snapshot.graphics.requiredGlEsVersion),
            "compute.cpuCoreCount" to render(snapshot.compute.cpuCoreCount),
            "compute.lowRamDevice" to render(snapshot.compute.lowRamDevice),
            "compute.entryDeviceClass" to render(snapshot.compute.entryDeviceClass),
            "compute.inferenceDelegate" to render(snapshot.compute.inferenceDelegate),
            "memory.totalRamBytes" to render(snapshot.memory.totalRamBytes),
            "memory.memoryClassMb" to render(snapshot.memory.memoryClassMb),
            "camera.hasCamera" to render(snapshot.cameraDisplay.hasCamera),
            "camera.displayMaxRefreshHz" to render(snapshot.cameraDisplay.displayMaxRefreshHz),
            "thermal.statusApiSupported" to render(snapshot.thermal.thermalStatusApiSupported),
            "thermal.headroomApiSupported" to render(snapshot.thermal.thermalHeadroomApiSupported)
        )
    }

    private fun canonicalRequirement(requirement: CapabilityRequirement): String {
        val value = when (val raw = requirement.value) {
            is List<*> -> "[" + raw.joinToString(",") { canonicalValue(it) } + "]"
            else -> canonicalValue(raw)
        }
        return "key=${requirement.key.length}:${requirement.key}" +
            "|type=${requirement.type.name}" +
            "|op=${requirement.operator.name}" +
            "|value=$value"
    }

    private fun canonicalCertification(certification: CertificationMetadata): String =
        "evidenceId=${certification.evidenceId.length}:${certification.evidenceId}" +
            "|evidenceHash=${certification.evidenceHash}" +
            "|engineVersion=${certification.engineVersion.length}:${certification.engineVersion}" +
            "|approvedBy=${certification.approvedBy.length}:${certification.approvedBy}" +
            "|approvedAt=${certification.approvedAt}" +
            "|fixtures=${certification.referenceFixtures.joinToString(",") { "${it.length}:$it" }}"

    private fun canonicalRuntimeControl(control: RuntimeControlDeclaration): String =
        "id=${control.id.length}:${control.id}" +
            "|kind=${control.kind.name}" +
            "|nodes=${control.nodeIds.joinToString(",") { "${it.length}:$it" }}" +
            "|scale=${canonicalFloat(control.scale)}" +
            "|approved=${control.evidenceApproved}" +
            "|production=${control.productionCompatible}" +
            "|certification=${canonicalCertification(control.certification)}"

    private fun canonicalValue(value: Any?): String = when (value) {
        null -> "null"
        is List<*> -> "[" + value.joinToString(",") { canonicalValue(it) } + "]"
        is Long -> "L:$value"
        is Int -> "I:$value"
        is Float -> "F:${canonicalFloat(value)}"
        is Double -> "D:${java.lang.Double.doubleToLongBits(value)}"
        is Boolean -> "B:$value"
        is String -> "S:${value.length}:$value"
        else -> "O:${value.javaClass.name}:$value"
    }

    private fun canonicalFloat(value: Float): String = java.lang.Float.floatToIntBits(value).toString()

    private class Canonical {
        private val builder = StringBuilder()

        fun field(name: String, value: String?) {
            val rendered = value ?: "<null>"
            builder.append(name).append('=').append(rendered.length).append(':')
                .append(rendered).append(';')
        }

        fun list(name: String, values: List<String>) {
            val encoded = buildString {
                values.forEach { append(it.length).append(':').append(it) }
            }
            field(name, encoded)
        }

        override fun toString(): String = builder.toString()
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xff
                append(hex[value ushr 4])
                append(hex[value and 0x0f])
            }
        }
    }
}
