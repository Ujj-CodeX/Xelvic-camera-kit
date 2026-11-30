package com.example.engine.signal

import com.example.engine.flow.FlowField
import com.example.engine.pkg.FaceRegions
import com.example.engine.pkg.UvRegistry
import java.util.Arrays
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * FaceRegionRigidity — landmark/blendshape approximation of a region-aware rigidity prior.
 *
 * ## What this is
 *
 * A per-frame, zero-allocation estimator that assigns each facial region a rigidity weight `w_k`
 * and derives a scalar motion gate `gamma`, using **only** the 478 MediaPipe landmarks and the 52
 * MediaPipe blendshape scores that `SignalPipeline` already receives.
 *
 * ## What this is NOT (do not overclaim in product or docs)
 *
 * This is **not** the SIGA / US12299905B2 stabiliser. That system requires a regional multi-linear
 * face model, per-region expression coefficients, dense optical flow, a weighted Gauss-Newton pose
 * solve and an alternating IRLS pose/expression loop. None of those exist here. Specifically:
 *
 * - There is **no 3D shape model** — `m_k` is a 2D landmark residual magnitude, not
 *   `||F^k(beta^k) - B_0^k||` of a neutral shape basis.
 * - Dense optical flow **is** now available (F2, `com.example.engine.flow`) and, when the snapshot
 *   carries a fresh [FlowField], replaces the per-landmark displacement substitute for the motion
 *   measure `M` of Eq. 9: `U_i` is sampled from the measured field at each region vertex. The
 *   *deformation* residual `m_k` of Eq. 18 remains landmark-based.
 * - The global pose is still **MediaPipe's single 4x4 transform**. This module never *solves* for
 *   pose; it only weights regions and gates the filtered pose in time.
 * - **Flow-constrained pose/expression optimisation is absent and is not approximated.** US12299905B2
 *   weights each region's flow term by `w_k / (1 - w_k)` inside a weighted Gauss–Newton pose solve
 *   that alternates with an IRLS expression solve (PAGE 024/027). That weight has no target here:
 *   there is no regional multi-linear shape model, no per-region expression coefficient vector and
 *   no residual `e_flow = P(T, beta)_i - P(T', beta')_i - U_i` to minimise, because `P(.)` does not
 *   exist. Implementing `w_k / (1 - w_k)` against the *gate* would be inventing an operator and
 *   claiming research parity for it, so it is deliberately not done. The missing dependency, if
 *   this is built out, is a **per-region 3D shape/expression model** (region-indexed blendshape
 *   bases with neutral-region offsets), which the runtime does not currently ship.
 *
 * It is best described as a **region-weighted, motion-gated temporal stabiliser** — an
 * approximation that captures the research's structural idea (distrust deforming regions for
 * temporal clamping; release the clamp when the face is actually moving) without the solver.
 *
 * ## Research shape implemented
 *
 * - `w_k = alpha_k * exp(-(m_k^2) / (theta_k^2))`, normalised so `sum_k w_k = 1`.
 *   Shape-faithful to SIGA Eq. 18 / US12299905B2 PAGE 025 col 16, with two documented deviations:
 *   the patent's `|Gamma^k|` divisor is replaced by computing `m_k` as a **per-vertex mean**
 *   (so `theta_k` is a deformation scale in normalised-crop units, not a variance), and the
 *   patent's `alpha_k`, `theta_k` are hand-set rather than learned offline with Ceres.
 * - `gamma = exp(-M / gammaDenominator)`, SIGA Eq. 9 / US12299905B2 PAGE 022 col 12.
 *   The patent's `sigma_gamma = 10.0` is defined against **dense-flow pixel magnitudes**; our
 *   motion measure is normalised-crop landmark displacement, so the scale is re-derived and
 *   exposed as [motionHalfScale] instead of copying `10.0` into incompatible units.
 * - Region set and index sets are **reused from the existing** [FaceRegions] registry — no new
 *   topology is invented.
 *
 * ## Region definitions (K = 9, all derived from [FaceRegions])
 *
 * | Region     | Source loop(s)                                    | Rigidity role                      |
 * |------------|---------------------------------------------------|------------------------------------|
 * | `FACE_RIM` | `FACE_OVAL` (36)                                   | rigid reference + pose-trusted rim |
 * | `NOSE`     | `NOSE_BRIDGE` (12)                                 | rigid reference                    |
 * | `BROW_R/L` | `RIGHT/LEFT_EYEBROW` (10 each)                     | mobile                             |
 * | `EYE_R/L`  | `RIGHT/LEFT_EYE_CONTOUR` + `RIGHT/LEFT_IRIS` (21)  | mobile                             |
 * | `MOUTH`    | `LIPS_OUTER` + `MOUTH_INNER` (40)                  | mobile                             |
 * | `CHEEK_R/L`| `RIGHT/LEFT_CHEEK` (8 each)                        | mobile                             |
 *
 * `FACE_RIM + NOSE` are the **rigid reference set**: their apparent motion is what the 2D
 * similarity fit below removes before any region is scored. This follows the audit reference
 * ("forehead and nose regions can contribute more strongly to rigid pose estimation") and the
 * patent's own ambiguity statement (PAGE 025 col 15: "landmarks around the edge of the face do
 * not suffer from the same ambiguity"). Note US12299905B2 PAGE 026 col 17-18 narrates FIG. 7 with
 * the nose receiving *low* pose weight — that narrative is internally inconsistent with PAGE 019
 * col 3-4 and with its own Eq. 18; we follow the equation and PAGE 019.
 *
 * ## Rigid-motion removal
 *
 * `m_k` must score **non-rigid** deformation. A closed-form 2D similarity (scale + rotation +
 * translation) is least-squares fitted previous->current over the rigid reference set and applied
 * to every landmark before the residual is taken. This is a **projection-space approximation** of
 * a true rigid increment: apparent scale from depth motion is correctly removed, but at large yaw
 * the perspective projection of a 3D rotation is not exactly a 2D similarity, so a residual leaks
 * into `m_k` for the rim at wide angles. SIGA is likewise validated frontal-only.
 *
 * ## Invalid / degenerate input policy
 *
 * Returns `null` (meaning "no rigidity state this frame; do not gate") for: null or short landmark
 * arrays, any non-finite or wildly out-of-range active landmark, a timestamp regression, a gap
 * exceeding [maxGapResetNs], and the first frame after any reset. All are documented inline.
 *
 * ## Threading
 *
 * Not thread-safe. Owned by [SignalPipeline] and called only from its snapshot-processing thread.
 * The returned [RegionRigidityState] is defensively copied and safe to publish across threads.
 */
