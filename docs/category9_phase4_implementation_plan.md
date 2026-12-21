# Xelvic Category 9 — Phase 4 Implementation Plan
## CPU/GPU Optimization Debt, BUG-02 Beauty Resolution & Rendering-Contract Validation

- **Date:** 2026-12-17
- **Authoritative scope:** `category9_snap7_performance_audit.md` §9 **Phase 4** and §7 **S3-3**, reconciled with the Phase 0–3 closure records, the current tree, and `bug_01_04_investigation.md`.
- **Status:** **P4.1–P4.8 headless verification executed (2026-12-21).** P4.6b remains **opt-in and disabled by default** until device validation. P4.8 headless gates recorded in §14.10; **all device/hardware gates remain outstanding**. BUG-01 and BUG-03 corrective implementations are in the tree but **device-unverified**. BUG-04 and all outstanding hardware gates are preserved.
- **Priority:** **BUG-02** — actual half/quarter-resolution beauty processing and canonical post-node tier-scale integration — is P4.1.
- **Preserved contracts:** Category 8 R0–R7 formats/pass order/MSAA/TAA/OIT, the 128 MB RT contract, the R0 compiled-render baseline, D4 single-plan publication, D5 spring rebase, D6 planes, D7 warm-up, Phase 0 telemetry ownership, Phase 3 resource-release and owner-target safeguards, BUG-01 GL-thread/context-generation rules, and the BUG-03 package calibration (`0.39 FW`). No BUG-04 anchor/smoothing work is in scope.

---

## 0. Reconciliation: Phase 4 requirements vs the current tree

### 0.1 What Phase 4 actually requires

The audit's Phase 4 deliverable set is:

1. `glInvalidateFramebuffer` / Don't-care on transient post/mask attachments.
2. Zero-draw / unused-output pass detection at compile time.
3. A shader precision lint gate.
4. Mipmap generation (or ASTC-with-mips) for cached textures **and** an ASTC authoring path for at least one shipped package.
5. Frustum/occlusion skip for fully-covered beauty passes.
6. The reference's texture/face-mask size guidance as validator rules.

Its acceptance is: a RenderDoc/AGI session confirms no unnecessary load/store on transient targets; the precision lint fails on `highp` colour/UV declarations; an ASTC package renders pixel-identically to its PNG sibling; overdraw on a multi-prop scene falls measurably against the R0 baseline.

### 0.2 Current state and gaps

| Requirement | Current state | Gap / action |
|---|---|---|
| **BUG-02 half/quarter beauty** | `PostRenderer` leases a half-res temp for `skinSoften`/`bilateral` (`PostRenderer.kt:1605-1614`) and a quarter-res temp for `softFocus` (`:1617-1626`), but the live draw always uses `glViewport(0, 0, viewportWidth, viewportHeight)` (`:1683-1714`) and the leased targets are read only for telemetry (`:1329`, `:1553-1554`). The existing beauty tests assert only the lease (`ChunkPrimitives2Cf1BeautyUnitTest.kt:282`, `:402`, `:721`). | **P4.1.** Make the scaled target real; plumb tier scale into canonical post nodes. This is the BUG-02 root cause confirmed in `bug_01_04_investigation.md` §3. |
| **Canonical post tier scale** | `PassGraph.resolveEffectiveScale()` resolves `passScaleOverrides` (`PassGraph.kt:244-253`), but the canonical post call passes only viewport dimensions (`RenderGraph.kt:1883-1902`; per-camera post at `:1398`). `PostRenderer.renderPass()` has no scale parameter (`:1531-1548`). Only custom passes receive `effectiveScale` (`RenderGraph.kt:1470-1477`; `PostRenderer.renderCustomPass :1768-1785`). | **P4.1.** Add a per-post-node scale planner and thread it through both canonical post call sites. |
| **Framebuffer invalidation** | No `glInvalidateFramebuffer` / `GL_DONT_CARE` usage in `app/src/main/java` (verified by exhaustive grep). | **P4.2.** Add a GLES3 transient-attachment policy with last-use points and a headless planner. |
| **Zero-draw / unused-output passes** | `PackageValidator` validates pass ids, asset refs, duplicate `$rt:` producers and read-after-write order (`PackageValidator.kt:610-662`). It does not count draws or detect an unread output. | **P4.3.** Add compile-time pass-usage analysis; WARN first, named diagnostics, mirror in `tools/validate_package.py`. |
| **Precision lint** | Mixed precision exists (`MaterialRegistry.kt:30/79/181/403/503`; `TaaRenderer.kt:34/59`; `PostRenderer.kt:980`), but no lint. `highp` is legitimate for TAA/depth/screen-space, so a blanket ban would be wrong. | **P4.4.** Add a source-shader lint with a narrow colour/UV rule and an explicit depth/TAA allow-list. |
| **Mipmaps** | **Already delivered for raster textures:** non-LUT uploads set `GL_LINEAR_MIPMAP_LINEAR` and call `glGenerateMipmap` (`TextureCache.kt:662-680`). GLB sampler mip filters are honoured. No test pins this. | **P4.5.** Add the missing regression test; do not re-implement. |
| **ASTC authoring path** | `AstcSupport` parses the 16-byte header and maps block sizes (`AstcSupport.kt:9-100`); `TextureCache` uploads `.astc` with `glCompressedTexImage2D` and falls back to a sibling PNG at level 0 (`TextureCache.kt:388-420`, `:593-640`). No shipped package ships `.astc`; `ImageDimensions` and the validators do not parse ASTC/WebP dimensions. | **P4.5.** Add ASTC header/dimension validation, one shipped ASTC asset with PNG fallback, and the device parity gate. |
| **Frustum/occlusion skip for beauty** | Canonical post nodes run whenever intensity > 0; there is no face-visible/coverage gate. `PostRenderer` evaluates a skin mask only when `faceState.isVisible` (`:1630-1644`), but still runs the effect if the mask is absent/empty. | **P4.6.** Add a conservative empty/fully-off-screen coverage gate for mask-driven beauty passes; no general occlusion-culling architecture. |
| **Texture / face-mask validator guidance** | Texture max 2048 and triangle caps exist (Phase 2; `PackageValidator.kt:74`, `:83`; `PackageBudgets.kt:295-313`). Face-mask size guidance is absent; ASTC/WebP dimensions are skipped by `ImageDimensions` (PNG/JPEG only). | **P4.7.** Add face-mask role/target WARN rules and ASTC/WebP dimension parsing; mirror in the standalone validator. |
| **R0 overdraw baseline** | R4a front-to-back opaque sorting and Early-Z gates exist (`RenderGraph.kt:1258-1269`; `DeviceGoldenGates.kt` R4a); the device overdraw gate is outstanding. | **P4.8.** Measure against the R0/R4a baseline; no new R4a code unless the measurement shows a regression. |

