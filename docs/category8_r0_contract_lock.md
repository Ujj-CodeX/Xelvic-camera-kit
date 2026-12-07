# Category 8 R0 — Contract lock and render baseline

Execution record for **Phase R0** of the Snap Category 6 render-target audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1).

R0 is the gate for R1–R6. It **adds no rendering behaviour**: no production Kotlin file is changed,
no schema field is parsed, no target is re-bound. It does three things:

1. states the Camera / Layer / Render-Target / Pass resource contracts once;
2. captures the current compiled-render baseline in a machine-asserted file;
3. maps the exact R1 migration dependencies and compatibility rules.

The proof that nothing changed is the baseline resource
`app/src/test/resources/category8_r0_render_baseline.txt`, asserted by
`Category8R0ContractLockUnitTest`. The human-readable
[`category8_r0_render_baseline.md`](category8_r0_render_baseline.md) is rendered from it by
`tools/emit_category8_r0_baseline_md.py`.

> **Scope note.** The field tables in §2 are the **R1 target contract**, not implemented schema.
> The "Current R0 status" column records what the engine actually does today. R1 is where those
> fields become parseable. R0 deliberately leaves them unparsed so the audit stays audit-only.

---

## 1. Why a contract lock

The audit found that MSAA, TAA, Live/Capture/Overlay targets and a Camera/Layer graph all depend on
one missing abstraction: **an explicit render-target resource with declared reads and writes**. The
current renderer has a pass graph but no target graph; `RenderGraph` never binds an FBO, `$scene` is
whatever the caller bound, `$camera` is never resolved by custom passes, and named RTs are colour-only
(`RenderGraph.kt` has no `glBindFramebuffer`; `PostRenderer.kt:1702-1737`).

Without a written contract, R1 would introduce a second, competing notion of "camera" and "target"
inside a codebase that already has `CompositionMode`, `CameraSession`, `CameraInputSurface` and an
implicit `$scene`. R0 fixes the vocabulary before any of that code moves.

---

## 2. Resource contracts

### 2.1 Terms and ownership

| Term | Meaning | Owner |
|---|---|---|
| **Camera** | A projection + layer filter + output target. Renders a subset of scene nodes. | Compiled effect (R1), executed by `RenderGraph` |
| **Layer** | A named membership tag on a renderable node; cameras select layers. | Compiled effect / node |
| **Render Target (RT)** | A colour attachment (+ optional depth) that passes read from and write to. | `RtPool` (GL object), `GlResourceOwner` (lifecycle) |
| **Pass** | One ordered unit of work with declared `reads` / `writes`. | `PassGraph` |
| **Scene target** | The RT that represents the composed frame (`$scene`). | Composition surface / `RtPool` (R1) |
| **Camera texture** | The incoming OES/2D camera image (`$camera`). | `CameraInputSurface` / composition surface |
| **Output target** | The presentation/encoder/readback target (`$output`). | `CompositionSurface` / `VideoRecorderPipeline` / `OffscreenRenderer` |

Ownership rules:

- Only the GL thread creates, resizes or deletes RTs. `GlResourceOwner` tracks every handle and
  drains deletions on the GL thread (`GlResourceOwner.kt`).
- Named RTs persist for the lifetime of the compiled effect; temporary RTs are leased per frame and
  returned by `RtPool.endFrame()` (`RtPool.kt:93-205`).
- `$camera` is a **sample source only**. An `GL_TEXTURE_EXTERNAL_OES` texture cannot be an FBO
  attachment, so no contract may require binding it as one.
- `$output` is write-only. A pass may not read it in the same graph.

**Schema placement (R1 refinement, decision D13).** The resource tables live under one optional
top-level `renderGraph` object:

```json
"renderGraph": {
  "layers": ["default", "ui"],
  "renderTargets": [ ... ],
  "cameras": [ ... ],
  "scene": { "live": "$scene", "capture": "$scene", "overlay": "$scene" }
}
```

R0 originally proposed separate top-level `layers`/`renderTargets`/`cameras`. That collides with the
legacy top-level `layers` LOD metadata already used by `furry_glasses_filter` and
`heart_mood_filter` (`xelvic-filter-rnd`/`xfilter-face-3d/1`), so R1 groups the new contract under
`renderGraph`.

### 2.2 Camera contract

