package com.example.engine.scene

import com.example.engine.perception.FaceLandmarkContract
import com.example.engine.render.ModelRenderer
import com.example.engine.render.PassGraph
import com.example.engine.render.PassStageKind
import com.example.engine.render.PostRenderer
import com.example.engine.render.RegionMaskPass
import com.example.engine.render.RenderTargetRef
import java.util.Collections

/**
 * SS-P1 (SS-05 / SS-07): Conservative, transitive face-tracking dependency analyzer.
 *
 * Derives authoritative tracker requirements and per-node face-lifecycle scoping from a compiled
 * effect or a bound [com.example.engine.capability.ExecutionPlan] closure (nodes, materials,
 * pass graph, masks, anchors, behaviors, derived signals, morph/joint bindings, and bound
 * execution tokens).
 *
 * Conservative fail-closed rule: any unknown node type, unknown material template, unknown post
 * effect, unknown pass template, unknown mask identifier, unknown signal token, or unknown trigger/
 * clip event retains face tracking rather than skipping it.
 */
object FaceTrackingDependencyAnalyzer {

    /** Allow-listed fullscreen post effects proven to operate strictly on pixels without face data. */
    val GLOBAL_POST_EFFECTS: Set<String> = setOf(
        "colorGrade",
        "colorMatrix",
        "vignette",
        "blur",
        "softFocus",
        "lut",
        "grain",
        "sharpen"
    )

    private val KNOWN_NON_FACE_MATERIAL_TEMPLATES: Set<String> = setOf(
        "unlit@1",
        "lambert@1",
        "pbr@1",
        "occluder@1"
    )

    private val KNOWN_FACE_INDEPENDENT_SIGNALS: Set<String> = setOf(
        "time.render",
        "input.tap"
    )

    private val KNOWN_FACE_INDEPENDENT_EVENTS: Set<String> = setOf(
        "",
        "tap"
    )

    data class AnalysisResult(
        val requiresPose: Boolean,
        val requiresLandmarks: Boolean,
        val requiredLandmarkCount: Int,
        val requiresBlendshapes: Boolean,
        val requiresIris: Boolean,
        val requestedBlendshapes: Set<String>,
        val nodeFollowsFaceLifecycle: BooleanArray,
        val hasFaceIndependentNodes: Boolean,
        /** SS-P4 (SS-11): true only when the bound effect actually reads `$camera` / camera copy. */
        val requiresCameraCopy: Boolean = false
    ) {
        val requiresFaceTracking: Boolean
            get() = requiresPose || requiresLandmarks || requiresBlendshapes || requiresIris
    }

