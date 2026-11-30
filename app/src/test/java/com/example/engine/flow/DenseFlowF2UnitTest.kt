package com.example.engine.flow

import com.example.engine.signal.FaceRegionRigidity
import com.example.engine.signal.OneEuroFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Deterministic regression tests for F2 — dense optical flow + independent motion adaptation.
 *
 * Everything here runs on synthetic, deterministic imagery (no device, no camera, no MediaPipe):
 *
 * 1. Stationary face + noise: flow is negligible and the adaptive cutoff stays at `minCutoff`.
 * 2. Genuine translation and rotation: the field recovers a known shift, and a rotation produces a
 *    large *magnitude* with a near-zero *mean vector* (the property the motion signal relies on).
 * 3. Timestamp mismatch and stale frames: exact-timestamp lookup, gap rejection.
 * 4. Invalid / missing flow and recovery.
 * 5. No output-feedback dependency in the One-Euro adaptation.
 * 6. Flow confidence and regional reliability weighting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DenseFlowF2UnitTest {

    // --- Synthetic imagery ---

    /** Isotropic-ish texture with two crossing sinusoids and a fine third term (well-conditioned). */
    private fun pattern(x: Double, y: Double): Double =
        128.0 +
            55.0 * sin(0.55 * x) * cos(0.41 * y) +
            38.0 * sin(0.83 * y + 0.31 * x) +
            18.0 * cos(1.21 * x - 0.77 * y)

    private fun bilinearPattern(x: Double, y: Double): Double {
        val x0 = kotlin.math.floor(x).toInt()
        val y0 = kotlin.math.floor(y).toInt()
        val fx = x - x0
        val fy = y - y0
        val a = pattern(x0.toDouble(), y0.toDouble())
        val b = pattern((x0 + 1).toDouble(), y0.toDouble())
        val c = pattern(x0.toDouble(), (y0 + 1).toDouble())
        val d = pattern((x0 + 1).toDouble(), (y0 + 1).toDouble())
        val top = a + (b - a) * fx
        val bottom = c + (d - c) * fx
        return top + (bottom - top) * fy
    }

    private fun toByte(v: Double): Byte = v.toInt().coerceIn(0, 255).toByte()

    /** `cur(x,y) = ref(x - dx, y - dy)` — i.e. the texture translated by (+dx, +dy). */
    private fun translatedImage(w: Int, h: Int, dx: Double, dy: Double, noise: Int, seed: Long): ByteArray {
        val rnd = java.util.Random(seed)
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var v = bilinearPattern(x - dx, y - dy)
                if (noise > 0) v += (rnd.nextDouble() * 2.0 - 1.0) * noise
                out[y * w + x] = toByte(v)
            }
        }
        return out
    }

    /** `cur(x) = ref(R^-1 x)` about the image centre — i.e. the texture rotated by `+theta`. */
    private fun rotatedImage(w: Int, h: Int, theta: Double, noise: Int, seed: Long): ByteArray {
        val rnd = java.util.Random(seed)
        val out = ByteArray(w * h)
        val cx = (w - 1) * 0.5
        val cy = (h - 1) * 0.5
        val c = cos(theta)
        val s = sin(theta)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val rx = x - cx
                val ry = y - cy
                // Inverse rotation of the sample position gives a forward rotation of the image.
                val sx = c * rx + s * ry + cx
                val sy = -s * rx + c * ry + cy
                var v = bilinearPattern(sx, sy)
                if (noise > 0) v += (rnd.nextDouble() * 2.0 - 1.0) * noise
                out[y * w + x] = toByte(v)
            }
        }
        return out
    }

    private fun meanValidMagnitude(dx: FloatArray, dy: FloatArray): Float {
        var sum = 0f
        var n = 0
        for (i in dx.indices) {
            if (dx[i].isFinite() && dy[i].isFinite()) {
                sum += kotlin.math.sqrt(dx[i] * dx[i] + dy[i] * dy[i])
                n++
            }
        }
        return if (n > 0) sum / n else 0f
    }

    private fun meanValidComponent(values: FloatArray): Float {
        var sum = 0f
        var n = 0
        for (v in values) {
            if (v.isFinite()) {
                sum += v
                n++
            }
        }
        return if (n > 0) sum / n else 0f
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Stationary face with noisy landmarks
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testStationaryFramesWithNoiseProduceNegligibleFlowAndNoAdaptationBoost() {
        val w = 40
        val h = 40
        // Same underlying texture, independent acquisition noise on each frame.
        val ref = translatedImage(w, h, 0.0, 0.0, noise = 4, seed = 11L)
        val cur = translatedImage(w, h, 0.0, 0.0, noise = 4, seed = 12L)

        val flow = DenseOpticalFlow()
        val dx = FloatArray(w * h)
        val dy = FloatArray(w * h)
        assertTrue(flow.estimate(ref, cur, w, h, dx, dy))
        assertTrue("stationary pair must produce some texture-valid cells", flow.summary.validCount > 0)

        val stationaryMagnitude = meanValidMagnitude(dx, dy)
        assertTrue(
            "stationary+noise flow magnitude $stationaryMagnitude px must be sub-pixel-ish",
            stationaryMagnitude < 1.0f
        )

        // A genuine 3 px translation must be clearly distinguishable from the noise floor.
        val moved = translatedImage(w, h, 3.0, 0.0, noise = 4, seed = 13L)
        assertTrue(flow.estimate(ref, moved, w, h, dx, dy))
        val movingMagnitude = meanValidMagnitude(dx, dy)
        assertTrue(
            "moving flow ($movingMagnitude px) must be much larger than stationary ($stationaryMagnitude px)",
            movingMagnitude > stationaryMagnitude * 2.5f
        )

        // With an external measurement of ~0 the adaptive cutoff must collapse to minCutoff:
        // no boost, no output-feedback loop to keep it open.
        val filter = OneEuroFilter(
            minCutoff = 1.0f,
            beta = 10.0f,
            dCutoff = 1.0f,
            highVelocityBeta = 500f,
            highSpeedThreshold = 0.05f
        )
        filter.filter(0.5f, 0L, 0f)
        filter.filter(0.5001f, 33_333_333L, 0f)
        assertEquals("stationary external speed must not boost the cutoff", 1.0f, filter.lastCutoffHz, 1e-4f)
        assertTrue(filter.lastUsedExternalMotion)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Genuine translational and rotational motion
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testTranslationIsRecoveredAndRotationProducesFlowMagnitudeWithoutVectorBias() {
        val w = 40
        val h = 40
        val flow = DenseOpticalFlow()
        val dx = FloatArray(w * h)
        val dy = FloatArray(w * h)

        // --- Translation by (+3, -2) ---
        val ref = translatedImage(w, h, 0.0, 0.0, noise = 0, seed = 21L)
        val shifted = translatedImage(w, h, 3.0, -2.0, noise = 0, seed = 21L)
        assertTrue(flow.estimate(ref, shifted, w, h, dx, dy))
        val center = (h / 2) * w + (w / 2)
        assertTrue("centre cell must be valid", dx[center].isFinite())
        assertEquals("recovered dx", 3.0f, dx[center], 0.6f)
        assertEquals("recovered dy", -2.0f, dy[center], 0.6f)
        val translationMeanDx = meanValidComponent(dx)

        // --- Rotation by 0.15 rad ---
        val rotated = rotatedImage(w, h, 0.15, noise = 0, seed = 21L)
        assertTrue(flow.estimate(ref, rotated, w, h, dx, dy))
        val rotMagnitude = meanValidMagnitude(dx, dy)
        assertTrue("rotation must produce a real flow magnitude, got $rotMagnitude px", rotMagnitude > 1.0f)
        // Rotation about the centre is antisymmetric: magnitudes add up, the vector mean cancels.
        // Compared against the translation case (whose mean is ~3 px) rather than an absolute bound
        // so the assertion does not depend on which cells happen to be texture-valid.
        val rotationMeanDx = meanValidComponent(dx)
        assertTrue(
            "rotation must not bias the mean flow vector (meanDx=$rotationMeanDx vs translation $translationMeanDx)",
            abs(rotationMeanDx) < abs(translationMeanDx) * 0.5f
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Flow timestamp mismatch and stale frames
    // ---------------------------------------------------------------------------------------------

    private fun syntheticLandmarks(): FloatArray {
        val lm = FloatArray(478 * 3)
        for (i in 0 until 478) {
            lm[i * 3] = 0.2f + (i % 11) / 11f * 0.6f
            lm[i * 3 + 1] = 0.2f + ((i * 7) % 11) / 11f * 0.6f
            lm[i * 3 + 2] = 0f
        }
        return lm
    }

    private fun inlinePipeline(maxPairGapNs: Long = 100_000_000L): DenseFlowPipeline =
        DenseFlowPipeline(
            config = DenseFlowPipeline.Config(enabled = true, maxPairGapNs = maxPairGapNs),
            nowNs = { 0L },
            executorOverride = DenseFlowPipeline.FlowTaskExecutor { it.run() }
        )

    @Test
    fun testFlowIsLookedUpByExactTimestampAndStalePairsAreRejected() {
        val pipeline = inlinePipeline(maxPairGapNs = 60_000_000L)
        val landmarks = syntheticLandmarks()
        val analysisW = 100
        val analysisH = 100

        val roi1 = pipeline.planRoi(landmarks, analysisW, analysisH, 1_000_000_000L)
        assertNotNull(roi1)
        val luma = ByteArray(roi1!!.cellCount) { (it % 251).toByte() }
        pipeline.submit(roi1, luma, 1_000_000_000L, 1L)
        assertNull("the reference frame of a pair publishes no field", pipeline.resultFor(1_000_000_000L))

        val roi2 = pipeline.planRoi(landmarks, analysisW, analysisH, 1_033_333_333L)
        assertEquals("a compatible rect must be reused so the pair is spatially aligned", roi1, roi2)
        pipeline.submit(roi2!!, luma, 1_033_333_333L, 2L)

        val field = pipeline.resultFor(1_033_333_333L)
        assertNotNull("flow must be available for the frame that closes the pair", field)
        assertNull("flow must not be attributed to the reference frame", pipeline.resultFor(1_000_000_000L))
        assertNull("flow must not be attributed to an unknown frame", pipeline.resultFor(1_050_000_000L))

        assertTrue(field!!.isFreshFor(1_033_333_333L, 100_000_000L))
        assertFalse("a field for another frame is never fresh", field.isFreshFor(1_000_000_000L, 100_000_000L))
        assertFalse("a field older than the allowed gap is stale", field.isFreshFor(1_033_333_333L, 10_000_000L))

        // A gap beyond maxPairGapNs is not a consecutive pair: no field, pair rejected.
        val rejectedBefore = pipeline.pairRejectedCount
        val roi3 = pipeline.planRoi(landmarks, analysisW, analysisH, 1_233_333_333L)
        assertNotNull(roi3)
        pipeline.submit(roi3!!, luma, 1_233_333_333L, 3L)
        assertNull("a stale pair must produce no flow", pipeline.resultFor(1_233_333_333L))
        assertTrue("stale pair must be counted as rejected", pipeline.pairRejectedCount > rejectedBefore)

        // Recovery: the frame after the re-anchor forms a fresh, valid pair.
        val roi4 = pipeline.planRoi(landmarks, analysisW, analysisH, 1_266_666_666L)
        pipeline.submit(roi4!!, luma, 1_266_666_666L, 4L)
        assertNotNull("flow must recover on the next valid pair", pipeline.resultFor(1_266_666_666L))
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Invalid / missing flow and recovery
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testMissingAndMalformedFlowFallsBackSafelyThenRecovers() {
        // No landmarks => no ROI => no flow, and no exception.
        val pipeline = inlinePipeline()
        assertNull(pipeline.planRoi(null, 100, 100, 1_000_000_000L))
        assertNull(pipeline.planRoi(syntheticLandmarks(), 0, 100, 1_000_000_000L))

        val landmarks = syntheticLandmarks()
        val roiA = pipeline.planRoi(landmarks, 100, 100, 1_000_000_000L)!!
        pipeline.submit(roiA, ByteArray(roiA.cellCount), 1_000_000_000L, 1L)

        // A pair whose geometry does not match the reference must be dropped, not mis-paired.
        val rogue = FlowRoi(100, 100, 0, 0, 16, 16, 5)
        pipeline.submit(rogue, ByteArray(rogue.cellCount), 1_033_333_333L, 2L)
        assertNull("geometry mismatch must not publish flow", pipeline.resultFor(1_033_333_333L))

        // The rejected frame becomes the new reference, so the next frame re-anchors once more...
        val roiC = pipeline.planRoi(landmarks, 100, 100, 1_066_666_666L)!!
        pipeline.submit(roiC, ByteArray(roiC.cellCount), 1_066_666_666L, 3L)
        assertNull("re-anchoring frame publishes no flow", pipeline.resultFor(1_066_666_666L))

        // ...and the pair after that is consistent again.
        val roiD = pipeline.planRoi(landmarks, 100, 100, 1_100_000_000L)!!
        pipeline.submit(roiD, ByteArray(roiD.cellCount), 1_100_000_000L, 4L)
        assertNotNull("flow must recover after a rejected pair", pipeline.resultFor(1_100_000_000L))

        // With no measurement the One-Euro filter uses the raw-input-derivative fallback, which is
        // still not output-derived.
        val filter = OneEuroFilter(minCutoff = 1.0f, beta = 0.0f, dCutoff = 200.0f)
        filter.filter(0f, 0L)
        filter.filter(2f, 33_333_333L)
        assertFalse(filter.lastUsedExternalMotion)
        assertTrue("fallback must use the raw-input derivative", filter.lastAdaptationSpeed > 40f)
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Motion adaptation without output-feedback dependency
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testAdaptationSpeedNeverDerivesFromTheFilterOutput() {
        val filter = OneEuroFilter(minCutoff = 1.0f, beta = 0.0f, dCutoff = 200.0f)

        // A large step at t=1: the (heavily smoothing) output lags far behind the input.
        filter.filter(0f, 0L)
        val afterStep = filter.filter(10f, 33_333_333L)
        assertTrue("precondition: output must lag a large step, was $afterStep", afterStep < 2.5f)
        assertTrue(
            "speed at the step must be the RAW derivative (10 / 33.3 ms ~= 300), was ${filter.lastAdaptationSpeed}",
            filter.lastAdaptationSpeed > 250f
        )

        // Hold the input constant. An output-derived speed would stay large for many samples while
        // the output climbed; a raw-input-derived speed collapses immediately.
        for (step in 2..9) {
            filter.filter(10f, step * 33_333_333L)
        }
        assertTrue(
            "constant input must yield zero adaptation speed, was ${filter.lastAdaptationSpeed}",
            filter.lastAdaptationSpeed < 0.01f
        )
        assertEquals(
            "cutoff must fall back to minCutoff once the input is settled",
            1.0f,
            filter.lastCutoffHz,
            1e-4f
        )

        // An independent measurement overrides the fallback entirely.
        filter.filter(10f, 10 * 33_333_333L, 2.0f)
        assertTrue(filter.lastUsedExternalMotion)
        assertEquals(2.0f, filter.lastAdaptationSpeed, 1e-4f)
        // beta == 0 and highVelocityBeta == 0 => cutoff is just minCutoff.
        assertEquals(1.0f, filter.lastCutoffHz, 1e-4f)

        // ... and with a non-zero beta it opens exactly by beta * measuredSpeed.
        val boosted = OneEuroFilter(minCutoff = 1.0f, beta = 4.0f, dCutoff = 1.0f)
        boosted.filter(0f, 0L)
        boosted.filter(0f, 33_333_333L, 1.5f)
        assertEquals(7.0f, boosted.lastCutoffHz, 1e-3f)
        assertTrue(boosted.lastUsedExternalMotion)
    }

    // ---------------------------------------------------------------------------------------------
    // 6. Flow confidence and regional weighting
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testFlowConfidenceAndRegionalReliabilityWeighting() {
        // Flat ROI => no texture => no valid cells, so the field must not drive the gate.
        val flat = DenseOpticalFlow()
        val w = 32
        val h = 32
        val flatRef = ByteArray(w * h) { 128.toByte() }
        val flatCur = ByteArray(w * h) { 128.toByte() }
        assertTrue(flat.estimate(flatRef, flatCur, w, h, FloatArray(w * h), FloatArray(w * h)))
        assertEquals("a textureless ROI must yield no motion measurement", 0, flat.summary.validCount)

        // Textured ROI => valid cells.
        val textured = DenseOpticalFlow()
        val texRef = translatedImage(w, h, 0.0, 0.0, noise = 0, seed = 31L)
        val texCur = translatedImage(w, h, 1.0, 1.0, noise = 0, seed = 31L)
        assertTrue(textured.estimate(texRef, texCur, w, h, FloatArray(w * h), FloatArray(w * h)))
        assertTrue("textured ROI must produce valid cells", textured.summary.validCount > 0)

        // Pipeline-level confidence: textureless input is not confident.
        val pipeline = inlinePipeline()
        val landmarks = syntheticLandmarks()
        val roi = pipeline.planRoi(landmarks, 100, 100, 1_000_000_000L)!!
        val blank = ByteArray(roi.cellCount) { 128.toByte() }
        pipeline.submit(roi, blank, 1_000_000_000L, 1L)
        pipeline.submit(roi, blank, 1_033_333_333L, 2L)
        val blankField = pipeline.resultFor(1_033_333_333L)
        assertNotNull(blankField)
        assertEquals("textureless field confidence must be 0", 0.0f, blankField!!.confidence, 1e-6f)

        // Regional weighting: for a uniform field, M is a convex combination of the region means,
        // so it must equal the uniform magnitude and scale linearly with it.
        val rigidity = FaceRegionRigidity()
        val lm = syntheticLandmarks()
        val roiUniform = FlowRoi(100, 100, 0, 0, 20, 20, 5)
        val ts1 = 1_000_000_000L
        val ts2 = 1_033_333_333L
        assertNull("first sample must seed history", rigidity.evaluate(lm, emptyMap(), ts1, null))

        val onePx = uniformField(roiUniform, dxPx = 2.0f, dyPx = 0.0f, confidence = 1.0f, ts = ts2, refTs = ts1)
        val stateOne = rigidity.evaluate(lm, emptyMap(), ts2, onePx)
        assertNotNull(stateOne)
        // 2 px over a 100 px analysis width == 0.02 normalised-crop units per frame.
        assertEquals(0.02f, stateOne!!.rawMotion, 0.002f)

        val rigidity2 = FaceRegionRigidity()
        assertNull(rigidity2.evaluate(lm, emptyMap(), ts1, null))
        val twoPx = uniformField(roiUniform, dxPx = 4.0f, dyPx = 0.0f, confidence = 1.0f, ts = ts2, refTs = ts1)
        val stateTwo = rigidity2.evaluate(lm, emptyMap(), ts2, twoPx)
        assertNotNull(stateTwo)
        assertEquals(
            "regional weighting must be linear in the measured flow",
            stateOne.rawMotion * 2f,
            stateTwo!!.rawMotion,
            0.004f
        )
        assertTrue(
            "more motion must release the gate",
            stateTwo.gate < stateOne.gate
        )

        // Timestamp-mismatched flow must be ignored: stationary landmarks then report ~0 motion.
        val rigidity3 = FaceRegionRigidity()
        assertNull(rigidity3.evaluate(lm, emptyMap(), ts1, null))
        val staleField = uniformField(roiUniform, dxPx = 4.0f, dyPx = 0.0f, confidence = 1.0f, ts = ts1 + 1L, refTs = ts1)
        val stateStale = rigidity3.evaluate(lm, emptyMap(), ts2, staleField)
        assertNotNull(stateStale)
        assertEquals("mismatched flow must not drive the gate", 0.0f, stateStale!!.rawMotion, 1e-4f)
        assertEquals("stationary landmarks must fully clamp the gate", 1.0f, stateStale.gate, 1e-4f)

        // Low-confidence flow must also be ignored (falls back to landmark differencing).
        val rigidity4 = FaceRegionRigidity()
        assertNull(rigidity4.evaluate(lm, emptyMap(), ts1, null))
        val lowConf = uniformField(roiUniform, dxPx = 4.0f, dyPx = 0.0f, confidence = 0.05f, ts = ts2, refTs = ts1)
        val stateLowConf = rigidity4.evaluate(lm, emptyMap(), ts2, lowConf)
        assertNotNull(stateLowConf)
        assertEquals(0.0f, stateLowConf!!.rawMotion, 1e-4f)
    }

    private fun uniformField(
        roi: FlowRoi,
        dxPx: Float,
        dyPx: Float,
        confidence: Float,
        ts: Long,
        refTs: Long
    ): FlowField {
        val cells = roi.cellCount
        return FlowField(
            timestampNs = ts,
            referenceTimestampNs = refTs,
            frameNumber = 2L,
            referenceFrameNumber = 1L,
            roi = roi,
            dxPx = FloatArray(cells) { dxPx },
            dyPx = FloatArray(cells) { dyPx },
            validCount = cells,
            texturedCount = cells,
            validFraction = 1f,
            confidence = confidence,
            meanMagnitudePx = kotlin.math.sqrt(dxPx * dxPx + dyPx * dyPx),
            p90MagnitudePx = kotlin.math.sqrt(dxPx * dxPx + dyPx * dyPx),
            dtSec = (ts - refTs).toFloat() / 1_000_000_000f
        )
    }
}