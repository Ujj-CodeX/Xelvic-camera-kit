# BUG-01–BUG-04 — Source-Backed Investigation

- **Date:** 2026-12-16
- **Scope:** the four defects supplied by the owner:
  - BUG-01 (P0) Black screen after app background/foreground
  - BUG-02 (P1) Beauty filter feels heavy on low-end devices
  - BUG-03 (P0) Eyewear central frame and lenses clipped behind face mesh
  - BUG-04 (P1) Eyewear attachment jitter and stability
- **Status:** accepted by the owner as the authoritative defect investigation record (2026-12-16).
  **BUG-01 was fixed on 2026-12-16** (§2.4); **BUG-03 package-level depth calibration was applied on
  2026-12-17** (§4.5); **BUG-02 was implemented as P4.1 on 2026-12-17** (§3.5); **BUG-04 was
  implemented on 2026-12-18** (§5.6). Device acceptance for all four remains pending. No device is
  attached; nothing below is a device-confirmed visual result.
- **Method:** direct source read, manifest/GLB geometry inspection, and comparison with the existing lifecycle/occlusion/attachment test contracts. Where a conclusion needs hardware, it is labelled **hypothesis / needs device capture**, not fact.

---

## 1. Verdict at a glance

| Bug | Current evidence | Confidence | Most likely root cause | Proposed first fix |
|---|---|---|---|---|
| **BUG-01** | Two real lifecycle holes: an unbound GL owner is treated as "current thread", and a surface destroy without `ON_STOP` is not detected as context loss | **Confirmed code defects; manifestation condition needs a device repro** | Stale/incorrect GL-thread ownership or stale handles after surface recreation | Add an exact "is *this* the bound GL thread" predicate; make `onSurfaceDestroyed` force context-loss recovery on the next create |
| **BUG-02** | The half/quarter-res beauty targets are **leased and never used**; the live post pass always renders at full viewport; tier `passScaleOverrides` are not applied to canonical post nodes | **Confirmed code defects** | Intended half/quarter-res beauty path is inert; low-end Tier B still runs full-res bilateral | Render the beauty pass into the leased target (or remove the dead lease), and plumb `effectiveScale` into `PostRenderer.renderPass` |
| **BUG-03** | Occlusion state is correct; the approved eyewear sits at `z = 0.14 FW` while the working reference package uses `0.39 FW`, and the face-mesh occluder has no central-face exclusion | **Content-calibration defect confirmed; visual clipping needs device capture** | Eyewear too close to the face for the monolithic face-mesh depth occluder | Move the approved model forward / calibrate `pushBackFW`; if insufficient, add a central-face exclusion or a nose-bridge-only occluder |
| **BUG-04** | `eyes_center` is an average that includes the four eyelid landmarks; the region-rigidity gate is off by default; the runtime package declares no per-frame pose smoothing | **Confirmed anchor/feature facts; dominant jitter source needs capture** | Eyelid-driven anchor + full-gain pose rotation + no rigid-attachment smoothing | Add a rigid eyewear anchor (iris corners/centres) and an opt-in pose-smoothing path; author/test a spring or damped attachment |

**Priority order for fixes:** BUG-01 → BUG-03 → BUG-02 → BUG-04. BUG-01 and BUG-03 are P0; BUG-02 and BUG-04 are P1.

---

## 2. BUG-01 — Black screen after background/foreground (P0)

### 2.1 Finding A — an unbound `GlResourceOwner` is treated as "the GL thread"

**Evidence.**

- `GlResourceOwner.isBoundGlThread()` returns `true` when no GL thread has been bound yet
  (`GlResourceOwner.kt:69-72`: `bound == -1L || current == bound`).
- `XelvicGlSurfaceView.onStop()` uses that predicate to decide whether to run the GL release
  **on the calling thread** (`XelvicGlSurfaceView.kt:713-730`), and `release()` uses it again
  (`:1292`).
