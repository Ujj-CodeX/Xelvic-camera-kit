package com.example

import android.opengl.Matrix
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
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
 * Category 8 R1.3b — per-camera post.
 *
 * A non-scene camera's layer-filtered post nodes run after its content, into its own target. The
 * canonical POST_NODES stage remains the scene camera's post. Per-camera overlay was deferred here
 * and is delivered by R1.3d — see [Category8R1_3dPerCameraOverlayUnitTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R1_3bPerCameraPostUnitTest {

    private companion object {
        const val SCENE = "\$scene"
    }

    @Test
    fun nonSceneCamera_runsOnlyItsLayerPostIntoItsOwnTarget() {
        val manifest = perCameraPostManifest()
        val validation = PackageValidator.validateManifest(manifest)
        assertTrue("reason=${validation.errorReason}", validation.isValid)

        val effect = compile(manifest)
        val evaluator = SceneEvaluator()
        val faceState = trackingFaceState()
        effect.signalBus.evaluate(faceState, 0.5f)
        evaluator.evaluate(effect, faceState, effect.propertySlots)

        val graph = RenderGraph()
        graph.render(effect, faceState, evaluator, 64, 64)

        val byCamera = graph.lastCameraPostRecords.associateBy { it.cameraId }
        assertEquals(
            "Only the ui layer's post nodes may run on ui_cam, in renderOrder",
            listOf("ui_post_early", "ui_post_late"),
            byCamera.getValue("ui_cam").executedNodeIds
        )
        assertEquals(
            "The scene camera keeps only its own post node",
            listOf("scene_post"),
            byCamera.getValue("main_cam").executedNodeIds
        )

        // Content routing is unchanged: ui content stays in the prepass, scene content in the scene.
        assertEquals(listOf("ui_prop"), graph.lastPrepassRenderedNodeIds)
        assertTrue(graph.lastRenderedNodeIds.contains("default_prop"))
        assertTrue(graph.lastRenderedNodeIds.contains("scene_post"))
        assertFalse(graph.lastRenderedNodeIds.contains("ui_post_early"))
        assertFalse(graph.lastRenderedNodeIds.contains("ui_post_late"))

        // The public post telemetry reflects the scene stage (executed last), not the prepass.
        assertEquals(
            listOf("scene_post"),
            graph.post.lastExecutedPasses.map { it.nodeId }
        )
    }

    @Test
    fun overlayOnNoCameraLayer_failsClosed() {
        // R1.3d: a ui-layer overlay now renders on ui_cam, into that camera's own target.
        val uiOverlay = PackageValidator.validateManifest(
            perCameraPostManifest(withOverlay = true, overlayLayer = "ui")
        )
        assertTrue("reason=${uiOverlay.errorReason}", uiOverlay.isValid)

        // A scene-layer overlay remains valid display-only content.
        val sceneOverlay = PackageValidator.validateManifest(
            perCameraPostManifest(withOverlay = true, overlayLayer = "default")
        )
        assertTrue("reason=${sceneOverlay.errorReason}", sceneOverlay.isValid)

        // No camera selects this layer, so the overlay would be dropped without a signal.
        val orphan = PackageValidator.validateManifest(
            perCameraPostManifest(withOverlay = true, overlayLayer = "ghost")
        )
        assertFalse("An overlay no camera selects must fail closed", orphan.isValid)
        assertTrue(
            "Expected the not-selected message, was: ${orphan.errorReason}",
            orphan.errorReason?.contains("not selected by any camera") == true
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun compile(manifest: JSONObject): CompiledEffect = Compiler.compile(manifest, File("."))

    private fun perCameraPostManifest(
        withOverlay: Boolean = false,
        overlayLayer: String = "ui"
    ): JSONObject {
        val overlayNode = if (withOverlay) {
            """,
            { "id": "ui_overlay", "type": "overlay", "asset": "tex", "material": "mat",
              "layer": "$overlayLayer", "renderOrder": 60 }"""
        } else {
            ""
        }
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r1_3b",
              "name": "R1.3b per-camera post",
              "version": "1.0.0",
              "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
              "materials": {
                "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } }
              },
              "nodes": [
                { "id": "default_prop", "type": "sprite", "anchor": "eye_left",
                  "material": "mat", "asset": "tex", "renderOrder": 0 },
                { "id": "ui_prop", "type": "sprite", "anchor": "eye_right",
                  "material": "mat", "asset": "tex", "renderOrder": 1, "layer": "ui" },
                { "id": "scene_post", "type": "post", "effect": "colorGrade",
                  "params": { "warmth": 0.2, "intensity": 0.8 }, "renderOrder": 20 },
                { "id": "ui_post_late", "type": "post", "effect": "colorGrade",
                  "params": { "warmth": 0.1, "intensity": 0.5 }, "renderOrder": 50, "layer": "ui" },
                { "id": "ui_post_early", "type": "post", "effect": "colorGrade",
                  "params": { "warmth": -0.1, "intensity": 0.5 }, "renderOrder": 5, "layer": "ui" }$overlayNode
              ],
              "renderGraph": {
                "layers": ["default", "ui", "ghost"],
                "renderTargets": [
                  { "id": "ui_rt", "format": "rgba8", "resolutionScale": 1.0,
                    "depthBuffer": "forceOn", "clearColor": "color" }
                ],
                "cameras": [
                  { "id": "ui_cam", "type": "orthographic", "layers": ["ui"],
                    "target": "ui_rt", "renderOrder": 0, "clearColor": "color",
                    "near": 0.1, "far": 100.0, "orthographicSize": 4.0 },
                  { "id": "main_cam", "layers": ["default"], "target": "$SCENE", "renderOrder": 1 }
                ],
                "scene": { "live": "$SCENE", "capture": "$SCENE", "overlay": "$SCENE" }
              }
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