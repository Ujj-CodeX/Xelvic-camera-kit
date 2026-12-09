# Category 8 R6 — Formats, telemetry and runtime hardening

Execution record for **R6** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), following R5
([`category8_r5_taa.md`](category8_r5_taa.md)).

**Status:** hardening, FP16 post/RT formats, RT/AA telemetry, governor AA demotion, the GLES 3.0
install guard and ASTC container support are implemented. **OIT and sRGB were deferred here** with
the rationale in §6; **OIT was delivered as its own phase, R7**
([`category8_r7_oit.md`](category8_r7_oit.md)), which is the state of record for A6.1. Full suite at
the time of this phase: **473/473**.

---

## 1. Scope

| Item | Status |
|---|---|
| RT budget + pass-graph cycle/order validation (A1.6) | Implemented — declared + internal buffers (§2.1) |
| FP16 (`RGBA16F`) named render targets + FP16 post ping-pong | Implemented |
| `RG16F` public targets | Rejected (TAA owns its velocity target internally) |
| RT/AA telemetry (`RenderDiagnostics` + HUD line) | Implemented |
| Governor AA demotion (TAA → MSAA → off) before visual tier | Implemented |
| GLES 3.0 install guard | Implemented |
| ASTC raw container upload + sibling-image fallback | Implemented |
| sRGB framebuffer/sampling pipeline | Deferred (§6) |
| Four-layer OIT | Deferred here (§6) → **delivered in R7** |

---

## 2. Validation hardening

`PackageValidator` / `RenderGraphContract`:

- **RT byte budget**: the footprint of a 1080×1920 reference viewport is estimated by
  `RtMemoryBudget` and rejected above `MAX_RT_BYTES_1080P = 128 MB`. R6 estimated **declared
  targets only** (format BPP + 4 B/px depth, ×scale²); a later audit found that this under-counted
  MSAA and every internal buffer, and the model now covers both — see §2.1.
- **Pass graph**: `$rt:` writes must have a single producer, and a pass may not read an `$rt:` that
  is written by a later pass — reported as a cycle / out-of-order graph.
- **Formats**: `rgba16f` is accepted on named targets only; `$scene` stays `rgba8`; `rg16f` is
  rejected for public post chains.

### 2.1 Budget model (corrected)

`RtMemoryBudget` derives every term from a traced allocation path; no term is a fixed allowance.

| Term | Formula (reference 1080×1920) | Allocation site |
|---|---|---|
| Declared targets | `px(scale) × (formatBPP + 4 depth)` | `RtPool.allocateTarget` |
| Scene MSAA attachments | `px(full) × 8 × samples` | `CompositionSurface.ensureSceneMsaa` |
| TAA buffers | `px(full) × 28` (velocity 8 + resolve 4 + 2×history 8) | `TaaRenderer.ensureTargets` |
| OIT layers | `px(full) × 32` (4 × (RGBA8 + D24)) | `OitRenderer.ensureTargets` |
| Post ping-pong | `px(chain) × 4` per resident cache key, ≤ 4 keys | `PostRenderer.resize` |
| Post effect temps | `px(chain) × 4` at ½ (skinSoften/bilateral) and ¼ (softFocus) | `RtPool.acquireTemp` |
| Region masks | `px(½) × 1` per mask id (pass `$mask:` refs, material/node mask refs, post-node regions) | `RegionMaskPass.evaluateMaskToRtPool` |

Corrections applied:

- **MSAA sample count (F1)**: a scene target declaring `msaa` now budgets its multisampled colour
  **and** depth attachments (`× samples`, `MsaaPolicy` clamping: declared 2–4, else
  `MAX_SAMPLES`). The declared single-sample `$scene` remains the resolve destination, so it is
  counted once and not double-counted.
- **Internal buffers (F2)**: TAA, OIT, the post ping-pong cache, post effect temps and region masks
  are now in the budget. Each is counted only when the manifest causes it (`antialiasing: taa`, a
  camera `oitLayers` entry, a post chain, a declared effect, a referenced mask).
- **AA mutual exclusivity**: MSAA and TAA cannot be active at once, so the budget takes the larger
  term and never their sum; a TAA target's `msaaSamples` is treated as its demotion fallback.
- **Attachment sharing**: the TAA velocity target attaches the declared `$scene` depth texture, so
  the TAA term carries no depth bytes.
