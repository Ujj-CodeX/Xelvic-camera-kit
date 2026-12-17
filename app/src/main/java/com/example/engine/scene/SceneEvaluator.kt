package com.example.engine.scene

import android.opengl.Matrix
import com.example.engine.render.SpriteRenderer
import com.example.engine.signal.FaceState
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * SceneEvaluator computes the 4x4 model-view matrices for all nodes in the scene.
 * Resolves anchors, parent transforms, rotationFollow, and scales by FW.
 * Preallocates memory to guarantee zero frame-loop allocations.
 */
class SceneEvaluator(val maxNodes: Int = DEFAULT_CAPACITY) {

    // 16 floats per node matrix
    val worldMatrices = FloatArray(maxNodes * 16)
    val isNodeVisible = BooleanArray(maxNodes)

    // Temporary scratch buffers
    private val anchorPos = FloatArray(3)
    private val localMatrix = FloatArray(16)
    private val trsMatrix = FloatArray(16)
    private val tempMat = FloatArray(16)
    private val headRotationMat = FloatArray(16)
    // Phase 1 scratch: sprite stretch layout + billboard composition (no per-frame allocation).
    private val spriteLayoutScratch = SpriteRenderer.SpriteLayoutOut()
    private val spriteTexSizeScratch = IntArray(2)
    private val billboardMat = FloatArray(16)
    private val billboardLocalMat = FloatArray(16)

