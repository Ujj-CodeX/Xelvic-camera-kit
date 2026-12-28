# Xelvic XACA X1 — Architecture Migration Audit and Implementation Plan

- **Status:** X1 planning/read-only audit complete; **approved with the binding corrections recorded in §1.1**. X2 device intelligence is delivered separately in `docs/xaca_x2_delivery_record.md`.
- **Proposal baseline:** `docs/xaca.pdf` — Xelvic Adaptive Capability Architecture (XACA), v1.1, 26 Dec 2026, proposed design, not implemented.
- **Source baseline:** repository root `xelvic`, commit `15e089a` (`low device implmeentation standby`), clean working tree at audit start.
- **Audit method:** read-only source inspection, bundled-manifest survey, existing Category 1–10 records, existing device evidence metadata, and the XACA v1.1 text. No Gradle build or unit/device run was executed for X1.

---

## 0. Executive summary

**Verdict:** XACA is directionally correct and should replace the **selection and runtime-control layers**, not the rendering, tracking, capture, animation, or asset capabilities already delivered. The migration is feasible without replacing MediaPipe, adding an ML model, rewriting RenderGraph, or reopening Category 8–10 work.

The current architecture does exactly what XACA identifies as the failure mode:

- `PerformanceGovernor` moves a global `Tier { A, B, C }` ladder during use (`app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt:55`, `:1731-1753`).
- `TierPolicy` resolves that tier into package-authored overrides that can hide nodes, disable behaviors/passes, lower texture caps, change post scales/parameters, and disable MSAA/TAA (`app/src/main/java/com/example/engine/governor/TierPolicy.kt:14-40`, `:52-93`, `:136-149`).
- Several bundled beauty packages use those overrides to remove visible effects at Tier C. For example, `ref_natural_beauty` hides `skin_bilateral_smooth`, `soft_skin_glow`, `subtle_nose_shape`, and `nose_highlight` at C (`app/src/main/assets/filters/ref_natural_beauty/manifest.json:243-266`); `no_makeup_beauty` hides `face_subtle_morph` and `skin_bilateral_smooth` at C (`app/src/main/assets/filters/no_makeup_beauty/manifest.json:188-210`); `light_lens`, `pink_plumeria_beauty_realistic`, `rainbow_daydream`, `baby_face_playful`, `cartoon_puff_lite`, and `cartoon_puff_smiley_v2` also carry C-level hide/parameter changes. None of the bundled manifests declares `minTier`, so there is no content floor preventing this.
- `QualityPlan` is an immutable snapshot only **within an epoch**; it is republished at frame boundaries as the governor moves, and `CompiledEffect.activeTier` is a mutable `@Volatile var` (`app/src/main/java/com/example/engine/governor/QualityPlan.kt:14-22`; `app/src/main/java/com/example/engine/scene/CompiledEffect.kt:26-29`; `PerformanceGovernor.kt:660-695`).
- The plan is not the only source of truth: `PostRenderer`, `RecolorPass`, `SceneEvaluator`, `CompositionSurface`, `RenderGraph`, `ModelRenderer`, and `OffscreenRenderer` read `effect.tierOverrides[effect.activeTier]` directly in multiple places (`PostRenderer.kt:2669`, `:2711`; `RecolorPass.kt:902`, `:1174`; `SceneEvaluator.kt:158`; `CompositionSurface.kt:561`; `RenderGraph.kt:2385`; `OffscreenRenderer.kt:1962`). This is a concrete preview/photo/video divergence risk and a blocker for “one pinned plan.”
- Tracker cadence and analysis size are Step 1 of the same global ladder, and thermal FLOOR forces 15 Hz plus the analysis floor (`PerformanceGovernor.kt:1666-1693`, `:1905-1948`). The tracking path is therefore not independent of visual/thermal workload policy, even though rich freshness telemetry already exists.
- The device plane is coarse: RAM/cores plus exact GPU renderer tokens; no measured capability vector, persisted profile, invalidation keys, or cost evidence (`DeviceProfile.kt:41-77`, `:91-145`; `ThermalMonitor.kt:70-95`).
- The package/loader layer has no visual contract, execution variants, same-look certification, selective asset loading, or remote trust chain. It also has concrete loading/install defects that must be fixed as prerequisites: preloader skips `type: "texture"` assets (`PackagePreloader.kt:298-325`), `FilterRepository` eagerly marks every bundled package preloaded (`FilterRepository.kt:142-147`), `switchFilter` does not require GPU readiness (`PackagePreloader.kt:514-557`), and installer commit deletes the old directory before rename with no rollback after the final compile (`PackageInstaller.kt:163-176`).

**XACA v1.1 assessment:** the three-plane separation (authoring contract, activation-time selection, runtime controls plus separate safety) is the right architecture. Its open architecture choices are now resolved by the approved binding decisions in §1.1; remaining implementation details are owned by X3–X9 and recorded in §9.

**Highest-priority prerequisites before X2:**

1. Work on the approved existing `XACA` branch; do **not** create another branch or modify `main`.
2. Freeze a legacy-package compatibility policy: existing `tiers` overrides are authored visual differences, not same-look variants; they cannot be silently mapped to XACA.
3. Define the pinned plan type and make every render/photo/video consumer use it, removing direct `activeTier` reads and the duplicate `TierPolicy.applyEffectiveTier` writer.
4. Separate safety controls (thermal/memory/emergency suspend) from ordinary runtime controls, and move tracking cadence/analysis ownership out of the visual ladder.
5. Fix the package/loader prerequisites (atomic install, selective asset staging, texture-type staging, GPU-ready activation) before claiming variant-aware loading.
6. Treat XACA’s cited diagnostic numbers as historical hypotheses, not current evidence. The latest device evidence bundle is unscored and all device gates remain unrun (§3.5, §5.3).

---

## 1. Branch and baseline verification

Verified before the audit:

```text
git status --short --branch  ->  ## XACA...origin/XACA   (clean)
git branch -a -vv            ->  * XACA 15e089a [origin/XACA]
                                  main 15e089a [origin/main]
git log -1 --oneline         ->  15e089a low device implmeentation standby
```

- The current branch is **`XACA`**, clean, at `15e089a`, identical to local `main` and `origin/main`.
- **X1 approval confirms `XACA` is the approved published branch.** The earlier recommendation in `docs/xaca.pdf` p.14 to create `experiment/adaptive-capability-engine` is superseded: **do not create another branch and do not modify `main`.**
- No source, test, build, package, or configuration file was modified for X1. The only new artifact is this report.

### 1.1 Approved binding architecture decisions (X1 approval)

The X1 report is approved subject to these binding corrections; they govern X2 onward:

1. **Legacy compatibility:** Preserve existing legacy-package behaviour through an explicit compatibility path. Migrate reference packages incrementally. Never treat legacy B/C visual differences as certified equivalents.
2. **Schema:** Adopt `xfilter/4` for the new opt-in visual contract and variant schema, retaining backward compatibility.
3. **Required semantics:** Required visual semantics are hard compatibility requirements. Preserve authored conditional visibility, animations, triggers, face lifecycle behaviour and user-controlled parameters.
4. **Performance Index:** The Performance Index is an optional discovery hint, never the sole execution-selection criterion.
5. **Certification:** Runtime controls require visual certification. Experimental variants may run in explicit debug/testing mode before certification, but cannot be declared production-compatible.
6. **Preserved runtime contracts:** Preserve MediaPipe, enabled two-face tracking, existing prediction contracts, thermal safeguards and memory/lifecycle ownership.
7. **Capability vs workload:** Keep stable hardware capabilities separate from transient workload, thermal state and per-lens performance measurements.
8. **Baseline:** Capture a scoreable baseline before the first behavioural runtime migration. Keep existing BUG-09 failures visible and separately tracked.

The approved branch is `XACA`. X2 implements only the device-intelligence and capability foundation; no ExecutionPlan (X4), tier transition, filter appearance, package schema, rendering, tracking cadence or analysis-resolution change is included.

---

## 2. Current vs proposed architecture

| Layer | Current A/B/C architecture | XACA v1.1 proposal | X1 conclusion / gap |
|---|---|---|---|
| Authoring contract | `xfilter/3` manifest with nodes, passes, features, `tiers`, optional `minTier`, `budgets`; tier B/C commonly change or hide effects. Legacy `xfilter-face-3d/1`, schema v1/v2, and R&D packages use adapters. | Semantic `visualContract` of required effects and invariants; universal-first assets; optional certified variants; no ordinary effect removal or auto strength reduction. | **Missing.** Current schema has no visual contract, variant identity, certification, or reference fixtures. Legacy packages encode tier-specific visual differences. |
| Package validation/compile | `PackageValidator` strict top-level xfilter/3 fields, feature negotiation, asset hashes/signatures, GLB checks, budget checks; `Compiler` parses tiers/minTier/budgets. Nested tiers/photo/lifecycle/compatibility are not fully validated; Python validator is weaker. | Compiler/validator certify schema, variants, dependency graph, capabilities, budgets, and output parity; package cannot self-certify. | **Partial foundation.** Reuse validator/compiler/budgets, but add nested validation, contract/variant schema, and engine-issued certification. Do not trust a package’s `certified: true`. |
| Device intelligence | `DeviceProfile` = GPU renderer/vendor string → HIGH/MID/LOW/ENTRY/UNKNOWN; `ThermalMonitor` = RAM/cores/low-RAM plus platform thermal/memory. No measured cost vector, persistence, or invalidation keys. | Multidimensional index/capability vector: GPU, CPU/inference, memory/thermal, camera/display, compatibility keys; measured vs estimated vs unavailable; cached and invalidated on engine/model/OS/driver changes; scalar only for discovery. | **Missing.** Current plane is a coarse static hint. Build a typed, provenance-aware capability snapshot and reuse telemetry; do not add a synthetic startup benchmark. |
| Selection | `composeEffectiveTier` clamps runtime tier to package `minTier`, then caps by device ceiling; `TierPolicy` resolves tier overrides. Device ceiling can cap a content floor (`contentFloorCapNote`, `PerformanceGovernor.kt:579-585`). | Enumerate compatible certified candidate plans; rank by sustainable cost with headroom; select cheapest equivalent plan; unknown → conservative universal or explicit unsupported; pin plan. | **Replaced.** Current selection is a tier lookup, not a contract-constrained plan resolver. Need deterministic, explainable selection and explicit unsupported state. |
| Preload/activation | `FilterRepository` extracts/copies/compiles packages; `PackagePreloader` validates → compiles → decodes all assets → queues GPU tasks; `switchFilter` returns `Activated` without requiring GPU readiness; install commit is not truly atomic. | Resolve selected assets/shaders/parameters; selective preload; prewarm; atomic activation at safe boundary; retain previous valid plan on failure. | **Partial.** Rollback/generation tracking exists, but loading is package-wide, texture-type assets are skipped, eager preload bypasses staging, and activation is not readiness-gated. |
| Runtime control | Governor global ladder: tracker cadence/analysis, AA, OIT, package tier, texture cap, occluder segments, optional preview reduction; promotion reverses steps. | Only certified same-look controls change during ordinary use; bounded steps, sustained evidence, cooldown/recovery hysteresis; no per-frame flip-flop; separate safety escape. | **Replaced.** Current ladder can change appearance and remove effects. Need a control allow-list with certification, plus separate safety controller. |
| Tracking | `targetTrackerCadenceHz` and `targetAnalysisSizePx` are governor-owned and ladder/thermal steps; MediaPipe 2-face is preserved. Rich freshness/result-age telemetry exists but policy use is limited. | Independent tracking path; keep 2-face/MediaPipe; optimize camera freshness, delegate A/B, motion parameters only from evidence; prediction bounded at 80 ms; no forced single-face. | **Partially preserved.** Keep MediaPipe, 2-face, 80 ms horizon and telemetry. Extract tracking policy from the visual ladder before tuning. |
| Beauty | Landmark-driven masks (`face_oval - eyes - eyebrows - lips`), half-res bilateral/skinSoften, quarter-res softFocus, coverage/occlusion gates, tier param/scale overrides; no neck/skin segmentation. | Universal-first Natural Beauty/Sunflower; preserve effects, texture, face/neck consistency; optional ML only after baseline; no auto strength reduction. | **Partially preserved.** Keep post/beauty engine and gates. Add visual contract, face/neck mask experiment, certified scaling; do not require ML. |
| Capture parity | Preview uses live plan; still uses `currentQualityPlan` at processing time; video inherits the live plan; direct `activeTier` reads create divergence points. | Preview/photo/video share one intended look; authoritative capture geometry; still uses fresh still inference; video preserves timestamp/transform parity. | **At risk under dynamic tiering.** Pinning a plan and removing direct tier reads are prerequisites for parity. Preserve existing BUG-04/05/06/09 fixes and W1/W4 plumbing. |
| Safety | Thermal/memory latches, thermal action levels, emergency suspend, memory trim, generation-safe GL ownership. Thermal FLOOR still forces Tier C/texture/occluder/tracker changes. | Keep thermal/memory/lifecycle safeguards; safety is separate; emergency may suspend effects but must report why; no false claim of same output. | **Preserve safety mechanics; replace FLOOR’s visual-tier behavior.** Emergency suspend is already a good safety primitive; FLOOR must stop invoking package Tier C overrides as ordinary output. |
| Telemetry/verification | `Phase0Telemetry`, `BottleneckAttributor`, `FramePacingMonitor`, `GpuFrameTimer`, `ProcessMemorySampler`, `ActivationTimer`, replay harness, Category 8/9 gate registries, scorecard tools. Plan epoch is not joined to telemetry epoch. | Reuse Category 9 telemetry/benchmarking; evidence-driven decisions; honest PASS/FAIL/NOT RUN/BLOCKED; no masked failures. | **Reuse, extend.** Add plan/contract identity to telemetry; do not build a second telemetry stack. Fix device evidence scoreability and triage BUG-09 failures. |
| SDK/distribution | Local bundled packages + user-selected URI; SHA-256 asset integrity optional if declared; no package signature, catalog, CDN, expiry, rollback, or platform-neutral SDK facade. `okhttp`/`retrofit`/`moshi` are declared but unused in source. | Versioned filter ID/metadata, catalog/cache/expiry/rollback, signed content, selected asset delivery, atomic install, offline bundled/cached path, platform-neutral API, no arbitrary code. | **Missing.** X9 should define the contract and trust boundary; do not build an admin portal or Flutter/RN bridges in this migration. |

