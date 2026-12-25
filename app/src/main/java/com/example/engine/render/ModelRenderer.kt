package com.example.engine.render

import android.opengl.GLES30
import android.opengl.Matrix
import com.example.engine.scene.*
import com.example.engine.signal.FacePoseAdapter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * ModelRenderer: Renders 3D glTF models with materials, camera-space lighting,
 * and skeletal/TRS animation playback (LINEAR & SLERP interpolation) (README Section 5.9, 5.11 & 21 Step 4).
 */
class ModelRenderer {

    private val tempMvp = FloatArray(16)
    private val tempModelView = FloatArray(16)
    private val velocityCurrMvp = FloatArray(16)
    private val velocityPrevMvp = FloatArray(16)
    private val scratchAnimQ = FloatArray(4)
    private val defaultAmbient = floatArrayOf(0.4f, 0.4f, 0.4f)
    private val defaultLightDirs = floatArrayOf(0f, 0.6f, 0.8f, 0f, 0f, 1f)
    private val defaultLightColors = floatArrayOf(1f, 1f, 1f, 0f, 0f, 0f)
    private val defaultLightIntensities = floatArrayOf(0.7f, 0f)
    private val skinPaletteScratch = FloatArray(GlbLoader.MAX_JOINTS * 16)
    private val nodeWorldScratch = FloatArray(16)
    private val velocityParentScratch = FloatArray(16)
    private val velocityPrevParentScratch = FloatArray(16)
    private val velocityCurrWorldScratch = FloatArray(16)
    private val velocityPrevWorldScratch = FloatArray(16)

    /** Category 10 W4 (P-W4.0): camera-source texture bound for facial transfer (0 = none). */
    var lastCameraTextureId: Int = 0
        private set
    var lastAppliedMorphTargetCount: Int = 0
        private set
    /** Category 10 W2 (P-W2.1): true when the last morphed primitive uploaded morphed normals. */
    var lastAppliedMorphNormalCount: Int = 0
        private set
    /** Category 10 W2 (P-W2.2): joint bindings whose joint name/index did not resolve (fail-closed). */
    var lastUnresolvedJointBindingCount: Int = 0
        private set
    var lastAppliedJointCount: Int = 0
        private set
    /** Category 10 W4 (P-W4.2): true when the last primitive bound landmark-driven transfer. */
    var lastTransferActive: Boolean = false
        private set

    var lastFrontFaceMode: Int = GLES30.GL_CCW
        private set

    var lastBoundTemplate: String = "unlit@1"
        private set

    var lastBoundMetallic: Float = 0.0f
        private set

    var lastBoundRoughness: Float = 0.45f
        private set

    val lastBoundColor: FloatArray = floatArrayOf(1f, 1f, 1f, 1f)

    var lastDrawnPrimitiveCount: Int = 0
        private set

    var lastBoundAlphaMode: Int = 0
        private set

    var lastBoundAlphaCutoff: Float = 0.5f
        private set

    var lastBoundEmissiveMapTexId: Int = 0
        private set

    val lastModelViewMatrix: FloatArray = FloatArray(16)

    val lastResolvedSubnodeMaterials: MutableMap<String, String> = LinkedHashMap()

    companion object {
        fun resolvePrimaryModelMaterial(
            node: CompiledNode,
            materials: Map<String, CompiledMaterial>
        ): CompiledMaterial? {
            node.materialId?.let { materials[it] }?.let { return it }
            node.tags.firstNotNullOfOrNull { materials[it] }?.let { return it }
            if (node.type != "model" || materials.isEmpty()) return null

            val nodeIdNorm = node.id.lowercase()
            val assetIdNorm = (node.modelAssetId ?: "").lowercase()
            for ((matKey, matVal) in materials) {
                if (matVal.template == "faceTexture@1") continue
                val cleanKey = matKey.lowercase().removePrefix("mat_").removeSuffix("_mat")
                if (cleanKey.length >= 3 && (nodeIdNorm.contains(cleanKey) || assetIdNorm.contains(cleanKey))) {
                    return matVal
                }
            }
            val lit3dCandidates = materials.values.filter {
                it.template == "pbr@1" || it.template == "lambert@1"
            }
            if (lit3dCandidates.size == 1) {
                return lit3dCandidates[0]
            }
            return null
        }

        fun resolveSubnodeMaterial(
            node: CompiledNode,
            subnodeName: String?,
            glbMatName: String?,
            primaryMaterial: CompiledMaterial?,
            materials: Map<String, CompiledMaterial>
        ): CompiledMaterial? {
            if (materials.isEmpty()) return primaryMaterial
            val subNorm = subnodeName?.lowercase() ?: ""
            val matNorm = glbMatName?.lowercase() ?: ""
            if (subNorm.isNotEmpty() || matNorm.isNotEmpty()) {
                for (tag in node.tags) {
                    val tagMat = materials[tag] ?: continue
                    val tagLower = tag.lowercase()
                    if (tagLower.isNotEmpty() && (subNorm.contains(tagLower) || matNorm.contains(tagLower))) {
                        return tagMat
                    }
                }
                for ((key, candidate) in materials) {
                    if (candidate.template == "faceTexture@1") continue
                    val cleanKey = key.lowercase().removePrefix("mat_").removeSuffix("_mat")
                    if (cleanKey.length >= 3 && (subNorm.contains(cleanKey) || matNorm.contains(cleanKey))) {
                        return candidate
                    }
                }
            }
            return primaryMaterial
        }

        fun hasActiveGlbPbr(
            model: GlbLoader.GlbModel,
            activeMat: CompiledMaterial?,
            glbMat: GlbLoader.GlbMaterial? = null
        ): Boolean {
            if (activeMat?.template == "unlit@1") return false
            if (activeMat?.template == "pbr@1") return true
            if (model.materials.isEmpty()) return false
            if (activeMat != null && activeMat.template == "lambert@1" &&
                (activeMat.hasExplicitRoughness || activeMat.hasExplicitMetallic)
            ) {
                val matsToCheck = if (glbMat != null) listOf(glbMat) else model.materials
                val hasNonMattePbr = matsToCheck.any {
                    it.metallicFactor > 0.001f ||
                        it.roughnessFactor < 0.99f ||
                        it.normalTextureIndex >= 0 ||
                        it.metallicRoughnessTextureIndex >= 0 ||
                        it.occlusionTextureIndex >= 0 ||
                        it.emissiveTextureIndex >= 0
                }
                if (!hasNonMattePbr) return false
            }
            return true
        }
    }

