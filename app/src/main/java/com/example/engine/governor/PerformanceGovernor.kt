package com.example.engine.governor

import android.content.Context
import android.util.Log
import com.example.engine.capability.ExecutionPlan
import com.example.engine.perception.TrackingPolicy
import com.example.engine.runtime.RuntimeControlState
import com.example.engine.runtime.RuntimePerformanceController
import com.example.engine.runtime.RuntimePerformanceEvidence
import com.example.engine.runtime.SafetyController
import com.example.engine.scene.CompiledEffect
import java.util.Locale

/**
 * PerformanceGovernor (README Section 13 & 21 Step 6):
 *
 * Uses specified telemetry inputs:
 * - Frame-time p50 / p95 (used ONLY when rendering is continuous / vsync-driven)
 * - Tracker rate (Hz)
 * - Result age at render (ms) & tracker stage cost (`conversionMs + inferenceMs`)
 * - Dropped frames
 * - Thermal status
 * - Memory pressure
 *
 * Rules enforced:
 * 1. **No False Visual-Quality or Tracker Demotions**:
 *    - Visual-quality tier changes (Steps 2–4: `Tier A -> B -> C`, texture cap, occluder segments)
 *      are NEVER triggered by `resultAgeMs` or `conversionMs + inferenceMs` alone; they are demoted
 *      ONLY for render `frameTimeP95Ms > 33 ms` or `thermalStatus >= MODERATE` (or memory pressure).
 *    - Tracker-cost throttling (`enableTrackerCostThrottle`, default `false`) is disabled by default
 *      so high `resultAgeMs` or high `conversionMs + inferenceMs` alone never throttles the tracker
 *      below what it can sustain when render and thermal are healthy. When `enableTrackerCostThrottle`
 *      is explicitly enabled, high `resultAgeMs` (`> 120 ms`) with `conversionMs + inferenceMs > 33.3 ms`
 *      may only reduce Step 1 (tracker cadence down to `15 Hz`, analysis size down to `minAnalysisLongEdgePx`),
 *      never Steps 2–5.
 * 2. **Warm-Up Window (5 s after GPU delegate switch, 3 s after filter switch / rebind / resume)**:
 *    - During warm-up, `resultAgeMs` and `conversionMs / inferenceMs` are not fed into governor decisions.
 *    - Single isolated render frames `> 100 ms` (shader-compile hitches) during warm-up are ignored
 *      for `frameWindow` (`frameTimeP95Ms`), without hiding consecutive `> 100 ms` frames or sustained slowness.
 * 3. **Configurable Analysis Size Floor (`minAnalysisLongEdgePx`, default `320`)**:
 *    - `targetAnalysisSizePx` starts at `320` on startup (respecting `minAnalysisLongEdgePx`) and
 *      never drops below `minAnalysisLongEdgePx`.
 * 4. **Preview Quality (Step 5)**:
 *    - `isPreviewQualityReduced` never becomes `true` automatically unless explicitly enabled via
 *      `allowPreviewQualityReduction` or `setDebugPreviewQualityReduced(true)`.
 * 5. **Demote / Promote Reason Telemetry**:
 *    - Every demote or promote records `lastTransitionReason` (`signal name + value`) for the HUD
 *      cached line and CSV dump.
 */
