package com.example.engine.render

import com.example.engine.scene.JointBinding
import kotlin.math.cos
import kotlin.math.sin

/**
 * Category 10 W2 (P-W2.2): applies expression-driven glTF joint bindings to a model's joint TRS.
 *
 * Bindings are applied **after** clip sampling and **before** local-matrix evaluation. Each binding
 * reads the per-render signal slot array (per-face runtime), so no binding state is stored on the
 * shared `GlbNode`: the GL path resets node TRS to base at the start of every render, and the CPU
 * path computes from base TRS into a caller-provided matrix without mutating the node.
 *
 * Value semantics: `value = signal * scale + offset`.
 *  - `rotation`: rotate the joint by `angleDeg * value` degrees around [JointBinding.axis]
 *  - `translation`: add `axis * value`
 *  - `scale`: multiply the joint scale by `(1 + value)`
 */
object JointBindingApplier {

    /** Resolves a binding to a glTF node index, or `-1` when the joint name/index is unknown. */
    fun resolveJoint(model: GlbLoader.GlbModel, binding: JointBinding): Int {
        if (binding.jointIndex >= 0 && binding.jointIndex < model.nodes.size) return binding.jointIndex
        if (binding.jointName.isNotEmpty()) {
            for (i in model.nodes.indices) {
                if (model.nodes[i].name == binding.jointName) return i
            }
        }
        return -1
    }

    /**
     * Applies [bindings] to `model.nodes[*].current*` (GL path). Returns the number of bindings
     * whose joint could not be resolved (fail-closed: those bindings are skipped).
     */
    fun applyToCurrent(
        model: GlbLoader.GlbModel,
        bindings: List<JointBinding>,
        signalSlots: FloatArray?
    ): Int {
        var unresolved = 0
        for (binding in bindings) {
            val jointIdx = resolveJoint(model, binding)
            if (jointIdx < 0) {
                unresolved++
                continue
            }
            val node = model.nodes[jointIdx]
            val value = bindingValue(binding, signalSlots)
            applyToTrs(
                property = binding.property,
                value = value,
                axis = binding.axis,
                angleDeg = binding.angleDeg,
                translation = node.currentTranslation,
                rotation = node.currentRotation,
                scale = node.currentScale
            )
        }
        return unresolved
    }

    /**
     * Category 10 W2 (P-W2.5): applies [bindings] to a per-face [GlbPoseState] (no shared GlbNode
     * is mutated). Returns the number of unresolved bindings.
     */
    fun applyToState(
        model: GlbLoader.GlbModel,
        bindings: List<JointBinding>,
        signalSlots: FloatArray?,
        state: GlbPoseState
    ): Int {
        var unresolved = 0
        for (binding in bindings) {
            val jointIdx = resolveJoint(model, binding)
            if (jointIdx < 0) {
                unresolved++
                continue
            }
            val value = bindingValue(binding, signalSlots)
            applyToTrs(
                property = binding.property,
                value = value,
                axis = binding.axis,
                angleDeg = binding.angleDeg,
                translation = state.currentTranslation, translationOffset = jointIdx * 3,
                rotation = state.currentRotation, rotationOffset = jointIdx * 4,
                scale = state.currentScale, scaleOffset = jointIdx * 3
            )
        }
        return unresolved
    }

