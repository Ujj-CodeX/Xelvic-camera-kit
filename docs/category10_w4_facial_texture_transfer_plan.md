# Xelvic Category 10 — W4 (G4) Implementation Plan
## Real-Time Selective Facial Texture Transfer (Eyes / Mouth → Character Assets)

- **Date:** 2026-12-24
- **Authoritative scope:** `docs/category10_filter_asset_audit.md` §4 **W4** and gap **G4** ("No camera-texture-to-mesh projection / face swap transfer"). Reconciled against existing GPU camera textures, masks, tracking and the Phase 5/6 + W1/W2 render pipeline.
- **Status:** **Planning only.** No source, test, build or device change was made.
- **Preserved contracts:** Phase 0 five decisions; Category 8 R0–R7 (pass order, MSAA/TAA/OIT, 128 MB RT, per-camera post/overlay, log depth); D4–D7; `xfilter/3` additive-only schema; W1 multi-face photo parity and the two-face cap; W2.0–W2.5 (capacity negotiation, morph/skin/joint bindings, per-face `GlbPoseState`, clip blending); no audio/viseme (W3) work; no per-frame CPU bitmap extraction.

---

## 0. Reconciliation: reusable assets vs gap

| Capability | Current state (evidence) | Reuse in W4 |
|---|---|---|
| GPU camera texture | Live: `CompositionSurface.cameraCopyTex` (sampleable 2D copy) exposed as `cameraColorTexForPasses()` (`CompositionSurface.kt:947,975`), passed as `cameraColorTextureId` into `RenderGraph.render` (`CompositionSurface.kt:607,764`; `RenderGraph.kt:707`). Photo: base photo is already in `fboColorTexId` (the scene target, `OffscreenRenderer.kt:891`); no separate camera copy needed. | **Primary source** — no new camera capture, no `glReadPixels`/`Bitmap` per frame. |
| Consumers today | `$camera` is only read by custom passes (`PassGraph.kt` `TargetKind.CAMERA`; `PostRenderer.renderCustomPass` `cameraColorTextureId`, `PostRenderer.kt:2101-2190`) and by `RecolorPass`/`faceTexture` blend (`RecolorPass.kt:990-1030`; `MaterialRegistry.kt:409-481`). `FaceMeshRenderer.render/renderExternal` already accepts `cameraTextureId` (`FaceMeshRenderer.kt:925,1113`) but `RenderGraph` does not pass it (`RenderGraph.kt:2694-2706`). | Extend the same uniform path to face-mesh and model character materials. |
| Region masks | `RegionMaskPass` produces `$mask:eyes`, `$mask:lips`, `$mask:mouth` (`mouth_inner`), `$mask:left_iris`/`right_iris` with feathered loops and per-`faceIndex` smoother (`RegionMaskPass.kt:126-140, 391-393`). | Selective eye/mouth regions + soft feather; already half-res and multi-face aware. |
| Tracking / deformation | 468-landmark face mesh with expression attenuation (`FaceMeshRenderer.kt:658-702`); external glTF face mesh 1:1 to 468 landmarks (`RenderGraph.kt:2642-2690`); morph/skin/joint bindings + per-face `GlbPoseState` (W2); `SceneEvaluator` matrices. | Screen-space projection of camera pixels through the tracked face/character UVs. |
| CPU fallback | `OffscreenRenderer.renderCpuFallback` draws a static/morphed mesh per triangle (`OffscreenRenderer.kt:1883-2150`). | Transfer is a **GL/EGL-only** feature (opt-in capability); CPU fallback documents "not available" and falls back to the character's authored texture — never extracts camera pixels on CPU. |

**Gap:** there is no pass/material that samples the camera texture by a character's UV/landmark mapping and blends it into an eye/mouth region.

---

## 1. Design

**Core idea — one new GPU-only material/pass ("facialTransfer@1")**, not a new render stage:

1. **Source:** existing `cameraColorTextureId` (live) / base-photo colour texture (photo, `fboColorTexId` before the first draw) — both already on the GPU.
2. **Dynamic landmark-driven source UV mapping (required):** the camera-texture UV is never a static/rest-pose lookup. Per frame and per face, the fragment shader computes the source UV from the **live tracked landmarks**: each transfer region (left eye, right eye, mouth) defines an oriented landmark frame (eye-corner or mouth-corner anchors + the smoothed landmark positions) and maps the target's local UV into the camera image through that frame. When landmarks move (yaw/pitch/roll, blink, jaw open, face translation) the sampled camera region follows the actual eye/mouth pixels; the same mapping is used by the face mesh and by character assets. The per-face landmark frame is uploaded as a small uniform set (or a per-face landmark table) from the already-smoothed `FaceState` — no new tracker and no CPU readback.
3. **Both PNG and GLB character targets (required):** the transfer material must work for:
   - **PNG 2D character/sprite assets** (face-image / sprite nodes with eye/mouth sub-regions): the sprite quad's local UV maps into the live landmark frame of the declared region;
   - **GLB 3D character assets** (talking cat/husky): eye/mouth UV islands or sub-meshes of the GLB map into the live landmark frame, following morph/skin/joint-binding deformation and per-face `GlbPoseState`.
4. **Complete eye/mouth regions with feathered blending (required):** the supported regions are the full left-eye, right-eye and mouth regions (not just iris dots): left/right eye include the whole eye opening/contour, mouth includes the full outer-lip/mouth opening; each region is defined by feathered landmark loops (reusing `$mask:left_eye`/`$mask:right_eye`/`$mask:mouth` and `MaskExpr.Feather`). Blending is `cameraSample * mask * strength + authoredTexture * (1 - mask * strength)` with a soft feather band so edges never hard-cut; `strength` 0 disables transfer.
5. **Independent camera-source textures (required — no framebuffer feedback):** the transfer shader must never sample the texture it is currently rendering into. Live uses the dedicated camera-copy texture (`CompositionSurface.cameraCopyTex`, already a separate 2D copy); photo EGL must create/keep a **separate camera-source copy** of the base photo (uploaded once before the first scene draw, never the scene FBO colour attachment being rendered to). If a source texture would alias the active render target, the transfer binds 0 and the material falls back to the authored texture (fail-closed) rather than sampling the framebuffer.
6. **Stability:** use the same `ControlPointSmoother`/`SceneEvaluator` pose as the rest of the frame; the landmark frame is derived from the already-smoothed `FaceState`, so no extra temporal filter is required.
7. **Multi-face:** the landmark frame / source-UV uniforms are per-face (drawn per `FaceRenderInstance` as camera-pixel nodes already are); masks use per-`faceIndex` smoothers; no shared mutable state.
8. **Parity:** live and photo use the same material and uniforms; video captures the live scene FBO (inherits it). Photo EGL passes its independent camera-source copy; CPU fallback skips transfer and renders the authored texture.

### CPU fallback limitations (explicit)

The CPU rasterizer (`OffscreenRenderer.renderCpuFallback`) has **no camera-texture sampling and no landmark-driven source-UV mapping**. It therefore:
- renders the character's **authored texture only** — transferred eye/mouth pixels are **not** present on the CPU fallback;
- records `facialTransferUnavailable` (telemetry) and must not silently claim transfer parity;
- performs **no per-frame CPU bitmap extraction** (no `glReadPixels`/`Bitmap` copy) to imitate transfer;
- any package that requires `material.facialTransfer@1` is still renderable on CPU fallback (authored texture) but its transfer result is GL/EGL-only. Preview/photo parity for transfer is therefore **GL/EGL-only**; the CPU fallback path is documented as a degraded authored-texture fallback, not a transfer implementation.

**Not doing:** per-frame `glReadPixels`/`Bitmap` extraction, CPU pixel copy, full face swap/generative replacement, audio (W3), new trackers, or a new pass-graph stage.

---

## 2. Phased workstreams

