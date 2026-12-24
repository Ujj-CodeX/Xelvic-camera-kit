# Xelvic Category 10A/10B — Filter-Package & Advanced Authoring Capability Audit

- **Date:** 2026-12-24
- **Scope:** Category 10A (3D glTF + LOD + PBR + reactive-expression packages) and 10B (multi-prop, eyewear, beauty, recolor, face paint, 2D sticker packages) per `docs/categories/Xelvic_Codebase_Complete_File_Categorization_and_Pipeline_Map.pdf`, plus advanced authoring capabilities. Audit only — no source, test, build or device change.
- **Reference basis:** mapping PDF (Category 10A §75–112, 10B §113–133), `docs/research/Bhai, is baar maine Lens Studio doc.txt` (Lens Studio / Camera Kit pipeline reconstruction), `docs/research/Snap ki publicly available document.txt` (public LensCore architecture), Snap docs indexed in `docs/categories/Xelvic_Snap_Kit_PDF_Categorization_Single_Page (1).pdf` (`LensStudio_doc.pdf` = 3D Face Mesh, `face_image.pdf` = 2D Face Image, `face_expresiion.pdf`, `Augment_faces.pdf`, `Runtime-package-arc.pdf`, `gpu tips.pdf`, `Lens Profiler andTrace Analysis.pdf`). The PDFs are image-only (no extractable text); capability facts are taken from the text summaries and the source code.
- **Classification scale:** **1** Fully supported by the existing engine · **2** Achievable through package authoring only · **3** Partially supported — targeted engine extension required · **4** Unsupported — new architectural capability required.
- **Preserved contracts:** Phase 0 five decisions; Category 8 R0–R7 render contracts (formats, MSAA/TAA/OIT, 128 MB RT, per-camera post/overlay, log depth); D4/D5/D6/D7; `xfilter/3` strict schema and `budgets`; 15 Hz tracker floor / 30 Hz ceiling; Phase 6 P6.0 hygiene and P6.1 replay; Category 9 governor/telemetry contracts.

---

## 1. Shipped Category 10A/10B inventory (reconciled)

| Group | Packages | What they exercise | Status |
|---|---|---|---|
| **10A — 3D/LOD/PBR/reactive** | `furry_glasses_filter`, `heart_mood_filter`, `periwinkle_forehead`, `sunflower_forehead` | Multi-LOD GLB (`lods[]` → tier show/hide), PBR materials, face/ellipsoid occluders, expression signals (`jawOpen`, `mouthSmile*`), behaviors (`map`/`spring`/`trigger`/`clip`), bundled schema/source artefacts | Implemented; P6.0 warns on 22 orphan files |
| **10B — multi-prop/eyewear/beauty/2D** | `multi_prop`, `round_glasses`, `ref_face_paint`, `ref_sticker_2d`, `no_makeup_beauty`, `ref_beauty`, `light_lens` | 3D+2D hybrid anchors, single-mesh eyewear, 468-vertex face paint with mask, 2D sprite, procedural beauty/recolor/post | Implemented |
| **Additional shipped packages** | `approved_rectangular_eyewear`, `ref_realistic_eyewear`, `ref_face_image_parity`, `ref_astc_texture`, `botanical_blush*`, `rainbow_daydream`, `pink_plumeria_beauty_realistic`, `baby_face_playful`, `cartoon_puff_lite`, `cartoon_puff_smiley_v2`, `ref_*` | Eyewear, face-image controls, ASTC+fallback, hybrid beauty, cartoon warp | Implemented; `cartoon_puff_advanced_kit/` is an **unintegrated patch bundle** (no top-level `manifest.json`; README requires a patch not applied to this tree) |

