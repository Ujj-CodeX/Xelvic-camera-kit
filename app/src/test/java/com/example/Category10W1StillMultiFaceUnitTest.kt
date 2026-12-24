package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.Matrix
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.UvRegistry
import com.example.engine.scene.CompiledEffect
import com.example.engine.signal.ProjectionParams
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs

/**
 * Category 10 W1 (P-W1.1) — StillPipeline per-face authoritative states, compact unique indices,
 * photo-owned runtime copies and independent evaluators. Rendering stays single-face (P-W1.2).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W1StillMultiFaceUnitTest {

    private lateinit var assetsRoot: File

    @Before
    fun setUp() {
        assetsRoot = listOf(
            File("src/main/assets"), File("app/src/main/assets"), File("../app/src/main/assets")
        ).first { it.exists() }
    }

    private fun compile(folder: String): CompiledEffect {
        val dir = File(assetsRoot, "filters/$folder")
        return Compiler.compile(JSONObject(File(dir, "manifest.json").readText()), dir)
    }

    private fun snapshot(
        tx: Float,
        ty: Float = 0f,
        tz: Float = -0.45f,
        imageWidth: Int,
        imageHeight: Int,
        isFrontCamera: Boolean = true,
        blendshapes: Map<String, Float> = mapOf("jawOpen" to 0.4f),
        tracking: Boolean = true,
        timestampNs: Long = 123_456_789L
    ): FaceGeometrySnapshot {
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[12] = tx; pose[13] = ty; pose[14] = tz
        val aspect = imageWidth.toFloat() / imageHeight.toFloat().coerceAtLeast(1f)
        val halfH = abs(tz) * 0.57735026f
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
            timestampNs = timestampNs,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            rotationDegrees = 0,
            isFrontCamera = isFrontCamera,
            isTracking = tracking,
            landmarks = if (tracking) landmarks else null,
            rawPoseMatrix = if (tracking) pose else null,
            blendshapes = blendshapes,
            imageToViewTransform = FloatArray(16).also { Matrix.setIdentityM(it, 0) },
            projectionParams = ProjectionParams.DEFAULT.copy(cropAspectRatio = aspect)
        )
    }

    private fun rawBitmap(): Bitmap =
        Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.rgb(24, 30, 42)) }

    @Test
    fun twoFacesProducePrimaryAndAdditionalAuthoritativeStates() {
        val effect = compile("ref_sticker_2d")
        val pipeline = StillPipeline(faceProvider = null)
        val first = snapshot(tx = -0.08f, ty = 0.02f, imageWidth = 256, imageHeight = 256)
        val second = snapshot(tx = 0.09f, ty = -0.03f, imageWidth = 256, imageHeight = 256,
            blendshapes = mapOf("jawOpen" to 0.9f))

        val result = pipeline.processStillPhoto(
            rawCaptureBitmap = rawBitmap(),
            effect = effect,
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverrideMulti = { _, _, _, _ -> listOf(first, second) }
        )
        pipeline.release()

        assertTrue(result.faceDetected)
        assertEquals(0, result.freshFaceState.faceIndex)
        assertEquals(1, result.additionalFaceStates.size)
        val additional = result.additionalFaceStates[0]
        assertEquals(1, additional.faceIndex)
        assertEquals(-0.08f, result.freshFaceState.translation[0], 1e-4f)
        assertEquals(0.09f, additional.translation[0], 1e-4f)
        assertEquals(-0.03f, additional.translation[1], 1e-4f)
        assertEquals(0.9f, additional.blendshapes["jawOpen"] ?: 0f, 1e-6f)
        assertEquals(0.4f, result.freshFaceState.blendshapes["jawOpen"] ?: 0f, 1e-6f)
        assertTrue(result.freshFaceState.faceWidth > 0f)
        assertTrue(additional.faceWidth > 0f)
        assertEquals(result.freshFaceState.projectionParams, additional.projectionParams)
        assertEquals(result.freshFaceState.imageToViewTransform!!.toList(),
            additional.imageToViewTransform!!.toList())
        assertEquals(result.freshFaceState.imageWidth, additional.imageWidth)
        assertEquals(result.freshFaceState.imageHeight, additional.imageHeight)
        assertEquals(1, result.additionalSettledPhotoReports.size)
        assertNotNull(result.additionalSettledPhotoReports[0])
    }

    @Test
    fun threeDetectionsAreCappedAtTwoAndInvalidDetectionIsDroppedWithCompactIndices() {
        val effect = compile("ref_sticker_2d")
        val pipeline = StillPipeline(faceProvider = null)
        val a = snapshot(tx = -0.10f, imageWidth = 256, imageHeight = 256)
        val invalid = snapshot(tx = 0.0f, imageWidth = 256, imageHeight = 256, tracking = false)
        val b = snapshot(tx = 0.05f, imageWidth = 256, imageHeight = 256)
        val c = snapshot(tx = 0.12f, imageWidth = 256, imageHeight = 256)

        val result = pipeline.processStillPhoto(
            rawCaptureBitmap = rawBitmap(),
            effect = effect,
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverrideMulti = { _, _, _, _ -> listOf(a, invalid, b, c) }
        )
        pipeline.release()

        assertEquals(0, result.freshFaceState.faceIndex)
        assertEquals(1, result.additionalFaceStates.size)
        assertEquals(1, result.additionalFaceStates[0].faceIndex)
        assertEquals(-0.10f, result.freshFaceState.translation[0], 1e-4f)
        assertEquals("survivor after the invalid detection must be the second valid face",
            0.05f, result.additionalFaceStates[0].translation[0], 1e-4f)
        assertEquals(1, result.additionalSettledPhotoReports.size)
    }

    @Test
    fun singleFaceKeepsEmptyAdditionalCollections() {
        val effect = compile("ref_sticker_2d")
        val pipeline = StillPipeline(faceProvider = null)
        val result = pipeline.processStillPhoto(
            rawCaptureBitmap = rawBitmap(),
            effect = effect,
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverride = { _, _, _, _ -> snapshot(tx = 0.02f, imageWidth = 256, imageHeight = 256) }
        )
        pipeline.release()

        assertTrue(result.faceDetected)
        assertEquals(0, result.freshFaceState.faceIndex)
        assertTrue(result.additionalFaceStates.isEmpty())
        assertTrue(result.additionalSettledPhotoReports.isEmpty())
    }

    @Test
    fun photoEvaluationDoesNotMutateTheLivePreviewEffect() {
        val effect = compile("ref_sticker_2d")
        // Simulate live preview state on the caller's shared effect.
        effect.activeTier = "C"
        effect.propertySlots.opacity.fill(0.12f)
        effect.propertySlots.visible.fill(0.5f)
        val clip = effect.behaviorRunner.clips.firstOrNull()
        if (clip != null) clip.currentTimeSec = 0.77f

        val pipeline = StillPipeline(faceProvider = null)
        val first = snapshot(tx = -0.08f, imageWidth = 256, imageHeight = 256)
        val second = snapshot(tx = 0.09f, imageWidth = 256, imageHeight = 256)
        val result = pipeline.processStillPhoto(
            rawCaptureBitmap = rawBitmap(),
            effect = effect,
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverrideMulti = { _, _, _, _ -> listOf(first, second) }
        )
        pipeline.release()

        assertEquals("live activeTier must not be rewritten by photo evaluation", "C", effect.activeTier)
        assertTrue("live propertySlots opacity must not be reset",
            effect.propertySlots.opacity.all { abs(it - 0.12f) < 1e-6f })
        assertTrue("live propertySlots visible must not be reset",
            effect.propertySlots.visible.all { abs(it - 0.5f) < 1e-6f })
        if (clip != null) {
            assertEquals("live behavior clip time must not be reset", 0.77f, clip.currentTimeSec, 1e-6f)
        }
        assertTrue(result.additionalFaceStates.isNotEmpty())
    }

    @Test
    fun primaryEvaluationIsUnaffectedByAdditionalFaces() {
        val effectA = compile("ref_sticker_2d")
        val effectB = compile("ref_sticker_2d")
        val pipeline = StillPipeline(faceProvider = null)
        val primary = snapshot(tx = -0.08f, imageWidth = 256, imageHeight = 256)
        val second = snapshot(tx = 0.09f, imageWidth = 256, imageHeight = 256)

        val single = pipeline.processStillPhoto(
            rawCaptureBitmap = rawBitmap(),
            effect = effectA,
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverride = { _, _, _, _ -> primary }
        )
        val multi = pipeline.processStillPhoto(
            rawCaptureBitmap = rawBitmap(),
            effect = effectB,
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverrideMulti = { _, _, _, _ -> listOf(primary, second) }
        )
        pipeline.release()

        assertEquals(single.settledPhotoReport, multi.settledPhotoReport)
        assertEquals(single.freshFaceState.translation[0], multi.freshFaceState.translation[0], 1e-6f)
        // P-W1.2: the additional face is now rendered too, so the multi result has one more node.
        assertEquals(single.renderedNodeCount, 1)
        assertEquals(multi.renderedNodeCount, 2)
        assertEquals(single.bitmap.getPixel(128, 128), multi.bitmap.getPixel(128, 128))
    }
}
