package com.example

import android.opengl.Matrix
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.LegacyAdapters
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
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState
import com.example.engine.signal.ProjectionParams
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * BUG-04 — expression-resistant rigid anchor and opt-in adaptive rigid-attachment damping.
 *
 * Headless: deterministic synthetic landmarks and fake timestamps; device acceptance (stationary
 * jitter metrics on hardware) remains a release gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Bug04RigidAttachmentUnitTest {

    // ---------------------------------------------------------------------------------------------
    // Rigid anchor
    // ---------------------------------------------------------------------------------------------

    @Test
    fun blinkMovesEyesCenterButNotRigidEyesCenter() {
        val fw = 0.14f
        val base = liveFace(emptyMap(), yawDeg = 0f, fw = fw)
        // Blink: upper/lower eyelid rows move toward the eye midline; corners and iris unchanged.
        val blink = liveFace(
            mapOf(
                159 to floatArrayOf(-0.02f, 0.03f, 0.02f),
                145 to floatArrayOf(-0.02f, -0.03f, 0.02f),
                386 to floatArrayOf(0.02f, 0.03f, 0.02f),
                374 to floatArrayOf(0.02f, -0.03f, 0.02f)
            ),
            yawDeg = 0f,
            fw = fw
        )
        val resolver = AnchorResolver()
        val oldOut = FloatArray(3)
        val rigidOut = FloatArray(3)
        val oldBlink = FloatArray(3)
        val rigidBlink = FloatArray(3)
        resolver.resolveAnchor("eyes_center", base, oldOut)
        resolver.resolveAnchor("rigid_eyes_center", base, rigidOut)
        resolver.resolveAnchor("eyes_center", blink, oldBlink)
        resolver.resolveAnchor("rigid_eyes_center", blink, rigidBlink)

        val oldMove = dist(oldOut, oldBlink)
        val rigidMove = dist(rigidOut, rigidBlink)
        assertTrue("eyes_center must move on a blink ($oldMove)", oldMove > 0.005f)
        assertTrue("rigid_eyes_center must ignore eyelid motion ($rigidMove)", rigidMove < 1e-4f)
        assertTrue("rigid anchor must be strictly less sensitive than eyes_center", rigidMove < oldMove * 0.05f)
    }

    @Test
    fun rigidEyesCenterKeepsEyesCenterCalibrationAndStaticFallback() {
        val fw = 0.14f
        val state = liveFace(
            mapOf(
                33 to floatArrayOf(-0.04f, 0.02f, 0.02f),
                133 to floatArrayOf(-0.02f, 0.02f, 0.02f),
                263 to floatArrayOf(0.04f, 0.02f, 0.02f),
                362 to floatArrayOf(0.02f, 0.02f, 0.02f),
                159 to floatArrayOf(-0.02f, 0.02f, 0.02f),
                145 to floatArrayOf(-0.02f, 0.02f, 0.02f),
                386 to floatArrayOf(0.02f, 0.02f, 0.02f),
                374 to floatArrayOf(0.02f, 0.02f, 0.02f)
            ),
            yawDeg = 0f,
            fw = fw
        )
        val resolver = AnchorResolver()
        val eyesCenter = FloatArray(3)
        val rigid = FloatArray(3)
        resolver.resolveAnchor("eyes_center", state, eyesCenter)
        resolver.resolveAnchor("rigid_eyes_center", state, rigid)
        // When every eye landmark is at the same place, the two anchors agree exactly.
        assertEquals(eyesCenter[0], rigid[0], 1e-5f)
        assertEquals(eyesCenter[1], rigid[1], 1e-5f)
        assertEquals(eyesCenter[2], rigid[2], 1e-5f)

        // Static fallback equals eyes_center's documented fallback [0, 0.14, 0.16].
        val static = FaceState(isVisible = true, faceWidth = fw)
        resolver.resolveAnchor("rigid_eyes_center", static, rigid)
        assertEquals(0f, rigid[0], 1e-6f)
        assertEquals(0.14f, rigid[1], 1e-6f)
        assertEquals(0.16f, rigid[2], 1e-6f)
        assertTrue(AnchorResolver.isKnownAnchor("rigid_eyes_center", emptyMap()))
        assertTrue("anchor.rigidEyesCenter@1 must be advertised", CapabilityRegistry.isFeatureSupported("anchor.rigidEyesCenter@1"))
    }

    // ---------------------------------------------------------------------------------------------
    // Adaptive damping
    // ---------------------------------------------------------------------------------------------

    @Test
    fun stationaryJitterIsSuppressedButRapidMotionHasBoundedLag() {
        val evaluator = SceneEvaluator(maxNodes = 4)
        val effect = effectWithNode(RigidAttachment(positionDampingMs = 60f, rotationDampingMs = 0f, minDampingMs = 8f))
        val offsets = ArrayList<Float>()
        var tNs = 0L
        // 60 Hz frames, ±4 mm alternating jitter around the target.
        repeat(40) { i ->
            tNs += 16_666_667L
            val jitter = if (i % 2 == 0) 0.004f else -0.004f
            evaluator.evaluate(effect, trackingPose(tNs, 0f, 0f, -0.5f + jitter), effect.propertySlots)
            if (i >= 20) offsets.add(worldZ(evaluator, 0))
        }
        val residualJitter = (offsets.maxOrNull()!! - offsets.minOrNull()!!)
        assertTrue("damping must shrink stationary jitter; residual=$residualJitter", residualJitter < 0.003f)

        // Rapid but persistent motion: the damped node follows with bounded lag, not stuck.
        var t2 = tNs
        var lastY = worldZ(evaluator, 0)
        repeat(60) { i ->
            t2 += 16_666_667L
            val targetY = -0.5f + i * 0.006f // ~0.36 m/s
            evaluator.evaluate(effect, trackingPose(t2, 0f, 0f, targetY), effect.propertySlots)
            lastY = worldZ(evaluator, 0)
        }
        val finalTarget = -0.5f + 59 * 0.006f
        val lag = abs(finalTarget - lastY)
        assertTrue("rapid motion must track within a bounded lag; lag=$lag", lag < 0.04f)
        assertEquals(
            "the adaptive filter must reach minDampingMs under fast motion",
            RigidAttachment.DEFAULT_MIN_DAMPING_MS,
            adaptiveTauForTest(60f, 8f, 2.0f),
            1e-4f
        )
    }

    @Test
    fun rotationIsDampedAndScaleNeverBreathes() {
        val evaluator = SceneEvaluator(maxNodes = 4)
        val effect = effectWithNode(RigidAttachment(positionDampingMs = 0f, rotationDampingMs = 80f, minDampingMs = 8f))
        var t = 0L
        // First frame: target yaw 0.
        t += 16_666_667L
        evaluator.evaluate(effect, trackingPose(t, 0f, 0f, -0.5f), effect.propertySlots)
        // Second frame: yaw jumps 30 degrees. The damped rotation must be less than the target.
        t += 16_666_667L
        val body = trackingPose(t, 30f, 0f, -0.5f)
        evaluator.evaluate(effect, body, effect.propertySlots)
        val dampedYaw = abs(yawOf(worldMatrix(evaluator, 0)))
        assertTrue("damped yaw must trail the target (got $dampedYaw)", dampedYaw > 0f && dampedYaw < 30f)

        // Scale columns stay exactly at the target scale on every frame (no breathing).
        val w = worldMatrix(evaluator, 0)
        val sx = sqrt(w[0] * w[0] + w[1] * w[1] + w[2] * w[2])
        val sy = sqrt(w[4] * w[4] + w[5] * w[5] + w[6] * w[6])
        assertEquals("scale X must not be damped", 0.14f, sx, 1e-4f)
        assertEquals("scale Y must not be damped", 0.14f, sy, 1e-4f)
    }

    @Test
    fun dampingIsFrameRateIndependent() {
        // Same target motion over the same wall-clock span at 30 Hz and 60 Hz must converge equally.
        val effect = effectWithNode(RigidAttachment(positionDampingMs = 60f, rotationDampingMs = 0f, minDampingMs = 60f, adaptive = false))
        val ev30 = SceneEvaluator(maxNodes = 4)
        val ev60 = SceneEvaluator(maxNodes = 4)
        var t30 = 0L
        var t60 = 0L
        // Snap frame.
        t30 += 33_333_333L
        t60 += 16_666_667L
        ev30.evaluate(effect, trackingPose(t30, 0f, 0f, -0.5f), effect.propertySlots)
        ev60.evaluate(effect, trackingPose(t60, 0f, 0f, -0.5f), effect.propertySlots)
        // One 100 ms step expressed as 3 frames at 30 Hz and 6 frames at 60 Hz.
        repeat(3) {
            t30 += 33_333_333L
            ev30.evaluate(effect, trackingPose(t30, 0f, 0f, -0.4f), effect.propertySlots)
        }
        repeat(6) {
            t60 += 16_666_667L
            ev60.evaluate(effect, trackingPose(t60, 0f, 0f, -0.4f), effect.propertySlots)
        }
        assertEquals(
            "30 Hz and 60 Hz must converge to the same position for equal elapsed time",
            worldZ(ev30, 0),
            worldZ(ev60, 0),
            0.002f
        )
    }

    @Test
    fun faceLossAndReacquisitionSnapInsteadOfAnimatingFromStalePose() {
        val evaluator = SceneEvaluator(maxNodes = 4)
        val effect = effectWithNode(RigidAttachment(positionDampingMs = 60f, rotationDampingMs = 0f, minDampingMs = 8f))
        var t = 0L
        t += 16_666_667L
        val acquired = trackingPose(t, 0f, 0f, -0.5f)
        evaluator.evaluate(effect, acquired, effect.propertySlots)
        t += 16_666_667L
        evaluator.evaluate(effect, trackingPose(t, 0f, 0f, -0.49f), effect.propertySlots)

        // Face lost: lifecycle HOLD drains fadeWeight/opacity to zero, which hides the node and
        // drops its damping state (BehaviorRunner applies the fade to the slots).
        t += 16_666_667L
        effect.propertySlots.opacity[0] = 0f
        val lost = trackingPose(t, 0f, 0f, -0.49f).copy(
            lifecycle = FaceLifecycle.State.HOLD,
            fadeWeight = 0f,
            acquisitionTimeNs = acquired.acquisitionTimeNs
        )
        evaluator.evaluate(effect, lost, effect.propertySlots)
        assertTrue("a faded-out face hides the stage node", !evaluator.isNodeVisible[0])

        // Reacquired at a different pose and a new acquisition timestamp: first frame snaps.
        t += 16_666_667L
        effect.propertySlots.opacity[0] = 1f
        val reacquired = trackingPose(t, 0f, 0f, -0.5f).copy(acquisitionTimeNs = t)
        evaluator.evaluate(effect, reacquired, effect.propertySlots)
        assertEquals("reacquisition must snap to the target Z", targetZ(-0.5f), worldZ(evaluator, 0), 1e-4f)
    }

    @Test
    fun aDifferentFaceIndexSnapsAndResetClearsDamping() {
        val evaluator = SceneEvaluator(maxNodes = 4)
        val effect = effectWithNode(RigidAttachment(positionDampingMs = 120f, rotationDampingMs = 0f, minDampingMs = 8f))
        var t = 0L
        t += 16_666_667L
        evaluator.evaluate(effect, trackingPose(t, 0f, 0f, -0.5f, faceIndex = 0), effect.propertySlots)
        t += 16_666_667L
        evaluator.evaluate(effect, trackingPose(t, 0f, 0f, -0.45f, faceIndex = 0), effect.propertySlots)
        val damped = worldZ(evaluator, 0)
        assertTrue("precondition: second frame is still lagging", damped > -0.5f && damped < -0.45f)

        // Face slot changes (multi-face): the new face must not inherit the old face's filter.
        t += 16_666_667L
        evaluator.evaluate(effect, trackingPose(t, 0f, 0f, -0.45f, faceIndex = 1), effect.propertySlots)
        assertEquals("a different face index must snap", targetZ(-0.45f), worldZ(evaluator, 0), 1e-4f)

        // Reset clears state: the next evaluation snap, not continue the old filter.
        evaluator.resetAttachmentDamping()
        t += 16_666_667L
        evaluator.evaluate(effect, trackingPose(t, 0f, 0f, -0.30f, faceIndex = 1), effect.propertySlots)
        assertEquals("reset must force a snap", targetZ(-0.30f), worldZ(evaluator, 0), 1e-4f)
    }

    @Test
    fun nodesWithoutAttachmentAreUnchanged() {
        // Negative control: the same jittering pose with no attachment must not be damped.
        val evaluator = SceneEvaluator(maxNodes = 4)
        val effect = effectWithNode(null)
        var t = 0L
        val samples = ArrayList<Float>()
        repeat(10) { i ->
            t += 16_666_667L
            val y = -0.5f + if (i % 2 == 0) 0.004f else -0.004f
            evaluator.evaluate(effect, trackingPose(t, 0f, 0f, y), effect.propertySlots)
            samples.add(worldZ(evaluator, 0))
        }
        val spread = samples.max() - samples.min()
        assertTrue("non-damped node must track the full jitter (spread=$spread)", spread > 0.007f)
    }

    // ---------------------------------------------------------------------------------------------
    // Validation, compilation and package opt-in
    // ---------------------------------------------------------------------------------------------

    @Test
    fun invalidAttachmentDeclarationsFailClosed() {
        fun message(attachmentJson: String, nodeType: String = "model", parent: String? = null): String {
            val manifest = JSONObject(
                """
                {
                  "schema": "xfilter/3", "id": "bug04", "name": "BUG-04",
                  "assets": [ { "id": "m", "type": "model", "path": "m.glb" } ],
                  "materials": { "mat": { "template": "unlit@1" } },
                  "nodes": [
                    ${if (parent != null) """{"id":"parent","type":"group"},""" else ""}
                    { "id": "n", "type": "$nodeType", "anchor": "eyes_center", "asset": "m",
                      "material": "mat"${if (parent != null) """, "parent": "$parent"""" else ""},
                      "attachment": $attachmentJson }
                  ]
                }
                """.trimIndent()
            )
            val result = PackageValidator.validateManifest(manifest)
            assertFalse("attachment $attachmentJson must be rejected", result.isValid)
            return result.errorReason ?: ""
        }
        assertTrue(message("""{ "mode": "rigidHeadPose", "positionDampingMs": -1 }""").contains("positionDampingMs"))
        assertTrue(message("""{ "mode": "rigidHeadPose", "positionDampingMs": 60, "minDampingMs": 120 }""").contains("minDampingMs"))
        assertTrue(message("""{ "mode": "rigidHeadPose", "bogus": 1 }""").contains("bogus"))
        assertTrue(message("""{ "mode": "smooth" }""").contains("mode"))
        assertTrue(message("""{ "mode": "rigidHeadPose", "adaptive": "yes" }""").contains("adaptive"))
        assertTrue(message("""{ "mode": "rigidHeadPose" }""", nodeType = "faceMesh").contains("faceMesh"))
        assertTrue(message("""{ "mode": "rigidHeadPose" }""", nodeType = "occluder").contains("occluder"))
        assertTrue(message("""{ "mode": "rigidHeadPose" }""", parent = "parent").contains("child"))
    }

    @Test
    fun aRigidModelCompilesWithAttachmentAndLegacyAdapterMapsIt() {
        val manifest = JSONObject(
            """
            {
              "schema": "xfilter/3", "id": "bug04", "name": "BUG-04",
              "assets": [ { "id": "m", "type": "model", "path": "m.glb" } ],
              "materials": { "mat": { "template": "unlit@1" } },
              "nodes": [
                { "id": "n", "type": "model", "anchor": "rigid_eyes_center", "asset": "m",
                  "material": "mat", "attachment": { "mode": "rigidHeadPose" } }
              ]
            }
            """.trimIndent()
        )
        assertTrue(PackageValidator.validateManifest(manifest).isValid)
        val effect = Compiler.compile(manifest, File("."))
        val node = effect.nodes.first { it.id == "n" }
        assertNotNull("attachment must compile", node.attachment)
        assertEquals(RigidAttachment.DEFAULT_POSITION_DAMPING_MS, node.attachment!!.positionDampingMs, 1e-4f)
        assertEquals("rigid_eyes_center", node.anchor)

        // Legacy R&D adapter: an `attachment` block on a MODEL_3D layer maps to the canonical one.
        val legacy = JSONObject(
            """
            {
              "packageFormat": "xelvic-filter-rnd", "schemaVersion": 3,
              "id": "legacy_rigid", "name": "Legacy Rigid",
              "assets": [ { "id": "a", "mediaType": "model/gltf-binary", "path": "a.glb" } ],
              "layers": [ {
                "id": "eyewear", "type": "MODEL_3D",
                "lods": [ { "tier": "A", "asset": "a.glb" } ],
                "anchor": { "type": "eyes_center" },
                "attachment": { "mode": "RIGID_HEAD_POSE", "poseSmoothing": "translation_plus_quaternion_slerp", "boundedPrediction": true }
              } ]
            }
            """.trimIndent()
        )
        val adapted = LegacyAdapters.adapt(legacy)
        val adaptedModel = adapted.getJSONArray("nodes").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }.first { it.optString("type") == "model" }
        }
        val adaptedAttachment = adaptedModel.optJSONObject("attachment")
        assertNotNull("legacy attachment must not be dropped", adaptedAttachment)
        assertEquals("rigidHeadPose", adaptedAttachment!!.optString("mode"))
        assertTrue(adaptedAttachment.optBoolean("adaptive"))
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
            packageId = "bug04_effect", packageName = "BUG-04", schemaVersion = "xfilter/3",
            nodes = listOf(node), materials = emptyMap(), assets = emptyMap(), lighting = null,
            signalBus = SignalBus(1, emptyList(), emptyMap()),
            behaviorRunner = BehaviorRunner(emptyList(), emptyList(), emptyList(), emptyList(), 1),
            anchorResolver = AnchorResolver(emptyMap()), propertySlots = PropertySlots(1)
        )
    }

    private fun trackingPose(
        timestampNs: Long,
        yawDeg: Float,
        pitchDeg: Float,
        z: Float,
        faceIndex: Int = 0
    ): FaceState {
        val yaw = Math.toRadians(yawDeg.toDouble()).toFloat()
        val pitch = Math.toRadians(pitchDeg.toDouble()).toFloat()
        val cy = cos(yaw); val sy = sin(yaw)
        val cp = cos(pitch); val sp = sin(pitch)
        val pose = floatArrayOf(
            cy, sy * sp, sy * cp, 0f,
            0f, cp, -sp, 0f,
            -sy, cy * sp, cy * cp, 0f,
            0f, 0f, z, 1f
        )
        return FaceState(
            timestampNs = timestampNs,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            isVisible = true,
            poseMatrix = pose,
            landmarkPoseMatrix = pose.clone(),
            faceWidth = 0.14f,
            faceIndex = faceIndex
        )
    }

    private fun worldMatrix(evaluator: SceneEvaluator, node: Int): FloatArray =
        evaluator.worldMatrices.copyOfRange(node * 16, node * 16 + 16)

    /** World Z the undamped node should reach: pose translation plus the head_center anchor Z. */
    private fun targetZ(poseZ: Float): Float = poseZ + AnchorResolver.DEFAULT_HEAD_CENTER_Z_FW * 0.14f

    private fun worldY(evaluator: SceneEvaluator, node: Int): Float = evaluator.worldMatrices[node * 16 + 13]

    private fun worldZ(evaluator: SceneEvaluator, node: Int): Float = evaluator.worldMatrices[node * 16 + 14]

    private fun yawOf(m: FloatArray): Float = Math.toDegrees(kotlin.math.atan2(m[8].toDouble(), m[10].toDouble())).toFloat()

    private fun dist(a: FloatArray, b: FloatArray): Float =
        sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))

    private fun sqrt(v: Float): Float = kotlin.math.sqrt(v)

    /** Mirrors SceneEvaluator.adaptiveTauMs for the assertion above (pure function, no state). */
    private fun adaptiveTauForTest(base: Float, min: Float, normalizedSpeed: Float): Float {
        val b = normalizedSpeed.coerceIn(0f, 1f)
        val s = b * b * (3f - 2f * b)
        return base + (min - base) * s
    }

    /** Builds a 478-landmark synthetic live face with a rigid Y-yaw pose (mirrors Phase 2 tests). */
    private fun liveFace(
        extraPosePoints: Map<Int, FloatArray>,
        yawDeg: Float,
        fw: Float
    ): FaceState {
        val fovYCropDeg = 68f
        val cropAspect = 9f / 16f
        val fCrop = FacePoseAdapter.focalFactorFromFovY(fovYCropDeg)
        val tx = 0.02f
        val ty = -0.01f
        val tz = -0.46f
        val yawRad = Math.toRadians(yawDeg.toDouble()).toFloat()
        val c = cos(yawRad)
        val s = sin(yawRad)
        val pose = floatArrayOf(
            c, 0f, -s, 0f,
            0f, 1f, 0f, 0f,
            s, 0f, c, 0f,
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
        points[1] = floatArrayOf(0f, -0.02f, 0.03f)
        points[6] = floatArrayOf(0f, 0.03f, 0.02f)
        points[13] = floatArrayOf(0f, -0.01f, 0.02f)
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
            val camX = pose[0] * p[0] + pose[4] * p[1] + pose[8] * p[2] + tx
            val camY = pose[1] * p[0] + pose[5] * p[1] + pose[9] * p[2] + ty
            val camZ = pose[2] * p[0] + pose[6] * p[1] + pose[10] * p[2] + tz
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
            faceWidth = fw,
            landmarks = landmarks,
            yawDeg = yawDeg,
            projectionParams = ProjectionParams(
                fovYDeg = fovYCropDeg,
                fovXDeg = 42f,
                cropAspectRatio = cropAspect,
                isCalibratedFromIntrinsics = true
            )
        )
    }
}
