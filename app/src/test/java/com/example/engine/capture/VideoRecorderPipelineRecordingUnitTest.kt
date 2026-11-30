package com.example.engine.capture

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Focused regression tests for the video-recording correctness fixes (R1–R6).
 *
 * These run on the JVM/Robolectric, so no real hardware encoder is available. That makes the
 * no-encoder paths directly testable, which is exactly where the original defects lived: the
 * pipeline used to write a 24-byte `ftyp`-only "MP4" and report success.
 */
class VideoRecorderPipelineRecordingUnitTest {

    private val framePeriodNs = 33_333_333L
    private val tempFiles = ArrayList<File>()

    @After
    fun tearDown() {
        FrameClock.customElapsedRealtimeSource = null
        for (f in tempFiles) {
            try {
                f.delete()
            } catch (_: Throwable) {
            }
        }
        tempFiles.clear()
    }

    private fun newOutputFile(name: String): File {
        val f = File(System.getProperty("java.io.tmpdir"), "xelvic_${name}_${System.nanoTime()}.mp4")
        tempFiles.add(f)
        return f
    }

    private fun trackingPipeline(output: File, enableAudio: Boolean = true): VideoRecorderPipeline {
        val recorder = VideoRecorderPipeline()
        assertTrue(
            recorder.startRecording(
                VideoRecorderPipeline.RecordingConfig(
                    outputFile = output,
                    width = 720,
                    height = 1280,
                    enableAudio = enableAudio,
                    useHardwareCodec = false
                )
            )
        )
        return recorder
    }

    // ---------------------------------------------------------------- R1

    @Test
    fun testNoEncoderNeverProducesAPlayableFileAndReportsFailure() {
        val out = newOutputFile("no_encoder")
        val recorder = trackingPipeline(out)

        assertTrue(recorder.recordComposedFrame(1_000_000_000L))
        assertTrue(recorder.recordComposedFrame(1_033_333_333L))

        val result = recorder.stopRecording()

        assertEquals(VideoRecorderPipeline.State.ERROR, recorder.state)
        assertNotNull("Failure must be surfaced to the caller", result.errorMessage)
        assertFalse("A failed recording must not leave a file behind", out.exists())
        assertEquals(0L, out.length())
    }

    @Test
    fun testHardwareEncoderInitializationFailureIsReportedAndLeavesNoFile() {
        val out = newOutputFile("hw_init_failure")
        val recorder = VideoRecorderPipeline()
        val started = recorder.startRecording(
            VideoRecorderPipeline.RecordingConfig(
                outputFile = out,
                width = 1280,
                height = 720,
                enableAudio = false,
                useHardwareCodec = true
            )
        )

        // On a JVM/Robolectric host no usable hardware AVC encoder + surface + muxer stack exists,
        // so the request must be rejected outright rather than silently downgraded.
        assertFalse("Hardware path must not silently succeed without an encoder", started)
        assertEquals(VideoRecorderPipeline.State.ERROR, recorder.state)
        assertNotNull(recorder.lastError)
        assertFalse("No output file may be left after an init failure", out.exists())
    }

    @Test
    fun testStopAfterInitFailureReportsErrorAndDoesNotFabricateAFile() {
        val out = newOutputFile("init_failure_stop")
        val recorder = VideoRecorderPipeline()
        recorder.startRecording(
            VideoRecorderPipeline.RecordingConfig(
                outputFile = out,
                width = 1280,
                height = 720,
                enableAudio = false,
                useHardwareCodec = true
            )
        )
        val result = recorder.stopRecording()
        assertNotNull("stopRecording after a failed start must explain itself", result.errorMessage)
        assertFalse(out.exists())
        assertEquals(VideoRecorderPipeline.State.ERROR, recorder.state)
    }

    // ---------------------------------------------------------------- R3

    @Test
    fun testDuplicateRenderFramesAreNotResubmitted() {
        val recorder = trackingPipeline(newOutputFile("dupes"))

        assertTrue(recorder.recordComposedFrame(1_000_000_000L))
        repeat(9) {
            assertTrue("Duplicate frames are ignored, not errors", recorder.recordComposedFrame(1_000_000_000L))
        }
        assertEquals("One camera sample => exactly one encoded frame", 1, recorder.recordedFrameCount)
        assertEquals(0L, recorder.lastSubmittedPresentationTimeNs)
    }

