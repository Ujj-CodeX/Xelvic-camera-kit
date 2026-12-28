# XACA X3 — `xfilter/4` Visual Contract, Variants, and Legacy Compatibility Delivery

- **Date:** 2026-12-26
- **Branch:** `XACA` (approved published branch; no new branch, `main` untouched)
- **Baseline:** `15e089a` (`low device implmeentation standby`)
- **Scope:** X3 only — opt-in `xfilter/4` visual contract/variant schema, compiler/validator integration, Python parity, legacy compatibility, fixtures and focused tests.
- **Not in X3:** ExecutionPlan/resolver/selection (X4), selective loading/readiness/atomic install (X4), runtime control split/tracking extraction (X5), package migration (X7), trust/catalog/SDK (X9), device tests. No X4 work was started.

## 1. Approved decisions reflected

From `docs/xaca_architecture_migration_plan.md` §1.1 and §9:

- `xfilter/4` is the opt-in contract/variant schema; `xfilter/3` and legacy schemas remain fully supported through their existing compatibility path.
- Legacy `tiers`/`minTier` profiles are authored visual differences, not xfilter/4 visual variants; xfilter/4 rejects them rather than mapping them.
- Required visual semantics are hard requirements (`requiredEffects`, `preserve`), including authored conditional visibility, animations, triggers, face lifecycle and user parameters.
- Runtime controls/variants require visual certification; a package cannot self-certify. Certified variants compile only against engine-approved evidence; experimental variants validate with an explicit non-production warning and can only run in explicit debug/testing mode later (X4).
- Capability requirements are compatibility constraints, not a score; no Performance Index gate is introduced.

## 2. Files delivered

### New production files

- `app/src/main/java/com/example/engine/contract/XFilter4Contract.kt`
  - `VariantStatus` (`CERTIFIED`, `EXPERIMENTAL`), `CapabilityType`, `CapabilityOperator`, `CapabilityRequirement`.
  - `RequiredEffect`, `PreservedSemantics`, `CertificationMetadata`, `CompiledVariant`, `CompiledVisualContract`.
  - `ApprovedCertificationEvidence` and `CertificationEvidenceRegistry` (default `EMPTY`; package-declared metadata alone never approves).
  - `XFilter4CapabilityKeys`: typed capability key allow-list mirroring the X2 capability snapshot vocabulary.
- `app/src/main/java/com/example/engine/pkg/XFilter4ContractValidator.kt`
  - Strict parser/validator for `visualContract`, `capabilityRequirements`, `variants`, `certification` and `budgets`.
  - Fails closed on unknown nested fields, unknown capability keys/operators/types, bad values, missing/duplicate IDs, bad references, non-universal first variant, missing universal execution coverage and self-certified variants.
  - Rejects legacy `requires.minTier` in addition to top-level `tiers`/`minTier`.

### Modified production files

- `app/src/main/java/com/example/engine/pkg/Compiler.kt`
  - `compile(..., certificationEvidence = CertificationEvidenceRegistry.EMPTY)`.
  - `xfilter/4` compiles through the existing renderer AST and carries `CompiledVisualContract`; rejects `tiers`/`minTier`; validates the contract during compile.
  - `xfilter/3`/legacy compilation is unchanged (`visualContract = null`).
- `app/src/main/java/com/example/engine/pkg/PackageValidator.kt`
  - Strict xfilter/4 top-level allow-list (xfilter/3 fields minus `tiers`/`minTier`, plus `visualContract`, `variants`, `capabilityRequirements`); existing `isModernSchema` checks extended to xfilter/4.
  - `validateManifest(..., certificationEvidence = EMPTY)` integrates contract validation and preserves warnings.
- `app/src/main/java/com/example/engine/pkg/PackageBudgets.kt`
  - `xfilter/4` treated like `xfilter/3` for fail-closed unknown keys, with the schema name in the diagnostic.
- `app/src/main/java/com/example/engine/pkg/LegacyAdapters.kt`
  - `xfilter/4` passes through the adapters unchanged (identity), like `xfilter/3`.
- `app/src/main/java/com/example/engine/scene/CompiledEffect.kt`
  - New default-null `visualContract: CompiledVisualContract?`; `newRuntimeInstance()` shares it (verified by test).

### Python parity

- `tools/validate_package.py`
  - Mirrors `XFilter4ContractValidator` and the xfilter/4 top-level allow-list.
  - Strict xfilter/4 budgets (unknown key fails closed with schema-specific message).
  - `validate_package(package_dir, approved_evidence=None)` and CLI `--evidence <approved_evidence.json>`; certified variants cannot self-certify.
- `tools/xaca_contract_check.py` (new)
  - Standalone xfilter/4 contract checker reusing the shared Python implementation; `--evidence` option.

### Fixtures and tests

- `app/src/test/resources/xaca/xfilter4_experimental.json` — valid universal experimental variant package.
- `app/src/test/resources/xaca/xfilter4_certified.json` — universal experimental + certified variant requiring injected engine-approved evidence; shared by Kotlin and Python tests.
- `app/src/test/java/com/example/X3XFilter4ContractUnitTest.kt` (9 tests)
  - Legacy xfilter/3 and v1/v2 adapters compile without `visualContract`; adapters pass modern schemas through unchanged.
  - Experimental contract validates, warns and compiles; contract fields, warnings and runtime-instance sharing pinned.
  - Certified variant fails without approved evidence, passes with matching evidence; wrong hash fails.
  - Rejects `tiers`, `minTier`, `requires.minTier`.
  - Requires non-empty typed budgets; unknown budget key fails closed for xfilter/4.
  - Table-driven nested structure/reference failures, certification metadata failures, and capability key/type/operator/value failures.
