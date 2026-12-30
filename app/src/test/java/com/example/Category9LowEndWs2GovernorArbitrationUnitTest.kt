package com.example

import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.PerformanceGovernor.DegradationStep
import com.example.engine.governor.PerformanceGovernor.LoadCause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Low-end performance correction — WS-2 + XACA A01: bottleneck-aware governor arbitration.
 *
 * Pins: bounded urgency across rapid filter switches without state leakage, measured-contention-only
 * tracker steps, GPU vs CPU/tracker arbitration with fresh epoch-scoped attribution, the 60 Hz
 * overload threshold, display-capped suppression, warm-up reconciliation, recovery and thread-safe
 * reset handoff.
 *
 * A01 migration: the legacy render-cost ladder (AA/OIT/tier/texture/occluder demotion) is retired.
 * Only independent tracker cadence/analysis safety steps can degrade; GPU-only overload and unknown
 * attribution never touch the tracker, and no visual state is mutated by the governor.
 */
class Category9LowEndWs2GovernorArbitrationUnitTest {

    private val panel60Ms = 16.666f

    private fun governor(
        lowEnd: Boolean = false,
        cadenceMs: Float = Float.NaN
    ): PerformanceGovernor {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = lowEnd,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        gov.reset(nowMs = 0L)
        if (cadenceMs.isFinite()) gov.setDisplayCadenceMs(cadenceMs)
        return gov
    }

    private fun feed(gov: PerformanceGovernor, durationMs: Float, nowMs: Long, count: Int = 1) {
        repeat(count) {
            gov.recordFrameDuration(durationMs = durationMs, nowMs = nowMs, isContinuousRender = true)
        }
    }

    /**
     * Feeds overloaded frames from [startMs] every 50 ms until a tracker degradation step fires,
     * returning the timestamp of the first step (or null if none fired before [endMs]).
     */
    private fun overloadUntilStep(
        gov: PerformanceGovernor,
        startMs: Long,
        endMs: Long,
        durationMs: Float = 50f
    ): Long? {
        var t = startMs
        while (t <= endMs) {
            feed(gov, durationMs, t)
            if (gov.lastDegradationStep != DegradationStep.NONE) return t
            t += 50L
        }
        return null
    }

    // ---------------------------------------------------------------------------------------------
    // Rapid filter switching
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rapidSwitchTourCarriesBoundedUrgencyForTrackerContentionOnly() {
        val gov = governor(cadenceMs = panel60Ms)
        val heavy = listOf("rainbow_daydream", "botanical_blush_hybrid", "ref_natural_beauty", "light_lens")
        val light = listOf("ref_astc_texture", "ref_realistic_eyewear", "multi_prop")
        val dwells = longArrayOf(1_000L, 2_000L, 3_000L, 5_000L, 1_500L, 2_500L, 4_000L, 1_200L, 3_500L, 2_000L, 4_500L, 1_800L)
        var now = 10_000L
        gov.resetForLensSwitch(now, "start")

        repeat(12) { i ->
            val isHeavy = i % 3 == 0 || i % 3 == 2
            val pkg = if (isHeavy) heavy[i % heavy.size] else light[i % light.size]
            now += dwells[i]
            gov.resetForLensSwitch(now, pkg)
            assertEquals("filterSwitch:$pkg", gov.warmupTriggerReason)
            assertEquals(now + PerformanceGovernor.WARMUP_DEFAULT_DURATION_MS, gov.warmupUntilMs)

            if (isHeavy) {
                gov.reportFrameAttribution(
                    displayCapped = false,
                    cadenceMs = panel60Ms,
                    atMs = now,
                    loadCause = LoadCause.CPU_BOUND
                )
                val stepAt = overloadUntilStep(gov, now + 50L, now + 2_500L)
                assertNotNull("$pkg: a tracker safety step must fire within 2.5 s of entry", stepAt)
                assertTrue(
                    "$pkg: overloading contest must take the tracker cadence step",
                    gov.targetTrackerCadenceHz < PerformanceGovernor.MAX_TRACKER_CADENCE_HZ
                )
                assertEquals(DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE, gov.lastDegradationStep)
                // Move on to the next filter after the step.
                now = stepAt!! + 200L
            } else {
                // Healthy light filter: no demotion, and the previous overload's urgency expires.
                var t = now
                while (t < now + dwells[i]) {
                    feed(gov, 16.6f, t)
                    t += 100L
                }
                now = t
                assertEquals("$pkg: a healthy filter must not be demoted", DegradationStep.NONE, gov.lastDegradationStep)
            }
        }
        assertNoLegacyVisualState()
    }

