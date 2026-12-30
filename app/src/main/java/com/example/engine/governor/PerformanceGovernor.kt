package com.example.engine.governor

import android.content.Context
import android.util.Log
import com.example.engine.capability.ExecutionPlan
import com.example.engine.perception.TrackingPolicy
import com.example.engine.runtime.RuntimeControlState
import com.example.engine.runtime.RuntimePerformanceController
import com.example.engine.runtime.RuntimePerformanceEvidence
import com.example.engine.runtime.SafetyController
import java.util.Locale

/**
 * PerformanceGovernor (XACA A01 — Safety, Tracking, Warm-Up, and Certified Runtime Controls):
 *
 * Coordinates independent runtime policies without altering authored filter appearance:
 * - [trackingPolicy]: tracker cadence (`15..30 Hz`) and analysis resolution under demonstrated
 *   CPU/tracker contention or thermal safety steps.
 * - [safetyController] + [thermalMonitor]: thermal status/action level (`NONE`, `GRADED`, `HEAVY`,
 *   `FLOOR`, `SUSPEND`), emergency workload suspension latch, and memory-pressure trim callbacks.
 * - [runtimePerformanceController]: bounded, hysteresis-controlled activation/recovery of
 *   engine-certified same-look controls declared on the active [ExecutionPlan].
 * - Warm-up guard (`warmupResourceReady` + safety cap) and display-capped frame-budget telemetry.
 *
 * Legacy Tier A/B/C appearance selection, `activeTier`, `tierOverrides`, `minTier`, and runtime
 * visual degradation (AA/OIT/texture/occluder/preview) are permanently retired.
 */