- If the app is backgrounded before the GL thread has ever bound, the main thread satisfies
  `isBoundGlThread()`, so the release task runs on main.
- `BaseCompositionSurface.releaseGlResourcesOnGlThread()` calls
  `renderGraph.resourceOwner.bindGlThread()` (`CompositionSurface.kt:303-305`).
  `bindGlThread` is sticky (`GlResourceOwner.kt:55-62`), so the main thread becomes the bound
  GL thread.
- The real GL thread's later `bindGlThread()` returns `false`. `ensureGlResourcesOnGlThread()`
  ignores that return and continues (`CompositionSurface.kt:261-292`).
- `drainPendingDeletions()` checks `isOnGlThread()` and throws when the caller is not the bound
  thread (`GlResourceOwner.kt:197-200`). On the next render, the GL thread is not the bound
  thread, so this check can fail and the frame never completes → black screen.

**Why it matches the symptom.** The failure is timing-dependent: it needs the app to background
before the first GL bind (or before the first rendered frame). That is exactly an occasional
"background/foreground → black screen" report, not a deterministic every-time failure.

**Fix direction.**
- Add a non-mutating exact predicate, e.g.
  `fun isCurrentThreadTheBoundGlThread(): Boolean = glThreadId != -1L && Thread.currentThread().id == glThreadId`.
- Use it at `onStop`/`release` decision points. When unbound, **always** queue; never bind from
  the lifecycle thread.
- Add a test that starts with `GlResourceOwner()` unbound, calls the lifecycle release path on a
  fake main thread, and asserts the fake GL thread can still bind and drain.

### 2.2 Finding B — surface destroy without `ON_STOP` is not treated as context loss

**Evidence.**

- `BaseCompositionSurface.onSurfaceDestroyed()` sets only `isSurfaceReady=false`,
  `areGlResourcesAllocated=false`, `allocatedContextGeneration=-1`
  (`CompositionSurface.kt:338-342`). It does **not** invalidate `renderGraph`'s handles or
  advance `resourceOwner.contextGeneration`.
- On the next `onSurfaceCreated`, `ensureGlResourcesOnGlThread()` computes
  `isActualContextLoss = !renderGraph.areGlResourcesAllocated ||
  renderGraph.allocatedContextGeneration != currentGen` (`CompositionSurface.kt:272-280`).
  If `renderGraph.areGlResourcesAllocated` is still `true` (no `ON_STOP` release happened),
  this is `false`, so the code calls only `onReleaseSurfaceGlResources()` and **not**
  `renderGraph.onContextRecreated(...)`.
- The render graph then keeps handles from the destroyed context. The first draw uses stale
  names → no output / black frame.

**Why it matches the symptom.** A configuration change, multi-window transition, or a
surface recreation that is not preceded by `ON_STOP` takes this path. The existing
`CompositionLifecycleStep7UnitTest` step 5 covers `onSurfaceDestroyed` → `onSurfaceCreated`
only after an earlier `onStop()`, so the `renderGraph` flag is already false and the hole is
not exercised.

**Fix direction.**
- On `onSurfaceDestroyed`, mark the render graph's handles as belonging to a lost context
  **without issuing GL deletes** (the context is gone): e.g. a
  `renderGraph.discardGlReferences()` that clears handles/`areGlResourcesAllocated` and advances
  the generation, or make `ensureGlResourcesOnGlThread` treat `!areGlResourcesAllocated` as
  context loss on the surface flag.
- Keep `onContextRecreated` idempotent (it already is) so the next `onSurfaceCreated` restores once.
- Add a lifecycle test: create → destroy surface → create surface **without** `onStop`, assert
  `contextLossRecoveryCount` increments and `glCreateCount` increments once.

### 2.3 What is not yet proven

- Which of A or B produced the reported P0 on the owner's device. A device repro should
  background the app **before the first frame** (tests A) and recreate the surface without
  `ON_STOP` (tests B).