### 0.3 Deferred instrumentation prerequisites

Phase 4 acceptance cannot be turned green by JVM tests alone. These are recorded, not papered over:

1. **No per-pass GPU timing.** Phase 0 delivers frame-level `gpuFrameMs` only (`GpuFrameTimer`); `PassExecutionRecord.durationMs` is CPU dispatch time and is recorded around the CPU-side pass block (`RenderGraph.kt:1496-1509`). P4.1's device A/B therefore uses **frame-level GPU + frame p95 + RenderDoc pass inspection**, never a claimed per-pass GPU number.
2. **RenderDoc/AGI is manual.** There is no in-repo GPU debugger integration. P4.2/P4.6 acceptance requires a captured session on a device; the headless half can assert call plans and output invariants.
3. **Overdraw counter is device-only.** The `multi_prop` package is the scripted scene; the R0/R4a baseline must be captured on the same device/panel before/after.
4. **ASTC pixel parity is device-only.** The JVM layer can validate headers, dimensions, fallback selection and upload routing; it cannot decode ASTC.
5. **BUG-01 and BUG-03 remain device-unverified.** P4.1/P4.6 must not regress their contracts; they do not make them device-correct.
6. **BUG-04 is excluded.** No eyewear anchor or rigid-attachment work is in Phase 4.
7. **No per-pass GPU timer is added by Phase 4** unless a separate decision changes the instrumentation scope.

---

## 1. Scope and invariants

### 1.1 Workstreams

| Item | Deliverable |
|---|---|
| **P4.0** | Measurement baseline: post-scale telemetry/planner, scripted A/B and overdraw protocol, headless/device split |
| **P4.1** | BUG-02: actual half/quarter beauty processing + canonical post-node tier scale |
| **P4.2** | Transient attachment invalidation |
| **P4.3** | Zero-draw / unused-output compile-time validation |
| **P4.4** | Shader precision lint gate |
| **P4.5** | Mipmap regression + ASTC authoring/validation path |
| **P4.6** | Empty/fully-off-screen beauty coverage skip |
| **P4.7** | Texture/face-mask size validator rules |
| **P4.8** | Headless and device verification gates |

### 1.2 Invariants

1. **Category 8:** no change to RGBA8/R8/RGBA16F/D24/D24S8 formats, MSAA 2×/4×, rigid-only TAA, four-layer OIT, pass order, the 128 MB RT contract, or the R0 compiled baseline for no-scale packages.
2. **D4/D5:** post scales are read from the already-published `EffectiveTierConfig`; no new `QualityPlan` field and no extra epoch.
3. **Resource ownership:** every new scaled target is `RtPool`/`GlResourceOwner`-tracked; no GL deletion off the GL thread; context-generation guards from BUG-01 remain.
4. **Package schema:** no breaking `xfilter/3` change. `passScaleOverrides` already exists; face-mask rules start as WARN.
5. **Corpus:** all 16 packages validate unchanged unless a deliberate package-calibration step is approved.
6. **Telemetry ≠ policy:** invalidation, precision and pass-usage checks are diagnostics unless explicitly declared enforcement.
7. **No device claim** without a device run.

---

## 2. P4.0 — Measurement baseline and evidence protocol

**Deliverables.**
- A `PostScalePlanner` (pure) and per-node `postScale` telemetry, so the headless layer can prove the chosen scale before GL.
- A named A/B protocol:
  - BUG-02: `no_makeup_beauty` at Tier B with `skin_bilateral_smooth = 0.5`, `dreamy_soft_focus = 0.25` vs the same package forced to `1.0`.
  - Overdraw: `multi_prop` on the existing R0/R4a baseline scene; RenderDoc/AGI overdraw counter.
  - Capture length 30 s steady, same device/panel/thermal state; use the Phase 3 `capture_device_evidence.py --scenario steady` path.
- A record of which acceptance criterion is headless vs device (see §0.3).

**Acceptance.**
- The planner has headless tests for 1.0/0.5/0.25 and fallback.
- The A/B and overdraw commands are documented and produce artifacts; no threshold is called calibrated until the first device run.
- No rendering behavior changes in P4.0.

---

## 3. P4.1 — BUG-02: actual half/quarter beauty and canonical post tier scale

### 3.1 The defect in one line

The half/quarter `RtPool` targets are leased but never bound; the canonical post pass always draws at full viewport, and `passScaleOverrides` never reaches canonical post nodes.

### 3.2 Design

**Scale resolution.** For each canonical post node, resolve a scale in this order:

1. `tierConfig.passScaleOverrides[node.id]`
2. `tierConfig.passScaleOverrides["post:${node.id}"]`
3. `tierConfig.passScaleOverrides[normalizedPostEffect]` (e.g. `bilateral`, `softFocus`)
4. `1.0f`

Only effects on a deliberate allow-list are scalable in the first release: `skinSoften`, `bilateral`, `softFocus` (optionally `blur` after a visual gate). Legal scales: `1.0`, `0.5`, `0.25`; other values snap to the nearest supported scale and emit a diagnostic. This keeps the GL path bounded and testable.

**Render flow.**
- `RenderGraph` builds a `FloatArray` of scales aligned with `postIndices` from the published `effectiveTier` and passes it to `post.renderPass(...)` at both canonical call sites (`RenderGraph.kt:1398`, `:1883`).
- `PostRenderer.renderPass` gains a scale array parameter (default empty = full-res, preserving existing callers/tests).
- For a node with scale < 1 and an eligible effect:
  1. Resolve the current full-res source (ping-pong/target texture).
  2. Lease a `RtPool` temp at the target scale with an internal format matching `pingPongInternalFormat` (RGBA16F stays FP16; otherwise RGBA8). The existing hard-coded RGBA8 lease is replaced.
  3. Bind the temp FBO, set `glViewport(0, 0, targetW, targetH)`, sample the full-res source with linear filtering, and set `uTexelSize` from the target dimensions. Multiply the effect radius by `scale` so its source-space radius is preserved.
  4. Draw the effect into the temp.
  5. Upscale the temp to the full-res destination with `glBlitFramebuffer(..., GL_LINEAR)` (or a copy shader), restoring the chain's full-res ping-pong/target state.