    /**
     * Builds the joint's local matrix from its base TRS with [bindings] applied, without mutating
     * the shared `GlbNode` (CPU fallback path). Returns the number of unresolved bindings.
     */
    fun computeBoundLocalMatrix(
        model: GlbLoader.GlbModel,
        jointIndex: Int,
        bindings: List<JointBinding>,
        signalSlots: FloatArray?,
        out: FloatArray
    ): Int {
        val node = model.nodes[jointIndex]
        val t = node.baseTranslation.copyOf(3)
        val q = node.baseRotation.copyOf(4)
        val s = node.baseScale.copyOf(3)
        var unresolved = 0
        for (binding in bindings) {
            val target = resolveJoint(model, binding)
            if (target < 0) {
                unresolved++
                continue
            }
            if (target != jointIndex) continue
            applyToTrs(
                property = binding.property,
                value = bindingValue(binding, signalSlots),
                axis = binding.axis,
                angleDeg = binding.angleDeg,
                translation = t,
                rotation = q,
                scale = s
            )
        }
        node.baseMatrix?.let {
            System.arraycopy(it, 0, out, 0, 16)
            return unresolved
        }
        val qx = q[0]; val qy = q[1]; val qz = q[2]; val qw = q[3]
        val sx = s[0].coerceAtLeast(0.001f)
        val sy = s[1].coerceAtLeast(0.001f)
        val sz = s[2].coerceAtLeast(0.001f)
        val xx = qx * qx; val yy = qy * qy; val zz = qz * qz
        val xy = qx * qy; val xz = qx * qz; val yz = qy * qz
        val wx = qw * qx; val wy = qw * qy; val wz = qw * qz
        out[0] = (1f - 2f * (yy + zz)) * sx; out[1] = (2f * (xy + wz)) * sx; out[2] = (2f * (xz - wy)) * sx; out[3] = 0f
        out[4] = (2f * (xy - wz)) * sy; out[5] = (1f - 2f * (xx + zz)) * sy; out[6] = (2f * (yz + wx)) * sy; out[7] = 0f
        out[8] = (2f * (xz + wy)) * sz; out[9] = (2f * (yz - wx)) * sz; out[10] = (1f - 2f * (xx + yy)) * sz; out[11] = 0f
        out[12] = t[0]; out[13] = t[1]; out[14] = t[2]; out[15] = 1f
        return unresolved
    }

    fun bindingValue(binding: JointBinding, signalSlots: FloatArray?): Float {
        val raw = if (signalSlots != null && binding.signalSlot in signalSlots.indices) {
            signalSlots[binding.signalSlot]
        } else {
            0f
        }
        return raw * binding.scale + binding.offset
    }

    private fun applyToTrs(
        property: String,
        value: Float,
        axis: FloatArray,
        angleDeg: Float,
        translation: FloatArray,
        rotation: FloatArray,
        scale: FloatArray,
        translationOffset: Int = 0,
        rotationOffset: Int = 0,
        scaleOffset: Int = 0
    ) {
        if (value == 0f) return
        when (property) {
            "rotation" -> {
                val ax = axis.getOrElse(0) { 0f }
                val ay = axis.getOrElse(1) { 0f }
                val az = axis.getOrElse(2) { 1f }
                val len = kotlin.math.sqrt(ax * ax + ay * ay + az * az)
                if (len <= 1e-6f) return
                val halfRad = Math.toRadians((angleDeg * value * 0.5).toDouble()).toFloat()
                val s = sin(halfRad) / len
                val x0 = ax * s; val y0 = ay * s; val z0 = az * s; val w0 = cos(halfRad)
                val x1 = rotation[rotationOffset]; val y1 = rotation[rotationOffset + 1]
                val z1 = rotation[rotationOffset + 2]; val w1 = rotation[rotationOffset + 3]
                var rx = w0 * x1 + x0 * w1 + y0 * z1 - z0 * y1
                var ry = w0 * y1 - x0 * z1 + y0 * w1 + z0 * x1
                var rz = w0 * z1 + x0 * y1 - y0 * x1 + z0 * w1
                var rw = w0 * w1 - x0 * x1 - y0 * y1 - z0 * z1
                val n = kotlin.math.sqrt(rx * rx + ry * ry + rz * rz + rw * rw)
                if (n > 1e-6f) {
                    rx /= n; ry /= n; rz /= n; rw /= n
                    rotation[rotationOffset] = rx; rotation[rotationOffset + 1] = ry
                    rotation[rotationOffset + 2] = rz; rotation[rotationOffset + 3] = rw
                }
            }
            "translation" -> {
                translation[translationOffset] = translation[translationOffset] + axis.getOrElse(0) { 0f } * value
                translation[translationOffset + 1] = translation[translationOffset + 1] + axis.getOrElse(1) { 0f } * value
                translation[translationOffset + 2] = translation[translationOffset + 2] + axis.getOrElse(2) { 0f } * value
            }
            "scale" -> {
                val f = (1f + value).coerceAtLeast(0.001f)
                scale[scaleOffset] *= f; scale[scaleOffset + 1] *= f; scale[scaleOffset + 2] *= f
            }
        }
    }
}
