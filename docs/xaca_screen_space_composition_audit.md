# XACA — Screen-Space Composition Architectural Audit

**Date:** 31 December 2026 (IST)  
**Branch:** `XACA`  
**Inspected Revision:** Local worktree on `3d67c13a21ba1c66b39d028f1d17bea682239a6e`  
**Scope:** Read-only source inspection across manifest validation, compilation, `ExecutionPlan` resolution/binding, `RenderGraph`, `CompositionSurface`, camera geometry, `StillPipeline`, `OffscreenRenderer`, and `VideoRecorderPipeline`. No runtime code, filter packages, or tests were modified; no builds or device runs were executed.

---

## 1. Evidence Rules & Classification

Every finding in this audit is derived strictly from the inspected source tree at revision `3d67c13a21ba1c66b39d028f1d17bea682239a6e`. No device FPS, GPU timing, or hardware parity figures are claimed without measured evidence.

- **CONFIRMED DEFECT:** Implementation contradicts an explicit runtime invariant or causes unintended loss/suppression of authored output.
- **CONFIRMED GAP:** Required architectural capability or ownership contract is missing or only partially implemented.
- **CONFIRMED EFFICIENCY GAP:** Measurable unnecessary GPU pass, full-resolution render target allocation, or tracker workload confirmed directly from source control flow.
- **INTENTIONAL LIMITATION:** Deliberately narrow contract documented in source that now restricts general composition.

Identifiers `SS-01` through `SS-14` are audit finding IDs local to this document, not repository `BUG-*` identifiers.

---

## 2. Executive Summary — Answers to the 7 Architectural Questions

| # | Question | Verdict | Summary of Confirmed Evidence |
|---|---|---|---|
| **1** | Can screen-space rendering primitives coexist with arbitrary supported post-processing operations in a single `ExecutionPlan`? | **No (for capture-integrated composition); Partially (for display-only overlay)** | `CaptureScreenRect.validationError` (`CaptureScreenRect.kt:48-87`) rejects any manifest containing `post` nodes, `passes`, `renderGraph`, `behaviors`, or non-`captureScreenRect` nodes. `OffscreenRenderer.renderCpuFallback` (`OffscreenRenderer.kt:1044-1090`) early-returns on `captureScreenRect` before `PostRenderer`. `ExecutionPlanBinder` (`ExecutionPlanBinder.kt:75-83, 484`) does not recognize `sprite.captureScreen@1`. `node.overlay@1` can coexist with `post` in validation/binding, but is hardcoded to Stage 8 (after `POST_NODES`) and excluded from capture in Path B and `OffscreenRenderer`. |
| **2** | Are current restrictions fundamental architectural constraints or unnecessarily restrictive validation/runtime assumptions? | **Predominantly unnecessary validation & runtime assumptions** | The `CaptureScreenRect` manifest-wide lockout, unconditional `requiresPose = true` / `requiredLandmarkCount = 478` in `Compiler.kt`, blanket face-fade zeroing in `BehaviorRunner.kt`, unconditional no-face early return in `StillPipeline.kt`, and `anyFaceTracked` gating of `nonSceneCameras` in `RenderGraph.kt` are all software policy/validation assumptions. Genuine constraints are limited to: Path B single-scene FBO ownership for video/post parity, 2D camera copy when shaders sample `$camera`, ping-pong target when `post` executes, single `glReadPixels` on still Bitmap export, and single-mirror text readability. |
| **3** | How is screen-space content positioned, scaled, mirrored and preserved across orientations, aspect ratios and capture resolutions? | **Split across 3 incompatible coordinate/mirroring models with aspect/orientation clipping** | `node.overlay@1` is viewport-full (`cover`/`contain` + fixed `3%/5%` safe-area percentages), unmirrored, ignores node `transform`, and reads uploaded `texEntry` dimensions instead of intrinsic asset dimensions (`RenderGraph.kt:2932`). `CaptureScreenRect` is strictly center-cover (`sx/sy >= 1`) relative to one canvas `aspect`, unmirrored, with no `contain`/anchor/safe-area modes — rotating to landscape clips >68% of a 9:16 canvas. `render.orthographic@1` mirrors X on front camera (`FacePoseAdapter.kt:587`) and inherits face `poseMatrix`/`fw` from `SceneEvaluator`. Recording switches `$scene` to encoder dimensions while `overlayFbo` stays at display dimensions (`CompositionSurface.kt:1088-1104, 1916`). |
| **4** | Can composition execute independently of face tracking, including no-face preview, photo and video? | **No** | **Tracker:** `Compiler.kt:924-938, 1395, 1446-1449, 1502` forces `requiresPose = true` and `requiredLandmarkCount = 478` on every effect, so `CameraSession.kt:711-720` always runs MediaPipe + dense optical flow. **Preview/Video:** `BehaviorRunner.kt:296-306` zeroes all nodes on `!isVisible`; `CompositionSurface.kt:587-604` patches only hardcoded `isGlobalPost` + `overlay` in single-face Path B; **lens switches permanently suppress all rendering (including global post & screen-space) via `awaitingFreshCameraTracking` until a face appears (`CompositionSurface.kt:474-496, 543`)**; `nonSceneCameras` never run without a face (`RenderGraph.kt:1147`). **Still Photo:** `StillPipeline.kt:483-520` unconditionally aborts to raw photo + `NoFaceRetake` whenever `!hasValidPose`. |
| **5** | Do display-only and capture-integrated composition have clearly separated ownership and rendering semantics? | **Partially at runtime; incomplete and contradictory at manifest & multi-camera levels** | Path B (`SingleSceneCompositionSurface.separatesOverlayTarget = true`) and `OffscreenRenderer` (`renderOverlayNodes = false`) separate display-only `overlay` from `$scene`/Capture. However: `renderGraph.scene.{live,capture,overlay}` is rejected for any value other than `$scene` (`PackageValidator.kt:1638-1654`); `node.overlay@1` cannot opt into capture; `captureScreenRect` cannot execute after `POST_NODES`; Path A (`separatesOverlayTarget = false`) does not separate overlays; named-RT cameras DO render `overlay` into `$rt:*` (`RenderGraph.kt:2260-2295`). |
| **6** | Does the existing pipeline support efficient, generic compositing without unnecessary GPU passes, render targets or CPU readbacks? | **Zero CPU readbacks on live/video, but 3 confirmed GPU/RT/budget inefficiencies** | Live preview and video recording have zero `glReadPixels`/CPU readbacks; still photo performs one final `glReadPixels`. However: (1) `SingleSceneCompositionSurface` unconditionally allocates `cameraCopyFbo` (~8.3 MB @ 1080p) and runs an extra fullscreen copy pass every frame even when no node reads `$camera` (`CompositionSurface.kt:1801-1827`); (2) display-only overlays allocate a separate full-res `overlayFbo` (~8.3 MB) + clear + fullscreen blend pass instead of drawing directly onto FBO 0 (`CompositionSurface.kt:1916-1971, 2013`); (3) `PackageValidator.effectivePassStages` unconditionally budgets post ping-pong + `$mask:regions` on canonical graphs with zero post/mask nodes (`PackageValidator.kt:1982-1991`). |
| **7** | Can existing primitives be reused or is a universal architectural extension genuinely required? | **Reuse GPU primitives; universal manifest/runtime extension is genuinely required** | `SpriteRenderer` + `VS_UNLIT`/`FS_UNLIT` + `PassGraph` + `RenderGraph` + `RtPool` + `ExecutionPlanBinder` already have the GPU drawing, blending, flipbook, particle, and plan-binding machinery. No parallel renderer or new shader family is needed. However, relaxing `CaptureScreenRect` alone cannot provide responsive/anchored layouts, post-`POST_NODES` capture composition, explicit display-vs-capture routing, or face-independent lifecycle across preview, video, and stills. A unified, additive manifest-driven screen-space composition contract is genuinely required. |

---

## 3. Current Pipeline Inventory (Verified End-to-End Flow)

