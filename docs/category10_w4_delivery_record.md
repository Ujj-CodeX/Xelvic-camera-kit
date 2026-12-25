# Xelvic Category 10 — W4 Delivery Record (P-W4.0 … P-W4.5 + W4.6)

- **Date:** 2026-12-25
- **Scope:** `docs/category10_w4_facial_texture_transfer_plan.md` **P-W4.0** (capability, contract,
  camera-source plumbing), **P-W4.1** (face-mesh transfer shader), **P-W4.2** (PNG/GLB
  character-asset transfer), **P-W4.3** (per-face isolation and live/photo/video parity),
  **P-W4.4** (performance budgets and device-tier policy), **P-W4.5** (verification and device
  gates) and **W4.6** (opt-in contour-driven deformable facial transfer and anatomical blending,
  including Corporate Orange Billu recalibration).
- **Status:** P-W4.0–P-W4.5 headless half and W4.6 delivered; focused headless checks, package
  validation and `assembleDebug` green. Device gates are documented in
  `docs/category10_w4_device_gates.md` / below and **not executed**. No full JVM suite, no device
  claims.
- **Plan updates applied before implementation:** dynamic landmark-driven source UV mapping,
  both PNG 2D and GLB 3D character targets, complete eye/mouth regions with feathered blending,
  independent camera-source textures (no framebuffer feedback), and explicit CPU fallback
  limitations.

## Delivered P-W4.0

| Change | File |
|---|---|
| New capability `material.facialTransfer@1` | `app/src/main/java/com/example/engine/pkg/CapabilityRegistry.kt` |
| Compiled `FacialTransfer(source, strength, feather)` on `CompiledMaterial` (`source` ∈ `left_eye`/`right_eye`/`mouth`; `strength` 0..1 default 1; `feather` 0..1 default 0.15) | `app/src/main/java/com/example/engine/scene/CompiledEffect.kt` |
| Validator/compiler parse optional material `transfer` block; non-object, unknown source, non-numeric or out-of-range strength/feather fail closed; absent block leaves `facialTransfer = null` (backward compatible) | `app/src/main/java/com/example/engine/pkg/PackageValidator.kt`, `Compiler.kt` |
| `RenderGraph` stores the active camera-source texture (`activeCameraColorTextureId`), rejects a source that aliases `sceneColorTexId` (`lastFacialTransferSourceRejected` → fails closed to 0 = authored texture), and passes it to `FaceMeshRenderer.render/renderExternal`, `ModelRenderer.render` and `SpriteRenderer.render` | `app/src/main/java/com/example/engine/render/RenderGraph.kt` |
| Renderers accept optional `cameraTextureId` (default 0 = unchanged) and record `lastCameraTextureId` telemetry | `FaceMeshRenderer.kt`, `ModelRenderer.kt`, `SpriteRenderer.kt` |
| Photo EGL creates/keeps an **independent camera-source copy** of the base photo (`cameraSourceTexId`, separate from `fboColorTexId`) and passes it as `cameraColorTextureId`; released with the FBO; CPU fallback sets `OffscreenRenderOutput.facialTransferUnavailable` when the effect uses transfer and renders the authored texture (no CPU pixel readback) | `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt` |
| Focused tests: `Category10W4FacialTransferContractUnitTest` (new, 6) — capability advertised; all three regions compile; defaults/absent block; invalid blocks fail closed; camera-source alias rejection; face-mesh renderer camera-texture telemetry | `app/src/test/java/com/example/Category10W4FacialTransferContractUnitTest.kt` |

## Delivered P-W4.1 — face-mesh transfer shader