- The `GL_RELEASE_WAIT_MS` timeout path can also leave cleanup queued (`XelvicGlSurfaceView.kt:725-729`);
  it is bounded and fails closed, but the resulting state should be captured in the same repro.

### 2.4 Implementation update (2026-12-16)

**Finding A is fixed.**
- `GlResourceOwner.isCurrentThreadTheBoundGlThread()` is the new exact predicate: unbound is
  `false`. `isBoundGlThread()` keeps its headless-compatible unbound-`true` behaviour and its KDoc
  now says lifecycle callers must use the exact predicate.
- `XelvicGlSurfaceView.onStop()` and `release()` use the exact predicate. An unbound lifecycle
  thread queues the GL task instead of binding itself.
- `RtPool.deleteTargetGlResources()` uses the exact predicate too, so an unbound non-GL thread no
  longer drains a queue it cannot execute.

**Finding B is now context-safe.**
- Correction to the investigation: the production `XelvicGlSurfaceView.onSurfaceCreated` already
  checks `renderGraph.areGlResourcesAllocated` and calls `onContextLostAndRecreated()` directly
  when it is true (`XelvicGlSurfaceView.kt:826-830`). That path was therefore not necessarily
  broken on device. The hole was in `BaseCompositionSurface.onSurfaceDestroyed()` and any direct
  `onSurfaceCreated()` caller: they could leave `renderGraph` claiming valid handles.
- `RenderGraph.markSurfaceLost()` now discards pooled references and loaded models, resets TAA/OIT
  logical state, and clears `areGlResourcesAllocated`/`allocatedContextGeneration` **without any
  GL call**. `BaseCompositionSurface.onSurfaceDestroyed()` calls it, so the next create restores
  once through `onContextRecreated`.

**Regression tests:** `Category9Phase3Bug01LifecycleUnitTest` (4 tests): exact-vs-compat predicate,
foreign-thread stickiness, `onStop` on an unbound lifecycle thread, and surface
destroy→recreate with one generation advance and one restore. All 709 JVM tests pass; see the
phase-3 delivery record.

---

## 3. BUG-02 — Beauty filter feels heavy on low-end devices (P1)

### 3.1 Finding A — the half/quarter-res targets are leased but never used

**Evidence.**

- `PostRenderer.renderPass()` resets `lastUsedHalfResTarget` / `lastUsedQuarterResTarget`
  (`PostRenderer.kt:1551-1552`).
- For `skinSoften`/`bilateral` it acquires a half-res `RtPool` temp
  (`PostRenderer.kt:1603-1614`). For `softFocus` it acquires a quarter-res temp
  (`:1617-1626`).
- The variables `halfRt` / `quarterRt` are only used to set the telemetry booleans
  (`:1613`, `:1625`). A repository-wide grep finds no other reference.
- The actual live draw always sets `glViewport(0, 0, viewportWidth, viewportHeight)` and draws
  into the full-resolution ping-pong FBO (`PostRenderer.kt:1689-1714`). No FBO/viewport/texture
  binding for `halfRt` exists.
- Therefore `lastUsedHalfResTarget` reports "true" while the effect runs full-resolution. The
  A1.6 memory model also budgets the half/quarter temp that is allocated but never sampled.

**Impact.** The intended low-cost beauty path is inert. `no_makeup_beauty` runs `bilateral`
(radius 3.0 at tier A, 2.0 at tier B) and `softFocus` (radius 4.0) at full `viewportWidth ×
viewportHeight` (`no_makeup_beauty/manifest.json:188-205`). On a low-end device starting at
Tier B, the bilateral pass remains full-resolution; Tier C only removes it by disabling the node.

### 3.2 Finding B — canonical post nodes ignore tier `passScaleOverrides`

**Evidence.**

- `PassGraph.resolveEffectiveScale()` resolves a per-pass scale from the tier
  (`PassGraph.kt:248-253`).