- **Traced sizes over declarations**: the live `$scene` target is acquired at the render size with
  `scaleFactor = 1.0f`, so its declared `resolutionScale` is not applied to it; named RTs are
  scaled (`RenderGraph.renderCameraContent`). The model follows the allocation.
- **Untriggered chains**: the canonical `POST_NODES` stage calls `renderPass` unconditionally, so a
  canonical graph always carries one scene ping-pong key even with no post nodes; a per-camera chain
  is only budgeted when that camera has a layer-selected post node.

Outside the model, because the manifest does not determine them: display-surface/window FBOs, the
still-photo `OffscreenRenderer` path (sized by capture resolution) and texture allocations.

## 3. FP16 formats

- `RtPool` gains `RGBA16F(8 B/px)` and `RG16F(4 B/px)`; allocation maps to
  `GL_RGBA16F`/`GL_RG16F` with `GL_HALF_FLOAT`.
- `RenderGraph` maps a declared target format to the pool format for camera targets and custom-pass
  writes.
- `PostRenderer` ping-pongs in `RGBA16F` when the caller's target is FP16 (`pingPongFormatFor`),
  keeping a chain FP16 end to end; the scene target remains `RGBA8`. The ping-pong cache key now
  includes the internal format (still capped at 4 pairs).

## 4. Telemetry and governance

- `RenderGraph.diagnosticsSnapshot()` returns `RenderDiagnostics(renderTargetCount,
  totalRenderTargetBytes, sceneSamples, antiAliasing, taaActive, taaHistoryGeneration,
  depthTextureId)` with `toHudLine()`.
- `DebugOverlay.renderDiagnosticsLine` renders that line above the gizmo; `CameraScreen` feeds it
  from the live `RenderGraph`.
- `PerformanceGovernor` demotes AA as **Step 1c**, before any visual-tier change: TAA off → MSAA
  off → then the existing tier/LOD/occluder steps. The flags are applied as overlays on the
  published `EffectiveTierConfig` (`disableTaa`/`disableMsaa`) so every render path sees them in one
  epoch. Promotion restores MSAA then TAA last. `reset()` clears them.

## 5. Runtime guard and ASTC

- `AndroidManifest.xml` declares `<uses-feature android:glEsVersion="0x00030000"
  android:required="true" />`, so GLES 2-only devices are filtered at install time.
- `AstcSupport` parses the 16-byte `.astc` container (magic, block footprint, dimensions) and maps
  the 14 LDR block sizes to their GLES 3.0 compressed formats.
- `TextureCache` uploads `.astc` payloads with `glCompressedTexImage2D` when
  `GL_EXT_texture_compression_astc_ldr` / GLES 3.2 is present, skipping compressed textures beyond
  the tier cap. Otherwise it falls back to a sibling `.png`/`.jpg`/`.jpeg`/`.webp`; if none exists
  the load fails closed.

## 6. Deliberate remainder: OIT and sRGB

