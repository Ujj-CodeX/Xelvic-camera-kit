# Xelvic Camera Kit — Rendering Path Selection Audit (Path A vs Path B)

**Audit Scope:** Read-only code audit of rendering path selection (`PATH:A` / `TRANSPARENT_OVERLAY` vs `PATH:B` / `SINGLE_SCENE_GL`), UI toggle & displayed telemetry, default startup selection, select/deselect & auto-promotion behaviour, end-to-end call flow to the rendering entry point, architectural pipeline independence, and fallback behaviour.  
**Constraint:** No source code was modified.

---

## 1. Executive Verdict

1. **No, the engine does NOT have two independent rendering pipelines.**
   `Path A` (`CompositionMode.TRANSPARENT_OVERLAY`) and `Path B` (`CompositionMode.SINGLE_SCENE_GL`) are **two composition/input modes of one unified OpenGL ES 3.0 rendering pipeline** (`BaseCompositionSurface` -> `SceneEvaluator` -> `RenderGraph` 9-stage `PassGraph`).
   Both modes share the exact same `XelvicGlSurfaceView` (`GLSurfaceView`), the exact same `RenderGraph` instance (`XelvicGlSurfaceView.renderGraph`), the exact same `SceneEvaluator` (`XelvicGlSurfaceView.evaluator`), and the exact same shader/pass renderers.
2. **Which path actually executes at runtime by default?**
   **`Path B` (`CompositionMode.SINGLE_SCENE_GL`) executes at runtime on startup.**
   Although internal engine classes (`CameraController`, `XelvicGlSurfaceView`, `LatencyProbe`, `OffsetTestHarness`) construct with `TRANSPARENT_OVERLAY` (`"A"`) as their field defaults, `CameraScreen` initializes its Compose state `pathMode` to `CompositionMode.SINGLE_SCENE_GL` (`CameraScreen.kt:296`) and immediately pushes `SINGLE_SCENE_GL` down into both `XelvicGlSurfaceView` and `CameraController` during `AndroidView.factory` (`CameraScreen.kt:575, 612`).
3. **Where Path A and Path B actually differ:**
   - **CameraX `Preview` surface routing (`CameraController`):**
     - `Path A`: CameraX `Preview` writes directly to `PreviewView.surfaceProvider` (hardware `SurfaceView` at Z-layer `-2`); `XelvicGlSurfaceView` (at `ZOrderMediaOverlay`, Z-layer `-1`) clears FBO `0` to transparent `(0, 0, 0, 0)` and composites AR/3D effects on top.
     - `Path B`: CameraX `Preview` writes into `SurfaceTextureCameraInputSurface.createSurfaceProvider(...)` (`EXTERNAL_OES` texture); `SingleSceneCompositionSurface` renders Pass 1 camera background + Passes 2–8 into an offscreen `sceneFbo`, then blits/draws `sceneColorTex` to FBO `0` (and optionally to `VideoRecorderPipeline`).
   - **Landmark-to-view transform (`CameraController` analyzer):** `Path A` attempts `CoordinateTransform(analysisOutTransform, previewOutTransform)` first; `Path B` uses `FacePoseAdapter.computeManualFillCenterImageToViewTransform(...)` to match `CameraInputSurface.computeSingleOwnerInputMatrix(...)`.
   - **`post` node handling (`BaseCompositionSurface.renderFrame`):** `Path A` forcibly hides `node.type == "post"` nodes (`isNodeVisible[i] = false`); `Path B` executes `post` nodes and keeps global `post`/`overlay` nodes active even when no face is tracked.

---

## 2. Exact Files & Classes Involved

