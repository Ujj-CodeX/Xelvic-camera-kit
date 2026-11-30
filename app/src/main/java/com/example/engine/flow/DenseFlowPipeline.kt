package com.example.engine.flow

import com.example.engine.capture.FrameClock
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Asynchronous, timestamp-aware dense-flow producer for the face ROI.
 *
 * ## Data flow
 *
 * ```
 *  camera analysis thread                     flow worker thread (single)
 *  ─────────────────────                      ──────────────────────────
 *  planRoi(landmarks, w, h, ts)  ──────────►  (reads plannedRefRoi, set by worker)
 *  extract quarter-res luma ROI
 *  submit(roi, luma, ts, frameNo) ──copy──►   ring buffer
 *                                             pair with previous frame
 *                                             DenseOpticalFlow.estimate()
 *                                             FlowField ──► results[timestampNs]
 * ```
 *
 * The camera thread does exactly one bounded operation: a `gridWidth*gridHeight` byte copy into a
 * free ring slot. It never waits on the worker (no blocking queue, no lock held during compute).
 * The heavy solve runs on a dedicated daemon thread, in parallel with MediaPipe inference.
 *
 * ## Frame pairing and staleness
 *
 * - A pair is only formed between two **consecutive retained frames** whose timestamps advance and
 *   whose gap is <= [Config.maxPairGapNs]. On a larger gap, a timestamp regression, or an analysis
 *   size change the pair is dropped and the newer frame becomes the new reference — no flow is
 *   published for that frame, and consumers fall back.
 * - Both crops of a pair share the **reference** ROI rect ([FlowRoi]), so window drift is never
 *   mistaken for face motion. The rect re-anchors between pairs when the face box has drifted more
 *   than [Config.maxRectDriftFraction] of the ROI; that costs exactly one frame of flow.
 * - Results are looked up by **exact capture timestamp** ([resultFor]). A field can never be
 *   consumed as the motion of a different frame.
 *
 * ## Buffer ownership
 *
 * [Config.bufferCount] fixed ring buffers, allocated once. The camera thread fills a slot and
 * enqueues an [Input]; the worker is the **only** thread that releases slots, so a slot cannot be
 * recycled while the worker is reading it. If every slot is busy the frame is dropped (and counted)
 * instead of blocking the camera callback.
 *
 * ## Threading
 *
 * [planRoi] and [submit] are called from the camera analysis thread; [resultFor] / [latestResult]
 * from the signal thread; the estimator runs on the worker. All shared state is guarded by one
 * short-held lock; the solve itself is lock-free.
 *
 * @param nowNs injectable monotonic clock (tests).
 * @param executorOverride injectable executor (tests pass a synchronous one); when null a lazily
 *   created single daemon thread is used.
 */