- `tools/test_xaca_contract.py` (8 tests)
  - Mirrors the same fixtures and negative cases against the Python implementation, plus full `validate_package` path over temporary xfilter/4 and legacy directories.

## 3. `xfilter/4` schema summary

- Top level: the xfilter/3 normative field set without `tiers`/`minTier`, plus `visualContract`, `variants`, `capabilityRequirements`. Unknown/legacy top-level fields fail closed.
- `budgets`: required, non-empty, typed; unknown nested keys fail closed.
- `visualContract.requiredEffects[]`: `id` plus `nodes`/`passes`/`materials`/`assets`/`parameters` references; must reference at least one declared node/pass/material/asset; IDs unique; all references must exist in the manifest.
- `visualContract.preserve`: `conditionalVisibility`, `animations`, `triggers`, `faceLifecycle`, `userParameters`, `multiFace` must all be `true`.
- `capabilityRequirements[]` (top-level and per-variant): allowed typed keys only (`int`/`float`/`boolean`/`string`), operator must suit the type (`==`, `!=`, `in`, plus ordering for numeric), value type/range/`gpu.gpuClass` enum checked.
- `variants[]`: non-empty; `variants[0]` must be `universal`; unique IDs; status `certified` or `experimental`; non-empty declared asset list; `execution` maps required-effect IDs to non-empty implementation labels; the universal variant must provide execution for every required effect.
- `certification`: `evidenceId`, 64-hex `evidenceHash`, `engineVersion`, `approvedBy`, `YYYY-MM-DD` `approvedAt`, non-empty `referenceFixtures`. `certified` requires all of these **and** a matching entry in the engine-side `CertificationEvidenceRegistry` (id, case-insensitive hash, exact engine version); otherwise validation fails.
- `experimental` variants validate but emit `xaca.variant.experimental: variant '<id>' is experimental and not production-compatible` (plus an unapproved-metadata warning when metadata is present but not approved).

## 4. Legacy compatibility

- No bundled manifest was modified or migrated; `xfilter/3` validation and compilation keep their existing schema/fields/tier behaviour, and `visualContract` is `null` for xfilter/3 and all legacy adapters.
- `LegacyAdapters.adapt` identity behaviour for xfilter/3 is preserved and extended to xfilter/4; legacy adapter paths (v1/v2/face-3d/R&D) are untouched.
- `CapabilityModels.CURRENT_PACKAGE_SCHEMA_VERSION` remains `"xfilter/3"` because xfilter/4 is opt-in and no runtime selection is active yet; it should change only when xfilter/4 becomes the active execution path (X4+).

## 5. Verification

| Check | Command / scope | Result |
|---|---|---|
| Focused Kotlin unit tests | `:app:testDebugUnitTest --offline --tests com.example.X3XFilter4ContractUnitTest --tests com.example.PackagePipelineStep3UnitTest --tests com.example.Category9Phase2BudgetContractUnitTest --tests com.example.Category10W4FacialTransferContractUnitTest --tests com.example.X2DeviceCapabilityFoundationUnitTest` | **58/58 passed, 0 failures** (X3 9, PackagePipelineStep3 10, Phase2 budget contract 25, W4 facial transfer contract 6, X2 capability 8) |
| Python X3 parity tests | `python tools/test_xaca_contract.py` | **8/8 passed** |
| Existing Python tool tests | `test_pass_usage.py`, `test_authoring_hygiene.py`, `test_face_mask_guidance.py`, `test_astc_validation.py` | **15/15 passed** (2 + 6 + 3 + 4) |
| Package validation (bundled corpus) | `python tools/package_hygiene.py app/src/main/assets/filters` | **25/25 packages valid, 22 warnings, 0 failures** (unchanged warning corpus) |
| Standalone contract checker | `python tools/xaca_contract_check.py <fixture>` | Experimental fixture valid + warning (exit 0); certified fixture rejected without evidence (exit 1) |
| Debug build | `:app:assembleDebug --offline` | **BUILD SUCCESSFUL** (1m 50s, 35 up-to-date); `app/build/outputs/apk/debug/app-debug.apk` produced (148,364,354 bytes) |

No full-suite run and no device test were performed. The 4 documented pre-existing `Category9Bug09CameraTransformUnitTest` failures were not touched.

## 6. Notes and follow-up

- Headless-only delivery. No device expectation changes; runtime behaviour is unchanged because nothing reads `CompiledEffect.visualContract` yet (X4).
- No real variant is certified in this delivery: the default certification registry is empty and production must inject engine-approved evidence (X4/X8 release tooling). Unit tests use synthetic fixture evidence explicitly.
- The Python CLI defaults to an empty approved-evidence set; certified xfilter/4 packages require `--evidence <approved_evidence.json>`.
- No bundled package uses `xfilter/4` yet; migration of reference beauty/behaviour packages remains X7 work.
- Working tree changes are uncommitted on `XACA`; X2 files from the prior delivery remain in the same working tree.
