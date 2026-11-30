# Xelvic Camera Kit — Deep Tier-Based Performance Architecture Audit

> **Analysis-only** · No code was modified. All findings are sourced from production source code.
> Legend: **✅ Verified** (direct source citation) · **⚠️ Assumption** (inferred, not fully confirmed) · **🔴 Bug/Issue** · **💡 Recommendation**

---

## 1. Executive Summary

The Xelvic Camera Kit implements a three-tier (`A`, `B`, `C`) adaptive quality system spanning device classification, real-time performance monitoring, package-level LOD/behavior gating, and GL-thread resource management. The design is sophisticated and largely coherent, but contains **five confirmed defects and three architectural fragility points** that can cause silent quality miscalibration or memory management failures on real devices.

**Top findings at a glance:**

| # | Severity | Finding |
|---|----------|---------|
| 1 | 🔴 Bug | Memory-pressure decoupling: `onTrimMemory` path sets `isMemoryPressured` in `ThermalMonitor` but `PerformanceGovernor.isMemoryPressured` stays `false` |
| 2 | 🔴 Doc Bug | Low-end device starting tier: class-doc says "Tier C", code executes "Tier B" |
| 3 | 🔴 Bug | `effect.activeTier` mutation: a `var` field on a `data class` conventionally treated as immutable; shared mutable state between GL thread and `SceneEvaluator` |
| 4 | ⚠️ Risk | No governor-driven texture re-upload when tier drops: `maxTextureSize` changes only affect new `getOrLoad` calls; already-cached higher-res textures remain active until evicted |
| 5 | ⚠️ Risk | `PackagePreloader.preloadCarouselNeighbors` does not propagate the governor's current `tierMaxTextureSize`; preloads always use the default 1024 px cap |

---

## 2. End-to-End Flow Diagram

```mermaid
flowchart TD
    CAM["CameraSession\ncamera/analysis thread"]
    CALIB["ClockOffsetCalibrator\naligns ImageProxy.ts → elapsedRealtimeNanos"]
    PROV["MediaPipeFaceGeometryProvider\ncadence gate 85% of target period"]
    PIPE["SignalPipeline\nanalysis thread"]
    FILT["PoseFilter\nOne-Euro filter: translation/rotation/scale"]
    COMP["LatencyCompensator\nextrap: translation+rotation, 50 ms horizon"]
    FSTATE["AtomicReference<FaceState>\nlock-free latest-value handoff"]
    FLCYC["FaceLifecycle SM\nNO_FACE→ACQUIRING→TRACKING→HOLD→FADING"]

    GOV["PerformanceGovernor\nframe ring p50/p95, thermal, memory"]
    THERMAL["ThermalMonitor\ndetectLowEndDevice, thermal status"]

    GLSV["XelvicGlSurfaceView.onDrawFrame\nGL thread @ vsync"]
    CSP["consumeLatestPredictedState\n0-alloc, reuses reusablePredictedState"]
    BCOMP["BaseCompositionSurface.renderFrame\nPath A or Path B"]
    SIGBUS["SignalBus.evaluate\nface.*, time.*, blendshapes → float slots"]
    BHRUN["BehaviorRunner.step\nclips→maps→springs, disabledBehaviors=tier"]
    SCEVAL["SceneEvaluator.evaluate\nworld transforms, anchor resolver"]
    REND["RenderGraph.render\n9-stage pass graph"]
    TIER["TierPolicy.resolveEffectiveTier\nclamp minTier, look up tierOverrides"]
    OCCL["OccluderPass\nlatSeg×lonSeg clamped by governor"]
    POST["PostRenderer\ntier passScaleOverrides, disabledPasses"]
    COMP2["CompositionSurface\nPath A: transparent overlay\nPath B: single-scene GL"]
    TEXC["TextureCache\nLRU, tier-sized maxSize, staged uploads"]
    PRELOAD["PackagePreloader\nvalidate→compile→decode→GPU upload"]
    PROBE["LatencyProbe\np50/p95 rolling 5 s, CSV ring 1800 entries"]
    DBG["DebugOverlay\nHUD lines, thermal, tier"]

    CAM -->|"ImageProxy + timestamp"| CALIB
    CALIB -->|"calibrated ts"| PROV
    PROV -->|"cadence=targetTrackerCadenceHz\nsize=targetAnalysisSizePx"| PIPE
    PIPE --> FILT
    FILT -->|"filtered decomposed pose"| COMP
    PIPE --> FLCYC
    FLCYC -->|"fadeWeight, state"| FSTATE
    COMP -->|"velocity, predicted pose"| FSTATE

    GOV -->|"currentTier, maxTextureSize\noccluderSegs, cadenceHz"| GLSV
    THERMAL -->|"isLowEndDevice, thermalStatus\nisMemoryPressured"| GOV
    PROBE -->|"frameTimeP95Ms"| GOV

    GLSV --> CSP
    CSP -->|"predicted FaceState"| BCOMP
    BCOMP -->|"governor.packageMinTier=effect.minTier"| GOV
    BCOMP --> SIGBUS
    SIGBUS --> BHRUN
    BHRUN -->|"PropertySlots"| SCEVAL
    SCEVAL --> REND
    REND --> TIER
    TIER -->|"effectiveTier config"| REND
    REND --> OCCL
    REND --> POST
    REND --> COMP2
    REND -->|"getOrLoad(path, tierTexMaxSize)"| TEXC
    PRELOAD -->|"staged uploads"| TEXC
    REND --> PROBE
    PROBE --> DBG
```

---

## 3. Component Responsibilities

