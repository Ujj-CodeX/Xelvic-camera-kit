# XACA X4.1 — Immutable ExecutionPlan and Generic Resolver Delivery

- **Date:** 2026-12-26
- **Branch:** `XACA` (approved published branch; no new branch, `main` untouched)
- **Baseline:** `15e089a` (`low device implmeentation standby`) plus the delivered X2/X3 working-tree changes
- **Scope:** X4.1 only — immutable `ExecutionPlan` model and pure, deterministic `ExecutionPlanResolver` using the X2 capability snapshot and the X3 `xfilter/4` visual contract.
- **Not in X4.1:** wiring into rendering/preload/activation, asset loading, installer changes, governor/runtime policy changes, tracking changes, filter migration, selective preload/readiness/rollback, device tests. No X4.2+ work was started.

## 1. Files delivered

### New production files

- `app/src/main/java/com/example/engine/capability/ExecutionPlan.kt`
  - `PlanIdentity(planId, contractHash)` — deterministic identity derived only from stable inputs.
  - `ExecutionPlan` — immutable plan carrying identity, `activationGeneration`, package id/version, variant id/status/production-compatibility, selected assets, required effect ids, preserved semantics, effective execution map, declared budgets, and compatibility keys. Collections are exposed as unmodifiable.
  - `VariantResourceEvidence` — optional per-variant measured/estimated resource evidence using X2 `CapabilityReading` provenance (frame time, activation time, package bytes, texture dim, triangles, skinned triangles, draw calls, targets, render-target bytes, nodes, behaviors).
  - `PlanExecutionMode { PRODUCTION, DEBUG_TESTING }`, `ExecutionPlanResolverOptions(mode, requiredVariantImprovementRatio)`.
  - `PlanUnsupportedReason { LEGACY_PACKAGE_NO_VISUAL_CONTRACT, INVALID_VISUAL_CONTRACT, MISSING_DECLARED_BUDGETS, REQUIRED_CAPABILITY_UNSATISFIED, NO_COMPATIBLE_VARIANT }`.
  - `PlanCandidateEvaluation` — explainable per-variant evaluation (mode eligibility, capabilities, budgets, contract preservation, known cost, rejection reasons).
  - `PlanResolution.Selected(plan, selectionReason, candidates)` / `PlanResolution.Unsupported(reason, explanation, candidates)`.

- `app/src/main/java/com/example/engine/capability/ExecutionPlanResolver.kt`
  - Pure JVM resolver object; no Android imports, no hardware calls, no filter- or device-model-specific branches.
  - `resolve(packageId, packageVersion, contract?, budgets, snapshot, resourceEvidence, options)`.
  - `contractHash(contract)` — deterministic SHA-256 over canonical contract content.

### Tests

- `app/src/test/java/com/example/X4ExecutionPlanResolverUnitTest.kt` (12 tests, plain JUnit, no Robolectric/Android hardware):
  - legacy `contract = null` returns explicit `LEGACY_PACKAGE_NO_VISUAL_CONTRACT`;
  - universal-first selection and all carried plan fields;
  - certified variants only selected when known cost beats the universal baseline (with optional headroom ratio); equal/higher/unknown costs keep universal;
  - effective execution merges universal base with variant overrides; required effects and preserved semantics carried; broken/blank overrides and non-preserved contracts fail closed;
  - variant and top-level capability requirements enforced; all operators/types covered; unknown readings fail closed and never satisfy requirements;
  - declared budgets required and enforced on available evidence (render-target bytes, frame p95, draw calls); unknown readings are neither zero nor a violation;
  - unknown cost ranked after known cost when universal is not viable (never zero); deterministic variant-id tie-break;
  - experimental variants only eligible in explicit `DEBUG_TESTING` mode; certified-without-approved-evidence never eligible;
  - explicit `NO_COMPATIBLE_VARIANT` unsupported result with diagnostics;
  - deterministic plan identity across repeated resolution; `withActivationGeneration` changes activation generation without changing `planId`/identity; snapshot wall-clock timestamp excluded; package version/contract changes alter identity.

