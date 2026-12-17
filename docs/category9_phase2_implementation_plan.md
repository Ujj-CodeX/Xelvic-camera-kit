# Xelvic Category 9 — Phase 2 Implementation Plan (rev. 3)
## Budget Contract, Static Enforcement, Device Capability Profiling & Runtime Arbitration

- **Date:** 2026-12-15 (rev. 3; rev. 2 and rev. 1 same day)
- **Authoritative scope:** `category9_snap7_performance_audit.md` §9, **Phase 2** (P04/P100/P29/P01/P03/P68/P96/P86/P87), reconciled against Phase 0 and Phase 1.
- **Status:** **P2.1–P2.4 delivered** (2026-12-15): the typed budget contract, declaration checks, static content enforcement, the node-capacity fix, a two-stage capability plane whose ceiling is now live, cadence-aware frame bounds with display-capped suppression, and allocation-aware render-target estimation at the live viewport (telemetry only). P2.5 not started. No device attached; nothing here is device-verified, and every item in §6.3 still stands. The measure-once startup probe remains deferred for the LAT reason in §4.2 — no probe code ships.
- **Baseline:** 581 tests, 0 failures (`app/build/test-results/testDebugUnitTest`).
- **Preserved contracts:** the Phase 0 five decisions; Category 8 R0–R7 formats and the 128 MB RT contract; the D4/D5/D6/D7 governor rules; xfilter/3 strict-field compatibility; every deferred hardware finding in §1.4.
- **rev. 2 change:** corrects F1–F9 (§0.4). P2.1–P2.5 sequencing is unchanged.
- **rev. 3 change:** corrects **F8 only** (§0.4, §1.4, §6.3). W10/W11 were **partially executed**, not never attempted, and `latMs` produced values whose measurement validity is unresolved. P2.1–P2.5 sequencing, the F3 display-capped suppression and cadence-clamp safeguards (§5.1), and every other finding are unchanged.

---

## 0. Reconciliation

### 0.1 Phase 1 changed the wiring, not the budget gap

| Item | Audit state | Current state | Consequence |
|---|---|---|---|
| AA/OIT demotion reaching the renderer (S1-1/S3-1) | Broken | **Closed.** Plan published before Pass 1; `tierConfig` threaded; `resolveFrameTier` is the single resolver (`RenderGraph.kt:717`, :1454-1464); OIT step 1d exists | P2.4 may rely on the plan being authoritative |
| Governor reset (S3-4) | No call site | **Closed** — `XelvicGlSurfaceView.kt:144-152` | A budget-derived threshold must survive `reset()` (§2.7) |
| RT trim on pressure (S2-3) | Untrimmed | **Narrowed.** `RtPool.trimToFraction` (`RtPool.kt:259`) covers the temp pool only | See §1.2 — this is also why RT accounting is incomplete |
| `budgets` parsed (P100) | Absent | **Absent, re-confirmed.** 0 `optJSONObject("budgets")`; 0 `Compiler.kt` references | This is P2.1/P2.2 |
| Analysis floor (S2-1) | Deferred | **Still deferred** (`PerformanceGovernor.kt:121`) | Out of scope |

### 0.2 Audit premises found wrong against current code

1. **`MAX_TEXTURE_DIMENSION` is dead.** `PackageValidator.kt:52` has exactly one reference in the tree — itself. `validateAssetFile` never reads image dimensions. The audit's P16 "Equivalent" rests on a constant that enforces nothing; the real bound is `TextureCache.computeBoundedDimensions` (`TextureCache.kt:37-56`), a **silent runtime downsample**.
2. **The node cap is inconsistent with runtime capacity — and today that is a crash, not a truncation** (§2.2, F2).
3. **Bundled packages never reach the validator.** All 15 shipped packages are directories; `FilterRepository.initialize` copies and compiles directly (`:92-95`, :127). Static enforcement added only to the installer would be invisible on the shipped corpus (§3.3).
4. **Duplicate asset *ids* silently overwrite.** `declaredAssetIds` is a `HashSet` (`PackageValidator.kt:197-207`), so two entries sharing an id pass validation, and `Compiler.kt:96` keeps only the last. Nothing rejects it today (F1, §2.3).

### 0.3 What the shipped packages actually declare

A byte walk of each directory, separating **declared payload** (Σ `assets[].bytes` + `manifest.json`) from **directory total**:

| Package | Schema | Nodes | Declared payload | Dir total | Undeclared bytes | `maxNodes` | `maxBehaviors` | `maxPackageBytes` |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| `light_lens` | xfilter/3 | 7 | 39,779 | 39,779 | **0** | 8 | 2 | 65,536 |
| `no_makeup_beauty` | xfilter/3 | 5 | 51,140 | 51,140 | **0** | 8 | 4 | 65,536 |
| `ref_natural_beauty` | xfilter/3 | 7 | 16,159 | 16,159 | **0** | 8 | 2 | 65,536 |
| `furry_glasses_filter` | legacy rnd | 12 | 4,892,886 | 4,908,769 | 15,883 | — | — | — |
| `heart_mood_filter` | legacy rnd | — | 1,621,204 | 1,660,579 | 39,375 | — | — | — |
| `sunflower_forehead` | legacy face3d | — | 524,264 | 1,060,886 | **536,622 (51 %)** | — | — | — |
| `periwinkle_forehead` | legacy face3d | — | 119,344 | 748,848 | **629,504 (84 %)** | — | — | — |
| other 8 | mixed | 1–8 | — | 1.3 KB–390 KB | ≤ 1 file | — | — | — |

Two facts drive F1 and F9:

- The three declaring packages have **zero undeclared bytes**, so they pass under either measurement. That is what makes a directory-total rule non-breaking for them.
- Two legacy packages carry **51 % and 84 %** of their directory as undeclared authoring artefacts (`source_textures/`, `README.md`, `schema/`). A declared-payload-only rule would let 629 KB of source images ship unmeasured. **`maxPackageBytes` must therefore be measured over the whole package directory** (§2.3), which is also what the installer's extraction guard measures.

GLB census (all 15 assets): 2 → 12,796 triangles per file.

### 0.4 Correction delta (rev. 1 → rev. 2)

