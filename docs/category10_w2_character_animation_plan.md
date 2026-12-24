# Xelvic Category 10 — W2 (G1/G2) Implementation Plan
## Character Animation Completeness: Morph Capacity, Joint Limits, Expression→Joint Binding, Morph Normals, Clip Blending

- **Date:** 2026-12-24
- **Authoritative scope:** `docs/category10_filter_asset_audit.md` §4 **W2** and gaps **G1/G2**; reconciled against Phase 5 (`docs/phase5_gltf_morph_skinning.md`), Phase 6 shared-effect multi-face (`docs/phase6_multiface_decision.md`), Category 8 render contracts, Category 9 budgets/governor and `xfilter/3`.
- **Status:** **Planning only.** No source, test, build or device change was made. No behaviour below is implemented or claimed.
- **Preserved contracts:** existing GLB parser/format behaviour and caps for current packages; CPU fallback path (still draws the static mesh unless explicitly extended in W2.3); Phase 5 morph/skinning semantics (`morphWeights` numeric targets, `MAX_MORPH_BINDINGS = 8`, LINEAR/SLERP clips, `behavior.clip`); `xfilter/3` strict schema (new node fields additive/optional); Category 8 PBR/Lambert/unlit shader contracts and OIT/log-depth variants; Phase 6 per-face runtime isolation; Category 9 `budgets` and `DeviceProfile`; 2-face cap.

---

## 0. Reconciliation: what exists and what is missing

| Capability | Current state (evidence) | Gap |
|---|---|---|
| **Morph targets** | `GlbLoader.MAX_MORPH_TARGETS = 8` (`render/GlbLoader.kt:37-38`); position-only `MorphTarget(positionDeltas)` (`:41`); parsed from `primitive.targets` clipped to cap, `mesh.weights`, `extras.targetNames` (`:455-537`); `morphBudgetExceeded` telemetry (`:84, 494`). `ModelRenderer` resolves weights per node (`GlbMorph.computeWeights`, `GlbMorph.kt:19-36`) and applies position deltas on upload into a separate `morphPositionVbo` (`ModelRenderer.kt:297-318`). Manifest binding `morphWeights` ≤8, numeric target `0..7`, signal slot (`scene/CompiledEffect.kt:171, 269`; `pkg/Compiler.kt:716-752, 901-916`; `pkg/PackageValidator.kt:561-600`). `morphTargetNames` parsed but unused. | Hard cap 8 targets/8 bindings; no normal/tangent deltas; no morph-weight animation channel; no name-based binding; `morphTargets` not budgeted beyond loader clip flag. |
| **Skeletal joints** | `GlbLoader.MAX_JOINTS = 32` (`GlbLoader.kt:37`); `skins` + inverse bind matrices clipped to 32 (`:367-390`); `JOINTS_0`/`WEIGHTS_0` parsed (`:509-516`). `GlbSkinning.computePalette` (`render/GlbSkinning.kt:15-35`) → `uJoints[32]` uniform array in PBR and Lambert vertex shaders only (`render/MaterialRegistry.kt:54, 156`); `ModelRenderer.kt:320-340` uploads palette; unlit skinned meshes are not skinned (Phase 5 doc §Deliberate limitations). | Cap 32; PBR/Lambert only; palette in vertex uniforms limits headroom; no per-face joint state isolation. |
| **Expression→joint binding** | Only signal→morph binding exists (`morphWeights`); no manifest field drives a glTF joint/node rotation from a signal. Clips drive TRS channels only. `ModelRenderer` recomputes node local matrices from `currentTranslation/Rotation/Scale` after clips (`ModelRenderer.kt:197-230, 833`). | No binding; requires additive manifest field + compile/validate + apply before matrix evaluation. |
| **Morph normals/tangents** | `MorphTarget` stores position deltas only; normal maps use a cotangent frame (`perturbNormalCotangent` with `dFdx/dFdy`, `MaterialRegistry.kt:248-259, 294-298`), so TANGENT attributes are not consumed (Phase 5 doc §3). Skinned normals transform by `mat3(skin)` (`MaterialRegistry.kt:67, 169`). | Morph normal deltas not parsed/applied; tangent deltas not needed while normal maps are cotangent-frame, but morphing a normal-mapped mesh needs morphed normals for lighting. |
| **Animation clips** | `GlbLoader` parses `animations` with `translation`/`rotation`/`scale` channels (`GlbLoader.kt:619-652`), LINEAR + SLERP; `ModelRenderer` loops every playing clip and writes node TRS sequentially (`ModelRenderer.kt:197-211, 737-833`) — last clip wins, no blend weights; `BehaviorRunner.CompiledClip` has no weight (`scene/BehaviorRunner.kt:48-66`); `weights` (morph) channel is not parsed. | No clip blending/weights; no morph-weight animation; multiple clips overwrite each other. |
| **CPU fallback** | `OffscreenRenderer.drawCpuModelNode` reads static `mesh.cpuPositions`/`cpuNormals` and draws without morph/skin (`photo/OffscreenRenderer.kt:1810-1900`); `GlbMorph`/`GlbSkinning` CPU math exists but is only used by tests (Phase 5 doc §Deliberate limitations). | CPU fallback lacks morph and skinning; W2 acceptance asks for GL/CPU parity on character GLBs. |
| **Per-face isolation** | Phase 6 gives per-face `CompiledEffect` runtime (`signalBus`, `behaviorRunner`, `propertySlots`) and `SceneEvaluator`, but the loaded `GlbModel` and `GlbNode.current*`/mesh morph buffers are shared by `GlbLoader`/`ModelRenderer` (`ModelRenderer.kt:197-230, 297-318`). | Sequential per-face rendering mutates shared node TRS/morph positions; per-face clip state collides. |

