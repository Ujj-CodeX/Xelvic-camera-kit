package com.example

import com.example.engine.pkg.PackageBudgets
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * Category 9 Phase 6 (P6.0) — WARN-first authoring-hygiene rules (engine half):
 * P28 animation length, P31 glTF attribute format, P18 duplicate textures, orphan files.
 * All checks are advisory; a package still validates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase6AuthoringHygieneUnitTest {

    private val scratchDirs = ArrayList<File>()

    @After
    fun cleanup() {
        for (dir in scratchDirs) dir.deleteRecursively()
    }

    @Test
    fun validGltfFormatsAndShortClipProduceNoHygieneWarnings() {
        val dir = scratchDir()
        val accessors = JSONArray().apply {
            put(JSONObject().put("componentType", 5126).put("type", "VEC3").put("count", 3)
                .put("max", JSONArray().put(18.0)))
            put(JSONObject().put("componentType", 5126).put("type", "VEC3").put("count", 3))
            put(JSONObject().put("componentType", 5126).put("type", "VEC4").put("count", 3))
            put(JSONObject().put("componentType", 5126).put("type", "VEC2").put("count", 3))
            put(JSONObject().put("componentType", 5121).put("type", "VEC4").put("count", 3)
                .put("normalized", true))
            put(JSONObject().put("componentType", 5123).put("type", "VEC2").put("count", 3)
                .put("normalized", true))
            put(JSONObject().put("componentType", 5121).put("type", "VEC4").put("count", 3))
        }
        val attributes = JSONObject().apply {
            put("POSITION", 0); put("NORMAL", 1); put("TANGENT", 2); put("TEXCOORD_0", 3)
            put("COLOR_0", 4); put("TEXCOORD_1", 5); put("JOINTS_0", 6)
        }
        writeGlb(dir, "m.glb", gltf(accessors, attributes, animationMax = 18.0))
        val result = PackageBudgets.validateContent(manifest(glbAsset("m", "m.glb")), dir)
        assertTrue(result.isValid)
        assertTrue("Valid formats must stay silent: ${result.warnings}",
            result.warnings.none { it.startsWith("budget.vertexFormat:") })
        assertTrue("18s must stay silent: ${result.warnings}",
            result.warnings.none { it.startsWith("budget.animationLength:") })
    }

    @Test
    fun longClipAndInvalidAttributeFormatWarnWithoutRejecting() {
        val dir = scratchDir()
        val accessors = JSONArray().apply {
            put(JSONObject().put("componentType", 5125).put("type", "VEC2").put("count", 3)
                .put("max", JSONArray().put(20.5)))
            put(JSONObject().put("componentType", 5126).put("type", "VEC3").put("count", 3))
        }
        val attributes = JSONObject().apply { put("POSITION", 1); put("TEXCOORD_0", 0) }
        writeGlb(dir, "m.glb", gltf(accessors, attributes, animationMax = 20.5))
        val result = PackageBudgets.validateContent(manifest(glbAsset("m", "m.glb")), dir)
        assertTrue("WARN-first must not reject: ${result.errorReason}", result.isValid)
        val anim = result.warnings.single { it.startsWith("budget.animationLength:") }
        assertTrue(anim, anim.contains("20.50s") && anim.contains("18s guidance"))
        val format = result.warnings.single { it.startsWith("budget.vertexFormat:") }
        assertTrue(format, format.contains("TEXCOORD_0") && format.contains("m.glb"))
    }

    @Test
    fun duplicateTextureBytesWarn() {
        val dir = scratchDir()
        val png = pngHeader(8, 8)
        File(dir, "a.png").writeBytes(png)
        File(dir, "b.png").writeBytes(png)
        val m = manifest(
            JSONArray().put(imageAsset("a", "a.png")).put(imageAsset("b", "b.png"))
        )
        val result = PackageBudgets.validateContent(m, dir)
        assertTrue(result.isValid)
        val warn = result.warnings.single { it.startsWith("budget.textureDuplicate:") }
        assertTrue(warn, warn.contains("b.png") && warn.contains("a.png"))
    }

    @Test
    fun orphanFileWarnsButAstcFallbackDoesNot() {
        val dir = scratchDir()
        File(dir, "assets").mkdirs()
        File(dir, "assets/tex.astc").writeBytes(astcHeader(16, 16))
        File(dir, "assets/tex.png").writeBytes(pngHeader(16, 16))
        File(dir, "preview.jpg").writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
        File(dir, "README.md").writeText("authoring notes")
        val m = manifest(imageAsset("tex", "assets/tex.astc"))
        m.put("preview", JSONObject().put("path", "preview.jpg").put("role", "thumbnail"))
        val result = PackageBudgets.validateContent(m, dir)
        assertTrue(result.isValid)
        val orphans = result.warnings.filter { it.startsWith("budget.orphanFile:") }
        assertEquals(1, orphans.size)
        assertTrue(orphans[0], orphans[0].contains("README.md"))
    }

    @Test
    fun shippedCorpusPassesWithOnlyOrphanWarningsAndAstcFallbackSilent() {
        val filters = listOf(File("app/src/main/assets/filters"), File("src/main/assets/filters"))
            .firstOrNull { it.isDirectory }
        assertTrue("filters directory must exist", filters != null)
        var packages = 0
        for (dir in filters!!.listFiles()?.sortedBy { it.name } ?: emptyList()) {
            val manifestFile = File(dir, "manifest.json")
            if (!manifestFile.isFile) continue
            packages++
            val json = JSONObject(manifestFile.readText())
            val result = PackageBudgets.validateContent(json, dir)
            assertTrue("${dir.name}: ${result.errorReason}", result.isValid)
            val other = result.warnings.filterNot { it.startsWith("budget.orphanFile:") }
            assertTrue("${dir.name} unexpected hygiene warnings: $other", other.isEmpty())
            if (dir.name == "ref_astc_texture") {
                assertTrue("ref_astc_texture must stay silent: ${result.warnings}",
                    result.warnings.isEmpty())
            }
        }
        assertTrue("expected the full bundled corpus", packages >= 20)
    }

    // ---------------------------------------------------------------------------------------------

    private fun scratchDir(): File =
        Files.createTempDirectory("xelvic-p6").toFile().also { scratchDirs.add(it) }

    private fun glbAsset(id: String, path: String): JSONObject =
        JSONObject().put("id", id).put("type", "model").put("path", path)

    private fun imageAsset(id: String, path: String): JSONObject =
        JSONObject().put("id", id).put("type", "image").put("path", path)

    private fun manifest(vararg assets: JSONObject): JSONObject {
        val array = JSONArray()
        for (asset in assets) array.put(asset)
        return manifest(array)
    }

    private fun manifest(assets: JSONArray): JSONObject = JSONObject().apply {
        put("schema", "xfilter/3")
        put("id", "p6_hygiene")
        put("name", "P6 hygiene")
        put("assets", assets)
    }

    private fun gltf(
        accessors: JSONArray,
        attributes: JSONObject,
        animationMax: Double? = null
    ): JSONObject = JSONObject().apply {
        put("asset", JSONObject().put("version", "2.0"))
        put("accessors", accessors)
        put("meshes", JSONArray().put(JSONObject().put(
            "primitives",
            JSONArray().put(JSONObject().put("attributes", attributes).put("mode", 4))
        )))
        if (animationMax != null) {
            put("animations", JSONArray().put(JSONObject().apply {
                put("name", "clip")
                put("samplers", JSONArray().put(JSONObject().put("input", 0).put("output", 0)))
                put("channels", JSONArray())
            }))
        }
    }

    private fun writeGlb(dir: File, relativePath: String, json: JSONObject): File {
        val raw = json.toString().toByteArray(Charsets.UTF_8)
        val padded = if (raw.size % 4 == 0) raw.size else raw.size + (4 - raw.size % 4)
        val total = 12 + 8 + padded
        val bytes = ByteArray(total)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(0x46546C67)
        buffer.putInt(2)
        buffer.putInt(total)
        buffer.putInt(padded)
        buffer.putInt(0x4E4F534A)
        System.arraycopy(raw, 0, bytes, 20, raw.size)
        for (i in 20 + raw.size until total) bytes[i] = ' '.code.toByte()
        val file = File(dir, relativePath)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        return file
    }

    private fun pngHeader(width: Int, height: Int): ByteArray {
        val b = ByteArray(24)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(b, 0)
        writeIntBe(b, 8, 13)
        "IHDR".toByteArray().copyInto(b, 12)
        writeIntBe(b, 16, width)
        writeIntBe(b, 20, height)
        return b
    }

    private fun astcHeader(width: Int, height: Int): ByteArray {
        val b = ByteArray(16)
        byteArrayOf(0x13, 0xAB.toByte(), 0xA1.toByte(), 0x5C).copyInto(b, 0)
        b[4] = 4; b[5] = 4; b[6] = 1
        b[7] = (width and 0xFF).toByte(); b[8] = ((width shr 8) and 0xFF).toByte()
        b[10] = (height and 0xFF).toByte(); b[11] = ((height shr 8) and 0xFF).toByte()
        b[13] = 1
        return b
    }

    private fun writeIntBe(b: ByteArray, offset: Int, value: Int) {
        b[offset] = (value ushr 24).toByte()
        b[offset + 1] = (value ushr 16).toByte()
        b[offset + 2] = (value ushr 8).toByte()
        b[offset + 3] = value.toByte()
    }
}