    @Test
    fun switchResetClearsPackageStateAndOldAttributionWithoutLeaking() {
        val gov = governor(cadenceMs = panel60Ms)
        gov.applyPackageFrameBudget(20f)
        gov.reportFrameAttribution(displayCapped = false, cadenceMs = panel60Ms, atMs = 3_100L, loadCause = LoadCause.CPU_BOUND)
        // Overload so the transition reason is populated.
        var t = 3_100L
        while (gov.lastDegradationStep == DegradationStep.NONE && t < 9_000L) {
            feed(gov, 50f, t)
            t += 50L
        }
        assertTrue(gov.lastDegradationStep != DegradationStep.NONE)
        val oldGeneration = gov.sessionGeneration
        val oldCadence = gov.targetTrackerCadenceHz

        gov.resetForLensSwitch(t, "new_lens")

        assertNull("frame budget is package-scoped and must not leak", gov.packageMaxFrameMsP95)
        assertEquals(DegradationStep.NONE, gov.lastDegradationStep)
        assertEquals("none", gov.lastTransitionReason)
        assertFalse(gov.frameP95SuppressedByDisplayCap)
        assertTrue(gov.sessionGeneration > oldGeneration)
        assertEquals(PerformanceGovernor.MAX_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)

        // A late attribution report tagged with the previous generation is dropped.
        gov.reportFrameAttribution(
            displayCapped = false,
            cadenceMs = panel60Ms,
            atMs = t + 100L,
            loadCause = LoadCause.CPU_BOUND,
            sessionGeneration = oldGeneration
        )
        // With no fresh attribution the fallback must never reduce tracker cadence without measured
        // contention, and there is no visual render ladder to fall back to.
        val stepAt = overloadUntilStep(gov, t + 100L, t + 2_500L)
        assertNull("Stale attribution must never trigger a demotion", stepAt)
        assertEquals(PerformanceGovernor.MAX_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)
        assertEquals(DegradationStep.NONE, gov.lastDegradationStep)
        assertTrue(oldCadence < PerformanceGovernor.MAX_TRACKER_CADENCE_HZ)
    }

    @Test
    fun switchUrgencyExpiresWhenTheNewFilterStaysHealthy() {
        val gov = governor(cadenceMs = panel60Ms)
        // Overload the first filter with demonstrated CPU contention.
        gov.reportFrameAttribution(displayCapped = false, cadenceMs = panel60Ms, atMs = 3_100L, loadCause = LoadCause.CPU_BOUND)
        var t = 3_100L
        while (gov.lastDegradationStep == DegradationStep.NONE && t < 9_000L) {
            feed(gov, 50f, t)
            t += 50L
        }
        assertTrue(gov.lastDegradationStep != DegradationStep.NONE)

        val switchAt = t + 100L
        gov.resetForLensSwitch(switchAt, "light")
        // Stay healthy past the bounded urgency window.
        var healthy = switchAt
        while (healthy < switchAt + PerformanceGovernor.SWITCH_URGENCY_WINDOW_MS + 500L) {
            feed(gov, 16.6f, healthy)
            healthy += 100L
        }
        assertEquals(DegradationStep.NONE, gov.lastDegradationStep)

        // Now overload with fresh CPU contention: with the urgency expired, the normal demote delay
        // (1.5 s) applies again.
        gov.reportFrameAttribution(displayCapped = false, cadenceMs = panel60Ms, atMs = healthy, loadCause = LoadCause.CPU_BOUND)
        var t2 = healthy
        while (t2 < healthy + 1_400L) {
            feed(gov, 50f, t2)
            t2 += 50L
        }
        assertEquals(
            "Expired urgency must not pre-seed the demote delay",
            DegradationStep.NONE,
            gov.lastDegradationStep
        )
    }

