package com.example.engine.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.view.Choreographer
import com.example.BuildConfig
import com.example.engine.capability.DeviceIntelligence
import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.capability.TransientWorkloadEvidence
import com.example.engine.capability.VariantResourceEvidenceCollector
import com.example.engine.capability.XacaRuntime
import com.example.engine.capability.XacaRuntimeDiagnostics
import com.example.engine.capture.CameraInputSurface
import com.example.engine.capture.CameraSession
import com.example.engine.capture.FrameClock
import com.example.engine.debug.AndroidProcessMemoryBackend
import com.example.engine.debug.Bottleneck
import com.example.engine.debug.GlTimerQueryBackend
import com.example.engine.debug.MetricAvailability
import com.example.engine.debug.Phase0Telemetry
import com.example.engine.debug.TrackerTelemetry
import com.example.engine.debug.LatencyProbe
import com.example.engine.governor.DeviceProfile
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.pkg.PackagePreloader
import com.example.engine.runtime.RuntimeControlState
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import com.example.engine.signal.SignalPipeline
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.coroutines.resume

/**
 * Transparent GLSurfaceView overlay executing the Xelvic filter runtime.
 */
class XelvicGlSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs), GLSurfaceView.Renderer {

    companion object {
        private const val TAG = "XelvicGlSurfaceView"

        /** Bounded wait for GL cleanup to run before the EGL context is destroyed. */
        private const val GL_RELEASE_WAIT_MS = 500L

        /**
         * WS-3: an inter-frame gap above this is a pause/resume or a stalled thread, not a swap wait,
         * and must not be recorded as a present-wait sample.
         */
        private const val PRESENT_WAIT_MAX_MS = 1_000f
    }

    var signalPipeline: SignalPipeline? = null
        set(value) {
            field = value
            value?.isPredictionEnabled = isPredictionEnabled
        }
    var cameraSession: CameraSession? = null
        set(value) {
            field = value
            value?.multiFaceSignalChain?.setPredictionEnabled(isPredictionEnabled)
        }
    var preloader: PackagePreloader? = null
    var latencyProbe: LatencyProbe = LatencyProbe.shared
    @Volatile
    var isPredictionEnabled: Boolean = true
        set(value) {
            field = value
            signalPipeline?.isPredictionEnabled = value
            cameraSession?.multiFaceSignalChain?.setPredictionEnabled(value)
        }
    @Volatile
    var useHighRenderThreadPriority: Boolean = false
        private set
    @Volatile
    var lastAppliedRenderThreadPriority: Int = android.os.Process.THREAD_PRIORITY_DEFAULT
        private set

    /**
     * Toggles the GL render thread priority between `NORM` (`Process.THREAD_PRIORITY_DEFAULT`, `0`)
     * and `HIGH` (`Process.THREAD_PRIORITY_DISPLAY`, `-4`).
     */
    fun setUseHighRenderThreadPriority(highPriority: Boolean) {
        useHighRenderThreadPriority = highPriority
        val targetPrio = if (highPriority) {
            android.os.Process.THREAD_PRIORITY_DISPLAY
        } else {
            android.os.Process.THREAD_PRIORITY_DEFAULT
        }
        lastAppliedRenderThreadPriority = targetPrio
        (cameraSession?.latencyProbe ?: latencyProbe).renderThreadPriorityLabel =
            if (highPriority) "HIGH" else "NORM"
        try {
            queueEvent {
                applyRenderThreadPriorityOnGlThread()
            }
        } catch (_: Throwable) {
        }
    }

    @Volatile
    private var lastOsAppliedGlThreadId: Long = -1L
    @Volatile
    private var lastOsAppliedGlThreadPrio: Int = Int.MIN_VALUE

    private fun applyRenderThreadPriorityOnGlThread() {
        val targetPrio = if (useHighRenderThreadPriority) {
            android.os.Process.THREAD_PRIORITY_DISPLAY
        } else {
            android.os.Process.THREAD_PRIORITY_DEFAULT
        }
        lastAppliedRenderThreadPriority = targetPrio
        val tid = Thread.currentThread().id
        if (tid == lastOsAppliedGlThreadId && targetPrio == lastOsAppliedGlThreadPrio) {
            return
        }
        lastOsAppliedGlThreadId = tid
        lastOsAppliedGlThreadPrio = targetPrio
        try {
            android.os.Process.setThreadPriority(targetPrio)
        } catch (_: Throwable) {
        }
    }
    /**
     * X5.1: immutable package/effect/plan snapshot applied atomically. Legacy callers that only set
     * [activeEffect] continue to work and clear any plan identity.
     */
    @Volatile
    var activeRuntimeSnapshot: RuntimeExecutionSnapshot? = null
        private set

    val activeExecutionPlan: ExecutionPlan?
        get() = activeRuntimeSnapshot?.executionPlan

    /**
     * X5.4: snapshot the certified runtime-control state for the active plan (pinned by the
     * still-capture request so preview and photo use the same plan/control state).
     */
    fun captureRuntimeControlState(): RuntimeControlState? =
        governor.runtimeControlStateFor(activeRuntimeSnapshot?.executionPlan)

    /** X5.1: invoked on the GL thread after preload uploads drain (lets the repository commit). */
    var onAfterPreloadStep: ((Int) -> Unit)? = null

    /** A04: invoked periodically when an active ExecutionPlan has measured Phase0 telemetry. */
    var onMeasuredPlanTelemetry: ((ExecutionPlan, TransientWorkloadEvidence, Long) -> Unit)? = null

    fun applyRuntimeSnapshot(snapshot: RuntimeExecutionSnapshot?) {
        // A01: any filter effect without a pinned ExecutionPlan (legacy xfilter/3 included) is
        // never allowed to activate; fail closed while preserving the previous valid snapshot.
        // Normal (effect == null) is plan-free.
        if (snapshot != null && snapshot.effect != null && snapshot.executionPlan == null) {
            XacaRuntimeDiagnostics.log(
                site = "XelvicGlSurfaceView.applyRuntimeSnapshot",
                packageId = snapshot.effect.packageId,
                packageSchema = snapshot.effect.schemaVersion,
                runtimePath = "xaca_rejected_missing_plan",
                fallbackReason = "missing_execution_plan"
            )
            return
        }
        activeRuntimeSnapshot = snapshot
        val effect = snapshot?.effect
        if (activeEffect !== effect) {
            activeEffect = effect
        } else {
            transparentOverlaySurface.activeRuntimeSnapshot = snapshot
            singleSceneSurface.activeRuntimeSnapshot = snapshot
            phase0Telemetry.setExecutionPlanIdentity(
                snapshot?.planId,
                snapshot?.contractHash,
                snapshot?.variantId,
                snapshot?.activationGeneration ?: 0L
            )
        }
        logXacaRuntimePath(snapshot)
    }

    private var lastXacaDiagnosticKey: String? = null
    /** A02/A05/A06: lease owners protecting active live and pinned-recording GLB & texture resources. */
    private val activeEffectModelLeaseOwner = Any()
    private val recordingModelLeaseOwner = Any()

    /** A05: atomic recording lifecycle state and complete session pin (including explicit Normal). */
    private val recordingLifecycleLock = Any()
    private var nextRecordingSessionId: Long = 0L

    @Volatile
    var recordingPhase: com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase =
        com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE
        private set

    @Volatile
    var activeRecordingPin: com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPin? = null
        private set

    /** True across STARTING, RECORDING and STOPPING so incompatible mutations stay locked. */
    val isRecordingLocked: Boolean
        get() = recordingPhase != com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE

    /** Invoked after a recording session ends (stop, failure, cancel or lifecycle auto-stop). */
    var onRecordingSessionEnded: (() -> Unit)? = null

    @Volatile
    private var latestCameraBindGeneration: Long = 0L

    private fun texturePathsFor(effect: CompiledEffect?): List<String> =
        effect?.assets?.values
            ?.filter { it.type == "image" || it.type == "texture" || it.type == "mask" || it.type == "lut" }
            ?.map { it.localPath }
            ?: emptyList()

    /** X5.4 debug verification: record the actual preview path taken for the applied snapshot. */
    private fun logXacaRuntimePath(snapshot: RuntimeExecutionSnapshot?) {
        val enabled = XacaRuntime.EXCLUSIVE_XACA_ENABLED
        val effect = snapshot?.effect
        val plan = snapshot?.executionPlan
        val runtimePath: String
        val fallbackReason: String?
        when {
            plan != null -> {
                runtimePath = "xaca_plan_preview"
                fallbackReason = null
            }
            effect != null -> {
                runtimePath = "direct_test_effect"
                fallbackReason = "no_execution_plan"
            }
            else -> {
                runtimePath = "normal_camera"
                fallbackReason = null
            }
        }
        val key = "$enabled|${effect?.packageId}|${effect?.schemaVersion}|" +
            "${plan?.planId}|${plan?.variantId}|${snapshot?.activationGeneration}|" +
            "$runtimePath|$fallbackReason"
        if (key == lastXacaDiagnosticKey) return
        lastXacaDiagnosticKey = key
        XacaRuntimeDiagnostics.log(
            site = "XelvicGlSurfaceView.applyRuntimeSnapshot",
            packageId = effect?.packageId,
            packageSchema = effect?.schemaVersion,
            runtimePath = runtimePath,
            planId = plan?.planId,
            variantId = plan?.variantId,
            fallbackReason = fallbackReason,
            enabled = enabled
        )
    }