    @JvmOverloads
    fun render(
        model: GlbLoader.GlbModel,
        node: CompiledNode,
        worldMatrix: FloatArray,
        viewProjectionMatrix: FloatArray,
        material: CompiledMaterial?,
        lighting: CompiledLighting?,
        opacity: Float,
        programs: MaterialRegistry,
        textureId: Int,
        clips: List<BehaviorRunner.CompiledClip> = emptyList(),
        activeTier: String = "A",
        frontFacing: Boolean = false,
        normalMapTexId: Int = 0,
        metallicRoughnessMapTexId: Int = 0,
        occlusionMapTexId: Int = 0,
        emissiveMapTexId: Int = 0,
        allMaterials: Map<String, CompiledMaterial> = emptyMap(),
        signalSlots: FloatArray? = null,
        // R4c: select the logarithmic-depth program variants and bind uLogDepthFC.
        logDepthEnabled: Boolean = false,
        logDepthFarScale: Float = 0f,
        // R7: OIT peel layer state (no-op for linear programs).
        oitEnabled: Boolean = false,
        oitPass: Int = -1,
        oitPrevDepthTexId: Int = 0,
        oitInvViewportX: Float = 0f,
        oitInvViewportY: Float = 0f,
        // Category 10 W2 (P-W2.5): per-face/per-node pose state. Null keeps the legacy GlbNode
        // write path (direct callers and tests).
        poseState: GlbPoseState? = null,
        // Category 10 W4 (P-W4.0): independent camera-source texture for facial transfer (0 = none).
        cameraTextureId: Int = 0,
        // Category 10 W4 (P-W4.2): live landmark frame [centerU, centerV, halfU, halfV] for the
        // declared eye/mouth region, strength and feather (null = transfer inactive).
        transferFrame: FloatArray? = null,
        transferStrength: Float = 0f,
        transferFeather: Float = 0.15f,
        // Category 10 W4.6: opt-in live landmark-driven deformable contour geometry.
        transferContour: FacialTransferContourFrame? = null
    ) {
        lastCameraTextureId = cameraTextureId
        lastTransferActive = false
        lastDrawnPrimitiveCount = 0
        lastResolvedSubnodeMaterials.clear()
        val primaryMaterial = material ?: resolvePrimaryModelMaterial(node, allMaterials)
        // Front-camera mirror via negative proj[0] flips triangle winding in NDC (CCW -> CW);
        // set glFrontFace accordingly so backface culling culls true backfaces on both cameras.
        val frontFaceMode = FacePoseAdapter.glFrontFaceForCamera(frontFacing)
        lastFrontFaceMode = frontFaceMode
        try {
            GLES30.glFrontFace(frontFaceMode)
        } catch (_: Throwable) {
        }

        // Category 10 W2 (P-W2.3/P-W2.5): the shared pose evaluator runs base reset -> clips ->
        // expression joint bindings -> local/world matrices. With a per-face poseState the result
        // never touches the shared GlbNode, so two faces/nodes cannot overwrite each other.
        lastUnresolvedJointBindingCount = if (poseState != null) {
            GlbPoseEvaluator.evaluatePose(
                model = model,
                node = node,
                rootWorldMatrix = worldMatrix,
                clips = clips,
                signalSlots = signalSlots,
                state = poseState
            )
        } else {
            GlbPoseEvaluator.evaluatePose(
                model = model,
                node = node,
                rootWorldMatrix = worldMatrix,
                clips = clips,
                signalSlots = signalSlots
            )
        }

        fun prepareModelViewMatrix(srcWorld: FloatArray) {
            System.arraycopy(srcWorld, 0, tempModelView, 0, 16)
            if (frontFacing) {
                // Mirror X in view space to match the front-camera X mirror in viewProjectionMatrix
                tempModelView[0] = -tempModelView[0]
                tempModelView[4] = -tempModelView[4]
                tempModelView[8] = -tempModelView[8]
                tempModelView[12] = -tempModelView[12]
            }
            System.arraycopy(tempModelView, 0, lastModelViewMatrix, 0, 16)
        }

        fun drawPrimitiveWithMaterial(
            mesh: GlbLoader.GlbMesh,
            activeMat: CompiledMaterial?,
            mvpMat: FloatArray,
            mvMat: FloatArray,
            glbNode: GlbLoader.GlbNode? = null,
            glbNodeIndex: Int = -1
        ) {
            val glbMat = if (mesh.materialIndex in model.materials.indices) model.materials[mesh.materialIndex] else null
            val useGlbPbr = hasActiveGlbPbr(model, activeMat, glbMat)
            val effectiveTemplate = when {
                activeMat?.template == "pbr@1" || useGlbPbr -> "pbr@1"
                activeMat?.template == "lambert@1" -> "lambert@1"
                else -> "unlit@1"
            }
            lastBoundTemplate = effectiveTemplate

            val linearProg = when (effectiveTemplate) {
                "pbr@1" -> if (programs.programPbr != 0) programs.programPbr else programs.programLambert
                "lambert@1" -> programs.programLambert
                else -> programs.programUnlit
            }
            val logProg = when (effectiveTemplate) {
                "pbr@1" -> when {
                    programs.programPbrLog != 0 -> programs.programPbrLog
                    programs.programLambertLog != 0 -> programs.programLambertLog
                    else -> linearProg
                }
                "lambert@1" -> if (programs.programLambertLog != 0) programs.programLambertLog else linearProg
                else -> if (programs.programUnlitLog != 0) programs.programUnlitLog else linearProg
            }
            val oitProg = when (effectiveTemplate) {
                "pbr@1" -> when {
                    programs.programPbrOit != 0 -> programs.programPbrOit
                    programs.programLambertOit != 0 -> programs.programLambertOit
                    else -> linearProg
                }
                "lambert@1" -> if (programs.programLambertOit != 0) programs.programLambertOit else linearProg
                else -> if (programs.programUnlitOit != 0) programs.programUnlitOit else linearProg
            }
            val prog = when {
                oitEnabled && oitProg != linearProg -> oitProg
                logDepthEnabled && logProg != linearProg -> logProg
                else -> linearProg
            }
            try {
                GLES30.glUseProgram(prog)
                MaterialRegistry.applyLogDepthUniforms(prog, logDepthEnabled, logDepthFarScale)
                MaterialRegistry.applyOitUniforms(
                    prog, oitEnabled, oitPass, oitPrevDepthTexId, oitInvViewportX, oitInvViewportY
                )
            } catch (_: Throwable) {
            }

            // Phase 5: apply morph target weights on upload (zero per-frame allocation).
            // Category 10 W2 (P-W2.1): also upload morphed normals when the mesh has NORMAL deltas.
            if (mesh.hasMorphTargets) {
                val weights = if (node.morphBindings.isNotEmpty() && signalSlots != null) {
                    val weightSize = maxOf(GlbLoader.MAX_MORPH_TARGETS, mesh.morphTargets.size)
                    val out = mesh.cpuMorphWeights?.takeIf { it.size >= weightSize }
                        ?: FloatArray(weightSize).also { mesh.cpuMorphWeights = it }
                    GlbMorph.computeWeights(mesh, node.morphBindings, signalSlots, out)
                    out
                } else {
                    mesh.defaultMorphWeights
                }
                val morphed = mesh.cpuMorphedPositions
                    ?: FloatArray(mesh.cpuPositions.size).also { mesh.cpuMorphedPositions = it }
                lastAppliedMorphTargetCount = GlbMorph.computePositions(mesh, weights, morphed)
                val upload = mesh.morphUploadBuffer ?: ByteBuffer.allocateDirect(morphed.size * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer().also { mesh.morphUploadBuffer = it }
                upload.clear()
                upload.put(morphed)
                (upload as java.nio.Buffer).position(0)
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, mesh.morphPositionVbo)
                GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, morphed.size * 4, upload)
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

                lastAppliedMorphNormalCount = 0
                if (mesh.hasMorphNormalTargets && mesh.morphNormalVbo != 0) {
                    val morphedNormals = mesh.cpuMorphedNormals
                        ?: FloatArray(mesh.cpuNormals.size).also { mesh.cpuMorphedNormals = it }
                    lastAppliedMorphNormalCount = GlbMorph.computeNormals(mesh, weights, morphedNormals)
                    val normalUpload = mesh.morphNormalUploadBuffer
                        ?: ByteBuffer.allocateDirect(morphedNormals.size * 4)
                            .order(ByteOrder.nativeOrder()).asFloatBuffer()
                            .also { mesh.morphNormalUploadBuffer = it }
                    normalUpload.clear()
                    normalUpload.put(morphedNormals)
                    (normalUpload as java.nio.Buffer).position(0)
                    GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, mesh.morphNormalVbo)
                    GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, morphedNormals.size * 4, normalUpload)
                    GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
                }
            }

            // Phase 5: two-bone / N-bone skin palette (root-relative joint matrices).
            // Category 10 W2 (P-W2.5): read the per-face poseState when supplied.
            lastAppliedJointCount = 0
            val skinIndex = glbNode?.skinIndex ?: -1
            val skin = if (skinIndex in model.skins.indices) model.skins[skinIndex] else null
            if (mesh.hasSkin && skin != null) {
                lastAppliedJointCount = if (poseState != null) {
                    GlbSkinning.computePalette(skin, poseState, skinPaletteScratch)
                } else {
                    GlbSkinning.computePalette(skin, model.nodes, skinPaletteScratch)
                }
            }
            val useSkin = mesh.hasSkin && lastAppliedJointCount > 0
            val uHasSkinLoc = GLES30.glGetUniformLocation(prog, "uHasSkin")
            if (uHasSkinLoc != -1) {
                GLES30.glUniform1i(uHasSkinLoc, if (useSkin) 1 else 0)
            }
            if (useSkin) {
                val uJointsLoc = GLES30.glGetUniformLocation(prog, "uJoints")
                if (uJointsLoc != -1) {
                    GLES30.glUniformMatrix4fv(
                        uJointsLoc,
                        lastAppliedJointCount,
                        false,
                        skinPaletteScratch,
                        0
                    )
                }
            }

            val matCol = activeMat?.color
            val glbCol = glbMat?.baseColorFactor
            val baseR = (matCol?.getOrElse(0) { 1f } ?: 1f) * (glbCol?.getOrElse(0) { 1f } ?: 1f)
            val baseG = (matCol?.getOrElse(1) { 1f } ?: 1f) * (glbCol?.getOrElse(1) { 1f } ?: 1f)
            val baseB = (matCol?.getOrElse(2) { 1f } ?: 1f) * (glbCol?.getOrElse(2) { 1f } ?: 1f)
            val matOpacity = activeMat?.opacity ?: 1f
            val nodeBaseOpacity = (node.baseOpacity.coerceIn(0f, 1f)).let { if (it > 0f) opacity / (material?.opacity ?: 1f).coerceAtLeast(0.001f) else opacity }
            val effectiveNodeOpacity = if (activeMat != null && activeMat !== material) {
                (nodeBaseOpacity * matOpacity).coerceIn(0f, 1f)
            } else {
                opacity.coerceIn(0f, 1f)
            }
            val baseA = ((glbCol?.getOrElse(3) { 1f } ?: 1f) * effectiveNodeOpacity).coerceIn(0f, 1f)
            lastBoundColor[0] = baseR
            lastBoundColor[1] = baseG
            lastBoundColor[2] = baseB
            lastBoundColor[3] = baseA

            val rawGlbAlphaMode = glbMat?.alphaMode?.uppercase() ?: "OPAQUE"
            val rawMatBlend = activeMat?.blend?.lowercase() ?: "opaque"
            val alphaModeInt = when {
                rawGlbAlphaMode == "MASK" || rawMatBlend == "mask" -> 1
                rawGlbAlphaMode == "BLEND" || rawMatBlend == "alpha" || baseA < 0.999f -> 2
                else -> 0
            }
            val alphaCutoff = (glbMat?.alphaCutoff ?: 0.5f).coerceIn(0.01f, 0.99f)
            lastBoundAlphaMode = alphaModeInt
            lastBoundAlphaCutoff = alphaCutoff

            // Configure blend and depth state per primitive
            when {
                rawMatBlend == "additive" -> {
                    GLES30.glEnable(GLES30.GL_BLEND)
                    GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
                }
                rawMatBlend == "multiply" -> {
                    GLES30.glEnable(GLES30.GL_BLEND)
                    GLES30.glBlendFunc(GLES30.GL_DST_COLOR, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                }
                alphaModeInt == 2 -> {
                    GLES30.glEnable(GLES30.GL_BLEND)
                    GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                }
                else -> {
                    GLES30.glDisable(GLES30.GL_BLEND)
                }
            }

            val depthTest = activeMat?.depthTest ?: true
            if (depthTest) GLES30.glEnable(GLES30.GL_DEPTH_TEST) else GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            val depthWrite = if (alphaModeInt == 2 && rawGlbAlphaMode == "BLEND" && activeMat == null) {
                false
            } else {
                activeMat?.depthWrite ?: (alphaModeInt != 2)
            }
            GLES30.glDepthMask(depthWrite)
            // R7: a peel layer holds one straight-alpha fragment per pixel (the nearest surface
            // above the previous layer's depth); layers are composited afterwards with `over`.
            if (oitEnabled) {
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glEnable(GLES30.GL_DEPTH_TEST)
                GLES30.glDepthMask(true)
            }

            val isDoubleSided = (activeMat?.doubleSided ?: false) || (glbMat?.doubleSided ?: (activeMat == null))
            if (isDoubleSided) {
                GLES30.glDisable(GLES30.GL_CULL_FACE)
            } else if (activeMat?.cull != false) {
                GLES30.glEnable(GLES30.GL_CULL_FACE)
                GLES30.glCullFace(GLES30.GL_BACK)
            }

            val isLit = (effectiveTemplate == "lambert@1" || effectiveTemplate == "pbr@1")
            val dblLoc = GLES30.glGetUniformLocation(prog, "uDoubleSided")
            if (isLit) {
                val ambLoc = GLES30.glGetUniformLocation(prog, "uAmbient")
                val lightCountLoc = GLES30.glGetUniformLocation(prog, "uLightCount")
                val lightDirLoc = GLES30.glGetUniformLocation(prog, "uLightDir[0]")
                    .let { if (it != -1) it else GLES30.glGetUniformLocation(prog, "uLightDir") }
                val lightColLoc = GLES30.glGetUniformLocation(prog, "uLightColor[0]")
                    .let { if (it != -1) it else GLES30.glGetUniformLocation(prog, "uLightColor") }
                val lightIntLoc = GLES30.glGetUniformLocation(prog, "uLightIntensity[0]")
                    .let { if (it != -1) it else GLES30.glGetUniformLocation(prog, "uLightIntensity") }
                val sheenLoc = GLES30.glGetUniformLocation(prog, "uFresnelSheen")

                val lightCount = lighting?.lightCount?.coerceIn(0, CompiledLighting.MAX_LIGHTS) ?: 1
                val amb = lighting?.ambient ?: defaultAmbient
                val lDirs = lighting?.lightDirs ?: defaultLightDirs
                val lCols = lighting?.lightColors ?: defaultLightColors
                val lInts = lighting?.lightIntensities ?: defaultLightIntensities

                if (ambLoc != -1) GLES30.glUniform3fv(ambLoc, 1, amb, 0)
                if (lightCountLoc != -1) GLES30.glUniform1i(lightCountLoc, lightCount)
                if (lightDirLoc != -1) GLES30.glUniform3fv(lightDirLoc, CompiledLighting.MAX_LIGHTS, lDirs, 0)
                if (lightColLoc != -1) GLES30.glUniform3fv(lightColLoc, CompiledLighting.MAX_LIGHTS, lCols, 0)
                if (lightIntLoc != -1) GLES30.glUniform1fv(lightIntLoc, CompiledLighting.MAX_LIGHTS, lInts, 0)
                if (dblLoc != -1) GLES30.glUniform1i(dblLoc, if (isDoubleSided) 1 else 0)
                if (sheenLoc != -1) GLES30.glUniform1f(sheenLoc, activeMat?.fresnelSheen ?: 0.15f)
            }

            val uColorLoc = GLES30.glGetUniformLocation(prog, "uColor")
            val uHasTexLoc = GLES30.glGetUniformLocation(prog, "uHasTexture")
            val uMvpLoc = GLES30.glGetUniformLocation(prog, "uMVP")
            val uMvLoc = GLES30.glGetUniformLocation(prog, "uModelView")
            val uTexLoc = GLES30.glGetUniformLocation(prog, "uTexture")
            val uUvRectLoc = GLES30.glGetUniformLocation(prog, "uUvRect")
            val uAlphaModeLoc = GLES30.glGetUniformLocation(prog, "uAlphaMode")
            val uAlphaCutoffLoc = GLES30.glGetUniformLocation(prog, "uAlphaCutoff")

            // Category 10 W4 (P-W4.2/P-W4.6): landmark-driven transfer on the character's authored region.
            val contourActive = transferContour != null && transferContour.valid && transferContour.plan != null
            val transferActive = (transferFrame != null || contourActive) &&
                cameraTextureId != 0 && transferStrength > 0f
            if (transferActive) lastTransferActive = true
            val uHasTransferLoc = GLES30.glGetUniformLocation(prog, "uHasTransfer")
            val uTransferStrengthLoc = GLES30.glGetUniformLocation(prog, "uTransferStrength")
            val uTransferFeatherLoc = GLES30.glGetUniformLocation(prog, "uTransferFeather")
            val uTransferFrameLoc = GLES30.glGetUniformLocation(prog, "uTransferFrame")
            val uHasCamLoc = GLES30.glGetUniformLocation(prog, "uHasCameraTexture")
            if (uHasTransferLoc != -1) GLES30.glUniform1i(uHasTransferLoc, if (transferActive) 1 else 0)
            if (uTransferStrengthLoc != -1) GLES30.glUniform1f(uTransferStrengthLoc, transferStrength.coerceIn(0f, 1f))
            if (uTransferFeatherLoc != -1) GLES30.glUniform1f(uTransferFeatherLoc, transferFeather.coerceIn(0f, 1f))
            if (uHasCamLoc != -1) GLES30.glUniform1i(uHasCamLoc, if (cameraTextureId != 0) 1 else 0)
            FacialTransferContourBinder.bind(prog, if (transferActive) transferContour else null)
            if (transferActive) {
                if (transferFrame != null && uTransferFrameLoc != -1) {
                    GLES30.glUniform4f(uTransferFrameLoc, transferFrame[0], transferFrame[1], transferFrame[2], transferFrame[3])
                }
                GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cameraTextureId)
                val uCamLoc = GLES30.glGetUniformLocation(prog, "uCameraTexture")
                if (uCamLoc != -1) GLES30.glUniform1i(uCamLoc, 5)
            }

            if (uUvRectLoc != -1) GLES30.glUniform4f(uUvRectLoc, 0f, 0f, 1f, 1f)
            if (uColorLoc != -1) GLES30.glUniform4f(uColorLoc, baseR, baseG, baseB, baseA)
            if (uAlphaModeLoc != -1) GLES30.glUniform1i(uAlphaModeLoc, alphaModeInt)
            if (uAlphaCutoffLoc != -1) GLES30.glUniform1f(uAlphaCutoffLoc, alphaCutoff)
            if (uMvpLoc != -1) GLES30.glUniformMatrix4fv(uMvpLoc, 1, false, mvpMat, 0)
            if (uMvLoc != -1) GLES30.glUniformMatrix4fv(uMvLoc, 1, false, mvMat, 0)

            if (effectiveTemplate == "pbr@1") {
                val uMetallicLoc = GLES30.glGetUniformLocation(prog, "uMetallic")
                val uRoughnessLoc = GLES30.glGetUniformLocation(prog, "uRoughness")
                val uNormScaleLoc = GLES30.glGetUniformLocation(prog, "uNormalScale")
                val uOccStrengthLoc = GLES30.glGetUniformLocation(prog, "uOcclusionStrength")
                val uEmissiveLoc = GLES30.glGetUniformLocation(prog, "uEmissive")
                val uHasMrMapLoc = GLES30.glGetUniformLocation(prog, "uHasMetallicRoughnessMap")
                val uMrMapLoc = GLES30.glGetUniformLocation(prog, "uMetallicRoughnessMap")
                val uHasNormMapLoc = GLES30.glGetUniformLocation(prog, "uHasNormalMap")
                val uNormMapLoc = GLES30.glGetUniformLocation(prog, "uNormalMap")
                val uHasOccMapLoc = GLES30.glGetUniformLocation(prog, "uHasOcclusionMap")
                val uOccMapLoc = GLES30.glGetUniformLocation(prog, "uOcclusionMap")
                val uHasEmMapLoc = GLES30.glGetUniformLocation(prog, "uHasEmissiveMap")
                val uEmMapLoc = GLES30.glGetUniformLocation(prog, "uEmissiveMap")

                val met = when {
                    activeMat != null && activeMat.hasExplicitMetallic -> activeMat.metallic
                    glbMat != null -> glbMat.metallicFactor
                    activeMat != null -> activeMat.metallic
                    else -> 0.0f
                }
                val rough = when {
                    activeMat != null && activeMat.hasExplicitRoughness -> activeMat.roughness
                    glbMat != null -> glbMat.roughnessFactor
                    activeMat != null -> activeMat.roughness
                    else -> 0.45f
                }
                val em = when {
                    activeMat != null && activeMat.hasExplicitEmissive -> activeMat.emissive
                    glbMat != null -> glbMat.emissiveFactor
                    activeMat != null -> activeMat.emissive
                    else -> floatArrayOf(0f, 0f, 0f)
                }
                val normScale = glbMat?.normalScale ?: activeMat?.normalScale ?: 1.0f
                val occStrength = glbMat?.occlusionStrength ?: activeMat?.occlusionStrength ?: 1.0f

                lastBoundMetallic = met
                lastBoundRoughness = rough
                if (uMetallicLoc != -1) GLES30.glUniform1f(uMetallicLoc, met)
                if (uRoughnessLoc != -1) GLES30.glUniform1f(uRoughnessLoc, rough)
                if (uNormScaleLoc != -1) GLES30.glUniform1f(uNormScaleLoc, normScale)
                if (uOccStrengthLoc != -1) GLES30.glUniform1f(uOccStrengthLoc, occStrength)
                if (uEmissiveLoc != -1) GLES30.glUniform3f(uEmissiveLoc, em[0], em[1], em[2])

                val mrTex = when {
                    metallicRoughnessMapTexId != 0 -> metallicRoughnessMapTexId
                    glbMat != null && glbMat.metallicRoughnessTextureIndex in model.textures.indices ->
                        model.textures[glbMat.metallicRoughnessTextureIndex]
                    else -> 0
                }
                if (uHasMrMapLoc != -1) GLES30.glUniform1i(uHasMrMapLoc, if (mrTex != 0) 1 else 0)
                if (mrTex != 0 && uMrMapLoc != -1) {
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, mrTex)
                    GLES30.glUniform1i(uMrMapLoc, 1)
                }

                val normTex = when {
                    normalMapTexId != 0 -> normalMapTexId
                    glbMat != null && glbMat.normalTextureIndex in model.textures.indices ->
                        model.textures[glbMat.normalTextureIndex]
                    else -> 0
                }
                if (uHasNormMapLoc != -1) GLES30.glUniform1i(uHasNormMapLoc, if (normTex != 0) 1 else 0)
                if (normTex != 0 && uNormMapLoc != -1) {
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, normTex)
                    GLES30.glUniform1i(uNormMapLoc, 2)
                }

                val occTex = when {
                    occlusionMapTexId != 0 -> occlusionMapTexId
                    glbMat != null && glbMat.occlusionTextureIndex in model.textures.indices ->
                        model.textures[glbMat.occlusionTextureIndex]
                    else -> 0
                }
                if (uHasOccMapLoc != -1) GLES30.glUniform1i(uHasOccMapLoc, if (occTex != 0) 1 else 0)
                if (occTex != 0 && uOccMapLoc != -1) {
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, occTex)
                    GLES30.glUniform1i(uOccMapLoc, 3)
                }

                val emTex = when {
                    emissiveMapTexId != 0 -> emissiveMapTexId
                    glbMat != null && glbMat.emissiveTextureIndex in model.textures.indices ->
                        model.textures[glbMat.emissiveTextureIndex]
                    else -> 0
                }
                lastBoundEmissiveMapTexId = emTex
                if (uHasEmMapLoc != -1) GLES30.glUniform1i(uHasEmMapLoc, if (emTex != 0) 1 else 0)
                if (emTex != 0 && uEmMapLoc != -1) {
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, emTex)
                    GLES30.glUniform1i(uEmMapLoc, 4)
                }
            }

            val meshTex = when {
                textureId != 0 -> textureId
                glbMat != null && glbMat.baseColorTextureIndex in model.textures.indices ->
                    model.textures[glbMat.baseColorTextureIndex]
                mesh.materialIndex in model.textures.indices -> model.textures[mesh.materialIndex]
                model.textures.isNotEmpty() -> model.textures[0]
                else -> 0
            }
            if (uHasTexLoc != -1) GLES30.glUniform1i(uHasTexLoc, if (meshTex != 0) 1 else 0)
            if (meshTex != 0 && uTexLoc != -1) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, meshTex)
                GLES30.glUniform1i(uTexLoc, 0)
            }

            GLES30.glBindVertexArray(mesh.vao)
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, mesh.indexCount, mesh.indexType, 0)
            GLES30.glBindVertexArray(0)
            if (transferActive) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            }
            lastDrawnPrimitiveCount++
        }

        // Draw meshes with LOD tier filtering, multi-primitive glTF mesh mapping, per-subnode material matching,
        // and two-pass ordering (opaque primitives first, alpha-blended glass/lenses second)
        if (model.nodes.isNotEmpty()) {
            for (blendPass in 0..1) {
                for (glbNodeIndex in model.nodes.indices) {
                    val glbNode = model.nodes[glbNodeIndex]
                    if (!isGlbNodeVisibleForTier(glbNode.name, activeTier)) {
                        continue
                    }
                    val primitives = model.meshesForGltfMeshIndex(glbNode.meshIndex)
                    if (primitives.isEmpty()) continue

                    for (mesh in primitives) {
                        val glbMat = if (mesh.materialIndex in model.materials.indices) model.materials[mesh.materialIndex] else null
                        val subMat = resolveSubnodeMaterial(node, glbNode.name, glbMat?.name, primaryMaterial, allMaterials)
                        val isTranslucentPrim = (subMat?.blend == "alpha" || subMat?.blend == "additive" || subMat?.blend == "multiply") ||
                            glbMat?.alphaMode.equals("BLEND", ignoreCase = true) ||
                            ((glbMat?.baseColorFactor?.getOrElse(3) { 1f } ?: 1f) * (subMat?.opacity ?: 1f) < 0.999f)
                        if ((blendPass == 0 && isTranslucentPrim) || (blendPass == 1 && !isTranslucentPrim)) {
                            continue
                        }
                        if (glbNode.name.isNotEmpty() && subMat != null) {
                            lastResolvedSubnodeMaterials[glbNode.name] = subMat.id
                        }
                        val nodeWorldMat = if (poseState != null) {
                            // Copy into a scratch offset-free view for multiplyMM; poseState slices
                            // are contiguous 16-float blocks, so use a temporary copy.
                            val off = glbNodeIndex * 16
                            System.arraycopy(poseState.worldMatrix, off, nodeWorldScratch, 0, 16)
                            nodeWorldScratch
                        } else {
                            glbNode.worldMatrix
                        }
                        Matrix.multiplyMM(tempMvp, 0, viewProjectionMatrix, 0, nodeWorldMat, 0)
                        prepareModelViewMatrix(nodeWorldMat)
                        drawPrimitiveWithMaterial(mesh, subMat, tempMvp, tempModelView, glbNode, glbNodeIndex)
                    }
                }
            }
        } else {
            Matrix.multiplyMM(tempMvp, 0, viewProjectionMatrix, 0, worldMatrix, 0)
            prepareModelViewMatrix(worldMatrix)
            for (blendPass in 0..1) {
                for (mesh in model.meshes) {
                    val glbMat = if (mesh.materialIndex in model.materials.indices) model.materials[mesh.materialIndex] else null
                    val subMat = resolveSubnodeMaterial(node, null, glbMat?.name, primaryMaterial, allMaterials)
                    val isTranslucentPrim = (subMat?.blend == "alpha" || subMat?.blend == "additive" || subMat?.blend == "multiply") ||
                        glbMat?.alphaMode.equals("BLEND", ignoreCase = true) ||
                        ((glbMat?.baseColorFactor?.getOrElse(3) { 1f } ?: 1f) * (subMat?.opacity ?: 1f) < 0.999f)
                    if ((blendPass == 0 && isTranslucentPrim) || (blendPass == 1 && !isTranslucentPrim)) {
                        continue
                    }
                    drawPrimitiveWithMaterial(mesh, subMat, tempMvp, tempModelView)
                }
            }
        }
        try {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        } catch (_: Throwable) {
        }
    }

    /**
     * R5: draws only rigid opaque primitives into the velocity target. Skinned/morph meshes,
     * blended/masked materials and translucent sub-materials are skipped, so TAA never accumulates
     * motion for non-rigid content. The model's current `glbNode.worldMatrix` values are reused from
     * the colour pass; previous node matrices are rebuilt from the previous root world.
     */
    fun renderVelocity(
        model: GlbLoader.GlbModel,
        node: CompiledNode,
        worldMatrix: FloatArray,
        previousWorldMatrix: FloatArray,
        currentViewProjection: FloatArray,
        previousViewProjection: FloatArray,
        taa: TaaRenderer,
        activeTier: String = "A",
        allMaterials: Map<String, CompiledMaterial> = emptyMap(),
        poseState: GlbPoseState? = null
    ): Int {
        val primaryMaterial = resolvePrimaryModelMaterial(node, allMaterials)
        var draws = 0

        fun eligible(mesh: GlbLoader.GlbMesh, subnodeName: String?): Boolean {
            if (mesh.hasSkin || mesh.hasMorphTargets) return false
            val glbMat = if (mesh.materialIndex in model.materials.indices) {
                model.materials[mesh.materialIndex]
            } else {
                null
            }
            if (glbMat?.alphaMode.equals("BLEND", ignoreCase = true) ||
                glbMat?.alphaMode.equals("MASK", ignoreCase = true)
            ) {
                return false
            }
            if ((glbMat?.baseColorFactor?.getOrElse(3) { 1f } ?: 1f) < 0.999f) return false
            val subMat = resolveSubnodeMaterial(node, subnodeName, glbMat?.name, primaryMaterial, allMaterials)
            return subMat == null || subMat.blend.equals("opaque", ignoreCase = true)
        }

        fun draw(mesh: GlbLoader.GlbMesh, currentWorld: FloatArray, previousWorld: FloatArray) {
            Matrix.multiplyMM(velocityCurrMvp, 0, currentViewProjection, 0, currentWorld, 0)
            Matrix.multiplyMM(velocityPrevMvp, 0, previousViewProjection, 0, previousWorld, 0)
            taa.drawPrimitive(
                vao = mesh.vao,
                indexCount = mesh.indexCount,
                indexType = mesh.indexType,
                currentMvp = velocityCurrMvp,
                previousMvp = velocityPrevMvp
            )
            draws++
        }

        if (model.nodes.isNotEmpty()) {
            for (glbNodeIndex in model.nodes.indices) {
                val glbNode = model.nodes[glbNodeIndex]
                if (!isGlbNodeVisibleForTier(glbNode.name, activeTier)) continue
                val parentIndex = glbNode.parentIndex
                // Rebuild from this node's root so a GLB instanced at several rigid nodes does not
                // inherit the last colour-pass transform. Category 10 W2 (P-W2.5): with a poseState
                // the rigid local matrix comes from the per-face state, not the shared GlbNode.
                val localMat = if (poseState != null) {
                    System.arraycopy(poseState.localMatrix, glbNodeIndex * 16, nodeWorldScratch, 0, 16)
                    nodeWorldScratch
                } else {
                    glbNode.localMatrix
                }
                val currentParent = if (poseState != null) {
                    if (parentIndex in model.nodes.indices) {
                        System.arraycopy(poseState.worldMatrix, parentIndex * 16, velocityParentScratch, 0, 16)
                        velocityParentScratch
                    } else {
                        worldMatrix
                    }
                } else if (parentIndex in model.nodes.indices) {
                    model.nodes[parentIndex].worldMatrix
                } else {
                    worldMatrix
                }
                val previousParent = if (poseState != null) {
                    if (parentIndex in model.nodes.indices) {
                        System.arraycopy(poseState.previousWorldMatrix, parentIndex * 16, velocityPrevParentScratch, 0, 16)
                        velocityPrevParentScratch
                    } else {
                        previousWorldMatrix
                    }
                } else if (parentIndex in model.nodes.indices) {
                    model.nodes[parentIndex].previousWorldMatrix
                } else {
                    previousWorldMatrix
                }
                val currentWorld = if (poseState != null) {
                    Matrix.multiplyMM(velocityCurrWorldScratch, 0, currentParent, 0, localMat, 0)
                    System.arraycopy(velocityCurrWorldScratch, 0, poseState.worldMatrix, glbNodeIndex * 16, 16)
                    velocityCurrWorldScratch
                } else {
                    Matrix.multiplyMM(glbNode.worldMatrix, 0, currentParent, 0, localMat, 0)
                    glbNode.worldMatrix
                }
                val previousWorld = if (poseState != null) {
                    Matrix.multiplyMM(velocityPrevWorldScratch, 0, previousParent, 0, localMat, 0)
                    System.arraycopy(velocityPrevWorldScratch, 0, poseState.previousWorldMatrix, glbNodeIndex * 16, 16)
                    velocityPrevWorldScratch
                } else {
                    Matrix.multiplyMM(glbNode.previousWorldMatrix, 0, previousParent, 0, localMat, 0)
                    glbNode.previousWorldMatrix
                }
                for (mesh in model.meshesForGltfMeshIndex(glbNode.meshIndex)) {
                    if (!eligible(mesh, glbNode.name)) continue
                    draw(mesh, currentWorld, previousWorld)
                }
            }
        } else {
            for (mesh in model.meshes) {
                if (!eligible(mesh, null)) continue
                draw(mesh, worldMatrix, previousWorldMatrix)
            }
        }
        return draws
    }

    private fun isGlbNodeVisibleForTier(nodeName: String, tier: String): Boolean {
        val lower = nodeName.lowercase()
        return when (tier.uppercase()) {
            "A" -> !lower.contains("lod_b") && !lower.contains("lod_c")
            "B" -> !lower.contains("lod_a") && !lower.contains("lod_c")
            "C" -> !lower.contains("lod_a") && !lower.contains("lod_b")
            else -> true
        }
    }

}
