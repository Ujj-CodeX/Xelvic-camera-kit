# Xelvic Category 9 — Phase 6 Implementation Plan
## Optional / Authoring-Adjacent Features (Reconciled & Scope-Split)

- **Date:** 2026-12-21
- **Authoritative scope:** `category9_snap7_performance_audit.md` §9 **Phase 6** (§645–651), reconciled against the current tree and the Phase 0–5 delivery records.
- **Status:** **Planning only.** No source file, test, tool or CI file was modified or executed in producing this plan. No feature below is implemented or claimed.
- **Preserved contracts:** Phase 0 five decisions; Category 8 R0–R7 formats/MSAA/TAA/OIT/128 MB RT contract; D4 single-plan, D5 spring rebase, D6 planes, D7 warm-up; 15 Hz floor / 30 Hz ceiling; `xfilter/3` strict-field compatibility and `budgets` validation; Phase 3/4 safeguards and validator rules; Phase 5 `Category9GoldenGates`, scorecard vocabulary (`PASS/FAIL/NOT RUN/BLOCKED`) and device bundles; `DeviceGoldenGates` untouched.
- **Non-goal:** reopening deferred items already tracked in Phase 5 (S2-1 default floor 320, P98 Step 5, P4.6b occlusion query, named-target RT trim) or fixing any BUG-01–09.

---

## 0. Reconciliation: Phase 6 requirements vs the current tree

### 0.1 What Phase 6 actually requires

Audit §9 Phase 6 delivers, **only if in product scope**, each opt-in, contract-preserving and individually budgeted ("deferred, gated by its own budget line"):

1. Draco decode support.
2. Distance-based mesh LOD.
3. On-demand scene streaming.
4. Authoring-hygiene tooling.
5. Render/perf deterministic replay mode extending `ReplayHarness`.

### 0.2 Current state and gaps

| # | Requirement | Current state (evidence) | Gap |
|---|---|---|---|
| 1 | **Draco decode** | `GlbCensus.SUPPORTED_EXTENSIONS` is empty (`GlbCensus.kt:22`); `PackageValidator` rejects any `extensionsRequired` entry with a named reason before triangle counting (`PackageValidator.kt:2045`, `validateGlbStructure:1991`), pinned by `Category9Phase2BudgetEnforcementUnitTest.kt:356-375`. `GlbLoader` (`render/GlbLoader.kt`) has no Draco/KHR decoder; `app/build.gradle.kts` has no glTF or codec dependency. Validator deliberately rejects rather than mis-counts 0 triangles (Phase 2 F7/R12). | No decoder and no dependency available (offline build). Adding one also requires extension-aware triangle counting, validation, and a decode path in `GlbLoader`, plus device verification — all on a renderer whose Category 8 device verification is outstanding. |
| 2 | **Distance-based mesh LOD** | Tier-based LOD exists: `LegacyAdapters.kt:800-806,925` translates `lods[]` into per-tier model nodes with `show`/`hide`; `ModelRenderer.kt:580,727` (`isGlbNodeVisibleForTier`) draws only the current tier's LOD node. Only `furry_glasses_filter` has `lods` (3 GLBs: 6,408/4,528/3,272 tris; manifest `:54-109`); Phase 2 records all three assets are uploaded (`PackagePreloader` stages every model asset) and per-tier triangle counts are reported/warned. | No camera-distance or face-scale selection; no lazy upload of non-selected LODs. Existing tier LOD already covers the one multi-LOD package. |
| 3 | **On-demand scene streaming** | `PackagePreloader` already distributes GPU uploads across frames (`stepGlUploads`), LRU-caches preloaded effects, suspends/resumes and rebuilds GPU resources per context generation (`PackagePreloader.kt:20-26,88-190`). Content is local: `assets/filters/` totals 13 MB, largest package 4.8 MB; `FilterRepository` exposes only bundled loading and user `.xfilter` import (`installFromUri:178` → `PackageInstaller.installFromZip:36`); no remote catalog, download or CDN path exists. | No partial-scene fetching; none is needed for locally shipped packages at current sizes. |
| 4 | **Authoring-hygiene tooling** | Delivered: Phase 2 `budgets` + triangle/texture/size rules (`PackageBudgets.kt`, `PackageValidator`), P4.3 unused-output/zero-draw diagnostics (`PassUsageAnalysis.kt`, `tools/validate_package.py:131`), P4.4 precision lint, P4.5 ASTC authoring path, P4.7 face-mask size guidance (`tools/validate_package.py:344-432`), `docs/beauty_package_authoring_contract.md`, `tools/check_hardcoding.py`; CI validates 5 packages. | Remaining audit authoring items: **P28** animation length < 18 s (no validator; `GlbLoader.kt:619-652` already computes `maxDuration` while loading — data exists in GLB JSON); **P18** empty-space/unique-texture analysis; **P31** vertex-attribute format audit; **P33** consolidated submission-hygiene check over shipped packages; no check for unlisted/orphan files or source artefacts left in a package (counted in bytes only, `PackageBudgets.kt:227`); CI runs only 5 of 33 shipped packages. |
| 5 | **Render/perf deterministic replay** | `ReplayHarness.kt` (300 lines) is synthetic signal-only: `verifyJitter`, `verifyFastMotion`, `verifyLifecycle`, `runFullVerification`; pseudo-random noise, no recorded input format, no `SceneEvaluator`, no GL/frame/timing output. Only caller is `SignalStep2UnitTest.kt:376`. Device performance now has a separate harness: Phase 5 `tools/run_phase5_matrix.py` + `tools/category9_scorecard.py`. | No recorded `FaceGeometrySnapshot` replay; no scene-layer deterministic output; no render/perf replay mode. |