---

## 1. Assessment against real character requirements and GPU capabilities

### 1.1 Morph-target capacity (do not blindly raise)

- **What characters actually need:** a stylised talking pet/cartoon head uses ~8–16 morph targets (jaw open, smile, brow up/down, blink L/R, mouth wide/round, cheek puff, ear twitch). A 16-target requirement is realistic; 32+ is a full face rig that Xelvic's 468-landmark face mesh already covers without morphs.
- **Cost model (current upload-time path):** per frame, per mesh, CPU does `Σ targets × vertices × 3` float ops (`GlbMorph.computePositions`, `GlbMorph.kt:44-70`) plus a full position-buffer `glBufferSubData` (`ModelRenderer.kt:310-318`). Memory is `targets × vertices × 12 B` for deltas + one morphed position buffer. For a 2k-vertex prop, 16 targets ≈ 384 KB deltas and ~96k float ops/frame — acceptable; for a 20k-vertex mesh, 16 targets is ~3.8 MB and ~1M ops/frame — not acceptable on low-end.
- **GPU capability:** morphing is CPU-side on upload, so GPU limit is only VBO bandwidth (`glBufferSubData` of the full position buffer each frame). Shader-side morphing would add `uMorphTargets[N]` uniforms or a delta texture and is **not** proposed (would collide with the existing vertex uniform budget used by joints).
- **Recommendation:** raise the **loader cap to 16** only with a **per-mesh vertex×target budget** (e.g. `vertices × targets ≤ 32k`), WARN-first via `morphBudgetExceeded`/new telemetry, and keep `MAX_MORPH_BINDINGS` at 8 or raise to 16 only if the same budget passes. Do not raise to 32/64 without moving morphing off the upload path. Do not add a new `budgets` key in W2 (optional follow-up).

### 1.2 Skeletal joint limits (GPU uniform budget is the real ceiling)

- **GPU capability:** GLES 3.0 guarantees `GL_MAX_VERTEX_UNIFORM_VECTORS ≥ 256`. The PBR/Lambert vertex shaders already use `uMVP` (4) + `uModelView` (4) + `uJoints[32]` (128) + scalars ≈ 138 vectors, leaving ~118 vectors for other vertex-stage uniforms (OIT/log-depth/log-depth constants are added on some variants, so headroom is lower). **48 joints = 192 vectors + ~10 = ~202**, safely under the 256 floor; **64 joints = 256 vectors** plus scalars exceeds the guaranteed floor and will fail to link on minimum-spec GPUs. `GL_MAX_VERTEX_UNIFORM_VECTORS` is not queried today (only `GL_MAX_SAMPLES`, `OffscreenRenderer.kt:488`, `CompositionSurface.kt:1496`).
- **What characters actually need:** a two-bone ear/whisker/accessory rig needs 2–8 joints; a stylised full character with spine, head, arms and ears needs ~16–24 joints; 32 already covers most props. 48 is a defensible ceiling for a full character; >48 requires a different upload mechanism (UBO or texture palette) — a larger architectural change, out of W2.
- **Recommendation:** keep 32 as the default cap; add an **opt-in tiered ceiling** (e.g. 48) gated by a runtime uniform probe (`glGetIntegerv(GL_MAX_VERTEX_UNIFORM_VECTORS)` ≥ required vectors) and package feature `model.skinning.high@1`; below the probe, keep 32. Never exceed 48 on the uniform palette. Do not raise to Snap's "<100" guidance — it is not achievable in GLES 3.0 vertex uniforms.

