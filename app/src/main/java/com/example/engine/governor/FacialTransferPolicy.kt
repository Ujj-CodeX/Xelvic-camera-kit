package com.example.engine.governor

import com.example.engine.scene.FacialTransfer

/**
 * Category 10 W4 (P-W4.4): resolves facial texture transfer's effective strength from the
 * already-published [TierPolicy.EffectiveTierConfig] for the current frame.
 *
 * The policy adds no render target, no pass stage and no per-frame allocation: the camera source is
 * the already-resident GPU texture, and material tier keys are precomputed on [FacialTransfer].
 * Defaults are unchanged (no tier override => the authored strength, enabled on every tier);
 * behavior on constrained devices is opt-in through the existing package tier override mechanism:
 *
 * - `tiers[<tier>].disablePasses` containing [FacialTransfer.DISABLE_TOKEN] or
 *   [FacialTransfer.DISABLE_CAPABILITY] disables transfer for the whole package on that tier.
 * - `tiers[<tier>].paramOverrides` with `mat:<materialId>.transferStrength` (or
 *   `<materialId>.transferStrength`) sets that material's transfer strength on that tier.
 * - `tiers[<tier>].paramOverrides` with `facialTransfer.strength` sets every transfer material's
 *   strength on that tier.
 *
 * A resolved strength at or below 0 disables transfer; every render path then renders the authored
 * texture only (no camera sample, no transfer mask evaluation), which is the graceful fallback for
 * Tier C / low-end devices. The config comes from the governor's published plan, so device
 * capability and `budgets.maxFrameMsP95`-driven tier demotion are already reflected in it.
 */
object FacialTransferPolicy {

    /** True when [config] disables transfer for the whole package. Zero allocations. */
    fun isDisabledInTier(config: TierPolicy.EffectiveTierConfig?): Boolean {
        val disabled = config?.disabledPasses ?: return false
        return disabled.contains(FacialTransfer.DISABLE_TOKEN) ||
            disabled.contains(FacialTransfer.DISABLE_CAPABILITY)
    }

    /**
     * Effective transfer strength in `0..1` for [materialId] on [config], or `0f` when disabled.
     * Base strength is the material's authored [FacialTransfer.strength]; tier `paramOverrides`
     * replace it (material-specific key wins over the global key), clamped to `0..1`.
     */
    fun effectiveStrength(
        transfer: FacialTransfer?,
        materialId: String?,
        config: TierPolicy.EffectiveTierConfig?
    ): Float {
        if (transfer == null) return 0f
        val base = transfer.strength.coerceIn(0f, 1f)
        if (config == null) return base
        if (isDisabledInTier(config)) return 0f
        val overrides = config.paramOverrides
        if (overrides.isEmpty()) return base

        // Material-specific override first. Compiled transfers carry precomputed keys; the
        // fallback only runs for hand-built test/caller transfers without keys.
        val keys = if (transfer.tierStrengthKeys.isNotEmpty()) {
            transfer.tierStrengthKeys
        } else if (materialId != null) {
            FacialTransfer.strengthKeysFor(materialId)
        } else {
            emptyList()
        }
        for (i in keys.indices) {
            val v = overrides[keys[i]] ?: continue
            if (v.isFinite()) return v.coerceIn(0f, 1f)
        }
        val global = overrides[FacialTransfer.GLOBAL_STRENGTH_KEY]
        if (global != null && global.isFinite()) return global.coerceIn(0f, 1f)
        return base
    }
}