**Duplicate-work reconciliation (Categories 1–9 already delivered):** head-binding anchors (Phase 2), 2D Face Image controls (Phase 1), occlusion completeness (Phase 3), face-mesh parts/external mesh (Phase 4), glTF morph/skinning (Phase 5), shared-effect multi-face (Phase 6), Category 8 render features (MSAA/TAA/OIT/depth/post/overlay/cameras), Category 9 budgets/capability/governor/telemetry/authoring hygiene/replay. None of the items below re-open those.

---

## 2. Capability classification

### 2.1 Hybrid 2D PNG + 3D GLB + beauty filters

**Verdict: 1 — Fully supported.**

| Evidence | Path / lines |
|---|---|
| Node types `sprite`/`model`/`faceMesh`/`overlay`/`eyeColor`/`recolor`/`post`/`occluder`/`group` in one scene | `app/src/main/java/com/example/engine/scene/CompiledEffect.kt:97-181`; `pkg/CapabilityRegistry.kt:15-60` |
| 2D sprite path (blend modes, stretch, flip, billboard, flipbook, particles) | `render/SpriteRenderer.kt:25-84,818,979`; `docs/phase1_face_image_parity.md` |
| 3D GLB path (PBR/lambert/unlit, TRS, morph, skin) | `render/ModelRenderer.kt:149-340`; `render/MaterialRegistry.kt:37-365,510-516` |
| Beauty chain: masks → recolor → post (`bilateral`, `skinSoften`, `softFocus`, warp, LUT, grade) | `render/RecolorPass.kt:25-45`; `render/PostRenderer.kt:82-101`; `pkg/FaceRegions.kt:20-76` |
| Shipped hybrids | `assets/filters/multi_prop/manifest.json` (hat GLB + monocle/mustache PNG); `heart_mood_filter/manifest.json` (3D crown LODs + 2D atlas); `botanical_blush_hybrid/manifest.json` (ASTC face mesh + GLB flower + beauty) |
| Same matrices on live and still paths | `render/SceneEvaluator.kt:98-166`; `photo/OffscreenRenderer.kt:738-775,936-985` |

**User-facing examples:** `multi_prop` (3D top hat + 2D monocle + mustache); `botanical_blush_hybrid` (3D dahlia + face paint + skin smoothing); `rainbow_daydream` (3D sunglasses + 5 heart sprites + beauty post).

**Remaining gaps:** none blocking; a 3D/2D beauty hybrid is authoring-only within the 64-node, 8-behavior-per-package semantics and existing budgets.

---

### 2.2 Skeletal animation, morph targets and expression-driven animation

**Verdict: 1 (within documented caps) / 3 for high-fidelity character rigs.**

| Sub-capability | Class | Evidence |
|---|---|---|
| glTF skeletal skinning (`JOINTS_0`/`WEIGHTS_0`, palette, CPU + GL) | **1** (cap 32 joints) | `render/GlbLoader.kt:37,369-376`; `render/GlbSkinning.kt:15-95`; `render/ModelRenderer.kt:320-340`; `pkg/CapabilityRegistry.kt:127-128` |
| Morph targets (position deltas, weights, signal binding) | **1** (cap 8 targets, 8 bindings) | `render/GlbLoader.kt:38,490-495`; `render/GlbMorph.kt:14-70`; `render/ModelRenderer.kt:297-318`; `scene/CompiledEffect.kt:269`; `pkg/PackageValidator.kt:561-600`; `pkg/Compiler.kt:716-752,901-916` |
| TRS animation clips (LINEAR/SLERP, loop/speed/holdLast/startOn) | **1** | `render/GlbLoader.kt:619-652`; `render/ModelRenderer.kt:197-230,737-833`; `scene/BehaviorRunner.kt:48-66,529-547` |
| Expression-driven signals (`face.blend.*`, 52 blendshapes, derived VM, functions) | **1** | `scene/SignalBus.kt:23-52`; `scene/SignalSourceRegistry.kt:20-49`; `scene/ExpressionVM.kt:46-159`; `scene/ExpressionFunctionRegistry.kt:8-39` |
| Expression→property mapping / morph binding | **1** | `scene/BehaviorRunner.kt:547-578`; `render/GlbMorph.kt:19-36` |
| >32 joints / >8 morph targets / CUBICSPLINE / morph normals-tangents | **3** | Caps at `render/GlbLoader.kt:37-38,375,494`; only `positionDeltas` in `GlbLoader.kt:41`; `GlbMorph.kt:44-70`; `ModelRenderer.kt:297-318` |
| Script/state-machine authoring beyond `clip/map/trigger/spring` | **3** | `scene/BehaviorRegistry.kt:9-14`; no script VM in `engine/` |