    fun evaluate(
        effect: CompiledEffect,
        faceState: FaceState,
        slots: PropertySlots
    ) {
        val nodes = effect.nodes
        val count = nodes.size.coerceAtMost(maxNodes)
        val fw = faceState.faceWidth.coerceAtLeast(0.01f)
        val pose = faceState.poseMatrix

        // Extract pure head rotation matrix from pose matrix
        headRotationMat[0] = pose[0]; headRotationMat[1] = pose[1]; headRotationMat[2] = pose[2]; headRotationMat[3] = 0f
        headRotationMat[4] = pose[4]; headRotationMat[5] = pose[5]; headRotationMat[6] = pose[6]; headRotationMat[7] = 0f
        headRotationMat[8] = pose[8]; headRotationMat[9] = pose[9]; headRotationMat[10] = pose[10]; headRotationMat[11] = 0f
        headRotationMat[12] = 0f; headRotationMat[13] = 0f; headRotationMat[14] = 0f; headRotationMat[15] = 1f

        val tierOverride = effect.tierOverrides[effect.activeTier]

        for (i in 0 until count) {
            val node = nodes[i]

            // Check visibility including active tier show/hide overrides
            val baseVisInTier = com.example.engine.governor.TierPolicy.isNodeVisibleInTier(i, node.baseVisible, tierOverride)
            val slotVis = slots.visible[i]
            val isVis = baseVisInTier && (slotVis > 0.5f) && (slots.opacity[i] > 0.001f)
            isNodeVisible[i] = isVis
            if (!isVis) continue

            // 1. Resolve Anchor
            if (node.anchor != null) {
                effect.anchorResolver.resolveAnchor(node.anchor, faceState, anchorPos)
            } else {
                anchorPos[0] = 0f; anchorPos[1] = 0f; anchorPos[2] = 0f
            }
            // Phase 2: an anchor may define an orientation. It is composed outside the node's own
            // rotation (anchor frame -> node local), with no per-frame allocation (the resolver
            // returns the stored quaternion).
            val anchorOrientation =
                if (node.anchor != null) effect.anchorResolver.orientationFor(node.anchor) else null

            // 2. Compute local TRS with property slots (position converted via FacePoseAdapter; rotation/scale unmirrored)
            val localX = node.basePosition[0] + anchorPos[0] + slots.position[i * 3]
            val localY = node.basePosition[1] + anchorPos[1] + slots.position[i * 3 + 1]
            val localZ = node.basePosition[2] + anchorPos[2] + slots.position[i * 3 + 2]
            val px = com.example.engine.signal.FacePoseAdapter.faceLocalXToPoseMeters(localX, fw)
            val py = localY * fw
            val pz = localZ * fw

            val rx = when (node.type) {
                "occluder" -> if (node.radiiFW != null && node.radiiFW.size >= 3) node.radiiFW[0] else 1f
                "sprite" -> node.spriteWidthFW
                else -> 1f
            }
            val ry = when (node.type) {
                "occluder" -> if (node.radiiFW != null && node.radiiFW.size >= 3) node.radiiFW[1] else 1f
                "sprite" -> node.spriteHeightFW
                else -> 1f
            }
            val rz = if (node.type == "occluder" && node.radiiFW != null && node.radiiFW.size >= 3) node.radiiFW[2] else 1f

            val sx = node.baseScale[0] * slots.scale[i * 3] * rx * fw
            val sy = node.baseScale[1] * slots.scale[i * 3 + 1] * ry * fw
            val sz = node.baseScale[2] * slots.scale[i * 3 + 2] * rz * fw

            // Phase 1: aspect-preserving stretch modes share one layout source with the draw paths.
            // `fit`/`contain` shrink the sprite's box in the matrix; `cover`/`tile` keep the box and
            // act through the UV window (the renderer recomputes the same layout at draw time). A
            // sprite that does not opt in, or whose texture dimensions are unknown, keeps the exact
            // box (historical behaviour).
            var stretchScaleX = 1f
            var stretchScaleY = 1f
            if (node.type == "sprite" && !node.spriteStretch.equals(CompiledNode.STRETCH_STRETCH, ignoreCase = true)) {
                val texSize = resolveSpriteTextureSize(node, effect)
                if (texSize != null) {
                    SpriteRenderer.computeSpriteLayoutInto(
                        spriteLayoutScratch,
                        node.spriteStretch,
                        node.spriteWidthFW,
                        node.spriteHeightFW,
                        texSize[0],
                        texSize[1],
                        flipH = false,
                        flipV = false
                    )
                    stretchScaleX = spriteLayoutScratch.sizeScaleX
                    stretchScaleY = spriteLayoutScratch.sizeScaleY
                }
            }

            // Rotation quaternion: combine baseRotation and animated slots
            val bqx = node.baseRotation.getOrElse(0) { 0f }
            val bqy = node.baseRotation.getOrElse(1) { 0f }
            val bqz = node.baseRotation.getOrElse(2) { 0f }
            val bqw = node.baseRotation.getOrElse(3) { 1f }
            val sqx = slots.rotation[i * 4]
            val sqy = slots.rotation[i * 4 + 1]
            val sqz = slots.rotation[i * 4 + 2]
            val sqw = slots.rotation[i * 4 + 3]

            val qx = bqw * sqx + bqx * sqw + bqy * sqz - bqz * sqy
            val qy = bqw * sqy - bqx * sqz + bqy * sqw + bqz * sqx
            val qz = bqw * sqz + bqx * sqy - bqy * sqx + bqz * sqw
            val qw = bqw * sqw - bqx * sqx - bqy * sqy - bqz * sqz

            // Compose the per-anchor orientation (q_anchor * q_node): the attachment point's frame
            // orients the node, and the node's own transform.rotation/animated rotation is applied
            // inside that frame.
            var rqx = qx
            var rqy = qy
            var rqz = qz
            var rqw = qw
            if (anchorOrientation != null) {
                val ax = anchorOrientation.getOrElse(0) { 0f }
                val ay = anchorOrientation.getOrElse(1) { 0f }
                val az = anchorOrientation.getOrElse(2) { 0f }
                val aw = anchorOrientation.getOrElse(3) { 1f }
                rqx = aw * qx + ax * qw + ay * qz - az * qy
                rqy = aw * qy - ax * qz + ay * qw + az * qx
                rqz = aw * qz + ax * qy - ay * qx + az * qw
                rqw = aw * qw - ax * qx - ay * qy - az * qz
            }

            quaternionToMatrix(rqx, rqy, rqz, rqw, localMatrix)

            // Scale columns (stretch modes fold their aspect correction into X/Y here)
            val effSx = sx * stretchScaleX
            val effSy = sy * stretchScaleY
            localMatrix[0] *= effSx; localMatrix[1] *= effSx; localMatrix[2] *= effSx
            localMatrix[4] *= effSy; localMatrix[5] *= effSy; localMatrix[6] *= effSy
            localMatrix[8] *= sz; localMatrix[9] *= sz; localMatrix[10] *= sz

            // Translate (applying spritePivot offset in scaled local axes when pivot != [0.5, 0.5])
            if (node.type == "sprite" && node.spritePivot.size >= 2) {
                val pivDx = 0.5f - node.spritePivot[0]
                val pivDy = 0.5f - node.spritePivot[1]
                localMatrix[12] = px + localMatrix[0] * pivDx + localMatrix[4] * pivDy
                localMatrix[13] = py + localMatrix[1] * pivDx + localMatrix[5] * pivDy
                localMatrix[14] = pz + localMatrix[2] * pivDx + localMatrix[6] * pivDy
            } else {
                localMatrix[12] = px
                localMatrix[13] = py
                localMatrix[14] = pz
            }
            localMatrix[15] = 1f

            val offset = i * 16

            if (node.parentIndex >= 0 && node.parentIndex < i) {
                // Child node: multiply parent * local
                val parentOffset = node.parentIndex * 16
                Matrix.multiplyMM(worldMatrices, offset, worldMatrices, parentOffset, localMatrix, 0)
            } else if (node.alignToCamera != CompiledNode.ALIGN_OFF) {
                // Phase 1 "Align to Camera": billboard the root node instead of applying the head
                // rotation. The anchor translation still follows the head; only orientation changes.
                applyBillboard(node.alignToCamera, pose, localMatrix, px, py, pz, worldMatrices, offset)
            } else {
                // Root node: apply rotationFollow and camera pose M.
                // Values are validated against CompiledNode.ALLOWED_ROTATION_FOLLOW_VALUES by
                // PackageValidator/Compiler; the `else` arm is a defensive default for
                // programmatically constructed nodes and behaves exactly like "full".
                when (node.rotationFollow) {
                    CompiledNode.ROTATION_FOLLOW_FULL -> {
                        // Apply full head pose matrix M
                        Matrix.multiplyMM(worldMatrices, offset, pose, 0, localMatrix, 0)
                    }
                    CompiledNode.ROTATION_FOLLOW_ROLL -> {
                        // Only in-plane roll: create Z rotation matrix
                        val rollRad = Math.toRadians(faceState.rollDeg.toDouble()).toFloat()
                        val s = sin(rollRad); val c = cos(rollRad)
                        Matrix.setIdentityM(tempMat, 0)
                        tempMat[0] = c; tempMat[1] = s
                        tempMat[4] = -s; tempMat[5] = c
                        tempMat[12] = pose[12]; tempMat[13] = pose[13]; tempMat[14] = pose[14]
                        Matrix.multiplyMM(worldMatrices, offset, tempMat, 0, localMatrix, 0)
                    }
                    CompiledNode.ROTATION_FOLLOW_NONE -> {
                        // Fixed screen orientation at face position
                        Matrix.setIdentityM(tempMat, 0)
                        tempMat[12] = pose[12]; tempMat[13] = pose[13]; tempMat[14] = pose[14]
                        Matrix.multiplyMM(worldMatrices, offset, tempMat, 0, localMatrix, 0)
                    }
                    else -> {
                        Matrix.multiplyMM(worldMatrices, offset, pose, 0, localMatrix, 0)
                    }
                }
            }
        }
    }

