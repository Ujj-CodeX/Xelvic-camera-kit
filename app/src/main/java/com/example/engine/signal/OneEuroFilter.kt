package com.example.engine.signal

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 1€ (One-Euro) filter for noisy signals.
 * Smooth when still (low cutoff), responsive when moving (cutoff adapts with speed).
 *
 * ## Independent motion adaptation (F2)
 *
 * The adaptive cutoff is `cutoff = minCutoff + beta * speed + highVelocityBoost(speed)`, where the
 * `speed` of the proportional term is the motion measurement after the optional region noise floor
 * of [deadband] is subtracted.
 *
 * **What changed and why.** The previous implementation derived `speed` from
 * `dx = (x - prevOutput) / dt` — the derivative of the filter's *own previous output*. That is a
 * closed feedback loop: whenever the output lagged the input, the apparent "speed" was non-zero
 * even for a stationary input, so a still face with noisy landmarks kept raising its own cutoff
 * and let more noise through. The `coherentSteps >= 4` gate existed purely to damp that loop.
 *
 * Now `speed` comes from one of two sources, **neither of which reads the filter output**:
 *
 * 1. **Independent motion measurement** — the caller passes [filter]'s `motionSpeedPerSec`,
 *    measured from dense optical flow over the face ROI by `DenseFlowPipeline` and converted to
 *    this channel's units by the caller. This is the primary path and is what the pose filters use.
 * 2. **Fallback: derivative of the RAW input** — only when no measurement is available (flow
 *    disabled, not yet computed, low confidence, or a frame pair was rejected). This is the
 *    textbook Casiez 1€ derivative `dx_raw = (x - x_raw_prev) / dt`, filtered by `dCutoff`. It is
 *    input-derived, never output-derived, so the feedback loop is gone in both modes.
 *
 * **Reassessment of `coherentSteps`.** With the output loop removed, the stationary-noise
 * mitigation that `coherentSteps` provided is no longer needed on the primary path, which is why it
 * is not consulted when an independent measurement is supplied. It is retained **only** in the
 * fallback path, where the raw-input derivative can still be corrupted by landmark jitter; gating
 * the high-velocity boost there avoids boosting on a single noisy sample. The fallback therefore
 * never boosts from a lone outlier, and the primary path never boosts from noise at all.
 *
 * ## Units
 *
 * `motionSpeedPerSec` is in **this filter's signal units per second** (e.g. metres/s for pose
 * translation, quaternion units/s for rotation). The caller owns the conversion; see
 * `SignalPipeline.resolveFlowMotion`. Passing a value in the wrong unit silently mis-tunes the
 * cutoff, so each call site documents its conversion.
 *
 * ## Region noise floor (F4)
 *
 * [deadband] is the region-wise noise threshold of SIGA §7.1(d): a speed in this filter's units per
 * second below which the measurement is treated as that region's own noise rather than motion. It is
 * subtracted from the measured speed (never below zero) before the proportional term `beta * speed`
 * is formed, so a region whose true motion is slow — or whose landmarks are noisy — sits at exactly
 * `minCutoff` until its measurement clears its own floor.
 *
 * The floor deliberately does **not** touch the high-velocity boost, which keeps its own
 * [highSpeedThreshold]. That gate is calibrated on real motion (it is what the Phase-3 fast-motion
 * landmark-tracking tests pin down), and folding a floor into it would silently raise the release
 * threshold of the noisiest region — which is the mobile one — letting moderate speech motion
 * (≈0.1–0.3 units/s) lag behind. The floor removes noise from the adaptation signal; it must not
 * remove motion.
 *
 * `0f` (the default, and what every non-landmark call site uses) is a documented no-op: the filter
 * behaves exactly as before.
 */
