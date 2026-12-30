package com.example

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.opengl.Matrix as GlMatrix
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import com.example.camera.CameraController
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlanResolver
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.PlanResolution
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.capture.VideoRecorderPipeline
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.photo.OffscreenRenderer
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.UvRegistry
import com.example.engine.render.CompositionMode
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.ProjectionParams
import com.example.util.MediaStoreSaver
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.atan
import kotlin.math.tan

/**
 * Focused failure-injection and capture integrity tests for XACA A08:
 * - Corrupt/empty JPEG decode fails explicitly without fabricating a blank bitmap;
 * - SINGLE_SCENE_GL mode rejects unreliable PreviewView.bitmap fallback;
 * - XACA CPU fallback permits faithful contracts and rejects missing/unsupported required effects
 *   (facial transfer, GPU-only post like depthFade, occluder, failed asset render);
 * - Intentional no-face capture policy is preserved as CaptureOutcome.NoFaceRetake;
 * - MediaStoreSaver validates writes, deletes failed pending entries on error, and rejects
 *   errored/empty manual or auto-stopped video recordings consistently.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5A08CaptureIntegrityAndSavePolicyUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context

    private val realPng: ByteArray by lazy {
        val candidates = listOf(
            File("app/src/main/assets/filters/ref_sticker_2d/assets/star.png"),
            File("src/main/assets/filters/ref_sticker_2d/assets/star.png"),
            File("../app/src/main/assets/filters/ref_sticker_2d/assets/star.png")
        )
        candidates.firstOrNull { it.isFile }?.readBytes()
            ?: error("bundled test PNG not found")
    }

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun corruptOrEmptyJpegDecodeFailsExplicitlyWithoutFabricatingBlankBitmap() {
        val controller = CameraController(context, fakeLifecycleOwner())
        try {
            // Force deterministic decode failure (simulating corrupt JPEG bytes from HAL).
            controller.jpegDecoderForTest = { null }
            val corruptProxy = fakeJpegProxy(byteArrayOf(0x01, 0x02, 0x03, 0x04), 640, 480)
            val corruptOutcome = controller.processCapturedImageProxy(corruptProxy)
            assertTrue("Corrupt JPEG must return Failed, got $corruptOutcome", corruptOutcome is StillPipeline.CaptureOutcome.Failed)
            assertEquals(
                StillPipeline.FailureCode.JPEG_DECODE_FAILED,
                (corruptOutcome as StillPipeline.CaptureOutcome.Failed).code
            )

            // Empty JPEG plane buffer must also fail explicitly.
            val emptyProxy = fakeJpegProxy(ByteArray(0), 640, 480)
            val emptyOutcome = controller.processCapturedImageProxy(emptyProxy)
            assertTrue("Empty JPEG must return Failed, got $emptyOutcome", emptyOutcome is StillPipeline.CaptureOutcome.Failed)
            assertEquals(
                StillPipeline.FailureCode.JPEG_DECODE_FAILED,
                (emptyOutcome as StillPipeline.CaptureOutcome.Failed).code
            )

            // Stale bind generation must reject explicitly.
            val staleOutcome = controller.processCapturedImageProxy(
                image = corruptProxy,
                captureGeneration = controller.activeBindGeneration + 99L
            )
            assertTrue(staleOutcome is StillPipeline.CaptureOutcome.Failed)
            assertEquals(
                StillPipeline.FailureCode.STALE_CAMERA_GENERATION,
                (staleOutcome as StillPipeline.CaptureOutcome.Failed).code
            )
        } finally {
            controller.stop()
        }
    }

    @Test
    fun singleSceneGlModeRejectsPreviewViewBitmapFallbackWhileTransparentOverlayAllowsExplicitFallback() {
        val controller = CameraController(context, fakeLifecycleOwner())
        try {
            val previewBmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(40, 80, 120))
            }

            // In SINGLE_SCENE_GL mode, PreviewView.bitmap is stale/empty and MUST be rejected.
            controller.setPathMode(CompositionMode.SINGLE_SCENE_GL, null, null)
            val singleSceneOutcome = runBlocking {
                controller.capturePhotoOutcome(
                    activeEffect = null,
                    previewBitmap = previewBmp,
                    targetAspectRatio = 1f
                )
            }
            assertTrue(
                "SINGLE_SCENE_GL must reject PreviewView fallback, got $singleSceneOutcome",
                singleSceneOutcome is StillPipeline.CaptureOutcome.Failed
            )
            assertEquals(
                StillPipeline.FailureCode.PREVIEW_FALLBACK_UNAVAILABLE,
                (singleSceneOutcome as StillPipeline.CaptureOutcome.Failed).code
            )

            // Compatibility capturePhoto() wrapper must also return null on Failed outcome.
            val compatResult = runBlocking {
                controller.capturePhoto(
                    activeEffect = null,
                    previewBitmap = previewBmp,
                    targetAspectRatio = 1f
                )
            }
            assertEquals(null, compatResult)

            // In TRANSPARENT_OVERLAY mode with explicit previewBitmap and Normal (no filter), fallback succeeds cleanly.
            controller.setPathMode(CompositionMode.TRANSPARENT_OVERLAY, null, null)
            val overlayOutcome = runBlocking {
                controller.capturePhotoOutcome(
                    activeEffect = null,
                    previewBitmap = previewBmp,
                    targetAspectRatio = 1f
                )
            }
            assertTrue(
                "TRANSPARENT_OVERLAY Normal fallback must succeed, got $overlayOutcome",
                overlayOutcome is StillPipeline.CaptureOutcome.Success
            )
        } finally {
            controller.stop()
        }
    }

    @Test
    fun xacaCpuFallbackPermitsFaithfulEffectsAndRejectsUnsupportedOrMissingRequiredEffects() {
        val pipeline = StillPipeline(faceProvider = null)
        val rawPhoto = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(60, 70, 80))
        }
        try {
            // 1. Faithful XACA effect (sprite + colorGrade post): CPU fallback supports all required effects -> Success!
            val faithful = compileAndResolveXaca(buildSpriteAndPostManifest("a08_faithful", postEffect = "colorGrade@1", writeSpriteFile = true))
            val faithfulRes = pipeline.processStillPhoto(
                rawCaptureBitmap = rawPhoto,
                effect = faithful.effect,
                isFrontCamera = true,
                rotationDegrees = 0,
                targetAspectRatio = 1f,
                forceCpuFallback = true,
                stillInferenceOverride = { bmp, _, front, ts -> syntheticFace(bmp.width, bmp.height, front, ts) },
                runtimeSnapshot = faithful.snapshot
            )
            assertTrue("Faithful XACA CPU fallback must be saveable: ${faithfulRes.captureFailureReason}", faithfulRes.isSaveable)
            assertTrue(faithfulRes.effectApplied)
            assertTrue(faithfulRes.toCaptureOutcome() is StillPipeline.CaptureOutcome.Success)

            // 2. XACA facial-transfer required effect: CPU fallback drops W4 transfer -> Failed (CONTRACT_FIDELITY_VIOLATION)!
            val transfer = compileAndResolveXaca(buildFacialTransferManifest("a08_transfer"))
            val transferRes = pipeline.processStillPhoto(
                rawCaptureBitmap = rawPhoto,
                effect = transfer.effect,
                isFrontCamera = true,
                rotationDegrees = 0,
                targetAspectRatio = 1f,
                forceCpuFallback = true,
                stillInferenceOverride = { bmp, _, front, ts -> syntheticFace(bmp.width, bmp.height, front, ts) },
                runtimeSnapshot = transfer.snapshot
            )
            assertTrue("CPU fallback must report facialTransferUnavailable", transferRes.facialTransferUnavailable)
            assertFalse("Degraded facial-transfer XACA capture must NOT be saveable", transferRes.isSaveable)
            assertFalse(transferRes.effectApplied)
            assertEquals(StillPipeline.FailureCode.CONTRACT_FIDELITY_VIOLATION, transferRes.captureFailureCode)
            assertTrue(transferRes.toCaptureOutcome() is StillPipeline.CaptureOutcome.Failed)

            // 3. XACA GPU-only depthFade post required effect: unsupported on CPU -> Failed (CONTRACT_FIDELITY_VIOLATION)!
            val depthFade = compileAndResolveXaca(buildSpriteAndPostManifest("a08_depth_fade", postEffect = "depthFade@1", writeSpriteFile = true))
            val depthFadeRes = pipeline.processStillPhoto(
                rawCaptureBitmap = rawPhoto,
                effect = depthFade.effect,
                isFrontCamera = true,
                rotationDegrees = 0,
                targetAspectRatio = 1f,
                forceCpuFallback = true,
                stillInferenceOverride = { bmp, _, front, ts -> syntheticFace(bmp.width, bmp.height, front, ts) },
                runtimeSnapshot = depthFade.snapshot
            )
            assertFalse("GPU-only depthFade XACA capture must NOT be saveable on CPU fallback", depthFadeRes.isSaveable)
            assertEquals(StillPipeline.FailureCode.CONTRACT_FIDELITY_VIOLATION, depthFadeRes.captureFailureCode)
            assertTrue(depthFadeRes.toCaptureOutcome() is StillPipeline.CaptureOutcome.Failed)

            // 4. Required sprite asset missing on disk so required node fails to draw on CPU -> Failed!
            val missingAsset = compileAndResolveXaca(buildSpriteAndPostManifest("a08_missing_sprite", postEffect = "colorGrade@1", writeSpriteFile = false))
            val missingRes = pipeline.processStillPhoto(
                rawCaptureBitmap = rawPhoto,
                effect = missingAsset.effect,
                isFrontCamera = true,
                rotationDegrees = 0,
                targetAspectRatio = 1f,
                forceCpuFallback = true,
                stillInferenceOverride = { bmp, _, front, ts -> syntheticFace(bmp.width, bmp.height, front, ts) },
                runtimeSnapshot = missingAsset.snapshot
            )
            assertFalse("Missing required sprite node render must NOT be saveable", missingRes.isSaveable)
            assertEquals(StillPipeline.FailureCode.CONTRACT_FIDELITY_VIOLATION, missingRes.captureFailureCode)
        } finally {
            pipeline.release()
        }
    }

    @Test
    fun intentionalNoFacePolicyIsPreservedAsNoFaceRetakeOutcome() {
        val pipeline = StillPipeline(faceProvider = null)
        val faithful = compileAndResolveXaca(buildSpriteAndPostManifest("a08_noface", postEffect = "colorGrade@1", writeSpriteFile = true))
        val rawPhoto = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        try {
            val res = pipeline.processStillPhoto(
                rawCaptureBitmap = rawPhoto,
                effect = faithful.effect,
                isFrontCamera = true,
                rotationDegrees = 0,
                targetAspectRatio = 1f,
                forceCpuFallback = true,
                stillInferenceOverride = { bmp, _, front, ts ->
                    FaceGeometrySnapshot.noFace(ts, bmp.width, bmp.height, front, 0)
                },
                runtimeSnapshot = faithful.snapshot
            )
            assertTrue("Intentional no-face capture must remain saveable", res.isSaveable)
            assertFalse(res.faceDetected)
            assertTrue(res.canOneTapRetake)
            assertEquals("NO_FACE_DETECTED", res.noFaceReason)
            val outcome = res.toCaptureOutcome()
            assertTrue("Expected NoFaceRetake outcome, got $outcome", outcome is StillPipeline.CaptureOutcome.NoFaceRetake)
            val retake = outcome as StillPipeline.CaptureOutcome.NoFaceRetake
            assertEquals(StillPipeline.NO_FACE_USER_MESSAGE, retake.message)
        } finally {
            pipeline.release()
        }
    }

    @Test
    fun mediaStoreSaverValidatesWritesCleansPendingEntriesAndHandlesVideoFinalizationConsistently() {
        val provider = FakeMediaStoreProvider(tempFolder.newFolder("mediastore"))
        Robolectric.buildContentProvider(FakeMediaStoreProvider::class.java)
            .create(MediaStore.AUTHORITY)
            .get()
            .also { registered ->
                registered.installDelegate(provider)
            }

        val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(120, 80, 200))
        }

        // 1. Successful photo save clears IS_PENDING=0 and writes non-zero bytes.
        val okPhoto = runBlocking { MediaStoreSaver.saveBitmapResult(context, bmp, "A08_Ok") }
        assertTrue("Expected Saved photo, got $okPhoto", okPhoto is MediaStoreSaver.SaveResult.Saved)
        assertTrue((okPhoto as MediaStoreSaver.SaveResult.Saved).bytesWritten > 0L)
        assertEquals(1, provider.insertedUris.size)
        assertEquals(1, provider.publishedPendingClearedCount)
        assertEquals(0, provider.deletedUris.size)

        // 2. Injected openOutputStream failure deletes pending MediaStore entry and never publishes IS_PENDING=0!
        provider.failOpenFile = true
        val failedPhoto = runBlocking { MediaStoreSaver.saveBitmapResult(context, bmp, "A08_Fail") }
        assertTrue("Expected Failed photo save, got $failedPhoto", failedPhoto is MediaStoreSaver.SaveResult.Failed)
        assertEquals("Failed pending photo URI must be deleted", 1, provider.deletedUris.size)
        assertEquals("Failed write must never clear IS_PENDING=0", 1, provider.publishedPendingClearedCount)
        provider.failOpenFile = false

        // 3. Recycled bitmap fails immediately without inserting a MediaStore row.
        val recycled = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { recycle() }
        val insertsBeforeRecycled = provider.insertedUris.size
        val recycledRes = runBlocking { MediaStoreSaver.saveBitmapResult(context, recycled) }
        assertTrue(recycledRes is MediaStoreSaver.SaveResult.Failed)
        assertEquals(insertsBeforeRecycled, provider.insertedUris.size)

        // 4. Successful video save via finalizeAndSaveVideoRecording copies full file and publishes.
        val validVideoFile = tempFolder.newFile("valid_video.mp4").apply {
            writeBytes(ByteArray(2048) { (it % 251).toByte() })
        }
        val validRecResult = VideoRecorderPipeline.RecordingResult(
            outputFile = validVideoFile,
            recordedFrameCount = 45,
            durationMs = 1500L,
            firstTimestampNs = 100_000_000L,
            lastTimestampNs = 1_600_000_000L,
            usedHardwareEncoder = false,
            errorMessage = null,
            audioRecorded = false
        )
        val okVideo = runBlocking { MediaStoreSaver.finalizeAndSaveVideoRecording(context, validRecResult) }
        assertTrue("Expected Saved video, got $okVideo", okVideo is MediaStoreSaver.SaveResult.Saved)
        assertEquals(2048L, (okVideo as MediaStoreSaver.SaveResult.Saved).bytesWritten)
        assertEquals(2, provider.publishedPendingClearedCount)

        // 5. Video MediaStore write failure cleans up pending MediaStore entry.
        provider.failOpenFile = true
        val failedVideoWrite = runBlocking { MediaStoreSaver.finalizeAndSaveVideoRecording(context, validRecResult) }
        assertTrue(failedVideoWrite is MediaStoreSaver.SaveResult.Failed)
        assertEquals("Failed pending video URI must be deleted", 2, provider.deletedUris.size)
        assertEquals(2, provider.publishedPendingClearedCount)
        provider.failOpenFile = false

        // 6. Auto-stopped or manual video with errorMessage deletes invalid output file and NEVER inserts into MediaStore!
        val erroredVideoFile = tempFolder.newFile("errored_auto_stop.mp4").apply { writeBytes(ByteArray(512) { 7 }) }
        val erroredResult = VideoRecorderPipeline.RecordingResult(
            outputFile = erroredVideoFile,
            recordedFrameCount = 5,
            durationMs = 500L,
            firstTimestampNs = 100_000_000L,
            lastTimestampNs = 600_000_000L,
            usedHardwareEncoder = false,
            errorMessage = "MediaMuxer stop failed",
            audioRecorded = false
        )
        val insertsBeforeError = provider.insertedUris.size
        val rejectedAutoStop = runBlocking { MediaStoreSaver.finalizeAndSaveVideoRecording(context, erroredResult) }
        assertTrue("Errored auto-stop video must fail", rejectedAutoStop is MediaStoreSaver.SaveResult.Failed)
        assertFalse("Errored output file must be deleted", erroredVideoFile.exists())
        assertEquals("Errored video must never insert into MediaStore", insertsBeforeError, provider.insertedUris.size)

        // 7. Empty 0-byte video file is rejected and deleted without MediaStore insert.
        val emptyVideoFile = tempFolder.newFile("empty_video.mp4")
        val emptyVideoResult = VideoRecorderPipeline.RecordingResult(
            outputFile = emptyVideoFile,
            recordedFrameCount = 0,
            durationMs = 0L,
            firstTimestampNs = 0L,
            lastTimestampNs = 0L,
            usedHardwareEncoder = false,
            errorMessage = null,
            audioRecorded = false
        )
        val rejectedEmpty = runBlocking { MediaStoreSaver.finalizeAndSaveVideoRecording(context, emptyVideoResult) }
        assertTrue(rejectedEmpty is MediaStoreSaver.SaveResult.Failed)
        assertFalse("Empty video file must be deleted", emptyVideoFile.exists())
        assertEquals(insertsBeforeError, provider.insertedUris.size)
    }

    // ---- Helpers --------------------------------------------------------------------------------

    class FakeMediaStoreProvider(private var rootDir: File? = null) : ContentProvider() {
        private var delegate: FakeMediaStoreProvider? = null
        var failOpenFile: Boolean = false
        val insertedUris = ArrayList<Uri>()
        val deletedUris = ArrayList<Uri>()
        var publishedPendingClearedCount: Int = 0
        private var nextId = 1
        private val files = HashMap<Uri, File>()

        fun installDelegate(target: FakeMediaStoreProvider) {
            this.delegate = target
        }

        private fun target(): FakeMediaStoreProvider = delegate ?: this

        override fun onCreate(): Boolean = true

        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            val t = target()
            val dir = t.rootDir ?: return null
            val id = t.nextId++
            val created = Uri.withAppendedPath(uri, id.toString())
            val backingFile = File(dir, "entry_$id.bin").apply { createNewFile() }
            t.files[created] = backingFile
            t.insertedUris.add(created)
            return created
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            val t = target()
            if (t.failOpenFile) throw FileNotFoundException("Injected MediaStore stream failure for $uri")
            val backingFile = t.files[uri] ?: throw FileNotFoundException("Unknown URI: $uri")
            return ParcelFileDescriptor.open(
                backingFile,
                ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
            )
        }

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            val t = target()
            if (values?.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 0) {
                t.publishedPendingClearedCount++
            }
            return 1
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            val t = target()
            t.deletedUris.add(uri)
            t.files.remove(uri)?.delete()
            return 1
        }

        override fun query(uri: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
        override fun getType(uri: Uri): String? = null
    }

    private data class ResolvedXaca(
        val effect: com.example.engine.scene.CompiledEffect,
        val snapshot: RuntimeExecutionSnapshot
    )

    private fun buildSpriteAndPostManifest(id: String, postEffect: String, writeSpriteFile: Boolean): File {
        val dir = tempFolder.newFolder(id)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        val texFile = File(assetsDir, "sprite.png")
        if (writeSpriteFile) texFile.writeBytes(realPng)
        val postToken = "post.$postEffect"
        val manifest = JSONObject().apply {
            put("schema", "xfilter/4")
            put("id", id)
            put("name", id)
            put("version", "1.0.0")
            put("requires", JSONObject().apply {
                put("runtime", 3)
                put("features", JSONArray().put("runtime@3").put("node.sprite@1").put("material.unlit@1").put("blend.alpha@1").put(postToken))
                put("faces", 1)
            })
            put("assets", JSONArray().put(JSONObject().apply {
                put("id", "sprite_tex")
                put("type", "image")
                put("path", "assets/sprite.png")
                put("bytes", realPng.size)
                put("sha256", sha256Hex(realPng))
            }))
            put("materials", JSONObject().put("mat_sprite", JSONObject().apply {
                put("template", "unlit@1")
                put("params", JSONObject().put("map", "sprite_tex"))
                put("blend", "alpha")
            }))
            put("nodes", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "sprite_node")
                    put("type", "sprite")
                    put("anchor", "cheek_left")
                    put("material", "mat_sprite")
                    put("asset", "sprite_tex")
                    put("renderOrder", 10)
                })
                put(JSONObject().apply {
                    put("id", "post_node")
                    put("type", "post")
                    put("effect", postEffect)
                    put("renderOrder", 20)
                })
            })
            put("budgets", JSONObject().apply {
                put("maxNodes", 4)
                put("maxBehaviors", 1)
                put("maxPackageBytes", 1048576)
                put("maxTextureDim", 1024)
                put("maxTriangles", 100)
            })
            put("visualContract", JSONObject().apply {
                put("requiredEffects", JSONArray().apply {
                    put(JSONObject().apply {
                        put("id", "sprite_effect")
                        put("nodes", JSONArray().put("sprite_node"))
                        put("materials", JSONArray().put("mat_sprite"))
                        put("assets", JSONArray().put("sprite_tex"))
                    })
                    put(JSONObject().apply {
                        put("id", "post_effect")
                        put("nodes", JSONArray().put("post_node"))
                        put("materials", JSONArray())
                        put("assets", JSONArray())
                    })
                })
                put("preserve", JSONObject().apply {
                    put("conditionalVisibility", true)
                    put("animations", true)
                    put("triggers", true)
                    put("faceLifecycle", true)
                    put("userParameters", true)
                    put("multiFace", true)
                })
            })
            put("capabilityRequirements", JSONArray())
            put("variants", JSONArray().put(JSONObject().apply {
                put("id", "universal")
                put("status", "experimental")
                put("assets", JSONArray().put("sprite_tex"))
                put("execution", JSONObject().apply {
                    put("sprite_effect", "node.sprite@1+material.unlit@1")
                    put("post_effect", postToken)
                })
            }))
        }
        File(dir, "manifest.json").writeText(manifest.toString(2))
        return dir
    }

    private fun buildFacialTransferManifest(id: String): File {
        val dir = tempFolder.newFolder(id)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        File(assetsDir, "face.png").writeBytes(realPng)
        val manifest = JSONObject().apply {
            put("schema", "xfilter/4")
            put("id", id)
            put("name", id)
            put("version", "1.0.0")
            put("requires", JSONObject().apply {
                put("runtime", 3)
                put("features", JSONArray().put("runtime@3").put("node.faceMesh@1").put("material.faceTexture@1"))
                put("faces", 1)
            })
            put("assets", JSONArray().put(JSONObject().apply {
                put("id", "face_tex")
                put("type", "image")
                put("path", "assets/face.png")
                put("bytes", realPng.size)
                put("sha256", sha256Hex(realPng))
            }))
            put("materials", JSONObject().put("mat_face", JSONObject().apply {
                put("template", "faceTexture@1")
                put("params", JSONObject().put("map", "face_tex"))
                put("transfer", JSONObject().apply {
                    put("source", "mouth")
                    put("strength", 0.85)
                })
            }))
            put("nodes", JSONArray().put(JSONObject().apply {
                put("id", "face_node")
                put("type", "faceMesh")
                put("material", "mat_face")
                put("renderOrder", 10)
            }))
            put("budgets", JSONObject().apply {
                put("maxNodes", 4)
                put("maxBehaviors", 1)
                put("maxPackageBytes", 1048576)
                put("maxTextureDim", 1024)
                put("maxTriangles", 1000)
            })
            put("visualContract", JSONObject().apply {
                put("requiredEffects", JSONArray().put(JSONObject().apply {
                    put("id", "face_transfer_effect")
                    put("nodes", JSONArray().put("face_node"))
                    put("materials", JSONArray().put("mat_face"))
                    put("assets", JSONArray().put("face_tex"))
                }))
                put("preserve", JSONObject().apply {
                    put("conditionalVisibility", true)
                    put("animations", true)
                    put("triggers", true)
                    put("faceLifecycle", true)
                    put("userParameters", true)
                    put("multiFace", true)
                })
            })
            put("capabilityRequirements", JSONArray())
            put("variants", JSONArray().put(JSONObject().apply {
                put("id", "universal")
                put("status", "experimental")
                put("assets", JSONArray().put("face_tex"))
                put("execution", JSONObject().put("face_transfer_effect", "node.faceMesh@1+material.faceTexture@1"))
            }))
        }
        File(dir, "manifest.json").writeText(manifest.toString(2))
        return dir
    }

    private fun compileAndResolveXaca(dir: File): ResolvedXaca {
        val json = JSONObject(File(dir, "manifest.json").readText())
        val effect = Compiler.compile(json, dir)
        val res = ExecutionPlanResolver.resolve(
            packageId = effect.packageId,
            packageVersion = "1.0.0",
            contract = effect.visualContract,
            budgets = effect.budgets,
            snapshot = DeviceCapabilitySnapshot.unknown(compatKeys()),
            options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        )
        assertTrue("Expected plan selected, got $res", res is PlanResolution.Selected)
        val plan = (res as PlanResolution.Selected).plan
        return ResolvedXaca(
            effect = effect,
            snapshot = RuntimeExecutionSnapshot(
                filterId = effect.packageId,
                packageId = effect.packageId,
                effect = effect,
                executionPlan = plan,
                activationGeneration = 1L
            )
        )
    }

    private fun fakeJpegProxy(bytes: ByteArray, width: Int, height: Int): ImageProxy {
        val buf = ByteBuffer.wrap(bytes)
        val plane = Proxy.newProxyInstance(
            ImageProxy.PlaneProxy::class.java.classLoader,
            arrayOf(ImageProxy.PlaneProxy::class.java)
        ) { _, m, _ ->
            when (m.name) {
                "getBuffer" -> buf
                "getRowStride" -> bytes.size
                "getPixelStride" -> 1
                else -> 0
            }
        } as ImageProxy.PlaneProxy
        val info = Proxy.newProxyInstance(
            ImageInfo::class.java.classLoader,
            arrayOf(ImageInfo::class.java)
        ) { _, m, _ ->
            when (m.name) {
                "getRotationDegrees" -> 0
                "getTimestamp" -> 100L
                else -> 0
            }
        } as ImageInfo
        return Proxy.newProxyInstance(
            ImageProxy::class.java.classLoader,
            arrayOf(ImageProxy::class.java)
        ) { _, m, _ ->
            when (m.name) {
                "getPlanes" -> arrayOf(plane)
                "getWidth" -> width
                "getHeight" -> height
                "getImageInfo" -> info
                "getCropRect" -> Rect(0, 0, width, height)
                "close" -> null
                else -> 0
            }
        } as ImageProxy
    }

    private fun fakeLifecycleOwner(): LifecycleOwner = object : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply {
            currentState = Lifecycle.State.RESUMED
        }
        override val lifecycle: Lifecycle get() = registry
    }

    private fun syntheticFace(w: Int, h: Int, isFront: Boolean, ts: Long): FaceGeometrySnapshot {
        val pose = FloatArray(16)
        GlMatrix.setIdentityM(pose, 0)
        pose[14] = -0.45f
        val aspect = w.toFloat() / h.toFloat().coerceAtLeast(1f)
        val fovY = 64f
        val f = FacePoseAdapter.focalFactorFromFovY(fovY)
        val wCam = 2.0f * 0.45f * aspect / f
        val hCam = 2.0f * 0.45f / f
        val uvs = UvRegistry.CANONICAL_UVS
        val landmarks = FloatArray(UvRegistry.VERTEX_COUNT * 3)
        for (i in 0 until UvRegistry.VERTEX_COUNT) {
            val lx = (uvs[i * 2] - 0.5f) * 0.14f
            val ly = (0.5f - uvs[i * 2 + 1]) * 0.175f
            landmarks[i * 3] = 0.5f + lx / wCam
            landmarks[i * 3 + 1] = 0.5f - ly / hCam
            landmarks[i * 3 + 2] = 0f
        }
        return FaceGeometrySnapshot.create(
            timestampNs = ts,
            imageWidth = w,
            imageHeight = h,
            rotationDegrees = 0,
            isFrontCamera = isFront,
            isTracking = true,
            landmarks = landmarks,
            rawPoseMatrix = pose,
            blendshapes = emptyMap(),
            projectionParams = ProjectionParams(
                fovYDeg = fovY,
                fovXDeg = Math.toDegrees(2.0 * atan(tan(Math.toRadians(fovY * 0.5)) * aspect)).toFloat(),
                cropAspectRatio = aspect,
                isCalibratedFromIntrinsics = true
            )
        )
    }

    private fun compatKeys(): CapabilityCompatibilityKeys = CapabilityCompatibilityKeys(
        engineVersion = "test",
        packageSchemaVersion = "xfilter/4",
        modelVersion = "test-model",
        topologyId = "test-topo",
        osSdkInt = 34,
        glRenderer = "test-gpu",
        glVendor = "test-vendor",
        deviceModel = "test-device",
        socModel = "test-soc",
        appVersionCode = 1
    )

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = "0123456789abcdef"
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xff
                append(hex[v ushr 4])
                append(hex[v and 0x0f])
            }
        }
    }
}
