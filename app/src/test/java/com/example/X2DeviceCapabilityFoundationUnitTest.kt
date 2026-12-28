package com.example

import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.CapabilityProbe
import com.example.engine.capability.CapabilityReading
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.DeviceCapabilitySnapshotBuilder
import com.example.engine.capability.DeviceCapabilityStore
import com.example.engine.capability.DeviceIntelligence
import com.example.engine.capability.GpuCapabilityClass
import com.example.engine.capability.InMemoryCapabilityStorage
import com.example.engine.capability.ProbeInputs
import com.example.engine.debug.FrameTracing
import com.example.engine.debug.GpuTimerBackend
import com.example.engine.debug.MetricAvailability
import com.example.engine.debug.Phase0Telemetry
import com.example.engine.debug.ProcessMemoryBackend
import com.example.engine.debug.TraceSink
import com.example.engine.debug.TrackerTelemetry
import com.example.engine.debug.VmstatSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * XACA X2 — device capability foundation.
 *
 * Pins the contract without touching runtime policy: provenance is explicit, unknown stays unknown,
 * the stable cache is version-invalidated, and transient evidence is correlated from existing
 * Phase0/governor/tracker state rather than a second telemetry system.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X2DeviceCapabilityFoundationUnitTest {

    @Test
    fun readingFactoriesNeverTurnUnavailableIntoAValue() {
        val measured = CapabilityReading.measured(42, "test")
        val estimated = CapabilityReading.estimated(3.5f, "test")
        val unavailable = CapabilityReading.unavailable<Int>("test")
        val missing = CapabilityReading.of<Int>(null, MetricAvailability.MEASURED, "test")

        assertEquals(MetricAvailability.MEASURED, measured.availability)
        assertEquals(42, measured.valueOrNull)
        assertEquals(MetricAvailability.ESTIMATED, estimated.availability)
        assertEquals(3.5f, estimated.valueOrNull)
        assertEquals(MetricAvailability.UNAVAILABLE, unavailable.availability)
        assertNull(unavailable.valueOrNull)
        assertFalse(unavailable.isAvailable)
        assertEquals(MetricAvailability.UNAVAILABLE, missing.availability)
        assertNull(missing.valueOrNull)
    }

    @Test
    fun unknownSnapshotHasNoFabricatedValues() {
        val keys = keys()
        val snapshot = DeviceCapabilitySnapshot.unknown(keys, 123L)

        assertEquals(DeviceCapabilitySnapshot.CURRENT_SCHEMA_VERSION, snapshot.schemaVersion)
        assertFalse(snapshot.graphics.renderer.isAvailable)
        assertFalse(snapshot.graphics.gpuClass.isAvailable)
        assertFalse(snapshot.compute.cpuCoreCount.isAvailable)
        assertFalse(snapshot.compute.entryDeviceClass.isAvailable)
        assertFalse(snapshot.memory.totalRamBytes.isAvailable)
        assertFalse(snapshot.cameraDisplay.displayMaxRefreshHz.isAvailable)
        assertFalse(snapshot.thermal.thermalStatusApiSupported.isAvailable)
        assertNull(snapshot.graphics.gpuClass.valueOrNull)
        assertNull(snapshot.compute.entryDeviceClass.valueOrNull)
    }

    @Test
    fun probeBuildsMeasuredEstimatedAndUnavailableProvenance() {
        val keys = keys()
        val snapshot = DeviceCapabilitySnapshotBuilder.build(
            inputs = ProbeInputs(
                renderer = "Adreno (TM) 610",
                vendor = "Qualcomm",
                cpuCoreCount = 8,
                totalRamBytes = 3_648_552_960L,
                lowRamDevice = false,
                memoryClassMb = 256,
                hasCamera = true,
                displayMaxRefreshHz = 60f,
                requiredGlEsVersion = "3.0",
                thermalStatusApiSupported = true,
                thermalHeadroomApiSupported = true
            ),
            keys = keys,
            nowMs = 1_000L
        )

        assertEquals(MetricAvailability.MEASURED, snapshot.graphics.renderer.availability)
        assertEquals("Adreno (TM) 610", snapshot.graphics.renderer.valueOrNull)
        assertEquals(MetricAvailability.ESTIMATED, snapshot.graphics.gpuClass.availability)
        assertEquals(GpuCapabilityClass.ENTRY, snapshot.graphics.gpuClass.valueOrNull)
        assertEquals(MetricAvailability.MEASURED, snapshot.compute.cpuCoreCount.availability)
        assertEquals(8, snapshot.compute.cpuCoreCount.valueOrNull)
        assertEquals(MetricAvailability.ESTIMATED, snapshot.compute.entryDeviceClass.availability)
        assertEquals(true, snapshot.compute.entryDeviceClass.valueOrNull)
        assertEquals(MetricAvailability.MEASURED, snapshot.memory.totalRamBytes.availability)
        assertEquals(3_648_552_960L, snapshot.memory.totalRamBytes.valueOrNull)
        assertEquals(MetricAvailability.UNAVAILABLE, snapshot.compute.inferenceDelegate.availability)
        assertNull(snapshot.compute.inferenceDelegate.valueOrNull)
        assertEquals(MetricAvailability.MEASURED, snapshot.cameraDisplay.displayMaxRefreshHz.availability)
        assertEquals(60f, snapshot.cameraDisplay.displayMaxRefreshHz.valueOrNull)
    }

    @Test
    fun missingProbeSignalsStayUnavailableRatherThanFalseOrZero() {
        val snapshot = DeviceCapabilitySnapshotBuilder.build(
            inputs = ProbeInputs(renderer = null, cpuCoreCount = 4),
            keys = keys(),
            nowMs = 2_000L
        )

        assertEquals(MetricAvailability.UNAVAILABLE, snapshot.graphics.gpuClass.availability)
        assertNull(snapshot.graphics.gpuClass.valueOrNull)
        assertEquals(MetricAvailability.UNAVAILABLE, snapshot.compute.entryDeviceClass.availability)
        assertNull(snapshot.compute.entryDeviceClass.valueOrNull)
        assertEquals(MetricAvailability.UNAVAILABLE, snapshot.memory.totalRamBytes.availability)
        assertNull(snapshot.memory.totalRamBytes.valueOrNull)
        assertEquals(MetricAvailability.UNAVAILABLE, snapshot.compute.lowRamDevice.availability)
        assertNull(snapshot.compute.lowRamDevice.valueOrNull)
    }

    @Test
    fun stableCacheRoundTripsAndInvalidatesOnVersionOrRendererChange() {
        val storage = InMemoryCapabilityStorage()
        val keys = keys()
        val store = DeviceCapabilityStore(storage, keys)
        val snapshot = DeviceCapabilitySnapshotBuilder.build(
            inputs = ProbeInputs(
                renderer = "Adreno (TM) 610",
                vendor = "Qualcomm",
                cpuCoreCount = 8,
                totalRamBytes = 3_648_552_960L,
                lowRamDevice = false
            ),
            keys = keys.copy(glRenderer = "Adreno (TM) 610", glVendor = "Qualcomm"),
            nowMs = 3_000L
        )
        store.save(snapshot)

        assertNotNull("same stable keys must hit the cache", DeviceCapabilityStore(storage, keys).loadOrNull())
        assertNotNull(
            "unknown GL key is a wildcard before the GL probe",
            DeviceCapabilityStore(storage, keys.copy(glRenderer = null, glVendor = null)).loadOrNull()
        )
        assertNull(
            "OS version change must invalidate",
            DeviceCapabilityStore(storage, keys.copy(osSdkInt = keys.osSdkInt + 1)).loadOrNull()
        )
        assertNull("invalidated cache is cleared", storage.json)
    }

    @Test
    fun malformedCacheIsClearedInsteadOfCrashing() {
        val storage = InMemoryCapabilityStorage("{not valid json")
        val store = DeviceCapabilityStore(storage, keys())

        assertNull(store.loadOrNull())
        assertNull(storage.json)
    }

    @Test
    fun glContextUpdatesStableSnapshotAndPersistsRenderer() {
        val storage = InMemoryCapabilityStorage()
        val keys = keys()
        val store = DeviceCapabilityStore(storage, keys)
        val probe = CapabilityProbe { currentKeys, nowMs ->
            DeviceCapabilitySnapshot.unknown(currentKeys, nowMs)
        }
        val intelligence = DeviceIntelligence(probe = probe, store = store, clock = { 4_000L })

        val snapshot = intelligence.onGlContext("Adreno (TM) 610", "Qualcomm")

        assertEquals("Adreno (TM) 610", snapshot.graphics.renderer.valueOrNull)
        assertEquals(MetricAvailability.MEASURED, snapshot.graphics.renderer.availability)
        assertEquals(GpuCapabilityClass.ENTRY, snapshot.graphics.gpuClass.valueOrNull)
        assertEquals("Adreno (TM) 610", snapshot.compatibilityKeys.glRenderer)
        assertEquals(snapshot, intelligence.stableSnapshot)
        assertNotNull("GL context snapshot is persisted", storage.json)
    }

    @Test
    fun transientEvidenceCorrelatesExistingTelemetryWithoutDuplicateWindows() {
        val storage = InMemoryCapabilityStorage()
        val probe = CapabilityProbe { currentKeys, nowMs ->
            DeviceCapabilitySnapshot.unknown(currentKeys, nowMs)
        }
        val intelligence = DeviceIntelligence(
            probe = probe,
            store = DeviceCapabilityStore(storage, keys()),
            clock = { 2_000L }
        )
        val telemetry = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(supported = false),
            memoryBackend = FakeMemoryBackend(),
            tracing = FrameTracing(NoopTraceSink()),
            appPackage = "test",
            cpuCores = 8,
            isLoggingEnabled = false
        )
        telemetry.beginEpoch("beauty", nowNs = 0L)
        telemetry.onFrameStart(0L)
        telemetry.onFrameEnd(
            frameIntervalMs = 16.6f,
            cpuFrameMs = 5f,
            vsyncTimestampNs = 16_666_667L,
            thermalStatus = 0,
            memoryPressured = false,
            trackerAgeMs = 42f,
            bufferAcquireMs = 2f,
            nowNs = 1_000_000_000L,
            presentWaitMs = 1.5f,
            conversionMs = 4f,
            inferenceMs = 12f
        )
        val tracker = TrackerTelemetry(
            targetCadenceHz = 30,
            measuredTrackerRateHz = 14.5f,
            cameraArrivalRateHz = 29.8f,
            providerCadenceDeferredCount = 1,
            framesSkippedBeforeConversionCount = 2,
            sessionCadenceThrottledCount = 3,
            framesDroppedCount = 0,
            inferenceInFlight = false
        )

        val evidence = intelligence.captureTransient(
            telemetry = telemetry,
            governor = null,
            trackerTelemetry = tracker,
            nowMs = 2_000L
        )

        assertEquals(1L, evidence.telemetryEpochId)
        assertEquals("beauty", evidence.packageId)
        assertNull("no governor plan means no lens epoch", evidence.lensEpochId)
        assertEquals(42f, evidence.resultAgeP95Ms.valueOrNull)
        assertEquals(MetricAvailability.MEASURED, evidence.resultAgeP95Ms.availability)
        assertEquals(MetricAvailability.UNAVAILABLE, evidence.gpuFrameP95Ms.availability)
        assertNull(evidence.gpuFrameP95Ms.valueOrNull)
        assertEquals(29.8f, evidence.cameraArrivalRateHz.valueOrNull)
        assertEquals(14.5f, evidence.measuredTrackerRateHz.valueOrNull)
        assertEquals(30, evidence.targetTrackerCadenceHz.valueOrNull)
        assertEquals(MetricAvailability.UNAVAILABLE, evidence.memoryPressured.availability)
        assertNotNull(evidence.bottleneckEvidence)
    }

    private fun keys(): CapabilityCompatibilityKeys = CapabilityCompatibilityKeys(
        engineVersion = "test-engine",
        packageSchemaVersion = DeviceCapabilitySnapshot.CURRENT_PACKAGE_SCHEMA_VERSION,
        modelVersion = "test-model",
        topologyId = "test-topology",
        osSdkInt = 33,
        glRenderer = null,
        glVendor = null,
        deviceModel = "test-device",
        socModel = "test-soc",
        appVersionCode = 1
    )

    private class NoopTraceSink : TraceSink {
        override fun isEnabled(): Boolean = false
        override fun beginSection(name: String) = Unit
        override fun endSection() = Unit
    }

    private class FakeGpuBackend(private val supported: Boolean) : GpuTimerBackend {
        override fun isSupported(): Boolean = supported
        override fun genQuery(): Int = 0
        override fun deleteQuery(queryId: Int) = Unit
        override fun beginQuery(queryId: Int) = Unit
        override fun endQuery(queryId: Int) = Unit
        override fun isResultAvailable(queryId: Int): Boolean = false
        override fun resultNs(queryId: Int): Long = -1L
        override fun isDisjoint(): Boolean = false
    }

    private class FakeMemoryBackend : ProcessMemoryBackend {
        override fun totalPssKb(): Long = 900_000L
        override fun javaHeapBytes(): Long = 12_000_000L
        override fun nativeHeapBytes(): Long = 3_000_000L
        override fun readVmstat(): VmstatSnapshot? = VmstatSnapshot(0L, 0L)
    }
}
