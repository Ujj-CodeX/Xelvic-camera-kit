package com.example.engine.debug

/**
 * Category 9 Phase 0 — asynchronous GPU frame timing via `EXT_disjoint_timer_query`.
 *
 * The engine previously had **no** GPU timing of any kind: `drawCpuDurationMs` is CPU command-submission
 * time and cannot see a GPU-bound frame, and `PassExecutionRecord.durationMs` is likewise CPU-side.
 * The reference's threshold for a GPU-bound frame is a GPU completion time above 25 ms, which was
 * therefore unobservable.
 *
 * Hard requirements this class exists to satisfy:
 *  - **Non-blocking.** Results are read with the `_AVAILABLE` query only. There is no
 *    `glGetQueryObject` call that waits, and no `glFinish`. [endFrame] never stalls the pipeline.
 *  - **One frame late.** A result is only ever read from a *previous* frame's query, at the next
 *    [beginFrame]. Reading the current frame's query would require a stall by definition.
 *  - **Capability-gated.** When the extension is absent — or the driver advertises it but the context
 *    cannot create queries — every entry point is a no-op and [availability] stays [MetricAvailability.UNAVAILABLE].
 *    Absence is reported as absent, never as `0 ms`.
 *  - **Disjoint-aware.** A GPU clock reset invalidates every in-flight query's timestamps. Detected
 *    disjunctions discard the pending samples rather than reporting a garbage interval.
 *  - **Zero allocation per frame** after construction (fixed rings, no boxing).
 */
