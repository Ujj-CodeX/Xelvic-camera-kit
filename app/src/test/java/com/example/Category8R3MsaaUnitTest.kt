package com.example

import android.opengl.Matrix
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.TierPolicy
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.MsaaPolicy
import com.example.engine.render.RenderGraph
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 8 R3 — MSAA.
 *
 * Scope: the `$scene` target only, canonical pass graph, 2×/4× samples, `whenRequired` 3D gate,
 * tier `disableMsaa`, validator/Capability gates and RenderGraph resolve telemetry.
 *
 * Device golden (edge quality, resolve cost) remains a release gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R3MsaaUnitTest {

    private companion object {
        const val SCENE = "\$scene"
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Policy
    // ---------------------------------------------------------------------------------------------

    @Test
    fun msaaPolicy_selectsSamplesFor3DAndDisablesFor2DWhenRequired() {
        val threeD = compile(msaaManifest(with3D = true, strategy = "whenRequired", samples = 4))
        assertEquals(4, MsaaPolicy.resolveSamples(threeD))

        val twoD = compile(msaaManifest(with3D = false, strategy = "whenRequired", samples = 4))
        assertEquals("2D-only scene must report MSAA disabled under whenRequired", 1, MsaaPolicy.resolveSamples(twoD))

        val twoDAlways = compile(msaaManifest(with3D = false, strategy = "always", samples = 2))
        assertEquals(2, MsaaPolicy.resolveSamples(twoDAlways))

        val disabled = compile(msaaManifest(with3D = true, antialiasing = "disabled", samples = 4))
        assertEquals(1, MsaaPolicy.resolveSamples(disabled))

        assertEquals(1, MsaaPolicy.resolveSamples(threeD, tierDisablesMsaa = true))
    }

    @Test
    fun tierDisableMsaa_isParsedAndHonoured() {
        val manifest = msaaManifest(with3D = true).apply {
            put(
                "tiers",
                org.json.JSONArray().put(
                    JSONObject().put("id", "C").put("disableMsaa", true)
                )
            )
        }
        val effect = compile(manifest)
        assertTrue(effect.tierOverrides["C"]?.disableMsaa == true)
        val tier = TierPolicy.resolveEffectiveTier(
            effect, PerformanceGovernor.Tier.C, 1024
        )
        assertTrue(tier.disableMsaa)
        assertEquals(1, MsaaPolicy.resolveSamples(effect, tier.disableMsaa))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Validation / capability
    // ---------------------------------------------------------------------------------------------

    @Test
    fun validator_acceptsSceneMsaaAndRejectsUnsupportedForms() {
        assertTrue(PackageValidator.validateManifest(msaaManifest(with3D = true)).isValid)

        // R5 implements TAA; it requires a sampleable scene depth texture.
        assertFails(
            msaaManifest(with3D = true, antialiasing = "taa"),
            "requires depthTexture"
        )
        assertFails(
            msaaManifest(with3D = true, targetId = "ui_rt"),
            "only supported on the '$SCENE' target"
        )
        assertFails(
            msaaManifest(with3D = true, sceneFormat = "r8"),
            "requires an rgba8 colour target"
        )
        assertFails(
            msaaManifest(with3D = true, withCustomPass = true),
            "canonical pass graph"
        )
        assertTrue("render.msaa@1 must be advertised", CapabilityRegistry.isFeatureSupported("render.msaa@1"))
    }

    // ---------------------------------------------------------------------------------------------
    // 3. RenderGraph resolve
    // ---------------------------------------------------------------------------------------------

    @Test
    fun renderGraph_resolvesMultisampleSceneBeforePost() {
        val effect = compile(msaaManifest(with3D = true))
        val evaluator = SceneEvaluator()
        val faceState = trackingFaceState()
        effect.signalBus.evaluate(faceState, 0.5f)
        evaluator.evaluate(effect, faceState, effect.propertySlots)

        val graph = RenderGraph()
        graph.render(
            effect = effect,
            faceState = faceState,
            evaluator = evaluator,
            viewportWidth = 64,
            viewportHeight = 64,
            sceneFboId = 222,
            sceneColorTexId = 333,
            sceneMsaaFboId = 111,
            sceneMsaaSamples = 4
        )
        assertTrue("MSAA scene must resolve before the post stage", graph.lastSceneMsaaResolved)

        val noMsaa = RenderGraph()
        noMsaa.render(
            effect = effect,
            faceState = faceState,
            evaluator = evaluator,
            viewportWidth = 64,
            viewportHeight = 64,
            sceneFboId = 222,
            sceneColorTexId = 333
        )
        assertFalse(noMsaa.lastSceneMsaaResolved)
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

    private fun msaaManifest(
        with3D: Boolean,
        antialiasing: String = "msaa",
        strategy: String = "whenRequired",
        samples: Int = 4,
        targetId: String = SCENE,
        sceneFormat: String = "rgba8",
        withCustomPass: Boolean = false
    ): JSONObject {
        val node = if (with3D) {
            """{ "id": "prop", "type": "model", "anchor": "eye_center",
                 "asset": "model_asset", "material": "mat" }"""
        } else {
            """{ "id": "sprite", "type": "sprite", "anchor": "eye_left",
                 "asset": "tex", "material": "mat" }"""
        }
        val passes = if (withCustomPass) {
            """, "passes": [ { "id": "custom", "stage": "custom", "template": "post.grain@1" } ]"""
        } else {
            ""
        }
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r3",
              "name": "R3 MSAA",
              "version": "1.0.0",
              "assets": [
                { "id": "tex", "type": "image", "path": "tex.png" },
                { "id": "model_asset", "type": "model", "path": "model.glb" }
              ],
              "materials": {
                "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } }
              },
              "nodes": [ $node ],
              "renderGraph": {
                "layers": ["default"],
                "renderTargets": [
                  { "id": "$targetId", "format": "$sceneFormat", "resolutionScale": 1.0,
                    "depthBuffer": "forceOn", "antialiasing": "$antialiasing",
                    "msaaSamples": $samples, "msaaStrategy": "$strategy" }
                ],
                "cameras": [ { "id": "main", "layers": ["default"], "target": "$SCENE" } ]
              }$passes
            }
            """.trimIndent()
        )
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