### Modified production files

None. Existing legacy compile/validation/runtime paths, asset loading, installer, governor and tracking code were not modified.

## 2. Resolver behaviour

1. **Legacy preservation:** a null visual contract resolves to `LEGACY_PACKAGE_NO_VISUAL_CONTRACT`; the caller keeps the existing legacy path.
2. **Contract preservation:** contract must preserve all semantics (`conditionalVisibility`, `animations`, `triggers`, `faceLifecycle`, `userParameters`, `multiFace`), have non-empty unique required effects, and contain a `universal` variant covering every required effect. Effective execution is universal base plus selected-variant overrides; a blank override cannot erase a required effect.
3. **Declared budgets:** xfilter/4 packages must have `CompiledBudgets.isDeclared`; otherwise `MISSING_DECLARED_BUDGETS`. Each declared budget key is checked against available variant resource evidence; unavailable readings are unknown and are neither assumed zero nor treated as a violation.
4. **Capability enforcement:** top-level requirements must be verifiably satisfied against the X2 snapshot (`gpu.*`, `compute.*`, `memory.*`, `camera.*`, `thermal.*`); failure/unknown returns `REQUIRED_CAPABILITY_UNSATISFIED`. Per-variant requirements filter candidates; unknown readings fail closed (no satisfaction, including for `!=`).
5. **Variant eligibility:** `PRODUCTION` allows only certified variants with approved evidence (`productionCompatible && evidenceApproved`); `DEBUG_TESTING` additionally allows experimental variants. Certified-but-unapproved variants are never eligible.
6. **Universal-first selection:** universal is the baseline. A non-universal variant wins only if viable and its known frame-cost p95 beats the universal baseline's known cost after the optional headroom ratio (`variant < universal * (1 - ratio)`). Unknown cost is never treated as zero; an unknown universal baseline keeps universal.
7. **Fallback:** if universal is not viable, viable candidates rank by known frame cost ascending (unknown last, never zero), then by stable variant id. No viable candidate returns `NO_COMPATIBLE_VARIANT` with per-variant rejection reasons.
8. **Plan identity vs activation generation:** `planId` is SHA-256 over canonical package/version, contract hash, selected variant/status/assets, effective execution, required effects, preserve flags, declared budgets, compatibility keys and stable snapshot facts (availability + value). Wall-clock timestamps, provenance timestamps/sources and `activationGeneration` are excluded. `activationGeneration` starts at `0` during resolution and is bound later via `withActivationGeneration(...)` without changing `planId`.
9. **Testability:** resolver inputs are pure Kotlin data classes (X2 snapshot/readings, X3 contract model, `CompiledBudgets`), so resolution runs on a plain JVM.

## 3. Verification

| Check | Command / scope | Result |
|---|---|---|
| Focused resolver + X2/X3 regression tests | `:app:testDebugUnitTest --offline --tests com.example.X4ExecutionPlanResolverUnitTest --tests com.example.X3XFilter4ContractUnitTest --tests com.example.X2DeviceCapabilityFoundationUnitTest --tests com.example.PackagePipelineStep3UnitTest` | **39/39 passed, 0 failures** (X4 resolver 12, X3 contract 9, X2 capability 8, PackagePipelineStep3 10) |
| Debug build | `:app:assembleDebug --offline` | **BUILD SUCCESSFUL** (26s, 36 up-to-date); `app/build/outputs/apk/debug/app-debug.apk` produced (148,393,443 bytes) |

The first resolver run exposed two failures in the new tests (ordering-operator comparison direction was inverted); fixed in `ExecutionPlanResolver.satisfies` and the final focused run above is green. No full-suite run and no device test were performed; the four documented pre-existing BUG-09 failures were not touched.

## 4. Notes and follow-up