| Layer | File | Key Class / Composable / Symbol | Role |
|---|---|---|---|
| **App Entry** | `xelvic/app/src/main/java/com/example/MainActivity.kt` | `MainActivity` | Initializes `FilterRepository` and mounts `CameraScreen`. |
| **UI & Toggle** | `xelvic/app/src/main/java/com/example/ui/CameraScreen.kt` | `CameraScreen`, `DebugHudCard` | Owns Compose `pathMode` state (`SINGLE_SCENE_GL` default), renders `"PATH:A"` / `"PATH:B"` toggle button, `"Needs camera scene"` badge, and HUD card; auto-promotes `pathMode` for `post`/`recolor`/`eyeColor` filters. |
| **Filter State** | `xelvic/app/src/main/java/com/example/repository/FilterRepository.kt` | `FilterRepository` | Manages `activeEffect` & `selectedFilterId` (`selectFilter` / `deselectFilter`). Defaults to `sunflower_forehead` (or first filter). Does not directly mutate `pathMode`. |
| **Camera & Session** | `xelvic/app/src/main/java/com/example/camera/CameraController.kt` | `CameraController` | Owns `pathMode`, `cameraInputSurface`, CameraX `Preview` / `ImageAnalysis` / `ImageCapture` binding, `setPathMode()`, and recording auto-switch (`startVideoRecording` / `stopVideoRecording`). |
| **Camera OES Input** | `xelvic/app/src/main/java/com/example/engine/capture/CameraInputSurface.kt` | `CameraInputSurface`, `SurfaceTextureCameraInputSurface` | Provides `Preview.SurfaceProvider` backed by a detached `SurfaceTexture` -> `GL_TEXTURE_EXTERNAL_OES` + `FrameRing` + single-owner `uTexMatrix` (`mirrorH`, `cropCenter`, `rotationDegrees`) for `Path B`. |
| **GL View / Renderer** | `xelvic/app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt` | `XelvicGlSurfaceView` | `GLSurfaceView.Renderer` at `ZOrderMediaOverlay` (`RENDERMODE_CONTINUOUSLY`). Owns single `RenderGraph`, `SceneEvaluator`, `transparentOverlaySurface`, `singleSceneSurface`, and active `compositionSurface`. |
| **Composition Surfaces** | `xelvic/app/src/main/java/com/example/engine/render/CompositionSurface.kt` | `CompositionMode`, `CompositionSurface`, `BaseCompositionSurface`, `TransparentOverlayCompositionSurface`, `SingleSceneCompositionSurface`, `OffsetTestHarness` | Implements shared `BaseCompositionSurface.renderFrame()` and the two Pass 1 / post-graph surface wrappers + `OffsetTestHarness.selectCompositionMode()`. |
| **Core Render Pipeline** | `xelvic/app/src/main/java/com/example/engine/render/RenderGraph.kt` | `RenderGraph` | Single 9-stage `PassGraph` execution engine (`CAMERA_FRAME` -> `CAMERA_PIXEL_PASSES` -> `CLEAR_DEPTH` -> `OCCLUDERS` -> `OPAQUE_NODES` -> `TRANSPARENT_NODES` -> `POST_NODES` -> `OVERLAY_NODES` -> `FINAL_OUTPUT`). |
| **Post / Recolor Passes** | `xelvic/app/src/main/java/com/example/engine/render/PostRenderer.kt`, `RecolorPass.kt` | `PostRenderer`, `RecolorPass` | Fullscreen post effects (ping-ponging against `sceneFbo` in `Path B`) and region recoloring (sampling `cameraTextureId` or `captureCurrentFramebufferToTex` from `sceneFbo`). |
| **HUD & Telemetry** | `xelvic/app/src/main/java/com/example/engine/debug/LatencyProbe.kt`, `DebugOverlay.kt` | `LatencyProbe`, `DebugOverlay` | Stores `pathModeLabel` (`"A"`/`"B"`) and `cameraTextureOk`, formatted into `cachedCameraLine` and `cachedCountersLine`. |
| **Video / Photo (Side Paths)** | `xelvic/app/src/main/java/com/example/engine/capture/VideoRecorderPipeline.kt`, `xelvic/app/src/main/java/com/example/engine/photo/StillPipeline.kt`, `OffscreenRenderer.kt` | `VideoRecorderPipeline`, `StillPipeline`, `OffscreenRenderer` | Video recording blits `SingleSceneCompositionSurface.sceneFbo`. Still photo capture runs separately via `ImageCapture` + `StillPipeline` + `OffscreenRenderer` (own EGL context / CPU fallback), independent of live preview `pathMode`. |

---

## 3. UI Button, Displayed Path Info & Default Selection