class DenseFlowPipeline @JvmOverloads constructor(
    private val config: Config = Config(),
    private val nowNs: () -> Long = { FrameClock.elapsedRealtimeNs() },
    private val executorOverride: FlowTaskExecutor? = null,
    private val estimator: DenseOpticalFlow = DenseOpticalFlow()
) {
    /**
     * @property enabled master switch. Disabled by default at the provider level; see
     *   `ProviderConfig.computeDenseFlow`.
     * @property baseDownsample analysis pixels per flow cell at the quarter-resolution target.
     * @property maxGridDimension hard cap on cells per axis (bounds cost and memory).
     * @property minGridDimension minimum cells per axis; smaller ROIs produce no flow.
     * @property roiMargin extra margin per side around the landmark box, as a fraction of its size.
     * @property maxPairGapNs pair gap above which frames are not considered consecutive.
     * @property maxRectDriftFraction ROI centre drift (fraction of ROI size) that forces a re-anchor.
     * @property minTextureCoverage fraction of the ROI that must carry usable texture before the
     *   field is considered confident. Below this, confidence is scaled down proportionally.
     * @property resultHistory number of recent fields retained for timestamp lookup.
     * @property bufferCount ring slots available to the camera thread.
     * @property threadName worker thread name (diagnostics).
     */
    data class Config(
        val enabled: Boolean = false,
        val baseDownsample: Int = 4,
        val maxGridDimension: Int = 48,
        val minGridDimension: Int = 12,
        val roiMargin: Float = 0.25f,
        val maxPairGapNs: Long = 100_000_000L,
        val maxRectDriftFraction: Float = 0.25f,
        val minTextureCoverage: Float = 0.15f,
        val resultHistory: Int = 4,
        val bufferCount: Int = 3,
        val threadName: String = "xelvic-dense-flow"
    )

    /** Minimal executor abstraction so tests can run the worker inline. */
    fun interface FlowTaskExecutor {
        fun execute(task: Runnable)
    }

    private class Input(
        val bufferIndex: Int,
        val roi: FlowRoi,
        val timestampNs: Long,
        val frameNumber: Long
    ) {
        var released: Boolean = false
    }

    private val lock = Any()

    private val bufferCapacity = config.maxGridDimension * config.maxGridDimension
    private val buffers = Array(config.bufferCount.coerceAtLeast(2)) { ByteArray(bufferCapacity) }
    private val bufferInUse = BooleanArray(buffers.size)

    private val queue = ArrayDeque<Input>(8)
    private val pendingReleases = ConcurrentLinkedQueue<Input>()
    private val results = ArrayDeque<FlowField>(config.resultHistory)

    private var ref: Input? = null
    private var generation: Int = 0

    /**
     * ROI of the frame currently held as the pairing reference, published for [planRoi].
     * Written by the worker, read by the camera thread.
     */
    @Volatile
    private var plannedRefRoi: FlowRoi? = null

    @Volatile
    private var plannedRefTimestampNs: Long = 0L

    @Volatile
    var enabled: Boolean = config.enabled
        private set

    // --- Worker scratch (single-thread confined) ---
    private var outDx = FloatArray(0)
    private var outDy = FloatArray(0)
    private var outValid = ByteArray(0)
    private var fieldDx = FloatArray(0)
    private var fieldDy = FloatArray(0)

    // --- Telemetry ---
    private val publishedCounter = AtomicInteger(0)
    private val droppedCounter = AtomicInteger(0)
    private val pairRejectedCounter = AtomicInteger(0)

    @Volatile
    var lastComputeMs: Float = 0f
        private set

    @Volatile
    var averageComputeMs: Float = 0f
        private set

    @Volatile
    var lastConfidence: Float = 0f
        private set

    /** Flow fields published so far. */
    val publishedCount: Int get() = publishedCounter.get()

    /** Frames dropped because every ring slot was busy. */
    val droppedInputCount: Int get() = droppedCounter.get()

    /** Frame pairs rejected for gap/timestamp/geometry reasons. */
    val pairRejectedCount: Int get() = pairRejectedCounter.get()

    private val scheduled = AtomicBoolean(false)
    private val drainTask = Runnable { drain() }

    private val executor: FlowTaskExecutor = executorOverride ?: LazySingleThreadExecutor(config.threadName)

    /**
     * Enables or disables flow production. Any state is cleared on a transition so a re-enable
     * never pairs across the gap.
     */
    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        reset()
    }

    /**
     * Chooses the ROI to sample for the current frame.
     *
     * Returns the reference frame's rect whenever it is still compatible with the freshly derived
     * face box (so the pair is spatially aligned); otherwise returns a fresh rect, which makes
     * [submit] re-anchor. Returns null when there are no usable landmarks or the ROI is degenerate.
     */
    fun planRoi(
        landmarks: FloatArray?,
        analysisWidth: Int,
        analysisHeight: Int,
        timestampNs: Long
    ): FlowRoi? {
        if (!enabled) return null
        if (analysisWidth <= 0 || analysisHeight <= 0) return null
        if (landmarks == null || landmarks.size < 3) return null
        val desired = deriveRoi(landmarks, analysisWidth, analysisHeight) ?: return null

        val refRoi = plannedRefRoi ?: return desired
        if (refRoi.analysisWidth != analysisWidth || refRoi.analysisHeight != analysisHeight) return desired
        if (timestampNs <= plannedRefTimestampNs ||
            timestampNs - plannedRefTimestampNs > config.maxPairGapNs
        ) {
            return desired
        }
        return if (compatible(refRoi, desired)) refRoi else desired
    }

    /**
     * Copies the quarter-resolution luma ROI into the ring and schedules the worker.
     *
     * @return true when the frame was accepted. Never blocks.
     */
    fun submit(roi: FlowRoi, luma: ByteArray, timestampNs: Long, frameNumber: Long): Boolean {
        if (!enabled) return false
        val cells = roi.cellCount
        if (cells > bufferCapacity || luma.size < cells) {
            droppedCounter.incrementAndGet()
            return false
        }
        synchronized(lock) {
            var index = -1
            for (i in buffers.indices) {
                if (!bufferInUse[i]) {
                    index = i
                    break
                }
            }
            if (index < 0) {
                droppedCounter.incrementAndGet()
                return false
            }
            bufferInUse[index] = true
            System.arraycopy(luma, 0, buffers[index], 0, cells)
            queue.addLast(Input(index, roi, timestampNs, frameNumber))
        }
        scheduleDrain()
        return true
    }

    /** Most recent field whose `timestampNs` matches [timestampNs] exactly, or null. */
    fun resultFor(timestampNs: Long): FlowField? {
        synchronized(lock) {
            for (field in results) {
                if (field.timestampNs == timestampNs) return field
            }
        }
        return null
    }

    /** Newest published field, or null. */
    fun latestResult(): FlowField? {
        synchronized(lock) { return results.peekLast() }
    }

    /** Clears pairing state, queued inputs and published results. Safe to call any time. */
    fun reset() {
        synchronized(lock) {
            generation++
            while (queue.isNotEmpty()) {
                releaseLocked(queue.removeFirst())
            }
            ref?.let { pendingReleases.add(it) }
            ref = null
            results.clear()
            plannedRefRoi = null
            plannedRefTimestampNs = 0L
        }
    }

    /** Stops the worker thread and clears state. The pipeline is unusable afterwards. */
    fun close() {
        reset()
        (executor as? LazySingleThreadExecutor)?.shutdown()
    }

    // --- Worker ---

    private fun scheduleDrain() {
        if (scheduled.compareAndSet(false, true)) {
            try {
                executor.execute(drainTask)
            } catch (_: Throwable) {
                // Executor rejected (e.g. shutting down): leave `scheduled` cleared so a later
                // submit can retry rather than latching flow off permanently.
                scheduled.set(false)
            }
        }
    }

    private fun drain() {
        scheduled.set(false)
        while (true) {
            val next = synchronized(lock) {
                releasePendingLocked()
                if (queue.isEmpty()) null else queue.removeFirst()
            } ?: return
            if (!process(next)) return
        }
    }

    /** Runs one pair for [current]. Returns false when the worker should stop draining. */
    private fun process(current: Input): Boolean {
        val previous: Input?
        val gen: Int
        synchronized(lock) {
            releasePendingLocked()
            gen = generation
            previous = ref
        }

        if (previous == null) {
            synchronized(lock) {
                if (generation != gen) {
                    releaseLocked(current)
                    return true
                }
                ref = current
            }
            publishPlanningRoi(current)
            return true
        }

        val dtNs = current.timestampNs - previous.timestampNs
        if (dtNs <= 0L || dtNs > config.maxPairGapNs || !sameGeometry(previous.roi, current.roi)) {
            pairRejectedCounter.incrementAndGet()
            synchronized(lock) {
                if (generation != gen) {
                    releaseLocked(current)
                    return true
                }
                releaseLocked(previous)
                ref = current
            }
            publishPlanningRoi(current)
            return true
        }

        val roi = previous.roi
        val w = roi.gridWidth
        val h = roi.gridHeight
        val cells = w * h
        ensureOutputBuffers(cells)

        val startNs = nowNs()
        val ran = estimator.estimate(
            buffers[previous.bufferIndex],
            buffers[current.bufferIndex],
            w,
            h,
            outDx,
            outDy,
            outValid
        )
        val elapsedMs = (nowNs() - startNs).toFloat() / 1_000_000f
        lastComputeMs = elapsedMs
        averageComputeMs = if (averageComputeMs <= 0f) elapsedMs else averageComputeMs * 0.8f + elapsedMs * 0.2f

        if (ran) {
            publishField(previous, current, roi, w, h, cells, dtNs)
        }

        synchronized(lock) {
            if (generation != gen) {
                releaseLocked(current)
                return true
            }
            releaseLocked(previous)
            ref = current
        }
        publishPlanningRoi(current)
        return true
    }

    private fun publishField(
        previous: Input,
        current: Input,
        roi: FlowRoi,
        w: Int,
        h: Int,
        cells: Int,
        dtNs: Long
    ) {
        val downsample = roi.downsample.toFloat()
        var validCount = 0
        var sumMagnitude = 0f
        for (i in 0 until cells) {
            val gridDx = outDx[i]
            val gridDy = outDy[i]
            if (gridDx.isFinite() && gridDy.isFinite()) {
                val dx = gridDx * downsample
                val dy = gridDy * downsample
                fieldDx[i] = dx
                fieldDy[i] = dy
                val mag = kotlin.math.sqrt(dx * dx + dy * dy)
                sumMagnitude += mag
                validCount++
            } else {
                fieldDx[i] = Float.NaN
                fieldDy[i] = Float.NaN
            }
        }

        val summary = estimator.summary
        val texturedCount = summary.texturedCount
        val validFraction = validCount.toFloat() / cells
        val solveSuccess = if (texturedCount > 0) (validCount.toFloat() / texturedCount).coerceIn(0f, 1f) else 0f
        val textureCoverage = texturedCount.toFloat() / cells
        val coverageWeight = (textureCoverage / config.minTextureCoverage.coerceAtLeast(1e-3f)).coerceIn(0f, 1f)
        val confidence = (solveSuccess * coverageWeight).coerceIn(0f, 1f)
        val meanMagnitudePx = if (validCount > 0) sumMagnitude / validCount else 0f
        val p90MagnitudePx = summary.p90MagnitudeGridPx * downsample
        val dtSec = dtNs.toFloat() / 1_000_000_000f

        val field = FlowField(
            timestampNs = current.timestampNs,
            referenceTimestampNs = previous.timestampNs,
            frameNumber = current.frameNumber,
            referenceFrameNumber = previous.frameNumber,
            roi = roi,
            dxPx = fieldDx.copyOf(),
            dyPx = fieldDy.copyOf(),
            validCount = validCount,
            texturedCount = texturedCount,
            validFraction = validFraction,
            confidence = confidence,
            meanMagnitudePx = meanMagnitudePx,
            p90MagnitudePx = p90MagnitudePx,
            dtSec = dtSec
        )
        lastConfidence = confidence
        publishedCounter.incrementAndGet()
        synchronized(lock) {
            while (results.size >= config.resultHistory) results.removeFirst()
            results.addLast(field)
        }
    }

    private fun publishPlanningRoi(input: Input) {
        plannedRefRoi = input.roi
        plannedRefTimestampNs = input.timestampNs
    }

    private fun releasePendingLocked() {
        while (true) {
            val toRelease = pendingReleases.poll() ?: return
            releaseLocked(toRelease)
        }
    }

    private fun releaseLocked(input: Input) {
        if (input.released) return
        input.released = true
        bufferInUse[input.bufferIndex] = false
    }

    private fun ensureOutputBuffers(cells: Int) {
        if (outDx.size < cells) {
            outDx = FloatArray(cells)
            outDy = FloatArray(cells)
            outValid = ByteArray(cells)
            fieldDx = FloatArray(cells)
            fieldDy = FloatArray(cells)
        }
    }

    // --- ROI derivation ---

    /**
     * A pair may only be measured between two crops covering **exactly** the same image window.
     * Comparing the origin as well as the dimensions is essential: if [planRoi] re-anchored to a
     * drifted rect, the two buffers are spatially offset and the offset would be indistinguishable
     * from genuine motion. Such a pair is rejected and the newer frame becomes the reference.
     */
    private fun sameGeometry(a: FlowRoi, b: FlowRoi): Boolean = a.matches(b)

    private fun compatible(reference: FlowRoi, desired: FlowRoi): Boolean {
        if (reference.analysisWidth != desired.analysisWidth ||
            reference.analysisHeight != desired.analysisHeight ||
            reference.downsample != desired.downsample
        ) {
            return false
        }
        val dx = abs(reference.centerXPx - desired.centerXPx)
        val dy = abs(reference.centerYPx - desired.centerYPx)
        return dx <= reference.roiWidthPx * config.maxRectDriftFraction &&
            dy <= reference.roiHeightPx * config.maxRectDriftFraction
    }

    private fun deriveRoi(landmarks: FloatArray, analysisWidth: Int, analysisHeight: Int): FlowRoi? {
        var minU = Float.MAX_VALUE
        var minV = Float.MAX_VALUE
        var maxU = -Float.MAX_VALUE
        var maxV = -Float.MAX_VALUE
        val count = landmarks.size / 3
        for (i in 0 until count) {
            val u = landmarks[i * 3]
            val v = landmarks[i * 3 + 1]
            if (!u.isFinite() || !v.isFinite()) continue
            if (u < minU) minU = u
            if (u > maxU) maxU = u
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        if (minU > maxU || minV > maxV) return null

        val boxW = maxU - minU
        val boxH = maxV - minV
        if (boxW <= 1e-4f || boxH <= 1e-4f) return null

        val margin = config.roiMargin.coerceIn(0f, 1f)
        val leftU = (minU - boxW * margin).coerceIn(0f, 1f)
        val topV = (minV - boxH * margin).coerceIn(0f, 1f)
        val rightU = (maxU + boxW * margin).coerceIn(0f, 1f)
        val bottomV = (maxV + boxH * margin).coerceIn(0f, 1f)
        if (rightU <= leftU || bottomV <= topV) return null

        val leftPx = (leftU * analysisWidth).toInt().coerceIn(0, analysisWidth - 1)
        val topPx = (topV * analysisHeight).toInt().coerceIn(0, analysisHeight - 1)
        val rightPx = ceil(rightU * analysisWidth).toInt().coerceIn(leftPx + 1, analysisWidth)
        val bottomPx = ceil(bottomV * analysisHeight).toInt().coerceIn(topPx + 1, analysisHeight)
        val roiPxW = rightPx - leftPx
        val roiPxH = bottomPx - topPx
        if (roiPxW < 8 || roiPxH < 8) return null

        var downsample = config.baseDownsample.coerceAtLeast(1)
        while (roiPxW / downsample > config.maxGridDimension ||
            roiPxH / downsample > config.maxGridDimension
        ) {
            downsample *= 2
            if (downsample > 64) return null
        }

        // Multiples of 4 so a 3-level pyramid (÷4) stays exact at every level.
        var gridW = ((roiPxW / downsample) / 4) * 4
        var gridH = ((roiPxH / downsample) / 4) * 4
        gridW = gridW.coerceAtMost(config.maxGridDimension)
        gridH = gridH.coerceAtMost(config.maxGridDimension)
        if (gridW < config.minGridDimension || gridH < config.minGridDimension) return null

        val outW = gridW * downsample
        val outH = gridH * downsample
        val outLeft = (leftPx + (roiPxW - outW) / 2).coerceIn(0, analysisWidth - outW)
        val outTop = (topPx + (roiPxH - outH) / 2).coerceIn(0, analysisHeight - outH)
        return FlowRoi(analysisWidth, analysisHeight, outLeft, outTop, gridW, gridH, downsample)
    }

    /** Lazily created daemon executor used when no override is supplied. */
    private class LazySingleThreadExecutor(private val threadName: String) : FlowTaskExecutor {
        @Volatile
        private var delegate: ExecutorService? = null

        override fun execute(task: Runnable) {
            val service = delegate ?: synchronized(this) {
                delegate ?: Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, threadName).apply { isDaemon = true }
                }.also { delegate = it }
            }
            service.execute(task)
        }

        fun shutdown() {
            val service = delegate ?: return
            delegate = null
            service.shutdownNow()
            try {
                service.awaitTermination(200, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}