- Resolver is not wired into any runtime path; existing behavior is unchanged. X4.2+ owns plan-aware staging, readiness-gated atomic activation, rollback, and binding an `activationGeneration` to an activated plan.
- `VariantResourceEvidence` is optional injected measurement/estimate input; when absent, ranking follows universal-first with unknown cost (never zero). Future telemetry/catalog integration can supply it without changing resolver semantics.
- No bundled package uses `xfilter/4`; migration remains later work.
- Working tree changes are uncommitted on `XACA` (including X2/X3 files from prior deliveries).

---

# X4.2 — ExecutionPlan-Driven Selective Asset Loading and Installer Safeguards

- **Date:** 2026-12-26
- **Branch:** `XACA` (no new branch, `main` untouched)
- **Scope:** X4.2 only — deterministic plan-driven asset selection/staging, and the documented installer/loader prerequisites. No runtime activation wiring, governor replacement, tracking changes, filter migration, or X4.3 work.

## 1. Files delivered

### New production file

- `app/src/main/java/com/example/engine/capability/SelectivePreloadPlan.kt`
  - `SelectivePreloadPlan(packageId, variantId, planId, assetIds, legacyFullLoad)` — immutable, sorted asset-id selection.
  - `SelectivePreloadResult.Ready` / `Invalid`.
  - `SelectivePreloadPlanner.legacyFullLoad(effect)` — existing behaviour: every declared asset.
  - `SelectivePreloadPlanner.forExecutionPlan(plan, effect)` — validates package/variant/required-effect/execution consistency, then computes the asset closure:
    - `plan.selectedAssets` (selected variant assets);
    - every required effect's explicit assets, nodes, passes and materials;
    - shared/transitive dependencies: all material texture axes (`map`, `mask`, `normalMap`, `metallicRoughnessMap`, `occlusionMap`, `emissiveMap`), pass `assetId`, texture-mask expressions (`TextureMask` including composite masks) referenced by active nodes/passes, node sprite/model/post/external-mesh assets, and authored `renderGraph` camera/target clear-colour/mask textures.
    - Assets belonging only to unselected variants or unused declarations are excluded; unknown references or undeclared asset ids fail closed (`Invalid`).

### Modified production files

- `app/src/main/java/com/example/engine/pkg/PackagePreloader.kt`
  - `preloadSync(..., executionPlan: ExecutionPlan? = null)` and convenience `preloadSyncForPlan(...)`.
  - With a plan: stages only `SelectivePreloadPlanner` asset ids (compile still retains the full authored asset table; only decode/GPU-task staging is selective).
  - Without a plan (legacy/xfilter/3): stages every declared asset exactly as before.
  - `type: "texture"` assets (and `"glb"` alias for model) are now decoded/staged and uploaded like `image`/`mask`/`lut` instead of being skipped.
  - Paused decode now returns `PreloadResult.Failure`, discards that package's pending GPU tasks, and never records `DECODED` or caches the effect; previously a pause mid-loop still returned success.
- `app/src/main/java/com/example/engine/pkg/PackageInstaller.kt`
  - Zip-Slip containment uses canonical `Path.startsWith` component checks (`isEntryWithinRoot`), rejecting sibling-prefix paths such as `../<root>_evil/file` and blank/`.` entries.
  - Package/manifest ids used as directory names pass `safeDirectoryName` (ASCII safe-name allow-list, no separators/`..`/NUL; temp dir uses a safe base plus `System.nanoTime`).
  - Commit is transactional with rollback: the previous directory is renamed to a backup (not deleted first); a failed commit restores it; a failure in the final re-compile deletes the new directory and restores the backup; the backup is removed only after success.
  - `revalidatePersistedPackage` accepts `assets[].uri` as well as `path` (and rejects entries with neither).

### Tests