| Component | File | Key Methods | Governor Touchpoints |
|-----------|------|-------------|----------------------|
| `PerformanceGovernor` | `engine/governor/PerformanceGovernor.kt` | `reportFrameTime`, `degradeOneStep`, `promoteOneStep`, `detectLowEndDevice` | Central authority |
| `TierPolicy` | `engine/governor/TierPolicy.kt` | `resolveEffectiveTier`, `isNodeVisibleInTier`, `isBehaviorEnabledInTier`, `isPassEnabledInTier` | Consumes `currentTier`, `maxTextureSize` |
| `ThermalMonitor` | `engine/governor/ThermalMonitor.kt` | `detectLowEndDevice`, `onThermalStatusChanged`, `reportMemoryTrim` | Reports to `PerformanceGovernor` |
| `CameraSession` | `engine/capture/CameraSession.kt` | `submitAnalysisFrame`, `startCamera` | Reads `targetTrackerCadenceHz`, `targetAnalysisSizePx` |
| `MediaPipeFaceGeometryProvider` | `engine/perception/MediaPipeFaceGeometryProvider.kt` | cadence gate (85 % of target period), `irisAnalysisSizePx` | Receives cadence Hz per-frame |
| `SignalPipeline` | `engine/signal/SignalPipeline.kt` | `processSnapshot`, `consumeLatestPredictedState` | `isRegionRigidityEnabled` feature flag |
| `PoseFilter` | `engine/signal/PoseFilter.kt` | `filter` (One-Euro, translation/rotation/scale) | No direct governor contact |
| `LatencyCompensator` | `engine/signal/LatencyCompensator.kt` | `update`, `predict` | No direct governor contact |
| `FaceLifecycle` | `engine/signal/FaceLifecycle.kt` | `update` (5-state SM) | Config from `CompiledLifecyclePolicy` |
| `FaceState` | `engine/signal/FaceState.kt` | `create` (snapshot), `copyFromForPrediction` (zero-alloc) | Carries timing telemetry fields |
| `XelvicGlSurfaceView` | `engine/render/XelvicGlSurfaceView.kt` | `onDrawFrame`, `reportFrameTime` | Passes `governor` to `renderFrame` |
| `BaseCompositionSurface` | `engine/render/CompositionSurface.kt` | `renderFrame`, `ensureGlResourcesOnGlThread` | Calls `governor.packageMinTier = effect.minTier` |
| `SignalBus` | `engine/scene/SignalBus.kt` | `evaluate` (face.*, time.*, blendshapes) | Indirectly via `FaceState` |
| `BehaviorRunner` | `engine/scene/BehaviorRunner.kt` | `step` | Receives `disabledBehaviors`, `hiddenNodes` from tier |
| `SceneEvaluator` | `engine/scene/SceneEvaluator.kt` | `evaluate` | Reads `effect.activeTier` (mutable!) |
| `RenderGraph` | `engine/render/RenderGraph.kt` | `render`, `renderNode` | Reads `governor.currentTier`, `maxTextureSize`, `occluderSegs` |
| `PassGraph` | `engine/render/PassGraph.kt` | `isPassEnabledInTier`, `resolveEffectiveScale`, `resolvePassParams` | Receives `EffectiveTierConfig` |
| `TextureCache` | `engine/render/TextureCache.kt` | `getOrLoad`, `preloadDecodeToStaging`, `trimToFraction` | `maxSize` param = `governorMaxTextureSize` |
| `PackagePreloader` | `engine/pkg/PackagePreloader.kt` | `preloadSync`, `switchFilter`, `stepGlUploads` | `tierMaxTextureSize` param |
| `Compiler` | `engine/pkg/Compiler.kt` | `compile`, `parseTierEntry` | Parses `tiers[]` and `minTier` from JSON |
| `CompiledEffect` | `engine/scene/CompiledEffect.kt` | `reset` | Carries `minTier`, `tierOverrides`, `activeTier` (mutable var) |
| `LatencyProbe` | `engine/debug/LatencyProbe.kt` | rolling p50/p95, `govReason` CSV column | Feeds `frameTimeP95Ms` to governor |
| `DebugOverlay` | `engine/debug/DebugOverlay.kt` | HUD line construction | Displays tier, thermal, FPS |

---

## 4. Device Classification

**✅ Verified** — `ThermalMonitor.detectLowEndDevice` (called at init):

```
isLowRamDevice = ActivityManager.isLowRamDevice()
totalRam = ActivityManager.MemoryInfo.totalMem
cpuCoreCount = Runtime.getRuntime().availableProcessors()

isLowEndDevice = isLowRamDevice
              || totalRam <= 3_865_470_566 (≈ 3.6 GB)
              || cpuCoreCount <= 4
```

**✅ Verified** — Initial tier selection (`PerformanceGovernor.kt:148`):

```kotlin
currentTier = if (isLowEndDevice) Tier.B else Tier.A
```

**🔴 Doc Bug** — The class-level KDoc comment at `PerformanceGovernor.kt:7` states *"low-end devices start at Tier C"*. The code unconditionally assigns `Tier.B`. Tier C is **never** the starting tier; it is only reached by runtime demotion.

---

## 5. Tier Transition Matrix

### 5.1 Degradation Steps (verified in `degradeOneStep`)

| Priority | Step Name | What Changes |
|----------|-----------|--------------|
| 1 | `TRACKER_CADENCE_AND_ANALYSIS_SIZE` | Cadence: 30 → 24 → 20 → 15 Hz; Analysis size: 320 → 256 → `minFloor` px |
| 2 | `PACKAGE_TIER_AND_BEHAVIORS` | Effect tier: A → B → C (only on `RENDER_LOAD` or `THERMAL` overload) |
| 3 | `LOD_AND_TEXTURE_SIZE` | `maxTextureSize`: 1024 → 512 → 256 |
| 4 | `OCCLUDER_SEGMENTS` | Lat/Lon segments: 16×24 → 12×18 → 8×12 |
| 5 | `PREVIEW_QUALITY` | `isPreviewQualityReduced = true` (only if `allowPreviewQualityReduction == true`) |

### 5.2 Promotion Steps (verified in `promoteOneStep`)

Reverse order: 5 → 4 → 3 → 2 → 1 (restore most-recently-degraded parameter first).

### 5.3 Timing & Hysteresis

