package com.example.engine.scene

import com.example.engine.capability.BoundExecutionClosure
import com.example.engine.contract.CompiledVisualContract
import com.example.engine.render.CompiledRenderResources
import com.example.engine.render.PassGraph
import com.example.engine.render.RegionMaskPass

/**
 * Immutable CompiledEffect: All references, params, selectors, and expressions
 * resolved to indexed tables at install time (README Section 2, 5 & 21 Step 3).
 * Zero string lookups and zero JSON parsing during the render frame loop!
 */
data class CompiledEffect(
    val packageId: String,
    val packageName: String,
    val schemaVersion: String,
    val nodes: List<CompiledNode>,
    val materials: Map<String, CompiledMaterial>,
    val assets: Map<String, CompiledAsset>,
    val lighting: CompiledLighting?,
    val signalBus: SignalBus,
    val behaviorRunner: BehaviorRunner,
    val anchorResolver: AnchorResolver,
    val propertySlots: PropertySlots,
    val passGraph: PassGraph = PassGraph.defaultCanonical9StageGraph(),
    val maskDefs: Map<String, RegionMaskPass.MaskExpr> = RegionMaskPass.BUILTIN_MASKS,
    val requiredLandmarkCount: Int = 478,
    val requiresPose: Boolean = true,
    val requiresBlendshapes: Boolean = true,
    val requiresIris: Boolean = false,
    val requestedBlendshapes: Set<String> = emptySet(),
    val photoPolicy: CompiledPhotoPolicy = CompiledPhotoPolicy(),
    val lifecyclePolicy: CompiledLifecyclePolicy = CompiledLifecyclePolicy(),
    /**
     * Category 8 R1.1 compiled Camera / Layer / Render-Target model. Defaults to the implicit
     * pre-R1 contract (one perspective camera, `default` layer, `$scene` target).
     */
    val renderResources: CompiledRenderResources = CompiledRenderResources.defaultImplicit(),
    /**
     * Category 9 Phase 2 (P2.1): the package's own content-budget declaration, parsed and
     * range-checked at compile time. [CompiledBudgets.DEFAULT] means the package declared nothing,
     * which is *not* the same as declaring every key at the engine cap.
     *
     * Carried so the runtime has the declaration without re-parsing JSON. Nothing reads it yet:
     * static enforcement is P2.2 and runtime arbitration is P2.4. It is deliberately kept out of
     * `EffectiveTierConfig`, whose every field participates in the quality plan's equality test.
     *
     * Declared last so that adding it cannot renumber any existing positional construction.
     */
    val budgets: CompiledBudgets = CompiledBudgets.DEFAULT,
    /**
     * Category 9 Phase 2 (P2.4): the render-target model this manifest compiles to, retained so the
     * runtime can re-estimate it at the live viewport instead of scaling a reference figure.
     *
     * **Telemetry only** — nothing reads it to accept, reject, demote or fail. Null when the model
     * could not be built (the constructors that predate it, and any caller that does not supply one).
     */
    val rtBudgetModel: com.example.engine.render.RtMemoryBudget.Model? = null,
    /**
     * XACA X3: compiled xfilter/4 visual contract/variants. Null for xfilter/3 and legacy packages.
     * Carried for X4 selection only; X3 runtime code does not read it for tier/loading/rendering.
     */
    val visualContract: CompiledVisualContract? = null,
    /**
     * XACA A03: authoritative immutable plan binding & resource closure. Non-null when bound to
     * a selected [com.example.engine.capability.ExecutionPlan]; preserved across
     * [newRuntimeInstance] so multi-face, photo, video and context recovery share the exact closure.
     */
    val executionClosure: BoundExecutionClosure? = null,
    /**
     * SS-P1 (SS-05/SS-07): per-node face-lifecycle scoping derived by
     * [FaceTrackingDependencyAnalyzer]. `true` = node follows face tracking/fade/lens-switch
     * suppression; `false` = node is proven face-independent (global post, overlay, non-transfer
     * captureScreenRect) and continues rendering without a face. Null only for legacy direct test
     * constructors (evaluated conservatively on demand).
     */
    val nodeFollowsFaceLifecycle: BooleanArray? = null,
    /**
     * SS-P1 (SS-07): true when this effect contains at least one proven face-independent drawable
     * node or global post pass that can render without a tracked face.
     */
    val hasFaceIndependentNodes: Boolean = false,
    /**
     * SS-P4 (SS-11): true when the effect actually samples the 2D camera copy texture (`$camera`
     * pass reads, `facialTransfer`, or camera-blended `faceTexture@1`). Null only for legacy direct
     * test constructors (computed on demand via [effectiveRequiresCameraCopy]).
     */
    val requiresCameraCopy: Boolean? = null
) {
    /** SS-P4 (SS-11): true when this effect requires allocating/drawing `cameraCopyFbo`. */
    fun effectiveRequiresCameraCopy(): Boolean {
        requiresCameraCopy?.let { return it }
        return FaceTrackingDependencyAnalyzer.computeRequiresCameraCopy(nodes, materials, passGraph, maskDefs)
    }
    /** SS-P1 (SS-05): true when any tracking output (pose, landmarks, blendshapes, or iris) is required. */
    val requiresFaceTracking: Boolean
        get() = requiresPose || requiredLandmarkCount > 0 || requiresBlendshapes || requiresIris

    /** SS-P1 (SS-07): true when node [index] is proven face-independent. */
    fun isNodeFaceIndependent(index: Int): Boolean {
        val flags = nodeFollowsFaceLifecycle
        if (flags != null && index in flags.indices) {
            return !flags[index]
        }
        val node = nodes.getOrNull(index) ?: return false
        val screenComp = node.effectiveScreenComposition(materials)
        if (screenComp != null) {
            return screenComp.lifecycleScope == ScreenLifecycleScope.ALWAYS &&
                com.example.engine.render.ModelRenderer.resolvePrimaryModelMaterial(node, materials)?.facialTransfer == null
        }
        return when (node.type) {
            "overlay" -> true
            "post" -> node.faceMeshRegion == null &&
                com.example.engine.render.PostRenderer.normalizeEffectName(node.postEffect ?: "") in
                FaceTrackingDependencyAnalyzer.GLOBAL_POST_EFFECTS
            "sprite" -> node.captureScreenRect != null &&
                com.example.engine.render.ModelRenderer.resolvePrimaryModelMaterial(node, materials)?.facialTransfer == null
            else -> false
        }
    }

    /** Effective per-node face-lifecycle array (zero allocation when compiled/bound). */
    fun effectiveNodeFollowsFaceLifecycle(): BooleanArray {
        val existing = nodeFollowsFaceLifecycle
        if (existing != null && existing.size == nodes.size) return existing
        return BooleanArray(nodes.size) { i -> !isNodeFaceIndependent(i) }
    }

    /** True when this effect has any face-independent drawable content (handles direct test constructors). */
    fun effectiveHasFaceIndependentNodes(): Boolean {
        if (nodeFollowsFaceLifecycle != null) return hasFaceIndependentNodes
        for (i in nodes.indices) {
            val n = nodes[i]
            if (n.type != "group" && isNodeFaceIndependent(i)) return true
        }
        return false
    }

    fun reset() {
        propertySlots.reset()
        behaviorRunner.reset()
    }

    /**
     * Phase 6 shared-effect instancing.
     *
     * Static compiled data (nodes, materials, assets, pass graph, anchors, masks, tier policy) is
     * shared by reference; only the mutable runtime (signals, property slots, behavior state) is
     * fresh. The caller owns a separate `SceneEvaluator` for this instance.
     */
    fun newRuntimeInstance(): CompiledEffect = copy(
        signalBus = SignalBus(
            totalSlots = signalBus.totalSlots,
            derivedSignals = signalBus.derivedSignals,
            slotIndexMap = signalBus.slotIndexMap
        ),
        behaviorRunner = behaviorRunner.freshCopy(),
        propertySlots = propertySlots.freshCopy()
    )
}

