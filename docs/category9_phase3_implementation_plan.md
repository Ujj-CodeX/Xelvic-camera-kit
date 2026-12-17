# Xelvic Category 9 — Phase 3 Implementation Plan
## Thermal Severity, Memory Depth & Sustained-Behaviour Verification

- **Date:** 2026-12-16 (implementation update same day)
- **Authoritative scope:** `category9_snap7_performance_audit.md` §9, **Phase 3** (S2-2, S2-3, S2-5; P52/P63/P64/P65/P66/P73/P74/P92), reconciled against the current tree and the Phase 0–2 delivery records.
- **Status:** **P3.0.1, P3.0.2, P3.0.3 (Option A), P3.1, P3.2 tooling, P3.3, P3.4 tooling and
  the P3.5 headless closure are implemented** (2026-12-16). The BUG-01 lifecycle fix is also in
  this tree (see `docs/bug_01_04_investigation.md` §2.4). Headless suite **709 tests, 0 failures**;
  tool suite **16 tests, 0 failures**; `assembleDebug` OK; 15/15 bundled packages validate;
  `check_hardcoding.py` PASSED. **P3.5 device runs are not executed, and no device verification is
  claimed.**
- **Baseline:** 678 tests, 0 failures before Phase 3; **709 tests, 0 failures** after P3.0/P3.1/
  P3.3/BUG-01 (`app/build/test-results/testDebugUnitTest`).
- **Phase 2 dependency:** P2.1–P2.5 are complete. Phase 3 consumes their outputs; it does not re-open them. In particular, the cadence-aware `maxFrameP95Ms`/`headroomFrameP95Ms`, display-capped suppression, the device ceiling, and the RT estimate are treated as fixed contracts.
- **Preserved contracts:** the Phase 0 five decisions; Category 8 R0–R7 formats and the 128 MB RT contract; D4 (one published plan per epoch), D5 (spring rebase on tier change), D6 (capability/runtime/content planes), D7 (resource-aware warm-up); the 15 Hz tracker floor / 30 Hz ceiling; the rule that visual quality is never demoted by tracker age or cost alone; `xfilter/3` strict-field compatibility; and every accepted deviation in the Category 8 and Phase 2 records.

---

## 0. Reconciliation: audit Phase 3 vs the current tree

The audit was written on 2026-12-09, before the W-series measurement fixes and before Phase 2. Several premises have changed; several have not. The differences that matter to Phase 3 are below.

**Status authority.** `category9_phase2_verification.md` is the later record and supersedes the older implementation-plan header's "P2.5 not started" and 581-test baseline. No Phase 3 statement relies on the stale header. Audit citations are retained for provenance; code line anchors in this plan are **current-tree** line numbers, which have shifted since the audit.

**Audit-phase mapping.** Audit "Phase 3" is read as thermal depth + memory depth + sustained verification. The audit's phrase "MODERATE → warm-up ladder" is read as the *graded ladder*, not the D7 load-signal warm-up window; D7 is a separate exemption and is preserved unchanged.

### 0.1 What is already delivered and is **not** re-opened

| Capability | Audit / earlier state | Current state | Phase 3 treatment |
|---|---|---|---|
| Memory-latch recovery (C4) | Latch cleared only at foreground; device 2 sat degraded for 64 s after frames recovered | `ThermalMonitor.evaluateMemoryRecovery` releases on sustained clearance + platform corroboration (`ThermalMonitor.kt:290-323`), called from `PerformanceGovernor.evaluate` (`:1134-1136`), headless-tested | **Not re-opened.** A Phase 3 soak re-observes it on device; no code change planned |
| Frame-signal clamp (C1/W1) | `minOf` erased GL-thread jank | `FrameIntervalEstimator` + GL-delta/vsync reconciliation (`XelvicGlSurfaceView.kt:867-881`) | **Not re-opened.** Phase 3 device captures use the post-fix signal; no post-fix device capture exists yet |
| `cpuFrameMs` dequeue/snapshot contamination (C2/W2) | Timed a blocking `dequeueBuffer` | Back-buffer acquisition and snapshot readback are subtracted and reported separately (`XelvicGlSurfaceView.kt:906-908`, `:1066-1067`; `Phase0Telemetry.kt:62-75`, `:105-130`) | **Not re-opened.** This is the comparator Phase 3 uses |
| Unavailable-as-zero / `MEMORY_RECLAIM` contradiction (C3/C8/W4/W5) | Printed `0` and `reclaim=false` for unreadable `/proc/vmstat` | `measured(...)` routes unavailable metrics to `n/a`; verdicts `MEMORY_RECLAIM` and `MEMORY_PRESSURE` are distinct (`BottleneckAttributor.kt:80-84`) | **Design closed; see §0.3 for one production wiring gap** |
| Engine-byte split (C9/W7) | One summed counter | `rtPoolBytes` and `textureCacheBytes` reported separately (`Phase0Telemetry.kt:260-266`) | **Not re-opened** |
| Perfetto flush / `surfaceflinger` (C11/W8/W9) | Missing flush period; no SurfaceFlinger category | `flush_period_ms` emitted (`FrameTracing.kt:200-224`); `surfaceflinger` category (`:169`) | **Not re-opened** |
| Cadence-aware frame budget / display-capped suppression | Audit Phase 2 proposal | Delivered; `maxFrameP95Ms`/`headroomFrameP95Ms` derived (`PerformanceGovernor.kt:398-412`), suppression (`:426-437`, `:1156-1162`) | **Dependency.** Phase 3 thermal policy must use these values, never the old 40/34 constants |
| Device ceiling / promotion trap | Audit P2.3 | `applyDeviceProfile` one-way ceiling (`PerformanceGovernor.kt:472-487`); promotion stops at ceiling (`:1410-1425`); HUD names it (`:889-897`) | **Dependency** |
| Budget contract / static enforcement | Audit P2.2 | Delivered in Phase 2 | **Dependency** |

### 0.2 What remains — the Phase 3 gap