| Change | File |
|---|---|
| `faceTransfer@1` fragment shader variant (`FS_FACE_TRANSFER`) of `FS_FACE_TEXTURE`: samples the independent camera texture at the live screen position `vScreenUv` (dynamic landmark-driven mapping, no static UV), masks with the complete feathered eye/mouth transfer mask (`uTransferMask`, `uTransferStrength`, `uTransferFeather`), blends `camera * mask * strength + authored * (1 - mask * strength)`; authored texture unchanged when transfer inactive | `app/src/main/java/com/example/engine/render/MaterialRegistry.kt` |
| Transfer programs (`programFaceTextureTransfer`, `programFaceTextureTransferLog`), created/initialized/released and warmed with the other face programs | `MaterialRegistry.kt`, `RenderGraph.kt` |
| Complete transfer regions in `BUILTIN_MASKS`: `left_eye`, `right_eye`, `mouth_region` (outer lips, whole mouth region); existing `mouth` (inner aperture) unchanged | `app/src/main/java/com/example/engine/render/RegionMaskPass.kt` |
| `RenderGraph` faceMesh branch: when the material has `transfer`, camera source is valid and strength > 0, evaluates a feathered mask of the declared region via `RegionMaskPass`, selects the transfer program and passes `transferMaskId`/`transferStrength`/`transferFeather` to `FaceMeshRenderer.render/renderExternal`; otherwise the authored-texture program path is unchanged | `app/src/main/java/com/example/engine/render/RenderGraph.kt` |
| `FaceMeshRenderer` accepts optional `transferMaskId`/`transferStrength`/`transferFeather`, binds the mask on texture unit 3 and records telemetry (`lastTransferMaskId`, `lastTransferStrength`); defaults keep existing calls unchanged | `app/src/main/java/com/example/engine/render/FaceMeshRenderer.kt` |
| Focused tests: `Category10W4FaceTransferUnitTest` (new, 4) — shader uses live `vScreenUv` + feathered mask + camera blend; complete regions registered; renderer records mask/strength; all three regions compile | `app/src/test/java/com/example/Category10W4FaceTransferUnitTest.kt` |

## Delivered P-W4.2 — character-asset transfer (PNG 2D + GLB 3D)

| Change | File |
|---|---|
| New `FacialTransferFrame`: computes the live landmark-driven source-UV frame `[centerU, centerV, halfU, halfV]` (camera-texture UV, bottom-up) from the complete region loop (`LEFT_EYE_CONTOUR`/`RIGHT_EYE_CONTOUR`/`LIPS_OUTER`) via the existing `mapLandmarkToViewWithPoseDelta`; no new tracker/smoother; null when no landmarks (authored fallback) | `app/src/main/java/com/example/engine/render/FacialTransferFrame.kt` |
| Shaders gain transfer uniforms (`uCameraTexture`/`uHasCameraTexture`, `uHasTransfer`, `uTransferStrength`, `uTransferFeather`, `uTransferFrame`) and a feathered landmark-frame transfer over the authored region: `VS_UNLIT` exposes raw `vLocalUv` for PNG sprites; `FS_UNLIT`/`FS_LAMBERT`/`FS_PBR` blend `cameraSample` over the authored colour with `smoothstep` feather; transfer inactive when `uHasTransfer == 0` (byte-identical authored output) | `app/src/main/java/com/example/engine/render/MaterialRegistry.kt` |
| `SpriteRenderer.render` accepts optional `transferFrame`/`transferStrength`/`transferFeather`, binds the independent camera texture on unit 5 + frame uniforms, records `lastTransferActive`; defaults unchanged | `app/src/main/java/com/example/engine/render/SpriteRenderer.kt` |
| `ModelRenderer.render` accepts the same transfer arguments, binds them per primitive (morph/skin/joint-binding deformation and `GlbPoseState` unchanged), records `lastTransferActive` | `app/src/main/java/com/example/engine/render/ModelRenderer.kt` |
| `RenderGraph` resolves the live landmark frame for sprite and model branches (`resolveCharacterTransferFrame`; requires the independent camera source and strength > 0) and forwards it with strength/feather | `app/src/main/java/com/example/engine/render/RenderGraph.kt` |
| Focused tests: `Category10W4CharacterTransferUnitTest` (new, 4) — live landmark frame tracks eye/mouth movement, complete region loops, PNG+GLB shader contract (dynamic frame/feather/authored fallback), renderer binding + authored fallback when camera source is absent | `app/src/test/java/com/example/Category10W4CharacterTransferUnitTest.kt` |

## Delivered P-W4.3 — per-face isolation and live/photo/video parity