    /**
     * Analyzes [nodes], [materials], [passGraph], [maskDefs], [signalBus], and [behaviorRunner]
     * to compute exact tracking requirements and per-node face-lifecycle flags.
     *
     * When called from [com.example.engine.capability.ExecutionPlanBinder], [boundExecutionTokens]
     * supplies the variant's bound capability tokens so unknown/face-specific tokens are included.
     * When called from [com.example.engine.pkg.Compiler], [explicitIrisFeature] preserves legacy
     * `requires.features` declarations (`tracker.iris@1`, `node.eyeColor@1`).
     */
    fun analyze(
        nodes: List<CompiledNode>,
        materials: Map<String, CompiledMaterial>,
        passGraph: PassGraph,
        maskDefs: Map<String, RegionMaskPass.MaskExpr>,
        signalBus: SignalBus,
        behaviorRunner: BehaviorRunner,
        propertySlots: PropertySlots? = null,
        explicitIrisFeature: Boolean = false,
        boundExecutionTokens: Collection<String> = emptyList()
    ): AnalysisResult {
        val nodeCount = nodes.size
        val nodeFaceDependent = BooleanArray(nodeCount)
        val nodeDrawableFaceIndependent = BooleanArray(nodeCount)
        val requestedBlendshapes = LinkedHashSet<String>()

        var requiresTracking = false
        var requiresIris = explicitIrisFeature
        var hasRecolor = false
        var hasTeethMask = false
        var hasFaceMesh = false

        // 1. Analyze signal slots transitively (base signals + derived ExpressionVM programs).
        val totalSlots = signalBus.totalSlots.coerceAtLeast(0)
        val slotFaceDependent = BooleanArray(totalSlots) { true }
        val slotBlendshapes = Array<MutableSet<String>?>(totalSlots) { null }
        val slotNameByIndex = HashMap<Int, String>(signalBus.slotIndexMap.size * 2)
        for ((name, idx) in signalBus.slotIndexMap) {
            if (idx in 0 until totalSlots) {
                slotNameByIndex[idx] = name
            }
        }
        val derivedSlotSet = HashSet<Int>(signalBus.derivedSignals.size * 2)
        for ((targetSlot, _) in signalBus.derivedSignals) {
            derivedSlotSet.add(targetSlot)
        }
        for (slot in 0 until totalSlots) {
            if (slot in derivedSlotSet) continue
            val name = slotNameByIndex[slot]
            if (name != null && name in KNOWN_FACE_INDEPENDENT_SIGNALS) {
                slotFaceDependent[slot] = false
            } else {
                // Any face.*, time.sinceAcquired, or unknown signal slot conservatively needs tracking.
                slotFaceDependent[slot] = true
                if (name != null && name.startsWith("face.blend.")) {
                    val bs = name.removePrefix("face.blend.")
                    if (bs.isNotEmpty()) {
                        slotBlendshapes[slot] = linkedSetOf(bs)
                    }
                }
            }
        }
        // Derived signals are already in topological order.
        for ((targetSlot, program) in signalBus.derivedSignals) {
            if (targetSlot !in 0 until totalSlots) {
                requiresTracking = true
                continue
            }
            var dep = false
            var collected: MutableSet<String>? = null
            for (ref in program.referencedSlots) {
                if (ref !in 0 until totalSlots || slotFaceDependent[ref]) {
                    dep = true
                }
                if (ref in 0 until totalSlots) {
                    val refBs = slotBlendshapes[ref]
                    if (refBs != null && refBs.isNotEmpty()) {
                        if (collected == null) collected = LinkedHashSet()
                        collected.addAll(refBs)
                    }
                }
            }
            slotFaceDependent[targetSlot] = dep
            slotBlendshapes[targetSlot] = collected
            if (dep) {
                requiresTracking = true
                if (collected != null) requestedBlendshapes.addAll(collected)
            }
        }

        fun isSlotFaceDependent(slot: Int): Boolean =
            slot !in 0 until totalSlots || slotFaceDependent[slot]

        fun collectSlotBlendshapes(slot: Int) {
            if (slot in 0 until totalSlots) {
                slotBlendshapes[slot]?.let { requestedBlendshapes.addAll(it) }
            }
        }

        // Helper: inspect a MaskExpr recursively; unknown/landmark/iris masks require tracking.
        fun analyzeMaskExpr(expr: RegionMaskPass.MaskExpr?): Pair<Boolean, Boolean> {
            // returns (requiresFaceTracking, requiresIris)
            return when (expr) {
                null -> true to false
                is RegionMaskPass.MaskExpr.TextureMask,
                is RegionMaskPass.MaskExpr.LuminanceKey -> false to false
                is RegionMaskPass.MaskExpr.IrisCircle -> true to true
                is RegionMaskPass.MaskExpr.LandmarkLoop -> {
                    val r = expr.regionName.lowercase()
                    val iris = r.contains("iris") || r.contains("sclera")
                    if (r.contains("teeth")) hasTeethMask = true
                    true to iris
                }
                is RegionMaskPass.MaskExpr.Feather -> analyzeMaskExpr(expr.input)
                is RegionMaskPass.MaskExpr.Invert -> analyzeMaskExpr(expr.input)
                is RegionMaskPass.MaskExpr.Union -> {
                    val a = analyzeMaskExpr(expr.a)
                    val b = analyzeMaskExpr(expr.b)
                    (a.first || b.first) to (a.second || b.second)
                }
                is RegionMaskPass.MaskExpr.Intersect -> {
                    val a = analyzeMaskExpr(expr.a)
                    val b = analyzeMaskExpr(expr.b)
                    (a.first || b.first) to (a.second || b.second)
                }
                is RegionMaskPass.MaskExpr.Subtract -> {
                    val a = analyzeMaskExpr(expr.a)
                    val b = analyzeMaskExpr(expr.b)
                    (a.first || b.first) to (a.second || b.second)
                }
            }
        }

        fun analyzeMaskRef(rawMaskRef: String): Pair<Boolean, Boolean> {
            val cleaned = rawMaskRef.removePrefix("\$mask:").trim()
            val norm = cleaned.lowercase().replace('-', '_')
            if (norm.contains("iris") || norm.contains("sclera")) requiresIris = true
            if (norm.contains("teeth")) hasTeethMask = true
            val expr = maskDefs[norm] ?: maskDefs[cleaned] ?: RegionMaskPass.BUILTIN_MASKS[norm]
            return if (expr != null) {
                analyzeMaskExpr(expr)
            } else {
                // Unknown or unresolved mask reference conservatively retains face tracking.
                true to (norm.contains("iris") || norm.contains("sclera"))
            }
        }

        // 2. Analyze every node and its bound material / masks / morph & joint bindings.
        val nodeIndexById = HashMap<String, Int>(nodeCount * 2)
        val nodesByMaterialId = HashMap<String, MutableList<Int>>()
        for (i in 0 until nodeCount) {
            val node = nodes[i]
            nodeIndexById[node.id] = i

            val mat = ModelRenderer.resolvePrimaryModelMaterial(node, materials)
            if (mat != null) {
                nodesByMaterialId.getOrPut(mat.id) { ArrayList(2) }.add(i)
            }
            if (!node.materialId.isNullOrBlank() && node.materialId != mat?.id) {
                nodesByMaterialId.getOrPut(node.materialId) { ArrayList(2) }.add(i)
            }

            var dep = false

            // Anchors, rigid attachment damping, morph/joint bindings.
            if (node.anchor != null && node.anchor != "none") dep = true
            if (node.attachment != null) dep = true
            for (mb in node.morphBindings) {
                dep = true
                collectSlotBlendshapes(mb.signalSlot)
            }
            for (jb in node.jointBindings) {
                dep = true
                collectSlotBlendshapes(jb.signalSlot)
            }

            // Material dependencies (facialTransfer, faceTexture@1, or unknown template).
            if (mat != null) {
                if (mat.facialTransfer != null) dep = true
                if (mat.template == "faceTexture@1") dep = true
                if (mat.template !in KNOWN_NON_FACE_MATERIAL_TEMPLATES) dep = true
            } else if (!node.materialId.isNullOrBlank() && node.materialId !in materials) {
                // Unresolved material reference conservatively retains tracking.
                dep = true
            }

            // Mask/region references on the node.
            val region = node.faceMeshRegion
            if (region != null) {
                val (maskDep, maskIris) = analyzeMaskRef(region)
                if (maskDep) dep = true
                if (maskIris) requiresIris = true
            }

            // SS-P2 internal screen-space composition ownership & lifecycle scope.
            val screenComp = node.screenComposition
            if (screenComp != null && screenComp.lifecycleScope == ScreenLifecycleScope.FACE) {
                dep = true
            }

            // Node-type classification (unknown types conservatively default to face-dependent).
            when (node.type) {
                "overlay" -> {
                    if (!dep) nodeDrawableFaceIndependent[i] = true
                }
                "post" -> {
                    val normEffect = PostRenderer.normalizeEffectName(node.postEffect ?: "")
                    if (normEffect in GLOBAL_POST_EFFECTS && region == null) {
                        if (!dep) nodeDrawableFaceIndependent[i] = true
                    } else {
                        // warp, bilateral, skinSoften, depthFade, or any unknown post effect.
                        dep = true
                    }
                }
                "sprite" -> {
                    if (node.captureScreenRect != null ||
                        (screenComp != null && screenComp.lifecycleScope == ScreenLifecycleScope.ALWAYS)
                    ) {
                        if (!dep) nodeDrawableFaceIndependent[i] = true
                    } else {
                        // Face-space / world-space sprite or FACE-scoped screen sprite requires head pose.
                        dep = true
                    }
                }
                "group" -> {
                    // Non-drawable container; face-dependent only if anchored / parented / targeted.
                }
                "faceMesh" -> {
                    dep = true
                    hasFaceMesh = true
                }
                "occluder" -> {
                    dep = true
                    if (node.occluderShape == CompiledNode.OCCLUDER_FACE_MESH) {
                        hasFaceMesh = true
                    }
                }
                "eyeColor" -> {
                    dep = true
                    hasRecolor = true
                    requiresIris = true
                }
                "recolor" -> {
                    dep = true
                    hasRecolor = true
                    val r = (node.faceMeshRegion ?: "iris").lowercase()
                    if (r.contains("iris") || r.contains("sclera")) requiresIris = true
                }
                "model" -> {
                    dep = true
                }
                else -> {
                    // Unknown node type conservatively requires face tracking.
                    dep = true
                }
            }

            nodeFaceDependent[i] = dep
            if (dep) {
                nodeDrawableFaceIndependent[i] = false
                requiresTracking = true
            }
        }

        // 3. Analyze behaviors (springs, clips, maps, triggers) and propagate face-dependency to target nodes.
        val dynParamKeyBySlot = HashMap<Int, String>()
        if (propertySlots != null) {
            for ((key, slotIdx) in propertySlots.dynamicParamIndexMap) {
                dynParamKeyBySlot[slotIdx] = key
            }
        }

        fun markDynamicTargetFaceDependent(write: BehaviorRunner.PropertyWrite) {
            if (write.nodeIndex in 0 until nodeCount) {
                nodeFaceDependent[write.nodeIndex] = true
                nodeDrawableFaceIndependent[write.nodeIndex] = false
                return
            }
            val key = dynParamKeyBySlot[write.dynamicParamSlotIndex] ?: return
            val targetId = key.substringAfter(':', "").substringBefore('.')
            if (targetId.isEmpty()) return
            when {
                key.startsWith("pass:") || key.startsWith("post:") || key.startsWith("sprite:") -> {
                    nodeIndexById[targetId]?.let { idx ->
                        nodeFaceDependent[idx] = true
                        nodeDrawableFaceIndependent[idx] = false
                    }
                }
                key.startsWith("mat:") -> {
                    nodesByMaterialId[targetId]?.forEach { idx ->
                        nodeFaceDependent[idx] = true
                        nodeDrawableFaceIndependent[idx] = false
                    }
                }
            }
        }

        // Springs always integrate face pose roll.
        for (spring in behaviorRunner.springs) {
            requiresTracking = true
            if (spring.targetNodeIndex in 0 until nodeCount) {
                nodeFaceDependent[spring.targetNodeIndex] = true
                nodeDrawableFaceIndependent[spring.targetNodeIndex] = false
            }
        }

        val clipById = HashMap<String, BehaviorRunner.CompiledClip>(behaviorRunner.clips.size * 2)
        for (clip in behaviorRunner.clips) {
            clipById[clip.id] = clip
            val startOn = clip.startOn?.trim().orEmpty()
            if (startOn !in KNOWN_FACE_INDEPENDENT_EVENTS) {
                requiresTracking = true
                if (clip.targetNodeIndex in 0 until nodeCount) {
                    nodeFaceDependent[clip.targetNodeIndex] = true
                    nodeDrawableFaceIndependent[clip.targetNodeIndex] = false
                }
            }
        }

        for (map in behaviorRunner.maps) {
            if (isSlotFaceDependent(map.inputSlotIndex)) {
                requiresTracking = true
                collectSlotBlendshapes(map.inputSlotIndex)
                for (write in map.writes) {
                    markDynamicTargetFaceDependent(write)
                }
            }
        }

        for (trig in behaviorRunner.triggers) {
            val triggerFaceDep = when {
                trig.onEvent != null -> trig.onEvent.trim() !in KNOWN_FACE_INDEPENDENT_EVENTS
                trig.inputSlotIndex != null -> {
                    val dep = isSlotFaceDependent(trig.inputSlotIndex)
                    if (dep) collectSlotBlendshapes(trig.inputSlotIndex)
                    dep
                }
                else -> true // Unknown trigger source conservatively retains tracking.
            }
            if (triggerFaceDep) {
                requiresTracking = true
                for (action in trig.onFire) {
                    action.propertyWrite?.let { markDynamicTargetFaceDependent(it) }
                    action.clipId?.let { cId ->
                        clipById[cId]?.let { clip ->
                            if (clip.targetNodeIndex in 0 until nodeCount) {
                                nodeFaceDependent[clip.targetNodeIndex] = true
                                nodeDrawableFaceIndependent[clip.targetNodeIndex] = false
                            }
                        }
                    }
                }
            }
        }

        // 4. Transitive parent propagation (fixed-point so any node declaration order is handled).
        var changed = true
        while (changed) {
            changed = false
            for (i in 0 until nodeCount) {
                if (nodeFaceDependent[i]) continue
                val parent = nodes[i].parentIndex
                if (parent in 0 until nodeCount && nodeFaceDependent[parent]) {
                    nodeFaceDependent[i] = true
                    nodeDrawableFaceIndependent[i] = false
                    requiresTracking = true
                    changed = true
                }
            }
        }

        // 5. Analyze custom PassGraph passes & mask reads/writes.
        if (passGraph.isCustomManifestGraph) {
            for (pass in passGraph.passes) {
                if (!passGraph.isPassEnabled(pass)) continue
                for (readRef in pass.parsedReads) {
                    if (readRef.kind == RenderTargetRef.TargetKind.MASK) {
                        val (maskDep, maskIris) = analyzeMaskRef(readRef.raw)
                        if (maskDep) requiresTracking = true
                        if (maskIris) requiresIris = true
                    }
                }
                if (pass.parsedWrites.kind == RenderTargetRef.TargetKind.MASK) {
                    val (maskDep, maskIris) = analyzeMaskRef(pass.parsedWrites.raw)
                    if (maskDep) requiresTracking = true
                    if (maskIris) requiresIris = true
                }
                when (pass.stageKind) {
                    PassStageKind.CAMERA_PIXEL_PASSES -> {
                        requiresTracking = true
                        val tmpl = pass.templateId.lowercase()
                        if (tmpl.contains("eyecolor") || tmpl.contains("recolor")) {
                            hasRecolor = true
                            if (tmpl.contains("eyecolor")) requiresIris = true
                        }
                    }
                    PassStageKind.OCCLUDERS -> {
                        requiresTracking = true
                    }
                    PassStageKind.CUSTOM_PASS -> {
                        val baseEffect = PostRenderer.normalizeEffectName(
                            pass.templateId.removePrefix("pass.").removePrefix("post.")
                        )
                        if (baseEffect !in GLOBAL_POST_EFFECTS) {
                            requiresTracking = true
                            if (baseEffect.equals("eyeColor", ignoreCase = true) ||
                                baseEffect.equals("recolor", ignoreCase = true)
                            ) {
                                hasRecolor = true
                                if (baseEffect.equals("eyeColor", ignoreCase = true)) {
                                    requiresIris = true
                                }
                            }
                        }
                    }
                    PassStageKind.CAMERA_FRAME,
                    PassStageKind.CLEAR_DEPTH,
                    PassStageKind.OPAQUE_NODES,
                    PassStageKind.TRANSPARENT_NODES,
                    PassStageKind.POST_NODES,
                    PassStageKind.CAPTURE_SCREEN_NODES,
                    PassStageKind.OVERLAY_NODES,
                    PassStageKind.FINAL_OUTPUT -> Unit
                }
            }
        }

        // 6. Analyze bound ExecutionPlan capability tokens (conservative check for unknown tokens).
        for (token in boundExecutionTokens) {
            when {
                token == "node.overlay@1" ||
                    token == "node.group@1" ||
                    token == "node.sprite@1" ||
                    token == ScreenSpaceManifestContract.CAPABILITY_SCREEN_SPACE ||
                    token == ScreenSpaceManifestContract.CAPABILITY_FACE_INDEPENDENT ||
                    token == CaptureScreenRect.CAPABILITY -> Unit
                token in KNOWN_NON_FACE_MATERIAL_CAPABILITIES -> Unit
                token.startsWith("post.") || token.startsWith("pass.") -> {
                    val stripped = token.removePrefix("post.").removePrefix("pass.")
                    val base = stripped.substringBefore('@')
                    if (base !in GLOBAL_POST_EFFECTS) {
                        requiresTracking = true
                        if (base.equals("eyeColor", ignoreCase = true) ||
                            base.equals("recolor", ignoreCase = true)
                        ) {
                            hasRecolor = true
                            if (base.equals("eyeColor", ignoreCase = true)) requiresIris = true
                        }
                    }
                }
                token == "node.eyeColor@1" || token == "tracker.iris@1" -> {
                    requiresTracking = true
                    hasRecolor = true
                    requiresIris = true
                }
                token == "pixel.recolor@1" -> {
                    requiresTracking = true
                    hasRecolor = true
                }
                else -> {
                    // node.model@1, node.faceMesh@1, node.occluder@1, material.faceTexture@1,
                    // or any unknown capability token conservatively retains tracking.
                    requiresTracking = true
                }
            }
        }

        // 7. Implicit blendshape requirements (exact legacy parity when face features are active).
        if (requiresIris || hasRecolor) {
            requestedBlendshapes.add("eyeBlinkLeft")
            requestedBlendshapes.add("eyeBlinkRight")
        }
        if (hasTeethMask) {
            requestedBlendshapes.add("jawOpen")
        }
        if (hasFaceMesh) {
            requestedBlendshapes.add("jawOpen")
            requestedBlendshapes.add("eyeBlinkLeft")
            requestedBlendshapes.add("eyeBlinkRight")
        }
        if (requiresIris || requestedBlendshapes.isNotEmpty()) {
            requiresTracking = true
        }

        val hasFaceIndependentNodes = nodeDrawableFaceIndependent.any { it } ||
            (passGraph.isCustomManifestGraph && passGraph.passes.any { pass ->
                passGraph.isPassEnabled(pass) &&
                    pass.stageKind == PassStageKind.CUSTOM_PASS &&
                    PostRenderer.normalizeEffectName(
                        pass.templateId.removePrefix("pass.").removePrefix("post.")
                    ) in GLOBAL_POST_EFFECTS &&
                    pass.parsedReads.none { it.kind == RenderTargetRef.TargetKind.MASK && analyzeMaskRef(it.raw).first }
            })

        val requiresCameraCopy = computeRequiresCameraCopy(nodes, materials, passGraph, maskDefs)

        return AnalysisResult(
            requiresPose = requiresTracking,
            requiresLandmarks = requiresTracking,
            requiredLandmarkCount = if (requiresTracking) FaceLandmarkContract.TRACKER_LANDMARK_COUNT else 0,
            requiresBlendshapes = requestedBlendshapes.isNotEmpty(),
            requiresIris = requiresIris,
            requestedBlendshapes = Collections.unmodifiableSet(requestedBlendshapes),
            nodeFollowsFaceLifecycle = nodeFaceDependent,
            hasFaceIndependentNodes = hasFaceIndependentNodes,
            requiresCameraCopy = requiresCameraCopy
        )
    }

