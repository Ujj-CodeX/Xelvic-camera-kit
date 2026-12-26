package com.example.engine.governor

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.example.engine.debug.FrameTraceSections
import com.example.engine.debug.FrameTracing
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * ThermalMonitor: Integrates Android platform thermal status (PowerManager) and memory
 * pressure (ComponentCallbacks2 / ActivityManager) with PerformanceGovernor and TextureCache
 * (README Section 4, 13 & 21 Step 6).
 *
 * Uses official Android PowerManager.THERMAL_STATUS_* and ComponentCallbacks2.TRIM_MEMORY_*
 * constants without inventing non-standard classifications.
 */
class ThermalMonitor(private val context: Context? = null) : ComponentCallbacks2 {

    companion object {
        private const val TAG = "ThermalMonitor"

        // Mirror standard Android PowerManager thermal constants for API-independent access
        const val THERMAL_STATUS_NONE = PowerManager.THERMAL_STATUS_NONE
        const val THERMAL_STATUS_LIGHT = PowerManager.THERMAL_STATUS_LIGHT
        const val THERMAL_STATUS_MODERATE = PowerManager.THERMAL_STATUS_MODERATE
        const val THERMAL_STATUS_SEVERE = PowerManager.THERMAL_STATUS_SEVERE
        const val THERMAL_STATUS_CRITICAL = PowerManager.THERMAL_STATUS_CRITICAL
        const val THERMAL_STATUS_EMERGENCY = PowerManager.THERMAL_STATUS_EMERGENCY
        const val THERMAL_STATUS_SHUTDOWN = PowerManager.THERMAL_STATUS_SHUTDOWN

        /**
         * How long the platform must show clearance before a latched flag is released.
         *
         * Longer than the governor's promotion headroom (`PROMOTE_HEADROOM_MS`, 3 s) on purpose: the
         * flag must be held long enough to cover a whole stall episode, so a transient quiet moment
         * cannot walk the device back to full quality. Device 2's memory-stall episodes ran 8–12 s,
         * and 10 s sits inside that band.
         */
        const val SUSTAINED_CLEARANCE_MS = 10_000L

        /** Available RAM must be at least this fraction of total for a latch to release. */
        const val RECOVERY_AVAILABLE_FRACTION = 0.08f

        /**
         * WS-1: 4 GB-class RAM boundary, in bytes of **usable** total RAM (`MemoryInfo.totalMem`).
         * Android reserves part of a 4 GB device, so it reports roughly 3.6–3.9 GB; a 6 GB device
         * reports > 5 GB. The old 3.6e9 threshold sat 48 MB below the POCO's 3,648,552,960 bytes and
         * classified that entry device as capable.
         */
        const val LOW_END_TOTAL_RAM_MAX_BYTES = 4_000_000_000L

        /**
         * Pure entry-device classification (WS-1). Returns true when the device should **start** at
         * Tier B instead of Tier A.
         *
         * This is initial quality-tier selection only — it never lowers the capability ceiling and
         * never permanently prohibits Tier A: an entry device starts at B and may promote to A on
         * sustained headroom. Only a positively matched weak-GPU profile
         * ([DeviceProfile.GpuClass.LOW]) lowers the ceiling.
         *
         * RAM is compared against the 4 GB-class byte boundary independently of core count, so an
         * 8-core entry SoC is not masked by its core count.
         */
        fun isEntryDevice(totalRamBytes: Long, cores: Int, isLowRamDevice: Boolean): Boolean {
            if (isLowRamDevice) return true
            if (totalRamBytes in 1..LOW_END_TOTAL_RAM_MAX_BYTES) return true
            return cores <= 4
        }

        /**
         * Classifies whether the current physical device is entry-class based on RAM and CPU cores.
         * Entry devices start at Tier B (not C) and promote after headroom; capable devices start at
         * Tier A. The capability ceiling is Tier A for both classes.
         */
        fun detectLowEndDevice(context: Context?): Boolean {
            if (context == null) return false
            return try {
                var isLowRamDevice = false
                var totalRamBytes = -1L
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                if (am != null) {
                    isLowRamDevice = am.isLowRamDevice
                    val memInfo = ActivityManager.MemoryInfo()
                    am.getMemoryInfo(memInfo)
                    totalRamBytes = memInfo.totalMem
                }
                val cores = Runtime.getRuntime().availableProcessors()
                isEntryDevice(totalRamBytes, cores, isLowRamDevice)
            } catch (e: Exception) {
                false
            }
        }
    }