| Change | File |
|---|---|
| Per-face character transfer frame table keyed by `faceIndex` (`MAX_SUPPORTED_FACES` slots), reset every frame; `lastCharacterTransferFaceIndices` and `lastCharacterTransferFrameFor(faceIndex)` expose the per-face frames; each face resolves its frame from its own smoothed landmarks and the frame is bound only for that face's draw | `app/src/main/java/com/example/engine/render/RenderGraph.kt` |
| Face-mesh transfer mask RT keyed per face (`FacialTransferFrame.maskIdFor`: `transfer_<region>` for the primary face, `transfer_<region>_f<faceIndex>` for additional faces); the dynamic weight still resolves through the canonical `mask:<region>.weight`, so behaviors are unchanged while mask targets/cache entries never alias across faces | `app/src/main/java/com/example/engine/render/FacialTransferFrame.kt`, `RenderGraph.kt` |
| Per-face smoother reuse for character transfer frames (`RegionMaskPass.smoothedLandmarksFor` uses the same `smootherFor(faceState)` history as mask evaluation) and `evaluateMaskToRtPool(weightKeyId = …)` so per-face mask targets keep canonical behavior weights | `app/src/main/java/com/example/engine/render/RegionMaskPass.kt` |
| `FaceRenderInstance` (effect runtime, face state, evaluator) already carries the per-face runtime for preview multi-face, photo multi-face and non-scene camera prepass; transfer reads materials/uniforms from that instance and never from shared mutable face state | `app/src/main/java/com/example/engine/scene/FaceRenderInstance.kt`, `RenderGraph.kt` |
| Photo EGL uses its independent camera-source copy (`cameraSourceTexId`, separate from `fboColorTexId`) for the same RenderGraph pass on every face; the alias check fails closed to authored texture if a source would alias the scene target. Video captures the scene FBO, so it inherits the identical transfer without a second path | `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt`, `app/src/main/java/com/example/engine/render/RenderGraph.kt`, `app/src/main/java/com/example/engine/render/CompositionSurface.kt`, `VideoRecorderPipeline.kt` |
| CPU fallback remains authored-texture only (no camera sampling / landmark UV mapping, no CPU pixel readback) and reports `facialTransferUnavailable` through `OffscreenRenderOutput` and `StillPipeline.PhotoResult`. Closed the no-visible-face early return so transfer declared by any additional face instance's effect is reported as well, not only the primary effect | `app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt`, `StillPipeline.kt` |
| W2 animation isolation and Category 8 rendering contracts untouched: per-face `GlbPoseState`/morph/skin/joint bindings, pass order, MSAA/TAA/OIT and per-camera post/overlay were not modified | — |
| Focused tests: `Category10W4MultiFaceParityUnitTest` (new, 7) — per-face transfer frames/mask keys isolated; per-face smoother history isolated; RenderGraph resolves independent transfer frame per face and returns none without the independent camera source; frame mapping applies FILL_CENTER crop, single-stage front mirror and top-down→bottom-up Y flip identically for live/photo transforms (plus rear camera and fallback mirror); preview/photo/video camera-source plumbing contract; CPU fallback keeps authored texture and flags transfer for every face including the no-visible-face path; `StillPipeline` photo result flags transfer unavailable only when the package uses transfer | `app/src/test/java/com/example/Category10W4MultiFaceParityUnitTest.kt` |

## Delivered P-W4.4 — performance budgets and device-tier policy

| Change | File |
|---|---|
| New `FacialTransferPolicy` resolves effective transfer strength from the frame's already-published `TierPolicy.EffectiveTierConfig`: no extra render target, no new pass stage, no CPU readback, no per-frame allocation. No tier override keeps the authored strength (default enabled on every tier). `disablePasses` containing `facialTransfer` or `material.facialTransfer@1` disables the whole package's transfer on that tier; `paramOverrides` with `mat:<materialId>.transferStrength` (or shorthand `<materialId>.transferStrength`) sets a material's strength and `facialTransfer.strength` sets all transfer materials, clamped to 0..1 | `app/src/main/java/com/example/engine/governor/FacialTransferPolicy.kt` |
| `FacialTransfer` carries compile-time precomputed `tierStrengthKeys` (material tier key list), so the render loop resolves tier strength without string building/allocation; default empty list preserves existing constructors. `Compiler.parseFacialTransfer` stamps the keys from the material id | `app/src/main/java/com/example/engine/scene/CompiledEffect.kt`, `app/src/main/java/com/example/engine/pkg/Compiler.kt` |
| `RenderGraph` stores the frame's resolved `EffectiveTierConfig` once (`activeFrameTierConfig`) and resolves transfer strength through `FacialTransferPolicy` in the face-mesh, PNG sprite and GLB model branches. Always-on paths use the reduced strength; a disabled/zero-strength tier resolves no character transfer frame and selects the authored face program without evaluating the face-mesh transfer mask RT (graceful authored-texture fallback) | `app/src/main/java/com/example/engine/render/RenderGraph.kt` |
| Capability-aware and frame-budget-aware by construction: the policy reads the governor-published plan, so low-end capability (Tier B start / LOW GPU ceiling), package `minTier`, and `budgets.maxFrameMsP95`-driven tier demotion to Tier C all select the tier override deterministically. Per-face/multi-face isolation, preview/photo/video parity and existing governor architecture are unchanged; `GlbPoseState`/per-face buffers and RT counts are untouched | — |
| Focused tests: `Category10W4PerformanceTierPolicyUnitTest` (new, 5) — defaults keep authored strength on every tier; Tier C/paramOverrides reduce or disable deterministically with material > global precedence, clamping and no sticky state; capability-aware low-end Tier B vs Tier C plan selection and `maxFrameMsP95` application with unchanged RT budget model / shared tier map / runtime buffers; RenderGraph reduced-strength active transfer and disabled-tier authored fallback (plus strength 0 and re-enable); disabled tier skips face-mesh transfer mask evaluation | `app/src/test/java/com/example/Category10W4PerformanceTierPolicyUnitTest.kt` |