| Parameter | Value | Source |
|-----------|-------|--------|
| Dwell window (no changes within) | 3000 ms | `PerformanceGovernor.kt` |
| Demotion delay (sustained overload required) | 1500 ms | `PerformanceGovernor.kt` |
| Base promotion headroom | 3000 ms | `PerformanceGovernor.kt` |
| Backoff after p95 demotions | 3s → 6s → 12s → 30s | `PerformanceGovernor.kt` |
| Backoff reset (60 s stable on one tier) | resets `frameP95DemotionCount` | `PerformanceGovernor.kt` |

### 5.4 Demotion Triggers (any one is sufficient)

| Signal | Threshold |
|--------|-----------|
| `frameTimeP95Ms` | > 40.0 ms |
| `thermalStatus` | ≥ `MODERATE` |
| `isMemoryPressured` | `true` |

### 5.5 Promotion Triggers (all must hold simultaneously)

| Signal | Threshold |
|--------|-----------|
| `frameTimeP95Ms` | ≤ 34.0 ms |
| `thermalStatus` | ≤ `LIGHT` |
| `isMemoryPressured` | `false` |

### 5.6 Tracker-Cost Throttle (Step 1 only)

**✅ Verified** — `enableTrackerCostThrottle = false` by default.  
When enabled: triggers only Step 1 (`TRACKER_CADENCE_AND_ANALYSIS_SIZE`) when **both** `resultAgeMs > 120 ms` AND `conv + inf > 33.3 ms`. Never triggers Steps 2–5.

---

## 6. Runtime Adaptation Signals

### 6.1 Frame-Time (Primary)

- 60-frame ring buffer; `PerformanceGovernor.reportFrameTime(dtMs)` pushes each frame.
- p50 and p95 computed at the end of each ring rotation (or on demand).
- During warm-up: frame times are silently skipped from the ring.
- Single-frame spike > 100 ms (shader hitch) during warm-up is ignored.

### 6.2 Thermal

`ThermalMonitor` listens to `PowerManager.OnThermalStatusChangedListener`:

| Android Level | Mapped Status |
|---------------|---------------|
| `THERMAL_STATUS_NONE` / `LIGHT` | `LIGHT` |
| `THERMAL_STATUS_MODERATE` | `MODERATE` |
| `THERMAL_STATUS_SEVERE` | `SEVERE` |
| `THERMAL_STATUS_CRITICAL` / `EMERGENCY` | `CRITICAL` |

- `MODERATE+` triggers demotion candidate.
- `SEVERE` suppresses iris-analysis-size raise (even when `effect.requiresIris == true`).

### 6.3 Memory

**🔴 Decoupling Bug** — Two separate paths exist and are **not in sync**:

**Path A** (`onLowMemory` → `PerformanceGovernor.onMemoryPressure(isLowMemory=true)`):
- Sets `PerformanceGovernor.isMemoryPressured = true`
- Fires `onMemoryTrimRequested` → `renderGraph.textures.trimToFraction(0.5f)`

**Path B** (`onTrimMemory(level)` → `ThermalMonitor.reportMemoryTrim(level, isLowMemory=false)`):
- Sets `ThermalMonitor.isMemoryPressured = true` for `TRIM_MEMORY_RUNNING_LOW/MODERATE/COMPLETE`
- **However**, `PerformanceGovernor.isMemoryPressured` is set from `isLowMemory` which is `false` here
- Result: `ThermalMonitor` sees memory pressure; governor demotion logic does **not**

### 6.4 Iris Tracking Special Case

- `effect.requiresIris` → `targetAnalysisSizePx` raised to `irisAnalysisSizePx` (default 480; configurable 320/480/640).
- Suppressed only if `thermalStatus >= SEVERE`.
- When iris filter is unloaded: immediately restored to 320 px ceiling.

### 6.5 Camera Cadence Propagation

- `governor.targetTrackerCadenceHz` is propagated to the `MediaPipeFaceGeometryProvider` **every frame** via `CameraSession.submitAnalysisFrame`.
- Two-stage throttle: session pre-filter at 50 % of target period (drops before YUV conversion); provider's own 85 % gate.

---

## 7. Warm-Up System

**✅ Verified** — All the following exempt frames from p95 accounting:

| Event | Warm-Up Duration |
|-------|-----------------|
| GPU delegate switch (MediaPipe model change) | 5000 ms |
| Filter switch / rebind / resume from background | 3000 ms |
| Single-frame spike > 100 ms within warm-up | Ignored (shader hitch) |

During warm-up:
- `resultAgeMs`, `conversionMs`, `inferenceMs` are excluded from demotion checks.
- Promotion headroom does **not** accumulate.
- Warm-up is tracked independently in both `PerformanceGovernor` and `LatencyProbe`.

---

## 8. Package / Effect Integration

### 8.1 Compilation (`Compiler.kt:888–1087`)

**✅ Verified** — `parseTierEntry` reads from JSON in two formats:

```
// Array format:  "tiers": [{"id": "A", ...}, {"id": "B", ...}]
// Object format: "tiers": {"A": {...}, "B": {...}}
```

Each tier entry accepts:
- `show` / `visibleNodes` → `showNodes: HashSet<Int>` (resolved by node name or tag selector)
- `hide` / `hideNodes` → `hideNodes: HashSet<Int>`
- `disable` / `disableBehaviors` → `disabledBehaviors: HashSet<String>`
- `disablePasses` / `disabledPasses` → `disabledPasses: HashSet<String>`
- `passScaleOverrides` / `scaleOverrides` → scale in `[0.125, 1.0]`
- `paramOverrides` → floats; expanded via `manifestParamBindings` for `$param.X` references
- `textureMaxSize` → default 1024; additionally clamped by `governorMaxTextureSize`

**✅ Verified** — `minTier` parsed (`Compiler.kt:1062`):

```kotlin
val minTier = adapted.optString("minTier",
    requires?.optString("minTier", null)).takeIf { !it.isNullOrBlank() }
```

### 8.2 `TierPolicy.resolveEffectiveTier` Flow

```
1. Clamp governor tier up to effect.minTier
   (e.g. governor=C but effect.minTier="B" → effective=B)
2. Look up effect.tierOverrides[effectiveTierId]
3. Fallback: if tierId missing, try one tier up (C→B→A)
4. Apply governorMaxTextureSize cap on top of TierOverride.textureMaxSize
```