### Target responsibility model

```text
Authoring:  visual contract + universal-first assets + optional certified variants
     │
     ▼
Compiler/validator: schema + dependency/capability/budget validation + engine certification
     │
     ▼
Activation resolver: capability snapshot + package requirements + measured cost
     │  one deterministic, pinned ExecutionPlan (planId, contract hash, variant, assets, budgets)
     ▼
Selective preload → readiness gate → atomic activation (retain previous valid plan on failure)
     │
     ▼
Per-frame runtime: pinned appearance + certified same-look controls + independent tracking policy
     │
     ├── Safety controller: thermal/memory/lifecycle, emergency suspend with explicit reason
     └── Telemetry: planId/epoch, actual cost/freshness, visual/gate evidence
```

`QualityPlan` should not be stretched to mean this new object. It is a per-frame tier snapshot today. XACA needs a separate, activation-scoped `ExecutionPlan` plus a per-frame `RuntimeState`/`SafetyState`; the old `QualityPlan` can become a legacy adapter behind the experiment flag.

---

## 3. Current architecture audit

### 3.1 A/B/C tier architecture and dependency map

**State owners and writers**

| Component | Responsibility | Tier coupling / source |
|---|---|---|
| `PerformanceGovernor` | Owns `Tier`, `DeviceCapability`, `currentTier`, `maxTextureSize`, tracker cadence/analysis size, occluder segments, AA/OIT flags, preview flag, thermal/memory latches, `publishedQualityPlan`. | `PerformanceGovernor.kt:55`, `:343-410`, `:660-716`, `:780-815`, `:1197-1325`, `:1474-1621`, `:1633-2068`. |
| `DeviceProfile` | GPU renderer/vendor classification; `ENTRY` affects starting tier, `LOW` lowers ceiling to B, `UNKNOWN` is no-op. | `DeviceProfile.kt:41-77`, `:91-145`; applied one-way once per context generation at `PerformanceGovernor.kt:603-641` and `XelvicGlSurfaceView.kt:884-889`. |
| `ThermalMonitor` | Platform thermal status, memory pressure latch/recovery, entry classification (`totalRam <= 4 GB` or `cores <= 4` or low-RAM). | `ThermalMonitor.kt:51-99`, `:277-345`; wired in `CameraController.kt:374-440`. |
| `TierPolicy` | Resolves `CompiledEffect.tierOverrides[requestedTier]` into `EffectiveTierConfig`; clamps `minTier`; resolves post scales; `applyEffectiveTier` also writes `activeTier` and rebases springs. | `TierPolicy.kt:14-40`, `:52-149`, `:209-233`, `:266-272`. |
| `QualityPlan` | Immutable `{epochId, packageId, EffectiveTierConfig}`; published by governor. | `QualityPlan.kt:14-22`; `PerformanceGovernor.kt:660-709`. |
| `CompiledEffect` | Holds mutable `activeTier: String` and `tierOverrides`; `newRuntimeInstance()` copies state for photo/extra faces. | `CompiledEffect.kt:26-29`, `:500-513`; `StillPipeline.kt:404-405`; `CompositionSurface.kt:718`. |
| `FilterRepository` / `PackagePreloader` | Package install/compile/cache/preload; `textureCapProvider` uses live `governor.maxTextureSize` for neighbor prefetch. | `FilterRepository.kt:42-45`, `:61-172`, `:213-253`; `CameraScreen.kt:265`; `PackagePreloader.kt:207-347`, `:514-557`. |

**Dependency chain**

```text
ThermalMonitor (RAM/cores/thermal/memory)
        + DeviceProfile (GL renderer/vendor, once per context)
                │
                ▼
PerformanceGovernor: DeviceCapability → currentTier / maxTextureSize / tracker knobs / AA-OIT flags
                │  publishQualityPlan(effect) every frame boundary
                ▼
TierPolicy.resolveEffectiveTier(effect, composeEffectiveTier(), maxTextureSize)
        + governor overlays (AA/OIT/post-scale)
                │
                ▼
QualityPlan { epochId, packageId, EffectiveTierConfig }
                │
        ┌───────┴──────────────────────────────────────────────┐
        ▼                                                      ▼
CompositionSurface / RenderGraph / PostRenderer /       StillPipeline / OffscreenRenderer
PassGraph / BehaviorRunner / SceneEvaluator /           (photo uses currentQualityPlan)
ModelRenderer / TextureCache                             VideoRecorderPipeline (live scene FBO)
        │
        └── many consumers also read effect.tierOverrides[effect.activeTier] directly
```

**Why this is more than a rename:** the tier value is not just a label. It selects authored `TierOverride` content and drives mutable `activeTier`, texture cache caps, TAA/OIT lifetime, spring rebasing, and multi-face runtime copies. A new scalar index or renamed A/B/C would preserve the same failure mode; XACA must replace the decision object and the consumer contract.

### 3.2 Runtime behavior and visual-change inventory

**Demotion triggers and ladder**

`PerformanceGovernor.evaluate` treats frame-p95 overload, thermal `>= MODERATE`, or memory pressure as `renderOrThermalOverloaded` (`PerformanceGovernor.kt:1520-1538`). The normal ladder is:

1. Tracker cadence 30 → 24 → 20 → 15 Hz and analysis size reduction — only when CPU/TRACKER contention is demonstrated (WS-2) or the opt-in tracker-cost throttle fires; thermal HEAVY/FLOOR can still force it (`PerformanceGovernor.kt:1660-1693`, `:1869-1890`, `:1940-1946`).
2. TAA/MSAA disable (`:1698-1711`).
3. OIT peel disable (`:1723-1729`).
4. Package tier A → B → C (`:1731-1753`).
5. Texture cap 1024 → 512 → 256 (`:1756-1763`).
6. Occluder segments 16×24 → 12×18 → 8×12 (`:1765-1777`).
7. Preview quality reduction only with explicit flag (`:1780-1787`).

Thermal `HEAVY` reorders the same controls (AA → OIT → tier → texture → occluders → tracker); `FLOOR` applies AA/OIT off, `Tier C` (clamped by package `minTier`), texture 256, occluders 8×12, tracker 15 Hz, analysis floor in one evaluation (`:1800-1895`, `:1905-1964`). `SUSPEND` (EMERGENCY/SHUTDOWN) sets the immediate emergency latch (`:1444-1465`, `:899`), which `XelvicGlSurfaceView` uses to present an empty transparent frame and skip filter render/preload/readback (`XelvicGlSurfaceView.kt:1033-1052`).

**Package override fields that can change appearance**

`TierPolicy.EffectiveTierConfig` carries `showNodes`, `hideNodes`, `disabledBehaviors`, `textureMaxSize`, `disabledPasses`, `passScaleOverrides`, `paramOverrides`, `disableMsaa`, `disableTaa`, `disableOit`, and `deviceGatedPassScales` (`TierPolicy.kt:14-40`). Compiler parses the first nine from package `tiers` (`Compiler.kt:1347-1425`); `disableOit` and device-gated scales are governor-only overlays.

Source survey of bundled manifests (2026-12-26) shows authored visual differences at B/C, including:

- `ref_natural_beauty`: C hides `skin_bilateral_smooth`, `soft_skin_glow`, `subtle_nose_shape`, `nose_highlight`; B/C lower post radius/amount (`app/src/main/assets/filters/ref_natural_beauty/manifest.json:243-266`).
- `no_makeup_beauty`: C hides `face_subtle_morph`, `skin_bilateral_smooth`; B/C change soft-focus/radius/amount (`no_makeup_beauty/manifest.json:188-210`).
- `light_lens`: C hides `face_subtle_morph`, `skin_bilateral_smooth`; B/C change soft-focus/vignette (`light_lens/manifest.json`; survey).
- `pink_plumeria_beauty_realistic`: C hides `soft_glow` and changes skin/grade parameters (`pink_plumeria_beauty_realistic/manifest.json:292-318`).
- `rainbow_daydream`: C hides `skin_smooth`, `dream_glow`, `warm_cheeks` and changes dream-blur parameters (`rainbow_daydream/manifest.json`; survey).
- `baby_face_playful`, `cartoon_puff_lite`, `cartoon_puff_smiley_v2`: C hides beauty/eye nodes; B changes post scales/params (survey).

No bundled manifest declares `minTier` (source survey of top-level and `requires.minTier`), so the governor can reach these C overrides without a content floor. Even if `minTier` is declared, `composeEffectiveTier` lets a device capability ceiling cap it (`PerformanceGovernor.kt:403-410`, `:579-585`), silently producing a different look rather than an explicit unsupported state.

**Direct consumers bypassing the published plan**

The following read `effect.tierOverrides[effect.activeTier]` or `effect.activeTier` rather than the frame’s published `QualityPlan.config`:

- `PostRenderer.resolveDynamicPostParams` and CPU `applyPostNodesToBitmap`: `PostRenderer.kt:2659-2689`, `:2711-2723`.
- `RecolorPass.renderNode` and CPU path: `RecolorPass.kt:902`, `:1174`.
- `SceneEvaluator.evaluate` node visibility: `SceneEvaluator.kt:158-168` (on the main scene evaluation path).
- `CompositionSurface` no-face/global-post visibility: `CompositionSurface.kt:561`.
- `RenderGraph.resolveMaterialOpacity`: `RenderGraph.kt:2385`; `ModelRenderer` GLB LOD by tier name via `RenderGraph.kt:1955`, `:3127` and `ModelRenderer.kt:651`, `:770`.
- `OffscreenRenderer` CPU GLB LOD: `OffscreenRenderer.kt:1962`.

`TierPolicy.applyEffectiveTier` is a second writer of `effect.activeTier` and spring rebase (`TierPolicy.kt:99-112`), separate from `publishQualityPlan` (`PerformanceGovernor.kt:685-692`). `QualityPlan` also omits occluder segments and the preview flag; `RenderGraph` reads `governor.occluderLatSegments` directly (`RenderGraph.kt:1099`), and occluder changes do not mint a plan epoch.

**Preview/photo/video consequences**

- **Still photo timing:** `capturePhoto` submits CameraX capture and processes on a background worker (`CameraController.kt:995-1030`). `StillPipeline` then calls `governor.currentQualityPlan(effect)` at processing time (`StillPipeline.kt:385-394`). If the ladder moved between shutter press and processing, the photo uses a later plan than the preview the user saw.
- **Video:** `VideoRecorderPipeline` captures the live `sceneFbo` (`VideoRecorderPipeline.kt:678-708`); `CompositionSurface` changes render dimensions while recording (`CompositionSurface.kt:1009-1029`). A tier/AA/OIT/TAA change mid-recording is baked into the MP4.
- **Texture cap:** when the cap falls, `RenderGraph` evicts oversized textures (`RenderGraph.kt:1095-1097`; `TextureCache.kt:620-638`); promotion re-decodes/re-uploads. Prefetch uses `governor.maxTextureSize`, not the plan (`CameraScreen.kt:265`; `FilterRepository.kt:242`).
- **Temporal history:** disabling TAA clears history (`RenderGraph.kt:1053-1062`); disabling OIT drops the peel and trims targets (`:1071-1076`); emergency suspend clears history (`RenderGraph.kt:502-507`).
- **Multi-face:** additional runtimes copy only `activeTier` (`CompositionSurface.kt:718`) while behavior/visibility consume the plan config; if `activeTier` and plan ever diverge (second writer/reset race), face instances can render a different tier from the primary instance.

### 3.3 Package/manifest pipeline audit