    @Test
    fun testTimestampsFollowTheRealCameraClockWithoutSyntheticMillisecondSteps() {
        val recorder = trackingPipeline(newOutputFile("real_clock"))

        var ts = 1_000_000_000L
        repeat(3) {
            assertTrue(recorder.recordComposedFrame(ts))
            ts += framePeriodNs
        }

        assertEquals(3, recorder.recordedFrameCount)
        // Last PTS must reflect 2 real frame periods (~66.6 ms), not 2 synthetic +1 ms steps.
        assertEquals(66_666_000L, recorder.lastSubmittedPresentationTimeNs)
        assertEquals(66L, recorder.durationMs)
    }

    @Test
    fun testOutOfOrderTimestampsAreRejected() {
        val recorder = trackingPipeline(newOutputFile("out_of_order"))

        assertTrue(recorder.recordComposedFrame(1_000_000_000L))
        assertTrue(recorder.recordComposedFrame(1_033_333_333L))
        val ptsBefore = recorder.lastSubmittedPresentationTimeNs

        assertTrue("Regressive samples are ignored", recorder.recordComposedFrame(1_010_000_000L))
        assertEquals("A regressed sample must not be encoded", 2, recorder.recordedFrameCount)
        assertEquals(ptsBefore, recorder.lastSubmittedPresentationTimeNs)
    }

    // ---------------------------------------------------------------- R6

    @Test
    fun testAudioAndVideoShareOneMonotonicClockBase() {
        val recorder = trackingPipeline(newOutputFile("shared_clock"))

        // Video establishes the baseline.
        assertTrue(recorder.recordComposedFrame(5_000_000_000L))
        assertEquals(0L, recorder.lastSubmittedPresentationTimeNs)

        // Audio 10 ms later on the same base must land exactly 10 ms into the timeline.
        val pcm = ByteArray(2048) { idx -> (idx and 0x7F).toByte() }
        assertTrue(recorder.feedPcmAudioSamples(pcm, pcm.size, 5_010_000_000L))
        assertEquals(10_000L, recorder.lastAudioPresentationTimeUs)

        // Video 33.3 ms after its first sample.
        assertTrue(recorder.recordComposedFrame(5_033_333_333L))
        assertEquals(33_333_000L, recorder.lastSubmittedPresentationTimeNs)
    }

    @Test
    fun testAudioFirstThenVideoKeepsASharedOrigin() {
        val recorder = trackingPipeline(newOutputFile("audio_first"))
        val pcm = ByteArray(1024) { idx -> (idx and 0x3F).toByte() }

        // Audio arrives before any video frame and therefore sets the shared baseline.
        assertTrue(recorder.feedPcmAudioSamples(pcm, pcm.size, 8_000_000_000L))
        assertEquals(0L, recorder.lastAudioPresentationTimeUs)

        // The first video frame 20 ms later is placed relative to that same origin, not at 0.
        assertTrue(recorder.recordComposedFrame(8_020_000_000L))
        assertEquals(20_000_000L, recorder.lastSubmittedPresentationTimeNs)
    }

    @Test
    fun testAudioDefaultTimestampUsesTheFrameClock() {
        val fakeClockNs = longArrayOf(9_000_000_000L)
        FrameClock.customElapsedRealtimeSource = { fakeClockNs[0] }

        val recorder = trackingPipeline(newOutputFile("audio_default_clock"))
        val pcm = ByteArray(512) { 0 }

        assertTrue(recorder.feedPcmAudioSamples(pcm, pcm.size))
        assertEquals("Default audio timestamp must come from FrameClock", 0L, recorder.lastAudioPresentationTimeUs)

        fakeClockNs[0] += 20_000_000L
        assertTrue(recorder.feedPcmAudioSamples(pcm, pcm.size))
        assertEquals(20_000L, recorder.lastAudioPresentationTimeUs)
    }

    // ---------------------------------------------------------------- R2

    @Test
    fun testEncoderDimensionsPreserveAspectRatioWithinEncoderCaps() {
        // Portrait preview 1080x2340 on a 1920x1080-class AVC encoder.
        val dims = resolveEncoderDimensions(
            requestedWidth = 1080,
            requestedHeight = 2340,
            maxWidth = 1920,
            maxHeight = 1080,
            widthAlignment = 2,
            heightAlignment = 2,
            isSizeSupported = { w, h -> w <= 1920 && h <= 1080 && w * h <= 1920 * 1080 }
        )

        assertNotNull("A supported size must be found", dims)
        dims!!
        assertTrue("Height must respect the encoder cap", dims.height <= 1080)
        // Aspect ratio must be preserved within one alignment unit of rounding.
        val requestedAspect = 1080.0 / 2340.0
        val actualAspect = dims.width.toDouble() / dims.height.toDouble()
        assertTrue(
            "Aspect must be preserved: requested=$requestedAspect actual=$actualAspect",
            kotlin.math.abs(actualAspect - requestedAspect) < 0.01
        )
        assertTrue("Dimensions must be even for AVC", dims.width % 2 == 0 && dims.height % 2 == 0)
    }