/**
 * Phase 5: one glTF morph-target weight binding. The target weight is
 * `signalSlotValue * scale + offset`, clamped to 0..1 at evaluation time.
 */
data class MorphBinding(
    val targetIndex: Int,
    val signalSlot: Int,
    val scale: Float,
    val offset: Float
)

/**
 * Category 10 W2 (P-W2.2): one expression-driven glTF joint binding. Applied to the named (or
 * indexed) joint node's local TRS after clip sampling and before local-matrix evaluation:
 * `value = signalSlotValue * scale + offset`.
 *  - `rotation`: rotate by `angleDeg * value` degrees around [axis]
 *  - `translation`: add `axis * value`
 *  - `scale`: multiply the joint scale by `(1 + value)`
 */
data class JointBinding(
    val jointName: String,
    val jointIndex: Int,
    val property: String, // "rotation" | "translation" | "scale"
    val signalSlot: Int,
    val axis: FloatArray,
    val angleDeg: Float,
    val scale: Float,
    val offset: Float
)

data class CompiledNode(
    val index: Int,
    val id: String,
    val parentIndex: Int,
    val tags: List<String>,
    val type: String, // "sprite", "model", "faceMesh", "occluder", "post", "overlay", "eyeColor", "group"
    val anchor: String?,
    val basePosition: FloatArray, // [x, y, z] in FW
    val baseRotation: FloatArray, // [qx, qy, qz, qw]
    val baseScale: FloatArray,    // [sx, sy, sz]
    val rotationFollow: String,   // allowed: "full" | "roll" | "none" (validated by PackageValidator/Compiler)
    val materialId: String?,
    val baseVisible: Boolean,
    val baseOpacity: Float,
    val renderOrder: Int,
    // Type-specific fields
    val spriteAssetId: String? = null,
    val spriteWidthFW: Float = 0.5f,
    val spriteHeightFW: Float = 0.5f,
    val spritePivot: FloatArray = floatArrayOf(0.5f, 0.5f),
    val modelAssetId: String? = null,
    val occluderShape: String? = null, // "faceMesh", "ellipsoid", "box", "noseBridge", "customMesh"
    val pushBackFW: Float = 0.015f,
    val radiiFW: FloatArray? = null,
    val occluderSegments: IntArray? = null,
    val faceMeshRegion: String? = null,
    val postEffect: String? = null,
    val postParams: Map<String, Float> = emptyMap(),
    val postAssetId: String? = null,
    val overlayFit: String = "cover",
    val overlaySafeArea: Boolean = false,
    val spriteRows: Int = 1,
    val spriteCols: Int = 1,
    val spriteFps: Float = 0f,
    val spriteLoop: Boolean = true,
    val spriteFrameCount: Int = 0,
    val spriteFrameIndex: Int = -1,
    val spriteStartFrame: Int = 0,
    val particleCount: Int = 1,
    val particleSpreadX: Float = 0.35f,
    val particleSpreadY: Float = 0.35f,
    val particleDriftX: Float = 0f,
    val particleDriftY: Float = 0f,
    val particleTwinkleSpeed: Float = 0f,
    val particleScaleMin: Float = 0.65f,
    val particleScaleMax: Float = 1.15f,
    val particleSeed: Int = 0,
    // ---- Phase 1 (2D Face Image parity) sprite controls. All default to the historical
    // behaviour so packages that do not set them compile and render identically. ----
    /** Texture stretch mode: see [ALLOWED_STRETCH_MODES]. Default [STRETCH_STRETCH]. */
    val spriteStretch: String = STRETCH_STRETCH,
    /** Mirror the sprite's U axis (image left/right flip). */
    val spriteFlipH: Boolean = false,
    /** Mirror the sprite's V axis (image top/bottom flip). */
    val spriteFlipV: Boolean = false,
    /**
     * Snap "Align to Camera" for the 2D Face Image: [ALIGN_OFF] (default, follows the head via
     * [rotationFollow]), [ALIGN_FULL] (screen-facing spherical billboard) or [ALIGN_Y_AXIS]
     * (cylindrical billboard: only the head's yaw about the camera Y axis is kept).
     */
    val alignToCamera: String = ALIGN_OFF,
    // ---- Phase 4 faceMesh geometry controls. Defaults preserve the historical full 468 mesh;
    // a package that opts into `parts` gets Snap's Face + Eye Corner default. ----
    /** Bitmask of enabled geometry parts; see [FACE_MESH_PART_FACE] etc. */
    val faceMeshPartsMask: Int = FACE_MESH_PARTS_ALL,
    /** Optional external glTF mesh asset mapped 1:1 onto the 468 landmarks. */
    val faceMeshExternalAssetId: String? = null,
    /** Uniform scale applied to the external mesh around the face origin. */
    val faceMeshExternalScale: Float = 1f,
    /** Which external-mesh TEXCOORD set supplies the Face Mesh map UV (0..3). */
    val faceMeshExternalUvSet: Int = 0,
    /** Multiplier applied to expression-driven attenuation (jaw/eye) for the external mesh. */
    val faceMeshExpressionMultiplier: Float = 1f,
    // ---- Phase 5: glTF morph targets driven by signals ----
    val morphBindings: List<MorphBinding> = emptyList(),
    /** Category 10 W2 (P-W2.2): expression-driven joint bindings (model nodes only). */
    val jointBindings: List<JointBinding> = emptyList(),
    /**
     * Category 8 R1.1 render layer. Cameras with an explicit `renderGraph` select nodes by layer;
     * the default keeps every existing package on the implicit `default` layer.
     */
    val layer: String = CompiledRenderResources.DEFAULT_LAYER,
    /**
     * BUG-04: opt-in rigid-attachment damping. `null` means no damping (the historical behaviour);
     * only a root `model`/`sprite` node that declares an `attachment` block compiles one.
     */
    val attachment: RigidAttachment? = null,
    val captureScreenRect: CaptureScreenRect? = null,
    /**
     * SS-P2 internal screen-space composition ownership and layout descriptor.
     * Populated by lowering legacy `overlay` and `captureScreenRect` nodes or internal engine
     * screen-space nodes. Public manifest exposure is deferred to SS-P3.
     */
    val screenComposition: CompiledScreenComposition? = null
) {
    /**
     * Returns the authoritative [CompiledScreenComposition] for this node, falling back to
     * deterministic legacy lowering for direct test-constructed `overlay` / `captureScreenRect`
     * nodes that bypassed [com.example.engine.pkg.Compiler].
     */
    fun effectiveScreenComposition(materials: Map<String, CompiledMaterial>): CompiledScreenComposition? {
        screenComposition?.let { return it }
        if (type == "overlay") return CompiledScreenComposition.forLegacyOverlay(this)
        captureScreenRect?.let { rect ->
            val mat = com.example.engine.render.ModelRenderer.resolvePrimaryModelMaterial(this, materials)
            return CompiledScreenComposition.forCaptureScreenRect(
                rect = rect,
                hasFacialTransfer = mat?.facialTransfer != null
            )
        }
        return null
    }
    companion object {
        const val ROTATION_FOLLOW_FULL = "full"
        const val ROTATION_FOLLOW_ROLL = "roll"
        const val ROTATION_FOLLOW_NONE = "none"

        /**
         * The complete set of `transform.rotationFollow` values the scene layer implements
         * (see [com.example.engine.scene.SceneEvaluator.evaluate]).
         *
         * `"eyeLine"` was previously listed in the field comment but never implemented — it fell
         * through to `"full"`. Phase 0 removed it: eye-line roll is not an engine behaviour, and
         * the `useEyeLineRoll` hint some packages carry is currently unread. Unknown values now
         * fail validation instead of silently degrading to `"full"`.
         */
        val ALLOWED_ROTATION_FOLLOW_VALUES: Set<String> =
            linkedSetOf(ROTATION_FOLLOW_FULL, ROTATION_FOLLOW_ROLL, ROTATION_FOLLOW_NONE)

        // ---- Phase 1 texture stretch modes ----
        /** Fill the `widthFW × heightFW` box exactly, ignoring texture aspect (historical). */
        const val STRETCH_STRETCH = "stretch"
        /** Preserve aspect and fit entirely inside the box (letterbox/pillarbox). */
        const val STRETCH_FIT = "fit"
        /** Alias of [STRETCH_FIT], matching the overlay/`fit` vocabulary already in packages. */
        const val STRETCH_CONTAIN = "contain"
        /** Preserve aspect and fill the box, cropping the overflowing axis with a symmetric UV window. */
        const val STRETCH_COVER = "cover"
        /** Preserve aspect and repeat the texture across the box (one tile tall). */
        const val STRETCH_TILE = "tile"

        val ALLOWED_STRETCH_MODES: Set<String> =
            linkedSetOf(STRETCH_STRETCH, STRETCH_FIT, STRETCH_CONTAIN, STRETCH_COVER, STRETCH_TILE)

        // ---- Phase 1 Align to Camera (billboard) ----
        /** Follow the head pose normally via [rotationFollow] (default; historical behaviour). */
        const val ALIGN_OFF = "off"
        /** Spherical billboard: the quad is screen-facing, position still tracks the head. */
        const val ALIGN_FULL = "full"
        /** Cylindrical billboard: only the head's yaw about the camera Y axis is applied. */
        const val ALIGN_Y_AXIS = "yAxis"

        val ALLOWED_ALIGN_TO_CAMERA_VALUES: Set<String> =
            linkedSetOf(ALIGN_OFF, ALIGN_FULL, ALIGN_Y_AXIS)

        // ---- Phase 3 occluder shapes ----
        const val OCCLUDER_FACE_MESH = "faceMesh"
        const val OCCLUDER_ELLIPSOID = "ellipsoid"
        const val OCCLUDER_BOX = "box"
        /** Dedicated nose-bridge box anchored to `nose_bridge` (Phase 3). */
        const val OCCLUDER_NOSE_BRIDGE = "noseBridge"
        /** Asset-backed glTF occluder mesh using the `occluder@1` material template (Phase 3). */
        const val OCCLUDER_CUSTOM_MESH = "customMesh"

        val ALLOWED_OCCLUDER_SHAPES: Set<String> = linkedSetOf(
            OCCLUDER_FACE_MESH,
            OCCLUDER_ELLIPSOID,
            OCCLUDER_BOX,
            OCCLUDER_NOSE_BRIDGE,
            OCCLUDER_CUSTOM_MESH
        )

        // ---- Phase 4 faceMesh geometry parts ----
        const val FACE_MESH_PART_FACE = 1
        const val FACE_MESH_PART_EYE = 2
        const val FACE_MESH_PART_EYE_CORNER = 4
        const val FACE_MESH_PART_MOUTH = 8
        /** All four canonical-mesh parts (historical full-mesh rendering). */
        const val FACE_MESH_PARTS_ALL = 15
        /** Snap's default when a `parts` object is present: Face + Eye Corner. */
        const val FACE_MESH_PARTS_SNAP_DEFAULT = 5
        /** Part keys accepted in a manifest's `parts` / `geometry` object. */
        val FACE_MESH_PART_KEYS: Map<String, Int> = linkedMapOf(
            "face" to FACE_MESH_PART_FACE,
            "eye" to FACE_MESH_PART_EYE,
            "eyecorner" to FACE_MESH_PART_EYE_CORNER,
            "eye_corner" to FACE_MESH_PART_EYE_CORNER,
            "mouth" to FACE_MESH_PART_MOUTH
        )

        /**
         * Phase 4 data prerequisite: the pinned topology is the 468-vertex MediaPipe mesh only.
         * Skull/Ear geometry and UV1 need an extended topology asset that is not bundled, so
         * requesting those toggles fails closed with a named error rather than silently no-op.
         */
        const val FACE_MESH_EXTENDED_TOPOLOGY_AVAILABLE = false

        /** Phase 5: maximum morph-weight bindings per model node (matches the loader target cap). */
        const val MAX_MORPH_BINDINGS = 8

        /** Category 10 W2 (P-W2.2): maximum joint bindings per model node. */
        const val MAX_JOINT_BINDINGS = 8

        val ALLOWED_JOINT_BINDING_PROPERTIES: Set<String> =
            setOf("rotation", "translation", "scale")

        /**
         * Named pivot presets mapped onto the existing continuous `[0..1]²` `spritePivot` value.
         *
         * The engine's pivot convention is: the point of the quad given by `(p, q)` is placed at
         * the anchor, where the sampled image coordinate at the anchor is `(u, v) = (p, 1 - q)`.
         * The presets below are therefore the numeric values that land the *named* image corner on
         * the anchor (proved empirically by `Phase1FaceImageParityUnitTest`).
         */
        val PIVOT_PRESETS: Map<String, FloatArray> = linkedMapOf(
            "top_left" to floatArrayOf(0f, 1f),
            "top_center" to floatArrayOf(0.5f, 1f),
            "top_right" to floatArrayOf(1f, 1f),
            "center_left" to floatArrayOf(0f, 0.5f),
            "center" to floatArrayOf(0.5f, 0.5f),
            "center_right" to floatArrayOf(1f, 0.5f),
            "bottom_left" to floatArrayOf(0f, 0f),
            "bottom_center" to floatArrayOf(0.5f, 0f),
            "bottom_right" to floatArrayOf(1f, 0f)
        )

        /**
         * Resolves a pivot preset name (case/`-`/`_`/space-insensitive) to a clone of its numeric
         * pivot, or `null` when the name is unknown.
         */
        fun pivotForPreset(name: String): FloatArray? {
            val key = name.trim().lowercase().replace('-', '_').replace(' ', '_')
            val normalized = when (key) {
                "middle" -> "center"
                "topleft" -> "top_left"
                "topcenter" -> "top_center"
                "topright" -> "top_right"
                "centerleft", "middle_left" -> "center_left"
                "centerright", "middle_right" -> "center_right"
                "bottomleft" -> "bottom_left"
                "bottomcenter" -> "bottom_center"
                "bottomright" -> "bottom_right"
                else -> key
            }
            return PIVOT_PRESETS[normalized]?.clone()
        }
    }
}

