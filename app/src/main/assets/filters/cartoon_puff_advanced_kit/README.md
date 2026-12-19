# Cartoon Puff — advanced warp trial

This bundle adds an original exaggerated cartoon-face effect. It is not a copy of any proprietary lens. Baseline repository: Ujj-CodeX/Xelvic-camera-kit main commit 19d34e20b5f4343e97c4c42f83374bacad350cc4. No remote repository was changed.

## Start with a clean working tree
1. Extract this archive outside the repository. Keep the separate Lite package installed only if desired.
2. In Android Studio PowerShell terminal at the Xelvic repository root:
   ```powershell
   git status
   git apply --check "C:\path\to\extracted\cartoon_warp_v2.patch"
   git apply "C:\path\to\extracted\cartoon_warp_v2.patch"
   .\gradlew.bat :app:testDebugUnitTest --tests "com.example.CartoonWarpUnitTest"
   .\gradlew.bat :app:testDebugUnitTest
   .\gradlew.bat :app:assembleDebug
   python tools/check_hardcoding.py
   ```
   If apply-check fails because your local BUG-09 work changed PostRenderer, have Claude adapt only the patch hunks against your current tree. Do not overwrite PostRenderer wholesale. If any build/test fails, do not claim the extension is integrated.
3. Copy the entire `cartoon_puff_advanced` folder to `app/src/main/assets/filters/` (not this entire archive). Verify:
   ```powershell
   python tools/validate_package.py app/src/main/assets/filters/cartoon_puff_advanced
   .\gradlew.bat :app:assembleDebug
   ```
4. Run from Android Studio. Select Cartoon Puff. If the filter catalog is explicit in your current branch, add the package through the same catalog/discovery path as the working baby-face filter; do not change engine logic to hardcode this package.

## Design
- Existing warp is unchanged for legacy nodes: existing defaults, implementation, and effect identifier remain intact. The new parameters are accepted only with explicit cartoonStrength, and the package requires the new post.warp@2 capability.
- One advanced full-resolution warp pass; the optional light skin-softening pass runs at half resolution on B and is removed on C. No additional tracker, models, textures, RT allocations or per-pixel heap allocations for the new warp.
- Inverse-sampling map uses face-local coordinates, roll-aware eye-corner basis, viewport aspect, 7 finite-support areas, smooth boundary taper. Scale controls range 0.45–2.5; default profile has its own geometry checks. Never claim all arbitrary combinations are fold-free.
- The advanced branch uses new parameters directly; no RGB crossfade between warped and unwarped face at partial intensity. Missing landmarks return identity. Front/rear and rotation use existing projection and tracking, so unresolved BUG-09 can still affect the result.
- Geometric support deliberately tapers to zero at face oval. Extreme silhouette changes, hair segmentation, generative eye replacement, actual camera capture timing and yaw self-occlusion are not solved by this package.
- The included JPEG is an original illustrative thumbnail, not a device screenshot.

## Profile
eyeScaleX 2.15, eyeScaleY 2.40, noseScaleX .66, noseScaleY .74, mouthScaleX 1.85, lipScaleY 1.45, cheekScale 1.40, lowerFaceScale .78, cartoonStrength 1.0.
These are center-local scale authoring coefficients, not measured enlargement ratios. Skin softening is intentionally mild. Visual tuning on a real device is expected.

## Verification
- Patch apply-check succeeded against the fetched repository source at the baseline commit.
- Both xfilter/3 packages passed the checked-in standalone Python validator, including asset hash and byte checks. This checker does not execute Android feature negotiation, compiler or rendering.
- Actual modified FS_POST GLSL compiled and linked in a Mesa GLES 3 software context. 18/18 synthetic UV-ramp shader/reference checks passed (0°, 40°, 90° × mirrored/unmirrored × strength 0/.55/1). Maximum normalized error under .004 in this run.
- Python numerical reference: 42/42 sampled axis-scale monotonicity checks; 24/24 default-profile geometry cases, including aspect, in-plane roll, mirror, identity at zero strength and zero displacement outside the oval. Synthetic geometry does not prove all real face poses are valid.
- Kotlin JUnit regression tests are included in patch, **NOT RUN**. No Android SDK build or hardware test was performed here. Python/GLES test is not proof of Kotlin parity. No FPS or resemblance percentage claimed.
- Test on real device: frontal/±20°/±40° yaw, pitch and roll; blink/mouth opening/talking; front/rear switch, face lost/reacquired; still and video alignment; Tier A/B/C; record frame p95 and check eye/mouth/face boundaries. Compare against the existing baby-face filter and tune profile before accepting.