| # | Audit requirement | Current state | Evidence |
|---|---|---|---|
| **R3-1** | Severity-proportional thermal response (MODERATE → graded; SEVERE → heavy steps; CRITICAL/EMERGENCY → shed the most expensive optional features) | **Absent.** Every status ≥ MODERATE triggers the same single ladder step per dwell. `isThermalElevated`/`isThermalSevere` exist but are unused by the governor | Thermal overload is one boolean (`PerformanceGovernor.kt:1163-1165`); reason is always `demote:thermal=<code>` (`:1182-1183`); helpers at `ThermalMonitor.kt:419-428` |
| **R3-2** | Optional predictive headroom policy **after** correlation with frame time | **Telemetry-only.** Headroom is queried by the HUD at ~2 Hz and read by nothing in policy | `ThermalMonitor.kt:151-173`; `DebugOverlay.kt:951-962`; not referenced by `PerformanceGovernor` |
| **R3-3** | Memory pressure responds to render-target memory, not only texture cache | **Partial.** Texture LRU + *temporary* `RtPool` targets are trimmed. MSAA RBOs, TAA history/resolve, and OIT layer targets are owned outside the pool and are not trimmed. Idle TAA/OIT targets remain allocated after the feature is shed | `XelvicGlSurfaceView.kt:391-397`; `RtPool.kt:259-285` (temp only); MSAA `CompositionSurface.kt:1364-1489`; TAA `TaaRenderer.kt:183-187` (`clearHistory` does not release) and `:478`; OIT `OitRenderer.kt:100-117`, `:248-276`; OIT only ensured when active (`RenderGraph.kt:1256-1283`) |
| **R3-4** | 10-minute soak at t = 0/2/5/8/10 min | **Absent.** The runner supports `steady`, `coldstart`, `recovery` only; one trace per run | `tools/capture_device_evidence.py:79`, `:402-420`; `FrameTracing.kt:176-177` already records the intended windows |
| **R3-5** | Per-device baseline record | **Absent.** `DeviceGoldenGates` is Category-8-only and description-only; Category-9 gates are Phase 5 | `DeviceGoldenGates.kt:13-28`, `:28-260` |
| **R3-6** | Sustained-behaviour verification (D9/D10/D14) | **Not run.** D14 is explicitly a Phase 3 protocol; D10 needs an induced thermal transition; D9 needs readable page-scan counters | `category9_device_validation_procedure.md:249-259`; Phase 0 §8 D9/D10/D14 |

**Traceability to the audit rows.** P52/P73/P92 (thermal depth, headroom, per-status action) → P3.1/P3.2; P74/P03 (memory response, resident RAM) → P3.3 and the D8 record; P63/P64/P65/P66 (reclaim trend, soak, repeatable scenario, per-device baseline) → P3.4/P3.5; D9/D10/D14 → P3.5; D13's second half → P3.0.3. Rows already closed by Phase 0–2 (P88/P89/P99/P100, the cadence/display-capped work, the device ceiling, the budget contract) are not repeated here.

### 0.3 Measurement-integrity gaps that Phase 3 must close first

These are not new capability. They are the residual wiring/measurement gaps that make the Phase 3 acceptance criteria unmeasurable if left as-is. Each is source-backed and bounded.

1. **`reclaimAvailability` is never assigned in production.** `AttributionInputs.reclaimAvailability` defaults to `UNAVAILABLE` (`BottleneckAttributor.kt:210-229`), and `Phase0Telemetry.onFrameEnd` sets `isUnderReclaim` but not the availability (`Phase0Telemetry.kt:138-146`). Consequence: `MEMORY_RECLAIM` is unreachable in production even when `/proc/vmstat` is readable, and `MEMORY_PRESSURE` evidence always says `reclaim=UNAVAILABLE`. This does not contradict W5's contract; it means the contract's input is not wired.
2. **Thermal status and headroom are absent from the periodic report.** `onFrameEnd` receives `thermalStatus` and uses it only for attribution (`Phase0Telemetry.kt:109`, `:142`); `report()` prints no thermal status and no headroom. A logcat-only soak cannot correlate a thermal transition with the frame curve, and the headroom study has no data source.
3. **D13's buffer-starvation blindness is now addressed by P3.0.3 Option A.** The attributor consumes frame interval, CPU draw, GPU, cadence, thermal, memory, encoder, tracker age and — after this change — the measured back-buffer wait (`BottleneckAttributor.kt:52-115`). `PRESENT_LIMITED` is evaluated after the CPU/GPU/encoder/tracker causes, so it cannot mask them; a missing wait stays `UNKNOWN`, never `PRESENT_LIMITED`.
4. **Resident-RAM decomposition is still external.** The engine reports total PSS, Java heap and native heap; device 2 left 69.1 % unattributed (Phase 0 evidence audit §3.7). The capture tool already writes `dumpsys meminfo`; Phase 3 analyses the per-category breakdown rather than changing the engine's PSS figure.
5. **`pageScanReclaim` is genuinely unavailable on the MIUI reference device.** D9 cannot be turned green by better code there. It must be reported `NOT RUN`, not `PASS` (Phase 0 §5.6; validation procedure §6.3).

### 0.4 Deliberately out of Phase 3

Re-opened only by an explicit owner decision, never folded in silently:

- **S2-1 analysis floor** (`DEFAULT_MIN_ANALYSIS_LONG_EDGE_PX = 320`, `PerformanceGovernor.kt:104-121`). Still deferred pending calibration; Phase 3's thermal floor does not assume 256/224 are reachable.
- **P98 / Step 5 preview-quality reduction.** `isPreviewQualityReduced` still has no render consumer (`PerformanceGovernor.kt:604-606`, `:1369-1376`). Phase 3's CRITICAL response uses the existing AA/OIT/tier/texture/occluder knobs, not this flag.
- **P93 battery/power awareness, P53 frame-pacing API, P62 pending-buffer detection.** Not in audit §9 Phase 3; each needs its own decision and budget.
- **D4 / LAT enforcement** (`maxActivationMs` declared-only), **D2/D11/D12 instrumentation-on/off**, **D6 display-capped hardware**, **D3 disjoint handling**, and **Category 8 device verification** remain outstanding prerequisites for any claim that depends on them.
- **Category-9 gate registry / device scorecards.** Phase 5. Phase 3 emits a baseline record that Phase 5 can consume; it does not extend `DeviceGoldenGates`.
- **Any Category 8 render-contract change**, any change to AA/OIT formats or ordering, and any change making the frame signal FPT/GPU-time.

---

## 1. Scope and invariants

### 1.1 The Phase 3 workstreams

| Item | Deliverable | Why it is Phase 3 |
|---|---|---|
| **P3.0** | Measurement-integrity prerequisites: reclaim wiring, thermal status/headroom in telemetry, D13 attribution | Acceptance criteria below cannot be evaluated without these |
| **P3.1** | Severity-proportional thermal policy | Audit R3-1 / S2-2 |
| **P3.2** | Predictive-headroom study and evidence gate | Audit R3-2 / S2-2, explicitly optional |
| **P3.3** | Owner-scoped render-target memory release + accounting | Audit R3-3 / S2-3, the memory half of Phase 3 |
| **P3.4** | 10-minute soak harness and per-device baseline record | Audit R3-4/R3-5 / S2-5 |
| **P3.5** | Regression and device acceptance gates | Audit §9 acceptance; D9/D10/D14 |

