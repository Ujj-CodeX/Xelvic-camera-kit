package com.example.engine.governor

import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.TierOverride

/**
 * TierPolicy: Evaluates package-defined quality tiers (A, B, C), show/hide node sets,
 * disabled behaviors, disabled passes, pass scale overrides, parameter overrides,
 * textureMaxSize, optional minTier constraints, and single-tier packages
 * (README Section 5.13, 13 & 21 Step 6; Flow 2 — Chunk G0).
 */
object TierPolicy {

    data class EffectiveTierConfig(
        val tierId: String,
        val showNodes: Set<Int>,
        val hideNodes: Set<Int>,
        val disabledBehaviors: Set<String>,
        val textureMaxSize: Int,
        val disabledPasses: Set<String> = emptySet(),
        val passScaleOverrides: Map<String, Float> = emptyMap(),
        val paramOverrides: Map<String, Float> = emptyMap(),
        val disableMsaa: Boolean = false,
        /** R5: disables TAA before MSAA/visual demotion. */
        val disableTaa: Boolean = false,
        /**
         * Category 9 S3-1: disables the opt-in four-layer OIT peel, falling back to the sorted
         * transparent pass. Set only by the governor overlay ([PerformanceGovernor.governorDisableOit]);
         * unlike MSAA/TAA there is no package-level `tiers[].disableOit` field, because OIT is
         * declared on the camera (`cameras[].oitLayers`) rather than the tier.
         */
        val disableOit: Boolean = false,
        /**
         * WS-4: post-node scales injected by the capability-scoped device overlay for effects that
         * are device-gated (currently `blur`). Never populated from a manifest tier, so a package
         * can never enable a device-gated scale on a capable device. Consumed by
         * [resolveDeviceGatedPostScale]; part of the immutable QualityPlan config (D4).
         */
        val deviceGatedPassScales: Map<String, Float> = emptyMap()
    ) {
        /** Visibility under this resolved snapshot (overrides legacy TierOverride lookup). */
        fun isNodeVisible(index: Int, baseVisible: Boolean): Boolean = when {
            hideNodes.contains(index) -> false
            showNodes.contains(index) -> true
            else -> baseVisible
        }

        fun isBehaviorEnabled(behaviorId: String): Boolean =
            behaviorId !in disabledBehaviors

        fun postParamOverride(nodeId: String, key: String): Float? =
            paramOverrides["post:$nodeId.$key"]
                ?: paramOverrides["pass:$nodeId.$key"]
                ?: paramOverrides["$nodeId.$key"]

        fun materialOpacityOverride(materialId: String): Float? =
            paramOverrides["mat:$materialId.opacity"] ?: paramOverrides["$materialId.opacity"]
    }

    /**
     * XACA X5.3: immutable visual snapshot for an activation-pinned ExecutionPlan. Authored
     * appearance is preserved: no legacy tier overrides, no runtime parameter/visibility changes,
     * no AA/OIT/post-scale demotion. Safety suppression is handled separately by the safety path.
     */
    fun xacaPinnedConfig(): EffectiveTierConfig = EffectiveTierConfig(
        tierId = "A",
        showNodes = emptySet(),
        hideNodes = emptySet(),
        disabledBehaviors = emptySet(),
        textureMaxSize = PerformanceGovernor.TEXTURE_MAX_HIGH,
        disabledPasses = emptySet(),
        passScaleOverrides = emptyMap(),
        paramOverrides = emptyMap(),
        disableMsaa = false,
        disableTaa = false,
        disableOit = false,
        deviceGatedPassScales = emptyMap()
    )

    /**
     * Legacy adapter boundary: the only place that reads/writes `CompiledEffect.activeTier` and
     * `tierOverrides` directly. XACA/plan-backed execution uses the pinned EffectiveTierConfig.
     */
    fun legacyVisualOverride(effect: CompiledEffect): TierOverride? =
        effect.tierOverrides[effect.activeTier]

    fun legacyTierId(effect: CompiledEffect): String = effect.activeTier

    fun setLegacyActiveTier(effect: CompiledEffect, tierId: String): Boolean {
        val changed = effect.activeTier != tierId
        effect.activeTier = tierId
        return changed
    }

    fun legacyResolvedConfig(
        effect: CompiledEffect,
        governorMaxTextureSize: Int = 1024
    ): EffectiveTierConfig = resolveEffectiveTier(
        effect,
        tierFromActiveTier(effect.activeTier),
        governorMaxTextureSize
    )

    fun legacyAppliedConfig(
        effect: CompiledEffect,
        governorMaxTextureSize: Int = 1024
    ): EffectiveTierConfig = applyEffectiveTier(
        effect,
        tierFromActiveTier(effect.activeTier),
        governorMaxTextureSize
    )

