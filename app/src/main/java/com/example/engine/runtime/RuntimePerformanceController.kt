package com.example.engine.runtime

import com.example.engine.capability.ExecutionPlan
import com.example.engine.contract.RuntimeControlDeclaration
import com.example.engine.contract.RuntimeControlKind
import com.example.engine.governor.TierPolicy

/**
 * XACA X5.4 — evidence for ordinary runtime performance controls.
 *
 * The controller only sees measured workload/safety signals; it never receives tier overrides,
 * package ids, device model tokens or measured GPU renderer strings.
 */
data class RuntimePerformanceEvidence(
    val frameP95Overloaded: Boolean,
    val gpuBound: Boolean,
    val inWarmup: Boolean,
    val safetyFloorOrSuspended: Boolean,
    val memoryPressured: Boolean
)

/**
 * Immutable per-frame/per-capture runtime control state. [planId]/[activationGeneration] bind it
 * to the exact immutable [ExecutionPlan] it was produced for; a state for another plan is ignored.
 */
data class RuntimeControlState(
    val planId: String?,
    val activationGeneration: Long,
    val activeControlIds: Set<String>,
    val activeScales: Map<String, Float>,
    val reason: String
) {
    val isActive: Boolean get() = activeControlIds.isNotEmpty() && activeScales.isNotEmpty()
}

/**
 * XACA X5.4 — bounded certified runtime control controller.
 *
 * Owns only activation/hysteresis state for the certified controls carried by the active
 * [ExecutionPlan]. It can never change the plan, hide/disable nodes, disable passes/behaviors,
 * change authored parameters, or alter AA/OIT/texture/occluder/tier settings. Controls activate
 * after sustained overload evidence and recover after sustained headroom; warm-up, thermal floor /
 * suspension and memory pressure freeze transitions. A new plan or activation generation resets
 * to the authored (inactive) state.
 */
class RuntimePerformanceController(
    private val demoteDelayMs: Long = DEMOTE_DELAY_MS,
    private val recoveryDelayMs: Long = RECOVERY_DELAY_MS
) {
    companion object {
        const val DEMOTE_DELAY_MS = 1_500L
        const val RECOVERY_DELAY_MS = 3_000L
        val SUPPORTED_POST_SCALES: Set<Float> = setOf(0.25f, 0.5f)
        const val REASON_INACTIVE = "inactive"
        const val REASON_ACTIVATED = "activate:sustained_overload"
        const val REASON_RECOVERED = "deactivate:sustained_headroom"
    }

    private val lock = Any()
    private var planRef: ExecutionPlan? = null
    private var controls: List<RuntimeControlDeclaration> = emptyList()
    private val activeIds = LinkedHashSet<String>()
    private var overloadSinceMs: Long? = null
    private var headroomSinceMs: Long? = null
    private var reason: String = REASON_INACTIVE
    /** Cached immutable state rebuilt only on plan/state transitions (no per-frame allocation). */
    private var cachedState: RuntimeControlState = RuntimeControlState(
        planId = null,
        activationGeneration = 0L,
        activeControlIds = emptySet(),
        activeScales = emptyMap(),
        reason = REASON_INACTIVE
    )

    /**
     * Global kill switch for certified runtime controls. Disabling it immediately reverts the
     * applied configuration to authored values without mutating the plan.
     */
    @Volatile
    var enabled: Boolean = true
        set(value) {
            synchronized(lock) {
                field = value
                if (!value) {
                    activeIds.clear()
                    overloadSinceMs = null
                    headroomSinceMs = null
                    reason = "disabled"
                }
                rebuildStateLocked()
            }
        }

    /** Bind the active immutable plan. Same plan id + activation generation keeps its state. */
    fun setPlan(plan: ExecutionPlan?) {
        synchronized(lock) {
            val current = planRef
            if (plan == null) {
                if (current == null) return
            } else if (current != null &&
                current.planId == plan.planId &&
                current.activationGeneration == plan.activationGeneration
            ) {
                return
            }
            planRef = plan
            controls = plan?.runtimeControls
                ?.filter { isValidControl(it) }
                ?.distinctBy { it.id }
                ?: emptyList()
            activeIds.clear()
            overloadSinceMs = null
            headroomSinceMs = null
            reason = REASON_INACTIVE
            rebuildStateLocked()
        }
    }

    /** Clear plan + runtime state on a session/Lens reset. */
    fun onSessionReset() {
        synchronized(lock) {
            planRef = null
            controls = emptyList()
            activeIds.clear()
            overloadSinceMs = null
            headroomSinceMs = null
            reason = REASON_INACTIVE
            rebuildStateLocked()
        }
    }

    /**
     * Observe one governor evaluation. Transitions require sustained evidence; safety/warm-up
     * windows freeze state without altering the currently applied appearance.
     */
    fun observe(nowMs: Long, evidence: RuntimePerformanceEvidence) {
        synchronized(lock) {
            if (!enabled || planRef == null || controls.isEmpty()) {
                overloadSinceMs = null
                headroomSinceMs = null
                return
            }
            if (evidence.inWarmup || evidence.safetyFloorOrSuspended || evidence.memoryPressured) {
                overloadSinceMs = null
                headroomSinceMs = null
                return
            }
            val overloaded = evidence.frameP95Overloaded || evidence.gpuBound
            if (activeIds.isEmpty()) {
                headroomSinceMs = null
                if (!overloaded) {
                    overloadSinceMs = null
                    return
                }
                val since = overloadSinceMs
                if (since == null) {
                    overloadSinceMs = nowMs
                } else if (nowMs - since >= demoteDelayMs) {
                    activeIds.clear()
                    for (control in controls) activeIds += control.id
                    overloadSinceMs = null
                    headroomSinceMs = null
                    reason = REASON_ACTIVATED
                    rebuildStateLocked()
                }
            } else {
                overloadSinceMs = null
                if (overloaded) {
                    headroomSinceMs = null
                    return
                }
                val since = headroomSinceMs
                if (since == null) {
                    headroomSinceMs = nowMs
                } else if (nowMs - since >= recoveryDelayMs) {
                    activeIds.clear()
                    headroomSinceMs = null
                    overloadSinceMs = null
                    reason = REASON_RECOVERED
                    rebuildStateLocked()
                }
            }
        }
    }

    /**
     * Snapshot of runtime control state for [plan]. Returns null when [plan] is not the active
     * plan/activation generation (capture must fall back to the authored config).
     */
    fun snapshotFor(plan: ExecutionPlan?): RuntimeControlState? {
        if (plan == null) return null
        synchronized(lock) {
            val current = planRef ?: return null
            if (current.planId != plan.planId ||
                current.activationGeneration != plan.activationGeneration
            ) {
                return null
            }
            return cachedState
        }
    }

    private fun rebuildStateLocked() {
        val current = planRef
        if (current == null || !enabled) {
            cachedState = RuntimeControlState(
                planId = current?.planId,
                activationGeneration = current?.activationGeneration ?: 0L,
                activeControlIds = emptySet(),
                activeScales = emptyMap(),
                reason = if (!enabled) "disabled" else reason
            )
            return
        }
        val active = activeIds.toSet()
        val scales = LinkedHashMap<String, Float>()
        for (control in controls) {
            if (control.id !in activeIds) continue
            for (nodeId in control.nodeIds) {
                val existing = scales[nodeId]
                if (existing == null || control.scale < existing) {
                    scales[nodeId] = control.scale
                }
            }
        }
        cachedState = RuntimeControlState(
            planId = current.planId,
            activationGeneration = current.activationGeneration,
            activeControlIds = active,
            activeScales = scales,
            reason = reason
        )
    }

    private fun isValidControl(control: RuntimeControlDeclaration): Boolean =
        control.id.isNotBlank() &&
            control.evidenceApproved &&
            control.productionCompatible &&
            control.kind == RuntimeControlKind.POST_SCALE &&
            control.scale in SUPPORTED_POST_SCALES &&
            control.nodeIds.isNotEmpty() &&
            control.nodeIds.all { it.isNotBlank() }
}