**User-facing examples:** animated 3D ears/mascot head with 6 morph targets driven by `face.blend.eyeBlink*`/`jawOpen`; 20-bone character rigged GLB playing `idle`/`wave` clips via `behavior.clip`; crown prop swaying via `behavior.map` on `face.pose.roll`.

**Remaining gaps:** joint/morph caps are hard (clipped with `jointBudgetExceeded`/`morphBudgetExceeded` telemetry, `GlbLoader.kt:83-84`); morph normals/tangents are parsed only for validation, not applied; only LINEAR/SLERP interpolation; no blending of multiple clips on one node; no expression→bone-joint binding (only node TRS clips and morph bindings).

---

### 2.3 Reactive animal ears, whiskers, blinking and facial expressions

**Verdict: 2 — Achievable through package authoring** for typical 2D/3D props; **3** for complex procedural/character behaviour.

| Sub-capability | Class | Evidence |
|---|---|---|
| Reactive 2D/3D ears/whiskers (sprites or morphs driven by blendshape/pose signals) | **2** | `scene/BehaviorRunner.kt:547-578` (map); `render/GlbMorph.kt:19-36`; `render/SpriteRenderer.kt:818-979`; `scene/SignalBus.kt:23-52` |
| Blink reaction (`eyeBlinkLeft/Right`) | **1** | `scene/SignalSourceRegistry.kt:23-49`; `render/FaceMeshRenderer.kt:267-281`; `render/MaterialRegistry.kt:439-448`; `render/RecolorPass.kt:32-33,401-402` |
| Facial expressions (52 blendshapes + derived signals) | **1** | `scene/SignalBus.kt:37-43`; `scene/SignalSourceRegistry.kt:20-49`; `docs/phase5_gltf_morph_skinning.md` |
| Triggered reactions (tap/faceAcquired/faceLost/threshold) | **1** | `scene/BehaviorRunner.kt:449-527`; `scene/BehaviorRunner.kt:85-108` |
| Procedural logic / random / physics / multi-state character | **3** | No random/noise signal source (`SignalSourceRegistry.kt:10-18`); no script component; `BehaviorRunner` has 4 primitives only (`BehaviorRegistry.kt:9-14`) |
| Skull/ear geometry or UV1 for a full character head mesh | **3** | `pkg/CapabilityRegistry.kt:22-25` (deliberately not advertised); Phase 4 record `docs/phase4_face_mesh_geometry.md` |

**User-facing examples:** cat ears attached to `forehead_left`/`forehead_right` with `behavior.map` from `face.blend.browInnerUp` and `behavior.spring`; whiskers as sprites mapped to `face.blend.mouthSmileLeft`; blinking eyelids via `eyeBlinkLeft`/`eyeBlinkRight` morph bindings on a GLB.

**Remaining gaps:** no random/time-varying noise signal (only `time.render`/`time.sinceAcquired`), no collision/physics beyond the 1-D spring, no procedural shader/script authoring, and a full head/animal mesh needs skull/ear geometry data not bundled.

---

### 2.4 Talking character filters, facial-region texture transfer and lip movement

**Verdict: 3 — Partially supported (lip movement from expression weights only); audio-driven lip-sync is 4 — Unsupported.**