    /**
     * SS-P4 (SS-11): returns true iff this effect genuinely samples the 2D camera copy texture:
     * 1. Any material declares `facialTransfer` or `faceTransfer@1`.
     * 2. Any `faceTexture@1` material uses a camera-sampled blend (`multiply`, `softLight`, `screen`).
     * 3. Any enabled custom `PassGraph` pass reads `$camera`.
     * 4. Any `MaskExpr` contains a `LuminanceKey` reading `$camera`.
     */
    fun computeRequiresCameraCopy(
        nodes: List<CompiledNode>,
        materials: Map<String, CompiledMaterial>,
        passGraph: PassGraph,
        maskDefs: Map<String, RegionMaskPass.MaskExpr>
    ): Boolean {
        for (mat in materials.values) {
            if (mat.facialTransfer != null || mat.template == "faceTransfer@1") return true
            if (mat.template == "faceTexture@1" &&
                mat.blend.trim().lowercase() in CAMERA_SAMPLED_FACE_TEXTURE_BLENDS
            ) {
                return true
            }
        }
        val referencedMaskIds = HashSet<String>()
        for (node in nodes) {
            val r = node.faceMeshRegion?.removePrefix(RenderTargetRef.PREFIX_MASK)?.trim()
            if (!r.isNullOrEmpty()) referencedMaskIds += r
        }
        if (passGraph.isCustomManifestGraph) {
            for (pass in passGraph.passes) {
                if (!passGraph.isPassEnabled(pass)) continue
                for (read in pass.parsedReads) {
                    if (read.kind == RenderTargetRef.TargetKind.CAMERA) return true
                    if (read.kind == RenderTargetRef.TargetKind.MASK) referencedMaskIds += read.identifier
                }
                if (pass.parsedWrites.kind == RenderTargetRef.TargetKind.MASK) {
                    referencedMaskIds += pass.parsedWrites.identifier
                }
            }
        }
        for (maskId in referencedMaskIds) {
            val expr = maskDefs[maskId] ?: maskDefs[maskId.lowercase().replace('-', '_')]
            if (maskExprReadsCamera(expr)) return true
        }
        return false
    }