### 1.3 Morph normals/tangents

- **Normal maps already use a cotangent frame** (`dFdx/dFdy`, `MaterialRegistry.kt:248-259`) — TANGENT attributes are not consumed, and tangent morph deltas are unnecessary while that remains true.
- **Morph normal deltas are needed** when a normal-mapped or PBR mesh morphs (e.g. a cartoon head with a normal-mapped plush texture): current code morphs positions only, so shading normals stay at rest pose. Applying `NORMAL` deltas in `GlbMorph` alongside positions and uploading a morphed normal buffer (or recomputing normals) is the targeted fix. Applying normal deltas on the CPU is cheap relative to positions (same vertex loop).
- **Recommendation:** parse `NORMAL` deltas when present; extend `GlbMorph` to output morphed normals; add a second dynamic VBO only for meshes with normal deltas (no cost for existing position-only meshes); TANGENT remains unconsumed (documented, not required).

### 1.4 Expression→joint binding

- **Use case:** ears rotate/twitch from `face.blend.browInnerUp`, whiskers from `mouthSmile*`, head tilt from `face.pose.roll` — an expression signal drives a specific glTF joint node's local rotation (and optionally translation/scale) before skinning palette computation.
- **Design constraint:** `ModelRenderer` recomputes node local matrices after clip sampling (`ModelRenderer.kt:197-230, 833`); binding must apply **after clips and before `computeNodeLocalMatrix`**, using the same `SignalBus` slot values already passed to `GlbMorph`. No new signal source, no new capability beyond an additive feature flag (`model.skinning.expressionBinding@1`).
- **Manifest form (additive, optional on `model` node):**
  `"jointBindings": [{ "joint": "ear_left", "property": "rotation", "signal": "face.blend.browInnerUp", "axis": [0,0,1], "angleDeg": 25, "scale": 1, "offset": 0 }]`
  — joint resolved by glTF node name (or joint index), property `rotation|translation|scale`, signal resolved to a `SignalBus` slot like `morphWeights`; bounded count (e.g. 8 bindings/node) and finite values fail-closed.
- **Recommendation:** implement as additive manifest field + compiler/validator + `ModelRenderer` application. No changes to `GlbLoader` skin parsing; reuses `GlbSkinning.computePalette`.

### 1.5 Animation blending

- **Current behaviour:** every playing clip writes the same node TRS in order (`ModelRenderer.kt:197-211`), so two active clips (e.g. `idle` + `wave`) overwrite each other; `CompiledClip` has no weight.
- **Minimum useful blend:** per-clip weight `0..1` (additive field on `behavior.clip`, default `1.0` so single-clip output is unchanged) with **weighted accumulation**: translation/scale accumulate weighted; rotations blend via normalized quaternion weighted sum (nlerp) or sequential slerp by normalized weight; if total weight ≤ 0, clips do not apply. `weights` (morph) animation channel can be added later as a separate channel path.
- **Determinism/photo:** `evaluateForPhoto` settles clips as today; weight is a static authoring field, so photo determinism is preserved. `BehaviorRunner.freshCopy()` must copy the new field (Phase 6 per-face isolation).
- **Recommendation:** implement weighted clip blending as an additive `weight` on `behavior.clip`; do not add crossfade/timeline/state-machine features (out of W2). Optional follow-up: glTF morph-weight animation channel.

---

## 2. Workstreams (prioritized)

