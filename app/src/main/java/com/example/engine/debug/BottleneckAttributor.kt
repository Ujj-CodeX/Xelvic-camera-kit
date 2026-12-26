package com.example.engine.debug

/**
 * Category 9 Phase 0 — evidence-based bottleneck attribution.
 *
 * The reference's central diagnostic question is whether a frame is CPU-bound, GPU-bound,
 * display-capped or thermally limited, because each has a different remedy. Before Phase 0 the engine
 * could not answer it: the governor saw one blended frame interval, and there was no GPU time, no
 * present attribution and no CADENCE to compare against.
 *
 * Every verdict carries the evidence that produced it, and a verdict is only reached when the signal it
 * depends on is actually available — otherwise the answer is [Bottleneck.UNKNOWN] with the missing
 * signal named. A confident-looking guess is worse than an admitted unknown here, because it would
 * send someone optimising the wrong subsystem.
 *
 * [Bottleneck.DISPLAY_CAPPED] is the case the reference highlights and the engine previously could not
 * detect at all: a healthy workload whose frame interval sits at the panel period. It is *not* a
 * performance problem — no amount of optimisation moves it — and the Phase-0 governor still cannot
 * distinguish it, which is exactly why turning this into a policy input is Phase 1+ work.
 *
 * Reusable [AttributionInputs] means attribution itself allocates nothing; the description string is
 * regenerated only when the verdict changes.
 */
class BottleneckAttributor {

    var current: Bottleneck = Bottleneck.UNKNOWN
        private set

    /** Human-readable justification for [current]; regenerated only on a verdict change. */
    var evidence: String = "insufficient data"
        private set

    private var cachedBottleneck: Bottleneck? = null

    fun attribute(input: AttributionInputs): Bottleneck {
        val verdict = classify(input)
        current = verdict
        // The evidence is regenerated whenever the verdict changes *or* the inputs behind it have
        // moved. Caching it on the verdict alone meant a steady `MEMORY_PRESSURE` line kept printing
        // the frame time from the first window it was written in (62.2 ms while the live p95 was
        // 23–33 ms), so the report contradicted its own metrics. Refreshing the text does not touch
        // the verdict or any hysteresis — `classify` is unchanged.
        // Generated at most once per call: this runs at the attribution cadence (~2 Hz), never per frame.
        val fresh = describe(verdict, input)
        if (cachedBottleneck != verdict || fresh != evidence) {
            cachedBottleneck = verdict
            evidence = fresh
        }
        return verdict
    }

    private fun classify(input: AttributionInputs): Bottleneck {
        val frame = input.frameIntervalMs
        if (!frame.isFinite() || frame <= 0f) return Bottleneck.UNKNOWN

        val cadence = input.cadenceMs
        val hasCadence = cadence.isFinite() && cadence > 0f
        // "Met the display's own period" — with a small tolerance for ordinary jitter.
        val healthyCeiling = if (hasCadence) cadence * CADENCE_TOLERANCE else FALLBACK_HEALTHY_MS

        if (frame <= healthyCeiling) {
            // The frame kept up with the panel. That is not automatically *healthy*: if the panel's own
            // period is long, the achievable rate is capped by the display no matter how light the
            // workload is — the exact case the reference highlights (≈33 ms on a 30 Hz device reads as
            // "slow" while nothing the engine does is at fault). Distinguished so nobody optimises it.
            return if (hasCadence && cadence >= LOW_CADENCE_MS) {
                Bottleneck.DISPLAY_CAPPED
            } else {
                Bottleneck.HEALTHY
            }
        }

        if (input.thermalStatus >= THERMAL_STATUS_MODERATE) return Bottleneck.THERMALLY_THROTTLED

        // "Reclaim is happening" and "the device is under memory pressure" are different claims and are
        // kept apart. The old single verdict returned MEMORY_RECLAIM for either, so on a device whose
        // page-scan counters were unreadable it asserted a reclaim that its own evidence line said had
        // not been measured. A latched pressure flag is a *condition*; only a measured reclaim is a
        // *cause*. Requiring the availability as well makes verdict and evidence agree by construction.
        if (input.isUnderReclaim && input.reclaimAvailability == MetricAvailability.MEASURED) {
            return Bottleneck.MEMORY_RECLAIM
        }
        if (input.isMemoryPressured) return Bottleneck.MEMORY_PRESSURE

        val gpu = input.gpuMs
        if (gpu.isFinite() && gpu > GPU_BOUND_MS) return Bottleneck.GPU_BOUND

        val cpu = input.cpuDrawMs
        if (cpu.isFinite() && cpu > frame * CPU_SHARE) return Bottleneck.CPU_BOUND

        val encoder = input.encoderDrainMs
        if (encoder.isFinite() && encoder > frame * ENCODER_SHARE) return Bottleneck.ENCODER_BOUND

        val age = input.trackerAgeMs
        if (age.isFinite() && age > TRACKER_AGE_MS) return Bottleneck.TRACKER_WAIT

        // Present/buffer starvation. Deliberately last: the CPU, GPU, encoder and tracker checks above
        // win whenever they have evidence, so a dominant back-buffer wait can never mask a genuine
        // compute/GPU overload. Both the frame interval and this wait are p95s over the same
        // time-bounded window in Phase0Telemetry, so the share is a like-for-like comparison.
        // Two distinct present-path waits qualify: the dequeue wait before the first GL call
        // (`bufferAcquireMs`) and the swap/queue wait after `onDrawFrame` returns (`presentWaitMs`,
        // best-effort). Either one over half the frame means the present path is the limit.
        val buffer = input.bufferAcquireMs
        val dequeueLimited = input.bufferAcquireAvailability == MetricAvailability.MEASURED &&
            buffer.isFinite() && buffer > 0f &&
            buffer >= frame * PRESENT_LIMIT_SHARE
        val present = input.presentWaitMs
        val swapLimited = input.presentWaitAvailability == MetricAvailability.MEASURED &&
            present.isFinite() && present > 0f &&
            present >= frame * PRESENT_LIMIT_SHARE
        if (dequeueLimited || swapLimited) {
            return Bottleneck.PRESENT_LIMITED
        }

        // Frame is slow, but the signals that would say *why* were not measured. Say so rather than
        // guessing — a confident misdiagnosis sends someone optimising the wrong subsystem.
        return Bottleneck.UNKNOWN
    }