### 1.2 Invariants

1. **D4:** exactly one immutable `QualityPlan` per epoch; all render paths consume it. P3.1 changes what the governor decides, never how the plan is published.
2. **D5:** a tier change remains an epoch boundary and re-anchors springs (`PerformanceGovernor.kt:530-536`). The CRITICAL batch action must therefore publish one new tier state, not a sequence of fake epochs.
3. **D6:** capability, runtime and content planes stay separate. Thermal action moves the runtime plane only; the content floor still clamps (`TierPolicy.clampToMinTier`, `TierPolicy.kt:147-162`) and the ceiling still caps.
4. **D7:** warm-up still exempts load signals. Thermal action is a device fact and may act during warm-up; it must not make warm-up itself the trigger.
5. **Tracker floor/ceiling:** 15–30 Hz unchanged (`PerformanceGovernor.kt:89-93`).
6. **Visual quality is never demoted by tracker age/cost alone.** The existing `allowVisualTierDemotion` gate (`PerformanceGovernor.kt:1303-1306`) stays; thermal and memory remain valid causes.
7. **Category 8:** no format, attachment, pass-order, MSAA/TAA/OIT or 128 MB RT contract changes. P3.3 releases idle targets; it does not alter the active path.
8. **Telemetry ≠ policy by default.** P3.0 is read-only. P3.1/P3.3 are the deliberate policy/behaviour changes and are isolated in their own steps.
9. **No fabricated measurement.** `UNAVAILABLE` stays `n/a`; no gate is green because a signal was absent.
10. **No device claim without a device run.** All device gates in §7 start as `NOT RUN`.

---

## 2. P3.0 — Measurement-integrity prerequisites

**Ordering:** P3.0.1, P3.0.2 and P3.0.3 are delivered; they unblock P3.2/P3.4. P3.4/P3.5 are not started.

### P3.0.1 — Wire reclaim availability into attribution

**Change.** In `Phase0Telemetry.onFrameEnd`, set:

```
attributionInputs.reclaimAvailability = memory.pageScanAvailability
```

alongside the existing `isUnderReclaim` assignment (`Phase0Telemetry.kt:144`).

**Why this is not re-opening W5.** W5 separated the verdicts (`BottleneckAttributor.kt:80-84`) and added the availability guard. The production path simply never supplied the input. Assigning it makes the existing contract reachable.

**Acceptance (headless):**
- With a fake `ProcessMemoryBackend` whose `/proc/vmstat` is readable and whose `pgscan` deltas rise, `BottleneckAttributor.current == MEMORY_RECLAIM` and the evidence names the measured reclaim.
- With the same pressure but an unreadable vmstat, the verdict is `MEMORY_PRESSURE` and the evidence contains `reclaim=UNAVAILABLE` — never `reclaim=false` and never a numeric zero.
- Existing `Category9Phase0InstrumentationUnitTest` W5 tests pass unchanged.

### P3.0.2 — Thermal status and headroom in the periodic report

**Change.** Add two read-only report fields and their availability:

- `thermalStatus=<code>(<label>)`, sourced from the status already passed into `onFrameEnd`.
- `thermalHeadroom=<value|n/a>`, sourced from a **≤ 1 Hz** sample of `ThermalMonitor.queryThermalHeadroomIfNeeded` (API 30+; `NaN` on older devices or query failure). On API < 30, report `n/a` and `UNAVAILABLE`; do not substitute a value.
- The sampling hook must not run a PowerManager query per frame. Reuse the 1 s rate limit inside `ThermalMonitor.queryThermalHeadroomIfNeeded` (`ThermalMonitor.kt:151-173`) or sample only at the report cadence.

**Why:** D10 needs a logcat-side thermal transition timestamp and a frame curve; the trace's `Xelvic#thermal` section already exists (`ThermalMonitor.kt:226-238`), but the periodic report cannot be correlated without the status. The headroom study (P3.2) has no data source otherwise.

**Acceptance (headless):**
- `Phase0Telemetry.report()` contains `thermalStatus=` and `thermalHeadroom=` plus an availability line for headroom.
- A test injects a headroom provider and asserts the report reflects it; a provider returning `NaN` prints `n/a` and `UNAVAILABLE`.
- Over a simulated second of frames, the provider is called at most once (or only at report cadence).
- No governor field is read or written by this change.

### P3.0.3 — D13 buffer-starvation attribution (Option A delivered)

**The gap.** `BottleneckAttributor` had no `bufferAcquireMs` input. The 1432-frame device-2 trace showed `dequeueBuffer` as 66 % of `Xelvic#frame`.

**Delivered (Option A).**
- `AttributionInputs` now carries `bufferAcquireMs` + `bufferAcquireAvailability`, both reset with the other inputs.
- `Phase0Telemetry` feeds the buffer p95 from the same 120-sample window as the frame interval. `UNAVAILABLE` means no finite wait was measured, never zero.
- `PRESENT_LIMITED` is evaluated **after** GPU, CPU, encoder and tracker checks, so a dominant wait cannot mask a genuine compute/GPU overload. It requires a measured wait of at least `PRESENT_LIMIT_SHARE` (0.5) of the p95 frame interval.
- **No governor consumer.** It is telemetry, exactly like the other verdicts.
- Tests: the classification matrix includes `PRESENT_LIMITED`; `presentLimitedNeverMasksComputeGpuOrMissingEvidence` covers GPU/CPU/encoder/tracker precedence, a small measured wait, and an unavailable wait. Existing `DISPLAY_CAPPED` suppression tests pass unchanged.

---

## 3. P3.1 — Severity-proportional thermal policy

### 3.1 Policy model

The reference documents a per-status thermal ladder from `NONE` to `SHUTDOWN` and says to "back off ongoing activities" and "reduce the frame rate or polygon tessellation" (`benchmarking.txt:273-329`, audit §3.4). It does not prescribe a Xelvic mapping. Phase 3 therefore defines one from the Android status values Xelvic already consumes (`ThermalMonitor.kt:29-35`), without inventing new sensor thresholds.

