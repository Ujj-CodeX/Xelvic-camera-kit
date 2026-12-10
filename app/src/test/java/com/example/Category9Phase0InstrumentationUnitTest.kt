package com.example

import com.example.engine.debug.ActivationTimer
import com.example.engine.debug.AttributionInputs
import com.example.engine.debug.Bottleneck
import com.example.engine.debug.BottleneckAttributor
import com.example.engine.debug.FrameTraceSections
import com.example.engine.debug.FrameTracing
import com.example.engine.debug.GpuFrameTimer
import com.example.engine.debug.GpuTimerBackend
import com.example.engine.debug.MetricAvailability
import com.example.engine.debug.PerfettoConfig
import com.example.engine.debug.Phase0Telemetry
import com.example.engine.debug.ProcessMemoryBackend
import com.example.engine.debug.ProcessMemorySampler
import com.example.engine.debug.RollingStats
import com.example.engine.debug.TraceSink
import com.example.engine.debug.VmstatSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Category 9 Phase 0 — instrumentation truth.
 *
 * Every test here runs headless: the platform surfaces (GL timer queries, process memory, tracing) are
 * behind small interfaces precisely so the instruments' *state machines* — asynchronous GPU reads,
 * disjoint handling, availability gating, rate limiting — are verifiable without a device.
 */
class Category9Phase0InstrumentationUnitTest {

    // ---------------------------------------------------------------------------------------------
    // RollingStats
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rollingStatsComputesPercentilesAndReportsEmptyDistinctly() {
        val stats = RollingStats(8)
        // Empty must be NaN, never 0.0 — "no data" and "zero" are different answers.
        assertTrue(stats.p50().isNaN())
        assertTrue(stats.mean.isNaN())

        for (v in 1..8) stats.add(v.toFloat())
        assertEquals(8, stats.size)
        // Nearest-rank: the smallest sample whose rank covers the fraction — a value a sample actually
        // took, never an interpolated midpoint.
        assertEquals(4f, stats.p50(), 0.01f)
        assertEquals(8f, stats.p95(), 0.01f)
        assertEquals(4.5f, stats.mean, 0.01f)

        // Eviction: one more sample displaces 1, leaving 2..9.
        stats.add(9f)
        assertEquals(8, stats.size)
        assertEquals(5f, stats.p50(), 0.01f)
        assertEquals(2f, stats.percentile(0f), 0.01f)
    }

    @Test
    fun rollingStatsIgnoresNonFiniteSamples() {
        val stats = RollingStats(4)
        stats.add(Float.NaN)
        stats.add(Float.POSITIVE_INFINITY)
        assertEquals(0, stats.size)
        assertTrue(stats.p50().isNaN())
    }

    // ---------------------------------------------------------------------------------------------
    // GPU timer — asynchronous, one-frame-late, capability-gated, disjoint-aware
    // ---------------------------------------------------------------------------------------------

    @Test
    fun gpuTimerIsPermanentlyUnavailableWhenTheCapabilityIsAbsent() {
        val backend = FakeGpuBackend(supported = false)
        val timer = GpuFrameTimer(backend)

        timer.beginFrame()
        timer.endFrame()
        timer.poll()

        assertEquals(MetricAvailability.UNAVAILABLE, timer.availability)
        assertEquals("No query may be created without the capability", 0, backend.generatedCount)
        assertEquals(0, timer.sampleCount)
        assertTrue("Absence must not read as a zero measurement", timer.lastGpuFrameMs.isNaN())
    }

