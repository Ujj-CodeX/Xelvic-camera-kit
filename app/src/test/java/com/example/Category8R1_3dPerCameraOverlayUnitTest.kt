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
 * Category 8 R1.3d — per-camera overlay.
 *
 * Completes the R1.3b deferral: an `overlay` node renders into every camera that selects its layer.
 * The scene camera keeps the canonical `OVERLAY_NODES` stage (routed to the display-only overlay
 * target when the composition surface supplies one); a named-RT camera renders its overlays last in
 * its own chain, into its own target. An overlay no camera selects fails closed at the validator.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R1_3dPerCameraOverlayUnitTest {

    private companion object {
        const val SCENE = "\$scene"
        const val RT_UI = "\$rt:ui"
    }

    @Test
    fun overlay_isAcceptedWhenAnyCameraSelectsItsLayer() {
        assertTrue(
            "ui-layer overlay is rendered by ui_cam",
            PackageValidator.validateManifest(overlayManifest()).isValid
        )

        val orphan = PackageValidator.validateManifest(overlayManifest(overlayLayer = "ghost"))
        assertFalse("An overlay no camera selects must fail closed", orphan.isValid)
        assertTrue(
            "Expected the not-selected message, was: ${orphan.errorReason}",
            orphan.errorReason?.contains("not selected by any camera") == true
        )

        // With no `cameras` block the implicit scene camera selects `default` only.
        val implicit = PackageValidator.validateManifest(
            overlayManifest(includeCameras = false, overlayLayer = "ui")
        )
        assertFalse(implicit.isValid)
        assertTrue(
            "Expected the not-selected message, was: ${implicit.errorReason}",
            implicit.errorReason?.contains("not selected by any camera") == true
        )
    }

    @Test
    fun nonSceneCamera_rendersItsOverlayNodesLastIntoItsOwnTarget() {
        val graph = render(overlayManifest())

        val byCamera = graph.lastCameraOverlayRecords.associateBy { it.cameraId }
        assertEquals(
            "ui_cam renders every overlay on a layer it selects, in renderOrder",
            listOf("ui_overlay", "shared_overlay"),
            byCamera.getValue("ui_cam").executedNodeIds
        )
        assertEquals(
            "The scene camera renders only the shared overlay through OVERLAY_NODES",
            listOf("shared_overlay"),
            byCamera.getValue("main_cam").executedNodeIds
        )
        assertEquals(
            "Prepass cameras are recorded before the scene camera",
            listOf("ui_cam", "main_cam"),
            graph.lastCameraOverlayRecords.map { it.cameraId }
        )

        // Per-camera post still runs before the overlays, and only on its own layer.
        val postByCamera = graph.lastCameraPostRecords.associateBy { it.cameraId }
        assertEquals(listOf("ui_post"), postByCamera.getValue("ui_cam").executedNodeIds)

        // Content routing is unchanged; overlay nodes are screen-space, not per face.
        assertEquals(listOf("ui_prop", "ui_overlay", "shared_overlay"), graph.lastPrepassRenderedNodeIds)
        assertEquals(1, graph.lastRenderedOverlayCount)
        assertTrue(graph.lastRenderedNodeIds.contains("shared_overlay"))
        assertFalse(
            "The ui-only overlay must not leak into the scene output",
            graph.lastRenderedNodeIds.contains("ui_overlay")
        )
    }

    @Test
    fun sceneCameraOverlay_staysInTheDisplayStage() {
        val graph = render(overlayManifest())

        // `lastRenderedOverlayCount` remains the scene stage's count only.
        assertEquals(1, graph.lastRenderedOverlayCount)
        val sceneRecord = graph.lastCameraOverlayRecords.first { it.cameraId == "main_cam" }
        assertEquals(listOf("shared_overlay"), sceneRecord.executedNodeIds)
    }

    @Test
    fun cameraWithoutSelectedOverlay_recordsNothing() {
        val graph = render(overlayManifest(includeOverlays = false))
        assertTrue(
            "No overlay on any selected layer: no overlay records",
            graph.lastCameraOverlayRecords.isEmpty()
        )
        assertEquals(0, graph.lastRenderedOverlayCount)
    }

    @Test
    fun customPassWritingANamedCameraTarget_keepsItsTargetContract() {
        // Custom passes were never fail-closed for non-scene cameras: `renderCustomPass` resolves a
        // `$rt:<name>` write by name. R1.3d only documents and pins that contract.
        val manifest = customPassManifest()
        assertTrue("reason=${PackageValidator.validateManifest(manifest).errorReason}",
            PackageValidator.validateManifest(manifest).isValid)

        val graph = render(manifest)
        val executed = graph.lastExecutedPassRecords.firstOrNull { it.passId == "ui_blur" }
        assertEquals("The custom pass must execute", "ui_blur", executed?.passId)
        assertEquals("\$rt:ui", executed?.writes)
        assertEquals(
            "The write target is resolved by RT name, not by whichever camera is current",
            "\$rt:ui",
            graph.post.lastResolvedWriteSource
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun compile(manifest: JSONObject): CompiledEffect = Compiler.compile(manifest, File("."))

    private fun render(manifest: JSONObject, size: Int = 64): RenderGraph {
        val effect = compile(manifest)
        val evaluator = SceneEvaluator()
        val faceState = trackingFaceState()
        effect.signalBus.evaluate(faceState, 0.5f)
        evaluator.evaluate(effect, faceState, effect.propertySlots)
        val graph = RenderGraph()
        graph.render(effect, faceState, evaluator, size, size)
        return graph
    }

    private fun overlayManifest(
        overlayLayer: String = "ui",
        includeCameras: Boolean = true,
        includeOverlays: Boolean = true
    ): JSONObject {
        val overlayNodes = if (includeOverlays) {
            """,
                { "id": "ui_overlay", "type": "overlay", "asset": "tex", "material": "mat",
                  "layer": "$overlayLayer", "renderOrder": 60 },
                { "id": "shared_overlay", "type": "overlay", "asset": "tex", "material": "mat",
                  "layer": "shared", "renderOrder": 70 }"""
        } else {
            ""
        }
        val cameras = if (includeCameras) {
            """,
                "cameras": [
                  { "id": "ui_cam", "type": "orthographic", "layers": ["ui", "shared"],
                    "target": "ui_rt", "renderOrder": 0, "clearColor": "color",
                    "near": 0.1, "far": 100.0, "orthographicSize": 4.0 },
                  { "id": "main_cam", "layers": ["default", "shared"],
                    "target": "$SCENE", "renderOrder": 1 }
                ]"""
        } else {
            ""
        }
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r1_3d",
              "name": "R1.3d per-camera overlay",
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
                { "id": "ui_post", "type": "post", "effect": "colorGrade",
                  "params": { "warmth": 0.1, "intensity": 0.5 }, "renderOrder": 50, "layer": "ui" }$overlayNodes
              ],
              "renderGraph": {
                "layers": ["default", "ui", "shared", "ghost"],
                "renderTargets": [
                  { "id": "ui_rt", "format": "rgba8", "resolutionScale": 1.0,
                    "depthBuffer": "forceOn", "clearColor": "color" }
                ]$cameras
              }
            }
            """.trimIndent()
        )
    }

    private fun customPassManifest(): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "com.xelvic.test.category8.r1_3d.custom",
          "name": "R1.3d custom pass target",
          "version": "1.0.0",
          "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
          "materials": {
            "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } }
          },
          "nodes": [
            { "id": "ui_prop", "type": "sprite", "anchor": "eye_right",
              "material": "mat", "asset": "tex", "renderOrder": 1, "layer": "ui" }
          ],
          "passes": [
            { "id": "ui_blur", "stage": "custom", "template": "post.grain@1",
              "reads": ["$RT_UI"], "writes": "$RT_UI",
              "params": { "intensity": 0.5 } }
          ],
          "renderGraph": {
            "layers": ["default", "ui"],
            "renderTargets": [
              { "id": "ui_rt", "format": "rgba8", "resolutionScale": 1.0,
                "depthBuffer": "forceOn", "clearColor": "color" }
            ],
            "cameras": [
              { "id": "ui_cam", "type": "orthographic", "layers": ["ui"],
                "target": "ui_rt", "renderOrder": 0, "clearColor": "color",
                "near": 0.1, "far": 100.0, "orthographicSize": 4.0 },
              { "id": "main_cam", "layers": ["default"], "target": "$SCENE", "renderOrder": 1 }
            ]
          }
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