class OneEuroFilter @JvmOverloads constructor(
    private var minCutoff: Float = 1.0f,
    private var beta: Float = 0.007f,
    private var dCutoff: Float = 1.0f,
    private var highVelocityBeta: Float = 0.0f,
    private var highSpeedThreshold: Float = 0.28f,
    private var deadband: Float = 0.0f
) {
    companion object {
        /**
         * Sentinel for [filter]'s `motionSpeedPerSec`: "no independent measurement this sample".
         * Any negative value selects the raw-input-derivative fallback.
         */
        const val NO_EXTERNAL_MOTION: Float = -1f

        /** Consecutive same-direction raw steps required before the *fallback* boost is allowed. */
        private const val FALLBACK_COHERENT_STEPS = 4
    }

    /** Previous filtered output. Used **only** as the exponential-smoothing anchor. */
    private var xPrev: Float? = null

    /** Previous raw input, for the fallback derivative. Never the filter output. */
    private var xRawPrev: Float? = null
    private var dxPrev: Float = 0f
    private var tPrev: Long? = null
    private var lastRawDxSign: Int = 0
    private var coherentSteps: Int = 0

    /**
     * Speed measured for the most recent sample in this filter's units per second, **before**
     * [deadband] is subtracted (diagnostic / tests). It is the raw-input derivative or the external
     * measurement exactly as supplied, which is what the F2 no-output-feedback tests assert.
     */
    @Volatile
    var lastAdaptationSpeed: Float = 0f
        private set

    /** Cutoff applied in the most recent sample, in Hz (diagnostic / tests). */
    @Volatile
    var lastCutoffHz: Float = 0f
        private set

    /** True when the most recent sample's adaptation came from an independent measurement. */
    @Volatile
    var lastUsedExternalMotion: Boolean = false
        private set

    fun reset() {
        xPrev = null
        xRawPrev = null
        dxPrev = 0f
        tPrev = null
        lastRawDxSign = 0
        coherentSteps = 0
        lastAdaptationSpeed = 0f
        lastCutoffHz = minCutoff
        lastUsedExternalMotion = false
    }

    /**
     * Filters one sample.
     *
     * @param x raw input value.
     * @param timestampNs monotonic timestamp of the sample.
     * @param motionSpeedPerSec independently measured motion speed in this filter's signal units
     *   per second, or [NO_EXTERNAL_MOTION] when no measurement is available.
     */
    @JvmOverloads
    fun filter(
        x: Float,
        timestampNs: Long,
        motionSpeedPerSec: Float = NO_EXTERNAL_MOTION
    ): Float {
        val prevOutput = xPrev
        val prevRawX = xRawPrev ?: x
        val prevT = tPrev
        if (prevOutput == null || prevT == null) {
            xPrev = x
            xRawPrev = x
            dxPrev = 0f
            tPrev = timestampNs
            lastRawDxSign = 0
            coherentSteps = 0
            lastAdaptationSpeed = 0f
            lastCutoffHz = minCutoff
            lastUsedExternalMotion = false
            return x
        }

        val dt = (timestampNs - prevT).coerceAtLeast(1_000_000L).toFloat() / 1_000_000_000f
        tPrev = timestampNs
        xRawPrev = x

        // Textbook 1€ derivative of the RAW input. Deliberately not (x - prevOutput) / dt.
        val rawDx = (x - prevRawX) / dt
        val edx = exponentialSmoothing(rawDx, dxPrev, alpha(dt, dCutoff))
        dxPrev = edx

        // Fallback-only coherence gate: consecutive same-direction raw steps above the jitter floor.
        val rawSign = when {
            rawDx > highSpeedThreshold * 0.75f -> 1
            rawDx < -highSpeedThreshold * 0.75f -> -1
            else -> 0
        }
        if (rawSign != 0 && rawSign == lastRawDxSign) {
            coherentSteps = (coherentSteps + 1).coerceAtMost(16)
        } else {
            coherentSteps = if (rawSign != 0) 1 else 0
            lastRawDxSign = rawSign
        }

        val useExternal = motionSpeedPerSec.isFinite() && motionSpeedPerSec >= 0f
        val speed = if (useExternal) motionSpeedPerSec else abs(edx)
        val boostEligible = if (useExternal) true else coherentSteps >= FALLBACK_COHERENT_STEPS

        // Region noise floor (F4): the speed a *region's* noise is known to reach on its own is
        // subtracted before it is allowed to widen the cutoff. `deadband == 0f` — every caller
        // except the landmark smoother's regional profiles — leaves `effectiveSpeed == speed`, so
        // this is a no-op for pose, scale, face-width and blendshape filtering.
        val effectiveSpeed = if (deadband > 0f) (speed - deadband).coerceAtLeast(0f) else speed

        val highSpeedBoost = if (highVelocityBeta > 0f && boostEligible && speed > highSpeedThreshold) {
            val excess = speed - highSpeedThreshold
            val normExcess = excess / highSpeedThreshold.coerceAtLeast(0.04f)
            highVelocityBeta * excess * (1.0f + 10.0f * normExcess * normExcess)
        } else {
            0f
        }
        val cutoff = minCutoff + beta * effectiveSpeed + highSpeedBoost
        val filtered = exponentialSmoothing(x, prevOutput, alpha(dt, cutoff))
        xPrev = filtered

        lastAdaptationSpeed = speed
        lastCutoffHz = cutoff
        lastUsedExternalMotion = useExternal
        return filtered
    }

    private fun alpha(dt: Float, cutoff: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff)
        return 1f / (1f + tau / dt)
    }

    private fun exponentialSmoothing(x: Float, prev: Float, alpha: Float): Float {
        return alpha * x + (1f - alpha) * prev
    }
}