| # | rev. 1 said | Corrected position |
|---|---|---|
| F1 | `maxPackageBytes` = Σ declared `assets[].bytes` + manifest | **Whole-package directory bytes**, each physical file counted once. Declared sizes are *verified*, never trusted as the measure. Duplicate asset **ids** are a hard error; duplicate **paths** are legal and counted once |
| F2 | Lower `MAX_NODES` to 64 "behind warn-first" | A 65–127-node package **already crashes today**: `evaluator.isNodeVisible[i]` is read unguarded against a 64-entry array while RenderGraph iterates to 128. One capacity constant, validator enforcement, **and** a runtime guard that fails closed with a named diagnostic |
| F3 | `effectiveHeadroom = min(global, effectiveMax − 1)` | Also **bounded below by display cadence** and above by a meaningful floor; otherwise a 60 Hz-authored budget on a 30 Hz panel permanently declares overload, and a low headroom breaks promotion/demotion silence |
| F4 | `maxEngineGpuBytes` vs `rtPool.totalAllocatedBytes` | **Different quantities.** Renamed `maxRenderTargetBytes` and scoped to the A1.6 model. `rtPool` excludes MSAA RBOs, TAA history, OIT layers and all model/texture uploads; total engine GPU memory is **not declarable** in Phase 2 |
| F5 | Uniform `declared × actualPixels / referencePixels` | **Wrong**: allocations are not uniformly pixel-proportional (ping-pong is count-capped, AA samples are runtime-resolved, named RTs use their own `resolutionScale`). Re-estimate with `RtMemoryBudget.estimate(viewport, resolvedAASamples, resolvedOitLayers)` |
| F6 | Startup probe deferred implicitly | **Explicitly deferred**, with the reason: a measure-once probe runs inside the LAT window, and LAT < 650 ms is the only hard budget |
| F7 | Triangle count = Σ over `meshes[].primitives[]` in every GLB | Must separate **geometry** (unique asset, loaded once) from **draws** (per node, per face instance). `furry_glasses` ships 3 LODs, all uploaded; `ref_face_image_parity` reuses one asset across 8 nodes; multi-face draws the same geometry twice |
| F8 | D4/D8/D13 listed as "open" without the W-series | W1–W9 are code-complete; **W10/W11 were partially executed**, not never attempted — nine capture sets exist under `device_evidence/20261212-*`. `latMs` reported `MEASURED` values there, so the instrument was exercised; what those values measure is still unresolved. D4 has a number but not evidence, D8 still failing, D13's internal contradiction fixed but its starvation blindness is not |
| F9 | 8 MB mentioned only in passing | An explicit **content-budget default**, structurally independent of the 50 MB archive guard: different owner, different measurement, different failure path |
| — | WARN/ERROR contradiction | Resolved by separating **cap maturity** (WARN→ERROR, declaration-independent) from **declaration wellformedness** (always ERROR) — §2.5 |
| — | P2.1 mixed parsing with `Install (ERROR)` rows | P2.1 is **parser/type/resolve only**: it lands with zero rejections and zero behaviour change. All enforcement is P2.2 |

---

## 1. Scope, invariants and exclusions

### 1.1 The four limit classes

| Class | Who sets it | Enforced where | Can a manifest relax it? | Failure semantics |
|---|---|---|---|---|
| **A. Archive safety limits** | Engine, fixed | `PackageInstaller.installFromStream` | **Never** | Reject + delete temp dir |
| **B. Engine global caps** | Engine, fixed | `PackageValidator` / renderer | **Never** | WARN→ERROR by maturity, declaration-independent |
| **C. Content budgets** | Package author, optional | `PackageValidator`; budget-only check on the bundled path | The declaration *is* the budget | Reject only when declared and exceeded |
| **D. Device gates** | Engine + device | `DeviceGoldenGates` / capture procedure | Never | Gate failure, not a package rejection |

**(A) Archive safety limits** protect the host from an untrusted zip: entry count ≤ 200 (`PackageInstaller.kt:52`), uncompressed extracted bytes ≤ 50 MB (`:50`), Zip-Slip containment (`:65`), manifest presence (`:108`). Not author-facing, not part of the manifest contract, never re-defined by `budgets`.

**(B) Engine global caps** today: `MAX_NODES 128` (`:48`), `MAX_BEHAVIORS 64` (`:49`), `MAX_SIGNALS 64` (`:50`), `MAX_TEXTURE_DIMENSION 2048` (`:52`, dead), `MAX_JOINTS 32` (`GlbLoader.kt:37`), `MAX_MORPH_TARGETS 8` (`:38`), `MAX_LAYERS 32` / `MAX_RENDER_TARGETS 8` / `MAX_CAMERAS 4` (`RenderResources.kt:181-191`), `MAX_RT_BYTES_1080P 128 MB`. New in Phase 2: `MAX_TRIANGLES`, `MAX_SKINNED_TRIANGLES`, `MAX_PACKAGE_PAYLOAD_BYTES` (default 8 MB — §1.1a).

**(C) Content budgets** are evaluated against the package's own content. A declaration is a *promise by the author* and is checked against content; it is never a substitute for a cap.

**(D) Device gates** — activation time, sustained frame p95, resident RAM — cannot be evaluated at install. Declared and reported, never install-time rejections.

### 1.1a The 8 MB default vs the 50 MB archive guard (F9)

These are two constants with nothing in common but the word "bytes". They must not be aligned, and the audit's "align the default ceiling to the reference's 8 MB" applies only to the first.

| | **Content-budget default** | **Archive safety guard** |
|---|---|---|
| Constant | `PackageBudgets.DEFAULT_MAX_PACKAGE_BYTES = 8 MB` | `PackageValidator.MAX_PACKAGE_BYTES = 50 MB` (unchanged) |
| Measures | Whole-package **directory payload** (§2.3) | **Uncompressed extracted stream** bytes |
| Applies to | Packages that declare no `maxPackageBytes` | Every zip, trusted or not, before any parsing |
| Owner | Authoring contract | Host-process protection |
| Can an author change it? | **Yes** — declaring `maxPackageBytes` replaces the default (bounded by the 50 MB guard) | **No** |
| Failure | Warning (first release) / error, package rejected by the budget check | `InstallResult.Failure`, temp dir deleted |
| Rationale | Snap's "Lens < 8 MB"; a shipping target | An untrusted archive must not be able to fill the device |

Lowering the guard to 8 MB would reject legitimate large user imports and conflate "how much may an untrusted zip write" with "how big should a Lens be". The default is advisory guidance that becomes load-bearing only through `budgets`; the guard is unconditional.

The three declaring packages sit at 65,536 bytes — three orders of magnitude below both.

### 1.2 Memory scopes — three different quantities (F4)

| Quantity | What it covers | Measured by | Scope |
|---|---|---|---|
| **Lens-attributable** | Nothing, measurable | `lensAttributableMb` = `NaN`, `UNAVAILABLE` (`ProcessMemorySampler.kt:114-117`) | Deliberately absent |
| **Render-target bytes (A1.6 model)** | Declared targets + AA + OIT + post + masks, at a stated viewport | `RtMemoryBudget.estimate` → `Breakdown.totalBytes` | Deterministic; a function of the manifest |
| **Engine GPU bytes (reported)** | `rtPool.totalAllocatedBytes + textureCache.totalBytes` (`XelvicGlSurfaceView.kt:179-180`) | `engineOwnedGpuBytes` | `ESTIMATED` |
| **Whole-process PSS** | The entire Xelvic process | `residentRamMb` | `MEASURED`, `WHOLE_PROCESS` |

**`maxEngineGpuBytes` was a category error and is removed.** The A1.6 model and `rtPool` are not the same set:

| Allocation | In the A1.6 model | In `rtPool` | Owner |
|---|---|---|---|
| `$scene`, `$rt:*`, `$mask:*` | Yes | Yes | `RtPool` |
| Post ping-pong + temps | Yes | Yes | `RtPool` |
| Scene MSAA colour/depth RBOs | Yes | **No** | `CompositionSurface.msaaColorRbo`/`msaaDepthRbo` |
| TAA velocity / resolve / history ×2 | Yes | **No** | `TaaRenderer` |
| OIT 4 × (colour + depth) | Yes | **No** | `OitRenderer` |
| Model VBOs/IBOs/textures | **No** | **No** | `ModelRenderer` / `GlbLoader` |
| Face-mesh buffers | **No** | **No** | `FaceMeshRenderer` |

