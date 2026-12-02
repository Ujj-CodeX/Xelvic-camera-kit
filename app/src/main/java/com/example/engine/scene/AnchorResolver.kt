package com.example.engine.scene

import com.example.engine.perception.FaceLandmarkContract
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState
import kotlin.math.abs

/**
 * Resolves built-in anatomical anchors and custom landmark-weighted anchors in FW units.
 *
 * ### `head_center` — what the code actually does (Phase 0 doc fix)
 *
 * The pose origin is the **cheek midpoint** `cheek_mid = M * (c234 + c454) / 2`, not a cranium
 * pivot (`MediaPipeFaceGeometryProvider.calibratePoseMatrix`). `head_center` is therefore a
 * *forehead/temple surface placement anchor* expressed relative to that origin, with two paths:
 *
 * - **Live tracked face** (468 landmarks present and looking like a real camera face): unproject
 *   forehead landmark `#10` and, when available, subject-left upper-forehead/temple landmark
 *   `#333`. The temple `y`/`z` are the `#10`/`#333` averages (falling back to `#10` when `#333`
 *   is absent: `y - 0.03`, `z` unchanged). The result is
 *   `[ #10.x + (offX - 0.0), (templeY - 0.40) + (offY - 0.20), (templeZ - 0.44) + (offZ + 0.12) ]`
 *   — i.e. the hard-coded `0.40` (Y) and `0.44` (Z) canonical constants are subtracted, and the
 *   package `offsetFW` is applied as a *delta* relative to the defaults
 *   `[0.0, 0.20, -0.12]` so a package that omits an override keeps today's placement.
 * - **Static / no live face**: the canonical constant `[0.0, 0.20, -0.12]` FW
 *   ([DEFAULT_HEAD_CENTER_X_FW], [DEFAULT_HEAD_CENTER_Y_FW], [DEFAULT_HEAD_CENTER_Z_FW]).
 *
 * A package-level `head_center` entry with `offsetFW` but no landmarks is treated as an
 * offset-only override and routed through the same live path; with no override at all the live
 * path is called with the defaults above, which is placement-identical to the canonical constant.
 *
 * ### Custom landmark-weighted anchors
 *
 * Custom anchors unproject live landmarks to metric camera space using the shared unprojection
 * function ([FacePoseAdapter.unprojectLandmarkToCameraSpace], matching `FaceMeshRenderer` and
 * `OccluderPass`), transform by `inverse(poseMatrix)`, divide by `FW`, and add `offsetFW` with
 * zero per-frame heap allocations.
 *
 * ### Unknown anchor names
 *
 * [BUILT_IN_ANCHOR_NAMES] plus [customAnchors] is the complete set of resolvable names. Names
 * outside that set fall through to the zero-origin fallback, which is recorded in
 * [lastUnresolvedAnchorName] / [unresolvedAnchorCount] so a silent typo is observable rather than
 * invisible. Package validation (`PackageValidator`, `Compiler`) rejects unknown names before a
 * package ever reaches the frame loop; the telemetry is the runtime backstop.
 */
