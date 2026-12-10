# Category 8 — Integrated device regression correction (P1/P2)

Root-cause record for the defects exposed by physical-device testing at Tier A after the
R0–R7 implementation. The JVM baseline was green before this pass (503/503) and stayed green after
it (509/509), which is exactly why the first finding below is *not* something the JVM suite could
have caught.

**Status:** implementation complete. **Device verification outstanding** — see §7. Category 8 stays
open until the integrated device gates in §7 pass.

---

## 1. Confirmed root causes

| # | Defect | Root cause | Where |
|---|---|---|---|
| 1 | 15 × fragment shader compile failures: `0:5: S0032: no default precision defined for variable 'uOitInvViewport'` | The OIT injection runs immediately after `#version 300 es`, i.e. **before** the shader's own `precision mediump float;`. GLSL ES 3.00 fragment shaders have no default float precision (`int`/`sampler2D` do), so the injected `uniform vec2 uOitInvViewport;` was an unqualified float declaration at line 5. Three variants × five `RenderGraph` initialisations = 15 failures. | `MaterialRegistry.buildOitFragmentShader` (603), `FS_UNLIT` (29) |
| 2 | Silent OIT fallback on a missing variant | With a peel variant at `0`, `ModelRenderer` bound the linear program and `applyOitUniforms` was a no-op (no `uOitEnabled` uniform). The peel pass renders with blending disabled and depth writes on, so those fragments were written **undiscarded into every layer**, and the nodes were then skipped in the sorted pass. Defect 1 therefore corrupted the frame as well as logging errors. | `OitPolicy.isProgramAvailable` (55), `RenderGraph` (766, 884) |
| 3 | GL handles of a destroyed context deleted against the new one | `onContextRecreated` called `rtPool.releaseAll(null)`; with a null owner `RtPool.deleteTargetGlResources` issues **direct `glDelete*`** calls (RtPool 448-455). The names belong to the dead context, so this could delete unrelated live objects whose names were reused — the "filter restoration" symptom. The adjacent comment already stated the opposite contract. | `RenderGraph` (374), `RtPool.discardAllReferences` (240) |
| 4 | `call to OpenGL ES API with no current context` | Ownership could be re-bound: `GlResourceOwner.bindGlThread()` unconditionally adopted the calling thread, and `releaseGlResourcesOnGlThread` called it before issuing GL deletes. Any off-thread caller became "the GL thread" and every later teardown then ran GL calls from a thread with no current context. Separately, `OffscreenRenderer.releaseEglOnly` ignored a failed `eglMakeCurrent` and proceeded to `glDelete*`. | `GlResourceOwner` (55, 69), `CompositionSurface` (272), `OffscreenRenderer` (2309) |
| 5 | GL-thread violation telemetry polluted | `isOnGlThread()` increments `crossThreadViolationCount`, but it was used as a benign predicate by main-thread callers (`XelvicGlSurfaceView.onStop`/`release`, `RtPool.deleteTargetGlResources`). Every pause inflated the counter that is supposed to reveal real violations. | `GlResourceOwner.isBoundGlThread` (69) |
| 6 | Renderbuffer leak on release | `GlResourceOwner.releaseAll` cleared the renderbuffer set without deleting the objects (textures/buffers/VAOs/programs were deleted). | `GlResourceOwner.releaseAll` (259) |
| 7 | Repeatable `MediaMuxer.stop()` after a failed stop | `finalizeMuxerIfStarted` latched only on success (`muxerFinalized`). A `stop()` that threw left `muxerStarted = true`, so `releaseEncoderResources()` / `reset()` could call `stop()` a second time — the only duplicate/retry path in the pipeline, and the plausible source of the MPEG4Writer warnings. It cannot recover a half-finalised container anyway. | `VideoRecorderPipeline.finalizeMuxerIfStarted` (1644) |

---

## 2. Corrections

### 2.1 OIT shader generation (defects 1, 2)

- `uOitInvViewport` is declared `uniform highp vec2` — the same explicit-qualification pattern R4c
  already uses for `uLogDepthFC`. `int`/`sampler2D` keep their language defaults. The injection point
  is unchanged, so the peel contract (§R7) is untouched: same four layers, same discard rule, same
  composite.