    @Test
    fun gpuTimerReadsResultsAsynchronouslyWithoutEverBlocking() {
        val backend = FakeGpuBackend()
        val timer = GpuFrameTimer(backend)

        // Frame 1: open + close a query. Nothing may be read yet.
        timer.beginFrame()
        val query = backend.lastGeneratedId
        timer.endFrame()
        assertEquals("A pending query must not be read on the frame that opened it", 0, backend.resultReads)
        assertEquals(MetricAvailability.UNAVAILABLE, timer.availability)

        // Frame 2 begins; the driver still has not finished the query.
        timer.beginFrame()
        assertEquals("An unavailable result must never be read back", 0, backend.resultReads)
        assertTrue("A frame that cannot produce a result must not stall", timer.lastGpuFrameMs.isNaN())
        timer.endFrame()

        // The driver finishes out of band; the *next* frame picks it up. One frame late, by design.
        backend.complete(query, 8_000_000L)
        timer.beginFrame()
        assertEquals(1, backend.resultReads)
        assertEquals(8f, timer.lastGpuFrameMs, 0.001f)
        assertEquals(MetricAvailability.MEASURED, timer.availability)
        assertEquals(1L, timer.sampleCount)
    }

    @Test
    fun gpuTimerDiscardsInFlightSamplesOnADisjointEvent() {
        val backend = FakeGpuBackend()
        val timer = GpuFrameTimer(backend)

        timer.beginFrame()
        timer.endFrame()
        assertEquals(1, timer.pendingResultCount)

        // A GPU clock reset invalidates every in-flight timestamp.
        backend.disjoint = true
        timer.beginFrame()

        assertEquals(1L, timer.disjointDiscardCount)
        assertEquals("Disjoint samples must be dropped, not reported", 0, timer.pendingResultCount)
        assertTrue(timer.lastGpuFrameMs.isNaN())
        assertEquals(0L, timer.sampleCount)
    }

    @Test
    fun gpuTimerRatesGivenTheBox() {
        // Deliberately includes one absurd reading alongside a tight cluster.
        val backend = FakeGpuBackend()
        val timer = GpuFrameTimer(backend)
        val readings = longArrayOf(5_000_000L, 7_000_000L, 6_000_000L, 30_000_000L)

        for (ns in readings) {
            timer.beginFrame()
            val query = backend.lastGeneratedId
            timer.endFrame()
            backend.complete(query, ns)
            timer.poll() // the driver finished it; drain without starting another frame
        }

        assertEquals(MetricAvailability.MEASURED, timer.availability)
        assertEquals(4L, timer.sampleCount)
        assertTrue("p50 must sit in the body of the distribution", timer.gpuFrameMsP50() in 5f..7f)
        assertEquals(30f, timer.gpuFrameMsP95(), 0.01f)
    }

    // ---------------------------------------------------------------------------------------------
    // Process memory — measured vs estimated vs unavailable
    // ---------------------------------------------------------------------------------------------

    @Test
    fun memorySamplerDistinguishesMeasuredFromEstimatedFromUnavailable() {
        val backend = FakeMemoryBackend(pssKb = 1_048_576L)
        val sampler = ProcessMemorySampler(
            backend = backend,
            engineRenderTargetBytes = { 128L * 1024L * 1024L },
            engineTextureBytes = { 4L * 1024L * 1024L }
        )
        sampler.maybeSample(0L)

        assertEquals(MetricAvailability.MEASURED, sampler.pssAvailability)
        assertEquals(1024f, sampler.residentRamMb, 0.5f)

        // Engine-owned GPU bytes are the engine's own model, never a driver measurement.
        assertEquals(MetricAvailability.ESTIMATED, sampler.engineOwnedAvailability)
        assertEquals(132L * 1024L * 1024L, sampler.engineOwnedGpuBytes)
    }

    @Test
    fun memorySamplerReportsUnavailableRatherThanZeroWhenThePlatformRefuses() {
        val backend = FakeMemoryBackend(pssKb = -1L, vmstat = null)
        val sampler = ProcessMemorySampler(backend, { 0L }, { 0L })
        sampler.maybeSample(0L)

        assertEquals(MetricAvailability.UNAVAILABLE, sampler.pssAvailability)
        assertTrue(sampler.residentRamMb.isNaN())
        assertEquals(MetricAvailability.UNAVAILABLE, sampler.engineOwnedAvailability)
        assertEquals(MetricAvailability.UNAVAILABLE, sampler.pageScanAvailability)
        assertTrue("An unreadable /proc/vmstat must be recorded as unavailable", sampler.vmstatUnavailable)
    }