class PerformanceGovernor @JvmOverloads constructor(
    context: Context? = null,
    val isLowEndDevice: Boolean = ThermalMonitor.detectLowEndDevice(context),
    val thermalMonitor: ThermalMonitor = ThermalMonitor(context),
    minAnalysisLongEdgePx: Int = DEFAULT_MIN_ANALYSIS_LONG_EDGE_PX,
    enableTrackerCostThrottle: Boolean = false
) {

    internal val appContext: Context? = context?.applicationContext ?: context

    /** X5.2: independent safety state/actions (thermal, memory, emergency suspension). */
    val safetyController = SafetyController(thermalMonitor)

    /** X5.4: bounded certified runtime performance controls owned by the active ExecutionPlan. */
    val runtimePerformanceController = RuntimePerformanceController()

    /**
     * Thermal safety action level derived from Android thermal status:
     * - [GRADED] — MODERATE: tracker step under demonstrated contention.
     * - [HEAVY] — SEVERE: tracker cadence/analysis safety step only (no visual change).
     * - [FLOOR] — CRITICAL: tracker safety floor applied once (no visual change).
     * - [SUSPEND] — EMERGENCY/SHUTDOWN: safety floor plus immediate workload suspension latch.
     */
    enum class ThermalActionLevel { NONE, GRADED, HEAVY, FLOOR, SUSPEND }

    enum class DegradationStep {
        NONE,
        TRACKER_CADENCE_AND_ANALYSIS_SIZE,
        THERMAL_FLOOR
    }

    /** Bottleneck cause reported by frame telemetry attribution. */
    enum class LoadCause { UNKNOWN, GPU_BOUND, CPU_BOUND, TRACKER_WAIT, PRESENT_LIMITED }

    companion object {
        private const val TAG = "PerformanceGovernor"

        const val DWELL_WINDOW_MS = 3000L
        const val DEMOTE_DELAY_MS = 1500L
        const val PROMOTE_HEADROOM_MS = 3000L
        const val MAX_P95_MS = 40.0f
        const val HEADROOM_P95_MS = 34.0f

        val PROMOTE_BACKOFF_SCHEDULE_MS = longArrayOf(3000L, 6000L, 12000L, 30000L)
        const val BACKOFF_RESET_STABLE_MS = 60000L

        const val WARMUP_DEFAULT_DURATION_MS = 3000L
        const val WARMUP_GPU_DELEGATE_DURATION_MS = 5000L
        const val WARMUP_SINGLE_HITCH_THRESHOLD_MS = 100.0f

        const val MAX_TRACKER_CADENCE_HZ = 30
        const val MID_TRACKER_CADENCE_HZ = 24
        const val LOW_MID_TRACKER_CADENCE_HZ = 20
        const val MIN_TRACKER_CADENCE_HZ = 15

        const val ANALYSIS_SIZE_IRIS_MAX_PX = 640
        const val ANALYSIS_SIZE_IRIS_DEFAULT_PX = 480
        const val ANALYSIS_SIZE_HIGH_PX = 320
        const val ANALYSIS_SIZE_MED_PX = 256
        const val ANALYSIS_SIZE_LOW_PX = 224
        val SUPPORTED_IRIS_ANALYSIS_SIZES = intArrayOf(320, 480, 640)

        const val DEFAULT_MIN_ANALYSIS_LONG_EDGE_PX = ANALYSIS_SIZE_HIGH_PX

        const val MAX_ACCEPTABLE_RESULT_AGE_MS = 120.0f
        const val MAX_ACCEPTABLE_TRACKER_COST_MS = 33.3f

        const val MIN_FRAME_BUDGET_MS = 16.0f
        const val CADENCE_BUDGET_MARGIN = 1.10f
        const val CADENCE_HEADROOM_MARGIN = 1.02f
        const val DISPLAY_CAP_LOW_CADENCE_MS = 25.0f
        const val DISPLAY_CAP_P95_TOLERANCE = 1.05f
        const val ATTRIBUTION_FRESHNESS_MS = 3_000L
        private const val CADENCE_DEADBAND_MS = 1.0f
        const val OVERLOAD_CADENCE_MULTIPLIER = 1.9f
        const val SWITCH_URGENCY_WINDOW_MS = 3000L

        private const val WINDOW_SIZE = 60
    }

    var dwellWindowMs: Long = DWELL_WINDOW_MS
    var demoteDelayMs: Long = DEMOTE_DELAY_MS
    var promoteHeadroomMs: Long = PROMOTE_HEADROOM_MS

    @Volatile
    var maxFrameP95Ms: Float = MAX_P95_MS
        private set

    @Volatile
    var headroomFrameP95Ms: Float = HEADROOM_P95_MS
        private set

    var backoffResetStableMs: Long = BACKOFF_RESET_STABLE_MS

    @Volatile
    var packageMaxFrameMsP95: Float? = null
        private set

    @Volatile
    var displayCadenceMs: Float = Float.NaN
        private set

    private var displayCapVerdict: Boolean = false
    private var displayCapEvidenceCadenceMs: Float = Float.NaN
    private var displayCapEvidenceAtMs: Long = Long.MIN_VALUE

    private var attributionCause: LoadCause = LoadCause.UNKNOWN
    private var attributionGeneration: Long = -1L

    @Volatile
    var sessionGeneration: Long = 0L
        private set

    private var carriedUrgencyUntilMs: Long = 0L
    private var carriedUrgencyCreditMs: Long = 0L

    @Volatile
    var frameP95SuppressedByDisplayCap: Boolean = false
        private set

    private val initialMinAnalysisLongEdgePx: Int =
        minAnalysisLongEdgePx.coerceIn(ANALYSIS_SIZE_LOW_PX, 640)

    var minAnalysisLongEdgePx: Int
        get() = trackingPolicy.minAnalysisLongEdgePx
        set(value) {
            trackingPolicy.minAnalysisLongEdgePx = value
        }

    val irisAnalysisSizePx: Int
        get() = trackingPolicy.irisAnalysisSizePx

    val isIrisTrackingRequired: Boolean
        get() = trackingPolicy.isIrisTrackingRequired

    /**
     * Non-tier device capability facts used for initial tracker analysis sizing and diagnostics.
     */
    data class DeviceCapability(
        val isLowEndDevice: Boolean,
        val startingAnalysisSizePx: Int,
        val gpuClass: DeviceProfile.GpuClass = DeviceProfile.GpuClass.UNKNOWN
    )

    @Volatile
    var capability: DeviceCapability = DeviceCapability(
        isLowEndDevice = isLowEndDevice,
        startingAnalysisSizePx = if (isLowEndDevice) ANALYSIS_SIZE_LOW_PX else ANALYSIS_SIZE_HIGH_PX
    )
        private set

    /** X5.2: independent tracker cadence/analysis policy. */
    val trackingPolicy: TrackingPolicy = TrackingPolicy(
        startingAnalysisSizePx = capability.startingAnalysisSizePx,
        initialMinAnalysisLongEdgePx = initialMinAnalysisLongEdgePx,
        enableTrackerCostThrottle = enableTrackerCostThrottle
    )

    init {
        trackingPolicy.onTransition = { reason -> recordTransitionReason(reason) }
    }

    val targetTrackerCadenceHz: Int
        get() = trackingPolicy.targetTrackerCadenceHz

    val targetAnalysisSizePx: Int
        get() = trackingPolicy.targetAnalysisSizePx

    var enableTrackerCostThrottle: Boolean
        get() = trackingPolicy.enableTrackerCostThrottle
        set(value) {
            trackingPolicy.enableTrackerCostThrottle = value
        }

    /** X5.4: bind the active immutable ExecutionPlan for certified runtime controls. */
    fun setRuntimeControlPlan(plan: ExecutionPlan?) {
        runtimePerformanceController.setPlan(plan)
    }

    /** X5.4: current certified runtime control state for [plan] (null when not the active plan). */
    fun runtimeControlStateFor(plan: ExecutionPlan?): RuntimeControlState? =
        runtimePerformanceController.snapshotFor(plan)

    fun applyPackageFrameBudget(declaredMaxFrameMsP95: Float?) {
        val next = declaredMaxFrameMsP95?.takeIf { it.isFinite() && it > 0f }
        if (next == packageMaxFrameMsP95) return
        packageMaxFrameMsP95 = next
        refreshFrameBudget()
    }

    fun setDisplayCadenceMs(cadenceMs: Float) {
        val next = if (cadenceMs.isFinite() && cadenceMs > 0f) cadenceMs else Float.NaN
        val current = displayCadenceMs
        val unchanged = when {
            next.isNaN() && current.isNaN() -> true
            next.isNaN() || current.isNaN() -> false
            else -> kotlin.math.abs(next - current) < CADENCE_DEADBAND_MS
        }
        if (unchanged) return
        displayCadenceMs = next
        refreshFrameBudget()
    }

    @Synchronized
    fun reportFrameAttribution(
        displayCapped: Boolean,
        cadenceMs: Float,
        atMs: Long,
        loadCause: LoadCause = LoadCause.UNKNOWN,
        sessionGeneration: Long = this.sessionGeneration
    ) {
        if (sessionGeneration != this.sessionGeneration) return
        displayCapVerdict = displayCapped
        displayCapEvidenceCadenceMs = cadenceMs
        displayCapEvidenceAtMs = atMs
        attributionCause = loadCause
        attributionGeneration = sessionGeneration
    }

    private fun freshLoadCause(nowMs: Long): LoadCause {
        if (attributionGeneration != sessionGeneration) return LoadCause.UNKNOWN
        val at = displayCapEvidenceAtMs
        if (at <= 0L) return LoadCause.UNKNOWN
        val age = nowMs - at
        if (age < 0L || age > ATTRIBUTION_FRESHNESS_MS) return LoadCause.UNKNOWN
        return attributionCause
    }

    private fun refreshFrameBudget() {
        val cadence = displayCadenceMs
        val hasCadence = cadence.isFinite() && cadence > 0f

        val baseMax = minOf(MAX_P95_MS, packageMaxFrameMsP95 ?: MAX_P95_MS)
        var effectiveMax = if (hasCadence) maxOf(baseMax, cadence * CADENCE_BUDGET_MARGIN) else baseMax
        if (hasCadence) {
            effectiveMax = minOf(effectiveMax, cadence * OVERLOAD_CADENCE_MULTIPLIER)
        }
        effectiveMax = effectiveMax.coerceAtLeast(MIN_FRAME_BUDGET_MS)

        var headroom = minOf(HEADROOM_P95_MS, effectiveMax - 1.0f)
        if (hasCadence) headroom = maxOf(headroom, cadence * CADENCE_HEADROOM_MARGIN)
        headroom = headroom.coerceAtMost(effectiveMax - 1.0f)

        maxFrameP95Ms = effectiveMax
        headroomFrameP95Ms = headroom
    }

    private fun displayCapSuppressesFrameP95(nowMs: Long): Boolean {
        if (!displayCapVerdict) return false
        if (attributionGeneration != sessionGeneration) return false
        val atMs = displayCapEvidenceAtMs
        if (atMs <= 0L) return false
        val age = nowMs - atMs
        if (age < 0L || age > ATTRIBUTION_FRESHNESS_MS) return false

        val cadence = displayCapEvidenceCadenceMs
        if (!cadence.isFinite() || cadence < DISPLAY_CAP_LOW_CADENCE_MS) return false
        if (!frameTimeP95Ms.isFinite()) return false
        return frameTimeP95Ms <= cadence * DISPLAY_CAP_P95_TOLERANCE
    }

    fun frameBudgetTelemetry(): String = String.format(
        Locale.US,
        "budget=%.1fms/headroom=%.1fms",
        maxFrameP95Ms,
        headroomFrameP95Ms
    )

    /**
     * Records observed GL device profile facts (non-tier) for initial tracker sizing and telemetry.
     */
    @Synchronized
    fun applyDeviceProfile(profile: DeviceProfile, nowMs: Long = System.currentTimeMillis()) {
        val current = capability
        val nextAnalysis = if (profile.gpuClass == DeviceProfile.GpuClass.ENTRY) {
            minOf(current.startingAnalysisSizePx, ANALYSIS_SIZE_LOW_PX)
        } else {
            current.startingAnalysisSizePx
        }
        val next = current.copy(
            startingAnalysisSizePx = nextAnalysis,
            gpuClass = if (profile.gpuClass != DeviceProfile.GpuClass.UNKNOWN) profile.gpuClass else current.gpuClass
        )
        if (next == current) return
        capability = next
        lastTimeToPromotionMs = timeToPromotionMs(nowMs)
        Log.i(
            TAG,
            "Device profile observed: gpuClass=${profile.gpuClass.name} " +
                "source=${profile.source.name} renderer='${profile.renderer ?: "n/a"}' " +
                "vendor='${profile.vendor ?: "n/a"}'"
        )
    }

    var lastDegradationStep: DegradationStep = DegradationStep.NONE
        private set

    @Volatile
    var lastTransitionReason: String = "none"
        private set

    var onTransitionLogged: ((String) -> Unit)? = null

    var frameTimeP50Ms: Float = 16.6f
        private set

    var frameTimeP95Ms: Float = 16.6f
        private set

    var lastDrawCpuDurationMs: Float = 0.0f
        private set

    @Volatile
    var isContinuousRenderMode: Boolean = true

    val trackerRateHz: Float
        get() = trackingPolicy.observedTrackerRateHz

    val resultAgeMs: Float
        get() = trackingPolicy.resultAgeMs

    val trackerConversionMs: Float
        get() = trackingPolicy.conversionMs

    val trackerInferenceMs: Float
        get() = trackingPolicy.inferenceMs

    var droppedFramesCount: Int = 0
        private set

    val thermalStatus: Int
        get() = safetyController.thermalStatus

    val thermalActionLevel: ThermalActionLevel
        get() = safetyController.thermalActionLevel

    val lastAppliedThermalAction: ThermalActionLevel
        get() = safetyController.lastAppliedThermalAction

    val isEmergencyWorkloadSuspended: Boolean
        get() = safetyController.isEmergencyWorkloadSuspended

    val isMemoryPressured: Boolean
        get() = safetyController.isMemoryPressured

    @Volatile
    var warmupUntilMs: Long = 0L
        private set

    @Volatile
    var warmupTriggerReason: String = ""
        private set

    var ignoredWarmupHitchCount: Int = 0
        private set

    private var consecutiveWarmupHitchCount: Int = 0

    var frameP95DemotionCount: Int = 0
        private set

    private var promotedSinceLastFrameP95Demote: Boolean = true

    var stableStartTimeMs: Long = 0L
        private set

    @Volatile
    var lastTimeToPromotionMs: Long = -1L
        private set

    val currentPromotionBackoffMs: Long
        get() = when {
            frameP95DemotionCount <= 0 -> promoteHeadroomMs
            frameP95DemotionCount == 1 -> maxOf(promoteHeadroomMs, PROMOTE_BACKOFF_SCHEDULE_MS[0])
            else -> {
                val idx = (frameP95DemotionCount - 1).coerceIn(0, PROMOTE_BACKOFF_SCHEDULE_MS.lastIndex)
                PROMOTE_BACKOFF_SCHEDULE_MS[idx]
            }
        }

    private val frameWindow = FloatArray(WINDOW_SIZE)
    private val sortScratch = FloatArray(WINDOW_SIZE)
    private var frameWindowCount = 0
    private var frameWindowIndex = 0

    private var lastChangeTimeMs: Long = -DWELL_WINDOW_MS
    private var highLoadStartTimeMs: Long = 0L
    private var headroomStartTimeMs: Long = 0L

    var onMemoryTrimRequested: (() -> Unit)?
        get() = safetyController.onMemoryTrimRequested
        set(value) {
            safetyController.onMemoryTrimRequested = value
        }

    @JvmOverloads
    fun setFilterIrisRequirement(
        requiresIris: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        trackingPolicy.setFilterIrisRequirement(requiresIris, thermalStatus, nowMs)
        lastTimeToPromotionMs = timeToPromotionMs(nowMs)
    }

    @JvmOverloads
    fun setConfiguredIrisAnalysisSizePx(
        sizePx: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val snapped = trackingPolicy.setConfiguredIrisAnalysisSizePx(sizePx, thermalStatus, nowMs)
        lastTimeToPromotionMs = timeToPromotionMs(nowMs)
        return snapped
    }

    @JvmOverloads
    fun cycleConfiguredIrisAnalysisSizePx(nowMs: Long = System.currentTimeMillis()): Int {
        val next = trackingPolicy.cycleConfiguredIrisAnalysisSizePx(thermalStatus, nowMs)
        lastTimeToPromotionMs = timeToPromotionMs(nowMs)
        return next
    }

    @JvmOverloads
    @Synchronized
    fun startWarmup(
        nowMs: Long = System.currentTimeMillis(),
        durationMs: Long = WARMUP_DEFAULT_DURATION_MS,
        reason: String = "warmup"
    ) {
        val targetEnd = nowMs + durationMs.coerceAtLeast(0L)
        if (!isInWarmup(nowMs) || targetEnd > warmupUntilMs) {
            warmupUntilMs = targetEnd
        }
        warmupTriggerReason = reason
        consecutiveWarmupHitchCount = 0
        headroomStartTimeMs = 0L
        lastTimeToPromotionMs = timeToPromotionMs(nowMs)
    }

    @Volatile
    var warmupResourceReady: (() -> Boolean)? = null

    fun isInWarmup(nowMs: Long): Boolean {
        if (warmupUntilMs <= 0L || nowMs >= warmupUntilMs) return false
        return warmupResourceReady?.invoke() != true
    }

    fun isAtMaxQuality(): Boolean = trackingPolicy.isAtMaxQuality()

    fun timeToPromotionMs(nowMs: Long): Long {
        if (isAtMaxQuality()) return -1L
        val reqHeadroomMs = currentPromotionBackoffMs
        if (isInWarmup(nowMs)) {
            val warmupRem = (warmupUntilMs - nowMs).coerceAtLeast(0L)
            val dwellRemAtWarmupEnd = (dwellWindowMs - (warmupUntilMs - lastChangeTimeMs)).coerceAtLeast(0L)
            return warmupRem + maxOf(reqHeadroomMs, dwellRemAtWarmupEnd)
        }
        val dwellRem = (dwellWindowMs - (nowMs - lastChangeTimeMs)).coerceAtLeast(0L)
        val headroomRem = if (headroomStartTimeMs > 0L) {
            (reqHeadroomMs - (nowMs - headroomStartTimeMs)).coerceAtLeast(0L)
        } else {
            reqHeadroomMs
        }
        return maxOf(dwellRem, headroomRem)
    }

    fun formatHudPromotionStatus(nowMs: Long): String {
        val remMs = timeToPromotionMs(nowMs)
        return if (remMs >= 0L) {
            String.format(Locale.US, "promo=%.1fs", remMs / 1000.0f)
        } else {
            "promo=max"
        }
    }

    fun formatHudGovernorSummary(nowMs: Long, fallbackReason: String = lastTransitionReason): String {
        val reason = if (lastTransitionReason != "none") lastTransitionReason else fallbackReason
        val backoffSec = currentPromotionBackoffMs / 1000L
        val promoStr = formatHudPromotionStatus(nowMs)
        val budgetStr = ", ${frameBudgetTelemetry()}"
        val cappedStr = if (frameP95SuppressedByDisplayCap) ", displayCapped=true" else ""
        val thermalStr = if (thermalActionLevel != ThermalActionLevel.NONE) {
            ", thermalAction=${thermalActionLevel.name}"
        } else {
            ""
        }
        val suspendStr = if (isEmergencyWorkloadSuspended) ", workloadSuspended=true" else ""
        return "Gov: ${targetTrackerCadenceHz}Hz@${targetAnalysisSizePx}px ($reason, lowEnd=$isLowEndDevice, backoff=${backoffSec}s, $promoStr$budgetStr$cappedStr$thermalStr$suspendStr)"
    }

    private fun recordTransitionReason(reason: String) {
        lastTransitionReason = reason
        onTransitionLogged?.invoke(reason)
    }

    /**
     * Resets session state at [nowMs] while preserving device-level thermal/memory safety latches.
     */
    @Synchronized
    fun reset(nowMs: Long = System.currentTimeMillis()) {
        sessionGeneration++
        trackingPolicy.resetSession(capability.startingAnalysisSizePx)
        safetyController.syncOnSessionReset()
        runtimePerformanceController.onSessionReset()
        applyPackageFrameBudget(null)
        displayCapVerdict = false
        displayCapEvidenceCadenceMs = Float.NaN
        displayCapEvidenceAtMs = Long.MIN_VALUE
        attributionCause = LoadCause.UNKNOWN
        attributionGeneration = -1L
        frameP95SuppressedByDisplayCap = false
        carriedUrgencyUntilMs = 0L
        carriedUrgencyCreditMs = 0L
        lastDegradationStep = DegradationStep.NONE
        lastTransitionReason = "none"
        frameWindowCount = 0
        frameWindowIndex = 0
        droppedFramesCount = 0
        frameTimeP50Ms = 16.6f
        frameTimeP95Ms = 16.6f
        lastDrawCpuDurationMs = 0.0f
        isContinuousRenderMode = true
        lastChangeTimeMs = nowMs
        highLoadStartTimeMs = 0L
        headroomStartTimeMs = 0L
        warmupUntilMs = 0L
        warmupTriggerReason = ""
        ignoredWarmupHitchCount = 0
        consecutiveWarmupHitchCount = 0
        frameP95DemotionCount = 0
        promotedSinceLastFrameP95Demote = true
        stableStartTimeMs = nowMs
        lastTimeToPromotionMs = timeToPromotionMs(nowMs)
        Log.i(
            TAG,
            "Reset (session state cleared; device latches re-synced): " +
                "cadence=${targetTrackerCadenceHz}Hz thermal=$thermalStatus memPressure=$isMemoryPressured"
        )
    }

    @Synchronized
    @JvmOverloads
    fun resetForLensSwitch(nowMs: Long = System.currentTimeMillis(), packageId: String? = null) {
        val overloadedBeforeSwitch = highLoadStartTimeMs != 0L ||
            (frameTimeP95Ms.isFinite() && frameTimeP95Ms > maxFrameP95Ms) ||
            thermalStatus >= ThermalMonitor.THERMAL_STATUS_MODERATE ||
            isMemoryPressured
        reset(nowMs)
        lastChangeTimeMs = nowMs - dwellWindowMs
        if (overloadedBeforeSwitch) {
            carriedUrgencyUntilMs = nowMs + SWITCH_URGENCY_WINDOW_MS
            carriedUrgencyCreditMs = demoteDelayMs
        }
        startWarmup(
            nowMs = nowMs,
            durationMs = WARMUP_DEFAULT_DURATION_MS,
            reason = "filterSwitch:${packageId ?: "unknown"}"
        )
        Log.i(
            TAG,
            "Lens switch reset: pkg=${packageId ?: "unknown"} gen=$sessionGeneration " +
                "urgencyCarried=$overloadedBeforeSwitch warmup=${WARMUP_DEFAULT_DURATION_MS}ms"
        )
    }

    @JvmOverloads
    @Synchronized
    fun updateTrackerTelemetry(
        rateHz: Float,
        ageAtRenderMs: Float,
        conversionMs: Float = trackingPolicy.conversionMs,
        inferenceMs: Float = trackingPolicy.inferenceMs,
        nowMs: Long = System.currentTimeMillis(),
        cameraArrivalRateHz: Float = trackingPolicy.cameraArrivalRateHz
    ) {
        trackingPolicy.updateTrackerTelemetry(
            rateHz = rateHz,
            ageAtRenderMs = ageAtRenderMs,
            conversionMs = conversionMs,
            inferenceMs = inferenceMs,
            cameraArrivalRateHz = cameraArrivalRateHz,
            inWarmup = isInWarmup(nowMs)
        )
    }

    @JvmOverloads
    @Synchronized
    fun recordFrameDuration(
        durationMs: Float,
        nowMs: Long = System.currentTimeMillis(),
        resultAgeAtRenderMs: Float = trackingPolicy.resultAgeMs,
        currentTrackerHz: Float = trackingPolicy.observedTrackerRateHz,
        drawCpuDurationMs: Float = 0.0f,
        isContinuousRender: Boolean = this.isContinuousRenderMode,
        conversionMs: Float = trackingPolicy.conversionMs,
        inferenceMs: Float = trackingPolicy.inferenceMs
    ) {
        this.isContinuousRenderMode = isContinuousRender
        lastDrawCpuDurationMs = if (drawCpuDurationMs.isFinite() && drawCpuDurationMs >= 0f) {
            drawCpuDurationMs
        } else {
            0.0f
        }
        val inWarmup = isInWarmup(nowMs)
        trackingPolicy.updateFrameTelemetry(
            currentTrackerHz = currentTrackerHz,
            ageAtRenderMs = resultAgeAtRenderMs,
            conversionMs = conversionMs,
            inferenceMs = inferenceMs,
            inWarmup = inWarmup
        )

        if (isContinuousRender) {
            val validDuration = if (durationMs.isNaN() || durationMs.isInfinite() || durationMs < 0f) 16.6f else durationMs
            val ignoreSingleWarmupHitch = if (inWarmup && validDuration > WARMUP_SINGLE_HITCH_THRESHOLD_MS) {
                if (consecutiveWarmupHitchCount == 0) {
                    consecutiveWarmupHitchCount = 1
                    ignoredWarmupHitchCount++
                    true
                } else {
                    consecutiveWarmupHitchCount++
                    false
                }
            } else {
                consecutiveWarmupHitchCount = 0
                false
            }

            if (!ignoreSingleWarmupHitch) {
                if (validDuration > maxFrameP95Ms) {
                    droppedFramesCount++
                }
                frameWindow[frameWindowIndex] = validDuration
                frameWindowIndex = (frameWindowIndex + 1) % WINDOW_SIZE
                if (frameWindowCount < WINDOW_SIZE) {
                    frameWindowCount++
                }
                computePercentiles()
            }
        }

        evaluate(nowMs)
    }

    private fun computePercentiles() {
        if (frameWindowCount == 0) {
            frameTimeP50Ms = 16.6f
            frameTimeP95Ms = 16.6f
            return
        }
        System.arraycopy(frameWindow, 0, sortScratch, 0, frameWindowCount)
        java.util.Arrays.sort(sortScratch, 0, frameWindowCount)

        val p50Idx = ((frameWindowCount - 1) * 0.50f).toInt().coerceIn(0, frameWindowCount - 1)
        val p95Idx = ((frameWindowCount - 1) * 0.95f).toInt().coerceIn(0, frameWindowCount - 1)
        frameTimeP50Ms = sortScratch[p50Idx]
        frameTimeP95Ms = sortScratch[p95Idx]
    }

    /**
     * Evaluates safety latches, certified runtime controls, and independent tracking policy
     * hysteresis at [nowMs]. Never mutates authored visual appearance or tier selectors.
     */
    @Synchronized
    fun evaluate(nowMs: Long) {
        safetyController.evaluate(nowMs)
        if (stableStartTimeMs == 0L) {
            stableStartTimeMs = nowMs
        }
        if (frameP95DemotionCount > 0 && (nowMs - stableStartTimeMs) >= backoffResetStableMs) {
            frameP95DemotionCount = 0
            promotedSinceLastFrameP95Demote = true
        }

        if (carriedUrgencyUntilMs != 0L && nowMs > carriedUrgencyUntilMs) {
            carriedUrgencyUntilMs = 0L
            carriedUrgencyCreditMs = 0L
        }

        val inWarmup = isInWarmup(nowMs)
        if (inWarmup) {
            headroomStartTimeMs = 0L
        }

        val freshCause = freshLoadCause(nowMs)
        val gpuBound = freshCause == LoadCause.GPU_BOUND

        // X5.4: certified runtime controls observe measured evidence independently and freeze under
        // warm-up, thermal safety floor/suspension, or memory pressure.
        val runtimeFrameOverloaded = frameTimeP95Ms.isFinite() &&
            frameTimeP95Ms > maxFrameP95Ms &&
            !displayCapSuppressesFrameP95(nowMs)
        runtimePerformanceController.observe(
            nowMs = nowMs,
            evidence = RuntimePerformanceEvidence(
                frameP95Overloaded = runtimeFrameOverloaded,
                gpuBound = gpuBound,
                inWarmup = inWarmup,
                safetyFloorOrSuspended = thermalActionLevel == ThermalActionLevel.FLOOR ||
                    thermalActionLevel == ThermalActionLevel.SUSPEND ||
                    isEmergencyWorkloadSuspended,
                memoryPressured = isMemoryPressured
            )
        )

        if (nowMs - lastChangeTimeMs < dwellWindowMs) {
            lastTimeToPromotionMs = timeToPromotionMs(nowMs)
            return
        }

        val rawFrameP95Overload = frameTimeP95Ms > maxFrameP95Ms
        val displayCapped = rawFrameP95Overload && displayCapSuppressesFrameP95(nowMs)
        frameP95SuppressedByDisplayCap = displayCapped
        val isFrameP95Overload = rawFrameP95Overload && !displayCapped
        val renderOrThermalOverloaded = isFrameP95Overload ||
            (thermalStatus >= ThermalMonitor.THERMAL_STATUS_MODERATE) ||
            isMemoryPressured

        val trackerCostMs = trackingPolicy.conversionMs + trackingPolicy.inferenceMs
        val trackerCostOverloaded = trackingPolicy.isTrackerCostOverloaded(inWarmup)

        if (renderOrThermalOverloaded || trackerCostOverloaded) {
            headroomStartTimeMs = 0L
            if (highLoadStartTimeMs == 0L) {
                val credit = if (carriedUrgencyUntilMs != 0L) carriedUrgencyCreditMs else 0L
                highLoadStartTimeMs = nowMs - credit
                carriedUrgencyUntilMs = 0L
                carriedUrgencyCreditMs = 0L
            } else if (nowMs - highLoadStartTimeMs >= demoteDelayMs) {
                val reason = when {
                    isFrameP95Overload ->
                        String.format(Locale.US, "demote:frameP95=%.1fms", frameTimeP95Ms)
                    thermalStatus >= ThermalMonitor.THERMAL_STATUS_MODERATE ->
                        "demote:thermal=$thermalStatus"
                    isMemoryPressured ->
                        "demote:memPressure=true"
                    else ->
                        String.format(
                            Locale.US,
                            "demote:age=%.1fms(conv+inf=%.1fms)",
                            resultAgeMs,
                            trackerCostMs
                        )
                }
                if (degradeSafetyOrTrackingStep(
                        reason = reason,
                        thermalAction = thermalActionLevel,
                        loadCause = freshCause,
                        trackerCostOverloaded = trackerCostOverloaded
                    )
                ) {
                    lastChangeTimeMs = nowMs
                    if (isFrameP95Overload) {
                        if (promotedSinceLastFrameP95Demote || frameP95DemotionCount == 0) {
                            frameP95DemotionCount = (frameP95DemotionCount + 1).coerceAtMost(PROMOTE_BACKOFF_SCHEDULE_MS.size)
                            promotedSinceLastFrameP95Demote = false
                        }
                        stableStartTimeMs = nowMs
                    }
                }
                highLoadStartTimeMs = 0L
            }
        } else {
            highLoadStartTimeMs = 0L
            val trackerHeadroomOk = !trackingPolicy.enableTrackerCostThrottle ||
                inWarmup ||
                (trackingPolicy.resultAgeMs <= MAX_ACCEPTABLE_RESULT_AGE_MS) ||
                (trackerCostMs <= MAX_ACCEPTABLE_TRACKER_COST_MS)

            val hasHeadroom = !inWarmup &&
                frameTimeP95Ms <= headroomFrameP95Ms &&
                thermalStatus <= ThermalMonitor.THERMAL_STATUS_LIGHT &&
                !isMemoryPressured &&
                trackerHeadroomOk

            if (hasHeadroom && !isAtMaxQuality()) {
                val requiredHeadroomMs = currentPromotionBackoffMs
                if (headroomStartTimeMs == 0L) {
                    headroomStartTimeMs = nowMs
                } else if (nowMs - headroomStartTimeMs >= requiredHeadroomMs) {
                    val reason = String.format(Locale.US, "promote:headroom(frameP95=%.1fms)", frameTimeP95Ms)
                    if (promoteTrackingStep(reason)) {
                        lastChangeTimeMs = nowMs
                        promotedSinceLastFrameP95Demote = true
                        stableStartTimeMs = nowMs
                    }
                    headroomStartTimeMs = 0L
                }
            } else {
                headroomStartTimeMs = 0L
            }
        }
        lastTimeToPromotionMs = timeToPromotionMs(nowMs)
    }

    /**
     * Standalone XACA policy step: handles thermal safety floor/heavy steps and demonstrated
     * CPU/tracker contention via [TrackingPolicy]. Never alters visual appearance.
     */
    private fun degradeSafetyOrTrackingStep(
        reason: String,
        thermalAction: ThermalActionLevel,
        loadCause: LoadCause,
        trackerCostOverloaded: Boolean
    ): Boolean {
        if (thermalAction == ThermalActionLevel.SUSPEND ||
            thermalAction == ThermalActionLevel.FLOOR
        ) {
            return applyXacaSafetyFloor(reason)
        }
        if (thermalAction == ThermalActionLevel.HEAVY) {
            return degradeXacaHeavySafetyStep(reason)
        }
        val allowTrackerSteps = trackingPolicy.shouldTakeTrackerStep(loadCause, trackerCostOverloaded)
        if (!allowTrackerSteps) return false

        if (trackingPolicy.degradeCadenceOneStep()) {
            lastDegradationStep = DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE
            recordTransitionReason(reason)
            Log.w(TAG, "Tracker safety step ($reason): cadence -> ${targetTrackerCadenceHz}Hz")
            return true
        }
        if (trackingPolicy.degradeAnalysisOneStep()) {
            lastDegradationStep = DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE
            recordTransitionReason(reason)
            Log.w(TAG, "Tracker safety step ($reason): analysis long edge -> ${targetAnalysisSizePx}px")
            return true
        }
        return false
    }

    private fun applyXacaSafetyFloor(reason: String): Boolean {
        if (safetyController.lastAppliedThermalAction == ThermalActionLevel.FLOOR) return false
        val trackerChanged = trackingPolicy.applySafetyFloor()
        safetyController.markThermalFloorApplied()
        if (!trackerChanged) return false
        lastDegradationStep = DegradationStep.THERMAL_FLOOR
        recordTransitionReason("$reason(xacaSafetyFloor)")
        Log.w(
            TAG,
            "Applied XACA safety floor ($reason): visual plan pinned; " +
                "cadence=${targetTrackerCadenceHz}Hz, analysis=${targetAnalysisSizePx}px"
        )
        return true
    }

    private fun degradeXacaHeavySafetyStep(reason: String): Boolean {
        if (trackingPolicy.degradeCadenceOneStep()) {
            lastDegradationStep = DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE
            recordTransitionReason(reason)
            Log.w(TAG, "XACA safety heavy ($reason): tracker cadence -> ${targetTrackerCadenceHz}Hz")
            return true
        }
        if (trackingPolicy.degradeAnalysisOneStep()) {
            lastDegradationStep = DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE
            recordTransitionReason(reason)
            Log.w(TAG, "XACA safety heavy ($reason): analysis long edge -> ${targetAnalysisSizePx}px")
            return true
        }
        return false
    }

    private fun promoteTrackingStep(reason: String): Boolean {
        val highPx = trackingPolicy.highAnalysisPx()
        if (trackingPolicy.promoteAnalysisOneStep(highPx)) {
            recordTransitionReason(reason)
            Log.i(TAG, "XACA safety promote ($reason): analysis size -> ${targetAnalysisSizePx}px")
            return true
        }
        if (trackingPolicy.promoteCadenceOneStep()) {
            recordTransitionReason(reason)
            Log.i(TAG, "XACA safety promote ($reason): tracker cadence -> ${targetTrackerCadenceHz}Hz")
            return true
        }
        return false
    }
}
