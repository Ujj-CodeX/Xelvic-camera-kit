package com.example

import android.opengl.Matrix
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.RenderGraph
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
 * Category 8 R1.2b — multi-camera execution and RT chaining.
 *
 * One camera targets `$scene` and runs post/overlay/custom passes. Additional cameras target
 * declared named RTs, render their layers in a prepass, and a custom pass on the scene camera can
 * read those RTs (`$rt:<id>`) and write `$scene`.
 *
 * Orthographic cameras and per-camera post/overlay remain out of scope (documented).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R1_2bMultiCameraUnitTest {

    private companion object {
        const val SCENE = "\$scene"
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Compiler model
    // ---------------------------------------------------------------------------------------------

    @Test
    fun compiler_selectsSceneCameraAndNonSceneCamerasByTarget() {
        val effect = Compiler.compile(twoCameraManifest(), File("."))
        assertEquals("main_cam", effect.renderResources.sceneCamera.id)
        assertEquals(SCENE, effect.renderResources.sceneCamera.targetId)
        assertEquals(listOf("ui_cam"), effect.renderResources.nonSceneCameras.map { it.id })
        assertEquals("ui_rt", effect.renderResources.nonSceneCameras.single().targetId)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Prepass + RT chaining
    // ---------------------------------------------------------------------------------------------

    @Test
    fun nonSceneCamera_rendersItsLayersIntoTheNamedRt_andScenePassChainsIt() {
        val manifest = twoCameraManifest()
        assertTrue(PackageValidator.validateManifest(manifest).isValid)
        val effect = Compiler.compile(manifest, File("."))
        val evaluator = SceneEvaluator()
        val faceState = trackingFaceState()
        effect.signalBus.evaluate(faceState, 0.5f)
        effect.behaviorRunner.step(0.016f, effect.signalBus, faceState, effect.propertySlots, 500L)
        evaluator.evaluate(effect, faceState, effect.propertySlots)

        val graph = RenderGraph()
        graph.render(effect, faceState, evaluator, 64, 64)

        assertEquals(listOf("ui_prop"), graph.lastPrepassRenderedNodeIds)
        assertEquals(listOf("default_prop", "ui_composite"), graph.lastRenderedNodeIds)

        val uiRt = graph.rtPool.getNamedTarget("\$rt:ui_rt")
        assertNotNull("The non-scene camera target must be leased from the pool", uiRt)
        assertEquals("\$rt:ui_rt", graph.post.lastResolvedInputSource)
        assertEquals(uiRt!!.texId, graph.post.lastResolvedInputTextureId)
    }

    @Test
    fun sceneCamera_doesNotRenderNonSceneLayersAndViceVersa() {
        val effect = Compiler.compile(twoCameraManifest(), File("."))
        val evaluator = SceneEvaluator()
        val faceState = trackingFaceState()
        effect.signalBus.evaluate(faceState, 0.5f)
        evaluator.evaluate(effect, faceState, effect.propertySlots)

        val graph = RenderGraph()
        graph.render(effect, faceState, evaluator, 64, 64)

        assertFalse(graph.lastRenderedNodeIds.contains("ui_prop"))
        assertFalse(graph.lastPrepassRenderedNodeIds.contains("default_prop"))
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Fail-closed camera graph validation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun validator_rejectsNoSceneCameraOrMultipleSceneCameras() {
        assertFails(
            twoCameraManifest(
                cameras = """
                [ { "id": "a", "layers": ["ui"], "target": "ui_rt", "clearColor": "color" },
                  { "id": "b", "layers": ["ui"], "target": "ui_rt", "clearColor": "color" } ]
                """
            ),
            "exactly one camera targeting"
        )
        assertFails(
            twoCameraManifest(
                cameras = """
                [ { "id": "a", "layers": ["default"], "target": "$SCENE" },
                  { "id": "b", "layers": ["ui"], "target": "$SCENE" } ]
                """
            ),
            "exactly one camera targeting"
        )
    }

    @Test
    fun validator_rejectsUndeclaredCameraTargetAndR8Target() {
        assertFails(
            twoCameraManifest(
                cameras = """
                [ { "id": "a", "layers": ["ui"], "target": "missing", "clearColor": "color" },
                  { "id": "main", "layers": ["default"], "target": "$SCENE" } ]
                """
            ),
            "undeclared render target"
        )
        assertFails(
            twoCameraManifest(
                renderTargets = """
                [ { "id": "ui_rt", "format": "r8", "depthBuffer": "forceOn", "clearColor": "color" } ]
                """
            ),
            "must be an rgba8 colour target"
        )
    }

    @Test
    fun validator_rejectsNonSceneCameraBackgroundClearAndCameraBudget() {
        assertFails(
            twoCameraManifest(
                cameras = """
                [ { "id": "ui", "layers": ["ui"], "target": "ui_rt", "clearColor": "background" },
                  { "id": "main", "layers": ["default"], "target": "$SCENE" } ]
                """
            ),
            "non-scene camera"
        )
        val cameras = (0..4).joinToString(",") { i ->
            if (i == 0) {
                """{ "id": "main", "layers": ["default"], "target": "$SCENE" }"""
            } else {
                """{ "id": "c$i", "layers": ["ui"], "target": "ui_rt", "clearColor": "color" }"""
            }
        }
        assertFails(twoCameraManifest(cameras = "[$cameras]"), "R1.2b limit")
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun assertFails(manifest: JSONObject, fragment: String) {
        val result = PackageValidator.validateManifest(manifest)
        assertFalse("Expected failure for '$fragment'", result.isValid)
        assertTrue(
            "Error must contain '$fragment', was: ${result.errorReason}",
            result.errorReason!!.contains(fragment)
        )
    }

    private fun twoCameraManifest(
        cameras: String = """
            [ { "id": "ui_cam", "layers": ["ui"], "target": "ui_rt", "renderOrder": 0, "clearColor": "color" },
              { "id": "main_cam", "layers": ["default"], "target": "$SCENE", "renderOrder": 1 } ]
        """,
        renderTargets: String = """
            [ { "id": "ui_rt", "format": "rgba8", "resolutionScale": 1.0,
                "depthBuffer": "forceOn", "clearColor": "color" } ]
        """
    ): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "com.xelvic.test.category8.r1_2b",
          "name": "R1.2b multi-camera",
          "version": "1.0.0",
          "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
          "materials": {
            "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } }
          },
          "nodes": [
            { "id": "default_prop", "type": "sprite", "anchor": "eye_left",
              "material": "mat", "asset": "tex", "renderOrder": 0 },
            { "id": "ui_prop", "type": "sprite", "anchor": "eye_right",
              "material": "mat", "asset": "tex", "renderOrder": 1, "layer": "ui" }
          ],
          "renderGraph": {
            "layers": ["default", "ui"],
            "renderTargets": $renderTargets,
            "cameras": $cameras,
            "scene": { "live": "$SCENE", "capture": "$SCENE", "overlay": "$SCENE" }
          },
          "passes": [
            { "id": "camera_frame", "stage": "camera_frame" },
            { "id": "clear_depth", "stage": "clear_depth" },
            { "id": "opaque_nodes", "stage": "opaque_nodes" },
            { "id": "transparent_nodes", "stage": "transparent_nodes" },
            { "id": "ui_composite", "stage": "custom", "template": "post.grain@1",
              "reads": ["${'$'}rt:ui_rt"], "writes": "$SCENE", "scale": 1.0,
              "params": { "amount": 0.5 } },
            { "id": "final_output", "stage": "final_output" }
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
