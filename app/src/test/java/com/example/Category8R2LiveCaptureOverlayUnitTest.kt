package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.Matrix
import com.example.engine.photo.OffscreenRenderer
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.RenderGraph
import com.example.engine.render.SingleSceneCompositionSurface
import com.example.engine.render.TransparentOverlayCompositionSurface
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
 * Category 8 R2.1 — Live / Capture / Overlay target separation.
 *
 * R2.1 splits overlay content from the Capture/Live scene:
 * - the scene target renders with `renderOverlayNodes = false`;
 * - overlay nodes render into a display-only target via `RenderGraph.renderOverlayOnly`;
 * - still capture (`OffscreenRenderer.renderToPhoto`) uses Capture semantics and excludes overlay;
 * - Path A keeps the combined pass; Path B declares the separation.
 *
 * The actual GPU FBO composite is device-level; these JVM tests pin the target contract and the
 * node routing. Device golden gates are recorded in `docs/category8_r2_live_capture_overlay.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R2LiveCaptureOverlayUnitTest {

    // ---------------------------------------------------------------------------------------------
    // 1. Render-graph capture/Live split
    // ---------------------------------------------------------------------------------------------

    @Test
    fun capturePass_skipsOverlayNodesButKeepsTheStage() {
        val (effect, evaluator, faceState) = prepared()
        val graph = RenderGraph()

        graph.render(effect, faceState, evaluator, 540, 960, renderOverlayNodes = false)

        assertEquals(0, graph.lastRenderedOverlayCount)
        assertEquals(listOf("face_prop"), graph.lastRenderedNodeIds)
        assertTrue(
            "The OVERLAY_NODES stage stays in the pass order; only its draws are suppressed",
            graph.lastPassOrder.contains(RenderGraph.RenderPass.OVERLAY_NODES)
        )
        assertTrue(
            "The pass graph still executes the overlay stage",
            graph.lastExecutedPassNodeIds.contains("overlay_nodes")
        )
    }

    @Test
    fun overlayOnlyPass_rendersOnlyOverlayNodesAfterCapture() {
        val (effect, evaluator, faceState) = prepared()
        val graph = RenderGraph()

        graph.render(effect, faceState, evaluator, 540, 960, renderOverlayNodes = false)
        val count = graph.renderOverlayOnly(effect, faceState, evaluator, 540, 960)

        assertEquals(1, count)
        assertEquals(1, graph.lastRenderedOverlayCount)
        assertEquals(listOf("face_prop", "hint_overlay"), graph.lastRenderedNodeIds)
    }

    @Test
    fun overlayOnlyPass_respectsCameraLayerSelection() {
        val manifest = baseManifest(
            renderGraph = """
            { "layers": ["default", "hud"],
              "cameras": [ { "id": "main", "layers": ["default"], "target": "$SCENE" } ] }
            """
        ).apply {
            getJSONArray("nodes").getJSONObject(1).put("layer", "hud")
        }
        val effect = Compiler.compile(manifest, File("."))
        val evaluator = SceneEvaluator()
        val faceState = trackingFaceState()
        effect.signalBus.evaluate(faceState, 0.5f)
        evaluator.evaluate(effect, faceState, effect.propertySlots)

        val graph = RenderGraph()
        assertEquals(0, graph.renderOverlayOnly(effect, faceState, evaluator, 540, 960))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Still capture uses Capture semantics
    // ---------------------------------------------------------------------------------------------

    @Test
    fun stillCapture_excludesOverlayInBothCpuAndGraphPaths() {
        val manifest = baseManifest()
        val basePhoto = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(120, 120, 120))
        }

        // CPU fallback path used by renderToPhoto.
        val cpuEffect = Compiler.compile(manifest, File("."))
        val cpuEvaluator = SceneEvaluator()
        val cpuFace = trackingFaceState(imageWidth = 128, imageHeight = 128)
        cpuEffect.signalBus.evaluate(cpuFace, 0.5f)
        cpuEffect.behaviorRunner.step(0.016f, cpuEffect.signalBus, cpuFace, cpuEffect.propertySlots, 500L)
        cpuEvaluator.evaluate(cpuEffect, cpuFace, cpuEffect.propertySlots)
        val offscreen = OffscreenRenderer()
        val result = offscreen.renderToPhoto(
            baseBitmap = basePhoto,
            effect = cpuEffect,
            faceState = cpuFace,
            evaluator = cpuEvaluator,
            forceCpuFallback = true
        )
        assertNotNull(result.bitmap)
        assertFalse(offscreen.lastPhotoStageOrder.contains("OVERLAY_NODES"))
        assertFalse(offscreen.lastRenderedNodeIds.contains("hint_overlay"))

        // Direct live CPU composition keeps the overlay.
        val liveEffect = Compiler.compile(manifest, File("."))
        val liveEvaluator = SceneEvaluator()
        val liveFace = trackingFaceState(imageWidth = 128, imageHeight = 128)
        liveEffect.signalBus.evaluate(liveFace, 0.5f)
        liveEffect.behaviorRunner.step(
            0.016f, liveEffect.signalBus, liveFace, liveEffect.propertySlots, 500L
        )
        liveEvaluator.evaluate(liveEffect, liveFace, liveEffect.propertySlots)
        val liveOffscreen = OffscreenRenderer()
        val liveOut = liveOffscreen.renderCpuFallback(
            baseBitmap = basePhoto,
            effect = liveEffect,
            faceState = liveFace,
            evaluator = liveEvaluator
        )
        assertNotNull(liveOut.bitmap)
        assertTrue(liveOffscreen.lastPhotoStageOrder.contains("OVERLAY_NODES"))
        assertTrue(liveOffscreen.lastRenderedNodeIds.contains("hint_overlay"))
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Target plan
    // ---------------------------------------------------------------------------------------------

    @Test
    fun pathB_separatesOverlayTargetAndPathADoesNot() {
        assertTrue(SingleSceneCompositionSurface().separatesOverlayTarget)
        assertFalse(TransparentOverlayCompositionSurface().separatesOverlayTarget)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private val SCENE = "\$scene"

    private fun prepared(): Triple<CompiledEffect, SceneEvaluator, FaceState> {
        val manifest = baseManifest()
        assertTrue(PackageValidator.validateManifest(manifest).isValid)
        val effect = Compiler.compile(manifest, File("."))
        val evaluator = SceneEvaluator()
        val faceState = trackingFaceState()
        effect.signalBus.evaluate(faceState, 0.5f)
        effect.behaviorRunner.step(0.016f, effect.signalBus, faceState, effect.propertySlots, 500L)
        evaluator.evaluate(effect, faceState, effect.propertySlots)
        return Triple(effect, evaluator, faceState)
    }

    private fun trackingFaceState(imageWidth: Int = 540, imageHeight: Int = 960): FaceState {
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
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            isFrontCamera = true
        )
    }

    private fun baseManifest(renderGraph: String? = null): JSONObject {
        val json = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r2",
              "name": "Category 8 R2",
              "version": "1.0.0",
              "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
              "materials": {
                "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } }
              },
              "nodes": [
                { "id": "face_prop", "type": "sprite", "anchor": "eye_left",
                  "material": "mat", "asset": "tex", "renderOrder": 0 },
                { "id": "hint_overlay", "type": "overlay",
                  "material": "mat", "asset": "tex", "renderOrder": 10 }
              ]
            }
            """.trimIndent()
        )
        if (renderGraph != null) {
            json.put("renderGraph", JSONObject(renderGraph.trimIndent()))
        }
        return json
    }
}
