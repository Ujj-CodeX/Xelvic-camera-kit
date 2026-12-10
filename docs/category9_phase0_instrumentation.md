# Xelvic Category 9 — Phase 0: Instrumentation Truth

**Scope:** the full Phase-0 instrumentation programme from `category9_snap7_performance_audit.md` §9, not the reduced GPU-timer + LAT slice.

- **Date:** 2026-12-10
- **Baseline:** `0484212` on `main`, plus uncommitted Category 8 R7 / device-regression work already in the tree.
- **Status:** Implemented, compiled, unit-tested headless. **No physical-device verification has been performed** — see §5.
- **Preserved contracts:** all Category-8 R0–R7 render contracts and formats; the Phase-0 five decisions; the D4/D5/D6/D7 governor rules; and the Category-9 Phase-1 corrections (S1-1, S3-1, S3-4, S2-3).

---

## 1. What Phase 0 set out to fix

The audit's S1-2 is the driver: **no instrument could see the actual bottleneck.** Verified at baseline by exhaustive grep over `app/src/main/java`:

| Capability | Baseline occurrences |
|---|---|
| `android.os.Trace` / `Trace.beginSection` | **0** |
| `Perfetto` / `atrace` / `simpleperf` | **0** in code (2 gate *description strings* only, `DeviceGoldenGates.kt:73,76`) |
| GPU timer queries (`glBeginQuery`, `EXT_disjoint_timer_query`, `GL_TIME_ELAPSED`) | **0** |
| `Debug.getPss` / `Debug.MemoryInfo` | **0** |
| `FrameMetrics` / `OnFrameMetricsAvailableListener` | **0** |
| `/proc/` reads, `kswapd`, `pgscan` | **0** |
| `eglSwapInterval` / frame-pacing API | **0** |

The consequences the audit named, all still true at baseline: the governor's overload signal is a Choreographer-vsync interval (`XelvicGlSurfaceView.kt:746-770`), not FPT and not GPU time; `drawCpuDurationMs` is explicitly a debug-only stat; and a healthy 30 Hz device reads ≈33 ms and can never accumulate the 34 ms promotion headroom.

---

## 2. Architecture

One new package, `com.example.engine.debug`. Every platform dependency sits behind a small interface so the instruments' **state machines** are testable on a headless JVM — which matters, because the behaviours that are easy to get wrong (asynchronous GPU reads, disjoint handling, capability gating) are exactly the ones a device-free test can otherwise not reach.

```
Phase0Telemetry                      ← per-frame hub + availability report
├── FrameTracing                     ← android.os.Trace sections (+ PerfettoConfig generator)
├── GpuFrameTimer                    ← async, one-frame-late, disjoint-aware  ⟵ GpuTimerBackend
├── ProcessMemorySampler             ← PSS (measured) + engine bytes (estimated) + pgscan ⟵ ProcessMemoryBackend
├── ActivationTimer                  ← LAT: package-ready → first presented frame
├── FramePacingMonitor               ← display cadence, missed-vsync ratio
└── BottleneckAttributor             ← evidence-based verdict + justification string
```

Production backends: `GlTimerQueryBackend` (GLES30 + `EXT_disjoint_timer_query`), `AndroidProcessMemoryBackend` (`Debug.MemoryInfo`, `Runtime`, `/proc/vmstat`, `ActivityManager`), `AndroidTraceSink`.

**Clock domain.** Everything uses `FrameClock.elapsedRealtimeNs()` (`AnalysisFrame.kt:42`), the engine's existing monotonic base. No wall-clock value enters a measurement, so no metric can be skewed by a clock change and all are mutually comparable.

---

## 3. Requirement-by-requirement delivery