- Any failure condition (no `rtPool`, no active GL, unsupported format, invalid target size, headless) falls back to full-res and records `lastPostScaleFallback`.
- The first release round-trips each scaled pass to full-res before the next pass. Chaining consecutive scaled passes is a follow-up optimization, not part of the acceptance.

**Tier/package calibration.** Start with Tier B/C declarations only, preserving Tier A output:

```json
"tiers": {
  "B": { "passScaleOverrides": { "skin_bilateral_smooth": 0.5, "dreamy_soft_focus": 0.25 } },
  "C": { "passScaleOverrides": { "skin_bilateral_smooth": 0.5, "dreamy_soft_focus": 0.25 } }
}
```

Apply to the shipped beauty packages in a separate, reviewable step (`no_makeup_beauty`, `ref_beauty`, `ref_natural_beauty`, `pink_plumeria_beauty_realistic`). Tier A stays 1.0 until a visual sign-off approves a higher-quality trade. No implicit global default: third-party packages that declare nothing keep full-res output.

**Telemetry.**
- `lastAppliedPostScaleByNode` / `lastScaledPassCount`.
- `lastUsedHalfResTarget` / `lastUsedQuarterResTarget` only when a half/quarter target was **actually bound and drawn**, not merely leased.
- `lastPostScaleFallback` reason.

### 3.3 Acceptance

| # | Assertion |
|---|---|
| A1 | Planner: no override / Tier A → 1.0; Tier B `skin_bilateral_smooth` → 0.5; `dreamy_soft_focus` → 0.25; explicit 1.0 wins; unsupported effect → 1.0; missing `rtPool` → 1.0 + fallback |
| A2 | Renderer: a 0.5 pass binds a half-size FBO/viewport and a 0.25 pass binds a quarter-size one; no full-size bind for that pass |
| A3 | `lastUsedHalfResTarget`/`lastUsedQuarterResTarget` are false when only a lease happened; true only after a scaled draw |
| A4 | Tier A/no-declaration output is byte-identical to the current full-res path; Category 8 R0 golden and 16-package compile contracts pass |
| A5 | FP16 targets keep RGBA16F through the scaled pass; no format downgrade |
| A6 | Device A/B (`no_makeup_beauty`, Tier B, 0.5/0.25 vs forced 1.0, 30 s): a repeatable reduction in `gpuFrameMs` p95 and/or frame p95, with a visual review showing no objectionable softening. Thresholds are recorded from the first device baseline, not asserted as calibrated now |
| A7 | The four existing beauty-lease tests are updated to assert actual use, not lease |

### 3.4 Risks

- **Visual softening.** Half-res bilateral/soft focus changes pixels. Mitigate with Tier B/C-only rollout, the 30 s A/B, and a human/RenderDoc check; keep Tier A full-res.
- **Radius mismatch.** If `uRadius` is not scaled, the blur radius doubles in source-pixel terms. A1/A2 must pin the effective radius.
- **FP16/alpha.** The temp format and premultiplied-alpha path must match the full-res target. A5 covers the format; golden checks cover alpha.
- **Blit cost.** A round-trip adds a downsample/upsample blit. The device A/B must show a net win; if not, chain scaled passes or stop.
- **Key mismatch.** Tier keys must reference the actual node id (`skin_bilateral_smooth`), not a template name. The planner precedence is explicit.

---

## 4. P4.2 — Transient attachment invalidation

### 4.1 Targets and last-use points

| Target | Last use | Invalidate? |
|---|---|---|
| Post ping-pong colour | Final post composite | Yes, after the last read |
| Post half/quarter temp | Upscale composite | Yes, after the upscale |
| Region-mask FBOs (`$mask:*`) | Last consuming post/node in the frame | Yes, after last read; keep declared `$mask` outputs used by later passes |
| OIT layer colour/depth | Peel composite | Yes, after composite |
| TAA velocity/resolve | Resolve frame | Yes; **history is not transient** and must not be invalidated |
| MSAA colour/depth | Multisample resolve | Yes, after resolve |
| Named `$rt:*` outputs | Last consumer/final output | No unless the graph proves no later read |

### 4.2 Design

- Add a narrow `GlFramebufferInvalidator` with a GLES3 backend and a headless planner. The planner returns an ordered list of `(fbo, attachments)` invalidations after last use; it never invalidates a target that is read later.
- Run invalidations on the GL thread inside the existing render/pass boundary. Guard with the BUG-01 context generation; after a context loss the planner is reset and no old handles are invalidated.
- Use `glInvalidateFramebuffer`; GLES has no tile load-op API, so Don't-care is expressed by not loading a target that will be fully overwritten, plus invalidation after use. Do not fake a DONT_CARE enum that the API does not expose.
- No output change: invalidation occurs after the target's last read and does not alter the final color/depth used for presentation/capture.

### 4.3 Acceptance

- Headless planner: exact invalidation set for a post chain, mask, OIT and TAA frame; no target invalidated before a later read; TAA history excluded; context-loss reset yields no invalidations.
- Existing golden/Category 8 tests unchanged.
- Device RenderDoc/AGI: no unnecessary load/store on the declared transient targets, and the final frame matches the no-invalidation capture.

---

## 5. P4.3 — Zero-draw / unused-output pass detection

### 5.1 Design

Add a compile-time `PassUsageAnalysis` used by `PackageValidator` (and mirrored in `tools/validate_package.py`) for **custom manifest pass graphs** (`isCustomManifestGraph`):

- **Zero-draw:** a stage that can draw nothing: no nodes of the stage kind, no face instances, no post nodes, or a pass whose declared source is empty. Canonical fixed stages are exempt because an empty `OPAQUE_NODES` is legal and the clear/final stages are structural.
- **Unused output:** a custom `$rt:*` write with no later `read` by any pass, camera post chain or final output; a `$mask:*` write with no later consumer.
- Named diagnostics: `pass.zeroDraw: '<id>' draws nothing` and `pass.unusedOutput: '<id>' writes '$rt:x' with no later reader`.
- Rollout: **WARN first release**, matching the Phase 2 Axis 1 maturity rule. Promote to ERROR after the 16-package corpus is verified and a corpus gate passes. No shipped package should change validation status in the first release.

### 5.2 Acceptance

- A synthetic custom graph with an empty stage or unread `$rt:` produces the named warning; a valid graph remains clean.
- 16/16 packages validate with identical results.
- The standalone validator mirrors the engine diagnostics.
- No runtime behavior change (validation-only).

---

## 6. P4.4 — Shader precision lint

### 6.1 Design

Add a headless lint over the engine's shader source strings (the GLSL is embedded in Kotlin files):

