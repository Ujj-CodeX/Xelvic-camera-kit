package com.example.engine.signal

import com.example.engine.perception.FaceGeometrySnapshot
import org.junit.Assert.assertEquals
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
import kotlin.math.sqrt

/**
 * Tests the [FaceRegionRigidity] motion gate as wired into [SignalPipeline]: feature-flag
 * isolation, still-frame clamping, fast-motion release, gated-quaternion integrity and
 * tracking-loss/reset behaviour.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RegionRigidityGateIntegrationUnitTest {

    private val frameNs = 33_333_333L
    private val baseT0 = 1_000_000_000L

    // Deterministic jitter cycle so variance comparisons are reproducible, not stochastic.
    private val jitter = floatArrayOf(
        0.0030f, -0.0022f, 0.0018f, -0.0026f, 0.0024f, -0.0014f, 0.0028f, -0.0020f
    )

    /** easeInMs = 0 so TRACKING is reached on frame 2 and gating can start on frame 3. */
    private fun pipeline(
        rigidity: FaceRegionRigidity = FaceRegionRigidity(),
        enabled: Boolean
    ): SignalPipeline {
        val p = SignalPipeline(
            lifecycle = FaceLifecycle(easeInMs = 0L),
            regionRigidity = rigidity,
        )
        p.isRegionRigidityEnabled = enabled
        return p
    }

    private fun landmarks(offsetU: Float, offsetV: Float): FloatArray {
        val lm = FloatArray(478 * 3)
        for (i in 0 until 478) {
            lm[i * 3] = 0.5f + (((i * 37) % 100) / 100f - 0.5f) * 0.6f + offsetU
            lm[i * 3 + 1] = 0.5f + (((i * 53) % 100) / 100f - 0.5f) * 0.6f + offsetV
        }
        return lm
    }

    private fun poseMatrix(tx: Float, ty: Float, tz: Float = -0.5f, yawRad: Float = 0f): FloatArray {
        val c = cos(yawRad)
        val s = sin(yawRad)
        val m = FloatArray(16) { 0f }
        m[0] = c; m[2] = -s
        m[5] = 1f
        m[8] = s; m[10] = c
        m[12] = tx; m[13] = ty; m[14] = tz; m[15] = 1f
        return m
    }

    private fun snapshot(
        timestampNs: Long,
        matrix: FloatArray?,
        landmarks: FloatArray?,
        isTracking: Boolean = true
    ) = FaceGeometrySnapshot.create(
        timestampNs = timestampNs,
        imageWidth = 640, imageHeight = 480, rotationDegrees = 0,
        isFrontCamera = true, isTracking = isTracking,
        landmarks = landmarks, rawPoseMatrix = matrix,
        blendshapes = emptyMap(),
        modelSha256 = FaceGeometrySnapshot.EXPECTED_MODEL_SHA256,
        imageToViewTransform = FloatArray(9)
    )

    @Test
    fun testDisabledFlagIsBitIdenticalToLegacyPipelineRegardlessOfRigidityConfig() {
        // Two different rigidity configurations must produce identical output while disabled.
        val a = pipeline(FaceRegionRigidity(gateGain = 0.5f), enabled = false)
        val b = pipeline(FaceRegionRigidity(gateGain = 1.0f, motionHalfScale = 0.002f), enabled = false)

        var t = baseT0
        for (i in 0 until 12) {
            val m = poseMatrix(0.004f * i, 0f)
            val lm = landmarks(0.002f * i, 0f)
            val sa = a.processSnapshot(snapshot(t, m, lm), t)
            val sb = b.processSnapshot(snapshot(t, m, lm), t)
            for (k in 0 until 16) {
                assertEquals("Flag off must preserve legacy pose at index $k", sa.poseMatrix[k], sb.poseMatrix[k], 0f)
            }
            assertNull("Disabled flag must not publish rigidity state", sa.regionRigidity)
            t += frameNs
        }
    }

    @Test
    fun testEnabledGateReducesStillFramePoseJitter() {
        val off = pipeline(enabled = false)
        val on = pipeline(enabled = true)

        var sumOff = 0.0
        var sumOn = 0.0
        var count = 0
        var t = baseT0
        // Static landmarks (head at rest) with a jittering tracker pose: the canonical
        // "sticker swims on a stationary face" condition.
        val lm = landmarks(0f, 0f)
        for (i in 0 until 40) {
            val m = poseMatrix(jitter[i % jitter.size], 0f)
            val sOff = off.processSnapshot(snapshot(t, m, lm), t)
            val sOn = on.processSnapshot(snapshot(t, m, lm), t)
            if (i >= 8) { // let both pipelines reach TRACKING and drop the ease-in transient
                sumOff += sOff.translation[0].toDouble() * sOff.translation[0]
                sumOn += sOn.translation[0].toDouble() * sOn.translation[0]
                count++
            }
            t += frameNs
        }
        val rmsOff = sqrt(sumOff / count)
        val rmsOn = sqrt(sumOn / count)
        assertTrue("Gate must reduce still-frame pose RMS: off=$rmsOff on=$rmsOn", rmsOn < rmsOff)
        assertNotNull("Enabled flag must publish rigidity state", on.getLatestState().regionRigidity)
    }

    @Test
    fun testEnabledGateReleasesDuringFastMotion() {
        val off = pipeline(enabled = false)
        val on = pipeline(enabled = true)

        var t = baseT0
        val stepMeters = 0.006f
        val stepCrop = 0.03f // large apparent motion per frame -> gate must release
        var worstDelta = 0f
        for (i in 0 until 20) {
            val lm = landmarks(stepCrop * i, 0f)
            val m = poseMatrix(stepMeters * i, 0f)
            val sOff = off.processSnapshot(snapshot(t, m, lm), t)
            val sOn = on.processSnapshot(snapshot(t, m, lm), t)
            if (i >= 10) {
                worstDelta = maxOf(worstDelta, abs(sOn.translation[0] - sOff.translation[0]))
            }
            t += frameNs
        }
        assertTrue(
            "Fast motion must not be materially clamped: worst delta ${worstDelta}m vs step ${stepMeters}m",
            worstDelta < stepMeters * 0.5f
        )
    }

    @Test
    fun testGatedRotationStaysUnitNorm() {
        val on = pipeline(enabled = true)
        var t = baseT0
        val lm = landmarks(0f, 0f)
        for (i in 0 until 20) {
            val m = poseMatrix(0f, 0f, yawRad = 0.25f + jitter[i % jitter.size])
            val s = on.processSnapshot(snapshot(t, m, lm), t)
            val q = s.rotation
            val len = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
            assertEquals("Gated quaternion must stay unit norm", 1f, len, 1e-4f)
            t += frameNs
        }
    }

    @Test
    fun testTrackingLossAndResetClearGateHistory() {
        val on = pipeline(enabled = true)
        var t = baseT0
        val lm = landmarks(0f, 0f)

        // Establish gating.
        for (i in 0 until 10) {
            on.processSnapshot(snapshot(t, poseMatrix(jitter[i % jitter.size], 0f), lm), t)
            t += frameNs
        }
        assertNotNull("Gating must be active before tracking loss", on.getLatestState().regionRigidity)

        // Tracking loss: published state must carry no rigidity information, and history must clear.
        val lost = on.processSnapshot(snapshot(t, null, null, isTracking = false), t)
        assertNull("Tracking loss must clear published rigidity state", lost.regionRigidity)
        t += frameNs

        // First frame after loss is a history seed -> no rigidity state, so it cannot be gated.
        val recovered = on.processSnapshot(snapshot(t, poseMatrix(0.01f, 0f), landmarks(0.01f, 0f)), t)
        assertNull("First post-loss frame must re-seed rigidity history", recovered.regionRigidity)

        // Second frame after loss scores normally again.
        t += frameNs
        val resumed = on.processSnapshot(snapshot(t, poseMatrix(0.01f, 0f), landmarks(0.01f, 0f)), t)
        assertNotNull("Gating must resume on the frame after the re-seed", resumed.regionRigidity)

        // pipeline.reset() must also clear history.
        on.reset()
        assertNull(on.getLatestState().regionRigidity)
        assertNull(
            "First frame after reset() is a history seed and must not gate",
            on.processSnapshot(snapshot(t + frameNs, poseMatrix(0.01f, 0f), landmarks(0.01f, 0f)), t + frameNs)
                .regionRigidity
        )
    }

    @Test
    fun testZeroGateGainBehavesAsNoOpWhenEnabled() {
        val off = pipeline(enabled = false)
        val zeroGain = pipeline(FaceRegionRigidity(gateGain = 0f), enabled = true)

        var t = baseT0
        val lm = landmarks(0f, 0f)
        for (i in 0 until 15) {
            val m = poseMatrix(jitter[i % jitter.size], 0f)
            val a = off.processSnapshot(snapshot(t, m, lm), t)
            val b = zeroGain.processSnapshot(snapshot(t, m, lm), t)
            for (k in 0 until 16) {
                assertEquals("gateGain=0 must be a no-op at index $k", a.poseMatrix[k], b.poseMatrix[k], 0f)
            }
            t += frameNs
        }
    }
}