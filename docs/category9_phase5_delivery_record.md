# Xelvic Category 9 — Phase 5 Delivery Record

- **Date:** 2026-12-21
- **Scope:** `category9_snap7_performance_audit.md` §9 **Phase 5** and §10, delivered as
  `docs/category9_phase5_implementation_plan.md` P5.0–P5.6.
- **Status:** **Headless half delivered; device half not run.** No device capture was taken, no
  per-device scorecard was published, and no hardware gate is claimed as verified. No full JVM
  suite was executed in the P5.6 pass; focused Python tool tests were run.
- **Preserved contracts:** Phase 0 five decisions; Category 8 R0–R7 formats/MSAA/TAA/OIT and the
  128 MB RT contract; D4 single-plan, D5 spring rebase, D6 planes, D7 warm-up; 15 Hz tracker floor
  / 30 Hz ceiling; Phase 3 resource-release and BUG-01 safeguards; Phase 4 rendering/invalidation
  contracts; `xfilter/3`; Category-8 `DeviceGoldenGates` untouched. No engine runtime change was
  made in Phase 5.
- **Not fixed:** every bug and deferred item below remains tracked, not repaired.

## Delivered workstreams

| Item | Delivery | Primary artefacts |
|---|---|---|
| **P5.0** | Evidence contract: device class, SoC/RAM/cores, pinned conditions, build identity, scoreability/`UNSCORED` legacy handling, `bundle.json` | `tools/capture_device_evidence.py`, `tools/test_capture_device_evidence.py` |
| **P5.1** | Precondition recording, optional timed input script, ordered matrix runner (coldstart → steady → recovery → warm steady → [display30] → soak), class interleave refusal, pin restore | `tools/capture_device_evidence.py`, `tools/run_phase5_matrix.py`, `tools/test_run_phase5_matrix.py` |
| **P5.2** | Separate Category-9 gate registry (12 gates), canonical IDs/thresholds JSON, Kotlin/Python structural cross-checks, Category-8 registry untouched | `Category9GoldenGates.kt`, `tools/category9_gate_ids.json`, `Category9DeviceGoldenGateUnitTest.kt`, `tools/test_category9_gate_registry.py` |
| **P5.3** | Headless scorecard evaluator: PASS/FAIL/NOT RUN/BLOCKED, legacy UNSCORED, partial runs, trace metric input, baseline PASS→non-PASS and >10% frame regression failure | `tools/category9_scorecard.py`, `tools/test_category9_scorecard.py` |
| **P5.4** | Per-device publication format: conditions block, run matrix, measured-vs-criterion gate table, limits, unresolved block, publication README | `tools/category9_scorecard.py`, `docs/device_scorecards/README.md` |
| **P5.5** | CI wired for Python tool tests, scorecard fixtures and gate-registry validation; existing checks preserved; full Gradle suite explicitly unfiltered | `.github/workflows/ci.yml` |
| **P5.6** | Backlog reconciliation in scorecard: BUG-01–09 (BUG-07/08 explicitly no repository record), known BUG-09 test failures, deferred features, hardware prerequisites and outstanding gates, delivery record | `tools/category9_scorecard.py`, `tools/test_category9_scorecard.py`, this record |

## Backlog and gap reconciliation

The scorecard now emits structured `unresolved_bugs`, `known_test_failures`,
`deferred_features`, `outstanding_hardware_gates` and `hardware_validation`, plus matching
Markdown sections. Each unresolved item carries its current status, Phase-5 treatment and any
affected canonical gate.

- **Known BUG-09 test failures:** `com.example.Category9Bug09CameraTransformUnitTest` has **4
  known failures** caused by the temporary pre-BUG-09 device A/B baseline in `CameraInputSurface.kt`
  (commit `19d34e2`, documented in `docs/category9_phase4_implementation_plan.md`). These remain
  visible: CI runs the full Gradle layer with no filter, exclusion or `continue-on-error`.
- **BUG-07 / BUG-08:** no repository bug document, code reference or backlog entry exists; the
  scorecard records them explicitly as `not_applicable` (no current backlog record) rather than
  silently omitting them.
- **Deferred:** S2-1 default analysis floor 320, P98 Step 5 preview flag, P4.6b opt-in beauty
  occlusion gate, and partial named-target RT trim/accounting.
- **Outstanding hardware gates / prerequisites:** Category 8 device verification (`C9-AA-SHED`),
  instrumentation-off build D2/D11/D12 (`C9-INSTR-OVERHEAD`), pending-buffer signal
  (`C9-PENDING-BUFFER`), D6 30 Hz pin, D9 reclaim, D10 thermal knee, P4.2 RenderDoc, R6 ASTC parity
  and P4.6a overdraw.
- **Gate effects preserved:** `NOT RUN` and `BLOCKED` are never promoted to `PASS`; `C9-AA-SHED`
  stays `BLOCKED` until its prerequisite is explicitly satisfied.

## Verification performed

| Check | Result |
|---|---|
| `python -m unittest tools.test_category9_scorecard` | **20/20 passed** (includes P5.6 backlog, BUG-09 failure record and hardware-prerequisite tests) |
| `python -m unittest tools.test_category9_gate_registry` | **5/5 passed** |
| `python -m unittest discover -s tools -p "test_*.py"` | **76 tests passed** (focused tool suite) |
| `python tools/check_hardcoding.py` | **PASSED** |
| Focused Gradle `Category9DeviceGoldenGateUnitTest` (P5.2) | **8/8 passed** (run in P5.3 pass after threshold sync) |
| Workflow YAML parse (P5.5) | **OK** |
| Full Gradle suite / device runs | **Not run in this pass**; known BUG-09 failures retained unmasked |

## Not claimed

No device gate is verified, no scorecard is published under `docs/device_scorecards/`, no
threshold is called calibrated, and no bug listed above is fixed. Legacy `device_evidence/20261212-*`
sets remain historical and unscored.
