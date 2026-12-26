package com.example.engine.debug

import java.util.Arrays

/**
 * Category 9 Phase 0 — instrumentation support types.
 *
 * Phase 0 is deliberately **telemetry-only**: nothing in this package feeds a governor decision, and
 * no rendering behaviour changes. The governor's policy inputs stay exactly as they were, so a
 * Phase-0 build must produce byte-identical output to a Phase-0-free build.
 */

/**
 * How a reported metric was obtained. Every Phase-0 metric carries one of these so a reader can never
 * mistake a modelled byte count for a measured one, or read a missing value as zero.
 *
 *  - [MEASURED]    — read from the platform/GPU/driver for this run.
 *  - [ESTIMATED]   — derived from the engine's own model of its allocations, or inferred from a
 *                    proxy signal. Directionally useful, not authoritative.
 *  - [UNAVAILABLE] — the capability is absent or gated off on this device/context. Not zero.
 */
enum class MetricAvailability {
    MEASURED,
    ESTIMATED,
    UNAVAILABLE;

    val isReportable: Boolean get() = this != UNAVAILABLE
}

/**
 * Fixed-capacity rolling window over `float` samples with percentile queries.
 *
 * Zero allocation after construction: samples land in a pre-allocated ring and percentile queries
 * sort a pre-allocated scratch array in place. Safe to call once per frame from the GL thread.
 *
 * Not internally synchronised — each owner is single-threaded (the GL render thread).
 */
class RollingStats(capacity: Int) {

    private val values = FloatArray(capacity)
    private val sortedScratch = FloatArray(capacity)
    private var head = 0
    private var count = 0
    private var sum = 0.0

    val size: Int get() = count
    val isEmpty: Boolean get() = count == 0

    fun reset() {
        head = 0
        count = 0
        sum = 0.0
    }

    fun add(value: Float) {
        if (!value.isFinite()) return
        if (count == values.size) {
            sum -= values[head]
        } else {
            count++
        }
        values[head] = value
        sum += value
        head = (head + 1) % values.size
    }

    val mean: Float get() = if (count == 0) Float.NaN else (sum / count).toFloat()

    val max: Float
        get() {
            if (count == 0) return Float.NaN
            var m = values[0]
            for (i in 1 until count) {
                if (values[i] > m) m = values[i]
            }
            return m
        }

    /**
     * Percentile in `[0,1]` using **nearest-rank** on the sorted window — i.e. the smallest sample
     * whose rank covers `fraction`, not a linear interpolation between neighbours. Nearest-rank is the
     * standard definition for latency percentiles and, unlike interpolation, needs no extra arithmetic
     * and cannot report a value no sample actually took.
     *
     * Returns [Float.NaN] when empty, so callers must treat "no data" distinctly from "zero".
     */
    fun percentile(fraction: Float): Float {
        if (count == 0) return Float.NaN
        System.arraycopy(values, 0, sortedScratch, 0, count)
        Arrays.sort(sortedScratch, 0, count)
        val rank = kotlin.math.ceil(fraction.coerceIn(0f, 1f) * count.toFloat()).toInt()
        return sortedScratch[(rank - 1).coerceIn(0, count - 1)]
    }

    fun p50(): Float = percentile(0.50f)
    fun p95(): Float = percentile(0.95f)
    fun p99(): Float = percentile(0.99f)
}

/**
 * Category 9 WS-3 — rolling window bounded in **both** sample count and elapsed time.
 *
 * A fixed 120-sample window is ~2 s at 58 FPS but ~12 s at 10 FPS: at low frame rates a 2 s report
 * describes the previous filter as much as the current one, and a p95 stays contaminated long after
 * the load has gone. Samples older than [windowNs] are evicted on the next [add], so the percentiles
 * always describe at most the last [windowNs] of samples (and never more than `capacity` samples).
 *
 * Percentiles use the same nearest-rank definition as [RollingStats]. Zero allocation after
 * construction. Not internally synchronised — the owner serialises access.
 */
class TimedRollingStats(capacity: Int, val windowNs: Long) {

    private val values = FloatArray(capacity)
    private val timestamps = LongArray(capacity)
    private val sortedScratch = FloatArray(capacity)
    private var head = 0
    private var count = 0
    private var sum = 0.0

    val size: Int get() = count
    val isEmpty: Boolean get() = count == 0

    fun reset() {
        head = 0
        count = 0
        sum = 0.0
    }

    fun add(value: Float, nowNs: Long) {
        if (!value.isFinite()) return
        evict(nowNs)
        if (count == values.size) {
            sum -= values[head]
        } else {
            count++
        }
        values[head] = value
        timestamps[head] = nowNs
        sum += value
        head = (head + 1) % values.size
    }

    /** Drops samples whose timestamp is older than `nowNs - windowNs`. */
    fun evict(nowNs: Long) {
        if (windowNs <= 0L) return
        val cutoff = nowNs - windowNs
        while (count > 0) {
            val oldest = (head - count + values.size) % values.size
            if (timestamps[oldest] < cutoff) {
                sum -= values[oldest]
                count--
            } else {
                break
            }
        }
    }

    private fun indexAt(i: Int): Int = (head - count + i + values.size) % values.size

    val mean: Float get() = if (count == 0) Float.NaN else (sum / count).toFloat()

    val max: Float
        get() {
            if (count == 0) return Float.NaN
            var m = values[indexAt(0)]
            for (i in 1 until count) {
                val v = values[indexAt(i)]
                if (v > m) m = v
            }
            return m
        }

    fun percentile(fraction: Float): Float {
        if (count == 0) return Float.NaN
        for (i in 0 until count) sortedScratch[i] = values[indexAt(i)]
        Arrays.sort(sortedScratch, 0, count)
        val rank = kotlin.math.ceil(fraction.coerceIn(0f, 1f) * count.toFloat()).toInt()
        return sortedScratch[(rank - 1).coerceIn(0, count - 1)]
    }

    fun p50(): Float = percentile(0.50f)
    fun p95(): Float = percentile(0.95f)
    fun p99(): Float = percentile(0.99f)
}