/**
 * Category 10 W4 (P-W4.0): selective facial texture transfer configuration on a material.
 * [source] selects the complete region: `left_eye`, `right_eye` or `mouth`.
 */
/**
 * Category 10 W4.6: opt-in deformable 2D contour geometry for a transfer material.
 *
 * [outer] / [inner] are closed destination polygons in the target's authored local UV (top-left
 * origin, `[u, v]` pairs) matching the landmark-loop ordering of the declared `source`
 * (`left_eye`/`right_eye`: 16 points; `mouth`: 20 outer + optional 20 inner aperture points).
 * [centerU]/[centerV] and [innerCenterU]/[innerCenterV] are the authored polygon centroids;
 * [scale] is the characteristic half-extent used to normalize contour-distance feathering.
 * Every field is immutable and compiled once; per-frame source contours live in the runtime frame.
 */
data class FacialTransferContourPlan(
    val outer: FloatArray,
    val inner: FloatArray?,
    val centerU: Float,
    val centerV: Float,
    val innerCenterU: Float,
    val innerCenterV: Float,
    val scale: Float,
    val colorMatch: Float
) {
    val outerCount: Int get() = outer.size / 2
    val innerCount: Int get() = (inner?.size ?: 0) / 2
}

/**
 * Category 10 W4 (P-W4.0): selective facial texture transfer configuration on a material.
 * [source] selects the complete region: `left_eye`, `right_eye` or `mouth`.
 *
 * Category 10 W4.6: [mapping] is opt-in — `"frame"` (default) preserves the legacy W4.0–W4.5
 * bounding-box + elliptical transfer byte-for-byte; `"contour"` uses the compiled [contourPlan]
 * with landmark-driven deformable geometry, contour-distance feathering and boundary colour
 * matching.
 */