### 3.1 Default Selection (`Path B` at Runtime vs `Path A` in Engine Defaults)

There is an asymmetry between engine field defaults and the UI root default:

1. **Engine field defaults (`PATH:A` / `TRANSPARENT_OVERLAY`):**
   - `CameraController.pathMode`: `CompositionMode.TRANSPARENT_OVERLAY` (`CameraController.kt:182`)
   - `XelvicGlSurfaceView.requestedPathMode`: `CompositionMode.TRANSPARENT_OVERLAY` (`XelvicGlSurfaceView.kt:149`)
   - `XelvicGlSurfaceView.compositionSurface`: `transparentOverlaySurface` (`XelvicGlSurfaceView.kt:153`)
   - `LatencyProbe.pathModeLabel`: `"A"` (`LatencyProbe.kt:271`)
2. **UI state default (`PATH:B` / `SINGLE_SCENE_GL`):**
   - `CameraScreen.kt:296`:
     ```kotlin
     var pathMode by remember { mutableStateOf(com.example.engine.render.CompositionMode.SINGLE_SCENE_GL) }
     ```
   - During `AndroidView.factory` (`CameraScreen.kt:569-616`), `CameraScreen` immediately propagates `pathMode` (`SINGLE_SCENE_GL`):
     1. `glView.bindCameraInputSurface(cameraController.cameraInputSurface)` (`CameraScreen.kt:574`) — assigns `singleSceneSurface.cameraInputSurface`.
     2. `glView.setRequestedPathMode(pathMode)` (`CameraScreen.kt:575`) — sets `requestedPathMode = SINGLE_SCENE_GL`, `latencyProbe.pathModeLabel = "B"`, and calls `updateCompositionModeForCurrentState()`, which sees `singleSceneSurface.cameraInputSurface != null` and switches `compositionSurface = singleSceneSurface` (`XelvicGlSurfaceView.kt:214-232, 480-506`).
     3. `cameraController.setPathMode(pathMode, preview, glView)` (`CameraScreen.kt:612`) — sets `CameraController.pathMode = SINGLE_SCENE_GL`, `cameraSession.latencyProbe.pathModeLabel = "B"`, updates `cameraInputSurface` options (`cropCenter = true`, `mirrorH`, viewport size). (`cameraController.preview` is still `null` at this line because `start()` is async.)
     4. `cameraController.start(preview)` (`CameraScreen.kt:613`) — once `ProcessCameraProvider.getInstance(context)` completes on the main executor, `bindCamera(preview)` (`CameraController.kt:587-593`) checks `if (pathMode == CompositionMode.SINGLE_SCENE_GL)` and sets `builtPreview.surfaceProvider = cameraInputSurface.createSurfaceProvider(...)`.

**Result:** At runtime, the app boots directly into **`Path B` (`SINGLE_SCENE_GL`)**.

### 3.2 UI Button (`path_mode_debug_toggle`) & Click Handler

The path toggle pill is inside the debug toggle `FlowRow` (shown when the Info/Debug icon `debug_info_toggle_button` is toggled on, `CameraScreen.kt:704-760`):

- **Location:** `CameraScreen.kt:1034-1068` (`Modifier.testTag("path_mode_debug_toggle")`).
- **Stale comment:** Line 1034 still reads `// 10. Path Mode toggle (PATH:A default vs PATH:B single-scene GL)`, even though line 296 defaults to `SINGLE_SCENE_GL` (`PATH:B`).
- **Visual state:**
  - `SINGLE_SCENE_GL`: Sky blue (`Color(0xFF0EA5E9).copy(alpha = 0.88f)`), text `"PATH:B"`.
  - `TRANSPARENT_OVERLAY`: Slate (`Color(0xFF475569).copy(alpha = 0.88f)`), text `"PATH:A"`.
- **Click handler (`CameraScreen.kt:1044-1059`):**
  1. Computes `next`: toggles `TRANSPARENT_OVERLAY` <-> `SINGLE_SCENE_GL`.
  2. Mutates Compose state `pathMode = next`.
  3. Calls `cameraController.setPathMode(next, previewViewRef, glSurfaceView)`.
  4. Calls `debugOverlay.refreshCachedHudStringsIfNeeded(..., force = true)` and increments `hudTextRevision = debugOverlay.hudTextRevision`.

