package com.example.engine.debug

import android.os.Trace

/**
 * Category 9 Phase 0 — system-trace instrumentation (`android.os.Trace` → Perfetto/Systrace).
 *
 * Before Phase 0 the engine had **zero** trace sections: `Perfetto`/`atrace` appeared only inside
 * Category-8 gate *description strings*. This class adds the documented section set at the points
 * the reference names (analyze, YUV convert, face inference, smooth, render frame + per-pass, encoder
 * feed/drain, swap, thermal, latency).
 *
 * Design constraints:
 *  - **Zero allocation per section.** [begin]/[end] take pre-built `const val` names; the inline
 *    [sectioned] helper avoids a lambda allocation at the call site.
 *  - **Balanced.** A mismatch would corrupt the trace, so begin/end are counted and an unbalanced
 *    [end] is dropped rather than emitted.
 *  - **Gated.** When tracing is disabled the calls collapse to an `isEnabled()` check, which the
 *    reference documents as `< 1 %` overhead.
 *  - **Non-blocking.** `Trace` writes into the process's own ftrace buffer; it never waits on the
 *    GPU, the encoder or another thread.
 */
class FrameTracing(private val sink: TraceSink = AndroidTraceSink) {

    /**
     * Open-section depth **per thread**. `android.os.Trace` keeps a per-thread section stack, so a
     * single shared counter would let the analysis or encoder thread's sections drop the GL thread's
     * closes. The slot is allocated once per thread, never per frame.
     */
    private val depthByThread = object : ThreadLocal<IntArray>() {
        override fun initialValue(): IntArray = IntArray(1)
    }

    private val emittedCounter = java.util.concurrent.atomic.AtomicLong()

    /** Open sections on the calling thread. */
    val openSectionDepth: Int get() = depthByThread.get()!![0]

    /** Total sections emitted process-wide (test/diagnostic seam; not a per-frame cost). */
    val sectionsEmitted: Long get() = emittedCounter.get()

    val isEnabled: Boolean get() = sink.isEnabled()

    fun begin(name: String) {
        if (!sink.isEnabled()) return
        sink.beginSection(name)
        depthByThread.get()!![0]++
        emittedCounter.incrementAndGet()
    }

    fun end() {
        if (!sink.isEnabled()) return
        val depth = depthByThread.get()!!
        // Only ever close a section this thread actually opened.
        if (depth[0] <= 0) return
        sink.endSection()
        depth[0]--
    }

    /**
     * Runs [block] inside a named section. `inline` keeps this allocation-free at the call site; the
     * `try/finally` guarantees the section closes even if the block throws.
     */
    inline fun <T> sectioned(name: String, block: () -> T): T {
        begin(name)
        return try {
            block()
        } finally {
            end()
        }
    }

    fun resetCounters() {
        depthByThread.get()!![0] = 0
        emittedCounter.set(0L)
    }

    companion object {
        /**
         * The process-wide tracer used by the frame loop, the render graph, the perception pipeline and
         * the recorder. One instance so section nesting and the emitted count stay coherent across
         * threads. Matches the existing `LatencyProbe.shared` convention.
         */
        val shared: FrameTracing = FrameTracing()
    }
}

/** Indirection over `android.os.Trace` so instrumentation points are assertable off-device. */
interface TraceSink {
    fun isEnabled(): Boolean
    fun beginSection(name: String)

    /** Ends the most recently begun section. See [FrameTracing.begin] for the raw overload. */
    fun endSection()
}

object AndroidTraceSink : TraceSink {
    override fun isEnabled(): Boolean = Trace.isEnabled()
    override fun beginSection(name: String) = Trace.beginSection(name)
    override fun endSection() = Trace.endSection()
}

/**
 * The documented Phase-0 section names. `const` so callers pass a constant, never a built string.
 */
