# Phase 0 — Contract lock and baseline

Execution record for **Phase 0** of the *Geometry & Head Binding* audit
([`docs/geometry_head_binding_audit.html`](geometry_head_binding_audit.html), Section 06).

Phase 0 is the audit's **gate**: it removes the ambiguities that every later phase depends on. It
adds no new rendering behaviour and changes no reference package's output. The machine-readable
proof of the latter is the committed baseline in
[`phase0_reference_baseline.md`](phase0_reference_baseline.md), asserted by
`Phase0ContractLockUnitTest` on every test run.

## Scope items and their resolution

| # | Audit item | Resolution |
|---|---|---|
| 1 | Landmark contract: tracker 478, mesh 468, left implicit | Stated once in `FaceLandmarkContract`; `hasFiniteLandmarks()` relaxed to iris-optional |
| 2 | `head_center` documentation contradicts the code | Class doc rewritten to the construction the code performs |
| 3 | Unknown anchor names degrade silently to the origin | Fails closed in `PackageValidator` and `Compiler`; resolver fallback is observable |
| 4 | `rotationFollow = "eyeLine"` declared but unimplemented | Removed; only implemented values are accepted |
| 5 | `CapabilityRegistry` over-advertises `blend.softLight@1` | Removed; anchor/occlusion strings documented against reality |
| 6 | No per-package behaviour baseline | 11-package baseline committed and asserted for drift |

## 1. Landmark contract

Stated once, in code, at `engine/perception/FaceLandmarkContract.kt`; `UvRegistry` re-exports the
same constants so the numbers exist at one definition site rather than two.

| Producer / consumer | Count | Indices | Notes |
|---|---|---|---|
| MediaPipe Face Landmarker (tracker) | **478** | `0..477` | 468 face landmarks, then 10 iris landmarks |
| Canonical face mesh (`UvRegistry`, `FaceMeshRenderer`) | **468** | `0..467` | landmark `i` maps to vertex `i` |
| Iris (optional extra) | **10** | `468..477` | subject-right `468..472` (`#468` centre), subject-left `473..477` (`#473` centre) |

Rules:

- The tracker appends the iris landmarks **after** the 468 mesh landmarks, so a mesh-only consumer
  never indexes past `#467`.
- Iris is **optional**: the tracker can be configured without iris output
  (`PerformanceGovernor.setFilterIrisRequirement`), in which case a snapshot legitimately carries
  468 landmarks.
- A tracked snapshot must carry **at least 468** landmarks. Below that it is rejected.
- A consumer that genuinely needs iris (`CompiledEffect.requiresIris`) is held to the full 478 via
  `FaceLandmarkContract.meets(count, requiresIris = true)`; `FaceGeometrySnapshot.hasIrisLandmarks()`
  reports the appended-iris case.

**The defect this removes.** `FaceGeometrySnapshot.hasFiniteLandmarks()` demanded `478 * 3` floats
while the mesh consumed 468, so a 468-point provider would have failed validation — and
`UvRegistry.verifySnapshotCompatibility` accepted `>= 468` one line before calling it. The guard is
now the mesh minimum, and the 478 number is expressed only where a package actually requires iris.

**Consequence for iris-less snapshots** (relaxing the guard makes 468 reachable, so each consumer was
checked for out-of-range indexing on `468..477`):

- `ControlPointSmoother.smooth` copies `min(input, buffer)` and only filters control points inside
  the available range — iris control points are simply left unsmoothed.
- `FaceRegionRigidity.evaluate` returns `null` for fewer than 478 landmarks, and a `null` state
  leaves the pose ungated (`applyRegionRigidityGate` requires a non-null state). Region-rigidity
  gating is therefore skipped, not misapplied.
- The iris-mask passes (`RegionMaskPass`, `RecolorPass`) already guard at `478 * 3` and fall back to
  eye-contour centres; `FaceMeshRenderer` and the occluder read only `0..467`; the debug overlays
  guard at `478 * 3`. No path indexes `468+` without a size test.
- `AnchorResolver`'s live-anchor landmarks (`#10`, `#333`, the eye-corner set) are all below 468.

## 2. `head_center` — documentation now matches the implementation