    private fun maskExprReadsCamera(expr: RegionMaskPass.MaskExpr?): Boolean = when (expr) {
        null -> false
        is RegionMaskPass.MaskExpr.LuminanceKey -> expr.sourceTarget.trim() == RenderTargetRef.TARGET_CAMERA
        is RegionMaskPass.MaskExpr.Feather -> maskExprReadsCamera(expr.input)
        is RegionMaskPass.MaskExpr.Invert -> maskExprReadsCamera(expr.input)
        is RegionMaskPass.MaskExpr.Union -> maskExprReadsCamera(expr.a) || maskExprReadsCamera(expr.b)
        is RegionMaskPass.MaskExpr.Intersect -> maskExprReadsCamera(expr.a) || maskExprReadsCamera(expr.b)
        is RegionMaskPass.MaskExpr.Subtract -> maskExprReadsCamera(expr.a) || maskExprReadsCamera(expr.b)
        is RegionMaskPass.MaskExpr.LandmarkLoop,
        is RegionMaskPass.MaskExpr.IrisCircle,
        is RegionMaskPass.MaskExpr.TextureMask -> false
    }

    private val CAMERA_SAMPLED_FACE_TEXTURE_BLENDS: Set<String> = setOf(
        "multiply",
        "mul",
        "softlight",
        "soft_light",
        "soft-light",
        "screen"
    )

    private val KNOWN_NON_FACE_MATERIAL_CAPABILITIES: Set<String> = setOf(
        "material.unlit@1",
        "material.lambert@1",
        "material.pbr@1",
        "material.occluder@1"
    )
}
