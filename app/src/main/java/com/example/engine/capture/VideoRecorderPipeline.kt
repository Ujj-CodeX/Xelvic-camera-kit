package com.example.engine.capture

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.util.Log
import android.view.Surface
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.debug.FrameTraceSections
import com.example.engine.runtime.RuntimeControlState
import com.example.engine.debug.FrameTracing
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/** Minimum edge length considered for an encoder size candidate. */
private const val MIN_ENCODER_EDGE_PX = 32

/** Lowest scale factor the encoder-size search is allowed to reach. */
private const val MIN_ENCODER_SCALE = 0.25

/** Scale step used when walking the encoder-size ladder downwards. */
private const val ENCODER_SCALE_STEP = 0.05

/** Sentinel returned by the presentation-timestamp computation when a frame must not be submitted. */
private const val SKIP_FRAME = Long.MIN_VALUE

/**
 * VideoRecorderPipeline (Gap #6 Real-Time GPU Video + AAC Audio Recording Pipeline):
 *
 * Composed AR/Beauty video recording pipeline pairing with `SingleSceneCompositionSurface` (`sceneFbo`)
 * and `StillPipeline`.
 *
 * Capabilities:
 * - Deterministic recording state machine: `IDLE -> RECORDING -> STOPPING -> COMPLETED` (or `ERROR`).
 * - Enforces strictly monotonic presentation timestamps derived from a **single monotonic clock**
 *   ([FrameClock.elapsedRealtimeNs], the same base the tracker and camera metadata use).
 * - One submission per distinct camera frame: repeated render frames for the same camera sample are
 *   dropped instead of being stamped with synthetic timestamps.
 * - Creates an `EGL_RECORDABLE_ANDROID` window `EGLSurface` backed by `MediaCodec.createInputSurface()`,
 *   blits `SingleSceneCompositionSurface.sceneFbo` via `glBlitFramebuffer`, sets hardware presentation time
 *   via `EGLExt.eglPresentationTimeANDROID`, swaps the encoder surface, and strictly restores the
 *   `GLSurfaceView` draw/read `EGLSurface` so live preview never freezes.
 * - Captures live PCM 16-bit microphone audio via `AudioRecord`, encodes to AAC-LC (`audio/mp4a-latm`),
 *   and muxes synchronized video + audio tracks via `MediaMuxer` (falling back gracefully to video-only
 *   when audio is disabled or microphone permission is denied).
 * - Encoder dimensions are validated against the device's advertised `VideoCapabilities` while
 *   preserving the requested aspect ratio.
 *
 * Failure contract (R1–R6):
 * - [startRecording] returns `false` and sets [lastError] when the hardware encoder cannot be created,
 *   configured, started, or bound to an MP4 muxer. No output file is left behind.
 * - [stopRecording] reports `errorMessage` and deletes the output file whenever no valid MP4 container
 *   could be finalized. It never fabricates a placeholder file and never reports `COMPLETED` without a
 *   playable muxed video.
 * - Samples that arrive before the muxer is ready are buffered (bounded) and flushed in order rather
 *   than discarded.
 *
 * Modes:
 * - `useHardwareCodec = true` (production): hardware AVC encoding + optional AAC, muxed to MP4.
 * - `useHardwareCodec = false` (deterministic frame-tracking mode, tests/headless): drives the state
 *   machine and timestamp logic only. It **never** produces a video file and always reports
 *   `errorMessage` from [stopRecording], because no encoder exists.
 */
class VideoRecorderPipeline {

    companion object {
        const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val EOS_MAX_SPIN_COUNT = 250
        private const val REGULAR_MAX_SPIN_COUNT = 32
        private const val DEQUEUE_TIMEOUT_US = 4_000L
        /** Non-EOS drains must never block the caller's frame cadence. */
        private const val NON_EOS_DEQUEUE_TIMEOUT_US = 0L
        private const val TAG = "XelvicRecorderPerf"
        private const val TELEMETRY_PERIOD_NS = 2_000_000_000L
        private const val MAX_VIDEO_FRAMES_WAIT_FOR_AUDIO_FORMAT = 15L
        private const val MAX_PENDING_VIDEO_SAMPLES = 64
        private const val MAX_PENDING_VIDEO_BYTES = 8 * 1024 * 1024
    }

    enum class State {
        IDLE,
        RECORDING,
        STOPPING,
        COMPLETED,
        ERROR
    }

    /** A05: outer recording lifecycle phases used to lock incompatible mutations and hold leases. */
    enum class RecordingSessionPhase {
        IDLE,
        STARTING,
        RECORDING,
        STOPPING
    }

    /** A05 / A07: camera geometry frozen atomically at the recording-start request boundary. */
    data class PinnedCameraGeometry(
        val isFrontCamera: Boolean,
        val displayRotationDegrees: Int,
        val bindGeneration: Long,
        val viewportWidth: Int,
        val viewportHeight: Int,
        val viewportGeometry: CameraViewportGeometry? = null
    )

    /**
     * A05: complete immutable recording state pinned atomically at the recording-start boundary.
     * Supports an explicit Normal (`effect == null`) recording pin without falling back to mutable
     * live selection.
     */
    data class RecordingSessionPin(
        val sessionId: Long,
        val snapshot: RuntimeExecutionSnapshot,
        val runtimeControlState: RuntimeControlState?,
        val cameraGeometry: PinnedCameraGeometry? = null
    ) {
        val effect: com.example.engine.scene.CompiledEffect? get() = snapshot.effect
        val isExplicitNormal: Boolean get() = snapshot.effect == null
    }

    data class RecordingConfig(
        val outputFile: File,
        val width: Int = 720,
        val height: Int = 1280,
        val bitrateBps: Int = 8_000_000,
        val frameRateFps: Int = 30,
        val iFrameIntervalSec: Int = 1,
        val useHardwareCodec: Boolean = true,
        val enableAudio: Boolean = true,
        val audioSampleRateHz: Int = 44_100,
        val audioBitrateBps: Int = 128_000
    )

    data class RecordingResult(
        val outputFile: File,
        val recordedFrameCount: Int,
        val durationMs: Long,
        val firstTimestampNs: Long,
        val lastTimestampNs: Long,
        val usedHardwareEncoder: Boolean,
        val errorMessage: String? = null,
        val audioRecorded: Boolean = false,
        val recordedAudioSampleCount: Int = 0,
        val blittedGlFrameCount: Int = 0,
        /** X5.1: execution-plan snapshot pinned when recording started (null for legacy). */
        val pinnedPlanId: String? = null,
        val pinnedContractHash: String? = null,
        val pinnedVariantId: String? = null,
        val pinnedActivationGeneration: Long = 0L
    )

    @Volatile
    var pinnedSession: RecordingSessionPin? = null
        private set

    /** A05: atomically pin snapshot (including explicit Normal), control state and camera geometry. */
    fun pinSession(pin: RecordingSessionPin) {
        pinnedSession = pin
        pinnedExecutionSnapshot = pin.snapshot
        pinnedRuntimeControlState = pin.runtimeControlState
    }

    /** A05: clear the active recording session pin after recording stops, fails or cancels. */
    fun clearSessionPin() {
        pinnedSession = null
        pinnedExecutionSnapshot = null
        pinnedRuntimeControlState = null
    }

    @Volatile
    var pinnedExecutionSnapshot: RuntimeExecutionSnapshot? = null
        private set

    /** X5.1: pin the active immutable plan snapshot at recording start. */
    fun pinExecutionSnapshot(snapshot: RuntimeExecutionSnapshot?) {
        pinnedExecutionSnapshot = snapshot
    }

    /** X5.4: certified runtime-control state pinned at recording start (same plan snapshot). */
    @Volatile
    var pinnedRuntimeControlState: RuntimeControlState? = null
        private set

    fun pinRuntimeControlState(state: RuntimeControlState?) {
        pinnedRuntimeControlState = state
    }

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var activeConfig: RecordingConfig? = null
        private set

    /** R2.2: actual encoder-aligned capture dimensions for the active recording. */
    val captureWidth: Int
        get() = encoderWidth

    val captureHeight: Int
        get() = encoderHeight

    @Volatile
    var lastError: String? = null
        private set

    /**
     * Verdict of the last completed [stopRecording] call, or `null` when the current session has not
     * been stopped yet.
     *
     * Kept so a repeated stop returns that same verdict instead of synthesizing a fresh failure:
     * re-stopping a successfully finalised session used to report `"Recorder was not in RECORDING
     * state"`, presenting a valid, already-finalised MP4 as a failure (R4).
     */
    private var lastResult: RecordingResult? = null

    private val muxerLock = Any()
    private var mediaCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var audioCaptureThread: Thread? = null
    private val audioLoopRunning = AtomicBoolean(false)

    /**
     * Serialises every AAC codec access. The audio capture thread only queues PCM input; the
     * single drain thread owns output dequeue/release; the stop path flushes EOS after the drain
     * thread is idle. Concurrent output access on one codec is undefined behaviour and surfaces as
     * `MediaCodec: discarded an unknown buffer` plus null-message `CodecException`s.
     */
    private val audioCodecLock = Any()

    /** Drain-thread-only scratch: AAC output is copied here so muxer I/O never holds audioCodecLock. */
    private var audioOutputScratch = ByteArray(4_096)
    private val audioWriteBufferInfo = MediaCodec.BufferInfo()
    private val videoDrainBufferInfo = MediaCodec.BufferInfo()
    private val audioDrainBufferInfo = MediaCodec.BufferInfo()
    private val videoWriteBufferInfo = MediaCodec.BufferInfo()

