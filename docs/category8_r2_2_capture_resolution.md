# Category 8 R2.2 — Capture resolution independent of display

Execution record for **R2.2** of the Snap Category 6 audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1), following R2.1
([`category8_r2_live_capture_overlay.md`](category8_r2_live_capture_overlay.md)).

**Status:** R2.2 implemented; focused verification pending. While recording, the Path B
scene/Capture target renders at the recorder's encoder-aligned capture resolution. The display
surface keeps its own size and presents the scene scaled. Still capture already renders at the
base-photo resolution.

---

## 1. Mechanism

```
not recording:  scene target = surface size
recording:      scene target = recorder.captureWidth × captureHeight
                presentation = scene texture scaled to surface
                video encoder = 1:1 source (capture == encoder size)
still photo:    OffscreenRenderer at basePhoto width × height
```

- `VideoRecorderPipeline.captureWidth/captureHeight` expose the actual encoder-aligned dimensions.
- `BaseCompositionSurface.sceneRenderWidth()/Height()` (R2.2 hooks) size the scene render.
  `SingleSceneCompositionSurface` overrides them to the active recorder dimensions while
  `state == RECORDING`, otherwise the surface size.
- `executePass1Background` sizes the pool-owned `$scene` target and the 2D camera copy at the same
  capture dimensions.
- `onAfterRenderGraph` still presents to FBO 0 at surface size, so live preview is a scaled view of
  the capture-resolution scene. The Overlay FBO stays at display (surface) resolution.
- `VideoRecorderPipeline.recordGlSceneFboFrame` receives the capture-sized scene FBO and encoder
  dimensions, so the blit is 1:1.
- Still capture is unchanged and already independent (`OffscreenRenderer` base-photo resolution).

---

## 2. Acceptance mapping

| Criterion | R2.2 status |
|---|---|
| A2.2 Capture resolution independent of display | **Met** — capture target renders at encoder size |
| A2.5 Frame pacing within 5% baseline | **Device measurement pending** |
| Overlay remains native display resolution | Met (R2.1 Overlay FBO at surface size) |
| Still capture resolution independent | Met (base-photo resolution) |

Aspect-ratio note: capture and display are assumed to share the aspect ratio (the app derives
capture from preview geometry). A differing aspect would stretch the live presentation; letterboxing
is not implemented.

---

## 3. Tests

`Category8R2_2CaptureResolutionUnitTest` (3 tests):

| Test | Covers |
|---|---|
| `recordingSceneRendersAtEncoderCaptureSize_notDisplaySize` | 1080p display + 720p capture; reverts on stop |
| `oddCaptureConfig_isEncoderAlignedBeforeRendering` | 721×1281 → 720×1280 |
| `stillCapture_keepsBasePhotoResolutionIndependentOfDisplay` | Still output keeps base-photo dimensions |

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R2_2CaptureResolutionUnitTest" `
  --tests "com.example.Category8R1_2bMultiCameraUnitTest" `
  --tests "com.example.Category8R1_2ResourceBindingUnitTest" `
  --tests "com.example.Category8R2LiveCaptureOverlayUnitTest" `
  --tests "com.example.Category8R1RenderResourcesUnitTest" `
  --tests "com.example.Category8R0ContractLockUnitTest" `
  --console=plain --offline
```

Expected focused: R2.2 **3/3** + R1.2b 6 + R1.2a 6 + R2 5 + R1 15 + R0 9 = **44/44**. Full suite
expected **429/429** (previous 426 + 3 R2.2 tests).

Device gates: record 1080p from a 720p preview and assert the encoded frame is 1080p with no
distortion; verify visual parity and p95 frame time vs the R0 baseline.

---

## 4. Limitations / not in R2.2

| Item | Phase |
|---|---|
| Separate simultaneous Live + Capture renders | Not required by the audit; single capture-res scene is presented scaled |
| Letterboxing for differing aspect ratios | Deferred |
| Capture frame pacing device measurement | R2.2 device gate |
| Separate capture-only content beyond overlay | R2.1 handles overlay; further content split deferred |

---

## 5. Source map

| Change | File |
|---|---|
| `captureWidth` / `captureHeight` | `engine/capture/VideoRecorderPipeline.kt` |
| `sceneRenderWidth/Height` hooks | `engine/render/CompositionSurface.kt` |
| Render viewport uses capture dimensions | `engine/render/CompositionSurface.kt` |
| Scene/camera-copy targets sized at capture dimensions | `engine/render/CompositionSurface.kt` |
| Tests | `app/src/test/java/com/example/Category8R2_2CaptureResolutionUnitTest.kt` |

R0/R1/R2 golden gates remain. Device visual parity and frame pacing are the only open R2.2 items.
