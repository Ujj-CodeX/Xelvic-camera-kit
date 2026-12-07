package com.example

import android.opengl.Matrix
import com.example.engine.pkg.Compiler
import com.example.engine.render.RenderGraph
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.FaceRenderInstance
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
 * Category 8 R1.3c — additional-face non-scene prepass.
 *
 * Each non-scene camera renders every visible face (primary + additional shared-effect instances)
 * into its own target, with per-face masks/geometry/occluders and layer filtering. The face cap is
 * `MultiFaceSupport.MAX_SUPPORTED_FACES`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R1_3cAdditionalFacePrepassUnitTest {

    private companion object {
        const val SCENE = "\$scene"
    }

    @Test
    fun nonSceneCamera_rendersEveryVisibleFaceIntoItsTarget() {
        val effect = compile(faceManifest())
        val primaryEvaluator = SceneEvaluator()
        val primary = trackingFaceState(faceIndex = 0)
        effect.signalBus.evaluate(primary, 0.5f)
        primaryEvaluator.evaluate(effect, primary, effect.propertySlots)

        val second = trackingFaceState(faceIndex = 1)
        val secondEvaluator = SceneEvaluator()
        secondEvaluator.evaluate(effect, second, effect.propertySlots)
        val third = trackingFaceState(faceIndex = 1)
        val thirdEvaluator = SceneEvaluator()
        thirdEvaluator.evaluate(effect, third, effect.propertySlots)

        val graph = RenderGraph()
        graph.render(
            effect = effect,
            faceState = primary,
            evaluator = primaryEvaluator,
            viewportWidth = 64,
            viewportHeight = 64,
            additionalInstances = listOf(
                FaceRenderInstance(effect, second, secondEvaluator),
                // Beyond the engine's multi-face cap; must be ignored, not partially rendered.
                FaceRenderInstance(effect, third, thirdEvaluator)
            )
        )

        val records = graph.lastPrepassFaceRecords
        assertEquals("Primary + one additional face (cap 2)", 2, records.size)
        assertEquals(listOf(0, 1), records.map { it.faceOrder })
        assertEquals(listOf(0, 1), records.map { it.faceIndex })
        assertEquals(2, graph.lastPrepassFaceRenderCount)

        for (record in records) {
            assertEquals("ui_cam", record.cameraId)
            assertEquals(
                listOf("ui_face", "ui_occluder", "ui_prop"),
                record.renderedNodeIds
            )
            assertFalse("default-layer nodes must not leak into the ui camera", record.renderedNodeIds.contains("default_prop"))
        }

        // Both faces exercised the dynamic face-mesh path (one upload/draw call each).
        assertEquals(2, graph.faceMesh.renderCallCount)

        // Flat telemetry is the concatenation of per-face records.
        assertEquals(
            listOf("ui_face", "ui_occluder", "ui_prop", "ui_face", "ui_occluder", "ui_prop"),
            graph.lastPrepassRenderedNodeIds
        )

        // The scene camera still renders only its own layer.
        assertTrue(graph.lastRenderedNodeIds.contains("default_prop"))
        assertFalse(graph.lastRenderedNodeIds.contains("ui_face"))
    }

    @Test
    fun invisiblePrimary_stillRendersVisibleAdditionalFace() {
        val effect = compile(faceManifest())
        val evaluator = SceneEvaluator()
        val invisiblePrimary = trackingFaceState(faceIndex = 0).copy(isVisible = false)
        effect.signalBus.evaluate(invisiblePrimary, 0.5f)
        evaluator.evaluate(effect, invisiblePrimary, effect.propertySlots)

        val second = trackingFaceState(faceIndex = 1)
        val secondEvaluator = SceneEvaluator()
        secondEvaluator.evaluate(effect, second, effect.propertySlots)

        val graph = RenderGraph()
        graph.render(
            effect = effect,
            faceState = invisiblePrimary,
            evaluator = evaluator,
            viewportWidth = 64,
            viewportHeight = 64,
            additionalInstances = listOf(FaceRenderInstance(effect, second, secondEvaluator))
        )

        val record = graph.lastPrepassFaceRecords.single()
        assertEquals("The additional face takes faceOrder 0 when the primary is hidden", 0, record.faceOrder)
        assertEquals(1, record.faceIndex)
        assertEquals(1, graph.lastPrepassFaceRenderCount)
        assertEquals(1, graph.faceMesh.renderCallCount)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun compile(manifest: JSONObject): CompiledEffect = Compiler.compile(manifest, File("."))

    private fun faceManifest(): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "com.xelvic.test.category8.r1_3c",
          "name": "R1.3c additional-face prepass",
          "version": "1.0.0",
          "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
          "materials": {
            "faceMat": { "template": "faceTexture@1", "blend": "alpha",
              "params": { "map": "tex", "opacity": 0.9 } },
            "propMat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } }
          },
          "nodes": [
            { "id": "ui_face", "type": "faceMesh", "layer": "ui", "material": "faceMat",
              "renderOrder": 0 },
            { "id": "ui_occluder", "type": "occluder", "shape": "faceMesh", "pushBackFW": 0.015,
              "layer": "ui", "renderOrder": 1 },
            { "id": "ui_prop", "type": "sprite", "anchor": "eye_right", "material": "propMat",
              "asset": "tex", "layer": "ui", "renderOrder": 2 },
            { "id": "default_prop", "type": "sprite", "anchor": "eye_left", "material": "propMat",
              "asset": "tex", "renderOrder": 3 }
          ],
          "renderGraph": {
            "layers": ["default", "ui"],
            "renderTargets": [
              { "id": "ui_rt", "format": "rgba8", "resolutionScale": 1.0,
                "depthBuffer": "forceOn", "clearColor": "color" }
            ],
            "cameras": [
              { "id": "ui_cam", "layers": ["ui"], "target": "ui_rt", "renderOrder": 0,
                "clearColor": "color" },
              { "id": "main_cam", "layers": ["default"], "target": "$SCENE", "renderOrder": 1 }
            ],
            "scene": { "live": "$SCENE", "capture": "$SCENE", "overlay": "$SCENE" }
          }
        }
        """.trimIndent()
    )

    private fun trackingFaceState(faceIndex: Int): FaceState {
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
            isFrontCamera = true,
            faceIndex = faceIndex
        )
    }
}