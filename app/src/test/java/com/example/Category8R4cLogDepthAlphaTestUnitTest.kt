package com.example

import android.opengl.Matrix
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.DepthMode
import com.example.engine.render.MaterialRegistry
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
 * Category 8 R4c — logarithmic depth + alpha-test split.
 *
 * Scope: `depthMode: log` on the scene camera with the canonical graph, shader-wide log variants
 * for every depth writer, the `uLogDepthEnabled`/`uLogDepthFC` uniforms, the renderer telemetry,
 * and the opaque `opaqueCore` -> `opaqueMask` sub-list ordering. Device Early-Z counters and the
 * visual 0.1–1000 finite/monotonic check remain release gates; the CPU curve mirror is asserted
 * here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R4cLogDepthAlphaTestUnitTest {

    private companion object {
        const val SCENE = "\$scene"
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Config parsing / validation / capability
    // ---------------------------------------------------------------------------------------------

    @Test
    fun logDepth_parsesAndValidates() {
        val log = compile(logManifest(depthMode = "log"))
        assertEquals(DepthMode.LOGARITHMIC, log.renderResources.sceneCamera.depthMode)
        assertEquals(
            DepthMode.LOGARITHMIC,
            compile(logManifest(depthMode = "logarithmic")).renderResources.sceneCamera.depthMode
        )
        assertTrue(PackageValidator.validateManifest(logManifest(depthMode = "log")).isValid)

        assertFails(
            logManifest(depthMode = "log", customPass = true),
            "canonical"
        )
        assertFails(
            logManifest(depthMode = "log", target = "\$rt:ui"),
            "only supported on"
        )
        assertTrue(CapabilityRegistry.isFeatureSupported("render.logDepth@1"))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Shader variants cover every depth writer
    // ---------------------------------------------------------------------------------------------

    @Test
    fun logDepthVariants_areGeneratedForEveryDepthWriter() {
        val shaders = listOf(
            "unlit" to (MaterialRegistry.VS_UNLIT to MaterialRegistry.FS_UNLIT),
            "lambert" to (MaterialRegistry.VS_LAMBERT to MaterialRegistry.FS_LAMBERT),
            "pbr" to (MaterialRegistry.VS_PBR to MaterialRegistry.FS_PBR),
            "faceTexture" to (MaterialRegistry.VS_FACE_TEXTURE to MaterialRegistry.FS_FACE_TEXTURE),
            "occluder" to (MaterialRegistry.VS_OCCLUDER to MaterialRegistry.FS_OCCLUDER)
        )
        for ((name, pair) in shaders) {
            val (vs, fs) = pair
            val logVs = MaterialRegistry.buildLogDepthVertexShader(vs)
            val logFs = MaterialRegistry.buildLogDepthFragmentShader(fs)

            assertTrue("$name VS must expose a log-depth varying", logVs.contains("out highp float vLogViewDepth;"))
            assertTrue("$name VS must forward gl_Position.w", logVs.contains("vLogViewDepth = gl_Position.w;"))
            assertEquals("$name VS must keep exactly one #version line", 1, logVs.windowed(8).count { it == "#version" })

            assertTrue("$name FS must consume the varying", logFs.contains("in highp float vLogViewDepth;"))
            assertTrue("$name FS must declare uLogDepthEnabled", logFs.contains("uLogDepthEnabled"))
            assertTrue("$name FS must declare uLogDepthFC", logFs.contains("uLogDepthFC"))
            assertTrue("$name FS must write gl_FragDepth", logFs.contains("gl_FragDepth"))
            assertTrue("$name FS must use log2", logFs.contains("log2"))

            // The linear program is untouched, so regular mode keeps Early-Z and byte-identical output.
            assertFalse("$name linear FS must not write gl_FragDepth", fs.contains("gl_FragDepth"))
            assertFalse("$name linear FS must not reference log depth", fs.contains("uLogDepthFC"))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Depth formula: finite, monotonic, normalized (A4.3 CPU mirror)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun logDepthCurve_isFiniteMonotonicAndNormalized() {
        for (far in listOf(10f, 100f, 1000f)) {
            assertEquals(0f, MaterialRegistry.logDepthValue(0f, far), 1e-6f)
            assertEquals(1f, MaterialRegistry.logDepthValue(far, far), 1e-4f)

            var previous = -1f
            var distance = 0.1f
            while (distance <= 1000f) {
                val value = MaterialRegistry.logDepthValue(distance, far)
                assertTrue("depth must be finite at d=$distance far=$far", value.isFinite())
                assertTrue("depth must be in [0,1] at d=$distance far=$far", value in 0f..1f)
                assertTrue(
                    "depth must be monotonic at d=$distance far=$far ($previous -> $value)",
                    value >= previous - 1e-6f
                )
                previous = value
                distance *= 1.5f
            }
            assertEquals(
                "distances beyond far must clamp to the depth buffer limit",
                1f,
                MaterialRegistry.logDepthValue(far * 2f, far),
                1e-6f
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4. RenderGraph telemetry selects log only for the scene camera
    // ---------------------------------------------------------------------------------------------

    @Test
    fun renderGraph_reportsLogDepthModeAndFarScale() {
        val logEffect = logManifest(depthMode = "log")
        render(logEffect).let { graph ->
            assertTrue("Rendering a log scene camera must enable log depth", graph.lastLogDepthEnabled)
            assertEquals(
                MaterialRegistry.logDepthFarScale(1000f),
                graph.lastLogDepthFarScale,
                1e-5f
            )
        }

        render(logManifest(depthMode = "regular")).let { graph ->
            assertFalse("Regular depth must stay on the untouched linear programs", graph.lastLogDepthEnabled)
            assertEquals(0f, graph.lastLogDepthFarScale, 1e-6f)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Opaque core -> alpha-mask split
    // ---------------------------------------------------------------------------------------------

    @Test
    fun opaqueNodes_drawDiscardFreeCoreBeforeAlphaMask() {
        val graph = render(maskSplitManifest())
        val ids = graph.lastRenderedNodeIds

        assertTrue("Opaque core node must render", ids.contains("opaque_core"))
        assertTrue("Alpha-mask node must render", ids.contains("alpha_mask"))
        assertTrue(
            "opaqueCore (discard-free) must be drawn before opaqueMask (discard), regardless of renderOrder",
            ids.indexOf("opaque_core") < ids.indexOf("alpha_mask")
        )
        assertEquals("Alpha-mask geometry belongs to the opaque pass, not transparent", 0, graph.lastRenderedTransparentCount)
        assertEquals(2, graph.lastRenderedOpaqueCount)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun compile(manifest: JSONObject): CompiledEffect = Compiler.compile(manifest, File("."))

    private fun render(manifest: JSONObject): RenderGraph {
        val effect = compile(manifest)
        val evaluator = SceneEvaluator()
        val faceState = trackingFaceState()
        effect.signalBus.evaluate(faceState, 0.5f)
        evaluator.evaluate(effect, faceState, effect.propertySlots)
        val graph = RenderGraph()
        graph.render(effect, faceState, evaluator, 64, 64)
        return graph
    }

    private fun assertFails(manifest: JSONObject, fragment: String) {
        val result = PackageValidator.validateManifest(manifest)
        assertFalse("Expected failure for '$fragment'", result.isValid)
        assertTrue(
            "Error must contain '$fragment', was: ${result.errorReason}",
            result.errorReason!!.contains(fragment)
        )
    }

    private fun logManifest(
        depthMode: String = "log",
        target: String = SCENE,
        customPass: Boolean = false
    ): JSONObject {
        val passes = if (customPass) {
            """, "passes": [ { "id": "depth_fade", "stage": "custom",
                "template": "post.depthFade@1", "reads": ["$SCENE"], "writes": "$SCENE",
                "params": { "near": 0.1, "far": 0.9, "amount": 0.5 } } ]"""
        } else ""
        // The validator requires exactly one `$scene` camera. When testing a non-scene target,
        // keep the required scene camera and add the offending camera so the depthMode gate is
        // reached first.
        val cameras = if (target == SCENE) {
            """[ { "id": "main", "layers": ["default"], "target": "$SCENE",
                  "near": 0.1, "far": 1000.0, "depthMode": "$depthMode" } ]"""
        } else {
            """[ { "id": "main", "layers": ["default"], "target": "$SCENE",
                  "near": 0.1, "far": 1000.0, "depthMode": "regular" },
                 { "id": "extra", "layers": ["default"], "target": "$target",
                  "near": 0.1, "far": 1000.0, "depthMode": "$depthMode" } ]"""
        }
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r4c.log",
              "name": "R4c log depth",
              "version": "1.0.0",
              "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
              "materials": { "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } } },
              "nodes": [ { "id": "sprite", "type": "sprite", "anchor": "eye_left",
                "asset": "tex", "material": "mat" } ],
              "renderGraph": {
                "layers": ["default"],
                "renderTargets": [
                  { "id": "$SCENE", "depthBuffer": "forceOn" },
                  { "id": "ui", "depthBuffer": "forceOn" }
                ],
                "cameras": $cameras
              }$passes
            }
            """.trimIndent()
        )
    }

    private fun maskSplitManifest(): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "com.xelvic.test.category8.r4c.masksplit",
          "name": "R4c alpha test split",
          "version": "1.0.0",
          "assets": [
            { "id": "tex", "type": "image", "path": "tex.png" },
            { "id": "m", "type": "model", "path": "missing.glb" }
          ],
          "materials": {
            "opaqueMat": { "template": "unlit@1", "blend": "opaque", "params": { "map": "tex" } },
            "maskMat": { "template": "lambert@1", "blend": "mask" }
          },
          "nodes": [
            { "id": "alpha_mask", "type": "model", "asset": "m", "material": "maskMat",
              "renderOrder": 0 },
            { "id": "opaque_core", "type": "sprite", "anchor": "eye_left", "asset": "tex",
              "material": "opaqueMat", "renderOrder": 10 }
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