package com.example.engine.signal

import com.example.engine.pkg.FaceRegions
import com.example.engine.pkg.UvRegistry

/**
 * One 1-Euro parameter set for one anatomical band of control points (Flow 2 — F4).
 *
 * Every field is a direct argument of [OneEuroFilter]; see that class for the cutoff law
 * `cutoff = minCutoff + beta * max(0, speed - deadband) + highVelocityBoost`.
 *
 * This type carries **no** smoothing logic of its own — it is the data half of the regional
 * configuration, so that the parameter table can be read, asserted and re-tuned without touching
 * the filter or the smoother.
 *
 * @property name short stable identifier of the region band (`"rigid"`, `"neutral"`, `"mobile"`).
 *   Retained when a field is overridden, so a profile always names the anatomy it came from.
 * @property minCutoff rest-state cutoff in Hz. The single most important field here: with no
 *   measured speed the 1-Euro cutoff collapses to exactly this value (asserted by
 *   `DenseFlowF2UnitTest.testStationaryFramesWithNoiseProduceNegligibleFlowAndNoAdaptationBoost`), so a lower
 *   `minCutoff` *is* the heavier stationary smoothing.
 * @property beta cutoff gain per unit of measured speed, in normalised-crop units per second.
 *   How much a region trusts its own low-speed measurement. High beta lets measurement noise
 *   inflate the cutoff, so it is scaled down towards the rigid end.
 * @property dCutoff cutoff in Hz of the low-pass that filters the speed derivative. Uniform across
 *   the region bands — it filters the *tracker's* derivative noise process, which is the same in
 *   every region, not an anatomical quantity.
 * @property highVelocityBeta gain of the coherent high-velocity boost. This is the term that
 *   releases the smoothing during fast motion, so it is deliberately identical in every band:
 *   the same head motion produces the same speed in every region, and a region whose rest-state
 *   smoothing is heavier (rigid) needs the release at least as much as a mobile one.
 * @property highSpeedThreshold speed, measured above [deadband], at which the high-velocity boost
 *   engages. Also a tracker-motion scale rather than an anatomical one, hence uniform. Retains the
 *   pre-F4 hand-tuned `0.08` normalised-crop units per second.
 * @property deadband region noise floor in normalised-crop units per second, subtracted from the
 *   speed estimate before it drives the proportional `beta * speed` term. This is the research's
 *   "region-wise noise threshold": below the floor a region sits at exactly `minCutoff` instead of
 *   letting its own jitter widen the filter. It is deliberately not applied to the high-velocity
 *   boost, whose [highSpeedThreshold] is a real-motion gate — see [OneEuroFilter] for why.
 */
data class LandmarkFilterProfile(
    val name: String,
    val minCutoff: Float,
    val beta: Float,
    val dCutoff: Float,
    val highVelocityBeta: Float,
    val highSpeedThreshold: Float,
    val deadband: Float
) {
    init {
        require(name.isNotBlank()) { "profile name must not be blank" }
        require(minCutoff.isFinite() && minCutoff > 0f) { "$name: minCutoff must be finite and > 0, was $minCutoff" }
        require(beta.isFinite() && beta >= 0f) { "$name: beta must be finite and >= 0, was $beta" }
        require(dCutoff.isFinite() && dCutoff > 0f) { "$name: dCutoff must be finite and > 0, was $dCutoff" }
        require(highVelocityBeta.isFinite() && highVelocityBeta >= 0f) {
            "$name: highVelocityBeta must be finite and >= 0, was $highVelocityBeta"
        }
        require(highSpeedThreshold.isFinite() && highSpeedThreshold > 0f) {
            "$name: highSpeedThreshold must be finite and > 0, was $highSpeedThreshold"
        }
        require(deadband.isFinite() && deadband >= 0f) { "$name: deadband must be finite and >= 0, was $deadband" }
    }
}

