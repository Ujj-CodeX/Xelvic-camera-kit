package com.example.engine.flow

import kotlin.math.floor

/**
 * Geometry of the face ROI over which dense optical flow is measured.
 *
 * All pixel quantities are in **upright analysis-crop pixels** — the same space in which MediaPipe
 * landmarks are normalised (see `FaceGeometrySnapshot.landmarks`: `u,v` in `[0,1]` over the
 * analysis crop). This is deliberately the *only* coordinate system the flow pipeline speaks, so
 * that consumers (`FaceRegionRigidity`, `SignalPipeline`) never have to re-derive it.
 *
 * The ROI is a `gridWidth x gridHeight` cell window sampled from the analysis crop with an integer
 * [downsample] factor. The default `downsample == 4` is the "quarter resolution" target: one flow
 * vector per 4x4 analysis pixels.
 *
 * ## Why the ROI is held fixed across a frame pair
 *
 * Flow measures image motion. If the reference and current crops were taken from *different*
 * windows, the window shift would be indistinguishable from genuine face motion and would be
 * added to every flow vector. The estimator therefore reuses the reference crop's rect for the
 * current frame, and only re-anchors between pairs (see `DenseFlowPipeline`).
 *
 * @property analysisWidth width of the upright analysis crop in pixels.
 * @property analysisHeight height of the upright analysis crop in pixels.
 * @property leftPx ROI origin in analysis-crop pixels (inclusive).
 * @property topPx ROI origin in analysis-crop pixels (inclusive).
 * @property gridWidth number of flow cells horizontally (== ROI width / [downsample]).
 * @property gridHeight number of flow cells vertically.
 * @property downsample analysis pixels per flow cell in each axis.
 */
class FlowRoi(
    val analysisWidth: Int,
    val analysisHeight: Int,
    val leftPx: Int,
    val topPx: Int,
    val gridWidth: Int,
    val gridHeight: Int,
    val downsample: Int
) {
    init {
        require(analysisWidth > 0 && analysisHeight > 0) { "analysis dimensions must be positive" }
        require(gridWidth > 0 && gridHeight > 0) { "grid dimensions must be positive" }
        require(downsample >= 1) { "downsample must be >= 1" }
        require(leftPx >= 0 && topPx >= 0) { "ROI origin must be non-negative" }
        require(leftPx + gridWidth * downsample <= analysisWidth) { "ROI exceeds analysis width" }
        require(topPx + gridHeight * downsample <= analysisHeight) { "ROI exceeds analysis height" }
    }

    /** ROI width in analysis-crop pixels. */
    val roiWidthPx: Int get() = gridWidth * downsample

    /** ROI height in analysis-crop pixels. */
    val roiHeightPx: Int get() = gridHeight * downsample

    /** Number of flow cells in the ROI. */
    val cellCount: Int get() = gridWidth * gridHeight

    /** Horizontal centre of the ROI in analysis-crop pixels. */
    val centerXPx: Float get() = leftPx + roiWidthPx * 0.5f

    /** Vertical centre of the ROI in analysis-crop pixels. */
    val centerYPx: Float get() = topPx + roiHeightPx * 0.5f

    /** Maps a normalised analysis-crop `u` coordinate to continuous grid coordinates. */
    fun gridXForNormalizedU(u: Float): Float = (u * analysisWidth - leftPx) / downsample.toFloat()

    /** Maps a normalised analysis-crop `v` coordinate to continuous grid coordinates. */
    fun gridYForNormalizedV(v: Float): Float = (v * analysisHeight - topPx) / downsample.toFloat()

    fun matches(other: FlowRoi): Boolean =
        analysisWidth == other.analysisWidth &&
            analysisHeight == other.analysisHeight &&
            leftPx == other.leftPx &&
            topPx == other.topPx &&
            gridWidth == other.gridWidth &&
            gridHeight == other.gridHeight &&
            downsample == other.downsample

    override fun equals(other: Any?): Boolean = other is FlowRoi && matches(other)

    override fun hashCode(): Int {
        var result = analysisWidth
        result = 31 * result + analysisHeight
        result = 31 * result + leftPx
        result = 31 * result + topPx
        result = 31 * result + gridWidth
        result = 31 * result + gridHeight
        result = 31 * result + downsample
        return result
    }

    override fun toString(): String =
        "FlowRoi(analysis=${analysisWidth}x$analysisHeight, origin=($leftPx,$topPx), " +
            "grid=${gridWidth}x$gridHeight, downsample=$downsample)"
}

