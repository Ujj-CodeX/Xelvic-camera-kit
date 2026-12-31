package com.example.engine.photo

import android.graphics.Bitmap
import android.graphics.Matrix as AndroidMatrix
import android.media.ExifInterface
import android.opengl.EGL14
import android.opengl.EGLContext
import android.os.Debug
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.capture.CameraViewportGeometry
import com.example.engine.capture.NormalizedCropRect
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.perception.FaceGeometryProvider
import com.example.engine.runtime.RuntimeControlState
import com.example.engine.runtime.RuntimeVisualConfig
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.perception.MultiFaceSupport
import com.example.engine.scene.AnchorResolver
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.FaceRenderInstance
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState
import com.example.engine.signal.PoseDecomposer
import com.example.engine.signal.ProjectionParams
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * StillPipeline (README Section 5.14, Section 14, Section 16 & Section 21 Step 9):
 *
 * Implements the authoritative still-photograph capture and rendering pipeline:
 * 1. Captures photographs with CameraX `ImageCapture`.
 * 2. Runs fresh still-image face inference on a background worker (`FaceGeometryProvider.detectStillImage`).
 *    Preview pose is NEVER used as authoritative photo geometry.
 * 3. Permits downsampling for still inference while preserving the exact `DownsampleTransform`
 *    back to full-resolution cropped photograph coordinates.
 * 4. Evaluates the active `CompiledEffect` against the fresh photo geometry using the manifest's
 *    `photo` policy (`clips: settle`, `triggers: disarmed`, `timeSec` as declared).
 * 5. Renders offscreen via `OffscreenRenderer` using an explicitly owned EGL context (with defined
 *    and tested EGL context sharing) and a documented deterministic CPU fallback.
 * 6. Enforces the exact no-face policy: saves the photograph without the effect, notifies the user,
 *    and exposes one-tap retake (`canOneTapRetake = true`). Never leaves the capture result undefined.
 * 7. Deliberately matches crop, aspect ratio, rotation, and single-stage front-camera mirroring while
 *    bounding bitmap and texture memory.
 */