| Field | Type / allowed values | Default | Current R0 status |
|---|---|---|---|
| `id` | unique string | implicit `__implicit_camera` | No camera objects exist |
| `type` | `perspective` \| `orthographic` | `perspective` | Both executed as of R1.3 ([`category8_r1_3_orthographic.md`](category8_r1_3_orthographic.md)) |
| `orthographicSize` | float > 0 (ortho only) | `1.0` | Executed as of R1.3; vertical world extent |
| `layers` | set of layer names | `["default"]` | No layer filter; every visible node is rendered |
| `target` | RT id | `$scene` | One caller-owned scene FBO |
| `depthTarget` | RT id or null | null (use `target` depth) | No depth target |
| `renderOrder` | int, lower first | `0` | Fixed nine-stage order only |
| `near` / `far` | float, metres | from `FaceState.projectionParams` | Per-face, not per camera (`RenderGraph.kt:398-405`) |
| `depthMode` | `regular` \| `log` | `regular` | D24 regular only (`GlDepthFormat.kt:11-17`) |
| `clearColor` | `none` \| `background` \| `color` \| `texture` | `background` | Hardcoded transparent (Path A) or black (Path B) |
| `clearColorValue` | `[r,g,b,a]` | `[0,0,0,1]` | Not configurable |
| `clearColorTexture` | asset id | null | Not supported |
| `clearDepth` | bool | `true` for the first camera on a target | Depth cleared once per frame (`RenderGraph.kt:683-687`) |
| `deviceProperty` | `none` \| `physicalAspect` \| `physicalFov` \| `allPhysical` | `none` | Projection derived from `FaceState` |
| `maskTexture` | asset id or null | null | No camera mask |
| `mipmapLevel` | int | `0` | Not supported |
| `oitLayers` | set of layer names | empty | No OIT |
| `rayTracing` | bool | `false` | Out of scope |

Semantics:

- A camera renders only nodes whose `layer` is in `camera.layers`. A node has exactly one layer.
- Cameras sharing a target execute in ascending `renderOrder`; a target used as an input by a later
  camera must be rendered first (the R1 validator rejects cycles).
- `orthographic` cameras are the documented 2D/screen path; `perspective` cameras are the 3D path.
- `deviceProperty` may override aspect/FOV from the device, but only when the package opts in.

### 2.3 Layer contract

| Field | Type | Default | Current R0 status |
|---|---|---|---|
| `name` | unique string | `"default"` | Implicit; all nodes effectively on `default` |
| node `layer` | layer name | `"default"` | Parsed by R1.1; top-level `layer`/`layers` remain legacy adapter input |

Rules:

- Layer assignment is orthogonal to node type, anchor and material.
- A camera with an empty `layers` set renders nothing (fail closed). Absent `layers` means `["default"]`.
- Unknown layer names and unknown camera layer references fail validation in R1.
- UI/overlay content is not a layer by itself; Live/Capture/Overlay are **target roles** (§2.9).

### 2.4 Render Target contract

| Field | Type / allowed values | Default | Current R0 status |
|---|---|---|---|
| `id` | unique string | `$scene` for the implicit scene target | Named RTs exist only for custom passes/masks |
| `useScreenResolution` | bool | `true` | Scene target is surface-sized (`CompositionSurface.kt:1116-1120`) |
| `resolutionScale` | float `[0.125, 1.0]` | `1.0` | Only per-pass scale exists (`PassGraph.kt:241-248`) |
| `format` | `rgba8` \| `r8` \| `rgba16f` \| `rg16f` | `rgba8` | `RtPool` supports RGBA8/R8 only (`RtPool.kt:23-41`) |
| `depthBuffer` | `auto` \| `forceOn` \| `forceOff` | `auto` | Scene always D24; named RTs never depth |
| `depthTexture` | bool | `false` | Not supported; depth is a renderbuffer |
| `stencil` | bool | `false` | No stencil attachment (`GlDepthFormat.kt`) |
| `clearColor` | `none` \| `background` \| `color` \| `texture` | `background` | Hardcoded per path |
| `clearColorValue` | `[r,g,b,a]` | `[0,0,0,1]` | Not configurable |
| `clearColorTexture` | asset id | null | Not supported |
| `antialiasing` | `disabled` \| `msaa` \| `taa` | `disabled` | No AA implementation |
| `msaaSamples` | `2` \| `4` | `4` when MSAA | Not implemented |
| `antialiasingQuality` | `low` \| `medium` \| `ultra` | `medium` | Not implemented |
| `msaaStrategy` | `always` \| `whenRequired` | `whenRequired` | Not implemented |
| `generateMipmaps` | bool | `false` | Not implemented |
| `maskTexture` | asset id | null | Not implemented |

