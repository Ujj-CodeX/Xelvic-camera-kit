# Xelvic Category 10 — W2 Delivery Record (P-W2.0 → P-W2.5)

- **Date:** 2026-12-24
- **Scope:** `docs/category10_w2_character_animation_plan.md` **P-W2.0** (capacity negotiation,
  workload guards, telemetry), **P-W2.1** (morph NORMAL deltas), **P-W2.2** (expression→joint
  binding), **P-W2.3** (CPU fallback morph/skin/pose parity), **P-W2.5** (per-face animation
  pose-state isolation) and **P-W2.4** (weighted clip blending).
- **Status:** W2 workstreams P-W2.0–P-W2.5 delivered and focused headless checks green. No device
  run, no full JVM suite, no shader change.

## Delivered P-W2.0

| Change | File |
|---|---|
| New `AnimationCapacity`: default 8 morph targets / 32 joints; expanded 16 / 48 only when `HIGH_CAPACITY_VERIFIED` **and** a measure-once `GL_MAX_VERTEX_UNIFORM_VECTORS ≥ 208` probe pass; morph workload budget `32,000` vertex-targets divided by the face-instance count (1..2) | `app/src/main/java/com/example/engine/render/AnimationCapacity.kt` |
| `GlbLoader` accepts a negotiated `capacity` (default conservative), applies the joint cap, morph target cap and per-primitive `vertices × targets` workload guard; exposes `appliedJointCap`, `appliedMorphTargetCap`, `maxMorphVertexTargets`, `maxFaceInstances`, `morphVertexTargets`, `morphWorkloadClipped`, `morphTargetsClipped` alongside the existing exceeded flags | `app/src/main/java/com/example/engine/render/GlbLoader.kt` |
| `RenderGraph` refreshes the loader capacity before package GLB loads with `faceInstances = MultiFaceSupport.MAX_SUPPORTED_FACES`, so shared-effect multi-face divides the morph workload allowance | `app/src/main/java/com/example/engine/render/RenderGraph.kt` |
| `GlbCensus` reports `maxMorphTargetsPerPrimitive`, `maxSkinJoints`, `morphVertexTargets`; `PackageBudgets` emits WARN-first `budget.morphTargets`, `budget.skinJoints`, `budget.morphWorkload` (× declared `compatibility.maxFaces`) — never rejects | `app/src/main/java/com/example/engine/pkg/GlbCensus.kt`, `PackageBudgets.kt` |
| Capability flags `model.morphTargets.high@1` / `model.skinning.high@1` advertised **only** when the verification gate is open (currently closed) | `app/src/main/java/com/example/engine/pkg/CapabilityRegistry.kt` |
| Focused tests: `Category10W2AnimationCapacityUnitTest` (new, 10) — conservative default, gate+probe gating, face-count workload division, 8/32 compatibility, workload clipping, multi-face division, expanded load when verified, census counts, WARN-first package budgets, silent 8/32 assets | `app/src/test/java/com/example/Category10W2AnimationCapacityUnitTest.kt` |

## Delivered P-W2.1 — morph normals

| Change | File |
|---|---|
| `MorphTarget.normalDeltas` (optional, empty for position-only assets); `GlbLoader` parses the target `NORMAL` accessor only when the primitive has base normals and the target declares it | `app/src/main/java/com/example/engine/render/GlbLoader.kt` |
| `GlbMesh.morphNormalVbo` + `hasMorphNormalTargets`: a separate dynamic normal VBO is created **only** when a morph mesh has NORMAL deltas; deleted through the resource owner like other buffers; `cpuMorphedNormals`/`morphNormalUploadBuffer` reuse buffers (zero per-frame allocation) | `GlbLoader.kt` |
| `GlbMorph.computeNormals`: `baseNormal + Σ weight × normalDelta`, normalized per vertex (zero vectors untouched); position-only targets contribute nothing | `app/src/main/java/com/example/engine/render/GlbMorph.kt` |
| `ModelRenderer` uploads morphed normals to `morphNormalVbo` after the position upload; `lastAppliedMorphNormalCount` telemetry; morph-weight scratch sized to the mesh target count | `app/src/main/java/com/example/engine/render/ModelRenderer.kt` |
| TANGENT remains unconsumed (normal maps use the cotangent frame) | — |
| Focused tests: `Category10W2MorphNormalsUnitTest` (new, 3) — normal blending/normalization, position-only compatibility, loader parses optional NORMAL deltas | `app/src/test/java/com/example/Category10W2MorphNormalsUnitTest.kt` |

