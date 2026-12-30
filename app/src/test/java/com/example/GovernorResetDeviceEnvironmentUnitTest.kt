package com.example

import android.content.ComponentCallbacks2
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capture.FrameClock
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.ThermalMonitor
import com.example.engine.pkg.Compiler
import com.example.engine.render.XelvicGlSurfaceView
import com.example.engine.scene.CompiledEffect
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 9 Phase 0 — session-reset contracts.
 *
 * A package switch calls `PerformanceGovernor.reset()`. That reset must discard **session** state (the
 * degradation ladder, hysteresis timers, back-off counters) while preserving the two things that
 * describe the **device** rather than the session:
 *
 *  - the **capability plane**, so a reset can never place the runtime tier above what the hardware
 *    measured — a Lens switch must not be a way to escape a low-end classification; and
 *  - the **active thermal and memory-pressure latches**, because loading a different Lens does not cool
 *    the SoC or free RAM. Clearing them here would let a freshly loaded Lens restart at full quality on
 *    a device that is actively throttling or starved, which is precisely when restraint matters most.
 *
 * Memory pressure is released at its real boundary instead — `CameraController.onResume()` on
 * foreground — which is the only point at which the device's memory situation has actually changed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GovernorResetDeviceEnvironmentUnitTest {

    @Test
    fun resetPreservesTheCapabilityPlaneAndNeverExceedsItOnALowEndDevice() {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = true,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        assertEquals(
            PerformanceGovernor.ANALYSIS_SIZE_LOW_PX,
            gov.capability.startingAnalysisSizePx
        )

        // A reset re-derives tracker sizing from the capability plane.
        gov.reset(nowMs = 10_000L)
        assertEquals(
            "A reset must re-derive the tracker target from the capability plane",
            PerformanceGovernor.ANALYSIS_SIZE_LOW_PX,
            gov.targetAnalysisSizePx
        )
        assertEquals(PerformanceGovernor.MAX_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)

        // The capability plane itself is immutable and cannot be widened by a reset.
        assertTrue(gov.capability.isLowEndDevice)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.capability.startingAnalysisSizePx)
        // A01: the legacy tier plane no longer exists.
        val fields = PerformanceGovernor.DeviceCapability::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("startingTier" in fields)
        assertFalse("ceilingTier" in fields)
        assertFalse("startingTextureMaxSize" in fields)
        assertFalse("ceilingTextureMaxSize" in fields)
    }

    @Test
    fun resetPreservesAnActiveMemoryPressureLatch() {
        val monitor = ThermalMonitor(context = null)
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false, thermalMonitor = monitor)
        gov.reset(nowMs = 10_000L)

        monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, lowMemory = true)
        assertTrue("Precondition: pressure must be latched", gov.isMemoryPressured)
        assertTrue(monitor.isMemoryPressured)

        gov.reset(nowMs = 20_000L)

        assertTrue(
            "A Lens switch does not free RAM: the memory-pressure latch must survive the reset",
            gov.isMemoryPressured
        )
        assertTrue(
            "The monitor's authoritative latch must be untouched too",
            monitor.isMemoryPressured
        )
    }

    @Test
    fun resetPreservesAnElevatedThermalStatus() {
        val monitor = ThermalMonitor(context = null)
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false, thermalMonitor = monitor)
        gov.reset(nowMs = 10_000L)

        monitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_SEVERE)
        assertEquals(ThermalMonitor.THERMAL_STATUS_SEVERE, gov.thermalStatus)

        gov.reset(nowMs = 20_000L)

        assertEquals(
            "A Lens switch does not cool the device: thermal status must survive the reset",
            ThermalMonitor.THERMAL_STATUS_SEVERE,
            gov.thermalStatus
        )
        assertTrue(monitor.isThermalSevere())
    }

    @Test
    fun resetStillDiscardsSessionState() {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = false,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        var now = 10_000L
        gov.reset(nowMs = now)

        var steps = 0
        while ((gov.targetTrackerCadenceHz > PerformanceGovernor.MIN_TRACKER_CADENCE_HZ ||
                gov.targetAnalysisSizePx > PerformanceGovernor.ANALYSIS_SIZE_LOW_PX) && steps < 12
        ) {
            now += PerformanceGovernor.DWELL_WINDOW_MS + 100L
            repeat(20) { gov.recordFrameDuration(durationMs = 45.0f, nowMs = now) }
            now += PerformanceGovernor.DEMOTE_DELAY_MS + 100L
            gov.reportFrameAttribution(
                displayCapped = false,
                cadenceMs = Float.NaN,
                atMs = now,
                loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
            )
            gov.recordFrameDuration(durationMs = 45.0f, nowMs = now)
            steps++
        }
        assertTrue(
            "Precondition: session tracker must be demoted",
            gov.targetTrackerCadenceHz == PerformanceGovernor.MIN_TRACKER_CADENCE_HZ &&
                gov.targetAnalysisSizePx == PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )

        gov.reset(nowMs = now)

        // Session state — this is what a reset is for.
        assertEquals(PerformanceGovernor.DegradationStep.NONE, gov.lastDegradationStep)
        assertEquals("none", gov.lastTransitionReason)
        assertEquals(PerformanceGovernor.MAX_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, gov.targetAnalysisSizePx)
    }

    @Test
    fun foregroundBoundaryStillReleasesMemoryPressure() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val monitor = ThermalMonitor(context = null)
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false, thermalMonitor = monitor)
        gov.reset(nowMs = 10_000L)
        monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, lowMemory = true)
        assertTrue(gov.isMemoryPressured)

        // The documented release point: device memory genuinely changed state at the foreground.
        monitor.clearMemoryPressure()

        assertFalse(gov.isMemoryPressured)
        assertFalse(monitor.isMemoryPressured)
    }

    @Test
    fun aPackageSwitchThroughTheViewPreservesPressureAndCapability() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = XelvicGlSurfaceView(context)
        val gov = view.governor

        val effectA = compile(manifest("com.xelvic.test.phase0.reset_a"))
        val effectB = compile(manifest("com.xelvic.test.phase0.reset_b"))

        view.activeEffect = effectA
        gov.reset(nowMs = FrameClock.elapsedRealtimeNs() / 1_000_000L)

        // The device is hot and starved, then the user switches Lens.
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_MODERATE)
        gov.thermalMonitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, lowMemory = true)
        assertTrue(gov.isMemoryPressured)

        view.activeEffect = effectB

        assertTrue(
            "Switching Lens must not forget that the device is under memory pressure",
            gov.isMemoryPressured
        )
        assertEquals(
            "Switching Lens must not forget that the device is thermally throttled",
            ThermalMonitor.THERMAL_STATUS_MODERATE,
            gov.thermalStatus
        )
        assertEquals(PerformanceGovernor.MAX_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)
        assertEquals(
            "Tracker sizing after reset is re-derived from the capability plane and analysis floor",
            maxOf(gov.capability.startingAnalysisSizePx, gov.minAnalysisLongEdgePx),
            gov.targetAnalysisSizePx
        )
    }

    // ---------------------------------------------------------------------------------------------
    // W11 — sustained-clearance recovery
    // ---------------------------------------------------------------------------------------------

    /**
     * A monitor on a controllable clock, exercised exactly as production does: the clock advances and
     * `evaluateMemoryRecovery()` reads it, rather than the test passing its own timestamps in.
     */
    private class FakeClock(var now: Long = 0L) {
        fun advance(ms: Long): Long {
            now += ms
            return now
        }
    }

    private fun monitorOn(
        clock: FakeClock,
        memory: () -> ThermalMonitor.DeviceMemoryState? = { null }
    ): ThermalMonitor {
        val monitor = ThermalMonitor(context = null)
        monitor.configureRecoveryForTests(clock = { clock.now }, memoryState = memory)
        return monitor
    }

    /** Above the recovery fraction of a 4 GB device: 800 MB free. */
    private fun healthy(availableMb: Long = 800L) = ThermalMonitor.DeviceMemoryState(
        lowMemory = false,
        availableBytes = availableMb * 1024L * 1024L,
        totalBytes = 4096L * 1024L * 1024L
    )

    /**
     * The recovery path that did not exist. A latched flag must clear once the platform shows
     * sustained clearance — no pressure trim, `lowMemory` clear, available RAM above the floor — for
     * the whole window. This is the mechanism the nine capture sets had no evidence of.
     */
    @Test
    fun aLatchClearsOnlyAfterTheSustainedClearanceWindow() {
        val clock = FakeClock()
        val monitor = monitorOn(clock, memory = { healthy() })
        monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertTrue(monitor.isMemoryPressured)

        // One millisecond short of the window: still latched.
        clock.advance(ThermalMonitor.SUSTAINED_CLEARANCE_MS - 1)
        assertFalse("a window short of the threshold is not clearance", monitor.evaluateMemoryRecovery())
        assertTrue(monitor.isMemoryPressured)

        // The window completes: the latch releases.
        clock.advance(1)
        assertTrue(monitor.evaluateMemoryRecovery())
        assertFalse(monitor.isMemoryPressured)
    }

    /**
     * The negative control that makes the window meaningful: a platform still short of RAM must not
     * release the latch, however long it stays quiet. Without this the recovery would be a timer that
     * walks a genuinely pressured device back to full quality.
     */
    @Test
    fun aPlatformStillShortOfRamNeverClearsTheLatch() {
        val clock = FakeClock()
        // 2 % of 4 GB free — below the recovery fraction.
        val monitor = monitorOn(clock, memory = {
            ThermalMonitor.DeviceMemoryState(false, 80L * 1024L * 1024L, 4096L * 1024L * 1024L)
        })
        monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)

        repeat(10) {
            clock.advance(ThermalMonitor.SUSTAINED_CLEARANCE_MS)
            assertFalse(monitor.evaluateMemoryRecovery())
        }
        assertTrue("low available RAM must hold the latch", monitor.isMemoryPressured)
    }

    /** `lowMemory = true` is the platform's own assertion of pressure; it vetoes recovery outright. */
    @Test
    fun thePlatformsLowMemoryFlagVetoesRecovery() {
        val clock = FakeClock()
        val monitor = monitorOn(clock, memory = {
            ThermalMonitor.DeviceMemoryState(true, 900L * 1024L * 1024L, 4096L * 1024L * 1024L)
        })
        monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        repeat(5) {
            clock.advance(ThermalMonitor.SUSTAINED_CLEARANCE_MS)
            assertFalse(monitor.evaluateMemoryRecovery())
        }
        assertTrue(monitor.isMemoryPressured)
    }

    /** A fresh pressure trim restarts the window, so sparse trims cannot accrue clearance between them. */
    @Test
    fun aNewPressureTrimRestartsTheClearanceWindow() {
        val clock = FakeClock()
        val monitor = monitorOn(clock, memory = { healthy() })
        monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)

        clock.advance(ThermalMonitor.SUSTAINED_CLEARANCE_MS / 2)
        assertFalse(monitor.evaluateMemoryRecovery())

        // The device is trimmed again — the anchor must move to this instant.
        monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        clock.advance(ThermalMonitor.SUSTAINED_CLEARANCE_MS / 2)
        assertFalse("a trim inside the window restarts it", monitor.evaluateMemoryRecovery())

        clock.advance(ThermalMonitor.SUSTAINED_CLEARANCE_MS)
        assertTrue(monitor.evaluateMemoryRecovery())
    }

    /** No platform read means no corroboration, so no recovery — never an optimistic default. */
    @Test
    fun withoutAPlatformMemoryReadTheLatchIsHeld() {
        val clock = FakeClock()
        val monitor = monitorOn(clock, memory = { null })
        monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        repeat(5) {
            clock.advance(ThermalMonitor.SUSTAINED_CLEARANCE_MS)
            assertFalse(monitor.evaluateMemoryRecovery())
        }
        assertTrue(monitor.isMemoryPressured)
    }

    /**
     * The governor must reach the latch through its own evaluation, so recovery is a device fact that
     * the policy observes — and it must promote afterwards, which is the behaviour no capture showed.
     */
    @Test
    fun theGovernorReleasesTheLatchAndThenPromotesAfterSustainedClearance() {
        val clock = FakeClock()
        val monitor = monitorOn(clock, memory = { healthy() })
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = false,
            thermalMonitor = monitor,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        gov.reset(nowMs = 0L)

        monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        gov.recordFrameDuration(durationMs = 45f, nowMs = clock.now)
        assertTrue(gov.isMemoryPressured)

        // Under memory pressure with demonstrated CPU/tracker contention, only the tracker safety
        // knobs degrade; authored visuals are never touched.
        repeat(12) {
            clock.advance(PerformanceGovernor.DWELL_WINDOW_MS + 100L)
            monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            gov.reportFrameAttribution(
                displayCapped = false,
                cadenceMs = Float.NaN,
                atMs = clock.now,
                loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
            )
            repeat(20) { gov.recordFrameDuration(durationMs = 45f, nowMs = clock.now) }
            clock.advance(PerformanceGovernor.DEMOTE_DELAY_MS + 100L)
            monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            gov.reportFrameAttribution(
                displayCapped = false,
                cadenceMs = Float.NaN,
                atMs = clock.now,
                loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
            )
            gov.recordFrameDuration(durationMs = 45f, nowMs = clock.now)
        }
        val degradedCadence = gov.targetTrackerCadenceHz
        assertTrue(
            "precondition: the tracker must be degraded under pressure + contention",
            degradedCadence < PerformanceGovernor.MAX_TRACKER_CADENCE_HZ
        )
        assertTrue("precondition: the latch is still held", gov.isMemoryPressured)
        val legacyFields = PerformanceGovernor::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("governorDisableTaa" in legacyFields)
        assertFalse("governorDisableMsaa" in legacyFields)
        assertFalse("governorDisableOit" in legacyFields)

        // The trims stop and the platform shows clearance. Enough wall time to clear both the
        // sustained window and the promotion back-off schedule (up to 30 s).
        repeat(600) {
            clock.advance(100L)
            gov.recordFrameDuration(durationMs = 16.6f, nowMs = clock.now)
        }
        assertFalse("the release must reach the governor", gov.isMemoryPressured)
        assertTrue(
            "with the latch cleared the governor must promote the tracker back ($degradedCadence -> ${gov.targetTrackerCadenceHz})",
            gov.targetTrackerCadenceHz > degradedCadence
        )
    }

    /**
     * A Lens switch during clearance must not clear the latch — the session reset preserves
     * device-environment latches, and recovery remains a device fact measured by the monitor.
     */
    @Test
    fun aLensSwitchDoesNotClearAPressureLatchAwaitingRecovery() {
        val clock = FakeClock()
        val monitor = monitorOn(clock, memory = { healthy() })
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false, thermalMonitor = monitor)
        gov.reset(nowMs = 0L)
        monitor.reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertTrue(gov.isMemoryPressured)

        gov.reset(nowMs = 5_000L)
        assertTrue("a reset must not release the latch", gov.isMemoryPressured)
        assertTrue(monitor.isMemoryPressured)
    }

    private fun compile(manifest: JSONObject): CompiledEffect = Compiler.compile(manifest, File("."))

    private fun manifest(packageId: String): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "$packageId",
          "name": "Reset contract",
          "version": "1.0.0",
          "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
          "materials": { "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } } },
          "nodes": [ { "id": "sprite", "type": "sprite", "anchor": "eye_left",
            "asset": "tex", "material": "mat" } ]
        }
        """.trimIndent()
    )
}
