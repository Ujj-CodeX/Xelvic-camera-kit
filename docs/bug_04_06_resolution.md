# BUG-06 Still Capture Displacement & BUG-04 Tracking Latency — Resolution

- **Date:** 2026-12-18
- **Status:** Headless fixes complete and green. **Device acceptance not claimed.**
- **Base:** `e80173a` plus the preserved BUG-01/02/03/05 and Category 8/9 changes. No floral package,
  tier-policy, filter-library, or Phase 4 work is included.

---

## 1. BUG-06 — Still capture displacement

### 1.1 Trace and verified causes

`MediaPipeFaceGeometryProvider.detectStillImage` → `StillPipeline` → `FaceState` →
`AnchorResolver` / `SceneEvaluator` → `OffscreenRenderer`.

1. **Dropped projection parameters (confirmed).**
   `StillPipeline.buildAuthoritativePhotoFaceState` created the photo `FaceState` without
   `projectionParams`, so it stayed `ProjectionParams.DEFAULT` (FOV 60°, crop 9:16). Every consumer
   that distinguishes `DEFAULT` by reference (`FaceMeshRenderer`, `RegionMaskPass`,
   `FacePoseAdapter.unprojectLandmarkToCameraSpace`, render projections) then ignored the actual
   analysis-crop FOV/aspect. On non-9:16 captures this changed the visible-view FOV and displaced
   / scaled every anchored node; the still `FaceState` no longer matched fresh inference.
2. **Crop/FOV and face-width inconsistency (confirmed).**
   Face width was computed with the **full-output** aspect and a hard-coded 60° FOV while the
   still landmarks are normalized to the **downsampled analysis crop** calibrated by the provider
   with that crop's aspect and FOV. The normalized 2D photo transform also used the output aspect
   as if it were the analysis-crop aspect.
3. **Photo runtime shared live state (confirmed).**
   `StillPipeline` held a persistent `SceneEvaluator` but every evaluation still called
   `effect.anchorResolver`. `AnchorResolver` owns mutable scratch arrays and telemetry, so a still
   evaluated on the photo worker could race live-preview anchor resolution (and mutated preview
   telemetry). The evaluator itself was shared across captures.
4. **Front-camera mirroring (confirmed, CPU fallback).**
   The 3D projection mirrors a front camera once, which in the GL path also mirrors a sprite
   quad's texture content. The CPU still fallback positioned the quad correctly but drew the
   bitmap unmirrored (it only honoured `spriteFlipH`), so front-camera still artwork was not
   WYSIWYG with preview. The 2D landmark transform and the 3D projection were already single-stage
   mirrors and remain so.

Fresh still inference is unchanged and remains authoritative: `detectStillImage` runs on every
capture, and `previewFaceStateToIgnore` is never substituted for photo geometry.

### 1.2 Exact changes

- `StillPipeline.kt`
  - `buildAuthoritativePhotoFaceState` derives the analysis-crop aspect (snapshot image dims) and
    FOV (snapshot `projectionParams`), computes face width with both, builds the normalized
    photo transform from analysis-crop aspect → output aspect, and passes
    `projectionParams`, `landmarkPoseMatrix` and `poseTimestampNs` into `FaceState.create`.
    A `DEFAULT` snapshot is upgraded to carry the actual crop aspect instead of being dropped.
  - Each capture builds a photo-local `SceneEvaluator` with its own
    `AnchorResolver(effect.anchorResolver.customAnchors)`; the photo evaluation and offscreen
    render both use it. `evaluateCompiledEffectForPhoto` does the same when no evaluator is
    supplied. Only immutable compiled anchor definitions are shared.
  - The `renderStillPhoto` synthetic-snapshot fallback now carries the supplied state's
    `projectionParams`.
- `SceneEvaluator.kt` — optional `anchorResolverOverride` constructor parameter; resolution and
  anchor orientation use it when present. `null` preserves every existing call site.
- `OffscreenRenderer.kt` — CPU sprite fallback applies the single front-camera horizontal content
  mirror (`node.spriteFlipH XOR isFrontCamera`) on both the Canvas and raster-blend fallback paths.

---

## 2. BUG-04 — Tracking latency correction

### 2.1 Verified causes

1. **Cumulative filtering on duplicate timestamps (confirmed).**
   When `FaceState.timestampNs` did not advance, `SceneEvaluator` used a fabricated 1/60 s step.
   The same face sample evaluated more than once per display frame therefore applied the damping
   filter repeatedly, and a backward clock was also treated as forward progress. With predicted
   states the clock advances per render, but the non-predicted/capture-time and repeated-evaluation
   paths did not respect elapsed time.
2. **Adaptive speed was the filter's own output error (confirmed).**
   The time constant was driven by `|target − damped| / dt`. This is the feedback pattern the
   repository's `OneEuroFilter` explicitly removed: the error includes the filter's own lag and
   rises on alternating landmark jitter, so the damping opened during stationary jitter and did
   not open reliably on real motion. The fast thresholds (0.8 m/s / 180 deg/s) also left ordinary
   head motion inside the heavily damped regime, so the attachment accumulated lag on top of the
   pose filter.