### P-W4.0 — Capability, contract and mask plumbing
- Add capability `material.facialTransfer@1` and optional node/material field `transfer` (additive; PNG sprite/faceMesh/model targets; `source: left_eye|right_eye|mouth` covering the complete eye/mouth regions; `strength 0..1`, `feather 0..1`, optional `mask` asset). Validate fail-closed in `PackageValidator`/`Compiler`; warn-first package budget note (one extra texture sample in the fragment shader).
- Ensure `RenderGraph` passes an **independent camera-source texture** (`cameraColorTextureId`, never the active render target) into `FaceMeshRenderer.render/renderExternal`, `ModelRenderer.render` and sprite rendering (new optional parameter, default 0 → unchanged when absent). Photo EGL: create/keep a separate camera-source copy of the base photo (uploaded once, independent of the scene FBO attachment) and pass it as the camera source; fail closed if it would alias the active render target.
- **Acceptance:** a manifest without `transfer` compiles/renders byte-identically; `transfer` on an unsupported node type fails validation; `cameraColorTextureId` reaches the new material on live and photo EGL without framebuffer feedback; CPU fallback renders the authored texture and records `facialTransferUnavailable`.

### P-W4.1 — Face-mesh transfer (2D character face / face-swap mask)
- Add a `faceTransfer@1` variant of the existing `FS_FACE_TEXTURE` shader (reuse `vScreenUv`, region mask, protection uniforms): `cameraTex * mask * strength + authoredTex * (1 - mask * strength)`, with `feather` widening the mask; reuse `$mask:left_eye`/`$mask:right_eye`/`$mask:mouth` (complete regions, not iris dots) or the material's `mask` asset; source UV driven by the live landmark frame (dynamic, not static).
- **Acceptance:** complete left-eye, right-eye and mouth pixels appear on the 468 face mesh in live preview and photo, aligned to the tracked face at yaw/pitch/roll ±40° and front/rear camera (single-stage mirror respected); feathered edges show no hard cut; no transfer when strength=0; the sampled region tracks landmark motion frame-to-frame.

### P-W4.2 — Character-asset transfer (PNG 2D and GLB 3D talking cat/husky assets)
- Extend `ModelRenderer` / `MaterialRegistry` / `SpriteRenderer` with a `facialTransfer` material variant for **both** PNG 2D sprites/face images and GLB 3D character meshes: per-fragment source UV is computed from the **live landmark frame** of the declared eye/mouth region (dynamic mapping, not a rest-pose constant); sample the independent camera-source texture; mask by the transfer region with `strength`/`feather`.
- Reuse morph/skin/joint-binding deformation and `GlbPoseState` (per-face) so the transferred pixels follow the character's animated eye/mouth (blink via `eyeBlink*`, talk via `jawOpen` from W2 signals, independent of W3 audio); the authored texture remains outside transfer regions.
- **Acceptance:** a cat/husky GLB and a PNG character with eye/mouth regions show the user's actual eyes/mouth moving with the character's blink/jaw morph; static character texture outside regions is unchanged; morph/skin/joint-binding output (W2) unchanged when `transfer` is absent.

### P-W4.3 — Multi-face isolation and preview/photo/video parity
- Per-face transfer uniforms (landmark frame table keyed by `faceIndex`); camera-pixel draw order (already per-face in `RenderGraph`) and `RegionMaskPass` per-face smoothers reused; `FaceRenderInstance` carries the per-face effect runtime; photo EGL uses the same pass with its **independent camera-source copy** (not the scene FBO attachment); CPU fallback documented as authored-texture fallback (`facialTransferUnavailable`).
- **Acceptance:** two faces in live preview each get their own eyes/mouth pixels (no cross-face bleed); a two-face still photo matches the live transfer per face; a video frame captured from the scene FBO contains the same transfer; single-face output unchanged when `transfer` absent.

### P-W4.4 — Performance budgets and low-end behaviour
- One extra camera-texture sample per transfer fragment; no extra render target, no new pass stage; transfer pass participates in `TierPolicy` (`disabledPasses`/`paramOverrides`/`tier paramOverrides`) and `budgets` (`maxFrameMsP95` policy); on Tier C / low-end GPU, `strength` may be lowered or transfer disabled via tier override (opt-in, default enabled on tiers A/B).
- Reuse `FrameTracing`/`LatencyProbe`; no per-frame allocation; camera texture is already resident.
- **Acceptance:** no new RT allocation (RT bytes unchanged); frame-time budget unchanged within noise in headless profiling; Tier C override disables or reduces transfer deterministically; `GlbPoseState`/per-face buffers unchanged in count.

