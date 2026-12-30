package com.example.engine.capability

import android.content.Context
import com.example.engine.debug.MetricAvailability
import com.example.engine.debug.Phase0Telemetry
import com.example.engine.debug.TrackerTelemetry
import com.example.engine.governor.PerformanceGovernor

/**
 * X2 coordinator for stable capability and transient workload evidence.
 *
 * The stable snapshot is cached and version-invalidated; the transient evidence is built only by
 * reading existing Phase0 telemetry/governor state and is never persisted here. No method changes
 * governor state, tiers, tracking cadence, analysis size, rendering, or package schema.
 */
class DeviceIntelligence(
    private val probe: CapabilityProbe,
    private val store: DeviceCapabilityStore,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    constructor(context: Context) : this(
        probe = AndroidCapabilityProbe(context),
        store = DeviceCapabilityStore(
            storage = SharedPreferencesCapabilityStorage(context),
            initialKeys = AndroidCapabilityKeys.current(context)
        )
    )

    @Volatile
    var stableSnapshot: DeviceCapabilitySnapshot = loadOrProbe()
        private set

    fun refreshStable(): DeviceCapabilitySnapshot {
        val cached = store.loadOrNull()
        val next = cached ?: safeProbe()
        stableSnapshot = next
        if (cached == null) store.save(next)
        return next
    }

    /**
     * Called on the GL thread when the renderer/vendor strings become available. The GL keys are
     * added to the stable compatibility keys; a changed renderer invalidates the cached snapshot.
     */
    @Synchronized
    fun onGlContext(renderer: String?, vendor: String?): DeviceCapabilitySnapshot {
        val now = clock()
        val nextKeys = store.currentKeys.copy(
            glRenderer = renderer?.takeIf { it.isNotBlank() } ?: store.currentKeys.glRenderer,
            glVendor = vendor?.takeIf { it.isNotBlank() } ?: store.currentKeys.glVendor
        )
        store.updateKeys(nextKeys)
        val base = store.loadOrNull() ?: safeProbe(nextKeys, now)
        val next = base.copy(
            capturedAtMs = now,
            compatibilityKeys = nextKeys,
            graphics = base.graphics.copy(
                renderer = renderer?.takeIf { it.isNotBlank() }?.let {
                    CapabilityReading.measured(it, "GL_RENDERER", now)
                } ?: base.graphics.renderer,
                vendor = vendor?.takeIf { it.isNotBlank() }?.let {
                    CapabilityReading.measured(it, "GL_VENDOR", now)
                } ?: base.graphics.vendor,
                gpuClass = if (!renderer.isNullOrBlank()) {
                    DeviceCapabilitySnapshotBuilder.classifyGpu(renderer, vendor, now)
                } else {
                    base.graphics.gpuClass
                }
            )
        )
        store.save(next)
        stableSnapshot = next
        return next
    }

    /**
     * Correlates existing telemetry with the active [RuntimeExecutionSnapshot] / lens epoch. No new
     * rolling window or logging path is created: every value is read from [Phase0Telemetry], the
     * governor, or [TrackerTelemetry], and missing values stay UNAVAILABLE.
     */
    fun captureTransient(
        telemetry: Phase0Telemetry,
        governor: PerformanceGovernor? = null,
        trackerTelemetry: TrackerTelemetry? = null,
        nowMs: Long = clock(),
        activeSnapshot: RuntimeExecutionSnapshot? = null
    ): TransientWorkloadEvidence {
        val availability = telemetry.availabilityReport().toMap()
        val tracker = trackerTelemetry
        return TransientWorkloadEvidence(
            observedAtMs = nowMs,
            lensEpochId = activeSnapshot?.epoch,
            telemetryEpochId = telemetry.epochId,
            packageId = activeSnapshot?.packageId ?: telemetry.epochPackage,
            thermalStatus = if (telemetry.frameCount > 0L) {
                CapabilityReading.measured(
                    telemetry.lastThermalStatus,
                    "Phase0Telemetry.lastThermalStatus",
                    nowMs
                )
            } else {
                CapabilityReading.unavailable("no frame recorded", nowMs)
            },
            memoryPressured = governor?.let {
                CapabilityReading.measured(it.isMemoryPressured, "PerformanceGovernor.isMemoryPressured", nowMs)
            } ?: CapabilityReading.unavailable("governor not wired", nowMs),
            bottleneck = telemetry.attributor.current,
            bottleneckEvidence = telemetry.attributor.evidence,
            frameTimeP50Ms = floatReading(
                telemetry.pacing.frameIntervalP50(),
                MetricAvailability.MEASURED,
                "FramePacingMonitor.frameIntervalP50",
                nowMs
            ),
            frameTimeP95Ms = floatReading(
                telemetry.pacing.frameIntervalP95(),
                MetricAvailability.MEASURED,
                "FramePacingMonitor.frameIntervalP95",
                nowMs
            ),
            frameTimeP99Ms = floatReading(
                telemetry.pacing.frameIntervalP99(),
                MetricAvailability.MEASURED,
                "FramePacingMonitor.frameIntervalP99",
                nowMs
            ),
            gpuFrameP50Ms = floatReading(
                telemetry.gpu.gpuFrameMsP50(),
                availability["gpuFrameMs"] ?: MetricAvailability.UNAVAILABLE,
                "GpuFrameTimer.gpuFrameMsP50",
                nowMs
            ),
            gpuFrameP95Ms = floatReading(
                telemetry.gpu.gpuFrameMsP95(),
                availability["gpuFrameMs"] ?: MetricAvailability.UNAVAILABLE,
                "GpuFrameTimer.gpuFrameMsP95",
                nowMs
            ),
            resultAgeP50Ms = floatReading(
                telemetry.resultAgeMsP50(),
                availability["resultAgeMs"] ?: MetricAvailability.UNAVAILABLE,
                "Phase0Telemetry.resultAgeMsP50",
                nowMs
            ),
            resultAgeP95Ms = floatReading(
                telemetry.resultAgeMsP95(),
                availability["resultAgeMs"] ?: MetricAvailability.UNAVAILABLE,
                "Phase0Telemetry.resultAgeMsP95",
                nowMs
            ),
            conversionP95Ms = floatReading(
                telemetry.conversionMsP95(),
                availability["conversionMs"] ?: MetricAvailability.UNAVAILABLE,
                "Phase0Telemetry.conversionMsP95",
                nowMs
            ),
            inferenceP95Ms = floatReading(
                telemetry.inferenceMsP95(),
                availability["inferenceMs"] ?: MetricAvailability.UNAVAILABLE,
                "Phase0Telemetry.inferenceMsP95",
                nowMs
            ),
            presentWaitP95Ms = floatReading(
                telemetry.presentWaitMsP95(),
                availability["presentWaitMs"] ?: MetricAvailability.UNAVAILABLE,
                "Phase0Telemetry.presentWaitMsP95",
                nowMs
            ),
            bufferAcquireP95Ms = floatReading(
                telemetry.bufferAcquireMsP95(),
                availability["bufferAcquireMs"] ?: MetricAvailability.UNAVAILABLE,
                "Phase0Telemetry.bufferAcquireMsP95",
                nowMs
            ),
            displayCadenceMs = floatReading(
                telemetry.pacing.cadenceMs,
                availability["displayCadence"] ?: MetricAvailability.UNAVAILABLE,
                "FramePacingMonitor.cadenceMs",
                nowMs
            ),
            thermalHeadroom = floatReading(
                telemetry.lastThermalHeadroom,
                availability["thermalHeadroom"] ?: MetricAvailability.UNAVAILABLE,
                "Phase0Telemetry.lastThermalHeadroom",
                nowMs
            ),
            residentRamMb = floatReading(
                telemetry.memory.residentRamMb,
                availability["residentRamMb"] ?: MetricAvailability.UNAVAILABLE,
                "ProcessMemorySampler.residentRamMb",
                nowMs
            ),
            engineOwnedGpuBytes = if (
                availability["engineOwnedGpuBytes"] == MetricAvailability.UNAVAILABLE
            ) {
                CapabilityReading.unavailable("engineOwnedGpuBytes unavailable", nowMs)
            } else {
                CapabilityReading.of(
                    telemetry.memory.engineOwnedGpuBytes,
                    availability["engineOwnedGpuBytes"] ?: MetricAvailability.ESTIMATED,
                    "ProcessMemorySampler.engineOwnedGpuBytes",
                    nowMs
                )
            },
            cameraArrivalRateHz = tracker?.let {
                floatReading(it.cameraArrivalRateHz, MetricAvailability.MEASURED, "TrackerTelemetry.cameraArrivalRateHz", nowMs)
            } ?: CapabilityReading.unavailable("tracker telemetry not wired", nowMs),
            measuredTrackerRateHz = tracker?.let {
                floatReading(it.measuredTrackerRateHz, MetricAvailability.MEASURED, "TrackerTelemetry.measuredTrackerRateHz", nowMs)
            } ?: CapabilityReading.unavailable("tracker telemetry not wired", nowMs),
            targetTrackerCadenceHz = tracker?.let {
                CapabilityReading.measured(it.targetCadenceHz, "TrackerTelemetry.targetCadenceHz", nowMs)
            } ?: CapabilityReading.unavailable("tracker telemetry not wired", nowMs)
        )
    }

    private fun loadOrProbe(): DeviceCapabilitySnapshot =
        store.loadOrNull() ?: safeProbe().also { store.save(it) }

    private fun safeProbe(
        keys: CapabilityCompatibilityKeys = store.currentKeys,
        nowMs: Long = clock()
    ): DeviceCapabilitySnapshot = try {
        probe.capture(keys, nowMs)
    } catch (_: Throwable) {
        DeviceCapabilitySnapshot.unknown(keys, nowMs)
    }

    private fun floatReading(
        value: Float,
        availability: MetricAvailability,
        source: String,
        nowMs: Long
    ): CapabilityReading<Float> =
        if (!value.isFinite() || availability == MetricAvailability.UNAVAILABLE) {
            CapabilityReading.unavailable(source, nowMs)
        } else {
            CapabilityReading.of(value, availability, source, nowMs)
        }
}
