package com.example

import com.example.engine.governor.DeviceProfile
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.ThermalMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Low-end performance correction — WS-1: entry-device capability classification.
 *
 * XACA A01 migration: the legacy Tier A/B/C selector/ceiling is permanently retired. Device
 * classification now selects only the non-tier tracker analysis starting size (entry devices and
 * positively matched entry GPUs start at [PerformanceGovernor.ANALYSIS_SIZE_LOW_PX]) while the
 * tracker can still promote to the full analysis size on sustained headroom. Visual appearance is
 * owned exclusively by the pinned `ExecutionPlan` + certified runtime controls.
 *
 * Also pins the 4 GB-class RAM byte boundary and exact-token GPU matching (no broad family prefixes).
 */
class Category9LowEndWs1DeviceClassificationUnitTest {

    // ---------------------------------------------------------------------------------------------
    // RAM boundary and entry classification
    // ---------------------------------------------------------------------------------------------

    @Test
    fun ramBoundaryIsFourGbClassBytesAndIndependentOfCoreCount() {
        // POCO 23076PC4BI fixture: 3,563,040 KiB usable RAM, 8 cores, Adreno 613 — previously missed
        // by the 3.6e9-byte threshold and classified capable.
        assertTrue(
            ThermalMonitor.isEntryDevice(
                totalRamBytes = 3_648_552_960L,
                cores = 8,
                isLowRamDevice = false
            )
        )
        // Boundary is inclusive at 4 GB-class usable RAM.
        assertTrue(ThermalMonitor.isEntryDevice(4_000_000_000L, 8, false))
        assertFalse(ThermalMonitor.isEntryDevice(4_000_000_001L, 8, false))
        // A 6 GB+ / 8-core device stays capable.
        assertFalse(ThermalMonitor.isEntryDevice(6_000_000_000L, 8, false))
        // Low core count and the platform low-RAM flag remain entry signals.
        assertTrue(ThermalMonitor.isEntryDevice(8_000_000_000L, 4, false))
        assertTrue(ThermalMonitor.isEntryDevice(8_000_000_000L, 8, true))
        // Unreadable RAM is not treated as low.
        assertFalse(ThermalMonitor.isEntryDevice(-1L, 8, false))
    }

    // ---------------------------------------------------------------------------------------------
    // GPU family classification
    // ---------------------------------------------------------------------------------------------

    @Test
    fun entryTierGpusMatchExactTokensNotTheBroadAdreno6OrMaliGPrefix() {
        for (renderer in listOf(
            "Adreno (TM) 610", "Adreno (TM) 613", "Adreno (TM) 619",
            "Mali-G57 MC2", "Mali-G52", "Mali-G51", "Mali-G31"
        )) {
            assertEquals(
                "$renderer must be ENTRY, not HIGH",
                DeviceProfile.GpuClass.ENTRY,
                DeviceProfile.classify(renderer, null).gpuClass
            )
        }
        // Renderers that previously fell under the broad "adreno (tm) 6" / "mali-g" prefixes but are
        // not on any explicit list must be UNKNOWN (no action), never HIGH.
        assertEquals(DeviceProfile.GpuClass.UNKNOWN, DeviceProfile.classify("Adreno (TM) 615", "Qualcomm").gpuClass)
        assertEquals(DeviceProfile.GpuClass.UNKNOWN, DeviceProfile.classify("Mali-G71", "ARM").gpuClass)
        assertEquals(DeviceProfile.GpuClass.UNKNOWN, DeviceProfile.classify("Some Unseen Renderer", null).gpuClass)
    }

    @Test
    fun capableAndWeakFamiliesKeepTheirExplicitClassification() {
        for (renderer in listOf("Adreno (TM) 640", "Adreno (TM) 660", "Adreno (TM) 750", "Adreno (TM) 830", "Mali-G76", "Mali-G610")) {
            assertEquals(DeviceProfile.GpuClass.HIGH, DeviceProfile.classify(renderer, null).gpuClass)
        }
        for (renderer in listOf("Mali-T830", "Mali-400 MP", "Adreno (TM) 506", "PowerVR Rogue GE8100")) {
            assertEquals(DeviceProfile.GpuClass.LOW, DeviceProfile.classify(renderer, null).gpuClass)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Entry starting analysis size vs full analysis size attainable
    // ---------------------------------------------------------------------------------------------

    @Test
    fun entryDeviceStartsAtLowAnalysisAndKeepsHighAnalysisAttainable() {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = true,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.capability.startingAnalysisSizePx)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.targetAnalysisSizePx)
        assertFalse("entry device starts below full analysis size", gov.isAtMaxQuality())

        driveSustainedHeadroom(gov, startMs = 10_000L, windows = 12, windowMs = 8_000L)

        assertEquals(
            "An entry device must be able to promote to full analysis size on sustained headroom",
            PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX,
            gov.targetAnalysisSizePx
        )
        assertEquals(PerformanceGovernor.MAX_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)
        assertTrue(gov.isAtMaxQuality())
    }

