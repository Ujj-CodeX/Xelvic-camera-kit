package com.example.engine.signal

import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.perception.MultiFaceSupport

/**
 * One `SignalPipeline` per tracked face, sharing nothing but the class implementation.
 *
 * Each pipeline keeps its own pose/blendshape/face-width one-euro filters, prediction history and
 * lifecycle, so two faces never borrow each other's temporal state. The primary pipeline remains
 * the one exposed to the app (`CameraController.signalPipeline`) for telemetry and still-photo
 * fallback.
 *
 * Missing slots receive a no-face snapshot with the current frame metadata so the pipeline runs its
 * normal HOLD/FADING lifecycle instead of freezing forever.
 */
class MultiFaceSignalChain(
    val primary: SignalPipeline,
    private val maxFaces: Int = MultiFaceSupport.MAX_SUPPORTED_FACES
) {

    private val pipelines: List<SignalPipeline> = List(maxFaces) { index ->
        if (index == 0) primary else SignalPipeline()
    }

    fun pipelineFor(faceIndex: Int): SignalPipeline? =
        pipelines.getOrNull(faceIndex)

    fun processSnapshots(snapshots: List<FaceGeometrySnapshot>, nowNs: Long) {
        val base = snapshots.firstOrNull()
        for (slot in 0 until maxFaces) {
            val snapshot = snapshots.firstOrNull { it.faceIndex == slot }
            if (snapshot != null) {
                pipelines[slot].processSnapshot(snapshot, nowNs)
            } else if (slot == 0 ||
                pipelines[slot].getLatestState().lifecycle != FaceLifecycle.State.NO_FACE
            ) {
                pipelines[slot].processSnapshot(noFaceForSlot(base, slot, nowNs), nowNs)
            }
            // A secondary slot that has never been acquired is not processed at all, so the
            // single-face path keeps its original per-frame allocation shape.
        }
    }

    /**
     * Single-snapshot fast path. Avoids the List allocation in [processSnapshots] while preserving
     * the secondary slot's HOLD/FADING tombstone behaviour.
     */
    fun processSingleSnapshot(snapshot: FaceGeometrySnapshot, nowNs: Long) {
        if (pipelines.isEmpty()) return
        if (snapshot.faceIndex == 0) {
            pipelines[0].processSnapshot(snapshot, nowNs)
        } else {
            pipelines[0].processSnapshot(noFaceForSlot(snapshot, 0, nowNs), nowNs)
        }
        if (pipelines.size > 1) {
            if (snapshot.faceIndex == 1) {
                pipelines[1].processSnapshot(snapshot, nowNs)
            } else if (pipelines[1].getLatestState().lifecycle != FaceLifecycle.State.NO_FACE) {
                pipelines[1].processSnapshot(noFaceForSlot(snapshot, 1, nowNs), nowNs)
            }
        }
    }

    /** True while slot 1 is visible or fading; lets the GL thread bypass per-frame list building. */
    fun hasActiveSecondaryFace(): Boolean {
        if (pipelines.size < 2) return false
        val latest = pipelines[1].getLatestState()
        return latest.isVisible || latest.lifecycle != FaceLifecycle.State.NO_FACE
    }

    /** Primary-only predicted state; no list allocation and no second-pipeline consumption. */
    fun consumeLatestPrimaryState(
        renderElapsedNs: Long,
        predictionEnabled: Boolean
    ): FaceState = pipelines.firstOrNull()?.consumeLatestPredictedState(
        renderElapsedNs = renderElapsedNs,
        predictionEnabled = predictionEnabled
    ) ?: FaceState.EMPTY

    /**
     * Predicted states for the GL thread. Slot 0 is always returned (global post/overlay fallback);
     * higher slots are returned only while visible or fading, so a single tracked face stays on the
     * original one-instance render path.
     */
    fun consumeLatestPredictedStates(
        renderElapsedNs: Long,
        predictionEnabled: Boolean
    ): List<FaceState> {
        val result = ArrayList<FaceState>(maxFaces)
        for (slot in 0 until maxFaces) {
            if (slot > 0) {
                val latest = pipelines[slot].getLatestState()
                if (!latest.isVisible && latest.lifecycle == FaceLifecycle.State.NO_FACE) {
                    continue
                }
            }
            val state = pipelines[slot].consumeLatestPredictedState(
                renderElapsedNs = renderElapsedNs,
                predictionEnabled = predictionEnabled
            )
            if (slot == 0 || state.isVisible || state.lifecycle != FaceLifecycle.State.NO_FACE) {
                result.add(state)
            }
        }
        return result
    }

    fun getLatestStates(): List<FaceState> = pipelines.map { it.getLatestState() }

    fun reset() {
        for (pipeline in pipelines) {
            pipeline.reset()
        }
    }

    fun resetPoseFilters() {
        for (pipeline in pipelines) {
            pipeline.poseFilter.reset()
            pipeline.latencyCompensator.reset()
        }
    }

    fun setTargetTrackerCadenceHz(cadenceHz: Int) {
        for (pipeline in pipelines) {
            pipeline.latencyCompensator.setTargetTrackerCadenceHz(cadenceHz)
        }
    }

    fun setPredictionEnabled(enabled: Boolean) {
        for (pipeline in pipelines) {
            pipeline.isPredictionEnabled = enabled
        }
    }

    private fun noFaceForSlot(
        base: FaceGeometrySnapshot?,
        slot: Int,
        nowNs: Long
    ): FaceGeometrySnapshot {
        if (base == null) {
            return FaceGeometrySnapshot.noFace(
                timestampNs = nowNs,
                faceIndex = slot
            )
        }
        return base.copy(
            isTracking = false,
            landmarks = null,
            rawPoseMatrix = null,
            blendshapes = emptyMap(),
            denseFlow = null,
            faceIndex = slot
        )
    }
}