**Schema and compatibility**

- Bundled corpus survey: 21 manifests use `"schema": "xfilter/3"`; two use `"engineContract": "xfilter-face-3d/1"` (`periwinkle_forehead`, `sunflower_forehead`); two use legacy `packageFormat: "xelvic-filter-rnd"` with `"schemaVersion": 3` (`furry_glasses_filter`, `heart_mood_filter`). A top-level `app/src/main/assets/filters/manifest.json` duplicates `approved_rectangular_eyewear` and is not consumed by `FilterRepository`; it is a confusing duplicate artifact.
- `PackageValidator.validateManifest` derives schema and enforces strict top-level allow-lists (`PackageValidator.kt:98-143`), feature negotiation (`:160-178`), and asset/budget checks. It does **not** validate nested `tiers`, `minTier`, `compatibility`, `photo`, or `lifecycle` shapes; those names appear only in the top-level allow-list (`:99-104`). `requires.runtime` is checked in the validator (`:161-166`) but not by `Compiler`, and the bundled-directory path in `FilterRepository` skips `validateManifest` (`FilterRepository.kt:103-147`).
- Legacy adapters are lossy: `adaptFace3d` copies `tiers` and `budgets` but not `minTier`, `photo`, `compatibility`, or `requires.faces` (`LegacyAdapters.kt:498-502`); `adaptRndModel3d` synthesizes A/B/C tiers from LOD nodes and copies budgets (`:925-947`). This matters if XACA metadata is expected to survive legacy compatibility.
- `tools/validate_package.py` is weaker than the runtime validator (`additionalProperties: True`, only `id`/`name` required; `tools/validate_package.py:21-78`). X3 must bring Python parity for any new contract fields.

**Compile and tiers**

- `Compiler` parses tiers as either an array or object (`Compiler.kt:1347-1425`), builds `TierOverride` (`:1396-1407`), reads `minTier` (`:1524`), and stores budgets/rt model (`:1527-1573`). Missing tier ids fall back to nearest/first (`TierPolicy.kt:81-92`); invalid `minTier` silently returns the requested tier (`:218-233`); unresolved selectors silently produce empty sets (`Compiler.kt:1357-1364`); `textureMaxSize` is only upper-clamped (`TierPolicy.kt:142`), with no lower bound.
- `PackageBudgets` provides typed budget allow-listing and content validation; `maxFrameMsP95` is a declared runtime policy, not an install gate (`CompiledBudgets.kt:49-50`; `PerformanceGovernor.kt:432-438`, `:666`).

**Install, preload, activation**

- `PackageInstaller` has Zip-Slip and archive-size guards (`PackageInstaller.kt:50-94`), validates manifest/assets/budgets (`:120-153`), compiles (`:156-161`), deletes the existing target, renames the temp directory, then recompiles (`:163-176`). It is **not truly atomic**: old content is deleted before rename, and a failure in the final compile leaves the new directory committed but returns `Failure`.
- The Zip-Slip check is a separator-unaware `startsWith(canonicalTarget)` (`:70`), and manifest `id` becomes the final directory name without sanitization (`:164-165`); path-prefix/sibling traversal and `../` ids are a security risk.
- `revalidatePersistedPackage` requires `assets[].path` (`PackageInstaller.kt:209`) while several bundled manifests use `uri` (for example `ref_natural_beauty/manifest.json:25`), so valid packages can fail revalidation.
- `PackagePreloader` stages VALIDATED → COMPILED → DECODED → GPU_RESOURCES_BUILT → SHADERS_WARMED (`PackagePreloader.kt:34-40`, `:207-347`). It stages only `image`, `mask`, `lut`, and `model` (`:298-325`); bundled manifests also use `type: "texture"` (for example `botanical_blush_hybrid`, `rainbow_daydream`, `ref_face_paint`), which are skipped and later loaded lazily on the GL thread. If paused mid-decode it breaks the loop but still records `DECODED` and returns success (`:291-327`).
- `FilterRepository.initialize` eagerly compiles every bundled directory and calls `preloader.putPreloaded` (`FilterRepository.kt:142-147`); `preload` then returns the cached effect without GPU staging (`PackagePreloader.kt:363-378`). This bypasses neighbor prewarm and GPU-resource readiness. `switchFilter` returns `Activated` without checking `isWarmupReady` or `isPackageGpuValidForGeneration` (`PackagePreloader.kt:514-557`).
- `FilterRepository.selectFilter` calls `switchFilter` synchronously from the UI path (`FilterRepository.kt:213-253`); if the target is not preloaded, `preloadSync` validates/compiles/decodes on the calling path (`PackagePreloader.kt:521-533`). That is an activation-latency risk, not a prewarmed atomic activation.

**What is missing for XACA**

No `visualContract`, execution variants, variant asset sets, same-look certification, device-aware variant selection, selective asset loading, plan identity, package signature/trust chain, catalog/version delivery, or cache expiry/rollback. The preloader cache key is package id only (`PackagePreloader.kt:88-92`, `:131-138`), so two plans for the same package cannot coexist.

### 3.4 Render, capture, perception audit

**Plan consumption and parity**

- `CompositionSurface` publishes `governor.publishQualityPlan(effect)` before Pass 1 and passes the resulting config into `RenderGraph` (`CompositionSurface.kt:491-510`, `:598-610`, `:670-686`, `:756-766`). `RenderGraph` resolves one frame tier and uses it for TAA/OIT/node/pass/post decisions (`RenderGraph.kt:1008-1024`, `:1063-1099`, `:1205-1217`, `:1783-1793`). This is a good existing pattern to extend.
- `StillPipeline` captures one plan snapshot per photo and uses runtime copies (`StillPipeline.kt:385-405`, `:566-575`), but that snapshot is the **current** plan at processing time, not a pinned plan from shutter time.
- Video has no separate plan; it records the live scene FBO (`VideoRecorderPipeline.kt:678-708`) under the live plan.
- `RenderGraph` non-scene camera occluder path ignores `governor.occluderLatSegments` (`RenderGraph.kt:2305-2308` vs `:1454-1455`, `:2518-2519`), so occluder LOD is inconsistent across cameras.
- `QualityPlan` does not include occluder segments or preview quality; `occluderLonSegments` has no render consumer, and `isPreviewQualityReduced` has no render consumer (state is maintained but not applied).

**Tracking**

- `MultiFaceSupport.ENABLED = true`, `MAX_SUPPORTED_FACES = 2` (`MultiFaceSupport.kt:17-20`); MediaPipe landmarker is created with `setNumFaces(2)` (`MediaPipeFaceGeometryProvider.kt:1847`, `:2157`); active effects request `maxFaces = 2` (`CameraSession.kt:688-724`); 468/478 landmark contract is preserved (`FaceLandmarkContract.kt:29-61`).
- Cadence propagation: `governor.targetTrackerCadenceHz` → `CameraSession` (`:363`, `:1030-1038`) → provider (`MediaPipeFaceGeometryProvider.kt:1098`, `:1514-1519`, `:2745-2766`), with a session pre-filter at 0.5 period (`CameraSession.kt:1040-1053`). Analysis size propagates at `CameraSession.kt:705`, `:717`, `:724`, `:737`, `:751`, `:1059`; provider clamps 160–640 (`MediaPipeFaceGeometryProvider.kt:1510-1512`).
- `LatencyCompensator` base horizon 50 ms, hard max 80 ms (`LatencyCompensator.kt:59-60`); adaptive horizon follows cadence (`:91-106`, `:257-267`).
- Freshness telemetry already exists: result age/conversion/inference percentiles (`Phase0Telemetry.kt:120-123`, `:357-362`), tracker telemetry provider (`:364-366`), `BottleneckAttributor` `TRACKER_WAIT` at result-age p95 > 120 ms (`BottleneckAttributor.kt:94-95`, `:158-159`, `:214`), camera arrival/measured/provider counters (`low_end_performance_correction_delivery.md:133-150`). The governor only consumes result age for the opt-in tracker-cost throttle (`PerformanceGovernor.kt:50`, `:1531-1536`).
- **Coupling problem:** cadence/analysis size is Step 1 of the visual ladder and is forced by thermal FLOOR/HEAVY; visual overload can therefore change tracking behavior. XACA requires a separate tracking policy.

**Lifecycle, ownership, safety**

- Context generation and ownership guards exist: `RenderGraph` allocated context generation (`RenderGraph.kt:250-256`, `:577-628`, `:698`), generation-guarded trims (`:486-495`), TAA/OIT idle trims (`:1058-1077`), queued deletes drained per frame (`:915`), `GlResourceOwner`, `CompositionSurface` idempotent restore (`CompositionSurface.kt:284-309`), context-loss recovery (`XelvicGlSurfaceView.kt:864-900`). Preserve these.
- Emergency suspend: `ThermalMonitor`/governor `SUSPEND` latch (`PerformanceGovernor.kt:1445-1462`), `XelvicGlSurfaceView` calls `renderGraph.onWorkloadSuspended()` once and skips filter render/preload/still readback (`XelvicGlSurfaceView.kt:1033-1052`), `CameraSession` drops analysis frames (`CameraSession.kt:995-997`). This is a good safety primitive; XACA should keep it separate from ordinary visual policy.
- Memory trim: `onMemoryPressureTrim` trims texture/RtPool and queues idle post/MSAA trims (`XelvicGlSurfaceView.kt:467-496`); owner-scoped TAA/OIT/MSAA are not released on pressure (comment `:462-464`). Preserve generation safety.
- Preload/pause/resume: `XelvicGlSurfaceView.kt:752-862`; `CameraLifecycleObserver.kt:26-32`, `:98-105`, `:237-256`; `CameraSession` pause/stop/resume (`CameraSession.kt:797-869`). Do not regress these while changing plan activation.

### 3.5 Telemetry and verification inventory

**Reusable infrastructure (do not rebuild):**

- `Phase0Telemetry` — frame wall/CPU, buffer acquire, present wait, snapshot readback, result age, conversion/inference, GPU timer, memory/PSS, activation LAT, tracker telemetry provider, Perfetto config (`Phase0Telemetry.kt`).
- `BottleneckAttributor` — `GPU_BOUND`, `CPU_BOUND`, `TRACKER_WAIT`, `PRESENT_LIMITED`, `DISPLAY_CAPPED`, `UNKNOWN` with evidence strings (`BottleneckAttributor.kt`).
- `FramePacingMonitor`, `GpuFrameTimer`, `ProcessMemorySampler`, `ActivationTimer`, `ReplayHarness`, `Category9GoldenGates`, `DeviceGoldenGates`.
- Tools: `tools/category9_scorecard.py`, `tools/capture_device_evidence.py`, `tools/analyze_soak.py`, `tools/category9_gate_ids.json`, `tools/validate_package.py`, `tools/package_hygiene.py`, `tools/run_phase5_matrix.py`.
- Wiring: GL renderer probe (`XelvicGlSurfaceView.kt:884-889`), display cadence and attribution (`:1189-1205`), telemetry epoch per Lens (`:169`, `Phase0Telemetry.kt:126-134`), emergency suspend (`:1033-1038`).

**Gap:** `Phase0Telemetry.epochId` is a Lens-change epoch and is independent of `QualityPlan.epochId`; plan changes are not emitted with telemetry, so a frame/thermal/attribution change cannot be joined to the plan that caused it. Add plan/contract identity to telemetry in X2/X4, not a new telemetry system.

**Current verification reality (not a green device baseline):**

- Latest device evidence `device_evidence/20261226-125105-steady/meta.json` is **unscored**: `device_class: null` (`:9`), preconditions unsatisfied (brightness/refresh/airplane/battery; `:33-40`), `scoreable: false` (`:63-67`), and its build commit is `83131ee`, not current `15e089a` (`:51-55`). The comparison capture is also unscored (`device_evidence/device_comparison/first_capture/meta.json:62-66`).
- Category 9 final verification records **806/810** JVM tests with 4 failures in `Category9Bug09CameraTransformUnitTest` (`category9_final_verification.md:13`, `:24-33`). The later low-end delivery records **907 tests, 4 failures** (903/907) in the same class (`low_end_performance_correction_delivery.md:184`, `:226`). These are pre-existing/untriaged; do not report the suite as fully green.
- No per-device scorecard exists; Category 9 `C9-*` gates are `NOT RUN`/`BLOCKED`; Category 8 device verification is outstanding (`category9_final_verification.md:63-74`).
- XACA’s cited diagnostic numbers (29 Tier C demotions/0 promotions, ~14.6 Hz tracking, inference/result-age p95s) are explicitly earlier conversation evidence, not a fresh controlled extraction (`docs/xaca.pdf`, p.2). X1 did not reproduce them.

### 3.6 Source-verified findings