```text
Manifest JSON (xfilter/3 | xfilter/4)
  ├─ PackageValidator.validateManifest()
  │    ├─ XFilter4ContractValidator.validate()        [visualContract, requiredEffects, variants, runtimeControls]
  │    ├─ CaptureScreenRect.validationError()         [manifest-wide lockout if any captureScreenRect present]
  │    ├─ validateRenderGraph()                       [layers, renderTargets, cameras, scene==$scene only]
  │    └─ rtByteBudgetError() -> buildRtBudgetModel() [canonical graph always budgets scene post + $mask:regions]
  ├─ Compiler.compile()                               [forces requiresPose=true, requiredLandmarkCount=478]
  ├─ FilterRepository.refreshCompatibleCatalog()
  │    ├─ ExecutionPlanResolver.resolve()             [deterministic planId, universal-first]
  │    └─ ExecutionPlanBinder.bind()                  [binds node.*/material.*/post.*/pass.*; omits sprite.captureScreen@1]
  └─ Runtime Execution (Path B: SINGLE_SCENE_GL is hardcoded in CameraScreen.kt:330)
       ├─ Live Preview & Video (SingleSceneCompositionSurface)
       │    ├─ Pass 1a: OES camera -> cameraCopyFbo (unconditional 8.3 MB RT + fullscreen draw)
       │    ├─ Pass 1b: cameraCopyTex -> sceneDrawFbo (msaaSceneFbo or $scene)
       │    ├─ Lens-switch gate: awaitingFreshCameraTracking skips ALL RenderGraph passes
       │    ├─ SignalBus -> BehaviorRunner.step() (zeroes ALL nodes if !faceState.isVisible)
       │    ├─ SceneEvaluator.evaluate() (anchors all root nodes to poseMatrix & fw)
       │    ├─ Path B no-face patch: restores only hardcoded isGlobalPost + overlay (single-face only)
       │    ├─ RenderGraph.render(renderOverlayNodes = false)
       │    │    ├─ nonSceneCameras (gated on anyFaceTracked)
       │    │    ├─ Stage 2 CAMERA_PIXEL_PASSES (faceMesh, eyeColor, recolor)
       │    │    ├─ Stage 3-5 CLEAR_DEPTH -> OCCLUDERS -> OPAQUE_NODES
       │    │    ├─ Stage 6 TRANSPARENT_NODES (3D/2D alpha + captureScreenRect sprites, BEFORE POST_NODES)
       │    │    ├─ Stage 7 POST_NODES (PostRenderer ping-pong; odd pass count adds glBlitFramebuffer)
       │    │    └─ Stage 8 OVERLAY_NODES (skipped when renderOverlayNodes=false)
       │    ├─ Display-only Overlay: overlayFbo (8.3 MB RT) -> renderOverlayOnly() -> blend onto FBO 0
       │    ├─ Preview Present: sceneColorTex -> FBO 0 (identity quad)
       │    └─ Video Recording: VideoRecorderPipeline.recordGlSceneFboFrame(sceneFbo) -> glBlitFramebuffer -> MediaCodec
       └─ Still Photo (StillPipeline -> OffscreenRenderer)
            ├─ Reconcile crop/rotation/EXIF -> FILL_CENTER crop -> mirror once for front camera
            ├─ Fresh still inference (detectStillImageFaces)
            ├─ No-face gate: !hasValidPose -> ALWAYS returns raw photo + NoFaceRetake (skips OffscreenRenderer)
            ├─ BehaviorRunner.evaluateForPhoto() (zeroes all nodes if !isVisible)
            └─ OffscreenRenderer.renderToPhoto()
                 ├─ EGL_OFFSCREEN: RenderGraph.render(renderOverlayNodes=false) -> glReadPixels
                 └─ CPU_FALLBACK: early-returns on captureScreenRect (drops post/other nodes); returns early if faces.isEmpty()
```

### Existing Screen-Space Primitives Compared

| Property | `node.overlay@1` (`type: "overlay"`) | `sprite.captureScreen@1` (`captureScreenRect`) | `render.orthographic@1` (`renderGraph.cameras`) |
|---|---|---|---|
| **Canonical Stage** | Stage 8 (`OVERLAY_NODES`, after `POST_NODES`) | Stage 6 (`TRANSPARENT_NODES`, before `POST_NODES`) | Camera pass (scene or prepass `$rt:*`) |
| **Captured in Video?** | **No** (`overlayFbo` is display-only in Path B) | **Yes** (drawn into `$scene`) | Yes if `$scene` or sampled from `$rt:*` |
| **Captured in Still Photo?** | **No** (`renderOverlayNodes = false`) | **Yes** (only if a face is detected!) | Yes if `$scene` (only if a face is detected!) |
| **Coexists with `post`?** | Yes (always after `post`, never captured) | **No** (rejected by `CaptureScreenRect.validationError`) | Yes (per-camera post supported) |
| **Layout Control** | Viewport-full `cover`/`contain` + fixed `3%/5%` safeArea | Normalized `[x,y,w,h]` in single `aspect`, `cover` only | World units (`orthographicSize`), still multiplied by `faceState.poseMatrix` & `fw` |
| **Mirroring (Front Cam)** | Never mirrored (`GL_CCW`) | Never mirrored (`GL_CCW`); explicit transfer swap | **Mirrored X** (`proj[0] = -1/halfWidth`) |
| **Works Without Face?** | Preview only (not after lens flip; not in stills) | Preview/video only (not after lens flip; not in stills) | **No** (`nonSceneCameras` gated on `anyFaceTracked`; `SceneEvaluator` requires pose) |

---

## 4. Findings Ledger

| ID | Classification | Severity | Pipeline Area | Core Issue |
|---|---|---|---|---|
| **SS-01** | Intentional limitation | High | Validation (`CaptureScreenRect`) | Manifest-wide lockout forbids mixing `captureScreenRect` with `post`, anchored nodes, `behaviors`, `passes`, `renderGraph`, or `faces == 0`. |
| **SS-02** | Confirmed defect | High | Offscreen CPU fallback (`OffscreenRenderer`) | `renderCpuFallback` short-circuits when any `captureScreenRect` exists, dropping all `post` and other nodes. |
| **SS-03** | Confirmed gap | High | ExecutionPlan binding (`ExecutionPlanBinder`) | `sprite.captureScreen@1` is unrecognized in `ExecutionPlanBinder.bind` and fails closed if referenced in variant `execution`. |
| **SS-04** | Confirmed gap | High | Stage ordering & Capture ownership (`RenderGraph`, `CompositionSurface`, `OffscreenRenderer`) | No capture-integrated screen-space stage exists after `POST_NODES`; `node.overlay@1` is display-only in Path B/stills, yet captured in named-RT cameras and unseparated in Path A. |
| **SS-05** | Confirmed gap | High | Compilation & Tracking (`Compiler`, `CameraSession`) | `slotMap` pre-seeding + hardcoded `requiredLandmarkCount = 478` forces `requiresPose = true`, full MediaPipe inference, and dense optical flow on every effect. |
| **SS-06** | Confirmed defect | High | Still photo (`StillPipeline`, `OffscreenRenderer`, `BehaviorRunner`) | Still photo capture unconditionally aborts to raw photo + `NoFaceRetake` when `!hasValidPose`, preventing no-face photo composition for global post and screen-space effects. |
| **SS-07** | Confirmed defect | High | Lens-switch & No-face preview/video (`CompositionSurface`, `BehaviorRunner`, `RenderGraph`) | `awaitingFreshCameraTracking` suppresses all rendering (including global post & screen-space) after a lens flip until a face appears; `BehaviorRunner` zeroes all nodes on `!isVisible`; `nonSceneCameras` are gated on `anyFaceTracked`. |
| **SS-08** | Confirmed gap | Medium | Screen-space geometry (`CaptureScreenRect`, `SpriteRenderer`, `FacePoseAdapter`) | `CaptureScreenRect` only supports center-cover (severe clipping on landscape / extreme aspects); `overlay` lacks sub-rect/edge anchoring; `overlay` uses uploaded `texEntry` dimensions instead of intrinsic asset dimensions; `orthographic` mirrors front camera X and inherits face pose. |
| **SS-09** | Confirmed gap | Medium | RenderGraph manifest contract (`PackageValidator`, `RenderResources`) | `renderGraph.scene.{live, capture, overlay}` rejects any target other than `$scene`, preventing manifest-declared display vs. capture routing. |
| **SS-10** | Confirmed gap | Medium | Capture parity (`CompositionSurface`, `VideoRecorderPipeline`, `CameraController`) | Recording switches `$scene` to encoder-aligned dimensions while `overlayFbo` remains at display size and FBO 0 blit stretches `sceneColorTex` without aspect correction if encoder alignment differs from display aspect. |
| **SS-11** | Confirmed efficiency gap | High | Preview/Video GPU passes (`CompositionSurface`) | `SingleSceneCompositionSurface` unconditionally allocates `cameraCopyFbo` (~8.3 MB @ 1080p) and executes an extra fullscreen GPU copy pass every frame even when no node reads `$camera`. |
| **SS-12** | Confirmed efficiency gap | Medium | Display-only overlay GPU/RT cost (`CompositionSurface`, `RtMemoryBudget`) | Display-only overlays allocate a separate full-res `overlayFbo` (~8.3 MB, unaccounted in `RtMemoryBudget`) + full clear + fullscreen blend pass instead of drawing directly onto FBO 0. |
| **SS-13** | Confirmed efficiency gap | Medium | Memory budget & PostRenderer (`PackageValidator`, `PostRenderer`) | `buildRtBudgetModel` unconditionally budgets scene post ping-pong (~8.3 MB) and `$mask:regions` on canonical graphs with zero post/mask nodes; odd-count post chains incur an extra full-screen `glBlitFramebuffer`. |
| **SS-14** | Confirmed efficiency gap | Low | Draw-loop uniform lookup (`SpriteRenderer`) | `SpriteRenderer.render` and `renderOverlay` issue 5–11 string-based `GLES30.glGetUniformLocation` calls per sprite draw every frame. |