/**
 * Applies an immutable [RuntimeControlState] to a resolved [TierPolicy.EffectiveTierConfig].
 *
 * The plan is the source of truth: only controls declared in [ExecutionPlan.runtimeControls],
 * approved, supported, and named in [RuntimeControlState.activeControlIds] can contribute. The
 * only field ever modified is `passScaleOverrides`, and an existing scale is never raised. Every
 * required-effect visibility/pass/parameter/AA/OIT/texture/occluder field is returned unchanged.
 */
object RuntimeControlConfigApplier {
    fun apply(
        base: TierPolicy.EffectiveTierConfig,
        plan: ExecutionPlan?,
        state: RuntimeControlState?
    ): TierPolicy.EffectiveTierConfig {
        if (plan == null || state == null) return base
        if (state.planId != plan.planId || state.activationGeneration != plan.activationGeneration) {
            return base
        }
        if (state.activeControlIds.isEmpty()) return base

        val scales = LinkedHashMap<String, Float>()
        for (control in plan.runtimeControls) {
            if (control.id !in state.activeControlIds) continue
            if (!control.evidenceApproved || !control.productionCompatible) continue
            if (control.kind != RuntimeControlKind.POST_SCALE) continue
            if (control.scale !in RuntimePerformanceController.SUPPORTED_POST_SCALES) continue
            if (control.nodeIds.isEmpty() || control.nodeIds.any { it.isBlank() }) continue
            for (nodeId in control.nodeIds) {
                val existing = scales[nodeId]
                if (existing == null || control.scale < existing) {
                    scales[nodeId] = control.scale
                }
            }
        }
        if (scales.isEmpty()) return base

        val merged = LinkedHashMap(base.passScaleOverrides)
        for ((nodeId, scale) in scales) {
            val existing = merged[nodeId]
            if (existing == null || scale < existing) merged[nodeId] = scale
        }
        if (merged == base.passScaleOverrides) return base
        return base.copy(passScaleOverrides = merged)
    }
}