- Fail `precision highp` (or a `highp`-qualified colour/UV declaration) on colour and UV variables.
- Allow `highp` for:
  - depth / `gl_FragDepth` / screen-space reconstruction;
  - TAA reprojection and history math (`TaaRenderer.kt:34`, `:59`) where precision is deliberate;
  - PBR view/normal/lighting math where the existing shader is deliberate (`MaterialRegistry.kt:181`), with a file/line allow-list and a reason.
- Report file/line and the offending declaration. The lint is a test/tool, not a runtime check.
- Negative control: a synthetic shader with `highp vec4 color` must fail; the current source must pass after exemptions.

### 6.2 Acceptance

- A single lint test fails on a `highp` colour/UV declaration and passes the current tree.
- Every allow-list entry is named with a reason; no blanket file exemption.
- No shader output change.

---

## 7. P4.5 — Mipmaps and ASTC authoring path

### 7.1 What is already done

- Non-LUT raster uploads use `GL_LINEAR_MIPMAP_LINEAR` and `glGenerateMipmap` (`TextureCache.kt:662-680`). This satisfies "mipmap generation for cached textures"; add the missing regression test rather than changing it.
- GLB sampler mip filters are honoured in `GlbLoader`.
- ASTC container parsing/upload/fallback exists (`AstcSupport`, `TextureCache`).

### 7.2 Remaining work

- **Dimension validation:** `ImageDimensions.read()` handles PNG/JPEG only (`ImageDimensions.kt:17-44`); `PackageBudgets` therefore skips ASTC/WebP dimensions (`:295-313`). Add ASTC header parsing via `AstcSupport.parseHeader` and WebP header dimensions; wire into `PackageBudgets`/`PackageValidator` and `tools/validate_package.py`.
- **ASTC authoring path:** add one shipped package asset as `.astc` with the PNG fallback (prefer a 512–1024 px texture; `ref_face_paint` is a 128 px candidate, but a larger dedicated validation asset is better for a meaningful compression check). Keep the fallback so non-ASTC devices render.
- **ASTC mips:** base-level ASTC is currently uploaded with `GL_LINEAR` and no mips (`TextureCache.kt:616-624`). The reference's "mipmap generation (or ASTC-with-mips)" is satisfied for **raster** textures; if ASTC mips are desired, author levels explicitly (do not call `glGenerateMipmap` on compressed data without a proven driver path). The first release may ship base-level ASTC + PNG fallback and mark ASTC mips as optional.
- **Device parity:** an ASTC package must render pixel-identically (or within the agreed perceptual tolerance) to its PNG sibling.

### 7.3 Acceptance

- Raster mipmap test asserts the min filter and `glGenerateMipmap` call for a non-LUT upload; LUTs remain linear/no-mip.
- ASTC/WebP dimension checks are exercised by synthetic headers; the 16-package corpus remains valid.
- One shipped ASTC asset loads through `TextureCache`, falls back to PNG when unsupported.
- Device: ASTC vs PNG visual parity; no artifact/edge changes.

---

## 8. P4.6 — Empty/fully-off-screen beauty coverage skip

### 8.1 Design

A conservative gate for **mask-driven beauty post nodes** (`skinSoften`, `bilateral`, and softFocus when mask-scoped):

- Skip the pass only when the region is provably empty/fully off-screen: face not visible, mask target absent/empty, or the face/mask screen-space bounds do not intersect the viewport.
- Do not skip when coverage is unknown or partial; default to drawing.
- Record `lastSkippedBeautyCoveragePasses` / reasons for telemetry.

**P4.6a is the first release: CPU frustum + empty-coverage.** It cannot hide visible beauty pixels and needs no GPU readback.

**P4.6b (conditional, device-gated):** if the requirement is interpreted as "beauty region fully occluded by opaque scene content," add a one-frame-late `GL_ANY_SAMPLES_PASSED` query over the conservative face/mask region against the scene depth after opaque rendering. Skip only when the previous frame's query proved zero visible samples; any visible/unknown/stale result draws. This is not in the first release because it needs device validation that it saves more than the query costs and that the one-frame lag never produces a visible pop. Do not implement general prop occlusion culling.

This is the narrow interpretation of the audit's "frustum/occlusion skip for fully-covered beauty passes" that does not alter visible output.

### 8.2 Acceptance

- Headless: an invisible/empty-mask face skips the beauty pass and leaves the frame unchanged; a visible/partial face still draws; unknown coverage draws.
- Golden output for visible faces unchanged.
- Device overdraw/UI cost check: the skip reduces post-pass overdraw when the face is absent/off-screen; no visible regression.
- P4.6b, if approved: a fully occluded face region skips after the query settles; a visible face never skips; no one-frame pop in a scripted yaw/pitch sweep.

---

## 9. P4.7 — Texture and face-mask size validator rules

### 9.1 Design

- **Texture ≤ 2048:** already enforced by `MAX_TEXTURE_DIMENSION` and `PackageBudgets`; extend the dimension reader to ASTC/WebP.
- **Face-mask guidance:** add WARN-first rules for assets that can be tied to a face-mask role:
  - eye colour 64×64;
  - lips 250 px longest side;
  - lashes/eyeshadow 300 px;
  - blush/face paint 450 px.
- Role inference must be explicit: node `faceMeshRegion` / `mask` (e.g. `$mask:lips`, `$mask:skin`) plus material `maskTexture` asset; if the role cannot be inferred, emit no rule. No keyword guessing that could mislabel arbitrary textures.
- Keep the reference's 720×1280 2D output bound as **N/A** (Xelvic's capture follows the encoder/stream, not a Snapchat Lens output), and say so in the rule documentation.
- Rollout: WARN first, matching Phase 2 cap maturity; promote only after corpus review. Mirror in `tools/validate_package.py`.

### 9.2 Acceptance

- A synthetic face-paint/lip mask over its target produces the named warning; an unknown-role texture produces none.
- The 16-package corpus has identical validation results in the first release.
- ASTC/WebP dimensions are checked; PNG/JPEG behavior is unchanged.

---

## 10. P4.8 — Verification and device gates

### 10.1 Headless gates

- Full JVM suite green; new P4 tests for planner/scales, invalidation planner, pass-usage, precision lint, mipmap, ASTC/WebP dimensions and coverage gate.
- 16/16 package validation; hardcoding check; `assembleDebug`.
- Category 8 R0 golden and all 16 compiled render contracts unchanged for no-scale/no-face-mask changes.

### 10.2 Device gates (not run in this plan)