/**
 * ControlPointFilterProfiles (Flow 2 — F4): region-specific 1-Euro profiles for the
 * [FaceRegions.CONTROL_POINT_INDICES] control points.
 *
 * ## Why this exists
 *
 * Before F4 `ControlPointSmoother` applied one parameter set to every control point, so the
 * forehead and the inner mouth were smoothed by the same cutoff. Research basis SIGA §7.1(d)
 * (digest `04_SIGA_and_mediapipe_arcore.md`, "region-wise noise thresholds"): *"Per-region
 * one-euro or exponential smoothing with region-specific cutoff and region-specific deadband:
 * rigid regions (forehead, nose bridge) get a low cutoff (heavy smoothing, small deadband) because
 * their true motion is slow; mobile regions get a high cutoff (light smoothing) so lips/brows do
 * not lag. This alone removes a large fraction of the visible jitter caused by applying one cutoff
 * to all 478 points."*
 *
 * ## Region bands and index assignment
 *
 * Three bands, each an explicit profile, assigned per landmark by the region loop it belongs to in
 * [FaceRegions] (every listed loop is disjoint, so each control point has exactly one band):
 *
 * | Band      | Profile  | Assignable landmark sets                                                        |
 * |-----------|----------|---------------------------------------------------------------------------------|
 * | `RIGID`   | [RIGID]  | [FOREHEAD_ARC] (oval above the brow band) + [FaceRegions.NOSE_BRIDGE] + [FaceRegions.WARP_ANCHOR_LANDMARKS] |
 * | `NEUTRAL` | [NEUTRAL]| remainder of [FaceRegions.FACE_OVAL] (temples/jaw/chin) + [FaceRegions.RIGHT_CHEEK] + [FaceRegions.LEFT_CHEEK] |
 * | `MOBILE`  | [MOBILE] | eye contours, iris rings, eyebrow loops, [FaceRegions.LIPS_OUTER], [FaceRegions.MOUTH_INNER] |
 *
 * Anything outside those sets — including landmarks that are not control points at all — falls back
 * to [NEUTRAL] via [profileOf]; `ControlPointSmoother` only ever consults this for its own control
 * point indices, so an unlisted landmark is not filtered at all.
 *
 * This taxonomy is deliberately **not** [FaceRegionRigidity.Region]. That enum answers a different
 * question — which regions may be trusted as a *rigid pose reference*, for which the whole face rim
 * counts as rigid. A temporal smoother must not treat the jaw and chin as rigid: they carry speech
 * motion, and lagging them would trail the mask boundary and the `jawSlim`/`chinVLine` warps.
 * Hence the forehead arc is split out of the rim here.
 *
 * ## Parameter rationale
 *
 * `MOBILE` keeps the pre-F4 production values unchanged (`1.6 / 0.025 / 1.0 / 650 / 0.08`): those
 * were the values tuned for the most responsiveness-critical landmarks (the lip-corner tracking and
 * fast-sweep assertions in `SnapParityAuditFixesUnitTest`), so the mobile end of the taxonomy
 * preserves existing behaviour exactly rather than re-deriving it.
 *
 * The other two bands move away from that baseline only in the two fields that control *rest-state*
 * behaviour, and only in the direction that buys jitter suppression:
 *
 * - `minCutoff` 1.6 → 1.2 (neutral) → 0.7 (rigid), from the bandwidth each band's genuine motion
 *   occupies (head pose ≲ 1 Hz, speech/blink features several Hz). For the frame-to-frame
 *   alternating (Nyquist) jitter that dominates at rest, the discrete residual of this first-order
 *   stage is `1 / (1 + 2*tau/dt)` with `tau = 1/(2*pi*fc)` at `dt = 1/30 s`: 0.144 at 1.6 Hz, 0.112 at
 *   1.2 Hz and 0.068 at 0.7 Hz — i.e. the neutral band passes 1.3× and the rigid band 2.1× less of
 *   the same jitter than the pre-F4 configuration (`F4RegionFilterProfilesUnitTest` asserts this
 *   ordering on 120 real filter steps). The cost is phase lag on slow motion (group delay
 *   `1/(2*pi*fc)`: ~0.13 s and ~0.23 s); that is paid back by the unchanged high-velocity boost,
 *   which opens these bands as soon as motion is coherent and above threshold, so a nodding head
 *   still tracks.
 * - `beta` 0.025 → 0.020 → 0.010, scaled with the band's bandwidth so that low-speed measurement
 *   noise cannot inflate the cutoff of a band whose whole purpose is to be heavily smoothed. At the
 *   repo's own stationary-jitter stress amplitude (0.008 normalized units alternating at 30 fps,
 *   ≈ 0.5 units/s) the rigid band's proportional term contributes under 0.006 Hz.
 * - `deadband` 0.24 → 0.12 → 0.0: the derived noise floor is `2*sigma/dt` with the tracker's
 *   landmark noise `sigma = 0.002` normalized units (≈1 px on the 640 px analysis crop that
 *   `FaceRegionRigidity` calibrates its own constants against) at `dt = 1/30 s`, i.e.
 *   **0.12 units/s** — the magnitude a frame-to-frame derivative reaches from noise alone,
 *   cross-checked against this repo's hand-tuned `highSpeedThreshold` of 0.08 units/s for the same
 *   domain. The mobile band takes 2× that floor because its landmarks (iris ring fits, eyelids,
 *   inner mouth) come from the smallest and most self-occluded patches and are the noisiest set. The
 *   rigid band takes no floor at all: its `beta` is already too small for noise to move the cutoff,
 *   and any floor would only delay the genuinely slow motion these landmarks are supposed to follow
 *   — SIGA's own "small deadband" for rigid regions.
 *
 * Only the floor is region-specific; the release is not. The floor acts on the proportional term
 * alone, so no band ever becomes *less* responsive during real motion than it was before F4: the
 * `highVelocityBeta` release still triggers at the same `0.08` units/s in every band. That matters
 * most for the mobile band, whose landmarks genuinely move at 0.1–0.3 units/s during speech — a floor
 * folded into the release gate would have parked those lips inside the noise threshold and made them
 * lag exactly when the research says they must not.
 *
 * Deviations from the research, all deliberate: `dCutoff`, `highVelocityBeta` and
 * `highSpeedThreshold` are uniform across bands (see [LandmarkFilterProfile]); the research's
 * per-region values are not tabulated and its deadband is not given in units, so the numbers above
 * are hand-set starting points derived from this signal chain, not reproduced constants. They are
 * expected to move under on-device tuning — see the F4 report's device-tuning section.
 *
 * ## Reconciliation of the pre-existing taxonomy claim
 *
 * The codebase taxonomy describes `ControlPointSmoother.kt` as *"Applies per-vertex / regional
 * adaptive 1-Euro smoothing across 478 face mesh vertices with dynamic beta gains for mouth/eyes vs
 * rigid forehead/nose."* After F4 the **second half is true and asserted**: the beta and cutoff
 * gains really do differ per region for exactly those two groups. The **first half was and remains
 * wrong**: smoothing is not applied across all 478 vertices — only the 169 control points are
 * filtered and the other 309 landmarks pass through untouched, which R1's own test asserts
 * (`testControlPointSmootherReducesStationaryJitterAndLeavesNonControlPointsUntouched`).
 */
