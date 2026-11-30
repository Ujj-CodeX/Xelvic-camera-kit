package com.example.engine.signal

import com.example.engine.perception.FaceGeometrySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * F8 — adaptive prediction horizon and taper correctness.
 *
 * 1. Horizon policy: 50 ms base at 24/30 Hz, widened (within the 80 ms ceiling) to cover the
 *    capture interval at 15 Hz, measured from capture timestamps only.
 * 2. Runtime cadence transitions are smoothed — bounded per-sample steps, monotone, never abrupt.
 * 3. Irregular and delayed capture timestamps do not disturb the horizon.
 * 4. Horizon boundaries: hard 80 ms maximum, disabled (`0`) horizon, reset behaviour.
 * 5. Taper: `1 - 0.35 * u^2` progression, 35% endpoint attenuation, continuity past the horizon.
 * 6. Prediction continuity and recovery when the next tracking sample arrives.
 * 7. Prediction-disabled and invalid-input behaviour is unchanged.
 */
class AdaptiveHorizonF8UnitTest {

    private companion object {
        const val NS = 1_000_000_000.0
        const val DT_30HZ_NS = 33_333_333L
        const val DT_15HZ_NS = 66_666_667L
        const val SPEED_MPS = 0.5f
        const val BASE_HORIZON = 0.050f

        /** v * horizon * (1 - 0.35): the documented endpoint (u = 1) advance in metres. */
        const val ENDPOINT_ADVANCE = SPEED_MPS * BASE_HORIZON * 0.65f
    }

    private val qIdentity = floatArrayOf(0f, 0f, 0f, 1f)

    // ---- helpers ---------------------------------------------------------------------------

    /** Feeds [count] samples at constant velocity, returning the timestamp of the last sample. */
    private fun feedConstantVelocity(
        comp: LatencyCompensator,
        startNs: Long,
        stepNs: Long,
        count: Int,
        startSec: Double = 0.0
    ): Long {
        var ts = startNs
        var sec = startSec
        for (i in 0 until count) {
            val tNs = startNs + i * stepNs
            sec = startSec + (i * stepNs) / NS
            comp.update(floatArrayOf((SPEED_MPS * sec).toFloat(), 0f, -0.5f), qIdentity, tNs)
            ts = tNs
        }
        return ts
    }

    private fun predictedX(comp: LatencyCompensator, renderNs: Long, poseNs: Long): Float {
        val outT = FloatArray(3)
        val outQ = FloatArray(4)
        comp.predict(renderNs, outT, outQ, poseNs)
        return outT[0]
    }

    // ---- 1. cadence-aware horizon ----------------------------------------------------------

    @Test
    fun testThirtyHertzKeepsFiftyMillisecondBaseHorizon() {
        val comp = LatencyCompensator()
        val lastTs = feedConstantVelocity(comp, 1_000_000_000L, DT_30HZ_NS, 12)

        assertEquals(
            "30 Hz must preserve the 50 ms base horizon",
            BASE_HORIZON, comp.effectiveHorizonSec, 1e-6f
        )

        // Beyond the horizon both predictions clamp to the same attenuated advance.
        val atHorizon = predictedX(comp, lastTs + 50_000_000L, lastTs)
        val wayBeyond = predictedX(comp, lastTs + 500_000_000L, lastTs)
        assertEquals("Prediction must saturate at the horizon", atHorizon, wayBeyond, 1e-6f)
    }

    @Test
    fun testTwentyFourHertzKeepsFiftyMillisecondBaseHorizon() {
        val comp = LatencyCompensator()
        feedConstantVelocity(comp, 1_000_000_000L, 41_666_667L, 12)
        assertEquals(
            "24 Hz must still be covered by the 50 ms base horizon",
            BASE_HORIZON, comp.effectiveHorizonSec, 1e-6f
        )
    }

