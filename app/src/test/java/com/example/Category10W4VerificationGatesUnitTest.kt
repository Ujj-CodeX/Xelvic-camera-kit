package com.example

import android.opengl.GLES30
import android.opengl.Matrix
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.FaceMeshParts
import com.example.engine.render.FaceMeshRenderer
import com.example.engine.render.GlbLoader
import com.example.engine.render.MaterialRegistry
import com.example.engine.render.ModelRenderer
import com.example.engine.render.SpriteRenderer
import com.example.engine.scene.CompiledNode
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 10 W4 (P-W4.5) — verification and regression gates.
 *
 * Headless half of the P-W4.5 gate: manifest/compile/validation across all regions and targets,
 * transfer shader compilation through the software-GLES harness, uniform/flag forwarding on all
 * three renderer paths, and the no-CPU-readback assertion for the live path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [SoftwareGles20Shadow::class, SoftwareGles30Shadow::class])
class Category10W4VerificationGatesUnitTest {

    private lateinit var assetsRoot: File

    @Before
    fun setUp() {
        SoftwareGl.reset()
        assetsRoot = listOf(
            File("src/main/assets"), File("app/src/main/assets"), File("../app/src/main/assets")
        ).first { it.exists() }
    }

    @After
    fun tearDown() {
        SoftwareGl.reset()
    }

    // ---- helpers ---------------------------------------------------------------------------

    private fun identity16(): FloatArray = FloatArray(16).also {
        it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f
    }

    private fun transferBlock(source: String): JSONObject {
        val t = JSONObject()
        t.put("source", source); t.put("strength", 0.75); t.put("feather", 0.2)
        return t
    }

    private fun addTransferFeature(manifest: JSONObject) {
        val features = manifest.getJSONObject("requires").getJSONArray("features")
        val updated = JSONArray()
        for (i in 0 until features.length()) updated.put(features.getString(i))
        updated.put("material.facialTransfer@1")
        manifest.getJSONObject("requires").put("features", updated)
    }

    private fun faceMeshManifest(source: String?): JSONObject {
        val manifest = JSONObject()
        manifest.put("schema", "xfilter/3")
        manifest.put("id", "w45_face_${source ?: "none"}")
        manifest.put("name", "W45 face")
        val asset = JSONObject()
        asset.put("id", "tex"); asset.put("type", "image"); asset.put("path", "tex.png")
        manifest.put("assets", JSONArray().put(asset))
        val params = JSONObject()
        params.put("map", "tex")
        val mat = JSONObject()
        mat.put("template", "faceTexture@1")
        mat.put("params", params)
        if (source != null) mat.put("transfer", transferBlock(source))
        val materials = JSONObject()
        materials.put("mat_face", mat)
        manifest.put("materials", materials)
        val node = JSONObject()
        node.put("id", "face"); node.put("type", "faceMesh"); node.put("material", "mat_face")
        manifest.put("nodes", JSONArray().put(node))
        return manifest
    }

    private fun spriteManifest(source: String?): JSONObject {
        val dir = File(assetsRoot, "filters/ref_sticker_2d")
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        if (source != null) {
            manifest.getJSONObject("materials").getJSONObject("mat_star")
                .put("transfer", transferBlock(source))
            addTransferFeature(manifest)
        }
        return manifest
    }

    private fun modelManifest(source: String?): JSONObject {
        val dir = File(assetsRoot, "filters/approved_rectangular_eyewear")
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        if (source != null) {
            manifest.getJSONObject("materials").getJSONObject("frame")
                .put("transfer", transferBlock(source))
            if (manifest.has("requires")) {
                addTransferFeature(manifest)
            } else {
                manifest.put("requires", JSONObject().apply {
                    put("runtime", 3)
                    put("features", JSONArray().put("material.facialTransfer@1"))
                })
            }
        }
        return manifest
    }

    private fun compiledNode(type: String, materialId: String? = null): CompiledNode =
        CompiledNode(
            index = 0, id = "node", parentIndex = -1, tags = emptyList(), type = type,
            anchor = "head_center", basePosition = floatArrayOf(0f, 0f, 0f),
            baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
            rotationFollow = "full", materialId = materialId, baseVisible = true,
            baseOpacity = 1f, renderOrder = 0
        )

