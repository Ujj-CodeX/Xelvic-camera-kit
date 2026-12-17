package com.example.engine.scene

/**
 * Category 9 Phase 2 (P2.1): the compiled, immutable form of a package's optional `budgets` block.
 *
 * **Every field is nullable on purpose.** `null` means *the author declared nothing*, so the engine
 * cap applies unchanged; a value means *the author made a promise* that the package's own content is
 * checked against. Collapsing the two — defaulting an undeclared `maxNodes` to some number — would
 * make "undeclared" indistinguishable from "declared", which is the distinction the byte and
 * triangle checks are built on.
 *
 * P2.1 lands the type and its parser only. Nothing in the render or governor path reads these values
 * yet: content enforcement is P2.2, and runtime arbitration on [maxFrameMsP95] is P2.4. The comments
 * below record the intended owner of each key so the later phases cannot quietly reinterpret one.
 *
 * The values are carried on `CompiledEffect` and therefore live in `scene` rather than in `pkg`,
 * which depends on `scene`. The parse, allow-list and range rules are in `PackageBudgets`.
 */
data class CompiledBudgets(
    /** Author's ceiling on node count. Must name a capacity the runtime actually honours. */
    val maxNodes: Int? = null,
    /** Author's ceiling on behavior count. Bounded by the engine's behavior cap. */
    val maxBehaviors: Int? = null,
    /**
     * Author's ceiling on the **whole package directory** in bytes: every regular file under the
     * package root, each physical file counted once. Declared `assets[].bytes` values are verified,
     * never used as the measure, so an undeclared or mis-declared size cannot shrink the total.
     *
     * When absent the content-budget default [com.example.engine.pkg.PackageBudgets.DEFAULT_MAX_PACKAGE_BYTES]
     * applies — a different quantity, owner and failure path from the archive-safety guard.
     */
    val maxPackageBytes: Long? = null,
    /** Author's ceiling on texture edge length. */
    val maxTextureDim: Int? = null,
    /** Author's triangle ceiling over distinct mesh assets, each counted once (geometry, not draws). */
    val maxTriangles: Int? = null,
    /** As [maxTriangles], restricted to primitives that declare skinning joints. */
    val maxSkinnedTriangles: Int? = null,
    /** Author's ceiling on per-frame draw calls. Derived from the graph, so advisory. */
    val maxDrawCalls: Int? = null,
    /** Author's ceiling on declared render targets. Deterministic. */
    val maxTargets: Int? = null,
    /**
     * Author's ceiling on render-target bytes, expressed through the engine's render-target model at
     * a stated reference viewport. This covers the targets the engine allocates for the manifest —
     * it is **not** total engine GPU memory, and not whole-process RAM.
     */
    val maxRenderTargetBytes: Long? = null,
    /** Author's frame-time p95 target in milliseconds. Runtime policy, lower-bounded, never a gate. */
    val maxFrameMsP95: Float? = null,
    /**
     * Author's activation-time target in milliseconds.
     *
     * **Declared only.** Activation time cannot be enforced at install, and the device measurement
     * that would make it meaningful has not produced a value yet, so this key is carried and
     * reported, never acted on.
     */
    val maxActivationMs: Float? = null
) {
    /** True when the package declared at least one budget key (as opposed to declaring none). */
    val isDeclared: Boolean
        get() = maxNodes != null || maxBehaviors != null || maxPackageBytes != null ||
            maxTextureDim != null || maxTriangles != null || maxSkinnedTriangles != null ||
            maxDrawCalls != null || maxTargets != null || maxRenderTargetBytes != null ||
            maxFrameMsP95 != null || maxActivationMs != null

    companion object {
        /** No declaration: every engine cap applies unchanged. */
        val DEFAULT = CompiledBudgets()

        const val KEY_MAX_NODES = "maxNodes"
        const val KEY_MAX_BEHAVIORS = "maxBehaviors"
        const val KEY_MAX_PACKAGE_BYTES = "maxPackageBytes"
        const val KEY_MAX_TEXTURE_DIM = "maxTextureDim"
        const val KEY_MAX_TRIANGLES = "maxTriangles"
        const val KEY_MAX_SKINNED_TRIANGLES = "maxSkinnedTriangles"
        const val KEY_MAX_DRAW_CALLS = "maxDrawCalls"
        const val KEY_MAX_TARGETS = "maxTargets"
        const val KEY_MAX_RENDER_TARGET_BYTES = "maxRenderTargetBytes"
        const val KEY_MAX_FRAME_MS_P95 = "maxFrameMsP95"
        const val KEY_MAX_ACTIVATION_MS = "maxActivationMs"

        /**
         * The canonical key set, in the order diagnostics are reported in.
         *
         * This list *is* the nested allow-list: a key present in a manifest but absent here is an
         * unknown nested key. It is kept next to the fields it mirrors so the two cannot drift, and
         * a test pins the count and the round-trip.
         */
        val KEYS: List<String> = listOf(
            KEY_MAX_NODES,
            KEY_MAX_BEHAVIORS,
            KEY_MAX_PACKAGE_BYTES,
            KEY_MAX_TEXTURE_DIM,
            KEY_MAX_TRIANGLES,
            KEY_MAX_SKINNED_TRIANGLES,
            KEY_MAX_DRAW_CALLS,
            KEY_MAX_TARGETS,
            KEY_MAX_RENDER_TARGET_BYTES,
            KEY_MAX_FRAME_MS_P95,
            KEY_MAX_ACTIVATION_MS
        )
    }
}