data class FacialTransfer(
    val source: String, // "left_eye" | "right_eye" | "mouth"
    val strength: Float = 1f,
    val feather: Float = 0.15f,
    /**
     * Category 10 W4 (P-W4.4): material-specific tier `paramOverrides` keys precomputed once at
     * compile time (e.g. `mat:<materialId>.transferStrength`), so the render loop resolves tier
     * strength without building strings or allocating per frame.
     */
    val tierStrengthKeys: List<String> = emptyList(),
    /** Category 10 W4.6: `"frame"` (legacy default) or `"contour"` (opt-in deformable mapping). */
    val mapping: String = "frame",
    /** Category 10 W4.6: compiled destination contour geometry; non-null only for `"contour"`. */
    val contourPlan: FacialTransferContourPlan? = null
) {
    companion object {
        val ALLOWED_SOURCES: Set<String> = setOf("left_eye", "right_eye", "mouth")

        /**
         * Category 10 W4 (P-W4.4): tier `disablePasses` tokens that disable transfer for the whole
         * package. The capability id is accepted so an author can write the feature name directly;
         * setting an effective strength of 0 via `paramOverrides` is the per-material equivalent.
         */
        const val DISABLE_TOKEN = "facialTransfer"
        const val DISABLE_CAPABILITY = "material.facialTransfer@1"

        /** Global tier `paramOverrides` key lowering/raising every transfer material's strength. */
        const val GLOBAL_STRENGTH_KEY = "facialTransfer.strength"

        /** Category 10 W4.6: supported `transfer.mapping` values. */
        const val MAPPING_FRAME = "frame"
        const val MAPPING_CONTOUR = "contour"
        /** Category 10 W4.6: maximum destination contour points (mouth outer/inner = 20). */
        const val MAX_CONTOUR_POINTS = 20
        /** Category 10 W4.6: default subtle boundary colour match factor. */
        const val DEFAULT_COLOR_MATCH = 0.35f

        /** Material-specific tier `paramOverrides` keys, in precedence order. */
        fun strengthKeysFor(materialId: String): List<String> = listOf(
            "mat:$materialId.transferStrength",
            "$materialId.transferStrength",
            "mat:$materialId.transfer.strength"
        )
    }
}

