package com.example.engine.signal

import java.util.Arrays
import kotlin.math.*

/**
 * LatencyCompensator extrapolates filtered rigid pose from tracker capture timestamp
 * (`poseTimestampNs`) to display render time (`FrameClock.elapsedRealtimeNs()`) over a strictly
 * bounded, monotonic horizon (README Section 9 & AUDIT.md Section 3.2).
 *
 * Design & guarantees:
 * 1. Clock base: Both `renderElapsedNs` and `poseTimestampNs` are in `SystemClock.elapsedRealtimeNanos()`
 *    domain (`FrameClock.elapsedRealtimeNs()`). Extrapolation delta is:
 *    `delta = clamp((renderElapsedNs + extraLeadNs) - poseTimestampNs, 0, horizon)`.
 * 2. Horizon policy (F8): the horizon adapts to the measured tracker cadence.
 *    [maxHorizonSec] is the **base** horizon — the horizon used for tracker cadences of ~20 Hz and
 *    faster, and the seed value after [reset] — while the hard ceiling stays [MAX_HORIZON_SEC]
 *    (80 ms). The effective horizon is `clamp(max(base, k * interval), 0, MAX_HORIZON_SEC)` with
 *    `k = CADENCE_HORIZON_FACTOR` (1.15), so a 15 Hz tracker (66.7 ms interval) is covered
 *    (76.7 ms) without ever exceeding 80 ms, while 24/30 Hz keep the 50 ms base.
 *
 *    `interval` is the upper median of the last [CADENCE_WINDOW_SIZE] capture-timestamp deltas
 *    (differences of `poseTimestampNs`; capture time stays authoritative — render timestamps and
 *    artificial intervals are never substituted), floored by the cadence configured through
 *    [setTargetTrackerCadenceHz]. Deltas outside `[MIN_SAMPLE_DT_SEC, MAX_SAMPLE_GAP_SEC]`
 *    (duplicate captures, stalls) are excluded, and fewer than [CADENCE_MIN_SAMPLES] samples
 *    leave the horizon at the base. The effective horizon is then smoothed once per tracker
 *    sample — quickly upwards, gently downwards — so a runtime cadence change never produces an
 *    abrupt prediction discontinuity. See [effectiveHorizonSec].
 *
 *    `extraLeadMs` adds a deliberate fixed lead (for example a known display/scanout delay) to the
 *    render target time before the horizon clamp. It therefore can never push prediction past the
 *    effective horizon, and it is excluded from both the cadence estimate and the
 *    prediction-error probe (which evaluates the capture interval only).
 * 3. Smooth horizon taper: applied directly as a smooth gain on `delta` (`u = delta / horizon`,
 *    `taperGain = 1f - TAPER_ENDPOINT_ATTENUATION * u * u`, i.e. 35% attenuation at the horizon),
 *    not a separate dt since the last tracker update. The attenuated advance stays a monotone
 *    function of `delta`, so it is continuous and never reverses.
 * 4. Velocity: computed from the FILTERED pose using capture-timestamp (`poseTimestampNs`) differences.
 *    Resets velocity to zero when consecutive sample gap > 150 ms (`0.150f` s) or on
 *    `ACQUIRING -> TRACKING` transition (`resetVelocity = true`). Enforces configurable
 *    `maxLinearSpeedMps` and `maxAngularSpeedRadPerSec` clamps, velocity-noise blend-down,
 *    and stop-after-motion anti-overshoot.
 * 5. Selective prediction: predicts rigid pose `x`/`y` translation and `rotation` at full gain,
 *    applies reduced configurable gain on depth (`z`) translation (`zTranslationGain`), and
 *    does NOT predict `scale` or `blendshapes`.
 * 6. Prediction-error metric: when a new tracker sample arrives, predicts the pose for that
 *    sample's capture timestamp using the previous state and compares with the newly measured
 *    filtered pose (`lastPredictionErrorPosMm`, `lastPredictionErrorRotDeg`).
 */