- `app/src/test/java/com/example/X4SelectivePreloadAndInstallerSafeguardsUnitTest.kt` (8 tests, Robolectric, no Android hardware):
  - component-aware Zip-Slip containment (normal, `../`, sibling-prefix, blank, `.`) and archive traversal rejection;
  - manifest id sanitization (`../escape`, separators, `..`, blank) and invalid-id install rejection;
  - failed replacement preserves the previous package; successful replacement updates it and leaves no `_tmp_`/`_backup_` directories;
  - revalidation accepts `uri` asset paths;
  - `type: "texture"` assets produce a GPU upload task and complete GPU build;
  - paused preload fails with no preloaded effect, no `DECODED` stage and no pending tasks;
  - selective planner closure for universal and alternative variants: excludes unselected-variant/unused assets, deduplicates shared assets, includes material normal-map dependency; legacy preload stages all 5 assets while plan preload stages only 3 required assets; compiled effect retains the full asset table;
  - mismatched plan package and legacy package without visual contract fail closed.

### Unchanged

- `FilterRepository`, `PackageValidator`, `Compiler`, runtime render/activation, governor, tracking, multi-face contracts, `ExecutionPlan`/`ExecutionPlanResolver`, and all bundled `xfilter/3` manifests were not modified.

## 2. X4.2 verification

| Check | Command / scope | Result |
|---|---|---|
| Focused X4.2 + loader regression tests | `:app:testDebugUnitTest --offline --tests com.example.X4SelectivePreloadAndInstallerSafeguardsUnitTest --tests com.example.PackagePipelineStep3UnitTest --tests com.example.GovernorPreloadStep6UnitTest --tests com.example.Category9LowEndWs7SwitchWarmupUnitTest --tests com.example.LifecyclePauseResumeUnitTest` | **47/47 passed, 0 failures** (X4.2 8, PackagePipelineStep3 10, GovernorPreloadStep6 19, WS-7 warmup 3, LifecyclePauseResume 7) |
| Package validation (bundled corpus) | `python tools/package_hygiene.py app/src/main/assets/filters` | **25/25 packages valid, 22 warnings, 0 failures** (unchanged) |
| Debug build | `:app:assembleDebug --offline` | **BUILD SUCCESSFUL** (23s, 36 up-to-date); `app/build/outputs/apk/debug/app-debug.apk` produced (148,401,438 bytes) |

No full-suite run and no device test were performed; the four documented pre-existing BUG-09 failures were not touched.

## 3. Limitations and outstanding device gates

- **No runtime activation wiring:** `preloadSyncForPlan` is opt-in and no production caller passes an `ExecutionPlan` yet. `FilterRepository` still eagerly compiles/`putPreloaded`s bundled packages and `switchFilter` does not gate on GPU readiness; those activation-layer prerequisites remain deliberately deferred (no governor replacement or runtime activation).
- **Selective staging is decode/upload selection, not selective extraction:** package files remain on disk as authored; only CPU decode / GPU task staging is filtered. Selective install/extraction is not implemented.
- **Rollback path coverage:** pre-commit failure preservation and successful atomic replacement are tested; the post-commit final-compile failure branch is implemented but not exercised by a deterministic fault-injection test.
- **Paused-decode coverage:** the mid-decode pause branch and task cleanup are implemented; the focused test exercises pause-at-entry (no `DECODED`/preloaded effect). No deterministic mid-loop pause injection hook was added.
- **No bundled `xfilter/4` packages** and no filter migration; legacy `xfilter/3` loading is preserved and validated only on the JVM/Python corpus.
- **Outstanding device gates:** all XACA device gates remain unrun — controlled visual parity/contract review, scoreable device baseline, preview/photo/video parity, filter-switch latency/memory/thermal soak, multi-face tracking checks, and Category 8/9/10 device gates. No device PASS is claimed for X4.2.

---

# X4.3 — GPU Readiness, Generation-Safe Activation and Atomic Switching

- **Date:** 2026-12-28
- **Branch:** `XACA` (no new branch, `main` untouched)
- **Scope:** X4.3 only — ExecutionPlan-driven selective preloading wired into the activation readiness path, generation-scoped GPU readiness, stale-activation suppression, atomic activation with rollback, and pinned plan per activation. No X5 work, governor policy changes, tracking redesign, bundled-manifest changes or filter migration.

## 1. Files delivered

### New production file

