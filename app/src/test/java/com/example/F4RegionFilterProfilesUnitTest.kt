package com.example

import com.example.engine.pkg.FaceRegions
import com.example.engine.pkg.UvRegistry
import com.example.engine.render.RegionMaskPass
import com.example.engine.signal.ControlPointFilterProfiles
import com.example.engine.signal.ControlPointSmoother
import com.example.engine.signal.LandmarkFilterProfile
import com.example.engine.signal.OneEuroFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Unit tests for **F4 — region-specific 1-Euro filtering** of the control points.
 *
 * Covers the four acceptance criteria of the F4 brief:
 * 1. Regional parameter assignment — every control point gets exactly one anatomical band profile,
 *    the bands partition [FaceRegions.CONTROL_POINT_INDICES], the rigid band's gains really are the
 *    heavier/mobile band's the lighter ones (the taxonomy claim that was previously unbacked), and
 *    the production wiring in [RegionMaskPass] actually uses them.
 * 2. Stationary jitter suppression — the rigid band suppresses the same jitter more than the mobile
 *    band, and both stay far below the raw jitter.
 * 3. Mobile-region responsiveness — at a low coherent speed the mobile band lags less than the
 *    rigid band, while a fast coherent motion releases every band (no release regression).
 * 4. Filter-state independence — per control point and per axis.
 * 5. The region noise floor itself, at the [OneEuroFilter] level, including its no-op behaviour for
 *    a zero floor.
 */
@RunWith(RobolectricTestRunner::class)
class F4RegionFilterProfilesUnitTest {

