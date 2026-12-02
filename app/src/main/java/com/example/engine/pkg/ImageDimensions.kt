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
 * Supported: PNG (IHDR) and JPEG (SOF0–SOF15, excluding DHT/JPG/DAC). Anything else returns `null`
 * and stretch modes fall back to `stretch` (the historical behaviour).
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
        else -> null
    }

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