- `app/src/main/java/com/example/engine/pkg/ExecutionPlanActivation.kt`
  - `PlanActivationState { AWAITING_GPU_UPLOAD, READY_FOR_ACTIVATION, ACTIVATED, FAILED, SUPERSEDED }`.
  - `PlanActivationTicket` — immutable snapshot of generation, package, pinned plan, required asset ids, state, prepared/ready context generations, remaining uploads and failure reason.
  - `PlanPreparationResult.Prepared` / `Failed`; `PlanActivationResult.Pending` / `Activated` / `RolledBack`; `ActivePlanActivation`.

### Modified production file

- `app/src/main/java/com/example/engine/pkg/PackagePreloader.kt`
  - `GpuPreloadTask.activationGeneration` (default `0` = legacy task; `>0` = plan activation task).
  - Shared `validateAndCompile` helper preserves legacy `preloadSync` validation/compile messages and behavior.
  - `preparePlanActivation(packageId, packageDir, executionPlan, textureCache, tierMaxTextureSize)`:
    - assigns a monotonically increasing **activation generation** (separate from deterministic `ExecutionPlan.planId`), marks previous pending generations `SUPERSEDED` and discards their pending tasks;
    - validates/compiles the package, resolves `SelectivePreloadPlanner.forExecutionPlan(...)`, stages/decodes only plan-required assets, queues GPU tasks tagged with the activation generation, and pins `plan.withActivationGeneration(generation)`;
    - does not cache `CompiledEffect` in the preloaded LRU and does not touch the active plan/filter until activation succeeds;
    - prepared context generation is captured from `TextureCache.resourceOwner`; plan GPU staging requires a `TextureCache`.
  - `stepGlUploads`:
    - activation tasks verify actual upload success (texture `getOrLoad` must return non-zero; model `preloadModelOnGlThread` must satisfy `renderGraph.isModelLoaded`); failure marks activation `FAILED`, records `GPU upload failed for asset ...`, discards remaining tasks for that generation, and leaves previous active plan untouched;
    - readiness becomes `READY_FOR_ACTIVATION` only when all tasks for that generation are drained, shaders are warmed, and the EGL context generation matches the prepared generation;
    - context generation changes during preparation/after readiness fail the pending activation closed;
    - activation tasks never update legacy package stage history/GPU generation; legacy tasks keep their existing path and completion rules.
  - `activatePreparedPlan(activationGeneration, currentActive, currentContextGeneration | textureCache)`:
    - returns `Pending` while uploads/shader warm-up are incomplete or context mismatch is not ready;
    - returns `RolledBack` with `preservedEffect = currentActive` for failed, superseded, stale or wrong-context generations;
    - activates only for the latest ready generation/current context, resets the effect, caches it, pins the immutable plan in `ActivePlanActivation`, and returns legacy-compatible `TrackerOutputFlags` with `cameraRestarted = false`, `trackerRestarted = false`;
    - repeated activation of an already activated generation is idempotent.
  - `getLatestActivationGeneration`, `getActivationTicket`, `getActivePlanActivation` diagnostics.
  - `onPause`/`shutdown` fail any pending plan activation explicitly (previous active plan remains pinned/reported).
  - Existing `preloadSync` (no plan), `preload`, neighbor prefetch, `switchFilter`, stage history and WS-7 warm-up behavior remain intact.

### Tests

- `app/src/test/java/com/example/X4PlanActivationSwitchingUnitTest.kt` (7 Robolectric tests, no Android hardware):
  - selective preparation stages only plan assets (`tex_main`, material `tex_normal`) and excludes unselected/unused assets; activation stays `Pending` until each upload drains and shaders are ready; success carries pinned plan/activation generation, tracker flags, no camera/tracker restart, full authored asset table retained;
  - rapid switching supersedes a ready-but-unactivated generation and an awaiting-upload generation; stale generations return `RolledBack` preserving the previous effect; latest generation activates;
  - preparation failure preserves the active plan and reports the failed package;
  - upload failure (staged eviction + missing file) fails activation, discards remaining tasks and preserves the previous active filter/plan;
  - EGL context loss after readiness and during uploads invalidates readiness and rolls back with prior filter preserved;
  - pause during plan activation fails pending activation without touching the active plan;
  - legacy xfilter/3 preload + synchronous `switchFilter` behavior is isolated and unchanged (no plan activation state created).

