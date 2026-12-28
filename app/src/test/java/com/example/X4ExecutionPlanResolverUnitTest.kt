package com.example

import com.example.engine.capability.CameraDisplayCapability
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.CapabilityReading
import com.example.engine.capability.ComputeCapability
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlanResolver
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.GpuCapabilityClass
import com.example.engine.capability.GraphicsCapability
import com.example.engine.capability.MemoryCapability
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.PlanResolution
import com.example.engine.capability.PlanUnsupportedReason
import com.example.engine.capability.ThermalCapability
import com.example.engine.capability.VariantResourceEvidence
import com.example.engine.contract.CapabilityOperator
import com.example.engine.contract.CapabilityRequirement
import com.example.engine.contract.CapabilityType
import com.example.engine.contract.CertificationMetadata
import com.example.engine.contract.CompiledVariant
import com.example.engine.contract.CompiledVisualContract
import com.example.engine.contract.PreservedSemantics
import com.example.engine.contract.RequiredEffect
import com.example.engine.contract.VariantStatus
import com.example.engine.scene.CompiledBudgets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * XACA X4.1 — pure-JVM ExecutionPlanResolver tests (no Android hardware, no Robolectric).
 */
class X4ExecutionPlanResolverUnitTest {

    private val allPreserved = PreservedSemantics(
        conditionalVisibility = true,
        animations = true,
        triggers = true,
        faceLifecycle = true,
        userParameters = true,
        multiFace = true
    )

    private val budgets = CompiledBudgets(
        maxNodes = 16,
        maxDrawCalls = 32,
        maxRenderTargetBytes = 8_000_000L,
        maxFrameMsP95 = 33f,
        maxActivationMs = 650f,
        maxTextureDim = 1024
    )

    // ---------------------------------------------------------------------------------------------
    // Legacy compatibility
    // ---------------------------------------------------------------------------------------------

    @Test
    fun legacyPackageWithoutVisualContractReturnsExplicitLegacyUnsupported() {
        val result = unsupported(resolve(contract = null))
        assertEquals(PlanUnsupportedReason.LEGACY_PACKAGE_NO_VISUAL_CONTRACT, result.reason)
        assertTrue(result.candidates.isEmpty())
    }

    // ---------------------------------------------------------------------------------------------
    // Universal-first selection and contract preservation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun universalFirstSelectsUniversalAndCarriesContractIntoPlan() {
        val contract = singleEffectContract(
            listOf(certifiedVariant("universal"), certifiedVariant("alt"))
        )
        val result = selected(resolve(contract))
        val plan = result.plan

