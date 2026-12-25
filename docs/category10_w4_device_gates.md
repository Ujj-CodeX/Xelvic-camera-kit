# Category 10 W4 — Device Verification Gates (P-W4.5)

- **Date:** 2026-12-25
- **Scope:** device-only half of `docs/category10_w4_facial_texture_transfer_plan.md` **P-W4.5**
  (verification and device gates) for selective facial texture transfer (`material.facialTransfer@1`,
  P-W4.0–P-W4.4).
- **Status:** **Checklist documented; device gates not yet executed.** The headless CI half is in
  `app/src/test/java/com/example/Category10W4VerificationGatesUnitTest.kt` and the four earlier
  `Category10W4*UnitTest` classes; record device evidence in §5 before claiming device parity.
- **Preserved contracts:** P-W4.0–P-W4.4 (per-face isolation, preview/photo/video parity, tier
  policy/defaults), W1 multi-face photo parity, W2 animation isolation, Category 8 R0–R7, and the
  CPU-fallback authored-texture rule (no CPU bitmap extraction).

---

## 1. Automation split

| Half | What it proves | Where |
|---|---|---|
| CI (headless) | manifest/validation for all three regions and targets; GLSL ES 3.00 structural compile on the software-GLES harness; uniform/flag/camera-binding forwarding for face mesh, PNG sprite and GLB model; single/multi-face state isolation; CPU fallback authored texture + `facialTransferUnavailable`; tier C reduce/disable and authored fallback; no `glReadPixels`/`Bitmap` in the live transfer path | `Category10W4*UnitTest` (5 classes) |
| Device (this runbook) | visual alignment, feathered edges, blink/talk tracking, front/rear mirror, live/still/video parity, two-face isolation, Tier C/low-end fallback, frame pacing and GPU allocation counters | §2–§5 below |

Focused CI command (no full suite):

```powershell
& "$GD\gradle.bat" :app:testDebugUnitTest `
  --tests "com.example.Category10W4*" `
  --tests "com.example.Category10W1*" `
  --tests "com.example.Category10W2*" `
  --tests "com.example.Category8R*" `
  --tests "com.example.StillPipelineStep9UnitTest" `
  --tests "com.example.Phase5GlbMorphSkinningUnitTest" `
  --console=plain --offline