| Sub-capability | Class | Evidence |
|---|---|---|
| Lip movement driven by `jawOpen`/mouth blendshapes (morph, skin, clip, map) | **2/3** | `scene/SignalSourceRegistry.kt:36-45`; `render/GlbMorph.kt:19-36`; `render/FaceMeshRenderer.kt:267-281`; `render/RecolorPass.kt:303-309` |
| Facial-region texture transfer: face paint / faceTexture on 468 mesh with masks + eye/lip/mouth-interior protection | **1** | `render/MaterialRegistry.kt:383-480`; `pkg/UvRegistry.kt:93,278-391`; `render/FaceMeshRenderer.kt:658-702,1098-1120`; `assets/filters/ref_face_paint/manifest.json` |
| Camera-pixel recolor on eyes/teeth/skin (`pixel.recolor@1`) | **1** | `render/RecolorPass.kt:25-45,69-174,897,988-993`; `render/RenderGraph.kt:1200,2736` |
| Camera-frame projection onto a 3D character face / face swap / arbitrary texture transfer | **4** | `uCameraTexture` is used only by recolor and faceTexture blend (`MaterialRegistry.kt:409-481`); `FaceMeshRenderer.kt:925,1040-1056`; no camera-to-mesh projection pass in `render/` |
| Audio/microphone-driven lip-sync (visemes, speech) | **4** | Audio exists only as recording muxing in `capture/VideoRecorderPipeline.kt:5-6,58-60,111-113,678`; `scene/SignalSourceRegistry.kt:10-18` has no audio signal; no speech/viseme model in `engine/` |

**User-facing examples:** a 3D talking pet whose jaw is a morph target bound to `face.blend.jawOpen` (works today); a lip-tint/teeth-whitening filter using `recolor` (works); a camera-image-projected "face swap" mask or a real-time voice-synced talking character (not supported).

**Remaining gaps:** no audio feature extraction or viseme pipeline, no camera-texture-to-mesh projection, no external script/state machine. A talking character from live speech needs a new perception/audio capability (workstream W3).

---

### 2.5 Dynamic accessories, spring motion and animation triggers

**Verdict: 1 — Fully supported** within the behavior model.

| Sub-capability | Class | Evidence |
|---|---|---|
| Spring motion (`rotationInertia`/`positionInertia`, stiffness, damping, gain, maxAngle, substep integration) | **1** | `scene/BehaviorRunner.kt:110-129,578-638`; `pkg/Compiler.kt:1221-1244`; tier-boundary rebase `BehaviorRunner.kt:207-247` |
| Triggers (events `faceAcquired`/`faceLost`/`tap`; signal thresholds with hysteresis/cooldown; actions `playClip`/`stopClip`/`setProperty`/`toggleVisible`/`emit`) | **1** | `scene/BehaviorRunner.kt:85-108,449-527` |
| Clips (`loop`, `speed`, `holdLast`, `startOn`) and maps (`inputRange`/`outputRange`/easing/clamp/smoothing) | **1** | `scene/BehaviorRunner.kt:48-83,529-578`; `pkg/Compiler.kt:972-1101` |
| Opt-in rigid-attachment damping for accessories (BUG-04) | **1** | `scene/RigidAttachment.kt:6-95`; `pkg/PackageValidator.kt:405-415` |
| Per-tier LOD show/hide and tier overrides (`textureMaxSize`, `minTier`) | **1** | `render/ModelRenderer.kt:580-585,727-735`; `governor/TierPolicy.kt:45-105`; `pkg/LegacyAdapters.kt:801-806,925-942` |
| Photo determinism (`photo.clips`, `photo.triggers`, `timeSec`, `seed`) | **1** | `scene/BehaviorRunner.kt:303-445`; `pkg/Compiler.kt:1356-1357` |

**User-facing examples:** swaying earrings/danglers (`behavior.spring` + `behavior.map`), a tap-to-play animation via `trigger` + `playClip`, a face-lost fade with reset via `lifecycle` + `trigger`.

