# Xelvic Category 9 — Phase 2 Verification Record (P2.5)

- **Date:** 2026-12-15
- **Scope:** the P2.5 verification gate for `category9_phase2_implementation_plan.md` (rev. 3). This is
  a record of what was **executed**, what it proves, and what it cannot prove headless. It is not a
  device acceptance document — no device was attached and nothing below is device evidence.
- **Baseline:** 581 tests, 0 failures (`app/build/test-results/testDebugUnitTest`).
- **Result:** **678 tests, 0 failures** (77 test classes), `assembleDebug` OK,
  `check_hardcoding.py` PASSED, 15/15 bundled packages pass `tools/validate_package.py`.

## 1. What was delivered, by phase

| Phase | Delivered |
|---|---|
| P2.1 | Typed `budgets` contract (11 keys), immutable `CompiledBudgets`, parser, nested allow-list, range checks, compiler + legacy-adapter carriage, `ValidationResult.warnings`. Zero enforcement. |
| P2.2 | Static content enforcement: directory-total bytes, texture dimensions, distinct-asset geometry (`GlbCensus`), unsupported-extension rejection, duplicate asset ids, the F2 node-capacity fix (one constant + validation + render bound + once-per-package diagnostic), the bundled-path check, and the standalone validator mirror. |
| P2.3 | Two-stage capability: `DeviceProfile` GL probe, one-way ceiling refinement, `maxAttainableTier`, ceiling-aware promotion/`isAtMaxQuality`, HUD ceiling wording, named content-floor cap. |
| P2.4 | Cadence-aware frame budget + headroom, fresh-and-narrow display-capped suppression, Lens/reset isolation, allocation-aware `RtMemoryBudget` at the live viewport (telemetry only), and warning propagation to every entry point. |

## 2. Plan §6.1 — where each assertion lives

| Area | Assertion | Test class / method |
|---|---|---|
| Schema | every key round-trips; unknown nested key fails `xfilter/3`, warns on legacy | `Category9Phase2BudgetContractUnitTest` — `allElevenKeysRoundTrip…`, `anUnknownNestedKeyFailsClosed…` |
| P2.1 purity | all 15 bundled manifests have identical `isValid` with and without `budgets` | `…BudgetContractUnitTest.everyBundledManifestValidatesExactlyAsItDidBeforeBudgetsWereRead` |
| Declaration wellformedness | negative/zero/non-numeric/above-cap fail with `budget.*` | `…BudgetContractUnitTest.typeAndRangeDefects…`, `aDeclarationAboveTheCorrespondingEngineCap…` |
| Cap independence | content above `MAX_TRIANGLES` warns **whether or not** a budget is declared | `…BudgetEnforcementUnitTest.contentAboveTheTriangleCapWarns…` |
| Declared-exceeded | `maxNodes: 4` on 5 nodes; `maxTriangles: 1000` on a 3,000-triangle GLB | `…BudgetEnforcementUnitTest.declaredNodeBehavior…`, `aDeclaredTriangleCeilingReportsTheMeasuredCount` |
| Node capacity (F2) | 65-node manifest rejected; 65-node effect renders without throwing; diagnostic logged **once** | `…BudgetEnforcementUnitTest.aManifestAboveTheCapacity…`, `aLongEffectRendersWithoutThrowing`; `Category9Phase2VerificationUnitTest.theCapacityDiagnosticIsEmittedOncePerPackage` |
| Duplicate ids | duplicate id fails; duplicate path passes and is charged once | `…BudgetEnforcementUnitTest.duplicateAssetIds…`, `aDuplicatePathIsChargedOnce…` |
| Package bytes | undeclared file counts; 8 MB default warns; three declaring packages pass | `…BudgetEnforcementUnitTest.anUndeclaredFileStillCounts…`, `aPackageWithNoDeclarationAboveTheDefault…`, `everyBundledPackagePassesTheContentBudgetCheck` |
| Unsupported extension | Draco rejected by name, never counted as 0 | `…BudgetEnforcementUnitTest.aRequiredUnsupportedExtensionIsRejected…` |
| Triangle semantics | LOD set counted per distinct asset; reuse counted once; per-tier report | `…BudgetEnforcementUnitTest.threeLods…`, `aReusedAsset…`, `anInvertedLodChainIsReported` |
| Texture dim | above the declared dimension is an error; above the engine cap warns | `…BudgetEnforcementUnitTest.aTextureAboveTheDeclaredDimension…`, `aTextureAboveTheEngineCapWarns…` |
| RT accounting (F4/F5) | comparison uses `estimate(viewport=…)`; scene terms shrink; ping-pong count-capped; AA/OIT resolution lowers it | `…RuntimeArbitrationUnitTest.sceneDerivedTermsShrinkWithTheViewport`, `thePostPingPongTermIsCountCappedNotLinear`, `runtimeAaAndOitResolutionLowerTheEstimate` |
| Bundled path | budget check runs for a directory package | `…BudgetEnforcementUnitTest.everyBundledPackagePassesTheContentBudgetCheck` (see gap 7.2 for the loop-level half) |
| Capability | `LOW` ⇒ ceiling B; `UNKNOWN`/null ⇒ identical; three pre-existing ceiling tests unmodified | `Category9Phase2DeviceCapabilityUnitTest` (all), `withoutAProfile…` |
| Ceiling trap | promotion stops at B; `isAtMaxQuality` agrees; HUD says ceiling | `…DeviceCapabilityUnitTest.promotionStopsAtTheCeiling…`, `theHudNamesTheCeiling…` |
| Frame bounds (F3) | declared-16/60 Hz; declared-20/30 Hz; defaults byte-identical; `HEADROOM < MAX` in 42 combinations | `…RuntimeArbitrationUnitTest.a16msTarget…`, `a20msTargetOnA30HzPanel…`, `theLadderInvariantHolds…` |
| Display-capped | suppresses frame-p95 only; thermal and memory still demote; stale/negative/threshold cases | `…RuntimeArbitrationUnitTest.suppressionNeverBlocksThermal…`, `…MemoryPressure…`, `aVerdictThatIsNotFresh…`, `suppressionNeverHidesAnOverloadSlowerThanThePanelPeriod` |
| Plan stability | epoch unchanged by a budget change; config equality | `…RuntimeArbitrationUnitTest.changingTheFrameTargetDoesNotMintAQualityPlanEpoch` |
| Zero-regression | compiled render contract identical with and without `budgets`, all 15 packages | `Category9Phase2VerificationUnitTest.everyBundledPackageCompilesToTheSameRenderContract…`; the Category 8 render baseline (`Category8R0ContractLockUnitTest`) passes unchanged |