## Delivered P-W2.2 — expression→joint binding

| Change | File |
|---|---|
| Additive `jointBindings` node field (model nodes only): ≤8 bindings, finite `scale`/`offset`/`angleDeg`/`axis`, property in `rotation`/`translation`/`scale`, joint name or numeric index, signal resolved to a `SignalBus` slot (unknown signal fails compilation; non-model node fails validation) | `app/src/main/java/com/example/engine/pkg/PackageValidator.kt`, `Compiler.kt` |
| Compiled `JointBinding` data on `CompiledNode` (`MAX_JOINT_BINDINGS = 8`) | `app/src/main/java/com/example/engine/scene/CompiledEffect.kt` |
| `JointBindingApplier`: resolves joint by name/index, applies `signal × scale + offset` after clip sampling and before local-matrix evaluation — rotation via quaternion multiply (axis-angle), translation additive, scale multiplicative; unresolved joint is counted and skipped (fail-closed) | `app/src/main/java/com/example/engine/render/JointBindingApplier.kt` |
| GL path applies bindings to per-render node TRS (`ModelRenderer.render`, after the base reset and clip sampling); `lastUnresolvedJointBindingCount` telemetry | `app/src/main/java/com/example/engine/render/ModelRenderer.kt` |
| CPU fallback builds each joint's local matrix from base TRS + bindings using the per-face signal slots, without mutating the shared `GlbNode` | `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt` |
| Per-render isolation: bindings read the per-face `signalBus.slotValues`; no binding state is stored on `GlbNode` | `JointBindingApplier.kt` |
| Focused tests: `Category10W2JointBindingUnitTest` (new, 5) — validation/compile + unknown signal, rotation from signal, translation/scale + unknown joint, CPU matrix parity + no shared-node mutation, no-binding package unchanged | `app/src/test/java/com/example/Category10W2JointBindingUnitTest.kt` |

## Delivered P-W2.3 — CPU fallback parity for morphed/skinned/joint-bound GLB models

| Change | File |
|---|---|
| New `GlbPoseEvaluator`: the single glTF node-pose pipeline — base TRS reset → active clips (LINEAR/SLERP) → expression joint bindings (per-face signal slots) → local/world/root-relative matrices. Extracted verbatim from `ModelRenderer.render`, which now calls it; GL output order is unchanged | `app/src/main/java/com/example/engine/render/GlbPoseEvaluator.kt`, `ModelRenderer.kt` |
| CPU fallback (`drawCpuModelNode`) calls `GlbPoseEvaluator.evaluatePose` with `effect.behaviorRunner.clips` and `effect.signalBus.slotValues`, so clips, joint bindings and node matrices match the GL path and respect per-face runtime isolation (model is loaded per draw; no shared node state) | `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt` |
| CPU mesh draw applies `GlbMorph.computeWeights/computePositions/computeNormals` when the mesh has morph targets, then `GlbSkinning.computePalette/skinPosition/skinNormal` when the mesh is skinned and its node has a skin; static meshes take the unchanged historical path | `OffscreenRenderer.kt` |
| Focused tests: `Category10W2CpuParityUnitTest` (new, 5) — morph position/normal parity, skinning palette/skin position+normal parity, pose order base→clip→binding→matrix, static model unchanged, independent model instances per draw | `app/src/test/java/com/example/Category10W2CpuParityUnitTest.kt` |

## Delivered P-W2.5 — per-face animation pose-state isolation

