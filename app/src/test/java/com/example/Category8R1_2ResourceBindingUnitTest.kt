package com.example

import android.opengl.Matrix
import com.example.engine.pkg.Compiler
import com.example.engine.render.PassNode
import com.example.engine.render.PassStageKind
import com.example.engine.render.PostRenderer
import com.example.engine.render.RenderGraph
import com.example.engine.render.RtPool
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 8 R1.2a — explicit render-resource binding.
 *
 * Pins:
 * - `$camera` resolves to the composition surface's 2D camera-copy target;
 * - `$scene` resolves to the scene colour texture, not the pass's write target (the old F6 defect);
 * - `$rt:<name>` resolves from the pool;
 * - `$scene` is a pool-owned RGBA8 + D24 target;
 * - `RtPool.releaseNamed` releases one persistent target without disturbing others.
 *
 * OES camera sampling is intentionally excluded: `$camera` must be the 2D copy created by
 * `SingleSceneCompositionSurface`, because the allow-listed post shader uses `sampler2D`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R1_2ResourceBindingUnitTest {

    private val CAMERA = "\$camera"
    private val SCENE = "\$scene"

    // ---------------------------------------------------------------------------------------------
    // 1. Explicit custom-pass input resolution
    // ---------------------------------------------------------------------------------------------

    @Test
    fun cameraRead_resolvesTheCameraCopyTexture() {
        val pass = PassNode(
            id = "camera_read",
            stageKind = PassStageKind.CUSTOM_PASS,
            templateId = "post.grain@1",
            reads = listOf(CAMERA),
            writes = "\$rt:out"
        )
        val post = PostRenderer()
        val effect = emptyEffect()
        val executed = post.renderCustomPass(
            passNode = pass,
            resolvedParams = emptyMap(),
            effect = effect,
            viewportWidth = 64,
            viewportHeight = 64,
            cameraColorTextureId = 111,
            sceneColorTexId = 222
        )

        assertTrue("Headless custom pass should execute and record its resolution", executed)
        assertEquals(CAMERA, post.lastResolvedInputSource)
        assertEquals(111, post.lastResolvedInputTextureId)
        assertEquals("\$rt:out", post.lastResolvedWriteSource)
    }

    @Test
    fun sceneRead_whileWritingNamedTarget_resolvesSceneNotTheWriteTarget() {
        val post = PostRenderer()
        val effect = emptyEffect()
        val pass = PassNode(
            id = "scene_read",
            stageKind = PassStageKind.CUSTOM_PASS,
            templateId = "post.grain@1",
            reads = listOf(SCENE),
            writes = "\$rt:out"
        )
        post.renderCustomPass(
            passNode = pass,
            resolvedParams = emptyMap(),
            effect = effect,
            viewportWidth = 64,
            viewportHeight = 64,
            sceneColorTexId = 222
        )

        assertEquals(SCENE, post.lastResolvedInputSource)
        assertEquals(
            "A $SCENE read must not fall back to the uninitialised write target",
            222,
            post.lastResolvedInputTextureId
        )
    }

    @Test
    fun namedRtRead_resolvesFromThePool() {
        val pool = RtPool()
        val input = pool.acquireNamed(
            name = "\$rt:input",
            baseWidth = 64,
            baseHeight = 64,
            format = RtPool.RtFormat.RGBA8,
            scaleFactor = 1.0f
        )
        val pass = PassNode(
            id = "rt_read",
            stageKind = PassStageKind.CUSTOM_PASS,
            templateId = "post.grain@1",
            reads = listOf("\$rt:input"),
            writes = "\$rt:out"
        )
        val post = PostRenderer()
        post.renderCustomPass(
            passNode = pass,
            resolvedParams = emptyMap(),
            effect = emptyEffect(),
            viewportWidth = 64,
            viewportHeight = 64,
            rtPool = pool
        )

        assertEquals("\$rt:input", post.lastResolvedInputSource)
        assertEquals(input.texId, post.lastResolvedInputTextureId)
    }

    @Test
    fun renderGraph_forwardsExplicitResourcesToTheCustomPass() {
        val effect = customPassEffect(CAMERA)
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
            cameraColorTextureId = 111,
            sceneColorTexId = 222
        )

        assertEquals(CAMERA, graph.post.lastResolvedInputSource)
        assertEquals(111, graph.post.lastResolvedInputTextureId)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. `$scene` is pool-owned with a depth attachment
    // ---------------------------------------------------------------------------------------------

    @Test
    fun sceneTarget_isPoolOwnedRgba8WithD24() {
        val pool = RtPool()
        val scene = pool.acquireNamed(
            name = SCENE,
            baseWidth = 64,
            baseHeight = 64,
            format = RtPool.RtFormat.RGBA8,
            scaleFactor = 1.0f,
            withDepth = true
        )

        assertEquals(64, scene.width)
        assertEquals(64, scene.height)
        assertTrue("The scene target must request depth", scene.withDepth)
        assertEquals("RGBA8 colour + D24 depth", 64L * 64L * 4L * 2L, scene.byteSize)
        assertNotNull(pool.getNamedTarget(SCENE))

        pool.releaseNamed(SCENE)
        assertNull(pool.getNamedTarget(SCENE))
        assertEquals(0, pool.totalAllocatedTargets)
    }

    @Test
    fun releaseNamed_leavesOtherPersistentTargetsIntact() {
        val pool = RtPool()
        pool.acquireNamed(SCENE, 64, 64, RtPool.RtFormat.RGBA8, 1.0f, withDepth = true)
        val other = pool.acquireNamed("\$rt:beauty", 64, 64, RtPool.RtFormat.RGBA8, 1.0f)
        assertEquals(2, pool.totalAllocatedTargets)

        pool.releaseNamed(SCENE)

        assertEquals(1, pool.totalAllocatedTargets)
        assertNull(pool.getNamedTarget(SCENE))
        assertEquals(other.texId, pool.getNamedTarget("\$rt:beauty")?.texId)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun emptyEffect(): CompiledEffect = Compiler.compile(
        JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r1_2.empty",
              "name": "R1.2 empty",
              "version": "1.0.0",
              "nodes": []
            }
            """.trimIndent()
        ),
        File(".")
    )

    private fun customPassEffect(readRef: String): CompiledEffect = Compiler.compile(
        JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r1_2.pass",
              "name": "R1.2 custom pass",
              "version": "1.0.0",
              "nodes": [],
              "passes": [
                { "id": "camera_read", "stage": "custom", "template": "post.grain@1",
                  "reads": ["$readRef"], "writes": "${'$'}rt:out", "scale": 1.0,
                  "params": { "amount": 0.5 } }
              ]
            }
            """.trimIndent()
        ),
        File(".")
    )

    private fun trackingFaceState(): FaceState {
        val landmarks = FloatArray(478 * 3)
        for (i in 0 until 478) {
            landmarks[i * 3] = 0.5f + (i % 11 - 5) * 0.01f
            landmarks[i * 3 + 1] = 0.5f + (i % 7 - 3) * 0.01f
            landmarks[i * 3 + 2] = -0.02f
        }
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