### 3.3 Displayed Path Information

Path status is surfaced in **three** places in the UI/HUD:

1. **Toggle button text (`CameraScreen.kt:1061-1067`):** `"PATH:B"` or `"PATH:A"` (driven directly by Compose `pathMode`).
2. **Debug HUD Card (`DebugOverlay.kt:768-771, 917-918`, rendered in `DebugHudCard` at `CameraScreen.kt:1459-1690`):**
   - **Projection section (`cachedCameraLine`):**
     `"Camera: $cam • PATH:$pathLabel • cam texture: $camTexStatus • Transform: $rotLabel • Tier $tier"`
   - **Latency section (`cachedCountersLine`):**
     `"... • PATH:$pathLabel • cam texture: $camTexStatus • preview: ${previewFpsStr}fps"`
   - `pathLabel` reads `latencyProbe.pathModeLabel.ifEmpty { "A" }`, which `XelvicGlSurfaceView.onDrawFrame` (`XelvicGlSurfaceView.kt:829-830`) continuously synchronizes from the **actual active** `compositionSurface.mode` (`"B"` if `SINGLE_SCENE_GL`, else `"A"`).
   - `camTexStatus` reads `latencyProbe.cameraTextureOk` (`"OK"` vs `"missing"`), updated from `singleSceneSurface.isCameraTextureOk` in `XelvicGlSurfaceView.onDrawFrame` (`XelvicGlSurfaceView.kt:828`) and `CameraInputSurface` frame notifications (`CameraController.kt:214-217`).
3. **Warning badge (`needs_camera_scene_badge`, `CameraScreen.kt:1172-1208`):**
   - Displays `"Needs camera scene (post active in photo)"` above the filter carousel when `activeEffect` has a `"post"` node, `pathMode == TRANSPARENT_OVERLAY`, and `glSurfaceView?.isPostSkippedInLivePreview(effect) == true` (`XelvicGlSurfaceView.kt:165-169`).

---

## 4. Select / Deselect Behaviour

### 4.1 Selecting vs Deselecting `Path B` via the Path Toggle Button

#### Deselecting `Path B` (Clicking `"PATH:B"` -> `"PATH:A"` / `TRANSPARENT_OVERLAY`)
1. `CameraScreen` sets `pathMode = TRANSPARENT_OVERLAY` and calls `cameraController.setPathMode(TRANSPARENT_OVERLAY, previewViewRef, glSurfaceView)`.
2. `CameraController.setPathMode` (`CameraController.kt:455-485`):
   - Sets `this.pathMode = TRANSPARENT_OVERLAY` and `cameraSession.latencyProbe.pathModeLabel = "A"`.
   - Calls `glView?.bindCameraInputSurface(cameraInputSurface)` and `glView?.setRequestedPathMode(TRANSPARENT_OVERLAY)`.
   - Switches CameraX `activePreview.surfaceProvider = previewView.surfaceProvider` (`CameraController.kt:479-481`), redirecting camera frames directly to `PreviewView`'s `SurfaceView` (layer `-2`).
3. `XelvicGlSurfaceView.setRequestedPathMode(TRANSPARENT_OVERLAY)` (`XelvicGlSurfaceView.kt:171-176`) calls `updateCompositionModeForCurrentState()` (`XelvicGlSurfaceView.kt:211-233`):
   - Because `requestedPathMode` is `TRANSPARENT_OVERLAY` and `recordingNow` is `false`, it enters the `else` branch.
   - `hasExplicitDirectInput` (`singleSceneSurface.cameraTextureId != 0 && singleSceneSurface.cameraInputSurface == null`) evaluates to **`false`** because `singleSceneSurface.cameraInputSurface` is bound (`!= null`).
   - Calls `OffsetTestHarness.selectCompositionMode(..., hasCameraSceneInput = false)` (`CompositionSurface.kt:1382-1404`), which immediately returns `CompositionMode.TRANSPARENT_OVERLAY`.
   - Calls `setCompositionMode(TRANSPARENT_OVERLAY)` (`XelvicGlSurfaceView.kt:480-506`), switching `compositionSurface = transparentOverlaySurface` and `latencyProbe.pathModeLabel = "A"`.
