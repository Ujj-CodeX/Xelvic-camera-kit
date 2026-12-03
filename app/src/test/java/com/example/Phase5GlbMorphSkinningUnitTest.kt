package com.example

import android.content.Context
import android.opengl.GLES30
import android.opengl.Matrix
import androidx.test.core.app.ApplicationProvider
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.GlbLoader
import com.example.engine.render.GlbMorph
import com.example.engine.render.GlbSkinning
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Phase 5 — "glTF morph targets and skinning" (Geometry & Head Binding audit, Section 06).
 *
 * Covers:
 *  - morph target parsing and weighted position deltas (CPU helper + compile-time signal binding);
 *  - skin parsing, joint palette composition, and two-bone position/normal skinning;
 *  - conformance fixtures: sparse accessors, uint32 indices, samplers, matrix-authored nodes;
 *  - joint/morph budget clipping.
 *
 * The fixtures are synthetic GLB files written to the test cache dir; no device/GL context is used.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase5GlbMorphSkinningUnitTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Morph math + binding
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testMorphWeightsAndPositionDeltas() {
        val base = floatArrayOf(0f, 0f, 0f, 1f, 1f, 1f)
        val mesh = syntheticMesh(
            positions = base,
            targets = listOf(floatArrayOf(0f, 1f, 0f, 0f, 0f, 2f)),
            defaultWeights = floatArrayOf(0.5f)
        )
        val weights = FloatArray(1)
        val signalSlots = floatArrayOf(0.8f)
        val bindings = listOf(
            com.example.engine.scene.MorphBinding(targetIndex = 0, signalSlot = 0, scale = 1f, offset = 0f)
        )
        assertEquals(1, GlbMorph.computeWeights(mesh, bindings, signalSlots, weights))
        assertEquals(0.8f, weights[0], 1e-6f)

        val out = FloatArray(base.size)
        assertEquals(1, GlbMorph.computePositions(mesh, weights, out))
        assertEquals(0f, out[0], 1e-6f)
        assertEquals(0.8f, out[1], 1e-6f)
        assertEquals(0f, out[2], 1e-6f)
        assertEquals(1f, out[3], 1e-6f)
        assertEquals(1f, out[4], 1e-6f)
        assertEquals(2.6f, out[5], 1e-6f)

        // Defaults are used when no bindings are supplied.
        val emptyWeights = FloatArray(1)
        assertEquals(1, GlbMorph.computeWeights(mesh, emptyList(), signalSlots, emptyWeights))
        assertEquals(0.5f, emptyWeights[0], 1e-6f)
    }

    @Test
    fun testCompilerMorphBindingsResolveSignalsAndRequestBlendshapes() {
        val manifest = modelManifest(
            nodeExtra = "\"morphWeights\": [ { \"target\": 0, \"signal\": \"face.blend.jawOpen\", " +
                "\"scale\": 0.8, \"offset\": 0.1 } ]"
        )
        val validation = PackageValidator.validateManifest(manifest)
        assertTrue("Morph manifest must validate: ${validation.errorReason}", validation.isValid)
        val effect = Compiler.compile(manifest, tempDir("p5_morph"))
        val node = effect.nodes.first { it.type == "model" }
        assertEquals(1, node.morphBindings.size)
        val binding = node.morphBindings[0]
        assertEquals(0, binding.targetIndex)
        assertEquals(effect.signalBus.slotIndexMap["face.blend.jawOpen"], binding.signalSlot)
        assertEquals(0.8f, binding.scale, 1e-6f)
        assertEquals(0.1f, binding.offset, 1e-6f)
        assertTrue(
            "The tracker must be asked for jawOpen",
            "jawOpen" in effect.requestedBlendshapes
        )
    }

    @Test
    fun testInvalidMorphBindingsFailClosed() {
        val validateFailCases = listOf(
            "\"morphWeights\": [ { \"target\": 9, \"signal\": \"face.blend.jawOpen\" } ]",
            "\"morphWeights\": [ { \"target\": 0 } ]",
            "\"morphWeights\": [ ${
                (0 until 9).joinToString(",") {
                    "{ \"target\": ${it % 8}, \"signal\": \"face.blend.jawOpen\" }"
                }
            } ]"
        )
        for (extra in validateFailCases) {
            val manifest = modelManifest(nodeExtra = extra)
            assertFalse("Morph case must fail validation: $extra", PackageValidator.validateManifest(manifest).isValid)
            try {
                Compiler.compile(manifest, tempDir("p5_bad_morph"))
                fail("Morph case must fail compilation: $extra")
            } catch (_: IllegalArgumentException) {
            }
        }

        // An unknown signal is only detectable once the slot map exists, so the Compiler is the
        // fail-closed gate here.
        val unknownSignal = modelManifest(
            nodeExtra = "\"morphWeights\": [ { \"target\": 0, \"signal\": \"not.a.signal\" } ]"
        )
        try {
            Compiler.compile(unknownSignal, tempDir("p5_unknown_signal"))
            fail("Unknown morph signal must fail compilation")
        } catch (_: IllegalArgumentException) {
        }

        // morphWeights are model-only.
        val sprite = modelManifest(nodeExtra = "\"morphWeights\": [ { \"target\": 0, \"signal\": \"face.blend.jawOpen\" } ]")
        sprite.getJSONArray("nodes").getJSONObject(0).put("type", "sprite")
        assertFalse(PackageValidator.validateManifest(sprite).isValid)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Skinning math
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testTwoBoneSkinningPaletteAndBlend() {
        val loader = GlbLoader()
        val glb = buildSkinGlb()
        val file = tempDir("p5_skin").resolve("skin.glb")
        writeGlb(file, glb.json, glb.bin)
        val model = loader.load(file)
        assertNotNull("Skin fixture must load", model)
        val mesh = model!!.meshes.first()
        val skin = model.skins.first()
        assertEquals(2, skin.jointNodeIndices.size)
        assertEquals(12, mesh.cpuJoints.size)
        assertEquals(12, mesh.cpuWeights.size)

        // Joint node 0 at origin, joint node 1 translated +1 on X (root-relative matrices).
        val nodes = model.nodes
        Matrix.setIdentityM(nodes[1].rootRelativeMatrix, 0)
        Matrix.setIdentityM(nodes[2].rootRelativeMatrix, 0)
        Matrix.translateM(nodes[2].rootRelativeMatrix, 0, 1f, 0f, 0f)

        val palette = FloatArray(GlbLoader.MAX_JOINTS * 16)
        val jointCount = GlbSkinning.computePalette(skin, nodes, palette)
        assertEquals(2, jointCount)

        val pos = floatArrayOf(0f, 0f, 0f)
        val out = FloatArray(3)
        GlbSkinning.skinPosition(
            position = pos, posOffset = 0,
            joints = mesh.cpuJoints, jointOffset = 0,
            weights = mesh.cpuWeights, weightOffset = 0,
            palette = palette, paletteJointCount = jointCount,
            out = out, outOffset = 0
        )
        // Vertex 0 blends joint 0 (identity) and joint 1 (+1 X) at 0.5/0.5.
        assertEquals(0.5f, out[0], 1e-5f)
        assertEquals(0f, out[1], 1e-5f)
        assertEquals(0f, out[2], 1e-5f)

        val normalOut = FloatArray(3)
        GlbSkinning.skinNormal(
            normal = floatArrayOf(0f, 1f, 0f), normalOffset = 0,
            joints = mesh.cpuJoints, jointOffset = 0,
            weights = mesh.cpuWeights, weightOffset = 0,
            palette = palette, paletteJointCount = jointCount,
            out = normalOut, outOffset = 0
        )
        assertEquals(0f, normalOut[0], 1e-5f)
        assertEquals(1f, normalOut[1], 1e-5f)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Conformance fixtures
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testSparseAccessorOverrideLoads() {
        val buffer = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        // Base positions: three zero vec3 (36 bytes), sparse index [1], sparse value [9,9,9].
        buffer.position(36)
        buffer.putShort(1)
        buffer.position(40)
        buffer.putFloat(9f).putFloat(9f).putFloat(9f)
        val json = baseMeshJson(
            positionView = 0,
            positionCount = 3,
            extraBufferViews = JSONArray()
                .put(JSONObject().put("buffer", 0).put("byteOffset", 36).put("byteLength", 2))
                .put(JSONObject().put("buffer", 0).put("byteOffset", 40).put("byteLength", 12)),
            positionAccessorExtra = JSONObject().put(
                "sparse", JSONObject()
                    .put("count", 1)
                    .put("indices", JSONObject().put("bufferView", 1).put("componentType", 5123))
                    .put("values", JSONObject().put("bufferView", 2))
            )
        )
        val model = loadGlb("sparse.glb", json, buffer.array())
        val positions = model.meshes.first().cpuPositions
        assertEquals(0f, positions[0], 1e-6f)
        assertEquals(9f, positions[3], 1e-6f)
        assertEquals(9f, positions[4], 1e-6f)
        assertEquals(9f, positions[5], 1e-6f)
    }

    @Test
    fun testUint32IndicesArePreserved() {
        val buffer = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        // Positions at 0 (zero), uint32 indices [0, 1, 70000] at 36.
        buffer.position(36)
        buffer.putInt(0).putInt(1).putInt(70000)
        val json = baseMeshJson(
            positionView = 0,
            positionCount = 3,
            indexView = 1,
            indexAccessorComponentType = 5125,
            extraBufferViews = JSONArray()
                .put(JSONObject().put("buffer", 0).put("byteOffset", 36).put("byteLength", 12))
        )
        val model = loadGlb("uint32.glb", json, buffer.array())
        val mesh = model.meshes.first()
        assertEquals(GLES30.GL_UNSIGNED_INT, mesh.indexType)
        assertNotNull(mesh.cpuIndicesInt)
        assertEquals(70000, mesh.cpuIndicesInt!![2])
    }

    @Test
    fun testSamplerAndMatrixNodeConformance() {
        val samplers = JSONArray().put(
            JSONObject()
                .put("magFilter", 9729)
                .put("minFilter", 9984)
                .put("wrapS", 33071)
                .put("wrapT", 33648)
        )
        val matrix = FloatArray(16)
        Matrix.setIdentityM(matrix, 0)
        matrix[12] = 2f
        val matrixArr = JSONArray()
        for (v in matrix) matrixArr.put(v)
        val json = JSONObject()
            .put("asset", JSONObject().put("version", "2.0"))
            .put("samplers", samplers)
            .put("nodes", JSONArray().put(JSONObject().put("name", "matrixNode").put("matrix", matrixArr)))
        val model = loadGlb("matrix_sampler.glb", json, null)
        assertEquals(1, model.samplers.size)
        assertEquals(GLES30.GL_LINEAR, model.samplers[0].magFilter)
        assertEquals(GLES30.GL_NEAREST_MIPMAP_NEAREST, model.samplers[0].minFilter)
        assertEquals(GLES30.GL_CLAMP_TO_EDGE, model.samplers[0].wrapS)
        assertEquals(GLES30.GL_MIRRORED_REPEAT, model.samplers[0].wrapT)
        assertNotNull(model.nodes.first().baseMatrix)
        assertEquals(2f, model.nodes.first().baseMatrix!![12], 1e-5f)
    }

    @Test
    fun testSkinAndMorphBudgetsClipAtTheEngineCaps() {
        val loader = GlbLoader()
        val joints = JSONArray()
        for (i in 0 until 40) joints.put(0)
        val targets = JSONArray()
        for (i in 0 until 9) targets.put(JSONObject().put("POSITION", 0))
        val json = JSONObject()
            .put("asset", JSONObject().put("version", "2.0"))
            .put("buffers", JSONArray().put(JSONObject().put("byteLength", 64)))
            .put("bufferViews", JSONArray().put(JSONObject().put("buffer", 0).put("byteOffset", 0).put("byteLength", 36)))
            .put("accessors", JSONArray().put(
                JSONObject().put("bufferView", 0).put("componentType", 5126).put("count", 3)
                    .put("type", "VEC3").put("min", JSONArray(listOf(0f, 0f, 0f)))
                    .put("max", JSONArray(listOf(0f, 0f, 0f)))
            ))
            .put("meshes", JSONArray().put(JSONObject().put("primitives", JSONArray().put(
                JSONObject().put("attributes", JSONObject().put("POSITION", 0)).put("targets", targets)
            ))))
            .put("skins", JSONArray().put(JSONObject().put("joints", joints)))
        val file = tempDir("p5_budget").resolve("budget.glb")
        writeGlb(file, json, ByteArray(64))
        val model = loader.load(file)
        assertNotNull(model)
        assertTrue("Joint budget must be reported", model!!.jointBudgetExceeded)
        assertEquals(GlbLoader.MAX_JOINTS, model.skins.first().jointNodeIndices.size)
        assertTrue("Morph budget must be reported", model.morphBudgetExceeded)
        assertEquals(GlbLoader.MAX_MORPH_TARGETS, model.meshes.first().morphTargets.size)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Capability advertising
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testPhase5CapabilitiesAreAdvertised() {
        val supported = CapabilityRegistry.getAllSupportedFeatures()
        for (feature in listOf(
            "model.morphTargets@1",
            "model.skinning@1",
            "model.samplers@1",
            "model.sparseAccessors@1",
            "model.uint32Indices@1",
            "model.matrixNodes@1",
            "model.uriImages@1"
        )) {
            assertTrue("$feature must be advertised", feature in supported)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Fixtures / helpers
    // ---------------------------------------------------------------------------------------------

    private data class GlbBytes(val json: JSONObject, val bin: ByteArray?)

    private fun modelManifest(nodeExtra: String): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "p5_model",
          "name": "Phase 5 Model",
          "version": "1.0.0",
          "assets": [ { "id": "mesh", "type": "model", "path": "mesh.glb" } ],
          "nodes": [
            {
              "id": "prop",
              "type": "model",
              "asset": "mesh",
              "transform": { "rotationFollow": "full" }${
            if (nodeExtra.isBlank()) "" else ", $nodeExtra"
        }
            }
          ]
        }
        """.trimIndent()
    )

    private fun syntheticMesh(
        positions: FloatArray,
        targets: List<FloatArray>,
        defaultWeights: FloatArray
    ): GlbLoader.GlbMesh = GlbLoader.GlbMesh(
        vao = 0,
        vbo = 0,
        ibo = 0,
        indexCount = positions.size / 3,
        materialIndex = 0,
        hasNormals = false,
        hasTexCoords = false,
        cpuPositions = positions,
        cpuIndices = null,
        cpuNormals = FloatArray(0),
        cpuTexCoords = FloatArray(0),
        morphTargets = targets.map { GlbLoader.MorphTarget(it) },
        defaultMorphWeights = defaultWeights,
        morphPositionVbo = 1
    )

    private fun baseMeshJson(
        positionView: Int,
        positionCount: Int,
        indexView: Int = -1,
        indexAccessorComponentType: Int = 5123,
        extraBufferViews: JSONArray = JSONArray(),
        positionAccessorExtra: JSONObject = JSONObject()
    ): JSONObject {
        val views = JSONArray()
            .put(JSONObject().put("buffer", 0).put("byteOffset", 0).put("byteLength", positionCount * 12))
        for (i in 0 until extraBufferViews.length()) views.put(extraBufferViews.getJSONObject(i))

        val accessors = JSONArray().put(
            JSONObject()
                .put("bufferView", positionView)
                .put("componentType", 5126)
                .put("count", positionCount)
                .put("type", "VEC3")
                .put(
                    "min",
                    JSONArray(listOf(0f, 0f, 0f))
                )
                .put(
                    "max",
                    JSONArray(listOf(0f, 0f, 0f))
                )
                .apply {
                    for (key in positionAccessorExtra.keys()) put(key, positionAccessorExtra.get(key))
                }
        )
        val attrs = JSONObject().put("POSITION", 0)
        val primitive = JSONObject().put("attributes", attrs)
        if (indexView >= 0) {
            accessors.put(
                JSONObject()
                    .put("bufferView", indexView)
                    .put("componentType", indexAccessorComponentType)
                    .put("count", 3)
                    .put("type", "SCALAR")
            )
            primitive.put("indices", 1)
        }
        return JSONObject()
            .put("asset", JSONObject().put("version", "2.0"))
            .put("buffers", JSONArray().put(JSONObject().put("byteLength", 64)))
            .put("bufferViews", views)
            .put("accessors", accessors)
            .put("meshes", JSONArray().put(JSONObject().put("primitives", JSONArray().put(primitive))))
            .put("nodes", JSONArray().put(JSONObject().put("mesh", 0)))
    }

    private fun buildSkinGlb(): GlbBytes {
        val buffer = ByteBuffer.allocate(280).order(ByteOrder.LITTLE_ENDIAN)
        // Positions (offset 0): 3 zero vec3.
        // Morph delta (36): [0,1,0] for each vertex.
        for (v in 0 until 3) {
            buffer.position(36 + v * 12)
            buffer.putFloat(0f).putFloat(1f).putFloat(0f)
        }
        // Indices (72): 0,1,2.
        buffer.position(72)
        buffer.putShort(0).putShort(1).putShort(2)
        // JOINTS_0 (80): 12 ubytes [0,1,0,0] per vertex.
        buffer.position(80)
        for (v in 0 until 3) {
            buffer.put(0).put(1).put(0).put(0)
        }
        // WEIGHTS_0 (92): 0.5/0.5.
        buffer.position(92)
        for (v in 0 until 3) {
            buffer.putFloat(0.5f).putFloat(0.5f).putFloat(0f).putFloat(0f)
        }
        // Inverse bind matrices (144): two identity MAT4.
        for (j in 0 until 2) {
            buffer.position(144 + j * 64)
            buffer.putFloat(1f).putFloat(0f).putFloat(0f).putFloat(0f)
            buffer.putFloat(0f).putFloat(1f).putFloat(0f).putFloat(0f)
            buffer.putFloat(0f).putFloat(0f).putFloat(1f).putFloat(0f)
            buffer.putFloat(0f).putFloat(0f).putFloat(0f).putFloat(1f)
        }

        val views = JSONArray()
            .put(JSONObject().put("buffer", 0).put("byteOffset", 0).put("byteLength", 36))    // 0 pos
            .put(JSONObject().put("buffer", 0).put("byteOffset", 36).put("byteLength", 36))   // 1 morph
            .put(JSONObject().put("buffer", 0).put("byteOffset", 72).put("byteLength", 6))    // 2 idx
            .put(JSONObject().put("buffer", 0).put("byteOffset", 80).put("byteLength", 12))   // 3 joints
            .put(JSONObject().put("buffer", 0).put("byteOffset", 92).put("byteLength", 48))   // 4 weights
            .put(JSONObject().put("buffer", 0).put("byteOffset", 144).put("byteLength", 128)) // 5 ibm
        val accessors = JSONArray()
            .put(JSONObject().put("bufferView", 0).put("componentType", 5126).put("count", 3).put("type", "VEC3")
                .put("min", JSONArray(listOf(0f, 0f, 0f))).put("max", JSONArray(listOf(0f, 0f, 0f))))
            .put(JSONObject().put("bufferView", 1).put("componentType", 5126).put("count", 3).put("type", "VEC3"))
            .put(JSONObject().put("bufferView", 2).put("componentType", 5123).put("count", 3).put("type", "SCALAR"))
            .put(JSONObject().put("bufferView", 3).put("componentType", 5121).put("count", 3).put("type", "VEC4"))
            .put(JSONObject().put("bufferView", 4).put("componentType", 5126).put("count", 3).put("type", "VEC4"))
            .put(JSONObject().put("bufferView", 5).put("componentType", 5126).put("count", 2).put("type", "MAT4"))
        val mesh = JSONObject()
            .put("weights", JSONArray(listOf(0.5f)))
            .put("primitives", JSONArray().put(
                JSONObject()
                    .put("attributes", JSONObject()
                        .put("POSITION", 0)
                        .put("JOINTS_0", 3)
                        .put("WEIGHTS_0", 4))
                    .put("indices", 2)
                    .put("targets", JSONArray().put(JSONObject().put("POSITION", 1)))
            ))
        val nodes = JSONArray()
            .put(JSONObject().put("name", "skinned").put("mesh", 0).put("skin", 0))
            .put(JSONObject().put("name", "joint0"))
            .put(JSONObject().put("name", "joint1"))
        val json = JSONObject()
            .put("asset", JSONObject().put("version", "2.0"))
            .put("buffers", JSONArray().put(JSONObject().put("byteLength", 280)))
            .put("bufferViews", views)
            .put("accessors", accessors)
            .put("meshes", JSONArray().put(mesh))
            .put("nodes", nodes)
            .put("skins", JSONArray().put(
                JSONObject()
                    .put("joints", JSONArray(listOf(1, 2)))
                    .put("inverseBindMatrices", 5)
            ))
        return GlbBytes(json, buffer.array())
    }

    private fun loadGlb(name: String, json: JSONObject, bin: ByteArray?): GlbLoader.GlbModel {
        val file = tempDir("p5_fixtures").resolve(name)
        writeGlb(file, json, bin)
        val model = GlbLoader().load(file)
        assertNotNull("$name must load", model)
        return model!!
    }

    private fun writeGlb(file: File, json: JSONObject, bin: ByteArray?) {
        file.parentFile?.mkdirs()
        val jsonBytes = json.toString().toByteArray(Charsets.UTF_8)
        val jsonPad = (4 - jsonBytes.size % 4) % 4
        val jsonLen = jsonBytes.size + jsonPad
        val binPad = if (bin != null) (4 - bin.size % 4) % 4 else 0
        val binLen = (bin?.size ?: 0) + binPad
        val total = 12 + 8 + jsonLen + (if (bin != null) 8 + binLen else 0)
        val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(0x46546C67)
        out.putInt(2)
        out.putInt(total)
        out.putInt(jsonLen)
        out.putInt(0x4E4F534A)
        out.put(jsonBytes)
        repeat(jsonPad) { out.put(' '.code.toByte()) }
        if (bin != null) {
            out.putInt(binLen)
            out.putInt(0x004E4942)
            out.put(bin)
            repeat(binPad) { out.put(0) }
        }
        file.writeBytes(out.array())
    }

    private fun tempDir(name: String): File = File(context.cacheDir, name).apply { mkdirs() }
}
