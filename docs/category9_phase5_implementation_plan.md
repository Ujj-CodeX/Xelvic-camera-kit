# Xelvic Category 9 — Phase 5 Implementation Plan
## Category-9 QA Harness, Device Gate Registry & Per-Device Scorecards

- **Date:** 2026-12-21
- **Authoritative scope:** `category9_snap7_performance_audit.md` §9 **Phase 5** and §10, reconciled against the current tree and the Phase 0–4 delivery records.
- **Status:** **Planning only.** No source file was modified and no test was executed in producing this plan. Every device gate below remains **unrun**; nothing here is a device claim.
- **Preserved contracts:** the Phase 0 five decisions (landmark contract, `head_center`, fail-closed anchors, `eyeLine`, `softLight`); Category 8 R0–R7 formats, pass order, MSAA/TAA/OIT, the 128 MB RT contract and the R0 compiled baseline; D4 single-plan publication, D5 spring rebase, D6 planes, D7 resource-aware warm-up; the 15 Hz tracker floor / 30 Hz ceiling; the rule that visual quality is never demoted by tracker age/cost alone; Phase 0 telemetry ownership; Phase 3 thermal/resource-release and BUG-01 GL-thread/context-generation safeguards; Phase 4 invalidation, pass-usage, precision-lint, mipmap/ASTC, face-mask guidance and beauty-coverage contracts; `xfilter/3` strict-field compatibility; and the existing `DeviceGoldenGates` registry and its exact-ID test.
- **Non-goal:** fixing any unresolved bug or deferred gap (§7). Phase 5 observes, scores and gates; it does not change engine behaviour.

---

## 0. Reconciliation: Phase 5 requirements vs the current tree

### 0.1 What Phase 5 actually requires

From audit §9 Phase 5, with §10 acceptance:

1. **Repeatable, scripted device scenario** across the three device classes with the §10.3 fixed conditions and t = 0/2/5/8/10 min soak captures.
2. **Category-9 gate set in the device-gate registry**: LAT, frame p95 by device class, resident RAM, RT bytes, thermal knee, no-oscillation, AA-shed proof, analysis-size-shed proof (plus the §10.3 soak / reclaim / pending-buffer clauses).
3. **CI wiring for the headless half** with zero device.
4. **Published per-device scorecards**; a regression in any gate fails the run.

### 0.2 Current state and gaps

| Requirement | Current state | Gap → workstream |
|---|---|---|
| Scripted device scenario | `tools/capture_device_evidence.py` already provides `coldstart`, `steady`, `recovery`, `soak` (`:83-87`), the soak segments `0/120/300/480/600 s`, `meta.json` (`:327-364`), Perfetto/Logcat overlap, SurfaceFlinger latency and meminfo snapshots. Phase 3 delivered `tools/analyze_soak.py` (`--scenario soak`). | `meta.json` records model/SDK/battery/window but **not device class, pinned conditions (brightness, auto-brightness, refresh, airplane, charging, cold/warm start) or build commit**. No matrix runner; no scripted input/motion control. Existing `device_evidence/20261212-*` sets predate Phase 1–4 fixes and lack class/conditions, so they are **historical evidence and must not be scored** as Phase-5 gates. → **P5.0/P5.1** |
| Gate registry | `DeviceGoldenGates` is **Category-8-only** (`Phase` enum R2_1–R7; `DeviceGoldenGates.kt:11-253`), and `Category8DeviceGoldenGateUnitTest.kt:30-78` pins its exact ID list and requires every phase to have a gate. | Adding Category-9 phases to `DeviceGoldenGates.Phase` breaks the pinned Category-8 contract. Add a **separate** `Category9GoldenGates` registry; leave `DeviceGoldenGates` byte-for-byte unchanged. → **P5.2** |
| Headless gate proofs | AA/OIT live wiring (`GovernorLivePathAaUnitTest`), OIT-step order, analysis-floor reachability at a configured floor (`GovernorPhase1ClosureUnitTest:165-206`), reset, RT trim, borderline non-oscillation (`GovernorAndLightingE1UnitTest:253`), Phase 0 timers/availability (`Category9Phase0InstrumentationUnitTest`), Phase 2/3/4 suites and `tools/test_*.py` exist. | They are **not linked to any gate registry** and the Python tool tests are **not run in CI** (`.github/workflows/ci.yml:33-47` runs only 5 package validators, `check_hardcoding.py`, and Gradle tests). → **P5.2/P5.5** |
| Device gate evaluation | `analyze_soak.py:166-258` evaluates only `D8` (RAM), `D9` (reclaim), `D10` (thermal transition) and `D14` (soak p99) from a soak directory, with honest `NOT RUN`. | No evaluator for `coldstart`/`steady`/`recovery`; no LAT, frame-p95-by-class, RT-bytes, oscillation, AA-shed or analysis-shed evaluation; no bundle spanning the run matrix; no PASS/FAIL exit code. → **P5.3** |
| Per-device scorecards | A soak produces `baseline.json`/`baseline.md` in the run directory. | No per-device-class scorecard format, publication location, device key, build identity, or baseline-regression comparison. → **P5.4** |
| CI headless half | Gradle runs all JVM tests; Python tool tests are not invoked. | Add Python tool tests + scorecard fixture tests to CI; no `adb`, no device, no Perfetto dependency. → **P5.5** |