`AnchorResolver`'s class doc previously described `cheek_mid + R * FW * [0, 0.2, −0.12]`, which the
code does not compute. The documented construction is now the one that runs:

- The **pose origin is the cheek midpoint** `cheek_mid = M * (c234 + c454) / 2`
  (`MediaPipeFaceGeometryProvider.calibratePoseMatrix`), not a cranium pivot.
- **Live tracked face:** unproject forehead `#10` and, when available, subject-left upper-forehead /
  temple `#333`. `templeY`/`templeZ` are the `#10`/`#333` averages (falling back to `#10`, with
  `y − 0.03`, when `#333` is absent), and the result is

  ```
  out = [ #10.x + (offX − 0.0),
          (templeY − 0.40) + (offY − 0.20),
          (templeZ − 0.44) + (offZ + 0.12) ]
  ```

  The `0.40` / `0.44` surface constants are now named
  (`HEAD_CENTER_LIVE_TEMPLE_Y_FW` / `HEAD_CENTER_LIVE_TEMPLE_Z_FW`), and the package `offsetFW` is
  applied as a **delta** relative to the defaults `[0.0, 0.20, −0.12]`, so a package that omits an
  override keeps today's placement.
- **Static / no live face:** the canonical constant `[0.0, 0.20, −0.12]` FW.

This makes explicit what the audit flagged: `head_center` is a forehead/temple *placement* anchor on
the cheek-midpoint origin, **not** Snap's cranium pivot. Per the audit, re-basing the origin is an
opt-in `cranium_center` contract change (Phase 2) and is not done here.

The two face-3d reference manifests that quoted the same old formula
(`periwinkle_forehead`, `sunflower_forehead`, under `anchors.head_center.definition`) were corrected
to the same wording. That field is documentation only — no engine code or validator reads it — and
their `offsetFW` values are untouched, so their resolved placement is unchanged.

## 3. Unknown anchor names fail closed

- The complete resolvable set is `AnchorResolver.BUILT_IN_ANCHOR_NAMES` plus the package's own
  object-valued `anchors` entries, exposed by `AnchorResolver.isKnownAnchor(...)`.
- `PackageValidator.validateManifest` rejects a node whose `anchor` is neither, with a named error:
  `Node '<id>' references unknown anchor '<name>' (not a built-in anchor and not declared in 'anchors')`.
- `Compiler.compile` throws `IllegalArgumentException` with the same named error. Because it runs
  after `LegacyAdapters`, this covers every schema path (xfilter/3, xfilter-face-3d/1,
  xelvic-filter-rnd, v1, v2) with one check.
- The resolver's `else` branch (which returns the origin) now records
  `AnchorResolver.lastUnresolvedAnchorName` and increments `AnchorResolver.unresolvedAnchorCount`, so
  a name that still reaches the frame loop is observable rather than invisible. The fallback path is
  the only place these are written, so the steady-state frame loop stays allocation-free.

**Defect found by this change.** `ChunkG0PassGraphRtPoolAndBindingUnitTest` authored a sprite at
`"anchor": "left_eye"`. `left_eye` is a *region/loop* name (`FaceRegions`, `RegionMaskPass`), not an
anchor; with no `anchors` block it silently resolved to the origin. The fixture now uses the real
built-in `eye_left`. Its assertions are about pass order and are unaffected. The other fixtures that
use `"anchor": "nose"` are legitimate: they declare `nose` in their `anchors` block.

## 4. `rotationFollow` — only implemented values

`CompiledNode.ALLOWED_ROTATION_FOLLOW_VALUES = { "full", "roll", "none" }`, matching what
`SceneEvaluator` implements.

`"eyeLine"` was listed in the field comment but had no implementation — it fell through to `"full"`.
**Decision: removed, not implemented.** Phase 0 is a gate and must not add behaviour; an eye-line roll
that actually did something would change how `furry_glasses_filter` renders (its manifest carries
`useEyeLineRoll: true`, which the legacy adapter does not read). Re-introducing eye-line roll, if a
package needs it, is a Phase 1/2 concern with its own acceptance criteria. Unknown values are now
rejected by `PackageValidator` and `Compiler` instead of silently degrading to `"full"`.