**Remaining gaps:** springs are 1-D inertia from head roll/pose only; no collision or multi-axis physics; trigger `emit` has no external listener contract beyond `onCustomEvent` (`BehaviorRunner.kt:21`); no random/noise source.

---

### 2.6 Material quality, occlusion, tracking stability and asset compatibility

**Verdict: 1 for standard PBR/occlusion; 3 for advanced material features; 4 for extension-dependent GLB (Draco/KHR).**

| Sub-capability | Class | Evidence |
|---|---|---|
| PBR metallic-roughness (GGX, Smith-Schlick, Fresnel, split-sum IBL, normal/occlusion/emissive maps, emissive factor, double-sided, sheen) | **1** | `render/MaterialRegistry.kt:146-365,682-720`; `render/GlbLoader.kt:395-444` |
| Lambert/unlit/faceTexture/occluder/recolor materials | **1** | `render/MaterialRegistry.kt:37-145,383-516` |
| Occlusion: faceMesh, ellipsoid (3 LODs), box, noseBridge, custom glTF occluder | **1** | `render/OccluderPass.kt:24-28,133-153,377-540`; `render/RenderGraph.kt:1246,2091,2302` |
| Render quality: depth/Early-Z sort, log depth, MSAA, TAA (rigid), 4-layer OIT, per-camera post/overlay | **1** | `render/RenderGraph.kt:19-25,214-334`; Category 8 records `docs/category8_*.md` |
| Tracking stability: One-Euro, region rigidity gate (opt-in), rigid attachment damping, multi-face identity, dense flow | **1** | `signal/SignalPipeline.kt:29-60,201-459`; `signal/FaceRegionRigidity.kt`; `perception/FaceIdentityTracker.kt`; `flow/DenseFlowPipeline.kt` |
| Asset compatibility: glTF 2.0 core, ASTC + sibling PNG fallback, texture dimensions, mipmaps | **1** | `render/GlbLoader.kt:21-22,319-363`; `render/AstcSupport.kt:9-100`; `pkg/ImageDimensions.kt:1-120`; `render/TextureCache.kt:196-226,470-494,743-750` |
| KHR extensions / Draco / sparse / uint32 / uri images | **4 (rejected fail-closed)** | `pkg/GlbCensus.kt:22-34,102-110`; `pkg/PackageValidator.kt:2045-2055`; `render/GlbLoader.kt` has no `KHR_` handling |
| Advanced material features (clearcoat, transmission, anisotropy, vertex-colour PBR, tangent-space morph normals) | **3** | `GlbLoader.kt:395-444` parses only baseColor/metallicRoughness/normal/occlusion/emissive; morph positions only (`GlbLoader.kt:41`) |
| Joint/morph caps (32/8), texture dim 2048, triangle caps 100k/60k | **1/3** | `render/GlbLoader.kt:37-38`; `pkg/PackageValidator.kt:74,83-84` |

**User-facing examples:** plush glasses with PBR fabric sheen and normal map; sunglasses occluded behind the nose/head; face paint protected over eyes/lips/mouth interior; ASTC texture with automatic PNG fallback.

**Remaining gaps:** Draco and any `extensionsRequired` GLB are rejected by name (correct fail-closed, but a compatibility gap); no KHR material extensions; morph normal/tangent deltas not applied; `cartoon_puff_advanced_kit` is not integrated.

---

### 2.7 Live preview, photo, video and multi-face rendering parity

**Verdict: 1 for live/photo parity and video capture; 3 for multi-face in photo; 1 for multi-face in live (cap 2).**

