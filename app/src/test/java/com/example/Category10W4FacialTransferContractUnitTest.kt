package com.example

import android.opengl.Matrix
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.RenderGraph
import com.example.engine.scene.FacialTransfer
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 10 W4 (P-W4.0) — facial texture transfer contract, capability gating and camera-source
 * plumbing. P-W4.1–P-W4.5 (the transfer shader itself) are not implemented yet.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W4FacialTransferContractUnitTest {

    private fun manifest(transfer: Any? = null, extraMaterial: JSONObject? = null): JSONObject =
        JSONObject().apply {
            put("schema", "xfilter/3")
            put("id", "w4_transfer")
            put("name", "W4 transfer")
            put("assets", JSONArray().put(
                JSONObject().put("id", "tex").put("type", "image").put("path", "tex.png")
            ))
            put("requires", JSONObject().put("runtime", 3).put(
                "features", JSONArray().put("material.facialTransfer@1")
            ))
            val mat = JSONObject().apply {
                put("template", "faceTexture@1")
                put("params", JSONObject().put("map", "tex"))
                if (transfer != null) put("transfer", transfer)
            }
            if (extraMaterial != null) mat.put("extra", extraMaterial)
            put("materials", JSONObject().put("mat_face", mat))
            put("nodes", JSONArray().put(
                JSONObject().put("id", "face").put("type", "faceMesh").put("material", "mat_face")
            ))
        }

    @Test
    fun capabilityIsAdvertised() {
        assertTrue(
            "material.facialTransfer@1 must be advertised",
            CapabilityRegistry.isFeatureSupported("material.facialTransfer@1")
        )
    }

    @Test
    fun validTransferCompilesToAllThreeRegions() {
        for (source in listOf("left_eye", "right_eye", "mouth")) {
            val transfer = JSONObject().put("source", source).put("strength", 0.75).put("feather", 0.2)
            val manifest = manifest(transfer)
            val validation = PackageValidator.validateManifest(manifest)
            assertTrue("$source must validate: ${validation.errorReason}", validation.isValid)
            val effect = Compiler.compile(manifest, File("."))
            val compiled = effect.materials["mat_face"]?.facialTransfer
            assertNotNull("$source must compile", compiled)
            assertEquals(source, compiled!!.source)
            assertEquals(0.75f, compiled.strength, 1e-6f)
            assertEquals(0.2f, compiled.feather, 1e-6f)
        }
    }

    @Test
    fun defaultTransferValuesAndAbsentBlockAreBackwardCompatible() {
        val defaultManifest = manifest(JSONObject().put("source", "left_eye"))
        assertTrue(PackageValidator.validateManifest(defaultManifest).isValid)
        val compiled = Compiler.compile(defaultManifest, File("."))
            .materials["mat_face"]!!.facialTransfer!!
        assertEquals(1f, compiled.strength, 1e-6f)
        assertEquals(0.15f, compiled.feather, 1e-6f)

        val noTransfer = manifest(null)
        assertTrue(PackageValidator.validateManifest(noTransfer).isValid)
        val effect = Compiler.compile(noTransfer, File("."))
        assertNull("materials without transfer stay null", effect.materials["mat_face"]!!.facialTransfer)
    }

    @Test
    fun invalidTransferBlocksFailClosed() {
        assertFalse(PackageValidator.validateManifest(manifest(JSONObject().put("source", "iris"))).isValid)
        assertFalse(PackageValidator.validateManifest(manifest(JSONObject().put("source", ""))).isValid)
        assertFalse(PackageValidator.validateManifest(manifest("not-an-object")).isValid)
        assertFalse(PackageValidator.validateManifest(
            manifest(JSONObject().put("source", "mouth").put("strength", 1.5))
        ).isValid)
        assertFalse(PackageValidator.validateManifest(
            manifest(JSONObject().put("source", "mouth").put("feather", -0.1))
        ).isValid)
        assertFalse(PackageValidator.validateManifest(
            manifest(JSONObject().put("source", "mouth").put("strength", "high"))
        ).isValid)
        try {
            Compiler.compile(manifest(JSONObject().put("source", "nose")), File("."))
            throw AssertionError("compiler must reject unknown transfer source")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("transfer.source"))
        }
    }

    @Test
    fun renderGraphRejectsCameraSourceThatAliasesSceneTarget() {
        val manifest = manifest(JSONObject().put("source", "left_eye"))
        val effect = Compiler.compile(manifest, File("."))
        val evaluator = com.example.engine.scene.SceneEvaluator()
        val face = trackingFaceState()
        effect.signalBus.evaluate(face, 0.5f)
        evaluator.evaluate(effect, face, effect.propertySlots)
        val graph = RenderGraph()

        // Camera source == scene colour texture → would be a framebuffer feedback loop → rejected.
        graph.render(
            effect = effect,
            faceState = face,
            evaluator = evaluator,
            viewportWidth = 64,
            viewportHeight = 64,
            sceneColorTexId = 77,
            cameraColorTextureId = 77
        )
        assertTrue(graph.lastFacialTransferSourceRejected)

        // Distinct camera copy is accepted.
        graph.render(
            effect = effect,
            faceState = face,
            evaluator = evaluator,
            viewportWidth = 64,
            viewportHeight = 64,
            sceneColorTexId = 77,
            cameraColorTextureId = 78
        )
        assertFalse(graph.lastFacialTransferSourceRejected)
    }

    @Test
    fun faceMeshRendererRecordsBoundCameraTexture() {
        // The renderer accepts the camera source id and records it (shader binding is P-W4.1).
        val renderer = com.example.engine.render.FaceMeshRenderer()
        renderer.render(
            viewProjectionMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) },
            textureId = 1,
            maskId = null,
            opacity = 1f,
            program = 0,
            faceState = trackingFaceState(),
            cameraTextureId = 78
        )
        assertEquals(78, renderer.lastCameraTextureId)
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
