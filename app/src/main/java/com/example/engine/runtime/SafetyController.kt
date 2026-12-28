package com.example.engine.runtime

import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.ThermalMonitor

/**
 * XACA X5.2 — independent thermal/memory safety controller.
 *
 * Owns device-environment safety state and actions: platform thermal status/action level,
 * emergency suspension latch, thermal floor latch, memory-pressure latch/recovery, and resource
 * trim requests. Hysteresis/timing stay in ThermalMonitor/PerformanceGovernor's existing
 * evaluation; this class only extracts ownership of the safety state and its direct actions.
 */
class SafetyController(
    val thermalMonitor: ThermalMonitor
) : ThermalMonitor.Listener {

    @Volatile
    var thermalStatus: Int = ThermalMonitor.THERMAL_STATUS_NONE
        private set

    @Volatile
    var thermalActionLevel: PerformanceGovernor.ThermalActionLevel =
        PerformanceGovernor.ThermalActionLevel.NONE
        private set

    @Volatile
    var lastAppliedThermalAction: PerformanceGovernor.ThermalActionLevel =
        PerformanceGovernor.ThermalActionLevel.NONE
        private set

    @Volatile
    var isEmergencyWorkloadSuspended: Boolean = false
        private set

    @Volatile
    var isMemoryPressured: Boolean = false
        private set

    /** Resource trimming is a safety action, not ordinary visual policy. */
    var onMemoryTrimRequested: (() -> Unit)? = null

    init {
        thermalMonitor.addListener(this)
    }

    /**
     * Safety evaluation at the governor's evaluation cadence: release the memory-pressure latch
     * only on sustained platform clearance, then re-derive the thermal action.
     */
    fun evaluate(nowMs: Long) {
        if (isMemoryPressured && thermalMonitor.evaluateMemoryRecovery(nowMs)) {
            isMemoryPressured = false
        }
        updateThermalActionLevel()
    }

    /** Re-sync device-environment latches on a session reset; device facts are never cleared. */
    fun syncOnSessionReset() {
        isMemoryPressured = thermalMonitor.isMemoryPressured
        thermalStatus = thermalMonitor.currentThermalStatus
        lastAppliedThermalAction = PerformanceGovernor.ThermalActionLevel.NONE
        updateThermalActionLevel()
    }

    fun markThermalFloorApplied() {
        lastAppliedThermalAction = PerformanceGovernor.ThermalActionLevel.FLOOR
    }

    private fun updateThermalActionLevel() {
        val next = thermalActionFor(thermalStatus)
        thermalActionLevel = next
        // Emergency suspension is immediate: it does not wait for the dwell.
        isEmergencyWorkloadSuspended = next == PerformanceGovernor.ThermalActionLevel.SUSPEND
        if (next != PerformanceGovernor.ThermalActionLevel.FLOOR &&
            next != PerformanceGovernor.ThermalActionLevel.SUSPEND
        ) {
            lastAppliedThermalAction = PerformanceGovernor.ThermalActionLevel.NONE
        }
    }

    private fun thermalActionFor(status: Int): PerformanceGovernor.ThermalActionLevel = when {
        status >= ThermalMonitor.THERMAL_STATUS_EMERGENCY -> PerformanceGovernor.ThermalActionLevel.SUSPEND
        status >= ThermalMonitor.THERMAL_STATUS_CRITICAL -> PerformanceGovernor.ThermalActionLevel.FLOOR
        status >= ThermalMonitor.THERMAL_STATUS_SEVERE -> PerformanceGovernor.ThermalActionLevel.HEAVY
        status >= ThermalMonitor.THERMAL_STATUS_MODERATE -> PerformanceGovernor.ThermalActionLevel.GRADED
        else -> PerformanceGovernor.ThermalActionLevel.NONE
    }

    override fun onThermalStatusChanged(thermalStatus: Int) {
        this.thermalStatus = thermalStatus
        updateThermalActionLevel()
    }

    override fun onMemoryPressure(trimLevel: Int, isLowMemory: Boolean) {
        this.isMemoryPressured = isLowMemory
        if (isLowMemory) {
            onMemoryTrimRequested?.invoke()
        }
    }
}