python tools/check_hardcoding.py
```

---

## 2. Fixtures and device matrix

Required test packages (not shipped as production filters):

1. **Face-mesh transfer package** — `faceTexture@1` material with `transfer.source` set to each of
   `left_eye`, `right_eye`, `mouth`; `strength` 0.8, `feather` 0.2.
2. **PNG sprite transfer package** — `unlit@1` sprite with `transfer` (complete eye/mouth region).
3. **GLB character transfer package** — cat/husky-style model with `transfer` and W2 morph/joint
   bindings (blink `eyeBlinkLeft/Right`, jaw `jawOpen`).
4. **Two-face package** — shared effect with a transfer material, capped at two tracked faces.
5. **Tier policy packages** — same transfer package with tiers:
   - `B`: `paramOverrides` `facialTransfer.strength = 0.25`
   - `C`: `disablePasses` `["facialTransfer"]` (and a variant with strength 0)
6. **Budget package** — `budgets.maxFrameMsP95` declared on a transfer package.

Device matrix (see `category8_device_golden_gates.md` §3 for the shared matrix):

- GPUs: at least one Adreno, one Mali, one PowerVR/other; record renderer/vendor and
  `GL_MAX_SAMPLES`.
- Tiers: A, B and C; include one **low-end device** (governor starts Tier B) and one device that
  reports `GpuClass.LOW` (ceiling capped to Tier B).
- Cameras: front and rear.
- Outputs: live preview, still photo (EGL offscreen), MP4 recording.
- Faces: single face and two faces.
- Composition: Path A (`TRANSPARENT_OVERLAY`) and Path B (`SINGLE_SCENE_GL`) where available.

Fixtures should exercise a **high-contrast asymmetric target** (e.g., one eye painted a distinct
colour, mouth corners marked) so mirroring, crop, orientation and per-face isolation are visible
without instrumentation.

---

## 3. Gate table

| ID | Phase | Requirement | Pass criteria | Headless coverage | Device check |
|---|---|---|---|---|---|
| `W4-G1` | P-W4.5 | Manifest/compile/validation | All three sources validate and compile on faceMesh/sprite/model; absent `transfer` is backward compatible | `Category10W4FacialTransferContractUnitTest`, `Category10W4FaceTransferUnitTest`, `Category10W4VerificationGatesUnitTest` | Package installs and renders in the app |
| `W4-G2` | P-W4.5 | Transfer shader compile | `programFaceTextureTransfer` and `...Log` link; shaders pass structural GLSL ES 3.00 validation on the software-GLES harness | `Category10W4VerificationGatesUnitTest.transferShadersCompileOnSoftwareGlesHarness` | No shader compile/link errors in logcat on device; program active during transfer draw |
| `W4-G3` | P-W4.5 | Uniform/flag forwarding | Camera source bound on the correct texture unit; `uHasTransfer`/`uHasTransferMask`, strength, feather and frame forwarded; inactive draw clears flags and camera binding | `Category10W4VerificationGatesUnitTest.spriteAndModelRenderersForwardTransferUniformsAndCameraBinding`, `faceMeshRendererForwardsTransferMaskAndCameraUniforms` | Inspect captured frame: transfer appears only inside region when active and authored texture when inactive |
| `W4-G4` | P-W4.5 | No CPU extraction in live path | No `glReadPixels`, `copyPixelsFromBuffer` or `Bitmap.createBitmap` in live transfer sources | `Category10W4VerificationGatesUnitTest.liveTransferPathHasNoCpuBitmapExtractionOrReadback` | Perfetto/AGI: no CPU bitmap upload/readback per frame during live preview; CPU fallback is photo-only |
| `W4-G5` | P-W4.5 | Face-mesh transfer alignment | Complete left-eye, right-eye and mouth regions transferred with feathered edges (no hard cut); tracks at yaw/pitch/roll ±40°; front and rear single-stage mirror respected; `strength=0` disables | `Category10W4FaceTransferUnitTest`, `Category10W4MultiFaceParityUnitTest` (frame mapping) | Visual capture at 0°, yaw ±40°, pitch ±40°, roll ±40°; front & rear; compare eye/mouth corners to tracked landmarks; check no hard edge |
| `W4-G6` | P-W4.5 | PNG + GLB character transfer with W2 animation | Cat/husky GLB and PNG sprite show user's eyes/mouth moving with blink/jaw morph; authored texture outside region unchanged; W2 morph/skin/joint output unchanged when `transfer` absent | `Category10W4CharacterTransferUnitTest`, `Category10W2PoseIsolationUnitTest` | Blink and open-jaw capture on both assets; ensure transferred region follows morph; compare no-transfer output to pre-W4 baseline |
| `W4-G7` | P-W4.5 | Multi-face isolation | Two faces in live preview each show their own eyes/mouth pixels; no cross-face bleed; moving/blinking one face does not move the other's region | `Category10W4MultiFaceParityUnitTest` (per-face frames/mask keys/smoothers), `Category10W1MultiFaceRenderUnitTest` | Two distinct painted faces; move/blink one; verify other face's transfer unchanged; inspect mask RT names if logged |
| `W4-G8` | P-W4.5 | Still photo parity | Two-face still photo matches live transfer per face for crop, orientation, front/rear mirror; photo EGL uses independent camera-source copy (no feedback diagnostics) | `Category10W4FacialTransferContractUnitTest` (alias reject), `Category10W4MultiFaceParityUnitTest` (plumbing/state), `Category10W1StillMultiFaceUnitTest` | Capture still with one face and two faces, front & rear, 720p/1080p-sized outputs; compare per-face eye/mouth alignment against live preview; check no framebuffer feedback warnings |
| `W4-G9` | P-W4.5 | Video parity | MP4 frame from scene FBO contains the same transfer as preview, including while recording (capture resolution differs from preview) | `Category10W4MultiFaceParityUnitTest.previewPhotoAndVideoShareIndependentCameraSourcePlumbing` | Record 3 s with transfer on (single and two faces); extract frames; compare transfer region with simultaneous preview capture; verify no stretch/crop drift |
| `W4-G10` | P-W4.5 | Tier policy and low-end fallback | Tier C `paramOverrides` reduces strength deterministically; `disablePasses`/strength 0 disables transfer and renders authored texture; low-end device Tier B uses B override; defaults keep authored strength on A/B/C | `Category10W4PerformanceTierPolicyUnitTest` | Run Tier A, B, C packages and low-end device/LOW GPU profile; confirm reduced strength vs authored fallback; confirm no transfer mask evaluation when disabled |
| `W4-G11` | P-W4.5 | Performance and allocation | Frame p95 unchanged within noise vs transfer-off baseline; one extra camera sample per transfer fragment; no new RT allocated; `GlbPoseState`/per-face buffer counts unchanged; camera source resident | `Category10W4PerformanceTierPolicyUnitTest` (RT model/runtime buffers unchanged); `Category9Phase2BudgetContractUnitTest`, `Category9Phase2RuntimeArbitrationUnitTest` | Perfetto p50/p95 over 10-minute steady run (transfer on vs off, same package); AGI/RenderDoc draw count, RT list and texture memory show no new RT; verify camera source texture allocated once |
| `W4-G12` | P-W4.5 | CPU fallback contract | Authored texture rendered, `facialTransferUnavailable` true for any transfer material on primary or additional face; no CPU pixel readback | `Category10W4MultiFaceParityUnitTest.cpuFallbackKeepsAuthoredTextureAndFlagsTransferForEveryFace`, `stillPhotoReportsTransferUnavailableOnlyWhenPackageUsesTransfer` | Force fallback (if exposed) or inspect fallback output; confirm authored texture and telemetry flag for single/two-face |
| `W4-G13` | P-W4.5 | Single-face no-transfer invariance | Package without `transfer` renders unchanged from pre-W4 behavior | `Category10W4FacialTransferContractUnitTest.defaultTransferValuesAndAbsentBlockAreBackwardCompatible`, `Category10W4CharacterTransferUnitTest` | Compare screenshots/recording of no-transfer package against baseline build; expect no pixel/delta regression |

---

## 4. Device procedure

1. Build and install the debug APK (`:app:assembleDebug --offline`, `adb install -r ...`); record
   build time and package ids in the evidence directory.
2. Pin display brightness/refresh rate and keep airplane mode as in
   `category9_device_validation_procedure.md` §2.1; one device class per session.
3. For each fixture package: open preview, capture baseline (`strength=0` or transfer-off build)
   and transfer-on still images at 0°, yaw ±40°, pitch ±40°, roll ±40° for front and rear cameras.
   Save raw stills and preview frames under `device_evidence/<date>-w4/<gate-id>/`.
4. Run the two-face fixture: paint/mark each face distinctly; capture live preview and still while
   moving/blinking one face; verify no cross-face bleed.
5. Record 3 s video with transfer on; extract frames with `ffmpeg` and compare with simultaneous
   preview stills; verify recording-resolution output has the same transfer mapping.
6. Run the tier B reduced-strength and tier C disabled packages on Tier A/B/C devices and a low-end
   device; capture outputs and logcat lines showing effective tier and `facialTransferUnavailable`
   where applicable.
7. Performance run: 10-minute steady preview with transfer-on and transfer-off builds/packages;
   capture Perfetto trace (`tools/perfetto_phase0.cfg`) and AGI "Frame Timeline / GPU activity"
   counters; compare p50/p95 frame time, draw calls, render-target list and texture memory.
8. Run the CPU fallback (if a fallback injection path exists on the test build or via forced
   fallback unit harness) and record authored-texture output and `facialTransferUnavailable`.
9. Ledger each gate `PASS`/`FAIL`/`N/A` with evidence paths in §5. Any visual misalignment, bleed,
   feedback-loop warning or new RT allocation fails the gate; record device, GPU, build and package
   versions.

---

## 5. Result template

```text
Device:            <model / Android version>
GPU:               <renderer / vendor / GLES version / GL_MAX_SAMPLES>
Build:             <git/workspace id, APK build timestamp>
Package ids:       <W4 face / sprite / model / two-face / tier B / tier C / budget>
Tester / date:     <name> / <YYYY-MM-DD>

Gate      Result (PASS/FAIL/N/A)   Evidence path / notes
W4-G1     ...
W4-G2     ...
...
W4-G13    ...

Performance delta (transfer-on vs transfer-off):
  p50 ms: <on> vs <off> (delta <noise threshold>)
  p95 ms: <on> vs <off>
  Draw calls: <on> vs <off>
  RT bytes / texture memory: <on> vs <off> (must be unchanged in RT count/bytes)
  CPU readback/upload per frame: <none expected>

Residual risks / notes:
  ...
```

---

## 6. Not covered / deferred

- Device execution is **not** run as part of this change; all gates above remain open until
  evidence is recorded.
- P-W4.4 headless performance acceptance does not include a device frame-time profile; `W4-G11`
  closes that on hardware.
- Audio/viseme lip-sync (W3), generative face swap and CPU-fallback transfer emulation remain
  explicit non-goals.