object ControlPointFilterProfiles {

    /**
     * Rigid band — forehead/temple arc of the face rim, the whole nasal bridge loop, and the nose
     * ridge/ala warp anchors. Heaviest smoothing, lowest cutoffs, no noise floor.
     */
    val RIGID = LandmarkFilterProfile(
        name = "rigid",
        minCutoff = 0.7f,
        beta = 0.010f,
        dCutoff = 1.0f,
        highVelocityBeta = 650.0f,
        highSpeedThreshold = 0.08f,
        deadband = 0.0f
    )

    /**
     * Neutral band — the temples/jaw/chin remainder of the face rim plus both cheek loops. The
     * compromise band: `minCutoff` between [RIGID] and [MOBILE] and one noise floor, because the
     * jaw and cheeks carry real expression motion but far less than lips or eyelids.
     */
    val NEUTRAL = LandmarkFilterProfile(
        name = "neutral",
        minCutoff = 1.2f,
        beta = 0.020f,
        dCutoff = 1.0f,
        highVelocityBeta = 650.0f,
        highSpeedThreshold = 0.08f,
        deadband = 0.12f
    )

    /**
     * Mobile band — eyelids, iris rings, eyebrows, outer lips and inner mouth. Lightest smoothing
     * and the widest noise floor, because these are the fastest-moving landmarks and (for the iris
     * and mouth interior) the noisiest. Carries the pre-F4 production parameters verbatim.
     */
    val MOBILE = LandmarkFilterProfile(
        name = "mobile",
        minCutoff = 1.6f,
        beta = 0.025f,
        dCutoff = 1.0f,
        highVelocityBeta = 650.0f,
        highSpeedThreshold = 0.08f,
        deadband = 0.24f
    )