Rules:

- `resolutionScale` is clamped to `[0.125, 1.0]`, matching pass-scale clamping.
- `depthBuffer: auto` means "the target has depth if any camera writing to it renders depth-testing
  3D content; otherwise no depth". The implicit default scene target is `forceOn`.
- `depthTexture: true` allocates a sampleable depth attachment; it is required by R4 before any
  depth-reading pass can be accepted.
- `antialiasing` defaults to `disabled` so R1/R2 do not silently change output. MSAA/TAA are opt-in.
- A target with `format: r8` is mask/weight data, not colour; it cannot be a camera target.

### 2.5 Pass contract

| Field | Type | Default | Current R0 status |
|---|---|---|---|
| `id` | unique string | required | Implemented (`PassNode.id`) |
| `stageKind` | nine canonical stages + `CUSTOM_PASS` | required | Implemented (`PassStageKind`) |
| `templateId` | engine template string | `stageKind.name` | Implemented; `CUSTOM_PASS` is allow-listed |
| `reads` | list of target refs | empty | Parsed, but `$camera`/`$scene` custom resolution is incomplete |
| `writes` | exactly one target ref | `$scene` | Parsed; `$scene` binding is implicit |
| `scaleFactor` | float `[0.125, 1.0]` | `1.0` | Implemented and clamped |
| `blendMode` | string | `alpha` | Implemented |
| `params` | float map | empty | Implemented |
| `enabledByDefault` | bool | `true` | Implemented |
| `assetId` | asset id or null | null | Implemented (LUT/mask assets) |
| `layerMask` | layer filter on the pass itself | none | Not implemented; cameras filter nodes, passes do not |

Read/write rules (the R1 invariant set):

1. **One write.** A pass writes exactly one target.
2. **Resolve before use.** Every `reads` reference must be produced by an earlier pass or be a
   declared external input (`$camera`, cleared/background target).
3. **No feedback.** A pass may not read the target it writes. Ping-pong requires two targets.
4. **`$output` is write-only.** It cannot appear in `reads`.
5. **`$camera` is read-only and never an FBO attachment.**
6. **Custom passes are allow-listed.** No custom GLSL/script fields; the effect must be in
   `PostRenderer.SUPPORTED_EFFECTS` (`PostRenderer.kt:70-82`).
7. **Deterministic order.** Canonical graphs use the nine fixed stages; custom graphs must be
   topologically sortable with no cycles and no duplicate ids.
8. **Tier policy.** A tier may disable a pass, override its scale, or override its params. Precedence
   is compiled params → tier override → dynamic `PropertySlots` binding
   (`PassGraph.kt:256-296`).

### 2.6 Target-reference grammar and resolution

| Reference | Meaning | Read | Write | Current R0 resolution |
|---|---|---|---|---|
| `$camera` | Incoming camera image (OES/2D) | yes | no | Pass 1 only; custom passes ignore it |
| `$scene` | Composed scene colour | yes | yes | Caller-bound FBO; no explicit bind |
| `$rt:<name>` | Named colour target | yes | yes | `RtPool` named target, RGBA8/R8, no depth |
| `$mask:<id>` | Half-res R8 region mask | yes | yes | `RtPool` named R8 target |
| `$output` | Presentation/encoder/readback | no | yes | Surface-owned; `FINAL_OUTPUT` is a no-op |
| unprefixed `name` | Legacy alias for `$rt:name` | yes | yes | Implemented in `RenderTargetRef.parse` |

The exact parser contract is pinned by `Category8R0ContractLockUnitTest.renderTargetReferenceGrammar_isExactAndStable`:
`$camera`, `$scene`, `$output`, `$mask:<id>` (empty id → `default`), `$rt:<name>` (empty id → `temp`),
unprefixed names and `$<other>` all normalize deterministically (`PassGraph.kt:39-58`).

### 2.7 Depth contract

- Default depth is a **D24 renderbuffer**, not a texture: `GlDepthFormat.INTERNAL_FORMAT =
  GL_DEPTH_COMPONENT24`, `BYTES_PER_PIXEL = 4` (`GlDepthFormat.kt:11-17`).
