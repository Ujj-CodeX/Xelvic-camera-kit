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
 * Pins the two halves of the capability plane:
 * - **Initial quality-tier selection:** RAM/core entry classification and a positively matched entry
 *   GPU start the device at Tier B. They never lower the ceiling — Tier A stays attainable.
 * - **Capability ceiling:** only a positively matched weak-GPU family (`GpuClass.LOW`) lowers the
 *   ceiling, one-way, to Tier B.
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
    // Ceiling vs starting tier
    // ---------------------------------------------------------------------------------------------

    @Test
    fun entryDeviceStartsAtTierBButKeepsTierAAttainable() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = true)
        assertEquals(PerformanceGovernor.Tier.B, gov.capability.startingTier)
        assertEquals(PerformanceGovernor.Tier.B, gov.currentTier)
        assertEquals("RAM/core entry classification must not lower the ceiling", PerformanceGovernor.Tier.A, gov.capability.ceilingTier)
        assertEquals(PerformanceGovernor.Tier.A, gov.maxAttainableTier())

        driveSustainedHeadroom(gov, startMs = 10_000L, windows = 12, windowMs = 8_000L)

        assertEquals(
            "An entry device must be able to promote to Tier A on sustained headroom",
            PerformanceGovernor.Tier.A,
            gov.currentTier
        )
        assertTrue(gov.isAtMaxQuality())
    }

    @Test
    fun entryGpuProfileSelectsStartingTierWithoutLoweringTheCeiling() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        assertEquals(PerformanceGovernor.Tier.A, gov.currentTier)

        gov.applyDeviceProfile(
            DeviceProfile.classify("Adreno (TM) 613", "Qualcomm"),
            nowMs = 10_000L
        )

        assertEquals(PerformanceGovernor.Tier.B, gov.capability.startingTier)
        assertEquals("An entry GPU must not permanently prohibit Tier A", PerformanceGovernor.Tier.A, gov.capability.ceilingTier)
        assertEquals(PerformanceGovernor.Tier.A, gov.maxAttainableTier())
        assertEquals("The runtime tier is not rewritten mid-session (D6)", PerformanceGovernor.Tier.A, gov.currentTier)
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.capability.startingAnalysisSizePx)
        assertEquals(PerformanceGovernor.TEXTURE_MAX_MED, gov.capability.startingTextureMaxSize)

        // The next session reset starts at B; promotion can still reach A.
        gov.reset(nowMs = 20_000L)
        assertEquals(PerformanceGovernor.Tier.B, gov.currentTier)
        assertEquals(PerformanceGovernor.Tier.B, gov.composeEffectiveTier())
        driveSustainedHeadroom(gov, startMs = 30_000L, windows = 12, windowMs = 8_000L)
        assertEquals(PerformanceGovernor.Tier.A, gov.currentTier)
    }

    @Test
    fun weakGpuCeilingIsOneWayAndEntryProfileCannotRaiseIt() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = true)
        gov.applyDeviceProfile(weakProfile("Adreno (TM) 506"), nowMs = 10_000L)
        assertEquals(PerformanceGovernor.Tier.B, gov.capability.ceilingTier)
        assertEquals(PerformanceGovernor.Tier.B, gov.maxAttainableTier())

        gov.applyDeviceProfile(DeviceProfile.classify("Adreno (TM) 613", "Qualcomm"), nowMs = 20_000L)
        assertEquals(PerformanceGovernor.Tier.B, gov.capability.ceilingTier)
        gov.applyDeviceProfile(DeviceProfile.classify("Adreno (TM) 640", "Qualcomm"), nowMs = 30_000L)
        assertEquals(PerformanceGovernor.Tier.B, gov.capability.ceilingTier)
        assertEquals(PerformanceGovernor.Tier.B, gov.maxAttainableTier())
    }

    @Test
    fun contentFloorStillWinsOverEntryStartingTier() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = true)
        gov.packageMinTier = "A"
        assertEquals(
            "A Lens's content floor lifts the entry starting tier to A",
            PerformanceGovernor.Tier.A,
            gov.composeEffectiveTier()
        )
        gov.reset(nowMs = 10_000L)
        // WS-2/S3-4: reset clears package-scoped content state; the new Lens's own floor still wins.
        assertNull(gov.packageMinTier)
        gov.packageMinTier = "A"
        assertEquals(PerformanceGovernor.Tier.A, gov.composeEffectiveTier())
    }

    @Test
    fun capableDeviceBehaviourIsUnchanged() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        val before = gov.capability
        gov.applyDeviceProfile(DeviceProfile.classify("Adreno (TM) 640", "Qualcomm"), nowMs = 10_000L)
        gov.applyDeviceProfile(DeviceProfile.UNKNOWN, nowMs = 10_000L)
        assertEquals(before, gov.capability)
        assertEquals(PerformanceGovernor.Tier.A, gov.currentTier)
        assertEquals(PerformanceGovernor.Tier.A, gov.maxAttainableTier())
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
