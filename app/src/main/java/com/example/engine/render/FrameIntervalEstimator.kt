package com.example.engine.render

/**
 * Derives the frame-to-frame interval that the governor's overload signal consumes.
 *
 * Two independent estimates of the same quantity exist on the GL thread, and they fail in opposite
 * directions:
 *
 *  - **The observed GL delta** — elapsed time between consecutive frame starts. This is the direct
 *    observation and is never wrong, but on its own it is fired by any pause in the loop.
 *  - **The normalised vsync delta** — the Main-thread Choreographer's vsync spacing divided by the
 *    number of GL frames drawn in that span. This exists so a *delayed Main-thread Choreographer
 *    callback* never double-counts already-rendered GL frames and falsely demotes tracker cadence to
 *    15 Hz: if the Main thread stalls, the vsync timestamp jumps by the stall duration while the GL
 *    thread keeps drawing, so the division restores the true per-frame cost.
 *
 * The normalised term, however, **understates** whenever the GL thread is the slow one and the frame
 * spans between one and two vsync periods: the vsync timestamp advances by exactly one period no
 * matter how late the frame actually was, so a 20 ms frame on a 60 Hz panel yields 16.7 ms. Selecting
 * the smaller of the two (the historical behaviour) therefore erased precisely the band of real jank
 * that matters, and pinned the reported interval at the display period while real frames ran long.
 *
 * This estimator keeps the normalisation — it is what protects against the Main-thread stall — and
 * selects the **larger** of the two terms. The invariant that follows is the one the governor needs:
 * *the reported interval never understates the interval actually observed on the GL thread.*
 *
 * Pure and dependency-free by construction, so the invariant is testable headless.
 */
class FrameIntervalEstimator {

    /** Last Main-thread vsync timestamp already folded into an estimate; 0 until seeded. */
    private var lastConsumedVsyncNs: Long = 0L

    /** Frames drawn since that vsync was consumed. */
    private var glFramesSinceLastVsync: Int = 0

    /** Drops all state. The next estimate falls back to the observed GL delta. */
    fun reset() {
        lastConsumedVsyncNs = 0L
        glFramesSinceLastVsync = 0
    }

    /**
     * Seeds the vsync baseline at surface creation.
     *
     * Unlike [reset], this establishes a *starting point* even when the Choreographer has already
     * produced a timestamp, so the first frame after a surface is created is measured from that
     * timestamp rather than from nothing.
     */
    fun seedVsync(vsyncNs: Long) {
        lastConsumedVsyncNs = vsyncNs
        glFramesSinceLastVsync = 0
    }

    /**
     * Folds one frame into the estimate.
     *
     * @param vsyncNs latest Main-thread Choreographer frame time, or 0 when none is available yet.
     * @param glDeltaMs elapsed time since the previous frame start, or the caller's fallback.
     * @param hasPreviousFrame false before the first measured frame, when no delta is meaningful.
     * @return the frame interval to report, in milliseconds.
     */
    fun estimate(vsyncNs: Long, glDeltaMs: Float, hasPreviousFrame: Boolean): Float {
        if (vsyncNs > 0L && lastConsumedVsyncNs > 0L && vsyncNs > lastConsumedVsyncNs) {
            val rawVsyncDeltaMs = (vsyncNs - lastConsumedVsyncNs).toFloat() / 1_000_000f
            val spanFrames = (glFramesSinceLastVsync + 1).coerceAtLeast(1)
            val perFrameVsyncMs = rawVsyncDeltaMs / spanFrames.toFloat()
            lastConsumedVsyncNs = vsyncNs
            glFramesSinceLastVsync = 0
            return if (hasPreviousFrame) maxOf(perFrameVsyncMs, glDeltaMs) else perFrameVsyncMs
        }
        if (vsyncNs > 0L && lastConsumedVsyncNs == 0L) {
            lastConsumedVsyncNs = vsyncNs
            glFramesSinceLastVsync = 0
        } else {
            glFramesSinceLastVsync++
        }
        return glDeltaMs
    }
}
