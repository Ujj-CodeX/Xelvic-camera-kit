# XACA Screen-Space Composition Authoring Contract (`compose.screenSpace@1`)

Normative authoring specification for manifest-driven screen-space composition in `xfilter/4` packages (implemented across SS-P1, SS-P2, and SS-P3).

## 1. Versioned Capabilities

| Capability | Purpose | Gate |
|---|---|---|
| `compose.screenSpace@1` | Enables `space: "screen"` with `composition` + `screenLayout` on `type: "sprite"` nodes. | Requires `schema: "xfilter/4"` and declaration in `requires.features` or `variants[].execution`. |
| `lifecycle.faceIndependent@1` | Enables opt-in `photo.noFacePolicy: "renderFaceIndependent"` on face-tracked packages. | Requires declaration in `requires.features`. |

Legacy capabilities remain unchanged and backward-compatible:
- `node.overlay@1`: display-only full-box overlay (`DISPLAY_ONLY`, `DISPLAY_AFTER_PRESENT`, `ALWAYS`, `mirrorPolicy: "never"`).
- `sprite.captureScreen@1` (`captureScreenRect`): static single-face pre-post capture canvas (`CAPTURE`, `PRE_POST`, `COVER` with `canvasAspect`).

---

## 2. Node Declaration (`type: "sprite"`, `space: "screen"`)

```json
{
  "id": "polaroid_frame",
  "type": "sprite",
  "space": "screen",
  "asset": "tex_frame",
  "material": "mat_frame",
  "renderOrder": 10,
  "visible": true,
  "opacity": 1.0,
  "composition": {
    "target": "capture",
    "stage": "postPost",
    "lifecycleScope": "always",
    "mirrorPolicy": "never"
  },
  "screenLayout": {
    "mode": "anchor",
    "anchor": "bottom_right",
    "safeArea": "inset",
    "size": {
      "width": 0.28,
      "height": 0.12,
      "units": "viewportMin",
      "preserveAspect": true
    },
    "offset": [-0.04, -0.04]
  }
}
```

### Strict Validation Rules (Fail-Closed in Kotlin & Python)
- Allowed ONLY on `schema: "xfilter/4"` manifests with `type: "sprite"`.
- Cannot combine with `captureScreenRect`, `anchor`, `parent`, `attachment`, `alignToCamera`, or `pivotPreset`.
- Must reference an existing `material` with `template: "unlit@1"`.
- Unknown keys in `composition`, `screenLayout`, `rect`, `size`, or `safeMargins` fail validation.
- `composition.target == "displayOnly"` cannot use `material.transfer` and cannot be selected solely by a non-scene `$rt:*` camera.

### `composition` Fields
| Field | Allowed Values | Default | Semantics |
|---|---|---|---|
| `target` | `"capture"` \| `"displayOnly"` | *(required)* | `"capture"` draws into `$scene` (Live, Video, Still); `"displayOnly"` draws only to the display overlay target (excluded from Video and Still). |
| `stage` | `"prePost"` \| `"postPost"` (for `capture`); `"displayAfterPresent"` (for `displayOnly`) | `"displayAfterPresent"` (for `displayOnly`) | `"prePost"` renders in Stage 5/6 before `POST_NODES`; `"postPost"` renders in Stage 7b (`CAPTURE_SCREEN_NODES`) strictly after `POST_NODES` and before `OVERLAY_NODES`. |
| `lifecycleScope` | `"always"` \| `"face"` | `"always"` | `"always"` renders with or without a face (including across lens switches); `"face"` follows face tracking fade/visibility. |
| `mirrorPolicy` | `"never"` \| `"matchCamera"` \| `"always"` | `"never"` | `"never"` keeps text/frames unmirrored on all cameras; `"matchCamera"` mirrors horizontally on front camera; `"always"` mirrors on all cameras. |

### `screenLayout` Modes
| `mode` | Required Fields | Optional Fields | Behavior |
|---|---|---|---|
| `"cover"` | — | `rect`, `canvasAspect`, `safeArea`, `safeMargins`, `flipH`, `flipV` | With `canvasAspect`: center-covers normalized authored canvas `[0..1]^2` onto viewport (exact superset of `captureScreenRect`). Without `canvasAspect`: fills target box and crops excess UVs using intrinsic asset aspect ratio. |
| `"contain"` | — | `rect`, `canvasAspect`, `safeArea`, `safeMargins`, `flipH`, `flipV` | Fits authored canvas or intrinsic asset aspect completely inside the safe box without clipping in any orientation. |
| `"stretch"` | `rect: { x, y, width, height }` | `safeArea`, `safeMargins`, `flipH`, `flipV` | Maps normalized `rect` directly onto the safe box independent of aspect ratio. |
| `"anchor"` | `anchor` (9 presets), `size: { width, height, units?, preserveAspect? }` | `offset: [dx, dy]`, `safeArea`, `safeMargins`, `flipH`, `flipV` | Pins to `top_left`..`bottom_right` inside the safe box using `units` (`viewportMin`, `viewportMax`, `viewportWidth`, `viewportHeight`, `safeMin`, `safeWidth`, `safeHeight`). |

---

## 3. Coexistence, Multi-Face & `ExecutionPlan` Binding

- `space: "screen"` nodes freely coexist with allow-listed `post` nodes (`colorGrade`, `lut`, `vignette`, `grain`, `blur`, `softFocus`, `sharpen`, `colorMatrix`, `skinSoften`, `bilateral`, `warp`, `depthFade`), `runtimeControls`, face-tracked nodes (`model`, `faceMesh`, `occluder`, `eyeColor`, `recolor`, face `sprite`), `behaviors`, `flipbook`, `particles`, and all 7 blend modes.
- Global screen-space nodes ALWAYS render **once per frame**, never per face, across single-face and multi-face preview, video, and still capture.
- In `variants[].execution`, bind required effects targeting screen-space sprites via `"compose.screenSpace@1"` or `"compose.screenSpace@1:asset=<assetId>"` (image/texture/mask assets only). Unused baseline assets are trimmed from `BoundExecutionClosure.requiredAssetIds`.

---

## 4. Still Capture & `photo.noFacePolicy`

- **Pure face-independent bound plans (`!requiresFaceTracking`)**: Still capture skips face inference completely (`usedFreshInference = false`) and renders global `post` + `CAPTURE` screen-space nodes directly into the saved photo.
- **Face-tracked bound plans with no face detected**:
  - `photo.noFacePolicy: "skipAllAndRetake"` *(default)*: preserves existing `NoFaceRetake` behavior.
  - `photo.noFacePolicy: "renderFaceIndependent"` *(opt-in; requires `lifecycle.faceIndependent@1`)*: renders `ALWAYS` screen-space + global `post` layers while hiding `FACE`-scoped nodes.
- **CPU Fallback Fidelity (`A08`)**: Display-only screen-space nodes are excluded from Capture fidelity checks. Required `CAPTURE` screen-space nodes must render faithfully with their declared asset and blend mode; missing assets, GPU-only post passes, or `facialTransfer` fail closed with `FailureCode.CONTRACT_FIDELITY_VIOLATION`.