    var activeEffect: CompiledEffect? = null
        set(value) {
            if (activeRuntimeSnapshot?.effect !== value) {
                activeRuntimeSnapshot = null
            }
            val previousPackageId = field?.packageId
            field = value
            renderGraph.modelCache.setLease(activeEffectModelLeaseOwner, renderGraph.modelFilesFor(value))
            renderGraph.textures.setLease(activeEffectModelLeaseOwner, texturePathsFor(value))
            transparentOverlaySurface.activeEffect = value
            singleSceneSurface.activeEffect = value
            transparentOverlaySurface.activeRuntimeSnapshot = activeRuntimeSnapshot
            singleSceneSurface.activeRuntimeSnapshot = activeRuntimeSnapshot
            updateCompositionModeForCurrentState()
            // S3-4: a genuine package change is a session boundary. Without this, back-off counters,
            // transition reasons and the latched AA/OIT demotions leaked across Lens switches, so
            // the HUD could describe a session that had already ended and a fresh Lens inherited the
            // previous one's demoted state.
            //
            // Guarded on package identity because CameraScreen assigns this property from an
            // `AndroidView(update = { ... })` lambda, which re-runs on every recomposition with an
            // unchanged value — an unguarded reset would restart the governor's dwell window every
            // frame and freeze it.
            if (previousPackageId != value?.packageId) {
                // The trigger for the reset, named. Without this a capture shows the governor's cadence
                // ladder restarting at 24 Hz after it had reached 20 Hz, which reads as a bug rather
                // than as a Lens switch re-entering the ladder with the pressure latch preserved.
                Log.i(TAG, "Lens switch $previousPackageId -> ${value?.packageId}: resetting governor session")
                val switchNowNs = FrameClock.elapsedRealtimeNs()
                // WS-2: thread-safe session handoff. Clears package-specific state, carries bounded
                // device-load urgency when the previous Lens was overloaded, and starts the 3 s
                // filter-switch warm-up (single compile hitch ignored, sustained slowness not).
                governor.resetForLensSwitch(
                    nowMs = switchNowNs / 1_000_000L,
                    packageId = value?.packageId
                )
                // WS-3/O-04: telemetry-only epoch boundary. Clears the rolling windows so one
                // filter's samples never mix with the next, and tags every report with the epoch
                // and package id. Nothing here reaches the governor or the renderer.
                phase0Telemetry.beginEpoch(value?.packageId, switchNowNs)
                // Category 9 Phase 0 LAT: arm at selection, where the user's wait actually begins.
                phase0Telemetry.activation.markPackageReady(switchNowNs)
                // WS-7: the switch path itself starts the documented 3 s warm-up on the governor and
                // the latency probe, at the same instant as the activation arm (same generation), so
                // the probe no longer depends on a later CameraSession callback to begin warming.
                cameraSession?.triggerWarmup(
                    isGpuDelegateSwitch = false,
                    reason = "filterSwitch:${value?.packageId ?: "none"}",
                    nowElapsedNs = switchNowNs
                )
            }
            // X5.1: plan identity travels on the existing telemetry epoch/report.
            phase0Telemetry.setExecutionPlanIdentity(
                activeRuntimeSnapshot?.planId,
                activeRuntimeSnapshot?.contractHash,
                activeRuntimeSnapshot?.variantId,
                activeRuntimeSnapshot?.activationGeneration ?: 0L
            )
            // P2.4: a Lens switch changes both the model and its declared cap.
            refreshRtBudgetTelemetry()
        }
    var governor: PerformanceGovernor = PerformanceGovernor(context)
        set(value) {
            field = value
            field.onMemoryTrimRequested = { onMemoryPressureTrim() }
        }

    /** X2: stable capability cache + read-only transient evidence correlation; not a policy input. */
    val deviceIntelligence: DeviceIntelligence = DeviceIntelligence(context)

    /**
     * Category 9 Phase 0 instrumentation. Telemetry only: it observes the frame, and nothing it records
     * feeds a governor decision, so enabling it cannot change rendered output.
     *
     * The GPU timer is capability-gated (absent `EXT_disjoint_timer_query` ⇒ permanently
     * [MetricAvailability.UNAVAILABLE], never a `0 ms` reading), and the engine-owned GPU bytes are the
     * engine's own model of its allocations — reported as an estimate, not a driver measurement.
     *
     * The package id and core count are taken from the running device so the emitted Perfetto config
     * names the real `atrace_apps` (without which none of the engine's trace sections are captured) and
     * sizes the ring buffer correctly.
     *
     * [isLoggingEnabled] follows `BuildConfig.DEBUG`, so a debug APK emits a report to logcat every 2 s
     * with no setup — which is what device verification needs — while a release build is silent by
     * construction. Set [Phase0Telemetry.isLoggingEnabled] to `false` to quiet it at runtime.
     */
    val phase0Telemetry: Phase0Telemetry = Phase0Telemetry(
        gpuTimerBackend = GlTimerQueryBackend(),
        memoryBackend = AndroidProcessMemoryBackend(context),
        engineRenderTargetBytes = { renderGraph.rtPool.totalAllocatedBytes },
        engineTextureBytes = { renderGraph.textures.totalBytes },
        appPackage = context.packageName ?: "",
        cpuCores = Runtime.getRuntime().availableProcessors(),
        isLoggingEnabled = BuildConfig.DEBUG,
        // P3.0.2: read-only thermal-headroom sample. It is only reported; no governor decision reads
        // it, and the 1 s rate limit lives in the provider (and in the hub's sampling cadence).
        thermalHeadroomProvider = { governor.thermalMonitor.queryThermalHeadroomIfNeeded() },
        // P3.3: owner-scoped targets outside RtPool. `0` is a valid estimate; an absent provider would
        // print `n/a` in the report.
        renderOwnerTargetBytes = {
            renderGraph.ownerTargetBytes + compositionSurface.estimatedMsaaBytes
        },
        // WS-6 (instrumentation only): exposes the actual camera arrival rate, completed tracker
        // rate, provider defer/in-flight counters and stage latencies in the 2 s report.
        trackerTelemetryProvider = { trackerTelemetrySnapshot() }
    )

    /**
     * X2: correlates existing Phase0 telemetry, QualityPlan epoch and tracker telemetry. Read-only;
     * callers must not treat this as a policy input or persist it as stable capability.
     */
    fun captureTransientWorkloadEvidence(): TransientWorkloadEvidence =
        deviceIntelligence.captureTransient(
            telemetry = phase0Telemetry,
            governor = governor,
            trackerTelemetry = trackerTelemetrySnapshot(),
            activeSnapshot = activeRuntimeSnapshot
        )

    private fun trackerTelemetrySnapshot(): TrackerTelemetry? {
        val session = cameraSession ?: return null
        return TrackerTelemetry(
            targetCadenceHz = governor.targetTrackerCadenceHz,
            measuredTrackerRateHz = session.measuredTrackerRateHz,
            cameraArrivalRateHz = session.measuredCameraArrivalRateHz,
            providerCadenceDeferredCount = session.providerCadenceDeferredCount,
            framesSkippedBeforeConversionCount = session.providerFramesSkippedBeforeConversionCount,
            sessionCadenceThrottledCount = session.sessionCadenceThrottledCount,
            framesDroppedCount = session.providerFramesDroppedCount,
            inferenceInFlight = session.providerInferenceInFlight
        )
    }

    /** End of the previous `onDrawFrame` (System.nanoTime) for the present/queue wait estimate. */
    private var lastDrawEndNano: Long = 0L

    /**
     * WS-2: which render-cost knobs the Lens actually requests. TAA/MSAA come from the `$scene`
     * target's anti-aliasing mode; OIT comes from the scene camera's `oitLayers`. A package with
     * none of them gets inert AA/OIT ladder steps skipped.
     */
    /** Package the LAT probe is currently armed for; a change re-arms it. */
    private var latArmedPackageId: String? = null

    val renderGraph = RenderGraph()
    private val evaluator = SceneEvaluator(maxNodes = 64)
    val offsetTestHarness = OffsetTestHarness()
    val videoRecorder = com.example.engine.capture.VideoRecorderPipeline()

    private val transparentOverlaySurface = TransparentOverlayCompositionSurface(renderGraph, evaluator)
    private val singleSceneSurface = SingleSceneCompositionSurface(renderGraph, evaluator).apply {
        this.videoRecorder = this@XelvicGlSurfaceView.videoRecorder
    }

    @Volatile
    var isVideoRecordingActive: Boolean = false
        private set

    var onVideoRecordingAutoStopped: ((com.example.engine.capture.VideoRecorderPipeline.RecordingResult) -> Unit)? = null

    /**
     * Explicit PATH:A (`TRANSPARENT_OVERLAY`) vs PATH:B (`SINGLE_SCENE_GL`) preference.
     * Defaults to `TRANSPARENT_OVERLAY` (`PATH:A`) per Chunk B0 requirement #7.
     */
    @Volatile
    var requestedPathMode: CompositionMode = CompositionMode.TRANSPARENT_OVERLAY
        private set

    @Volatile
    var compositionSurface: CompositionSurface = transparentOverlaySurface
        private set

    val hasLiveCameraSceneInput: Boolean
        get() = singleSceneSurface.hasCameraSceneInput

    val isCameraTextureOk: Boolean
        get() = singleSceneSurface.isCameraTextureOk

    val latestCameraSensorTimestampNs: Long
        get() = singleSceneSurface.latestCameraSensorTimestampNs

    fun isPostSkippedInLivePreview(effect: CompiledEffect? = activeEffect): Boolean {
        return effect != null &&
            effect.nodes.any { it.type == "post" } &&
            compositionSurface.mode == CompositionMode.TRANSPARENT_OVERLAY
    }

    fun setRequestedPathMode(mode: CompositionMode) {
        requestedPathMode = mode
        (cameraSession?.latencyProbe ?: latencyProbe).pathModeLabel =
            if (mode == CompositionMode.SINGLE_SCENE_GL) "B" else "A"
        updateCompositionModeForCurrentState()
    }