    @Test
    fun testFifteenHertzCoversTrackingIntervalWithinEightyMillisecondCeiling() {
        val comp = LatencyCompensator()
        val lastTs = feedConstantVelocity(comp, 1_000_000_000L, DT_15HZ_NS, 15)

        val horizon = comp.effectiveHorizonSec
        assertEquals(
            "15 Hz horizon must be ~1.15 * 66.7 ms (capture interval fully covered)",
            0.0766667f, horizon, 5e-4f
        )
        assertTrue("Horizon must cover one 15 Hz capture interval", horizon > 0.0666667f)
        assertTrue("Horizon must never exceed the 80 ms ceiling", horizon <= 0.080f)

        // A render frame landing one full tracking interval late must not be saturated:
        // its advance has to exceed what a 50 ms horizon would allow (0.65 * 50 ms of motion).
        val lastSec = (lastTs - 1_000_000_000L).toDouble() / NS
        val baseX = (SPEED_MPS * lastSec).toFloat()
        val oneIntervalAhead = predictedX(comp, lastTs + DT_15HZ_NS, lastTs)
        val advance = oneIntervalAhead - baseX

        val saturatingAdvanceAt50ms = SPEED_MPS * BASE_HORIZON * 0.65f
        assertTrue(
            "One-interval prediction must advance past the old 50 ms saturation point",
            advance > saturatingAdvanceAt50ms + 0.004f
        )
        // u = 66.7/76.7 = 0.8696 -> gain 0.7354 -> advance ~= 0.049 s of motion
        assertEquals(
            "One-interval advance must follow the taper at the adaptive horizon",
            SPEED_MPS * 0.04902f, advance, 2e-3f
        )
    }

    // ---- 2. runtime cadence transitions ----------------------------------------------------

    @Test
    fun testCadenceDemotionIsSmoothedAndMonotone() {
        val comp = LatencyCompensator()
        comp.setTargetTrackerCadenceHz(30)
        var ts = feedConstantVelocity(comp, 1_000_000_000L, DT_30HZ_NS, 12)
        val before = comp.effectiveHorizonSec
        assertEquals(BASE_HORIZON, before, 1e-6f)

        // Governor demotes to 15 Hz; the configured cadence moves the target at once, but the
        // effective horizon must still step smoothly rather than jump.
        comp.setTargetTrackerCadenceHz(15)
        assertEquals("Configured cadence alone must not jump the horizon", before, comp.effectiveHorizonSec, 1e-6f)

        val steps = ArrayList<Float>()
        for (i in 1..12) {
            ts += DT_15HZ_NS
            comp.update(floatArrayOf(10f + i, 0f, -0.5f), qIdentity, ts) // position irrelevant here
            steps.add(comp.effectiveHorizonSec)
        }

        var prev = before
        for ((i, h) in steps.withIndex()) {
            assertTrue("Horizon must never decrease during a demotion (step $i)", h >= prev - 1e-6f)
            assertTrue(
                "Horizon growth per sample must stay bounded (step $i: ${(h - prev) * 1000f} ms)",
                h - prev <= 14_000_000L / 1_000_000_000f
            )
            prev = h
        }
        assertTrue("Horizon must widen after a demotion to 15 Hz", steps.last() > 0.076f)
        assertTrue("Horizon must stay within the ceiling", steps.max() <= 0.080f)
    }

    @Test
    fun testCadencePromotionDecaysHorizonGently() {
        val comp = LatencyCompensator()
        comp.setTargetTrackerCadenceHz(15)
        var ts = feedConstantVelocity(comp, 1_000_000_000L, DT_15HZ_NS, 15)
        assertTrue("Precondition: horizon widened at 15 Hz", comp.effectiveHorizonSec > 0.076f)

        comp.setTargetTrackerCadenceHz(30)
        assertEquals("Configured cadence alone must not jump the horizon", 0.0766667f, comp.effectiveHorizonSec, 5e-4f)

        val steps = ArrayList<Float>()
        var sec = (ts - 1_000_000_000L).toDouble() / NS
        for (i in 1..80) {
            ts += DT_30HZ_NS
            sec += DT_30HZ_NS / NS
            comp.update(floatArrayOf((SPEED_MPS * sec).toFloat(), 0f, -0.5f), qIdentity, ts)
            steps.add(comp.effectiveHorizonSec)
        }

        var prev = 0.0766667f
        for ((i, h) in steps.withIndex()) {
            assertTrue("Horizon must never increase during a promotion (step $i)", h <= prev + 1e-6f)
            assertTrue(
                "Horizon decay per sample must stay bounded (step $i: ${(prev - h) * 1000f} ms)",
                prev - h <= 4_000_000L / 1_000_000_000f
            )
            prev = h
        }
        assertEquals("Rising cadence must return the horizon to the 50 ms base", BASE_HORIZON, steps.last(), 3e-3f)
    }

    // ---- 3. irregular / delayed timestamps -------------------------------------------------

