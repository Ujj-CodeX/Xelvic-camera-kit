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
 * Category 9 Phase 3 (P3.1) + XACA A01 — severity-proportional thermal policy.
 *
 * The contract under test:
 * - MODERATE (GRADED) takes the tracker cadence step only on demonstrated CPU/tracker contention.
 * - SEVERE (HEAVY) applies tracker-only safety steps (cadence first, then analysis size) and never
 *   demotes authored visuals (legacy AA/OIT/tier/texture/occluder shedding is retired).
 * - CRITICAL/EMERGENCY applies the tracker safety floor atomically, once, and emergency suspension
 *   is immediate.
 * - De-escalation does not instantly restore quality; the ordinary promotion path owns recovery.
 *
 * Every test uses fake clocks and headless inputs; no device timing or GPU is involved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase3ThermalPolicyUnitTest {

    private var t = 10_000L

    private fun governor(): PerformanceGovernor {
        val monitor = ThermalMonitor(context = null)
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = false,
            thermalMonitor = monitor,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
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
        assertEquals("MODERATE never touches the analysis size", 320, gov.targetAnalysisSizePx)
        assertFalse("MODERATE must not suspend the workload", gov.isEmergencyWorkloadSuspended)
        assertEquals(
            PerformanceGovernor.DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE,
            gov.lastDegradationStep
        )
        assertTrue(gov.lastTransitionReason.startsWith("demote:thermal"))
        assertLegacyVisualDegradationRetired()
    }

    @Test
    fun severeAppliesTrackerSafetyStepsOnlyWithoutVisualDemotion() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_SEVERE)
        assertEquals(PerformanceGovernor.ThermalActionLevel.HEAVY, gov.thermalActionLevel)

        triggerStep(gov) // cadence 30 -> 24
        assertEquals("SEVERE starts with the tracker cadence step", 24, gov.targetTrackerCadenceHz)
        assertEquals(320, gov.targetAnalysisSizePx)
        assertEquals(
            PerformanceGovernor.DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE,
            gov.lastDegradationStep
        )

        triggerStep(gov) // 24 -> 20
        assertEquals(20, gov.targetTrackerCadenceHz)

        triggerStep(gov) // 20 -> 15
        assertEquals(15, gov.targetTrackerCadenceHz)

        triggerStep(gov) // analysis 320 -> 256
        assertEquals(256, gov.targetAnalysisSizePx)

        triggerStep(gov) // analysis 256 -> 224 floor
        assertEquals(224, gov.targetAnalysisSizePx)

        triggerStep(gov) // floor reached: no further tracker change
        assertEquals(15, gov.targetTrackerCadenceHz)
        assertEquals(224, gov.targetAnalysisSizePx)

        // No legacy visual degradation state ever exists on the governor.
        assertLegacyVisualDegradationRetired()
    }

    @Test
    fun criticalAppliesTheThermalFloorAtomically() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, gov.thermalActionLevel)

        triggerStep(gov)

        assertEquals(15, gov.targetTrackerCadenceHz)
        assertEquals(224, gov.targetAnalysisSizePx)
        assertEquals(PerformanceGovernor.DegradationStep.THERMAL_FLOOR, gov.lastDegradationStep)
        assertEquals(
            PerformanceGovernor.ThermalActionLevel.FLOOR,
            gov.lastAppliedThermalAction
        )
        assertTrue(gov.lastTransitionReason.contains("xacaSafetyFloor"))
        assertLegacyVisualDegradationRetired()
    }

    @Test
    fun theCriticalFloorNeverTouchesVisualAppearance() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        triggerStep(gov)

        // Rendering under the thermal floor keeps authored visuals at full resolution: no visual
        // config carries scale overrides unless a certified plan control supplies them.
        assertEquals(15, gov.targetTrackerCadenceHz)
        assertEquals(224, gov.targetAnalysisSizePx)
        assertEquals(
            PerformanceGovernor.ThermalActionLevel.FLOOR,
            gov.lastAppliedThermalAction
        )
        assertLegacyVisualDegradationRetired()
    }

    @Test
    fun theCriticalFloorDoesNotRepeatEveryDwell() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        triggerStep(gov)

        val reasonAfterFloor = gov.lastTransitionReason
        val cadenceAfterFloor = gov.targetTrackerCadenceHz
        val analysisAfterFloor = gov.targetAnalysisSizePx

        triggerStep(gov)
        triggerStep(gov)

        assertEquals("the floor is latched, not re-applied", reasonAfterFloor, gov.lastTransitionReason)
        assertEquals(cadenceAfterFloor, gov.targetTrackerCadenceHz)
        assertEquals(analysisAfterFloor, gov.targetAnalysisSizePx)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, gov.lastAppliedThermalAction)
    }

    @Test
    fun aResetKeepsTheThermalStatusAndReDerivesTheFloor() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        triggerStep(gov)
        assertEquals(15, gov.targetTrackerCadenceHz)
        assertEquals(224, gov.targetAnalysisSizePx)

        t += 5_000L
        gov.reset(nowMs = t)

        assertEquals("a Lens switch does not cool the device", ThermalMonitor.THERMAL_STATUS_CRITICAL, gov.thermalStatus)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, gov.thermalActionLevel)
        assertEquals(PerformanceGovernor.ThermalActionLevel.NONE, gov.lastAppliedThermalAction)
        assertEquals("reset restores the session tracker defaults", 30, gov.targetTrackerCadenceHz)
        assertEquals(320, gov.targetAnalysisSizePx)

        triggerStep(gov)
        assertEquals("the floor re-applies on the new session", 15, gov.targetTrackerCadenceHz)
        assertEquals(224, gov.targetAnalysisSizePx)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, gov.lastAppliedThermalAction)
    }

    @Test
    fun droppingToLightDoesNotInstantlyRestoreQuality() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        triggerStep(gov)
        assertEquals(15, gov.targetTrackerCadenceHz)

        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_LIGHT)
        assertEquals(PerformanceGovernor.ThermalActionLevel.NONE, gov.thermalActionLevel)

        // Past the dwell, but not yet past the 3 s promotion headroom.
        t += PerformanceGovernor.DWELL_WINDOW_MS + 100L
        repeat(20) { gov.recordFrameDuration(durationMs = 16.6f, nowMs = t) }

        assertTrue(
            "restoration belongs to the promotion path, not the status setter",
            gov.targetTrackerCadenceHz == 15 && gov.targetAnalysisSizePx == 224
        )
    }

    @Test
    fun criticalFloorRespectsTheDemoteDelayBoundary() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)

        t += PerformanceGovernor.DWELL_WINDOW_MS + 100L
        repeat(20) { gov.recordFrameDuration(durationMs = 14f, nowMs = t) }
        assertEquals("the dwell alone must not floor", 30, gov.targetTrackerCadenceHz)

        t += PerformanceGovernor.DEMOTE_DELAY_MS - 1L
        gov.recordFrameDuration(durationMs = 14f, nowMs = t)
        assertEquals(
            "one millisecond short of the demote delay is still not a transition",
            30,
            gov.targetTrackerCadenceHz
        )

        t += 2L
        gov.recordFrameDuration(durationMs = 14f, nowMs = t)
        assertEquals("at the delay boundary the CRITICAL floor lands", 15, gov.targetTrackerCadenceHz)
        assertEquals(224, gov.targetAnalysisSizePx)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, gov.lastAppliedThermalAction)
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
            assertEquals("the floor still waits for the demote delay", 30, gov.targetTrackerCadenceHz)

            triggerStep(gov)
            assertTrue("status=$status floors within one dwell", gov.targetTrackerCadenceHz == 15)
            assertEquals(224, gov.targetAnalysisSizePx)
            assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, gov.lastAppliedThermalAction)
        }
    }

    @Test
    fun droppingFromEmergencyToCriticalClearsSuspensionButKeepsTheFloor() {
        val gov = governor()
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_EMERGENCY)
        triggerStep(gov)
        assertTrue(gov.isEmergencyWorkloadSuspended)
        assertEquals(15, gov.targetTrackerCadenceHz)

        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)

        assertFalse("CRITICAL is not an emergency suspension", gov.isEmergencyWorkloadSuspended)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, gov.thermalActionLevel)
        assertTrue(
            "the floor is not restored by de-escalating one level",
            gov.targetTrackerCadenceHz == 15 && gov.targetAnalysisSizePx == 224
        )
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

    private fun assertLegacyVisualDegradationRetired() {
        val fieldNames = PerformanceGovernor::class.java.declaredFields.map { it.name }.toSet()
        for (legacy in listOf(
            "governorDisableTaa", "governorDisableMsaa", "governorDisableOit",
            "occluderLatSegments", "occluderLonSegments", "packageMinTier",
            "currentTier", "tierTransitionCount"
        )) {
            assertFalse("PerformanceGovernor must not retain legacy visual-degradation state '$legacy'", legacy in fieldNames)
        }
        val methodNames = PerformanceGovernor::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse("publishQualityPlan" in methodNames)
    }
}