    @Test
    fun memorySamplerRateLimitsAndDeltasTheReclaimCounters() {
        val backend = FakeMemoryBackend(vmstat = VmstatSnapshot(pgscanKswapd = 100L, pgscanDirect = 20L))
        val sampler = ProcessMemorySampler(backend, minSampleIntervalMs = 1_000L)

        sampler.maybeSample(0L)
        assertEquals(1L, sampler.sampleCount)

        // Inside the interval: no re-read.
        sampler.maybeSample(500L * 1_000_000L)
        assertEquals(1L, sampler.sampleCount)

        // Past it: counters advance, so deltas appear.
        backend.vmstat = VmstatSnapshot(pgscanKswapd = 150L, pgscanDirect = 35L)
        sampler.maybeSample(2_000L * 1_000_000L)
        assertEquals(2L, sampler.sampleCount)
        assertEquals(50L, sampler.pgscanKswapdDelta)
        assertEquals(15L, sampler.pgscanDirectDelta)
        assertTrue("Rising reclaim must be visible as pressure", sampler.isUnderMemoryReclaim)
    }

    // ---------------------------------------------------------------------------------------------
    // LAT
    // ---------------------------------------------------------------------------------------------

    @Test
    fun activationTimerMeasuresReadyToFirstPresentedAndHonoursTheBudget() {
        val timer = ActivationTimer()
        assertEquals(MetricAvailability.UNAVAILABLE, timer.availability)

        timer.markPackageReady(1_000_000_000L)
        assertTrue(timer.isMeasuring)

        // Frames before ready must not close it... and the first one after does.
        timer.markFramePresented(1_400_000_000L)
        assertEquals(400f, timer.activationMs, 0.01f)
        assertEquals(MetricAvailability.MEASURED, timer.availability)
        assertTrue("400 ms is inside the reference's 650 ms budget", timer.isWithinBudget)

        // A later frame must not overwrite the closed measurement.
        timer.markFramePresented(9_000_000_000L)
        assertEquals(400f, timer.activationMs, 0.01f)

        // Re-arming for the next Lens restarts it, and a slow activation fails the budget.
        timer.markPackageReady(10_000_000_000L)
        timer.markFramePresented(11_000_000_000L)
        assertEquals(1000f, timer.activationMs, 0.01f)
        assertFalse(timer.isWithinBudget)
    }

    // ---------------------------------------------------------------------------------------------
    // Frame pacing / display cadence
    // ---------------------------------------------------------------------------------------------

    @Test
    fun pacingEstimatesCadenceFromTheFastestVsyncSpacingAndCountsMissedFrames() {
        val pacing = com.example.engine.debug.FramePacingMonitor()
        assertEquals(MetricAvailability.UNAVAILABLE, pacing.cadenceAvailability)

        // A 16.67 ms panel, with one doubled interval (a missed window) that must not skew the estimate.
        var ts = 0L
        val step = 16_666_666L
        pacing.recordFrame(16.6f, ts)
        repeat(4) {
            ts += step
            pacing.recordFrame(16.6f, ts)
        }
        assertEquals("Two distinct vsyncs are enough to estimate", MetricAvailability.ESTIMATED, pacing.cadenceAvailability)
        assertEquals(16.666f, pacing.cadenceMs, 0.1f)
        assertEquals(60f, pacing.displayHz, 0.5f)

        ts += 2 * step
        pacing.recordFrame(33.3f, ts)
        assertEquals("An interval beyond 1.5x cadence is a missed window", 1L, pacing.missedVsyncCount)
    }

