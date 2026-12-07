# Category 8 R3 — MSAA

Execution record for **R3** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1).

**Status:** R3 implemented for the live/video `$scene` path. Still-photo parity is implemented in
R3.1 ([`category8_r3_1_still_photo_msaa.md`](category8_r3_1_still_photo_msaa.md)) using the same
sample policy and resolve-before-readback flow.

---

## 1. Scope

- Per-target MSAA on the **`$scene`** target, canonical 9-stage pass graph only.
- Samples: **2× or 4×**, selected by the declared target.
- `whenRequired` disables MSAA when the scene camera has no 3D content (model / faceMesh /
  occluder) — 2D-only filters report `Disabled`.
- Tier `disableMsaa` can demote MSAA per quality tier.
- Multisample colour + D24 depth renderbuffers; resolve to the pool-owned single-sample `$scene`
  texture **before** post, custom, overlay and presentation.
- `GL_MAX_SAMPLES` clamps the requested sample count; `<2` falls back to disabled.

Validated but rejected in R3: TAA (R5), MSAA on non-`$scene` targets, MSAA on `r8`, MSAA with a
custom `passes` graph, `depthTexture`/`stencil`.

---

## 2. Execution

```
executePass1Background:
  $scene pool target      -> single-sample resolve destination
  msaaSceneFbo            -> RGBA8 + D24 multisample draw target
  scene draw              -> msaaSceneFbo
RenderGraph:
  content stages          -> msaaSceneFbo
  before POST/OVERLAY/
  CUSTOM_PASS             -> glBlitFramebuffer(msaa -> $scene)
  post/custom             -> $scene texture
onAfterRenderGraph:
  resolve if post was tier-disabled
  present $scene texture (scaled to display)
  video recorder reads $scene FBO (resolved)
```

`RenderGraph.resolveSceneMsaaIfNeeded()` is idempotent per frame and exposed for the composition
surface's post-render presentation path. `lastSceneMsaaResolved` is the telemetry signal.

---

## 3. Tests

`Category8R3MsaaUnitTest` (4 tests):

| Test | Covers |
|---|---|
| `msaaPolicy_selectsSamplesFor3DAndDisablesFor2DWhenRequired` | 4× 3D, 1× 2D, always 2×, disabled, tier disable |
| `tierDisableMsaa_isParsedAndHonoured` | `tiers[].disableMsaa` → `EffectiveTierConfig` |
| `validator_acceptsSceneMsaaAndRejectsUnsupportedForms` | scene MSAA accepted; TAA/non-scene/r8/custom rejected; capability |
| `renderGraph_resolvesMultisampleSceneBeforePost` | Resolve happens before POST; no-op without MSAA |

Device gates: edge-staircase metric on a rotating 3D prop at 4× (≥30% improvement), 2D-only filter
shows no frame-time delta, live/video parity, resolve cost within the p95 budget, no alpha/depth
artifacts.

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R3MsaaUnitTest" `
  --tests "com.example.Category8R2_2CaptureResolutionUnitTest" `
  --tests "com.example.Category8R1_2bMultiCameraUnitTest" `
  --tests "com.example.Category8R1_2ResourceBindingUnitTest" `
  --tests "com.example.Category8R2LiveCaptureOverlayUnitTest" `
  --tests "com.example.Category8R1RenderResourcesUnitTest" `
  --tests "com.example.Category8R0ContractLockUnitTest" `
  --console=plain --offline
```

Expected focused: R3 **4/4** + R2.2 3 + R1.2b 6 + R1.2a 6 + R2 5 + R1 15 + R0 9 = **48/48**.
Full suite expected **433/433** (previous 429 + 4 R3 tests).

---

## 4. Acceptance mapping

| Criterion | R3 status |
|---|---|
| A3.1 MSAA resolves; `GL_MAX_SAMPLES` fallback | **Met in code** |
| A3.2 Edge metric ≥30% at 4× | **Device gate** |
| A3.3 2D-only filters report Disabled | **Met** (`whenRequired` policy) |
| A3.4 Live/video/still parity | **Met in code** — still path shares the policy and resolve flow (R3.1); device visual parity gate |
| A3.5 p95 budget + tier demotion | Tier demotion met; p95 device gate |
| A3.6 Alpha preserved / no artifacts | **Device gate** |

---

## 5. Not in R3

| Item | Phase | Status |
|---|---|---|
| MSAA in still-photo `OffscreenRenderer` | R3.1 | Done — [`category8_r3_1_still_photo_msaa.md`](category8_r3_1_still_photo_msaa.md) |
| MSAA on named RTs / non-scene cameras | Deferred | Pending |
| TAA | R5 |
| Depth resolve / sampleable depth | R4 |

---

## 6. Source map

| Change | File |
|---|---|
| MSAA sample policy | `engine/render/MsaaPolicy.kt` |
| Tier `disableMsaa` | `engine/scene/CompiledEffect.kt`, `engine/governor/TierPolicy.kt`, `engine/pkg/Compiler.kt` |
| Validator MSAA gates | `engine/pkg/PackageValidator.kt` |
| `render.msaa@1` | `engine/pkg/CapabilityRegistry.kt` |
| Resolve before post/overlay/custom | `engine/render/RenderGraph.kt` |
| Multisample scene FBO + resolve hooks | `engine/render/CompositionSurface.kt` |
| Tests | `app/src/test/java/com/example/Category8R3MsaaUnitTest.kt` |