class LatencyCompensator(
    maxHorizonSec: Float = DEFAULT_HORIZON_SEC,
    var extraLeadMs: Float = 0f,
    var zTranslationGain: Float = DEFAULT_Z_TRANSLATION_GAIN,
    var maxLinearSpeedMps: Float = DEFAULT_MAX_LINEAR_SPEED_MPS,
    var maxAngularSpeedRadPerSec: Float = DEFAULT_MAX_ANGULAR_SPEED_RAD_S
) {
    companion object {
        const val DEFAULT_HORIZON_SEC = 0.050f // 50 ms base horizon (>= 20 Hz tracker cadence)
        const val MAX_HORIZON_SEC = 0.080f     // 80 ms hard ceiling (also covers a 15 Hz interval)
        const val MIN_SAMPLE_DT_SEC = 0.001f   // 1 ms minimum step
        const val MAX_SAMPLE_GAP_SEC = 0.150f  // 150 ms max gap before velocity reset

        /**
         * The horizon must exceed one tracker sampling interval by this factor so a render frame
         * that lands just before the next tracking update is not saturated. At the 15 Hz floor
         * (66.7 ms) this yields 76.7 ms, inside the 80 ms hard ceiling.
         */
        const val CADENCE_HORIZON_FACTOR = 1.15f

        /**
         * Fraction of the effective horizon given up at `u = 1` (the taper endpoint), matching the
         * documented `1 - 0.35 * u * u` gain so prediction fades out near the horizon.
         */
        const val TAPER_ENDPOINT_ATTENUATION = 0.35f

        /** Number of capture-timestamp deltas retained for the robust cadence median. */
        const val CADENCE_WINDOW_SIZE = 8

        /** Minimum number of plausible deltas before the measured cadence is trusted. */
        const val CADENCE_MIN_SAMPLES = 3

        const val DEFAULT_Z_TRANSLATION_GAIN = 0.25f
        const val DEFAULT_MAX_LINEAR_SPEED_MPS = 2.0f
        const val DEFAULT_MAX_ANGULAR_SPEED_RAD_S = 10.0f

        // Deadzones below which motion is treated as stationary/noise (prevents jitter & overshoot on stop)
        const val LINEAR_DEADZONE_MPS = 0.008f
        const val ANGULAR_DEADZONE_RAD_S = 0.08f

        // Per-sample smoothing of the effective horizon. Growth is quick so a slower cadence is
        // accommodated within a couple of updates; decay is gentle so rising cadence (and the
        // shorter predictions it implies) never pull the pose back visibly.
        private const val HORIZON_GROW_ALPHA = 0.5f
        private const val HORIZON_SHRINK_ALPHA = 0.125f
    }

    var maxHorizonSec: Float = maxHorizonSec.coerceIn(0f, MAX_HORIZON_SEC)
        set(value) {
            val next = value.coerceIn(0f, MAX_HORIZON_SEC)
            field = next
            synchronized(lock) { recomputeHorizonLocked(snap = true) }
        }

    /**
     * Effective, cadence-aware extrapolation horizon in seconds (always within
     * `0 .. MAX_HORIZON_SEC`). Exposed for telemetry (e.g. `ReplayHarness`) and tests.
     */
    @Volatile
    var effectiveHorizonSec: Float = maxHorizonSec.coerceIn(0f, MAX_HORIZON_SEC)
        private set

    /**
     * Tracker interval implied by the cadence configured through [setTargetTrackerCadenceHz],
     * or `0` when no cadence has been configured. Acts as a floor on the measured interval so a
     * governor cadence change is reflected before enough samples arrive to measure it.
     */
    private var configuredIntervalSec: Float = 0f

    // Rolling window of plausible capture-timestamp deltas (seconds), used for the robust median.
    private val intervalWindow = FloatArray(CADENCE_WINDOW_SIZE)
    private val intervalSortScratch = FloatArray(CADENCE_WINDOW_SIZE)
    private var intervalWindowCount = 0
    private var intervalWindowIndex = 0

    private val lock = Any()

    /**
     * Immutable snapshot of the published kinematics, so the render thread can extrapolate without
     * taking [lock]. `predict()` runs once per rendered frame while `update()` runs on the tracker
     * callback thread; they used to contend on the same monitor every frame.
     */
    private class PredictState(
        val translation: FloatArray,
        val rotation: FloatArray,
        val linearVelocity: FloatArray,
        val angularAxis: FloatArray,
        val angularSpeedRadPerSec: Float,
        val velocityBlend: Float,
        val timestampNs: Long
    )

    /** Written under [lock], read lock-free by [predict]. Never mutated after construction. */
    @Volatile
    private var predictState = PredictState(
        translation = FloatArray(3),
        rotation = floatArrayOf(0f, 0f, 0f, 1f),
        linearVelocity = FloatArray(3),
        angularAxis = FloatArray(3),
        angularSpeedRadPerSec = 0f,
        velocityBlend = 1f,
        timestampNs = 0L
    )

    private val lastT = FloatArray(3)
    private val lastQ = FloatArray(4) { if (it == 3) 1f else 0f }
    private val lastScale = floatArrayOf(1f, 1f, 1f)
    private var lastTimestampNs: Long = 0L

    // Linear velocity (meters/sec) estimated from filtered pose
    private val velT = FloatArray(3)

    // Angular velocity axis-angle (unit axis + speed in rad/sec) and vector [wx, wy, wz]
    private val angularVelAxis = FloatArray(3)
    private var angularSpeedRadPerSec: Float = 0f
    private val angularVelVec = FloatArray(3)

    // Confidence blend factor in [0, 1] that blends down velocity under oscillatory noise
    private var velocityBlendFactor: Float = 1f

    // Preallocated scratch buffers for prediction-error evaluation on update()
    private val errPredT = FloatArray(3)
    private val errPredQ = FloatArray(4) { if (it == 3) 1f else 0f }

    @Volatile
    var lastPredictionErrorPosMm: Float = 0f
        private set

    @Volatile
    var lastPredictionErrorRotDeg: Float = 0f
        private set

    @Volatile
    var hasPredictionErrorSample: Boolean = false
        private set

    fun reset() {
        synchronized(lock) {
            lastTimestampNs = 0L
            Arrays.fill(velT, 0f)
            Arrays.fill(angularVelAxis, 0f)
            Arrays.fill(angularVelVec, 0f)
            angularSpeedRadPerSec = 0f
            velocityBlendFactor = 1f
            lastQ[0] = 0f; lastQ[1] = 0f; lastQ[2] = 0f; lastQ[3] = 1f
            lastPredictionErrorPosMm = 0f
            lastPredictionErrorRotDeg = 0f
            hasPredictionErrorSample = false
            // Drop the measured cadence (it belongs to the session that just ended) but keep the
            // configured cadence, which is a property of the tracker configuration, not of motion.
            intervalWindowCount = 0
            intervalWindowIndex = 0
            // Snap to the steady-state horizon for the current (possibly configured) cadence so a
            // re-acquired tracker does not have to re-converge from the base horizon.
            recomputeHorizonLocked(snap = true)
            publishPredictStateLocked()
        }
    }

    /**
     * Informs the compensator of the cadence the tracker has been configured to run at (the
     * governor's `targetTrackerCadenceHz`, applied through `CameraSession`). Capture timestamps
     * remain authoritative: the measured interval still wins when it is larger, so a device that
     * cannot sustain the configured cadence is compensated for its real rate.
     *
     * @param cadenceHz configured tracker cadence in Hz; `<= 0` clears the configuration.
     *   The value only moves the horizon *target*: the effective horizon takes its smoothed
     *   step on the next [update], so configuration never causes a jump by itself.
     */
    fun setTargetTrackerCadenceHz(cadenceHz: Int) {
        val interval = if (cadenceHz > 0) 1f / cadenceHz.toFloat() else 0f
        synchronized(lock) {
            configuredIntervalSec = interval
        }
    }

    /** Appends a plausible capture-timestamp delta to the cadence window. Caller holds [lock]. */
    private fun recordIntervalLocked(dtSec: Float) {
        intervalWindow[intervalWindowIndex] = dtSec
        intervalWindowIndex = (intervalWindowIndex + 1) % CADENCE_WINDOW_SIZE
        if (intervalWindowCount < CADENCE_WINDOW_SIZE) intervalWindowCount++
    }

    /**
     * Upper median of the retained capture-timestamp deltas, or `0` until [CADENCE_MIN_SAMPLES]
     * have been seen. The median rejects isolated delayed or duplicated frames, and the upper
     * median leans towards the slower cadence, which is the safe direction for a horizon.
     * Caller holds [lock].
     */
    private fun medianIntervalLocked(): Float {
        val n = intervalWindowCount
        if (n < CADENCE_MIN_SAMPLES) return 0f
        System.arraycopy(intervalWindow, 0, intervalSortScratch, 0, n)
        for (i in 1 until n) {
            val v = intervalSortScratch[i]
            var j = i - 1
            while (j >= 0 && intervalSortScratch[j] > v) {
                intervalSortScratch[j + 1] = intervalSortScratch[j]
                j--
            }
            intervalSortScratch[j + 1] = v
        }
        return intervalSortScratch[n / 2]
    }

    /**
     * Recomputes [effectiveHorizonSec] from the base horizon and the measured/configured cadence.
     *
     * @param snap `true` to jump straight to the target (explicit configuration change or reset),
     *   `false` to move one smoothed step towards it (per tracker sample).
     * Caller holds [lock].
     */
    private fun recomputeHorizonLocked(snap: Boolean) {
        val base = maxHorizonSec.coerceIn(0f, MAX_HORIZON_SEC)
        val interval = maxOf(medianIntervalLocked(), configuredIntervalSec)
        val target = when {
            base <= 0f -> 0f // explicitly disabled: cadence must not resurrect prediction
            interval <= 0f -> base
            else -> (interval * CADENCE_HORIZON_FACTOR).coerceIn(base, MAX_HORIZON_SEC)
        }
        val current = effectiveHorizonSec
        val next = if (snap || current <= 0f) {
            target
        } else {
            val alpha = if (target > current) HORIZON_GROW_ALPHA else HORIZON_SHRINK_ALPHA
            current + (target - current) * alpha
        }
        effectiveHorizonSec = next.coerceIn(0f, MAX_HORIZON_SEC)
    }

    private fun zeroVelocitiesLocked() {
        velT[0] = 0f; velT[1] = 0f; velT[2] = 0f
        angularVelAxis[0] = 0f; angularVelAxis[1] = 0f; angularVelAxis[2] = 0f
        angularVelVec[0] = 0f; angularVelVec[1] = 0f; angularVelVec[2] = 0f
        angularSpeedRadPerSec = 0f
        velocityBlendFactor = 0f
    }

    /**
     * Copies the current filtered linear velocity `[vx, vy, vz]` (m/s) into [out].
     */
    fun getLinearVelocity(out: FloatArray = FloatArray(3)): FloatArray {
        synchronized(lock) {
            out[0] = velT[0] * velocityBlendFactor
            out[1] = velT[1] * velocityBlendFactor
            out[2] = velT[2] * velocityBlendFactor
        }
        return out
    }

    /**
     * Copies the current angular velocity vector `[wx, wy, wz]` (rad/s) into [out].
     */
    fun getAngularVelocity(out: FloatArray = FloatArray(3)): FloatArray {
        synchronized(lock) {
            out[0] = angularVelVec[0] * velocityBlendFactor
            out[1] = angularVelVec[1] * velocityBlendFactor
            out[2] = angularVelVec[2] * velocityBlendFactor
        }
        return out
    }

    /**
     * Updates compensator with latest FILTERED pose from tracker at capture timestamp [timestampNs].
     *
     * @param resetVelocity True on `ACQUIRING -> TRACKING` transition or when tracking is re-acquired,
     *   forcing velocity to zero so stale velocity never carries across tracking gaps.
     */
    @JvmOverloads
    fun update(
        translation: FloatArray,
        rotation: FloatArray,
        timestampNs: Long,
        scale: FloatArray = floatArrayOf(1f, 1f, 1f),
        resetVelocity: Boolean = false
    ) {
        synchronized(lock) {
            val prevTs = lastTimestampNs
            val dtNs = timestampNs - prevTs
            val dtSec = dtNs.toFloat() / 1_000_000_000f

            // 1. Evaluate prediction error for this new sample using the PREVIOUS state before updating
            if (!resetVelocity && prevTs > 0L && dtSec in MIN_SAMPLE_DT_SEC..MAX_SAMPLE_GAP_SEC) {
                predictFrom(
                    state = predictState,
                    renderTimestampNs = timestampNs,
                    poseTimestampNs = prevTs,
                    includeExtraLead = false,
                    outT = errPredT,
                    outQ = errPredQ
                )
                val dx = errPredT[0] - translation[0]
                val dy = errPredT[1] - translation[1]
                val dz = errPredT[2] - translation[2]
                lastPredictionErrorPosMm = sqrt(dx * dx + dy * dy + dz * dz) * 1000f

                val dotQ = abs(
                    errPredQ[0] * rotation[0] +
                        errPredQ[1] * rotation[1] +
                        errPredQ[2] * rotation[2] +
                        errPredQ[3] * rotation[3]
                ).coerceIn(0f, 1f)
                lastPredictionErrorRotDeg = 2f * acos(dotQ) * (180f / PI.toFloat())
                hasPredictionErrorSample = true
            } else {
                hasPredictionErrorSample = false
            }

            // 2. Enforce hemisphere continuity between rotation and lastQ
            var q1x = rotation[0]
            var q1y = rotation[1]
            var q1z = rotation[2]
            var q1w = rotation[3]
            if (prevTs > 0L) {
                val dotPrev = q1x * lastQ[0] + q1y * lastQ[1] + q1z * lastQ[2] + q1w * lastQ[3]
                if (dotPrev < 0f) {
                    q1x = -q1x; q1y = -q1y; q1z = -q1z; q1w = -q1w
                }
            }

            // 2b. Cadence measurement from capture timestamps, then one smoothed horizon step.
            // Only genuine capture deltas refine the estimate: duplicates (< 1 ms) and stalls
            // (> 150 ms) are excluded, so they can neither inflate nor collapse the horizon.
            // The horizon itself still steps on every sample so a configured cadence change is
            // realised promptly even across a stalled interval.
            if (prevTs > 0L && dtSec >= MIN_SAMPLE_DT_SEC && dtSec <= MAX_SAMPLE_GAP_SEC) {
                recordIntervalLocked(dtSec)
            }
            recomputeHorizonLocked(snap = false)

            // 3. Velocity estimation or reset on gap (> 150ms) / ACQUIRING -> TRACKING
            if (resetVelocity || prevTs <= 0L || dtSec < MIN_SAMPLE_DT_SEC || dtSec > MAX_SAMPLE_GAP_SEC) {
                zeroVelocitiesLocked()
            } else {
                // --- Linear velocity from filtered pose ---
                val rawVx = (translation[0] - lastT[0]) / dtSec
                val rawVy = (translation[1] - lastT[1]) / dtSec
                val rawVz = (translation[2] - lastT[2]) / dtSec
                val rawLinSpeed = sqrt(rawVx * rawVx + rawVy * rawVy + rawVz * rawVz)

                val prevLinSpeed = sqrt(velT[0] * velT[0] + velT[1] * velT[1] + velT[2] * velT[2])
                if (rawLinSpeed < LINEAR_DEADZONE_MPS) {
                    // Stop-after-motion: zero immediately so prediction never overshoots past stop
                    velT[0] = 0f; velT[1] = 0f; velT[2] = 0f
                    velocityBlendFactor = 0f
                } else {
                    val dotDir = rawVx * velT[0] + rawVy * velT[1] + rawVz * velT[2]
                    if (prevLinSpeed > LINEAR_DEADZONE_MPS && dotDir < 0f) {
                        // Direction reversal / oscillatory noise: blend down aggressively and brake
                        velocityBlendFactor = (velocityBlendFactor * 0.25f).coerceIn(0f, 1f)
                        velT[0] = rawVx * 0.25f
                        velT[1] = rawVy * 0.25f
                        velT[2] = rawVz * 0.25f
                    } else if (prevLinSpeed > LINEAR_DEADZONE_MPS && rawLinSpeed < prevLinSpeed * 0.45f) {
                        // Sharp deceleration: adopt the lower new velocity immediately without lag
                        velT[0] = rawVx
                        velT[1] = rawVy
                        velT[2] = rawVz
                        velocityBlendFactor = (rawLinSpeed / prevLinSpeed).coerceIn(0.2f, 1f)
                    } else {
                        // Consistent motion: track velocity responsively and ramp blend factor toward 1 immediately
                        val alpha = 0.96f
                        velT[0] = if (prevLinSpeed < LINEAR_DEADZONE_MPS) rawVx else (velT[0] * (1f - alpha) + rawVx * alpha)
                        velT[1] = if (prevLinSpeed < LINEAR_DEADZONE_MPS) rawVy else (velT[1] * (1f - alpha) + rawVy * alpha)
                        velT[2] = if (prevLinSpeed < LINEAR_DEADZONE_MPS) rawVz else (velT[2] * (1f - alpha) + rawVz * alpha)
                        val noiseRatio = ((rawLinSpeed - LINEAR_DEADZONE_MPS) / (LINEAR_DEADZONE_MPS * 1.5f)).coerceIn(0f, 1f)
                        velocityBlendFactor = if (prevLinSpeed < LINEAR_DEADZONE_MPS) {
                            noiseRatio
                        } else {
                            min(1f, velocityBlendFactor * 0.25f + 0.75f * noiseRatio)
                        }
                    }

                    // Clamp linear velocity magnitude to maxLinearSpeedMps
                    val maxLin = maxLinearSpeedMps.coerceAtLeast(0f)
                    val curSpeed = sqrt(velT[0] * velT[0] + velT[1] * velT[1] + velT[2] * velT[2])
                    if (curSpeed > maxLin && curSpeed > 1e-6f) {
                        val scaleLin = maxLin / curSpeed
                        velT[0] *= scaleLin
                        velT[1] *= scaleLin
                        velT[2] *= scaleLin
                    }
                }

                // --- Angular velocity from filtered quaternion ---
                // Relative rotation dq = q_new * q_old^(-1)
                val q0x = -lastQ[0]; val q0y = -lastQ[1]; val q0z = -lastQ[2]; val q0w = lastQ[3]
                val dqW = q1w * q0w - q1x * q0x - q1y * q0y - q1z * q0z
                val dqX = q1w * q0x + q1x * q0w + q1y * q0z - q1z * q0y
                val dqY = q1w * q0y - q1x * q0z + q1y * q0w + q1z * q0x
                val dqZ = q1w * q0z + q1x * q0y - q1y * q0x + q1z * q0w

                val signW = if (dqW < 0f) -1f else 1f
                val clampedW = (dqW * signW).coerceIn(-1f, 1f)
                val angle = 2f * acos(clampedW)
                val sinHalf = sqrt((1f - clampedW * clampedW).coerceAtLeast(0f))

                if (sinHalf > 1e-4f) {
                    val rawAngSpeed = angle / dtSec
                    if (rawAngSpeed < ANGULAR_DEADZONE_RAD_S) {
                        angularVelAxis[0] = 0f; angularVelAxis[1] = 0f; angularVelAxis[2] = 0f
                        angularVelVec[0] = 0f; angularVelVec[1] = 0f; angularVelVec[2] = 0f
                        angularSpeedRadPerSec = 0f
                    } else {
                        val invSin = (1f / sinHalf) * signW
                        val ax = dqX * invSin
                        val ay = dqY * invSin
                        val az = dqZ * invSin

                        // Check angular reversal against previous axis
                        val axisDot = ax * angularVelAxis[0] + ay * angularVelAxis[1] + az * angularVelAxis[2]
                        val dampedSpeed = if (angularSpeedRadPerSec > ANGULAR_DEADZONE_RAD_S && axisDot < 0f) {
                            rawAngSpeed * 0.25f
                        } else {
                            rawAngSpeed
                        }
                        val clampedAngSpeed = dampedSpeed.coerceIn(0f, maxAngularSpeedRadPerSec.coerceAtLeast(0f))
                        angularVelAxis[0] = ax
                        angularVelAxis[1] = ay
                        angularVelAxis[2] = az
                        angularSpeedRadPerSec = clampedAngSpeed
                        angularVelVec[0] = ax * clampedAngSpeed
                        angularVelVec[1] = ay * clampedAngSpeed
                        angularVelVec[2] = az * clampedAngSpeed
                        if (velocityBlendFactor <= 0f) {
                            val angRatio = ((clampedAngSpeed - ANGULAR_DEADZONE_RAD_S) / (ANGULAR_DEADZONE_RAD_S * 3f)).coerceIn(0f, 1f)
                            velocityBlendFactor = angRatio
                        }
                    }
                } else {
                    angularVelAxis[0] = 0f; angularVelAxis[1] = 0f; angularVelAxis[2] = 0f
                    angularVelVec[0] = 0f; angularVelVec[1] = 0f; angularVelVec[2] = 0f
                    angularSpeedRadPerSec = 0f
                }
            }

            System.arraycopy(translation, 0, lastT, 0, 3)
            lastQ[0] = q1x; lastQ[1] = q1y; lastQ[2] = q1z; lastQ[3] = q1w
            System.arraycopy(scale, 0, lastScale, 0, 3)
            lastTimestampNs = timestampNs

            publishPredictStateLocked()
        }
    }

    /** Publishes an immutable snapshot for lock-free [predict] reads. Caller holds [lock]. */
    private fun publishPredictStateLocked() {
        predictState = PredictState(
            translation = lastT.copyOf(),
            rotation = lastQ.copyOf(),
            linearVelocity = velT.copyOf(),
            angularAxis = angularVelAxis.copyOf(),
            angularSpeedRadPerSec = angularSpeedRadPerSec,
            velocityBlend = velocityBlendFactor,
            timestampNs = lastTimestampNs
        )
    }

    /**
     * Extrapolates translation and rotation from [poseTimestampNs] to [renderTimestampNs]
     * (plus [extraLeadMs]) in the `elapsedRealtimeNanos` clock base with zero heap allocations.
     */
    @JvmOverloads
    fun predict(
        renderTimestampNs: Long,
        outT: FloatArray,
        outQ: FloatArray,
        poseTimestampNs: Long = 0L
    ) {
        // Lock-free read of the last published snapshot: this runs once per rendered frame.
        val state = predictState
        val poseTs = if (poseTimestampNs > 0L) poseTimestampNs else state.timestampNs
        predictFrom(
            state = state,
            renderTimestampNs = renderTimestampNs,
            poseTimestampNs = poseTs,
            includeExtraLead = true,
            outT = outT,
            outQ = outQ
        )
    }

    private fun predictFrom(
        state: PredictState,
        renderTimestampNs: Long,
        poseTimestampNs: Long,
        includeExtraLead: Boolean,
        outT: FloatArray,
        outQ: FloatArray
    ) {
        System.arraycopy(state.translation, 0, outT, 0, 3)
        System.arraycopy(state.rotation, 0, outQ, 0, 4)

        if (state.timestampNs <= 0L || poseTimestampNs <= 0L) {
            return
        }

        val extraLeadNs = if (includeExtraLead && extraLeadMs.isFinite()) {
            (extraLeadMs * 1_000_000f).toLong()
        } else {
            0L
        }
        val targetTimeNs = renderTimestampNs + extraLeadNs
        if (targetTimeNs <= poseTimestampNs) {
            return
        }

        val horizon = effectiveHorizonSec.coerceIn(0f, MAX_HORIZON_SEC)
        if (horizon <= 0f) {
            return
        }

        // Extrapolation delta: delta = clamp(targetTimeNs - poseTimestampNs, 0, horizon)
        val rawDeltaSec = (targetTimeNs - poseTimestampNs).toFloat() / 1_000_000_000f
        val deltaSec = rawDeltaSec.coerceIn(0f, horizon)

        // Smooth taper gain on that same delta near the horizon (never a separate dt).
        // 35% attenuation at u = 1: the advance is monotone in delta, so it stays continuous
        // and never reverses, while prediction fades out instead of snapping at the clamp.
        val u = (deltaSec / horizon).coerceIn(0f, 1f)
        val taperGain = 1f - TAPER_ENDPOINT_ATTENUATION * u * u
        val effectiveDeltaSec = deltaSec * taperGain * state.velocityBlend.coerceIn(0f, 1f)

        if (effectiveDeltaSec <= 1e-6f) {
            return
        }

        val zGain = zTranslationGain.coerceIn(0f, 1f)

        // Bounded translation extrapolation (full gain on X/Y, reduced gain on depth Z)
        outT[0] = state.translation[0] + state.linearVelocity[0] * effectiveDeltaSec
        outT[1] = state.translation[1] + state.linearVelocity[1] * effectiveDeltaSec
        outT[2] = state.translation[2] + state.linearVelocity[2] * effectiveDeltaSec * zGain

        // Bounded rotation extrapolation via quaternion exponential map
        if (state.angularSpeedRadPerSec > 1e-4f) {
            val deltaAngle = state.angularSpeedRadPerSec * effectiveDeltaSec
            val halfAngle = deltaAngle * 0.5f
            val sinH = sin(halfAngle)
            val cosH = cos(halfAngle)

            val dqX = state.angularAxis[0] * sinH
            val dqY = state.angularAxis[1] * sinH
            val dqZ = state.angularAxis[2] * sinH
            val dqW = cosH

            // q_pred = dq * lastQ
            val q0x = state.rotation[0]; val q0y = state.rotation[1]
            val q0z = state.rotation[2]; val q0w = state.rotation[3]
            var ox = dqW * q0x + dqX * q0w + dqY * q0z - dqZ * q0y
            var oy = dqW * q0y - dqX * q0z + dqY * q0w + dqZ * q0x
            var oz = dqW * q0z + dqX * q0y - dqY * q0x + dqZ * q0w
            var ow = dqW * q0w - dqX * q0x - dqY * q0y - dqZ * q0z

            // Normalize
            val len = sqrt(ox * ox + oy * oy + oz * oz + ow * ow)
            if (len > 1e-6f) {
                val inv = 1f / len
                ox *= inv; oy *= inv; oz *= inv; ow *= inv
            } else {
                ox = q0x; oy = q0y; oz = q0z; ow = q0w
            }

            // Enforce hemisphere sign continuity with lastQ (dot >= 0)
            val dot = ox * q0x + oy * q0y + oz * q0z + ow * q0w
            if (dot < 0f) {
                ox = -ox; oy = -oy; oz = -oz; ow = -ow
            }

            outQ[0] = ox; outQ[1] = oy; outQ[2] = oz; outQ[3] = ow
        }
    }

    /**
     * Produces a predicted DecomposedPose at target render time (allocating helper for non-GL callers/tests).
     * Does NOT predict scale (returns the unpredicted filtered scale).
     */
    fun predictPose(renderTimestampNs: Long): PoseDecomposer.DecomposedPose {
        val predT = FloatArray(3)
        val predQ = FloatArray(4)
        val scaleCopy = FloatArray(3)
        synchronized(lock) {
            predictFrom(
                state = predictState,
                renderTimestampNs = renderTimestampNs,
                poseTimestampNs = lastTimestampNs,
                includeExtraLead = true,
                outT = predT,
                outQ = predQ
            )
            System.arraycopy(lastScale, 0, scaleCopy, 0, 3)
        }

        val euler = PoseDecomposer.quaternionToEulerDeg(predQ)
        return PoseDecomposer.DecomposedPose(
            translation = predT,
            rotation = predQ,
            scale = scaleCopy,
            yawDeg = euler[0],
            pitchDeg = euler[1],
            rollDeg = euler[2]
        )
    }
}
