# BUG-09 — Camera Transform / Lens Switch Resolution

## Scope

Headless (JVM/Robolectric) resolution of front/rear camera switching, rotation, crop,
filter-rendering parity and stale-generation rejection. No hardware camera/HAL acceptance is
claimed here.

## Implemented changes

- **Bind-scoped generations** — `CameraController` / `CameraSession` bump a generation on every
  bind and analysis rebind; frames, inference results, snapshots and capture metadata carry the
  generation and are rejected when stale. Stale analysis frames close their `ImageProxy` exactly
  once in the session; accepted frames are owned and closed by the provider.
- **Complete per-camera tracking reset** — lens/rebind resets published `FaceState`, lifecycle,
  held blendshapes, projection params, capture focal/scaler-crop metadata and composition
  attachments (`CameraSession`, `CompositionSurface`).
- **Metadata-driven input transform** — `CameraInputSurface.InputOptions` carries CameraX
  `hasCameraTransform`, `targetRotationDegrees` and normalized `cropRect`. Rotation/crop/mirror
  are derived from this metadata, not from the `SurfaceTexture` matrix determinant; front mirror
  is applied exactly once.
- **Frame retirement on option change** — `SurfaceTextureCameraInputSurface.updateOptions`
  clears the frame ring (and `DefaultFrameRing.clear()` resets `recordedFrameCount`) for
  geometry-affecting changes so old frames are never relabeled with a new camera transform.
- **SurfaceRequest generation** — transformation/provideSurface callbacks from a superseded
  request cannot mutate the active request's options or frames.
- **2D/3D and package alignment** — photo/still pipeline uses the same FILL_CENTER transform as
  `FacePoseAdapter.computeManualFillCenterImageToViewTransform`; PNG, GLB, beauty and hybrid
  packages are covered by the BUG-09 test.

## Fixes applied on resume

1. `computeSingleOwnerInputMatrix` crop rect translation used `cropLeft + cropWidth/2` (mapping
   the content out of the crop rect); corrected to translate by `cropLeft` / `cropTop`.
2. `DefaultFrameRing.clear()` now resets the frame counter so retired frames are not reported as
   recorded.
3. BUG-09 rotation test fixture used `cropCenter = true` with mismatched aspect ratios while
   asserting pure-rotation values; set the fixture to `cropCenter = false`. Assertions unchanged;
   fill-center crop remains covered by the asymmetric-crop and landmark-parity tests.

## Verification

| Check | Result |
|---|---|
| `:app:testDebugUnitTest --tests com.example.Category9Bug09CameraTransformUnitTest` | **8/8 passed** |
| `:app:testDebugUnitTest` (full JVM suite) | **764 tests, 0 failures, 0 errors, 0 skipped** (756 baseline + 8 BUG-09) |
| `:app:assembleDebug` | **BUILD SUCCESSFUL** |
| `tools/validate_package.py` (all filter packages) | **21/21 valid** |
| `python -I tools/check_hardcoding.py` | **PASSED** |

## Outstanding hardware gates

Not verified in this headless pass; require physical devices:

- Real CameraX `TransformationInfo` delivery (`hasCameraTransform`, `cropRect`, target rotation)
  for front/rear lenses across 0/90/180/270 display rotation.
- Front/rear switch, rapid switch and capture-during-switch visual parity on device (mirroring,
  crop, face-filter alignment, PNG/GLB/beauty/hybrid packages in preview, video and still capture).
- HAL/buffer-rotation behavior on devices where `SurfaceTexture` matrix already carries sensor
  orientation, and vendor crop-rect asymmetries.
- Capture result metadata timing relative to bind/rebind on device.
- Device evidence collection and regression pass per `docs/category9_device_validation_procedure.md`.