| Requirement | Delivery | Evidence |
|---|---|---|
| Consistent monotonic clock domains | Every instrument takes `FrameClock.elapsedRealtimeNs` | `ActivationTimer.kt:14`, `Phase0Telemetry.kt:24` |
| GPU timing asynchronous | Results read only via `GL_QUERY_RESULT_AVAILABLE`; no `glFinish`, no waiting read | `GpuFrameTimer.kt:120-160` |
| GPU timing non-blocking | Result read one frame late, by construction | `GpuFrameTimer.kt:106`, test `gpuTimerReadsResultsAsynchronouslyWithoutEverBlocking` |
| GPU timing capability-gated | Extension string **and** a real query-creation probe; absent ⇒ permanently `UNAVAILABLE` | `AndroidTelemetryBackends.kt:112-140`, test `gpuTimerIsPermanentlyUnavailableWhenTheCapabilityIsAbsent` |
| GPU timing disjoint-aware | Disjoint event discards all in-flight results | `GpuFrameTimer.kt:162-180`, test `gpuTimerDiscardsInFlightSamplesOnADisjointEvent` |
| CPU frame-processing time (FPT) | `cpuFrameMs` = measured `onDrawFrame` CPU span, separate from the governor's debug-only `drawCpuDurationMs` | `XelvicGlSurfaceView.kt` onFrameEnd, `Phase0Telemetry.kt:88` |
| LAT | `ActivationTimer`, start = `GPU_RESOURCES_BUILT` + `SHADERS_WARMED` | `ActivationTimer.kt`, test `activationTimerMeasuresReadyToFirstPresented…` |
| Display cadence | `FramePacingMonitor` from minimum observed vsync spacing | `FramePacingMonitor.kt:63-72` |
| Frame pacing / jank | `missedVsyncCount` / `missedVsyncRatio` at 1.5× cadence | `FramePacingMonitor.kt:78-82` |
| Process memory | PSS + Java/native heap | `AndroidTelemetryBackends.kt:36-56` |
| Engine-owned GPU estimate | `RtPool.totalAllocatedBytes` + `TextureCache.totalBytes`, reported **estimated** | `XelvicGlSurfaceView.kt` field init, `ProcessMemorySampler.kt:100` |
| Perfetto tracing | Section set at the documented points | `FrameTracing.kt`, call sites below |
| Perfetto config | Generated, 10 MB × cores, documented category set | `FrameTracing.kt:150-190` |
| Thermal telemetry | `THERMAL` section on every status transition | `ThermalMonitor.kt:203-214` |
| `kswapd`/`pgscan` | Delta sampler over `/proc/vmstat` | `ProcessMemorySampler.kt:132-152` |
| Measured vs estimated vs unavailable | `MetricAvailability` on every metric + `availabilityReport()` | `InstrumentationSupport.kt:24-32` |
| No per-frame allocation | Pre-allocated rings; interned pass-section names; rate-limited PSS | `RollingStats.kt`, `FrameTraceSections.passSection`, `ProcessMemorySampler.maybeSample` |
| Telemetry ≠ governor policy | Nothing in `Phase0Telemetry` is read by the governor | §4.1 |

### 3.1 Trace-section call sites

| Section | Site | Thread |
|---|---|---|
| `Xelvic#frame` | `XelvicGlSurfaceView.onDrawFrame` | GL |
| `Xelvic#renderFrame` | `CompositionSurface.renderFrame` / `renderFrameMulti` | GL |
| `Xelvic#pass:<id>` (per pass) | `RenderGraph.kt:904` / `:1425` | GL |
| `Xelvic#yuvConvert` | `MediaPipeFaceGeometryProvider.kt:~2960` | analysis |
| `Xelvic#encodeFeed` | `VideoRecorderPipeline.kt:~700` | GL |
| `Xelvic#thermal` | `ThermalMonitor.reportThermalStatus` | caller |

`Xelvic#analyze`, `#faceInference`, `#smooth`, `#encodeDrain`, `#swap` and `#latency` are **reserved but not emitted** — see §5.

---

## 4. The one policy-adjacent change, and why it is here

The brief says "keep telemetry separate from governor policy changes during Phase 0" and, separately, "verify that package-triggered governor resets preserve device capability constraints and active thermal/memory pressure." Those two requirements meet in `PerformanceGovernor.reset()`.

**At baseline, `reset()` cleared the memory-pressure latch** (`isMemoryPressured = false; thermalMonitor.clearMemoryPressure()`). Phase 1 (item e) began calling `reset()` from the live path on every Lens switch, which turned that into a live defect: switching Lens on a memory-starved device silently released the pressure latch and the new Lens restarted at full quality.