- **Fail closed on a missing variant.** `OitPolicy.isProgramAvailable(type, template, unlit, lambert,
  pbr)` encodes which variant a node will actually bind (sprites → unlit; `pbr@1` → pbr with the
  lambert fallback; `lambert@1` → lambert; unknown template → both unlit and pbr, because a GLB can
  resolve `pbr@1` at draw time). `RenderGraph` now requires it in the peel partition **and** requires
  `MaterialRegistry.hasAnyOitProgram` for `lastOitActive`. A node without a peel variant stays in the
  sorted pass — never written into a layer it cannot peel.
- The three peel programs are now tracked by `GlResourceOwner` at both `init` and
  `onContextRecreated`, so they are released with the rest instead of leaking.

### 2.2 Context-loss and ownership (defects 3, 4, 5, 6)

- `RtPool.discardAllReferences()` replaces `releaseAll(null)` on the context-loss path: it forgets
  every handle and issues **no GL calls**. Deleting a dead name against the new context is invalid;
  the memory died with the old context.
- `GlResourceOwner.bindGlThread()` is now **sticky** and returns `Boolean`. An already-bound owner
  never adopts another thread; a non-owner gets `false`.
- `releaseGlResourcesOnGlThread()` fails closed when the caller is not the owner — it releases
  nothing, leaves the allocation flags set, and the GL thread can still perform the release. GL
  teardown can no longer be driven from a thread without a current context.
- `isBoundGlThread()` is the non-mutating predicate; the main-thread diagnostic call sites use it.
  `isOnGlThread()` keeps its counting semantics for real violations.
- `releaseAll()` now deletes tracked renderbuffers before clearing the set.
- `OffscreenRenderer.releaseEglOnly()` only runs its GL teardown when `eglMakeCurrent` succeeded;
  otherwise the handles die with the context and `eglDestroyContext` proceeds.

### 2.3 Recording finalization (defect 7)

- `finalizeMuxerIfStarted()` flushes pending samples, then clears `muxerStarted` **before** calling
  `muxer.stop()`, so the attempt is single-shot: a throw can never be retried by
  `releaseEncoderResources()`/`reset()`. The session verdict still comes from `muxerFinalized`
  (false on failure → error + output discarded), so this changes diagnostics, not correctness.
- The recording pipeline is otherwise untouched: `stopRecording` remains `@Synchronized` and
  idempotent via `lastResult`, and the drain/EOS ordering (EOS → drain → `muxer.stop()` → codec
  stop/release → surface → muxer release) is unchanged. The observed performance baseline
  (≈59.5 GL FPS, 29.3 encoder FPS, 593/593 submitted-to-encoded) is not on this path.

---

## 3. Corrected execution flows

### OIT program build (per `MaterialRegistry.init` / context recreation)

```
#version 300 es
uniform int uOitEnabled;        // int has a fragment default
uniform int uOitPass;
uniform sampler2D uOitPrevDepth; // sampler2D has a default
uniform highp vec2 uOitInvViewport;  // ← explicit: no float default exists here
    precision mediump float;     // the shader's own statement, now after the injection
...
void main() {
    if (uOitEnabled == 1) { ... discard ... }   // inside the body
```

### Frame partition → peel (fail-closed)

```
partition: oitEligible = OitPolicy.isEligibleNode(...)
                       && materials.oitProgramAvailableFor(type, template)
scene frame: lastOitActive = explicitCamera && sceneDepthTexId != 0
                          && camera.oitLayers non-empty && materials.hasAnyOitProgram
peel: for each eligible node -> render into 4 layers -> composite (unchanged)
sorted pass: draws every node that was NOT peeled
```

### Context loss

```
onSurfaceCreated(new context)
  -> onContextLostAndRecreated()
       rtPool.discardAllReferences()      // forget dead names, no glDelete
       resourceOwner.onContextLost()      // clear queues + tracking, generation++
       materials.init() ...               // recompile (incl. OIT variants)
       re-init renderers, re-upload textures
```

### Release

```
ON_STOP (main) -> queueEvent(releaseTask)
  GL thread: onStop() -> releaseGlResourcesOnGlThread()
       bindGlThread() == false -> return (fail closed; no GL from a foreign thread)
       else -> onReleaseSurfaceGlResources(); renderGraph.release()
```

