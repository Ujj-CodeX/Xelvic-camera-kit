package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.media.ExifInterface
import android.opengl.Matrix as GlMatrix
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capture.CameraInputSurface
import com.example.engine.capture.CameraViewportGeometry
import com.example.engine.capture.NormalizedCropRect
import com.example.engine.capture.SurfaceTextureCameraInputSurface
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.UvRegistry
import com.example.engine.render.XelvicGlSurfaceView
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.ProjectionParams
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
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Focused regression matrix for XACA A07 (Unified Camera Geometry Ownership):
 * - Front & rear cameras across all four rotations (0/90/180/270);
 * - Asymmetric CameraX cropRects and off-centre face coordinates;
 * - Non-9:16 viewports (1:1, 4:3, 3:4, 20:9, 16:9 landscape);
 * - CameraX hasCameraTransform + isMirroring HAL matrix parity (no double mirror / double rotation);
 * - Still-capture JPEG EXIF + cropRect + pre-rotation reconciliation (no double crop / double rotation);
 * - Pixel-level preview/analysis/still parity and video recording geometry pin.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5A07UnifiedCameraGeometryUnitTest {

    @Test
    fun frontAndRearAllFourRotationsAsymmetricCropAndNon9x16ViewportsAgreeBetweenOesAndAnalysis() {
        val rawW = 1600
        val rawH = 1200
        val crops = listOf(
            NormalizedCropRect.FULL,
            NormalizedCropRect(left = 0.08f, top = 0.14f, width = 0.62f, height = 0.58f)
        )
        val viewports = listOf(
            1000 to 1000, // 1:1 square
            1200 to 900,  // 4:3 landscape
            900 to 1200,  // 3:4 portrait
            1080 to 2400, // 20:9 tall phone
            1920 to 1080  // 16:9 landscape
        )
        val offCentreLandmarks = listOf(
            0.22f to 0.31f,
            0.73f to 0.64f,
            0.35f to 0.78f,
            0.50f to 0.50f
        )

        for (front in listOf(true, false)) {
            for (rot in listOf(0, 90, 180, 270)) {
                for (crop in crops) {
                    for ((vw, vh) in viewports) {
                        val geom = CameraViewportGeometry(
                            sourceWidth = rawW,
                            sourceHeight = rawH,
                            viewportWidth = vw,
                            viewportHeight = vh,
                            rotationDegrees = rot,
                            targetRotationDegrees = 0,
                            hasCameraTransform = false,
                            mirrorH = front,
                            mirrorV = false,
                            sourceTransformMirroredH = false,
                            cropCenter = true,
                            cropRect = crop
                        )
                        val oesMatrix = CameraInputSurface.computeSingleOwnerInputMatrix(geom.toInputOptions())
                        val analysisMatrix = geom.computeAnalysisImageToViewTransform()

                        for ((lu, lv) in offCentreLandmarks) {
                            // Map upright-crop landmark (lu, lv) -> viewport (vx, vy) via analysis transform
                            val vx = analysisMatrix[0] * lu + analysisMatrix[1] * lv + analysisMatrix[2]
                            val vy = analysisMatrix[3] * lu + analysisMatrix[4] * lv + analysisMatrix[5]

                            // Sample OES input matrix at (vx, vy) -> raw buffer UV (bx, by)
                            val sampledRaw = apply2d(oesMatrix, vx, vy)

                            // Compute analytical raw buffer UV for upright-crop (lu, lv) under CW rot + cropRect
                            val rotatedInCrop = rotateUprightToRawCrop(lu, lv, rot)
                            val expectedRawX = crop.left + crop.width * rotatedInCrop[0]
                            val expectedRawY = crop.top + crop.height * rotatedInCrop[1]

                            assertEquals(
                                "OES vs Analysis X mismatch front=$front rot=$rot crop=$crop view=${vw}x${vh} lm=($lu,$lv)",
                                expectedRawX, sampledRaw[0], 1e-3f
                            )
                            assertEquals(
                                "OES vs Analysis Y mismatch front=$front rot=$rot crop=$crop view=${vw}x${vh} lm=($lu,$lv)",
                                expectedRawY, sampledRaw[1], 1e-3f
                            )

                            // Every visible viewport corner must stay inside cropRect
                            if (vx in 0f..1f && vy in 0f..1f) {
                                assertTrue(
                                    "Sampled X outside cropRect: ${sampledRaw[0]} not in [${crop.left}, ${crop.right}]",
                                    sampledRaw[0] in (crop.left - 1e-3f)..(crop.right + 1e-3f)
                                )
                                assertTrue(
                                    "Sampled Y outside cropRect: ${sampledRaw[1]} not in [${crop.top}, ${crop.bottom}]",
                                    sampledRaw[1] in (crop.top - 1e-3f)..(crop.bottom + 1e-3f)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun halCameraTransformAndIsMirroringPreventDoubleMirrorAndSwapDimensionsAcrossAllDisplayRotations() {
        // Real Camera2 HAL on portrait phone: landscape 4000x3000 sensor, 90-deg SurfaceTexture transform.
        // For front camera, HAL ALREADY mirrors horizontally (TransformationInfo.isMirroring() == true).
        val rawHalRear90 = androidHalSurfaceTextureMatrix(sensorRotationDeg = 90, halMirroredH = false)
        val rawHalFront270 = androidHalSurfaceTextureMatrix(sensorRotationDeg = 270, halMirroredH = true)

        // Portrait (targetRotation=0) vs Landscape (targetRotation=90, 270) vs Upside-down (180)
        val displayCases = listOf(
            Triple(0, 1080, 2400),   // 20:9 portrait -> swaps 4000x3000 to 3000x4000
            Triple(90, 2400, 1080),  // 20:9 landscape -> net unswapped 4000x3000
            Triple(180, 1080, 2400), // upside-down portrait -> swaps to 3000x4000
            Triple(270, 2400, 1080)  // reverse landscape -> net unswapped 4000x3000
        )

        for ((targetRot, vw, vh) in displayCases) {
            val frontGeom = CameraViewportGeometry(
                sourceWidth = 4000,
                sourceHeight = 3000,
                viewportWidth = vw,
                viewportHeight = vh,
                rotationDegrees = (270 + targetRot) % 360,
                targetRotationDegrees = targetRot,
                hasCameraTransform = true,
                mirrorH = true,
                sourceTransformMirroredH = true, // HAL already mirrored!
                cropCenter = true,
                cropRect = NormalizedCropRect(0.05f, 0.1f, 0.8f, 0.7f)
            )
            val rearGeom = frontGeom.copy(
                rotationDegrees = (90 - targetRot + 360) % 360,
                mirrorH = false,
                sourceTransformMirroredH = false
            )

            // Verify oriented crop dims match CameraX getRotatedViewportSize():
            val (fw, fh) = frontGeom.orientedCropDimensions(rawHalFront270)
            val (rw, rh) = rearGeom.orientedCropDimensions(rawHalRear90)
            if (targetRot == 0 || targetRot == 180) {
                assertEquals(3000f * 0.7f, fw, 1e-2f)
                assertEquals(4000f * 0.8f, fh, 1e-2f)
                assertEquals(3000f * 0.7f, rw, 1e-2f)
                assertEquals(4000f * 0.8f, rh, 1e-2f)
            } else {
                assertEquals(4000f * 0.8f, fw, 1e-2f)
                assertEquals(3000f * 0.7f, fh, 1e-2f)
                assertEquals(4000f * 0.8f, rw, 1e-2f)
                assertEquals(3000f * 0.7f, rh, 1e-2f)
            }

            val frontMat = frontGeom.computeOesInputMatrix(rawHalFront270)
            val rearMat = rearGeom.computeOesInputMatrix(rawHalRear90)

            // Determinant sign check:
            // Rear camera has Y-flip only -> det2x2 < 0 (unmirrored).
            // Front camera has Y-flip + ONE horizontal mirror (from HAL, NOT doubled!) -> det2x2 > 0!
            val rearDet = rearMat[0] * rearMat[5] - rearMat[1] * rearMat[4]
            val frontDet = frontMat[0] * frontMat[5] - frontMat[1] * frontMat[4]
            assertTrue("Rear camera targetRot=$targetRot must stay unmirrored (det<0), was $rearDet", rearDet < 0f)
            assertTrue("Front camera targetRot=$targetRot must be mirrored ONCE (det>0), was $frontDet", frontDet > 0f)
        }
    }

    @Test
    fun hasCameraTransformWithNonFullCropMapsCropOnRawBufferAxes() {
        // Real device scenario: CameraX ViewPort supplies a non-full raw cropRect (e.g. 20:9
        // viewport from a 16:9 camera) while the HAL camera transform is baked into the raw
        // SurfaceTexture matrix. The crop must be applied in raw buffer coordinates so the
        // sampled region keeps the viewport aspect instead of stretching across the wrong axis.
        val rawW = 1920
        val rawH = 1080
        val crop = NormalizedCropRect(left = 0f, top = 0.1f, width = 1f, height = 0.8f)
        val vw = 1080
        val vh = 2400
        for ((sensorRot, halMirrored, front) in listOf(
            Triple(90, false, false),
            Triple(270, true, true)
        )) {
            val rawSt = androidHalSurfaceTextureMatrix(sensorRot, halMirrored)
            val geom = CameraViewportGeometry(
                sourceWidth = rawW,
                sourceHeight = rawH,
                viewportWidth = vw,
                viewportHeight = vh,
                rotationDegrees = (sensorRot + 0) % 360,
                targetRotationDegrees = 0,
                hasCameraTransform = true,
                mirrorH = front,
                mirrorV = false,
                sourceTransformMirroredH = halMirrored,
                cropCenter = true,
                cropRect = crop
            )
            val m = geom.computeOesInputMatrix(rawSt)
            val p00 = apply2d(m, 0f, 0f)
            val p10 = apply2d(m, 1f, 0f)
            val p01 = apply2d(m, 0f, 1f)
            val p11 = apply2d(m, 1f, 1f)
            val xs = listOf(p00[0], p10[0], p01[0], p11[0])
            val ys = listOf(p00[1], p10[1], p01[1], p11[1])
            assertEquals("crop X must span full raw width sensor=$sensorRot", 0f, xs.min(), 1e-3f)
            assertEquals("crop X must span full raw width sensor=$sensorRot", 1f, xs.max(), 1e-3f)
            assertEquals("crop Y must span cropped raw height sensor=$sensorRot", 0.1f, ys.min(), 1e-3f)
            assertEquals("crop Y must span cropped raw height sensor=$sensorRot", 0.9f, ys.max(), 1e-3f)
        }
    }

    @Test
    fun stillCaptureReconciliationEliminatesDoubleRotationDoubleCropAndDoubleMirror() {
        val asymmetricCrop = Rect(400, 600, 2400, 1800) // on 4000x3000: left=0.1, top=0.2, w=0.5, h=0.4

        // 1. Standard unrotated JPEG (4000x3000) with BOTH imageInfo.rotation=90 AND EXIF ROTATE_90:
        //    must rotate 90 ONCE (never 180!) and preserve asymmetric cropRect.
        val std = CameraViewportGeometry.reconcileStillCaptureGeometry(
            decodedWidth = 4000,
            decodedHeight = 3000,
            proxyWidth = 4000,
            proxyHeight = 3000,
            proxyCropRect = asymmetricCrop,
            imageInfoRotationDegrees = 90,
            exifOrientation = ExifInterface.ORIENTATION_ROTATE_90,
            isFrontCamera = true,
            targetAspectRatio = 9f / 16f
        )
        assertEquals(90, std.effectiveRotationDegrees)
        assertFalse(std.jpegWasPreRotated)
        assertFalse(std.jpegWasPreCropped)
        assertEquals(0.1f, std.bufferCropRect.left, 1e-4f)
        assertEquals(0.2f, std.bufferCropRect.top, 1e-4f)
        assertEquals(0.5f, std.bufferCropRect.width, 1e-4f)
        assertEquals(0.4f, std.bufferCropRect.height, 1e-4f)

        // 2. HAL pre-rotated JPEG (3000x4000) while proxy reports 4000x3000 + rotation=90 + EXIF NORMAL:
        //    must NOT double-rotate (effectiveRotation=0) and must rotate cropRect into upright space!
        val preRot = CameraViewportGeometry.reconcileStillCaptureGeometry(
            decodedWidth = 3000,
            decodedHeight = 4000,
            proxyWidth = 4000,
            proxyHeight = 3000,
            proxyCropRect = asymmetricCrop,
            imageInfoRotationDegrees = 90,
            exifOrientation = ExifInterface.ORIENTATION_NORMAL,
            isFrontCamera = false,
            targetAspectRatio = 3f / 4f
        )
        assertEquals(0, preRot.effectiveRotationDegrees)
        assertTrue(preRot.jpegWasPreRotated)
        assertFalse(preRot.jpegWasPreCropped)
        // Rotate (0.1, 0.2, 0.5, 0.4) 90 deg CW -> left = 1 - (0.2+0.4) = 0.4, top = 0.1, w = 0.4, h = 0.5
        assertEquals(0.4f, preRot.bufferCropRect.left, 1e-4f)
        assertEquals(0.1f, preRot.bufferCropRect.top, 1e-4f)
        assertEquals(0.4f, preRot.bufferCropRect.width, 1e-4f)
        assertEquals(0.5f, preRot.bufferCropRect.height, 1e-4f)

        // 3. HAL pre-cropped JPEG (2000x1200 matching asymmetricCrop) -> MUST NOT double-crop!
        val preCrop = CameraViewportGeometry.reconcileStillCaptureGeometry(
            decodedWidth = 2000,
            decodedHeight = 1200,
            proxyWidth = 4000,
            proxyHeight = 3000,
            proxyCropRect = asymmetricCrop,
            imageInfoRotationDegrees = 270,
            exifOrientation = ExifInterface.ORIENTATION_ROTATE_270,
            isFrontCamera = true,
            targetAspectRatio = 9f / 16f
        )
        assertEquals(270, preCrop.effectiveRotationDegrees)
        assertTrue(preCrop.jpegWasPreCropped)
        assertTrue(preCrop.bufferCropRect.isFullFrame)

        // 4. HAL pre-rotated AND pre-cropped JPEG (1200x2000) -> ZERO double rotation AND ZERO double crop!
        val preBoth = CameraViewportGeometry.reconcileStillCaptureGeometry(
            decodedWidth = 1200,
            decodedHeight = 2000,
            proxyWidth = 4000,
            proxyHeight = 3000,
            proxyCropRect = asymmetricCrop,
            imageInfoRotationDegrees = 90,
            exifOrientation = ExifInterface.ORIENTATION_NORMAL,
            isFrontCamera = true,
            targetAspectRatio = 9f / 16f
        )
        assertEquals(0, preBoth.effectiveRotationDegrees)
        assertTrue(preBoth.jpegWasPreRotated)
        assertTrue(preBoth.jpegWasPreCropped)
        assertTrue(preBoth.bufferCropRect.isFullFrame)

        // 5. imageInfo.rotation=0 with EXIF TRANSPOSE (90 deg + H-mirror): adopts rotation & mirror flag once!
        val exifOnly = CameraViewportGeometry.reconcileStillCaptureGeometry(
            decodedWidth = 4000,
            decodedHeight = 3000,
            proxyWidth = 4000,
            proxyHeight = 3000,
            proxyCropRect = null,
            imageInfoRotationDegrees = 0,
            exifOrientation = ExifInterface.ORIENTATION_TRANSPOSE,
            isFrontCamera = true,
            targetAspectRatio = 1f
        )
        assertEquals(90, exifOnly.effectiveRotationDegrees)
        assertTrue("EXIF mirror must be surfaced to prevent double-mirror", exifOnly.effectiveSourceAlreadyMirrored)
    }

    @Test
    fun stillPipelinePixelAndOffCentreFaceParityAcrossRotationsFrontRearAsymmetricCropAndNon9x16() {
        val assetsRoot = listOf(
            File("src/main/assets"), File("app/src/main/assets"), File("../app/src/main/assets")
        ).firstOrNull { it.exists() } ?: error("assets root not found")
        val dir = File(assetsRoot, "filters/ref_sticker_2d")
        val effect = Compiler.compile(JSONObject(File(dir, "manifest.json").readText()), dir)

        // Asymmetric crop inside a 400x300 raw sensor buffer:
        // pixel rect [40..320) x [30..240) => 280x210 (left=0.1, top=0.1, w=0.7, h=0.7)
        val rawW = 400
        val rawH = 300
        val asymCrop = NormalizedCropRect(left = 0.1f, top = 0.1f, width = 0.7f, height = 0.7f)
        val cropPx = asymCrop.toPixelRect(rawW, rawH)

        // Off-centre upright-crop normalized point (lu, lv) = (0.30, 0.35)
        val lu = 0.30f
        val lv = 0.35f

        val viewportAspects = listOf(
            1f,         // 1:1 square
            3f / 4f,    // 3:4 portrait
            1080f / 2400f // 20:9 tall
        )

        val pipeline = StillPipeline(faceProvider = null)
        try {
            for (front in listOf(true, false)) {
                for (rot in listOf(0, 90, 180, 270)) {
                    // Place a bright red 5x5 marker at the raw buffer coordinate corresponding to
                    // upright-crop (lu, lv) inside asymCrop!
                    val rawBmp = Bitmap.createBitmap(rawW, rawH, Bitmap.Config.ARGB_8888)
                    rawBmp.eraseColor(Color.rgb(20, 25, 35))
                    val rawInCrop = rotateUprightToRawCrop(lu, lv, rot)
                    val mx = (cropPx.left + rawInCrop[0] * cropPx.width()).roundToInt().coerceIn(2, rawW - 3)
                    val my = (cropPx.top + rawInCrop[1] * cropPx.height()).roundToInt().coerceIn(2, rawH - 3)
                    for (dy in -2..2) {
                        for (dx in -2..2) {
                            rawBmp.setPixel(mx + dx, my + dy, Color.rgb(255, 0, 0))
                        }
                    }

                    for (targetAspect in viewportAspects) {
                        val result = pipeline.processStillPhoto(
                            rawCaptureBitmap = rawBmp,
                            effect = null, // verify pure base-photo pixel geometry first
                            isFrontCamera = front,
                            rotationDegrees = rot,
                            targetAspectRatio = targetAspect,
                            sourceCropRect = asymCrop,
                            forceCpuFallback = true
                        )

                        val outBmp = result.bitmap
                        val outAspect = outBmp.width.toFloat() / outBmp.height.toFloat()
                        assertEquals("Output aspect mismatch front=$front rot=$rot target=$targetAspect", targetAspect, outAspect, 0.03f)

                        // Compute where CameraViewportGeometry predicts upright-crop (lu, lv) lands in view!
                        val viewW = 1000
                        val viewH = (1000f / targetAspect).roundToInt().coerceAtLeast(1)
                        val analysisGeom = CameraViewportGeometry.forAnalysisFrame(
                            bufferWidth = rawW,
                            bufferHeight = rawH,
                            cropRect = cropPx,
                            rotationDegrees = rot,
                            viewportWidth = viewW,
                            viewportHeight = viewH,
                            isFrontCamera = front
                        )
                        val imgToView = analysisGeom.computeAnalysisImageToViewTransform()
                        val expectedVx = imgToView[0] * lu + imgToView[1] * lv + imgToView[2]
                        val expectedVy = imgToView[3] * lu + imgToView[4] * lv + imgToView[5]

                        if (expectedVx in 0.05f..0.95f && expectedVy in 0.05f..0.95f) {
                            val px = (expectedVx * outBmp.width).roundToInt().coerceIn(0, outBmp.width - 1)
                            val py = (expectedVy * outBmp.height).roundToInt().coerceIn(0, outBmp.height - 1)
                            // Check a tiny 3x3 neighborhood around (px, py) for our bright red marker
                            var foundRed = false
                            for (oy in -2..2) {
                                for (ox in -2..2) {
                                    val sx = (px + ox).coerceIn(0, outBmp.width - 1)
                                    val sy = (py + oy).coerceIn(0, outBmp.height - 1)
                                    val c = outBmp.getPixel(sx, sy)
                                    if (Color.red(c) > 200 && Color.green(c) < 50 && Color.blue(c) < 50) {
                                        foundRed = true
                                    }
                                }
                            }
                            assertTrue(
                                "Marker missing at expected ($px,$py) in ${outBmp.width}x${outBmp.height} " +
                                    "for front=$front rot=$rot targetAspect=$targetAspect (raw marker=$mx,$my)",
                                foundRed
                            )
                        }
                    }

                    // Also verify off-centre face 2D/3D alignment with an active filter under asymmetric crop & 3:4 viewport
                    val filteredResult = pipeline.processStillPhoto(
                        rawCaptureBitmap = rawBmp,
                        effect = effect,
                        isFrontCamera = front,
                        rotationDegrees = rot,
                        targetAspectRatio = 3f / 4f,
                        sourceCropRect = asymCrop,
                        forceCpuFallback = true,
                        stillInferenceOverride = { infBmp, _, isFront, ts ->
                            offCentreFaceSnapshot(infBmp.width, infBmp.height, 3f / 4f, 64f, 0.08f, -0.05f, -0.45f, isFront, ts)
                        }
                    )
                    assertTrue("Off-centre face detected front=$front rot=$rot", filteredResult.faceDetected)
                    val state = filteredResult.freshFaceState
                    val landmarks = state.landmarks!!
                    val nose = 1
                    val mapped2d = FacePoseAdapter.mapLandmarkToViewWithPoseDelta(
                        u = landmarks[nose * 3], v = landmarks[nose * 3 + 1], z = landmarks[nose * 3 + 2],
                        faceState = state,
                        viewWidth = filteredResult.bitmap.width.toFloat(),
                        viewHeight = filteredResult.bitmap.height.toFloat()
                    )
                    val cam = FloatArray(3)
                    val outAspect = filteredResult.bitmap.width.toFloat() / filteredResult.bitmap.height.toFloat()
                    assertTrue(FacePoseAdapter.unprojectLandmarkToCameraSpace(state, nose, outAspect, outCam = cam))
                    val proj = FacePoseAdapter.createCameraProjection(
                        fovYDeg = state.projectionParams.visibleViewFovYDeg(outAspect),
                        aspectRatio = outAspect,
                        near = state.projectionParams.near,
                        far = state.projectionParams.far,
                        frontFacing = state.isFrontCamera
                    )
                    val clipX = proj[0] * cam[0] + proj[4] * cam[1] + proj[8] * cam[2] + proj[12]
                    val clipY = proj[1] * cam[0] + proj[5] * cam[1] + proj[9] * cam[2] + proj[13]
                    val clipW = proj[3] * cam[0] + proj[7] * cam[1] + proj[11] * cam[2] + proj[15]
                    val screenX = (clipX / clipW + 1f) * 0.5f * filteredResult.bitmap.width
                    val screenY = (1f - clipY / clipW) * 0.5f * filteredResult.bitmap.height
                    assertEquals("Off-centre 2D/3D X parity front=$front rot=$rot", screenX, mapped2d[0], 6f)
                    assertEquals("Off-centre 2D/3D Y parity front=$front rot=$rot", screenY, mapped2d[1], 6f)
                }
            }
        } finally {
            pipeline.release()
        }
    }

    @Test
    fun videoRecordingSessionPinCapturesUnifiedCameraViewportGeometry() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = XelvicGlSurfaceView(context)
        val inputSurface = SurfaceTextureCameraInputSurface(
            initialOptions = CameraInputSurface.InputOptions(
                cropCenter = true,
                mirrorH = true,
                rotationDegrees = 270,
                sourceWidth = 1920,
                sourceHeight = 1080,
                viewportWidth = 1080,
                viewportHeight = 2400,
                hasCameraTransform = true,
                targetRotationDegrees = 0,
                cropLeft = 0.05f,
                cropTop = 0.10f,
                cropWidth = 0.85f,
                cropHeight = 0.80f,
                sourceTransformMirroredH = true
            )
        )
        view.bindCameraInputSurface(inputSurface)
        view.onSurfaceChanged(null, 1080, 2400)
        inputSurface.updateOptions(inputSurface.options.copy(viewportWidth = 1080, viewportHeight = 2400))

        val pin = view.beginRecordingSession()
        assertNotNull("Recording pin must be created", pin)
        val pinnedGeom = pin!!.cameraGeometry?.viewportGeometry
        assertNotNull("Recording pin must freeze unified CameraViewportGeometry", pinnedGeom)
        assertEquals(1920, pinnedGeom!!.sourceWidth)
        assertEquals(1080, pinnedGeom.sourceHeight)
        assertEquals(1080, pinnedGeom.viewportWidth)
        assertEquals(2400, pinnedGeom.viewportHeight)
        assertTrue(pinnedGeom.hasCameraTransform)
        assertTrue(pinnedGeom.sourceTransformMirroredH)
        assertEquals(0.05f, pinnedGeom.cropRect.left, 1e-4f)
        assertEquals(0.85f, pinnedGeom.cropRect.width, 1e-4f)

        view.abortStartingRecordingSession()
        inputSurface.release()
    }

    // ---- Helpers --------------------------------------------------------------------------------

    /**
     * Inverse of rotating a raw buffer clockwise by `rotDegrees` (0/90/180/270):
     * maps an upright-crop normalized coordinate `(lu, lv)` back to raw-crop normalized `(rx, ry)`.
     */
    private fun rotateUprightToRawCrop(lu: Float, lv: Float, rotDegrees: Int): FloatArray =
        when (CameraViewportGeometry.normalizeRotationDegrees(rotDegrees)) {
            90 -> floatArrayOf(lv, 1f - lu)
            180 -> floatArrayOf(1f - lu, 1f - lv)
            270 -> floatArrayOf(1f - lv, lu)
            else -> floatArrayOf(lu, lv)
        }

    /**
     * Models a realistic Android Camera2 `SurfaceTexture.getTransformMatrix` (Y-flip + sensor
     * rotation + optional HAL front-camera horizontal mirror).
     */
    private fun androidHalSurfaceTextureMatrix(sensorRotationDeg: Int, halMirroredH: Boolean): FloatArray {
        val m = FloatArray(16)
        GlMatrix.setIdentityM(m, 0)
        GlMatrix.translateM(m, 0, 0.5f, 0.5f, 0f)
        GlMatrix.rotateM(m, 0, sensorRotationDeg.toFloat(), 0f, 0f, 1f)
        GlMatrix.scaleM(m, 0, if (halMirroredH) -1f else 1f, -1f, 1f)
        GlMatrix.translateM(m, 0, -0.5f, -0.5f, 0f)
        return m
    }

    private fun apply2d(m: FloatArray, u: Float, v: Float): FloatArray {
        val x = m[0] * u + m[4] * v + m[12]
        val y = m[1] * u + m[5] * v + m[13]
        val w = m[3] * u + m[7] * v + m[15]
        return if (abs(w) > 1e-6f) floatArrayOf(x / w, y / w) else floatArrayOf(x, y)
    }

    private fun offCentreFaceSnapshot(
        imageWidth: Int,
        imageHeight: Int,
        aspect: Float,
        fovYDeg: Float,
        tx: Float,
        ty: Float,
        tz: Float,
        isFrontCamera: Boolean,
        timestampNs: Long
    ): FaceGeometrySnapshot {
        val pose = FloatArray(16)
        GlMatrix.setIdentityM(pose, 0)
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
            val cx = lx + tx
            val cy = ly + ty
            val cz = tz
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
                fovXDeg = Math.toDegrees(2.0 * atan(tan(Math.toRadians(fovYDeg * 0.5)) * aspect)).toFloat(),
                cropAspectRatio = aspect,
                isCalibratedFromIntrinsics = true
            )
        )
    }
}