    private fun trackingFaceState(): FaceState {
        val landmarks = FloatArray(478 * 3) { 0.5f }
        val pose = identity16().also { it[14] = -0.55f }
        return FaceState.EMPTY.copy(
            timestampNs = 100_000_000L,
            poseTimestampNs = 100_000_000L,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            isVisible = true,
            poseMatrix = pose,
            landmarkPoseMatrix = pose,
            faceWidth = 0.16f,
            landmarks = landmarks,
            blendshapes = emptyMap(),
            imageWidth = 64,
            imageHeight = 64,
            isFrontCamera = true
        )
    }

    private fun sourceText(relPath: String): String =
        listOf(File(relPath), File("../$relPath"), File("app/$relPath")).first { it.exists() }.readText()

    /** Minimal GLSL ES 3.00 structural validation for the sources the harness observed compiling. */
    private fun validateGles300Source(type: Int, source: String): List<String> {
        val errors = ArrayList<String>()
        if (!source.trimStart().startsWith("#version 300 es")) errors.add("missing #version 300 es")
        if (source.indexOf('\u0000') >= 0) errors.add("contains NUL")
        val stripped = source
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("//[^\\n]*"), " ")
        if (stripped.count { it == '{' } != stripped.count { it == '}' }) errors.add("unbalanced braces")
        if (stripped.count { it == '(' } != stripped.count { it == ')' }) errors.add("unbalanced parens")
        if (stripped.count { it == '[' } != stripped.count { it == ']' }) errors.add("unbalanced brackets")
        if (!stripped.contains("void main")) errors.add("missing main")
        if (type == GLES30.GL_FRAGMENT_SHADER) {
            if (!stripped.contains("precision ")) errors.add("fragment missing precision")
            if (!stripped.contains("out ")) errors.add("fragment missing output")
        }
        return errors
    }

    private fun uniform(record: SoftwareGl.ElementDrawRecord, name: String): List<Float>? =
        record.uniforms[name]

    // ---- gates -----------------------------------------------------------------------------

    @Test
    fun allTransferVariantsValidateAndCompileForFaceMeshSpriteAndModel() {
        for (source in listOf("left_eye", "right_eye", "mouth")) {
            val cases = listOf(
                Triple("faceMesh", faceMeshManifest(source), "mat_face"),
                Triple("sprite", spriteManifest(source), "mat_star"),
                Triple("model", modelManifest(source), "frame")
            )
            for ((label, manifest, matId) in cases) {
                val validation = PackageValidator.validateManifest(manifest)
                assertTrue("$label/$source must validate: ${validation.errorReason}", validation.isValid)
                val dir = when (label) {
                    "faceMesh" -> File(".")
                    "sprite" -> File(assetsRoot, "filters/ref_sticker_2d")
                    else -> File(assetsRoot, "filters/approved_rectangular_eyewear")
                }
                val effect = Compiler.compile(manifest, dir)
                val transfer = effect.materials[matId]?.facialTransfer
                assertNotNull("$label/$source must compile transfer", transfer)
                assertEquals(source, transfer!!.source)
                assertTrue(
                    "$label/$source precomputes material tier keys",
                    transfer.tierStrengthKeys.contains("mat:$matId.transferStrength")
                )
            }
        }
        // Absent block stays backward compatible.
        val noTransfer = faceMeshManifest(null)
        assertTrue(PackageValidator.validateManifest(noTransfer).isValid)
        assertNull(Compiler.compile(noTransfer, File(".")).materials["mat_face"]!!.facialTransfer)
    }

    @Test
    fun transferShadersCompileOnSoftwareGlesHarness() {
        val materials = MaterialRegistry()
        materials.init()

        assertTrue("programFaceTextureTransfer must link", materials.programFaceTextureTransfer != 0)
        assertTrue("programFaceTextureTransferLog must link", materials.programFaceTextureTransferLog != 0)
        assertTrue(SoftwareGl.shaderCompileRecords.isNotEmpty())
        assertTrue(
            "regular transfer fragment shader must be compiled",
            SoftwareGl.shaderCompileRecords.any {
                it.type == GLES30.GL_FRAGMENT_SHADER &&
                    it.source == MaterialRegistry.FS_FACE_TRANSFER
            }
        )
        assertTrue(
            "log-depth transfer fragment shader must be compiled",
            SoftwareGl.shaderCompileRecords.count {
                it.type == GLES30.GL_FRAGMENT_SHADER && it.source.contains("uTransferMask")
            } >= 2
        )
        assertTrue(
            "transfer vertex shader must be compiled",
            SoftwareGl.shaderCompileRecords.any {
                it.type == GLES30.GL_VERTEX_SHADER &&
                    it.source == MaterialRegistry.VS_FACE_TEXTURE
            }
        )
        for (rec in SoftwareGl.shaderCompileRecords) {
            val errors = validateGles300Source(rec.type, rec.source)
            assertTrue(
                "compiled shader failed structural GLSL ES 3.00 validation: $errors\n" +
                    rec.source.lineSequence().take(4).joinToString("\n"),
                errors.isEmpty()
            )
        }
    }

    @Test
    fun spriteAndModelRenderersForwardTransferUniformsAndCameraBinding() {
        val materials = MaterialRegistry()
        materials.init()
        val frame = floatArrayOf(0.4f, 0.6f, 0.08f, -0.05f)

        // PNG sprite path.
        val sprites = SpriteRenderer()
        sprites.init()
        val spriteNode = compiledNode("sprite")
        sprites.render(
            node = spriteNode, mvpMatrix = identity16(), textureId = 0, opacity = 1f,
            program = materials.programUnlit, cameraTextureId = 78, transferFrame = frame,
            transferStrength = 0.7f, transferFeather = 0.2f
        )
        var rec = SoftwareGl.elementDrawRecords.last()
        assertEquals(materials.programUnlit, rec.program)
        assertEquals(1f, uniform(rec, "uHasTransfer")!![0])
        assertEquals(1f, uniform(rec, "uHasCameraTexture")!![0])
        assertEquals(0.7f, uniform(rec, "uTransferStrength")!![0], 1e-6f)
        assertEquals(0.2f, uniform(rec, "uTransferFeather")!![0], 1e-6f)
        assertEquals(frame.toList(), uniform(rec, "uTransferFrame")!!.take(4))
        assertEquals(78, rec.boundTextures[5])

        sprites.render(
            node = spriteNode, mvpMatrix = identity16(), textureId = 0, opacity = 1f,
            program = materials.programUnlit, cameraTextureId = 78, transferFrame = null,
            transferStrength = 0f
        )
        rec = SoftwareGl.elementDrawRecords.last()
        assertEquals("inactive sprite must disable transfer flag", 0f, uniform(rec, "uHasTransfer")!![0])
        assertTrue("inactive sprite must not bind a camera source", (rec.boundTextures[5] ?: 0) == 0)

        // GLB model path.
        val mesh = GlbLoader.GlbMesh(
            vao = 1, vbo = 1, ibo = 1, indexCount = 3, materialIndex = -1,
            hasNormals = false, hasTexCoords = false
        )
        val model = GlbLoader.GlbModel(
            meshes = listOf(mesh), nodes = emptyList(), animations = emptyList(), textures = emptyList()
        )
        val modelRenderer = ModelRenderer()
        val modelNode = compiledNode("model")
        modelRenderer.render(
            model = model, node = modelNode, worldMatrix = identity16(),
            viewProjectionMatrix = identity16(), material = null, lighting = null, opacity = 1f,
            programs = materials, textureId = 0, cameraTextureId = 78, transferFrame = frame,
            transferStrength = 0.6f, transferFeather = 0.15f
        )
        rec = SoftwareGl.elementDrawRecords.last()
        assertEquals("model transfer flag must be forwarded", 1f, uniform(rec, "uHasTransfer")!![0])
        assertEquals(1f, uniform(rec, "uHasCameraTexture")!![0])
        assertEquals(0.6f, uniform(rec, "uTransferStrength")!![0], 1e-6f)
        assertEquals(0.15f, uniform(rec, "uTransferFeather")!![0], 1e-6f)
        assertEquals(frame.toList(), uniform(rec, "uTransferFrame")!!.take(4))
        assertEquals("model camera source binds on unit 5", 78, rec.boundTextures[5])
        assertTrue(modelRenderer.lastTransferActive)

        modelRenderer.render(
            model = model, node = modelNode, worldMatrix = identity16(),
            viewProjectionMatrix = identity16(), material = null, lighting = null, opacity = 1f,
            programs = materials, textureId = 0, cameraTextureId = 78, transferFrame = null,
            transferStrength = 0f
        )
        rec = SoftwareGl.elementDrawRecords.last()
        assertEquals("inactive model must disable transfer flag", 0f, uniform(rec, "uHasTransfer")!![0])
        assertFalse(modelRenderer.lastTransferActive)
        assertTrue("inactive model must not bind a camera source", (rec.boundTextures[5] ?: 0) == 0)
    }

    @Test
    fun faceMeshRendererForwardsTransferMaskAndCameraUniforms() {
        val materials = MaterialRegistry()
        materials.init()
        val faceMesh = FaceMeshRenderer()
        faceMesh.init()

        faceMesh.render(
            viewProjectionMatrix = identity16(), textureId = 1, maskId = null, opacity = 1f,
            program = materials.programFaceTextureTransfer, faceState = trackingFaceState(),
            cameraTextureId = 78, transferMaskId = 91, transferStrength = 0.8f,
            transferFeather = 0.2f, partsMask = FaceMeshParts.ALL
        )
        var rec = SoftwareGl.elementDrawRecords.last()
        assertEquals(materials.programFaceTextureTransfer, rec.program)
        assertEquals("transfer mask flag must be set", 1f, uniform(rec, "uHasTransferMask")!![0])
        assertEquals(1f, uniform(rec, "uHasCameraTexture")!![0])
        assertEquals(0.8f, uniform(rec, "uTransferStrength")!![0], 1e-6f)
        assertEquals(0.2f, uniform(rec, "uTransferFeather")!![0], 1e-6f)
        assertEquals("camera texture unit for face mesh", 2f, uniform(rec, "uCameraTexture")!![0])
        assertEquals("transfer mask unit for face mesh", 3f, uniform(rec, "uTransferMask")!![0])
        assertEquals(78, rec.boundTextures[2])
        assertEquals(91, rec.boundTextures[3])

        // No mask/strength => transfer flag off; authored face texture path has no mask bound.
        faceMesh.render(
            viewProjectionMatrix = identity16(), textureId = 1, maskId = null, opacity = 1f,
            program = materials.programFaceTextureTransfer, faceState = trackingFaceState(),
            cameraTextureId = 78, transferMaskId = 0, transferStrength = 0f,
            partsMask = FaceMeshParts.ALL
        )
        rec = SoftwareGl.elementDrawRecords.last()
        assertEquals("inactive face transfer must clear mask flag", 0f, uniform(rec, "uHasTransferMask")!![0])
        assertTrue("inactive face transfer must not bind a mask", (rec.boundTextures[3] ?: 0) == 0)
    }

    @Test
    fun liveTransferPathHasNoCpuBitmapExtractionOrReadback() {
        val livePathSources = listOf(
            "render/RenderGraph.kt",
            "render/CompositionSurface.kt",
            "render/FaceMeshRenderer.kt",
            "render/SpriteRenderer.kt",
            "render/ModelRenderer.kt",
            "render/FacialTransferFrame.kt",
            "render/MaterialRegistry.kt",
            "governor/FacialTransferPolicy.kt"
        )
        for (rel in livePathSources) {
            val text = sourceText("src/main/java/com/example/engine/$rel")
            assertFalse("$rel must not read back GPU pixels in the live path", text.contains("glReadPixels"))
            assertFalse("$rel must not copy GPU pixels to CPU bitmaps", text.contains("copyPixelsFromBuffer"))
            assertFalse("$rel must not allocate per-frame bitmaps", text.contains("Bitmap.createBitmap"))
        }
    }
}