### 0.3 Reconciliation corrections carried forward

- **Analysis floor (audit S2-1):** the floor is now a distinct configurable constant (`PerformanceGovernor.kt:114-135`); 256/224 are reachable when configured lower, but the **default remains 320 deliberately**, pending Phase-0 calibration. C9-ANALYSIS-SHED therefore proves the configured-floor path, not below-320 at default.
- **Pending-buffer oscillation:** the engine deliberately reports it `UNAVAILABLE` because `GLSurfaceView` exposes no buffer-queue depth (`FramePacingMonitor.kt:15-16`; `Category9Phase0InstrumentationUnitTest:309`). Its gate can never be `PASS` today.
- **D9 reclaim counters:** unreadable on the MIUI reference device (`category9_device_validation_procedure.md` §6.3); `NOT RUN`, never `PASS`.
- **D2/D11/D12 instrumentation on/off:** no instrumentation-off build exists (`category9_device_validation_procedure.md` §6.1); `BLOCKED`.
- **D4/LAT:** a cold-start capture exists from `device_2_test`, but LAT was never measurable there (evidence audit C6); a fresh coldstart is required.
- **Category 8 device verification is outstanding** and remains a prerequisite for the AA/OIT device gates (audit §10.4).
- **Phase 1–4 device gates remain outstanding**; Phase 5 provides their registry/scorecard home, it does not close them.

---

## 1. Scope, workstreams and invariants

### 1.1 Workstreams

| Item | Deliverable |
|---|---|
| **P5.0** | Evidence contract: device class, pinned conditions, build identity, run-bundle manifest, status vocabulary |
| **P5.1** | Extend the scripted capture scenario + matrix runner (no engine change) |
| **P5.2** | `Category9GoldenGates` registry + structural test (Category 8 registry untouched) |
| **P5.3** | Headless scorecard evaluator reusing `analyze_soak.py` parsing + synthetic fixtures |
| **P5.4** | Per-device-class scorecard publication format and regression baseline |
| **P5.5** | CI wiring for the headless half (zero device) |
| **P5.6** | Unresolved-bug/gap tracking in the scorecard (no fixes) |

### 1.2 Invariants