## Delivered P-W4.5 — verification and device gates

| Change | File |
|---|---|
| New headless verification gate test class: manifest validate/compile for all three sources on faceMesh/sprite/model targets (plus absent-block back-compat); transfer shaders compile and link through `MaterialRegistry.init()` on the software-GLES harness with structural GLSL ES 3.00 validation of every observed shader source; uniform/flag/camera-binding forwarding on PNG sprite, GLB model and face-mesh renderers (active flags/uniform values/texture units + inactive clears); live-transfer-path source assertion that no `glReadPixels`, `copyPixelsFromBuffer` or `Bitmap.createBitmap` exists in the live transfer sources | `app/src/test/java/com/example/Category10W4VerificationGatesUnitTest.kt` (new, 5 tests) |
| Test-only software-GLES harness support: records `glCompileShader` sources and indexed `glDrawElements` draws (program, bound texture units, uniform values); adds no-op shadows for renderer uniform/cull calls used by the renderer gate tests. No production behavior change; existing harness users re-run green | `app/src/test/java/com/example/SoftwareGlTestHarness.kt` |
| Device gate checklist documented: fixtures, device matrix (GPU/Adreno/Mali/PowerVR, tiers A/B/C + low-end, front/rear, live/still/video, one/two faces), gate table `W4-G1`…`W4-G13` with pass criteria, headless coverage mapping, step-by-step device procedure and evidence/result template | `docs/category10_w4_device_gates.md` (new) |
| Existing W1 multi-face, W2 animation, Category 8 R0–R7, `StillPipelineStep9UnitTest`, `Phase5GlbMorphSkinningUnitTest` all re-run green; contract edge (`Category9Phase4PrecisionLintUnitTest`) and snapshot parity remain green in earlier focused runs | — |

## Delivered W4.6 — contour-driven deformable transfer & anatomical blending