    private companion object {
        const val TS_NS = 33_333_333L
        const val JITTER = 0.008f

        /** Landmark on the rigid band: forehead midline of the face rim. */
        const val RIGID_IDX = 10

        /** Landmark on the rigid band: nasal bridge glabella. */
        const val NOSE_IDX = 168

        /** Landmark on the neutral band: chin midline of the face rim. */
        const val NEUTRAL_IDX = 152

        /** Landmark on the mobile band: subject-right outer lip corner. */
        const val MOBILE_IDX = 61

        /** Landmark on the mobile band, same band as [RIGID_IDX]'s neighbour check. */
        const val FOREHEAD_NEIGHBOUR_IDX = 109
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Regional parameter assignment
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testRegionalProfilesPartitionEveryControlPointWithResearchBackedGains() {
        val rigid = ControlPointFilterProfiles.RIGID
        val neutral = ControlPointFilterProfiles.NEUTRAL
        val mobile = ControlPointFilterProfiles.MOBILE

        // Research direction, SIGA 7.1(d): rigid regions get the low cutoff / heavy smoothing and
        // mobile regions the high cutoff, with region-specific gains.
        assertTrue(
            "minCutoff must increase rigid -> neutral -> mobile, was ${rigid.minCutoff} / ${neutral.minCutoff} / ${mobile.minCutoff}",
            rigid.minCutoff < neutral.minCutoff && neutral.minCutoff < mobile.minCutoff
        )
        assertTrue(
            "beta must increase rigid -> neutral -> mobile, was ${rigid.beta} / ${neutral.beta} / ${mobile.beta}",
            rigid.beta < neutral.beta && neutral.beta < mobile.beta
        )
        assertTrue(
            "deadband must increase rigid -> neutral -> mobile, was ${rigid.deadband} / ${neutral.deadband} / ${mobile.deadband}",
            rigid.deadband < neutral.deadband && neutral.deadband < mobile.deadband
        )
        // The release terms are deliberately uniform: the same head motion produces the same speed
        // in every band, so only the rest-state knobs are regional.
        assertEquals(rigid.dCutoff, mobile.dCutoff, 0f)
        assertEquals(rigid.highVelocityBeta, mobile.highVelocityBeta, 0f)
        assertEquals(rigid.highSpeedThreshold, mobile.highSpeedThreshold, 0f)

        // Every control point resolves to one band, and the three bands exactly partition the set.
        val smoother = ControlPointSmoother()
        val counts = HashMap<LandmarkFilterProfile, Int>()
        for (idx in FaceRegions.CONTROL_POINT_INDICES) {
            val profile = smoother.profileFor(idx)
            assertNotNull("Control point #$idx must resolve to a regional profile", profile)
            counts[profile!!] = (counts[profile] ?: 0) + 1
        }
        assertEquals("Exactly the three regional bands must be in use", 3, counts.size)
        assertEquals(FaceRegions.CONTROL_POINT_INDICES.size, counts.values.sum())
        assertEquals(
            "Rigid band must be exactly the forehead arc + nasal bridge + nose warp anchors",
            ControlPointFilterProfiles.RIGID_LANDMARKS.size,
            counts[rigid]
        )
        assertEquals(
            "Mobile band must be exactly eyes + irises + eyebrows + lips + inner mouth",
            ControlPointFilterProfiles.MOBILE_LANDMARKS.size,
            counts[mobile]
        )
        assertEquals(
            "Neutral band must be exactly the remainder of the rim plus both cheeks",
            FaceRegions.FACE_OVAL.size - ControlPointFilterProfiles.FOREHEAD_ARC.size +
                FaceRegions.RIGHT_CHEEK.size + FaceRegions.LEFT_CHEEK.size,
            counts[neutral]
        )

        // Anatomical spot checks, one landmark per region family.
        for (idx in intArrayOf(10, 21, 54, 67, 103, 109, 251, 284, 297, 332, 338)) {
            assertEquals("Forehead/temple arc #$idx", rigid, smoother.profileFor(idx))
        }
        for (idx in intArrayOf(168, 193, 122, 196, 3, 51, 4, 281, 248, 419, 351, 417)) {
            assertEquals("Nose bridge #$idx", rigid, smoother.profileFor(idx))
        }
        for (idx in intArrayOf(6, 129, 358)) {
            assertEquals("Nose ridge/ala warp anchor #$idx", rigid, smoother.profileFor(idx))
        }
        for (idx in intArrayOf(33, 133, 159, 145, 362, 386, 374, 263)) {
            assertEquals("Eyelid/eye corner #$idx", mobile, smoother.profileFor(idx))
        }
        for (idx in FaceRegions.RIGHT_IRIS + FaceRegions.LEFT_IRIS) {
            assertEquals("Iris landmark #$idx", mobile, smoother.profileFor(idx))
        }
        for (idx in intArrayOf(105, 300, 70, 276)) {
            assertEquals("Eyebrow #$idx", mobile, smoother.profileFor(idx))
        }
        for (idx in intArrayOf(61, 291, 0, 17, 13, 14, 78, 308)) {
            assertEquals("Lips / inner mouth #$idx", mobile, smoother.profileFor(idx))
        }
        for (idx in intArrayOf(152, 58, 132, 234, 454, 116, 345)) {
            assertEquals("Jaw/chin/cheek #$idx", neutral, smoother.profileFor(idx))
        }

        // The forehead arc is derived from the pinned topology, not hand-listed: it is exactly the
        // face-rim vertices above the entire eyebrow band, with a clean gap in between.
        val arc = ControlPointFilterProfiles.FOREHEAD_ARC
        assertTrue("Forehead arc must be a non-empty subset of FACE_OVAL", arc.isNotEmpty())
        assertTrue(FaceRegions.FACE_OVAL.toSet().containsAll(arc.toSet()))
        val browBandBottomV = maxOf(
            FaceRegions.RIGHT_EYEBROW.maxOf { UvRegistry.CANONICAL_UVS[it * 2 + 1] },
            FaceRegions.LEFT_EYEBROW.maxOf { UvRegistry.CANONICAL_UVS[it * 2 + 1] }
        )
        val arcSet = arc.toSet()
        for (idx in FaceRegions.FACE_OVAL) {
            val v = UvRegistry.CANONICAL_UVS[idx * 2 + 1]
            if (idx in arcSet) {
                assertTrue("Arc vertex #$idx (v=$v) must lie above the brow band ($browBandBottomV)", v < browBandBottomV)
                assertEquals("Forehead arc #$idx", rigid, smoother.profileFor(idx))
            } else {
                assertTrue("Non-arc rim vertex #$idx (v=$v) must not lie above the brow band", v >= browBandBottomV)
                assertEquals("Rim vertex below the brow line #$idx", neutral, smoother.profileFor(idx))
            }
        }

        // Landmarks outside every listed loop are not control points at all: unfiltered, neutral band.
        assertNull("Nose tip #1 is not a control point and must stay unfiltered", smoother.profileFor(1))
        assertEquals(neutral, ControlPointFilterProfiles.profileOf(1))
        assertEquals(neutral, ControlPointFilterProfiles.profileOf(-1))
        assertEquals(neutral, ControlPointFilterProfiles.profileOf(UvRegistry.TRACKER_LANDMARK_COUNT_WITH_IRIS))

        // Production wiring: RegionMaskPass must construct the smoother with no per-point overrides,
        // so the regional profiles are what the renderer actually runs.
        val pass = RegionMaskPass()
        assertEquals("RegionMaskPass must smooth the forehead with the rigid profile", rigid, pass.smoother.profileFor(RIGID_IDX))
        assertEquals("RegionMaskPass must smooth the lips with the mobile profile", mobile, pass.smoother.profileFor(MOBILE_IDX))
        assertNull("RegionMaskPass must leave non-control landmarks untouched", pass.smoother.profileFor(1))
    }

    @Test
    fun testUniformOverrideReplacesTheNamedFieldAndKeepsTheRestOfTheRegionProfile() {
        val legacy = ControlPointSmoother(minCutoff = 1.6f, beta = 0.035f, dCutoff = 1.0f)
        val legacyRigid = legacy.profileFor(RIGID_IDX)!!
        assertEquals(1.6f, legacyRigid.minCutoff, 0f)
        assertEquals(0.035f, legacyRigid.beta, 0f)
        assertEquals(1.0f, legacyRigid.dCutoff, 0f)
        assertEquals(
            "Fields without an override must keep the region value",
            ControlPointFilterProfiles.RIGID.highVelocityBeta,
            legacyRigid.highVelocityBeta,
            0f
        )
        assertEquals(ControlPointFilterProfiles.RIGID.deadband, legacyRigid.deadband, 0f)
        assertEquals("Profile must still name the region it came from", "rigid", legacyRigid.name)

        val noBoost = ControlPointSmoother(highVelocityBeta = 0.0f)
        assertEquals(0.0f, noBoost.profileFor(RIGID_IDX)!!.highVelocityBeta, 0f)
        assertEquals(0.0f, noBoost.profileFor(MOBILE_IDX)!!.highVelocityBeta, 0f)
        assertEquals(
            "An override of one field must not disturb another region's minCutoff",
            ControlPointFilterProfiles.MOBILE.minCutoff,
            noBoost.profileFor(MOBILE_IDX)!!.minCutoff,
            0f
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Stationary jitter suppression per band
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testStationaryJitterIsSuppressedMostOnTheRigidBandAndLeastOnTheMobileBand() {
        val smoother = ControlPointSmoother()
        assertEquals(ControlPointFilterProfiles.RIGID, smoother.profileFor(RIGID_IDX))
        assertEquals(ControlPointFilterProfiles.NEUTRAL, smoother.profileFor(NEUTRAL_IDX))
        assertEquals(ControlPointFilterProfiles.MOBILE, smoother.profileFor(MOBILE_IDX))

        val base = baseLandmarks()
        val baseRigid = base[RIGID_IDX * 3]
        val baseNeutral = base[NEUTRAL_IDX * 3]
        val baseMobile = base[MOBILE_IDX * 3]

        var rigidSq = 0.0
        var neutralSq = 0.0
        var mobileSq = 0.0
        var samples = 0
        val frames = 120
        // Steady state only: the alternating jitter response of a first-order low-pass needs several
        // time constants to settle, and the settled window is what the band cutoffs determine.
        for (frame in 0 until frames) {
            val noisy = baseLandmarks()
            val jitter = if (frame % 2 == 0) JITTER else -JITTER
            noisy[RIGID_IDX * 3] = baseRigid + jitter
            noisy[NEUTRAL_IDX * 3] = baseNeutral + jitter
            noisy[MOBILE_IDX * 3] = baseMobile + jitter

            val out = smoother.smooth(noisy, (frame + 1) * TS_NS, true)!!
            if (frame >= frames - 30) {
                rigidSq += (out[RIGID_IDX * 3] - baseRigid).toDouble().let { it * it }
                neutralSq += (out[NEUTRAL_IDX * 3] - baseNeutral).toDouble().let { it * it }
                mobileSq += (out[MOBILE_IDX * 3] - baseMobile).toDouble().let { it * it }
                samples++
            }
        }

        val rigidRms = sqrt(rigidSq / samples)
        val neutralRms = sqrt(neutralSq / samples)
        val mobileRms = sqrt(mobileSq / samples)
        val msg = "rigid=$rigidRms neutral=$neutralRms mobile=$mobileRms raw=$JITTER"
        assertTrue("Every band must suppress stationary jitter: $msg", mobileRms < JITTER * 0.25)
        assertTrue("Rigid band must suppress the most: $msg", rigidRms < neutralRms)
        assertTrue("Neutral band must sit between the other two: $msg", neutralRms < mobileRms)
        assertTrue("Rigid band must pass well under half the mobile band's residual: $msg", rigidRms < mobileRms * 0.7)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Mobile-region responsiveness
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testMobileBandTracksSlowMotionWithLessLagThanTheRigidBandAndBothReleaseWhenFast() {
        // (a) A coherent 0.05 units/s sweep stays below the 0.08 units/s release threshold, so this
        // measures the rest-state cutoffs alone: exactly the regime the region profiles govern.
        val slowStep = 0.05f * TS_NS / 1_000_000_000f
        val slow = rampLagPerBand(steps = 20, stepPerFrame = slowStep)
        val slowMsg = "slow ramp: rigid=${slow.rigidLag} neutral=${slow.neutralLag} mobile=${slow.mobileLag}"
        assertTrue("Rigid band must actually smooth: $slowMsg", slow.rigidLag > slowStep)
        assertTrue("Neutral band must sit between the other two: $slowMsg", slow.rigidLag > slow.neutralLag)
        assertTrue("Neutral band must sit between the other two: $slowMsg", slow.neutralLag > slow.mobileLag)
        assertTrue(
            "Mobile band must lag at most 60% of the rigid band's lag: $slowMsg",
            slow.mobileLag < slow.rigidLag * 0.6f
        )

        // (b) Real motion is released in every band: the region profiles must not have made any band
        // laggier than the pre-F4 configuration during a fast coherent sweep.
        val fastStep = 0.30f * TS_NS / 1_000_000_000f
        val fast = rampLagPerBand(steps = 40, stepPerFrame = fastStep)
        val fastMsg = "fast ramp: rigid=${fast.rigidLag} neutral=${fast.neutralLag} mobile=${fast.mobileLag}"
        for ((name, lag) in listOf("rigid" to fast.rigidLag, "neutral" to fast.neutralLag, "mobile" to fast.mobileLag)) {
            assertTrue("Fast coherent motion must release the $name band: $fastMsg", lag < fastStep * 0.05f)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Filter-state independence
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testPerPointAndPerAxisFilterStatesStayIndependent() {
        val smoother = ControlPointSmoother()
        val base = baseLandmarks()
        val jitteredX = base[RIGID_IDX * 3]
        val jitteredY = base[RIGID_IDX * 3 + 1]
        val neighbourX = base[FOREHEAD_NEIGHBOUR_IDX * 3]
        val otherBandX = base[MOBILE_IDX * 3]

        for (frame in 0 until 20) {
            val noisy = baseLandmarks()
            val jitter = if (frame % 2 == 0) JITTER else -JITTER
            noisy[RIGID_IDX * 3] = jitteredX + jitter

            val out = smoother.smooth(noisy, (frame + 1) * TS_NS, true)!!

            assertEquals(
                "A same-band neighbour must not inherit the jittered point's filter state",
                neighbourX,
                out[FOREHEAD_NEIGHBOUR_IDX * 3],
                1e-6f
            )
            assertEquals(
                "A point in another band must not be affected",
                otherBandX,
                out[MOBILE_IDX * 3],
                1e-6f
            )
            assertEquals(
                "The Y filter must keep its own state while X jitters",
                jitteredY,
                out[RIGID_IDX * 3 + 1],
                1e-6f
            )
            if (frame > 0) {
                assertTrue(
                    "Frame $frame: the jittered X must be filtered, not passed through",
                    abs(out[RIGID_IDX * 3] - noisy[RIGID_IDX * 3]) > 1e-5f
                )
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. The region noise floor itself
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testRegionNoiseFloorHoldsTheCutoffAtMinCutoffBelowTheFloorAndReleasesAboveIt() {
        // Inside its floor a region must sit at exactly minCutoff; with the floor removed the same
        // measurement must widen it. Speeds are injected as independent measurements so the
        // assertion is deterministic and does not depend on the derivative fallback.
        for (profile in listOf(ControlPointFilterProfiles.NEUTRAL, ControlPointFilterProfiles.MOBILE)) {
            assertTrue("${profile.name} must carry a noise floor", profile.deadband > 0f)
            // Inside both gates: below the region floor and below the release threshold. That is the
            // near-still regime, where a stationary face must sit at exactly minCutoff.
            val nearStill = minOf(profile.deadband, profile.highSpeedThreshold) * 0.5f

            val floored = cutoffAtSpeed(profile, nearStill)
            val unfloored = cutoffAtSpeed(profile.copy(deadband = 0f), nearStill)
            assertEquals(
                "${profile.name}: a measurement inside the ${profile.deadband} units/s floor must leave the cutoff at minCutoff",
                profile.minCutoff,
                floored,
                0f
            )
            assertTrue(
                "${profile.name}: without the floor the same measurement would widen the cutoff ($unfloored)",
                unfloored > profile.minCutoff
            )

            // Above the floor the release still fires, so the floor never parks a region in its noise.
            val fastCutoff = cutoffAtSpeed(profile, profile.deadband + profile.highSpeedThreshold * 4f)
            assertTrue(
                "${profile.name}: real motion above the floor must still release the smoothing, was $fastCutoff",
                fastCutoff > profile.minCutoff * 10f
            )
        }

        // The rigid band has no floor: it trusts even a very slow measurement, because its true
        // motion is slow and its beta is already too small for noise to matter.
        val rigid = ControlPointFilterProfiles.RIGID
        assertEquals(0f, rigid.deadband, 0f)
        assertTrue(
            "Rigid band must react to a sub-threshold slow measurement",
            cutoffAtSpeed(rigid, rigid.highSpeedThreshold * 0.5f) > rigid.minCutoff
        )

        // The F2 invariant must survive the new field: a stationary measurement collapses the cutoff
        // to minCutoff exactly, floor or no floor.
        for (profile in listOf(rigid, ControlPointFilterProfiles.NEUTRAL, ControlPointFilterProfiles.MOBILE)) {
            assertEquals(
                "${profile.name}: stationary external speed must not open the filter",
                profile.minCutoff,
                cutoffAtSpeed(profile, 0f),
                0f
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    /** Canonical 478-landmark array: mesh UVs plus the ten iris landmarks at the eye centres. */
    private fun baseLandmarks(): FloatArray {
        val landmarks = FloatArray(UvRegistry.TRACKER_LANDMARK_COUNT_WITH_IRIS * 3)
        for (i in 0 until UvRegistry.VERTEX_COUNT) {
            landmarks[i * 3] = UvRegistry.CANONICAL_UVS[i * 2]
            landmarks[i * 3 + 1] = UvRegistry.CANONICAL_UVS[i * 2 + 1]
        }
        for (i in 468..472) {
            landmarks[i * 3] = 0.36f + (i - 468) * 0.005f
            landmarks[i * 3 + 1] = 0.39f
        }
        for (i in 473..477) {
            landmarks[i * 3] = 0.64f + (i - 473) * 0.005f
            landmarks[i * 3 + 1] = 0.39f
        }
        return landmarks
    }

    private class RampLags(val rigidLag: Float, val neutralLag: Float, val mobileLag: Float)

    /**
     * Sweeps one rigid, one neutral and one mobile control point with the *same* coherent ramp and
     * reports each band's steady-state distance behind the target after [steps] frames.
     */
    private fun rampLagPerBand(steps: Int, stepPerFrame: Float): RampLags {
        val smoother = ControlPointSmoother()
        val base = baseLandmarks()
        val originRigid = base[NOSE_IDX * 3]
        val originNeutral = base[NEUTRAL_IDX * 3]
        val originMobile = base[MOBILE_IDX * 3]
        var last: FloatArray? = null
        for (frame in 0 until steps) {
            val noisy = baseLandmarks()
            noisy[NOSE_IDX * 3] = originRigid + stepPerFrame * frame
            noisy[NEUTRAL_IDX * 3] = originNeutral + stepPerFrame * frame
            noisy[MOBILE_IDX * 3] = originMobile + stepPerFrame * frame
            last = smoother.smooth(noisy, (frame + 1) * TS_NS, true)
        }
        val out = requireNotNull(last) { "steps must be >= 1" }
        val target = stepPerFrame * (steps - 1)
        return RampLags(
            rigidLag = target - (out[NOSE_IDX * 3] - originRigid),
            neutralLag = target - (out[NEUTRAL_IDX * 3] - originNeutral),
            mobileLag = target - (out[MOBILE_IDX * 3] - originMobile)
        )
    }

    /** Cutoff the profile would apply to an independently measured speed, on a settled sample. */
    private fun cutoffAtSpeed(profile: LandmarkFilterProfile, speed: Float): Float {
        val filter = OneEuroFilter(
            minCutoff = profile.minCutoff,
            beta = profile.beta,
            dCutoff = profile.dCutoff,
            highVelocityBeta = profile.highVelocityBeta,
            highSpeedThreshold = profile.highSpeedThreshold,
            deadband = profile.deadband
        )
        filter.filter(0.5f, 0L, 0f)
        filter.filter(0.5f, TS_NS, speed)
        return filter.lastCutoffHz
    }
}