- Depth is cleared once per frame before the occluder stage (`RenderGraph.kt:683-687`).
- Occluders write depth with colour writes disabled and restore state exactly
  (`OccluderPass.kt:321-497`).
- R1 adds an explicit `depthBuffer` mode and a depth attachment owned by the target.
- R4 adds `depthTexture` and `D24S8`; until then, a pass declaring a depth read must fail validation.
- TAA's "Discard Velocity But Write Depth" is a **R5** requirement; R0 records that the depth half
  already exists and the velocity half does not.

### 2.8 Anti-aliasing contract

- Default `antialiasing: disabled`. R0/R1/R2 must not change output by implication.
- MSAA is per-target, 3D-only, and may be disabled per tier. It resolves to the target's
  single-sample colour before post, recording or readback.
- TAA is per-target and **rigid-only**. Nodes whose vertices move non-rigidly (face mesh, skinned or
  morph-target models, texture animation) must be excluded from history accumulation.
- Occluders write depth with zero velocity once velocity exists (R5).
- Unsupported AA falls back deterministically: TAA → MSAA → disabled, recorded on the target.

### 2.9 Scene output roles (Live / Capture / Overlay)

These are **scene-level target roles**, not camera fields:

| Role | Purpose | Current R0 status |
|---|---|---|
| Live | What the user sees during preview/recording | Same `sceneFbo` as everything else |
| Capture | What the recorded snap/still receives; may omit UI/hints | Same `sceneFbo`; overlays are recorded |
| Overlay | Native-display-resolution display-only layer; never captured | Overlay nodes render into the scene target |

R2 introduces the split. R0 only records that `Overlay` is not a layer and not a camera.

### 2.10 Invariants

| # | Invariant | Enforced by |
|---|---|---|
| I1 | Absent `renderGraph` reproduces the R0 implicit contract exactly | R1 baseline test |
| I2 | A pass writes exactly one target | R1 validator |
| I3 | Reads resolve before writes; no read/write aliasing | R1 validator |
| I4 | `$camera` is a sample source, never an FBO attachment | R1 renderer |
| I5 | `$output` is write-only and exactly one final write | R1 validator |
| I6 | Depth is not a colour reference; depth reads require `depthTexture: true` (R4) | R1/R4 validator |
| I7 | Target and pass scale are clamped to `[0.125, 1.0]` | `RtPool` / `PassGraph` |
| I8 | Named targets persist per effect; temp targets recycle per frame; no per-frame allocation after warmup | `RtPool` + baseline test |
| I9 | Every pass sets the depth/blend/cull/colour-mask state it depends on | R1/R4 renderer |
| I10 | Custom passes are allow-listed templates; no custom GLSL | `PostRenderer` |
| I11 | Unknown fields, refs, formats, cycles and over-budget graphs fail closed | R1 validator |
| I12 | Context loss recreates all targets and re-tracks handles; no stale handles | `GlResourceOwner` |
| I13 | Live/Capture/Overlay are target roles, not layers/cameras | R2 |
| I14 | Unsupported AA/depth/format falls back deterministically and is recorded | R3/R4 |

I9 is **not** yet true in production: state is set by most passes but the graph does not enforce it.
R0 records it as a target invariant rather than pretending it already holds.

---

## 3. Current baseline mapping (what R1 must preserve)

| Resource | Current implementation | Source |
|---|---|---|
| Camera | One implicit perspective camera, projection from `FaceState`, no camera object | `RenderGraph.kt:386-405` |
| Layer | One implicit `default`; no filter | `RenderGraph.kt:425-460` |
| Scene target | `$scene` = caller-bound FBO. Path B: RGBA8 + D24 renderbuffer, surface size. Path A: default FBO 0 | `CompositionSurface.kt:945-1014, 1066-1127` |
| Camera texture | `$camera` = OES/2D camera texture; Pass 1 draws it | `CompositionSurface.kt:1066-1127` |
| Named RTs | RGBA8/R8, full/half/quarter scale, no depth in production | `RtPool.kt:23-41, 93-178` |
| Masks | R8 half-res named targets | `RegionMaskPass.kt:1509-1531` |
| Pass order | Canonical nine stages, one node per stage class | `PassGraph.kt:309-391`, `RenderGraph.kt:462-894` |
| `CAMERA_FRAME` | Records the stage; the composition surface actually draws the camera **before** `RenderGraph.render` | `CompositionSurface.kt:1066-1127`; `RenderGraph.kt:530-533` |
| `FINAL_OUTPUT` | Bookkeeping only; presentation happens in the composition surface/offscreen path | `RenderGraph.kt:854-856`; `CompositionSurface.kt:1163-1199` |
| Clear | Path A transparent `(0,0,0,0)`; Path B black `(0,0,0,1)`; depth cleared before occluders | `CompositionSurface.kt:639-645, 1122-1124`; `RenderGraph.kt:683-687` |
| Depth | D24 renderbuffer, no stencil, not sampleable | `GlDepthFormat.kt:11-17`; `RtPool.kt:283-295` |
| AA | Disabled (no MSAA/TAA code) | Repository-wide search |
| Post chain | RGBA8 ping-pong, no depth; custom passes read named RTs/masks | `PostRenderer.kt:1356-1403, 1640-1785` |
| OIT | None; transparent sort by `renderOrder` then z | `RenderGraph.kt:762-779` |
| Live/video/photo | Live and video share `sceneFbo`; still uses its own RGBA8+D24 FBO | `CompositionSurface.kt:1217-1235`; `OffscreenRenderer.kt:345-391` |