    /**
     * Resolves a sprite's intrinsic texture dimensions from the compiled assets (header-read at
     * compile time), or `null` when unknown. Uses the same asset resolution order as
     * [com.example.engine.render.RenderGraph]: the node's own `asset`, else the material's `map`.
     */
    private fun resolveSpriteTextureSize(node: CompiledNode, effect: CompiledEffect): IntArray? {
        val assetId = node.spriteAssetId
            ?: node.materialId?.let { effect.materials[it]?.mapAssetId }
            ?: return null
        val asset = effect.assets[assetId] ?: return null
        if (asset.width <= 0 || asset.height <= 0) return null
        spriteTexSizeScratch[0] = asset.width
        spriteTexSizeScratch[1] = asset.height
        return spriteTexSizeScratch
    }

    /**
     * Phase 1 billboard composition for a root node.
     *
     * The node's pivot-adjusted local translation is kept as the *pivot offset* relative to the
     * anchor, then rotated by the billboard basis. The output translation is
     * `M * anchorPosition + B * pivotOffset`, not `poseTranslation + anchorPosition`: the anchor is
     * face-local and must be mapped through the head pose so it keeps tracking the face as the head
     * yaws, pitches and rolls. Adding only the pose translation would make the sticker slide off its
     * anchor at oblique angles — the acceptance criterion is stability at ±40° yaw and full roll.
     *
     * - [CompiledNode.ALIGN_FULL]: identity basis — the quad stays screen-facing (spherical
     *   billboard).
     * - [CompiledNode.ALIGN_Y_AXIS]: rotation about the camera-space Y axis by the head's yaw,
     *   taken from the pose matrix's forward (+Z) column. `atan2(x, z)` is finite for every pose,
     *   including pitch ±90° where the forward vector is vertical — no Euler reconstruction, so no
     *   gimbal lock.
     */
    private fun applyBillboard(
        mode: String,
        pose: FloatArray,
        local: FloatArray,
        baseX: Float,
        baseY: Float,
        baseZ: Float,
        out: FloatArray,
        outOffset: Int
    ) {
        // Keep the pivot offset (local translation minus the anchor position) in the local frame.
        System.arraycopy(local, 0, billboardLocalMat, 0, 16)
        billboardLocalMat[12] = local[12] - baseX
        billboardLocalMat[13] = local[13] - baseY
        billboardLocalMat[14] = local[14] - baseZ

        Matrix.setIdentityM(billboardMat, 0)
        if (mode == CompiledNode.ALIGN_Y_AXIS) {
            // Head forward in camera space is the pose matrix's +Z column (elements 8..10).
            val yaw = atan2(pose[8], pose[10])
            val c = cos(yaw)
            val s = sin(yaw)
            // Rotation about +Y (column-major): col0 = (c, 0, -s), col2 = (s, 0, c).
            billboardMat[0] = c
            billboardMat[2] = -s
            billboardMat[8] = s
            billboardMat[10] = c
        }

        Matrix.multiplyMM(out, outOffset, billboardMat, 0, billboardLocalMat, 0)
        // `out` now holds B * pivotOffset in its translation. The pivot point itself must sit on
        // the anchor, so add that offset to the anchor's camera-space position rather than replacing
        // it (replacing would drop a non-centre pivot).
        val pivotOffsetX = out[outOffset + 12]
        val pivotOffsetY = out[outOffset + 13]
        val pivotOffsetZ = out[outOffset + 14]
        // Anchor in camera space: M * [baseX, baseY, baseZ, 1]. `baseX/Y/Z` are face-local metres
        // (already FW-scaled and X-sign converted), so the head rotation must be applied.
        out[outOffset + 12] = pose[0] * baseX + pose[4] * baseY + pose[8] * baseZ + pose[12] + pivotOffsetX
        out[outOffset + 13] = pose[1] * baseX + pose[5] * baseY + pose[9] * baseZ + pose[13] + pivotOffsetY
        out[outOffset + 14] = pose[2] * baseX + pose[6] * baseY + pose[10] * baseZ + pose[14] + pivotOffsetZ
        out[outOffset + 15] = 1f
    }