### 0.3 Product-scope basis

No separate product brief exists in the repo; scope is inferred from the tree and policy documents:

- The product is a local, on-device Android camera filter app/SDK: bundled `assets/filters/*` plus user-imported `.xfilter` archives; **no remote content delivery** (`FilterRepository`, `PackageInstaller`).
- Package contract is `xfilter/3` with an 8 MB payload default and declared budgets; the compiler/loader support only the documented feature set and fail closed on anything else.
- Current engineering risk is concentrated on device-unverified renderer and camera paths (Category 8, BUG-01–06/09, Phase 5 device gates), not on content scale.
- Authorship is in-repo/tool-assisted (`tools/validate_package.py`, authoring contract); package correctness is checkable headlessly with existing Python/JVM infrastructure.

---

## 1. Essential vs optional split

| Item | Verdict | Rationale | Promotion trigger (if deferred) |
|---|---|---|---|
| **P6.0 Authoring-hygiene tooling** (residual rules + consolidated check) | **Essential** — implement in Phase 6 | Directly serves the user-facing import / package contract; headless, zero render risk, mostly WARN-first; closes rules already promised in Phase 2/4 (P28, P18, P31, P33) on tooling the project already owns. | — |
| **P6.1 Deterministic replay — headless signal/scene half** (recorded snapshots → `SignalPipeline`/scene decisions, deterministic digest) | **Essential (QA)** — implement headless subset only | Only deterministic, camera-free way to reproduce signal/scene behaviour while device verification and several BUG fixes are pending; extends an existing debug object; no GL, no device, no render contract touched. | — |
| **O6.1 Draco decode** | **Optional — defer** | No shipped or imported package uses Draco; current fail-closed rejection is correct and tested; decoder needs a new dependency (offline build has none), decode-aware census/validation and device verification of renderer on a contract that is not device-verified. | Product/ASTC/authoring pipeline must deliver Draco GLB packages externally, or a third-party authoring tool requires Draco; then its own budget line + device gate. |
| **O6.2 Distance-based mesh LOD** | **Optional — defer** | One package has LODs and tier selection already picks the mesh; selfie face distance range is narrow; distance switching adds pop risk and GPU-upload changes without measured benefit. | Device measurement (Phase 5 bundle) shows multi-LOD upload/triangle cost is material, and a package with scenes where face distance varies needs it; then opt-in manifest field with device A/B gate. |
| **O6.3 On-demand scene streaming** | **Optional — defer** | All content is local and small (13 MB total; ≤ 4.8 MB/package); preloader already frame-spreads uploads and LRU-manages; streaming adds GL-thread/context-lifetime risk against Phase 3/4 safeguards with no product requirement. | Remote/CDN content delivery becomes a product requirement, or packages exceed the 8 MB payload default / channel budget with multiple scenes; then its own budget line and lifecycle tests. |
| **O6.4 Render/perf deterministic replay** | **Optional — defer** | Rendering requires GL/device; Phase 5 already owns scripted device runs and scorecards; no golden frame-time/image source exists, and Category 8 AA/OIT is device-unverified, so a render-replay "golden" would be an uncalibrated claim. | A render regression cannot be reproduced by Phase 5 bundles and an offscreen-GL deterministic mode is explicitly approved with a device gate. |

**Budget line rule:** the four optional items receive **no implementation budget** until their trigger is met; none is partially scaffolded in Phase 6. The essential items stay within headless tooling/debug + JVM/Python tests.

---

## 2. P6.0 — Authoring-hygiene tooling (essential)