## 3. Plan §6.2 — corpus gate

Executed on 2026-12-15, before any promotion of an Axis-1 WARN:

```
python tools/validate_package.py app/src/main/assets/filters/<each>   -> 15/15 pass, 0 warnings
python tools/check_hardcoding.py app/src/main/java/com/example/engine -> PASSED
```

The standalone validator now mirrors the engine's contract (nested allow-list, ranges, directory-total
rule, duplicate ids). Two pre-existing defects were fixed in P2.2 so the gate is usable at all: it
rejected `uri`-spelled assets (the three xfilter/3 packages use `uri`) and its post-effect allow-list
had three entries where `PostRenderer` implements twelve.

## 4. Plan §9 — acceptance scorecard status

| Criterion | Status | Evidence |
|---|---|---|
| P2.1 keys parse/round-trip/reject; unknown nested key fails; extension touches 0 call sites | **Met** | §2 table, contract tests |
| P2.1 corpus `isValid` identical | **Met** | equivalence test |
| P2.2 axes verified independently | **Met** | cap-independence and declaration tests |
| P2.2 package bytes / duplicate ids / paths | **Met** | enforcement tests |
| P2.2 triangle semantics; Draco rejected | **Met** | enforcement tests |
| P2.2 65-node rejection **and** no-throw render + one log | **Met** | enforcement + verification tests |
| P2.2 bundled-directory budget check | **Met** at the check; loop behaviour inherited (gap 7.2) | — |
| P2.3 `LOW` ⇒ ceiling B, promotion stops, `isAtMaxQuality` agrees | **Met** | capability tests |
| P2.3 `UNKNOWN` ⇒ identical; three ceiling assertions unmodified | **Met** | capability tests |
| P2.3 startup probe recorded deferred, no code | **Met** | `DeviceProfile` KDoc; plan §4.2 |
| P2.4 frame-bound properties for both cases | **Met** | runtime arbitration tests |
| P2.4 `DISPLAY_CAPPED` suppresses frame-p95 only | **Met** | suppression tests |
| P2.4 no declaration ⇒ thresholds byte-identical; survive reset/Lens; no epoch churn | **Met** | runtime arbitration tests |
| P2.4 RT comparison re-estimated, not scaled; telemetry only | **Met** (with the caveat in 7.3) | RT tests |
| P2.5 full suite green; hardcoding PASSED; golden unchanged | **Met** | this record, §1 and §2 |
| P2.5 §6.3 restated | **Met** | §6 |

