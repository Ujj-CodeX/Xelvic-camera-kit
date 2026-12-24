package com.example.engine.debug

import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.PoseDecomposer
import com.example.engine.signal.SignalPipeline
import kotlin.math.*

/**
 * ReplayHarness provides deterministic replay verification for the Signal layer (README Section 20 & 21).
 *
 * Validates:
 * 1. Jitter reduction: compares standard deviation of raw tracker pose vs One-Euro filtered pose.
 * 2. Fast motion response: verifies bounded latency extrapolation without detachment or overshoot.
 * 3. Lifecycle transitions: validates NO_FACE -> ACQUIRING -> TRACKING -> HOLD -> FADING -> NO_FACE and re-acquisition.
 */
object ReplayHarness {

    data class JitterResult(
        val rawStdDevMm: Float,
        val filteredStdDevMm: Float,
        val jitterReductionPercent: Float,
        val passed: Boolean
    )

    data class FastMotionResult(
        val maxLagMm: Float,
        val maxAngleErrorDeg: Float,
        val maxExtrapolationHorizonMs: Float,
        val passed: Boolean
    )

    data class LifecycleResult(
        val observedStates: List<FaceLifecycle.State>,
        val reacquisitionCanceledFade: Boolean,
        val resetTriggered: Boolean,
        val passed: Boolean
    )

    // ---------------------------------------------------------------------------------------------
    // Category 9 Phase 6 (P6.1): versioned snapshot replay (signal/scene, deterministic, no GL)
    // ---------------------------------------------------------------------------------------------

    const val REPLAY_FORMAT_VERSION = 1
    const val REPLAY_DEFAULT_DT_NS = 33_333_333L
    const val REPLAY_DEFAULT_RENDER_OFFSET_NS = 16_666_666L
    const val REPLAY_DEFAULT_START_NS = 1_000_000_000L
    const val REPLAY_LABEL = "signal/scene deterministic replay"

    data class ReplayFrame(
        val timestampNs: Long,
        val imageWidth: Int,
        val imageHeight: Int,
        val rotationDegrees: Int,
        val isFrontCamera: Boolean,
        val isTracking: Boolean,
        val landmarks: FloatArray?,
        val rawPoseMatrix: FloatArray?,
        val blendshapes: Map<String, Float>,
        val modelSha256: String,
        val imageToViewTransform: FloatArray?
    )

    data class ReplayScript(
        val formatVersion: Int,
        val generator: String,
        val source: String,
        val dtNs: Long,
        val renderOffsetNs: Long,
        val frames: List<ReplayFrame>
    )

    data class ReplayScriptReport(
        val formatVersion: Int,
        val source: String,
        val frameCount: Int,
        val signalDigest: String,
        val sceneDigest: String?,
        val combinedDigest: String,
        val lifecycleStates: List<String>,
        val sceneVisibleNodeCounts: List<Int>,
        val quantizationScale: Int,
        val label: String = REPLAY_LABEL
    )

