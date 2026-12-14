package com.example.engine.debug

import com.example.engine.capture.FrameClock

/**
 * Category 9 Phase 0 — Lens Activation Time (LAT).
 *
 * The reference's only *hard* activation budget is LAT < 650 ms, measured package-ready → first
 * presented frame, and it is a precondition for running a Lens as an ad. Before Phase 0 the engine
 * had no activation-time probe anywhere in `app/src/main/java` (grepping `activation`/`firstFrame`
 * matched only video-recorder timestamps), so the budget was unverifiable.
 *
 * The clock domain is [FrameClock.elapsedRealtimeNs] — the same monotonic base the rest of the engine
 * uses — so LAT is directly comparable with every other Phase-0 timing.
 *
 * This measures **this device's** LAT, not the reference's published figure: the reference measures on
 * an unnamed benchmark device, so only the 650 ms threshold transfers, never the number.
 */
class ActivationTimer(private val clock: () -> Long = { FrameClock.elapsedRealtimeNs() }) {

    /** The reference's hard budget for running a Lens as an advertisement. */
    val budgetMs: Float = 650f

    private var readyNs: Long = -1L
    private var activationNs: Long = -1L

    /**
     * Monotonic generation, bumped on every [markPackageReady].
     *
     * Arming happens on the main thread, potentially while the GL thread is *inside* `onDrawFrame`
     * for the previous Lens. Without this, that in-flight frame's completion call closes the new
     * measurement a fraction of a millisecond after arming — producing sub-frame LATs (0.11 ms,
     * 0.94 ms on device) that describe nothing. The frame that closes a generation must have
     * *started* after the arming instant, and this counter is what lets the frame loop say so.
     */
    @Volatile
    var generation: Long = 0L
        private set

    /** Measured activation time in ms for the current Lens, or [Float.NaN] until one is presented. */
    var activationMs: Float = Float.NaN
        private set

    /** True between [markPackageReady] and the first presented frame. */
    val isMeasuring: Boolean get() = readyNs >= 0L && activationNs < 0L

    val availability: MetricAvailability
        get() = if (activationNs >= 0L) MetricAvailability.MEASURED else MetricAvailability.UNAVAILABLE

    /**
     * Why the probe has no value. An unavailable metric must explain itself: "this device/platform does
     * not support it" and "the engine never armed the probe" are different problems with different
     * owners, and an opaque `n/a` cannot tell them apart.
     */
    val state: ActivationProbeState
        get() = when {
            activationNs >= 0L -> ActivationProbeState.MEASURED
            readyNs >= 0L -> ActivationProbeState.AWAITING_FIRST_FRAME
            else -> ActivationProbeState.NOT_ARMED
        }

    val isWithinBudget: Boolean
        get() = activationMs.isFinite() && activationMs < budgetMs

    /**
     * Arms the probe. Call at the instant the Lens is **selected** — the moment the user perceives the
     * switch — not once its resources are already ready.
     *
     * The earlier ready-gated arming could never produce a value: readiness was only observable at the
     * end of a frame, and the first presented frame was then the *same* frame, so the probe either
     * closed at ≈0 ms or never closed at all. Arming at selection measures the interval that actually
     * matters (selection → first frame rendered with the new Lens) and has a real magnitude.
     *
     * Restarts any in-flight measurement and bumps [generation], so a frame already in progress for
     * the previous Lens cannot close this one.
     */
    fun markPackageReady(nowNs: Long = clock()) {
        readyNs = nowNs
        activationNs = -1L
        activationMs = Float.NaN
        generation++
    }

    /**
     * Marks a presented frame. Only the first frame presented **strictly after** arming closes the
     * measurement; a frame at the arming instant is ignored, so the probe can never report the
     * degenerate `0 ms` of a same-frame arm-close.
     *
     * @param frameGeneration the [generation] observed when this frame **began**. A frame that began
     *   before the current arming belongs to the previous Lens and must not close this measurement —
     *   that was the in-flight-completion defect.
     */
    @JvmOverloads
    fun markFramePresented(nowNs: Long = clock(), frameGeneration: Long = generation) {
        if (readyNs < 0L || activationNs >= 0L) return
        if (frameGeneration != generation) return
        if (nowNs <= readyNs) return
        activationNs = nowNs
        activationMs = (nowNs - readyNs) / 1_000_000.0f
    }

    fun reset() {
        readyNs = -1L
        activationNs = -1L
        activationMs = Float.NaN
        generation++
    }
}

/** Why an activation measurement is or is not available. See [ActivationTimer.state]. */
enum class ActivationProbeState {
    /** Never armed — no Lens selection was observed. A wiring problem, not a capability gap. */
    NOT_ARMED,

    /** Armed at selection; waiting for the first frame rendered with the new Lens. */
    AWAITING_FIRST_FRAME,

    /** A value was produced. */
    MEASURED
}