**Fix.** `reset()` now discards *session* state only and re-syncs — never clears — the *device-environment* latches:

- capability plane — immutable `val`, never touched; runtime tier re-derived from it, so a reset can never place the tier above what the hardware measured;
- thermal status — re-synced from the monitor;
- memory pressure — re-synced from the monitor, released only at `CameraController.onResume()` (the foreground boundary), which is the only point the device's memory situation has actually changed.

The stale comment claiming memory pressure "has no natural clear path from Android" was wrong — `CameraController.kt:409` is exactly that path — and has been corrected in both files.

This is a **deliberate, minimal deviation** from "no policy changes": it is a correctness fix to a regression the Phase-1 wiring introduced, it is what the brief's own verification requirement asks for, and it touches no threshold, no ladder position and no hysteresis constant. Negative-controlled — reverting it fails exactly the two memory-pressure tests and nothing else.

### 4.1 Evidence that Phase 0 is telemetry-only

Nothing in `Phase0Telemetry`, `GpuFrameTimer`, `ProcessMemorySampler`, `ActivationTimer`, `FramePacingMonitor` or `BottleneckAttributor` is referenced by `PerformanceGovernor`, `TierPolicy` or any render decision. The single connection to the render graph is a read-only byte count (`rtPool.totalAllocatedBytes`). The PASS/FAIL criterion that follows: a Phase-0 build must render byte-identically to a Phase-0-free build, and the existing 524-test suite — which includes golden-output and pass-order assertions — passes unchanged.

---

## 5. Instrumentation limitations

Stated plainly; none of these is worked around by reporting a plausible-looking number.

1. **LAT is not glass-to-glass.** The end point is the end of `onDrawFrame`, which is where `GLSurfaceView` submits the buffer; the real present happens up to one display period later. LAT is accurate to ~±1 vsync (16.7 ms at 60 Hz), and it measures *this* device — the reference's 650 ms threshold transfers, its published number does not.
2. **GPU query results are 32-bit.** Android exposes `glGetQueryObjectuiv`, not the 64-bit `…ui64vEXT`. Elapsed nanoseconds are exact below ~4.29 s and wrap above it; such a sample is discarded rather than mis-reported (`MAX_RELIABLE_QUERY_NS`).
3. **Pending-buffer oscillation is genuinely `UNAVAILABLE`.** `GLSurfaceView` exposes no buffer-queue depth, so the reference's 1↔2 oscillation cannot be measured from the engine. Reported as unavailable — never as a proxy, never as zero.
4. **Display cadence is `ESTIMATED`.** Derived from minimum vsync spacing; a panel that never presents at its nominal rate would be underestimated. Requires two distinct vsyncs before it reports at all.
5. **Engine-owned GPU bytes are `ESTIMATED`.** The engine's own `w × h × bpp` model. Drivers pad, tile and compress; the true figure may differ materially. Never presented as measured.
6. **`/proc/vmstat` may be unreadable** on a locked-down kernel; that is recorded as unavailable (`vmstatUnavailable`), not as zero reclaim. Reading it allocates the file's lines, so it is rate-limited to ~1 Hz alongside PSS, never per-frame.
7. **Face-inference has no trace section — deliberately.** Inference is dispatched asynchronously and completes on a different thread. `android.os.Trace` sections are thread-local, so a begin/end pair spanning that hand-off would render as a broken span and actively mislead. Inference cost is carried as the already-measured `inferenceMs` number instead. The same reasoning reserves `#analyze`, `#smooth` and `#encodeDrain`.
8. **Thread-local section depth.** The tracer's depth guard is per-thread (`ThreadLocal`), because a single shared counter would let the analysis thread's `end` close the GL thread's section.
9. **The Perfetto config is generated and unit-tested as text, not validated by a capture.** It is not claimed to have been accepted by `perfetto`/`record_android_trace` on a device.
10. **The reference's `< 1 %` trace-overhead claim is not verified locally.** It cannot be, without a device.

---

## 6. Test results

Headless JVM, Robolectric where a `Context` is needed. Run with `:app:testDebugUnitTest --offline`.

