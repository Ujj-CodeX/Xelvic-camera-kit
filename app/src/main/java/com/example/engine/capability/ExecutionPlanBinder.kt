package com.example.engine.capability

import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.render.PassGraph
import com.example.engine.render.PassNode
import com.example.engine.render.PostRenderer
import com.example.engine.render.RegionMaskPass
import com.example.engine.scene.CompiledAsset
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.CompiledMaterial
import com.example.engine.scene.CompiledNode
import java.util.Collections

/**
 * XACA A03 — one validated, concrete execution binding resolved from `ExecutionPlan.execution[effectId]`.
 */
data class BoundEffectImplementation(
    val effectId: String,
    val rawSpec: String,
    val capabilityTokens: List<String>,
    val reboundAssetIds: List<String> = emptyList(),
    val boundPostEffect: String? = null,
    val boundMaterialTemplate: String? = null,
    val boundPassTemplate: String? = null
)

/**
 * XACA A03 — immutable executable closure bound to a [CompiledEffect] for one [ExecutionPlan].
 *
 * Carried directly on [CompiledEffect.executionClosure] and preserved across `newRuntimeInstance()`
 * (multi-face and still-photo isolated runtimes) so preload, live rendering, video capture,
 * multi-face rendering, offscreen photo capture and EGL context recovery all execute the exact same
 * bound implementations and resource closure.
 */
data class BoundExecutionClosure(
    val planId: String,
    val contractHash: String,
    val variantId: String,
    val requiredAssetIds: List<String>,
    val effectBindings: Map<String, BoundEffectImplementation>
) {
    private val requiredAssetSet: Set<String> = requiredAssetIds.toHashSet()

    fun containsAsset(assetId: String): Boolean = assetId in requiredAssetSet
}

sealed class ExecutionPlanBindingResult {
    data class Bound(
        val effect: CompiledEffect,
        val closure: BoundExecutionClosure,
        val preloadPlan: SelectivePreloadPlan
    ) : ExecutionPlanBindingResult()

    data class Invalid(val reason: String) : ExecutionPlanBindingResult()
}

/**
 * XACA A03 — authoritative ExecutionPlan binder.
 *
 * Validates every `plan.execution[effectId]` mapping against concrete, engine-supported
 * implementations (node types, post effects, pixel/pass templates, material templates, and
 * variant-scoped `:asset=<assetId>` rebindings), rebinds the compiled effect's nodes, materials,
 * and pass graph, and trims `CompiledEffect.assets` to the exact resolved resource closure.
 *
 * Fails closed before activation on:
 * - unknown or unsupported capability/implementation tokens;
 * - incompatible node/material/pass target bindings;
 * - undeclared assets, wrong asset types, or `:asset=` targets absent from `plan.selectedAssets`;
 * - missing required effects or mismatched contract/package identity.
 *
 * Contains zero package-specific or filter-specific branching.
 */
object ExecutionPlanBinder {

    private val NODE_CAPABILITY_TO_TYPE: Map<String, String> = mapOf(
        "node.sprite@1" to "sprite",
        "node.model@1" to "model",
        "node.faceMesh@1" to "faceMesh",
        "node.occluder@1" to "occluder",
        "node.overlay@1" to "overlay",
        "node.eyeColor@1" to "eyeColor",
        "node.group@1" to "group"
    )

    private val MATERIAL_CAPABILITY_TO_TEMPLATE: Map<String, String> = mapOf(
        "material.unlit@1" to "unlit@1",
        "material.lambert@1" to "lambert@1",
        "material.pbr@1" to "pbr@1",
        "material.faceTexture@1" to "faceTexture@1",
        "material.recolor@1" to "recolor@1",
        "material.occluder@1" to "occluder@1"
    )

    private val IMAGE_ASSET_TYPES: Set<String> = setOf("image", "texture", "mask")
    private val MODEL_ASSET_TYPES: Set<String> = setOf("model", "glb")
    private val POST_ASSET_TYPES: Set<String> = setOf("lut", "image", "texture", "mask")

    private enum class TokenCategory { NODE, POST, PIXEL_OR_PASS, MATERIAL }

    private data class ParsedToken(
        val raw: String,
        val capability: String,
        val assetId: String?
    )