    /**
     * A05: atomically captures and pins the recording snapshot (including explicit Normal when no
     * filter is active), certified runtime-control state, camera geometry and GLB + texture
     * resource leases at the recording-start request boundary — before any async codec init runs.
     *
     * Returns null if a recording session is already STARTING, RECORDING or STOPPING.
     */
    fun beginRecordingSession(
        cameraGeometry: com.example.engine.capture.VideoRecorderPipeline.PinnedCameraGeometry? = null
    ): com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPin? =
        synchronized(recordingLifecycleLock) {
            if (recordingPhase != com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE) {
                return null
            }
            val liveSnapshot = activeRuntimeSnapshot
            val liveEffect = if (liveSnapshot != null) liveSnapshot.effect else activeEffect
            val pinnedSnapshot = when {
                liveSnapshot != null -> liveSnapshot
                liveEffect != null -> RuntimeExecutionSnapshot(
                    filterId = liveEffect.packageId,
                    packageId = liveEffect.packageId,
                    effect = liveEffect,
                    executionPlan = null,
                    activationGeneration = 0L
                )
                else -> RuntimeExecutionSnapshot.EMPTY
            }
            val pinnedControlState = governor.runtimeControlStateFor(pinnedSnapshot.executionPlan)
            val geometry = cameraGeometry ?: com.example.engine.capture.VideoRecorderPipeline.PinnedCameraGeometry(
                isFrontCamera = singleSceneSurface.isFrontCamera,
                displayRotationDegrees = singleSceneSurface.displayRotationDegrees,
                bindGeneration = latestCameraBindGeneration,
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight,
                viewportGeometry = singleSceneSurface.cameraInputSurface?.currentViewportGeometry()
            )
            val pin = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPin(
                sessionId = ++nextRecordingSessionId,
                snapshot = pinnedSnapshot,
                runtimeControlState = pinnedControlState,
                cameraGeometry = geometry
            )
            recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STARTING
            activeRecordingPin = pin
            videoRecorder.pinSession(pin)
            renderGraph.modelCache.setLease(recordingModelLeaseOwner, renderGraph.modelFilesFor(pin.effect))
            renderGraph.textures.setLease(recordingModelLeaseOwner, texturePathsFor(pin.effect))
            pin
        }

    /** A05: aborts a STARTING session (start failure, executor rejection, or cancellation). */
    fun abortStartingRecordingSession(sessionId: Long? = null) {
        val aborted = synchronized(recordingLifecycleLock) {
            val current = activeRecordingPin
            if (recordingPhase != com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STARTING) {
                return
            }
            if (sessionId != null && current != null && current.sessionId != sessionId) {
                return
            }
            clearRecordingStateLocked()
            true
        }
        if (aborted) {
            updateCompositionModeForCurrentState()
            onRecordingSessionEnded?.invoke()
        }
    }

    private fun clearRecordingStateLocked() {
        recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE
        isVideoRecordingActive = false
        activeRecordingPin = null
        videoRecorder.clearSessionPin()
        renderGraph.modelCache.releaseLease(recordingModelLeaseOwner)
        renderGraph.textures.releaseLease(recordingModelLeaseOwner)
    }

    /**
     * A05: resolves the authoritative (snapshot, controlState, effect) tuple for a rendered frame.
     * While a recording pin is active (STARTING/RECORDING/STOPPING), the pin — including an
     * explicit Normal (`effect == null`) pin — is strictly authoritative and NEVER falls back to
     * mutable live selection (`activeRuntimeSnapshot` / `activeEffect`).
     */
    internal fun resolveFrameExecutionState(): Triple<
        RuntimeExecutionSnapshot?,
        com.example.engine.runtime.RuntimeControlState?,
        CompiledEffect?
    > {
        val pin = activeRecordingPin
        if (pin != null && (recordingPhase != com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE ||
                videoRecorder.state == com.example.engine.capture.VideoRecorderPipeline.State.RECORDING ||
                videoRecorder.state == com.example.engine.capture.VideoRecorderPipeline.State.STOPPING)
        ) {
            return Triple(pin.snapshot, pin.runtimeControlState, pin.effect)
        }
        val liveSnapshot = activeRuntimeSnapshot
        val effect = if (liveSnapshot != null) liveSnapshot.effect else activeEffect
        return Triple(liveSnapshot, null, effect)
    }

    /**
     * Starts real-time GPU + AAC audio video recording from `SingleSceneCompositionSurface.sceneFbo`,
     * automatically engaging `SINGLE_SCENE_GL` (`Path B`) so the camera background + 3D AR + Beauty
     * passes are composed into `sceneFbo`.
     */
    fun startVideoRecording(
        config: com.example.engine.capture.VideoRecorderPipeline.RecordingConfig,
        cameraGeometry: com.example.engine.capture.VideoRecorderPipeline.PinnedCameraGeometry? = null
    ): Boolean {
        val pin = beginRecordingSession(cameraGeometry) ?: return false
        val started = try {
            videoRecorder.startRecording(config)
        } catch (_: Throwable) {
            false
        }
        if (started) {
            val active = synchronized(recordingLifecycleLock) {
                if (recordingPhase == com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STARTING &&
                    activeRecordingPin?.sessionId == pin.sessionId
                ) {
                    recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.RECORDING
                    isVideoRecordingActive = true
                    true
                } else {
                    false
                }
            }
            if (!active) {
                videoRecorder.stopRecording()
                synchronized(recordingLifecycleLock) { clearRecordingStateLocked() }
                updateCompositionModeForCurrentState()
                onRecordingSessionEnded?.invoke()
                return false
            }
            updateCompositionModeForCurrentState()
        } else {
            abortStartingRecordingSession(pin.sessionId)
        }
        return started
    }

    /**
     * Background-initialization variant: starts the recorder on the caller thread using the
     * [RecordingSessionPin] already captured synchronously on the UI thread by
     * [beginRecordingSession]. Never re-reads mutable `activeRuntimeSnapshot` on this worker thread.
     */
    internal fun startVideoRecorderOnCurrentThread(
        config: com.example.engine.capture.VideoRecorderPipeline.RecordingConfig,
        expectedSessionId: Long? = null
    ): Boolean {
        val sessionId = synchronized(recordingLifecycleLock) {
            val current = activeRecordingPin
            if (expectedSessionId != null) {
                if (recordingPhase != com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STARTING ||
                    current == null || current.sessionId != expectedSessionId
                ) {
                    return false
                }
                current.sessionId
            } else {
                // Direct test caller without prior beginRecordingSession: pin synchronously now.
                val pin = current ?: beginRecordingSession() ?: return false
                pin.sessionId
            }
        }
        val started = try {
            videoRecorder.startRecording(config)
        } catch (_: Throwable) {
            false
        }
        if (!started) {
            abortStartingRecordingSession(sessionId)
            return false
        }
        val stillValid = synchronized(recordingLifecycleLock) {
            if (recordingPhase == com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STARTING &&
                activeRecordingPin?.sessionId == sessionId
            ) {
                recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.RECORDING
                true
            } else {
                false
            }
        }
        if (!stillValid) {
            // Cancelled or lifecycle-interrupted while MediaCodec was initializing: stop cleanly.
            videoRecorder.stopRecording()
            synchronized(recordingLifecycleLock) { clearRecordingStateLocked() }
            onRecordingSessionEnded?.invoke()
            return false
        }
        return true
    }

    /** Main-thread completion for [startVideoRecorderOnCurrentThread]. */
    internal fun onVideoRecordingStarted() {
        val active = synchronized(recordingLifecycleLock) {
            if (recordingPhase == com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.RECORDING) {
                isVideoRecordingActive = true
                true
            } else {
                false
            }
        }
        if (active) {
            updateCompositionModeForCurrentState()
        }
    }

    /**
     * Stops active video recording, finalizes the MP4 container and audio track, releases
     * recording leases and restores normal operation.
     */
    fun stopVideoRecording(): com.example.engine.capture.VideoRecorderPipeline.RecordingResult {
        synchronized(recordingLifecycleLock) {
            if (recordingPhase == com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STARTING ||
                recordingPhase == com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.RECORDING
            ) {
                recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STOPPING
            }
            isVideoRecordingActive = false
        }
        return try {
            videoRecorder.stopRecording()
        } finally {
            synchronized(recordingLifecycleLock) { clearRecordingStateLocked() }
            updateCompositionModeForCurrentState()
            onRecordingSessionEnded?.invoke()
        }
    }

    private fun finalizeActiveRecordingOnLifecycleInterruption() {
        val phaseAtInterrupt = synchronized(recordingLifecycleLock) {
            val phase = recordingPhase
            when {
                phase == com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STARTING -> {
                    // Cancel in-flight async start cleanly; worker will observe session cleared.
                    clearRecordingStateLocked()
                    phase
                }
                phase == com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.RECORDING ||
                    isVideoRecordingActive ||
                    videoRecorder.state == com.example.engine.capture.VideoRecorderPipeline.State.RECORDING -> {
                    recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STOPPING
                    isVideoRecordingActive = false
                    com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.RECORDING
                }
                else -> com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE
            }
        }
        if (phaseAtInterrupt == com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STARTING) {
            updateCompositionModeForCurrentState()
            onRecordingSessionEnded?.invoke()
            return
        }
        if (phaseAtInterrupt == com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.RECORDING) {
            val res = try {
                videoRecorder.stopRecording()
            } finally {
                synchronized(recordingLifecycleLock) { clearRecordingStateLocked() }
                updateCompositionModeForCurrentState()
                onRecordingSessionEnded?.invoke()
            }
            onVideoRecordingAutoStopped?.invoke(res)
        }
    }

    private fun updateCompositionModeForCurrentState() {
        val recordingNow = isVideoRecordingActive ||
            videoRecorder.state == com.example.engine.capture.VideoRecorderPipeline.State.RECORDING
        val targetMode = if (requestedPathMode == CompositionMode.SINGLE_SCENE_GL || recordingNow) {
            if (singleSceneSurface.hasCameraSceneInput || singleSceneSurface.cameraInputSurface != null) {
                CompositionMode.SINGLE_SCENE_GL
            } else {
                CompositionMode.TRANSPARENT_OVERLAY
            }
        } else {
            val hasExplicitDirectInput =
                singleSceneSurface.cameraTextureId != 0 && singleSceneSurface.cameraInputSurface == null
            OffsetTestHarness.selectCompositionMode(
                effect = activeEffect,
                requiresVideoRecording = recordingNow,
                offsetDecision = offsetTestHarness.lastDecision,
                hasCameraSceneInput = hasExplicitDirectInput || recordingNow
            )
        }
        if (compositionSurface.mode != targetMode) {
            setCompositionMode(targetMode)
        }
    }