    @Test
    fun testDelayedAndDuplicateTimestampsDoNotDisturbHorizon() {
        val comp = LatencyCompensator()
        var ts = 1_000_000_000L
        var sec = 0.0
        // 20 samples at 30 Hz with every 7th interval delayed to 100 ms, plus duplicate captures.
        for (i in 0 until 20) {
            comp.update(floatArrayOf((SPEED_MPS * sec).toFloat(), 0f, -0.5f), qIdentity, ts)
            if (i == 5 || i == 13) {
                // duplicate capture timestamp: below the 1 ms plausibility floor
                comp.update(floatArrayOf((SPEED_MPS * sec).toFloat(), 0f, -0.5f), qIdentity, ts + 200_000L)
            }
            val stepNs = if (i % 7 == 0) 100_000_000L else DT_30HZ_NS
            ts += stepNs
            sec += stepNs / NS
        }

        assertEquals(
            "Isolated delays/duplicates must not move the robust cadence median",
            BASE_HORIZON, comp.effectiveHorizonSec, 1e-4f
        )
    }

    @Test
    fun testIrregularJitterKeepsBaseHorizon() {
        val comp = LatencyCompensator()
        var ts = 1_000_000_000L
        var sec = 0.0
        for (i in 0 until 20) {
            comp.update(floatArrayOf((SPEED_MPS * sec).toFloat(), 0f, -0.5f), qIdentity, ts)
            val step = if (i % 2 == 0) 28_000_000L else 38_000_000L // jitter around 33 ms
            ts += step
            sec += step / NS
        }
        assertEquals(
            "±5 ms cadence jitter must not widen the horizon",
            BASE_HORIZON, comp.effectiveHorizonSec, 1e-4f
        )
    }

    // ---- 4. boundaries ---------------------------------------------------------------------

    @Test
    fun testHorizonNeverExceedsEightyMilliseconds() {
        val comp = LatencyCompensator()
        comp.setTargetTrackerCadenceHz(1) // absurdly slow configured cadence
        val lastTs = feedConstantVelocity(comp, 1_000_000_000L, 500_000_000L, 20)

        assertEquals("Effective horizon must clamp to the 80 ms ceiling", 0.080f, comp.effectiveHorizonSec, 1e-3f)

        val atCeiling = predictedX(comp, lastTs + 80_000_000L, lastTs)
        val beyond = predictedX(comp, lastTs + 5_000_000_000L, lastTs)
        assertEquals("Prediction must saturate at the ceiling", atCeiling, beyond, 1e-6f)
    }

    @Test
    fun testConfiguredCadencePropertyClampAndDisable() {
        val comp = LatencyCompensator()
        comp.maxHorizonSec = 0.200f
        assertEquals("maxHorizonSec is the base horizon and clamps to 80 ms", 0.080f, comp.maxHorizonSec, 1e-6f)

        // A zero base horizon disables prediction and cadence must not resurrect it.
        comp.maxHorizonSec = 0f
        val lastTs = feedConstantVelocity(comp, 2_000_000_000L, DT_15HZ_NS, 8)
        assertEquals("Disabled horizon must stay zero", 0f, comp.effectiveHorizonSec, 0f)
        val poseX = SPEED_MPS * ((lastTs - 2_000_000_000L).toDouble() / NS).toFloat()
        assertEquals(
            "Disabled horizon must return the unpredicted pose",
            poseX, predictedX(comp, lastTs + 30_000_000L, lastTs), 1e-6f
        )
    }

    @Test
    fun testResetDropsMeasuredCadenceButKeepsConfiguredCadence() {
        val comp = LatencyCompensator()
        comp.setTargetTrackerCadenceHz(15)
        feedConstantVelocity(comp, 1_000_000_000L, DT_15HZ_NS, 15)
        assertTrue(comp.effectiveHorizonSec > 0.076f)

        comp.reset()
        assertEquals(
            "Reset must snap straight to the configured-cadence horizon (no slow re-convergence)",
            0.0766667f, comp.effectiveHorizonSec, 5e-4f
        )

        // Clearing the configuration returns the horizon to the base after gentle decay.
        comp.setTargetTrackerCadenceHz(0)
        val lastTs = feedConstantVelocity(comp, 5_000_000_000L, DT_30HZ_NS, 60)
        assertEquals(BASE_HORIZON, comp.effectiveHorizonSec, 1e-3f)
        assertTrue(lastTs > 5_000_000_000L)
    }

