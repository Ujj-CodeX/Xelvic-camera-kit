# Category 8 R1 — Render resource graph (R1.1)

Execution record for the first increment of **Phase R1** of the Snap Category 6 render-target audit
([`category8_snap6_render_audit.md`](category8_snap6_render_audit.md), §7.1) and the contract in
[`category8_r0_contract_lock.md`](category8_r0_contract_lock.md).

**Status:** R1.1 implemented; focused verification pending. This increment adds the compiled
Camera / Layer / Render-Target model, its fail-closed schema, and the first executed behaviour
(layer selection plus the declared camera's near/far range). It does **not** yet bind targets or
execute multiple cameras.

No reference package changes behaviour. A manifest without `renderGraph` compiles to
`CompiledRenderResources.defaultImplicit()`, which reproduces the pre-R1 contract exactly.

---

## 1. What R1.1 adds

| Area | Implementation |
|---|---|
| Compiled model | `engine/render/RenderResources.kt` — `CompiledRenderResources`, `CompiledCamera`, `CompiledRenderTarget`, `CompiledSceneTargets`, enums |
| Schema | Optional top-level `renderGraph` object (`layers`, `renderTargets`, `cameras`, `scene`) |
| Parser | `engine/pkg/RenderResourcesCompiler.kt` |
| Validation | `PackageValidator.validateRenderGraph` — fail-closed field/reference/feature checks |
| Execution | `RenderGraph` selects nodes by `effect.renderResources.primaryCamera.layers`; explicit cameras replace the per-face near/far range |
| Capabilities | `render.layers@1`, `render.camera@1` advertised; R1.2b adds `render.multiCamera@1` |
| Node field | `CompiledNode.layer` defaults to `default`; parsed from the node's optional `layer` string |

### Schema

```json
"renderGraph": {
  "layers": ["default", "ui"],
  "renderTargets": [
    { "id": "$scene", "depthBuffer": "forceOn", "resolutionScale": 1.0, "format": "rgba8" },
    { "id": "beauty", "resolutionScale": 0.25, "format": "r8", "clearColor": "none" }
  ],
  "cameras": [
    { "id": "main", "type": "perspective", "layers": ["ui"],
      "target": "$scene", "renderOrder": 0, "near": 0.1, "far": 10.0 }
  ],
  "scene": { "live": "$scene", "capture": "$scene", "overlay": "$scene" }
}
```

`renderGraph` is a **single top-level block** (decision D13) because top-level `layers` already
carries legacy LOD metadata in `xelvic-filter-rnd`/`xfilter-face-3d/1` manifests.

### Defaults (`defaultImplicit`)

| Resource | Default |
|---|---|
| Layers | `{ "default": 0 }` |
| Camera | `__implicit_camera`, perspective, layers `["default"]`, target `$scene`, near `0.1`, far `10.0` |
| Scene target | `$scene`, RGBA8, depth `forceOn` |
| Scene roles | Live = Capture = Overlay = `$scene` |
| Node layer | `"default"` |
| AA | `disabled` |

---

## 2. Validation contract

The validator fails closed with named errors. R1.1 accepts only the subset it can execute.

| Rule | Result |
|---|---|
| Unknown `renderGraph`, render-target, camera or scene field | Reject |
| Layer names must be strings, non-empty, unique; cap 32 | Reject |
| Render-target cap 8; ids unique | Reject |
| `resolutionScale` must be in `[0.125, 1.0]` | Reject |
| `format` `rgba8`/`r8` only | `rgba16f`/`rg16f` rejected as R6 |
| `antialiasing` must be `disabled` | MSAA/TAA rejected as R3/R5 |
| `depthTexture`/`stencil` must be false | Rejected as R4 |
| `generateMipmaps` must be false | Rejected (not available) |
| Camera cap 1 | Additional cameras rejected as R1.2 |
| Camera `type` perspective only | Orthographic rejected as R1.2 |
| Camera `layers` must be declared | Reject |
| Camera `target` must be `$scene` | Other targets rejected as R1.2 |
| Camera `depthTarget` must be absent | Rejected as R1.2 |
| `near > 0`, `far > near`, both finite | Reject |
| `depthMode` regular only | Logarithmic rejected as R4 |
| `clearColor` background only | Other modes rejected as R2 |
| `clearDepth` true only | false rejected as R2 |
| `deviceProperty` none only | Others rejected as R1.2 |
| `maskTexture`, `mipmapLevel`, `oitLayers`, `rayTracing` | Rejected as R1.2/R6/out-of-scope |
| Scene `live`/`capture`/`overlay` must be `$scene` | Other refs rejected as R2 |
| Node `layer` must be declared | Reject |

Asset references (`clearColorTexture`, `maskTexture`) are checked against declared assets when the
package declares any.

---

## 3. Execution semantics

- **Layer selection:** a node renders only when `node.layer` is in the primary camera's `layers`.
  This applies to camera-pixel nodes, occluders, opaque/transparent nodes, post and overlay nodes,
  including the shared-effect multi-face paths.
- **Projection:** a manifest with an explicit `renderGraph` uses the primary camera's `near`/`far`;
  an implicit manifest keeps `FaceState.projectionParams.near/far` so pre-R1 output is unchanged.
- **Target:** R1.1 still renders into the caller-bound `$scene` target. Declared render targets are
  compiled and validated but not yet bound (R1.2).
- **Multiple cameras:** parsed by the compiler, rejected by the validator. `RenderGraph` would use
  the first by `renderOrder` if a caller bypasses validation.

---

## 4. Tests

`Category8R1RenderResourcesUnitTest` (15 tests):

| Test | Covers |
|---|---|
| `manifestWithoutRenderGraph_compilesImplicitPreR1Contract` | Defaults, camera, layers, scene target, node layer |
| `explicitRenderGraph_parsesLayersTargetsCamerasAndSceneRoles` | Full parse of layers/RTs/camera/scene |
| `layerSelection_rendersOnlyNodesOnTheActiveCameraLayers` | Runtime layer filter (`ui` vs `default`) |
| `implicitRenderGraph_stillRendersEveryDefaultLayerNode` | No-renderGraph compatibility |
| `validator_rejectsUnknownRenderGraphFields` | Strict block fields |
| `validator_rejectsUndeclaredLayersAndTargets` | Layer/target refs |
| `validator_rejectsFeaturesTheRuntimeDoesNotExecute` | Orthographic, MSAA, depth texture, log depth, FP16, scene split |
| `validator_enforcesNearFarAndResolutionScaleBounds` | Numeric bounds |
| `validator_enforcesLayerAndTargetBudgets` | Caps |
| `validator_rejectsRenderGraphOnLegacySchemas` | Schema gate |
| `explicitDefaultLayer_isAcceptedOnce` | `["default", ...]` is the normal form; duplicate default rejected |
| `emptyCameraLayers_selectsNothingAndRemainsExplicit` | Explicit `layers: []` renders nothing and is not treated as implicit |
| `duplicateSceneTarget_isRejectedByValidatorAndCompiler` | Duplicate `$scene` declaration |
| `explicitCameraIdIsNotReserved` | Any camera id, including `__implicit_camera`, keeps explicit near/far |
| `capabilityRegistry_advertisesOnlyExecutedRenderFeatures` | Capability honesty |

The R0 baseline class (`Category8R0ContractLockUnitTest`) remains the regression gate: the
compiled baseline must not drift.

### Verification command

```sh
"$GD/gradle.bat" :app:testDebugUnitTest \
    --tests "com.example.Category8R1RenderResourcesUnitTest" \
    --tests "com.example.Category8R0ContractLockUnitTest" \
    --console=plain --offline
```

Then the full suite.

### Verification run

The first two combined runs used the initial 11 R1 tests (20 focused tests with R0). Four
contract-alignment edge cases were then added, so the current focused gate is **24 tests**
(9 R0 + 15 R1).

| Run | Result | Cause / fix |
|---|---|---|
| 1 | 18/20 | R0 baseline CRLF vs LF (normalized); R1 error-message fragment (wording restored) |
| 2 | 19/20 | Validator treated an explicit `"default"` entry in `renderGraph.layers` as a duplicate; explicit `default` is now accepted once |
| 3 | Pending | 24 focused tests; expected 24/24 |

Additional contract alignment in the same pass (found by review, not by the failing test):

- explicit `cameras[].layers: []` now stays empty and renders nothing, instead of silently
  becoming `["default"]`;
- explicit-camera detection uses `CompiledCamera.isImplicit`, not the `__implicit_camera` id string;
- duplicate explicit `$scene` target declarations fail in both the validator and compiler.

All fixes preserve the R0 golden output for manifests without `renderGraph`.

### Full-suite run

The first full run was **409 tests, 1 failed**: `Phase0ContractLockUnitTest` compared the committed
Phase 0 baseline (CRLF) with the LF-generated string. The diff was line endings only; content was
identical. The Phase 0 comparison now normalizes CRLF/LF exactly like the R0 baseline comparison.
No baseline content was regenerated.

---

## 5. Not in R1.1 (next increments)

| Item | Phase |
|---|---|
| Bind declared render targets; make `$scene` a pool-owned target with a depth attachment | R1.2 |
| Resolve `$camera` / `$scene` explicitly in custom passes; remove the implicit copy fallback | R1.2 |
| Execute multiple cameras and RT chaining | R1.2 |
| Live / Capture / Overlay target split | R2 |
| MSAA | R3 |
| Depth texture, D24S8, logarithmic depth, Early-Z hygiene | R4 |
| Velocity + TAA | R5 |
| OIT, FP16/ASTC/sRGB, RT telemetry | R6 |

The validator rejects the corresponding declarations until those phases land, so a package cannot
silently depend on unimplemented behaviour.