---

## 5. Detailed Source-Backed Findings

### SS-01 — `CaptureScreenRect` enforces a manifest-wide lockout blocking post-processing, behaviors, and hybrid scenes
- **Classification:** Intentional limitation (narrow initial contract) | **Severity:** High
- **Source References:**
  - `app/src/main/java/com/example/engine/scene/CaptureScreenRect.kt:47-87`
  - `app/src/main/java/com/example/engine/pkg/PackageValidator.kt:436-438`
  - `app/src/main/java/com/example/engine/render/RenderGraph.kt:1217-1220, 2799-2807`
- **Confirmed Root Cause:** `CaptureScreenRect.validationError` checks whether *any* node has `captureScreenRect` (line 49), and if so rejects the entire manifest when:
  - `requires.faces != 1` or `compatibility.maxFaces != 1` (lines 55–57),
  - `passes` is non-empty, `renderGraph` is present, or `behaviors` is non-empty (lines 59–61),
  - *any* node in `nodes` lacks `captureScreenRect` (`"Capture canvas cannot mix anchored nodes"`, line 67) or has `type != "sprite"` (lines 71–73) — which categorically forbids `post`, `overlay`, `model`, `faceMesh`, `occluder`, `recolor`, and `eyeColor` nodes,
  - any `captureScreenRect` node declares `transform`, `size`, `stretchMode`, `flip*`, `flipbook`, `particles`, `alignToCamera`, or `pivotPreset` (lines 74–78), or uses any material other than `unlit@1` + `blend: "alpha"` + `depthTest: false` + `depthWrite: false` (lines 79–84).
  Yet `RenderGraph.renderNode` (`RenderGraph.kt:2799-2910`) already branches per-node on `node.captureScreenRect`, and `SpriteRenderer.render` already supports all blend modes, flipbooks, particles, and flips on `programUnlit`.
- **Affected Pipeline Stages:** Manifest validation, `ExecutionPlan` eligibility (`FilterRepository.evaluateXacaPackageEligibility`), runtime composition.
- **Recommended Correction:** Keep `sprite.captureScreen@1` validation intact for backward compatibility with existing `xfilter/3` packages (`sheru_bhai_chai`, `corporate_orange_billu`), and introduce a generalized, per-node screen-space contract (`compose.screenSpace@1`) that coexists freely with `post`, anchored nodes, `behaviors`, multi-face, and `renderGraph`.

---

### SS-02 — `OffscreenRenderer.renderCpuFallback` short-circuits on `captureScreenRect`, dropping post-processing and other nodes
- **Classification:** Confirmed defect | **Severity:** High
- **Source References:**
  - `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt:1044-1090`
  - `app/src/main/java/com/example/engine/photo/StillPipeline.kt:692-702, 747-817`
- **Confirmed Root Cause:** At `OffscreenRenderer.kt:1044`, `if (effect.nodes.any { it.captureScreenRect != null })` enters a dedicated loop that draws only `captureScreenRect` sprites and immediately executes `return OffscreenRenderOutput(...)` at line 1086. It completely bypasses `cameraPixelNodes`, `opaqueNodes`, `transparentNodes`, `PostRenderer.applyPostNodesToBitmap` (line 1353), and `OVERLAY_NODES` (line 1370). Even if validation permitted `captureScreenRect` + `post` coexistence, CPU fallback would silently drop every post-processing pass and trigger `StillPipeline.FailureCode.CONTRACT_FIDELITY_VIOLATION` (`StillPipeline.kt:805-814`).
- **Affected Pipeline Stages:** `OffscreenRenderer` (CPU fallback), `StillPipeline` (XACA fidelity verification).
- **Recommended Correction:** Remove the manifest-wide early-return branch; draw screen-space nodes inside the unified CPU stage flow (`Stage 6 prePost -> Stage 7 POST_ONCE -> Stage 7b postPost`) using the shared layout math, respecting blend modes, opacity, flipbooks, and `lifecycleScope`.

---

### SS-03 — `ExecutionPlanBinder` cannot bind `sprite.captureScreen@1` capability tokens
- **Classification:** Confirmed gap | **Severity:** High
- **Source References:**
  - `app/src/main/java/com/example/engine/capability/ExecutionPlanBinder.kt:75-83, 240-245, 264-303, 480-484`
  - `app/src/main/java/com/example/engine/pkg/CapabilityRegistry.kt:20`
  - `app/src/main/java/com/example/repository/FilterRepository.kt:445-449`
- **Confirmed Root Cause:** `CapabilityRegistry` advertises `"sprite.captureScreen@1"` (`CapabilityRegistry.kt:20`), so `PackageValidator` accepts it in `requires.features`. However, `ExecutionPlanBinder.NODE_CAPABILITY_TO_TYPE` (`ExecutionPlanBinder.kt:75-83`) maps only `node.sprite@1`, `node.model@1`, `node.faceMesh@1`, `node.occluder@1`, `node.overlay@1`, `node.eyeColor@1`, and `node.group@1`. Any `xfilter/4` variant whose `execution` entry specifies `"sprite.captureScreen@1"` (or `"sprite.captureScreen@1:asset=..."`) falls through to `ExecutionPlanBinder.kt:484` (`"Unsupported execution mapping 'sprite.captureScreen@1'"`), failing catalog admission (`FilterRepository.kt:445`).
- **Affected Pipeline Stages:** `ExecutionPlan` binding, selective preload planning, `FilterRepository` catalog eligibility.
- **Recommended Correction:** Extend `ExecutionPlanBinder` to recognize `"compose.screenSpace@1"` (and optionally `"sprite.captureScreen@1"` as a compatibility alias for `sprite` nodes carrying `captureScreenRect`), including `:asset=<assetId>` variant asset rebinding and resource closure tracking.

---

### SS-04 — Capture-integrated post-`POST_NODES` stage is missing; `node.overlay@1` semantics diverge across Path A, Path B, Stills, and named-RT cameras
- **Classification:** Confirmed gap | **Severity:** High
- **Source References:**
  - `app/src/main/java/com/example/engine/render/PassGraph.kt:319-335`
  - `app/src/main/java/com/example/engine/render/CompositionSurface.kt:98, 624, 777, 1050, 1914-1931, 1998-2007`
  - `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt:835, 934`
  - `app/src/main/java/com/example/engine/render/RenderGraph.kt:1217-1228, 1710-1750, 2260-2295`
  - `app/src/main/java/com/example/engine/render/SpriteRenderer.kt:99-103`