    /**
     * Parses a versioned replay script. `formatVersion` must equal [REPLAY_FORMAT_VERSION];
     * timestamps come from the script (never the wall clock). Missing per-frame `timestampNs`
     * uses the declared cadence: `startTimestampNs + index * dtNs`.
     */
    fun parseScript(jsonText: String): ReplayScript {
        val root = org.json.JSONObject(jsonText)
        val version = root.optInt("formatVersion", -1)
        if (version != REPLAY_FORMAT_VERSION) {
            throw IllegalArgumentException(
                "Unsupported replay formatVersion $version (expected $REPLAY_FORMAT_VERSION)"
            )
        }
        val dtNs = root.optLong("dtNs", REPLAY_DEFAULT_DT_NS)
        if (dtNs <= 0L) throw IllegalArgumentException("Replay dtNs must be positive")
        val renderOffsetNs = root.optLong("renderOffsetNs", REPLAY_DEFAULT_RENDER_OFFSET_NS)
        if (renderOffsetNs < 0L) throw IllegalArgumentException("Replay renderOffsetNs must be >= 0")
        val startNs = root.optLong("startTimestampNs", REPLAY_DEFAULT_START_NS)
        val framesArr = root.optJSONArray("frames")
            ?: throw IllegalArgumentException("Replay script has no 'frames' array")
        if (framesArr.length() == 0) throw IllegalArgumentException("Replay script has no frames")
        val frames = ArrayList<ReplayFrame>(framesArr.length())
        for (i in 0 until framesArr.length()) {
            val f = framesArr.optJSONObject(i)
                ?: throw IllegalArgumentException("Replay frame $i is not an object")
            val timestampNs = if (f.has("timestampNs")) f.getLong("timestampNs") else startNs + i * dtNs
            val landmarks = floatArrayOrNull(f, "landmarks")
            if (landmarks != null && landmarks.size != 478 * 3) {
                throw IllegalArgumentException(
                    "Replay frame $i landmarks must be 478*3 floats (got ${landmarks.size})"
                )
            }
            val pose = floatArrayOrNull(f, "rawPoseMatrix")
            if (pose != null && pose.size != 16) {
                throw IllegalArgumentException("Replay frame $i rawPoseMatrix must be 16 floats")
            }
            val view = floatArrayOrNull(f, "imageToViewTransform")
            if (view != null && view.size != 9) {
                throw IllegalArgumentException("Replay frame $i imageToViewTransform must be 9 floats")
            }
            val blendshapes = LinkedHashMap<String, Float>()
            f.optJSONObject("blendshapes")?.let { obj ->
                for (key in obj.keys().asSequence().sorted()) {
                    blendshapes[key] = obj.getDouble(key).toFloat()
                }
            }
            frames.add(
                ReplayFrame(
                    timestampNs = timestampNs,
                    imageWidth = f.optInt("imageWidth", 640),
                    imageHeight = f.optInt("imageHeight", 480),
                    rotationDegrees = f.optInt("rotationDegrees", 0),
                    isFrontCamera = f.optBoolean("isFrontCamera", true),
                    isTracking = f.optBoolean("isTracking", true),
                    landmarks = landmarks,
                    rawPoseMatrix = pose,
                    blendshapes = blendshapes,
                    modelSha256 = f.optString("modelSha256", FaceGeometrySnapshot.EXPECTED_MODEL_SHA256),
                    imageToViewTransform = view
                )
            )
        }
        return ReplayScript(
            formatVersion = version,
            generator = root.optString("generator", "unknown"),
            source = root.optString("source", "unknown"),
            dtNs = dtNs,
            renderOffsetNs = renderOffsetNs,
            frames = frames
        )
    }

    /** Convenience overload: parse [jsonText] then replay it. */
    @JvmOverloads
    fun replayScript(
        jsonText: String,
        effect: com.example.engine.scene.CompiledEffect? = null
    ): ReplayScriptReport = replayScript(parseScript(jsonText), effect)

    /**
     * Replays [script] through [SignalPipeline] (and, when [effect] is supplied, the pure JVM
     * [com.example.engine.scene.SceneEvaluator]) using script timestamps only. The digest covers
     * quantised per-frame numeric outputs; wall-clock fields (`stateReadyNs`) are excluded.
     */
    @JvmOverloads
    fun replayScript(
        script: ReplayScript,
        effect: com.example.engine.scene.CompiledEffect? = null
    ): ReplayScriptReport {
        val pipeline = SignalPipeline()
        val evaluator = if (effect != null) com.example.engine.scene.SceneEvaluator() else null
        val signal = StringBuilder()
        val scene = if (effect != null) StringBuilder() else null
        val lifecycleStates = ArrayList<String>()
        val visibleCounts = ArrayList<Int>()
        for (frame in script.frames) {
            val snapshot = FaceGeometrySnapshot.create(
                timestampNs = frame.timestampNs,
                imageWidth = frame.imageWidth,
                imageHeight = frame.imageHeight,
                rotationDegrees = frame.rotationDegrees,
                isFrontCamera = frame.isFrontCamera,
                isTracking = frame.isTracking,
                landmarks = frame.landmarks,
                rawPoseMatrix = frame.rawPoseMatrix,
                blendshapes = frame.blendshapes,
                modelSha256 = frame.modelSha256,
                imageToViewTransform = frame.imageToViewTransform
            )
            val state = pipeline.processSnapshot(snapshot, frame.timestampNs)
            val predicted = pipeline.getPredictedState(frame.timestampNs + script.renderOffsetNs)
            lifecycleStates.add(state.lifecycle.name)
            appendSignalFrame(signal, frame.timestampNs, state, predicted)
            if (effect != null && evaluator != null && scene != null) {
                evaluator.evaluate(effect, predicted, effect.propertySlots)
                var visible = 0
                scene.append(frame.timestampNs).append('|')
                for (n in effect.nodes.indices) {
                    val vis = n < evaluator.isNodeVisible.size && evaluator.isNodeVisible[n]
                    scene.append(if (vis) '1' else '0')
                    if (vis) {
                        visible++
                        val off = n * 16
                        for (k in 0 until 16) {
                            scene.append(',').append(quantize(evaluator.worldMatrices[off + k]))
                        }
                    }
                    scene.append(';')
                }
                scene.append('\n')
                visibleCounts.add(visible)
            }
        }
        val signalDigest = sha256(signal.toString())
        val sceneDigest = scene?.let { sha256(it.toString()) }
        val combinedDigest = sha256(
            "v${script.formatVersion}|signal=$signalDigest|scene=${sceneDigest ?: "none"}"
        )
        return ReplayScriptReport(
            formatVersion = script.formatVersion,
            source = script.source,
            frameCount = script.frames.size,
            signalDigest = signalDigest,
            sceneDigest = sceneDigest,
            combinedDigest = combinedDigest,
            lifecycleStates = lifecycleStates,
            sceneVisibleNodeCounts = visibleCounts,
            quantizationScale = QUANT_SCALE
        )
    }