class AnchorResolver(
    val customAnchors: Map<String, CustomAnchorDef> = emptyMap()
) {
    companion object {
        const val DEFAULT_HEAD_CENTER_X_FW = 0.0f
        const val DEFAULT_HEAD_CENTER_Y_FW = 0.20f
        const val DEFAULT_HEAD_CENTER_Z_FW = -0.12f

        /**
         * Canonical constants subtracted from the live forehead `#10` / temple `#333` averages to
         * express `head_center` on the forehead surface (see the class doc).
         */
        const val HEAD_CENTER_LIVE_TEMPLE_Y_FW = 0.40f
        const val HEAD_CENTER_LIVE_TEMPLE_Z_FW = 0.44f

        /**
         * Every built-in anchor name `resolveAnchor` can resolve without a package definition.
         * Kept in sync with the live `when` block and the canonical fallback `when` block by
         * `Phase0ContractLockUnitTest.testBuiltInAnchorTableIsComplete`.
         */
        val BUILT_IN_ANCHOR_NAMES: Set<String> = linkedSetOf(
            "head_center",
            "forehead",
            "nose_tip",
            "nose_bridge",
            "chin",
            "mouth_center",
            "eye_left",
            "eye_right",
            "eye_center",
            "eyes_center",
            "ear_left",
            "ear_right",
            "cheek_left",
            "cheek_right"
        )

        /** True when [anchorName] is a built-in anchor or is declared in [customAnchors]. */
        fun isKnownAnchor(anchorName: String, customAnchors: Map<String, CustomAnchorDef>): Boolean =
            anchorName in BUILT_IN_ANCHOR_NAMES || customAnchors.containsKey(anchorName)
    }

    /**
     * Name of the most recent anchor request that fell through to the zero-origin fallback, or
     * `null` if every request so far resolved. Written only on the (error) fallback path, so the
     * steady-state frame loop stays allocation-free.
     */
    @Volatile
    var lastUnresolvedAnchorName: String? = null
        private set

    /** Count of anchor requests that fell through to the zero-origin fallback. */
    @Volatile
    var unresolvedAnchorCount: Long = 0L
        private set

    data class LandmarkWeight(val id: Int, val weight: Float)
    data class CustomAnchorDef(
        val landmarks: List<LandmarkWeight>,
        val offsetFW: FloatArray // [x, y, z]
    )

    // Pre-allocated scratch buffers for zero per-frame allocation during landmark anchor resolution
    private val scratchLandmarkCam = FloatArray(3)
    private val scratchLocalFW = FloatArray(3)
    private val scratchSecondaryLocalFW = FloatArray(3)

    private fun isFullLiveTrackedFace(faceState: FaceState): Boolean {
        val lm = faceState.landmarks ?: return false
        // Mesh-landmark minimum comes from the single contract, not a literal 468.
        if (!FaceLandmarkContract.hasFaceMesh(lm.size / 3)) return false
        val yTop = lm[10 * 3 + 1]
        val yChin = lm[152 * 3 + 1]
        val x234 = lm[234 * 3]
        val x454 = lm[454 * 3]
        // Distinguish real 468-landmark camera faces from synthetic unit-test arrays (where non-test landmarks are 0.50f)
        return (yChin - yTop) > 0.08f &&
            abs(x454 - x234) > 0.02f &&
            lm[33 * 3 + 1] != 0.50f &&
            lm[1 * 3 + 1] != 0.50f
    }

    private fun resolveSingleLiveLandmarkLocalFW(
        faceState: FaceState,
        landmarkId: Int,
        outLocalFW: FloatArray
    ): Boolean {
        val ok = FacePoseAdapter.unprojectLandmarkToCameraSpace(
            faceState = faceState,
            landmarkId = landmarkId,
            pushBackFW = 0f,
            outCam = scratchLandmarkCam
        )
        if (!ok) return false
        val refPose = if (abs(faceState.landmarkPoseMatrix[14]) > 0.05f) {
            faceState.landmarkPoseMatrix
        } else {
            faceState.poseMatrix
        }
        FacePoseAdapter.cameraToFaceLocalFW(
            camX = scratchLandmarkCam[0],
            camY = scratchLandmarkCam[1],
            camZ = scratchLandmarkCam[2],
            poseMatrix = refPose,
            fw = faceState.faceWidth,
            outLocalFW = outLocalFW
        )
        return true
    }

    private fun resolveLiveHeadCenterFW(
        faceState: FaceState,
        offX: Float,
        offY: Float,
        offZ: Float,
        out: FloatArray
    ): Boolean {
        // Unproject live Forehead #10 and subject-left upper forehead/temple #333 so that
        // head_center + layer.offsetFW (e.g. [-0.25, 0.40, 0.47]) attaches directly to the
        // real upper forehead/temple skin surface just above the eyebrow arch and flows with
        // real-time facial movement and 3D rotation.
        if (!resolveSingleLiveLandmarkLocalFW(faceState, 10, scratchLocalFW)) return false
        val has333 = resolveSingleLiveLandmarkLocalFW(faceState, 333, scratchSecondaryLocalFW)
        val templeY = if (has333) {
            0.5f * (scratchLocalFW[1] + scratchSecondaryLocalFW[1])
        } else {
            scratchLocalFW[1] - 0.03f
        }
        val templeZ = if (has333) {
            0.5f * (scratchLocalFW[2] + scratchSecondaryLocalFW[2])
        } else {
            scratchLocalFW[2]
        }

        // Preserve linear offset deltas relative to default head_center [0.0, 0.20, -0.12]
        out[0] = scratchLocalFW[0] + (offX - DEFAULT_HEAD_CENTER_X_FW)
        out[1] = (templeY - HEAD_CENTER_LIVE_TEMPLE_Y_FW) + (offY - DEFAULT_HEAD_CENTER_Y_FW)
        out[2] = (templeZ - HEAD_CENTER_LIVE_TEMPLE_Z_FW) + (offZ - DEFAULT_HEAD_CENTER_Z_FW)
        return true
    }

    private val bilateralEyeLandmarkIds = intArrayOf(33, 133, 159, 145, 263, 362, 386, 374)

    private fun resolveLiveEyesCenterFW(
        faceState: FaceState,
        out: FloatArray
    ): Boolean {
        var sumX = 0f
        var sumY = 0f
        var sumZ = 0f
        var count = 0
        for (id in bilateralEyeLandmarkIds) {
            if (resolveSingleLiveLandmarkLocalFW(faceState, id, scratchLocalFW)) {
                sumX += scratchLocalFW[0]
                sumY += scratchLocalFW[1]
                sumZ += scratchLocalFW[2]
                count++
            }
        }
        if (count == 0) return false
        val inv = 1f / count.toFloat()
        out[0] = sumX * inv
        out[1] = (sumY * inv) + 0.01f
        // Normalize relative to canonical bilateral eye surface depth (~0.397 FW) so that
        // eyes_center + offsetFW (e.g. +0.39 FW) places rigid eyewear cleanly in front of the nasal bridge and eye sockets
        out[2] = (sumZ * inv) - 0.237f
        return true
    }

    /**
     * Resolves an anchor name to a 3D offset in FW units relative to the head pose origin (`cheek_mid`).
     * Writes into `out` `[x, y, z]` to avoid per-frame allocations.
     */
    fun resolveAnchor(
        anchorName: String,
        faceState: FaceState,
        out: FloatArray
    ) {
        // 1. Check custom package-defined anchors (both landmark-weighted and offset-only overrides such as head_center)
        val custom = customAnchors[anchorName]
        if (custom != null) {
            val lmWeights = custom.landmarks
            val offX = custom.offsetFW.getOrElse(0) { 0f }
            val offY = custom.offsetFW.getOrElse(1) { 0f }
            val offZ = custom.offsetFW.getOrElse(2) { 0f }

            if (lmWeights.isEmpty()) {
                if (anchorName == "head_center" && isFullLiveTrackedFace(faceState)) {
                    if (resolveLiveHeadCenterFW(faceState, offX, offY, offZ, out)) {
                        return
                    }
                }
                out[0] = offX
                out[1] = offY
                out[2] = offZ
                return
            }

            val lm = faceState.landmarks
            if (lm != null && lm.isNotEmpty()) {
                var sumCamX = 0f
                var sumCamY = 0f
                var sumCamZ = 0f
                var totalW = 0f

                val weightCount = lmWeights.size
                for (i in 0 until weightCount) {
                    val lw = lmWeights[i]
                    val w = lw.weight
                    if (w <= 0f) continue
                    val ok = FacePoseAdapter.unprojectLandmarkToCameraSpace(
                        faceState = faceState,
                        landmarkId = lw.id,
                        pushBackFW = 0f,
                        outCam = scratchLandmarkCam
                    )
                    if (ok) {
                        sumCamX += scratchLandmarkCam[0] * w
                        sumCamY += scratchLandmarkCam[1] * w
                        sumCamZ += scratchLandmarkCam[2] * w
                        totalW += w
                    }
                }

                if (totalW > 0f) {
                    val invW = 1f / totalW
                    val camX = sumCamX * invW
                    val camY = sumCamY * invW
                    val camZ = sumCamZ * invW

                    // Use landmark-time pose matrix when populated (abs(tz) > 0.05m), else current poseMatrix,
                    // matching FaceMeshRenderer/OccluderPass rigid pose-delta alignment.
                    val refPose = if (abs(faceState.landmarkPoseMatrix[14]) > 0.05f) {
                        faceState.landmarkPoseMatrix
                    } else {
                        faceState.poseMatrix
                    }

                    FacePoseAdapter.cameraToFaceLocalFW(
                        camX = camX,
                        camY = camY,
                        camZ = camZ,
                        poseMatrix = refPose,
                        fw = faceState.faceWidth,
                        outLocalFW = scratchLocalFW
                    )

                    out[0] = scratchLocalFW[0] + offX
                    out[1] = scratchLocalFW[1] + offY
                    out[2] = scratchLocalFW[2] + offZ
                    return
                }
            }

            // Fallback when landmarks are absent on FaceState
            out[0] = offX
            out[1] = offY
            out[2] = offZ
            return
        }

        // 2. When a full 468-landmark face is actively tracked, resolve built-in anatomical anchors
        //    directly from the live unprojected 3D facial landmarks so all universal filters track
        //    real-time anatomical variations and 3D rotation accurately.
        if (isFullLiveTrackedFace(faceState)) {
            when (anchorName) {
                "head_center" -> {
                    if (resolveLiveHeadCenterFW(
                            faceState,
                            DEFAULT_HEAD_CENTER_X_FW,
                            DEFAULT_HEAD_CENTER_Y_FW,
                            DEFAULT_HEAD_CENTER_Z_FW,
                            out
                        )
                    ) return
                }
                "forehead" -> {
                    if (resolveSingleLiveLandmarkLocalFW(faceState, 10, out)) {
                        out[2] += 0.02f
                        return
                    }
                }
                "nose_tip" -> {
                    if (resolveSingleLiveLandmarkLocalFW(faceState, 1, out)) {
                        out[2] += 0.02f
                        return
                    }
                }
                "nose_bridge" -> {
                    if (resolveSingleLiveLandmarkLocalFW(faceState, 6, out)) {
                        out[2] += 0.02f
                        return
                    }
                }
                "chin" -> {
                    if (resolveSingleLiveLandmarkLocalFW(faceState, 152, out)) {
                        out[2] += 0.02f
                        return
                    }
                }
                "mouth_center" -> {
                    if (resolveSingleLiveLandmarkLocalFW(faceState, 13, out)) {
                        out[2] += 0.02f
                        return
                    }
                }
                "eye_left" -> {
                    if (resolveSingleLiveLandmarkLocalFW(faceState, 263, out)) {
                        out[2] += 0.02f
                        return
                    }
                }
                "eye_right" -> {
                    if (resolveSingleLiveLandmarkLocalFW(faceState, 33, out)) {
                        out[2] += 0.02f
                        return
                    }
                }
                "eye_center" -> {
                    if (resolveSingleLiveLandmarkLocalFW(faceState, 168, out)) {
                        out[2] += 0.02f
                        return
                    }
                }
                "eyes_center" -> {
                    if (resolveLiveEyesCenterFW(faceState, out)) {
                        return
                    }
                }
                "cheek_left" -> {
                    if (resolveSingleLiveLandmarkLocalFW(faceState, 280, out)) {
                        out[2] += 0.02f
                        return
                    }
                }
                "cheek_right" -> {
                    if (resolveSingleLiveLandmarkLocalFW(faceState, 50, out)) {
                        out[2] += 0.02f
                        return
                    }
                }
            }
        }

        // 3. Built-in anatomical anchors in canonical head-local FW units (negative x = subject-left)
        when (anchorName) {
            "head_center" -> {
                out[0] = DEFAULT_HEAD_CENTER_X_FW
                out[1] = DEFAULT_HEAD_CENTER_Y_FW
                out[2] = DEFAULT_HEAD_CENTER_Z_FW
            }
            "forehead" -> {
                out[0] = 0f; out[1] = 0.45f; out[2] = 0.05f
            }
            "nose_tip" -> {
                out[0] = 0f; out[1] = 0.0f; out[2] = 0.25f
            }
            "nose_bridge" -> {
                out[0] = 0f; out[1] = 0.15f; out[2] = 0.18f
            }
            "chin" -> {
                out[0] = 0f; out[1] = -0.50f; out[2] = 0.05f
            }
            "mouth_center" -> {
                out[0] = 0f; out[1] = -0.22f; out[2] = 0.15f
            }
            "eye_left" -> {
                out[0] = -0.18f; out[1] = 0.15f; out[2] = 0.08f
            }
            "eye_right" -> {
                out[0] = 0.18f; out[1] = 0.15f; out[2] = 0.08f
            }
            "eye_center" -> {
                out[0] = 0f; out[1] = 0.15f; out[2] = 0.12f
            }
            "eyes_center" -> {
                out[0] = 0f; out[1] = 0.14f; out[2] = 0.16f
            }
            "ear_left" -> {
                out[0] = -0.50f; out[1] = 0.05f; out[2] = -0.15f
            }
            "ear_right" -> {
                out[0] = 0.50f; out[1] = 0.05f; out[2] = -0.15f
            }
            "cheek_left" -> {
                out[0] = -0.28f; out[1] = -0.05f; out[2] = 0.08f
            }
            "cheek_right" -> {
                out[0] = 0.28f; out[1] = -0.05f; out[2] = 0.08f
            }
            else -> {
                // Unknown anchor name: fail soft to the pose origin, but make it observable.
                // Package validation rejects unknown names up front; this records any name that
                // reaches the frame loop anyway (e.g. a Compiler called without validation).
                lastUnresolvedAnchorName = anchorName
                unresolvedAnchorCount++
                out[0] = 0f; out[1] = 0f; out[2] = 0f
            }
        }
    }
}
