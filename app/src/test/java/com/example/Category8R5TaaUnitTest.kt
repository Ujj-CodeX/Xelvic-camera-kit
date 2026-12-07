package com.example

import android.opengl.Matrix
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.TierPolicy
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.AntiAliasingMode
import com.example.engine.render.MsaaPolicy
import com.example.engine.render.RenderGraph
import com.example.engine.render.TaaPolicy
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs

/**
 * Category 8 R5 — rigid-only temporal AA.
 *
 * Headless coverage: config/validator/capability, TAA→MSAA fallback, rigid-velocity candidate
 * selection, velocity math, deterministic jitter and history reset generation. Edge/shimmer/
 * ghosting and head-turn/occluder-drag visuals remain device gates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R5TaaUnitTest {

    private companion object {
        const val SCENE = "\$scene"
    }

    @Test
    fun taa_parsesValidatesAndAdvertises() {
        val effect = compile(taaManifest())
        val target = effect.renderResources.renderTargets.getValue(SCENE)
        assertEquals(AntiAliasingMode.TAA, target.antiAliasing)
        assertTrue(target.depthTexture)
        assertTrue(PackageValidator.validateManifest(taaManifest()).isValid)
        assertTrue(CapabilityRegistry.isFeatureSupported("render.taa@1"))

        assertTrue(TaaPolicy.isRequested(effect))
        assertTrue(TaaPolicy.isActive(effect, tierDisablesTaa = false))
        assertFalse(TaaPolicy.isActive(effect, tierDisablesTaa = true))
        assertFalse(TaaPolicy.isActive(effect, tierDisablesTaa = false, temporalFrame = false))

        assertFails(taaManifest(depthTexture = false), "requires depthTexture")
        assertFails(taaManifest(withCustomPass = true), "canonical")
        assertFails(taaManifest(targetId = "ui_rt"), "only supported on")
        assertFails(taaManifest(cameraType = "orthographic"), "requires a perspective scene camera")
        assertFails(taaManifest(depthBuffer = "forceOff"), "requires a depth buffer")
        assertFails(taaManifest(includeCameras = false), "explicit")
    }

    @Test
    fun taaFallback_usesMsaaWhenTaaIsDemoted() {
        val effect = compile(taaManifest(msaaStrategy = "always"))
        assertEquals(
            "Active TAA suppresses MSAA",
            1,
            MsaaPolicy.resolveSamples(effect, tierDisablesMsaa = false, taaActive = true)
        )
        assertEquals(
            "Demoted TAA falls back to the target's MSAA samples",
            4,
            MsaaPolicy.resolveSamples(effect, tierDisablesMsaa = false, taaActive = false)
        )
        assertEquals(
            1,
            MsaaPolicy.resolveSamples(effect, tierDisablesMsaa = true, taaActive = false)
        )

        val tiered = compile(taaManifest(tierDisableTaa = true))
        assertTrue(tiered.tierOverrides["C"]?.disableTaa == true)
        val tierC = TierPolicy.resolveEffectiveTier(tiered, PerformanceGovernor.Tier.C, 1024)
        assertTrue(tierC.disableTaa)
        assertFalse(TaaPolicy.isActive(tiered, tierC.disableTaa))
    }

    @Test
    fun rigidVelocityCandidates_excludeNonRigidContent() {
        val effect = compile(rigidManifest())
        fun candidate(id: String): Boolean {
            val node = effect.nodes.first { it.id == id }
            return TaaPolicy.isRigidVelocityCandidate(node, effect.materials)
        }
        assertTrue("Opaque rigid model must be a velocity candidate", candidate("rigid_model"))
        assertFalse("Alpha model is not rigid-velocity", candidate("alpha_model"))
        assertFalse("Explicit tag opts out", candidate("tagged_model"))
        assertFalse("Face mesh is non-rigid", candidate("face"))
        assertFalse("Sprites are excluded", candidate("sprite"))
    }

    @Test
    fun velocityMath_matchesRigidTranslationAndJitterIsDeterministic() {
        val projection = FloatArray(16)
        Matrix.perspectiveM(projection, 0, 60f, 1f, 0.1f, 100f)
        val currentWorld = FloatArray(16)
        Matrix.setIdentityM(currentWorld, 0)
        val previousWorld = FloatArray(16)
        Matrix.setIdentityM(previousWorld, 0)
        Matrix.translateM(previousWorld, 0, 0.2f, 0f, 0f)

        val currentMvp = FloatArray(16)
        Matrix.multiplyMM(currentMvp, 0, projection, 0, currentWorld, 0)
        val previousMvp = FloatArray(16)
        Matrix.multiplyMM(previousMvp, 0, projection, 0, previousWorld, 0)

        val staticDelta = TaaPolicy.screenSpaceDelta(projection, projection, 0f, 0f, -2f)
        assertEquals(0f, staticDelta[0], 1e-6f)
        assertEquals(0f, staticDelta[1], 1e-6f)

        val movedDelta = TaaPolicy.screenSpaceDelta(currentMvp, previousMvp, 0f, 0f, -2f)
        assertTrue("A translated rigid point must produce horizontal velocity", abs(movedDelta[0]) > 1e-4f)

        val first = TaaPolicy.jitterPixels(0)
        val second = TaaPolicy.jitterPixels(1)
        for (v in first + second) {
            assertTrue("jitter must stay subpixel: $v", v >= -0.5f && v <= 0.5f)
        }
        assertNotEquals(first[0], second[0])

        // CPU depth mirror is finite and monotonic across the window range.
        var previous = 0f
        var windowDepth = 0.001f
        while (windowDepth <= 1f) {
            val linear = TaaPolicy.linearizeDepth(windowDepth, 0.1f, 1000f)
            assertTrue("linear depth must be finite and positive", linear.isFinite() && linear > 0f)
            assertTrue("linear depth must be monotonic", linear >= previous)
            previous = linear
            windowDepth += 0.05f
        }
        assertTrue(previous > 1f)
        assertEquals(1000f, TaaPolicy.linearizeDepth(1f, 0.1f, 1000f), 1f)
        assertEquals(0.1f, TaaPolicy.linearizeDepth(0f, 0.1f, 1000f), 0.01f)
    }

    @Test
    fun renderGraph_jittersAndResetsHistoryOnSizeFilterAndCameraCut() {
        val effect = compile(taaManifest())
        val evaluator = SceneEvaluator()
        val face = trackingFaceState()
        effect.signalBus.evaluate(face, 0.5f)
        evaluator.evaluate(effect, face, effect.propertySlots)

        val graph = RenderGraph()
        graph.render(effect, face, evaluator, 64, 64)
        assertTrue(graph.lastTaaActive)
        assertEquals("First TAA frame enables history generation", 1, graph.lastTaaHistoryGeneration)
        assertEquals("taa_enable", graph.lastTaaResetReason)
        val firstJitterX = graph.lastTaaJitterX
        val firstJitterY = graph.lastTaaJitterY
        assertTrue(firstJitterX >= -0.5f && firstJitterX <= 0.5f)
        assertTrue(firstJitterY >= -0.5f && firstJitterY <= 0.5f)

        graph.render(effect, face, evaluator, 64, 64)
        assertEquals("Same filter/size keeps history", 1, graph.lastTaaHistoryGeneration)
        assertNotEquals("Jitter advances every temporal frame", firstJitterX, graph.lastTaaJitterX)

        graph.render(effect, face, evaluator, 128, 64)
        assertEquals("Resize resets history", 2, graph.lastTaaHistoryGeneration)
        assertEquals("resize", graph.lastTaaResetReason)

        graph.resetTaaHistory("camera_cut")
        assertEquals(3, graph.lastTaaHistoryGeneration)
        assertEquals("camera_cut", graph.lastTaaResetReason)

        graph.render(effect, face, evaluator, 64, 64, allowTemporalFrame = false)
        assertFalse("Stills must not enable TAA", graph.lastTaaActive)

        val tiered = compile(taaManifest(tierDisableTaa = true))
        val tieredEvaluator = SceneEvaluator()
        val tieredFace = trackingFaceState()
        tiered.signalBus.evaluate(tieredFace, 0.5f)
        tieredEvaluator.evaluate(tiered, tieredFace, tiered.propertySlots)
        val tierC = TierPolicy.resolveEffectiveTier(tiered, PerformanceGovernor.Tier.C, 1024)
        graph.render(tiered, tieredFace, tieredEvaluator, 64, 64, tierConfig = tierC)
        assertFalse("Tier disableTaa disables TAA", graph.lastTaaActive)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun compile(manifest: JSONObject): CompiledEffect = Compiler.compile(manifest, File("."))

    private fun assertFails(manifest: JSONObject, fragment: String) {
        val result = PackageValidator.validateManifest(manifest)
        assertFalse("Expected failure for '$fragment'", result.isValid)
        assertTrue(
            "Error must contain '$fragment', was: ${result.errorReason}",
            result.errorReason!!.contains(fragment)
        )
    }

    private fun taaManifest(
        depthTexture: Boolean = true,
        targetId: String = SCENE,
        withCustomPass: Boolean = false,
        cameraType: String = "perspective",
        targetAntialiasing: String = "taa",
        depthBuffer: String = "forceOn",
        tierDisableTaa: Boolean = false,
        msaaStrategy: String = "whenRequired",
        includeCameras: Boolean = true
    ): JSONObject {
        val passes = if (withCustomPass) {
            """, "passes": [ { "id": "grain", "stage": "custom", "template": "post.grain@1" } ]"""
        } else {
            ""
        }
        val tiers = if (tierDisableTaa) {
            """, "tiers": [ { "id": "C", "disableTaa": true } ]"""
        } else {
            ""
        }
        val cameras = if (includeCameras) {
            """,
                "cameras": [ { "id": "main", "type": "$cameraType", "layers": ["default"],
                  "target": "$SCENE", "near": 0.1, "far": 100.0 } ]"""
        } else {
            ""
        }
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r5",
              "name": "R5 TAA",
              "version": "1.0.0",
              "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
              "materials": { "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } } },
              "nodes": [ { "id": "sprite", "type": "sprite", "anchor": "eye_left",
                "asset": "tex", "material": "mat" } ],
              "renderGraph": {
                "layers": ["default"],
                "renderTargets": [
                  { "id": "$targetId", "format": "rgba8", "resolutionScale": 1.0,
                    "depthBuffer": "$depthBuffer", "depthTexture": $depthTexture,
                    "antialiasing": "$targetAntialiasing", "msaaSamples": 4,
                    "msaaStrategy": "$msaaStrategy" }
                ]$cameras
              }$passes$tiers
            }
            """.trimIndent()
        )
    }

    private fun rigidManifest(): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "com.xelvic.test.category8.r5.rigid",
          "name": "R5 rigid selection",
          "version": "1.0.0",
          "assets": [
            { "id": "tex", "type": "image", "path": "tex.png" },
            { "id": "m", "type": "model", "path": "missing.glb" }
          ],
          "materials": {
            "opaqueMat": { "template": "unlit@1", "blend": "opaque", "params": { "map": "tex" } },
            "alphaMat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } },
            "faceMat": { "template": "faceTexture@1", "blend": "alpha", "params": { "map": "tex" } }
          },
          "nodes": [
            { "id": "rigid_model", "type": "model", "asset": "m", "material": "opaqueMat" },
            { "id": "alpha_model", "type": "model", "asset": "m", "material": "alphaMat" },
            { "id": "tagged_model", "type": "model", "asset": "m", "material": "opaqueMat",
              "tags": ["taaExclude"] },
            { "id": "face", "type": "faceMesh", "material": "faceMat" },
            { "id": "sprite", "type": "sprite", "anchor": "eye_left", "asset": "tex",
              "material": "alphaMat" }
          ]
        }
        """.trimIndent()
    )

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