| Gate | Measure | Pass |
|---|---|---|
| BUG-02 A/B | `no_makeup_beauty` Tier B 0.5/0.25 vs forced 1.0, 30 s | Repeatable `gpuFrameMs`/frame-p95 reduction; no objectionable visual softening; threshold recorded from the first baseline |
| Invalidation | RenderDoc/AGI transient-target load/store | No unnecessary load/store; final frame identical |
| ASTC parity | ASTC sibling vs PNG | Pixel/perceptual parity within the agreed tolerance |
| Overdraw | `multi_prop` RenderDoc overdraw counter vs R0/R4a baseline | Measurable reduction where the new skip applies; no regression elsewhere |
| Precision | Lint test | Fails a synthetic `highp` colour/UV shader; current tree passes |
| BUG-01/BUG-03 | Existing device repro/calibration | Preserved; not re-claimed here |
| BUG-04 | — | Retained as the opt-in rigid-attachment correction; not in Phase 4 |

**No device acceptance is claimed.** The audit's RenderDoc/AGI and overdraw gates remain outstanding, and BUG-01/BUG-03 remain device-unverified.

---

## 11. Dependency order

```
P4.0 baseline/planner
  ├──► P4.1 BUG-02 half/quarter + tier scale
  │      ├──► P4.2 invalidation (scaled post targets)
  │      └──► P4.6 beauty coverage skip
  ├──► P4.3 zero-draw validation (independent)
  ├──► P4.4 precision lint (independent)
  ├──► P4.5 mipmap regression + ASTC path (independent)
  ├──► P4.7 texture/face-mask validator (independent; uses ASTC dimension reader)
  └──► P4.8 verification after each step; device last
```

1. **P4.1 first** — it is the BUG-02 P1 workstream and changes the post-target lifecycle that P4.2 must invalidate.
2. **P4.3/P4.4/P4.7 are independent** and can run in parallel; P4.5 is mostly a regression test plus a package asset.
3. **P4.2 and P4.6 follow P4.1** because their last-use/coverage points depend on the scaled post path.
4. **P4.8 gates every step**, with RenderDoc/AGI and overdraw last.

---

## 12. Risk register

| # | Risk | Mitigation |
|---|---|---|
| R1 | Half/quarter beauty visibly softens output | Tier B/C-only rollout; A/B capture; human/RenderDoc review; Tier A full-res until sign-off |
| R2 | Radii/texel sizes change effect strength | Scale `uRadius` with the target scale; planner tests pin effective radius |
| R3 | FP16/alpha downgrade in scaled temp | Match `pingPongInternalFormat`; golden/alpha checks |
| R4 | Blit cost outweighs the saving | Device A/B; if no win, stop or chain scaled passes |
| R5 | Invalidation frees a target still read later | Last-use planner + golden tests; RenderDoc confirmation |
| R6 | Zero-draw false positives on canonical/legal empty stages | Custom-graph only; WARN first; 16-package equivalence gate |
| R7 | Precision lint false positives on TAA/PBR | Explicit allow-list with reasons; negative control |
| R8 | ASTC unsupported on a device | PNG fallback path; validator dimension checks |
| R9 | Face-mask role inference mislabels assets | Only explicit `faceMeshRegion`/mask asset roles; unknown → no rule; WARN first |
| R10 | Phase 4 changes regress BUG-01 lifecycle | New targets use `RtPool`/`GlResourceOwner`; generation guards; Category 8 suite |
| R11 | Green JVM suite read as device verification | §0.3 and §10.2 restated in the delivery note |

---

## 13. Out of scope

- Per-pass GPU timing, RenderDoc/AGI automation, and any new instrumentation hub work.
- BUG-04 anchors/smoothing; BUG-03 package calibration changes (already applied; device gate remains).
- General frustum/occlusion culling for props, distance LOD, Draco, on-demand streaming (Phase 6).
- Empty-space/unique-texture analysis (S3-3 P18) and animation-length validation (P28): adjacent authoring guidance, not in the original Phase 4 deliverable list. Recorded for a later validator/Phase 6 decision.
- Category 9 device gate registry/scorecards (Phase 5).
- Any Category 8 render-contract or pass-order change; any global package schema breaking change.
- Any claim that a P4 threshold is calibrated before the first device baseline.

---

## 14. P4.1 delivery record and safeguards (2026-12-17)

### 14.1 Delivered

| Area | Change |
|---|---|
| Canonical post scale | `TierPolicy.resolvePostScale`/`snapPostScale`; `RenderGraph.resolvePostScales` fills a scale array aligned with `postIndices` and passes it at both canonical post call sites |
| Actual scaled path | `PostRenderer.renderPass` accepts `postScales`; eligible beauty nodes acquire a real `RtPool` temp at the target scale, draw into its FBO/viewport, then composite back to the full-res destination |
| Mask-aware result | A dedicated full-res composite shader samples the untouched full-res base, the scaled effect result and the full-res mask; pixels outside the mask stay full-resolution |
| Radius consistency | The scaled pass samples the full-res source at the full-res texel step (`texelSourceWidth/Height`), preserving the source-space blur radius |
| Format/ownership | The temp format follows `pingPongFormatFor` (RGBA16F stays FP16, otherwise RGBA8); the temp is `RtPool`/`GlResourceOwner`-owned and released by the existing frame/context paths |
| Fallback | `noRtPool`, `invalidScaledTarget`, `noDirectInput`, `noPingPong`, `compositeFailed` fall back to the existing full-res draw exactly once |
| Tier calibration | Tier B/C `passScaleOverrides` added to `no_makeup_beauty`, `ref_beauty`, `ref_natural_beauty`, `pink_plumeria_beauty_realistic`; Tier A remains full-res |
| Telemetry/tests | `lastPostPassPlans`, `lastScaledPassCount`, `lastPostScaleFallback`; beauty tests now assert scale, output dimensions and `usedScaledTarget`, not lease-only flags |

**Verification executed:** full JVM suite **713/0** (82 classes), tool suite **16/16**, `:app:assembleDebug` successful, **16/16** packages validate, `check_hardcoding.py` PASSED. No device run; no performance claim.

### 14.2 Safeguards for subsequent workstreams