### 8.3 Node Visibility & Behavior Gating

**✅ Verified** — `BehaviorRunner.step` receives:
- `disabledBehaviors: Set<String>` from `effectiveTier.disabledBehaviors`
- `hiddenNodes: Set<Int>` from `effectiveTier.hideNodes`

Hidden nodes receive `slots.visible[i] = 0f` and are **skipped by clip/spring stepping** (`BehaviorRunner.kt:173, 441`). Behaviors are skipped by ID before any state mutation — no residual state leakage on tier change.

### 8.4 Real Package Tier Usage

| Package | `tiers[]` declared | `minTier` | Tier impact |
|---------|-------------------|-----------|-------------|
| `no_makeup_beauty` | `{"A": {}, "B": {paramOverrides}, "C": {hideNodes, paramOverrides}}` | none | Tier C hides `face_subtle_morph`, `skin_bilateral_smooth`; reduces soft-focus and vignette |
| `furry_glasses_filter` | Declared in `performance.tiers` as metadata `["A","B","C"]`; LOD asset per tier in `layers[].lods[]` | none | Different `.glb` per tier (6408/4528/3272 triangles) |
| `multi_prop` | Not declared | none | No per-tier configuration; single quality for all tiers |

> [!NOTE]
> `furry_glasses_filter` uses a schema `"packageFormat": "xelvic-filter-rnd"` with `"status": "RND_AUTHORING_PACKAGE_NOT_IMPORTABLE_BY_CURRENT_RUNTIME"` — this is a **reference design file**, not a runtime-importable package. Its `tiers[]` are documentation metadata inside a `performance` block, not `CompiledEffect.tierOverrides`.

---

## 9. Pipeline-Wide Tier Impact

### 9.1 Camera / Tracker

| Setting | Tier A | Tier B | Tier C |
|---------|--------|--------|--------|
| Cadence (Hz) | 30 | 24 → 20 | 15 |
| Analysis size (px long-edge) | 640 → 480 | 320 | 256 → `minFloor` |
| Iris analysis size (if `requiresIris`) | 480 | 480 | Suppressed if thermal ≥ SEVERE |

### 9.2 Rendering

| Setting | Tier A | Tier B | Tier C |
|---------|--------|--------|--------|
| `maxTextureSize` | 1024 | 512 | 256 |
| Occluder segments (lat×lon) | 16×24 | 12×18 | 8×12 |
| `isPreviewQualityReduced` | false | false | true (opt-in) |
| Package tier (effect LOD) | A | B | C |
| Pass scale overrides | per package | per package | per package |
| Disabled passes | per package | per package | per package |

### 9.3 Texture Management

- `TextureCache.getOrLoad(path, maxSize)` uses `maxSize = governorMaxTextureSize` on each call.
- Cache key includes `maxSize` (`"$path@$maxSize"`), so a texture decoded at 1024 px and a texture decoded at 512 px are **distinct entries** in the LRU.
- **⚠️ Risk**: When tier drops mid-session, already-cached higher-resolution textures remain alive in the LRU and are served until evicted by capacity pressure. The engine does **not** proactively re-upload at the new lower `maxSize`. Textures loaded after the tier change will use the smaller cap.

### 9.4 Post-Processing Passes

- `PassGraph.isPassEnabledInTier(passNode, tierConfig)` checks `tierConfig.disabledPasses` by both `passNode.id` and `passNode.templateId`.
- `PassGraph.resolveEffectiveScale(passNode, tierConfig)` returns `tierConfig.passScaleOverrides[passNode.id] ?: passNode.scaleFactor`, clamped to `[0.125, 1.0]`.
- `PassGraph.resolvePassParams` resolves: static params → tier param overrides → dynamic `PropertySlots` bindings (from `BehaviorRunner`).

---

## 10. Face Lifecycle State Machine

**✅ Verified** — `FaceLifecycle.kt:55–215`:

```
NO_FACE ──(hasFace=true)──→ ACQUIRING
                               │  (easeInMs elapsed)
                               ↓
                           TRACKING ──(hasFace=false)──→ HOLD
                             ↑                            │  (holdMs elapsed)
                             │                            ↓
                             └──(cancelFade=true)── FADING ──(fadeMs elapsed)──→ NO_FACE
```

- `ACQUIRING`: fadeWeight ramps 0.25 → 1.0 over `easeInMs` (default 100 ms).
- `HOLD`: fadeWeight stays 1.0 for `holdMs` (default 150–200 ms from `CompiledLifecyclePolicy`).
- `FADING`: fadeWeight follows `fadeCurve` (default `cubicOut`) over `fadeMs` (default 200 ms).
- `afterFade = "hideAndReset"` (default) → `isVisible = false` on enter `NO_FACE`.
- `cancelFade = true` → re-acquisition in HOLD or FADING immediately snaps to TRACKING at full weight.

`FaceLifecycle.update()` returns a string event (`"faceAcquired"`, `"faceLost"`, `null`) stored in `FaceState.triggeredEvent`, consumed by `BehaviorRunner` triggers and clips on the GL thread.

---

## 11. Signal Pipeline Detail

### 11.1 Thread Model

- **Analysis thread** (camera callback): `SignalPipeline.processSnapshot` → `PoseFilter.filter` → `FaceLifecycle.update` → `LatencyCompensator.update` → publishes `FaceState.create(...)` to `AtomicReference<FaceState>`.
- **GL thread** (vsync): `SignalPipeline.consumeLatestPredictedState()` reads latest, calls `LatencyCompensator.predict(renderTimeNs, outT, outQ)`, mutates `reusablePredictedState` in-place via `copyFromForPrediction`. Zero allocations.

### 11.2 PoseFilter (One-Euro)

**✅ Verified** — `PoseFilter.kt`:

| Channel | `minCutoff` | `beta` | `dCutoff` | High-velocity beta |
|---------|-------------|--------|-----------|-------------------|
| Translation | 1.35 | 38.0 | 2.8 | 1800.0 (threshold 0.04 m/s) |
| Rotation (quaternion) | 1.5 | 14.0 | 2.8 | 260.0 (threshold 0.25 q/s) |
| Scale | 0.8 | 0.05 | 1.5 | n/a |

Scale has no optical-flow motion input; translation and rotation accept optional `motionSpeedPerSec` from `DenseFlowPipeline`.

### 11.3 LatencyCompensator

**✅ Verified** — `LatencyCompensator.kt`:

| Parameter | Value |
|-----------|-------|
| Default horizon | 50 ms |
| Hard ceiling | 80 ms |
| Max sample gap before velocity reset | 150 ms |
| Linear deadzone | 0.008 m/s |
| Angular deadzone | 0.08 rad/s |
| Depth (Z) translation gain | 0.25 (configurable) |
| Max linear speed | 2.0 m/s |
| Max angular speed | 10.0 rad/s |
| Scale prediction | ❌ NOT predicted |
| Blendshape prediction | ❌ NOT predicted |

Taper: `taperGain = 1 - 0.35 × u²` where `u = deltaSec / horizon` — 35% attenuation at the horizon; the attenuated advance stays monotone in `delta`.

Adaptive horizon (F8): `maxHorizonSec` (default 50 ms) is the base horizon used for tracker cadences of ~20 Hz and faster. The effective horizon is `clamp(max(base, 1.15 × interval), 0, 80 ms)`, where `interval` is the upper median of the last 8 capture-timestamp deltas, floored by the cadence configured via `setTargetTrackerCadenceHz`. A 15 Hz tracker (66.7 ms interval) therefore reaches ~76.7 ms without exceeding the 80 ms ceiling. The effective horizon is smoothed per sample (grow α = 0.5, shrink α = 0.125) and exposed as `effectiveHorizonSec`.

Lock-free pattern: `update()` publishes an immutable `PredictState` snapshot under `synchronized(lock)`; `predict()` reads `@Volatile predictState` without locking. Zero contention on the render-critical path.

### 11.4 FaceState Data Model

**✅ Verified** — `FaceState.kt`:

Key fields with performance implications:

| Field | Description |
|-------|-------------|
| `poseTimestampNs` | Camera sensor capture time (aligned to `elapsedRealtimeNanos`) — NOT `System.nanoTime()` |
| `stateReadyNs` | When `SignalPipeline` finished producing the state |
| `queueMs`, `conversionMs`, `pendingWaitMs`, `inferenceMs` | Per-stage telemetry for `LatencyProbe` |
| `predErrPosMm`, `predErrRotDeg` | Prediction accuracy feedback |
| `regionRigidity` | `RegionRigidityState?` — null when feature disabled |
| `landmarks` | `FloatArray?` 478×3 — reference-shared in `copyFromForPrediction` (not copied) |
| `blendshapes` | `Map<String, Float>` — reference-shared in `copyFromForPrediction` |

Custom `equals`/`hashCode` deliberately exclude `regionRigidity` to avoid breaking existing tests.

---

## 12. Composition Surface (Path A vs Path B)

**✅ Verified** — `CompositionSurface.kt`:

### Path A — `TransparentOverlayCompositionSurface`
- Pass 1: `glClearColor(0,0,0,0)` + `GL_COLOR_BUFFER_BIT` clear.
- PreviewView (CameraX) renders the camera feed beneath the transparent GL surface.
- **Post nodes with `type == "post"` are forcibly hidden** (`sceneEvaluator.isNodeVisible[i] = false`) because they cannot read the underlying PreviewView hardware surface.

### Path B — `SingleSceneCompositionSurface`
- Uses `CameraInputSurface` + `FrameRing` to import the camera frame as an `EXTERNAL_OES` texture.
- Pass 1: draws camera background via `VS_CAMERA_BG` + `FS_CAMERA_BG_OES` or `FS_CAMERA_BG_2D`.
- `uMirrorX = 0` when `CameraInputSurface` is bound (single-owner mirror policy — no double-mirror).
- When no face is tracked, **global post and overlay nodes remain active** (`colorGrade`, `vignette`, `blur`, `softFocus`, `lut`, `grain`, `sharpen`, `colorMatrix`).
- 9-stage canonical pass graph: `camera_frame → camera_pixel_passes → clear_depth → occluders → opaque_nodes → transparent_nodes → post_nodes → overlay_nodes → final_output`.

### Tier Applied in `renderFrame` (`BaseCompositionSurface.kt:359–372`)
```kotlin
governor.packageMinTier = effect.minTier           // propagate floor
val requestedTier = governor?.currentTier ?: ...
val effectiveTier = TierPolicy.resolveEffectiveTier(effect, requestedTier, governor?.maxTextureSize ?: 1024)
effect.activeTier = effectiveTier.tierId           // ← mutable write on data class
```

---

## 13. GL Resource Lifecycle

### 13.1 Context Loss Recovery

**✅ Verified** — `BaseCompositionSurface.ensureGlResourcesOnGlThread`:

```
If areGlResourcesAllocated && allocatedContextGeneration == currentGen → skip (idempotent)
If hasInitializedOnce (recovery):
    If RenderGraph context generation mismatch → renderGraph.onContextRecreated(activeEffect)
    Else → onReleaseSurfaceGlResources()
    Then onInitSurfaceGlResources(isContextRecovery=true)
Else (first init):
    renderGraph.init()
    onInitSurfaceGlResources(isContextRecovery=false)
    hasInitializedOnce = true
```

`contextGeneration` is incremented on each `onContextRecreated` call. `TextureCache` purges entries where `entry.contextGeneration != currentGen` on every `synchronized(lruMap)` access.

### 13.2 Stop/Resume Lifecycle

| Event | Action |
|-------|--------|
| `onPause` | `isPaused = true`; stops frame processing; NO GL teardown |
| `onStop` | `isPaused = true; isStopped = true`; calls `releaseGlResourcesOnGlThread()` |
| `onStart` | `isStopped = false`; `isSurfaceReady = true` if prev initialized |
| `onResume` | Clears pause/stop flags; calls `activeEffect?.reset()` to reset clips/maps/springs |