### P-W2.0 — Capacity policy and telemetry (no renderer change)
- Add a documented **effective-cap policy**: morph targets default 16 with per-mesh `vertices × targets ≤ 32k` guard (WARN-first via existing `morphBudgetExceeded` plus new `morphVertexBudgetExceeded`/reason telemetry); joints default 32, opt-in 48 gated by a **measure-once** `GL_MAX_VERTEX_UNIFORM_VECTORS` probe in `GlbLoader`/`ModelRenderer` init (probe only on an active GL context; headless keeps 32).
- Add capability flags `model.morphTargets.high@1` and `model.skinning.high@1` (additive; packages requiring them degrade/fail closed on lower-cap devices).
- Expose cap/telemetry via `PackageBudgets` warnings (existing pattern) — no new `budgets` key, no schema break.
- **Acceptance:** a 16-target / 2k-vertex GLB loads and sets no exceeded flag on a capable probe; a 16-target / 20k-vertex GLB warns and clips to the vertex×target budget; a 48-joint GLB loads only when the uniform probe passes, otherwise clips to 32 with `jointBudgetExceeded`; existing 32-joint/8-target fixtures and Phase 5 tests unchanged.

### P-W2.1 — Morph normals (and optional morph-weight animation)
- Parse `NORMAL` deltas in `GlbLoader` (`MorphTarget.normalDeltas`, optional, empty for existing assets); extend `GlbMorph.computePositions` (or add `computeNormals`) to output morphed normals; add a separate dynamic normal VBO only for meshes with normal deltas; bind it at attribute 1 when active (interleaved path unchanged for existing assets).
- Keep TANGENT unconsumed and documented.
- **Acceptance:** a morph-target GLB with normal deltas changes shaded normals in GL/EGL; a position-only morph GLB produces identical output to before; CPU helper unit tests cover normal blending; no per-frame allocation.

### P-W2.2 — Expression→joint binding
- Add additive `jointBindings` node field (model nodes only): schema/compile/validate in `PackageValidator`/`Compiler` (≤8 bindings, finite values, known signal slot, joint name/index validated against the loaded GLB at render time or compile-time advisory); apply after clip sampling and before `computeNodeLocalMatrix`; transform the joint's local rotation (axis-angle) / translation / scale by `signal × scale + offset`.
- **Acceptance:** a rigged ear/whisker GLB rotates from `face.blend.*` on GL and CPU fallback; unknown joint/signal fails closed; packages without the field are byte-identical; per-face runtime isolation holds (binding state lives on the per-face runtime, not shared `GlbNode`).

### P-W2.3 — CPU fallback parity for morphed/skinned GLB models
- Extend `OffscreenRenderer.drawCpuModelNode` to use `GlbMorph.computePositions` and `GlbSkinning.computePalette`/`skinPosition`/`skinNormal` when the mesh has morph targets/skin (and clip sampling when clips are active), reusing the existing CPU helpers; keep static fast path when neither is present.
- **Acceptance:** a synthetic two-bone skinned GLB and a morph-target GLB produce the same projected vertex positions on CPU fallback and GL/EGL within tolerance; static models unchanged; no per-frame heap growth; still-photo CPU path exercises it.

### P-W2.4 — Clip blending (optional after P-W2.1–W2.3)
- Add `weight: Float = 1f` to `BehaviorRunner.CompiledClip` (copied in `freshCopy`, parsed from `behavior.clip`), accumulate weighted translation/scale and normalized weighted quaternion blending in `ModelRenderer`; preserve single-clip output exactly.
- **Acceptance:** two clips with weights 0.5/0.5 blend without last-writer overwrite; a single clip weight 1.0 is identical to today; photo `settle`/`disarmed` policy unchanged; per-face runtimes do not share clip time.

### P-W2.5 — Per-face animation state isolation (required before multi-face + clips)
- `ModelRenderer` currently mutates shared `GlbNode.current*` and mesh morph buffers. For Phase 6 multi-face (and sequential still rendering), give each face/render a lightweight per-instance node TRS snapshot (reused arrays, no per-frame allocation) or evaluate per face sequentially with reset, so two faces playing different clips do not overwrite each other.
- **Acceptance:** two-face shared-effect rendering with an animated clip gives each face its own clip time/pose; single-face output unchanged.

---

## 3. Pitfalls to avoid

