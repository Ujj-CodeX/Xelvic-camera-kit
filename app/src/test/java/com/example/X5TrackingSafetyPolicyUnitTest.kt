package com.example

import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.ThermalMonitor
import com.example.engine.perception.TrackingPolicy
import com.example.engine.runtime.SafetyController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * XACA X5.2 — independent TrackingPolicy and SafetyController extraction (mechanical, no tuning).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5TrackingSafetyPolicyUnitTest {

    @Test
    fun trackingPolicyConsumesMeasuredEvidenceAndPreservesGpuOnlyRule() {
        val policy = TrackingPolicy(startingAnalysisSizePx = 320, initialMinAnalysisLongEdgePx = 224)
        policy.updateTrackerTelemetry(
            rateHz = 27f,
            ageAtRenderMs = 150f,
            conversionMs = 20f,
            inferenceMs = 20f,
            cameraArrivalRateHz = 31f,
            inWarmup = false
        )
        assertEquals(27f, policy.observedTrackerRateHz, 0.001f)
        assertEquals(31f, policy.cameraArrivalRateHz, 0.001f)
        assertEquals(150f, policy.resultAgeMs, 0.001f)
        assertEquals(40f, policy.conversionMs + policy.inferenceMs, 0.001f)

        // GPU-only overload never degrades the tracker, even if tracker cost is also high.
        assertFalse(policy.shouldTakeTrackerStep(PerformanceGovernor.LoadCause.GPU_BOUND, trackerCostOverloaded = false))
        assertFalse(policy.shouldTakeTrackerStep(PerformanceGovernor.LoadCause.GPU_BOUND, trackerCostOverloaded = true))
        assertFalse(policy.shouldTakeTrackerStep(PerformanceGovernor.LoadCause.UNKNOWN, trackerCostOverloaded = false))
        assertTrue(policy.shouldTakeTrackerStep(PerformanceGovernor.LoadCause.CPU_BOUND, trackerCostOverloaded = false))
        assertTrue(policy.shouldTakeTrackerStep(PerformanceGovernor.LoadCause.TRACKER_WAIT, trackerCostOverloaded = false))
        assertTrue(policy.shouldTakeTrackerStep(PerformanceGovernor.LoadCause.UNKNOWN, trackerCostOverloaded = true))

        // Warm-up gates age/inference while still recording cadence/arrival evidence.
        policy.updateTrackerTelemetry(
            rateHz = 24f,
            ageAtRenderMs = 300f,
            conversionMs = 50f,
            inferenceMs = 50f,
            cameraArrivalRateHz = 29f,
            inWarmup = true
        )
        assertEquals(24f, policy.observedTrackerRateHz, 0.001f)
        assertEquals(29f, policy.cameraArrivalRateHz, 0.001f)
        assertEquals(150f, policy.resultAgeMs, 0.001f)
        assertEquals(40f, policy.conversionMs + policy.inferenceMs, 0.001f)
    }

    @Test
    fun trackerCostThrottleRequiresOptInAgeAndInferenceCost() {
        val policy = TrackingPolicy(
            startingAnalysisSizePx = 320,
            initialMinAnalysisLongEdgePx = 224,
            enableTrackerCostThrottle = false
        )
        policy.updateTrackerTelemetry(30f, 200f, 20f, 20f, 30f, inWarmup = false)
        assertFalse(policy.isTrackerCostOverloaded(false))

        policy.enableTrackerCostThrottle = true
        assertTrue(policy.isTrackerCostOverloaded(false))
        assertFalse("warm-up suppresses tracker-cost overload", policy.isTrackerCostOverloaded(true))

        policy.updateTrackerTelemetry(30f, 200f, 4f, 8f, 30f, inWarmup = false)
        assertFalse("low inference cost must not throttle", policy.isTrackerCostOverloaded(false))

        policy.updateTrackerTelemetry(30f, 80f, 30f, 30f, 30f, inWarmup = false)
        assertFalse("fresh tracker age must not throttle", policy.isTrackerCostOverloaded(false))
    }

    @Test
    fun cadenceAndAnalysisStayInsidePolicyBoundsAndFloorSafetyClampWorks() {
        val policy = TrackingPolicy(startingAnalysisSizePx = 320, initialMinAnalysisLongEdgePx = 224)
        var cadenceSteps = 0
        while (policy.degradeCadenceOneStep()) cadenceSteps++
        assertEquals(3, cadenceSteps)
        assertEquals(15, policy.targetTrackerCadenceHz)
        assertFalse(policy.degradeCadenceOneStep())

        assertTrue(policy.degradeAnalysisOneStep())
        assertEquals(256, policy.targetAnalysisSizePx)
        assertTrue(policy.degradeAnalysisOneStep())
        assertEquals(224, policy.targetAnalysisSizePx)
        assertFalse(policy.degradeAnalysisOneStep())

        assertTrue(policy.promoteAnalysisOneStep(320))
        assertEquals(256, policy.targetAnalysisSizePx)
        assertTrue(policy.promoteAnalysisOneStep(320))
        assertEquals(320, policy.targetAnalysisSizePx)
        assertFalse(policy.promoteAnalysisOneStep(320))

        assertTrue(policy.promoteCadenceOneStep())
        assertEquals(20, policy.targetTrackerCadenceHz)
        assertTrue(policy.promoteCadenceOneStep())
        assertEquals(24, policy.targetTrackerCadenceHz)
        assertTrue(policy.promoteCadenceOneStep())
        assertEquals(30, policy.targetTrackerCadenceHz)
        assertFalse(policy.promoteCadenceOneStep())

        val safety = TrackingPolicy(startingAnalysisSizePx = 640, initialMinAnalysisLongEdgePx = 224)
        assertTrue(safety.applySafetyFloor())
        assertEquals(15, safety.targetTrackerCadenceHz)
        assertEquals(224, safety.targetAnalysisSizePx)
        assertFalse("floor is idempotent", safety.applySafetyFloor())

        val floorSetter = TrackingPolicy(startingAnalysisSizePx = 320, initialMinAnalysisLongEdgePx = 224)
        floorSetter.minAnalysisLongEdgePx = 256
        assertEquals(320, floorSetter.targetAnalysisSizePx)
        floorSetter.minAnalysisLongEdgePx = 640
        assertEquals(640, floorSetter.targetAnalysisSizePx)
    }

    @Test
    fun irisAnalysisPolicyRetainsExistingTransitionsAndSevereThermalGuard() {
        val policy = TrackingPolicy(startingAnalysisSizePx = 320, initialMinAnalysisLongEdgePx = 224)
        val reasons = ArrayList<String>()
        policy.onTransition = { reasons += it }

        policy.setFilterIrisRequirement(true, ThermalMonitor.THERMAL_STATUS_NONE, nowMs = 1_000L)
        assertTrue(policy.isIrisTrackingRequired)
        assertEquals(480, policy.targetAnalysisSizePx)
        assertEquals(listOf("iris:on(480px)"), reasons)

        assertEquals(640, policy.setConfiguredIrisAnalysisSizePx(640, ThermalMonitor.THERMAL_STATUS_NONE, nowMs = 1_100L))
        assertEquals(640, policy.targetAnalysisSizePx)
        assertTrue(reasons.contains("irisSize:640px"))

        // Severe thermal blocks raising analysis size; removal still restores the non-iris ceiling.
        policy.setFilterIrisRequirement(false, ThermalMonitor.THERMAL_STATUS_NONE, nowMs = 1_200L)
        assertEquals(320, policy.targetAnalysisSizePx)
        policy.setFilterIrisRequirement(true, ThermalMonitor.THERMAL_STATUS_SEVERE, nowMs = 1_300L)
        assertEquals(320, policy.targetAnalysisSizePx)
    }

    @Test
    fun safetyControllerOwnsThermalEmergencyAndMemoryTrimActions() {
        val monitor = ThermalMonitor(context = null)
        val safety = SafetyController(monitor)
        var trimRequests = 0
        safety.onMemoryTrimRequested = { trimRequests++ }

        monitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_EMERGENCY)
        assertEquals(ThermalMonitor.THERMAL_STATUS_EMERGENCY, safety.thermalStatus)
        assertEquals(PerformanceGovernor.ThermalActionLevel.SUSPEND, safety.thermalActionLevel)
        assertTrue(safety.isEmergencyWorkloadSuspended)

        monitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, safety.thermalActionLevel)
        assertFalse(safety.isEmergencyWorkloadSuspended)
        safety.markThermalFloorApplied()
        assertEquals(PerformanceGovernor.ThermalActionLevel.FLOOR, safety.lastAppliedThermalAction)

        monitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_LIGHT)
        assertEquals(PerformanceGovernor.ThermalActionLevel.NONE, safety.thermalActionLevel)
        assertEquals(PerformanceGovernor.ThermalActionLevel.NONE, safety.lastAppliedThermalAction)

        monitor.reportMemoryTrim(level = 0, lowMemory = true)
        assertTrue(safety.isMemoryPressured)
        assertEquals(1, trimRequests)
        monitor.clearMemoryPressure()
        assertFalse(safety.isMemoryPressured)

        monitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_SEVERE)
        safety.syncOnSessionReset()
        assertEquals(ThermalMonitor.THERMAL_STATUS_SEVERE, safety.thermalStatus)
        assertEquals(PerformanceGovernor.ThermalActionLevel.HEAVY, safety.thermalActionLevel)
    }

    @Test
    fun governorDelegatesTrackerAndSafetyOwnershipToIndependentControllers() {
        val monitor = ThermalMonitor(context = null)
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false, thermalMonitor = monitor)

        gov.updateTrackerTelemetry(
            rateHz = 26f,
            ageAtRenderMs = 12f,
            conversionMs = 4f,
            inferenceMs = 5f,
            nowMs = 1_000L,
            cameraArrivalRateHz = 28f
        )
        assertEquals(28f, gov.trackingPolicy.cameraArrivalRateHz, 0.001f)
        assertEquals(26f, gov.trackerRateHz, 0.001f)
        assertEquals(26f, gov.trackingPolicy.observedTrackerRateHz, 0.001f)

        gov.setFilterIrisRequirement(true, nowMs = 1_100L)
        assertEquals(480, gov.targetAnalysisSizePx)
        assertEquals(480, gov.trackingPolicy.targetAnalysisSizePx)

        monitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_EMERGENCY)
        assertEquals(PerformanceGovernor.ThermalActionLevel.SUSPEND, gov.thermalActionLevel)
        assertEquals(PerformanceGovernor.ThermalActionLevel.SUSPEND, gov.safetyController.thermalActionLevel)
        assertTrue(gov.isEmergencyWorkloadSuspended)

        var trims = 0
        gov.onMemoryTrimRequested = { trims++ }
        monitor.reportMemoryTrim(level = 0, lowMemory = true)
        assertTrue(gov.isMemoryPressured)
        assertEquals(1, trims)

        gov.reset(nowMs = 2_000L)
        assertTrue("emergency latch is a device fact and survives reset", gov.isEmergencyWorkloadSuspended)
        assertEquals(PerformanceGovernor.ThermalActionLevel.SUSPEND, gov.thermalActionLevel)
    }
}