/**
 * Immutable dense optical-flow field produced from one pair of consecutive analysis frames.
 *
 * The field is *dense over the ROI*: one displacement vector per flow cell (quarter-resolution
 * analysis pixel by default). Cells the estimator could not measure reliably (textureless patch,
 * out-of-bounds warp, diverged solve) are marked invalid and hold `NaN` in [dxPx]/[dyPx]. Consumers
 * already handle this — `sampleAtNormalizedUv` skips invalid corners and `FaceRegionRigidity`
 * falls back to landmark differencing when the field as a whole is not usable.
 *
 * ## Units
 *
 * - `dxPx`, `dyPx`: analysis-crop **pixels per frame pair** (isotropic in both axes).
 * - [meanMagnitudePx], [p90MagnitudePx]: analysis-crop pixels per frame pair.
 * - [meanMagnitudeNormPerFrame]: the same magnitude divided by `roi.analysisHeight`, i.e. a
 *   fraction of the analysis crop's height per frame. Height is used (not width) because the
 *   vertical FOV is what `ProjectionParams` calibrates, and it keeps the scalar isotropic.
 * - [meanMagnitudeNormPerSec]: [meanMagnitudeNormPerFrame] / [dtSec].
 *
 * ## Ownership
 *
 * [dxPx] and [dyPx] are handed over, not copied: the producer allocates them per pair and never
 * mutates them again. Treat them as read-only.
 *
 * @property timestampNs capture timestamp (elapsedRealtimeNs domain) of the *current* frame.
 * @property referenceTimestampNs capture timestamp of the *reference* frame.
 * @property validCount cells with a usable flow vector.
 * @property texturedCount cells that passed the gradient/Hessian texture gate (upper bound on
 *   [validCount] before bounds/divergence rejection).
 * @property confidence `validCount / texturedCount`-style reliability in `[0,1]`; see
 *   `DenseOpticalFlow` for how it is formed. Drives downstream confidence weighting.
 */
class FlowField(
    val timestampNs: Long,
    val referenceTimestampNs: Long,
    val frameNumber: Long,
    val referenceFrameNumber: Long,
    val roi: FlowRoi,
    val dxPx: FloatArray,
    val dyPx: FloatArray,
    val validCount: Int,
    val texturedCount: Int,
    val validFraction: Float,
    val confidence: Float,
    val meanMagnitudePx: Float,
    val p90MagnitudePx: Float,
    val dtSec: Float
) {
    /** Mean flow magnitude expressed as a fraction of the analysis-crop height, per frame. */
    val meanMagnitudeNormPerFrame: Float
        get() = if (roi.analysisHeight > 0) meanMagnitudePx / roi.analysisHeight else 0f

    /** Mean flow magnitude as a fraction of the analysis-crop height, per second. */
    val meanMagnitudeNormPerSec: Float
        get() = if (dtSec > 0f) meanMagnitudeNormPerFrame / dtSec else 0f

    /**
     * True when this field was measured on the frame pair that *ends* at [sampleTimestampNs] and
     * the pair spans no more than [maxGapNs]. This is the "is this the flow for that frame"
     * identity check that prevents stale flow from being consumed as current motion.
     */
    fun isFreshFor(sampleTimestampNs: Long, maxGapNs: Long): Boolean =
        timestampNs == sampleTimestampNs &&
            referenceTimestampNs > 0L &&
            timestampNs > referenceTimestampNs &&
            timestampNs - referenceTimestampNs <= maxGapNs

    /**
     * Bilinearly samples the displacement at a normalised analysis-crop landmark position.
     *
     * @param out length >= 2, receives `[dxPx, dyPx]` in analysis-crop pixels per frame pair.
     * @return false when the position falls outside the ROI or no valid cell is nearby.
     */
    fun sampleAtNormalizedUv(u: Float, v: Float, out: FloatArray): Boolean {
        val gw = roi.gridWidth
        val gh = roi.gridHeight
        val gx = roi.gridXForNormalizedU(u)
        val gy = roi.gridYForNormalizedV(v)
        if (!gx.isFinite() || !gy.isFinite()) return false
        if (gx < 0f || gy < 0f || gx > (gw - 1).toFloat() || gy > (gh - 1).toFloat()) return false

        val x0 = floor(gx).toInt().coerceIn(0, gw - 1)
        val y0 = floor(gy).toInt().coerceIn(0, gh - 1)
        val x1 = (x0 + 1).coerceAtMost(gw - 1)
        val y1 = (y0 + 1).coerceAtMost(gh - 1)
        val fx = gx - x0
        val fy = gy - y0

        val w00 = (1f - fx) * (1f - fy)
        val w10 = fx * (1f - fy)
        val w01 = (1f - fx) * fy
        val w11 = fx * fy

        val i00 = y0 * gw + x0
        val i10 = y0 * gw + x1
        val i01 = y1 * gw + x0
        val i11 = y1 * gw + x1

        var weightSum = 0f
        var sumX = 0f
        var sumY = 0f

        var d = dxPx[i00]
        if (w00 > 0f && d.isFinite()) {
            weightSum += w00; sumX += w00 * d; sumY += w00 * dyPx[i00]
        }
        d = dxPx[i10]
        if (w10 > 0f && d.isFinite()) {
            weightSum += w10; sumX += w10 * d; sumY += w10 * dyPx[i10]
        }
        d = dxPx[i01]
        if (w01 > 0f && d.isFinite()) {
            weightSum += w01; sumX += w01 * d; sumY += w01 * dyPx[i01]
        }
        d = dxPx[i11]
        if (w11 > 0f && d.isFinite()) {
            weightSum += w11; sumX += w11 * d; sumY += w11 * dyPx[i11]
        }

        if (weightSum <= 1e-6f) return false
        val inv = 1f / weightSum
        out[0] = sumX * inv
        out[1] = sumY * inv
        return true
    }

    override fun toString(): String =
        "FlowField(ts=$timestampNs, ref=$referenceTimestampNs, " +
            "valid=$validCount/$cellCount, conf=${(confidence * 1000f).toInt() / 1000f}, " +
            "meanPx=${(meanMagnitudePx * 100f).toInt() / 100f}, dt=${(dtSec * 1000f).toInt()}ms)"

    private val cellCount: Int get() = roi.cellCount
}