    // ---- 5. taper --------------------------------------------------------------------------

    @Test
    fun testTaperProgressionAndThirtyFivePercentEndpointAttenuation() {
        val comp = LatencyCompensator(maxHorizonSec = BASE_HORIZON)
        val lastTs = feedConstantVelocity(comp, 3_000_000_000L, DT_30HZ_NS, 16)
        assertEquals(BASE_HORIZON, comp.effectiveHorizonSec, 1e-6f)

        val lastSec = (lastTs - 3_000_000_000L).toDouble() / NS
        val baseX = (SPEED_MPS * lastSec).toFloat()

        // u = 0.25, 0.5, 0.75, 1.0 -> gain = 1 - 0.35 * u^2
        val fractions = floatArrayOf(0.25f, 0.5f, 0.75f, 1.0f)
        var prevAdvance = 0f
        for (u in fractions) {
            val deltaSec = BASE_HORIZON * u
            val advance = predictedX(comp, lastTs + (deltaSec * NS).toLong(), lastTs) - baseX
            val expected = SPEED_MPS * deltaSec * (1f - 0.35f * u * u)
            assertEquals("Taper gain at u=$u", expected, advance, 2e-4f)
            assertTrue("Advance must increase with delta (u=$u)", advance > prevAdvance)
            prevAdvance = advance
        }

        assertEquals(
            "Endpoint (u = 1) must attenuate the raw advance by 35%",
            ENDPOINT_ADVANCE, prevAdvance, 2e-4f
        )

        // Continuity past the horizon: no jump, no reverse motion.
        val beyond = predictedX(comp, lastTs + 200_000_000L, lastTs) - baseX
        assertEquals("Prediction beyond the horizon must equal the endpoint", prevAdvance, beyond, 1e-6f)
    }

    @Test
    fun testTaperAtAdaptiveFifteenHertzHorizon() {
        val comp = LatencyCompensator()
        val lastTs = feedConstantVelocity(comp, 3_000_000_000L, DT_15HZ_NS, 15)
        val horizon = comp.effectiveHorizonSec

        val lastSec = (lastTs - 3_000_000_000L).toDouble() / NS
        val baseX = (SPEED_MPS * lastSec).toFloat()

        val advance = predictedX(comp, lastTs + (horizon * NS).toLong(), lastTs) - baseX
        assertEquals(
            "At the adaptive horizon the gain must still be the documented 65%",
            SPEED_MPS * horizon * 0.65f, advance, 2e-3f
        )
        assertTrue("Adaptive-horizon endpoint advance must stay positive", advance > 0f)
    }

    // ---- 6. continuity across sample arrival ------------------------------------------------

    @Test
    fun testPredictionRecoversForwardWhenNextSampleArrives() {
        val comp = LatencyCompensator()
        var ts = 6_000_000_000L
        var sec = 0.0
        for (i in 0 until 15) {
            ts = 6_000_000_000L + i * DT_15HZ_NS
            sec = (i * DT_15HZ_NS) / NS
            comp.update(floatArrayOf((SPEED_MPS * sec).toFloat(), 0f, -0.5f), qIdentity, ts)
        }

        // Across several sample arrivals, predictions from successive capture instants must join
        // up monotonically: the frame rendered late in interval k must sit behind the frame
        // rendered early in interval k+1. No backward pull when the new sample lands.
        var previous = predictedX(comp, ts + 50_000_000L, ts)
        for (k in 1..10) {
            val captureNs = ts + k * DT_15HZ_NS
            val secAtCapture = sec + (k * DT_15HZ_NS) / NS
            comp.update(
                floatArrayOf((SPEED_MPS * secAtCapture).toFloat(), 0f, -0.5f),
                qIdentity,
                captureNs
            )
            val lateInInterval = predictedX(comp, captureNs + 50_000_000L, captureNs)
            val earlyNextInterval = predictedX(comp, captureNs + DT_15HZ_NS + 10_000_000L, captureNs)
            assertTrue(
                "Prediction must advance across the sample boundary (interval $k)",
                lateInInterval > previous
            )
            assertTrue(
                "Prediction must not jump by more than ~one tracking interval (interval $k)",
                earlyNextInterval - lateInInterval < SPEED_MPS * (DT_15HZ_NS / NS.toFloat()) + 2e-3f
            )
            previous = lateInInterval
        }
    }