| ID | Severity | Finding | Evidence |
|---|---|---|---|
| F1 | Critical | Global tier demotion can remove or alter authored visible effects; bundled beauty packages hide nodes/disable effects at C and have no `minTier`. | `PerformanceGovernor.kt:1731-1753`, `:1905-1964`; `TierPolicy.kt:52-93`; `ref_natural_beauty/manifest.json:243-266`; `no_makeup_beauty/manifest.json:188-210`. |
| F2 | Critical | The “plan” is not a pinned execution contract: `activeTier` is mutable, `QualityPlan` is republished per frame, `TierPolicy.applyEffectiveTier` is a second writer, and multiple consumers bypass the plan. | `CompiledEffect.kt:26-29`; `PerformanceGovernor.kt:660-716`; `TierPolicy.kt:99-112`; `PostRenderer.kt:2669`, `:2711`; `SceneEvaluator.kt:158`; `CompositionSurface.kt:561`; `RenderGraph.kt:2385`. |
| F3 | High | Plan is incomplete: occluder segments/preview flag are outside `QualityPlan`; occluder changes mint no epoch; non-scene camera occluder path ignores governor LOD; preview flag has no render consumer. | `QualityPlan.kt:14-22`; `TierPolicy.kt:14-40`; `RenderGraph.kt:1099`, `:2305-2308`; `PerformanceGovernor.kt:719-740`, `:818`. |
| F4 | High | Preview/photo/video can disagree under dynamic tiering: photo reads the latest plan at processing time, video records live plan changes, direct `activeTier` readers can diverge. | `StillPipeline.kt:385-394`; `CameraController.kt:995-1030`; `VideoRecorderPipeline.kt:678-708`; `CompositionSurface.kt:1009-1029`; direct-read list in §3.2. |
| F5 | High | Tracker cadence/analysis size is Step 1 of the visual ladder and is forced by thermal FLOOR/HEAVY; no independent tracking controller. | `PerformanceGovernor.kt:1666-1693`, `:1869-1890`, `:1940-1948`; `CameraSession.kt:1030-1059`. |
| F6 | High | Device capability plane is coarse and static: GPU renderer tokens + RAM/cores; no measured cost vector, persisted profile, invalidation keys, or XPI. | `DeviceProfile.kt:41-77`, `:91-145`; `ThermalMonitor.kt:70-95`; `PerformanceGovernor.kt:603-641`. |
| F7 | High | No visual contract/variants/certification; package tier overrides are authored visual differences, not certified same-look controls; legacy adapters drop fields; nested schema validation is weak. | `PackageValidator.kt:99-143`; `Compiler.kt:1347-1425`; `LegacyAdapters.kt:498-502`, `:925-947`; manifest survey. |
| F8 | High | Loading/activation prerequisites are missing or defective: preloader skips `type:"texture"`, eager `putPreloaded` bypasses staging, `switchFilter` ignores GPU readiness, installer commit is non-atomic and unsanitized. | `PackagePreloader.kt:291-325`, `:363-378`, `:514-557`; `FilterRepository.kt:142-147`; `PackageInstaller.kt:70`, `:163-176`. |
| F9 | High | Thermal FLOOR still invokes package Tier C/256/8×12/15 Hz behavior; under XACA, safety must not silently select a lower visual product. | `PerformanceGovernor.kt:1905-1964`; `TierPolicy.kt:52-93`; `ref_natural_beauty/manifest.json:243-266`. |
| F10 | Medium | Package integrity/distribution gaps: SHA-256 only when declared, no package signature/trust root/catalog; `revalidatePersistedPackage` requires `path` while manifests use `uri`; duplicate top-level manifest. | `PackageValidator.kt:2093-2115`; `PackageInstaller.kt:209`; `ref_natural_beauty/manifest.json:25`; `app/src/main/assets/filters/manifest.json:1-5`; `app/build.gradle.kts:132-134` (unused network deps). |
| F11 | Medium | Telemetry lacks plan identity; latest device evidence is unscored; all device gates remain pending; 4 BUG-09 failures unresolved. | `Phase0Telemetry.kt:126-134`; `device_evidence/20261226-125105-steady/meta.json:9,33-40,63-67`; `category9_final_verification.md:24-33`, `:63-74`. |
| F12 | Medium | Schema/validation edge cases: `requires.runtime` not checked by Compiler/bundled-directory path; `compatibility.maxFaces` is advisory; `photo.deterministic` ignored; lifecycle values not enum-validated; invalid `minTier` silently ignored. | `PackageValidator.kt:161-166`; `FilterRepository.kt:103-147`; `Compiler.kt:1427-1448`; `PackageValidator.kt:923-941`; `TierPolicy.kt:218-233`. |

---

## 4. XACA v1.1 evaluation

### 4.1 Strengths

- Correctly separates **authoring contract**, **activation-time selection**, and **runtime control plus separate safety**. This maps cleanly onto the existing separation between `Compiler`/`PackageValidator`, governor selection, and render/capture.
- Rejects a scalar score as a gate; keeps a scalar only for discovery and requires a capability vector for execution (`docs/xaca.pdf`, p.5). This is important because the current device plane is already too coarse.
- Universal-first authoring with variants only on measured benefit matches the existing package/budget/asset pipeline and avoids three-asset sprawl.
- Unknown-safe behavior and explicit unsupported state align with existing `UNKNOWN`/`UNAVAILABLE` conventions and avoid guessing weak hardware.
- Keeps thermal/memory/lifecycle safety and allows emergency suspension with an explicit reason; this preserves the existing `SUSPEND` mechanism while removing ordinary visual demotion.
- Preserves MediaPipe, 2-face support, RenderGraph, animation, transfer, and existing Category 8–10 work; explicitly says not a rewrite (`docs/xaca.pdf`, p.10–12).
- Incremental X1–X9 plan with separate delivery records and honest gate vocabulary matches the repository’s existing verification culture.

### 4.2 Architectural weaknesses and missing dependencies

1. **Plan identity is underspecified.** XACA says “one immutable selected execution plan,” but does not define its type, lifetime, identity, generation, or how it differs from the existing `QualityPlan`. The current code has a per-frame `QualityPlan` and mutable `activeTier`; the migration must introduce a separate `ExecutionPlan` (activation-scoped) and `RuntimeState` (per-frame), or the old behavior will leak through.
2. **Schema/version conflict.** XACA’s illustrative manifest uses `"schemaVersion": 2` (`docs/xaca.pdf`, p.6), while current packages use `"schema": "xfilter/3"` and legacy packages use `schemaVersion: 1/3` with `engineContract`. X3 must choose a single new schema (for example `xfilter/4`) and preserve legacy adapters; do not paste the illustrative JSON into current packages.
3. **Legacy semantics are unresolved.** Existing `tiers` B/C overrides intentionally change appearance and remove effects. XACA’s “same look across supported devices” cannot simultaneously preserve those packages’ current tier-specific product. A compatibility policy is required: legacy packages remain in a clearly labeled legacy mode (activation-time profile only, no ordinary runtime demotion) until migrated/certified, or they are migrated package by package. Silently mapping old tiers to XACA would either break performance or keep visual demotion.
4. **Certification is a governance problem, not a JSON flag.** The proposal correctly says a package cannot certify itself (`docs/xaca.pdf`, p.6), but does not define who issues certification, what fixtures/tolerances prove it, or how engine/model/OS version changes invalidate it. X3/X8 need engine-issued certification records, reference fixtures, and per-variant parity gates.
5. **Cost ranking is not specified.** “Cheapest equivalent plan with sufficient quality and headroom” needs a formal ranking: hard constraints first (visual contract, capability, memory/thermal budget), then estimated/measured cost with confidence, then deterministic tie-break. Without it, selection can oscillate, under-provision low-end devices, or become a new hidden tier.
6. **Runtime-control scope exceeds current engine capability.** XACA lists “internal render resolution/sampling, pass fusion, ROI work, unnecessary draw skips” (`docs/xaca.pdf`, p.8). The engine currently has post-scale allow-lists (`skinSoften`/`bilateral` 0.5, `softFocus` 0.25, device-gated `blur` 0.5), coverage/occlusion gates, and optional dense flow. General render-resolution scaling, pass fusion, ROI skipping, and draw skipping do not exist. Do not claim them in X5; build only measured, certified controls.
7. **AA/OIT/texture/occluder changes are not automatically “same look.”** TAA/MSAA off changes edge quality; OIT off changes transparency ordering; texture cap reduction changes texture detail; occluder segment reduction changes silhouette/occlusion; `paramOverrides` change intensity/radius/amount. These must be classified as certified same-look controls, safety-only, or removed from ordinary runtime policy. The current `minTier`/ceiling behavior also silently caps content floors rather than reporting incompatibility.
8. **Beauty “advanced skin-aware” has no current neck/skin segmentation.** Existing `skin` mask is `face_oval - eyes - eyebrows - lips`; beauty passes are landmark-driven (`PostRenderer.kt:31-37`). Face/neck consistency needs a new mask/region definition or optional segmentation model; the proposal correctly keeps ML optional, but licensing, cost, privacy, skin-tone/lighting parity, and fallback must be explicit gates.
9. **Remote/SDK trust boundary is missing.** Current packages have asset hashes only when declared and no package signature, catalog, expiry, rollback, or offline cache policy. The proposal names the right pieces, but X9 must define signed metadata/asset delivery and atomic install before any remote feature; `okhttp`/`retrofit` dependencies exist but no source uses them.
10. **Evidence basis is historical.** The PDF’s numbers are not a controlled current benchmark and the latest device bundle is unscored. X8 must produce fresh, comparable evidence; X1 cannot claim current 29 demotions/14.6 Hz/p95 values.

### 4.3 Unnecessary complexity / overreach to avoid

- Do **not** add a new ML model, replace MediaPipe, add a second tracker, or force single-face mode.
- Do **not** create three variants of every asset; universal-first, variants only after measured benefit and visual certification.
- Do **not** add a synthetic startup benchmark that competes with the LAT < 650 ms budget; use free API/GL signals and session telemetry, as `DeviceProfile` already reasons (`DeviceProfile.kt:32-40`).
- Do **not** rewrite RenderGraph, GLB/skinning/morph, facial transfer, animation, multi-face, or capture pipelines. Preserve Category 8–10 delivery.
- Do **not** build a remote admin portal, CDN, or Flutter/React Native bridges in X9; define the SDK/package contract and local delivery boundary first.
- Do **not** duplicate telemetry, scorecard, replay, or gate infrastructure; extend Category 9/10 tools.
- Do **not** implement general pass fusion/ROI/draw-skip controls until a specific measured bottleneck and visual certification justify them.

### 4.4 Optimization and reuse opportunities

- Extend the existing `QualityPlan` immutability/epoch pattern into a pinned `ExecutionPlan` + per-frame `RuntimeState`; keep the atomic publication boundary.
- Reuse `Phase0Telemetry`/`BottleneckAttributor`/`GpuFrameTimer`/`ProcessMemorySampler`/`ActivationTimer`/`FramePacingMonitor` for capability evidence and plan telemetry; add plan ID/contract hash to reports.
- Reuse `PackageBudgets`, `CapabilityRegistry`, `PackageValidator` asset checks, `PackageInstaller` archive guards, `PackagePreloader` generation tracking/rollback, and `TextureCache` cap-keyed cache.
- Reuse `BeautyCoverageGate`, `BeautyOcclusionGate`, `PostRenderer` half/quarter-res masked beauty path, and `TierPolicy.snapPostScale`/`capabilityPostScaleCap` as candidate certified controls.
- Reuse `Category9GoldenGates`, `DeviceGoldenGates`, `tools/category9_scorecard.py`, `capture_device_evidence.py`, `analyze_soak.py` for XACA acceptance; add XACA-specific gate IDs/fixtures rather than a new harness.
- Fix plan churn and duplicate writers: one plan publisher, one `activeTier`-free consumer contract, no direct `tierOverrides` reads outside the plan builder/legacy adapter.
- Fix loading prerequisites (texture-type staging, selective staging, readiness-gated activation, atomic install) as part of X4, not as an afterthought.

---

## 5. Category 1–10 reconciliation and traceability matrix

### 5.1 Category-wise traceability

Status vocabulary: **PRESERVED**, **REPLACED_BY_XACA**, **REQUIRED_PREREQUISITE**, **DEVICE_VERIFICATION_PENDING**, **DEFERRED**. A row can carry multiple statuses when only part of the category changes.