| Thermal status | Action level | Behaviour |
|---|---|---|
| `NONE`, `LIGHT` | `NONE` | No thermal action; normal frame/memory policy |
| `MODERATE` | `GRADED` | One step per dwell, preserving today's ladder order. Existing test `GovernorPreloadStep6UnitTest:198-208` (MODERATE → 24 Hz) must still pass |
| `SEVERE` | `HEAVY` | On the first evaluation after the dwell, take the next unshed **heavy** step: AA (TAA → MSAA) → OIT → package tier → texture cap → occluders. Tracker/analysis steps are reached only after those are exhausted |
| `CRITICAL`, `EMERGENCY`, `SHUTDOWN` | `FLOOR` | Apply the thermal floor atomically on the first evaluation after the dwell: TAA off, MSAA off, OIT off, tier = `clampToMinTier(Tier.C)`, texture cap 256, occluders 8×12, tracker cadence 15, analysis size = configured floor. Content floor wins over the tier part |

**Why a thermal-specific order.** The general ladder deliberately starts with tracker cadence so that a transient frame-time spike cannot demote visual quality (class KDoc `PerformanceGovernor.kt:20-29`). Thermal is a different signal: it is a device fact, not a frame-time guess, and the reference's remedy is to shed rendering work. The heaviest optional render costs are AA and four-layer OIT (`Runtime_package_arc.txt:237-240`). The thermal order therefore targets those first, while the frame/memory order remains untouched.

**Why the FLOOR is a batch.** The acceptance says a CRITICAL transition must measurably shed cost **within one dwell window**. One-step-per-dwell would need five to eight dwells. The batch applies one consistent floor, then publishes one new plan. It does not bypass the content floor or the capability ceiling. The analysis-resolution part is consistent with the existing iris rule, which already refuses to raise iris resolution at SEVERE+ (`PerformanceGovernor.kt:742-755`).

### 3.2 Implementation shape

- Add a private `ThermalActionLevel` derivation (`NONE`, `GRADED`, `HEAVY`, `FLOOR`) from `thermalStatus`; use `ThermalMonitor.isThermalElevated`/`isThermalSevere` or the status constants, not duplicate numeric literals.
- Add `lastAppliedThermalAction` (session state). It prevents re-applying the same HEAVY/FLOOR action every dwell. It is re-derived on `reset()` from the current status, so a Lens switch on a hot device re-enters at the correct level without re-clearing the device latch (the reset contract at `PerformanceGovernor.kt:923-1009` stays intact).
- Route `degradeOneStep` through a cause-aware variant, e.g. `degradeOneStep(nowMs, allowVisualTierDemotion, reason, thermalAction)`. When `thermalAction >= HEAVY`, select from the thermal order; otherwise preserve the existing order exactly.
- FLOOR uses the same fields the ladder already owns (`governorDisableTaa`, `governorDisableMsaa`, `governorDisableOit`, `currentTier`, `maxTextureSize`, `occluder*`, `targetTrackerCadenceHz`, `targetAnalysisSizePx`) and then publishes via the existing plan path. Do not set `isPreviewQualityReduced`.
- Reason strings remain `demote:thermal=<code>` with a suffix, e.g. `demote:thermal=4(floor)`. Existing tests assert `startsWith("demote:thermal")` (`Category9Phase2RuntimeArbitrationUnitTest.kt:291-292`), so this is compatible. The HUD summary may append `thermalAction=<level>`.
- On a status drop below MODERATE, clear `lastAppliedThermalAction` but do **not** restore quality immediately. Restoration remains the promotion path (`evaluate` headroom gate, `PerformanceGovernor.kt:1210-1242`), which already requires `thermalStatus <= LIGHT`.

### 3.3 Acceptance (headless, fake clocks only)

| # | Assertion |
|---|---|
| T1 | MODERATE at the dwell boundary produces exactly one graded step; the existing MODERATE → 24 Hz test passes unmodified |
| T2 | SEVERE with no AA/OIT shed produces TAA-off first, not a tracker-cadence step |
| T3 | SEVERE on a state with AA/OIT already shed proceeds to the next heavy step (tier/texture/occluders) before any tracker/analysis step |
| T4 | CRITICAL produces, in one evaluation after the dwell: TAA off, MSAA off, OIT off, tier C (unless content floor is A/B), texture 256, occluders 8×12, cadence 15, analysis at floor |
| T5 | CRITICAL with `minTier: "B"` ends at tier B, not C; `TierPolicy.clampToMinTier` is the deciding call |
| T6 | A second evaluation at CRITICAL does not repeat the floor action (`lastAppliedThermalAction`) |
| T7 | Dropping to LIGHT does not restore quality immediately; promotion still requires its backoff/headroom, and `hasHeadroom` still requires `thermalStatus <= LIGHT` |
| T8 | Frame-p95 and memory-pressure ladders keep their existing order and thresholds; the Phase 2 runtime-arbitration suite passes unchanged |
| T9 | `reset()` on a CRITICAL device preserves `thermalStatus` and re-derives the floor level; it does not clear the thermal latch |
| T10 | CRITICAL does not floor inside the dwell or one millisecond short of the demote delay; it floors at the boundary |
| T11 | EMERGENCY/SHUTDOWN set `isEmergencyWorkloadSuspended` immediately (before the dwell), then apply the floor within one dwell; dropping to CRITICAL clears suspension but not the floor |
| T12 | A reset on an EMERGENCY/SHUTDOWN device re-suspends immediately and keeps the status latch |

No golden-output change is expected for packages that never demote (the same zero-regression shape Category 8/Phase 2 used).

---

## 4. P3.2 — Predictive thermal headroom (evidence-gated, optional)

The audit says the severity ladder is "optionally gated on predicted headroom once Phase 0 has correlated it with frame time". Phase 3 delivers the **evidence**, not an uncalibrated policy.

### P3.2.1 — Data collection

- Feed the P3.0.2 headroom sample into the periodic report and the soak baseline record.
- Record, per sample: elapsed time, status, headroom, frame p95/p99, cadence, bottleneck verdict.
- No governor consumer. `ThermalMonitor.queryThermalHeadroomIfNeeded` remains the sole read (`ThermalMonitor.kt:151-173`).

### P3.2.2 — Correlation gate

For each captured thermal transition (MODERATE or above):

1. Compute the **lead time** between the last headroom sample before the transition and the transition timestamp.
2. Compute the correlation between headroom and the following 30 s frame p95/p99.
3. Record false positives: headroom approaching the throttling region in runs with no status transition.

**Go condition for any future policy:** at least one run with a continuous headroom record, a transition, and a lead time of at least one dwell window, plus a no-transition run showing no equivalent lead. This is an evidence-presence gate, not a numeric threshold. The numeric policy threshold, if any, requires a separate approved change and must not be presented as calibrated until it is.

