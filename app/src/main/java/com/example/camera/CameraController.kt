package com.example.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.View
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionFilter
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.camera.view.TransformExperimental
import androidx.camera.view.transform.CoordinateTransform
import androidx.camera.view.transform.ImageProxyTransformFactory
import androidx.camera.view.transform.OutputTransform
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.example.engine.capture.CameraSession
import com.example.engine.capture.FrameClock
import com.example.engine.capture.SurfaceTextureCameraInputSurface
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.perception.AnalysisResolutionMode
import com.example.engine.perception.ConversionMode
import com.example.engine.perception.MediaPipeFaceGeometryProvider
import com.example.engine.perception.ProviderConfig
import com.example.engine.photo.StillPipeline
import com.example.engine.render.CompositionMode
import com.example.engine.scene.CompiledEffect
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.SignalPipeline
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * CameraController integrates CameraX, CameraSession, PerformanceGovernor, and MediaPipeFaceGeometryProvider.
 * Crucial rule: Changing active filter never restarts the camera or tracker!
 *
 * Defaults:
 * - `analysisResolutionMode = AnalysisResolutionMode.SMALL` (smallest 16:9 >= 320x180; `LEGACY` still selectable)
 * - `useRgbaOutputFormat = false` (`ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888`)
 * - `useGpuDelegate = false` (MediaPipe `Delegate.CPU`)
 *
 * Aspect Ratio / Crop & Single-Mirror Policy (README Sections 7 & 10):
 * - Both `Preview` and `ImageAnalysis` are bound together in a shared `UseCaseGroup` with
 *   `previewView.viewPort` (`FILL_CENTER`) and a 16:9 target aspect ratio (`AspectRatio.RATIO_16_9`
 *   in `LEGACY`, or smallest 16:9 >= 320x180 in `SMALL`).
 * - `PreviewView.outputTransform` is cached on the MAIN thread (updated on bind, layout changes,
 *   display rotation changes, and lens switches) and composed with the frame's `ImageProxy`
 *   transform via `CoordinateTransform(analysisOutputTransform, previewOutputTransform)` on the
 *   analysis thread.
 * - SINGLE MIRROR POLICY:
 *   - 2D Landmark Path: CameraX `PreviewView.outputTransform` (or the analytical fallback
 *     `FacePoseAdapter.computeManualFillCenterImageToViewTransform`) already mirrors the front
 *     camera (`isFrontCamera == true`). Therefore `FacePoseAdapter.mapLandmarkToView` applies
 *     `imageToViewTransform` directly with NO extra manual flip.
 *   - 3D Pose / Mesh Path: `MediaPipeFaceGeometryProvider.calibratePoseMatrix` and `SignalPipeline`
 *     remain in unmirrored camera space. The single mirror for the 3D path is applied in
 *     `FacePoseAdapter.createCameraProjection(..., frontFacing = isFrontCamera)` via negated
 *     `proj[0] = -f / aspect`.
 */
class CameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner
) {
    companion object {
        private const val TAG = "CameraController"
        const val SMALL_16_9_MIN_LONG_EDGE_PX = 320
        const val SMALL_16_9_MIN_SHORT_EDGE_PX = 180
        const val PHOTO_MAX_LONG_EDGE_PX = 2560
        const val PHOTO_MAX_SHORT_EDGE_PX = 1440

        /**
         * Selects the smallest 16:9 resolution whose dimensions are >= ~320x180 (preserving the
         * exact same 16:9 aspect ratio as `Preview` and `LEGACY` `ImageAnalysis`).
         */
        fun selectSmall16By9Resolution(
            supportedSizes: List<Size>,
            minLongEdge: Int = SMALL_16_9_MIN_LONG_EDGE_PX,
            minShortEdge: Int = SMALL_16_9_MIN_SHORT_EDGE_PX
        ): List<Size> {
            if (supportedSizes.isEmpty()) return emptyList()

            val targetRatio = 16f / 9f
            val is16By9 = { s: Size ->
                val longE = max(s.width, s.height).toFloat()
                val shortE = min(s.width, s.height).coerceAtLeast(1).toFloat()
                abs((longE / shortE) - targetRatio) <= 0.08f
            }

            val qualifying16By9 = supportedSizes
                .filter { s ->
                    is16By9(s) &&
                        max(s.width, s.height) >= minLongEdge &&
                        min(s.width, s.height) >= minShortEdge
                }
                .sortedBy { it.width * it.height }

            val smaller16By9Fallback = supportedSizes
                .filter { s -> is16By9(s) && s !in qualifying16By9 }
                .sortedByDescending { it.width * it.height }

            val otherQualifying = supportedSizes
                .filter { s ->
                    !is16By9(s) &&
                        max(s.width, s.height) >= minLongEdge &&
                        min(s.width, s.height) >= minShortEdge
                }
                .sortedBy { it.width * it.height }

            val remaining = supportedSizes
                .filter { s ->
                    s !in qualifying16By9 && s !in smaller16By9Fallback && s !in otherQualifying
                }
                .sortedBy { it.width * it.height }

            return qualifying16By9 + smaller16By9Fallback + otherQualifying + remaining
        }

        fun buildSmall16By9ResolutionSelector(): ResolutionSelector {
            return ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(SMALL_16_9_MIN_LONG_EDGE_PX, SMALL_16_9_MIN_SHORT_EDGE_PX),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .setResolutionFilter(
                    ResolutionFilter { supportedSizes, _ ->
                        selectSmall16By9Resolution(supportedSizes)
                    }
                )
                .build()
        }

        /**
         * Photo stream budget: still capture does not need the sensor's maximum 3264x1840 when the
         * still pipeline caps output at 2560 long edge. Prefer the largest 16:9 size at or below
         * [PHOTO_MAX_LONG_EDGE_PX], then other capped sizes, then the remaining fallbacks.
         */
        fun selectPhotoResolution(supportedSizes: List<Size>): List<Size> {
            if (supportedSizes.isEmpty()) return emptyList()
            val targetRatio = 16f / 9f
            val is16By9 = { s: Size ->
                val longE = max(s.width, s.height).toFloat()
                val shortE = min(s.width, s.height).coerceAtLeast(1).toFloat()
                abs((longE / shortE) - targetRatio) <= 0.08f
            }
            val capped = supportedSizes.filter {
                max(it.width, it.height) <= PHOTO_MAX_LONG_EDGE_PX
            }
            val preferred = if (capped.isNotEmpty()) capped else supportedSizes
            val exact16By9 = preferred.filter(is16By9).sortedByDescending { it.width.toLong() * it.height }
            val otherCapped = preferred.filterNot(is16By9).sortedByDescending { it.width.toLong() * it.height }
            val remaining = supportedSizes
                .filterNot { it in preferred }
                .sortedByDescending { it.width.toLong() * it.height }
            return exact16By9 + otherCapped + remaining
        }

        /** Maps normalized display rotation degrees to the CameraX `Surface.ROTATION_*` constant. */
        fun displayRotationToSurfaceRotation(rotationDegrees: Int): Int =
            when (FacePoseAdapter.normalizeRotationDegrees(rotationDegrees)) {
                90 -> Surface.ROTATION_90
                180 -> Surface.ROTATION_180
                270 -> Surface.ROTATION_270
                else -> Surface.ROTATION_0
            }

        private fun buildPhotoResolutionSelector(): ResolutionSelector {
            return ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(PHOTO_MAX_LONG_EDGE_PX, PHOTO_MAX_SHORT_EDGE_PX),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .setResolutionFilter(
                    ResolutionFilter { supportedSizes, _ ->
                        selectPhotoResolution(supportedSizes)
                    }
                )
                .build()
        }
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var imageCapture: ImageCapture? = null
    private var preview: Preview? = null
    private var camera: Camera? = null
    private var boundPreviewView: PreviewView? = null

    private enum class CameraBindReason {
        INITIAL,
        USER_LENS_SWITCH,
        ANALYSIS_RESOLUTION_MODE,
        OUTPUT_IMAGE_FORMAT
    }

    private var cameraBindCount: Int = 0

    /**
     * BUG-09: bind-scoped generation incremented at the start of every CameraX bind. Captured by
     * the analyzer, capture-metadata callback, SurfaceRequest callbacks and still-capture path so
     * work from an older camera/lens cannot mutate newer state.
     */
    @Volatile
    private var bindGeneration: Long = 0L

    /** Current bind generation (telemetry / regression tests). */
    val activeBindGeneration: Long
        get() = bindGeneration

    /**
     * Authoritative active-camera configuration callback: (isFrontCamera, displayRotationDegrees,
     * bindGeneration). Wired by the UI to the GL surface so composition mirroring/attachment
     * suppression never depends on a FaceState from the previous camera.
     */
    @Volatile
    var onCameraConfigChanged: ((Boolean, Int, Long) -> Unit)? = null

    private val analysisExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CameraAnalysisExecutor").apply { isDaemon = true }
    }
    private val photoWorkerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PhotoWorkerExecutor").apply { isDaemon = true }
    }
    private val photoWorkerDispatcher = photoWorkerExecutor.asCoroutineDispatcher()

    /**
     * Recorder initialization creates MediaCodec/AudioRecord/MediaMuxer instances. Keep that work
     * off the main thread so start-recording does not skip UI frames.
     */
    private val recordingInitExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "XelvicRecordingInit").apply { isDaemon = true }
    }

    val governor = PerformanceGovernor(context)
    val signalPipeline = SignalPipeline()
    val faceProvider = MediaPipeFaceGeometryProvider(
        context = context
    )
    val cameraSession = CameraSession(faceProvider, signalPipeline, governor)
    val stillPipeline = StillPipeline(faceProvider = faceProvider)
    val cameraInputSurface = SurfaceTextureCameraInputSurface(
        clockOffsetCalibrator = cameraSession.clockOffsetCalibrator
    )

    // Debug flags (default resolution mode is SMALL; LEGACY remains selectable; default path is PATH:A)
    @Volatile
    var pathMode: CompositionMode = CompositionMode.TRANSPARENT_OVERLAY
        private set

    @Volatile
    var analysisResolutionMode: AnalysisResolutionMode = AnalysisResolutionMode.SMALL
        private set

    @Volatile
    var useRgbaOutputFormat: Boolean = false
        private set

    @Volatile
    var useGpuDelegate: Boolean = false
        private set

    @Volatile
    var isDebugBlendshapesEnabled: Boolean = true
        private set

    @Volatile
    var useLowAnalysisThreadPriority: Boolean = false
        private set

    @Volatile
    var useHighRenderThreadPriority: Boolean = false
        private set

    @Volatile
    var conversionMode: ConversionMode = ConversionMode.FAST
        private set

    init {
        cameraInputSurface.subscribe {
            cameraSession.latencyProbe.cameraTextureOk = cameraInputSurface.hasValidFrame
            cameraSession.latencyProbe.latestCameraSensorTimestampNs = cameraInputSurface.lastSensorTimestampNs
        }
    }

    // Cached PreviewView outputTransform and dimensions updated ONLY on the MAIN thread
    @OptIn(TransformExperimental::class)
    @Volatile
    private var cachedPreviewOutputTransform: OutputTransform? = null

    @Volatile
    private var cachedPreviewWidth: Int =
        context.resources.displayMetrics.widthPixels.takeIf { it > 0 } ?: 1080

    @Volatile
    private var cachedPreviewHeight: Int =
        context.resources.displayMetrics.heightPixels.takeIf { it > 0 } ?: 1920

    private val previewLayoutListener = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
        val pv = view as? PreviewView ?: return@OnLayoutChangeListener
        refreshCachedPreviewOutputTransformOnMainThread(pv)
    }

    // Reusable transform helpers confined to the single-threaded analysisExecutor
    @OptIn(TransformExperimental::class)
    private val imageProxyTransformFactory = ImageProxyTransformFactory().apply {
        isUsingCropRect = true
        isUsingRotationDegrees = true
    }
    private val reusableCoordinateMatrix = Matrix()
    private val reusableNormalizedMatrix = Matrix()
    private val reusableImageToViewFloats = FloatArray(9)

    private val _isFrontCamera = MutableStateFlow(true)
    val isFrontCamera: StateFlow<Boolean> = _isFrontCamera.asStateFlow()

    private val _isCameraReady = MutableStateFlow(false)
    val isCameraReady: StateFlow<Boolean> = _isCameraReady.asStateFlow()

    @OptIn(TransformExperimental::class)
    private fun refreshCachedPreviewOutputTransformOnMainThread(previewView: PreviewView?) {
        if (previewView == null) return
        val w = previewView.width
        val h = previewView.height
        if (w > 0 && h > 0) {
            cachedPreviewWidth = w
            cachedPreviewHeight = h
            if (cameraInputSurface.options.viewportWidth != w || cameraInputSurface.options.viewportHeight != h) {
                cameraInputSurface.updateOptions(
                    cameraInputSurface.options.copy(
                        viewportWidth = w,
                        viewportHeight = h
                    )
                )
            }
        }
        cachedPreviewOutputTransform = try {
            previewView.outputTransform
        } catch (_: Throwable) {
            null
        }
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val longStopCloseRunnable = Runnable {
        cameraSession.checkLongStopTimeout()
    }

    fun start(previewView: PreviewView) {
        governor.thermalMonitor.start()
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            try {
                cameraProvider = cameraProviderFuture.get()
                // Prewarm MediaPipe before CameraX binding: landmarker creation is the multi-second
                // startup cost; the dispatch thread must be ready when the first analysis frame lands.
                if (!cameraSession.isProviderStarted) {
                    cameraSession.startProvider(
                        ProviderConfig(
                            outputPose = true,
                            outputBlendshapes = isDebugBlendshapesEnabled,
                            // If a filter was selected before the camera started, request its
                            // shared-effect face budget up front; otherwise keep the fast path.
                            maxFaces = if (cameraSession.activeEffect != null) {
                                com.example.engine.perception.MultiFaceSupport.MAX_SUPPORTED_FACES
                            } else {
                                1
                            },
                            useGpu = useGpuDelegate,
                            analysisLongEdgePx = governor.targetAnalysisSizePx
                        )
                    )
                }
                bindCamera(previewView, CameraBindReason.INITIAL)
                _isCameraReady.value = true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start CameraProvider: ${e.message}", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /** A05: recording lifecycle lock & pinned tracker requirements so recording never drifts. */
    private val recordingControlLock = Any()

    @Volatile
    var recordingPhase: com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase =
        com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE
        private set

    /** True during STARTING, RECORDING, or STOPPING; blocks lens flip & live tracker drift. */
    val isRecordingMutationLocked: Boolean
        get() = recordingPhase != com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE

    private var hasPinnedRecordingTrackerEffect: Boolean = false
    private var pinnedRecordingTrackerEffect: CompiledEffect? = null
    private var latestLiveEffectForTracker: CompiledEffect? = null

    fun applyEffectRequirements(effect: CompiledEffect?) {
        val effectToApply: CompiledEffect? = synchronized(recordingControlLock) {
            latestLiveEffectForTracker = effect
            if (hasPinnedRecordingTrackerEffect) {
                pinnedRecordingTrackerEffect
            } else {
                effect
            }
        }
        cameraSession.applyEffectRequirements(effectToApply)
    }

    private fun pinTrackerRequirementsForRecording(pinnedEffect: CompiledEffect?) {
        synchronized(recordingControlLock) {
            hasPinnedRecordingTrackerEffect = true
            pinnedRecordingTrackerEffect = pinnedEffect
        }
        cameraSession.applyEffectRequirements(pinnedEffect)
    }

    private fun releaseTrackerRequirementsAfterRecording() {
        val restored: CompiledEffect? = synchronized(recordingControlLock) {
            hasPinnedRecordingTrackerEffect = false
            pinnedRecordingTrackerEffect = null
            latestLiveEffectForTracker
        }
        cameraSession.applyEffectRequirements(restored)
    }

    /** A05: called when lifecycle interruption auto-stops recording on the GL view. */
    fun onRecordingAutoStopped() {
        synchronized(recordingControlLock) {
            recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE
        }
        releaseTrackerRequirementsAfterRecording()
    }

    fun onPause() {
        governor.thermalMonitor.stop()
        cameraInputSurface.setPaused(true)
        cameraSession.onPause()
    }

    @JvmOverloads
    fun onStop(nowElapsedMs: Long = FrameClock.elapsedRealtimeNs() / 1_000_000L) {
        mainHandler.removeCallbacks(longStopCloseRunnable)
        governor.thermalMonitor.stop()
        cameraInputSurface.setPaused(true)
        cameraSession.onStop(nowElapsedMs)
        mainHandler.postDelayed(
            longStopCloseRunnable,
            CameraSession.LONG_STOP_PROVIDER_IDLE_TIMEOUT_MS
        )
    }

    @JvmOverloads
    fun onStart(nowElapsedMs: Long = FrameClock.elapsedRealtimeNs() / 1_000_000L) {
        mainHandler.removeCallbacks(longStopCloseRunnable)
        cameraSession.onStart(nowElapsedMs)
    }

    @JvmOverloads
    fun onResume(nowElapsedMs: Long = FrameClock.elapsedRealtimeNs() / 1_000_000L) {
        mainHandler.removeCallbacks(longStopCloseRunnable)
        // Foreground is a memory-pressure boundary: release any latch left from before background.
        governor.thermalMonitor.clearMemoryPressure()
        governor.thermalMonitor.start()
        cameraInputSurface.setPaused(false)
        cameraSession.onResume(nowElapsedMs)
        refreshCachedPreviewOutputTransformOnMainThread(boundPreviewView)
    }

    fun onDisplayRotationChanged(rotationDegrees: Int) {
        val normalized = FacePoseAdapter.normalizeRotationDegrees(rotationDegrees)
        cameraSession.onDisplayRotationChanged(normalized)
        // BUG-09: keep Preview, ImageAnalysis and ImageCapture target rotation synchronized with
        // the display rotation; display rotation stays distinct from per-frame sensor/image rotation.
        applyTargetRotationToUseCases(normalized)
        refreshCachedPreviewOutputTransformOnMainThread(boundPreviewView)
        onCameraConfigChanged?.invoke(_isFrontCamera.value, normalized, bindGeneration)
    }

    private fun applyTargetRotationToUseCases(rotationDegrees: Int) {
        val surfaceRotation = displayRotationToSurfaceRotation(rotationDegrees)
        try {
            preview?.setTargetRotation(surfaceRotation)
        } catch (_: Throwable) {
        }
        try {
            imageAnalysis?.setTargetRotation(surfaceRotation)
        } catch (_: Throwable) {
        }
        try {
            imageCapture?.setTargetRotation(surfaceRotation)
        } catch (_: Throwable) {
        }
    }

    @OptIn(TransformExperimental::class)
    fun toggleCamera(previewView: PreviewView) {
        if (isRecordingMutationLocked) {
            Log.i(TAG, "Ignoring camera flip while recording phase=$recordingPhase")
            return
        }
        val nextFront = !_isFrontCamera.value
        _isFrontCamera.value = nextFront
        // Clear cached PreviewView transform immediately on lens switch so stale lens transform is not reused
        cachedPreviewOutputTransform = null
        cameraInputSurface.updateOptions(
            cameraInputSurface.options.copy(
                mirrorH = nextFront,
                viewportWidth = cachedPreviewWidth,
                viewportHeight = cachedPreviewHeight
            )
        )
        // bindCamera advances the bind generation and performs the session's complete per-camera
        // tracking reset in beginCameraBind (no separate lens-change reset/generation bump).
        bindCamera(previewView, CameraBindReason.USER_LENS_SWITCH)
    }

    /**
     * Switches `analysisResolutionMode` between `LEGACY` and `SMALL` (smallest 16:9 >= 320x180),
     * rebinds CameraX, and resets `ClockOffsetCalibrator` and `LatencyProbe` rolling windows.
     */
    fun setAnalysisResolutionMode(mode: AnalysisResolutionMode, previewView: PreviewView?) {
        if (this.analysisResolutionMode == mode) return
        this.analysisResolutionMode = mode
        faceProvider.setResolutionModeForTelemetry(mode)
        val fmtLabel = if (useRgbaOutputFormat) "RGBA_8888" else "YUV_420_888"
        cameraSession.onAnalysisRebound(
            formatLabel = fmtLabel,
            resolutionModeLabel = mode.name
        )
        if (previewView != null) {
            bindCamera(previewView, CameraBindReason.ANALYSIS_RESOLUTION_MODE)
        }
    }

    /**
     * Switches `ImageAnalysis` output format between `YUV_420_888` (`false`) and `RGBA_8888` (`true`),
     * rebinds CameraX, and resets `ClockOffsetCalibrator` and `LatencyProbe` rolling windows.
     */
    fun setUseRgbaOutputFormat(useRgba: Boolean, previewView: PreviewView?) {
        if (this.useRgbaOutputFormat == useRgba) return
        this.useRgbaOutputFormat = useRgba
        val fmtLabel = if (useRgba) "RGBA_8888" else "YUV_420_888"
        cameraSession.onAnalysisRebound(
            formatLabel = fmtLabel,
            resolutionModeLabel = analysisResolutionMode.name
        )
        if (previewView != null) {
            bindCamera(previewView, CameraBindReason.OUTPUT_IMAGE_FORMAT)
        }
    }

    /**
     * Switches MediaPipe delegate between `CPU` (`false`) and `GPU` (`true`), retiring the old
     * landmarker only after any in-flight inference finishes, and resets `LatencyProbe`.
     */
    fun setUseGpuDelegate(useGpu: Boolean) {
        this.useGpuDelegate = useGpu
        cameraSession.setUseGpuDelegate(useGpu)
    }

    /**
     * Enables or disables face blendshape output (`BLEND:ON/OFF`) at runtime on the analysis thread
     * with a 3-second warm-up window.
     */
    fun setDebugBlendshapesEnabled(enabled: Boolean) {
        this.isDebugBlendshapesEnabled = enabled
        cameraSession.setDebugBlendshapesEnabled(enabled)
    }

    /**
     * Toggles the thread priority of the analysis/conversion thread (`PRIO:NORM/LOW`).
     */
    fun setUseLowAnalysisThreadPriority(lowPriority: Boolean) {
        this.useLowAnalysisThreadPriority = lowPriority
        cameraSession.setUseLowAnalysisThreadPriority(lowPriority)
    }

    /**
     * Toggles the GL render thread priority (`RPRIO:NORM/HIGH`) on [glView].
     */
    fun setUseHighRenderThreadPriority(
        highPriority: Boolean,
        glView: com.example.engine.render.XelvicGlSurfaceView?
    ) {
        this.useHighRenderThreadPriority = highPriority
        cameraSession.latencyProbe.renderThreadPriorityLabel = if (highPriority) "HIGH" else "NORM"
        glView?.setUseHighRenderThreadPriority(highPriority)
    }

    /**
     * Toggles the conversion path (`CONV:FAST` single-pass vs `CONV:OLD` two-stage),
     * resetting `LatencyProbe` rolling windows and starting a 3-second warm-up.
     */
    fun setConversionMode(mode: ConversionMode) {
        this.conversionMode = mode
        cameraSession.setConversionMode(mode)
    }

    /**
     * Switches between `PATH:A` (`TRANSPARENT_OVERLAY`, default) and `PATH:B` (`SINGLE_SCENE_GL`)
     * without restarting `MediaPipeFaceGeometryProvider`.
     */
    fun setPathMode(
        mode: CompositionMode,
        previewView: PreviewView?,
        glView: com.example.engine.render.XelvicGlSurfaceView?
    ) {
        val changed = this.pathMode != mode
        this.pathMode = mode
        if (changed) {
            Log.i(TAG, "Path mode switched to ${mode.name} (surface-provider swap, no CameraX rebind)")
        }
        cameraSession.latencyProbe.pathModeLabel =
            if (mode == CompositionMode.SINGLE_SCENE_GL) "B" else "A"
        cameraInputSurface.updateOptions(
            cameraInputSurface.options.copy(
                cropCenter = true,
                mirrorH = cameraSession.isFrontCamera,
                viewportWidth = cachedPreviewWidth,
                viewportHeight = cachedPreviewHeight
            )
        )
        glView?.bindCameraInputSurface(cameraInputSurface)
        glView?.setRequestedPathMode(mode)
        val activePreview = preview
        if (activePreview != null && previewView != null) {
            previewView.visibility = View.VISIBLE
            if (mode == CompositionMode.SINGLE_SCENE_GL) {
                activePreview.surfaceProvider =
                    cameraInputSurface.createSurfaceProvider(ContextCompat.getMainExecutor(context))
            } else {
                activePreview.surfaceProvider = previewView.surfaceProvider
            }
        }
        cameraSession.latencyProbe.cameraTextureOk =
            (glView?.isCameraTextureOk == true) || cameraInputSurface.hasValidFrame
    }

    @Volatile
    private var pathModeBeforeRecording: CompositionMode? = null

    /**
     * Starts real-time GPU + AAC audio video recording via [glView]'s `VideoRecorderPipeline`.
     * Automatically engages `SINGLE_SCENE_GL` (`Path B`) if the session was in `TRANSPARENT_OVERLAY`
     * so `SingleSceneCompositionSurface.sceneFbo` receives the live camera background + 3D AR + Beauty scene.
     */
    fun startVideoRecording(
        outputFile: java.io.File,
        enableAudio: Boolean,
        previewView: PreviewView?,
        glView: com.example.engine.render.XelvicGlSurfaceView?,
        // Pass the real preview geometry through. The recorder derives the encoder size from these
        // dimensions while preserving this aspect ratio and clamping to the device's advertised
        // encoder limits; independently clamping width/height here would distort the aspect instead.
        width: Int = cachedPreviewWidth.coerceAtLeast(2),
        height: Int = cachedPreviewHeight.coerceAtLeast(2)
    ): Boolean {
        val view = glView ?: return false
        synchronized(recordingControlLock) {
            if (recordingPhase != com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE) {
                return false
            }
            recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STARTING
        }
        val pinnedGeometry = com.example.engine.capture.VideoRecorderPipeline.PinnedCameraGeometry(
            isFrontCamera = _isFrontCamera.value,
            displayRotationDegrees = cameraSession.displayRotationDegrees,
            bindGeneration = bindGeneration,
            viewportWidth = width,
            viewportHeight = height
        )
        val pin = view.beginRecordingSession(pinnedGeometry)
        if (pin == null) {
            synchronized(recordingControlLock) {
                recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE
            }
            return false
        }
        pinTrackerRequirementsForRecording(pin.effect)
        if (pathMode != CompositionMode.SINGLE_SCENE_GL) {
            pathModeBeforeRecording = pathMode
            setPathMode(CompositionMode.SINGLE_SCENE_GL, previewView, view)
        } else {
            pathModeBeforeRecording = null
        }
        val config = com.example.engine.capture.VideoRecorderPipeline.RecordingConfig(
            outputFile = outputFile,
            width = width,
            height = height,
            enableAudio = enableAudio,
            useHardwareCodec = true
        )
        val started = view.startVideoRecorderOnCurrentThread(config, pin.sessionId)
        if (started) {
            synchronized(recordingControlLock) {
                recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.RECORDING
            }
            view.onVideoRecordingStarted()
        } else {
            synchronized(recordingControlLock) {
                recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE
            }
            releaseTrackerRequirementsAfterRecording()
            if (pathModeBeforeRecording != null) {
                val restore = pathModeBeforeRecording!!
                pathModeBeforeRecording = null
                setPathMode(restore, previewView, view)
            }
        }
        return started
    }

    /**
     * Non-blocking recording start for the UI thread.
     *
     * A05: pins the complete recording session (snapshot including explicit Normal, certified
     * runtime-control state, camera geometry, resource leases and tracker requirements) atomically
     * on the caller thread BEFORE dispatching `MediaCodec`/`AudioRecord`/`MediaMuxer`
     * initialization to [recordingInitExecutor].
     */
    fun startVideoRecordingAsync(
        outputFile: java.io.File,
        enableAudio: Boolean,
        previewView: PreviewView?,
        glView: com.example.engine.render.XelvicGlSurfaceView?,
        width: Int = cachedPreviewWidth.coerceAtLeast(2),
        height: Int = cachedPreviewHeight.coerceAtLeast(2),
        onComplete: (Boolean) -> Unit
    ) {
        val view = glView ?: run {
            onComplete(false)
            return
        }
        synchronized(recordingControlLock) {
            if (recordingPhase != com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE) {
                onComplete(false)
                return
            }
            recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STARTING
        }
        val pinnedGeometry = com.example.engine.capture.VideoRecorderPipeline.PinnedCameraGeometry(
            isFrontCamera = _isFrontCamera.value,
            displayRotationDegrees = cameraSession.displayRotationDegrees,
            bindGeneration = bindGeneration,
            viewportWidth = width,
            viewportHeight = height
        )
        val pin = view.beginRecordingSession(pinnedGeometry)
        if (pin == null) {
            synchronized(recordingControlLock) {
                recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE
            }
            onComplete(false)
            return
        }
        pinTrackerRequirementsForRecording(pin.effect)
        if (pathMode != CompositionMode.SINGLE_SCENE_GL) {
            pathModeBeforeRecording = pathMode
            setPathMode(CompositionMode.SINGLE_SCENE_GL, previewView, view)
        } else {
            pathModeBeforeRecording = null
        }
        val config = com.example.engine.capture.VideoRecorderPipeline.RecordingConfig(
            outputFile = outputFile,
            width = width,
            height = height,
            enableAudio = enableAudio,
            useHardwareCodec = true
        )
        try {
            recordingInitExecutor.execute {
                val started = try {
                    view.startVideoRecorderOnCurrentThread(config, pin.sessionId)
                } catch (_: Throwable) {
                    view.abortStartingRecordingSession(pin.sessionId)
                    false
                }
                mainHandler.post {
                    if (started && view.recordingPhase == com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.RECORDING) {
                        synchronized(recordingControlLock) {
                            recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.RECORDING
                        }
                        view.onVideoRecordingStarted()
                        onComplete(true)
                    } else {
                        synchronized(recordingControlLock) {
                            recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE
                        }
                        releaseTrackerRequirementsAfterRecording()
                        val restore = pathModeBeforeRecording
                        pathModeBeforeRecording = null
                        if (restore != null && restore != pathMode) {
                            setPathMode(restore, previewView, view)
                        }
                        onComplete(false)
                    }
                }
            }
        } catch (_: Throwable) {
            view.abortStartingRecordingSession(pin.sessionId)
            synchronized(recordingControlLock) {
                recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE
            }
            releaseTrackerRequirementsAfterRecording()
            val restore = pathModeBeforeRecording
            pathModeBeforeRecording = null
            if (restore != null && restore != pathMode) {
                setPathMode(restore, previewView, view)
            }
            onComplete(false)
        }
    }

    /**
     * Stops active GPU + AAC video recording, releases leases/pins, restores tracker requirements,
     * and restores the user's previous `pathMode` if it was temporarily switched to `SINGLE_SCENE_GL`.
     */
    fun stopVideoRecording(
        previewView: PreviewView?,
        glView: com.example.engine.render.XelvicGlSurfaceView?
    ): com.example.engine.capture.VideoRecorderPipeline.RecordingResult? {
        val view = glView ?: return null
        synchronized(recordingControlLock) {
            recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.STOPPING
        }
        return try {
            view.stopVideoRecording()
        } finally {
            val restore = pathModeBeforeRecording
            pathModeBeforeRecording = null
            if (restore != null && restore != pathMode) {
                setPathMode(restore, previewView, view)
            }
            synchronized(recordingControlLock) {
                recordingPhase = com.example.engine.capture.VideoRecorderPipeline.RecordingSessionPhase.IDLE
            }
            releaseTrackerRequirementsAfterRecording()
        }
    }

    @Suppress("DEPRECATION")
    @OptIn(ExperimentalCamera2Interop::class, TransformExperimental::class)
    private fun bindCamera(previewView: PreviewView, reason: CameraBindReason) {
        val provider = cameraProvider ?: return
        cameraBindCount++
        // BUG-09: bind-scoped generation. Everything created by this bind captures the generation
        // and authoritative lens/display rotation; old callbacks are rejected against it.
        val generation = ++bindGeneration
        val isFront = _isFrontCamera.value
        val displayRotation = cameraSession.displayRotationDegrees
        val surfaceRotation = displayRotationToSurfaceRotation(displayRotation)
        cameraSession.beginCameraBind(generation, isFront, displayRotation, reason.name)
        Log.i(
            TAG,
            "Camera bind #$cameraBindCount gen=$generation reason=${reason.name} path=$pathMode " +
                "front=$isFront displayRotation=$displayRotation " +
                "inputAttach=${cameraInputSurface.telemetrySurfaceAttachCount} " +
                "inputDetach=${cameraInputSurface.telemetrySurfaceDetachCount} " +
                "updateTexImage=${cameraInputSurface.telemetryUpdateTexImageCount} " +
                "frames=${cameraInputSurface.frameRing.recordedFrameCount}"
        )
        provider.unbindAll()

        if (boundPreviewView !== previewView) {
            boundPreviewView?.removeOnLayoutChangeListener(previewLayoutListener)
            boundPreviewView = previewView
            previewView.addOnLayoutChangeListener(previewLayoutListener)
        }
        refreshCachedPreviewOutputTransformOnMainThread(previewView)

        val lensFacing = if (isFront) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
        val cameraSelector = CameraSelector.Builder().requireLensFacing(lensFacing).build()

        // Capture ViewPort on the Main thread per README Section 10; never read PreviewView from analysisExecutor.
        // Only attach previewView.viewPort when PreviewView has valid measured dimensions; before layout finishes,
        // leaving ViewPort null keeps ImageAnalysis at full 16:9 so computeManualFillCenterImageToViewTransform
        // and CameraInputSurface.computeSingleOwnerInputMatrix both apply identical FILL_CENTER cropping to viewAspect.
        val mainThreadViewPort = if (previewView.width > 0 && previewView.height > 0) {
            previewView.viewPort
        } else {
            null
        }

        cameraInputSurface.updateOptions(
            cameraInputSurface.options.copy(
                cropCenter = true,
                mirrorH = isFront,
                viewportWidth = cachedPreviewWidth,
                viewportHeight = cachedPreviewHeight
            )
        )

        val builtPreview = Preview.Builder()
            .setTargetAspectRatio(AspectRatio.RATIO_16_9)
            .setTargetRotation(surfaceRotation)
            .build().also {
                previewView.visibility = View.VISIBLE
                if (pathMode == CompositionMode.SINGLE_SCENE_GL) {
                    it.surfaceProvider =
                        cameraInputSurface.createSurfaceProvider(ContextCompat.getMainExecutor(context))
                } else {
                    it.surfaceProvider = previewView.surfaceProvider
                }
            }
        preview = builtPreview

        val builtCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(buildPhotoResolutionSelector())
            .setTargetRotation(surfaceRotation)
            .build()
        imageCapture = builtCapture

        val outputFormat = if (useRgbaOutputFormat) {
            ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888
        } else {
            ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888
        }

        val analysisBuilder = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(outputFormat)
            .setTargetRotation(surfaceRotation)

        if (analysisResolutionMode == AnalysisResolutionMode.SMALL) {
            // Keep the exact same 16:9 aspect ratio as LEGACY & Preview, selecting smallest 16:9 >= 320x180
            analysisBuilder.setResolutionSelector(buildSmall16By9ResolutionSelector())
        } else {
            // LEGACY default: today's exact ImageAnalysis configuration
            analysisBuilder.setTargetAspectRatio(AspectRatio.RATIO_16_9)
        }

        // Attach Camera2Interop capture callback to read LENS_FOCAL_LENGTH and SCALER_CROP_REGION per frame
        try {
            Camera2Interop.Extender(analysisBuilder).setSessionCaptureCallback(
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        // BUG-09: metadata from an old camera bind/lens must never overwrite the
                        // active camera's intrinsics/crop state.
                        if (generation != bindGeneration) return
                        val focalLen = result.get(CaptureResult.LENS_FOCAL_LENGTH)
                        val cropRegion = result.get(CaptureResult.SCALER_CROP_REGION)
                        cameraSession.recordCaptureResultMetadata(
                            focalLengthMm = focalLen,
                            scalerCropRegion = cropRegion,
                            cameraGeneration = generation
                        )
                    }
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "Camera2Interop capture callback unavailable: ${e.message}")
        }

        val builtAnalysis = analysisBuilder.build().also { analysis ->
            analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                var submittedToSession = false
                try {
                    // BUG-09: reject frames from a superseded bind/lens before touching state;
                    // the finally block closes the proxy exactly once.
                    if (generation != bindGeneration) return@setAnalyzer
                    val arrivalNs = FrameClock.elapsedRealtimeNs()
                    val rot = imageProxy.imageInfo.rotationDegrees
                    // Bind-scoped frozen lens state; never read mutable _isFrontCamera here.
                    val frameIsFront = isFront

                    val cropRect = try {
                        imageProxy.cropRect
                    } catch (_: Throwable) {
                        null
                    }
                    val viewW = cachedPreviewWidth.coerceAtLeast(1)
                    val viewH = cachedPreviewHeight.coerceAtLeast(1)
                    // A07: derive oriented crop size and fallback FILL_CENTER transform from the
                    // single shared CameraViewportGeometry descriptor.
                    val analysisGeometry = com.example.engine.capture.CameraViewportGeometry.forAnalysisFrame(
                        bufferWidth = imageProxy.width,
                        bufferHeight = imageProxy.height,
                        cropRect = cropRect,
                        rotationDegrees = rot,
                        viewportWidth = viewW,
                        viewportHeight = viewH,
                        isFrontCamera = frameIsFront
                    )
                    val (orientedCropWFloat, orientedCropHFloat) = analysisGeometry.orientedCropDimensions()
                    val uprightCropW = orientedCropWFloat.toInt().coerceAtLeast(1)
                    val uprightCropH = orientedCropHFloat.toInt().coerceAtLeast(1)

                    val previewOutTransform = cachedPreviewOutputTransform
                    var composedWithCameraX = false
                    if (pathMode == CompositionMode.TRANSPARENT_OVERLAY && previewOutTransform != null && viewW > 0 && viewH > 0) {
                        try {
                            val analysisOutTransform = imageProxyTransformFactory.getOutputTransform(imageProxy)
                            val coordTransform = CoordinateTransform(analysisOutTransform, previewOutTransform)
                            coordTransform.transform(reusableCoordinateMatrix)
                            FacePoseAdapter.composeCameraXNormalizedImageToViewTransform(
                                pixelTransformMatrix = reusableCoordinateMatrix,
                                orientedCropWidth = uprightCropW,
                                orientedCropHeight = uprightCropH,
                                viewWidth = viewW,
                                viewHeight = viewH,
                                outMatrix9 = reusableImageToViewFloats,
                                scratchMatrix = reusableNormalizedMatrix
                            )
                            composedWithCameraX = true
                        } catch (_: Throwable) {
                            composedWithCameraX = false
                        }
                    }

                    if (!composedWithCameraX) {
                        analysisGeometry.computeAnalysisImageToViewTransform(reusableImageToViewFloats)
                    }

                    submittedToSession = true
                    cameraSession.submitAnalysisFrame(
                        imageProxy = imageProxy,
                        timestampNs = arrivalNs,
                        rotationDegrees = rot,
                        isFrontCamera = frameIsFront,
                        imageToViewTransform = reusableImageToViewFloats,
                        arrivalElapsedRealtimeNs = arrivalNs,
                        cameraGeneration = generation
                    )
                } finally {
                    if (!submittedToSession) {
                        try {
                            imageProxy.close()
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
        imageAnalysis = builtAnalysis

        try {
            if (mainThreadViewPort != null) {
                val useCaseGroup = UseCaseGroup.Builder()
                    .setViewPort(mainThreadViewPort)
                    .addUseCase(builtPreview)
                    .addUseCase(builtCapture)
                    .addUseCase(builtAnalysis)
                    .build()
                camera = provider.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    useCaseGroup
                )
            } else {
                camera = provider.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    builtPreview,
                    builtCapture,
                    builtAnalysis
                )
            }
            // Refresh PreviewView.outputTransform after binding
            previewView.post {
                refreshCachedPreviewOutputTransformOnMainThread(previewView)
            }
            cameraSession.recordCameraBound(camera?.cameraInfo)
            faceProvider.setResolutionModeForTelemetry(analysisResolutionMode)
            cameraSession.latencyProbe.analysisFormatLabel =
                if (useRgbaOutputFormat) "RGBA_8888" else "YUV_420_888"
            cameraSession.latencyProbe.resolutionModeLabel = analysisResolutionMode.name
            cameraSession.latencyProbe.conversionModeLabel = conversionMode.name
            cameraSession.latencyProbe.delegateLabel = faceProvider.activeDelegateLabel
            Log.i(
                TAG,
                "Camera bound (front=$isFront, resMode=$analysisResolutionMode, format=${cameraSession.latencyProbe.analysisFormatLabel}, delegate=${cameraSession.latencyProbe.delegateLabel})"
            )
            // Publish the authoritative active-camera configuration (lens + display rotation +
            // bind generation) to composition surfaces so background mirroring never follows a
            // stale FaceState from the previous camera.
            onCameraConfigChanged?.invoke(isFront, displayRotation, generation)
            mainHandler.postDelayed({
                Log.i(
                    TAG,
                    "Camera input after bind reason=${reason.name} " +
                        "attach=${cameraInputSurface.telemetrySurfaceAttachCount} " +
                        "detach=${cameraInputSurface.telemetrySurfaceDetachCount} " +
                        "updateTexImage=${cameraInputSurface.telemetryUpdateTexImageCount} " +
                        "frames=${cameraInputSurface.frameRing.recordedFrameCount}"
                )
            }, 1_000L)
        } catch (e: Exception) {
            Log.e(TAG, "Error binding camera lifecycle: ${e.message}", e)
        }
    }

    /** A08 test seam: allows injecting deterministic JPEG decode failures in headless tests. */
    internal var jpegDecoderForTest: ((ByteArray) -> Bitmap?)? = null

    /**
     * A08: explicit still-photo capture returning [StillPipeline.CaptureOutcome] (`Success`,
     * `NoFaceRetake`, or `Failed`).
     * - Never fabricates a blank bitmap when JPEG decoding fails.
     * - Never uses unreliable `PreviewView.bitmap` fallback when in `SINGLE_SCENE_GL` mode.
     * - Propagates XACA visual-contract fidelity failures so degraded captures are never saved.
     */
    suspend fun capturePhotoOutcome(
        activeEffect: CompiledEffect?,
        previewBitmap: Bitmap? = null,
        glOverlayBitmap: Bitmap? = null,
        targetAspectRatio: Float? = null,
        runtimeSnapshot: com.example.engine.capability.RuntimeExecutionSnapshot? = null,
        runtimeControlState: com.example.engine.runtime.RuntimeControlState? = null
    ): StillPipeline.CaptureOutcome = withContext(photoWorkerDispatcher) {
        // SS-10: default still-capture aspect ratio to the live viewport aspect ratio (falling back
        // to 9:16 only when no viewport dimensions have been published yet) for WYSIWYG parity.
        val resolvedTargetAspectRatio = targetAspectRatio ?: run {
            val opts = cameraInputSurface.options
            if (opts.viewportWidth > 0 && opts.viewportHeight > 0) {
                opts.viewportWidth.toFloat() / opts.viewportHeight.toFloat()
            } else {
                9f / 16f
            }
        }
        // BUG-09: freeze the camera configuration at capture submission. The callback must never
        // read mutable lens/generation state that may have changed while the capture was in flight.
        val captureGeneration = bindGeneration
        val captureIsFront = _isFrontCamera.value
        val capturePathMode = pathMode
        // X5.1: pin the execution-plan/effect snapshot at capture request time, before any delay
        // in CameraX capture or photo-worker processing.
        val pinnedSnapshot = runtimeSnapshot
        val pinnedEffect = pinnedSnapshot?.effect ?: activeEffect
        // X5.4: pin certified runtime-control state at the same capture request boundary.
        val pinnedRuntimeControlState = runtimeControlState
        val capture = imageCapture
        if (capture != null) {
            val capturedOutcome = kotlinx.coroutines.suspendCancellableCoroutine<StillPipeline.CaptureOutcome> { continuation ->
                capture.takePicture(
                    photoWorkerExecutor,
                    object : ImageCapture.OnImageCapturedCallback() {
                        override fun onCaptureSuccess(image: ImageProxy) {
                            try {
                                val outcome = processCapturedImageProxy(
                                    image = image,
                                    captureGeneration = captureGeneration,
                                    captureIsFront = captureIsFront,
                                    pinnedEffect = pinnedEffect,
                                    pinnedSnapshot = pinnedSnapshot,
                                    pinnedRuntimeControlState = pinnedRuntimeControlState,
                                    targetAspectRatio = resolvedTargetAspectRatio
                                )
                                continuation.resume(outcome) {}
                            } catch (e: Exception) {
                                Log.e(TAG, "ImageCapture photo processing error: ${e.message}", e)
                                continuation.resume(
                                    StillPipeline.CaptureOutcome.Failed(
                                        reason = "Photo processing failed: ${e.message}",
                                        code = StillPipeline.FailureCode.RENDER_FAILED,
                                        cause = e
                                    )
                                ) {}
                            } finally {
                                image.close()
                            }
                        }

                        override fun onError(exception: ImageCaptureException) {
                            Log.w(TAG, "ImageCapture.takePicture failed: ${exception.message}")
                            continuation.resume(
                                StillPipeline.CaptureOutcome.Failed(
                                    reason = "Camera capture failed: ${exception.message}",
                                    code = StillPipeline.FailureCode.CAMERA_CAPTURE_FAILED,
                                    cause = exception
                                )
                            ) {}
                        }
                    }
                )
            }
            // Only allow explicit PreviewView fallback on CAMERA_CAPTURE_FAILED in TRANSPARENT_OVERLAY
            // mode. Never mask JPEG_DECODE_FAILED, STALE_CAMERA_GENERATION, or CONTRACT_FIDELITY_VIOLATION,
            // and never read PreviewView.bitmap in SINGLE_SCENE_GL mode.
            if (capturedOutcome !is StillPipeline.CaptureOutcome.Failed ||
                capturedOutcome.code != StillPipeline.FailureCode.CAMERA_CAPTURE_FAILED ||
                capturePathMode == CompositionMode.SINGLE_SCENE_GL ||
                previewBitmap == null
            ) {
                return@withContext capturedOutcome
            }
        }

        if (captureGeneration != bindGeneration) {
            return@withContext StillPipeline.CaptureOutcome.Failed(
                reason = "Camera configuration changed during capture",
                code = StillPipeline.FailureCode.STALE_CAMERA_GENERATION
            )
        }
        if (capturePathMode == CompositionMode.SINGLE_SCENE_GL) {
            return@withContext StillPipeline.CaptureOutcome.Failed(
                reason = "Photo capture unavailable: PreviewView bitmap fallback is disabled in SINGLE_SCENE_GL mode",
                code = StillPipeline.FailureCode.PREVIEW_FALLBACK_UNAVAILABLE
            )
        }
        if (previewBitmap != null) {
            return@withContext try {
                stillPipeline.processStillPhoto(
                    rawCaptureBitmap = previewBitmap,
                    effect = pinnedEffect,
                    isFrontCamera = captureIsFront,
                    rotationDegrees = 0,
                    targetAspectRatio = resolvedTargetAspectRatio,
                    sourceAlreadyMirrored = captureIsFront,
                    previewFaceStateToIgnore = signalPipeline.getLatestState(),
                    governor = governor,
                    runtimeSnapshot = pinnedSnapshot,
                    runtimeControlState = pinnedRuntimeControlState
                ).toCaptureOutcome()
            } catch (e: Exception) {
                Log.e(TAG, "Still fallback photo processing error: ${e.message}", e)
                StillPipeline.CaptureOutcome.Failed(
                    reason = "Fallback photo processing failed: ${e.message}",
                    code = StillPipeline.FailureCode.RENDER_FAILED,
                    cause = e
                )
            }
        }

        StillPipeline.CaptureOutcome.Failed(
            reason = "ImageCapture unavailable and no valid capture source",
            code = StillPipeline.FailureCode.CAMERA_CAPTURE_FAILED
        )
    }

    /**
     * Compatibility wrapper returning [StillPipeline.PhotoResult] for saveable outcomes (`Success`
     * or `NoFaceRetake`), or `null` for any [StillPipeline.CaptureOutcome.Failed].
     */
    suspend fun capturePhoto(
        activeEffect: CompiledEffect?,
        previewBitmap: Bitmap? = null,
        glOverlayBitmap: Bitmap? = null,
        targetAspectRatio: Float? = 9f / 16f,
        runtimeSnapshot: com.example.engine.capability.RuntimeExecutionSnapshot? = null,
        runtimeControlState: com.example.engine.runtime.RuntimeControlState? = null
    ): StillPipeline.PhotoResult? = when (
        val outcome = capturePhotoOutcome(
            activeEffect = activeEffect,
            previewBitmap = previewBitmap,
            glOverlayBitmap = glOverlayBitmap,
            targetAspectRatio = targetAspectRatio,
            runtimeSnapshot = runtimeSnapshot,
            runtimeControlState = runtimeControlState
        )
    ) {
        is StillPipeline.CaptureOutcome.Success -> outcome.result
        is StillPipeline.CaptureOutcome.NoFaceRetake -> outcome.result
        is StillPipeline.CaptureOutcome.Failed -> null
    }

    internal fun processCapturedImageProxy(
        image: ImageProxy,
        captureGeneration: Long = bindGeneration,
        captureIsFront: Boolean = _isFrontCamera.value,
        pinnedEffect: CompiledEffect? = null,
        pinnedSnapshot: com.example.engine.capability.RuntimeExecutionSnapshot? = null,
        pinnedRuntimeControlState: com.example.engine.runtime.RuntimeControlState? = null,
        targetAspectRatio: Float? = 9f / 16f
    ): StillPipeline.CaptureOutcome {
        if (captureGeneration != bindGeneration) {
            return StillPipeline.CaptureOutcome.Failed(
                reason = "Capture rejected: camera bind generation changed",
                code = StillPipeline.FailureCode.STALE_CAMERA_GENERATION
            )
        }
        val decoded = decodeImageProxyWithExif(image)
            ?: return StillPipeline.CaptureOutcome.Failed(
                reason = "Failed to decode captured JPEG image",
                code = StillPipeline.FailureCode.JPEG_DECODE_FAILED
            )
        val rawBitmap = decoded.bitmap
        val proxyCrop = try {
            image.cropRect
        } catch (_: Throwable) {
            null
        }
        // A07: reconcile CameraX cropRect, sensor rotation, decoded JPEG dimensions, and EXIF
        // orientation once so StillPipeline never double-rotates, double-crops, or double-mirrors.
        val stillGeometry = com.example.engine.capture.CameraViewportGeometry.reconcileStillCaptureGeometry(
            decodedWidth = rawBitmap.width,
            decodedHeight = rawBitmap.height,
            proxyWidth = image.width,
            proxyHeight = image.height,
            proxyCropRect = proxyCrop,
            imageInfoRotationDegrees = image.imageInfo.rotationDegrees,
            exifOrientation = decoded.exifOrientation,
            isFrontCamera = captureIsFront,
            sourceAlreadyMirrored = false,
            targetAspectRatio = targetAspectRatio
        )
        val photoResult = stillPipeline.processStillPhoto(
            rawCaptureBitmap = rawBitmap,
            effect = pinnedEffect,
            isFrontCamera = captureIsFront,
            rotationDegrees = stillGeometry.effectiveRotationDegrees,
            targetAspectRatio = stillGeometry.targetAspectRatio,
            sourceAlreadyMirrored = stillGeometry.effectiveSourceAlreadyMirrored,
            previewFaceStateToIgnore = signalPipeline.getLatestState(),
            governor = governor,
            runtimeSnapshot = pinnedSnapshot,
            runtimeControlState = pinnedRuntimeControlState,
            sourceCropRect = stillGeometry.bufferCropRect
        )
        if (rawBitmap !== photoResult.bitmap && !rawBitmap.isRecycled) {
            rawBitmap.recycle()
        }
        val outcome = photoResult.toCaptureOutcome()
        if (outcome is StillPipeline.CaptureOutcome.Failed && !photoResult.bitmap.isRecycled) {
            photoResult.bitmap.recycle()
        }
        return outcome
    }

    private data class DecodedCaptureImage(
        val bitmap: Bitmap,
        val exifOrientation: Int
    )

    private fun decodeImageProxyWithExif(image: ImageProxy): DecodedCaptureImage? {
        val planes = image.planes
        if (planes.isEmpty()) return null
        val buffer = planes[0].buffer
        val remaining = buffer.remaining()
        if (remaining <= 0) return null
        val bytes = ByteArray(remaining)
        buffer.get(bytes)
        val exifOrientation = com.example.engine.capture.CameraViewportGeometry.readJpegExifOrientation(bytes)
        val decoder = jpegDecoderForTest
        val bitmap = if (decoder != null) {
            decoder(bytes)
        } else {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } ?: return null
        if (bitmap.width <= 0 || bitmap.height <= 0 || bitmap.isRecycled) {
            runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
            return null
        }
        return DecodedCaptureImage(bitmap = bitmap, exifOrientation = exifOrientation)
    }

    fun stopFrameDelivery() {
        mainHandler.removeCallbacks(longStopCloseRunnable)
        governor.thermalMonitor.stop()
        cameraSession.onPause()
        try {
            imageAnalysis?.clearAnalyzer()
        } catch (_: Throwable) {
        }
    }

    fun unbindCameraX() {
        boundPreviewView?.removeOnLayoutChangeListener(previewLayoutListener)
        boundPreviewView = null
        try {
            cameraProvider?.unbindAll()
        } catch (_: Throwable) {
        }
    }

    fun closeTracker() {
        cameraSession.stop()
        stillPipeline.release()
    }

    fun shutdownExecutors() {
        analysisExecutor.shutdown()
        photoWorkerExecutor.shutdown()
    }

    val areExecutorsShutdown: Boolean
        get() = analysisExecutor.isShutdown && photoWorkerExecutor.isShutdown

    fun stop() {
        stopFrameDelivery()
        unbindCameraX()
        cameraInputSurface.release()
        closeTracker()
        shutdownExecutors()
    }
}