data class CompiledMaterial(
    val id: String,
    val template: String, // "unlit@1", "lambert@1", "pbr@1", "faceTexture@1"
    val mapAssetId: String?,
    val maskAssetId: String?,
    val normalMapAssetId: String? = null,
    val metallicRoughnessMapAssetId: String? = null,
    val occlusionMapAssetId: String? = null,
    val emissiveMapAssetId: String? = null,
    val color: FloatArray = floatArrayOf(1f, 1f, 1f),
    val opacity: Float = 1f,
    val metallic: Float = 0.0f,
    val roughness: Float = 0.45f,
    val normalScale: Float = 1.0f,
    val occlusionStrength: Float = 1.0f,
    val fresnelSheen: Float = 0.15f,
    val emissive: FloatArray = floatArrayOf(0f, 0f, 0f),
    val hasExplicitMetallic: Boolean = false,
    val hasExplicitRoughness: Boolean = false,
    val hasExplicitEmissive: Boolean = false,
    val uvLayout: String = "mediapipe_canonical_468_v1",
    val protectEyes: Boolean = true,
    val protectLips: Boolean = true,
    val protectMouthInterior: Boolean = true,
    val blend: String = "alpha", // "opaque", "alpha", "additive", "multiply", "softLight", "screen"
    val doubleSided: Boolean = false,
    val depthTest: Boolean = true,
    val depthWrite: Boolean = true,
    val cull: Boolean = true,
    /** Category 10 W4 (P-W4.0): optional facial texture transfer (null = historical material). */
    val facialTransfer: FacialTransfer? = null
)