1. **No runtime behaviour change.** No edits to `PerformanceGovernor`, `ThermalMonitor`, `RenderGraph`, `CompositionSurface`, `CameraSession`, `PostRenderer`, `RtPool`, package schema or assets. The only production-tree addition is a pure-data gate registry class with no call sites in the render loop.
2. **Category 8 registry untouched.** `DeviceGoldenGates.kt` and `Category8DeviceGoldenGateUnitTest.kt` are not modified; Category 9 gets its own object, IDs and validation.
3. **Honest statuses.** Every gate returns exactly one of `PASS`, `FAIL`, `NOT RUN`, `BLOCKED`. An unavailable platform signal, a missing capture, an unverified condition set or an absent device class is never `PASS`.
4. **No threshold is called calibrated** before a device run. Class thresholds in §3 are the audit's acceptance criteria; the first scorecard records the measured baseline that later runs are compared against.
5. **No engine claim from CI.** CI proves registry structure, tool behaviour and fixture regressions only.
6. **Device classes are never interleaved** and each run records its class (§10.3).

---

## 2. P5.0 — Evidence contract

**Deliverables.**

- Extend `tools/capture_device_evidence.py` `write_meta` (`:327-364`) with:
  - `device_class`: `entry | mid | flagship` — required for a scoreable run; a missing class yields an `UNSCORED` bundle, not a scorecard.
  - `device`: existing model/fingerprint/sdk/wm_size/battery plus SoC (`ro.soc.model` where present), RAM (`/proc/meminfo` total), core count.
  - `conditions`: screen brightness + auto-brightness mode, min/peak refresh, airplane mode, battery level/charging, `dumpsys thermalservice` start state, cold-vs-warm start label.
  - `build`: APK SHA-256, APK mtime (existing), and `git rev-parse HEAD` when the repo is available; the capture tool records **what is present**, it does not invent a commit.
- Define a **run bundle** as one directory containing `bundle.json` (device key = class + model + fingerprint prefix; build identity; ordered scenario directory names; conditions summary; limitations) and the constituent scenario directories produced by existing scenarios.
- Keep `meta.json` backward-compatible: old directories simply lack the new keys and are reported as `UNSCORED (legacy evidence)`.

**Acceptance.**
- New runs write and self-check all fields; a missing field is explicit, never defaulted to a passing value.
- `tools/test_capture_device_evidence.py` covers complete-meta and missing-condition cases.

---

## 3. P5.1 — Repeatable scripted device scenario

**Deliverables.**

- Keep the four existing scenarios unchanged in behaviour; add:
  - `--device-class` (above) and condition capture in `coldstart`, `steady`, `recovery` and `soak`.
  - **Precondition recording, not silent fixing:** the tool records the values from `category9_device_validation_procedure.md` §2.1; the scorecard marks any unpinned condition as a limitation and withholds `PASS` for gates that require pinned conditions.
  - **Matrix runner** `tools/run_phase5_matrix.py`: executes the documented order per device class — `coldstart` → `steady` → `recovery` → warm `steady` → optional `display30` → `soak` — writing a bundle manifest. It refuses to interleave classes and never treats a failed step as success.
  - **Scripted input (optional):** `--input-script <file>` replaying timed key events/taps/swipes to remove UI idle-gap variance. The camera scene itself cannot be scripted from `adb`; the bundle records `scene_control=limited` so frame comparisons remain qualified.
- No new adb-only assumptions: every scenario keeps its existing device-presence, installed-package, trace-validity and telemetry-presence guards.

**Acceptance.**
- A bundle produced by the matrix runner (on a device, later) has complete meta, ordered manifests and every scenario directory present.
- Headless tests cover the manifest/manifest-validation half with no device.

**Limitations recorded, not papered over.** Deterministic camera motion is not available in-repo; `C9-FRAME-P95` records the scene limitation. The soak window is 10 minutes of capture (`0/2/5/8/10 min`), not the reference's 45–50 min drift; the audit's gate is the 10-minute p99 tolerance.

---

## 4. P5.2 — `Category9GoldenGates` registry

**Design.**