These are the values the R1 compatibility gate must preserve when no new fields are present.

---

## 4. Machine-asserted baseline

### 4.1 Files

| File | Role |
|---|---|
| `app/src/test/resources/category8_r0_render_baseline.txt` | Source of truth, written on first run and asserted thereafter |
| `docs/category8_r0_render_baseline.md` | Human-readable rendering of the `.txt` |
| `Category8R0ContractLockUnitTest` | Generates and asserts the `.txt`; also pins the fixed contracts in §2 |
| `tools/emit_category8_r0_baseline_md.py` | Re-renders the `.md` from the `.txt` |

### 4.2 What is recorded

- **Contract section:** canonical pass ids, stages, templates, reads, writes, scales and blends;
  `RtPool` formats/scales; `GlDepthFormat`; the post-effect allow-list.
- **Per reference package (11):** package id/schema/node count/graph kind/pass count;
  every pass's id, stage, template, reads, writes, scale, blend and enabled flag; every node's
  stage classification and material template/blend/depth-test/depth-write/cull/double-sided state.
- **Runtime witness (separate test):** one node per render stage renders in the canonical order with
  the expected per-stage counts and `lastRenderedNodeIds`.

Not recorded in the `.txt` because it is not runtime-introspectable on the JVM: the scene FBO's
`RGBA8` colour literal, the Path A/B clear values, and "depth is a renderbuffer". Those are stated in
§3 with source citations and are device-golden gates, not unit assertions.

### 4.3 Regeneration workflow

```sh
rm app/src/test/resources/category8_r0_render_baseline.txt
"$GD/gradle.bat" :app:testDebugUnitTest \
    --tests "com.example.Category8R0ContractLockUnitTest" --offline
python tools/emit_category8_r0_baseline_md.py
```

Until the `.txt` is deleted, any compiled-render drift fails the suite. Deleting it is an explicit
acceptance of a contract change — exactly the Phase 0 workflow.

### 4.4 Device golden gate (not unit-testable)

R0 also defines the device capture that R1–R6 must compare against:

- Path A and Path B, live preview and recorded MP4, still photo.
- Tiers A/B/C.
- Filters: `furry_glasses_filter`, `heart_mood_filter`, `multi_prop`, `round_glasses`,
  `ref_face_paint`, `no_makeup_beauty` (or `light_lens`).
- Record: pass order, target formats/sizes, draw calls, p50/p95 frame time, overdraw and Early-Z
  state (RenderDoc/AGI).

The capture procedure and storage location are an R1 release task; R0 locks the filter/tier matrix.

---

## 5. R1 migration dependency map

### 5.1 File-level change surface

