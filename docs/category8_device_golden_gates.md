# Category 8 device golden gates (R2.1 → R6)

Runbook and result template for the device-only half of the Category 6 render gates (through R5). The gate list
is machine-checked by [`DeviceGoldenGates`](../app/src/main/java/com/example/engine/render/DeviceGoldenGates.kt)
and `Category8DeviceGoldenGateUnitTest`, so a gate cannot silently disappear or lose its
criteria.

---

## 1. Automation split

Every gate has two halves:

- **CI (headless):** deterministic policy/graph/telemetry assertions. These run in
  `:app:testDebugUnitTest` and are linked by `DeviceGoldenGates.Gate.ciTests`.
- **Device:** visual output, GPU counters and frame pacing. These require a physical GPU and are
  recorded in §5's template.

`Automation.DEVICE_ONLY` gates have no meaningful headless assertion; they are still registered so
they are not forgotten.

Run the CI half:

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8DeviceGoldenGateUnitTest" `
  --console=plain --offline
& python tools/check_hardcoding.py
```

Full suite expectation: **473/473**.

---

## 2. Gate table

| ID | Phase | Requirement | Pass criteria | CI test | Device check |
|---|---|---|---|---|---|
| `R2.1-overlay` | R2.1 | Overlay is live-only, never in Capture | Live shows overlay; MP4/still contain none | `Category8R2LiveCaptureOverlayUnitTest` | Known-colour overlay visible live, absent from MP4/still |
| `R2.1-native-overlay` | R2.1 | Overlay at native display resolution | 1:1 texel; no blur | — | 1:1 texel test on text/marker |
| `R2.2-capture-res` | R2.2 | Capture resolution independent of preview | 720p preview → 1080p encode; no stretch | `Category8R2_2CaptureResolutionUnitTest` | Encoded 1080p; aspect correct |
| `R2.2-pacing` | R2.2 | Frame pacing within budget | Perfetto p50/p95 within baseline | — | Perfetto sched/gfx/freq, 10-minute thermal run |
| `R3-msaa` | R3 | MSAA 3D-gated, live/video/still parity | Edge staircase ≥30% better at 4×; 2D no delta | `Category8R3MsaaUnitTest`, `Category8R3_1StillPhotoMsaaUnitTest` | Edge metric, 2D delta, still-vs-live sample/edge parity |
| `R3-alpha` | R3 | Alpha survives resolve | No fringes/artifacts | — | Translucent-edge visual check |
| `R4a-depth` | R4a | Sampleable depth, complete FBO | Depth read correct; FBO complete | `Category8R4DepthEarlyZUnitTest` | D24S8 readback; `COMPLETE` status |
| `R4a-earlyz` | R4a | Early-Z preserved on opaque path | Enabled; overdraw ≥20% lower vs R0 | `Category8R4DepthEarlyZUnitTest` | GPU profiler Early-Z + overdraw counter |
| `R4b-depthfade` | R4b | Depth-consuming post matches scene depth | Visual near/far falloff correct | `Category8R4bDepthFadeUnitTest` | depthFade visual vs scene depth |
| `R4b-opaque` | R4b | Opaque path discard-free | No discard on opaque draws | — | GPU profiler: no discard in opaques |
| `R5-taa` | R5 | Rigid-only TAA improves edges/shimmer | ≥40% edge/shimmer improvement vs MSAA-only; no static ghosting | `Category8R5TaaUnitTest` | Rotating prop metric, static-scene ghosting, velocity readback |
| `R5-rigid` | R5 | Non-rigid content/occluders excluded | No face smearing; occluder does not drag background | `Category8R5TaaUnitTest` | Head-turn and occluder-drag visual tests |
| `R6-fp16` | R6 | FP16 post/RT chains | No banding vs RGBA8; lower bandwidth | `Category8R6HardeningUnitTest` | FP16 vs RGBA8 ΔE/banding; bandwidth counter |
| `R6-astc` | R6 | ASTC assets render like PNG | Identical output; RAM/package reduction | `Category8R6HardeningUnitTest` | ASTC vs PNG parity; size/RAM measurement |
| `R6-gles-guard` | R6 | GLES 3.0 install guard | GLES 2-only devices filtered; fallbacks work | `Category8R6HardeningUnitTest` | Play install filter + fallback behaviour |
| `R7-oit` | R7 | Overlapping translucent props resolve order-independently in ≤ 4 peeled layers | Order-invariant OIT-on output; OIT-off byte-identical to the R0 sorted baseline | `Category8R7OitUnitTest` | Rotating intersecting props, OIT-off golden comparison, layer-target bandwidth/frame time |

---

## 3. Device matrix

Per release candidate, cover:

- **GPUs:** at least one Adreno, one Mali, one PowerVR/other.
- **GLES:** 3.0 minimum; record `GL_MAX_SAMPLES` and FBO completeness.
- **Tiers:** low / mid / high (tier C / B / A).
- **Composition:** Path A (`TRANSPARENT_OVERLAY`) and Path B (`SINGLE_SCENE_GL`).
- **Outputs:** live preview, MP4 recording, still capture.
- **Capture sizes:** 720p and 1080p.
- **Content:** a 3D prop scene, a 2D-only filter, a face-paint/occluder filter, a two-camera
  render-graph package, and a multi-face (two-face) package.

---

## 4. Tools and procedure

Tools:

- RenderDoc / Android GPU Inspector (AGI) — draw calls, Early-Z, overdraw, discard.
- Perfetto — sched/gfx/freq/thermal traces for pacing.
- `adb shell screenrecord` + MediaStore still — visual capture.
- `glGetIntegerv(GL_MAX_SAMPLES)` and FBO completeness logs — MSAA/depth setup.

Procedure per gate:

1. Build the release-candidate APK and install the device/filter under test.
2. Run the CI half first; do not start device capture if it fails.
3. Capture the required artifact (frame, MP4, still, trace, profiler capture).
4. Compare against the pass criteria in §2 and the R0 baseline where applicable.
5. Record the result in §5, attaching evidence paths or hashes.
6. For pacing, repeat after the thermal run and record both p50 and p95.

Golden policy: a device golden is per-GPU-vendor, not bit-exact across vendors. Store the visual
artifact plus the measured metric (edge staircase, ΔE, overdraw, sample count); prefer perceptual
metrics over raw PNG equality.

---

## 5. Result template

Copy this table per device/build:

| Gate | Device / GPU | Tier | Path | Output | Result | Evidence | Notes |
|---|---|---|---|---|---|---|---|
| R2.1-overlay | | | A/B | live + MP4 + still | PASS/FAIL | | |
| R2.1-native-overlay | | | A/B | live | | | |
| R2.2-capture-res | | | A/B | MP4 | | | |
| R2.2-pacing | | | A/B | live/record | | | p50/p95 |
| R3-msaa | | | A/B | live + still | | | edge metric |
| R3-alpha | | | A/B | live + still | | | |
| R4a-depth | | | A/B | still | | | FBO status |
| R4a-earlyz | | | A/B | live | | | overdraw |
| R4b-depthfade | | | A/B | live + still | | | |
| R4b-opaque | | | A/B | live | | | discard |
| R5-taa | | | A/B | live + record | | | edge/shimmer vs MSAA |
| R5-rigid | | | A/B | live | | | head-turn / occluder drag |
| R6-fp16 | | | A/B | live + still | | | banding/bandwidth |
| R6-astc | | | A/B | live | | | parity/RAM |
| R6-gles-guard | | | — | install | | | Play filter |
| R7-oit | | | A/B | live + still | | | order-invariance + OIT-off golden |

Build metadata to record alongside: commit/version, filter package ids, device model, Android
version, driver version, and whether the run was thermal-throttled.

---

## 6. Risks

- Vendor shader/GL differences (log depth, MSAA resolve, FBO completeness).
- Camera/codec alignment between preview, encoder and still capture.
- Thermal throttling during long recording runs; always record a cooled baseline.
- Test-filter assets are development-only and must not ship in production packages.
- Device goldens are intentionally not bit-exact across GPUs; use perceptual/measured metrics.