/**
 * 3D Vector One-Euro filter.
 */
class OneEuroFilterVec3 @JvmOverloads constructor(
    minCutoff: Float = 1.2f,
    beta: Float = 0.015f,
    dCutoff: Float = 1.0f,
    highVelocityBeta: Float = 0.0f,
    highSpeedThreshold: Float = 0.12f
) {
    private val fx = OneEuroFilter(minCutoff, beta, dCutoff, highVelocityBeta, highSpeedThreshold)
    private val fy = OneEuroFilter(minCutoff, beta, dCutoff, highVelocityBeta, highSpeedThreshold)
    private val fz = OneEuroFilter(minCutoff, beta, dCutoff, highVelocityBeta, highSpeedThreshold)

    fun reset() {
        fx.reset()
        fy.reset()
        fz.reset()
    }

    /**
     * @param motionSpeedPerSec independent motion speed in this vector's units per second, or
     *   [OneEuroFilter.NO_EXTERNAL_MOTION] to use the raw-input-derivative fallback on all axes.
     */
    @JvmOverloads
    fun filter(
        x: Float,
        y: Float,
        z: Float,
        timestampNs: Long,
        out: FloatArray = FloatArray(3),
        motionSpeedPerSec: Float = OneEuroFilter.NO_EXTERNAL_MOTION
    ): FloatArray {
        out[0] = fx.filter(x, timestampNs, motionSpeedPerSec)
        out[1] = fy.filter(y, timestampNs, motionSpeedPerSec)
        out[2] = fz.filter(z, timestampNs, motionSpeedPerSec)
        return out
    }
}

/**
 * Quaternion One-Euro filter with sign continuity.
 * Preserves unit norm and avoids 180-degree flip artifacts when q and -q represent the same rotation.
 */
class OneEuroFilterQuaternion @JvmOverloads constructor(
    minCutoff: Float = 1.0f,
    beta: Float = 0.01f,
    dCutoff: Float = 1.0f,
    highVelocityBeta: Float = 0.0f,
    highSpeedThreshold: Float = 0.25f
) {
    private val fx = OneEuroFilter(minCutoff, beta, dCutoff, highVelocityBeta, highSpeedThreshold)
    private val fy = OneEuroFilter(minCutoff, beta, dCutoff, highVelocityBeta, highSpeedThreshold)
    private val fz = OneEuroFilter(minCutoff, beta, dCutoff, highVelocityBeta, highSpeedThreshold)
    private val fw = OneEuroFilter(minCutoff, beta, dCutoff, highVelocityBeta, highSpeedThreshold)

    private var prevX = 0f
    private var prevY = 0f
    private var prevZ = 0f
    private var prevW = 1f
    private var hasPrev = false

    fun reset() {
        fx.reset()
        fy.reset()
        fz.reset()
        fw.reset()
        hasPrev = false
    }

    /**
     * Speed used for the adaptive cutoff in the most recent sample (diagnostic / tests).
     * Taken from the `w` channel, which is representative for a slow-moving unit quaternion.
     */
    val lastAdaptationSpeed: Float get() = fw.lastAdaptationSpeed

    @JvmOverloads
    fun filter(
        x: Float,
        y: Float,
        z: Float,
        w: Float,
        timestampNs: Long,
        out: FloatArray = FloatArray(4),
        motionSpeedPerSec: Float = OneEuroFilter.NO_EXTERNAL_MOTION
    ): FloatArray {
        var qx = x
        var qy = y
        var qz = z
        var qw = w

        // Enforce quaternion sign continuity (dot product < 0 means opposite hemisphere)
        if (hasPrev) {
            val dot = prevX * qx + prevY * qy + prevZ * qz + prevW * qw
            if (dot < 0f) {
                qx = -qx
                qy = -qy
                qz = -qz
                qw = -qw
            }
        }

        var ox = fx.filter(qx, timestampNs, motionSpeedPerSec)
        var oy = fy.filter(qy, timestampNs, motionSpeedPerSec)
        var oz = fz.filter(qz, timestampNs, motionSpeedPerSec)
        var ow = fw.filter(qw, timestampNs, motionSpeedPerSec)

        // Normalize output quaternion
        val len = sqrt(ox * ox + oy * oy + oz * oz + ow * ow)
        if (len > 1e-6f) {
            val inv = 1f / len
            ox *= inv
            oy *= inv
            oz *= inv
            ow *= inv
        } else {
            ox = 0f; oy = 0f; oz = 0f; ow = 1f
        }

        prevX = ox
        prevY = oy
        prevZ = oz
        prevW = ow
        hasPrev = true

        out[0] = ox
        out[1] = oy
        out[2] = oz
        out[3] = ow
        return out
    }
}