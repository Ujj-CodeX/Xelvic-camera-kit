package com.example

import android.graphics.Bitmap
import com.example.engine.capture.AnalysisFrame
import com.example.engine.perception.FaceGeometryProvider
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.perception.ProviderConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * Category 10 W1 (P-W1.0) — additive multi-face still provider contract.
 * Existing providers overriding only `detectStillImage` stay single-face and are called once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W1StillProviderContractUnitTest {

    private class SingleFaceProvider : FaceGeometryProvider {
        override val modelSha256: String = FaceGeometrySnapshot.EXPECTED_MODEL_SHA256
        val stillCalls = AtomicInteger(0)
        override fun start(config: ProviderConfig) {}
        override fun stop() {}
        override fun submit(frame: AnalysisFrame) {}
        override fun setListener(listener: (FaceGeometrySnapshot) -> Unit) {}

        override fun detectStillImage(
            bitmap: Bitmap,
            rotationDegrees: Int,
            isFrontCamera: Boolean,
            timestampNs: Long
        ): FaceGeometrySnapshot {
            stillCalls.incrementAndGet()
            return FaceGeometrySnapshot.create(
                timestampNs = timestampNs,
                imageWidth = bitmap.width,
                imageHeight = bitmap.height,
                rotationDegrees = rotationDegrees,
                isFrontCamera = isFrontCamera,
                isTracking = true,
                landmarks = FloatArray(478 * 3),
                rawPoseMatrix = FloatArray(16).also { it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f },
                blendshapes = mapOf("jawOpen" to 0.25f),
                modelSha256 = modelSha256
            )
        }
    }

    @Test
    fun defaultStillFacesDelegatesOnceToSingleFaceDetection() {
        val provider = SingleFaceProvider()
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        val faces = provider.detectStillImageFaces(bitmap, 0, true, 123_456L)

        assertEquals("detectStillImage must be invoked exactly once", 1, provider.stillCalls.get())
        assertEquals(1, faces.size)
        assertEquals(0, faces[0].faceIndex)
        assertEquals(123_456L, faces[0].timestampNs)
        assertEquals(64, faces[0].imageWidth)
        assertEquals(48, faces[0].imageHeight)
        assertTrue(faces[0].isTracking)
        assertEquals(0.25f, faces[0].blendshapes["jawOpen"] ?: 0f, 1e-6f)
    }

    @Test
    fun singleFaceDetectStillImageContractIsUnchanged() {
        val provider = SingleFaceProvider()
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val snapshot = provider.detectStillImage(bitmap, 0, false, 55L)
        assertEquals(1, provider.stillCalls.get())
        assertEquals(55L, snapshot.timestampNs)
        assertEquals(32, snapshot.imageWidth)
        assertEquals(0, snapshot.faceIndex)
    }
}
