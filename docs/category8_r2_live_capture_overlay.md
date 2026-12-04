# Category 8 R2 — Live / Capture / Overlay target separation (R2.1)

Execution record for the first increment of **Phase R2** of the Snap Category 6 render-target audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1) against the contract in
[`category8_r0_contract_lock.md`](category8_r0_contract_lock.md) and the R1 model in
[`category8_r1_render_resources.md`](category8_r1_render_resources.md).

**Status:** R2.1 implemented. The focused R2/R1/R0 gate is green. The first full-suite run was
**414 tests, 1 failed**: `SnapParityAuditFixesUnitTest` still expected the flipbook overlay inside a
still photo. That expectation is now aligned with Capture semantics (overlay asserted on the live
composition path, capture asserted to exclude it); rerun pending.

---

## 1. Targets

| Role | Implementation | Format | Resolution | Recorded? |
|---|---|---|---|---|
| Live / Capture scene | `SingleSceneCompositionSurface.sceneFbo` | RGBA8 + D24 renderbuffer | surface size | **Yes** (video recorder reads this) |
| Overlay | `SingleSceneCompositionSurface.overlayFbo` | RGBA8, no depth | surface (native display) size | No |
| Path A display | default FBO 0 via `TransparentOverlayCompositionSurface` | window config | display | No (Path A does not record) |

`RenderGraph.render(..., renderOverlayNodes = false)` keeps the `OVERLAY_NODES` stage in the pass
order but suppresses its draws. `RenderGraph.renderOverlayOnly(...)` then renders only overlay nodes
into the caller-bound Overlay FBO.

---

## 2. Frame flow (Path B recording/Live)

```
Pass 1 camera background -> sceneFbo
RenderGraph.render(renderOverlayNodes = false)        // capture/Live scene, no overlay
  CAMERA_FRAME -> CAMERA_PIXEL -> CLEAR_DEPTH -> OCCLUDERS
  -> OPAQUE -> TRANSPARENT -> POST -> OVERLAY (stage only) -> FINAL
RenderGraph.renderOverlayOnly(...) -> overlayFbo      // display-only
Present: draw sceneColorTex to FBO 0, then composite overlayColorTex
VideoRecorderPipeline.recordGlSceneFboFrame(sceneFbo) // overlay excluded
```

The Overlay texture is premultiplied (`SpriteRenderer` writes `rgb * a, a`), so presentation uses
`glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)`.

Path A (`TransparentOverlayCompositionSurface`) keeps `separatesOverlayTarget = false` and the
combined pass: it presents directly to FBO 0 and never records, so there is no Capture target to
protect.

---

## 3. Capture semantics

- **Video**: `recordGlSceneFboFrame` still reads `sceneFbo`; overlay pixels are never in it.
- **Still photo**: `OffscreenRenderer.renderToPhoto` is a Capture path. It passes
  `renderOverlayNodes = false` to both the EGL render (`renderGraph.render`) and the CPU fallback
  (`renderCpuFallback`). Overlay nodes are therefore absent from the still output.
- **Live CPU composition** (direct `renderCpuFallback` callers, e.g. `cameraFrameBitmap` scene
  composition) keeps the default `renderOverlayNodes = true`.
- **Live GL snapshot** (`XelvicGlSurfaceView.captureFilterBitmap`) keeps the default include-overlay
  behaviour; it is a display snapshot, not the Capture target.

---

## 4. Acceptance mapping (audit §7.1 R2)

| Criterion | R2.1 status |
|---|---|
| A2.1 Overlay absent from recorded MP4 and still; present live | **Met in code/tests** (MP4 device gate) |
| A2.2 Capture resolution independent of display | **Deferred to R2.2** |
| A2.3 Overlay rendered at native display resolution | **Met** (surface-size Overlay FBO) |
| A2.4 Switching targets/lifecycle does not leak GL objects | **Met** (FBO/texture tracked and released; device gate) |
| A2.5 Frame pacing within 5% of baseline | **Deferred to R2.2 device measurement** |

R2.2 will add a capture-resolution target, explicit Live-vs-Capture content beyond overlay, and the
device golden/frame-time gates.

---

## 5. Tests

`Category8R2LiveCaptureOverlayUnitTest` (5 tests):

| Test | Covers |
|---|---|
| `capturePass_skipsOverlayNodesButKeepsTheStage` | `renderOverlayNodes=false` suppresses overlay draws, keeps the stage |
| `overlayOnlyPass_rendersOnlyOverlayNodesAfterCapture` | `renderOverlayOnly` renders overlay only and updates telemetry |
| `overlayOnlyPass_respectsCameraLayerSelection` | R1 layer selection applies to the Overlay pass |
| `stillCapture_excludesOverlayInBothCpuAndGraphPaths` | `renderToPhoto` Capture semantics vs direct live CPU composition |
| `pathB_separatesOverlayTargetAndPathADoesNot` | Path B declares separation; Path A keeps the combined pass |

Device gates (not JVM-testable): record an MP4 and a still with an overlay-only effect and assert
the overlay pixels are absent from capture but present in the live preview; verify Overlay at native
display resolution; measure p95 frame time against the R0 baseline.

### Verification

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category8R2LiveCaptureOverlayUnitTest" `
  --tests "com.example.Category8R1RenderResourcesUnitTest" `
  --tests "com.example.Category8R0ContractLockUnitTest" `
  --console=plain --offline
```

Expected focused gate: R2 **5/5**, R1 **15/15**, R0 **9/9**. Full suite expected **414/414**
(previous 409 + 5 R2 tests).

**Compatibility note:** `SnapParityAuditFixesUnitTest` previously asserted the flipbook overlay
appeared in the still photo. R2 moves that assertion to the live composition path
(`renderCpuFallback`) and asserts the still capture excludes the overlay. The flipbook-cell
sampling bug fix is therefore still covered, without contradicting Capture semantics.

---

## 6. Source map

| Change | File |
|---|---|
| `renderOverlayNodes` flag + `renderOverlayOnly` | `engine/render/RenderGraph.kt` |
| Overlay FBO, clear, composite, lifecycle | `engine/render/CompositionSurface.kt` |
| `separatesOverlayTarget` | `engine/render/CompositionSurface.kt` |
| Still capture excludes overlay (EGL + CPU) | `engine/photo/OffscreenRenderer.kt` |
| Tests | `app/src/test/java/com/example/Category8R2LiveCaptureOverlayUnitTest.kt` |

No reference package without overlay nodes changes output. Packages with overlay nodes now exclude
them from still capture (intended Capture semantics). R1 layer selection and the R0 baseline remain
the regression gates.