- The canonical `post` path calls `post.renderPass(...)` with viewport dimensions only; it
  passes no `effectiveScale` (`RenderGraph.kt:1864-1876`; the per-camera path at `:1379` is the
  same).
- `PostRenderer.renderPass()` has no scale parameter (`PostRenderer.kt:1531-1548`).
  `effectiveScale` is passed only to the custom-pass path (`RenderGraph.kt:1451-1457`).
- Result: a tier `passScaleOverrides` entry for a canonical post node is silently ignored. The
  only working tier lever for beauty is `hideNodes`/`disabledPasses` (Tier C), i.e. removing the
  effect, not lowering its resolution.

**Impact.** A low-end tier cannot make the beauty pass cheaper while keeping it. Combined with
3.1, the advertised half-res/quarter-res behavior does not exist at all.

### 3.3 What is not a cause

- The governor's low-end classification is not the defect: low-end starts at Tier B
  (`PerformanceGovernor.kt` capability plane), and Tier B does apply parameter overrides.
- The package's Tier B radius reduction is real; it is simply not enough because resolution is
  still full.
- `isPreviewQualityReduced` (Step 5) is still HUD-only (`PerformanceGovernor.kt:604-606`,
  `:1369-1376`) and cannot be the mitigation.

### 3.4 Fix direction

1. Make the leased half/quarter target real: render the effect into it, then composite/upsample
   back to the scene target (or sample it in the final composite). If that is too large a change
   for a first pass, **remove the dead lease** so memory/telemetry are honest, and record BUG-02
   as unresolved rather than falsely mitigated.
2. Plumb `effectiveScale` into `PostRenderer.renderPass()` and use it for the canonical post
   nodes. Then a tier can declare a lower scale for `bilateral`/`softFocus` without disabling
   them.
3. Add a JVM test with a fake `RtPool`/target: assert that a `skinSoften` pass binds the
   half-res target and uses half-size viewport; assert a tier override changes the bound size.
4. Device-check on the entry-level class: frame p95 and GPU time with bilateral on at full vs
   half res.

### 3.5 Implementation update (2026-12-17) — P4.1 delivered

- **Canonical scale:** `TierPolicy.resolvePostScale` resolves a post node's scale by node id,
  `post:<id>`, then effect name; `RenderGraph` passes the per-node scale array into both canonical
  post call sites.
- **Actual path:** eligible beauty effects acquire a real `RtPool` temp at the selected scale,
  render the effect into its FBO/viewport, then composite back to the full-resolution destination.
  `lastPostPassPlans` records `appliedScale`, output dimensions and `usedScaledTarget`; the
  lease-only assertions were replaced.
- **Mask/details:** the composite shader samples the untouched full-res base, the scaled effect
  result and the full-res skin mask; pixels outside the mask remain full-resolution. The scaled pass
  samples the full-res source at the full-res texel step, preserving the source-space radius.
- **Safety:** RGBA16F/RGBA8 follows the ping-pong format; targets are `RtPool`/`GlResourceOwner`
  owned; no RTCP changes; fallback (`noRtPool`, invalid target, no direct input, no ping-pong,
  composite failure) runs the existing full-res path exactly once.
- **Tier calibration:** Tier B/C scale overrides added to the four shipped beauty packages; Tier A
  remains full-res. No new `QualityPlan` field or epoch source.
- **Evidence:** 713/0 JVM tests, 16/16 packages, 16/16 tool tests, debug build and hardcoding check.
  Device A/B (frame-level `gpuFrameMs`/p95 with RenderDoc) remains outstanding.

---

## 4. BUG-03 — Eyewear central frame and lenses clipped behind face mesh (P0)

### 4.1 The occlusion path itself is state-correct

- The occluder pass captures and restores GL state, uses `GL_LEQUAL`, depth write on, colour mask
  off (`OccluderPass.kt:331-395`).