- **Confirmed Root Cause:**
  1. `captureScreenRect` renders in Stage 6 (`TRANSPARENT_NODES`, `RenderGraph.kt:1217-1228`), strictly **before** Stage 7 (`POST_NODES`). Any capture-integrated frame, watermark, or border rendered there is distorted/blurred/darkened by `post.warp`, `post.blur`, `post.softFocus`, or `post.vignette`.
  2. `node.overlay@1` renders in Stage 8 (`OVERLAY_NODES`, after `POST_NODES`), **but** Path B (`SingleSceneCompositionSurface.separatesOverlayTarget = true`, `CompositionSurface.kt:1050`) and `OffscreenRenderer` (`OffscreenRenderer.kt:835, 934`) hardcode `renderOverlayNodes = false`, routing `overlay` exclusively to display-only `overlayFbo`. Video recording (`CompositionSurface.kt:1998`) and still photos never contain `overlay` nodes — contradicting `SpriteRenderer.kt:99-101` (`"frames, Polaroid borders, date stamps, text badges ... in both preview and captured photos"`).
  3. Meanwhile, Path A (`TransparentOverlayCompositionSurface`, `CompositionSurface.kt:98`) has `separatesOverlayTarget = false`, and named-RT cameras in `RenderGraph.renderCameraContent` (`RenderGraph.kt:2260-2295`) render `overlay` directly into `$rt:<name>` (which *is* capture-integrated if read back into `$scene`).
- **Affected Pipeline Stages:** `PassGraph`, `RenderGraph`, `CompositionSurface`, `OffscreenRenderer`, `VideoRecorderPipeline`.
- **Recommended Correction:** Introduce explicit manifest ownership (`compositionTarget: "capture" | "displayOnly"`) and an explicit canonical stage after `POST_NODES` (`Stage 7b: CAPTURE_SCREEN_NODES`) inside `$scene`, while keeping legacy `node.overlay@1` mapped to `displayOnly` for R2 backward compatibility and rejecting/clarifying display-only nodes on named-RT cameras.

---

### SS-05 — `Compiler` unconditionally forces `requiresPose = true` and `requiredLandmarkCount = 478` on every effect
- **Classification:** Confirmed gap | **Severity:** High
- **Source References:**
  - `app/src/main/java/com/example/engine/pkg/Compiler.kt:924-938, 1395, 1446-1449, 1502-1503`
  - `app/src/main/java/com/example/engine/capture/CameraSession.kt:710-721`
- **Confirmed Root Cause:**
  1. `Compiler.kt:924-938` unconditionally inserts `"face.present"`, `"face.fade"`, `"face.pose.yaw/pitch/roll"`, and all `StandardBlendshapes` (`face.blend.*`) into `slotMap` *before* compiling expressions or behaviors.
  2. `Compiler.kt:1395` (`usesPoseSignals = slotMap.keys.any { it.startsWith("face.pose.") }`) and `Compiler.kt:1446` (`usesFaceSignals = slotMap.keys.any { it.startsWith("face.") }`) therefore **always evaluate to `true`** for every compiled package, even one with zero face signals, zero anchors, and zero face nodes.
  3. `Compiler.kt:1449` additionally ORs `nodesList.any { it.captureScreenRect != null }` into `requiresPose`, even if no `captureScreenRect` material uses `facialTransfer`.
  4. `Compiler.kt:1502` hardcodes `requiredLandmarkCount = FaceLandmarkContract.TRACKER_LANDMARK_COUNT` (478) unconditionally.
  5. Consequently, `CameraSession.applyEffectRequirements` (`CameraSession.kt:710-721`) always runs MediaPipe pose + 478-landmark inference + dense optical flow (`computeDenseFlow = true`) whenever any effect is active.
- **Affected Pipeline Stages:** Compilation, `CameraSession`, `MediaPipeFaceGeometryProvider`, `DenseFlowPipeline`, low-end CPU/thermal budget.
- **Recommended Correction:** Track *actually referenced* signal keys during expression/behavior/binding compilation rather than scanning pre-seeded `slotMap.keys`; only require pose/landmarks for `captureScreenRect`/screen-space nodes when `material.facialTransfer != null` or `lifecycleScope == "face"`; derive `requiresFaceTracking` and `requiredLandmarkCount` (0 vs. 478) accurately; skip MediaPipe + dense flow in `CameraSession` when `!effect.requiresFaceTracking`.

---

### SS-06 — `StillPipeline` unconditionally aborts to `NoFaceRetake` whenever no face is detected
- **Classification:** Confirmed defect | **Severity:** High
- **Source References:**
  - `app/src/main/java/com/example/engine/photo/StillPipeline.kt:483-520`
  - `app/src/main/java/com/example/engine/scene/BehaviorRunner.kt:434-443`
  - `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt:1101-1113`
- **Confirmed Root Cause:**
  1. `StillPipeline.processStillPhoto` (`StillPipeline.kt:483`) executes `if (!hasValidPose || effect == null) { return PhotoResult(..., effectApplied = false, noFaceReason = "NO_FACE_DETECTED", canOneTapRetake = isNoFaceWithActiveEffect) }` before evaluating or rendering the effect. A photo taken with a pure LUT/colorGrade/vignette/grain filter or a pure screen-space frame/watermark saves **unfiltered** and prompts the user to retake.
  2. Even if `StillPipeline` continued, `BehaviorRunner.evaluateForPhoto` (`BehaviorRunner.kt:434-443`) multiplies all nodes' `opacity`/`scale` by `fade = if (faceState.isVisible) ... else 0f` and forces `slots.visible[i] = 0f` for every node `0 until nodeCount`.
  3. On CPU fallback, `OffscreenRenderer.renderCpuFallback` (`OffscreenRenderer.kt:1101-1113`) returns immediately with `renderedNodeCount = 0` when `faces.isEmpty()`, skipping `PostRenderer.applyPostNodesToBitmap`.
- **Affected Pipeline Stages:** `StillPipeline`, `BehaviorRunner`, `OffscreenRenderer` (EGL & CPU fallback), `CameraScreen` capture UX.
- **Recommended Correction:**
  - When `!effect.requiresFaceTracking`: skip still face inference entirely, evaluate face-independent (`ALWAYS`) nodes and global `post`, render via `OffscreenRenderer`, and return `CaptureOutcome.Success`.
  - When `effect.requiresFaceTracking && !hasValidPose`: default to existing `NoFaceRetake` for backward compatibility, and support opt-in `photo.noFacePolicy: "renderFaceIndependent"` to composite `ALWAYS` screen-space + global `post` layers while hiding `FACE`-scoped nodes.
  - Scope `BehaviorRunner.evaluateForPhoto` visibility/fade zeroing strictly to `FACE`-scoped nodes, and allow `OffscreenRenderer` (both EGL and CPU fallback) to run global post and `ALWAYS` screen-space nodes when `faces.isEmpty()`.

---

### SS-07 — Lens switches permanently suppress all composition without a face; `BehaviorRunner` and `RenderGraph` lack first-class face-independent scoping
- **Classification:** Confirmed defect | **Severity:** High
- **Source References:**
  - `app/src/main/java/com/example/engine/render/CompositionSurface.kt:471-496, 543-552, 584-605, 706-714, 1966-1985`
  - `app/src/main/java/com/example/engine/scene/BehaviorRunner.kt:296-306`
  - `app/src/main/java/com/example/engine/render/RenderGraph.kt:1005-1021, 1147, 1217, 2807`
- **Confirmed Root Cause:**
  1. **Lens-switch permanent suppression defect:** `BaseCompositionSurface.onCameraConfigChanged` (`CompositionSurface.kt:474`) sets `awaitingFreshCameraTracking = true` on every lens switch or camera rebind. `renderFrame` (`CompositionSurface.kt:543-552`) and `renderFrameMulti` (`CompositionSurface.kt:706-714`) call `shouldSuppressAttachmentsForCameraSwitch(effectiveFaceState)`, which returns `true` until a visible face (`faceState.isVisible && fadeWeight >= 0.001f`) is tracked, and **skips the entire `RenderGraph.render(...)` and `onAfterRenderGraph(effect, ...)` (passing `null` effect)**! Flipping to the rear camera without a face in view permanently blanks out global `post` (LUT/vignette/colorGrade), `overlay`, and `captureScreenRect` in both live preview and recorded video until a face appears.
  2. **Blanket `BehaviorRunner` fade:** `BehaviorRunner.step` (`BehaviorRunner.kt:296-306`) zeroes `slots.visible[i]` and `slots.opacity[i]` for *all* nodes when `!faceState.isVisible`. To work around this, `CompositionSurface.kt:587-604` hardcodes a post-hoc override for an inline list of `isGlobalPost` effect names and `node.type == "overlay"` — only in single-face `renderFrame` (omitted in `renderFrameMulti` and CPU bitmap mirror at line 1974), while `captureScreenRect` instead bypasses `evaluator.isNodeVisible` and `propertySlots` completely (`RenderGraph.kt:1010, 1217, 2807`), breaking behavior-driven animation/visibility on `captureScreenRect`.
  3. **Multi-camera face gate:** `RenderGraph.kt:1147` gates all `nonSceneCameras` on `if (anyFaceTracked && nonSceneCameras.isNotEmpty())`, preventing auxiliary/orthographic RT cameras from running when no face is present.
