package com.example.engine.perception

import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.ThermalMonitor

/**
 * XACA X5.2 — independent TrackingPolicy.
 *
 * Owns tracker cadence and analysis-resolution state and policy inputs independently from the
 * visual quality ladder. This is a mechanical extraction of the existing governor policy:
 * thresholds, ladder order, warm-up gating and the 15–30 Hz / analysis-floor bounds are unchanged.
 * Prediction, smoothing and MediaPipe two-face contracts are untouched.
 *
 * Inputs consumed (existing measured evidence only): camera arrival rate, measured tracker rate,
 * result age at render, conversion + inference cost, and the fresh bottleneck cause.
 */
class TrackingPolicy(
    startingAnalysisSizePx: Int,
    initialMinAnalysisLongEdgePx: Int = PerformanceGovernor.DEFAULT_MIN_ANALYSIS_LONG_EDGE_PX,
    enableTrackerCostThrottle: Boolean = false
) {
    companion object {
        const val MAX_TRACKER_CADENCE_HZ = PerformanceGovernor.MAX_TRACKER_CADENCE_HZ
        const val MID_TRACKER_CADENCE_HZ = PerformanceGovernor.MID_TRACKER_CADENCE_HZ
        const val LOW_MID_TRACKER_CADENCE_HZ = PerformanceGovernor.LOW_MID_TRACKER_CADENCE_HZ
        const val MIN_TRACKER_CADENCE_HZ = PerformanceGovernor.MIN_TRACKER_CADENCE_HZ
        const val ANALYSIS_SIZE_HIGH_PX = PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX
        const val ANALYSIS_SIZE_MED_PX = PerformanceGovernor.ANALYSIS_SIZE_MED_PX
        const val ANALYSIS_SIZE_LOW_PX = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
        const val ANALYSIS_SIZE_IRIS_DEFAULT_PX = PerformanceGovernor.ANALYSIS_SIZE_IRIS_DEFAULT_PX
        const val MAX_ACCEPTABLE_RESULT_AGE_MS = PerformanceGovernor.MAX_ACCEPTABLE_RESULT_AGE_MS
        const val MAX_ACCEPTABLE_TRACKER_COST_MS = PerformanceGovernor.MAX_ACCEPTABLE_TRACKER_COST_MS
    }

    /** Configurable analysis floor; target analysis size never drops below it. */
    var minAnalysisLongEdgePx: Int =
        initialMinAnalysisLongEdgePx.coerceIn(ANALYSIS_SIZE_LOW_PX, 640)
        set(value) {
            field = value.coerceIn(ANALYSIS_SIZE_LOW_PX, 640)
            if (targetAnalysisSizePx < field) targetAnalysisSizePx = field
        }

    @Volatile
    var targetTrackerCadenceHz: Int = MAX_TRACKER_CADENCE_HZ
        private set

    @Volatile
    var targetAnalysisSizePx: Int = startingAnalysisSizePx.coerceAtLeast(minAnalysisLongEdgePx)
        private set

    @Volatile
    var irisAnalysisSizePx: Int = ANALYSIS_SIZE_IRIS_DEFAULT_PX
        private set

    @Volatile
    var isIrisTrackingRequired: Boolean = false
        private set

    var enableTrackerCostThrottle: Boolean = enableTrackerCostThrottle

    // Measured inputs (existing telemetry; no new sampling).
    @Volatile
    var observedTrackerRateHz: Float = MAX_TRACKER_CADENCE_HZ.toFloat()
        private set

    @Volatile
    var cameraArrivalRateHz: Float = 0f
        private set

    @Volatile
    var resultAgeMs: Float = 0f
        private set

    @Volatile
    var conversionMs: Float = 0f
        private set

    @Volatile
    var inferenceMs: Float = 0f
        private set

    @Volatile
    var lastBottleneck: PerformanceGovernor.LoadCause = PerformanceGovernor.LoadCause.UNKNOWN
        private set

    var onTransition: ((String) -> Unit)? = null

    fun updateTrackerTelemetry(
        rateHz: Float,
        ageAtRenderMs: Float,
        conversionMs: Float,
        inferenceMs: Float,
        cameraArrivalRateHz: Float,
        inWarmup: Boolean
    ) {
        observedTrackerRateHz = rateHz.coerceAtLeast(0f)
        if (cameraArrivalRateHz.isFinite() && cameraArrivalRateHz >= 0f) {
            this.cameraArrivalRateHz = cameraArrivalRateHz
        }
        if (!inWarmup) {
            resultAgeMs = ageAtRenderMs.coerceAtLeast(0f)
            this.conversionMs = conversionMs.coerceAtLeast(0f)
            this.inferenceMs = inferenceMs.coerceAtLeast(0f)
        }
    }

    fun updateFrameTelemetry(
        currentTrackerHz: Float,
        ageAtRenderMs: Float,
        conversionMs: Float,
        inferenceMs: Float,
        inWarmup: Boolean
    ) {
        observedTrackerRateHz = currentTrackerHz.coerceAtLeast(0f)
        if (!inWarmup) {
            resultAgeMs = if (ageAtRenderMs.isFinite() && ageAtRenderMs >= 0f) ageAtRenderMs else 0f
            this.conversionMs = if (conversionMs.isFinite() && conversionMs >= 0f) conversionMs else 0f
            this.inferenceMs = if (inferenceMs.isFinite() && inferenceMs >= 0f) inferenceMs else 0f
        }
    }

    fun resetSession(defaultAnalysisSizePx: Int) {
        targetTrackerCadenceHz = MAX_TRACKER_CADENCE_HZ
        val defaultSizePx = if (isIrisTrackingRequired) irisAnalysisSizePx else defaultAnalysisSizePx
        targetAnalysisSizePx = defaultSizePx.coerceAtLeast(minAnalysisLongEdgePx)
        resultAgeMs = 0f
        conversionMs = 0f
        inferenceMs = 0f
    }

    fun highAnalysisPx(): Int {
        val baseHighPx = if (isIrisTrackingRequired) irisAnalysisSizePx else ANALYSIS_SIZE_HIGH_PX
        return maxOf(baseHighPx, minAnalysisLongEdgePx)
    }

    fun isAtMaxQuality(): Boolean =
        targetAnalysisSizePx >= highAnalysisPx() &&
            targetTrackerCadenceHz >= MAX_TRACKER_CADENCE_HZ

    /** Existing opt-in tracker-cost throttle rule (disabled by default). */
    fun isTrackerCostOverloaded(inWarmup: Boolean): Boolean {
        val trackerCostMs = conversionMs + inferenceMs
        return enableTrackerCostThrottle &&
            !inWarmup &&
            resultAgeMs > MAX_ACCEPTABLE_RESULT_AGE_MS &&
            trackerCostMs > MAX_ACCEPTABLE_TRACKER_COST_MS &&
            (targetTrackerCadenceHz > MIN_TRACKER_CADENCE_HZ ||
                targetAnalysisSizePx > minAnalysisLongEdgePx)
    }

    /**
     * Tracker steps run only when tracker/CPU contention is demonstrated, and never on a
     * GPU-only bottleneck (fresh GPU_BOUND is explicitly excluded even if cost is high).
     */
    fun shouldTakeTrackerStep(
        loadCause: PerformanceGovernor.LoadCause,
        trackerCostOverloaded: Boolean
    ): Boolean {
        lastBottleneck = loadCause
        if (loadCause == PerformanceGovernor.LoadCause.GPU_BOUND) return false
        return loadCause == PerformanceGovernor.LoadCause.CPU_BOUND ||
            loadCause == PerformanceGovernor.LoadCause.TRACKER_WAIT ||
            trackerCostOverloaded
    }

    fun degradeCadenceOneStep(): Boolean {
        if (targetTrackerCadenceHz <= MIN_TRACKER_CADENCE_HZ) return false
        targetTrackerCadenceHz = when {
            targetTrackerCadenceHz > MID_TRACKER_CADENCE_HZ -> MID_TRACKER_CADENCE_HZ
            targetTrackerCadenceHz > LOW_MID_TRACKER_CADENCE_HZ -> LOW_MID_TRACKER_CADENCE_HZ
            else -> MIN_TRACKER_CADENCE_HZ
        }.coerceAtLeast(MIN_TRACKER_CADENCE_HZ)
        return true
    }

    fun degradeAnalysisOneStep(): Boolean {
        val floorPx = minAnalysisLongEdgePx.coerceAtLeast(ANALYSIS_SIZE_LOW_PX)
        if (targetAnalysisSizePx <= floorPx) return false
        targetAnalysisSizePx = if (targetAnalysisSizePx > ANALYSIS_SIZE_MED_PX && ANALYSIS_SIZE_MED_PX >= floorPx) {
            ANALYSIS_SIZE_MED_PX
        } else {
            floorPx
        }
        return true
    }

    /** Thermal floor safety clamp: 15 Hz cadence and the configured analysis floor. */
    fun applySafetyFloor(): Boolean {
        var changed = false
        if (targetTrackerCadenceHz > MIN_TRACKER_CADENCE_HZ) {
            targetTrackerCadenceHz = MIN_TRACKER_CADENCE_HZ
            changed = true
        }
        val floorPx = minAnalysisLongEdgePx.coerceAtLeast(ANALYSIS_SIZE_LOW_PX)
        if (targetAnalysisSizePx > floorPx) {
            targetAnalysisSizePx = floorPx
            changed = true
        }
        return changed
    }

    fun promoteAnalysisOneStep(highPx: Int): Boolean {
        if (targetAnalysisSizePx >= highPx) return false
        targetAnalysisSizePx = when {
            targetAnalysisSizePx < ANALYSIS_SIZE_MED_PX && ANALYSIS_SIZE_MED_PX < highPx -> ANALYSIS_SIZE_MED_PX
            targetAnalysisSizePx < ANALYSIS_SIZE_HIGH_PX && ANALYSIS_SIZE_HIGH_PX < highPx -> ANALYSIS_SIZE_HIGH_PX
            targetAnalysisSizePx < ANALYSIS_SIZE_IRIS_DEFAULT_PX && ANALYSIS_SIZE_IRIS_DEFAULT_PX < highPx ->
                ANALYSIS_SIZE_IRIS_DEFAULT_PX
            else -> highPx
        }
        return true
    }

    fun promoteCadenceOneStep(): Boolean {
        if (targetTrackerCadenceHz >= MAX_TRACKER_CADENCE_HZ) return false
        targetTrackerCadenceHz = when {
            targetTrackerCadenceHz < LOW_MID_TRACKER_CADENCE_HZ -> LOW_MID_TRACKER_CADENCE_HZ
            targetTrackerCadenceHz < MID_TRACKER_CADENCE_HZ -> MID_TRACKER_CADENCE_HZ
            else -> MAX_TRACKER_CADENCE_HZ
        }.coerceAtMost(MAX_TRACKER_CADENCE_HZ)
        return true
    }

    fun setFilterIrisRequirement(
        requiresIris: Boolean,
        thermalStatus: Int,
        @Suppress("UNUSED_PARAMETER") nowMs: Long = System.currentTimeMillis()
    ) {
        val changed = (isIrisTrackingRequired != requiresIris)
        isIrisTrackingRequired = requiresIris
        if (requiresIris) {
            val desiredPx = maxOf(irisAnalysisSizePx, minAnalysisLongEdgePx)
            if (thermalStatus < ThermalMonitor.THERMAL_STATUS_SEVERE && targetAnalysisSizePx < desiredPx) {
                targetAnalysisSizePx = desiredPx
                if (changed) onTransition?.invoke("iris:on(${targetAnalysisSizePx}px)")
            }
        } else {
            val nonIrisCeilingPx = maxOf(ANALYSIS_SIZE_HIGH_PX, minAnalysisLongEdgePx)
            if (targetAnalysisSizePx > nonIrisCeilingPx) {
                targetAnalysisSizePx = nonIrisCeilingPx
                if (changed) onTransition?.invoke("iris:off(${targetAnalysisSizePx}px)")
            }
        }
    }

    fun setConfiguredIrisAnalysisSizePx(
        sizePx: Int,
        thermalStatus: Int,
        @Suppress("UNUSED_PARAMETER") nowMs: Long = System.currentTimeMillis()
    ): Int {
        val snapped = when {
            sizePx <= 320 -> 320
            sizePx >= 640 -> 640
            else -> 480
        }
        irisAnalysisSizePx = snapped
        if (isIrisTrackingRequired && thermalStatus < ThermalMonitor.THERMAL_STATUS_SEVERE) {
            targetAnalysisSizePx = maxOf(snapped, minAnalysisLongEdgePx)
            onTransition?.invoke("irisSize:${targetAnalysisSizePx}px")
        }
        return irisAnalysisSizePx
    }

    fun cycleConfiguredIrisAnalysisSizePx(
        thermalStatus: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val next = when (irisAnalysisSizePx) {
            320 -> 480
            480 -> 640
            else -> 320
        }
        return setConfiguredIrisAnalysisSizePx(next, thermalStatus, nowMs)
    }
}