- The face-mesh occluder draws all 468 vertices depth-only with a radial pushback
  (`OccluderPass.kt:443-480`; pushback formula `FaceMeshRenderer.kt:48-52`).
- The eyewear model is opaque with `depthTest: true`, `depthWrite: true`
  (`approved_rectangular_eyewear/manifest.json:70-82`). It is drawn in `OPAQUE_NODES` after the
  occluder pass (`RenderGraph.kt:1190-1281`). This ordering is correct.

So BUG-03 is **not** a depth-state or pass-order defect.

### 4.2 The likely content cause: the approved model is too close to the face

**Measured geometry (GLB `POSITION` accessors, local model units):**

| Part | Local Z range |
|---|---|
| rims | `0.004 .. 0.040` |
| lenses | `0.008 .. 0.046` |
| bridge | `0.025 .. 0.040` |
| nose pads | `-0.021 .. -0.005` |
| temples | `-0.606 .. 0.017` |

The approved node places the model at `eyes_center` with `transform.position.z = 0.14`
(`approved_rectangular_eyewear/manifest.json:132-145`). After that translation:

- nose pads sit at `0.119 .. 0.135 FW`;
- bridge/lenses sit at `0.165 .. 0.186 FW`.

The face-mesh occluder pushes the face back only `0.012 FW`
(`approved_rectangular_eyewear/manifest.json:106-110`). The nose/eye surface can be in front of
the central frame at those depths, so the model loses the `GL_LEQUAL` test over the bridge and
nose-pad region. The temples, which extend to `-0.466 FW` after translation, are intentionally
behind the head and should clip — that part is correct.

**Calibration reference.** The legacy `furry_glasses_filter` uses `eyes_center` with
`offsetFW.z = 0.39` (`furry_glasses_filter/manifest.json:163-166`) and the same `0.012`
face-mesh pushback (`:182-188`). That is consistent with the anchor's own comment that
`eyes_center + offsetFW` needs roughly `+0.39 FW` to place rigid eyewear in front of the nasal
bridge and eye sockets (`AnchorResolver.kt:331-333`). The approved package's `0.14` is a large
outlier.

### 4.3 Why the engine cannot compensate automatically

- The face-mesh occluder is monolithic: it has no region parameter and cannot exclude the
  central nose/eye area while keeping the temples/crown occluded. Increasing `pushBackFW`
  uniformly would weaken the temple/crown occlusion that Phase 3 validated.
- Package `pushBackFW` is a single scalar (`Compiler.kt:412`, `:780`); there is no per-region
  pushback or occluder mask.
- Phase 3's acceptance is explicitly about temples/crown at ±40° yaw and **device capture is
  outstanding** (`phase3_occlusion_completeness.md`); it does not cover a central-frame
  exception.

### 4.4 Fix direction (in order)

1. **Content first, lowest risk:** move `approved_rectangular_eyewear` forward (calibrate toward
   `~0.39 FW`, or whatever device capture shows) and/or raise this package's `pushBackFW`
   slightly. Verify the nose pads/bridge clear the face at frontal and ±40° yaw.
2. If content calibration cannot clear the central frame without letting the temples float,
   add a **central-face exclusion** to the face-mesh occluder (a region mask or a nose-bridge
   occluder only) — a render-contract change that needs its own approval.
3. Add a deterministic geometry check: project the eyewear's front-most central vertices and the
   face-mesh occluder against the same MVP, and assert a positive depth margin in JVM tests.
4. Device capture at frontal, ±20°, ±40° yaw and 0°, ±15° pitch with the approved package.

### 4.5 Implementation update (2026-12-17) — package calibration only

**Change:** `approved_rectangular_eyewear/manifest.json` — `eyewear_model.transform.position[2]`
moved from **0.14** to **0.39 FW**. Nothing else changed: the GLB, material, scale, temple
geometry, face-mesh occluder (`pushBackFW` still 0.012), head ellipsoid and package metadata are
untouched.