class GpuFrameTimer(
    private val backend: GpuTimerBackend,
    private val statsCapacity: Int = 120,
    private val pendingCapacity: Int = 4,
    /** WS-3: the GPU p95 window is bounded in time as well as samples (see [TimedRollingStats]). */
    statsWindowNs: Long = DEFAULT_STATS_WINDOW_NS
) {

    private val stats = TimedRollingStats(statsCapacity, statsWindowNs)

    /** In-flight query names (0 == empty slot). A query is "in flight" once ended, until read. */
    private val pending = IntArray(pendingCapacity)
    private var pendingCount = 0

    /** The query currently recording, or 0 when no frame is open. */
    private var activeQuery: Int = 0

    private var supportedCache: Boolean? = null

    var lastGpuFrameMs: Float = Float.NaN
        private set

    var sampleCount: Long = 0L
        private set

    var disjointDiscardCount: Long = 0L
        private set

    /** Queries the driver had not finished by the time we polled; they are dropped, not waited on. */
    var abandonedCount: Long = 0L
        private set

    val isSupported: Boolean
        get() {
            val cached = supportedCache
            if (cached != null) return cached
            val detected = try {
                backend.isSupported()
            } catch (_: Throwable) {
                false
            }
            supportedCache = detected
            return detected
        }

    val availability: MetricAvailability
        get() = if (!isSupported || sampleCount == 0L) MetricAvailability.UNAVAILABLE else MetricAvailability.MEASURED

    /**
     * Opens a GPU timer for this frame. Also drains any completed results from earlier frames — this
     * is the only place results are read, which is what keeps the read off the critical path.
     */
    fun beginFrame(nowNs: Long = Long.MIN_VALUE) {
        if (!isSupported) return
        poll(nowNs)
        if (activeQuery != 0) return
        val id = try {
            backend.genQuery()
        } catch (_: Throwable) {
            0
        }
        if (id == 0) return
        try {
            backend.beginQuery(id)
            activeQuery = id
        } catch (_: Throwable) {
            safeDelete(id)
        }
    }

    /** Closes this frame's timer and files it as a pending result for a later frame to read. */
    fun endFrame() {
        val id = activeQuery
        if (id == 0) return
        activeQuery = 0
        try {
            backend.endQuery(id)
        } catch (_: Throwable) {
            safeDelete(id)
            return
        }
        if (pendingCount < pending.size) {
            pending[pendingCount++] = id
        } else {
            // Pending buffer full: the oldest result was never read, so drop it rather than grow.
            safeDelete(pending[0])
            System.arraycopy(pending, 1, pending, 0, pending.size - 1)
            pending[pending.size - 1] = id
            abandonedCount++
        }
    }

    /**
     * Reads every completed pending result without waiting: `isResultAvailable` first, and only the
     * completed ones are read back. Disjoint results are discarded in bulk.
     */
    fun poll(nowNs: Long = Long.MIN_VALUE) {
        if (!isSupported) return
        if (isDisjoint()) {
            discardPending()
            return
        }
        while (pendingCount > 0) {
            val id = pending[0]
            val ready = try {
                backend.isResultAvailable(id)
            } catch (_: Throwable) {
                false
            }
            if (!ready) break
            val ns = try {
                backend.resultNs(id)
            } catch (_: Throwable) {
                -1L
            }
            safeDelete(id)
            System.arraycopy(pending, 1, pending, 0, pendingCount - 1)
            pending[pendingCount - 1] = 0
            pendingCount--
            if (ns >= 0L) {
                val ms = ns / 1_000_000.0f
                lastGpuFrameMs = ms
                // No timestamp supplied (headless callers/tests): record at 0 so the window behaves
                // as a pure sample-count window until a clock is threaded through.
                stats.add(ms, if (nowNs == Long.MIN_VALUE) 0L else nowNs)
                sampleCount++
            }
        }
    }

    private fun isDisjoint(): Boolean = try {
        backend.isDisjoint()
    } catch (_: Throwable) {
        false
    }

    private fun discardPending() {
        var discarded = 0
        for (i in 0 until pendingCount) {
            if (pending[i] != 0) {
                safeDelete(pending[i])
                discarded++
            }
            pending[i] = 0
        }
        pendingCount = 0
        if (activeQuery != 0) {
            safeDelete(activeQuery)
            activeQuery = 0
        }
        if (discarded > 0) disjointDiscardCount += discarded
    }

    private fun safeDelete(id: Int) {
        try {
            backend.deleteQuery(id)
        } catch (_: Throwable) {
        }
    }

    /** Queries closed but not yet read — the results in flight. Diagnostic/test seam. */
    val pendingResultCount: Int get() = pendingCount

    /**
     * WS-3 epoch boundary: clears the rolling sample window and its availability. In-flight queries
     * are left alone so the GL state machine is untouched by a telemetry epoch change.
     */
    fun resetStats() {
        stats.reset()
        sampleCount = 0L
        lastGpuFrameMs = Float.NaN
    }

    fun gpuFrameMsP50(): Float = stats.p50()
    fun gpuFrameMsP95(): Float = stats.p95()

    /** Releases an in-flight query at teardown so a context switch cannot leak a query name. */
    fun release() {
        if (activeQuery != 0) {
            safeDelete(activeQuery)
            activeQuery = 0
        }
        pendingCount = 0
        for (i in pending.indices) pending[i] = 0
        stats.reset()
    }

    companion object {
        /** Default time bound for the GPU frame-time window (matches Phase0Telemetry). */
        const val DEFAULT_STATS_WINDOW_NS = 1_500_000_000L
    }
}

/**
 * The GPU timer's platform surface. Kept behind an interface so the timer's state machine —
 * asynchronous read, one-frame-late semantics, disjoint discard, capability gating — is unit-testable
 * on a headless JVM where no GL context exists.
 */
interface GpuTimerBackend {
    /** True when `EXT_disjoint_timer_query` is present *and* the current context can create queries. */
    fun isSupported(): Boolean

    fun genQuery(): Int
    fun deleteQuery(queryId: Int)
    fun beginQuery(queryId: Int)
    fun endQuery(queryId: Int)

    /** Non-waiting availability check (`GL_QUERY_RESULT_AVAILABLE`). Must never block. */
    fun isResultAvailable(queryId: Int): Boolean

    /** Elapsed nanoseconds for a completed query. */
    fun resultNs(queryId: Int): Long

    /** True when the GPU clock was reset, invalidating in-flight timestamps. May reset on read. */
    fun isDisjoint(): Boolean
}
