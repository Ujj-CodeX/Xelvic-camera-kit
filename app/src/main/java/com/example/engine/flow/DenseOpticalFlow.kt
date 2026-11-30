package com.example.engine.flow

import java.util.Arrays
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Dense optical flow over the face ROI: inverse-compositional pyramidal Lucas–Kanade.
 *
 * ## Algorithm and rationale
 *
 * The audit target is "dense flow over the face ROI at quarter resolution, ~1–2 ms on GPU". This
 * project has **no OpenCV (nor any other CV dependency)** and the build is offline, so adding
 * OpenCV's `DenseInverseSearch`/DIS or Farnebäck is not an option. What is implemented instead is
 * the DIS *inverse search* formulation of Lucas–Kanade, which is the classical, dependency-free
 * way to get a dense field cheaply:
 *
 * 1. **Gaussian-free 2x2 box pyramid** of [pyramidLevels] levels. Large motion is captured at the
 *    coarse level, where a few LK iterations represent many pixels at level 0.
 * 2. **Inverse-compositional Gauss–Newton per patch.** The spatial-gradient Hessian is built from
 *    the *reference* patch only and inverted once; every iteration reuses it. This is exactly the
 *    "inverse search" trick that makes DIS fast: per iteration the cost is one 5x5 warp residual
 *    sum plus a 2x2 multiply, never a Hessian rebuild.
 * 3. **Dense grid**: one solve per cell at the coarsest resolution the caller supplies (the ROI is
 *    already quarter-resolution, so this yields one vector per 4x4 analysis pixels).
 * 4. **Texture gating**: patches whose Hessian is rank-deficient (flat wall, single straight edge)
 *    are rejected — the aperture problem would otherwise inject arbitrary flow into the motion
 *    signal. This rejection is what makes the reported [Summary.confidence] meaningful.
 *
 * What this is **not**: there is no variational refinement stage, no forward-backward consistency
 * check, and no coarse-to-fine *patch selection* over multiple candidate seeds (DIS's other half).
 * The field is therefore accurate to roughly sub-pixel on textured regions and undefined (NaN) on
 * textureless ones — which is precisely the contract `FlowField` documents.
 *
 * ## Cost
 *
 * Per frame pair the grid is `w*h` cells and the work is `w*h*(1 + 1/4 + 1/16) * iterations * (2r+1)^2`
 * warp samples. At the default 48x48 grid, 4 iterations and a 5x5 window that is ~1.5 M warp
 * samples. It runs on the dedicated flow thread, in parallel with MediaPipe inference, so it never
 * touches the camera-callback or GL thread. See `DenseFlowPipeline` for measured timings.
 *
 * ## Threading
 *
 * **Not thread-safe.** All scratch buffers are instance state and are reused across calls. Owned by
 * `DenseFlowPipeline` and only ever called from its single flow worker thread.
 */
class DenseOpticalFlow @JvmOverloads constructor(
    /** LK window radius; the window is `(2r+1)^2` pixels. */
    val windowRadius: Int = DEFAULT_WINDOW_RADIUS,
    /** Gauss–Newton iterations per pyramid level. */
    val iterations: Int = DEFAULT_ITERATIONS,
    /** Requested pyramid levels; reduced automatically when the grid is too small. */
    val pyramidLevels: Int = DEFAULT_PYRAMID_LEVELS,
    /** Minimum summed `|grad|^2` over the window for a patch to count as textured. */
    val minGradientEnergy: Float = DEFAULT_MIN_GRADIENT_ENERGY,
    /** Minimum `det(H)/trace(H)^2`; rejects single-edge (aperture) patches. */
    val minHessianIsotropy: Float = DEFAULT_MIN_HESSIAN_ISOTROPY,
    /**
     * Maximum accepted displacement magnitude in level-0 grid cells. `0` means "auto":
     * `0.5 * min(width, height)`, which bounds the solve to a physically plausible in-ROI motion.
     */
    val maxFlowGridUnits: Float = DEFAULT_MAX_FLOW_GRID_UNITS
) {
    companion object {
        const val DEFAULT_WINDOW_RADIUS = 2
        const val DEFAULT_ITERATIONS = 4
        const val DEFAULT_PYRAMID_LEVELS = 3
        const val DEFAULT_MIN_GRADIENT_ENERGY = 3.0f
        const val DEFAULT_MIN_HESSIAN_ISOTROPY = 0.005f
        const val DEFAULT_MAX_FLOW_GRID_UNITS = 0f

        private const val MAX_SUPPORTED_LEVELS = 6
        private const val CONVERGENCE_EPS = 0.01f

        /** Normalised separable 5-tap binomial kernel used before every 2x decimation. */
        private val BINOMIAL_5 = floatArrayOf(0.0625f, 0.25f, 0.375f, 0.25f, 0.0625f)
    }

    /**
     * Reused result summary of the most recent [estimate] call. Valid until the next call.
     * @property validCount cells with a finite, in-bounds flow vector.
     * @property texturedCount cells that passed the texture/Hessian gate.
     * @property meanMagnitudeGridPx mean `||U||` over valid cells, in **grid** cells per pair.
     * @property p90MagnitudeGridPx 90th-percentile `||U||` over valid cells, in grid cells.
     * @property converged false when the pyramid could not run at all (grid too small / bad input).
     */
    class Summary {
        var validCount: Int = 0
        var texturedCount: Int = 0
        var meanMagnitudeGridPx: Float = 0f
        var p90MagnitudeGridPx: Float = 0f
        var converged: Boolean = false
    }

    val summary = Summary()

    // --- Reused scratch (worker-thread confined) ---

    private var allocatedWidth = -1
    private var allocatedHeight = -1
    private var levelCount = 0

    private val refPyr = arrayOfNulls<FloatArray>(MAX_SUPPORTED_LEVELS)
    private val curPyr = arrayOfNulls<FloatArray>(MAX_SUPPORTED_LEVELS)
    private val ixPyr = arrayOfNulls<FloatArray>(MAX_SUPPORTED_LEVELS)
    private val iyPyr = arrayOfNulls<FloatArray>(MAX_SUPPORTED_LEVELS)
    private val levelW = IntArray(MAX_SUPPORTED_LEVELS)
    private val levelH = IntArray(MAX_SUPPORTED_LEVELS)

    private var workDx = FloatArray(0)
    private var workDy = FloatArray(0)
    private var coarseDx = FloatArray(0)
    private var coarseDy = FloatArray(0)
    private var magnitudeScratch = FloatArray(0)

    /**
     * Estimates a dense flow field between [refLuma] and [curLuma].
     *
     * @param refLuma reference (previous) frame luminance, one byte per cell, row-major.
     * @param curLuma current frame luminance, same geometry.
     * @param width grid width in cells.
     * @param height grid height in cells.
     * @param outDx receives `width*height` displacements in grid cells; `NaN` where invalid.
     * @param outDy receives `width*height` displacements in grid cells; `NaN` where invalid.
     * @param outValid optional `width*height` mask, `1` for valid cells.
     * @return true when a pyramid was run; per-cell validity is expressed through [summary] and
     *   the `NaN` markers, so a `true` return with `validCount == 0` is possible (textureless ROI).
     */
    @JvmOverloads
    fun estimate(
        refLuma: ByteArray,
        curLuma: ByteArray,
        width: Int,
        height: Int,
        outDx: FloatArray,
        outDy: FloatArray,
        outValid: ByteArray? = null
    ): Boolean {
        val cellCount = width * height
        summary.validCount = 0
        summary.texturedCount = 0
        summary.meanMagnitudeGridPx = 0f
        summary.p90MagnitudeGridPx = 0f
        summary.converged = false

        val minSide = 2 * windowRadius + 2
        if (width < minSide || height < minSide) return false
        if (refLuma.size < cellCount || curLuma.size < cellCount) return false
        if (outDx.size < cellCount || outDy.size < cellCount) return false

        ensureCapacity(width, height)

        // 1. Build pyramids (level 0 = input).
        val level0Ref = refPyr[0]!!
        val level0Cur = curPyr[0]!!
        for (i in 0 until cellCount) {
            level0Ref[i] = (refLuma[i].toInt() and 0xFF).toFloat()
            level0Cur[i] = (curLuma[i].toInt() and 0xFF).toFloat()
        }
        for (k in 1 until levelCount) {
            downsample2x(refPyr[k - 1]!!, levelW[k - 1], levelH[k - 1], levelW[k], levelH[k], refPyr[k]!!)
            downsample2x(curPyr[k - 1]!!, levelW[k - 1], levelH[k - 1], levelW[k], levelH[k], curPyr[k]!!)
        }

        // 2. Coarse -> fine inverse-compositional LK.
        for (level in levelCount - 1 downTo 0) {
            val w = levelW[level]
            val h = levelH[level]
            val ref = refPyr[level]!!
            val cur = curPyr[level]!!
            val ix = ixPyr[level]!!
            val iy = iyPyr[level]!!
            computeGradients(ref, w, h, ix, iy)

            val levelCells = w * h
            if (level == levelCount - 1) {
                for (i in 0 until levelCells) {
                    workDx[i] = 0f
                    workDy[i] = 0f
                }
            } else {
                upsampleFlow(w, h, w shr 1, h shr 1)
            }

            val levelMaxFlow = if (maxFlowGridUnits > 0f) {
                // The configured cap is in level-0 grid cells; scale it into this level's cells.
                (maxFlowGridUnits / (1 shl level)).coerceAtLeast(1f)
            } else {
                min(w, h).toFloat() * 0.5f
            }

            solveLevel(ref, cur, ix, iy, w, h, levelMaxFlow, countTexture = level == 0)

            // Hand this level's flow to the next (finer) level.
            if (level > 0) {
                System.arraycopy(workDx, 0, coarseDx, 0, levelCells)
                System.arraycopy(workDy, 0, coarseDy, 0, levelCells)
            }
        }

        // 3. Publish level-0 flow, marking invalid cells with NaN.
        val maxFlow = if (maxFlowGridUnits > 0f) maxFlowGridUnits else min(width, height).toFloat() * 0.5f
        var validCount = 0
        var sumMagnitude = 0f
        for (i in 0 until cellCount) {
            val dx = workDx[i]
            val dy = workDy[i]
            val ok = dx.isFinite() && dy.isFinite() && abs(dx) <= maxFlow && abs(dy) <= maxFlow
            if (ok) {
                outDx[i] = dx
                outDy[i] = dy
                outValid?.set(i, 1)
                magnitudeScratch[validCount] = sqrt(dx * dx + dy * dy)
                sumMagnitude += magnitudeScratch[validCount]
                validCount++
            } else {
                outDx[i] = Float.NaN
                outDy[i] = Float.NaN
                outValid?.set(i, 0)
            }
        }

        summary.validCount = validCount
        summary.converged = true
        if (validCount > 0) {
            summary.meanMagnitudeGridPx = sumMagnitude / validCount
            Arrays.sort(magnitudeScratch, 0, validCount)
            val idx = ((validCount - 1) * 0.90f).toInt().coerceIn(0, validCount - 1)
            summary.p90MagnitudeGridPx = magnitudeScratch[idx]
        } else {
            for (i in 0 until cellCount) outValid?.set(i, 0)
        }
        return true
    }

    // --- Internals ---

    private fun ensureCapacity(width: Int, height: Int) {
        val maxLevels = maxPyramidLevels(width, height)
        if (width != allocatedWidth || height != allocatedHeight) {
            allocatedWidth = width
            allocatedHeight = height
            val maxCells = width * height
            workDx = FloatArray(maxCells)
            workDy = FloatArray(maxCells)
            coarseDx = FloatArray(maxCells)
            coarseDy = FloatArray(maxCells)
            magnitudeScratch = FloatArray(maxCells)
            for (k in 0 until MAX_SUPPORTED_LEVELS) {
                val lw = width shr k
                val lh = height shr k
                if (lw <= 0 || lh <= 0) break
                val cells = lw * lh
                refPyr[k] = FloatArray(cells)
                curPyr[k] = FloatArray(cells)
                ixPyr[k] = FloatArray(cells)
                iyPyr[k] = FloatArray(cells)
            }
        }
        levelCount = min(pyramidLevels, maxLevels).coerceAtLeast(1)
        for (k in 0 until levelCount) {
            levelW[k] = width shr k
            levelH[k] = height shr k
        }
    }

    private fun maxPyramidLevels(width: Int, height: Int): Int {
        val minSide = 2 * windowRadius + 2
        var levels = 1
        while (levels < MAX_SUPPORTED_LEVELS &&
            (width shr levels) >= minSide &&
            (height shr levels) >= minSide
        ) {
            levels++
        }
        return levels
    }

    /**
     * Separable 5-tap binomial (`[1,4,6,4,1]/16`) low-pass followed by decimation.
     *
     * A plain box filter is not enough: a face ROI carries detail close to the decimated Nyquist
     * (lashes, teeth, specular highlights), and aliased detail makes the coarse pyramid level lock
     * onto the wrong displacement — the fine levels then cannot recover it. The binomial filter is
     * the standard cheap anti-alias for Lucas–Kanade pyramids.
     */
    private fun downsample2x(
        src: FloatArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        dst: FloatArray
    ) {
        val maxX = srcW - 1
        val maxY = srcH - 1
        for (y in 0 until dstH) {
            val sy = 2 * y
            val outRow = y * dstW
            for (x in 0 until dstW) {
                val sx = 2 * x
                var acc = 0f
                for (ky in -2..2) {
                    val yy = (sy + ky).coerceIn(0, maxY)
                    val rowBase = yy * srcW
                    var rowAcc = 0f
                    for (kx in -2..2) {
                        val xx = (sx + kx).coerceIn(0, maxX)
                        rowAcc += src[rowBase + xx] * BINOMIAL_5[kx + 2]
                    }
                    acc += rowAcc * BINOMIAL_5[ky + 2]
                }
                dst[outRow + x] = acc
            }
        }
    }

    private fun computeGradients(img: FloatArray, w: Int, h: Int, ix: FloatArray, iy: FloatArray) {
        val lastX = w - 1
        val lastY = h - 1
        for (y in 0 until h) {
            val row = y * w
            val up = if (y > 0) row - w else row
            val down = if (y < lastY) row + w else row
            for (x in 0 until w) {
                val left = if (x > 0) x - 1 else x
                val right = if (x < lastX) x + 1 else x
                ix[row + x] = (img[row + right] - img[row + left]) * 0.5f
                iy[row + x] = (img[down + x] - img[up + x]) * 0.5f
            }
        }
    }

    /**
     * Upsamples the coarse-level flow (half resolution) into [workDx]/[workDy] at [w]x[h].
     * Invalid (`NaN`) coarse cells become zero flow.
     */
    private fun upsampleFlow(w: Int, h: Int, coarseW: Int, coarseH: Int) {
        for (y in 0 until h) {
            val cy = min(y shr 1, coarseH - 1)
            val coarseRow = cy * coarseW
            val row = y * w
            for (x in 0 until w) {
                val cx = min(x shr 1, coarseW - 1)
                val cd = coarseDx[coarseRow + cx]
                workDx[row + x] = if (cd.isFinite()) cd * 2f else 0f
                val cdy = coarseDy[coarseRow + cx]
                workDy[row + x] = if (cdy.isFinite()) cdy * 2f else 0f
            }
        }
    }

    /**
     * Runs the inverse-compositional Gauss–Newton solve for every cell of one pyramid level,
     * writing into [workDx]/[workDy] (first `w*h` entries) and marking rejected cells `NaN`.
     */
    private fun solveLevel(
        ref: FloatArray,
        cur: FloatArray,
        ix: FloatArray,
        iy: FloatArray,
        w: Int,
        h: Int,
        maxFlow: Float,
        countTexture: Boolean
    ) {
        val r = windowRadius
        val windowArea = (2 * r + 1) * (2 * r + 1)
        val energyThreshold = minGradientEnergy * windowArea
        // The patch must sit at least one pixel inside the border for central differences.
        val minX = r + 1
        val maxX = w - 2 - r
        val minY = r + 1
        val maxY = h - 2 - r

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (x < minX || x > maxX || y < minY || y > maxY) {
                    workDx[row + x] = Float.NaN
                    workDy[row + x] = Float.NaN
                    continue
                }

                // Reference-patch Hessian (inverse-compositional: built once, reused every iteration).
                var sxx = 0f
                var sxy = 0f
                var syy = 0f
                for (oy in -r..r) {
                    val patchRow = (y + oy) * w
                    for (ox in -r..r) {
                        val gx = ix[patchRow + x + ox]
                        val gy = iy[patchRow + x + ox]
                        sxx += gx * gx
                        sxy += gx * gy
                        syy += gy * gy
                    }
                }

                val trace = sxx + syy
                if (trace < energyThreshold) {
                    workDx[row + x] = Float.NaN
                    workDy[row + x] = Float.NaN
                    continue
                }
                if (countTexture) summary.texturedCount++
                val det = sxx * syy - sxy * sxy
                if (det <= minHessianIsotropy * trace * trace) {
                    workDx[row + x] = Float.NaN
                    workDy[row + x] = Float.NaN
                    continue
                }
                val invDet = 1f / det
                val h00 = syy * invDet
                val h01 = -sxy * invDet
                val h11 = sxx * invDet

                var u = workDx[row + x]
                var v = workDy[row + x]
                if (!u.isFinite()) u = 0f
                if (!v.isFinite()) v = 0f

                var valid = true
                for (iter in 0 until iterations) {
                    var b0 = 0f
                    var b1 = 0f
                    for (oy in -r..r) {
                        val patchRow = (y + oy) * w
                        for (ox in -r..r) {
                            val sampleX = (x + ox) + u
                            val sampleY = (y + oy) + v
                            val curVal = sampleBilinear(cur, w, h, sampleX, sampleY)
                            if (curVal.isNaN()) {
                                valid = false
                                break
                            }
                            val diff = curVal - ref[patchRow + x + ox]
                            b0 += ix[patchRow + x + ox] * diff
                            b1 += iy[patchRow + x + ox] * diff
                        }
                        if (!valid) break
                    }
                    if (!valid) break
                    val du = -(h00 * b0 + h01 * b1)
                    val dv = -(h01 * b0 + h11 * b1)
                    if (!du.isFinite() || !dv.isFinite()) {
                        valid = false
                        break
                    }
                    u += du
                    v += dv
                    if (abs(du) + abs(dv) < CONVERGENCE_EPS) break
                }

                if (!valid || !u.isFinite() || !v.isFinite() ||
                    abs(u) > maxFlow || abs(v) > maxFlow ||
                    (x + u) < 0f || (x + u) > (w - 1).toFloat() ||
                    (y + v) < 0f || (y + v) > (h - 1).toFloat()
                ) {
                    workDx[row + x] = Float.NaN
                    workDy[row + x] = Float.NaN
                } else {
                    workDx[row + x] = u
                    workDy[row + x] = v
                }
            }
        }
    }

    /** Bilinear sample with strict interior bounds; returns `NaN` outside the image. */
    private fun sampleBilinear(img: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        if (x < 0f || y < 0f) return Float.NaN
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        if (x0 < 0 || y0 < 0 || x0 >= w - 1 || y0 >= h - 1) return Float.NaN
        val fx = x - x0
        val fy = y - y0
        val i = y0 * w + x0
        val a = img[i]
        val b = img[i + 1]
        val c = img[i + w]
        val d = img[i + w + 1]
        val top = a + (b - a) * fx
        val bottom = c + (d - c) * fx
        return top + (bottom - top) * fy
    }
}