    /**
     * Single owner of encoder output draining. Video and audio are drained here, never on the GL
     * thread and never on the audio capture thread. Coalesced by [drainScheduled].
     */
    private val drainExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "XelvicEncoderDrain").apply { isDaemon = true }
    }
    private val drainScheduled = AtomicBoolean(false)

    /** Orders drain requests against STOPPING/ERROR transitions so no task can outlive stop. */
    private val drainRequestLock = Any()

    @Volatile
    private var lastDrainError: String? = null

    /** End-of-stream must be signalled at most once per track per session. */
    private var videoEosSignalled: Boolean = false
    private var audioEosSignalled: Boolean = false

    /** Encoded video samples actually handed to the muxer; a playable container needs at least one. */
    @Volatile
    private var videoSamplesWritten: Int = 0

    private var mediaMuxer: MediaMuxer? = null
    private var encoderInputSurface: Surface? = null
    private var eglEncoderDisplay: EGLDisplay? = null
    private var eglEncoderSurface: EGLSurface? = null

    /** `EGLConfig` id of the GL context that created [eglEncoderSurface]; -1 when none. */
    private var eglEncoderConfigId: Int = -1
    private var encoderWidth: Int = 720
    private var encoderHeight: Int = 1280

    private var muxerVideoTrackIndex: Int = -1
    private var muxerAudioTrackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private var muxerFinalized: Boolean = false
    private var hardwareEncoderActive: Boolean = false
    private var audioEncoderActive: Boolean = false

    private val recordedFrames = AtomicLong(0L)
    private val blittedGlFrames = AtomicLong(0L)
    private val recordedAudioSamples = AtomicLong(0L)

    // Per-session recorder telemetry (2 s cadence): camera vs GL vs encoded FPS and drain health.
    private val telemetryRenderCalls = AtomicLong(0L)
    private val telemetrySkippedFrames = AtomicLong(0L)
    private val telemetryAudioSamplesEncoded = AtomicLong(0L)
    private val telemetryDrainCalls = AtomicLong(0L)
    private val telemetryDrainTotalMs = AtomicLong(0L)
    private val telemetryTryAgainVideo = AtomicLong(0L)
    private val telemetryTryAgainAudio = AtomicLong(0L)
    @Volatile
    private var telemetryDrainMaxMs: Long = 0L
    private var telemetryLastNs: Long = 0L
    private var telemetryLastRenderCalls: Long = 0L
    private var telemetryLastSkippedFrames: Long = 0L
    private var telemetryLastRecordedFrames: Long = 0L
    private var telemetryLastVideoSamples: Long = 0L
    private var telemetryLastAudioSamples: Long = 0L
    private var telemetryLastCameraFrames: Long = 0L
    private var telemetryLastDrainCalls: Long = 0L
    private var telemetryLastDrainTotalMs: Long = 0L
    private var telemetryLastTryAgainVideo: Long = 0L
    private var telemetryLastTryAgainAudio: Long = 0L
    private var firstFrameTimestampNs: Long = 0L
    private var lastFrameTimestampNs: Long = 0L

    /**
     * Shared presentation-timestamp origin for BOTH tracks. Established by the first video or audio
     * sample to arrive, on the single [FrameClock.elapsedRealtimeNs] clock base (R6).
     */
    @Volatile
    private var recordingBaselineNs: Long = 0L

    /** Sensor timestamp of the last accepted video frame, used to suppress duplicate submissions. */
    private var lastVideoSensorTimestampNs: Long = Long.MIN_VALUE

    private var lastPresentationTimeUs: Long = -1L

    /** Encoded video samples that arrived before the muxer was started (R5). */
    private val pendingVideoSamples =
        PendingVideoSampleQueue(MAX_PENDING_VIDEO_SAMPLES, MAX_PENDING_VIDEO_BYTES)

    /** Count of pre-start samples discarded because the bounded buffer overflowed. */
    var droppedPendingVideoSamples: Int = 0
        private set

    @Volatile
    var lastSubmittedPresentationTimeNs: Long = 0L
        private set

    @Volatile
    var lastBlittedSceneFboId: Int = 0
        private set

    @Volatile
    var chosenRecordableEglConfig: Boolean = false
        private set

    /** Presentation timestamp (µs) of the most recent AAC sample, or -1 before any audio. */
    var lastAudioPresentationTimeUs: Long = -1L
        private set

    /**
     * Diagnostic description of the last EGL failure on the encoder input path, or `null` when the
     * GL-to-MediaCodec hand-off last succeeded. Populated with the exact EGL stage and error code
     * (e.g. `eglMakeCurrent(encoderSurface) failed (EGL_BAD_MATCH 0x3009)`) so device logs identify
     * the cause instead of a generic encoder error.
     */
    @Volatile
    var lastEglFailure: String? = null
        private set

    /**
     * Non-fatal teardown diagnostic from the most recent session.
     *
     * Teardown runs after the container is finalised. If a codec buffer cannot be drained once the
     * container already holds valid samples, the recording is still successful — only the tail may be
     * missing. That condition is reported here rather than through `RecordingResult.errorMessage`, so
     * a valid MP4 is never presented as a failure (and vice versa).
     */
    @Volatile
    var lastTeardownDiagnostic: String? = null
        private set

    /** Number of encoded video samples actually written into the container. */
    val encodedVideoSampleCount: Int
        get() = videoSamplesWritten

    val recordedFrameCount: Int
        get() = recordedFrames.get().toInt()

    val blittedGlFrameCount: Int
        get() = blittedGlFrames.get().toInt()

    val recordedAudioSampleCount: Int
        get() = recordedAudioSamples.get().toInt()

    val isAudioActive: Boolean
        get() = audioEncoderActive || recordedAudioSamples.get() > 0L

    /** Encoded samples currently held until the muxer starts. Exposed for diagnostics/tests. */
    val pendingVideoSampleCount: Int
        get() = pendingVideoSamples.size

    val durationMs: Long
        get() = if (recordedFrames.get() <= 0L || lastFrameTimestampNs <= firstFrameTimestampNs) {
            0L
        } else {
            (lastFrameTimestampNs - firstFrameTimestampNs) / 1_000_000L
        }

    val inputSurface: Surface?
        get() = encoderInputSurface

    /**
     * Starts a recording session.
     *
     * @return `false` when the request cannot be honoured — encoder creation/configuration/start
     *   failure, unsupported dimensions, or MP4 muxer creation failure. On `false`, [state] is
     *   `ERROR`, [lastError] explains the cause, and no output file is left behind.
     */
    @Synchronized
    fun startRecording(config: RecordingConfig): Boolean {
        if (state == State.RECORDING || state == State.STOPPING) {
            return false
        }
        releaseEncoderResources()
        activeConfig = config
        lastError = null
        lastResult = null
        lastDrainError = null
        recordedFrames.set(0L)
        blittedGlFrames.set(0L)
        recordedAudioSamples.set(0L)
        resetRecorderTelemetry()
        firstFrameTimestampNs = 0L
        lastFrameTimestampNs = 0L
        lastPresentationTimeUs = -1L
        lastAudioPresentationTimeUs = -1L
        lastSubmittedPresentationTimeNs = 0L
        lastBlittedSceneFboId = 0
        chosenRecordableEglConfig = false
        lastEglFailure = null
        lastTeardownDiagnostic = null
        eglEncoderConfigId = -1
        hardwareEncoderActive = false
        audioEncoderActive = false
        audioEosSignalled = false
        videoEosSignalled = false
        videoSamplesWritten = 0
        muxerStarted = false
        muxerFinalized = false
        recordingBaselineNs = 0L
        lastVideoSensorTimestampNs = Long.MIN_VALUE
        droppedPendingVideoSamples = 0
        pendingVideoSamples.clear()

        encoderWidth = ((config.width.coerceAtLeast(16) / 2) * 2)
        encoderHeight = ((config.height.coerceAtLeast(16) / 2) * 2)
        config.outputFile.parentFile?.mkdirs()

        if (config.useHardwareCodec) {
            if (!initHardwareEncoder(config)) {
                discardOutputFile(config.outputFile)
                releaseEncoderResources()
                state = State.ERROR
                return false
            }
            if (config.enableAudio) {
                startHardwareAudioPipelineIfPossible(config)
            }
        }
        // Otherwise: deterministic frame-tracking mode (state machine and timestamps only). It never
        // produces an MP4, and stopRecording() reports that explicitly.

        state = State.RECORDING
        return true
    }

    /**
     * Creates and starts the hardware AVC encoder plus the MP4 muxer.
     *
     * On any failure the partially-created resources are released and [lastError] is populated;
     * the caller turns that into a hard `false` from [startRecording].
     */
    private fun initHardwareEncoder(config: RecordingConfig): Boolean {
        var codec: MediaCodec? = null
        var surface: Surface? = null
        var muxer: MediaMuxer? = null
        try {
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)

            val videoCaps = try {
                codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
            } catch (_: Throwable) {
                null
            }
            val dims = if (videoCaps != null) {
                resolveFromCapabilities(videoCaps, config.width, config.height)
            } else {
                null
            }
            if (dims == null) {
                lastError = "Device H.264 encoder does not support ${config.width}x${config.height} " +
                    "(or any aspect-preserving variant of it)"
                return false
            }
            encoderWidth = dims.width
            encoderHeight = dims.height

            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                dims.width,
                dims.height
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateBps.coerceAtLeast(500_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, config.frameRateFps.coerceIn(15, 60))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, config.iFrameIntervalSec.coerceAtLeast(1))
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            codec.start()

            muxer = MediaMuxer(
                config.outputFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )

            mediaCodec = codec
            encoderInputSurface = surface
            mediaMuxer = muxer
            muxerVideoTrackIndex = -1
            muxerAudioTrackIndex = -1
            muxerStarted = false
            muxerFinalized = false
            hardwareEncoderActive = true
            return true
        } catch (t: Throwable) {
            lastError = "Video encoder initialization failed: ${t.message ?: t.javaClass.simpleName}"
            try {
                surface?.release()
            } catch (_: Throwable) {
            }
            try {
                codec?.stop()
            } catch (_: Throwable) {
            }
            try {
                codec?.release()
            } catch (_: Throwable) {
            }
            try {
                muxer?.release()
            } catch (_: Throwable) {
            }
            return false
        }
    }

    private fun resolveFromCapabilities(
        caps: MediaCodecInfo.VideoCapabilities,
        requestedWidth: Int,
        requestedHeight: Int
    ): EncoderDimensions? {
        val maxWidth = try {
            caps.supportedWidths.upper
        } catch (_: Throwable) {
            requestedWidth
        }
        val maxHeight = try {
            caps.supportedHeights.upper
        } catch (_: Throwable) {
            requestedHeight
        }
        val widthAlignment = try {
            caps.widthAlignment
        } catch (_: Throwable) {
            2
        }
        val heightAlignment = try {
            caps.heightAlignment
        } catch (_: Throwable) {
            2
        }
        return resolveEncoderDimensions(
            requestedWidth = requestedWidth,
            requestedHeight = requestedHeight,
            maxWidth = maxWidth,
            maxHeight = maxHeight,
            widthAlignment = widthAlignment,
            heightAlignment = heightAlignment,
            isSizeSupported = { w, h ->
                try {
                    caps.isSizeSupported(w, h)
                } catch (_: Throwable) {
                    false
                }
            }
        )
    }

    @SuppressLint("MissingPermission")
    private fun startHardwareAudioPipelineIfPossible(config: RecordingConfig) {
        try {
            val sampleRate = config.audioSampleRateHz.coerceIn(8_000, 48_000)
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                audioEncoderActive = false
                return
            }
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                (minBuf * 2).coerceAtLeast(4096)
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                try {
                    rec.release()
                } catch (_: Throwable) {
                }
                audioEncoderActive = false
                return
            }

            val aFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                sampleRate,
                1
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, config.audioBitrateBps.coerceIn(32_000, 256_000))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aCodec.start()
            rec.startRecording()

            audioRecord = rec
            audioCodec = aCodec
            audioEncoderActive = true
            audioLoopRunning.set(true)

            val thread = Thread({
                runAudioCaptureLoop(rec, sampleRate)
            }, "XelvicAudioRecordThread").apply {
                isDaemon = true
            }
            audioCaptureThread = thread
            thread.start()
        } catch (_: Throwable) {
            // Permission denied or device without microphone: gracefully continue video-only recording
            stopAndReleaseAudioResourcesOnly()
            audioEncoderActive = false
        }
    }

    private fun runAudioCaptureLoop(rec: AudioRecord, sampleRate: Int) {
        val pcmBuf = ByteArray(2048)
        while (audioLoopRunning.get() && state == State.RECORDING) {
            try {
                val readBytes = rec.read(pcmBuf, 0, pcmBuf.size)
                if (readBytes > 0) {
                    // R6: audio is stamped on the same monotonic clock base as video.
                    feedPcmAudioSamples(pcmBuf, readBytes, FrameClock.elapsedRealtimeNs())
                }
            } catch (_: Throwable) {
                break
            }
        }
    }

    /**
     * Feeds PCM 16-bit audio samples at [timestampNs] into the AAC encoder (or deterministic audio
     * tracker in frame-tracking mode).
     *
     * [timestampNs] must be on the [FrameClock.elapsedRealtimeNs] base — the same clock as video —
     * so that both tracks share one timeline (R6). The default argument already satisfies this.
     */
    fun feedPcmAudioSamples(
        pcmData: ByteArray,
        length: Int = pcmData.size,
        timestampNs: Long = FrameClock.elapsedRealtimeNs()
    ): Boolean {
        if (state != State.RECORDING || length <= 0) return false
        val activeCfg = activeConfig ?: return false
        if (!activeCfg.enableAudio) return false

        val sampleCount = (length / 2).coerceAtLeast(1)
        recordedAudioSamples.addAndGet(sampleCount.toLong())

        val safeTsNs = if (timestampNs > 0L) timestampNs else FrameClock.elapsedRealtimeNs()
        val monotonicAudioPtsUs = synchronized(muxerLock) {
            if (recordingBaselineNs == 0L) recordingBaselineNs = safeTsNs
            val rawPtsUs = ((safeTsNs - recordingBaselineNs).coerceAtLeast(0L)) / 1_000L
            val next = if (rawPtsUs <= lastAudioPresentationTimeUs) {
                lastAudioPresentationTimeUs + 1L
            } else {
                rawPtsUs
            }
            lastAudioPresentationTimeUs = next
            next
        }

        if (hardwareEncoderActive && audioEncoderActive) {
            // The audio thread only feeds PCM input. All AAC output draining is owned by
            // [drainExecutor], so this lock is never held across muxer/file I/O.
            synchronized(audioCodecLock) {
                val aCodec = audioCodec
                if (audioEncoderActive && aCodec != null) {
                    try {
                        val inIdx = aCodec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                        if (inIdx >= 0) {
                            val inBuf = aCodec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                inBuf.clear()
                                val bytesToCopy = length.coerceAtMost(inBuf.remaining())
                                inBuf.put(pcmData, 0, bytesToCopy)
                                aCodec.queueInputBuffer(inIdx, 0, bytesToCopy, monotonicAudioPtsUs, 0)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            // Schedule (never perform) the shared drain; this keeps AAC output flowing even if the
            // GL frame cadence is temporarily low.
            requestEncoderDrain()
        }
        return true
    }

    /**
     * Blits `SingleSceneCompositionSurface.sceneFbo` (`sceneFboId`) directly into the hardware
     * `MediaCodec` input `EGLSurface` on the GL thread, sets the monotonic presentation timestamp via
     * `EGLExt.eglPresentationTimeANDROID`, swaps the encoder surface, and restores the
     * `GLSurfaceView` draw/read `EGLSurface` before draining encoded packets.
     *
     * Called once per rendered frame. Frames that carry the same camera sensor timestamp as the
     * previously accepted frame are skipped (they are repeated render frames for one camera sample),
     * so the encoder receives exactly one sample per captured frame (R3).
     *
     * @return `false` on an EGL submit failure or a drain error reported by the previous frame;
     *   a skipped duplicate returns `true`.
     */
    @Synchronized
    fun recordGlSceneFboFrame(
        sceneFboId: Int,
        @Suppress("UNUSED_PARAMETER") sceneColorTexId: Int = 0,
        srcWidth: Int,
        srcHeight: Int,
        sensorTimestampNs: Long,
        cameraFrameCount: Long = -1L
    ): Boolean {
        if (state != State.RECORDING) return false
        telemetryRenderCalls.incrementAndGet()
        val ptsUs = computeVideoPtsUs(sensorTimestampNs)
        if (ptsUs == SKIP_FRAME) {
            telemetrySkippedFrames.incrementAndGet()
            maybeLogRecorderTelemetry(FrameClock.elapsedRealtimeNs(), cameraFrameCount)
            return true
        }

        val presentationTimeNs = ptsUs * 1_000L
        lastSubmittedPresentationTimeNs = presentationTimeNs
        lastBlittedSceneFboId = sceneFboId
        blittedGlFrames.incrementAndGet()

        if (hardwareEncoderActive) {
            val surface = encoderInputSurface
            if (surface != null && sceneFboId != 0) {
                // Category 9 Phase 0: the GL→encoder hand-off. This is the span that shows up as
                // encoder back-pressure when the codec cannot keep up with the render rate.
                val trace = FrameTracing.shared
                trace.begin(FrameTraceSections.ENCODE_FEED)
                val submitted = blitSceneFboToEncoderEglSurfaceOnGlThread(
                    sceneFboId = sceneFboId,
                    srcWidth = srcWidth,
                    srcHeight = srcHeight,
                    encoderSurface = surface,
                    presentationTimeNs = presentationTimeNs
                )
                trace.end()
                if (!submitted) {
                    // Fail fast with the real cause: a frame that never reached the encoder cannot be
                    // recovered by draining longer, and continuing would only produce a 0-byte file.
                    abortRecording(
                        "Failed to submit frame to the video encoder: " +
                            (lastEglFailure ?: "unknown EGL failure")
                    )
                    return false
                }
            }
            // Never drain codecs on the GL thread: queue encoded output work and fail the session
            // on the next frame if the dedicated drainer reported an error.
            lastDrainError?.let { error ->
                abortRecording("Encoder drain failure: $error")
                return false
            }
            requestEncoderDrain()
        }
        maybeLogRecorderTelemetry(FrameClock.elapsedRealtimeNs(), cameraFrameCount)
        return true
    }

    /**
     * Records a composed scene frame at [sensorTimestampNs] (monotonic nanoseconds, same clock as
     * [FrameClock.elapsedRealtimeNs]). Enforces strictly increasing `presentationTimeUs` and queues
     * encoded H.264 draining on [drainExecutor] when hardware `MediaCodec` is active.
     */
    @Synchronized
    fun recordComposedFrame(
        sensorTimestampNs: Long,
        @Suppress("UNUSED_PARAMETER") composedBitmap: Bitmap? = null
    ): Boolean {
        if (state != State.RECORDING) return false
        telemetryRenderCalls.incrementAndGet()
        val ptsUs = computeVideoPtsUs(sensorTimestampNs)
        if (ptsUs == SKIP_FRAME) {
            telemetrySkippedFrames.incrementAndGet()
            maybeLogRecorderTelemetry(FrameClock.elapsedRealtimeNs(), -1L)
            return true
        }
        lastSubmittedPresentationTimeNs = ptsUs * 1_000L

        if (hardwareEncoderActive) {
            lastDrainError?.let { error ->
                abortRecording("Encoder drain failure: $error")
                return false
            }
            requestEncoderDrain()
        }
        maybeLogRecorderTelemetry(FrameClock.elapsedRealtimeNs(), -1L)
        return true
    }

    /**
     * Computes and registers the presentation timestamp for a new video frame.
     *
     * @return the timestamp in microseconds, or [SKIP_FRAME] when this render frame carries the same
     *   camera sample as the previous one (duplicate render frame) or an out-of-order sample. Both
     *   cases must be dropped rather than stamped with a synthetic timestamp (R3).
     */
    private fun computeVideoPtsUs(sensorTimestampNs: Long): Long {
        val tsNs = if (sensorTimestampNs > 0L) sensorTimestampNs else FrameClock.elapsedRealtimeNs()
        val hasPrevious = recordedFrames.get() > 0L
        if (hasPrevious && tsNs == lastVideoSensorTimestampNs) return SKIP_FRAME
        if (hasPrevious && tsNs < lastVideoSensorTimestampNs) return SKIP_FRAME

        synchronized(muxerLock) {
            if (recordingBaselineNs == 0L) recordingBaselineNs = tsNs
        }
        lastVideoSensorTimestampNs = tsNs
        if (!hasPrevious) firstFrameTimestampNs = tsNs
        lastFrameTimestampNs = tsNs
        recordedFrames.incrementAndGet()

        // Real timestamps only: no synthetic per-frame advance. A +1 µs tie-break is used only if
        // two distinct samples land in the same microsecond.
        val rawPtsUs = ((tsNs - recordingBaselineNs).coerceAtLeast(0L)) / 1_000L
        val ptsUs = if (rawPtsUs > lastPresentationTimeUs) rawPtsUs else lastPresentationTimeUs + 1L
        lastPresentationTimeUs = ptsUs
        return ptsUs
    }

    /**
     * Blits the scene FBO into the MediaCodec input surface on the GL thread.
     *
     * The encoder `EGLSurface` **must** be created with the same `EGLConfig` as the EGLContext that
     * owns `sceneFbo`; otherwise `eglMakeCurrent` fails with `EGL_BAD_MATCH` and no frame ever reaches
     * the encoder (0 input, 0 output, 0-byte MP4).
     *
     * @return true only when the frame was blitted, timestamped and swapped into the encoder surface.
     *   On false, [lastEglFailure] describes the exact failing stage.
     */
    private fun blitSceneFboToEncoderEglSurfaceOnGlThread(
        sceneFboId: Int,
        srcWidth: Int,
        srcHeight: Int,
        encoderSurface: Surface,
        presentationTimeNs: Long
    ): Boolean {
        val display = EGL14.eglGetCurrentDisplay()
        val context = EGL14.eglGetCurrentContext()
        if (display == null || display == EGL14.EGL_NO_DISPLAY ||
            context == null || context == EGL14.EGL_NO_CONTEXT
        ) {
            lastEglFailure = "No EGL context is current on the render thread"
            return false
        }
        val prevDrawSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val prevReadSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        val prevViewport = IntArray(4)
        GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, prevViewport, 0)

        val encEglSurface = ensureEglEncoderSurface(display, context, encoderSurface) ?: return false
        if (!EGL14.eglMakeCurrent(display, encEglSurface, encEglSurface, context)) {
            lastEglFailure = describeEglFailure("eglMakeCurrent(encoderSurface)", EGL14.eglGetError())
            return false
        }

        var submitted = false
        try {
            val sw = srcWidth.coerceAtLeast(1)
            val sh = srcHeight.coerceAtLeast(1)
            val dw = encoderWidth.coerceAtLeast(1)
            val dh = encoderHeight.coerceAtLeast(1)

            // Every frame path must own its destination state: a filtered frame can leave the
            // context with non-default color masks/blend/scissor state; a black encoder frame is
            // the typical result if the blit inherits it.
            GLES30.glColorMask(true, true, true, true)
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthMask(true)

            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, sceneFboId)
            GLES30.glReadBuffer(GLES30.GL_COLOR_ATTACHMENT0)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, dw, dh)
            GLES30.glBlitFramebuffer(
                0, 0, sw, sh,
                0, 0, dw, dh,
                GLES30.GL_COLOR_BUFFER_BIT,
                GLES30.GL_LINEAR
            )
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0)
            val blitError = GLES30.glGetError()
            if (blitError != GLES30.GL_NO_ERROR) {
                lastEglFailure = "glBlitFramebuffer failed (0x${Integer.toHexString(blitError)}) " +
                    "src=${sw}x${sh} dst=${dw}x${dh} sceneFbo=$sceneFboId"
                return false
            }

            // Clear any pending GL errors (bounded) so a stale error cannot be attributed to the
            // presentation-timestamp / swap calls below.
            for (drain in 0 until 8) {
                if (GLES30.glGetError() == GLES30.GL_NO_ERROR) break
            }

            if (!EGLExt.eglPresentationTimeANDROID(display, encEglSurface, presentationTimeNs)) {
                lastEglFailure =
                    describeEglFailure("eglPresentationTimeANDROID", EGL14.eglGetError())
            } else if (!EGL14.eglSwapBuffers(display, encEglSurface)) {
                lastEglFailure = describeEglFailure("eglSwapBuffers(encoderSurface)", EGL14.eglGetError())
            } else {
                submitted = true
            }
        } catch (t: Throwable) {
            lastEglFailure = "GL blit failed: ${t.javaClass.simpleName}: ${t.message}"
        } finally {
            // Strictly restore GLSurfaceView's previous draw/read EGLSurface and viewport
            if (prevDrawSurface != null && prevReadSurface != null &&
                prevDrawSurface != EGL14.EGL_NO_SURFACE
            ) {
                if (!EGL14.eglMakeCurrent(display, prevDrawSurface, prevReadSurface, context) &&
                    lastEglFailure == null
                ) {
                    lastEglFailure =
                        describeEglFailure("eglMakeCurrent(restorePreviewSurface)", EGL14.eglGetError())
                }
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (prevViewport[2] > 0 && prevViewport[3] > 0) {
                GLES30.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
            } else {
                GLES30.glViewport(0, 0, srcWidth.coerceAtLeast(1), srcHeight.coerceAtLeast(1))
            }
        }
        return submitted
    }

    /**
     * Creates (or reuses) the `EGLSurface` that wraps the MediaCodec input surface.
     *
     * The config is taken from the **current EGLContext** rather than chosen independently: creating
     * the encoder surface with a different config than the context is what produced
     * `EGL_BAD_MATCH (0x3009)` on every frame. That config is additionally required to be
     * `EGL_RECORDABLE_ANDROID` for a MediaCodec input surface to be usable.
     */
    private fun ensureEglEncoderSurface(
        display: EGLDisplay,
        context: EGLContext,
        surface: Surface
    ): EGLSurface? {
        val contextConfigId = queryContextConfigId(display, context)
        if (contextConfigId <= 0) {
            lastEglFailure = "Unable to read the EGLConfig of the current GL context"
            return null
        }
        val existing = eglEncoderSurface
        if (existing != null && existing != EGL14.EGL_NO_SURFACE &&
            eglEncoderDisplay == display && eglEncoderConfigId == contextConfigId
        ) {
            return existing
        }
        releaseEglEncoderSurfaceOnly()

        val config = findEglConfigById(display, contextConfigId)
        if (config == null) {
            lastEglFailure =
                "Unable to resolve EGLConfig 0x${Integer.toHexString(contextConfigId)} for the current GL context"
            return null
        }
        chosenRecordableEglConfig = isRecordableConfig(display, config)
        if (!chosenRecordableEglConfig) {
            lastEglFailure = "The GL context's EGLConfig is not EGL_RECORDABLE_ANDROID; " +
                "a MediaCodec input surface requires a recordable EGLConfig"
            return null
        }

        val created = EGL14.eglCreateWindowSurface(
            display,
            config,
            surface,
            intArrayOf(EGL14.EGL_NONE),
            0
        )
        if (created == null || created == EGL14.EGL_NO_SURFACE) {
            lastEglFailure =
                describeEglFailure("eglCreateWindowSurface(encoderSurface)", EGL14.eglGetError())
            return null
        }
        eglEncoderDisplay = display
        eglEncoderSurface = created
        eglEncoderConfigId = contextConfigId
        return created
    }

    private fun queryContextConfigId(display: EGLDisplay, context: EGLContext): Int {
        val out = IntArray(1)
        return if (EGL14.eglQueryContext(display, context, EGL14.EGL_CONFIG_ID, out, 0)) out[0] else -1
    }

    private fun findEglConfigById(display: EGLDisplay, configId: Int): EGLConfig? {
        val count = IntArray(1)
        if (!EGL14.eglGetConfigs(display, null, 0, 0, count, 0) || count[0] <= 0) return null
        val configs = arrayOfNulls<EGLConfig>(count[0])
        if (!EGL14.eglGetConfigs(display, configs, 0, count[0], count, 0)) return null
        val value = IntArray(1)
        for (candidate in configs) {
            if (candidate == null) continue
            if (EGL14.eglGetConfigAttrib(display, candidate, EGL14.EGL_CONFIG_ID, value, 0) &&
                value[0] == configId
            ) {
                return candidate
            }
        }
        return null
    }

    private fun isRecordableConfig(display: EGLDisplay, config: EGLConfig): Boolean {
        val value = IntArray(1)
        // An unsupported attribute makes eglGetConfigAttrib return false -> treat as non-recordable.
        if (!EGL14.eglGetConfigAttrib(display, config, EGL_RECORDABLE_ANDROID, value, 0)) return false
        return value[0] == EGL14.EGL_TRUE
    }

    /**
     * Stops the current recording and finalises the MP4 container.
     *
     * Teardown order (R4): signal EOS and drain encoded audio/video -> `MediaMuxer.stop()` ->
     * codec stop/release -> surface release -> muxer release. The container is therefore finalised
     * while the codec is still alive, so no pending sample is lost to an early `codec.stop()`.
     *
     * If no valid container could be finalised, the output file is deleted and [RecordingResult.errorMessage]
     * explains why. This method never reports `COMPLETED` for a session that produced no playable video.
     */
    @Synchronized
    fun stopRecording(): RecordingResult {
        val cfg = activeConfig ?: RecordingConfig(outputFile = File("unconfigured.mp4"))
        if (state != State.RECORDING) {
            // A stop that already ran owns this session's verdict: repeat it verbatim rather than
            // synthesizing a fresh failure, which reported an already-finalised MP4 as an error the
            // second time the UI (or a lifecycle callback) stopped the same session (R4).
            lastResult?.let { return it }

            // The session was never stopped because it died mid-recording, or never started at all.
            // Surface the failure and guarantee that no partial MP4 survives it (R1).
            if (lastError != null) discardOutputFile(cfg.outputFile)
            return RecordingResult(
                outputFile = cfg.outputFile,
                recordedFrameCount = recordedFrameCount,
                durationMs = durationMs,
                firstTimestampNs = firstFrameTimestampNs,
                lastTimestampNs = lastFrameTimestampNs,
                usedHardwareEncoder = hardwareEncoderActive,
                errorMessage = lastError ?: "Recorder was not in RECORDING state",
                audioRecorded = recordedAudioSamples.get() > 0L,
                recordedAudioSampleCount = recordedAudioSampleCount,
                blittedGlFrameCount = blittedGlFrameCount,
                pinnedPlanId = pinnedExecutionSnapshot?.planId,
                pinnedContractHash = pinnedExecutionSnapshot?.contractHash,
                pinnedVariantId = pinnedExecutionSnapshot?.variantId,
                pinnedActivationGeneration = pinnedExecutionSnapshot?.activationGeneration ?: 0L
            )
        }

        synchronized(drainRequestLock) {
            state = State.STOPPING
            audioLoopRunning.set(false)
        }
        try {
            audioCaptureThread?.join(150L)
        } catch (_: Throwable) {
        }
        audioCaptureThread = null

        // All regular output drains are single-owner tasks. Wait for them before EOS/release so the
        // stop path is the only remaining codec user.
        awaitPendingEncoderDrains()
        if (lastDrainError != null && lastError == null) {
            lastError = "Encoder drain failure: $lastDrainError"
        }

        val usedHw = hardwareEncoderActive
        val hadAudio = audioEncoderActive || (cfg.enableAudio && recordedAudioSamples.get() > 0L)

        if (usedHw) {
            // Teardown errors are diagnostics, not verdicts: the recording's outcome is decided by
            // whether a valid container with encoded samples was produced. A codec that errors while
            // flushing the last buffer must not turn a playable MP4 into a reported failure.
            if (audioEncoderActive) {
                val audioDrain = signalAndDrainAudioEndOfStream()
                if (audioDrain.error != null) lastTeardownDiagnostic = audioDrain.error
            }
            val videoDrain = drainVideoEncoder(endOfStream = true)
            if (videoDrain.error != null) lastTeardownDiagnostic = videoDrain.error
            // R4: finalise the container before the codec is torn down.
            finalizeMuxerIfStarted()
        }

        if (lastError == null) {
            lastError = resolveRecordingFailure(
                encoderUsed = usedHw,
                containerFinalized = muxerFinalized,
                samplesWritten = videoSamplesWritten
            )
        }
        if (lastError != null) {
            // R1/R5: never leave a fake or incomplete MP4 behind.
            discardOutputFile(cfg.outputFile)
        }

        releaseEncoderResources()
        state = if (lastError == null) State.COMPLETED else State.ERROR

        val result = RecordingResult(
            outputFile = cfg.outputFile,
            recordedFrameCount = recordedFrameCount,
            durationMs = durationMs,
            firstTimestampNs = firstFrameTimestampNs,
            lastTimestampNs = lastFrameTimestampNs,
            usedHardwareEncoder = usedHw,
            errorMessage = lastError,
            audioRecorded = hadAudio && lastError == null,
            recordedAudioSampleCount = recordedAudioSampleCount,
            blittedGlFrameCount = blittedGlFrameCount,
            pinnedPlanId = pinnedExecutionSnapshot?.planId,
            pinnedContractHash = pinnedExecutionSnapshot?.contractHash,
            pinnedVariantId = pinnedExecutionSnapshot?.variantId,
            pinnedActivationGeneration = pinnedExecutionSnapshot?.activationGeneration ?: 0L
        )
        lastResult = result
        Log.i(
            TAG,
            "session recap recordedFrames=${recordedFrames.get()} blitted=${blittedGlFrames.get()} " +
                "encodedVideo=$videoSamplesWritten encodedAudio=${telemetryAudioSamplesEncoded.get()} " +
                "skippedDuplicates=${telemetrySkippedFrames.get()} drainMaxMs=$telemetryDrainMaxMs " +
                "drainError=$lastDrainError teardownDiagnostic=$lastTeardownDiagnostic"
        )
        return result
    }

    @Synchronized
    fun reset() {
        synchronized(drainRequestLock) {
            state = State.IDLE
        }
        releaseEncoderResources()
        activeConfig = null
        lastError = null
        lastResult = null
        lastDrainError = null
        recordedFrames.set(0L)
        blittedGlFrames.set(0L)
        recordedAudioSamples.set(0L)
        resetRecorderTelemetry()
        firstFrameTimestampNs = 0L
        lastFrameTimestampNs = 0L
        lastPresentationTimeUs = -1L
        lastAudioPresentationTimeUs = -1L
        lastSubmittedPresentationTimeNs = 0L
        lastBlittedSceneFboId = 0
        chosenRecordableEglConfig = false
        muxerStarted = false
        muxerFinalized = false
        recordingBaselineNs = 0L
        lastVideoSensorTimestampNs = Long.MIN_VALUE
        droppedPendingVideoSamples = 0
        pendingVideoSamples.clear()
    }

    private fun discardOutputFile(file: File) {
        try {
            if (file.exists()) file.delete()
        } catch (_: Throwable) {
        }
    }

    /**
     * Aborts the current session with [message] (R1).
     *
     * A mid-recording encoder failure used to leave the partially-written MP4 on disk while the
     * session reported `ERROR`, so there was no cleanup path left: a later [stopRecording] takes the
     * "not recording" branch and could only hand the failure back alongside a junk file. Failing the
     * session now removes that file too, so `ERROR` and "a file exists" stay mutually exclusive.
     */
    private fun abortRecording(message: String) {
        synchronized(drainRequestLock) {
            lastError = message
            state = State.ERROR
        }
        releaseEncoderResources()
        activeConfig?.let { discardOutputFile(it.outputFile) }
    }

    private fun startMuxerIfReadyLocked(forceVideoOnlyIfStalled: Boolean = false) {
        if (muxerStarted) {
            flushPendingVideoSamplesLocked()
            return
        }
        val muxer = mediaMuxer ?: return
        if (muxerVideoTrackIndex < 0) return

        val readyForAudio = !audioEncoderActive ||
            muxerAudioTrackIndex >= 0 ||
            forceVideoOnlyIfStalled ||
            recordedFrames.get() >= MAX_VIDEO_FRAMES_WAIT_FOR_AUDIO_FORMAT

        if (readyForAudio) {
            if (audioEncoderActive && muxerAudioTrackIndex < 0) {
                // Audio encoder stalled before emitting format change: disable audio track so video muxing proceeds
                audioEncoderActive = false
            }
            muxer.start()
            muxerStarted = true
            // R5: replay the samples that arrived before the muxer could start.
            flushPendingVideoSamplesLocked()
        }
    }

    /** Writes buffered pre-start video samples in capture order (R5). Caller holds [muxerLock]. */
    private fun flushPendingVideoSamplesLocked() {
        if (!muxerStarted || muxerVideoTrackIndex < 0) return
        if (pendingVideoSamples.isEmpty) return
        val muxer = mediaMuxer ?: return
        val info = videoWriteBufferInfo
        try {
            pendingVideoSamples.drainTo { sample ->
                info.set(0, sample.data.size, sample.ptsUs, sample.flags)
                muxer.writeSampleData(muxerVideoTrackIndex, ByteBuffer.wrap(sample.data), info)
                videoSamplesWritten++
            }
        } catch (t: Throwable) {
            if (lastError == null) lastError = t.message ?: "Failed to write buffered video samples"
        }
    }

    private fun resetRecorderTelemetry() {
        telemetryRenderCalls.set(0L)
        telemetrySkippedFrames.set(0L)
        telemetryAudioSamplesEncoded.set(0L)
        telemetryDrainCalls.set(0L)
        telemetryDrainTotalMs.set(0L)
        telemetryTryAgainVideo.set(0L)
        telemetryTryAgainAudio.set(0L)
        telemetryDrainMaxMs = 0L
        telemetryLastNs = 0L
        telemetryLastRenderCalls = 0L
        telemetryLastSkippedFrames = 0L
        telemetryLastRecordedFrames = 0L
        telemetryLastVideoSamples = 0L
        telemetryLastAudioSamples = 0L
        telemetryLastCameraFrames = 0L
        telemetryLastDrainCalls = 0L
        telemetryLastDrainTotalMs = 0L
        telemetryLastTryAgainVideo = 0L
        telemetryLastTryAgainAudio = 0L
    }

    /**
     * 2 s recorder telemetry: this is the measurement gate for camera vs GL vs encoded cadence.
     * Logging is rate-limited; per-frame paths only increment counters.
     */
    private fun maybeLogRecorderTelemetry(nowNs: Long, cameraFrameCount: Long) {
        if (telemetryLastNs == 0L) {
            captureTelemetryBaseline(nowNs, cameraFrameCount)
            return
        }
        val elapsedNs = nowNs - telemetryLastNs
        if (elapsedNs < TELEMETRY_PERIOD_NS) return
        val seconds = (elapsedNs / 1_000_000_000.0).coerceAtLeast(0.001)
        val cameraFrames = telemetryLastCameraFrames
        val cameraFps = if (cameraFrameCount >= 0L && cameraFrames >= 0L && cameraFrameCount >= cameraFrames) {
            (cameraFrameCount - cameraFrames) / seconds
        } else {
            -1.0
        }
        val glFps = (telemetryRenderCalls.get() - telemetryLastRenderCalls) / seconds
        val videoSubmitFps = (recordedFrames.get() - telemetryLastRecordedFrames) / seconds
        val videoEncodeFps = (videoSamplesWritten - telemetryLastVideoSamples) / seconds
        val audioEncodeFps = (telemetryAudioSamplesEncoded.get() - telemetryLastAudioSamples) / seconds
        val skipped = telemetrySkippedFrames.get() - telemetryLastSkippedFrames
        val drainCalls = telemetryDrainCalls.get() - telemetryLastDrainCalls
        val drainTotalMs = telemetryDrainTotalMs.get() - telemetryLastDrainTotalMs
        val drainAvgMs = if (drainCalls > 0) drainTotalMs.toDouble() / drainCalls else 0.0
        val tryAgainVideo = telemetryTryAgainVideo.get() - telemetryLastTryAgainVideo
        val tryAgainAudio = telemetryTryAgainAudio.get() - telemetryLastTryAgainAudio
        Log.i(
            TAG,
            String.format(
                java.util.Locale.US,
                "cameraFps=%.1f glFps=%.1f videoSubmitFps=%.1f videoEncodeFps=%.1f " +
                    "audioEncodeFps=%.1f skipped=%d drainCalls=%d drainAvgMs=%.2f " +
                    "drainMaxMs=%d tryAgainVideo=%d tryAgainAudio=%d",
                cameraFps,
                glFps,
                videoSubmitFps,
                videoEncodeFps,
                audioEncodeFps,
                skipped,
                drainCalls,
                drainAvgMs,
                telemetryDrainMaxMs,
                tryAgainVideo,
                tryAgainAudio
            )
        )
        telemetryDrainMaxMs = 0L
        captureTelemetryBaseline(nowNs, cameraFrameCount)
    }

    private fun captureTelemetryBaseline(nowNs: Long, cameraFrameCount: Long) {
        telemetryLastNs = nowNs
        telemetryLastRenderCalls = telemetryRenderCalls.get()
        telemetryLastSkippedFrames = telemetrySkippedFrames.get()
        telemetryLastRecordedFrames = recordedFrames.get()
        telemetryLastVideoSamples = videoSamplesWritten.toLong()
        telemetryLastAudioSamples = telemetryAudioSamplesEncoded.get()
        telemetryLastCameraFrames = cameraFrameCount
        telemetryLastDrainCalls = telemetryDrainCalls.get()
        telemetryLastDrainTotalMs = telemetryDrainTotalMs.get()
        telemetryLastTryAgainVideo = telemetryTryAgainVideo.get()
        telemetryLastTryAgainAudio = telemetryTryAgainAudio.get()
    }

    /**
     * Queues one coalesced drain on [drainExecutor]. GL/audio callers never block on MediaCodec
     * output. All video and AAC output is drained by this single thread.
     */
    private fun requestEncoderDrain() {
        synchronized(drainRequestLock) {
            if (state != State.RECORDING) return
            if (!drainScheduled.compareAndSet(false, true)) return
            try {
                drainExecutor.execute {
                    val drainStartNs = System.nanoTime()
                    try {
                        val video = drainVideoEncoder(endOfStream = false)
                        if (video.error != null) {
                            lastDrainError = video.error
                        }
                        if (audioEncoderActive) {
                            val audio = drainAudioEncoderSafely(endOfStream = false)
                            if (audio.error != null) {
                                // Audio is optional: keep the diagnostic without failing valid video.
                                lastTeardownDiagnostic = audio.error
                            }
                        }
                    } catch (t: Throwable) {
                        lastDrainError = t.message ?: t.javaClass.simpleName
                    } finally {
                        val elapsedMs = ((System.nanoTime() - drainStartNs).coerceAtLeast(0L)) / 1_000_000L
                        telemetryDrainCalls.incrementAndGet()
                        telemetryDrainTotalMs.addAndGet(elapsedMs)
                        if (elapsedMs > telemetryDrainMaxMs) telemetryDrainMaxMs = elapsedMs
                        drainScheduled.set(false)
                    }
                }
            } catch (_: Throwable) {
                drainScheduled.set(false)
            }
        }
    }

    /** Waits for queued regular drains before EOS/release. Never call from the drain thread. */
    private fun awaitPendingEncoderDrains() {
        if (!drainScheduled.get()) return
        try {
            drainExecutor.submit(Runnable { }).get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Throwable) {
        }
    }

    private fun drainVideoEncoder(endOfStream: Boolean): DrainOutcome {
        val codec = mediaCodec ?: return DrainOutcome(eosReached = false, error = null)
        val muxer = mediaMuxer ?: return DrainOutcome(eosReached = false, error = null)

        var error: String? = null
        if (endOfStream && !videoEosSignalled) {
            // Signal EOS exactly once per session. A second signal is what turns a healthy teardown
            // into a codec error during the stop path.
            videoEosSignalled = true
            try {
                codec.signalEndOfInputStream()
            } catch (t: Throwable) {
                error = "signalEndOfInputStream failed (${describeThrowableDetail(t)})"
            }
        }

        val bufferInfo = videoDrainBufferInfo
        val maxSpins = if (endOfStream) EOS_MAX_SPIN_COUNT else REGULAR_MAX_SPIN_COUNT
        val dequeueTimeoutUs = if (endOfStream) DEQUEUE_TIMEOUT_US else NON_EOS_DEQUEUE_TIMEOUT_US
        var spinCount = 0
        var eosReached = false
        while (spinCount < maxSpins) {
            val outIndex = try {
                codec.dequeueOutputBuffer(bufferInfo, dequeueTimeoutUs)
            } catch (t: Throwable) {
                return DrainOutcome(
                    eosReached = eosReached,
                    error = error ?: "dequeueOutputBuffer failed (${describeThrowableDetail(t)})"
                )
            }
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) {
                    telemetryTryAgainVideo.incrementAndGet()
                    break
                }
                spinCount++
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (!muxerStarted && muxerVideoTrackIndex < 0) {
                        muxerVideoTrackIndex = muxer.addTrack(codec.outputFormat)
                    }
                    startMuxerIfReadyLocked(forceVideoOnlyIfStalled = endOfStream)
                }
            } else if (outIndex >= 0) {
                try {
                    val encodedData = codec.getOutputBuffer(outIndex)
                    synchronized(muxerLock) {
                        if (!muxerStarted) {
                            startMuxerIfReadyLocked(forceVideoOnlyIfStalled = endOfStream)
                        }
                        if (encodedData != null && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            if (muxerStarted && muxerVideoTrackIndex >= 0) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(muxerVideoTrackIndex, encodedData, bufferInfo)
                                videoSamplesWritten++
                            } else if (!endOfStream) {
                                // R5: muxer not ready yet — buffer the sample instead of dropping it.
                                val bytes = ByteArray(bufferInfo.size)
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                encodedData.get(bytes, 0, bufferInfo.size)
                                if (!pendingVideoSamples.add(
                                        bufferInfo.presentationTimeUs,
                                        bufferInfo.flags,
                                        bytes
                                    )
                                ) {
                                    droppedPendingVideoSamples++
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (error == null) error = "writeSampleData failed (${describeThrowableDetail(t)})"
                } finally {
                    // Buffer ownership: always hand the output buffer back, even when writing failed.
                    // A leaked buffer makes MediaCodec report "discarded an unknown buffer" at stop().
                    try {
                        codec.releaseOutputBuffer(outIndex, false)
                    } catch (_: Throwable) {
                    }
                }
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    eosReached = true
                    break
                }
            }
        }
        return DrainOutcome(eosReached = eosReached, error = error)
    }

    private fun signalAndDrainAudioEndOfStream(): DrainOutcome {
        synchronized(audioCodecLock) {
            val aCodec = audioCodec ?: return DrainOutcome(eosReached = false, error = null)
            var error: String? = null
            if (!audioEosSignalled) {
                audioEosSignalled = true
                try {
                    val inIdx = aCodec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val ptsUs = synchronized(muxerLock) {
                            (lastAudioPresentationTimeUs + 1_000L).coerceAtLeast(0L)
                        }
                        aCodec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                } catch (t: Throwable) {
                    error = "audio EOS signal failed (${describeThrowableDetail(t)})"
                }
            }
            val drained = drainAudioEncoderLocked(endOfStream = true)
            return DrainOutcome(drained.eosReached, error ?: drained.error)
        }
    }

    /**
     * Drains encoded AAC output. Callers must hold [audioCodecLock]; use
     * [drainAudioEncoderSafely] otherwise. Never throws.
     */
    private fun drainAudioEncoderLocked(endOfStream: Boolean): DrainOutcome {
        val aCodec = audioCodec ?: return DrainOutcome(eosReached = false, error = null)
        val muxer = mediaMuxer ?: return DrainOutcome(eosReached = false, error = null)
        val bufferInfo = audioDrainBufferInfo
        val maxSpins = if (endOfStream) EOS_MAX_SPIN_COUNT else REGULAR_MAX_SPIN_COUNT
        var spinCount = 0
        var eosReached = false
        var error: String? = null
        while (spinCount < maxSpins) {
            // Stop as soon as teardown began or the codec was released by another path.
            if (audioCodec !== aCodec) break
            val outIndex = try {
                aCodec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
            } catch (t: Throwable) {
                return DrainOutcome(eosReached, error ?: "audio dequeueOutputBuffer failed (${describeThrowableDetail(t)})")
            }
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break
                spinCount++
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (!muxerStarted && muxerAudioTrackIndex < 0) {
                        muxerAudioTrackIndex = muxer.addTrack(aCodec.outputFormat)
                    }
                    startMuxerIfReadyLocked()
                }
            } else if (outIndex >= 0) {
                try {
                    val encodedData = aCodec.getOutputBuffer(outIndex)
                    synchronized(muxerLock) {
                        if (encodedData != null && bufferInfo.size > 0 && muxerStarted &&
                            muxerAudioTrackIndex >= 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(muxerAudioTrackIndex, encodedData, bufferInfo)
                        }
                    }
                } catch (t: Throwable) {
                    if (error == null) error = "audio writeSampleData failed (${describeThrowableDetail(t)})"
                } finally {
                    try {
                        aCodec.releaseOutputBuffer(outIndex, false)
                    } catch (_: Throwable) {
                    }
                }
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    eosReached = true
                    break
                }
            }
        }
        return DrainOutcome(eosReached, error)
    }

    /**
     * Drains AAC output on the single drain thread. The codec lock is held only long enough to
     * dequeue/copy/release one output buffer; muxer writes happen under [muxerLock] after the codec
     * lock is released, so the audio capture thread never waits on file I/O.
     */
    private fun drainAudioEncoderSafely(endOfStream: Boolean): DrainOutcome {
        val maxSpins = if (endOfStream) EOS_MAX_SPIN_COUNT else REGULAR_MAX_SPIN_COUNT
        val dequeueTimeoutUs = if (endOfStream) DEQUEUE_TIMEOUT_US else NON_EOS_DEQUEUE_TIMEOUT_US
        val bufferInfo = audioDrainBufferInfo
        var spinCount = 0
        var eosReached = false
        var error: String? = null
        while (spinCount < maxSpins) {
            var gotSample = false
            var sampleSize = 0
            var samplePtsUs = 0L
            var sampleFlags = 0
            var codecGone = false
            var tryAgain = false
            var formatChanged = false

            synchronized(audioCodecLock) {
                val aCodec = audioCodec
                if (aCodec == null) {
                    codecGone = true
                    return@synchronized
                }
                val outIndex = try {
                    aCodec.dequeueOutputBuffer(bufferInfo, dequeueTimeoutUs)
                } catch (t: Throwable) {
                    error = "audio dequeueOutputBuffer failed (${describeThrowableDetail(t)})"
                    return@synchronized
                }
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    tryAgain = true
                    telemetryTryAgainAudio.incrementAndGet()
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    formatChanged = true
                    synchronized(muxerLock) {
                        if (!muxerStarted && muxerAudioTrackIndex < 0) {
                            muxerAudioTrackIndex = mediaMuxer?.addTrack(aCodec.outputFormat) ?: -1
                        }
                        startMuxerIfReadyLocked()
                    }
                } else if (outIndex >= 0) {
                    try {
                        val encodedData = aCodec.getOutputBuffer(outIndex)
                        if (encodedData != null && bufferInfo.size > 0) {
                            if (audioOutputScratch.size < bufferInfo.size) {
                                audioOutputScratch = ByteArray(bufferInfo.size)
                            }
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            encodedData.get(audioOutputScratch, 0, bufferInfo.size)
                            sampleSize = bufferInfo.size
                            samplePtsUs = bufferInfo.presentationTimeUs
                            sampleFlags = bufferInfo.flags
                            gotSample = true
                        }
                    } catch (t: Throwable) {
                        error = "audio getOutputBuffer failed (${describeThrowableDetail(t)})"
                    } finally {
                        try {
                            aCodec.releaseOutputBuffer(outIndex, false)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }

            if (codecGone || error != null) break
            if (tryAgain) {
                if (!endOfStream) break
                spinCount++
                continue
            }
            if (formatChanged) continue
            if (gotSample) {
                if ((sampleFlags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    synchronized(muxerLock) {
                        val muxer = mediaMuxer
                        if (muxer != null && muxerStarted && muxerAudioTrackIndex >= 0) {
                            audioWriteBufferInfo.set(0, sampleSize, samplePtsUs, sampleFlags)
                            muxer.writeSampleData(
                                muxerAudioTrackIndex,
                                ByteBuffer.wrap(audioOutputScratch, 0, sampleSize),
                                audioWriteBufferInfo
                            )
                            telemetryAudioSamplesEncoded.incrementAndGet()
                        }
                    }
                }
                if ((sampleFlags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    eosReached = true
                    break
                }
            }
        }
        return DrainOutcome(eosReached, error)
    }

    private fun releaseEglEncoderSurfaceOnly() {
        val disp = eglEncoderDisplay
        val surf = eglEncoderSurface
        eglEncoderSurface = null
        eglEncoderDisplay = null
        eglEncoderConfigId = -1
        if (disp != null && disp != EGL14.EGL_NO_DISPLAY &&
            surf != null && surf != EGL14.EGL_NO_SURFACE
        ) {
            try {
                EGL14.eglDestroySurface(disp, surf)
            } catch (_: Throwable) {
            }
        }
    }

    private fun stopAndReleaseAudioResourcesOnly() {
        audioLoopRunning.set(false)
        try {
            audioCaptureThread?.join(100L)
        } catch (_: Throwable) {
        }
        audioCaptureThread = null

        try {
            audioRecord?.stop()
        } catch (_: Throwable) {
        }
        try {
            audioRecord?.release()
        } catch (_: Throwable) {
        }
        audioRecord = null

        // Take the codec lock so a late audio-thread or GL-thread drain cannot touch the codec while
        // it is being stopped/released (that race reports "discarded an unknown buffer").
        synchronized(audioCodecLock) {
            audioEncoderActive = false
            val codec = audioCodec
            audioCodec = null
            try {
                codec?.stop()
            } catch (_: Throwable) {
            }
            try {
                codec?.release()
            } catch (_: Throwable) {
            }
        }
        audioEncoderActive = false
        audioEosSignalled = false
    }

    /**
     * Stops the muxer (writing the `moov` atom) while the codec is still alive. Idempotent.
     * Must be called before the video codec is stopped so no encoded sample is lost (R4).
     *
     * The attempt is **single-shot**: `muxerStarted` is cleared before `muxer.stop()` runs, so a
     * stop that throws cannot be retried by `releaseEncoderResources()`/`reset()`. A second
     * `MediaMuxer.stop()` on the same muxer is what surfaces as an MPEG4Writer duplicate/invalid
     * stop, and it cannot recover a half-finalised container anyway. Buffered samples are flushed
     * first, because `flushPendingVideoSamplesLocked` requires `muxerStarted`.
     */
    private fun finalizeMuxerIfStarted() {
        synchronized(muxerLock) {
            if (muxerFinalized) return
            if (!muxerStarted) return
            val muxer = mediaMuxer ?: return
            flushPendingVideoSamplesLocked()
            muxerStarted = false
            try {
                muxer.stop()
                muxerFinalized = true
            } catch (t: Throwable) {
                if (lastError == null) lastError = t.message ?: "Failed to finalize MP4 container"
            }
        }
    }

    private fun releaseEncoderResources() {
        awaitPendingEncoderDrains()
        stopAndReleaseAudioResourcesOnly()
        releaseEglEncoderSurfaceOnly()
        // Finalise the container while the codec is still alive; no-op if already finalised.
        finalizeMuxerIfStarted()

        try {
            encoderInputSurface?.release()
        } catch (_: Throwable) {
        }
        encoderInputSurface = null

        try {
            mediaCodec?.stop()
        } catch (_: Throwable) {
        }
        try {
            mediaCodec?.release()
        } catch (_: Throwable) {
        }
        mediaCodec = null

        synchronized(muxerLock) {
            try {
                mediaMuxer?.release()
            } catch (_: Throwable) {
            }
            mediaMuxer = null
            muxerVideoTrackIndex = -1
            muxerAudioTrackIndex = -1
            muxerStarted = false
            muxerFinalized = false
            pendingVideoSamples.clear()
        }
        hardwareEncoderActive = false
        videoEosSignalled = false
    }
}

/**
 * Result of one encoder drain pass.
 *
 * Drains never throw: a codec that errors while flushing the last buffer must still let the caller
 * finalise the container and decide the recording's outcome from what was actually written.
 *
 * @property eosReached true when the encoder delivered `BUFFER_FLAG_END_OF_STREAM`.
 * @property error description of the first failure in this pass, or `null` when it was clean.
 */
internal class DrainOutcome(
    val eosReached: Boolean,
    val error: String?
)

/**
 * Encoder size chosen for the session, after capability validation and aspect-preserving capping.
 *
 * @property scaledDown true when the requested size had to be reduced to fit the encoder's limits.
 */
internal data class EncoderDimensions(
    val width: Int,
    val height: Int,
    val scaledDown: Boolean
)

/**
 * Resolves a hardware-encoder-compatible capture size while preserving the requested aspect ratio (R2).
 *
 * Strategy:
 * 1. Cap the request to the encoder's advertised maximum width/height, **deriving one dimension from
 *    the other** so the aspect ratio is never distorted by independent clamping.
 * 2. Snap to the codec's width/height alignment.
 * 3. Walk down a scale ladder (100 %, 95 %, … , 25 %) and return the first candidate the encoder
 *    reports as supported.
 *
 * @return the chosen size, or `null` when no candidate is supported. `null` must be treated as a hard
 *   recording failure by the caller — never silently substituted with a made-up size.
 */
internal fun resolveEncoderDimensions(
    requestedWidth: Int,
    requestedHeight: Int,
    maxWidth: Int,
    maxHeight: Int,
    widthAlignment: Int,
    heightAlignment: Int,
    isSizeSupported: (Int, Int) -> Boolean
): EncoderDimensions? {
    val reqW = requestedWidth.coerceAtLeast(MIN_ENCODER_EDGE_PX)
    val reqH = requestedHeight.coerceAtLeast(MIN_ENCODER_EDGE_PX)
    val wAlign = widthAlignment.coerceAtLeast(2)
    val hAlign = heightAlignment.coerceAtLeast(2)
    val capW = maxWidth.coerceAtLeast(MIN_ENCODER_EDGE_PX)
    val capH = maxHeight.coerceAtLeast(MIN_ENCODER_EDGE_PX)

    var w = reqW.toDouble()
    var h = reqH.toDouble()
    if (w > capW) {
        h = h * capW / w
        w = capW.toDouble()
    }
    if (h > capH) {
        w = w * capH / h
        h = capH.toDouble()
    }

    var scale = 1.0
    while (scale >= MIN_ENCODER_SCALE - 1e-6) {
        val cw = alignDown((w * scale).roundToInt(), wAlign)
        val ch = alignDown((h * scale).roundToInt(), hAlign)
        if (isSizeSupported(cw, ch)) {
            return EncoderDimensions(cw, ch, scale < 1.0 - 1e-6)
        }
        scale -= ENCODER_SCALE_STEP
    }
    return null
}

private fun alignDown(value: Int, alignment: Int): Int {
    val a = alignment.coerceAtLeast(1)
    return (value.coerceAtLeast(a) / a) * a
}

/**
 * Bounded FIFO of encoded video samples that arrived before `MediaMuxer.start()` was possible (R5).
 *
 * The buffer is deliberately small: it exists only to cover the few frames between the first encoded
 * output and the moment both track formats are known. Once the muxer starts, [drainTo] replays them in
 * capture order. If the bound is hit, [add] returns `false` so the caller can record the drop instead
 * of losing samples silently.
 */
internal class PendingVideoSampleQueue(
    private val maxSamples: Int = 64,
    private val maxBytes: Int = 8 * 1024 * 1024
) {
    internal class Sample(val ptsUs: Long, val flags: Int, val data: ByteArray)

    private val items = ArrayDeque<Sample>()
    private var bytes: Int = 0

    val size: Int get() = items.size
    val byteSize: Int get() = bytes
    val isEmpty: Boolean get() = items.isEmpty()

    fun add(ptsUs: Long, flags: Int, data: ByteArray): Boolean {
        if (data.isEmpty()) return false
        if (items.size >= maxSamples || bytes + data.size > maxBytes) return false
        items.addLast(Sample(ptsUs, flags, data))
        bytes += data.size
        return true
    }

    fun drainTo(writer: (Sample) -> Unit) {
        while (items.isNotEmpty()) {
            writer(items.removeFirst())
        }
        bytes = 0
    }

    fun clear() {
        items.clear()
        bytes = 0
    }
}

/**
 * Builds an actionable description of a failed EGL call.
 *
 * Naming the error code matters in practice: `EGL_BAD_MATCH (0x3009)` from `eglMakeCurrent` means the
 * draw/read surface was created with a different `EGLConfig` than the context (exactly the
 * GL-to-MediaCodec hand-off bug this guards), whereas `EGL_BAD_SURFACE` or `EGL_BAD_DISPLAY` point
 * somewhere else entirely. Reporting only "encoder drain failure" hid that distinction.
 */
internal fun describeEglFailure(stage: String, eglErrorCode: Int): String {
    val name = when (eglErrorCode) {
        EGL14.EGL_SUCCESS -> "EGL_SUCCESS"
        EGL14.EGL_NOT_INITIALIZED -> "EGL_NOT_INITIALIZED"
        EGL14.EGL_BAD_ACCESS -> "EGL_BAD_ACCESS"
        EGL14.EGL_BAD_ALLOC -> "EGL_BAD_ALLOC"
        EGL14.EGL_BAD_ATTRIBUTE -> "EGL_BAD_ATTRIBUTE"
        EGL14.EGL_BAD_CONFIG -> "EGL_BAD_CONFIG"
        EGL14.EGL_BAD_CONTEXT -> "EGL_BAD_CONTEXT"
        EGL14.EGL_BAD_CURRENT_SURFACE -> "EGL_BAD_CURRENT_SURFACE"
        EGL14.EGL_BAD_DISPLAY -> "EGL_BAD_DISPLAY"
        EGL14.EGL_BAD_MATCH -> "EGL_BAD_MATCH"
        EGL14.EGL_BAD_NATIVE_PIXMAP -> "EGL_BAD_NATIVE_PIXMAP"
        EGL14.EGL_BAD_NATIVE_WINDOW -> "EGL_BAD_NATIVE_WINDOW"
        EGL14.EGL_BAD_PARAMETER -> "EGL_BAD_PARAMETER"
        EGL14.EGL_BAD_SURFACE -> "EGL_BAD_SURFACE"
        EGL14.EGL_CONTEXT_LOST -> "EGL_CONTEXT_LOST"
        else -> "unknown EGL error"
    }
    return "$stage failed ($name 0x${Integer.toHexString(eglErrorCode)})"
}

/**
 * Builds an actionable description of an encoder drain failure, preserving the original exception
 * class when the platform supplies no message (MediaCodec throws `CodecException` with a null detail
 * in several failure modes).
 */
internal fun describeEncoderDrainFailure(t: Throwable): String {
    val detail = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    return "Encoder drain failure: $detail"
}

/**
 * Short detail for a teardown exception. `MediaCodec.CodecException` frequently carries a null
 * message, so the class name is preserved instead of collapsing to an empty string.
 */
internal fun describeThrowableDetail(t: Throwable): String =
    t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

/**
 * Single source of truth for whether a session produced a playable recording.
 *
 * Deliberately takes only *product* facts — was an encoder used, did the container finalise, did any
 * encoded sample reach it. Teardown diagnostics (a codec erroring while flushing the last buffer, a
 * duplicate EOS, an audio track that never produced a sample) are intentionally absent: they describe
 * the shutdown, not the output, and must not convert a valid MP4 into a reported failure.
 *
 * @return `null` when the recording is playable, otherwise the user-facing failure reason.
 */
internal fun resolveRecordingFailure(
    encoderUsed: Boolean,
    containerFinalized: Boolean,
    samplesWritten: Int
): String? = when {
    !encoderUsed -> "No hardware video encoder was active; no MP4 was produced"
    !containerFinalized -> "MP4 container was not finalized; no playable video was produced"
    samplesWritten <= 0 -> "No encoded video samples were written; no playable video was produced"
    else -> null
}