- **Affected Pipeline Stages:** `BehaviorRunner`, `CompositionSurface`, `RenderGraph`, live preview, and video recording.
- **Recommended Correction:**
  - Replace hardcoded overrides with per-node `lifecycleScope: ALWAYS | FACE` honored natively in `BehaviorRunner.step` / `evaluateForPhoto`, `SceneEvaluator`, and `RenderGraph`.
  - In `CompositionSurface`, scope `awaitingFreshCameraTracking` strictly to `FACE`-scoped nodes (suppress face attachments while still running `ALWAYS` screen-space and global `post` passes — and bypass the gate entirely when `!effect.requiresFaceTracking`).
  - Run `nonSceneCameras` whenever `anyFaceTracked || cameraHasFaceIndependentNodes(camera, effect)`.

---

### SS-08 — Screen-space positioning, aspect preservation, safe area, and mirroring are fragmented and break across orientations
- **Classification:** Confirmed gap | **Severity:** Medium
- **Source References:**
  - `app/src/main/java/com/example/engine/scene/CaptureScreenRect.kt:11-31`
  - `app/src/main/java/com/example/engine/render/SpriteRenderer.kt:91-176, 1024-1095`
  - `app/src/main/java/com/example/engine/render/RenderGraph.kt:2886, 2932-2933`
  - `app/src/main/java/com/example/engine/signal/FacePoseAdapter.kt:568-592`
  - `app/src/main/java/com/example/engine/scene/SceneEvaluator.kt:163-337`
- **Confirmed Root Cause:**
  1. **`CaptureScreenRect` cover-only clipping:** `CaptureScreenRect.writeMvp` (`CaptureScreenRect.kt:19-30`) computes `sx = max(1f, aspect / viewAspect)`, `sy = max(1f, viewAspect / aspect)`. For a 9:16 portrait canvas (`aspect = 0.5625`), a tall 20:9 phone (`viewAspect = 0.45`) crops 20% horizontally (`sx = 1.25`), and landscape 16:9 (`viewAspect = 1.778`) scales `sy = 3.16`, clipping **68.4%** vertically. It lacks `contain`, `stretch`, edge/corner anchoring, safe-area inset, and outside-`[0..1]` overscan (`CaptureScreenRect.kt:15-16`).
  2. **`node.overlay@1` layout limitations & texture-cap aspect drift:** `SpriteRenderer.computeOverlayPlacement` (`SpriteRenderer.kt:103-176`) supports only full-viewport `cover`/`contain` with hardcoded `3%` / `5%` safe-area fractions (`SpriteRenderer.kt:91-92`, disconnected from Android display cutouts) and ignores node `transform` / sub-rectangles. Additionally, `RenderGraph.kt:2932-2933` passes uploaded `texEntry?.width ?: viewportWidth` (which can be downsampled by `textureMaxSize` or unavailable on first frame) instead of compile-time intrinsic `asset?.width`/`asset?.height` (unlike `sprite` at `RenderGraph.kt:2895-2896`).
  3. **`render.orthographic@1` front-camera mirror & face coupling:** `FacePoseAdapter.createOrthographicProjection` (`FacePoseAdapter.kt:587`) negates `out[0]` when `frontFacing == true`, horizontally flipping 2D text/graphics. Moreover, `SceneEvaluator.evaluate` (`SceneEvaluator.kt:163-337`) multiplies every non-`captureScreenRect` root node by `faceState.poseMatrix` (or `pose[12..14]`) and scales by `faceWidth`, so orthographic cameras still do not provide true screen-space anchoring.
- **Affected Pipeline Stages:** `SceneEvaluator`, `RenderGraph`, `SpriteRenderer`, `FacePoseAdapter`, `OffscreenRenderer`.
- **Recommended Correction:** Unify screen-space layout in a pure, shared `ScreenLayoutSolver` (consumed identically by GL and CPU fallback) supporting `cover`, `contain`, `stretch`, and `anchor` (9-point edge/corner anchoring + safe-area insets + intrinsic asset dimensions + explicit `mirrorPolicy: "never" | "matchCamera"`). Fix `RenderGraph.kt:2932-2933` to prefer `asset?.width`/`asset?.height` over `texEntry`.

---

### SS-09 — `renderGraph.scene.{live, capture, overlay}` routing is parsed/compiled but rejected at validation
- **Classification:** Confirmed gap | **Severity:** Medium
- **Source References:**
  - `app/src/main/java/com/example/engine/render/RenderResources.kt:116-120, 211`
  - `app/src/main/java/com/example/engine/pkg/RenderResourcesCompiler.kt:264-272`
  - `app/src/main/java/com/example/engine/pkg/PackageValidator.kt:1638-1654`
- **Confirmed Root Cause:** `RenderResources` and `RenderResourcesCompiler` already define `CompiledSceneTargets(liveTargetId, captureTargetId, overlayTargetId)`, but `PackageValidator.kt:1648-1653` fails closed if any of `live`, `capture`, or `overlay` is set to anything other than `"$scene"`. Manifests therefore cannot declare Live vs. Capture vs. Display-Only target routing via `renderGraph.scene`.
- **Affected Pipeline Stages:** Manifest validation, `RenderResourcesCompiler`, `CompositionSurface`.
- **Recommended Correction:** Rather than exposing arbitrary multi-target scene forks (which multiply full-resolution RT memory on low-end devices), keep `$scene` as the single shared Live+Capture render target and govern display-only vs. capture-integrated ownership explicitly per node/layer via `compositionTarget: "capture" | "displayOnly"`. (Keep `renderGraph.scene` backward-compatible.)

---

### SS-10 — Recording capture resolution alignment can cause minor display-vs-capture aspect divergence
- **Classification:** Confirmed gap | **Severity:** Medium
- **Source References:**
  - `app/src/main/java/com/example/engine/render/CompositionSurface.kt:1088-1104, 1916-1971, 1998-2007`
  - `app/src/main/java/com/example/engine/capture/VideoRecorderPipeline.kt:561-598, 883-940`
  - `app/src/main/java/com/example/ui/CameraScreen.kt:460-465`
  - `app/src/main/java/com/example/camera/CameraController.kt:1166`
- **Confirmed Root Cause:**
  1. During video recording, `SingleSceneCompositionSurface` renders `$scene` at `recorder.captureWidth × recorder.captureHeight` (`CompositionSurface.kt:1088-1104`), which `VideoRecorderPipeline.resolveFromCapabilities` (`VideoRecorderPipeline.kt:561-598`) aligns to codec `widthAlignment`/`heightAlignment` (often 16 px). When presenting `sceneColorTex` to FBO 0 (`surfaceWidth × surfaceHeight`), `onAfterRenderGraph` (`CompositionSurface.kt:1938-1968`) draws with `identityMatrix16` across the full surface viewport, introducing slight non-uniform stretch on preview whenever aligned encoder aspect != surface aspect, while `overlayFbo` renders at exact `surfaceWidth × surfaceHeight` (`CompositionSurface.kt:1916`).
  2. On still photo capture, `CameraScreen.kt:460-464` passes `previewAspect = pv.width / pv.height` (matching preview), while `CameraController.capturePhotoOutcome` defaults `targetAspectRatio = 9f / 16f` (`CameraController.kt:1166`). Any caller omitting `targetAspectRatio` on a 20:9 screen gets a different `viewAspect` in `StillPipeline` than in live preview, shifting `cover`-mode screen-space framing between preview and still.