    @Test
    fun testEncoderDimensionsScaleDownUntilSupported() {
        // Landscape request that only fits when reduced; nothing above 1280 wide is supported.
        val dims = resolveEncoderDimensions(
            requestedWidth = 1920,
            requestedHeight = 1080,
            maxWidth = 1920,
            maxHeight = 1080,
            widthAlignment = 16,
            heightAlignment = 16,
            isSizeSupported = { w, h -> w <= 1280 && h <= 720 }
        )

        assertNotNull(dims)
        dims!!
        assertTrue("Must fall back to a supported size", dims.scaledDown)
        assertTrue(dims.width <= 1280 && dims.height <= 720)
        assertTrue(dims.width % 16 == 0 && dims.height % 16 == 0)
    }

    @Test
    fun testEncoderDimensionsReturnNullWhenNothingIsSupported() {
        val dims = resolveEncoderDimensions(
            requestedWidth = 1920,
            requestedHeight = 1080,
            maxWidth = 1920,
            maxHeight = 1080,
            widthAlignment = 2,
            heightAlignment = 2,
            isSizeSupported = { _, _ -> false }
        )
        assertNull("Unsupported dimensions must fail rather than guess a size", dims)
    }

    @Test
    fun testEncoderDimensionsNeverExceedRequestedAspectWhenCapping() {
        // Independent clamping of a landscape preview must not distort it.
        val dims = resolveEncoderDimensions(
            requestedWidth = 2340,
            requestedHeight = 1080,
            maxWidth = 1920,
            maxHeight = 1280,
            widthAlignment = 2,
            heightAlignment = 2,
            isSizeSupported = { w, h -> w <= 1920 && h <= 1280 }
        )
        assertNotNull(dims)
        dims!!
        val requestedAspect = 2340.0 / 1080.0
        val actualAspect = dims.width.toDouble() / dims.height.toDouble()
        assertTrue(
            "Landscape aspect must survive capping: requested=$requestedAspect actual=$actualAspect",
            kotlin.math.abs(actualAspect - requestedAspect) < 0.05
        )
    }

    // ---------------------------------------------------------------- R5

    @Test
    fun testPendingSampleQueuePreservesOrder() {
        val queue = PendingVideoSampleQueue(maxSamples = 8, maxBytes = 1024)
        assertTrue(queue.add(ptsUs = 1_000L, flags = 0, data = byteArrayOf(1, 2, 3)))
        assertTrue(queue.add(ptsUs = 2_000L, flags = 0, data = byteArrayOf(4, 5)))
        assertTrue(queue.add(ptsUs = 3_000L, flags = 1, data = byteArrayOf(6)))

        val seen = ArrayList<Triple<Long, Int, Int>>()
        queue.drainTo { sample ->
            seen.add(Triple(sample.ptsUs, sample.flags, sample.data.size))
        }

        assertEquals(3, seen.size)
        assertEquals(1_000L, seen[0].first)
        assertEquals(2_000L, seen[1].first)
        assertEquals(3_000L, seen[2].first)
        assertEquals(1, seen[2].second)
        assertTrue("Queue must be empty after draining", queue.isEmpty)
        assertEquals(0, queue.byteSize)
    }

    @Test
    fun testPendingSampleQueueIsBoundedAndReportsOverflow() {
        val queue = PendingVideoSampleQueue(maxSamples = 2, maxBytes = 1024)
        assertTrue(queue.add(1_000L, 0, byteArrayOf(1)))
        assertTrue(queue.add(2_000L, 0, byteArrayOf(2)))
        assertFalse("Exceeding the sample bound must be reported, not silently swallowed", queue.add(3_000L, 0, byteArrayOf(3)))
        assertEquals(2, queue.size)

        val bytesBoundQueue = PendingVideoSampleQueue(maxSamples = 10, maxBytes = 8)
        assertTrue(bytesBoundQueue.add(1_000L, 0, ByteArray(6)))
        assertFalse(bytesBoundQueue.add(2_000L, 0, ByteArray(6)))
        assertEquals(6, bytesBoundQueue.byteSize)

        queue.clear()
        assertTrue(queue.isEmpty)
    }