    private fun describe(verdict: Bottleneck, input: AttributionInputs): String = when (verdict) {
        Bottleneck.HEALTHY ->
            "frame ${fmt(input.frameIntervalMs)}ms within cadence ${fmt(input.cadenceMs)}ms"

        Bottleneck.THERMALLY_THROTTLED ->
            "thermal status ${input.thermalStatus} >= MODERATE while frame ${fmt(input.frameIntervalMs)}ms"

        // Reached only when the page-scan counters were readable *and* showed reclaim, so this evidence
        // can never claim a reclaim the platform did not measure.
        Bottleneck.MEMORY_RECLAIM -> buildString(64) {
            append("page-scan reclaim active while frame ").append(fmt(input.frameIntervalMs)).append("ms")
            append(", pressure=").append(input.isMemoryPressured)
        }

        // Pressure is latched but no reclaim was measured — or could be. Say exactly that rather than
        // asserting a cause: on device 2 the counters were UNAVAILABLE and the old text printed
        // `reclaim=false`, which reads as a measurement the platform never made.
        Bottleneck.MEMORY_PRESSURE -> buildString(64) {
            append("memory pressure latched while frame ").append(fmt(input.frameIntervalMs)).append("ms")
            append(", reclaim=")
            when (input.reclaimAvailability) {
                MetricAvailability.MEASURED -> append("none measured")
                else -> append(input.reclaimAvailability.name)
            }
        }

        Bottleneck.GPU_BOUND ->
            "gpu ${fmt(input.gpuMs)}ms > ${GPU_BOUND_MS.toInt()}ms (reference GPU-bound threshold) " +
                "(cpu=${fmt(input.cpuDrawMs)}ms present=${fmt(input.presentWaitMs)}ms)"

        Bottleneck.CPU_BOUND ->
            "cpuDraw ${fmt(input.cpuDrawMs)}ms > ${(CPU_SHARE * 100).toInt()}% of frame ${fmt(input.frameIntervalMs)}ms " +
                "(gpu=${fmt(input.gpuMs)}ms present=${fmt(input.presentWaitMs)}ms)"

        Bottleneck.ENCODER_BOUND ->
            "encoderDrain ${fmt(input.encoderDrainMs)}ms > ${(ENCODER_SHARE * 100).toInt()}% of frame ${fmt(input.frameIntervalMs)}ms"

        Bottleneck.TRACKER_WAIT ->
            "tracker age ${fmt(input.trackerAgeMs)}ms > ${TRACKER_AGE_MS.toInt()}ms"

        Bottleneck.PRESENT_LIMITED ->
            "buffer acquire ${fmt(input.bufferAcquireMs)}ms / present wait ${fmt(input.presentWaitMs)}ms is " +
                "${(PRESENT_LIMIT_SHARE * 100).toInt()}%+ of frame ${fmt(input.frameIntervalMs)}ms " +
                "(cpu=${fmt(input.cpuDrawMs)}ms gpu=${fmt(input.gpuMs)}ms)"

        Bottleneck.DISPLAY_CAPPED ->
            "frame ${fmt(input.frameIntervalMs)}ms at panel cadence ${fmt(input.cadenceMs)}ms with no engine cost accounting for it"

        Bottleneck.UNKNOWN -> buildString(128) {
            append("frame ").append(fmt(input.frameIntervalMs)).append("ms; ")
            if (!input.gpuMs.isFinite()) append("gpuTime=UNAVAILABLE ")
            if (!input.cadenceMs.isFinite()) append("cadence=UNAVAILABLE ")
            if (!input.encoderDrainMs.isFinite()) append("encoderDrain=UNAVAILABLE ")
            append("cpu=").append(fmt(input.cpuDrawMs)).append("ms ")
            append("present=").append(fmt(input.presentWaitMs)).append("ms")
        }
    }

