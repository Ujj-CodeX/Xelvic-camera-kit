package com.example

import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.scene.AnchorResolver
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.CompiledNode
import com.example.engine.scene.PropertySlots
import com.example.engine.scene.RigidAttachment
import com.example.engine.scene.SceneEvaluator
import com.example.engine.scene.SignalBus
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * BUG-04 tracking-latency correction.
 *
 * Headless only: deterministic synthetic poses and fake timestamps. This suite pins the timestamp
 * contract (no filter progress without elapsed time, snap on clock regression), the target-motion
 * adaptive law (stationary jitter stays damped, sustained motion does not accumulate lag), frame
 * rate independence, reacquisition, and the package-level eyewear/occluder anchor consistency.
 * Hardware jitter acceptance remains a device gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Bug04TrackingLatencyUnitTest {

    private val dtNs = 16_666_667L

    // ---------------------------------------------------------------------------------------------
    // Timestamp handling
    // ---------------------------------------------------------------------------------------------

    @Test
    fun duplicateTimestampDoesNotAdvanceTheFilter() {
        val evaluator = SceneEvaluator(maxNodes = 4)
        val effect = effectWithNode(RigidAttachment(positionDampingMs = 60f, rotationDampingMs = 0f, minDampingMs = 8f))
        var t = 0L
        t += dtNs
        evaluator.evaluate(effect, trackingPose(t, -0.5f), effect.propertySlots)
        t += dtNs
        val first = trackingPose(t, -0.49f)
        evaluator.evaluate(effect, first, effect.propertySlots)
        val afterFirst = worldZ(evaluator, 0)

        // The same capture timestamp is rendered again (e.g. a second evaluation for one sample).
        // No time has elapsed, so the damped pose must not advance toward the new target.
        evaluator.evaluate(effect, trackingPose(t, -0.40f), effect.propertySlots)
        assertEquals(
            "a duplicate timestamp must not apply another filter step",
            afterFirst,
            worldZ(evaluator, 0),
            1e-5f
        )
        assertTrue(
            "precondition: the first sample is genuinely lagging the target",
            afterFirst > targetZ(-0.5f) && afterFirst < targetZ(-0.49f)
        )
    }

    @Test
    fun backwardTimestampSnapsInsteadOfInventingElapsedTime() {
        val evaluator = SceneEvaluator(maxNodes = 4)
        val effect = effectWithNode(RigidAttachment(positionDampingMs = 60f, rotationDampingMs = 0f, minDampingMs = 8f))
        var t = 0L
        t += dtNs
        evaluator.evaluate(effect, trackingPose(t, -0.5f), effect.propertySlots)
        t += dtNs
        evaluator.evaluate(effect, trackingPose(t, -0.49f), effect.propertySlots)

        // Clock regression is a discontinuity: snap rather than step with a fabricated 1/60 s.
        evaluator.evaluate(effect, trackingPose(t - 30_000_000L, -0.30f), effect.propertySlots)
        assertEquals("a backward clock must snap to the true target", targetZ(-0.30f), worldZ(evaluator, 0), 1e-4f)
    }

    // ---------------------------------------------------------------------------------------------
    // Adaptive damping: jitter vs sustained motion
    // ---------------------------------------------------------------------------------------------

    @Test
    fun stationaryJitterStaysDampedWhileSustainedMotionDoesNotAccumulateLag() {
        val evaluator = SceneEvaluator(maxNodes = 4)
        val effect = effectWithNode(RigidAttachment(positionDampingMs = 45f, rotationDampingMs = 0f, minDampingMs = 8f))
        var t = 0L
        val jitterSamples = ArrayList<Float>()
        // 60 Hz alternating ±6 mm landmark noise around a stationary face.
        repeat(80) { i ->
            t += dtNs
            val jitter = if (i % 2 == 0) 0.006f else -0.006f
            evaluator.evaluate(effect, trackingPose(t, -0.5f + jitter), effect.propertySlots)
            if (i >= 40) jitterSamples.add(worldZ(evaluator, 0))
        }
        val residualJitter = jitterSamples.max() - jitterSamples.min()
        assertTrue(
            "stationary jitter must stay strongly damped; residual=${residualJitter * 1000f} mm",
            residualJitter < 0.004f
        )

        // Sustained 0.36 m/s ramp: the adaptive filter must open and follow, not keep smoothing.
        repeat(60) { i ->
            t += dtNs
            evaluator.evaluate(effect, trackingPose(t, -0.5f + i * 0.006f), effect.propertySlots)
        }
        val finalTarget = -0.5f + 59 * 0.006f
        val lag = abs(targetZ(finalTarget) - worldZ(evaluator, 0))
        assertTrue("sustained motion lag must stay bounded; lag=${lag * 1000f} mm", lag < 0.002f)
    }

    @Test
    fun adaptiveDampingIsFrameRateIndependent() {
        val effect = effectWithNode(RigidAttachment(positionDampingMs = 45f, rotationDampingMs = 0f, minDampingMs = 8f))
        val ev30 = SceneEvaluator(maxNodes = 4)
        val ev60 = SceneEvaluator(maxNodes = 4)
        runRamp(ev30, effect, hz = 30)
        runRamp(ev60, effect, hz = 60)
        assertEquals(
            "30 Hz and 60 Hz must converge to the same pose for equal elapsed time",
            worldZ(ev30, 0),
            worldZ(ev60, 0),
            0.002f
        )
    }

    @Test
    fun reacquisitionAfterADuplicateTimestampHoldSnaps() {
        val evaluator = SceneEvaluator(maxNodes = 4)
        val effect = effectWithNode(RigidAttachment(positionDampingMs = 120f, rotationDampingMs = 0f, minDampingMs = 8f))
        var t = 0L
        t += dtNs
        val first = trackingPose(t, -0.5f)
        evaluator.evaluate(effect, first, effect.propertySlots)
        evaluator.evaluate(effect, trackingPose(t, -0.40f), effect.propertySlots) // duplicate timestamp
        t += dtNs
        evaluator.evaluate(effect, trackingPose(t, -0.35f), effect.propertySlots)
        assertTrue("precondition: the filter is lagging", worldZ(evaluator, 0) < targetZ(-0.35f))

        val reacquired = trackingPose(t + dtNs, -0.20f).copy(acquisitionTimeNs = t + dtNs)
        evaluator.evaluate(effect, reacquired, effect.propertySlots)
        assertEquals("reacquisition must snap", targetZ(-0.20f), worldZ(evaluator, 0), 1e-4f)
    }

    // ---------------------------------------------------------------------------------------------
    // Package-level eyewear/occluder anchor consistency
    // ---------------------------------------------------------------------------------------------

    @Test
    fun eyewearAndHeadOccluderShareTheRigidAnchor() {
        val assetsRoot = listOf(
            File("src/main/assets"),
            File("app/src/main/assets"),
            File("../app/src/main/assets")
        ).firstOrNull { it.exists() } ?: throw IllegalStateException("assets root not found")
        val dir = File(assetsRoot, "filters/approved_rectangular_eyewear")
        val json = JSONObject(File(dir, "manifest.json").readText())
        assertTrue("package must remain valid", PackageValidator.validateManifest(json).isValid)
        val effect = Compiler.compile(json, dir)

        val model = effect.nodes.first { it.id == "eyewear_model" }
        val headOccluder = effect.nodes.first { it.id == "head_depth" }
        assertEquals("eyewear model anchor", "rigid_eyes_center", model.anchor)
        assertEquals("head occluder must use the same rigid anchor as the eyewear", "rigid_eyes_center", headOccluder.anchor)
        assertEquals("occluder calibration must be unchanged", -0.12f, headOccluder.basePosition[1], 1e-6f)
        val faceMeshOccluder = effect.nodes.first { it.id == "face_depth" }
        assertEquals("faceMesh occluder remains anchor-free", null, faceMeshOccluder.anchor)

        // A blink moves eyes_center but both rigid-anchored nodes move together.
        val resolver = AnchorResolver()
        val base = liveFace(emptyMap())
        val blink = liveFace(
            mapOf(
                159 to floatArrayOf(-0.02f, 0.03f, 0.02f),
                145 to floatArrayOf(-0.02f, -0.03f, 0.02f),
                386 to floatArrayOf(0.02f, 0.03f, 0.02f),
                374 to floatArrayOf(0.02f, -0.03f, 0.02f)
            )
        )
        val modelBase = FloatArray(3)
        val occluderBase = FloatArray(3)
        val modelBlink = FloatArray(3)
        val occluderBlink = FloatArray(3)
        resolver.resolveAnchor(model.anchor!!, base, modelBase)
        resolver.resolveAnchor(headOccluder.anchor!!, base, occluderBase)
        resolver.resolveAnchor(model.anchor!!, blink, modelBlink)
        resolver.resolveAnchor(headOccluder.anchor!!, blink, occluderBlink)
        assertTrue("both rigid anchors must be identical", abs(modelBase[0] - occluderBase[0]) < 1e-6f)
        assertTrue("both rigid anchors must move identically on a blink", abs(modelBlink[1] - occluderBlink[1]) < 1e-6f)
        assertFalse(
            "the rigid pair must not inherit eyes_center's eyelid motion",
            abs(modelBlink[1] - modelBase[1]) > 1e-3f
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun runRamp(evaluator: SceneEvaluator, effect: CompiledEffect, hz: Int) {
        val stepNs = 1_000_000_000L / hz
        // Snap at t = 1 step, then one second of a 0.36 m/s constant-velocity move. Both cadences
        // end at the same absolute time and final target.
        evaluator.evaluate(effect, trackingPose(stepNs, -0.5f), effect.propertySlots)
        for (i in 1..hz) {
            val t = (i + 1L) * stepNs
            val z = -0.5f + (i / hz.toFloat()) * 0.36f
            evaluator.evaluate(effect, trackingPose(t, z), effect.propertySlots)
        }
    }

    private fun effectWithNode(attachment: RigidAttachment?): CompiledEffect {
        val node = CompiledNode(
            index = 0, id = "rigid", parentIndex = -1, tags = emptyList(), type = "model",
            anchor = "head_center", basePosition = floatArrayOf(0f, 0f, 0f),
            baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
            rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f,
            renderOrder = 0, attachment = attachment
        )
        return CompiledEffect(
            packageId = "bug04_latency_effect", packageName = "BUG-04 latency", schemaVersion = "xfilter/3",
            nodes = listOf(node), materials = emptyMap(), assets = emptyMap(), lighting = null,
            signalBus = SignalBus(1, emptyList(), emptyMap()),
            behaviorRunner = BehaviorRunner(emptyList(), emptyList(), emptyList(), emptyList(), 1),
            anchorResolver = AnchorResolver(emptyMap()), propertySlots = PropertySlots(1)
        )
    }

    private fun trackingPose(timestampNs: Long, z: Float): FaceState {
        val pose = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, z, 1f
        )
        return FaceState(
            timestampNs = timestampNs,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            isVisible = true,
            poseMatrix = pose,
            landmarkPoseMatrix = pose.clone(),
            faceWidth = 0.14f
        )
    }

    /** World Z an undamped node reaches: pose translation + the head_center anchor Z. */
    private fun targetZ(poseZ: Float): Float = poseZ + AnchorResolver.DEFAULT_HEAD_CENTER_Z_FW * 0.14f

    private fun worldZ(evaluator: SceneEvaluator, node: Int): Float = evaluator.worldMatrices[node * 16 + 14]

    private fun liveFace(extraPosePoints: Map<Int, FloatArray>): FaceState {
        val fovYCropDeg = 68f
        val cropAspect = 9f / 16f
        val fCrop = com.example.engine.signal.FacePoseAdapter.focalFactorFromFovY(fovYCropDeg)
        val tx = 0.02f
        val ty = -0.01f
        val tz = -0.46f
        val pose = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            tx, ty, tz, 1f
        )
        val points = HashMap<Int, FloatArray>()
        points[234] = floatArrayOf(-0.07f, 0f, 0f)
        points[454] = floatArrayOf(0.07f, 0f, 0f)
        points[10] = floatArrayOf(0f, 0.062f, 0.025f)
        points[152] = floatArrayOf(0f, -0.062f, 0.025f)
        points[33] = floatArrayOf(-0.04f, 0.02f, 0.02f)
        points[133] = floatArrayOf(-0.02f, 0.02f, 0.02f)
        points[263] = floatArrayOf(0.04f, 0.02f, 0.02f)
        points[362] = floatArrayOf(0.02f, 0.02f, 0.02f)
        points[159] = floatArrayOf(-0.03f, 0.03f, 0.02f)
        points[145] = floatArrayOf(-0.03f, 0.01f, 0.02f)
        points[386] = floatArrayOf(0.03f, 0.03f, 0.02f)
        points[374] = floatArrayOf(0.03f, 0.01f, 0.02f)
        points[1] = floatArrayOf(0f, -0.02f, 0.03f)
        points[6] = floatArrayOf(0f, 0.03f, 0.02f)
        points[13] = floatArrayOf(0f, -0.02f, 0.02f)
        points[168] = floatArrayOf(0f, 0.05f, 0.02f)
        points[280] = floatArrayOf(0.05f, -0.02f, 0.02f)
        points[50] = floatArrayOf(-0.05f, -0.02f, 0.02f)
        points.putAll(extraPosePoints)

        val absZ = -tz
        val wCam = 2.0f * absZ * cropAspect / fCrop
        val hCam = 2.0f * absZ / fCrop
        val landmarks = FloatArray(478 * 3)
        for (i in 0 until 478) {
            landmarks[i * 3] = 0.5f
            landmarks[i * 3 + 1] = 0.5f
            landmarks[i * 3 + 2] = 0f
        }
        for ((id, p) in points) {
            val camX = p[0] + tx
            val camY = p[1] + ty
            val camZ = p[2] + tz
            landmarks[id * 3] = 0.5f + camX / wCam
            landmarks[id * 3 + 1] = 0.5f - camY / hCam
            landmarks[id * 3 + 2] = (-absZ - camZ) / wCam
        }
        return FaceState(
            isVisible = true,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            poseMatrix = pose,
            landmarkPoseMatrix = pose.clone(),
            faceWidth = 0.14f,
            landmarks = landmarks,
            projectionParams = com.example.engine.signal.ProjectionParams(
                fovYDeg = fovYCropDeg,
                fovXDeg = 42f,
                cropAspectRatio = cropAspect,
                isCalibratedFromIntrinsics = true
            )
        )
    }

    @Suppress("unused")
    private fun yawPose(yawDeg: Float): FloatArray {
        val r = Math.toRadians(yawDeg.toDouble()).toFloat()
        val c = cos(r); val s = sin(r)
        return floatArrayOf(
            c, 0f, -s, 0f,
            0f, 1f, 0f, 0f,
            s, 0f, c, 0f,
            0f, 0f, -0.45f, 1f
        )
    }
}