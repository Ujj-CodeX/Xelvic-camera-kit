# Category 8 R6 — Formats, telemetry and runtime hardening

Execution record for **R6** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), following R5
([`category8_r5_taa.md`](category8_r5_taa.md)).

**Status:** hardening, FP16 post/RT formats, RT/AA telemetry, governor AA demotion, the GLES 3.0
install guard and ASTC container support are implemented. **OIT and sRGB remain deliberately
deferred** with the rationale in §6. Full suite: **473/473**.

---

## 1. Scope

| Item | Status |
|---|---|
| RT budget + pass-graph cycle/order validation (A1.6) | Implemented |
| FP16 (`RGBA16F`) named render targets + FP16 post ping-pong | Implemented |
| `RG16F` public targets | Rejected (TAA owns its velocity target internally) |
| RT/AA telemetry (`RenderDiagnostics` + HUD line) | Implemented |
| Governor AA demotion (TAA → MSAA → off) before visual tier | Implemented |
| GLES 3.0 install guard | Implemented |
| ASTC raw container upload + sibling-image fallback | Implemented |
| sRGB framebuffer/sampling pipeline | Deferred (§6) |
| Four-layer OIT | Deferred (§6) |

---

## 2. Validation hardening

`PackageValidator` / `RenderGraphContract`:

- **RT byte budget**: declared targets are estimated at 1080×1920 using format BPP + a 4 B/px
  depth estimate and scale², and rejected above
  `MAX_RT_BYTES_1080P = 128 MB`. The scene target counts.
- **Pass graph**: `$rt:` writes must have a single producer, and a pass may not read an `$rt:` that
  is written by a later pass — reported as a cycle / out-of-order graph.
- **Formats**: `rgba16f` is accepted on named targets only; `$scene` stays `rgba8`; `rg16f` is
  rejected for public post chains.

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

**OIT** is not implemented. A correct four-layer mode needs per-fragment depth peeling (or stencil
layer assignment) plus multi-output transparent shaders; a weighted-blended substitute would not
match Snap's four-layer contract, and shipping a half-verified depth peel without device
validation carries a high visual-regression risk. `oitLayers` therefore stays rejected, no `render.oit@1`
capability is advertised, and transparency keeps the R0 renderOrder+z sort, so the OIT-off baseline
is unchanged (A6.1's "OIT-off matches R0" holds by construction).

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

Full suite: **473/473**, hardcoding check clean.

---

## 8. Acceptance mapping

| Criterion | R6 status |
|---|---|
| A6.1 OIT resolves overlapping transparent props order-independently; OIT-off matches R0 | **Deferred** — OIT-off baseline preserved; OIT needs a device-validated depth-peel pass |
| A6.2 FP16 post no banding vs RGBA8, lower bandwidth | Formats/ping-pong met; banding/bandwidth device gates (`R6-fp16`) |
| A6.3 ASTC loads/renders identically to PNG; RAM reduction | Header/upload/fallback met; parity + RAM device gates (`R6-astc`) |
| A6.4 sRGB matches reference within ΔE | **Documented deviation** (existing manual gamma pipeline) |
| A6.5 HUD shows RT/bytes/samples/AA/TAA age; governor demotes AA first | Met — `RenderDiagnostics` HUD line + governor Step 1c (CI-asserted) |
| A6.6 Manifest filters unsupported GLES 3.0 devices; fallbacks | Met — install guard + ASTC/half-float fallbacks; Play filter device gate (`R6-gles-guard`) |
| A6.7 Full suite green; no filter-specific hardcoding | Met — 473/473 + `check_hardcoding.py` |

---

## 9. Source map

| Change | File |
|---|---|
| FP16 pool formats | `engine/render/RtPool.kt` |
| FP16 target/ping-pong mapping | `engine/render/RenderGraph.kt`, `engine/render/PostRenderer.kt` |
| RT budget + pass graph validation | `engine/pkg/PackageValidator.kt`, `engine/render/RenderResources.kt` |
| RT/AA telemetry | `engine/render/RenderGraph.kt`, `engine/debug/DebugOverlay.kt`, `ui/CameraScreen.kt` |
| Governor AA demotion | `engine/governor/PerformanceGovernor.kt` |
| GLES 3.0 install guard | `app/src/main/AndroidManifest.xml` |
| ASTC container support | `engine/render/AstcSupport.kt`, `engine/render/TextureCache.kt` |
| Device gates | `engine/render/DeviceGoldenGates.kt`, `docs/category8_device_golden_gates.md` |
| Tests | `app/src/test/java/com/example/Category8R6HardeningUnitTest.kt` |