    private fun fmt(value: Float): String =
        if (value.isFinite()) String.format(java.util.Locale.US, "%.1f", value) else "n/a"

    fun reset() {
        current = Bottleneck.UNKNOWN
        evidence = "insufficient data"
        cachedBottleneck = null
    }

    /**
     * Public so the policy that consumes a verdict (the governor's display-capped suppression) can
     * pin the thresholds it shares with the classifier rather than re-declaring them silently. The
     * other constants stay policy-independent by design and are not meant to be read elsewhere.
     */
    companion object {
        /** `ThermalMonitor.THERMAL_STATUS_MODERATE`; duplicated so this stays policy-independent. */
        const val THERMAL_STATUS_MODERATE = 2

        /** The reference's GPU-bound signature: GPU completion itself exceeds 25 ms. */
        const val GPU_BOUND_MS = 25f

        /** Frame is "at cadence" within this multiple of the estimated panel period. */
        const val CADENCE_TOLERANCE = 1.25f

        /**
         * A panel period at or above this reads as a *limit*, not as a healthy frame: ≈40 Hz. Below it
         * the frame is simply fast; at or above it, the achievable rate is capped by the display.
         */
        const val LOW_CADENCE_MS = 25f

        /** Fallback health ceiling when the cadence is not yet known. */
        const val FALLBACK_HEALTHY_MS = 20f

        const val CPU_SHARE = 0.7f
        const val ENCODER_SHARE = 0.5f
        const val TRACKER_AGE_MS = 120f

        /**
         * A measured back-buffer acquisition wait this large a share of the frame interval is the
         * present/pipeline limit. The device-2 trace measured `dequeueBuffer` at 9.62 ms mean
         * (66 % of the frame section), so half the interval is a deliberately conservative bar.
         */
        const val PRESENT_LIMIT_SHARE = 0.5f
    }
}

enum class Bottleneck {
    HEALTHY,
    CPU_BOUND,
    GPU_BOUND,
    DISPLAY_CAPPED,
    THERMALLY_THROTTLED,

    /** Page-scan counters were readable and showed active reclaim. A measured cause. */
    MEMORY_RECLAIM,

    /** The memory-pressure latch is set but no reclaim was measured — a condition, not a cause. */
    MEMORY_PRESSURE,
    ENCODER_BOUND,
    TRACKER_WAIT,

    /** A measured back-buffer wait explains the slow frame; the present path is the limit. */
    PRESENT_LIMITED,
    UNKNOWN
}

/** Reusable input holder so per-frame attribution allocates nothing. */
class AttributionInputs {
    var frameIntervalMs: Float = Float.NaN
    var cpuDrawMs: Float = Float.NaN
    var gpuMs: Float = Float.NaN
    var cadenceMs: Float = Float.NaN
    var thermalStatus: Int = 0
    var isMemoryPressured: Boolean = false

    /** Whether `/proc/vmstat` reclaim counters were readable — never assume `false` means "measured". */
    var reclaimAvailability: MetricAvailability = MetricAvailability.UNAVAILABLE
    var isUnderReclaim: Boolean = false
    var encoderDrainMs: Float = Float.NaN
    var trackerAgeMs: Float = Float.NaN

    /**
     * Back-buffer acquisition p95, measured over the same 120-sample window as the frame interval.
     * `NaN`/`UNAVAILABLE` means the wait was not measured, never zero.
     */
    var bufferAcquireMs: Float = Float.NaN
    var bufferAcquireAvailability: MetricAvailability = MetricAvailability.UNAVAILABLE

    /**
     * Best-effort present/queue wait p95: the wall-clock gap between the end of one `onDrawFrame` and
     * the start of the next, i.e. time the GL thread spent outside the frame (typically blocked in
     * `eglSwapBuffers`/`queueBuffer`). `NaN`/`UNAVAILABLE` means it was not measured, never zero.
     */
    var presentWaitMs: Float = Float.NaN
    var presentWaitAvailability: MetricAvailability = MetricAvailability.UNAVAILABLE

    fun reset() {
        frameIntervalMs = Float.NaN
        cpuDrawMs = Float.NaN
        gpuMs = Float.NaN
        cadenceMs = Float.NaN
        thermalStatus = 0
        isMemoryPressured = false
        reclaimAvailability = MetricAvailability.UNAVAILABLE
        isUnderReclaim = false
        encoderDrainMs = Float.NaN
        trackerAgeMs = Float.NaN
        bufferAcquireMs = Float.NaN
        bufferAcquireAvailability = MetricAvailability.UNAVAILABLE
        presentWaitMs = Float.NaN
        presentWaitAvailability = MetricAvailability.UNAVAILABLE
    }
}