4. **Effect-dependent behaviour after deselecting `Path B`:**
   - **If a `"post"` filter was already active when switching `B -> A`:** `LaunchedEffect(activeEffect, ...)` (`CameraScreen.kt:496-517`) is **not** keyed on `pathMode`, so it does **not** force `Path B` back on immediately. Instead, `BaseCompositionSurface.renderFrame` (`CompositionSurface.kt:389-395`) sets `sceneEvaluator.isNodeVisible[i] = false` for `node.type == "post"`, and `needs_camera_scene_badge` becomes visible. *(Note: `"recolor"` and `"eyeColor"` nodes are NOT suppressed in lines 389-395—only `"post"` nodes are suppressed.)*
   - **If the user later selects a filter containing `"post"`, `"recolor"`, or `"eyeColor"`:** `LaunchedEffect(activeEffect, ...)` re-runs (`CameraScreen.kt:502-516`), sees `needsSingleSceneGl == true` and `pathMode != SINGLE_SCENE_GL`, and **automatically re-selects `Path B`** (`pathMode = SINGLE_SCENE_GL` + `cameraController.setPathMode(SINGLE_SCENE_GL, ...)`).
   - **If video recording starts:** `CameraController.startVideoRecording` (`CameraController.kt:507-512`) saves `pathModeBeforeRecording = TRANSPARENT_OVERLAY` and switches to `SINGLE_SCENE_GL`; `stopVideoRecording` (`CameraController.kt:539-543`) restores `TRANSPARENT_OVERLAY` afterward.
5. **Observed telemetry quirk on `B -> A`:** `SingleSceneCompositionSurface.isCameraTextureOk` checks `(cameraInputSurface != null && cameraInputSurface!!.hasValidFrame) || ...` (`CompositionSurface.kt:615-618`). Because `SurfaceTextureCameraInputSurface.frameRing.recordedFrameCount` is not reset when switching to `Path A`, `cam texture: OK` continues to display `"OK"` in the HUD after switching from `PATH:B` to `PATH:A` (unlike cold start in `Path A` where `hasValidFrame` would be `false`).

#### Re-selecting `Path B` (Clicking `"PATH:A"` -> `"PATH:B"` / `SINGLE_SCENE_GL`)
1. `CameraScreen` sets `pathMode = SINGLE_SCENE_GL` and calls `cameraController.setPathMode(SINGLE_SCENE_GL, previewViewRef, glSurfaceView)`.
2. `CameraController.setPathMode`:
   - Sets `this.pathMode = SINGLE_SCENE_GL`, updates `cameraInputSurface.options`, binds `cameraInputSurface`, calls `glView?.setRequestedPathMode(SINGLE_SCENE_GL)`, and sets `activePreview.surfaceProvider = cameraInputSurface.createSurfaceProvider(...)` (`CameraController.kt:476-478`).
   - Keeps `previewView.visibility = View.VISIBLE` (`CameraController.kt:475`) so `PreviewView` remains underneath `XelvicGlSurfaceView`.
3. `XelvicGlSurfaceView.setRequestedPathMode(SINGLE_SCENE_GL)` -> `updateCompositionModeForCurrentState()` sees `singleSceneSurface.cameraInputSurface != null` -> `setCompositionMode(SINGLE_SCENE_GL)` switches `compositionSurface = singleSceneSurface`.

### 4.2 Filter Carousel Select / Deselect (`Normal` vs Filter Item)

- **Selecting `"Normal"` (deselecting active filter):** `CameraScreen.kt:1220-1227` calls `filterRepository.deselectFilter()` (`FilterRepository.kt:239-243`), setting `_activeEffect.value = null` and `_selectedFilterId.value = null`.
  - It does **not** change `pathMode` and does **not** restart CameraX or `MediaPipeFaceGeometryProvider`.
  - In `XelvicGlSurfaceView.onDrawFrame` (`XelvicGlSurfaceView.kt:788-805`), `compositionSurface.activeEffect = null`, and `compositionSurface.renderFrame(...)` still runs:
    - In `Path B`: Pass 1 draws the live camera OES texture into `sceneFbo`, skips `RenderGraph.render(...)` (draining pending GL deletions & 1 texture upload), and `onAfterRenderGraph` draws `sceneColorTex` to FBO `0`.
    - In `Path A`: Pass 1 clears the overlay to `(0, 0, 0, 0)` so `PreviewView` is visible, and skips `RenderGraph.render(...)`.