---

## 4. Tests

`Category8DeviceRegressionUnitTest` (6 tests) — pinned against the device defects, not the JVM happy
path:

| Test | Catches |
|---|---|
| `oitVariants_declarePrecisionForEveryInjectedFloat` | Every injected float declaration before the shader's precision statement is qualified, for all three variants; `#version` stays first. Would have failed on defect 1. |
| `oitVariants_keepThePeelContractIntact` | Uniforms/discard rule survive; injection lands inside `main`; single injection |
| `oitPolicy_keepsNodesInTheSortedPassWhenTheirVariantIsMissing` | Availability matrix incl. the pbr→lambert fallback and the GLB-unknown case (defect 2) |
| `glResourceOwner_ownershipIsStickyAndProbesDoNotPolluteTheCounter` | Re-binding refused; diagnostic probe does not count (defects 4, 5) |
| `glResourceOwner_offThreadProbeStillCountsRealViolations` | `isOnGlThread` keeps enforcing + counting |
| `rtPool_discardAllReferencesDropsHandlesWithoutDeleting` | Discard path never deletes (defect 3) |

`Category8R7OitUnitTest` updated: OIT now fails closed when no peel variant compiled (the JVM
harness compiles none), so its activation test asserts the fail-closed path.

---

## 5. Verification

| Check | Result |
|---|---|
| Focused device-regression | **6/6** |
| Full suite | **509/509**, 68 classes, 0 failures/errors/skips |
| `:app:assembleDebug` | **BUILD SUCCESSFUL** |
| `check_hardcoding.py` | **PASSED** |

---

## 6. Cross-phase regression audit

| Phase | Contract | Status |
|---|---|---|
| R1 | Camera/Layer/RT graph, explicit binding | Untouched; R1/R1.2/R1.3b/R1.3d suites green |
| R2 | Live/Capture/Overlay split | Untouched; R2 suites green |
| R3 | MSAA + resolve | Untouched; MSAA allocations only read by the budget model |
| R4 | Depth/Early-Z/log depth | Untouched; log-depth injection still explicitly qualified |
| R5 | Rigid TAA + history | `TaaRenderer` untouched; context-loss path still resets its targets |
| R6 | FP16/ASTC/telemetry/governance/budget | `releaseAll` fix adds renderbuffer deletion; budget model untouched |
| R7 | Four-layer OIT | Same contract; compile + fail-closed corrections |
| Multi-face / filter switch / still / video | — | Suites green; still-capture release path hardened |

---

## 7. Physical-device retesting checklist

Corrections marked **D** below cannot be proven by JVM tests and require the device.

| # | Check | Measure | Pass criteria | Needs device |
|---|---|---|---|---|
| 1 | OIT shader compile | logcat after 5+ cold starts and 5 background/foreground cycles | **zero** `S0032` / `Shader compile error` lines; `programUnlitOit/LambertOit/PbrOit` non-zero | **D** |
| 2 | OIT visual | package with `oitLayers` and intersecting translucent props, rotated | no order-dependent popping; ≤4 layers; HUD shows `OIT: 4L` | **D** |
| 3 | OIT-off baseline | same package with `oitLayers` removed | byte-identical to the R0 sorted output (golden comparison) | **D** |
| 4 | Context loss | force "don't keep activities", rotate, multi-window, 10 cycles | zero `call to OpenGL ES API with no current context`; preview + filter restore; no black frames | **D** |
| 5 | Resource balance | `dumpstate`/GPU memory across 10 cycles | no monotonic growth in RT/texture counts; `crossThreadViolationCount` stays 0 | **D** |
| 6 | Camera preview restore | open camera → home → return, ×10 | preview resumes within 1 s; active filter preserved; no stale-frame window | **D** |
| 7 | Still capture | capture during and after a lifecycle cycle | valid image, correct shared-context behaviour | **D** |
| 8 | Recording finalization | record 30 s, stop from UI; stop again; background mid-record | exactly one `MediaMuxer.stop()` per session (instrument or log); MP4 plays; **no** MPEG4Writer duplicate/invalid stop | **D** |
| 9 | Recording baseline | 60 s record at Tier A | ≈59.5 GL FPS, ≈29.3 encoder FPS, 593/593 submitted-to-encoded (within ±2 %) | **D** |
| 10 | Multi-face | two-face scene, lifecycle cycle | both faces render/restore | **D** |

