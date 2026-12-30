# XACA — End-to-End Camera and Rendering Pipeline Audit

**Date:** 29 December 2026 (IST)  
**Repository:** Ujj-CodeX/Xelvic-camera-kit  
**Branch:** XACA  
**Verified remote revision:** [`8ac932b8bcf474ea21c8c96a18dde8567bcd0a30`](https://github.com/Ujj-CodeX/Xelvic-camera-kit/commit/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30)  
**Audit:** read-only source inspection; no runtime code, package, tests or branch modified. No device test or build executed during this audit.

## 1. Scope and evidence rules

This report records the actual source at the pinned remote revision above. A fresh GitHub head lookup returned the same revision on the audit date. Local unpublished standalone migration changes are not visible here. The next inspection must reconcile each finding against the actual local worktree rather than assuming it is still present.

- **CONFIRMED DEFECT:** implementation contradicts an identifiable runtime invariant. Device verification is required to establish the real-world manifestation, not to establish the source-level contradiction.
- **CONFIRMED GAP:** an architecture capability or ownership contract is incomplete in the inspected implementation.
- **INTENTIONAL LIMITATION:** a documented implementation choice, not automatically a bug.
- **DEVICE-ONLY:** a metric or visual manifestation not established by source inspection.

No claims of GPU cost, Snapdragon/Mali performance, tracking lag magnitude, Snapchat parity or hardware acceptance are made without recorded device evidence. No invented bug IDs are used; A01–A12 are audit references, not existing repository BUG identifiers.

## 2. Actual pipeline

```text
CameraX bind (CameraController)
  ├─ Preview SurfaceRequest → CameraInputSurface / SurfaceTexture (OES)
  │    → frame transform (crop, rotate, mirror)
  │    → CompositionSurface camera copy / scene FBO
  ├─ ImageAnalysis → CameraSession → MediaPipeFaceGeometryProvider
  │    → SignalPipeline / MultiFaceSignalChain
  │    → predicted FaceState(s)
  └─ ImageCapture → JPEG bitmap → StillPipeline
       → rotate, center crop / mirror → fresh still inference (up to 2 faces)
       → photo-owned CompiledEffect copies and SceneEvaluator(s)
       → OffscreenRenderer (EGL; CPU fallback)

FilterRepository → validate / compile → DeviceCapabilitySnapshot
  → ExecutionPlanResolver → SelectivePreloadPlanner
  → PackagePreloader prepare → GPU upload → readiness / activation
  → RuntimeExecutionSnapshot → CompositionSurface
  → resolved visual config + approved runtime post-scale controls
  → SceneEvaluator / RenderGraph
  → camera pixel operations / occluders / opaque / transparent / post
  → final scene FBO
     ├─ screen preview + separate display-only overlay
     └─ VideoRecorderPipeline → encoder input Surface → MediaCodec / muxer
```

The live and video paths share the rendered scene texture. Still output is intentionally re-rendered from ImageCapture at its own resolution, not simply a screenshot of preview. The consistency goal is the same authored appearance, transform semantics, effect state and capture policy—not byte-identical preview and high-resolution photo pixels.

## 3. Findings ledger

| ID | Classification at audited revision | Severity | Area |
|---|---|---|---|
| A01 | Confirmed gap | High | Debug-only XACA, parallel legacy path |
| A02 | Confirmed defect | High | GLB identity collision / false readiness |
| A03 | Confirmed gap | High | Selective resource ownership not end-to-end |
| A04 | Confirmed gap | High | Capability evidence not supplied to resolver |
| A05 | Confirmed defect | High | Empty recording pin bypass, mutable live requirements |
| A06 | Confirmed defect | High | Activation check/commit race window |
| A07 | Confirmed gap | High | Still decode/crop and known BUG-09 baseline |
| A08 | Confirmed gap | High | Silent capture fallback and save policy |
| A09 | Confirmed gap | Medium | Overlay config propagation bypass |
| A10 | Confirmed gap | Medium | Filter-switch preparation/upload latency ownership |
| A11 | Intentional limitation | Medium | Tracking experiments and optical-flow scope |
| A12 | Device-only acceptance | — | Real frame pacing, image parity, resource cost |

Severity reflects architectural consequence, not measured frequency or observed hardware harm. Keep A01 migration delivery separate from the remaining fixes unless explicitly approved.

## 4. Detailed source-backed findings

### A01 — XACA is not yet the sole production runtime

**Evidence.** [XacaRuntime.kt:15–24](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/capability/XacaRuntime.kt#L15-L24) defaults activation to BuildConfig.DEBUG and clamps the setter to false for release. [CameraScreen.kt:529–559](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/ui/CameraScreen.kt#L529-L559) synthesizes a legacy runtime snapshot when an effect exists without a plan. [CompositionSurface.kt:802–824](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/CompositionSurface.kt#L802-L824) chooses pinned config for a planned frame and separately handles the legacy path.

**Actual gap.** Standalone migration is not present at this remote revision. Debug activation logs indicate snapshot application, not proof of a fully rendered frame. [TierPolicy.kt:65–77](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/governor/TierPolicy.kt#L65-L77) also returns a config with tierId="A"; that compatibility representation is not an independent device performance selection.

**Acceptance:** release and debug share one validated xfilter/4 activation path; normal camera is plan-free; no legacy snapshot synthesis or mutable tier appearance decisions; unsupported packages excluded from usable catalog. Do not delete thermal, memory or tracking safety.

### A02 — GLB cache identity is asset-local, not resource-global

**Evidence.** [RenderGraph.kt:207–208](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/RenderGraph.kt#L207-L208) holds models and generations in maps keyed by String asset ID. [RenderGraph.kt:715–718](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/RenderGraph.kt#L715-L718) readiness tests key and context generation. [RenderGraph.kt:746–757](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/RenderGraph.kt#L746-L757) returns early for an existing ID in the same EGL generation without comparing the file. [RenderGraph.kt:3083–3096](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/RenderGraph.kt#L3083-L3096) actual model draw resolves by the same bare asset ID. [PackagePreloader.kt:513–515](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/pkg/PackagePreloader.kt#L513-L515) uses that readiness predicate for activation.

**Confirmed failure mechanism:** package A declares local ID X for one GLB; package B declares X for a different GLB. If A is loaded first in the same context, B's upload can return early and readiness returns true. B's render can then resolve A's model. No requirement for globally unique package-local asset IDs was established.

An additional readiness weakness: the lazy draw path at RenderGraph 3092 caches an empty GlbModel if loading fails. Key existence and generation do not prove successful usable model upload.

**Impact:** wrong or empty model may be drawn; false GPU readiness; previous models retained beyond the texture invalidation logic. These are reachable source mechanisms, not reported reproduction results.

**Correction:** one immutable physical resource identity (content hash or validated package/version/path + representation + EGL generation), shared by preload, readiness, draw, velocity, custom model paths and deletion. Keep ownership/leases across in-flight frames and captures. Reject failed/empty loads rather than caching them as successful.

**Acceptance:** two packages with the same local ID but different content render the correct model; failed model upload cannot activate; switch A→B→A and context recreation restore the correct resource. Account for models in memory ownership and eviction.

### A03 — Selective preload does not constrain restore and execution everywhere

**Evidence.** [SelectivePreloadPlan.kt:70–86](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/capability/SelectivePreloadPlan.kt#L70-L86) validates execution entries and begins constructing selected assets. [PackagePreloader.kt:696–706](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/pkg/PackagePreloader.kt#L696-L706) stores the selected IDs and pinned plan but retains the original compiled effect. [RenderGraph.kt:680–695](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/RenderGraph.kt#L680-L695) restores every asset in effect.assets.values. [OffscreenRenderer.kt:906–918](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt#L906-L918) invokes that full-effect restoration for primary and additional faces. Actual model draw reads effect.assets (RenderGraph 3083).

**Actual gap:** the selective resource closure is not the sole source of truth across all render/restore paths. The inspected plan-backed visual configuration is constructed from the authored config plus post-scale controls ([CompositionSurface.kt:807–819](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/CompositionSurface.kt#L807-L819)); the selected execution mapping is not shown driving concrete alternative implementations there. Preloading different assets does not itself make the renderer select those variants.

**Correction:** compile or bind a plan-specific executable graph and immutable resource closure. Use the same closure for warmup, lazy draws, video, fresh photo and context restoration. Do not merely filter the initial upload queue. Keep transitive required resources and actual graph dependencies.

**Acceptance:** test universal and second compatible variant with distinct asset IDs and executing resources. Verify selected draw bindings and upload sets, no unselected asset loading during restore/photo, all required effects retained. Reject missing references before activation.

### A04 — Device intelligence and runtime adaptation are not yet fully connected

**Evidence.** [FilterRepository.kt:375–382](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/repository/FilterRepository.kt#L375-L382) calls resolve without resourceEvidence. [ExecutionPlanResolver.kt:42–49](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/capability/ExecutionPlanResolver.kt#L42-L49) defaults that parameter to emptyList(), and [ExecutionPlanResolver.kt:175–186](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/capability/ExecutionPlanResolver.kt#L175-L186) chooses universal when cost evidence is unavailable. This is intentionally fail-closed rather than inventing a device cost.

[TierPolicy.kt:65–77](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/governor/TierPolicy.kt#L65-L77) produces full authored appearance, no scale overrides and no AA/OIT shedding. [CompositionSurface.kt:814–819](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/CompositionSurface.kt#L814-L819) applies only certified runtime controls delivered by the selected plan.

**Actual gap:** capability checks work, but the measured cost-based selection route is not supplied with per-variant evidence at this call site. A successful universal activation is not evidence that a lower-cost equivalent variant has been selected. An expensive package without approved controls retains authored work.

**Correction:** connect measured/provenanced resource evidence, contract-equivalent variants, and approved post-scale controls. Keep unknown values unknown. Never add fake certs, disable required effects or hardcode a high tier. Optimize the workload before reducing the user-visible look.

**Acceptance:** measured known evidence can select a certified efficient variant; unknown evidence selects conservative universal (or explicit unsupported); same plan runs across outputs; controlled hardware A/B demonstrates visual equivalence and improvement. No claimed speedup based only on this source gap.

### A05 — Recording pin does not fully isolate actual recording state

**Evidence.** [XelvicGlSurfaceView.kt:1176–1186](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt#L1176-L1186) selects a pinned recording snapshot only if its effect is non-null, then falls back to live snapshot/effect. Therefore an explicit Normal/no-effect recording pin is not preserved by this selection logic. [CameraScreen.kt:1297–1313](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/ui/CameraScreen.kt#L1297-L1313) carousel callbacks can still select/deselect. [CameraScreen.kt:529–559](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/ui/CameraScreen.kt#L529-L559) applies tracker requirements from the live effect. [PackagePreloader.kt:859–866](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/pkg/PackagePreloader.kt#L859-L866) replacement invalidates previous texture paths. [XelvicGlSurfaceView.kt:460–467](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt#L460-L467) asynchronous recording initialization reads and pins effect snapshot and control state on its caller thread, not as one UI start transaction.

**Confirmed invariant breach:** pinned Normal can become the live filter; live selection and tracker requirements can differ from the pinned recorded scene. Old resources can be invalidated while a previous snapshot remains in use. Exact impact depends on event timing and resource reload.

**MVP correction:** pin the complete state (including explicit Normal) at the start request, hold resource leases, disallow incompatible selection/camera/config changes during STARTING and RECORDING, and use tracker requirements belonging to the rendered plan. For a future supported live-switch policy, introduce ordered frame-boundary epochs instead of contradictory pins.

**Acceptance:** Normal→attempted filter switch; filter→attempted deselect/switch; start request with racing selection; recording with context loss; compare actual frame plan, control state, tracker needs and resource ownership.

### A06 — Plan activation has a check/commit race window

**Evidence.** [FilterRepository.kt:458–488](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/repository/FilterRepository.kt#L458-L488) takes a pending record under a lock, calls preloader activation outside that lock, checks whether selection is still current under the lock, then later reacquires lock to clear pending and publishes the snapshot. Preloader commits/invalidates old resources before the repository's still-current check (PackagePreloader 852–866).

**Confirmed concurrency gap:** current-generation checking and publication are separate critical sections. A new pending selection can arrive between the check and clear/publication. A successful but superseded lower-layer activation is also possible before the repository rejects its publication. This breaks the single transaction boundary invariant; no real race frequency is asserted.

**Correction:** coherent activation transaction owned by one actor or lock/protocol, with the latest generation revalidated at publish and resource retirement only after successful upper-layer commit; never clear a newer pending generation. Preserve previous valid state on failure. Avoid holding a UI lock across GL upload.

**Acceptance:** deterministic interleaving/barrier tests for A→B→C, cancellation at readiness, context loss and stale completion. Prove no publication or resource invalidation crosses into a newer request.

### A07 — Camera and still crop/rotation ownership needs closure

**Evidence.** [CameraInputSurface.kt:298–316](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/capture/CameraInputSurface.kt#L298-L316) explicitly contains the temporary pre-BUG-09 device A/B baseline revert. Existing verification records identify four unresolved BUG-09 transform tests; they were not rerun here. [CameraController.kt:866–875](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/camera/CameraController.kt#L866-L875) analysis uses ImageProxy crop dimensions; [CameraController.kt:1027–1039](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/camera/CameraController.kt#L1027-L1039) still passes bitmap, rotation and target aspect. [CameraController.kt:1090–1095](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/camera/CameraController.kt#L1090-L1095) JPEG decode does not apply ImageProxy.cropRect in that method. [StillPipeline.kt:251–257](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/photo/StillPipeline.kt#L251-L257) applies center crop.

**Actual gap:** preview/analysis/still do not demonstrably consume one common explicit viewport transform descriptor. ImageCapture crop metadata must be reconciled with the decoded JPEG's actual coordinate domain before applying another crop. Do not assume crop is always lost (camera/JPEG behavior matters), nor apply it twice. The known temporary BUG-09 baseline is a verified open source condition.

**Correction:** one documented geometry owner for raw buffer rotation, CameraX crop, viewport aspect/orientation, single mirror, landmark mapping and image export. Freeze capture generation and geometry together at shutter. Check EXIF/JPEG and sensor geometry explicitly.

**Acceptance:** 0/90/180/270 degrees; front/rear; asymmetric crop; off-center faces; non-9:16 and relayout; preview/analysis/still/encoder matching geometry. Do not restore a broken matrix fix merely to make tests green.

### A08 — Photo fallback can change the saved appearance without an explicit quality decision

**Evidence.** [OffscreenRenderer.kt:807–834](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/photo/OffscreenRenderer.kt#L807-L834) uses CPU fallback after EGL failure. [StillPipeline.kt:497–519](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/photo/StillPipeline.kt#L497-L519) returns backendUsed and facialTransferUnavailable metadata. [CameraScreen.kt:471–482](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/ui/CameraScreen.kt#L471-L482) saves any non-null result without gating on these fields; the special notification is a no-face retake case. [CameraController.kt:1066–1080](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/camera/CameraController.kt#L1066-L1080) can use previewBitmap if ImageCapture did not return a result. CameraScreen 457–469 obtains this from PreviewView.bitmap; the single-scene GL architecture can use a separate camera surface, so this is not a verified substitute for the current composited camera image. [CameraController.kt:1090–1095](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/camera/CameraController.kt#L1090-L1095) substitutes a newly allocated blank bitmap when JPEG decode returns null.

**Confirmed policy gap:** a valid returned object does not imply required effects were rendered. CPU facial transfer fallback uses authored texture, not live camera features. Decoder failure can also be converted into an image instead of a reported capture failure. These code paths do not guarantee a faithful saved photo.

**Correction:** explicit capture outcome / contract gate; save a successful fully contracted render, allow equivalent fallback only when it preserves required effects, otherwise retake/fail visibly. Do not fabricate an image. Preserve fresh still inference and photo runtime isolation; keep deliberate no-face policies. Verify actual MediaStore outcome and capture metadata.

**Acceptance:** inject JPEG failure, EGL failure, unsupported transfer, missing texture, no-face and context loss. No false 'photo saved' or silent substitution of required output. Real front/rear photo capture still matches approved appearance.

### A09 — Display-only overlay path re-resolves visual config

**Evidence.** [CompositionSurface.kt:1891–1897](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/CompositionSurface.kt#L1891-L1897) calls renderOverlayOnly without tierConfig or governor. [RenderGraph.kt:1825–1840](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/RenderGraph.kt#L1825-L1840) defaults both arguments to null and resolves config. [RenderGraph.kt:1784–1791](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/RenderGraph.kt#L1784-L1791) then uses the legacy adapter.

**Actual gap:** this invocation bypasses the frame's pinned visual config. Even if xfilter/4 has no tier overrides and output happens to match, config ownership is inconsistent. Display-only overlays being excluded from photo/video is intentional Category 8 capture policy, not a defect.

**Correction:** propagate the resolved immutable frame configuration. Keep developer chrome and UI overlays out of saved media; put intended capturable content into the scene graph.

**Acceptance:** verify the same visual config at all consumers; confirm display-only overlays remain excluded; demonstrate intended PNG/overlay content uses the correct capture target.

### A10 — Filter preparation is synchronous at the selection boundary; GL work is count-bounded

**Evidence.** [CameraScreen.kt:1306–1313](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/ui/CameraScreen.kt#L1306-L1313) directly calls selectFilter. [FilterRepository.kt:407–413](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/repository/FilterRepository.kt#L407-L413) invokes preparePlanActivation synchronously. [PackagePreloader.kt:659–674](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/pkg/PackagePreloader.kt#L659-L674) performs decode staging as part of preparation. [XelvicGlSurfaceView.kt:1203–1213](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/XelvicGlSurfaceView.kt#L1203-L1213) drains at most one GPU upload per frame. [RenderGraph.kt:746–757](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/RenderGraph.kt#L746-L757) GLB loading is performed inside the GL-thread preload call.

**Actual gap:** one upload/frame is a count budget, not a time budget; and preparation on the selection call path need not meet a UI frame deadline. Shader/resource caching and existing WS-7 prioritization are useful; this report does not establish exact measured hitch cost.

**Correction:** cancellation-aware CPU preparation off UI thread; bounded GL tasks with actual measured upload time, generation identity and readiness. Avoid loading unselected neighbors or doing avoidable file parsing in a draw. Preserve GL-thread ownership—do not move GL calls blindly to a CPU worker.

**Acceptance:** record selection-to-ready LAT, main-thread stall, GL upload duration and first completed frame; test failed/superseded requests. Do not infer these metrics from one log or the count limit.

### A11 — Tracking feature state, not a new tracker diagnosis

**Evidence.** [SignalPipeline.kt:48–80](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/signal/SignalPipeline.kt#L48-L80) prediction true, region rigidity false, flow-motion adaptation true. [CameraSession.kt:698–723](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/capture/CameraSession.kt#L698-L723) dense flow off with no effect, enabled with an active effect; multi-face max retained on the active-effect path. [MediaPipeFaceGeometryProvider.kt:3687–3691](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/perception/MediaPipeFaceGeometryProvider.kt#L3687-L3691) dense flow output is conditional on primary face (faceIndex == 0).

**Interpretation:** MediaPipe and signal processing are already present. Flow-assisted adaptation is available under valid conditions; primary-only flow is a real scope limitation, not evidence of a tracking failure. Region rigidity is an opt-in candidate, not automatically a fix for every attachment. No requirement to replace MediaPipe or reduce multi-face support.

**Separate tracking acceptance:** timestamp-aligned detector-result age, render prediction horizon, jitter at rest, lag under known fast motion, yaw/pitch/roll/mirror, two faces, loss/reacquisition, rigid GLB anchor stability. Compare controlled A/B on actual devices. Beauty occlusion query is a workload optimization, not a tracking-latency mechanism. Do not enable optional features during standalone migration just to claim improvement.

### A12 — Real output quality and workload remain hardware gates

**Preserved foundation:** [CompositionSurface.kt:1930–1940](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/CompositionSurface.kt#L1930-L1940) presents sceneColorTex; [CompositionSurface.kt:1972–1979](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/CompositionSurface.kt#L1972-L1979) passes scene FBO and texture with sensor timestamp to recorder. This is the correct preview/video shared scene architecture. [CompositionSurface.kt:1785–1810](https://github.com/Ujj-CodeX/Xelvic-camera-kit/blob/8ac932b8bcf474ea21c8c96a18dde8567bcd0a30/app/src/main/java/com/example/engine/render/CompositionSurface.kt#L1785-L1810) also shows a camera-copy and scene-population path; a separate camera texture is required by some custom passes and facial-transfer readers. Eliminate it only when dependency analysis proves no reader requires it, and when actual measured benefit exists.

**Outstanding:** no observed actual GPU frame time, encoder frame rate/bitrate, 10-minute thermal/memory behavior, capture parity, or tracking quality for the latest local standalone migration. Source inspection alone does not establish an FPS improvement or Snapchat-equivalent stickiness.

## 5. Local inspection instructions for Antigravity

1. Verify `git branch --show-current`, `git rev-parse HEAD`, `git status --short`. Use current local code and diff as authority; this file is a pinned baseline.
2. Trace reachable calls for debug and release from camera opening, selection, readiness, per-frame rendering, capture/record stop, background/resume, context recovery and final file save. Include actual transform and texture ownership, not just conceptual stages.
3. Reconcile A01–A12 individually. For each issue report one of CONFIRMED, FIXED (with exact new source), NOT APPLICABLE (with proof), or DEVICE TEST REQUIRED (metric only). Include current file/line ranges, concrete invariant, reachable cause, existing tests and missing tests. If code is insufficient to prove a bug, state the exact missing evidence rather than using speculative language.
4. Audit direct legacy tier references for actual reachable runtime use; distinguish dead/test/historical references from production behavior. Verify variant execution and resource closure in actual draw bindings, not just manifest parsing and plan logs.
5. Trace original frame timing/crop/mirror, tracking timestamp alignment, per-face state, GL context generation, bounded work and capture state. Verify all safety and previously implemented Category 8/9/10 contracts are preserved.
6. Produce a concise prioritized defect list plus detailed pipeline flow, file-level evidence matrix, minimal fix scopes and acceptance tests. Do not modify code, run broad repetitive builds, commit or push during this inspection.

## 6. Recommended closure order

1. Finish and verify A01 standalone XACA migration.
2. Reconcile and fix A02/A03 resource identity and executable plan closure (one resource workstream).
3. Fix A06 activation transaction and A05 recording/capture resource leases.
4. Resolve A07/A08 capture geometry and output contract; A09 overlay propagation in its related scope.
5. Close A04/A10 evidence-driven optimization and switch path cost without appearance loss.
6. Assess A11 as a dedicated tracking workstream. Run A12 integrated real-device acceptance.

Device acceptance should cover Normal, natural beauty, Rose Bloom GLB and a character facial-transfer filter; still/video and two-face cases; front and rear, all orientations, rapid filter switches, context recovery, controlled lighting and 10-minute soak. Reuse existing Category 9 evidence tools and record exact build/commit, enabled features, device, conditions and plan identity. Report unavailable metrics as NOT RUN, never zero or PASS.

**Final decision:** no engine rewrite warranted. The pinned source contains useful rendering, inference and capture foundations, but resource identity, executable plan ownership, transaction boundaries and capture output invariants must be closed before calling the architecture production-ready. This is a source-based audit and backlog, not a record of completed fixes or device acceptance.

