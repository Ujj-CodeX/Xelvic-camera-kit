# Xelvic Category 9 — Phase 6 Delivery Record

- **Date:** 2026-12-21
- **Scope:** `category9_phase6_implementation_plan.md` §2 **P6.0** and §3 **P6.1** (authoring-hygiene
  tooling, all-package validation, and headless deterministic signal/scene replay). Optional
  workstreams O6.1–O6.4 were **not** implemented.
- **Status:** P6.0 and P6.1 delivered and focused headless checks green. No device run, no full JVM
  suite, no GL/render change, and no `xfilter/3` schema key added.
- **Preserved:** existing `budgets` declarations and compatibility paths; valid glTF core attribute
  formats are never flagged; ASTC sibling PNG/JPG/WebP fallbacks are runtime assets, not orphans;
  intentional transparency (alpha blend, masks, face textures, sprites, semi-transparent content) is
  never flagged as empty space.

## Delivered rules

| Rule | ID | Engine (`PackageBudgets` / `GlbCensus`) | Tool (`validate_package.py`) |
|---|---|---|---|
| P28 animation length | `budget.animationLength` | WARN when any declared animation clip exceeds 18 s (`accessor.max`) | Mirrored |
| P31 attribute format | `budget.vertexFormat` | WARN when a primitive attribute is outside the glTF 2.0 core format table; valid FLOAT POSITION/NORMAL/TANGENT and valid FLOAT/reduced TEXCOORD/COLOR/WEIGHTS are silent | Mirrored |
| P18 duplicate textures | `budget.textureDuplicate` | WARN on identical declared image bytes within a package | Mirrored |
| P18 empty-space textures | `budget.textureEmpty` | Tool-only (no image decoder added to the app); WARN when an opaque-use PNG has >50 % transparent padding; skips alpha-intentional assets, semi-transparent pixels and ASTC fallbacks | Implemented |
| P33 orphan/source artefacts | `budget.orphanFile` | WARN for regular files not referenced by any manifest string, with byte size; ASTC sibling fallback excluded | Mirrored |
| P33 all-package check | — | — | New `tools/package_hygiene.py` (exits non-zero only on validation errors); wired into CI |

**No runtime change:** all engine additions are advisory warnings emitted from the existing
`validateContent` path; validity, error paths, compiled budgets and rendering are unchanged. The
existing Phase 2 GLB test fixture was corrected to carry valid `componentType`/`type` fields so valid
glTF formats stay silent.

## Files

| Path | Action |
|---|---|
| `app/src/main/java/com/example/engine/pkg/GlbCensus.kt` | Modified — animation duration and attribute-format census |
| `app/src/main/java/com/example/engine/pkg/PackageBudgets.kt` | Modified — P28/P31/P18-duplicate/P33 WARN rules |
| `tools/validate_package.py` | Modified — mirrored rules plus tool-only `textureEmpty` |
| `tools/package_hygiene.py` | **New** — all-package validator summary |
| `tools/test_authoring_hygiene.py` | **New** — 6 host-only tests and shipped-corpus run |
| `.github/workflows/ci.yml` | Modified — all-package hygiene step (existing 5-package checks kept) |
| `app/src/test/java/com/example/Category9Phase6AuthoringHygieneUnitTest.kt` | **New** — 5 focused JVM tests |
| `app/src/test/java/com/example/Category9Phase2BudgetEnforcementUnitTest.kt` | Modified — valid GLB fixture format; corpus budget test tolerates `budget.orphanFile` |
| `docs/category9_phase6_delivery_record.md` | This record |

## P6.1 — deterministic replay (headless signal/scene half)

Additive only to `engine/debug/ReplayHarness.kt`; existing `verifyJitter` / `verifyFastMotion` /
`verifyLifecycle` / `runFullVerification` are unchanged.

- **Versioned script format (`formatVersion = 1`)** — JSON with `generator`, `source`, `dtNs`,
  `renderOffsetNs`, `startTimestampNs` and ordered frames (`timestampNs`, image geometry,
  `isFrontCamera`, `isTracking`, 478×3 `landmarks`, 16-float `rawPoseMatrix`, `blendshapes`,
  `modelSha256`, 9-float `imageToViewTransform`). Timestamps come from the script; shape and
  version are validated with named `IllegalArgumentException`s.
- **Replay API** — `ReplayHarness.parseScript`, `replayScript(script, effect?)` and a JSON-text
  overload returning `ReplayScriptReport` with `signalDigest`, optional `sceneDigest`,
  `combinedDigest`, per-frame `lifecycleStates` and `sceneVisibleNodeCounts`. Frames feed
  `SignalPipeline.processSnapshot` and `getPredictedState(timestamp + renderOffsetNs)`; when a
  `CompiledEffect` is supplied, the pure-JVM `SceneEvaluator.evaluate` runs on the predicted state.
  Digests cover quantised numeric outputs only (`stateReadyNs` excluded), labelled
  `signal/scene deterministic replay`; no frame-time/FPS/RAM/GPU fields and no GL path.
- **Fixtures** — `app/src/test/resources/replay/{steady_jitter,fast_motion,lifecycle}.json`,
  explicitly labelled synthetic.
- **Tests** — `Category9Phase6ReplayHarnessUnitTest` (5): determinism across runs for signal and
  scene digests, signal-only replay with no scene digest, lifecycle lost/reacquire states,
  perturbed-pose negative control changing all digests, and format-version / landmark-shape
  rejection.
- **Documented limit:** the format cannot capture camera/HAL or tracker-internal state; recording a
  real bug needs an instrumented device export, which is out of scope.

## Verification performed (focused, headless)

| Check | Result |
|---|---|
| `python -m unittest tools.test_authoring_hygiene tools.test_face_mask_guidance tools.test_astc_validation tools.test_pass_usage` | **15/15 passed** |
| `python tools/package_hygiene.py app/src/main/assets/filters` | **23/23 valid, 22 warnings (all `budget.orphanFile` source artefacts), 0 failures** |
| Gradle `Category9Phase6AuthoringHygieneUnitTest` | **5/5 passed** |
| Gradle `Category9Phase2BudgetEnforcementUnitTest` | **26/26 passed** |
| Gradle `Category9Phase4FaceMaskGuidanceUnitTest` + `Category9Phase4MipmapAstcUnitTest` (prior focused run) | Passed (included in 43-test run; single fixture failure above fixed and re-run) |
| Gradle `Category9Phase6ReplayHarnessUnitTest` | **5/5 passed** |
| Gradle `SignalStep2UnitTest` (existing `ReplayHarness` contract) | **12/12 passed** |
| `python tools/check_hardcoding.py` | **PASSED** |
| CI workflow YAML parse | **OK** |
| Full Gradle suite / device runs | **Not run in this pass** |

## Not claimed

No item is rejected by the new rules; tool-only pixel analysis is not enforced at install; the
replay format proves signal/scene determinism only (not rendering or performance, and synthetic
fixtures are not device recordings); O6.1–O6.4 (Draco, distance LOD, scene streaming, render/perf
replay) remain unimplemented; no device or performance claim is made.
