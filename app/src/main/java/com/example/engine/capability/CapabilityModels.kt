package com.example.engine.capability

import com.example.engine.debug.Bottleneck
import com.example.engine.debug.MetricAvailability

/**
 * XACA X2 — typed, provenance-carrying device capability foundation.
 *
 * Nothing in this package selects a filter, changes a tier, or feeds the governor. The snapshot is
 * stable hardware/platform evidence for later X4 selection; transient measurements live separately
 * in [TransientWorkloadEvidence] and are never persisted as stable capability.
 */
data class CapabilityReading<T> private constructor(
    val value: T?,
    val availability: MetricAvailability,
    val source: String,
    val observedAtMs: Long
) {
    /** Unknown-safe: an unavailable reading never exposes a value. */
    val valueOrNull: T? get() = if (availability == MetricAvailability.UNAVAILABLE) null else value
    val isAvailable: Boolean get() = valueOrNull != null

    companion object {
        fun <T> measured(value: T, source: String, observedAtMs: Long = 0L): CapabilityReading<T> =
            CapabilityReading(value, MetricAvailability.MEASURED, source, observedAtMs)

        fun <T> estimated(value: T, source: String, observedAtMs: Long = 0L): CapabilityReading<T> =
            CapabilityReading(value, MetricAvailability.ESTIMATED, source, observedAtMs)

        fun <T> unavailable(source: String, observedAtMs: Long = 0L): CapabilityReading<T> =
            CapabilityReading(null, MetricAvailability.UNAVAILABLE, source, observedAtMs)

        fun <T> of(
            value: T?,
            availability: MetricAvailability,
            source: String,
            observedAtMs: Long = 0L
        ): CapabilityReading<T> =
            if (value == null || availability == MetricAvailability.UNAVAILABLE) {
                unavailable(source, observedAtMs)
            } else {
                CapabilityReading(value, availability, source, observedAtMs)
            }
    }
}

/** GPU family class mirrored from the existing DeviceProfile classification; no new thresholds. */
enum class GpuCapabilityClass { HIGH, MID, LOW, ENTRY, UNKNOWN }

/**
 * Stable keys that make a cached capability snapshot safe to reuse. A change to any stable key
 * invalidates the cache. A null/blank GL key is treated as "not probed yet" (wildcard) so a cached
 * snapshot can be loaded before the GL thread reports its renderer.
 */
data class CapabilityCompatibilityKeys(
    val engineVersion: String,
    val packageSchemaVersion: String,
    val modelVersion: String,
    val topologyId: String,
    val osSdkInt: Int,
    val glRenderer: String?,
    val glVendor: String?,
    val deviceModel: String,
    val socModel: String,
    val appVersionCode: Int
) {
    fun matchesCurrent(current: CapabilityCompatibilityKeys): Boolean {
        if (engineVersion != current.engineVersion) return false
        if (packageSchemaVersion != current.packageSchemaVersion) return false
        if (modelVersion != current.modelVersion) return false
        if (topologyId != current.topologyId) return false
        if (osSdkInt != current.osSdkInt) return false
        if (deviceModel != current.deviceModel) return false
        if (socModel != current.socModel) return false
        if (appVersionCode != current.appVersionCode) return false
        if (!glRendererMatchesCurrent(current.glRenderer)) return false
        if (!glVendorMatchesCurrent(current.glVendor)) return false
        return true
    }

    private fun glRendererMatchesCurrent(current: String?): Boolean {
        if (current.isNullOrBlank()) return true
        return !glRenderer.isNullOrBlank() && glRenderer.equals(current, ignoreCase = true)
    }

    private fun glVendorMatchesCurrent(current: String?): Boolean {
        if (current.isNullOrBlank()) return true
        return !glVendor.isNullOrBlank() && glVendor.equals(current, ignoreCase = true)
    }
}

data class GraphicsCapability(
    val renderer: CapabilityReading<String>,
    val vendor: CapabilityReading<String>,
    val gpuClass: CapabilityReading<GpuCapabilityClass>,
    val requiredGlEsVersion: CapabilityReading<String>
)

data class ComputeCapability(
    val cpuCoreCount: CapabilityReading<Int>,
    val lowRamDevice: CapabilityReading<Boolean>,
    val entryDeviceClass: CapabilityReading<Boolean>,
    val inferenceDelegate: CapabilityReading<String>
)

data class MemoryCapability(
    val totalRamBytes: CapabilityReading<Long>,
    val memoryClassMb: CapabilityReading<Int>
)

