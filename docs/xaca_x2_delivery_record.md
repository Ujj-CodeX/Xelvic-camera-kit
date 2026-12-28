# XACA X2 — Device Intelligence and Capability Foundation Delivery

- **Date:** 2026-12-26
- **Branch:** `XACA` (approved published branch; no new branch, `main` untouched)
- **Baseline:** `15e089a` (`low device implmeentation standby`)
- **Scope:** X2 only — typed device capability snapshot, provenance, stable cache/invalidation, unknown-safe handling, transient workload evidence, existing-telemetry correlation, focused tests.
- **Not in X2:** ExecutionPlan/resolver (X4), `xfilter/4` schema/contract (X3), tier transitions, filter appearance, rendering, tracking cadence, analysis resolution, installer/loader changes, device tests.

## 1. Approved decisions recorded

The eight binding X1 approval decisions are recorded in `docs/xaca_architecture_migration_plan.md` §1.1. In particular:

- Legacy package behaviour remains on an explicit compatibility path; legacy B/C visual differences are never certified equivalents.
- `xfilter/4` is the new opt-in contract/variant schema; backward compatibility is retained.
- Required visual semantics are hard compatibility requirements; authored conditional visibility, animations, triggers, face lifecycle and user parameters are preserved.
- Performance Index is an optional discovery hint only, never a sole selection criterion.
- Runtime controls require visual certification; uncertified variants are debug/testing only.
- MediaPipe, two-face tracking, prediction contracts, thermal safeguards and memory/lifecycle ownership are preserved.
- Stable hardware capability is separate from transient workload, thermal state and per-lens performance.
- A scoreable baseline is required before the first behavioural runtime migration; BUG-09 failures stay visible and separately tracked.
- Use `XACA`; do not create another branch or modify `main`.

## 2. Files delivered

### New production files

- `app/src/main/java/com/example/engine/capability/CapabilityModels.kt`
  - `CapabilityReading<T>` with `MEASURED` / `ESTIMATED` / `UNAVAILABLE` provenance and unknown-safe `valueOrNull`.
  - `CapabilityCompatibilityKeys` (engine, package schema, model hash, topology, OS SDK, GL renderer/vendor, device, SoC, app version code).
  - Typed dimensions: `GraphicsCapability`, `ComputeCapability`, `MemoryCapability`, `CameraDisplayCapability`, `ThermalCapability`.
  - `DeviceCapabilitySnapshot` with `unknown(...)` fallback and schema version.
  - `TransientWorkloadEvidence` (per-lens workload/thermal/telemetry evidence, never stable cache).
- `app/src/main/java/com/example/engine/capability/DeviceCapabilityStore.kt`
  - `CapabilityCacheStorage` boundary; `SharedPreferencesCapabilityStorage`; `InMemoryCapabilityStorage` test implementation.
  - JSON codec for snapshot/readings.
  - `DeviceCapabilityStore` with schema/version/key-aware invalidation and malformed-cache clearing.
- `app/src/main/java/com/example/engine/capability/DeviceCapabilityProbe.kt`
  - `ProbeInputs`, `CapabilityProbe`, `DeviceCapabilitySnapshotBuilder`.
  - `AndroidCapabilityProbe` using free platform queries only (ActivityManager, Runtime, PackageManager, DisplayManager, Build, GLES requirement); no synthetic workload, no score/threshold.
  - `AndroidCapabilityKeys` using `BuildConfig`, `UvRegistry.PINNED_MODEL_SHA256` and `UvRegistry.TOPOLOGY_ID`.
- `app/src/main/java/com/example/engine/capability/DeviceIntelligence.kt`
  - Stable snapshot load/probe/refresh and `onGlContext(renderer, vendor)` cache update.
  - `captureTransient(...)` reads existing `Phase0Telemetry`, `PerformanceGovernor.publishedQualityPlan` epoch/package, `BottleneckAttributor`, `FramePacingMonitor`, `GpuFrameTimer`, `ProcessMemorySampler`, and `TrackerTelemetry`; no duplicate telemetry windows.
  - Uses `QualityPlan.epochId` as `lensEpochId` when a published plan exists and `Phase0Telemetry.epochId` as `telemetryEpochId`.

### Modified production file

- `app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt`
  - Adds `deviceIntelligence` (stable cache/probe) and calls `onGlContext(renderer, vendor)` once in `onSurfaceCreated` alongside the existing `DeviceProfile` classification.
  - Adds read-only `captureTransientWorkloadEvidence()`; nothing calls it in the frame loop, and it does not alter governor/tier/rendering/tracking behavior.

### Tests

- `app/src/test/java/com/example/X2DeviceCapabilityFoundationUnitTest.kt` (8 tests):
  - provenance factories and unknown-safe `valueOrNull`;
  - unknown snapshot has no fabricated values;
  - measured/estimated/unavailable probe provenance;
  - missing signals stay unavailable (not false/zero);
  - stable cache round-trip and invalidation on OS version/GL renderer change;
  - malformed cache clearing;
  - GL context update/persist;
  - transient evidence correlation from existing Phase0 telemetry/tracker telemetry (epoch/package/provenance/unknown handling).

## 3. Reuse and non-changes

Reused without modifying behavior: `DeviceProfile.classify`, `ThermalMonitor.isEntryDevice`, `Phase0Telemetry` (`availabilityReport`, epochs, percentiles), `FramePacingMonitor`, `GpuFrameTimer`, `ProcessMemorySampler`, `BottleneckAttributor`, `TrackerTelemetry`, `PerformanceGovernor.publishedQualityPlan`, `QualityPlan.epochId`, and `UvRegistry` model/topology constants.

Explicitly unchanged:

- `PerformanceGovernor` tier transitions, dwell/promotion, thermal FLOOR/SUSPEND, memory pressure handling.
- `TierPolicy`, `QualityPlan` publication semantics, package schema, manifests, filter appearance, rendering, tracking cadence and analysis resolution.
- No `ExecutionPlan`, resolver, certification, variant selection, or `xfilter/4` work.
- No synthetic startup benchmark, no calibrated index or threshold.
- Installer/loader security and rollback findings are recorded under the X4 prerequisite in `docs/xaca_architecture_migration_plan.md` §7.2, not changed in X2.

## 4. Verification

| Check | Command / scope | Result |
|---|---|---|
| Focused X2 + device-capability regression | `:app:testDebugUnitTest --tests com.example.X2DeviceCapabilityFoundationUnitTest --tests com.example.Category9LowEndWs1DeviceClassificationUnitTest --tests com.example.Category9Phase2DeviceCapabilityUnitTest --offline` | **28/28 passed, 0 failures** (X2 8, WS-1 8, Phase 2 device capability 12) |
| Debug build | `:app:assembleDebug --offline` | **BUILD SUCCESSFUL**; `app/build/outputs/apk/debug/app-debug.apk` produced |

The first focused run failed 3 X2 tests because `org.json` returned default nulls without Robolectric (`isReturnDefaultValues = true`); the test class now uses `RobolectricTestRunner`/`@Config(sdk = [34])`. The final run above is green. No full-suite run and no device test were performed.

## 5. Device and follow-up notes

- This delivery is headless-only; no device capability score or benchmark claim is made.
- The latest device evidence remains unscored and is not an X2 baseline (`device_evidence/20261226-125105-steady/meta.json`).
- Before the first behavioural runtime migration (X4/X5), capture a scoreable baseline and keep the 4 documented BUG-09 failures visible/tracked.
- X4 must not assume the capability snapshot is an ExecutionPlan: X2 deliberately stops at stable evidence and transient correlation.