- New object `com.example.engine.debug.Category9GoldenGates` holding:
  - `Gate(id, group, requirement, passCriteria, automation, sourceScenario, ciTests, deviceChecks, prerequisites)`.
  - `Automation { HEADLESS_ONLY, CI_AND_DEVICE, DEVICE_ONLY, BLOCKED }`.
  - `validate()`: unique non-blank IDs, non-blank criteria, every `CI_AND_DEVICE` lists a CI test class, every gate has a ≥1 device check unless `HEADLESS_ONLY`, every group has a gate, every `BLOCKED` gate names its prerequisite.
- A canonical `tools/category9_gate_ids.json` lists IDs + thresholds so the Python scorecard and the Kotlin registry are cross-checked (a JVM test reads the JSON; a Python test reads the same file). Threshold changes are a single-file edit caught by both suites.
- New test `Category9DeviceGoldenGateUnitTest` asserts exact ID list, structural validity, CI test-class existence, and that `DeviceGoldenGates.all` still equals its Category-8 list.

**Gate table.**

| ID | Requirement / pass criteria | Automation | Headless link | Device evidence / blocker |
|---|---|---|---|---|
| **C9-LAT** | Cold-start LAT `< 650 ms`, `latMs` availability `MEASURED` | CI_AND_DEVICE | `Category9Phase0InstrumentationUnitTest` | First `XelvicPhase0 latMs=` after coldstart; not `n/a`/`NOT_ARMED` |
| **C9-FRAME-P95** | Steady p95 `≤ 33 ms` mid, `≤ 16.6 ms` flagship; entry-level min FPS `> 15` (30 FPS target recorded); pinned conditions + scripted input required for `PASS` | CI_AND_DEVICE | `GovernorAndLightingE1UnitTest`, `LatencyProbeUnitTest`, `FrameIntervalEstimatorUnitTest` | 30 s steady capture once per class; trace confirmation is authoritative, in-app report windows are the in-repo fallback |
| **C9-RAM** | `residentRamMb ≤ 150` at steady/soak (D8); PSS decomposition recorded | CI_AND_DEVICE | `Category9Phase0InstrumentationUnitTest`, `tools/test_analyze_soak.py` | `meminfo_*` + telemetry max; `NOT RUN` when resident value is `n/a` |
| **C9-RT-BYTES** | Engine-owned render-target bytes stay within the 128 MB contract at the live viewport; pressure trim reduces temp-pool bytes | CI_AND_DEVICE | `RtMemoryBudgetUnitTest`, `Category9Phase3OwnerTargetsUnitTest`, `GovernorPhase1ClosureUnitTest` | Telemetry `engineOwnedGpuBytes` / owner-target bytes over steady + soak; named-target accounting limitation recorded |
| **C9-THERMAL-KNEE** | Thermal transition attributable (status change precedes frame change); p99 shift at the transition `≤` one vsync (D10) | CI_AND_DEVICE | `Category9Phase3ThermalPolicyUnitTest`, `tools/test_analyze_soak.py` | Needs an observed transition in the capture; otherwise `NOT RUN` |
| **C9-NO-OSCILLATION** | Borderline load settles without oscillation; no demote→promote thrash across a soak | CI_AND_DEVICE | `GovernorAndLightingE1UnitTest:253`, `GovernorWarmupAndFloorUnitTest` | Governor log sequence across steady/soak; counts of Degraded/Promoted recorded |
| **C9-AA-SHED** | Sustained overload disables TAA then MSAA on the **live** path (sample count 1, TAA inactive); OIT step fires before package-tier step | CI_AND_DEVICE | `GovernorLivePathAaUnitTest`, `GovernorPhase1ClosureUnitTest` | **BLOCKED on Category 8 device verification**; then device A/B of shed cost |
| **C9-ANALYSIS-SHED** | With a configured floor below 320, analysis long edge reaches 256 then 224; default floor 320 recorded as deferred | CI_AND_DEVICE | `GovernorPhase1ClosureUnitTest:165-206` | Device log/telemetry analysis-size drop under sustained overload; requires a package/config with the lower floor |
| **C9-SOAK** | 10-minute soak: p99 at t = 10 min within 10 % of t = 0 (D14); segments `0/2/5/8/10` | CI_AND_DEVICE | `tools/test_analyze_soak.py` | soaks per class; in-app window medians, trace confirmation noted |
| **C9-RECLAIM** | No monotonic `kswapd`/direct-reclaim ramp across soak segments (D9) | CI_AND_DEVICE | `tools/test_analyze_soak.py` | `NOT RUN` where `pageScanReclaim` is `UNAVAILABLE` (MIUI reference) |
| **C9-PENDING-BUFFER** | No 1↔2 pending-buffer oscillation (audit §10.3) | BLOCKED | `Category9Phase0InstrumentationUnitTest:309` asserts `UNAVAILABLE` | `BLOCKED`: `GLSurfaceView` exposes no queue depth; never `PASS` |
| **C9-INSTR-OVERHEAD** | Instrumentation on vs off within 2 % CPU p95 (D2/D11), identical golden hash (D12) | BLOCKED | `Category9Phase0InstrumentationUnitTest` (timer/sampler contracts) | `BLOCKED`: no instrumentation-off build; decision required |