class PerformanceGovernor @JvmOverloads constructor(
    context: Context? = null,
    val isLowEndDevice: Boolean = ThermalMonitor.detectLowEndDevice(context),
    var allowPreviewQualityReduction: Boolean = false,
    val thermalMonitor: ThermalMonitor = ThermalMonitor(context),
    minAnalysisLongEdgePx: Int = DEFAULT_MIN_ANALYSIS_LONG_EDGE_PX,
    enableTrackerCostThrottle: Boolean = false
) {

    internal val appContext: Context? = context?.applicationContext ?: context

    /** X5.2: independent safety state/actions (thermal, memory, emergency suspension). */
    val safetyController = SafetyController(thermalMonitor)

    /** X5.4: bounded certified runtime performance controls owned by the active ExecutionPlan. */
    val runtimePerformanceController = RuntimePerformanceController()

    enum class Tier { A, B, C }

    /**
     * Category 9 Phase 3 — how hard the thermal signal should push the ladder.
     *
     * The Android statuses are the only sensor input; this is a policy mapping, not a new threshold:
     * - [GRADED] — MODERATE: one normal ladder step per dwell (the pre-Phase-3 behaviour).
     * - [HEAVY] — SEVERE: AA -> OIT -> tier -> texture -> occluders before tracker/analysis.
     * - [FLOOR] — CRITICAL: the thermal floor in one evaluation, once.
     * - [SUSPEND] — EMERGENCY/SHUTDOWN: the floor plus an emergency-safe suspension of optional
     *   filter rendering and analysis. The suspension is a device-safety latch, not a quality rung.
     */
    enum class ThermalActionLevel { NONE, GRADED, HEAVY, FLOOR, SUSPEND }

    enum class DegradationStep {
        NONE,
        TRACKER_CADENCE_AND_ANALYSIS_SIZE,
        /** R6: TAA -> MSAA -> off, demoted before any visual-tier change. */
        AA_QUALITY,
        /** Category 9 S3-1: four-layer OIT peel -> sorted transparent pass. */
        OIT_QUALITY,
        PACKAGE_TIER_AND_BEHAVIORS,
        LOD_AND_TEXTURE_SIZE,
        OCCLUDER_SEGMENTS,
        /** Category 9 Phase 3: the atomic CRITICAL/EMERGENCY floor, not a single ladder rung. */
        THERMAL_FLOOR,
        PREVIEW_QUALITY
    }

    /**
     * WS-2: bottleneck cause reported by telemetry attribution. Freshness and session epoch are
     * enforced by the governor ([reportFrameAttribution]); a stale, wrong-epoch or absent cause is
     * [UNKNOWN], which falls back conservatively to the legacy ladder order.
     */
    enum class LoadCause { UNKNOWN, GPU_BOUND, CPU_BOUND, TRACKER_WAIT, PRESENT_LIMITED }

    /**
     * WS-2: which render-cost knobs are actually active for the current package. The governor uses
     * this to skip inert steps: disabling TAA/MSAA/OIT on a package that has none changes nothing
     * and would waste a dwell (and log a demotion that did not happen).
     *
     * Defaults are all `true` (legacy behaviour for headless callers/tests that never report
     * applicability); the render view sets the real values per Lens.
     */
    data class RenderCostApplicability(
        val hasTaa: Boolean = true,
        val hasMsaa: Boolean = true,
        val hasOit: Boolean = true
    )

    companion object {
        private const val TAG = "PerformanceGovernor"

        // Normative starting hysteresis values (README Section 13 & Chunk E1)
        const val DWELL_WINDOW_MS = 3000L
        const val DEMOTE_DELAY_MS = 1500L
        const val PROMOTE_HEADROOM_MS = 3000L
        const val MAX_P95_MS = 40.0f
        const val HEADROOM_P95_MS = 34.0f

        // Promotion backoff schedule after repeated frame-p95 demotions: 3s, 6s, 12s, 30s; reset after 60s on one tier
        val PROMOTE_BACKOFF_SCHEDULE_MS = longArrayOf(3000L, 6000L, 12000L, 30000L)
        const val BACKOFF_RESET_STABLE_MS = 60000L

        // Warm-up durations and single-frame shader-compile hitch threshold
        const val WARMUP_DEFAULT_DURATION_MS = 3000L
        const val WARMUP_GPU_DELEGATE_DURATION_MS = 5000L
        const val WARMUP_SINGLE_HITCH_THRESHOLD_MS = 100.0f

        // Tracker cadence bounds (README Section 8 & 13)
        const val MAX_TRACKER_CADENCE_HZ = 30
        const val MID_TRACKER_CADENCE_HZ = 24
        const val LOW_MID_TRACKER_CADENCE_HZ = 20
        const val MIN_TRACKER_CADENCE_HZ = 15

        // Analysis long-edge sizes (README Section 8: start near 320px on the long edge;
        // Chunk Primitives-1 EC1: 480px default / 320, 480, 640 configurable when tracker.iris@1 is active)
        const val ANALYSIS_SIZE_IRIS_MAX_PX = 640
        const val ANALYSIS_SIZE_IRIS_DEFAULT_PX = 480
        const val ANALYSIS_SIZE_HIGH_PX = 320
        const val ANALYSIS_SIZE_MED_PX = 256
        const val ANALYSIS_SIZE_LOW_PX = 224
        val SUPPORTED_IRIS_ANALYSIS_SIZES = intArrayOf(320, 480, 640)

        /**
         * Default floor for the analysis long edge (degradation step 1b).
         *
         * NOTE (Category 9 S2-1): this currently **equals** [ANALYSIS_SIZE_HIGH_PX], which conflates
         * the floor with the normal operating point. At this value the ladder's lower rungs are
         * unreachable: step 1b computes `ANALYSIS_SIZE_MED_PX >= floorPx` as false, so 320 falls
         * straight to 320, and for a non-iris effect already at 320 the step is a complete no-op.
         * [ANALYSIS_SIZE_MED_PX] and [ANALYSIS_SIZE_LOW_PX] are therefore dead at defaults, and the
         * governor's advertised adaptive analysis resolution can only ever adapt upward for iris
         * effects.
         *
         * Lowering this to [ANALYSIS_SIZE_LOW_PX] makes 256 and 224 reachable and is a one-line
         * change, but it also lowers tracker inference resolution on every overloaded device. That is
         * a tracking-accuracy trade, not a pure bug fix, so it is deliberately deferred until Phase 0
         * instrumentation can price the frame-time win (see S2-1's dependency on S1-2). The R6
         * acceptance test already covers the reachable path via an explicitly configured floor.
         */
        const val DEFAULT_MIN_ANALYSIS_LONG_EDGE_PX = ANALYSIS_SIZE_HIGH_PX

        // Texture max sizes per tier (README Section 5.13)
        const val TEXTURE_MAX_HIGH = 1024
        const val TEXTURE_MAX_MED = 512
        const val TEXTURE_MAX_LOW = 256

        // Result age and tracker cost thresholds (used only when enableTrackerCostThrottle == true)
        const val MAX_ACCEPTABLE_RESULT_AGE_MS = 120.0f
        const val MAX_ACCEPTABLE_TRACKER_COST_MS = 33.3f

        /**
         * Category 9 P2.4: the floor of the effective frame budget. A nonsensical declaration cannot
         * collapse the window below one 60 Hz period.
         */
        const val MIN_FRAME_BUDGET_MS = 16.0f

        /**
         * How far a measured cadence raises the effective budget and the promotion headroom.
         *
         * A budget authored for 60 Hz must not permanently declare overload on a 30 Hz panel: the
         * display's own period is a floor the workload cannot beat. 1.10 and 1.02 are the plan's
         * margins — the first keeps a capped panel out of overload, the second keeps promotion
         * reachable at the panel's own period.
         */
        const val CADENCE_BUDGET_MARGIN = 1.10f
        const val CADENCE_HEADROOM_MARGIN = 1.02f

        /**
         * The cadence at or above which a display-capped verdict is even possible. Mirrors
         * `BottleneckAttributor.LOW_CADENCE_MS`; a test pins the two together.
         */
        const val DISPLAY_CAP_LOW_CADENCE_MS = 25.0f

        /**
         * How close to the panel period the p95 must be before a display-capped verdict may suppress
         * it. Deliberately **stricter** than the attributor's `CADENCE_TOLERANCE` (1.25): the
         * classifier may call a 25 %-slow frame display-capped, but the governor only lets that
         * classify a window that is essentially at the period. A test pins the ordering.
         */
        const val DISPLAY_CAP_P95_TOLERANCE = 1.05f

        /**
         * How long a display-capping verdict may be trusted. Attribution runs at its own cadence
         * (~2 Hz), so a verdict older than this is treated as absent: suppression must never outlive
         * the evidence that justified it.
         */
        const val ATTRIBUTION_FRESHNESS_MS = 3_000L

        /** Cadence changes smaller than this are estimator jitter, not a refresh-rate change. */
        private const val CADENCE_DEADBAND_MS = 1.0f

        /**
         * WS-2: sustained-overload threshold relative to the measured panel period. At 60 Hz
         * (16.667 ms) this is 31.67 ms — just inside the 30 FPS boundary (33.33 ms) — so a window
         * sustaining ~25–31 FPS is treated as overload instead of the old permissive 40 ms. It is
         * applied only when a cadence has been measured; without one the base stays [MAX_P95_MS]
         * (40 ms), preserving every no-cadence contract. A package's declared `maxFrameMsP95` still
         * caps the base (P2.4), and a capped panel is never declared overloaded (`cadence * 1.10`).
         */
        const val OVERLOAD_CADENCE_MULTIPLIER = 1.9f

        /**
         * WS-2: how long bounded device-load urgency survives a filter switch. When the previous
         * Lens was overloaded (frame overload, thermal MODERATE+, or memory pressure), the next
         * Lens may act on the first sustained overloaded window (dwell and demote delay pre-seeded)
         * instead of restarting the full 3 s + 1.5 s clock. If the new Lens stays healthy for this
         * window the credit expires unused; it can never outlive the switch.
         */
        const val SWITCH_URGENCY_WINDOW_MS = 3000L

        private const val WINDOW_SIZE = 60
    }

    // Configurable timing & p95 thresholds (Chunk E1)
    var dwellWindowMs: Long = DWELL_WINDOW_MS
    var demoteDelayMs: Long = DEMOTE_DELAY_MS
    var promoteHeadroomMs: Long = PROMOTE_HEADROOM_MS

    /**
     * Effective frame-p95 ceiling and promotion headroom (Category 9 P2.4).
     *
     * Derived, never assigned: [refreshFrameBudget] recomputes them from the declared package target
     * and the measured display cadence. `headroom < max` holds in every combination, which is the
     * invariant the ladder depends on.
     */
    @Volatile
    var maxFrameP95Ms: Float = MAX_P95_MS
        private set
    @Volatile
    var headroomFrameP95Ms: Float = HEADROOM_P95_MS
        private set
    var backoffResetStableMs: Long = BACKOFF_RESET_STABLE_MS

    /**
     * Content plane: the active Lens's declared `maxFrameMsP95`, or null when it declares none.
     * Re-applied from every plan publish, so it cannot outlive the Lens that declared it.
     */
    @Volatile
    var packageMaxFrameMsP95: Float? = null
        private set

    /** Measured display cadence in ms; NaN until two distinct vsyncs have been observed. */
    @Volatile
    var displayCadenceMs: Float = Float.NaN
        private set

    // Display-capped suppression evidence, reported by the frame telemetry.
    private var displayCapVerdict: Boolean = false
    private var displayCapEvidenceCadenceMs: Float = Float.NaN
    private var displayCapEvidenceAtMs: Long = Long.MIN_VALUE

    // WS-2: bottleneck cause and session epoch of the last attribution report.
    private var attributionCause: LoadCause = LoadCause.UNKNOWN
    private var attributionGeneration: Long = -1L

    /**
     * WS-2: monotonic session epoch, incremented by every [reset] / [resetForLensSwitch]. An
     * attribution report is tagged with the generation current when it was produced; a report from
     * a previous Lens can never steer the next one.
     */
    @Volatile
    var sessionGeneration: Long = 0L
        private set

    /** WS-2: active render-cost knobs for the current Lens (see [RenderCostApplicability]). */
    @Volatile
    var renderCostApplicability: RenderCostApplicability = RenderCostApplicability()
        private set

    fun setRenderCostApplicability(applicability: RenderCostApplicability) {
        renderCostApplicability = applicability
    }

    // WS-2: bounded device-load urgency carried across a filter switch.
    private var carriedUrgencyUntilMs: Long = 0L
    private var carriedUrgencyCreditMs: Long = 0L

    /** True when the most recent evaluation suppressed frame-p95 demotion on display evidence. */
    @Volatile
    var frameP95SuppressedByDisplayCap: Boolean = false
        private set

    private val initialMinAnalysisLongEdgePx: Int =
        minAnalysisLongEdgePx.coerceIn(ANALYSIS_SIZE_LOW_PX, 640)

    /**
     * Configurable minimum analysis long-edge resolution floor (default `320`).
     * `targetAnalysisSizePx` never drops below this floor. X5.2: owned by [TrackingPolicy].
     */
    var minAnalysisLongEdgePx: Int
        get() = trackingPolicy.minAnalysisLongEdgePx
        set(value) {
            trackingPolicy.minAnalysisLongEdgePx = value
        }

    /**
     * Configurable analysis long-edge resolution (`320`, `480`, or `640`; default `480`) used
     * ONLY while a filter requiring `tracker.iris@1` (`recolor@1` / `eyeColor@1`) is active.
     */
    val irisAnalysisSizePx: Int
        get() = trackingPolicy.irisAnalysisSizePx

    /**
     * True while the currently active filter requires `tracker.iris@1` (`effect.requiresIris == true`).
     * When `false`, `targetAnalysisSizePx` immediately returns to the standard `320` ceiling.
     */
    val isIrisTrackingRequired: Boolean
        get() = trackingPolicy.isIrisTrackingRequired

    /**
     * Capability plane: where the device starts and the ceiling it may reach. It never changes with
     * runtime load or a Lens's content floor (D6).
     *
     * It is measured in two stages. The constructor supplies the CPU/RAM plane; the GPU signal is
     * readable only on the GL thread, so [applyDeviceProfile] applies it later — **once per context
     * generation and one-way**.
     *
     * WS-1 separates the two halves of this plane:
     * - [startingTier] (and the starting analysis size / texture cap) is **initial quality-tier
     *   selection**. RAM/core entry classification and a positively matched entry GPU
     *   ([DeviceProfile.GpuClass.ENTRY]) only move the starting point to Tier B; they never lower
     *   [ceilingTier], so Tier A stays attainable by promotion on evidence.
     * - [ceilingTier] is the **capability ceiling**. Only a positively matched weak-GPU profile
     *   ([DeviceProfile.GpuClass.LOW]) lowers it, one-way, to Tier B.
     */
    data class DeviceCapability(
        val isLowEndDevice: Boolean,
        val startingTier: Tier,
        val startingAnalysisSizePx: Int,
        val startingTextureMaxSize: Int,
        val ceilingTier: Tier,
        val ceilingTextureMaxSize: Int
    )

    @Volatile
    var capability: DeviceCapability = DeviceCapability(
        isLowEndDevice = isLowEndDevice,
        startingTier = if (isLowEndDevice) Tier.B else Tier.A,
        startingAnalysisSizePx = if (isLowEndDevice) ANALYSIS_SIZE_LOW_PX else ANALYSIS_SIZE_HIGH_PX,
        startingTextureMaxSize = if (isLowEndDevice) TEXTURE_MAX_MED else TEXTURE_MAX_HIGH,
        ceilingTier = Tier.A,
        ceilingTextureMaxSize = TEXTURE_MAX_HIGH
    )
        private set

    // Runtime plane: the live tier the governor moves with load. Distinct from the capability and
    // the content floor, which it must never be confused with (D6).
    // WS-2 (D-07): volatile because the GL thread moves these while the main thread resets and the
    // analysis thread reads the tracker knobs; mutations are serialised by the governor monitor.
    @Volatile
    var currentTier: Tier = capability.startingTier
        private set

    /** X5.2: tracker cadence/analysis ownership extracted from the visual quality governor. */
    val trackingPolicy: TrackingPolicy = TrackingPolicy(
        startingAnalysisSizePx = capability.startingAnalysisSizePx,
        initialMinAnalysisLongEdgePx = initialMinAnalysisLongEdgePx,
        enableTrackerCostThrottle = enableTrackerCostThrottle
    )

    init {
        trackingPolicy.onTransition = { reason -> recordTransitionReason(reason) }
    }

    // Step 1 controls (delegated to TrackingPolicy): cadence 15..30 Hz & analysis size floor.
    val targetTrackerCadenceHz: Int
        get() = trackingPolicy.targetTrackerCadenceHz

    val targetAnalysisSizePx: Int
        get() = trackingPolicy.targetAnalysisSizePx

    var enableTrackerCostThrottle: Boolean
        get() = trackingPolicy.enableTrackerCostThrottle
        set(value) {
            trackingPolicy.enableTrackerCostThrottle = value
        }

    // Step 3 controls: LOD & texture size cap (Tier B = 512, Tier A = 1024)
    @Volatile
    var maxTextureSize: Int = capability.startingTextureMaxSize
        private set

    /**
     * Pure tier resolution for [effect] against the governor's live state, without publishing.
     * Render paths must use [publishQualityPlan] or [currentQualityPlan] so they share one
     * immutable snapshot per epoch (D4).
     */
    /** X5.4: bind the active immutable plan for certified runtime controls. */
    fun setRuntimeControlPlan(plan: ExecutionPlan?) {
        runtimePerformanceController.setPlan(plan)
    }

    /** X5.4: current runtime control state for [plan] (null when not the active plan). */
    fun runtimeControlStateFor(plan: ExecutionPlan?): RuntimeControlState? =
        runtimePerformanceController.snapshotFor(plan)

    fun qualityPlanFor(effect: CompiledEffect): TierPolicy.EffectiveTierConfig =
        if (isXacaPinnedPlanMode) {
            TierPolicy.xacaPinnedConfig()
        } else {
            applyRenderCostOverlays(
                effect,
                TierPolicy.resolveEffectiveTier(effect, composeEffectiveTier(), maxTextureSize)
            )
        }

    /**
     * X5.3: when true, rendering is backed by an activation-pinned XACA ExecutionPlan. Ordinary
     * runtime visual-tier demotion / FLOOR visual overrides are disabled for this mode; the pinned
     * authored visual config is immutable across the activation. Legacy xfilter/3 keeps the full
     * tier ladder when false (the default).
     */
    @Volatile
    var isXacaPinnedPlanMode: Boolean = false
        private set

    @Synchronized
    fun setXacaPinnedPlanMode(active: Boolean) {
        if (isXacaPinnedPlanMode == active) return
        isXacaPinnedPlanMode = active
        // Force the next plan publish to mint an epoch with the new mode's config.
        synchronized(qualityPlanLock) { publishedQualityPlan = null }
        // Runtime controls are plan-scoped; a mode transition clears stale control state.
        runtimePerformanceController.onSessionReset()
        if (active) {
            // Pinned XACA appearance must not inherit transient visual demotions from a previous
            // legacy session; tracking/safety state is owned independently and is preserved.
            currentTier = capability.startingTier.takeIf { it.ordinal <= capability.ceilingTier.ordinal }
                ?: capability.ceilingTier
            maxTextureSize = TEXTURE_MAX_HIGH
            occluderLatSegments = 16
            occluderLonSegments = 24
            isPreviewQualityReduced = false
            governorDisableTaa = false
            governorDisableMsaa = false
            governorDisableOit = false
        }
    }

    /**
     * Composes the three planes into the tier the planner targets:
     * 1. runtime load proposes [runtimeTier];
     * 2. the content floor raises it to at least the Lens's minTier;
     * 3. the capability ceiling caps it at the best tier the device may reach.
     */
    fun composeEffectiveTier(runtimeTier: Tier = currentTier): Tier {
        val floored = TierPolicy.clampToMinTier(runtimeTier, packageMinTier)
        return if (floored.ordinal < capability.ceilingTier.ordinal) {
            capability.ceilingTier
        } else {
            floored
        }
    }

    /**
     * The best tier this device may reach for the active Lens.
     *
     * Evaluating [composeEffectiveTier] at the best possible runtime tier yields the ceiling: a
     * content floor can only lift a *demoted* runtime tier, never exceed it, so `Tier.A` is always
     * at or above any floor and the ceiling is what remains. Named rather than inlined because the
     * promotion ladder, [isAtMaxQuality] and the HUD must all ask the same question.
     */
    fun maxAttainableTier(): Tier = composeEffectiveTier(Tier.A)

    // ---------------------------------------------------------------------------------------------
    // Frame budget (Category 9 P2.4)
    // ---------------------------------------------------------------------------------------------

    /**
     * Re-applies the active Lens's declared `maxFrameMsP95` (null when it declares none).
     *
     * A content fact, like `packageMinTier`: re-derived from the effect on every plan publish and
     * cleared by [reset], so one Lens's target can never bind the next one.
     */
    fun applyPackageFrameBudget(declaredMaxFrameMsP95: Float?) {
        val next = declaredMaxFrameMsP95
            ?.takeIf { it.isFinite() && it > 0f }
        if (next == packageMaxFrameMsP95) return
        packageMaxFrameMsP95 = next
        refreshFrameBudget()
    }

    /**
     * Publishes the measured display cadence (ms; NaN when unmeasured).
     *
     * Changes smaller than [CADENCE_DEADBAND_MS] are ignored so an estimator's jitter cannot rewrite
     * the thresholds every frame; a real refresh-rate change (e.g. 16.67 -> 33.33) is applied.
     */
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

    /**
     * Reports the latest bottleneck verdict.
     *
     * Only the display-capped bit is retained, with **the cadence the verdict observed** and the time
     * it was produced. The cadence travels with the verdict on purpose: if the panel's refresh rate
     * changed between the verdict and this evaluation, the governor's own cadence may be stale, and
     * the verdict has to be judged against the period it actually met — otherwise a genuine refresh-
     * rate transition would either defeat suppression or, worse, let a stale verdict speak for a
     * window it never saw. Suppression expires with its evidence (see [displayCapSuppressesFrameP95]).
     *
     * `atMs` must use the same clock as [evaluate]'s `nowMs` (elapsed-realtime milliseconds) —
     * mixing it with wall-clock time is the reset-clock-base trap that freezes the dwell window.
     */
    @Synchronized
    fun reportFrameAttribution(
        displayCapped: Boolean,
        cadenceMs: Float,
        atMs: Long,
        loadCause: LoadCause = LoadCause.UNKNOWN,
        sessionGeneration: Long = this.sessionGeneration
    ) {
        // WS-2: epoch-scoped. A report produced for a previous session/Lens is dropped rather than
        // applied to the new one; `sessionGeneration` defaults to the generation at call time, so
        // an old report simply cannot carry the new epoch.
        if (sessionGeneration != this.sessionGeneration) return
        displayCapVerdict = displayCapped
        displayCapEvidenceCadenceMs = cadenceMs
        displayCapEvidenceAtMs = atMs
        attributionCause = loadCause
        attributionGeneration = sessionGeneration
    }

    /** WS-2: the fresh bottleneck cause at [nowMs], or [LoadCause.UNKNOWN] when stale/unavailable. */
    private fun freshLoadCause(nowMs: Long): LoadCause {
        if (attributionGeneration != sessionGeneration) return LoadCause.UNKNOWN
        val at = displayCapEvidenceAtMs
        if (at <= 0L) return LoadCause.UNKNOWN
        val age = nowMs - at
        if (age < 0L || age > ATTRIBUTION_FRESHNESS_MS) return LoadCause.UNKNOWN
        return attributionCause
    }

    /**
     * Derives the effective budget and headroom from the declared target and the measured cadence.
     *
     * ```
     * baseMax      = min(MAX, declared ?: MAX)
     * effectiveMax = max(baseMax, cadence * 1.10)          // a capped panel is never "overloaded"
     * effectiveMax = max(effectiveMax, 16)                 // a nonsensical target cannot collapse it
     * headroom     = min(HEADROOM, effectiveMax - 1)
     * headroom     = max(headroom, cadence * 1.02)         // promotion stays reachable
     * headroom     = min(headroom, effectiveMax - 1)       // the tested invariant, always
     * ```
     *
     * With no declaration and no cadence this reproduces `40 / 34` exactly — the zero-regression case
     * every non-declaring Lens depends on.
     */
    private fun refreshFrameBudget() {
        val cadence = displayCadenceMs
        val hasCadence = cadence.isFinite() && cadence > 0f

        val baseMax = minOf(MAX_P95_MS, packageMaxFrameMsP95 ?: MAX_P95_MS)
        var effectiveMax = if (hasCadence) maxOf(baseMax, cadence * CADENCE_BUDGET_MARGIN) else baseMax
        // WS-2: with a measured cadence, tighten sustained-overload toward the 30 FPS boundary
        // (cadence * 1.9 = 31.67 ms at 60 Hz, inside 33.33 ms). A capped panel is still never
        // declared overloaded because the panel-period floor above is kept.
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

    /**
     * Whether a display-capped verdict may suppress the frame-p95 test at [nowMs].
     *
     * Deliberately narrow, because hiding a real overload here would be worse than the false demotion
     * it replaces:
     * - the verdict must be *display capped* and *fresh* (attribution can stop reporting, and then it
     *   must stop counting);
     * - the cadence must be measured and long enough for "display capped" to mean anything;
     * - and the p95 the governor consumes must itself be within jitter of the panel period. The
     *   attributor classifies the *instantaneous* interval; if the window is slower than the panel by
     *   more than tolerance, that verdict cannot speak for it.
     */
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

    /** Telemetry: the binding frame budget, for the HUD and the transition reason suffix. */
    fun frameBudgetTelemetry(): String = String.format(
        Locale.US,
        "budget=%.1fms/headroom=%.1fms",
        maxFrameP95Ms,
        headroomFrameP95Ms
    )

    /**
     * Names the case where the Lens asks for a better tier than the device may render, e.g.
     * `tier contentFloor=A capped by deviceCeiling=B`. Null when the floor is not capped.
     *
     * Without this, a `minTier: "A"` package on a weak-GPU device simply renders at B and reads as a
     * visual regression instead of the deliberate device limit it is.
     */
    fun contentFloorCapNote(): String? {
        val floor = contentFloorTier ?: return null
        return if (floor.ordinal < capability.ceilingTier.ordinal) {
            "tier contentFloor=${floor.name} capped by deviceCeiling=${capability.ceilingTier.name}"
        } else {
            null
        }
    }

    /**
     * Applies a [DeviceProfile] captured on the GL thread, once per context generation.
     *
     * One-way and deliberately narrow:
     * - [DeviceProfile.GpuClass.LOW] (genuinely weak pre-2018 GPU family) lowers
     *   [DeviceCapability.ceilingTier] to [Tier.B] and nothing else.
     * - [DeviceProfile.GpuClass.ENTRY] (positively matched entry-tier GPU) only lowers the
     *   **starting** point to Tier B (starting tier/analysis size/texture cap). It leaves
     *   [DeviceCapability.ceilingTier] at Tier A, so Tier A remains attainable by promotion.
     * Neither branch raises a ceiling, promotes, demotes the runtime tier or touches a published
     * plan — D6 keeps the capability plane, runtime plane and content floor separate. Anything else
     * in the profile ([DeviceProfile.GpuClass.UNKNOWN] and [DeviceProfile.GpuClass.MID] included) is
     * a no-op: a device is never guessed to be weak.
     */
    @Synchronized
    fun applyDeviceProfile(profile: DeviceProfile, nowMs: Long = System.currentTimeMillis()) {
        when (profile.gpuClass) {
            DeviceProfile.GpuClass.LOW -> {
                if (capability.ceilingTier.ordinal >= Tier.B.ordinal) return

                capability = capability.copy(ceilingTier = Tier.B)
                lastTimeToPromotionMs = timeToPromotionMs(nowMs)
                val note = contentFloorCapNote()
                Log.w(
                    TAG,
                    "Device profile applied: gpuClass=${profile.gpuClass.name} " +
                        "source=${profile.source.name} renderer='${profile.renderer ?: "n/a"}' " +
                        "vendor='${profile.vendor ?: "n/a"}' -> ceilingTier=${capability.ceilingTier.name}" +
                        (if (note != null) "; $note" else "")
                )
            }

            DeviceProfile.GpuClass.ENTRY -> {
                val current = capability
                val next = current.copy(
                    startingTier = if (current.startingTier == Tier.A) Tier.B else current.startingTier,
                    startingAnalysisSizePx = minOf(current.startingAnalysisSizePx, ANALYSIS_SIZE_LOW_PX),
                    startingTextureMaxSize = minOf(current.startingTextureMaxSize, TEXTURE_MAX_MED)
                )
                if (next == current) return
                capability = next
                lastTimeToPromotionMs = timeToPromotionMs(nowMs)
                Log.i(
                    TAG,
                    "Device profile applied: gpuClass=${profile.gpuClass.name} " +
                        "source=${profile.source.name} renderer='${profile.renderer ?: "n/a"}' " +
                        "vendor='${profile.vendor ?: "n/a"}' -> startingTier=${capability.startingTier.name} " +
                        "(ceilingTier=${capability.ceilingTier.name} unchanged)"
                )
            }

            else -> return
        }
    }

    /**
     * Last published immutable plan snapshot. Written atomically (volatile reference) by
     * [publishQualityPlan] at a frame boundary and read by every render path.
     */
    @Volatile
    var publishedQualityPlan: QualityPlan? = null
        private set

    private val qualityPlanLock = Any()
    private var nextQualityEpochId: Long = 0L

    /**
     * Planner entry point, called once per frame at the render boundary. Publishes a new immutable
     * [QualityPlan] only when the resolved configuration actually changes; otherwise returns the
     * current snapshot so the whole frame (and any concurrent photo capture) sees one epoch.
     */
    @Synchronized
    fun publishQualityPlan(effect: CompiledEffect): QualityPlan {
        synchronized(qualityPlanLock) {
            // Category 9 P2.4: the frame target is a content fact, re-derived from the effect on
            // every publish (as `packageMinTier` is). It deliberately does **not** enter `config`:
            // every field there participates in the epoch equality test, and a changing budget would
            // mint spurious epochs and re-anchor springs (D5).
            applyPackageFrameBudget(effect.budgets.maxFrameMsP95)
            if (isXacaPinnedPlanMode) {
                val config = TierPolicy.xacaPinnedConfig()
                val previous = publishedQualityPlan
                if (previous != null &&
                    previous.packageId == effect.packageId &&
                    previous.config == config
                ) {
                    return previous
                }
                val plan = QualityPlan(
                    epochId = nextQualityEpochId++,
                    packageId = effect.packageId,
                    config = config
                )
                // Pinned XACA mode does not rewrite the legacy activeTier selector.
                publishedQualityPlan = plan
                return plan
            }
            val config = applyRenderCostOverlays(
                effect,
                TierPolicy.resolveEffectiveTier(effect, composeEffectiveTier(), maxTextureSize)
            )
            val previous = publishedQualityPlan
            if (previous != null &&
                previous.packageId == effect.packageId &&
                previous.config == config
            ) {
                if (TierPolicy.legacyTierId(effect) != previous.tierId) {
                    TierPolicy.setLegacyActiveTier(effect, previous.tierId)
                }
                return previous
            }

            val plan = QualityPlan(
                epochId = nextQualityEpochId++,
                packageId = effect.packageId,
                config = config
            )
            TierPolicy.setLegacyActiveTier(effect, config.tierId)
            // D5: a tier change is an epoch boundary — re-anchor springs for the next frame.
            if (previous != null &&
                previous.packageId == effect.packageId &&
                previous.tierId != config.tierId
            ) {
                effect.behaviorRunner.requestSpringRebase()
            }
            publishedQualityPlan = plan
            return plan
        }
    }

    /**
     * Consumer entry point for photo and offscreen paths: returns the published snapshot for
     * [effect] without advancing the epoch. Publishes one only if nothing has been published yet.
     */
    fun currentQualityPlan(effect: CompiledEffect): QualityPlan {
        val published = publishedQualityPlan
        if (published != null && published.packageId == effect.packageId) {
            if (!isXacaPinnedPlanMode && TierPolicy.legacyTierId(effect) != published.tierId) {
                TierPolicy.setLegacyActiveTier(effect, published.tierId)
            }
            return published
        }
        return publishQualityPlan(effect)
    }

    /**
     * Convenience wrapper that publishes the plan and returns its configuration.
     * Prefer [publishQualityPlan] or [currentQualityPlan] where the snapshot identity matters.
     */
    fun applyQualityPlan(effect: CompiledEffect): TierPolicy.EffectiveTierConfig =
        publishQualityPlan(effect).config

    // Step 4 controls: Occluder ellipsoid segment counts [lat, lon]
    var occluderLatSegments: Int = 16
        private set

    var occluderLonSegments: Int = 24
        private set

    // R6: AA demotion state, applied as an overlay on the resolved tier config.
    var governorDisableTaa: Boolean = false
        private set

    var governorDisableMsaa: Boolean = false
        private set

    /**
     * Category 9 S3-1: four-layer OIT peel shed under sustained overload.
     *
     * Snap documents OIT as "a significant cost" to be enabled "only for Lenses where it has a
     * meaningful visual impact". Disabling it falls back to the sorted transparent pass, which is
     * the same geometry rendered in a different order — so, like the AA overlays, this is shed as a
     * render-cost knob rather than a package visual tier.
     */
    var governorDisableOit: Boolean = false
        private set

    /**
     * WS-4: true when the last evaluation saw a fresh `GPU_BOUND` attribution. Drives the
     * capability-scoped post-scale overlay; cleared when attribution goes stale/absent or on reset.
     */
    @Volatile
    var gpuBoundOverlayActive: Boolean = false
        private set

    /**
     * WS-4: blur scaling stays device-gated (entry/low capability + fresh GPU_BOUND) until visual
     * parity is confirmed. Setting this false disables even the device-gated blur cap.
     */
    @Volatile
    var deviceGatedBlurScalingEnabled: Boolean = true

    /** WS-4: cap the capability overlay may impose on device-gated blur. */
    private val deviceGatedBlurScaleCap: Float = 0.5f

    /**
     * WS-4: entry/low capability class — RAM/core entry classification, an entry-GPU starting tier,
     * or a lowered capability ceiling. Capable devices (A start, A ceiling) are never overlaid.
     */
    private fun isEntryOrLowCapability(): Boolean =
        capability.isLowEndDevice ||
            capability.startingTier != Tier.A ||
            capability.ceilingTier != Tier.A

    /**
     * Folds the governor's render-cost overlays (AA + OIT + WS-4 post-scale caps) onto a resolved
     * tier config.
     *
     * This is the only place those overlays are applied, so every consumer of the published plan —
     * preview, still-photo and offscreen — sees the same state (D4). The post-scale overlay is
     * capability-scoped: only on an entry/low device while attribution reports `GPU_BOUND` may
     * allow-listed post passes be capped at half/quarter resolution. It never raises a scale,
     * never touches non-allow-listed effects, and never globally reduces render resolution.
     */
    private fun applyRenderCostOverlays(
        effect: CompiledEffect,
        config: TierPolicy.EffectiveTierConfig
    ): TierPolicy.EffectiveTierConfig {
        var next = config
        if (governorDisableTaa || governorDisableMsaa || governorDisableOit) {
            next = next.copy(
                disableTaa = config.disableTaa || governorDisableTaa,
                disableMsaa = config.disableMsaa || governorDisableMsaa,
                disableOit = config.disableOit || governorDisableOit
            )
        }
        if (!(gpuBoundOverlayActive && isEntryOrLowCapability())) return next

        val cappedPasses = LinkedHashMap<String, Float>()
        val cappedDeviceGated = LinkedHashMap<String, Float>()
        for (node in effect.nodes) {
            val rawEffect = node.postEffect ?: continue
            val effectName = TierPolicy.normalizePostEffectName(rawEffect)
            val cap = TierPolicy.capabilityPostScaleCap(effectName)
            if (cap != null) {
                val existing = TierPolicy.resolvePostScale(node.id, effectName, next)
                if (existing > cap) cappedPasses[node.id] = cap
            } else if (effectName == "blur" && deviceGatedBlurScalingEnabled) {
                val existing = TierPolicy.resolveDeviceGatedPostScale(node.id, effectName, next)
                if (existing > deviceGatedBlurScaleCap) cappedDeviceGated[node.id] = deviceGatedBlurScaleCap
            }
        }
        if (cappedPasses.isNotEmpty()) {
            next = next.copy(passScaleOverrides = next.passScaleOverrides + cappedPasses)
        }
        if (cappedDeviceGated.isNotEmpty()) {
            next = next.copy(deviceGatedPassScales = next.deviceGatedPassScales + cappedDeviceGated)
        }
        return next
    }

    // Step 5 control: Preview quality reduction (ONLY with explicit debug/config approval)
    var isPreviewQualityReduced: Boolean = false
        private set

    // Last executed degradation step for telemetry/testing
    var lastDegradationStep: DegradationStep = DegradationStep.NONE
        private set

    // Reason string of the most recent demote/promote transition (signal name + value)
    @Volatile
    var lastTransitionReason: String = "none"
        private set

    var onTransitionLogged: ((String) -> Unit)? = null

    /**
     * Content plane: the floor authored by the active Lens ("A"/"B"/"C"), or null when the Lens
     * declares none. Kept separate from the capability and runtime planes (D6).
     */
    var packageMinTier: String? = null

    /** Content floor as a tier, or null when the Lens declares no floor. */
    val contentFloorTier: Tier?
        get() = TierPolicy.parseTierOrNull(packageMinTier)

    // Measured telemetry inputs
    var frameTimeP50Ms: Float = 16.6f
        private set

    var frameTimeP95Ms: Float = 16.6f
        private set

    // Old System.nanoTime() CPU execution duration around onDrawFrame kept ONLY as a debug stat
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

    /**
     * Category 9 Phase 3: the action level the current thermal status implies. Derived, never
     * assigned by policy; exposed for the HUD and for the thermal-policy tests.
     */
    val thermalActionLevel: ThermalActionLevel
        get() = safetyController.thermalActionLevel

    /**
     * The strongest thermal action already applied in this session. Only [ThermalActionLevel.FLOOR]
     * is latched, so a sustained CRITICAL status cannot re-apply the floor every dwell.
     */
    val lastAppliedThermalAction: ThermalActionLevel
        get() = safetyController.lastAppliedThermalAction

    /**
     * EMERGENCY/SHUTDOWN safety latch. When true, the render path may stop optional filter rendering
     * and the analysis path may stop submitting frames.
     */
    val isEmergencyWorkloadSuspended: Boolean
        get() = safetyController.isEmergencyWorkloadSuspended

    val isMemoryPressured: Boolean
        get() = safetyController.isMemoryPressured

    var tierTransitionCount: Int = 0
        private set

    // Warm-up state
    @Volatile
    var warmupUntilMs: Long = 0L
        private set

    @Volatile
    var warmupTriggerReason: String = ""
        private set

    var ignoredWarmupHitchCount: Int = 0
        private set

    private var consecutiveWarmupHitchCount: Int = 0

    // Promotion backoff state after repeated frame-p95 demotions
    var frameP95DemotionCount: Int = 0
        private set

    private var promotedSinceLastFrameP95Demote: Boolean = true

    var tierStableStartTimeMs: Long = 0L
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

    // Pre-allocated ring buffer for zero-allocation frame-time statistics
    private val frameWindow = FloatArray(WINDOW_SIZE)
    private val sortScratch = FloatArray(WINDOW_SIZE)
    private var frameWindowCount = 0
    private var frameWindowIndex = 0

    // Hysteresis and dwell timestamps
    private var lastChangeTimeMs: Long = -DWELL_WINDOW_MS
    private var highLoadStartTimeMs: Long = 0L
    private var headroomStartTimeMs: Long = 0L

    var onMemoryTrimRequested: (() -> Unit)?
        get() = safetyController.onMemoryTrimRequested
        set(value) {
            safetyController.onMemoryTrimRequested = value
        }

    /**
     * Explicit debug/config setter for Step 5 preview quality reduction.
     */
    fun setDebugPreviewQualityReduced(reduced: Boolean) {
        allowPreviewQualityReduction = reduced
        isPreviewQualityReduced = reduced
        if (reduced) {
            lastDegradationStep = DegradationStep.PREVIEW_QUALITY
            recordTransitionReason("debug:previewQualityReduced=true")
        }
    }

    /**
     * Scopes the higher iris analysis resolution (`irisAnalysisSizePx`, default `480`) strictly
     * to filters requiring `tracker.iris@1` (`recolor@1` / `eyeColor@1`):
     * - When `requiresIris == true`: raises `targetAnalysisSizePx` to `irisAnalysisSizePx` (`480` by default)
     *   for that filter only (even when starting on Tier B on a low-end device, unless severe thermal pressure).
     * - When `requiresIris == false`: immediately restores `targetAnalysisSizePx` to `320`
     *   (or `minAnalysisLongEdgePx` floor) when the iris filter is removed or switched away.
     */
    @JvmOverloads
    fun setFilterIrisRequirement(
        requiresIris: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        trackingPolicy.setFilterIrisRequirement(requiresIris, thermalStatus, nowMs)
        lastTimeToPromotionMs = timeToPromotionMs(nowMs)
    }

    /**
     * Configures the analysis long-edge resolution (`320`, `480`, or `640`) used when an iris filter
     * is active (`isIrisTrackingRequired == true`).
     */
    @JvmOverloads
    fun setConfiguredIrisAnalysisSizePx(
        sizePx: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val snapped = trackingPolicy.setConfiguredIrisAnalysisSizePx(sizePx, thermalStatus, nowMs)
        lastTimeToPromotionMs = timeToPromotionMs(nowMs)
        return snapped
    }

    /**
     * Cycles `irisAnalysisSizePx` through `320 -> 480 -> 640 -> 320`.
     */
    @JvmOverloads
    fun cycleConfiguredIrisAnalysisSizePx(nowMs: Long = System.currentTimeMillis()): Int {
        val next = trackingPolicy.cycleConfiguredIrisAnalysisSizePx(thermalStatus, nowMs)
        lastTimeToPromotionMs = timeToPromotionMs(nowMs)
        return next
    }

    /**
     * Starts or extends a warm-up window (`5,000 ms` for delegate switch to GPU, `3,000 ms` for
     * filter switch, analysis rebind, or resume).
     * During warm-up:
     * - `resultAgeMs` and `conversionMs / inferenceMs` are not fed into governor decisions.
     * - Single isolated render frames `> 100 ms` (shader-compile hitches) are ignored for `frameTimeP95Ms`.
     * - Promotion headroom does not accumulate until warm-up finishes.
     *
     * Warm-up ends when [warmupResourceReady] reports prepared resources, falling back to the
     * `durationMs` safety cap. It is not a purely time-based exemption (D7).
     */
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

    /**
     * Optional probe reporting whether the active effect's resources are prepared (package
     * compiled/decoded, GPU resources built, shaders warmed). While it returns `true` the warm-up
     * window ends immediately instead of waiting out the clock (D7). The time window remains only
     * as a safety cap when nothing reports readiness.
     */
    @Volatile
    var warmupResourceReady: (() -> Boolean)? = null

    /**
     * True while the governor is still exempting load signals. Ends when the resource probe
     * reports readiness, or when the safety time window elapses — whichever comes first (D7).
     */
    fun isInWarmup(nowMs: Long): Boolean {
        if (warmupUntilMs <= 0L || nowMs >= warmupUntilMs) return false
        return warmupResourceReady?.invoke() != true
    }

    fun isAtMaxQuality(): Boolean {
        if (isXacaPinnedPlanMode) {
            // Visual appearance is pinned; only tracking recovery remains promotable.
            return trackingPolicy.isAtMaxQuality()
        }
        return !isPreviewQualityReduced &&
            // WS-2: a device with AA or OIT still shed is not at max quality, so promotion can
            // restore it (previously an AA-only demotion read as "max" and was never recovered).
            !governorDisableTaa &&
            !governorDisableMsaa &&
            !governorDisableOit &&
            occluderLatSegments >= 16 &&
            occluderLonSegments >= 24 &&
            // The second half of the ceiling/promotion trap: comparing against the literal Tier.A
            // meant a device capped at B could never reach "max quality", so the ladder counted down
            // to a promotion that was never allowed to happen. "At max" is now "at the best tier this
            // device may use", which tolerates a runtime tier above the ceiling (a profile applied
            // after the governor started) because the renderer already composes to the ceiling.
            currentTier.ordinal <= maxAttainableTier().ordinal &&
            maxTextureSize >= TEXTURE_MAX_HIGH &&
            trackingPolicy.isAtMaxQuality()
    }

    /**
     * Returns remaining milliseconds until the next promotion step at [nowMs], or `-1L` when
     * already at maximum quality (`Tier.A`, `30 Hz @ 320 px`, `1024` texture cap, `16x24` segments).
     */
    fun timeToPromotionMs(nowMs: Long): Long {
        if (isAtMaxQuality()) {
            return -1L
        }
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
        return when {
            remMs >= 0L -> String.format(Locale.US, "promo=%.1fs", remMs / 1000.0f)
            // "max" must mean full quality, not "this device stopped". A ceiling-B device at its
            // best is at the device's ceiling, and saying "max" there is the HUD half of the trap.
            capability.ceilingTier != Tier.A -> "promo=ceiling(${capability.ceilingTier.name})"
            else -> "promo=max"
        }
    }

    fun formatHudGovernorSummary(nowMs: Long, fallbackReason: String = lastTransitionReason): String {
        val reason = if (lastTransitionReason != "none") lastTransitionReason else fallbackReason
        val backoffSec = currentPromotionBackoffMs / 1000L
        val promoStr = formatHudPromotionStatus(nowMs)
        val ceilingStr = if (capability.ceilingTier != Tier.A) {
            ", ceiling=${capability.ceilingTier.name}"
        } else {
            ""
        }
        val floorStr = contentFloorCapNote()?.let { ", $it" } ?: ""
        // Category 9 P2.4: the binding frame budget is exposed here rather than appended to
        // `lastTransitionReason`, whose exact wording the CSV dump and the HUD tests pin. This is the
        // same line the reason appears on, so it is visible wherever the reason is.
        val budgetStr = ", ${frameBudgetTelemetry()}"
        val cappedStr = if (frameP95SuppressedByDisplayCap) ", displayCapped=true" else ""
        val thermalStr = if (thermalActionLevel != ThermalActionLevel.NONE) {
            ", thermalAction=${thermalActionLevel.name}"
        } else {
            ""
        }
        val suspendStr = if (isEmergencyWorkloadSuspended) ", workloadSuspended=true" else ""
        return "Gov: ${targetTrackerCadenceHz}Hz@${targetAnalysisSizePx}px ($reason, lowEnd=$isLowEndDevice, backoff=${backoffSec}s, $promoStr$ceilingStr$floorStr$budgetStr$cappedStr$thermalStr$suspendStr)"
    }

    private fun recordTransitionReason(reason: String) {
        lastTransitionReason = reason
        onTransitionLogged?.invoke(reason)
    }

    /**
     * Resets **session** governor state to initial device-class defaults at `nowMs`.
     *
     * Session state is everything the governor learned from the frames it has seen: the runtime
     * tier, the degradation ladder's positions, hysteresis timers, back-off counters and the
     * published plan. It is correct to discard that when a new Lens is loaded.
     *
     * **Device-environment latches are deliberately preserved.** Thermal status and memory pressure
     * describe the *device*, not the session: loading a different Lens does not cool the SoC or free
     * RAM, so clearing them here would let a freshly loaded Lens restart at full quality on a device
     * that is actively throttling or starved — exactly when restraint matters most. They are released
     * at their real boundary instead: [ThermalMonitor.clearMemoryPressure] on foreground/resume
     * (`CameraController.onResume`) and the platform thermal listener for status.
     *
     * The capability plane ([capability]) is never touched by a reset. It is derived only from device
     * facts — the constructor's CPU/RAM classification and the one-way GL profile refinement — so a
     * Lens switch can never widen it; the runtime tier is re-derived from it, so a reset can never
     * exceed the device's measured class. Because the ceiling is part of that plane, a GPU-limited
     * device cannot escape its ceiling by switching Lens.
     */
    @Synchronized
    fun reset(nowMs: Long = System.currentTimeMillis()) {
        // WS-2 (D-07): every reset is a new session generation. In-flight attribution reports from
        // the previous Lens carry the old generation and are dropped by reportFrameAttribution; the
        // monitor serialises this main-thread reset against GL-thread evaluate()/recordFrameDuration.
        sessionGeneration++
        // Re-derived from the capability plane, which means capped by its ceiling: on a device whose
        // GPU profile lowered the ceiling, starting at the uncapped class tier would label the HUD
        // with a tier the renderer never composes to. This is a re-derivation, not the retroactive
        // demotion [applyDeviceProfile] deliberately refuses to perform mid-session.
        currentTier = if (capability.startingTier.ordinal > capability.ceilingTier.ordinal) {
            capability.startingTier
        } else {
            capability.ceilingTier
        }
        trackingPolicy.resetSession(capability.startingAnalysisSizePx)
        maxTextureSize = capability.startingTextureMaxSize
        occluderLatSegments = 16
        occluderLonSegments = 24
        isPreviewQualityReduced = false
        governorDisableTaa = false
        governorDisableMsaa = false
        governorDisableOit = false
        // Re-sync the device-environment latches from the monitor via the safety controller; device
        // facts are never cleared. The floor latch is cleared so a CRITICAL device re-establishes it.
        safetyController.syncOnSessionReset()
        // X5.4: a new session/Lens returns to authorized appearance; runtime controls re-observe
        // only after the next plan bind and sustained evidence.
        runtimePerformanceController.onSessionReset()
        // Session state: the previous Lens's frame target and the display-capped evidence computed
        // from its frames. Both are re-derived on the next plan publish / attribution cycle. The
        // measured *cadence* is a device fact and is deliberately kept, like the thermal/memory
        // latches.
        applyPackageFrameBudget(null)
        packageMinTier = null
        displayCapVerdict = false
        displayCapEvidenceCadenceMs = Float.NaN
        displayCapEvidenceAtMs = Long.MIN_VALUE
        attributionCause = LoadCause.UNKNOWN
        attributionGeneration = -1L
        gpuBoundOverlayActive = false
        frameP95SuppressedByDisplayCap = false
        carriedUrgencyUntilMs = 0L
        carriedUrgencyCreditMs = 0L
        renderCostApplicability = RenderCostApplicability()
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
        tierTransitionCount = 0
        warmupUntilMs = 0L
        warmupTriggerReason = ""
        ignoredWarmupHitchCount = 0
        consecutiveWarmupHitchCount = 0
        frameP95DemotionCount = 0
        promotedSinceLastFrameP95Demote = true
        tierStableStartTimeMs = nowMs
        lastTimeToPromotionMs = timeToPromotionMs(nowMs)
        // Invalidate the published plan; the next frame boundary publishes a fresh epoch.
        synchronized(qualityPlanLock) { publishedQualityPlan = null }
        // Auditable reset. The re-synced device latches are printed because they are deliberately *not*
        // cleared here — a reader must be able to see that a reset kept the pressure latch (and so can
        // expect the ladder to re-enter immediately) rather than inferring it from a cadence sequence
        // that appears to walk backwards.
        Log.i(
            TAG,
            "Reset (session state cleared; device latches re-synced): tier=${currentTier.name} " +
                "cadence=${targetTrackerCadenceHz}Hz thermal=$thermalStatus memPressure=$isMemoryPressured"
        )
    }

    /**
     * WS-2: session boundary for a Lens/filter switch.
     *
     * Performs the full [reset] (clearing package-specific state: frame budget, content floor,
     * published plan, attribution, transition reason, back-off counters) and then:
     * - **Carries bounded device-load urgency** when the previous Lens was overloaded (frame p95
     *   over budget, thermal MODERATE+, or memory pressure). The new Lens's dwell is already
     *   satisfied and the first sustained overloaded window gets the demote delay pre-seeded, so an
     *   overloaded filter can act within about one frame window instead of waiting out 3 s + 1.5 s
     *   again. The credit expires unused after [SWITCH_URGENCY_WINDOW_MS] and never outlives the
     *   switch.
     * - **Starts the documented 3 s filter-switch warm-up** (single isolated >100 ms compile hitch
     *   ignored; sustained slowness is still measured and demoted during warm-up).
     */
    @Synchronized
    @JvmOverloads
    fun resetForLensSwitch(nowMs: Long = System.currentTimeMillis(), packageId: String? = null) {
        val overloadedBeforeSwitch = highLoadStartTimeMs != 0L ||
            (frameTimeP95Ms.isFinite() && frameTimeP95Ms > maxFrameP95Ms) ||
            thermalStatus >= ThermalMonitor.THERMAL_STATUS_MODERATE ||
            isMemoryPressured
        reset(nowMs)
        // WS-2: the switch itself is the change the dwell guards against, so the dwell is satisfied
        // at the boundary; the 1.5 s demote hysteresis still requires sustained overload (and the
        // warm-up hitch filter still ignores an isolated compile hitch). Without this, a heavy
        // filter entered from a healthy one could never act inside a short tour dwell (3 s dwell +
        // 1.5 s delay = 4.5 s). Carried urgency additionally pre-seeds the demote delay.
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

    /**
     * Updates tracker telemetry inputs (tracker rate in Hz, result age at render in ms,
     * conversionMs, and inferenceMs). Ignored for age/inference during the warm-up window.
     */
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

    /**
     * Records a single frame duration and evaluates hysteresis & degradation/promotion rules.
     * Preallocates all buffers to guarantee zero GC allocations in the frame loop.
     *
     * Rules:
     * - `durationMs` is used ONLY when `isContinuousRender == true` (`RENDERMODE_CONTINUOUSLY`).
     *   When `isContinuousRender == false`, `durationMs` is ignored.
     * - During warm-up (`isInWarmup(nowMs)`), `resultAgeAtRenderMs`, `conversionMs`, and `inferenceMs`
     *   are NOT fed into governor decisions, and a single isolated render frame `> 100 ms`
     *   (shader-compile hitch) is ignored for `frameWindow` without hiding sustained slowness.
     */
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

    // X5.2: tracker-cost capability and thermal action derivation live in TrackingPolicy and
    // SafetyController respectively; governor retains the legacy visual ladder coordination.

    /**
     * Evaluates governor rules at `nowMs` enforcing the 3-second dwell window,
     * 1.5-second demotion hysteresis (`frameTimeP95Ms > maxFrameP95Ms`), and post-warmup
     * promotion headroom (`frameTimeP95Ms <= headroomFrameP95Ms`) with promotion backoff.
     */
    @Synchronized
    fun evaluate(nowMs: Long) {
        // Release the device-environment latch if the platform has shown sustained clearance. This
        // runs before the overload test so a recovered device is not demoted on the same evaluation
        // that discovered the recovery; it does not alter the hysteresis below in any way, it only
        // decides whether `isMemoryPressured` is still true when that test reads it. The latch is
        // preserved across Lens resets by `reset()` — recovery is a device fact, not a session one.
        // X5.2: thermal/memory safety ownership lives in SafetyController. This preserves the exact
        // memory-recovery + thermal-action refresh order before the overload test.
        safetyController.evaluate(nowMs)
        if (tierStableStartTimeMs == 0L) {
            tierStableStartTimeMs = nowMs
        }
        if (frameP95DemotionCount > 0 && (nowMs - tierStableStartTimeMs) >= backoffResetStableMs) {
            frameP95DemotionCount = 0
            promotedSinceLastFrameP95Demote = true
        }

        // WS-2: carried switch urgency is bounded in time. Once its window passes it is dropped, so
        // a new Lens that stayed healthy is never treated as an extension of the previous overload.
        if (carriedUrgencyUntilMs != 0L && nowMs > carriedUrgencyUntilMs) {
            carriedUrgencyUntilMs = 0L
            carriedUrgencyCreditMs = 0L
        }

        val inWarmup = isInWarmup(nowMs)
        if (inWarmup) {
            headroomStartTimeMs = 0L
        }

        // WS-2: fresh, epoch-scoped attribution. Stale, previous-generation or absent evidence is
        // UNKNOWN and falls back conservatively to the applicable render-cost ladder without
        // touching tracker cadence (tracker steps require demonstrated tracker/CPU contention).
        // WS-4: the same fresh GPU_BOUND verdict gates the capability-scoped post-scale overlay,
        // and is updated before the dwell early-return so the overlay never sticks stale.
        val freshCause = freshLoadCause(nowMs)
        gpuBoundOverlayActive = freshCause == LoadCause.GPU_BOUND

        // X5.4: certified runtime controls observe measured evidence independently of the legacy
        // visual ladder. They never change authored appearance and freeze under safety/warm-up.
        val runtimeFrameOverloaded = frameTimeP95Ms.isFinite() &&
            frameTimeP95Ms > maxFrameP95Ms &&
            !displayCapSuppressesFrameP95(nowMs)
        runtimePerformanceController.observe(
            nowMs = nowMs,
            evidence = RuntimePerformanceEvidence(
                frameP95Overloaded = runtimeFrameOverloaded,
                gpuBound = gpuBoundOverlayActive,
                inWarmup = inWarmup,
                safetyFloorOrSuspended = thermalActionLevel == ThermalActionLevel.FLOOR ||
                    thermalActionLevel == ThermalActionLevel.SUSPEND ||
                    isEmergencyWorkloadSuspended,
                memoryPressured = isMemoryPressured
            )
        )

        // Strict dwell check: NO changes inside the dwell window
        if (nowMs - lastChangeTimeMs < dwellWindowMs) {
            lastTimeToPromotionMs = timeToPromotionMs(nowMs)
            return
        }

        val rawFrameP95Overload = frameTimeP95Ms > maxFrameP95Ms
        // Category 9 P2.4: a display-capped frame is not an engine problem and demoting cannot fix
        // it. Only the frame-p95 test is suppressed — thermal, memory and tracker-cost conditions
        // below are untouched, so a genuinely hot or starved device still demotes.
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
                // WS-2: a carried switch credit pre-seeds the demote delay for the first sustained
                // overloaded window of the new Lens, then is consumed (bounded, one-shot).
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
                val prevTier = currentTier
                if (degradeOneStep(
                        nowMs,
                        allowVisualTierDemotion = renderOrThermalOverloaded,
                        reason = reason,
                        thermalAction = thermalActionLevel,
                        loadCause = freshCause,
                        trackerCostOverloaded = trackerCostOverloaded
                    )
                ) {
                    lastChangeTimeMs = nowMs
                    if (currentTier != prevTier) {
                        tierStableStartTimeMs = nowMs
                    }
                    if (isFrameP95Overload) {
                        if (promotedSinceLastFrameP95Demote || frameP95DemotionCount == 0) {
                            frameP95DemotionCount = (frameP95DemotionCount + 1).coerceAtMost(PROMOTE_BACKOFF_SCHEDULE_MS.size)
                            promotedSinceLastFrameP95Demote = false
                        }
                        tierStableStartTimeMs = nowMs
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
                    val prevTier = currentTier
                    val reason = String.format(Locale.US, "promote:headroom(frameP95=%.1fms)", frameTimeP95Ms)
                    if (promoteOneStep(nowMs, reason)) {
                        lastChangeTimeMs = nowMs
                        promotedSinceLastFrameP95Demote = true
                        if (currentTier != prevTier) {
                            tierStableStartTimeMs = nowMs
                        }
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
     * Executes the README Section 13 degradation priority order:
     * 1. Reduce tracker cadence (minimum 15 Hz), then analysis size (minimum [minAnalysisLongEdgePx]).
     * 2. Move to a lower package tier and disable its specified behaviors (ONLY when [allowVisualTierDemotion] is true).
     * 3. Reduce LOD and texture size (ONLY when [allowVisualTierDemotion] is true).
     * 4. Reduce occluder segment counts (ONLY when [allowVisualTierDemotion] is true).
     * 5. Reduce preview quality ONLY with explicit product/debug approval ([allowPreviewQualityReduction]).
     */
    private fun degradeOneStep(
        nowMs: Long,
        allowVisualTierDemotion: Boolean,
        reason: String,
        thermalAction: ThermalActionLevel = ThermalActionLevel.NONE,
        loadCause: LoadCause = LoadCause.UNKNOWN,
        trackerCostOverloaded: Boolean = false
    ): Boolean {
        // Phase 3: thermal severity selects a different cost centre order. GRADED keeps the exact
        // pre-Phase-3 ladder; HEAVY sheds the render-cost steps first; FLOOR is atomic and one-shot.
        // SUSPEND carries the same floor plus the immediate emergency latch set by
        // `updateThermalActionLevel`. Thermal/memory ordering is untouched by WS-2 arbitration.
        if (thermalAction == ThermalActionLevel.SUSPEND ||
            thermalAction == ThermalActionLevel.FLOOR
        ) {
            if (isXacaPinnedPlanMode) return applyXacaSafetyFloor(reason)
            return applyThermalFloor(reason)
        }
        if (thermalAction == ThermalActionLevel.HEAVY) {
            if (isXacaPinnedPlanMode) return degradeXacaHeavySafetyStep(reason)
            return degradeThermalHeavyStep(reason)
        }

        // WS-2: bottleneck-aware arbitration.
        // - Fresh CPU_BOUND / TRACKER_WAIT or a measured tracker-cost overload: tracker steps first,
        //   then the ordinary render-cost ladder.
        // - Everything else — fresh GPU_BOUND, and the UNKNOWN fallback for stale, previous-epoch or
        //   unavailable attribution — skips the tracker steps. Tracker cadence is reduced only on
        //   demonstrated tracker/CPU contention, never merely because attribution is missing or
        //   stale; the fallback is therefore the applicable render-cost ladder, not the legacy
        //   cadence-first order.
        val allowTrackerSteps = trackingPolicy.shouldTakeTrackerStep(loadCause, trackerCostOverloaded)

        if (allowTrackerSteps) {
            // Priority 1a: Reduce tracker cadence down to 15 Hz floor (TrackingPolicy owns state)
            if (trackingPolicy.degradeCadenceOneStep()) {
                lastDegradationStep = DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE
                recordTransitionReason(reason)
                Log.w(TAG, "Degraded Step 1a ($reason): tracker cadence -> ${targetTrackerCadenceHz}Hz")
                return true
            }

            // Priority 1b: Reduce analysis frame size down to minAnalysisLongEdgePx floor (default 320)
            if (trackingPolicy.degradeAnalysisOneStep()) {
                lastDegradationStep = DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE
                recordTransitionReason(reason)
                Log.w(TAG, "Degraded Step 1b ($reason): analysis long edge -> ${targetAnalysisSizePx}px")
                return true
            }
        }

        // X5.3: under a pinned XACA execution plan, ordinary runtime overload must not change the
        // authored visual appearance (AA/OIT/tier/texture/occluder/preview). Tracker contention
        // above is still handled by the independent TrackingPolicy.
        if (isXacaPinnedPlanMode) return false

        // Priority 1c (R6): demote AA (TAA -> MSAA -> off) before any visual-tier change. AA is a
        // render-cost knob, not a package visual tier, so it degrades under load regardless — but
        // WS-2 skips it when the active package requests neither TAA nor MSAA (an inert step).
        if (renderCostApplicability.hasTaa && !governorDisableTaa) {
            governorDisableTaa = true
            lastDegradationStep = DegradationStep.AA_QUALITY
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Step 1c ($reason): TAA disabled")
            return true
        }
        if (renderCostApplicability.hasMsaa && !governorDisableMsaa) {
            governorDisableMsaa = true
            lastDegradationStep = DegradationStep.AA_QUALITY
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Step 1c ($reason): MSAA disabled")
            return true
        }

        // Visual quality tiers (Steps 2-5) must NEVER be demoted by tracker age/cost alone!
        if (!allowVisualTierDemotion) {
            return false
        }

        // Priority 1d (S3-1): shed the opt-in four-layer OIT peel before touching any package tier.
        // Snap calls OIT "a significant cost"; unlike the AA overlays above it changes the rendered
        // transparency order, so it sits behind `allowVisualTierDemotion` to preserve the rule that
        // visual output is never demoted by tracker age or cost alone. WS-2 skips it when the
        // active package declares no OIT layers.
        if (renderCostApplicability.hasOit && !governorDisableOit) {
            governorDisableOit = true
            lastDegradationStep = DegradationStep.OIT_QUALITY
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Step 1d ($reason): OIT peel disabled")
            return true
        }

        // Priority 2: Move to a lower package tier (A -> B -> C), respecting packageMinTier
        val nextLowerTier = when (currentTier) {
            Tier.A -> Tier.B
            Tier.B -> Tier.C
            Tier.C -> Tier.C
        }
        val clampedLowerTier = TierPolicy.clampToMinTier(nextLowerTier, packageMinTier)
        if (clampedLowerTier != currentTier) {
            currentTier = clampedLowerTier
            tierTransitionCount++
            // Align tier texture cap with the newly entered tier if higher
            val tierDefaultTex = when (currentTier) {
                Tier.A -> TEXTURE_MAX_HIGH
                Tier.B -> TEXTURE_MAX_MED
                Tier.C -> TEXTURE_MAX_LOW
            }
            if (maxTextureSize > tierDefaultTex) {
                maxTextureSize = tierDefaultTex
            }
            lastDegradationStep = DegradationStep.PACKAGE_TIER_AND_BEHAVIORS
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Step 2 ($reason): package tier -> ${currentTier.name} at $nowMs")
            return true
        }

        // Priority 3: Reduce LOD and texture size (1024 -> 512 -> 256)
        if (maxTextureSize > TEXTURE_MAX_LOW) {
            maxTextureSize = if (maxTextureSize > TEXTURE_MAX_MED) TEXTURE_MAX_MED else TEXTURE_MAX_LOW
            lastDegradationStep = DegradationStep.LOD_AND_TEXTURE_SIZE
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Step 3 ($reason): maxTextureSize -> $maxTextureSize")
            return true
        }

        // Priority 4: Reduce occluder segment counts (16x24 -> 12x18 -> 8x12)
        if (occluderLatSegments > 8 || occluderLonSegments > 12) {
            if (occluderLatSegments > 12) {
                occluderLatSegments = 12
                occluderLonSegments = 18
            } else {
                occluderLatSegments = 8
                occluderLonSegments = 12
            }
            lastDegradationStep = DegradationStep.OCCLUDER_SEGMENTS
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Step 4 ($reason): occluder segments -> ${occluderLatSegments}x${occluderLonSegments}")
            return true
        }

        // Priority 5: Reduce preview quality ONLY with explicit debug/config flag
        if (allowPreviewQualityReduction && !isPreviewQualityReduced) {
            isPreviewQualityReduced = true
            lastDegradationStep = DegradationStep.PREVIEW_QUALITY
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Step 5 ($reason): preview quality reduced (explicit flag enabled)")
            return true
        }

        return false
    }

    /**
     * SEVERE thermal step: shed the expensive render-cost features before touching the tracker.
     *
     * The normal ladder starts with tracker cadence so a transient frame-time spike cannot demote
     * visual quality. A SEVERE thermal status is a device fact, and the reference's remedy is to back
     * off rendering work, so the order is inverted for this cause only. The frame/memory order is
     * untouched (it stays in [degradeOneStep]'s pre-Phase-3 path).
     */
    private fun degradeThermalHeavyStep(reason: String): Boolean {
        if (!governorDisableTaa) {
            governorDisableTaa = true
            lastDegradationStep = DegradationStep.AA_QUALITY
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Thermal heavy ($reason): TAA disabled")
            return true
        }
        if (!governorDisableMsaa) {
            governorDisableMsaa = true
            lastDegradationStep = DegradationStep.AA_QUALITY
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Thermal heavy ($reason): MSAA disabled")
            return true
        }
        if (!governorDisableOit) {
            governorDisableOit = true
            lastDegradationStep = DegradationStep.OIT_QUALITY
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Thermal heavy ($reason): OIT peel disabled")
            return true
        }

        val nextLowerTier = when (currentTier) {
            Tier.A -> Tier.B
            Tier.B -> Tier.C
            Tier.C -> Tier.C
        }
        val clampedLowerTier = TierPolicy.clampToMinTier(nextLowerTier, packageMinTier)
        if (clampedLowerTier != currentTier) {
            currentTier = clampedLowerTier
            tierTransitionCount++
            val tierDefaultTex = when (currentTier) {
                Tier.A -> TEXTURE_MAX_HIGH
                Tier.B -> TEXTURE_MAX_MED
                Tier.C -> TEXTURE_MAX_LOW
            }
            if (maxTextureSize > tierDefaultTex) {
                maxTextureSize = tierDefaultTex
            }
            lastDegradationStep = DegradationStep.PACKAGE_TIER_AND_BEHAVIORS
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Thermal heavy ($reason): package tier -> ${currentTier.name}")
            return true
        }

        if (maxTextureSize > TEXTURE_MAX_LOW) {
            maxTextureSize = if (maxTextureSize > TEXTURE_MAX_MED) TEXTURE_MAX_MED else TEXTURE_MAX_LOW
            lastDegradationStep = DegradationStep.LOD_AND_TEXTURE_SIZE
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Thermal heavy ($reason): maxTextureSize -> $maxTextureSize")
            return true
        }

        if (occluderLatSegments > 8 || occluderLonSegments > 12) {
            if (occluderLatSegments > 12) {
                occluderLatSegments = 12
                occluderLonSegments = 18
            } else {
                occluderLatSegments = 8
                occluderLonSegments = 12
            }
            lastDegradationStep = DegradationStep.OCCLUDER_SEGMENTS
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Thermal heavy ($reason): occluder segments -> ${occluderLatSegments}x${occluderLonSegments}")
            return true
        }

        // Only after every render-cost step is exhausted does the thermal path touch the tracker.
        if (trackingPolicy.degradeCadenceOneStep()) {
            lastDegradationStep = DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Thermal heavy ($reason): tracker cadence -> ${targetTrackerCadenceHz}Hz")
            return true
        }

        if (trackingPolicy.degradeAnalysisOneStep()) {
            lastDegradationStep = DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE
            recordTransitionReason(reason)
            Log.w(TAG, "Degraded Thermal heavy ($reason): analysis long edge -> ${targetAnalysisSizePx}px")
            return true
        }

        return false
    }

    /**
     * CRITICAL/EMERGENCY/SHUTDOWN thermal floor, applied **once** per escalation.
     *
     * One-step-per-dwell would need five to eight dwells to reach the floor; the acceptance requires
     * the cost to be shed within one. This sets the existing knobs atomically, then lets the normal
     * plan publication carry the result. The content floor still wins for the tier, and no preview
     * quality flag is touched (P98 remains out of scope).
     */
    private fun applyThermalFloor(reason: String): Boolean {
        if (lastAppliedThermalAction == ThermalActionLevel.FLOOR) return false

        var changed = false
        if (!governorDisableTaa) {
            governorDisableTaa = true
            changed = true
        }
        if (!governorDisableMsaa) {
            governorDisableMsaa = true
            changed = true
        }
        if (!governorDisableOit) {
            governorDisableOit = true
            changed = true
        }

        val floorTier = TierPolicy.clampToMinTier(Tier.C, packageMinTier)
        if (currentTier != floorTier) {
            currentTier = floorTier
            tierTransitionCount++
            changed = true
        }
        if (maxTextureSize > TEXTURE_MAX_LOW) {
            maxTextureSize = TEXTURE_MAX_LOW
            changed = true
        }
        if (occluderLatSegments > 8) {
            occluderLatSegments = 8
            changed = true
        }
        if (occluderLonSegments > 12) {
            occluderLonSegments = 12
            changed = true
        }
        if (trackingPolicy.applySafetyFloor()) {
            changed = true
        }

        // Latch even when every field was already at the floor: the point is to stop re-applying on
        // every dwell, not to require a visible transition each time.
        safetyController.markThermalFloorApplied()
        if (!changed) return false

        lastDegradationStep = DegradationStep.THERMAL_FLOOR
        recordTransitionReason("$reason(thermalFloor)")
        Log.w(
            TAG,
            "Degraded Thermal floor ($reason): AA off, OIT off, tier=${currentTier.name}, " +
                "texture=$maxTextureSize, occluders=${occluderLatSegments}x${occluderLonSegments}, " +
                "cadence=${targetTrackerCadenceHz}Hz, analysis=${targetAnalysisSizePx}px"
        )
        return true
    }

    /**
     * X5.3 safety-only floor for a pinned XACA plan: applies the tracker safety floor and latches
     * the thermal action, but leaves the immutable authored visual configuration untouched.
     */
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

    /** X5.3 SEVERE thermal for a pinned XACA plan: tracker safety only, no visual changes. */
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

    /**
     * Promotes quality one step in reverse order after 10s of sustained headroom.
     */
    private fun promoteOneStep(nowMs: Long, reason: String): Boolean {
        if (isXacaPinnedPlanMode) {
            // Only tracking policy state can recover; pinned visuals are immutable.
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
        // Restore preview quality first if it was reduced
        if (isPreviewQualityReduced) {
            isPreviewQualityReduced = false
            recordTransitionReason(reason)
            Log.i(TAG, "Promoted ($reason): restored full preview quality")
            return true
        }

        // Restore occluder segments
        if (occluderLatSegments < 16 || occluderLonSegments < 24) {
            if (occluderLatSegments < 12) {
                occluderLatSegments = 12
                occluderLonSegments = 18
            } else {
                occluderLatSegments = 16
                occluderLonSegments = 24
            }
            recordTransitionReason(reason)
            Log.i(TAG, "Promoted ($reason): occluder segments -> ${occluderLatSegments}x${occluderLonSegments}")
            return true
        }

        // Promote package tier (C -> B -> A) and corresponding texture size, stopping at the best tier
        // this device may use. Promoting past the ceiling was the first half of the trap: the runtime
        // tier reached A, the renderer still composed B, and nothing could ever promote again.
        if (currentTier.ordinal > maxAttainableTier().ordinal) {
            currentTier = when (currentTier) {
                Tier.C -> Tier.B
                Tier.B -> Tier.A
                Tier.A -> Tier.A
            }
            tierTransitionCount++
            maxTextureSize = when (currentTier) {
                Tier.A -> TEXTURE_MAX_HIGH
                Tier.B -> TEXTURE_MAX_MED
                Tier.C -> TEXTURE_MAX_LOW
            }
            recordTransitionReason(reason)
            Log.i(TAG, "Promoted ($reason): package tier -> ${currentTier.name} at $nowMs")
            return true
        }

        // Restore texture size if still below high cap
        if (maxTextureSize < TEXTURE_MAX_HIGH) {
            maxTextureSize = if (maxTextureSize < TEXTURE_MAX_MED) TEXTURE_MAX_MED else TEXTURE_MAX_HIGH
            recordTransitionReason(reason)
            Log.i(TAG, "Promoted ($reason): maxTextureSize -> $maxTextureSize")
            return true
        }

        // S3-1: restore the OIT peel, mirroring its position below the package-tier and texture
        // steps in the degradation ladder.
        if (governorDisableOit) {
            governorDisableOit = false
            lastDegradationStep = DegradationStep.OIT_QUALITY
            recordTransitionReason(reason)
            Log.i(TAG, "Promoted ($reason): OIT peel re-enabled")
            return true
        }

        // Restore analysis size up to ANALYSIS_SIZE_HIGH_PX (320) or irisAnalysisSizePx (480/640) when iris tracking is required
        val highPx = trackingPolicy.highAnalysisPx()
        if (trackingPolicy.promoteAnalysisOneStep(highPx)) {
            recordTransitionReason(reason)
            Log.i(TAG, "Promoted ($reason): analysis size -> ${targetAnalysisSizePx}px")
            return true
        }

        // Restore tracker cadence up to 30 Hz ceiling
        if (trackingPolicy.promoteCadenceOneStep()) {
            recordTransitionReason(reason)
            Log.i(TAG, "Promoted ($reason): tracker cadence -> ${targetTrackerCadenceHz}Hz")
            return true
        }

        // R6: restore AA last (MSAA first, then TAA), mirroring the degradation order.
        if (governorDisableMsaa) {
            governorDisableMsaa = false
            recordTransitionReason(reason)
            Log.i(TAG, "Promoted ($reason): MSAA re-enabled")
            return true
        }
        if (governorDisableTaa) {
            governorDisableTaa = false
            recordTransitionReason(reason)
            Log.i(TAG, "Promoted ($reason): TAA re-enabled")
            return true
        }

        return false
    }

}