    @Test
    fun pacingReportsPendingBufferOscillationAsGenuinelyUnavailable() {
        val pacing = com.example.engine.debug.FramePacingMonitor()
        // GLSurfaceView exposes no buffer-queue depth, so this can never be a proxy measurement.
        assertEquals(
            MetricAvailability.UNAVAILABLE,
            pacing.pendingBufferOscillationAvailability
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Tracing
    // ---------------------------------------------------------------------------------------------

    @Test
    fun tracingEmitsBalancedSectionsAndDropsAnUnmatchedEnd() {
        val sink = RecordingTraceSink()
        val tracing = FrameTracing(sink)

        tracing.begin(FrameTraceSections.FRAME)
        tracing.begin(FrameTraceSections.RENDER_FRAME)
        assertEquals(2, tracing.openSectionDepth)
        tracing.end()
        tracing.end()
        assertEquals(0, tracing.openSectionDepth)
        assertEquals(2, sink.begun)
        assertEquals(2, sink.ended)

        // An end with nothing open must not emit — a stray close would corrupt the trace.
        tracing.end()
        assertEquals(2, sink.ended)
        assertEquals(2L, tracing.sectionsEmitted)
    }

    @Test
    fun tracingDepthIsPerThreadSoConcurrentProducersCannotCloseEachOther() {
        val sink = RecordingTraceSink()
        val tracing = FrameTracing(sink)

        tracing.begin(FrameTraceSections.FRAME)
        var otherThreadDepth = -1
        val t = Thread {
            // A different producer (analysis/encoder) must see its own empty stack.
            otherThreadDepth = tracing.openSectionDepth
            tracing.end()
        }
        t.start()
        t.join()

        assertEquals("Another thread must not inherit this thread's open section", 0, otherThreadDepth)
        assertEquals("The GL thread's section must still be open", 1, tracing.openSectionDepth)
        tracing.end()
    }

    @Test
    fun passSectionNamesAreInternedPerPassId() {
        val first = FrameTraceSections.passSection("grain")
        val second = FrameTraceSections.passSection("grain")
        assertSame("Interning avoids a per-frame string build", first, second)
        assertTrue(first.startsWith(FrameTraceSections.PASS_PREFIX))
    }

    private fun assertSame(message: String, a: Any?, b: Any?) {
        assertTrue(message, a === b)
    }

    // ---------------------------------------------------------------------------------------------
    // Perfetto config
    // ---------------------------------------------------------------------------------------------

    @Test
    fun perfettoConfigSizesTheBufferPerCoreAndCarriesTheDocumentedCategories() {
        val config = PerfettoConfig.build(cpuCores = 8, appPackage = HOST_PACKAGE)
        assertTrue(
            "Buffer must be 10 MB per core",
            config.contains("size_kb: ${PerfettoConfig.bufferSizeKb(8)}")
        )
        assertEquals(10 * 1024 * 8, PerfettoConfig.bufferSizeKb(8))
        for (category in PerfettoConfig.GAME_CATEGORIES) {
            assertTrue("Missing documented category '$category'", config.contains(category))
        }
        assertTrue(config.contains("duration_ms: ${PerfettoConfig.DEFAULT_DURATION_MS}"))

        // A device reporting zero cores must not produce a zero-sized buffer.
        assertEquals(10 * 1024, PerfettoConfig.bufferSizeKb(0))
    }

    /**
     * The engine's own `Trace.beginSection` spans are only captured when `atrace_apps` names the host
     * package. Without it a capture contains kernel and system tracks only — every `Xelvic#*` section is
     * silently absent, which defeats the capture without failing anything.
     */
    @Test
    fun perfettoConfigNamesTheHostPackageSoEngineTraceSectionsAreCaptured() {
        val config = PerfettoConfig.build(cpuCores = 8, appPackage = HOST_PACKAGE)
        assertTrue(
            "atrace_apps must name the host package",
            config.contains("atrace_apps: \"$HOST_PACKAGE\"")
        )
        assertFalse(
            "The old hardcoded placeholder would silently capture nothing from the app",
            config.contains("atrace_apps: \"com.example\"")
        )
    }

    /**
     * `tools/perfetto_phase0.cfg` is the artefact an engineer pushes to a device. It must be exactly what
     * the generator produces, or a capture would be configured from a file that no longer matches the
     * code that documents it. Regenerate the file rather than editing it when the generator changes.
     */
    @Test
    fun checkedInPerfettoConfigMatchesTheGenerator() {
        val file = locatePerfettoConfig()
        assertTrue(
            "tools/perfetto_phase0.cfg must exist — device verification pushes it to the device",
            file != null && file.isFile
        )
        // Normalise line endings: the working copy may be checked out CRLF on Windows, while the
        // generator always emits LF. The content contract is about the lines, not the terminator.
        val onDisk = file!!.readText().replace("\r\n", "\n")
        val generated = PerfettoConfig.build(
            cpuCores = PerfettoConfig.REFERENCE_CORE_COUNT,
            appPackage = HOST_PACKAGE
        )
        assertEquals(
            "tools/perfetto_phase0.cfg has drifted from PerfettoConfig.build(" +
                "${PerfettoConfig.REFERENCE_CORE_COUNT}, ...) — regenerate it instead of hand-editing",
            generated,
            onDisk
        )
    }

    /**
     * The periodic logcat report must be (a) off unless the debug flag enables it and (b) rate-limited —
     * [Phase0Telemetry.report] builds strings and formats floats, so emitting it per frame would be a
     * real cost, not a diagnostic.
     */
    @Test
    fun periodicLoggingIsGatedByTheFlagAndRateLimited() {
        val lines = ArrayList<String>()
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink()),
            appPackage = HOST_PACKAGE,
            cpuCores = 8,
            isLoggingEnabled = false,
            logSink = { lines.add(it) }
        )

        // Disabled: however many frames pass, nothing is emitted.
        repeat(10) {
            hub.onFrameStart(0L)
            hub.onFrameEnd(16.6f, 5f, 0L, 0, false, nowNs = it * 100_000_000L)
        }
        assertEquals("Logging must be silent while the flag is off", 0, lines.size)

        hub.isLoggingEnabled = true
        hub.onFrameStart(0L)
        hub.onFrameEnd(16.6f, 5f, 0L, 0, false, nowNs = 0L)
        assertEquals("First emission carries the Perfetto config and one report", 2, lines.size)
        assertTrue(lines[0].contains("Perfetto config"))
        assertTrue(lines[1].contains("Phase 0 telemetry"))

        // Inside the interval: suppressed.
        hub.onFrameStart(0L)
        hub.onFrameEnd(16.6f, 5f, 0L, 0, false, nowNs = 100_000_000L)
        assertEquals("A second frame inside the interval must not emit", 2, lines.size)

        // Past it: emits again, and the config is not repeated.
        hub.onFrameStart(0L)
        hub.onFrameEnd(16.6f, 5f, 0L, 0, false, nowNs = 3_000_000_000L)
        assertEquals(3, lines.size)
        assertFalse("The Perfetto config must be emitted once, not every interval",
            lines[2].contains("Perfetto config"))
    }

