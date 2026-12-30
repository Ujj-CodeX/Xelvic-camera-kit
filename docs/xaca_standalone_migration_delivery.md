# XACA Standalone Migration (A01) — Final Verification Delivery

- **Branch:** `XACA` (uncommitted working tree; no commit or push performed)
- **Date:** 2026-12-30
- **Scope:** Final verification of A01 (standalone XACA migration). No A04 rework, no unrelated changes,
  no hardware/device run.

## 1. Resumed-session fixes (21 failures → 0)

The implementation and test compilation were already complete from the prior session. The remaining
21 JVM failures were resolved as follows:

| Group | Root cause | Resolution |
|---|---|---|
| 17 tests (`Category8R0ContractLockUnitTest` ×2, `GeneralityStep5ConformanceTest` ×5, `Phase0ContractLockUnitTest` ×3, `PostProcessingStep10UnitTest` ×1, `SnapParityAuditFixesUnitTest` ×1, `StillPipelineStep9UnitTest` ×2, `Category9Phase6ReplayHarnessUnitTest` ×2, `ChunkPrimitives2Cf1BeautyUnitTest` ×1) | `round_glasses` legacy assets were absent when the prior run executed (since restored on disk, unchanged and tracked) | Re-ran unchanged; all pass |
| `Category9Phase2BudgetContractUnitTest` ×2 | Old xfilter/3 assumption that removing `budgets` never changes validity/warnings; xfilter/4 now mandates a non-empty typed `budgets` object and experimental variants legitimately emit `xaca.variant.experimental` | Test now applies the exact-equality zero-regression check to xfilter/3 only; for xfilter/4 it asserts the package validates with budgets and fails closed without them with the mandatory-budgets reason. Warning assertion forbids any budget warning and allows only `xaca.variant.experimental:` warnings. Budget validation was not weakened |
| `X5XacaDebugActivationDiagnosticsUnitTest` ×1 | Assertions expected obsolete path names, and the view's planless guard only covered `visualContract != null` effects, so a legacy xfilter/3 planless snapshot activated | Test path assertions reconciled to the actual production strings (`xaca_rejected_non_catalog_package`, `xaca_rejected_missing_plan`). `XelvicGlSurfaceView.applyRuntimeSnapshot` now fails closed on **any** non-null effect without an `ExecutionPlan` (legacy xfilter/3 included), preserving the previous valid snapshot; `fallbackReason=missing_execution_plan` |
| `X5XacaRuntimePerformanceControlsUnitTest` ×1 | Test expected a planless xfilter/4 snapshot to clear control state, but fail-closed rejection preserves the active plan | Test now verifies a rejected planless snapshot preserves the active plan and pinned control state, and explicit Normal (`RuntimeExecutionSnapshot.EMPTY`) clears both |

## 2. Verification results (exact, run once after fixes)

| Check | Command | Result |
|---|---|---|
| Full JVM suite | `gradle :app:testDebugUnitTest --offline` | **BUILD SUCCESSFUL — 1056 tests, 142 classes, 0 failures, 0 errors, 0 skipped** |
| Python tool suite | `python -m unittest discover -s tools -p "test_*.py"` | **OK — 92 tests passed** |
| Hardcoding check | `python tools/check_hardcoding.py` | **PASSED** — zero filter-specific identifiers in engine sources |
| Package validation (all manifests) | `python tools/validate_package.py app/src/main/assets/filters/<each>` | **26/26 valid, 0 failures** |
| XACA contract check | `python tools/xaca_contract_check.py app/src/main/assets/filters/rose_bloom_xaca` | **valid** — 1 warning (`xaca.variant.experimental: variant 'universal'`) |
| Package hygiene | `python tools/package_hygiene.py app/src/main/assets/filters` | **26/26 valid, 23 warnings (`budget.orphanFile` only), 0 failures** |
| Debug build | `gradle :app:assembleDebug --offline` | **BUILD SUCCESSFUL** — `app/build/outputs/apk/debug/app-debug.apk` (148,975,136 bytes) |
| Release compilation | `gradle :app:compileReleaseKotlin --offline` | **BUILD SUCCESSFUL** |

Focused re-runs of all 11 previously failing suites were green before the full-suite run.

## 3. Headless coverage

- `X5A01StandaloneXacaMigrationUnitTest` — exclusive XACA in debug/release (`EXCLUSIVE_XACA_ENABLED == true`, no feature flags, `PlanExecutionMode.PRODUCTION` default); production catalog excludes legacy xfilter/3 and experimental variants and admits certified xfilter/4; no legacy tier fields on compiled effects; Normal works plan-free; planless snapshots fail closed in view, composition surface, render graph and still pipeline.
- `X5XacaDebugActivationDiagnosticsUnitTest` — structured `XacaActivation` diagnostics for legacy rejection, preparing, active, preview and GPU-not-ready rollback transitions.
- `X5XacaRuntimePerformanceControlsUnitTest` — plan-bound runtime control pinning for capture/recording, preservation across rejected planless snapshots, clearing on Normal.
- `Category9Phase2BudgetContractUnitTest` — xfilter/3 zero-regression, xfilter/4 mandatory budgets, budget parsing and warning contract.

## 4. Remaining hardware gates (not executed; no device used)

1. On-device debug and release activation of a certified xfilter/4 package (with engine-approved certification evidence) through `FilterRepository` → `XelvicGlSurfaceView`, confirming preview renders and diagnostics log `xaca_plan_preparing` → `xaca_plan_active` → `xaca_plan_preview`.
2. On-device rejection of legacy xfilter/3 packages and planless snapshots (preview must keep the previous valid output and emit the corresponding diagnostics).
3. On-device Normal camera operation without a plan across preview, still photo and video recording.
4. On-device GPU-readiness rollback path (missing/unready texture cache) preserving the active output.
5. On-device verification that the experimental `rose_bloom_xaca` variant stays out of the production catalog, and that the production catalog remains Normal-only until certified xfilter/4 packages are installed.
6. On-device confirmation of preview/photo/video parity under a bound `ExecutionPlan`, plus performance/thermal/recording evidence for the XACA path (no GPU cost or device performance claims are made from headless runs).
