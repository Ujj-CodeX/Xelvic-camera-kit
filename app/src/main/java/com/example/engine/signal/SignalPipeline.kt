package com.example.engine.signal

import com.example.engine.capture.FrameClock
import com.example.engine.flow.FlowField
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.perception.MediaPipeFaceGeometryProvider
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * SignalPipeline connects perception to the render thread (README Section 9 & 14).
 *
 * Responsibilities:
 * 1. Decomposes 4x4 matrix into translation, quaternion rotation, and scale.
 * 2. Filters pose quantities separately via independent One-Euro filters (PoseFilter).
 * 3. Filters requested blendshapes independently.
 * 4. Extrapolates filtered pose to render time over a bounded horizon via LatencyCompensator.
 * 5. Updates FaceLifecycle state machine (NO_FACE -> ACQUIRING -> TRACKING -> HOLD -> FADING -> NO_FACE).
 * 6. Publishes immutable FaceState (including `poseTimestampNs`) via AtomicReference without accumulating queues.
 * 7. Provides zero-allocation `consumeLatestPredictedState` for the GL vsync loop.
 * 8. (feature-flagged) Applies a region-aware rigidity motion gate to the per-sample pose via
 *    [FaceRegionRigidity]. Disabled by default; see [isRegionRigidityEnabled].
 */