    private fun locatePerfettoConfig(): java.io.File? {
        // Unit tests run with the module dir as the working directory, but do not rely on that: walk up
        // a few levels looking for the repo-relative path.
        var dir: java.io.File? = java.io.File(".").absoluteFile
        repeat(4) {
            val candidate = java.io.File(dir, "tools/perfetto_phase0.cfg")
            if (candidate.isFile) return candidate
            dir = dir?.parentFile
        }
        return null
    }

    // ---------------------------------------------------------------------------------------------
    // Bottleneck attribution
    // ---------------------------------------------------------------------------------------------

    @Test
    fun attributorClassifiesEachDocumentedBottleneck() {
        val attributor = BottleneckAttributor()
        val input = AttributionInputs()

        fun classify(block: AttributionInputs.() -> Unit): Bottleneck {
            input.reset()
            input.block()
            return attributor.attribute(input)
        }

        assertEquals(
            Bottleneck.HEALTHY,
            classify { frameIntervalMs = 16.6f; cadenceMs = 16.6f }
        )
        assertEquals(
            "A 30 Hz panel reads as display-capped, not as a slow frame",
            Bottleneck.DISPLAY_CAPPED,
            classify { frameIntervalMs = 33.0f; cadenceMs = 33.3f }
        )
        assertEquals(
            Bottleneck.GPU_BOUND,
            classify { frameIntervalMs = 40f; cadenceMs = 16.6f; gpuMs = 30f }
        )
        assertEquals(
            Bottleneck.CPU_BOUND,
            classify { frameIntervalMs = 40f; cadenceMs = 16.6f; cpuDrawMs = 35f }
        )
        assertEquals(
            Bottleneck.THERMALLY_THROTTLED,
            classify { frameIntervalMs = 40f; cadenceMs = 16.6f; thermalStatus = 2 }
        )
        assertEquals(
            Bottleneck.MEMORY_RECLAIM,
            classify { frameIntervalMs = 40f; cadenceMs = 16.6f; isUnderReclaim = true }
        )
        assertEquals(
            Bottleneck.ENCODER_BOUND,
            classify { frameIntervalMs = 40f; cadenceMs = 16.6f; encoderDrainMs = 30f }
        )
        assertEquals(
            Bottleneck.TRACKER_WAIT,
            classify { frameIntervalMs = 40f; cadenceMs = 16.6f; trackerAgeMs = 200f }
        )
    }

