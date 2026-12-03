package com.example.engine.perception

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Stable slot assignment for shared-effect multi-face.
 *
 * MediaPipe's face landmarker returns face lists in detection order and exposes **no tracking ID**
 * (`result.faceLandmarks()`), so temporal filters cannot simply follow list position: when two
 * faces cross or one disappears, the order can change and a filter would jump to the wrong head.
 *
 * This tracker assigns each detection to a persistent slot (`faceIndex`) by nearest normalised
 * centroid + face-box size. A slot is retained briefly after its face disappears so the per-face
 * `SignalPipeline` can run its normal HOLD/FADING lifecycle instead of snapping to NO_FACE.
 *
 * Thread-confined to the provider's result callback; no allocation-heavy state.
 */
class FaceIdentityTracker(
    private val maxFaces: Int = MultiFaceSupport.MAX_SUPPORTED_FACES,
    private val retentionNs: Long = DEFAULT_RETENTION_NS,
    private val maxMatchCost: Float = 1.5f
) {

    companion object {
        const val DEFAULT_RETENTION_NS: Long = 750_000_000L
    }

    /** Normalised landmark-box summary for one detection. */
    data class Detection(
        val centroidX: Float,
        val centroidY: Float,
        val width: Float
    )

    class Assignment(
        /** One entry per detection; `-1` means no slot was free (detection is dropped). */
        val faceIndices: IntArray,
        /** Previously active slots with no detection this frame and still inside retention. */
        val staleSlots: IntArray
    )

    private val slotX = FloatArray(maxFaces)
    private val slotY = FloatArray(maxFaces)
    private val slotWidth = FloatArray(maxFaces)
    private val slotLastSeenNs = LongArray(maxFaces) { Long.MIN_VALUE }
    private val usedScratch = BooleanArray(maxFaces)
    private val assignedScratch = BooleanArray(maxFaces)

    @Synchronized
    fun reset() {
        for (i in 0 until maxFaces) {
            slotLastSeenNs[i] = Long.MIN_VALUE
            slotX[i] = 0f
            slotY[i] = 0f
            slotWidth[i] = 0f
        }
    }

    @Synchronized
    fun assign(detections: List<Detection>, nowNs: Long): Assignment {
        java.util.Arrays.fill(usedScratch, false)
        java.util.Arrays.fill(assignedScratch, false)

        val indices = IntArray(detections.size) { -1 }
        for (d in detections.indices) {
            val detection = detections[d]
            var bestSlot = -1
            var bestCost = Float.MAX_VALUE
            for (s in 0 until maxFaces) {
                if (usedScratch[s] || !isActive(s, nowNs)) continue
                val cost = matchCost(detection, s)
                if (cost < bestCost) {
                    bestCost = cost
                    bestSlot = s
                }
            }
            if (bestSlot < 0 || bestCost > maxMatchCost) {
                bestSlot = firstFreeSlot(nowNs)
            }
            if (bestSlot < 0) continue
            usedScratch[bestSlot] = true
            assignedScratch[bestSlot] = true
            indices[d] = bestSlot
            slotX[bestSlot] = detection.centroidX
            slotY[bestSlot] = detection.centroidY
            slotWidth[bestSlot] = detection.width
            slotLastSeenNs[bestSlot] = nowNs
        }

        val stale = ArrayList<Int>(maxFaces)
        for (s in 0 until maxFaces) {
            if (!assignedScratch[s] && isActive(s, nowNs)) {
                stale.add(s)
            }
        }
        return Assignment(indices, stale.toIntArray())
    }

    private fun firstFreeSlot(nowNs: Long): Int {
        for (s in 0 until maxFaces) {
            if (!usedScratch[s] && !isActive(s, nowNs)) return s
        }
        return -1
    }

    private fun isActive(slot: Int, nowNs: Long): Boolean {
        val last = slotLastSeenNs[slot]
        return last != Long.MIN_VALUE && nowNs - last <= retentionNs
    }

    private fun matchCost(detection: Detection, slot: Int): Float {
        val referenceWidth = maxOf(slotWidth[slot], detection.width, 0.01f)
        val distance = hypot(
            detection.centroidX - slotX[slot],
            detection.centroidY - slotY[slot]
        ) / referenceWidth
        val sizeDelta = abs(detection.width - slotWidth[slot]) / referenceWidth
        return distance + 0.5f * sizeDelta
    }
}