| Suite | Tests | Result |
|---|---:|---|
| `Category9Phase0InstrumentationUnitTest` (new) | 24 | **pass** |
| `GovernorResetDeviceEnvironmentUnitTest` (new) | 6 | **pass** |
| Whole suite | **554** | **0 failures, 0 errors, 0 skipped** |

Whole-suite count moved 524 → 554 (+30 new). Every previously-passing test still passes, including the golden-output, pass-order and `lastExecutedPassRecords` assertions — which is the concrete evidence for §4.1.

**Negative controls performed** (each fix reverted, test re-run, fix restored):

| Reverted change | Result |
|---|---|
| `reset()` memory-pressure preservation | 2 failures, both memory-pressure tests, correct messages; thermal test still passed (confirming thermal was already preserved and only pressure was being cleared) |
| S1-1 AA plan wiring (Phase 1) | 2 failures, correct messages |
| S3-1 OIT ladder step (Phase 1) | 1 failure |
| S3-4 session reset (Phase 1) | 1 failure |
| S2-3 RT-pool trim (Phase 1) | 1 failure |

**Build and hygiene:** `:app:assembleDebug` → `app-debug.apk` (139 MB) built successfully. `python -I tools/check_hardcoding.py` → PASSED, zero filter-specific identifiers in engine sources.

---

## 7. Remaining gaps (explicitly not done)

1. **No device verification of any kind.** Every number Phase 0 can produce is unvalidated on hardware. This is the dominant gap.
2. **The governor still does not consume any Phase-0 signal.** By design — Phase 1+ work. In particular a `DISPLAY_CAPPED` verdict is computed but the governor will still mistake a 30 Hz panel for an overloaded device.
3. **Analysis-resolution floor correction still deferred** (audit S2-1), pending calibration. `DEFAULT_MIN_ANALYSIS_LONG_PX` remains 320, so 256/224 are unreachable at defaults.
4. **Preview quality reduction remains an open capability** (audit S3-1/P98): `isPreviewQualityReduced` is still a HUD-only flag, retained for a future dynamic scene-resolution implementation rather than removed.
5. **Owner-specific memory trimming is unresolved** (audit S2-3). The Phase-1 `RtPool.trimToFraction` frees only the *temporary* pool; MSAA attachments (`CompositionSurface`), TAA history (`TaaRenderer`) and OIT peel targets (`OitRenderer`) are owned outside it and still have no trim path. The audit's claim that `RtPool` holds those is wrong.
6. **`#swap` and `#latency` sections not emitted.** Present/frame-pacing attribution is inferred from the vsync cadence rather than marked at a swap boundary, because `GLSurfaceView` performs the swap outside the engine's reach.
7. **Reserved-but-unemitted sections** (`#analyze`, `#faceInference`, `#smooth`, `#encodeDrain`) — see §5.7.
8. **Predictive thermal headroom** (audit S2-2) is still HUD-only; Phase 0 does not sample `ThermalManager` headroom into telemetry.
9. **`LatencyProbe` CSV was not extended** with the new Phase-0 columns. The hub reports through `report()` (now to logcat, §9); unifying the two telemetry surfaces into one CSV remains a follow-up.

---

## 8. Measurable physical-device acceptance criteria

Three device classes, never interleaved (thermal). Conditions per the audit §10.3: fixed brightness, auto-brightness off, refresh pinned, battery ≥ 50 % with charging state recorded, airplane mode, cold-vs-warm start recorded via `dumpsys thermalservice`, app data reset and force-stop between runs, scripted motion.