    @Test
    fun testPredictionStaysMonotoneWhileHorizonWidens() {
        val comp = LatencyCompensator()
        comp.setTargetTrackerCadenceHz(30)
        var ts = feedConstantVelocity(comp, 7_000_000_000L, DT_30HZ_NS, 10)

        comp.setTargetTrackerCadenceHz(15)
        var previous = predictedX(comp, ts + 60_000_000L, ts)
        var sec = (ts - 7_000_000_000L).toDouble() / NS
        for (i in 1..10) {
            ts += DT_15HZ_NS
            sec += DT_15HZ_NS / NS
            comp.update(floatArrayOf((SPEED_MPS * sec).toFloat(), 0f, -0.5f), qIdentity, ts)
            val current = predictedX(comp, ts + 60_000_000L, ts)
            assertTrue(
                "Widening the horizon must never pull the prediction backwards (step $i)",
                current > previous
            )
            previous = current
        }
    }

    // ---- 7. disabled / invalid input --------------------------------------------------------

    @Test
    fun testPredictionDisabledAndInvalidInputsAreUnchanged() {
        val pipeline = SignalPipeline()
        val comp = pipeline.latencyCompensator

        // Steady motion at 15 Hz, well into TRACKING.
        var ts = 8_000_000_000L
        var sec = 0.0
        for (i in 0 until 12) {
            ts = 8_000_000_000L + i * DT_15HZ_NS
            sec = (i * DT_15HZ_NS) / NS
            val matrix = PoseDecomposer.recompose(
                floatArrayOf((SPEED_MPS * sec).toFloat(), 0f, -0.5f),
                qIdentity,
                floatArrayOf(1f, 1f, 1f)
            )
            pipeline.processSnapshot(trackingSnapshot(ts, matrix), nowNs = ts)
        }
        val latest = pipeline.getLatestState()
        assertEquals(FaceLifecycle.State.TRACKING, latest.lifecycle)

        val unpredicted = pipeline.consumeLatestPredictedState(ts + 40_000_000L, predictionEnabled = false)
        assertEquals(
            "Prediction disabled must return the unfiltered-by-extrapolation pose",
            latest.translation[0], unpredicted.translation[0], 1e-6f
        )

        // Render time at or before capture -> no extrapolation.
        assertEquals(
            "Render time before capture must not extrapolate",
            latest.translation[0],
            predictedX(comp, ts - 10_000_000L, ts),
            1e-6f
        )

        // Non-finite / negative extra lead must not extrapolate or throw.
        comp.extraLeadMs = Float.NaN
        assertEquals(latest.translation[0], predictedX(comp, ts, ts), 1e-6f)
        comp.extraLeadMs = -50f
        assertEquals(latest.translation[0], predictedX(comp, ts, ts), 1e-6f)
        comp.extraLeadMs = 0f

        // No samples at all -> identity state, no extrapolation, no crash.
        val fresh = LatencyCompensator()
        val outT = FloatArray(3) { 9f }
        val outQ = FloatArray(4)
        fresh.predict(1_000_000_000L, outT, outQ)
        assertEquals(0f, outT[0], 0f)
        assertEquals(BASE_HORIZON, fresh.effectiveHorizonSec, 1e-6f)

        // Degenerate cadence configuration and degenerate timestamps must be harmless.
        comp.setTargetTrackerCadenceHz(-5)
        comp.update(floatArrayOf(0f, 0f, -0.5f), qIdentity, ts) // duplicate timestamp
        assertFalse("Horizon must remain finite", comp.effectiveHorizonSec.isNaN())
        assertTrue(comp.effectiveHorizonSec in 0f..0.080f)
    }

    private fun trackingSnapshot(timestampNs: Long, poseMatrix: FloatArray): FaceGeometrySnapshot {
        val landmarks = FloatArray(478 * 3)
        landmarks[234 * 3] = 0.35f; landmarks[234 * 3 + 1] = 0.5f
        landmarks[454 * 3] = 0.65f; landmarks[454 * 3 + 1] = 0.5f
        return FaceGeometrySnapshot.create(
            timestampNs = timestampNs,
            imageWidth = 640,
            imageHeight = 480,
            rotationDegrees = 0,
            isFrontCamera = true,
            isTracking = true,
            landmarks = landmarks,
            rawPoseMatrix = poseMatrix,
            blendshapes = emptyMap(),
            sensorTimestampNs = timestampNs
        )
    }
}