# Xelvic Camera Kit — Beauty Package Authoring Contract (`xfilter/3`)

**Source Basis:** Extracted directly from the current Xelvic codebase (`PackageValidator.kt`, `CapabilityRegistry.kt`, `Compiler.kt`, `PackageInstaller.kt`, `PostRenderer.kt`, `RecolorPass.kt`, `RegionMaskPass.kt`, `FaceRegions.kt`, `FaceMeshRenderer.kt`, `UvRegistry.kt`, `PassGraph.kt`, `TierPolicy.kt`, `MultiFaceSupport.kt`, `StillPipeline.kt`, `OffscreenRenderer.kt`, `VideoRecorderPipeline.kt`, `CameraScreen.kt`, and bundled packages).  
**Scope:** Extraction only; no engine or package modifications.

---

## 1. Canonical `xfilter/3` Manifest Structure

`PackageValidator.validateManifest` (`PackageValidator.kt:67-111`) enforces a **fail-closed** top-level key allow-list for `"schema": "xfilter/3"`. Any unknown top-level key fails validation.

### Allowed Top-Level Keys (`NORMATIVE_XFILTER3_FIELDS`)

| Key | Required | Type | Purpose |
|---|---|---|---|
| `schema` | Yes | `string` | Must be `"xfilter/3"` (for canonical packages). |
| `id` | Yes | `string` | Unique non-empty package identifier. |
| `name` | No | `string` | Display name (defaults to `"Filter"`). |
| `version` | No | `string` | Package semantic version. |
| `description` | No | `string` | Human-readable description. |
| `preview` | No | `string \| object` | Thumbnail path (e.g. `"preview.jpg"` or `{"path":"preview.jpg","role":"thumbnail"}`). |
| `requires` | No | `object` | `runtime` (`<= 3`), `features` (validated against `CapabilityRegistry`), `faces`, optional `minTier`. |
| `assets` | No | `array<object>` | Declared files (`id`, `type`, `path`/`uri`, `sha256`, `bytes`). |
| `params` | No | `object` | User/runtime-bindable `"float"` or `"vec3"` parameters (`type`, `default`, optional `min`/`max`). |
| `anchors` | No | `object` | Custom landmark anchors (`landmarks` in `0..477`, `offsetFW`, `zOffsetFW`, `orientation`/`rotation`). |
| `materials` | No | `object` | Material definitions (`unlit@1`, `lambert@1`, `pbr@1`, `faceTexture@1`, `occluder@1`). |
| `lighting` | No | `object` | Scene lighting configuration for 3D materials. |
| `nodes` | No | `array<object>` | Scene/post/recolor/faceMesh/overlay/model/sprite/occluder/group nodes (max `64` — the scene evaluator's capacity). |
| `passes` | No | `array<object>` | Optional custom `PassGraph` replacing the canonical 9-stage graph. |
| `masks` | No | `object` | Custom composable mask AST definitions merged onto `RegionMaskPass.BUILTIN_MASKS`. |
| `signals` | No | `object` | Expression VM signal definitions (max `64`, max `512` chars each, cycle-checked). |
| `behaviors` | No | `array<object>` | `clip`, `map`, `trigger`, `spring` behaviors (max `64`). |
| `lifecycle` | No | `object` | `faceLost` (`holdMs`, `fadeMs`, `fadeCurve`, `afterFade`) and `reacquire` (`cancelFade`, `easeInMs`, `preserveState`, `replayStartOn`). |
| `tiers` | No | `object \| array` | Quality tier overrides for `"A"`, `"B"`, `"C"`. |
| `minTier` | No | `string` | Minimum allowed tier floor (`"A"`, `"B"`, or `"C"`). |
| `photo` | No | `object` | Still photo determinism (`clips`, `triggers`, `timeSec`, `seed`, `deterministic`). |
| `budgets` | No | `object` | The author's own content ceilings. Every key is optional and independently optional; see §1.1. |
| `compatibility` | No | `object` | `maxFaces`, `faceIndex`, `blendshapes`. |
| `renderGraph` | No | `object` | Optional multi-layer / render-target / camera / MSAA / TAA / OIT / depth graph (`render.layers@1`, etc.). |

### 1.1 `budgets` — the author's content contract

A declaration is a **promise about the package's own content**, checked against what the package
actually contains. It is never a substitute for an engine cap, and it can only ever add a failure:
declaring nothing is never safer than declaring correctly.

| Key | Type | Range | Checked against |
|---|---|---|---|
| `maxNodes` | integer | `1..64` | the manifest's node count |
| `maxBehaviors` | integer | `1..64` | the behavior count |
| `maxPackageBytes` | integer | `1..52428800` | **the whole package directory** (see below) |
| `maxTextureDim` | integer | `1..2048` | the longest edge of each declared image asset |
| `maxTriangles` | integer | `0..100000` | distinct mesh assets, each counted once |
| `maxSkinnedTriangles` | integer | `0..60000` | the subset drawn by primitives with `JOINTS_0` |
| `maxDrawCalls` | integer | `>= 0` | a derived estimate (advisory) |
| `maxTargets` | integer | `1..8` | declared render targets |
| `maxRenderTargetBytes` | integer | `0..134217728` | the engine's render-target model at the reference viewport |
| `maxFrameMsP95` | number | `> 0` | runtime policy, lower-bounded, never an install gate |
| `maxActivationMs` | number | `> 0` | **declared only** — no measurement exists yet |

Three rules worth knowing before writing a declaration:

- **`maxPackageBytes` measures the directory, not the declared assets.** Every regular file under
  the package root counts, each physical file once. A source texture or README left in the folder
  ships, so it counts. Declaring nothing applies an **8 MB default** that only warns; declaring a
  ceiling turns the same measurement into an error. This is not the 50 MB archive-safety guard,
  which no declaration can relax.
- **`maxTriangles` counts geometry, not draws.** Each distinct mesh file is counted once — three LOD
  files are three assets, because all three are uploaded; one asset reused by eight nodes is one
  asset. A Draco or other extension-dependent mesh is rejected outright rather than counted.
- **An out-of-range or above-cap declaration is always an error**, even when the content is tiny:
  the manifest asked for something the engine cannot honour. An unknown nested key fails closed on
  `xfilter/3` and warns (then is ignored) on a legacy schema.

---

## 2. Complete Existing Beauty & Reference Manifests

### 2.1 `no_makeup_beauty/manifest.json`
Path: `xelvic/app/src/main/assets/filters/no_makeup_beauty/manifest.json`

```json
{
  "schema": "xfilter/3",
  "id": "no_makeup_beauty",
  "name": "No Makeup Beauty",
  "version": "1.0.0",
  "description": "Natural beauty enhancement with masked skin smoothing, pore-detail preservation, restrained soft focus, subtle face shaping and a gentle warm grade. No decorative makeup assets or external LUT required.",
  "preview": "preview.jpg",
  "requires": {
    "runtime": 3,
    "features": [
      "runtime@3",
      "node.post@1",
      "post.warp@1",
      "post.bilateral@1",
      "post.softFocus@1",
      "post.colorGrade@1",
      "post.vignette@1",
      "behavior.map@1"
    ]
  },
  "assets": [
    {
      "id": "preview_thumb",
      "type": "image",
      "uri": "preview.jpg",
      "sha256": "cef54ba284ffa15ddd6b34ceffefcfc6d9fecf2a87f1fce359d5a237dca81757",
      "bytes": 46566
    }
  ],
  "compatibility": {
    "maxFaces": 1,
    "faceIndex": 0,
    "blendshapes": []
  },
  "params": {
    "smoothStrength": { "type": "float", "default": 0.48, "min": 0.0, "max": 1.0 },
    "poreDetail": { "type": "float", "default": 0.76, "min": 0.0, "max": 1.0 },
    "softGlow": { "type": "float", "default": 0.22, "min": 0.0, "max": 1.0 },
    "jawSlimming": { "type": "float", "default": 0.12, "min": 0.0, "max": 1.0 },
    "eyeBig": { "type": "float", "default": 0.08, "min": 0.0, "max": 1.0 },
    "noseSlimming": { "type": "float", "default": 0.06, "min": 0.0, "max": 1.0 },
    "chinVLine": { "type": "float", "default": 0.08, "min": -1.0, "max": 1.0 },
    "goldenWarmth": { "type": "float", "default": 0.1, "min": -1.0, "max": 1.0 }
  },
  "nodes": [
    {
      "id": "face_subtle_morph",
      "type": "post",
      "effect": "warp",
      "params": {
        "jawSlim": "$jawSlimming",
        "eyeEnlarge": "$eyeBig",
        "noseSlim": "$noseSlimming",
        "chinVLine": "$chinVLine",
        "radiusFW": 0.42,
        "intensity": 0.72
      },
      "opacity": 1.0,
      "renderOrder": 90
    },
    {
      "id": "skin_bilateral_smooth",
      "type": "post",
      "effect": "bilateral",
      "mask": "$mask:skin",
      "params": {
        "amount": "$smoothStrength",
        "radius": 3.0,
        "edgePreserve": 0.82,
        "detailPreserve": "$poreDetail",
        "intensity": 0.9
      },
      "opacity": 1.0,
      "renderOrder": 100
    },
    {
      "id": "dreamy_soft_focus",
      "type": "post",
      "effect": "softFocus",
      "params": {
        "amount": "$softGlow",
        "radius": 3.5,
        "threshold": 0.64,
        "warmth": 0.06,
        "intensity": 0.72
      },
      "opacity": 1.0,
      "renderOrder": 110
    },
    {
      "id": "natural_warm_grade",
      "type": "post",
      "effect": "colorGrade",
      "params": {
        "warmth": "$goldenWarmth",
        "contrast": 1.02,
        "saturation": 1.02,
        "exposure": 0.02,
        "tint": 0.0,
        "intensity": 0.9
      },
      "opacity": 1.0,
      "renderOrder": 120
    },
    {
      "id": "portrait_vignette",
      "type": "post",
      "effect": "vignette",
      "params": {
        "radius": 0.92,
        "softness": 0.72,
        "amount": 0.08,
        "intensity": 0.65
      },
      "opacity": 1.0,
      "renderOrder": 130
    }
  ],
  "behaviors": [
    {
      "id": "fade_beauty_with_face",
      "type": "map",
      "input": "face.fade",
      "inputRange": [0.0, 1.0],
      "outputRange": [0.0, 1.0],
      "writes": [
        { "path": "face_subtle_morph.opacity", "mode": "multiply" },
        { "path": "skin_bilateral_smooth.opacity", "mode": "multiply" },
        { "path": "dreamy_soft_focus.opacity", "mode": "multiply" }
      ]
    }
  ],
  "tiers": {
    "A": {},
    "B": {
      "paramOverrides": {
        "post:skin_bilateral_smooth.radius": 2.0,
        "post:dreamy_soft_focus.amount": 0.14
      }
    },
    "C": {
      "hideNodes": ["face_subtle_morph", "skin_bilateral_smooth"],
      "paramOverrides": {
        "post:dreamy_soft_focus.amount": 0.1,
        "post:portrait_vignette.amount": 0.05
      }
    }
  },
  "photo": { "deterministic": true, "timeSec": 0.5, "seed": 42 },
  "budgets": { "maxNodes": 8, "maxBehaviors": 4, "maxPackageBytes": 65536 }
}
```

### 2.2 `light_lens/manifest.json`
Path: `xelvic/app/src/main/assets/filters/light_lens/manifest.json`

Adds `pixel.recolor@1` (`type: "recolor"`) for `$mask:lips` and `$mask:cheeks` alongside `warp`, `bilateral`, `softFocus`, `colorGrade`, and `vignette`.

```json
{
  "schema": "xfilter/3",
  "id": "light_lens",
  "name": "Light Lens",
  "version": "1.0.0",
  "description": "Natural light beauty look with restrained skin smoothing, pore preservation, soft highlight glow, subtle pink lip and cheek tint, gentle warm-neutral grading and minimal face shaping.",
  "preview": "preview.jpg",
  "requires": {
    "runtime": 3,
    "features": [
      "runtime@3",
      "node.post@1",
      "post.warp@1",
      "post.bilateral@1",
      "post.softFocus@1",
      "post.colorGrade@1",
      "post.vignette@1",
      "pixel.recolor@1",
      "behavior.map@1"
    ]
  },
  "assets": [
    {
      "id": "preview_thumb",
      "type": "image",
      "uri": "preview.jpg",
      "sha256": "13ed85fb9904e38a516d0c24c9257e059496b9a6487f219966734fd8a216221b",
      "bytes": 34365
    }
  ],
  "params": {
    "smoothStrength": { "type": "float", "default": 0.42, "min": 0.0, "max": 1.0 },
    "poreDetail": { "type": "float", "default": 0.84, "min": 0.0, "max": 1.0 },
    "softGlow": { "type": "float", "default": 0.18, "min": 0.0, "max": 1.0 },
    "jawSlimming": { "type": "float", "default": 0.08, "min": 0.0, "max": 1.0 },
    "eyeBig": { "type": "float", "default": 0.05, "min": 0.0, "max": 1.0 },
    "noseSlimming": { "type": "float", "default": 0.04, "min": 0.0, "max": 1.0 },
    "goldenWarmth": { "type": "float", "default": 0.045, "min": -1.0, "max": 1.0 },
    "lipTintStrength": { "type": "float", "default": 0.12, "min": 0.0, "max": 1.0 },
    "cheekTintStrength": { "type": "float", "default": 0.075, "min": 0.0, "max": 1.0 }
  },
  "nodes": [
    {
      "id": "face_subtle_morph",
      "type": "post",
      "effect": "warp",
      "params": {
        "jawSlim": "$jawSlimming",
        "eyeEnlarge": "$eyeBig",
        "noseSlim": "$noseSlimming",
        "chinVLine": 0.05,
        "radiusFW": 0.4,
        "intensity": 0.55
      },
      "renderOrder": 90
    },
    {
      "id": "skin_bilateral_smooth",
      "type": "post",
      "effect": "bilateral",
      "mask": "$mask:skin",
      "params": {
        "amount": "$smoothStrength",
        "radius": 2.6,
        "edgePreserve": 0.9,
        "detailPreserve": "$poreDetail",
        "intensity": 1.0
      },
      "renderOrder": 100
    },
    {
      "id": "natural_lip_tint",
      "type": "recolor",
      "effect": "recolor",
      "mask": "$mask:lips",
      "params": {
        "color": "#B96F7B",
        "strength": "$lipTintStrength",
        "luminancePreserve": 0.96,
        "intensity": 1.0
      },
      "renderOrder": 105
    },
    {
      "id": "soft_cheek_blush",
      "type": "recolor",
      "effect": "recolor",
      "mask": "$mask:cheeks",
      "params": {
        "color": "#C98288",
        "strength": "$cheekTintStrength",
        "luminancePreserve": 0.94,
        "intensity": 1.0
      },
      "renderOrder": 106
    },
    {
      "id": "light_soft_focus",
      "type": "post",
      "effect": "softFocus",
      "params": {
        "amount": "$softGlow",
        "radius": 3.2,
        "threshold": 0.7,
        "warmth": 0.025,
        "intensity": 0.38
      },
      "renderOrder": 110
    },
    {
      "id": "light_tone_grade",
      "type": "post",
      "effect": "colorGrade",
      "params": {
        "warmth": "$goldenWarmth",
        "contrast": 1.025,
        "saturation": 1.025,
        "exposure": 0.035,
        "tint": 0.015,
        "intensity": 1.0
      },
      "renderOrder": 120
    },
    {
      "id": "portrait_vignette",
      "type": "post",
      "effect": "vignette",
      "params": {
        "radius": 1.05,
        "softness": 0.72,
        "amount": 0.055,
        "intensity": 0.3
      },
      "renderOrder": 130
    }
  ],
  "behaviors": [
    {
      "id": "fade_light_look_with_face",
      "type": "map",
      "input": "face.fade",
      "inputRange": [0.0, 1.0],
      "outputRange": [0.0, 1.0],
      "writes": [
        { "path": "face_subtle_morph.opacity", "mode": "multiply" },
        { "path": "skin_bilateral_smooth.opacity", "mode": "multiply" },
        { "path": "natural_lip_tint.opacity", "mode": "multiply" },
        { "path": "soft_cheek_blush.opacity", "mode": "multiply" },
        { "path": "light_soft_focus.opacity", "mode": "multiply" }
      ]
    }
  ],
  "tiers": {
    "A": { "paramOverrides": {} },
    "B": {
      "paramOverrides": {
        "post:skin_bilateral_smooth.radius": 1.9,
        "post:light_soft_focus.amount": 0.12
      }
    },
    "C": {
      "hideNodes": ["face_subtle_morph", "skin_bilateral_smooth"],
      "paramOverrides": {
        "post:light_soft_focus.amount": 0.08,
        "post:portrait_vignette.amount": 0.035
      }
    }
  },
  "compatibility": { "maxFaces": 1, "faceIndex": 0, "blendshapes": [] },
  "photo": { "deterministic": true, "timeSec": 0.5, "seed": 42 },
  "budgets": { "maxNodes": 8, "maxBehaviors": 2, "maxPackageBytes": 65536 }
}
```

### 2.3 `ref_beauty/manifest.json`
Path: `xelvic/app/src/main/assets/filters/ref_beauty/manifest.json`

Demonstrates the array-form `"tiers"` and `"skinSoften"` alias (`tiers` as array with `hide: ["node:..."]`).

```json
{
  "schema": "xfilter/3",
  "id": "ref_beauty",
  "name": "Soft Beauty & Warm Grade",
  "version": "1.0.0",
  "description": "Reference post-processing beauty filter with bilateral skin softening and warm color grading",
  "requires": {
    "runtime": 3,
    "features": ["node.post@1", "post.skinSoften@1", "post.colorGrade@1"],
    "faces": 1
  },
  "params": {
    "softenAmount": { "type": "float", "default": 0.45, "min": 0.0, "max": 1.0 },
    "warmth": { "type": "float", "default": 0.18, "min": -1.0, "max": 1.0 }
  },
  "nodes": [
    {
      "id": "beauty_skin_soften",
      "type": "post",
      "effect": "skinSoften",
      "mask": "$mask:skin",
      "params": { "amount": "$softenAmount", "radius": 2.5, "detailPreserve": 0.65, "intensity": 1.0 },
      "renderOrder": 100
    },
    {
      "id": "beauty_warm_grade",
      "type": "post",
      "effect": "colorGrade",
      "params": { "warmth": "$warmth", "contrast": 1.05, "saturation": 1.04, "brightness": 0.02, "intensity": 1.0 },
      "renderOrder": 101
    }
  ],
  "tiers": [
    { "id": "A", "textureMaxSize": 1024 },
    { "id": "B", "textureMaxSize": 512 },
    { "id": "C", "textureMaxSize": 256, "hide": ["node:beauty_skin_soften"] }
  ],
  "photo": { "clips": "settle", "triggers": "disarmed", "timeSec": 0.0 },
  "preview": { "path": "preview.jpg", "role": "thumbnail" },
  "assets": []
}
```

---

## 3. Supported Beauty, Makeup, Tone & Post Primitives

### 3.1 `node.post@1` Effects (`PostRenderer.kt:70-179`)

All `post` nodes are validated by `PostRenderer.validatePostNode` (`PostRenderer.kt:233-345`). Unknown effect names, unknown parameter keys, out-of-range literals/param bounds, and forbidden shader fields (`shader`, `glsl`, `vertexShader`, `fragmentShader`, `code`, `source`, `script`, `program`) fail closed.

Allowed `post` node fields (`ALLOWED_POST_NODE_FIELDS`, `PostRenderer.kt:185-190`):  
`id`, `type`, `effect`, `params`, `visible`, `opacity`, `renderOrder`, `tags`, `parent`, `mask`, `region`, `asset`, `lut`, `map`, `layer`.

#### Skin Smoothing & Bilateral Filtering
| Effect (`effect`) | Capability | Parameter | Default | Range `[min, max]` | Notes |
|---|---|---|---|---|---|
| `skinSoften` / `bilateral` | `post.skinSoften@1` / `post.bilateral@1` | `amount` | `0.35` | `[0.0, 1.0]` | Half-res (`0.5x` `RtPool`) edge-preserving bilateral smooth gated by `$mask:skin` (or node `mask`/`region`). |
| | | `radius` | `2.0` | `[0.0, 12.0]` | Spatial kernel radius. |
| | | `edgePreserve` | `0.7` | `[0.0, 1.0]` | Luminance/edge preservation threshold. |
| | | `detailPreserve` | `0.25` | `[0.0, 1.0]` | High-frequency pore detail re-injection. |
| | | `intensity` | `1.0` | `[0.0, 1.0]` | Overall pass multiplier. |

#### Highlights & Soft Focus
| Effect (`effect`) | Capability | Parameter | Default | Range `[min, max]` | Notes |
|---|---|---|---|---|---|
| `softFocus` | `post.softFocus@1` | `amount` | `0.35` | `[0.0, 1.0]` | Quarter-res (`0.25x` `RtPool`) Kawase highlight halation + screen/softLight bloom. |
| | | `radius` | `4.0` | `[0.0, 16.0]` | Bloom spread radius. |
| | | `threshold` | `0.55` | `[0.0, 1.0]` | Highlight extraction threshold. |
| | | `warmth` | `0.0` | `[-1.0, 1.0]` | Warm tint on bloomed highlights. |
| | | `intensity` | `1.0` | `[0.0, 1.0]` | Overall pass multiplier. |

#### Tone Correction, LUT, Sharpen, Blur, Grain, Vignette, DepthFade
| Effect (`effect`) | Capability | Parameter | Default | Range `[min, max]` | Notes |
|---|---|---|---|---|---|
| `colorGrade` | `post.colorGrade@1` | `warmth` | `0.0` | `[-1.0, 1.0]` | |
| | | `tint` | `0.0` | `[-1.0, 1.0]` | |
| | | `contrast` | `1.0` | `[0.5, 2.0]` | |
| | | `saturation` | `1.0` | `[0.0, 2.0]` | |
| | | `exposure` | `0.0` | `[-1.0, 1.0]` | |
| | | `brightness` | `0.0` | `[-1.0, 1.0]` | |
| | | `intensity` | `1.0` | `[0.0, 1.0]` | |
| `colorMatrix` | `post.colorMatrix@1` | `brightness` | `0.0` | `[-1.0, 1.0]` | |
| | | `contrast` | `1.0` | `[0.0, 2.0]` | |
| | | `saturation` | `1.0` | `[0.0, 2.0]` | |
| | | `hue` | `0.0` | `[-180.0, 180.0]` | |
| | | `temperature` | `0.0` | `[-1.0, 1.0]` | |
| | | `tint` | `0.0` | `[-1.0, 1.0]` | |
| | | `sepia` | `0.0` | `[0.0, 1.0]` | |
| | | `bw` | `0.0` | `[0.0, 1.0]` | |
| | | `intensity` | `1.0` | `[0.0, 1.0]` | |
| `lut` | `post.lut@1` | `amount` | `1.0` | `[0.0, 1.0]` | Also requires `asset` / `lut` / `map` asset ID (type `"lut"` or `"texture"`). |
| | | `gridSize` | `64.0` | `[4.0, 64.0]` | |
| | | `intensity` | `1.0` | `[0.0, 1.0]` | |
| `blur` | `post.blur@1` | `radius` | `1.5` | `[0.0, 8.0]` | Bounded 9-tap blur. |
| | | `amount` | `0.5` | `[0.0, 1.0]` | |
| | | `intensity` | `1.0` | `[0.0, 1.0]` | |
| `sharpen` | `post.sharpen@1` | `amount` | `0.35` | `[0.0, 1.0]` | |
| | | `radius` | `1.0` | `[0.0, 4.0]` | |
| | | `threshold` | `0.02` | `[0.0, 1.0]` | |
| | | `intensity` | `1.0` | `[0.0, 1.0]` | |
| `grain` | `post.grain@1` | `amount` | `0.15` | `[0.0, 1.0]` | |
| | | `size` | `1.0` | `[0.25, 8.0]` | |
| | | `seed` | `0.0` | `[-10000.0, 10000.0]` | Deterministic via `DeterministicFrameContext`. |
| | | `lumaWeight` | `0.75` | `[0.0, 1.0]` | |
| | | `speed` | `24.0` | `[0.0, 120.0]` | |
| | | `intensity` | `1.0` | `[0.0, 1.0]` | |
| `vignette` | `post.vignette@1` | `radius` | `0.75` | `[0.0, 2.0]` | |
| | | `softness` | `0.45` | `[0.01, 2.0]` | |
| | | `amount` | `0.40` | `[0.0, 1.0]` | |
| | | `intensity` | `1.0` | `[0.0, 1.0]` | |
| `depthFade` | `post.depthFade@1` | `near` | `0.0` | `[0.0, 1.0]` | Requires `renderGraph.renderTargets` `$scene` with `depthTexture: true`. |
| | | `far` | `1.0` | `[0.01, 1.0]` | |
| | | `amount` | `0.6` | `[0.0, 1.0]` | |
| | | `intensity` | `1.0` | `[0.0, 1.0]` | |

### 3.2 Blush, Lip Tint, Teeth/Sclera, & Iris (`recolor` / `eyeColor` / `pass.recolor@1`)

Handled by `RecolorPass` (`RecolorPass.kt:40-58, 890-962`) in Stage 2 (`CAMERA_PIXEL_PASSES`):
- **Node types:** `"recolor"` (`pixel.recolor@1` / `material.recolor@1`) or `"eyeColor"` (`node.eyeColor@1`).
- **Regional targeting:** Set via node `"mask"` or `"region"` (e.g., `"$mask:lips"` for lip tint, `"$mask:cheeks"` for blush, `"$mask:iris"` for eye color, `"$mask:teeth"` for teeth whitening, `"$mask:sclera"` for sclera brightening). Defaults to `"iris"` if omitted.
- **Supported Parameters (`RecolorPass.kt:905-940`):**
  - `color`: Hex string (e.g. `"#B96F7B"`) or RGB array `[r, g, b]` in `0..1`, or individual `colorR` / `colorG` / `colorB` floats (defaults `[0.22, 0.58, 0.88]`).
  - `strength` (alias `opacity`): `float`, default `0.55`, **clamped to `[0.0, 0.70]`** (`MAX_DEFAULT_STRENGTH = 0.70f`).
  - `intensity`: `float`, default `1.0`, clamped `[0.0, 1.0]`.
  - `preserveLuminance` (alias `luminancePreserve` in `Compiler.kt:636`): `float`, default `0.85`, clamped `[0.0, 1.0]`.
  - `glareLowLuma`: `float`, default `0.78`, clamped `[0.4, 0.98]` (protects corneal/specular highlights).
  - `glareHighLuma`: `float`, default `0.92`, clamped `[glareLow + 0.02, 1.0]`.
  - `featherPx`: `float`, default `2.0`, clamped `[0.5, 12.0]`.
  - `desaturateYellow`: `float`, default `0.65`, clamped `[0.0, 1.0]` (used for teeth/sclera modes).
  - `minCavityLuma`: `float`, default `0.22` (teeth) / `0.16` (sclera), clamped `[0.02, 0.85]`.
- **Automatic Blendshape Gating (`Compiler.kt:1405-1416`, `RecolorPass.kt:920-962`):**
  - Iris/sclera masks automatically request `eyeBlinkLeft` & `eyeBlinkRight` and attenuate by `1 - eyeBlink`.
  - `$mask:teeth` automatically requests `jawOpen` and gates by mouth opening (`mouthOpenW`).

### 3.3 Face-Mesh Makeup / Face Paint (`node.faceMesh@1` + `faceTexture@1`)

For textured makeup (blush, contour, highlighter, freckles, face paint) mapped onto the 468-vertex canonical face mesh (`Compiler.kt:158-188`, `PackageValidator.kt:252-268, 401-486`):
- **Material template:** `"faceTexture@1"`
  - `params.map` (**required**): Declared `texture`/`image` asset ID.
  - `params.mask` (optional): Declared `mask` asset ID.
  - `params.uvLayout` (optional, default `"mediapipe_canonical_468_v1"`): Must be in `SUPPORTED_UV_LAYOUT_IDS`.
  - `params.opacity`: `[0.0, 1.0]`, default `1.0`.
  - `params.protectEyes`: `boolean`, default `true`.
  - `params.protectLips`: `boolean`, default `true`.
  - `params.protectMouthInterior`: `boolean`, default `true`.
  - `blend`: `"alpha"`, `"opaque"`, `"additive"`, `"multiply"`, `"screen"`, `"overlay"`, `"softLight"`.
  - `doubleSided` (default `true`), `depthTest` (default `true`), `depthWrite` (default `false`), `cull` (default `false`).
- **Node (`type: "faceMesh"`):**
  - Requires `"material"` pointing to a `"faceTexture@1"` material.
  - Optional `"region"`: `"full"`, `"face_oval"`, `"cheeks"`, `"forehead"`, `"eyes_and_lips_protected"`, or a declared asset ID.
  - Optional `"parts"` / `"geometry"`: boolean toggles for `"face"`, `"eye"`, `"eyeCorner"` (`"eye_corner"`), `"mouth"`. (`"skull": true` and `"ear": true` **fail validation** because the 468+skull+ears topology is not bundled.)
  - Optional `"externalMesh"`: `{ "asset": "<glb_id>", "scale": >0, "uvSet": 0..3, "expressionMultiplier": >=0 }`.

### 3.4 Blemish Suppression
- **No dedicated blemish-removal / spot-healing / acne-inpainting primitive exists.**
- Skin texture evening is achieved only via `post.bilateral@1` / `post.skinSoften@1` (with `detailPreserve` for pore retention) + optional `post.softFocus@1`.

---

## 4. Facial Deformation / Warp Primitives (`post.warp@1`)

Supported via `type: "post", effect: "warp"` (or `pass.warp@1`), implemented in `PostRenderer.kt:116-123, 451-674`:

| Parameter | Default | Range `[min, max]` | Landmark Anchors (1-Euro Smoothed) | Mechanics & Caps |
|---|---|---|---|---|
| `jawSlim` | `0.0` | `[0.0, 1.0]` | Left jaw `#172`, right jaw `#397` -> midline (`#234`, `#454`, `#6`) | Pulls lower jaw inward toward midline; max shift `faceWidthUv * 0.06 * jawSlim` + slight upward lift (`0.18 * maxJawShift`). Radius `max(0.03, faceWidthUv * radiusFW * 0.85)`. |
| `eyeEnlarge` | `0.0` | `[0.0, 1.0]` | Left eye `#33, #133, #159, #145`; Right eye `#263, #362, #386, #374` | Radial outward expansion around each eye centroid; max expand `0.08 * eyeEnlarge` inside `eyeRadius = max(0.025, faceWidthUv * 0.22)`. |
| **`noseSlim`** | `0.0` | `[0.0, 1.0]` | Left ala `#129`, right ala `#358`, nose tip `#4` | **Pulls left/right nasal alar wings (`#129`, `#358`) horizontally toward nose tip (`#4`)** inside `noseRadius = max(0.02, faceWidthUv * 0.20)`. Max shift: **`faceWidthUv * 0.045 * noseSlim`**. |
| `chinVLine` | `0.0` | `[-1.0, 1.0]` | Chin tip `#152`, `faceCenterU` | Vertical/inward taper around chin tip inside `chinRadius = max(0.03, faceWidthUv * 0.28)`. |
| `radiusFW` | `0.40` | `[0.05, 1.0]` | — | Scales `jawSlim` influence radius. |
| `intensity` | `1.0` | `[0.0, 1.0]` | — | Overall warp multiplier (also multiplied by `faceState.fadeWeight`). |

- **Boundary Guarantee (`PostRenderer.kt:573-582`):** Displacement is strictly `0.0` outside the elliptical `face_oval` envelope (`ovalDistSq >= 1.0`, feathered by `smoothstep(0.72, 1.0, ovalDist)`), preventing background distortion.
- **Note on Nose Reshaping:** Only `noseSlim` (horizontal alar-wing pinch toward `#4`) is supported. Nose bridge narrowing, nose length/tip lift, nostril rotation, or 3D nose-geometry morphing are **not** supported by `post.warp@1`.

---

## 5. Regional Masks, Landmark Bindings & Render-Pass Ordering

### 5.1 Built-in Regional Masks (`RegionMaskPass.BUILTIN_MASKS`, `RegionMaskPass.kt:126-233`)
Reference in nodes/passes as `"$mask:<id>"`:
- `"skin"`: `face_oval - (left_eye ∪ right_eye) - lips_outer - (left_eyebrow ∪ right_eyebrow)` (with `face_oval` cranial forehead extension `+0.22 * faceHeight` above `#10` up to hairline).
- `"eyes"`: `left_eye ∪ right_eye`
- `"mouth"`: `mouth_inner`
- `"lips"`: `lips_outer - mouth_inner`
- `"iris"`: `(right_iris ∩ right_eye) ∪ (left_iris ∩ left_eye)`
- `"right_iris"`, `"left_iris"`
- `"cheeks"`: `right_cheek ∪ left_cheek`
- `"sclera"`: `(left_eye ∪ right_eye) - iris(1.05x)`
- `"teeth"`: `mouth_inner ∩ luminanceKey($camera, minLuma=0.28, maxLuma=0.98, feather=0.08)`
- `"nose_bridge"`, `"face_oval"`

### 5.2 Custom `"masks"` Block & Named Landmark Loops
Manifest `"masks"` (`RegionMaskPass.kt:239-342`) supports composing ASTs over `FaceRegions.NAMED_LOOPS` (`face_oval`, `right_eye`, `left_eye`, `lips_outer`, `lips_inner`/`mouth_inner`, `right_eyebrow`, `left_eyebrow`, `right_iris`, `left_iris`, `nose_bridge`, `right_cheek`, `left_cheek`):
- Producers: `landmarkLoop` (`region`, `feather`), `irisCircle` (`side`: `"left"`/`"right"`, `radiusScale`, `feather`), `textureMask` (`asset`), `luminanceKey` (`source`, `minLuma`, `maxLuma`, `feather`).
- Algebra operators: `union` (`a`, `b`), `intersect` (`a`, `b`), `subtract` (`a`, `b`), `feather` (`input`, `radius`), `invert` (`input`).

### 5.3 Canonical 9-Stage Render-Pass Ordering (`RenderGraph.kt:15-24, 309-822`)
When `"passes"` is omitted, `RenderGraph` executes:
1. `CAMERA_FRAME` — Live camera background (`PATH:B`) or transparent clear (`PATH:A`).
2. `CAMERA_PIXEL_PASSES` — `faceMesh` paint, `recolor`, `eyeColor` (sorted by `renderOrder`, before occluders/3D).
3. `CLEAR_DEPTH`
4. `OCCLUDERS` — Depth-only `occluder` nodes (`faceMesh`, `ellipsoid`, `box`, `noseBridge`, `customMesh`).
5. `OPAQUE_NODES` — `blend == "opaque"` 3D/2D nodes.
6. `TRANSPARENT_NODES` — Alpha/blended 3D/2D nodes sorted by `renderOrder`, then depth.
7. `POST_NODES` — `node.type == "post"` sorted by `renderOrder` (`warp`, `bilateral`/`skinSoften`, `softFocus`, `colorGrade`, `colorMatrix`, `lut`, `blur`, `sharpen`, `grain`, `vignette`, `depthFade`).
8. `OVERLAY_NODES` — Screen-space `overlay` nodes sorted by `renderOrder`.
9. `FINAL_OUTPUT` — Present to screen / `VideoRecorderPipeline`.

---

## 6. Texture Assets, Dimensions, UV Conventions & Asset Validation

- **Supported Image Formats:** `.png` (magic `89 50 4E 47`) and `.jpg`/`.jpeg` (magic `FF D8 FF`) (`PackageValidator.kt:1745-1778`).
- **Texture Dimensions & Caps:**
  - Global ceiling: `PackageValidator.MAX_TEXTURE_DIMENSION = 2048` (`PackageValidator.kt:52`).
  - Default tier caps: Tier A = `1024`, Tier B = `512`, Tier C = `256` (`TierPolicy.kt:55-59`).
  - 2D LUTs (`post.lut@1`): `gridSize` in `4..64` (standard `512x512` 8x8 tile layout for `64^3` LUT; `PostRenderer.kt:142-145, 1524-1539`).
- **UV Conventions (`UvRegistry.kt:30-91`):**
  - Supported `uvLayout` IDs: `"mediapipe_canonical_468_v1"` (canonical default), `"canonical_468_v1"`, `"mediapipe_468_v1"`, `"default"`.
  - Topology: `468` vertices, `898` triangles (`2694` `uint16` indices), pinned to `face_landmarker.task` (`PINNED_MODEL_SHA256`).
  - **Rejected:** Legacy OBJ UV layouts (`legacy_canonical_obj`, `canonical_face_model.obj`, `mediapipe_legacy_obj`, `obj_uv_v1`, `unverified_obj`) and `"mediapipe_canonical_468_skull_ears_v1"` fail closed.
- **Package & Asset Validation (`PackageInstaller.kt:46-137`, `PackageValidator.kt:47-52, 1728-1844`):**
  - Max uncompressed archive size: `50 MB` (`MAX_PACKAGE_BYTES`), max `200` zip entries, Zip-Slip path traversal check.
  - Every `assets[]` entry is checked for file existence, exact `bytes` match (when `> 0`), exact lowercase hex `sha256` match, image magic header, and GLB v2 binary structure (`glTF` magic, version `2`, JSON chunk 0).

---

## 7. Multi-Face, Tiers & Preview / Photo / Video Compatibility

### 7.1 Multi-Face Support (`MultiFaceSupport.kt:14-33`, `CapabilityRegistry.kt:84-86`)
- **Capability:** `"runtime.multiFace@1"`, `"runtime.faceIndex@1"`.
- **Model:** **Shared-effect instancing** clamped to **`MAX_SUPPORTED_FACES = 2`**. One `CompiledEffect` is shared across up to 2 tracked faces, each with its own `SignalPipeline` and `SceneEvaluator`.
- `compatibility.maxFaces` defaults to `1`; requests `> 2` are clamped to `2`. Per-face different-effect selection is **unsupported**.

### 7.2 Tier Configurations (`TierPolicy.kt`, `Compiler.kt:1295-1321`)
- `tiers` may be an object (`{"A":{}, "B":{}, "C":{}}`) or an array (`[{"id":"A", ...}]`).
- Supported per-tier fields: `textureMaxSize` (default `1024`), `hideNodes`/`hide` (node IDs or `"node:<id>"`), `showNodes`/`show`, `disableBehaviors`, `disablePasses`, `passScaleOverrides`, `paramOverrides` (keyed as `"post:<nodeId>.<param>"`, `"pass:<id>.<param>"`, `"mat:<id>.opacity"`, or `"<id>.<param>"`), `disableMsaa`, `disableTaa`.
- Optional `minTier` (`"A"`/`"B"`/`"C"`) prevents the `PerformanceGovernor` from degrading below that tier.

### 7.3 Preview / Photo / Video Compatibility
- **Live Preview:**
  - `Path B` (`SINGLE_SCENE_GL`, default in `CameraScreen.kt:296`): Executes all beauty `post`, `recolor`, `eyeColor`, and `faceMesh` nodes live.
  - `Path A` (`TRANSPARENT_OVERLAY`): **Skips all `node.type == "post"` nodes** in live preview (`CompositionSurface.kt:389-395`) because it cannot read `PreviewView`'s hardware surface; `CameraScreen.kt:502-516` auto-switches to `Path B` when selecting a package with `post`, `recolor`, or `eyeColor` nodes.
- **Still Photo (`StillPipeline` + `OffscreenRenderer`):**
  - Supported for `post`, `recolor`, `eyeColor`, and `faceMesh` in both EGL offscreen and deterministic CPU fallback (`OffscreenRenderer.kt:1100-1208`).
  - Controlled by `photo` policy (`clips: "settle"`, `triggers: "disarmed"`, `timeSec`, `seed`).
- **Video Recording (`VideoRecorderPipeline`):**
  - Blits `SingleSceneCompositionSurface.sceneFbo` (`Path B`), automatically engaging `SINGLE_SCENE_GL` if the session was in `Path A` (`CameraController.kt:507-512`), so all beauty `post`, `recolor`, and `faceMesh` effects are recorded.

---

## 8. Explicitly Unsupported Features

1. **Custom GLSL / Fragment / Vertex Shaders:** Any `shader`, `glsl`, `vertexShader`, `fragmentShader`, `code`, `source`, `script`, or `program` field on `post` nodes fails validation.
2. **Dedicated Blemish / Acne Spot-Healing / Inpainting:** No spot-removal or frequency-separation blemish primitive exists (only masked `bilateral`/`skinSoften` + `detailPreserve`).
3. **Extended Nose Reshaping:** Only `noseSlim` (horizontal alar-wing pinch toward `#4`) exists; nose bridge height/width, tip lift, nose length, and 3D nose-mesh sculpting are unsupported.
4. **Extended 468+Skull+Ears Topology & UV1:** `"skull": true`, `"ear": true` on `faceMesh.parts`, and `uvLayout: "mediapipe_canonical_468_skull_ears_v1"` fail closed.
5. **Legacy Canonical OBJ UV Layouts:** Rejected per MediaPipe issue #5760 (`REJECTED_LEGACY_OBJ_IDS`).
6. **Per-Face Distinct Effects / >2 Faces:** Multi-face is clamped to `2` faces sharing one `CompiledEffect`.
7. **Unsupported `renderGraph` Features:** `rg16f` post targets, `generateMipmaps: true`, `clearDepth: false`, `rayTracing: true`, `depthTarget`, `clearColorTexture` on cameras, and per-camera `post`/`overlay` splits fail closed.
8. **Custom `post` Nodes on `Path A` (`TRANSPARENT_OVERLAY`) Live Preview:** Suppressed at runtime when `Path A` is active.
