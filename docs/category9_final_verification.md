# Xelvic Category 9 — Final Headless Verification

- **Date:** 2026-12-24
- **Scope:** Integrated headless verification of Category 9 (Phases 0–6) against
  `category9_snap7_performance_audit.md` and the Phase 0–6 delivery records. **No source, test,
  tool, package or configuration file was modified; no bug was fixed; no device was used.**
- **Method:** each check was run once; no check was repeated.

## 1. Commands executed

| Check | Command | Exit | Result |
|---|---|---|---|
| Full JVM suite | `gradle :app:testDebugUnitTest --offline` | **1** | **806/810 passed, 4 failed** (99 classes, 0 errors, 0 skipped) |
| `assembleDebug` | `gradle :app:assembleDebug --offline` (same invocation) | task OK | **APK produced** — `app/build/outputs/apk/debug/app-debug.apk` (141,929,951 bytes); overall Gradle exit 1 due only to the test task |
| Python tool suite | `python -m unittest discover -s tools -p "test_*.py" -v` | 0 | **82/82 passed** |
| All-package hygiene | `python tools/package_hygiene.py app/src/main/assets/filters` | 0 | **23/23 valid, 22 WARN (`budget.orphanFile` only), 0 failures** |
| Hardcoding check | `python tools/check_hardcoding.py` | 0 | **PASSED** |

Gradle was run once with both tasks in one invocation (to avoid a repeated test run); `assembleDebug`
completed and produced the APK before the build was marked failed by `testDebugUnitTest`.

## 2. JVM suite failures (actual, unresolved)

All 4 failures are in `com.example.Category9Bug09CameraTransformUnitTest`, the known pre-existing
failures already recorded in `category9_phase5_delivery_record.md` (temporary pre-BUG-09 device A/B
baseline in `CameraInputSurface.kt`):

| Test |
|---|
| `inputTransformHandlesAllRotationsAndFrontRearMirroring` |
| `landscapeBufferPortraitViewportWithCameraTransformAndRotatedSurfaceTexture` |
| `asymmetricCropRectComposesOnceWithLandscapeRotatedBufferAndCameraTransform` |
| `asymmetricCropAndNonSquareViewportMapCenterAndStayInsideCrop` |

No other JVM failure occurred. The suite count moved from the Phase 0–5 baseline (512 → 730 → 744 →
756) to **810 tests** with the Phase 6 additions and no new failures.

## 3. Headless coverage status against the audit

| Area | Status (headless) | Evidence |
|---|---|---|
| Phase 0 instrumentation (trace sections, GPU timer, LAT, RAM, soak sampler) | Implemented and covered by JVM/Python tests | `Category9Phase0InstrumentationUnitTest`, `tools/test_analyze_soak.py` |
| Phase 1 governor closure (live AA shed, OIT ladder step, analysis floor, reset, RT trim) | Implemented and covered | `GovernorLivePathAaUnitTest`, `GovernorPhase1ClosureUnitTest` |
| Phase 2 budgets, capability, validators | Implemented and covered | `Category9Phase2*UnitTest`, `tools/test_astc_validation.py` |
| Phase 3 thermal/memory/sustained policy | Implemented and covered headlessly | `Category9Phase3*UnitTest` |
| Phase 4 CPU/GPU optimization debt (invalidation, pass usage, precision lint, ASTC/mipmaps, face-mask rules) | Implemented and covered | `Category9Phase4*UnitTest`, `tools/test_face_mask_guidance.py`, `tools/test_pass_usage.py` |
| Phase 5 Category-9 QA harness, gate registry, scorecard, CI wiring | Headless half implemented and covered | `Category9DeviceGoldenGateUnitTest`, `tools/test_category9_gate_registry.py`, `tools/test_category9_scorecard.py`, `tools/test_run_phase5_matrix.py` |
| Phase 6 P6.0 authoring hygiene | Implemented and covered | `Category9Phase6AuthoringHygieneUnitTest`, `tools/test_authoring_hygiene.py`, hygiene run above |
| Phase 6 P6.1 deterministic signal/scene replay | Implemented and covered | `Category9Phase6ReplayHarnessUnitTest`, `SignalStep2UnitTest` |

## 4. Unresolved findings (recorded, not fixed)

**Headless/test findings**
1. **BUG-09 known test failures** — 4 failures in `Category9Bug09CameraTransformUnitTest` (above);
   CI runs the full suite unfiltered, so the JVM job is red until the BUG-09 baseline decision is made.
2. **Phase 6 P6.0 WARN corpus** — 22 `budget.orphanFile` warnings across 6 shipped packages
   (`botanical_blush`, `botanical_blush_hybrid`, `furry_glasses_filter`, `heart_mood_filter`,
   `periwinkle_forehead`, `sunflower_forehead`): READMEs, source scripts, schema files, source
   textures and bundled validators ship inside the package directories and count toward
   `maxPackageBytes`. Advisory only; no package fails.

**Device/hardware findings (not run in this verification)**
3. **All device gates remain unrun** — no per-device scorecard exists under `docs/device_scorecards/`;
   Phase 5 `C9-*` gates stay `NOT RUN` or `BLOCKED`.
4. **Category 8 device verification outstanding** — blocks `C9-AA-SHED` device half and OIT/AA device
   cost claims.
5. **Blocked instrumentation items** — `C9-PENDING-BUFFER` (no queue-depth signal from
   `GLSurfaceView`), `C9-INSTR-OVERHEAD` D2/D11/D12 (no instrumentation-off build), D9 reclaim
   unreadable on the MIUI reference device, D10 thermal knee requires an observed transition.
6. **BUG-01–06 and BUG-09** device acceptance remains pending; BUG-01/03/04/05/06 fixes are in-tree
   and headless-tested only.
7. **Deferred by design** — S2-1 default analysis floor 320, P98 Step 5 preview flag, P4.6b opt-in
   beauty occlusion gate, partial named-target RT trim/accounting; optional Phase 6 workstreams
   O6.1–O6.4 (Draco, distance LOD, scene streaming, render/perf replay).

## 5. Not claimed

No device gate is verified; no threshold is called calibrated; no performance or rendering claim is
made from headless results; the BUG-09 failures are reported as observed and were not masked or fixed.