class StillPipeline(
    private val faceProvider: FaceGeometryProvider? = null,
    val offscreenRenderer: OffscreenRenderer = OffscreenRenderer(),
    val maxOutputLongEdgePx: Int = DEFAULT_MAX_OUTPUT_LONG_EDGE_PX,
    val maxInferenceLongEdgePx: Int = DEFAULT_MAX_INFERENCE_LONG_EDGE_PX,
    val maxMemoryBudgetBytes: Long = DEFAULT_MEMORY_BUDGET_BYTES
) {

    companion object {
        const val DEFAULT_MAX_OUTPUT_LONG_EDGE_PX = 2560
        const val DEFAULT_MAX_INFERENCE_LONG_EDGE_PX = 1024
        const val DEFAULT_MEMORY_BUDGET_BYTES = 96L * 1024L * 1024L // 96 MB bounded photo working set
        const val NO_FACE_USER_MESSAGE =
            "No face detected in photo. Saved without filter — tap Retake to try again."
    }

    /**
     * Preserves the exact bidirectional coordinate transform between raw capture, oriented/cropped
     * full-resolution photo coordinates, and downsampled still-inference coordinates (README Section 16).
     */
    data class DownsampleTransform(
        val rawCaptureWidth: Int,
        val rawCaptureHeight: Int,
        val rotationDegrees: Int,
        val orientedWidth: Int,
        val orientedHeight: Int,
        val cropLeftPx: Int,
        val cropTopPx: Int,
        val fullWidth: Int,
        val fullHeight: Int,
        val inferenceWidth: Int,
        val inferenceHeight: Int,
        val scaleToFullX: Float,
        val scaleToFullY: Float,
        val isFrontCameraMirrored: Boolean
    ) {
        fun inferencePxToFullPxX(infX: Float): Float = infX * scaleToFullX
        fun inferencePxToFullPxY(infY: Float): Float = infY * scaleToFullY

        fun fullPxToInferencePxX(fullX: Float): Float =
            if (scaleToFullX > 0f) fullX / scaleToFullX else fullX

        fun fullPxToInferencePxY(fullY: Float): Float =
            if (scaleToFullY > 0f) fullY / scaleToFullY else fullY

        /**
         * Maps normalized landmark X (`0..1` in unmirrored upright sensor space) to full-resolution
         * output photo pixel X, respecting the single-stage front-camera mirror.
         */
        fun normalizedToFullPxX(u: Float, applyFrontMirror: Boolean = isFrontCameraMirrored): Float {
            val mirroredU = if (applyFrontMirror) (1.0f - u) else u
            return mirroredU * fullWidth.toFloat()
        }

        fun normalizedToFullPxY(v: Float): Float = v * fullHeight.toFloat()

        /**
         * Maps a point in full-resolution cropped photo coordinates back to the oriented pre-crop
         * capture image coordinates.
         */
        fun fullPxToOrientedCapturePxX(fullX: Float): Float = fullX + cropLeftPx.toFloat()
        fun fullPxToOrientedCapturePxY(fullY: Float): Float = fullY + cropTopPx.toFloat()

        fun verifyRoundTripConsistency(tolerancePx: Float = 0.5f): Boolean {
            val sampleInfX = inferenceWidth * 0.37f
            val sampleInfY = inferenceHeight * 0.61f
            val fullX = inferencePxToFullPxX(sampleInfX)
            val fullY = inferencePxToFullPxY(sampleInfY)
            val backInfX = fullPxToInferencePxX(fullX)
            val backInfY = fullPxToInferencePxY(fullY)
            return abs(backInfX - sampleInfX) <= tolerancePx && abs(backInfY - sampleInfY) <= tolerancePx
        }
    }

    /**
     * Memory telemetry captured across a still photo operation (README Section 16 point 6).
     */
    data class MemoryTelemetry(
        val javaHeapUsedBeforeBytes: Long,
        val javaHeapUsedPeakBytes: Long,
        val javaHeapUsedAfterBytes: Long,
        val nativeHeapAllocatedBytes: Long,
        val outputBitmapBytes: Long,
        val inferenceBitmapBytes: Long,
        val transientOverlayBytes: Long,
        val maxMemoryBudgetBytes: Long,
        val withinMemoryBudget: Boolean
    ) {
        val peakDeltaBytes: Long
            get() = max(0L, javaHeapUsedPeakBytes - javaHeapUsedBeforeBytes) +
                    outputBitmapBytes + inferenceBitmapBytes + transientOverlayBytes
    }

    /** A08: explicit failure classification for still photo capture and rendering. */
    enum class FailureCode {
        JPEG_DECODE_FAILED,
        CAMERA_CAPTURE_FAILED,
        STALE_CAMERA_GENERATION,
        PREVIEW_FALLBACK_UNAVAILABLE,
        INVALID_EXECUTION_PLAN,
        CONTRACT_FIDELITY_VIOLATION,
        RENDER_FAILED
    }

    /**
     * A08: explicit capture outcome separating valid captures, intentional no-face retake
     * outcomes, and hard failures that must NEVER be silently saved.
     */
    sealed class CaptureOutcome {
        data class Success(val result: PhotoResult) : CaptureOutcome()
        data class NoFaceRetake(
            val result: PhotoResult,
            val reason: String,
            val message: String
        ) : CaptureOutcome()
        data class Failed(
            val reason: String,
            val code: FailureCode,
            val cause: Throwable? = null
        ) : CaptureOutcome()
    }

    /**
     * Authoritative result of a still photograph capture and evaluation.
     */
    data class PhotoResult(
        val bitmap: Bitmap,
        val faceDetected: Boolean,
        val effectApplied: Boolean,
        val freshFaceState: FaceState,
        val downsampleTransform: DownsampleTransform,
        val backendUsed: OffscreenRenderer.RenderBackend,
        val renderedNodeCount: Int,
        val settledPhotoReport: BehaviorRunner.PhotoEvaluationReport?,
        val sharingReport: OffscreenRenderer.SharingReport,
        val usedFreshInference: Boolean,
        val ignoredPreviewPose: Boolean,
        val noFaceReason: String? = null,
        val userNotificationMessage: String? = null,
        val canOneTapRetake: Boolean = false,
        val memoryTelemetry: MemoryTelemetry,
        /** Category 10 W1: authoritative states for faces after the primary (capped at 2 total). */
        val additionalFaceStates: List<FaceState> = emptyList(),
        /** Category 10 W1: settled photo reports for the additional faces, in the same order. */
        val additionalSettledPhotoReports: List<BehaviorRunner.PhotoEvaluationReport> = emptyList(),
        /**
         * Category 10 W4 (P-W4.3): true when the photo backend could not apply facial texture
         * transfer (CPU fallback renders the authored texture only; transfer is GL/EGL-only).
         */
        val facialTransferUnavailable: Boolean = false,
        /** X5.1: execution-plan snapshot pinned at capture request time (null for legacy). */
        val planId: String? = null,
        val contractHash: String? = null,
        val variantId: String? = null,
        val activationGeneration: Long = 0L,
        /** A08: non-null when capture/contract validation failed and the output must NOT be saved. */
        val captureFailureReason: String? = null,
        val captureFailureCode: FailureCode? = null
    ) {
        val isSaveable: Boolean get() = captureFailureReason == null

        fun toCaptureOutcome(): CaptureOutcome = when {
            captureFailureReason != null -> CaptureOutcome.Failed(
                reason = captureFailureReason,
                code = captureFailureCode ?: FailureCode.RENDER_FAILED
            )
            canOneTapRetake && noFaceReason == "NO_FACE_DETECTED" -> CaptureOutcome.NoFaceRetake(
                result = this,
                reason = noFaceReason,
                message = userNotificationMessage ?: NO_FACE_USER_MESSAGE
            )
            else -> CaptureOutcome.Success(this)
        }
    }

    /**
     * BUG-06: the photo runtime is isolated from live preview. Each capture gets its own
     * [SceneEvaluator] and [AnchorResolver] instance (same immutable anchor table, own mutable
     * scratch/telemetry), so a still evaluated on the photo worker cannot race the preview
     * evaluator or disturb its anchor resolver scratch state.
     */
    private fun createPhotoEvaluator(effect: CompiledEffect): SceneEvaluator =
        SceneEvaluator(anchorResolverOverride = AnchorResolver(effect.anchorResolver.customAnchors))

    /**
     * Processes a captured still photograph end-to-end on a background worker thread:
     * 1. Orients by `rotationDegrees`, bounds long edge to `maxOutputLongEdgePx`, center-crops to
     *    `targetAspectRatio` (`PreviewView.ScaleType.FILL_CENTER`), and applies front-camera mirroring
     *    in exactly one stage.
     * 2. Creates a downsampled unmirrored inference bitmap (`maxInferenceLongEdgePx`) and records the
     *    exact `DownsampleTransform` back to full-resolution coordinates.
     * 3. Runs fresh still-image face inference (`detectStillImage` or `stillInferenceOverride`).
     *    Never uses `previewFaceStateToIgnore` as authoritative photo geometry.
     * 4. Applies the no-face policy if no face is tracked, or evaluates the active `CompiledEffect`
     *    with its `photo` policy (`clips: settle`, `triggers: disarmed`, `timeSec`) and renders via
     *    `OffscreenRenderer`.
     */
    @Synchronized
    fun processStillPhoto(
        rawCaptureBitmap: Bitmap,
        effect: CompiledEffect?,
        isFrontCamera: Boolean = true,
        rotationDegrees: Int = 0,
        targetAspectRatio: Float? = null,
        sourceAlreadyMirrored: Boolean = false,
        sharedEglContext: EGLContext? = null,
        forceCpuFallback: Boolean = false,
        previewFaceStateToIgnore: FaceState? = null,
        stillInferenceOverride: ((Bitmap, Int, Boolean, Long) -> FaceGeometrySnapshot)? = null,
        governor: PerformanceGovernor? = null,
        stillInferenceOverrideMulti: ((Bitmap, Int, Boolean, Long) -> List<FaceGeometrySnapshot>)? = null,
        runtimeSnapshot: RuntimeExecutionSnapshot? = null,
        /** X5.4: certified runtime-control state pinned at the capture request for this plan. */
        runtimeControlState: RuntimeControlState? = null,
        /**
         * A07: optional normalized CameraX/buffer crop rect in raw capture coordinates, applied
         * ONCE before rotation and FILL_CENTER viewport fitting (matching preview & analysis).
         */
        sourceCropRect: NormalizedCropRect? = null,
        /**
         * A07: optional EXIF orientation tag when callers pass raw JPEG bitmaps directly without
         * pre-reconciling via [CameraViewportGeometry.reconcileStillCaptureGeometry].
         */
        exifOrientation: Int = ExifInterface.ORIENTATION_UNDEFINED
    ): PhotoResult {
        val runtime = Runtime.getRuntime()
        val heapBefore = runtime.totalMemory() - runtime.freeMemory()
        var heapPeak = heapBefore
        // X5.1: pin the immutable plan identity supplied by the capture request; never re-resolve
        // the repository/active plan on the delayed photo worker.
        val pinnedSnapshot = runtimeSnapshot
        val pinnedPlanId = pinnedSnapshot?.planId
        val pinnedContractHash = pinnedSnapshot?.contractHash
        val pinnedVariantId = pinnedSnapshot?.variantId
        val pinnedActivationGeneration = pinnedSnapshot?.activationGeneration ?: 0L

        fun sampleHeapPeak() {
            val current = runtime.totalMemory() - runtime.freeMemory()
            if (current > heapPeak) heapPeak = current
        }

        val rawW = rawCaptureBitmap.width.coerceAtLeast(1)
        val rawH = rawCaptureBitmap.height.coerceAtLeast(1)
        val reconciled = CameraViewportGeometry.reconcileStillCaptureGeometry(
            decodedWidth = rawW,
            decodedHeight = rawH,
            proxyWidth = rawW,
            proxyHeight = rawH,
            proxyCropRect = sourceCropRect?.takeIf { !it.isFullFrame }?.toPixelRect(rawW, rawH),
            imageInfoRotationDegrees = rotationDegrees,
            exifOrientation = exifOrientation,
            isFrontCamera = isFrontCamera,
            sourceAlreadyMirrored = sourceAlreadyMirrored,
            targetAspectRatio = targetAspectRatio
        )
        val normalizedRotation = reconciled.effectiveRotationDegrees
        val effectiveSourceAlreadyMirrored = reconciled.effectiveSourceAlreadyMirrored

        // Step 0 (A07): apply reconciled raw-buffer CameraX cropRect ONCE before rotation,
        // matching MediaPipeFaceGeometryProvider and CameraInputSurface.
        val preCroppedBmp = if (!reconciled.bufferCropRect.isFullFrame) {
            val px = reconciled.bufferCropRect.toPixelRect(rawW, rawH)
            cropBitmapRegion(rawCaptureBitmap, px.left, px.top, px.width(), px.height())
        } else {
            rawCaptureBitmap
        }
        sampleHeapPeak()

        // Step 1: Rotate upright and bound long edge to maxOutputLongEdgePx (without mirroring yet,
        // so still inference receives unmirrored sensor orientation matching ImageAnalysis)
        val uprightUnmirroredBmp = prepareUprightUnmirroredBitmap(
            source = preCroppedBmp,
            rotationDegrees = normalizedRotation,
            sourceAlreadyMirrored = effectiveSourceAlreadyMirrored,
            isFrontCamera = isFrontCamera
        )
        if (preCroppedBmp !== rawCaptureBitmap && preCroppedBmp !== uprightUnmirroredBmp && !preCroppedBmp.isRecycled) {
            preCroppedBmp.recycle()
        }
        sampleHeapPeak()

        val orientedW = uprightUnmirroredBmp.width
        val orientedH = uprightUnmirroredBmp.height

        // Step 2: Center-crop upright unmirrored bitmap to targetAspectRatio (matching PreviewView FILL_CENTER)
        val cropOutcome = centerCropWithOffsets(uprightUnmirroredBmp, targetAspectRatio)
        if (cropOutcome.bitmap !== uprightUnmirroredBmp && uprightUnmirroredBmp !== rawCaptureBitmap) {
            uprightUnmirroredBmp.recycle()
        }
        val croppedUnmirroredBmp = cropOutcome.bitmap
        val fullW = croppedUnmirroredBmp.width
        val fullH = croppedUnmirroredBmp.height
        sampleHeapPeak()

        val captureTimestampNs = System.nanoTime()

        // XACA A01/A03 (SS-P3): validate and bind any pinned xfilter/4 ExecutionPlan BEFORE
        // deciding whether still face inference is required, so tracking requirements come from
        // the actual bound ExecutionPlan (SS-P1) and unbound xfilter/4 always fails closed.
        val pinnedPlan = pinnedSnapshot?.executionPlan
        val pinnedXacaPlan = pinnedPlan != null
        val emptyPhotoStateForFailure = FaceState.EMPTY.copy(
            timestampNs = captureTimestampNs,
            imageWidth = fullW,
            imageHeight = fullH,
            isFrontCamera = isFrontCamera
        )
        val noInferDownsampleTransform = DownsampleTransform(
            rawCaptureWidth = rawW,
            rawCaptureHeight = rawH,
            rotationDegrees = normalizedRotation,
            orientedWidth = orientedW,
            orientedHeight = orientedH,
            cropLeftPx = cropOutcome.cropLeftPx,
            cropTopPx = cropOutcome.cropTopPx,
            fullWidth = fullW,
            fullHeight = fullH,
            inferenceWidth = fullW,
            inferenceHeight = fullH,
            scaleToFullX = 1f,
            scaleToFullY = 1f,
            isFrontCameraMirrored = isFrontCamera
        )

        // Step 4 (base photo): Produce the final oriented & cropped base photograph (mirrored once for front camera)
        val basePhotoBmp = if (isFrontCamera) {
            mirrorBitmapHorizontally(croppedUnmirroredBmp)
        } else {
            if (croppedUnmirroredBmp === rawCaptureBitmap || !croppedUnmirroredBmp.isMutable) {
                cloneBitmapSafe(croppedUnmirroredBmp)
            } else {
                croppedUnmirroredBmp
            }
        }
        sampleHeapPeak()

        if (effect != null && effect.visualContract != null && pinnedPlan == null) {
            if (croppedUnmirroredBmp !== basePhotoBmp && croppedUnmirroredBmp !== rawCaptureBitmap && !croppedUnmirroredBmp.isRecycled) {
                croppedUnmirroredBmp.recycle()
            }
            val reason = "XACA still photo rejected: xfilter/4 package '${effect.packageId}' has no pinned ExecutionPlan"
            android.util.Log.w("StillPipeline", reason)
            val heapAfter = runtime.totalMemory() - runtime.freeMemory()
            val outBytes = basePhotoBmp.allocationByteCount.toLong()
            return PhotoResult(
                bitmap = basePhotoBmp,
                faceDetected = false,
                effectApplied = false,
                freshFaceState = emptyPhotoStateForFailure,
                downsampleTransform = noInferDownsampleTransform,
                backendUsed = OffscreenRenderer.RenderBackend.CPU_FALLBACK,
                renderedNodeCount = 0,
                settledPhotoReport = null,
                sharingReport = offscreenRenderer.getSharingReport(),
                usedFreshInference = false,
                ignoredPreviewPose = true,
                noFaceReason = null,
                userNotificationMessage = null,
                canOneTapRetake = false,
                memoryTelemetry = buildMemoryTelemetry(
                    heapBefore = heapBefore,
                    heapPeak = max(heapPeak, heapAfter),
                    heapAfter = heapAfter,
                    outputBitmapBytes = outBytes,
                    inferenceBitmapBytes = 0L,
                    transientOverlayBytes = 0L
                ),
                planId = pinnedPlanId,
                contractHash = pinnedContractHash,
                variantId = pinnedVariantId,
                activationGeneration = pinnedActivationGeneration,
                captureFailureReason = reason,
                captureFailureCode = FailureCode.INVALID_EXECUTION_PLAN
            )
        }

        val boundPhotoBaseEffect: CompiledEffect? = if (effect != null && pinnedPlan != null && effect.visualContract != null) {
            when (val bound = com.example.engine.capability.ExecutionPlanBinder.bind(pinnedPlan, effect)) {
                is com.example.engine.capability.ExecutionPlanBindingResult.Bound -> bound.effect
                is com.example.engine.capability.ExecutionPlanBindingResult.Invalid -> {
                    if (croppedUnmirroredBmp !== basePhotoBmp && croppedUnmirroredBmp !== rawCaptureBitmap && !croppedUnmirroredBmp.isRecycled) {
                        croppedUnmirroredBmp.recycle()
                    }
                    val reason = "Invalid execution plan '${pinnedPlan.planId}': ${bound.reason}"
                    android.util.Log.w("StillPipeline", "Still photo rejected: $reason")
                    val heapAfter = runtime.totalMemory() - runtime.freeMemory()
                    val outBytes = basePhotoBmp.allocationByteCount.toLong()
                    return PhotoResult(
                        bitmap = basePhotoBmp,
                        faceDetected = false,
                        effectApplied = false,
                        freshFaceState = emptyPhotoStateForFailure,
                        downsampleTransform = noInferDownsampleTransform,
                        backendUsed = OffscreenRenderer.RenderBackend.CPU_FALLBACK,
                        renderedNodeCount = 0,
                        settledPhotoReport = null,
                        sharingReport = offscreenRenderer.getSharingReport(),
                        usedFreshInference = false,
                        ignoredPreviewPose = true,
                        noFaceReason = null,
                        userNotificationMessage = null,
                        canOneTapRetake = false,
                        memoryTelemetry = buildMemoryTelemetry(
                            heapBefore = heapBefore,
                            heapPeak = max(heapPeak, heapAfter),
                            heapAfter = heapAfter,
                            outputBitmapBytes = outBytes,
                            inferenceBitmapBytes = 0L,
                            transientOverlayBytes = 0L
                        ),
                        planId = pinnedPlanId,
                        contractHash = pinnedContractHash,
                        variantId = pinnedVariantId,
                        activationGeneration = pinnedActivationGeneration,
                        captureFailureReason = reason,
                        captureFailureCode = FailureCode.INVALID_EXECUTION_PLAN
                    )
                }
            }
        } else {
            effect
        }

        val effectiveConfig = if (pinnedPlan != null) {
            val controlState = runtimeControlState ?: governor?.runtimeControlStateFor(pinnedPlan)
            RuntimeVisualConfig.fromExecutionPlan(pinnedPlan, controlState)
        } else {
            RuntimeVisualConfig.AUTHORED_DEFAULT
        }

        // SS-P3 (SS-06): Face-independent fast path — when the bound ExecutionPlan requires no
        // face tracking, skip downsampled inference bitmap creation and MediaPipe inference entirely.
        if (boundPhotoBaseEffect != null && !boundPhotoBaseEffect.requiresFaceTracking) {
            if (croppedUnmirroredBmp !== basePhotoBmp && croppedUnmirroredBmp !== rawCaptureBitmap && !croppedUnmirroredBmp.isRecycled) {
                croppedUnmirroredBmp.recycle()
            }
            val runtimeEffect = boundPhotoBaseEffect.newRuntimeInstance()
            val evaluator = createPhotoEvaluator(runtimeEffect)
            val settledReport = evaluateCompiledEffectForPhoto(
                effect = runtimeEffect,
                freshFaceState = emptyPhotoStateForFailure,
                evaluator = evaluator,
                governor = governor,
                visualConfig = effectiveConfig
            )
            val renderOutput = offscreenRenderer.renderToPhoto(
                baseBitmap = basePhotoBmp,
                effect = runtimeEffect,
                faceState = emptyPhotoStateForFailure,
                evaluator = evaluator,
                sharedContext = sharedEglContext,
                forceCpuFallback = forceCpuFallback,
                tierMaxTexSize = effectiveConfig.textureMaxSize,
                visualConfig = effectiveConfig,
                additionalInstances = emptyList()
            )
            sampleHeapPeak()
            if (renderOutput.bitmap !== basePhotoBmp && basePhotoBmp !== rawCaptureBitmap && !basePhotoBmp.isRecycled) {
                basePhotoBmp.recycle()
            }
            val contractViolationReason: String? = if (pinnedXacaPlan &&
                boundPhotoBaseEffect.visualContract != null &&
                renderOutput.backendUsed == OffscreenRenderer.RenderBackend.CPU_FALLBACK
            ) {
                validateXacaCpuFallbackFidelity(
                    effect = runtimeEffect,
                    evaluator = evaluator,
                    renderOutput = renderOutput,
                    renderedNodeIds = offscreenRenderer.lastRenderedNodeIds.toSet(),
                    missingAssetNodeIds = offscreenRenderer.lastMissingAssetNodeIds.toSet()
                )
            } else {
                null
            }
            val heapAfter = runtime.totalMemory() - runtime.freeMemory()
            val outBytes = renderOutput.bitmap.allocationByteCount.toLong()
            return PhotoResult(
                bitmap = renderOutput.bitmap,
                faceDetected = false,
                effectApplied = contractViolationReason == null && renderOutput.renderedNodeCount > 0,
                freshFaceState = emptyPhotoStateForFailure,
                downsampleTransform = noInferDownsampleTransform,
                backendUsed = renderOutput.backendUsed,
                renderedNodeCount = renderOutput.renderedNodeCount,
                settledPhotoReport = settledReport,
                sharingReport = renderOutput.sharingReport,
                usedFreshInference = false,
                ignoredPreviewPose = true,
                noFaceReason = null,
                userNotificationMessage = null,
                canOneTapRetake = false,
                memoryTelemetry = buildMemoryTelemetry(
                    heapBefore = heapBefore,
                    heapPeak = max(heapPeak, heapAfter),
                    heapAfter = heapAfter,
                    outputBitmapBytes = outBytes,
                    inferenceBitmapBytes = 0L,
                    transientOverlayBytes = renderOutput.allocatedOverlayBytes
                ),
                facialTransferUnavailable = renderOutput.facialTransferUnavailable,
                planId = pinnedPlanId,
                contractHash = pinnedContractHash,
                variantId = pinnedVariantId,
                activationGeneration = pinnedActivationGeneration,
                captureFailureReason = contractViolationReason,
                captureFailureCode = if (contractViolationReason != null) FailureCode.CONTRACT_FIDELITY_VIOLATION else null
            )
        }

        // Step 3: Build downsampled inference bitmap + exact DownsampleTransform back to full resolution
        val infScale = computeDownsampleFactor(fullW, fullH, maxInferenceLongEdgePx)
        val infW = (fullW * infScale).roundToInt().coerceAtLeast(1)
        val infH = (fullH * infScale).roundToInt().coerceAtLeast(1)
        val inferenceBmp = if (infW == fullW && infH == fullH) {
            croppedUnmirroredBmp
        } else {
            Bitmap.createScaledBitmap(croppedUnmirroredBmp, infW, infH, true)
        }
        val inferenceBytes = if (inferenceBmp !== croppedUnmirroredBmp) {
            inferenceBmp.allocationByteCount.toLong()
        } else {
            0L
        }
        sampleHeapPeak()

        val downsampleTransform = DownsampleTransform(
            rawCaptureWidth = rawW,
            rawCaptureHeight = rawH,
            rotationDegrees = normalizedRotation,
            orientedWidth = orientedW,
            orientedHeight = orientedH,
            cropLeftPx = cropOutcome.cropLeftPx,
            cropTopPx = cropOutcome.cropTopPx,
            fullWidth = fullW,
            fullHeight = fullH,
            inferenceWidth = infW,
            inferenceHeight = infH,
            scaleToFullX = fullW.toFloat() / infW.toFloat(),
            scaleToFullY = fullH.toFloat() / infH.toFloat(),
            isFrontCameraMirrored = isFrontCamera
        )

        // Step 5: Run FRESH still-image face inference on the downsampled upright unmirrored bitmap.
        // Preview pose (`previewFaceStateToIgnore`) is strictly ignored as non-authoritative.
        val freshSnapshots: List<FaceGeometrySnapshot> = when {
            stillInferenceOverrideMulti != null -> {
                stillInferenceOverrideMulti.invoke(inferenceBmp, 0, isFrontCamera, captureTimestampNs)
            }
            stillInferenceOverride != null -> {
                listOf(stillInferenceOverride.invoke(inferenceBmp, 0, isFrontCamera, captureTimestampNs))
            }
            faceProvider != null -> {
                faceProvider.detectStillImageFaces(
                    bitmap = inferenceBmp,
                    rotationDegrees = 0,
                    isFrontCamera = isFrontCamera,
                    timestampNs = captureTimestampNs
                )
            }
            else -> {
                listOf(
                    FaceGeometrySnapshot.noFace(
                        timestampNs = captureTimestampNs,
                        imageWidth = infW,
                        imageHeight = infH,
                        isFrontCamera = isFrontCamera
                    )
                )
            }
        }

        // Recycle intermediate inference & unmirrored bitmaps immediately to bound peak memory
        if (inferenceBmp !== croppedUnmirroredBmp && inferenceBmp !== rawCaptureBitmap && !inferenceBmp.isRecycled) {
            inferenceBmp.recycle()
        }
        if (croppedUnmirroredBmp !== basePhotoBmp && croppedUnmirroredBmp !== rawCaptureBitmap && !croppedUnmirroredBmp.isRecycled) {
            croppedUnmirroredBmp.recycle()
        }

        // Category 10 W1: validate in detection order, drop invalid poses, cap at the engine face
        // limit, then assign compact unique indices 0..n-1 (never reuse a dropped detection index).
        val validSnapshots = freshSnapshots
            .asSequence()
            .filter { isValidStillSnapshot(it) }
            .take(MultiFaceSupport.MAX_SUPPORTED_FACES)
            .toList()
        val hasValidPose = validSnapshots.isNotEmpty()

        // Step 6: No-Face Policy (README Section 16 point 5 + SS-P3 opt-in renderFaceIndependent)
        if (!hasValidPose || boundPhotoBaseEffect == null) {
            val emptyPhotoState = emptyPhotoStateForFailure
            if (boundPhotoBaseEffect != null &&
                boundPhotoBaseEffect.photoPolicy.noFacePolicy ==
                com.example.engine.scene.ScreenSpaceManifestContract.NO_FACE_POLICY_RENDER_FACE_INDEPENDENT &&
                boundPhotoBaseEffect.effectiveHasFaceIndependentNodes()
            ) {
                val runtimeEffect = boundPhotoBaseEffect.newRuntimeInstance()
                val evaluator = createPhotoEvaluator(runtimeEffect)
                val settledReport = evaluateCompiledEffectForPhoto(
                    effect = runtimeEffect,
                    freshFaceState = emptyPhotoState,
                    evaluator = evaluator,
                    governor = governor,
                    visualConfig = effectiveConfig
                )
                val renderOutput = offscreenRenderer.renderToPhoto(
                    baseBitmap = basePhotoBmp,
                    effect = runtimeEffect,
                    faceState = emptyPhotoState,
                    evaluator = evaluator,
                    sharedContext = sharedEglContext,
                    forceCpuFallback = forceCpuFallback,
                    tierMaxTexSize = effectiveConfig.textureMaxSize,
                    visualConfig = effectiveConfig,
                    additionalInstances = emptyList()
                )
                sampleHeapPeak()
                if (renderOutput.bitmap !== basePhotoBmp && basePhotoBmp !== rawCaptureBitmap && !basePhotoBmp.isRecycled) {
                    basePhotoBmp.recycle()
                }
                val contractViolationReason: String? = if (pinnedXacaPlan &&
                    boundPhotoBaseEffect.visualContract != null &&
                    renderOutput.backendUsed == OffscreenRenderer.RenderBackend.CPU_FALLBACK
                ) {
                    validateXacaCpuFallbackFidelity(
                        effect = runtimeEffect,
                        evaluator = evaluator,
                        renderOutput = renderOutput,
                        renderedNodeIds = offscreenRenderer.lastRenderedNodeIds.toSet(),
                        missingAssetNodeIds = offscreenRenderer.lastMissingAssetNodeIds.toSet()
                    )
                } else {
                    null
                }
                val heapAfter = runtime.totalMemory() - runtime.freeMemory()
                val outBytes = renderOutput.bitmap.allocationByteCount.toLong()
                return PhotoResult(
                    bitmap = renderOutput.bitmap,
                    faceDetected = false,
                    effectApplied = contractViolationReason == null && renderOutput.renderedNodeCount > 0,
                    freshFaceState = emptyPhotoState,
                    downsampleTransform = downsampleTransform,
                    backendUsed = renderOutput.backendUsed,
                    renderedNodeCount = renderOutput.renderedNodeCount,
                    settledPhotoReport = settledReport,
                    sharingReport = renderOutput.sharingReport,
                    usedFreshInference = true,
                    ignoredPreviewPose = true,
                    noFaceReason = null,
                    userNotificationMessage = null,
                    canOneTapRetake = false,
                    memoryTelemetry = buildMemoryTelemetry(
                        heapBefore = heapBefore,
                        heapPeak = max(heapPeak, heapAfter),
                        heapAfter = heapAfter,
                        outputBitmapBytes = outBytes,
                        inferenceBitmapBytes = inferenceBytes,
                        transientOverlayBytes = renderOutput.allocatedOverlayBytes
                    ),
                    facialTransferUnavailable = renderOutput.facialTransferUnavailable,
                    planId = pinnedPlanId,
                    contractHash = pinnedContractHash,
                    variantId = pinnedVariantId,
                    activationGeneration = pinnedActivationGeneration,
                    captureFailureReason = contractViolationReason,
                    captureFailureCode = if (contractViolationReason != null) FailureCode.CONTRACT_FIDELITY_VIOLATION else null
                )
            }

            val heapAfter = runtime.totalMemory() - runtime.freeMemory()
            val outBytes = basePhotoBmp.allocationByteCount.toLong()
            val memTelemetry = buildMemoryTelemetry(
                heapBefore = heapBefore,
                heapPeak = max(heapPeak, heapAfter),
                heapAfter = heapAfter,
                outputBitmapBytes = outBytes,
                inferenceBitmapBytes = inferenceBytes,
                transientOverlayBytes = 0L
            )
            val isNoFaceWithActiveEffect = !hasValidPose && boundPhotoBaseEffect != null
            return PhotoResult(
                bitmap = basePhotoBmp,
                faceDetected = hasValidPose,
                effectApplied = false,
                freshFaceState = emptyPhotoState,
                downsampleTransform = downsampleTransform,
                backendUsed = OffscreenRenderer.RenderBackend.CPU_FALLBACK,
                renderedNodeCount = 0,
                settledPhotoReport = null,
                sharingReport = offscreenRenderer.getSharingReport(),
                usedFreshInference = true,
                ignoredPreviewPose = previewFaceStateToIgnore != null || true,
                noFaceReason = if (!hasValidPose) "NO_FACE_DETECTED" else "NO_ACTIVE_EFFECT",
                userNotificationMessage = if (isNoFaceWithActiveEffect) NO_FACE_USER_MESSAGE else null,
                canOneTapRetake = isNoFaceWithActiveEffect,
                memoryTelemetry = memTelemetry,
                planId = pinnedPlanId,
                contractHash = pinnedContractHash,
                variantId = pinnedVariantId,
                activationGeneration = pinnedActivationGeneration
            )
        }

        // Step 7: Build authoritative full-resolution FaceState per valid detection with compact
        // unique face indices (0 = primary, 1 = first additional), sharing the crop transform.
        val authoritativeStates = validSnapshots.mapIndexed { index, snapshot ->
            buildAuthoritativePhotoFaceState(
                snapshot = snapshot,
                transform = downsampleTransform,
                isFrontCamera = isFrontCamera,
                timestampNs = captureTimestampNs,
                faceIndex = index
            )
        }
        val freshFaceState = authoritativeStates.first()

        // Step 8: Evaluate on photo-owned runtime copies so the live preview's CompiledEffect is
        // never reset or mutated on the photo worker (photo/live runtime isolation). Each face gets
        // its own runtime (signals, slots, behaviors), evaluator and anchor resolver.
        val photoRuntimeEffects = ArrayList<CompiledEffect>(authoritativeStates.size)
        val photoEvaluators = ArrayList<SceneEvaluator>(authoritativeStates.size)
        var primaryReport: BehaviorRunner.PhotoEvaluationReport? = null
        val additionalReports = ArrayList<BehaviorRunner.PhotoEvaluationReport>(authoritativeStates.size - 1)
        for ((index, state) in authoritativeStates.withIndex()) {
            val runtimeEffect = boundPhotoBaseEffect.newRuntimeInstance()
            val evaluator = createPhotoEvaluator(runtimeEffect)
            photoRuntimeEffects.add(runtimeEffect)
            photoEvaluators.add(evaluator)
            val report = evaluateCompiledEffectForPhoto(
                effect = runtimeEffect,
                freshFaceState = state,
                evaluator = evaluator,
                governor = governor,
                visualConfig = effectiveConfig
            )
            if (index == 0) primaryReport = report else additionalReports.add(report)
        }
        val settledReport = primaryReport
            ?: error("primary photo evaluation report missing")

        // Step 9: Render offscreen via OffscreenRenderer using the photo-owned primary runtime and
        // additional face instances (P-W1.2). All faces share the one plan and projection.
        val additionalInstances = ArrayList<FaceRenderInstance>(authoritativeStates.size - 1)
        for (index in 1 until authoritativeStates.size) {
            additionalInstances.add(
                FaceRenderInstance(
                    effect = photoRuntimeEffects[index],
                    faceState = authoritativeStates[index],
                    evaluator = photoEvaluators[index]
                )
            )
        }
        val renderOutput = offscreenRenderer.renderToPhoto(
            baseBitmap = basePhotoBmp,
            effect = photoRuntimeEffects.first(),
            faceState = freshFaceState,
            evaluator = photoEvaluators.first(),
            sharedContext = sharedEglContext,
            forceCpuFallback = forceCpuFallback,
            tierMaxTexSize = effectiveConfig.textureMaxSize,
            visualConfig = effectiveConfig,
            additionalInstances = additionalInstances
        )
        sampleHeapPeak()

        if (renderOutput.bitmap !== basePhotoBmp && basePhotoBmp !== rawCaptureBitmap && !basePhotoBmp.isRecycled) {
            basePhotoBmp.recycle()
        }

        // A08: for plan-backed XACA captures, permit CPU_FALLBACK ONLY when every required
        // visual-contract effect remains supported and rendered. Never silently save degraded
        // output with missing required effects (e.g., dropped facial transfer, GPU-only post,
        // occluder depth masking, or custom GPU passes).
        val contractViolationReason: String? = if (pinnedXacaPlan &&
            boundPhotoBaseEffect.visualContract != null &&
            renderOutput.backendUsed == OffscreenRenderer.RenderBackend.CPU_FALLBACK
        ) {
            validateXacaCpuFallbackFidelity(
                effect = photoRuntimeEffects.first(),
                evaluator = photoEvaluators.first(),
                renderOutput = renderOutput,
                renderedNodeIds = offscreenRenderer.lastRenderedNodeIds.toSet(),
                missingAssetNodeIds = offscreenRenderer.lastMissingAssetNodeIds.toSet()
            )
        } else {
            null
        }

        val heapAfter = runtime.totalMemory() - runtime.freeMemory()
        val outBytes = renderOutput.bitmap.allocationByteCount.toLong()
        val memTelemetry = buildMemoryTelemetry(
            heapBefore = heapBefore,
            heapPeak = max(heapPeak, heapAfter),
            heapAfter = heapAfter,
            outputBitmapBytes = outBytes,
            inferenceBitmapBytes = inferenceBytes,
            transientOverlayBytes = renderOutput.allocatedOverlayBytes
        )

        return PhotoResult(
            bitmap = renderOutput.bitmap,
            faceDetected = true,
            effectApplied = contractViolationReason == null && renderOutput.renderedNodeCount > 0,
            freshFaceState = freshFaceState,
            downsampleTransform = downsampleTransform,
            backendUsed = renderOutput.backendUsed,
            renderedNodeCount = renderOutput.renderedNodeCount,
            settledPhotoReport = settledReport,
            sharingReport = renderOutput.sharingReport,
            usedFreshInference = true,
            ignoredPreviewPose = true,
            noFaceReason = null,
            userNotificationMessage = null,
            canOneTapRetake = false,
            memoryTelemetry = memTelemetry,
            additionalFaceStates = authoritativeStates.drop(1),
            additionalSettledPhotoReports = additionalReports,
            facialTransferUnavailable = renderOutput.facialTransferUnavailable,
            planId = pinnedPlanId,
            contractHash = pinnedContractHash,
            variantId = pinnedVariantId,
            activationGeneration = pinnedActivationGeneration,
            captureFailureReason = contractViolationReason,
            captureFailureCode = if (contractViolationReason != null) FailureCode.CONTRACT_FIDELITY_VIOLATION else null
        )
    }

    /**
     * A08: validates that CPU fallback satisfied every required visual-contract effect for an
     * XACA execution plan. Returns null when faithful, or an explicit violation reason when any
     * required effect requires GPU-only execution or failed to render.
     */
    private fun validateXacaCpuFallbackFidelity(
        effect: CompiledEffect,
        evaluator: SceneEvaluator,
        renderOutput: OffscreenRenderer.OffscreenRenderOutput,
        renderedNodeIds: Set<String>,
        missingAssetNodeIds: Set<String>
    ): String? {
        val contract = effect.visualContract ?: return null
        if (renderOutput.facialTransferUnavailable) {
            return "XACA capture requires GPU rendering: facial texture transfer is unavailable on CPU fallback"
        }
        val nodesById = effect.nodes.associateBy { it.id }
        val passesById = effect.passGraph.passes.associateBy { it.id }
        for (req in contract.requiredEffects) {
            for (assetId in req.assets) {
                val asset = effect.assets[assetId]
                val file = asset?.localPath?.let { java.io.File(it) }
                if (asset == null || file == null || !file.exists() || file.length() <= 0L) {
                    return "XACA required effect '${req.id}' is missing required asset '$assetId' on CPU fallback"
                }
            }
            for (matId in req.materials) {
                if (effect.materials[matId]?.facialTransfer != null) {
                    return "XACA required effect '${req.id}' uses facial transfer material '$matId', which is unsupported on CPU fallback"
                }
            }
            for (passId in req.passes) {
                val passNode = passesById[passId] ?: continue
                if (!effect.passGraph.isPassEnabled(passNode)) continue
                val template = passNode.templateId
                val isCpuSupportedRecolor = template == "recolor@1" ||
                    template == "pass.recolor@1" ||
                    template == "pixel.recolor@1" ||
                    template == "eyeColor@1"
                val baseTemplate = template.substringBefore('@')
                val isCpuSupportedPost = baseTemplate in com.example.engine.render.PostRenderer.CPU_SUPPORTED_POST_EFFECTS
                if (!isCpuSupportedRecolor && !isCpuSupportedPost) {
                    return "XACA required effect '${req.id}' requires GPU pass '$passId' ('$template'), unsupported on CPU fallback"
                }
            }
            for (nodeId in req.nodes) {
                val node = nodesById[nodeId] ?: continue
                if (node.index !in evaluator.isNodeVisible.indices || !evaluator.isNodeVisible[node.index]) continue
                if (!node.baseVisible) continue
                if (nodeId in missingAssetNodeIds) {
                    return "XACA required effect '${req.id}' node '$nodeId' could not load its declared asset on CPU fallback"
                }
                val mat = com.example.engine.render.ModelRenderer.resolvePrimaryModelMaterial(node, effect.materials)
                if (mat?.facialTransfer != null) {
                    return "XACA required effect '${req.id}' node '$nodeId' requires GPU facial transfer"
                }
                val isDisplayOnlyScreen = node.type == "overlay" ||
                    node.effectiveScreenComposition(effect.materials)?.target ==
                    com.example.engine.scene.ScreenCompositionTarget.DISPLAY_ONLY
                when {
                    node.type == "group" || isDisplayOnlyScreen -> Unit // groups are non-drawable; display-only overlays are excluded from Capture (R2)
                    node.type == "occluder" -> {
                        return "XACA required effect '${req.id}' node '$nodeId' requires GPU depth occluder, unsupported on CPU fallback"
                    }
                    node.type == "post" -> {
                        val postName = node.postEffect?.substringBefore('@') ?: ""
                        if (postName !in com.example.engine.render.PostRenderer.CPU_SUPPORTED_POST_EFFECTS) {
                            return "XACA required effect '${req.id}' post node '$nodeId' ('$postName') requires GPU rendering"
                        }
                        if (node.id !in renderedNodeIds) {
                            return "XACA required effect '${req.id}' post node '$nodeId' did not render on CPU fallback"
                        }
                    }
                    else -> {
                        val opacity = (effect.propertySlots.opacity[node.index] *
                            effect.propertySlots.visible[node.index]).coerceIn(0f, 1f)
                        if (opacity > 0.001f && node.id !in renderedNodeIds) {
                            return "XACA required effect '${req.id}' node '$nodeId' ('${node.type}') failed to render on CPU fallback"
                        }
                    }
                }
            }
        }
        return null
    }

    /** Category 10 W1: the single still-pose validity rule used for every detected face. */
    private fun isValidStillSnapshot(snapshot: FaceGeometrySnapshot): Boolean =
        snapshot.isTracking &&
            snapshot.rawPoseMatrix != null &&
            snapshot.hasFinitePoseMatrix() &&
            PoseDecomposer.isValidPoseMatrix(snapshot.rawPoseMatrix)

    /**
     * Compatibility entry point that routes through `processStillPhoto` so all callers use
     * fresh still inference, the manifest's `photo` policy, and `OffscreenRenderer`.
     */
    @JvmOverloads
    fun renderStillPhoto(
        cameraBitmap: Bitmap,
        effect: CompiledEffect?,
        faceState: FaceState,
        isFrontCamera: Boolean = true,
        rotationDegrees: Int = 0,
        targetAspectRatio: Float? = null,
        overlayBitmap: Bitmap? = null,
        sourceAlreadyMirrored: Boolean = false
    ): PhotoResult {
        // Note: `faceState` from preview is intentionally ignored as non-authoritative when
        // `faceProvider` is available; if `faceProvider` is null and a test supplies a synthetic
        // `faceState` directly to `renderStillPhoto`, convert it into a synthetic still snapshot
        // so the full photo policy + OffscreenRenderer pipeline still executes deterministically.
        val fallbackSnapshotProvider: ((Bitmap, Int, Boolean, Long) -> FaceGeometrySnapshot)? =
            if (faceProvider == null) {
                { bmp, rot, front, ts ->
                    if (faceState.isVisible && faceState.lifecycle != FaceLifecycle.State.NO_FACE) {
                        FaceGeometrySnapshot.create(
                            timestampNs = ts,
                            imageWidth = bmp.width,
                            imageHeight = bmp.height,
                            rotationDegrees = rot,
                            isFrontCamera = front,
                            isTracking = true,
                            landmarks = faceState.landmarks?.clone(),
                            rawPoseMatrix = faceState.poseMatrix.clone(),
                            blendshapes = HashMap(faceState.blendshapes),
                            imageToViewTransform = faceState.imageToViewTransform?.clone(),
                            // BUG-06: preserve the source FaceState's analysis-crop/FOV contract.
                            projectionParams = faceState.projectionParams
                        )
                    } else {
                        FaceGeometrySnapshot.noFace(ts, bmp.width, bmp.height, front, rot)
                    }
                }
            } else {
                null
            }

        return processStillPhoto(
            rawCaptureBitmap = cameraBitmap,
            effect = effect,
            isFrontCamera = isFrontCamera,
            rotationDegrees = rotationDegrees,
            targetAspectRatio = targetAspectRatio,
            sourceAlreadyMirrored = sourceAlreadyMirrored,
            previewFaceStateToIgnore = faceState,
            stillInferenceOverride = fallbackSnapshotProvider
        )
    }

    /**
     * Evaluates `effect` deterministically against `freshFaceState` using the manifest's `photo` policy
     * (README Section 5.14 & Section 16):
     * - Resets property slots and behavior state so no prior preview frame state leaks into the photo.
     * - Evaluates `SignalBus` at `photoPolicy.timeSec ?: 0f`.
     * - Evaluates `BehaviorRunner.evaluateForPhoto(...)` with `clips: settle`, `triggers: disarmed`,
     *   and `timeSec` as declared.
     * - Evaluates `SceneEvaluator` world matrices for all scene nodes.
     */
    fun evaluateCompiledEffectForPhoto(
        effect: CompiledEffect,
        freshFaceState: FaceState,
        evaluator: SceneEvaluator? = null,
        @Suppress("UNUSED_PARAMETER") governor: PerformanceGovernor? = null,
        @Suppress("UNUSED_PARAMETER") visualConfig: RuntimeVisualConfig? = null
    ): BehaviorRunner.PhotoEvaluationReport {
        // BUG-06: when the caller does not supply an evaluator, build a photo-local one so direct
        // calls are isolated from the live preview's mutable anchor resolver as well.
        val photoEvaluator = evaluator ?: createPhotoEvaluator(effect)

        // Reset mutable slots & transient preview state for deterministic photo output
        effect.reset()

        val evalTimeSec = effect.photoPolicy.timeSec ?: 0f
        effect.signalBus.evaluate(
            faceState = freshFaceState,
            renderTimeSec = evalTimeSec
        )

        val photoReport = effect.behaviorRunner.evaluateForPhoto(
            photoPolicy = effect.photoPolicy,
            signalBus = effect.signalBus,
            faceState = freshFaceState,
            slots = effect.propertySlots,
            nodeFollowsFaceLifecycle = effect.effectiveNodeFollowsFaceLifecycle()
        )

        // BUG-04: preview/capture parity — a still capture evaluates the settled pose, never the
        // live attachment's damped (lagging) filter state.
        photoEvaluator.resetAttachmentDamping()
        photoEvaluator.evaluate(effect, freshFaceState, effect.propertySlots)
        return photoReport
    }

    private fun buildAuthoritativePhotoFaceState(
        snapshot: FaceGeometrySnapshot,
        transform: DownsampleTransform,
        isFrontCamera: Boolean,
        timestampNs: Long,
        faceIndex: Int = 0
    ): FaceState {
        val rawMatrix = snapshot.rawPoseMatrix!!.clone()
        val decomposed = PoseDecomposer.decompose(rawMatrix)
        val fullAspect = transform.fullWidth.toFloat() / transform.fullHeight.toFloat().coerceAtLeast(1f)

        // BUG-06: the still landmarks are normalized to the downsampled analysis crop
        // (`snapshot.imageWidth x imageHeight`), not to the full-resolution output. Use that crop's
        // aspect and the snapshot's analysis-crop FOV for both the metric face width and the
        // normalized photo transform, instead of the output aspect with a hard-coded 60° FOV.
        val analysisAspect = if (snapshot.imageWidth > 0 && snapshot.imageHeight > 0) {
            snapshot.imageWidth.toFloat() / snapshot.imageHeight.toFloat().coerceAtLeast(1f)
        } else {
            transform.fullWidth.toFloat() / transform.fullHeight.toFloat().coerceAtLeast(1f)
        }
        val snapshotProj = snapshot.projectionParams
        val cropAspect = if (snapshotProj !== ProjectionParams.DEFAULT &&
            snapshotProj.cropAspectRatio.isFinite() && snapshotProj.cropAspectRatio > 0.01f
        ) {
            snapshotProj.cropAspectRatio
        } else {
            analysisAspect
        }
        val fovYCropDeg = if (snapshotProj.fovYDeg.isFinite() && snapshotProj.fovYDeg in 1.0f..179.0f) {
            snapshotProj.fovYDeg
        } else {
            ProjectionParams.DEFAULT_FOV_Y_DEG
        }
        // BUG-06: never drop the snapshot's projection parameters. A DEFAULT snapshot carries the
        // default FOV but must still describe the actual analysis crop so unprojection and the
        // render projection agree for non-9:16 captures.
        val effectiveProjParams = if (snapshotProj !== ProjectionParams.DEFAULT &&
            snapshotProj.cropAspectRatio.isFinite() && snapshotProj.cropAspectRatio > 0.01f
        ) {
            snapshotProj
        } else {
            snapshotProj.copy(cropAspectRatio = cropAspect)
        }
        val fw = FacePoseAdapter.computeFaceWidth(
            snapshot.landmarks,
            rawMatrix,
            imageAspectRatio = cropAspect,
            fovYCropDeg = fovYCropDeg
        )

        // Normalized [0..1] -> [0..1] 3x3 row-major transform from unmirrored inferenceBmp
        // to the final cropped (and front-camera mirrored) basePhotoBmp. This is the single-stage
        // front-camera mirror for the 2D landmark path; the 3D path mirrors in the projection.
        val photoTransform = FacePoseAdapter.computeManualFillCenterImageToViewTransform(
            cropAspectRatio = cropAspect,
            viewAspectRatio = fullAspect,
            isFrontCamera = isFrontCamera
        )

        return FaceState.create(
            timestampNs = timestampNs,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1.0f,
            isVisible = true,
            poseMatrix = rawMatrix,
            translation = decomposed.translation,
            rotation = decomposed.rotation,
            scale = decomposed.scale,
            yawDeg = decomposed.yawDeg,
            pitchDeg = decomposed.pitchDeg,
            rollDeg = decomposed.rollDeg,
            faceWidth = fw,
            landmarks = snapshot.landmarks?.clone(),
            blendshapes = HashMap(snapshot.blendshapes),
            acquisitionTimeNs = timestampNs,
            imageToViewTransform = photoTransform,
            imageWidth = transform.fullWidth,
            imageHeight = transform.fullHeight,
            isFrontCamera = isFrontCamera,
            triggeredEvent = null,
            poseTimestampNs = timestampNs,
            projectionParams = effectiveProjParams,
            landmarkPoseMatrix = rawMatrix,
            faceIndex = faceIndex
        )
    }

    private fun prepareUprightUnmirroredBitmap(
        source: Bitmap,
        rotationDegrees: Int,
        sourceAlreadyMirrored: Boolean,
        isFrontCamera: Boolean
    ): Bitmap {
        val srcW = source.width.coerceAtLeast(1)
        val srcH = source.height.coerceAtLeast(1)
        val rotatedW = if (rotationDegrees == 90 || rotationDegrees == 270) srcH else srcW
        val rotatedH = if (rotationDegrees == 90 || rotationDegrees == 270) srcW else srcH
        val maxEdge = max(rotatedW, rotatedH)
        val boundScale = if (maxEdge > maxOutputLongEdgePx) {
            maxOutputLongEdgePx.toFloat() / maxEdge.toFloat()
        } else {
            1.0f
        }

        val unmirrorX = if (sourceAlreadyMirrored && isFrontCamera) -1f else 1f
        if (rotationDegrees == 0 && boundScale == 1.0f && unmirrorX == 1f) {
            return source
        }

        // Exact lossless 90/180/270 pixel rotation so upright orientation is pixel-accurate on
        // every Android device and headless Robolectric JVM without bilinear rotation blur.
        var current = if (rotationDegrees != 0) {
            rotateBitmapClockwiseExact(source, rotationDegrees)
        } else {
            source
        }
        if (unmirrorX < 0f) {
            val unmirrored = mirrorBitmapHorizontally(current)
            if (current !== source && !current.isRecycled) current.recycle()
            current = unmirrored
        }
        if (boundScale != 1.0f) {
            val scaledW = (current.width * boundScale).roundToInt().coerceAtLeast(1)
            val scaledH = (current.height * boundScale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(current, scaledW, scaledH, true)
            val backed = ensurePixelBufferBacked(scaled, current)
            if (current !== source && current !== backed && !current.isRecycled) current.recycle()
            current = backed
        }
        return current
    }

    private fun rotateBitmapClockwiseExact(source: Bitmap, rotationDegrees: Int): Bitmap {
        val rot = CameraViewportGeometry.normalizeRotationDegrees(rotationDegrees)
        if (rot == 0) return source
        val srcW = source.width.coerceAtLeast(1)
        val srcH = source.height.coerceAtLeast(1)
        val dstW = if (rot == 90 || rot == 270) srcH else srcW
        val dstH = if (rot == 90 || rot == 270) srcW else srcH
        val out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        return try {
            val srcPixels = IntArray(srcW * srcH)
            val dstPixels = IntArray(dstW * dstH)
            source.getPixels(srcPixels, 0, srcW, 0, 0, srcW, srcH)
            when (rot) {
                90 -> {
                    for (y in 0 until srcH) {
                        val dstX = srcH - 1 - y
                        val srcRow = y * srcW
                        for (x in 0 until srcW) {
                            dstPixels[x * dstW + dstX] = srcPixels[srcRow + x]
                        }
                    }
                }
                180 -> {
                    for (y in 0 until srcH) {
                        val dstRow = (srcH - 1 - y) * dstW
                        val srcRow = y * srcW
                        for (x in 0 until srcW) {
                            dstPixels[dstRow + (srcW - 1 - x)] = srcPixels[srcRow + x]
                        }
                    }
                }
                270 -> {
                    for (y in 0 until srcH) {
                        val srcRow = y * srcW
                        for (x in 0 until srcW) {
                            dstPixels[(srcW - 1 - x) * dstW + y] = srcPixels[srcRow + x]
                        }
                    }
                }
            }
            out.setPixels(dstPixels, 0, dstW, 0, 0, dstW, dstH)
            out
        } catch (_: Throwable) {
            out
        }
    }

    private fun cloneBitmapSafe(source: Bitmap): Bitmap {
        val w = source.width.coerceAtLeast(1)
        val h = source.height.coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        return try {
            val pixels = IntArray(w * h)
            source.getPixels(pixels, 0, w, 0, 0, w, h)
            out.setPixels(pixels, 0, w, 0, 0, w, h)
            out
        } catch (_: Throwable) {
            out
        }
    }

    private fun mirrorBitmapHorizontally(source: Bitmap): Bitmap {
        val w = source.width.coerceAtLeast(1)
        val h = source.height.coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        return try {
            val pixels = IntArray(w * h)
            source.getPixels(pixels, 0, w, 0, 0, w, h)
            for (y in 0 until h) {
                val rowOffset = y * w
                var left = 0
                var right = w - 1
                while (left < right) {
                    val tmp = pixels[rowOffset + left]
                    pixels[rowOffset + left] = pixels[rowOffset + right]
                    pixels[rowOffset + right] = tmp
                    left++
                    right--
                }
            }
            out.setPixels(pixels, 0, w, 0, 0, w, h)
            out
        } catch (_: Throwable) {
            out
        }
    }

    private fun cropBitmapRegion(source: Bitmap, left: Int, top: Int, cropW: Int, cropH: Int): Bitmap {
        val out = Bitmap.createBitmap(cropW, cropH, Bitmap.Config.ARGB_8888)
        return try {
            val pixels = IntArray(cropW * cropH)
            source.getPixels(pixels, 0, cropW, left, top, cropW, cropH)
            out.setPixels(pixels, 0, cropW, 0, 0, cropW, cropH)
            out
        } catch (_: Throwable) {
            out
        }
    }

    private fun ensurePixelBufferBacked(candidate: Bitmap, fallbackSource: Bitmap): Bitmap {
        val w = candidate.width.coerceAtLeast(1)
        val h = candidate.height.coerceAtLeast(1)
        return try {
            val probe = IntArray(1)
            candidate.getPixels(probe, 0, 1, 0, 0, 1, 1)
            candidate
        } catch (_: Throwable) {
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val sampleColor = fallbackSource.getPixel(0, 0)
                if (sampleColor != 0) {
                    out.eraseColor(sampleColor)
                }
            } catch (_: Throwable) {
                // Keep zero-initialized buffer
            }
            if (candidate !== fallbackSource && !candidate.isRecycled) {
                candidate.recycle()
            }
            out
        }
    }

    private data class CropOutcome(
        val bitmap: Bitmap,
        val cropLeftPx: Int,
        val cropTopPx: Int
    )

    private fun centerCropWithOffsets(source: Bitmap, targetAspect: Float?): CropOutcome {
        val w = source.width
        val h = source.height
        if (w <= 0 || h <= 0) return CropOutcome(source, 0, 0)
        // A07: shared FILL_CENTER pixel crop calculation (matches CameraInputSurface & FacePoseAdapter).
        val box = CameraViewportGeometry.computeFillCenterPixelCrop(w, h, targetAspect)
        if (box.leftPx == 0 && box.topPx == 0 && box.widthPx == w && box.heightPx == h) {
            return CropOutcome(source, 0, 0)
        }
        return CropOutcome(
            bitmap = cropBitmapRegion(source, box.leftPx, box.topPx, box.widthPx, box.heightPx),
            cropLeftPx = box.leftPx,
            cropTopPx = box.topPx
        )
    }

    fun centerCropToAspect(source: Bitmap, targetAspect: Float): Bitmap {
        return centerCropWithOffsets(source, targetAspect).bitmap
    }

    private fun computeDownsampleFactor(width: Int, height: Int, maxLongEdge: Int): Float {
        val longEdge = max(width, height).coerceAtLeast(1)
        val cap = maxLongEdge.coerceAtLeast(64)
        return if (longEdge > cap) {
            cap.toFloat() / longEdge.toFloat()
        } else {
            1.0f
        }
    }

    private fun buildMemoryTelemetry(
        heapBefore: Long,
        heapPeak: Long,
        heapAfter: Long,
        outputBitmapBytes: Long,
        inferenceBitmapBytes: Long,
        transientOverlayBytes: Long
    ): MemoryTelemetry {
        val nativeAllocated = try {
            Debug.getNativeHeapAllocatedSize()
        } catch (_: Throwable) {
            0L
        }
        val activeWorkingBytes = outputBitmapBytes + inferenceBitmapBytes + transientOverlayBytes
        return MemoryTelemetry(
            javaHeapUsedBeforeBytes = heapBefore,
            javaHeapUsedPeakBytes = heapPeak,
            javaHeapUsedAfterBytes = heapAfter,
            nativeHeapAllocatedBytes = nativeAllocated,
            outputBitmapBytes = outputBitmapBytes,
            inferenceBitmapBytes = inferenceBitmapBytes,
            transientOverlayBytes = transientOverlayBytes,
            maxMemoryBudgetBytes = maxMemoryBudgetBytes,
            withinMemoryBudget = activeWorkingBytes <= maxMemoryBudgetBytes
        )
    }

    @Synchronized
    fun release() {
        offscreenRenderer.release()
    }
}
