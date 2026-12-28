package com.example.engine.scene

import android.opengl.Matrix
import com.example.engine.governor.TierPolicy
import com.example.engine.render.SpriteRenderer
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * SceneEvaluator computes the 4x4 model-view matrices for all nodes in the scene.
 * Resolves anchors, parent transforms, rotationFollow, and scales by FW.
 * Preallocates memory to guarantee zero frame-loop allocations.
 */
class SceneEvaluator(
    val maxNodes: Int = DEFAULT_CAPACITY,
    /**
     * Optional photo-local resolver override. [com.example.engine.photo.StillPipeline] supplies a
     * dedicated [AnchorResolver] so a still capture on the photo worker never shares the live
     * preview resolver's mutable scratch buffers or telemetry. `null` keeps the historical
     * behaviour (`effect.anchorResolver`).
     */
    private val anchorResolverOverride: AnchorResolver? = null
) {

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

    // BUG-04: per-node opt-in attachment damping state. Indexed by node; only nodes that compile
    // a RigidAttachment ever read or write it. Allocated once for `maxNodes`, never per frame.
    private val dampHasState = BooleanArray(maxNodes)
    private val dampTranslation = FloatArray(maxNodes * 3)
    private val dampRotation = FloatArray(maxNodes * 4)
    private val dampTimestampsNs = LongArray(maxNodes)
    private val dampFaceSlots = IntArray(maxNodes)
    private val dampWasVisible = BooleanArray(maxNodes)
    private var dampHasGlobalTimestamp = false
    private var dampLastTimestampNs = 0L
    private var dampEffectId: String? = null
    private var dampAcquisitionNs: Long = 0L
    private var dampWasTracking = false
    private val dampMatrix = FloatArray(16)
    private val dampTargetT = FloatArray(3)
    private val dampTargetQ = FloatArray(4)
    // BUG-04: per-node target-motion history for the adaptive time constant. Velocity is measured
    // from the target pose itself (never from the filter's output error) and passed through a
    // signed-vector EMA so alternating stationary jitter cancels while sustained motion survives.
    private val dampPrevTargetT = FloatArray(maxNodes * 3)
    private val dampPrevTargetQ = FloatArray(maxNodes * 4)
    private val dampSmoothVelT = FloatArray(maxNodes * 3)
    private val dampSmoothVelRot = FloatArray(maxNodes * 3)

    /**
     * BUG-04: the timestamp of the most recent [evaluate] call, nanoseconds on the same monotonic
     * domain as `FaceState.timestampNs`. When unset or non-advancing, damping uses a fixed 1/60 s
     * step so a headless or paused clock can never change the filter's convergence.
     */
    @Volatile
    var lastEvaluationTimestampNs: Long = 0L
        private set

    /** Clears all attachment damping state (on resume/reacquire, filter switch, or explicit reset). */
    fun resetAttachmentDamping() {
        dampHasState.fill(false)
        dampWasVisible.fill(false)
        dampTimestampsNs.fill(0L)
        dampFaceSlots.fill(-1)
        dampPrevTargetT.fill(0f)
        dampPrevTargetQ.fill(0f)
        dampSmoothVelT.fill(0f)
        dampSmoothVelRot.fill(0f)
        dampHasGlobalTimestamp = false
        dampLastTimestampNs = 0L
        lastEvaluationTimestampNs = 0L
        dampEffectId = null
        dampAcquisitionNs = 0L
        dampWasTracking = false
    }

    fun evaluate(
        effect: CompiledEffect,
        faceState: FaceState,
        slots: PropertySlots,
        /** X5.3: immutable visual snapshot for this evaluation; null falls back to legacy adapter. */
        tierConfig: TierPolicy.EffectiveTierConfig? = null
    ) {
        val nowNs = faceState.timestampNs

        // A different effect is a new scene: any damping state from the previous one is discarded.
        if (dampEffectId != effect.packageId) {
            dampEffectId = effect.packageId
            dampHasState.fill(false)
            dampWasVisible.fill(false)
            dampFaceSlots.fill(-1)
            dampAcquisitionNs = faceState.acquisitionTimeNs
            dampWasTracking = false
        }
        // A new acquisition (face lost -> reacquired) or a drop out of TRACKING clears the filter,
        // so reacquisition snaps to the true pose instead of animating from a stale pre-loss pose.
        val isTracking = faceState.lifecycle == FaceLifecycle.State.TRACKING
        if (faceState.acquisitionTimeNs != dampAcquisitionNs || (dampWasTracking && !isTracking)) {
            dampAcquisitionNs = faceState.acquisitionTimeNs
            dampHasState.fill(false)
            dampWasVisible.fill(false)
        }
        dampWasTracking = isTracking

        // BUG-04: damping advances only by real elapsed time.
        // - No clock (timestamp <= 0): snap (documented headless fallback).
        // - First observed timestamp: snap.
        // - Duplicate timestamp: hold the current damped pose; never invent a 1/60 s step, which
        //   would apply the filter cumulatively once per evaluation for the same sample.
        // - Backward timestamp: a clock discontinuity; snap instead of freezing or inventing time.
        val clockAvailable = nowNs > 0L
        var dtSec = 0f
        var clockRegressed = false
        if (clockAvailable) {
            if (dampHasGlobalTimestamp) {
                val deltaNs = nowNs - dampLastTimestampNs
                when {
                    deltaNs > 0L ->
                        dtSec = (deltaNs.toFloat() / 1_000_000_000f).coerceIn(0f, MAX_DAMP_STEP_SEC)
                    deltaNs < 0L -> clockRegressed = true
                    else -> dtSec = 0f
                }
            }
            dampLastTimestampNs = nowNs
            dampHasGlobalTimestamp = true
            lastEvaluationTimestampNs = nowNs
        }
        val nodes = effect.nodes
        val count = nodes.size.coerceAtMost(maxNodes)
        val fw = faceState.faceWidth.coerceAtLeast(0.01f)
        val pose = faceState.poseMatrix

        // Extract pure head rotation matrix from pose matrix
        headRotationMat[0] = pose[0]; headRotationMat[1] = pose[1]; headRotationMat[2] = pose[2]; headRotationMat[3] = 0f
        headRotationMat[4] = pose[4]; headRotationMat[5] = pose[5]; headRotationMat[6] = pose[6]; headRotationMat[7] = 0f
        headRotationMat[8] = pose[8]; headRotationMat[9] = pose[9]; headRotationMat[10] = pose[10]; headRotationMat[11] = 0f
        headRotationMat[12] = 0f; headRotationMat[13] = 0f; headRotationMat[14] = 0f; headRotationMat[15] = 1f

        val legacyOverride = if (tierConfig == null) TierPolicy.legacyVisualOverride(effect) else null
        val anchorResolver = anchorResolverOverride ?: effect.anchorResolver

        for (i in 0 until count) {
            val node = nodes[i]

            // Check visibility including resolved visual snapshot overrides
            val baseVisInTier = if (tierConfig != null) {
                TierPolicy.isNodeVisibleInTier(i, node.baseVisible, tierConfig)
            } else {
                TierPolicy.isNodeVisibleInTier(i, node.baseVisible, legacyOverride)
            }
            val slotVis = slots.visible[i]
            val isVis = baseVisInTier && (slotVis > 0.5f) && (slots.opacity[i] > 0.001f)
            isNodeVisible[i] = isVis
            if (!isVis) {
                // A hidden damped attachment drops its filter state, so a fade-out/fade-in cannot
                // replay stale motion and a reacquired face snaps to the true pose.
                if (node.attachment != null) {
                    dampHasState[i] = false
                    dampWasVisible[i] = false
                }
                continue
            }

            // 1. Resolve Anchor
            if (node.anchor != null) {
                anchorResolver.resolveAnchor(node.anchor, faceState, anchorPos)
            } else {
                anchorPos[0] = 0f; anchorPos[1] = 0f; anchorPos[2] = 0f
            }
            // Phase 2: an anchor may define an orientation. It is composed outside the node's own
            // rotation (anchor frame -> node local), with no per-frame allocation (the resolver
            // returns the stored quaternion).
            val anchorOrientation =
                if (node.anchor != null) anchorResolver.orientationFor(node.anchor) else null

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

            // BUG-04: opt-in rigid-attachment damping. Applied to the composed world matrix for
            // root nodes that compile an `attachment` block; every other node is untouched.
            val attachment = node.attachment
            if (attachment != null && attachment.enabled && node.parentIndex < 0) {
                applyRigidDamping(
                    nodeIndex = i,
                    offset = offset,
                    attachment = attachment,
                    dtSec = dtSec,
                    faceIndex = faceState.faceIndex,
                    clockAvailable = clockAvailable,
                    clockRegressed = clockRegressed
                )
            }
        }
    }

    /**
     * BUG-04: frame-rate-independent exponential damping of a rigid attachment's world
     * translation and rotation. Scale is never damped (no breathing). The time constant is
     * adaptive: it relaxes from the configured damping towards `minDampingMs` as the target's
     * translation/rotation speed rises, so jitter is suppressed at rest while rapid head motion
     * incurs only a bounded lag. The first frame after visibility/reset/face-index change snaps.
     */
    private fun applyRigidDamping(
        nodeIndex: Int,
        offset: Int,
        attachment: RigidAttachment,
        dtSec: Float,
        faceIndex: Int,
        clockAvailable: Boolean,
        clockRegressed: Boolean
    ) {
        // Target world transform from the just-composed column-major matrix.
        val tx = worldMatrices[offset + 12]
        val ty = worldMatrices[offset + 13]
        val tz = worldMatrices[offset + 14]

        // Column lengths are the target scale; normalise columns into an orthonormal rotation.
        val sx = sqrt(worldMatrices[offset] * worldMatrices[offset] +
            worldMatrices[offset + 1] * worldMatrices[offset + 1] +
            worldMatrices[offset + 2] * worldMatrices[offset + 2]).coerceAtLeast(1e-6f)
        val sy = sqrt(worldMatrices[offset + 4] * worldMatrices[offset + 4] +
            worldMatrices[offset + 5] * worldMatrices[offset + 5] +
            worldMatrices[offset + 6] * worldMatrices[offset + 6]).coerceAtLeast(1e-6f)
        val sz = sqrt(worldMatrices[offset + 8] * worldMatrices[offset + 8] +
            worldMatrices[offset + 9] * worldMatrices[offset + 9] +
            worldMatrices[offset + 10] * worldMatrices[offset + 10]).coerceAtLeast(1e-6f)

        val r00 = worldMatrices[offset] / sx
        val r10 = worldMatrices[offset + 1] / sx
        val r20 = worldMatrices[offset + 2] / sx
        val r01 = worldMatrices[offset + 4] / sy
        val r11 = worldMatrices[offset + 5] / sy
        val r21 = worldMatrices[offset + 6] / sy
        val r02 = worldMatrices[offset + 8] / sz
        val r12 = worldMatrices[offset + 9] / sz
        val r22 = worldMatrices[offset + 10] / sz

        matrixToQuaternion(r00, r10, r20, r01, r11, r21, r02, r12, r22, dampTargetQ)

        val tIdx = nodeIndex * 3
        val qIdx = nodeIndex * 4
        val canSnap = !dampHasState[nodeIndex] ||
            !dampWasVisible[nodeIndex] ||
            dampFaceSlots[nodeIndex] != faceIndex ||
            !clockAvailable ||
            clockRegressed

        if (canSnap) {
            dampTranslation[tIdx] = tx
            dampTranslation[tIdx + 1] = ty
            dampTranslation[tIdx + 2] = tz
            System.arraycopy(dampTargetQ, 0, dampRotation, qIdx, 4)
            dampHasState[nodeIndex] = true
            dampWasVisible[nodeIndex] = true
            dampFaceSlots[nodeIndex] = faceIndex
            dampPrevTargetT[tIdx] = tx
            dampPrevTargetT[tIdx + 1] = ty
            dampPrevTargetT[tIdx + 2] = tz
            System.arraycopy(dampTargetQ, 0, dampPrevTargetQ, qIdx, 4)
            dampSmoothVelT[tIdx] = 0f
            dampSmoothVelT[tIdx + 1] = 0f
            dampSmoothVelT[tIdx + 2] = 0f
            dampSmoothVelRot[tIdx] = 0f
            dampSmoothVelRot[tIdx + 1] = 0f
            dampSmoothVelRot[tIdx + 2] = 0f
            // The composed world matrix already holds the target; no recomposition needed.
            return
        }

        dampWasVisible[nodeIndex] = true
        dampFaceSlots[nodeIndex] = faceIndex

        if (dtSec <= 0f) {
            // Duplicate timestamp: no time has elapsed, so the filter must not advance even though
            // this sample may be evaluated more than once per display frame. Keep the current
            // damped pose (target scale) and restart target-motion history at the current target.
            dampPrevTargetT[tIdx] = tx
            dampPrevTargetT[tIdx + 1] = ty
            dampPrevTargetT[tIdx + 2] = tz
            System.arraycopy(dampTargetQ, 0, dampPrevTargetQ, qIdx, 4)
            dampSmoothVelT[tIdx] = 0f
            dampSmoothVelT[tIdx + 1] = 0f
            dampSmoothVelT[tIdx + 2] = 0f
            dampSmoothVelRot[tIdx] = 0f
            dampSmoothVelRot[tIdx + 1] = 0f
            dampSmoothVelRot[tIdx + 2] = 0f
            composeDampedWorld(offset, tIdx, qIdx, sx, sy, sz)
            return
        }

        // BUG-04: adaptive speed comes from the TARGET's own motion, not from the filter's output
        // error. A signed-vector EMA cancels alternating stationary jitter (so the full damping
        // time constant is preserved) while sustained motion survives it, relaxing the damping
        // quickly and avoiding cumulative lag on top of the pose filter.
        val velocityAlpha = 1f - exp(-dtSec / (RigidAttachment.TARGET_VELOCITY_SMOOTHING_MS / 1000f))
        val invDt = 1f / dtSec
        var linearSpeed = 0f
        var angularSpeedDeg = 0f
        if (attachment.adaptive) {
            val rawVx = (tx - dampPrevTargetT[tIdx]) * invDt
            val rawVy = (ty - dampPrevTargetT[tIdx + 1]) * invDt
            val rawVz = (tz - dampPrevTargetT[tIdx + 2]) * invDt
            dampSmoothVelT[tIdx] += (rawVx - dampSmoothVelT[tIdx]) * velocityAlpha
            dampSmoothVelT[tIdx + 1] += (rawVy - dampSmoothVelT[tIdx + 1]) * velocityAlpha
            dampSmoothVelT[tIdx + 2] += (rawVz - dampSmoothVelT[tIdx + 2]) * velocityAlpha
            linearSpeed = sqrt(
                dampSmoothVelT[tIdx] * dampSmoothVelT[tIdx] +
                    dampSmoothVelT[tIdx + 1] * dampSmoothVelT[tIdx + 1] +
                    dampSmoothVelT[tIdx + 2] * dampSmoothVelT[tIdx + 2]
            )

            // Target rotation delta q_target * conj(q_prevTarget), hemisphere-aligned.
            var px = dampPrevTargetQ[qIdx]
            var py = dampPrevTargetQ[qIdx + 1]
            var pz = dampPrevTargetQ[qIdx + 2]
            var pw = dampPrevTargetQ[qIdx + 3]
            var tqx = dampTargetQ[0]
            var tqy = dampTargetQ[1]
            var tqz = dampTargetQ[2]
            var tqw = dampTargetQ[3]
            if (tqx * px + tqy * py + tqz * pz + tqw * pw < 0f) {
                tqx = -tqx; tqy = -tqy; tqz = -tqz; tqw = -tqw
            }
            val dqw = (tqw * pw + tqx * px + tqy * py + tqz * pz).coerceIn(-1f, 1f)
            val sinHalf = sqrt((1f - dqw * dqw).coerceAtLeast(0f))
            if (sinHalf > 1e-4f) {
                val angle = 2f * acos(dqw)
                val axisScale = angle / (sinHalf * dtSec)
                val rvx = (-tqw * px + tqx * pw - tqy * pz + tqz * py) * axisScale
                val rvy = (-tqw * py + tqx * pz + tqy * pw - tqz * px) * axisScale
                val rvz = (-tqw * pz - tqx * py + tqy * px + tqz * pw) * axisScale
                dampSmoothVelRot[tIdx] += (rvx - dampSmoothVelRot[tIdx]) * velocityAlpha
                dampSmoothVelRot[tIdx + 1] += (rvy - dampSmoothVelRot[tIdx + 1]) * velocityAlpha
                dampSmoothVelRot[tIdx + 2] += (rvz - dampSmoothVelRot[tIdx + 2]) * velocityAlpha
            } else {
                dampSmoothVelRot[tIdx] *= (1f - velocityAlpha)
                dampSmoothVelRot[tIdx + 1] *= (1f - velocityAlpha)
                dampSmoothVelRot[tIdx + 2] *= (1f - velocityAlpha)
            }
            val rotSpeedRad = sqrt(
                dampSmoothVelRot[tIdx] * dampSmoothVelRot[tIdx] +
                    dampSmoothVelRot[tIdx + 1] * dampSmoothVelRot[tIdx + 1] +
                    dampSmoothVelRot[tIdx + 2] * dampSmoothVelRot[tIdx + 2]
            )
            angularSpeedDeg = Math.toDegrees(rotSpeedRad.toDouble()).toFloat()
        }

        // Translation damping.
        if (attachment.positionDampingMs > 0f) {
            val dx = tx - dampTranslation[tIdx]
            val dy = ty - dampTranslation[tIdx + 1]
            val dz = tz - dampTranslation[tIdx + 2]
            val tauMs = adaptiveTauMs(
                attachment.positionDampingMs,
                attachment,
                linearSpeed / RigidAttachment.FAST_LINEAR_SPEED_MPS
            )
            val alphaT = if (tauMs <= 0f) 1f else 1f - exp(-dtSec / (tauMs / 1000f))
            dampTranslation[tIdx] += dx * alphaT
            dampTranslation[tIdx + 1] += dy * alphaT
            dampTranslation[tIdx + 2] += dz * alphaT
        } else {
            dampTranslation[tIdx] = tx
            dampTranslation[tIdx + 1] = ty
            dampTranslation[tIdx + 2] = tz
        }

        // Rotation damping.
        val qx = dampRotation[qIdx]
        val qy = dampRotation[qIdx + 1]
        val qz = dampRotation[qIdx + 2]
        val qw = dampRotation[qIdx + 3]
        if (attachment.rotationDampingMs > 0f) {
            val dot = (qx * dampTargetQ[0] + qy * dampTargetQ[1] + qz * dampTargetQ[2] + qw * dampTargetQ[3])
                .coerceIn(-1f, 1f)
            val tauMs = adaptiveTauMs(
                attachment.rotationDampingMs,
                attachment,
                angularSpeedDeg / RigidAttachment.FAST_ANGULAR_SPEED_DEG_PER_SEC
            )
            val alphaQ = if (tauMs <= 0f) 1f else 1f - exp(-dtSec / (tauMs / 1000f))
            // Target hemisphere must match the current quaternion so slerp takes the short arc.
            val sign = if (dot < 0f) -1f else 1f
            var nx = qx + (dampTargetQ[0] * sign - qx) * alphaQ
            var ny = qy + (dampTargetQ[1] * sign - qy) * alphaQ
            var nz = qz + (dampTargetQ[2] * sign - qz) * alphaQ
            var nw = qw + (dampTargetQ[3] * sign - qw) * alphaQ
            val len = sqrt(nx * nx + ny * ny + nz * nz + nw * nw)
            if (len > 1e-6f) {
                nx /= len; ny /= len; nz /= len; nw /= len
            } else {
                nx = dampTargetQ[0]; ny = dampTargetQ[1]; nz = dampTargetQ[2]; nw = dampTargetQ[3]
            }
            dampRotation[qIdx] = nx
            dampRotation[qIdx + 1] = ny
            dampRotation[qIdx + 2] = nz
            dampRotation[qIdx + 3] = nw
        } else {
            System.arraycopy(dampTargetQ, 0, dampRotation, qIdx, 4)
        }

        dampPrevTargetT[tIdx] = tx
        dampPrevTargetT[tIdx + 1] = ty
        dampPrevTargetT[tIdx + 2] = tz
        System.arraycopy(dampTargetQ, 0, dampPrevTargetQ, qIdx, 4)

        // Recompose the world matrix: damped rotation, exact target scale, damped translation.
        composeDampedWorld(offset, tIdx, qIdx, sx, sy, sz)
    }

    /** Writes the damped rotation/translation with the target's exact scale into [worldMatrices]. */
    private fun composeDampedWorld(
        offset: Int,
        tIdx: Int,
        qIdx: Int,
        sx: Float,
        sy: Float,
        sz: Float
    ) {
        quaternionToMatrix(
            dampRotation[qIdx],
            dampRotation[qIdx + 1],
            dampRotation[qIdx + 2],
            dampRotation[qIdx + 3],
            dampMatrix
        )
        dampMatrix[0] *= sx; dampMatrix[1] *= sx; dampMatrix[2] *= sx
        dampMatrix[4] *= sy; dampMatrix[5] *= sy; dampMatrix[6] *= sy
        dampMatrix[8] *= sz; dampMatrix[9] *= sz; dampMatrix[10] *= sz
        dampMatrix[12] = dampTranslation[tIdx]
        dampMatrix[13] = dampTranslation[tIdx + 1]
        dampMatrix[14] = dampTranslation[tIdx + 2]
        System.arraycopy(dampMatrix, 0, worldMatrices, offset, 16)
    }

    private fun adaptiveTauMs(baseMs: Float, attachment: RigidAttachment, normalizedSpeed: Float): Float {
        if (!attachment.adaptive) return baseMs
        val blend = normalizedSpeed.coerceIn(0f, 1f)
        // Smoothstep keeps the transition gradual so no velocity boundary produces a visible step.
        val s = blend * blend * (3f - 2f * blend)
        return baseMs + (attachment.minDampingMs - baseMs) * s
    }

    private fun matrixToQuaternion(
        r00: Float, r10: Float, r20: Float,
        r01: Float, r11: Float, r21: Float,
        r02: Float, r12: Float, r22: Float,
        out: FloatArray
    ) {
        val trace = r00 + r11 + r22
        var qx: Float
        var qy: Float
        var qz: Float
        var qw: Float
        if (trace > 0f) {
            val s = 0.5f / sqrt(trace + 1.0f)
            qw = 0.25f / s
            qx = (r21 - r12) * s
            qy = (r02 - r20) * s
            qz = (r10 - r01) * s
        } else if (r00 > r11 && r00 > r22) {
            val s = 2.0f * sqrt(1.0f + r00 - r11 - r22)
            qw = (r21 - r12) / s
            qx = 0.25f * s
            qy = (r01 + r10) / s
            qz = (r02 + r20) / s
        } else if (r11 > r22) {
            val s = 2.0f * sqrt(1.0f + r11 - r00 - r22)
            qw = (r02 - r20) / s
            qx = (r01 + r10) / s
            qy = 0.25f * s
            qz = (r12 + r21) / s
        } else {
            val s = 2.0f * sqrt(1.0f + r22 - r00 - r11)
            qw = (r10 - r01) / s
            qx = (r02 + r20) / s
            qy = (r12 + r21) / s
            qz = 0.25f * s
        }
        val len = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
        if (len > 1e-6f) {
            val inv = 1f / len
            out[0] = qx * inv; out[1] = qy * inv; out[2] = qz * inv; out[3] = qw * inv
        } else {
            out[0] = 0f; out[1] = 0f; out[2] = 0f; out[3] = 1f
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

        /** Fallback integration step when no advancing timestamp is available (paused/headless). */
        const val DEFAULT_DAMP_STEP_SEC = 1f / 60f

        /** Upper bound on a single damping integration step (clock stalls / long gaps). */
        const val MAX_DAMP_STEP_SEC = 0.25f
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
