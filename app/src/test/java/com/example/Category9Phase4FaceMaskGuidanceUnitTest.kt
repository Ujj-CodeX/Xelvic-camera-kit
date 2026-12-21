package com.example

import com.example.engine.pkg.PackageBudgets
import com.example.engine.pkg.PackageValidator
import org.json.JSONArray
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
 * P4.7 — explicit role-based face-mask size guidance (WARN-first) and ASTC/WebP dimension reuse.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase4FaceMaskGuidanceUnitTest {

    @Test
    fun roleInferenceIsExplicitOnly() {
        assertEquals(
            PackageBudgets.FaceMaskRole.EYE_COLOR,
            PackageBudgets.inferFaceMaskRole(JSONObject().put("type", "eyeColor"))
        )
        assertEquals(
            PackageBudgets.FaceMaskRole.LIPS,
            PackageBudgets.inferFaceMaskRole(JSONObject().put("type", "recolor").put("mask", "\$mask:lips"))
        )
        assertEquals(
            PackageBudgets.FaceMaskRole.LASHES_EYESHADOW,
            PackageBudgets.inferFaceMaskRole(JSONObject().put("type", "faceMesh").put("region", "eyeshadow"))
        )
        assertEquals(
            PackageBudgets.FaceMaskRole.BLUSH_FACE_PAINT,
            PackageBudgets.inferFaceMaskRole(JSONObject().put("type", "faceMesh").put("region", "face_oval"))
        )
        assertEquals(
            PackageBudgets.FaceMaskRole.BLUSH_FACE_PAINT,
            PackageBudgets.inferFaceMaskRole(JSONObject().put("type", "post").put("mask", "\$mask:skin"))
        )
        // Unknown/absent roles emit no rule; no keyword guessing on arbitrary texture names.
        assertEquals(null, PackageBudgets.inferFaceMaskRole(JSONObject().put("type", "faceMesh").put("region", "nose_bridge")))
        assertEquals(null, PackageBudgets.inferFaceMaskRole(JSONObject().put("type", "sprite")))
        assertEquals(null, PackageBudgets.inferFaceMaskRole(JSONObject().put("type", "recolor").put("mask", "\$mask:cheeks_x")))
    }

    @Test
    fun oversizedLipsMaskWarnsWithoutRejectingAndUnknownRolesStaySilent() {
        val dir = tempDir()
        try {
            // 512x512 PNG header is enough for ImageDimensions (IHDR only).
            writePng(dir, "assets/lips_big.png", 512, 512)
            writePng(dir, "assets/lips_ok.png", 250, 250)
            writePng(dir, "assets/unknown.png", 1024, 1024)

            val over = manifest(
                asset = "lips_mask", path = "assets/lips_big.png",
                node = JSONObject().put("id", "lip_tint").put("type", "recolor")
                    .put("mask", "\$mask:lips").put("material", "mat_lips")
            )
            val overResult = PackageBudgets.validateContent(over, dir)
            assertTrue("WARN-first must not reject: ${overResult.errorReason}", overResult.isValid)
            val warn = overResult.warnings.single { it.startsWith("budget.faceMaskSize:") }
            assertTrue(warn, warn.contains("lips_big.png") && warn.contains("512x512") &&
                warn.contains("lips guidance of 250px"))

            val atLimit = manifest(
                asset = "lips_mask", path = "assets/lips_ok.png",
                node = JSONObject().put("id", "lip_tint").put("type", "recolor")
                    .put("mask", "\$mask:lips").put("material", "mat_lips")
            )
            assertTrue(PackageBudgets.validateContent(atLimit, dir).warnings.none { it.startsWith("budget.faceMaskSize:") })

            val unknown = manifest(
                asset = "other", path = "assets/unknown.png",
                node = JSONObject().put("id", "prop").put("type", "sprite").put("material", "mat_lips")
            )
            assertTrue(PackageBudgets.validateContent(unknown, dir).warnings.none { it.startsWith("budget.faceMaskSize:") })

            // Material without a mask asset emits no rule even when the node role is known.
            val noMaskAsset = manifest(
                asset = "lips_mask", path = "assets/lips_big.png",
                node = JSONObject().put("id", "lip_tint").put("type", "recolor")
                    .put("mask", "\$mask:lips").put("material", "mat_plain"),
                maskParam = false
            )
            assertTrue(PackageBudgets.validateContent(noMaskAsset, dir).warnings.none { it.startsWith("budget.faceMaskSize:") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun astcAndWebpMaskDimensionsAreCheckedByTheReusedReader() {
        val dir = tempDir()
        try {
            writeAstc(dir, "assets/eye_big.astc", 256, 256)
            writeWebpVp8x(dir, "assets/blush.webp", 600, 400)

            val eye = manifest(
                asset = "eye_mask", path = "assets/eye_big.astc",
                node = JSONObject().put("id", "eye").put("type", "eyeColor").put("material", "mat_lips")
            )
            val eyeWarn = PackageBudgets.validateContent(eye, dir).warnings
                .single { it.startsWith("budget.faceMaskSize:") }
            assertTrue(eyeWarn, eyeWarn.contains("eye color guidance of 64px"))

            val blush = manifest(
                asset = "blush_mask", path = "assets/blush.webp",
                node = JSONObject().put("id", "blush").put("type", "faceMesh")
                    .put("region", "face_oval").put("material", "mat_lips")
            )
            val blushWarn = PackageBudgets.validateContent(blush, dir).warnings
                .single { it.startsWith("budget.faceMaskSize:") }
            assertTrue(blushWarn, blushWarn.contains("600x400") && blushWarn.contains("450px"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun theBundledCorpusGainsNoFaceMaskWarningsAndStillValidates() {
        val filters = listOf(File("app/src/main/assets/filters"), File("src/main/assets/filters"))
            .firstOrNull { it.isDirectory }
        assertNotNull("filters directory must exist", filters)
        var packages = 0
        for (dir in filters!!.listFiles()?.sortedBy { it.name } ?: emptyList()) {
            val manifestFile = File(dir, "manifest.json")
            if (!manifestFile.isFile) continue
            packages++
            val json = JSONObject(manifestFile.readText())
            val manifestVal = PackageValidator.validateManifest(json)
            assertTrue("${dir.name}: ${manifestVal.errorReason}", manifestVal.isValid)
            val contentVal = PackageBudgets.validateContent(json, dir)
            assertTrue("${dir.name}: ${contentVal.errorReason}", contentVal.isValid)
            assertTrue(
                "${dir.name} must not gain a faceMaskSize warning: ${contentVal.warnings}",
                contentVal.warnings.none { it.startsWith("budget.faceMaskSize:") }
            )
        }
        assertTrue("expected the full bundled corpus", packages >= 17)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun tempDir(): File = File.createTempFile("xelvic_p47_", "").let {
        it.delete()
        it.mkdirs()
        it
    }

    private fun manifest(
        asset: String,
        path: String,
        node: JSONObject,
        maskParam: Boolean = true
    ): JSONObject = JSONObject().apply {
        put("schema", "xfilter/3")
        put("id", "p47_mask_guidance")
        put("name", "P4.7 mask guidance")
        put("assets", JSONArray().apply {
            put(JSONObject().apply { put("id", asset); put("type", "mask"); put("path", path) })
        })
        put("materials", JSONObject().apply {
            put("mat_lips", JSONObject().apply {
                put("template", "faceTexture@1")
                put("params", JSONObject().apply {
                    put("map", "lips_mask")
                    if (maskParam) put("mask", asset)
                })
            })
            put("mat_plain", JSONObject().apply {
                put("template", "faceTexture@1")
                put("params", JSONObject().apply { put("map", "lips_mask") })
            })
        })
        put("nodes", JSONArray().apply { put(node) })
    }

    private fun writePng(dir: File, rel: String, w: Int, h: Int) {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        val header = ByteArray(24)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(header, 0)
        header[12] = 'I'.code.toByte(); header[13] = 'H'.code.toByte(); header[14] = 'D'.code.toByte(); header[15] = 'R'.code.toByte()
        header[16] = (w shr 24).toByte(); header[17] = (w shr 16).toByte(); header[18] = (w shr 8).toByte(); header[19] = w.toByte()
        header[20] = (h shr 24).toByte(); header[21] = (h shr 16).toByte(); header[22] = (h shr 8).toByte(); header[23] = h.toByte()
        f.writeBytes(header)
    }

    private fun writeAstc(dir: File, rel: String, w: Int, h: Int) {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        val out = ByteArray(16 + 16 * ((w + 3) / 4) * ((h + 3) / 4))
        out[0] = 0x13; out[1] = 0xAB.toByte(); out[2] = 0xA1.toByte(); out[3] = 0x5C
        out[4] = 4; out[5] = 4; out[6] = 1
        put24Le(out, 7, w); put24Le(out, 10, h); put24Le(out, 13, 1)
        f.writeBytes(out)
    }

    private fun writeWebpVp8x(dir: File, rel: String, w: Int, h: Int) {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        val b = ByteArray(30)
        "RIFF".toByteArray().copyInto(b, 0)
        "WEBP".toByteArray().copyInto(b, 8)
        "VP8X".toByteArray().copyInto(b, 12)
        put24Le(b, 24, w - 1)
        put24Le(b, 27, h - 1)
        f.writeBytes(b)
    }

    private fun put24Le(b: ByteArray, offset: Int, value: Int) {
        b[offset] = (value and 0xFF).toByte()
        b[offset + 1] = ((value shr 8) and 0xFF).toByte()
        b[offset + 2] = ((value shr 16) and 0xFF).toByte()
    }
}