| # | Criterion | How measured | Pass |
|---|---|---|---|
| D1 | GPU timing is genuinely available | `gpuFrameMs` non-NaN and `sampleCount` grows over a 30 s capture | reported on **all three** classes with a timer-capable driver |
| D2 | GPU timing never stalls a frame | `cpuFrameMs` p95 with instrumentation on vs off | within 2 % (no synchronous read) |
| D3 | Disjoint handling is correct | `disjointDiscardCount` across a 30 s capture; force a GPU clock change | 0 on a stable device; a forced change discards rather than reporting a garbage interval |
| D4 | LAT is inside the hard budget | `latMs` on the entry-level device | **< 650 ms** |
| D5 | Cadence estimate matches the panel | `displayHz` vs the pinned refresh rate from `dumpsys display` | within ±2 Hz |
| D6 | `DISPLAY_CAPPED` is correctly identified | pin the panel to 30 Hz with a light workload | verdict is `DISPLAY_CAPPED`, **not** an overload verdict |
| D7 | Frame pacing is visible | Perfetto 30 s capture at t = 0/2/5/8/10 min | frame-time curve, per-thread state and CPU state residency present; missed-vsync ratio matches the visible jank |
| D8 | Resident RAM is inside the reference budget | `residentRamMb` at steady state | **≤ 150 MB** |
| D9 | No memory-reclaim ramp under sustained load | `pgscanKswapdDelta` / `pgscanDirectDelta` over a 10-minute soak | no monotonic ramp |
| D10 | Thermal transition is attributable | `Xelvic#thermal` section aligned against the frame-time curve | status change precedes the frame-time change, not the reverse |
| D11 | Trace overhead is inside the reference claim | `cpuFrameMs` p95 with tracing on vs off | **< 1 %** |
| D12 | Instrumentation does not change output | golden-image hash with Phase 0 on vs off | identical (§4.1) |
| D13 | Attribution is trustworthy | `bottleneck=` verdict vs an independent RenderDoc/AGI or simpleperf read on a scripted scenario | agrees; where signals are missing it says `UNKNOWN` rather than guessing |
| D14 | Soak stability (needs Phase 3 for a full protocol) | 10-minute scripted soak, p99 at t = 10 min vs t = 0 | within 10 % |

**Prerequisite:** Category-8 device verification is still outstanding, and the audit (§10.4) makes it a prerequisite for the AA/OIT device gates. It does not block D1–D14, which are Phase-0 telemetry checks, but it remains the other open thread.

---

## 9. Step 0 addendum — getting the numbers off the device

Phase 0 computed its metrics but had **no sink**: `report()` returned a string that nothing printed. Device verification needs it in a stream an engineer can pull, so two small pieces were added. Both are telemetry-plumbing only; neither touches a decision.

### 9.1 Periodic logcat report

`Phase0Telemetry` now emits `report()` to logcat every **2 s**, gated and rate-limited:

- gated on `isLoggingEnabled`, which `XelvicGlSurfaceView` sets from `BuildConfig.DEBUG` — so a **debug APK emits with no setup** (what verification needs) and a release build is silent by construction;
- rate-limited rather than per-frame: `report()` builds strings and formats floats, so emitting it 60×/s would be a real cost, not a diagnostic;
- the **Perfetto config is emitted once**, first, on the same stream — so a capture session has the exact config for that device's core count alongside the measurements it produced;
- wrapped so a logging failure can never break a frame.

```bash
adb logcat -s XelvicPhase0          # live
adb logcat -d -s XelvicPhase0 > phase0.log   # after a run
```

### 9.2 `tools/perfetto_phase0.cfg`

Canonical capture config, generated by `PerfettoConfig.build(REFERENCE_CORE_COUNT, appPackage)`.

**The `atrace_apps` bug this fixed.** The generator previously hardcoded `atrace_apps: "com.example"`, while the app module's real `applicationId` is `com.aistudio.xelvic.krvpmz`. A capture taken with that config would have contained kernel and system tracks only — **every `Xelvic#*` section silently absent, and nothing would have failed**. `appPackage` is now a required parameter (`Context.packageName` at runtime), so the engine holds no host-specific literal and the config cannot silently point at the wrong process.

`checkedInPerfettoConfigMatchesTheGenerator` asserts the file is byte-identical to the generator (LF-normalised), so the file cannot drift from the code that documents it — negative-controlled by perturbing one line and confirming the failure.

```bash
adb push tools/perfetto_phase0.cfg /data/local/tmp/perfetto.cfg
adb shell perfetto --txt -c /data/local/tmp/perfetto.cfg -o /data/misc/perfetto-traces/run.pftrace
adb pull /data/misc/perfetto-traces/run.pftrace
```

The file is generated for 8 cores. On a device with a different core count, take the config from the logcat line emitted alongside the report rather than editing the file.

### 9.3 Status of the caveats

§5 limitations are unchanged by this addendum — in particular the config is still **not device-verified**, and D1–D14 in §8 remain entirely unrun.
