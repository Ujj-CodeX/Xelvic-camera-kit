package com.example

import com.example.engine.governor.DeviceProfile
import com.example.engine.governor.PerformanceGovernor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Category 9 Phase 2 (P2.3) + XACA A01 — device capability profiling.
 *
 * A01 migration: the legacy Tier A/B/C ceiling/tier plane is permanently retired. Recorded GPU
 * facts now influence only the non-tier tracker analysis starting size (an entry GPU starts the next
 * session at [PerformanceGovernor.ANALYSIS_SIZE_LOW_PX]); there is no ceiling that caps promotion
 * and visual appearance is owned exclusively by the pinned `ExecutionPlan` + certified controls.
 *
 * The constraints still under test:
 * - Unknown or modern GPU profiles never lower the tracker analysis starting size.
 * - A recorded profile is never applied retroactively to the current session (D6); it takes effect
 *   on the next session reset.
 * - The tracker can always promote to the full analysis size on sustained headroom.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase2DeviceCapabilityUnitTest {

    // =============================================================================================
    // Classification
    // =============================================================================================

    @Test
    fun classificationRecognisesOnlyKnownWeakFamiliesAsLow() {
        assertEquals(DeviceProfile.GpuClass.LOW, DeviceProfile.classify("Mali-T830", "ARM").gpuClass)
        assertEquals(DeviceProfile.GpuClass.LOW, DeviceProfile.classify("Mali-400 MP", "ARM").gpuClass)
        assertEquals(DeviceProfile.GpuClass.LOW, DeviceProfile.classify("Adreno (TM) 506", "Qualcomm").gpuClass)
        assertEquals(
            DeviceProfile.ProfileSource.GL_PROBE,
            DeviceProfile.classify("Mali-T830", "ARM").source
        )
    }

    @Test
    fun classificationRecognisesKnownModernFamiliesWithoutActingOnThem() {
        assertEquals(DeviceProfile.GpuClass.HIGH, DeviceProfile.classify("Adreno (TM) 640", "Qualcomm").gpuClass)
        assertEquals(DeviceProfile.GpuClass.HIGH, DeviceProfile.classify("Mali-G76", "ARM").gpuClass)
    }

    @Test
    fun anUnrecognisedOrAbsentRendererIsUnknownAndNeverGuessedWeak() {
        assertEquals(DeviceProfile.GpuClass.UNKNOWN, DeviceProfile.classify("Some Unseen Renderer", null).gpuClass)
        assertEquals(DeviceProfile.GpuClass.UNKNOWN, DeviceProfile.classify("", null).gpuClass)

        val absent = DeviceProfile.classify(null, null)
        assertEquals(DeviceProfile.GpuClass.UNKNOWN, absent.gpuClass)
        assertEquals("No context ⇒ FALLBACK source", DeviceProfile.ProfileSource.FALLBACK, absent.source)
        assertEquals(DeviceProfile.UNKNOWN.gpuClass, absent.gpuClass)
    }

    // =============================================================================================
    // No sizing signal ⇒ tracker starting analysis size identical
    // =============================================================================================

    @Test
    fun unknownOrModernProfilesNeverLowerTheStartingAnalysisSize() {
        for (isLowEnd in listOf(true, false)) {
            val gov = PerformanceGovernor(context = null, isLowEndDevice = isLowEnd)
            val startingBefore = gov.capability.startingAnalysisSizePx
            val targetBefore = gov.targetAnalysisSizePx

            gov.applyDeviceProfile(DeviceProfile.UNKNOWN, nowMs = 10_000L)
            gov.applyDeviceProfile(
                DeviceProfile.classify("Adreno (TM) 640", "Qualcomm"),
                nowMs = 10_000L
            )
            gov.applyDeviceProfile(
                DeviceProfile("x", "y", DeviceProfile.GpuClass.MID, DeviceProfile.ProfileSource.GL_PROBE),
                nowMs = 10_000L
            )

            assertEquals("lowEnd=$isLowEnd: starting analysis size must not move", startingBefore, gov.capability.startingAnalysisSizePx)
            assertEquals("lowEnd=$isLowEnd: current analysis target must not move", targetBefore, gov.targetAnalysisSizePx)
            assertLegacyTierPlaneRetired()
        }
    }

    // =============================================================================================
    // Profile recording is non-destructive and session-scoped
    // =============================================================================================

    @Test
    fun aWeakGpuProfileRecordsGpuClassWithoutImposingACeiling() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        assertEquals(DeviceProfile.GpuClass.UNKNOWN, gov.capability.gpuClass)

        gov.applyDeviceProfile(weakProfile("Mali-T830"), nowMs = 10_000L)
        assertEquals(DeviceProfile.GpuClass.LOW, gov.capability.gpuClass)
        assertEquals(
            "A LOW GPU profile must not change the starting analysis size",
            PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX,
            gov.capability.startingAnalysisSizePx
        )

        // A later, better report simply updates the recorded class; there is no one-way ceiling.
        gov.applyDeviceProfile(
            DeviceProfile.classify("Adreno (TM) 640", "Qualcomm"),
            nowMs = 20_000L
        )
        assertEquals(DeviceProfile.GpuClass.HIGH, gov.capability.gpuClass)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, gov.capability.startingAnalysisSizePx)
        assertLegacyTierPlaneRetired()
    }

    @Test
    fun aProfileNeverRetroactivelyRewritesTheCurrentSessionTrackerSizing() {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = false,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, gov.targetAnalysisSizePx)

        gov.applyDeviceProfile(weakProfile("Mali-T830"), nowMs = 10_000L)
        assertEquals(
            "Load state must not be rewritten mid-session (D6)",
            PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX,
            gov.targetAnalysisSizePx
        )

        // An entry GPU profile lowers the next session's starting analysis size.
        gov.applyDeviceProfile(
            DeviceProfile.classify("Adreno (TM) 613", "Qualcomm"),
            nowMs = 20_000L
        )
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.capability.startingAnalysisSizePx)
        assertEquals(
            "Current session analysis target is still untouched",
            PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX,
            gov.targetAnalysisSizePx
        )
    }

    @Test
    fun capabilitySurvivesResetSoSwitchingLensCannotLoseIt() {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = false,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        gov.applyDeviceProfile(
            DeviceProfile.classify("Adreno (TM) 613", "Qualcomm"),
            nowMs = 10_000L
        )

        gov.reset(nowMs = 20_000L)

        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.capability.startingAnalysisSizePx)
        assertEquals(
            "A reset re-derives the tracker target from the capability plane",
            PerformanceGovernor.ANALYSIS_SIZE_LOW_PX,
            gov.targetAnalysisSizePx
        )
    }

    // =============================================================================================
    // Promotion and "max quality"
    // =============================================================================================

    @Test
    fun promotionReachesMaxQualityOnAnEntryDevice() {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = true,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        gov.applyDeviceProfile(weakProfile("Adreno (TM) 506"), nowMs = 10_000L)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.targetAnalysisSizePx)

        driveSustainedHeadroom(gov, startMs = 10_000L, windows = 12, windowMs = 8_000L)

        assertEquals(
            "The tracker must be able to promote to the full analysis size on sustained headroom",
            PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX,
            gov.targetAnalysisSizePx
        )
        assertEquals(PerformanceGovernor.MAX_TRACKER_CADENCE_HZ, gov.targetTrackerCadenceHz)
        assertTrue(
            "At full analysis size and max cadence the device is at its max quality",
            gov.isAtMaxQuality()
        )
        assertEquals(-1L, gov.timeToPromotionMs(120_000L))
    }

    @Test
    fun hudReportsMaxQualityRatherThanALegacyCeiling() {
        val gov = PerformanceGovernor(
            context = null,
            isLowEndDevice = true,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        )
        gov.applyDeviceProfile(weakProfile("Adreno (TM) 506"), nowMs = 10_000L)
        driveSustainedHeadroom(gov, startMs = 10_000L, windows = 12, windowMs = 8_000L)

        val promo = gov.formatHudPromotionStatus(120_000L)
        assertTrue("A device at max quality must say promo=max: $promo", promo.contains("promo=max"))
        assertFalse("Legacy ceiling wording must be retired: $promo", promo.contains("ceiling="))

        val summary = gov.formatHudGovernorSummary(120_000L)
        assertTrue("The summary must keep the ordinary fields: $summary", summary.contains("Gov: "))
        assertFalse("Legacy ceiling note must be retired: $summary", summary.contains("ceiling="))
        assertFalse("Legacy contentFloor note must be retired: $summary", summary.contains("contentFloor="))
    }

    @Test
    fun legacyContentFloorAndTierStateAreRetired() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        assertLegacyTierPlaneRetired()
        val summary = gov.formatHudGovernorSummary(11_000L)
        assertTrue(summary.contains("Gov: "))
        assertFalse(summary.contains("tier"))
    }

    // =============================================================================================
    // Helpers
    // =============================================================================================

    private fun weakProfile(renderer: String) = DeviceProfile(
        renderer = renderer,
        vendor = "test",
        gpuClass = DeviceProfile.GpuClass.LOW,
        source = DeviceProfile.ProfileSource.GL_PROBE
    )

    private fun assertLegacyTierPlaneRetired() {
        val fieldNames = PerformanceGovernor::class.java.declaredFields.map { it.name }.toSet()
        for (legacy in listOf("currentTier", "packageMinTier", "ceilingTier", "startingTier")) {
            assertFalse("PerformanceGovernor must not retain legacy tier state '$legacy'", legacy in fieldNames)
        }
        val methodNames = PerformanceGovernor::class.java.declaredMethods.map { it.name }.toSet()
        for (legacy in listOf("composeEffectiveTier", "maxAttainableTier", "contentFloorCapNote", "publishQualityPlan")) {
            assertFalse("PerformanceGovernor must not retain legacy tier API '$legacy'", legacy in methodNames)
        }
        val capabilityFields = PerformanceGovernor.DeviceCapability::class.java.declaredFields.map { it.name }.toSet()
        for (legacy in listOf("startingTier", "ceilingTier", "startingTextureMaxSize", "ceilingTextureMaxSize")) {
            assertFalse("DeviceCapability must not retain legacy field '$legacy'", legacy in capabilityFields)
        }
    }

    /**
     * Feeds healthy frames for [windows] windows of [windowMs] so every dwell and headroom timer
     * elapses, promoting as far as the tracker policy allows. 20 ms frames sit well under the
     * promotion headroom, so this drives promotion and never demotion.
     */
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