    interface Listener {
        fun onThermalStatusChanged(thermalStatus: Int)
        fun onMemoryPressure(trimLevel: Int, isLowMemory: Boolean)
    }

    @Volatile
    var currentThermalStatus: Int = THERMAL_STATUS_NONE
        private set

    @Volatile
    var lastTrimMemoryLevel: Int = 0
        private set

    @Volatile
    var isMemoryPressured: Boolean = false
        private set

    /**
     * Elapsed time of the most recent event that asserts pressure. Drives sustained-clearance
     * recovery. Written on the main thread by `ComponentCallbacks2`, read on the GL thread by the
     * governor's evaluation, so it is volatile.
     */
    @Volatile
    private var lastPressureSignalMs: Long = Long.MIN_VALUE

    @Volatile
    var lastThermalHeadroom: Float = Float.NaN
        private set

    private var lastHeadroomQueryElapsedMs: Long = 0L

    private val listeners = CopyOnWriteArrayList<Listener>()
    private var thermalListenerObj: Any? = null
    private var isRegistered = false

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /**
     * Formats [status] as a compact human-readable label with numeric code for the debug HUD.
     */
    @JvmOverloads
    fun formatThermalStatusLabel(status: Int = currentThermalStatus): String {
        return when (status) {
            THERMAL_STATUS_NONE -> "NONE(0)"
            THERMAL_STATUS_LIGHT -> "LIGHT(1)"
            THERMAL_STATUS_MODERATE -> "MODERATE(2)"
            THERMAL_STATUS_SEVERE -> "SEVERE(3)"
            THERMAL_STATUS_CRITICAL -> "CRITICAL(4)"
            THERMAL_STATUS_EMERGENCY -> "EMERGENCY(5)"
            THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN(6)"
            else -> "UNKNOWN($status)"
        }
    }

    /**
     * Updates cached thermal headroom directly (used by deterministic unit tests).
     */
    fun reportThermalHeadroom(headroom: Float, nowElapsedMs: Long = System.currentTimeMillis()) {
        lastThermalHeadroom = headroom
        lastHeadroomQueryElapsedMs = nowElapsedMs
    }

