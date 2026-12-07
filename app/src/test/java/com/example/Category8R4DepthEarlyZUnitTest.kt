package com.example

import android.opengl.Matrix
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.PassNode
import com.example.engine.render.PassStageKind
import com.example.engine.render.PostRenderer
import com.example.engine.render.RenderGraph
import com.example.engine.render.RenderTargetRef
import com.example.engine.render.RtPool
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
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

/**
 * Category 8 R4 — depth / Early-Z.
 *
 * Scope: `$scene` depthBuffer forceOn/Off, sampleable D24 depth texture, D24S8 option, `$depth`
 * pass reference, and front-to-back opaque sorting. Log-depth shader variants and alpha-test/Early-Z
 * cleanup remain R4b.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R4DepthEarlyZUnitTest {

    private companion object {
        const val SCENE = "\$scene"
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Depth-target allocation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rtPool_depthTextureAndStencilAttachments_areRecorded() {
        val pool = RtPool()
        val depthTex = pool.acquireNamed(
            name = SCENE,
            baseWidth = 64,
            baseHeight = 64,
            format = RtPool.RtFormat.RGBA8,
            scaleFactor = 1.0f,
            withDepth = true,
            depthTexture = true
        )
        assertTrue(depthTex.withDepth)
        assertTrue("A depthTexture target must expose a depth texture handle", depthTex.depthTexId != 0)
        assertEquals("No depth renderbuffer when depth is a texture", 0, depthTex.depthRboId)
        assertEquals(64L * 64L * 4L * 2L, depthTex.byteSize)

        val depthStencil = pool.acquireNamed(
            name = "\$rt:d24s8",
            baseWidth = 64,
            baseHeight = 64,
            format = RtPool.RtFormat.RGBA8,
            scaleFactor = 1.0f,
            withDepth = true,
            depthTexture = true,
            stencil = true
        )
        assertTrue(depthStencil.stencil)
        assertTrue(depthStencil.depthTexId != 0)
        assertEquals(64L * 64L * 4L * 2L, depthStencil.byteSize)

        pool.releaseAll()
        assertEquals(0, pool.totalAllocatedTargets)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Config parsing / validation / capability
    // ---------------------------------------------------------------------------------------------

    @Test
    fun sceneDepthControls_parseAndValidate() {
        val forceOff = compile(depthManifest(depthBuffer = "forceOff"))
        assertEquals(
            com.example.engine.render.DepthBufferMode.FORCE_OFF,
            forceOff.renderResources.renderTargets.getValue(SCENE).depthBuffer
        )

        val tex = compile(depthManifest(depthBuffer = "forceOn", depthTexture = true, stencil = true))
        val target = tex.renderResources.renderTargets.getValue(SCENE)
        assertTrue(target.depthTexture)
        assertTrue(target.stencil)

        assertTrue(PackageValidator.validateManifest(depthManifest(depthTexture = true)).isValid)
        assertTrue(PackageValidator.validateManifest(depthManifest(stencil = true)).isValid)

        assertFails(
            depthManifest(targetId = "ui_rt", depthTexture = true),
            "only supported on the '$SCENE' target"
        )
        assertFails(
            depthManifest(depthTexture = true, antialiasing = "msaa"),
            "cannot be combined with MSAA"
        )
        assertTrue(CapabilityRegistry.isFeatureSupported("render.depthTexture@1"))
        assertTrue(CapabilityRegistry.isFeatureSupported("render.depthStencil@1"))
    }

    // ---------------------------------------------------------------------------------------------
    // 3. `$depth` reference
    // ---------------------------------------------------------------------------------------------

    @Test
    fun depthReference_resolvesTheSceneDepthTexture() {
        assertEquals(
            RenderTargetRef.TargetKind.DEPTH,
            RenderTargetRef.parse("\$depth").kind
        )
        val pass = PassNode(
            id = "depth_read",
            stageKind = PassStageKind.CUSTOM_PASS,
            templateId = "post.grain@1",
            reads = listOf("\$depth"),
            writes = "\$rt:out"
        )
        val post = PostRenderer()
        post.renderCustomPass(
            passNode = pass,
            resolvedParams = emptyMap(),
            effect = compile(depthManifest()),
            viewportWidth = 64,
            viewportHeight = 64,
            sceneDepthTexId = 444
        )
        assertEquals("\$depth", post.lastResolvedDepthSource)
        assertEquals(444, post.lastResolvedDepthTextureId)
    }

    @Test
    fun renderGraph_forwardsSceneDepthTextureToCustomPasses() {
        val effect = compile(depthManifest(withCustomPass = true))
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
            sceneDepthTexId = 444
        )
        assertEquals(444, graph.post.lastResolvedDepthTextureId)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Early-Z: front-to-back opaque order
    // ---------------------------------------------------------------------------------------------

    @Test
    fun opaqueNodes_renderFrontToBackByCameraSpaceZ() {
        val effect = compile(opaquePairManifest())
        val evaluator = SceneEvaluator()
        val faceState = trackingFaceState()
        effect.signalBus.evaluate(faceState, 0.5f)
        evaluator.evaluate(effect, faceState, effect.propertySlots)

        val expected = effect.nodes
            .sortedWith(
                compareByDescending<com.example.engine.scene.CompiledNode> {
                    evaluator.worldMatrices[it.index * 16 + 14]
                }.thenBy { it.renderOrder }
            )
            .map { it.id }

        val graph = RenderGraph()
        graph.render(effect, faceState, evaluator, 64, 64)
        assertEquals(expected, graph.lastRenderedNodeIds)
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

    private fun depthManifest(
        depthBuffer: String = "forceOn",
        depthTexture: Boolean = false,
        stencil: Boolean = false,
        antialiasing: String = "disabled",
        targetId: String = SCENE,
        withCustomPass: Boolean = false
    ): JSONObject {
        val passes = if (withCustomPass) {
            """, "passes": [ { "id": "depth_read", "stage": "custom", "template": "post.grain@1",
                "reads": ["${'$'}depth"], "writes": "${'$'}rt:out" } ]"""
        } else ""
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r4",
              "name": "R4 depth",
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
                    "stencil": $stencil, "antialiasing": "$antialiasing" }
                ],
                "cameras": [ { "id": "main", "layers": ["default"], "target": "$SCENE" } ]
              }$passes
            }
            """.trimIndent()
        )
    }

    private fun opaquePairManifest(): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "com.xelvic.test.category8.r4.opaque",
          "name": "R4 opaque order",
          "version": "1.0.0",
          "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
          "materials": { "mat": { "template": "unlit@1", "blend": "opaque", "params": { "map": "tex" } } },
          "nodes": [
            { "id": "near_prop", "type": "sprite", "anchor": "eye_left", "asset": "tex",
              "material": "mat", "renderOrder": 0,
              "transform": { "position": [0.0, 0.0, -0.2] } },
            { "id": "far_prop", "type": "sprite", "anchor": "eye_right", "asset": "tex",
              "material": "mat", "renderOrder": 1,
              "transform": { "position": [0.0, 0.0, -0.8] } }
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