---

## 8. Remaining risks / unresolved

1. The 15 compile failures are explained by defect 1 (3 variants × 5 initialisations); if the count
   reappears with a different line number, the injected block ordering is the next suspect.
2. Defect 4's exact trigger (which off-thread path adopted ownership on the device) is not identified
   from the log; the corrections make **every** adoption path fail closed, so the trigger no longer
   matters functionally — but the *origin* should be confirmed from a fresh log (`crossThreadViolationCount`,
   and whether the warning appears before or after the first `ON_STOP`).
3. P2's warning is plausibly explained by defect 7, but the device log did not include the muxer
   state. If warnings persist, capture `MediaMuxer` state at stop; do not add further speculative
   changes.
4. `CompositionSurface.onStop` still relies on `queueEvent` reaching the GL thread; if a task is left
   unexecuted after the GL thread stops, resources are released on the next creation path
   (`onSurfaceCreated` → context-loss recovery) rather than lost. Unmeasured on device.

---

## 10. Second pass — the persistent EGL error (device log 13:17:46.482)

After the first pass the OIT compile errors were gone, but the EGL error persisted **on the GL
thread (1143)**, 11 ms before `GlResourceOwner` logged its release. That disproves the assumption
behind the first pass: **GL thread ownership does not imply a current EGL context.** `GLSurfaceView`
destroys the EGL surface/context on the GL thread during pause, so a task queued on that thread can
still run afterwards with no context current.

### 10.1 Exact offending call path

`XelvicGlSurfaceView.onStop()` queued the release and then called `super.onPause()` immediately, so
the queued task could run *after* EGL teardown:

```
ON_STOP (main thread)
  queueEvent(releaseTask)          // releaseTask: transparentOverlaySurface.onStop(); singleSceneSurface.onStop()
  super.onPause()                  // GLSurfaceView.onPause() -> GL thread destroys EGL surface/context
GL thread (possibly after teardown)
  releaseTask
   -> CompositionSurface.onStop() -> releaseGlResourcesOnGlThread()
      -> onReleaseSurfaceGlResources()
      -> RenderGraph.release()                                    [RenderGraph.kt:514]
           materials.release()                                    [RenderGraph.kt:520]  <-- unguarded
           occluder.release()                                     [RenderGraph.kt:526]  <-- unguarded
           for (m in loadedGlbModels.values) m.release()          [RenderGraph.kt:530]  <-- unguarded
           resourceOwner.releaseAll()                             [RenderGraph.kt:531]  -> logs at .493
```

Three entry points issued `glDelete*` with **no context check**, unlike every sibling renderer
(which either queue through `GlResourceOwner` or guard on EGL):

| Site | Unguarded calls |
|---|---|
| `MaterialRegistry.release` (1142) | 13 × `glDeleteProgram` (unlit/lambert/pbr/faceTexture/occluder, log variants, OIT variants) |
| `OccluderPass.release` (578) | `releaseEllipsoid` ×3 + box/faceMesh VAO/VBO/IBO |
| `GlbLoader.GlbModel.release` / `GlbMesh.release` | model textures + per-mesh VAO/VBO/IBO/skin/morph |

### 10.2 Corrections

- **`GlContextGuard`** — one shared, instrumentation-carrying probe for "is an EGL context current
  on this thread?", with `missingContextDeletionSkips` counting every destruction entry point that
  could not delete. Non-zero on device now *proves* cleanup ran after detachment instead of being
  silent.
- **All three sites are now context-aware**: with a `GlResourceOwner` the deletions are queued and
  drained on the GL thread; without one they are issued only when a context is current. Handles are
  dropped either way — the objects died with that context — so ownership stays intact and nothing is
  leaked into the new context.
- **Pause sequencing**: `onStop()` and `release()` now wait (bounded, 500 ms) for the queued cleanup
  to complete **before** `super.onPause()`. The pause request is what triggers EGL teardown, so
  leaving it unset until cleanup has finished is what guarantees a live context. The wait is bounded
  so a wedged GL thread cannot block the main thread; on timeout the guards above still fail closed.