### P3.2.3 — Policy (not in this phase)

If the gate passes, a later change may start the thermal ladder earlier on headroom evidence. It must only *start* the ladder, never bypass the content floor, never demote visual quality on tracker cost, and never replace the status listener. Until then, no headroom value influences a decision.

**Acceptance:** the soak/baseline analyser reports lead time and correlation for every transition; a run with no transition is labelled `NO TRANSITION`, not a pass; no policy field reads headroom.

---

## 5. P3.3 — Memory-response depth

The remaining S2-3 gap is ownership, not policy. The texture LRU and the temporary `RtPool` are trimmed; the expensive attachments are not.

### 5.1 Current ownership map

| Allocation | Owner | Trim today | Evidence |
|---|---|---|---|
| Cached textures | `TextureCache` | `trimToFraction(0.5)` | `XelvicGlSurfaceView.kt:391-397` |
| Temporary RTs | `RtPool.tempPool` | `trimToFraction(0.5)` (free targets only) | `RtPool.kt:259-285` |
| Named RTs / `$scene` / `$mask:*` | `RtPool.namedTargets` | Not on pressure; released on teardown | `RtPool.kt` KDoc `:241-256`; comment explicitly says they are re-acquired on demand |
| Scene MSAA colour/depth RBOs | `CompositionSurface` | Released when `requested <= 1` | `CompositionSurface.kt:1364-1368`, `:1465-1489` |
| TAA velocity/resolve/history | `TaaRenderer` | `clearHistory()` only; `releaseTargets` on teardown/resize | `TaaRenderer.kt:183-187`, `:478` |
| OIT 4 × (colour + depth) | `OitRenderer` | `releaseTargets` on teardown/resize; targets stay allocated when OIT becomes inactive | `OitRenderer.kt:100-117`, `:248-276`; `RenderGraph.kt:1256-1283` |

### 5.2 Owner-target accounting (telemetry only)

Add an estimate for each owner and expose it separately from `engineOwnedGpuBytes`:

- `TaaRenderer.estimatedTargetBytes` — velocity RGBA16F + resolve RGBA8 + 2 × history RGBA16F at the current target size; 0 when `!targetsReady`.
- `OitRenderer.estimatedTargetBytes` — 4 × (RGBA8 colour + D24S8 depth) at the current layer size; 0 when `!targetsReady`.
- `CompositionSurface.estimatedMsaaBytes` — (RGBA8 colour + D24S8 depth) × samples at the current MSAA size; 0 when no MSAA target.
- `RenderGraph.ownerTargetBytes` — sum of the three.
- `Phase0Telemetry` report field `renderOwnerTargetBytes` with `MetricAvailability.ESTIMATED`; **do not** fold it into `engineOwnedGpuBytes`, whose documented meaning is `rtPool + textureCache` (`Phase0Telemetry.kt:260-266`; `ProcessMemorySampler.kt:150`). It is reported on its own line so a wired zero and an unwired `n/a` are unambiguous.

This does not make total engine GPU memory declarable (Phase 2 §1.2 remains true); it makes the memory response *measurable*.

**Acceptance (headless):** synthetic target sizes produce the expected byte sums; an inactive/released owner reports 0; the report prints `n/a`/`UNAVAILABLE` when no target exists; no render decision reads the new field.

### 5.3 Release idle targets on shed and on pressure

- **When TAA goes inactive:** in the `else if (taaLastKey != null)` branch (`RenderGraph.kt:769-772`), release the TAA targets (not the programs) instead of only `clearHistory()`. Reallocation on reactivation is already handled by `ensureTargets` (`TaaRenderer.kt:232-247`).
- **When OIT goes inactive:** after `lastOitActive` is false, if `oit.targetsReady`, release the layer targets. `ensureTargets` re-creates them when OIT is active again (`OitRenderer.kt:119-178`).
- **On memory pressure:** after the existing texture + temp trims (`XelvicGlSurfaceView.kt:391-397`), request an idle-target trim from the render graph. The callback runs on the main thread; `GLSurfaceView`'s `queueEvent` is the established pattern for GL work from this thread (`XelvicGlSurfaceView.kt:660-683`). Do **not** call `glDelete*` directly from the callback. The GL-thread runnable should:
  - release TAA targets only if `!lastTaaActive`;
  - release OIT targets only if `!lastOitActive`;
  - release scene MSAA only if the resolved sample count for the current plan is 1 (or the MSAA target is already unused);
  - leave named `$scene`/`$rt:*`/`$mask:*` targets alone — they are the live pass graph, not cache.
- **Do not** trim targets that are still active. Freeing an active MSAA/TAA/OIT attachment mid-frame would either break the frame or force immediate reallocation churn; the governor's AA/OIT ladder is what makes them idle.

### 5.4 Memory-latch recovery

No change. `evaluateMemoryRecovery` (`ThermalMonitor.kt:290-323`) and its governor call (`PerformanceGovernor.kt:1134-1136`) are already delivered and headless-tested. Phase 3 verifies them on device in the soak/recovery run; it does not re-open the policy.

### 5.5 Acceptance (headless)

| # | Assertion |
|---|---|
| M1 | After TAA is shed, TAA target bytes fall to 0 and reactivation reallocates them; the frame after reactivation renders successfully |
| M2 | After OIT is shed, OIT target bytes fall to 0 and reactivation reallocates all four layers |
| M3 | MSAA release still happens when the plan resolves samples to 1; no double release |
| M4 | The memory-pressure callback queues GL work and never calls GL deletion from the main thread |
| M5 | Context loss / `discardAllReferences` paths still clear owner handles without invalid deletes |
| M6 | Golden render output is unchanged for a package that never demotes; active TAA/OIT output is unchanged when the feature stays active |
| M7 | `ownerTargetBytes` falls after an idle trim and the report shows the reduction; `engineOwnedGpuBytes` semantics are unchanged |

---

## 6. P3.4 — Soak harness and per-device baseline record

### 6.1 Soak scenario

Extend `tools/capture_device_evidence.py` with a `soak` scenario:

- `--scenario soak`, default duration **600 s** (10 min). The app is already running and has completed its warm-up; the run begins at `t = 0` only after a documented warm-up window (default 60 s) and records that boundary.
- Continuous logcat for the whole 10 min (existing streaming path, `capture_device_evidence.py:251-318`).
- At **t = 0, 2, 5, 8, 10 min**, start a **30 s** Perfetto trace (`FrameTracing.DEFAULT_DURATION_MS = 30_000`, `FrameTracing.kt:176-177`), pull it as `device_t000.pftrace` … `device_t600.pftrace`, and take `meminfo` + `dumpsys thermalservice` before/after each segment. Reads that overlap a trace must not be attributed to the trace window.
- One `surfaceflinger_latency` capture at t = 0 and t = 10 (the queue-stall question from H5); supplementary, not fatal.
- A `meta.json` written before the run: device model/fingerprint, Android version, core count, panel mode/refresh, brightness/auto-brightness state, battery level/charging, airplane mode, thermal start, package, APK path/mtime/size/hash, build time, and the Perfetto config hash. The existing procedure already records most of these by hand (`category9_device_validation_procedure.md` §2.1, §7); the soak run must make them machine-readable.
- **Scripted motion:** the audit asks for scripted motion so idle gaps cannot vary. There is no automated face-motion driver in the tree; `ReplayHarness` replays signal-layer landmarks only (`ReplayHarness.kt`). Phase 3 therefore defines a documented operator script (fixed distance/pose; timed still/slow-motion/fast-motion segments) recorded in `meta.json`. If a debug-only synthetic motion driver is approved later, it is a separate change. The plan does not pretend a human script is automated.
- The runner must refuse to finish on an empty/wrong-package artefact, a missing `XelvicPhase0` report, or a trace below the existing size guard (`capture_device_evidence.py:228-247`, `:376-387`).

### 6.2 Baseline record

Add a host-side analyser (`tools/analyze_soak.py` or equivalent) that consumes one soak directory and emits `baseline.json` + `baseline.md`:

| Section | Fields |
|---|---|
| Identity | Device, fingerprint, Android, cores, panel, build/APK hash, package, trace config hash, operator-motion script |
| Per segment (t = 0/2/5/8/10) | frame p50/p95/p99, `cpuFrameMs`, `bufferAcquireMs`, `gpuFrameMs`, `displayHz`, missed-vsync ratio |
| CPU state | CPU frequency/idle residency and per-thread state from the trace (supplementary; requires `trace_processor_shell`) |
| Thermal | status timeline, transition timestamps, headroom samples, lead time (P3.2) |
| Memory | total PSS, Java/native heap, per-category `dumpsys meminfo` rows, unattributed residual, `rtPoolBytes`, `textureCacheBytes`, `renderOwnerTargetBytes` |
| Governor | degradation/promotion events, reasons, final ladder position |
| Attribution | bottleneck verdict distribution and evidence strings |
| Gates | D8/D9/D10/D14 status: `PASS`, `FAIL`, `NOT RUN`, or `INCONCLUSIVE`, with the reason |

**Resident-RAM decomposition.** The engine's three PSS figures cannot explain 69.1 % of the reported total (Phase 0 evidence audit §3.7). The analyser must parse the per-category `dumpsys meminfo` lines already captured and print `unattributed = total - Σ(reported categories)`. It must not assign the residual to the engine or to any guessed owner. This does not change the engine's `residentRamMb`.

**Gates in the record.** D8 is `residentRamMb ≤ 150` (the reference target, not a Lens-attributable measurement; Phase 0 §8). D9 is `pgscan` trend only when `pageScanReclaim == MEASURED`; otherwise `NOT RUN`. D10 requires a thermal transition and an aligned trace; otherwise `NOT RUN`. D14 uses the t=10 vs t=0 p99 rule below. **The headless analyser uses in-app report-window medians; the five Perfetto traces are captured for trace-processor analysis and remain the authoritative source for device p99.**

### 6.3 Acceptance

- `--scenario soak` validates `--duration >= 600`, writes five traces and at least eleven point-in-time snapshots (before/after each segment plus the initial), and fails loudly on a missing or wrong-package artefact.
- The analyser is deterministic on a checked-in fixture: the same directory always produces the same `baseline.json` (modulo run identity), and a fixture with `UNAVAILABLE` reclaim produces `NOT RUN`, never `PASS`.
- The existing scenario contract test is updated from `{steady, coldstart, recovery}` to include `soak` with its default duration; the W8/W9 capture-contract tests (`tools/test_capture_device_evidence.py`) pass unchanged.
- No production code is needed for the analyser.

---

## 7. P3.5 — Verification and acceptance

### 7.1 Headless suite

Add to the existing 678-test baseline:

- P3.0: reclaim availability routing; thermal status/headroom report fields; (if Option A) buffer-starvation verdict.
- P3.1: T1–T9 above.
- P3.3: M1–M7 above.
- P3.4: capture-scenario contract; analyser fixture; `UNAVAILABLE` → `NOT RUN` behaviour.

**Gate:** full suite green, 0 failures; `check_hardcoding.py` PASSED; golden output unchanged for packages that never demote; no change to the Category 8 R0 contract test or the Phase 2 runtime-arbitration suite.

### 7.2 Device matrix

One run per class, never interleaved; each class in its own session with the procedure's fixed conditions (`category9_device_validation_procedure.md` §2.1):

1. **Entry-level / low-end** — `isLowRamDevice` or ≤ 3.6 GB or ≤ 4 cores (`ThermalMonitor.kt:55-71`).
2. **Mid-range** — the existing reference class (8 cores, 1080×2460, MIUI, panel capped to 60 Hz in prior captures).
3. **Flagship**.

If only one class is available, only that class's baseline is recorded; no cross-device claim is made.

### 7.3 Device gates and exact measurements

| Gate | Measurement | Pass criterion | Failure / not-run rule |
|---|---|---|---|
| **D14** sustained stability | Per 30 s trace at t=0 and t=10, frame-duration p99 from `Xelvic#frame` (trace processor); logcat `frameIntervalMs p99` as cross-check | `p99(t=10) ≤ 1.10 × p99(t=0)` per class, with the same motion script and panel state | If the two windows differ in panel/thermal state, `INCONCLUSIVE`, never `PASS` |
| **D10** thermal attribution | Align `Xelvic#thermal` slice timestamps with the frame curve and governor `demote:thermal` events | A status transition precedes or coincides with the governor response; the post-transition p99 increase is `≤ one display period` (cadence) | No transition in the run → `NOT RUN` |
| **D9** no reclaim ramp | `pgscanKswapdDelta` / `pgscanDirectDelta` trend over the soak | No monotonic ramp | `pageScanReclaim == UNAVAILABLE` → `NOT RUN`, never `PASS` |
| **D8** resident RAM | `residentRamMb` at settled segments + per-category decomposition | `≤ 150 MB` recorded; decomposition printed | Overshoot is `FAIL`; unattributed residual is reported, not assigned |
| **R3-1 CRITICAL shed** | Headless T4/T5 proof; device evidence only if a natural CRITICAL/EMERGENCY transition occurs | All heavy features shed within one dwell; content floor honoured | No transition → `NOT RUN` on device; headless proof still stands |
| **R3-3 memory response** | `renderOwnerTargetBytes` before/after TAA/OIT shed and a pressure event; `meminfo` corroboration | Owner bytes fall after the shed; no active target is freed; reactivation renders | If no feature is active in the run, the trim path is `NOT RUN` |
| **Recovery (C4)** | Recovery scenario or soak with `am send-trim-memory` + foreground | Latch → degradation → clear → promotion visible in logcat | No latch → `NOT RUN` (the tool already refuses to treat it as evidence) |