- **ASTC parity is tolerance-based, not byte-identical, and device-gated.** The P4.5 ASTC workstream must compare the ASTC sibling to the PNG fallback within an agreed perceptual/ΔE tolerance on a device; it must not claim byte identity from JVM tests.
- **Pass elimination must be dependency-safe.** P4.3 may remove a pass only when it draws nothing **and** no later pass/camera/final output reads its output. `$rt:` producer/read order, `$mask:` consumers and the canonical fixed stages are preserved.
- **Existing WARN/ERROR semantics remain.** Phase 2's Axis 1 (content over a new cap → WARN first; established cap → ERROR) and Axis 2 (malformed/over-cap declaration → ERROR) are unchanged. P4.3/P4.7 add WARN-first rules; no shipped package may change validation status in the first release.
- **Per-pass GPU timing remains deferred.** P4.1 and later Phase 4 device evidence use frame-level `gpuFrameMs`, frame p95 and RenderDoc/AGI pass inspection. No workstream may present a per-pass GPU figure as measured.
- **Hardware gates preserved.** BUG-01 lifecycle, BUG-03 `0.39 FW` calibration and the Category 9/8 device gates remain outstanding; BUG-04 remains the opt-in rigid-attachment correction.

### 14.3 P4.2 delivery record

| Area | Change |
|---|---|
| Invalidator | New `GlFramebufferInvalidator` (GLES3 `glInvalidateFramebuffer`) with per-frame records, exact-bound-thread check, active-context check and context-generation guard |
| Post | Ping-pong colour invalidated after the final blit; scaled half/quarter temp invalidated immediately after the full-res composite (or after the fallback draw) |
| TAA | Velocity and resolve colour attachments invalidated after a successful resolve; history textures are never invalidated |
| OIT | All four layer colour/depth attachments invalidated after a successful composite; the next frame's `beginLayer` clears them |
| MSAA | Multisample colour/depth attachments invalidated after the resolve blit |
| Masks | `$mask:*` named targets invalidated at frame end; named `$rt:*`/`$scene` outputs are untouched because their consumers are graph-dependent |
| Safety | No output change; fallback/full-res paths are untouched; no invalidations before a last read; all calls are GL-thread/generation-gated |
| Tests | `Category9Phase4InvalidationUnitTest` (3): color/depth records, default-framebuffer skip, mask-vs-RT/scene selection, context-generation record/guard |

**Verification:** full JVM suite **716/0** (83 classes), tool suite 16/16, `assembleDebug` successful, 16/16 packages validate, hardcoding check PASSED. RenderDoc/AGI confirmation of no unnecessary load/store remains a device gate.

### 14.4 P4.3 delivery record

| Area | Change |
|---|---|
| Analysis | New `engine/pkg/PassUsageAnalysis.kt` for custom manifest `passes` only: structural stages that can draw nothing (`pass.zeroDraw`) and custom `$rt:`/`$mask:` outputs with no later reader (`pass.unusedOutput`) |
| Canonical graphs | Never analysed; `passes` absent/empty and the implicit 9-stage graph are skipped so legal empty stages stay silent |
| Consumption rules | A `$rt:` write is consumed by a later pass read or by `renderGraph.renderTargets`; a `$mask:` write by a later read or a post node mask; `$mask:` ids normalised like the engine |
| Wiring | `PackageValidator.validateManifest` appends the findings to `warnings` only; never a rejection |
| Mirror | `tools/validate_package.py` `analyze_pass_usage` emits the same `pass.zeroDraw` / `pass.unusedOutput` strings as `Warning:` lines |
| Semantics | Phase 2 Axis 1/Axis 2 WARN/ERROR rules unchanged; no shipped package has a `passes` array, so the 16-package corpus stays valid and warning-free |
| Tests | `Category9Phase4PassUsageUnitTest` (3): zero-draw + unread output, silent consumed graph, warn-only non-rejection; `tools/test_pass_usage.py` (2) mirrors |

**Verification:** full JVM suite **719/0** (84 classes), tool suite **18/18**, `assembleDebug` successful, 16/16 packages validate, hardcoding check PASSED. No device gate applies to this validation-only change.

### 14.5 P4.4 delivery record

| Area | Change |
|---|---|
| Lint | New `engine/render/ShaderPrecisionLint.kt` over embedded GLSL literals (triple-quoted shader blocks and escaped single-line fragment shader strings); Kotlin comments ignored |
| Rules | Default `precision highp float;` fails outside the allow-list; `highp` on colour/UV identifiers always fails; `highp` depth/screen-space identifiers pass; TAA files (`TaaRenderer.kt`) and `FS_PBR` are allow-listed |
| Scope | Source-level test only; no runtime effect and no shader output change |
| Tests | `Category9Phase4PrecisionLintUnitTest` (3): current engine sources pass, synthetic `highp` default and colour/UV declarations fail, depth/TAA/PBR allow-list accepted |

**Verification:** full JVM suite **722/0** (85 classes), tool suite 18/18, `assembleDebug` successful, 16/16 packages validate, hardcoding check PASSED. No device gate applies to this source lint.

### 14.6 P4.5 delivery record

**Audit of existing ASTC/mipmap support.**
- Raster uploads already set `GL_LINEAR_MIPMAP_LINEAR` and call `glGenerateMipmap` for non-LUT textures; LUTs stay `GL_LINEAR`/no-mip. No re-implementation; pinned by tests via `TextureCache.minFilterFor`/`generatesMipmaps`.
- ASTC container parse/upload/fallback existed (`AstcSupport`, `TextureCache`) but had no payload-integrity check, no dimension validation in `ImageDimensions`/`PackageBudgets`, no validator entry, no staging path (background decode would fail on `.astc`), and no shipped asset.

| Area | Change |
|---|---|
| ASTC contract | `AstcSupport.validatePayload`: magic, Z=1, supported block footprint, positive dimensions ≤ 2048 engine cap, payload size exactly matching the block count; `AstcInfo.mipLevels = 1` (raw `.astc` stores one surface, no mip chain) |
| Dimensions | `ImageDimensions` reads raw ASTC and WebP (VP8/VP8L/VP8X) headers; `PackageBudgets` checks `.astc`/`.webp` against `maxTextureDim`/2048; Python `read_image_dimensions` mirrors it |
| Asset validation | `PackageValidator.validateAssetFile` routes `.astc` to `validateAstcStructure`; Python `validate_asset_signature` routes `.astc` to the mirrored payload validator |
| TextureCache | `.astc` is staged without Bitmap decode; GL-thread upload validates the payload, respects the tier cap (oversized ASTC uses the PNG sibling — no resampling), uses compressed accounting (`decodedByteSize`), filters `GL_LINEAR` (no ASTC mips), and falls back to the sibling PNG when unsupported/invalid without dropping the upload. Context recreation reuses the existing `getOrLoad` path |
| Authoring path | New `tools/build_astc_package.py` generates `ref_astc_texture/` (64x64, 4x4 blocks, spec-valid void-extent blocks, same per-block colours in `badge.png`); shipped asset declared as the ASTC path with PNG sibling fallback |
| Tests | `Category9Phase4MipmapAstcUnitTest` (8): raster filter/mip policy, raster staging/LRU/context generation, ASTC payload valid + corrupt variants, ASTC/WebP/PNG dimensions, validator accept/reject, package validate+compile, ASTC staging + fallback, compressed accounting. `tools/test_astc_validation.py` (4) mirrors the Python side |