    // ---------------------------------------------------------------------------------------------
    // GPU-only overload never degrades the tracker or visuals
    // ---------------------------------------------------------------------------------------------

    @Test
    fun inertVisualStepsAreRetiredDuringGpuBoundOverload() {
        val gov = governor(cadenceMs = panel60Ms)
        gov.reportFrameAttribution(false, panel60Ms, 3_100L, LoadCause.GPU_BOUND)

        val stepAt = overloadUntilStep(gov, 3_100L, 9_000L)
        assertNull("A01: GPU-only overload must not trigger any legacy visual or tracker step", stepAt)
        assertEquals(PerformanceGovernor.MAX_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, gov.targetAnalysisSizePx)
        assertEquals(DegradationStep.NONE, gov.lastDegradationStep)
        assertNoLegacyVisualState()
    }

    @Test
    fun cpuBoundOverloadShedsOnlyTrackerCadenceFirst() {
        val gov = governor(cadenceMs = panel60Ms)
        gov.reportFrameAttribution(false, panel60Ms, 3_100L, LoadCause.CPU_BOUND)

        assertNotNull(overloadUntilStep(gov, 3_100L, 9_000L))
        assertEquals(PerformanceGovernor.MID_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, gov.targetAnalysisSizePx)
        assertEquals(DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE, gov.lastDegradationStep)
        assertNoLegacyVisualState()
    }

    // ---------------------------------------------------------------------------------------------
    // GPU vs CPU arbitration and attribution freshness
    // ---------------------------------------------------------------------------------------------

    @Test
    fun gpuBoundNeverStartsWithTrackerCadenceWhileCpuAndTrackerCausesDo() {
        // GPU_BOUND: no demotion at all, tracker and visuals untouched.
        val gpu = governor(cadenceMs = panel60Ms)
        gpu.reportFrameAttribution(false, panel60Ms, 3_100L, LoadCause.GPU_BOUND)
        assertNull(overloadUntilStep(gpu, 3_100L, 9_000L))
        assertEquals(DegradationStep.NONE, gpu.lastDegradationStep)
        assertEquals(PerformanceGovernor.MAX_TRACKER_CADENCE_HZ, gpu.targetTrackerCadenceHz)

        // CPU_BOUND: tracker cadence first.
        val cpu = governor(cadenceMs = panel60Ms)
        cpu.reportFrameAttribution(false, panel60Ms, 3_100L, LoadCause.CPU_BOUND)
        assertNotNull(overloadUntilStep(cpu, 3_100L, 9_000L))
        assertEquals(DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE, cpu.lastDegradationStep)
        assertEquals(PerformanceGovernor.MID_TRACKER_CADENCE_HZ, cpu.targetTrackerCadenceHz)

        // TRACKER_WAIT: tracker cadence first.
        val wait = governor(cadenceMs = panel60Ms)
        wait.reportFrameAttribution(false, panel60Ms, 3_100L, LoadCause.TRACKER_WAIT)
        assertNotNull(overloadUntilStep(wait, 3_100L, 9_000L))
        assertEquals(PerformanceGovernor.MID_TRACKER_CADENCE_HZ, wait.targetTrackerCadenceHz)
        assertNoLegacyVisualState()
    }

