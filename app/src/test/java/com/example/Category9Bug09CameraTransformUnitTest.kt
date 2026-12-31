package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.opengl.Matrix as GlMatrix
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import com.example.engine.capture.AnalysisFrame
import com.example.engine.capture.CameraInputSurface
import com.example.engine.capture.CameraSession
import com.example.engine.capture.DefaultFrameRing
import com.example.engine.capture.FrameClock
import com.example.engine.capture.FrameRing
import com.example.engine.capture.SurfaceTextureCameraInputSurface
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.perception.FaceGeometryProvider
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.perception.ProviderConfig
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.UvRegistry
import com.example.engine.signal.CameraIntrinsics
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState
import com.example.engine.signal.ProjectionParams
import com.example.engine.signal.SignalPipeline
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * BUG-09 — front/rear camera switching, rotation and filter-rendering parity (headless).
 *
 * Covers bind-scoped generation rejection for frames/metadata/inference, complete per-camera
 * tracking reset, 0/90/180/270 metadata-driven input transforms, asymmetric crops/non-square
 * viewports, no old-frame relabeling, single ImageProxy close, and package render alignment.
 * Device camera/HAL behavior remains a hardware gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Bug09CameraTransformUnitTest {

    // ---------------------------------------------------------------------------------------------
    // Front -> rear -> front, rapid switching, stale results & metadata
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rapidFrontRearFrontSwitchingResetsTrackingAndRejectsOldGenerations() {
        val provider = QueueingProvider()
        val pipeline = SignalPipeline()
        val governor = PerformanceGovernor()
        val session = CameraSession(provider, pipeline, governor)
        session.startProvider(ProviderConfig())

        // Gen 1 (front): accept a frame + result with blendshapes.
        session.beginCameraBind(1L, isFront = true, rotationDegrees = 0)
        val frontFrame = submitWithProxy(session, session.currentTrackingGeneration, front = true)
        assertNotNull(frontFrame)
        provider.emit(snapshotAccepted(frontFrame!!.cameraGeneration, front = true))
        assertTrue("front generation must publish tracking state", pipeline.getLatestState().isVisible)
        assertEquals("faceAcquired", pipeline.consumeLatestState().triggeredEvent)

        // Gen 2 (rear): complete reset.
        session.beginCameraBind(2L, isFront = false, rotationDegrees = 90)
        val resetState = pipeline.getLatestState()
        assertFalse("lens switch must clear published FaceState visibility", resetState.isVisible)
        assertFalse("lens switch must clear published tracking lifecycle", resetState.lifecycle == FaceLifecycle.State.TRACKING)
        assertTrue("lens switch must clear held blendshapes", session.lastHeldBlendshapes.isEmpty())
        assertFalse("lens switch must clear active camera state", session.isFrontCamera)
        assertEquals(90, session.displayRotationDegrees)
        assertEquals(2L, session.currentTrackingGeneration)
        assertTrue(session.trackingResetCount >= 2L)

        // Stale inference from gen 1 must be rejected, not repopulate state.
        val staleDropsBefore = session.staleResultDroppedCount
        provider.emit(snapshotAccepted(1L, front = true))
        assertFalse("stale front result must not repopulate state", pipeline.getLatestState().isVisible)
        assertTrue(session.staleResultDroppedCount > staleDropsBefore)

        // Stale analysis frame from gen 1 is rejected and its ImageProxy closed exactly once.
        val staleProxy = countedProxy(ts = 500_000_000L)
        val staleAccepted = session.submitAnalysisFrame(
            imageProxy = staleProxy.proxy,
            timestampNs = 500_000_000L,
            rotationDegrees = 270,
            isFrontCamera = true,
            cameraGeneration = 1L
        )
        assertFalse("old-generation analysis frame must be rejected", staleAccepted)
        assertEquals("rejected stale frame must close ImageProxy exactly once", 1, staleProxy.closeCount.get())

        // Rapid switch to gen 3 (front) before gen 2's inference completes.
        session.beginCameraBind(3L, isFront = true, rotationDegrees = 0)
        assertTrue("front lens must be restored", session.isFrontCamera)
        assertEquals(3L, session.currentTrackingGeneration)
        provider.emit(snapshotAccepted(2L, front = false))
        assertFalse("gen-2 late result must be rejected after rapid gen-3 switch", pipeline.getLatestState().isVisible)

        // Gen-3 frame and result are accepted.
        val gen3Frame = submitWithProxy(session, 3L, front = true)
        assertNotNull(gen3Frame)
        assertEquals(3L, gen3Frame!!.cameraGeneration)
        provider.emit(snapshotAccepted(3L, front = true))
        assertTrue("current-generation result must be accepted", pipeline.getLatestState().isVisible)
        assertTrue(pipeline.getLatestState().isFrontCamera)
    }

    @Test
    fun captureMetadataFromOldGenerationIsRejectedAndRebindResetsState() {
        val provider = QueueingProvider()
        val pipeline = SignalPipeline()
        val governor = PerformanceGovernor()
        val session = CameraSession(provider, pipeline, governor)

        session.beginCameraBind(1L, isFront = true, rotationDegrees = 0)
        val frontIntrinsics = CameraIntrinsics(
            focalLengthMm = 3.2f, sensorWidthMm = 5.8f, sensorHeightMm = 4.35f,
            pixelArrayWidth = 3264, pixelArrayHeight = 2448,
            activeArrayWidth = 3264, activeArrayHeight = 2448
        )
        session.configureCameraIntrinsics(frontIntrinsics)
        session.recordCaptureResultMetadata(
            focalLengthMm = 3.2f,
            scalerCropRegion = scalerCropWithDefaults(),
            cameraGeneration = 1L
        )
        assertEquals(3.2f, session.lastCaptureFocalLengthMm, 1e-5f)

        // Switch to gen 2 (rear): reset clears metadata.
        session.beginCameraBind(2L, isFront = false, rotationDegrees = 0)
        assertEquals(0f, session.lastCaptureFocalLengthMm, 1e-5f)
        assertEquals(null, session.lastScalerCropRegion)

        // A late CaptureResult from gen 1 must be ignored.
        session.recordCaptureResultMetadata(
            focalLengthMm = 9.9f,
            scalerCropRegion = scalerCropWithDefaults(),
            cameraGeneration = 1L
        )
        assertEquals("stale capture metadata must not overwrite current bind", 0f, session.lastCaptureFocalLengthMm, 1e-5f)

        session.recordCaptureResultMetadata(
            focalLengthMm = 4.8f,
            scalerCropRegion = scalerCropWithDefaults(),
            cameraGeneration = 2L
        )
        assertEquals(4.8f, session.lastCaptureFocalLengthMm, 1e-5f)

        // Rebind (resolution/format) invalidates old in-flight results and resets tracking.
        val frame = submitWithProxy(session, 2L, front = false)
        assertNotNull(frame)
        provider.emit(snapshotAccepted(2L, front = false))
        assertTrue(pipeline.getLatestState().isVisible)
        session.onAnalysisRebound("RGBA_8888", "SMALL")
        assertFalse("analysis rebind must clear published tracking state", pipeline.getLatestState().isVisible)
        assertTrue("analysis rebind must clear held blendshapes", session.lastHeldBlendshapes.isEmpty())
        assertEquals(ProjectionParams.DEFAULT, session.lastProjectionParams)
        provider.emit(snapshotAccepted(2L, front = false))
        assertFalse("pre-rebind result must be rejected after generation bump", pipeline.getLatestState().isVisible)
    }

    // ---------------------------------------------------------------------------------------------
    // Input transform: rotations, metadata, crops, mirroring, no relabeling
    // ---------------------------------------------------------------------------------------------

    @Test
    fun inputTransformHandlesAllRotationsAndFrontRearMirroring() {
        // Pure rotation cases: cropping is covered by the asymmetric-crop and parity tests below.
        val base = CameraInputSurface.InputOptions(
            cropCenter = false, mirrorH = false, mirrorV = false, pausable = false,
            rotationDegrees = 0, sourceWidth = 400, sourceHeight = 200,
            viewportWidth = 200, viewportHeight = 400
        )
        val w = 400f
        val h = 200f

        // 0/90/180/270 on a 400x200 buffer viewed into a 200x400 oriented viewport.
        val cases = listOf(0 to floatArrayOf(0.25f, 0.5f), 90 to floatArrayOf(0.5f, 0.75f),
            180 to floatArrayOf(0.75f, 0.5f), 270 to floatArrayOf(0.5f, 0.25f))
        for ((rot, expected) in cases) {
            val m = CameraInputSurface.computeSingleOwnerInputMatrix(base.copy(rotationDegrees = rot))
            val p = apply2d(m, 0.25f, 0.5f)
            assertEquals("rot=$rot X", expected[0], p[0], 1e-4f)
            assertEquals("rot=$rot Y", expected[1], p[1], 1e-4f)
        }

        // Front camera mirror is applied once (no determinant heuristic).
        val frontM = CameraInputSurface.computeSingleOwnerInputMatrix(base.copy(mirrorH = true))
        val fp = apply2d(frontM, 0.25f, 0.5f)
        assertEquals("front mirror must flip X once", 0.75f, fp[0], 1e-4f)
        val rearM = CameraInputSurface.computeSingleOwnerInputMatrix(base.copy(mirrorH = false))
        assertEquals("rear camera must not mirror", 0.25f, apply2d(rearM, 0.25f, 0.5f)[0], 1e-4f)

        // hasCameraTransform=true: rawSt already contains the sensor orientation; only display
        // target rotation is applied, and the old sensor rotationDegrees must not double-rotate.
        val meta = base.copy(
            rotationDegrees = 90,
            hasCameraTransform = true,
            targetRotationDegrees = 0,
            viewportWidth = 400,
            viewportHeight = 200
        )
        val metaM = CameraInputSurface.computeSingleOwnerInputMatrix(meta)
        val mp = apply2d(metaM, 0.25f, 0.5f)
        assertEquals("target rotation 0 must not double-rotate", 0.25f, mp[0], 1e-4f)
        assertEquals(0.5f, mp[1], 1e-4f)

        val metaRot90 = meta.copy(targetRotationDegrees = 90, viewportWidth = 200, viewportHeight = 400)
        val mp90 = apply2d(CameraInputSurface.computeSingleOwnerInputMatrix(metaRot90), 0.25f, 0.5f)
        assertEquals("target rotation 90 must rotate", 0.5f, mp90[0], 1e-4f)
        assertEquals(0.75f, mp90[1], 1e-4f)

        // A rawSt whose determinant suggests "already mirrored" must not suppress the explicit
        // mirrorH flag (old heuristic double/un-mirrored HALs).
        val rawFlipped = floatArrayOf(
            -1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val mirrored = CameraInputSurface.computeSingleOwnerInputMatrix(
            base.copy(rotationDegrees = 0, mirrorH = true, viewportWidth = 400, viewportHeight = 200),
            rawFlipped
        )
        assertTrue("explicit front mirror must still apply with det>0 rawSt", mirrored[0] > 0f)
    }

    @Test
    fun landscapeBufferPortraitViewportWithCameraTransformAndRotatedSurfaceTexture() {
        // Realistic back/front camera: landscape sensor buffer (4000x3000), portrait viewport
        // (1080x1920), CameraX rotationDegrees=90, hasCameraTransform=true (raw SurfaceTexture
        // matrix already rotated), targetRotation=0. Oriented dims must swap to 3000x4000, giving
        // FILL_CENTER scaleU = (1080/1920) / (3000/4000) = 0.75 applied exactly once.
        val rawSt = rotationMatrixAboutCenter(90f)
        for (front in listOf(false, true)) {
            val options = CameraInputSurface.InputOptions(
                cropCenter = true, mirrorH = front, mirrorV = false, pausable = false,
                rotationDegrees = 90, sourceWidth = 4000, sourceHeight = 3000,
                viewportWidth = 1080, viewportHeight = 1920,
                hasCameraTransform = true, targetRotationDegrees = 0
            )
            val m = CameraInputSurface.computeSingleOwnerInputMatrix(options, rawSt)
            val sx = if (front) -0.75f else 0.75f
            for ((u, v) in listOf(0.1f to 0.3f, 0.5f to 0.5f, 0.9f to 0.7f, 0f to 0.5f, 1f to 0.5f)) {
                // View -> upright content scale, then rawSt rotates 90 deg about center.
                val scaledX = 0.5f + sx * (u - 0.5f)
                val expectedX = 1f - v
                val expectedY = scaledX
                val p = apply2d(m, u, v)
                assertEquals("front=$front X for ($u,$v)", expectedX, p[0], 1e-4f)
                assertEquals("front=$front Y for ($u,$v)", expectedY, p[1], 1e-4f)
            }
            // Scale magnitude must equal 0.75 (single crop, not 0.75^2).
            val left = apply2d(m, 0f, 0.5f)
            val right = apply2d(m, 1f, 0.5f)
            assertEquals("front=$front single FILL_CENTER scale", 0.75f, abs(right[1] - left[1]), 1e-4f)
            // Front/rear parity: mirror once about the upright content centre.
            val rear = CameraInputSurface.computeSingleOwnerInputMatrix(options.copy(mirrorH = false), rawSt)
            val frontM = CameraInputSurface.computeSingleOwnerInputMatrix(options.copy(mirrorH = true), rawSt)
            val rp = apply2d(rear, 0.1f, 0.3f)
            val fp = apply2d(frontM, 0.1f, 0.3f)
            assertEquals("mirror applies once X", rp[0], fp[0], 1e-4f)
            assertEquals("mirror flips scaled axis", 1f - rp[1], fp[1], 1e-4f)
        }
    }

    @Test
    fun asymmetricCropRectComposesOnceWithLandscapeRotatedBufferAndCameraTransform() {
        val rawSt = rotationMatrixAboutCenter(90f)
        for (front in listOf(false, true)) {
            val options = CameraInputSurface.InputOptions(
                cropCenter = true, mirrorH = front, mirrorV = false, pausable = false,
                rotationDegrees = 90, sourceWidth = 4000, sourceHeight = 3000,
                viewportWidth = 1080, viewportHeight = 1920,
                hasCameraTransform = true, targetRotationDegrees = 0,
                cropLeft = 0.1f, cropTop = 0.2f, cropWidth = 0.5f, cropHeight = 0.4f
            )
            val m = CameraInputSurface.computeSingleOwnerInputMatrix(options, rawSt)
            // Oriented dims: W=3000*0.4=1200, H=4000*0.5=2000 -> aspect 0.6 vs view 0.5625.
            val sx = if (front) -0.9375f else 0.9375f
            fun expected(u: Float, v: Float): FloatArray {
                val contentX = 0.5f + sx * (u - 0.5f)
                // rawSt rotates upright content 90 deg about center, then cropRect (raw buffer
                // coordinates) is applied once in the rotated/raw buffer domain.
                val rotatedX = 1f - v
                val rotatedY = contentX
                val bufferX = 0.1f + 0.5f * rotatedX
                val bufferY = 0.2f + 0.4f * rotatedY
                return floatArrayOf(bufferX, bufferY)
            }
            val center = apply2d(m, 0.5f, 0.5f)
            assertEquals("front=$front crop centre X", 0.35f, center[0], 1e-4f)
            assertEquals("front=$front crop centre Y", 0.4f, center[1], 1e-4f)
            var minBufferX = Float.MAX_VALUE
            var maxBufferX = -Float.MAX_VALUE
            var minBufferY = Float.MAX_VALUE
            var maxBufferY = -Float.MAX_VALUE
            for ((u, v) in listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f, 0.25f to 0.75f)) {
                val p = apply2d(m, u, v)
                val e = expected(u, v)
                assertEquals("front=$front X for ($u,$v)", e[0], p[0], 1e-4f)
                assertEquals("front=$front Y for ($u,$v)", e[1], p[1], 1e-4f)
                minBufferX = minOf(minBufferX, p[0])
                maxBufferX = maxOf(maxBufferX, p[0])
                minBufferY = minOf(minBufferY, p[1])
                maxBufferY = maxOf(maxBufferY, p[1])
            }
            // Raw crop rect spans once on each axis; the FILL_CENTER scale is applied once to the
            // cropped dimension (no double crop).
            assertEquals("front=$front crop rect width once", 0.5f, maxBufferX - minBufferX, 1e-4f)
            assertEquals("front=$front crop rect height once", 0.4f * 0.9375f, maxBufferY - minBufferY, 1e-4f)
            assertTrue("front=$front inside crop rect", minBufferX >= 0.099f && maxBufferX <= 0.601f)
            assertTrue("front=$front inside crop rect Y", minBufferY >= 0.199f && maxBufferY <= 0.601f)
        }
    }

    @Test
    fun asymmetricCropAndNonSquareViewportMapCenterAndStayInsideCrop() {
        val options = CameraInputSurface.InputOptions(
            cropCenter = true, mirrorH = true, mirrorV = false, pausable = false,
            rotationDegrees = 90, sourceWidth = 1000, sourceHeight = 500,
            viewportWidth = 800, viewportHeight = 1200,
            cropLeft = 0.1f, cropTop = 0.2f, cropWidth = 0.5f, cropHeight = 0.4f
        )
        val m = CameraInputSurface.computeSingleOwnerInputMatrix(options)
        val center = apply2d(m, 0.5f, 0.5f)
        assertEquals("view centre must map to crop centre X", 0.35f, center[0], 1e-4f)
        assertEquals("view centre must map to crop centre Y", 0.40f, center[1], 1e-4f)

        for ((u, v) in listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f, 0.25f to 0.75f)) {
            val p = apply2d(m, u, v)
            assertTrue("X for ($u,$v) must stay inside crop: ${p[0]}", p[0] in 0.099f..0.601f)
            assertTrue("Y for ($u,$v) must stay inside crop: ${p[1]}", p[1] in 0.199f..0.601f)
        }

        // Non-square viewport fill-centre with rotation 0: 2:1 source into 1:1 view crops X to the
        // central half; no orientation heuristics are involved.
        val fill = CameraInputSurface.InputOptions(
            cropCenter = true, mirrorH = false, mirrorV = false, pausable = false,
            rotationDegrees = 0, sourceWidth = 1000, sourceHeight = 500,
            viewportWidth = 500, viewportHeight = 500
        )
        val fm = CameraInputSurface.computeSingleOwnerInputMatrix(fill)
        assertEquals(0.25f, apply2d(fm, 0f, 0.5f)[0], 1e-4f)
        assertEquals(0.75f, apply2d(fm, 1f, 0.5f)[0], 1e-4f)
    }

    @Test
    fun previewVideoInputTransformMatchesLandmarkTransformForNonSquareViewports() {
        // CameraInputSurface (preview + video Path B) and the 2D landmark/photo transform must agree
        // on FILL_CENTER + single mirror for non-square viewports.
        val viewW = 1080
        val viewH = 1920
        val cropW = 3000
        val cropH = 4000
        val cropAspect = cropW.toFloat() / cropH.toFloat()
        val viewAspect = viewW.toFloat() / viewH.toFloat()
        for (front in listOf(true, false)) {
            val options = CameraInputSurface.InputOptions(
                cropCenter = true, mirrorH = front, mirrorV = false, pausable = false,
                rotationDegrees = 0, sourceWidth = cropW, sourceHeight = cropH,
                viewportWidth = viewW, viewportHeight = viewH
            )
            val m = CameraInputSurface.computeSingleOwnerInputMatrix(options)
            val manual = FacePoseAdapter.computeManualFillCenterImageToViewTransform(
                cropAspectRatio = cropAspect,
                viewAspectRatio = viewAspect,
                isFrontCamera = front
            )
            for ((cu, cv) in listOf(0.2f to 0.3f, 0.5f to 0.5f, 0.8f to 0.7f)) {
                // content (crop) normalized -> view via manual transform
                val expectedX = manual[0] * cu + manual[1] * cv + manual[2]
                val expectedY = manual[3] * cu + manual[4] * cv + manual[5]
                // Our input matrix maps view -> content; invert by solving the 2x2 affine part.
                val vp = apply2d(m, expectedX, expectedY)
                assertEquals("front=$front content X for ($cu,$cv)", cu, vp[0], 1e-3f)
                assertEquals("front=$front content Y for ($cu,$cv)", cv, vp[1], 1e-3f)
            }
        }
    }

    @Test
    fun updateOptionsRetiresOldFramesInsteadOfRelabelingThem() {
        val surface = SurfaceTextureCameraInputSurface(
            initialOptions = CameraInputSurface.InputOptions(
                cropCenter = true, mirrorH = true, mirrorV = false, pausable = false,
                rotationDegrees = 0, sourceWidth = 1080, sourceHeight = 1920,
                viewportWidth = 1080, viewportHeight = 1920
            ),
            frameRing = DefaultFrameRing(delayDepth = 0)
        )
        surface.attachToGlContext(7)
        surface.pushSyntheticFrame(sensorTimestampNs = 500_000_000L, alignedElapsedRealtimeNs = 500_100_000L)
        assertEquals(1L, surface.frameRing.recordedFrameCount)
        assertEquals(500_000_000L, surface.lastSensorTimestampNs)

        // A lens/mirror change must not record the old frame again as a fresh frame.
        surface.updateOptions(surface.options.copy(mirrorH = false))
        assertEquals("old frame must be retired, not relabeled as fresh", 0L, surface.frameRing.recordedFrameCount)
        assertFalse(surface.hasValidFrame)
        assertEquals(0L, surface.lastSensorTimestampNs)

        surface.pushSyntheticFrame(sensorTimestampNs = 566_666_666L, alignedElapsedRealtimeNs = 566_766_666L)
        assertEquals(1L, surface.frameRing.recordedFrameCount)
        assertEquals(566_666_666L, surface.lastSensorTimestampNs)
        surface.release()
    }

    // ---------------------------------------------------------------------------------------------
    // Package render alignment (PNG / GLB / beauty / hybrid) + proxy close ownership
    // ---------------------------------------------------------------------------------------------

    @Test
    fun pngGlbBeautyAndHybridPackagesRenderWithAlignedStillTransform() {
        val assetsRoot = listOf(
            File("src/main/assets"), File("app/src/main/assets"), File("../app/src/main/assets")
        ).firstOrNull { it.exists() } ?: throw IllegalStateException("assets root not found")
        val packages = listOf(
            "ref_sticker_2d" to "PNG sprite",
            "approved_rectangular_eyewear" to "GLB model",
            "no_makeup_beauty" to "beauty post",
            "multi_prop" to "PNG+GLB hybrid"
        )
        val pipeline = StillPipeline(faceProvider = null)
        try {
            for ((folder, label) in packages) {
                val dir = File(assetsRoot, "filters/$folder")
                val effect = Compiler.compile(JSONObject(File(dir, "manifest.json").readText()), dir)
                val raw = Bitmap.createBitmap(512, 640, Bitmap.Config.ARGB_8888)
                raw.eraseColor(Color.rgb(24, 30, 42))
                val result = pipeline.processStillPhoto(
                    rawCaptureBitmap = raw,
                    effect = effect,
                    isFrontCamera = true,
                    rotationDegrees = 0,
                    targetAspectRatio = 512f / 640f,
                    forceCpuFallback = true,
                    stillInferenceOverride = { infBmp, _, front, ts ->
                        canonicalSnapshot(infBmp.width, infBmp.height, 0.8f, 68f, 0.06f, -0.03f, -0.45f, 25f, front, ts)
                    }
                )
                assertTrue("$label must detect the face", result.faceDetected)
                assertTrue("$label must render at least one node", result.renderedNodeCount >= 1)
                assertEquals("$label output size", 512, result.bitmap.width)
                assertEquals(640, result.bitmap.height)
                val state = result.freshFaceState
                assertEquals("$label analysis FOV preserved", 68f, state.projectionParams.fovYDeg, 1e-4f)

                // 2D landmark transform and 3D unprojection agree for the off-centre face.
                val landmarks = state.landmarks!!
                val nose = 1
                val mapped2d = FacePoseAdapter.mapLandmarkToViewWithPoseDelta(
                    u = landmarks[nose * 3], v = landmarks[nose * 3 + 1], z = landmarks[nose * 3 + 2],
                    faceState = state, viewWidth = 512f, viewHeight = 640f
                )
                val cam = FloatArray(3)
                assertTrue(FacePoseAdapter.unprojectLandmarkToCameraSpace(state, nose, 512f / 640f, outCam = cam))
                val projection = FacePoseAdapter.createCameraProjection(
                    fovYDeg = state.projectionParams.visibleViewFovYDeg(512f / 640f),
                    aspectRatio = 512f / 640f,
                    near = state.projectionParams.near,
                    far = state.projectionParams.far,
                    frontFacing = state.isFrontCamera
                )
                val clipX = projection[0] * cam[0] + projection[4] * cam[1] + projection[8] * cam[2] + projection[12]
                val clipY = projection[1] * cam[0] + projection[5] * cam[1] + projection[9] * cam[2] + projection[13]
                val clipW = projection[3] * cam[0] + projection[7] * cam[1] + projection[11] * cam[2] + projection[15]
                val screenX = (clipX / clipW + 1f) * 0.5f * 512f
                val screenY = (1f - clipY / clipW) * 0.5f * 640f
                assertEquals("$label 2D/3D X alignment", screenX, mapped2d[0], 6f)
                assertEquals("$label 2D/3D Y alignment", screenY, mapped2d[1], 6f)
            }
        } finally {
            pipeline.release()
        }
    }

    @Test
    fun staleAcceptedFramesAndProviderOwnershipNeverDoubleCloseImageProxy() {
        val provider = QueueingProvider().apply { closeAcceptedProxies = true }
        val session = CameraSession(provider, SignalPipeline(), PerformanceGovernor())
        session.beginCameraBind(1L, isFront = true, rotationDegrees = 0)

        val accepted = countedProxy(ts = 100_000_000L)
        assertTrue(
            session.submitAnalysisFrame(
                imageProxy = accepted.proxy,
                timestampNs = 100_000_000L,
                rotationDegrees = 0,
                isFrontCamera = true,
                cameraGeneration = 1L
            )
        )
        assertEquals("accepted proxy must be closed exactly once by the provider", 1, accepted.closeCount.get())

        val stale = countedProxy(ts = 133_000_000L)
        assertFalse(
            session.submitAnalysisFrame(
                imageProxy = stale.proxy,
                timestampNs = 133_000_000L,
                rotationDegrees = 0,
                isFrontCamera = true,
                cameraGeneration = 0L
            )
        )
        assertEquals("stale proxy must be closed exactly once by the session", 1, stale.closeCount.get())
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private class QueueingProvider : FaceGeometryProvider {
        var closeAcceptedProxies = false
        var lastFrame: AnalysisFrame? = null
            private set
        var lastFrameCount: Int = 0
            private set
        private var listener: ((FaceGeometrySnapshot) -> Unit)? = null
        override val modelSha256: String = "test"
        override fun setListener(listener: (FaceGeometrySnapshot) -> Unit) { this.listener = listener }
        override fun start(config: ProviderConfig) {}
        override fun updateConfig(config: ProviderConfig) {}
        override fun updateAnalysisSize(longEdgePx: Int) {}
        override fun submit(frame: AnalysisFrame) {
            lastFrame = frame
            lastFrameCount++
            if (closeAcceptedProxies) frame.imageProxy?.close()
        }
        override fun stop() {}
        fun emit(snapshot: FaceGeometrySnapshot) { listener?.invoke(snapshot) }
    }

    private class CountedProxy(val proxy: ImageProxy, val closeCount: AtomicInteger)

    private fun countedProxy(ts: Long): CountedProxy {
        val count = AtomicInteger(0)
        val info = Proxy.newProxyInstance(
            ImageInfo::class.java.classLoader,
            arrayOf(ImageInfo::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getTimestamp" -> ts
                "getRotationDegrees" -> 0
                else -> defaultReturn(method.returnType)
            }
        }
        val proxy = Proxy.newProxyInstance(
            ImageProxy::class.java.classLoader,
            arrayOf(ImageProxy::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "close" -> { count.incrementAndGet(); null }
                "getWidth" -> 640
                "getHeight" -> 480
                "getFormat" -> 35
                "getImageInfo" -> info
                "getCropRect" -> Rect(0, 0, 640, 480)
                else -> defaultReturn(method.returnType)
            }
        } as ImageProxy
        return CountedProxy(proxy, count)
    }

    private fun defaultReturn(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        else -> null
    }

    private fun submitWithProxy(session: CameraSession, generation: Long, front: Boolean): AnalysisFrame? {
        val p = session.provider as QueueingProvider
        val before = p.lastFrameCount
        val accepted = session.submitAnalysisFrame(
            imageProxy = null,
            timestampNs = 100_000_000L + generation * 100_000_000L,
            rotationDegrees = 270,
            isFrontCamera = front,
            sensorTimestampNs = 100_000_000L + generation * 100_000_000L,
            arrivalElapsedRealtimeNs = 100_000_000L + generation * 100_000_000L,
            cameraGeneration = generation
        )
        return if (accepted && p.lastFrameCount > before) p.lastFrame else null
    }

    private fun rotationMatrixAboutCenter(degrees: Float): FloatArray {
        val m = FloatArray(16)
        GlMatrix.setIdentityM(m, 0)
        GlMatrix.translateM(m, 0, 0.5f, 0.5f, 0f)
        GlMatrix.rotateM(m, 0, degrees, 0f, 0f, 1f)
        GlMatrix.translateM(m, 0, -0.5f, -0.5f, 0f)
        return m
    }

    private fun scalerCropWithDefaults() = Rect(100, 100, 3100, 2300)

    private fun snapshotAccepted(cameraGeneration: Long, front: Boolean): FaceGeometrySnapshot =
        FaceGeometrySnapshot.create(
            timestampNs = 200_000_000L,
            imageWidth = 1080,
            imageHeight = 1920,
            rotationDegrees = 0,
            isFrontCamera = front,
            isTracking = true,
            landmarks = FloatArray(478 * 3) { 0.5f },
            rawPoseMatrix = floatArrayOf(
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, -0.5f, 1f
            ),
            blendshapes = mapOf("mouthOpen" to 0.4f),
            projectionParams = ProjectionParams(
                fovYDeg = 68f, fovXDeg = 42f, cropAspectRatio = 9f / 16f,
                isCalibratedFromIntrinsics = true
            ),
            cameraGeneration = cameraGeneration
        )

    private fun apply2d(m: FloatArray, u: Float, v: Float): FloatArray {
        val x = m[0] * u + m[4] * v + m[12]
        val y = m[1] * u + m[5] * v + m[13]
        val w = m[3] * u + m[7] * v + m[15]
        return if (abs(w) > 1e-6f) floatArrayOf(x / w, y / w) else floatArrayOf(x, y)
    }

    private fun canonicalSnapshot(
        imageWidth: Int,
        imageHeight: Int,
        aspect: Float,
        fovYDeg: Float,
        tx: Float,
        ty: Float,
        tz: Float,
        yawDeg: Float,
        isFrontCamera: Boolean,
        timestampNs: Long
    ): FaceGeometrySnapshot {
        val pose = FloatArray(16)
        GlMatrix.setIdentityM(pose, 0)
        if (yawDeg != 0f) GlMatrix.rotateM(pose, 0, yawDeg, 0f, 1f, 0f)
        pose[12] = tx; pose[13] = ty; pose[14] = tz
        val fw = 0.14f
        val f = FacePoseAdapter.focalFactorFromFovY(fovYDeg)
        val absZ = -tz
        val wCam = 2.0f * absZ * aspect / f
        val hCam = 2.0f * absZ / f
        val uvs = UvRegistry.CANONICAL_UVS
        val landmarks = FloatArray(UvRegistry.VERTEX_COUNT * 3)
        for (i in 0 until UvRegistry.VERTEX_COUNT) {
            val u = uvs[i * 2]; val v = uvs[i * 2 + 1]
            val lx = (u - 0.5f) * fw
            val ly = (0.5f - v) * (fw * 1.25f)
            val cx = pose[0] * lx + pose[4] * ly + tx
            val cy = pose[1] * lx + pose[5] * ly + ty
            val cz = pose[2] * lx + pose[6] * ly + tz
            landmarks[i * 3] = 0.5f + cx / wCam
            landmarks[i * 3 + 1] = 0.5f - cy / hCam
            landmarks[i * 3 + 2] = (-absZ - cz) / wCam
        }
        return FaceGeometrySnapshot.create(
            timestampNs = timestampNs,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            rotationDegrees = 0,
            isFrontCamera = isFrontCamera,
            isTracking = true,
            landmarks = landmarks,
            rawPoseMatrix = pose,
            blendshapes = emptyMap(),
            projectionParams = ProjectionParams(
                fovYDeg = fovYDeg,
                fovXDeg = Math.toDegrees(2.0 * kotlin.math.atan(kotlin.math.tan(Math.toRadians(fovYDeg * 0.5)) * aspect)).toFloat(),
                cropAspectRatio = aspect,
                isCalibratedFromIntrinsics = true
            )
        )
    }
}