    fun isNodeVisibleInTier(
        nodeIndex: Int,
        baseVisible: Boolean,
        config: EffectiveTierConfig?
    ): Boolean = config?.isNodeVisible(nodeIndex, baseVisible) ?: baseVisible

    private val TIER_ORDER = listOf(
        PerformanceGovernor.Tier.A,
        PerformanceGovernor.Tier.B,
        PerformanceGovernor.Tier.C
    )

    /**
     * Clamps the governor's requested tier against the package's optional `minTier` constraint,
     * and resolves single-tier or multi-tier package overrides.
     */
    fun resolveEffectiveTier(
        effect: CompiledEffect,
        requestedTier: PerformanceGovernor.Tier,
        governorMaxTextureSize: Int = 1024
    ): EffectiveTierConfig {
        val clampedTier = clampToMinTier(requestedTier, effect.minTier)
        val overrides = effect.tierOverrides

        if (overrides.isEmpty()) {
            // Package defines no explicit tier array: valid single-tier default
            val defaultTexCap = when (clampedTier) {
                PerformanceGovernor.Tier.A -> 1024
                PerformanceGovernor.Tier.B -> 512
                PerformanceGovernor.Tier.C -> 256
            }.coerceAtMost(governorMaxTextureSize)

            return EffectiveTierConfig(
                tierId = clampedTier.name,
                showNodes = emptySet(),
                hideNodes = emptySet(),
                disabledBehaviors = emptySet(),
                textureMaxSize = defaultTexCap,
                disabledPasses = emptySet(),
                passScaleOverrides = emptyMap(),
                paramOverrides = emptyMap()
            )
        }

        // Exact match if present
        val directMatch = overrides[clampedTier.name]
        if (directMatch != null) {
            return toConfig(directMatch, governorMaxTextureSize)
        }

        // Single-tier package or missing intermediate tier: fall back to nearest available tier
        val fallbackOverride = when (clampedTier) {
            PerformanceGovernor.Tier.A -> overrides["A"] ?: overrides["B"] ?: overrides["C"] ?: overrides.values.first()
            PerformanceGovernor.Tier.B -> overrides["B"] ?: overrides["A"] ?: overrides["C"] ?: overrides.values.first()
            PerformanceGovernor.Tier.C -> overrides["C"] ?: overrides["B"] ?: overrides["A"] ?: overrides.values.first()
        }
        return toConfig(fallbackOverride, governorMaxTextureSize)
    }

    /**
     * Resolves the plan and publishes it on `effect.activeTier`. This is the single implementation
     * that writes that field, so every pipeline applies the same rule to the same effect (D4).
     */
    fun applyEffectiveTier(
        effect: CompiledEffect,
        requestedTier: PerformanceGovernor.Tier,
        governorMaxTextureSize: Int = 1024
    ): EffectiveTierConfig {
        val plan = resolveEffectiveTier(effect, requestedTier, governorMaxTextureSize)
        val tierChanged = setLegacyActiveTier(effect, plan.tierId)
        // D5: a tier change is an epoch boundary — re-anchor springs for the next frame.
        if (tierChanged) {
            effect.behaviorRunner.requestSpringRebase()
        }
        return plan
    }

    /**
     * Parses a tier id ("A"/"B"/"C", case-insensitive), returning null when absent or invalid.
     * Used for the content floor, where an invalid minTier must not invent a constraint (D6).
     */
    fun parseTierOrNull(tierId: String?): PerformanceGovernor.Tier? =
        when (tierId?.trim()?.uppercase()) {
            "A" -> PerformanceGovernor.Tier.A
            "B" -> PerformanceGovernor.Tier.B
            "C" -> PerformanceGovernor.Tier.C
            else -> null
        }

    /**
     * Maps a persisted tier id ("A"/"B"/"C") back to the governor enum. Defaults to Tier A.
     */
    fun tierFromActiveTier(activeTier: String): PerformanceGovernor.Tier =
        when (activeTier.trim().uppercase()) {
            "B" -> PerformanceGovernor.Tier.B
            "C" -> PerformanceGovernor.Tier.C
            else -> PerformanceGovernor.Tier.A
        }

    private fun toConfig(override: TierOverride, governorMaxTextureSize: Int): EffectiveTierConfig {
        return EffectiveTierConfig(
            tierId = override.tierId,
            showNodes = override.showNodes,
            hideNodes = override.hideNodes,
            disabledBehaviors = override.disabledBehaviors,
            textureMaxSize = override.textureMaxSize.coerceAtMost(governorMaxTextureSize),
            disabledPasses = override.disabledPasses,
            passScaleOverrides = override.passScaleOverrides,
            paramOverrides = override.paramOverrides,
            disableMsaa = override.disableMsaa,
            disableTaa = override.disableTaa
        )
    }

