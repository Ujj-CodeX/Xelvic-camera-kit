package com.example.engine.pkg

import com.example.engine.perception.ProviderRegistry
import com.example.engine.render.NodeRendererRegistry
import com.example.engine.render.PostRenderer
import com.example.engine.scene.BehaviorRegistry
import com.example.engine.scene.SignalSourceRegistry

/**
 * CapabilityRegistry: Single source of truth for versioned engine features.
 * Packages declare requires.features (e.g. "node.model@1", "behavior.spring@1").
 * The compiler validates package requirements against this registry (README Section 5.3 & 7).
 */
object CapabilityRegistry {

    private val supportedFeatures = hashSetOf(
        "runtime@3",
        "node.group@1",
        "node.sprite@1",
        "sprite.captureScreen@1",
        // SS-P3: declarative xfilter/4 screen-space composition & face-independent still policy.
        "compose.screenSpace@1",
        "lifecycle.faceIndependent@1",
        "node.model@1",
        "node.faceMesh@1",
        // Phase 4: implemented Face Mesh geometry controls. Skull/Ear geometry and UV1 are NOT
        // advertised: the pinned topology is the 468-face-only MediaPipe mesh and the extended
        // 468+skull+ears geometry/UV1 asset is not bundled (audit data prerequisite).
        "faceMesh.geometryParts@1",
        "faceMesh.externalMesh@1",
        "faceMesh.externalScale@1",
        "faceMesh.meshMapUvSets@1",
        "faceMesh.expressionMultiplier@1",
        "node.occluder@1",
        "node.post@1",
        "post.colorGrade@1",
        "post.blur@1",
        "post.skinSoften@1",
        "post.bilateral@1",
        "post.softFocus@1",
        "post.warp@1",
        "post.colorMatrix@1",
        "post.vignette@1",
        "post.lut@1",
        "post.grain@1",
        "post.sharpen@1",
        // R4b: depth-consuming allow-listed effect.
        "post.depthFade@1",
        "pass.depthFade@1",
        "material.unlit@1",
        "material.lambert@1",
        "material.pbr@1",
        "material.faceTexture@1",
        "material.recolor@1",
        // Phase 3: asset-backed depth-only occluder material.
        "material.occluder@1",
        // Category 10 W4 (P-W4.0): selective facial texture transfer (eyes/mouth -> PNG/GLB character targets).
        "material.facialTransfer@1",
        // Blend features are advertised only for modes the sprite/overlay path actually
        // implements. Phase 1 added fixed-function approximations for `overlay` and `softLight` to
        // `SpriteRenderer.applyGlBlendMode`, mirrored exactly by the offscreen CPU fallback, so both
        // are advertised again (Phase 0 deliberately withheld them while only the faceTexture@1
        // shader implemented soft light). The approximations are documented on
        // `SpriteRenderer.glBlendModeFor` and in `docs/phase1_face_image_parity.md`.
        "blend.opaque@1",
        "blend.alpha@1",
        "blend.additive@1",
        "blend.multiply@1",
        "blend.screen@1",
        "blend.overlay@1",
        "blend.softLight@1",
        "node.eyeColor@1",
        "node.overlay@1",
        "sprite.flipbook@1",
        "overlay.flipbook@1",
        "sprite.particles@1",
        "overlay.particles@1",
        "pass.recolor@1",
        "pass.skinSoften@1",
        "pass.bilateral@1",
        "pass.softFocus@1",
        "pass.warp@1",
        "pass.colorMatrix@1",
        "pass.vignette@1",
        "pass.lut@1",
        "pass.grain@1",
        "pass.sharpen@1",
        "pixel.recolor@1",
        "tracker.iris@1",
        // Phase 6: shared-effect multi-face instancing (one selected effect, per-face runtime).
        // Per-face effect selection is intentionally not advertised.
        "runtime.multiFace@1",
        // Category 8 R1.1: render layers and a single camera. Multi-camera execution, camera
        // target binding, Live/Capture/Overlay splits and MSAA/TAA are deliberately NOT advertised
        // until their phases land.
        "render.layers@1",
        "render.camera@1",
        // R1.2b: one scene camera + named-RT cameras with RT chaining. Per-camera post/overlay
        // remains unadvertised.
        "render.multiCamera@1",
        // R1.3: orthographic cameras on the scene or named-RT cameras.
        "render.orthographic@1",
        // R3: per-target MSAA on the `$scene` target (canonical graph).
        "render.msaa@1",
        // R5: rigid-only temporal AA on `$scene` (velocity + RGBA16F history).
        "render.taa@1",
        // R4: sampleable scene depth and D24S8.
        "render.depthTexture@1",
        "render.depthStencil@1",
        // R4c: logarithmic log-depth shader variants (scene camera, canonical graph).
        "render.logDepth@1",
        // R7: four-layer order-independent transparency (depth peel) on the scene camera's
        // `oitLayers`; OIT-off keeps the R0 renderOrder+z sort.
        "render.oit@1",
        "runtime.faceIndex@1",
        "behavior.clip@1",
        "behavior.map@1",
        "behavior.trigger@1",
        "behavior.spring@1",
        "occluder.faceMesh@1",
        "occluder.ellipsoid@1",
        "occluder.box@1",
        "occluder.noseBridge@1",
        "occluder.customMesh@1",
        "signal.blendshapes@1",
        "signal.pose@1",
        "signal.tap@1",
        "input.tap@1",
        "provider.face.mediapipe@1",
        "model.gltf2@1",
        // Phase 5 glTF capabilities. TANGENT/COLOR_0 are parsed only where already present in the
        // static PBR path and are deliberately not advertised as separate features.
        "model.morphTargets@1",
        "model.skinning@1",
        "model.samplers@1",
        "model.sparseAccessors@1",
        "model.uint32Indices@1",
        "model.matrixNodes@1",
        "model.uriImages@1",
        // Attachment-point and occlusion capabilities, aligned with what the engine resolves.
        //
        // `anchor.headCenter@1`  -> built-in `head_center`: a *forehead/temple surface placement*
        //                           anchor expressed relative to the cheek-midpoint pose origin
        //                           (NOT a cranium pivot — see AnchorResolver's class doc).
        // `anchor.eyesCenter@1`  -> built-in `eyes_center`: centre of the bilateral eye-contour
        //                           landmarks (support surface for rigid eyewear), NOT iris centres.
        // Phase 2 completes the twelve Snap attachment points. Every name below maps to a built-in
        // in `AnchorResolver.BUILT_IN_ANCHOR_NAMES`:
        //   Candide Center    -> candide_center (documented anatomical approximation; no Candide mesh)
        //   Face Mesh Center  -> face_mesh_center (live centroid of the 468-vertex mesh)
        //   Left/Right Eyeball-> eyeball_left / eyeball_right (iris centres #473 / #468)
        //   Left/Right Forehead -> forehead_left / forehead_right (+ promoted *_hairline pair)
        //   Cranium Center    -> cranium_center (new opt-in anchor; the pose origin is NOT re-based)
        "anchor.headCenter@1",
        "anchor.eyesCenter@1",
        // BUG-04: expression-resistant rigid eye anchor (eye corners only, no eyelids).
        "anchor.rigidEyesCenter@1",
        // BUG-04: opt-in adaptive rigid-attachment damping (`node.attachment`).
        "pose.rigidAttachmentDamping@1",
        "anchor.candideCenter@1",
        "anchor.faceMeshCenter@1",
        "anchor.leftEyeball@1",
        "anchor.rightEyeball@1",
        "anchor.leftForehead@1",
        "anchor.rightForehead@1",
        "anchor.foreheadHairline@1",
        "anchor.craniumCenter@1",
        // Per-anchor definition fields (Phase 2): optional orientation quaternion and additive Z.
        "anchor.perAnchorOrientation@1",
        "anchor.perAnchorZOffset@1",
        "pose.rigidHeadAttachment@1",
        // `occlusion.*` names the occlusion *behaviours* a package can require; `occluder.*`
        // (above) names the node shapes that implement them. All three behaviours below are
        // implemented in `OccluderPass`/`RenderGraph`: the 468-vertex depth-only face mesh, the
        // procedural head-proxy ellipsoid (3 LODs), and the manifest-driven ear/temple box proxies.
        "occlusion.faceMesh@1",
        "occlusion.headProxyEllipsoid@1",
        "occlusion.earTempleProxy@1",
        "occlusion.noseBridge@1",
        "occlusion.customMesh@1",
        "lifecycle.faceLost@1",
        "render.opaqueModel@1",
        "behavior.boundedFloat@1"
    )