**Why 0.39 is the initial candidate.**

| Measurement | Existing 0.14 | New 0.39 | Working reference (`furry_glasses_filter`) |
|---|---:|---:|---:|
| Front lens local Z max | 0.046 | 0.046 | `frontSurfaceLocalZFW` 0.09 |
| Front lens after offset | 0.186 FW | **0.436 FW** | 0.48 FW (0.09 + 0.39) |
| Bridge after offset | 0.180 FW | **0.430 FW** | — |
| Nose pads after offset | 0.119–0.135 FW | **0.369–0.385 FW** | — |
| Rear temple tip after offset | −0.466 FW | **−0.216 FW** | different geometry |
| Face-mesh pushBack | 0.012 FW | **0.012 FW** | 0.012 FW |

The approved GLB's front surfaces were at 0.186 FW or less, inside the region where the face-mesh
occluder can win the `GL_LEQUAL` depth test. At 0.39 the front frame/lenses sit at ~0.43 FW, within
0.044 FW of the working reference's 0.48 FW front plane, while the rear temples still extend to
−0.216 FW for head/temple occlusion.

**Validation executed.**
- `python -I tools/validate_package.py app/src/main/assets/filters/approved_rectangular_eyewear`
  → passed; 2 assets, 389,605-byte package, within the current content-budget contract.
- All 16 manifest-bearing bundled packages validate.
- `Category9Phase2VerificationUnitTest` (compiles every bundled package to the same render contract)
  and the full 709-test suite pass; `:app:assembleDebug` succeeds.

**Remaining device calibration (not claimed).**
- Frontal, ±20°, ±40° yaw and 0°, ±15° pitch capture: confirm the central bridge/lenses clear the
  face mesh and that the temples still pass behind the ears at 0.39.
- Check nose-pad float: the nose pads now sit at ~0.37–0.385 FW. If they visibly float, the correct
  device-calibrated value may be below 0.39; it must not be raised back toward 0.14.
- If device capture still shows central clipping at 0.39, package calibration is insufficient and
  the next step is a central-face exclusion/nose-bridge-only occluder (a separate approved change),
  not a global anchor or occluder-algorithm change.

---

## 5. BUG-04 — Eyewear attachment jitter and stability (P1)

### 5.1 Finding A — `eyes_center` averages eyelid landmarks

**Evidence.**

- `AnchorResolver.resolveLiveEyesCenterFW()` averages eight landmark IDs:
  `33, 133, 159, 145, 263, 362, 386, 374` (`AnchorResolver.kt:315-334`).
- `159/145` and `386/374` are upper/lower eyelid points. Blinks and eye expressions move
  them; the average moves by roughly one eighth of the eyelid displacement. The anchor is
  therefore not a rigid head/eye-line point.
- The approved eyewear attaches to `eyes_center` with `rotationFollow: "full"`
  (`approved_rectangular_eyewear/manifest.json:132-145`), so that motion is applied directly
  to the model each frame.
- No per-frame pose smoothing exists for the node: `SceneEvaluator` applies the pose matrix
  directly for `full` (`SceneEvaluator.kt:193-197`); the package's `lifecycle` block only has
  face-lost/reacquire smoothing (`approved_rectangular_eyewear/manifest.json:152-180`), not
  stationary jitter dampening.

**This is a confirmed anchor sensitivity.** Whether it is the dominant visible jitter source
needs a capture; it is a strong candidate because the eyewear is rigid and the eyelid signal is
not.

### 5.2 Finding B — the region-rigidity gate is off by default

- `SignalPipeline.isRegionRigidityEnabled` defaults to `false` (`SignalPipeline.kt:53-66`).
- `FaceRegionRigidity` exists specifically to distinguish rigid face-rim/nose motion from
  non-rigid expression motion (`FaceRegionRigidity.kt:60-100`, `:500-505`).
- With the gate off, eye-region expression motion is not suppressed before it reaches the
  anchor.