**Scope:** validator/tooling only. Engine-side additions are install/validation-time inside `PackageBudgets`/`GlbCensus`; **no render, governor, preloader or runtime path changes**; `xfilter/3` field set unchanged (no new manifest keys required; all new rules are WARN-first on existing content, consistent with Phase 2/4 policy).

**Deliverables**

1. **P28 animation length:** GLB validator reads `animations[].samplers[].input` accessor `max` (already parsed by `GlbLoader.kt:619-652`); WARN when any clip exceeds **18 s** (`gpu_tips.txt` guidance). Mirror in `tools/validate_package.py` (Python parses GLB JSON chunk only).
2. **P31 vertex attribute format:** WARN when a primitive's POSITION/NORMAL/TANGENT/UV accessors use component types wider than the smallest sensible (`FLOAT` 32-bit where `SHORT`/`UNSIGNED_BYTE` normalised tuples are expected per glTF spec); report only, never reject.
3. **P18 empty-space / unique texture:** Python tooling decodes PNG/JPEG/WebP/ASTC (ASTC dimensions already parsed by Phase 4 P4.7; pixel analysis only for decodable formats) and WARNs when a texture is empty/duplicate (identical bytes or hash across assets) or its opaque bounding box leaves > 50 % empty space. Engine-side: duplicate asset hash detection only if already available; otherwise tool-only, documented as such — no new image decoder in the app.
4. **Orphan/source artefacts:** list regular files under the package root not referenced by `assets[]`/manifest paths (source scripts, `README`, validation artefacts) and warn with their byte contribution to `maxPackageBytes`; preserves the directory-total rule.
5. **P33 consolidated hygiene check:** `tools/package_hygiene.py` (or a `--hygiene` mode of `validate_package.py`) that runs the full validator set (budgets, pass usage, face-mask, precision/ASTC, new rules) over every directory under `app/src/main/assets/filters/` and exits non-zero only on errors, printing a per-package WARN summary. CI runs it over **all** shipped packages; no device, no adb.
6. **Parity tests:** JVM `PackageBudgets`/`GlbCensus` tests for rules 1–2 (and 4 if engine-side); Python `test_*` fixtures for rules 1–5; a shared fixture list proving engine and tool emit the same rule IDs/messages for shared checks.

**Acceptance**
- A GLB with an 18+ s clip yields a named `budget.animationLength` WARN in both engine and tool; a wide-accessor GLB yields `budget.vertexFormat` WARN; a duplicate or >50 %-empty texture yields `budget.textureEmpty`/`budget.textureDuplicate` WARN in the tool; a package with a stray file lists it; no shipped package changes from valid to invalid (WARN-only).
- CI hygiene step passes on the current 33-package corpus (or records the exact new warnings without failing); existing validator tests remain green; `check_hardcoding.py` passes.
- No runtime apk behaviour change and no schema key added.

**Must not claim:** that WARN rules reject bad content; that tool-only pixel checks are enforced at install; that the reference's exact texture-size targets are now pass/fail gates.

---

## 3. P6.1 — Deterministic replay, headless half (essential QA subset)

**Scope:** `engine/debug/ReplayHarness.kt` and a versioned replay input format plus JVM tests. No `GLSurfaceView`, `CompositionSurface`, `RenderGraph`, renderer, or timing/perf measurement. Perf replay (O6.4) is explicitly out.

**Deliverables**

1. **Versioned replay script format** (JSON, e.g. `docs`-less runtime fixture under `app/src/test/resources` or `assets` debug-only): ordered frames with `timestampNs`, `imageWidth/Height`, `rotationDegrees`, `isFrontCamera`, `isTracking`, `landmarks` (478×3), `rawPoseMatrix` (16), `blendshapes`, `imageToViewTransform`, optional `modelSha256`, and declared `dtNs` cadence. Header records `formatVersion`, generator, and whether frames are recorded or synthetic. Hand-authored fixtures are labelled synthetic.
2. **`ReplayHarness` API addition** (additive; existing `verifyJitter`/`verifyFastMotion`/`verifyLifecycle`/`runFullVerification` unchanged): `replayScript(script) → ReplayReport` feeding `SignalPipeline.processSnapshot` (and `getPredictedState` at the fixed render offset) and, where the scene evaluator is pure/JVM-callable, recording per-frame scene decisions; emits a deterministic SHA-256 digest over per-frame numeric outputs (quantised, fixed precision) plus summary metrics.
3. **Determinism contract:** same script → byte-identical digest across repeated runs and JVM iterations; no wall clock, no `Random` without fixed seed, no thread timing; floating-point operations in the same order; a script encodes timestamps, never real-time waits.
4. **Fixture corpus:** one small recorded-style sequence per existing behaviour — steady jitter, fast motion (yaw/pitch sweep), face lost/reacquire lifecycle, and a still-photo trigger case if the evaluator path is pure — with expected evidence values (not device-timing thresholds).