| Category | Delivered / existing capability | Disposition | Evidence / notes |
|---|---|---|---|
| **1 — App entry, UI shell, camera wrapper, repository, lifecycle** | Path A/B unified pipeline; R2 live/capture/overlay; BUG-01 lifecycle; context-loss/EGL fixes; UI/repository wiring. | **PRESERVED**; **REQUIRED_PREREQUISITE** (plan/selection integration, SDK facade in X9); **DEVICE_VERIFICATION_PENDING**. | `xelvic_rendering_path_audit.md:10-22,45-65,195-203`; `category8_snap6_render_audit.md:20-25`; `bug_01_04_investigation.md:9-13,22`; `category8_device_regression_p1.md:15-23,44-58`. |
| **2 — Camera input/OES/video capture** | R1.2a/b, R1.3, R1.3c/d; BUG-09 transform fix; W4 independent camera source; video records scene FBO. | **PRESERVED**; **REQUIRED_PREREQUISITE** (tracking policy extraction, video plan pinning); **DEVICE_VERIFICATION_PENDING**. | `category8_snap6_render_audit.md:35-47,60-62`; `bug_09_camera_transform_resolution.md:9-49`; `category10_w4_delivery_record.md:53-64`. |
| **3 — Still photo/offscreen** | BUG-06 crop/aspect/mirror/FOV parity; W1 multi-face still; Phase 4/5 EGL mesh/morph/skin; R3.1 still MSAA; CPU fallback. | **PRESERVED**; **REQUIRED_PREREQUISITE** (capture-time plan snapshot, no direct `activeTier`); **DEVICE_VERIFICATION_PENDING**. | `bug_04_06_resolution.md:1-6,138-156`; `category10_w1_delivery_record.md:1-7,42-50,71-73`; `phase4_face_mesh_geometry.md:60-61`; `phase5_gltf_morph_skinning.md:108-110`. |
| **4 — Perception (MediaPipe landmarks/blendshapes, 2-face)** | Phase 0 landmark contract; Phase 6 identity slots/shared-effect 2-face; BUG-04 rigid anchor/damping; WS-6 tracker instrumentation. | **PRESERVED** (MediaPipe, 2-face, 468/478 contract); **REQUIRED_PREREQUISITE** (independent `TrackingPolicy`); **DEVICE_VERIFICATION_PENDING**. | `phase0_contract_lock.md:23-62`; `phase6_multiface_decision.md:23-31`; `bug_01_04_investigation.md:408-451`; `low_end_performance_correction_delivery.md:133-150`. |
| **5 — Temporal signal, smoothing, prediction** | One Euro, pose decomposition, adaptive 50–80 ms horizon, replay/jitter/fast-motion/lifecycle tests. | **PRESERVED**; **REQUIRED_PREREQUISITE** (freshness/motion calibration in X6); **DEVICE_VERIFICATION_PENDING**. | `LatencyCompensator.kt:59-60`; `ReplayHarness.kt`; `category9_final_verification.md:48-49`. |
| **6 — Package compiler/validator/preloader** | `xfilter/3` strict top-level schema; feature negotiation; asset hashes/GLB checks; budgets; transactional temp install; preloader generation/rollback. | **PRESERVED** (validator/compiler/budgets/assets); **REPLACED_BY_XACA** (tier resolution/visual override semantics); **REQUIRED_PREREQUISITE** (contract/variants/selective loading/atomic install); **DEVICE_VERIFICATION_PENDING** (no device gate yet). | `PackageValidator.kt:98-178`; `PackageBudgets.kt`; `PackagePreloader.kt:34-40`, `:514-557`; `PackageInstaller.kt:50-176`. |
| **7 — Scene graph, anchors, behaviors, materials** | Phase 1/2/5/6; R0 baseline; W2 animation; W4 facial transfer; behavior runtime; GLB LOD. | **PRESERVED**; **REQUIRED_PREREQUISITE** (route all visibility/behavior/material/tier reads through pinned plan); **DEVICE_VERIFICATION_PENDING**. | `phase1_face_image_parity.md:171-178`; `phase2_attachment_point_parity.md:113-124`; `category10_w2_delivery_record.md:11-73`; `category10_w4_delivery_record.md:19-96`. |
| **8 — RenderGraph / render targets** | R0–R7 render features (MSAA, TAA, depth/early-Z, depth fade, log depth, OIT, FP16/ASTC, per-camera post/overlay); device regression fixes. | **PRESERVED**; **REPLACED_BY_XACA** (ordinary AA/OIT/tier shedding policy only); **REQUIRED_PREREQUISITE** (unified plan consumption); **DEVICE_VERIFICATION_PENDING**. | `category8_snap6_render_audit.md:14-69`; `category8_r6_hardening.md:7-11`; `category8_r7_oit.md:8-15`; `category8_device_golden_gates.md:97-118`. |
| **9 — Performance governor, thermal, tier policy, telemetry** | Category 9 Phases 0–6; gate registry/scorecard/replay; WS-1/2/3/4/6-instr/7; thermal/memory safety; emergency suspend. | **REPLACED_BY_XACA** (global visual tier ladder/`currentTier` as product selector); **PRESERVED** (thermal/memory/lifecycle safety, telemetry, scorecards, replay, capability classification primitives); **REQUIRED_PREREQUISITE** (plan telemetry, device scoreability, BUG-09 triage); **DEVICE_VERIFICATION_PENDING**. | `category9_final_verification.md:42-49,62-74`; `low_end_performance_correction_delivery.md:5-15,122-150`; `Category9GoldenGates.kt`. |
| **10 — Filter packages/assets (10A 3D, 10B beauty/2D/transfer)** | GLB/PBR/LOD, morph/skinning, animation, facial transfer, beauty, 2D sprites, multi-prop, authoring hygiene; W1/W2/W4 delivered headless. | **PRESERVED** (capabilities/assets); **REPLACED_BY_XACA** (tier-based visual removal/param reduction as ordinary policy); **REQUIRED_PREREQUISITE** (universal-first contract/certification, beauty mask work); **DEVICE_VERIFICATION_PENDING** (W1/W2/W4 gates). | `category10_filter_asset_audit.md:182-194`; `category10_w1_delivery_record.md:5-7,71-73`; `category10_w2_delivery_record.md:8-9,94`; `category10_w4_delivery_record.md:10-13,128-155`. |

### 5.2 Workstream-level disposition

| Work item | Disposition | Reason / source |
|---|---|---|
| Category 8 R0–R7 render contracts | **PRESERVED**; **DEVICE_VERIFICATION_PENDING** | Keep RenderGraph/MSAA/TAA/OIT/depth/post/overlay/camera behavior. All device gates unrun (`category8_device_golden_gates.md:97-118`; `category8_r0_contract_lock.md:461`; `category8_r6_hardening.md:173-177`; `category8_r7_oit.md:12-15,187-198`). |
| Category 9 telemetry/gates/replay/scorecards | **PRESERVED**; **REQUIRED_PREREQUISITE** | Reuse `Phase0Telemetry`, `BottleneckAttributor`, `Category9GoldenGates`, tools. Need plan identity and scoreable device evidence. |
| Category 9 global tier ladder / `QualityPlan` as product selector | **REPLACED_BY_XACA** | This is the core replacement: no ordinary global visual demotion; pinned plan + certified controls + separate safety. |
| Category 9 thermal/memory/lifecycle safety | **PRESERVED**; **REQUIRED_PREREQUISITE** | Keep latches, suspend, generation/ownership guards. Replace FLOOR’s Tier C behavior. |
| Category 9 WS-1 entry classification / WS-2 arbitration / WS-3 telemetry / WS-4 post scale / WS-7 warmup | **PRESERVED** as inputs; **REQUIRED_PREREQUISITE** | Reuse classification/telemetry/post-scale/warmup. WS-4 scale needs visual certification; WS-2 ladder is replaced by control policy. |
| Category 10 W1 multi-face photo | **PRESERVED**; **DEVICE_VERIFICATION_PENDING** | `category10_w1_delivery_record.md:1-7,42-50,71-73`. |
| Category 10 W2 character animation | **PRESERVED**; **DEVICE_VERIFICATION_PENDING** | `category10_w2_delivery_record.md:11-73,94-102`; high-capacity 16/48 remains inactive. |
| Category 10 W4 facial texture transfer | **PRESERVED** (capability); **REPLACED_BY_XACA** (tier C reduce/disable policy); **DEVICE_VERIFICATION_PENDING** | `category10_w4_delivery_record.md:10-13,53-64,128-155`; `category10_w4_device_gates.md:7-9,73-87`. |
| BUG-01 lifecycle | **PRESERVED**; **DEVICE_VERIFICATION_PENDING** | `bug_01_04_investigation.md:9-13,22,99,468-470`. |
| BUG-02/03/04/05/06/09 fixes | **PRESERVED**; **DEVICE_VERIFICATION_PENDING** | `bug_04_06_resolution.md:138-156`; `bug_05_scaled_post_corruption.md:95-111`; `bug_09_camera_transform_resolution.md:51-62`; 4 BUG-09 test failures remain (`category9_final_verification.md:24-33`). |
| WS-5 adaptive render scale / pass skipping; WS-6 policy; WS-7 UI/HWUI priority | **DEFERRED** | Explicitly not delivered (`low_end_performance_correction_delivery.md:12-15,221-227`; `low_end_performance_correction_plan.md:612-688`). X5 must not pretend these controls exist. |
| O6.1–O6.4 (Draco, distance LOD, scene streaming, render/perf replay) | **DEFERRED** | `category9_final_verification.md:72-74`; `category9_phase6_delivery_record.md:89-90`. |
| S2-1 analysis floor 320, P98 preview flag, P4.6b occlusion gate, partial named-target RT trim | **DEFERRED** | `category9_final_verification.md:72-74`; `category9_phase5_delivery_record.md:42-43`. |
| Category 10 W3 audio lip-sync, W5 authoring extensibility, W6 budget closure, W7 package integration | **DEFERRED / not delivered** | No delivery record; `category10_filter_asset_audit.md:199-226`. |
| Skull/ear geometry/UV1, audio/viseme, generative face swap, per-face effect selection | **DEFERRED** | `phase4_face_mesh_geometry.md:76-86,116-122`; `category10_w4_device_gates.md:152-153`; `phase6_multiface_decision.md:47-58`. |
| New ML beauty/segmentation, MediaPipe replacement, new tracker | **DEFERRED / out of scope** | XACA says optional ML only after baseline (`docs/xaca.pdf`, p.10); non-negotiable constraint. |
| Remote catalog/admin portal/CDN, Flutter/RN bridges, arbitrary downloaded code | **DEFERRED** (X9 contract only) | XACA p.11; define trust/delivery contract, do not build portal/bridges in this migration. |

### 5.3 Device verification pending (not PASS)

- **Category 8:** all golden gates are blank/unrun (`category8_device_golden_gates.md:97-118`; `category8_r0_contract_lock.md:461`; `category8_r6_hardening.md:173-177`; `category8_r7_oit.md:12-15,187-198`; retest checklist `category8_device_regression_p1.md:167-183`).
- **Category 9:** device audit D1–D14: D4 LAT fail/unverifiable, D8 RAM fail, D13 attribution fail, D2 inconclusive, D3/D6/D10 not exercised, D9 unverifiable, D11 not measured, D12 not verified, D14 not run (`category9_phase0_phase1_device2_evidence_audit.md:311-326`). No scorecard; `C9-*` gates NOT RUN/BLOCKED (`category9_final_verification.md:63-74`; `category9_phase5_delivery_record.md:6-8,44-49`). Low-end G-1–G-10 not run (`low_end_performance_correction_delivery.md:39,61,90,113-116,198-205`).
- **Phase 0–6:** device captures outstanding for all phases (`phase0_contract_lock.md:193-194`; `phase1_face_image_parity.md:180-182`; `phase2_attachment_point_parity.md:133`; `phase3_occlusion_completeness.md:114,126`; `phase4_face_mesh_geometry.md:112,122`; `phase5_gltf_morph_skinning.md:100,113`; `phase6_multiface_decision.md:60-64`).
- **Category 10:** W4-G1–G13 unexecuted (`category10_w4_device_gates.md:7-9,73-87,148-149`); W1/W2 device gates not run (`category10_w1_delivery_record.md:71-73`; `category10_w2_delivery_record.md:8-9,94,98-102`).
- **BUGs:** BUG-01–06 and BUG-09 hardware acceptance pending (`bug_01_04_investigation.md:12-13,445-451`; `bug_04_06_resolution.md:138-156`; `bug_05_scaled_post_corruption.md:95-111`; `bug_09_camera_transform_resolution.md:51-62`).
- **Latest evidence:** `device_evidence/20261226-125105-steady` is unscored (`meta.json:9,33-40,63-67`); build commit `83131ee` differs from current `15e089a` (`:51-55`). Do not use it as an XACA baseline.
- **Test state:** 903/907 documented in the latest low-end delivery with 4 pre-existing `Category9Bug09CameraTransformUnitTest` failures (`low_end_performance_correction_delivery.md:184,226`); earlier final verification 806/810 (`category9_final_verification.md:13,24-33`). No claim of a green full suite.

### 5.4 Deferred work

