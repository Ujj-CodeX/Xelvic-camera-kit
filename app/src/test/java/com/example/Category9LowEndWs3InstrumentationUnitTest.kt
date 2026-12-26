package com.example

import com.example.engine.capture.AnalysisFrame
import com.example.engine.capture.CameraSession
import com.example.engine.capture.FrameClock
import com.example.engine.debug.AttributionInputs
import com.example.engine.debug.Bottleneck
import com.example.engine.debug.BottleneckAttributor
import com.example.engine.debug.FrameTracing
import com.example.engine.debug.GpuTimerBackend
import com.example.engine.debug.MetricAvailability
import com.example.engine.debug.Phase0Telemetry
import com.example.engine.debug.ProcessMemoryBackend
import com.example.engine.debug.TimedRollingStats
import com.example.engine.debug.TraceSink
import com.example.engine.debug.TrackerTelemetry
import com.example.engine.debug.VmstatSnapshot
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.perception.FaceGeometryProvider
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.perception.ProviderConfig
import com.example.engine.signal.SignalPipeline
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Low-end performance correction — WS-3 (telemetry signal integrity) and WS-6 instrumentation-only.
 *
 * Pins: time-bounded rolling windows, buffer-acquisition ordering (no GL call before the timed
 * interval), present-wait attribution, per-filter epoch isolation, and tracker/provider telemetry.
 */
class Category9LowEndWs3InstrumentationUnitTest {

    @After
    fun tearDown() {
        FrameClock.customElapsedRealtimeSource = null
    }

    // ---------------------------------------------------------------------------------------------
    // Time-bounded windows
    // ---------------------------------------------------------------------------------------------

    @Test
    fun timedRollingStatsEvictsSamplesOlderThanTheWindow() {
        val stats = TimedRollingStats(capacity = 8, windowNs = 1_000_000_000L)
        stats.add(100f, 0L)
        // Fill inside the window: capacity also bounds the live samples.
        for (i in 1..7) stats.add(10f, i * 100_000_000L)
        assertEquals(8, stats.size)
        assertEquals(100f, stats.p95(), 0.01f)

        // One second later the t=0 outlier is outside the window and must be gone.
        stats.add(10f, 1_000_000_000L)
        assertTrue("the old outlier must be evicted", stats.p95() <= 10f)
        assertTrue(stats.max <= 10f)
    }

    @Test
    fun timedRollingStatsIsEmptyAfterTheWindowPasses() {
        val stats = TimedRollingStats(capacity = 8, windowNs = 500_000_000L)
        stats.add(42f, 0L)
        assertEquals(1, stats.size)
        // Non-finite samples are never recorded.
        stats.add(Float.NaN, 1_000_000_000L)
        assertEquals(1, stats.size)

        // A valid sample after the window evicts the stale one.
        stats.add(7f, 1_000_000_000L)
        assertEquals(1, stats.size)
        assertEquals(7f, stats.p50(), 0.01f)

        // A fresh stats object stays empty (NaN), never 0.
        assertTrue(TimedRollingStats(4, 500_000_000L).p50().isNaN())
    }

