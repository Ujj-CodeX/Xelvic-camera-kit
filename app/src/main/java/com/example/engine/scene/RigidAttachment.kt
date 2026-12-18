package com.example.engine.scene

import org.json.JSONObject

/**
 * BUG-04: opt-in rigid-attachment damping for 3D accessories and rigid 2D sprites.
 *
 * A `model` or `sprite` root node that declares an `attachment` object asks [SceneEvaluator] to
 * damp its world translation and rotation with a frame-rate-independent exponential filter. Scale
 * is never damped, so a fading or scaling attachment cannot "breathe". Damping is adaptive: the
 * time constant relaxes from `positionDampingMs`/`rotationDampingMs` towards `minDampingMs` as the
 * estimated target speed rises, so stationary landmark jitter is suppressed while rapid head motion
 * incurs only a bounded lag.
 *
 * BUG-04: target speed is estimated from the **target pose's own motion** (successive target
 * translation quaternion deltas, passed through a short signed-vector EMA), never from the
 * filter's output error. Alternating stationary jitter cancels in the signed EMA and keeps the
 * full damping time constant (strong jitter suppression); sustained motion survives the EMA and
 * relaxes the time constant so following lag stays small instead of accumulating on top of the
 * pose filter.
 *
 * Nodes without an `attachment` object are untouched, and deforming `faceMesh` nodes can never
 * declare one, so existing packages and expression tracking are unchanged.
 */
data class RigidAttachment(
    val positionDampingMs: Float = DEFAULT_POSITION_DAMPING_MS,
    val rotationDampingMs: Float = DEFAULT_ROTATION_DAMPING_MS,
    val minDampingMs: Float = DEFAULT_MIN_DAMPING_MS,
    val adaptive: Boolean = true
) {
    val enabled: Boolean
        get() = positionDampingMs > 0f || rotationDampingMs > 0f

    companion object {
        const val MODE_RIGID_HEAD_POSE = "rigidHeadPose"
        const val DEFAULT_POSITION_DAMPING_MS = 60f
        const val DEFAULT_ROTATION_DAMPING_MS = 60f
        const val DEFAULT_MIN_DAMPING_MS = 8f
        const val MAX_DAMPING_MS = 250f

        /**
         * Target speeds at which the adaptive time constant reaches `minDampingMs`. Calibrated on
         * the smoothed target velocity (not the filter's lagging error), so these are real-world
         * face speeds: a 0.25 m/s head move or 90 deg/s turn opens the damping fully.
         */
        const val FAST_LINEAR_SPEED_MPS = 0.25f
        const val FAST_ANGULAR_SPEED_DEG_PER_SEC = 90f

        /**
         * Time constant of the signed target-velocity EMA used for adaptation. Long enough that
         * ±jitter alternating every frame cancels out, short enough to react within ~2 frames of
         * sustained motion.
         */
        const val TARGET_VELOCITY_SMOOTHING_MS = 60f

        val ALLOWED_KEYS: Set<String> = linkedSetOf(
            "mode", "positionDampingMs", "rotationDampingMs", "minDampingMs", "adaptive"
        )

        private val ALLOWED_NODE_TYPES = setOf("model", "sprite")

        /** Returns null when valid, or a named error naming the node and field. */
        fun validationError(
            nodeId: String,
            nodeType: String,
            parent: String?,
            obj: JSONObject
        ): String? {
            if (nodeType !in ALLOWED_NODE_TYPES) {
                return "Node '$nodeId' declares attachment but type '$nodeType' is not a rigid model/sprite"
            }
            if (!parent.isNullOrBlank()) {
                return "Node '$nodeId' declares attachment but is a child of '$parent'; " +
                    "attachment damping requires a root node"
            }
            for (key in obj.keys()) {
                if (key !in ALLOWED_KEYS) {
                    return "Node '$nodeId' attachment has unknown field '$key' " +
                        "(allowed: ${ALLOWED_KEYS.joinToString(", ")})"
                }
            }
            val modeRaw = if (obj.has("mode") && !obj.isNull("mode")) obj.opt("mode") else null
            if (modeRaw != null) {
                if (modeRaw !is String) {
                    return "Node '$nodeId' attachment.mode must be a string"
                }
                val mode = modeRaw.trim().lowercase()
                    .replace("_", "").replace("-", "").replace(" ", "")
                if (mode != "rigidheadpose") {
                    return "Node '$nodeId' attachment.mode '$modeRaw' is unsupported " +
                        "(allowed: $MODE_RIGID_HEAD_POSE)"
                }
            }
            val position = dampingField(obj, "positionDampingMs", DEFAULT_POSITION_DAMPING_MS)
                ?: return "Node '$nodeId' attachment.positionDampingMs must be in 0..${MAX_DAMPING_MS.toInt()} ms"
            val rotation = dampingField(obj, "rotationDampingMs", DEFAULT_ROTATION_DAMPING_MS)
                ?: return "Node '$nodeId' attachment.rotationDampingMs must be in 0..${MAX_DAMPING_MS.toInt()} ms"
            val minDamping = dampingField(obj, "minDampingMs", DEFAULT_MIN_DAMPING_MS)
                ?: return "Node '$nodeId' attachment.minDampingMs must be in 0..${MAX_DAMPING_MS.toInt()} ms"
            val adaptiveRaw = if (obj.has("adaptive") && !obj.isNull("adaptive")) obj.opt("adaptive") else null
            if (adaptiveRaw != null && adaptiveRaw !is Boolean) {
                return "Node '$nodeId' attachment.adaptive must be a boolean"
            }
            val maxDamping = maxOf(position, rotation)
            if (maxDamping <= 0f && minDamping > 0f) {
                return "Node '$nodeId' attachment.minDampingMs must be 0 when both damping values are 0"
            }
            if (maxDamping > 0f && minDamping > maxDamping) {
                return "Node '$nodeId' attachment.minDampingMs ($minDamping) must not exceed the largest damping value ($maxDamping)"
            }
            return null
        }

        /** Compiles a validated attachment block; throws [IllegalArgumentException] on any defect. */
        fun parse(nodeId: String, nodeType: String, parent: String?, obj: JSONObject): RigidAttachment {
            validationError(nodeId, nodeType, parent, obj)?.let {
                throw IllegalArgumentException(it)
            }
            return RigidAttachment(
                positionDampingMs = dampingValue(obj, "positionDampingMs", DEFAULT_POSITION_DAMPING_MS),
                rotationDampingMs = dampingValue(obj, "rotationDampingMs", DEFAULT_ROTATION_DAMPING_MS),
                minDampingMs = dampingValue(obj, "minDampingMs", DEFAULT_MIN_DAMPING_MS),
                adaptive = obj.optBoolean("adaptive", true)
            )
        }

        private fun dampingField(obj: JSONObject, key: String, default: Float): Float? {
            if (!obj.has(key) || obj.isNull(key)) return default
            val raw = obj.opt(key)
            if (raw !is Number) return null
            val value = raw.toFloat()
            if (!value.isFinite() || value < 0f || value > MAX_DAMPING_MS) return null
            return value
        }

        private fun dampingValue(obj: JSONObject, key: String, default: Float): Float =
            dampingField(obj, key, default) ?: default
    }
}