| Sub-capability | Class | Evidence |
|---|---|---|
| Live preview: 9-stage pass graph, deterministic frame context, tier plan publication | **1** | `render/RenderGraph.kt:19-25,643-763`; `render/CompositionSurface.kt:134-155,464-604` |
| Photo: fresh still inference, photo policy, same plan snapshot, EGL offscreen + CPU fallback | **1** | `photo/StillPipeline.kt:174-178,283,353-385,433-492`; `photo/OffscreenRenderer.kt:738-775,936-985` |
| Video: GL scene FBO capture + AAC audio, frame dedupe, sensor timestamp alignment | **1** | `capture/VideoRecorderPipeline.kt:43-125,344-405,678`; `render/CompositionSurface.kt:1904-1918` |
| Multi-face live: shared-effect instancing for 2 faces (`renderFrameMulti`, per-face signals/scene) | **1** | `perception/MultiFaceSupport.kt:11-32`; `render/CompositionSurface.kt:147-155,632-660`; `render/RenderGraph.kt:643,1148-1151,1272-1300,1397`; `docs/phase6_multiface_decision.md` |
| Multi-face photo: fresh still inference reads only `landmarksList[0]` | **3** | `perception/MediaPipeFaceGeometryProvider.kt:2168-2220` (`landmarksList[0]`); `photo/StillPipeline.kt:283,353-385` |
| Multi-face video: captures the live scene FBO (inherits live multi-face when active) | **1** | `render/CompositionSurface.kt:1904-1918`; `capture/VideoRecorderPipeline.kt:678` |
| Audio-reactive effects | **4** | Audio only muxed in `VideoRecorderPipeline.kt`; no signal bus input |

**User-facing examples:** same 3D glasses in preview and saved photo; multi-face live with two people (shared effect, cap 2); a photo with two faces currently filters the first detected face only.

**Remaining gaps:** still pipeline has no multi-face list; multi-face is clamped to 2 (`MultiFaceSupport.kt:20`); no per-face effect selection (deliberate Phase 6 decision); no audio-reactive path.

---

### 2.8 Package budgets and low-end device compatibility

**Verdict: 1 — Fully supported (with declared-only/advisory items noted).**

| Sub-capability | Class | Evidence |
|---|---|---|
| `budgets` declaration: type/range/allow-list, `maxPackageBytes`, `maxTextureDim`, `maxTriangles`, `maxSkinnedTriangles`, `maxDrawCalls`, `maxTargets`, `maxRenderTargetBytes`, `maxFrameMsP95`, `maxActivationMs` | **1** | `scene/CompiledBudgets.kt:32-81`; `pkg/PackageBudgets.kt:98-158,238-378`; `pkg/PackageValidator.kt:328-337,681-705` |
| Engine caps: nodes 64, behaviors 64, signals 64, texture 2048, triangles 100k/60k, RT 128 MB, archive guard 50 MB | **1** | `pkg/PackageValidator.kt:61-91`; `render/RenderResources.kt:182-183` |
| WARN-first content rules and P6.0 hygiene (animation length, vertex format, duplicate/empty textures, orphan files, face-mask guidance, inverted LOD) | **1** | `pkg/PackageBudgets.kt:336-378,412-449,492-629`; `pkg/GlbCensus.kt:50-64,177-240`; `tools/validate_package.py`; `docs/category9_phase6_delivery_record.md` |
| Low-end adaptation: GPU class, tiers A/B/C, governor ladder, thermal/memory, tier texture caps, preloader frame budgeting | **1** | `governor/DeviceProfile.kt:6-108`; `governor/TierPolicy.kt:45-162`; `governor/PerformanceGovernor.kt`; `pkg/PackagePreloader.kt:261-263,420-443` |
| Declared-only/advisory items: `maxActivationMs`, `maxFrameMsP95` policy, `maxDrawCalls` estimate, no `maxResidentRamMb` key | **3** | `scene/CompiledBudgets.kt:40,50,58`; `pkg/PackageBudgets.kt:138-158`; plan §Phase 2 `docs/category9_phase2_implementation_plan.md` |

