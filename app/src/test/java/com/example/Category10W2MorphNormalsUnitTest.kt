package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.render.GlbLoader
import com.example.engine.render.GlbMorph
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Category 10 W2 (P-W2.1) — morph target NORMAL deltas: parsing, blending/normalization, and
 * position-only compatibility. TANGENT remains unconsumed by design.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W2MorphNormalsUnitTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun mesh(
        positions: FloatArray,
        normals: FloatArray,
        targets: List<GlbLoader.MorphTarget>
    ): GlbLoader.GlbMesh = GlbLoader.GlbMesh(
        vao = 0, vbo = 0, ibo = 0, indexCount = 0, materialIndex = 0,
        hasNormals = true, hasTexCoords = false,
        cpuPositions = positions,
        cpuNormals = normals,
        morphTargets = targets,
        morphPositionVbo = 1
    )

    @Test
    fun computeNormalsBlendsAndNormalizesNormalDeltas() {
        val basePositions = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f)
        val baseNormals = floatArrayOf(0f, 1f, 0f, 0f, 1f, 0f)
        val target = GlbLoader.MorphTarget(
            positionDeltas = FloatArray(6),
            normalDeltas = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)
        )
        val m = mesh(basePositions, baseNormals, listOf(target))
        val out = FloatArray(6)
        val count = GlbMorph.computeNormals(m, floatArrayOf(1f), out)
        assertEquals(1, count)
        // vertex 0: (0,1,0) + (1,0,0) = (1,1,0) normalized → (0.7071, 0.7071, 0)
        assertEquals(0.7071f, out[0], 1e-3f)
        assertEquals(0.7071f, out[1], 1e-3f)
        assertEquals(0f, out[2], 1e-3f)
        // vertex 1: (0,1,0) + (0,1,0) = (0,2,0) normalized → (0,1,0)
        assertEquals(0f, out[3], 1e-3f)
        assertEquals(1f, out[4], 1e-3f)
        assertEquals(0f, out[5], 1e-3f)
        val len = sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2])
        assertEquals(1f, len, 1e-4f)
    }

    @Test
    fun positionOnlyTargetsLeaveNormalsAtRestAndDoNotAddNormalDeltas() {
        val m = mesh(
            floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 1f, 0f),
            listOf(GlbLoader.MorphTarget(floatArrayOf(0f, 1f, 0f)))
        )
        assertFalse(m.hasMorphNormalTargets)
        val out = FloatArray(3)
        GlbMorph.computeNormals(m, floatArrayOf(1f), out)
        assertEquals(0f, out[0], 1e-6f)
        assertEquals(1f, out[1], 1e-6f)
        assertEquals(0f, out[2], 1e-6f)
        // Position morph still works exactly as before.
        val posOut = FloatArray(3)
        GlbMorph.computePositions(m, floatArrayOf(1f), posOut)
        assertEquals(1f, posOut[1], 1e-6f)
    }

    @Test
    fun loaderParsesOptionalNormalDeltasOnlyWhenPresent() {
        val dir = File(context.cacheDir, "w2_morph_normals_${System.nanoTime()}").apply { mkdirs() }
        val file = writeGlb(dir, "morph_normals.glb", withNormals = true)
        val model = GlbLoader().load(file)
        assertNotNull(model)
        val target = model!!.meshes.first().morphTargets.first()
        assertEquals(3, target.positionDeltas.size)
        assertEquals(3, target.normalDeltas.size)
        assertEquals(1f, target.normalDeltas[0], 1e-6f)
        assertTrue(model.meshes.first().hasMorphNormalTargets)

        val noNormalDir = File(context.cacheDir, "w2_morph_normals_off_${System.nanoTime()}").apply { mkdirs() }
        val noNormalFile = writeGlb(noNormalDir, "morph_pos_only.glb", withNormals = false)
        val posOnly = GlbLoader().load(noNormalFile)
        assertNotNull(posOnly)
        val posTarget = posOnly!!.meshes.first().morphTargets.first()
        assertEquals(3, posTarget.positionDeltas.size)
        assertTrue(posTarget.normalDeltas.isEmpty())
        assertFalse(posOnly.meshes.first().hasMorphNormalTargets)
    }

    // Builds a 1-vertex triangle-free GLB: base POSITION + NORMAL, one target with optional NORMAL.
    private fun writeGlb(dir: File, name: String, withNormals: Boolean): File {
        val values = ArrayList<Float>().apply {
            addAll(listOf(0f, 0f, 0f))                 // base position
            addAll(listOf(0f, 1f, 0f))                 // base normal
            addAll(listOf(0f, 1f, 0f))                 // target position delta
            if (withNormals) addAll(listOf(1f, 0f, 0f)) // target normal delta
        }
        val bin = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in values) bin.putFloat(v)

        val accessors = JSONArray()
            .put(JSONObject().put("bufferView", 0).put("byteOffset", 0).put("componentType", 5126)
                .put("count", 1).put("type", "VEC3"))
            .put(JSONObject().put("bufferView", 0).put("byteOffset", 12).put("componentType", 5126)
                .put("count", 1).put("type", "VEC3"))
            .put(JSONObject().put("bufferView", 0).put("byteOffset", 24).put("componentType", 5126)
                .put("count", 1).put("type", "VEC3"))
        if (withNormals) {
            accessors.put(JSONObject().put("bufferView", 0).put("byteOffset", 36)
                .put("componentType", 5126).put("count", 1).put("type", "VEC3"))
        }
        val target = JSONObject().put("POSITION", 2)
        if (withNormals) target.put("NORMAL", 3)
        val json = JSONObject()
            .put("asset", JSONObject().put("version", "2.0"))
            .put("buffers", JSONArray().put(JSONObject().put("byteLength", bin.capacity())))
            .put("bufferViews", JSONArray().put(
                JSONObject().put("buffer", 0).put("byteOffset", 0).put("byteLength", bin.capacity())
            ))
            .put("accessors", accessors)
            .put("meshes", JSONArray().put(JSONObject().put("primitives", JSONArray().put(
                JSONObject().put("attributes", JSONObject().put("POSITION", 0).put("NORMAL", 1))
                    .put("targets", JSONArray().put(target))
            ))))
        val file = File(dir, name)
        writeGlbFile(file, json, bin.array())
        return file
    }

    private fun writeGlbFile(file: File, json: JSONObject, bin: ByteArray) {
        val raw = json.toString().toByteArray(Charsets.UTF_8)
        val jsonPad = (4 - raw.size % 4) % 4
        val binPad = (4 - bin.size % 4) % 4
        val jsonLen = raw.size + jsonPad
        val binLen = bin.size + binPad
        val total = 12 + 8 + jsonLen + 8 + binLen
        val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(0x46546C67).putInt(2).putInt(total)
        out.putInt(jsonLen).putInt(0x4E4F534A)
        out.put(raw); repeat(jsonPad) { out.put(' '.code.toByte()) }
        out.putInt(binLen).putInt(0x004E4942)
        out.put(bin); repeat(binPad) { out.put(0) }
        file.parentFile?.mkdirs()
        file.writeBytes(out.array())
    }
}