    /**
     * Snaps a requested post-node scale to the three resolutions the canonical post path supports.
     * Values at/below 0.375 become 0.25, at/below 0.75 become 0.5, everything else is 1.0.
     */
    fun snapPostScale(raw: Float): Float = when {
        !raw.isFinite() || raw <= 0f -> 1.0f
        raw <= 0.375f -> 0.25f
        raw <= 0.75f -> 0.5f
        else -> 1.0f
    }

    /**
     * Resolves the canonical post-node scale from the published tier config.
     *
     * Keys are checked in order: the node id (e.g. `my_beauty_pass`), the explicit post prefix
     * (`post:my_beauty_pass`), then the normalized effect name (`bilateral`). The caller is
     * responsible for only asking about scalable effects; unsupported effects remain 1.0.
     */
    fun resolvePostScale(
        nodeId: String,
        effectName: String,
        tierConfig: EffectiveTierConfig?
    ): Float {
        val overrides = tierConfig?.passScaleOverrides ?: return 1.0f
        val raw = overrides[nodeId]
            ?: overrides["post:$nodeId"]
            ?: overrides[effectName]
            ?: return 1.0f
        return snapPostScale(raw)
    }

    /**
     * WS-4: resolves a device-gated post scale (currently `blur`) from the overlay-injected map
     * only. Authored tier `passScaleOverrides` are deliberately not consulted, so blur scaling
     * stays confined to devices where the capability overlay selected it.
     */
    fun resolveDeviceGatedPostScale(
        nodeId: String,
        effectName: String,
        tierConfig: EffectiveTierConfig?
    ): Float {
        val overrides = tierConfig?.deviceGatedPassScales ?: return 1.0f
        val raw = overrides[nodeId]
            ?: overrides["post:$nodeId"]
            ?: overrides[effectName]
            ?: return 1.0f
        return snapPostScale(raw)
    }

    /** WS-4: normalises a compiled post effect name (`post.bilateral@1` style suffix removed). */
    fun normalizePostEffectName(raw: String): String = raw.trim().removeSuffix("@1")

    /**
     * WS-4: the most aggressive scale the capability overlay may impose on an allow-listed post
     * effect, or null when the effect is not in the overlay's scalable allow-list. Matches the P4.1
     * snapping: half-res for skin-softening, quarter-res for soft focus. `blur` is handled
     * separately as device-gated and is intentionally not returned here.
     */
    fun capabilityPostScaleCap(rawEffectName: String): Float? = when (normalizePostEffectName(rawEffectName)) {
        "skinSoften", "bilateral" -> 0.5f
        "softFocus" -> 0.25f
        else -> null
    }

    /**
     * Enforces optional package `minTier` (e.g. if minTier is "B", Tier.C is clamped to Tier.B).
     */
    fun clampToMinTier(
        requested: PerformanceGovernor.Tier,
        minTierStr: String?
    ): PerformanceGovernor.Tier {
        if (minTierStr.isNullOrBlank()) return requested
        val minTier = when (minTierStr.trim().uppercase()) {
            "A" -> PerformanceGovernor.Tier.A
            "B" -> PerformanceGovernor.Tier.B
            "C" -> PerformanceGovernor.Tier.C
            else -> return requested
        }
        val reqIdx = TIER_ORDER.indexOf(requested)
        val minIdx = TIER_ORDER.indexOf(minTier)
        // Lower index = higher quality tier (A=0, B=1, C=2). Cannot degrade past minIdx.
        return if (reqIdx > minIdx) minTier else requested
    }

    /**
     * Determines whether a scene node is visible under the active tier override.
     * Hidden nodes in a tier are neither drawn nor animated (README Section 5.13).
     */
    fun isNodeVisibleInTier(
        nodeIndex: Int,
        baseVisible: Boolean,
        tierOverride: TierOverride?
    ): Boolean {
        if (tierOverride == null) return baseVisible
        if (tierOverride.hideNodes.contains(nodeIndex)) return false
        if (tierOverride.showNodes.contains(nodeIndex)) return true
        return baseVisible
    }

    /**
     * Determines whether a behavior is enabled under the active tier override.
     * Disabled behaviors are skipped entirely (README Section 5.13).
     */
    fun isBehaviorEnabledInTier(
        behaviorId: String,
        tierOverride: TierOverride?
    ): Boolean {
        if (tierOverride == null) return true
        return !tierOverride.disabledBehaviors.contains(behaviorId)
    }

    /**
     * Determines whether a pass node in `PassGraph` is enabled under the active tier override
     * (`tiers[tier].disablePasses`).
     */
    fun isPassEnabledInTier(
        passId: String,
        tierOverride: TierOverride?
    ): Boolean {
        if (tierOverride == null) return true
        return !tierOverride.disabledPasses.contains(passId)
    }
}
