package com.example

import com.example.engine.render.FrameIntervalEstimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Category 9 W1 — frame-signal integrity.
 *
 * The governor's overload signal is this estimate. The defect these tests lock out was measured on
 * device: the app reported `frameIntervalMs p95 = 16.72 ms` and `missedVsyncRatio = 0.02` while the
 * Perfetto trace for the same session showed `Xelvic#frame` p95 = 24.36 ms, gap p95 = 50.18 ms,
 * 168/1431 frames missing vsync, and a 125.29 ms worst frame.
 *
 * Root cause: the normalised vsync term advances by exactly one display period no matter how late the
 * frame actually was, so any frame spanning one-to-two vsync periods collapsed onto the period; and
 * `minOf` selected it over the honest GL delta. These tests run headless.
 */
class FrameIntervalEstimatorUnitTest {

    /** One 60 Hz vsync period, held in exact nanoseconds so the synthetic clock is not truncated. */
    private val vsyncPeriodNs = 16_690_000L
    private val vsyncPeriodMs = 16.69f

    private val t0 = 1_000_000_000L

    /**
     * A steady 60 Hz loop whose vsync cadence matches must report the cadence. Both estimates agree
     * here, so this pins that neither the fix nor its absence disturbs the healthy case.
     */
    @Test
    fun steadySixtyHertzIsReportedUnchanged() {
        val estimator = FrameIntervalEstimator()
        var vsync = t0
        estimator.seedVsync(vsync)
        var reported = 0f
        repeat(10) {
            vsync += vsyncPeriodNs
            reported = estimator.estimate(vsync, vsyncPeriodMs, hasPreviousFrame = true)
        }
        assertEquals(vsyncPeriodMs.toDouble(), reported.toDouble(), 0.001)
    }

    /**
     * The regression. A frame that runs long while the vsync timestamp advances only one period must
     * report the *observed* cost, not the period. On a 60 Hz panel this is the 16.7–33.4 ms band, which
     * is exactly where the device's frames lived (`Xelvic#frame` p50 13.85 ms, p95 24.36 ms).
     */
    @Test
    fun lateFrameReportsObservedCostNotTheDisplayPeriod() {
        val estimator = FrameIntervalEstimator()
        var vsync = t0
        estimator.seedVsync(vsync)

        // One vsync period elapses in timestamp terms, but the frame actually took 20 ms.
        vsync += vsyncPeriodNs
        val reported = estimator.estimate(vsync, glDeltaMs = 20f, hasPreviousFrame = true)

        assertEquals(
            "a 20 ms frame must be reported as 20 ms, not the display period",
            20.0, reported.toDouble(), 0.001
        )
    }

    /** The same, across the whole band the device data exposed. */
    @Test
    fun progressivelyLateFramesAreAllReportedHonestly() {
        for (observedMs in listOf(16.69f, 18f, 22f, 25f, 33f, 48f, 125.29f)) {
            val estimator = FrameIntervalEstimator()
            var vsync = t0
            estimator.seedVsync(vsync)
            vsync += vsyncPeriodNs
            val reported = estimator.estimate(vsync, glDeltaMs = observedMs, hasPreviousFrame = true)
            assertEquals(
                "a $observedMs ms frame was misreported",
                observedMs.toDouble(), reported.toDouble(), 0.001
            )
        }
    }

    /**
     * The reason the normalisation exists must survive. A delayed Main-thread Choreographer callback
     * moves the vsync timestamp by the whole stall, but the GL thread kept drawing throughout — so the
     * estimate must stay at the true per-frame cost and must NOT report the stall, which would falsely
     * demote tracker cadence to 15 Hz.
     */
    @Test
    fun delayedMainThreadChoreographerDoesNotInflateTheInterval() {
        val estimator = FrameIntervalEstimator()
        estimator.seedVsync(t0)

        // Six further frames complete while no new vsync is consumed (the Main thread is stalled).
        repeat(6) {
            estimator.estimate(t0, glDeltaMs = vsyncPeriodMs, hasPreviousFrame = true)
        }
        // The stalled callback finally lands, 100 ms after the seeded vsync.
        val reported = estimator.estimate(
            vsyncNs = t0 + 100_000_000L,
            glDeltaMs = vsyncPeriodMs,
            hasPreviousFrame = true
        )

        assertTrue(
            "a stalled Main-thread callback must not inflate the interval to the stall duration (was $reported ms)",
            reported < 20f
        )
        assertEquals(vsyncPeriodMs.toDouble(), reported.toDouble(), 0.001)
    }

    /** Before any measured frame the vsync term is used directly — there is no delta to compare. */
    @Test
    fun firstFrameUsesTheVsyncTerm() {
        val estimator = FrameIntervalEstimator()
        estimator.seedVsync(t0)
        val reported = estimator.estimate(
            vsyncNs = t0 + vsyncPeriodNs,
            glDeltaMs = 999f,
            hasPreviousFrame = false
        )
        assertEquals(vsyncPeriodMs.toDouble(), reported.toDouble(), 0.001)
    }

    /** With no vsync yet, the observed delta is all there is. */
    @Test
    fun withoutAnyVsyncTheObservedDeltaIsReported() {
        val estimator = FrameIntervalEstimator()
        val reported = estimator.estimate(0L, glDeltaMs = 21.5f, hasPreviousFrame = true)
        assertEquals(21.5, reported.toDouble(), 0.001)
    }

    /** reset() drops the vsync baseline so the next estimate falls back to the observed delta. */
    @Test
    fun resetDropsTheVsyncBaseline() {
        val estimator = FrameIntervalEstimator()
        estimator.seedVsync(t0)
        estimator.reset()
        val reported = estimator.estimate(t0 + 500_000_000L, glDeltaMs = 19f, hasPreviousFrame = true)
        assertEquals(19.0, reported.toDouble(), 0.001)
    }

    /**
     * The invariant, over a synthetic run mixing steady frames, late frames and a long stall: whenever
     * a previous frame exists, the report is never below what the GL thread observed.
     */
    @Test
    fun reportedIntervalNeverUnderstatesTheObservedDelta() {
        val estimator = FrameIntervalEstimator()
        var vsync = t0
        estimator.seedVsync(vsync)
        val observed = listOf(
            16.69f, 16.69f, 16.7f, 20.1f, 24.4f, 16.69f, 33.4f, 41.0f, 16.69f, 16.69f, 16.69f, 125.29f
        )
        observed.forEach { delta ->
            // vsync advances by at most one period per frame, as observed on device.
            vsync += vsyncPeriodNs
            val reported = estimator.estimate(vsync, glDeltaMs = delta, hasPreviousFrame = true)
            assertEquals(
                "observed ${delta}ms but reported ${reported}ms",
                delta.toDouble(), reported.toDouble(), 0.001
            )
        }
    }
}