- **Selecting a Filter:** `CameraScreen.kt:1230-1237` calls `filterRepository.selectFilter(filter.id)` (`FilterRepository.kt:196-237`), updating `activeEffect`, which flows to `glSurfaceView?.activeEffect = activeEffect` (`CameraScreen.kt:497, 619`) and triggers `LaunchedEffect(activeEffect, ...)` (`CameraScreen.kt:496-517`).

---

## 5. End-to-End Call Flow to the Actual Rendering Entry Point

### 5.1 Live Preview Rendering Call Flow

```text
MainActivity.onCreate() [MainActivity.kt:33]
 └─ CameraScreen(filterRepository) [CameraScreen.kt:253]
     ├─ state: pathMode = CompositionMode.SINGLE_SCENE_GL [CameraScreen.kt:296]
     ├─ AndroidView.factory [CameraScreen.kt:535-617]
     │   ├─ PreviewView(PERFORMANCE, layer -2) [CameraScreen.kt:538-546]
     │   ├─ XelvicGlSurfaceView(ZOrderMediaOverlay, layer -1, RENDERMODE_CONTINUOUSLY) [CameraScreen.kt:569, XelvicGlSurfaceView.kt:291-295]
     │   │   ├─ bindCameraInputSurface(cameraController.cameraInputSurface) [CameraScreen.kt:574]
     │   │   └─ setRequestedPathMode(SINGLE_SCENE_GL) -> compositionSurface = singleSceneSurface [CameraScreen.kt:575, XelvicGlSurfaceView.kt:171-233]
     │   ├─ cameraController.setPathMode(SINGLE_SCENE_GL, preview, glView) [CameraScreen.kt:612]
     │   └─ cameraController.start(preview) -> bindCamera(preview) [CameraScreen.kt:613, CameraController.kt:283, 549]
     │       ├─ if (pathMode == SINGLE_SCENE_GL): builtPreview.surfaceProvider = cameraInputSurface.createSurfaceProvider(...) [CameraController.kt:587-589]
     │       └─ else (TRANSPARENT_OVERLAY):       builtPreview.surfaceProvider = previewView.surfaceProvider [CameraController.kt:591]
     │
     └─ User Click on "PATH:B" / "PATH:A" [CameraScreen.kt:1044-1059]
         └─ cameraController.setPathMode(next, previewViewRef, glSurfaceView) [CameraController.kt:455]
             ├─ Swap CameraX Preview.surfaceProvider <-> cameraInputSurface / previewView [CameraController.kt:476-481]
             └─ glView.setRequestedPathMode(next) -> setCompositionMode(effectiveMode) [XelvicGlSurfaceView.kt:171, 480]
                 └─ compositionSurface = singleSceneSurface OR transparentOverlaySurface [XelvicGlSurfaceView.kt:491-503]

GL Thread (Continuous VSync Loop):
XelvicGlSurfaceView.onDrawFrame(gl) [XelvicGlSurfaceView.kt:695]
 └─ compositionSurface.renderFrame(faceState, dtSec, renderTimeSec, nowMs, governor) [XelvicGlSurfaceView.kt:781 / 798]
     └─ BaseCompositionSurface.renderFrame(...) [CompositionSurface.kt:331-448]  <-- SHARED ENTRY POINT
         ├─ 1. ensureGlResourcesOnGlThread() [CompositionSurface.kt:342]
         ├─ 2. executePass1Background(effectiveFaceState) [CompositionSurface.kt:354]
         │     ├─ [Path A: TransparentOverlayCompositionSurface] glClearColor(0,0,0,0) + glClear(COLOR_BUFFER_BIT) on FBO 0 [CompositionSurface.kt:478-484]
         │     └─ [Path B: SingleSceneCompositionSurface]
         │           ├─ inputSurface.readFrame() -> st.updateTexImage() + single-owner texMatrix [CompositionSurface.kt:933, CameraInputSurface.kt:488-516]
         │           ├─ bind sceneFbo, clear (0,0,0,1), draw OES/2D camera quad [CompositionSurface.kt:955-999]
         ├─ 3. effect.signalBus.evaluate(...) [CompositionSurface.kt:371]
         ├─ 4. effect.behaviorRunner.step(...) [CompositionSurface.kt:374]
         ├─ 5. sceneEvaluator.evaluate(...) [CompositionSurface.kt:385]
         ├─ 6. Mode-specific visibility filter [CompositionSurface.kt:389-423]
         │     ├─ [Path A] Hide all node.type == "post" [CompositionSurface.kt:389-395]
         │     └─ [Path B] Keep global post & overlay visible when !faceState.isVisible [CompositionSurface.kt:396-423]
         ├─ 7. renderGraph.render(...) [CompositionSurface.kt:432]  <-- SINGLE UNIFIED 9-STAGE PIPELINE
         │     └─ PassGraph stages: CAMERA_FRAME -> CAMERA_PIXEL_PASSES -> CLEAR_DEPTH -> OCCLUDERS -> OPAQUE_NODES -> TRANSPARENT_NODES -> POST_NODES -> OVERLAY_NODES -> FINAL_OUTPUT [RenderGraph.kt:322-822]
         └─ 8. onAfterRenderGraph(...) [CompositionSurface.kt:441 / 446]
               ├─ [Path A] No-op (already drew directly onto default FBO 0)
               └─ [Path B: SingleSceneCompositionSurface] [CompositionSurface.kt:1002-1074]
                     ├─ Bind FBO 0; if waitingForFirstOesFrame -> glClear(0,0,0,0); else draw sceneColorTex to FBO 0
                     └─ If VideoRecorderPipeline.RECORDING -> recorder.recordGlSceneFboFrame(sceneFbo, sceneColorTex, ...)
```

