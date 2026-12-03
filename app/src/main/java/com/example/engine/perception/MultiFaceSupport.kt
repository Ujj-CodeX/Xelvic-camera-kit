package com.example.engine.perception

/**
 * Phase 6 product gate: multi-face ("Face Index") support.
 *
 * Phase 6 implements **shared-effect instancing**: one selected `CompiledEffect` (nodes,
 * materials, assets, pass graph) is shared, while every tracked face gets its own signal filter
 * bank, compiled-effect runtime (signals/slots/behaviors) and `SceneEvaluator`. There is no
 * per-face effect selection and no multi-effect compositor.
 *
 * `maxFaces` still defaults to 1. The camera session asks for [MAX_SUPPORTED_FACES] only while an
 * effect is active, so single-face packages keep the original allocation-free fast path.
 */
object MultiFaceSupport {

    /** Shared-effect multi-face instancing is implemented. */
    const val ENABLED: Boolean = true

    /** Faces the engine drives in this version (governor and GL draw budget). */
    const val MAX_SUPPORTED_FACES: Int = 2

    const val DEFERRED_REASON: String =
        "Multi-face is clamped to " + MAX_SUPPORTED_FACES + " shared-effect instances; " +
            "per-face effect selection is intentionally unsupported."

    /**
     * Clamps a requested face count to what the engine can actually render. Requests below 1 are
     * treated as 1; while [ENABLED] is false every request resolves to 1.
     */
    fun effectiveMaxFaces(requested: Int): Int {
        val safeRequested = if (requested < 1) 1 else requested
        return if (ENABLED) safeRequested.coerceAtMost(MAX_SUPPORTED_FACES) else 1
    }
}
