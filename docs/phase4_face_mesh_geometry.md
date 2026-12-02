# Phase 4 — Face Mesh geometry parity

Execution record for **Phase 4** of the *Geometry & Head Binding* audit
([`docs/geometry_head_binding_audit.html`](geometry_head_binding_audit.html), Section 06), built on
Phase 0–3.

Phase 4 is the audit's highest-risk phase because two of its items are **data** items, not code
items. This phase implements the geometry controls that the pinned 468-face-only topology can
actually support, and fails closed + reports the missing 468+skull+ears data rather than faking it.

## Implemented

### 1. Face / Eye / Eye Corner / Mouth part toggles

`FaceMeshParts` partitions the pinned 898-triangle index buffer into a **disjoint** four-part set
derived from `FaceRegions`:

| Part | Classification |
|---|---|
| Eye | at least two vertices on the left/right eye contour loops |
| Mouth | at least two vertices on the outer/inner lip loops |
| Eye Corner | exactly one vertex on an eye contour (the skin ring touching the eye) |
| Face | every remaining triangle |

`FaceMeshRenderer` uploads the original triangle order followed by the four grouped ranges once.
`render(partsMask)` draws the historical full range for `FACE_MESH_PARTS_ALL`, or one draw per
enabled part otherwise. The offscreen CPU fallback honors the same mask.

Manifest form:

```json
"parts": { "face": true, "eye": false, "eyeCorner": true, "mouth": false }
```

`geometry` is accepted as an alias; keys are case/separator-insensitive (`eye_corner`).

**Compatibility nuance:** a faceMesh node **without** a `parts`/`geometry` object keeps
`FACE_MESH_PARTS_ALL` (the historical full mesh), so existing packages render unchanged. When the
object is present, omitted keys default to Snap's **Face + Eye Corner** set.

### 2. External glTF Face Mesh

```json
"externalMesh": {
  "asset": "custom_face",
  "scale": 1.0,
  "uvSet": 0,
  "expressionMultiplier": 1.0
}
```

- The external mesh must have **exactly 468 vertices** (landmark *i* → vertex *i*). Other vertex
  counts fail configuration and fall back to the canonical mesh (recorded in renderer telemetry).
- `GlbLoader` now retains TEXCOORD_0..3; `uvSet` selects which set supplies the Face Mesh map UV
  (`Mesh Map UV (Texcoord0–3)`). UV set 0 falls back to the legacy TEXCOORD_0 slice.
- `scale` scales the landmark-driven positions uniformly about the face pose origin.
- `expressionMultiplier` scales the jawOpen/eyeBlink attenuation passed to the `faceTexture@1`
  shader (the engine's only expression-driven effect). This is documented as the Phase 4 meaning.
- The external mesh reuses the canonical protection weights for the shader's region-mask attribute.
- The still-photo EGL path uses the external mesh. The headless CPU fallback keeps the canonical
  mesh (documented limitation, same as before for external geometry).

### 3. Versioned topology

- `UvRegistry.TOPOLOGY_ID_FACE_ONLY` = `mediapipe_canonical_468_v1` (pinned/bundled; SHA verified).
- `UvRegistry.TOPOLOGY_ID_FACE_SKULL_EARS` = `mediapipe_canonical_468_skull_ears_v1` (reserved,
  distinct id for a future separate pinned SHA).
- `UvRegistry.EXTENDED_TOPOLOGY_AVAILABLE = false`. A `faceTexture@1` material requesting the
  extended `uvLayout` fails compilation with a data-prerequisite error.

### 4. Capabilities

Advertised: `faceMesh.geometryParts@1`, `faceMesh.externalMesh@1`, `faceMesh.externalScale@1`,
`faceMesh.meshMapUvSets@1`, `faceMesh.expressionMultiplier@1`.

## Reported data gap (not implemented)

**Skull and Ear geometry + UV1 are not implemented.** The audit requires new 468+skull+ears
topology data and a second UV set; no compatible asset exists in this repository. Enabling
`"skull": true` or `"ear": true` fails validation/compilation with a named
"extended 468+skull+ears topology … not bundled (Phase 4 data prerequisite)" error.
`CapabilityRegistry` deliberately does **not** advertise `faceMesh.skull@1`, `faceMesh.ear@1` or
`faceMesh.uv1@1`.

This is the audit's own "data prerequisite" boundary: authoring a Snap-compatible skull/ear mesh
and UV1 layout is a content task, not a renderer toggle.

## Tests

`Phase4FaceMeshGeometryUnitTest` covers:

- disjoint partition coverage/counts, grouped-range integrity, and draw plans for
  `FACE_MESH_PARTS_ALL` / Snap default;
- manifest defaults and explicit part toggles, `geometry` alias, skull/ear and unknown-part
  fail-closed behavior;
- external mesh field validation/compilation and fail-closed cases (unknown/image asset, bad scale,
  `uvSet` outside 0..3, negative expression multiplier);
- external mesh runtime configuration with a synthetic 468-vertex glTF mesh, UV set 2, external
  scale and expression multiplier telemetry, and rejection of 467-vertex/missing-UV meshes;
- topology id versioning and the unavailable extended topology;
- capability advertising (implemented controls only).

Existing `FaceMeshTextureStep8UnitTest`, `FaceMeshOccluderParityUnitTest` and the pass-order suites
remain the regression guard for UV0, protection masks and occluder parity.

## Acceptance criteria (audit Section 06, Phase 4)

| Criterion | Status |
|---|---|
| Each geometry toggle independently hides and shows its part; defaults match Snap | Met for Face/Eye/EyeCorner/Mouth; skull/ear are reported data gaps |
| Skull/ear geometry renders with UV1 textures and does not disturb UV0 face textures | **Not met — data prerequisite unavailable** (fails closed) |
| An external mesh maps to the face with a working Expression Multiplier; scale and UV-set selection are honoured | Met for 468-vertex external meshes (unit-tested; GPU capture outstanding) |
| Topology hashes are versioned and verified; legacy 468-only packages still compile and render | Versioned ids added; face-only SHA unchanged; legacy full-mesh default preserved |
| `FaceMeshTextureStep8UnitTest` and `FaceMeshOccluderParityUnitTest` remain green | Full-suite run pending |

## Deliberate non-goals

- No fabricated skull/ear topology or UV1 data.
- No change to the pinned 468 topology, the opacity-mask path, protection weights, or the
  Base64/SHA verification machinery.
- No external-mesh glTF skinning/morph targets (Phase 5).
- Device capture remains a release gate.