### 5.2 Still Photo & Offscreen Snapshot Entry Points (Separate from Live Path A/B)
- **Still Photo (`triggerPhotoCapture` -> `CameraController.capturePhoto` -> `StillPipeline.processStillPhoto`):** Captures via CameraX `ImageCapture` (or `previewView.bitmap` fallback), runs fresh still-image face detection, and renders through `OffscreenRenderer` (an independent `RenderGraph` + owned/shared EGL14 Pbuffer or deterministic CPU fallback). It does **not** go through `TransparentOverlayCompositionSurface` or `SingleSceneCompositionSurface`.
- **GL Overlay Snapshot (`XelvicGlSurfaceView.captureFilterBitmap` -> `renderAndReadOffscreenBitmap` at `XelvicGlSurfaceView.kt:859-972`):** Creates a temporary RGBA8/Depth16 FBO; if `compositionSurface.mode == SINGLE_SCENE_GL && singleSceneSurface.isCameraTextureOk`, draws the camera background first, then runs `evaluator.evaluate(...)` and `renderGraph.render(...)` before `glReadPixels`.

---

## 6. Architectural Assessment: Two Pipelines vs Modes of One Pipeline

**Conclusion:** Path A and Path B are **modes/configurations of a single rendering pipeline**, not two independent pipelines.

Evidence:
1. **Shared `RenderGraph` and `SceneEvaluator` (`XelvicGlSurfaceView.kt:128-136`):** Both `transparentOverlaySurface` and `singleSceneSurface` are constructed with the exact same `renderGraph` and `evaluator` objects.
2. **Shared `BaseCompositionSurface.renderFrame` (`CompositionSurface.kt:331-448`):** Signal evaluation, behavior stepping, transform/anchor evaluation, tier policy enforcement, and `renderGraph.render(...)` are identical code executed by both subclasses.
3. **Only two surface-specific hooks exist:**
   - `executePass1Background()` (clear transparent FBO 0 vs read OES frame & draw camera quad into `sceneFbo`)
   - `onAfterRenderGraph()` (no-op vs blit `sceneColorTex` to FBO 0 & submit `sceneFbo` to `VideoRecorderPipeline`)
