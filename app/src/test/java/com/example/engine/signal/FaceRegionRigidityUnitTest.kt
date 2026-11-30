package com.example.engine.signal

import com.example.engine.pkg.FaceRegions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.cos
import kotlin.math.sin

/**
 * Focused tests for [FaceRegionRigidity] — the landmark/blendshape approximation of the
 * Category-4 region rigidity prior. These validate the *shape* of the mechanism (Eq. 18 weighting,
 * Eq. 9 motion gate) and its degenerate-input contract. They do not, and cannot, validate SIGA
 * accuracy: there is no shape model here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FaceRegionRigidityUnitTest {

    private val frameNs = 33_333_333L

    /** Deterministic non-collinear scatter so the rigid similarity fit is well-conditioned. */
    private fun syntheticLandmarks(): FloatArray {
        val lm = FloatArray(478 * 3)
        for (i in 0 until 478) {
            lm[i * 3] = 0.5f + (((i * 37) % 100) / 100f - 0.5f) * 0.6f
            lm[i * 3 + 1] = 0.5f + (((i * 53) % 100) / 100f - 0.5f) * 0.6f
            lm[i * 3 + 2] = 0f
        }
        return lm
    }

    /** Applies a 2D similarity (uniform scale a, rotation via b, translation) to all landmarks. */
    private fun similarity(src: FloatArray, a: Float, b: Float, tx: Float, ty: Float): FloatArray {
        val out = FloatArray(src.size)
        for (i in 0 until 478) {
            val u = src[i * 3]
            val v = src[i * 3 + 1]
            out[i * 3] = a * u - b * v + tx
            out[i * 3 + 1] = b * u + a * v + ty
            out[i * 3 + 2] = src[i * 3 + 2]
        }
        return out
    }

    @Test
    fun testPureRigidMotionProducesZeroRegionDeformationAndUnitWeightSum() {
        val rigidity = FaceRegionRigidity()
        val base = syntheticLandmarks()
        assertNull("First frame only seeds history", rigidity.evaluate(base, emptyMap(), 1_000_000_000L))

        // Rigid-only: uniform 1.15x scale, ~0.35 rad rotation, translation. No local deformation.
        val moved = similarity(base, a = 1.15f * cos(0.35f), b = 1.15f * sin(0.35f), tx = 0.01f, ty = -0.008f)
        val state = rigidity.evaluate(moved, emptyMap(), 1_000_000_000L + frameNs)
        assertNotNull(state)
        state!!

        // The similarity fit must have removed the rigid increment: every region is ~0 deformation.
        for (r in FaceRegionRigidity.Region.entries) {
            assertTrue(
                "Rigid-only motion must leave ${r.name} m_k near zero, was ${state.motionOf(r)}",
                state.motionOf(r) < 5e-3f
            )
        }

        // All alpha_k are 1.0 and all m_k are ~0, so the normalised weights are uniform.
        val expected = 1f / FaceRegionRigidity.REGION_COUNT
        var sum = 0f
        for (w in state.weights) {
            sum += w
            assertEquals("Uniform weight expected for a purely rigid frame", expected, w, 2e-3f)
        }
        assertEquals("Weights must be normalised (US12299905B2 PAGE 026 col 17)", 1f, sum, 1e-3f)

        // Large total motion must release the gate even though nothing deformed.
        assertTrue("gamma must release under fast rigid motion, was ${state.gate}", state.gate < 0.3f)
    }

    @Test
    fun testLocalMouthDeformationLowersMouthWeightBelowRigidRegions() {
        val rigidity = FaceRegionRigidity()
        val base = syntheticLandmarks()
        rigidity.evaluate(base, emptyMap(), 1_000_000_000L)

        // Static rigid pose, but displace only the outer-lip contour (a "mouth" deformation).
        val deformed = base.copyOf()
        for (id in FaceRegions.LIPS_OUTER) {
            deformed[id * 3 + 1] += 0.012f
        }
        val state = rigidity.evaluate(deformed, emptyMap(), 1_000_000_000L + frameNs)!!
        assertTrue(
            "Deforming mouth must be down-weighted below the rigid nose",
            state.weightOf(FaceRegionRigidity.Region.MOUTH) <
                state.weightOf(FaceRegionRigidity.Region.NOSE)
        )
        assertTrue(
            "Deforming mouth must be down-weighted below the rigid rim",
            state.weightOf(FaceRegionRigidity.Region.MOUTH) <
                state.weightOf(FaceRegionRigidity.Region.FACE_RIM)
        )
        assertTrue(
            "m_MOUTH must exceed m_NOSE",
            state.motionOf(FaceRegionRigidity.Region.MOUTH) >
                state.motionOf(FaceRegionRigidity.Region.NOSE)
        )
    }

    @Test
    fun testBlendshapeActivationLowersRegionWeightWithoutAnyLandmarkMotion() {
        val base = syntheticLandmarks()
        val t0 = 1_000_000_000L

        val quiet = FaceRegionRigidity()
        quiet.evaluate(base, emptyMap(), t0)
        val quietState = quiet.evaluate(base, emptyMap(), t0 + frameNs)!!
        assertEquals("A perfectly static face must fully engage the gate", 1f, quietState.gate, 1e-4f)

        val talking = FaceRegionRigidity()
        talking.evaluate(base, emptyMap(), t0)
        val talkingState = talking.evaluate(base, mapOf("jawOpen" to 1.0f), t0 + frameNs)!!

        assertTrue(
            "jawOpen must raise m_MOUTH via the blendshape term",
            talkingState.motionOf(FaceRegionRigidity.Region.MOUTH) >
                quietState.motionOf(FaceRegionRigidity.Region.MOUTH)
        )
        assertTrue(
            "jawOpen must lower w_MOUTH",
            talkingState.weightOf(FaceRegionRigidity.Region.MOUTH) <
                quietState.weightOf(FaceRegionRigidity.Region.MOUTH)
        )
        // FACE_RIM has no authored blendshape gains, so jawOpen must not move its own m_k.
        // (Its *normalised* weight still rises slightly, because the weights are renormalised to
        // sum to 1 after MOUTH drops - that is the intended Eq. 18 normalisation, not a bug.)
        assertEquals(
            "m_FACE_RIM must be unaffected by a pure blendshape change",
            quietState.motionOf(FaceRegionRigidity.Region.FACE_RIM),
            talkingState.motionOf(FaceRegionRigidity.Region.FACE_RIM),
            1e-6f
        )
        assertTrue(
            "Renormalisation must redistribute weight to the rigid regions",
            talkingState.weightOf(FaceRegionRigidity.Region.FACE_RIM) >
                quietState.weightOf(FaceRegionRigidity.Region.FACE_RIM)
        )
    }

    @Test
    fun testGateDecreasesMonotonicallyWithMotion() {
        var previous = Float.MAX_VALUE
        for (step in listOf(0.0005f, 0.002f, 0.008f, 0.02f, 0.05f, 0.12f)) {
            val rigidity = FaceRegionRigidity()
            val base = syntheticLandmarks()
            rigidity.evaluate(base, emptyMap(), 1_000_000_000L)
            val moved = similarity(base, 1f, 0f, step, 0f)
            val gate = rigidity.evaluate(moved, emptyMap(), 1_000_000_000L + frameNs)!!.gate
            assertTrue(
                "gate must not increase with motion: step=$step gate=$gate prev=$previous",
                gate <= previous
            )
            previous = gate
        }

        // Half-scale semantics: gamma ~ 0.5 at M == motionHalfScale.
        val half = FaceRegionRigidity(motionHalfScale = 0.008f)
        val base = syntheticLandmarks()
        half.evaluate(base, emptyMap(), 1_000_000_000L)
        val g = half.evaluate(
            similarity(base, 1f, 0f, 0.008f, 0f),
            emptyMap(),
            1_000_000_000L + frameNs
        )!!.gate
        assertTrue("gamma should be near 0.5 at the half-scale, was $g", g in 0.30f..0.70f)
    }

    @Test
    fun testInvalidFramesAndResetContract() {
        val rigidity = FaceRegionRigidity()
        val base = syntheticLandmarks()

        assertNull("null landmarks", rigidity.evaluate(null, emptyMap(), 1_000L))
        assertNull("short array", rigidity.evaluate(FloatArray(468 * 3), emptyMap(), 1_000L))

        val nan = base.copyOf()
        nan[FaceRegions.FACE_OVAL[0] * 3] = Float.NaN
        assertNull("NaN active landmark", rigidity.evaluate(nan, emptyMap(), 1_000L))

        val wild = base.copyOf()
        wild[FaceRegions.NOSE_BRIDGE[0] * 3] = 1_000f
        assertNull("out-of-range active landmark", rigidity.evaluate(wild, emptyMap(), 1_000L))

        // Seed, then a good frame yields a state.
        rigidity.evaluate(base, emptyMap(), 1_000_000_000L)
        assertNotNull(rigidity.evaluate(base, emptyMap(), 1_000_000_000L + frameNs))

        // Timestamp regression must re-seed, not difference backwards.
        assertNull("timestamp regression", rigidity.evaluate(base, emptyMap(), 1_000_000_000L))

        // Gap beyond maxGapResetNs must re-seed.
        rigidity.evaluate(base, emptyMap(), 2_000_000_000L)
        assertNull(
            "gap > maxGapResetNs",
            rigidity.evaluate(base, emptyMap(), 2_000_000_000L + 600_000_000L)
        )

        // reset() clears history: the next frame re-seeds.
        rigidity.evaluate(base, emptyMap(), 3_000_000_000L)
        rigidity.reset()
        assertNull("first frame after reset()", rigidity.evaluate(base, emptyMap(), 3_000_000_000L + frameNs))
    }

    @Test
    fun testDuplicateTimestampReturnsCachedInstance() {
        val rigidity = FaceRegionRigidity()
        val base = syntheticLandmarks()
        rigidity.evaluate(base, emptyMap(), 1_000_000_000L)
        val first = rigidity.evaluate(base, emptyMap(), 1_000_000_000L + frameNs)!!
        val duplicate = rigidity.evaluate(base, emptyMap(), 1_000_000_000L + frameNs)
        assertSame("Duplicate capture timestamp must not re-score", first, duplicate)
    }

    @Test
    fun testStateArraysAreDefensivelyCopied() {
        val rigidity = FaceRegionRigidity()
        val base = syntheticLandmarks()
        rigidity.evaluate(base, emptyMap(), 1_000_000_000L)
        val deformed = base.copyOf().also { it[FaceRegions.LIPS_OUTER[0] * 3 + 1] += 0.01f }
        val state = rigidity.evaluate(deformed, emptyMap(), 1_000_000_000L + frameNs)!!

        val snapshot = state.weights.copyOf()
        // Further frames must not mutate an already-published state.
        rigidity.evaluate(base, emptyMap(), 1_000_000_000L + 2 * frameNs)
        assertTrue("Published weights must be immutable", snapshot.contentEquals(state.weights))

        for (w in state.weights) {
            assertTrue("Weights stay finite and bounded", w.isFinite() && w in 0f..1f)
        }
    }
}