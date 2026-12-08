package com.example

import android.opengl.Matrix
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.CameraType
import com.example.engine.render.ClearColorMode
import com.example.engine.render.CompiledRenderResources
import com.example.engine.render.DepthBufferMode
import com.example.engine.render.RenderGraph
import com.example.engine.render.RenderTargetFormat
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 8 R1.1 — compiled Camera / Layer / Render-Target resources.
 *
 * Covers the first two R1 migration steps:
 * 1. the compiled model and defaults reproduce the pre-R1 implicit contract;
 * 2. the optional `renderGraph` block parses and validates fail-closed;
 * 3. the one executed behaviour added in R1.1 is layer selection (plus the declared camera's
 *    near/far range), with the default path unchanged.
 *
 * Multi-camera execution, target binding, Live/Capture/Overlay splits, MSAA/TAA and depth
 * textures are deliberately rejected by the validator until their phases land.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R1RenderResourcesUnitTest {

    // ---------------------------------------------------------------------------------------------
    // 1. Implicit defaults
    // ---------------------------------------------------------------------------------------------

    @Test
    fun manifestWithoutRenderGraph_compilesImplicitPreR1Contract() {
        val manifest = baseManifest().apply {
            // No renderGraph means no declared `ui` layer: keep both nodes on the default layer.
            getJSONArray("nodes").getJSONObject(1).remove("layer")
        }
        val effect = compileValid(manifest)

        val resources = effect.renderResources
        assertTrue("Absent renderGraph must remain implicit", resources.isImplicitDefault)
        assertEquals(mapOf("default" to 0), resources.layers)
        assertEquals(1, resources.cameras.size)
        assertEquals(CompiledRenderResources.IMPLICIT_CAMERA_ID, resources.primaryCamera.id)
        assertTrue(resources.primaryCamera.isImplicit)
        assertEquals(CameraType.PERSPECTIVE, resources.primaryCamera.type)
        assertEquals(setOf("default"), resources.primaryCamera.layers)
        assertEquals(CompiledRenderResources.SCENE_TARGET, resources.primaryCamera.targetId)
        assertEquals(CompiledRenderResources.SCENE_TARGET, resources.sceneTargets.liveTargetId)
        assertEquals(CompiledRenderResources.SCENE_TARGET, resources.sceneTargets.captureTargetId)
        assertEquals(CompiledRenderResources.SCENE_TARGET, resources.sceneTargets.overlayTargetId)

        val sceneTarget = resources.renderTargets.getValue(CompiledRenderResources.SCENE_TARGET)
        assertEquals(RenderTargetFormat.RGBA8, sceneTarget.format)
        assertEquals(DepthBufferMode.FORCE_ON, sceneTarget.depthBuffer)

        // Every existing node defaults to the `default` layer.
        assertEquals("default", effect.nodes.first().layer)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Explicit renderGraph parsing
    // ---------------------------------------------------------------------------------------------

    @Test
    fun explicitRenderGraph_parsesLayersTargetsCamerasAndSceneRoles() {
        val effect = compileValid(
            baseManifest(
                renderGraph = """
                {
                  "layers": ["default", "ui", "hud"],
                  "renderTargets": [
                    { "id": "$SCENE", "depthBuffer": "forceOn", "resolutionScale": 0.5, "format": "rgba8" },
                    { "id": "beauty", "resolutionScale": 0.25, "format": "r8",
                      "depthBuffer": "forceOff", "clearColor": "none" }
                  ],
                  "cameras": [
                    { "id": "main", "type": "perspective", "layers": ["ui"],
                      "target": "$SCENE", "renderOrder": 3, "near": 0.2, "far": 20.0 }
                  ],
                  "scene": { "live": "$SCENE", "capture": "$SCENE", "overlay": "$SCENE" }
                }
                """
            )
        )

        val resources = effect.renderResources
        assertFalse(resources.isImplicitDefault)
        assertEquals(mapOf("default" to 0, "ui" to 1, "hud" to 2), resources.layers)
        assertEquals(1, resources.cameras.size)
        val camera = resources.primaryCamera
        assertEquals("main", camera.id)
        assertFalse(camera.isImplicit)
        assertEquals(setOf("ui"), camera.layers)
        assertEquals(0.2f, camera.near, 1e-6f)
        assertEquals(20.0f, camera.far, 1e-6f)
        assertEquals(3, camera.renderOrder)
        assertEquals(CompiledRenderResources.SCENE_TARGET, camera.targetId)

        val sceneTarget = resources.renderTargets.getValue(CompiledRenderResources.SCENE_TARGET)
        assertEquals(0.5f, sceneTarget.resolutionScale, 1e-6f)
        assertEquals(DepthBufferMode.FORCE_ON, sceneTarget.depthBuffer)
        val beauty = resources.renderTargets.getValue("beauty")
        assertEquals(0.25f, beauty.resolutionScale, 1e-6f)
        assertEquals(RenderTargetFormat.R8, beauty.format)
        assertEquals(DepthBufferMode.FORCE_OFF, beauty.depthBuffer)
        assertEquals(ClearColorMode.NONE, beauty.clearColor)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Layer selection (the one R1.1 executed behaviour)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun layerSelection_rendersOnlyNodesOnTheActiveCameraLayers() {
        val effect = compileValid(
            baseManifest(
                renderGraph = """
                { "layers": ["default", "ui"],
                  "cameras": [ { "id": "ui_cam", "layers": ["ui"], "target": "$SCENE" } ] }
                """
            )
        )
        val rendered = render(effect)
        assertEquals(listOf("ui_node"), rendered.lastRenderedNodeIds)
        assertEquals(1, rendered.lastRenderedTransparentCount)

        val defaultEffect = compileValid(
            baseManifest(
                renderGraph = """
                { "layers": ["default", "ui"],
                  "cameras": [ { "id": "main", "layers": ["default"], "target": "$SCENE" } ] }
                """
            )
        )
        val defaultRendered = render(defaultEffect)
        assertEquals(listOf("default_node"), defaultRendered.lastRenderedNodeIds)
    }

    @Test
    fun implicitRenderGraph_stillRendersEveryDefaultLayerNode() {
        val manifest = baseManifest().apply {
            // Both nodes explicitly on `default`; no renderGraph block.
            getJSONArray("nodes").getJSONObject(1).remove("layer")
        }
        val effect = compileValid(manifest)
        val rendered = render(effect)
        assertEquals(listOf("default_node", "ui_node"), rendered.lastRenderedNodeIds)
        assertEquals(2, rendered.lastRenderedTransparentCount)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Fail-closed validation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun validator_rejectsUnknownRenderGraphFields() {
        assertFails(baseManifest(renderGraph = """{ "cameraz": [] }"""), "Unknown renderGraph field")
        assertFails(
            baseManifest(renderGraph = """{ "renderTargets": [ { "id": "x", "cameraz": 1 } ] }"""),
            "unknown field 'cameraz'"
        )
        assertFails(
            baseManifest(renderGraph = """{ "cameras": [ { "id": "c", "lens": 1 } ] }"""),
            "unknown field 'lens'"
        )
    }

    @Test
    fun validator_rejectsUndeclaredLayersAndTargets() {
        assertFails(
            baseManifest(renderGraph = """{ "cameras": [ { "id": "c", "layers": ["ui"] } ] }"""),
            "undeclared layer 'ui'"
        )
        assertFails(
            baseManifest(renderGraph = """{ "cameras": [ { "id": "c", "target": "beauty" } ] }"""),
            "undeclared render target"
        )
        assertFails(
            baseManifest(renderGraph = """{ "layers": ["default", "ui"] }""").apply {
                getJSONArray("nodes").getJSONObject(1).put("layer", "hud")
            },
            "undeclared layer 'hud'"
        )
        assertFails(
            baseManifest().apply {
                getJSONArray("nodes").getJSONObject(1).put("layer", "ui")
            },
            "declares no renderGraph.layers"
        )
    }

    @Test
    fun validator_rejectsFeaturesTheRuntimeDoesNotExecute() {
        // R1.3 executes perspective and orthographic; an unknown projection still fails.
        assertFails(
            baseManifest(renderGraph = """{ "cameras": [ { "id": "c", "type": "fisheye" } ] }"""),
            "type"
        )
        // R5 executes TAA on `$scene`; a named target still fails closed.
        assertFails(
            baseManifest(renderGraph = """{ "renderTargets": [ { "id": "x", "antialiasing": "taa" } ] }"""),
            "TAA is only supported on"
        )
        assertFails(
            baseManifest(renderGraph = """{ "renderTargets": [ { "id": "x", "depthTexture": true } ] }"""),
            "depthTexture"
        )
        // R4c executes `log`/`logarithmic` (canonical graph + `$scene`); an unknown mode still fails.
        assertFails(
            baseManifest(renderGraph = """{ "cameras": [ { "id": "c", "depthMode": "exponential" } ] }"""),
            "depthMode"
        )
        // R6 allows rgba16f on named targets; the scene target stays rgba8.
        assertFails(
            baseManifest(renderGraph = """{ "renderTargets": [ { "id": "$SCENE", "format": "rgba16f" } ] }"""),
            "only supported on named render targets"
        )
        assertFails(
            baseManifest(renderGraph = """{ "scene": { "live": "beauty" } }"""),
            "not available in this runtime (R2)"
        )
    }

    @Test
    fun validator_enforcesNearFarAndResolutionScaleBounds() {
        assertFails(
            baseManifest(renderGraph = """{ "cameras": [ { "id": "c", "near": 1.0, "far": 1.0 } ] }"""),
            "far must be finite and > near"
        )
        assertFails(
            baseManifest(renderGraph = """{ "renderTargets": [ { "id": "x", "resolutionScale": 0.01 } ] }"""),
            "resolutionScale"
        )
    }

    @Test
    fun validator_enforcesLayerAndTargetBudgets() {
        val tooManyLayers = (0..32).joinToString(",") { "\"l$it\"" }
        assertFails(
            baseManifest(renderGraph = """{ "layers": [$tooManyLayers] }"""),
            "renderGraph.layers count"
        )
        val tooManyTargets = (0..8).joinToString(",") { "{ \"id\": \"t$it\" }" }
        assertFails(
            baseManifest(renderGraph = """{ "renderTargets": [$tooManyTargets] }"""),
            "renderGraph.renderTargets count"
        )
    }

    @Test
    fun validator_rejectsRenderGraphOnLegacySchemas() {
        val legacy = baseManifest(renderGraph = """{ "layers": ["default"] }""").apply {
            put("schema", "xfilter-face-3d/1")
        }
        assertFails(legacy, "only supported by schema xfilter/3")
    }

    // ---------------------------------------------------------------------------------------------
    // 4b. Contract alignment edge cases
    // ---------------------------------------------------------------------------------------------

    @Test
    fun explicitDefaultLayer_isAcceptedOnce() {
        val manifest = baseManifest(
            renderGraph = """
            { "layers": ["default", "ui"],
              "cameras": [ { "id": "main", "layers": ["ui"], "target": "$SCENE" } ] }
            """
        )
        assertTrue(
            "An explicit `default` layer is the schema's normal form and must be accepted",
            PackageValidator.validateManifest(manifest).isValid
        )
        assertFails(
            baseManifest(renderGraph = """{ "layers": ["default", "default"] }"""),
            "duplicates layer 'default'"
        )
    }

    @Test
    fun emptyCameraLayers_selectsNothingAndRemainsExplicit() {
        val manifest = baseManifest(
            renderGraph = """
            { "layers": ["default", "ui"],
              "cameras": [ { "id": "none", "layers": [], "target": "$SCENE" } ] }
            """
        )
        assertTrue(PackageValidator.validateManifest(manifest).isValid)

        val effect = compileValid(manifest)
        val camera = effect.renderResources.primaryCamera
        assertTrue("An explicit empty layer set must stay empty", camera.layers.isEmpty())
        assertFalse("An explicit camera is not implicit", camera.isImplicit)
        assertTrue(render(effect).lastRenderedNodeIds.isEmpty())
    }

    @Test
    fun duplicateSceneTarget_isRejectedByValidatorAndCompiler() {
        val manifest = baseManifest(
            renderGraph = """{ "renderTargets": [ { "id": "$SCENE" }, { "id": "$SCENE" } ] }"""
        )
        assertFails(manifest, "duplicates render target '$SCENE'")
        try {
            Compiler.compile(manifest, File("."))
            fail("Compiler must reject duplicate '$SCENE' targets")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("duplicates id"))
        }
    }

    @Test
    fun explicitCameraIdIsNotReserved() {
        val manifest = baseManifest(
            renderGraph = """
            { "layers": ["default", "ui"],
              "cameras": [ { "id": "__implicit_camera", "layers": ["default"],
                             "near": 0.2, "far": 20.0, "target": "$SCENE" } ] }
            """
        )
        val camera = compileValid(manifest).renderResources.primaryCamera
        assertEquals("__implicit_camera", camera.id)
        assertFalse("Only the synthesised camera is implicit", camera.isImplicit)
        assertEquals(0.2f, camera.near, 1e-6f)
        assertEquals(20.0f, camera.far, 1e-6f)
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Capability advertisement
    // ---------------------------------------------------------------------------------------------

    @Test
    fun capabilityRegistry_advertisesOnlyExecutedRenderFeatures() {
        assertTrue(CapabilityRegistry.isFeatureSupported("render.layers@1"))
        assertTrue(CapabilityRegistry.isFeatureSupported("render.camera@1"))
        assertTrue(
            "R1.2b executes one scene camera plus named-RT cameras",
            CapabilityRegistry.isFeatureSupported("render.multiCamera@1")
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private val SCENE = "\$scene"

    private fun compileValid(manifest: JSONObject) = Compiler.compile(manifest, File("."))

    private fun assertFails(manifest: JSONObject, messageFragment: String) {
        val result = PackageValidator.validateManifest(manifest)
        assertFalse(
            "Manifest should fail validation, was valid. Looking for: $messageFragment",
            result.isValid
        )
        val reason = result.errorReason ?: ""
        assertTrue(
            "Error must contain '$messageFragment', was: $reason",
            reason.contains(messageFragment)
        )
    }

    private fun render(effect: com.example.engine.scene.CompiledEffect): RenderGraph {
        val evaluator = SceneEvaluator()
        val renderGraph = RenderGraph()
        val faceState = trackingFaceState()
        effect.signalBus.evaluate(faceState, 0.5f)
        effect.behaviorRunner.step(0.016f, effect.signalBus, faceState, effect.propertySlots, 500L)
        evaluator.evaluate(effect, faceState, effect.propertySlots)
        renderGraph.render(effect, faceState, evaluator, 1080, 1920)
        return renderGraph
    }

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
            imageWidth = 1080,
            imageHeight = 1920,
            isFrontCamera = true
        )
    }

    private fun baseManifest(renderGraph: String? = null): JSONObject {
        val json = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r1",
              "name": "Category 8 R1",
              "version": "1.0.0",
              "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
              "materials": {
                "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } }
              },
              "nodes": [
                { "id": "default_node", "type": "sprite", "anchor": "eye_left",
                  "material": "mat", "renderOrder": 0 },
                { "id": "ui_node", "type": "sprite", "anchor": "eye_right",
                  "material": "mat", "renderOrder": 1, "layer": "ui" }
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