**Acceptance**
- Two consecutive runs of every fixture produce identical digests; digest changes when one landmark pose sample is perturbed (negative control).
- `ReplayHarness` tests run with zero device, zero GL, zero `adb`; existing `SignalStep2UnitTest.testReplayHarnessVerification` remains green.
- The report is labelled "signal/scene deterministic replay"; it contains no frame-time, FPS, RAM or GPU fields.
- A documented limit states the format cannot capture camera/HAL or tracker-internal state, so recording a real bug requires an instrumented export that is out of scope here.

**Must not claim:** rendering or performance determinism; that recorded fixtures come from real devices unless exported by a device build; that this closes any BUG-04/06/09 device acceptance.

---

## 4. Deferred optional items — decision record (no work)

| Item | Status | Preconditions before any work starts |
|---|---|---|
| **O6.1 Draco** | Deferred, not planned | New dependency budget; `GlbCensus` decode-aware triangle counting; `PackageValidator` extension policy change (currently fail-closed); `GlbLoader` decode path; parity tests; Category 8 device verification as prerequisite for rendering it. Validator keeps rejecting `KHR_draco_mesh_compression` with a named reason until then. |
| **O6.2 Distance LOD** | Deferred, not planned | Device evidence of multi-LOD cost; opt-in manifest field (additive, `xfilter/3` compatibility path only, legacy schema warns); lazy upload of non-selected LODs would touch `PackagePreloader` and needs lifecycle/context-generation tests; visual pop acceptance on device. |
| **O6.3 Scene streaming** | Deferred, not planned | Remote delivery or >8 MB packages with multiple scenes; budget line for network/storage/GL lifetime; context-loss and pause tests; must preserve BUG-01 safeguards. |
| **O6.4 Render/perf replay** | Deferred, not planned | Offscreen GL path and a golden-image/timing source; Phase 5 device matrix unable to reproduce a regression; explicit device gate and calibrated thresholds. |

Reassessment owner: revisit this table only when a trigger in §1 is met; each then gets its own plan document and budget line.

---

## 5. Verification mapping and file impact

| Acceptance clause (audit §9 Phase 6) | How Phase 6 satisfies it |
|---|---|
| Each feature is opt-in / contract-preserving | P6.0 adds WARN-only rules and no schema key; P6.1 is debug-only additive API and format; optional items are not implemented. |
| Individually budgeted | P6.0/P6.1 have explicit deliverables and tests; O6.1–O6.4 have zero budget and named triggers (§4). |
| Headless only | All Phase 6 work is JVM/Python; no device run; no change to Phase 5 gate statuses. |

| Path | Action |
|---|---|
| `app/src/main/java/com/example/engine/pkg/GlbCensus.kt`, `PackageBudgets.kt` | **Modified** — add WARN rules for animation length (P28), vertex attribute format (P31), duplicate asset hash where already parseable; no new manifest keys; install-time only |
| `tools/validate_package.py` | **Modified** — mirror GLB rules; add P18 empty-space/unique-texture and orphan/source-file warnings |
| `tools/package_hygiene.py` (or `--hygiene` mode) | **New** — all-package report used by CI |
| `.github/workflows/ci.yml` | **Modified** — add hygiene check over all shipped packages; keep existing 5-package checks and Python tool tests |
| `app/src/main/java/com/example/engine/debug/ReplayHarness.kt` | **Modified** — additive `replayScript` API + report/digest |
| `app/src/test/resources/...` replay fixtures + `app/src/test/java/.../ReplayScript*UnitTest.kt` | **New** — deterministic fixtures and digest/negative-control tests |
| `app/src/test/java/com/example/...` validator tests, `tools/test_*.py` | **Modified/New** — parity and fixture coverage |
| `engine/render/GlbLoader.kt`, `ModelRenderer.kt`, `PackagePreloader.kt`, `PackageInstaller.kt`, `FilterRepository.kt`, governor, RenderGraph, CompositionSurface | **Unchanged** — optional items deferred; no runtime behaviour change |
| `docs/category9_phase6_implementation_plan.md` | This document |

**Sequence:** P6.0 rules 1–2 (engine + tool parity) → P6.0 rules 3–5 (tooling + CI, all-package run) → P6.1 format + `ReplayHarness` API → P6.1 fixtures/digest tests. Device verification remains governed by Phase 5; Phase 6 introduces no device gate and no performance claim.
