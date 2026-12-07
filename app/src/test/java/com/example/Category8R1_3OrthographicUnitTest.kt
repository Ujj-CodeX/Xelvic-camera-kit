package com.example

import android.opengl.Matrix
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.CameraType
import com.example.engine.render.RenderGraph
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FacePoseAdapter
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
 * Category 8 R1.3 — orthographic cameras.
 *
 * Scope: `type: orthographic`, `orthographicSize` (vertical world extent), scene and named-RT
 * cameras, aspect/size honouring, front-camera mirror, and persistence of the perspective path.
 * Device goldens for a 2D overlay layer remain release gates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R1_3OrthographicUnitTest {

    private companion object {
        const val SCENE = "\$scene"
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Parse / validate / capability
    // ---------------------------------------------------------------------------------------------

    @Test
    fun orthographicCamera_parsesAndValidates() {
        val effect = compile(orthoSceneManifest(size = 2.0f))
        assertEquals(CameraType.ORTHOGRAPHIC, effect.renderResources.sceneCamera.type)
        assertEquals(2.0f, effect.renderResources.sceneCamera.orthographicSize, 1e-6f)
        assertTrue(PackageValidator.validateManifest(orthoSceneManifest(size = 2.0f)).isValid)

        // Default vertical extent.
        val defaulted = compile(orthoSceneManifest(size = null))
        assertEquals(1.0f, defaulted.renderResources.sceneCamera.orthographicSize, 1e-6f)

        assertFails(orthoSceneManifest(size = 0.0f), "orthographicSize must be finite and > 0")
        assertFails(
            orthoSceneManifest(size = 2.0f, type = "perspective"),
            "only supported for orthographic cameras"
        )
        assertFails(
            orthoSceneManifest(size = 2.0f, depthMode = "log"),
            "not supported for orthographic cameras"
        )
        assertTrue(CapabilityRegistry.isFeatureSupported("render.orthographic@1"))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Projection math: no perspective, aspect/size honoured
    // ---------------------------------------------------------------------------------------------

    @Test
    fun orthographicProjection_hasNoPerspectiveDivideAndHonorsAspectAndSize() {
        val size = 2f
        val aspect = 2f
        val projection = FacePoseAdapter.createOrthographicProjection(
            size = size,
            aspectRatio = aspect,
            near = 0.1f,
            far = 100f,
            frontFacing = false
        )

        // Horizontal extent = size*aspect, vertical = size -> ndc scale 1/(size*aspect/2), 1/(size/2).
        assertEquals(0.5f, projection[0], 1e-6f)
        assertEquals(1.0f, projection[5], 1e-6f)
        assertEquals(1.0f, projection[15], 1e-6f)
        assertEquals("Orthographic projection must not have a perspective w term", 0f, projection[11], 1e-6f)

        val nearPoint = project(projection, floatArrayOf(1f, 0.5f, -0.1f))
        val farPoint = project(projection, floatArrayOf(1f, 0.5f, -50f))
        assertEquals("w must be 1 (no perspective divide)", 1f, nearPoint[3], 1e-6f)
        assertEquals("same x/y at different depths", nearPoint[0], farPoint[0], 1e-6f)
        assertEquals("same x/y at different depths", nearPoint[1], farPoint[1], 1e-6f)

        // Frustum bounds: x = ±size*aspect/2 and y = ±size/2 map to ±1.
        assertEquals(1f, project(projection, floatArrayOf(size * aspect / 2f, 0f, -0.1f))[0], 1e-5f)
        assertEquals(1f, project(projection, floatArrayOf(0f, size / 2f, -0.1f))[1], 1e-5f)
        // Depth maps near -> -1, far -> +1.
        assertEquals(-1f, nearPoint[2], 1e-5f)
        assertEquals(1f, project(projection, floatArrayOf(0f, 0f, -100f))[2], 1e-5f)

        // Front camera mirrors X exactly once, matching the perspective convention + CW winding.
        val mirrored = FacePoseAdapter.createOrthographicProjection(
            size = size, aspectRatio = aspect, near = 0.1f, far = 100f, frontFacing = true
        )
        assertEquals(-0.5f, mirrored[0], 1e-6f)
        assertEquals(android.opengl.GLES30.GL_CW, FacePoseAdapter.glFrontFaceForCamera(true))
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Scene camera execution
    // ---------------------------------------------------------------------------------------------

    @Test
    fun orthographicSceneCamera_rendersAndReportsItsProjection() {
        val graph = render(orthoSceneManifest(size = 2.0f))
        assertEquals(CameraType.ORTHOGRAPHIC, graph.lastSceneProjectionType)
        val record = graph.lastCameraProjections.single()
        assertEquals("main", record.cameraId)
        assertEquals(CameraType.ORTHOGRAPHIC, record.type)
        assertEquals(2.0f, record.orthographicSize, 1e-6f)
        assertTrue("The ortho scene layer must still render", graph.lastRenderedNodeIds.contains("ui_sprite"))
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Perspective + orthographic multi-camera graph
    // ---------------------------------------------------------------------------------------------

    @Test
    fun perspectivePlusOrthographic_rendersEachCameraWithItsOwnProjection() {
        val effect = compile(twoCameraManifest())
        assertTrue(PackageValidator.validateManifest(twoCameraManifest()).isValid)

        val evaluator = SceneEvaluator()
        val faceState = trackingFaceState()
        effect.signalBus.evaluate(faceState, 0.5f)
        evaluator.evaluate(effect, faceState, effect.propertySlots)

        val graph = RenderGraph()
        graph.render(effect, faceState, evaluator, 64, 64)

        val byId = graph.lastCameraProjections.associateBy { it.cameraId }
        assertEquals(CameraType.PERSPECTIVE, byId.getValue("main_cam").type)
        assertEquals(CameraType.ORTHOGRAPHIC, byId.getValue("ui_cam").type)
        assertEquals(4.0f, byId.getValue("ui_cam").orthographicSize, 1e-6f)

        assertEquals(listOf("ui_prop"), graph.lastPrepassRenderedNodeIds)
        assertTrue(graph.lastRenderedNodeIds.contains("default_prop"))
        assertFalse(graph.lastRenderedNodeIds.contains("ui_prop"))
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

    private fun project(m: FloatArray, v: FloatArray): FloatArray {
        val x = m[0] * v[0] + m[4] * v[1] + m[8] * v[2] + m[12]
        val y = m[1] * v[0] + m[5] * v[1] + m[9] * v[2] + m[13]
        val z = m[2] * v[0] + m[6] * v[1] + m[10] * v[2] + m[14]
        val w = m[3] * v[0] + m[7] * v[1] + m[11] * v[2] + m[15]
        val safeW = if (kotlin.math.abs(w) < 1e-6f) 1f else w
        return floatArrayOf(x / safeW, y / safeW, z / safeW, w)
    }

    private fun orthoSceneManifest(
        size: Float?,
        type: String = "orthographic",
        depthMode: String = "regular"
    ): JSONObject {
        val sizeField = if (size == null) "" else """, "orthographicSize": $size"""
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category8.r1_3.ortho",
              "name": "R1.3 orthographic",
              "version": "1.0.0",
              "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
              "materials": { "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } } },
              "nodes": [ { "id": "ui_sprite", "type": "sprite", "anchor": "eye_left",
                "asset": "tex", "material": "mat" } ],
              "renderGraph": {
                "layers": ["default"],
                "renderTargets": [ { "id": "$SCENE", "depthBuffer": "forceOn" } ],
                "cameras": [ { "id": "main", "type": "$type", "layers": ["default"],
                  "target": "$SCENE", "near": 0.1, "far": 100.0,
                  "depthMode": "$depthMode"$sizeField } ]
              }
            }
            """.trimIndent()
        )
    }

    private fun twoCameraManifest(): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "com.xelvic.test.category8.r1_3.twocam",
          "name": "R1.3 perspective + ortho",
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