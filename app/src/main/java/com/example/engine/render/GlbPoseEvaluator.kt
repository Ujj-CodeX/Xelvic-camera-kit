package com.example.engine.render

import android.opengl.Matrix
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.JointBinding
import kotlin.math.acos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Category 10 W2 (P-W2.3): shared glTF node-pose evaluation used by the GL renderer and the CPU
 * photo fallback, so both paths run the exact same evaluation order:
 *
 * 1. reset every node TRS to base;
 * 2. apply active animation clips in clip order (LINEAR / SLERP);
 * 3. apply expression-driven joint bindings (`JointBindingApplier`, per-render signal slots);
 * 4. evaluate local matrices (matrix-authored nodes keep their base matrix) and world /
 *    root-relative matrices.
 *
 * Category 10 W2 (P-W2.5): the GL renderer passes a per-face/per-node [GlbPoseState], so two
 * faces (or two nodes) sharing one cached [GlbLoader.GlbModel] never overwrite each other's pose.
 * The legacy overload without a state writes into the model's `GlbNode` fields and is used by the
 * CPU fallback (which loads its own model instance per draw) and by existing tests.
 */
object GlbPoseEvaluator {

    /**
     * Category 10 W2 (P-W2.5): evaluates the pose for one face/node into [state]. Returns the
     * number of joint bindings whose joint could not be resolved (fail-closed: skipped).
     */
    fun evaluatePose(
        model: GlbLoader.GlbModel,
        node: com.example.engine.scene.CompiledNode,
        rootWorldMatrix: FloatArray,
        clips: List<BehaviorRunner.CompiledClip>,
        signalSlots: FloatArray?,
        state: GlbPoseState
    ): Int {
        val nodeCount = model.nodes.size
        // 1. Reset node transforms to base
        for (i in 0 until nodeCount) {
            val base = model.nodes[i]
            System.arraycopy(base.baseTranslation, 0, state.currentTranslation, i * 3, 3)
            System.arraycopy(base.baseRotation, 0, state.currentRotation, i * 4, 4)
            System.arraycopy(base.baseScale, 0, state.currentScale, i * 3, 3)
        }

        // 2. Apply active animation clips with weighted blending (Category 10 W2 P-W2.4):
        //    translation/scale accumulate weighted and divide by total weight; rotations blend as
        //    a normalized weighted quaternion sum. A single clip at weight 1 is exact.
        java.util.Arrays.fill(state.accTranslation, 0, nodeCount * 3, 0f)
        java.util.Arrays.fill(state.accRotation, 0, nodeCount * 4, 0f)
        java.util.Arrays.fill(state.accScale, 0, nodeCount * 3, 0f)
        java.util.Arrays.fill(state.accWeight, 0, nodeCount * 3, 0f)
        val sampled = FloatArray(4)
        for (clip in clips) {
            val anim = model.animations.find { it.name == clip.animationName || it.name == clip.id } ?: continue
            if (anim.durationSec > 0.01f) {
                clip.durationSec = anim.durationSec
            }
            if (!clip.isPlaying) continue
            val weight = clip.weight.coerceIn(0f, 1f)
            if (weight <= 0f) continue
            val time = clip.currentTimeSec
            for (channel in anim.channels) {
                val target = channel.targetNodeIndex
                if (target !in 0 until nodeCount) continue
                if (!sampleChannelTo(channel, time, sampled)) continue
                val tOff = target * 3
                val rOff = target * 4
                val wOff = target * 3
                when (channel.targetPath) {
                    "translation" -> {
                        state.accTranslation[tOff] += sampled[0] * weight
                        state.accTranslation[tOff + 1] += sampled[1] * weight
                        state.accTranslation[tOff + 2] += sampled[2] * weight
                        state.accWeight[wOff] += weight
                    }
                    "scale" -> {
                        state.accScale[tOff] += sampled[0] * weight
                        state.accScale[tOff + 1] += sampled[1] * weight
                        state.accScale[tOff + 2] += sampled[2] * weight
                        state.accWeight[wOff + 2] += weight
                    }
                    "rotation" -> {
                        // Hemisphere-align with the accumulated rotation so opposite-sign
                        // quaternions do not cancel.
                        var sign = 1f
                        val aw = state.accWeight[wOff + 1]
                        if (aw > 0f) {
                            val dot = state.accRotation[rOff] * sampled[0] + state.accRotation[rOff + 1] * sampled[1] +
                                state.accRotation[rOff + 2] * sampled[2] + state.accRotation[rOff + 3] * sampled[3]
                            if (dot < 0f) sign = -1f
                        }
                        state.accRotation[rOff] += sampled[0] * weight * sign
                        state.accRotation[rOff + 1] += sampled[1] * weight * sign
                        state.accRotation[rOff + 2] += sampled[2] * weight * sign
                        state.accRotation[rOff + 3] += sampled[3] * weight * sign
                        state.accWeight[wOff + 1] += weight
                    }
                }
            }
        }
        for (i in 0 until nodeCount) {
            val tOff = i * 3
            val rOff = i * 4
            val wOff = i * 3
            val wt = state.accWeight[wOff]
            if (wt > 0f) {
                state.currentTranslation[tOff] = state.accTranslation[tOff] / wt
                state.currentTranslation[tOff + 1] = state.accTranslation[tOff + 1] / wt
                state.currentTranslation[tOff + 2] = state.accTranslation[tOff + 2] / wt
            }
            val ws = state.accWeight[wOff + 2]
            if (ws > 0f) {
                state.currentScale[tOff] = (state.accScale[tOff] / ws).coerceAtLeast(0.001f)
                state.currentScale[tOff + 1] = (state.accScale[tOff + 1] / ws).coerceAtLeast(0.001f)
                state.currentScale[tOff + 2] = (state.accScale[tOff + 2] / ws).coerceAtLeast(0.001f)
            }
            val wr = state.accWeight[wOff + 1]
            if (wr > 0f) {
                val x = state.accRotation[rOff]; val y = state.accRotation[rOff + 1]
                val z = state.accRotation[rOff + 2]; val w = state.accRotation[rOff + 3]
                val len = sqrt(x * x + y * y + z * z + w * w)
                if (len > 1e-6f) {
                    state.currentRotation[rOff] = x / len
                    state.currentRotation[rOff + 1] = y / len
                    state.currentRotation[rOff + 2] = z / len
                    state.currentRotation[rOff + 3] = w / len
                }
            }
        }

        // 3. Expression-driven joint bindings apply after clip sampling and before local-matrix
        // evaluation; state lives in the per-face signal slots and this per-face pose state.
        val unresolvedBindings = if (node.jointBindings.isNotEmpty()) {
            JointBindingApplier.applyToState(model, node.jointBindings, signalSlots, state)
        } else {
            0
        }

        // 4. Evaluate local matrices and combine with parent or root worldMatrix
        for (i in 0 until nodeCount) {
            val glbNode = model.nodes[i]
            computeLocalMatrix(glbNode, state, i)
            val pIdx = glbNode.parentIndex
            if (pIdx in 0 until nodeCount) {
                Matrix.multiplyMM(
                    state.worldMatrix, i * 16,
                    state.worldMatrix, pIdx * 16,
                    state.localMatrix, i * 16
                )
                Matrix.multiplyMM(
                    state.rootRelativeMatrix, i * 16,
                    state.rootRelativeMatrix, pIdx * 16,
                    state.localMatrix, i * 16
                )
            } else {
                Matrix.multiplyMM(
                    state.worldMatrix, i * 16,
                    rootWorldMatrix, 0,
                    state.localMatrix, i * 16
                )
                System.arraycopy(state.localMatrix, i * 16, state.rootRelativeMatrix, i * 16, 16)
            }
        }
        return unresolvedBindings
    }