    @Test
    fun staleAttributionNeverReducesTrackerCadence() {
        val gov = governor(cadenceMs = panel60Ms)
        // Reported at t=0; by the time the overload evaluates (>= 3100) it is older than 3 s.
        gov.reportFrameAttribution(false, panel60Ms, 0L, LoadCause.CPU_BOUND)
        val stepAt = overloadUntilStep(gov, 3_100L, 9_000L)
        assertNull("Stale attribution must never trigger a demotion", stepAt)
        assertEquals(
            "Stale attribution must not reduce tracker cadence without measured contention",
            PerformanceGovernor.MAX_TRACKER_CADENCE_HZ,
            gov.targetTrackerCadenceHz
        )
        assertEquals(DegradationStep.NONE, gov.lastDegradationStep)
    }

    @Test
    fun unknownAttributionNeverReducesTrackerCadenceWithoutMeasuredContention() {
        val gov = governor(cadenceMs = panel60Ms)
        // No attribution at all: UNKNOWN fallback never degrades.
        val stepAt = overloadUntilStep(gov, 3_100L, 9_000L)
        assertNull(stepAt)
        assertEquals(PerformanceGovernor.MAX_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, gov.targetAnalysisSizePx)
        assertEquals(DegradationStep.NONE, gov.lastDegradationStep)

        // High measured tracker age/cost alone, with the opt-in tracker-cost throttle OFF, is not
        // demonstrated contention: nothing degrades.
        val next = governor(cadenceMs = panel60Ms)
        var t = 3_100L
        while (t < 9_000L && next.lastDegradationStep == DegradationStep.NONE) {
            next.recordFrameDuration(
                durationMs = 50f,
                nowMs = t,
                resultAgeAtRenderMs = 200f,
                conversionMs = 30f,
                inferenceMs = 30f,
                isContinuousRender = true
            )
            t += 50L
        }
        assertEquals(DegradationStep.NONE, next.lastDegradationStep)
        assertEquals(PerformanceGovernor.MAX_TRACKER_CADENCE_HZ, next.targetTrackerCadenceHz)
    }