- **Affected Pipeline Stages:** `CompositionSurface`, `VideoRecorderPipeline`, `CameraController`, `StillPipeline`.
- **Recommended Correction:** Compute aspect-preserving presentation UVs (`FILL_CENTER`) when blitting `sceneColorTex` (`sceneFboWidth × sceneFboHeight`) onto FBO 0 (`surfaceWidth × surfaceHeight`) whenever aspects differ by >1e-3, and require callers (or default from `CameraInputSurface.options.viewportWidth/Height`) to supply the live viewport aspect ratio to `StillPipeline` for WYSIWYG parity.

---

### SS-11 — Unconditional `cameraCopyFbo` allocation and extra fullscreen GPU copy pass every frame in `SINGLE_SCENE_GL`
- **Classification:** Confirmed efficiency gap | **Severity:** High
- **Source References:**
  - `app/src/main/java/com/example/engine/render/CompositionSurface.kt:1019-1023, 1489-1542, 1800-1859`
  - `app/src/main/java/com/example/ui/CameraScreen.kt:330`
- **Confirmed Root Cause:** `CameraScreen.kt:330` locks production to `CompositionMode.SINGLE_SCENE_GL`. On every frame — including Normal camera (`activeEffect == null`), pure post-processing, and standard sprites/models — `SingleSceneCompositionSurface.executePass1Background` (`CompositionSurface.kt:1800-1828`) unconditionally:
  1. Allocates `cameraCopyFbo` + `cameraCopyTex` (`RGBA8`, `renderW × renderH` = ~8.3 MB at 1080×1920),
  2. Draws the OES camera texture fullscreen into `cameraCopyFbo` (Pass 1a),
  3. Draws `cameraCopyTex` fullscreen into `sceneDrawFbo` via `drawCameraCopyToCurrentFbo()` (Pass 1b).
  Yet `cameraCopyTex` is only ever sampled when an effect uses `$camera` in a custom pass, `facialTransfer`, or camera-blended `faceTexture@1` (`multiply`/`softLight`/`screen`).
- **Affected Pipeline Stages:** `CompositionSurface` (Pass 1), GPU fill-rate & memory bandwidth on every preview and video frame.
- **Recommended Correction:** Compute `effect.requiresCameraCopy: Boolean` once at compile/bind time. When `false` (or when `activeEffect == null`), skip `ensureCameraCopyFbo` / release idle `cameraCopyFbo` and call `renderCameraBackgroundToCurrentFbo()` directly into `sceneDrawFbo` in **one single pass** (saving 1 fullscreen 1080p write+read pass and ~8.3 MB VRAM on every non-camera-reading effect and Normal camera).

---

### SS-12 — Display-only `overlayFbo` adds an unnecessary full-res render target, clear, and fullscreen composite pass
- **Classification:** Confirmed efficiency gap | **Severity:** Medium
- **Source References:**
  - `app/src/main/java/com/example/engine/render/CompositionSurface.kt:1012-1016, 1419-1486, 1914-1971, 2013-2040`
  - `app/src/main/java/com/example/engine/render/RtMemoryBudget.kt:14-31`
- **Confirmed Root Cause:** When an effect contains any `overlay` node, `SingleSceneCompositionSurface.onAfterRenderGraph` (`CompositionSurface.kt:1915-1931`) allocates a full-resolution `overlayFbo` (~8.3 MB @ 1080p, outside `RtPool` and unaccounted in `RtMemoryBudget` or `ownerTargetBytes`), clears all pixels to transparent, renders overlays into `overlayFbo`, presents `sceneColorTex` to FBO 0, and then runs `drawOverlayTextureToCurrentFbo()` (line 1970) to alpha-blend the entire `overlayColorTex` fullscreen over FBO 0. Because FBO 0 is already display-only (never blitted to `VideoRecorderPipeline`, which reads `sceneFbo`), rendering display-only overlays directly onto FBO 0 after presenting `sceneColorTex` produces identical pixels with **0 extra render targets, 0 extra clears, and 0 fullscreen composite passes**.
- **Affected Pipeline Stages:** `CompositionSurface`, GPU memory & tile-store bandwidth.
- **Recommended Correction:** Render display-only screen-space nodes directly onto FBO 0 immediately after presenting `sceneColorTex` (binding `overlayFbo` lazily only if a future feature requires group-level opacity or display-only post-processing). Account for any allocated `overlayFbo` in `ownerTargetBytes` if ever retained.

---

### SS-13 — `RtMemoryBudget` over-budgets canonical graphs without post/masks, and odd-count post chains perform an extra fullscreen blit
- **Classification:** Confirmed efficiency gap | **Severity:** Medium
- **Source References:**
  - `app/src/main/java/com/example/engine/pkg/PackageValidator.kt:1823-1834, 1982-1993`
  - `app/src/main/java/com/example/engine/render/PostRenderer.kt:1753, 2091-2108`
- **Confirmed Root Cause:**
  1. `PackageValidator.effectivePassStages` (`PackageValidator.kt:1982-1993`) unconditionally returns `runsScenePost = true` and `maskIds = listOf("regions")` whenever `passes` is absent (canonical 9-stage graph), even if the manifest has **zero `post` nodes and zero mask-consuming nodes**. This falsely inflates `RtMemoryBudget` estimates by ~8.8 MB at 1080p (ping-pong + half-res R8 mask), contradicting `PostRenderer.renderPass` (`PostRenderer.kt:1753`) which early-returns and allocates nothing when `postCount <= 0`.
  2. When an odd number of `post` nodes execute (e.g., 1 LUT or 1 vignette), `PostRenderer.renderPass` (`PostRenderer.kt:2091-2103`) renders `sceneColorTex -> pingPongFbo`, then executes a full-screen `glBlitFramebuffer(pingPongFbo -> sceneFbo)`.
- **Affected Pipeline Stages:** `PackageValidator` / `RtMemoryBudget`, `PostRenderer` (GPU pass cost).
- **Recommended Correction:** Fix `effectivePassStages` to set `runsScenePost = postNodeEffects(manifestJson, sceneLayers).isNotEmpty()` and only add `"regions"` when `faceMesh`/`eyeColor`/`recolor` nodes exist; include `cameraCopyFbo` in `RtMemoryBudget` only when `requiresCameraCopy == true`. For low-end odd-count post optimization (optional Phase 2), evaluate ping-pong target handle swapping between `sceneFbo` and `pingPongFbo` when no downstream consumer relies on a fixed `sceneFbo` GL name.

---

### SS-14 — Per-draw `glGetUniformLocation` lookups in `SpriteRenderer`
- **Classification:** Confirmed efficiency gap | **Severity:** Low
- **Source References:**
  - `app/src/main/java/com/example/engine/render/SpriteRenderer.kt:912-950, 1097-1106`
- **Confirmed Root Cause:** Every `SpriteRenderer.render` and `renderOverlay` invocation performs 5–11 string-based `GLES30.glGetUniformLocation` calls on the GL thread. Multi-layer screen-space compositions (e.g., frame + corner badge + date stamp + particles) multiply these driver lookups every frame.
- **Affected Pipeline Stages:** `SpriteRenderer` (GL thread CPU overhead).
- **Recommended Correction:** Cache resolved uniform locations in a small struct keyed by GL program handle (invalidated on context recreation), reducing per-sprite uniform binding to direct integer locations with zero string lookups.

---

## 6. Proposed Future-Ready, Manifest-Driven Architecture

### 6.1 Architectural Principles

1. **Reuse existing GPU primitives:** Keep `SpriteRenderer` (`vao`/unit quad), `MaterialRegistry` (`VS_UNLIT`/`FS_UNLIT`), `PostRenderer`, `PassGraph`, `RtPool`, `GlResourceOwner`, `ExecutionPlanResolver`, and `ExecutionPlanBinder`. Do not build a parallel compositor or custom user shader path.
2. **Preserve all XACA contracts:** Additive `xfilter/4` capabilities (`compose.screenSpace@1`, `lifecycle.faceIndependent@1`), strict fail-closed validation, immutable `ExecutionPlan` + `BoundExecutionClosure`, deterministic `PlanIdentity`, certified-only production variants, and certified `runtimeControls` (`postScale`).
3. **100% backward compatibility:** Existing `xfilter/3` packages, `node.overlay@1` (display-only R2 semantics), and `sprite.captureScreen@1` (`sheru_bhai_chai`, `corporate_orange_billu`) compile into the exact same unified internal representation with zero visual or behavioral regression.
4. **Single source of truth for layout & capture parity:** One pure, allocation-free `ScreenLayoutSolver` drives Live GL, Video GL, Still EGL, and Still CPU fallback identically.
5. **Pay-for-what-you-use on low-end devices:** Zero extra FBOs for screen-space layers; lazy `cameraCopyFbo`; direct FBO 0 display-only presentation; zero MediaPipe/dense-flow overhead when `!requiresFaceTracking`.

