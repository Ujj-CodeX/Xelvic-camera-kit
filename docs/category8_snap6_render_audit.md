# Xelvic Category 8 × Snap Camera Kit Category 6 — Capability Gap Audit

**OpenGL ES 3.0 Rendering, Render Targets, Depth/Occlusion & MSAA/TAA**

- **Date:** 2026-12-03
- **Status:** Read-only audit. **No source code was modified.**
- **Xelvic scope:** Category 8 — `engine/render/` (21 Kotlin files today; the mapping PDF's 17-file inventory predates `FaceMeshParts`, `GlbMorph`, `GlbSkinning`, `GlDepthFormat`) plus the render-adjacent `engine/photo/`, `engine/capture/`, `engine/governor/`, and `engine/pkg/` files that Category 8 depends on.
- **Reference scope:** Snap Camera Kit Category 6 — `camera_render_Documents` (#23, core), with overlaps #24 (`Runtime-package-arc`, performance), #25 (`gpu_tips`, Android GPU rules), #18 (`head`, face occluder), #20 (`LensStudio_doc`, face mesh), #21 (`face_image`, 2D depth test/write).
- **Mapping references:** `Xelvic_Codebase_Complete_File_Categorization_and_Pipeline_Map.pdf` (pages 2–4, files 52–68) and `Xelvic_Snap_Kit_PDF_Categorization_Single_Page.pdf` (Category 6 row #23, Category 7 rows #24–#26).
- **Evidence convention:** `file:line` for Xelvic assertions; `_work/ocr/<doc>.txt:line` for Snap/Android assertions. Every material claim below is source-backed.

> **Reference caveat:** Snap's public documentation describes the Camera/Render Target *contract*, not LensCore's internal pass graph. This audit measures documented-capability parity, not internal architectural identity. That distinction is also made in `docs/categories/Xelvic SDK — Engineering Audit.txt:95`.

> **Implementation status (2026-12-04):** **R0 and R1.1 complete; R2.1 implemented.**
> R0: [`category8_r0_contract_lock.md`](category8_r0_contract_lock.md) and
> [`category8_r0_render_baseline.md`](category8_r0_render_baseline.md).
> R1.1: [`category8_r1_render_resources.md`](category8_r1_render_resources.md) adds the compiled
> `renderGraph` Camera/Layer/Render-Target model, fail-closed validation, layer selection and
> camera near/far.
> R2.1: [`category8_r2_live_capture_overlay.md`](category8_r2_live_capture_overlay.md) separates
> display-only overlay content from the Capture/Live scene; still capture excludes overlay.
> R2.1: [`category8_r2_live_capture_overlay.md`](category8_r2_live_capture_overlay.md) separates
> display-only overlay content from the Capture/Live scene; still capture excludes overlay.
> R2.2: [`category8_r2_2_capture_resolution.md`](category8_r2_2_capture_resolution.md) renders the
> Capture target at the encoder resolution independent of the display surface.
> R3: [`category8_r3_msaa.md`](category8_r3_msaa.md) adds 2×/4× MSAA on the `$scene` target with
> multisample resolve before post/presentation, 3D-only `whenRequired`, and tier demotion.
> R3.1: [`category8_r3_1_still_photo_msaa.md`](category8_r3_1_still_photo_msaa.md) applies the same
> policy to the owned-EGL still path (multisample draw FBO → single-sample resolve → readback) and
> reports AA disabled explicitly on the CPU fallback.
> R4a: [`category8_r4_depth_earlyz.md`](category8_r4_depth_earlyz.md) adds sampleable D24/D24S8 depth
> on `$scene`, `depthBuffer` forceOn/Off, `$depth` pass reads and front-to-back opaque sorting.
> R4b: [`category8_r4b_depth_fade.md`](category8_r4b_depth_fade.md) adds the allow-listed
> `post.depthFade@1` depth-consuming effect and records the Early-Z opaque-path audit.
> R1.2a: [`category8_r1_2_resource_binding.md`](category8_r1_2_resource_binding.md) makes `$scene`
> pool-owned (RGBA8+D24) and resolves `$camera`/`$scene`/`$rt` explicitly for custom passes.
> R1.2b: [`category8_r1_2b_multi_camera.md`](category8_r1_2b_multi_camera.md) executes one scene
> camera plus named-RT cameras with `$rt` → `$scene` chaining.
> R1.3: [`category8_r1_3_orthographic.md`](category8_r1_3_orthographic.md) adds orthographic
> cameras (`orthographicSize`, per-camera projection for the scene camera and named-RT prepass,
> `render.orthographic@1`).
> R1.3b: [`category8_r1_3b_per_camera_post.md`](category8_r1_3b_per_camera_post.md) runs a
> non-scene camera's layer-filtered post nodes after its content into its own target, with a
> per-target-size PostRenderer ping-pong cache; per-camera overlay/custom passes stay deferred.
> R1.3c: [`category8_r1_3c_additional_face_prepass.md`](category8_r1_3c_additional_face_prepass.md)
> renders every visible shared-effect face into each named-RT camera target, per-face masks/
> geometry/occluders and layer filtering, capped at two faces.
> Device gates: [`category8_device_golden_gates.md`](category8_device_golden_gates.md) registers the
> R2.1→R5 device checks (`DeviceGoldenGates` + CI tests) with the runbook and result template.
> R5: [`category8_r5_taa.md`](category8_r5_taa.md) adds opt-in rigid-only TAA on `$scene`:
> RGBA16F velocity/history, Halton jitter, reprojection + neighbourhood clamp + depth rejection,
> non-rigid exclusion, history resets and `render.taa@1`.
> R6: [`category8_r6_hardening.md`](category8_r6_hardening.md) adds the RT byte budget and
> pass-graph cycle/order validation, FP16 named targets and FP16 post ping-pong, `RenderDiagnostics`
> HUD telemetry, governor AA demotion before visual tier, the GLES 3.0 install guard and ASTC
> container support. OIT and sRGB were deferred here with documented rationale.
> R7: [`category8_r7_oit.md`](category8_r7_oit.md) delivers the R6 remainder A6.1 — opt-in
> four-layer depth-peel OIT on `cameras[].oitLayers`, `render.oit@1`, and the OIT-off guarantee that
> transparency keeps the R0 renderOrder+z sort.
> R1.3d: [`category8_r1_3d_per_camera_overlay.md`](category8_r1_3d_per_camera_overlay.md) delivers
> the R1.3b overlay deferral — a named-RT camera renders its layer-selected `overlay` nodes last in
> its own chain, and the fail-closed guard narrows to "not selected by any camera".
> R4c: [`category8_r4c_log_depth_alpha_test.md`](category8_r4c_log_depth_alpha_test.md) adds
> shader-wide logarithmic-depth variants for every depth writer (unlit/lambert/pbr/faceTexture/
> occluder), validates `depthMode: log` on the `$scene` camera with the canonical graph, and splits
> `OPAQUE_NODES` into discard-free `opaqueCore` followed by discard-based `opaqueMask`.
> Remaining: the sRGB framebuffer/sampling pipeline (documented decision in R6; A6.4 is satisfied by
> that documentation, and the reference package contract has no colour-space field). OIT is delivered
> (R7); per-camera overlay is delivered (R1.3d).

---

## 0. Verdict at a glance

Xelvic's render core is a competent, deterministic, data-driven 9-stage GLES 3.0 graph. It is **not** a Snap Category 6 equivalent. The strongest areas are the depth-only occluder state machine, the pooled render-target allocator, the canonical pass ordering, and the shared still/photo render path. The missing areas are structural: there are no Camera or Layer objects, no explicit render-target graph, no Live/Capture/Overlay output split, no MSAA, no TAA, no velocity buffer, no sampleable depth target, no OIT, and no render-target budget.

Feature-level result across 38 assessed Category 6 capabilities (39 matrix rows minus one N/A design constraint — G33, rigid-only TAA):

| Status | Count | Share |
|---|---:|---:|
| Equivalent | 4 | 11% |
| Partial | 11 | 29% |
| Absent | 23 | 61% |

The single N/A row (G33) is a Snap-documented constraint for TAA, not a Xelvic capability. The out-of-scope ray-tracing row (G21) is counted as absent only in the raw matrix; excluding it leaves the split unchanged at 4/11/22 of 37 (11% / 30% / 59%).

| Area | Current state | Highest severity |
|---|---|---|
| Camera model (types, layers, per-camera target) | One implicit perspective camera; no Layer bitmask | **S1** |
| Render Target graph (RT assets, chaining, render order, depth RT, mip level, mask) | One implicit scene FBO; linear pass list; named RTs exist but are not first-class | **S1** |
| Live / Capture / Overlay targets | Single scene target reused for preview, video and overlays | **S1** |
| MSAA | Entirely absent | **S1** |
| TAA + velocity | Entirely absent; occluder depth-only equivalent exists | **S2** |
| Depth model (depth texture, log mode, buffer controls, D24S8) | Renderbuffer D24 only; no depth sampling/controls | **S2** |
| Early-Z / overdraw hygiene | Alpha-test `discard`, unsorted opaque pass, per-frame framebuffer copy | **S3** |
| OIT | Absent; renderOrder + z sorting only | **S3** |
| Formats / RT budgets / compression / sRGB | RGBA8/R8 only; uncompressed uploads; no RT cap | **S3** |
| Runtime guard (GLES 3.0 manifest) | Not declared | **S4** |

**Bottom line:** Category 6 parity is a **render-target-graph and anti-aliasing programme**, not a shader-tuning exercise. R1 (camera/RT graph foundation) must land before MSAA/TAA/Live-Capture can be implemented correctly; otherwise each feature will be bolted onto the implicit single-FBO path and will need rework.

---

## 1. Method and evidence base

### 1.1 Xelvic files read in full or in relevant sections

| Layer | Files |
|---|---|
| Render core | `RenderGraph.kt`, `PassGraph.kt`, `RtPool.kt`, `CompositionSurface.kt`, `XelvicGlSurfaceView.kt`, `OccluderPass.kt`, `GlDepthFormat.kt`, `PostRenderer.kt`, `RegionMaskPass.kt`, `RecolorPass.kt`, `FaceMeshRenderer.kt`, `ModelRenderer.kt`, `MaterialRegistry.kt`, `SpriteRenderer.kt`, `TextureCache.kt`, `GlResourceOwner.kt`, `NodeRendererRegistry.kt` |
| Still / capture | `OffscreenRenderer.kt`, `StillPipeline.kt`, `VideoRecorderPipeline.kt` (interaction points), `CameraInputSurface.kt` (interaction points) |
| Policy / schema | `CompiledEffect.kt`, `Compiler.kt`, `PackageValidator.kt`, `TierPolicy.kt`, `PerformanceGovernor.kt`, `CapabilityRegistry.kt` |
| Config | `AndroidManifest.xml` |
| Tests | `ChunkG0PassGraphRtPoolAndBindingUnitTest.kt`, `ChunkB0PathBAndPassOrderUnitTest.kt`, `Phase3OcclusionCompletenessUnitTest.kt`, `FaceMeshOccluderParityUnitTest.kt` (assertion shape only) |

### 1.2 Snap / Android reference documents

| Ref | File | Lines used |
|---|---|---|
| #23 | `_work/ocr/camera_render_Documents.txt` | camera types 24–40; camera settings 41–76; render order 86–90; depth mode 90–94; device property 95–100; clear options 103–107; RT settings 133–186; AA 155–168, 188–214; scene targets 246–284; layers 286–351; multi-camera chaining 352–386 |
| #24 | `_work/ocr/Runtime_package_arc.txt` | RTT limits 355–360; RTT order 367–381; clear depth 434; MSAA only on 3D 436–439; OIT 237–240; 2D depth off 611–616 |
| #25 | `_work/ocr/gpu_tips.txt` | early-Z 227–264; formats 288–303; backface 411–421; overdraw 436–449 |
| #18 | `_work/ocr/head.txt` | Face Occluder 87–95 |
| #20 | `_work/ocr/LensStudio_doc.txt` | Face Mesh UV0/UV1, skull/ear 95–147 |
| #21 | `_work/ocr/face_image.txt` | depth test/write 100–122 |

### 1.3 Prior Xelvic rendering audit reused

`docs/xelvic_rendering_path_audit.md` establishes that Path A (`TRANSPARENT_OVERLAY`) and Path B (`SINGLE_SCENE_GL`) are two composition modes of **one** render graph, sharing `RenderGraph`, `SceneEvaluator` and shaders. This audit treats that as fact and does not re-derive it.

---

## 2. Reference capability model — what Category 6 requires

### 2.1 Camera component (#23, pp. 1–3)

| Capability | Reference requirement | Source |
|---|---|---|
| Perspective camera | Simulates real-world perspective; used for 3D models | `camera_render_Documents.txt:25-28` |
| Orthographic camera | No perspective distortion; used for 2D Screen Image/Text | `camera_render_Documents.txt:29-31` |
| Overlay camera | Orthographic preset rendering to a new RT used as Overlay Target | `camera_render_Documents.txt:39-40` |
| Layers | Camera renders only objects on selected Layer bitmask(s) | `camera_render_Documents.txt:77-78, 286-351` |
| Render Target | Sets the camera's output RT; multiple cameras may share one | `camera_render_Documents.txt:78-79, 108-127` |
| Render Order | Controls order within the camera's RT; lower = earlier | `camera_render_Documents.txt:86-87` |
| Mask Texture | Opacity mask applied to the camera output | `camera_render_Documents.txt:88` |
| Camera Type | Perspective or Orthographic | `camera_render_Documents.txt:89` |
| Depth Mode | Regular vs logarithmic depth precision | `camera_render_Documents.txt:90-94` |
| Device Property | None / Physical Aspect / Physical Fov / All Physical | `camera_render_Documents.txt:95-100` |
| Near / Far | Render distance range | `camera_render_Documents.txt:101-102` |
| Clear Color | RT filled by input texture or plain color; alpha always 1 | `camera_render_Documents.txt:103-104` |
| Clear Depth | Clears depth from previous RT | `camera_render_Documents.txt:105` |
| Depth Render Target | Optional depth output target | `camera_render_Documents.txt:50-51` |
| Mipmap Level | Camera renders into a specific mip level | `camera_render_Documents.txt:51` |
| OIT Layers | Order-independent transparency layer selection | `camera_render_Documents.txt:61` |
| Ray Tracing | Optional ray-traced output | `camera_render_Documents.txt:63` |

### 2.2 Render Target component (#23, pp. 3–5)

| Capability | Reference requirement | Source |
|---|---|---|
| Use Screen Resolution | RT at app render resolution | `camera_render_Documents.txt:155` |
| Resolution Scale | Relative scale (e.g. 1.00) | `camera_render_Documents.txt:156` |
| Antialiasing Mode | Disabled / MSAA / TAA | `camera_render_Documents.txt:155-168` |
| Clear Color Option | None / Background / Color / Texture | `camera_render_Documents.txt:174-185` |
| Depth Buffer | Auto / ForceOn / ForceOff | `camera_render_Documents.txt:184` |
| Antialiasing Quality / MSAA Strategy | Ultra, “Only When Required”, MSAA strategy | `Runtime_package_arc.txt:449-457` |

**AA semantics (#23, pp. 5–7):**
- MSAA is hardware polygon-edge AA; it **cannot** resolve shader aliasing inside polygons; overhead is relatively low (`camera_render_Documents.txt:155-161, 202-209`).
- TAA is software temporal AA; resolves polygon edges **and** shader aliasing; load and frame cost can be noticeable; **only rigid transforms are supported** — no skinning or runtime vertex animation; non-rigid transforms/texture animation may smear (`camera_render_Documents.txt:162-168`).
- Occluders must disable velocity write (`Discard Velocity But Write Depth`), otherwise a face occluder drags the user's face in the background video (`camera_render_Documents.txt:210-214`).

### 2.3 Scene outputs (#23, pp. 8–10)

- **Live Target** — what the user sees live and during recording.
- **Capture Target** — the output of the recorded snap; may differ so UI/hints can be hidden from the final capture.
- **Overlay Target** — the only target rendered at native display resolution; cannot be added to the captured Snap.
- Sources: `camera_render_Documents.txt:246-284`.

### 2.4 Performance rules (#24/#25)

- Limit RT count; sharing one RT across cameras is more performant (`Runtime_package_arc.txt:355-360, 221-223`).
- Render-target order must match logical dependencies (`Runtime_package_arc.txt:367-381`).
- Clear depth on the first camera/RT, especially with 3D (`Runtime_package_arc.txt:434`).
- Enable MSAA only for 3D cameras/objects; 2D gets no benefit (`Runtime_package_arc.txt:436-439`).
- OIT is expensive; use only when visually meaningful; four-layer mode preferred (`Runtime_package_arc.txt:237-240`).
- Disable depth test/write for 2D materials where possible (`Runtime_package_arc.txt:611-616`).
- Avoid `discard` and `gl_FragDepth`; both disable Early-Z (`gpu_tips.txt:227-264`).
- Prefer D24S8 over D32S8 (−20% memory); ASTC for color; R16F/RG16F for post buffers (`gpu_tips.txt:288-303`).
- Enable backface culling; reduce overdraw, render front-to-back (`gpu_tips.txt:411-421, 436-449`).

---

## 3. Xelvic current implementation — source-backed map

### 3.1 Render graph and pass order

`RenderGraph.render()` executes a `PassGraph` whose canonical form has nine stages:

`CAMERA_FRAME → CAMERA_PIXEL_PASSES → CLEAR_DEPTH → OCCLUDERS → OPAQUE_NODES → TRANSPARENT_NODES → POST_NODES → OVERLAY_NODES → FINAL_OUTPUT`

- Canonical pass list: `PassGraph.kt:309-391`.
- Execution loop: `RenderGraph.kt:462-894`.
- Camera-pixel pass (face paint, eye colour, recolor) runs **before** 3D depth/occluders: `RenderGraph.kt:530-682`.
- Depth clear: `RenderGraph.kt:683-687`.
- Occluders: `RenderGraph.kt:688-742`.
- Opaque: `RenderGraph.kt:743-761`.
- Transparent (sorted by `renderOrder`, then z): `RenderGraph.kt:762-797`.
- Post: `RenderGraph.kt:798-830`.
- Overlay: `RenderGraph.kt:831-853`.
- `FINAL_OUTPUT` is a bookkeeping stage only — no GL presentation occurs inside `RenderGraph`: `RenderGraph.kt:854-856`.
- Temporary RTs returned to pool at frame end: `RenderGraph.kt:896-897`.

This ordering is correct for the existing effects and is locked by tests (`ChunkB0PathBAndPassOrderUnitTest.kt:239-263`, `ChunkG0PassGraphRtPoolAndBindingUnitTest.kt:114-124`).

### 3.2 Render targets and composition surfaces

- `RenderGraph` **never binds an FBO**. A search of `RenderGraph.kt` for `glBindFramebuffer` / `glFramebufferTexture2D` / `glFramebufferRenderbuffer` returns no matches. The `$scene` target is whatever the caller bound.
- Path B binds `SingleSceneCompositionSurface.sceneFbo`, created as **RGBA8 colour texture + D24 depth renderbuffer** at surface size: `CompositionSurface.kt:735-739, 945-1014`.
- Path A renders directly to default FBO 0 after a transparent clear: `CompositionSurface.kt:639-645`.
- Path B presents `sceneColorTex` to FBO 0 after the graph: `CompositionSurface.kt:1163-1199`.
- Video recording blits that **same** `sceneFbo`/`sceneColorTex` into MediaCodec: `CompositionSurface.kt:1217-1235`.
- Still photo uses a separate `OffscreenRenderer` FBO, also RGBA8 + D24: `OffscreenRenderer.kt:345-391`.
- `RtPool` supports only `RGBA8` (4 B/px) and `R8` (1 B/px): `RtPool.kt:23-41`. Texture allocation: `RtPool.kt:256-281`. Optional depth is a renderbuffer, never a texture: `RtPool.kt:283-295`.
- No production call site passes `withDepth = true`; a repository-wide search returns no matches. Named RTs are therefore **colour-only**.
- Named RTs are leased only for custom manifest passes or masks: `RenderGraph.kt:477-527`, `RegionMaskPass.kt:1509-1531`, `PostRenderer.kt:1477-1500`.

**Consequence:** the data model has `$scene`, `$camera`, `$rt:<name>` and `$mask:<id>` references (`PassGraph.kt:9-60`), but only named RTs and masks are first-class GL objects. `$scene` is an implicit caller-owned FBO; `$camera` is never resolved to a camera texture in custom passes.

### 3.3 Depth and occlusion

- Depth format is `GL_DEPTH_COMPONENT24` everywhere (`GlDepthFormat.kt:11-17`), with no stencil, no depth texture, no log-depth path.
- The face/head occluder is the strongest Category 6-equivalent implementation:
  - `beginPass()` captures incoming GL state and forces depth-only state: `GL_LEQUAL`, depth write on, blend off, cull off, colour mask all false — `OccluderPass.kt:321-364`.
  - `renderFaceMesh()` unprojects landmarks, applies the rigid pose correction `T = M_pred · M_landmark⁻¹`, pushes vertices back along view rays, and draws depth-only: `OccluderPass.kt:430-469`.
  - `endPass()` restores every field: `OccluderPass.kt:471-497`.
  - Supports ellipsoid (3 LODs), box, nose-bridge and custom glTF meshes: `OccluderPass.kt:151-319, 505-542`; dispatch: `RenderGraph.kt:700-726`.
- Depth clear occurs after camera-pixel passes and before occluders: `RenderGraph.kt:683-687`.
- Depth test/write is set per material for sprites, face mesh and models:
  - Sprite: `RenderGraph.kt:1099-1105`.
  - Face mesh: `RenderGraph.kt:1163-1170`.
  - Model: `ModelRenderer.kt:355-370`.
- Global depth test/blend is enabled at surface creation: `XelvicGlSurfaceView.kt:666-668`.
- The EGL config requests 8/8/8/8 colour plus 24-bit depth, falling back to 16-bit; no stencil, no multisample attributes: `XelvicGlSurfaceView.kt:339-447` (spec arrays at 390–410).

### 3.4 Materials, blending and state

- Material depth/blend fields exist and compile: `CompiledEffect.kt:302-305`; defaults: `Compiler.kt:183-186`.
- Blend modes: opaque, alpha, additive, multiply, screen, overlay, soft light. Overlay/soft-light are documented fixed-function approximations (`SpriteRenderer.kt:412-434`).
- Model blend/depth/cull state: `ModelRenderer.kt:336-370`.
- Alpha-mask materials use `discard` in the fragment shader (`MaterialRegistry.kt:99-101, 266`), and `RecolorPass` uses `discard` in three branches (`RecolorPass.kt:121, 136, 159`).
- No `gl_FragDepth` writes exist.
- No explicit early-Z prepass; opaque nodes are drawn in node-index order, not front-to-back (`RenderGraph.kt:743-749`).

### 3.5 Anti-aliasing

There is **no MSAA and no TAA anywhere** in the engine:

- No `glRenderbufferStorageMultisample`, no multisample FBO, no `EGL_SAMPLE_BUFFERS`/`EGL_SAMPLES`, no resolve blit for AA. Repository-wide searches for `msaa|multisampl|antialias|taa` return only `DebugOverlay`'s Canvas `isAntiAlias` flags.
- Render targets are single-sample `glTexImage2D` allocations (`RtPool.kt:258-270`, `PostRenderer.kt:1383-1391`, `CompositionSurface.kt:973-982`).
- `TierPolicy.EffectiveTierConfig` has no AA field: `TierPolicy.kt:14-23`.
- `PerformanceGovernor` degradation steps cover tracker cadence, tier, texture size, occluder segments and preview quality — not AA: `PerformanceGovernor.kt:849-945`.

### 3.6 Still, video and offscreen

- Live preview, video and still photo share the same `RenderGraph`/`PassGraph` semantics, but **not the same target**:
  - Live/video: `SingleSceneCompositionSurface.sceneFbo` (`CompositionSurface.kt:945-1014, 1217-1235`).
  - Still: `OffscreenRenderer` own EGL/FBO (`OffscreenRenderer.kt:345-391, 479-541`).
  - GL overlay snapshot: temporary RGBA8 + D24 FBO (`XelvicGlSurfaceView.kt:920-1014`).
- There is no Live-vs-Capture content split: overlay nodes are drawn into the same scene target that is recorded (`RenderGraph.kt:831-853`; `CompositionSurface.kt:1217-1235`).
- Overlay nodes do not render at native display resolution; they render at `surfaceWidth × surfaceHeight` into the scene target.

### 3.7 Tier and governor control

- Tier overrides support `disabledPasses`, `passScaleOverrides` and parameter overrides: `TierPolicy.kt:14-23`; pass application: `PassGraph.kt:228-296`.
- Governor drives texture caps, tracker cadence and occluder segments (`PerformanceGovernor.kt:849-945`; occluder segment values `PerformanceGovernor.kt:276-280, 927-938`).
- There is no AA quality knob, no RT budget knob, and no per-target resolution policy.

### 3.8 Data flow (current)

```
CameraX OES / bitmap
        │
        ▼
SingleSceneCompositionSurface.sceneFbo  (RGBA8 + D24 renderbuffer, surface-size)
        │  (Path A: default FBO 0, transparent clear)
        ▼
RenderGraph.render(effect, faceState, evaluator)
        │
        ├─ CAMERA_FRAME        (caller-bound target; no explicit FBO bind)
        ├─ CAMERA_PIXEL_PASSES (face paint / eyeColor / recolor)
        ├─ CLEAR_DEPTH
        ├─ OCCLUDERS           (depth-only, colour mask off)
        ├─ OPAQUE_NODES        (node order; no front-to-back sort)
        ├─ TRANSPARENT_NODES   (renderOrder, then z)
        ├─ POST_NODES          (RGBA8 ping-pong, no depth)
        ├─ OVERLAY_NODES       (same target, surface resolution)
        └─ FINAL_OUTPUT        (bookkeeping only)
        │
        ├─► FBO 0 (live preview)
        └─► VideoRecorderPipeline (same sceneColorTex)
```

---

## 4. Capability gap matrix

Status key: **E** = equivalent, **P** = partial, **A** = absent. Severity: **S1** critical, **S2** high, **S3** medium, **S4** low.

### 4.1 Camera and render-target graph

| ID | Snap Category 6 capability | Xelvic status | Evidence | Impact | Sev |
|---|---|---|---|---|---|
| G1 | Perspective camera object | **E** (fixed perspective) | `RenderGraph.kt:394-405`; `FacePoseAdapter.createCameraProjection` | No camera asset, but 3D projection is correct | — |
| G2 | Orthographic camera | **A** | No orthographic projection path in `RenderGraph`/`ProjectionParams` usage | Screen images/UI cannot use a 2D camera contract | S3 |
| G3 | Overlay camera preset | **P** | Overlay nodes are screen-space but no separate overlay camera/target (`RenderGraph.kt:831-853`) | No native-res overlay target; cannot exclude overlays from capture | S2 |
| G4 | Camera Layers bitmask | **A** | `CompiledEffect` has no layers (`CompiledEffect.kt:11-36`); renderer partitions by node type only (`RenderGraph.kt:425-460`) | Cannot multi-camera render subsets; effects cannot isolate content | S1 |
| G5 | Per-camera Render Target | **A** | Single implicit scene target; no `cameras[]` schema | Cannot share/chain targets; no 3D-vs-2D target separation | S1 |
| G6 | Multiple cameras + RT chaining | **A** | Linear `PassGraph`; no camera order config (`PassGraph.kt:309-391`) | No compositing of separately rendered layers; no motion-blur/segmentation-style chains | S1 |
| G7 | Render Order within RT | **P** | Pass order + node `renderOrder` exist (`PassGraph.kt:309-391`; `RenderGraph.kt:764-779, 800-844`), but no camera-level order | Ordering is expressible only through the fixed stage list | S2 |
| G8 | Depth Render Target | **A** | Depth is a renderbuffer, not a texture (`RtPool.kt:283-295`; `CompositionSurface.kt:992-1001`) | No depth read/sampling; no depth-based effects | S2 |
| G9 | Mipmap Level | **A** | No mip-level camera/target field; textures upload with mipmaps but RTs have one level | Cannot render into a mip level | S4 |
| G10 | Mask Texture (camera-level) | **A** | Masks exist as pass outputs (`RegionMaskPass.kt:1509-1531`), not camera masks | No per-camera opacity mask | S4 |
| G11 | Depth Mode (regular/log) | **A** | D24 regular only (`GlDepthFormat.kt:11-17`) | Far/large 3D scenes lose precision | S3 |
| G12 | Device Property (aspect/FOV) | **P** | Projection derives from `FaceState.projectionParams` (`RenderGraph.kt:394-405`), not a camera asset | No package-level device camera policy | S3 |
| G13 | Near / Far | **E** | From `FaceState.projectionParams` (`RenderGraph.kt:398-405`) | Correct for face-scale scenes | — |
| G14 | Clear Color options (None/Background/Color/Texture) | **P** | Hardcoded: transparent in Path A (`CompositionSurface.kt:639-645`), black in Path B (`CompositionSurface.kt:1122-1124`) | No per-target clear contract | S3 |
| G15 | Clear Depth option | **P** | Depth always cleared once per frame (`RenderGraph.kt:683-687`; `XelvicGlSurfaceView.kt:764-765`) | No per-camera clear-depth control | S3 |
| G16 | OIT Layers | **A** | No OIT implementation; transparent sort only (`RenderGraph.kt:762-779`) | Overlapping transparent props cannot resolve order-independently | S3 |
| G17 | RT resolution scale / Use Screen Resolution | **P** | Scene target is surface-size (`CompositionSurface.kt:1116-1120`); only per-pass scale exists (`PassGraph.kt:241-248`) | No per-RT resolution policy or capture resolution | S2 |
| G18 | RT Clear Color Option | **P** | Same as G14; no RT asset | No contract | S3 |
| G19 | RT Depth Buffer Auto/ForceOn/ForceOff | **A** | Scene RT always has D24; dead RTs have none; no toggle | Cannot force-off depth for 2D or force-on for custom RTs | S2 |
| G20 | Live / Capture / Overlay targets | **A** | One scene target used for preview, recording and overlays (`CompositionSurface.kt:1163-1235`) | Recorded snap contains overlays/hints; no native-res overlay | **S1** |
| G21 | Ray Tracing | **A** | No implementation | Explicitly out of scope | — |

### 4.2 Depth and occlusion

| ID | Snap capability | Xelvic status | Evidence | Impact | Sev |
|---|---|---|---|---|---|
| G22 | Face/head occlusion hides 3D props | **E** | `OccluderPass.kt:321-497`; dispatch `RenderGraph.kt:688-742` | Strong existing parity | — |
| G23 | “Discard Velocity But Write Depth” on occluders | **P** | Depth write/colour discard exists (`OccluderPass.kt:345-352`); no velocity buffer exists | The depth half is correct; the velocity half is unimplementable until R5 | S2 |
| G24 | Depth pre-pass / depth texture for effects | **A** | No depth sampling (`GlDepthFormat.kt`; no `GL_DEPTH_COMPONENT` texture) | Cannot do depth-aware post, SSR, fog, DOF | S2 |
| G25 | D24S8 depth-stencil | **P** | D24 only, no stencil (`GlDepthFormat.kt:11-17`) | Stencil-based effects impossible; D24 already saves memory vs D32 | S3 |
| G26 | Early-Z preservation | **P** | `discard` in alpha-mask and recolor shaders (`MaterialRegistry.kt:99-101`; `RecolorPass.kt:121/136/159`); no `gl_FragDepth` | Alpha-tested props disable Early-Z; overdraw cost | S3 |
| G27 | Opaque front-to-back ordering | **A** | Opaque loop uses node order (`RenderGraph.kt:743-749`) | Extra overdraw on multi-prop scenes | S3 |
| G28 | Backface culling | **E** | Per-material cull/default back (`ModelRenderer.kt:364-370`; `SpriteRenderer` quads disable cull as needed) | Good | — |

### 4.3 Anti-aliasing

| ID | Snap capability | Xelvic status | Evidence | Impact | Sev |
|---|---|---|---|---|---|
| G29 | MSAA (Disabled/MSAA/TAA selector) | **A** | No multisample FBO/EGL/renderbuffer/resolve; searches return none | Polygon-edge aliasing on all 3D props | **S1** |
| G30 | MSAA quality / strategy (“Ultra”, “Only When Required”) | **A** | No AA fields in `TierPolicy` (`TierPolicy.kt:14-23`) | Cannot trade quality/cost per tier | S2 |
| G31 | MSAA only for 3D RTs | **A** | No AA at all | Once added, must be gated to 3D to avoid cost on 2D | S3 |
| G32 | TAA (temporal, shader aliasing) | **A** | No history buffer, jitter, reprojection or velocity | Specular shimmer/procedural aliasing unresolved | S2 |
| G33 | TAA rigid-only / no skinning | **N/A today** | No TAA; Snap itself documents this limitation (`camera_render_Documents.txt:162-168`) | Must be a design constraint in R5 | — |

### 4.4 Formats, budgets and runtime guards

| ID | Snap / Android capability | Xelvic status | Evidence | Impact | Sev |
|---|---|---|---|---|---|
| G34 | RT count/memory budget | **A** | No RT cap in `PackageValidator` (`PackageValidator.kt:41-47`); no byte budget at runtime | Unbounded custom RTs can exhaust RAM | S2 |
| G35 | FP16 post buffers (R16F/RG16F) | **A** | `RtPool` only RGBA8/R8 (`RtPool.kt:23-41`) | Bandwidth waste / banding trade-off uncontrolled | S3 |
| G36 | ASTC / compressed textures | **A** | `TextureCache` uploads decoded bitmaps via `GLUtils.texImage2D` (`TextureCache.kt:556-583`) | Larger GPU memory/bandwidth than Snap guidance | S3 |
| G37 | sRGB-correct sampling/rendering | **A** | No `GL_SRGB8_ALPHA8`/`GL_FRAMEBUFFER_SRGB`; textures uploaded as linear RGBA | PBR/beauty colour accuracy risk | S3 |
| G38 | Pass/RT resource declaration validation | **P** | Validator only checks pass asset references (`PackageValidator.kt:521-538`); no reads/writes validation, no cycle/format/scale checks | Malformed graphs fail at runtime, not compile time | S2 |
| G39 | GLES 3.0 device guard | **A** | Manifest declares only `camera.any` (`AndroidManifest.xml:5-7`); renderer requests ES 3 (`XelvicGlSurfaceView.kt:301`) | Unsupported devices fail at context creation instead of being filtered by Play | S4 |

### 4.5 Gap counts

- **Equivalent:** G1, G13, G22, G28 (4) + G33 is a N/A constraint, not a capability.
- **Partial:** G3, G7, G12, G14, G15, G17, G18, G23, G25, G26, G38 (11).
- **Absent:** G2, G4, G5, G6, G8, G9, G10, G11, G16, G19, G20, G21, G24, G27, G29, G30, G31, G32, G34, G35, G36, G37, G39 (23).
- Counting G33 as a design constraint rather than a feature, the parity split is **4 equivalent / 11 partial / 23 absent** — i.e. **11% fully equivalent, 29% partial, 61% absent**. This matches the §0 summary.

---

## 5. Detailed findings

### F1 — There is no Camera/Layer/Render-Target graph (S1)

**Finding.** Xelvic has a pass graph, not a camera/RT graph. There is no `cameras[]`, no `layers`, no per-camera target, no camera render order, and no RT chaining. The renderer partitions nodes by type into fixed stages and renders into one implicit target.

**Evidence.**
- `CompiledEffect` fields: `CompiledEffect.kt:11-36`.
- Fixed stage list: `PassGraph.kt:309-391`.
- Node partition by type: `RenderGraph.kt:425-460`.
- No `glBindFramebuffer` in `RenderGraph.kt` (verified by search).
- Snap reference: `camera_render_Documents.txt:24-107, 286-386`.

**Consequence.** The engine cannot express “render layer L1 with Camera A to RT1, then composite RT1 under Camera B”, which is the core Category 6 composition model. Every later AA/RT feature will be constrained by the implicit single-target design.

### F2 — Live, Capture and Overlay are one target (S1)

**Finding.** The scene FBO is used for live preview, video recording and overlay nodes. There is no Capture Target that differs from Live, and no native-resolution Overlay Target.

**Evidence.**
- Overlay nodes render into the scene target: `RenderGraph.kt:831-853`.
- Video records the same scene texture: `CompositionSurface.kt:1217-1235`.
- Snap requires separate Live/Capture/Overlay targets: `camera_render_Documents.txt:246-284`.

**Consequence.** UI/hints drawn as overlay nodes appear in the recorded MP4. A future “hide hints in capture” feature cannot be implemented without a target split.

### F3 — MSAA is entirely absent (S1)

**Finding.** No multisample renderbuffers, FBOs, EGL attributes or resolve blits exist. All targets are single-sample.

**Evidence.**
- `RtPool.kt:258-295` — `glTexImage2D`, `glRenderbufferStorage`, no `*Multisample`.
- `CompositionSurface.kt:973-1001` — RGBA8 + D24, single-sample.
- `XelvicGlSurfaceView.kt:390-410` — EGL spec has no `EGL_SAMPLE_BUFFERS`/`EGL_SAMPLES`.
- Snap reference: `camera_render_Documents.txt:155-161, 202-209`.

**Consequence.** Polygon-edge aliasing on all 3D props; the engine cannot meet the documented MSAA capability at any tier.

### F4 — TAA and velocity are absent (S2)

**Finding.** There is no history buffer, no jitter, no previous view-projection, no velocity/motion-vector target, and no reprojection. The only “velocity” in the codebase is head-pose velocity used by prediction, not per-pixel screen velocity.

**Evidence.**
- No RG16F/RGBA16F targets (`RtPool.kt:23-41`).
- No `glBlendEquation`/history ping-pong for AA; post ping-pong is RGBA8 only (`PostRenderer.kt:1383-1391`).
- Snap reference: `camera_render_Documents.txt:162-168, 210-214`.

**Consequence.** Shader aliasing and specular shimmer cannot be resolved. Critically, Snap's own documentation says TAA supports rigid transforms only; applying it to Xelvic's deforming 478-vertex face mesh would smear. TAA must therefore be a **rigid-prop-only** feature with explicit masking, not a global toggle.

### F5 — Depth is a renderbuffer, not a render target (S2)

**Finding.** Depth exists only as `GL_DEPTH_COMPONENT24` renderbuffers. It cannot be sampled. There is no Depth Render Target, no depth mode, no per-target depth enable, and no stencil.

**Evidence.**
- `GlDepthFormat.kt:11-17`.
- `RtPool.kt:283-295`.
- `CompositionSurface.kt:992-1001`.
- No `GL_DEPTH_COMPONENT` texture anywhere (verified by search).
- Snap reference: `camera_render_Documents.txt:50-51, 90-94, 184`.

**Consequence.** Depth-of-field, fog, depth-aware outline, depth-based occlusion queries and “read scene depth” effects are impossible. Custom RTs are colour-only because no call site passes `withDepth = true`.

### F6 — Data-driven RT binding is incomplete and partly implicit (S2)

**Finding.** `PassNode.reads/writes` accepts `$camera`, `$scene`, `$rt:<name>`, `$mask:<id>` and `$output`, but custom-pass execution resolves only named RTs and masks explicitly. `$camera` is never bound to the camera texture; `$scene` reads fall back to a `glCopyTexSubImage2D` from the *write* target; `$scene`/`$output` writes rely on whatever FBO the caller bound.

**Evidence.**
- Ref grammar: `PassGraph.kt:9-60`.
- Custom-pass input resolution handles only `NAMED_RT` and `MASK`: `PostRenderer.kt:1702-1723`.
- Write target resolution: `PostRenderer.kt:1729-1737`.
- Copy fallback when `directInputTexId == 0`: `PostRenderer.kt:1834-1844`.
- `RenderGraph` never binds `$scene`: search of `RenderGraph.kt` for FBO calls returns none.

**Consequence.** A custom manifest pass that declares `reads: ["$scene"]` and `writes: "$rt:beauty"` copies the uninitialised `$rt:beauty` target, not the scene. A pass that declares `reads: ["$camera"]` reads the current target. The 9-stage canonical path is unaffected only because post processing is invoked with the caller's FBO already bound. This is a correctness defect in the “arbitrary RT graph” feature, not merely a missing feature.

### F7 — Early-Z and overdraw hygiene are only partial (S3)

**Finding.** Alpha-mask and recolor shaders use `discard`; opaque nodes are not front-to-back sorted; no depth prepass exists. Backface culling is present per material, and no `gl_FragDepth` writes exist.

**Evidence.**
- `MaterialRegistry.kt:99-101, 266`.
- `RecolorPass.kt:121, 136, 159`.
- `RenderGraph.kt:743-749` (node order).
- Android guidance: `gpu_tips.txt:227-264, 436-449`.

**Consequence.** Early-Z is disabled for alpha-tested props and recolor passes; overdraw is higher than necessary. This is a performance-parity gap, not a visual-correctness one.

### F8 — RT formats, budgets and runtime guard are missing (S3/S4)

**Finding.** Only RGBA8/R8 targets; post ping-pong is always RGBA8 even for half/quarter-scale passes; uncompressed texture uploads; no sRGB framebuffer; no RT count/byte cap in the validator; manifest does not declare GLES 3.0.

**Evidence.**
- `RtPool.kt:23-41`.
- `PostRenderer.kt:1356-1403` (resize/reallocate ping-pong at target size).
- `TextureCache.kt:556-583`.
- `PackageValidator.kt:41-47, 521-538`.
- `AndroidManifest.xml:5-7`.
- Snap/Android guidance: `Runtime_package_arc.txt:355-360`, `gpu_tips.txt:288-303`.

**Consequence.** Bandwidth and memory are not controlled; a manifest can allocate unbounded named RTs; unsupported devices are not filtered at install time.

### F9 — OIT is absent (S3)

**Finding.** Transparent nodes are sorted by `renderOrder` then z; there is no per-pixel or per-layer accumulation and no 4-layer OIT.

**Evidence.** `RenderGraph.kt:762-779`; Snap guidance `Runtime_package_arc.txt:237-240`.

**Consequence.** Intersecting transparent props (glass lenses over particles) can pop in the wrong order; the documented OIT capability is unavailable.

---

## 6. Cross-category dependencies

### 6.1 Dependency table

| Category | Direction | Concrete touchpoints | What must change for Category 6 |
|---|---|---|---|
| **Cat 2 — Camera input / OES** | Cat 2 → Cat 8 | `CameraInputSurface` supplies the OES/2D camera texture; Pass 1 draws it into `sceneFbo` (`CompositionSurface.kt:1066-1127`) | Live/Capture split must decide which surface owns the camera texture; RT graph must expose `$camera` explicitly |
| **Cat 3 — Still photo / offscreen** | Cat 8 ↔ Cat 3 | `OffscreenRenderer` reuses `RenderGraph` with its own RGBA8+D24 FBO (`OffscreenRenderer.kt:345-391, 479-541`) | Any RT/AA/depth change must be mirrored in the offscreen path; MSAA/TAA parity live vs photo |
| **Cat 5 — Face mesh / occluder** | Cat 5 → Cat 8 | `OccluderPass` geometry; `FaceMeshRenderer` dynamic VBO; UV topology | TAA must exclude non-rigid face/skinned/morph nodes; occluder must write depth but zero velocity |
| **Cat 6 — Package compiler / validator** | Cat 6 → Cat 8 | `Compiler` builds `PassGraph`; `PackageValidator` validates manifest and pass asset refs | Add `cameras`, `renderTargets`, `layers`; validate reads/writes, cycles, formats, RT budgets |
| **Cat 7 — Scene graph / materials** | Cat 7 → Cat 8 | Node `renderOrder`, material `blend/depthTest/depthWrite`; opaque/transparent classification | Layer assignment, per-node camera target, front-to-back opaque sort, alpha-test policy |
| **Cat 9 — Governor / tier** | Cat 9 → Cat 8 | `TierPolicy` disables passes and scales them; governor degrades texture/occluder quality | Add AA mode/samples, RT scale, RT budget to `EffectiveTierConfig` and degradation order |
| **Cat 1/4 — App/UI/lifecycle** | Cat 1 → Cat 8 | Path A/B selection; recording auto-switch; `XelvicGlSurfaceView` lifecycle | Surface-target lifecycle for Live/Capture/Overlay; context-loss recovery for MSAA/TAA history |
| **Cat 10 — Filter assets** | Cat 10 → Cat 8 | Material blend/depth; GLB props; 2D face image depth test/write | Packages may declare camera/layer/RT usage; asset validator must accept new fields |
| **Cat 11 — Build/config** | Cat 11 → Cat 8 | Manifest, Gradle, capability negotiation | Declare GLES 3.0; optional extension checks (`GL_MAX_SAMPLES`, depth texture) |
| **Cat 12 — Tests** | Cat 12 ↔ Cat 8 | Pass-order, RtPool, occlusion, beauty tests | New tests for RT graph, MSAA resolve, depth texture, Live/Capture, TAA rejection |

### 6.2 Dependency ordering

```
Cat 6 schema/validator ──► Cat 8 R1 (RT graph) ──► Cat 8 R2 (Live/Capture/Overlay)
        ▲                         │                         │
        │                         ├──► Cat 8 R3 (MSAA) ────┤
        │                         ├──► Cat 8 R4 (Depth) ───┤
        │                         │                         ▼
        └── Cat 11 config ────────┴──► Cat 8 R5 (TAA) ──► Cat 8 R6 (OIT/formats)
                                                              ▲
Cat 3 still photo ────────────────────────────────────────────┤
Cat 9 governor ───────────────────────────────────────────────┤
Cat 5 face/occluder ──────────────────────────────────────────┘
```

**Hard dependency:** R1 must precede R2–R5. R5 must follow R3/R4 (TAA needs resolve/history and velocity). R6 must follow R2 (OIT/format work touches the split targets).

---

## 7. Prioritised phased implementation roadmap

### 7.1 Summary

| Phase | Priority | Effort | Depends on | Primary outcome |
|---|---|---|---|---|
| **R0** | P0 | S (3–5 d) | — | Contract lock, baseline metrics/goldens |
| **R1** | P0 | L (2–3 wk) | R0 | Camera/Layer/RT graph + valid depth targets |
| **R2** | P0 | M (1.5–2 wk) | R1 | Live / Capture / Overlay separation |
| **R3** | P1 | M (1.5–2 wk) | R1 | MSAA with resolve, 3D-only, tiered |
| **R4** | P1 | L (2–3 wk) | R1 | Depth texture/modes, D24S8, Early-Z hygiene |
| **R5** | P2 | L (3–4 wk) | R3, R4 | Velocity + rigid-only TAA |
| **R6** | P2 | M (2 wk) | R2–R5 | OIT, FP16/ASTC/sRGB, telemetry, GLES guard |

Total: roughly **13–18 engineer-weeks** for one engineer; R2/R3/R4 can run in parallel after R1 with two engineers (≈8–10 calendar weeks).

**Ordering rationale.**
1. **R1 before everything.** MSAA/TAA/Live-Capture all assume explicit targets. Building them on the implicit `sceneFbo` guarantees rework.
2. **R2 before R3.** MSAA resolve and Live/Capture interact: capture must receive the resolved single-sample colour, not the multisample buffer.
3. **R3 before R5.** TAA needs resolved colour plus velocity; MSAA gives the fallback and the baseline quality target.
4. **R4 before R5.** Velocity/depth rejection needs a sampleable depth target and stable depth state.
5. **R6 last.** OIT and format work are quality/polish and should not destabilise the target graph.

---

### R0 — Contract lock, baseline and measurement harness

**Goal.** Freeze current behaviour and make every later phase provably non-regressive.

**Scope (no production behaviour change).**
- Document the baseline for Path A, Path B, video and still photo: pass order, target format, target size, depth format, clear values, draw counts, p50/p95 frame time per tier.
- Capture golden renders for a representative filter set: `furry_glasses_filter`, `heart_mood_filter`, `multi_prop`, `round_glasses`, `ref_face_paint`, `no_makeup_beauty` (or `light_lens`).
- Record GPU counters with RenderDoc/AGI: draw calls, overdraw, bandwidth, Early-Z state for an occluder scene and a 3D eyewear scene.
- Extend `DebugOverlay` telemetry plan (not implementation) to reserve RT/AA fields.

**Acceptance criteria.**
- **A0.1** `docs/category8_baseline.md` records the baseline table above for both paths and both capture paths.
- **A0.2** Golden PNGs are stored for the filter set × tiers A/B/C; re-rendering the unchanged engine produces ≤0.1% pixel difference.
- **A0.3** Existing unit/instrumented suite is green; `tools/check_hardcoding.py` passes; zero production source changes.

**Risks.** Golden brittleness across GPU vendors. Mitigate by storing perceptual metrics (SSIM/edge counts) alongside PNGs and pinning device models.

---

### R1 — Camera / Layer / Render-Target graph foundation

**Goal.** Make targets and cameras first-class, while preserving the current single-camera output bit-for-bit.

**Scope.**
1. **Schema (Cat 6/11):**
   - `renderTargets[]`: `id`, `scale` (or `useScreenResolution` + `resolutionScale`), `depthBuffer` (`auto|forceOn|forceOff`), `format` (`rgba8|r8|rgba16f`), `clearColor` (`none|background|color|texture`), `antialiasing` (`disabled|msaa|taa`, default disabled), `samples`.
   - `cameras[]`: `id`, `type` (`perspective|orthographic`), `layers[]`, `target`, `depthTarget`, `renderOrder`, `near`, `far`, `depthMode` (`regular|log`), `clearDepth`, `deviceProperty`.
   - `layers`: name/bit assignment. Default implicit camera/layer/RT preserves current behaviour.
2. **Compiler/Validator:** fail-closed on unknown fields, missing target refs, cycles, duplicate order, invalid scale/format. Add RT count/byte budgets and per-pass reads/writes validation.
3. **GL layer:**
   - Promote `$scene` to a pool-owned named target with a depth attachment.
   - Add depth-texture support to `RtPool` (`GL_DEPTH_COMPONENT24` texture attachment; `withDepth` becomes meaningful).
   - Make `RenderGraph` explicitly bind reads/writes per pass; eliminate the implicit caller-FBO contract.
   - Resolve `$camera` to the camera texture; make `$scene` reads sample the declared scene target, not the write target.
4. **Default-graph migration:** canonical 9-stage graph becomes one camera (perspective) → one RGBA8+D24 target, preserving order and output.

**Acceptance criteria.**
- **A1.1** Manifest with no `cameras`/`renderTargets` renders within 0.1% of the R0 golden. Path A/B, video and photo unchanged.
- **A1.2** A two-camera manifest (perspective 3D → RT1; orthographic 2D reads RT1 → RT2) executes in declared order and produces both layers; order is asserted via `lastPassOrder`/execution records.
- **A1.3** A custom pass declaring `reads:["$camera"]` samples the camera texture; a pass declaring `reads:["$scene"]`, `writes:"$rt:x"` samples scene content, not the uninitialised `x` target. New unit test uses distinguishable solid colours.
- **A1.4** `RtPool` depth-texture FBO is `GL_FRAMEBUFFER_COMPLETE`; a test shader samples depth in `[0,1]` and returns non-constant values for a depth-sloped quad.
- **A1.5** No per-frame allocations: `allocationCount` is stable after warm-up across 120 frames; named/temp reuse counters increase.
- **A1.6** Validator rejects > configured RT count, > byte budget, invalid format/scale, missing targets, and reads/writes cycles. Runtime reports the same usage.
- **A1.7** Full suite green; `check_hardcoding.py` green.

**Risks.** Highest regression risk in the programme. Mitigate with the implicit-default path, R0 goldens, and a per-pass execution-record diff harness.

---

### R2 — Live / Capture / Overlay target separation

**Goal.** Match the Scene asset contract: Live Target, Capture Target, Overlay Target.

**Scope.**
- `SceneTargets { live, capture, overlay }` in the compiled effect or session config.
- Live = preview target; Capture = recorder/photo target; Overlay = native-display-resolution target.
- Overlay nodes (`node.overlay@1`) render only to Overlay, never to Capture; Capture can omit UI/hints.
- `VideoRecorderPipeline` consumes Capture; `StillPipeline`/`OffscreenRenderer` uses Capture rules; display composites Live + Overlay.
- Lifecycle: release/recreate all three on context loss; no cross-target aliasing.

**Acceptance criteria.**
- **A2.1** A filter with an overlay node records an MP4 whose frame contains no overlay pixels; the live view contains them. Pixel test on a known-colour overlay.
- **A2.2** Capture resolution is independent of display resolution; a 1080p capture from a 720p preview renders at 1080p.
- **A2.3** Overlay renders at native display resolution (1:1 texel test on text/marker).
- **A2.4** Switching targets/lifecycle does not leak GL objects: `GlResourceOwner` tracked counts return to baseline after release.
- **A2.5** Frame pacing within 5% of R0 baseline on tier A.

**Risks.** MediaCodec/EGL surface config constraints; the recordable EGL config currently chosen in `XelvicGlSurfaceView.kt:339-447` must still match the encoder surface.

---

### R3 — MSAA

**Goal.** Add the documented Disabled/MSAA selector with 3D-only application and tiered cost.

**Scope.**
- Multisample colour+depth renderbuffers per AA-enabled RT; render into the multisample FBO; `glBlitFramebuffer` resolve to the single-sample colour texture before post/readback/record.
- Per-RT `samples` (2/4), `antialiasingQuality` (`low|medium|ultra`), `msaaStrategy` (`always|whenRequired`).
- Capability check `GL_MAX_SAMPLES`; fallback to disabled.
- Tier integration: `EffectiveTierConfig` gains `aaMode`/`samples`; governor demotes AA before visual tier.
- Gate to RTs that actually contain 3D nodes; 2D-only RTs report `Disabled`.

**Acceptance criteria.**
- **A3.1** 4× MSAA on a 3D RT resolves to a complete single-sample texture; `GL_MAX_SAMPLES < 2` falls back cleanly.
- **A3.2** Edge-staircase metric on a rotating glasses prop improves ≥30% at 4× vs disabled, with visual signoff.
- **A3.3** 2D-only filters (e.g. `ref_sticker_2d`) report `Disabled` and show no frame-time difference.
- **A3.4** Live, video and still photo use the same AA mode and resolve path; pixel parity within tolerance.
- **A3.5** p95 frame-time increase ≤2 ms on tier A; governor demotes 4×→2×→off under load.
- **A3.6** Alpha is preserved through resolve; no depth/colour artifacts on translucent overlays.

**Risks.** Resolve bandwidth on mobile; alpha/translucency edge cases; EGL window surface vs FBO MSAA distinction. Mitigate with FBO-based MSAA (not EGL samples), 3D-only gating, and per-tier fallback.

---

### R4 — Depth and occlusion completeness; Early-Z hygiene

**Goal.** Turn depth into a first-class render resource and recover Early-Z.

**Scope.**
- Depth texture path (`GL_DEPTH_COMPONENT24` texture) alongside renderbuffers; expose `$depth` to post/custom passes.
- Per-RT `depthBuffer` (`auto|forceOn|forceOff`); per-camera `clearDepth`; depth mode `regular|log`.
- `D24S8` option where stencil is required; keep D24 as default.
- Opaque front-to-back sort by camera-space z; alpha-test split (mask pass or coverage) to remove `discard` from the main opaque shader where feasible.
- Verify no `gl_FragDepth`; keep backface culling.
- Occluder path records a zero-velocity/depth-only semantic marker for R5 (no velocity buffer yet).

**Acceptance criteria.**
- **A4.1** `depthBuffer: forceOff` produces no depth writes and documented 2D ordering; `forceOn` restores depth-tested 3D.
- **A4.2** Depth texture is sampleable in a post pass; scene depth is monotonic and matches the occluder/prop ordering.
- **A4.3** Log depth produces finite, monotonic depth from 0.1 to 1000 units with no z-fighting on far props.
- **A4.4** Opaque front-to-back sort reduces overdraw ≥20% on `multi_prop` vs R0 (GPU counter).
- **A4.5** Opaque shaders contain no `discard`; no `gl_FragDepth`; Early-Z is reported enabled by the GPU profiler on the opaque pass.
- **A4.6** `FaceMeshOccluderParity` and `Phase3OcclusionCompleteness` remain green; occluder state restore is byte-identical to R0.

**Risks.** Log depth can break existing projection assumptions in `ProjectionParams`; Early-Z sorting can change visual order for coplanar props. Mitigate with opt-in flags and goldens.

---

### R5 — Velocity buffer + rigid-only TAA

**Goal.** Add temporal AA exactly where Snap documents it is safe: rigid transforms only.

**Scope.**
- RG16F velocity target; write screen-space motion vectors for rigid models and camera motion.
- Occluders write depth with **zero velocity** (the “Discard Velocity But Write Depth” equivalent).
- TAA: jittered projection, history RGBA16F, reprojection, neighbourhood clamp, disocclusion rejection, history reset on camera cut/filter switch/resize/context loss.
- Exclude non-rigid content: face mesh, skinned/morph targets, texture-animated sprites, and any node flagged non-rigid. If a node’s velocity cannot be represented, it must be excluded from TAA accumulation (masked).
- Tier: TAA → MSAA → off fallback; memory counted against RT budget.

**Acceptance criteria.**
- **A5.1** Velocity buffer contains correct screen-space motion for a translating rigid prop; static prop has ~zero velocity.
- **A5.2** TAA reduces polygon-edge aliasing ≥40% and specular shimmer on rigid props vs MSAA-only, with no visible ghosting on a static scene.
- **A5.3** Face mesh/skinned/morph nodes are excluded from TAA; a head-turn test shows no smearing/ghosting on the face.
- **A5.4** Occluder drag test: background face does not smear behind a moving occluder; occluder writes depth but zero velocity.
- **A5.5** History resets on camera cut, filter switch, resize and context loss (assert history generation).
- **A5.6** Fallback chain works; TAA memory stays within the RT budget on tier A/B.

**Risks.** Highest visual risk. Snap explicitly warns that non-rigid transforms smear; Xelvic’s core content (deforming face mesh) is non-rigid. TAA must be **opt-in per package/RT** and masked, not a global default.

---

### R6 — OIT, formats, telemetry and runtime hardening

**Goal.** Close the remaining documented gaps and make the system observable.

**Scope.**
- Four-layer OIT for transparent 3D props (opt-in per RT), preserving current sorting when off.
- FP16 (`RGBA16F`/`RG16F`) post buffers; ASTC texture loading; sRGB framebuffer/sampling path.
- RT/AA telemetry in `LatencyProbe`/`DebugOverlay`: RT count, bytes, samples, AA mode, TAA history age.
- Governor knobs: AA demotion, RT scale reduction, TAA disable before visual tier.
- Manifest: declare `android.hardware.opengles.aep` / `uses-feature android:glEsVersion="0x00030000"`; graceful unsupported-device path.
- Package validator: RT budget, pass graph cycles, format/scale checks (finish A1.6 surface).

**Acceptance criteria.**
- **A6.1** OIT resolves overlapping transparent props order-independently; OIT-off output matches R0 baseline.
- **A6.2** FP16 post passes show no banding vs RGBA8 and reduce bandwidth on the post chain.
- **A6.3** ASTC assets load and render identically to PNG at the same resolution; package/RAM reduction measured.
- **A6.4** sRGB path matches the reference within the agreed ΔE threshold (or the deviation is documented as intentional).
- **A6.5** HUD shows RT count/bytes/samples/AA/TAA age; governor demotes AA before visual tier.
- **A6.6** Manifest filters unsupported GLES 3.0 devices at install time; unsupported extension paths fall back.
- **A6.7** Full suite green; no filter-specific hardcoding.

**Risks.** OIT cost/bandwidth, sRGB regressions across existing assets, ASTC tooling. Mitigate with opt-in flags, goldens, and tier fallbacks.

---

## 8. Definition of done for Category 6 parity

Category 6 is considered parity-complete when all of the following hold:

1. **Camera graph:** packages can declare perspective/orthographic cameras with layers, per-camera targets, near/far, depth mode and clear semantics; two-camera RT chaining renders correctly.
2. **RT contract:** targets expose resolution scale, clear colour, depth buffer mode, AA mode and format; validator enforces count/byte/format budgets; all declared reads/writes resolve explicitly.
3. **Outputs:** Live, Capture and Overlay are distinct; overlays never enter capture; overlay renders at native resolution.
4. **AA:** Disabled/MSAA/TAA selectable per target; MSAA is 3D-gated and tiered; TAA is rigid-only, masked and reset-safe.
5. **Depth:** depth is sampleable; forceOn/forceOff and regular/log modes work; D24S8 available; occluder depth-only semantics unchanged.
6. **Performance:** Early-Z preserved on opaque geometry; overdraw and RT bandwidth measured and within budget; governor can demote AA/RT scale.
7. **Parity:** live, video and still photo share semantics and resolve paths; existing goldens and all tests remain green.
8. **Observability:** HUD exposes RT/AA state; GPU counters are part of the regression suite.

---

## 9. Non-goals and deliberate divergences

| Item | Decision | Rationale |
|---|---|---|
| Ray tracing | Out of scope | Optional Snap capability; no mobile GLES 3.0 path |
| TAA on deforming face | Explicitly excluded | Snap documents rigid-only TAA; face mesh would smear (`camera_render_Documents.txt:162-168`) |
| Vulkan | Not required | Current engine is GLES 3.0; parity is documented-capability, not API identity |
| Snap internal pass graph | Not claimed | Public docs describe the contract, not LensCore internals (`Xelvic SDK — Engineering Audit.txt:95`) |
| Overlay/soft-light exactness | Documented fixed-function approximation | `SpriteRenderer.kt:412-434`; bit-exact overlay needs destination sampling |
| 2D depth test/write | Keep per-material control | Snap recommends disabling for 2D (`Runtime_package_arc.txt:611-616`); Xelvic already allows it |

---

## 10. Decisions required before R1 starts

1. **Schema timing:** add `cameras`/`renderTargets`/`layers` to `xfilter/3` now (fail-closed), or introduce a `xfilter/4`? Adding to v3 is backward-compatible only if the validator treats absent fields as the implicit default; that should be stated explicitly.
2. **Capture semantics:** is hiding overlay/UI in recorded video a product requirement now? If yes, R2 moves ahead of R3.
3. **MSAA policy:** required sample count per tier (2×/4×), and whether "Only When Required" is a package or governor decision.
4. **TAA scope:** rigid props only (recommended), or also skinned/morph content with explicit opt-in and quality warnings?
5. **RT budget numbers:** max targets, max bytes, max texture dimension per tier. Snap's public guidance (textures ≤2048, ≤60k triangles for skinned meshes) and the existing `MAX_TEXTURE_DIMENSION` are the natural starting points (`Runtime_package_arc.txt:297-310`; `PackageValidator.kt:47`).
6. **Depth format:** keep D24 default and offer D24S8 as an opt-in, or switch the shared format to D24S8 immediately? The former is lower risk.

---

## Appendix A — Source index (Xelvic)

| Topic | File:lines |
|---|---|
| Canonical 9-stage pass list | `PassGraph.kt:309-391` |
| Pass enable/scale/param resolution | `PassGraph.kt:228-296` |
| Custom pass JSON compile | `PassGraph.kt:404-518` |
| Render execution loop | `RenderGraph.kt:325-898` |
| Camera-pixel passes | `RenderGraph.kt:530-682` |
| Depth clear | `RenderGraph.kt:683-687` |
| Occluder dispatch | `RenderGraph.kt:688-742` |
| Opaque pass (no sort) | `RenderGraph.kt:743-761` |
| Transparent sort | `RenderGraph.kt:762-797` |
| Post stage | `RenderGraph.kt:798-830` |
| Overlay stage | `RenderGraph.kt:831-853` |
| Final output no-op | `RenderGraph.kt:854-856` |
| Custom pass stage | `RenderGraph.kt:857-877` |
| Model material depth/blend/cull | `ModelRenderer.kt:336-370` |
| Alpha-mask discard | `MaterialRegistry.kt:99-101, 266` |
| Recolor discard | `RecolorPass.kt:121, 136, 159` |
| Recolor framebuffer copy | `RecolorPass.kt:990-995, 1095-1130` |
| Depth-only occluder state | `OccluderPass.kt:321-497` |
| Face-mesh occluder geometry | `OccluderPass.kt:430-469` |
| Shared depth format (D24) | `GlDepthFormat.kt:11-17` |
| RT pool formats | `RtPool.kt:23-41` |
| RT pool allocation/depth RBO | `RtPool.kt:212-344` |
| Scene FBO (RGBA8 + D24) | `CompositionSurface.kt:945-1014` |
| Path B clear + camera draw | `CompositionSurface.kt:1066-1127` |
| Path B present + record | `CompositionSurface.kt:1163-1235` |
| Path A transparent clear | `CompositionSurface.kt:639-645` |
| Composition mode selection | `CompositionSurface.kt:1382-1404` |
| EGL config (no MSAA) | `XelvicGlSurfaceView.kt:339-447` |
| Global depth/blend enable | `XelvicGlSurfaceView.kt:666-668` |
| Offscreen snapshot FBO | `XelvicGlSurfaceView.kt:920-1014` |
| Still photo FBO (RGBA8+D24) | `OffscreenRenderer.kt:345-391, 479-541` |
| Post ping-pong RGBA8 | `PostRenderer.kt:1356-1403` |
| Post depth/blend state | `PostRenderer.kt:1449-1453, 1558-1562` |
| Custom pass reads/writes | `PostRenderer.kt:1702-1737` |
| Custom pass copy fallback | `PostRenderer.kt:1834-1844` |
| Mask RT (R8, half-res) | `RegionMaskPass.kt:1509-1531` |
| Texture upload/mipmaps | `TextureCache.kt:556-583` |
| Sprite blend modes | `SpriteRenderer.kt:412-434` |
| Compiled effect fields | `CompiledEffect.kt:11-36` |
| Material depth fields | `CompiledEffect.kt:302-305` |
| Tier config | `TierPolicy.kt:14-23` |
| Governor degradation | `PerformanceGovernor.kt:849-945` |
| Validator caps | `PackageValidator.kt:41-47` |
| Validator pass checks | `PackageValidator.kt:521-538` |
| Manifest features | `AndroidManifest.xml:5-7` |

## Appendix B — Reference source index (Snap / Android)

| Topic | Source:lines |
|---|---|
| Camera types | `_work/ocr/camera_render_Documents.txt:24-40` |
| Camera settings | `_work/ocr/camera_render_Documents.txt:41-107` |
| Render Target settings | `_work/ocr/camera_render_Documents.txt:133-186` |
| MSAA/TAA semantics | `_work/ocr/camera_render_Documents.txt:155-168, 188-214` |
| Occluder velocity rule | `_work/ocr/camera_render_Documents.txt:210-214` |
| Live/Capture/Overlay | `_work/ocr/camera_render_Documents.txt:246-284` |
| Layers | `_work/ocr/camera_render_Documents.txt:286-351` |
| RT chaining | `_work/ocr/camera_render_Documents.txt:352-386` |
| RTT count/order | `_work/ocr/Runtime_package_arc.txt:355-381` |
| OIT cost | `_work/ocr/Runtime_package_arc.txt:237-240` |
| MSAA only 3D | `_work/ocr/Runtime_package_arc.txt:436-439` |
| 2D depth off | `_work/ocr/Runtime_package_arc.txt:611-616` |
| Early-Z rules | `_work/ocr/gpu_tips.txt:227-264` |
| Formats/ASTC/half-float | `_work/ocr/gpu_tips.txt:288-303` |
| Culling/overdraw | `_work/ocr/gpu_tips.txt:411-421, 436-449` |
| Face occluder purpose | `_work/ocr/head.txt:87-95` |
| Face image depth test/write | `_work/ocr/face_image.txt:100-122` |
| Face mesh UV0/UV1 | `_work/ocr/LensStudio_doc.txt:95-147` |

---

*End of audit. No source files were modified; the only artefact written is this report.*