    // ---------------------------------------------------------------- teardown / EOS

    @Test
    fun testRecordingOutcomeDependsOnTheContainerNotOnTeardown() {
        // Success: encoder used, container finalised, at least one sample written. A teardown
        // diagnostic (duplicate EOS, codec error while flushing, sample-less audio track) must never
        // appear here - that regression is exactly what reported a playable MP4 as a failure.
        assertNull(resolveRecordingFailure(encoderUsed = true, containerFinalized = true, samplesWritten = 3))
        assertNull(resolveRecordingFailure(encoderUsed = true, containerFinalized = true, samplesWritten = 1))

        // Real product failures, in precedence order.
        assertEquals(
            "No hardware video encoder was active; no MP4 was produced",
            resolveRecordingFailure(encoderUsed = false, containerFinalized = false, samplesWritten = 0)
        )
        assertEquals(
            "MP4 container was not finalized; no playable video was produced",
            resolveRecordingFailure(encoderUsed = true, containerFinalized = false, samplesWritten = 3)
        )
        assertEquals(
            "No encoded video samples were written; no playable video was produced",
            resolveRecordingFailure(encoderUsed = true, containerFinalized = true, samplesWritten = 0)
        )
    }

    @Test
    fun testEncodingWithoutAnyWrittenSampleIsAFailure() {
        // A container can finalise with a registered track and zero samples; that is not a recording.
        assertNotNull(resolveRecordingFailure(encoderUsed = true, containerFinalized = true, samplesWritten = 0))
    }

    @Test
    fun testRepeatedStopIsIdempotentAndNeverThrows() {
        val out = newOutputFile("repeated_stop")
        val recorder = trackingPipeline(out)
        assertTrue(recorder.recordComposedFrame(1_000_000_000L))
        assertTrue(recorder.recordComposedFrame(1_033_333_333L))

        val first = recorder.stopRecording()
        val firstDiagnostic = recorder.lastTeardownDiagnostic
        val firstSamples = recorder.encodedVideoSampleCount

        // Second and third stops are already-finalised sessions: same verdict, no re-finalisation,
        // no exception, and no state mutation.
        val second = recorder.stopRecording()
        val third = recorder.stopRecording()

        assertEquals(first.errorMessage, second.errorMessage)
        assertEquals(first.errorMessage, third.errorMessage)
        assertEquals(VideoRecorderPipeline.State.ERROR, recorder.state)
        assertFalse("Repeated stop must not recreate the output file", out.exists())
        assertEquals(firstDiagnostic, recorder.lastTeardownDiagnostic)
        assertEquals(firstSamples, recorder.encodedVideoSampleCount)
    }

    @Test
    fun testRepeatedStopRepeatsTheSessionsVerdictInsteadOfInventingOne() {
        // Regression (R4): a second stop used to build a brand-new result whose errorMessage was
        // synthesized from the recorder's state ("Recorder was not in RECORDING state"). Once a
        // session has been stopped, its verdict is final — a repeated stop must hand back that very
        // verdict, or a successfully finalised MP4 gets reported as a failure on the second stop.
        val out = newOutputFile("verdict_repeat")
        val recorder = trackingPipeline(out)
        assertTrue(recorder.recordComposedFrame(1_000_000_000L))
        assertTrue(recorder.recordComposedFrame(1_033_333_333L))

        val first = recorder.stopRecording()
        val second = recorder.stopRecording()
        val third = recorder.stopRecording()

        assertSame("A repeated stop must return the stored verdict, not a synthesized one", first, second)
        assertSame(first, third)
        assertEquals(first, second)
        assertEquals(2, second.recordedFrameCount)
        assertEquals(first.durationMs, second.durationMs)
        assertEquals(first.usedHardwareEncoder, second.usedHardwareEncoder)
    }

    @Test
    fun testEosAndTeardownStateAreClearedBetweenSessions() {
        val recorder = trackingPipeline(newOutputFile("eos_reset_1"))
        recorder.recordComposedFrame(1_000_000_000L)
        recorder.stopRecording()

        val secondFile = newOutputFile("eos_reset_2")
        assertTrue(
            "A new session must start with clean EOS/teardown state",
            recorder.startRecording(
                VideoRecorderPipeline.RecordingConfig(
                    outputFile = secondFile,
                    width = 720,
                    height = 1280,
                    enableAudio = false,
                    useHardwareCodec = false
                )
            )
        )
        assertNull("Teardown diagnostics must not leak across sessions", recorder.lastTeardownDiagnostic)
        assertEquals("Sample counter must reset per session", 0, recorder.encodedVideoSampleCount)

        assertTrue(recorder.recordComposedFrame(5_000_000_000L))
        val result = recorder.stopRecording()
        assertFalse(secondFile.exists())
        assertNotNull(result.errorMessage)
    }