4. **Legacy code note:** `com.example.legacy.StickerRenderer` (`StickerRenderer.kt:13`) is unused by either Path A or Path B (zero callers in `src/main`).

---

## 7. Fallback & Safety Behaviour Inventory

| Trigger / Condition | Fallback Behaviour | Location |
|---|---|---|
| **Path B requested before `cameraInputSurface` / camera scene input is bound** | `XelvicGlSurfaceView.updateCompositionModeForCurrentState()` and `setCompositionMode()` coerce `effectiveMode` to `CompositionMode.TRANSPARENT_OVERLAY` (`PATH:A`) so the `ZOrderMediaOverlay` surface does not clear to opaque black over `PreviewView`. | `XelvicGlSurfaceView.kt:214-219, 483-489` |
| **Path B active while waiting for first CameraX OES frame** | `SingleSceneCompositionSurface.onAfterRenderGraph()` checks `waitingForFirstOesFrame` (`cameraInputSurface != null && !hasValidFrame && cameraFrameBitmap == null`) and clears FBO `0` to transparent `(0,0,0,0)` so `PreviewView` underneath remains visible until the first camera texture frame arrives. | `CompositionSurface.kt:1007-1012` |
| **User switches to `Path A` while a `post` filter is active** | `BaseCompositionSurface.renderFrame()` hides `node.type == "post"` nodes (`sceneEvaluator.isNodeVisible[i] = false`) because `Path A` cannot read `PreviewView`'s hardware surface; `CameraScreen` shows `"Needs camera scene (post active in photo)"` (`needs_camera_scene_badge`). Still photos still apply `post` via `StillPipeline`. | `CompositionSurface.kt:389-395`, `CameraScreen.kt:1173-1207`, `XelvicGlSurfaceView.kt:165-169` |
| **User selects a `post` / `recolor` / `eyeColor` filter while in `Path A`** | `LaunchedEffect(activeEffect, ...)` automatically switches `pathMode` to `SINGLE_SCENE_GL` (`Path B`). | `CameraScreen.kt:502-516` |
| **Video recording started while in `Path A`** | `CameraController.startVideoRecording()` saves `pathModeBeforeRecording` and forces `SINGLE_SCENE_GL` (`Path B`) so `sceneFbo` receives camera + AR + Beauty; `stopVideoRecording()` restores the prior `pathMode`. If recording fails to start, it restores immediately. | `CameraController.kt:507-544`, `XelvicGlSurfaceView.kt:183-201` |
| **Analyzer `CoordinateTransform` unavailable (or `Path B` active)** | `CameraController.bindCamera` skips `CoordinateTransform` in `Path B` (or catches exceptions in `Path A`) and falls back to `FacePoseAdapter.computeManualFillCenterImageToViewTransform(...)`. | `CameraController.kt:665-692` |
| **Offset Test Harness (`OffsetTestHarness`)** | When `requestedPathMode == TRANSPARENT_OVERLAY`, `updateCompositionModeForCurrentState()` consults `OffsetTestHarness.selectCompositionMode(...)`. However, in normal `CameraScreen` usage `singleSceneSurface.cameraInputSurface != null`, so `hasExplicitDirectInput` is `false` and `hasCameraSceneInput` is `false` (unless recording), meaning `OffsetTestHarness` always resolves to `TRANSPARENT_OVERLAY` when `Path A` is explicitly requested. | `XelvicGlSurfaceView.kt:221-228`, `CompositionSurface.kt:1382-1404` |
| **`RecolorPass` with `cameraTextureId == 0` in `Path B`** | Copies the current bound framebuffer (`sceneFbo` after Pass 1) via `glCopyTexSubImage2D` in `captureCurrentFramebufferToTex(...)` so luminance-preserving recoloring reads real camera pixels. | `RecolorPass.kt:990-995, 1095-1134` |
| **`PostRenderer` when `targetFbo == 0` or `pingPongFbo == 0`** | `canPingPongDirect` is `false`; `drawGlPostNode` falls back to `glCopyTexSubImage2D` from the current framebuffer (only valid when `sceneFbo != 0` in `Path B` or offscreen FBO). | `PostRenderer.kt:1459, 1568-1580, 1835-1844` |