    companion object {
        /**
         * How many nodes this evaluator can produce visibility and world matrices for.
         *
         * This is the **single** scene-node capacity in the engine. `PackageValidator.MAX_NODES`
         * (what a package may declare and what validation rejects) and `RenderGraph.MAX_SCENE_NODES`
         * (what the renderer may iterate) both reference this value, because a second, larger number
         * anywhere makes the renderer read evaluator slots that were never written — an
         * `ArrayIndexOutOfBoundsException` on the GL thread, not a graceful truncation.
         */
        const val DEFAULT_CAPACITY = 64
    }

    private fun quaternionToMatrix(qx: Float, qy: Float, qz: Float, qw: Float, out: FloatArray) {
        val xx = qx * qx; val yy = qy * qy; val zz = qz * qz
        val xy = qx * qy; val xz = qx * qz; val yz = qy * qz
        val wx = qw * qx; val wy = qw * qy; val wz = qw * qz

        out[0] = 1f - 2f * (yy + zz)
        out[1] = 2f * (xy + wz)
        out[2] = 2f * (xz - wy)
        out[3] = 0f

        out[4] = 2f * (xy - wz)
        out[5] = 1f - 2f * (xx + zz)
        out[6] = 2f * (yz + wx)
        out[7] = 0f

        out[8] = 2f * (xz + wy)
        out[9] = 2f * (yz - wx)
        out[10] = 1f - 2f * (xx + yy)
        out[11] = 0f

        out[12] = 0f; out[13] = 0f; out[14] = 0f; out[15] = 1f
    }
}