    @Test
    fun testTeardownDetailIsNeverEmpty() {
        // MediaCodec.CodecException carries a null message in several failure modes; that is why the
        // original log collapsed to a bare "Encoder drain failure" with no diagnostic value.
        assertEquals("RuntimeException", describeThrowableDetail(RuntimeException()))
        assertEquals("IllegalStateException", describeThrowableDetail(IllegalStateException("")))
        assertEquals("codec in error state", describeThrowableDetail(IllegalStateException("codec in error state")))
        assertTrue(describeEncoderDrainFailure(RuntimeException()).contains("RuntimeException"))
    }

    // ---------------------------------------------------------------- EGL input path

    @Test
    fun testEglBadMatchIsReportedWithTheExactStageAndCode() {
        // Regression: the GL-to-MediaCodec hand-off failed with EGL_BAD_MATCH (0x3009) because the
        // encoder EGLSurface was created with a config different from the context's. The log used to
        // surface only a generic "encoder drain failure"; the message must now name the stage + code.
        val message = describeEglFailure("eglMakeCurrent(encoderSurface)", 0x3009)
        assertTrue("Must name the failing stage: $message", message.contains("eglMakeCurrent"))
        assertTrue("Must name EGL_BAD_MATCH: $message", message.contains("EGL_BAD_MATCH"))
        assertTrue("Must include the numeric code: $message", message.contains("0x3009"))
    }

    @Test
    fun testEglFailureDescriptionsCoverTheRelevantCodes() {
        assertTrue(describeEglFailure("stage", 0x3003).contains("EGL_BAD_ALLOC"))
        assertTrue(describeEglFailure("stage", 0x3005).contains("EGL_BAD_CONFIG"))
        assertTrue(describeEglFailure("stage", 0x3008).contains("EGL_BAD_DISPLAY"))
        assertTrue(describeEglFailure("stage", 0x300D).contains("EGL_BAD_SURFACE"))
        assertTrue(describeEglFailure("stage", 0x300E).contains("EGL_CONTEXT_LOST"))
        val unknown = describeEglFailure("stage", 0x3999)
        assertTrue(unknown.contains("unknown EGL error"))
        assertTrue("Unknown codes must still be reported numerically: $unknown", unknown.contains("0x3999"))
    }

    @Test
    fun testEglFailureStateIsExposedAndClearedPerSession() {
        val recorder = trackingPipeline(newOutputFile("egl_state"))
        assertNull("No EGL failure before the input path is exercised", recorder.lastEglFailure)
        assertFalse("Tracking mode must not claim a recordable encoder config", recorder.chosenRecordableEglConfig)

        recorder.stopRecording()
        recorder.startRecording(
            VideoRecorderPipeline.RecordingConfig(
                outputFile = newOutputFile("egl_state_2"),
                width = 720,
                height = 1280,
                enableAudio = false,
                useHardwareCodec = false
            )
        )
        assertNull("Starting a new session must clear stale EGL diagnostics", recorder.lastEglFailure)
    }

    @Test
    fun testDrainFailureDescriptionKeepsPlatformDetail() {
        // MediaCodec.CodecException frequently carries a null message; the class name must survive.
        val withoutMessage = describeEncoderDrainFailure(RuntimeException())
        assertTrue(withoutMessage.startsWith("Encoder drain failure:"))
        assertTrue(
            "Must keep the exception class when the platform supplies no message: $withoutMessage",
            withoutMessage.contains("RuntimeException")
        )

        val withMessage = describeEncoderDrainFailure(IllegalStateException("codec in error state"))
        assertTrue(withMessage.contains("codec in error state"))
    }

    // ---------------------------------------------------------------- R4

    @Test
    fun testStopRecordingWithoutEncoderNeverReportsCompleted() {
        val out = newOutputFile("never_completed")
        val recorder = trackingPipeline(out)
        val result = recorder.stopRecording()

        assertTrue(
            "COMPLETED is only valid when a container was finalised",
            recorder.state != VideoRecorderPipeline.State.COMPLETED
        )
        assertNotNull(result.errorMessage)
        assertFalse(out.exists())
        // A second stop must stay in the error path and stay harmless.
        val second = recorder.stopRecording()
        assertNotNull(second.errorMessage)
        assertFalse(out.exists())
    }
}