        assertEquals("universal", plan.variantId)
        assertEquals(VariantStatus.CERTIFIED, plan.variantStatus)
        assertTrue(plan.productionCompatible)
        assertEquals("pkg_test", plan.packageId)
        assertEquals("1.0.0", plan.packageVersion)
        assertEquals(listOf("effect_main"), plan.requiredEffects)
        assertEquals(allPreserved, plan.preserve)
        assertEquals(mapOf("effect_main" to "impl_universal"), plan.execution)
        assertEquals(budgets, plan.budgets)
        assertEquals(keys(), plan.compatibilityKeys)
        assertEquals(listOf("tex_main"), plan.selectedAssets)
        assertEquals(0L, plan.activationGeneration)
        assertEquals(64, plan.planId.length)
        assertEquals(64, plan.contractHash.length)
        assertTrue(result.selectionReason.contains("Universal variant selected"))
        assertEquals(listOf("universal", "alt"), result.candidates.map { it.variantId })
        assertTrue(result.candidates.all { it.viable })
    }

    @Test
    fun certifiedVariantSelectedOnlyWhenKnownCostBeatsUniversalBaseline() {
        val contract = singleEffectContract(
            listOf(
                certifiedVariant("universal"),
                certifiedVariant("alt", assets = listOf("tex_alt"))
            )
        )
        val universal = VariantResourceEvidence("universal", frameMsP95 = measured(10f))

        val cheaper = selected(
            resolve(contract, evidence = listOf(universal, VariantResourceEvidence("alt", frameMsP95 = measured(8f))))
        )
        assertEquals("alt", cheaper.plan.variantId)
        assertEquals(listOf("tex_alt"), cheaper.plan.selectedAssets)
        assertEquals("impl_alt", cheaper.plan.execution["effect_main"])
        assertTrue(cheaper.selectionReason.contains("beats universal baseline"))

        // Equal or higher cost keeps the universal-first baseline.
        assertEquals(
            "universal",
            selected(resolve(contract, evidence = listOf(universal, VariantResourceEvidence("alt", frameMsP95 = measured(10f))))).plan.variantId
        )
        assertEquals(
            "universal",
            selected(resolve(contract, evidence = listOf(universal, VariantResourceEvidence("alt", frameMsP95 = measured(12f))))).plan.variantId
        )

        // Unknown variant cost is never zero and cannot challenge the baseline.
        assertEquals(
            "universal",
            selected(resolve(contract, evidence = listOf(universal, VariantResourceEvidence("alt", frameMsP95 = unknownFloat())))).plan.variantId
        )

        // Unknown universal cost cannot be proven beaten, so the conservative baseline wins.
        val unknownUniversal = selected(
            resolve(
                contract,
                evidence = listOf(
                    VariantResourceEvidence("universal", frameMsP95 = unknownFloat()),
                    VariantResourceEvidence("alt", frameMsP95 = measured(1f))
                )
            )
        )
        assertEquals("universal", unknownUniversal.plan.variantId)
        assertTrue(unknownUniversal.selectionReason.contains("unknown is not treated as zero"))

        // Optional headroom ratio raises the bar for a challenger.
        val headroomKeepsUniversal = selected(
            resolve(
                contract,
                evidence = listOf(universal, VariantResourceEvidence("alt", frameMsP95 = measured(8f))),
                options = ExecutionPlanResolverOptions(requiredVariantImprovementRatio = 0.5f)
            )
        )
        assertEquals("universal", headroomKeepsUniversal.plan.variantId)
        val headroomSelectsAlt = selected(
            resolve(
                contract,
                evidence = listOf(universal, VariantResourceEvidence("alt", frameMsP95 = measured(4f))),
                options = ExecutionPlanResolverOptions(requiredVariantImprovementRatio = 0.5f)
            )
        )
        assertEquals("alt", headroomSelectsAlt.plan.variantId)
    }

    @Test
    fun visualContractIsPreservedAndEffectiveExecutionMergesUniversalBase() {
        val universal = certifiedVariant(
            "universal",
            execution = mapOf("effect_a" to "universal_a", "effect_b" to "universal_b")
        )
        val alt = certifiedVariant("alt", execution = mapOf("effect_a" to "alt_a"))
        val twoEffects = CompiledVisualContract(
            requiredEffects = listOf(
                RequiredEffect("effect_a", emptyList(), emptyList(), emptyList(), listOf("tex_main"), emptyList()),
                RequiredEffect("effect_b", emptyList(), emptyList(), emptyList(), listOf("tex_main"), emptyList())
            ),
            preserve = allPreserved,
            variants = listOf(universal, alt),
            capabilityRequirements = emptyList()
        )
        val merged = selected(
            resolve(
                twoEffects,
                evidence = listOf(
                    VariantResourceEvidence("universal", frameMsP95 = measured(10f)),
                    VariantResourceEvidence("alt", frameMsP95 = measured(8f))
                )
            )
        )
        assertEquals("alt", merged.plan.variantId)
        assertEquals(listOf("effect_a", "effect_b"), merged.plan.requiredEffects)
        assertEquals(mapOf("effect_a" to "alt_a", "effect_b" to "universal_b"), merged.plan.execution)
        assertEquals(allPreserved, merged.plan.preserve)

        val brokenUniversal = certifiedVariant("universal", execution = mapOf("effect_a" to "universal_a"))
        val broken = unsupported(
            resolve(
                CompiledVisualContract(
                    requiredEffects = twoEffects.requiredEffects,
                    preserve = allPreserved,
                    variants = listOf(brokenUniversal),
                    capabilityRequirements = emptyList()
                )
            )
        )
        assertEquals(PlanUnsupportedReason.INVALID_VISUAL_CONTRACT, broken.reason)

        val notPreserved = unsupported(
            resolve(
                singleEffectContract(
                    listOf(certifiedVariant("universal")),
                    preserve = PreservedSemantics(true, true, true, true, true, false)
                )
            )
        )
        assertEquals(PlanUnsupportedReason.INVALID_VISUAL_CONTRACT, notPreserved.reason)

        // A blank override cannot erase a required effect: the variant is rejected, universal kept.
        val blankOverride = certifiedVariant("alt", execution = mapOf("effect_main" to " "))
        val kept = selected(
            resolve(
                singleEffectContract(listOf(certifiedVariant("universal"), blankOverride)),
                evidence = listOf(
                    VariantResourceEvidence("universal", frameMsP95 = measured(10f)),
                    VariantResourceEvidence("alt", frameMsP95 = measured(8f))
                )
            )
        )
        assertEquals("universal", kept.plan.variantId)
        assertFalse(kept.candidates.first { it.variantId == "alt" }.contractPreserved)
    }

    // ---------------------------------------------------------------------------------------------
    // Capability enforcement
    // ---------------------------------------------------------------------------------------------

    @Test
    fun variantCapabilityRequirementsAreCapabilityAwareAndFailClosedOnUnknown() {
        val altCaps = listOf(
            capReq("gpu.gpuClass", CapabilityType.STRING, CapabilityOperator.IN, listOf("HIGH", "MID"))
        )
        val contract = singleEffectContract(
            listOf(certifiedVariant("universal"), certifiedVariant("alt", capabilities = altCaps))
        )
        val universal = VariantResourceEvidence("universal", frameMsP95 = measured(10f))
        val alt = VariantResourceEvidence("alt", frameMsP95 = measured(8f))

        val high = selected(
            resolve(contract, snapshot = snapshot(gpuClass = GpuCapabilityClass.HIGH), evidence = listOf(universal, alt))
        )
        assertEquals("alt", high.plan.variantId)

        val low = selected(
            resolve(contract, snapshot = snapshot(gpuClass = GpuCapabilityClass.LOW), evidence = listOf(universal, alt))
        )
        assertEquals("universal", low.plan.variantId)
        val lowAlt = low.candidates.first { it.variantId == "alt" }
        assertFalse(lowAlt.requiredCapabilitiesSatisfied)
        assertFalse(lowAlt.viable)
        assertTrue(lowAlt.rejectionReasons.any { it.contains("gpu.gpuClass") })

        val unknown = selected(
            resolve(contract, snapshot = snapshot(gpuClass = null), evidence = listOf(universal, alt))
        )
        assertEquals("universal", unknown.plan.variantId)
        assertFalse(unknown.candidates.first { it.variantId == "alt" }.requiredCapabilitiesSatisfied)
    }

    @Test
    fun topLevelRequiredCapabilityFailureIsExplicitUnsupported() {
        val requirement = capReq(
            "memory.totalRamBytes",
            CapabilityType.INT,
            CapabilityOperator.GE,
            6_000_000_000L
        )
        val contract = singleEffectContract(
            listOf(certifiedVariant("universal")),
            topCaps = listOf(requirement)
        )

        val unknown = unsupported(resolve(contract, snapshot = snapshot(totalRamBytes = null)))
        assertEquals(PlanUnsupportedReason.REQUIRED_CAPABILITY_UNSATISFIED, unknown.reason)
        assertTrue(unknown.explanation.contains("memory.totalRamBytes"))
        assertTrue(unknown.explanation.contains("unavailable"))

        val small = unsupported(resolve(contract, snapshot = snapshot(totalRamBytes = 4_000_000_000L)))
        assertEquals(PlanUnsupportedReason.REQUIRED_CAPABILITY_UNSATISFIED, small.reason)

        val ok = selected(resolve(contract, snapshot = snapshot(totalRamBytes = 8_000_000_000L)))
        assertEquals("universal", ok.plan.variantId)
    }

    @Test
    fun capabilityOperatorsAndTypesAreEvaluatedStrictly() {
        val cases = listOf(
            CapabilityCase(capReq("memory.memoryClassMb", CapabilityType.INT, CapabilityOperator.GE, 256L), snapshot(memoryClassMb = 256), true),
            CapabilityCase(capReq("memory.memoryClassMb", CapabilityType.INT, CapabilityOperator.GE, 256L), snapshot(memoryClassMb = 128), false),
            CapabilityCase(capReq("memory.memoryClassMb", CapabilityType.INT, CapabilityOperator.GE, 256L), snapshot(memoryClassMb = null), false),
            CapabilityCase(capReq("compute.cpuCoreCount", CapabilityType.INT, CapabilityOperator.NE, 4L), snapshot(cpuCoreCount = 8), true),
            CapabilityCase(capReq("compute.cpuCoreCount", CapabilityType.INT, CapabilityOperator.NE, 4L), snapshot(cpuCoreCount = 4), false),
            CapabilityCase(capReq("compute.cpuCoreCount", CapabilityType.INT, CapabilityOperator.NE, 4L), snapshot(cpuCoreCount = null), false),
            CapabilityCase(capReq("camera.displayMaxRefreshHz", CapabilityType.FLOAT, CapabilityOperator.GT, 59.5f), snapshot(refreshHz = 60f), true),
            CapabilityCase(capReq("camera.displayMaxRefreshHz", CapabilityType.FLOAT, CapabilityOperator.GT, 59.5f), snapshot(refreshHz = 59f), false),
            CapabilityCase(capReq("compute.lowRamDevice", CapabilityType.BOOLEAN, CapabilityOperator.EQ, false), snapshot(lowRamDevice = false), true),
            CapabilityCase(capReq("compute.lowRamDevice", CapabilityType.BOOLEAN, CapabilityOperator.EQ, false), snapshot(lowRamDevice = true), false),
            CapabilityCase(capReq("gpu.renderer", CapabilityType.STRING, CapabilityOperator.EQ, "Test GPU"), snapshot(renderer = "Test GPU"), true),
            CapabilityCase(capReq("gpu.renderer", CapabilityType.STRING, CapabilityOperator.EQ, "Test GPU"), snapshot(renderer = "Other GPU"), false),
            CapabilityCase(capReq("gpu.gpuClass", CapabilityType.STRING, CapabilityOperator.IN, listOf("HIGH", "MID")), snapshot(gpuClass = GpuCapabilityClass.MID), true),
            CapabilityCase(capReq("gpu.gpuClass", CapabilityType.STRING, CapabilityOperator.IN, listOf("HIGH", "MID")), snapshot(gpuClass = GpuCapabilityClass.ENTRY), false),
            CapabilityCase(capReq("thermal.statusApiSupported", CapabilityType.BOOLEAN, CapabilityOperator.NE, false), snapshot(thermalStatus = true), true),
            CapabilityCase(capReq("thermal.statusApiSupported", CapabilityType.BOOLEAN, CapabilityOperator.NE, false), snapshot(thermalStatus = null), false)
        )

        for (case in cases) {
            val contract = singleEffectContract(
                listOf(certifiedVariant("universal", capabilities = listOf(case.requirement)))
            )
            val result = resolve(contract, snapshot = case.snapshot)
            if (case.expected) {
                assertTrue("Expected satisfied: ${case.requirement}", result is PlanResolution.Selected)
            } else {
                assertTrue("Expected unsatisfied: ${case.requirement}", result is PlanResolution.Unsupported)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Budget enforcement and unknown measurements
    // ---------------------------------------------------------------------------------------------

    @Test
    fun declaredBudgetsAreRequiredAndEnforcedWithoutFabricatingUnknowns() {
        val contract = singleEffectContract(
            listOf(certifiedVariant("universal"), certifiedVariant("alt"))
        )
        val missing = unsupported(resolve(contract, budgets = CompiledBudgets.DEFAULT))
        assertEquals(PlanUnsupportedReason.MISSING_DECLARED_BUDGETS, missing.reason)

        // Universal exceeds the declared RT budget; alt stays within -> fallback selects alt.
        val overBudget = VariantResourceEvidence(
            "universal",
            frameMsP95 = measured(5f),
            renderTargetBytes = CapabilityReading.measured(9_000_000L, "test")
        )
        val withinBudget = VariantResourceEvidence(
            "alt",
            frameMsP95 = measured(12f),
            renderTargetBytes = CapabilityReading.measured(4_000_000L, "test")
        )
        val fallback = selected(resolve(contract, evidence = listOf(overBudget, withinBudget)))
        assertEquals("alt", fallback.plan.variantId)
        val universalEval = fallback.candidates.first { it.variantId == "universal" }
        assertFalse(universalEval.budgetsSatisfied)
        assertTrue(
            universalEval.rejectionReasons.any { it.contains("budget.maxRenderTargetBytes exceeded") }
        )

        // Both over budget -> explicit unsupported.
        val bothOver = listOf(
            overBudget,
            VariantResourceEvidence(
                "alt",
                renderTargetBytes = CapabilityReading.measured(9_000_000L, "test")
            )
        )
        val none = unsupported(resolve(contract, evidence = bothOver))
        assertEquals(PlanUnsupportedReason.NO_COMPATIBLE_VARIANT, none.reason)

        // Unknown reading is not treated as zero and not treated as a budget violation.
        val unknownBudget = VariantResourceEvidence(
            "universal",
            frameMsP95 = measured(5f),
            renderTargetBytes = CapabilityReading.unavailable("test")
        )
        val unknownResult = selected(resolve(contract, evidence = listOf(unknownBudget)))
        assertEquals("universal", unknownResult.plan.variantId)
        assertTrue(unknownResult.candidates.first { it.variantId == "universal" }.budgetsSatisfied)

        // Declared frame-time budget is enforced when measured.
        val overFrame = VariantResourceEvidence("universal", frameMsP95 = measured(40f))
        val frameResult = unsupported(
            resolve(singleEffectContract(listOf(certifiedVariant("universal"))), evidence = listOf(overFrame))
        )
        assertEquals(PlanUnsupportedReason.NO_COMPATIBLE_VARIANT, frameResult.reason)
        assertTrue(
            frameResult.candidates.first().rejectionReasons.any {
                it.contains("budget.maxFrameMsP95 exceeded")
            }
        )

        val overDrawCalls = VariantResourceEvidence(
            "universal",
            frameMsP95 = measured(5f),
            drawCalls = CapabilityReading.measured(40, "test")
        )
        val drawResult = unsupported(
            resolve(singleEffectContract(listOf(certifiedVariant("universal"))), evidence = listOf(overDrawCalls))
        )
        assertTrue(
            drawResult.candidates.first().rejectionReasons.any {
                it.contains("budget.maxDrawCalls exceeded")
            }
        )
    }

    @Test
    fun unknownCostIsRankedAfterKnownCostWhenUniversalIsNotViable() {
        val highOnly = capReq("gpu.gpuClass", CapabilityType.STRING, CapabilityOperator.EQ, "HIGH")
        val contract = singleEffectContract(
            listOf(
                certifiedVariant("universal", capabilities = listOf(highOnly)),
                certifiedVariant("a_unknown"),
                certifiedVariant("b_known")
            )
        )
        val evidence = listOf(
            VariantResourceEvidence("a_unknown", frameMsP95 = unknownFloat()),
            VariantResourceEvidence("b_known", frameMsP95 = measured(9f))
        )
        val result = selected(
            resolve(contract, snapshot = snapshot(gpuClass = GpuCapabilityClass.LOW), evidence = evidence)
        )
        assertEquals("b_known", result.plan.variantId)
        assertNull(result.candidates.first { it.variantId == "a_unknown" }.knownFrameMsP95)
        assertTrue(result.selectionReason.contains("lowest known frame cost"))

        // All fallback costs unknown: deterministic stable variant id (not manifest order).
        val allUnknown = singleEffectContract(
            listOf(
                certifiedVariant("universal", capabilities = listOf(highOnly)),
                certifiedVariant("z_unknown"),
                certifiedVariant("m_unknown")
            )
        )
        val tie = selected(resolve(allUnknown, snapshot = snapshot(gpuClass = GpuCapabilityClass.LOW)))
        assertEquals("m_unknown", tie.plan.variantId)

        // Equal known costs tie-break by stable variant id as well.
        val equalKnown = singleEffectContract(
            listOf(
                certifiedVariant("universal", capabilities = listOf(highOnly)),
                certifiedVariant("z_known"),
                certifiedVariant("a_known")
            )
        )
        val equalResult = selected(
            resolve(
                equalKnown,
                snapshot = snapshot(gpuClass = GpuCapabilityClass.LOW),
                evidence = listOf(
                    VariantResourceEvidence("z_known", frameMsP95 = measured(9f)),
                    VariantResourceEvidence("a_known", frameMsP95 = measured(9f))
                )
            )
        )
        assertEquals("a_known", equalResult.plan.variantId)
    }

    // ---------------------------------------------------------------------------------------------
    // Experimental restriction, unsupported result, determinism/identity
    // ---------------------------------------------------------------------------------------------

    @Test
    fun experimentalVariantsRequireExplicitDebugTestingMode() {
        val experimentalOnly = singleEffectContract(listOf(experimentalVariant("universal")))
        val production = unsupported(resolve(experimentalOnly))
        assertEquals(PlanUnsupportedReason.NO_COMPATIBLE_VARIANT, production.reason)
        assertTrue(
            production.candidates.single().rejectionReasons.any { it.contains("DEBUG_TESTING") }
        )

        val debug = selected(
            resolve(
                experimentalOnly,
                options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
            )
        )
        assertEquals("universal", debug.plan.variantId)
        assertEquals(VariantStatus.EXPERIMENTAL, debug.plan.variantStatus)
        assertFalse(debug.plan.productionCompatible)

        // Production skips an experimental universal and selects the certified variant.
        val mixed = singleEffectContract(
            listOf(
                experimentalVariant("universal"),
                certifiedVariant("certified_alt", assets = listOf("tex_alt"))
            )
        )
        val mixedProduction = selected(resolve(mixed))
        assertEquals("certified_alt", mixedProduction.plan.variantId)
        assertTrue(
            mixedProduction.candidates.first { it.variantId == "universal" }
                .rejectionReasons.any { it.contains("DEBUG_TESTING") }
        )

        // Certified without engine-approved evidence is never eligible, in either mode.
        val unapproved = singleEffectContract(listOf(unapprovedCertifiedVariant("universal")))
        val unapprovedProduction = unsupported(resolve(unapproved))
        assertEquals(PlanUnsupportedReason.NO_COMPATIBLE_VARIANT, unapprovedProduction.reason)
        assertTrue(
            unapprovedProduction.candidates.single().rejectionReasons
                .any { it.contains("lacks approved engine evidence") }
        )
        val unapprovedDebug = unsupported(
            resolve(
                unapproved,
                options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
            )
        )
        assertEquals(PlanUnsupportedReason.NO_COMPATIBLE_VARIANT, unapprovedDebug.reason)
    }

    @Test
    fun noCompatiblePlanIsExplicitlyUnsupportedWithDiagnostics() {
        val high = capReq("gpu.gpuClass", CapabilityType.STRING, CapabilityOperator.EQ, "HIGH")
        val mid = capReq("gpu.gpuClass", CapabilityType.STRING, CapabilityOperator.EQ, "MID")
        val contract = singleEffectContract(
            listOf(
                certifiedVariant("universal", capabilities = listOf(high)),
                certifiedVariant("alt", capabilities = listOf(mid))
            )
        )
        val result = unsupported(resolve(contract, snapshot = snapshot(gpuClass = GpuCapabilityClass.ENTRY)))
        assertEquals(PlanUnsupportedReason.NO_COMPATIBLE_VARIANT, result.reason)
        assertEquals(listOf("universal", "alt"), result.candidates.map { it.variantId })
        assertTrue(result.candidates.none { it.viable })
        assertTrue(result.explanation.contains("universal"))
        assertTrue(result.explanation.contains("alt"))
    }

    @Test
    fun planIdentityIsDeterministicAndSeparateFromActivationGeneration() {
        val contract = singleEffectContract(
            listOf(certifiedVariant("universal"), certifiedVariant("alt"))
        )
        val evidence = listOf(
            VariantResourceEvidence("universal", frameMsP95 = measured(10f)),
            VariantResourceEvidence("alt", frameMsP95 = measured(8f))
        )
        val snap = snapshot()

        val first = selected(resolve(contract, snapshot = snap, evidence = evidence))
        val second = selected(resolve(contract, snapshot = snap, evidence = evidence))
        assertEquals(first.plan, second.plan)
        assertEquals(first.plan.planId, second.plan.planId)
        assertEquals(first.plan.contractHash, second.plan.contractHash)
        assertEquals(ExecutionPlanResolver.contractHash(contract), first.plan.contractHash)

        // Activation generation is separate from deterministic identity.
        val activated = first.plan.withActivationGeneration(9L)
        assertEquals(9L, activated.activationGeneration)
        assertEquals(first.plan.planId, activated.planId)
        assertEquals(first.plan.identity, activated.identity)
        assertEquals(0L, first.plan.activationGeneration)

        // Wall-clock snapshot timestamp does not change identity.
        val laterSnapshot = snap.copy(capturedAtMs = 99_000L)
        val later = selected(resolve(contract, snapshot = laterSnapshot, evidence = evidence))
        assertEquals(first.plan.planId, later.plan.planId)

        // Package version or contract content changes identity.
        val otherVersion = selected(resolve(contract, packageVersion = "2.0.0", snapshot = snap, evidence = evidence))
        assertNotEquals(first.plan.planId, otherVersion.plan.planId)
        val otherContract = singleEffectContract(
            listOf(certifiedVariant("universal", assets = listOf("tex_other")))
        )
        val other = selected(resolve(otherContract, snapshot = snap))
        assertNotEquals(ExecutionPlanResolver.contractHash(contract), other.plan.contractHash)
        assertNotEquals(first.plan.planId, other.plan.planId)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun resolve(
        contract: CompiledVisualContract?,
        snapshot: DeviceCapabilitySnapshot = snapshot(),
        budgets: CompiledBudgets = this.budgets,
        evidence: List<VariantResourceEvidence> = emptyList(),
        options: ExecutionPlanResolverOptions = ExecutionPlanResolverOptions(),
        packageId: String = "pkg_test",
        packageVersion: String = "1.0.0"
    ): PlanResolution = ExecutionPlanResolver.resolve(
        packageId = packageId,
        packageVersion = packageVersion,
        contract = contract,
        budgets = budgets,
        snapshot = snapshot,
        resourceEvidence = evidence,
        options = options
    )

    private fun selected(result: PlanResolution): PlanResolution.Selected {
        assertTrue("Expected Selected but was $result", result is PlanResolution.Selected)
        return result as PlanResolution.Selected
    }

    private fun unsupported(result: PlanResolution): PlanResolution.Unsupported {
        assertTrue("Expected Unsupported but was $result", result is PlanResolution.Unsupported)
        return result as PlanResolution.Unsupported
    }

    private fun keys(): CapabilityCompatibilityKeys = CapabilityCompatibilityKeys(
        engineVersion = "test-engine",
        packageSchemaVersion = "xfilter/4",
        modelVersion = "test-model",
        topologyId = "test-topology",
        osSdkInt = 34,
        glRenderer = "Test GPU",
        glVendor = "Test Vendor",
        deviceModel = "test-device",
        socModel = "test-soc",
        appVersionCode = 1
    )

    private fun snapshot(
        gpuClass: GpuCapabilityClass? = GpuCapabilityClass.MID,
        renderer: String? = "Test GPU",
        vendor: String? = "Test Vendor",
        glEsVersion: String? = "3.0",
        cpuCoreCount: Int? = 8,
        lowRamDevice: Boolean? = false,
        entryDeviceClass: Boolean? = false,
        totalRamBytes: Long? = 4_000_000_000L,
        memoryClassMb: Int? = 256,
        hasCamera: Boolean? = true,
        refreshHz: Float? = 60f,
        thermalStatus: Boolean? = true,
        thermalHeadroom: Boolean? = true
    ): DeviceCapabilitySnapshot {
        fun <T> reading(value: T?): CapabilityReading<T> =
            if (value == null) {
                CapabilityReading.unavailable("test", 1_000L)
            } else {
                CapabilityReading.measured(value, "test", 1_000L)
            }

        return DeviceCapabilitySnapshot(
            schemaVersion = DeviceCapabilitySnapshot.CURRENT_SCHEMA_VERSION,
            capturedAtMs = 1_000L,
            compatibilityKeys = keys(),
            graphics = GraphicsCapability(
                renderer = reading(renderer),
                vendor = reading(vendor),
                gpuClass = reading(gpuClass),
                requiredGlEsVersion = reading(glEsVersion)
            ),
            compute = ComputeCapability(
                cpuCoreCount = reading(cpuCoreCount),
                lowRamDevice = reading(lowRamDevice),
                entryDeviceClass = reading(entryDeviceClass),
                inferenceDelegate = CapabilityReading.unavailable("test", 1_000L)
            ),
            memory = MemoryCapability(
                totalRamBytes = reading(totalRamBytes),
                memoryClassMb = reading(memoryClassMb)
            ),
            cameraDisplay = CameraDisplayCapability(
                hasCamera = reading(hasCamera),
                displayMaxRefreshHz = reading(refreshHz)
            ),
            thermal = ThermalCapability(
                thermalStatusApiSupported = reading(thermalStatus),
                thermalHeadroomApiSupported = reading(thermalHeadroom)
            )
        )
    }

    private fun singleEffectContract(
        variants: List<CompiledVariant>,
        topCaps: List<CapabilityRequirement> = emptyList(),
        preserve: PreservedSemantics = allPreserved
    ): CompiledVisualContract = CompiledVisualContract(
        requiredEffects = listOf(
            RequiredEffect(
                id = "effect_main",
                nodes = emptyList(),
                passes = emptyList(),
                materials = emptyList(),
                assets = listOf("tex_main"),
                parameters = emptyList()
            )
        ),
        preserve = preserve,
        variants = variants,
        capabilityRequirements = topCaps
    )

    private fun certifiedVariant(
        id: String,
        assets: List<String> = listOf("tex_main"),
        execution: Map<String, String> = mapOf("effect_main" to "impl_$id"),
        capabilities: List<CapabilityRequirement> = emptyList()
    ): CompiledVariant = CompiledVariant(
        id = id,
        status = VariantStatus.CERTIFIED,
        assets = assets,
        execution = execution,
        capabilityRequirements = capabilities,
        certification = CertificationMetadata(
            evidenceId = "evidence-$id",
            evidenceHash = "a".repeat(64),
            engineVersion = "test-engine",
            approvedBy = "test",
            approvedAt = "2026-12-26",
            referenceFixtures = listOf("fixture")
        ),
        evidenceApproved = true,
        productionCompatible = true
    )

    private fun experimentalVariant(
        id: String,
        assets: List<String> = listOf("tex_main"),
        execution: Map<String, String> = mapOf("effect_main" to "impl_$id"),
        capabilities: List<CapabilityRequirement> = emptyList()
    ): CompiledVariant = CompiledVariant(
        id = id,
        status = VariantStatus.EXPERIMENTAL,
        assets = assets,
        execution = execution,
        capabilityRequirements = capabilities,
        certification = null,
        evidenceApproved = false,
        productionCompatible = false
    )

    private fun unapprovedCertifiedVariant(id: String): CompiledVariant = CompiledVariant(
        id = id,
        status = VariantStatus.CERTIFIED,
        assets = listOf("tex_main"),
        execution = mapOf("effect_main" to "impl_$id"),
        capabilityRequirements = emptyList(),
        certification = CertificationMetadata(
            evidenceId = "evidence-$id",
            evidenceHash = "b".repeat(64),
            engineVersion = "test-engine",
            approvedBy = "test",
            approvedAt = "2026-12-26",
            referenceFixtures = listOf("fixture")
        ),
        evidenceApproved = false,
        productionCompatible = false
    )

    private fun capReq(
        key: String,
        type: CapabilityType,
        operator: CapabilityOperator,
        value: Any?
    ): CapabilityRequirement = CapabilityRequirement(key, type, operator, value)

    private fun measured(value: Float): CapabilityReading<Float> =
        CapabilityReading.measured(value, "test", 10L)

    private fun unknownFloat(): CapabilityReading<Float> =
        CapabilityReading.unavailable("test", 10L)

    private data class CapabilityCase(
        val requirement: CapabilityRequirement,
        val snapshot: DeviceCapabilitySnapshot,
        val expected: Boolean
    )
}
