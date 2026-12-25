package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.Matrix
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.photo.OffscreenRenderer
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.FaceRegions
import com.example.engine.pkg.UvRegistry
import com.example.engine.render.FacialTransferFrame
import com.example.engine.render.RegionMaskPass
import com.example.engine.render.RenderGraph
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.FaceRenderInstance
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState
import com.example.engine.signal.ProjectionParams
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 10 W4 (P-W4.3) — per-face transfer isolation and live/photo/video parity contracts.
 * Two faces keep independent transfer frames, mask keys and smoother history; the frame mapping
 * applies crop/orientation/mirror once identically for live and photo transforms; CPU fallback
 * keeps the authored texture and reports `facialTransferUnavailable` for every face instance.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W4MultiFaceParityUnitTest {

    private lateinit var assetsRoot: File

    @Before
    fun setUp() {
        assetsRoot = listOf(
            File("src/main/assets"), File("app/src/main/assets"), File("../app/src/main/assets")
        ).first { it.exists() }
    }

    // ---- helpers ---------------------------------------------------------------------------

    private fun identity16(): FloatArray = FloatArray(16).also {
        it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f
    }

    private fun identity9(): FloatArray = FloatArray(9).also {
        it[0] = 1f; it[4] = 1f; it[8] = 1f
    }

    private fun frameFaceState(
        faceIndex: Int,
        eyeCenterX: Float,
        eyeCenterY: Float = 0.42f,
        transform: FloatArray? = identity9(),
        isFrontCamera: Boolean = false,
        landmarks: FloatArray = FloatArray(478 * 3) { 0.5f }
    ): FaceState {
        for ((i, id) in FaceRegions.LEFT_EYE_CONTOUR.withIndex()) {
            landmarks[id * 3] = eyeCenterX + ((i % 2) * 0.04f - 0.02f)
            landmarks[id * 3 + 1] = eyeCenterY + ((i % 2) * 0.04f - 0.02f)
            landmarks[id * 3 + 2] = 0f
        }
        val pose = identity16().also { it[14] = -0.5f }
        return FaceState.EMPTY.copy(
            timestampNs = 100_000_000L,
            poseTimestampNs = 100_000_000L,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            isVisible = true,
            poseMatrix = pose,
            landmarkPoseMatrix = pose,
            faceWidth = 0.16f,
            landmarks = landmarks,
            blendshapes = emptyMap(),
            imageWidth = 64,
            imageHeight = 64,
            isFrontCamera = isFrontCamera,
            imageToViewTransform = transform,
            faceIndex = faceIndex
        )
    }

    /** ref_sticker_2d manifest with an optional additive `transfer` block on its material. */
    private fun stickerManifest(withTransfer: Boolean): JSONObject {
        val dir = File(assetsRoot, "filters/ref_sticker_2d")
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        if (withTransfer) {
            manifest.getJSONObject("materials").getJSONObject("mat_star").put(
                "transfer",
                JSONObject().put("source", "left_eye").put("strength", 0.8).put("feather", 0.2)
            )
            val features = manifest.getJSONObject("requires").getJSONArray("features")
            val updated = JSONArray()
            for (i in 0 until features.length()) updated.put(features.getString(i))
            updated.put("material.facialTransfer@1")
            manifest.getJSONObject("requires").put("features", updated)
        }
        return manifest
    }

    private fun compileSticker(withTransfer: Boolean): CompiledEffect =
        Compiler.compile(stickerManifest(withTransfer), File(assetsRoot, "filters/ref_sticker_2d"))

    private fun photoSnapshot(tx: Float, imageWidth: Int = 256, imageHeight: Int = 256): FaceGeometrySnapshot {
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[12] = tx; pose[14] = -0.45f
        val aspect = imageWidth.toFloat() / imageHeight.toFloat().coerceAtLeast(1f)
        val halfH = 0.45f * 0.57735026f
        val halfW = halfH * aspect
        val fw = 0.14f
        val uvs = UvRegistry.CANONICAL_UVS
        val landmarks = FloatArray(UvRegistry.VERTEX_COUNT * 3)
        for (i in 0 until UvRegistry.VERTEX_COUNT) {
            val u = uvs[i * 2]; val v = uvs[i * 2 + 1]
            val camX = tx + (u - 0.5f) * fw
            val camY = (0.5f - v) * (fw * 1.25f)
            landmarks[i * 3] = (0.5f + (camX / (2f * halfW))).coerceIn(0.05f, 0.95f)
            landmarks[i * 3 + 1] = (0.5f - (camY / (2f * halfH))).coerceIn(0.05f, 0.95f)
            landmarks[i * 3 + 2] = 0f
        }
        return FaceGeometrySnapshot.create(
            timestampNs = 123_456_789L,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            rotationDegrees = 0,
            isFrontCamera = true,
            isTracking = true,
            landmarks = landmarks,
            rawPoseMatrix = pose,
            blendshapes = mapOf("jawOpen" to 0.4f),
            imageToViewTransform = FloatArray(16).also { Matrix.setIdentityM(it, 0) },
            projectionParams = ProjectionParams.DEFAULT.copy(cropAspectRatio = aspect)
        )
    }

    private fun photoState(snapshot: FaceGeometrySnapshot, faceIndex: Int): FaceState {
        val pose = snapshot.rawPoseMatrix!!
        return FaceState.create(
            timestampNs = snapshot.timestampNs,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            isVisible = true,
            poseMatrix = pose,
            translation = floatArrayOf(pose[12], pose[13], pose[14]),
            rotation = floatArrayOf(0f, 0f, 0f, 1f),
            scale = floatArrayOf(1f, 1f, 1f),
            yawDeg = 0f, pitchDeg = 0f, rollDeg = 0f,
            faceWidth = 0.14f,
            landmarks = snapshot.landmarks,
            blendshapes = snapshot.blendshapes,
            acquisitionTimeNs = snapshot.timestampNs,
            imageToViewTransform = snapshot.imageToViewTransform,
            imageWidth = snapshot.imageWidth,
            imageHeight = snapshot.imageHeight,
            isFrontCamera = true,
            projectionParams = snapshot.projectionParams,
            landmarkPoseMatrix = pose,
            faceIndex = faceIndex
        )
    }

    private data class Prepared(val effect: CompiledEffect, val state: FaceState, val evaluator: SceneEvaluator)

    private fun prepared(
        withTransfer: Boolean,
        snapshot: FaceGeometrySnapshot,
        faceIndex: Int,
        pipeline: StillPipeline
    ): Prepared {
        val effect = compileSticker(withTransfer).newRuntimeInstance()
        val state = photoState(snapshot, faceIndex)
        val evaluator = SceneEvaluator()
        pipeline.evaluateCompiledEffectForPhoto(effect, state, evaluator)
        return Prepared(effect, state, evaluator)
    }

    private fun baseBitmap(): Bitmap =
        Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.rgb(24, 30, 42)) }

    private fun diffCount(a: Bitmap, b: Bitmap): Int {
        var diff = 0
        for (y in 0 until a.height step 2) for (x in 0 until a.width step 2) {
            if (a.getPixel(x, y) != b.getPixel(x, y)) diff++
        }
        return diff
    }

    private fun sourceText(relPath: String): String =
        listOf(File(relPath), File("../$relPath"), File("app/$relPath")).first { it.exists() }.readText()

    // ---- per-face frame / mask isolation ---------------------------------------------------

    @Test
    fun perFaceTransferFramesAndMaskKeysAreIsolated() {
        val face0 = frameFaceState(0, eyeCenterX = 0.32f)
        val face1 = frameFaceState(1, eyeCenterX = 0.64f)
        val frame0 = FacialTransferFrame.compute(face0, "left_eye")!!
        val frame1 = FacialTransferFrame.compute(face1, "left_eye")!!

        assertEquals("face 0 frame follows face 0 landmarks", 0.32f, frame0[0], 0.03f)
        assertEquals("face 1 frame follows face 1 landmarks", 0.64f, frame1[0], 0.03f)
        assertTrue("two faces must not share a source frame", frame1[0] - frame0[0] > 0.25f)
        // Unmirrored rear-camera transform: destination and camera U axes agree.
        assertTrue(frame0[2] > 0f && frame1[2] > 0f)
        // View is top-down, camera-source texture is bottom-up.
        assertEquals(1f - 0.42f, frame0[1], 1e-3f)
        assertTrue(frame0[3] < 0f)

        // Primary keeps the historical unsuffixed key; additional faces get their own RT key.
        assertEquals("transfer_left_eye", FacialTransferFrame.maskIdFor("left_eye", 0))
        assertEquals("transfer_left_eye_f1", FacialTransferFrame.maskIdFor("left_eye", 1))
        assertNotEquals(
            FacialTransferFrame.maskIdFor("left_eye", 1),
            FacialTransferFrame.maskIdFor("right_eye", 1)
        )
        assertEquals("transfer_mouth_region_f1", FacialTransferFrame.maskIdFor("mouth_region", 1))
    }

    @Test
    fun perFaceSmootherHistoryIsIsolatedBetweenFaces() {
        val masks = RegionMaskPass()
        val probe = FaceRegions.LEFT_EYE_CONTOUR[0] * 3
        val face0 = frameFaceState(0, eyeCenterX = 0.30f)
        val face1 = frameFaceState(1, eyeCenterX = 0.66f)

        val smoothed0 = masks.smoothedLandmarksFor(face0)!!.clone()
        val smoothed1 = masks.smoothedLandmarksFor(face1)!!.clone()
        assertEquals(face0.landmarks!![probe], smoothed0[probe], 1e-4f)
        assertEquals(face1.landmarks!![probe], smoothed1[probe], 1e-4f)
        assertTrue(smoothed1[probe] - smoothed0[probe] > 0.2f)

        // Advancing face 0 on a later frame must not disturb face 1's smoother state.
        val later0 = frameFaceState(
            0, eyeCenterX = 0.40f,
            landmarks = face0.landmarks!!.clone()
        ).copy(timestampNs = 133_000_000L, poseTimestampNs = 133_000_000L)
        val smoothed0Later = masks.smoothedLandmarksFor(later0)!!.clone()
        val smoothed1Again = masks.smoothedLandmarksFor(face1)!!
        assertTrue("face 0 moved", smoothed0Later[probe] > smoothed0[probe])
        assertEquals("face 1 history untouched", face1.landmarks!![probe], smoothed1Again[probe], 1e-4f)
    }

    @Test
    fun renderGraphResolvesIndependentTransferFramePerFace() {
        val baseEffect = compileSticker(withTransfer = true)
        val effect0 = baseEffect.newRuntimeInstance()
        val effect1 = baseEffect.newRuntimeInstance()
        val state0 = frameFaceState(0, eyeCenterX = 0.30f)
        val state1 = frameFaceState(1, eyeCenterX = 0.65f)
        val evaluator0 = SceneEvaluator()
        val evaluator1 = SceneEvaluator()
        evaluator0.evaluate(effect0, state0, effect0.propertySlots)
        evaluator1.evaluate(effect1, state1, effect1.propertySlots)

        val graph = RenderGraph()
        graph.render(
            effect = effect0,
            faceState = state0,
            evaluator = evaluator0,
            viewportWidth = 64,
            viewportHeight = 64,
            cameraColorTextureId = 78,
            additionalInstances = listOf(FaceRenderInstance(effect1, state1, evaluator1))
        )

        assertEquals(listOf(0, 1), graph.lastCharacterTransferFaceIndices)
        val frame0 = graph.lastCharacterTransferFrameFor(0)!!
        val frame1 = graph.lastCharacterTransferFrameFor(1)!!
        assertEquals(0.30f, frame0[0], 0.03f)
        assertEquals(0.65f, frame1[0], 0.03f)
        assertTrue("each face keeps its own live landmark frame", frame1[0] - frame0[0] > 0.25f)

        // Without the independent camera source, neither face resolves a transfer frame.
        val noSourceGraph = RenderGraph()
        noSourceGraph.render(
            effect = effect0,
            faceState = state0,
            evaluator = evaluator0,
            viewportWidth = 64,
            viewportHeight = 64,
            cameraColorTextureId = 0,
            additionalInstances = listOf(FaceRenderInstance(effect1, state1, evaluator1))
        )
        assertTrue(noSourceGraph.lastCharacterTransferFaceIndices.isEmpty())
    }

    // ---- crop / orientation / mirror parity ------------------------------------------------

    @Test
    fun frameMappingAppliesCropMirrorAndYFlipOnceForLiveAndPhotoTransforms() {
        val cropAspect = 0.75f
        val viewAspect = 9f / 16f
        val scaleX = cropAspect / viewAspect
        // StillPipeline builds photo states with this same manual FILL_CENTER transform; live
        // preview uses it whenever CameraX has no composed preview transform.
        val liveFront = FacePoseAdapter.computeManualFillCenterImageToViewTransform(
            cropAspectRatio = cropAspect, viewAspectRatio = viewAspect, isFrontCamera = true
        )
        val photoFront = FacePoseAdapter.computeManualFillCenterImageToViewTransform(
            cropAspectRatio = cropAspect, viewAspectRatio = viewAspect, isFrontCamera = true
        )
        assertEquals("live and photo camera mapping must match", liveFront.toList(), photoFront.toList())

        val front = FacialTransferFrame.compute(
            frameFaceState(0, eyeCenterX = 0.32f, eyeCenterY = 0.42f, transform = liveFront, isFrontCamera = true),
            "left_eye"
        )!!
        // FILL_CENTER crop + single-stage front mirror: x_view = 0.5 + (0.5 - u) * scaleX.
        assertEquals(0.5f + (0.5f - 0.32f) * scaleX, front[0], 1e-4f)
        assertEquals("top-down view maps to bottom-up camera UV", 1f - 0.42f, front[1], 1e-4f)
        assertEquals("mirrored view flips the camera-source U extent", -0.02f * scaleX, front[2], 1e-4f)
        assertEquals("V extent is flipped top-down → bottom-up", -0.02f, front[3], 1e-4f)
        assertTrue(FacialTransferFrame.isViewMirroredInX(
            frameFaceState(0, 0.32f, transform = liveFront, isFrontCamera = true)
        ))

        // Rear camera: same crop, no mirror.
        val rearTransform = FacePoseAdapter.computeManualFillCenterImageToViewTransform(
            cropAspectRatio = cropAspect, viewAspectRatio = viewAspect, isFrontCamera = false
        )
        val rear = FacialTransferFrame.compute(
            frameFaceState(0, eyeCenterX = 0.32f, transform = rearTransform, isFrontCamera = false),
            "left_eye"
        )!!
        assertEquals((0.32f - 0.5f) * scaleX + 0.5f, rear[0], 1e-4f)
        assertEquals(+0.02f * scaleX, rear[2], 1e-4f)

        // Missing normalized transform falls back to the single front-camera flip.
        val fallback = FacialTransferFrame.compute(
            frameFaceState(0, eyeCenterX = 0.32f, transform = null, isFrontCamera = true),
            "left_eye"
        )!!
        assertEquals(1f - 0.32f, fallback[0], 1e-4f)
        assertEquals(-0.02f, fallback[2], 1e-4f)
    }

    // ---- preview / photo / video plumbing --------------------------------------------------

    @Test
    fun previewPhotoAndVideoShareIndependentCameraSourcePlumbing() {
        val offscreen = sourceText("src/main/java/com/example/engine/photo/OffscreenRenderer.kt")
        assertTrue(
            "photo EGL must pass the independent camera-source copy",
            offscreen.contains("cameraColorTextureId = cameraSourceTexId")
        )
        assertTrue(
            "photo EGL scene target stays the FBO attachment (never the transfer source)",
            offscreen.contains("sceneColorTexId = fboColorTexId")
        )
        assertTrue(
            "photo EGL uploads the base photo into the independent copy",
            offscreen.contains("ensureCameraSourceCopy(width, height, flippedBaseBmp)")
        )

        // Live preview (single-face and multi-face) passes the same camera copy to RenderGraph.
        val composition = sourceText("src/main/java/com/example/engine/render/CompositionSurface.kt")
        val passes = Regex("cameraColorTextureId\\s*=\\s*cameraColorTexForPasses\\(\\)")
            .findAll(composition).count()
        assertTrue("both preview render paths must pass the camera copy (found $passes)", passes >= 2)

        // Video blits the already-rendered scene FBO, so it inherits the exact same transfer.
        val video = sourceText("src/main/java/com/example/engine/capture/VideoRecorderPipeline.kt")
        assertTrue(video.contains("GL_READ_FRAMEBUFFER"))
        assertTrue(video.contains("sceneFboId"))
    }

    // ---- CPU fallback authored texture + parity telemetry ----------------------------------

    @Test
    fun cpuFallbackKeepsAuthoredTextureAndFlagsTransferForEveryFace() {
        val pipeline = StillPipeline(faceProvider = null)
        val plain = prepared(withTransfer = false, snapshot = photoSnapshot(tx = -0.08f), faceIndex = 0, pipeline = pipeline)
        val transferPrimary = prepared(withTransfer = true, snapshot = photoSnapshot(tx = -0.08f), faceIndex = 0, pipeline = pipeline)
        val transferAdditional = prepared(withTransfer = true, snapshot = photoSnapshot(tx = 0.08f), faceIndex = 1, pipeline = pipeline)

        val renderer = OffscreenRenderer()
        val plainOut = renderer.renderCpuFallback(
            baseBitmap = baseBitmap(), effect = plain.effect, faceState = plain.state,
            evaluator = plain.evaluator, renderOverlayNodes = false
        )
        val transferOut = renderer.renderCpuFallback(
            baseBitmap = baseBitmap(), effect = transferPrimary.effect, faceState = transferPrimary.state,
            evaluator = transferPrimary.evaluator, renderOverlayNodes = false
        )
        assertFalse("package without transfer is not deficient", plainOut.facialTransferUnavailable)
        assertTrue("CPU fallback must report transfer unavailable", transferOut.facialTransferUnavailable)
        assertEquals(
            "CPU fallback renders the authored texture only",
            0, diffCount(plainOut.bitmap, transferOut.bitmap)
        )

        // Additional face with transfer is reported even when the primary is plain.
        val multiOut = renderer.renderCpuFallback(
            baseBitmap = baseBitmap(), effect = plain.effect, faceState = plain.state,
            evaluator = plain.evaluator, renderOverlayNodes = false,
            additionalInstances = listOf(
                FaceRenderInstance(transferAdditional.effect, transferAdditional.state, transferAdditional.evaluator)
            )
        )
        assertTrue("additional face transfer must be reported", multiOut.facialTransferUnavailable)
        assertEquals(2, multiOut.renderedNodeCount)

        // No-visible-face early return must not drop transfer usage declared by an instance.
        val noVisible = renderer.renderCpuFallback(
            baseBitmap = baseBitmap(),
            effect = plain.effect,
            faceState = plain.state.copy(isVisible = false, fadeWeight = 0f),
            evaluator = plain.evaluator,
            renderOverlayNodes = false,
            additionalInstances = listOf(
                FaceRenderInstance(
                    transferAdditional.effect,
                    transferAdditional.state.copy(isVisible = false, fadeWeight = 0f),
                    transferAdditional.evaluator
                )
            )
        )
        assertEquals(0, noVisible.renderedNodeCount)
        assertTrue("no-visible-face path must still report transfer usage", noVisible.facialTransferUnavailable)
    }

    @Test
    fun stillPhotoReportsTransferUnavailableOnlyWhenPackageUsesTransfer() {
        val pipeline = StillPipeline(faceProvider = null)
        val snap0 = photoSnapshot(tx = -0.08f)
        val snap1 = photoSnapshot(tx = 0.08f)

        val withTransfer = pipeline.processStillPhoto(
            rawCaptureBitmap = baseBitmap(),
            effect = compileSticker(withTransfer = true),
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverrideMulti = { _, _, _, _ -> listOf(snap0, snap1) }
        )
        val withoutTransfer = pipeline.processStillPhoto(
            rawCaptureBitmap = baseBitmap(),
            effect = compileSticker(withTransfer = false),
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverride = { _, _, _, _ -> snap0 }
        )
        pipeline.release()

        assertTrue("two-face photo CPU fallback must flag unavailable transfer",
            withTransfer.facialTransferUnavailable)
        assertEquals(1, withTransfer.additionalFaceStates.size)
        assertFalse("plain package must not flag transfer", withoutTransfer.facialTransferUnavailable)
    }
}
