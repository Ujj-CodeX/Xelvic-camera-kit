package com.example.engine.render

import android.opengl.GLES30

/**
 * R6: minimal raw `.astc` container support.
 *
 * `.astc` files are a 16-byte header (magic `0x5CA1AB13`, block dims, pixel dims) followed by
 * ASTC blocks. AOT-compiled ASTC assets are uploaded directly with `glCompressedTexImage2D` when
 * the device exposes `GL_EXT_texture_compression_astc_ldr`; otherwise the caller falls back to a
 * sibling PNG/JPG/WebP file so packages remain renderable on every device.
 */
object AstcSupport {

    const val MAGIC: Int = 0x5CA1AB13

    data class AstcInfo(
        val blockX: Int,
        val blockY: Int,
        val width: Int,
        val height: Int,
        val internalFormat: Int,
        val blockByteSize: Int,
        val dataOffset: Int
    ) {
        /** ASTC blocks are always 16 bytes. */
        val dataByteSize: Int
            get() {
                val blocksX = (width + blockX - 1) / blockX
                val blocksY = (height + blockY - 1) / blockY
                return blocksX * blocksY * blockByteSize
            }

        /**
         * P4.5: number of mip levels for the base dimensions. The raw `.astc` container stores a
         * single surface only (no mip chain), so this is always 1 and exists to make the contract
         * explicit in validation and telemetry.
         */
        val mipLevels: Int
            get() = 1
    }

    private const val HEADER_SIZE = 16

    /** Parses a 16-byte ASTC header; returns null when malformed, over the engine cap, or with an
     * unsupported block footprint. The dimension cap mirrors `PackageValidator.MAX_TEXTURE_DIMENSION`
     * so a header can never describe a texture the validator would reject. */
    fun parseHeader(bytes: ByteArray): AstcInfo? {
        if (bytes.size < HEADER_SIZE) return null
        val magic = (bytes[0].toInt() and 0xFF) or
            ((bytes[1].toInt() and 0xFF) shl 8) or
            ((bytes[2].toInt() and 0xFF) shl 16) or
            ((bytes[3].toInt() and 0xFF) shl 24)
        if (magic != MAGIC) return null
        val blockX = bytes[4].toInt() and 0xFF
        val blockY = bytes[5].toInt() and 0xFF
        val blockZ = bytes[6].toInt() and 0xFF
        if (blockZ != 1) return null // 3D ASTC is out of scope
        val width = read24(bytes, 7)
        val height = read24(bytes, 10)
        val depth = read24(bytes, 13)
        if (width <= 0 || height <= 0 || depth != 1) return null
        if (width > MAX_DIMENSION || height > MAX_DIMENSION) return null
        val internalFormat = internalFormatForBlock(blockX, blockY) ?: return null
        return AstcInfo(
            blockX = blockX,
            blockY = blockY,
            width = width,
            height = height,
            internalFormat = internalFormat,
            blockByteSize = 16,
            dataOffset = HEADER_SIZE
        )
    }

    /** Engine texture dimension cap; mirrors `PackageValidator.MAX_TEXTURE_DIMENSION`. */
    const val MAX_DIMENSION: Int = 2048

    /**
     * P4.5: structural validation of a raw `.astc` payload. The container holds one base surface
     * (no mip chain); the file must contain the header plus every block the header describes, and
     * no extra trailing data.
     *
     * Returns null when valid, or a short diagnostic naming the failure.
     */
    fun validatePayload(bytes: ByteArray): String? {
        if (bytes.size < HEADER_SIZE) return "ASTC payload shorter than the 16-byte header"
        val magic = (bytes[0].toInt() and 0xFF) or
            ((bytes[1].toInt() and 0xFF) shl 8) or
            ((bytes[2].toInt() and 0xFF) shl 16) or
            ((bytes[3].toInt() and 0xFF) shl 24)
        if (magic != MAGIC) return "Invalid ASTC magic 0x${Integer.toHexString(magic)}"
        val blockX = bytes[4].toInt() and 0xFF
        val blockY = bytes[5].toInt() and 0xFF
        val blockZ = bytes[6].toInt() and 0xFF
        if (blockZ != 1) return "3D ASTC (blockZ=$blockZ) is not supported"
        if (internalFormatForBlock(blockX, blockY) == null) {
            return "Unsupported ASTC block footprint ${blockX}x${blockY}"
        }
        val width = read24(bytes, 7)
        val height = read24(bytes, 10)
        val depth = read24(bytes, 13)
        if (width <= 0 || height <= 0) return "ASTC dimensions must be positive (got ${width}x${height})"
        if (depth != 1) return "3D ASTC (depth=$depth) is not supported"
        if (width > MAX_DIMENSION || height > MAX_DIMENSION) {
            return "ASTC dimensions ${width}x${height} exceed the engine cap $MAX_DIMENSION"
        }
        val info = parseHeader(bytes) ?: return "Malformed ASTC header"
        val expected = HEADER_SIZE + info.dataByteSize
        if (bytes.size < expected) {
            return "ASTC payload has ${bytes.size - HEADER_SIZE} bytes, expected ${info.dataByteSize} " +
                "for ${width}x${height} with ${info.blockX}x${info.blockY} blocks"
        }
        if (bytes.size > expected) {
            return "ASTC payload has ${bytes.size - HEADER_SIZE} bytes, expected ${info.dataByteSize} " +
                "(no mip chain is stored in the container)"
        }
        return null
    }

    /** Maps an ASTC block footprint to its GLES 3.0 compressed internal format. */
    fun internalFormatForBlock(blockX: Int, blockY: Int): Int? = when (blockX to blockY) {
        4 to 4 -> 0x93B0 // GL_COMPRESSED_RGBA_ASTC_4x4_KHR
        5 to 4 -> 0x93B1
        5 to 5 -> 0x93B2
        6 to 5 -> 0x93B3
        6 to 6 -> 0x93B4
        8 to 5 -> 0x93B5
        8 to 6 -> 0x93B6
        8 to 8 -> 0x93B7
        10 to 5 -> 0x93B8
        10 to 6 -> 0x93B9
        10 to 8 -> 0x93BA
        10 to 10 -> 0x93BB
        12 to 10 -> 0x93BC
        12 to 12 -> 0x93BD
        else -> null
    }

    /** True when the current context exposes ASTC LDR textures. */
    fun isSupported(): Boolean {
        return try {
            if (hasGles32()) return true
            val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: return false
            extensions.contains("GL_EXT_texture_compression_astc_ldr") ||
                extensions.contains("GL_KHR_texture_compression_astc_ldr")
        } catch (_: Throwable) {
            false
        }
    }

    /** Byte size of an ASTC payload without decoding it. */
    fun decodedByteSize(info: AstcInfo): Long =
        info.width.toLong() * info.height.toLong() * 4L

    private fun read24(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16)

    private fun hasGles32(): Boolean {
        return try {
            val version = GLES30.glGetString(GLES30.GL_VERSION) ?: return false
            val match = Regex("OpenGL ES (\\d+)\\.(\\d+)").find(version) ?: return false
            val major = match.groupValues[1].toIntOrNull() ?: 0
            val minor = match.groupValues[2].toIntOrNull() ?: 0
            major > 3 || (major == 3 && minor >= 2)
        } catch (_: Throwable) {
            false
        }
    }
}