- Performance: WS-5 adaptive render scale/pass skipping; WS-6 analysis-stream/queue-depth/async overlap policy; WS-7 UI/HWUI priority re-evaluation (`low_end_performance_correction_delivery.md:12-15,221-227`; `low_end_performance_correction_plan.md:612-688`).
- Render: per-camera custom passes; sRGB deviation; OIT+TAA interaction unmeasured; ray tracing/Vulkan/TAA-deforming content (`category8_snap6_render_audit.md:44,733-740`; `category8_r6_hardening.md:126-130`; `category8_r7_oit.md:194-195`).
- Category 9: O6.1–O6.4, S2-1 default analysis floor, P98 preview flag, P4.6b beauty occlusion gate, partial named-target RT trim (`category9_final_verification.md:72-74`; `category9_phase6_delivery_record.md:89-90`).
- Category 10: W3 audio lip-sync, W5 authoring extensibility, W6 budget closure, W7 package integration; Draco/distance LOD/scene streaming/render-perf replay; `cartoon_puff_advanced_kit` unintegrated; skull/ear/UV1 data; per-face effect selection (`category10_filter_asset_audit.md:182-194,199-233`; `phase6_multiface_decision.md:47-58`).
- XACA: optional ML beauty/segmentation, synthetic startup probe, remote admin/CDN, Flutter/RN bridges, arbitrary downloaded code — explicitly deferred or out of scope.

### 5.5 Document contradictions and stale records to resolve

- **BUG-09 status drift:** `bug_09_camera_transform_resolution.md:45-46` claims 8/8 and 764 tests/0 failures, while later records report 4 failing `Category9Bug09CameraTransformUnitTest` cases (`category9_final_verification.md:13,24-33`; `low_end_performance_correction_delivery.md:184,226`). Treat the latest 4 failures as open until triaged; do not mask them.
- **Test count drift:** 473 → 480 → 503 → 764 → 810 → 907 across point-in-time records (`category8_device_golden_gates.md:31`; `category8_r7_oit.md:17`; `category8_r6_hardening.md:163-164`; `bug_09_camera_transform_resolution.md:46`; `category9_final_verification.md:13`; `low_end_performance_correction_delivery.md:184`). Record the exact run/commit for XACA gates; do not compare counts as quality.
- **W2 record internal conflict:** delivered sections P-W2.2–P-W2.5 (`category10_w2_delivery_record.md:33-73`) vs “Not claimed” saying joint binding/clip blending/CPU parity/per-face state not implemented (`:100-101`). Reconcile before X7/X8.
- **Per-camera overlay wording:** `category8_snap6_render_audit.md:44` says overlay/custom passes deferred, but `:60-62` says overlay delivered; only custom passes remain deferred. `beauty_package_authoring_contract.md:683` also says per-camera post/overlay fail closed, which is stale relative to R1.3b/R1.3d.
- **Stale tier-audit finding:** `xelvic_tier_audit.md:215-227,643-647` says memory pressure is decoupled from the governor; current source syncs it (`PerformanceGovernor.kt:1223`; `ThermalMonitor.kt:277-287`). The mutable `CompiledEffect.activeTier` finding remains valid.

---

## 6. Target migration architecture

### 6.1 Three planes plus safety, with explicit types

**Authoring plane**

- Package declares a **visual contract**: required semantic effects, required asset invariants (placement/anchor/occlusion/material semantics), allowed execution variants, certified runtime controls, budgets, and reference fixtures.
- Universal-first: one efficient universal asset/effect implementation; variants only when measured benefit justifies authoring, memory, and certification cost.
- Legacy `tiers` remain readable for compatibility but are not interpreted as “ordinary runtime quality” in XACA mode. They are either an activation-time legacy profile or migrated into certified variants/contracts.

**Selection plane**

- `DeviceCapabilitySnapshot`: typed, versioned, provenance-labeled capability vector (§6.2).
- `ExecutionPlan`: immutable, activation-scoped: `planId`, `planGeneration`, `packageId`, `packageVersion`, `contractHash`, `variantId`, selected assets/executables, certified control policy, budgets, engine/model/OS compatibility keys. One plan per active Lens; pinned until a new activation or explicit safety suspension.
- `ExecutionPlanResolver`: enumerate contract-valid candidates → capability check → budget/memory/thermal check → cost ranking → deterministic selection; unknown → universal; no candidate → explicit unsupported/pending; retain previous valid plan on failure.

**Runtime plane**

- `RuntimeState` (per frame): current certified control values (e.g., approved post scale, approved sampling policy), measured workload, timers/hysteresis. It can change only controls certified in the plan; it cannot change required effects, variant identity, or authored visual parameters unless the plan explicitly lists a certified same-look control.
- `SafetyState`: thermal/memory/lifecycle state and emergency suspension. Safety is not an aesthetic tier; if safe controls are insufficient, suspend effects and report why.

**Telemetry**

- Every frame/report includes `planId`, `planGeneration`, `contractHash`, `variantId`, and the plan epoch; join to existing `Phase0Telemetry`/`BottleneckAttributor` evidence. Do not create a second telemetry stack.

### 6.2 Multidimensional Device Performance Index

**Design**

- `DeviceCapabilitySnapshot` fields (all optional/provenance-labeled):
  - Identity/invalidation: engine version, package schema version, model/asset version, OS/SDK, driver/GL renderer/vendor, device model/SoC, display refresh/range, camera capabilities.
  - Graphics: GLES version/extensions, max texture/RT/samples, shader precision/limits, GPU class hint, measured GPU frame cost (p50/p95), GPU-bound attribution.
  - CPU/inference: core count, measured conversion/inference cost, tracker cadence/result age, CPU/tracker contention attribution, delegate type.
  - Memory/thermal: total/available RAM, process PSS, engine-owned RT/texture bytes, memory-pressure history, thermal status/headroom trend.
  - Camera/display: arrival cadence, accepted/converted frames, presentation cadence, display-capped evidence.
  - Confidence/provenance: `MEASURED`, `ESTIMATED`, `UNAVAILABLE`, source, timestamp, sample window, confidence.
- **Scalar XPI is optional** for catalog discovery only; it must never gate execution or choose a visual variant.
- **Cache** stable capability locally; keep transient session workload separate; invalidate on engine/model/OS/driver/package-schema changes. Unknown capability uses the certified universal path; no guessing weak hardware.
- **No synthetic startup benchmark.** Use free API/GL queries and existing session telemetry; respect LAT budget. This matches `DeviceProfile.kt:32-40`.
- **Reuse:** `DeviceProfile` GL probe, `ThermalMonitor` signals, `Phase0Telemetry`, `BottleneckAttributor`, `GpuFrameTimer`, `ProcessMemorySampler`, `FramePacingMonitor`, `ActivationTimer`. Replace `DeviceProfile`’s coarse classification only after the snapshot is in place; keep a compatibility adapter.

**Acceptance:** unknown profile never selects a lower visual product; snapshot has provenance and invalidation; repeated sessions reuse cached stable facts; telemetry can explain why a plan was chosen; no startup benchmark over LAT budget.

### 6.3 Universal-first authoring and visual parity

**Contract content**

- Required semantic effects (e.g., `skin`, `blush`, `sunflower`, `glasses_bridge`), required nodes/passes/materials, invariants (anchor, dimensions, pivot, occlusion, colour/scale, texture/geometry silhouette), allowed certified controls, variant equivalence class, budgets, reference fixtures.
- Each variant has an engine-issued certification record: compiler/validator result, fixture hashes, visual parity evidence, device matrix, engine/model/OS keys, expiry/invalidation. A package’s own `certified: true` is not trusted (`docs/xaca.pdf`, p.6).
- Legacy `xfilter/3`/legacy schema packages compile to a **legacy plan** with a single variant and all existing nodes/passes required. Legacy tier overrides are handled only by the legacy adapter; they are not XACA-certified same-look controls.
- New schema should be explicit (proposed `xfilter/4`), with strict nested validation and Python parity. Do not use the illustrative `schemaVersion: 2` directly without reconciling the existing `xfilter/3`/legacy version families.

**Parity rule**

- Same required effects and intended appearance across supported devices; not pixel equality or 60 FPS on all hardware. Device variation may change internal implementation only when certified same-look; no auto strength reduction, no hidden effect, no “high vs low product.”
- Visual acceptance uses reference fixtures and per-effect invariants (mask/detail/colour/placement/occlusion) plus device review; thresholds are calibrated in X8, not invented in X1.

### 6.4 Device-aware asset and execution selection

**Resolver order**

1. Discover package/version; validate schema, contract, dependency graph, hashes/signature (when remote), engine/model compatibility.
2. Enumerate candidates whose required effects and variants are present and certified for the current capability keys.
3. Filter by hard budgets: memory/RT/texture/geometry/activation/target cadence; reject candidates that cannot meet them.
4. Rank by sustainable cost with headroom, using measured device/lens evidence where available; deterministic tie-break (prefer universal, lower memory, lower draw/triangle cost, stable variant id).
5. Select one plan, preload only its assets/shaders, and require readiness before activation.
6. On failure/unknown feasibility: try the certified universal candidate if supported; otherwise stay on the previous Lens/plan or show explicit unsupported; never present partial cosmetic output.

**Asset loading**

- Plan-aware selective staging: validate/compile manifest, resolve variant, stage only selected assets; handle all asset types (`image`, `texture`, `mask`, `lut`, `model`) consistently; GPU readiness is a condition of activation, not an assumption.
- Cache key includes package/version/plan/variant/texture cap/context generation; do not preload every bundled package eagerly.
- Keep `PackageBudgets` content validation but make it variant-aware (account selected assets and memory); retain archive guards, hashes, and rollback.

### 6.5 Stable execution plans without sudden visual degradation

**Plan pinning**

- Pin the `ExecutionPlan` at activation. The active appearance (required effects, assets, anchors, material semantics, authored intensities) does not change during ordinary use.
- A Lens switch activates a new plan only after readiness; previous valid plan remains active on failure. Do not carry old Lens overload urgency into a new Lens’s visual decision (current `resetForLensSwitch` does carry urgency; `PerformanceGovernor.kt:1299-1325`). Thermal/memory device latches remain separate and may still apply safety.
- Remove global tier demotion from ordinary runtime. Remove/retire `currentTier` as a product selector and make `TierPolicy.applyEffectiveTier` a legacy-only path.

**Certified control policy (candidate list, to be proven)**

| Current control | XACA classification (proposed) | Required proof / action |
|---|---|---|
| Post-scale allow-list: `skinSoften`/`bilateral` 0.5, `softFocus` 0.25, device-gated `blur` 0.5 | Candidate certified same-look control | WS-4 visual A/B sign-off pending (`low_end_performance_correction_delivery.md:61`); certify per package/effect; keep blur device-gated and kill switch. |
| `textureMaxSize` reduction | Not same-look by default | Texture detail changes; only allow if package/contract certifies it; otherwise safety-only. |
| Occluder segment reduction | Not same-look by default | Occlusion/silhouette changes; keep out of ordinary runtime or certify; fix non-scene camera inconsistency. |
| AA (TAA/MSAA) disable | Not same-look by default | Edge quality changes; only certified for packages where visual delta is proven; otherwise safety/emergency. |
| OIT peel disable | Not same-look by default | Transparency order changes; certify against R7 golden or safety-only. |
| `paramOverrides` / `disabledBehaviors` / `disabledPasses` / `hideNodes` | Prohibited for required effects in ordinary runtime | Migrate to contract/legacy profile; never use as runtime overload response. |
| `isPreviewQualityReduced` | Debug/opt-in only | Not an ordinary XACA control; currently no render consumer. |
| Tracker cadence/analysis size | Move to independent tracking policy | Not a visual control; evidence-driven in X6; preserve 2-face/80 ms. |

**Safety**

- Keep thermal/memory latches, thermal action levels, memory trim, emergency suspend, generation-safe ownership.
- Change `FLOOR` so it does not select package Tier C overrides; apply certified safety controls, and if insufficient, escalate to explicit emergency suspension with reason. Never claim same output when suspended.
- Keep `SUSPEND` immediate for EMERGENCY/SHUTDOWN (`PerformanceGovernor.kt:1444-1465`).

### 6.6 Evidence-driven tracking optimization

- Extract `TrackingPolicy` from the visual ladder: inputs are measured camera arrival, accepted/converted frames, result age, conversion/inference cost, CPU/tracker attribution, thermal safety; outputs are tracker cadence/analysis size/delegate/flow policy. Preserve `MultiFaceSupport.MAX_SUPPORTED_FACES = 2`; no forced single-face; no new tracker/model.
- Keep `LatencyCompensator` hard ceiling 80 ms and existing 15–30 Hz contract until device evidence supports a change. XACA says calibrate jitter vs motion response; use replay + device A/B, not speculative tuning.
- Reuse `Phase0Telemetry` (result age, conversion/inference p50/p95, camera arrival, provider defer/drop/in-flight) and `BottleneckAttributor` (`TRACKER_WAIT` > 120 ms). Add plan ID to reports.
- Optimize camera freshness first: measure arrival/accepted/converted, latest-frame policy, conversion/scheduling; then CPU/GPU delegate A/B with actual Beauty/GLB workload; then smoothing/prediction calibration. Do not change model/quantization without evidence and licence check.
- Still uses fresh authoritative still inference; video preserves timestamp/transform parity. Preserve BUG-04/06/09 fixes.