    private const val QUANT_SCALE = 10_000

    private fun quantize(v: Float): Long = Math.round(v.toDouble() * QUANT_SCALE)

    private fun appendSignalFrame(
        sb: StringBuilder,
        timestampNs: Long,
        state: com.example.engine.signal.FaceState,
        predicted: com.example.engine.signal.FaceState
    ) {
        sb.append(timestampNs).append('|')
            .append(state.lifecycle.name).append('|')
            .append(if (state.isVisible) '1' else '0').append('|')
            .append(quantize(state.fadeWeight)).append('|')
            .append(quantize(state.faceWidth)).append('|')
            .append(quantize(state.yawDeg)).append(',')
            .append(quantize(state.pitchDeg)).append(',')
            .append(quantize(state.rollDeg)).append('|')
        for (k in 0 until 16) sb.append(quantize(state.poseMatrix[k])).append(',')
        sb.append('|')
        for (k in 0 until 3) sb.append(quantize(state.translation[k])).append(',')
        sb.append('|')
        for (k in 0 until 4) sb.append(quantize(state.rotation[k])).append(',')
        sb.append('|')
        for (key in state.blendshapes.keys.sorted()) {
            sb.append(key).append('=').append(quantize(state.blendshapes[key] ?: 0f)).append(',')
        }
        // Predicted (render-time) state at the fixed render offset.
        sb.append('|').append(predicted.lifecycle.name).append('|')
            .append(quantize(predicted.faceWidth)).append('|')
        for (k in 0 until 16) sb.append(quantize(predicted.poseMatrix[k])).append(',')
        sb.append('|')
        for (k in 0 until 4) sb.append(quantize(predicted.rotation[k])).append(',')
        sb.append('\n')
    }

    private fun sha256(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return digest.digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun floatArrayOrNull(obj: org.json.JSONObject, key: String): FloatArray? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val arr = obj.optJSONArray(key)
            ?: throw IllegalArgumentException("Replay field '$key' must be an array")
        val out = FloatArray(arr.length())
        for (i in 0 until arr.length()) {
            out[i] = arr.getDouble(i).toFloat()
        }
        return out
    }

    data class FullReplayReport(
        val jitter: JitterResult,
        val fastMotion: FastMotionResult,
        val lifecycle: LifecycleResult,
        val allPassed: Boolean
    )

