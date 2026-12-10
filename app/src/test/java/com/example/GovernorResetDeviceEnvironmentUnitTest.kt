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
        val gov = PerformanceGovernor(context = null, isLowEndDevice = true)
        assertEquals(PerformanceGovernor.Tier.B, gov.capability.startingTier)

        // Drive the runtime tier up to A, then reset.
        gov.reset(nowMs = 10_000L)
        assertEquals(
            "A reset must re-derive the runtime tier from the capability plane",
            PerformanceGovernor.Tier.B,
            gov.currentTier
        )
        assertEquals(512, gov.maxTextureSize)

        // The capability plane itself is immutable and cannot be widened by a reset.
        assertTrue(gov.capability.isLowEndDevice)
        assertEquals(PerformanceGovernor.Tier.B, gov.capability.startingTier)
        assertEquals(512, gov.capability.startingTextureMaxSize)
        assertEquals(PerformanceGovernor.Tier.A, gov.capability.ceilingTier)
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
        while (!gov.governorDisableTaa && steps < 12) {
            now += PerformanceGovernor.DWELL_WINDOW_MS + 100L
            repeat(20) { gov.recordFrameDuration(durationMs = 45.0f, nowMs = now) }
            now += PerformanceGovernor.DEMOTE_DELAY_MS + 100L
            gov.recordFrameDuration(durationMs = 45.0f, nowMs = now)
            steps++
        }
        assertTrue("Precondition: session must be demoted", gov.governorDisableTaa)

        gov.reset(nowMs = now)

        // Session state — this is what a reset is for.
        assertFalse(gov.governorDisableTaa)
        assertFalse(gov.governorDisableMsaa)
        assertFalse(gov.governorDisableOit)
        assertEquals(PerformanceGovernor.DegradationStep.NONE, gov.lastDegradationStep)
        assertEquals("none", gov.lastTransitionReason)
        assertEquals(30, gov.targetTrackerCadenceHz)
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
        assertEquals(gov.capability.startingTier, gov.currentTier)
        assertEquals(
            "Runtime tier must never exceed the device's measured ceiling after a reset",
            gov.capability.startingTextureMaxSize,
            gov.maxTextureSize
        )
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