**D13:** `PRESENT_LIMITED` is implemented and telemetry-only; the baseline's attribution section may report it. Device trustworthiness still requires a capture that overlaps the present-limited window; the headless precedence tests are not device evidence.

### 7.4 What Phase 3 does **not** verify

- `maxActivationMs` (D4), `maxResidentRamMb` as an enforceable budget, total engine GPU memory as a declarable quantity.
- D2/D11/D12 (no instrumentation-off build), D3 (no forced GPU clock change), D6 (no pinned-30 Hz run), D7's full pacing clause, and any Category-8 AA/OIT cost-effectiveness claim.
- `maxFrameMsP95` on-device truth beyond the soak observations; the frame signal remains a vsync-derived interval.
- Cross-device generalisation from fewer than three classes.
- S2-1 analysis resolution below 320 at default; P98 Step 5; P93 battery/power; P53/P62 frame pacing.

A green headless suite means the policy is consistent. It is not device evidence.

---

## 8. Sequencing

```
P3.0.1 reclaim wiring ─┐
P3.0.2 thermal fields ─┼─► P3.2 headroom study ─► (policy only if gate passes)
                       ├─► P3.4 soak harness ─► P3.5 device acceptance
P3.1 thermal policy ───┤
P3.3 memory depth ─────┘
```

1. **P3.0.1 + P3.0.2 first.** They are small, telemetry-only, and unblock the soak and headroom study.
2. **P3.0.3 is decided in parallel.** Option B does not block the rest.
3. **P3.1 and P3.3 are independent and parallelisable.** P3.1 does not need a device; P3.3's trim path is JVM-testable with fake GL resources.
4. **P3.4 can be built in parallel with P3.1/P3.3**, but its device run happens after both land, because the soak must measure the new thermal and memory behaviour, not the old one.
5. **P3.2's policy is not part of Phase 3.** Only the study and gate are.
6. **P3.5 gates every step**, and the device half runs last, one class per session.

---

## 9. Risk register

| # | Risk | Mitigation |
|---|---|---|
| R1 | Thermal re-ordering breaks the existing ladder contract | Cause-aware `degradeOneStep`: thermal order only for `HEAVY`/`FLOOR`; frame/memory order unchanged; T8 pins it |
| R2 | CRITICAL batch bypasses the content floor or ceiling | Apply `clampToMinTier` first; never raise; T5 covers `minTier: B` |
| R3 | CRITICAL re-fires every dwell | `lastAppliedThermalAction`; T6 |
| R4 | Idle-target release frees an active attachment | Release only when the feature is inactive; GL-thread queue; M4/M5 |
| R5 | TAA/OIT reallocation churn after trim | Trim only when shed; reactivation is the normal `ensureTargets` path; M1/M2 |
| R6 | Memory accounting changes `engineOwnedGpuBytes` semantics | New `renderOwnerTargetBytes` field; existing field untouched; M7 |
| R7 | Soak p99 variance produces a false pass/fail | Fixed panel/brightness/thermal state; same motion script; `INCONCLUSIVE` when conditions differ |
| R8 | Reclaim counters unreadable | D9 `NOT RUN`, never `PASS`; analyser enforces |
| R9 | No natural thermal transition | D10 `NOT RUN`; do not fabricate a status in production |
| R10 | Headroom policy is uncalibrated | Study/gate only; no policy in Phase 3 |
| R11 | D13 remains unverified on device | Telemetry-only verdict; headless precedence tests prove the classifier, not the capture |
| R12 | Green suite read as device verification | §7.4 restated in the delivery note |
| R13 | Soak scope creep into Phase 5 gate registry | No `DeviceGoldenGates` changes; baseline record only |
| R14 | Human motion script is treated as automation | `meta.json` records the operator script; the report states it is human-driven |

---

## 10. Acceptance scorecard

| Criterion | Measurable target |
|---|---|
| P3.0.1 | Production attribution reaches `MEMORY_RECLAIM` when vmstat is readable; `UNAVAILABLE` evidence is never `false`/`0` |
| P3.0.2 | Report carries thermal status + headroom; headroom sampled ≤ 1 Hz; unavailable prints `n/a` |
| P3.0.3 | Delivered: `PRESENT_LIMITED` after compute causes, measured wait ≥ 50 % of frame p95, unavailable wait stays `UNKNOWN` |
| P3.1 | T1–T9 green; MODERATE existing test unchanged; CRITICAL floor applied once within one dwell; content floor honoured |
| P3.2 | Every transition in every soak has a lead-time/correlation row; no policy field reads headroom |
| P3.3 | M1–M7 green; owner bytes fall after idle shed; active path unchanged; no GL deletion off the GL thread |
| P3.4 | `soak` runs 10 min, five 30 s traces, ≥ 11 snapshots; analyser deterministic; `UNAVAILABLE` → `NOT RUN` |
| P3.5 | Full suite green (709), 0 failures; 16/16 tool tests; `check_hardcoding.py` PASSED; golden no-change; device matrix explicitly not claimed |
| P3.5 | D14/D10/D9/D8 recorded per class as `PASS`/`FAIL`/`NOT RUN`/`INCONCLUSIVE`, with the measurement named |
| P3.5 | §7.4 restated in the Phase 3 delivery note; no device verification is implied by a green suite |

---

## 11. Out of scope (restated for the implementing change)

- S2-1 analysis floor; P98 Step 5; P93 battery/power; P53/P62 frame pacing/pending-buffer detection.
- D4/LAT, D8 as an enforceable budget, total engine GPU memory as declarable.
- Any claim that D13 is device-trustworthy before a capture overlaps the present-limited window.
- Category-9 gate registry/device scorecards (Phase 5).
- Draco/LOD/scene streaming and authoring-time constraints (Phase 4/6).
- Any Category 8 render-contract change; any change making the frame signal FPT or GPU time.
- Any claim that the heap/thermal/soak numbers are calibrated before the device runs exist.

