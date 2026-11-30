package com.example.engine.signal

import com.example.engine.pkg.FaceRegions
import com.example.engine.pkg.UvRegistry

/**
 * ControlPointSmoother (Flow 2 — Chunk R1, regional profiles F4):
 *
 * Zero-allocation 1-Euro landmark smoother operating selectively on [FaceRegions.CONTROL_POINT_INDICES]
 * (the union of every [FaceRegions] contour, iris ring and warp anchor — 169 anatomical landmarks
 * today) out of the 478 the tracker produces.
 *
 * Why selective control-point smoothing:
 * - Region masks (`RegionMaskPass`), mouth-inner cutouts, eyelid contours, and iris circles amplify
 *   raw frame-to-frame landmark jitter when stationary, whereas filtering all 478 * 3 coordinates
 *   every frame wastes CPU cycles.
 * - Pre-allocates [OneEuroFilter] pairs `(x, y)` only for [controlPointIndices] and writes into
 *   a pre-allocated `smoothedLandmarks` float array (`478 * 3` floats) with zero per-frame heap allocations.
 *
 * ## Region-specific filtering (F4)
 *
 * Each control point is filtered with the profile of the anatomical band it belongs to, resolved
 * once at construction by [ControlPointFilterProfiles.profileOf]:
 *
 * - **RIGID** (forehead/temple arc, nasal bridge, nose ridge/ala anchors): `minCutoff = 0.7`,
 *   `beta = 0.010`, no noise floor — heaviest stationary smoothing.
 * - **NEUTRAL** (temples/jaw/chin remainder of the face rim, cheeks): `minCutoff = 1.2`,
 *   `beta = 0.020`, `deadband = 0.12` units/s.
 * - **MOBILE** (eyelids, iris rings, eyebrows, outer lips, inner mouth): `minCutoff = 1.6`,
 *   `beta = 0.025`, `deadband = 0.24` units/s — the pre-F4 production values, kept for the
 *   landmarks whose responsiveness the existing tests pin down.
 *
 * The velocity-adaptive release (`highVelocityBeta = 650` above a `0.08` units/s measured speed) is
 * retained unchanged in every band, so a rigid region is heavier than a mobile one only while the
 * face is still; coherent motion opens both. See [ControlPointFilterProfiles] for the derivation of
 * every number and for the reconciliation of the codebase taxonomy claim about regional gains.
 *
 * The per-point `minCutoff`/`beta`/`dCutoff`/`highVelocityBeta`/`highSpeedThreshold`/`deadband`
 * constructor parameters remain as a uniform override: pass any of them and *every* control point
 * uses that value instead of its regional profile. They exist for tests and for on-device A/B
 * tuning of the whole set at once; production ([RegionMaskPass]) passes none of them.
 */