**Safeguards for later work:** ASTC visual parity is **tolerance-based and device-gated** (`R6-astc`), not byte-identical; tier limits and colour-space/alpha semantics are unchanged (ASTC is uploaded RGBA LDR, same texture formats as the PNG sibling); GPU memory accounting uses decoded RGBA bytes for cache pressure; GL-thread ownership and context-generation safety follow the existing TextureCache paths.

**Verification:** full JVM suite **730/0** (86 classes), tool suite **22/22**, `assembleDebug` successful, **17/17** packages validate, hardcoding check PASSED. Device R6-astc parity and ASTC hardware capability are not verified here.

### 14.7 P4.6a delivery record (2026-12-21)

**Scope: P4.6a only (CPU frustum + empty-coverage gate). P4.6b (one-frame-late `GL_ANY_SAMPLES_PASSED` occlusion query) is deferred; no device validation performed.**

| Area | Change |
|---|---|
| Coverage gate | New `engine/render/BeautyCoverageGate.kt` (`skipReason`): skips a mask-driven beauty pass (`skinSoften`, `bilateral`, mask-scoped `softFocus`) only when provably empty — mask weight ≤ 0 (`maskWeightZero`), face not visible with no mask target (`faceNotVisible`), visible face with missing/insufficient landmarks (`maskEmpty`), or conservative mask bounds entirely outside the viewport (`offscreen`) |
| Bounds | `RegionMaskPass.computeMaskViewBounds` computes conservative normalized-view bounds from 1-Euro smoothed landmarks with the same view mapping as the mask producer, without the `[0.01, 0.99]` clamp so an off-screen face is not pulled onto the frame edge. Unbounded expressions (`Invert`, `TextureMask`, `LuminanceKey`, `IrisCircle`, unknown ops) return `false` = unknown coverage |
| Safety | Unknown coverage always draws: no `regionMask`/`rtPool`, an existing `$mask:*` target (BUG-05 pre-populated mask / face fade-out), or an unbounded mask. Skipped passes are omitted from `lastPostPassPlans`, `lastExecutedPasses`, `lastRenderedPostCount`; the frame is untouched |
| Telemetry | `lastSkippedBeautyCoveragePasses`, `lastBeautyCoverageSkipReasons` (`"<nodeId>:<reason>"`) |
| CPU photo path | `applyPostNodesToBitmap` mirrors the same gate (supplied `skinMaskWeights` / evaluated mask = unknown → draws) |
| Tests | `Category9Phase4BeautyCoverageUnitTest` (7): invisible face skip + unchanged frame; visible face draws; fully off-screen face skips; unbounded mask / pre-populated mask / no mask machinery always draw; mask-scoped vs unmasked `softFocus`; zero mask weight; CPU-path parity. `Category9Phase4PostScaleUnitTest` updated to use a visible tracking face (an invisible face is now correctly skipped) |

**Verification:** focused JVM tests `Category9Phase4BeautyCoverageUnitTest` (7), `Category9Phase4PostScaleUnitTest` (4), `Category9Bug05ScaledPostViewportUnitTest` (4), `ChunkPrimitives2Cf1BeautyUnitTest` (11) — **26/26 pass**. No full-suite rerun, no package/tool-suite run, no device run (deferred by request). Golden output for visible faces is unchanged by construction (the gate only skips provably empty regions). Device overdraw/UI-cost check and P4.6b remain outstanding.

### 14.8 P4.6b delivery record (2026-12-21)

**Scope: P4.6b only (one-frame-late `GL_ANY_SAMPLES_PASSED` occlusion gate). Opt-in, disabled by default (`BeautyOcclusionGate.enabled = false`) until device validation confirms the query cost and no one-frame pop.**

| Area | Change |
|---|---|
| Gate | New `engine/render/BeautyOcclusionGate.kt`: `OcclusionQueryBackend` (GLES3 `GlOcclusionQueryBackend` using `GL_ANY_SAMPLES_PASSED`), `OcclusionQueryDrawer` (GLES3 `GlOcclusionQueryDrawer`), and the pure state machine. `beginFrame` polls the previous query only when `GL_QUERY_RESULT_AVAILABLE`; never blocks. `issueQuery` after opaque rendering draws a depth-only, colour-masked, `GL_LEQUAL`, `glDepthMask(false)` query mesh of the conservative face region (468 face-mesh vertices expanded ×1.35 about the centroid and moved ×0.95 toward the camera so the queried region is a superset of the beauty mask). GL state is restored in `finally` |
| Skip rule | `shouldSkipBeauty` returns `occluded` only when the previous frame's query proved zero samples, the result is from the immediately preceding frame, the context generation matches, and the current face-oval view bounds match the queried frame (centre ±0.02, size ±10%). Visible, partial, unknown, not-ready, negative, moved-face, unsupported (no query names), no-GL, custom-graph, or context-changed coverage always draws |
| Integration | `PostRenderer.renderPass(occlusionGate = ...)` applies the gate only to mask-driven beauty (`skinSoften`, `bilateral`, mask-scoped `softFocus`) and never overrides an existing `$mask:*` target (BUG-05 unknown contents). `RenderGraph` owns `beautyOcclusionGate`, calls `beginFrame`, issues the query after `OPAQUE_NODES` for the canonical graph with a depth target, and passes the gate to the canonical post call. Skipped passes are omitted from plans/executed lists and counted in `lastSkippedBeautyCoveragePasses` / `lastBeautyCoverageSkipReasons` (`"<nodeId>:occluded"`) |
| Ownership/context loss | Query names are tracked by `GlResourceOwner` (`trackQuery`/`untrackQuery`/`queueDeleteQuery`, drained on the GL thread, cleared by `onContextLost`/`releaseAll`). The gate's program/VAO/VBO/IBO are tracked the same way. On a generation change, `beginFrame`/`onContextLost` drop the dead-context query name **without** issuing `glDeleteQueries`; `markSurfaceLost`/`release`/`onContextRecreated` call `onContextLost`/`release` |
| Disabled-by-default | `enabled = false`; with it false, no query is issued, no GL resources are created, and P4.6a behaviour is byte-identical |
| Tests | `Category9Phase4BeautyOcclusionUnitTest` (6): disabled-by-default; zero-sample skip only on the next frame with a matching signature (and only for one frame); visible samples never skip; not-ready/unknown/negative/moved-face/unsupported/failed-drawer/no-GL all draw; context loss drops the pending query without GL delete and invalidates the result; `GlResourceOwner` query tracking and context-loss clearing |

