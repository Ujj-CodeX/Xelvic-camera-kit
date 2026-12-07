# Category 8 R5 — Rigid-only TAA

Execution record for **R5** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), following R3/R3.1
(MSAA) and R4a/R4b/R4c (depth).

**Status:** implemented. TAA is opt-in per `$scene` target (`antialiasing: "taa"`), rigid-content
only, live/video only. Full suite: **466/466**.

---

## 1. Scope

| Capability | R5 |
|---|---|
| Opt-in | `$scene` target, canonical pass graph, perspective scene camera |
| Depth requirement | `depthTexture: true` on `$scene` (validator-enforced) |
| Velocity | RGBA16F screen-space motion for opaque rigid models + camera motion |
| History | Two RGBA16F targets; RGBA8 resolve output via MRT |
| Reprojection | `prevUv = uv - velocity`, 3×3 neighbourhood clamp, linear-depth disocclusion reject |
| Jitter | Halton(2,3) subpixel projection offset |
| Non-rigid exclusion | Face mesh, sprites, skinned/morph meshes, occluders, `taaExclude`/`nonRigid` tags |
| History reset | Filter/camera key, resize, context loss, TAA toggle, explicit camera cut |
| Tier fallback | `disableTaa` → target MSAA → off (stills use the MSAA fallback) |
| Stills | `allowTemporalFrame = false`; no jitter/TAA, MSAA fallback |
| Capability | `render.taa@1` |

---

## 2. Execution

```
render($scene, temporal frame)
  TAA decision: target.antialiasing == taa && !tier.disableTaa
                && perspective scene camera && allowTemporalFrame
  history key changed?  -> resetTaaHistory(reason)
  jitter = Halton(frame) - 0.5  -> projection[8]/[9] += jitter * 2/size
  content renders into the scene target (single-sample; MSAA is off)
  before POST/CUSTOM/OVERLAY (and as an end-of-frame safety net):
    ensureTargets(size, sceneDepthTexture)
    beginVelocity:
      velocity FBO (RGBA16F) + scene depth attachment
      for each visible opaque rigid model on the scene camera layer:
        draw non-skinned/non-morph opaque primitives with
        uCurrentMVP = currentVP * currentWorld
        uPrevMVP    = previousVP * previousWorld
      alpha = 1 marks rigid pixels; depth test rejects occluded pixels
    resolve:
      sample scene colour, history, velocity, depth
      history only where velocity.a > 0.5, inside [0,1] UV and depth-compatible
      neighbourhood-clamp history to the current 3×3 box
      MRT output: RGBA8 resolved colour -> blit to scene FBO; RGBA16F history -> swap
```

The jitter is applied to the same `viewProjection` used for content and velocity, and the exact
previous jittered VP is stored for reprojection. Non-scene camera prepasses save/restore the scene
VP and are never jittered.

---

## 3. Rigid-only safety

- Only `model` nodes with an opaque, depth-writing primary material enter the velocity pass.
- Nodes tagged `taaExclude`, `nonRigid`, `skinned` or `morphed` are excluded.
- The velocity pass additionally skips any primitive with `hasSkin`/`hasMorphTargets`, `MASK`/
  `BLEND` glTF alpha modes, translucent sub-materials, or base alpha < 0.999.
- Face mesh, sprites, camera background and occluders are never drawn to velocity, so their pixels
  have `velocity.a = 0` and the resolve uses the current frame only (`A5.3`/`A5.4`).
- The velocity target shares the scene depth texture and depth-tests with `LEQUAL`, so prop pixels
  hidden behind a face/occluder are not marked.

---

## 4. Validator and fallback

- `antialiasing: "taa"` requires:
  - the `$scene` target,
  - the canonical pass graph (no custom `passes`),
  - an `rgba8` colour target,
  - `depthTexture: true` and a depth buffer that is not `forceOff`,
  - a perspective scene camera.
- `disableTaa` is parsed per tier. When TAA is demoted, `MsaaPolicy.resolveSamples(..., taaActive =
  false)` falls back to the target's `msaaSamples`/`msaaStrategy` (or off if MSAA is disabled).
- Still capture passes `allowTemporalFrame = false`; it uses the MSAA fallback and never jitters.
- If half-float render targets or the scene depth texture are unavailable on a device, TAA fails
  closed for the frame (reported via `lastTaaResolved = false`); the documented runtime limitation
  is that this path does not retroactively switch to MSAA mid-frame.

