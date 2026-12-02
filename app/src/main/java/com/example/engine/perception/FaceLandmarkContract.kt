package com.example.engine.perception

/**
 * The single authoritative statement of the tracker-to-mesh face-landmark contract
 * (Phase 0 contract lock — Geometry & Head Binding audit, item 1).
 *
 * ## The contract
 *
 * | Producer / consumer | Count | Indices | Notes |
 * |---|---|---|---|
 * | MediaPipe Face Landmarker (tracker) | **478** | `0..477` | 468 face landmarks, then 10 iris landmarks |
 * | Canonical face mesh (`UvRegistry`, `FaceMeshRenderer`) | **468** | `0..467` | consumes the first 468 landmarks by identity: landmark `i` maps to vertex `i` |
 * | Iris (optional extra) | **10** | `468..477` | subject-right `468..472` (`#468` centre), subject-left `473..477` (`#473` centre) |
 *
 * The tracker appends the 10 iris landmarks *after* the 468 canonical face landmarks, so a
 * consumer that needs only the mesh reads the first 468 and never indexes past 467. Iris is
 * **optional**: the tracker can be configured without iris output (see
 * `PerformanceGovernor.setFilterIrisRequirement`), in which case a snapshot legitimately carries
 * 468 landmarks. A snapshot must never carry fewer than [FACE_MESH_LANDMARK_COUNT].
 *
 * Before this contract existed the 478 requirement lived only inside
 * `FaceGeometrySnapshot.hasFiniteLandmarks()` while the mesh consumed 468 — a latent split that
 * would have rejected every 468-point provider. `hasFiniteLandmarks()` now enforces
 * [MIN_ACCEPTED_LANDMARK_COUNT] (iris-optional) and the iris-requiring path is expressed by
 * [hasIris] / [meets], so the 478 and 468 numbers are defined once, here.
 */
object FaceLandmarkContract {

    /** Canonical face-mesh landmarks consumed by the 468-vertex mesh (indices `0..467`). */
    const val FACE_MESH_LANDMARK_COUNT: Int = 468

    /** Iris landmarks the tracker appends after the mesh landmarks (indices `468..477`). */
    const val IRIS_LANDMARK_COUNT: Int = 10

    /** Full tracker output when iris is enabled: 468 face + 10 iris. */
    const val TRACKER_LANDMARK_COUNT: Int = FACE_MESH_LANDMARK_COUNT + IRIS_LANDMARK_COUNT

    /** Smallest landmark count a tracked snapshot may carry: the mesh landmarks. Iris is optional. */
    const val MIN_ACCEPTED_LANDMARK_COUNT: Int = FACE_MESH_LANDMARK_COUNT

    /** Largest accepted landmark count: the full 478-point tracker output. */
    const val MAX_ACCEPTED_LANDMARK_COUNT: Int = TRACKER_LANDMARK_COUNT

    /** Number of floats in the flat `landmarks` array for [count] landmarks. */
    fun floatCount(count: Int): Int = count * 3

    /** True when [landmarkCount] is enough to drive the canonical 468-vertex mesh. */
    fun hasFaceMesh(landmarkCount: Int): Boolean = landmarkCount >= FACE_MESH_LANDMARK_COUNT

    /** True when [landmarkCount] includes the 10 appended iris landmarks. */
    fun hasIris(landmarkCount: Int): Boolean = landmarkCount >= TRACKER_LANDMARK_COUNT

    /**
     * True when [landmarkCount] satisfies the contract for a consumer that may or may not
     * require iris. Consumers that require iris (`CompiledEffect.requiresIris`) pass
     * `requiresIris = true` and are held to the full 478. Counts above
     * [MAX_ACCEPTED_LANDMARK_COUNT] are tolerated (only the first 468 are read), matching the
     * historical `>=` acceptance behaviour.
     */
    fun meets(landmarkCount: Int, requiresIris: Boolean): Boolean =
        if (requiresIris) hasIris(landmarkCount) else hasFaceMesh(landmarkCount)
}
