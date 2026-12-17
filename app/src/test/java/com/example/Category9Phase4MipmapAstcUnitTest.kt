package com.example

import com.example.engine.pkg.ImageDimensions
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.AstcSupport
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.TextureCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * P4.5 — mipmap regression and the ASTC authoring/validation path (headless).
 *
 * The ASTC visual parity itself is a device gate; this test pins the header/dimension/payload
 * contract, the capability-aware fallback routing, tier and memory accounting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase4MipmapAstcUnitTest {

    // ---------------------------------------------------------------------------------------------
    // Raster mipmaps (existing behaviour pinned)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rasterTexturesGetTrilinearMipFilteringAndLutsStayLinear() {
        assertEquals(android.opengl.GLES30.GL_LINEAR_MIPMAP_LINEAR, TextureCache.minFilterFor(isLut = false))
        assertTrue(TextureCache.generatesMipmaps(isLut = false))
        assertEquals(android.opengl.GLES30.GL_LINEAR, TextureCache.minFilterFor(isLut = true))
        assertFalse(TextureCache.generatesMipmaps(isLut = true))
    }

    @Test
    fun rasterStagingStillUsesTheLruCacheAndContextGeneration() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 8, maxTotalBytes = 256 * 1024L)
        val png = File(packageDir("ref_sticker_2d"), "assets/star.png")
        assertTrue(png.isFile)

        assertTrue(cache.preloadDecodeToStaging(png.absolutePath, maxSize = 512))
        assertEquals(1, cache.stepFrameUploads(maxUploadsPerFrame = 1))
        assertEquals(1, cache.size())
        assertTrue("raster accounting uses decoded RGBA bytes", cache.totalBytes >= 32L * 32L * 4L)

        val genBefore = owner.contextGeneration
        assertTrue(cache.onContextLostAndRecreate() >= 1)
        assertEquals(1, cache.size())
        assertEquals(genBefore, owner.contextGeneration)
    }

    // ---------------------------------------------------------------------------------------------
    // ASTC header, payload, dimensions
    // ---------------------------------------------------------------------------------------------

    @Test
    fun validAstcPayloadPassesAndCorruptVariantsAreNamed() {
        val valid = astcFile(4, 4, 32, 32, blocks = 64)
        assertNull(AstcSupport.validatePayload(valid))
        val info = AstcSupport.parseHeader(valid)!!
        assertEquals(32, info.width)
        assertEquals(32, info.height)
        assertEquals(1, info.mipLevels)
        assertEquals(16 + 64 * 16, valid.size)

        val truncated = valid.copyOf(valid.size - 16)
        assertTrue(AstcSupport.validatePayload(truncated)!!.contains("expected"))

        val trailing = valid + ByteArray(16) // would be a mip level; container stores none
        assertTrue(AstcSupport.validatePayload(trailing)!!.contains("mip chain"))

        val badMagic = valid.copyOf().also { it[0] = 0x12 }
        assertTrue(AstcSupport.validatePayload(badMagic)!!.contains("magic"))

        val badBlock = valid.copyOf().also { it[4] = 3; it[5] = 3 }
        assertTrue(AstcSupport.validatePayload(badBlock)!!.contains("block footprint"))

        val overCap = astcHeader(4, 4, 4096, 16) + ByteArray(1)
        assertTrue(AstcSupport.validatePayload(overCap)!!.contains("cap"))

        val zeroDim = astcHeader(4, 4, 0, 16) + ByteArray(16)
        assertTrue(AstcSupport.validatePayload(zeroDim)!!.contains("positive"))
    }

    @Test
    fun imageDimensionsReadsAstcAndWebpAndKeepsPngJpeg() {
        val astc = astcFile(6, 6, 64, 32, blocks = ((64 + 5) / 6) * ((32 + 5) / 6))
        assertEquals(64 to 32, ImageDimensions.read(astc))

        // Minimal VP8X header: 16-byte RIFF/WEBP + VP8X chunk with (w-1, h-1).
        val webp = ByteArray(30)
        "RIFF".toByteArray().copyInto(webp, 0)
        "WEBP".toByteArray().copyInto(webp, 8)
        "VP8X".toByteArray().copyInto(webp, 12)
        put24Le(webp, 24, 255)
        put24Le(webp, 27, 127)
        assertEquals(256 to 128, ImageDimensions.read(webp))

        val png = File(packageDir("ref_sticker_2d"), "assets/star.png").readBytes()
        assertEquals(32 to 32, ImageDimensions.read(png))
    }

    @Test
    fun validatorRejectsCorruptAstcAndAcceptsTheShippedReference() {
        val ref = File(packageDir("ref_astc_texture"), "assets/badge.astc")
        assertTrue(ref.isFile)
        assertTrue(PackageValidator.validateAssetFile(ref, null, null).isValid)

        val tmp = File.createTempFile("xelvic_bad_", ".astc")
        try {
            tmp.writeBytes(ref.readBytes().copyOf(ref.length().toInt() - 8))
            val result = PackageValidator.validateAssetFile(tmp, null, null)
            assertFalse(result.isValid)
            assertTrue(result.errorReason!!.contains("ASTC"))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun theBundledAstcPackageValidatesAndCompiles() {
        val dir = packageDir("ref_astc_texture")
        val manifestFile = File(dir, "manifest.json")
        assertTrue(manifestFile.isFile)
        val validation = PackageValidator.validateManifest(org.json.JSONObject(manifestFile.readText()))
        assertTrue("${validation.errorReason}", validation.isValid)
        assertTrue(validation.warnings.isEmpty())
    }

    // ---------------------------------------------------------------------------------------------
    // TextureCache ASTC path (headless: no EGL context -> sibling PNG fallback, never dropped)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun astcStagingUsesTheCompressedAssetAndFallsBackWithoutDroppingTheUpload() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 8, maxTotalBytes = 256 * 1024L)
        val astcPath = File(packageDir("ref_astc_texture"), "assets/badge.astc").absolutePath
        val pngPath = File(packageDir("ref_astc_texture"), "assets/badge.png").absolutePath

        assertTrue(cache.preloadDecodeToStaging(astcPath, maxSize = 512))
        val staged = cache.pendingUploadCount()
        assertEquals(1, staged)
        // Headless has no active EGL context, so the GL-thread drain resolves the raster sibling.
        assertEquals(1, cache.stepFrameUploads(maxUploadsPerFrame = 1))
        val entry = cache.getEntry(astcPath, 512)
        assertNotNull("the cache key stays the declared ASTC asset path", entry)
        assertEquals(64, entry!!.width)
        assertEquals(64, entry.height)

        // Tier cap larger than the asset: the same path stages and resolves to the 64x64 PNG.
        assertTrue(cache.preloadDecodeToStaging(astcPath, maxSize = 256))
        val capped = cache.getEntry(astcPath, 256)
        assertNull("capped key not loaded yet", capped)
        assertEquals(1, cache.stepFrameUploads(maxUploadsPerFrame = 1))
        assertEquals(64, cache.getEntry(astcPath, 256)!!.width)

        assertTrue(File(pngPath).isFile)
        cache.releaseAll()
        owner.drainPendingDeletions()
        assertEquals(0L, cache.totalBytes)
    }

    @Test
    fun astcCompressedAccountingUsesDecodedBytesNotTheRawPayload() {
        val info = AstcSupport.parseHeader(astcFile(4, 4, 64, 64, blocks = 256))!!
        assertEquals(64L * 64L * 4L, AstcSupport.decodedByteSize(info))
        // compressed payload for 16x16 4x4 blocks is 256*16 + 16 bytes; decoded is 16x larger.
        assertTrue(AstcSupport.decodedByteSize(info) > 256L * 16L)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun packageDir(name: String): File {
        val candidates = listOf(
            File("app/src/main/assets/filters/$name"),
            File("src/main/assets/filters/$name"),
            File("../app/src/main/assets/filters/$name")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("package $name not found")
    }

    private fun astcHeader(blockX: Int, blockY: Int, width: Int, height: Int): ByteArray {
        val h = ByteArray(16)
        h[0] = 0x13; h[1] = 0xAB.toByte(); h[2] = 0xA1.toByte(); h[3] = 0x5C
        h[4] = blockX.toByte(); h[5] = blockY.toByte(); h[6] = 1
        put24Le(h, 7, width)
        put24Le(h, 10, height)
        put24Le(h, 13, 1)
        return h
    }

    private fun astcFile(blockX: Int, blockY: Int, width: Int, height: Int, blocks: Int): ByteArray {
        val header = astcHeader(blockX, blockY, width, height)
        val out = ByteArray(16 + blocks * 16)
        header.copyInto(out, 0)
        return out
    }

    private fun put24Le(b: ByteArray, offset: Int, value: Int) {
        b[offset] = (value and 0xFF).toByte()
        b[offset + 1] = ((value shr 8) and 0xFF).toByte()
        b[offset + 2] = ((value shr 16) and 0xFF).toByte()
    }
}