    private var viewportWidth = 1080
    private var viewportHeight = 1920
    private var lastFrameTimeNs = 0L
    private var renderStartTimeNs = FrameClock.elapsedRealtimeNs()

    /** GL-thread mirror of the governor's EMERGENCY/SHUTDOWN latch, for one-shot transition work. */
    private var wasEmergencyWorkloadSuspended = false

    // Main-thread Choreographer vsync tracking for frame-to-frame interval
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    var isChoreographerRegistered: Boolean = false
        private set
    @Volatile
    private var latestChoreographerFrameTimeNs: Long = 0L
    // Frame-interval derivation (the governor's overload signal). Pure and separately tested — see
    // FrameIntervalEstimator for why neither estimate alone is safe.
    private val frameIntervalEstimator = FrameIntervalEstimator()

    @Volatile
    var startupRenderModeLogged: Boolean = false
        private set

    private val choreographerCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isChoreographerRegistered) return
            latestChoreographerFrameTimeNs = frameTimeNanos
            try {
                Choreographer.getInstance().postFrameCallback(this)
            } catch (_: Throwable) {
            }
        }
    }

    var onFpsCalculated: ((Float, String) -> Unit)? = null
    private var frameCount = 0
    private var lastFpsTimeMs = SystemClock.uptimeMillis()

    private val pendingSnapshotCallback = AtomicReference<((Bitmap?) -> Unit)?>(null)
    @Volatile
    private var lastValidFaceState: FaceState? = null

    @Volatile
    var actualDepthBits: Int = 24
        private set

    init {
        val syncPlanReadinessAfterRestore: () -> Unit = {
            preloader?.syncActivePlanReadinessAfterContextRestore(renderGraph)
        }
        singleSceneSurface.onGlResourcesRestored = syncPlanReadinessAfterRestore
        transparentOverlaySurface.onGlResourcesRestored = syncPlanReadinessAfterRestore
        governor.onMemoryTrimRequested = { onMemoryPressureTrim() }
        setEGLContextClientVersion(3)
        // Request 8-bit RGBA with 24-bit depth (falling back to 16-bit depth if 24-bit is unavailable)
        setEGLConfigChooser(Depth24Fallback16ConfigChooser { chosenDepth ->
            actualDepthBits = chosenDepth
            (cameraSession?.latencyProbe ?: latencyProbe).recordDepthBits(chosenDepth)
        })
        holder.setFormat(PixelFormat.TRANSLUCENT)
        // Use ZOrderMediaOverlay so XelvicGlSurfaceView (-1) composites above PreviewView's
        // hardware SurfaceView (-2) while remaining strictly below the Main App Window (0)
        // where all Jetpack Compose UI controls and diagnostic overlays are rendered.
        setZOrderMediaOverlay(true)
        setWillNotDraw(false)
        preserveEGLContextOnPause = true
        setRenderer(this)
        renderMode = RENDERMODE_CONTINUOUSLY
        logRenderModeAtStartup()
        registerChoreographerOnMainThread()
    }

    /**
     * Category 9 S2-3: memory-pressure response.
     *
     * Trims both GPU allocation classes the renderer owns — the cached texture LRU and the free half
     * of the render-target pool. Previously only the texture cache was trimmed, so on a genuinely
     * low-memory device the engine released the cheaper class and kept the more expensive one.
     *
     * Note the render-target trim covers [RenderGraph.rtPool] only. The MSAA scene attachments
     * (`CompositionSurface`), TAA history (`TaaRenderer`) and OIT peel targets (`OitRenderer`) are
     * owned outside the pool and are released on pause/teardown rather than on memory pressure.
     * Safe to call from any thread; GL deletion is queued on the resource owner.
     */
    private fun onMemoryPressureTrim() {
        renderGraph.textures.trimToFraction(0.5f)
        val released = renderGraph.rtPool.trimToFraction(0.5f, renderGraph.resourceOwner)
        if (released > 0L) {
            Log.w(TAG, "Memory pressure: released $released bytes of pooled render targets")
        }
        // Owner-scoped targets (TAA history, OIT layers, MSAA) are GL-thread-owned. Queue the trim and
        // re-check the context generation on the GL thread: a context loss between this callback and
        // the runnable invalidates every handle, and deleting old-context names is the failure class
        // the Category 8 regression fixes guard against.
        val generation = renderGraph.resourceOwner.contextGeneration
        try {
            queueEvent {
                if (renderGraph.resourceOwner.contextGeneration != generation) return@queueEvent
                val ownerReleased = renderGraph.trimIdlePostTargets(generation)
                val msaaReleased = compositionSurface.trimIdleMsaa(generation)
                // Release the queued names now, while we are on the GL thread with the context this
                // generation refers to. `drainPendingDeletions` is a no-op for an empty queue.
                renderGraph.resourceOwner.drainPendingDeletions()
                if (ownerReleased + msaaReleased > 0L) {
                    Log.w(
                        TAG,
                        "Memory pressure: released ${ownerReleased + msaaReleased} bytes of owner-scoped targets"
                    )
                }
            }
        } catch (_: Throwable) {
            // The view may not be attached yet; the pooled/texture trim above already ran.
        }
    }

    override fun draw(canvas: android.graphics.Canvas) {
        // Explicitly punch a transparent hole in the Activity Window (Layer 0) so XelvicGlSurfaceView's
        // hardware surface at ZOrderMediaOverlay (Layer -1) is always visible on all Android ROMs,
        // while Jetpack Compose UI and diagnostic overlays rendered later in Layer 0 composite cleanly on top.
        canvas.drawColor(android.graphics.Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        super.draw(canvas)
    }

    /**
     * Requests a 24-bit depth buffer for RGBA8888 ES 3.0 rendering, falling back cleanly to 16-bit
     * depth on GPUs that do not expose a 24-bit translucent window config.
     *
     * **Recordable config requirement:** the video recorder blits `sceneFbo` straight into a
     * `MediaCodec` input surface using this same EGLContext. `eglMakeCurrent` requires the encoder
     * `EGLSurface` to be created with the *same* `EGLConfig` as the context, and a `MediaCodec` input
     * surface additionally requires that config to be `EGL_RECORDABLE_ANDROID`. The chooser therefore
     * prefers a recordable config (24-bit depth first, then 16-bit) before falling back to a
     * non-recordable config for devices that do not advertise the extension at all.
     */
    internal class Depth24Fallback16ConfigChooser(
        private val onDepthChosen: ((Int) -> Unit)? = null
    ) : GLSurfaceView.EGLConfigChooser {
        companion object {
            private const val EGL_OPENGL_ES2_BIT = 4
            private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
            private const val EGL_RECORDABLE_ANDROID = 0x3142
        }

        var chosenDepthBits: Int = 24
            private set

        /** True when the chosen config can also back a `MediaCodec` input surface. */
        var chosenRecordable: Boolean = false
            private set

        override fun chooseConfig(
            egl: javax.microedition.khronos.egl.EGL10,
            display: javax.microedition.khronos.egl.EGLDisplay
        ): EGLConfig {
            // Pass 1 prefers EGL_RECORDABLE_ANDROID so one config serves both window rendering and
            // video encoding. Pass 2 preserves the previous behaviour on devices without it.
            for (recordable in booleanArrayOf(true, false)) {
                val picked24 = tryChoose(egl, display, 24, EGL_OPENGL_ES3_BIT_KHR, recordable)
                    ?: tryChoose(egl, display, 24, EGL_OPENGL_ES2_BIT, recordable)
                if (picked24 != null) {
                    chosenDepthBits = picked24.second
                    chosenRecordable = recordable
                    onDepthChosen?.invoke(chosenDepthBits)
                    return picked24.first
                }

                val picked16 = tryChoose(egl, display, 16, EGL_OPENGL_ES3_BIT_KHR, recordable)
                    ?: tryChoose(egl, display, 16, EGL_OPENGL_ES2_BIT, recordable)
                if (picked16 != null) {
                    chosenDepthBits = picked16.second
                    chosenRecordable = recordable
                    onDepthChosen?.invoke(chosenDepthBits)
                    return picked16.first
                }
            }
            throw IllegalArgumentException("No matching RGBA8888 EGLConfig with 24-bit or 16-bit depth")
        }

        private fun tryChoose(
            egl: javax.microedition.khronos.egl.EGL10,
            display: javax.microedition.khronos.egl.EGLDisplay,
            minDepthBits: Int,
            renderableType: Int,
            requireRecordable: Boolean = false
        ): Pair<EGLConfig, Int>? {
            val spec = if (requireRecordable) {
                intArrayOf(
                    javax.microedition.khronos.egl.EGL10.EGL_RED_SIZE, 8,
                    javax.microedition.khronos.egl.EGL10.EGL_GREEN_SIZE, 8,
                    javax.microedition.khronos.egl.EGL10.EGL_BLUE_SIZE, 8,
                    javax.microedition.khronos.egl.EGL10.EGL_ALPHA_SIZE, 8,
                    javax.microedition.khronos.egl.EGL10.EGL_DEPTH_SIZE, minDepthBits,
                    javax.microedition.khronos.egl.EGL10.EGL_RENDERABLE_TYPE, renderableType,
                    EGL_RECORDABLE_ANDROID, 1,
                    javax.microedition.khronos.egl.EGL10.EGL_NONE
                )
            } else {
                intArrayOf(
                    javax.microedition.khronos.egl.EGL10.EGL_RED_SIZE, 8,
                    javax.microedition.khronos.egl.EGL10.EGL_GREEN_SIZE, 8,
                    javax.microedition.khronos.egl.EGL10.EGL_BLUE_SIZE, 8,
                    javax.microedition.khronos.egl.EGL10.EGL_ALPHA_SIZE, 8,
                    javax.microedition.khronos.egl.EGL10.EGL_DEPTH_SIZE, minDepthBits,
                    javax.microedition.khronos.egl.EGL10.EGL_RENDERABLE_TYPE, renderableType,
                    javax.microedition.khronos.egl.EGL10.EGL_NONE
                )
            }
            val numConfig = IntArray(1)
            if (!egl.eglChooseConfig(display, spec, null, 0, numConfig)) return null
            val count = numConfig[0]
            if (count <= 0) return null

            val configs = arrayOfNulls<EGLConfig>(count)
            if (!egl.eglChooseConfig(display, spec, configs, count, numConfig)) return null

            val valScratch = IntArray(1)
            for (cfg in configs) {
                if (cfg == null) continue
                val d = findAttr(egl, display, cfg, javax.microedition.khronos.egl.EGL10.EGL_DEPTH_SIZE, valScratch)
                val r = findAttr(egl, display, cfg, javax.microedition.khronos.egl.EGL10.EGL_RED_SIZE, valScratch)
                val g = findAttr(egl, display, cfg, javax.microedition.khronos.egl.EGL10.EGL_GREEN_SIZE, valScratch)
                val b = findAttr(egl, display, cfg, javax.microedition.khronos.egl.EGL10.EGL_BLUE_SIZE, valScratch)
                val a = findAttr(egl, display, cfg, javax.microedition.khronos.egl.EGL10.EGL_ALPHA_SIZE, valScratch)
                if (d >= minDepthBits && r == 8 && g == 8 && b == 8 && a == 8) {
                    return cfg to d
                }
            }
            val first = configs.firstOrNull { it != null } ?: return null
            val d = findAttr(egl, display, first, javax.microedition.khronos.egl.EGL10.EGL_DEPTH_SIZE, valScratch)
                .let { if (it > 0) it else minDepthBits }
            return first to d
        }

        private fun findAttr(
            egl: javax.microedition.khronos.egl.EGL10,
            display: javax.microedition.khronos.egl.EGLDisplay,
            config: EGLConfig,
            attribute: Int,
            scratch: IntArray
        ): Int {
            return if (egl.eglGetConfigAttrib(display, config, attribute, scratch)) scratch[0] else 0
        }
    }

    private fun logRenderModeAtStartup() {
        val modeName = if (renderMode == RENDERMODE_CONTINUOUSLY) {
            "RENDERMODE_CONTINUOUSLY"
        } else {
            "RENDERMODE_WHEN_DIRTY"
        }
        Log.i(TAG, "Startup GLSurfaceView renderMode=$modeName ($renderMode)")
        startupRenderModeLogged = true
    }

    private fun registerChoreographerOnMainThread() {
        val task = Runnable {
            if (!isChoreographerRegistered) {
                isChoreographerRegistered = true
                try {
                    Choreographer.getInstance().postFrameCallback(choreographerCallback)
                } catch (_: Throwable) {
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            mainHandler.post(task)
        }
    }

    private fun unregisterChoreographerOnMainThread() {
        isChoreographerRegistered = false
        latestChoreographerFrameTimeNs = 0L
        frameIntervalEstimator.reset()
        val task = Runnable {
            try {
                Choreographer.getInstance().removeFrameCallback(choreographerCallback)
            } catch (_: Throwable) {
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            mainHandler.post(task)
        }
    }

    /**
     * Switches between TRANSPARENT_OVERLAY and SINGLE_SCENE_GL composition without changing
     * CompiledEffect, scene model, package format, or rendering semantics.
     * While Path B is not wired to a live camera texture/bitmap, stays on TRANSPARENT_OVERLAY
     * so the ZOrderOnTop overlay never clears to opaque black over PreviewView.
     */
    fun setCompositionMode(mode: CompositionMode) {
        val recordingNow = isVideoRecordingActive ||
            videoRecorder.state == com.example.engine.capture.VideoRecorderPipeline.State.RECORDING
        val canUseSingleScene = singleSceneSurface.hasCameraSceneInput ||
            ((requestedPathMode == CompositionMode.SINGLE_SCENE_GL || recordingNow) && singleSceneSurface.cameraInputSurface != null)
        val effectiveMode = if (mode == CompositionMode.SINGLE_SCENE_GL && !canUseSingleScene) {
            CompositionMode.TRANSPARENT_OVERLAY
        } else {
            mode
        }
        val prevReady = compositionSurface.isSurfaceReady
        val next = when (effectiveMode) {
            CompositionMode.TRANSPARENT_OVERLAY -> transparentOverlaySurface
            CompositionMode.SINGLE_SCENE_GL -> singleSceneSurface
        }
        next.activeEffect = activeEffect
        next.activeRuntimeSnapshot = activeRuntimeSnapshot
        next.onCameraConfigChanged(
            isFrontCamera = compositionSurface.isFrontCamera,
            rotationDegrees = compositionSurface.displayRotationDegrees,
            cameraGeneration = compositionSurface.cameraGeneration
        )
        if (prevReady && !next.isSurfaceReady) {
            next.onSurfaceChanged(viewportWidth, viewportHeight, compositionSurface.displayRotationDegrees)
        }
        compositionSurface = next
        (cameraSession?.latencyProbe ?: latencyProbe).pathModeLabel =
            if (effectiveMode == CompositionMode.SINGLE_SCENE_GL) "B" else "A"
    }

    fun bindCameraInputSurface(inputSurface: CameraInputSurface?) {
        singleSceneSurface.bindCameraInputSurface(inputSurface)
        (cameraSession?.latencyProbe ?: latencyProbe).cameraTextureOk = singleSceneSurface.isCameraTextureOk
        updateCompositionModeForCurrentState()
    }

    fun bindCameraTexture(textureId: Int, isExternalOes: Boolean = false, transformMatrix: FloatArray? = null) {
        singleSceneSurface.bindCameraTexture(textureId, isExternalOes, transformMatrix)
        (cameraSession?.latencyProbe ?: latencyProbe).cameraTextureOk = singleSceneSurface.isCameraTextureOk
        updateCompositionModeForCurrentState()
    }

    fun bindCameraFrameBitmap(bitmap: Bitmap?, alreadyMirroredForFrontCamera: Boolean = true) {
        singleSceneSurface.bindCameraFrameBitmap(bitmap, alreadyMirroredForFrontCamera)
        (cameraSession?.latencyProbe ?: latencyProbe).cameraTextureOk = singleSceneSurface.isCameraTextureOk
        updateCompositionModeForCurrentState()
    }

    /**
     * Updates camera orientation and lens configuration and re-derives transforms through FacePoseAdapter.
     */
    fun onCameraConfigChanged(
        isFrontCamera: Boolean,
        rotationDegrees: Int,
        cameraGeneration: Long = -1L
    ) {
        if (cameraGeneration >= 0L) latestCameraBindGeneration = cameraGeneration
        transparentOverlaySurface.onCameraConfigChanged(isFrontCamera, rotationDegrees, cameraGeneration)
        singleSceneSurface.onCameraConfigChanged(isFrontCamera, rotationDegrees, cameraGeneration)
    }

    @Volatile
    var isGlThreadStopped: Boolean = false
        private set

    @Volatile
    var glReleaseQueuedBeforeSuperOnPauseCount: Int = 0
        private set

    /**
     * Short pause (`ON_PAUSE`):
     * - Finalizes any active video recording so MP4 moov trailer and AudioRecord are never leaked.
     * - Stops the main-thread `Choreographer` callback and frame processing only.
     * - Suspends `PackagePreloader` and `TextureCache` staging.
     * - Does NOT tear down GL resources or pause the `GLSurfaceView` thread, avoiding
     *   GL teardown or black frames on dialogs, multi-window focus changes, or notification shade.
     */
    override fun onPause() {
        finalizeActiveRecordingOnLifecycleInterruption()
        unregisterChoreographerOnMainThread()
        preloader?.onPause(renderGraph.textures)
        renderGraph.textures.onPause()
        transparentOverlaySurface.onPause()
        singleSceneSurface.onPause()
    }

    /**
     * Background stop (`ON_STOP`):
     * - Ensures `ON_PAUSE` state has been applied.
     * - Queues GL resource release onto the GL thread via `queueEvent` BEFORE calling
     *   `super.onPause()` (`GLSurfaceView.onPause()`), because the EGL context may be destroyed
     *   after `super.onPause()`.
     * - Guarded by `BaseCompositionSurface`'s generation/allocation flag so double-free is impossible.
     */
    fun onStop() {
        finalizeActiveRecordingOnLifecycleInterruption()
        if (!transparentOverlaySurface.isPaused) {
            onPause()
        }
        val latch = CountDownLatch(1)
        val releaseTask = Runnable {
            try {
                transparentOverlaySurface.onStop()
                singleSceneSurface.onStop()
            } finally {
                latch.countDown()
            }
        }
        if (renderGraph.resourceOwner.isCurrentThreadTheBoundGlThread()) {
            releaseTask.run()
        } else {
            glReleaseQueuedBeforeSuperOnPauseCount++
            queueEvent(releaseTask)
            // GL thread ownership is not the same guarantee as a current EGL context:
            // `super.onPause()` (GLSurfaceView.onPause) destroys the EGL surface/context on the GL
            // thread, and a task still queued at that point runs afterwards with no current context
            // — the source of "call to OpenGL ES API with no current context". Waiting here leaves
            // the pause request unset until cleanup has run against the live context. The wait is
            // bounded so a wedged GL thread cannot block the main thread; on timeout the release
            // paths still fail closed through `GlContextGuard`.
            try {
                latch.await(GL_RELEASE_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        isGlThreadStopped = true
        super.onPause()
    }

    /**
     * Foreground start (`ON_START`):
     * - Resumes `GLSurfaceView` if it was stopped, without eagerly restoring GL resources on the
     *   main thread (restoration happens once on the GL thread via `onSurfaceCreated` or lazy
     *   first draw in `renderFrame`).
     */
    fun onStart() {
        if (isGlThreadStopped) {
            isGlThreadStopped = false
            super.onResume()
        }
        transparentOverlaySurface.onStart()
        singleSceneSurface.onStart()
    }

    /**
     * Active resume (`ON_RESUME`):
     * - Wakes `GLSurfaceView` if stopped, re-registers the `Choreographer` callback on the main
     *   thread, resumes `PackagePreloader` and `TextureCache`, and resets active effect behavior state.
     * - Does NOT duplicate GL resource restoration (single entry point in `onSurfaceCreated` or
     *   lazy first draw in `renderFrame`).
     */
    override fun onResume() {
        if (isGlThreadStopped) {
            isGlThreadStopped = false
            super.onResume()
        }
        lastFrameTimeNs = 0L
        frameIntervalEstimator.reset()
        preloader?.onResume(renderGraph.textures)
        renderGraph.textures.onResume()
        transparentOverlaySurface.onResume()
        singleSceneSurface.onResume()
        registerChoreographerOnMainThread()
    }

    fun stopFrameDelivery() {
        finalizeActiveRecordingOnLifecycleInterruption()
        unregisterChoreographerOnMainThread()
        preloader?.onPause(renderGraph.textures)
        renderGraph.textures.onPause()
        transparentOverlaySurface.onPause()
        singleSceneSurface.onPause()
    }

    override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {
        finalizeActiveRecordingOnLifecycleInterruption()
        unregisterChoreographerOnMainThread()
        transparentOverlaySurface.onSurfaceDestroyed()
        singleSceneSurface.onSurfaceDestroyed()
        super.surfaceDestroyed(holder)
    }

    override fun onDetachedFromWindow() {
        finalizeActiveRecordingOnLifecycleInterruption()
        unregisterChoreographerOnMainThread()
        super.onDetachedFromWindow()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        try {
            val depthScratch = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_DEPTH_BITS, depthScratch, 0)
            if (depthScratch[0] > 0) {
                actualDepthBits = depthScratch[0]
            }
        } catch (_: Throwable) {
        }
        Log.i(TAG, "GLSurfaceView depthBits=$actualDepthBits")
        (cameraSession?.latencyProbe ?: latencyProbe).recordDepthBits(actualDepthBits)

        // Category 9 Phase 2 (P2.3): the only GPU signal that is free of GPU work. `GL_RENDERER`/
        // `GL_VENDOR` are readable only with a current context, which exists here and nowhere
        // earlier; `onSurfaceCreated` runs for a brand-new EGL context, so this is once per context
        // generation and always before the first frame publishes a quality plan. The governor acts
        // on it one way only — it may lower the capability ceiling, never raise it.
        val renderer = runCatching { GLES30.glGetString(GLES30.GL_RENDERER) }.getOrNull()
        val vendor = runCatching { GLES30.glGetString(GLES30.GL_VENDOR) }.getOrNull()
        governor.applyDeviceProfile(
            DeviceProfile.classify(renderer, vendor, DeviceProfile.ProfileSource.GL_PROBE),
            FrameClock.elapsedRealtimeNs() / 1_000_000L
        )
        deviceIntelligence.onGlContext(renderer, vendor)
        transparentOverlaySurface.activeEffect = activeEffect
        singleSceneSurface.activeEffect = activeEffect
        transparentOverlaySurface.activeRuntimeSnapshot = activeRuntimeSnapshot
        singleSceneSurface.activeRuntimeSnapshot = activeRuntimeSnapshot
        // Single idempotent entry point for GL resource creation/restoration.
        // In Android's GLSurfaceView, Renderer.onSurfaceCreated is ONLY invoked when a brand-new
        // EGLContext has been created. If resources were still marked allocated from an older
        // EGLContext (e.g. driver context loss without onStop), trigger full context-loss recovery.
        if (renderGraph.areGlResourcesAllocated || compositionSurface.areGlResourcesAllocated) {
            compositionSurface.onContextLostAndRecreated()
            preloader?.syncActivePlanReadinessAfterContextRestore(renderGraph)
        } else {
            compositionSurface.onSurfaceCreated(viewportWidth, viewportHeight)
        }
        if (compositionSurface === transparentOverlaySurface) {
            singleSceneSurface.onSurfaceChanged(viewportWidth, viewportHeight, transparentOverlaySurface.displayRotationDegrees)
        } else {
            transparentOverlaySurface.onSurfaceChanged(viewportWidth, viewportHeight, singleSceneSurface.displayRotationDegrees)
        }
        lastFrameTimeNs = FrameClock.elapsedRealtimeNs()
        renderStartTimeNs = lastFrameTimeNs
        frameIntervalEstimator.seedVsync(latestChoreographerFrameTimeNs)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        // GLSurfaceView recreates the EGLSurface after ON_STOP when preserveEGLContextOnPause
        // keeps the context, and on Android that path can invoke onSurfaceChanged(gl, 0, 0)
        // when the view size itself did not change. Never let a non-positive size collapse the
        // surface/render viewport to 1x1 (which presents a black frame on resume).
        if (width > 0 && height > 0) {
            viewportWidth = width
            viewportHeight = height
        } else {
            viewportWidth = viewportWidth.coerceAtLeast(1)
            viewportHeight = viewportHeight.coerceAtLeast(1)
        }
        val rot = display?.rotation?.let { r ->
            when (r) {
                android.view.Surface.ROTATION_90 -> 90
                android.view.Surface.ROTATION_180 -> 180
                android.view.Surface.ROTATION_270 -> 270
                else -> 0
            }
        } ?: 0
        transparentOverlaySurface.onSurfaceChanged(viewportWidth, viewportHeight, rot)
        singleSceneSurface.onSurfaceChanged(viewportWidth, viewportHeight, rot)
        // P2.4: re-estimate the retained render-target model at the new surface size.
        refreshRtBudgetTelemetry()
    }

    /**
     * The most recent live-viewport render-target estimate for the active Lens.
     *
     * Telemetry only (Category 9 P2.4): the value is reported, never acted on. It is recomputed only
     * when the Lens or the surface size changes, and the model itself is re-evaluated rather than
     * scaled from the reference figure — the A1.6 terms do not scale uniformly with pixels.
     */
    @Volatile
    var lastRtBudgetReport: RtMemoryBudget.ViewportReport? = null
        private set

    private var rtBudgetReportedKey: String? = null

    private fun refreshRtBudgetTelemetry() {
        val effect = activeEffect ?: return
        val model = effect.rtBudgetModel ?: return
        if (viewportWidth <= 0 || viewportHeight <= 0) return
        val key = "${effect.packageId}@${viewportWidth}x${viewportHeight}"
        if (key == rtBudgetReportedKey) return
        rtBudgetReportedKey = key
        val report = RtMemoryBudget.compareAtViewport(
            model = model,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            declaredLimit = effect.budgets.maxRenderTargetBytes
        )
        lastRtBudgetReport = report
        Log.i(TAG, "${effect.packageId}: ${report.describe()}")
    }

    override fun onDrawFrame(gl: GL10?) {
        applyRenderThreadPriorityOnGlThread()
        val drawStartNano = System.nanoTime()
        val nowElapsedNs = FrameClock.elapsedRealtimeNs()
        // The Lens generation this frame belongs to, read at frame *start*. Arming happens on the
        // main thread, so a frame already in progress when a Lens is selected must not be allowed to
        // close the new measurement — that produced the sub-millisecond LATs on device.
        val frameLensGeneration = phase0Telemetry.activation.generation

        // WS-3: best-effort present/queue wait. GLSurfaceView calls `eglSwapBuffers` after
        // `onDrawFrame` returns, so the wall-clock gap between the previous return and this frame's
        // start is the time the GL thread spent outside the frame — typically blocked in
        // swap/queueBuffer waiting on the GPU. Gaps over PRESENT_WAIT_MAX_MS mean a pause/resume,
        // not a swap wait, and are dropped (NaN) rather than recorded as a huge sample.
        val presentWaitMs = if (lastDrawEndNano > 0L && drawStartNano >= lastDrawEndNano) {
            val gapMs = (drawStartNano - lastDrawEndNano) / 1_000_000f
            if (gapMs <= PRESENT_WAIT_MAX_MS) gapMs else Float.NaN
        } else {
            Float.NaN
        }

        // Category 9 Phase 0: open the frame's trace section. Telemetry only — nothing recorded
        // here is read by the governor, so this cannot change rendering output. No GL call is made
        // here: the GPU timer opens below, inside the timed acquisition interval.
        phase0Telemetry.onFrameStart(nowElapsedNs)

        // Frame-to-frame interval, from the observed GL delta and the Choreographer vsync spacing.
        // Both estimates are needed: the vsync term is what stops a delayed Main-thread Choreographer
        // callback from double-counting already-rendered GL frames, and the GL delta is what stops the
        // vsync term from understating a frame that ran long. See FrameIntervalEstimator.
        val vsyncNs = latestChoreographerFrameTimeNs
        val glDeltaMs = if (lastFrameTimeNs > 0L && nowElapsedNs > lastFrameTimeNs) {
            (nowElapsedNs - lastFrameTimeNs).toFloat() / 1_000_000f
        } else {
            16.6f
        }
        val frameIntervalMs = frameIntervalEstimator.estimate(
            vsyncNs = vsyncNs,
            glDeltaMs = glDeltaMs,
            hasPreviousFrame = lastFrameTimeNs > 0L
        )

        val dt = if (lastFrameTimeNs > 0L && nowElapsedNs >= lastFrameTimeNs) {
            (nowElapsedNs - lastFrameTimeNs).toFloat() / 1_000_000_000f
        } else 0.016f
        lastFrameTimeNs = nowElapsedNs

        // Calculate FPS
        frameCount++
        val nowMs = SystemClock.uptimeMillis()
        if (nowMs - lastFpsTimeMs >= 500) {
            val fps = (frameCount * 1000f) / (nowMs - lastFpsTimeMs)
            frameCount = 0
            lastFpsTimeMs = nowMs
            val activePlan = activeRuntimeSnapshot?.executionPlan
            val planLabel = activePlan?.variantId ?: "Normal"
            onFpsCalculated?.invoke(fps, planLabel)
            if (activePlan != null &&
                phase0Telemetry.frameCount >= VariantResourceEvidenceCollector.DEFAULT_MIN_MEASURED_FRAMES
            ) {
                onMeasuredPlanTelemetry?.invoke(
                    activePlan,
                    captureTransientWorkloadEvidence(),
                    phase0Telemetry.frameCount
                )
            }
        }

        // Clear depth buffer before Pass 1 + Passes 2–7.
        //
        // WS-3: the timed acquisition interval must enclose the frame's *first* GL call, because that
        // is what dequeues the next back buffer. The GPU timer opens first (`glGenQueries` /
        // `glBeginQuery`, or the query-drain poll) and the depth clear follows; both sit inside this
        // interval. Previously the GPU timer opened in `onFrameStart()` — before this block — so the
        // dequeuing call was outside the measurement and `bufferAcquireMs` read ~0.01 ms while the
        // trace showed `dequeueBuffer` p50 13 ms nested inside `Xelvic#frame`. The interval is
        // subtracted from `cpuFrameMs` below and reported in its own right as `bufferAcquireMs`.
        val preBufferAcquireNano = System.nanoTime()
        phase0Telemetry.beginGpuFrame(nowElapsedNs)
        GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT)
        val bufferAcquireMs = (System.nanoTime() - preBufferAcquireNano) / 1_000_000f

        // Category 9 P3.1: EMERGENCY/SHUTDOWN suspends optional filter rendering and analysis. The
        // latch is set immediately by the governor, not after the dwell, so the device can shed load
        // before a ladder step would land. Clearing it resumes on the next frame; TAA history is
        // invalidated once so the resume cannot blend pre-suspension history.
        val emergencySuspended = governor.isEmergencyWorkloadSuspended
        if (emergencySuspended != wasEmergencyWorkloadSuspended) {
            wasEmergencyWorkloadSuspended = emergencySuspended
            if (emergencySuspended) renderGraph.onWorkloadSuspended()
        }
        cameraSession?.setEmergencySuspended(emergencySuspended)

        val pipeline = signalPipeline
        // A05: resolve authoritative frame state; an active recording pin (including explicit
        // Normal with effect == null) never falls back to mutable live selection.
        val (runtimeSnapshot, runtimeControlState, effect) = resolveFrameExecutionState()
        val predOn = isPredictionEnabled && (pipeline?.isPredictionEnabled != false)
        var currentFaceState: FaceState? = null
        var resultAgeMs = 0f
        var snapshotReadbackMs = 0f

        if (emergencySuspended) {
            // Present an empty transparent frame; the camera preview beneath remains live. No filter
            // render, no preload upload and no blocking still readback happens while suspended.
            GLES30.glClearColor(0f, 0f, 0f, 0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
            pendingSnapshotCallback.getAndSet(null)?.invoke(null)
        } else {
        // Spread any queued background preload GPU uploads across frames on the bound GL thread,
        // bounded by both upload count and a measured per-frame time budget (A10).
        // WS-7 / A10-B: during legacy warm-up only the active Lens's own pending resources are
        // drained; when a newer XACA plan activation is pending, PackagePreloader.stepGlUploads
        // strictly prioritizes that latest pending activation over both old warm-up and neighbor
        // preload tasks.
        val warmupPrioritizePkg = if (governor.isInWarmup(nowElapsedNs / 1_000_000L)) activeEffect?.packageId else null
        val uploadCountCap = if (preloader?.hasPendingActivationUploads() == true) 2 else 1
        preloader?.stepGlUploads(
            renderGraph,
            renderGraph.textures,
            maxUploadsPerFrame = uploadCountCap,
            prioritizePackageId = warmupPrioritizePkg,
            maxUploadBudgetNs = PackagePreloader.DEFAULT_MAX_UPLOAD_BUDGET_NS
        )
        // X5.1: after genuine GPU upload progress, let the repository commit any ready plan. The
        // callback itself publishes atomically only when the preloader reports readiness for this
        // EGL context generation; UI application follows via applyRuntimeSnapshot.
        onAfterPreloadStep?.invoke(renderGraph.resourceOwner.contextGeneration)

        if (pipeline != null && effect != null) {
            // 1. Single-face fast path: return the primary FaceState directly with no List
            // allocation. Only build the multi-face list while slot 1 is visible or fading.
            val session = cameraSession
            val multiFaceStates: List<FaceState>?
            val faceState: FaceState
            if (session != null && session.hasActiveSecondaryFace()) {
                val states = session.consumeLatestFaceStates(nowElapsedNs, predOn)
                multiFaceStates = states
                faceState = states.firstOrNull()
                    ?: session.consumeLatestPrimaryFaceState(nowElapsedNs, predOn)
            } else {
                multiFaceStates = null
                faceState = session?.consumeLatestPrimaryFaceState(nowElapsedNs, predOn)
                    ?: pipeline.consumeLatestPredictedState(
                        renderElapsedNs = nowElapsedNs,
                        predictionEnabled = predOn
                    )
            }
            // Keep a reference to the latest immutable published state for still-photo fallback
            val published = pipeline.getLatestState()
            if (published.isVisible && published.fadeWeight >= 0.001f) {
                lastValidFaceState = published
            }
            // Note: faceState.isFrontCamera and faceState.projectionParams are carried per-frame from
            // AnalysisFrame -> FaceGeometrySnapshot -> FaceState so a frame captured before a camera
            // switch never uses the new camera's values.
            currentFaceState = faceState
            // Record ageAtRender ONLY while lifecycle == TRACKING (always renderElapsedNs - poseTimestampNs)
            if (faceState.lifecycle == FaceLifecycle.State.TRACKING && faceState.poseTimestampNs > 0L) {
                resultAgeMs = ((nowElapsedNs - faceState.poseTimestampNs).toFloat() / 1_000_000f).coerceAtLeast(0f)
            }

            val renderTimeSec = (nowElapsedNs - renderStartTimeNs).toFloat() / 1_000_000_000f

            // Execute Pass 1 + SignalBus + BehaviorRunner + SceneEvaluator + RenderGraph via CompositionSurface
            compositionSurface.activeRuntimeSnapshot = runtimeSnapshot
            compositionSurface.activeRuntimeControlState = runtimeControlState
            compositionSurface.activeEffect = effect
            if (multiFaceStates != null) {
                compositionSurface.renderFrameMulti(
                    faceStates = multiFaceStates,
                    dtSec = dt,
                    renderTimeSec = renderTimeSec,
                    nowMs = nowMs,
                    governor = governor
                )
            } else {
                compositionSurface.renderFrame(
                    faceState = faceState,
                    dtSec = dt,
                    renderTimeSec = renderTimeSec,
                    nowMs = nowMs,
                    governor = governor
                )
            }
        } else {
            val faceState = pipeline?.consumeLatestPredictedState(
                renderElapsedNs = nowElapsedNs,
                predictionEnabled = predOn
            ) ?: FaceState.EMPTY
            currentFaceState = faceState
            if (faceState.lifecycle == FaceLifecycle.State.TRACKING && faceState.poseTimestampNs > 0L) {
                resultAgeMs = ((nowElapsedNs - faceState.poseTimestampNs).toFloat() / 1_000_000f).coerceAtLeast(0f)
            }
            compositionSurface.activeRuntimeSnapshot = runtimeSnapshot
            compositionSurface.activeRuntimeControlState = runtimeControlState
            compositionSurface.activeEffect = null
            compositionSurface.renderFrame(
                faceState = faceState,
                dtSec = dt,
                renderTimeSec = 0f,
                nowMs = nowMs,
                governor = governor
            )
        }

        // Fulfill any pending still-photo GL overlay capture request using a dedicated offscreen FBO
        val snapshotCb = pendingSnapshotCallback.getAndSet(null)
        // A still-photo capture ends in a synchronous glFinish() inside renderAndReadOffscreenBitmap —
        // a GPU sync on the GL thread, not CPU work — so it is timed and subtracted from `cpuFrameMs`
        // rather than spiking the CPU figure on snapshot frames. Reported separately as well.
        if (snapshotCb != null) {
            val captureState = when {
                currentFaceState != null && currentFaceState.isVisible && currentFaceState.fadeWeight >= 0.01f -> currentFaceState
                lastValidFaceState != null -> lastValidFaceState!!.copy(isVisible = true, fadeWeight = 1.0f)
                else -> currentFaceState
            }
            val snapshotStartNano = System.nanoTime()
            val bmp = if (effect != null && captureState != null && viewportWidth > 0 && viewportHeight > 0) {
                renderAndReadOffscreenBitmap(effect, captureState, viewportWidth, viewportHeight)
            } else {
                null
            }
            snapshotReadbackMs = (System.nanoTime() - snapshotStartNano) / 1_000_000f
            snapshotCb.invoke(bmp)
        }
        }

        // Old System.nanoTime() duration around onDrawFrame kept ONLY as a debug stat
        val drawCpuDurationMs = (System.nanoTime() - drawStartNano).toFloat() / 1_000_000f

        // Record into zero-allocation LatencyProbe
        val activeProbe = cameraSession?.latencyProbe ?: latencyProbe
        activeProbe.cameraTextureOk = singleSceneSurface.isCameraTextureOk
        activeProbe.pathModeLabel =
            if (compositionSurface.mode == CompositionMode.SINGLE_SCENE_GL) "B" else "A"
        activeProbe.latestCameraSensorTimestampNs = singleSceneSurface.latestCameraSensorTimestampNs
        activeProbe.recordRenderFrame(
            renderTimestampNs = nowElapsedNs,
            faceState = currentFaceState ?: FaceState.EMPTY,
            drawCpuMs = drawCpuDurationMs,
            predictionOn = predOn
        )

        // Record frame-to-frame interval into performance governor (gated on RENDERMODE_CONTINUOUSLY)
        val isContinuous = (renderMode == RENDERMODE_CONTINUOUSLY)
        val trackerHz = cameraSession?.measuredTrackerRateHz ?: governor.targetTrackerCadenceHz.toFloat()
        val convMs = currentFaceState?.conversionMs ?: activeProbe.lastConversionMs
        val infMs = currentFaceState?.inferenceMs ?: activeProbe.lastInferenceMs

        // Category 9 P2.4: the two inputs the governor needs to bound its frame budget and to tell a
        // display-capped frame from an overloaded one. The cadence is written to the governor only
        // when it actually moves (deadband inside the setter); the attribution verdict is timestamped
        // when it was produced, not when it was read, so a stopped attributor's last verdict ages out
        // instead of suppressing demotion forever. Both use the elapsed-realtime clock the governor's
        // `nowMs` uses.
        governor.setDisplayCadenceMs(phase0Telemetry.pacing.cadenceMs)
        // WS-2: pass the full bottleneck cause (freshness and session epoch are enforced inside the
        // governor). `lastAttributionNs` is Long.MIN_VALUE before the first verdict, which the
        // governor treats as stale/unavailable → conservative legacy fallback.
        val attributionBottleneck = phase0Telemetry.attributor.current
        governor.reportFrameAttribution(
            displayCapped = attributionBottleneck == Bottleneck.DISPLAY_CAPPED,
            cadenceMs = phase0Telemetry.pacing.cadenceMs,
            atMs = phase0Telemetry.lastAttributionNs / 1_000_000L,
            loadCause = when (attributionBottleneck) {
                Bottleneck.GPU_BOUND -> PerformanceGovernor.LoadCause.GPU_BOUND
                Bottleneck.CPU_BOUND -> PerformanceGovernor.LoadCause.CPU_BOUND
                Bottleneck.TRACKER_WAIT -> PerformanceGovernor.LoadCause.TRACKER_WAIT
                Bottleneck.PRESENT_LIMITED -> PerformanceGovernor.LoadCause.PRESENT_LIMITED
                else -> PerformanceGovernor.LoadCause.UNKNOWN
            }
        )
        governor.recordFrameDuration(
            durationMs = frameIntervalMs,
            nowMs = nowElapsedNs / 1_000_000L,
            resultAgeAtRenderMs = resultAgeMs,
            currentTrackerHz = trackerHz,
            drawCpuDurationMs = drawCpuDurationMs,
            isContinuousRender = isContinuous,
            conversionMs = convMs,
            inferenceMs = infMs
        )

        // Category 9 Phase 0: close the frame. `cpuFrameMs` is the measured CPU frame-processing time
        // (the reference's FPT) — the onDrawFrame CPU span with the two blocking waits removed: the
        // driver's back-buffer acquisition, and a still-photo readback's synchronous glFinish. Neither
        // is CPU work the engine chose to do, and on device the first is the larger of the two by an
        // order of magnitude. Both are reported in their own right, so nothing subtracted here is
        // hidden. `drawCpuDurationMs` above is deliberately left untouched: the governor keeps it as a
        // debug-only stat and its meaning must not shift underneath it.
        val frameWallMs = (System.nanoTime() - drawStartNano) / 1_000_000f
        val cpuFrameMs = (frameWallMs - bufferAcquireMs - snapshotReadbackMs).coerceAtLeast(0f)
        recordActivationProgress(nowElapsedNs, frameLensGeneration)
        phase0Telemetry.onFrameEnd(
            frameIntervalMs = frameIntervalMs,
            cpuFrameMs = cpuFrameMs,
            bufferAcquireMs = bufferAcquireMs,
            snapshotReadbackMs = snapshotReadbackMs,
            vsyncTimestampNs = latestChoreographerFrameTimeNs,
            thermalStatus = governor.thermalStatus,
            memoryPressured = governor.thermalMonitor.isMemoryPressured,
            nowNs = nowElapsedNs,
            // WS-3: present/queue wait, measured outside onDrawFrame (see top of this method).
            presentWaitMs = presentWaitMs,
            // WS-6: result age only while tracking; stage latencies only when positive, so an
            // unmeasured/zero default never drags a percentile toward zero.
            trackerAgeMs = if (currentFaceState?.lifecycle == FaceLifecycle.State.TRACKING) resultAgeMs else Float.NaN,
            conversionMs = if (convMs.isFinite() && convMs > 0f) convMs else Float.NaN,
            inferenceMs = if (infMs.isFinite() && infMs > 0f) infMs else Float.NaN
        )
        // End of this frame; the next frame's start minus this instant is its present/queue wait.
        lastDrawEndNano = System.nanoTime()
    }

    /**
     * Category 9 Phase 0 LAT probe.
     *
     * The probe is **armed in the [activeEffect] setter**, at the instant the Lens is selected — that is
     * the moment the user perceives, and it happens on the main thread potentially several frames before
     * anything renders. This method only closes it, at the end of the first frame submitted after that.
     *
     * The previous implementation armed here, at frame end, gated on the preloader's readiness stages.
     * That could never yield a value: readiness is only observable at the end of a frame, and the first
     * presented frame was then the same frame — so the probe either closed at ≈0 ms or, when the stage
     * gate never matched, never closed at all. On device 2 it reported `n/a` for all 61 reports across
     * five Lens switches, and nothing in the output distinguished "not armed" from "not supported".
     *
     * [LIMITATION] The end point is the end of `onDrawFrame`, where `GLSurfaceView` submits the buffer;
     * the real present follows up to one display period later. LAT is accurate to ~±1 vsync and is
     * measured on this device — the reference's 650 ms threshold transfers, its published figure does not.
     *
     * [frameLensGeneration] is the generation read at frame **start**. A Lens selected while this
     * frame was already in flight bumps the generation, so this frame belongs to the previous Lens and
     * must not close the new measurement. Passing it through is what prevents the sub-millisecond
     * LATs that an in-flight completion produced.
     */
    private fun recordActivationProgress(nowElapsedNs: Long, frameLensGeneration: Long) {
        phase0Telemetry.activation.markFramePresented(nowElapsedNs, frameLensGeneration)
    }

    /**
     * Captures the currently rendered OpenGL filter overlay as a transparent ARGB_8888 Bitmap.
     */
    suspend fun captureFilterBitmap(): Bitmap? {
        if (activeEffect == null || viewportWidth <= 0 || viewportHeight <= 0) return null
        return withTimeoutOrNull(2000L) {
            suspendCancellableCoroutine { cont ->
                pendingSnapshotCallback.set { bmp ->
                    if (cont.isActive) {
                        cont.resume(bmp)
                    }
                }
                requestRender()
            }
        }
    }

    /**
     * Renders the active effect into a dedicated offscreen RGBA8 + Depth16 FBO and reads it back
     * via native copyPixelsFromBuffer. This guarantees reliable readback across all mobile GPUs
     * regardless of SurfaceFlinger ZOrderOnTop window surface flags, and avoids slow byte loops.
     */
    private fun renderAndReadOffscreenBitmap(
        effect: CompiledEffect,
        faceState: com.example.engine.signal.FaceState,
        width: Int,
        height: Int
    ): Bitmap? {
        val fbos = IntArray(1)
        val texs = IntArray(1)
        val rbos = IntArray(1)
        return try {
            GLES30.glGenFramebuffers(1, fbos, 0)
            GLES30.glGenTextures(1, texs, 0)
            GLES30.glGenRenderbuffers(1, rbos, 0)

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texs[0])
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA,
                width, height, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, rbos[0])
            GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GlDepthFormat.INTERNAL_FORMAT, width, height)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[0])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, texs[0], 0
            )
            GLES30.glFramebufferRenderbuffer(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
                GLES30.GL_RENDERBUFFER, rbos[0]
            )

            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (status == GLES30.GL_FRAMEBUFFER_COMPLETE) {
                GLES30.glViewport(0, 0, width, height)
                GLES30.glColorMask(true, true, true, true)
                GLES30.glDepthMask(true)
                GLES30.glClearColor(0f, 0f, 0f, 0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

                if (compositionSurface.mode == CompositionMode.SINGLE_SCENE_GL && singleSceneSurface.isCameraTextureOk) {
                    singleSceneSurface.renderCameraBackgroundToCurrentFbo()
                }
                // BUG-04: the still snapshot is the settled pose, independent of live damping state.
                evaluator.resetAttachmentDamping()
                evaluator.evaluate(effect, faceState, effect.propertySlots)
                val snapshotFrameCtx = DeterministicFrameContext.forPhoto(
                    packageId = effect.packageId,
                    photoTimeSec = effect.photoPolicy.timeSec ?: renderGraph.lastFrameContext.renderTimeSec,
                    explicitSeed = effect.photoPolicy.seed
                )
                renderGraph.render(
                    effect = effect,
                    faceState = faceState,
                    evaluator = evaluator,
                    viewportWidth = width,
                    viewportHeight = height,
                    governor = governor,
                    frameContext = snapshotFrameCtx,
                    // R1.2: the snapshot FBO is the explicit `$scene` resource for this render.
                    sceneFboId = fbos[0],
                    sceneColorTexId = texs[0]
                )
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[0])
                GLES30.glFinish()
            } else {
                // Fallback to default framebuffer if offscreen FBO incomplete
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glFinish()
            }

            val buffer = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buffer)
            buffer.rewind()

            val rawBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            rawBitmap.copyPixelsFromBuffer(buffer)

            // Flip vertically from OpenGL bottom-left origin to Android top-left Bitmap origin
            val flipMatrix = android.graphics.Matrix().apply { preScale(1f, -1f) }
            val flipped = Bitmap.createBitmap(rawBitmap, 0, 0, width, height, flipMatrix, false)
            if (flipped !== rawBitmap) {
                rawBitmap.recycle()
            }
            flipped
        } catch (e: Exception) {
            null
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, 0)
            if (fbos[0] != 0) GLES30.glDeleteFramebuffers(1, fbos, 0)
            if (texs[0] != 0) GLES30.glDeleteTextures(1, texs, 0)
            if (rbos[0] != 0) GLES30.glDeleteRenderbuffers(1, rbos, 0)
        }
    }

    fun release() {
        unregisterChoreographerOnMainThread()
        val latch = CountDownLatch(1)
        val task = Runnable {
            try {
                transparentOverlaySurface.release()
                singleSceneSurface.release()
            } finally {
                latch.countDown()
            }
        }
        if (renderGraph.resourceOwner.isCurrentThreadTheBoundGlThread()) {
            task.run()
        } else {
            queueEvent(task)
            // Same ordering rule as `onStop`: release while the EGL context is still current.
            try {
                latch.await(GL_RELEASE_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}