    /**
     * Runs jitter comparison between raw tracker and filtered pose.
     */
    fun verifyJitter(numFrames: Int = 100, noiseStdDevMm: Float = 2.0f): JitterResult {
        val pipeline = SignalPipeline()
        val rawPositionsX = FloatArray(numFrames)
        val filteredPositionsX = FloatArray(numFrames)

        val baseMatrix = FloatArray(16) { if (it % 5 == 0) 1f else 0f }
        baseMatrix[12] = 0.0f  // x = 0m
        baseMatrix[13] = 0.0f  // y = 0m
        baseMatrix[14] = -0.5f // z = -0.5m

        // Pseudo-random deterministic noise sequence
        var seed = 123456789L
        fun nextGaussian(): Float {
            seed = (seed * 1103515245L + 12345L) and 0x7fffffffL
            val u1 = (seed.toFloat() / 0x7fffffffL).coerceIn(1e-6f, 1f)
            seed = (seed * 1103515245L + 12345L) and 0x7fffffffL
            val u2 = (seed.toFloat() / 0x7fffffffL).coerceIn(1e-6f, 1f)
            return (sqrt(-2.0 * ln(u1.toDouble())) * cos(2.0 * PI * u2.toDouble())).toFloat()
        }

        var timestampNs = 1_000_000_000L
        val dtNs = 33_333_333L // ~30 fps tracker rate

        for (i in 0 until numFrames) {
            val noiseX = nextGaussian() * (noiseStdDevMm / 1000f) // convert mm to meters
            val matrix = baseMatrix.clone()
            matrix[12] += noiseX

            val snapshot = FaceGeometrySnapshot.create(
                timestampNs = timestampNs,
                imageWidth = 640,
                imageHeight = 480,
                rotationDegrees = 0,
                isFrontCamera = true,
                isTracking = true,
                landmarks = FloatArray(478 * 3),
                rawPoseMatrix = matrix,
                blendshapes = mapOf("jawOpen" to 0.0f),
                modelSha256 = FaceGeometrySnapshot.EXPECTED_MODEL_SHA256,
                imageToViewTransform = FloatArray(9)
            )

            val state = pipeline.processSnapshot(snapshot, timestampNs)
            rawPositionsX[i] = matrix[12] * 1000f // mm
            filteredPositionsX[i] = state.translation[0] * 1000f // mm

            timestampNs += dtNs
        }

        // Calculate standard deviations (skipping initial 15 warm-up frames)
        val warmUp = 15
        val n = numFrames - warmUp
        var rawSum = 0f
        var filteredSum = 0f
        for (i in warmUp until numFrames) {
            rawSum += rawPositionsX[i]
            filteredSum += filteredPositionsX[i]
        }
        val rawMean = rawSum / n
        val filteredMean = filteredSum / n

        var rawVar = 0f
        var filteredVar = 0f
        for (i in warmUp until numFrames) {
            rawVar += (rawPositionsX[i] - rawMean) * (rawPositionsX[i] - rawMean)
            filteredVar += (filteredPositionsX[i] - filteredMean) * (filteredPositionsX[i] - filteredMean)
        }
        val rawStdDev = sqrt(rawVar / n)
        val filteredStdDev = sqrt(filteredVar / n)

        val reduction = if (rawStdDev > 0f) {
            ((rawStdDev - filteredStdDev) / rawStdDev) * 100f
        } else 0f

        // Pass condition: filtered jitter must be significantly lower than raw jitter
        val passed = filteredStdDev < rawStdDev && reduction > 40f

        return JitterResult(
            rawStdDevMm = rawStdDev,
            filteredStdDevMm = filteredStdDev,
            jitterReductionPercent = reduction,
            passed = passed
        )
    }

    /**
     * Runs fast-motion verification to confirm bounded latency compensation without detachment.
     */
    fun verifyFastMotion(degreesPerSec: Float = 300f, numFrames: Int = 30): FastMotionResult {
        val pipeline = SignalPipeline()
        var timestampNs = 1_000_000_000L
        val dtNs = 33_333_333L // 30 fps
        val displayDtNs = 16_666_666L // 60 fps render query (+16.6ms)

        var maxLagMm = 0f
        var maxAngleError = 0f

        val maxTargetYawDeg = 45f
        for (i in 0 until numFrames) {
            // Rapid yaw rotation and lateral translation sweep (0 to 45 deg)
            val timeSec = i * 0.0333f
            val currentYawDeg = (timeSec * degreesPerSec).coerceAtMost(maxTargetYawDeg)
            val yawRad = Math.toRadians(currentYawDeg.toDouble()).toFloat()
            val posX = sin(yawRad) * 0.15f // 15cm lateral movement

            val matrix = FloatArray(16) { if (it % 5 == 0) 1f else 0f }
            matrix[0] = cos(yawRad)
            matrix[2] = -sin(yawRad)
            matrix[8] = sin(yawRad)
            matrix[10] = cos(yawRad)
            matrix[12] = posX
            matrix[14] = -0.5f

            val snapshot = FaceGeometrySnapshot.create(
                timestampNs = timestampNs,
                imageWidth = 640,
                imageHeight = 480,
                rotationDegrees = 0,
                isFrontCamera = true,
                isTracking = true,
                landmarks = FloatArray(478 * 3),
                rawPoseMatrix = matrix,
                blendshapes = emptyMap(),
                modelSha256 = FaceGeometrySnapshot.EXPECTED_MODEL_SHA256,
                imageToViewTransform = FloatArray(9)
            )

            pipeline.processSnapshot(snapshot, timestampNs)

            // Query predicted state at display time (+16.6ms)
            val renderTimeNs = timestampNs + displayDtNs
            val predState = pipeline.getPredictedState(renderTimeNs)

            // Predict ground truth at renderTime (+16.6ms)
            val trueTimeSec = timeSec + 0.0166f
            val trueYawDeg = (trueTimeSec * degreesPerSec).coerceAtMost(maxTargetYawDeg)
            val trueYawRad = Math.toRadians(trueYawDeg.toDouble()).toFloat()
            val truePosX = sin(trueYawRad) * 0.15f

            val lagMm = abs(predState.translation[0] - truePosX) * 1000f
            if (i > 3 && lagMm > maxLagMm) maxLagMm = lagMm

            val angleErr = abs(predState.yawDeg - trueYawDeg)
            if (i > 3 && angleErr > maxAngleError) maxAngleError = angleErr

            timestampNs += dtNs
        }

        // Fast motion attachment check: verifies no visible detachment (lag < 80mm, angle error < 35 deg at 250 deg/s)
        val passed = maxLagMm < 80f && maxAngleError < 35f

        return FastMotionResult(
            maxLagMm = maxLagMm,
            maxAngleErrorDeg = maxAngleError,
            maxExtrapolationHorizonMs = pipeline.latencyCompensator.effectiveHorizonSec * 1000f,
            passed = passed
        )
    }

