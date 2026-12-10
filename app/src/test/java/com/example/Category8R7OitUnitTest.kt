package com.example

import android.opengl.Matrix
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.OitPolicy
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
 * Category 8 R7 — four-layer order-independent transparency (depth peeling).
 *
 * Covers the opt-in config/validator/capability surface, the layer/blend/node eligibility rules,
 * the CPU mirror of the peel discard test (layer assignment), and the RenderGraph gate that keeps
 * OIT-off byte-identical to the R0 renderOrder+z sort.
 *
 * Device gates: peel correctness on hardware (overlapping translucent props resolving
 * order-independently), layer-target bandwidth, and the OIT-off golden comparison.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R7OitUnitTest {

    private companion object {
        const val SCENE = "\$scene"
        const val PROPS = "props"
    }

    @Test
    fun oit_parsesValidatesAndAdvertises() {
        val effect = compile(oitManifest())
        val camera = effect.renderResources.sceneCamera
        assertEquals(setOf(PROPS), camera.oitLayers)
        assertTrue(OitPolicy.isRequested(camera))
        assertTrue(PackageValidator.validateManifest(oitManifest()).isValid)
        assertTrue(CapabilityRegistry.isFeatureSupported("render.oit@1"))

        // An explicit empty array means "off", not "all layers".
        val empty = compile(oitManifest(oitLayers = emptyList()))
        assertTrue(PackageValidator.validateManifest(oitManifest(oitLayers = emptyList())).isValid)
        assertTrue(empty.renderResources.sceneCamera.oitLayers.isEmpty())
        assertFalse(OitPolicy.isRequested(empty.renderResources.sceneCamera))
    }

    @Test
    fun oitValidatorFailsClosedOnUnsupportedCombinations() {
        assertFails(oitManifest(depthTexture = false), "requires depthTexture")
        assertFails(oitManifest(withCustomPass = true), "canonical")
        assertFails(oitManifest(layerCount = 5), "above the 4-layer cap")
        assertFails(oitManifest(oitLayers = listOf(PROPS, PROPS)), "duplicates layer")
        assertFails(oitManifest(oitLayers = listOf("")) , "must be a non-empty layer name")
        assertFails(oitManifest(oitLayers = listOf("ghost")), "references undeclared layer")
        assertFails(
            oitManifest(oitLayers = listOf("default"), cameraLayers = listOf(PROPS)),
            "does not render"
        )
        assertFails(oitManifest(depthMode = "log"), "cannot be combined with depthMode 'log'")
        assertFails(
            oitManifest(antialiasing = "msaa"),
            "cannot be combined with MSAA"
        )
        // Declaring the layer count on a non-scene camera is rejected before anything is peeled.
        assertFails(oitManifest(cameraTarget = "ui_rt"), "only supported on")
    }

    @Test
    fun oitPolicy_peelsOnlySelectedLayersWithOrderDependentBlends() {
        val camera = compile(oitManifest()).renderResources.sceneCamera
        val oitLayers = camera.oitLayers

        assertTrue(OitPolicy.isEligibleNode("model", "alpha", PROPS, oitLayers))
        assertTrue(OitPolicy.isEligibleNode("sprite", null, PROPS, oitLayers))
        assertTrue(OitPolicy.isEligibleNode("model", "premultiplied", PROPS, oitLayers))

        assertFalse(
            "additive keeps its blend equation, so it stays in the sorted pass",
            OitPolicy.isEligibleNode("model", "additive", PROPS, oitLayers)
        )
        assertFalse(OitPolicy.isEligibleNode("model", "multiply", PROPS, oitLayers))
        assertFalse(OitPolicy.isEligibleNode("model", "screen", PROPS, oitLayers))
        assertFalse(OitPolicy.isEligibleNode("model", "softLight", PROPS, oitLayers))

        assertFalse(
            "a prop outside the camera's oitLayers keeps the sorted pass",
            OitPolicy.isEligibleNode("model", "alpha", "default", oitLayers)
        )
        assertFalse(
            "face mesh is an overlay surface with no peel variant",
            OitPolicy.isEligibleNode("faceMesh", "alpha", PROPS, oitLayers)
        )
        assertFalse(OitPolicy.isEligibleNode("overlay", "alpha", PROPS, oitLayers))
        assertFalse(
            "an empty opt-in peels nothing",
            OitPolicy.isEligibleNode("model", "alpha", PROPS, emptySet())
        )
    }

    @Test
    fun oitPolicy_assignsNearestSurfaceFirstWithoutRepeeling() {
        // Three translucent surfaces over one opaque pixel, given in near-to-far window depth.
        val surfaces = listOf(0.20f, 0.50f, 0.80f)
        val opaqueDepth = 0.90f

        assertTrue("pass 0 peels nearer than the opaque depth", OitPolicy.keepFragment(0, 0.20f, opaqueDepth))
        assertFalse("a surface at/beyond the opaque depth is not peeled", OitPolicy.keepFragment(0, 0.90f, opaqueDepth))
        assertFalse(
            "bias keeps a coplanar translucent surface with the opaque geometry",
            OitPolicy.keepFragment(0, opaqueDepth - 5e-6f, opaqueDepth)
        )

        var previous = opaqueDepth
        val assigned = ArrayList<Float>()
        for (pass in 0 until OitPolicy.MAX_LAYERS) {
            val kept = surfaces.filter { OitPolicy.keepFragment(pass, it, previous) }
            if (kept.isEmpty()) break
            val layer = kept.min()
            assigned.add(layer)
            previous = layer
        }
        assertEquals(
            "peel order is nearest to farthest, one surface per layer",
            surfaces,
            assigned
        )

        assertFalse(
            "an already-peeled surface is not peeled again into the next layer",
            OitPolicy.keepFragment(1, surfaces[0], surfaces[0])
        )
        assertTrue(
            "a strictly farther surface is peeled into the next layer",
            OitPolicy.keepFragment(1, surfaces[1], surfaces[0])
        )
        assertFalse(
            "a nearer surface belongs to an earlier layer",
            OitPolicy.keepFragment(1, opaqueDepth - 0.1f, opaqueDepth)
        )
    }

    @Test
    fun oitLayerBudget_isCappedAtFour() {
        assertEquals(0, OitPolicy.resolveLayerCount(0))
        assertEquals(1, OitPolicy.resolveLayerCount(1))
        assertEquals(4, OitPolicy.resolveLayerCount(4))
        assertEquals(4, OitPolicy.resolveLayerCount(9))
        assertEquals(0, OitPolicy.resolveLayerCount(-3))
    }

    @Test
    fun renderGraph_activatesOitOnlyWithExplicitCameraAndSceneDepth() {
        val effect = compile(oitManifest())
        val evaluator = SceneEvaluator()
        val face = trackingFaceState()
        effect.signalBus.evaluate(face, 0.5f)
        evaluator.evaluate(effect, face, effect.propertySlots)

        val graph = RenderGraph()
        graph.render(effect, face, evaluator, 64, 64, sceneFboId = 11)
        assertFalse("OIT needs the sampleable scene depth", graph.lastOitActive)
        assertFalse(graph.lastOitResolved)

        graph.render(effect, face, evaluator, 64, 64, sceneFboId = 11, sceneDepthTexId = 22)
        // R7 device regression: a peel variant must exist as well. The JVM harness has no GL context,
        // so no OIT program compiles and OIT fails closed to the sorted pass instead of writing
        // undisrupted fragments into every layer. See Category8DeviceRegressionUnitTest.
        assertFalse(
            "OIT without a compiled peel variant must fail closed",
            graph.lastOitActive
        )
        assertFalse(graph.lastOitResolved)
        assertEquals(0, graph.lastOitDrawCount)
        assertEquals(
            "OIT-off fallback renders the same transparent props",
            2,
            graph.lastRenderedTransparentCount
        )

        val diagnostics = graph.diagnosticsSnapshot()
        assertEquals("OIT must not claim composited layers when it fell back", 0, diagnostics.oitLayers)
        assertTrue(diagnostics.toHudLine().contains("OIT: off"))
    }

    @Test
    fun renderGraph_leavesTheR0SortedBaselineUntouchedWhenOitIsOff() {
        val effect = compile(oitManifest(oitLayers = emptyList()))
        val evaluator = SceneEvaluator()
        val face = trackingFaceState()
        effect.signalBus.evaluate(face, 0.5f)
        evaluator.evaluate(effect, face, effect.propertySlots)

        val graph = RenderGraph()
        graph.render(effect, face, evaluator, 64, 64, sceneFboId = 11, sceneDepthTexId = 22)
        assertFalse(graph.lastOitActive)
        assertFalse(graph.lastOitResolved)
        assertEquals(0, graph.lastOitDrawCount)
        assertEquals(
            "transparency keeps the R0 renderOrder+z sort",
            2,
            graph.lastRenderedTransparentCount
        )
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

    private fun oitManifest(
        depthTexture: Boolean = true,
        withCustomPass: Boolean = false,
        oitLayers: List<String> = listOf(PROPS),
        cameraLayers: List<String> = listOf(PROPS),
        layerCount: Int = 0,
        depthMode: String = "regular",
        antialiasing: String = "disabled",
        cameraTarget: String = SCENE,
        includeCameras: Boolean = true
    ): JSONObject {
        val passes = if (withCustomPass) {
            """, "passes": [ { "id": "grain", "stage": "custom", "template": "post.grain@1" } ]"""
        } else {
            ""
        }
        val declaredOitLayers = if (layerCount > 0) {
            (1..layerCount).joinToString(", ") { "\"oit$it\"" }
        } else {
            oitLayers.joinToString(", ") { "\"$it\"" }
        }
        val declaredLayers = (cameraLayers + listOf("default"))
            .distinct()
            .joinToString(", ") { "\"$it\"" }
        val cameras = if (includeCameras) {
            """,
                "cameras": [ { "id": "main", "type": "perspective",
                  "layers": [${cameraLayers.joinToString(", ") { "\"$it\"" }}],
                  "oitLayers": [$declaredOitLayers],
                  "depthMode": "$depthMode",
                  "target": "$cameraTarget", "near": 0.1, "far": 100.0 } ]"""
        } else {
            ""
        }
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r7",
              "name": "R7 OIT",
              "version": "1.0.0",
              "assets": [
                { "id": "tex", "type": "image", "path": "tex.png" },
                { "id": "m", "type": "model", "path": "missing.glb" }
              ],
              "materials": {
                "glass": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } },
                "glow": { "template": "unlit@1", "blend": "additive", "params": { "map": "tex" } }
              },
              "nodes": [
                { "id": "lens", "type": "model", "layer": "$PROPS", "asset": "m",
                  "material": "glass" },
                { "id": "flare", "type": "model", "layer": "$PROPS", "asset": "m",
                  "material": "glow" }
              ],
              "renderGraph": {
                "layers": [$declaredLayers],
                "renderTargets": [
                  { "id": "ui_rt", "format": "rgba8", "resolutionScale": 1.0 },
                  { "id": "$SCENE", "format": "rgba8", "resolutionScale": 1.0,
                    "depthBuffer": "forceOn", "depthTexture": $depthTexture,
                    "antialiasing": "$antialiasing", "msaaSamples": 4,
                    "msaaStrategy": "whenRequired" }
                ]$cameras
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