---

## 5. Telemetry

| Signal | Meaning |
|---|---|
| `lastTaaActive` | TAA policy active this frame |
| `lastTaaJitterX/Y` | Subpixel jitter applied |
| `lastTaaHistoryGeneration` | Increments on every history reset |
| `lastTaaResetReason` | `taa_enable`, `resize`, `context_loss`, `filter_or_camera_change`, `camera_cut` |
| `lastTaaVelocityDrawCount` | Rigid primitives drawn to velocity |
| `lastTaaResolved` | Resolve ran on GL this frame |
| `resetTaaHistory(reason)` | Explicit camera-cut hook |

---

## 6. Tests

`Category8R5TaaUnitTest` (5 tests):

| Test | Covers |
|---|---|
| `taa_parsesValidatesAndAdvertises` | Config/validator gates, capability, policy |
| `taaFallback_usesMsaaWhenTaaIsDemoted` | TAA→MSAA→off chain + tier `disableTaa` |
| `rigidVelocityCandidates_excludeNonRigidContent` | Opaque model in; alpha/tagged/face/sprite out |
| `velocityMath_matchesRigidTranslationAndJitterIsDeterministic` | Static zero motion, translated motion, jitter bounds/determinism, depth mirror (A5.1) |
| `renderGraph_jittersAndResetsHistoryOnSizeFilterAndCameraCut` | Jitter advance, resize/filter/explicit reset generations, still and tier-disable paths (A5.5) |

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R5TaaUnitTest" `
  --tests "com.example.Category8R3MsaaUnitTest" `
  --tests "com.example.Category8DeviceGoldenGateUnitTest" `
  --console=plain --offline
& python tools/check_hardcoding.py
```

Full suite: **466/466**.

---

## 7. Acceptance mapping

| Criterion | R5 status |
|---|---|
| A5.1 Velocity correct for a translating rigid prop; static ~0 | Met via CPU velocity math + candidate selection; device velocity-readback gate |
| A5.2 TAA reduces edge/specular aliasing vs MSAA-only, no ghosting | Device visual gate (`R5-taa`) |
| A5.3 Face/skinned/morph excluded; no head-turn smear | Met by construction (velocity alpha 0); device gate `R5-rigid` |
| A5.4 Occluder writes depth/zero velocity; no background drag | Met by construction (depth-tested velocity, occluders not marked); device gate |
| A5.5 History resets on camera cut/filter/resize/context loss | Met + asserted (generation/reason) |
| A5.6 Fallback chain; memory within budget | Tier/still chain met (runtime capability failure → off, documented); history is two full-res RGBA16F targets, counted per target |

---

## 8. Risks and deliberate limits

- Rigid-only is intentional; Snap documents TAA smearing on non-rigid content, and Xelvic's face
  mesh is its primary content. Face mesh/skinning/morph is never accumulated.
- Internally animated rigid node hierarchies use the current local matrices for the previous frame;
  root/camera motion is exact. Skinned/morph primitives are always excluded.
- Half-float renderability is required; unsupported devices fall back to no TAA for that frame.
- Stills do not use temporal accumulation; they use the MSAA fallback.
- TAA cost is one extra rigid draw pass plus two full-screen passes; tier demotion is manual
  (`disableTaa`) rather than governor-automatic.

---

## 9. Source map

| Change | File |
|---|---|
| Policy, jitter, velocity math, rigid selection | `engine/render/TaaPolicy.kt` |
| Velocity/history/resolve GL resources + shaders | `engine/render/TaaRenderer.kt` |
| TAA decision, jitter, velocity pass, resets, telemetry | `engine/render/RenderGraph.kt` |
| Rigid velocity draw | `engine/render/ModelRenderer.kt` |
| `previousWorldMatrix` | `engine/render/GlbLoader.kt` |
| TAA→MSAA sample fallback | `engine/render/MsaaPolicy.kt`, `engine/render/CompositionSurface.kt`, `engine/photo/OffscreenRenderer.kt` |
| Tier `disableTaa` | `engine/scene/CompiledEffect.kt`, `engine/pkg/Compiler.kt`, `engine/governor/TierPolicy.kt` |
| Validator gates + `render.taa@1` | `engine/pkg/PackageValidator.kt`, `engine/pkg/CapabilityRegistry.kt` |
| Tests | `app/src/test/java/com/example/Category8R5TaaUnitTest.kt` |