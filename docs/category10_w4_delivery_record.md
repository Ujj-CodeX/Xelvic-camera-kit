# Xelvic Category 10 — W4 Delivery Record (P-W4.0 + P-W4.1)

- **Date:** 2026-12-24
- **Scope:** `docs/category10_w4_facial_texture_transfer_plan.md` **P-W4.0** (capability, contract,
  camera-source plumbing) and **P-W4.1** (face-mesh transfer shader). P-W4.2–P-W4.5 (PNG/GLB
  character transfer, multi-face/parity, performance and device gates) were **not** implemented.
- **Status:** P-W4.0 and P-W4.1 delivered and focused headless checks green. No device run, no full
  JVM suite.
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

## Verification performed (focused, headless)

| Check | Result |
|---|---|
| Gradle `Category10W4FacialTransferContractUnitTest` (P-W4.0) | **6/6 passed** |
| Gradle `Category10W4FaceTransferUnitTest` (new, P-W4.1) | **4/4 passed** |
| Gradle `Category8R4cLogDepthAlphaTestUnitTest` | **5/5 passed** |
| Gradle `Category8DeviceRegressionUnitTest` | **9/9 passed** |
| Gradle `SnapParityAuditFixesUnitTest` | **13/13 passed** |
| Gradle `Category10W2PoseIsolationUnitTest` | **4/4 passed** |
| Gradle `Category8R1_3cAdditionalFacePrepassUnitTest` | **2/2 passed** |
| Gradle `StillPipelineStep9UnitTest` | **9/9 passed** |
| `python tools/check_hardcoding.py` | **PASSED** |
| Full Gradle suite / device runs | **Not run in this pass** |

## Not claimed

Face-mesh transfer is verified by shader-contract/compiler/renderer-binding tests only — no
device/GL visual capture; PNG/GLB character-asset transfer (P-W4.2), multi-face/parity (P-W4.3),
performance (P-W4.4) and device gates (P-W4.5) are not implemented; CPU fallback remains
authored-texture only (`facialTransferUnavailable`); no device or performance claim is made.
