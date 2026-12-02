# Phase 2 — Attachment-point parity

Execution record for **Phase 2** of the *Geometry & Head Binding* audit
([`docs/geometry_head_binding_audit.html`](geometry_head_binding_audit.html), Section 06), built on
[Phase 0](phase0_contract_lock.md) and [Phase 1](phase1_face_image_parity.md).

Phase 2 completes the twelve-point Snap Head Binding surface and adds per-anchor transform fields.
It is additive: the cheek-midpoint pose origin, `head_center`, every existing built-in value, the
custom weighted-anchor path and the side-convention behaviour are unchanged.

## 1. The twelve-point contract

`AnchorResolver.SNAP_ATTACHMENT_POINT_ANCHORS` is the ordered canonical mapping. All names use the
engine's subject-side convention: `*_left` = subject-left = negative X; `*_right` = positive X.

| # | Snap point | Xelvic anchor | Live definition | Static fallback (FW) |
|---|---|---|---|---|
| 1 | Head Center | `head_center` | Phase 0 forehead/temple placement (unchanged) | `[0, 0.20, -0.12]` |
| 2 | Candide Center | `candide_center` | **Approximation:** 0.5 × nose-bridge `#6` local position (midpoint of nose bridge and cheek-midpoint origin) | `[0, 0.075, 0.09]` |
| 3 | Face Mesh Center | `face_mesh_center` | Centroid of the 468 unprojected live mesh vertices | `[0, 0.08, 0.02]` |
| 4 | Left Eyeball | `eyeball_left` | Subject-left iris centre `#473` | `[-0.10, 0.15, 0.16]` |
| 5 | Right Eyeball | `eyeball_right` | Subject-right iris centre `#468` | `[0.10, 0.15, 0.16]` |
| 6 | Mouth Center | `mouth_center` | `#13` (unchanged) | `[0, -0.22, 0.15]` |
| 7 | Chin | `chin` | `#152` (unchanged) | `[0, -0.50, 0.05]` |
| 8 | Forehead | `forehead` | `#10` (unchanged) | `[0, 0.45, 0.05]` |
| 9 | Left Forehead | `forehead_left` | 0.5·`#297` + 0.5·`#332`, +0.02 Z surface nudge | `[-0.22, 0.38, 0.05]` |
| 10 | Right Forehead | `forehead_right` | Mirrored 0.5·`#67` + 0.5·`#103` | `[0.22, 0.38, 0.05]` |
| 11 | Left Cheek | `cheek_left` | `#280` (unchanged) | `[-0.28, -0.05, 0.08]` |
| 12 | Right Cheek | `cheek_right` | `#50` (unchanged) | `[0.28, -0.05, 0.08]` |

**Candide Center is explicitly an approximation.** Xelvic has no Candide parametric mesh, so the
anchor is the documented nose-bridge/cheek-frame midpoint above. It is a labelled gap, not a
pretence of Candide support.

**Face Mesh Center** is the centroid of the *deforming* mesh when a live face is present. There is no
baked canonical-position table in the resolver (the canonical positions live in the `.task` bundle),
so the no-live-face fallback is the documented canonical-face approximation `[0, 0.08, 0.02]`.

## 2. Additional built-ins

- `forehead_left_hairline` — promoted from the periwinkle/sunflower package anchor:
  0.5·`#297` + 0.25·`#338` + 0.25·`#332`, +0.02 Z nudge. Packages that declare the anchor still
  override it with their calibrated `offsetFW` (same positions as before).
- `forehead_right_hairline` — mirrored: 0.5·`#67` + 0.25·`#109` + 0.25·`#103`.
- `cranium_center` — **new** additive anchor `[0, 0.10, -0.35]` FW behind the nose. This is not a
  re-base: the pose origin and `head_center` are unchanged, so existing calibrated packages do not
  move. A future cranium-origin contract would be a separate, versioned change.

Mirror pairs used: `297 ↔ 67`, `338 ↔ 109`, `332 ↔ 103`, `#468` (subject-right iris) ↔ `#473`
(subject-left iris).

## 3. Per-anchor orientation and Z offset

`anchors.<name>` may now include two optional fields:

```json
{
  "my_point": {
    "landmarks": [ { "id": 332, "weight": 1.0 } ],
    "offsetFW": [0.0, 0.02, 0.0],
    "zOffsetFW": 0.05,
    "orientation": [0.0, 0.0, 0.70710678, 0.70710678]
  }
}
```