### 6.7 Advanced skin-aware beauty processing

- Baseline first: keep current landmark masks (`face_oval - eyes - eyebrows - lips`), bilateral/skinSoften half-res, softFocus quarter-res, coverage/occlusion gates, and full-res masked composite (`PostRenderer.kt:31-37`, `:1791-1823`; `BeautyCoverageGate.kt`; `BeautyOcclusionGate.kt`).
- Add face/neck consistency as an **experiment**: extend region mask/geometry to exposed neck, protect eyes/lips/hair via landmarks, evaluate skin-tone/lighting/edge cases; do not change authored intensity automatically. If landmark-only cannot meet the desired look, prototype optional on-device segmentation/blemish model only after licence, cost, privacy, and visual parity review (`docs/xaca.pdf`, p.10). No new ML in X2–X6.
- Universal-first Natural Beauty and Sunflower packages: required effects active on all supported devices; variants only if measured benefit; no Tier C hiding. Remove/retire tier param/scale overrides from these packages or certify them as same-look controls.
- Preserve `FacialTransferPolicy` capability but decouple from tier; W4 transfer remains authored texture on fallback (`category10_w4_delivery_record.md:53-64`).

### 6.8 Future SDK and remote filter distribution compatibility

- **Trust:** package-level signature/trust root (e.g., signed manifest/JWS or equivalent), mandatory content hashes, engine/schema/model compatibility keys; reject unsigned/tampered content; no arbitrary executable code.
- **Catalog/delivery contract:** versioned filter ID/metadata, immutable package versions, selected asset delivery, cache/expiry, rollback/last-known-good, offline bundled/cached path. This is an X9 contract; do not build the admin portal/CDN in this migration.
- **Install/activation:** stage download/validate/compile/plan/prewarm/atomic commit; retain previous valid package/plan; fix current installer non-atomic delete-before-rename and id/path sanitization first.
- **SDK boundary:** platform-neutral concepts (list/activate filter, preview surface, still/video output, lifecycle, diagnostics); current app remains a separate camera-filter feature. Flutter/React Native bridges are later, not X9 implementation.
- **Reuse:** existing `okhttp`/`retrofit`/`moshi` deps (`app/build.gradle.kts:132-134`) can support later delivery but are unused today; existing `PackageInstaller` archive guards/hashes and `PackagePreloader` generation tracking are the base.

---

## 7. Revised X1–X9 implementation sequence

### 7.1 Sequence and gates

| Phase | Objective | Dependencies | Exit gate |
|---|---|---|---|
| **X1** | Audit + migration plan (this report). | None. | Report approved with binding corrections; use existing `XACA` branch; no new branch; no source changes. |
| **X2** | Device intelligence: typed capability snapshot, provenance/confidence, local cache/invalidation, telemetry join; no visual changes. | X1; existing `XACA` branch. | Focused tests for unknown-safe/invalidation/provenance/transient correlation; one debug build; no device benchmark; no visual diff. |
| **X3** | Contract/schema: visual contract, variants, certification records, strict nested validation, Python parity, legacy adapter; no runtime selection yet. | X1; can run parallel with X2. | All existing packages compile to same baseline; new contract opt-in; validator/Python parity; warnings/errors preserved. |
| **X4** | Resolver + selective loading: deterministic `ExecutionPlan`, plan-aware staging, readiness-gated atomic activation, rollback; feature flag off by default. | X2 + X3. | Pure resolver tests; deterministic plan for same inputs; failed activation preserves previous; legacy path unchanged; loading prerequisites fixed. |
| **X5** | Runtime controller split: remove global visual tier demotion; separate safety; extract tracking ownership; certified same-look controls only. | X4; includes mechanical tracking extraction. | No ordinary effect removal; thermal/memory/emergency tests; preview/photo/video share pinned plan; no direct `activeTier` reads. |
| **X6** | Perception optimization: independent tracking policy tuning, freshness, delegate A/B, motion calibration; preserve 2-face/MediaPipe/80 ms. | X5 tracking policy. | Replay tests; result-age/lag improvement vs baseline; no jitter/multi-face/reacquisition regression; device A/B. |
| **X7** | Beauty: universal-first Natural Beauty/Sunflower, face/neck consistency experiment, certified scaling; optional ML only after baseline. | X3 + X4 + X5. | Required effects active across devices; visual parity fixtures; no tier hiding; device gates. |
| **X8** | Verification: controlled device comparison, scorecards, visual/performance/capture/thermal gates, no masked failures. | X4–X7; start fixture/baseline work in X2. | All gates PASS/FAIL/NOT RUN/BLOCKED honestly; no release until required gates pass. |
| **X9** | SDK readiness: versioned API/lifecycle, package delivery/trust/catalog contract, offline/rollback, feature-route; no bridges/portal. | X3 + X4; can run parallel with X5–X8. | Contract tests; package backward compatibility; signature/cache/rollback tests; lifecycle/feature-route documented. |

**Sequencing revision vs XACA v1.1:** X5 explicitly includes extracting tracker cadence/analysis ownership from the governor; X6 then owns algorithmic/device tuning. This avoids X5 removing the shared ladder while tracking still depends on it. X8 fixture/baseline work should start during X2/X4, even though the full verification phase runs after X7.

### 7.2 Exact affected files per workstream

Paths are relative to `xelvic/`. “New” files are proposed names, not existing files.

**X2 — Device intelligence (implemented; see `docs/xaca_x2_delivery_record.md`)**

- Existing touched: `app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt` (GL-context hook and read-only transient-evidence accessor only).
- Reused unchanged: `app/src/main/java/com/example/engine/governor/DeviceProfile.kt`; `PerformanceGovernor.kt`; `ThermalMonitor.kt`; `app/src/main/java/com/example/engine/debug/Phase0Telemetry.kt`; `BottleneckAttributor.kt`; `GpuFrameTimer.kt`; `ProcessMemorySampler.kt`; `FramePacingMonitor.kt`; `TrackerTelemetry`; `UvRegistry.PINNED_MODEL_SHA256`/`TOPOLOGY_ID`.
- New: `app/src/main/java/com/example/engine/capability/CapabilityModels.kt`; `DeviceCapabilityStore.kt`; `DeviceCapabilityProbe.kt`; `DeviceIntelligence.kt`.
- Tests: `app/src/test/java/com/example/X2DeviceCapabilityFoundationUnitTest.kt`; focused regression `Category9LowEndWs1DeviceClassificationUnitTest.kt`; `Category9Phase2DeviceCapabilityUnitTest.kt`.

**X3 — Contract/schema**

- Existing: `app/src/main/java/com/example/engine/pkg/Compiler.kt`; `PackageValidator.kt`; `LegacyAdapters.kt`; `PackageBudgets.kt`; `CapabilityRegistry.kt`; `app/src/main/java/com/example/engine/scene/CompiledEffect.kt`; `CompiledBudgets.kt`; `tools/validate_package.py`; `tools/package_hygiene.py`; `tools/build_reference_packages.py`; `docs/beauty_package_authoring_contract.md`; bundled `app/src/main/assets/filters/*/manifest.json` (opt-in new contract packages only; no mass rewrite in X3).
- New (proposed): `engine/pkg/VisualContract.kt`; `ExecutionVariant.kt`; `CertificationRecord.kt`; `ContractValidator.kt`; `tools/xaca_contract_check.py`; fixtures under `app/src/test/resources/xaca/`.
- Tests: `PackagePipelineStep3UnitTest.kt`; `Category9Phase2BudgetContractUnitTest.kt`; `Category10W4FacialTransferContractUnitTest.kt`; new schema/variant/legacy-adapter tests; Python tool tests.

**X4 — Resolver + selective loading**

- Existing: `app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt`; `QualityPlan.kt`; `TierPolicy.kt`; `app/src/main/java/com/example/engine/pkg/PackagePreloader.kt`; `PackageInstaller.kt`; `Compiler.kt`; `CapabilityRegistry.kt`; `app/src/main/java/com/example/repository/FilterRepository.kt`; `app/src/main/java/com/example/engine/render/TextureCache.kt`; `RenderGraph.kt`; `CompositionSurface.kt`; `PostRenderer.kt`; `RecolorPass.kt`; `PassGraph.kt`; `app/src/main/java/com/example/engine/scene/SceneEvaluator.kt`; `CompiledEffect.kt`; `app/src/main/java/com/example/engine/photo/StillPipeline.kt`; `OffscreenRenderer.kt`; `app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt`; `app/src/main/java/com/example/ui/CameraScreen.kt`.
- New (proposed): `engine/capability/ExecutionPlan.kt`; `ExecutionPlanResolver.kt`; `PlanCertification.kt`; `SelectivePreloadPlan.kt`.
- Tests: `GovernorPreloadStep6UnitTest.kt`; `Category9Phase2RuntimeArbitrationUnitTest.kt`; `Category9LowEndWs7SwitchWarmupUnitTest.kt`; `LifecyclePauseResumeUnitTest.kt`; new resolver/selective-preload/rollback/atomic-install tests.
- **X4 prerequisite — installer/loader security and rollback findings (recorded here, not X2):** `PackageInstaller.kt:70` uses a separator-unaware `startsWith` Zip-Slip check; `:164-165` uses manifest `id` as the final directory name without sanitization; `:163-176` deletes the old directory before rename and does not roll back a final-compile failure; `:209` requires `assets[].path` while valid manifests also use `uri`. `PackagePreloader.kt:291-325` skips `type:"texture"` assets and records success if paused mid-decode; `FilterRepository.kt:142-147` eagerly `putPreloaded`s every bundled package; `PackagePreloader.kt:514-557` returns `Activated` without GPU-readiness gating. These are X4 work, not X2 changes.

**X5 — Runtime controller split**

- Existing: `PerformanceGovernor.kt`; `ThermalMonitor.kt`; `QualityPlan.kt`; `TierPolicy.kt`; `app/src/main/java/com/example/engine/render/RenderGraph.kt`; `CompositionSurface.kt`; `PostRenderer.kt`; `PassGraph.kt`; `OccluderPass.kt`; `MsaaPolicy.kt`; `TaaPolicy.kt`; `OitPolicy.kt`; `XelvicGlSurfaceView.kt`; `app/src/main/java/com/example/engine/debug/DebugOverlay.kt`; `app/src/main/java/com/example/engine/photo/StillPipeline.kt`; `OffscreenRenderer.kt`; `app/src/main/java/com/example/engine/capture/VideoRecorderPipeline.kt`.
- New (proposed): `engine/runtime/RuntimeControlPolicy.kt`; `SafetyController.kt`; `ExecutionPlanState.kt`.
- Tests: `GovernorAndLightingE1UnitTest.kt`; `GovernorPhase1ClosureUnitTest.kt`; `GovernorWarmupAndFloorUnitTest.kt`; `Category9Phase3ThermalPolicyUnitTest.kt`; `Category9Phase4PostScaleUnitTest.kt`; `Category9LowEndWs2GovernorArbitrationUnitTest.kt`; new no-effect-removal/plan-parity tests.

**X6 — Perception optimization**

- Existing: `app/src/main/java/com/example/engine/governor/PerformanceGovernor.kt` (remove tracking ownership); `app/src/main/java/com/example/engine/capture/CameraSession.kt`; `CameraInputSurface.kt`; `AnalysisFrame.kt`; `app/src/main/java/com/example/engine/perception/MediaPipeFaceGeometryProvider.kt`; `MultiFaceSupport.kt`; `FaceGeometryProvider.kt`; `FaceLandmarkContract.kt`; `app/src/main/java/com/example/engine/signal/SignalPipeline.kt`; `MultiFaceSignalChain.kt`; `LatencyCompensator.kt`; `OneEuroFilter.kt`; `ControlPointFilterProfiles.kt`; `PoseFilter.kt`; `app/src/main/java/com/example/engine/flow/DenseFlowPipeline.kt`; `DenseOpticalFlow.kt`; `app/src/main/java/com/example/engine/debug/Phase0Telemetry.kt`; `BottleneckAttributor.kt`; `LatencyProbe.kt`; `app/src/main/java/com/example/camera/CameraController.kt`.
- New (proposed): `engine/perception/TrackingPolicy.kt`; `TrackingBudgetController.kt`.
- Tests: `SignalStep2UnitTest.kt`; `AdaptiveHorizonF8UnitTest.kt`; `PerceptionPipelineRobustnessUnitTest.kt`; `Category10W1StillProviderContractUnitTest.kt`; `Category9LowEndWs3InstrumentationUnitTest.kt`; new tracking policy/freshness/multi-face tests.

**X7 — Beauty**

