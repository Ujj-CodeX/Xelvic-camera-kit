package com.example

import android.content.Context
import android.opengl.Matrix
import androidx.test.core.app.ApplicationProvider
import com.example.engine.debug.DebugOverlay
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.scene.AnchorResolver
import com.example.engine.scene.SceneEvaluator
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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Phase 2 — "Attachment-point parity" (Geometry & Head Binding audit, Section 06).
 *
 * Covers:
 *  - the ordered twelve-point Snap attachment-point contract and its canonical anchor names;
 *  - the new built-ins: Candide Center (documented approximation), Face Mesh Center (live mesh
 *    centroid), Left/Right Eyeball (iris #473 / #468), Left/Right Forehead, and the promoted
 *    `*_hairline` pair;
 *  - `cranium_center` as a new additive anchor (the pose origin / `head_center` are not re-based);
 *  - optional per-anchor orientation and additive Z offset, consumed by [SceneEvaluator];
 *  - capability re-advertising and [DebugOverlay] exposure;
 *  - backward compatibility: every pre-Phase-2 built-in static value is unchanged.
 *
 * JVM/Robolectric: contracts and math only; device capture remains a release gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase2AttachmentPointParityUnitTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    // ---------------------------------------------------------------------------------------------
    // 1. The twelve-point contract
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testAllTwelveSnapAttachmentPointsResolveToNamedAnchors() {
        val names = AnchorResolver.SNAP_ATTACHMENT_POINT_ANCHORS
        assertEquals("Snap documents twelve attachment points", 12, names.size)
        assertEquals("Attachment-point names must be unique", 12, names.toSet().size)
        for (name in names) {
            assertTrue("'$name' must be a built-in anchor", name in AnchorResolver.BUILT_IN_ANCHOR_NAMES)
        }

        val resolver = AnchorResolver()
        val state = FaceState(isVisible = true, faceWidth = 0.2f)
        val out = FloatArray(3)
        for (name in names) {
            out[0] = 0f; out[1] = 0f; out[2] = 0f
            resolver.resolveAnchor(name, state, out)
            assertFalse("'$name' must not resolve to the origin", isOrigin(out))
        }
        assertEquals("Every attachment point must resolve cleanly", 0L, resolver.unresolvedAnchorCount)

        // Forehead anchors clear the brow line (eyebrow level is around 0.25 FW in the static table).
        for (name in listOf("forehead", "forehead_left", "forehead_right")) {
            resolver.resolveAnchor(name, state, out)
            assertTrue("'$name' must sit above the brow line, y=${out[1]}", out[1] > 0.25f)
        }

        // Subject-side convention: *_left is negative X, *_right is positive X.
        for (pair in listOf(
            "forehead_left" to "forehead_right",
            "eyeball_left" to "eyeball_right",
            "cheek_left" to "cheek_right"
        )) {
            resolver.resolveAnchor(pair.first, state, out)
            assertTrue("${pair.first} must have negative X", out[0] < 0f)
            resolver.resolveAnchor(pair.second, state, out)
            assertTrue("${pair.second} must have positive X", out[0] > 0f)
        }

        assertTrue(AnchorResolver.isKnownAnchor("candide_center", emptyMap()))
        assertTrue(AnchorResolver.isKnownAnchor("face_mesh_center", emptyMap()))
        assertTrue(AnchorResolver.isKnownAnchor("cranium_center", emptyMap()))
        assertTrue(AnchorResolver.isKnownAnchor("forehead_left_hairline", emptyMap()))
        assertFalse(AnchorResolver.isKnownAnchor("not_an_anchor", emptyMap()))
    }

    @Test
    fun testPrePhase2BuiltInStaticValuesAreUnchanged() {
        val resolver = AnchorResolver()
        val state = FaceState(isVisible = true, faceWidth = 0.2f)
        val out = FloatArray(3)

        val expected = mapOf(
            "head_center" to floatArrayOf(0f, 0.20f, -0.12f),
            "forehead" to floatArrayOf(0f, 0.45f, 0.05f),
            "nose_tip" to floatArrayOf(0f, 0.0f, 0.25f),
            "nose_bridge" to floatArrayOf(0f, 0.15f, 0.18f),
            "chin" to floatArrayOf(0f, -0.50f, 0.05f),
            "mouth_center" to floatArrayOf(0f, -0.22f, 0.15f),
            "eye_left" to floatArrayOf(-0.18f, 0.15f, 0.08f),
            "eye_right" to floatArrayOf(0.18f, 0.15f, 0.08f),
            "eye_center" to floatArrayOf(0f, 0.15f, 0.12f),
            "eyes_center" to floatArrayOf(0f, 0.14f, 0.16f),
            "ear_left" to floatArrayOf(-0.50f, 0.05f, -0.15f),
            "ear_right" to floatArrayOf(0.50f, 0.05f, -0.15f),
            "cheek_left" to floatArrayOf(-0.28f, -0.05f, 0.08f),
            "cheek_right" to floatArrayOf(0.28f, -0.05f, 0.08f)
        )
        for ((name, value) in expected) {
            resolver.resolveAnchor(name, state, out)
            assertEquals("$name.x drifted", value[0], out[0], 1e-6f)
            assertEquals("$name.y drifted", value[1], out[1], 1e-6f)
            assertEquals("$name.z drifted", value[2], out[2], 1e-6f)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Eyeballs vs iris centres across yaw
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testEyeballAnchorsLandOnIrisCentresAcrossYaw() {
        val fw = 0.14f
        // Subject-right iris #468 at x<0, subject-left #473 at x>0 in the pose frame.
        val extra = mapOf(
            468 to floatArrayOf(-0.03f, 0.02f, 0.02f),
            473 to floatArrayOf(0.03f, 0.02f, 0.02f)
        )
        val resolver = AnchorResolver()
        val out = FloatArray(3)

        for (yawDeg in listOf(-40f, -20f, 0f, 20f, 40f)) {
            val state = liveFace(extra, yawDeg = yawDeg, fw = fw)

            resolver.resolveAnchor("eyeball_left", state, out)
            assertTrue("Yaw=$yawDeg eyeball_left must be subject-left", out[0] < 0f)
            assertEquals("Yaw=$yawDeg eyeball_left x", -0.03f / fw, out[0], 2e-3f)
            assertEquals("Yaw=$yawDeg eyeball_left y", 0.02f / fw, out[1], 2e-3f)
            assertEquals("Yaw=$yawDeg eyeball_left z", 0.02f / fw, out[2], 2e-3f)

            resolver.resolveAnchor("eyeball_right", state, out)
            assertTrue("Yaw=$yawDeg eyeball_right must be subject-right", out[0] > 0f)
            assertEquals("Yaw=$yawDeg eyeball_right x", 0.03f / fw, out[0], 2e-3f)
            assertEquals("Yaw=$yawDeg eyeball_right y", 0.02f / fw, out[1], 2e-3f)
            assertEquals("Yaw=$yawDeg eyeball_right z", 0.02f / fw, out[2], 2e-3f)
        }
        assertEquals(0L, resolver.unresolvedAnchorCount)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Foreheads clear the brow line (live)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testForeheadAnchorsClearTheLiveBrowLine() {
        val fw = 0.14f
        // Hairline/forehead points at y≈0.048-0.05 m; brow arch at y≈0.030 m.
        val extra = mapOf(
            297 to floatArrayOf(0.058f, 0.048f, 0.015f),
            338 to floatArrayOf(0.050f, 0.050f, 0.020f),
            332 to floatArrayOf(0.058f, 0.048f, 0.015f),
            67 to floatArrayOf(-0.058f, 0.048f, 0.015f),
            109 to floatArrayOf(-0.050f, 0.050f, 0.020f),
            103 to floatArrayOf(-0.058f, 0.048f, 0.015f),
            336 to floatArrayOf(0.045f, 0.030f, 0.020f),
            296 to floatArrayOf(0.030f, 0.030f, 0.020f),
            105 to floatArrayOf(-0.045f, 0.030f, 0.020f),
            334 to floatArrayOf(-0.030f, 0.030f, 0.020f)
        )

        for (yawDeg in listOf(-30f, 0f, 30f)) {
            val state = liveFace(extra, yawDeg = yawDeg, fw = fw)
            val resolver = AnchorResolver()
            val out = FloatArray(3)

            resolver.resolveAnchor("forehead_left", state, out)
            assertTrue("Yaw=$yawDeg forehead_left must clear left brow", out[1] > 0.030f / fw + 0.02f)

            resolver.resolveAnchor("forehead_right", state, out)
            assertTrue("Yaw=$yawDeg forehead_right must clear right brow", out[1] > 0.030f / fw + 0.02f)

            resolver.resolveAnchor("forehead_left_hairline", state, out)
            assertTrue("Yaw=$yawDeg hairline_left must clear left brow", out[1] > 0.030f / fw + 0.02f)

            resolver.resolveAnchor("forehead_right_hairline", state, out)
            assertTrue("Yaw=$yawDeg hairline_right must clear right brow", out[1] > 0.030f / fw + 0.02f)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Face Mesh Center, Candide Center, Cranium Center
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testFaceMeshCenterIsTheCentroidOfTheLiveMesh() {
        val fw = 0.14f
        val state = liveFace(emptyMap(), yawDeg = 15f, fw = fw)

        var sumX = 0f
        var sumY = 0f
        var sumZ = 0f
        var count = 0
        val cam = FloatArray(3)
        for (id in 0 until 468) {
            if (FacePoseAdapter.unprojectLandmarkToCameraSpace(
                    faceState = state,
                    landmarkId = id,
                    pushBackFW = 0f,
                    outCam = cam
                )
            ) {
                sumX += cam[0]; sumY += cam[1]; sumZ += cam[2]; count++
            }
        }
        assertTrue(count > 0)
        val inv = 1f / count.toFloat()
        val expected = FloatArray(3)
        FacePoseAdapter.cameraToFaceLocalFW(
            camX = sumX * inv,
            camY = sumY * inv,
            camZ = sumZ * inv,
            poseMatrix = state.landmarkPoseMatrix,
            fw = fw,
            outLocalFW = expected
        )

        val out = FloatArray(3)
        AnchorResolver().resolveAnchor("face_mesh_center", state, out)
        assertEquals("Face Mesh Center X", expected[0], out[0], 2e-3f)
        assertEquals("Face Mesh Center Y", expected[1], out[1], 2e-3f)
        assertEquals("Face Mesh Center Z", expected[2], out[2], 2e-3f)

        // Static fallback is the documented canonical approximation.
        val staticState = FaceState(isVisible = true, faceWidth = fw)
        AnchorResolver().resolveAnchor("face_mesh_center", staticState, out)
        assertEquals(AnchorResolver.FACE_MESH_CENTER_DEFAULT_X_FW, out[0], 1e-6f)
        assertEquals(AnchorResolver.FACE_MESH_CENTER_DEFAULT_Y_FW, out[1], 1e-6f)
        assertEquals(AnchorResolver.FACE_MESH_CENTER_DEFAULT_Z_FW, out[2], 1e-6f)
    }

    @Test
    fun testCandideCenterIsTheDocumentedNoseBridgeApproximation() {
        val fw = 0.14f
        val state = liveFace(
            mapOf(6 to floatArrayOf(0f, 0.04f, 0.06f)),
            yawDeg = 0f,
            fw = fw
        )
        val out = FloatArray(3)
        AnchorResolver().resolveAnchor("candide_center", state, out)
        assertEquals(0f, out[0], 2e-3f)
        assertEquals(0.02f / fw, out[1], 2e-3f)
        assertEquals(0.03f / fw, out[2], 2e-3f)

        val staticState = FaceState(isVisible = true, faceWidth = fw)
        AnchorResolver().resolveAnchor("candide_center", staticState, out)
        assertEquals(AnchorResolver.CANDIDE_CENTER_DEFAULT_X_FW, out[0], 1e-6f)
        assertEquals(AnchorResolver.CANDIDE_CENTER_DEFAULT_Y_FW, out[1], 1e-6f)
        assertEquals(AnchorResolver.CANDIDE_CENTER_DEFAULT_Z_FW, out[2], 1e-6f)
    }

    @Test
    fun testCraniumCenterIsAdditiveAndDoesNotMoveHeadCenter() {
        val staticState = FaceState(isVisible = true, faceWidth = 0.14f)
        val live = liveFace(emptyMap(), yawDeg = 25f, fw = 0.14f)
        val resolver = AnchorResolver()
        val out = FloatArray(3)

        // Cranium Center is rigid: the same constant with and without a live face.
        for (fs in listOf(staticState, live)) {
            resolver.resolveAnchor("cranium_center", fs, out)
            assertEquals(AnchorResolver.CRANIUM_CENTER_X_FW, out[0], 1e-6f)
            assertEquals(AnchorResolver.CRANIUM_CENTER_Y_FW, out[1], 1e-6f)
            assertEquals(AnchorResolver.CRANIUM_CENTER_Z_FW, out[2], 1e-6f)
        }

        // The static head_center contract is untouched by the additive cranium anchor.
        resolver.resolveAnchor("head_center", staticState, out)
        assertEquals(0f, out[0], 1e-5f)
        assertEquals(0.20f, out[1], 1e-5f)
        assertEquals(-0.12f, out[2], 1e-5f)

        // On a live face head_center keeps its Phase 0 live construction (not the cranium value).
        resolver.resolveAnchor("head_center", live, out)
        assertTrue("Live head_center must remain finite", out[1].isFinite() && out[2].isFinite())
        assertFalse(
            "head_center must not be replaced by cranium_center",
            abs(out[0] - AnchorResolver.CRANIUM_CENTER_X_FW) < 1e-5f &&
                abs(out[1] - AnchorResolver.CRANIUM_CENTER_Y_FW) < 1e-5f &&
                abs(out[2] - AnchorResolver.CRANIUM_CENTER_Z_FW) < 1e-5f
        )
        assertEquals(0L, resolver.unresolvedAnchorCount)
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Per-anchor orientation and Z offset
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testPerAnchorOrientationAndZOffsetAreParsedAndConsumedBySceneEvaluator() {
        val def = """
            {
              "offsetFW": [0.0, 0.0, 0.0],
              "zOffsetFW": 0.10,
              "orientation": [0.0, 0.0, 0.70710678, 0.70710678]
            }
        """.trimIndent()
        val effect = compileAnchorEffect(def)
        val custom = effect.anchorResolver.customAnchors.getValue("probe")
        assertEquals(0.10f, custom.zOffsetFW, 1e-6f)
        assertNotNull(custom.orientation)
        assertEquals(0f, custom.orientation!![0], 1e-6f)
        assertEquals(0f, custom.orientation!![1], 1e-6f)
        assertEquals(sin(Math.toRadians(45.0)).toFloat(), custom.orientation!![2], 1e-5f)
        assertEquals(cos(Math.toRadians(45.0)).toFloat(), custom.orientation!![3], 1e-5f)

        val fw = 0.14f
        val state = staticPoseState(fw)
        val evaluator = SceneEvaluator()
        evaluator.evaluate(effect, state, effect.propertySlots)
        val o = effect.nodes.indexOfFirst { it.id == "probe_node" } * 16

        // rotationFollow=none: world rotation is exactly the anchor orientation (Rz 90°).
        assertDirection(Triple(0f, 1f, 0f), evaluator.worldMatrices, o)
        assertDirection(Triple(-1f, 0f, 0f), evaluator.worldMatrices, o + 4)
        assertDirection(Triple(0f, 0f, 1f), evaluator.worldMatrices, o + 8)
        // Translation = pose translation + (offsetFW.z + zOffsetFW) * FW.
        assertEquals(0f, evaluator.worldMatrices[o + 12], 1e-5f)
        assertEquals(0f, evaluator.worldMatrices[o + 13], 1e-5f)
        assertEquals(-0.5f + 0.10f * fw, evaluator.worldMatrices[o + 14], 1e-5f)
    }

    @Test
    fun testAnchorDefinitionsWithoutNewFieldsAreBackwardCompatible() {
        val effect = compileAnchorEffect("""{ "offsetFW": [0.05, 0.02, 0.03] }""")
        val custom = effect.anchorResolver.customAnchors.getValue("probe")
        assertEquals(0f, custom.zOffsetFW, 1e-6f)
        assertNull(custom.orientation)

        val fw = 0.14f
        val state = staticPoseState(fw)
        val evaluator = SceneEvaluator()
        evaluator.evaluate(effect, state, effect.propertySlots)
        val o = effect.nodes.indexOfFirst { it.id == "probe_node" } * 16
        assertEquals(FacePoseAdapter.faceLocalXToPoseMeters(0.05f, fw), evaluator.worldMatrices[o + 12], 1e-5f)
        assertEquals(0.02f * fw, evaluator.worldMatrices[o + 13], 1e-5f)
        assertEquals(-0.5f + 0.03f * fw, evaluator.worldMatrices[o + 14], 1e-5f)
        assertDirection(Triple(1f, 0f, 0f), evaluator.worldMatrices, o)
    }

    @Test
    fun testInvalidAnchorOrientationAndZOffsetFailClosed() {
        val badDefs = listOf(
            """{ "offsetFW": [0,0,0], "orientation": [0, 0, 0, 0] }""",
            """{ "offsetFW": [0,0,0], "orientation": [1, 2] }""",
            """{ "offsetFW": [0,0,0], "zOffsetFW": "bad" }"""
        )
        for (badDef in badDefs) {
            val manifest = anchorManifest(badDef)
            val validation = PackageValidator.validateManifest(manifest)
            assertFalse("Bad anchor definition must fail validation: $badDef", validation.isValid)
            assertNotNull(validation.errorReason)
            try {
                Compiler.compile(manifest, tempDir("bad_anchor"))
                fail("Bad anchor definition must fail compilation: $badDef")
            } catch (e: IllegalArgumentException) {
                assertNotNull(e.message)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 6. Capability registry + DebugOverlay exposure
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testNewAnchorsAndTransformCapabilitiesAreAdvertised() {
        val supported = CapabilityRegistry.getAllSupportedFeatures()
        val capabilities = linkedMapOf(
            "anchor.candideCenter@1" to "candide_center",
            "anchor.faceMeshCenter@1" to "face_mesh_center",
            "anchor.leftEyeball@1" to "eyeball_left",
            "anchor.rightEyeball@1" to "eyeball_right",
            "anchor.leftForehead@1" to "forehead_left",
            "anchor.rightForehead@1" to "forehead_right",
            "anchor.foreheadHairline@1" to "forehead_left_hairline",
            "anchor.craniumCenter@1" to "cranium_center"
        )
        for ((capability, anchorName) in capabilities) {
            assertTrue("$capability must be advertised", capability in supported)
            assertTrue("$capability maps to a built-in", anchorName in AnchorResolver.BUILT_IN_ANCHOR_NAMES)
        }
        assertTrue("anchor.perAnchorOrientation@1 must be advertised", "anchor.perAnchorOrientation@1" in supported)
        assertTrue("anchor.perAnchorZOffset@1 must be advertised", "anchor.perAnchorZOffset@1" in supported)
    }

    @Test
    fun testDebugOverlayProjectsEveryNewAttachmentPoint() {
        assertEquals(
            "DebugOverlay must expose every new anchor",
            listOf(
                "forehead_left", "forehead_right",
                "forehead_left_hairline", "forehead_right_hairline",
                "eyeball_left", "eyeball_right",
                "face_mesh_center", "candide_center", "cranium_center"
            ),
            DebugOverlay.DEBUG_ANCHOR_NAMES.toList()
        )

        val overlay = DebugOverlay()
        overlay.isEnabled = true
        overlay.showResolvedAnchorMarkers = true
        overlay.anchorResolver = AnchorResolver()
        assertTrue(
            overlay.projectOverlayGeometry(
                staticPoseState(0.14f),
                viewWidth = 1080f,
                viewHeight = 1920f,
                fps = 60f,
                planLabel = "Normal"
            )
        )
        for (i in DebugOverlay.DEBUG_ANCHOR_NAMES.indices) {
            val px = overlay.lastProjectedDebugAnchorsPx[i][0]
            val py = overlay.lastProjectedDebugAnchorsPx[i][1]
            assertTrue("${DebugOverlay.DEBUG_ANCHOR_NAMES[i]} X must be finite", px.isFinite())
            assertTrue("${DebugOverlay.DEBUG_ANCHOR_NAMES[i]} Y must be finite", py.isFinite())
            assertTrue("${DebugOverlay.DEBUG_ANCHOR_NAMES[i]} X must be on screen", px in 0f..1080f)
            assertTrue("${DebugOverlay.DEBUG_ANCHOR_NAMES[i]} Y must be on screen", py in 0f..1920f)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun staticPoseState(faceWidth: Float): FaceState {
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[14] = -0.5f
        return FaceState(
            isVisible = true,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            poseMatrix = pose,
            landmarkPoseMatrix = pose.clone(),
            faceWidth = faceWidth
        )
    }

    /** Builds a 478-landmark synthetic live face with a rigid Y-yaw pose. */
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
        // Minimum landmarks for AnchorResolver.isFullLiveTrackedFace.
        points[234] = floatArrayOf(-0.07f, 0f, 0f)
        points[454] = floatArrayOf(0.07f, 0f, 0f)
        points[10] = floatArrayOf(0f, 0.062f, 0.025f)
        points[152] = floatArrayOf(0f, -0.062f, 0.025f)
        points[33] = floatArrayOf(-0.04f, 0.02f, 0.02f)
        points[263] = floatArrayOf(0.04f, 0.02f, 0.02f)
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

    private fun compileAnchorEffect(anchorDefJson: String) =
        Compiler.compile(anchorManifest(anchorDefJson), tempDir("phase2_anchor"))

    private fun anchorManifest(anchorDefJson: String): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "phase2_anchor_test",
          "name": "Phase 2 Anchor Test",
          "version": "1.0.0",
          "anchors": { "probe": $anchorDefJson },
          "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
          "materials": {
            "mat": { "template": "unlit@1", "params": { "map": "tex" }, "blend": "alpha" }
          },
          "nodes": [
            {
              "id": "probe_node",
              "type": "sprite",
              "anchor": "probe",
              "material": "mat",
              "asset": "tex",
              "size": { "widthFW": 0.1, "heightFW": 0.1 },
              "transform": {
                "position": [0.0, 0.0, 0.0],
                "rotationFollow": "none"
              }
            }
          ]
        }
        """.trimIndent()
    )

    private fun tempDir(name: String): File = File(context.cacheDir, name).apply { mkdirs() }

    private fun isOrigin(v: FloatArray): Boolean =
        abs(v[0]) < 1e-6f && abs(v[1]) < 1e-6f && abs(v[2]) < 1e-6f

    private fun assertDirection(expected: Triple<Float, Float, Float>, m: FloatArray, offset: Int) {
        val x = m[offset]; val y = m[offset + 1]; val z = m[offset + 2]
        val len = sqrt(x * x + y * y + z * z)
        assertTrue("Direction at $offset must be finite and non-zero", len.isFinite() && len > 1e-5f)
        assertEquals("Direction X at $offset", expected.first, x / len, 1e-3f)
        assertEquals("Direction Y at $offset", expected.second, y / len, 1e-3f)
        assertEquals("Direction Z at $offset", expected.third, z / len, 1e-3f)
    }
}