---

### 6.2 Canonical Pipeline with Explicit Capture vs. Display-Only Stages

```text
Pass 1:  CAMERA_FRAME
           ├─ If effect.requiresCameraCopy: OES -> cameraCopyFbo -> sceneDrawFbo
           └─ Else (fast path):             OES -> sceneDrawFbo  [SAVES 1 fullscreen pass + 8.3 MB]
Pass 2:  CAMERA_PIXEL_PASSES        (faceMesh, eyeColor, recolor — FACE-scoped)
Pass 3:  CLEAR_DEPTH
Pass 4:  OCCLUDERS                  (FACE-scoped)
Pass 5:  OPAQUE_NODES               (FACE-scoped + screen-space opaque prePost)
Pass 6:  TRANSPARENT_NODES          (FACE-scoped alpha + screen-space capture/prePost)  <-- affected by POST_NODES
         [resolve TAA / MSAA if active]
Pass 7:  POST_NODES                 (PostRenderer ping-pong; runs global post even without face)
Pass 7b: CAPTURE_SCREEN_NODES [NEW] (screen-space capture/postPost -> drawn directly into $scene!)
           ├─ Not blurred/warped/vignetted by POST_NODES
           ├─ Zero extra FBOs, zero copies, zero readbacks
           └─ Automatically included in: Live Preview, VideoRecorderPipeline ($scene blit), Still EGL & CPU!
Pass 8:  FINAL_OUTPUT (Presentation & Display-Only)
           ├─ Live Preview: blit sceneColorTex -> FBO 0 (aspect-preserving if recording alignment differs)
           ├─ Display-Only Screen-Space (compositionTarget == "displayOnly" & legacy node.overlay@1):
           │    draw directly onto FBO 0 after sceneColorTex blit  [SAVES 8.3 MB overlayFbo + 1 clear + 1 blit]
           ├─ Video Recording: glBlitFramebuffer(sceneFbo -> MediaCodec EGLSurface)  [excludes displayOnly]
           └─ Still Photo: single glReadPixels(fboId) -> Bitmap                      [excludes displayOnly]
```

---

### 6.3 Manifest Contract Extension (`xfilter/4`, Additive & Fail-Closed)

New versioned capabilities registered in `CapabilityRegistry` and `ExecutionPlanBinder`:
- `"compose.screenSpace@1"` — enables `space: "screen"` on `type: "sprite"` nodes with declarative `composition` + `screenLayout` blocks.
- `"lifecycle.faceIndependent@1"` — opt-in declaration for `lifecycleScope: "always"` and `photo.noFacePolicy: "renderFaceIndependent"`.

#### Declarative Node Schema (Additive on `type: "sprite"`)

```json
{
  "id": "polaroid_frame",
  "type": "sprite",
  "space": "screen",
  "asset": "frame_png",
  "material": "frame_mat",
  "renderOrder": 10,
  "visible": true,
  "opacity": 1.0,
  "composition": {
    "target": "capture",
    "stage": "postPost",
    "lifecycleScope": "always",
    "mirrorPolicy": "never"
  },
  "screenLayout": {
    "mode": "anchor",
    "anchor": "bottom_right",
    "safeArea": "inset",
    "size": {
      "width": 0.28,
      "height": 0.12,
      "units": "viewportMin",
      "preserveAspect": true
    },
    "offset": [-0.04, -0.04]
  }
}
```

#### Supported `screenLayout.mode` Values (All Purely Deterministic Across Preview / Video / Still)

| `mode` | Required Fields | Positioning & Aspect Semantics |
|---|---|---|
| `"cover"` | `rect: { x, y, width, height }`, `canvasAspect` | Center-covers normalized authored canvas `[0..1]^2` onto viewport (exact mathematical superset of `CaptureScreenRect`). |
| `"contain"` | `rect: { x, y, width, height }`, `canvasAspect` | Uniformly fits authored canvas inside viewport (or safe-area box) without clipping in portrait, 20:9, or landscape. |
| `"stretch"` | `rect: { x, y, width, height }` | Maps normalized `[x, y, width, height]` directly to viewport (or safe-area box) independent of aspect. |
| `"anchor"` | `anchor` (9 presets), `size: { width, height, units, preserveAspect }`, `offset` | Pins widget/badge/watermark to an edge/corner with deterministic units (`viewportMin`, `viewportWidth`, `viewportHeight`), preserving legibility across portrait, landscape, and arbitrary capture resolutions. |

#### Coexistence & Allowed Combinations

Unlike `CaptureScreenRect.validationError`, a `space: "screen"` node may freely coexist in the same `xfilter/4` manifest and `ExecutionPlan` with:
- Any allow-listed `post` nodes (`colorGrade`, `lut`, `grain`, `vignette`, `blur`, `softFocus`, `sharpen`, `colorMatrix`, `skinSoften`, `bilateral`, `warp`, `depthFade`) and certified `runtimeControls` (`postScale`).
- Any face-tracked nodes (`model`, `faceMesh`, `occluder`, `eyeColor`, `recolor`, anchored `sprite`) and multi-face (`maxFaces > 1`).
- Any `behaviors` (`map`, `trigger`, `clip`) driving `opacity`, `visible`, `position` (2D offset), `scale`, `rotation` (2D Z angle), or `frameIndex`.
- All `SpriteRenderer` features: `blend` (`opaque`, `alpha`, `additive`, `multiply`, `screen`, `overlay`, `softLight`), `flipbook`, `particles`, `flipH`/`flipV`, `color` tint, `layer`, and optional `facialTransfer` (which automatically sets `requiresCameraCopy = true` and `requiresFaceTracking = true` for that material).
- `renderGraph` layers and cameras (with validation failing closed if a `displayOnly` node is selected solely by a non-scene `$rt:*` camera).

#### Backward-Compatibility Compilation Mapping (Zero Legacy Breakage)

At compile time (`Compiler.kt`), all three declarations lower to **one immutable `CompiledScreenComposition`** attached to `CompiledNode`:

| Authored Declaration | Compiled `target` | Compiled `stage` | Compiled `lifecycleScope` | Compiled `layout` |
|---|---|---|---|---|
| `type: "overlay"` (legacy / R2) | `DISPLAY_ONLY` | `DISPLAY_AFTER_PRESENT` | `ALWAYS` | Full-box `cover`/`contain` + `safeArea` + `mirrorPolicy = NEVER` |
| `type: "sprite"` + `captureScreenRect` | `CAPTURE` | `PRE_POST` (Stage 6) | `ALWAYS` (transfer gated by face) | `mode = COVER`, `canvasAspect = aspect`, `rect = [x,y,w,h]`, `mirrorPolicy = NEVER` |
| `type: "sprite"` + `space: "screen"` | Authored (`CAPTURE` \| `DISPLAY_ONLY`) | Authored (`PRE_POST` \| `POST_POST`) | Authored (`ALWAYS` \| `FACE`) | Authored (`cover` \| `contain` \| `stretch` \| `anchor`), `mirrorPolicy` |

---

### 6.4 `ExecutionPlan` & `BoundExecutionClosure` Integration

- **`XFilter4ContractValidator`:** Allows `requiredEffects` to reference `space: "screen"` nodes alongside `post` nodes and face nodes. No special-case contract rules are needed because screen-space nodes are ordinary `nodes[]` entries.
- **`ExecutionPlanResolver`:** Unchanged pure deterministic resolution; `PlanIdentity` automatically hashes the contract, variant assets, budgets, and `runtimeControls`.
- **`ExecutionPlanBinder`:**
  - Maps `"compose.screenSpace@1"` (and compatibility token `"sprite.captureScreen@1"`) to `type == "sprite"` nodes that carry a compiled `screenComposition`.
  - Supports `:asset=<assetId>` variant rebinding (e.g., high-res PNG variant vs. ASTC / lower-res low-end variant for full-screen frames), updating `spriteAssetId` / `material.mapAssetId` and trimming `BoundExecutionClosure.requiredAssetIds` identically to existing sprite/model rebinding.
  - Fails closed if a variant binds `"compose.screenSpace@1"` to a face-anchored sprite without `screenComposition` or to a non-image asset.