class FaceRegionRigidity @JvmOverloads constructor(
    /** Maximum fraction of the per-sample pose step that the gate may hold back. 0 = no-op. */
    val gateGain: Float = DEFAULT_GATE_GAIN,
    /** Motion measure M at which `gamma = 0.5`, in normalised-crop units per frame. */
    val motionHalfScale: Float = DEFAULT_MOTION_HALF_SCALE,
    /** Maps a fully-active region blendshape to an equivalent landmark residual magnitude. */
    val blendshapeResidualScale: Float = DEFAULT_BLENDSHAPE_RESIDUAL_SCALE,
    /** Sample gap above which landmark history is re-seeded instead of differenced. */
    val maxGapResetNs: Long = DEFAULT_MAX_GAP_RESET_NS,
    /** Frame-pair gap above which a [FlowField] is not trusted for the motion measure. */
    val maxFlowGapNs: Long = DEFAULT_MAX_FLOW_GAP_NS,
    /** Minimum flow confidence for the measured field to replace landmark differencing. */
    val minFlowConfidence: Float = DEFAULT_MIN_FLOW_CONFIDENCE,
    regionThetas: FloatArray = DEFAULT_REGION_THETAS,
    regionAlphas: FloatArray = DEFAULT_REGION_ALPHAS
) {

    /**
     * Facial regions scored by the rigidity prior. Ordinal order is the index order of every
     * per-region array in this class and of [RegionRigidityState].
     */
    enum class Region {
        FACE_RIM, NOSE, BROW_R, BROW_L, EYE_R, EYE_L, MOUTH, CHEEK_R, CHEEK_L
    }

    private val thetas: FloatArray = regionThetas.copyOf().also {
        require(it.size == REGION_COUNT) { "regionThetas must have $REGION_COUNT entries" }
    }

    private val alphas: FloatArray = regionAlphas.copyOf().also {
        require(it.size == REGION_COUNT) { "regionAlphas must have $REGION_COUNT entries" }
    }

    /** `gamma = exp(-M / gammaDenominator)`, chosen so `gamma == 0.5` at `M == motionHalfScale`. */
    private val gammaDenominator: Float =
        (if (motionHalfScale.isFinite() && motionHalfScale > 0f) motionHalfScale else DEFAULT_MOTION_HALF_SCALE) / LN2

    // --- Static landmark topology (built once from FaceRegions) ---

    private val regionSlots: Array<IntArray>
    private val regionCounts: IntArray
    private val rigidSlots: IntArray
    private val activeIndices: IntArray
    private val slotOf: IntArray

    init {
        val loops = REGION_LOOPS
        activeIndices = unionOf(*loops)
        slotOf = IntArray(UvRegistry.TRACKER_LANDMARK_COUNT_WITH_IRIS) { -1 }
        for (i in activeIndices.indices) slotOf[activeIndices[i]] = i

        regionSlots = Array(loops.size) { r -> IntArray(loops[r].size) { slotOf[loops[r][it]] } }
        regionCounts = IntArray(loops.size) { regionSlots[it].size }
        rigidSlots = unionOf(
            FaceRegions.FACE_OVAL,
            FaceRegions.NOSE_BRIDGE
        ).let { ids -> IntArray(ids.size) { slotOf[ids[it]] } }
    }

    // --- Cross-frame state ---

    private val prevUv = FloatArray(activeIndices.size * 2)
    private var hasPrev: Boolean = false
    private var prevTimestampNs: Long = 0L
    private var cachedState: RegionRigidityState? = null

    // --- Per-frame scratch (reused; never handed out without a defensive copy) ---

    private val regionResidualSum = FloatArray(REGION_COUNT)
    private val regionRawSum = FloatArray(REGION_COUNT)
    private val regionFlowSum = FloatArray(REGION_COUNT)
    private val regionMotionScratch = FloatArray(REGION_COUNT)
    private val weightsScratch = FloatArray(REGION_COUNT)
    private val flowSampleScratch = FloatArray(2)

    /**
     * Clears all cross-frame history. Call on tracking loss, pipeline reset, or any discontinuity
     * where differencing the previous landmarks would be meaningless. O(1).
     */
    fun reset() {
        hasPrev = false
        prevTimestampNs = 0L
        cachedState = null
    }

    /** Number of regions scored per frame. */
    val regionCount: Int get() = REGION_COUNT

    /**
     * Scores the current frame. See the class header for the full validity contract.
     *
     * @param landmarks normalised 478-landmark array (`[u0,v0,z0,u1,...]`) in upright analysis-crop
     *   coordinates. Only `u` and `v` are read; `z` is ignored (MediaPipe `z` is relative, not metric).
     * @param blendshapes MediaPipe blendshape scores by name. An empty map is valid and simply
     *   disables the blendshape deformation term. Stale (held) maps are tolerated — see the note on
     *   [SignalPipeline.isRegionRigidityEnabled].
     * @param timestampNs authoritative capture timestamp of this sample, used only for gap and
     *   duplicate detection. It is never used to build the motion measure, matching the research's
     *   per-frame gate law.
     * @param flow dense optical-flow field measured between the previous frame and this one, or
     *   `null` when unavailable. Used only for the Eq. 9 motion measure `M`; ignored (with the
     *   landmark-difference fallback retained) when null, timestamp-mismatched, stale, or below
     *   [minFlowConfidence].
     * @return the frame's rigidity state, or `null` when the frame must not be gated.
     */
    @JvmOverloads
    fun evaluate(
        landmarks: FloatArray?,
        blendshapes: Map<String, Float> = emptyMap(),
        timestampNs: Long = 0L,
        flow: FlowField? = null
    ): RegionRigidityState? {
        if (landmarks == null || landmarks.size < UvRegistry.TRACKER_LANDMARK_COUNT_WITH_IRIS * 3) {
            reset()
            return null
        }

        // Exact duplicate capture timestamp: do not advance history and do not re-score.
        if (hasPrev && timestampNs == prevTimestampNs) {
            return cachedState
        }

        // First frame, timestamp regression, or a gap: seed history and do not gate this frame.
        if (!hasPrev ||
            timestampNs < prevTimestampNs ||
            (prevTimestampNs > 0L && timestampNs - prevTimestampNs > maxGapResetNs)
        ) {
            if (isUsable(landmarks)) {
                seedHistory(landmarks, timestampNs)
            } else {
                reset()
            }
            cachedState = null
            return null
        }

        if (!isUsable(landmarks)) {
            reset()
            return null
        }

        val state = compute(landmarks, blendshapes, timestampNs, flow)
        seedHistory(landmarks, timestampNs)
        cachedState = state
        return state
    }

    // --- Internals ---

    private fun seedHistory(landmarks: FloatArray, timestampNs: Long) {
        for (slot in activeIndices.indices) {
            val li = activeIndices[slot] * 3
            prevUv[slot * 2] = landmarks[li]
            prevUv[slot * 2 + 1] = landmarks[li + 1]
        }
        prevTimestampNs = timestampNs
        hasPrev = true
    }

    /**
     * Strict finiteness and range check over the active landmarks only (~120 of 478). A single
     * corrupt landmark would otherwise poison the least-squares rigid fit, so the whole frame is
     * rejected instead of partially repaired.
     */
    private fun isUsable(landmarks: FloatArray): Boolean {
        for (slot in activeIndices.indices) {
            val li = activeIndices[slot] * 3
            val u = landmarks[li]
            val v = landmarks[li + 1]
            if (!u.isFinite() || !v.isFinite()) return false
            if (u < MIN_COORD || u > MAX_COORD || v < MIN_COORD || v > MAX_COORD) return false
        }
        return true
    }

    private fun compute(
        landmarks: FloatArray,
        blendshapes: Map<String, Float>,
        timestampNs: Long,
        flow: FlowField?
    ): RegionRigidityState {
        // 1. Least-squares 2D similarity (prev -> current) over the rigid reference set.
        var sumPx = 0f
        var sumPy = 0f
        var sumQx = 0f
        var sumQy = 0f
        for (slot in rigidSlots) {
            sumPx += prevUv[slot * 2]
            sumPy += prevUv[slot * 2 + 1]
            val li = activeIndices[slot] * 3
            sumQx += landmarks[li]
            sumQy += landmarks[li + 1]
        }
        val invRigidCount = 1f / rigidSlots.size.toFloat()
        val meanPx = sumPx * invRigidCount
        val meanPy = sumPy * invRigidCount
        val meanQx = sumQx * invRigidCount
        val meanQy = sumQy * invRigidCount

        var dot = 0f
        var cross = 0f
        var norm = 0f
        for (slot in rigidSlots) {
            val px = prevUv[slot * 2] - meanPx
            val py = prevUv[slot * 2 + 1] - meanPy
            val li = activeIndices[slot] * 3
            val qx = landmarks[li] - meanQx
            val qy = landmarks[li + 1] - meanQy
            dot += px * qx + py * qy
            cross += px * qy - py * qx
            norm += px * px + py * py
        }

        var ra = 1f
        var rb = 0f
        var rtx = 0f
        var rty = 0f
        if (norm > MIN_FIT_NORM) {
            val a = dot / norm
            val b = cross / norm
            val fitScale = sqrt(a * a + b * b)
            if (a.isFinite() && b.isFinite() && fitScale in MIN_RIGID_SCALE..MAX_RIGID_SCALE) {
                ra = a
                rb = b
                rtx = meanQx - (a * meanPx - b * meanPy)
                rty = meanQy - (b * meanPx + a * meanPy)
            }
            // Otherwise fall through to identity: the rigid fit is untrustworthy this frame, so
            // score the raw displacement as deformation rather than guessing a transform.
        }

        // 2. Per-region residual (rigid motion removed) and raw displacement sums.
        Arrays.fill(regionResidualSum, 0f)
        Arrays.fill(regionRawSum, 0f)
        for (r in 0 until REGION_COUNT) {
            val slots = regionSlots[r]
            var residualSum = 0f
            var rawSum = 0f
            for (slot in slots) {
                val px = prevUv[slot * 2]
                val py = prevUv[slot * 2 + 1]
                val li = activeIndices[slot] * 3
                val dx = landmarks[li] - px
                val dy = landmarks[li + 1] - py
                val ex = dx - ((ra * px - rb * py + rtx) - px)
                val ey = dy - ((rb * px + ra * py + rty) - py)
                residualSum += sqrt(ex * ex + ey * ey)
                rawSum += sqrt(dx * dx + dy * dy)
            }
            regionResidualSum[r] = residualSum
            regionRawSum[r] = rawSum
        }

        // 3. m_k = mean non-rigid residual + blendshape-equivalent deformation; then Eq. 18 shape.
        var weightSum = 0f
        for (r in 0 until REGION_COUNT) {
            val m = regionResidualSum[r] / regionCounts[r].toFloat() +
                blendshapeResidualScale * blendshapeActivation(r, blendshapes)
            regionMotionScratch[r] = m
            val theta = thetas[r]
            val w = if (theta > MIN_THETA) alphas[r] * exp(-(m * m) / (theta * theta)) else 0f
            val safeW = if (w.isFinite() && w > 0f) w else 0f
            weightsScratch[r] = safeW
            weightSum += safeW
        }
        if (weightSum > MIN_WEIGHT_SUM) {
            val inv = 1f / weightSum
            for (r in 0 until REGION_COUNT) weightsScratch[r] *= inv
        } else {
            // Degenerate: every region distrusted. Fall back to uniform so the gate stays usable.
            val uniform = 1f / REGION_COUNT.toFloat()
            for (r in 0 until REGION_COUNT) weightsScratch[r] = uniform
        }

        // 4. Motion measure M — SIGA Eq. 9.
        // Preferred source: the *measured* dense flow, sampled at each region's vertices, so
        // `U_i` is the real image displacement rather than a landmark-frame difference. The
        // measure stays the RAW displacement, not the non-rigid residual: gamma must release on
        // total apparent motion (a fast rigid head turn is large flow and must not be clamped),
        // per US12299905B2 PAGE 022 col 12.
        // Fallback: per-landmark frame-to-frame displacement (the pre-F2 behaviour).
        val measuredMotion = regionalFlowMotion(landmarks, timestampNs, flow)
        var motion = 0f
        if (measuredMotion >= 0f) {
            motion = measuredMotion
        } else {
            for (r in 0 until REGION_COUNT) {
                motion += (weightsScratch[r] / regionCounts[r].toFloat()) * regionRawSum[r]
            }
        }
        val gate = if (motion.isFinite()) exp(-motion / gammaDenominator).coerceIn(0f, 1f) else 0f

        return RegionRigidityState(weightsScratch, regionMotionScratch, motion, gate)
    }

    /**
     * Regional, reliability-weighted flow motion — `M = sum_k w_k * mean_{i in G_k} ||U_i||`.
     *
     * `U_i` is sampled bilinearly from the measured dense field at each region landmark, in the
     * same normalised-crop units per frame the landmark fallback uses, so `motionHalfScale` keeps
     * its meaning. The whole measure is scaled by the field's [FlowField.confidence]: under
     * uncertain flow the gate is allowed to stay clamped rather than releasing on noise.
     *
     * @return the motion measure, or `-1f` when the field must not be used this frame.
     */
    private fun regionalFlowMotion(landmarks: FloatArray, timestampNs: Long, flow: FlowField?): Float {
        if (flow == null) return -1f
        if (!flow.isFreshFor(timestampNs, maxFlowGapNs)) return -1f
        if (!flow.confidence.isFinite() || flow.confidence < minFlowConfidence) return -1f
        if (flow.validCount <= 0) return -1f

        val invAnalysisW = 1f / flow.roi.analysisWidth.toFloat()
        val invAnalysisH = 1f / flow.roi.analysisHeight.toFloat()
        var sampled = 0
        for (r in 0 until REGION_COUNT) {
            var sum = 0f
            val slots = regionSlots[r]
            for (slot in slots) {
                val li = activeIndices[slot] * 3
                if (flow.sampleAtNormalizedUv(landmarks[li], landmarks[li + 1], flowSampleScratch)) {
                    val nx = flowSampleScratch[0] * invAnalysisW
                    val ny = flowSampleScratch[1] * invAnalysisH
                    sum += sqrt(nx * nx + ny * ny)
                    sampled++
                }
            }
            regionFlowSum[r] = sum
        }
        if (sampled == 0) return -1f

        var motion = 0f
        for (r in 0 until REGION_COUNT) {
            motion += (weightsScratch[r] / regionCounts[r].toFloat()) * regionFlowSum[r]
        }
        return (motion * flow.confidence).coerceAtLeast(0f)
    }

    /**
     * Normalised activation of a region from blendshape scores: the gain-weighted mean of the
     * blendshapes mapped to that region, in `[0, 1]`.
     *
     * Deviation from the audit reference's `D_r = sum_b s_b * g_{r,b}`: the mean is used so the
     * result is naturally bounded and maps onto [blendshapeResidualScale] without an extra clamp.
     */
    private fun blendshapeActivation(region: Int, blendshapes: Map<String, Float>): Float {
        val table = BLENDSHAPE_GAINS[region]
        if (table.isEmpty() || blendshapes.isEmpty()) return 0f
        var weighted = 0f
        var gainSum = 0f
        for (i in table.indices) {
            val entry = table[i]
            gainSum += entry.second
            val score = blendshapes[entry.first] ?: continue
            if (score.isFinite()) weighted += score.coerceIn(0f, 1f) * entry.second
        }
        if (gainSum <= MIN_WEIGHT_SUM) return 0f
        return (weighted / gainSum).coerceIn(0f, 1f)
    }

    companion object {
        val REGION_COUNT: Int = Region.entries.size

        /** Default maximum hold-back fraction. Conservative: halves still-frame residual noise. */
        const val DEFAULT_GATE_GAIN = 0.5f

        /**
         * Motion measure (normalised-crop units per frame) at which `gamma` reaches 0.5.
         * 0.008 is roughly 5 px/frame at a 640 px analysis crop — the near-still regime. Tune on
         * device against the still-and-speaking jitter metric before changing.
         */
        const val DEFAULT_MOTION_HALF_SCALE = 0.008f

        /** A fully active region blendshape is treated as this much normalised landmark residual. */
        const val DEFAULT_BLENDSHAPE_RESIDUAL_SCALE = 0.02f

        /** Mirrors `ControlPointSmoother.MAX_GAP_RESET_NS`. */
        const val DEFAULT_MAX_GAP_RESET_NS = 500_000_000L

        /** Mirrors `DenseFlowPipeline.Config.maxPairGapNs`; a wider gap is not a consecutive pair. */
        const val DEFAULT_MAX_FLOW_GAP_NS = 100_000_000L

        /**
         * Below this flow confidence the landmark-difference fallback is used instead. Chosen so a
         * ROI with under ~15% textured cells (see `DenseFlowPipeline.Config.minTextureCoverage`)
         * or mostly failed solves cannot drive the gate.
         */
        const val DEFAULT_MIN_FLOW_CONFIDENCE = 0.35f

        private const val LN2 = 0.6931472f
        private const val MIN_FIT_NORM = 1e-8f
        private const val MIN_RIGID_SCALE = 0.5f
        private const val MAX_RIGID_SCALE = 2.0f
        private const val MIN_THETA = 1e-6f
        private const val MIN_WEIGHT_SUM = 1e-9f
        private const val MIN_COORD = -2.0f
        private const val MAX_COORD = 3.0f

        /**
         * Per-region `theta_k` of Eq. 18 in normalised-crop residual units. Larger = trusted
         * longer (rigid regions); smaller = distrusted as soon as it deforms (mobile regions).
         * Hand-set starting values; the patent's learned `alpha_k, theta_k` are not reproduced.
         */
        private val DEFAULT_REGION_THETAS = floatArrayOf(
            0.030f, // FACE_RIM   — rigid reference (residual ~0 after the similarity fit)
            0.025f, // NOSE       — rigid reference
            0.012f, // BROW_R
            0.012f, // BROW_L
            0.010f, // EYE_R
            0.010f, // EYE_L
            0.012f, // MOUTH
            0.012f, // CHEEK_R
            0.012f  // CHEEK_L
        )

        /** Per-region `alpha_k` of Eq. 18. All 1.0, the audit reference's hand-tuned baseline. */
        private val DEFAULT_REGION_ALPHAS = FloatArray(REGION_COUNT) { 1.0f }

        /** Region landmark index sets, all reused from [FaceRegions]. No new topology. */
        private val REGION_LOOPS: Array<IntArray> = arrayOf(
            FaceRegions.FACE_OVAL,
            FaceRegions.NOSE_BRIDGE,
            FaceRegions.RIGHT_EYEBROW,
            FaceRegions.LEFT_EYEBROW,
            unionOf(FaceRegions.RIGHT_EYE_CONTOUR, FaceRegions.RIGHT_IRIS),
            unionOf(FaceRegions.LEFT_EYE_CONTOUR, FaceRegions.LEFT_IRIS),
            unionOf(FaceRegions.LIPS_OUTER, FaceRegions.MOUTH_INNER),
            FaceRegions.RIGHT_CHEEK,
            FaceRegions.LEFT_CHEEK
        )

        /**
         * Blendshape -> region gain table `g_{r,b}`. Every name is a member of
         * `SignalSourceRegistry.STANDARD_BLENDSHAPES`. `FACE_RIM` deliberately has no gains: jaw
         * and chin motion on the oval already appears as a non-rigid residual and lowers its `m_k`
         * naturally, whereas an authored gain would distrust the whole forehead/temple rim during
         * speech. Hand-authored starting point for on-device tuning, not a research value.
         */
        private val BLENDSHAPE_GAINS: Array<Array<Pair<String, Float>>> = arrayOf(
            emptyArray(),                                                       // FACE_RIM
            arrayOf("noseSneerLeft" to 0.5f, "noseSneerRight" to 0.5f),          // NOSE
            arrayOf("browDownRight" to 1.0f, "browOuterUpRight" to 0.8f, "browInnerUp" to 0.4f),
            arrayOf("browDownLeft" to 1.0f, "browOuterUpLeft" to 0.8f, "browInnerUp" to 0.4f),
            arrayOf("eyeBlinkRight" to 1.0f, "eyeSquintRight" to 0.7f, "eyeWideRight" to 0.5f),
            arrayOf("eyeBlinkLeft" to 1.0f, "eyeSquintLeft" to 0.7f, "eyeWideLeft" to 0.5f),
            arrayOf(
                "jawOpen" to 1.0f, "mouthFunnel" to 0.6f, "mouthPucker" to 0.6f,
                "mouthSmileLeft" to 0.5f, "mouthSmileRight" to 0.5f,
                "mouthStretchLeft" to 0.5f, "mouthStretchRight" to 0.5f
            ),                                                                  // MOUTH
            arrayOf("cheekSquintRight" to 1.0f, "cheekPuff" to 0.6f),            // CHEEK_R
            arrayOf("cheekSquintLeft" to 1.0f, "cheekPuff" to 0.6f)              // CHEEK_L
        )

        private fun unionOf(vararg loops: IntArray): IntArray {
            val set = java.util.TreeSet<Int>()
            for (loop in loops) for (value in loop) set.add(value)
            return set.toIntArray()
        }
    }
}

