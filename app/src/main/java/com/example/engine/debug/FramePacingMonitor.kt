package com.example.engine.debug

/**
 * Category 9 Phase 0 — display cadence, jank and frame-pacing telemetry.
 *
 * The reference describes the failure mode precisely: "a frame starting a few ms late misses the
 * display window and waits a full period (33 ms at 30 FPS)", and warns that an overstuffed buffer
 * makes pending-buffer draws oscillate 1↔2. Before Phase 0 the engine had none of this: no
 * `FrameMetrics`, no `eglSwapInterval`, no display-cadence estimate. The governor's frame signal was a
 * Choreographer-derived interval with no notion of what cadence the panel was actually running at —
 * which is why a healthy 30 Hz device reads ≈33 ms and can never accumulate the 34 ms promotion
 * headroom.
 *
 * Two honest limitations, both surfaced rather than hidden:
 *  - **Pending-buffer oscillation is [MetricAvailability.UNAVAILABLE].** `GLSurfaceView` exposes no
 *    buffer-queue depth, so the reference's 1↔2 oscillation cannot be measured from here at all. It is
 *    not reported as a proxy.
 *  - **Cadence is [MetricAvailability.ESTIMATED]** until at least two distinct vsync timestamps have
 *    been observed, because a single interval cannot distinguish a dropped frame from a slower panel.
 */
class FramePacingMonitor(
    capacity: Int = 120,
    /** WS-3: interval percentiles are bounded in time as well as samples. */
    statsWindowNs: Long = 1_500_000_000L
) {

    private val intervals = TimedRollingStats(capacity, statsWindowNs)

    /**
     * Per-frame miss flags for the same window the interval percentiles use. A **cumulative** miss
     * count would be dominated by the session's lifetime denominator and would barely move during a
     * spike — on device 2 the ratio drifted only 0.02 → 0.04 while frame p95 reached 108 ms, because
     * ~218 misses were diluted across ~9,900 frames. Windowed, the same event reads ~0.22.
     */
    private val missFlags = BooleanArray(capacity)
    private var missHead = 0
    private var missFilled = 0
    private var missedInWindow = 0

    /** Distinct vsync timestamps seen, used to estimate the panel period. */
    private var lastVsyncNs: Long = -1L
    private var cadenceNs: Long = -1L
    private var vsyncSamples: Int = 0

    /** Misses in the current window — the same window [frameIntervalP95] is computed over. */
    var windowedMissedVsyncCount: Int = 0
        private set

    var frameCount: Long = 0L
        private set

    /** Total misses since [reset]; kept for soak-level reporting, not for spike detection. */
    var missedVsyncCount: Long = 0L
        private set

    /**
     * Records one frame interval from the Choreographer vsync timestamp.
     *
     * @param frameIntervalMs interval actually elapsed between the two vsyncs the frame spans.
     * @param vsyncTimestampNs the raw vsync timestamp, used only to estimate the panel period.
     * @param nowNs elapsed-realtime timestamp used to age samples out of the time-bounded window.
     */
    fun recordFrame(frameIntervalMs: Float, vsyncTimestampNs: Long, nowNs: Long = vsyncTimestampNs) {
        intervals.add(frameIntervalMs, if (nowNs > 0L) nowNs else 0L)
        frameCount++

        if (vsyncTimestampNs > 0L && vsyncTimestampNs != lastVsyncNs) {
            if (lastVsyncNs > 0L) {
                val delta = vsyncTimestampNs - lastVsyncNs
                if (delta > 0L) {
                    // Track the *minimum* observed vsync spacing: a missed frame inflates a delta, and
                    // the panel period is the smallest spacing the display actually produces.
                    cadenceNs = if (cadenceNs <= 0L) delta else minOf(cadenceNs, delta)
                    vsyncSamples++
                }
            }
            lastVsyncNs = vsyncTimestampNs
        }

        val cadence = cadenceMs
        val isMiss = cadence.isFinite() && cadence > 0f && frameIntervalMs > cadence * MISS_FACTOR
        if (isMiss) missedVsyncCount++

        // Evict the oldest flag before overwriting it, so the window count tracks the window exactly.
        if (missFlags[missHead]) missedInWindow--
        missFlags[missHead] = isMiss
        if (isMiss) missedInWindow++
        missHead = (missHead + 1) % missFlags.size
        if (missFilled < missFlags.size) missFilled++
        windowedMissedVsyncCount = missedInWindow
    }

    /** Estimated display period in ms, or [Float.NaN] before two distinct vsyncs are seen. */
    val cadenceMs: Float
        get() = if (cadenceNs <= 0L) Float.NaN else cadenceNs / 1_000_000.0f

    /** Effective display refresh in Hz, or [Float.NaN] before the cadence is known. */
    val displayHz: Float
        get() {
            val cadence = cadenceMs
            return if (cadence.isFinite() && cadence > 0f) 1000f / cadence else Float.NaN
        }

    val cadenceAvailability: MetricAvailability
        get() = if (vsyncSamples >= 2 && cadenceNs > 0L) {
            MetricAvailability.ESTIMATED
        } else {
            MetricAvailability.UNAVAILABLE
        }

    /**
     * The reference's pending-buffer 1↔2 oscillation. `GLSurfaceView` does not expose buffer-queue
     * depth, so this is permanently unavailable from the engine's position — recorded explicitly so it
     * is never silently read as "no oscillation".
     */
    val pendingBufferOscillationAvailability: MetricAvailability
        get() = MetricAvailability.UNAVAILABLE

    /**
     * Fraction of frames in the current window that missed a display window. Shares its window with
     * [frameIntervalP95], so a spike in one is visible in the other.
     */
    val missedVsyncRatio: Float
        get() = if (missFilled == 0) Float.NaN else missedInWindow.toFloat() / missFilled.toFloat()

    fun frameIntervalP50(): Float = intervals.p50()
    fun frameIntervalP95(): Float = intervals.p95()
    fun frameIntervalP99(): Float = intervals.p99()

    fun reset() {
        intervals.reset()
        missFlags.fill(false)
        missHead = 0
        missFilled = 0
        missedInWindow = 0
        windowedMissedVsyncCount = 0
        lastVsyncNs = -1L
        cadenceNs = -1L
        vsyncSamples = 0
        missedVsyncCount = 0L
        frameCount = 0L
    }

    private companion object {
        /** A frame is "missed" when its interval exceeds this multiple of the panel period. */
        const val MISS_FACTOR = 1.5f
    }
}