So the declared key is **`maxRenderTargetBytes`**, defined as *the A1.6 estimate at a stated viewport*, and **total engine GPU memory is not declarable in Phase 2** because no complete accounting exists. `maxResidentRamMb` remains a device gate (D8), for the same reason as rev. 1: 69 % of PSS was unattributed on the one device measured.

### 1.3 Preserved invariants

1. xfilter/3 strict-field gate stays fail-closed at top level (`PackageValidator.kt:98-103`); `budgets` is already whitelisted (`:70`).
2. Category 8: no render format, target, pass-graph, MSAA/TAA/OIT or 128 MB RT contract changes.
3. D4: one immutable `QualityPlan` per epoch, one publisher, all consumers.
4. D6: capability plane, runtime plane and content floor stay separate.
5. `HEADROOM < MAX` threshold invariant (`GovernorAndLightingE1UnitTest.kt:86-95`), extended by F3.
6. Legacy packages keep compiling through `LegacyAdapters` unchanged.

### 1.4 Deferred findings — updated for W1–W11 (F8)

The device-evidence audit's corrective wave is **code-complete in part and unverified in whole**. Stating this precisely matters, because rev. 1 listed these as uniformly "open".

| Finding | Code state | Evidence state | Phase 2 treatment |
|---|---|---|---|
| **W1** frame-signal clamp (`minOf`→`maxOf`) | **Fixed** — `FrameIntervalEstimator`, 8 headless tests, negative-controlled | Headless only; **no post-fix capture** | Not re-opened |
| **W2** `cpuFrameMs` dequeue contamination | **Fixed** — `frameWall − bufferAcquireMs − snapshotReadbackMs` | Headless only | Not re-opened |
| **W3/W4** `n/a` vs fabricated `0`; LAT state | **Fixed** — `measured(...)` routing, `ActivationProbeState` | Headless | Not re-opened |
| **W5** `MEMORY_RECLAIM` vs `MEMORY_PRESSURE` | **Fixed** — `Bottleneck` enum split, verdict/evidence agree by construction | Headless | Not re-opened |
| **W6** latch logging | **Fixed**, no tests (logging only) | Unresolved until a capture | Untouched |
| **W7** `rtPoolBytes`/`textureCacheBytes` split | **Fixed** | Headless | Informs §1.2 |
| **W8** Perfetto config generator | **Fixed**, format-pinned test | Headless | Untouched |
| **W9** `surfaceflinger` category | **Fixed** | Headless | Untouched |
| **W10** resident-RAM decomposition | **Complete for capture** — the runner writes per-category `dumpsys meminfo` | **Partially executed** — seven of the nine `device_evidence/20261212-*` sets carry `meminfo_before.txt`, the per-category `dumpsys meminfo` breakdown W10 needs (e.g. Native Heap 29.7 MB, Dalvik Other 16.8 MB and EGL mtrack 119.6 MB against a 318.8 MB total PSS). The decomposition exists on disk; nobody has yet attributed the residual against it. | **D8 remains FAIL / unowned** |
| **W11** re-capture | **Complete** — scenario runner (`--scenario steady | coldstart | recovery`) | **Partially executed** — nine scenarios captured 2026-12-12 (`device_evidence/20261212-*`: seven steady, one coldstart, one recovery), one with a complete steady set including a 61 MB trace. `latMs` reported `MEASURED` across them. **The values exist; their validity as an activation-time measurement does not follow from them** (next bullet). | **D4 remains unverifiable** |

Consequences for this plan:

- **D4 (LAT < 650 ms): a number exists, but it is not evidence.** The W11 re-capture did exercise the instrument: `latMs` reports `MEASURED` in seven of the nine `device_evidence/20261212-*` scenarios, spanning 0.11–99.65 ms. What that number measures is unresolved, and the spread is why. `markPackageReady` is called at selection (`XelvicGlSurfaceView.kt:151`) and `markFramePresented` at frame end (`:1043`), so the timer times *selection → submit*, not a cold activation, and it can close on a frame already in flight: 0.11 ms is below one vsync, and one steady scenario reports the identical 6.77 ms 98 times. **No measurement of the quantity D4 names exists.** `maxActivationMs` stays **declared-only**, and Phase 2 must not cite `latMs` as an activation figure.
- **D8 (resident RAM): still failing** at 252.4–277.9 MB with 69.1 % unattributed — measured from the `device_2_test/` set, without a per-category breakdown. Not a budget; a device gate. The 2026-12-12 sets carry the `meminfo` breakdown that would re-measure it, but no run has been read against it, so the percentage stands as audited rather than as re-derived.
- **D13 (attribution): partly addressed.** W5 removed the self-contradiction (`MEMORY_RECLAIM … reclaim=false`). It does **not** address the second failure — the attributor reported `HEALTHY` for 64 s while the trace showed sustained buffer starvation — because after W2 the `dequeueBuffer` wait is *excluded* from `cpuFrameMs` and is **not a signal any verdict consumes**. Buffer-starvation blindness is unchanged and is not a Phase 2 item.
- **`Phase0Telemetry.resetSession()` has no production caller** (verified: test-only). A new session therefore does not reset the memory/pacing windows. Out of Phase 2 scope, recorded so a later reader does not assume it does.
- S2-1 analysis floor, P98 Step 5 and S2-3 named-target trimming remain deferred exactly as before.

---

## P2.1 — Budget contract and backward compatibility (parser/type only)

### 2.0 Scope of this phase, stated to prevent drift

**P2.1 introduces no enforcement.** It lands a type, a parser, a nested allow-list, a resolver and a `ValidationResult` extension. After P2.1:

- every shipped package still loads;
- the suite is green with new *unit* tests only;
- no manifest is rejected that was accepted before;
- no runtime path reads a budget.

Every `Enforced at` value in §2.1 is **P2.2**. That separation is what makes the sequencing in §7 safe.

### 2.1 Schema decision

`budgets` becomes a typed, optional object with its own nested allow-list (the top-level gate has no equivalent below the root today).

```json
"budgets": {
  "maxNodes":            8,
  "maxBehaviors":        2,
  "maxPackageBytes":     65536,
  "maxTextureDim":       2048,
  "maxTriangles":        60000,
  "maxSkinnedTriangles": 40000,
  "maxDrawCalls":        64,
  "maxTargets":          2,
  "maxRenderTargetBytes": 33554432,
  "maxFrameMsP95":       20.0,
  "maxActivationMs":     650.0
}
```

