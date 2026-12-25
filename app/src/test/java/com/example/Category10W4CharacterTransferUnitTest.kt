package com.example

import android.opengl.Matrix
import com.example.engine.render.FacialTransferFrame
import com.example.engine.render.MaterialRegistry
import com.example.engine.render.ModelRenderer
import com.example.engine.render.SpriteRenderer
import com.example.engine.scene.CompiledNode
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Category 10 W4 (P-W4.2) — landmark-driven transfer for PNG sprites and GLB character meshes:
 * dynamic source-UV frame from live landmarks, stable destination mapping, feathered blending
 * uniforms, authored fallback when transfer is inactive, and independent camera source.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W4CharacterTransferUnitTest {

    private fun identity(): FloatArray = FloatArray(16).also {
        it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f
    }

    private fun faceState(
        eyeLeftX: Float = 0.35f,
        mouthY: Float = 0.65f,
        tx: Float = 0f
    ): FaceState {
        val lm = FloatArray(478 * 3) { 0.5f }
        // Left/right eye contour vertices (#362/#263) and outer lips (#61/#291) moved to test positions.
        val eyeIds = intArrayOf(362, 263, 33, 133, 159, 145, 386, 374, 463, 249, 390, 373, 466, 247, 398, 384)
        for ((i, id) in eyeIds.withIndex()) {
            lm[id * 3] = eyeLeftX + (i % 2) * 0.02f
            lm[id * 3 + 1] = 0.4f
            lm[id * 3 + 2] = 0f
        }
        val lipIds = intArrayOf(61, 291, 0, 17, 13, 14, 78, 308, 185, 409, 146, 375, 91, 321, 84, 314, 181, 405, 40, 270)
        for ((i, id) in lipIds.withIndex()) {
            lm[id * 3] = 0.4f + (i % 2) * 0.1f
            lm[id * 3 + 1] = mouthY + (i % 3) * 0.01f
            lm[id * 3 + 2] = 0f
        }
        val pose = identity().also { it[12] = tx; it[14] = -0.5f }
        return FaceState.EMPTY.copy(
            timestampNs = 100_000_000L,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            isVisible = true,
            poseMatrix = pose,
            landmarkPoseMatrix = pose,
            faceWidth = 0.16f,
            landmarks = lm,
            blendshapes = emptyMap(),
            imageWidth = 64,
            imageHeight = 64,
            isFrontCamera = true,
            poseTimestampNs = 100_000_000L,
            imageToViewTransform = FloatArray(9).also { it[0] = 1f; it[4] = 1f; it[8] = 1f }
        )
    }

    @Test
    fun frameIsComputedFromLiveLandmarksAndTracksMovement() {
        val a = FacialTransferFrame.compute(faceState(eyeLeftX = 0.30f, mouthY = 0.60f), "left_eye")
        val b = FacialTransferFrame.compute(faceState(eyeLeftX = 0.60f, mouthY = 0.60f), "left_eye")
        assertNotNull(a); assertNotNull(b)
        assertTrue("eye frame center must follow landmark movement", b!![0] > a!![0] + 0.05f)
        // Frame is [centerU, centerV, halfU, halfV] with halfV negative (top-down view → bottom-up texture).
        assertTrue(a[2] > 0f)
        assertTrue(a[3] < 0f)

        val m1 = FacialTransferFrame.compute(faceState(mouthY = 0.55f), "mouth")
        val m2 = FacialTransferFrame.compute(faceState(mouthY = 0.75f), "mouth")
        assertNotNull(m1); assertNotNull(m2)
        assertTrue("mouth frame must follow jaw/landmark movement", m2!![1] < m1!![1] - 0.05f)
    }

    @Test
    fun regionsMapToCompleteEyeAndOuterMouthLoops() {
        assertEquals(com.example.engine.pkg.FaceRegions.LEFT_EYE_CONTOUR.toList(),
            FacialTransferFrame.regionLoop("left_eye").toList())
        assertEquals(com.example.engine.pkg.FaceRegions.RIGHT_EYE_CONTOUR.toList(),
            FacialTransferFrame.regionLoop("right_eye").toList())
        assertEquals(com.example.engine.pkg.FaceRegions.LIPS_OUTER.toList(),
            FacialTransferFrame.regionLoop("mouth").toList())
        // No landmarks → no frame → authored fallback.
        assertNull(FacialTransferFrame.compute(null, "mouth"))
        assertNull(FacialTransferFrame.compute(FaceState.EMPTY, "mouth"))
    }

    @Test
    fun pngAndGlbShadersShareDynamicFrameFeatheredBlendAndAuthoredFallback() {
        // PNG (unlit sprite) shader: destination local UV, live frame source, feathered mask, fallback.
        val fsUnlit = MaterialRegistry.FS_UNLIT
        assertTrue(fsUnlit.contains("vLocalUv"))
        assertTrue(fsUnlit.contains("uTransferFrame"))
        assertTrue(fsUnlit.contains("uHasTransfer"))
        assertTrue(fsUnlit.contains("uCameraTexture"))
        assertTrue(fsUnlit.contains("smoothstep(1.0 - f, 1.0, r)"))
        assertTrue(fsUnlit.contains("mix(outRgb, cam * col.a, m)"))
        assertTrue("unlit vertex shader exposes raw local UV", MaterialRegistry.VS_UNLIT.contains("vLocalUv = aTexCoord"))

        // GLB (lambert + PBR) shaders: same frame/feather/fallback contract.
        for (fs in listOf(MaterialRegistry.FS_LAMBERT, MaterialRegistry.FS_PBR)) {
            assertTrue(fs.contains("uTransferFrame"))
            assertTrue(fs.contains("uHasTransfer"))
            assertTrue(fs.contains("uCameraTexture"))
            assertTrue(fs.contains("uTransferStrength"))
            assertTrue(fs.contains("uTransferFeather"))
            assertTrue(fs.contains("smoothstep(1.0 - tf, 1.0, tr)") || fs.contains("smoothstep(1.0 - f, 1.0, r)"))
            assertTrue(fs.contains("mix("))
        }
        // Shader sources remain brace-balanced.
        for (fs in listOf(fsUnlit, MaterialRegistry.FS_LAMBERT, MaterialRegistry.FS_PBR)) {
            assertEquals(fs.count { it == '{' }, fs.count { it == '}' })
        }
    }

    @Test
    fun renderersAcceptFrameAndRecordTransferActiveWithAuthoredFallback() {
        val frame = floatArrayOf(0.4f, 0.6f, 0.08f, -0.05f)
        val sprite = SpriteRenderer()
        sprite.render(
            node = CompiledNode(
                index = 0, id = "char", parentIndex = -1, tags = emptyList(), type = "sprite",
                anchor = "head_center", basePosition = floatArrayOf(0f, 0f, 0f),
                baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
                rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f,
                renderOrder = 0
            ),
            mvpMatrix = identity(),
            textureId = 0,
            opacity = 1f,
            program = 0,
            cameraTextureId = 78,
            transferFrame = frame,
            transferStrength = 0.7f,
            transferFeather = 0.2f
        )
        assertEquals(78, sprite.lastCameraTextureId)
        assertTrue("sprite transfer must be active with a valid frame + camera source", sprite.lastTransferActive)

        // Without the independent camera source, transfer falls back to the authored texture.
        val spriteNoCam = SpriteRenderer()
        spriteNoCam.render(
            node = CompiledNode(
                index = 0, id = "char", parentIndex = -1, tags = emptyList(), type = "sprite",
                anchor = "head_center", basePosition = floatArrayOf(0f, 0f, 0f),
                baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
                rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f,
                renderOrder = 0
            ),
            mvpMatrix = identity(), textureId = 0, opacity = 1f, program = 0,
            cameraTextureId = 0, transferFrame = frame, transferStrength = 0.7f
        )
        assertFalse(spriteNoCam.lastTransferActive)

        // GLB model renderer: no transfer frame → authored path, lastTransferActive false.
        val model = ModelRenderer()
        model.render(
            model = com.example.engine.render.GlbLoader.GlbModel(emptyList(), emptyList(), emptyList(), emptyList()),
            node = CompiledNode(
                index = 0, id = "char", parentIndex = -1, tags = emptyList(), type = "model",
                anchor = "head_center", basePosition = floatArrayOf(0f, 0f, 0f),
                baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
                rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f,
                renderOrder = 0
            ),
            worldMatrix = identity(), viewProjectionMatrix = identity(),
            material = null, lighting = null, opacity = 1f,
            programs = MaterialRegistry(), textureId = 0,
            cameraTextureId = 78, transferFrame = null, transferStrength = 0f
        )
        assertFalse(model.lastTransferActive)
    }
}
