package com.example.engine.debug

import android.util.Log
import com.example.engine.capture.FrameClock

/**
 * Category 9 Phase 0 — instrumentation hub.
 *
 * Composes the Phase-0 instruments behind one per-frame entry point and one report. **Nothing here is
 * a policy input.** Phase 0 exists to make the bottleneck visible; feeding these signals into the
 * governor's thresholds is explicitly Phase 1+ work, so a Phase-0 build must behave identically to a
 * build without it. The one connection to the governor is read-only and diagnostic:
 * [bytesSnapshot] reads `RtPool`/`TextureCache` sizes for the engine-owned estimate.
 *
 * All timestamps are [FrameClock.elapsedRealtimeNs] — one monotonic domain throughout, so every value
 * in a report is directly comparable and none of them can be skewed by a wall-clock change.
 *
 * Overhead discipline: the per-frame path does no allocation beyond what the instruments already
 * pre-allocate, reads no PSS (rate-limited to ~1 Hz) and never blocks on the GPU (results are read one
 * frame late via a non-waiting availability check).
 */
class Phase0Telemetry(
    gpuTimerBackend: GpuTimerBackend,
    memoryBackend: ProcessMemoryBackend,
    /**
     * Shared by default: the render graph, perception pipeline and recorder emit sections through the
     * same instance so nesting and the emitted count stay coherent across threads. Inject a private
     * instance with a fake [TraceSink] to assert instrumentation points off-device.
     */
    val tracing: FrameTracing = FrameTracing.shared,
    engineRenderTargetBytes: () -> Long = { 0L },
    engineTextureBytes: () -> Long = { 0L },
    private val clock: () -> Long = { FrameClock.elapsedRealtimeNs() },
    private val attributionIntervalMs: Long = 500L,
    /**
     * Host application's package id, used only to generate the Perfetto config. Supplied by the caller
     * (`Context.packageName`) so the engine holds no host-specific literal.
     */
    val appPackage: String = "",
    /** Device core count, used to size the Perfetto buffer (10 MB per core). */
    val cpuCores: Int = Runtime.getRuntime().availableProcessors(),
    /**
     * Diagnostic logging gate. Defaults to `false` so tests are quiet and the engine carries no build
     * dependency; the render view enables it for debug builds. When on, the hub emits one
     * [report] line set to logcat every [logIntervalMs] — never per frame.
     */
    isLoggingEnabled: Boolean = false,
    private val logIntervalMs: Long = DEFAULT_LOG_INTERVAL_MS,
    /** Sink for the periodic report. Injectable so the gating/rate-limiting is assertable off-device. */
    private val logSink: (String) -> Unit = { Log.i(TAG, it) },
    cpuCapacity: Int = 120
) {

    /** Whether the periodic logcat report is active. */
    @Volatile
    var isLoggingEnabled: Boolean = isLoggingEnabled

    private var lastLogNs: Long = Long.MIN_VALUE
    private var perfettoConfigLogged: Boolean = false

    val gpu = GpuFrameTimer(gpuTimerBackend)
    val memory = ProcessMemorySampler(memoryBackend, engineRenderTargetBytes, engineTextureBytes)
    val activation = ActivationTimer(clock)
    val pacing = FramePacingMonitor()

    private val cpuFrameStats = RollingStats(cpuCapacity)
    private val attributionInputs = AttributionInputs()

    /** Measured CPU frame-processing time (FPT) for the most recent frame, in ms. */
    var lastCpuFrameMs: Float = Float.NaN
        private set

    var frameCount: Long = 0L
        private set

    private var lastAttributionNs: Long = Long.MIN_VALUE

    val attributor = BottleneckAttributor()

    /** Opens the frame's trace section and GPU timer. Cheap and non-blocking. */
    fun onFrameStart(nowNs: Long = clock()) {
        tracing.begin(FrameTraceSections.FRAME)
        gpu.beginFrame()
    }

    /**
     * Closes the frame: records pacing, the CPU frame-processing time, samples memory at its own
     * cadence, files the GPU timer for a later frame to read, and refreshes attribution.
     */
    fun onFrameEnd(
        frameIntervalMs: Float,
        cpuFrameMs: Float,
        vsyncTimestampNs: Long,
        thermalStatus: Int,
        memoryPressured: Boolean,
        encoderDrainMs: Float = Float.NaN,
        trackerAgeMs: Float = Float.NaN,
        nowNs: Long = clock()
    ) {
        frameCount++

        if (cpuFrameMs.isFinite()) {
            lastCpuFrameMs = cpuFrameMs
            cpuFrameStats.add(cpuFrameMs)
        }
        pacing.recordFrame(frameIntervalMs, vsyncTimestampNs)
        gpu.endFrame()
        memory.maybeSample(nowNs)

        if (lastAttributionNs == Long.MIN_VALUE ||
            nowNs - lastAttributionNs >= attributionIntervalMs * 1_000_000L
        ) {
            lastAttributionNs = nowNs
            attributionInputs.frameIntervalMs = pacing.frameIntervalP95()
            attributionInputs.cpuDrawMs = cpuFrameStats.p95()
            attributionInputs.gpuMs = gpu.gpuFrameMsP95()
            attributionInputs.cadenceMs = pacing.cadenceMs
            attributionInputs.thermalStatus = thermalStatus
            attributionInputs.isMemoryPressured = memoryPressured
            attributionInputs.isUnderReclaim = memory.isUnderMemoryReclaim
            attributionInputs.encoderDrainMs = encoderDrainMs
            attributionInputs.trackerAgeMs = trackerAgeMs
            attributor.attribute(attributionInputs)
        }

        tracing.end()
        maybeLog(nowNs)
    }

    /**
     * Emits the telemetry report to logcat at most once per [logIntervalMs].
     *
     * Gated on [isLoggingEnabled] and rate-limited rather than emitted per frame: [report] builds
     * strings and formats floats, which must never happen 60 times a second. At the default 2 s cadence
     * the cost is nil and the output is still dense enough to correlate against a Perfetto capture.
     *
     * The Perfetto config is emitted once, first, so a device-verification capture has the exact config
     * for that device's core count in the same log stream as the measurements it produced.
     */
    private fun maybeLog(nowNs: Long) {
        if (!isLoggingEnabled) return
        if (lastLogNs != Long.MIN_VALUE && nowNs - lastLogNs < logIntervalMs * 1_000_000L) return
        lastLogNs = nowNs
        try {
            if (!perfettoConfigLogged) {
                perfettoConfigLogged = true
                val config = perfettoConfig()
                if (config.isNotEmpty()) {
                    logSink("Perfetto config for this device ($cpuCores cores):\n$config")
                }
            }
            logSink(report())
        } catch (_: Throwable) {
            // Logging must never be able to break a frame.
        }
    }

    /** The Perfetto trace config sized for this device, naming the host package for `atrace_apps`. */
    fun perfettoConfig(): String =
        if (appPackage.isEmpty()) {
            ""
        } else {
            PerfettoConfig.build(cpuCores = cpuCores, appPackage = appPackage)
        }

    /** CPU frame-processing time percentiles (the reference's FPT, measured CPU-side). */
    fun cpuFrameMsP50(): Float = cpuFrameStats.p50()
    fun cpuFrameMsP95(): Float = cpuFrameStats.p95()

    /**
     * Per-metric availability, so a reader can tell a measured figure from a modelled one and from a
     * capability this device does not have.
     */
    fun availabilityReport(): List<Pair<String, MetricAvailability>> = listOf(
        "cpuFrameMs" to if (cpuFrameStats.isEmpty) MetricAvailability.UNAVAILABLE else MetricAvailability.MEASURED,
        "gpuFrameMs" to gpu.availability,
        "displayCadence" to pacing.cadenceAvailability,
        "latMs" to activation.availability,
        "residentRamMb" to memory.pssAvailability,
        "engineOwnedGpuBytes" to memory.engineOwnedAvailability,
        "pageScanReclaim" to memory.pageScanAvailability,
        "pendingBufferOscillation" to pacing.pendingBufferOscillationAvailability
    )

    /** Single-line-per-metric report. Allocates; intended for a HUD/CSV boundary, not the frame loop. */
    fun report(): String = buildString(1024) {
        appendLine("Phase 0 telemetry (monotonic FrameClock domain)")
        for ((name, availability) in availabilityReport()) {
            appendLine("  availability $name = ${availability.name}")
        }
        appendLine("  frames=${frameCount} traceSections=${tracing.sectionsEmitted}")
        appendLine("  cpuFrameMs p50=${fmt(cpuFrameMsP50())} p95=${fmt(cpuFrameMsP95())}")
        appendLine("  gpuFrameMs p50=${fmt(gpu.gpuFrameMsP50())} p95=${fmt(gpu.gpuFrameMsP95())} samples=${gpu.sampleCount} disjointDiscards=${gpu.disjointDiscardCount}")
        appendLine("  frameIntervalMs p50=${fmt(pacing.frameIntervalP50())} p95=${fmt(pacing.frameIntervalP95())} p99=${fmt(pacing.frameIntervalP99())}")
        appendLine("  displayHz=${fmt(pacing.displayHz)} cadenceMs=${fmt(pacing.cadenceMs)} missedVsyncRatio=${fmt(pacing.missedVsyncRatio)}")
        appendLine("  latMs=${fmt(activation.activationMs)} budgetMs=${activation.budgetMs} withinBudget=${activation.isWithinBudget}")
        appendLine("  residentRamMb=${fmt(memory.residentRamMb)} javaHeapMb=${fmt(memory.javaHeapBytes / 1048576.0f)} nativeHeapMb=${fmt(memory.nativeHeapBytes / 1048576.0f)}")
        appendLine("  engineOwnedGpuBytes=${memory.engineOwnedGpuBytes}")
        appendLine("  pgscanKswapdDelta=${memory.pgscanKswapdDelta} pgscanDirectDelta=${memory.pgscanDirectDelta} underReclaim=${memory.isUnderMemoryReclaim}")
        appendLine("  bottleneck=${attributor.current.name} evidence=${attributor.evidence}")
    }

    fun resetSession() {
        cpuFrameStats.reset()
        memory.reset()
        pacing.reset()
        activation.reset()
        attributor.reset()
        tracing.resetCounters()
        frameCount = 0L
        lastCpuFrameMs = Float.NaN
        lastAttributionNs = Long.MIN_VALUE
        attributionInputs.reset()
    }

    private fun fmt(value: Float): String =
        if (value.isFinite()) String.format(java.util.Locale.US, "%.2f", value) else "n/a"

    companion object {
        const val TAG = "XelvicPhase0"

        /** Report cadence. Dense enough to track a soak, far too sparse to matter per frame. */
        const val DEFAULT_LOG_INTERVAL_MS = 2_000L
    }
}
