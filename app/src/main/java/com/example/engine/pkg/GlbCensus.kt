package com.example.engine.pkg

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Geometry census of a GLB, read from its JSON chunk without uploading anything to GL.
 *
 * This exists so a triangle budget can be checked against **geometry**, not against draw calls or
 * file size (Category 9 F7). Three shipped cases make a naive per-node sum wrong: a package that
 * ships three LODs of one prop (all uploaded, one visible per tier), a package that reuses a single
 * asset across eight nodes, and multi-face rendering that draws the same geometry once per face.
 * Counting each **distinct asset by canonical path** once gives the resident geometry, which is what
 * a triangle budget is about.
 *
 * ### Why the extension gate comes first
 *
 * [SUPPORTED_EXTENSIONS] is empty: the loader has no Draco decoder and no `KHR_*` handling. A GLB
 * that *requires* an unimplemented extension is rejected by name instead of being measured, because
 * a Draco primitive's indices are compressed — a naive count reads **0**, which would certify the
 * most compressed asset in the package as the cheapest one. Rejecting is both the correct failure
 * path and the precondition for the count being meaningful.
 */
object GlbCensus {

    /**
     * Extensions the loader can honour. None: `GlbLoader` decodes only the core glTF 2.0 buffers,
     * and a required extension it ignores would either fail at load or render nothing.
     */
    val SUPPORTED_EXTENSIONS: Set<String> = emptySet()

    data class Census(
        /** Total triangles across every primitive of every mesh, counted once for this file. */
        val triangles: Long,
        /** The subset of [triangles] drawn by primitives that declare `JOINTS_0`. */
        val skinnedTriangles: Long,
        /**
         * `extensionsRequired` entries this engine does not implement. Non-empty means the GLB is
         * unloadable, and [triangles] must not be trusted — a compressed primitive's index accessor
         * is not readable in the form assumed here.
         */
        val unsupportedRequiredExtensions: List<String>,
        /** False when the container or its JSON chunk could not be read at all. */
        val readable: Boolean
    ) {
        companion object {
            val UNREADABLE = Census(0L, 0L, emptyList(), readable = false)
        }
    }

    /**
     * Reads the census for [file].
     *
     * Structural validity is **not** this object's concern — [PackageValidator.validateGlbStructure]
     * owns it. An unreadable file returns [Census.UNREADABLE] so a caller can skip counting without
     * reporting a second, worse version of the same error.
     */
    fun read(file: File): Census {
        if (!file.isFile || file.length() < 20) return Census.UNREADABLE
        return try {
            FileInputStream(file).use { fis ->
                val header = ByteArray(20)
                if (fis.read(header) != 20) return Census.UNREADABLE
                val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val magic = bb.int
                val version = bb.int
                val declaredLength = bb.int.toLong() and 0xFFFFFFFFL
                if (magic != 0x46546C67 || version != 2 || declaredLength != file.length()) {
                    return Census.UNREADABLE
                }
                val chunkLength = bb.int
                val chunkType = bb.int
                if (chunkType != 0x4E4F534A || chunkLength <= 0 || chunkLength > file.length() - 20) {
                    return Census.UNREADABLE
                }
                val jsonBytes = ByteArray(chunkLength)
                if (fis.read(jsonBytes) != chunkLength) return Census.UNREADABLE
                censusOf(JSONObject(String(jsonBytes, Charsets.UTF_8)))
            }
        } catch (_: Exception) {
            Census.UNREADABLE
        }
    }

    /** Census of an already-parsed glTF root (used by tests and by callers holding the JSON). */
    fun censusOf(gltf: JSONObject): Census {
        val required = gltf.optJSONArray("extensionsRequired")
        val unsupported = ArrayList<String>()
        if (required != null) {
            for (i in 0 until required.length()) {
                val name = required.optString(i, "")
                if (name.isNotEmpty() && name !in SUPPORTED_EXTENSIONS) unsupported.add(name)
            }
        }

        val accessors = gltf.optJSONArray("accessors")
        var triangles = 0L
        var skinned = 0L
        val meshes = gltf.optJSONArray("meshes")
        if (meshes != null) {
            for (mi in 0 until meshes.length()) {
                val primitives = meshes.optJSONObject(mi)?.optJSONArray("primitives") ?: continue
                for (pi in 0 until primitives.length()) {
                    val primitive = primitives.optJSONObject(pi) ?: continue
                    val count = primitiveTriangleCount(primitive, accessors)
                    triangles += count
                    if (primitive.optJSONObject("attributes")?.has("JOINTS_0") == true) {
                        skinned += count
                    }
                }
            }
        }
        return Census(triangles, skinned, unsupported, readable = true)
    }

    /**
     * Triangles in one primitive, by mode.
     *
     * `TRIANGLES` (4) is `count / 3`; `STRIP` (5) and `FAN` (6) are `count - 2`; every other mode
     * draws no triangles. The count comes from the index accessor when the primitive is indexed, and
     * from `POSITION` when it is not — reading only the index accessor would count every unindexed
     * primitive as zero.
     */
    private fun primitiveTriangleCount(primitive: JSONObject, accessors: JSONArray?): Long {
        if (accessors == null) return 0L
        val attributes = primitive.optJSONObject("attributes")
        val elementCount = if (!primitive.isNull("indices")) {
            accessorCount(accessors, primitive.optInt("indices", -1))
        } else {
            accessorCount(accessors, attributes?.optInt("POSITION", -1) ?: -1)
        }
        if (elementCount <= 0) return 0L
        return when (primitive.optInt("mode", 4)) {
            4 -> elementCount / 3
            5, 6 -> (elementCount - 2).coerceAtLeast(0)
            else -> 0L
        }
    }

    private fun accessorCount(accessors: JSONArray, index: Int): Long {
        if (index < 0 || index >= accessors.length()) return 0L
        return accessors.optJSONObject(index)?.optLong("count", 0L) ?: 0L
    }
}