- `RenderGraph.release()` and `OffscreenRenderer` route the occluder and GLB releases through the
  owner.

### 10.3 Tests and verification

| Test | Covers |
|---|---|
| `releasePaths_skipGlDeletionWhenNoContextIsCurrent` | `OccluderPass.release()` and `MaterialRegistry.release()` record a skip instead of deleting; with a current context they delete normally |
| `occluderRelease_withOwner_takesTheQueuePathRegardlessOfContextState` | Owner present → queued, never skipped |
| `glContextGuard_counterIsMonotonicAndResettable` | Instrumentation contract |

The JVM harness exposes a stub EGL context, so the "no context" branch is reached through
`GlContextGuard.contextProbeOverride` (a test-only seam; production never sets it).

| Check | Result |
|---|---|
| `Category8DeviceRegressionUnitTest` | **9/9** |
| Full suite | **512/512**, 68 classes |
| `:app:assembleDebug` | BUILD SUCCESSFUL |
| `check_hardcoding.py` | PASSED |

### 10.4 Additional device criteria for this pass

| # | Check | Pass criteria |
|---|---|---|
| 11 | Background/foreground ×10 with a filter loaded | zero `no current context` lines; `GlContextGuard.missingContextDeletionSkips` — report the value (0 = cleanup always ran with a live context; >0 = cleanup raced EGL teardown and was safely skipped) |
| 12 | Log ordering | `GlResourceOwner` release log must no longer follow an EGL error from the same GL thread |
| 13 | `ON_STOP` latency | the bounded wait must not add >500 ms; measure the gap between `onStop` entry and `super.onPause()` |
| 14 | Resource balance after the above | no monotonic growth in tracked textures/buffers/programs; no duplicate allocations after 10 cycles |



| Change | File |
|---|---|
| OIT precision qualification; peel-program availability | `engine/render/MaterialRegistry.kt` |
| `isProgramAvailable` | `engine/render/OitPolicy.kt` |
| Fail-closed activation + partition; discard on context loss; OIT program tracking | `engine/render/RenderGraph.kt` |
| Sticky thread ownership; non-mutating probe; renderbuffer release | `engine/render/GlResourceOwner.kt` |
| `discardAllReferences`; non-mutating probe use | `engine/render/RtPool.kt` |
| Release fails closed off-thread | `engine/render/CompositionSurface.kt` |
| Non-mutating probe use | `engine/render/XelvicGlSurfaceView.kt` |
| EGL teardown only with a current context | `engine/photo/OffscreenRenderer.kt` |
| Single-shot muxer finalization | `engine/capture/VideoRecorderPipeline.kt` |
| Tests | `app/src/test/java/com/example/Category8DeviceRegressionUnitTest.kt` |## 11. Source map

| Change | File |
|---|---|
| Shared context probe + skip instrumentation | `engine/render/GlContextGuard.kt` (new) |
| OIT precision qualification; peel-program availability; guarded program release | `engine/render/MaterialRegistry.kt` |
| `isProgramAvailable` | `engine/render/OitPolicy.kt` |
| Fail-closed activation + partition; discard on context loss; OIT program tracking; owner-routed occluder/GLB release | `engine/render/RenderGraph.kt` |
| Context-aware mesh release with owner queueing | `engine/render/OccluderPass.kt` |
| Context-aware model/mesh release | `engine/render/GlbLoader.kt` |
| Sticky thread ownership; non-mutating probe; renderbuffer release | `engine/render/GlResourceOwner.kt` |
| `discardAllReferences`; non-mutating probe use | `engine/render/RtPool.kt` |
| Release fails closed off-thread | `engine/render/CompositionSurface.kt` |
| Pause/release sequencing (bounded wait before EGL teardown); non-mutating probe use | `engine/render/XelvicGlSurfaceView.kt` |
| EGL teardown only with a current context; owner-routed GLB release | `engine/photo/OffscreenRenderer.kt` |
| Single-shot muxer finalization | `engine/capture/VideoRecorderPipeline.kt` |
| Tests | `app/src/test/java/com/example/Category8DeviceRegressionUnitTest.kt` |
