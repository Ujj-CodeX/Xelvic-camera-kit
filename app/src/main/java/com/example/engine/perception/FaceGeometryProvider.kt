package com.example.engine.perception

import com.example.engine.capture.AnalysisFrame
import com.example.engine.capture.FrameClock

enum class AnalysisResolutionMode {
    LEGACY,
    SMALL
}

enum class ConversionMode {
    FAST,
    OLD
}

data class ProviderConfig(
    val outputPose: Boolean = true,
    val outputBlendshapes: Boolean = true,
    val outputLandmarks: Boolean = true,
    /**
     * Requested tracked-face count for publishing. Defaults to 1 (the single-face fast path).
     * The MediaPipe landmarker is created with the engine maximum up front because `setNumFaces`
     * is fixed at creation and filter switching must not recreate it; this value controls how many
     * results are published to the signal chain.
     */
    val maxFaces: Int = 1,
    val useGpu: Boolean = false,
    val requestedBlendshapes: Set<String> = emptySet(),
    val analysisLongEdgePx: Int = 320,
    /**
     * Enables dense optical-flow measurement over the face ROI (F2).
     *
     * Defaults to `false` so a provider that is not explicitly opted in is bit-for-bit the
     * pre-F2 behaviour, including its zero-steady-state-allocation contract. `CameraSession`
     * turns it on whenever an effect is active, because the flow-derived motion signal is what
     * drives the pose filters' adaptive cutoff.
     */
    val computeDenseFlow: Boolean = false
)

interface FaceGeometryProvider {
    val modelSha256: String
    val activeDelegateLabel: String
        get() = "CPU"
    val statusMessage: String
        get() = ""
    val hasInitError: Boolean
        get() = false
    val isPaused: Boolean
        get() = false
    val lastSwapMs: Float
        get() = 0f
    val skipConversionIfPendingFresh: Boolean
        get() = false
    val framesSkippedBeforeConversionCount: Int
        get() = 0

    /** WS-6: frames held back by the provider's own cadence gate. */
    val providerCadenceDeferredCount: Int
        get() = 0

    /** WS-6: frames dropped because a pending frame was replaced. */
    val framesDroppedCount: Int
        get() = 0

    /** WS-6: whether an inference is currently in flight (single-in-flight gate). */
    val inferenceInFlight: Boolean
        get() = false
    val conversionMode: ConversionMode
        get() = ConversionMode.FAST

    fun start(config: ProviderConfig)
    fun stop()
    fun submit(frame: AnalysisFrame)
    fun setListener(listener: (FaceGeometrySnapshot) -> Unit)

    /**
     * Batch delivery for shared-effect multi-face. The default adapter preserves every existing
     * single-face provider. A provider that returns several faces should override this so all
     * faces of one analysis frame are delivered together (one inference frame, one timestamp).
     */
    fun setBatchListener(listener: (List<FaceGeometrySnapshot>) -> Unit) {
        setListener { snapshot -> listener(listOf(snapshot)) }
    }
    fun setPaused(paused: Boolean) {}
    fun updateConfig(config: ProviderConfig) {}
    fun updateAnalysisSize(longEdgePx: Int) {}
    fun updateTargetCadenceHz(cadenceHz: Int) {}
    fun switchDelegate(useGpu: Boolean) {}
    fun setBlendshapesEnabled(enabled: Boolean) {}
    fun setUseLowThreadPriority(lowPriority: Boolean) {}
    fun setSkipConversionIfPendingFresh(enabled: Boolean) {}
    fun setConversionMode(mode: ConversionMode) {}
    fun setResolutionModeForTelemetry(mode: AnalysisResolutionMode) {}

    /**
     * Runs fresh, synchronous still-image face inference on a background worker (README Section 16).
     * Never returns cached preview pose.
     */
    fun detectStillImage(
        bitmap: android.graphics.Bitmap,
        rotationDegrees: Int = 0,
        isFrontCamera: Boolean = true,
        timestampNs: Long = FrameClock.elapsedRealtimeNs()
    ): FaceGeometrySnapshot {
        return FaceGeometrySnapshot(
            timestampNs = timestampNs,
            imageWidth = bitmap.width,
            imageHeight = bitmap.height,
            rotationDegrees = rotationDegrees,
            isFrontCamera = isFrontCamera,
            isTracking = false,
            landmarks = null,
            rawPoseMatrix = null,
            blendshapes = emptyMap(),
            modelSha256 = modelSha256
        )
    }

    /**
     * Category 10 W1: multi-face still inference for shared-effect photo parity.
     *
     * The default adapter preserves every existing single-face provider and test fake: it calls
     * [detectStillImage] exactly once and returns that result as a one-element list. A provider
     * that can return several faces should override this so all still faces come from one
     * inference, in detection order, with unique `faceIndex` values.
     */
    fun detectStillImageFaces(
        bitmap: android.graphics.Bitmap,
        rotationDegrees: Int = 0,
        isFrontCamera: Boolean = true,
        timestampNs: Long = FrameClock.elapsedRealtimeNs()
    ): List<FaceGeometrySnapshot> = listOf(
        detectStillImage(bitmap, rotationDegrees, isFrontCamera, timestampNs)
    )
}

object ProviderRegistry {
    private val providers = HashMap<String, FaceGeometryProvider>()
    private val capabilities = hashSetOf("provider.face.mediapipe@1")

    fun register(name: String, provider: FaceGeometryProvider) {
        providers[name] = provider
        capabilities.add("provider.face.$name@1")
    }

    fun get(name: String): FaceGeometryProvider? = providers[name]

    fun getRegisteredCapabilities(): Set<String> = capabilities
}