### Unchanged

- `FilterRepository`, `CameraScreen`, `XelvicGlSurfaceView`, `Compiler`, `PackageValidator`, `PackageInstaller`, `ExecutionPlan`/`ExecutionPlanResolver`, `SelectivePreloadPlan`, `RenderGraph`, governor and tracking code were not modified.
- No bundled manifest changed; no `xfilter/4` package is bundled.
- Multi-face tracking (`MAX_SUPPORTED_FACES = 2`), preview/photo/video pipelines and authored visual identity are untouched; plan activation returns the same tracker-output flags and existing effect object semantics.

## 2. X4.3 verification

| Check | Command / scope | Result |
|---|---|---|
| Focused X4.3 + loader regression tests | `:app:testDebugUnitTest --offline --tests com.example.X4PlanActivationSwitchingUnitTest --tests com.example.X4SelectivePreloadAndInstallerSafeguardsUnitTest --tests com.example.GovernorPreloadStep6UnitTest --tests com.example.Category9LowEndWs7SwitchWarmupUnitTest --tests com.example.LifecyclePauseResumeUnitTest --tests com.example.PackagePipelineStep3UnitTest` | **54/54 passed, 0 failures** (X4.3 7, X4.2 8, GovernorPreloadStep6 19, WS-7 3, LifecyclePauseResume 7, PackagePipelineStep3 10) |
| Package validation (bundled corpus) | `python tools/package_hygiene.py app/src/main/assets/filters` | **25/25 packages valid, 22 warnings, 0 failures** (unchanged) |
| Debug build | `:app:assembleDebug --offline` | **BUILD SUCCESSFUL** (43s, 35 up-to-date); `app/build/outputs/apk/debug/app-debug.apk` produced (148,148,768 bytes) |

No full-suite run and no device test were performed; the four documented pre-existing BUG-09 failures were not touched.

## 3. Deviations and limitations

- **Opt-in API, not yet called by UI:** `preparePlanActivation`/`activatePreparedPlan` are implemented in `PackagePreloader` and exercised by tests, but `FilterRepository`/`CameraScreen` still use the legacy `switchFilter` path. No bundled package is `xfilter/4`, and wiring UI selection to snapshot/resolver/activation remains a later integration step. Legacy xfilter/3 activation behavior is deliberately unchanged (including synchronous `switchFilter` without a readiness gate).
- **Legacy switching is not readiness-gated:** requirement 2 is enforced for the ExecutionPlan activation path; changing legacy `switchFilter` would break preserved xfilter/3 behavior and existing WS-7/warm-up contracts.
- **Context loss fails closed:** activation prepared/ready under an old EGL context is rejected and requires a fresh `preparePlanActivation`; automatic re-staging/rebuild of a pending plan across context loss is not implemented in X4.3.
- **Model upload failure path:** texture upload failure is deterministically tested; model readiness uses existing `RenderGraph.isModelLoaded` but a headless GLB upload-failure test was not added.
- **No runtime telemetry/activation epoch wiring:** plan activation does not alter `Phase0Telemetry` or governor warm-up generation; those integration points remain out of scope.
- **Awaiting formal hardware acceptance:** the device diagnostic baseline has been captured, but no device test was run for X4.3 and no device PASS is claimed.

## 4. Outstanding hardware gates

- Formal hardware acceptance for XACA remains pending: controlled visual parity/contract review, scoreable baseline capture/comparison, real-EGL GPU readiness and upload timing, context-loss recovery behavior, preview/photo/video parity, multi-face tracking, 10-minute thermal/memory soak, and filter-switch latency/memory checks.
- All Category 8/9/10 device gates remain as previously recorded; no new device gate was closed by X4.3.