> `C9-INSTR-OVERHEAD` is included because the §10.2/§10.4 "what not to claim" rule depends on it; it is a prerequisite gate, not new Phase-5 instrumentation.

---

## 5. P5.3 — Headless scorecard evaluator

**Deliverable:** `tools/category9_scorecard.py` (with `analyze_soak.py` retained and imported, not duplicated in behaviour).

- **Inputs:** a bundle manifest + scenario directories; or one scenario directory for a partial scorecard. Reads `meta.json`, `logcat.txt`, `segments.json`, `meminfo_*`, `thermal_*`, `display.txt` and, when externally produced, trace SQL results. Performs no `adb` call.
- **Evaluation:** applies the canonical gate rules from `category9_gate_ids.json`; emits one status per gate with `reason` and the supporting evidence snippet/values. Missing bundle scenarios yield `NOT RUN`; missing platform signal yields `NOT RUN (UNAVAILABLE)`; known prerequisites (Category 8 device verification, no off-build) yield `BLOCKED`.
- **Sources:** frame percentiles come from the in-app `XelvicPhase0` windows by default; the report records `source=report_window` and the existing limitation ("not trace-processor output"). Trace-derived numbers are accepted only as supplied validated inputs, never fabricated.
- **Baseline comparison:** for a device key with a prior published scorecard, fail a gate if it moved `PASS → FAIL`/`NOT RUN`, or if a measured frame metric regresses more than 10 % against that device's first recorded baseline (same tolerance as the soak gate; override in rules JSON only with a recorded decision).
- **CLI:** `--bundle`, `--out`, `--baseline`; exit `0` only when no gate is `FAIL`; exit non-zero on any regression. `FAIL` is distinct from `NOT RUN`/`BLOCKED` so an unmeasured gate is visible, never hidden.

**Acceptance.**
- Synthetic fixtures cover: all-PASS bundle; LAT fail; soak p99 fail; missing thermal transition (`NOT RUN`); MIUI reclaim (`NOT RUN`); pending-buffer (`BLOCKED`); legacy meta (`UNSCORED`); baseline regression (`FAIL`, nonzero exit).
- Reuses and preserves all existing `test_analyze_soak.py` assertions.

---

## 6. P5.4 — Per-device-class scorecards

**Deliverable:** `tools/render_scorecard_md` behaviour inside `category9_scorecard.py` producing `scorecard.json` + `scorecard.md`, plus a checked-in publication folder `docs/device_scorecards/` (empty except `README.md` until device runs exist).

Required scorecard header, so a green line cannot be over-read:

- Device key (class, model, fingerprint prefix), build identity (APK hash, commit if recorded), date.
- Conditions block (pinned values read from meta; any missing condition flagged).
- Run matrix list (which scenarios exist; which were not run).
- Gate table: ID, status, measured value vs criterion, evidence reference, reason for `NOT RUN`/`BLOCKED`.
- Limitations: report-window frame source, limited scene control, named-target RT accounting, soak window 10 min, and the §10.4 cautions.
- Unresolved-bugs block (§7).

**Acceptance.**
- A device bundle produces one scorecard per device class; three classes are published only after all three runs exist. No scorecard is created in this plan's headless phase, and the legacy 2026-12-12 sets stay labelled historical.

---

## 7. P5.5 — CI wiring (headless half, zero device)

**Changes to `.github/workflows/ci.yml`:**

1. Add a Python step running all tool tests: `python -m unittest discover -s tools -p "test_*.py"` (currently `test_capture_device_evidence.py`, `test_analyze_soak.py`, plus new `test_category9_scorecard.py`).
2. Add a scorecard fixture check: `python tools/category9_scorecard.py --self-test` (or fixture invocation) covering PASS/FAIL/NOT RUN/BLOCKED and nonzero exit on regression.
3. Keep the existing Gradle step; it runs the new `Category9DeviceGoldenGateUnitTest` and every existing headless governor/tooling test. No device, no `adb`, no Perfetto, no trace processor in CI.
4. Keep `validate_package.py` and `check_hardcoding.py` steps unchanged; new tooling must satisfy `check_hardcoding.py`.

**Acceptance.**
- A clean checkout runs the full headless half with zero device; a deliberately broken fixture gate fails CI; a broken registry (missing CI class/duplicate ID) fails Gradle.

---

## 8. P5.6 — Unresolved bugs and deferred gaps (tracked, not fixed)

| Item | Current status | Phase-5 treatment |
|---|---|---|
| **BUG-01** black screen after background/foreground | Fix in tree, headless tested; device acceptance pending | Release blocker note on every scorecard; device runs tagged to the fix build |
| **BUG-02** beauty heavy on low-end | P4.1 half/quarter beauty in tree (defaults/opt-in as recorded); device A/B pending | P4.8 A/B remains a Phase-4/5 device gate; no code change |
| **BUG-03** eyewear clipping | `0.39 FW` package calibration in tree; device visual acceptance pending | Recorded as pending in scorecard; not re-calibrated |
| **BUG-04** eyewear jitter/stability | Rigid anchor + opt-in adaptive damping in tree; device acceptance pending | Tracked; opt-in status unchanged |
| **BUG-05** scaled post corruption | Headless fix in tree; device verification outstanding | Tracked; part of BUG-02 A/B device check |
| **BUG-06** still capture displacement / tracking latency | Headless fixes in tree; device acceptance pending | Tracked; still/photo parity remains Category 8 device-gate scope |
| **BUG-09** camera transform / lens switch | Headless fixes in tree; real CameraX/HAL device acceptance outstanding | Tracked; recovery/steady runs record lens-switch behavior |
| **S2-1 default analysis floor 320** | Floor separated; 256/224 reachable only when configured lower; default deferred pending Phase-0 calibration | `C9-ANALYSIS-SHED` proves configured floor; default-below-320 is **not claimed** |
| **P98 Step 5 preview quality reduced** | HUD flag only, no render consumer (deferred) | Recorded as known gap; not a Phase-5 gate |
| **RT trim / accounting** | Temp-pool trim; named targets and full RT byte accounting limitations | `C9-RT-BYTES` records measured owner bytes and the limitation; no trim change |
| **Category 8 device verification** | Outstanding | Blocks `C9-AA-SHED` device half and OIT cost claims |
| **D2/D11/D12 instrumentation off** | No off-build | `C9-INSTR-OVERHEAD` = `BLOCKED` |
| **D3 disjoint handling** | Needs induced GPU clock change | Not a pass/fail gate; scorecard records `disjointDiscards` where measured and "not exercised" |
| **D6 display-capped** | 30 Hz pin never run | Optional `display30` scenario recorded; absence is a limitation, not `PASS` |
| **D9 reclaim** | `UNAVAILABLE` on MIUI reference | `NOT RUN`, requires a device with readable counters |
| **D10 thermal knee** | No induced thermal transition | `NOT RUN` unless a transition occurs in the capture |
| **C9-PENDING-BUFFER** | No queue-depth signal | `BLOCKED` |
| **Scripted camera motion** | No deterministic camera source | Frame gates record limited scene control; scripted UI input only |