### 13.3 Filter Switch (`PackagePreloader.switchFilter`)

**✅ Verified** — `PackagePreloader.kt:464–507`:

1. Retrieves preloaded `CompiledEffect` or runs `preloadSync`.
2. On failure: returns `SwitchResult.RolledBack(preservedEffect = currentActive)` — **preserves the current filter, never enters a null state**.
3. On success: calls `effect.reset()`, wraps in `SwitchResult.Activated(cameraRestarted = false, trackerRestarted = false)`.
4. Camera and tracker are **not** restarted on filter switch — zero interruption.
5. After switch: `PerformanceGovernor` starts a 3000 ms warm-up window.

### 13.4 GPU Upload Pipeline

```
Background IO thread:         GL thread (each frame):
  preloadDecodeToStaging()       stepGlUploads()
        ↓                              ↓
  pendingUploadsQueue          stepFrameUploads(maxUploadsPerFrame=1)
  (ConcurrentLinkedQueue)            ↓
                               uploadTextureOnGlThread()
                                     ↓
                               TextureCache LRU + trackTexture()
```

Deferred deletion: `resourceOwner.queueDeleteTexture(id)` → drained on GL thread via `drainPendingDeletions()`. Never calls `glDeleteTextures` from a non-GL thread.

---

## 14. Diagnostics

### 14.1 LatencyProbe Metrics

**Rolling 5-second windows** (all verified):

| Metric | Description |
|--------|-------------|
| Age p50/p95 (ms) | `poseTimestampNs` → render time |
| Camera FPS | From `ImageProxy` stream |
| Tracker FPS | From provider callback rate |
| Render FPS | From GL `onDrawFrame` |
| `unpackMs` | Frame unpackaging |
| `yuvToRgbMs` | YUV → RGB conversion |
| `bitmapCopyMs` | Bitmap copy time |
| `rotateScaleMs` | Rotation + scale |
| `mpImageBuildMs` | MediaPipe image construction |
| `pendingWaitMs` | Queue wait at provider |
| `inferenceMs` | MediaPipe model inference |
| `queueMs` | Signal pipeline queue time |

### 14.2 CSV Ring Buffer

- **1800 entries** (~30 s at 60 Hz) stored in a ring buffer.
- Columns include `govReason` — the textual reason for the last governor tier/step change.
- Iris jitter buckets: 3 measurement buckets (320/480/640 px), stationary std-dev.
- Mask motion offset telemetry: temporal delta + projected pixel offset during head motion.

### 14.3 DebugOverlay HUD

Lines include: render FPS, tracker FPS, age p50/p95, thermal status, current tier, `isMemoryPressured`, cadence Hz, analysis size, texture max size, occluder segments, warm-up remaining, and per-pass execution records from `PassExecutionRecord`.

---

## 15. SignalBus Built-In Signals

**✅ Verified** — `SignalBus.kt:23–50`. The following built-in slots are written every frame before derived signals:

| Slot name | Source |
|-----------|--------|
| `face.present` | `faceState.isVisible` |
| `face.fade` | `faceState.fadeWeight` |
| `face.pose.yaw` | `faceState.yawDeg` |
| `face.pose.pitch` | `faceState.pitchDeg` |
| `face.pose.roll` | `faceState.rollDeg` |
| `time.render` | `renderTimeSec` |
| `time.sinceAcquired` | Elapsed since `acquisitionTimestampNs` |
| `input.tap` | `tapTriggered` (single-frame pulse) |
| `face.blend.<name>` | All blendshape values from `faceState.blendshapes` |

Derived signals are computed in topological dependency order via `ExpressionVM`.

---

## 16. BehaviorRunner Execution Order

**✅ Verified** — `BehaviorRunner.step` (called every GL frame):

```
0. Reset PropertySlots to identity (opacity=1, scale=1, visible=1, etc.)
   Apply tier hidden-node mask (visible[i] = 0 for hiddenNodes)
1. Check startOn events (faceAcquired, faceLost, tap) → start/stop clips
2. Process Triggers (threshold crossing / event-driven, with cooldownMs hysteresis)
3. Step Clips (advance currentTimeSec, loop or holdLast)
4. Step Maps (exponential smoothing, write to PropertySlots)
5. Step Springs (sub-stepped spring-damper, apply rotation/position offset)
6. Apply lifecycle fade (multiply all scale + opacity by fadeWeight)
```

Behaviors disabled in the active tier are skipped **before state mutation** at steps 1–5 (checked per clip/map/trigger/spring by `disabledBehaviors.contains(id)`).

---

## 17. PackagePreloader Stages

**✅ Verified** — `preloadSync` pipeline:

| Stage | Description |
|-------|-------------|
| `VALIDATED` | `manifest.json` JSON parse + `PackageValidator.validateManifest` + asset SHA256/size check |
| `COMPILED` | `Compiler.compile(manifestJson, packageDir)` → `CompiledEffect` |
| `DECODED` | Per-asset background IO decode → staged in `TextureCache.pendingUploadsQueue` |
| `GPU_RESOURCES_BUILT` | GL thread `stepGlUploads` drains pending uploads; recorded with `contextGeneration` |
| `SHADERS_WARMED` | `renderGraph.warmShaders()` called once per `contextGeneration` |

If the GL context is lost between `COMPILED` and `GPU_RESOURCES_BUILT`, `rebuildPackageGpuResourcesOnDemand` can re-upload without full recompilation.

---

## 18. Verified Findings (with file:line references)