/**
 * Immutable per-sample output of [FaceRegionRigidity], published on [FaceState.regionRigidity].
 *
 * All arrays are defensively copied on construction, so the estimator's scratch buffers can be
 * reused freely and this instance is safe to hand to the render thread.
 *
 * @property weights per-region rigidity weight `w_k`, normalised to sum to 1, indexed by
 *   [FaceRegionRigidity.Region.ordinal].
 * @property regionMotion per-region deformation magnitude `m_k` in normalised-crop units
 *   (non-rigid landmark residual mean + blendshape-equivalent term), same indexing.
 * @property rawMotion the motion measure `M` of SIGA Eq. 9 — `w_k`-weighted mean raw landmark
 *   displacement. Diagnostic only; it is what drives [gate].
 * @property gate the motion gate `gamma` in `(0, 1]`. 1 = fully still (maximum clamp available),
 *   approaching 0 = fast motion (gate released).
 */
class RegionRigidityState(
    weights: FloatArray,
    regionMotion: FloatArray,
    val rawMotion: Float,
    val gate: Float
) {
    val weights: FloatArray = weights.copyOf()
    val regionMotion: FloatArray = regionMotion.copyOf()

    fun weightOf(region: FaceRegionRigidity.Region): Float = weights[region.ordinal]

    fun motionOf(region: FaceRegionRigidity.Region): Float = regionMotion[region.ordinal]

    override fun toString(): String {
        val sb = StringBuilder("RegionRigidityState(gate=")
        sb.append(gate).append(", motion=").append(rawMotion).append(", w=[")
        for (i in weights.indices) {
            if (i > 0) sb.append(", ")
            sb.append(FaceRegionRigidity.Region.entries[i].name).append('=')
            sb.append((weights[i] * 1000f).toInt() / 1000f)
        }
        return sb.append("])").toString()
    }
}