No item in this table is in scope for a fix in Phase 5. Each device run's scorecard lists the open items that apply to that build/device.

---

## 9. Verification mapping and acceptance

| Phase-5 acceptance clause | Headless (CI, zero device) | Device (later, scorecard) |
|---|---|---|
| Gate registry validates structurally | `Category9DeviceGoldenGateUnitTest`: IDs, fields, CI class existence, Category-8 registry untouched | — |
| Headless half runs in CI | New CI steps: tool unittest discovery + scorecard self-test + existing Gradle suite | — |
| Device half produces a scorecard per class | Fixture-driven generator tests only | Matrix bundle → `scorecard.json/md` per class under pinned conditions |
| A regression in any gate fails the run | Fixture regression returns nonzero and fails CI | Scorecard vs same-device baseline exits nonzero on deterioration |
| No unmeasured claim | `NOT RUN`/`BLOCKED` fixtures assert non-PASS | Unavailable signals and missing prerequisites stay `NOT RUN`/`BLOCKED` |

**What must not be claimed after Phase 5 lands:** any device gate `PASS` without a real bundle; LAT/RAM/RT/frame numbers from the legacy 2026-12-12 sets; analysis resolution below 320 at default config; pending-buffer oscillation as verified; D2/D11/D12 overhead; thermal knee without a transition; D9 on a device where `/proc/vmstat` is unreadable; Category-8 AA/OIT device behaviour; and any acceptance for BUG-01–06/09. Reference FPS/precision magnitudes remain directional only (audit §10.4).

---

## 10. File impact and sequencing

| Path | Action |
|---|---|
| `app/src/main/java/com/example/engine/debug/Category9GoldenGates.kt` | **New** pure-data registry (no render-loop call sites) |
| `app/src/test/java/com/example/Category9DeviceGoldenGateUnitTest.kt` | **New** structural/ID/Category-8-preservation tests |
| `tools/category9_gate_ids.json` | **New** canonical IDs + thresholds shared by Kotlin test and Python evaluator |
| `tools/capture_device_evidence.py` | **Modified** meta fields, `--device-class`, optional `--input-script`; scenario behaviour unchanged |
| `tools/run_phase5_matrix.py` | **New** ordered multi-scenario bundle runner |
| `tools/category9_scorecard.py` | **New** evaluator + scorecard renderer (imports `analyze_soak.py`) |
| `tools/test_category9_scorecard.py`, `tools/fixtures/category9/*` | **New** fixtures/tests |
| `.github/workflows/ci.yml` | **Modified** Python tool tests + scorecard self-test steps |
| `docs/device_scorecards/README.md` | **New** publication contract (no scorecards yet) |
| `tools/analyze_soak.py` | **Unchanged** in behaviour; shared functions imported, not duplicated |
| `DeviceGoldenGates.kt`, `Category8DeviceGoldenGateUnitTest.kt` | **Unchanged** |
| Engine runtime files (`PerformanceGovernor`, render, capture, signal, packages, assets) | **Unchanged** |

**Sequence:** P5.0 (evidence contract) → P5.2 (registry + canonical IDs + test) → P5.1 (meta/matrix tooling) → P5.3 (evaluator + fixtures) → P5.4 (scorecard publication format) → P5.5 (CI). Device matrix execution follows only after an actual device session and after the decisions listed in §8; until then all device gates are `NOT RUN` or `BLOCKED`.
