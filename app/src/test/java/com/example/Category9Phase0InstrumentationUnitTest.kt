package com.example

import com.example.engine.debug.ActivationProbeState
import com.example.engine.debug.ActivationTimer
import android.os.PowerManager
import com.example.engine.debug.AttributionInputs
import com.example.engine.debug.Bottleneck
import com.example.engine.debug.BottleneckAttributor
import com.example.engine.debug.FrameTraceSections
import com.example.engine.debug.FrameTracing
import com.example.engine.debug.GpuFrameTimer
import com.example.engine.debug.GpuTimerBackend
import com.example.engine.debug.MemoryScope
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

    /**
     * W11 in-flight completion. Arming happens on the main thread while the GL thread may already be
     * inside `onDrawFrame` for the *previous* Lens. That frame's completion call must not close the
     * new measurement — on the device the resulting sub-millisecond LATs (0.11, 0.94, 1.06 ms)
     * described nothing at all.
     */
    @Test
    fun aFrameThatBeganBeforeArmingCannotCloseTheNewMeasurement() {
        val timer = ActivationTimer()

        // The GL thread starts frame N for Lens A and records its generation.
        val frameGeneration = timer.generation

        // The user selects Lens B mid-frame: arming bumps the generation.
        timer.markPackageReady(1_000_000_000L)

        // Frame N finishes 0.5 ms later. It belongs to Lens A and must be ignored.
        timer.markFramePresented(1_000_500_000L, frameGeneration)
        assertTrue("an in-flight frame must not arm-close the new Lens", timer.activationMs.isNaN())
        assertEquals(ActivationProbeState.AWAITING_FIRST_FRAME, timer.state)

        // The first frame that *began* after arming closes it with a real magnitude.
        timer.markFramePresented(1_050_000_000L, timer.generation)
        assertEquals(50f, timer.activationMs, 0.01f)
        assertTrue(timer.isWithinBudget)
    }

    /** The generation must advance on both arming and reset, so a stale frame is never accepted. */
    @Test
    fun everyArmAndResetAdvancesTheLensGeneration() {
        val timer = ActivationTimer()
        val start = timer.generation
        timer.markPackageReady(1_000_000_000L)
        val afterArm = timer.generation
        assertNotEquals(start, afterArm)
        timer.reset()
        assertNotEquals(afterArm, timer.generation)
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
     * W8/C11-adjacent: `atrace_categories` is a *repeated* field — each category must be its own
     * occurrence. Concatenating them onto one line (`"sched" "freq" ...`) is not a valid
     * repeated-field encoding; it parses into a single nonsensical category name, so the capture
     * records nothing the engine asked for and nothing fails. This asserts the format itself, which
     * the "file matches the generator" test cannot: that one would happily bless a generator emitting
     * the broken form, as it did until now.
     */
    @Test
    fun perfettoConfigEmitsEachCategoryAsItsOwnRepeatedField() {
        val config = PerfettoConfig.build(cpuCores = 8, appPackage = HOST_PACKAGE)
        for (category in PerfettoConfig.ALL_CATEGORIES) {
            assertTrue(
                "category '$category' must be its own atrace_categories occurrence",
                config.contains("atrace_categories: \"$category\"\n")
            )
        }
        assertTrue(
            "W9: without SurfaceFlinger's own slices the trace shows the app waiting in dequeueBuffer " +
                "but not what SurfaceFlinger was doing with the buffers",
            config.contains("atrace_categories: \"surfaceflinger\"\n")
        )
        assertFalse(
            "the space-concatenated form is not a valid repeated-field encoding",
            config.contains("atrace_categories: \"sched\" \"freq\"")
        )
        assertTrue(
            "write_into_file without a flush period is reported by Perfetto as a config error and " +
                "loses the trace if the session aborts",
            config.contains("flush_period_ms:")
        )
        assertTrue(
            "W11: flush_period_ms is a top-level TraceConfig field and must be emitted there, " +
                "outside every message",
            config.contains("\nflush_period_ms: 1000\ndata_sources {")
        )
        assertFalse(
            "inside buffers{ } the textproto parser rejects the file on device — this exact " +
                "placement previously failed the capture before it started",
            config.contains("flush_period_ms: 1000\n}")
        )
        assertTrue(
            "without an explicit ring policy the buffer's default is load-bearing and undocumented",
            config.contains("fill_policy: RING_BUFFER")
        )
    }

    /**
     * W11: the checked-in config had drifted from the generator — 10 MB instead of 80 MB, no
     * `fill_policy`, and `flush_period_ms` in the wrong scope. Every re-capture therefore ran a
     * quarter of the intended ring buffer. This pins what the drift changed, so a regeneration that
     * misses one fails loudly here rather than on a device.
     */
    @Test
    fun checkedInConfigCarriesTheGeneratedBufferContract() {
        val file = locatePerfettoConfig() ?: throw AssertionError("tools/perfetto_phase0.cfg is missing")
        val onDisk = file.readText().replace("\r\n", "\n")
        for (line in listOf(
            "size_kb: ${PerfettoConfig.bufferSizeKb(PerfettoConfig.REFERENCE_CORE_COUNT)}",
            "fill_policy: RING_BUFFER",
            "\nflush_period_ms: 1000\ndata_sources {"
        )) {
            assertTrue("tools/perfetto_phase0.cfg is missing '$line'", onDisk.contains(line))
        }
        assertFalse(
            "flush_period_ms must never sit inside buffers{ } — that placement fails on device",
            onDisk.contains("flush_period_ms: 1000\n}")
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
            classify {
                frameIntervalMs = 40f; cadenceMs = 16.6f
                // A reclaim verdict now requires the counters to have actually been read: the flag
                // alone is not a measurement.
                isUnderReclaim = true
                reclaimAvailability = MetricAvailability.MEASURED
            }
        )
        assertEquals(
            Bottleneck.ENCODER_BOUND,
            classify { frameIntervalMs = 40f; cadenceMs = 16.6f; encoderDrainMs = 30f }
        )
        assertEquals(
            Bottleneck.TRACKER_WAIT,
            classify { frameIntervalMs = 40f; cadenceMs = 16.6f; trackerAgeMs = 200f }
        )
        assertEquals(
            "A measured back-buffer wait over half the frame is the present path",
            Bottleneck.PRESENT_LIMITED,
            classify {
                frameIntervalMs = 40f; cadenceMs = 16.6f
                bufferAcquireMs = 25f
                bufferAcquireAvailability = MetricAvailability.MEASURED
            }
        )
    }

    /**
     * P3.0.3: the present-path verdict is deliberately last. A dominant buffer wait must never hide a
     * CPU/GPU/encoder/tracker cause, and a missing wait is not evidence.
     */
    @Test
    fun presentLimitedNeverMasksComputeGpuOrMissingEvidence() {
        val attributor = BottleneckAttributor()
        val input = AttributionInputs()

        fun classify(block: AttributionInputs.() -> Unit): Bottleneck {
            input.reset()
            input.frameIntervalMs = 40f
            input.cadenceMs = 16.6f
            input.block()
            return attributor.attribute(input)
        }

        // GPU and CPU evidence win even when the buffer wait alone would qualify.
        assertEquals(
            Bottleneck.GPU_BOUND,
            classify {
                gpuMs = 30f
                bufferAcquireMs = 30f
                bufferAcquireAvailability = MetricAvailability.MEASURED
            }
        )
        assertEquals(
            Bottleneck.CPU_BOUND,
            classify {
                cpuDrawMs = 35f
                bufferAcquireMs = 30f
                bufferAcquireAvailability = MetricAvailability.MEASURED
            }
        )
        assertEquals(
            Bottleneck.ENCODER_BOUND,
            classify {
                encoderDrainMs = 30f
                bufferAcquireMs = 30f
                bufferAcquireAvailability = MetricAvailability.MEASURED
            }
        )
        assertEquals(
            Bottleneck.TRACKER_WAIT,
            classify {
                trackerAgeMs = 200f
                bufferAcquireMs = 30f
                bufferAcquireAvailability = MetricAvailability.MEASURED
            }
        )

        // A small measured wait is not a present limit; a missing/unavailable wait is not a zero.
        assertEquals(
            Bottleneck.UNKNOWN,
            classify {
                bufferAcquireMs = 1f
                bufferAcquireAvailability = MetricAvailability.MEASURED
            }
        )
        assertEquals(
            Bottleneck.UNKNOWN,
            classify {
                bufferAcquireMs = 30f
                bufferAcquireAvailability = MetricAvailability.UNAVAILABLE
            }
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

    /**
     * W5/C3: a latched pressure flag is a *condition*; only a measured page-scan reclaim is a *cause*.
     * On device 2 the counters were UNAVAILABLE and the single old verdict asserted `MEMORY_RECLAIM`
     * while its own evidence line said `reclaim=false` — a claim the platform never made.
     */
    @Test
    fun latchedPressureIsNotReportedAsReclaim() {
        // A fresh attributor per scenario: evidence is regenerated only when the verdict changes, so
        // reusing one across two MEMORY_PRESSURE cases would read the first case's cached text.
        fun attribute(block: AttributionInputs.() -> Unit): BottleneckAttributor {
            val attributor = BottleneckAttributor()
            val input = AttributionInputs()
            input.frameIntervalMs = 40f
            input.cadenceMs = 16.6f
            input.block()
            attributor.attribute(input)
            return attributor
        }

        // Pressure latched, counters never readable — the exact device-2 shape.
        val unreadable = attribute {
            isMemoryPressured = true
            reclaimAvailability = MetricAvailability.UNAVAILABLE
        }
        assertEquals(Bottleneck.MEMORY_PRESSURE, unreadable.current)
        assertTrue(
            "the evidence must name the condition that actually fired",
            unreadable.evidence.contains("memory pressure latched")
        )
        assertTrue(unreadable.evidence.contains("reclaim=UNAVAILABLE"))
        assertFalse(
            "an unmeasured reclaim must never be asserted as false",
            unreadable.evidence.contains("reclaim=false")
        )

        // Counters readable, no reclaim in progress: still a condition, now explicitly "none measured".
        val noneMeasured = attribute {
            isMemoryPressured = true
            reclaimAvailability = MetricAvailability.MEASURED
            isUnderReclaim = false
        }
        assertEquals(Bottleneck.MEMORY_PRESSURE, noneMeasured.current)
        assertTrue(noneMeasured.evidence.contains("reclaim=none measured"))

        // A measured reclaim is the only thing that earns the cause verdict.
        val measured = attribute {
            isMemoryPressured = true
            reclaimAvailability = MetricAvailability.MEASURED
            isUnderReclaim = true
        }
        assertEquals(Bottleneck.MEMORY_RECLAIM, measured.current)
        assertTrue(measured.evidence.contains("page-scan reclaim active"))
        assertFalse(measured.evidence.contains("reclaim=false"))
    }

    /**
     * A reclaim flag with unreadable counters is not evidence of anything: the counters are what make
     * it a measurement, so the verdict must degrade to the condition rather than the cause.
     */
    @Test
    fun reclaimFlagIsIgnoredWhenTheCountersWereNeverReadable() {
        val attributor = BottleneckAttributor()
        val input = AttributionInputs()
        input.frameIntervalMs = 40f
        input.cadenceMs = 16.6f
        input.isMemoryPressured = true
        input.isUnderReclaim = true
        input.reclaimAvailability = MetricAvailability.UNAVAILABLE

        assertEquals(Bottleneck.MEMORY_PRESSURE, attributor.attribute(input))
        assertFalse(attributor.evidence.contains("reclaim=false"))
    }

    /**
     * W11 evidence freshness. The verdict may stay the same across windows, but the evidence text must
     * describe the *current* window: on device a steady `MEMORY_PRESSURE` line kept printing the
     * 62.2 ms frame time from the first window it was written in while the live p95 was 23–33 ms.
     * Refreshing the text must not change the verdict or any hysteresis.
     */
    @Test
    fun attributorRefreshesEvidenceWhenTheInputsMoveButTheVerdictHolds() {
        val attributor = BottleneckAttributor()
        val input = AttributionInputs()

        input.frameIntervalMs = 40f
        input.cadenceMs = 16.6f
        input.gpuMs = 30f
        assertEquals(Bottleneck.GPU_BOUND, attributor.attribute(input))
        val firstEvidence = attributor.evidence
        assertTrue(firstEvidence.contains("30.0ms"))

        // Same verdict, different measurement: the text must follow the number.
        input.gpuMs = 31f
        assertEquals(Bottleneck.GPU_BOUND, attributor.attribute(input))
        assertEquals("The verdict must not move", Bottleneck.GPU_BOUND, attributor.current)
        assertNotEquals("The evidence must refresh with the inputs", firstEvidence, attributor.evidence)
        assertTrue(attributor.evidence.contains("31.0ms"))

        // A genuine verdict change still refreshes, and still changes the verdict.
        input.gpuMs = 1f
        input.cpuDrawMs = 38f
        assertEquals(Bottleneck.CPU_BOUND, attributor.attribute(input))
        assertTrue(attributor.evidence.contains("cpuDraw"))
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

    /**
     * W2/C2: the back-buffer acquisition wait is a display-pipeline cost, not CPU work. It must be
     * reported in its own right and must NOT appear inside `cpuFrameMs`. On the reference device this
     * is the difference between a 4 ms CPU figure and a 13.6 ms one — and the contaminated figure was
     * what the bottleneck attributor compared against the frame interval.
     */
    @Test
    fun bufferAcquireTimeIsReportedSeparatelyAndNotFoldedIntoTheCpuFigure() {
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink())
        )
        repeat(40) { i ->
            hub.onFrameStart(0L)
            hub.onFrameEnd(
                frameIntervalMs = 16.6f,
                cpuFrameMs = 4.0f,
                vsyncTimestampNs = 0L,
                thermalStatus = 0,
                memoryPressured = false,
                bufferAcquireMs = 9.6f,
                nowNs = i * 100_000_000L
            )
        }

        val availability = hub.availabilityReport().toMap()
        assertEquals(MetricAvailability.MEASURED, availability["cpuFrameMs"])
        assertEquals(MetricAvailability.MEASURED, availability["bufferAcquireMs"])
        assertEquals(4.0f, hub.cpuFrameMsP95(), 0.01f)
        assertEquals(9.6f, hub.bufferAcquireMsP95(), 0.01f)
    }

    /**
     * W2/C2: a still-photo readback is a rare blocking event. Its zero on ordinary frames must not be
     * folded into the window — that would report a p50 describing nothing — and it must not reach
     * `cpuFrameMs` either.
     */
    @Test
    fun snapshotReadbackIsRecordedOnlyWhenASnapshotOccurred() {
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink())
        )
        repeat(20) { i ->
            hub.onFrameStart(0L)
            hub.onFrameEnd(
                frameIntervalMs = 16.6f,
                cpuFrameMs = 3.0f,
                vsyncTimestampNs = 0L,
                thermalStatus = 0,
                memoryPressured = false,
                bufferAcquireMs = 1.0f,
                snapshotReadbackMs = 0f,
                nowNs = i * 100_000_000L
            )
        }
        assertEquals(
            "a zero readback must not count as a sample",
            MetricAvailability.UNAVAILABLE,
            hub.availabilityReport().toMap()["snapshotReadbackMs"]
        )

        hub.onFrameStart(0L)
        hub.onFrameEnd(
            frameIntervalMs = 16.6f,
            cpuFrameMs = 3.0f,
            vsyncTimestampNs = 0L,
            thermalStatus = 0,
            memoryPressured = false,
            bufferAcquireMs = 1.0f,
            snapshotReadbackMs = 42.0f,
            nowNs = 3_000_000_000L
        )
        assertEquals(
            MetricAvailability.MEASURED,
            hub.availabilityReport().toMap()["snapshotReadbackMs"]
        )
        assertEquals(42.0f, hub.snapshotReadbackMsP95(), 0.01f)
    }

    /**
     * W4/C8: an unavailable metric must never print as a value. On the reference device
     * `pageScanReclaim` was UNAVAILABLE — `/proc/vmstat` was unreadable — yet the report printed
     * `pgscanKswapdDelta=0 pgscanDirectDelta=0`, which reads as "measured, no reclaim". That is how the
     * attributor came to emit `MEMORY_RECLAIM` with `reclaim=false`.
     */
    @Test
    fun unavailableMetricsAreNeverPrintedAsValues() {
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink())
        )
        assertEquals(
            MetricAvailability.UNAVAILABLE,
            hub.availabilityReport().toMap()["pageScanReclaim"]
        )

        val report = hub.report()
        assertFalse(
            "an unavailable reclaim counter must not print as 0",
            report.contains("pgscanKswapdDelta=0")
        )
        assertTrue(report.contains("pgscanKswapdDelta=n/a"))
        assertTrue(report.contains("pgscanDirectDelta=n/a"))
        assertFalse(
            "an unavailable reclaim state must not print as false",
            report.contains("underReclaim=false")
        )
    }

    /**
     * W3/C6: LAT produced no value across 61 device reports and the report could not say why. The
     * probe's state distinguishes "never armed" (a wiring gap) from "armed, awaiting a frame" (an
     * ordering gap) — different problems with different owners.
     */
    @Test
    fun activationProbeStateExplainsAnAbsentLat() {
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink())
        )

        val unarmed = hub.report()
        assertTrue(unarmed.contains("state=NOT_ARMED"))
        assertFalse(
            "an absent LAT must not claim a budget verdict",
            unarmed.contains("withinBudget=false")
        )
        assertTrue(unarmed.contains("withinBudget=n/a"))

        hub.activation.markPackageReady(1_000_000_000L)
        assertTrue(hub.report().contains("state=AWAITING_FIRST_FRAME"))

        hub.activation.markFramePresented(1_300_000_000L)
        val measured = hub.report()
        assertTrue(measured.contains("state=MEASURED"))
        assertTrue("300 ms is inside the 650 ms budget", measured.contains("withinBudget=true"))
    }

    /**
     * W7/C9: the engine-owned GPU total rose ~4 MB on device 2 while the governor was demoting to the
     * lowest texture cap, and a single figure could not say which pool did it — they have different
     * owners and different trim paths. Both components are reported alongside the sum.
     */
    @Test
    fun engineOwnedGpuBytesIsReportedAsItsTwoComponents() {
        val rtBytes = 64L * 1024L * 1024L
        val textureBytes = 8L * 1024L * 1024L
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink()),
            engineRenderTargetBytes = { rtBytes },
            engineTextureBytes = { textureBytes }
        )
        hub.onFrameStart(0L)
        hub.onFrameEnd(16.6f, 5f, 0L, 0, false, nowNs = 0L)

        assertEquals(rtBytes, hub.memory.rtPoolBytes)
        assertEquals(textureBytes, hub.memory.textureCacheBytes)

        val report = hub.report()
        assertTrue("the sum must still be reported", report.contains("engineOwnedGpuBytes=${rtBytes + textureBytes}"))
        assertTrue("the render-target pool must be reported", report.contains("rtPoolBytes=$rtBytes"))
        assertTrue("the texture cache must be reported", report.contains("textureCacheBytes=$textureBytes"))
    }

    /**
     * W11: process PSS and a Lens budget are different quantities. `residentRamMb` is `totalPss` for
     * the whole process; the reference's 150 MB is a Lens-package target. The report must say which
     * scope it is printing, and must not fabricate a Lens figure the engine cannot measure.
     */
    @Test
    fun residentRamIsReportedAsWholeProcessAndNoLensFigureIsInvented() {
        val sampler = ProcessMemorySampler(FakeMemoryBackend())
        sampler.maybeSample(0L)

        assertEquals(MemoryScope.WHOLE_PROCESS, sampler.residentScope)
        assertTrue("no Lens-scoped measurement exists", sampler.lensAttributableMb.isNaN())
        assertEquals(
            MetricAvailability.UNAVAILABLE,
            sampler.lensAttributableMbAvailability
        )

        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink())
        )
        hub.onFrameStart(0L)
        hub.onFrameEnd(16.6f, 5f, 0L, 0, false, nowNs = 0L)
        val report = hub.report()
        assertTrue("the scope must be stated in the report", report.contains("scope=WHOLE_PROCESS"))
        assertTrue("an unmeasurable Lens figure prints as n/a", report.contains("lensAttributableMb=n/a"))
        assertEquals(
            MetricAvailability.UNAVAILABLE,
            hub.availabilityReport().toMap()["lensAttributableMb"]
        )
    }

    // ---------------------------------------------------------------------------------------------
    // P3.0 — measurement-integrity prerequisites
    // ---------------------------------------------------------------------------------------------

    /**
     * W5 separated "reclaim measured" from "pressure latched", but the production path never supplied
     * the availability input. A readable vmstat with a rising scan count must therefore reach
     * MEMORY_RECLAIM, not stay pinned to MEMORY_PRESSURE.
     */
    @Test
    fun measuredReclaimAvailabilityReachesTheAttributor() {
        var pgscan = 100_000L
        val backend = object : ProcessMemoryBackend {
            override fun totalPssKb(): Long = 900_000L
            override fun javaHeapBytes(): Long = 12_000_000L
            override fun nativeHeapBytes(): Long = 3_000_000L
            override fun readVmstat(): VmstatSnapshot =
                VmstatSnapshot(pgscanKswapd = pgscan, pgscanDirect = 0L)
        }
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = backend,
            tracing = FrameTracing(RecordingTraceSink())
        )

        // First sample establishes the baseline; the second, 2 s later, shows reclaim climbing.
        hub.onFrameStart(0L)
        hub.onFrameEnd(40f, 5f, 1_000_000L, 0, false, nowNs = 0L)
        pgscan += 50_000L
        hub.onFrameStart(0L)
        hub.onFrameEnd(40f, 5f, 17_666_667L, 0, false, nowNs = 2_000_000_000L)

        assertEquals(MetricAvailability.MEASURED, hub.availabilityReport().toMap()["pageScanReclaim"])
        assertEquals(Bottleneck.MEMORY_RECLAIM, hub.attributor.current)
        assertTrue(hub.attributor.evidence.contains("page-scan reclaim active"))
    }

    /**
     * The negative control: an unreadable vmstat is `UNAVAILABLE`, not a measured zero, and pressure
     * alone is MEMORY_PRESSURE — the evidence must say the reclaim signal was unavailable.
     */
    @Test
    fun unreadableReclaimIsUnavailableAndNeverReportedAsFalse() {
        val backend = object : ProcessMemoryBackend {
            override fun totalPssKb(): Long = 900_000L
            override fun javaHeapBytes(): Long = 12_000_000L
            override fun nativeHeapBytes(): Long = 3_000_000L
            override fun readVmstat(): VmstatSnapshot? = null
        }
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = backend,
            tracing = FrameTracing(RecordingTraceSink())
        )

        hub.onFrameStart(0L)
        hub.onFrameEnd(40f, 5f, 0L, 0, memoryPressured = true, nowNs = 0L)

        assertEquals(MetricAvailability.UNAVAILABLE, hub.availabilityReport().toMap()["pageScanReclaim"])
        assertEquals(Bottleneck.MEMORY_PRESSURE, hub.attributor.current)
        assertTrue(hub.attributor.evidence.contains("reclaim=UNAVAILABLE"))
        assertFalse(hub.attributor.evidence.contains("reclaim=false"))
        val report = hub.report()
        assertTrue(report.contains("thermalStatus=0(NONE)"))
        assertTrue("headroom with no provider is n/a", report.contains("headroom=n/a"))
    }

    /**
     * P3.0.2: the report carries the thermal status and a rate-limited headroom sample. Headroom is a
     * platform forecast, so it is ESTIMATED; an absent value prints n/a.
     */
    @Test
    fun thermalStatusAndHeadroomAreReportedAndSampledAtMostOncePerSecond() {
        var calls = 0
        var headroom = 0.75f
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink()),
            thermalHeadroomProvider = { calls++; headroom }
        )

        hub.onFrameStart(0L)
        hub.onFrameEnd(16.6f, 5f, 0L, PowerManager.THERMAL_STATUS_MODERATE, false, nowNs = 0L)
        assertEquals(1, calls)
        var availability = hub.availabilityReport().toMap()
        assertEquals(MetricAvailability.ESTIMATED, availability["thermalHeadroom"])
        var report = hub.report()
        assertTrue(report.contains("thermalStatus=2(MODERATE)"))
        assertTrue(report.contains("headroom=0.75"))

        // Inside the sampling interval: the provider is not called again.
        hub.onFrameStart(0L)
        hub.onFrameEnd(16.6f, 5f, 0L, PowerManager.THERMAL_STATUS_MODERATE, false, nowNs = 500_000_000L)
        assertEquals(1, calls)

        // Past it: one new sample.
        hub.onFrameStart(0L)
        hub.onFrameEnd(16.6f, 5f, 0L, PowerManager.THERMAL_STATUS_SEVERE, false, nowNs = 1_500_000_000L)
        assertEquals(2, calls)
        assertEquals(PowerManager.THERMAL_STATUS_SEVERE, hub.lastThermalStatus)
        assertTrue(hub.report().contains("thermalStatus=3(SEVERE)"))

        // A non-finite provider value is unavailable, never reported as a number.
        headroom = Float.NaN
        hub.onFrameStart(0L)
        hub.onFrameEnd(16.6f, 5f, 0L, PowerManager.THERMAL_STATUS_SEVERE, false, nowNs = 3_000_000_000L)
        availability = hub.availabilityReport().toMap()
        assertEquals(MetricAvailability.UNAVAILABLE, availability["thermalHeadroom"])
        report = hub.report()
        assertTrue(report.contains("headroom=n/a"))
    }

    /**
     * P3.3: owner-target accounting must distinguish a wired provider returning zero (no TAA/OIT/MSAA
     * targets allocated) from an unwired provider (unavailable). Printing one as the other is the
     * exact ambiguity the rest of the instrumentation avoids.
     */
    @Test
    fun ownerTargetAccountingDistinguishesZeroFromUnavailable() {
        val wiredZero = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink()),
            renderOwnerTargetBytes = { 0L }
        )
        wiredZero.onFrameStart(0L)
        wiredZero.onFrameEnd(16.6f, 5f, 0L, 0, false, nowNs = 0L)
        assertEquals(
            MetricAvailability.ESTIMATED,
            wiredZero.availabilityReport().toMap()["renderOwnerTargetBytes"]
        )
        assertTrue(wiredZero.report().contains("renderOwnerTargetBytes=0"))

        val unwired = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink())
        )
        unwired.onFrameStart(0L)
        unwired.onFrameEnd(16.6f, 5f, 0L, 0, false, nowNs = 0L)
        assertEquals(
            MetricAvailability.UNAVAILABLE,
            unwired.availabilityReport().toMap()["renderOwnerTargetBytes"]
        )
        assertTrue(unwired.report().contains("renderOwnerTargetBytes=n/a"))

        // A negative/exception result is unavailable, never a fabricated zero.
        val broken = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink()),
            renderOwnerTargetBytes = { -1L }
        )
        broken.onFrameStart(0L)
        broken.onFrameEnd(16.6f, 5f, 0L, 0, false, nowNs = 0L)
        assertEquals(
            MetricAvailability.UNAVAILABLE,
            broken.availabilityReport().toMap()["renderOwnerTargetBytes"]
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