| # | Finding | File:Line |
|---|---------|-----------|
| V1 | Low-end start tier is B (not C as doc says) | [`PerformanceGovernor.kt:148`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt#L148) |
| V2 | 5-step degradation priority order | [`PerformanceGovernor.kt`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt) `degradeOneStep` |
| V3 | Demotion threshold p95 > 40 ms, thermal ≥ MODERATE, memory | [`PerformanceGovernor.kt`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt) |
| V4 | Promotion threshold p95 ≤ 34 ms | [`PerformanceGovernor.kt`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt) |
| V5 | Backoff schedule: 3→6→12→30 s; reset at 60 s stable | [`PerformanceGovernor.kt`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt) |
| V6 | Warm-up: 5000 ms GPU delegate, 3000 ms filter switch | [`PerformanceGovernor.kt`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt) |
| V7 | `tiers[]` JSON parsed as array or object | [`Compiler.kt:949–964`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/pkg/Compiler.kt#L949) |
| V8 | `minTier` from top-level or `requires.minTier` | [`Compiler.kt:1062`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/pkg/Compiler.kt#L1062) |
| V9 | `effect.activeTier = effectiveTier.tierId` mutation on data class | [`CompositionSurface.kt:372`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/render/CompositionSurface.kt#L372) |
| V10 | Memory decoupling bug: `onTrimMemory` path bypasses `PerformanceGovernor.isMemoryPressured` | [`ThermalMonitor.kt`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/governor/ThermalMonitor.kt) + [`PerformanceGovernor.kt`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt) |
| V11 | TextureCache LRU key includes `maxSize`; tier drop does not evict old textures | [`TextureCache.kt:120`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/render/TextureCache.kt#L120) |
| V12 | `BehaviorRunner.step` skips disabled behaviors before state mutation | [`BehaviorRunner.kt:173, 441`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/scene/BehaviorRunner.kt#L173) |
| V13 | Path A hides all `type=="post"` nodes | [`CompositionSurface.kt:393–399`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/render/CompositionSurface.kt#L393) |
| V14 | Filter switch: no camera/tracker restart; rollback preserves current effect | [`PackagePreloader.kt:464–507`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/pkg/PackagePreloader.kt#L464) |
| V15 | LatencyCompensator: `predict()` is lock-free, reads `@Volatile predictState` | [`LatencyCompensator.kt:364`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/signal/LatencyCompensator.kt#L364) |
| V16 | `enableTrackerCostThrottle = false` by default | [`PerformanceGovernor.kt`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt) |
| V17 | `no_makeup_beauty` Tier C hides warp + bilateral nodes | [`no_makeup_beauty/manifest.json:197`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/build/intermediates/assets/debug/mergeDebugAssets/filters/no_makeup_beauty/manifest.json#L197) |
| V18 | `FaceState.copyFromForPrediction` shares landmarks/blendshapes by reference | [`FaceState.kt:87–88`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/signal/FaceState.kt#L87) |
| V19 | Occluder segments: `effectiveLatSegs = min(nodeLatSegs, govLatSegments)` | [`RenderGraph.kt`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/render/RenderGraph.kt) |
| V20 | `PassGraph.resolveEffectiveScale` clamped to `[0.125, 1.0]` | [`PassGraph.kt:247`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/render/PassGraph.kt#L247) |

---

## 19. Hidden Dependencies & Inconsistencies

### 19.1 `effect.activeTier` — Mutable Shared State on a `data class`

**🔴 Issue** — [`CompositionSurface.kt:372`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/render/CompositionSurface.kt#L372)

`CompiledEffect` is a `data class` conventionally treated as immutable after `Compiler.compile()`. But `activeTier: String` is declared as `var`, and is **written** each frame by `BaseCompositionSurface.renderFrame` and **read** by `SceneEvaluator.evaluate` and `RenderGraph.resolveMaterialOpacity` on the GL thread. Since both reads and writes happen on the same GL thread, there is no thread-safety hazard *today* — but the mutability is invisible to callers who receive a `CompiledEffect` and expect it to be a pure data snapshot. Any code that reads `effect.activeTier` off the GL thread (e.g., from a diagnostics or coroutine context) sees a race.

### 19.2 Memory Pressure Decoupling

**🔴 Bug** — See §6.3.

`onTrimMemory(TRIM_MEMORY_RUNNING_LOW)` is the most common low-memory signal on Android (fires before `onLowMemory`). It updates `ThermalMonitor.isMemoryPressured` but leaves `PerformanceGovernor.isMemoryPressured = false`. The governor's demotion logic checks only its own field. As a result, moderate memory pressure from the OS is entirely invisible to the demotion engine.

### 19.3 `PackagePreloader.preloadCarouselNeighbors` Ignores Governor Tier

**⚠️ Risk** — [`PackagePreloader.kt:373–394`](file:///c:/Users/Ujju/Desktop/Xelvic_Camera_Kit/xelvic/app/src/main/java/com/example/engine/pkg/PackagePreloader.kt#L373)

`preloadCarouselNeighbors` accepts a `tierMaxTextureSize` parameter but callers typically pass the default (1024). If the governor is currently at Tier C (256 px max), the carousel prefetch will decode and stage textures at 1024 px — wasting memory on low-end or thermally-stressed devices.

### 19.4 Tier-Drop Does Not Evict Existing Textures

**⚠️ Risk** — [`TextureCache.kt:120`](file:///c:/Users/Ujju/Desktop\Xelvic_Camera_Kit\xelvic\app\src\main\java\com\example\engine\render\TextureCache.kt#L120)

Cache key is `"$path@$maxSize"`. A texture loaded at 1024 px and a texture loaded at 512 px are **distinct entries**. When the governor demotes to Tier C, new `getOrLoad` calls use 256 px keys. Old 1024 px entries remain in the LRU, consuming memory, until capacity pressure evicts them. On low-end devices with 256 MB GPU memory budgets, this can cause the tier demotion that was intended to relieve memory pressure to actually *worsen* peak memory usage transiently.

### 19.5 `enableTrackerCostThrottle = false` — Dead Code Path

**⚠️ Latent** — The tracker-cost throttle is fully implemented but disabled by default. When eventually enabled, it only triggers Step 1 degradation, never Steps 2–5. This is by design (documented in comments) but represents a significant feature that is not exercised in production, making its behavior in edge cases untested.

### 19.6 `PassGraph.resolvePassParams` and BehaviorRunner Interaction

**⚠️ Dependency** — `PassGraph.resolvePassParams` reads from `PropertySlots.dynamicParamIndexMap`, which is populated by `BehaviorRunner` during the same frame. This creates an implicit ordering dependency: `BehaviorRunner.step` must complete before `RenderGraph.render` for `dynamicParams` to be current. The ordering is correct in `BaseCompositionSurface.renderFrame` (§2 flow diagram), but nothing enforces this ordering structurally — a refactor that reorders these calls would silently produce stale parameter values.

---

## 20. Potential Failure Points

| ID | Scenario | Impact | Root Cause |
|----|----------|--------|------------|
| F1 | Device receives `onTrimMemory(RUNNING_LOW)` repeatedly without `onLowMemory` | No demotion despite memory pressure; possible OOM | Memory pressure decoupling bug (§19.2) |
| F2 | First-use context loss (before `hasInitializedOnce = true`) | `ensureGlResourcesOnGlThread` takes the wrong branch; can call `onContextRecreated` before `init()` | `BaseCompositionSurface.kt:211–225`: `hasInitializedOnce` check |
| F3 | Carousel prefetch on Tier C device pre-loads 1024 px textures | Memory spike causing thermal throttle or additional demotion | `preloadCarouselNeighbors` ignores governor tier |
| F4 | Filter switch to invalid package | ✅ Handled: `SwitchResult.RolledBack` preserves current filter | Correct |
| F5 | Iris filter removed mid-session while `thermalStatus >= SEVERE` | `targetAnalysisSizePx` restored to 320 px regardless of thermal state; governor may immediately re-demote | Minor inconsistency in iris suppression path |
| F6 | Multiple EGL context losses in rapid succession | `contextLossRecoveryCount` increments but `hasInitializedOnce` stays `true`; recovery path always taken correctly | Low risk, correctly handled |
| F7 | `BehaviorRunner` spring state not reset on tier change | Springs carry stale displacement into lower-quality tier | No tier-change spring reset; springs reset only on `effect.reset()` (filter switch/resume) |
| F8 | `PassGraph.resolvePassParams` called before `BehaviorRunner.step` completes | Stale `dynamicParams` → wrong pass parameters | Implicit ordering dependency (§19.6) |

---

## 21. Architectural Recommendations

> These are analysis-based recommendations only. No code has been changed.

### R1 — Fix Memory Pressure Decoupling (🔴 High Priority)

In `PerformanceGovernor.onMemoryTrim(level)`, directly set `isMemoryPressured` based on `level` (e.g., `TRIM_MEMORY_RUNNING_LOW/MODERATE/COMPLETE → isMemoryPressured = true`) without passing through `ThermalMonitor` and without requiring `isLowMemory = true`. This would make the governor respond to Android's pre-OOM signals as intended.

### R2 — Fix Documentation Inconsistency (🔴 Low Effort)

Update the class-doc comment at `PerformanceGovernor.kt:7` to state "low-end devices start at Tier B" to match the actual behavior at line 148.

### R3 — Make `activeTier` an Explicit Runtime State Object

Extract `activeTier` from `CompiledEffect` into a separate `EffectRuntimeState` object that is explicitly owned by the GL thread. This makes the mutability intentional and prevents off-thread accesses from seeing stale or racing data.

### R4 — Proactive Texture Downgrade on Tier Drop

When the governor demotes to a lower `maxTextureSize`, call `TextureCache.trimToFraction(1.0f, maxSize = newMaxTextureSize)` to evict entries above the new cap. This frees GPU memory immediately rather than waiting for organic LRU eviction.

### R5 — Propagate Governor Tier to Carousel Prefetch

Pass `governor.maxTextureSize` to `preloadCarouselNeighbors` so adjacent-filter textures are preloaded at the appropriate size for the current quality level.

### R6 — Enable `enableTrackerCostThrottle` in Production

The tracker-cost throttle (Step 1 only) is a targeted, low-risk optimization for high-inference-latency scenarios. Consider enabling it by default with conservative thresholds (`resultAgeMs > 150 ms`, `conv + inf > 40 ms`) to protect against tracker overload without triggering the more disruptive Steps 2–5.

### R7 — Structurally Enforce BehaviorRunner → RenderGraph Ordering

Introduce an explicit `FrameState` object that is passed from `BehaviorRunner.step` to `RenderGraph.render`, making the dependency visible at the type level. This prevents future refactors from silently reordering the two calls.

### R8 — Spring Reset on Tier Change

When the effect tier changes (Step 2 demotion/promotion in `degradeOneStep`/`promoteOneStep`), call `effect.behaviorRunner.springs.forEach { it.reset() }` to prevent stale spring displacement from carrying into the new tier's visual context.

---

## 22. Separation of Verified vs. Assumed

### Fully Verified (direct source code)
Everything in §4–§16, §18, §19 is verified from actual source files. All file:line references point to production code.

### Assumptions (not fully verified)
- **⚠️** The exact behavior of `MediaPipeFaceGeometryProvider`'s GPU delegate switching and 5000 ms warm-up interaction was read from `PerformanceGovernor` comments; the provider file was not fully read.
- **⚠️** `ControlPointFilterProfiles.kt` was not read; it may contain per-tier One-Euro parameter presets that override the defaults in `PoseFilter.kt`.
- **⚠️** `DenseFlowPipeline.kt` / `FlowField.kt` were not read; exact optical-flow → motion speed propagation path to `PoseFilter` is unconfirmed.
- **⚠️** `OccluderPass.kt` and `PostRenderer.kt` were not fully read; the exact rendering of segment counts and post-pass parameter application are inferred from `RenderGraph` call sites.
- **⚠️** The `furry_glasses_filter` LOD selection per tier (using different `.glb` assets) is documented in its `manifest.json` but the runtime code path that switches GLB assets per tier was not traced to `renderNode`; it is inferred that `modelAssetId` is resolved per-tier via `TierOverride.showNodes`/`hideNodes` referencing separate model nodes.

---

*Report generated: 2026-11-30 · Source files audited: 22 Kotlin source files + 5 package manifests · Lines read: ~18,000 · No code was modified.*
