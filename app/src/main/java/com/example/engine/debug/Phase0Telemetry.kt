package com.example.engine.debug

import android.os.PowerManager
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
    cpuCapacity: Int = 120,
    /**
     * Platform thermal-headroom forecast, sampled at most once per
     * [thermalHeadroomSampleIntervalMs]. Deliberately a provider rather than a `ThermalMonitor`
     * reference: the telemetry hub must not depend on a governor type, and Phase 3 keeps headroom
     * **read-only** until the correlation gate permits a policy change.
     *
     * Returns `NaN` when the device/API cannot provide it. The value is a platform forecast, so its
     * availability is [MetricAvailability.ESTIMATED], never `MEASURED`.
     */
    private val thermalHeadroomProvider: () -> Float = { Float.NaN },
    private val thermalHeadroomSampleIntervalMs: Long = 1_000L,
    /**
     * Engine-owned targets held outside `RtPool` — TAA velocity/resolve/history, OIT layers and the
     * scene MSAA attachments. `null` means the accounting is not wired: the report must say
     * `UNAVAILABLE`, not `0`. A wired provider returning `0` is a valid estimate meaning "no such
     * targets are allocated".
     */
    private val renderOwnerTargetBytes: (() -> Long)? = null,
    /**
     * WS-3: time bound applied to every rolling telemetry window alongside its sample capacity. A
     * fixed 120-frame window is ~2 s at 60 FPS but ~12 s at 10 FPS, so at low frame rates a report
     * described the previous filter as much as the current one. A sample older than this is dropped
     * before the next percentile query. Documented window semantics: percentiles are nearest-rank
     * over at most `cpuCapacity` samples within the last [statsWindowMs] of frames.
     */
    private val statsWindowMs: Long = DEFAULT_STATS_WINDOW_MS,
    /**
     * WS-6: read-only snapshot of the tracker/provider counters for the current epoch (target and
     * measured cadence, camera analysis arrival rate, defer/in-flight counters). `null` when no
     * session is wired: the report must print `n/a`, never a fabricated 0.
     */
    private val trackerTelemetryProvider: (() -> TrackerTelemetry?)? = null
) {

    /** Whether the periodic logcat report is active. */
    @Volatile
    var isLoggingEnabled: Boolean = isLoggingEnabled

    private var lastLogNs: Long = Long.MIN_VALUE
    private var perfettoConfigLogged: Boolean = false

    private val statsWindowNs: Long = statsWindowMs.coerceAtLeast(0L) * 1_000_000L

    val gpu = GpuFrameTimer(gpuTimerBackend, statsWindowNs = statsWindowNs)
    val memory = ProcessMemorySampler(memoryBackend, engineRenderTargetBytes, engineTextureBytes)
    val activation = ActivationTimer(clock)
    val pacing = FramePacingMonitor()

    private val cpuFrameStats = TimedRollingStats(cpuCapacity, statsWindowNs)

    /**
     * Back-buffer acquisition wait, excluded from [cpuFrameMsP50]. This is a display-pipeline cost,
     * not engine work — on the reference device it is the frame's largest single component.
     */
    private val bufferAcquireStats = TimedRollingStats(cpuCapacity, statsWindowNs)

    /** Synchronous still-photo readback (glFinish), excluded from [cpuFrameMsP50]. Rare. */
    private val snapshotReadbackStats = TimedRollingStats(cpuCapacity, statsWindowNs)

    /**
     * WS-3: best-effort present/queue wait — the wall-clock gap between the end of one `onDrawFrame`
     * and the start of the next, i.e. time the GL thread spent outside the frame (typically blocked
     * in `eglSwapBuffers`/`queueBuffer`). Measured by the view; `NaN` on the first frame or after a
     * pause gap, so it is only recorded when a real sample exists.
     */
    private val presentWaitStats = TimedRollingStats(cpuCapacity, statsWindowNs)

    /** WS-6: result age at render (ms) while tracking, and the tracker's stage latencies. */
    private val resultAgeStats = TimedRollingStats(cpuCapacity, statsWindowNs)
    private val conversionStats = TimedRollingStats(cpuCapacity, statsWindowNs)
    private val inferenceStats = TimedRollingStats(cpuCapacity, statsWindowNs)
    private val attributionInputs = AttributionInputs()

    /** WS-3/O-04: telemetry epoch — incremented on every Lens/package change. */
    @Volatile
    var epochId: Long = 0L
        private set

    /** Package id the current [epochId] describes, or `null` before the first Lens. */
    @Volatile
    var epochPackage: String? = null
        private set

    // XACA X5.1: plan identity travels on the existing telemetry epoch/report; no second stack.
    @Volatile
    var executionPlanId: String? = null
        private set
    @Volatile
    var executionPlanContractHash: String? = null
        private set
    @Volatile
    var executionPlanVariantId: String? = null
        private set
    @Volatile
    var executionPlanActivationGeneration: Long = 0L
        private set

    /** Publish the active immutable plan identity for the current telemetry epoch/report. */
    fun setExecutionPlanIdentity(
        planId: String?,
        contractHash: String?,
        variantId: String?,
        activationGeneration: Long
    ) {
        executionPlanId = planId
        executionPlanContractHash = contractHash
        executionPlanVariantId = variantId
        executionPlanActivationGeneration = activationGeneration
    }

    /** Measured CPU frame-processing time (FPT) for the most recent frame, in ms. */
    var lastCpuFrameMs: Float = Float.NaN
        private set

    var frameCount: Long = 0L
        private set

    /**
     * When the most recent attribution verdict was produced (elapsed-realtime ns), or
     * [Long.MIN_VALUE] before the first. Exposed so a consumer can age the verdict — Category 9 P2.4
     * only trusts a display-capping verdict while it is fresh.
     */
    var lastAttributionNs: Long = Long.MIN_VALUE
        private set

    /**
     * Most recent platform thermal status seen by [onFrameEnd]. Reported alongside the frame curve so
     * a logcat-only soak can align a thermal transition with the frames around it (D10).
     */
    var lastThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE
        private set

    /**
     * Most recent platform thermal-headroom forecast, or `NaN` when unavailable. Read-only: nothing
     * in this package feeds it to a governor decision.
     */
    var lastThermalHeadroom: Float = Float.NaN
        private set

    private var lastThermalHeadroomSampleNs: Long = Long.MIN_VALUE

    /**
     * Most recent owner-scoped target estimate. `-1` means unavailable, while `0` is a valid
     * estimate (no TAA/OIT/MSAA targets are allocated). This is deliberately distinct from
     * [ProcessMemorySampler.engineOwnedGpuBytes], which covers `RtPool` + textures only.
     */
    var lastRenderOwnerTargetBytes: Long = -1L
        private set

    val attributor = BottleneckAttributor()

    /**
     * Opens the frame's trace section. Cheap and non-blocking, and deliberately makes **no GL call**:
     * the first GL call of the frame is what dequeues the back buffer, so it must happen inside the
     * caller's timed acquisition interval ([beginGpuFrame] → depth clear), not here.
     */
    @Synchronized
    fun onFrameStart(nowNs: Long = clock()) {
        tracing.begin(FrameTraceSections.FRAME)
    }

    /**
     * WS-3: opens the GPU timer for this frame. Call it as the first GL operation of the frame,
     * inside the timed back-buffer acquisition interval: [GpuFrameTimer.beginFrame] drains earlier
     * query results and creates/begins a query (`glGenQueries`/`glBeginQuery`), which is the first
     * GL call and therefore what triggers the driver's dequeue. Previously this ran before the timed
     * interval, so `bufferAcquireMs` read ~0.01 ms while the trace showed `dequeueBuffer` p50 13 ms
     * nested inside the frame.
     */
    @Synchronized
    fun beginGpuFrame(nowNs: Long = clock()) {
        gpu.beginFrame(nowNs)
    }

    /**
     * Closes the frame: records pacing, the CPU frame-processing time, samples memory at its own
     * cadence, files the GPU timer for a later frame to read, and refreshes attribution.
     */
    @Synchronized
    fun onFrameEnd(
        frameIntervalMs: Float,
        cpuFrameMs: Float,
        vsyncTimestampNs: Long,
        thermalStatus: Int,
        memoryPressured: Boolean,
        encoderDrainMs: Float = Float.NaN,
        trackerAgeMs: Float = Float.NaN,
        // Appended rather than inserted: existing positional call sites must keep binding.
        bufferAcquireMs: Float = Float.NaN,
        snapshotReadbackMs: Float = Float.NaN,
        nowNs: Long = clock(),
        presentWaitMs: Float = Float.NaN,
        conversionMs: Float = Float.NaN,
        inferenceMs: Float = Float.NaN
    ) {
        frameCount++
        lastThermalStatus = thermalStatus
        if (lastThermalHeadroomSampleNs == Long.MIN_VALUE ||
            nowNs - lastThermalHeadroomSampleNs >= thermalHeadroomSampleIntervalMs * 1_000_000L
        ) {
            lastThermalHeadroomSampleNs = nowNs
            val sampled = try {
                thermalHeadroomProvider()
            } catch (_: Throwable) {
                Float.NaN
            }
            lastThermalHeadroom = if (sampled.isFinite() && sampled >= 0f) sampled else Float.NaN
        }
        lastRenderOwnerTargetBytes = try {
            val bytes = renderOwnerTargetBytes?.invoke() ?: -1L
            if (bytes >= 0L) bytes else -1L
        } catch (_: Throwable) {
            -1L
        }

        if (cpuFrameMs.isFinite()) {
            lastCpuFrameMs = cpuFrameMs
            cpuFrameStats.add(cpuFrameMs, nowNs)
        }
        if (bufferAcquireMs.isFinite()) bufferAcquireStats.add(bufferAcquireMs, nowNs)
        if (presentWaitMs.isFinite()) presentWaitStats.add(presentWaitMs, nowNs)
        // Recorded only when a snapshot actually happened: this is a rare blocking event, and folding
        // its zeros into the window would report a p50 that describes nothing.
        if (snapshotReadbackMs.isFinite() && snapshotReadbackMs > 0f) {
            snapshotReadbackStats.add(snapshotReadbackMs, nowNs)
        }
        // WS-6: tracker-stage latencies and result age are recorded only when the caller actually
        // measured them (NaN otherwise), so "not tracking" never drags a percentile toward zero.
        if (trackerAgeMs.isFinite()) resultAgeStats.add(trackerAgeMs, nowNs)
        if (conversionMs.isFinite()) conversionStats.add(conversionMs, nowNs)
        if (inferenceMs.isFinite()) inferenceStats.add(inferenceMs, nowNs)
        pacing.recordFrame(frameIntervalMs, vsyncTimestampNs, nowNs)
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
            // W5 kept "reclaim measured" and "pressure latched" distinct; this supplies the
            // availability that distinction depends on. Without it the input stayed UNAVAILABLE for
            // the life of the process, so MEMORY_RECLAIM could never be produced in production.
            attributionInputs.reclaimAvailability = memory.pageScanAvailability
            attributionInputs.encoderDrainMs = encoderDrainMs
            // WS-6: result age p95 over the window (not a single frame's sample), NaN when no
            // tracking frame has been recorded. The attributor only fires TRACKER_WAIT on a finite
            // value above its threshold, so a missing sample can never be read as 0.
            attributionInputs.trackerAgeMs = if (resultAgeStats.isEmpty) Float.NaN else resultAgeStats.p95()
            // Same time-bounded window as the frame interval. `UNAVAILABLE` when no finite wait was
            // recorded, so an old call site cannot make the attributor treat a missing wait as 0.
            attributionInputs.bufferAcquireMs = bufferAcquireStats.p95()
            attributionInputs.bufferAcquireAvailability = if (bufferAcquireStats.isEmpty) {
                MetricAvailability.UNAVAILABLE
            } else {
                MetricAvailability.MEASURED
            }
            attributionInputs.presentWaitMs = presentWaitStats.p95()
            attributionInputs.presentWaitAvailability = if (presentWaitStats.isEmpty) {
                MetricAvailability.UNAVAILABLE
            } else {
                MetricAvailability.MEASURED
            }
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
     * Back-buffer acquisition percentiles. Measured because it is the device's actual bottleneck, and
     * excluded from [cpuFrameMsP50] because it is a display-pipeline cost rather than CPU work.
     */
    fun bufferAcquireMsP50(): Float = bufferAcquireStats.p50()
    fun bufferAcquireMsP95(): Float = bufferAcquireStats.p95()

    /** Still-photo readback percentiles. Rare; excluded from [cpuFrameMsP50]. */
    fun snapshotReadbackMsP95(): Float = snapshotReadbackStats.p95()

    /** WS-3: best-effort present/queue wait percentiles (time outside `onDrawFrame`). */
    fun presentWaitMsP50(): Float = presentWaitStats.p50()
    fun presentWaitMsP95(): Float = presentWaitStats.p95()

    /** WS-6: tracker stage latency and result-age percentiles (ms). */
    fun resultAgeMsP50(): Float = resultAgeStats.p50()
    fun resultAgeMsP95(): Float = resultAgeStats.p95()
    fun conversionMsP50(): Float = conversionStats.p50()
    fun conversionMsP95(): Float = conversionStats.p95()
    fun inferenceMsP50(): Float = inferenceStats.p50()
    fun inferenceMsP95(): Float = inferenceStats.p95()

    private fun trackerTelemetryOrNull(): TrackerTelemetry? = try {
        trackerTelemetryProvider?.invoke()
    } catch (_: Throwable) {
        null
    }

    /**
     * Per-metric availability, so a reader can tell a measured figure from a modelled one and from a
     * capability this device does not have.
     */
    @Synchronized
    fun availabilityReport(): List<Pair<String, MetricAvailability>> = listOf(
        "cpuFrameMs" to if (cpuFrameStats.isEmpty) MetricAvailability.UNAVAILABLE else MetricAvailability.MEASURED,
        "bufferAcquireMs" to if (bufferAcquireStats.isEmpty) MetricAvailability.UNAVAILABLE else MetricAvailability.MEASURED,
        "presentWaitMs" to if (presentWaitStats.isEmpty) MetricAvailability.UNAVAILABLE else MetricAvailability.MEASURED,
        "snapshotReadbackMs" to if (snapshotReadbackStats.isEmpty) MetricAvailability.UNAVAILABLE else MetricAvailability.MEASURED,
        "resultAgeMs" to if (resultAgeStats.isEmpty) MetricAvailability.UNAVAILABLE else MetricAvailability.MEASURED,
        "conversionMs" to if (conversionStats.isEmpty) MetricAvailability.UNAVAILABLE else MetricAvailability.MEASURED,
        "inferenceMs" to if (inferenceStats.isEmpty) MetricAvailability.UNAVAILABLE else MetricAvailability.MEASURED,
        "trackerTelemetry" to if (trackerTelemetryOrNull() != null) MetricAvailability.MEASURED else MetricAvailability.UNAVAILABLE,
        "gpuFrameMs" to gpu.availability,
        "displayCadence" to pacing.cadenceAvailability,
        "latMs" to activation.availability,
        "residentRamMb" to memory.pssAvailability,
        "lensAttributableMb" to memory.lensAttributableMbAvailability,
        "engineOwnedGpuBytes" to memory.engineOwnedAvailability,
        "renderOwnerTargetBytes" to if (lastRenderOwnerTargetBytes >= 0L) {
            MetricAvailability.ESTIMATED
        } else {
            MetricAvailability.UNAVAILABLE
        },
        "thermalHeadroom" to if (lastThermalHeadroom.isFinite()) {
            MetricAvailability.ESTIMATED
        } else {
            MetricAvailability.UNAVAILABLE
        },
        "pageScanReclaim" to memory.pageScanAvailability,
        "pendingBufferOscillation" to pacing.pendingBufferOscillationAvailability
    )

    /**
     * A metric whose availability is `UNAVAILABLE` has no value — it is not a zero, and it is not a
     * `false`. Printing one anyway is how a reader mistakes "could not be read" for "measured nothing":
     * on the reference device this telemetry reported `pgscanKswapdDelta=0` while `/proc/vmstat` had
     * never been readable, and the bottleneck attributor simultaneously emitted `MEMORY_RECLAIM` with
     * `reclaim=false` on the strength of it.
     */
    private fun measured(availability: MetricAvailability?, value: String): String =
        if (availability == null || availability == MetricAvailability.UNAVAILABLE) "n/a" else value

    /** Single-line-per-metric report. Allocates; intended for a HUD/CSV boundary, not the frame loop. */
    @Synchronized
    fun report(): String = buildString(1536) {
        val availability = availabilityReport().toMap()
        appendLine(
            "Phase 0 telemetry (monotonic FrameClock domain) epoch=$epochId " +
                "lens=${epochPackage ?: "none"} windowMs=$statsWindowMs"
        )
        appendLine(
            "  executionPlan planId=${executionPlanId ?: "none"} " +
                "contractHash=${executionPlanContractHash ?: "none"} " +
                "variant=${executionPlanVariantId ?: "none"} " +
                "activationGeneration=$executionPlanActivationGeneration"
        )
        for ((name, state) in availabilityReport()) {
            appendLine("  availability $name = ${state.name}")
        }
        appendLine("  frames=${frameCount} traceSections=${tracing.sectionsEmitted}")
        appendLine("  cpuFrameMs p50=${measured(availability["cpuFrameMs"], fmt(cpuFrameMsP50()))} p95=${measured(availability["cpuFrameMs"], fmt(cpuFrameMsP95()))}")
        appendLine("  bufferAcquireMs p50=${measured(availability["bufferAcquireMs"], fmt(bufferAcquireMsP50()))} p95=${measured(availability["bufferAcquireMs"], fmt(bufferAcquireMsP95()))} snapshotReadbackMs p95=${measured(availability["snapshotReadbackMs"], fmt(snapshotReadbackMsP95()))} (both excluded from cpuFrameMs)")
        appendLine(
            "  presentWaitMs p50=${measured(availability["presentWaitMs"], fmt(presentWaitMsP50()))} " +
                "p95=${measured(availability["presentWaitMs"], fmt(presentWaitMsP95()))} " +
                "(time between onDrawFrame return and next frame start; best-effort swap/queue wait)"
        )
        appendLine("  gpuFrameMs p50=${measured(availability["gpuFrameMs"], fmt(gpu.gpuFrameMsP50()))} p95=${measured(availability["gpuFrameMs"], fmt(gpu.gpuFrameMsP95()))} samples=${gpu.sampleCount} disjointDiscards=${gpu.disjointDiscardCount}")
        appendLine("  frameIntervalMs p50=${fmt(pacing.frameIntervalP50())} p95=${fmt(pacing.frameIntervalP95())} p99=${fmt(pacing.frameIntervalP99())}")
        appendLine("  displayHz=${measured(availability["displayCadence"], fmt(pacing.displayHz))} cadenceMs=${measured(availability["displayCadence"], fmt(pacing.cadenceMs))} missedVsyncRatio=${measured(availability["displayCadence"], fmt(pacing.missedVsyncRatio))}")
        // Thermal status travels with the report so a logcat-only soak can align a thermal transition
        // with the frame curve. Headroom is a platform *forecast*, hence ESTIMATED, not MEASURED.
        appendLine(
            "  thermalStatus=${lastThermalStatus}(${thermalStatusLabel(lastThermalStatus)}) " +
                "headroom=${measured(availability["thermalHeadroom"], fmt(lastThermalHeadroom))}"
        )
        // The probe's own state is printed alongside LAT. An absent activation time must say *why* it is
        // absent: "never armed" (a wiring gap) and "armed but no frame presented" (an ordering gap) have
        // different owners, and an opaque n/a cannot tell them apart.
        appendLine(
            "  latMs=${fmt(activation.activationMs)} budgetMs=${activation.budgetMs} " +
                "withinBudget=${measured(availability["latMs"], activation.isWithinBudget.toString())} " +
                "state=${activation.state.name}"
        )
        appendLine(
            "  residentRamMb=${measured(availability["residentRamMb"], fmt(memory.residentRamMb))} " +
                "javaHeapMb=${measured(availability["residentRamMb"], fmt(memory.javaHeapBytes / 1048576.0f))} " +
                "nativeHeapMb=${measured(availability["residentRamMb"], fmt(memory.nativeHeapBytes / 1048576.0f))} " +
                "scope=${memory.residentScope.name} " +
                "lensAttributableMb=${measured(availability["lensAttributableMb"], fmt(memory.lensAttributableMb))}"
        )
        // Reported as two components as well as a sum: a total that moves cannot say which pool moved,
        // and the render-target pool and the texture cache have different owners and different trim paths.
        appendLine(
            "  engineOwnedGpuBytes=${measured(availability["engineOwnedGpuBytes"], memory.engineOwnedGpuBytes.toString())} " +
                "rtPoolBytes=${measured(availability["engineOwnedGpuBytes"], memory.rtPoolBytes.toString())} " +
                "textureCacheBytes=${measured(availability["engineOwnedGpuBytes"], memory.textureCacheBytes.toString())}"
        )
        // Owner-scoped targets are a separate quantity from `engineOwnedGpuBytes` (RtPool + textures).
        // A wired provider that returns 0 prints `0`; an unwired one prints `n/a`.
        appendLine(
            "  renderOwnerTargetBytes=" +
                measured(availability["renderOwnerTargetBytes"], lastRenderOwnerTargetBytes.toString())
        )
        appendLine("  pgscanKswapdDelta=${measured(availability["pageScanReclaim"], memory.pgscanKswapdDelta.toString())} pgscanDirectDelta=${measured(availability["pageScanReclaim"], memory.pgscanDirectDelta.toString())} underReclaim=${measured(availability["pageScanReclaim"], memory.isUnderMemoryReclaim.toString())}")
        // WS-6: tracker instrumentation — what the camera delivered, what the tracker completed,
        // stage latencies and provider defer/in-flight counters, all for the current epoch.
        val tracker = trackerTelemetryOrNull()
        val trackerAvail = availability["trackerTelemetry"]
        appendLine(
            "  tracker targetHz=${measured(trackerAvail, tracker?.targetCadenceHz?.toString() ?: "n/a")} " +
                "measuredHz=${measured(trackerAvail, fmtOpt(tracker?.measuredTrackerRateHz))} " +
                "cameraArrivalHz=${measured(trackerAvail, fmtOpt(tracker?.cameraArrivalRateHz))} " +
                "providerCadenceDeferred=${measured(trackerAvail, tracker?.providerCadenceDeferredCount?.toString() ?: "n/a")} " +
                "skippedBeforeConversion=${measured(trackerAvail, tracker?.framesSkippedBeforeConversionCount?.toString() ?: "n/a")} " +
                "sessionCadenceThrottled=${measured(trackerAvail, tracker?.sessionCadenceThrottledCount?.toString() ?: "n/a")} " +
                "framesDropped=${measured(trackerAvail, tracker?.framesDroppedCount?.toString() ?: "n/a")} " +
                "inferenceInFlight=${measured(trackerAvail, tracker?.inferenceInFlight?.toString() ?: "n/a")}"
        )
        appendLine(
            "  trackerLatencyMs resultAge p50=${measured(availability["resultAgeMs"], fmt(resultAgeMsP50()))} " +
                "p95=${measured(availability["resultAgeMs"], fmt(resultAgeMsP95()))} " +
                "conversion p50=${measured(availability["conversionMs"], fmt(conversionMsP50()))} " +
                "p95=${measured(availability["conversionMs"], fmt(conversionMsP95()))} " +
                "inference p50=${measured(availability["inferenceMs"], fmt(inferenceMsP50()))} " +
                "p95=${measured(availability["inferenceMs"], fmt(inferenceMsP95()))}"
        )
        appendLine("  bottleneck=${attributor.current.name} evidence=${attributor.evidence}")
    }

    /**
     * WS-3/O-04: starts a new telemetry epoch for a Lens/package change — rolling windows are cleared
     * so one filter's samples never mix with the next, and the epoch id/package tag every report.
     * Thread-safe: the view calls this from the main thread while the GL thread records frames.
     */
    @Synchronized
    fun beginEpoch(packageId: String?, nowNs: Long = clock()) {
        resetSession()
        epochId++
        epochPackage = packageId
        executionPlanId = null
        executionPlanContractHash = null
        executionPlanVariantId = null
        executionPlanActivationGeneration = 0L
    }

    @Synchronized
    fun resetSession() {
        cpuFrameStats.reset()
        bufferAcquireStats.reset()
        snapshotReadbackStats.reset()
        presentWaitStats.reset()
        resultAgeStats.reset()
        conversionStats.reset()
        inferenceStats.reset()
        gpu.resetStats()
        memory.reset()
        pacing.reset()
        activation.reset()
        attributor.reset()
        tracing.resetCounters()
        frameCount = 0L
        lastCpuFrameMs = Float.NaN
        lastAttributionNs = Long.MIN_VALUE
        lastThermalStatus = PowerManager.THERMAL_STATUS_NONE
        lastThermalHeadroom = Float.NaN
        lastThermalHeadroomSampleNs = Long.MIN_VALUE
        lastRenderOwnerTargetBytes = -1L
        attributionInputs.reset()
    }

    /** Human-readable thermal status for the report; the code is always printed alongside it. */
    private fun thermalStatusLabel(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "UNKNOWN"
    }

    private fun fmt(value: Float): String =
        if (value.isFinite()) String.format(java.util.Locale.US, "%.2f", value) else "n/a"

    private fun fmtOpt(value: Float?): String =
        if (value != null && value.isFinite()) String.format(java.util.Locale.US, "%.2f", value) else "n/a"

    companion object {
        const val TAG = "XelvicPhase0"

        /** Report cadence. Dense enough to track a soak, far too sparse to matter per frame. */
        const val DEFAULT_LOG_INTERVAL_MS = 2_000L

        /**
         * WS-3 default time bound for rolling telemetry windows: 1.5 s, so a 2 s report describes the
         * last ~1.5 s of frames at any frame rate instead of the last 120 frames (~12 s at 10 FPS).
         */
        const val DEFAULT_STATS_WINDOW_MS = 1_500L
    }
}

/**
 * WS-6 — tracker/provider telemetry snapshot read at report time. All fields are read-only
 * observations from [com.example.engine.capture.CameraSession] and the active provider; none is a
 * policy input.
 */
data class TrackerTelemetry(
    /** Governor target tracker cadence (15..30 Hz). */
    val targetCadenceHz: Int,
    /** Completed tracker results per second, measured over the session's rate window. */
    val measuredTrackerRateHz: Float,
    /** Camera analysis frames delivered to the session per second (pre-throttle arrival rate). */
    val cameraArrivalRateHz: Float,
    /** Provider cadence-gate deferrals (frames staged but held back by the provider's 0.85 gate). */
    val providerCadenceDeferredCount: Int,
    /** Provider frames skipped before conversion (skip-conversion-if-pending-fresh). */
    val framesSkippedBeforeConversionCount: Int,
    /** Session pre-filter throttles (0.50 of the target period). */
    val sessionCadenceThrottledCount: Int,
    /** Provider frames dropped because a pending frame was replaced. */
    val framesDroppedCount: Int,
    /** Whether the provider currently has an inference in flight (single-in-flight gate). */
    val inferenceInFlight: Boolean
)