- Existing: `app/src/main/java/com/example/engine/render/PostRenderer.kt`; `RegionMaskPass.kt`; `RecolorPass.kt`; `RenderGraph.kt`; `BeautyCoverageGate.kt`; `BeautyOcclusionGate.kt`; `app/src/main/java/com/example/engine/pkg/FaceRegions.kt`; `PackageValidator.kt`; `app/src/main/java/com/example/engine/governor/FacialTransferPolicy.kt`; `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt`; `StillPipeline.kt`; `app/src/main/assets/filters/ref_natural_beauty/manifest.json`; `pink_plumeria_beauty_realistic/manifest.json`; `no_makeup_beauty/manifest.json`; `sunflower_forehead/manifest.json`; `docs/beauty_package_authoring_contract.md`.
- New (proposed): `engine/render/SkinRegionMask.kt` (or extend `RegionMaskPass`/`FaceRegions`); beauty parity fixtures under `app/src/test/resources/xaca/beauty/`.
- Tests: `Category9Phase4BeautyCoverageUnitTest.kt`; `Category9Phase4BeautyOcclusionUnitTest.kt`; `Category9Phase4FaceMaskGuidanceUnitTest.kt`; `ChunkPrimitives2Cf1BeautyUnitTest.kt`; `Category10W4*`; new beauty/neck parity tests.

**X8 — Verification**

- Existing: `app/src/main/java/com/example/engine/debug/Category9GoldenGates.kt`; `Phase0Telemetry.kt`; `BottleneckAttributor.kt`; `FramePacingMonitor.kt`; `GpuFrameTimer.kt`; `ProcessMemorySampler.kt`; `ActivationTimer.kt`; `ReplayHarness.kt`; `app/src/main/java/com/example/engine/render/DeviceGoldenGates.kt`; `tools/category9_scorecard.py`; `capture_device_evidence.py`; `analyze_soak.py`; `run_phase5_matrix.py`; `tools/category9_gate_ids.json`; `docs/category8_device_golden_gates.md`; `docs/category10_w4_device_gates.md`.
- New (proposed): `tools/xaca_parity_scorecard.py`; `tools/xaca_gate_ids.json`; `docs/xaca_verification_matrix.md`; `app/src/test/resources/xaca/visual_fixtures/`.
- Tests: `Category8DeviceGoldenGateUnitTest.kt`; `Category9DeviceGoldenGateUnitTest.kt`; `Category9Phase2VerificationUnitTest.kt`; new XACA gate registry/scorecard tests.

**X9 — SDK readiness**

- Existing: `app/src/main/java/com/example/repository/FilterRepository.kt`; `app/src/main/java/com/example/engine/pkg/PackageInstaller.kt`; `PackagePreloader.kt`; `PackageValidator.kt`; `Compiler.kt`; `LegacyAdapters.kt`; `CapabilityRegistry.kt`; `app/src/main/java/com/example/MainActivity.kt`; `app/src/main/java/com/example/ui/CameraScreen.kt`; `app/src/main/java/com/example/camera/CameraController.kt`; `app/build.gradle.kts`; `tools/validate_package.py`; `tools/build_reference_packages.py`; `tools/package_hygiene.py`.
- New (proposed): `engine/sdk/XelvicEngine.kt`; `FilterSession.kt`; `FilterCatalog.kt`; `PackageDelivery.kt`; `PackageSignatureVerifier.kt`; `docs/xaca_sdk_contract.md`.
- Tests: `LifecyclePauseResumeUnitTest.kt`; `PackagePipelineStep3UnitTest.kt`; new catalog/signature/offline/rollback/lifecycle tests.

---

## 8. Risks, safeguards, and measurable acceptance criteria

### 8.1 Risk register

| Risk | Impact | Safeguard | Acceptance evidence |
|---|---|---|---|
| Legacy tier overrides conflict with same-look contract. | Old packages either lose performance controls or keep visual demotion. | Explicit legacy mode; activation-time profile only; package-by-package migration; never claim legacy package is XACA-compliant. | Legacy packages compile/render same baseline; new contract opt-in; compatibility tests. |
| Pinning required effects overloads low-end devices. | Frame drops/thermal pressure if effects cannot be shed. | Universal-first authoring; certified same-look controls; safety suspend with explicit reason; device calibration; no silent removal. | Low-end floor metrics and visual contract gate; emergency suspend test; no ordinary effect disappearance. |
| Mixed plan consumers cause preview/photo/video divergence. | User sees different look in capture/video. | One pinned plan + per-frame runtime state; remove direct `activeTier` reads; parity tests; capture-time plan snapshot. | Preview/photo/video parity fixtures; no direct `tierOverrides[activeTier]` outside plan/legacy adapter. |
| Tracking regression from decoupling. | Jitter/lag/multi-face loss. | Preserve MediaPipe, 2-face, 80 ms horizon, 15–30 Hz contract; measure before tuning; replay + device A/B. | Result age/lag improvement vs baseline; no jitter/multi-face/reacquisition regression. |
| Package backward compatibility break. | Existing corpus fails validation/load. | Versioned schema; legacy adapters; strict top-level + new nested validation; Python parity; preserve warnings/errors. | All bundled packages compile; legacy fixtures; validator parity; no silent field loss. |
| Remote/package trust failure. | Unsigned/tampered or path-traversal package executes/overwrites. | Mandatory signature/hashes; sanitize ids/paths; atomic install/rollback; no arbitrary code; offline cache. | Security tests for traversal/signature/tamper/rollback. |
| Capability overfitting/bias. | Wrong device class, quality divergence. | Capability vector with provenance/confidence; unknown-safe universal; no scalar gate; invalidation keys. | Unknown profile -> universal; cache invalidation tests; selection explainability. |
| Runtime-control scope creep. | Unproven AA/OIT/texture/occluder changes alter look. | Control allow-list with certification; safety-only classification; no general pass fusion/ROI until measured. | Each control has visual parity evidence or is safety-only. |
| Beauty/neck ML scope creep. | Licence/cost/privacy/parity risk. | Landmark-only baseline first; optional on-device model only after review; no cloud/raw data. | Beauty fixtures across skin tones/lighting; fallback works; licence/cost recorded. |
| Instrumentation overhead / unscoreable evidence. | False confidence; LAT/memory regressions. | Reuse existing telemetry with sampling limits; plan IDs; fix scoreability; honest statuses. | C9-INSTR-OVERHEAD gate; scoreable bundles; PASS/FAIL/NOT RUN/BLOCKED recorded. |
| Existing BUG-09 failures mask regressions. | Full suite red; real regressions hidden. | Triage 4 failures; separate baseline decision; do not mask; full suite gate. | Explicit BUG-09 resolution; full suite result with exact commit/count. |
| Lifecycle/GL ownership regression. | Crashes/leaks/context-loss artifacts. | Preserve generation/owner/deletion guards; pause/resume tests; no GL-thread violations. | Lifecycle/context-loss tests; device retest checklist. |

### 8.2 Non-negotiable constraints mapping

| Constraint | Safeguard in migration |
|---|---|
| Preserve multi-face and implemented capabilities. | Keep `MAX_SUPPORTED_FACES = 2`, MediaPipe, shared-effect instancing, RenderGraph/GLB/animation/transfer; regression tests for 2-face. |
| No ordinary performance-driven removal of required effects. | Required effects are contract invariants; ordinary runtime controls cannot hide/disable/param-reduce them; safety suspension is explicit and reported. |
| Avoid visibly different quality products across devices. | Universal-first; variants only certified same-look; no authored tier B/C product differences; parity fixtures; no scalar gate. |
| Preserve thermal safety, memory protection, lifecycle ownership. | Keep latches/suspend/trim/ownership; separate safety controller; never trade safety for appearance. |
| Preview/photo/video parity and package backward compatibility. | Pinned plan + capture-time snapshot; route all consumers through plan; legacy adapters; compile existing corpus unchanged. |
| No unnecessary MediaPipe replacement/new ML. | Keep MediaPipe/2-face/80 ms; ML beauty optional only after baseline and review. |
| Reuse Category 9 telemetry/benchmarking. | Extend `Phase0Telemetry`/`BottleneckAttributor`/gate registries/scorecards; add plan IDs/fixtures, not a new stack. |
| Do not reimplement completed Category 1–10 work. | Preserve Category 8 R0–R7, Category 9 telemetry/safety, Category 10 W1/W2/W4; only replace selection/runtime-control semantics. |

### 8.3 Measurable acceptance criteria

**Headless / CI gates**

- **Plan determinism:** same capability snapshot + package/version + engine/model/OS keys → identical `planId` and variant; no per-frame plan churn when no control changes; unknown capability → universal plan.
- **No ordinary removal:** for every migrated package, required semantic effects remain active under ordinary runtime control; `hideNodes`/`disabledPasses`/`disabledBehaviors`/`paramOverrides` are not applied by ordinary runtime policy.
- **Single plan consumption:** no render/photo/video consumer reads `effect.tierOverrides[effect.activeTier]` directly except the plan builder/legacy adapter; preview, still, and offscreen use the same pinned plan ID (still uses capture-time snapshot).
- **Legacy compatibility:** all bundled packages compile and render same baseline in legacy mode; `xfilter/3` and legacy schema fixtures pass; validator/Python parity for new fields; warnings/errors preserved.
- **Tracking contract:** 2-face tests pass; MediaPipe provider config remains 2 faces; 80 ms horizon ceiling; replay jitter/fast-motion/lifecycle tests pass.
- **Safety:** thermal HEAVY/FLOOR/SUSPEND tests; memory pressure trim; emergency suspend sets/clears; no Tier C effect removal on FLOOR; generation/context-loss tests.
- **Package loading:** texture-type assets staged; selective variant assets only; activation requires GPU readiness; failed activation preserves previous plan; installer traversal/signature/atomicity tests.
- **Telemetry:** every report carries plan ID/contract/variant; unknown/unavailable never reported as zero; scorecard emits PASS/FAIL/NOT RUN/BLOCKED.

**Device gates (X8; not run in X1)**

- **Visual contract:** all required effects active in ordinary compatible operation; assets/placement/makeup match approved reference across devices; no objectionable softening/halos/mask-boundary artefacts; face/neck consistency reviewed; thresholds calibrated on device.
- **Sustainable presentation:** stable 30 FPS target at supported low-end floor (higher with headroom); actual presents/p95/p99, missed frames, 10-minute soak; no claim from FPS HUD alone.
- **Tracking:** demonstrably lower result age/perceived lag vs baseline; no regression in stationary jitter, multi-face isolation, reacquisition; no stale pose substitution.
- **Capture parity:** preview/photo/video agree on intent, mirror, crop, attachment, colour; still uses fresh authoritative inference; W1/W4 parity gates pass.
- **Resource/safety:** no unbounded growth/leaks; resident RAM <=150 MB and engine RT bytes <=128 MB existing C9 contracts; thermal transitions attributable; hysteresis avoids visible oscillation; emergency handling valid.
- **Device matrix:** POCO + representative mid-range + flagship; Adreno/Mali/PowerVR; front/rear; 1/2 faces; beauty/Sunflower/eyewear/cat/tiger; same APK/lens/lighting/thermal start; baseline vs fixed-appearance control vs XACA; 10-minute soak.
- **Gate honesty:** `NOT RUN`/`BLOCKED`/`FAIL` recorded honestly; no device PASS from headless tests; existing 4 BUG-09 failures triaged; no masked failures.

---

## 9. Approved decisions and remaining implementation details

The eight binding decisions are recorded in §1.1 and are no longer open. In particular:

1. **Branch:** use the existing approved `XACA` branch. Do not create another branch or modify `main`.
2. **Legacy packages:** keep legacy behaviour through an explicit compatibility path; migrate reference packages incrementally; never treat legacy B/C visual differences as certified equivalents.
3. **Schema:** adopt `xfilter/4` for the new opt-in visual contract and variant schema, retaining backward compatibility. The illustrative `schemaVersion: 2` in `docs/xaca.pdf` is superseded by this decision.
4. **Required semantics:** required visual semantics are hard compatibility requirements; preserve authored conditional visibility, animations, triggers, face lifecycle behaviour and user-controlled parameters.
5. **Performance Index:** optional discovery hint only; never the sole execution-selection criterion.
6. **Runtime controls:** require visual certification; experimental variants may run only in explicit debug/testing mode before certification and cannot be declared production-compatible.
7. **Preserved contracts:** MediaPipe, enabled two-face tracking, existing prediction contracts, thermal safeguards and memory/lifecycle ownership remain intact.
8. **Capability/workload split:** stable hardware capabilities remain separate from transient workload, thermal state and per-lens performance measurements.
9. **Baseline:** capture a scoreable baseline before the first behavioural runtime migration; keep BUG-09 failures visible and separately tracked.

Remaining implementation details are deliberately owned by later phases: X3 contract/variant schema details; X4 resolver/certification and installer/loading prerequisites; X5 certified control allow-list; X6 tracking calibration; X7 face/neck beauty experiment and optional ML review; X8 device matrix/thresholds; X9 SDK/trust/catalog contract. They are not prerequisites for X2 and must not be smuggled into X2.

---

## Stop point

X1 ends here. X2 is tracked separately in `docs/xaca_x2_delivery_record.md`; no X3+ work, schema migration, package migration, rendering/tracking change, commit, or device test is included in X1 or X2.