### P-W4.5 — Verification and regression gates
- Headless: manifest/compile/validation; shader compile on the software-GLES harness; uniform/flag forwarding tests; single-face/photo/multi-face state tests; no CPU bitmap extraction assertion (no `glReadPixels` in the live path).
- Device (separate gate): visual alignment at ±40° yaw/pitch/roll, blink/talk, front/rear, still/video parity, two faces, Tier C fallback.
- **Acceptance:** focused JVM tests green; existing `Category10W1*`, `Category10W2*`, `Category8R*`, `StillPipelineStep9UnitTest`, `Phase5GlbMorphSkinningUnitTest` remain green; device checklist documented.

---

## 3. Pitfalls to avoid

| Risk | Guard |
|---|---|
| Per-frame CPU bitmap extraction | GPU camera texture only (`cameraColorTextureId` / independent photo camera-source copy); no `glReadPixels`/`Bitmap` in the live path |
| Framebuffer feedback loop | Transfer samples an independent camera-source texture (live camera copy; photo separate base-photo copy), never the active render target; alias check fails closed to authored texture |
| Static/rest-pose UV mapping | Source UV is computed per fragment from the live landmark frame of the declared region; landmarks drive the mapping dynamically |
| PNG/GLB divergence | Both PNG 2D (sprite/face image) and GLB 3D character paths share the same landmark-frame mapping and material variant |
| Mirror applied twice | Reuse the existing single-stage front-camera mirror convention (`imageToViewTransform` / projection); transfer samples the already-mirrored camera copy |
| CPU fallback divergence | Transfer is GL/EGL-only; CPU fallback explicitly falls back to authored texture and records `facialTransferUnavailable`, never approximates with CPU pixel reads |
| Multi-face bleed | Per-face uniforms/slot tables; masks use per-`faceIndex` smoothers; no shared mutable state |
| Photo/video mismatch | Same pass/uniforms on live and photo EGL (base photo as camera source); video captures the live FBO |
| Hard edges / flicker | Feathered mask + existing one-euro landmark smoothing; no new temporal filter |
| Low-end cost | One extra texture sample per fragment, no new RT; tier override + budget policy; default strength conservative |
| Schema break | `transfer` additive/optional; packages without it byte-identical |

---

## 4. File impact (implementation phase)

| Path | Action |
|---|---|
| `app/src/main/java/com/example/engine/render/MaterialRegistry.kt` | **Modified** — `faceTransfer@1` fragment variant and `facialTransfer` model/sprite material variant |
| `app/src/main/java/com/example/engine/render/FaceMeshRenderer.kt` | **Modified** — bind `cameraTextureId` and transfer uniforms on the face mesh path |
| `app/src/main/java/com/example/engine/render/ModelRenderer.kt` | **Modified** — `cameraColorTextureId` param + landmark-driven transfer sampling for GLB character meshes |
| `app/src/main/java/com/example/engine/render/SpriteRenderer.kt` | **Modified** — landmark-driven transfer sampling for PNG 2D character sprites |
| `app/src/main/java/com/example/engine/render/RenderGraph.kt` | **Modified** — pass independent `cameraColorTextureId` to faceMesh/model/sprite render calls |
| `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt` | **Modified** — independent camera-source copy of the base photo for photo EGL; `facialTransferUnavailable` on CPU fallback |
| `app/src/main/java/com/example/engine/pkg/PackageValidator.kt`, `Compiler.kt`, `CapabilityRegistry.kt` | **Modified** — additive `transfer` field, `material.facialTransfer@1` capability |
| `app/src/main/java/com/example/engine/render/PassGraph.kt`, `TierPolicy` consumers | **Unchanged** — transfer is a material, not a new pass stage; tier controls via existing `paramOverrides`/`disabledPasses` |
| `app/src/test/java/com/example/Category10W4*UnitTest.kt` | **New** — focused tests |

**Non-goals:** audio/viseme lip-sync (W3), generative face replacement, full head swap, CPU pixel extraction, new tracker or model, CPU-fallback transfer emulation (explicitly documented as unsupported).