| Key | Type | Valid range | Class | Enforced at (P2.2) | Rationale |
|---|---|---|---|---|---|
| `maxNodes` | int ≥ 1 | ≤ runtime capacity constant (§2.2) | C | Install | Must name a capacity the runtime honours |
| `maxBehaviors` | int ≥ 1 | ≤ 64 | C | Install | Existing cap |
| `maxPackageBytes` | long ≥ 1 | ≤ 50 MB guard; default 8 MB if absent | C | Install | Whole-directory payload — §2.3 |
| `maxTextureDim` | int ≥ 1 | ≤ 2048 | C | Install (WARN→ERROR) | Wires the dead constant |
| `maxTriangles` | int ≥ 0 | ≤ `MAX_TRIANGLES` | C | Install | Distinct mesh assets — §3.2 |
| `maxSkinnedTriangles` | int ≥ 0 | ≤ `MAX_SKINNED_TRIANGLES` | C | Install | `JOINTS_0` present |
| `maxDrawCalls` | int ≥ 0 | ≤ `MAX_DRAW_CALLS` | C | Install (**WARN only**) | Derived from the graph, not exact |
| `maxTargets` | int ≥ 1 | ≤ 8 | C | Install | Deterministic |
| `maxRenderTargetBytes` | long ≥ 0 | ≤ 128 MB **at the declared reference viewport** | C | Install | A1.6 model only — §1.2 |
| `maxFrameMsP95` | float > 0 | see F3 bounds in §5.1 | C | **Runtime policy** | Lower-bound only |
| `maxActivationMs` | float > 0 | none | D | **Declared only** | Device gate; D4 open |

**Removed from rev. 1:** `maxEngineGpuBytes` (F4) and `maxResidentRamMb` (§1.2).

**Unknown nested key** → ERROR for `xfilter/3`, WARN-and-ignore for legacy, mirroring the top-level policy (`PackageValidator.kt:98-111`).

**Absent `budgets`** → engine caps only, plus the 8 MB `maxPackageBytes` default (§1.1a) evaluated as a *warning* in the first release.

### 2.2 Single node capacity — fixing an existing crash (F2)

The rev. 1 framing ("silent truncation") understated this. The actual behaviour with a 65–127-node package:

- `PropertySlots` is sized to the **full** node count (`Compiler.kt:916`), so slots are fine.
- `SceneEvaluator.evaluate` clamps `count = nodes.size.coerceAtMost(maxNodes)` — **64**.
- `RenderGraph` partitions with `nodeCount = nodes.size.coerceAtMost(MAX_SCENE_NODES)` — **128** — then reads `evaluator.isNodeVisible[i]` and `evaluator.worldMatrices[i * 16]` **unguarded** at ~10 sites (`:853`, `:1141`, `:1574`, `:1780`, `:1828`, `:1889`, `:1927`, `:2039`, `:2076`, `:2128`). Only `:659` and `:1489` bound-check.

So at `i = 64` the live path raises `ArrayIndexOutOfBoundsException` on the GL thread inside `renderFrame`. There is no try/catch around the render call in `onDrawFrame` (`XelvicGlSurfaceView.kt:806-940`). **A validated 100-node package breaks rendering today**, which is why this is a correctness fix and not a budget preference.

Fix, in three parts (all P2.2):

1. **One constant.** `SceneEvaluator.DEFAULT_CAPACITY = 64`; `PackageValidator.MAX_NODES` and `RenderGraph.MAX_SCENE_NODES` both reference it. Three sources of truth collapse to one.
2. **Validate.** A package above the constant fails with a named reason. Because no shipped package exceeds 8 nodes (§0.3), this is provably non-breaking for the corpus.
3. **Guard at runtime.** The unguarded reads are bounded by `min(nodeCount, evaluator.isNodeVisible.size)`, and exceeding the capacity logs **once per package** (`tier node capacity exceeded: N nodes, capacity 64 — nodes 64..N-1 not evaluated`). Validation alone is insufficient: a package installed before the rule existed is not re-validated on the fast path, and a silent skip is exactly the failure F2 names.

The rev. 1 "warn-first for one release" applies **only** to the new GLB/asset caps, never to this one — a crash is not a deprecation.

### 2.3 Package-byte accounting (F1)

**Definition.** `maxPackageBytes` = the sum of the sizes of **every regular file under the package root**, each physical file counted once by canonical path.

Why this definition and not rev. 1's:

| Option | `sunflower_forehead` (524 KB declared, 1.06 MB on disk) | Verdict |
|---|---|---|
| Σ declared `assets[].bytes` + manifest | 524,264 — **629 KB of source images and a bundled schema ship unmeasured** | Rejected |
| Σ node-referenced assets | Under-counts further; unreferenced-but-present files still ship | Rejected |
| **Whole directory, deduped** | 1,060,886 — matches what is on disk and what the extraction guard already measures | **Adopted** |

Consequence: the three declaring packages pass unchanged (their undeclared bytes are **0**, §0.3). The rule is non-breaking for them and closes a real hole for the legacy two.

**Declared sizes are verified, never trusted.** `assets[].bytes` is already compared to `file.length()` when present (`PackageValidator.kt:1733`) and `Compiler` falls back to `localFile.length()` when absent (`Compiler.kt:101`). The budget sums **disk** sizes, so an undeclared or mis-declared size cannot shrink the total.

**Duplicate paths.** Legal and common — one PNG may back several asset entries. Count the physical file once (canonical-path set). A duplicate that resolves to *different* files (case-insensitive filesystems, `./` aliasing) is counted as each distinct canonical path.

**Duplicate ids.** Illegal. `declaredAssetIds` is a `HashSet` (`:197-207`), so dupes pass today and `Compiler.kt:96` keeps only the last — a silent, non-obvious behaviour loss. Add a hard ERROR: `budget.assetIdDuplicate: id 'star' declared 2 times`. This is a *correctness* check that happens to be discovered by the byte audit, and it is safe: no shipped package has a duplicate id (verified).

**Archives vs directories.** Both paths measure the same set of files: the installer measures extraction *during* unzip (guard), then the budget check walks `tempDir`; the bundled path walks the copied directory.

### 2.4 Type placement

Dependency runs **pkg → scene**, so a budget type must not invert it.

- **Parser/validator:** new `engine/pkg/PackageBudgets.kt` — parse, allow-list, range-check, resolve.
- **Compiled value:** `engine/scene/CompiledBudgets.kt`, carried as `CompiledEffect.budgets: CompiledBudgets = CompiledBudgets.DEFAULT`. One defaulted field → the 10 test and 2 production constructions compile unchanged.
- `CompiledBudgets` holds nullable per-key fields, so the runtime distinguishes "undeclared" from "declared as 64".

### 2.5 Enforcement modes — resolving the WARN/ERROR contradiction

rev. 1 mixed two independent questions and produced this incoherence: declaring `maxTriangles: 200000` (above the new cap) was an **ERROR**, while shipping 150,000 triangles with no declaration was a **WARN**. Punishing an honest-but-wrong declaration more than an undeclared violation cannot be justified.

Two orthogonal axes:

**Axis 1 — cap maturity.** Does this engine cap have a corpus-verified track record?

