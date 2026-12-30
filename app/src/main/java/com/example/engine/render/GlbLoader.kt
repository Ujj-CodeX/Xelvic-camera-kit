package com.example.engine.render

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES30
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * GlbLoader: Robust parser and GPU buffer builder for glTF 2.0 binary (.glb) files.
 * Supports POSITION, NORMAL, TEXCOORD_0, uint16 indices, node hierarchy, TRS,
 * embedded textures, and skeletal/TRS animation clips with LINEAR interpolation and SLERP.
 */
class GlbLoader @JvmOverloads constructor(
    /**
     * Category 10 W2 (P-W2.0): negotiated animation capacity. The default is the conservative
     * 8-target / 32-joint contract so existing callers and packages keep exact behaviour.
     * [RenderGraph] updates this before loading a package so the morph workload guard accounts
     * for the shared-effect face count.
     */
    var capacity: AnimationCapacity = AnimationCapacity.CONSERVATIVE
) {

    companion object {
        private const val TAG = "GlbLoader"
        private const val GLB_MAGIC = 0x46546C67 // "glTF"
        private const val CHUNK_JSON = 0x4E4F534A // "JSON"
        private const val CHUNK_BIN = 0x004E4942  // "BIN\0"

        /**
         * Phase 5 engine budgets. Snap's guidance is <100 joints; a matrix uniform palette in
         * GLES 3.0 is limited by the vertex uniform budget, so the engine enforces a conservative
         * 32-joint palette. Morph targets are capped at 8 (position deltas applied on upload).
         *
         * Category 10 W2 (P-W2.0): these stay the defaults; expanded capacity comes only from a
         * negotiated [AnimationCapacity] (capability-gated and hardware-verification-gated).
         */
        const val MAX_JOINTS = AnimationCapacity.DEFAULT_MAX_JOINTS
        const val MAX_MORPH_TARGETS = AnimationCapacity.DEFAULT_MAX_MORPH_TARGETS
    }

    data class MorphTarget(
        val positionDeltas: FloatArray,
        /**
         * Category 10 W2 (P-W2.1): optional NORMAL deltas. Empty when the target declares no
         * NORMAL channel (or the mesh has no base normals), so position-only assets keep the
         * exact Phase 5 path.
         */
        val normalDeltas: FloatArray = FloatArray(0)
    )

    data class GlbSkin(
        val jointNodeIndices: IntArray,
        val inverseBindMatrices: FloatArray // 16 floats per joint
    )

    data class GlbSampler(
        val magFilter: Int,
        val minFilter: Int,
        val wrapS: Int,
        val wrapT: Int
    )

    data class GlbMaterial(
        val name: String = "",
        val baseColorFactor: FloatArray = floatArrayOf(1f, 1f, 1f, 1f),
        val metallicFactor: Float = 0.0f,
        val roughnessFactor: Float = 0.5f,
        val baseColorTextureIndex: Int = -1,
        val metallicRoughnessTextureIndex: Int = -1,
        val normalTextureIndex: Int = -1,
        val normalScale: Float = 1.0f,
        val occlusionTextureIndex: Int = -1,
        val occlusionStrength: Float = 1.0f,
        val emissiveTextureIndex: Int = -1,
        val emissiveFactor: FloatArray = floatArrayOf(0f, 0f, 0f),
        val alphaMode: String = "OPAQUE",
        val alphaCutoff: Float = 0.5f,
        val doubleSided: Boolean = false
    )

    data class GlbModel(
        val meshes: List<GlbMesh>,
        val nodes: List<GlbNode>,
        val animations: List<GlbAnimation>,
        val textures: List<Int>, // GL texture IDs
        val materials: List<GlbMaterial> = emptyList(),
        val cpuTextureBitmaps: List<Bitmap?> = emptyList(),
        val skins: List<GlbSkin> = emptyList(),
        val samplers: List<GlbSampler> = emptyList(),
        /** Phase 5 budget telemetry: true when the asset exceeded the engine cap and was clipped. */
        val jointBudgetExceeded: Boolean = false,
        val morphBudgetExceeded: Boolean = false,
        /** Category 10 W2 (P-W2.0): workload telemetry for the negotiated capacity. */
        val appliedJointCap: Int = AnimationCapacity.DEFAULT_MAX_JOINTS,
        val appliedMorphTargetCap: Int = AnimationCapacity.DEFAULT_MAX_MORPH_TARGETS,
        val maxMorphVertexTargets: Int = AnimationCapacity.MAX_MORPH_VERTEX_TARGETS,
        val maxFaceInstances: Int = 1,
        /** Sum of `vertices × targets` over morph primitives (distinct primitives counted). */
        val morphVertexTargets: Long = 0L,
        /** True when a morph primitive was clipped by the per-face workload guard. */
        val morphWorkloadClipped: Boolean = false,
        /** True when any primitive was clipped to the applied morph target cap. */
        val morphTargetsClipped: Boolean = false
    ) {
        fun meshesForGltfMeshIndex(gltfMeshIdx: Int): List<GlbMesh> {
            if (gltfMeshIdx < 0) return emptyList()
            val hasExplicitGltfIndices = meshes.any { it.gltfMeshIndex >= 0 }
            if (hasExplicitGltfIndices) {
                val matched = meshes.filter { it.gltfMeshIndex == gltfMeshIdx }
                if (matched.isNotEmpty()) return matched
            }
            return if (gltfMeshIdx in meshes.indices) listOf(meshes[gltfMeshIdx]) else emptyList()
        }

        /**
         * Releases the model's GL resources.
         *
         * With a [resourceOwner] the deletions are queued for the GL thread. Without one they are
         * issued directly only when an EGL context is current: this runs on the release path, which
         * can execute after `GLSurfaceView` destroyed the context on pause
         * (see [GlContextGuard]). Handles are dropped either way.
         */
        fun release(resourceOwner: GlResourceOwner? = null) {
            for (m in meshes) m.release(resourceOwner)
            val canDeleteDirectly = resourceOwner == null && GlContextGuard.isCurrent()
            if (resourceOwner == null && !canDeleteDirectly) GlContextGuard.recordMissingContextSkip()
            for (t in textures) {
                if (t != 0) {
                    if (resourceOwner != null) {
                        resourceOwner.queueDeleteTexture(t)
                    } else if (canDeleteDirectly) {
                        try {
                            GLES30.glDeleteTextures(1, intArrayOf(t), 0)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
            for (bmp in cpuTextureBitmaps) {
                try {
                    if (bmp != null && !bmp.isRecycled) {
                        bmp.recycle()
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    data class GlbMesh(
        val vao: Int,
        val vbo: Int,
        val ibo: Int,
        val indexCount: Int,
        val materialIndex: Int,
        val hasNormals: Boolean,
        val hasTexCoords: Boolean,
        val cpuPositions: FloatArray = FloatArray(0),
        val cpuIndices: ShortArray? = null,
        val cpuNormals: FloatArray = FloatArray(0),
        val cpuTexCoords: FloatArray = FloatArray(0),
        /** Phase 4: TEXCOORD_0..3 CPU arrays (empty array when a set is absent). */
        val cpuTexCoordSets: List<FloatArray> = emptyList(),
        // ---- Phase 5: morph + skin ----
        val cpuJoints: IntArray = IntArray(0),       // 4 joint indices per vertex
        val cpuWeights: FloatArray = FloatArray(0),  // 4 weights per vertex
        val morphTargets: List<MorphTarget> = emptyList(),
        val defaultMorphWeights: FloatArray = FloatArray(0),
        val morphTargetNames: List<String> = emptyList(),
        /** Separate dynamic VBO for morphed positions (0 = static interleaved VBO). */
        val morphPositionVbo: Int = 0,
        /** Category 10 W2 (P-W2.1): separate dynamic VBO for morphed normals (0 = static normals). */
        val morphNormalVbo: Int = 0,
        /** Separate VBO for JOINTS_0/WEIGHTS_0 (8 floats per vertex, 0 = unskinned). */
        val skinVbo: Int = 0,
        /** GL index type for [ibo]; `GL_UNSIGNED_INT` for uint32 glTF indices. */
        val indexType: Int = GLES30.GL_UNSIGNED_SHORT,
        /** Full-width indices when the source uses uint32 (>65535) values. */
        val cpuIndicesInt: IntArray? = null,
        val gltfMeshIndex: Int = -1,
        val primitiveIndex: Int = 0
    ) {
        val hasMorphTargets: Boolean get() = morphTargets.isNotEmpty() && morphPositionVbo != 0
        /** Category 10 W2 (P-W2.1): true when any morph target carries NORMAL deltas. */
        val hasMorphNormalTargets: Boolean get() = morphTargets.any { it.normalDeltas.isNotEmpty() }
        val hasSkin: Boolean get() = skinVbo != 0 && cpuJoints.isNotEmpty() && cpuWeights.isNotEmpty()

        /** Reusable CPU-side morphed positions (allocated lazily once per mesh). */
        var cpuMorphedPositions: FloatArray? = null

        /** Reusable per-target weight scratch (allocated lazily once per mesh). */
        var cpuMorphWeights: FloatArray? = null

        /** Reusable direct buffer for morph-position uploads (zero per-frame allocation). */
        var morphUploadBuffer: java.nio.FloatBuffer? = null

        /** Category 10 W2 (P-W2.1): reusable CPU morphed normals (lazily allocated once). */
        var cpuMorphedNormals: FloatArray? = null

        /** Reusable direct buffer for morph-normal uploads (zero per-frame allocation). */
        var morphNormalUploadBuffer: java.nio.FloatBuffer? = null

        fun release(resourceOwner: GlResourceOwner? = null) {
            val canDeleteDirectly = resourceOwner == null && GlContextGuard.isCurrent()
            if (resourceOwner == null && !canDeleteDirectly) GlContextGuard.recordMissingContextSkip()
            try {
                if (vao != 0) {
                    if (resourceOwner != null) resourceOwner.queueDeleteVao(vao)
                    else if (canDeleteDirectly) GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
                }
                if (vbo != 0) {
                    if (resourceOwner != null) resourceOwner.queueDeleteBuffer(vbo)
                    else if (canDeleteDirectly) GLES30.glDeleteBuffers(1, intArrayOf(vbo), 0)
                }
                if (ibo != 0) {
                    if (resourceOwner != null) resourceOwner.queueDeleteBuffer(ibo)
                    else if (canDeleteDirectly) GLES30.glDeleteBuffers(1, intArrayOf(ibo), 0)
                }
                if (skinVbo != 0) {
                    if (resourceOwner != null) resourceOwner.queueDeleteBuffer(skinVbo)
                    else if (canDeleteDirectly) GLES30.glDeleteBuffers(1, intArrayOf(skinVbo), 0)
                }
                if (morphPositionVbo != 0) {
                    if (resourceOwner != null) resourceOwner.queueDeleteBuffer(morphPositionVbo)
                    else if (canDeleteDirectly) GLES30.glDeleteBuffers(1, intArrayOf(morphPositionVbo), 0)
                }
                if (morphNormalVbo != 0) {
                    if (resourceOwner != null) resourceOwner.queueDeleteBuffer(morphNormalVbo)
                    else if (canDeleteDirectly) GLES30.glDeleteBuffers(1, intArrayOf(morphNormalVbo), 0)
                }
            } catch (_: Throwable) {
            }
        }
    }

    data class GlbNode(
        val name: String,
        val meshIndex: Int,
        val parentIndex: Int,
        val baseTranslation: FloatArray,
        val baseRotation: FloatArray, // [qx, qy, qz, qw]
        val baseScale: FloatArray,
        // Runtime evaluated TRS
        val currentTranslation: FloatArray,
        val currentRotation: FloatArray,
        val currentScale: FloatArray,
        val localMatrix: FloatArray = FloatArray(16),
        val worldMatrix: FloatArray = FloatArray(16),
        /** R5: previous-frame world matrix for rigid velocity. */
        val previousWorldMatrix: FloatArray = FloatArray(16),
        /** Phase 5: node `skin` index, or -1. */
        val skinIndex: Int = -1,
        /** Phase 5: matrix-authored node local matrix, or null for TRS-authored nodes. */
        val baseMatrix: FloatArray? = null,
        /** Phase 5: local-to-model-root matrix (without the compiled node world transform). */
        val rootRelativeMatrix: FloatArray = FloatArray(16)
    )

    data class AnimationChannel(
        val targetNodeIndex: Int,
        val targetPath: String, // "translation", "rotation", "scale"
        val timestamps: FloatArray,
        val keyframeValues: FloatArray // 3 floats per key for trans/scale, 4 for rot
    )

    data class GlbAnimation(
        val name: String,
        val durationSec: Float,
        val channels: List<AnimationChannel>
    )

    /**
     * A10: CPU-only decoded image paired with its glTF sampler state (zero GL calls).
     */
    data class ParsedImage(
        val bitmap: Bitmap?,
        val sampler: GlbSampler
    )

    /**
     * A10: CPU-parsed mesh geometry and pre-interleaved vertex/skin buffers ready for GL upload.
     */
    class ParsedMesh(
        val vertCount: Int,
        val interleaved: FloatArray,
        val positions: FloatArray,
        val normals: FloatArray?,
        val uvs: FloatArray?,
        val uvSets: List<FloatArray?>,
        val indices: ShortArray?,
        val indicesInt: IntArray?,
        val indexCount: Int,
        val useUint32: Boolean,
        val indexType: Int,
        val joints: IntArray?,
        val weights: FloatArray?,
        val skinData: FloatArray?,
        val morphTargets: List<MorphTarget>,
        val defaultMorphWeights: FloatArray,
        val morphTargetNames: List<String>,
        val hasMorphNormalData: Boolean,
        val matIdx: Int,
        val gltfMeshIdx: Int,
        val primIdx: Int
    )

    /**
     * A10: Complete CPU-parsed representation of a `.glb` file. Produced off the GL/UI thread by
     * [parseCpu] and uploaded on the bound GL thread by [uploadParsedOnGlThread].
     */
    class ParsedGlb(
        val parsedImages: List<ParsedImage>,
        /** Mapping from glTF `textures[t]` to source image index, or null for 1:1 image order. */
        val gltfTextureImageIndices: IntArray?,
        val skins: List<GlbSkin>,
        val materials: List<GlbMaterial>,
        val parsedMeshes: List<ParsedMesh>,
        val nodes: List<GlbNode>,
        val animations: List<GlbAnimation>,
        val samplers: List<GlbSampler>,
        val jointBudgetExceeded: Boolean,
        val morphBudgetExceeded: Boolean,
        val appliedJointCap: Int,
        val appliedMorphTargetCap: Int,
        val maxMorphVertexTargets: Int,
        val maxFaceInstances: Int,
        val morphVertexTargets: Long,
        val morphWorkloadClipped: Boolean,
        val morphTargetsClipped: Boolean
    ) {
        fun recycleCpuBitmaps() {
            for (img in parsedImages) {
                val bmp = img.bitmap ?: continue
                try {
                    if (!bmp.isRecycled) bmp.recycle()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /**
     * A10: Pure CPU parser for `.glb` files. Performs file read, header/chunk validation, JSON
     * parsing, embedded/URI bitmap decoding, accessor extraction, and vertex/skin interleaving
     * with ZERO OpenGL calls. Safe to run on background CPU threads and supports cooperative
     * cancellation via [isCancelled].
     */
    fun parseCpu(file: File, isCancelled: (() -> Boolean)? = null): ParsedGlb? {
        if (!file.exists()) return null
        if (isCancelled?.invoke() == true) return null

        try {
            val bytes = file.readBytes()
            if (isCancelled?.invoke() == true) return null
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (buf.remaining() < 20) {
                Log.e(TAG, "Truncated GLB header in ${file.name}")
                return null
            }

            // Read header
            val magic = buf.int
            val version = buf.int
            val length = buf.int
            if (magic != GLB_MAGIC || version != 2) {
                Log.e(TAG, "Invalid GLB header in ${file.name}")
                return null
            }

            // Read JSON chunk
            val jsonLength = buf.int
            val jsonType = buf.int
            if (jsonType != CHUNK_JSON || jsonLength < 0 || jsonLength > buf.remaining()) {
                Log.e(TAG, "Missing or invalid JSON chunk in ${file.name}")
                return null
            }
            val jsonBytes = ByteArray(jsonLength)
            buf.get(jsonBytes)
            val jsonStr = String(jsonBytes, Charsets.UTF_8)
            val gltfJson = JSONObject(jsonStr)
            if (isCancelled?.invoke() == true) return null

            // Read BIN chunk
            var binBuffer: ByteBuffer? = null
            if (buf.remaining() >= 8) {
                val binLength = buf.int
                val binType = buf.int
                if (binType == CHUNK_BIN && binLength >= 0 && binLength <= buf.remaining()) {
                    val binBytes = ByteArray(binLength)
                    buf.get(binBytes)
                    binBuffer = ByteBuffer.wrap(binBytes).order(ByteOrder.LITTLE_ENDIAN)
                }
            }

            return parseModelCpu(gltfJson, binBuffer, file.parentFile, isCancelled)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse GLB ${file.name}: ${e.message}", e)
            return null
        }
    }

    /**
     * A10: Bound-GL-thread uploader consuming a CPU-parsed [ParsedGlb]. Performs ONLY GPU texture
     * and VAO/VBO/IBO creation & buffer uploads — zero disk I/O or glTF JSON/accessor parsing.
     */
    fun uploadParsedOnGlThread(parsed: ParsedGlb): GlbModel? {
        val imageTexIds = ArrayList<Int>(parsed.parsedImages.size)
        val imageBitmaps = ArrayList<Bitmap?>(parsed.parsedImages.size)
        for (img in parsed.parsedImages) {
            val bmp = img.bitmap
            if (bmp != null && !bmp.isRecycled) {
                val texId = uploadGlbTexture(bmp, img.sampler)
                imageTexIds.add(texId)
                imageBitmaps.add(bmp)
            } else {
                imageTexIds.add(0)
                imageBitmaps.add(null)
            }
        }

        val textureIds = ArrayList<Int>()
        val cpuTextureBitmaps = ArrayList<Bitmap?>()
        val mapping = parsed.gltfTextureImageIndices
        if (mapping != null && mapping.isNotEmpty()) {
            for (srcImgIdx in mapping) {
                val glTexId = if (srcImgIdx in imageTexIds.indices) imageTexIds[srcImgIdx] else 0
                val cpuBmp = if (srcImgIdx in imageBitmaps.indices) imageBitmaps[srcImgIdx] else null
                textureIds.add(glTexId)
                cpuTextureBitmaps.add(cpuBmp)
            }
        } else {
            textureIds.addAll(imageTexIds)
            cpuTextureBitmaps.addAll(imageBitmaps)
        }

        val meshes = ArrayList<GlbMesh>(parsed.parsedMeshes.size)
        for (pm in parsed.parsedMeshes) {
            val gpuMesh = uploadGpuMeshFromParsed(pm)
            if (gpuMesh != null) meshes.add(gpuMesh)
        }

        return GlbModel(
            meshes = meshes,
            nodes = parsed.nodes,
            animations = parsed.animations,
            textures = textureIds,
            materials = parsed.materials,
            cpuTextureBitmaps = cpuTextureBitmaps,
            skins = parsed.skins,
            samplers = parsed.samplers,
            jointBudgetExceeded = parsed.jointBudgetExceeded,
            morphBudgetExceeded = parsed.morphBudgetExceeded,
            appliedJointCap = parsed.appliedJointCap,
            appliedMorphTargetCap = parsed.appliedMorphTargetCap,
            maxMorphVertexTargets = parsed.maxMorphVertexTargets,
            maxFaceInstances = parsed.maxFaceInstances,
            morphVertexTargets = parsed.morphVertexTargets,
            morphWorkloadClipped = parsed.morphWorkloadClipped,
            morphTargetsClipped = parsed.morphTargetsClipped
        )
    }

    fun load(file: File): GlbModel? {
        val parsed = parseCpu(file) ?: return null
        return uploadParsedOnGlThread(parsed)
    }

    private fun parseModelCpu(
        json: JSONObject,
        binBuffer: ByteBuffer?,
        baseDir: File?,
        isCancelled: (() -> Boolean)?
    ): ParsedGlb? {
        val bufferViews = json.optJSONArray("bufferViews")
        val accessors = json.optJSONArray("accessors")
        val meshesArr = json.optJSONArray("meshes")
        val nodesArr = json.optJSONArray("nodes")
        val imagesArr = json.optJSONArray("images")
        val gltfTexturesArr = json.optJSONArray("textures")
        val materialsArr = json.optJSONArray("materials")
        val samplersArr = json.optJSONArray("samplers")
        val skinsArr = json.optJSONArray("skins")

        // Phase 5: parse sampler state first so image uploads can honour glTF wrap/filter modes.
        val samplers = ArrayList<GlbSampler>()
        if (samplersArr != null) {
            for (s in 0 until samplersArr.length()) {
                val sObj = samplersArr.optJSONObject(s) ?: continue
                samplers.add(
                    GlbSampler(
                        magFilter = mapGlFilter(sObj.optInt("magFilter", 0), GLES30.GL_LINEAR),
                        minFilter = mapGlFilter(sObj.optInt("minFilter", 0), GLES30.GL_LINEAR_MIPMAP_LINEAR),
                        wrapS = mapGlWrap(sObj.optInt("wrapS", 10497)),
                        wrapT = mapGlWrap(sObj.optInt("wrapT", 10497))
                    )
                )
            }
        }
        val defaultSampler = GlbSampler(
            GLES30.GL_LINEAR,
            GLES30.GL_LINEAR_MIPMAP_LINEAR,
            GLES30.GL_REPEAT,
            GLES30.GL_REPEAT
        )

        // 1. Decode embedded images (bufferView) or URI images on CPU (no GL texture upload here).
        val parsedImages = ArrayList<ParsedImage>()
        fun abortAndRecycle(): ParsedGlb? {
            for (img in parsedImages) {
                val bmp = img.bitmap ?: continue
                try {
                    if (!bmp.isRecycled) bmp.recycle()
                } catch (_: Throwable) {
                }
            }
            return null
        }

        if (imagesArr != null) {
            for (i in 0 until imagesArr.length()) {
                if (isCancelled?.invoke() == true) return abortAndRecycle()
                val imgObj = imagesArr.getJSONObject(i)
                var bmp: Bitmap? = null
                val bvIdx = imgObj.optInt("bufferView", -1)
                if (bvIdx >= 0 && binBuffer != null && bufferViews != null && bvIdx < bufferViews.length()) {
                    val bv = bufferViews.getJSONObject(bvIdx)
                    val offset = bv.optInt("byteOffset", 0)
                    val byteLength = bv.getInt("byteLength")
                    val imgBytes = ByteArray(byteLength)
                    binBuffer.position(offset)
                    binBuffer.get(imgBytes)
                    bmp = BitmapFactory.decodeByteArray(imgBytes, 0, byteLength)
                } else {
                    val uri = imgObj.optString("uri", "")
                    if (uri.isNotEmpty()) bmp = decodeUriImage(uri, baseDir)
                }
                val sampler = samplerForImage(i, gltfTexturesArr, samplers) ?: defaultSampler
                parsedImages.add(ParsedImage(bitmap = bmp, sampler = sampler))
            }
        }

        val gltfTextureImageIndices: IntArray? = if (gltfTexturesArr != null && gltfTexturesArr.length() > 0) {
            IntArray(gltfTexturesArr.length()) { t ->
                gltfTexturesArr.optJSONObject(t)?.optInt("source", t) ?: t
            }
        } else {
            null
        }
        if (isCancelled?.invoke() == true) return abortAndRecycle()

        // 1a. Phase 5: parse skins (joints + inverse bind matrices) with the joint budget.
        // Category 10 W2: the effective cap is the negotiated capacity (default 32).
        val effectiveJointCap = capacity.maxJoints
        val skins = ArrayList<GlbSkin>()
        var jointBudgetExceeded = false
        if (skinsArr != null && accessors != null && bufferViews != null && binBuffer != null) {
            for (s in 0 until skinsArr.length()) {
                if (isCancelled?.invoke() == true) return abortAndRecycle()
                val sObj = skinsArr.optJSONObject(s) ?: continue
                val jointsArr = sObj.optJSONArray("joints") ?: continue
                val rawCount = jointsArr.length()
                if (rawCount > effectiveJointCap) jointBudgetExceeded = true
                val count = minOf(rawCount, effectiveJointCap)
                val joints = IntArray(count) { jointsArr.optInt(it, -1) }
                val ibmAcc = sObj.optInt("inverseBindMatrices", -1)
                val ibm = if (ibmAcc >= 0) {
                    extractAccessorFloats(ibmAcc, accessors, bufferViews, binBuffer)
                } else {
                    FloatArray(count * 16).also { arr ->
                        for (j in 0 until count) {
                            arr[j * 16] = 1f; arr[j * 16 + 5] = 1f
                            arr[j * 16 + 10] = 1f; arr[j * 16 + 15] = 1f
                        }
                    }
                }
                if (ibm.size >= count * 16) {
                    skins.add(GlbSkin(joints, ibm.copyOf(count * 16)))
                }
            }
        }

        // 1b. Parse glTF 2.0 materials (pbrMetallicRoughness, normalTexture, occlusionTexture, emissiveTexture, emissiveFactor, doubleSided)
        val materials = ArrayList<GlbMaterial>()
        if (materialsArr != null) {
            for (m in 0 until materialsArr.length()) {
                val matObj = materialsArr.optJSONObject(m) ?: continue
                val name = matObj.optString("name", "mat_$m")
                val pbr = matObj.optJSONObject("pbrMetallicRoughness")
                val baseColor = floatArrayOf(1f, 1f, 1f, 1f)
                val bcArr = pbr?.optJSONArray("baseColorFactor")
                if (bcArr != null && bcArr.length() >= 4) {
                    baseColor[0] = bcArr.getDouble(0).toFloat().coerceIn(0f, 1f)
                    baseColor[1] = bcArr.getDouble(1).toFloat().coerceIn(0f, 1f)
                    baseColor[2] = bcArr.getDouble(2).toFloat().coerceIn(0f, 1f)
                    baseColor[3] = bcArr.getDouble(3).toFloat().coerceIn(0f, 1f)
                }
                val metallic = (pbr?.optDouble("metallicFactor", 0.0)?.toFloat() ?: 0.0f).coerceIn(0f, 1f)
                val roughness = (pbr?.optDouble("roughnessFactor", 0.5)?.toFloat() ?: 0.5f).coerceIn(0.04f, 1f)
                val baseColorTexIdx = pbr?.optJSONObject("baseColorTexture")?.optInt("index", -1) ?: -1
                val mrTexIdx = pbr?.optJSONObject("metallicRoughnessTexture")?.optInt("index", -1) ?: -1
                val normTexObj = matObj.optJSONObject("normalTexture")
                val normTexIdx = normTexObj?.optInt("index", -1) ?: -1
                val normScale = (normTexObj?.optDouble("scale", 1.0)?.toFloat() ?: 1.0f).coerceIn(0f, 4f)
                val occTexObj = matObj.optJSONObject("occlusionTexture")
                val occTexIdx = occTexObj?.optInt("index", -1) ?: -1
                val occStrength = (occTexObj?.optDouble("strength", 1.0)?.toFloat() ?: 1.0f).coerceIn(0f, 1f)
                val emTexIdx = matObj.optJSONObject("emissiveTexture")?.optInt("index", -1) ?: -1
                val emissive = floatArrayOf(0f, 0f, 0f)
                val emArr = matObj.optJSONArray("emissiveFactor")
                if (emArr != null && emArr.length() >= 3) {
                    emissive[0] = emArr.getDouble(0).toFloat().coerceAtLeast(0f)
                    emissive[1] = emArr.getDouble(1).toFloat().coerceAtLeast(0f)
                    emissive[2] = emArr.getDouble(2).toFloat().coerceAtLeast(0f)
                }
                val alphaMode = matObj.optString("alphaMode", "OPAQUE")
                val alphaCutoff = matObj.optDouble("alphaCutoff", 0.5).toFloat().coerceIn(0f, 1f)
                val doubleSided = matObj.optBoolean("doubleSided", false)
                materials.add(
                    GlbMaterial(
                        name = name,
                        baseColorFactor = baseColor,
                        metallicFactor = metallic,
                        roughnessFactor = roughness,
                        baseColorTextureIndex = baseColorTexIdx,
                        metallicRoughnessTextureIndex = mrTexIdx,
                        normalTextureIndex = normTexIdx,
                        normalScale = normScale,
                        occlusionTextureIndex = occTexIdx,
                        occlusionStrength = occStrength,
                        emissiveTextureIndex = emTexIdx,
                        emissiveFactor = emissive,
                        alphaMode = alphaMode,
                        alphaCutoff = alphaCutoff,
                        doubleSided = doubleSided
                    )
                )
            }
        }

        // 2. Parse Meshes and build CPU vertex/skin buffers (no GL calls)
        val parsedMeshes = ArrayList<ParsedMesh>()
        var morphBudgetExceeded = false
        var morphWorkloadClipped = false
        var morphTargetsClipped = false
        var morphVertexTargets = 0L
        val effectiveMorphCap = capacity.maxMorphTargets
        val perFaceMorphWorkload = capacity.maxMorphVertexTargets.coerceAtLeast(1)
        if (meshesArr != null && binBuffer != null && accessors != null && bufferViews != null) {
            for (m in 0 until meshesArr.length()) {
                if (isCancelled?.invoke() == true) return abortAndRecycle()
                val meshObj = meshesArr.getJSONObject(m)
                val prims = meshObj.optJSONArray("primitives") ?: continue
                val defaultWeightsArr = meshObj.optJSONArray("weights")
                val meshDefaultWeights = if (defaultWeightsArr != null) {
                    FloatArray(defaultWeightsArr.length()) { defaultWeightsArr.optDouble(it, 0.0).toFloat() }
                } else {
                    FloatArray(0)
                }
                val targetNames = ArrayList<String>()
                val extras = meshObj.optJSONObject("extras")
                val namesArr = extras?.optJSONArray("targetNames")
                if (namesArr != null) {
                    for (nIdx in 0 until namesArr.length()) targetNames.add(namesArr.optString(nIdx, "target_$nIdx"))
                }
                for (p in 0 until prims.length()) {
                    if (isCancelled?.invoke() == true) return abortAndRecycle()
                    val prim = prims.getJSONObject(p)
                    val attrs = prim.getJSONObject("attributes")

                    val posAccIdx = attrs.getInt("POSITION")
                    val posData = extractAccessorFloats(posAccIdx, accessors, bufferViews, binBuffer)

                    val normAccIdx = attrs.optInt("NORMAL", -1)
                    val normData = if (normAccIdx >= 0) extractAccessorFloats(normAccIdx, accessors, bufferViews, binBuffer) else null

                    // Phase 4: keep all four Texcoord sets for external face meshes (Mesh Map UV).
                    val uvSets = ArrayList<FloatArray?>(4)
                    for (setIdx in 0..3) {
                        val acc = attrs.optInt("TEXCOORD_$setIdx", -1)
                        uvSets.add(if (acc >= 0) extractAccessorFloats(acc, accessors, bufferViews, binBuffer) else null)
                    }
                    val uvData = uvSets[0]

                    // Phase 5: morph targets (POSITION deltas), clipped to the negotiated cap.
                    // Category 10 W2 (P-W2.0): also apply the per-face workload guard
                    // (vertices × targets), divided by the configured face-instance count.
                    val targetsArr = prim.optJSONArray("targets")
                    val morphTargets = ArrayList<MorphTarget>()
                    if (targetsArr != null && targetsArr.length() > 0) {
                        if (targetsArr.length() > effectiveMorphCap) {
                            morphBudgetExceeded = true
                            morphTargetsClipped = true
                        }
                        val vertCount = posData.size / 3
                        var targetCount = minOf(targetsArr.length(), effectiveMorphCap)
                        val workloadLimitTargets = if (vertCount > 0) perFaceMorphWorkload / vertCount else targetCount
                        if (targetCount > workloadLimitTargets) {
                            targetCount = workloadLimitTargets.coerceAtLeast(0)
                            morphWorkloadClipped = true
                            morphBudgetExceeded = true
                        }
                        morphVertexTargets += vertCount.toLong() * targetCount.toLong()
                        for (t in 0 until targetCount) {
                            val tObj = targetsArr.optJSONObject(t) ?: continue
                            val targetPosAcc = tObj.optInt("POSITION", -1)
                            val deltas = if (targetPosAcc >= 0) {
                                extractAccessorFloats(targetPosAcc, accessors, bufferViews, binBuffer)
                            } else {
                                FloatArray(posData.size)
                            }
                            // Category 10 W2 (P-W2.1): optional NORMAL deltas, only when the mesh
                            // has base normals and the target declares them.
                            val targetNormAcc = tObj.optInt("NORMAL", -1)
                            val normalDeltas = if (targetNormAcc >= 0 && normData != null && normData.isNotEmpty()) {
                                val nd = extractAccessorFloats(targetNormAcc, accessors, bufferViews, binBuffer)
                                if (nd.size >= normData.size) nd.copyOf(normData.size) else nd
                            } else {
                                FloatArray(0)
                            }
                            morphTargets.add(MorphTarget(deltas, normalDeltas))
                        }
                    }

                    // Phase 5: JOINTS_0 / WEIGHTS_0 for skinning.
                    val jointsAcc = attrs.optInt("JOINTS_0", -1)
                    val weightsAcc = attrs.optInt("WEIGHTS_0", -1)
                    val jointsData = if (jointsAcc >= 0) {
                        extractAccessorJoints(jointsAcc, accessors, bufferViews, binBuffer)
                    } else null
                    val weightsData = if (weightsAcc >= 0) {
                        extractAccessorWeights(weightsAcc, accessors, bufferViews, binBuffer)
                    } else null

                    val idxAccIdx = prim.optInt("indices", -1)
                    val indicesInt = if (idxAccIdx >= 0) {
                        extractAccessorIndicesInt(idxAccIdx, accessors, bufferViews, binBuffer)
                    } else null
                    val indicesShort = indicesInt?.let { arr ->
                        if (arr.all { it in 0..0xFFFF }) ShortArray(arr.size) { arr[it].toShort() } else null
                    }

                    val parsedMesh = buildParsedMeshCpu(
                        positions = posData,
                        normals = normData,
                        uvs = uvData,
                        uvSets = uvSets,
                        indices = indicesShort,
                        indicesInt = indicesInt,
                        joints = jointsData,
                        weights = weightsData,
                        morphTargets = morphTargets,
                        defaultMorphWeights = meshDefaultWeights,
                        morphTargetNames = targetNames,
                        matIdx = prim.optInt("material", 0),
                        gltfMeshIdx = m,
                        primIdx = p
                    )
                    if (parsedMesh != null) {
                        parsedMeshes.add(parsedMesh)
                    }
                }
            }
        }
        if (isCancelled?.invoke() == true) return abortAndRecycle()

        // 3. Build Nodes
        val nodes = ArrayList<GlbNode>()
        if (nodesArr != null) {
            for (n in 0 until nodesArr.length()) {
                val nodeObj = nodesArr.getJSONObject(n)
                val nodeName = nodeObj.optString("name", "node_$n")
                val meshIdx = nodeObj.optInt("mesh", -1)

                val trans = floatArrayOf(0f, 0f, 0f)
                val tArr = nodeObj.optJSONArray("translation")
                if (tArr != null && tArr.length() >= 3) {
                    trans[0] = tArr.getDouble(0).toFloat()
                    trans[1] = tArr.getDouble(1).toFloat()
                    trans[2] = tArr.getDouble(2).toFloat()
                }

                val rot = floatArrayOf(0f, 0f, 0f, 1f)
                val rArr = nodeObj.optJSONArray("rotation")
                if (rArr != null && rArr.length() >= 4) {
                    rot[0] = rArr.getDouble(0).toFloat()
                    rot[1] = rArr.getDouble(1).toFloat()
                    rot[2] = rArr.getDouble(2).toFloat()
                    rot[3] = rArr.getDouble(3).toFloat()
                }

                val scale = floatArrayOf(1f, 1f, 1f)
                val sArr = nodeObj.optJSONArray("scale")
                if (sArr != null && sArr.length() >= 3) {
                    scale[0] = sArr.getDouble(0).toFloat()
                    scale[1] = sArr.getDouble(1).toFloat()
                    scale[2] = sArr.getDouble(2).toFloat()
                }

                // Phase 5: matrix-authored node local transform (glTF 2.0 column-major matrix).
                val matrixArr = nodeObj.optJSONArray("matrix")
                val baseMatrix = if (matrixArr != null && matrixArr.length() >= 16) {
                    FloatArray(16) { matrixArr.optDouble(it, 0.0).toFloat() }
                } else {
                    null
                }

                nodes.add(
                    GlbNode(
                        name = nodeName,
                        meshIndex = meshIdx,
                        parentIndex = -1,
                        baseTranslation = trans,
                        baseRotation = rot,
                        baseScale = scale,
                        currentTranslation = trans.clone(),
                        currentRotation = rot.clone(),
                        currentScale = scale.clone(),
                        skinIndex = nodeObj.optInt("skin", -1),
                        baseMatrix = baseMatrix
                    )
                )
            }
            // Resolve parentIndex from children arrays
            for (n in 0 until nodesArr.length()) {
                val childrenArr = nodesArr.getJSONObject(n).optJSONArray("children") ?: continue
                for (c in 0 until childrenArr.length()) {
                    val childIdx = childrenArr.getInt(c)
                    if (childIdx in nodes.indices) {
                        nodes[childIdx] = nodes[childIdx].copy(parentIndex = n)
                    }
                }
            }
        }
        if (isCancelled?.invoke() == true) return abortAndRecycle()

        // 4. Build Animations
        val animations = ArrayList<GlbAnimation>()
        val animsArr = json.optJSONArray("animations")
        if (animsArr != null && binBuffer != null && accessors != null && bufferViews != null) {
            for (a in 0 until animsArr.length()) {
                if (isCancelled?.invoke() == true) return abortAndRecycle()
                val animObj = animsArr.getJSONObject(a)
                val animName = animObj.optString("name", "anim_$a")
                val animSamplers = animObj.getJSONArray("samplers")
                val channels = animObj.getJSONArray("channels")
                val compiledChannels = ArrayList<AnimationChannel>()
                var maxDuration = 1.0f

                for (c in 0 until channels.length()) {
                    val ch = channels.getJSONObject(c)
                    val samplerIdx = ch.getInt("sampler")
                    val sampler = animSamplers.getJSONObject(samplerIdx)
                    val target = ch.getJSONObject("target")
                    val targetNode = target.getInt("node")
                    val targetPath = target.getString("path") // "translation", "rotation", "scale"

                    val inputAcc = sampler.getInt("input")
                    val outputAcc = sampler.getInt("output")

                    val times = extractAccessorFloats(inputAcc, accessors, bufferViews, binBuffer)
                    val values = extractAccessorFloats(outputAcc, accessors, bufferViews, binBuffer)

                    if (times.isNotEmpty()) {
                        val dur = times.last()
                        if (dur > maxDuration) maxDuration = dur
                    }

                    compiledChannels.add(AnimationChannel(targetNode, targetPath, times, values))
                }

                animations.add(GlbAnimation(animName, maxDuration, compiledChannels))
            }
        }

        return ParsedGlb(
            parsedImages = parsedImages,
            gltfTextureImageIndices = gltfTextureImageIndices,
            skins = skins,
            materials = materials,
            parsedMeshes = parsedMeshes,
            nodes = nodes,
            animations = animations,
            samplers = samplers,
            jointBudgetExceeded = jointBudgetExceeded,
            morphBudgetExceeded = morphBudgetExceeded,
            appliedJointCap = effectiveJointCap,
            appliedMorphTargetCap = effectiveMorphCap,
            maxMorphVertexTargets = perFaceMorphWorkload,
            maxFaceInstances = capacity.maxFaceInstances,
            morphVertexTargets = morphVertexTargets,
            morphWorkloadClipped = morphWorkloadClipped,
            morphTargetsClipped = morphTargetsClipped
        )
    }

    private fun extractAccessorFloats(accIdx: Int, accessors: org.json.JSONArray, bufferViews: org.json.JSONArray, binBuffer: ByteBuffer): FloatArray {
        val acc = accessors.getJSONObject(accIdx)
        val count = acc.getInt("count")
        val type = acc.getString("type")
        val compCount = when (type) {
            "SCALAR" -> 1
            "VEC2" -> 2
            "VEC3" -> 3
            "VEC4" -> 4
            "MAT4" -> 16
            else -> 1
        }
        val totalFloats = count * compCount
        val out = FloatArray(totalFloats)
        val bvIdx = acc.optInt("bufferView", -1)
        if (bvIdx >= 0) {
            val bv = bufferViews.getJSONObject(bvIdx)
            val offset = bv.optInt("byteOffset", 0) + acc.optInt("byteOffset", 0)
            val byteStride = bv.optInt("byteStride", 0)
            val elemBytes = compCount * 4
            if (byteStride > elemBytes) {
                for (elem in 0 until count) {
                    binBuffer.position(offset + elem * byteStride)
                    val base = elem * compCount
                    for (c in 0 until compCount) {
                        out[base + c] = binBuffer.float
                    }
                }
            } else {
                binBuffer.position(offset)
                for (i in 0 until totalFloats) {
                    out[i] = binBuffer.float
                }
            }
        }
        // Phase 5: sparse accessor overrides.
        applySparseFloats(acc, out, count, compCount, bufferViews, binBuffer)
        return out
    }

    private fun applySparseFloats(
        acc: JSONObject,
        out: FloatArray,
        count: Int,
        compCount: Int,
        bufferViews: org.json.JSONArray,
        binBuffer: ByteBuffer
    ) {
        val sparse = acc.optJSONObject("sparse") ?: return
        val sparseCount = sparse.optInt("count", 0).coerceAtMost(count)
        if (sparseCount <= 0) return
        val indices = readSparseIndices(sparse, bufferViews, binBuffer) ?: return
        val valuesObj = sparse.optJSONObject("values") ?: return
        val valBvIdx = valuesObj.optInt("bufferView", -1)
        if (valBvIdx < 0 || valBvIdx >= bufferViews.length()) return
        val valBv = bufferViews.getJSONObject(valBvIdx)
        val valOffset = valBv.optInt("byteOffset", 0) + valuesObj.optInt("byteOffset", 0)
        val n = minOf(sparseCount, indices.size)
        for (i in 0 until n) {
            val target = indices[i]
            if (target !in 0 until count) continue
            binBuffer.position(valOffset + i * compCount * 4)
            val base = target * compCount
            for (c in 0 until compCount) {
                out[base + c] = binBuffer.float
            }
        }
    }

    private fun readSparseIndices(
        sparse: JSONObject,
        bufferViews: org.json.JSONArray,
        binBuffer: ByteBuffer
    ): IntArray? {
        val indicesObj = sparse.optJSONObject("indices") ?: return null
        val count = sparse.optInt("count", 0)
        if (count <= 0) return null
        val bvIdx = indicesObj.optInt("bufferView", -1)
        if (bvIdx < 0 || bvIdx >= bufferViews.length()) return null
        val bv = bufferViews.getJSONObject(bvIdx)
        val offset = bv.optInt("byteOffset", 0) + indicesObj.optInt("byteOffset", 0)
        val compType = indicesObj.optInt("componentType", 5123)
        val elemBytes = when (compType) {
            5121 -> 1
            5125 -> 4
            else -> 2
        }
        val out = IntArray(count)
        binBuffer.position(offset)
        for (i in 0 until count) {
            out[i] = when (compType) {
                5121 -> binBuffer.get().toInt() and 0xFF
                5125 -> binBuffer.int
                else -> binBuffer.short.toInt() and 0xFFFF
            }
            if (elemBytes < 4) {
                // position() advanced exactly elemBytes for byte/short reads; nothing else to do.
            }
        }
        return out
    }

    private fun extractAccessorIndicesInt(
        accIdx: Int,
        accessors: org.json.JSONArray,
        bufferViews: org.json.JSONArray,
        binBuffer: ByteBuffer
    ): IntArray {
        val acc = accessors.getJSONObject(accIdx)
        val count = acc.getInt("count")
        val compType = acc.getInt("componentType")
        val out = IntArray(count)
        val bvIdx = acc.optInt("bufferView", -1)
        if (bvIdx >= 0) {
            val bv = bufferViews.getJSONObject(bvIdx)
            val offset = bv.optInt("byteOffset", 0) + acc.optInt("byteOffset", 0)
            val byteStride = bv.optInt("byteStride", 0)
            val elemBytes = when (compType) {
                5121 -> 1
                5125 -> 4
                else -> 2
            }
            if (byteStride > elemBytes) {
                for (i in 0 until count) {
                    binBuffer.position(offset + i * byteStride)
                    out[i] = readIndexValue(binBuffer, compType)
                }
            } else {
                binBuffer.position(offset)
                for (i in 0 until count) out[i] = readIndexValue(binBuffer, compType)
            }
        }
        // Sparse indices override (values use the accessor component type).
        val sparse = acc.optJSONObject("sparse")
        if (sparse != null) {
            val sparseCount = sparse.optInt("count", 0).coerceAtMost(count)
            val idx = readSparseIndices(sparse, bufferViews, binBuffer)
            val valuesObj = sparse.optJSONObject("values")
            if (sparseCount > 0 && idx != null && valuesObj != null) {
                val vBvIdx = valuesObj.optInt("bufferView", -1)
                if (vBvIdx in 0 until bufferViews.length()) {
                    val vBv = bufferViews.getJSONObject(vBvIdx)
                    val vOff = vBv.optInt("byteOffset", 0) + valuesObj.optInt("byteOffset", 0)
                    val elemBytes = when (compType) {
                        5121 -> 1
                        5125 -> 4
                        else -> 2
                    }
                    val n = minOf(sparseCount, idx.size)
                    for (i in 0 until n) {
                        binBuffer.position(vOff + i * elemBytes)
                        val target = idx[i]
                        if (target in 0 until count) out[target] = readIndexValue(binBuffer, compType)
                    }
                }
            }
        }
        return out
    }

    private fun readIndexValue(buf: ByteBuffer, compType: Int): Int = when (compType) {
        5121 -> buf.get().toInt() and 0xFF
        5125 -> buf.int
        else -> buf.short.toInt() and 0xFFFF
    }

    private fun extractAccessorJoints(
        accIdx: Int,
        accessors: org.json.JSONArray,
        bufferViews: org.json.JSONArray,
        binBuffer: ByteBuffer
    ): IntArray {
        val acc = accessors.getJSONObject(accIdx)
        val count = acc.getInt("count")
        val compType = acc.getInt("componentType")
        val out = IntArray(count * 4)
        val bvIdx = acc.optInt("bufferView", -1)
        if (bvIdx < 0) return out
        val bv = bufferViews.getJSONObject(bvIdx)
        val offset = bv.optInt("byteOffset", 0) + acc.optInt("byteOffset", 0)
        val byteStride = bv.optInt("byteStride", 0)
        val elemBytes = if (compType == 5121) 4 else 8
        for (v in 0 until count) {
            binBuffer.position(offset + v * (if (byteStride > elemBytes) byteStride else elemBytes))
            for (c in 0 until 4) {
                out[v * 4 + c] = if (compType == 5121) {
                    binBuffer.get().toInt() and 0xFF
                } else {
                    binBuffer.short.toInt() and 0xFFFF
                }
            }
        }
        return out
    }

    private fun extractAccessorWeights(
        accIdx: Int,
        accessors: org.json.JSONArray,
        bufferViews: org.json.JSONArray,
        binBuffer: ByteBuffer
    ): FloatArray {
        val acc = accessors.getJSONObject(accIdx)
        val count = acc.getInt("count")
        val compType = acc.getInt("componentType")
        val out = FloatArray(count * 4)
        val bvIdx = acc.optInt("bufferView", -1)
        if (bvIdx < 0) return out
        val bv = bufferViews.getJSONObject(bvIdx)
        val offset = bv.optInt("byteOffset", 0) + acc.optInt("byteOffset", 0)
        val byteStride = bv.optInt("byteStride", 0)
        val elemBytes = when (compType) {
            5121 -> 4
            5123 -> 8
            else -> 16
        }
        for (v in 0 until count) {
            binBuffer.position(offset + v * (if (byteStride > elemBytes) byteStride else elemBytes))
            for (c in 0 until 4) {
                out[v * 4 + c] = when (compType) {
                    5121 -> (binBuffer.get().toInt() and 0xFF) / 255f
                    5123 -> (binBuffer.short.toInt() and 0xFFFF) / 65535f
                    else -> binBuffer.float
                }
            }
        }
        return out
    }

    private fun buildParsedMeshCpu(
        positions: FloatArray,
        normals: FloatArray?,
        uvs: FloatArray?,
        uvSets: List<FloatArray?> = emptyList(),
        indices: ShortArray?,
        indicesInt: IntArray? = null,
        joints: IntArray? = null,
        weights: FloatArray? = null,
        morphTargets: List<MorphTarget> = emptyList(),
        defaultMorphWeights: FloatArray = FloatArray(0),
        morphTargetNames: List<String> = emptyList(),
        matIdx: Int,
        gltfMeshIdx: Int = -1,
        primIdx: Int = 0
    ): ParsedMesh? {
        val vertCount = positions.size / 3
        if (vertCount == 0) return null

        // Always interleave 8 floats per vertex on CPU: Position (3) + Normal (3) + UV (2)
        val strideFloats = 8
        val interleaved = FloatArray(vertCount * strideFloats)
        var pIdx = 0; var nIdx = 0; var uIdx = 0; var outIdx = 0

        for (v in 0 until vertCount) {
            interleaved[outIdx++] = positions[pIdx++]
            interleaved[outIdx++] = positions[pIdx++]
            interleaved[outIdx++] = positions[pIdx++]
            if (normals != null && nIdx + 2 < normals.size) {
                interleaved[outIdx++] = normals[nIdx++]
                interleaved[outIdx++] = normals[nIdx++]
                interleaved[outIdx++] = normals[nIdx++]
            } else {
                interleaved[outIdx++] = 0f
                interleaved[outIdx++] = 0f
                interleaved[outIdx++] = 1f
            }
            if (uvs != null && uIdx + 1 < uvs.size) {
                interleaved[outIdx++] = uvs[uIdx++]
                interleaved[outIdx++] = uvs[uIdx++]
            } else {
                interleaved[outIdx++] = 0f
                interleaved[outIdx++] = 0f
            }
        }

        val indexCount = indicesInt?.size ?: indices?.size ?: vertCount
        val useUint32 = indicesInt != null && indicesInt.any { it > 0xFFFF }
        val indexType = if (useUint32) GLES30.GL_UNSIGNED_INT else GLES30.GL_UNSIGNED_SHORT
        val hasSkinData = joints != null && weights != null &&
            joints.size >= vertCount * 4 && weights.size >= vertCount * 4
        val skinData = if (hasSkinData) {
            FloatArray(vertCount * 8).also { data ->
                for (v in 0 until vertCount) {
                    for (c in 0 until 4) {
                        data[v * 8 + c] = joints!![v * 4 + c].toFloat()
                        data[v * 8 + 4 + c] = weights!![v * 4 + c]
                    }
                }
            }
        } else {
            null
        }
        val hasMorphNormalData = morphTargets.any { it.normalDeltas.isNotEmpty() } &&
            normals != null && normals.isNotEmpty()

        return ParsedMesh(
            vertCount = vertCount,
            interleaved = interleaved,
            positions = positions,
            normals = normals,
            uvs = uvs,
            uvSets = uvSets,
            indices = indices,
            indicesInt = indicesInt,
            indexCount = indexCount,
            useUint32 = useUint32,
            indexType = indexType,
            joints = joints,
            weights = weights,
            skinData = skinData,
            morphTargets = morphTargets,
            defaultMorphWeights = defaultMorphWeights,
            morphTargetNames = morphTargetNames,
            hasMorphNormalData = hasMorphNormalData,
            matIdx = matIdx,
            gltfMeshIdx = gltfMeshIdx,
            primIdx = primIdx
        )
    }

    private fun uploadGpuMeshFromParsed(mesh: ParsedMesh): GlbMesh? {
        if (mesh.vertCount == 0) return null
        val strideFloats = 8
        val interleaved = mesh.interleaved
        val positions = mesh.positions
        val normals = mesh.normals
        val uvs = mesh.uvs
        val uvSets = mesh.uvSets
        val indices = mesh.indices
        val indicesInt = mesh.indicesInt
        val indexCount = mesh.indexCount
        val useUint32 = mesh.useUint32
        val indexType = mesh.indexType
        val morphTargets = mesh.morphTargets
        val skinData = mesh.skinData
        val hasMorphNormalData = mesh.hasMorphNormalData

        val vaos = IntArray(1)
        val vbos = IntArray(1)
        val ibos = IntArray(1)
        var skinVbo = 0
        var morphPositionVbo = 0
        var morphNormalVbo = 0
        try {
            GLES30.glGenVertexArrays(1, vaos, 0)
            GLES30.glGenBuffers(1, vbos, 0)
            GLES30.glGenBuffers(1, ibos, 0)

            if (vaos[0] != 0 && vbos[0] != 0) {
                GLES30.glBindVertexArray(vaos[0])

                // Upload pre-interleaved vertex buffer
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbos[0])
                val fb = ByteBuffer.allocateDirect(interleaved.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                fb.put(interleaved).position(0)
                GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, interleaved.size * 4, fb, GLES30.GL_STATIC_DRAW)

                val strideBytes = strideFloats * 4

                // Location 1: Normal (offset 12 bytes)
                GLES30.glEnableVertexAttribArray(1)
                GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, strideBytes, 3 * 4)

                // Location 2: UV (offset 24 bytes)
                GLES30.glEnableVertexAttribArray(2)
                GLES30.glVertexAttribPointer(2, 2, GLES30.GL_FLOAT, false, strideBytes, 6 * 4)

                if (morphTargets.isNotEmpty()) {
                    // Phase 5: separate dynamic position VBO so weighted deltas can be uploaded.
                    val extra = IntArray(1)
                    GLES30.glGenBuffers(1, extra, 0)
                    morphPositionVbo = extra[0]
                    GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, morphPositionVbo)
                    val pb = ByteBuffer.allocateDirect(positions.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                    pb.put(positions).position(0)
                    GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, positions.size * 4, pb, GLES30.GL_DYNAMIC_DRAW)
                    GLES30.glEnableVertexAttribArray(0)
                    GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 3 * 4, 0)
                } else {
                    // Location 0: Position (offset 0 of the interleaved VBO)
                    GLES30.glEnableVertexAttribArray(0)
                    GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, strideBytes, 0)
                }

                if (morphTargets.isNotEmpty() && hasMorphNormalData) {
                    // Category 10 W2 (P-W2.1): separate dynamic normal VBO for morphed normals.
                    val extra = IntArray(1)
                    GLES30.glGenBuffers(1, extra, 0)
                    morphNormalVbo = extra[0]
                    GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, morphNormalVbo)
                    val nb = ByteBuffer.allocateDirect(normals!!.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                    nb.put(normals).position(0)
                    GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, normals.size * 4, nb, GLES30.GL_DYNAMIC_DRAW)
                    GLES30.glEnableVertexAttribArray(1)
                    GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 3 * 4, 0)
                }

                if (skinData != null) {
                    // Phase 5: pre-interleaved JOINTS_0 (vec4) + WEIGHTS_0 (vec4) as 8 floats.
                    val extra = IntArray(1)
                    GLES30.glGenBuffers(1, extra, 0)
                    skinVbo = extra[0]
                    GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, skinVbo)
                    val sb = ByteBuffer.allocateDirect(skinData.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                    sb.put(skinData).position(0)
                    GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, skinData.size * 4, sb, GLES30.GL_STATIC_DRAW)
                    GLES30.glEnableVertexAttribArray(3)
                    GLES30.glVertexAttribPointer(3, 4, GLES30.GL_FLOAT, false, 8 * 4, 0)
                    GLES30.glEnableVertexAttribArray(4)
                    GLES30.glVertexAttribPointer(4, 4, GLES30.GL_FLOAT, false, 8 * 4, 4 * 4)
                }

                if (ibos[0] != 0 && indexCount > 0) {
                    GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ibos[0])
                    if (useUint32) {
                        val intIndices = indicesInt!!
                        val ib = ByteBuffer.allocateDirect(intIndices.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
                        ib.put(intIndices).position(0)
                        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, intIndices.size * 4, ib, GLES30.GL_STATIC_DRAW)
                    } else if (indices != null) {
                        val sb = ByteBuffer.allocateDirect(indices.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
                        sb.put(indices).position(0)
                        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, indices.size * 2, sb, GLES30.GL_STATIC_DRAW)
                    }
                }

                GLES30.glBindVertexArray(0)
            }
        } catch (_: Throwable) {
            // Headless JVM test environment
        }
        return GlbMesh(
            vao = vaos[0],
            vbo = vbos[0],
            ibo = ibos[0],
            indexCount = indexCount,
            materialIndex = mesh.matIdx,
            hasNormals = normals != null,
            hasTexCoords = uvs != null,
            cpuPositions = positions,
            cpuIndices = indices,
            cpuNormals = normals ?: FloatArray(0),
            cpuTexCoords = uvs ?: FloatArray(0),
            cpuTexCoordSets = List(4) { i -> uvSets.getOrNull(i) ?: FloatArray(0) },
            cpuJoints = mesh.joints ?: IntArray(0),
            cpuWeights = mesh.weights ?: FloatArray(0),
            morphTargets = morphTargets,
            defaultMorphWeights = mesh.defaultMorphWeights,
            morphTargetNames = mesh.morphTargetNames,
            morphPositionVbo = morphPositionVbo,
            morphNormalVbo = morphNormalVbo,
            skinVbo = skinVbo,
            indexType = indexType,
            cpuIndicesInt = indicesInt,
            gltfMeshIndex = mesh.gltfMeshIdx,
            primitiveIndex = mesh.primIdx
        )
    }

    private fun decodeUriImage(uri: String, baseDir: File?): Bitmap? {
        return try {
            if (uri.startsWith("data:")) {
                val comma = uri.indexOf(',')
                if (comma < 0) return null
                val meta = uri.substring(0, comma)
                val payload = uri.substring(comma + 1)
                val bytes = if (meta.contains(";base64", ignoreCase = true)) {
                    Base64.decode(payload, Base64.DEFAULT)
                } else {
                    payload.toByteArray(Charsets.UTF_8)
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } else {
                val file = File(baseDir ?: File("."), uri)
                if (!file.isFile) null else BitmapFactory.decodeFile(file.absolutePath)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun samplerForImage(
        imageIndex: Int,
        texturesArr: org.json.JSONArray?,
        samplers: List<GlbSampler>
    ): GlbSampler? {
        if (texturesArr == null) return null
        for (t in 0 until texturesArr.length()) {
            val tObj = texturesArr.optJSONObject(t) ?: continue
            val source = tObj.optInt("source", t)
            if (source == imageIndex) {
                val sIdx = tObj.optInt("sampler", -1)
                return samplers.getOrNull(sIdx)
            }
        }
        return null
    }

    private fun mapGlFilter(value: Int, default: Int): Int = when (value) {
        9728 -> GLES30.GL_NEAREST
        9729 -> GLES30.GL_LINEAR
        9984 -> GLES30.GL_NEAREST_MIPMAP_NEAREST
        9985 -> GLES30.GL_LINEAR_MIPMAP_NEAREST
        9986 -> GLES30.GL_NEAREST_MIPMAP_LINEAR
        9987 -> GLES30.GL_LINEAR_MIPMAP_LINEAR
        else -> default
    }

    private fun mapGlWrap(value: Int): Int = when (value) {
        33071 -> GLES30.GL_CLAMP_TO_EDGE
        33648 -> GLES30.GL_MIRRORED_REPEAT
        else -> GLES30.GL_REPEAT
    }

    private fun uploadGlbTexture(bitmap: Bitmap, sampler: GlbSampler): Int {
        return try {
            val textures = IntArray(1)
            GLES30.glGenTextures(1, textures, 0)
            val texId = textures[0]
            if (texId == 0) return 0

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, sampler.minFilter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, sampler.magFilter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, sampler.wrapS)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, sampler.wrapT)

            android.opengl.GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            texId
        } catch (_: Throwable) {
            0
        }
    }
}