| Risk | Guard |
|---|---|
| Raising morph cap breaks low-end memory/CPU | Per-mesh `vertices × targets` guard; WARN-first; upload-time cost measured in tests |
| Raising joint cap fails shader link on minimum GLES 3.0 | 48 max on uniform palette; runtime `GL_MAX_VERTEX_UNIFORM_VECTORS` probe; opt-in capability; headless default 32 |
| Morph normals break existing position-only output | Normal deltas optional; separate normal VBO only when present; existing path untouched |
| Expression→joint overwritten by clips or matrix nodes | Apply after clip sampling, before `computeNodeLocalMatrix`; reject matrix-authored nodes; per-face runtime state |
| Clip blending changes single-clip output | Default weight 1.0; single-clip fast path; golden parity test |
| Shared `GlbNode` mutation across faces | Per-face node state snapshot or sequential reset (P-W2.5) |
| CPU fallback diverges from GL | Shared `GlbMorph`/`GlbSkinning` math; tolerance-based parity tests |
| Schema break | New node fields additive/optional; `xfilter/3` allow-list updated in both validator and compiler; legacy packages unchanged |
| Photo determinism | Static weights/bindings; `evaluateForPhoto` unchanged; settle/disarmed policy preserved |

---

## 4. Focused verification plan (headless)

| Test | Asserts |
|---|---|
| `Category10W2MorphCapacityUnitTest` | 16-target/2k-vertex GLB loads without exceeded flag; 16-target/20k-vertex clips with named warning; existing 8-target fixtures unchanged |
| `Category10W2JointCapacityUnitTest` | 48-joint GLB loads only with probe ≥ required vectors; otherwise clips to 32 with `jointBudgetExceeded`; 32-joint fixture unchanged |
| `Category10W2MorphNormalsUnitTest` | normal-delta morph changes shading normals; position-only path identical |
| `Category10W2JointBindingUnitTest` | ear/whisker joint rotates from `face.blend.*`; unknown signal/joint fails closed; packages without field identical |
| `Category10W2ClipBlendUnitTest` | weighted 0.5/0.5 blend; single clip weight 1.0 identical; photo settle unchanged |
| `Category10W2CpuParityUnitTest` | synthetic skinned/morphed GLB projects identically on CPU fallback and GL math within tolerance |
| Existing regressions | `Phase5GlbMorphSkinningUnitTest`, `StillPipelineStep9UnitTest`, `Category9Bug06StillCaptureParityUnitTest`, `Phase6MultiFaceGateUnitTest`, `Category10W1*` stay green |

---

## 5. File impact and sequencing

| Path | Action |
|---|---|
| `app/src/main/java/com/example/engine/render/GlbLoader.kt` | **Modified** — morph cap/vertex budget, optional normal deltas, joint probe/opt-in 48 cap |
| `app/src/main/java/com/example/engine/render/GlbMorph.kt` | **Modified** — normal-delta blending helper |
| `app/src/main/java/com/example/engine/render/ModelRenderer.kt` | **Modified** — normal VBO, joint binding application, weighted clip accumulation, per-face node state |
| `app/src/main/java/com/example/engine/render/GlbSkinning.kt` | **Modified** (only if joint cap/probe plumbing needs it; math unchanged) |
| `app/src/main/java/com/example/engine/pkg/CapabilityRegistry.kt`, `PackageValidator.kt`, `Compiler.kt`, `PackageBudgets.kt` | **Modified** — additive features, `jointBindings`, `clip.weight`, warnings |
| `app/src/main/java/com/example/engine/scene/BehaviorRunner.kt`, `CompiledEffect.kt` | **Modified** — clip weight field, binding compiled data, `freshCopy` |
| `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt` | **Modified** — CPU model morph/skin/clip parity |
| `app/src/test/java/com/example/Category10W2*UnitTest.kt` | **New** — tests in §4 |
| `RenderGraph.kt`, `CompositionSurface.kt`, `MultiFaceSupport.kt`, `xfilter/3` existing fields, `tools/` | **Unchanged** — reuse existing render/instance path |

**Sequence:** P-W2.0 (caps/telemetry) → P-W2.1 (morph normals) → P-W2.2 (joint binding) → P-W2.3 (CPU parity) → P-W2.5 (per-face animation state, before any multi-face animation claim) → P-W2.4 (clip blending, optional). Device visual acceptance remains a separate gate; W2 makes no device or performance claim.