    init {
        // Category 10 W2 (P-W2.0): expanded animation capacity stays capability-gated until
        // hardware verification; the flags are advertised only when the gate is open.
        if (com.example.engine.render.AnimationCapacity.HIGH_CAPACITY_VERIFIED) {
            supportedFeatures.add("model.morphTargets.high@1")
            supportedFeatures.add("model.skinning.high@1")
        }
        // Collect from registries
        supportedFeatures.addAll(NodeRendererRegistry.getCapabilities())
        supportedFeatures.addAll(PostRenderer.getCapabilities())
        supportedFeatures.addAll(BehaviorRegistry.getCapabilities())
        supportedFeatures.addAll(SignalSourceRegistry.getCapabilities())
        supportedFeatures.addAll(ProviderRegistry.getRegisteredCapabilities())
    }

    fun isFeatureSupported(featureNameWithVersion: String): Boolean {
        return supportedFeatures.contains(featureNameWithVersion)
    }

    fun getAllSupportedFeatures(): Set<String> {
        return supportedFeatures
    }

    /**
     * Negotiate package requirements.
     * @return Pair(isCompatible: Boolean, missingFeatures: List<String>)
     */
    fun negotiate(requiredFeatures: List<String>): Pair<Boolean, List<String>> {
        val missing = ArrayList<String>()
        for (feat in requiredFeatures) {
            if (!isFeatureSupported(feat)) {
                missing.add(feat)
            }
        }
        return Pair(missing.isEmpty(), missing)
    }

    /**
     * Negotiate optional features with fallback degradation policies.
     */
    fun negotiateOptional(optionalFeatures: List<String>): Map<String, Boolean> {
        val results = HashMap<String, Boolean>()
        for (feat in optionalFeatures) {
            results[feat] = isFeatureSupported(feat)
        }
        return results
    }
}