    /**
     * Binds [plan] onto [effect], returning an immutable plan-bound [CompiledEffect] whose nodes,
     * materials, pass graph, and asset table reflect only the selected variant's concrete execution
     * and resource closure.
     */
    fun bind(plan: ExecutionPlan, effect: CompiledEffect): ExecutionPlanBindingResult {
        // Idempotent fast path: already bound to this exact plan identity.
        val existingClosure = effect.executionClosure
        if (existingClosure != null &&
            existingClosure.planId == plan.planId &&
            existingClosure.contractHash == plan.contractHash &&
            existingClosure.variantId == plan.variantId &&
            effect.packageId == plan.packageId
        ) {
            return ExecutionPlanBindingResult.Bound(
                effect = effect,
                closure = existingClosure,
                preloadPlan = SelectivePreloadPlan(
                    packageId = effect.packageId,
                    variantId = plan.variantId,
                    planId = plan.planId,
                    assetIds = existingClosure.requiredAssetIds,
                    legacyFullLoad = false
                )
            )
        }

        if (plan.packageId != effect.packageId) {
            return ExecutionPlanBindingResult.Invalid(
                "ExecutionPlan package '${plan.packageId}' does not match compiled package '${effect.packageId}'"
            )
        }
        val contract = effect.visualContract
            ?: return ExecutionPlanBindingResult.Invalid(
                "Package '${effect.packageId}' has no xfilter/4 visual contract; use legacy preload"
            )
        contract.variants.firstOrNull { it.id == plan.variantId }
            ?: return ExecutionPlanBindingResult.Invalid(
                "ExecutionPlan variant '${plan.variantId}' is not present in the compiled visual contract"
            )
        val contractEffectIds = contract.requiredEffects.map { it.id }
        if (plan.requiredEffects.isEmpty() || plan.requiredEffects.toSet() != contractEffectIds.toSet()) {
            return ExecutionPlanBindingResult.Invalid(
                "ExecutionPlan requiredEffects do not match the compiled visual contract"
            )
        }
        val missingExecution = plan.requiredEffects.filter { plan.execution[it].isNullOrBlank() }
        if (missingExecution.isNotEmpty()) {
            return ExecutionPlanBindingResult.Invalid(
                "ExecutionPlan execution is missing required effect(s): ${missingExecution.joinToString(", ")}"
            )
        }

        val selectedAssetSet = LinkedHashSet<String>()
        for (assetId in plan.selectedAssets) {
            if (assetId.isBlank()) {
                return ExecutionPlanBindingResult.Invalid("ExecutionPlan selectedAssets contains a blank asset id")
            }
            if (assetId !in effect.assets) {
                return ExecutionPlanBindingResult.Invalid(
                    "ExecutionPlan requires undeclared asset(s): $assetId"
                )
            }
            selectedAssetSet += assetId
        }

        // Mutable working copies built once at bind time, then frozen into an immutable CompiledEffect.
        val boundNodes = ArrayList(effect.nodes)
        val nodeIndexById = HashMap<String, Int>(boundNodes.size * 2)
        for (i in boundNodes.indices) nodeIndexById[boundNodes[i].id] = i

        val boundMaterials = LinkedHashMap(effect.materials)
        val boundPasses = ArrayList(effect.passGraph.passes)
        val passIndexById = HashMap<String, Int>(boundPasses.size * 2)
        for (i in boundPasses.indices) passIndexById[boundPasses[i].id] = i
        var passGraphModified = false

        val effectBindings = LinkedHashMap<String, BoundEffectImplementation>()
        val replacedBaselineAssets = HashMap<String, MutableSet<String>>() // effectId -> replaced old assetIds

        val requiredEffectIds = plan.requiredEffects.toSet()
        val activeEffects = contract.requiredEffects.filter { it.id in requiredEffectIds }

        for (required in activeEffects) {
            // Validate all declared references on the required effect before binding.
            for (materialId in required.materials) {
                if (materialId !in boundMaterials) {
                    return ExecutionPlanBindingResult.Invalid(
                        "Required effect '${required.id}' references unknown material '$materialId'"
                    )
                }
            }
            for (passId in required.passes) {
                if (passId !in passIndexById) {
                    return ExecutionPlanBindingResult.Invalid(
                        "Required effect '${required.id}' references unknown pass '$passId'"
                    )
                }
            }
            for (nodeId in required.nodes) {
                val nodeIdx = nodeIndexById[nodeId]
                    ?: return ExecutionPlanBindingResult.Invalid(
                        "Required effect '${required.id}' references unknown node '$nodeId'"
                    )
                val matId = boundNodes[nodeIdx].materialId
                if (!matId.isNullOrBlank() && matId !in boundMaterials) {
                    return ExecutionPlanBindingResult.Invalid(
                        "Node '$nodeId' references unknown material '$matId'"
                    )
                }
            }
            for (assetId in required.assets) {
                if (assetId !in effect.assets) {
                    return ExecutionPlanBindingResult.Invalid(
                        "ExecutionPlan requires undeclared asset(s): $assetId"
                    )
                }
            }

            val rawSpec = plan.execution[required.id]?.trim().orEmpty()
            val parsedTokens = parseExecutionSpec(rawSpec, required.id)
                ?: return ExecutionPlanBindingResult.Invalid(
                    "Invalid execution mapping '$rawSpec' for required effect '${required.id}'"
                )

            val seenCategories = HashSet<TokenCategory>()
            val capabilityTokens = ArrayList<String>(parsedTokens.size)
            val reboundAssets = ArrayList<String>()
            var boundPostEffect: String? = null
            var boundMaterialTemplate: String? = null
            var boundPassTemplate: String? = null
            val replacedForEffect = replacedBaselineAssets.getOrPut(required.id) { HashSet() }

            for (token in parsedTokens) {
                if (!CapabilityRegistry.isFeatureSupported(token.capability)) {
                    return ExecutionPlanBindingResult.Invalid(
                        "Unsupported execution mapping '${token.capability}' for required effect '${required.id}'"
                    )
                }

                // If an explicit variant asset is requested, validate it is declared AND selected by the variant.
                val explicitAsset: CompiledAsset? = if (token.assetId != null) {
                    val declaredAsset = effect.assets[token.assetId]
                        ?: return ExecutionPlanBindingResult.Invalid(
                            "Execution mapping '${token.raw}' for '${required.id}' references undeclared asset '${token.assetId}'"
                        )
                    if (token.assetId !in selectedAssetSet) {
                        return ExecutionPlanBindingResult.Invalid(
                            "Execution mapping '${token.raw}' for '${required.id}' references asset '${token.assetId}' " +
                                "not declared in variant '${plan.variantId}' assets"
                        )
                    }
                    declaredAsset
                } else {
                    null
                }

                when {
                    token.capability == com.example.engine.scene.ScreenSpaceManifestContract.CAPABILITY_SCREEN_SPACE ||
                        token.capability == com.example.engine.scene.CaptureScreenRect.CAPABILITY -> {
                        if (!seenCategories.add(TokenCategory.NODE)) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Duplicate node execution binding in '$rawSpec' for required effect '${required.id}'"
                            )
                        }
                        if (required.nodes.isEmpty()) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Screen-space execution mapping '${token.capability}' for '${required.id}' requires at least one sprite node"
                            )
                        }
                        for (nodeId in required.nodes) {
                            val idx = nodeIndexById.getValue(nodeId)
                            val node = boundNodes[idx]
                            if (node.type != "sprite") {
                                return ExecutionPlanBindingResult.Invalid(
                                    "Execution mapping '${token.capability}' requires sprite node, got '$nodeId' of type '${node.type}'"
                                )
                            }
                            if (node.effectiveScreenComposition(boundMaterials) == null) {
                                return ExecutionPlanBindingResult.Invalid(
                                    "Execution mapping '${token.capability}' cannot bind to face-space sprite '$nodeId' without screenComposition"
                                )
                            }
                            if (explicitAsset != null) {
                                val updatedNode = rebindNodeAsset(
                                    node = node,
                                    asset = explicitAsset,
                                    effectId = required.id,
                                    boundMaterials = boundMaterials,
                                    replacedAssets = replacedForEffect
                                ) ?: return ExecutionPlanBindingResult.Invalid(
                                    "Asset '${explicitAsset.id}' (type '${explicitAsset.type}') cannot bind to " +
                                        "screen-space sprite '$nodeId' via '${token.raw}'"
                                )
                                boundNodes[idx] = updatedNode
                                reboundAssets += explicitAsset.id
                            }
                        }
                    }