    @Test
    fun measuredTrackerCostContentionStillDemotesCadenceUnderUnknownAttribution() {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = false,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX,
            enableTrackerCostThrottle = true
        )
        var t = 0L
        gov.reset(nowMs = t)
        // Healthy render, no attribution; measured result age + conversion+inference over threshold.
        var cycle = 0
        while (gov.targetTrackerCadenceHz > PerformanceGovernor.MIN_TRACKER_CADENCE_HZ && cycle < 10) {
            t += PerformanceGovernor.DWELL_WINDOW_MS + 100L
            repeat(40) {
                t += 50L
                gov.recordFrameDuration(
                    durationMs = 12f,
                    nowMs = t,
                    resultAgeAtRenderMs = 200f,
                    conversionMs = 30f,
                    inferenceMs = 30f,
                    isContinuousRender = true
                )
            }
            cycle++
        }
        assertEquals(PerformanceGovernor.MIN_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)
        assertEquals(DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE, gov.lastDegradationStep)
        assertNoLegacyVisualState()
    }

    // ---------------------------------------------------------------------------------------------
    // Overload threshold, display-cap suppression and hysteresis
    // ---------------------------------------------------------------------------------------------

    @Test
    fun sixtyHzOverloadThresholdIsInsideThe30FpsBoundaryAndKeepsDisplayCapSuppression() {
        // No cadence: legacy 40/34 unchanged.
        val legacy = governor()
        assertEquals(PerformanceGovernor.MAX_P95_MS, legacy.maxFrameP95Ms, 0.001f)
        assertEquals(PerformanceGovernor.HEADROOM_P95_MS, legacy.headroomFrameP95Ms, 0.001f)

        // 60 Hz: cadence * 1.9 = 31.67 ms, inside the 33.33 ms 30 FPS boundary.
        val gov = governor(cadenceMs = panel60Ms)
        val expectedMax = panel60Ms * PerformanceGovernor.OVERLOAD_CADENCE_MULTIPLIER
        assertEquals(expectedMax, gov.maxFrameP95Ms, 0.01f)
        assertTrue(gov.maxFrameP95Ms <= 1000f / 30f)
        assertTrue(gov.headroomFrameP95Ms < gov.maxFrameP95Ms)

        // 32 ms (botanical_blush-class) frames are now overload at 60 Hz and drive the tracker step
        // when CPU contention is demonstrated.
        gov.reportFrameAttribution(false, panel60Ms, 3_100L, LoadCause.CPU_BOUND)
        var t = 3_100L
        while (gov.lastDegradationStep == DegradationStep.NONE && t < 9_000L) {
            feed(gov, 32f, t)
            t += 50L
        }
        assertTrue("32 ms frames must be evaluated as overload at 60 Hz", gov.lastDegradationStep != DegradationStep.NONE)

        // Display-capped suppression still wins when the panel itself is the limit.
        val capped = governor(cadenceMs = panel60Ms)
        var t2 = 3_100L
        while (t2 < 7_000L) {
            // Keep the display-capped verdict fresh (it expires after 3 s by design).
            if ((t2 - 3_100L) % 1_000L == 0L) {
                capped.reportFrameAttribution(displayCapped = true, cadenceMs = 40f, atMs = t2)
            }
            feed(capped, 40f, t2)
            t2 += 50L
        }
        assertEquals("A fresh display-capped verdict must suppress demotion", DegradationStep.NONE, capped.lastDegradationStep)
        assertTrue(capped.frameP95SuppressedByDisplayCap)
    }

    @Test
    fun demoteDelayHysteresisIsPreserved() {
        val gov = governor(cadenceMs = panel60Ms)
        gov.reportFrameAttribution(false, panel60Ms, 3_100L, LoadCause.CPU_BOUND)
        // Dwell elapsed at 3100; overload starts there and the 1.5 s demote delay must hold.
        var t = 3_100L
        while (t < 3_100L + PerformanceGovernor.DEMOTE_DELAY_MS - 100L) {
            feed(gov, 50f, t)
            t += 50L
        }
        assertEquals(
            "No step before the 1.5 s demote delay",
            DegradationStep.NONE,
            gov.lastDegradationStep
        )
        val stepAt = overloadUntilStep(gov, t, 3_100L + PerformanceGovernor.DEMOTE_DELAY_MS + 200L)
        assertNotNull("Step must land once the demote delay elapses", stepAt)
    }

    // ---------------------------------------------------------------------------------------------
    // Warm-up reconciliation and recovery
    // ---------------------------------------------------------------------------------------------

    @Test
    fun warmupIgnoresASingleCompileHitchButNotSustainedSlowness() {
        // Single isolated >100 ms hitch during warm-up is ignored.
        val single = governor(cadenceMs = panel60Ms)
        single.resetForLensSwitch(10_000L, "pkg")
        single.reportFrameAttribution(false, panel60Ms, 10_000L, LoadCause.GPU_BOUND)
        feed(single, 150f, 10_050L)
        feed(single, 16.6f, 10_150L, 10)
        assertEquals(DegradationStep.NONE, single.lastDegradationStep)
        assertEquals(1, single.ignoredWarmupHitchCount)

        // Sustained slowness during warm-up is still handled (urgency from the overloaded Lens).
        val sustained = governor(cadenceMs = panel60Ms)
        sustained.reportFrameAttribution(false, panel60Ms, 3_100L, LoadCause.CPU_BOUND)
        var t = 3_100L
        while (sustained.lastDegradationStep == DegradationStep.NONE && t < 9_000L) {
            feed(sustained, 50f, t)
            t += 50L
        }
        val switchAt = t + 100L
        sustained.resetForLensSwitch(switchAt, "heavy")
        sustained.reportFrameAttribution(false, panel60Ms, switchAt, LoadCause.CPU_BOUND)
        val stepAt = overloadUntilStep(sustained, switchAt + 50L, switchAt + 2_500L)
        assertNotNull("Warm-up must not hide sustained slowness", stepAt)
        assertTrue("Warm-up is active at the step", sustained.isInWarmup(stepAt!!))
    }

    @Test
    fun demotedStatePromotesBackOnSustainedHeadroomAfterWarmup() {
        val gov = governor(cadenceMs = panel60Ms)
        gov.reportFrameAttribution(false, panel60Ms, 3_100L, LoadCause.CPU_BOUND)
        assertNotNull(overloadUntilStep(gov, 3_100L, 9_000L))
        assertEquals(PerformanceGovernor.MID_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)
        assertTrue(gov.frameP95DemotionCount >= 1)

        // Reset is a session boundary; re-establish the demoted state via a fresh overload, then
        // recover without resetting.
        var now = 20_000L
        gov.reset(nowMs = now)
        gov.reportFrameAttribution(false, panel60Ms, now + 3_100L, LoadCause.CPU_BOUND)
        assertNotNull(overloadUntilStep(gov, now + 3_100L, now + 9_000L))
        assertTrue(gov.targetTrackerCadenceHz < PerformanceGovernor.MAX_TRACKER_CADENCE_HZ)

        var t = now + 10_000L
        repeat(12) {
            repeat(60) { gov.recordFrameDuration(durationMs = 16.6f, nowMs = t, isContinuousRender = true) }
            t += 8_000L
        }
        assertEquals(
            "Sustained headroom must restore the tracker cadence step",
            PerformanceGovernor.MAX_TRACKER_CADENCE_HZ,
            gov.targetTrackerCadenceHz
        )
        assertTrue(gov.isAtMaxQuality())
    }

    // ---------------------------------------------------------------------------------------------
    // Concurrency
    // ---------------------------------------------------------------------------------------------

    @Test
    fun concurrentSessionResetsAndFrameRecordingStayConsistent() {
        val gov = governor(cadenceMs = panel60Ms)
        val failure = AtomicReference<Throwable?>(null)
        val stop = AtomicBoolean(false)

        val resetter = Thread {
            try {
                var i = 0
                while (!stop.get() && i < 2_000) {
                    val now = 10_000L + i * 10L
                    gov.resetForLensSwitch(now, "pkg_${i % 5}")
                    gov.reportFrameAttribution(false, panel60Ms, now, LoadCause.GPU_BOUND)
                    i++
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        val gl = Thread {
            try {
                var i = 0
                while (!stop.get() && i < 4_000) {
                    gov.recordFrameDuration(
                        durationMs = if (i % 3 == 0) 50f else 16.6f,
                        nowMs = 10_000L + i * 5L,
                        isContinuousRender = true
                    )
                    if (i % 50 == 0) {
                        gov.updateTrackerTelemetry(20f, 30f, 4f, 10f, nowMs = 10_000L + i * 5L)
                    }
                    i++
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        resetter.start()
        gl.start()
        resetter.join(10_000L)
        gl.join(10_000L)
        stop.set(true)

        assertNull("Concurrent reset/record must not throw: ${failure.get()}", failure.get())
        assertTrue(gov.sessionGeneration > 0L)
        assertTrue(gov.targetTrackerCadenceHz in PerformanceGovernor.MIN_TRACKER_CADENCE_HZ..PerformanceGovernor.MAX_TRACKER_CADENCE_HZ)
        assertTrue(gov.targetAnalysisSizePx >= gov.minAnalysisLongEdgePx)
        assertNoLegacyVisualState()
    }

    private fun assertNoLegacyVisualState() {
        val fieldNames = PerformanceGovernor::class.java.declaredFields.map { it.name }.toSet()
        for (legacy in listOf(
            "governorDisableTaa", "governorDisableMsaa", "governorDisableOit",
            "currentTier", "packageMinTier", "tierTransitionCount", "maxTextureSize"
        )) {
            assertFalse("PerformanceGovernor must not retain legacy state '$legacy'", legacy in fieldNames)
        }
        val methodNames = PerformanceGovernor::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse("publishQualityPlan must be retired", "publishQualityPlan" in methodNames)
        assertFalse("setRenderCostApplicability must be retired", "setRenderCostApplicability" in methodNames)
    }
}