- `zOffsetFW` is a finite number added to `offsetFW.z`. Default `0`; existing definitions are
  placement-identical.
- `orientation` accepts the same forms as node `transform.rotation` (shared parser):
  a number (Z degrees), `[x, y, z]` Euler degrees, `[x, y, z, w]` quaternion (normalized), or
  `{"x": deg, "y": deg, "z": deg}`. `"rotation"` is accepted as an alias.
- `SceneEvaluator` composes the anchor orientation **outside** the node's own rotation
  (`q_anchor * q_node`) and adds `zOffsetFW` through the resolved anchor position. The anchor
  orientation therefore orients the attachment frame; the node's `transform.rotation` and animated
  rotation slots remain local to that frame.
- Invalid shapes, non-finite values, wrong array lengths and degenerate quaternions fail
  `PackageValidator` and `Compiler` with named errors.

## 4. Capability registry and DebugOverlay

`CapabilityRegistry` now advertises:

- `anchor.candideCenter@1`, `anchor.faceMeshCenter@1`,
  `anchor.leftEyeball@1`, `anchor.rightEyeball@1`,
  `anchor.leftForehead@1`, `anchor.rightForehead@1`,
  `anchor.foreheadHairline@1`, `anchor.craniumCenter@1`;
- `anchor.perAnchorOrientation@1` and `anchor.perAnchorZOffset@1`.

`DebugOverlay` exposes the new surface through `DEBUG_ANCHOR_NAMES` and
`lastProjectedDebugAnchorsPx`: the forehead pair, the promoted hairline pair, the eyeball pair,
Face Mesh Center, Candide Center and Cranium Center are resolved and projected whenever
`showResolvedAnchorMarkers` is enabled. Buffers are pre-allocated and iterated by index.

## 5. Tests

`Phase2AttachmentPointParityUnitTest` covers:

- the ordered 12-point table (unique, built-in, non-origin, documented side convention);
- eyebrow clearance for the forehead pair and the hairline pair (static and live, across yaw);
- eyeball anchors matching iris centres `#473`/`#468` across yaw −40°…+40° within a defined tolerance;
- Face Mesh Center against an independently computed 468-vertex centroid;
- Candide Center against the documented nose-bridge midpoint;
- `cranium_center` additive/rigid and `head_center` unchanged;
- per-anchor orientation and Z offset parsed and consumed by `SceneEvaluator`, with the
  `q_anchor * q_node` composition order;
- backward compatibility for anchors without the new fields;
- fail-closed validation/compilation of bad orientation and Z values;
- capability re-advertising and DebugOverlay projection of every new anchor.

The pre-Phase-2 built-in static values are asserted unchanged, and the Phase 0 synthetic allocation
test (`AnchorCorrectnessG1UnitTest`) stays green.

Focused result: **12 tests, 0 failures** (`Phase2AttachmentPointParityUnitTest`). The full-suite
regression run is the remaining gate before Phase 2 is marked complete.

## Acceptance criteria (audit Section 06, Phase 2)

| Criterion | Status |
|---|---|
| All 12 Snap attachment points resolve to a named anchor, with a written definition per anchor | Met — `SNAP_ATTACHMENT_POINT_ANCHORS` + §1 table; focused 12/12 |
| Eyeball anchors land within a defined tolerance of iris centres across ±40° yaw; forehead anchors clear the brow line | Met — focused 12/12 (tolerance 2e-3 FW / 0.02 FW clearance) |
| Zero per-frame allocation preserved | Met — resolver scratch buffers, index loops, pre-allocated DebugOverlay buffers; existing allocation test unchanged |
| Existing packages resolve to the same world position within tolerance; no calibration offset needed | Met — pre-Phase-2 static values assert unchanged; custom package anchors still take precedence |
| An unknown anchor still fails closed | Met — unchanged Phase 0 validation/compiler checks |

## Deliberate non-goals

- No cranium re-base and no change to the cheek-midpoint pose origin or `head_center`.
- No Candide mesh; Candide Center remains a labelled anatomical approximation.
- No multi-face `Face Index` or non-camera `Tracking Scope` (deferred by the audit's open decisions).
- No change to custom weighted-anchor resolution, the canonical fallback table, or the
  side-convention tests beyond adding new names.
- Device capture remains a release gate: JVM tests prove contracts and math, not GPU output.