    /**
     * Queries `PowerManager.getThermalHeadroom(forecastSeconds)` on API 30+ at most once per
     * `1,000 ms` (Android platform rate limit for `getThermalHeadroom`), caching and returning
     * [lastThermalHeadroom] (`Float.NaN` if unsupported or unavailable).
     */
    @JvmOverloads
    fun queryThermalHeadroomIfNeeded(
        nowElapsedMs: Long = System.currentTimeMillis(),
        forecastSeconds: Int = 1
    ): Float {
        if (lastHeadroomQueryElapsedMs > 0L && (nowElapsedMs - lastHeadroomQueryElapsedMs) < 1_000L) {
            return lastThermalHeadroom
        }
        lastHeadroomQueryElapsedMs = nowElapsedMs
        val ctx = context ?: return lastThermalHeadroom
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null) {
                    val hr = pm.getThermalHeadroom(forecastSeconds)
                    if (hr.isFinite() && hr >= 0f) {
                        lastThermalHeadroom = hr
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return lastThermalHeadroom
    }

    /**
     * Starts listening to Android PowerManager thermal events and ComponentCallbacks2 memory callbacks.
     */
    fun start() {
        if (isRegistered || context == null) return
        try {
            context.applicationContext?.registerComponentCallbacks(this) ?: context.registerComponentCallbacks(this)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null) {
                    currentThermalStatus = pm.currentThermalStatus
                    val listener = PowerManager.OnThermalStatusChangedListener { status ->
                        reportThermalStatus(status)
                    }
                    val directExecutor = Executor { command -> command.run() }
                    pm.addThermalStatusListener(directExecutor, listener)
                    thermalListenerObj = listener
                }
            }
            isRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Could not register platform thermal/memory listeners: ${e.message}")
        }
    }

    /**
     * Unregisters platform thermal and memory listeners.
     */
    fun stop() {
        if (!isRegistered || context == null) return
        try {
            context.applicationContext?.unregisterComponentCallbacks(this) ?: context.unregisterComponentCallbacks(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val listener = thermalListenerObj as? PowerManager.OnThermalStatusChangedListener
                if (pm != null && listener != null) {
                    pm.removeThermalStatusListener(listener)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering thermal/memory listeners: ${e.message}")
        } finally {
            thermalListenerObj = null
            isRegistered = false
        }
    }

    /**
     * Updates thermal status (invoked by Android PowerManager or deterministic tests).
     */
    fun reportThermalStatus(status: Int) {
        val clamped = status.coerceIn(THERMAL_STATUS_NONE, THERMAL_STATUS_SHUTDOWN)
        currentThermalStatus = clamped
        // Category 9 Phase 0: mark the exact instant the platform changed the device's thermal state.
        // Transitions are rare, so this costs nothing in steady state and lets a Perfetto capture align
        // a frame-time change against a thermal event.
        val trace = FrameTracing.shared
        trace.begin(FrameTraceSections.THERMAL)
        for (l in listeners) {
            l.onThermalStatusChanged(clamped)
        }
        trace.end()
    }

    /**
     * Updates memory pressure state (invoked by ComponentCallbacks2 or deterministic tests).
     *
     * Only genuine pressure levels latch the flag. `TRIM_MEMORY_UI_HIDDEN` is numerically above
     * `TRIM_MEMORY_RUNNING_LOW` but reports UI visibility, not memory pressure, so it must not
     * demote the session. Android has no "memory recovered" callback, so the flag is released in one
     * of two ways: explicitly through [clearMemoryPressure] at the foreground boundary
     * (`CameraController.onResume`), or through [evaluateMemoryRecovery] when the platform itself
     * shows sustained clearance. It is deliberately *not* released by
     * [PerformanceGovernor.reset], because loading a different Lens does not free RAM.
     */
    fun reportMemoryTrim(level: Int, lowMemory: Boolean = false) {
        lastTrimMemoryLevel = level
        val pressured = lowMemory || isGenuineMemoryPressure(level)
        // A genuine pressure signal re-anchors the window, whether or not the flag was already set.
        // Without this, a latched flag that kept receiving trims would still accrue "clearance" time
        // between them, and could release while the device was actively being trimmed.
        if (pressured) {
            lastPressureSignalMs = nowMs()
        }
        if (!pressured || isMemoryPressured) return
        isMemoryPressured = true
        // Logged at the transition, not on every trim. This latch pins the governor at the degraded
        // floor until it is released; on device 2 its origin could only be inferred from a
        // 61-report verdict flip and a lowmemorykiller line in an unrelated tag, because it was silent.
        Log.w(
            TAG,
            "Memory pressure latched: level=$level (${trimLevelName(level)}) lowMemory=$lowMemory"
        )
        for (l in listeners) {
            l.onMemoryPressure(level, true)
        }
    }

    /**
     * Releases a latched flag when the platform shows **sustained clearance**, and only then.
     *
     * Called at the governor's own evaluation cadence. The latch clears only when all three hold —
     * no genuine pressure trim has arrived for [sustainedClearanceMs], the platform's own `lowMemory`
     * flag is clear, and available memory is back above [recoveryAvailableFraction] of total RAM.
     *
     * The window is anchored on the **last pressure signal**, so sparse trims cannot accumulate
     * "clearance" between them: each new trim moves the anchor forward. The platform read is the
     * corroboration the old latch lacked — a timer alone would release a genuinely starved device
     * whose trims happened to be sparse, which is the failure the foreground-only policy guarded
     * against. Both a quiet window and a healthy platform are required; neither alone is evidence.
     *
     * @return true when this call released the latch.
     */
    @JvmOverloads
    fun evaluateMemoryRecovery(nowElapsedMs: Long = nowMs()): Boolean {
        if (!isMemoryPressured) return false

        // Anchor: the last genuine trim. A latch with no recorded signal (set before this policy
        // existed, or through lowMemory) anchors at the first evaluation and waits a full window.
        var anchor = lastPressureSignalMs
        if (anchor == Long.MIN_VALUE) {
            lastPressureSignalMs = nowElapsedMs
            anchor = nowElapsedMs
        }
        if (nowElapsedMs - anchor < sustainedClearanceMs) return false

        val state = memoryStateProvider() ?: return false
        if (state.lowMemory) return false
        if (state.totalBytes > 0L &&
            state.availableBytes < (state.totalBytes * recoveryAvailableFraction)
        ) {
            return false
        }

        isMemoryPressured = false
        // Re-anchor so a re-latch after this release must earn its own full window.
        lastPressureSignalMs = Long.MIN_VALUE
        lastTrimMemoryLevel = 0
        Log.i(
            TAG,
            "Memory pressure cleared (sustained clearance, ${sustainedClearanceMs}ms, " +
                "available=${state.availableBytes / 1048576}MB/${state.totalBytes / 1048576}MB)"
        )
        for (l in listeners) {
            l.onMemoryPressure(0, false)
        }
        return true
    }

    /** The platform's current memory state, as the corroboration [evaluateMemoryRecovery] needs. */
    data class DeviceMemoryState(
        val lowMemory: Boolean,
        val availableBytes: Long,
        val totalBytes: Long
    )

    /** Injected clock so the sustained-clearance window is deterministically testable. */
    private var clockSource: () -> Long = {
        com.example.engine.capture.FrameClock.elapsedRealtimeNs() / 1_000_000L
    }

    private fun nowMs(): Long = clockSource()

    /** How long the platform must show clearance before a latch is released. */
    @Volatile
    var sustainedClearanceMs: Long = SUSTAINED_CLEARANCE_MS

    /**
     * Available RAM must be at least this fraction of total before the latch clears. Below it the
     * device is still short of memory even if the platform has stopped flagging low memory.
     */
    @Volatile
    var recoveryAvailableFraction: Float = RECOVERY_AVAILABLE_FRACTION

    private var memoryStateProvider: () -> DeviceMemoryState? = { readPlatformMemoryState() }

    private fun readPlatformMemoryState(): DeviceMemoryState? {
        val ctx = context ?: return null
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            DeviceMemoryState(info.lowMemory, info.availMem, info.totalMem)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Test seam: substitutes the clock and the platform memory read so the recovery policy is
     * assertable headless, without a real device or a real `ActivityManager`.
     */
    fun configureRecoveryForTests(
        clock: () -> Long,
        memoryState: () -> DeviceMemoryState?
    ) {
        clockSource = clock
        memoryStateProvider = memoryState
    }

    /** Human-readable name for a `ComponentCallbacks2` trim level, so a capture is self-describing. */
    private fun trimLevelName(level: Int): String = when (level) {
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
        ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN"
        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
        ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "MODERATE"
        ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
        else -> "UNMAPPED"
    }

    private fun isGenuineMemoryPressure(level: Int): Boolean = when (level) {
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
        ComponentCallbacks2.TRIM_MEMORY_MODERATE,
        ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> true
        else -> false
    }

    /**
     * Clears latched memory pressure and notifies listeners, so a governor holding its own copy
     * of the flag releases it. Call on foreground/resume — **not** on a Lens/package switch, since
     * the device's memory situation is unchanged by which Lens is loaded.
     */
    fun clearMemoryPressure() {
        val wasLatched = isMemoryPressured
        lastTrimMemoryLevel = 0
        lastPressureSignalMs = Long.MIN_VALUE
        if (!wasLatched) return
        isMemoryPressured = false
        // The other half of the latch's audit trail: without this, a capture cannot distinguish
        // "the pressure never cleared" from "it cleared and re-latched".
        Log.i(TAG, "Memory pressure cleared (foreground boundary)")
        for (l in listeners) {
            l.onMemoryPressure(0, false)
        }
    }

    /**
     * Returns true when platform thermal status indicates throttling (>= THERMAL_STATUS_MODERATE).
     */
    fun isThermalElevated(): Boolean {
        return currentThermalStatus >= THERMAL_STATUS_MODERATE
    }

    /**
     * Returns true when platform thermal status is severe or critical (>= THERMAL_STATUS_SEVERE).
     */
    fun isThermalSevere(): Boolean {
        return currentThermalStatus >= THERMAL_STATUS_SEVERE
    }

    override fun onTrimMemory(level: Int) {
        reportMemoryTrim(level, lowMemory = false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        // No-op
    }

    override fun onLowMemory() {
        reportMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_COMPLETE, lowMemory = true)
    }
}