object FrameTraceSections {
    const val FRAME = "Xelvic#frame"
    const val ANALYZE = "Xelvic#analyze"
    const val YUV_CONVERT = "Xelvic#yuvConvert"
    const val FACE_INFERENCE = "Xelvic#faceInference"
    const val SMOOTH = "Xelvic#smooth"
    const val RENDER_FRAME = "Xelvic#renderFrame"
    const val ENCODE_FEED = "Xelvic#encodeFeed"
    const val ENCODE_DRAIN = "Xelvic#encodeDrain"
    const val SWAP = "Xelvic#swap"
    const val THERMAL = "Xelvic#thermal"
    const val LATENCY = "Xelvic#latency"

    /** `Xelvic#pass:<id>` — the per-pass section prefix (see [passSection]). */
    const val PASS_PREFIX = "Xelvic#pass:"

    private val PASS_CACHE = HashMap<String, String>(32)

    /**
     * Interns the per-pass section name so a steady pass graph emits a constant string and allocates
     * nothing after the first frame. Bounded by the number of distinct pass ids in a package.
     */
    fun passSection(passId: String): String = PASS_CACHE.getOrPut(passId) { PASS_PREFIX + passId }
}

/**
 * Emits a Perfetto trace config for the documented capture.
 *
 * The reference specifies the `game` trace category set and a **10 MB per CPU core** buffer with
 * contiguity. This generates that config in Perfetto's text-proto form for use with the `perfetto` CLI
 * or `record_android_trace`.
 *
 * **`atrace_apps` must name the host application's real package id.** Without it the capture contains
 * only kernel/system tracks and **none** of the engine's `Trace.beginSection` spans — `Xelvic#frame`,
 * `Xelvic#renderFrame`, `Xelvic#pass:*` and the rest simply do not appear, which silently defeats the
 * whole point of the capture. The package is therefore a required parameter rather than a baked-in
 * literal, so the engine stays host-agnostic and the caller supplies runtime truth
 * (`Context.packageName`).
 *
 * The canonical generated artefact is `tools/perfetto_phase0.cfg`, which a unit test asserts is
 * byte-identical to [build] for [REFERENCE_CORE_COUNT]; changing this generator without regenerating
 * that file fails the test.
 *
 * [GENERATED, NOT YET DEVICE-VERIFIED] The config is produced and unit-tested as text; it has not been
 * run through a capture session on a physical device (see the Phase-0 report's limitations).
 */
object PerfettoConfig {

    /** The reference's documented category set for game/real-time traces. */
    val GAME_CATEGORIES = listOf(
        "sched", "freq", "idle", "am", "wm", "gfx", "view", "sync", "binder_driver", "hal", "dalvik"
    )

    /**
     * Categories the reference set does not cover but the queue-stall analysis needs.
     *
     * The reference set shows the app *waiting* in `dequeueBuffer` but not what SurfaceFlinger was
     * doing with the buffers meanwhile. On device 2 the GL thread blocked there for 9.62 ms on average —
     * 66 % of the frame section, with 61.8 % of dequeues between 8 and 16.69 ms — across a four-slot
     * queue, and the trace could say neither whether SurfaceFlinger was composing late, holding buffers
     * for GPU work, nor releasing them late. SurfaceFlinger's own slices carry that answer, which is why
     * this is additive to the reference set rather than a change to it.
     */
    val DIAGNOSTIC_CATEGORIES = listOf("surfaceflinger")

    /** Every category the generated config requests: the reference set, then the diagnostics. */
    val ALL_CATEGORIES: List<String> = GAME_CATEGORIES + DIAGNOSTIC_CATEGORIES

    const val MB_PER_CORE = 10

    /** Capture window. The audit's soak protocol uses 30 s windows at t = 0/2/5/8/10 min. */
    const val DEFAULT_DURATION_MS = 30_000

    /**
     * Core count that `tools/perfetto_phase0.cfg` is generated for. Eight is a representative
     * mid-range/current device; on a device with a different core count, call [build] with the real
     * value (`Runtime.getRuntime().availableProcessors()`) instead of editing the file.
     */
    const val REFERENCE_CORE_COUNT = 8