---

## 12. Delivery record — P3.0.1, P3.0.2, P3.0.3 Option A, P3.1, P3.3 (2026-12-16)

| Item | Delivered | Source |
|---|---|---|
| P3.0.1 reclaim availability | `Phase0Telemetry.onFrameEnd` now assigns `attributionInputs.reclaimAvailability = memory.pageScanAvailability`; a readable vmstat with rising pgscan reaches `MEMORY_RECLAIM`, an unreadable one stays `UNAVAILABLE` | `Phase0Telemetry.kt`; tests `Category9Phase0InstrumentationUnitTest.measuredReclaimAvailabilityReachesTheAttributor`, `unreadableReclaimIsUnavailableAndNeverReportedAsFalse` |
| P3.0.2 thermal report fields | `thermalStatus=<code>(<label>)` and `headroom=<value|n/a>` added to the periodic report; headroom is a ≤ 1 Hz platform forecast, availability `ESTIMATED`, reset with `resetSession()` | `Phase0Telemetry.kt`, `XelvicGlSurfaceView.kt` provider wiring; test `thermalStatusAndHeadroomAreReportedAndSampledAtMostOncePerSecond` |
| P3.0.3 Option A | New `Bottleneck.PRESENT_LIMITED`, fed by `bufferAcquireMs`/availability. It is evaluated **after** GPU/CPU/encoder/tracker checks, requires a measured wait ≥ 50 % of the p95 frame interval, and is telemetry-only. `Phase0Telemetry` feeds buffer p95 from the same 120-sample window as the frame interval | `BottleneckAttributor.kt`, `Phase0Telemetry.kt`; tests `attributorClassifiesEachDocumentedBottleneck`, `presentLimitedNeverMasksComputeGpuOrMissingEvidence` |
| P3.1 thermal severity | `ThermalActionLevel` (`NONE`/`GRADED`/`HEAVY`/`FLOOR`/`SUSPEND`). MODERATE keeps the graded ladder; SEVERE sheds AA→OIT→tier→texture→occluders before tracker/analysis; CRITICAL applies the floor atomically once; EMERGENCY/SHUTDOWN set `isEmergencyWorkloadSuspended` immediately (before the dwell) and then apply the floor. Content floor still wins; reset re-derives without clearing the thermal latch; non-emergency hysteresis is unchanged | `PerformanceGovernor.kt`; `Category9Phase3ThermalPolicyUnitTest` |
| P3.1 emergency-safe suspension | Render path skips filter/preload/still work and presents a transparent frame; `CameraSession` rejects analysis frames while suspended (proxy closed exactly once); `RenderGraph.onWorkloadSuspended` clears TAA history and marks both owners idle; resume is immediate below EMERGENCY | `XelvicGlSurfaceView.kt`, `CameraSession.kt`, `RenderGraph.kt`; governor + `CameraSession` tests |
| P3.3 owner accounting | `RtMemoryBudget.taaTargetBytes`/`oitTargetBytes`/`msaaTargetBytes`; `TaaRenderer`/`OitRenderer` owner estimates; `RenderGraph.ownerTargetBytes`; `CompositionSurface.estimatedMsaaBytes`; Phase-0 `renderOwnerTargetBytes` with explicit `ESTIMATED` for wired zero and `UNAVAILABLE` for unwired/negative | `RtMemoryBudget.kt`, `TaaRenderer.kt`, `OitRenderer.kt`, `RenderGraph.kt`, `CompositionSurface.kt`, `Phase0Telemetry.kt`; `Category9Phase3OwnerTargetsUnitTest` |
| P3.3 idle release | TAA targets release when TAA becomes/stays inactive (same frame, GL thread); OIT targets release when the peel is inactive; memory pressure queues an owner trim on the GL thread, re-checks the context generation, then drains the queued deletes. Active targets are never freed. Programs/geometry are kept, so reactivation is the existing `ensureTargets` path | `RenderGraph.kt`, `TaaRenderer.kt`, `OitRenderer.kt`, `XelvicGlSurfaceView.kt`; generation-guard and zero/estimates tests |
| P3.4 soak tooling | `capture_device_evidence.py --scenario soak`: 60 s warm-up, 30 s Perfetto windows at t=0/2/5/8/10 min, pre/post `meminfo` + `thermalservice`, `segments.json`, `meta.json` (device/build/APK identity). `analyze_soak.py` emits `baseline.json`/`baseline.md` with per-segment frame/memory/thermal/attribution data | `tools/capture_device_evidence.py`, `tools/analyze_soak.py`, `tools/test_analyze_soak.py` |
| P3.2 headroom tooling | The soak analyser reports every thermal transition's last headroom and lead time, plus headroom-vs-frame-p95 correlation. It is evidence only; no policy consumes headroom | `tools/analyze_soak.py`, `Category9Phase3ThermalPolicyUnitTest` for the policy boundary |
| P3.5 headless closure | Full suite, tool suite, debug build, corpus validation and hardcoding check are green. Device D8/D9/D10/D14 runs remain `NOT RUN`; no scorecard is claimed | See verification line below |
| BUG-01 | Exact bound-GL-thread predicate; lifecycle release queues when unbound; `markSurfaceLost()` makes surface destruction context-generation-safe; 4 lifecycle regression tests | `GlResourceOwner.kt`, `XelvicGlSurfaceView.kt`, `RtPool.kt`, `RenderGraph.kt`, `CompositionSurface.kt`; `Category9Phase3Bug01LifecycleUnitTest` |
| P3.5 device | **Not run.** No soak, no scorecard, no hardware acceptance | — |

**Verification actually executed:** `:app:testDebugUnitTest --offline` (**709/0**, 81 test classes),
`python -I -m unittest discover -s tools -p "test_*.py"` (**16/16**),
`:app:assembleDebug --offline` (BUILD SUCCESSFUL), `python -I tools/validate_package.py` over all 15
manifest-bearing bundled packages (15/15), `python -I tools/check_hardcoding.py
app/src/main/java/com/example/engine` (PASSED). The `filters/assets/` directory is not a package (no
manifest) and is not counted. No device run was performed; D8/D9/D10/D14 and the
CRITICAL/EMERGENCY/BUG-01 behaviour on hardware remain `NOT RUN`.