class SignalPipeline(
    val poseFilter: PoseFilter = PoseFilter(),
    val latencyCompensator: LatencyCompensator = LatencyCompensator(maxHorizonSec = LatencyCompensator.DEFAULT_HORIZON_SEC),
    val lifecycle: FaceLifecycle = FaceLifecycle(),
    val regionRigidity: FaceRegionRigidity = FaceRegionRigidity(),

) {
    // Independent One-Euro filters per blendshape channel name
    private val blendshapeFilters = HashMap<String, OneEuroFilter>()

    // Dedicated One-Euro filter and in-frame angular ratio memory for faceWidth (fw / |tz|)
    // so moving the face to the screen border or into profile never causes sudden scale jumps
    private val faceWidthFilter = OneEuroFilter(minCutoff = 1.8f, beta = 4.0f, dCutoff = 2.0f)
    private var lastStableAngularFwRatio: Float = 0f

    // Atomic latest-value handoff to render consumers
    private val latestStateRef = AtomicReference(FaceState.EMPTY)
    private val pendingEventRef = AtomicReference<String?>(null)

    // Runtime toggle for live A/B comparison of pose prediction vs raw filtered pose
    @Volatile
    var isPredictionEnabled: Boolean = true

    /**
     * Region-aware rigidity motion gate — **feature flag, default `false`**.
     *
     * While `false` the Category-5 pipeline is byte-for-byte the pre-feature behaviour:
     * [regionRigidity] is never evaluated, no pose blending occurs, and `FaceState.regionRigidity`
     * stays `null`. Flip at runtime to A/B the gated and legacy paths on one device.
     *
     * Caveat: `CameraSession` injects the *last held* blendshape map when blendshape output is
     * disabled (`CameraSession.kt:193-209`). The blendshape term of the rigidity prior is therefore
     * frozen in that configuration. The landmark residual term is unaffected, which is why the
     * blendshape term carries a modest weight and why `blendshapeResidualScale` is settable to 0
     * for a landmark-only mode.
     */
    @Volatile
    var isRegionRigidityEnabled: Boolean = false

    /**
     * Flow-derived motion adaptation for the pose One-Euro filters (F2).
     *
     * While `true` and a snapshot carries a fresh, confident [FlowField], the pose filters'
     * adaptive cutoff is driven by that *independently measured* motion instead of any derivative
     * of their own signal. With no usable flow the filters fall back to the textbook
     * raw-input-derivative 1€ law — never to their own output.
     *
     * Defaults to `true`: the change is behaviour-preserving whenever flow is absent (provider
     * `computeDenseFlow` defaults off), so tests and non-flow configurations are unaffected.
     */
    @Volatile
    var isFlowMotionAdaptationEnabled: Boolean = true

    // Preallocated buffers used on the signal thread
    private val velScratch = FloatArray(3)
    private val angVelScratch = FloatArray(3)
    private val flowMotionScratch = FloatArray(2)

    // Preallocated mutable output state and scratch buffer confined to the GL thread
    // for zero-allocation execution in `consumeLatestPredictedState`
    private val reusablePredictedState = FaceState()
    private val eulerScratch = FloatArray(3)

    // Previous gated pose in the tracker-sample domain, plus scratch, for the rigidity motion gate.
    // gatePrev* is the pose actually published for the previous sample, so a later gated frame
    // always blends from a physically meaningful predecessor.
    private val gatePrevTranslation = FloatArray(3)
    private val gatePrevRotation = floatArrayOf(0f, 0f, 0f, 1f)
    private val gateScratchTranslation = FloatArray(3)
    private val gateScratchRotation = FloatArray(4)
    private val gateEulerScratch = FloatArray(3)
    private var hasGatePrevPose: Boolean = false

    fun getLatestState(): FaceState = latestStateRef.get()

    /**
     * Reads latest FaceState and consumes any pending one-shot lifecycle event (e.g. faceAcquired, faceLost).
     */
    fun consumeLatestState(): FaceState {
        val state = latestStateRef.get()
        val pendingEvt = pendingEventRef.getAndSet(null)
        return if (pendingEvt != null && state.triggeredEvent != pendingEvt) {
            state.copy(triggeredEvent = pendingEvt)
        } else {
            state
        }
    }

    /**
     * Zero-allocation vsync consumer for `XelvicGlSurfaceView.onDrawFrame`:
     * - Consumes any latched one-shot lifecycle event (`faceAcquired` / `faceLost`) from [pendingEventRef]
     *   so events are never dropped across 60/120 Hz vsync ticks.
     * - Reuses a preallocated [reusablePredictedState] and its internal `FloatArray` buffers,
     *   referencing unchanged fields (`landmarks`, `blendshapes`, `imageToViewTransform`) from the
     *   latest state without copying.
     * - Extrapolates rigid pose (`x`/`y` at full gain, `z` at `zTranslationGain`, `rotation` quaternion)
     *   ONLY when [predictionEnabled] is `true` and `lifecycle == FaceLifecycle.State.TRACKING`.
     * - Never extrapolates `scale` or `blendshapes`, and preserves `poseTimestampNs` as the underlying
     *   camera capture timestamp.
     */
    @JvmOverloads
    fun consumeLatestPredictedState(
        renderElapsedNs: Long = FrameClock.elapsedRealtimeNs(),
        predictionEnabled: Boolean = isPredictionEnabled
    ): FaceState {
        val latest = latestStateRef.get()
        val pendingEvt = pendingEventRef.getAndSet(null)

        val out = reusablePredictedState
        out.copyFromForPrediction(latest, pendingEvt)

        if (!predictionEnabled || latest.lifecycle != FaceLifecycle.State.TRACKING || latest.poseTimestampNs <= 0L) {
            return out
        }

        // Predict translation and rotation in-place into out.translation and out.rotation
        latencyCompensator.predict(
            renderTimestampNs = renderElapsedNs,
            outT = out.translation,
            outQ = out.rotation,
            poseTimestampNs = latest.poseTimestampNs
        )

        // Recompose 4x4 poseMatrix in-place using predicted T & Q and unpredicted filtered scale
        PoseDecomposer.recompose(
            t = out.translation,
            q = out.rotation,
            s = out.scale,
            out = out.poseMatrix
        )

        // Keep perspective screen scale (fw / |tz|) invariant when Z translation is extrapolated
        val baseAbsZ = kotlin.math.abs(latest.poseMatrix[14])
        val predAbsZ = kotlin.math.abs(out.poseMatrix[14])
        if (baseAbsZ >= 0.05f && predAbsZ >= 0.05f) {
            val zScaleRatio = (predAbsZ / baseAbsZ).coerceIn(0.85f, 1.15f)
            out.faceWidth = latest.faceWidth * zScaleRatio
        }

        // Update Euler angles in-place without allocating
        PoseDecomposer.quaternionToEulerDeg(out.rotation, eulerScratch)
        out.yawDeg = eulerScratch[0]
        out.pitchDeg = eulerScratch[1]
        out.rollDeg = eulerScratch[2]
        out.timestampNs = renderElapsedNs
        // Note: out.poseTimestampNs remains latest.poseTimestampNs (capture timestamp)
        return out
    }

    fun reset() {
        poseFilter.reset()
        blendshapeFilters.clear()
        faceWidthFilter.reset()
        lastStableAngularFwRatio = 0f
        latencyCompensator.reset()
        lifecycle.reset()
        regionRigidity.reset()
        hasGatePrevPose = false
        java.util.Arrays.fill(gatePrevTranslation, 0f)
        gatePrevRotation[0] = 0f
        gatePrevRotation[1] = 0f
        gatePrevRotation[2] = 0f
        gatePrevRotation[3] = 1f
        pendingEventRef.set(null)
        latestStateRef.set(FaceState.EMPTY)
        reusablePredictedState.copyFromForPrediction(FaceState.EMPTY, null)
    }

    /**
     * Process a new snapshot from perception provider. Runs on provider/signal thread.
     */
    @JvmOverloads
    fun processSnapshot(
        snapshot: FaceGeometrySnapshot,
        nowNs: Long = FrameClock.elapsedRealtimeNs()
    ): FaceState {
        val prevLifecycle = lifecycle.currentState

        // Validate tracking and finite pose data (falling back to landmark-calibrated pose if rawPoseMatrix is omitted)
        val candidatePoseMatrix: FloatArray? = when {
            snapshot.rawPoseMatrix != null -> snapshot.rawPoseMatrix
            // `hasFiniteLandmarks()` is the single authoritative landmark validation path: it owns
            // the landmark contract (>= 468 mesh landmarks, iris optional — see
            // `FaceLandmarkContract`) and the finiteness sweep. The explicit
            // null test is retained only so `snapshot.landmarks` smart-casts to the non-null
            // `lm` parameter of `calibratePoseMatrix`.
            snapshot.isTracking && snapshot.landmarks != null && snapshot.hasFiniteLandmarks() -> {
                MediaPipeFaceGeometryProvider.calibratePoseMatrix(
                    rawMpMatrix = null,
                    lm = snapshot.landmarks,
                    imageWidth = snapshot.imageWidth.coerceAtLeast(1),
                    imageHeight = snapshot.imageHeight.coerceAtLeast(1),
                    fovYCropDeg = snapshot.projectionParams.fovYDeg
                )
            }
            else -> null
        }
        val hasValidPose = snapshot.isTracking &&
                candidatePoseMatrix != null &&
                (if (candidatePoseMatrix === snapshot.rawPoseMatrix) snapshot.hasFinitePoseMatrix() else candidatePoseMatrix.all { it.isFinite() }) &&
                PoseDecomposer.isValidPoseMatrix(candidatePoseMatrix)

        // 1. Update lifecycle
        val lifecycleTimeNs = if (snapshot.timestampNs > 0L && nowNs < snapshot.timestampNs) {
            snapshot.timestampNs
        } else {
            nowNs
        }
        val triggeredEvent = lifecycle.update(hasValidPose, lifecycleTimeNs)
        if (triggeredEvent != null) {
            pendingEventRef.set(triggeredEvent)
        }
        val newLifecycle = lifecycle.currentState

        if (!hasValidPose) {
            latencyCompensator.reset()
            regionRigidity.reset()
            hasGatePrevPose = false
            val prevState = latestStateRef.get()
            val stateReadyNs = FrameClock.elapsedRealtimeNs()
            val resolvedProjParams = if (snapshot.projectionParams !== ProjectionParams.DEFAULT) {
                snapshot.projectionParams
            } else {
                prevState.projectionParams
            }
            val state = FaceState.create(
                timestampNs = nowNs,
                lifecycle = newLifecycle,
                fadeWeight = lifecycle.fadeWeight,
                isVisible = lifecycle.isVisible,
                poseMatrix = prevState.poseMatrix,
                translation = prevState.translation,
                rotation = prevState.rotation,
                scale = prevState.scale,
                yawDeg = prevState.yawDeg,
                pitchDeg = prevState.pitchDeg,
                rollDeg = prevState.rollDeg,
                faceWidth = prevState.faceWidth,
                landmarks = null,
                blendshapes = prevState.blendshapes,
                acquisitionTimeNs = lifecycle.acquisitionTimestampNs,
                imageToViewTransform = snapshot.imageToViewTransform,
                imageWidth = snapshot.imageWidth,
                imageHeight = snapshot.imageHeight,
                isFrontCamera = snapshot.isFrontCamera,
                triggeredEvent = triggeredEvent,
                poseTimestampNs = prevState.poseTimestampNs,
                stateReadyNs = stateReadyNs,
                queueMs = snapshot.queueMs,
                conversionMs = snapshot.conversionMs,
                inferenceMs = snapshot.inferenceMs,
                projectionParams = resolvedProjParams,
                landmarkPoseMatrix = prevState.landmarkPoseMatrix,
                pendingWaitMs = snapshot.pendingWaitMs,
                faceIndex = snapshot.faceIndex
            )
            latestStateRef.set(state)
            return state
        }

        val rawMatrix = candidatePoseMatrix!!
        val poseTimestampNs = snapshot.timestampNs

        // 2. Decompose pose matrix into translation, quaternion, and scale
        val decomposed = PoseDecomposer.decompose(rawMatrix)

        // 2b. Independent, flow-derived motion for the adaptive cutoff (F2). Falls back to the
        // filters' own raw-input derivative when no confident measurement exists.
        resolveFlowMotionSpeeds(snapshot, decomposed.translation[2], poseTimestampNs, flowMotionScratch)

        // 3. Filter translation, rotation (with sign continuity), and scale independently
        val filteredPose = poseFilter.filter(
            decomposed,
            poseTimestampNs,
            flowMotionScratch[0],
            flowMotionScratch[1]
        )

        // 4. Reset velocity on ACQUIRING -> TRACKING transition (or whenever not already TRACKING)
        val shouldResetVelocity = (prevLifecycle != FaceLifecycle.State.TRACKING) ||
                (newLifecycle != FaceLifecycle.State.TRACKING)

        // 4b. Region rigidity motion gate (feature-flagged). Landmarks + blendshapes for the
        // deformation weights; the measured dense flow (when present) supplies the Eq. 9 motion
        // term. There is still no pose/expression solver — see FaceRegionRigidity's header.
        val rigidityState = if (isRegionRigidityEnabled) {
            regionRigidity.evaluate(snapshot.landmarks, snapshot.blendshapes, poseTimestampNs, snapshot.denseFlow)
        } else {
            null
        }
        val gatedPose = applyRegionRigidityGate(filteredPose, rigidityState, shouldResetVelocity)

        // 5. Update latency compensator with the GATED pose and authoritative capture timestamp
        latencyCompensator.update(
            translation = gatedPose.translation,
            rotation = gatedPose.rotation,
            timestampNs = poseTimestampNs,
            scale = gatedPose.scale,
            resetVelocity = shouldResetVelocity
        )
        latencyCompensator.getLinearVelocity(velScratch)
        latencyCompensator.getAngularVelocity(angVelScratch)
        val predErrPosMm = if (latencyCompensator.hasPredictionErrorSample) {
            latencyCompensator.lastPredictionErrorPosMm
        } else 0f
        val predErrRotDeg = if (latencyCompensator.hasPredictionErrorSample) {
            latencyCompensator.lastPredictionErrorRotDeg
        } else 0f

        // 6. Recompose matrix from the gated pose
        val gatedMatrix = PoseDecomposer.recompose(
            gatedPose.translation,
            gatedPose.rotation,
            gatedPose.scale
        )

        // 7. Compute Face Width (FW) using cheek landmarks 234 and 454 and the ANALYSIS-CROP FOV
        val imgAspect = if (snapshot.imageWidth > 0 && snapshot.imageHeight > 0) {
            snapshot.imageWidth.toFloat() / snapshot.imageHeight.toFloat()
        } else {
            snapshot.projectionParams.cropAspectRatio
        }
        val effectiveProjParams = if (snapshot.projectionParams === ProjectionParams.DEFAULT &&
            snapshot.imageWidth > 0 && snapshot.imageHeight > 0
        ) {
            snapshot.projectionParams.copy(cropAspectRatio = imgAspect)
        } else {
            snapshot.projectionParams
        }
        val rawFw = FacePoseAdapter.computeFaceWidth(
            landmarks = snapshot.landmarks,
            matrix = gatedMatrix,
            imageAspectRatio = imgAspect,
            fovYCropDeg = effectiveProjParams.fovYDeg
        )
        if (shouldResetVelocity) {
            faceWidthFilter.reset()
            lastStableAngularFwRatio = 0f
        }
        val absFilteredZ = kotlin.math.abs(gatedMatrix[14])
        val lms = snapshot.landmarks
        val stabilizedFw = if (lms != null && lms.size >= 455 * 3 && absFilteredZ >= 0.05f) {
            val x234 = lms[FacePoseAdapter.LANDMARK_CHEEK_RIGHT * 3]
            val y234 = lms[FacePoseAdapter.LANDMARK_CHEEK_RIGHT * 3 + 1]
            val x454 = lms[FacePoseAdapter.LANDMARK_CHEEK_LEFT * 3]
            val y454 = lms[FacePoseAdapter.LANDMARK_CHEEK_LEFT * 3 + 1]
            val bothCheeksWellInsideFrame = x234 in 0.05f..0.95f && x454 in 0.05f..0.95f &&
                y234 in 0.05f..0.95f && y454 in 0.05f..0.95f
            val currentAngularRatio = rawFw / absFilteredZ
            val boundedFw = if (bothCheeksWellInsideFrame) {
                lastStableAngularFwRatio = if (lastStableAngularFwRatio > 0f) {
                    0.75f * lastStableAngularFwRatio + 0.25f * currentAngularRatio
                } else {
                    currentAngularRatio
                }
                rawFw
            } else if (lastStableAngularFwRatio > 0f) {
                // One cheek is near or past the screen edge: lock angular scale within ±8% of the last stable in-frame ratio
                val minFw = lastStableAngularFwRatio * absFilteredZ * 0.92f
                val maxFw = lastStableAngularFwRatio * absFilteredZ * 1.08f
                rawFw.coerceIn(minFw, maxFw)
            } else {
                rawFw
            }
            faceWidthFilter.filter(boundedFw, poseTimestampNs)
        } else {
            rawFw
        }
        val fw = stabilizedFw

        // 8. Filter requested blendshapes independently
        val smoothedBlendshapes = HashMap<String, Float>()
        for ((name, value) in snapshot.blendshapes) {
            if (value.isFinite()) {
                val filter = blendshapeFilters.getOrPut(name) {
                    OneEuroFilter(minCutoff = 1.5f, beta = 0.02f, dCutoff = 1.0f)
                }
                smoothedBlendshapes[name] = filter.filter(value, poseTimestampNs)
            }
        }

        val stateReadyNs = FrameClock.elapsedRealtimeNs()

        // 9. Construct immutable FaceState with defensive copies, authoritative poseTimestampNs, and projectionParams
        val newState = FaceState.create(
            timestampNs = poseTimestampNs,
            lifecycle = newLifecycle,
            fadeWeight = lifecycle.fadeWeight,
            isVisible = lifecycle.isVisible,
            poseMatrix = gatedMatrix,
            translation = gatedPose.translation,
            rotation = gatedPose.rotation,
            scale = gatedPose.scale,
            yawDeg = gatedPose.yawDeg,
            pitchDeg = gatedPose.pitchDeg,
            rollDeg = gatedPose.rollDeg,
            faceWidth = fw,
            landmarks = snapshot.landmarks,
            blendshapes = smoothedBlendshapes,
            acquisitionTimeNs = lifecycle.acquisitionTimestampNs,
            imageToViewTransform = snapshot.imageToViewTransform,
            imageWidth = snapshot.imageWidth,
            imageHeight = snapshot.imageHeight,
            isFrontCamera = snapshot.isFrontCamera,
            triggeredEvent = triggeredEvent,
            poseTimestampNs = poseTimestampNs,
            stateReadyNs = stateReadyNs,
            queueMs = snapshot.queueMs,
            conversionMs = snapshot.conversionMs,
            inferenceMs = snapshot.inferenceMs,
            velocity = velScratch,
            angularVelocity = angVelScratch,
            predErrPosMm = predErrPosMm,
            predErrRotDeg = predErrRotDeg,
            projectionParams = effectiveProjParams,
            landmarkPoseMatrix = rawMatrix,
            pendingWaitMs = snapshot.pendingWaitMs,
            regionRigidity = rigidityState,
            faceIndex = snapshot.faceIndex
        )

        latestStateRef.set(newState)
        return newState
    }

    /**
     * Reads predicted FaceState at target render time (allocating copy for non-GL callers/tests).
     * Extrapolates rigid pose only when `lifecycle == TRACKING`, does NOT extrapolate scale or
     * blendshapes, and preserves `poseTimestampNs` as the capture timestamp of the underlying sensor frame.
     */
    fun getPredictedState(renderTimestampNs: Long = FrameClock.elapsedRealtimeNs()): FaceState {
        val current = latestStateRef.get()
        if (!isPredictionEnabled || current.lifecycle != FaceLifecycle.State.TRACKING || current.poseTimestampNs <= 0L) {
            return current
        }

        val predT = FloatArray(3)
        val predQ = FloatArray(4)
        latencyCompensator.predict(
            renderTimestampNs = renderTimestampNs,
            outT = predT,
            outQ = predQ,
            poseTimestampNs = current.poseTimestampNs
        )
        val euler = PoseDecomposer.quaternionToEulerDeg(predQ)
        val predMatrix = PoseDecomposer.recompose(predT, predQ, current.scale)
        val baseAbsZ = kotlin.math.abs(current.poseMatrix[14])
        val predAbsZ = kotlin.math.abs(predMatrix[14])
        val adjustedFw = if (baseAbsZ >= 0.05f && predAbsZ >= 0.05f) {
            current.faceWidth * (predAbsZ / baseAbsZ).coerceIn(0.85f, 1.15f)
        } else {
            current.faceWidth
        }

        return current.copy(
            timestampNs = renderTimestampNs,
            poseTimestampNs = current.poseTimestampNs,
            poseMatrix = predMatrix,
            translation = predT,
            rotation = predQ,
            scale = current.scale.clone(),
            yawDeg = euler[0],
            pitchDeg = euler[1],
            rollDeg = euler[2],
            faceWidth = adjustedFw
        )
    }

    /**
     * Converts the snapshot's dense-flow measurement into per-channel adaptive-cutoff speeds.
     *
     * Writes `out[0] = translation speed [m/s]` and `out[1] = rotation speed [quaternion units/s]`,
     * or [OneEuroFilter.NO_EXTERNAL_MOTION] in both slots when the measurement cannot be trusted.
     *
     * ## Unit conversion (validated, not copied)
     *
     * The field reports an isotropic magnitude in analysis-crop **height-normalised** units per
     * second (`FlowField.meanMagnitudeNormPerSec`). For a pinhole camera the world displacement per
     * such unit is `2 * |tz| * tan(fovY / 2)`, which is exactly the relation
     * `FacePoseAdapter.computeFaceWidth` uses (`wCam = 2 * |tz| * aspect / focalFactor`), with the
     * aspect handled by normalising on the vertical axis. That gives the *surface* speed in m/s —
     * the equivalent linear speed of the face as seen by the camera.
     *
     * - **Translation**: a face translating at `v` m/s produces surface flow `v`, so the speed maps
     *   directly into the translation filter's units (metres per second).
     * - **Rotation**: for a face of characteristic radius `r = faceWidth / 2`, a rotation rate `w`
     *   gives surface speed `v = w * r`, and a quaternion component changes at `~ w / 2`. Hence
     *   `dq/dt ~= v / faceWidth`. This is an approximation (it assumes a spherical face of radius
     *   `faceWidth/2`); it is documented as such rather than presented as a derivation.
     *
     * Known coupling: a pure translation also produces surface flow, so it raises the rotation
     * cutoff too. That only *reduces* smoothing on a channel whose value is not moving, so it
     * cannot introduce motion artifacts — but it does mean the rotation channel is slightly less
     * damped during pure translation.
     *
     * A deadband subtracts the flow noise floor so a stationary face sits at `minCutoff`.
     */
    private fun resolveFlowMotionSpeeds(
        snapshot: FaceGeometrySnapshot,
        tz: Float,
        timestampNs: Long,
        out: FloatArray
    ) {
        out[0] = OneEuroFilter.NO_EXTERNAL_MOTION
        out[1] = OneEuroFilter.NO_EXTERNAL_MOTION
        if (!isFlowMotionAdaptationEnabled) return
        val flow = snapshot.denseFlow ?: return
        if (!flow.isFreshFor(timestampNs, MAX_FLOW_AGE_NS)) return
        if (!flow.confidence.isFinite() || flow.confidence < MIN_FLOW_CONFIDENCE) return
        if (!flow.validFraction.isFinite() || flow.validFraction < MIN_FLOW_VALID_FRACTION) return
        val rate = flow.meanMagnitudeNormPerSec
        if (!rate.isFinite() || rate < 0f) return

        val fovYDeg = snapshot.projectionParams.fovYDeg.coerceIn(30f, 100f)
        val depth = abs(tz).coerceIn(MIN_DEPTH_M, MAX_DEPTH_M)
        val worldPerNormalisedHeight = 2f * depth * tan(fovYDeg * PI.toFloat() / 360f)
        val surfaceMps = (rate - FLOW_SPEED_DEADBAND_NORM_PER_SEC).coerceAtLeast(0f) * worldPerNormalisedHeight
        out[0] = surfaceMps.coerceAtMost(MAX_SURFACE_SPEED_MPS)

        val publishedWidth = latestStateRef.get().faceWidth
        val faceWidthM = when {
            !publishedWidth.isFinite() || publishedWidth <= 0f -> DEFAULT_FACE_WIDTH_M
            else -> publishedWidth.coerceIn(MIN_FACE_WIDTH_M, MAX_FACE_WIDTH_M)
        }
        out[1] = (surfaceMps / faceWidthM).coerceAtMost(MAX_ROTATION_SPEED_QUAT_PER_SEC)
    }

    private companion object {
        /** Below this flow confidence the filters use their raw-input-derivative fallback. */
        const val MIN_FLOW_CONFIDENCE = 0.35f

        /** Minimum fraction of ROI cells that produced a vector. */
        const val MIN_FLOW_VALID_FRACTION = 0.10f

        /** Frame-pair age above which flow is not the current frame's motion. */
        const val MAX_FLOW_AGE_NS = 100_000_000L

        /** Flow noise floor, in height-normalised units per second, removed before adaptation. */
        const val FLOW_SPEED_DEADBAND_NORM_PER_SEC = 0.02f

        const val MIN_DEPTH_M = 0.05f
        const val MAX_DEPTH_M = 10f
        const val MIN_FACE_WIDTH_M = 0.05f
        const val MAX_FACE_WIDTH_M = 0.60f
        const val DEFAULT_FACE_WIDTH_M = 0.14f

        /** Clamps keep a pathological flow reading from opening the cutoff to infinity. */
        const val MAX_SURFACE_SPEED_MPS = 5f
        const val MAX_ROTATION_SPEED_QUAT_PER_SEC = 20f
    }

    /**
     * Applies the region rigidity motion gate to a filtered pose.
     *
     * `pose_t = blend(pose_prev, pose_filtered, 1 - gateGain * gamma)`, which is the operator shape
     * of SIGA Eq. 10 / US12299905B2 PAGE 022 col 12: a large `gamma` (face near-still) holds the
     * pose close to its predecessor; a `gamma` approaching 0 (face moving fast) releases the clamp
     * entirely. Translation uses a lerp and rotation a slerp with hemisphere continuity.
     *
     * With [FaceRegionRigidity.gateGain] = 0, or with [isRegionRigidityEnabled] false, or with a
     * `null` [RegionRigidityState], this returns [filteredPose] **unchanged** (same instance).
     *
     * @param resetGateHistory true when a lifecycle discontinuity occurred, so the pose must not be
     *   blended across it. Mirrors the `resetVelocity` contract of [LatencyCompensator.update].
     */
    private fun applyRegionRigidityGate(
        filteredPose: PoseDecomposer.DecomposedPose,
        rigidity: RegionRigidityState?,
        resetGateHistory: Boolean
    ): PoseDecomposer.DecomposedPose {
        if (isRegionRigidityEnabled && rigidity != null && !resetGateHistory && hasGatePrevPose) {
            val blendNew = (1f - regionRigidity.gateGain * rigidity.gate).coerceIn(0f, 1f)
            if (blendNew < 1f) {
                val t = gateScratchTranslation
                val q = gateScratchRotation
                for (i in 0 until 3) {
                    t[i] = gatePrevTranslation[i] +
                        (filteredPose.translation[i] - gatePrevTranslation[i]) * blendNew
                }
                slerpInto(gatePrevRotation, filteredPose.rotation, blendNew, q)
                PoseDecomposer.quaternionToEulerDeg(q, gateEulerScratch)

                System.arraycopy(t, 0, gatePrevTranslation, 0, 3)
                System.arraycopy(q, 0, gatePrevRotation, 0, 4)
                hasGatePrevPose = true

                return PoseDecomposer.DecomposedPose(
                    translation = t,
                    rotation = q,
                    scale = filteredPose.scale,
                    yawDeg = gateEulerScratch[0],
                    pitchDeg = gateEulerScratch[1],
                    rollDeg = gateEulerScratch[2]
                )
            }
        }

        // Gate inactive: publish the filter output unchanged and re-anchor gate history on it.
        System.arraycopy(filteredPose.translation, 0, gatePrevTranslation, 0, 3)
        System.arraycopy(filteredPose.rotation, 0, gatePrevRotation, 0, 4)
        hasGatePrevPose = !resetGateHistory
        return filteredPose
    }

    /**
     * Spherical linear interpolation `a -> b` by [t] with hemisphere continuity, normalised on
     * output. Falls back to a normalised linear blend when the inputs are nearly parallel or
     * nearly anti-parallel, where the slerp weights are ill-conditioned.
     *
     * Kept private and local to this layer to match the existing convention that each engine
     * layer owns its own small quaternion routine (`LatencyCompensator` composes, `PoseDecomposer`
     * converts, `ModelRenderer` interpolates animation clips).
     */
    private fun slerpInto(a: FloatArray, b: FloatArray, t: Float, out: FloatArray) {
        var bx = b[0]
        var by = b[1]
        var bz = b[2]
        var bw = b[3]
        var dot = a[0] * bx + a[1] * by + a[2] * bz + a[3] * bw
        if (dot < 0f) {
            bx = -bx; by = -by; bz = -bz; bw = -bw
            dot = -dot
        }

        if (dot > 0.9995f) {
            out[0] = a[0] + (bx - a[0]) * t
            out[1] = a[1] + (by - a[1]) * t
            out[2] = a[2] + (bz - a[2]) * t
            out[3] = a[3] + (bw - a[3]) * t
        } else {
            val theta = acos(dot.coerceIn(-1f, 1f))
            val sinTheta = sin(theta)
            if (sinTheta < 1e-6f) {
                out[0] = a[0]; out[1] = a[1]; out[2] = a[2]; out[3] = a[3]
            } else {
                val wa = sin((1f - t) * theta) / sinTheta
                val wb = sin(t * theta) / sinTheta
                out[0] = a[0] * wa + bx * wb
                out[1] = a[1] * wa + by * wb
                out[2] = a[2] * wa + bz * wb
                out[3] = a[3] * wa + bw * wb
            }
        }

        val len = sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2] + out[3] * out[3])
        if (len > 1e-6f) {
            val inv = 1f / len
            out[0] *= inv; out[1] *= inv; out[2] *= inv; out[3] *= inv
        } else {
            out[0] = a[0]; out[1] = a[1]; out[2] = a[2]; out[3] = a[3]
        }
    }
}