class ControlPointSmoother @JvmOverloads constructor(
    val controlPointIndices: IntArray = FaceRegions.CONTROL_POINT_INDICES,
    /** Uniform override of every profile's `minCutoff`; `null` (default) keeps each region's value. */
    minCutoff: Float? = null,
    /** Uniform override of every profile's `beta`; `null` (default) keeps each region's value. */
    beta: Float? = null,
    /** Uniform override of every profile's `dCutoff`; `null` (default) keeps each region's value. */
    dCutoff: Float? = null,
    /** Uniform override of every profile's `highVelocityBeta`; `null` (default) keeps each region's value. */
    highVelocityBeta: Float? = null,
    /** Uniform override of every profile's `highSpeedThreshold`; `null` (default) keeps each region's value. */
    highSpeedThreshold: Float? = null,
    /** Uniform override of every profile's `deadband`; `null` (default) keeps each region's value. */
    deadband: Float? = null
) {
    companion object {
        const val MAX_GAP_RESET_NS = 500_000_000L // 500 ms gap triggers filter reset
    }

    /**
     * Resolved profile per control point, in [controlPointIndices] order. Without overrides these
     * are the shared [ControlPointFilterProfiles] singletons — no per-instance copies.
     */
    private val profiles: Array<LandmarkFilterProfile> = Array(controlPointIndices.size) { k ->
        val base = ControlPointFilterProfiles.profileOf(controlPointIndices[k])
        if (minCutoff == null && beta == null && dCutoff == null &&
            highVelocityBeta == null && highSpeedThreshold == null && deadband == null
        ) {
            base
        } else {
            base.copy(
                minCutoff = minCutoff ?: base.minCutoff,
                beta = beta ?: base.beta,
                dCutoff = dCutoff ?: base.dCutoff,
                highVelocityBeta = highVelocityBeta ?: base.highVelocityBeta,
                highSpeedThreshold = highSpeedThreshold ?: base.highSpeedThreshold,
                deadband = deadband ?: base.deadband
            )
        }
    }

    private val filtersX = Array(controlPointIndices.size) { newFilter(profiles[it]) }
    private val filtersY = Array(controlPointIndices.size) { newFilter(profiles[it]) }

    private fun newFilter(profile: LandmarkFilterProfile) = OneEuroFilter(
        minCutoff = profile.minCutoff,
        beta = profile.beta,
        dCutoff = profile.dCutoff,
        highVelocityBeta = profile.highVelocityBeta,
        highSpeedThreshold = profile.highSpeedThreshold,
        deadband = profile.deadband
    )

    /**
     * Pre-allocated output buffer (`478 * 3` floats) holding the full landmark array with smoothed
     * `(x, y)` values at [controlPointIndices].
     */
    val smoothedLandmarks = FloatArray(UvRegistry.TRACKER_LANDMARK_COUNT_WITH_IRIS * 3)

    private var lastTimestampNs: Long = 0L
    private var hasActiveTrack: Boolean = false

    var smoothedFrameCount: Int = 0
        private set

    private var lastRawLandmarksRef: FloatArray? = null

    fun reset() {
        for (i in controlPointIndices.indices) {
            filtersX[i].reset()
            filtersY[i].reset()
        }
        lastTimestampNs = 0L
        lastRawLandmarksRef = null
        hasActiveTrack = false
    }

    /**
     * The profile actually applied to [landmarkIndex] by this instance — the regional profile,
     * with any uniform constructor override already folded in — or `null` when that landmark is not
     * one of [controlPointIndices] and therefore passes through unfiltered.
     *
     * Linear in the control-point count; for diagnostics and tests, not for the per-frame path.
     */
    fun profileFor(landmarkIndex: Int): LandmarkFilterProfile? {
        for (k in controlPointIndices.indices) {
            if (controlPointIndices[k] == landmarkIndex) return profiles[k]
        }
        return null
    }

    /**
     * Smooths the control-point landmarks in [rawLandmarks] at [timestampNs] into [outLandmarks]
     * (defaults to [smoothedLandmarks]) with zero heap allocations.
     *
     * Returns `null` if [rawLandmarks] has fewer than `468 * 3` elements or if `!isTracking`.
     */
    @JvmOverloads
    fun smooth(
        rawLandmarks: FloatArray?,
        timestampNs: Long,
        isTracking: Boolean = true,
        outLandmarks: FloatArray = smoothedLandmarks
    ): FloatArray? {
        if (!isTracking || rawLandmarks == null || rawLandmarks.size < UvRegistry.VERTEX_COUNT * 3) {
            if (hasActiveTrack) {
                reset()
            }
            return null
        }

        if (hasActiveTrack &&
            timestampNs > 0L &&
            timestampNs == lastTimestampNs &&
            rawLandmarks === lastRawLandmarksRef
        ) {
            if (outLandmarks !== smoothedLandmarks) {
                val copyLen = minOf(smoothedLandmarks.size, outLandmarks.size)
                System.arraycopy(smoothedLandmarks, 0, outLandmarks, 0, copyLen)
            }
            return outLandmarks
        }

        if (!hasActiveTrack || (lastTimestampNs > 0L && (timestampNs - lastTimestampNs) > MAX_GAP_RESET_NS) || timestampNs < lastTimestampNs) {
            for (i in controlPointIndices.indices) {
                filtersX[i].reset()
                filtersY[i].reset()
            }
            hasActiveTrack = true
        }
        lastTimestampNs = timestampNs
        lastRawLandmarksRef = rawLandmarks

        val internalCopyLen = minOf(rawLandmarks.size, smoothedLandmarks.size)
        System.arraycopy(rawLandmarks, 0, smoothedLandmarks, 0, internalCopyLen)
        val availableLandmarks = internalCopyLen / 3

        for (k in controlPointIndices.indices) {
            val lmIdx = controlPointIndices[k]
            if (lmIdx in 0 until availableLandmarks) {
                val base = lmIdx * 3
                val rx = rawLandmarks[base]
                val ry = rawLandmarks[base + 1]
                if (rx.isFinite() && ry.isFinite()) {
                    smoothedLandmarks[base] = filtersX[k].filter(rx, timestampNs)
                    smoothedLandmarks[base + 1] = filtersY[k].filter(ry, timestampNs)
                }
            }
        }

        if (outLandmarks !== smoothedLandmarks) {
            val outCopyLen = minOf(internalCopyLen, outLandmarks.size)
            System.arraycopy(smoothedLandmarks, 0, outLandmarks, 0, outCopyLen)
        }

        smoothedFrameCount++
        return outLandmarks
    }
}
