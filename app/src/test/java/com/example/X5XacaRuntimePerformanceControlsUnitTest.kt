package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.ExecutionPlanResolver
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.PlanResolution
import com.example.engine.capability.PlanUnsupportedReason
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.contract.ApprovedCertificationEvidence
import com.example.engine.contract.CertificationEvidenceRegistry
import com.example.engine.contract.CompiledVisualContract
import com.example.engine.contract.RuntimeControlKind
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.ThermalMonitor
import com.example.engine.governor.TierPolicy
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.XelvicGlSurfaceView
import com.example.engine.runtime.RuntimeControlConfigApplier
import com.example.engine.runtime.RuntimeControlState
import com.example.engine.runtime.RuntimePerformanceController
import com.example.engine.runtime.RuntimePerformanceEvidence
import com.example.engine.capture.VideoRecorderPipeline
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * XACA X5.4 — certified appearance-preserving runtime performance controls.
 *
 * Headless coverage: strict manifest/certification validation, immutable plan carrying approved
 * controls, bounded controller hysteresis/recovery/safety freezing/kill switch, config applier
 * that changes only certified post-scale overrides, governor observation through evaluate, and
 * capture-boundary pinning (still request + video start). Device/visual-equivalence acceptance
 * remains an outstanding hardware gate; synthetic evidence is used only in tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5XacaRuntimePerformanceControlsUnitTest {

    private val evidenceId = "xaca-runtime-control-1"
    private val evidenceHash = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
    private val evidenceVersion = "3.0.0-test"
    private val approvedRegistry = CertificationEvidenceRegistry(
        listOf(ApprovedCertificationEvidence(evidenceId, evidenceHash, evidenceVersion))
    )

    // ---------------------------------------------------------------------------------------------
    // Contract / certification validation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun runtimeControlsRequireApprovedEngineEvidenceAndSupportedDeclarations() {
        val manifest = fixtureManifest()

        val unapproved = PackageValidator.validateManifest(manifest)
        assertFalse("Package-declared control certification alone must not pass", unapproved.isValid)
        assertTrue(
            unapproved.errorReason.orEmpty(),
            unapproved.errorReason.orEmpty().contains(
                "runtimeControl 'skin_half_res' claims certified status without approved engine evidence"
            )
        )
        assertThrows(IllegalArgumentException::class.java) {
            Compiler.compile(manifest, File("."))
        }

        val approved = PackageValidator.validateManifest(manifest, approvedRegistry)
        assertTrue("Approved evidence must validate: ${approved.errorReason}", approved.isValid)
        val compiled = Compiler.compile(manifest, File("."), certificationEvidence = approvedRegistry)
        val contract = compiled.visualContract!!
        val control = contract.runtimeControls.single()
        assertEquals("skin_half_res", control.id)
        assertEquals(RuntimeControlKind.POST_SCALE, control.kind)
        assertEquals(listOf("skin_pass"), control.nodeIds)
        assertEquals(0.5f, control.scale, 0f)
        assertTrue(control.evidenceApproved)
        assertTrue(control.productionCompatible)
        assertEquals(evidenceId, control.certification.evidenceId)

        // Optional: a package with no runtimeControls still validates with the empty registry.
        val withoutControls = fixtureManifest().apply {
            getJSONObject("visualContract").remove("runtimeControls")
        }
        assertTrue(PackageValidator.validateManifest(withoutControls).isValid)
        val compiledWithout = Compiler.compile(withoutControls, File("."))
        assertTrue(compiledWithout.visualContract!!.runtimeControls.isEmpty())

        // Wrong hash/version fail closed.
        val wrongHash = CertificationEvidenceRegistry(
            listOf(ApprovedCertificationEvidence(evidenceId, "f".repeat(64), evidenceVersion))
        )
        assertFalse(PackageValidator.validateManifest(manifest, wrongHash).isValid)
        val wrongVersion = CertificationEvidenceRegistry(
            listOf(ApprovedCertificationEvidence(evidenceId, evidenceHash, "9.9.9"))
        )
        assertFalse(PackageValidator.validateManifest(manifest, wrongVersion).isValid)
    }

    @Test
    fun runtimeControlDeclarationsFailClosedOnSchemaAndReferenceErrors() {
        fun assertError(expected: String, mutate: (JSONObject) -> Unit) {
            val manifest = fixtureManifest()
            mutate(manifest)
            val result = PackageValidator.validateManifest(manifest, approvedRegistry)
            assertFalse("Expected failure containing '$expected'", result.isValid)
            assertTrue(
                "Expected '$expected' in '${result.errorReason}'",
                result.errorReason.orEmpty().contains(expected)
            )
        }

        fun control(m: JSONObject): JSONObject =
            m.getJSONObject("visualContract").getJSONArray("runtimeControls").getJSONObject(0)

        assertError("unknown runtimeControls[0] field 'extra' (fails closed)") {
            control(it).put("extra", true)
        }
        assertError("runtimeControls[0].id must be non-empty") {
            control(it).put("id", " ")
        }
        assertError("kind must be 'postScale' (unsupported control kinds fail closed)") {
            control(it).put("kind", "hideNode")
        }
        assertError("must declare at least one node") {
            control(it).put("nodes", JSONArray())
        }
        assertError("references unknown node 'ghost'") {
            control(it).put("nodes", JSONArray().put("ghost"))
        }
        assertError("is not part of any requiredEffect") {
            it.getJSONObject("visualContract")
                .getJSONArray("requiredEffects")
                .getJSONObject(0)
                .put("nodes", JSONArray())
        }
        assertError("scale must be 0.25 or 0.5") {
            control(it).put("scale", 0.33)
        }
        assertError("requires certification metadata") {
            control(it).remove("certification")
        }
        assertError("certification.evidenceHash must be 64 hex characters") {
            control(it).getJSONObject("certification").put("evidenceHash", "abc")
        }
        assertError("certification must name at least one reference fixture") {
            control(it).getJSONObject("certification").put("referenceFixtures", JSONArray())
        }
        assertError("duplicate runtimeControl id 'skin_half_res'") {
            val controls = it.getJSONObject("visualContract").getJSONArray("runtimeControls")
            controls.put(JSONObject(controls.getJSONObject(0).toString()))
        }
        assertError("must be a post node") {
            val manifestControl = control(it)
            it.getJSONArray("nodes").put(JSONObject().put("id", "sprite_node").put("type", "sprite"))
            it.getJSONObject("visualContract").getJSONArray("requiredEffects").getJSONObject(0)
                .getJSONArray("nodes").put("sprite_node")
            manifestControl.put("nodes", JSONArray().put("sprite_node"))
        }
        assertError("not a supported scalable post effect") {
            it.getJSONArray("nodes").getJSONObject(0).put("effect", "colorGrade")
        }

        val badContainer = fixtureManifest().apply {
            getJSONObject("visualContract").put("runtimeControls", JSONObject())
        }
        val containerResult = PackageValidator.validateManifest(badContainer, approvedRegistry)
        assertFalse(containerResult.isValid)
        assertTrue(
            containerResult.errorReason.orEmpty(),
            containerResult.errorReason.orEmpty().contains(
                "visualContract.runtimeControls must be an array of objects"
            )
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Immutable ExecutionPlan ownership + deterministic identity
    // ---------------------------------------------------------------------------------------------

    @Test
    fun executionPlanCarriesImmutableCertifiedControlsAndDeterministicIdentity() {
        val first = selectedPlan(fixtureManifest())
        val second = selectedPlan(fixtureManifest())
        assertEquals(first.planId, second.planId)
        assertEquals(first.contractHash, second.contractHash)
        val control = first.runtimeControls.single()
        assertEquals("skin_half_res", control.id)
        assertEquals(0.5f, control.scale, 0f)
        assertTrue(control.evidenceApproved)
        assertTrue(control.productionCompatible)

        @Suppress("UNCHECKED_CAST")
        val mutable = first.runtimeControls as MutableList<Any>
        assertThrows(UnsupportedOperationException::class.java) { mutable.clear() }

        val reactivated = first.withActivationGeneration(9L)
        assertEquals(9L, reactivated.activationGeneration)
        assertEquals(first.planId, reactivated.planId)
        assertEquals(first.runtimeControls, reactivated.runtimeControls)

        val quarter = fixtureManifest().apply {
            control(this).put("scale", 0.25)
        }
        val quarterPlan = selectedPlan(quarter)
        assertEquals(0.25f, quarterPlan.runtimeControls.single().scale, 0f)
        assertNotEquals(first.planId, quarterPlan.planId)
        assertNotEquals(first.contractHash, quarterPlan.contractHash)

        val noControls = fixtureManifest().apply {
            getJSONObject("visualContract").remove("runtimeControls")
        }
        val noControlPlan = selectedPlan(noControls)
        assertTrue(noControlPlan.runtimeControls.isEmpty())
        assertNotEquals(first.planId, noControlPlan.planId)
        assertNotEquals(first.contractHash, noControlPlan.contractHash)

        // Defensive resolver check: a manually constructed unapproved control fails closed.
        val compiled = Compiler.compile(fixtureManifest(), File("."), certificationEvidence = approvedRegistry)
        val unaapprovedContract: CompiledVisualContract = compiled.visualContract!!.copy(
            runtimeControls = listOf(control.copy(evidenceApproved = false, productionCompatible = false))
        )
        val rejected = ExecutionPlanResolver.resolve(
            packageId = "xaca_fixture_runtime_controls",
            packageVersion = "1.0.0",
            contract = unaapprovedContract,
            budgets = compiled.budgets,
            snapshot = DeviceCapabilitySnapshot.unknown(compatKeys()),
            options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        )
        assertTrue(rejected is PlanResolution.Unsupported)
        val unsupported = rejected as PlanResolution.Unsupported
        assertEquals(PlanUnsupportedReason.INVALID_VISUAL_CONTRACT, unsupported.reason)
        assertTrue(unsupported.explanation.contains("lacks approved engine evidence"))
    }

    // ---------------------------------------------------------------------------------------------
    // Runtime controller: bounded hysteresis, recovery, only passScaleOverrides changed
    // ---------------------------------------------------------------------------------------------

    @Test
    fun controllerRequiresSustainedEvidenceAndRecoversWithoutFlipFlop() {
        val plan = selectedPlan(fixtureManifest())
        val controller = RuntimePerformanceController(demoteDelayMs = 1_000L, recoveryDelayMs = 2_000L)
        val base = TierPolicy.xacaPinnedConfig()
        controller.setPlan(plan)

        val initial = controller.snapshotFor(plan)!!
        assertFalse(initial.isActive)
        assertEquals(base, RuntimeControlConfigApplier.apply(base, plan, initial))

        val overload = evidence(gpuBound = true)
        controller.observe(100L, overload)
        controller.observe(1_099L, overload)
        assertFalse("Activation must wait for sustained overload", controller.snapshotFor(plan)!!.isActive)
        controller.observe(1_100L, overload)
        val active = controller.snapshotFor(plan)!!
        assertTrue(active.isActive)
        assertEquals(setOf("skin_half_res"), active.activeControlIds)
        assertEquals(mapOf("skin_pass" to 0.5f), active.activeScales)

        val applied = RuntimeControlConfigApplier.apply(base, plan, active)
        assertEquals(mapOf("skin_pass" to 0.5f), applied.passScaleOverrides)
        // Only the certified post-scale override changes; no required element is removed/altered.
        assertEquals(base, applied.copy(passScaleOverrides = base.passScaleOverrides))
        assertTrue(applied.hideNodes.isEmpty())
        assertTrue(applied.disabledBehaviors.isEmpty())
        assertTrue(applied.disabledPasses.isEmpty())
        assertTrue(applied.paramOverrides.isEmpty())
        assertTrue(applied.deviceGatedPassScales.isEmpty())
        assertEquals(base.textureMaxSize, applied.textureMaxSize)
        assertFalse(applied.disableMsaa || applied.disableTaa || applied.disableOit)

        val headroom = evidence()
        controller.observe(1_200L, headroom)
        controller.observe(1_500L, overload) // breaks the headroom window
        assertEquals(setOf("skin_half_res"), controller.snapshotFor(plan)!!.activeControlIds)
        controller.observe(1_600L, headroom)
        controller.observe(3_599L, headroom)
        assertTrue("Recovery must wait for sustained headroom", controller.snapshotFor(plan)!!.isActive)
        controller.observe(3_600L, headroom)
        val recovered = controller.snapshotFor(plan)!!
        assertFalse(recovered.isActive)
        assertEquals(base, RuntimeControlConfigApplier.apply(base, plan, recovered))

        // Re-activation requires a full new demote window.
        controller.observe(3_700L, overload)
        controller.observe(4_699L, overload)
        assertFalse(controller.snapshotFor(plan)!!.isActive)
        controller.observe(4_700L, overload)
        assertTrue(controller.snapshotFor(plan)!!.isActive)
    }

    @Test
    fun controllerFreezesUnderSafetyWarmupAndMemoryPressureAndResetsOnPlanSwitch() {
        val plan = selectedPlan(fixtureManifest())
        val controller = RuntimePerformanceController(demoteDelayMs = 1_000L, recoveryDelayMs = 2_000L)
        val base = TierPolicy.xacaPinnedConfig()
        controller.setPlan(plan)

        val overload = evidence(gpuBound = true)
        controller.observe(0L, evidence(gpuBound = true, inWarmup = true))
        controller.observe(2_000L, evidence(gpuBound = true, inWarmup = true))
        assertFalse("Warm-up blocks runtime control activation", controller.snapshotFor(plan)!!.isActive)

        controller.observe(2_100L, evidence(gpuBound = true, safety = true))
        controller.observe(4_100L, evidence(gpuBound = true, safety = true))
        assertFalse("Thermal safety floor/suspension blocks activation", controller.snapshotFor(plan)!!.isActive)

        controller.observe(4_200L, evidence(gpuBound = true, memory = true))
        controller.observe(6_200L, evidence(gpuBound = true, memory = true))
        assertFalse("Memory pressure blocks activation", controller.snapshotFor(plan)!!.isActive)

        controller.observe(6_300L, overload)
        controller.observe(7_300L, overload)
        assertTrue(controller.snapshotFor(plan)!!.isActive)
        // Safety freezes an active control rather than flipping it.
        controller.observe(7_400L, evidence(safety = true))
        controller.observe(9_400L, evidence(safety = true))
        assertTrue(controller.snapshotFor(plan)!!.isActive)

        controller.observe(9_500L, evidence()) // headroom timer starts
        controller.observe(11_499L, evidence())
        assertTrue(controller.snapshotFor(plan)!!.isActive)
        controller.observe(11_500L, evidence())
        assertFalse(controller.snapshotFor(plan)!!.isActive)

        // New activation generation resets state; same plan/generation keeps it.
        controller.observe(11_600L, overload)
        controller.observe(12_600L, overload)
        assertTrue(controller.snapshotFor(plan)!!.isActive)
        val next = plan.withActivationGeneration(2L)
        controller.setPlan(next)
        assertNull(controller.snapshotFor(plan))
        assertFalse(controller.snapshotFor(next)!!.isActive)
        controller.observe(12_700L, overload)
        controller.observe(13_700L, overload)
        assertTrue(controller.snapshotFor(next)!!.isActive)
        controller.setPlan(next)
        assertTrue("Same plan/generation must keep state", controller.snapshotFor(next)!!.isActive)
        assertEquals(base, RuntimeControlConfigApplier.apply(base, next, controller.snapshotFor(plan)))

        // Kill switch reverts immediately and requires fresh evidence after re-enable.
        controller.enabled = false
        val disabled = controller.snapshotFor(next)!!
        assertFalse(disabled.isActive)
        assertEquals(base, RuntimeControlConfigApplier.apply(base, next, disabled))
        controller.enabled = true
        assertFalse(controller.snapshotFor(next)!!.isActive)
        controller.observe(13_800L, overload)
        controller.observe(14_800L, overload)
        assertTrue(controller.snapshotFor(next)!!.isActive)

        controller.onSessionReset()
        assertNull(controller.snapshotFor(next))
    }

    @Test
    fun controllerAppliesOnlyPlanControlsNeverRaisesScalesAndIgnoresForgedState() {
        val plan = selectedPlan(fixtureManifest())
        val control = plan.runtimeControls.single()
        val twoControlPlan = plan.copy(
            runtimeControls = listOf(control, control.copy(id = "skin_quarter_res", scale = 0.25f))
        )
        val controller = RuntimePerformanceController(demoteDelayMs = 1_000L, recoveryDelayMs = 2_000L)
        controller.setPlan(twoControlPlan)
        controller.observe(0L, evidence(gpuBound = true))
        controller.observe(1_000L, evidence(gpuBound = true))
        val state = controller.snapshotFor(twoControlPlan)!!
        assertEquals(mapOf("skin_pass" to 0.25f), state.activeScales)
        assertEquals(setOf("skin_half_res", "skin_quarter_res"), state.activeControlIds)

        val base = TierPolicy.xacaPinnedConfig()
        val applied = RuntimeControlConfigApplier.apply(base, twoControlPlan, state)
        assertEquals(mapOf("skin_pass" to 0.25f), applied.passScaleOverrides)
        assertEquals(base, applied.copy(passScaleOverrides = base.passScaleOverrides))

        // Never raises an existing authored scale; may lower it via an approved control.
        val authoredQuarter = base.copy(passScaleOverrides = mapOf("skin_pass" to 0.25f))
        val halfOnlyPlan = plan
        val halfState = RuntimeControlState(
            planId = plan.planId,
            activationGeneration = plan.activationGeneration,
            activeControlIds = setOf("skin_half_res"),
            activeScales = mapOf("skin_pass" to 0.5f),
            reason = "test"
        )
        assertEquals(authoredQuarter, RuntimeControlConfigApplier.apply(authoredQuarter, halfOnlyPlan, halfState))
        val authoredHalf = base.copy(passScaleOverrides = mapOf("skin_pass" to 0.5f))
        assertEquals(
            mapOf("skin_pass" to 0.25f),
            RuntimeControlConfigApplier.apply(authoredHalf, twoControlPlan, state).passScaleOverrides
        )

        // Forged/unknown state or plan control flags are ignored; plan scale is authoritative.
        val forgedScale = halfState.copy(activeScales = mapOf("skin_pass" to 0.25f))
        assertEquals(
            mapOf("skin_pass" to 0.5f),
            RuntimeControlConfigApplier.apply(base, plan, forgedScale).passScaleOverrides
        )
        val unknownId = halfState.copy(activeControlIds = setOf("unknown_control"))
        assertEquals(base, RuntimeControlConfigApplier.apply(base, plan, unknownId))
        val wrongPlan = halfState.copy(planId = "other", activationGeneration = plan.activationGeneration)
        assertEquals(base, RuntimeControlConfigApplier.apply(base, plan, wrongPlan))
        val wrongGeneration = halfState.copy(
            planId = plan.planId,
            activationGeneration = plan.activationGeneration + 1
        )
        assertEquals(base, RuntimeControlConfigApplier.apply(base, plan, wrongGeneration))
        val unapprovedPlan = plan.copy(
            runtimeControls = listOf(control.copy(evidenceApproved = false, productionCompatible = false))
        )
        assertEquals(base, RuntimeControlConfigApplier.apply(base, unapprovedPlan, halfState))
    }

    // ---------------------------------------------------------------------------------------------
    // Governor observation + safety preservation + capture boundary pinning
    // ---------------------------------------------------------------------------------------------

    @Test
    fun governorObservesCertifiedControlsWhileSafetyFloorAndEmergencyRemainOperational() {
        val plan = selectedPlan(fixtureManifest())
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        var t = 0L
        gov.reset(nowMs = t)
        gov.setXacaPinnedPlanMode(true)
        gov.setRuntimeControlPlan(plan)

        t = 10_000L
        for (i in 0 until 80) {
            t += 50L
            gov.reportFrameAttribution(
                displayCapped = false,
                cadenceMs = Float.NaN,
                atMs = t,
                loadCause = PerformanceGovernor.LoadCause.GPU_BOUND
            )
            gov.recordFrameDuration(durationMs = 45f, nowMs = t)
        }
        val activeState = gov.runtimeControlStateFor(plan)
        assertNotNull("Governor evaluate must feed the runtime controller", activeState)
        assertTrue("Sustained GPU-bound frames must activate the certified control", activeState!!.isActive)
        assertEquals(
            mapOf("skin_pass" to 0.5f),
            RuntimeControlConfigApplier.apply(
                TierPolicy.xacaPinnedConfig(), plan, activeState
            ).passScaleOverrides
        )
        // X5.3 guarantee: ordinary runtime control never runs the legacy visual tier ladder.
        assertEquals(PerformanceGovernor.Tier.A, gov.currentTier)
        assertEquals(PerformanceGovernor.TEXTURE_MAX_HIGH, gov.maxTextureSize)
        assertFalse(gov.governorDisableTaa || gov.governorDisableMsaa || gov.governorDisableOit)

        // Thermal safety floor remains operational and does not alter the pinned visual state.
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        var tt = t
        tt += PerformanceGovernor.DWELL_WINDOW_MS + 100L
        repeat(20) { gov.recordFrameDuration(durationMs = 14f, nowMs = tt) }
        tt += PerformanceGovernor.DEMOTE_DELAY_MS + 100L
        gov.reportFrameAttribution(
            displayCapped = false,
            cadenceMs = Float.NaN,
            atMs = tt,
            loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
        )
        gov.recordFrameDuration(durationMs = 14f, nowMs = tt)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, gov.lastAppliedThermalAction)
        assertEquals(15, gov.targetTrackerCadenceHz)
        assertEquals(PerformanceGovernor.DegradationStep.THERMAL_FLOOR, gov.lastDegradationStep)
        assertEquals(PerformanceGovernor.Tier.A, gov.currentTier)
        assertEquals(PerformanceGovernor.TEXTURE_MAX_HIGH, gov.maxTextureSize)
        assertFalse(gov.governorDisableTaa || gov.governorDisableMsaa || gov.governorDisableOit)
        // Safety froze the active control instead of flipping it.
        assertTrue(gov.runtimeControlStateFor(plan)!!.isActive)

        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_EMERGENCY)
        assertTrue(gov.isEmergencyWorkloadSuspended)
        assertEquals(PerformanceGovernor.ThermalActionLevel.SUSPEND, gov.thermalActionLevel)
    }

    @Test
    fun captureAndRecordingBoundariesPinRuntimeControlStateForTheActivePlan() {
        val manifest = fixtureManifest()
        val effect = Compiler.compile(manifest, File("."), certificationEvidence = approvedRegistry)
        val plan = selectedPlan(manifest)
        val snapshot = RuntimeExecutionSnapshot(
            filterId = "xaca_fixture_runtime_controls",
            packageId = "xaca_fixture_runtime_controls",
            effect = effect,
            executionPlan = plan,
            activationGeneration = plan.activationGeneration
        )
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = XelvicGlSurfaceView(context)
        view.applyRuntimeSnapshot(snapshot)
        view.governor.runtimePerformanceController.setPlan(plan)
        view.governor.runtimePerformanceController.observe(0L, evidence(gpuBound = true))
        view.governor.runtimePerformanceController.observe(1_500L, evidence(gpuBound = true))

        val pinnedForCapture = view.captureRuntimeControlState()
        assertNotNull(pinnedForCapture)
        assertTrue(pinnedForCapture!!.isActive)
        assertEquals(plan.planId, pinnedForCapture.planId)
        assertEquals(setOf("skin_half_res"), pinnedForCapture.activeControlIds)

        val recorder = VideoRecorderPipeline()
        recorder.pinRuntimeControlState(pinnedForCapture)
        assertEquals(pinnedForCapture, recorder.pinnedRuntimeControlState)

        // Legacy snapshot/plan has no pinned runtime controls.
        view.applyRuntimeSnapshot(
            RuntimeExecutionSnapshot(
                filterId = "legacy",
                packageId = "legacy",
                effect = effect,
                executionPlan = null,
                activationGeneration = 0L
            )
        )
        assertNull(view.captureRuntimeControlState())
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun fixtureManifest(): JSONObject {
        val text = javaClass.classLoader!!
            .getResourceAsStream("xaca/xfilter4_runtime_controls.json")!!
            .bufferedReader().use { it.readText() }
        return JSONObject(text)
    }

    private fun control(m: JSONObject): JSONObject =
        m.getJSONObject("visualContract").getJSONArray("runtimeControls").getJSONObject(0)

    private fun compatKeys(): CapabilityCompatibilityKeys = CapabilityCompatibilityKeys(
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

    private fun selectedPlan(manifest: JSONObject): ExecutionPlan {
        val compiled = Compiler.compile(manifest, File("."), certificationEvidence = approvedRegistry)
        val result = ExecutionPlanResolver.resolve(
            packageId = manifest.getString("id"),
            packageVersion = manifest.getString("version"),
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = DeviceCapabilitySnapshot.unknown(compatKeys()),
            options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        )
        assertTrue("Expected selected plan: $result", result is PlanResolution.Selected)
        return (result as PlanResolution.Selected).plan
    }

    private fun evidence(
        frameOverloaded: Boolean = false,
        gpuBound: Boolean = false,
        inWarmup: Boolean = false,
        safety: Boolean = false,
        memory: Boolean = false
    ): RuntimePerformanceEvidence = RuntimePerformanceEvidence(
        frameP95Overloaded = frameOverloaded,
        gpuBound = gpuBound,
        inWarmup = inWarmup,
        safetyFloorOrSuspended = safety,
        memoryPressured = memory
    )
}
