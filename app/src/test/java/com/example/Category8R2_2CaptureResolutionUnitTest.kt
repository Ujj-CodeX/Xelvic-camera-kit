package com.example

import android.graphics.Bitmap
import android.graphics.Color
import com.example.engine.capture.VideoRecorderPipeline
import com.example.engine.photo.OffscreenRenderer
import com.example.engine.pkg.Compiler
import com.example.engine.render.SingleSceneCompositionSurface
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 8 R2.2 — capture resolution independent of the display surface.
 *
 * While recording, the Path B scene/Capture target renders at the recorder's encoder-aligned
 * capture size; the display target stays at surface size and presents the scene scaled. Still
 * capture already renders at the base-photo resolution.
 *
 * Device golden (visual parity, frame pacing) remains a release gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R2_2CaptureResolutionUnitTest {

    @Test
    fun recordingSceneRendersAtEncoderCaptureSize_notDisplaySize() {
        val dir = File(System.getProperty("java.io.tmpdir"), "xelvic_r22_${System.nanoTime()}").apply { mkdirs() }
        val recorder = VideoRecorderPipeline()
        val surface = SingleSceneCompositionSurface().apply {
            this.videoRecorder = recorder
            onSurfaceChanged(1080, 1920, 0)
        }
        try {
            assertEquals(1080, surface.currentSceneRenderWidth)
            assertEquals(1920, surface.currentSceneRenderHeight)

            val started = recorder.startRecording(
                VideoRecorderPipeline.RecordingConfig(
                    outputFile = File(dir, "capture.mp4"),
                    width = 720,
                    height = 1280,
                    useHardwareCodec = false,
                    enableAudio = false
                )
            )
            assertTrue("Deterministic recorder start must succeed", started)
            assertEquals(VideoRecorderPipeline.State.RECORDING, recorder.state)
            assertEquals(720, recorder.captureWidth)
            assertEquals(1280, recorder.captureHeight)
            assertEquals("Capture target must render at 720p, not the 1080p display", 720, surface.currentSceneRenderWidth)
            assertEquals(1280, surface.currentSceneRenderHeight)

            recorder.stopRecording()
            assertEquals("After stop, the live scene returns to display size", 1080, surface.currentSceneRenderWidth)
            assertEquals(1920, surface.currentSceneRenderHeight)
        } finally {
            try {
                recorder.stopRecording()
            } catch (_: Throwable) {
            }
            dir.deleteRecursively()
        }
    }

    @Test
    fun oddCaptureConfig_isEncoderAlignedBeforeRendering() {
        val dir = File(System.getProperty("java.io.tmpdir"), "xelvic_r22_odd_${System.nanoTime()}").apply { mkdirs() }
        val recorder = VideoRecorderPipeline()
        val surface = SingleSceneCompositionSurface().apply {
            this.videoRecorder = recorder
            onSurfaceChanged(1080, 1920, 0)
        }
        try {
            val started = recorder.startRecording(
                VideoRecorderPipeline.RecordingConfig(
                    outputFile = File(dir, "capture.mp4"),
                    width = 721,
                    height = 1281,
                    useHardwareCodec = false,
                    enableAudio = false
                )
            )
            assertTrue(started)
            assertEquals(720, recorder.captureWidth)
            assertEquals(1280, recorder.captureHeight)
            assertEquals(720, surface.currentSceneRenderWidth)
            assertEquals(1280, surface.currentSceneRenderHeight)
            recorder.stopRecording()
        } finally {
            try {
                recorder.stopRecording()
            } catch (_: Throwable) {
            }
            dir.deleteRecursively()
        }
    }

    @Test
    fun stillCapture_keepsBasePhotoResolutionIndependentOfDisplay() {
        val effect = Compiler.compile(
            JSONObject(
                """
                {
                  "schema": "xfilter/3",
                  "id": "com.xelvic.test.category8.r2_2.still",
                  "name": "R2.2 still",
                  "version": "1.0.0",
                  "nodes": []
                }
                """.trimIndent()
            ),
            File(".")
        )
        val base = Bitmap.createBitmap(96, 128, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(80, 90, 100))
        }
        val out = OffscreenRenderer().renderToPhoto(
            baseBitmap = base,
            effect = effect,
            faceState = FaceState.EMPTY,
            evaluator = SceneEvaluator(),
            forceCpuFallback = true
        )
        assertNotNull(out.bitmap)
        assertEquals(96, out.bitmap.width)
        assertEquals(128, out.bitmap.height)
    }
}