| Cap state | Content exceeds it, **regardless of declaration** |
|---|---|
| Established (`MAX_NODES`, `MAX_BEHAVIORS`, `MAX_SIGNALS`, `MAX_RENDER_TARGETS`, `MAX_CAMERAS`, joints, morphs, 128 MB RT) | **ERROR** (unchanged from today) |
| New, first release (`MAX_TRIANGLES`, `MAX_SKINNED_TRIANGLES`, `MAX_TEXTURE_DIMENSION` wiring, `MAX_PACKAGE_PAYLOAD_BYTES` default) | **WARN** |
| New, after one release + corpus check (§6.2) | **ERROR** |

**Axis 2 — declaration wellformedness.** Is the declared number usable at all?

| Condition | Mode |
|---|---|
| Value out of its type/range (negative, non-numeric, `maxNodes: 0`) | **ERROR** — a pure manifest defect with zero content risk |
| Value above the corresponding engine cap | **ERROR** — the package asks for something the engine cannot honour, and the author explicitly wrote it |
| Unknown nested key, `xfilter/3` | **ERROR** |
| Unknown nested key, legacy | **WARN** |

The two axes compose cleanly, and the asymmetry disappears because **Axis 1 applies to content whether or not anything was declared**. A declaration can only add a failure; it can never suppress the ceiling. Declaring nothing is therefore never safer than declaring correctly, which was the incoherence.

**Author declares a budget and content exceeds it** → ERROR, because the author's own promise is broken. This is independent of Axis 1 and is safe: all three declaring packages satisfy their declarations (§0.3).

### 2.6 `ValidationResult` extension

`ValidationResult(isValid, errorReason)` (`:36-44`) gains defaulted `warnings: List<String> = emptyList()` and a `success(warnings)` factory. `success()`/`fail(reason)` keep their signatures → the 211 call sites are untouched. Codes carry the stable prefix `budget.*`.

### 2.7 `reset()` must not lose budget policy

`reset()` (`:663`) restores session state from `capability`. A budget-derived frame threshold is a **content** fact: it is re-applied on every plan publish (where `packageMinTier` already is), never latched by `reset()`. Mirrors the Phase-1 decision that `reset()` discards session state and re-syncs device facts.

---

## P2.2 — Static asset and package enforcement

### 3.1 Affected files

| File | Change |
|---|---|
| `engine/pkg/PackageBudgets.kt` | **New.** Parse, validate, resolve; `validate(raw, packageDir): ValidationResult` |
| `engine/pkg/PackageValidator.kt` | Budget check before `rtBudgetError`; compute `RtMemoryBudget.Breakdown` **once**; wire `MAX_TEXTURE_DIMENSION`; triangle + extension checks in `validateGlbStructure`; duplicate-id check; `ValidationResult.warnings` |
| `engine/pkg/Compiler.kt` | Populate `CompiledEffect.budgets` |
| `engine/pkg/LegacyAdapters.kt` | Copy `budgets` verbatim in all 4 adapters |
| `engine/render/SceneEvaluator.kt` | `DEFAULT_CAPACITY = 64` |
| `engine/render/RenderGraph.kt` | `MAX_SCENE_NODES` references the constant; bound the 10 unguarded reads; once-per-package capacity diagnostic |
| `engine/pkg/PackageInstaller.kt` | No structural change — `validateManifest` already runs at `:115` |
| `engine/pkg/PackagePreloader.kt` | Inherits via `validateManifest` (`:231`) |
| `repository/FilterRepository.kt` | Bundled-path budget check before `Compiler.compile` (`:127`) — §3.3 |
| `render/RtMemoryBudget.kt` | `estimate` accepts a viewport (default = reference) — §5.3 |
| `docs/beauty_package_authoring_contract.md` | Replace the one-line `budgets` description (line 37) with §2.1 |
| `tools/validate_package.py` | Mirror the nested allow-list, bounds and the directory-total rule |

### 3.2 Triangle accounting — geometry vs draws (F7)

A naive per-primitive sum over every GLB is wrong for three shipped cases:

| Case | Package | Why a naive sum is wrong |
|---|---|---|
| LODs | `furry_glasses_filter` — 3 GLBs, 6,408 / 4,528 / 3,272 | Only **one** is visible per tier (adapter emits tier `show`/`hide`, `LegacyAdapters.kt:896-906`), but `PackagePreloader` stages **all** model assets (`:290-300`). Resident = 14,208; drawn = 6,408 |
| Asset reuse | `ref_face_image_parity` — one `star` asset across 8 sprite nodes | Per-node accumulation 8× the bytes; it is one file |
| Face instancing | `MAX_SUPPORTED_FACES = 2`, `renderFrameMulti` shares one effect | Same geometry drawn twice per face; loaded once |

Therefore three distinct measures, and the budget is defined on the first:

| Measure | Definition | Used for |
|---|---|---|
| **Geometry triangles** | Σ over **distinct mesh assets by canonical path**, each GLB's primitives summed once | `maxTriangles` / `maxSkinnedTriangles` — this is what is resident |
| Per-tier triangles | The same sum restricted to assets a tier's `show` set references | Reported (WARN if a non-best tier is heavier than tier A, which indicates a broken LOD chain) |
| Draw calls | Per node that passes visibility, × visible face instances, + post/overlay passes | `maxDrawCalls`, **WARN only** — derived, not exact |

Per-primitive rule, unchanged from rev. 1 and correct:

- mode 4 (`TRIANGLES`): `accessors[indices].count / 3`, or `accessors[POSITION].count / 3` when unindexed;
- mode 5/6 (`STRIP`/`FAN`): `count - 2`;
- other modes: 0;
- skinned if the primitive declares `JOINTS_0`.

**Unsupported extensions, checked first.** Reject any `extensionsRequired` entry the engine does not implement, **before** counting. `GlbLoader` has no Draco decoder and no `KHR_*` handling, so a Draco GLB passes structure validation and then fails or renders nothing; and a Draco primitive has no readable index accessor, so a naive count would silently read **0** — a budget that certifies the most compressed asset as the cheapest. Rejecting with a named reason is both the correct failure path and the precondition for a trustworthy count. This closes P30 from the *rejection* side; it does not add Draco support.

### 3.3 The bundled-package gap

`FilterRepository.initialize` copies each asset directory and compiles directly (`:92-95`, `:127`); `validateManifest` and `validateAssetFile` never run.

| Fix | Effect | Risk |
|---|---|---|
| Full `validateManifest` on bundled dirs | Full schema gate | **High.** The legacy packages (`engineContract: xfilter-face-3d/1` with `editingRules`, `integrity`, `features`) were never run through the legacy allow-list; any miss rejects a shipped Lens |
| **Budget-only** entry point on the bundled path | Budgets enforced; schema gate untouched | **Low** — adopted |

`PackageBudgets.validate(raw, packageDir)` runs from `FilterRepository` before `Compiler.compile`. Failure is **logged and the package skipped**, preserving the loop's existing log-and-continue (`:85-88`) so one bad package cannot prevent startup. On this path `maxPackageBytes` walks the copied directory — the same bytes the archive path measures.

### 3.4 Failure paths