                    token.capability in NODE_CAPABILITY_TO_TYPE -> {
                        if (!seenCategories.add(TokenCategory.NODE)) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Duplicate node execution binding in '$rawSpec' for required effect '${required.id}'"
                            )
                        }
                        val expectedNodeType = NODE_CAPABILITY_TO_TYPE.getValue(token.capability)
                        if (required.nodes.isEmpty()) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Node execution mapping '${token.capability}' for '${required.id}' requires at least one node"
                            )
                        }
                        for (nodeId in required.nodes) {
                            val idx = nodeIndexById.getValue(nodeId)
                            val node = boundNodes[idx]
                            if (node.type != expectedNodeType) {
                                return ExecutionPlanBindingResult.Invalid(
                                    "Execution mapping '${token.capability}' does not match node '$nodeId' of type '${node.type}'"
                                )
                            }
                            if (explicitAsset != null) {
                                val updatedNode = rebindNodeAsset(
                                    node = node,
                                    asset = explicitAsset,
                                    effectId = required.id,
                                    boundMaterials = boundMaterials,
                                    replacedAssets = replacedForEffect
                                ) ?: return ExecutionPlanBindingResult.Invalid(
                                    "Asset '${explicitAsset.id}' (type '${explicitAsset.type}') cannot bind to " +
                                        "node '$nodeId' (type '${node.type}') via '${token.raw}'"
                                )
                                boundNodes[idx] = updatedNode
                                reboundAssets += explicitAsset.id
                            }
                        }
                    }

                    token.capability in MATERIAL_CAPABILITY_TO_TEMPLATE -> {
                        if (!seenCategories.add(TokenCategory.MATERIAL)) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Duplicate material execution binding in '$rawSpec' for required effect '${required.id}'"
                            )
                        }
                        val templateName = MATERIAL_CAPABILITY_TO_TEMPLATE.getValue(token.capability)
                        val targetMaterialIds = LinkedHashSet<String>()
                        targetMaterialIds.addAll(required.materials)
                        for (nodeId in required.nodes) {
                            boundNodes[nodeIndexById.getValue(nodeId)].materialId?.let { targetMaterialIds += it }
                        }
                        if (targetMaterialIds.isEmpty()) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Material execution mapping '${token.capability}' for '${required.id}' requires at least one material"
                            )
                        }
                        if (explicitAsset != null && explicitAsset.type !in IMAGE_ASSET_TYPES) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Material execution mapping '${token.raw}' requires an image/texture/mask asset, " +
                                    "got '${explicitAsset.type}'"
                            )
                        }
                        for (materialId in targetMaterialIds) {
                            val mat = boundMaterials.getValue(materialId)
                            val updatedMat = rebindMaterial(
                                material = mat,
                                newTemplate = templateName,
                                explicitMapAsset = explicitAsset,
                                replacedAssets = replacedForEffect
                            )
                            boundMaterials[materialId] = updatedMat
                        }
                        if (explicitAsset != null) reboundAssets += explicitAsset.id
                        boundMaterialTemplate = templateName
                    }

                    token.capability.startsWith("post.") -> {
                        if (!seenCategories.add(TokenCategory.POST)) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Duplicate post execution binding in '$rawSpec' for required effect '${required.id}'"
                            )
                        }
                        val baseEffect = extractCapabilityBase(token.capability, "post.")
                        if (baseEffect == null || baseEffect !in PostRenderer.SUPPORTED_EFFECTS) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Unsupported post execution mapping '${token.capability}' for required effect '${required.id}'"
                            )
                        }
                        if (required.nodes.isEmpty() && required.passes.isEmpty()) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Post execution mapping '${token.capability}' for '${required.id}' requires a post node or pass"
                            )
                        }
                        if (explicitAsset != null && explicitAsset.type !in POST_ASSET_TYPES) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Post execution mapping '${token.raw}' requires a lut/image/texture/mask asset, " +
                                    "got '${explicitAsset.type}'"
                            )
                        }
                        for (nodeId in required.nodes) {
                            val idx = nodeIndexById.getValue(nodeId)
                            val node = boundNodes[idx]
                            if (node.type != "post") {
                                return ExecutionPlanBindingResult.Invalid(
                                    "Post execution mapping '${token.capability}' cannot bind to node '$nodeId' of type '${node.type}'"
                                )
                            }
                            if (explicitAsset != null && node.postAssetId != null && node.postAssetId != explicitAsset.id) {
                                replacedForEffect += node.postAssetId
                            }
                            boundNodes[idx] = node.copy(
                                postEffect = baseEffect,
                                postAssetId = explicitAsset?.id ?: node.postAssetId
                            )
                        }
                        for (passId in required.passes) {
                            val idx = passIndexById.getValue(passId)
                            val pass = boundPasses[idx]
                            if (explicitAsset != null && pass.assetId != null && pass.assetId != explicitAsset.id) {
                                replacedForEffect += pass.assetId
                            }
                            boundPasses[idx] = pass.copy(
                                templateId = "$baseEffect@1",
                                assetId = explicitAsset?.id ?: pass.assetId
                            )
                            passGraphModified = true
                            boundPassTemplate = "$baseEffect@1"
                        }
                        if (explicitAsset != null) reboundAssets += explicitAsset.id
                        boundPostEffect = baseEffect
                    }

                    token.capability == "pixel.recolor@1" || token.capability == "pass.recolor@1" -> {
                        if (!seenCategories.add(TokenCategory.PIXEL_OR_PASS)) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Duplicate pixel/pass execution binding in '$rawSpec' for required effect '${required.id}'"
                            )
                        }
                        if (explicitAsset != null) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Recolor execution mapping '${token.capability}' does not support ':asset=' binding"
                            )
                        }
                        if (required.nodes.isEmpty() && required.passes.isEmpty()) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Recolor execution mapping '${token.capability}' for '${required.id}' requires a recolor node or pass"
                            )
                        }
                        for (nodeId in required.nodes) {
                            val node = boundNodes[nodeIndexById.getValue(nodeId)]
                            if (node.type != "recolor") {
                                return ExecutionPlanBindingResult.Invalid(
                                    "Execution mapping '${token.capability}' cannot bind to node '$nodeId' of type '${node.type}'"
                                )
                            }
                        }
                        for (passId in required.passes) {
                            val idx = passIndexById.getValue(passId)
                            val pass = boundPasses[idx]
                            boundPasses[idx] = pass.copy(templateId = "recolor@1")
                            passGraphModified = true
                            boundPassTemplate = "recolor@1"
                        }
                    }

                    token.capability.startsWith("pass.") -> {
                        if (!seenCategories.add(TokenCategory.PIXEL_OR_PASS)) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Duplicate pass execution binding in '$rawSpec' for required effect '${required.id}'"
                            )
                        }
                        val baseEffect = extractCapabilityBase(token.capability, "pass.")
                        if (baseEffect == null || baseEffect !in PostRenderer.SUPPORTED_EFFECTS) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Unsupported pass execution mapping '${token.capability}' for required effect '${required.id}'"
                            )
                        }
                        if (required.passes.isEmpty() && required.nodes.isEmpty()) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Pass execution mapping '${token.capability}' for '${required.id}' requires a pass or post node"
                            )
                        }
                        if (explicitAsset != null && explicitAsset.type !in POST_ASSET_TYPES) {
                            return ExecutionPlanBindingResult.Invalid(
                                "Pass execution mapping '${token.raw}' requires a lut/image/texture/mask asset, " +
                                    "got '${explicitAsset.type}'"
                            )
                        }
                        for (passId in required.passes) {
                            val idx = passIndexById.getValue(passId)
                            val pass = boundPasses[idx]
                            if (explicitAsset != null && pass.assetId != null && pass.assetId != explicitAsset.id) {
                                replacedForEffect += pass.assetId
                            }
                            boundPasses[idx] = pass.copy(
                                templateId = "$baseEffect@1",
                                assetId = explicitAsset?.id ?: pass.assetId
                            )
                            passGraphModified = true
                            boundPassTemplate = "$baseEffect@1"
                        }
                        for (nodeId in required.nodes) {
                            val idx = nodeIndexById.getValue(nodeId)
                            val node = boundNodes[idx]
                            if (node.type != "post") {
                                return ExecutionPlanBindingResult.Invalid(
                                    "Pass execution mapping '${token.capability}' cannot bind to node '$nodeId' of type '${node.type}'"
                                )
                            }
                            if (explicitAsset != null && node.postAssetId != null && node.postAssetId != explicitAsset.id) {
                                replacedForEffect += node.postAssetId
                            }
                            boundNodes[idx] = node.copy(
                                postEffect = baseEffect,
                                postAssetId = explicitAsset?.id ?: node.postAssetId
                            )
                            boundPostEffect = baseEffect
                        }
                        if (explicitAsset != null) reboundAssets += explicitAsset.id
                    }

                    else -> return ExecutionPlanBindingResult.Invalid(
                        "Unsupported execution mapping '${token.capability}' for required effect '${required.id}'"
                    )
                }
                capabilityTokens += token.capability
            }

            effectBindings[required.id] = BoundEffectImplementation(
                effectId = required.id,
                rawSpec = rawSpec,
                capabilityTokens = Collections.unmodifiableList(capabilityTokens),
                reboundAssetIds = Collections.unmodifiableList(reboundAssets.distinct()),
                boundPostEffect = boundPostEffect,
                boundMaterialTemplate = boundMaterialTemplate,
                boundPassTemplate = boundPassTemplate
            )
        }

        // Compute the authoritative resource closure from the BOUND nodes, materials, passes,
        // selected variant assets, referenced masks, and render resources.
        val requiredAssetIds = LinkedHashSet<String>()
        fun addAsset(assetId: String?) {
            if (!assetId.isNullOrBlank()) requiredAssetIds += assetId
        }
        requiredAssetIds.addAll(selectedAssetSet)

        fun addMaterialAssets(material: CompiledMaterial) {
            addAsset(material.mapAssetId)
            addAsset(material.maskAssetId)
            addAsset(material.normalMapAssetId)
            addAsset(material.metallicRoughnessMapAssetId)
            addAsset(material.occlusionMapAssetId)
            addAsset(material.emissiveMapAssetId)
        }

        fun addMaskExpression(expression: RegionMaskPass.MaskExpr?) {
            when (expression) {
                null -> Unit
                is RegionMaskPass.MaskExpr.TextureMask -> addAsset(expression.assetId)
                is RegionMaskPass.MaskExpr.Union -> {
                    addMaskExpression(expression.a)
                    addMaskExpression(expression.b)
                }
                is RegionMaskPass.MaskExpr.Intersect -> {
                    addMaskExpression(expression.a)
                    addMaskExpression(expression.b)
                }
                is RegionMaskPass.MaskExpr.Subtract -> {
                    addMaskExpression(expression.a)
                    addMaskExpression(expression.b)
                }
                is RegionMaskPass.MaskExpr.Feather -> addMaskExpression(expression.input)
                is RegionMaskPass.MaskExpr.Invert -> addMaskExpression(expression.input)
                is RegionMaskPass.MaskExpr.LandmarkLoop,
                is RegionMaskPass.MaskExpr.IrisCircle,
                is RegionMaskPass.MaskExpr.LuminanceKey -> Unit
            }
        }

        fun addMaskReference(raw: String?) {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return
            val key = trimmed.removePrefix("\$mask:").trim().lowercase().replace('-', '_')
            if (key.isNotEmpty()) addMaskExpression(effect.maskDefs[key])
        }

        for (required in activeEffects) {
            val replaced = replacedBaselineAssets[required.id].orEmpty()
            for (assetId in required.assets) {
                if (assetId !in replaced) addAsset(assetId)
            }
            for (materialId in required.materials) {
                addMaterialAssets(boundMaterials.getValue(materialId))
            }
            for (passId in required.passes) {
                val pass = boundPasses[passIndexById.getValue(passId)]
                addAsset(pass.assetId)
                for (read in pass.reads) {
                    if (read.trim().startsWith("\$mask:")) addMaskReference(read)
                }
                if (pass.writes.trim().startsWith("\$mask:")) addMaskReference(pass.writes)
            }
            for (nodeId in required.nodes) {
                val node = boundNodes[nodeIndexById.getValue(nodeId)]
                when (node.type) {
                    "model" -> addAsset(node.modelAssetId)
                    "sprite", "overlay" -> addAsset(node.spriteAssetId)
                    "faceMesh" -> addAsset(node.faceMeshExternalAssetId)
                    "occluder" -> if (node.occluderShape == CompiledNode.OCCLUDER_CUSTOM_MESH) addAsset(node.modelAssetId)
                    "post" -> addAsset(node.postAssetId)
                }
                node.materialId?.takeIf { it.isNotBlank() }?.let { matId ->
                    addMaterialAssets(boundMaterials.getValue(matId))
                }
                addMaskReference(node.faceMeshRegion)
            }
        }

        for (target in effect.renderResources.renderTargets.values) {
            addAsset(target.clearColorTextureAssetId)
            addAsset(target.maskTextureAssetId)
        }
        for (camera in effect.renderResources.cameras) {
            addAsset(camera.clearColorTextureAssetId)
            addAsset(camera.maskTextureAssetId)
        }

        val unknown = requiredAssetIds.filter { it !in effect.assets }
        if (unknown.isNotEmpty()) {
            return ExecutionPlanBindingResult.Invalid(
                "ExecutionPlan requires undeclared asset(s): ${unknown.joinToString(", ")}"
            )
        }

        val sortedAssetIds = Collections.unmodifiableList(requiredAssetIds.sorted())
        val boundAssetMap = LinkedHashMap<String, CompiledAsset>(sortedAssetIds.size * 2)
        for (assetId in sortedAssetIds) {
            boundAssetMap[assetId] = effect.assets.getValue(assetId)
        }

        val closure = BoundExecutionClosure(
            planId = plan.planId,
            contractHash = plan.contractHash,
            variantId = plan.variantId,
            requiredAssetIds = sortedAssetIds,
            effectBindings = Collections.unmodifiableMap(effectBindings)
        )
        val boundPassGraph = if (passGraphModified) {
            PassGraph(
                passes = Collections.unmodifiableList(boundPasses),
                isCustomManifestGraph = effect.passGraph.isCustomManifestGraph
            )
        } else {
            effect.passGraph
        }
        // SS-P1 (SS-05): derive authoritative tracking requirements & face-lifecycle scoping from
        // the actual bound ExecutionPlan closure (post-rebind nodes, materials, passes, and tokens).
        val boundCapabilityTokens = effectBindings.values.flatMap { it.capabilityTokens }
        val boundTracking = com.example.engine.scene.FaceTrackingDependencyAnalyzer.analyze(
            nodes = boundNodes,
            materials = boundMaterials,
            passGraph = boundPassGraph,
            maskDefs = effect.maskDefs,
            signalBus = effect.signalBus,
            behaviorRunner = effect.behaviorRunner,
            propertySlots = effect.propertySlots,
            explicitIrisFeature = false,
            boundExecutionTokens = boundCapabilityTokens
        )
        val boundEffect = effect.copy(
            nodes = Collections.unmodifiableList(boundNodes),
            materials = Collections.unmodifiableMap(boundMaterials),
            assets = Collections.unmodifiableMap(boundAssetMap),
            passGraph = boundPassGraph,
            requiredLandmarkCount = boundTracking.requiredLandmarkCount,
            requiresPose = boundTracking.requiresPose,
            requiresBlendshapes = boundTracking.requiresBlendshapes,
            requiresIris = boundTracking.requiresIris,
            requestedBlendshapes = boundTracking.requestedBlendshapes,
            executionClosure = closure,
            nodeFollowsFaceLifecycle = boundTracking.nodeFollowsFaceLifecycle,
            hasFaceIndependentNodes = boundTracking.hasFaceIndependentNodes,
            requiresCameraCopy = boundTracking.requiresCameraCopy
        )
        val preloadPlan = SelectivePreloadPlan(
            packageId = effect.packageId,
            variantId = plan.variantId,
            planId = plan.planId,
            assetIds = sortedAssetIds,
            legacyFullLoad = false
        )
        return ExecutionPlanBindingResult.Bound(
            effect = boundEffect,
            closure = closure,
            preloadPlan = preloadPlan
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Parsing & rebinding helpers
    // ---------------------------------------------------------------------------------------------

    private fun parseExecutionSpec(rawSpec: String, effectId: String): List<ParsedToken>? {
        if (rawSpec.isBlank()) return null
        val parts = rawSpec.split('+').map { it.trim() }
        if (parts.isEmpty() || parts.any { it.isEmpty() }) return null
        val result = ArrayList<ParsedToken>(parts.size)
        for (part in parts) {
            val colonIdx = part.indexOf(':')
            if (colonIdx < 0) {
                result += ParsedToken(raw = part, capability = part, assetId = null)
            } else {
                val cap = part.substring(0, colonIdx).trim()
                val qualifier = part.substring(colonIdx + 1).trim()
                if (cap.isEmpty() || !qualifier.startsWith("asset=")) return null
                val assetId = qualifier.removePrefix("asset=").trim()
                if (assetId.isEmpty() || assetId.contains(':')) return null
                result += ParsedToken(raw = part, capability = cap, assetId = assetId)
            }
        }
        return result
    }

    private fun extractCapabilityBase(capability: String, prefix: String): String? {
        if (!capability.startsWith(prefix)) return null
        val atIdx = capability.lastIndexOf('@')
        if (atIdx <= prefix.length) return null
        return capability.substring(prefix.length, atIdx).takeIf { it.isNotBlank() }
    }

    private fun rebindNodeAsset(
        node: CompiledNode,
        asset: CompiledAsset,
        effectId: String,
        boundMaterials: MutableMap<String, CompiledMaterial>,
        replacedAssets: MutableSet<String>
    ): CompiledNode? = when (node.type) {
        "model" -> {
            if (asset.type !in MODEL_ASSET_TYPES) null
            else {
                if (node.modelAssetId != null && node.modelAssetId != asset.id) {
                    replacedAssets += node.modelAssetId
                }
                node.copy(modelAssetId = asset.id, spriteAssetId = null)
            }
        }
        "sprite", "overlay" -> {
            if (asset.type !in IMAGE_ASSET_TYPES) null
            else {
                val oldSpriteAsset = node.spriteAssetId
                if (oldSpriteAsset != null && oldSpriteAsset != asset.id) {
                    replacedAssets += oldSpriteAsset
                }
                val matId = node.materialId
                if (!matId.isNullOrBlank()) {
                    val mat = boundMaterials[matId]
                    if (mat != null && (mat.mapAssetId == oldSpriteAsset || oldSpriteAsset == null)) {
                        if (mat.mapAssetId != null && mat.mapAssetId != asset.id) {
                            replacedAssets += mat.mapAssetId
                        }
                        boundMaterials[matId] = mat.copy(mapAssetId = asset.id)
                    }
                }
                node.copy(spriteAssetId = asset.id, modelAssetId = null)
            }
        }
        "faceMesh" -> when (asset.type) {
            in MODEL_ASSET_TYPES -> {
                if (node.faceMeshExternalAssetId != null && node.faceMeshExternalAssetId != asset.id) {
                    replacedAssets += node.faceMeshExternalAssetId
                }
                node.copy(faceMeshExternalAssetId = asset.id)
            }
            in IMAGE_ASSET_TYPES -> {
                val matId = node.materialId ?: return null
                val mat = boundMaterials[matId] ?: return null
                if (mat.mapAssetId != null && mat.mapAssetId != asset.id) {
                    replacedAssets += mat.mapAssetId
                }
                boundMaterials[matId] = mat.copy(mapAssetId = asset.id)
                node
            }
            else -> null
        }
        "occluder" -> {
            if (node.occluderShape == CompiledNode.OCCLUDER_CUSTOM_MESH && asset.type in MODEL_ASSET_TYPES) {
                if (node.modelAssetId != null && node.modelAssetId != asset.id) {
                    replacedAssets += node.modelAssetId
                }
                node.copy(modelAssetId = asset.id, spriteAssetId = null)
            } else {
                null
            }
        }
        else -> null
    }

    private fun rebindMaterial(
        material: CompiledMaterial,
        newTemplate: String,
        explicitMapAsset: CompiledAsset?,
        replacedAssets: MutableSet<String>
    ): CompiledMaterial {
        val nextMap = if (explicitMapAsset != null) {
            if (material.mapAssetId != null && material.mapAssetId != explicitMapAsset.id) {
                replacedAssets += material.mapAssetId
            }
            explicitMapAsset.id
        } else {
            material.mapAssetId
        }
        return when (newTemplate) {
            "unlit@1" -> {
                material.normalMapAssetId?.let { replacedAssets += it }
                material.metallicRoughnessMapAssetId?.let { replacedAssets += it }
                material.occlusionMapAssetId?.let { replacedAssets += it }
                material.emissiveMapAssetId?.let { replacedAssets += it }
                material.copy(
                    template = newTemplate,
                    mapAssetId = nextMap,
                    normalMapAssetId = null,
                    metallicRoughnessMapAssetId = null,
                    occlusionMapAssetId = null,
                    emissiveMapAssetId = null
                )
            }
            "lambert@1" -> {
                material.metallicRoughnessMapAssetId?.let { replacedAssets += it }
                material.occlusionMapAssetId?.let { replacedAssets += it }
                material.copy(
                    template = newTemplate,
                    mapAssetId = nextMap,
                    metallicRoughnessMapAssetId = null,
                    occlusionMapAssetId = null
                )
            }
            "occluder@1" -> {
                material.mapAssetId?.let { replacedAssets += it }
                material.maskAssetId?.let { replacedAssets += it }
                material.normalMapAssetId?.let { replacedAssets += it }
                material.metallicRoughnessMapAssetId?.let { replacedAssets += it }
                material.occlusionMapAssetId?.let { replacedAssets += it }
                material.emissiveMapAssetId?.let { replacedAssets += it }
                material.copy(
                    template = newTemplate,
                    mapAssetId = null,
                    maskAssetId = null,
                    normalMapAssetId = null,
                    metallicRoughnessMapAssetId = null,
                    occlusionMapAssetId = null,
                    emissiveMapAssetId = null
                )
            }
            else -> material.copy(
                template = newTemplate,
                mapAssetId = nextMap
            )
        }
    }
}