Enabling it globally is a policy change and could alter other behaviors; it should be evaluated
for the eyewear path, not switched on blindly.

### 5.3 Finding C — declared smoothing is not implemented in the runtime package

- The legacy `furry_glasses_filter` declares
  `attachment.poseSmoothing: "translation_plus_quaternion_slerp"` and
  `attachment.boundedPrediction: true` (`furry_glasses_filter/manifest.json:131-136`).
- A repository-wide grep finds **no engine reference** to `poseSmoothing`, `boundedPrediction`,
  or `RIGID_HEAD_POSE` outside that manifest. (The generic word `attachment` appears only in
  unrelated Phase 2 attachment-point comments.) The package file itself is marked
  `RND_AUTHORING_PACKAGE_NOT_IMPORTABLE_BY_CURRENT_RUNTIME`, so the fields are not a live
  contract.
- The importable `approved_rectangular_eyewear` package has no equivalent attachment smoothing.

**Conclusion:** there is no implemented rigid-eyewear smoothing path. The package description's
"gentle lifecycle smoothing" only covers face lost/reacquire, not per-frame jitter.

### 5.4 Prediction interaction

- `LatencyCompensator` predicts x/y and rotation at full gain, with reduced depth gain
  (`LatencyCompensator.kt:580-620`). Deadzones and a velocity blend reduce stationary noise
  (`:87-89`, `:395-477`), but they do not guarantee zero jitter when landmark noise exceeds the
  deadzone.
- `AnchorResolver` resolves the eye centre from landmark-time data and then applies the predicted
  pose; any mismatch between the two is visible on a rigid prop. This is a secondary candidate,
  not a proven cause.

### 5.5 Fix direction (in order)

1. Add a **rigid eyewear anchor**: midpoint of the iris/eye-corner points (`eyeball_left/right`
   already use `#473`/`#468`; `phase2_attachment_point_parity.md`), or a weighted
   corner/nose-bridge anchor that excludes eyelids. Keep `eyes_center` unchanged for
   compatibility.
2. Add an opt-in **damped rigid attachment** for model nodes (translation + quaternion slerp
   with a settable time constant), or make the existing spring behavior usable for translation.
   Do not apply it globally; only when the package requests it.
3. Evaluate enabling `RegionRigidity` for the eyewear path (feature flag / package capability),
   not globally by default.
4. Add a deterministic blink/expression test: move only eyelid landmarks, hold corners/iris
   fixed, and assert the proposed rigid anchor moves below a stated threshold while the current
   `eyes_center` moves above it.
5. Device capture at rest and during speech/blinks; compare HUD stationary-jitter metrics before
   and after.

### 5.6 Implementation update (2026-12-18) — BUG-04 delivered

**Change set.**
- **Rigid anchor** — `AnchorResolver.BUILT_IN_ANCHOR_NAMES` gains `rigid_eyes_center`: the midpoint
  of the four eye corners (`#33`, `#133`, `#263`, `#362`) only, excluding the eyelid landmarks
  (`#159/#145/#386/#374`). Y/Z normalisation matches `eyes_center` (`+0.01`, `-0.237` FW), so a
  package that swaps anchors keeps its calibrated `z` offset. `eyes_center` is unchanged.
- **Opt-in adaptive damping** — new `engine/scene/RigidAttachment.kt` and a root-`model`/`sprite`
  node `attachment` block (`mode: "rigidHeadPose"`, `positionDampingMs`, `rotationDampingMs`,
  `minDampingMs`, `adaptive`). `SceneEvaluator` applies a frame-rate-independent exponential filter
  to world translation and rotation using the face timestamp delta; scale is never damped. The
  time constant relaxes from the configured damping toward `minDampingMs` with target speed, so
  stationary jitter is suppressed and rapid motion tracks with bounded lag.