| Entry point | On failure | State left behind |
|---|---|---|
| `PackageInstaller.installFromStream` (`:115`) | `Failure(...)`, `tempDir.deleteRecursively()` | No `filesDir/filters/<id>`; previous install intact |
| `revalidatePersistedPackage` (`:185`) | `ValidationResult.fail(...)` | **Nothing deleted** — recommend quarantine (rename `<id>_quarantined`) over delete, so evidence survives |
| `PackagePreloader.preloadSync` (`:231`) | `PreloadResult.Failure`, `failureReasons[packageId]` | Previously active effect preserved |
| `FilterRepository.initialize`, bundled | Log `budget.*: <reason>`, skip | Other filters load; app starts |
| `FilterRepository.installFromUri` | Via the installer path | Nothing committed |

Every message names the **budget**, the **measured value** and the **limit** — e.g. `budget.maxTriangles: distinct mesh assets total 84,120 triangles (limit 60,000)`. "Validation failed" alone is indistinguishable from 200+ other reasons already in the validator.

---

## P2.3 — Device capability profiling

### 4.1 What is achievable, and the timing constraint

`detectLowEndDevice` uses `isLowRamDevice`, ≤ 3.6 GB, ≤ 4 cores (`ThermalMonitor.kt:55-69`). `DeviceCapability` is a `val` built at construction (`PerformanceGovernor.kt:184-191`) with `ceilingTier = Tier.A` hard-coded (`:189`), so `composeEffectiveTier`'s ceiling clause (`:226-233`) is dead.

The governor is constructed in `CameraController`'s initialiser (`:230`), on the main thread **before any GL context exists**; `GL_RENDERER`/`GL_VENDOR` are readable only on the GL thread after `onSurfaceCreated` (`XelvicGlSurfaceView.kt:756`). So the probe cannot live in the constructor's `DeviceCapability`.

### 4.2 Two-stage capability, and the probe explicitly deferred (F6)

```
DeviceCapability            // constructor: CPU/RAM plane — shape unchanged
  + ceilingTier             // default A
  + startingTier            // default B for low-end

DeviceProfile               // NEW, engine/governor/DeviceProfile.kt
  renderer, vendor          // captured once per context generation
  gpuClass: GpuClass        // HIGH | MID | LOW | UNKNOWN
  source: ProfileSource     // PLATFORM_PROBE | GL_PROBE | FALLBACK
```

- `applyDeviceProfile(profile, nowMs)` runs **once per context generation**, on the GL thread at first surface creation, **before** the first plan is published.
- It may only **lower** `ceilingTier` (A→B). It never raises it, never retroactively promotes, never touches load state — D6 intact.
- `GpuClass.UNKNOWN` → **no change**. Never guess a device is weak, consistent with the project's `UNAVAILABLE`-over-fabrication policy.
- Classification is a conservative renderer-prefix table in `DeviceProfile`, not in render code, and must pass `tools/check_hardcoding.py`.

**The "measure-once startup probe" from the audit is explicitly deferred, not silently dropped.** Reason: a probe renders and times a known workload, which requires a GL context, compiled shaders and a settled pipeline — exactly the window `ActivationTimer` measures. Running it before first presentation would consume the **only hard reference budget** (LAT < 650 ms), i.e. the probe would spend the quantity it is meant to help protect. It also cannot be trusted until D4 itself produces a number (§1.4), because there is no way to attribute the probe's cost to the activation budget it inflates.

Therefore Phase 2 keeps the **free** signal (`GL_RENDERER` string, no GPU work) and records the probe as a Phase-3 candidate gated on D4. This is the "explicitly defer" branch, chosen on evidence rather than convenience.

### 4.3 The ceiling/promotion trap

`composeEffectiveTier` clamps **down** to the ceiling, but `promoteOneStep` (`:1082`) raises `currentTier` without consulting it, and `isAtMaxQuality` (`:590`) tests `currentTier == Tier.A`. With ceiling B:

1. `currentTier` promotes B → A;
2. `composeEffectiveTier` returns B — the renderer runs at B;
3. `isAtMaxQuality()` returns true, `timeToPromotionMs` returns `-1`;
4. the HUD claims max quality while rendering at B, and the ladder never promotes again.

Phase 2 must add, in the same change:

- `promoteOneStep` stops at `capability.ceilingTier`;
- `isAtMaxQuality` compares against the composed tier, not the literal `Tier.A`;
- the HUD reason distinguishes "at device ceiling" from "at max quality".

A second consequence: `composeEffectiveTier` applies the ceiling **after** `clampToMinTier`, so a package declaring `minTier: "A"` on a ceiling-B device renders at B — correct for the device, but it must be **named** (`tier contentFloor=A capped by deviceCeiling=B`), not discovered as a visual regression.

### 4.4 Test-contract impact

Three assertions hard-code the old ceiling (`GovernorPreloadStep6UnitTest.kt:766`, `GovernorResetDeviceEnvironmentUnitTest.kt:60`, `GovernorAndLightingE1UnitTest.kt:57-77`). Because `context = null` yields `GpuClass.UNKNOWN` → no refinement, all three pass **unchanged**. A deliberate property: headless governors have no GPU signal and therefore no ceiling change. New tests inject a profile explicitly.

---

## P2.4 — Runtime budget arbitration

### 5.1 `maxFrameMsP95` — bounds that cannot break the ladder (F3)

rev. 1's `effectiveHeadroom = min(global, effectiveMax − 1)` **can produce a governor that demotes forever or oscillates**:

- If a package declares `maxFrameMsP95: 16.0` on a 60 Hz panel (cadence 16.67 ms), every healthy frame exceeds it → permanent overload → demotion to the floor with no cause.
- If it declares `maxFrameMsP95: 20.0` while headroom stays at 34, then `HEADROOM > MAX`: the demote threshold is 20 but promotion needs ≤ 34, so the governor promotes and demotes on alternate dwell windows.
- On a 30 Hz panel (cadence 33.33 ms) any declaration below cadence declares a physically unreachable target.

So the threshold is **jointly clamped against the observed display cadence**, and the cadence is already measured (`FramePacingMonitor.cadenceMs`, fed to `Phase0Telemetry` at `:135`) — but **not currently visible to the governor**. Phase 2 must expose it (`governor.displayCadenceMs`, fed from `Phase0Telemetry.pacing` or `FrameIntervalEstimator`).

Resolution, with `cadence` = measured display period (NaN until two distinct vsyncs are observed):

```
baseMax      = min(MAX_P95_MS, declared ?: MAX_P95_MS)
effectiveMax = if (cadence.isFinite()) max(baseMax, cadence * 1.10f) else baseMax
effectiveMax = effectiveMax.coerceAtLeast(MIN_FRAME_BUDGET_MS)      // 16.0 ms
headroom     = min(HEADROOM_P95_MS, effectiveMax - 1.0f)
headroom     = if (cadence.isFinite()) max(headroom, cadence * 1.02f) else headroom
headroom     = headroom.coerceAtMost(effectiveMax - 1.0f)
```

Properties this guarantees:

| Property | Why it matters |
|---|---|
| `headroom < effectiveMax` always | Preserves the tested invariant (`GovernorAndLightingE1UnitTest`) |
| `effectiveMax ≥ cadence × 1.10` | A display-capped device is never permanently "overloaded"; a 30 Hz panel tolerates a 60 Hz-authored budget |
| `headroom ≥ cadence × 1.02` | Promotion is reachable on a capped panel at its own period — the audit's predicted stall |
| `effectiveMax ≥ 16.0` | A nonsensical declaration cannot collapse the window |
| No declaration ⇒ defaults unchanged | All 12 non-declaring packages behave exactly as today — the zero-regression condition |

**Display-capped arbitration.** When `BottleneckAttributor` classifies `DISPLAY_CAPPED` (cadence ≥ `LOW_CADENCE_MS = 25 ms` and the frame met its period, `BottleneckAttributor.kt:66-69`), the governor must **not** count that state toward `isFrameP95Overload`. The attribution exists; the governor does not consume it. Phase 2 wires it: a `DISPLAY_CAPPED` verdict suppresses frame-p95 demotion (thermal and memory still apply). Without this, the clamps above merely make the wrong verdict slower to act.

**Deliberate non-goals:** it is not an FPS gate, does not disable thermal/memory triggers, and does not add a second policy engine.

### 5.2 QualityPlan — keep the shape stable

`QualityPlan` is `(epochId, packageId, config)` (`QualityPlan.kt:14-18`) and `publishQualityPlan` bumps the epoch on `previous.config != config` (`PerformanceGovernor.kt:257-263`). Therefore:

- **Do not** add budget fields to `EffectiveTierConfig` — every field there participates in that equality test, and a flickering budget value would mint spurious epochs and re-anchor springs (D5).
- **Do not** widen `QualityPlan`. A budget-driven demotion already shows through `config`, because the threshold changed what the ladder decided.
- **Do** expose the binding budget as telemetry (one HUD line, `lastTransitionReason` suffix).

### 5.3 RT estimation must be allocation-aware, not uniformly scaled (F4, F5)

rev. 1 scaled the limit by `actualPixels / referencePixels`. That is wrong because the A1.6 terms do **not** scale uniformly:

| Term | Scaling behaviour |
|---|---|
| Declared named RTs | Own `resolutionScale`; independent of display size |
| `$scene` | Full render size — scales with pixels |
| MSAA | Pixels × **runtime-resolved samples** (`MsaaPolicy.resolveSamples`, which returns 1 when demoted, when TAA is active, or when `WHEN_REQUIRED` finds no 3D content) — the model budgets `max(MSAA, TAA)`, so live bytes can be far lower |
| TAA | Velocity + resolve + 2 × history, all at scene size — but only when `taaPolicyActive` |
| OIT | 4 × (colour + depth) at scene size — only when a camera declares `oitLayers` |
| Post ping-pong | Pixels, but **capped by `MAX_PING_PONG_TARGETS`** — a count cap, so it saturates |
| Post temps | Pixels × per-chain lease |
| Masks | Half-res R8, pixels |

So the correct approach is to **re-estimate rather than scale**. `RtMemoryBudget.estimate` gains a viewport parameter (default `REFERENCE_WIDTH × REFERENCE_HEIGHT`, preserving every existing call and test) and Phase 2 compares:

```
actual = RtMemoryBudget.estimate(declared, resolvedAa, resolvedSamples, resolvedOit, chains, masks, viewport = live)
declaredLimit = budget.maxRenderTargetBytes  (expressed at its declared reference viewport)
```

with the limit normalised to the same viewport by re-evaluating the *declared* manifest at that viewport — not by multiplying a scalar.

This stays **telemetry** in Phase 2: allocation is driven by the surface size, so failing a frame would blame the wrong party. The value of getting the estimator right now is that the number is *true*, which is the precondition for enforcement later.

### 5.4 What P2.4 must not claim

