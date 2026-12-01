package com.example.engine.governor

/**
 * Immutable, session-scoped snapshot of the active quality state for one effect (D4).
 *
 * A new plan — and therefore a new [epochId] — is published only by the authoritative planner,
 * [PerformanceGovernor.publishQualityPlan], at a defined frame boundary. Preview, still-photo and
 * offscreen rendering all consume the same snapshot for a given epoch, so they can never disagree
 * about the tier, texture cap or tier overrides applied to one effect.
 *
 * All fields are `val`; [config] is an immutable value type. Publishing replaces the reference
 * atomically, so a reader never observes a partially updated plan.
 */
data class QualityPlan(
    val epochId: Long,
    val packageId: String,
    val config: TierPolicy.EffectiveTierConfig
) {
    val tierId: String get() = config.tierId
    val textureMaxSize: Int get() = config.textureMaxSize
    val disabledBehaviors: Set<String> get() = config.disabledBehaviors
    val hideNodes: Set<Int> get() = config.hideNodes
}