    @Test
    fun attributorAdmitsUnknownRatherThanGuessingWhenTheSignalIsMissing() {
        val attributor = BottleneckAttributor()
        val input = AttributionInputs()

        // Slow frame, but no GPU time and no cadence — the two signals that would identify the cause.
        input.frameIntervalMs = 40f
        input.cadenceMs = Float.NaN
        input.gpuMs = Float.NaN
        assertEquals(Bottleneck.UNKNOWN, attributor.attribute(input))
        assertTrue(
            "The missing signals must be named in the evidence",
            attributor.evidence.contains("UNAVAILABLE")
        )

        input.frameIntervalMs = Float.NaN
        assertEquals(Bottleneck.UNKNOWN, attributor.attribute(input))
    }

    @Test
    fun attributorEvidenceIsStableUntilTheVerdictChanges() {
        val attributor = BottleneckAttributor()
        val input = AttributionInputs()

        input.frameIntervalMs = 40f
        input.cadenceMs = 16.6f
        input.gpuMs = 30f
        assertEquals(Bottleneck.GPU_BOUND, attributor.attribute(input))
        val firstEvidence = attributor.evidence

        input.gpuMs = 31f
        attributor.attribute(input)
        val secondEvidence = attributor.evidence

        input.gpuMs = 1f
        input.cpuDrawMs = 38f
        assertEquals(Bottleneck.CPU_BOUND, attributor.attribute(input))
        assertNotEquals("A verdict change must refresh the evidence", secondEvidence, attributor.evidence)
        assertTrue(firstEvidence.contains("gpu"))
    }

    // ---------------------------------------------------------------------------------------------
    // Hub integration
    // ---------------------------------------------------------------------------------------------

    @Test
    fun telemetryHubReportsPerMetricAvailabilityAndDoesNotTouchGovernorPolicy() {
        val sink = RecordingTraceSink()
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(sink),
            engineRenderTargetBytes = { 64L * 1024L * 1024L },
            engineTextureBytes = { 8L * 1024L * 1024L }
        )

        hub.onFrameStart(0L)
        hub.onFrameEnd(
            frameIntervalMs = 16.6f,
            cpuFrameMs = 7.5f,
            vsyncTimestampNs = 1_000_000L,
            thermalStatus = 0,
            memoryPressured = false,
            nowNs = 0L
        )