| Order | File / type | Required R1 change | Why / risk |
|---:|---|---|---|
| 1 | `scene/CompiledEffect.kt`, `render/RenderResources.kt` | Add the compiled `renderGraph` model (`layers`, `renderTargets`, `cameras`, `scene`) with defaults that reproduce §3 | No behaviour change until the renderer consumes them |
| 2 | `pkg/Compiler.kt`, `pkg/RenderResourcesCompiler.kt`, `pkg/LegacyAdapters.kt` | Parse the optional `renderGraph` block; default to one implicit camera/layer/target | Legacy `layer`/`layers` fields remain adapter input |
| 3 | `pkg/PackageValidator.kt`, `pkg/CapabilityRegistry.kt` | Fail-closed validation: unknown refs/fields/formats/scales, cycles, RT count/byte budgets; advertise only implemented capabilities | New schema must not loosen the existing strict-field gate (`PackageValidator.kt:49-55`) |
| 4 | `render/RtPool.kt` | Depth-texture option, format enum extension, budget accounting, scene-target ownership | `withDepth` exists but no call site uses it; depth is an RBO only |
| 5 | `render/PassGraph.kt` | Keep canonical ids/templates; add default camera/target binding metadata; define `CAMERA_FRAME`/`FINAL_OUTPUT` ownership | `CAMERA_FRAME` is a no-op today; moving it changes clear/order semantics |
| 6 | `render/RenderGraph.kt` | Bind `$scene` explicitly; resolve `$camera`; honour layers and per-camera targets; one write per pass; pass-level state ownership | Highest-risk file: it currently assumes the caller bound the FBO |
| 7 | `render/PostRenderer.kt` | Resolve `$camera`/`$scene` from `reads`; bind declared write targets; remove the implicit copy-from-write-target fallback | Fixes the F6 defect; ping-pong format/depth must stay identical by default |
| 8 | `render/CompositionSurface.kt` | Scene FBO becomes a pool-owned target; keep Path A/B output identical; prepare Live/Capture/Overlay roles | Path A renders to FBO 0, Path B to `sceneFbo`; both must remain byte-compatible |
| 9 | `render/XelvicGlSurfaceView.kt` | Default-FBO presentation, offscreen snapshot target, context-loss recreation for pool targets | Snapshot path currently creates its own RGBA8+D24 FBO |
| 10 | `photo/OffscreenRenderer.kt`, `photo/StillPipeline.kt` | Mirror the target graph and depth semantics; same default RGBA8+D24 | Still photo must not diverge from live |
| 11 | `render/ModelRenderer.kt`, `FaceMeshRenderer.kt`, `SpriteRenderer.kt` | Layer assignment is scene-level (no per-renderer change); make depth/blend state explicit per pass | I9 (state ownership) is currently partial |
| 12 | `governor/TierPolicy.kt`, `PerformanceGovernor.kt` | Only pass disable/scale is needed in R1; AA/RT knobs are R3–R6 | Do not add AA fields before they are implemented |
| 13 | `app/src/test/...` | Add R1 graph/ref/depth tests; regenerate the R0 baseline only when intended | Baseline drift is the regression alarm |

### 5.2 R1 implementation order

1. **Compiled data model with defaults** — no renderer changes; all R0 tests still pass.
2. **Schema + validator** — optional blocks; absent → implicit defaults; unknown fields still fail.
3. **RtPool depth/scene ownership** — default scene target RGBA8+D24, output unchanged.
4. **Explicit read/write resolution** — fix `$camera` and `$scene`, keep canonical pass ids.
5. **Two-camera graph** — perspective 3D → RT1, orthographic 2D reads RT1 → RT2.
6. **Regenerate the baseline** only after an intended output change; otherwise it must stay identical.

### 5.3 Compatibility rules R1 must honour

- Absent `renderGraph` → the §3 implicit contract, output-identical.
- Existing pass ids, stage kinds, templates and canonical order do not change.
- Path A, Path B, video and still photo remain semantically identical.
- `$camera` is never bound as an FBO attachment.
- Default depth stays D24 renderbuffer; `depthTexture` is opt-in.
- Default AA stays `disabled`.
- No new mandatory manifest fields.
- No filter-specific hardcoding (`tools/check_hardcoding.py` remains green).

### 5.4 Cross-category touchpoints

| Category | R1 dependency |
|---|---|
| Cat 2 camera input | `$camera` ownership and OES texture lifetime |
| Cat 3 still photo | Same target graph and depth defaults in `OffscreenRenderer` |
| Cat 5 face mesh/occluder | Occluder depth semantics must survive target rebinding |
| Cat 6 package schema | Optional blocks + fail-closed validation + budgets |
| Cat 7 scene graph | Node `layer` and material depth/blend routing |
| Cat 9 governor | Only existing pass disable/scale; AA knobs deferred |
| Cat 11 config | GLES 3.0 manifest guard is R6, not R1 |

---

## 6. Decisions recorded by R0