- **Snap boundaries** — damping state resets on first visibility, after face loss (node hidden),
  on a new `acquisitionTimeNs`, on a face-slot change, on a different effect, on explicit
  `resetAttachmentDamping()`, and on resume. A reacquired face therefore snaps to the true pose
  instead of animating from a stale one.
- **Parity** — still capture (`StillPipeline`, `XelvicGlSurfaceView` snapshot) resets damping before
  evaluating, so photo capture uses the settled pose and matches preview intent. Nodes without an
  `attachment` block, and all `faceMesh` nodes, are untouched.
- **Compatibility** — `Compiler` and `PackageValidator` fail closed on malformed/unsupported
  attachment declarations (non-model/sprite, child node, unknown key, out-of-range damping);
  `LegacyAdapters` maps the R&D `attachment` block (`RIGID_HEAD_POSE`, `boundedPrediction`) to
  canonical form; `CapabilityRegistry` advertises `anchor.rigidEyesCenter@1` and
  `pose.rigidAttachmentDamping@1`.
- **Package opt-in** — `approved_rectangular_eyewear` moves its model node to `rigid_eyes_center`
  and declares `attachment` damping (45/45 ms, 8 ms floor, adaptive). No other package changed.

**Tests.** `Category9Bug04RigidAttachmentUnitTest` (10): blink moves `eyes_center` while
`rigid_eyes_center` stays fixed; calibration/static-fallback parity; stationary jitter suppression
and bounded rapid-motion lag; rotation damped with exact scale; 30 Hz vs 60 Hz convergence;
face-loss/reacquisition snap; face-index snap and reset; no-attachment negative control; invalid
declarations rejected; compilation and legacy-adapter mapping.

**Verification:** 740 JVM tests / 0 failures, 22/22 tool tests, `assembleDebug` OK, 19/19 packages
validate, hardcoding check PASSED.

**Pending device acceptance (not claimed).**
- Stationary-jitter metric at rest and during speech/blinks with the rigid anchor and damping on vs
  off, on the reference device class.
- Confirm no visible motion lag during rapid head turns (bounded lag), no scale breathing, and no
  pop on blink/expression changes.
- Face loss/reacquire and pause/resume snap with no visible jump; preview vs still parity.
- No claim is made about which of the two measures (anchor vs damping) dominates until the capture.

---

## 6. Test-coverage gaps that let these regressions live

| Bug | Existing coverage | Gap |
|---|---|---|
| BUG-01 | `LifecyclePauseResumeUnitTest`, `CompositionLifecycleStep7UnitTest` cover the normal `ON_STOP` → `ON_START` → render path | No test for background **before** the first GL bind; no `onSurfaceDestroyed` → `onSurfaceCreated` **without** `onStop` |
| BUG-02 | `Category8R0ContractLockUnitTest` and post-pass tests assert effects execute | No test asserts the half/quarter target is actually bound/used; no test that a tier scale changes a canonical post node |
| BUG-03 | `Phase3OcclusionCompletenessUnitTest` covers occluder state/order and temple/crown intent | No central-frame depth-margin test; no device capture; the approved package is not in the occlusion tests |
| BUG-04 | Attachment/anchor parity tests cover anchor positions; jitter tests cover signal filters | No synthetic blink test on `eyes_center`; no rigid-attachment smoothing test; no package-level jitter gate |

---

## 7. Non-claims

- No device is attached; none of these findings is a device-confirmed visual result.
- BUG-01's exact manifestation condition needs a targeted repro; the two code holes are real
  regardless.
- BUG-02's performance improvement is not measured on hardware; the dead half-res path and the
  missing scale plumbing are confirmed in source.
- BUG-03's clipping is inferred from the model's local Z bounds, the package offset, and the
  occluder pushback; it needs a capture to confirm the exact vertices.
- BUG-04's dominant jitter source needs a capture; the eyelid-anchor sensitivity and missing
  smoothing path are confirmed.
- No Category 8 contract, no Phase 0–3 contract, and no accepted deviation was changed.