        assertEquals(1L, hub.frameCount)
        assertEquals("One frame opens and closes exactly one section", 1L, hub.tracing.sectionsEmitted)
        assertEquals(0, hub.tracing.openSectionDepth)
        assertEquals(7.5f, hub.lastCpuFrameMs, 0.01f)

        val availability = hub.availabilityReport().toMap()
        assertEquals(MetricAvailability.MEASURED, availability["cpuFrameMs"])
        assertEquals(MetricAvailability.MEASURED, availability["residentRamMb"])
        assertEquals(MetricAvailability.ESTIMATED, availability["engineOwnedGpuBytes"])
        assertEquals(MetricAvailability.UNAVAILABLE, availability["latMs"])
        assertEquals(MetricAvailability.UNAVAILABLE, availability["pendingBufferOscillation"])

        val report = hub.report()
        assertTrue(report.contains("bottleneck="))
        assertTrue(report.contains("Phase 0 telemetry"))
    }

    @Test
    fun telemetryHubResetsSessionState() {
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink())
        )
        hub.onFrameStart(0L)
        hub.onFrameEnd(16.6f, 5f, 0L, 0, false, nowNs = 0L)
        assertEquals(1L, hub.frameCount)

        hub.resetSession()
        assertEquals(0L, hub.frameCount)
        assertEquals(0L, hub.tracing.sectionsEmitted)
        assertTrue(hub.lastCpuFrameMs.isNaN())
        assertEquals(
            MetricAvailability.UNAVAILABLE,
            hub.availabilityReport().toMap()["cpuFrameMs"]
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Fakes
    // ---------------------------------------------------------------------------------------------

    private class RecordingTraceSink : TraceSink {
        var begun = 0
        var ended = 0
        override fun isEnabled(): Boolean = true
        override fun beginSection(name: String) {
            begun++
        }

        override fun endSection() {
            ended++
        }
    }

    private class FakeGpuBackend(private val supported: Boolean = true) : GpuTimerBackend {
        var generatedCount = 0
            private set
        var lastGeneratedId = 0
            private set
        var resultReads = 0
            private set
        var disjoint = false

        private var nextId = 1
        private val completed = HashMap<Int, Long>()

        override fun isSupported(): Boolean = supported

        override fun genQuery(): Int {
            if (!supported) return 0
            generatedCount++
            lastGeneratedId = nextId++
            return lastGeneratedId
        }

        override fun deleteQuery(queryId: Int) = Unit

        override fun beginQuery(queryId: Int) = Unit

        override fun endQuery(queryId: Int) = Unit

        override fun isResultAvailable(queryId: Int): Boolean = completed.containsKey(queryId)

        override fun resultNs(queryId: Int): Long {
            resultReads++
            return completed[queryId] ?: -1L
        }

        override fun isDisjoint(): Boolean = disjoint

        /** Simulates the driver finishing a query out of band. */
        fun complete(queryId: Int, ns: Long) {
            completed[queryId] = ns
        }
    }

    private class FakeMemoryBackend(
        var pssKb: Long = 900_000L,
        var vmstat: VmstatSnapshot? = VmstatSnapshot(pgscanKswapd = 0L, pgscanDirect = 0L)
    ) : ProcessMemoryBackend {
        override fun totalPssKb(): Long = pssKb
        override fun javaHeapBytes(): Long = 12_000_000L
        override fun nativeHeapBytes(): Long = 3_000_000L
        override fun readVmstat(): VmstatSnapshot? = vmstat
    }

    private companion object {
        /**
         * The app module's real `applicationId` (`app/build.gradle.kts`). `atrace_apps` must name it or
         * the capture contains no engine trace sections. If the applicationId changes, regenerate
         * `tools/perfetto_phase0.cfg` and update this constant together.
         */
        const val HOST_PACKAGE = "com.aistudio.xelvic.krvpmz"
    }
}
