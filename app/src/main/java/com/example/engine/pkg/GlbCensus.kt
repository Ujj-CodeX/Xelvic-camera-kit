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
        val readable: Boolean,
        /** Category 9 Phase 6 (P28): `(clipName, durationSeconds)` for every declared animation. */
        val animationDurationsSec: List<Pair<String, Float>> = emptyList(),
        /**
         * Category 9 Phase 6 (P31): primitive attribute declarations outside the glTF 2.0 core
         * attribute format table. Valid core formats (including FLOAT POSITION/NORMAL/TANGENT and
         * FLOAT TEXCOORD/COLOR/WEIGHTS) produce nothing here.
         */
        val attributeFormatIssues: List<String> = emptyList(),
        /** Category 10 W2 (P-W2.0): largest morph target count on any primitive. */
        val maxMorphTargetsPerPrimitive: Int = 0,
        /** Category 10 W2 (P-W2.0): largest skin joint count. */
        val maxSkinJoints: Int = 0,
        /** Category 10 W2 (P-W2.0): sum of `vertices × targets` over morph primitives. */
        val morphVertexTargets: Long = 0L
    ) {
        companion object {
            val UNREADABLE = Census(0L, 0L, emptyList(), readable = false)
        }
    }

    /** Category 9 Phase 6 (P28): authoring guidance for GLB animation clip length. */
    const val MAX_ANIMATION_SECONDS = 18.0f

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
        val formatIssues = ArrayList<String>()
        var maxMorphTargets = 0
        var morphVertexTargets = 0L
        val meshes = gltf.optJSONArray("meshes")
        if (meshes != null) {
            for (mi in 0 until meshes.length()) {
                val primitives = meshes.optJSONObject(mi)?.optJSONArray("primitives") ?: continue
                for (pi in 0 until primitives.length()) {
                    val primitive = primitives.optJSONObject(pi) ?: continue
                    val count = primitiveTriangleCount(primitive, accessors)
                    triangles += count
                    val attributes = primitive.optJSONObject("attributes")
                    if (attributes?.has("JOINTS_0") == true) {
                        skinned += count
                    }
                    val targets = primitive.optJSONArray("targets")
                    if (targets != null && targets.length() > 0) {
                        if (targets.length() > maxMorphTargets) maxMorphTargets = targets.length()
                        val positionIdx = attributes?.optInt("POSITION", -1) ?: -1
                        val vertexCount = if (accessors != null && positionIdx in 0 until accessors.length()) {
                            accessors.optJSONObject(positionIdx)?.optLong("count", 0L) ?: 0L
                        } else 0L
                        morphVertexTargets += vertexCount * targets.length().toLong()
                    }
                    if (attributes != null && accessors != null) {
                        for (key in attributes.keys()) {
                            val accessorIdx = attributes.optInt(key, -1)
                            if (accessorIdx < 0 || accessorIdx >= accessors.length()) continue
                            val accessor = accessors.optJSONObject(accessorIdx) ?: continue
                            val issue = attributeFormatIssue(key, accessor) ?: continue
                            formatIssues += "primitive $mi/$pi attribute '$key' $issue"
                        }
                    }
                }
            }
        }
        val animationDurations = ArrayList<Pair<String, Float>>()
        val animations = gltf.optJSONArray("animations")
        if (animations != null) {
            for (ai in 0 until animations.length()) {
                val anim = animations.optJSONObject(ai) ?: continue
                val name = anim.optString("name", "anim_$ai")
                val samplers = anim.optJSONArray("samplers") ?: continue
                var maxDuration = -1.0
                for (si in 0 until samplers.length()) {
                    val inputIdx = samplers.optJSONObject(si)?.optInt("input", -1) ?: -1
                    if (inputIdx < 0 || accessors == null || inputIdx >= accessors.length()) continue
                    val max = accessors.optJSONObject(inputIdx)?.opt("max") ?: continue
                    val duration = when (max) {
                        is Number -> max.toDouble()
                        is JSONArray -> if (max.length() > 0) max.optDouble(0, -1.0) else -1.0
                        else -> -1.0
                    }
                    if (duration > maxDuration) maxDuration = duration
                }
                if (maxDuration >= 0.0) animationDurations += name to maxDuration.toFloat()
            }
        }
        var maxSkinJoints = 0
        val skins = gltf.optJSONArray("skins")
        if (skins != null) {
            for (si in 0 until skins.length()) {
                val joints = skins.optJSONObject(si)?.optJSONArray("joints") ?: continue
                if (joints.length() > maxSkinJoints) maxSkinJoints = joints.length()
            }
        }
        return Census(
            triangles,
            skinned,
            unsupported,
            readable = true,
            animationDurationsSec = animationDurations,
            attributeFormatIssues = formatIssues,
            maxMorphTargetsPerPrimitive = maxMorphTargets,
            maxSkinJoints = maxSkinJoints,
            morphVertexTargets = morphVertexTargets
        )
    }

    /**
     * P31: returns a reason when [accessor] is outside the glTF 2.0 core attribute format table,
     * or `null` for every valid format. POSITION/NORMAL/TANGENT are FLOAT by spec; TEXCOORD/COLOR/
     * WEIGHTS may be FLOAT or normalised integer tuples, so valid FLOAT declarations are not
     * flagged. The check is advisory: the structural validator owns hard rejection.
     */
    private fun attributeFormatIssue(attribute: String, accessor: JSONObject): String? {
        val ct = accessor.optInt("componentType", -1)
        val type = accessor.optString("type", "")
        val normalized = accessor.optBoolean("normalized", false)
        val expected: String? = when {
            attribute == "POSITION" ->
                if (ct == 5126 && type == "VEC3" && !normalized) null else
                    "FLOAT VEC3 and normalized=false"
            attribute == "NORMAL" ->
                if (ct == 5126 && type == "VEC3" && !normalized) null else
                    "FLOAT VEC3 and normalized=false"
            attribute == "TANGENT" ->
                if (ct == 5126 && type == "VEC4" && !normalized) null else
                    "FLOAT VEC4 and normalized=false"
            attribute.startsWith("TEXCOORD_") -> when {
                type != "VEC2" -> "VEC2 (FLOAT or normalized UNSIGNED_BYTE/UNSIGNED_SHORT)"
                ct == 5126 && !normalized -> null
                (ct == 5121 || ct == 5123) && normalized -> null
                else -> "VEC2 (FLOAT or normalized UNSIGNED_BYTE/UNSIGNED_SHORT)"
            }
            attribute.startsWith("COLOR_") -> when {
                type != "VEC3" && type != "VEC4" ->
                    "VEC3/VEC4 (FLOAT or normalized UNSIGNED_BYTE/UNSIGNED_SHORT)"
                ct == 5126 && !normalized -> null
                (ct == 5121 || ct == 5123) && normalized -> null
                else -> "VEC3/VEC4 (FLOAT or normalized UNSIGNED_BYTE/UNSIGNED_SHORT)"
            }
            attribute.startsWith("JOINTS_") ->
                if (type == "VEC4" && (ct == 5121 || ct == 5123) && !normalized) null else
                    "VEC4 UNSIGNED_BYTE/UNSIGNED_SHORT and normalized=false"
            attribute.startsWith("WEIGHTS_") -> when {
                type != "VEC4" ->
                    "VEC4 (FLOAT or normalized UNSIGNED_BYTE/UNSIGNED_SHORT)"
                ct == 5126 && !normalized -> null
                (ct == 5121 || ct == 5123) && normalized -> null
                else -> "VEC4 (FLOAT or normalized UNSIGNED_BYTE/UNSIGNED_SHORT)"
            }
            else -> null
        }
        if (expected == null) return null
        return "uses componentType $ct $type normalized=$normalized; expected $expected"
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