| Change | File |
|---|---|
| New `GlbPoseState`: per-face/per-node evaluated pose arrays (current TRS, local/world/root-relative matrices, previous-frame world matrices), allocated once per state and never per frame | `app/src/main/java/com/example/engine/render/GlbPoseState.kt` |
| `GlbPoseEvaluator.evaluatePose(..., state)` evaluates base reset → clips → joint bindings → matrices into the supplied state without touching the shared cached `GlbNode`; the legacy `GlbNode` overload is kept for the CPU fallback and existing tests | `app/src/main/java/com/example/engine/render/GlbPoseEvaluator.kt` |
| `JointBindingApplier.applyToState` and `GlbSkinning.computePalette(skin, state, out)` read/write the per-face state | `JointBindingApplier.kt`, `GlbSkinning.kt` |
| `ModelRenderer.render` / `renderVelocity` accept an optional `poseState`: when supplied, node matrices and the skin palette come from it (legacy behaviour when null) | `app/src/main/java/com/example/engine/render/ModelRenderer.kt` |
| `RenderGraph` owns a `packageId\|faceIndex\|nodeIndex` pose-state map, passes it to the colour pass and the TAA velocity pass (so velocity reads the same per-face pose), and clears it on context loss / surface lost / release | `app/src/main/java/com/example/engine/render/RenderGraph.kt` |
| Focused tests: `Category10W2PoseIsolationUnitTest` (new, 4) — two faces with different clip times keep independent poses; joint bindings + skin palette per face; two nodes sharing one GLB keep independent states; state path equals legacy GlbNode output | `app/src/test/java/com/example/Category10W2PoseIsolationUnitTest.kt` |

## Delivered P-W2.4 — weighted clip blending

| Change | File |
|---|---|
| `BehaviorRunner.CompiledClip.weight: Float = 1f` (copied by `freshCopy`); `Compiler` parses optional `behavior.clip.weight` (0..1); `PackageValidator` rejects non-finite / out-of-range weight | `app/src/main/java/com/example/engine/scene/BehaviorRunner.kt`, `pkg/Compiler.kt`, `pkg/PackageValidator.kt` |
| `GlbPoseEvaluator` blends active clips per node: translation/scale accumulate weighted and divide by total weight; rotations blend as a hemisphere-aligned, normalized weighted quaternion sum; weight-0 clips contribute nothing; a single clip at weight 1.0 is identical to the previous last-writer path (both state and legacy `GlbNode` paths) | `app/src/main/java/com/example/engine/render/GlbPoseEvaluator.kt` |
| `GlbPoseState` holds reusable per-node blend accumulators (no per-frame allocation) | `app/src/main/java/com/example/engine/render/GlbPoseState.kt` |
| Photo `settle`/`disarmed` policy untouched; per-face runtimes keep independent clip times and weights | — |
| Focused tests: `Category10W2ClipBlendUnitTest` (new, 5) — 0.5/0.5 blend instead of overwrite, hemisphere-aligned quaternion blend, single-clip exactness, compiler/validator weight parsing, photo policy preservation | `app/src/test/java/com/example/Category10W2ClipBlendUnitTest.kt` |

## Verification performed (focused, headless)

| Check | Result |
|---|---|
| Gradle `Category10W2AnimationCapacityUnitTest` | **10/10 passed** |
| Gradle `Category10W2MorphNormalsUnitTest` (P-W2.1) | **3/3 passed** |
| Gradle `Category10W2JointBindingUnitTest` (P-W2.2) | **5/5 passed** |
| Gradle `Category10W2CpuParityUnitTest` (P-W2.3) | **5/5 passed** |
| Gradle `Category10W2PoseIsolationUnitTest` (P-W2.5) | **4/4 passed** |
| Gradle `Category10W2ClipBlendUnitTest` (new, P-W2.4) | **5/5 passed** |
| Gradle `SceneRuntimeStep4UnitTest` | **8/8 passed** |
| Gradle `Phase6MultiFaceGateUnitTest` | **8/8 passed** |
| Gradle `Category8R1_3cAdditionalFacePrepassUnitTest` | **2/2 passed** |
| Gradle `Phase5GlbMorphSkinningUnitTest` | **9/9 passed** |
| Gradle `StillPipelineStep9UnitTest` | **9/9 passed** |
| Gradle `Category9Bug06StillCaptureParityUnitTest` | **6/6 passed** |
| Gradle `Phase5GlbMorphSkinningUnitTest` (existing 8-target/32-joint contract) | **9/9 passed** |
| Gradle `Category9Phase2BudgetEnforcementUnitTest` (budget contract + shipped corpus) | **26/26 passed** |
| `python tools/check_hardcoding.py` | **PASSED** |
| Full Gradle suite / device runs | **Not run in this pass** |

## Not claimed

Expanded 16-target / 48-joint capacity is **not active**: the shader `uJoints` palette is still
`[32]` and the verification gate is closed, so negotiation resolves to 8/32. Morph normals are
covered by CPU math and loader tests only — no device/GL shaded-normal capture; joint binding, clip
blending, CPU model parity and per-face animation state were not implemented; no device or
performance claim is made.
