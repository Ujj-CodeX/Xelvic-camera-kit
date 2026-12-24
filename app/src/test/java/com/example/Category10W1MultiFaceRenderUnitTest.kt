package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.Matrix
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.photo.OffscreenRenderer
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.UvRegistry
import com.example.engine.scene.FaceRenderInstance
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceState
import com.example.engine.signal.ProjectionParams
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs

/**
 * Category 10 W1 (P-W1.2) — OffscreenRenderer multi-instance forwarding on the CPU fallback path
 * (and StillPipeline → renderToPhoto forwarding). Stage order stays camera-pixel → opaque →
 * transparent, post runs once, overlay stays excluded on still capture, cap remains 2 faces.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W1MultiFaceRenderUnitTest {

    private lateinit var assetsRoot: File

    @Before
    fun setUp() {
        assetsRoot = listOf(
            File("src/main/assets"), File("app/src/main/assets"), File("../app/src/main/assets")
        ).first { it.exists() }
    }

    private fun compile(folder: String) =
        Compiler.compile(
            JSONObject(File(File(assetsRoot, "filters/$folder"), "manifest.json").readText()),
            File(assetsRoot, "filters/$folder")
        )

    private fun snapshot(
        tx: Float,
        ty: Float = 0f,
        imageWidth: Int,
        imageHeight: Int,
        tracking: Boolean = true
    ): FaceGeometrySnapshot {
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[12] = tx; pose[13] = ty; pose[14] = -0.45f
        val aspect = imageWidth.toFloat() / imageHeight.toFloat().coerceAtLeast(1f)
        val halfH = 0.45f * 0.57735026f
        val halfW = halfH * aspect
        val fw = 0.14f
        val uvs = UvRegistry.CANONICAL_UVS
        val landmarks = FloatArray(UvRegistry.VERTEX_COUNT * 3)
        for (i in 0 until UvRegistry.VERTEX_COUNT) {
            val u = uvs[i * 2]; val v = uvs[i * 2 + 1]
            val camX = tx + (u - 0.5f) * fw
            val camY = ty + (0.5f - v) * (fw * 1.25f)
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
            isTracking = tracking,
            landmarks = if (tracking) landmarks else null,
            rawPoseMatrix = if (tracking) pose else null,
            blendshapes = mapOf("jawOpen" to 0.4f),
            imageToViewTransform = FloatArray(16).also { Matrix.setIdentityM(it, 0) },
            projectionParams = ProjectionParams.DEFAULT.copy(cropAspectRatio = aspect)
        )
    }

    private fun base(): Bitmap =
        Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.rgb(24, 30, 42)) }

    private fun diffCount(a: Bitmap, b: Bitmap): Int {
        var diff = 0
        for (y in 0 until a.height step 2) for (x in 0 until a.width step 2) {
            if (a.getPixel(x, y) != b.getPixel(x, y)) diff++
        }
        return diff
    }

    private fun prepared(
        folder: String,
        snapshot: FaceGeometrySnapshot,
        pipeline: StillPipeline
    ): Triple<com.example.engine.scene.CompiledEffect, SceneEvaluator, FaceState> {
        val effect = compile(folder).newRuntimeInstance()
        val state = FaceState.create(
            timestampNs = snapshot.timestampNs,
            lifecycle = com.example.engine.signal.FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            isVisible = true,
            poseMatrix = snapshot.rawPoseMatrix!!,
            translation = floatArrayOf(snapshot.rawPoseMatrix!![12], snapshot.rawPoseMatrix!![13], snapshot.rawPoseMatrix!![14]),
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
            landmarkPoseMatrix = snapshot.rawPoseMatrix!!
        )
        val evaluator = SceneEvaluator()
        pipeline.evaluateCompiledEffectForPhoto(effect, state, evaluator)
        return Triple(effect, evaluator, state)
    }

    @Test
    fun cpuFallbackDrawsPrimaryAndAdditionalFaceAndCountsBoth() {
        val pipeline = StillPipeline(faceProvider = null)
        val primarySnap = snapshot(tx = -0.08f, imageWidth = 256, imageHeight = 256)
        val secondSnap = snapshot(tx = 0.08f, imageWidth = 256, imageHeight = 256)
        val (primaryEffect, primaryEvaluator, primaryState) = prepared("ref_sticker_2d", primarySnap, pipeline)
        val (secondEffect, secondEvaluator, secondState) = prepared("ref_sticker_2d", secondSnap, pipeline)

        val renderer = OffscreenRenderer()
        val primaryOnly = renderer.renderCpuFallback(
            baseBitmap = base(),
            effect = primaryEffect,
            faceState = primaryState,
            evaluator = primaryEvaluator,
            renderOverlayNodes = false
        )
        val both = renderer.renderCpuFallback(
            baseBitmap = base(),
            effect = primaryEffect,
            faceState = primaryState,
            evaluator = primaryEvaluator,
            renderOverlayNodes = false,
            additionalInstances = listOf(FaceRenderInstance(secondEffect, secondState, secondEvaluator))
        )
        pipeline.release()
        renderer.release()

        assertEquals(1, primaryOnly.renderedNodeCount)
        assertEquals(2, both.renderedNodeCount)
        assertTrue("second face must add visible pixels", diffCount(primaryOnly.bitmap, both.bitmap) > 0)
        assertTrue(renderer.lastPhotoStageOrder.contains("BASE_PHOTO"))
        assertTrue(renderer.lastPhotoStageOrder.contains("CAMERA_PIXEL_PASSES"))
        assertTrue(renderer.lastPhotoStageOrder.contains("OPAQUE_NODES"))
        assertTrue(renderer.lastPhotoStageOrder.contains("TRANSPARENT_NODES"))
        assertFalse("still capture must exclude overlay", renderer.lastPhotoStageOrder.contains("OVERLAY_NODES"))
    }

    @Test
    fun additionalInstancesAreCappedAtTwoFacesAndInvisibleFacesSkipped() {
        val pipeline = StillPipeline(faceProvider = null)
        val s0 = snapshot(tx = -0.08f, imageWidth = 256, imageHeight = 256)
        val s1 = snapshot(tx = 0.08f, imageWidth = 256, imageHeight = 256)
        val s2 = snapshot(tx = 0.0f, imageWidth = 256, imageHeight = 256)
        val (e0, ev0, st0) = prepared("ref_sticker_2d", s0, pipeline)
        val (e1, ev1, st1) = prepared("ref_sticker_2d", s1, pipeline)
        val (e2, ev2, st2) = prepared("ref_sticker_2d", s2, pipeline)

        val renderer = OffscreenRenderer()
        val capped = renderer.renderCpuFallback(
            baseBitmap = base(),
            effect = e0,
            faceState = st0,
            evaluator = ev0,
            renderOverlayNodes = false,
            additionalInstances = listOf(
                FaceRenderInstance(e1, st1, ev1),
                FaceRenderInstance(e2, st2, ev2)
            )
        )
        assertEquals("cap is 2 faces total (primary + 1 additional)", 2, capped.renderedNodeCount)

        val invisibleSecond = st1.copy(isVisible = false, fadeWeight = 0f)
        val skipped = renderer.renderCpuFallback(
            baseBitmap = base(),
            effect = e0,
            faceState = st0,
            evaluator = ev0,
            renderOverlayNodes = false,
            additionalInstances = listOf(FaceRenderInstance(e1, invisibleSecond, ev1))
        )
        assertEquals("invisible additional face is skipped", 1, skipped.renderedNodeCount)
        pipeline.release()
        renderer.release()
    }

    @Test
    fun visibleAdditionalFaceRendersWhenPrimaryIsInvisible() {
        val pipeline = StillPipeline(faceProvider = null)
        val s0 = snapshot(tx = -0.08f, imageWidth = 256, imageHeight = 256)
        val s1 = snapshot(tx = 0.08f, imageWidth = 256, imageHeight = 256)
        val (e0, ev0, st0) = prepared("ref_sticker_2d", s0, pipeline)
        val (e1, ev1, st1) = prepared("ref_sticker_2d", s1, pipeline)
        val renderer = OffscreenRenderer()
        val out = renderer.renderCpuFallback(
            baseBitmap = base(),
            effect = e0,
            faceState = st0.copy(isVisible = false, fadeWeight = 0f),
            evaluator = ev0,
            renderOverlayNodes = false,
            additionalInstances = listOf(FaceRenderInstance(e1, st1, ev1))
        )
        assertEquals(1, out.renderedNodeCount)
        pipeline.release()
        renderer.release()
    }

    @Test
    fun stillPipelineForwardsAdditionalFaceToCpuRendering() {
        val pipeline = StillPipeline(faceProvider = null)
        val a = snapshot(tx = -0.08f, imageWidth = 256, imageHeight = 256)
        val b = snapshot(tx = 0.08f, imageWidth = 256, imageHeight = 256)
        val single = pipeline.processStillPhoto(
            rawCaptureBitmap = base(),
            effect = compile("ref_sticker_2d"),
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverride = { _, _, _, _ -> a }
        )
        val multi = pipeline.processStillPhoto(
            rawCaptureBitmap = base(),
            effect = compile("ref_sticker_2d"),
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverrideMulti = { _, _, _, _ -> listOf(a, b) }
        )
        pipeline.release()

        assertEquals(1, single.renderedNodeCount)
        assertEquals(2, multi.renderedNodeCount)
        assertTrue(diffCount(single.bitmap, multi.bitmap) > 0)
        assertEquals(1, multi.additionalFaceStates.size)
    }

    @Test
    fun singleFaceCpuOutputIsUnchangedByMultiInstanceSupport() {
        val pipeline = StillPipeline(faceProvider = null)
        val a = snapshot(tx = 0.02f, imageWidth = 256, imageHeight = 256)
        val result1 = pipeline.processStillPhoto(
            rawCaptureBitmap = base(),
            effect = compile("ref_sticker_2d"),
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverride = { _, _, _, _ -> a }
        )
        val result2 = pipeline.processStillPhoto(
            rawCaptureBitmap = base(),
            effect = compile("ref_sticker_2d"),
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverrideMulti = { _, _, _, _ -> listOf(a) }
        )
        pipeline.release()
        assertEquals(result1.renderedNodeCount, result2.renderedNodeCount)
        assertEquals(0, diffCount(result1.bitmap, result2.bitmap))
        assertEquals(1, result1.renderedNodeCount)
    }
}