| # | Decision | Rationale |
|---|---|---|
| D1 | The implicit default camera/layer/target must reproduce §3 exactly | R1 is a refactor first, a feature second |
| D2 | `$camera` is a sample source, never an FBO attachment | OES external textures cannot be attachments |
| D3 | `$scene` becomes an explicit pool-owned RGBA8+D24 target in R1 | Removes the implicit caller-FBO contract |
| D4 | AA defaults to `disabled`; MSAA/TAA are opt-in per target | No silent output change |
| D5 | Depth defaults to a D24 renderbuffer; depth texture and D24S8 are opt-in | Low-risk migration |
| D6 | One write per pass; no read/write aliasing or cycles | Makes the RT graph composable |
| D7 | Every pass owns its GL state (depth/blend/cull/colour mask) in R1/R4 | Current state scatter is a latent bug source |
| D8 | Custom passes remain allow-listed; no custom GLSL | Preserves the security/validation model |
| D9 | Live/Capture/Overlay are scene-level target roles, not cameras/layers | Matches Snap's Scene asset model |
| D10 | Node layer defaults to `default`; absent camera layers means `["default"]` | Backward-compatible |
| D11 | RT and pass scale clamp to `[0.125, 1.0]` | Matches existing `PassGraph`/`RtPool` behaviour |
| D12 | R0 adds no schema fields; the contract is documentation until R1 | Audit-only phase |
| D13 | R1 hosts the resource tables under a single top-level `renderGraph` object, not top-level `layers`/`renderTargets`/`cameras` | Top-level `layers` already carries legacy LOD metadata in `xelvic-filter-rnd`/`xfilter-face-3d/1` manifests (`furry_glasses_filter`, `heart_mood_filter`); a single block avoids the collision and keeps strict-field validation |

---

## 7. Test evidence

Focused run of `com.example.Category8R0ContractLockUnitTest`:

| Metric | Value |
|---|---|
| Test methods in the class | 9 |
| Baseline packages | 11 |
| Behaviour changes | 0 (test + docs only) |
| Baseline bootstrap | `app/src/test/resources/category8_r0_render_baseline.txt` (written by the first run) |

First focused run: **9 tests, 2 failed, 7 passed**. Both failures were errors in the new test's
expectations, not in production code:

- `rtPoolFormatScaleAndDepthContract_isExactAndStable` asserted `1920 × 0.25 = 240`; the correct
  value is **480**. Corrected.
- `postEffectRegistryContract_isExactAndStable` assumed `normalizeEffectName("post.colorGrade@1")`
  strips the `post.` prefix. It strips only the `@1` suffix, returning **`post.colorGrade`**.
  Corrected the assertion and documented the behaviour.

Second focused run: **9 tests, 1 failed, 8 passed**. The remaining failure was again a test
assumption: `rtPoolFormatScaleAndDepthContract_isExactAndStable` required a non-zero depth
renderbuffer handle, but Robolectric can return `0` from `glGenRenderbuffers` while the target still
correctly records `withDepth = true` and accounts for the D24 plane. The test now asserts the
`withDepth` flag and the byte delta against a colour-only control target; the live GL handle is
deliberately device-level state and is not asserted on the JVM. Corrected.

The baseline `.txt` was bootstrapped successfully by the first run and is unchanged by these
test-only corrections. The corrected class passes **9/9** (`BUILD SUCCESSFUL`).

| Run | Result |
|---|---|
| Focused Category 8 R0 (first run) | 9 tests, 2 failed (test-expectation bugs), 7 passed; baseline bootstrapped |
| Focused Category 8 R0 (second run) | 9 tests, 1 failed (JVM GL-handle assumption), 8 passed |
| Focused Category 8 R0 (after fixes) | **9/9 passed — BUILD SUCCESSFUL** |
| Full JVM suite | Not yet run in this R0 record |

During the first combined R0+R1 run, this class failed only because the committed baseline `.txt`
had CRLF line endings while the generated string used LF. The comparison now normalizes both sides
to LF; the baseline content is unchanged.

---

## 8. What R0 deliberately did not do

- No Camera, Layer or RenderTarget schema field is parsed.
- No production Kotlin file is changed.
- No FBO is rebound, no depth texture is created, no AA path is added.
- No Live/Capture/Overlay split (R2).
- No MSAA (R3), depth-texture feature work (R4), TAA/velocity (R5) or OIT/formats (R6).
- No device golden capture was performed; §4.4 defines the matrix but the capture is an R1 release task.