    /**
     * Bottom of the eyebrow band in canonical UV space: the lowest `v` of the two eyebrow loops,
     * i.e. the brow line. Derived from [FaceRegions] and [UvRegistry.CANONICAL_UVS] rather than
     * hand-picked, so the forehead/rim split follows the pinned topology.
     */
    private val BROW_BAND_BOTTOM_V: Float = maxOf(
        FaceRegions.RIGHT_EYEBROW.maxOf { UvRegistry.CANONICAL_UVS[it * 2 + 1] },
        FaceRegions.LEFT_EYEBROW.maxOf { UvRegistry.CANONICAL_UVS[it * 2 + 1] }
    )

    /**
     * The forehead/temple arc: the [FaceRegions.FACE_OVAL] vertices that lie strictly above the
     * entire eyebrow band. The split is unambiguous in the pinned topology — the lowest arc vertex
     * is at `v = 0.107` and the highest is at `v = 0.254`, while the highest face-rim vertex that
     * still sits below the brow line is at `v = 0.319`, so the whole interval `(0.254, 0.319)` is
     * free of face-rim vertices and the brow line falls inside it.
     */
    val FOREHEAD_ARC: IntArray = FaceRegions.FACE_OVAL
        .filter { UvRegistry.CANONICAL_UVS[it * 2 + 1] < BROW_BAND_BOTTOM_V }
        .toIntArray()

    /** Landmarks on the [RIGID] profile: forehead arc, nasal bridge, nose ridge/ala anchors. */
    val RIGID_LANDMARKS: IntArray = unionOf(
        FOREHEAD_ARC,
        FaceRegions.NOSE_BRIDGE,
        FaceRegions.WARP_ANCHOR_LANDMARKS
    )

    /** Landmarks on the [MOBILE] profile: eyes, irises, eyebrows, outer lips, inner mouth. */
    val MOBILE_LANDMARKS: IntArray = unionOf(
        FaceRegions.RIGHT_EYE_CONTOUR,
        FaceRegions.LEFT_EYE_CONTOUR,
        FaceRegions.RIGHT_IRIS,
        FaceRegions.LEFT_IRIS,
        FaceRegions.RIGHT_EYEBROW,
        FaceRegions.LEFT_EYEBROW,
        FaceRegions.LIPS_OUTER,
        FaceRegions.MOUTH_INNER
    )

    /**
     * Per-landmark band lookup over the full 478-landmark tracker topology, seeded with [NEUTRAL]
     * so the neutral band is also the default for landmarks outside every listed loop.
     */
    private val ASSIGNMENTS: Array<LandmarkFilterProfile> =
        Array(UvRegistry.TRACKER_LANDMARK_COUNT_WITH_IRIS) { NEUTRAL }.also { table ->
            for (id in RIGID_LANDMARKS) table[id] = RIGID
            for (id in MOBILE_LANDMARKS) {
                require(table[id] === NEUTRAL) {
                    "Landmark #$id is claimed by both the rigid and the mobile region set"
                }
                table[id] = MOBILE
            }
        }

    /**
     * The band profile for [landmarkIndex]. Indices outside `0 until 478` and landmarks that belong
     * to no listed loop both return [NEUTRAL], which is the documented default band.
     */
    fun profileOf(landmarkIndex: Int): LandmarkFilterProfile =
        if (landmarkIndex in ASSIGNMENTS.indices) ASSIGNMENTS[landmarkIndex] else NEUTRAL

    private fun unionOf(vararg loops: IntArray): IntArray {
        val set = java.util.TreeSet<Int>()
        for (loop in loops) for (value in loop) set.add(value)
        return set.toIntArray()
    }
}