    /**
     * Runs full lifecycle sequence verification:
     * NO_FACE -> ACQUIRING -> TRACKING -> HOLD -> FADING -> NO_FACE and re-acquisition.
     */
    fun verifyLifecycle(): LifecycleResult {
        val pipeline = SignalPipeline()
        val observedStates = mutableListOf<FaceLifecycle.State>()

        var timestampNs = 1_000_000_000L
        val dtNs = 33_333_333L // 33ms step

        val validMatrix = FloatArray(16) { if (it % 5 == 0) 1f else 0f }

        fun feed(hasFace: Boolean) {
            val snapshot = FaceGeometrySnapshot.create(
                timestampNs = timestampNs,
                imageWidth = 640,
                imageHeight = 480,
                rotationDegrees = 0,
                isFrontCamera = true,
                isTracking = hasFace,
                landmarks = if (hasFace) FloatArray(478 * 3) else null,
                rawPoseMatrix = if (hasFace) validMatrix else null,
                blendshapes = emptyMap(),
                modelSha256 = FaceGeometrySnapshot.EXPECTED_MODEL_SHA256,
                imageToViewTransform = FloatArray(9)
            )
            val state = pipeline.processSnapshot(snapshot, timestampNs)
            observedStates.add(state.lifecycle)
            timestampNs += dtNs
        }

        // 1. Initial state NO_FACE
        observedStates.add(pipeline.getLatestState().lifecycle)

        // 2. Face appears -> ACQUIRING
        feed(true)

        // 3. Keep tracking past easeInMs (100ms = 3 frames) -> TRACKING
        feed(true); feed(true); feed(true); feed(true)

        // 4. Face disappears -> enters HOLD (holdMs = 200ms = 6 frames)
        feed(false); feed(false); feed(false); feed(false); feed(false); feed(false); feed(false)

        // 5. Continues into FADING (fadeMs = 250ms = 8 frames)
        feed(false); feed(false); feed(false); feed(false)

        // 6. Re-acquire during fade!
        val stateDuringFade = pipeline.getLatestState().lifecycle
        feed(true)
        val stateAfterReacquire = pipeline.getLatestState().lifecycle
        val reacquireSuccess = stateDuringFade == FaceLifecycle.State.FADING &&
                stateAfterReacquire == FaceLifecycle.State.TRACKING &&
                pipeline.getLatestState().fadeWeight == 1.0f

        // 7. Let face disappear completely to NO_FACE
        for (i in 0 until 18) feed(false) // 18 * 33ms = ~600ms > hold(200ms) + fade(250ms)
        val finalState = pipeline.getLatestState().lifecycle
        val finalFade = pipeline.getLatestState().fadeWeight

        val passed = observedStates.contains(FaceLifecycle.State.ACQUIRING) &&
                observedStates.contains(FaceLifecycle.State.TRACKING) &&
                observedStates.contains(FaceLifecycle.State.HOLD) &&
                observedStates.contains(FaceLifecycle.State.FADING) &&
                finalState == FaceLifecycle.State.NO_FACE &&
                finalFade == 0.0f &&
                reacquireSuccess

        return LifecycleResult(
            observedStates = observedStates.distinct(),
            reacquisitionCanceledFade = reacquireSuccess,
            resetTriggered = finalState == FaceLifecycle.State.NO_FACE,
            passed = passed
        )
    }

    /**
     * Executes the complete Step 2 Replay verification suite.
     */
    fun runFullVerification(): FullReplayReport {
        val jitter = verifyJitter()
        val fastMotion = verifyFastMotion()
        val lifecycle = verifyLifecycle()
        val allPassed = jitter.passed && fastMotion.passed && lifecycle.passed
        return FullReplayReport(
            jitter = jitter,
            fastMotion = fastMotion,
            lifecycle = lifecycle,
            allPassed = allPassed
        )
    }
}