    /**
     * Legacy overload: evaluates into the model's `GlbNode` fields (CPU fallback and tests).
     */
    fun evaluatePose(
        model: GlbLoader.GlbModel,
        node: com.example.engine.scene.CompiledNode,
        rootWorldMatrix: FloatArray,
        clips: List<BehaviorRunner.CompiledClip>,
        signalSlots: FloatArray?
    ): Int {
        // 1. Reset node transforms to base
        for (glbNode in model.nodes) {
            System.arraycopy(glbNode.baseTranslation, 0, glbNode.currentTranslation, 0, 3)
            System.arraycopy(glbNode.baseRotation, 0, glbNode.currentRotation, 0, 4)
            System.arraycopy(glbNode.baseScale, 0, glbNode.currentScale, 0, 3)
        }

        // 2. Apply active animation clips with the same weighted blending as the state path.
        val nodeCount = model.nodes.size
        val accT = FloatArray(nodeCount * 3)
        val accR = FloatArray(nodeCount * 4)
        val accS = FloatArray(nodeCount * 3)
        val accW = FloatArray(nodeCount * 3)
        val sampled = FloatArray(4)
        for (clip in clips) {
            val anim = model.animations.find { it.name == clip.animationName || it.name == clip.id } ?: continue
            if (anim.durationSec > 0.01f) {
                clip.durationSec = anim.durationSec
            }
            if (!clip.isPlaying) continue
            val weight = clip.weight.coerceIn(0f, 1f)
            if (weight <= 0f) continue
            val time = clip.currentTimeSec
            for (channel in anim.channels) {
                val target = channel.targetNodeIndex
                if (target !in 0 until nodeCount) continue
                if (!sampleChannelTo(channel, time, sampled)) continue
                val tOff = target * 3
                val rOff = target * 4
                val wOff = target * 3
                when (channel.targetPath) {
                    "translation" -> {
                        accT[tOff] += sampled[0] * weight
                        accT[tOff + 1] += sampled[1] * weight
                        accT[tOff + 2] += sampled[2] * weight
                        accW[wOff] += weight
                    }
                    "scale" -> {
                        accS[tOff] += sampled[0] * weight
                        accS[tOff + 1] += sampled[1] * weight
                        accS[tOff + 2] += sampled[2] * weight
                        accW[wOff + 2] += weight
                    }
                    "rotation" -> {
                        var sign = 1f
                        val aw = accW[wOff + 1]
                        if (aw > 0f) {
                            val dot = accR[rOff] * sampled[0] + accR[rOff + 1] * sampled[1] +
                                accR[rOff + 2] * sampled[2] + accR[rOff + 3] * sampled[3]
                            if (dot < 0f) sign = -1f
                        }
                        accR[rOff] += sampled[0] * weight * sign
                        accR[rOff + 1] += sampled[1] * weight * sign
                        accR[rOff + 2] += sampled[2] * weight * sign
                        accR[rOff + 3] += sampled[3] * weight * sign
                        accW[wOff + 1] += weight
                    }
                }
            }
        }
        for (i in 0 until nodeCount) {
            val glbNode = model.nodes[i]
            val tOff = i * 3
            val rOff = i * 4
            val wOff = i * 3
            val wt = accW[wOff]
            if (wt > 0f) {
                glbNode.currentTranslation[0] = accT[tOff] / wt
                glbNode.currentTranslation[1] = accT[tOff + 1] / wt
                glbNode.currentTranslation[2] = accT[tOff + 2] / wt
            }
            val ws = accW[wOff + 2]
            if (ws > 0f) {
                glbNode.currentScale[0] = (accS[tOff] / ws).coerceAtLeast(0.001f)
                glbNode.currentScale[1] = (accS[tOff + 1] / ws).coerceAtLeast(0.001f)
                glbNode.currentScale[2] = (accS[tOff + 2] / ws).coerceAtLeast(0.001f)
            }
            val wr = accW[wOff + 1]
            if (wr > 0f) {
                val x = accR[rOff]; val y = accR[rOff + 1]; val z = accR[rOff + 2]; val w = accR[rOff + 3]
                val len = sqrt(x * x + y * y + z * z + w * w)
                if (len > 1e-6f) {
                    glbNode.currentRotation[0] = x / len
                    glbNode.currentRotation[1] = y / len
                    glbNode.currentRotation[2] = z / len
                    glbNode.currentRotation[3] = w / len
                }
            }
        }

        // 3. Expression-driven joint bindings apply after clip sampling and before local-matrix
        // evaluation; state lives in the per-render signal slots, never on the shared GlbNode.
        val unresolvedBindings = if (node.jointBindings.isNotEmpty()) {
            JointBindingApplier.applyToCurrent(model, node.jointBindings, signalSlots)
        } else {
            0
        }

        // 4. Evaluate local matrices and combine with parent or root worldMatrix
        for (glbNode in model.nodes) {
            computeNodeLocalMatrix(glbNode)
            val pIdx = glbNode.parentIndex
            if (pIdx in model.nodes.indices) {
                val parentMat = model.nodes[pIdx].worldMatrix
                Matrix.multiplyMM(glbNode.worldMatrix, 0, parentMat, 0, glbNode.localMatrix, 0)
                Matrix.multiplyMM(
                    glbNode.rootRelativeMatrix, 0,
                    model.nodes[pIdx].rootRelativeMatrix, 0,
                    glbNode.localMatrix, 0
                )
            } else {
                Matrix.multiplyMM(glbNode.worldMatrix, 0, rootWorldMatrix, 0, glbNode.localMatrix, 0)
                System.arraycopy(glbNode.localMatrix, 0, glbNode.rootRelativeMatrix, 0, 16)
            }
        }
        return unresolvedBindings
    }