data class CameraDisplayCapability(
    val hasCamera: CapabilityReading<Boolean>,
    val displayMaxRefreshHz: CapabilityReading<Float>
)

/** Stable API support only; current thermal status/headroom belongs to [TransientWorkloadEvidence]. */
data class ThermalCapability(
    val thermalStatusApiSupported: CapabilityReading<Boolean>,
    val thermalHeadroomApiSupported: CapabilityReading<Boolean>
)

data class DeviceCapabilitySnapshot(
    val schemaVersion: Int,
    val capturedAtMs: Long,
    val compatibilityKeys: CapabilityCompatibilityKeys,
    val graphics: GraphicsCapability,
    val compute: ComputeCapability,
    val memory: MemoryCapability,
    val cameraDisplay: CameraDisplayCapability,
    val thermal: ThermalCapability
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1

        /** Current package schema; X3 updates this key when xfilter/4 becomes active. */
        const val CURRENT_PACKAGE_SCHEMA_VERSION = "xfilter/3"

        fun unknown(
            compatibilityKeys: CapabilityCompatibilityKeys,
            capturedAtMs: Long = 0L
        ): DeviceCapabilitySnapshot = DeviceCapabilitySnapshot(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            capturedAtMs = capturedAtMs,
            compatibilityKeys = compatibilityKeys,
            graphics = GraphicsCapability(
                renderer = CapabilityReading.unavailable("not probed", capturedAtMs),
                vendor = CapabilityReading.unavailable("not probed", capturedAtMs),
                gpuClass = CapabilityReading.unavailable("not probed", capturedAtMs),
                requiredGlEsVersion = CapabilityReading.unavailable("not probed", capturedAtMs)
            ),
            compute = ComputeCapability(
                cpuCoreCount = CapabilityReading.unavailable("not probed", capturedAtMs),
                lowRamDevice = CapabilityReading.unavailable("not probed", capturedAtMs),
                entryDeviceClass = CapabilityReading.unavailable("not probed", capturedAtMs),
                inferenceDelegate = CapabilityReading.unavailable("not probed", capturedAtMs)
            ),
            memory = MemoryCapability(
                totalRamBytes = CapabilityReading.unavailable("not probed", capturedAtMs),
                memoryClassMb = CapabilityReading.unavailable("not probed", capturedAtMs)
            ),
            cameraDisplay = CameraDisplayCapability(
                hasCamera = CapabilityReading.unavailable("not probed", capturedAtMs),
                displayMaxRefreshHz = CapabilityReading.unavailable("not probed", capturedAtMs)
            ),
            thermal = ThermalCapability(
                thermalStatusApiSupported = CapabilityReading.unavailable("not probed", capturedAtMs),
                thermalHeadroomApiSupported = CapabilityReading.unavailable("not probed", capturedAtMs)
            )
        )
    }
}

/**
 * Transient, per-Lens workload evidence. Built from the existing Phase0 telemetry hub, governor
 * plan epoch and tracker telemetry; it is not a second telemetry system and is never persisted in
 * the stable capability cache.
 */
data class TransientWorkloadEvidence(
    val observedAtMs: Long,
    val lensEpochId: Long?,
    val telemetryEpochId: Long,
    val packageId: String?,
    val thermalStatus: CapabilityReading<Int>,
    val memoryPressured: CapabilityReading<Boolean>,
    val bottleneck: Bottleneck,
    val bottleneckEvidence: String,
    val frameTimeP50Ms: CapabilityReading<Float>,
    val frameTimeP95Ms: CapabilityReading<Float>,
    val frameTimeP99Ms: CapabilityReading<Float>,
    val gpuFrameP50Ms: CapabilityReading<Float>,
    val gpuFrameP95Ms: CapabilityReading<Float>,
    val resultAgeP50Ms: CapabilityReading<Float>,
    val resultAgeP95Ms: CapabilityReading<Float>,
    val conversionP95Ms: CapabilityReading<Float>,
    val inferenceP95Ms: CapabilityReading<Float>,
    val presentWaitP95Ms: CapabilityReading<Float>,
    val bufferAcquireP95Ms: CapabilityReading<Float>,
    val displayCadenceMs: CapabilityReading<Float>,
    val thermalHeadroom: CapabilityReading<Float>,
    val residentRamMb: CapabilityReading<Float>,
    val engineOwnedGpuBytes: CapabilityReading<Long>,
    val cameraArrivalRateHz: CapabilityReading<Float>,
    val measuredTrackerRateHz: CapabilityReading<Float>,
    val targetTrackerCadenceHz: CapabilityReading<Int>
)