**User-facing examples:** a 3-LOD eyewear package declaring `maxPackageBytes`/`maxTriangles` that warns or fails at install; a weak-GPU device starting at Tier B with lower texture caps.

**Remaining gaps:** `maxActivationMs` is declared-only (no measurement gate); `maxDrawCalls` is advisory; `maxResidentRamMb` from the audit Phase 2 list is not in the `budgets` schema; device gates remain unrun (`docs/category9_final_verification.md`).

---

## 3. Consolidated gap register

| ID | Gap | Class | Affected area | Dependency |
|---|---|---|---|---|
| G1 | Morph targets capped at 8, position-only; no morph normals/tangents; no CUBICSPLINE | 3 | 2.2, 2.3, 2.4 | Shader or vertex-attribute path + budget caps |
| G2 | Skeletal joints capped at 32; no expression→joint binding; no clip blending | 3 | 2.2, 2.4 | Animation runtime extension |
| G3 | No audio input/viseme pipeline for lip-sync | 4 | 2.4 | New audio perception capability |
| G4 | No camera-texture-to-mesh projection / face swap transfer | 4 | 2.4 | New render pass + tracking |
| G5 | Multi-face photo path is single-face (`landmarksList[0]`) | 3 | 2.7 | StillPipeline/MediaPipe still batch + OffscreenRenderer multi-instance |
| G6 | No script component/random-noise source; 4 behavior primitives only | 3 | 2.3, 2.5 | Authoring/runtime sandbox decision |
| G7 | KHR extensions/Draco rejected; no KHR material extensions | 4 (deferred O6.1) | 2.6 | Dependency + budget line |
| G8 | `maxResidentRamMb` absent; `maxActivationMs` declared-only; `maxDrawCalls` advisory | 3 | 2.8 | Budget contract extension |
| G9 | `cartoon_puff_advanced_kit` patch not integrated; no top-level package | 3 | 1 | Apply/port `post.warp@2` patch |
| G10 | Device verification outstanding (Category 8 AA/OIT, Phase 5 gates, BUG-01–06/09) | — | all | Device sessions |

---

## 4. Prioritized implementation workstreams

### W1 — Multi-face photo parity (G5) — **P1**
- **Scope:** still inference returns all faces (up to `MAX_SUPPORTED_FACES`), `StillPipeline` builds per-face states, `OffscreenRenderer` renders additional instances with the existing per-face `SceneEvaluator` pattern from Phase 6.
- **Acceptance:** a two-face photo renders both faces with the same shared effect as live preview; single-face photos are byte-identical; CPU fallback parity; JVM tests with synthetic two-face snapshots.

### W2 — Character animation completeness (G1/G2) — **P1/P2**
- **Scope:** raise morph target/joint caps or add tiered caps; apply morph normals; add expression→joint binding; optional clip blending.
- **Acceptance:** a 16-target/48-joint GLB renders identically on GL and CPU fallback; caps remain budgeted and WARN-first; existing Phase 5 tests stay green.

### W3 — Audio-driven lip-sync (G3) — **P2 (new capability)**
- **Scope:** audio energy/viseme feature extraction as a signal source (no speech model bundled unless approved), mapped through existing `behavior.map`/morph bindings.
- **Acceptance:** synthetic audio fixture drives a jaw morph deterministically; no audio signal when mic is denied/disabled; opt-in and budgeted.

### W4 — Camera-texture projection for face/character transfer (G4) — **P3**
- **Scope:** opt-in pass projecting the camera texture through the tracked face mesh/character UVs with mask protection.
- **Acceptance:** opt-in feature flag; preview/photo parity; no regression to faceTexture/recolor; device visual gate.

### W5 — Authoring/runtime extensibility (G6) — **P3**
- **Scope:** additive signal sources (time-phase/random with fixed seed) and, if approved, a sandboxed script component.
- **Acceptance:** deterministic under `ReplayHarness`; no new node/behavior cap violations; existing behavior contracts unchanged.

