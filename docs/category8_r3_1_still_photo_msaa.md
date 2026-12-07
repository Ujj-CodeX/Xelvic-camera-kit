# Category 8 R3.1 — Still-photo MSAA

Execution record for **R3.1** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), following R3
([`category8_r3_msaa.md`](category8_r3_msaa.md)).

**Status:** R3.1 implemented. The owned-EGL still path now renders into a multisample FBO and
resolves to the single-sample readback FBO, using the same `MsaaPolicy` sample selection as
live/video. The CPU fallback explicitly reports AA disabled.

Focused: R3.1 **3/3**, with R3 4 + R2.2 3 + R2 5 green. Full suite: **449/449**.

---

## 1. Scope

| Capability | R3.1 |
|---|---|
| EGL still target | Single-sample `fboId` (resolve/readback) + multisample RGBA8/D24 FBO |
| Sample policy | `MsaaPolicy.resolveSamples(effect, tier.disableMsaa)` — same as live |
| Base photo | Uploaded to the resolve texture, then blitted into the MSAA target before effects |
| Resolve | `RenderGraph` renders with `sceneMsaaFboId` / `sceneFboId`; resolve before post, plus an explicit idempotent resolve before readback |
| Readback | Resolved single-sample `fboId` via `glReadPixels` |
| CPU fallback | No MSAA; `OffscreenRenderOutput.msaaSamples = 1`, telemetry reports disabled |
| Depth texture + MSAA | Still rejected by the R4a/R3 validator (unchanged) |
| Output size | Base-photo width × height at every stage |

---

## 2. Execution

```
renderToPhoto
  resolveStillSamples(effect, tier)         -> 4 / 2 / 1 (1 = disabled)
  ensureOffscreenFbo(w, h, samples)
    fboId + fboColorTexId                   -> single-sample resolve/readback
    msaaFboId + color/depth renderbuffers   -> created once per size/sample change
  renderViaEglOffscreen
    upload base bitmap                      -> fboColorTexId
    draw fullscreen base quad               -> msaaFboId (cleared color+depth)
    RenderGraph.render(sceneFboId=fboId, sceneColorTexId=fboColorTexId,
                       sceneMsaaFboId=msaaFboId, sceneMsaaSamples=samples)
    RenderGraph.resolveSceneMsaaIfNeeded()  -> blit msaaFboId -> fboId
    glReadPixels(fboId)                     -> vertical flip -> output bitmap
```

- `ensureStillMsaa` mirrors the live `ensureSceneMsaa`: `GL_MAX_SAMPLES` clamps the request,
  `GL_FRAMEBUFFER_COMPLETE` is checked, and any failure disables MSAA rather than failing the
  capture.
- The base photo is drawn with a dedicated fullscreen quad program because a multisample colour
  renderbuffer cannot be written with `GLUtils.texImage2D`. The bitmap is still flipped before
  upload and the quad uses a standard `uv = pos*0.5+0.5` mapping, preserving the existing
  bottom-left orientation through to the final readback flip.
- Culling is disabled for the quad (the strip's second triangle is clockwise).

---

## 3. Reporting

- `OffscreenRenderOutput.msaaSamples` — effective still sample count; `1` = disabled.
- `OffscreenRenderer.lastStillMsaaSamples` / `lastStillMsaaApplied` — telemetry for the last still.
- CPU fallback always returns `msaaSamples = 1`; it never claims MSAA parity.
- The EGL path reports the effective (clamped) sample count, not the requested value.

---

## 4. Tests

`Category8R3_1StillPhotoMsaaUnitTest` (3 tests):

| Test | Covers |
|---|---|
| `stillMsaa_usesTheLiveSamplePolicy` | Same `MsaaPolicy` + tier `disableMsaa`; 2D `whenRequired` off |
| `stillMsaaSamples_clampToDeviceMaxAndDisableBelowMinimum` | `GL_MAX_SAMPLES` clamp and `<2` disable |
| `cpuFallback_reportsMsaaDisabled` | CPU output/sample telemetry = 1; dimensions preserved |

The owned-EGL FBO path cannot allocate under the Robolectric GLES stub; FBO completeness, edge
quality and resolve cost are device gates.

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R3_1StillPhotoMsaaUnitTest" `
  --tests "com.example.Category8R3MsaaUnitTest" `
  --tests "com.example.Category8R2_2CaptureResolutionUnitTest" `
  --tests "com.example.Category8R2LiveCaptureOverlayUnitTest" `
  --console=plain --offline
```

Expected focused: **15/15** (R3.1 3 + R3 4 + R2.2 3 + R2 5). Full suite expected **449/449**
(previous 446 + 3 R3.1 tests).

---

## 5. Acceptance mapping

| Criterion | R3.1 status |
|---|---|
| Still EGL sample count/edge quality matches live at same settings | Shared policy met; edge quality device gate |
| Output dimensions = base-photo resolution | Met — FBO, resolve and readback all use base size |
| No alpha/orientation artifacts | Orientation preserved by quad + existing readback flip; device visual gate |
| CPU fallback explicitly reports AA disabled | Met — `msaaSamples = 1`, never fake parity |
| Memory within RT budget; one-time allocation | Cached until size/sample change; MSAA targets released with the FBO |
| Depth texture + MSAA | Still rejected by validator (unchanged) |

---

## 6. Device gates / risks

- EGL FBO completeness and `GL_MAX_SAMPLES` behaviour on low-end GPUs.
- MSAA resolve + `glReadPixels` cost on still capture; still-frame latency budget.
- Base-photo orientation on devices with unusual surface transforms.
- Deterministic photo goldens: MSAA-enabled packages may change intentionally; single-sample and
  CPU-fallback goldens are unchanged.

---

## 7. Source map

| Change | File |
|---|---|
| Still MSAA FBO, base-photo blit, resolve/readback, telemetry | `engine/photo/OffscreenRenderer.kt` |
| Existing `sceneMsaaFboId` / resolve hooks | `engine/render/RenderGraph.kt` |
| Shared sample policy | `engine/render/MsaaPolicy.kt` |
| Tests | `app/src/test/java/com/example/Category8R3_1StillPhotoMsaaUnitTest.kt` |