**OIT** was deferred at R6. A correct four-layer mode needs per-fragment depth peeling (or stencil
layer assignment) plus multi-output transparent shaders; a weighted-blended substitute would not
match Snap's four-layer contract, and shipping a half-verified depth peel without device
validation carries a high visual-regression risk. At R6, `oitLayers` therefore stayed rejected, no
`render.oit@1` capability was advertised, and transparency kept the R0 renderOrder+z sort, so the
OIT-off baseline was unchanged (A6.1's "OIT-off matches R0" holds by construction).

R6 left OIT deferred; **R7 implemented it** ([`category8_r7_oit.md`](category8_r7_oit.md)): opt-in
`cameras[].oitLayers`, four depth-peel layers, `render.oit@1`, and the same OIT-off guarantee.

**sRGB** is a documented deviation. The existing material and post shaders already perform explicit
sRGB encode/decode (gamma 2.2/1.2.2) in shader math rather than through `GL_SRGB8_ALPHA8` sampling
or a framebuffer sRGB enable (which GLES 3.0 does not expose without `EXT_sRGB_write_control`).
Switching the pipeline wholesale would regress every existing golden, so A6.4 stays documented as
"intentional deviation" until a package needs a dedicated sRGB target format.

---

## 7. Tests

`Category8R6HardeningUnitTest` (7 tests):

| Test | Covers |
|---|---|
| `validator_enforcesFp16NamedTargetsAndRtBudget` | rgba16f named-only, rg16f rejected, 128 MB budget |
| `validator_rejectsPassCyclesAndAmbiguousWrites` | cycle/out-of-order reads, duplicate producers, valid order |
| `rtPool_fp16ByteAccounting` | RGBA16F/RG16F byte sizes + depth |
| `postPingPongFormat_matchesTargetInternalFormat` | FP16/RGBA8/R8 ping-pong selection |
| `renderGraph_diagnosticsSnapshot_reportsAaAndTargets` | TAA/MSAA/off telemetry + HUD line |
| `manifest_declaresGles30Feature` | `glEsVersion=0x00030000`, `required=true` |
| `astcSupport_parsesHeaderAndMapsBlocks` | header parse, block mapping, malformed input |

Also updated: `GovernorPreloadStep6UnitTest` / `GovernorWarmupAndFloorUnitTest` for the new Step 1c
AA demotion, `Category8R1RenderResourcesUnitTest` for FP16 named targets, and the R0 baseline
(`rt.formats` gained the two FP16 entries).

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R6HardeningUnitTest" `
  --tests "com.example.GovernorPreloadStep6UnitTest" `
  --tests "com.example.GovernorWarmupAndFloorUnitTest" `
  --console=plain --offline
& python tools/check_hardcoding.py
```

Full suite: **473/473** at this phase; **503/503** after the §2.1 budget correction, hardcoding
check clean in both.

---

## 8. Acceptance mapping

| Criterion | R6 status |
|---|---|
| A6.1 OIT resolves overlapping transparent props order-independently; OIT-off matches R0 | **Deferred at R6, delivered in R7** — [`category8_r7_oit.md`](category8_r7_oit.md); device gate `R7-oit` |
| A6.2 FP16 post no banding vs RGBA8, lower bandwidth | Formats/ping-pong met; banding/bandwidth device gates (`R6-fp16`) |
| A6.3 ASTC loads/renders identically to PNG; RAM reduction | Header/upload/fallback met; parity + RAM device gates (`R6-astc`) |
| A6.4 sRGB matches reference within ΔE | **Documented deviation** (existing manual gamma pipeline) |
| A6.5 HUD shows RT/bytes/samples/AA/TAA age; governor demotes AA first | Met — `RenderDiagnostics` HUD line + governor Step 1c (CI-asserted) |
| A6.6 Manifest filters unsupported GLES 3.0 devices; fallbacks | Met — install guard + ASTC/half-float fallbacks; Play filter device gate (`R6-gles-guard`) |
| A6.7 Full suite green; no filter-specific hardcoding | Met — full suite green (`503/503` at the current tree) + `check_hardcoding.py` PASSED |
| A1.6 (same R6 scope) RT budget, pass-graph cycles, format/scale checks | Met — pass-graph cycles and formats at R6; budget corrected in §2.1 to cover MSAA and internal buffers |

**A1.6 vs A6.7:** the RT byte budget belongs to **A1.6** (validator hardening), not A6.7. A6.7 is
"full suite green; no filter-specific hardcoding" and covers the suite/hardcoding checks only. The
findings F1/F2 resolved in §2.1 are an A1.6 correction.

---

## 9. Source map

| Change | File |
|---|---|
| Render-target memory model | `engine/render/RtMemoryBudget.kt` |
| Budget check (declared + internal terms) | `engine/pkg/PackageValidator.kt` |
| Ping-pong cache capacity constant (shared with the model) | `engine/render/PostRenderer.kt` |
| Budget regression tests | `app/src/test/java/com/example/RtMemoryBudgetUnitTest.kt` |
| FP16 pool formats | `engine/render/RtPool.kt` |
| FP16 target/ping-pong mapping | `engine/render/RenderGraph.kt`, `engine/render/PostRenderer.kt` |
| RT budget + pass graph validation | `engine/pkg/PackageValidator.kt`, `engine/render/RenderResources.kt` |
| RT/AA telemetry | `engine/render/RenderGraph.kt`, `engine/debug/DebugOverlay.kt`, `ui/CameraScreen.kt` |
| Governor AA demotion | `engine/governor/PerformanceGovernor.kt` |
| GLES 3.0 install guard | `app/src/main/AndroidManifest.xml` |
| ASTC container support | `engine/render/AstcSupport.kt`, `engine/render/TextureCache.kt` |
| Device gates | `engine/render/DeviceGoldenGates.kt`, `docs/category8_device_golden_gates.md` |
| Tests | `app/src/test/java/com/example/Category8R6HardeningUnitTest.kt` |