    /** Samples one channel at [time] into `out[0..3]` (translation/scale use 0..2). */
    private fun sampleChannelTo(channel: GlbLoader.AnimationChannel, time: Float, out: FloatArray): Boolean {
        val times = channel.timestamps
        val vals = channel.keyframeValues
        if (times.isEmpty() || vals.isEmpty()) return false
        val compSize = if (channel.targetPath == "rotation") 4 else 3
        fun keyframe(idx: Int) {
            val off = idx * compSize
            for (c in 0 until compSize) out[c] = vals[off + c]
            if (channel.targetPath == "scale") {
                for (c in 0 until 3) out[c] = out[c].coerceAtLeast(0.001f)
            }
        }
        if (time <= times[0]) { keyframe(0); return true }
        if (time >= times[times.size - 1]) { keyframe(times.size - 1); return true }
        var k = 0
        while (k < times.size - 1 && times[k + 1] < time) k++
        val t0 = times[k]; val t1 = times[k + 1]
        val factor = if (t1 > t0) ((time - t0) / (t1 - t0)).coerceIn(0f, 1f) else 0f
        val idx0 = k * compSize; val idx1 = (k + 1) * compSize
        if (channel.targetPath == "rotation") {
            slerp(vals, idx0, vals, idx1, factor, out)
        } else {
            for (c in 0 until 3) out[c] = vals[idx0 + c] + (vals[idx1 + c] - vals[idx0 + c]) * factor
            if (channel.targetPath == "scale") {
                for (c in 0 until 3) out[c] = out[c].coerceAtLeast(0.001f)
            }
        }
        return true
    }

