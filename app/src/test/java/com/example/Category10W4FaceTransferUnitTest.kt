package com.example

import android.opengl.Matrix
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.FaceMeshRenderer
import com.example.engine.render.MaterialRegistry
import com.example.engine.render.RegionMaskPass
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONArray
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
 * Category 10 W4 (P-W4.1) — face-mesh transfer shader contract: dynamic landmark-driven source UV
 * (live screen position), complete feathered eye/mouth mask regions, and the renderer binding.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W4FaceTransferUnitTest {

    @Test
    fun faceTransferShaderUsesLiveScreenUvAndFeatheredMaskBlend() {
        val fs = MaterialRegistry.FS_FACE_TRANSFER
        assertTrue("source UV must be the live screen position", fs.contains("vScreenUv"))
        assertTrue("must sample the transfer mask", fs.contains("uTransferMask"))
        assertTrue("must sample the independent camera texture", fs.contains("uCameraTexture"))
        assertTrue("must feather the mask", fs.contains("smoothstep(lo, hi, rawMask)"))
        assertTrue("must blend camera over authored", fs.contains("mix(baseRgb, transferRgb * outAlpha, transfer)"))
        // The fragment shader must be complete (balanced braces) for GLES compilation.
        assertEquals(fs.count { it == '{' }, fs.count { it == '}' })
    }

    @Test
    fun completeEyeAndMouthTransferRegionsAreRegistered() {
        val masks = RegionMaskPass.BUILTIN_MASKS
        assertTrue("left_eye region", masks.containsKey("left_eye"))
        assertTrue("right_eye region", masks.containsKey("right_eye"))
        assertTrue("mouth_region region", masks.containsKey("mouth_region"))
        assertTrue("existing mouth region preserved", masks.containsKey("mouth"))
        // mouth_region covers the complete outer mouth, not just the inner aperture.
        assertEquals("lips_outer", (masks["mouth_region"] as RegionMaskPass.MaskExpr.LandmarkLoop).regionName)
        assertEquals("left_eye", (masks["left_eye"] as RegionMaskPass.MaskExpr.LandmarkLoop).regionName)
        assertEquals("right_eye", (masks["right_eye"] as RegionMaskPass.MaskExpr.LandmarkLoop).regionName)
    }

    @Test
    fun faceMeshRendererAcceptsAndRecordsTransferMaskAndStrength() {
        val renderer = FaceMeshRenderer()
        renderer.render(
            viewProjectionMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) },
            textureId = 1,
            maskId = null,
            opacity = 1f,
            program = 0,
            faceState = trackingFaceState(),
            cameraTextureId = 78,
            transferMaskId = 91,
            transferStrength = 0.8f,
            transferFeather = 0.2f
        )
        assertEquals(78, renderer.lastCameraTextureId)
        assertEquals(91, renderer.lastTransferMaskId)
        assertEquals(0.8f, renderer.lastTransferStrength, 1e-6f)
    }

    @Test
    fun transferMaterialCompilesForAllThreeRegions() {
        for (source in listOf("left_eye", "right_eye", "mouth")) {
            val manifest = JSONObject().apply {
                put("schema", "xfilter/3")
                put("id", "w4_face_$source")
                put("name", "W4 $source")
                put("assets", JSONArray().put(
                    JSONObject().put("id", "tex").put("type", "image").put("path", "tex.png")
                ))
                put("materials", JSONObject().put("mat_face", JSONObject().apply {
                    put("template", "faceTexture@1")
                    put("params", JSONObject().put("map", "tex"))
                    put("transfer", JSONObject().put("source", source).put("strength", 0.6).put("feather", 0.25))
                }))
                put("nodes", JSONArray().put(
                    JSONObject().put("id", "face").put("type", "faceMesh").put("material", "mat_face")
                ))
            }
            assertTrue(PackageValidator.validateManifest(manifest).isValid)
            val effect = Compiler.compile(manifest, File("."))
            val transfer = effect.materials["mat_face"]?.facialTransfer
            assertNotNull("$source transfer must compile", transfer)
            assertEquals(source, transfer!!.source)
        }
    }

    private fun trackingFaceState(): FaceState {
        val landmarks = FloatArray(478 * 3) { 0.5f }
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[14] = -0.55f
        return FaceState.EMPTY.copy(
            timestampNs = 100_000_000L,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1.0f,
            isVisible = true,
            poseMatrix = pose,
            faceWidth = 0.16f,
            landmarks = landmarks,
            blendshapes = emptyMap(),
            imageWidth = 64,
            imageHeight = 64,
            isFrontCamera = true
        )
    }
}