| Change | File |
|---|---|
| Additive opt-in transfer contract: `transfer.mapping` (`"frame"` default or `"contour"`), `contour` (exact 16-point eye / 20-point mouth destination polygon in local UV), optional `inner` (20-point mouth aperture contour), `colorMatch` (0..1, default 0.35). Validator and compiler fail closed on unknown mapping, missing/wrong-length/out-of-range points, inner on non-mouth, non-numeric/out-of-range colorMatch, and contour fields without `mapping:"contour"`. Absent/legacy blocks compile to `mapping="frame"` / `contourPlan=null` unchanged | `app/src/main/java/com/example/engine/scene/CompiledEffect.kt` (`FacialTransfer`, new `FacialTransferContourPlan`), `pkg/PackageValidator.kt`, `pkg/Compiler.kt` |
| New `FacialTransferContour` / `FacialTransferContourFrame` / `FacialTransferContourBinder`: per-face preallocated runtime computes live source contour UVs from the already-smoothed landmarks (same bidirectional landmark→view projection and pose delta as W4.2/W4.3); source/destination contour correspondence follows eye/mouth anatomical loops including inner lip aperture; fixed-canvas (`captureScreen`) front-mirror vs non-mirrored half-turn correspondence and ordinary anchored-sprite single-stage mirror reflection are handled explicitly; no new ML model, RT, readback or per-frame allocation | `app/src/main/java/com/example/engine/render/FacialTransferContour.kt` |
| Shaders: `FS_UNLIT`, `FS_LAMBERT`, `FS_PBR` gain shared `TRANSFER_CONTOUR_GLSL` — destination contour triangles (outer fan and outer/inner ring) are mapped piecewise-linearly to live source contour triangles, preserving outer/inner lips, Cupid's bow, corners, eye lids/iris interior and blink/jaw/smile/pout deformation; mask uses inward contour distance (`smoothstep` over `feather * destScale`, no ellipse/oval); subtle boundary colour matching blends the camera sample toward authored colour by edge proximity; legacy `uTransferMode == 0` branch is byte-for-byte the W4.0–W4.5 frame/ellipse path | `app/src/main/java/com/example/engine/render/MaterialRegistry.kt` |
| `SpriteRenderer.render` and `ModelRenderer.render` accept optional `transferContour`; bind contour arrays/centres/counts/scale/colour-match, bind the independent camera source on unit 5 and always write `uTransferMode` so program reuse cannot leak mode; contour inactive clears mode/flags (authored texture fallback) | `app/src/main/java/com/example/engine/render/SpriteRenderer.kt`, `ModelRenderer.kt` |
| `RenderGraph` keeps per-face preallocated contour runtime slots (`MAX_SUPPORTED_FACES`) reset each frame; resolves contours only when the independent camera source exists and tier-resolved strength > 0; exposes `lastContourTransferFaceIndices`, `lastContourTransferSourceFor`, `lastContourTransferInnerFor`; tier override/disable and tracking loss fall back to authored texture (captureScreen overlays keep fixed-canvas hiding/fallback); preview/photo/video share the same path and per-face isolation is preserved | `app/src/main/java/com/example/engine/render/RenderGraph.kt` |
| Corporate Orange Billu recalibrated **without replacing approved artwork**: eye/mouth materials opt into `mapping:"contour"` with authored 16-point eye contours (nested inside the eye art), 20-point mouth outer contour below the nose plus 20-point inner aperture contour, feather 0.18/0.20 and `colorMatch` 0.35; all four original assets and capture rectangles unchanged | `app/src/main/assets/filters/corporate_orange_billu/manifest.json` |
| Software-GLES test harness records `glUniform2fv` array uploads so contour uniform forwarding can be asserted headlessly | `app/src/test/java/com/example/SoftwareGlTestHarness.kt` |
| Focused tests: `Category10W4ContourTransferUnitTest` (new, 8) — opt-in manifest validate/compile + Billu recalibration/artwork presence; invalid contour blocks fail closed; eye contour blink closure + stable destination anchors + head-motion invariance; mouth outer/inner contours, Cupid's bow, corners, jaw opening, smile, pout; preview mirror vs captureScreen fixed-canvas correspondence; per-face contour isolation + Tier C disable + tracking-loss authored fallback; temporal smoothing stability/determinism; sprite renderer contour uniform forwarding and legacy frame mode compatibility | `app/src/test/java/com/example/Category10W4ContourTransferUnitTest.kt` |

## Verification performed (focused, headless)