data class CompiledAsset(
    val id: String,
    val type: String, // "image", "model", "mask", "lut"
    val localPath: String,
    val sha256: String,
    val bytes: Long,
    /** Intrinsic pixel width read from the image header at compile time (0 when unknown). */
    val width: Int = 0,
    /** Intrinsic pixel height read from the image header at compile time (0 when unknown). */
    val height: Int = 0
) {
    /** Intrinsic texture aspect ratio (`width / height`), or 1 when either dimension is unknown. */
    val aspectRatio: Float
        get() = if (width > 0 && height > 0) width.toFloat() / height.toFloat() else 1f
}

data class CompiledLighting(
    val space: String = "camera",
    val ambient: FloatArray = floatArrayOf(0.3f, 0.3f, 0.3f),
    val dirToLight: FloatArray = floatArrayOf(-0.35f, 0.65f, 0.68f),
    val lightColor: FloatArray = floatArrayOf(1f, 1f, 1f),
    val lightIntensity: Float = 0.8f,
    val lightCount: Int = 1,
    val lightDirs: FloatArray = floatArrayOf(
        dirToLight.getOrElse(0) { -0.35f },
        dirToLight.getOrElse(1) { 0.65f },
        dirToLight.getOrElse(2) { 0.68f },
        0f, 0f, 1f
    ),
    val lightColors: FloatArray = floatArrayOf(
        lightColor.getOrElse(0) { 1f },
        lightColor.getOrElse(1) { 1f },
        lightColor.getOrElse(2) { 1f },
        0f, 0f, 0f
    ),
    val lightIntensities: FloatArray = floatArrayOf(lightIntensity, 0f)
) {
    companion object {
        const val MAX_LIGHTS = 2
    }
}

data class CompiledPhotoPolicy(
    val clips: String = "settle", // "settle", "freeze"
    val triggers: String = "disarmed",
    val timeSec: Float? = null,
    val seed: Int? = null,
    val noFacePolicy: String = ScreenSpaceManifestContract.NO_FACE_POLICY_SKIP
)

data class CompiledLifecyclePolicy(
    val holdMs: Long = 150L,
    val fadeMs: Long = 200L,
    val fadeCurve: String = "cubicOut",
    val afterFade: String = "hideAndReset",
    val cancelFade: Boolean = true,
    val easeInMs: Long = 100L,
    val preserveState: Boolean = true,
    val replayStartOn: Boolean = false
)
