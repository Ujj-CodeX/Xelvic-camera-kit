package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.Matrix
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.pkg.UvRegistry
import com.example.engine.scene.AnchorResolver
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.CompiledNode
import com.example.engine.scene.PropertySlots
import com.example.engine.scene.SceneEvaluator
import com.example.engine.scene.SignalBus
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState
import com.example.engine.signal.ProjectionParams
import com.example.engine.signal.SignalPipeline
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
 * BUG-06 still-capture displacement regression suite.
 *
 * Traces the fresh still path (`MediaPipeFaceGeometryProvider` -> `StillPipeline` -> `FaceState` ->
 * `AnchorResolver` -> `OffscreenRenderer`) with deterministic synthetic snapshots and verifies:
 * projection params reach `FaceState`; crop/FOV, face width and mirroring stay consistent with the
 * live `SignalPipeline` convention; off-centre faces and ±40° yaw agree between the 2D landmark
 * transform and the 3D projection; and the photo evaluator owns an isolated anchor resolver.
 *
 * Headless only — this proves coordinate/contract parity, not hardware visual acceptance.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Bug06StillCaptureParityUnitTest {

    private lateinit var assetsRoot: File

    @Test
    fun nonNineBySixteenPhotoKeepsSnapshotProjectionAndFaceWidth() {
        val aspect = 4f / 3f
        val fovY = 68f
        val result = renderStill(
            rawWidth = 1200, rawHeight = 900,
            targetAspect = aspect,
            isFrontCamera = true,
            snapshot = { infW, infH, front, ts ->
                canonicalSnapshot(
                    imageWidth = infW, imageHeight = infH,
                    aspect = aspect, fovYDeg = fovY,
                    tx = 0.12f, ty = -0.05f, tz = -0.42f,
                    yawDeg = 0f, isFrontCamera = front, timestampNs = ts
                )
            }
        )

        val state = result.freshFaceState
        assertNotEquals(
            "the snapshot projection parameters must not be dropped to DEFAULT",
            ProjectionParams.DEFAULT,
            state.projectionParams
        )
        assertEquals("analysis-crop FOV must survive the photo state", fovY, state.projectionParams.fovYDeg, 1e-4f)
        assertEquals("analysis-crop aspect must survive", aspect, state.projectionParams.cropAspectRatio, 1e-3f)
        assertEquals(
            "a 4:3 photo view must not be re-cropped by a stale 9:16 default",
            fovY,
            state.projectionParams.visibleViewFovYDeg(
                result.bitmap.width.toFloat() / result.bitmap.height.toFloat()
            ),
            1e-3f
        )

        val expectedFw = FacePoseAdapter.computeFaceWidth(
            state.landmarks,
            state.poseMatrix,
            imageAspectRatio = aspect,
            fovYCropDeg = fovY
        )
        assertEquals("face width must use the analysis crop's FOV/aspect", expectedFw, state.faceWidth, 1e-5f)
    }

    @Test
    fun offCentreFrontFaceAgreesBetweenLandmarkTransformAndProjection() {
        val aspect = 4f / 3f
        val result = renderStill(
            rawWidth = 1200, rawHeight = 900,
            targetAspect = aspect,
            isFrontCamera = true,
            snapshot = { infW, infH, front, ts ->
                canonicalSnapshot(
                    imageWidth = infW, imageHeight = infH,
                    aspect = aspect, fovYDeg = 68f,
                    tx = 0.12f, ty = 0.05f, tz = -0.42f,
                    yawDeg = 0f, isFrontCamera = front, timestampNs = ts
                )
            }
        )
        val state = result.freshFaceState
        val w = result.bitmap.width.toFloat()
        val h = result.bitmap.height.toFloat()

        val nose = 1
        val landmarks = state.landmarks!!
        val mapped2d = FacePoseAdapter.mapLandmarkToViewWithPoseDelta(
            u = landmarks[nose * 3],
            v = landmarks[nose * 3 + 1],
            z = landmarks[nose * 3 + 2],
            faceState = state,
            viewWidth = w,
            viewHeight = h
        )
        val cam = FloatArray(3)
        assertTrue(
            FacePoseAdapter.unprojectLandmarkToCameraSpace(
                faceState = state, landmarkId = nose, viewportAspect = aspect, outCam = cam
            )
        )
        val projection = FacePoseAdapter.createCameraProjection(
            fovYDeg = state.projectionParams.visibleViewFovYDeg(aspect),
            aspectRatio = aspect,
            near = state.projectionParams.near,
            far = state.projectionParams.far,
            frontFacing = state.isFrontCamera
        )
        val mapped3d = projectCameraPoint(projection, cam, w, h)

        assertEquals(
            "2D landmark transform and 3D unprojection must agree on X",
            mapped3d[0], mapped2d[0], w * 0.01f
        )
        assertEquals(
            "2D landmark transform and 3D unprojection must agree on Y",
            mapped3d[1], mapped2d[1], h * 0.01f
        )
        // Camera-space +X is mirrored to screen-left for a front camera.
        assertTrue("front camera must place the face on the mirrored side", mapped2d[0] < w * 0.5f)
    }

    @Test
    fun yawPlusMinusFortyMatchesTheLiveSignalPipelineConvention() {
        val aspect = 4f / 3f
        for (yaw in listOf(-40f, 40f)) {
            val result = renderStill(
                rawWidth = 1200, rawHeight = 900,
                targetAspect = aspect,
                isFrontCamera = true,
                snapshot = { infW, infH, front, ts ->
                    canonicalSnapshot(
                        imageWidth = infW, imageHeight = infH,
                        aspect = aspect, fovYDeg = 68f,
                        tx = -0.08f, ty = 0.03f, tz = -0.42f,
                        yawDeg = yaw, isFrontCamera = front, timestampNs = ts
                    )
                }
            )
            val state = result.freshFaceState
            val snapshot = canonicalSnapshot(
                imageWidth = 1024, imageHeight = 768,
                aspect = aspect, fovYDeg = 68f,
                tx = -0.08f, ty = 0.03f, tz = -0.42f,
                yawDeg = yaw, isFrontCamera = true, timestampNs = 123_000_000L
            )
            val live = SignalPipeline().processSnapshot(snapshot)

            assertEquals("yaw=$yaw: face width must match the live convention", live.faceWidth, state.faceWidth, 1e-4f)
            assertEquals(
                "yaw=$yaw: analysis-crop aspect must match the live convention",
                live.projectionParams.cropAspectRatio,
                state.projectionParams.cropAspectRatio,
                1e-5f
            )
            assertEquals(
                "yaw=$yaw: analysis-crop FOV must match the live convention",
                live.projectionParams.fovYDeg,
                state.projectionParams.fovYDeg,
                1e-5f
            )
            assertEquals(
                "yaw=$yaw: pose X must match the fresh inference",
                live.poseMatrix[12],
                state.poseMatrix[12],
                1e-4f
            )
            assertEquals(
                "yaw=$yaw: pose Z must match the fresh inference",
                live.poseMatrix[14],
                state.poseMatrix[14],
                1e-4f
            )

            // The rigid eyewear anchor must resolve and project finitely at the yaw extreme.
            val anchor = FloatArray(3)
            AnchorResolver().resolveAnchor("rigid_eyes_center", state, anchor)
            assertTrue("yaw=$yaw: rigid anchor must be finite", anchor.all { it.isFinite() })
            val cam = FacePoseAdapter.faceLocalToCamera(anchor[0], anchor[1], anchor[2], state.poseMatrix, state.faceWidth)
            val projection = FacePoseAdapter.createCameraProjection(
                fovYDeg = state.projectionParams.visibleViewFovYDeg(aspect),
                aspectRatio = aspect,
                near = state.projectionParams.near,
                far = state.projectionParams.far,
                frontFacing = state.isFrontCamera
            )
            val screen = projectCameraPoint(projection, cam, result.bitmap.width.toFloat(), result.bitmap.height.toFloat())
            assertTrue("yaw=$yaw: projected anchor X must be finite", screen[0].isFinite())
            assertTrue("yaw=$yaw: projected anchor must stay on-screen", screen[0] in 0f..result.bitmap.width.toFloat())
        }
    }

    @Test
    fun frontCameraMirrorIsSingleStageForThePhotoRuntime() {
        val front = renderStill(
            rawWidth = 800, rawHeight = 800, targetAspect = 1f, isFrontCamera = true,
            snapshot = { infW, infH, f, ts ->
                canonicalSnapshot(infW, infH, 1f, 60f, 0f, 0f, -0.45f, 0f, f, ts)
            }
        )
        val rear = renderStill(
            rawWidth = 800, rawHeight = 800, targetAspect = 1f, isFrontCamera = false,
            snapshot = { infW, infH, f, ts ->
                canonicalSnapshot(infW, infH, 1f, 60f, 0f, 0f, -0.45f, 0f, f, ts)
            }
        )
        val mapped = FloatArray(2)
        FacePoseAdapter.mapLandmarkToView(
            0.25f, 0.5f, front.freshFaceState.imageToViewTransform, true, 1f, 1f, mapped
        )
        assertEquals("front-camera landmark transform mirrors exactly once", 0.75f, mapped[0], 1e-4f)
        FacePoseAdapter.mapLandmarkToView(
            0.25f, 0.5f, rear.freshFaceState.imageToViewTransform, false, 1f, 1f, mapped
        )
        assertEquals("rear-camera landmark transform is unmirrored", 0.25f, mapped[0], 1e-4f)

        // The saved base photograph itself is mirrored once for the front camera.
        val raw = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        raw.eraseColor(Color.BLACK)
        for (y in 10 until 24) for (x in 10 until 24) raw.setPixel(x, y, Color.RED)
        val frontBase = StillPipeline().processStillPhoto(raw, effect = null, isFrontCamera = true, targetAspectRatio = 1f)
        val rearBase = StillPipeline().processStillPhoto(raw, effect = null, isFrontCamera = false, targetAspectRatio = 1f)
        assertTrue("front photo marker must be mirrored to the right", frontBase.bitmap.getPixel(185, 16) == Color.RED)
        assertTrue("rear photo marker must stay on the left", rearBase.bitmap.getPixel(16, 16) == Color.RED)
    }

    @Test
    fun photoEvaluationUsesAnIsolatedAnchorResolver() {
        val probeNode = CompiledNode(
            index = 0, id = "probe", parentIndex = -1, tags = emptyList(), type = "model",
            anchor = "totally_unknown_anchor", basePosition = floatArrayOf(0f, 0f, 0f),
            baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
            rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f,
            renderOrder = 0
        )
        val effect = CompiledEffect(
            packageId = "bug06_probe", packageName = "BUG-06 probe", schemaVersion = "xfilter/3",
            nodes = listOf(probeNode), materials = emptyMap(), assets = emptyMap(), lighting = null,
            signalBus = SignalBus(1, emptyList(), emptyMap()),
            behaviorRunner = BehaviorRunner(emptyList(), emptyList(), emptyList(), emptyList(), 1),
            anchorResolver = AnchorResolver(emptyMap()), propertySlots = PropertySlots(1)
        )
        effect.propertySlots.visible[0] = 1f
        effect.propertySlots.opacity[0] = 1f

        // Simulate the live preview resolving the unknown anchor on the shared resolver.
        val previewState = FaceState(
            isVisible = true, lifecycle = FaceLifecycle.State.TRACKING, fadeWeight = 1f,
            poseMatrix = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, -0.45f, 1f),
            faceWidth = 0.14f
        )
        SceneEvaluator().evaluate(effect, previewState, effect.propertySlots)
        assertEquals("precondition: preview recorded one unresolved anchor", 1L, effect.anchorResolver.unresolvedAnchorCount)

        val result = renderStill(
            rawWidth = 640, rawHeight = 640, targetAspect = 1f, isFrontCamera = true,
            effect = effect,
            snapshot = { infW, infH, f, ts ->
                canonicalSnapshot(infW, infH, 1f, 60f, 0f, 0f, -0.45f, 0f, f, ts)
            }
        )
        assertNotNull(result.freshFaceState)
        assertEquals(
            "the photo must not mutate the live preview's anchor resolver telemetry",
            1L,
            effect.anchorResolver.unresolvedAnchorCount
        )
    }

    @Test
    fun frontCameraMirrorsSpriteContentOnceInCpuFallback() {
        val dir = File(System.getProperty("java.io.tmpdir") ?: ".", "bug06_sprite_" + System.nanoTime())
        assertTrue(dir.mkdirs())
        try {
            val png = File(dir, "sprite.png")
            val img = java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            for (y in 0 until 64) for (x in 0 until 64) {
                img.setRGB(x, y, if (x < 32) 0xFFFF0000.toInt() else 0xFF0000FF.toInt())
            }
            javax.imageio.ImageIO.write(img, "png", png)

            val manifest = JSONObject(
                """
                {
                  "schema": "xfilter/3", "id": "bug06_sprite", "name": "BUG-06 sprite",
                  "assets": [ { "id": "art", "type": "image", "path": "sprite.png" } ],
                  "materials": { "mat": { "template": "unlit@1", "params": { "map": "art" }, "blend": "alpha" } },
                  "nodes": [ {
                    "id": "sticker", "type": "sprite", "material": "mat", "asset": "art",
                    "size": { "widthFW": 0.5, "heightFW": 0.5 },
                    "transform": { "position": [ 0.0, 0.0, 0.0 ], "rotationFollow": "full" }
                  } ]
                }
                """.trimIndent()
            )
            assertTrue(PackageValidator.validateManifest(manifest).isValid)
            val effect = Compiler.compile(manifest, dir)

            val front = renderStill(
                rawWidth = 512, rawHeight = 512, targetAspect = 1f, isFrontCamera = true,
                effect = effect,
                snapshot = { infW, infH, f, ts ->
                    canonicalSnapshot(infW, infH, 1f, 60f, 0f, 0f, -0.45f, 0f, f, ts)
                }
            )
            val rear = renderStill(
                rawWidth = 512, rawHeight = 512, targetAspect = 1f, isFrontCamera = false,
                effect = effect,
                snapshot = { infW, infH, f, ts ->
                    canonicalSnapshot(infW, infH, 1f, 60f, 0f, 0f, -0.45f, 0f, f, ts)
                }
            )
            assertTrue("sprite must render in the still", front.renderedNodeCount >= 1 && rear.renderedNodeCount >= 1)

            // The front projection mirrors the quad once, so the red (left) half of the texture
            // must appear on screen-right, matching the GL preview; rear keeps it on the left.
            val fy = front.bitmap.height / 2
            val fxLeft = front.bitmap.getPixel(front.bitmap.width / 2 - 10, fy)
            val fxRight = front.bitmap.getPixel(front.bitmap.width / 2 + 10, fy)
            assertTrue("front sprite right half must be red (was ${Integer.toHexString(fxRight)})", Color.red(fxRight) > Color.blue(fxRight) + 60)
            assertTrue("front sprite left half must be blue (was ${Integer.toHexString(fxLeft)})", Color.blue(fxLeft) > Color.red(fxLeft) + 60)

            val ry = rear.bitmap.height / 2
            val rxLeft = rear.bitmap.getPixel(rear.bitmap.width / 2 - 10, ry)
            val rxRight = rear.bitmap.getPixel(rear.bitmap.width / 2 + 10, ry)
            assertTrue("rear sprite left half must be red", Color.red(rxLeft) > Color.blue(rxLeft) + 60)
            assertTrue("rear sprite right half must be blue", Color.blue(rxRight) > Color.red(rxRight) + 60)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun renderStill(
        rawWidth: Int,
        rawHeight: Int,
        targetAspect: Float,
        isFrontCamera: Boolean,
        effect: CompiledEffect? = null,
        snapshot: (Int, Int, Boolean, Long) -> FaceGeometrySnapshot
    ): StillPipeline.PhotoResult {
        val activeEffect = effect ?: compileReference("ref_sticker_2d")
        val pipeline = StillPipeline(faceProvider = null, maxOutputLongEdgePx = 2560, maxInferenceLongEdgePx = 1024)
        val raw = Bitmap.createBitmap(rawWidth, rawHeight, Bitmap.Config.ARGB_8888)
        raw.eraseColor(Color.rgb(26, 32, 44))
        val result = pipeline.processStillPhoto(
            rawCaptureBitmap = raw,
            effect = activeEffect,
            isFrontCamera = isFrontCamera,
            rotationDegrees = 0,
            targetAspectRatio = targetAspect,
            forceCpuFallback = true,
            stillInferenceOverride = { infBmp, _, front, ts ->
                snapshot(infBmp.width, infBmp.height, front, ts)
            }
        )
        assertTrue("face must be detected", result.faceDetected)
        pipeline.release()
        return result
    }

    private fun compileReference(folder: String): CompiledEffect {
        if (!::assetsRoot.isInitialized) {
            assetsRoot = listOf(
                File("src/main/assets"), File("app/src/main/assets"), File("../app/src/main/assets")
            ).firstOrNull { it.exists() } ?: throw IllegalStateException("assets root not found")
        }
        val dir = File(assetsRoot, "filters/$folder")
        return Compiler.compile(JSONObject(File(dir, "manifest.json").readText()), dir)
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
        Matrix.setIdentityM(pose, 0)
        if (yawDeg != 0f) Matrix.rotateM(pose, 0, yawDeg, 0f, 1f, 0f)
        pose[12] = tx
        pose[13] = ty
        pose[14] = tz

        val fw = 0.14f
        val f = FacePoseAdapter.focalFactorFromFovY(fovYDeg)
        val absZ = -tz
        val wCam = 2.0f * absZ * aspect / f
        val hCam = 2.0f * absZ / f
        val uvs = UvRegistry.CANONICAL_UVS
        val landmarks = FloatArray(UvRegistry.VERTEX_COUNT * 3)
        for (i in 0 until UvRegistry.VERTEX_COUNT) {
            val u = uvs[i * 2]
            val v = uvs[i * 2 + 1]
            val lx = (u - 0.5f) * fw
            val ly = (0.5f - v) * (fw * 1.25f)
            // local -> camera by the pose rotation then translation (column-major matrix)
            val cx = pose[0] * lx + pose[4] * ly + pose[8] * 0f + tx
            val cy = pose[1] * lx + pose[5] * ly + pose[9] * 0f + ty
            val cz = pose[2] * lx + pose[6] * ly + pose[10] * 0f + tz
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
                fovXDeg = Math.toDegrees(
                    2.0 * kotlin.math.atan(kotlin.math.tan(Math.toRadians(fovYDeg * 0.5)) * aspect)
                ).toFloat(),
                cropAspectRatio = aspect,
                isCalibratedFromIntrinsics = true
            )
        )
    }

    private fun projectCameraPoint(projection: FloatArray, cam: FloatArray, width: Float, height: Float): FloatArray {
        val clipX = projection[0] * cam[0] + projection[4] * cam[1] + projection[8] * cam[2] + projection[12]
        val clipY = projection[1] * cam[0] + projection[5] * cam[1] + projection[9] * cam[2] + projection[13]
        val clipW = (projection[3] * cam[0] + projection[7] * cam[1] + projection[11] * cam[2] + projection[15])
            .let { if (abs(it) < 1e-6f) 1f else it }
        val ndcX = clipX / clipW
        val ndcY = clipY / clipW
        return floatArrayOf((ndcX + 1f) * 0.5f * width, (1f - ndcY) * 0.5f * height)
    }
}