package com.example

import android.opengl.Matrix
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.render.PassNode
import com.example.engine.render.PassStageKind
import com.example.engine.render.PostRenderer
import com.example.engine.render.RenderGraph
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 8 R4b — depth-consuming allow-listed effect (`post.depthFade@1`).
 *
 * Proves `$depth` end-to-end through the custom-pass resolver and shader binding telemetry. Device
 * visual output and Early-Z counters remain release gates. Log-depth shader variants are deferred
 * to R4c because `gl_FragDepth` disables Early-Z across every depth-writing shader.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R4bDepthFadeUnitTest {

    private companion object {
        const val SCENE = "\$scene"
    }

    @Test
    fun depthFade_isRegisteredWithDepthParams() {
        assertTrue(PostRenderer.SUPPORTED_EFFECTS.contains("depthFade"))
        val defaults = PostRenderer.getDefaultParamsForEffect("depthFade")
        assertEquals(0f, defaults["near"]!!, 1e-6f)
        assertEquals(1f, defaults["far"]!!, 1e-6f)
        assertEquals(0.6f, defaults["amount"]!!, 1e-6f)
        assertEquals("post.depthFade@1", PostRenderer.getCapabilityForEffect("depthFade"))
        assertTrue(CapabilityRegistry.isFeatureSupported("post.depthFade@1"))
        assertTrue(CapabilityRegistry.isFeatureSupported("pass.depthFade@1"))
    }

    @Test
    fun depthFade_resolvesSceneColourAndDepthTextures() {
        val pass = PassNode(
            id = "depth_fade",
            stageKind = PassStageKind.CUSTOM_PASS,
            templateId = "post.depthFade@1",
            reads = listOf(SCENE, "\$depth"),
            writes = "\$rt:out"
        )
        val post = PostRenderer()
        val executed = post.renderCustomPass(
            passNode = pass,
            resolvedParams = mapOf("near" to 0.1f, "far" to 0.9f, "amount" to 0.5f),
            effect = emptyEffect(),
            viewportWidth = 64,
            viewportHeight = 64,
            sceneColorTexId = 333,
            sceneDepthTexId = 444
        )

        assertTrue("Depth fade should execute headlessly and record resolution", executed)
        assertEquals(SCENE, post.lastResolvedInputSource)
        assertEquals(333, post.lastResolvedInputTextureId)
        assertEquals("\$depth", post.lastResolvedDepthSource)
        assertEquals(444, post.lastResolvedDepthTextureId)
        assertEquals("depthFade", post.lastExecutedPasses.last().effect)
    }

    @Test
    fun renderGraph_forwardsSceneDepthToDepthFadePass() {
        val effect = depthFadeEffect()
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
            sceneDepthTexId = 444
        )

        assertEquals(444, graph.post.lastResolvedDepthTextureId)
        assertEquals("depthFade", graph.post.lastExecutedPasses.last().effect)
    }

    private fun emptyEffect(): CompiledEffect = Compiler.compile(
        JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r4b.empty",
              "name": "R4b empty",
              "version": "1.0.0",
              "nodes": []
            }
            """.trimIndent()
        ),
        File(".")
    )

    private fun depthFadeEffect(): CompiledEffect = Compiler.compile(
        JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r4b.fade",
              "name": "R4b depth fade",
              "version": "1.0.0",
              "nodes": [],
              "passes": [
                { "id": "depth_fade", "stage": "custom", "template": "post.depthFade@1",
                  "reads": ["$SCENE", "${'$'}depth"], "writes": "$SCENE",
                  "params": { "near": 0.1, "far": 0.9, "amount": 0.5 } }
              ]
            }
            """.trimIndent()
        ),
        File(".")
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