    @Test
    fun telemetryWindowsAreBoundedInTimeNotJustFrames() {
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink()),
            statsWindowMs = 1_000L
        )
        // Ten slow frames over 0.9 s.
        for (i in 0..9) {
            hub.onFrameStart(0L)
            hub.onFrameEnd(40f, 80f, 0L, 0, false, bufferAcquireMs = 1f, nowNs = i * 100_000_000L)
        }
        assertEquals(80f, hub.cpuFrameMsP95(), 0.01f)

        // Fast frames starting 1.1 s later: the slow window has expired, so the p95 must drop.
        for (i in 0..3) {
            val t = 2_000_000_000L + i * 50_000_000L
            hub.onFrameStart(0L)
            hub.onFrameEnd(16.6f, 5f, 0L, 0, false, bufferAcquireMs = 1f, nowNs = t)
        }
        assertEquals("old 80 ms frames must not survive past the window", 5f, hub.cpuFrameMsP95(), 0.01f)
    }

    // ---------------------------------------------------------------------------------------------
    // Buffer-acquisition ordering
    // ---------------------------------------------------------------------------------------------

    @Test
    fun frameStartMakesNoGlCallAndGpuTimerOpensInsideTheAcquisitionInterval() {
        val backend = FakeGpuBackend()
        val hub = Phase0Telemetry(
            gpuTimerBackend = backend,
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink())
        )

        // Opening the trace section must not touch GL: the first GL call dequeues the back buffer
        // and must happen inside the caller's timed acquisition interval.
        hub.onFrameStart(0L)
        assertEquals("onFrameStart must not create a GPU query", 0, backend.generatedCount)
        assertTrue("onFrameStart must not probe GL support", backend.supportProbes == 0)

        // beginGpuFrame is the first GL operation of the timed interval.
        hub.beginGpuFrame(0L)
        assertEquals("beginGpuFrame opens the query", 1, backend.generatedCount)

        hub.onFrameEnd(16.6f, 5f, 0L, 0, false, bufferAcquireMs = 13f, nowNs = 100_000_000L)
        assertEquals(MetricAvailability.MEASURED, hub.availabilityReport().toMap()["bufferAcquireMs"])
        assertEquals(13f, hub.bufferAcquireMsP95(), 0.01f)
    }

    // ---------------------------------------------------------------------------------------------
    // Present wait and attribution evidence
    // ---------------------------------------------------------------------------------------------

    @Test
    fun presentWaitIsReportedSeparatelyAndClassifiesPresentLimited() {
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink())
        )
        // Frame 40 ms, CPU 5 ms, dequeue 1 ms, but the GL thread spends 30 ms outside onDrawFrame
        // (swap/queue wait) — the present path is the limit.
        hub.onFrameStart(0L)
        hub.onFrameEnd(
            frameIntervalMs = 40f,
            cpuFrameMs = 5f,
            vsyncTimestampNs = 0L,
            thermalStatus = 0,
            memoryPressured = false,
            bufferAcquireMs = 1f,
            nowNs = 0L,
            presentWaitMs = 30f
        )

        val availability = hub.availabilityReport().toMap()
        assertEquals(MetricAvailability.MEASURED, availability["presentWaitMs"])
        assertEquals(30f, hub.presentWaitMsP95(), 0.01f)
        assertEquals(Bottleneck.PRESENT_LIMITED, hub.attributor.current)
        assertTrue(hub.attributor.evidence.contains("present wait"))
        assertTrue(hub.report().contains("presentWaitMs p50=30.00"))
    }

    @Test
    fun attributionEvidenceExposesCpuGpuAndPresent() {
        val attributor = BottleneckAttributor()
        val input = AttributionInputs()

        input.reset()
        input.frameIntervalMs = 40f
        input.cadenceMs = 16.6f
        input.cpuDrawMs = 35f
        input.gpuMs = 10f
        input.presentWaitMs = 4f
        input.presentWaitAvailability = MetricAvailability.MEASURED
        assertEquals(Bottleneck.CPU_BOUND, attributor.attribute(input))
        assertTrue(attributor.evidence.contains("cpuDraw"))
        assertTrue(attributor.evidence.contains("gpu=10.0ms"))
        assertTrue(attributor.evidence.contains("present=4.0ms"))

        input.reset()
        input.frameIntervalMs = 40f
        input.cadenceMs = 16.6f
        input.gpuMs = 30f
        input.presentWaitMs = 2f
        input.presentWaitAvailability = MetricAvailability.MEASURED
        assertEquals(Bottleneck.GPU_BOUND, attributor.attribute(input))
        assertTrue(attributor.evidence.contains("present=2.0ms"))
    }

    @Test
    fun missingPresentWaitIsNotTreatedAsZeroOrAsEvidence() {
        val attributor = BottleneckAttributor()
        val input = AttributionInputs()
        input.frameIntervalMs = 40f
        input.cadenceMs = 16.6f
        // A large present wait that was never measured must not classify.
        input.presentWaitMs = 30f
        input.presentWaitAvailability = MetricAvailability.UNAVAILABLE
        assertEquals(Bottleneck.UNKNOWN, attributor.attribute(input))
        assertFalse(attributor.evidence.contains("present wait"))
    }

    // ---------------------------------------------------------------------------------------------
    // Per-filter epoch isolation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun epochChangeClearsWindowsAndTagsEveryReport() {
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink())
        )
        hub.beginEpoch("filter_a", 0L)
        hub.onFrameStart(0L)
        hub.onFrameEnd(40f, 80f, 0L, 0, false, bufferAcquireMs = 20f, nowNs = 100_000_000L)
        assertEquals(1L, hub.epochId)
        assertTrue(hub.report().contains("epoch=1 lens=filter_a"))

        // A Lens switch is a telemetry boundary: nothing from filter_a may leak into filter_b.
        hub.beginEpoch("filter_b", 200_000_000L)
        assertEquals(2L, hub.epochId)
        assertEquals("filter_b", hub.epochPackage)
        assertEquals(0L, hub.frameCount)
        assertEquals(MetricAvailability.UNAVAILABLE, hub.availabilityReport().toMap()["cpuFrameMs"])
        assertEquals(MetricAvailability.UNAVAILABLE, hub.availabilityReport().toMap()["presentWaitMs"])

        hub.onFrameStart(0L)
        hub.onFrameEnd(16.6f, 5f, 0L, 0, false, bufferAcquireMs = 1f, nowNs = 300_000_000L)
        assertEquals(5f, hub.cpuFrameMsP95(), 0.01f)
        val report = hub.report()
        assertTrue(report.contains("epoch=2 lens=filter_b"))
        assertTrue(report.contains("windowMs="))
    }

    // ---------------------------------------------------------------------------------------------
    // WS-6 tracker instrumentation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun trackerTelemetryIsExposedInTheReport() {
        val snapshot = TrackerTelemetry(
            targetCadenceHz = 24,
            measuredTrackerRateHz = 14.52f,
            cameraArrivalRateHz = 14.48f,
            providerCadenceDeferredCount = 3,
            framesSkippedBeforeConversionCount = 2,
            sessionCadenceThrottledCount = 1,
            framesDroppedCount = 4,
            inferenceInFlight = true
        )
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink()),
            trackerTelemetryProvider = { snapshot }
        )
        assertEquals(
            MetricAvailability.MEASURED,
            hub.availabilityReport().toMap()["trackerTelemetry"]
        )
        val report = hub.report()
        assertTrue(report.contains("targetHz=24"))
        assertTrue(report.contains("measuredHz=14.52"))
        assertTrue(report.contains("cameraArrivalHz=14.48"))
        assertTrue(report.contains("providerCadenceDeferred=3"))
        assertTrue(report.contains("skippedBeforeConversion=2"))
        assertTrue(report.contains("sessionCadenceThrottled=1"))
        assertTrue(report.contains("framesDropped=4"))
        assertTrue(report.contains("inferenceInFlight=true"))
    }

    @Test
    fun trackerTelemetryIsUnavailableNotZeroWhenUnwired() {
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink())
        )
        assertEquals(
            MetricAvailability.UNAVAILABLE,
            hub.availabilityReport().toMap()["trackerTelemetry"]
        )
        val report = hub.report()
        assertTrue(report.contains("targetHz=n/a"))
        assertTrue(report.contains("measuredHz=n/a"))
        assertTrue(report.contains("cameraArrivalHz=n/a"))
        assertTrue(report.contains("providerCadenceDeferred=n/a"))
    }

    @Test
    fun trackerStageLatenciesAndResultAgeAreRecordedOnlyWhenMeasured() {
        val hub = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(RecordingTraceSink())
        )
        // Frames without tracker data must leave the metrics UNAVAILABLE, never zero.
        hub.onFrameStart(0L)
        hub.onFrameEnd(16.6f, 5f, 0L, 0, false, nowNs = 0L)
        var availability = hub.availabilityReport().toMap()
        assertEquals(MetricAvailability.UNAVAILABLE, availability["resultAgeMs"])
        assertEquals(MetricAvailability.UNAVAILABLE, availability["conversionMs"])
        assertEquals(MetricAvailability.UNAVAILABLE, availability["inferenceMs"])
        assertTrue(hub.report().contains("resultAge p50=n/a"))

        hub.onFrameStart(0L)
        hub.onFrameEnd(
            16.6f, 5f, 0L, 0, false,
            trackerAgeMs = 25f,
            nowNs = 100_000_000L,
            conversionMs = 4f,
            inferenceMs = 12f
        )
        availability = hub.availabilityReport().toMap()
        assertEquals(MetricAvailability.MEASURED, availability["resultAgeMs"])
        assertEquals(25f, hub.resultAgeMsP95(), 0.01f)
        assertEquals(4f, hub.conversionMsP95(), 0.01f)
        assertEquals(12f, hub.inferenceMsP95(), 0.01f)
        val report = hub.report()
        assertTrue(report.contains("resultAge p50=25.00"))
        assertTrue(report.contains("conversion p50=4.00"))
        assertTrue(report.contains("inference p50=12.00"))
    }

    @Test
    fun cameraSessionExposesArrivalRateAndProviderCounters() {
        var fakeClockNs = 10_000_000_000L
        FrameClock.customElapsedRealtimeSource = { fakeClockNs }

        val provider = object : FaceGeometryProvider {
            override val modelSha256: String = FaceGeometrySnapshot.EXPECTED_MODEL_SHA256
            override val providerCadenceDeferredCount: Int = 7
            override val framesDroppedCount: Int = 5
            override val framesSkippedBeforeConversionCount: Int = 2
            override val inferenceInFlight: Boolean = true
            override fun start(config: ProviderConfig) {}
            override fun stop() {}
            override fun setListener(listener: (FaceGeometrySnapshot) -> Unit) {}
            override fun submit(frame: AnalysisFrame) {
                frame.imageProxy?.close()
            }
        }
        val session = CameraSession(
            provider = provider,
            signalPipeline = SignalPipeline(),
            governor = PerformanceGovernor(context = null, isLowEndDevice = false)
        )
        assertEquals(7, session.providerCadenceDeferredCount)
        assertEquals(5, session.providerFramesDroppedCount)
        assertEquals(2, session.providerFramesSkippedBeforeConversionCount)
        assertTrue(session.providerInferenceInFlight)

        // Two arrivals 600 ms apart → the 500 ms window completes at the second arrival.
        assertTrue(session.submitAnalysisFrame(imageProxy = null, timestampNs = fakeClockNs, arrivalElapsedRealtimeNs = fakeClockNs))
        fakeClockNs += 600_000_000L
        assertTrue(session.submitAnalysisFrame(imageProxy = null, timestampNs = fakeClockNs, arrivalElapsedRealtimeNs = fakeClockNs))
        assertEquals(2f / 0.6f, session.measuredCameraArrivalRateHz, 0.05f)
    }

    // ---------------------------------------------------------------------------------------------
    // Fakes
    // ---------------------------------------------------------------------------------------------

    private class FakeGpuBackend(private val supported: Boolean = true) : GpuTimerBackend {
        var generatedCount = 0
            private set
        var supportProbes = 0
            private set
        private var nextId = 1

        override fun isSupported(): Boolean {
            supportProbes++
            return supported
        }

        override fun genQuery(): Int {
            if (!supported) return 0
            generatedCount++
            return nextId++
        }

        override fun deleteQuery(queryId: Int) = Unit
        override fun beginQuery(queryId: Int) = Unit
        override fun endQuery(queryId: Int) = Unit
        override fun isResultAvailable(queryId: Int): Boolean = false
        override fun resultNs(queryId: Int): Long = -1L
        override fun isDisjoint(): Boolean = false
    }

    private class FakeMemoryBackend : ProcessMemoryBackend {
        override fun totalPssKb(): Long = 900_000L
        override fun javaHeapBytes(): Long = 12_000_000L
        override fun nativeHeapBytes(): Long = 3_000_000L
        override fun readVmstat(): VmstatSnapshot = VmstatSnapshot(pgscanKswapd = 0L, pgscanDirect = 0L)
    }

    private class RecordingTraceSink : TraceSink {
        override fun isEnabled(): Boolean = true
        override fun beginSection(name: String) {}
        override fun endSection() {}
    }
}