    /** Kernel ftrace buffer, sized independently of the userspace ring buffer. */
    private const val FTRACE_BUFFER_KB = 8_192

    private const val DRAIN_PERIOD_MS = 250

    /**
     * With `write_into_file` set but no flush period, Perfetto holds the whole trace in memory and
     * reports `config_write_into_file_no_flush`; an aborted or crashed session then loses the capture
     * entirely. One second is frequent enough to bound the loss and cheap enough to ignore.
     *
     * The field is a **top-level** `TraceConfig` field and is emitted there, outside every message.
     * Placing it inside `buffers { }` is not merely ignored: the textproto parser rejects the file on
     * device, which fails the capture before it starts. That placement was tried and failed on device.
     */
    private const val FLUSH_PERIOD_MS = 1_000

    /** The userspace ring buffer size in KiB: `MB_PER_CORE * cores`. */
    fun bufferSizeKb(cpuCores: Int): Int = MB_PER_CORE * 1024 * cpuCores.coerceAtLeast(1)

    fun build(
        cpuCores: Int,
        appPackage: String,
        durationMs: Int = DEFAULT_DURATION_MS
    ): String {
        val cores = cpuCores.coerceAtLeast(1)
        return buildString(1024) {
            appendLine("# Xelvic Category 9 Phase 0 trace config.")
            appendLine("# Generated by com.example.engine.debug.PerfettoConfig.build(")
            appendLine("#   cpuCores = $cores, appPackage = \"$appPackage\", durationMs = $durationMs)")
            appendLine("# Do not hand-edit: a unit test asserts this file matches the generator.")
            appendLine("# Push with:  adb push tools/perfetto_phase0.cfg /data/local/tmp/perfetto.cfg")
            appendLine("# Capture   :  adb shell perfetto --txt -c /data/local/tmp/perfetto.cfg \\")
            appendLine("#                -o /data/misc/perfetto-traces/run.pftrace")
            appendLine("buffers {")
            appendLine("  size_kb: ${bufferSizeKb(cores)}")
            appendLine("  fill_policy: RING_BUFFER")
            appendLine("}")
            // Top-level TraceConfig field — must sit outside every message. See FLUSH_PERIOD_MS.
            appendLine("flush_period_ms: $FLUSH_PERIOD_MS")
            appendLine("data_sources {")
            appendLine("  config {")
            appendLine("    name: \"linux.ftrace\"")
            appendLine("    target_buffer: 0")
            appendLine("    ftrace_config {")
            // `atrace_categories` is a repeated field: Perfetto expects one occurrence per category.
            // Concatenating them onto a single line ("sched" "freq" ...) is not a valid repeated-field
            // encoding — it parses into one nonsensical category name, so the capture traces nothing
            // the engine asked for and nothing fails. That is the same silent-failure class as the
            // hardcoded `atrace_apps` this file already guards against.
            for (category in ALL_CATEGORIES) {
                appendLine("      atrace_categories: \"$category\"")
            }
            // Required for the engine's own Trace.beginSection spans to be captured at all.
            appendLine("      atrace_apps: \"$appPackage\"")
            appendLine("      ftrace_events: \"sched/sched_switch\"")
            appendLine("      ftrace_events: \"sched/sched_waking\"")
            appendLine("      ftrace_events: \"power/cpu_frequency\"")
            appendLine("      ftrace_events: \"power/cpu_idle\"")
            appendLine("      ftrace_events: \"kmem/mm_page_alloc\"")
            appendLine("      buffer_size_kb: $FTRACE_BUFFER_KB")
            appendLine("      drain_period_ms: $DRAIN_PERIOD_MS")
            appendLine("    }")
            appendLine("  }")
            appendLine("}")
            appendLine("duration_ms: $durationMs")
            appendLine("write_into_file: true")
        }
    }
}