## 5. Budget readers (the "no runtime path reads a budget" property, current state)

`grep -rn "\.budgets" app/src/main/java` yields exactly three consumers, all deliberate:

| Site | Reads | Purpose |
|---|---|---|
| `PackageValidator` | every declared ceiling | declaration and content enforcement |
| `PerformanceGovernor.publishQualityPlan` | `maxFrameMsP95` | P2.4 frame policy |
| `XelvicGlSurfaceView.refreshRtBudgetTelemetry` | `maxRenderTargetBytes` | P2.4 telemetry only |

No render pass, pass graph, tier policy or capture path reads a budget. (The plan's P2.1-purity row
was scoped to "after P2.1 alone"; P2.4 added the two readers above by design.)

## 6. Plan §6.3 — what this gate does **not** verify

Green means the *policy* is consistent. None of the following is proven by any test here:

| Item | Why |
|---|---|
| `maxActivationMs` enforcement | W10/W11 ran only partially (2026-12-12 evidence); `latMs` produces values but they time selection → submit, not a cold activation. D4 remains unmeasured. |
| `maxResidentRamMb` / resident RAM | No Lens-attributable measurement exists by construction; D8 still fails at 252.4–277.9 MB with 69.1 % unattributed. Never enforced. |
| Total engine GPU memory | No accounting covers model/texture uploads, MSAA RBOs, TAA history or OIT layers; not declarable. |
| `maxFrameMsP95` on-device truth | The frame signal is a vsync-derived interval; the threshold is policy and its correctness needs Phase 3. |
| Display-capped suppression on hardware | Requires pinning a device to 30 Hz; possible on the reference device (`primaryRefreshRateRange=[30 60]`), never run. |
| The GL renderer probe and its classification | No device attached; `GL_RENDERER` strings from real hardware have never been classified by this table. |
| RT report at a real surface size | The re-estimate is exercised headless at synthetic viewports; it has never run against a real `onSurfaceChanged`. |
| Draw-call accuracy | Derived estimate; advisory only. |
| Any ceiling change on real hardware | Needs a classified weak GPU; no device attached. |
| D13 buffer-starvation blindness | `dequeueBuffer` is excluded from `cpuFrameMs` (W2) and no verdict consumes it. Unchanged. |

## 7. Deviations and gaps in this verification

1. **P2.4 telemetry placement.** The binding frame budget is on the HUD summary line, not appended to
   `lastTransitionReason`: those strings are pinned exactly by `GovernorWarmupAndFloorUnitTest` and the
   CSV dump, and rewriting a diagnostic vocabulary to carry one number is not worth it.
2. **Bundled-path loop behaviour is structural, not end-to-end.** `FilterRepository.initialize` runs the
   budget check and `continue`s on failure, inside the pre-existing per-package `try/catch`; that the
   loop survives a bad package is inherited, not independently tested, because injecting a broken
   directory package is blocked by the asset-stale-directory cleanup.
3. **The plan's "identical bytes for a declared named RT across viewports" is false for the real
   allocation model.** A named target is allocated at its own `resolutionScale` of the render size, so
   it scales with the viewport. The verification asserts the true properties instead (scene terms
   shrink, 0.5-scale target is a quarter, ping-pong is capped at four, AA/OIT resolution lowers the
   estimate) and the RT comparison stays telemetry.
4. **The live RT report uses the declared AA/OIT model.** `Model.resolved(...)` exists and is tested for
   the demoted case, but the surface's live resolved samples are not wired into the report.
5. **Suppression is unexercised when cadence is matched**, by construction: the §5.1 clamps make
   `effectiveMax ≥ cadence × 1.10 > cadence × 1.05`, so a display-capped window can only reach
   suppression through a stale-governor-cadence transition. The tests drive that transition explicitly.
6. **No device acceptance is claimed anywhere in Phase 2.**