    @Test
    fun entryGpuProfileSelectsStartingAnalysisSizeWithoutRewritingCurrentSession() {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = false,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, gov.capability.startingAnalysisSizePx)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, gov.targetAnalysisSizePx)

        gov.applyDeviceProfile(
            DeviceProfile.classify("Adreno (TM) 613", "Qualcomm"),
            nowMs = 10_000L
        )

        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.capability.startingAnalysisSizePx)
        assertEquals(
            "The current session's tracker sizing is not rewritten mid-session (D6)",
            PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX,
            gov.targetAnalysisSizePx
        )

        // The next session reset starts at the low analysis size; promotion can still reach 320.
        gov.reset(nowMs = 20_000L)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.targetAnalysisSizePx)
        driveSustainedHeadroom(gov, startMs = 30_000L, windows = 12, windowMs = 8_000L)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, gov.targetAnalysisSizePx)
        assertTrue(gov.isAtMaxQuality())
    }

    @Test
    fun weakGpuProfileDoesNotImposeATierCeilingOrAlterPlanOwnedVisualState() {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = true,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        gov.applyDeviceProfile(weakProfile("Adreno (TM) 506"), nowMs = 10_000L)
        assertEquals(DeviceProfile.GpuClass.LOW, gov.capability.gpuClass)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.capability.startingAnalysisSizePx)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.targetAnalysisSizePx)

        // A later capable GPU probe cannot raise or lower a non-existent tier ceiling; the tracker
        // policy remains the sole device-driven sizing authority.
        gov.applyDeviceProfile(DeviceProfile.classify("Adreno (TM) 640", "Qualcomm"), nowMs = 20_000L)
        assertEquals(DeviceProfile.GpuClass.HIGH, gov.capability.gpuClass)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.targetAnalysisSizePx)
        assertLegacyTierStateRetired()
    }

    @Test
    fun legacyTierAndContentFloorStateAreRetired() {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = true,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        assertLegacyTierStateRetired()
        gov.reset(nowMs = 10_000L)
        // Reset restores the device-level starting analysis size; there is no package tier floor.
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.capability.startingAnalysisSizePx)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.targetAnalysisSizePx)
        assertNull(CompiledEffectTierProbe.minTierField())
    }

    @Test
    fun capableDeviceBehaviourIsUnchanged() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        val before = gov.capability.startingAnalysisSizePx
        gov.applyDeviceProfile(DeviceProfile.classify("Adreno (TM) 640", "Qualcomm"), nowMs = 10_000L)
        gov.applyDeviceProfile(DeviceProfile.UNKNOWN, nowMs = 10_000L)
        assertEquals(before, gov.capability.startingAnalysisSizePx)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, gov.targetAnalysisSizePx)
        assertEquals(PerformanceGovernor.MAX_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)
        assertTrue(gov.isAtMaxQuality())
    }

    private fun assertLegacyTierStateRetired() {
        val fieldNames = PerformanceGovernor::class.java.declaredFields.map { it.name }.toSet()
        for (legacy in listOf("currentTier", "packageMinTier", "activeTier", "tierOverrides", "ceilingTier")) {
            assertFalse("PerformanceGovernor must not retain legacy tier state '$legacy'", legacy in fieldNames)
        }
        val methodNames = PerformanceGovernor::class.java.declaredMethods.map { it.name }.toSet()
        for (legacy in listOf("composeEffectiveTier", "maxAttainableTier", "publishQualityPlan", "currentQualityPlan")) {
            assertFalse("PerformanceGovernor must not retain legacy tier API '$legacy'", legacy in methodNames)
        }
    }

    private object CompiledEffectTierProbe {
        fun minTierField(): java.lang.reflect.Field? =
            com.example.engine.scene.CompiledEffect::class.java.declaredFields
                .firstOrNull { it.name == "minTier" }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun weakProfile(renderer: String) = DeviceProfile(
        renderer = renderer,
        vendor = "test",
        gpuClass = DeviceProfile.GpuClass.LOW,
        source = DeviceProfile.ProfileSource.GL_PROBE
    )

    private fun driveSustainedHeadroom(
        gov: PerformanceGovernor,
        startMs: Long,
        windows: Int,
        windowMs: Long
    ) {
        gov.reset(nowMs = startMs)
        var now = startMs
        repeat(windows) {
            now += windowMs
            repeat(60) {
                gov.recordFrameDuration(
                    durationMs = 20.0f,
                    nowMs = now,
                    isContinuousRender = true
                )
            }
        }
    }
}
