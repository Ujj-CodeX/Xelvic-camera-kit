package com.example

import com.example.engine.governor.DeviceProfile
import com.example.engine.governor.PerformanceGovernor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Category 9 Phase 2 (P2.3) — device capability profiling and the ceiling/promotion trap.
 *
 * The constraints under test:
 *
 * - **No signal changes nothing.** A null context, an unrecognised renderer, or a recognised
 *   modern one must leave the capability plane byte-identical to today. That is why the three
 *   existing ceiling assertions (Preload Step 6, Reset Environment, E1) pass unmodified: headless
 *   governors never see a GL string.
 * - **The refinement is one-way.** A weak GPU lowers the ceiling to B and nothing raises it again.
 * - **The trap is closed in both halves.** The ladder stops at the ceiling, `isAtMaxQuality` agrees
 *   with the composed tier, and the HUD says "ceiling", not "max", when a device cannot reach A.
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
    // No signal ⇒ capability identical
    // =============================================================================================

    @Test
    fun anUnknownProfileLeavesTheCapabilityPlaneIdentical() {
        for (isLowEnd in listOf(true, false)) {
            val gov = PerformanceGovernor(context = null, isLowEndDevice = isLowEnd)
            val before = gov.capability
            val tierBefore = gov.currentTier

            gov.applyDeviceProfile(DeviceProfile.UNKNOWN, nowMs = 10_000L)
            gov.applyDeviceProfile(
                DeviceProfile.classify("Adreno (TM) 640", "Qualcomm"),
                nowMs = 10_000L
            )
            gov.applyDeviceProfile(
                DeviceProfile("x", "y", DeviceProfile.GpuClass.MID, DeviceProfile.ProfileSource.GL_PROBE),
                nowMs = 10_000L
            )

            assertEquals("lowEnd=$isLowEnd: capability must not move", before, gov.capability)
            assertEquals(tierBefore, gov.currentTier)
            assertEquals(PerformanceGovernor.Tier.A, gov.capability.ceilingTier)
        }
    }

    // =============================================================================================
    // One-way refinement
    // =============================================================================================

    @Test
    fun aWeakGpuLowersTheCeilingAndNothingRaisesItAgain() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        assertEquals(PerformanceGovernor.Tier.A, gov.capability.ceilingTier)

        gov.applyDeviceProfile(weakProfile("Mali-T830"), nowMs = 10_000L)
        assertEquals(PerformanceGovernor.Tier.B, gov.capability.ceilingTier)
        assertEquals(
            "Everything except the ceiling must be untouched",
            1024,
            gov.capability.ceilingTextureMaxSize
        )
        assertEquals(PerformanceGovernor.Tier.A, gov.capability.startingTier)

        // A later, better report cannot widen it.
        gov.applyDeviceProfile(
            DeviceProfile.classify("Adreno (TM) 640", "Qualcomm"),
            nowMs = 20_000L
        )
        assertEquals(PerformanceGovernor.Tier.B, gov.capability.ceilingTier)

        // Applying the same weak profile again is idempotent.
        gov.applyDeviceProfile(weakProfile("Mali-T830"), nowMs = 30_000L)
        assertEquals(PerformanceGovernor.Tier.B, gov.capability.ceilingTier)
    }

    @Test
    fun aWeakGpuNeverRetroactivelyDemotesTheRuntimeTier() {
        // The profile arrives after the governor has started. The runtime tier is load state; the
        // renderer already composes to the ceiling, so nothing needs to be rewritten here (D6).
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        assertEquals(PerformanceGovernor.Tier.A, gov.currentTier)

        gov.applyDeviceProfile(weakProfile("Mali-T830"), nowMs = 10_000L)

        assertEquals("Load state must not be rewritten", PerformanceGovernor.Tier.A, gov.currentTier)
        assertNull("No plan was published yet, so none was replaced", gov.publishedQualityPlan)
        assertEquals(
            "The renderer must use the ceiling, not the runtime tier",
            PerformanceGovernor.Tier.B,
            gov.composeEffectiveTier()
        )
        assertEquals(PerformanceGovernor.Tier.B, gov.maxAttainableTier())
    }

    @Test
    fun theCeilingSurvivesResetSoSwitchingLensCannotEscapeIt() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        gov.applyDeviceProfile(weakProfile("Mali-T830"), nowMs = 10_000L)

        gov.reset(nowMs = 20_000L)

        assertEquals(
            "A reset re-derives the runtime tier from the capability plane, capped by its ceiling",
            PerformanceGovernor.Tier.B,
            gov.currentTier
        )
        assertEquals(PerformanceGovernor.Tier.B, gov.capability.ceilingTier)
        assertEquals(PerformanceGovernor.Tier.B, gov.composeEffectiveTier())
        assertEquals(
            "After a reset the runtime tier and what renders must agree",
            gov.composeEffectiveTier(),
            gov.currentTier
        )
    }

    // =============================================================================================
    // The trap: promotion and "max quality"
    // =============================================================================================

    @Test
    fun promotionStopsAtTheCeilingAndReachesMaxQualityAnyway() {
        // Low-end CPU ⇒ starts at Tier B. The GPU profile confirms B as the ceiling.
        val gov = PerformanceGovernor(context = null, isLowEndDevice = true)
        gov.applyDeviceProfile(weakProfile("Adreno (TM) 506"), nowMs = 10_000L)
        assertEquals(PerformanceGovernor.Tier.B, gov.currentTier)

        driveSustainedHeadroom(gov, startMs = 10_000L, windows = 12, windowMs = 8_000L)

        assertEquals(
            "Promotion must stop at the device ceiling, never reach A",
            PerformanceGovernor.Tier.B,
            gov.currentTier
        )
        assertEquals(
            "The non-tier knobs must still be fully restored at the ceiling",
            PerformanceGovernor.TEXTURE_MAX_HIGH,
            gov.maxTextureSize
        )
        assertTrue(
            "At the ceiling with everything else maxed, the device is at its max quality",
            gov.isAtMaxQuality()
        )
        assertEquals(-1L, gov.timeToPromotionMs(120_000L))
    }

    @Test
    fun theHudNamesTheCeilingRatherThanClaimingMaxQuality() {
        val capped = PerformanceGovernor(context = null, isLowEndDevice = true)
        capped.applyDeviceProfile(weakProfile("Adreno (TM) 506"), nowMs = 10_000L)
        driveSustainedHeadroom(capped, startMs = 10_000L, windows = 12, windowMs = 8_000L)

        val promo = capped.formatHudPromotionStatus(120_000L)
        assertTrue("A capped device must not say promo=max: $promo", promo.contains("promo=ceiling(B)"))
        assertFalse(promo.contains("promo=max"))

        val summary = capped.formatHudGovernorSummary(120_000L)
        assertTrue("The summary must name the ceiling: $summary", summary.contains("ceiling=B"))
        assertTrue("The summary must still show the ordinary fields: $summary", summary.contains("Gov: "))
    }

    @Test
    fun anUncappedDeviceStillReportsMaxQualityAsMax() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        val promo = gov.formatHudPromotionStatus(11_000L)
        assertTrue("An A-ceiling device at max quality keeps the old wording: $promo", promo.contains("promo=max"))
        assertFalse(promo.contains("ceiling="))
    }

    @Test
    fun aContentFloorAboveTheCeilingIsNamedNotDiscovered() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        gov.packageMinTier = "A"
        assertNull("No cap before any profile", gov.contentFloorCapNote())

        gov.applyDeviceProfile(weakProfile("Mali-T830"), nowMs = 10_000L)

        val note = gov.contentFloorCapNote()
        assertEquals(
            "The cap must be named exactly as the plan specifies",
            "tier contentFloor=A capped by deviceCeiling=B",
            note
        )
        val summary = gov.formatHudGovernorSummary(11_000L)
        assertTrue("The HUD must carry the note: $summary", summary.contains("contentFloor=A capped by deviceCeiling=B"))

        // A floor the device can honour is not a cap.
        gov.packageMinTier = "B"
        assertNull(gov.contentFloorCapNote())
    }

    @Test
    fun withoutAProfileTheCeilingIsStillAForBothDeviceClasses() {
        // The three pre-existing ceiling assertions, restated: headless governors have no GPU
        // signal, so the capability plane must be exactly what it was before P2.3.
        for (isLowEnd in listOf(true, false)) {
            val gov = PerformanceGovernor(context = null, isLowEndDevice = isLowEnd)
            assertEquals(PerformanceGovernor.Tier.A, gov.capability.ceilingTier)
            assertEquals(PerformanceGovernor.Tier.A, gov.maxAttainableTier())
            assertEquals(1024, gov.capability.ceilingTextureMaxSize)
        }
        val low = PerformanceGovernor(context = null, isLowEndDevice = true)
        assertEquals(PerformanceGovernor.Tier.B, low.capability.startingTier)
        assertNotEquals(PerformanceGovernor.Tier.A, low.currentTier)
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

    /**
     * Feeds healthy frames for [windows] windows of [windowMs] so every dwell and headroom timer
     * elapses, promoting as far as the device is allowed. 20 ms frames sit well under the promotion
     * headroom, so this drives promotion and never demotion.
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