| Check | Result |
|---|---|
| Gradle `Category10W4FacialTransferContractUnitTest` (P-W4.0) | **6/6 passed** |
| Gradle `Category10W4FaceTransferUnitTest` (P-W4.1) | **4/4 passed** |
| Gradle `Category10W4CharacterTransferUnitTest` (P-W4.2) | **4/4 passed** |
| Gradle `Category10W4MultiFaceParityUnitTest` (P-W4.3) | **7/7 passed** |
| Gradle `Category10W4PerformanceTierPolicyUnitTest` (P-W4.4) | **5/5 passed** |
| Gradle `Category10W4VerificationGatesUnitTest` (P-W4.5) | **5/5 passed** |
| Gradle `Category10W4ContourTransferUnitTest` (new, W4.6) | **8/8 passed** |
| W4.6 focused run — `Category10W4*` (39), `Category10CaptureScreenSpriteUnitTest` (2), `Category9Phase4PrecisionLintUnitTest` (3), `Category10W1MultiFaceRenderUnitTest` (5) | **49/49 passed** (10 classes) |
| `python tools/validate_package.py app/src/main/assets/filters/corporate_orange_billu` | **validated** (4 assets, 2,640,598 bytes) |
| `:app:assembleDebug --offline` | **BUILD SUCCESSFUL** |
| **Combined P-W4.5 acceptance run** — W4 (31), W1 (12), W2 (32), Category 8 R0–R7 (96), `StillPipelineStep9UnitTest` (9), `Phase5GlbMorphSkinningUnitTest` (9) | **189/189 passed** (35 classes; pre-W4.6 state) |
| Gradle `Category9Bug05ScaledPostViewportUnitTest`, `Category9Phase4BeautyCoverageUnitTest` (software-GL harness regression after test-only harness additions) | **11/11 passed** |
| Gradle `Category10W1MultiFaceRenderUnitTest` | **5/5 passed** |
| Gradle `Category10W1StillMultiFaceUnitTest` | **5/5 passed** |
| Gradle `Category9Phase2BudgetContractUnitTest` | **25/25 passed** |
| Gradle `Category9Phase2RuntimeArbitrationUnitTest` | **30/30 passed** |
| Gradle `Category9Phase4PrecisionLintUnitTest` | **3/3 passed** |
| Gradle `Category8R4cLogDepthAlphaTestUnitTest` | **5/5 passed** |
| Gradle `Category8DeviceRegressionUnitTest` | **9/9 passed** |
| Gradle `SnapParityAuditFixesUnitTest` | **13/13 passed** |
| Gradle `Category10W2PoseIsolationUnitTest` | **4/4 passed** |
| Gradle `Category8R1_3cAdditionalFacePrepassUnitTest` | **2/2 passed** |
| Gradle `StillPipelineStep9UnitTest` | **9/9 passed** |
| `python tools/check_hardcoding.py` | **PASSED** |
| Full Gradle suite / device runs | **Not run in this pass** |

## Outstanding hardware gates (device, not run)

P-W4.3–P-W4.5 are verified headlessly (frame math, state isolation, plumbing contracts, CPU fallback
telemetry, shader compile/forwarding and tier policy). The device half of P-W4.5 is documented as
`W4-G1`…`W4-G13` in `docs/category10_w4_device_gates.md` and remains **unexecuted**; record
evidence in its §5 template before claiming device parity. In summary, the following require a GL
device run:

- Two faces in live preview each show their own eyes/mouth pixels with no cross-face bleed, and
  moving one face does not move the other's transferred region.
- Two-face still photo (EGL offscreen) matches the live transfer per face for crop, orientation and
  front/rear single-stage mirroring (including ±40° yaw/pitch/roll and blink/talk).
- A video frame captured from the scene FBO carries the same transfer as the live preview.
- Single-face output is unchanged when `transfer` is absent (GL pixel compare).
- Photo EGL and live preview camera-source copies are independent of the active render target on
  device (no framebuffer-feedback diagnostics), including two-face EGL capture.
- CPU fallback on device renders the authored texture and surfaces `facialTransferUnavailable`
  for single- and two-face packages.
- P-W4.4 device gates: frame-time p95 budget unchanged within noise with transfer active; Tier C
  override visually confirms reduced strength / authored-texture fallback on a low-end GPU;
  no GPU allocation/RSS growth from the tier policy (no new RT; camera source already resident).
- W4.6 device gates (Corporate Orange Billu and generic contour packages): visual check that the
  Billu cat eyes/mouth follow the user's actual eyelid/lip contours with no stretched/pasted oval
  boundary, fur/nose/whiskers preserved, Cupid's bow/corners/teeth/smile/pout/jaw opening and
  complete blink closure visible; temporal stability under live tracking and head motion (no
  destination-feature drift); front/rear mirror, crop, still photo and recorded video parity;
  Tier C authored fallback and tracking-loss fallback; GPU profiler/Systrace confirms no new RT and
  acceptable frame pacing on the target device (previous Tier A ~54 FPS).

## Not claimed

Contour deformation, blink/mouth expression tracking, temporal/head-motion behaviour, mirror/crop
correspondence, uniform forwarding and legacy compatibility are verified by headless unit tests and
structural shader compile only — **no device-verified visual parity or performance is claimed**.
P-W4.4 performance is verified by policy/fallback/RT-invariance tests and code review (no headless
frame-time profiling run); P-W4.5 and W4.6 device gates are documented but not executed; CPU
fallback remains authored-texture only (`facialTransferUnavailable`); no device or performance
measurement claim is made.