- Resident RAM is not enforceable (whole-process, §1.2).
- Activation time is not enforceable (D4 open, §1.4).
- Named MSAA/TAA/OIT targets are not trimmed on pressure (S2-3 temp-pool only).
- Total engine GPU memory is not accounted (§1.2), so no budget covers model/texture uploads.
- S2-1 and P98 remain out of scope.
- Buffer-starvation blindness in attribution (D13's second half) is unchanged.

---

## P2.5 — Regression and compatibility verification

### 6.1 Headless suite

| Area | Assertion |
|---|---|
| Schema | every key round-trips into `CompiledBudgets`; unknown nested key fails `xfilter/3`, warns on legacy |
| P2.1 purity | after P2.1 alone, all 15 bundled manifests have **identical** `isValid`; no runtime path reads `CompiledBudgets` |
| Declaration wellformedness | negative / zero / non-numeric values fail with `budget.*`; a value above the cap fails even when content is small (Axis 2) |
| Cap independence | content above `MAX_TRIANGLES` warns **whether or not** a budget is declared (Axis 1) — the contradiction test |
| Declared-exceeded | `maxNodes: 4` on 5 nodes fails; `maxTriangles: 1000` on a 3,000-triangle GLB fails and reports the measured count |
| **Node capacity (F2)** | a 65-node manifest is rejected at validation; a 65-node effect injected directly into `RenderGraph` does **not** throw, logs the once-per-package capacity line, and renders nodes 0..63 |
| Duplicate ids (F1) | two assets sharing an id fail; two assets sharing a **path** with distinct ids pass and are charged once |
| Package bytes (F1) | an undeclared 500 KB file in the directory counts toward `maxPackageBytes`; the three declaring packages pass; a package with zero undeclared bytes measures identically either way |
| Unsupported extension | `extensionsRequired: ["KHR_draco_mesh_compression"]` is rejected with a named reason, **not** counted as 0 triangles |
| Triangle semantics (F7) | a 3-LOD package counts geometry **once per distinct asset**; a tier-visible-only sum is reported separately; a reused asset across 8 nodes counts once |
| Texture dim | 4096² PNG against `maxTextureDim: 2048` yields a `budget.*` warning |
| RT accounting (F4/F5) | the comparison uses `estimate(viewport=…)`, not a pixel scale; a 720p viewport yields fewer predicted bytes than 1080p for scene-derived terms and **identical** bytes for a declared named RT; MSAA-demoted runtime yields a lower estimate than the model's `max(MSAA,TAA)` |
| Bundled path | the budget check runs for a directory package and its failure does not abort the loop |
| Capability | injected `GpuClass.LOW` ⇒ `ceilingTier = B`, `startingTier ≤ B`, `composeEffectiveTier(A) == B` |
| **Ceiling trap** | with ceiling B, promotion stops at B, `isAtMaxQuality()` agrees, HUD does not claim max quality |
| No GPU signal | `context = null` / `UNKNOWN` leaves `capability` identical to today; the three existing ceiling assertions pass unmodified |
| **Frame bounds (F3)** | declared 16 ms on a 60 Hz cadence yields `effectiveMax > 16.67` and `headroom < effectiveMax`; a 30 Hz cadence with a 20 ms declaration yields `headroom ≥ cadence`; no declaration ⇒ thresholds byte-identical to today; `HEADROOM < MAX` holds in every combination |
| **Display-capped** | a `DISPLAY_CAPPED` verdict does not increment frame-p95 demotion, while thermal and memory still demote |
| Plan stability | `publishQualityPlan` epoch behaviour unchanged; existing equality/concurrency tests pass unmodified |
| Zero-regression | golden render output unchanged for no-budget packages |

### 6.2 Corpus gate

Before an Axis-1 WARN is promoted to ERROR:

```
python tools/validate_package.py app/src/main/assets/filters/<each>
python tools/check_hardcoding.py app/src/main/java/com/example/engine
```

The hardcoding check matters for `DeviceProfile`'s renderer table and any budget enum.

### 6.3 What remains unverifiable — updated (F8)

| Item | Why |
|---|---|
| `maxActivationMs` enforcement | W10/W11 ran partially (2026-12-12 evidence); `latMs` produces `MEASURED` values there, but they time selection → submit rather than a cold activation, so their validity is unresolved |
| `maxResidentRamMb` | No Lens-attributable measurement exists by construction |
| Total engine GPU memory | No accounting covers model/texture uploads, MSAA RBOs, TAA history or OIT layers (§1.2) |
| `maxFrameMsP95` on-device truth | The frame signal is a vsync-derived interval; the threshold is policy and its correctness needs Phase 3 |
| Display-capped arbitration | Requires pinning a device to 30 Hz — possible on the reference device (`primaryRefreshRateRange=[30 60]`), never run |
| Draw-call accuracy | Derived estimate, warn-only |
| Any ceiling change on real hardware | Needs a classified weak GPU; no device attached |
| D13 buffer-starvation blindness | `dequeueBuffer` is excluded from `cpuFrameMs` (W2) and no verdict consumes it |

Green means the *policy* is consistent, not that *device behaviour* is verified.

---

## 7. Sequencing (unchanged)

```
P2.1  type + parser + allow-list + ValidationResult.warnings   (zero enforcement)
  ├──► P2.2  static enforcement + node-capacity fix + bundled-path check
  │
  └──► P2.4  runtime arbitration
           ▲
P2.3  capability profiling ─┘   (ceiling and promotion fix land together)
P2.5  verification gate — after each step, not only at the end
```

1. **P2.1 alone, zero rejections.** Suite green, every shipped package still loads.
2. **P2.2 next.** Declared-exceeded ERROR (provably safe); Axis-1 new caps WARN; the node-capacity fix is **ERROR plus a runtime guard** (§2.2). Bundled-path check is part of P2.2.
3. **P2.3 parallelisable**, but the ceiling and the promotion/`isAtMaxQuality` fix ship in one change.
4. **P2.4 last** — consumes both the budget contract and a meaningful ceiling.
5. **P2.5 gates every step**, including after P2.2's WARN introduction.

---

## 8. Risk register

| # | Risk | Mitigation |
|---|---|---|
| R1 | Budget rejections break a shipped package | §0.3; Axis 1 starts WARN; corpus gate §6.2 |
| R2 | Node-cap tightening rejects a third-party package | No shipped package exceeds 8; the alternative is a live crash (§2.2) |
| R3 | Texture-dimension enforcement rejects silently-downsampling packages | WARN first release |
| R4 | `budgets` dropped by `LegacyAdapters` | Copy in all 4 adapters; legacy-with-budget test |
| R5 | Budget check invisible on shipped packages | §3.3 mandatory |
| R6 | Live ceiling creates a stuck governor | §4.3 ships with the ceiling; dedicated test |
| R7 | Spurious epochs from budget fields | Budgets kept out of `EffectiveTierConfig`/`QualityPlan` |
| R8 | RT comparison uses a scalar pixel scale | §5.3 re-estimation; telemetry only |
| R9 | `maxResidentRamMb` / `maxEngineGpuBytes` re-enter | §1.2 records both removals and why |
| R10 | Green suite read as device verification | §6.3 |
| R11 | `maxFrameMsP95` breaks the ladder (oscillation / permanent overload) | §5.1 joint clamp against cadence + display-capped suppression |
| R12 | Draco GLB counted as 0 triangles | §3.2 extension check precedes counting |
| R13 | Package bytes under-counted via undeclared files | §2.3 directory total |
| R14 | Duplicate asset id silently overwrites | §2.3 hard ERROR |

---

## 9. Acceptance scorecard (rev. 2)

| Criterion | Measurable target |
|---|---|
| P2.1 | 11 keys parse, round-trip, reject out-of-range; unknown nested key fails `xfilter/3`; `ValidationResult` extension touches 0 call sites |
| P2.1 | After P2.1 alone: all 15 bundled manifests `isValid` **identical**; no runtime read of `CompiledBudgets` |
| P2.2 | Axis 1 and Axis 2 verified independently: content-over-cap warns with **and** without a declaration; a bad declaration errors while content is small |
| P2.2 | `maxPackageBytes` measures the whole directory; undeclared files count; three declaring packages pass; duplicate ids error, duplicate paths charge once |
| P2.2 | Triangle budget counts distinct mesh assets once; LOD set counts all uploads but reports per-tier; reused asset counts once; Draco rejected, never 0 |
| P2.2 | 65-node package rejected at validation **and** a 65-node effect rendered directly does not throw, logging once |
| P2.2 | Bundled-directory packages are budget-checked on the `FilterRepository` path without blocking startup |
| P2.3 | `GpuClass.LOW` ⇒ ceiling B, renders at B, promotion stops, `isAtMaxQuality` agrees with the composed tier |
| P2.3 | `UNKNOWN`/null context ⇒ capability identical; three ceiling assertions pass unmodified |
| P2.3 | The startup probe is recorded as deferred with the LAT reason; no probe code ships |
| P2.4 | Frame bounds satisfy `headroom < effectiveMax`, `effectiveMax ≥ cadence×1.10`, `headroom ≥ cadence×1.02`, `effectiveMax ≥ 16` for a declared-16 / 60 Hz and a declared-20 / 30 Hz case |
| P2.4 | `DISPLAY_CAPPED` suppresses frame-p95 demotion only |
| P2.4 | No declaration ⇒ thresholds byte-identical to today; survive `reset()` and Lens switch; no epoch churn |
| P2.4 | RT comparison uses `estimate(viewport=…)`; scene-derived terms differ across viewports, a declared named RT does not; MSAA demotion lowers the estimate |
| P2.5 | Full suite green (581 baseline + new), 0 failures; `check_hardcoding.py` PASSED; golden output unchanged for no-budget packages |
| P2.5 | §6.3 restated in the delivery note, including D4/D8/D13 status per §1.4 |

---

## 10. Out of scope

- S2-1 analysis floor; P98 Step 5; ladder order/thresholds beyond the `maxFrameMsP95` lower bound.
- Thermal severity depth, soak protocol, cross-device matrix (audit Phase 3).
- Per-pass GPU timing, `glInvalidateFramebuffer`, pass elimination, precision lint (Phase 4).
- Category-9 gate registry / device scorecards (Phase 5).
- Draco decoding, distance LOD, scene streaming (Phase 6).
- The measure-once startup probe (deferred on LAT grounds, §4.2).
- Buffer-starvation attribution (D13 second half); `Phase0Telemetry.resetSession()` callers.
- Any Category 8 render contract change; any change making the frame signal FPT or GPU time.