### W6 — Budget contract closure (G8) — **P2**
- **Scope:** add `maxResidentRamMb` (additive), wire `maxActivationMs` to the Phase 0 LAT probe, keep `maxDrawCalls` advisory.
- **Acceptance:** manifest declaring each key validates/fails with named budget; shipped packages remain compatible; schema bump only if needed.

### W7 — Package integration & asset compatibility (G7/G9) — **P3**
- **Scope:** integrate/port the `cartoon_puff_advanced` warp patch as a normal package; keep Draco deferred behind its own budget line (Phase 6 O6.1).
- **Acceptance:** package validates, compiles and appears in the catalog without hardcoding; `post.warp@2` tests pass; no Draco regression.

---

## 5. Preserved architecture / non-goals

- No reopening of Phase 0 five decisions, Category 8 R0–R7 contracts, D4–D7, 15 Hz tracker floor/30 Hz ceiling, `xfilter/3` strict schema, or Category 9 governor/telemetry contracts.
- No new tracker, no GPU scheduler, no second render path; all workstreams are additive behind existing `QualityPlan`/feature negotiation and `xfilter/3` compatibility.
- Deferred by prior decisions: Draco, distance LOD, scene streaming, render/perf replay (Phase 6 O6.1–O6.4); S2-1 default analysis floor 320; P4.6b occlusion query; per-face effect selection.

## 6. Evidence index (key anchors)

`pkg/CapabilityRegistry.kt:15-175` · `pkg/PackageValidator.kt:61-91,328-337,405-415,561-600,681-705,2045-2055` · `pkg/PackageBudgets.kt:98-158,238-378,412-449,492-629` · `pkg/GlbCensus.kt:22-64,102-110,177-240` · `pkg/Compiler.kt:716-752,901-916,965-1244,1356-1357` · `scene/CompiledEffect.kt:97-181,269` · `scene/BehaviorRunner.kt:48-129,207-247,303-445,449-527,547-638` · `scene/SignalBus.kt:23-52` · `scene/SignalSourceRegistry.kt:10-49` · `scene/ExpressionVM.kt:46-159` · `scene/RigidAttachment.kt:6-95` · `render/GlbLoader.kt:21-84,319-444,490-495,619-652` · `render/GlbMorph.kt:14-70` · `render/GlbSkinning.kt:15-95` · `render/ModelRenderer.kt:149-340,580-585,727-833` · `render/MaterialRegistry.kt:37-516,682-720` · `render/FaceMeshRenderer.kt:267-281,658-702,910-1120` · `render/RecolorPass.kt:25-45,303-309,897-1030` · `render/OccluderPass.kt:24-28,133-153,377-540` · `render/RenderGraph.kt:19-25,643-763,1148-1300,2045-2091,2614-2772` · `render/CompositionSurface.kt:134-155,464-660,1904-1918` · `render/SpriteRenderer.kt:25-84,818,979` · `render/TextureCache.kt:196-226,470-494,743-750` · `perception/MultiFaceSupport.kt:11-32` · `perception/MediaPipeFaceGeometryProvider.kt:2168-2220` · `photo/StillPipeline.kt:174-178,283,353-385,433-492` · `photo/OffscreenRenderer.kt:738-775,936-985` · `capture/VideoRecorderPipeline.kt:43-125,344-405,678` · `governor/DeviceProfile.kt:6-108` · `governor/TierPolicy.kt:45-162` · `pkg/PackagePreloader.kt:261-263,420-443` · `docs/phase1_face_image_parity.md` · `docs/phase3_occlusion_completeness.md` · `docs/phase4_face_mesh_geometry.md` · `docs/phase5_gltf_morph_skinning.md` · `docs/phase6_multiface_decision.md` · `docs/category9_phase6_delivery_record.md` · `docs/category9_final_verification.md`.
