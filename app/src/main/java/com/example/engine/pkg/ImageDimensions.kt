package com.example.engine.pkg

import java.io.File

/**
 * Reads intrinsic image dimensions from the file header without decoding pixels.
 *
 * Phase 1 needs texture dimensions at **evaluation** time (sprite stretch modes), not only at draw
 * time. `TextureCache` can report the size of an uploaded (possibly downsampled) texture, but that
 * runs on the GL thread after `SceneEvaluator` has already composed the scene. Reading the two
 * header fields at compile time makes the intrinsic aspect ratio available on `CompiledAsset`, is
 * deterministic, and is cheap (a few dozen bytes per asset).
 *
 * Supported: PNG (IHDR), JPEG (SOF0–SOF15, excluding DHT/JPG/DAC), raw ASTC (16-byte header)
 * and WebP (VP8, VP8L, VP8X). Anything else returns `null` and stretch modes fall back to
 * `stretch` (the historical behaviour).
 */
object ImageDimensions {

    /**
     * @return `(width, height)` in pixels, or `null` when the file is missing, unreadable, or an
     * unrecognised format.
     */
    fun read(file: File): Pair<Int, Int>? {
        if (!file.isFile) return null
        return try {
            val header = ByteArray(minOf(file.length(), 65536L).toInt())
            if (header.isEmpty()) return null
            file.inputStream().use { input ->
                var read = 0
                while (read < header.size) {
                    val n = input.read(header, read, header.size - read)
                    if (n <= 0) break
                    read += n
                }
            }
            when {
                isPng(header) -> pngSize(header)
                isJpeg(header) -> jpegSize(header)
                isAstc(header) -> astcSize(header)
                isWebp(header) -> webpSize(header)
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Reads the dimensions from in-memory bytes (used by tests and callers that already have them). */
    fun read(bytes: ByteArray): Pair<Int, Int>? = when {
        isPng(bytes) -> pngSize(bytes)
        isJpeg(bytes) -> jpegSize(bytes)
        isAstc(bytes) -> astcSize(bytes)
        isWebp(bytes) -> webpSize(bytes)
        else -> null
    }

    /** P4.5: raw `.astc` 16-byte header (magic 0x5CA1AB13, block dims, 24-bit pixel dims). */
    private fun isAstc(b: ByteArray): Boolean =
        b.size >= 16 &&
            (b[0].toInt() and 0xFF) == 0x13 &&
            (b[1].toInt() and 0xFF) == 0xAB &&
            (b[2].toInt() and 0xFF) == 0xA1 &&
            (b[3].toInt() and 0xFF) == 0x5C

    private fun astcSize(b: ByteArray): Pair<Int, Int>? {
        if (b.size < 16) return null
        if ((b[6].toInt() and 0xFF) != 1) return null // 3D unsupported
        val w = read24Le(b, 7)
        val h = read24Le(b, 10)
        val depth = read24Le(b, 13)
        if (w <= 0 || h <= 0 || depth != 1) return null
        return w to h
    }

    /** P4.5: WebP container (RIFF + "WEBP" + VP8 / VP8L / VP8X chunk). */
    private fun isWebp(b: ByteArray): Boolean =
        b.size >= 16 &&
            b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() &&
            b[10] == 'B'.code.toByte() && b[11] == 'P'.code.toByte()

    private fun webpSize(b: ByteArray): Pair<Int, Int>? {
        if (b.size < 30) return null
        return when {
            // VP8 lossy: frame tag at 12.., start code at 23..25, dimensions at 26..29.
            b[12] == 'V'.code.toByte() && b[13] == 'P'.code.toByte() && b[14] == '8'.code.toByte() &&
                b[15] == ' '.code.toByte() -> {
                if (b[23] != 0x9D.toByte() || b[24] != 0x01.toByte() || b[25] != 0x2A.toByte()) return null
                val w = ((b[26].toInt() and 0xFF) or ((b[27].toInt() and 0xFF) shl 8)) and 0x3FFF
                val h = ((b[28].toInt() and 0xFF) or ((b[29].toInt() and 0xFF) shl 8)) and 0x3FFF
                if (w <= 0 || h <= 0) null else w to h
            }
            // VP8L lossless: signature 0x2F at 20, 14-bit dimensions at 21..24.
            b[12] == 'V'.code.toByte() && b[13] == 'P'.code.toByte() && b[14] == '8'.code.toByte() &&
                b[15] == 'L'.code.toByte() -> {
                if (b.size < 25 || (b[20].toInt() and 0xFF) != 0x2F) return null
                val bits = (b[21].toInt() and 0xFF) or
                    ((b[22].toInt() and 0xFF) shl 8) or
                    ((b[23].toInt() and 0xFF) shl 16) or
                    ((b[24].toInt() and 0xFF) shl 24)
                val w = (bits and 0x3FFF) + 1
                val h = ((bits shr 14) and 0x3FFF) + 1
                if (w <= 0 || h <= 0) null else w to h
            }
            // VP8X extended: 24-bit (width-1, height-1) at 24..29.
            b[12] == 'V'.code.toByte() && b[13] == 'P'.code.toByte() && b[14] == '8'.code.toByte() &&
                b[15] == 'X'.code.toByte() -> {
                val w = read24Le(b, 24) + 1
                val h = read24Le(b, 27) + 1
                if (w <= 0 || h <= 0) null else w to h
            }
            else -> null
        }
    }

    private fun read24Le(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xFF) or
            ((b[offset + 1].toInt() and 0xFF) shl 8) or
            ((b[offset + 2].toInt() and 0xFF) shl 16)

    private fun isPng(b: ByteArray): Boolean =
        b.size >= 24 &&
            b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() &&
            b[3] == 0x47.toByte() && b[4] == 0x0D.toByte() && b[5] == 0x0A.toByte() &&
            b[6] == 0x1A.toByte() && b[7] == 0x0A.toByte()

    private fun pngSize(b: ByteArray): Pair<Int, Int>? {
        // 8-byte signature, then 4-byte length + "IHDR", then width/height (big-endian uint32).
        if (b.size < 24) return null
        if (b[12] != 'I'.code.toByte() || b[13] != 'H'.code.toByte() ||
            b[14] != 'D'.code.toByte() || b[15] != 'R'.code.toByte()
        ) {
            return null
        }
        val w = readUInt32Be(b, 16)
        val h = readUInt32Be(b, 20)
        if (w <= 0 || h <= 0) return null
        return w to h
    }

    private fun isJpeg(b: ByteArray): Boolean =
        b.size >= 4 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()

    private fun jpegSize(b: ByteArray): Pair<Int, Int>? {
        var i = 2
        while (i + 9 < b.size) {
            if (b[i] != 0xFF.toByte()) {
                i++
                continue
            }
            val marker = b[i + 1].toInt() and 0xFF
            // Standalone markers (no length field).
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || marker in 0xD0..0xD7) {
                i += 2
                continue
            }
            if (marker == 0xD8 || marker == 0xDA) break // SOS: no more frame headers
            val length = ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
            if (length < 2) return null
            // SOF0..SOF15 excluding DHT (0xC4), JPG (0xC8), DAC (0xCC).
            val isSof = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (isSof) {
                if (i + 8 >= b.size) return null
                val h = ((b[i + 5].toInt() and 0xFF) shl 8) or (b[i + 6].toInt() and 0xFF)
                val w = ((b[i + 7].toInt() and 0xFF) shl 8) or (b[i + 8].toInt() and 0xFF)
                if (w <= 0 || h <= 0) return null
                return w to h
            }
            i += 2 + length
        }
        return null
    }

    private fun readUInt32Be(b: ByteArray, offset: Int): Int {
        val value = ((b[offset].toLong() and 0xFF) shl 24) or
            ((b[offset + 1].toLong() and 0xFF) shl 16) or
            ((b[offset + 2].toLong() and 0xFF) shl 8) or
            (b[offset + 3].toLong() and 0xFF)
        return if (value > Int.MAX_VALUE) Int.MAX_VALUE else value.toInt()
    }
}