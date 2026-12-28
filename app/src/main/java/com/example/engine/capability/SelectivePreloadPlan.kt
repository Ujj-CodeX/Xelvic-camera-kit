package com.example.engine.capability

import com.example.engine.render.RegionMaskPass
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.CompiledMaterial

/**
 * XACA X4.2 — deterministic, ExecutionPlan-driven selective asset selection.
 *
 * This is pure selection logic: it computes which compiled asset ids a preload should decode/upload
 * for one selected plan. It does not load bytes, build GPU resources, activate a plan, or touch
 * runtime rendering. Legacy packages use [legacyFullLoad] and keep loading every declared asset.
 */
data class SelectivePreloadPlan(
    val packageId: String,
    val variantId: String?,
    val planId: String?,
    val assetIds: List<String>,
    val legacyFullLoad: Boolean
)

sealed class SelectivePreloadResult {
    data class Ready(val plan: SelectivePreloadPlan) : SelectivePreloadResult()
    data class Invalid(val reason: String) : SelectivePreloadResult()
}

object SelectivePreloadPlanner {

    /** Legacy xfilter/3 behaviour: every declared asset is staged, in compiled asset-map order. */
    fun legacyFullLoad(effect: CompiledEffect): SelectivePreloadPlan = SelectivePreloadPlan(
        packageId = effect.packageId,
        variantId = null,
        planId = null,
        assetIds = effect.assets.keys.sorted(),
        legacyFullLoad = true
    )

    /**
     * Resolves the asset closure required by [plan] against the compiled xfilter/4 [effect]:
     *
     * - the selected variant's declared assets (`plan.selectedAssets`);
     * - every required effect's referenced assets, nodes, passes and materials;
     * - shared/transitive dependencies: all texture axes of a material used by an active node,
     *   pass assets, texture-mask expressions referenced by active nodes/passes, and the
     *   renderGraph clear-colour/mask textures used by the authored camera/target graph.
     *
     * Assets belonging only to unselected variants or unused declarations are excluded. Unknown
     * references fail closed instead of silently dropping authored appearance.
     */
    fun forExecutionPlan(plan: ExecutionPlan, effect: CompiledEffect): SelectivePreloadResult {
        if (plan.packageId != effect.packageId) {
            return SelectivePreloadResult.Invalid(
                "ExecutionPlan package '${plan.packageId}' does not match compiled package '${effect.packageId}'"
            )
        }
        val contract = effect.visualContract
            ?: return SelectivePreloadResult.Invalid(
                "Package '${effect.packageId}' has no xfilter/4 visual contract; use legacy preload"
            )
        contract.variants.firstOrNull { it.id == plan.variantId }
            ?: return SelectivePreloadResult.Invalid(
                "ExecutionPlan variant '${plan.variantId}' is not present in the compiled visual contract"
            )
        val contractEffectIds = contract.requiredEffects.map { it.id }
        if (plan.requiredEffects.isEmpty() || plan.requiredEffects.toSet() != contractEffectIds.toSet()) {
            return SelectivePreloadResult.Invalid(
                "ExecutionPlan requiredEffects do not match the compiled visual contract"
            )
        }
        val missingExecution = plan.requiredEffects.filter { plan.execution[it].isNullOrBlank() }
        if (missingExecution.isNotEmpty()) {
            return SelectivePreloadResult.Invalid(
                "ExecutionPlan execution is missing required effect(s): ${missingExecution.joinToString(", ")}"
            )
        }

        val requiredAssetIds = LinkedHashSet<String>()
        fun addAsset(assetId: String?) {
            if (!assetId.isNullOrBlank()) requiredAssetIds += assetId
        }
        for (assetId in plan.selectedAssets) {
            if (assetId.isBlank()) {
                return SelectivePreloadResult.Invalid("ExecutionPlan selectedAssets contains a blank asset id")
            }
            requiredAssetIds += assetId
        }

        fun addMaterial(material: CompiledMaterial) {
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

        val requiredEffectIds = plan.requiredEffects.toSet()
        val activeEffects = contract.requiredEffects.filter { it.id in requiredEffectIds }
        val nodesById = effect.nodes.associateBy { it.id }
        val passesById = effect.passGraph.passes.associateBy { it.id }

        for (required in activeEffects) {
            required.assets.forEach { addAsset(it) }
            for (materialId in required.materials) {
                val material = effect.materials[materialId]
                    ?: return SelectivePreloadResult.Invalid(
                        "Required effect '${required.id}' references unknown material '$materialId'"
                    )
                addMaterial(material)
            }
            for (passId in required.passes) {
                val pass = passesById[passId]
                    ?: return SelectivePreloadResult.Invalid(
                        "Required effect '${required.id}' references unknown pass '$passId'"
                    )
                addAsset(pass.assetId)
                for (read in pass.reads) {
                    if (read.trim().startsWith("\$mask:")) addMaskReference(read)
                }
                if (pass.writes.trim().startsWith("\$mask:")) addMaskReference(pass.writes)
            }
            for (nodeId in required.nodes) {
                val node = nodesById[nodeId]
                    ?: return SelectivePreloadResult.Invalid(
                        "Required effect '${required.id}' references unknown node '$nodeId'"
                    )
                addAsset(node.spriteAssetId)
                addAsset(node.modelAssetId)
                addAsset(node.postAssetId)
                addAsset(node.faceMeshExternalAssetId)
                val materialId = node.materialId
                if (!materialId.isNullOrBlank()) {
                    val material = effect.materials[materialId]
                        ?: return SelectivePreloadResult.Invalid(
                            "Node '$nodeId' references unknown material '$materialId'"
                        )
                    addMaterial(material)
                }
                addMaskReference(node.faceMeshRegion)
            }
        }

        // Authored render-resource graph textures (cameras/targets are not variant-scoped).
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
            return SelectivePreloadResult.Invalid(
                "ExecutionPlan requires undeclared asset(s): ${unknown.joinToString(", ")}"
            )
        }

        return SelectivePreloadResult.Ready(
            SelectivePreloadPlan(
                packageId = effect.packageId,
                variantId = plan.variantId,
                planId = plan.planId,
                assetIds = requiredAssetIds.sorted(),
                legacyFullLoad = false
            )
        )
    }
}