**Verification:** focused JVM tests `Category9Phase4BeautyOcclusionUnitTest` (6), `Category9Phase4BeautyCoverageUnitTest` (7), `Category9Phase4PostScaleUnitTest` (4), `Category9Bug05ScaledPostViewportUnitTest` (4), `Category9Phase4PrecisionLintUnitTest` (3), `Category9Phase4InvalidationUnitTest` (3), `Category9Phase3Bug01LifecycleUnitTest` (4), `ChunkPrimitives2Cf1BeautyUnitTest` (11) — **42/42 pass**. No full-suite rerun, no device run. Device validation (query cost vs. saving, no one-frame pop in a scripted yaw/pitch sweep) and enabling the flag remain outstanding.

### 14.9 P4.7 delivery record (2026-12-21)

**Scope: P4.7 only (texture and face-mask size validator rules). WARN-first; no package rejection; the 720×1280 2D output bound is N/A (Xelvic capture follows the encoder/stream, not a Snapchat Lens output).**

| Area | Change |
|---|---|
| Dimension reuse | `PackageBudgets.validateContent` already checks `.png/.jpg/.jpeg/.astc/.webp` via `ImageDimensions.read` (PNG/JPEG/raw ASTC/WebP VP8/VP8L/VP8X); P4.7 reuses it for face-mask assets and adds no new reader |
| Face-mask roles | `PackageBudgets.FaceMaskRole`: eye color 64 px, lips 250 px, lashes/eyeshadow 300 px, blush/face paint 450 px (longest side). `inferFaceMaskRole` is explicit only: node `type: "eyeColor"`, or node `region`/`mask`/`faceMeshRegion` naming a known face region (`lips`, `lashes`/`eyeshadow`, `skin`/`cheeks`/`blush`/`face_oval`); material mask asset must be `params.mask`/`params.maskTexture`/`maskTexture` naming a declared asset. Unknown roles or no mask asset emit no rule; no keyword guessing |
| Diagnostics | `budget.faceMaskSize: '<file>' is WxH (longest edge N), above the <role> guidance of Mpx` appended to `validateContent` warnings only — never a rejection |
| Mirror | `tools/validate_package.py`: `_infer_face_mask_role`, `_material_mask_asset_id`, `face_mask_size_warnings`, wired into `validate_budgets`; emits the same warning strings as `Warning:` lines |
| Compatibility | The 17-package bundled corpus produces no `faceMaskSize` warnings and keeps identical validation status (only `ref_face_paint` declares a material mask, 128×128, within guidance); Phase 2 WARN/ERROR semantics unchanged |
| Tests | `Category9Phase4FaceMaskGuidanceUnitTest` (4): explicit role inference, oversized lips mask warns without rejection / at-limit and unknown silent, ASTC+WebP mask dimensions, bundled corpus unchanged; `tools/test_face_mask_guidance.py` (3) mirrors |

**Verification:** focused JVM tests `Category9Phase4FaceMaskGuidanceUnitTest` (4), `Category9Phase4MipmapAstcUnitTest` (8), `Category9Phase4PassUsageUnitTest` (3), `Category9Phase2BudgetEnforcementUnitTest` (26) — **41/41 pass**; Python `tools/test_face_mask_guidance.py` (3) and `tools/test_pass_usage.py` (2) pass. No full-suite rerun, no device run (no device gate applies to this validation-only change).

### 14.10 P4.8 headless verification record (2026-12-21)

**Scope: §10.1 headless gates only. No device run; no hardware claim.**

| Gate | Command / scope | Result |
|---|---|---|
| Full JVM suite | `:app:testDebugUnitTest --offline` | **792 tests, 4 failures** — all 4 in `Category9Bug09CameraTransformUnitTest` (pre-existing: `CameraInputSurface.computeSingleOwnerInputMatrix` carries a dated 2026-12-19 "TEMPORARY device A/B baseline" revert, untouched by Phase 4; `docs/bug_09_camera_transform_resolution.md` records 8/8 before that revert). **No Phase 4 regression**: all P4.1–P4.7 tests and all other classes pass |
| Category 8 regression gates | `:app:testDebugUnitTest --tests "com.example.Category8*"` | **20 classes, 109 tests, 0 failures** (R0 contract lock, R1–R7, golden gates, hardening) |
| Python tool suite | `tools/test_analyze_soak.py` (3), `test_astc_validation.py` (4), `test_capture_device_evidence.py` (13), `test_face_mask_guidance.py` (3), `test_pass_usage.py` (2) | **5/5 files, 25/25 tests OK** |
| Bundled packages | `tools/validate_package.py` over every manifest-bearing folder | **23/23 validate** (corpus has grown from 17 to 23; all pass) |
| `assembleDebug` | `:app:assembleDebug --offline` | **BUILD SUCCESSFUL** (`app/build/outputs/apk/debug/app-debug.apk`) |
| Hardcoding check | `tools/check_hardcoding.py` | **PASSED** — zero filter-specific identifiers in engine sources |

**P4.6b state:** `BeautyOcclusionGate.enabled = false` by default, unchanged; no query issued and no GL resources created unless explicitly enabled.

**Confirmed regressions introduced by Phase 4:** none. No code was changed in this pass. The 4 `Category9Bug09CameraTransformUnitTest` failures are the pre-existing temporary BUG-09 A/B baseline in `CameraInputSurface.kt` (dated 2026-12-19, before Phase 4), not a Phase 4 regression; left untouched per scope.

**Outstanding hardware gates (unchanged, §10.2):** BUG-02 Tier B A/B (`no_makeup_beauty`, 0.5/0.25 vs 1.0, 30 s, `gpuFrameMs`/frame p95 + visual review); P4.2 RenderDoc/AGI transient load/store check; P4.5/R6-astc ASTC-vs-PNG tolerance parity; P4.6a device overdraw/UI cost check; P4.6b device validation (query cost vs. saving, no one-frame pop in a scripted yaw/pitch sweep) before enabling; BUG-01/BUG-03 device repro/calibration; BUG-04 opt-in rigid attachment (not Phase 4). **No device acceptance is claimed.**