    private fun slerp(q0: FloatArray, off0: Int, q1: FloatArray, off1: Int, t: Float, out: FloatArray) {
        var cosHalfTheta = q0[off0] * q1[off1] + q0[off0 + 1] * q1[off1 + 1] + q0[off0 + 2] * q1[off1 + 2] + q0[off0 + 3] * q1[off1 + 3]
        var sign = 1.0f
        if (cosHalfTheta < 0f) {
            cosHalfTheta = -cosHalfTheta
            sign = -1.0f
        }
        if (cosHalfTheta >= 1.0f - 1e-5f) {
            out[0] = q0[off0] + (q1[off1] * sign - q0[off0]) * t
            out[1] = q0[off0 + 1] + (q1[off1 + 1] * sign - q0[off0 + 1]) * t
            out[2] = q0[off0 + 2] + (q1[off1 + 2] * sign - q0[off0 + 2]) * t
            out[3] = q0[off0 + 3] + (q1[off1 + 3] * sign - q0[off0 + 3]) * t
        } else {
            val halfTheta = acos(cosHalfTheta.coerceIn(-1f, 1f))
            val sinHalfTheta = sqrt(1.0f - cosHalfTheta * cosHalfTheta)
            val ratioA = sin((1f - t) * halfTheta) / sinHalfTheta
            val ratioB = sin(t * halfTheta) / sinHalfTheta * sign
            out[0] = q0[off0] * ratioA + q1[off1] * ratioB
            out[1] = q0[off0 + 1] * ratioA + q1[off1 + 1] * ratioB
            out[2] = q0[off0 + 2] * ratioA + q1[off1 + 2] * ratioB
            out[3] = q0[off0 + 3] * ratioA + q1[off1 + 3] * ratioB
        }
        val len = sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2] + out[3] * out[3])
        if (len > 1e-6f) {
            out[0] /= len; out[1] /= len; out[2] /= len; out[3] /= len
        }
    }

    private fun computeLocalMatrix(node: GlbLoader.GlbNode, state: GlbPoseState, nodeIndex: Int) {
        val m = state.localMatrix
        val mOff = nodeIndex * 16
        node.baseMatrix?.let {
            System.arraycopy(it, 0, m, mOff, 16)
            return
        }
        val tOff = nodeIndex * 3
        val rOff = nodeIndex * 4
        val qx = state.currentRotation[rOff]; val qy = state.currentRotation[rOff + 1]
        val qz = state.currentRotation[rOff + 2]; val qw = state.currentRotation[rOff + 3]
        val sx = state.currentScale[tOff].coerceAtLeast(0.001f)
        val sy = state.currentScale[tOff + 1].coerceAtLeast(0.001f)
        val sz = state.currentScale[tOff + 2].coerceAtLeast(0.001f)
        val xx = qx * qx; val yy = qy * qy; val zz = qz * qz
        val xy = qx * qy; val xz = qx * qz; val yz = qy * qz
        val wx = qw * qx; val wy = qw * qy; val wz = qw * qz
        m[mOff] = (1f - 2f * (yy + zz)) * sx; m[mOff + 1] = (2f * (xy + wz)) * sx; m[mOff + 2] = (2f * (xz - wy)) * sx; m[mOff + 3] = 0f
        m[mOff + 4] = (2f * (xy - wz)) * sy; m[mOff + 5] = (1f - 2f * (xx + zz)) * sy; m[mOff + 6] = (2f * (yz + wx)) * sy; m[mOff + 7] = 0f
        m[mOff + 8] = (2f * (xz + wy)) * sz; m[mOff + 9] = (2f * (yz - wx)) * sz; m[mOff + 10] = (1f - 2f * (xx + yy)) * sz; m[mOff + 11] = 0f
        m[mOff + 12] = state.currentTranslation[tOff]
        m[mOff + 13] = state.currentTranslation[tOff + 1]
        m[mOff + 14] = state.currentTranslation[tOff + 2]
        m[mOff + 15] = 1f
    }

    private fun computeNodeLocalMatrix(node: GlbLoader.GlbNode) {
        // Phase 5: matrix-authored nodes use their 16-float matrix directly (TRS animation on a
        // matrix-authored node is not applied; glTF forbids authoring both forms).
        node.baseMatrix?.let {
            System.arraycopy(it, 0, node.localMatrix, 0, 16)
            return
        }
        val t = node.currentTranslation
        val q = node.currentRotation
        val s = node.currentScale
        val m = node.localMatrix

        val qx = q[0]; val qy = q[1]; val qz = q[2]; val qw = q[3]
        val sx = s[0].coerceAtLeast(0.001f)
        val sy = s[1].coerceAtLeast(0.001f)
        val sz = s[2].coerceAtLeast(0.001f)

        val xx = qx * qx; val yy = qy * qy; val zz = qz * qz
        val xy = qx * qy; val xz = qx * qz; val yz = qy * qz
        val wx = qw * qx; val wy = qw * qy; val wz = qw * qz

        m[0] = (1f - 2f * (yy + zz)) * sx
        m[1] = (2f * (xy + wz)) * sx
        m[2] = (2f * (xz - wy)) * sx
        m[3] = 0f

        m[4] = (2f * (xy - wz)) * sy
        m[5] = (1f - 2f * (xx + zz)) * sy
        m[6] = (2f * (yz + wx)) * sy
        m[7] = 0f

        m[8] = (2f * (xz + wy)) * sz
        m[9] = (2f * (yz - wx)) * sz
        m[10] = (1f - 2f * (xx + yy)) * sz
        m[11] = 0f

        m[12] = t[0]
        m[13] = t[1]
        m[14] = t[2]
        m[15] = 1f
    }
}
