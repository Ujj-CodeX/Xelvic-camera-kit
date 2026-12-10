# Xelvic Category 9 × Snap Camera Kit Category 7 — Performance Governor, Runtime Adaptation & Device Optimization Gap Audit

**Snap reference scope:** Category 7 — *Performance Benchmarking, Lens Budgets (LAT/FPS/RAM), GPU Early-Z Optimization & Thermal Pacing* (the category the audit brief calls "Performance Optimization & Device Adaptation").

- **Date:** 2026-12-09
- **Status:** Read-only audit. **No application source code was modified. No implementation was started.**
- **Xelvic scope:** Category 9 — `engine/governor/` (`PerformanceGovernor.kt`, `ThermalMonitor.kt`, `TierPolicy.kt`, `QualityPlan.kt`) and `engine/debug/` (`DebugOverlay.kt`, `LatencyProbe.kt`, `ReplayHarness.kt`), plus every runtime path that consumes or feeds them (`XelvicGlSurfaceView`, `CameraSession`, `MediaPipeFaceGeometryProvider`, `CompositionSurface`, `RenderGraph`, `CameraController`, `CameraScreen`) and the Category-8 policy objects the governor must drive (`MsaaPolicy`, `TaaPolicy`, `OitPolicy`, `RtMemoryBudget`, `TextureCache`, `AstcSupport`, `GlDepthFormat`).
- **Reference scope:** Snap Category 7 as mapped by `Xelvic_Snap_Kit_PDF_Categorization_Single_Page (1).pdf` — documents **#24 `Runtime-package-arc.pdf`** (Performance & Optimization for Lenses, 20 pp.), **#25 `gpu tips.pdf`** (Android *CPU and GPU optimization tips*, 13 pp.), **#26 `benchmarking.pdf`** (Android *Configure system tracing*, 13 pp.). Documents #23 (Camera/Render Targets) and #14 (US12299905B2) are cited only where Category 7 rules reference them.
- **Mapping references:** `Xelvic_Codebase_Complete_File_Categorization_and_Pipeline_Map.pdf` (page 2, Category 9, files 69–74) and `Xelvic_Snap_Kit_PDF_Categorization_Single_Page (1).pdf` (Category 7, rows #24–#26).
- **Evidence convention:** `file.kt:line` for Xelvic assertions; `_work/ocr/<doc>.txt:line` for Snap/Android assertions, with the document's own `=== PAGE NNN ===` marker given as `p.NNN`. Every material claim below is source-backed. Where the source does not support a claim, it is marked **[OUT OF SOURCE]** and no parity is asserted.

> **Reference caveat.** Snap's public material states the *performance contract and optimization guidance* for a Lens, not LensCore's internal governor. This audit therefore measures **documented-capability parity**, not internal architectural identity. Snap never publishes a governor state machine, tier ladder, hysteresis constant or telemetry schema; those remain Xelvic design choices and are audited for internal correctness and for whether they deliver the documented outcome, never as "Snap-equivalent internals."

> **Evidence caveat.** `Runtime-package-arc.pdf` is **misnamed**; its title page reads "Performance and Optimization for Lenses" (`_work/ocr/Runtime_package_arc.txt:5-7`, p.001). Two numbers are dropped by OCR and are **not** cited as fact: the static-mesh triangle budget (p.008, Snap's published figure is 100,000) and the Lens icon pixel size (p.016).

> **Category-8 status (context only, not reopened).** Category 8 R0–R7 plus R1.3d/A1.6 are implemented in-tree (MSAA, sampleable D24/D24S8 depth + Early-Z ordering, TAA, FP16 targets/ping-pong, ASTC container support, four-layer OIT, the RT byte budget, per-camera post/overlay). Category 8 **device verification is outstanding** and is proceeding separately. This audit treats the R0–R7 implementation as the current baseline and audits the *governor's integration with it*; it does not re-scope Category 8.

---

## 0. Verdict at a glance

Xelvic's Category 9 is **not** a thin stub — it is a genuinely well-built, deterministic, test-backed adaptive-quality governor. The **policy core is the strongest area in the whole SDK**: a three-plane tier model (capability / runtime / content), a severity-ordered degradation ladder, dwell + demote-delay + promotion-headroom hysteresis with a 3/6/12/30 s backoff and a 60 s stability reset, a resource-aware warm-up window, an adaptive tracker cadence gate (15–30 Hz) with a dual session/provider filter, adaptive analysis resolution, per-frame immutable `QualityPlan` epochs, and a rich zero-allocation telemetry probe with p50/p95 stage timings and CSV export. This is materially **more** governor machinery than Snap documents.

The gaps are of a different kind, and three of them are structural:

1. **The governor's anti-aliasing demotion does not reach the renderer on the live path.** `degradeOneStep` latches `governorDisableTaa` / `governorDisableMsaa` (`PerformanceGovernor.kt:913-928`), and `applyAaOverlays` folds them into the published `QualityPlan` (`PerformanceGovernor.kt:296-304`). But the two live render decision points re-resolve `TierPolicy` directly instead of consuming the plan: `CompositionSurface.ensureSceneMsaa` passes the *static tier's* `disableMsaa`/`disableTaa` ([`CompositionSurface.kt:1313-1322`](app/src/main/java/com/example/engine/render/CompositionSurface.kt#L1313-L1322)) and `RenderGraph` computes `tierDisablesTaa` from `TierPolicy.resolveEffectiveTier(...)` because the live call site passes no `tierConfig` ([`RenderGraph.kt:716-720`](app/src/main/java/com/example/engine/render/RenderGraph.kt#L716-L720); live call at [`CompositionSurface.kt:471-486`](app/src/main/java/com/example/engine/render/CompositionSurface.kt#L471-L486) omits `tierConfig`). Net effect: **under overload the governor's AA step is a bookkeeping no-op for MSAA and TAA in the live preview** — the still-photo path does honour the MSAA half because `StillPipeline` passes the plan ([`StillPipeline.kt:352-361`](app/src/main/java/com/example/engine/photo/StillPipeline.kt#L352-L361), consumed by `OffscreenRenderer.resolveStillSamples` at [`OffscreenRenderer.kt:786-794`](app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt#L786-L794)), so live and capture can disagree about AA. This is a single-source-of-truth violation of the D4 contract the code otherwise enforces carefully.
2. **The adaptive *resolution* half of the governor is inert at its own defaults.** `minAnalysisLongEdgePx` defaults to `ANALYSIS_SIZE_HIGH_PX` (320) (`PerformanceGovernor.kt:49`), and `targetAnalysisSizePx` is floored to it (`PerformanceGovernor.kt:181-183`). At that default the low-end starting size (224) and the mid step (256) are unreachable: `256 >= 320` is false, so step 1b always lands on 320 ([`PerformanceGovernor.kt:900-911`](app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt#L900-L911)). For a non-iris effect already at 320 the step is a complete no-op (`320 > 320` is false); an iris-raised 480/640 can fall to 320 but never below. In practice **tracker cadence adapts freely; analysis resolution can never go below 320**, at default configuration.
3. **There is no instrument that can see the actual bottleneck, and no budget the engine enforces at runtime.** There is no GPU timer query, no `android.os.Trace`/Perfetto section, no activation-time (LAT) probe, no resident-RAM accounting, no frame-pacing API use and no CPU-affinity work anywhere in `app/src/main/java` (verified by exhaustive grep). The governor's frame signal is a **Choreographer-vsync-derived interval** ([`XelvicGlSurfaceView.kt:746-770`](app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt#L746-L770), [:909-918](app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt#L909-L918)), not Snap's FPT (CPU frame-processing time) and not GPU time; `drawCpuDurationMs` is explicitly kept "ONLY as a debug stat" (`PerformanceGovernor.kt:338-340`). And the manifest `budgets` block is **whitelisted but never parsed** — `Compiler.kt` contains zero references to `budgets`, and `PackageValidator` only lists it in `NORMATIVE_XFILTER3_FIELDS` (`PackageValidator.kt:67-72`). Declared budgets are advisory; the engine enforces only its own global caps.

Feature-level result across **100 assessed Category-7 capabilities** (4 are genuinely not applicable and are excluded from the parity denominator):

| Status | Count | Share of 100 | Share of 96 applicable |
|---|---:|---:|---:|
| Equivalent | 27 | 27 % | 28 % |
| Partial | 46 | 46 % | 48 % |
| Absent | 23 | 23 % | 24 % |
| Not Applicable | 4 | 4 % | — |

| Area | Current state | Highest severity |
|---|---|---|
| AA / OIT / budget demotion reaching the renderer | Governor latches AA state; live path ignores it; OIT has no ladder step | **S1** |
| Bottleneck instrumentation (GPU time, LAT, traces, resident RAM) | Entirely absent; frame signal is a vsync proxy | **S1** |
| Adaptive resolution | Inert at default floor; no scene/target dynamic resolution | **S2** |
| Thermal & memory response depth | Status latch + texture-only trim; no severity-proportional action, RT pool untrimmed | **S2** |
| Budget declaration & enforcement | `budgets` unparsed; package-size ceiling 50 MB vs Snap 8 MB | **S2** |
| Device capability model | RAM/cores boolean only; no GPU/SOC class | **S2** |
| Sustained-performance & benchmark protocol | No soak, no repeatable harness, no device gate execution | **S2** |
| Policy core (tiers, hysteresis, cadence, telemetry) | Strong, tested, deterministic | — (S4) |

**Bottom line.** Category 7 parity is **not** a governor rewrite. The governor already exceeds the documented reference on the *decision* half. It is (a) an **instrumentation programme** (make the bottleneck visible at kernel/GPU level), (b) a **wiring and enforcement programme** (make the plan the only source of truth for AA/OIT/budget on every path, and make declared budgets load-bearing), and (c) a **sustained-behaviour programme** (thermal-depth, soak, cross-device). The quick wins are small and high-certainty; the structural work is bounded and mostly additive.

---

## 1. Method and evidence base

### 1.1 Xelvic files read in full or in the relevant sections

| Layer | Files |
|---|---|
| Category 9 core | `engine/governor/PerformanceGovernor.kt`, `TierPolicy.kt`, `ThermalMonitor.kt`, `QualityPlan.kt`; `engine/debug/LatencyProbe.kt`, `DebugOverlay.kt`, `ReplayHarness.kt` |
| Frame loop / wiring | `engine/render/XelvicGlSurfaceView.kt`, `engine/render/CompositionSurface.kt`, `engine/render/RenderGraph.kt` (render path, AA/OIT stages, diagnostics) |
| Perception / capture | `engine/capture/CameraSession.kt`, `engine/capture/AnalysisFrame.kt` (interaction points), `engine/perception/MediaPipeFaceGeometryProvider.kt` (cadence gate, watchdog, telemetry counters), `engine/perception/MultiFaceSupport.kt` |
| Category-8 policy consumed by the governor | `engine/render/MsaaPolicy.kt`, `TaaPolicy.kt`, `OitPolicy.kt`, `RtMemoryBudget.kt`, `TextureCache.kt`, `AstcSupport.kt`, `GlDepthFormat.kt`, `RenderResources.kt` (`RenderGraphContract`), `DeviceGoldenGates.kt` |
| Schema / policy | `engine/scene/CompiledEffect.kt` (`TierOverride`), `engine/pkg/Compiler.kt` (tier/iris/budget parsing), `engine/pkg/PackageValidator.kt` (caps, RT budget), `engine/render/PassGraph.kt` (`PassExecutionRecord`, pass scale) |
| Host / UI | `camera/CameraController.kt`, `camera/CameraLifecycleObserver.kt`, `ui/CameraScreen.kt`, `engine/photo/StillPipeline.kt` |
| Tests (assertion shape) | `GovernorAndLightingE1UnitTest`, `GovernorPreloadStep6UnitTest`, `GovernorWarmupAndFloorUnitTest`, `AnalysisCostUnitTest`, `LatencyProbeUnitTest`, `DebugAdditionsUnitTest`, `RtMemoryBudgetUnitTest`, `Category8R6HardeningUnitTest` (62 test files present in-tree) |

### 1.2 Snap / Android reference documents

| Ref | File (OCR) | Sections used |
|---|---|---|
| #24 | `_work/ocr/Runtime_package_arc.txt` | LAT/FPS/RAM/SIZE 20–55; optimization tips 165–260; RTT 355–381; MSAA/clear-depth 434–439; texture/face-mask budgets 461–537; face-effect rules 565–582; ray-tracing allowlist 583–596; material/depth guidance 597–662 |
| #25 | `_work/ocr/gpu_tips.txt` | CPU bound 51–111; GPU bound 119–250; pass elimination 125–139; load/store 170–190; Early-Z/discard 227–263; formats 288–303; geometry/LOD 304–326; attachments 327–341; precision 342–383; back-face 411–421; overdraw 436–449 |
| #26 | `_work/ocr/benchmarking.txt` | categories/buffer 20–84; load speed 88–108; multithreading 109–152; UI cost 153–175; power/affinity 176–272; thermal 273–329; touch-to-display/pacing 330–398; memory 399–405; thread state 406–430 |
| #23 | `_work/ocr/camera_render_Documents.txt` | RT settings, AA modes, depth buffer, Live/Capture/Overlay (referenced by #24's RTT rules) |

Prior Xelvic digests `_work/digests/06_lensstudio_runtime_performance.md` and `_work/digests/07a_platform_camerax_tracing_gpu.md` were used only as cross-checks against the primary OCR text; every citation below resolves to the primary OCR line.

### 1.3 What counts as evidence

- **Implemented** = expressed in the runtime *and* reached by the live execution path.
- **Partial** = implemented in one half only (e.g. policy exists but the render path ignores it; a cap exists at compile time but not at runtime; a metric is collected but never acted upon).
- **Absent** = no runtime mechanism.
- **N/A** = the documented capability targets a part of the Snap authoring/runtime model Xelvic does not have (particles/VFX, material-graph authoring, Snapchat's 720×1280 output, MSAA-off single-RTT architecture). N/A is used sparingly and justified individually.
- **Documented intention ≠ implemented.** Where the mapping PDF's one-line description of a Category-9 file overstates the code, that is called out explicitly (§4.1, §7).

---

## 2. Reconfirmed category definitions and boundaries

### 2.1 Xelvic Category 9 — exact mapping-PDF definition

From `Xelvic_Codebase_Complete_File_Categorization_and_Pipeline_Map.pdf`, page 2 (extracted text, `/tmp/xelvic_cat.txt:453-498`):

> **CATEGORY 9: PERFORMANCE GOVERNOR, THERMAL MONITOR, TIER POLICY & DIAGNOSTIC TELEMETRY / REPLAY (engine/governor/ + engine/debug/ - 6 Files)**

| # | Mapped file | PDF "pipeline stage / responsibility" | PDF "overlaps" | PDF "Snap equivalent" |
|---|---|---|---|---|
| 69 | `engine/governor/PerformanceGovernor.kt` | "Stage 7: Dynamic Quality & LOD Governor — Monitors frame time, FPS floor, and ThermalMonitor status to dynamically switch LOD A/B/C, toggle half-res beauty passes, and throttle CV cadence." | ThermalMonitor, TierPolicy, ModelRenderer, PostRenderer | Snap Lens Runtime Performance Governor |
| 70 | `engine/governor/ThermalMonitor.kt` | "Stage 7: Android PowerManager Thermal Listener — Registers `PowerManager.OnThermalStatusChangedListener` to step down rendering/ML quality before OS thermal throttling drops FPS below 30." | PerformanceGovernor, TierPolicy | Android Thermal Status Backoff Controller |
| 71 | `engine/governor/TierPolicy.kt` | "Stage 7: Device Quality Tier Thresholds — Defines HIGH/MEDIUM/LOW quality tier budgets (MSAA/pass toggles, LOD index, mask resolution scale, analysis interval)." | PerformanceGovernor | Snap Device Cluster Quality Tier Policy |
| 72 | `engine/debug/DebugOverlay.kt` | "Stage 7: Real-Time Telemetry HUD & Wireframe — Renders on-screen engineering HUD showing FPS, p50/p95/p99 latency, active LOD tier, thermal state, pass timings, and landmark/anchor debug points." | CameraScreen, LatencyProbe | Lens Studio Performance HUD / Profiler Overlay |
| 73 | `engine/debug/LatencyProbe.kt` | "Stage 7: Rolling Percentile Stage Timer — Records lock-free nanosecond durations for Camera→CV, Signal, Scene, and per-pass GL rendering, computing rolling p50/p95/p99 metrics." | XelvicGlSurfaceView, MediaPipeFaceGeometryProvider, DebugOverlay | Snap Frame Processing Time (FPT) Profiler |
| 74 | `engine/debug/ReplayHarness.kt` | "Stage 7: Deterministic Landmark Replay Engine — Feeds recorded `FaceGeometrySnapshot` sequences into SignalPipeline & SceneEvaluator for deterministic regression benchmarking without a live camera." | FaceGeometryProvider, unit test suite | Snap Automated Tracking Replay Harness |

**Boundary reconciliation (code is ahead of / differs from the PDF):**
- The package now contains **7** files, not 6: `engine/governor/QualityPlan.kt` is post-PDF and is the *central* D4 single-source-of-truth object (`QualityPlan.kt:14`).
- The PDF says the governor "toggle[s] half-res beauty passes". In code, half/quarter-resolution post temps are **effect-declared**, not governor-driven: `PostRenderer` leases a half-res temp for `skinsoften`/`bilateral` and a quarter-res temp for `softfocus` ([`RtMemoryBudget.kt:54-58`](app/src/main/java/com/example/engine/render/RtMemoryBudget.kt#L54-L58)), and the tier may scale a pass via `passScaleOverrides` ([`PassGraph.kt:248-250`](app/src/main/java/com/example/engine/render/PassGraph.kt#L248-L250)). The governor itself has **no** half-res beauty control. **The PDF claim is not implemented.**
- The PDF says `TierPolicy` defines an "LOD index" and "mask resolution scale". In code `TierOverride` carries `showNodes`, `hideNodes`, `disabledBehaviors`, `textureMaxSize`, `disabledPasses`, `passScaleOverrides`, `paramOverrides`, `disableMsaa`, `disableTaa` ([`CompiledEffect.kt:362-375`](app/src/main/java/com/example/engine/scene/CompiledEffect.kt#L362-L375)). There is **no LOD index** and **no mask-resolution-scale tier field**; region masks are fixed half-resolution R8 (`RtMemoryBudget.kt:51-52`, :197). **The PDF claim overstates the schema.**
- The PDF says `LatencyProbe` computes "p50/p95/p99". In code it computes **p50 and p95** for `ageAtRender` and a fastest-motion p95; there is **no p99** ([`LatencyProbe.kt:975-984`](app/src/main/java/com/example/engine/debug/LatencyProbe.kt#L975-L984), [:1131-1137](app/src/main/java/com/example/engine/debug/LatencyProbe.kt#L1131-L1137)). **p99 is absent.**

### 2.2 Snap Category 7 — exact mapping-PDF definition

From `Xelvic_Snap_Kit_PDF_Categorization_Single_Page (1).pdf` (extracted text, `/tmp/snap_cat.txt:165-172`):

> **CATEGORY 7: PERFORMANCE BENCHMARKING, LENS BUDGETS (LAT/FPS/RAM), GPU EARLY-Z OPTIMIZATION & THERMAL PACING (3 PDFs)**

| # | Uploaded file | Official doc title (pages) | PDF core mechanics | PDF "Xelvic SDK target files" |
|---|---|---|---|---|
| 24 | `Runtime-package-arc.pdf` | Snap Lens Studio Docs: *Performance & Optimization* (20 pp.) | "Hard budgets: Lens Activation Time LAT < 650 ms, 30 FPS (>15 min), RAM < 150 MB, Package < 8 MB, <100 joints, <100k tris (<60k skinned), face mask sizes (Eye 64px, Lips 250px, Blush 450px), RTT order, 4-layer OIT." | `PerformanceGovernor.kt`, `FilterPackageValidator.kt` |
| 25 | `gpu tips.pdf` | Android Developers: *CPU & GPU Optimization Tips* (13 pp.) | "Perfetto/Simpleperf/RenderDoc profiling, Early-Z acceleration (avoid discard & gl_FragDepth), D24S8 depth, ASTC compression, R16F/RG16F half-float RTs, mediump vs highp register pressure, backface culling." | `GltfMeshRenderer.kt`, `BeautyFilterRenderer.kt` |
| 26 | `benchmarking.pdf` | Android Developers: *Configure System Tracing* (13 pp.) | "Systrace/Perfetto categories (sched, freq, gfx, view, hal), GameThread + RenderThread split, big.LITTLE CPU affinity, `PowerManager.OnThermalStatusChangedListener` dynamic workload scaling, VSync frame pacing." | `ThermalMonitor.kt`, `PerformanceGovernor.kt` |

The single-page taxonomy also records the cross-category hook that governs this audit: *"CAMERA-TO-GPU PERFORMANCE LOOP: CameraX (#04) + Adaptive ROI (#03) + MediaPipe (#05/#07) + Multi-Pass Camera RTT (#23) are governed by Snap Lens Budgets (#24 …) + Android Early-Z/ASTC (#25) + Thermal Pacing (#26)"* (`/tmp/snap_cat.txt:196`).

**Important scope note.** Every "Xelvic SDK target file" the Snap PDF names (`FilterPackageValidator.kt`, `GltfMeshRenderer.kt`, `BeautyFilterRenderer.kt`) **does not exist** in the current tree. The real equivalents are `engine/pkg/PackageValidator.kt`, `engine/render/ModelRenderer.kt` + `GlbLoader.kt`, and `engine/render/PostRenderer.kt` + `RegionMaskPass.kt` + `RecolorPass.kt`. Any audit that greps for the PDF's target filenames would conclude "not implemented" for capabilities that do exist under different names — a concrete reason this audit traces the runtime rather than the file list.

### 2.3 Boundaries and exclusions

- **In scope:** everything in Snap #24/#25/#26 that a runtime SDK can manifest — budgets/targets, RTT/AA/OIT performance rules, CPU/GPU optimization rules, tracing/QA/sustained protocol, thermal/memory response, adaptive frequency/resolution/quality, and the governor's integration with Category 8.
- **Out of scope (recorded, not audited):** Snap's *authoring-time* project-hygiene guidance (Objectives/Resources window naming, directory organisation, Lens Studio Project Info fields) — these have no runtime harness; the ray-tracing allowlist, which Xelvic has no ray-tracing renderer for; Snapchat 720×1280 output and Carousel distribution policy.
- **Preserved contracts:** the Phase 0 five decisions (landmark contract, `head_center`, fail-closed anchors, `eyeLine`, `softLight`), the Category 8 R0–R7 render contracts, and every accepted deviation recorded in the Category 8 audit are **not** reopened or contradicted here.
- **Audit-only:** no source file was edited; the only artefact created is this report.

---

## 3. Reference capability model — what Snap Category 7 requires

This section restates the reference exhaustively so §5 can be checked against it. Every bullet carries a citation. Where the document is guidance rather than a measurable rule, it is labelled **Target**; where it is a hard limit or a crash condition, **Hard**.

### 3.1 Hard budgets and target metrics (#24)

| Capability | Requirement | Level | Source |
|---|---|---|---|
| Lens Activation Time (LAT) | **< 650 ms**, measured on Snap's benchmark device; required to run a Lens as an ad | Hard | `Runtime_package_arc.txt:20-23`, p.001 |
| FPS | target **30 FPS**; "ensure that it is greater than **15 FPS** on most devices" | Target | `:48-50`, p.002 |
| RAM | "Lenses should not exceed **150 MB RAM**" | Hard | `:51-52`, p.002 |
| Lens package size (SIZE) | "**less than 8 MB**"; Custom ML and Remote Storage assets exempt | Hard | `:53-55`, `:63`, p.002–003 |
| ML components | "For the most optimal performance, it is recommended limiting your Lens to **one ML Component**" | Target | `:230-232`, p.006 |
| Frame Processing Time (FPT) | "the amount of time taken to process a single frame on the CPU"; surfaced in the on-device gear-icon stats alongside FPS/LAT/RAM/SIZE | Metric | `:45-52`, p.002 |
| QA measurement point | Test "across multiple devices, especially a **lower-end Android device**"; sponsored Lenses are validated by Snap's automated Lens Folder test | Process | `:166-170`, `:20-24`, p.001, p.004 |

### 3.2 RTT, AA, OIT and render-order performance rules (#24, with #23)

| Capability | Requirement | Level | Source |
|---|---|---|---|
| RTT count | "Try to limit the number of Render Targets your Lens uses. **Two cameras that share the same Render Target is more performant than two cameras with two different Render Targets.**" | Target | `:221-223`, p.006 |
| RTT minimum | "Cameras should always have RTT… The project must be assembled with a **minimum number of RTT and cameras**. The more RTT means the more RAM consumption and **longer Lens Activation Time**." | Target | `:358-360`, p.009 |
| RT render order | "The camera order in Scene config must correspond to the logical order of the cameras… the render targets used in subsequent render targets must be rendered **before** them." Wrong order "can cause some objects to lag." | Rule | `:367-372`, `:422-425`, p.009–010 |
| Clear depth | "**Clear depth should be enabled for the first camera and RTT**, especially if there are 3D objects." | Rule | `:434`, p.011 |
| Live/Capture | "If there is a Live Target (with Screen Region in Live mode), it **must have Capture Target**." | Rule | `:435`, p.011 |
| MSAA scope | "MSAA is enabled **only for 3D cameras with 3D objects** that require it… for 2D objects it is not needed, as it does not bring any visual changes and will only load the user's device unnecessarily." | Rule | `:436-439`, p.011 |
| MSAA cost | "MSAA has some impact on performance. If it's not giving you a noticeable visual benefit, you could disable it." | Target | `:224-229`, p.006 |
| MSAA-off architecture | "If MSAA is disabled, **use one RTT for FE and 3D cameras**." | Rule | `:460`, p.012 |
| OIT | "turn on Order independent transparency… **only for Lenses where it has a meaningful visual impact, as OIT has a significant cost**. The **four layer mode is recommended**… over the other OIT modes." | Target | `:237-240`, p.006 |
| Texture compression | "Performance Texture Compression uses **six times less RAM for RGB** textures, and **four times less for RGBA**"; Performance compression is the default | Target | `:270-272`, `:316-322`, p.007–008 |
| Mipmaps | "Using Performance compression **and enabling mipmaps** is optimal for FPS. Mipmaps are crucial to reduce **memory bandwidth** and improve frame rate." | Target | `:241-250`, p.006–007 |
| Texture max size | "**No texture should exceed 2048 × 2048**"; solid colour → 4×4 or a constant node | Hard / Target | `:304`, `:306-307`, p.008 |
| Texture space/reuse | "Don't allow **> 50 % empty space**"; "attempt to reuse textures where possible… Too many unique textures can cause your Lens to be **invalid**." | Target / Rule | `:464-469`, `:329-331`, p.012, p.009 |
| Face-mask texture sizes | eye colour 64×64; lips 250 px longest side; lashes/eyeshadows 300 px; blush/face paint 450 px | Target | `:471-481`, p.012–013 |
| 2D texture output bound | "The maximum resolution that the Lens in Snapchat can output is 720×1280, so 2D textures… should not exceed this size." | Hard | `:487-489`, p.013 |
| Vignette/gradient/one-colour textures | 32×32 / 64×64; gradients 1×32 or 1×64; one-colour 1×1 | Target | `:532-536`, p.014 |
| Material simplicity | "PBR and Uber materials are complex and using them increases Lens Activation Time. For basic elements, it's better to use **Unlit**."; static bools over dynamic; each non-identical graph compiles its own shader | Target | `:656-660`, `:185-190`, p.017, p.005 |
| VFX/particles | reduce particle counts, avoid overlapping emitters | Target | `:251-254`, p.007 |
| Scripting | "tie logic to **events** rather than per frame updating… only use the script update event if you're unable to get the desired functionality"; cache values instead of re-fetching via API | Target | `:255-260`, p.007 |
| RAM: object count | "keep the number of objects as low as possible" | Target | `:267-269`, p.007 |
| RAM: animation | "stay under **100 joints**"; "avoid [Blend Shape] due to higher memory usage"; vertex animation is costly | Target | `:276-282`, p.007 |
| Animation length | "keep your animations to be **less than 18 seconds**" | Target | `:289-292`, p.008 |
| Triangle budget | "under [N] total triangles, or **60,000 triangles** for meshes that have joints or skinning" (static figure dropped by OCR) | Target | `:297-300`, p.008 |
| Vertex formats / compression | "use the smallest vertex attribute formats, and **Draco compression**" | Target | `:297-303`, p.008 |
| Loading in parts | "Breaking Lenses into scenes or parts… load and show parts of your Lenses only when you need it"; Lens Cloud/prefabs | Target | `:203-217`, p.005–006 |
| Face-effect rules | second-person render orders identical to first person (exception Face Stretch +1); "EyeColor must have Rotation enabled"; "**no more than 10 liquefies** on one render order and face index inside one RTT, otherwise it will **crash**" | Rule / Hard | `:568-582`, p.015–016 |
| Material depth flags | "turn off Depth Test, Depth Write, Two sided, and Alpha" where not needed; 2D materials should disable depth test/write | Target | `:611-616`, p.017 |
| Ray tracing | allowlist the RT Lens and ship a non-RT fallback on older devices | Target | `:593-596`, p.016 |

### 3.3 CPU and GPU optimization rules (#25)

| # | Capability | Requirement | Source |
|---|---|---|---|
| G1 | Eliminate unnecessary render passes | remove passes with no draw calls, whose output is unused, or that can be merged (same FBO/attachments, compatible load/store, no barriers) | `gpu_tips.txt:125-139`, p.005 |
| G2 | Minimise load/store | use Clear / Don't-care where a load or store is unnecessary; attachments are bandwidth-expensive | `:170-190`, p.006 |
| G3 | Avoid `discard` for Early-Z | "a `discard` instruction within a shader **automatically disables Early-Z**"; also `gl_FragDepth` modification and alpha-to-coverage | `:227-263`, p.007–008 |
| G4 | Early-Z acceleration | documented FPS rows 45.16 → 60.51 in the largest delta in the doc | `:230-252`, p.007–008 |
| G5 | Texture/depth formats | D24S8 over D32S8 (−20 % memory); **ASTC** for colour textures (up to 8×); **R16F/RG16F for post buffers** | `:288-303`, p.009 |
| G6 | Geometry complexity | reduce triangles, LOD by distance, merge meshes to cut draw calls, frustum/occlusion culling | `:304-326`, p.009–010 |
| G7 | Remove unnecessary attachments | colour/depth/stencil attachments cost bandwidth even unused; use transient/Dont-care | `:327-341`, p.010 |
| G8 | Shader precision | "use the **lowest adequate precision**"; `highp` only for depth/screen-space; documented FPS 45.16 → 54.80 | `:342-383`, p.010–011 |
| G9 | Back-face culling | avoid rendering back-faces of solid objects (`VK_CULL_MODE_NONE` analogue) | `:411-421`, p.011–012 |
| G10 | Overdraw in UI/overlay | eliminate superfluous overdraw, enable depth test/culling, render front-to-back | `:436-449`, p.012 |
| C1 | GPU-bound signature | "GPU completion itself exceeds **25 ms**" | `:75-78`, p.003–004 |
| C2 | CPU-bound signature | GameThread/RenderThread delaying QueuePresent vs VSync | `:60-63`, p.003 |
| C3 | Tooling | Perfetto (core assignment/thread execution), simpleperf (function hotspots), RenderDoc/AGI (pass/draw inspection) | `:51-111`, `:246-250`, p.003–012 |

### 3.4 Tracing, QA and sustained-performance protocol (#26)

| Capability | Requirement | Source |
|---|---|---|
| Categories | game trace set `{sched, freq, idle, am, wm, gfx, view, sync, binder_driver, hal, dalvik}` | `benchmarking.txt:22-23`, p.001 |
| Buffer sizing | 10 MB per CPU core ≈ 20 s (15 MB/core if context-switch heavy); contiguity requirement | `:24-28`, `:36-39`, p.001–002 |
| Trust/overhead | kernel ground truth; "usually **less than 1 %**" overhead | `:14-19`, p.001 |
| Multithreading | game thread + render thread; "you should see your game occupying **at least 2 CPUs simultaneously**" | `:109-152`, p.004–005 |
| UI cost | "A good goal is to reduce the UI update time to **2-3 milliseconds**" | `:163-175`, p.005–006 |
| Power/affinity | keep memory-heavy threads on one CPU (L1/L2 locality); defer short-duration work (audio, workers, choreographer) to slow CPUs; discover topology, do not assume ordering | `:209-272`, p.006–008 |
| Thermal | "When the device reports thermal stress, **back off ongoing activities** to reduce power usage. For example, reduce the frame rate or polygon tessellation"; `addThermalStatusListener` with per-status actions NONE→SHUTDOWN | `:273-329`, p.008–009 |
| Touch-to-display / overstuffing | check the `SurfaceView` section; an overstuffed buffer makes pending buffer draws oscillate 1↔2; use the **Android Frame Pacing API** | `:330-355`, p.010–011 |
| Resolution reduction | downsampling non-UI assets is acceptable, best done in post-processing; never downscale UI | `:357-366`, p.011 |
| Vsync arithmetic | a frame starting a few ms late misses the display window and waits a full period (33 ms at 30 FPS) | `:367-398`, p.011–012 |
| Memory | watch `kswapd` call frequency as the out-of-memory signal | `:399-405`, p.012 |
| Thread state | sleeping ⇒ lock contention or GPU wait; blocked on I/O ⇒ over-reading or thrashing; on-device traces are `.ctrace` | `:406-430`, p.012–013 |
| Sustained drift | "framerate deteriorates **within the first 45-50 minutes** of gameplay" | `:176-185`, p.006 |

### 3.5 Capability-model caveats (what the reference does *not* say)

- Snap **never documents a governor**: no tier ladder, no hysteresis/backoff constants, no promotion policy, no warm-up window, no tracker-cadence floor. Every such Xelvic construct is a design choice, audited for internal correctness and for whether it achieves the documented outcome — never claimed as reference parity.
- Snap **never documents "device clusters" or Tier A/B/C** in these three documents. The `TierPolicy` "Snap Device Cluster Quality Tier Policy" label in the mapping PDF is Xelvic's own framing.
- Snap's FPS/RAM/SIZE/LAT numbers are **Lens-package** targets measured in Snapchat; they are not per-pass or per-frame budgets. Xelvic's 1080×1920 RT byte budget (128 MB) and 50 MB unzip cap are its own constructs.
- The Early-Z and precision FPS tables (45.16→60.51, 45.16→54.80) come from a **game renderer**, not a camera/beauty pipeline. Direction and mechanism transfer; magnitudes do not.
- LAT is measured on "our benchmark device", never named; Xelvic must pick its own reference device and cannot reproduce Snap's number.

---

## 4. Xelvic's existing performance architecture and execution pipeline

This section traces the *actual runtime*, not the declarations. It is the factual basis for every matrix verdict in §5.

### 4.1 Policy core — the three planes and the ladder

`PerformanceGovernor` separates three planes that Snap's documents conflate at the Lens level (`PerformanceGovernor.kt:150-176`):

1. **Capability plane** (`DeviceCapability`) — static, measured once: `isLowEndDevice`, starting tier (A or B), starting analysis size, starting texture cap, and a ceiling. Note the ceiling is **always `Tier.A`** (`PerformanceGovernor.kt:168`), so the ceiling currently constrains nothing ([`composeEffectiveTier`, :205-212](app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt#L205-L212)).
2. **Runtime plane** (`currentTier`) — moved by the governor from load.
3. **Content plane** (`packageMinTier`) — the Lens's declared floor; `TierPolicy.clampToMinTier` raises the runtime tier to it (`TierPolicy.kt:140-155`).

The composed tier feeds `TierPolicy.resolveEffectiveTier`, which resolves the package's `tiers[tier]` override set (`showNodes`/`hideNodes`/`disabledBehaviors`/`disabledPasses`/`passScaleOverrides`/`paramOverrides`/`textureMaxSize`/`disableMsaa`/`disableTaa`) and falls back to the nearest available tier for single-tier packages (`TierPolicy.kt:38-79`).

**Degradation ladder** (`degradeOneStep`, `PerformanceGovernor.kt:881-994`), in priority order:
1. tracker cadence 30 → 24 → 20 → 15 Hz (`:887-897`);
1b. analysis long-edge to `minAnalysisLongEdgePx` (`:899-911`);
1c. TAA off, then MSAA off (`:913-928`) — labelled "R6" and explicitly "a render-cost knob, not a package visual tier";
2. package tier A→B→C with texture-cap alignment (`:935-958`);
3. texture cap 1024 → 512 → 256 (`:960-967`);
4. occluder segments 16×24 → 12×18 → 8×12 (`:969-982`);
5. preview quality reduced, **only** with `allowPreviewQualityReduction` (`:984-991`).

Steps 2–5 are gated on `allowVisualTierDemotion`, which is true only for frame-p95 / thermal / memory overload, **never** for tracker age or cost (`:790-793`, `:930-933`). The `enableTrackerCostThrottle` path is off by default (`:50`, `:795-799`), so — as the class documents — high result-age or high conversion+inference never demote visual quality (`:19-29`).

**Hysteresis** (`evaluate`, `PerformanceGovernor.kt:769-871`): a strict 3 s dwell window blocks any change (`:784-787`); demotion requires 1.5 s of sustained overload (`demoteDelayMs`, `:802-805`); promotion requires 3 s of sustained headroom (`promoteHeadroomMs`) plus the dwell (`:844-865`). Repeated frame-p95 demotions escalate a promotion backoff through 3/6/12/30 s ([`currentPromotionBackoffMs`, :396-404](app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt#L396-L404)), reset after 60 s stable on one tier (`:773-776`). Overload detection is `frameTimeP95Ms > 40 ms` **or** thermal ≥ MODERATE **or** memory pressure (`:789-792`).

**Warm-up** (`:517-549`): 3 s default, 5 s after a GPU-delegate switch; during warm-up `resultAgeMs` and conversion/inference are excluded from decisions, a single isolated > 100 ms frame is ignored for the p95 window (consecutive hitches are not), and headroom does not accumulate. Warm-up ends early when `warmupResourceReady` reports prepared resources — it is resource-aware, not purely time-based (D7).

**QualityPlan** (`QualityPlan.kt:14`): an immutable, epoch-stamped snapshot published once per frame at the render boundary by `publishQualityPlan` (`PerformanceGovernor.kt:230-260`), consumed by preview, still-photo and offscreen via `currentQualityPlan` (`:266-273`). A tier change is an epoch boundary that re-anchors behavior springs ([`:250-256`](app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt#L250-L256); `TierPolicy.kt:93-96`). This D4 contract has dedicated tests (`GovernorPreloadStep6UnitTest.testQualityPlanConsistentAcrossRenderPaths`, `…IsImmutableAcrossTierTransition`, `…ConcurrentReadsSeeConsistentSnapshots`).

### 4.2 Frame loop, telemetry inputs and the frame-time signal

`XelvicGlSurfaceView.onDrawFrame` runs continuously ([`:320`](app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt#L320)) and, once per frame, records a frame interval into the governor ([`:909-918`](app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt#L909-L918)):

```
governor.recordFrameDuration(
    durationMs = frameIntervalMs, nowMs = nowElapsedNs/1e6,
    resultAgeAtRenderMs = resultAgeMs, currentTrackerHz = trackerHz,
    drawCpuDurationMs = drawCpuDuration, isContinuousRender = isContinuous,
    conversionMs = convMs, inferenceMs = infMs)
```

`frameIntervalMs` is derived from the **main-thread Choreographer vsync timestamp**, normalised by the number of GL frames drawn since the last vsync to avoid double-counting (`:746-770`). It is gated on `RENDERMODE_CONTINUOUSLY` (`:905`, `:710`). The governor converts the last 60 valid durations into p50/p95 with a pre-allocated scratch sort — zero allocation in the frame loop ([`computePercentiles`, :744-757](app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt#L744-L757)).

**This is the single most important measurement-validity observation in the audit:** the governor's overload signal is a *display-cadence* interval, not Snap's FPT (CPU frame-processing time, `Runtime_package_arc.txt:45-52`) and not GPU completion time (`gpu_tips.txt:75-78`). A vsync-locked 60 Hz device that is entirely healthy reports ≈16.6 ms; a device whose display caps at 30 Hz reports ≈33 ms, which sits above the 34 ms promotion headroom and stalls promotion regardless of how light the workload is. `drawCpuDurationMs` — the only CPU-side measure — is deliberately demoted to a debug stat (`PerformanceGovernor.kt:338-340`).

### 4.3 Adaptive tracker frequency and analysis resolution

**Cadence.** `CameraSession.submit` reads `governor.targetTrackerCadenceHz`, clamps it to 15–30 Hz, pushes it to the provider and the latency compensator, and applies a **cheap session pre-filter at 0.50 × the target period** to drop high-rate bursts before conversion ([`CameraSession.kt:882-905`](app/src/main/java/com/example/engine/capture/CameraSession.kt#L882-L905)). The provider applies a **second, stricter gate at 0.85 × the period** ([`MediaPipeFaceGeometryProvider.kt:2723-2742`](app/src/main/java/com/example/engine/perception/MediaPipeFaceGeometryProvider.kt#L2723-L2742)); the 0.50/0.85 pairing is documented so a frame that passes the session filter is never deferred twice. Every throttled or skipped `ImageProxy` is closed exactly once ([`CameraSession.kt:835-838`, :899-905](app/src/main/java/com/example/engine/capture/CameraSession.kt#L899-L905)). A separate `skipConversionIfPendingFresh` gate (default off) avoids converting a new frame while a staged frame is younger than 1.5 camera intervals and an inference is in flight (`MediaPipeFaceGeometryProvider.kt:2407-2424`).

**Analysis resolution.** `targetAnalysisSizePx` is pushed to the provider on submit and on effect changes ([`CameraSession.kt:911`, :664](app/src/main/java/com/example/engine/capture/CameraSession.kt#L911)), and an iris-tracking effect raises it to `irisAnalysisSizePx` (480 default, 320/480/640 selectable) scoped strictly to `requiresIris` filters (`PerformanceGovernor.kt:443-504`). See §0 finding 2 and §7 (S2-1) for the default-floor defect that makes the *downward* half inert.

Measured tracker rate is computed on a 500 ms window and fed back to the governor (`CameraSession.kt:201-217`), which stores it as `trackerRateHz` but — by design — does not use it in any decision (it is telemetry; the cost-throttle path that would use age/cost is default-off).

### 4.4 Where the plan meets the renderer

- `CompositionSurface.renderFrame` sets `governor.packageMinTier`, then **publishes** the plan and uses its `config` for behaviors, hidden nodes and pass handling ([`CompositionSurface.kt:398-421`](app/src/main/java/com/example/engine/render/CompositionSurface.kt#L398-L421)).
- `RenderGraph.render` receives `governor`, resolves `effectiveTier` from `governor.currentQualityPlan(effect)?.config` when no explicit `tierConfig` is passed ([`RenderGraph.kt:777-792`](app/src/main/java/com/example/engine/render/RenderGraph.kt#L777-L792)), consumes `governor.occluderLatSegments` for ellipsoid tessellation (`:793`, :1142-1143), applies `TierPolicy.isNodeVisibleInTier` per node, honours `disabledPasses` and `passScaleOverrides` via `PassGraph` ([`PassGraph.kt:234-250`](app/src/main/java/com/example/engine/render/PassGraph.kt#L234-L250)), and evicts superseded oversized textures when the tier cap falls (`RenderGraph.kt:788-792`).
- **AA is the exception.** `RenderGraph` computes `tierDisablesTaa` from a *fresh* `TierPolicy.resolveEffectiveTier` rather than the plan, and the live `renderGraph.render(...)` call omits `tierConfig` entirely ([`RenderGraph.kt:714-720`](app/src/main/java/com/example/engine/render/RenderGraph.kt#L714-L720); call site [`CompositionSurface.kt:471-486`](app/src/main/java/com/example/engine/render/CompositionSurface.kt#L471-L486)). `CompositionSurface.ensureSceneMsaa` does the same and, moreover, runs inside `executePass1Background` *before* the plan is published ([:1525](app/src/main/java/com/example/engine/render/CompositionSurface.kt#L1525) vs [:402](app/src/main/java/com/example/engine/render/CompositionSurface.kt#L402)). Only the still path passes the plan (`StillPipeline.kt:352-361`, `OffscreenRenderer` `tierConfig = tierConfig`). Consequence: `governorDisableTaa`/`governorDisableMsaa` are **published but not consumed on the live path**.
- `OitPolicy` is opt-in per camera and never appears in the ladder (`OitPolicy.kt:24`; no OIT reference in `PerformanceGovernor`). Snap calls OIT "a significant cost" (`Runtime_package_arc.txt:237-240`); the governor will not shed it under load.

### 4.5 Thermal and memory response

- `ThermalMonitor` registers `PowerManager.OnThermalStatusChangedListener` on API 29+ and `ComponentCallbacks2` for memory ([`ThermalMonitor.kt:155-176`](app/src/main/java/com/example/engine/governor/ThermalMonitor.kt#L155-L176)), started on `CameraController.start()` and stopped on pause/stop ([`CameraController.kt:345`, :382, :390, :998](app/src/main/java/com/example/camera/CameraController.kt#L345)).
- `queryThermalHeadroomIfNeeded` (API 30+, rate-limited to 1 s) is implemented ([`ThermalMonitor.kt:128-150`](app/src/main/java/com/example/engine/governor/ThermalMonitor.kt#L128-L150)) but its value is read **only by the debug HUD** ([`DebugOverlay.kt:951-962`](app/src/main/java/com/example/engine/debug/DebugOverlay.kt#L951-L962)); the governor's policy uses only the discretised status, and treats every level ≥ MODERATE identically.
- Memory pressure is latched from genuine `TRIM_MEMORY_*` levels and from `onLowMemory` (`ThermalMonitor.kt:219-236`), cleared on foreground/resume (`CameraController.kt:409-410`) and by `clearMemoryPressure` (`ThermalMonitor.kt:242-249`). Governor action on pressure is a single texture-cache trim to 50 % via `onMemoryTrimRequested` ([`XelvicGlSurfaceView.kt:303-305`](app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt#L303-L305), [`TextureCache.trimToFraction`, :499-511](app/src/main/java/com/example/engine/render/TextureCache.kt#L499-L511)). **`RtPool` has no trim/shrink path** (verified: no `trim` member in `RtPool.kt`), so the largest GPU allocation class is untouched by memory pressure.
- Low-end detection is RAM + core count only: `isLowRamDevice`, ≤ 3.6 GB total RAM, or ≤ 4 cores ([`ThermalMonitor.kt:40-57`](app/src/main/java/com/example/engine/governor/ThermalMonitor.kt#L40-L57)). No GPU/SOC class, no benchmark score, no thermal-headroom-at-start probe.

### 4.6 Diagnostics

- `LatencyProbe` is genuinely strong and zero-allocation: 5 s rolling windows for age, camera/tracker/render rates, GC-count delta at 2 Hz, per-stage conversion breakdown (unpack / YUV→RGB / bitmap copy / rotate-scale / MPImage build), queue / pending-wait / inference / idle-gap / pump-delay, prediction error, FOV/intrinsics, depth bits, warm-up flag and governor reason, all exportable as a 32-column CSV ([`LatencyProbe.kt:54-55`, :779-906, :1215-1273](app/src/main/java/com/example/engine/debug/LatencyProbe.kt#L1215-L1273)). It computes p50/p95 (not p99, contradicting the PDF) and masks two known 1080×1920 assumptions in `computeMaskMotionOffset` defaults.
- `DebugOverlay` renders a cached (~2 Hz) multi-line HUD including thermal label + headroom, governor summary with back-off and time-to-promotion, counters, mask-motion, iris-jitter buckets, and the R6 `RenderDiagnostics` RT/AA/OIT line ([`DebugOverlay.kt:799-1027`](app/src/main/java/com/example/engine/debug/DebugOverlay.kt#L799-L1027); `RenderGraph.diagnosticsSnapshot()` at [:291-311](app/src/main/java/com/example/engine/render/RenderGraph.kt#L291-L311)).
- `ReplayHarness` verifies **signal-layer** behaviour deterministically (jitter reduction, fast-motion bound, lifecycle transitions) ([`ReplayHarness.kt:17-300`](app/src/main/java/com/example/engine/debug/ReplayHarness.kt#L17-L300)). It does **not** replay or measure *rendering/performance*; there is no golden frame-time or golden-image perf harness.
- `PassExecutionRecord` carries a per-pass `durationMs` ([`PassGraph.kt:201-210`](app/src/main/java/com/example/engine/render/PassGraph.kt#L201-L210)) measured with `System.nanoTime()` around the CPU-side pass dispatch ([`RenderGraph.kt:903`, :1407-1420](app/src/main/java/com/example/engine/render/RenderGraph.kt#L1407-L1420)) — CPU command-submission time, not GPU pass time.

### 4.7 Category-8 integration surface

| Governor/policy output | Category-8 consumer | Reaches the renderer? |
|---|---|---|
| `targetTrackerCadenceHz` | `CameraSession` → provider dual gate | Yes |
| `targetAnalysisSizePx` (incl. iris) | `CameraSession.submit` → provider stage-2 downscale | Yes (but never below 320 by default) |
| `maxTextureSize` | `TierPolicy` cap + `TextureCache.evictOversized` | Yes |
| `occluderLatSegments` | `RenderGraph` ellipsoid tessellation | Yes |
| tier `showNodes`/`hideNodes`/`disabledBehaviors`/`disabledPasses`/`paramOverrides` | `SceneEvaluator`, `BehaviorRunner`, `PassGraph` | Yes |
| tier `passScaleOverrides` | `PassGraph.resolveEffectiveScale` | Yes (static per tier) |
| `governorDisableTaa` | `RenderGraph.taaPolicyActive` | **No on live**; n/a on still (TAA is live-only: `allowTemporalFrame=false`) |
| `governorDisableMsaa` | `CompositionSurface.ensureSceneMsaa` (live), `OffscreenRenderer.resolveStillSamples` (still) | **No on live; yes on still** (`OffscreenRenderer.kt:786-794`) |
| (no OIT control) | `OitPolicy` | n/a — no ladder step |
| `RtMemoryBudget` (128 MB) | `PackageValidator` at compile time only | Not at runtime |
| HUD `RenderDiagnostics` | `DebugOverlay` | Yes (telemetry) |

### 4.8 Lifecycle and stability

Pause/resume/stop paths finalise recording, stop the Choreographer, trim/suspend `TextureCache` + `PackagePreloader`, and release GL resources on the GL thread before `super.onPause()` with a bounded wait ([`XelvicGlSurfaceView.kt:575-641`](app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt#L575-L641)). Context loss is handled through `GlResourceOwner` generations and `RtPool.discardAllReferences` ([`RenderGraph.kt:371-418`](app/src/main/java/com/example/engine/render/RenderGraph.kt#L371-L418)). The provider has a watchdog that forces a GPU→CPU fallback after repeated resets ([`MediaPipeFaceGeometryProvider.kt:1963-2080`](app/src/main/java/com/example/engine/perception/MediaPipeFaceGeometryProvider.kt#L1963-L2080)). `PerformanceGovernor.reset` exists and is well-tested but is **never called from production code** (grep: zero call sites in `app/src/main/java`), so governor state is not re-initialised at a session/filter boundary beyond warm-up and memory-pressure clearing.

---

## 5. Snap-to-Xelvic capability comparison matrix

Status legend: **Eq** = Equivalent · **Pa** = Partial · **Ab** = Absent · **N/A** = Not Applicable. Evidence: `file.kt:line` (Xelvic) / `doc.txt:line`, p.NNN (Snap).

### Table A — Budgets, targets and quality ceilings (Snap #24)

| ID | Snap capability | Ref | Xelvic implementation | Status |
|---|---|---|---|---|
| P01 | LAT < 650 ms measured and enforced | `Runtime_package_arc.txt:20-23` p.001 | No activation-time probe or budget anywhere in `app/src/main/java` (grep `activation`/`firstFrame`: only video-recorder timestamps, `VideoRecorderPipeline.kt:243-328`) | **Ab** |
| P02 | FPS 30 target / > 15 floor as a governed target | `:48-50` p.002 | Governor uses frame-p95 thresholds 40 ms / 34 ms (`PerformanceGovernor.kt:75-76`); counts `droppedFramesCount` when > 40 ms (`:727-729`) but no FPS floor gate and no 15 FPS guard | **Pa** |
| P03 | Resident RAM ≤ 150 MB | `:51-52` p.002 | `TextureCache` 32 MB byte-budget (`TextureCache.kt:31`), RT budget 128 MB compile-time (`RenderResources.kt:188`, `RenderGraphContract`); no resident-RAM accounting or cap; RT pool not trimmed on pressure | **Pa** |
| P04 | Package size < 8 MB | `:53-55` p.002 | `PackageValidator.MAX_PACKAGE_BYTES` = **50 MB** (`PackageValidator.kt:47`); `budgets.maxPackageBytes` whitelisted but unparsed (`:70`; `Compiler.kt` has 0 `budgets` refs) | **Pa** |
| P05 | ≤ 1 ML component | `:230-232` p.006 | Single MediaPipe `FaceLandmarker` (`MediaPipeFaceGeometryProvider`, one tracker, one dispatch thread `:1001-1020`) | **Eq** |
| P06 | RTT count minimised | `:221-223`, `:358-360` p.006/p.009 | `RtPool` reuses named + temp targets with zero per-frame allocation (`RtPool.kt:12-16`); compile-time `MAX_RENDER_TARGETS=8`/`MAX_CAMERAS=4` (`RenderResources.kt:183-191`, `RenderGraphContract`); no runtime RTT count cap or sharing metric | **Pa** |
| P07 | Two cameras share one RT for performance | `:221-223` p.006 | Multi-camera supported (`MAX_CAMERAS=4`); each non-scene camera acquires its **own** named RT (`RenderGraph.kt:1651-1659`); no camera-to-RT fan-in/sharing path | **Pa** |
| P08 | RT render order + chaining + dependency ordering | `:367-372`, `:422-425` p.009–010 | `renderGraph.renderTargets`/`cameras`/`scene` model, `$rt:` reads/writes, cycle/order validation (R6), per-camera post chaining (`RenderGraph.kt:1636-1795`; `PackageValidator.kt:954-1000`) | **Eq** |
| P09 | Clear depth on the first camera/RTT | `:434` p.011 | Canonical `CLEAR_DEPTH` stage clears depth (`RenderGraph.kt:1115-1119`) and per-camera `clearDepth` is honoured (`:1679-1682`) | **Eq** |
| P10 | Live target ≠ Capture target | `:435` p.011 | R2: overlay rendered separately, never into the Capture target (`CompositionSurface.kt:479`; `RenderGraph.renderOverlayOnly` :1437; capture-resolution split :823-824) | **Eq** |
| P11 | Overlay target at native resolution, never captured | `:435` p.011 | R2.1/R1.3d deliver exactly this (`DeviceGoldenGates.kt:46-56`, :166-178) | **Eq** |
| P12 | MSAA only for 3D content | `:436-439` p.011 | `MsaaPolicy.has3DContent` gates on model/faceMesh/occluder on selected layers (`MsaaPolicy.kt:40-54`) | **Eq** |
| P13 | MSAA off ⇒ one RTT for FE + 3D cameras | `:460` p.012 | Xelvic always renders the scene camera into one `$scene` target; there is no FE/3D RTT split to collapse | **N/A** |
| P14 | OIT opt-in + four-layer mode | `:237-240` p.006 | R7 opt-in per camera, `OitPolicy.MAX_LAYERS = 4`, peel fall-back to sorted pass (`OitPolicy.kt:12`, `RenderGraph.kt:1231-1269`) | **Eq** |
| P15 | Hardware texture compression (Performance/ASTC) | `:270-272`, `:316-322` p.007–008 | `AstcSupport` parses/uploads `.astc` with `glCompressedTexImage2D` and extension detection (`AstcSupport.kt:13-94`); shipped packages use PNG/WebP with fallback, no ASTC assets in `assets/filters/` | **Pa** |
| P16 | Texture ≤ 2048² | `:304` p.008 | `PackageValidator.MAX_TEXTURE_DIMENSION = 2048` (`PackageValidator.kt:52`); `TextureCache.computeBoundedDimensions` caps at 2048 (`TextureCache.kt:41-54`) | **Eq** |
| P17 | Mipmaps for bandwidth/FPS | `:241-250` p.006–007 | GLB sampler mip filters honoured (`GlbLoader.kt:305`, :1107-1127); cached PNG/JPG textures use `GL_LINEAR` min filter (no mipmap generation) (`TextureCache` upload path) | **Pa** |
| P18 | Texture reuse, ≤ 50 % empty space | `:464-469`, `:329-331` p.012/p.009 | LRU cache keyed by asset path reuses textures (`TextureCache.kt:16-31`); no empty-space analysis or unique-texture validity limit | **Pa** |
| P19 | Face-mask texture size targets (64/250/300/450 px) | `:471-481` p.012–013 | No validator for face-mask texture dimensions | **Ab** |
| P20 | 720×1280 max 2D output | `:487-489` p.013 | Xelvic capture resolution follows the encoder/stream, not a 720×1280 Lens output budget | **N/A** |
| P21 | Prefer simple materials / Unlit over PBR-Uber | `:656-660` p.017 | Templates `unlit`/`lambert`/`pbr`/`faceTexture` exist with distinct programs (`MaterialRegistry.kt`); no validator metric or load-time cost model penalising PBR | **Pa** |
| P22 | Static bool params over dynamic | `:185-190` p.005 | Xelvic has no material-graph authoring surface; only `float`/`vec3` params (`PackageValidator.kt:139-144`) | **N/A** |
| P23 | VFX particle overlap control | `:251-254` p.007 | No particle system in the SDK | **N/A** |
| P24 | Event-driven logic over per-frame | `:255-260` p.007 | `BehaviorRunner.step` and `SignalBus.evaluate` run every frame (`CompositionSurface.kt:410-421`); triggers exist but evaluation is frame-driven | **Pa** |
| P25 | Object-count budget | `:267-269` p.007 | `MAX_NODES = 128` hard cap (`PackageValidator.kt:48`); no Snap-aligned scene-object budget | **Pa** |
| P26 | Animation rig < 100 joints | `:276` p.007 | `MAX_JOINTS = 32` enforced at load with `jointBudgetExceeded` reported (`GlbLoader.kt:33-37`, :369-377) — stricter than the reference | **Eq** |
| P27 | Blendshape memory caution | `:277-279` p.007 | Morph targets capped at 8 (`GlbLoader.kt:35`); blendshapes are core to the tracker and always evaluated | **Pa** |
| P28 | Animation length < 18 s | `:289-292` p.008 | No clip-length validation | **Ab** |
| P29 | Triangle budget (100k / 60k skinned) | `:297-300` p.008 | No triangle or draw-call cap at validation or runtime (only GLB structural checks) | **Ab** |
| P30 | Draco / mesh compression | `:297-303` p.008 | `GlbLoader` has no Draco decoder | **Ab** |
| P31 | Smallest vertex attribute formats | `:297-303` p.008 | GLB accessor types drive attribute layout; no format-minimisation audit or validator | **Pa** |
| P32 | LOD by camera distance | `:304-326` (and #25 G6) | Tier-based node show/hide and per-tier pass scale exist; no distance-based mesh LOD selection in `ModelRenderer` | **Pa** |
| P33 | Project hygiene treated as a QA criterion | `:81-164`, `:165-170` p.003–004 | `DeviceGoldenGates` registry exists but is Category-8-scoped (`DeviceGoldenGates.kt:11-33`); no authoring-hygiene or perf-submission check | **Pa** |
| P34 | Load the Lens in parts / on demand | `:203-217` p.005–006 | `PackagePreloader` distributes GPU uploads across frames and suspends on pause (`PackagePreloader.kt`, `XelvicGlSurfaceView.kt:791`); no on-demand scene streaming | **Pa** |

### Table B — CPU/GPU optimization rules (Snap #25)

| ID | Snap capability | Ref | Xelvic implementation | Status |
|---|---|---|---|---|
| P35 | Remove empty / unused render passes | `gpu_tips.txt:125-139` p.005 | Declared pass graph executes what is declared; no zero-draw or unused-output detection/removal (a package can declare a pass that draws nothing) | **Pa** |
| P36 | Minimise load/store ops (clear / Don't-care / invalidate) | `:170-190` p.006 | No `glInvalidateFramebuffer` / `GL_DONT_CARE` usage anywhere (grep: 0 hits in `app/src/main/java`) | **Ab** |
| P37 | Avoid `discard` to preserve Early-Z | `:227-263` p.007–008 | R4c splits discard-free `opaqueCore` from discard-based `opaqueMask` with front-to-back sorting (`RenderGraph.kt:1185-1199`); `discard` remains in alpha-mask materials, iris recolor and the OIT peel (`MaterialRegistry.kt:100`, :266, :621-623; `RecolorPass.kt:121-159`) | **Pa** |
| P38 | Early-Z via front-to-back opaque ordering | `:230-252` p.007–008 | `sortOpaqueFrontToBack` before the opaque draws (`RenderGraph.kt:1188-1199`); R4a device gate tracks Early-Z + overdraw (`DeviceGoldenGates.kt:119-153`) | **Eq** |
| P39 | D24S8 depth-stencil | `:288-303` p.009 | `GlDepthFormat.STENCIL_INTERNAL_FORMAT = GL_DEPTH24_STENCIL8`, D24 default (`GlDepthFormat.kt:11-23`) | **Eq** |
| P40 | Half-float (R16F/RG16F) post intermediates | `:288-303` p.009 | R6 FP16 named RTs + FP16 post ping-pong (`PostRenderer.kt:59-66`; `Category8R6HardeningUnitTest.postPingPongFormat_matchesTargetInternalFormat`) | **Eq** |
| P41 | Geometry reduction / culling | `:304-326` p.009–010 | Occluder ellipsoid segments are governor-degradable (`RenderGraph.kt:1142-1143`); no frustum/occlusion culling for props | **Pa** |
| P42 | Remove unnecessary attachments | `:327-341` p.010 | Named RTs take depth only when declared/needed (`RenderGraph.kt:1657`); no transient/Don't-care attachment policy | **Pa** |
| P43 | Lowest adequate shader precision | `:342-383` p.010–011 | Mixed and deliberate: `mediump` in most programs, `highp` for TAA and depth-consuming paths, one `lowp` (`MaterialRegistry.kt:79/181/403/503`; `TaaRenderer.kt:34/59`; `PostRenderer.kt:980`); not lint-enforced | **Pa** |
| P44 | Back-face culling | `:411-421` p.011–012 | `GL_CULL_FACE` + `glCullFace(GL_BACK)` for models and face mesh (`ModelRenderer.kt:411-414`, `FaceMeshRenderer.kt:990-993`); disabled in the offscreen photo path (`OffscreenRenderer.kt:627`) | **Pa** |
| P45 | Overdraw minimisation in UI/overlay | `:436-449` p.012 | Opaque sorted front-to-back; overlays are a single screen-space pass (`RenderGraph.kt:1352-1359`); no occlusion skip for full-screen beauty passes | **Pa** |
| P46 | GPU debugger workflow (RenderDoc / AGI / Mali) | `:246-250` p.005–012 | No GPU debugger integration or capture artefacts in-repo | **Ab** |
| P47 | GPU completion timing | `:75-78` p.003–004 | No GL timer query / `EXT_disjoint_timer_query` (grep: 0 hits); `drawCpuDurationMs` cannot see GPU-bound frames | **Ab** |
| P48 | CPU-bound vs GPU-bound discrimination | `:60-63`, :75-78 | Frame interval + CPU `drawCpuDurationMs` + `eglSwapBuffers`-adjacent timing exist as separate numbers; no present/GPU-wait attribution | **Pa** |
| P49 | Function-level CPU profiling (simpleperf) | `:103-111` p.004 | Absent | **Ab** |
| P50 | Keep memory-heavy threads on one CPU | `benchmarking.txt:209-225` p.006 | Render thread priority toggle NORM/HIGH (`XelvicGlSurfaceView.kt:82-122`); analysis on its own executor/dispatch thread; **no CPU affinity or topology discovery** | **Pa** |
| P51 | Defer short-duration work to slow CPUs | `:226-272` p.007–008 | `sched_setaffinity` is native-only; no JNI shim exists | **Ab** |
| P52 | Thermal API → back off work | `:273-329` p.008–009 | Governor demotes on thermal ≥ MODERATE (`PerformanceGovernor.kt:789-792`); every level ≥ MODERATE triggers the same single ladder step; headroom not used in policy | **Pa** |
| P53 | Android Frame Pacing API / swap interval | `:353-355` p.011 | No frame-pacing API use or `eglSwapInterval` configuration (grep: 0 hits); continuous render with vsync-derived measurement only | **Ab** |
| P54 | Downsample non-UI assets in post | `:357-366` p.011 | Effect-declared `passScaleOverrides` (0.125–1.0) and half/quarter post temps exist (`PassGraph.kt:248-250`, `RtMemoryBudget.kt:54-58`); not governor-driven | **Pa** |
| P55 | Vsync-miss / jank detection | `:367-398` p.011–012 | Choreographer vsync interval + `droppedFramesCount` (frames > 40 ms) (`XelvicGlSurfaceView.kt:746-770`; `PerformanceGovernor.kt:727-729`); no display-window-miss or pending-buffer detection | **Pa** |

### Table C — Tracing, QA and sustained-performance protocol (Snap #26)

| ID | Snap capability | Ref | Xelvic implementation | Status |
|---|---|---|---|---|
| P56 | System-trace hooks + category set | `benchmarking.txt:20-84` p.001–003 | No `android.os.Trace`/`androidx.tracing` sections and no Perfetto/Systrace config (grep: 0 hits); only the Category-8 gate *description* mentions Perfetto (`DeviceGoldenGates.kt:73-77`) | **Ab** |
| P57 | Thread-state analysis | `:406-430` p.012–013 | Absent — no kernel-visible thread state | **Ab** |
| P58 | Game-thread / render-thread split | `:109-152` p.004–005 | Analysis executor + dedicated `XelvicDispatchThread` + GL render thread, with a lock-free single-slot handoff (`MediaPipeFaceGeometryProvider.kt:54-62`, :1001-1020) | **Eq** |
| P59 | UI update ≤ 2–3 ms | `:163-175` p.005–006 | HUD strings cached at ~2 Hz and reused (`LatencyProbe.formatCachedHudLine`, `DebugOverlay.refreshCachedHudStringsIfNeeded` :799-813); the HUD's own cost is not measured | **Pa** |
| P60 | Thermal status listener scaffold | `:273-329` p.008–009 | `ThermalMonitor` implements the documented `addThermalStatusListener` shape and status ladder (`ThermalMonitor.kt:27-33`, :155-176) | **Eq** |
| P61 | Touch-to-display latency | `:330-348` p.010 | `ageAtRenderMs` is the capture→render age proxy (`LatencyProbe.kt:779-833`); no input→display measurement | **Pa** |
| P62 | Overstuffed-buffer detection | `:330-348` p.010 | Absent — no `SurfaceView` pending-buffer sampling | **Ab** |
| P63 | Memory reclaim (kswapd) monitoring | `:399-405` p.012 | `ComponentCallbacks2` trim latch (`ThermalMonitor.kt:219-236`); no `kswapd`/`pgscan` sampling or soak-level trend | **Pa** |
| P64 | Sustained soak / 45–50 min drift protocol | `:176-185` p.006 | Absent — no soak harness or t=0→t=10 min comparison | **Ab** |
| P65 | Repeatable cross-device benchmark harness | `:22-28`, `Runtime_package_arc.txt:166-170` | `ReplayHarness` replays *signal* deterministically (`ReplayHarness.kt:17-300`); no perf harness, scripted scenario or device matrix runner | **Pa** |
| P66 | Per-device baseline + regression gate | `Runtime_package_arc.txt:20-24` p.001 | `DeviceGoldenGates` is a machine-checkable registry but Category-8-scoped and **not executed on devices** (Category-8 device verification outstanding); no Category-9 gate | **Pa** |
| P67 | CPU frequency/state residency visibility | `benchmarking.txt:236-245`, :406-430 | Absent | **Ab** |

### Table D — Governor, adaptation and checklist specifics (Category 9)

| ID | Capability | Ref | Xelvic implementation | Status |
|---|---|---|---|---|
| P68 | Device capability profiling & Tier A/B/C | checklist; `TierPolicy.kt:1-11` | Capability plane (starting tier/size/texture/ceiling) from RAM+cores only (`ThermalMonitor.kt:40-57`, `PerformanceGovernor.kt:154-170`); no GPU/SOC/thermal-at-start profiling | **Pa** |
| P69 | CPU/GPU workload scheduling | checklist | Render-thread priority toggle, dedicated analysis/dispatch threads, distributed texture uploads (1/frame) (`XelvicGlSurfaceView.kt:82-122`, :791); no affinity, no GPU arbitration | **Pa** |
| P70 | Frame pacing / FPS stability | `benchmarking.txt:330-398` | Vsnyc-derived p50/p95, hysteresis, `droppedFramesCount`; no pacing API or present-time control | **Pa** |
| P71 | Latency telemetry (p50/p95 stage timings) | checklist; `Runtime_package_arc.txt:45-52` | Rich zero-alloc `LatencyProbe` with p50/p95 age, per-stage conversion, inference, idle gaps, GC delta, CSV (`LatencyProbe.kt:33-55`, :779-1273) | **Eq** |
| P72 | Bottleneck attribution | `gpu_tips.txt:60-78` | CPU self-timing + frame interval only; no GPU time, no present wait, no per-pass GPU cost (`PassExecutionRecord.durationMs` is CPU dispatch time `RenderGraph.kt:1407-1420`) | **Pa** |
| P73 | Thermal management ladder | `benchmarking.txt:273-329` | Status listener → one ladder step per dwell at ≥ MODERATE; identical response for MODERATE..SHUTDOWN; headroom is HUD-only | **Pa** |
| P74 | Memory-pressure handling | checklist | Genuine-pressure latch + texture trim to 50 % + foreground clear (`ThermalMonitor.kt:219-249`, `XelvicGlSurfaceView.kt:303-305`); RT pool untrimmed; no resident-RAM cap | **Pa** |
| P75 | Adaptive face-tracking frequency | checklist | 15–30 Hz cadence with 0.50 session + 0.85 provider dual gate and single-close ownership (`CameraSession.kt:882-905`; `MediaPipeFaceGeometryProvider.kt:2723-2742`) | **Eq** |
| P76 | Adaptive inference/analysis resolution | checklist | `targetAnalysisSizePx` + iris 320/480/640 scoping (`PerformanceGovernor.kt:443-504`); **cannot go below the default 320 floor — 256/224 unreachable** (`:49`, :899-911) | **Pa** |
| P77 | Dynamic rendering quality (tier / texture / occluder) | `Runtime_package_arc.txt:224-240`, checklist | A/B/C tiers, texture cap with eviction, occluder segment reduction, pass disable + scale, all plan-driven (`PerformanceGovernor.kt:935-982`; `RenderGraph.kt:788-793`) | **Eq** |
| P78 | Dynamic resolution (scene/target scale) | `benchmarking.txt:357-366`, #25 G6 | No scene-target resolution scaling; only static tier `passScaleOverrides` and effect-declared post temps | **Pa** |
| P79 | Tier promotion/demotion hysteresis | checklist | 3 s dwell + 1.5 s demote delay + 40/34 ms thresholds; `GovernorAndLightingE1UnitTest` proves non-oscillation at 41/30 ms (`PerformanceGovernor.kt:72-76`, :784-805) | **Eq** |
| P80 | Cooldown & promotion back-off/recovery | checklist | 3/6/12/30 s back-off, 60 s stability reset, `timeToPromotionMs` for HUD (`PerformanceGovernor.kt:78-80`, :396-404`, :567-584) | **Eq** |
| P81 | Resource lifecycle / allocation efficiency | checklist | Pre-allocated ring buffers and scratch sorts, pooled RTs, LRU texture cache, distributed uploads, GL-thread ownership + bounded release waits (`PerformanceGovernor.kt:406-410`; `RtPool.kt:12-19`; `TextureCache.kt:16-31`; `XelvicGlSurfaceView.kt:592-626`) | **Eq** |
| P82 | Runtime stability / watchdog / fallback | checklist | Provider watchdog with forced GPU→CPU fallback, stale-callback guarding, context-loss recovery, GLES3 install guard (`MediaPipeFaceGeometryProvider.kt:1963-2080`; `RenderGraph.kt:371-418`) | **Eq** |
| P83 | Performance HUD telemetry | `Runtime_package_arc.txt:37-52` p.002 | `DebugOverlay` cached HUD: thermal + headroom, governor reason/back-off/promo, counters, mask motion, iris jitter, RT/AA/OIT line (`DebugOverlay.kt:799-1027`) | **Eq** |
| P84 | Diagnostic export | checklist | 32-column in-memory CSV ring dump, zero per-frame allocation (`LatencyProbe.kt:1215-1273`) | **Eq** |
| P85 | Deterministic replay harness | checklist | Signal-layer jitter/fast-motion/lifecycle replay (`ReplayHarness.kt:17-300`); no render/perf replay | **Pa** |
| P86 | Cross-device scalability & graceful degradation | checklist | Two-class low-end detection + ladder + capability ceiling (+ content floor) (`ThermalMonitor.kt:40-57`; `PerformanceGovernor.kt:205-212`) | **Pa** |
| P87 | Cat-8 RT memory budget integration | Category 8 A1.6 | `RtMemoryBudget` models every allocation path and validates at compile time (`RtMemoryBudget.kt:30-212`; `PackageValidator.kt:1325-1486`); HUD exposes RT bytes; **no runtime governor action on the RT budget** | **Pa** |
| P88 | Governor AA demotion reaches MSAA/TAA on the live path | checklist + Cat-8 R3/R5 | `governorDisableTaa/Msaa` latched (`PerformanceGovernor.kt:913-928`) and published (`applyAaOverlays` :296-304), but `RenderGraph.kt:716-720` and `CompositionSurface.kt:1313-1322` re-resolve static `TierPolicy` instead of the plan; live call omits `tierConfig` (`CompositionSurface.kt:471-486`) | **Ab** |
| P89 | OIT participates in the degradation ladder | `Runtime_package_arc.txt:237-240` p.006 | `OitPolicy` is opt-in and never referenced by `PerformanceGovernor`; no step disables OIT under load | **Ab** |
| P90 | Quality-plan single source of truth | D4 contract | `QualityPlan` published once per frame, consumed by preview/photo/offscreen; dedicated tests (`QualityPlan.kt:14`; `PerformanceGovernor.kt:230-273`; `GovernorPreloadStep6UnitTest:631-753`) | **Eq** |
| P91 | Warm-up window (delegate/filter/rebind/resume) | checklist | 3 s / 5 s windows on governor + probe, resource-ready early exit, isolated-hitch immunity (`PerformanceGovernor.kt:517-549`; `CameraSession.kt:279-302`) | **Eq** |
| P92 | Predictive thermal-headroom policy | checklist; `benchmarking.txt:273-329` | `queryThermalHeadroomIfNeeded` implemented but read only by the HUD (`ThermalMonitor.kt:128-150`; `DebugOverlay.kt:951`) | **Ab** |
| P93 | Power/battery awareness | `benchmarking.txt:176-208` | No battery/charging/power-save awareness | **Ab** |
| P94 | Per-pass timing records | checklist | `PassExecutionRecord.durationMs` (CPU dispatch time, `System.nanoTime`) per executed pass (`PassGraph.kt:201-210`; `RenderGraph.kt:1407-1420`) | **Pa** |
| P95 | Render-target byte telemetry | checklist | `RtPool.totalAllocatedBytes/Targets` → `RenderDiagnostics` HUD line (`RtPool.kt:79-88`; `RenderGraph.kt:291-311`) | **Pa** |
| P96 | Capability ceiling plane | checklist | `capability.ceilingTier` exists but is hard-coded `Tier.A`, so it constrains nothing today (`PerformanceGovernor.kt:154-170`, :205-212) | **Eq** |
| P97 | Content floor (`minTier`) honoured | checklist | `clampToMinTier` prevents degrading past the Lens floor (`TierPolicy.kt:140-155`; `PerformanceGovernor.kt:206`) | **Eq** |
| P98 | Step-5 preview-quality reduction actually applied | checklist | `isPreviewQualityReduced` is set/cleared and shown on the HUD, but **no render path reads it**; Step 5 is a flag with no visual effect (`PerformanceGovernor.kt:307`, :984-991; grep: no consumer in `engine/render`) | **Ab** |
| P99 | Governor session reset across lifecycle | checklist | `reset()` is complete and tested but has **zero production call sites** (`PerformanceGovernor.kt:610-651`) | **Ab** |
| P100 | Declared package budgets enforced | `Runtime_package_arc.txt:20-55` | `budgets` is whitelisted only; `Compiler.kt` has 0 references; global caps (50 MB / 128 nodes / 64 behaviors) apply instead (`PackageValidator.kt:47-52`, :70) | **Ab** |

---

## 6. Coverage statistics

Counted directly from §5 (100 rows).

| Status | Count | Share of 100 | Share of 96 applicable |
|---|---:|---:|---:|
| Equivalent | 27 | 27 % | 28.1 % |
| Partial | 46 | 46 % | 47.9 % |
| Absent | 23 | 23 % | 24.0 % |
| Not Applicable | 4 | 4 % | — |
| **Total** | **100** | **100 %** | **100 %** |

Per-table breakdown:

| Table | Rows | Equivalent | Partial | Absent | N/A |
|---|---:|---:|---:|---:|---:|
| A — Budgets, targets, ceilings (#24) | 34 | 9 | 16 | 5 | 4 |
| B — CPU/GPU optimization (#25) | 21 | 3 | 12 | 6 | 0 |
| C — Tracing/QA/sustained (#26) | 12 | 2 | 5 | 5 | 0 |
| D — Governor/adaptation/checklist | 33 | 13 | 13 | 7 | 0 |
| **Total** | **100** | **27** | **46** | **23** | **4** |

Absent rows by theme: **instrumentation** (P01, P36, P47, P49, P51, P53, P56, P57, P62, P64, P67, P92, P93) — 13 of 23; **enforcement/wiring** (P88, P89, P98, P99, P100) — 5; **authoring-time constraints** (P19, P28, P29, P30) — 4; **GPU workflow tooling** (P46) — 1. This distribution is decisive: the absences are overwhelmingly *measurement and enforcement*, not *policy*.

---

## 7. Prioritized gap analysis

Severity: **S1** = capability is documented and its absence/mis-wiring is user-visible or invalidates the governor's core promise; **S2** = documented capability materially weakened or unreachable; **S3** = capability missing but impact bounded; **S4** = informational.

### S1-1 — The governor's AA demotion never reaches MSAA/TAA on the live path (P88)

- **Evidence.** `degradeOneStep` sets `governorDisableTaa`/`governorDisableMsaa` (`PerformanceGovernor.kt:913-928`); `applyAaOverlays` folds them into the published plan (`:296-304`). But `RenderGraph` computes `tierDisablesTaa` from `TierPolicy.resolveEffectiveTier(...)` because the live render call supplies no `tierConfig` ([`RenderGraph.kt:714-720`](app/src/main/java/com/example/engine/render/RenderGraph.kt#L714-L720); call site [`CompositionSurface.kt:471-486`](app/src/main/java/com/example/engine/render/CompositionSurface.kt#L471-L486)), and `CompositionSurface.ensureSceneMsaa` does the same for the MSAA allocation ([`:1313-1322`](app/src/main/java/com/example/engine/render/CompositionSurface.kt#L1313-L1322)), also running *before* the plan is published (`:1525` vs `:402`). The still path does pass the plan (`StillPipeline.kt:352-361`).
- **Root cause.** Two AA decision points re-resolve static policy instead of consuming the single published `QualityPlan`, breaking the D4 rule the rest of the render path follows.
- **Impact.** Under sustained overload the live preview keeps paying MSAA resolve bandwidth and TAA history cost that the governor believes it has shed; the AA step consumes a dwell cycle while changing nothing, delaying the steps that *do* work (tier/texture/occluder). Still photos and live video of the same moment can carry different AA settings.
- **Severity.** S1. **Depends on:** nothing; self-contained wiring fix.

### S1-2 — No instrument can see the real bottleneck (P01, P47, P56, P72, P92)

- **Evidence.** Zero `android.os.Trace`/Perfetto sections, zero GPU timer queries, zero LAT probe, zero present/GPU-wait attribution in `app/src/main/java`. The governor's overload signal is a Choreographer-vsync-derived interval (`XelvicGlSurfaceView.kt:746-770`, :909-918) and `drawCpuDurationMs` is explicitly a debug stat (`PerformanceGovernor.kt:338-340`). `PassExecutionRecord.durationMs` is CPU dispatch time (`RenderGraph.kt:1407-1420`).
- **Root cause.** Measurement was built inside the app, on the CPU, on the happy path; the reference's five highest-value signals (scheduler state, CPU frequency, GPU completion, thermal throttling, memory reclaim) are kernel/GPU-visible only.
- **Impact.** The governor cannot distinguish "CPU-bound", "GPU-bound", "display-capped", "thermally throttled" or "waiting on the encoder" — it sees one blended number. On a 30 Hz panel a healthy app reads ≈33 ms and can never accumulate the 34 ms promotion headroom, so quality is suppressed for a workload that is not slow. LAT cannot be measured, so the reference's only hard activation budget is unverifiable.
- **Severity.** S1. **Depends on:** nothing; new instrumentation layer.

### S2-1 — Adaptive analysis resolution is inert at its default floor (P76, P78)

- **Evidence.** `minAnalysisLongEdgePx` defaults to 320 (`PerformanceGovernor.kt:49`), the initial target is floored to it (`:181-183`), and step 1b cannot lower 320 because `256 >= 320` is false and `320 > 320` is false ([`:899-911`](app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt#L899-L911)). The declared low-end start (224) and mid step (256) are unreachable. `ANALYSIS_SIZE_LOW_PX`/`_MED_PX` are dead at defaults.
- **Root cause.** The "floor" default was set equal to the "high" size, conflating the minimum with the normal operating point.
- **Impact.** Tracker cadence adapts freely, but the CV workload's resolution — the dominant inference-cost lever — can never fall below 320 px (and cannot move at all for a non-iris effect already there). Snap's adaptive-ROI doctrine (`#03`/`#24`) is therefore only half-realised, and for non-iris effects the governor's advertised "analysis size" step is a no-op that still consumes a dwell cycle before the steps that work.
- **Severity.** S2. **Depends on:** S1-2 (to prove the win before lowering resolution).

### S2-2 — Thermal response has no depth and no prediction (P73, P92, P52)

- **Evidence.** Every status ≥ MODERATE triggers the same single ladder step per dwell (`PerformanceGovernor.kt:789-792`, :801-836); SEVERE/CRITICAL/EMERGENCY/SHUTDOWN get no differentiated action, and the class exposes `isThermalElevated`/`isThermalSevere` that the governor does not use (`ThermalMonitor.kt:254-263`). `queryThermalHeadroomIfNeeded` is HUD-only (`DebugOverlay.kt:951`).
- **Root cause.** The policy consumes a discretised status, not the continuous headroom it already knows how to query.
- **Impact.** The reference's "back off ongoing activities" is delivered as a slow generic step-down; a fast thermal ramp (device in a pocket, hot car) is not met with a proportional response, and the documented "before OS throttling drops FPS below 30" intent is not guaranteed.
- **Severity.** S2. **Depends on:** S1-2 (headroom must be correlated with frame time to be trusted).

### S2-3 — Memory pressure touches textures but not render targets (P74, P03)

- **Evidence.** `onMemoryTrimRequested` trims `TextureCache` to 50 % (`XelvicGlSurfaceView.kt:303-305`; `TextureCache.kt:499-511`). `RtPool` has no trim path (verified) and holds the largest GPU allocations (MSAA attachments, TAA history, OIT layers, post ping-pong — `RtMemoryBudget.kt:42-58`).
- **Root cause.** The trim callback predates the Category-8 RT expansion and was never widened.
- **Impact.** On a genuinely low-memory device the engine frees the cheap thing and keeps the expensive thing; the reference's "less RAM ⇒ less bandwidth ⇒ less heat" coupling (`Runtime_package_arc.txt:262-266`) is not served.
- **Severity.** S2. **Depends on:** Category-8 RT ownership (already in place via `RtPool.releaseNamed`/`releaseAll`).

### S2-4 — No budget the engine enforces at runtime; the size ceiling is wrong by 6× (P04, P100, P29)

- **Evidence.** `budgets` is only whitelisted (`PackageValidator.kt:70`); `Compiler.kt` never reads it (0 refs). Global caps: 50 MB package, 128 nodes, 64 behaviors (`:47-52`). No triangle/draw-call cap. Snap: 8 MB package, 100k/60k triangles (`Runtime_package_arc.txt:53-55`, :297-300).
- **Root cause.** Budgets were introduced as manifest metadata for authoring tools, never promoted to load-bearing engine constraints.
- **Impact.** A package can declare `< 8 MB` and ship at 49 MB unchallenged; declared frame/activation budgets do nothing. The reference's "the manifest is the contract" principle is unmet.
- **Severity.** S2. **Depends on:** S1-2 for the frame/activation numbers to be meaningful.

### S2-5 — Sustained performance is unmeasured (P64, P63, P65, P66)

- **Evidence.** No soak harness, no `kswapd`/memory trend, no repeatable scripted device scenario; `ReplayHarness` replays signal data only (`ReplayHarness.kt:17-300`); `DeviceGoldenGates` is Category-8-scoped and its device half is outstanding.
- **Root cause.** Verification has been unit/deterministic-first, which is excellent for policy and insufficient for sustained behaviour.
- **Impact.** The documented 45–50 min frame-rate deterioration (`benchmarking.txt:176-185`) and thermal-drift regression class are invisible to CI and to the team.
- **Severity.** S2. **Depends on:** S1-2 (instrumentation) and S1-1 (so load-shedding actually happens).

### S3-1 — Degradation ladder leaves cost centres untouched (P89, P98)

- **Evidence.** OIT has no ladder step although Snap calls it "a significant cost" (`Runtime_package_arc.txt:237-240`); `isPreviewQualityReduced` is set but read by no render path (`PerformanceGovernor.kt:307`, :984-991).
- **Impact.** The two most expensive optional render features are the two the governor cannot shed; Step 5 is a HUD-only illusion.
- **Severity.** S3. **Depends on:** S1-1 (same wiring fix).

### S3-2 — Capability model is boolean, and its ceiling is a no-op (P68, P96, P86)

- **Evidence.** `detectLowEndDevice` = RAM + cores (`ThermalMonitor.kt:40-57`); `ceilingTier = Tier.A` unconditionally (`PerformanceGovernor.kt:168`), making `composeEffectiveTier`'s ceiling clause dead.
- **Impact.** A 4-core/8 GB mid-range device with a weak GPU is classed "high-end" and starts at Tier A; no GPU/SOC-aware start; the ceiling plane is documentation, not code.
- **Severity.** S3. **Depends on:** S1-2 (needs a real device signal to calibrate).

### S3-3 — Authoring-time constraints unvalidated (P19, P28, P29, P30, P17, P15, P35)

- **Evidence.** No face-mask texture-size, animation-length, triangle, Draco, mipmap or empty-space validation; no zero-draw pass detection; ASTC is supported but unused by shipped packages.
- **Impact.** The SDK cannot tell an author their Lens violates the reference's texture/mesh budgets; the optimizations exist but are not exercised.
- **Severity.** S3. **Depends on:** nothing; adds validator surface only.

### S3-4 — Governor state is never reset in production (P99)

- **Evidence.** `reset()` is complete and tested (`PerformanceGovernor.kt:610-651`) and has zero production call sites.
- **Impact.** Back-off counters and transition reasons persist across filter switches and sessions; HUD "last reason" can describe a stale session.
- **Severity.** S3. **Depends on:** nothing.

### S4 — Informational

- The mapping PDF's Category-9 file descriptions overstate the code in three places (§2.1): half-res beauty is effect-declared, `TierPolicy` has no LOD index or mask-scale field, and `LatencyProbe` has no p99.
- `TierPolicy.resolveEffectiveTier`'s "nearest available tier" fallback (`TierPolicy.kt:72-78`) can silently apply a *different* tier's node/branch set for a single-tier package; this is intentional and tested, but it means the HUD's tier name and the applied override need not correspond for such packages.
- `computeMaskMotionOffset` hard-codes `1080×1920` viewport defaults (`LatencyProbe.kt:79-80`), which is correct for the shipped reference viewport but should be threaded from the live surface if HUD mask-metric accuracy matters on other geometries.

---

## 8. Cross-category integration and dependency analysis

### 8.1 Governor ⇄ Category 8 (render)

| Governor output | Cat-8 consumer | State | Consequence |
|---|---|---|---|
| `governorDisableTaa` | `RenderGraph.taaPolicyActive` | **Broken on live** (reads static tier); n/a on still (TAA live-only) | TAA not shed under load in preview |
| `governorDisableMsaa` | `CompositionSurface.ensureSceneMsaa` (live), `OffscreenRenderer.resolveStillSamples` (still) | **Broken on live** (reads static tier, pre-publish); honoured on still | Live MSAA attachment + resolve bandwidth not shed; live and still disagree |
| (none) | `OitPolicy` | **Missing** | OIT peel cost not shed |
| `maxTextureSize` | `TierPolicy` + `TextureCache.evictOversized` | Correct | Good: cap falls, oversized copies evicted |
| `occluderLatSegments` | `OccluderPass` via `RenderGraph` | Correct | Good |
| tier `disabledPasses` / `passScaleOverrides` | `PassGraph` | Correct | Good |
| `RtMemoryBudget` (compile-time) | `PackageValidator` | Compile-time only | No runtime budget arbitration |
| `RtPool.totalAllocatedBytes` | `RenderDiagnostics` HUD | Telemetry only | No governor action |

### 8.2 Governor ⇄ Category 1/2 (capture, CameraX)

- `targetTrackerCadenceHz` and `targetAnalysisSizePx` are honoured on every submit (`CameraSession.kt:882-911`), and the dual 0.50/0.85 gate is coherently designed (a frame passing the session filter is never deferred twice). This is a genuinely correct integration and should be preserved verbatim when the floor default is changed.
- Memory pressure is cleared at foreground (`CameraController.kt:409-410`) and the trim latch covers genuine `TRIM_MEMORY_*` plus `onLowMemory` (`ThermalMonitor.kt:219-236`) — correct handling of the "no memory-recovered callback" problem.
- `CameraXImageProcessorSource`'s `KEEP_ONLY_LATEST` choice means analysis back-pressure can never stall `Preview`; the governor's cadence gate is therefore additive, not load-bearing for preview liveness. This is the right architecture and matches the reference's producer/consumer guidance.

### 8.3 Governor ⇄ Category 3/4 (perception, signal)

- `measuredTrackerRateHz` is fed back (`CameraSession.kt:201-217`) but not used in policy; the tracker-cost throttle that would consume it is default-off by explicit design. The dependency is therefore **telemetry-only**, which is internally consistent (visual quality must not be demoted by tracker cost) but leaves an unused adaptive lever.
- Warm-up interacts correctly with the signal layer: a tier change re-anchors springs (`PerformanceGovernor.kt:250-256`) and springs stay at equilibrium while a tier-skipped behavior is inactive (`GovernorPreloadStep6UnitTest.testSpringsStayAtEquilibriumWhileSkippedAndRebaseOnTierChange`). Any change to the tier boundary must preserve this.

### 8.4 Governor ⇄ Category 10 (packages)

- Content floor (`minTier`) is honoured and parsed from `tiers`/`requires` (`Compiler.kt:1419`). `requiresIris` correctly scopes the higher analysis resolution (`Compiler.kt:1379`, `CameraSession.kt:629`).
- `budgets` is declared by two shipped packages (`light_lens`, `no_makeup_beauty`, both `maxPackageBytes: 65536`) and **has no effect** — a live example of the enforcement gap (P100). Because changing `budgets` to be load-bearing could invalidate existing packages, it must be introduced as a compile-time *warning* first, then an error behind a schema bump.

### 8.5 Dependency-ordered constraint set

- **Instrumentation is upstream of almost everything.** Thermal depth (S2-2), budget calibration (S2-4), capability profiling (S3-2) and dynamic resolution (S2-1) all need the kernel/GPU truth from S1-2 to set thresholds that are not guesses.
- **AA wiring (S1-1) is independent and immediately valuable**, and it is a prerequisite for a correct thermal ladder: without it, "shed AA" consumes a dwell cycle without effect, so any thermal tuning will be measured against a governor that is not actually shedding.
- **RT trim (S2-3) depends on Category-8 ownership**, which is already in place (`RtPool.releaseNamed`, `releaseAll`), so it is a small, safe addition.
- **Budget enforcement (S2-4) depends on a schema decision** and must not break the shipped xfilter/3 packages — additive and fail-open-then-fail-closed.

---

## 9. Dependency-aware, phase-wise implementation roadmap

**Constraint honoured throughout:** audit-only now; the phases below are proposals. No Phase-0 contract (landmark, `head_center`, fail-closed anchors, `eyeLine`, `softLight`), no Category-8 R0–R7 contract, and no accepted deviation is reopened. Every change is additive or a wiring correction behind the existing `QualityPlan`.

### Phase 0 — Instrumentation truth (prerequisite; do first)

Deliver: `android.os.Trace`/Perfetto sections at the documented points (analyze, yuvConvert, faceInference, smooth, renderFrame + per-pass, encodeFeed/Drain, swap, thermal, latency); an `EXT_disjoint_timer_query`-based GPU frame + per-pass timer read **one frame late, never synchronously**; a LAT probe (package-ready → first presented frame); resident-RAM + `RtPool.totalAllocatedBytes` + texture-cache bytes captured per run; a `kswapd`/`pgscan` delta sampler; and a Perfetto config following the documented category set and 10 MB/core buffer rule. No rendering behaviour change.

**Acceptance:** on a mid-range device, a 30 s capture exposes per-thread state, CPU state residency, GPU completion time and present wait; `gpuFrameMs` and `latMs` are reported every run; the reference's `< 1 %` trace-overhead claim is verified locally.

### Phase 1 — Governor correctness and closure (parallelisable with Phase 0)

Deliver: (a) thread the published `QualityPlan` into every AA decision — `RenderGraph` must derive `tierDisablesTaa` from the plan (accept `tierConfig` from `CompositionSurface.renderFrame`/`renderFrameMulti`), and `ensureSceneMsaa` must consume `governor.currentQualityPlan(...)` (published before pass 1, or moved after publish); (b) add an OIT ladder step above the package-tier step; (c) make Step 5 real (a defined preview-quality reduction) or remove it and its HUD claim; (d) separate `minAnalysisLongEdgePx` from the high size so 256/224 become reachable, preserving the 0.85/0.50 gate pairing; (e) call `governor.reset()` at the correct session boundary; (f) add a `RtPool` trim path to the memory-pressure callback.

**Acceptance:** a JVM test proves that a sustained overload at the max-quality state disables TAA then MSAA *on the live path* and that the resolved sample count is 1 and the TAA policy is inactive; a test proves the OIT step fires before the package-tier step; a test proves analysis size reaches 256 then the configured floor; a test proves memory pressure reduces RT bytes as well as texture bytes; the existing 62-file suite stays green with no golden-output change for packages that never demote.

### Phase 2 — Budget enforcement and capability model

Deliver: parse and enforce `budgets` (additive; warn-then-error behind a schema bump) including `maxPackageBytes` (align the default ceiling to the reference's 8 MB for new packages), `maxActivationMs`, `maxFrameMsP95`, `maxTargets`, `maxTextureDim`, `maxTriangles`, `maxDrawCalls`, `maxResidentRamMb`; add compile-time triangle/face-mask-texture/animation-length validators; extend device profiling beyond RAM/cores (GPU renderer class + a measure-once startup probe) and make `ceilingTier` meaningful.

**Acceptance:** a manifest declaring `< 8 MB` but shipping larger fails validation with a named budget; an over-triangle GLB fails with a named budget; a device with a weak GPU but > 4 cores starts below Tier A; the shipped xfilter/3 packages continue to load under the compatibility path.

### Phase 3 — Thermal, memory and sustained behaviour

Deliver: a severity-proportional ladder (MODERATE → warm-up ladder; SEVERE → skip straight to the heavy steps; CRITICAL/EMERGENCY → shed the most expensive optional features), optionally gated on predicted headroom once Phase 0 has correlated it with frame time; a documented 10-minute soak script at t = 0/2/5/8/10 min; and the per-device baseline record.

**Acceptance:** on a scripted soak, frame-time p99 at t = 10 min is within 10 % of t = 0; the thermal-status transition does not shift p99 by more than one Vsync; no monotonic `kswapd` ramp; a CRITICAL transition measurably sheds cost within one dwell window.

### Phase 4 — CPU/GPU optimization debt

Deliver: `glInvalidateFramebuffer`/Don't-care on transient post/mask attachments; zero-draw/unused-output pass detection at compile time; a shader precision lint gate; mipmap generation (or ASTC-with-mips) for cached textures and an ASTC authoring path for at least one shipped package; frustum/occlusion skip for fully-covered beauty passes; and the reference's texture/face-mask size guidance as validator rules.

**Acceptance:** a RenderDoc/AGI session confirms no unnecessary load/store on transient targets; a precision lint test fails on `highp` colour/UV declarations; an ASTC package renders pixel-identically to its PNG sibling; overdraw on a multi-prop scene falls measurably against the R0 baseline.

### Phase 5 — Category-9 QA harness and device gates

Deliver: a repeatable, scripted device scenario; a Category-9 gate set in the `DeviceGoldenGates` registry (LAT, frame p95 by device class, resident RAM, RT bytes, thermal knee, no-oscillation, AA/analysis-size shed proof); CI wiring for the headless half; published per-device scorecards.

**Acceptance:** the gate registry validates structurally; the headless half runs in CI with zero device; the device half produces a scorecard per device class; a regression in any gate fails the run.

### Phase 6 — Optional / authoring-adjacent

Deliver (only if in product scope): Draco decode support; distance-based mesh LOD; on-demand scene streaming; authoring-hygiene tooling; a render/perf deterministic replay mode extending `ReplayHarness`.

**Acceptance:** each is opt-in, contract-preserving, and individually budgeted (per the reference's "deferred, gated by its own budget line" principle).

---

## 10. Automated regression and physical-device validation strategy

### 10.1 Deterministic JVM layer (CI, no device)

Extend the existing governor suite (which already covers hysteresis, the five-step priority order, warm-up, the 15 Hz floor, thermal/memory integration, back-off, and plan consistency) with the Phase-1 proofs: **live-path AA shed**, **OIT ladder step**, **reachable analysis-size floor**, **RT trim on memory pressure**, **governor reset at session boundary**, **declared-budget enforcement**, and **golden non-regression for packages that never demote** (the same zero-regression shape Category 8 used). Every assertion must be free of device timing (fake clocks only), matching the existing `feedWindowAt`/`stepBorderlineFrame` style.

### 10.2 Image/output layer

Reuse the Category-8 zero-regression discipline: a demotion must not alter output for packages that declare no tiers; AA/OIT demotion must change only the AA/OIT path, verified by golden hashes where the render graph already supports them.

### 10.3 Physical-device layer (mandatory; three classes)

One **entry-level/low-end Android** (explicitly required by the reference, `Runtime_package_arc.txt:166-170`), one **mid-range**, one **flagship** — never interleaved (thermal). Fixed conditions: brightness + auto-brightness off, refresh pinned, battery ≥ 50 % with charging state recorded, airplane mode, cold-vs-warm thermal start recorded via `dumpsys thermalservice`, app data reset and force-stop between runs, scripted motion so idle gaps cannot vary.

Captures: Perfetto 30 s windows at t = 0/2/5/8/10 min; continuous in-app CSV; `dumpsys thermalservice` every 30 s. Analysis: frame-time curve, per-thread state summary, CPU state residency per cluster, `gpuFrameMs`, thermal timeline, RT/texture/resident bytes, LAT. Gates: LAT < 650 ms; frame p95 ≤ 33 ms mid-range / ≤ 16.6 ms flagship; min FPS > 15 on entry-level; resident RAM ≤ 150 MB; RT bytes within the 128 MB contract; no AA/OIT cost after a shed; no 1↔2 pending-buffer oscillation; p99 at t = 10 min within 10 % of t = 0.

### 10.4 What *not* to claim

Until Phase 0 lands, no threshold introduced in Phases 1–3 should be presented as calibrated; the Early-Z/precision FPS magnitudes from the reference are directional only (game renderer, not a camera pipeline); and Category 8's outstanding device verification remains a **prerequisite for the AA/OIT device gates**, since a governor gate that sheds AA cannot be validated on a renderer whose AA is itself unverified on device.

---

## 11. Preserved contracts, accepted deviations and non-goals

- **Unchanged:** all Phase 0 contracts; all Category-8 R0–R7 render contracts and formats (RGBA8/R8/RGBA16F/D24/D24S8, MSAA 2×/4×, rigid-only TAA, four-layer OIT, ASTC container, the 128 MB RT budget, per-camera post/overlay, log depth); the D4 single-plan and D5 spring-rebase rules; the D6 three-plane separation; the D7 resource-aware warm-up; the 15 Hz tracker floor and 30 Hz ceiling; the "visual quality never demoted by tracker age/cost alone" rule.
- **Deliberately not audited/changed:** Snap authoring-time hygiene and Lens Studio Project Info; ray tracing (no Xelvic renderer); Snapchat 720×1280 output; Snap's FPS/RAM/SIZE numbers as *engine* gates (they are Lens-package targets).
- **Non-goals for the governor:** becoming a GPU scheduler; replacing `GLSurfaceView`; introducing a second tracker; changing the package schema in a breaking way (any `budgets` enforcement must be additive and compatibility-preserving).

---

## 12. Appendix — evidence index

**Xelvic (key line anchors).** `PerformanceGovernor.kt`: class 44, constants 72–109, capability plane 154–170, tiers 205–212, publish 230–273, AA overlay 296–304, back-off 396–404, iris scoping 443–504, warm-up 517–549, max-quality/time-to-promotion 551–593, reset 610–651, `evaluate` 769–871, `degradeOneStep` 881–994, `promoteOneStep` 999–1090, listeners 1092–1101. `ThermalMonitor.kt`: low-end 40–57, headroom 117–150, start/stop 155–198, memory 219–249, severity helpers 254–263. `TierPolicy.kt`: resolve 38–79, clamp 140–155. `QualityPlan.kt`: 14–23. `LatencyProbe.kt`: class 33, columns 54–55, render frame 779–906, percentiles 920–1145, CSV 1215–1273. `DebugOverlay.kt`: HUD refresh 799–1027, thermal/headroom 949–962. `XelvicGlSurfaceView.kt`: render mode 320, vsync interval 746–770, governor feed 909–918, memory trim 303–305, pause/stop 575–641. `CameraSession.kt`: rate window 201–217, warm-up 279–302, effect/tier push 626–664, cadence 882–911. `MediaPipeFaceGeometryProvider.kt`: ownership map 54–62, cadence gate 2723–2742, updateTargetCadenceHz 1511–1516, watchdog 1963–2080. `CompositionSurface.kt`: plan publish 398–421, render call 471–486, MSAA alloc 1303–1346, call site 1525. `RenderGraph.kt`: render 552–587, AA decision 714–720, effective tier 777–792, occluder segments 793/1142–1143, texture eviction 788–792, opaque sort 1185–1199, OIT 1231–1269, diagnostics 262–311, camera RT 1636–1795. `MsaaPolicy.kt` 17–54. `TaaPolicy.kt` 28–43. `OitPolicy.kt` 12–41. `RtMemoryBudget.kt` 30–212. `RenderGraphContract` (`RenderResources.kt`) 181–203. `PackageValidator.kt` 47–52, 67–72, 1325–1486. `GlbLoader.kt` 33–37, 369–377. `TextureCache.kt` 28–56, 499–511. `PostRenderer.kt` 59–66. `AstcSupport.kt` 13–94. `GlDepthFormat.kt` 11–23. `PassGraph.kt` 201–210, 234–250. `DeviceGoldenGates.kt` 11–254. `StillPipeline.kt` 352–361. `CameraController.kt` 230, 345, 382–390, 409–410, 502.

**Snap/Android (page anchors).** #24 `Runtime_package_arc.txt`: budgets p.001–003 (:20–55, :63); optimization tips p.004–008 (:165–322); RTT p.006/p.009–010 (:221–223, :355–381, :422–425); clear depth/Live/MSAA p.011–012 (:434–460); texture/face-mask p.012–014 (:461–537); face-effect rules p.015–016 (:565–582); ray tracing p.016 (:583–596); material/depth guidance p.017 (:597–662). #25 `gpu_tips.txt`: :51–111 (CPU/perfetto/simpleperf), :125–190 (passes/load-store), :227–263 (Early-Z/discard), :288–341 (formats/geometry/attachments), :342–383 (precision), :411–449 (culling/overdraw). #26 `benchmarking.txt`: :20–84 (trace setup), :109–175 (threading/UI), :176–272 (power/affinity), :273–329 (thermal), :330–398 (pacing/vsync), :399–430 (memory/thread state). #23 `camera_render_Documents.txt`: RT/AA/depth/Live-Capture/Overlay.

**Verification greps performed (negative results are load-bearing):** `android.os.Trace` / `Trace.beginSection` / `Perfetto` / `atrace` → only the Category-8 gate *string*; `EXT_disjoint_timer_query` / `glBeginQuery` / `GL_TIME_ELAPSED` → 0; `glInvalidateFramebuffer` → 0; `GL_CULL_FACE` → models/face-mesh only, disabled offscreen; `budgets` in `Compiler.kt` → 0; `governor.reset(` in `app/src/main/java` → 0; `isPreviewQualityReduced` consumers outside the governor → 0; `queryThermalHeadroomIfNeeded` callers → `DebugOverlay` only; `eglSwapInterval`/frame-pacing API → 0; `RtPool` trim member → none.