- **No-face & Fidelity Contract (`StillPipeline.validateXacaCpuFallbackFidelity`):**
  - `compositionTarget == DISPLAY_ONLY` nodes are explicitly excluded from Capture fidelity checks (same as legacy `overlay`).
  - `compositionTarget == CAPTURE` nodes (`PRE_POST` and `POST_POST`) ARE checked on CPU fallback: every visible capture screen-space node must render with its declared asset, blend mode, and layout (and any `facialTransfer` still fails closed on CPU fallback as required by A08).

---

### 6.5 Face-Independent Execution Model (Preview, Video, Still)

1. **Accurate Compile-Time Dependency Analysis (`Compiler.kt`):**
   - Record referenced signal names during expression parsing (`ExpressionVM.extractSignalDependencies`), `BehaviorRunner` map/trigger compilation, `morphBindings`, and `jointBindings` into a separate `referencedSignals: Set<String>` instead of scanning pre-populated `slotMap.keys`.
   - Compute three explicit immutable flags on `CompiledEffect`:
     - `requiresFaceTracking: Boolean` — true iff any node is `faceMesh`/`occluder`/`eyeColor`/`recolor`, or has `anchor != null`, or `space == "face"`, or `lifecycleScope == FACE`, or `material.facialTransfer != null`, or is a face-tracked `post` (`warp`, `bilateral`, `skinSoften`, or masked `post`), or any `referencedSignals` starts with `"face."`, or `springs.isNotEmpty()`.
     - `requiresCameraCopy: Boolean` — true iff any active material has `facialTransfer != null`, any `faceTexture@1` uses camera-sampled blend (`multiply`/`softLight`/`screen`), or any custom pass reads `$camera`.
     - `hasFaceIndependentContent: Boolean` — true iff any node is a global `post` or has `screenComposition != null && lifecycleScope == ALWAYS`.
   - Set `requiredLandmarkCount = if (requiresFaceTracking) TRACKER_LANDMARK_COUNT else 0`.
2. **Tracker Zero-Cost Fast Path (`CameraSession.kt`):**
   - When `effect != null && !effect.requiresFaceTracking`, `applyEffectRequirements` sets `outputPose = false`, `outputLandmarks = false`, `outputBlendshapes = false`, `computeDenseFlow = false` — eliminating all MediaPipe inference and dense optical flow overhead while the filter is active, with zero camera restart when switching to/from face-tracked filters!
3. **Scoped Lifecycle in `BehaviorRunner` & `CompositionSurface`:**
   - Pass per-node `nodeFollowsFaceLifecycle: BooleanArray` to `BehaviorRunner`: only nodes with `lifecycleScope == FACE` are multiplied by `faceState.fadeWeight` or hidden when `!faceState.isVisible`.
   - Remove the hardcoded `isGlobalPost` / `overlay` visibility patch in `CompositionSurface.kt:587-604` — `BehaviorRunner` and `SceneEvaluator` now produce the exact right visibility natively across single-face, multi-face, live, video, and photo.
   - In `CompositionSurface`, when `awaitingFreshCameraTracking == true`, clear it immediately if `!effect.requiresFaceTracking`; otherwise suppress only `FACE`-scoped nodes so flipping to the rear camera never blanks out screen-space frames or global color grading.
4. **Still Photo Parity (`StillPipeline.kt` & `OffscreenRenderer.kt`):**
   - If `!effect.requiresFaceTracking`: skip `detectStillImageFaces` and inference bitmap scaling entirely, run `evaluateCompiledEffectForPhoto` + `OffscreenRenderer.renderToPhoto` directly, and return `CaptureOutcome.Success`.
   - If `effect.requiresFaceTracking && !hasValidPose`: check `effect.photoPolicy.noFacePolicy`:
     - `"skipAllAndRetake"` (default — preserves exact existing behavior for all existing packages): save raw photo + `NoFaceRetake`.
     - `"renderFaceIndependent"` (opt-in): render `ALWAYS` screen-space + global `post` layers via `OffscreenRenderer` and return `CaptureOutcome.Success` (or non-blocking notice).

---

### 6.6 Resource Ownership & Low-End Performance Summary

| Optimization / Ownership Rule | Current Cost | Proposed Cost | Architectural Mechanism |
|---|---|---|---|
| **Capture-integrated screen-space layers** (`prePost` / `postPost`) | Blocked with `post`; 0 extra RTs for `captureScreenRect` | **0 extra RTs, 0 copies, 0 readbacks** | Drawn directly into bound `$scene` using existing `sprites.vao` + `materials.programUnlit` |
| **Camera 2D copy (`cameraCopyFbo`)** | Unconditional ~8.3 MB @ 1080p + 1 fullscreen pass every frame | **0 MB / 0 passes** unless `effect.requiresCameraCopy == true` | Lazy allocation + release on filter switch when unused; direct OES draw to `sceneDrawFbo` |
| **Display-only overlay (`overlayFbo`)** | ~8.3 MB @ 1080p + 1 clear + 1 fullscreen blend pass | **0 MB / 0 extra fullscreen passes** | Drawn directly onto FBO 0 after presenting `sceneColorTex` (still excluded from `sceneFbo`/video/stills) |
| **Face tracking for face-independent filters** | Full 478-landmark MediaPipe + dense optical flow every frame | **0 inference / 0 dense flow** | Accurate `requiresFaceTracking` & `requiredLandmarkCount = 0` in `Compiler` + `CameraSession` |
| **Static RT budget accuracy** | +8.8 MB phantom budget on canonical graphs without post/masks | Exact match to runtime allocations | Guard `runsScenePost` and `"regions"` in `PackageValidator.effectivePassStages`; budget `cameraCopyFbo` iff `requiresCameraCopy` |
| **Uniform lookups** | 5–11 `glGetUniformLocation` calls per sprite per frame | **0 string lookups per frame** | Per-program cached uniform location table in `SpriteRenderer` |

---

### 6.7 Recommended Phased Implementation & Verification Plan

| Phase | Scope | Key Verification Gates (JVM + On-Device) |
|---|---|---|
| **Phase 1: Core Hygiene & Face-Independent Tracking** | Fix `SS-05` (`Compiler` signal usage & `requiresFaceTracking`), `SS-07` (`awaitingFreshCameraTracking` scoping + `nonSceneCameras`), `SS-11` (lazy `cameraCopyFbo`), `SS-12` (direct FBO 0 display-only overlay), `SS-13` (`RtMemoryBudget` accuracy), `SS-14` (uniform caching). | Unit tests for `Compiler` dependency flags, `CameraSession` zero-inference config, `CompositionSurface` lens-flip with global post, `RtMemoryBudget` parity, and context-loss recovery without GL handle leaks. |
| **Phase 2: Unified `ScreenLayoutSolver` & `Stage 7b`** | Implement `ScreenLayoutSolver` (`cover`, `contain`, `stretch`, `anchor`, `safeArea`, `mirrorPolicy`), add canonical Stage 7b (`CAPTURE_SCREEN_NODES`), lower `overlay` & `captureScreenRect` into `CompiledScreenComposition`, fix `SS-08` (`asset` intrinsic dims) & `SS-10` (recording aspect blit). | Pure JVM geometry tests across 9:16, 20:9, 4:3, 16:9 landscape, front/rear cameras, and resolution scaling; zero-regression tests for `sheru_bhai_chai`, `corporate_orange_billu`, and legacy R2 `overlay` packages. |
| **Phase 3: `compose.screenSpace@1` + `ExecutionPlan` + Still Parity** | Add `compose.screenSpace@1` & `lifecycle.faceIndependent@1` to `CapabilityRegistry`, `PackageValidator`, `Compiler`, and `ExecutionPlanBinder` (`SS-01`, `SS-03`); unify `OffscreenRenderer` CPU fallback (`SS-02`) and `StillPipeline` no-face policy (`SS-06`). | End-to-end tests: `xfilter/4` package combining `prePost` + `post` (LUT/blur/vignette) + `postPost` capture frame + `displayOnly` HUD + `behaviors` across Preview, Video, Still EGL, Still CPU fallback, with and without faces; on-device visual & frame-pacing verification on low-end GPU. |