3. **Eyewear/occluder anchor mismatch (confirmed, package-local).**
   `approved_rectangular_eyewear` moved the model to `rigid_eyes_center` but left the ellipsoid
   `head_depth` occluder on `eyes_center`. On blinks/expression the occluder and eyewear could
   separate vertically.

### 2.2 Exact changes

- `SceneEvaluator.kt`
  - Damping advances only by real elapsed time. No clock (`timestamp ≤ 0`) snaps (unchanged
    fallback); a duplicate timestamp **holds** the current damped pose without another filter
    step; a backward timestamp snaps as a clock discontinuity. Single steps are capped at 250 ms.
  - Adaptive speed now comes from the **target pose's own motion**: successive target translation
    deltas and target quaternion deltas, each passed through a signed-vector EMA. Alternating
    stationary jitter cancels in the signed EMA (full damping preserved); sustained motion
    survives and relaxes the time constant. Rotation damping itself is unchanged (hemisphere-safe
    normalized interpolation), scale is still exact.
  - The new per-node history is preallocated with the evaluator and cleared on every existing
    snap/reset boundary.
- `RigidAttachment.kt`
  - Documented the target-motion adaptation and added
    `TARGET_VELOCITY_SMOOTHING_MS = 60 ms`.
  - Recalibrated the fast thresholds for real face motion: `FAST_LINEAR_SPEED_MPS` 0.8 → **0.25**
    and `FAST_ANGULAR_SPEED_DEG_PER_SEC` 180 → **90**. Damping values in the package are unchanged
    (45/45 ms, 8 ms floor).
- `approved_rectangular_eyewear/manifest.json` — `head_depth` anchor `eyes_center` →
  `rigid_eyes_center`. No engine-wide occlusion change; `face_depth` remains the anchor-free
  face-mesh occluder.

---

## 3. Regression tests added

- `Category9Bug04TrackingLatencyUnitTest` (6): duplicate timestamp does not advance the filter;
  backward timestamp snaps; stationary ±6 mm jitter stays damped while a 0.36 m/s ramp tracks with
  <2 mm steady lag; 30 Hz vs 60 Hz convergence; reacquisition after a duplicate-timestamp hold
  snaps; eyewear model and head occluder share `rigid_eyes_center` and move identically on a blink.
- `Category9Bug06StillCaptureParityUnitTest` (6): 4:3 photo keeps the snapshot FOV/aspect and the
  analysis-crop face width; off-centre face 2D landmark transform and 3D projection agree and land
  on the mirrored side; ±40° yaw still values match `SignalPipeline` (face width, crop/FOV, pose)
  and the rigid anchor projects on-screen; front/rear mirror is single-stage for the transform and
  base photo; CPU sprite content mirrors once for the front camera; photo evaluation does not
  mutate the live preview anchor resolver's telemetry.

## 4. Verification

| Check | Result |
|---|---|
| Focused BUG-04/BUG-06 + existing rigid-attachment/still suites | **31/31 pass** (6 + 6 + 10 + 9) |
| Full `:app:testDebugUnitTest` | **756 tests, 90 classes, 0 failures, 0 errors, 0 skipped** |
| `:app:assembleDebug` | **BUILD SUCCESSFUL** |
| Package validation (`tools/validate_package.py`, all manifest packages) | **19/19 valid** |
| `python -I tools/check_hardcoding.py` | **PASSED** |

These are JVM/Robolectric results only; no hardware capture was run and no device visual or
performance claim is made.

## 5. Outstanding device gates

1. **Still parity on hardware:** 4:3/1:1/non-9:16 captures, off-centre faces and ±40° yaw with the
   real still detector + camera intrinsics; verify eyewear/face-mesh placement and face width match
   live preview and are not displaced.
2. **Front-camera mirroring on hardware:** verify the photo (GL and CPU fallback) is a single
   horizontal mirror of the preview, including asymmetric sprite/text artwork.
3. **Photo/live runtime isolation under load:** run capture while preview is rendering and confirm
   no anchor scratch/telemetry interference (the headless test proves separate resolver instances;
   it cannot prove concurrent scheduling on device).
4. **BUG-04 motion/jitter acceptance:** stationary-jitter metric at rest and during speech/blinks,
   with damping on/off and rigid anchor, plus rapid head turns for visible lag, at 30/60/120 Hz
   display and real tracker cadence. Confirm timestamp behaviour with prediction disabled and with
   duplicate/held samples on device.
5. **Occlusion consistency:** verify the ellipsoid occluder using `rigid_eyes_center` still covers
   the eyewear at frontal/±20°/±40° yaw and pitch, and that temples pass behind the ears
   (`0.39 FW` package calibration is unchanged).
6. **Unchanged prior gates:** BUG-01 lifecycle, BUG-02 performance A/B, BUG-03 eyewear calibration,
   BUG-05 scaled-post hardware verification, and Category 8/9 device gates remain outstanding.