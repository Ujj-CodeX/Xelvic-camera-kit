package com.example

import com.example.engine.capture.AnalysisFrame
import com.example.engine.capture.CameraSession
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.ThermalMonitor
import com.example.engine.perception.FaceGeometryProvider
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.perception.ProviderConfig
import com.example.engine.signal.SignalPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Category 9 Phase 3 (P3.1) — severity-proportional thermal policy.
 *
 * The contract under test:
 * - MODERATE keeps the exact pre-Phase-3 graded ladder (first step is tracker cadence).
 * - SEVERE sheds AA/OIT/tier/texture/occluders before touching the tracker.
 * - CRITICAL/EMERGENCY applies the thermal floor atomically, once, and the content floor still wins.
 * - De-escalation does not instantly restore quality; the ordinary promotion path still owns that.
 *
 * Every test uses fake clocks and headless inputs; no device timing or GPU is involved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase3ThermalPolicyUnitTest {

    private var t = 10_000L

    private fun governor(): PerformanceGovernor {
        val monitor = ThermalMonitor(context = null)
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false, thermalMonitor = monitor)
        gov.reset(nowMs = t)
        return gov
    }

    /**
     * One dwell + one demote-delay window, with fast frames so only the thermal signal drives the
     * decision. The helper is deliberately the same shape as the existing governor tests.
     */
    private fun triggerStep(gov: PerformanceGovernor) {
        t += PerformanceGovernor.DWELL_WINDOW_MS + 100L
        repeat(20) { gov.recordFrameDuration(durationMs = 14f, nowMs = t) }
        t += PerformanceGovernor.DEMOTE_DELAY_MS + 100L
        // WS-2: the graded MODERATE path takes the tracker step only on demonstrated CPU
        // contention; HEAVY/FLOOR/SUSPEND paths are unaffected by attribution.
        gov.reportFrameAttribution(
            displayCapped = false,
            cadenceMs = Float.NaN,
            atMs = t,
            loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
        )
        gov.recordFrameDuration(durationMs = 14f, nowMs = t)
    }

    @Test
    fun moderateStillTakesTheGradedTrackerStepFirst() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_MODERATE)
        assertEquals(PerformanceGovernor.ThermalActionLevel.GRADED, gov.thermalActionLevel)

        triggerStep(gov)

        assertEquals("MODERATE preserves the pre-Phase-3 ladder", 24, gov.targetTrackerCadenceHz)
        assertFalse(gov.governorDisableTaa)
        assertFalse("MODERATE must not suspend the workload", gov.isEmergencyWorkloadSuspended)
        assertEquals(
            PerformanceGovernor.DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE,
            gov.lastDegradationStep
        )
        assertTrue(gov.lastTransitionReason.startsWith("demote:thermal"))
    }

    @Test
    fun severeTakesTheRenderCostStepsBeforeTheTracker() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_SEVERE)
        assertEquals(PerformanceGovernor.ThermalActionLevel.HEAVY, gov.thermalActionLevel)

        triggerStep(gov)

        assertTrue("SEVERE must shed TAA first", gov.governorDisableTaa)
        assertEquals("the tracker must not move before the heavy steps", 30, gov.targetTrackerCadenceHz)
        assertEquals(PerformanceGovernor.DegradationStep.AA_QUALITY, gov.lastDegradationStep)
    }

    @Test
    fun severeExhaustsEveryHeavyStepBeforeDroppingTheTracker() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_SEVERE)

        triggerStep(gov) // TAA
        assertTrue(gov.governorDisableTaa)

        triggerStep(gov) // MSAA
        assertTrue(gov.governorDisableMsaa)

        triggerStep(gov) // OIT
        assertTrue(gov.governorDisableOit)

        triggerStep(gov) // tier B
        assertEquals(PerformanceGovernor.Tier.B, gov.currentTier)
        assertEquals(512, gov.maxTextureSize)

        triggerStep(gov) // tier C, which also aligns the texture cap
        assertEquals(PerformanceGovernor.Tier.C, gov.currentTier)
        assertEquals(256, gov.maxTextureSize)

        triggerStep(gov) // occluders 12x18
        assertEquals(12, gov.occluderLatSegments)
        assertEquals(18, gov.occluderLonSegments)

        triggerStep(gov) // occluders 8x12
        assertEquals(8, gov.occluderLatSegments)
        assertEquals(12, gov.occluderLonSegments)
        assertEquals("the tracker is still untouched", 30, gov.targetTrackerCadenceHz)

        triggerStep(gov) // tracker cadence, only now
        assertEquals(24, gov.targetTrackerCadenceHz)
        assertEquals(
            PerformanceGovernor.DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE,
            gov.lastDegradationStep
        )
    }

    @Test
    fun criticalAppliesTheThermalFloorAtomically() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, gov.thermalActionLevel)

        triggerStep(gov)

        assertTrue(gov.governorDisableTaa)
        assertTrue(gov.governorDisableMsaa)
        assertTrue(gov.governorDisableOit)
        assertEquals(PerformanceGovernor.Tier.C, gov.currentTier)
        assertEquals(256, gov.maxTextureSize)
        assertEquals(8, gov.occluderLatSegments)
        assertEquals(12, gov.occluderLonSegments)
        assertEquals(15, gov.targetTrackerCadenceHz)
        assertEquals(320, gov.targetAnalysisSizePx)
        assertEquals(PerformanceGovernor.DegradationStep.THERMAL_FLOOR, gov.lastDegradationStep)
        assertEquals(
            PerformanceGovernor.ThermalActionLevel.FLOOR,
            gov.lastAppliedThermalAction
        )
        assertTrue(gov.lastTransitionReason.contains("thermalFloor"))
    }

    @Test
    fun theCriticalFloorHonoursTheContentFloor() {
        val gov = governor()
        gov.packageMinTier = "B"
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)

        triggerStep(gov)

        assertEquals("a Lens floor of B wins over the thermal floor's C", PerformanceGovernor.Tier.B, gov.currentTier)
        assertEquals(256, gov.maxTextureSize)
        assertTrue(gov.governorDisableTaa)
        assertTrue(gov.governorDisableMsaa)
        assertTrue(gov.governorDisableOit)
    }

    @Test
    fun theCriticalFloorDoesNotRepeatEveryDwell() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        triggerStep(gov)

        val reasonAfterFloor = gov.lastTransitionReason
        val tierTransitionsAfterFloor = gov.tierTransitionCount

        triggerStep(gov)
        triggerStep(gov)

        assertEquals("the floor is latched, not re-applied", reasonAfterFloor, gov.lastTransitionReason)
        assertEquals(tierTransitionsAfterFloor, gov.tierTransitionCount)
    }

    @Test
    fun aResetKeepsTheThermalStatusAndReDerivesTheFloor() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        triggerStep(gov)
        assertEquals(PerformanceGovernor.Tier.C, gov.currentTier)

        t += 5_000L
        gov.reset(nowMs = t)

        assertEquals("a Lens switch does not cool the device", ThermalMonitor.THERMAL_STATUS_CRITICAL, gov.thermalStatus)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, gov.thermalActionLevel)
        assertEquals(PerformanceGovernor.ThermalActionLevel.NONE, gov.lastAppliedThermalAction)
        assertEquals("reset restores the session defaults", 1024, gov.maxTextureSize)
        assertEquals(PerformanceGovernor.Tier.A, gov.currentTier)

        triggerStep(gov)
        assertEquals("the floor re-applies on the new session", 256, gov.maxTextureSize)
        assertEquals(PerformanceGovernor.Tier.C, gov.currentTier)
    }

    @Test
    fun droppingToLightDoesNotInstantlyRestoreQuality() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        triggerStep(gov)
        assertTrue(gov.governorDisableTaa)

        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_LIGHT)
        assertEquals(PerformanceGovernor.ThermalActionLevel.NONE, gov.thermalActionLevel)

        // Past the dwell, but not yet past the 3 s promotion headroom.
        t += PerformanceGovernor.DWELL_WINDOW_MS + 100L
        repeat(20) { gov.recordFrameDuration(durationMs = 16.6f, nowMs = t) }

        assertTrue("restoration belongs to the promotion path, not the status setter", gov.governorDisableTaa)
        assertEquals(PerformanceGovernor.Tier.C, gov.currentTier)
    }

    @Test
    fun criticalFloorRespectsTheDemoteDelayBoundary() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)

        t += PerformanceGovernor.DWELL_WINDOW_MS + 100L
        repeat(20) { gov.recordFrameDuration(durationMs = 14f, nowMs = t) }
        assertFalse("the dwell alone must not floor", gov.governorDisableTaa)

        t += PerformanceGovernor.DEMOTE_DELAY_MS - 1L
        gov.recordFrameDuration(durationMs = 14f, nowMs = t)
        assertFalse("one millisecond short of the demote delay is still not a transition", gov.governorDisableTaa)

        t += 2L
        gov.recordFrameDuration(durationMs = 14f, nowMs = t)
        assertTrue("at the delay boundary the CRITICAL floor lands", gov.governorDisableTaa)
        assertEquals(256, gov.maxTextureSize)
    }

    @Test
    fun emergencyAndShutdownSuspendImmediatelyAndThenFloor() {
        for (status in listOf(
            ThermalMonitor.THERMAL_STATUS_EMERGENCY,
            ThermalMonitor.THERMAL_STATUS_SHUTDOWN
        )) {
            t = 10_000L
            val gov = governor()
            gov.thermalMonitor.reportThermalStatus(status)

            assertTrue("status=$status must suspend before the dwell", gov.isEmergencyWorkloadSuspended)
            assertEquals(PerformanceGovernor.ThermalActionLevel.SUSPEND, gov.thermalActionLevel)
            assertFalse("the floor still waits for the demote delay", gov.governorDisableTaa)

            triggerStep(gov)
            assertTrue("status=$status floors within one dwell", gov.governorDisableTaa)
            assertTrue(gov.governorDisableMsaa)
            assertTrue(gov.governorDisableOit)
            assertEquals(PerformanceGovernor.Tier.C, gov.currentTier)
        }
    }

    @Test
    fun droppingFromEmergencyToCriticalClearsSuspensionButKeepsTheFloor() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_EMERGENCY)
        triggerStep(gov)
        assertTrue(gov.isEmergencyWorkloadSuspended)
        assertTrue(gov.governorDisableTaa)

        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)

        assertFalse("CRITICAL is not an emergency suspension", gov.isEmergencyWorkloadSuspended)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, gov.thermalActionLevel)
        assertTrue("the floor is not restored by de-escalating one level", gov.governorDisableTaa)
    }

    @Test
    fun aResetOnAnEmergencyDeviceReSuspendsImmediately() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_EMERGENCY)
        triggerStep(gov)

        t += 5_000L
        gov.reset(nowMs = t)

        assertEquals(ThermalMonitor.THERMAL_STATUS_EMERGENCY, gov.thermalStatus)
        assertTrue("the emergency latch is a device fact and survives reset", gov.isEmergencyWorkloadSuspended)
        assertEquals(PerformanceGovernor.ThermalActionLevel.SUSPEND, gov.thermalActionLevel)
    }

    @Test
    fun cameraSessionDropsAnalysisFramesWhileEmergencySuspended() {
        var submitted = false
        val provider = object : FaceGeometryProvider {
            override val modelSha256: String = "mock_sha"
            override fun start(config: ProviderConfig) = Unit
            override fun stop() = Unit
            override fun submit(frame: AnalysisFrame) {
                submitted = true
                frame.imageProxy?.close()
            }
            override fun setListener(listener: (FaceGeometrySnapshot) -> Unit) = Unit
            override fun updateConfig(config: ProviderConfig) = Unit
        }
        val session = CameraSession(provider, SignalPipeline(), governor())

        session.setEmergencySuspended(true)
        assertFalse("an emergency must reject the analysis frame", session.submitAnalysisFrame(null))
        assertFalse("the provider must not receive the dropped frame", submitted)

        session.setEmergencySuspended(false)
        assertFalse(session.isEmergencySuspended)
    }

    @Test
    fun theHudNamesTheThermalAction() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_SEVERE)
        gov.recordFrameDuration(durationMs = 14f, nowMs = t)
        val summary = gov.formatHudGovernorSummary(t)
        assertTrue("the HUD must name the active thermal action: $summary", summary.contains("thermalAction=HEAVY"))
    }
}