## 5. `CapabilityRegistry` aligned with reality

- **`blend.softLight@1` removed.** It was advertised as a generic blend feature, but soft light exists
  only inside the `faceTexture@1` material shader (`MaterialRegistry`); `SpriteRenderer` implements
  alpha, opaque, additive, screen and multiply only. Advertising it over-claimed sprite support.
  Phase 1 adds `overlay` and `softLight` to the sprite path and re-advertises the capability then.
  No reference package requires it.
- **Anchor/occlusion strings documented against what resolves.** `anchor.headCenter@1` and
  `anchor.eyesCenter@1` are the only attachment-point capabilities advertised, and both map to real
  built-ins (`head_center`, `eyes_center`). Their precise semantics are recorded in the registry:
  `head_center` is a forehead/temple placement anchor on the cheek-midpoint origin; `eyes_center` is
  the bilateral eye-contour centre, not iris centres. Snap's cranium / Candide / Face Mesh Center /
  eyeball / forehead anchors are deliberately **not** advertised — they are Phase 2 work.
- `occlusion.faceMesh@1`, `occlusion.headProxyEllipsoid@1` and `occlusion.earTempleProxy@1` are all
  implemented (`OccluderPass` / `RenderGraph`); the `occluder.*` node shapes are documented as the
  shapes that implement the behaviours.

## 6. Reference-package baseline

Committing this is what makes "no reference package changes behaviour" checkable rather than
asserted.

- **Canonical, machine-asserted:** `app/src/test/resources/phase0_reference_baseline.txt` — written
  by `Phase0ContractLockUnitTest`, compared on every run; any drift fails the suite.
- **Human-readable:** [`phase0_reference_baseline.md`](phase0_reference_baseline.md), rendered from
  the `.txt` by `tools/emit_phase0_baseline_md.py`.

Recorded per package (all 11): resolved anchor names, occluder shapes and radii, sprite size and
pivot, material template / blend / depth-test / depth-write / double-sided, effect requirements, and
the nine-stage pass order.

To regenerate after an intended change:

```sh
rm app/src/test/resources/phase0_reference_baseline.txt   # test re-bootstraps it
"$GRADLE" :app:testDebugUnitTest --tests "com.example.Phase0ContractLockUnitTest" --offline
python tools/emit_phase0_baseline_md.py
```

## Acceptance criteria (audit Section 06, Phase 0)

| Criterion | Status |
|---|---|
| Existing JVM suite green before and after (`AnchorCorrectnessG1`, `ForeheadHairlinePlacementP1`, `FaceMeshOccluderParity`, `FaceMeshTextureStep8`, `SceneRuntimeStep4`, `ChunkG0PassGraphRtPoolAndBinding`, `GeneralityStep5`, `SnapParityAuditFixes`) | Met — see below |
| The landmark contract is stated once in code and mirrored in the audit docs | Met — `FaceLandmarkContract` + §1 here |
| An unknown anchor fails validation with a named error rather than resolving to the origin | Met — `PackageValidator`, `Compiler`, plus resolver telemetry |
| No reference package changes behaviour; the baseline table is committed | Met — baseline is byte-identical before/after and asserted by test |

Test evidence (JVM/Robolectric, `:app:testDebugUnitTest --offline`):

- Before: 40 test classes, 308 tests, 0 failures.
- After: 41 test classes, 319 tests, 0 failures — the 11 new tests are all in
  `Phase0ContractLockUnitTest`.

One pre-existing fixture was corrected as a direct consequence of the fail-closed anchor check
(`left_eye` → `eye_left`, §3). No production behaviour changed.

## What Phase 0 deliberately did not do

- No change to the pose origin or to `head_center`'s resolved values — no `cranium_center` anchor was
  added (Phase 2).
- No new attachment-point anchors, occluders, sprite controls, mesh geometry or glTF features.
- No rebuild of `AnchorResolver` custom-anchor resolution, `UvRegistry` SHA pinning, the nine-stage
  pass order, or the side-convention tests.

Device-level verification is unchanged and still outstanding: the audit's test-environment note
applies — passing JVM tests prove contracts and math, not on-device rendering.
