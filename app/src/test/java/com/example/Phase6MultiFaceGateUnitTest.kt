package com.example

import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.perception.FaceIdentityTracker
import com.example.engine.perception.MultiFaceSupport
import com.example.engine.perception.ProviderConfig
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.scene.AnchorResolver
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.CompiledLighting
import com.example.engine.scene.PropertySlots
import com.example.engine.scene.SignalBus
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import com.example.engine.signal.MultiFaceSignalChain
import com.example.engine.signal.SignalPipeline
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase 6 — shared-effect multi-face instancing.
 *
 * One `CompiledEffect` definition is shared by every face; signals, property slots, behaviors and
 * scene evaluation are per-face. These tests cover the data contract, identity tracker and runtime
 * isolation without requiring a GL context.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase6MultiFaceGateUnitTest {

    @Test
    fun testMultiFaceIsEnabledForTwoSharedInstances() {
        assertTrue(MultiFaceSupport.ENABLED)
        assertEquals(2, MultiFaceSupport.MAX_SUPPORTED_FACES)
        assertEquals(2, MultiFaceSupport.effectiveMaxFaces(2))
        assertEquals(2, MultiFaceSupport.effectiveMaxFaces(10))
        assertEquals(1, MultiFaceSupport.effectiveMaxFaces(1))
        assertEquals(1, MultiFaceSupport.effectiveMaxFaces(0))
        assertEquals(1, MultiFaceSupport.effectiveMaxFaces(-3))
        assertTrue(MultiFaceSupport.DEFERRED_REASON.isNotBlank())
    }

    @Test
    fun testProviderConfigStillDefaultsToSingleFace() {
        assertEquals(1, ProviderConfig().maxFaces)
        assertEquals(2, ProviderConfig(maxFaces = 2).maxFaces)
    }

    @Test
    fun testSnapshotAndStateCarryFaceIndex() {
        val snapshot = FaceGeometrySnapshot.create(
            timestampNs = 1_000L,
            imageWidth = 640,
            imageHeight = 480,
            rotationDegrees = 0,
            isFrontCamera = true,
            isTracking = true,
            landmarks = null,
            rawPoseMatrix = null,
            blendshapes = emptyMap(),
            modelSha256 = "model",
            faceIndex = 1
        )
        assertEquals(1, snapshot.faceIndex)
        assertEquals(1, FaceGeometrySnapshot.noFace(faceIndex = 1).faceIndex)
        assertEquals(1, FaceState(faceIndex = 1).faceIndex)
    }

    @Test
    fun testIdentityTrackerKeepsSlotsAcrossReorderedDetections() {
        val tracker = FaceIdentityTracker(maxFaces = 2, retentionNs = 1_000_000_000L)
        val left = FaceIdentityTracker.Detection(0.3f, 0.5f, 0.2f)
        val right = FaceIdentityTracker.Detection(0.7f, 0.5f, 0.2f)

        val first = tracker.assign(listOf(left, right), 1_000_000_000L)
        assertArrayEquals(intArrayOf(0, 1), first.faceIndices)

        // MediaPipe can return the same two faces in the opposite order; identity must not swap.
        val reversed = tracker.assign(listOf(right, left), 1_100_000_000L)
        assertArrayEquals(intArrayOf(1, 0), reversed.faceIndices)

        // One face disappears: its slot is reported stale so the pipeline can fade it.
        val missing = tracker.assign(listOf(left), 1_200_000_000L)
        assertArrayEquals(intArrayOf(0), missing.faceIndices)
        assertArrayEquals(intArrayOf(1), missing.staleSlots)
    }

    @Test
    fun testRuntimeInstanceSharesStaticDataAndIsolatesMutableState() {
        val effect = CompiledEffect(
            packageId = "phase6.test",
            packageName = "Phase 6 Test",
            schemaVersion = "1.0",
            nodes = emptyList(),
            materials = emptyMap(),
            assets = emptyMap(),
            lighting = CompiledLighting(),
            signalBus = SignalBus(
                totalSlots = 1,
                derivedSignals = emptyList(),
                slotIndexMap = mapOf("test.signal" to 0)
            ),
            behaviorRunner = BehaviorRunner(emptyList(), emptyList(), emptyList(), emptyList(), 1),
            anchorResolver = AnchorResolver(),
            propertySlots = PropertySlots(nodeCount = 1)
        )

        val instance = effect.newRuntimeInstance()

        // Static compiled data is shared by reference.
        assertSame(effect.nodes, instance.nodes)
        assertSame(effect.materials, instance.materials)
        assertSame(effect.assets, instance.assets)
        assertSame(effect.passGraph, instance.passGraph)
        assertSame(effect.anchorResolver, instance.anchorResolver)

        // Mutable runtime state is independent.
        assertNotSame(effect.signalBus, instance.signalBus)
        assertNotSame(effect.behaviorRunner, instance.behaviorRunner)
        assertNotSame(effect.propertySlots, instance.propertySlots)
        instance.signalBus.setSlot("test.signal", 0.75f)
        instance.propertySlots.position[0] = 4f
        assertEquals(0f, effect.signalBus.getSlot("test.signal"), 0f)
        assertEquals(0f, effect.propertySlots.position[0], 0f)
        assertEquals(0.75f, instance.signalBus.getSlot("test.signal"), 0f)
        assertEquals(4f, instance.propertySlots.position[0], 0f)
    }

    @Test
    fun testMultiFaceChainProducesIndependentPerFaceStates() {
        val primary = SignalPipeline()
        val chain = MultiFaceSignalChain(primary = primary, maxFaces = 2)
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        fun snapshot(faceIndex: Int) = FaceGeometrySnapshot.create(
            timestampNs = 2_000_000_000L,
            imageWidth = 640,
            imageHeight = 480,
            rotationDegrees = 0,
            isFrontCamera = true,
            isTracking = true,
            landmarks = null,
            rawPoseMatrix = identity,
            blendshapes = emptyMap(),
            modelSha256 = FaceGeometrySnapshot.EXPECTED_MODEL_SHA256,
            faceIndex = faceIndex
        )

        chain.processSnapshots(listOf(snapshot(0), snapshot(1)), nowNs = 2_000_000_000L)
        val states = chain.consumeLatestPredictedStates(
            renderElapsedNs = 2_000_000_000L,
            predictionEnabled = false
        )

        assertEquals(2, states.size)
        assertEquals(0, states[0].faceIndex)
        assertEquals(1, states[1].faceIndex)
        assertNotSame(states[0], states[1])
        assertSame(primary, chain.pipelineFor(0))
        assertFalse(chain.pipelineFor(1) === primary)
        assertTrue(states[0].lifecycle != FaceLifecycle.State.NO_FACE)
        assertTrue(states[1].lifecycle != FaceLifecycle.State.NO_FACE)
    }

    @Test
    fun testSingleFaceFastPathSkipsSecondaryPipelineAndList() {
        val primary = SignalPipeline()
        val chain = MultiFaceSignalChain(primary = primary, maxFaces = 2)
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val snapshot = FaceGeometrySnapshot.create(
            timestampNs = 3_000_000_000L,
            imageWidth = 640,
            imageHeight = 480,
            rotationDegrees = 0,
            isFrontCamera = true,
            isTracking = true,
            landmarks = null,
            rawPoseMatrix = identity,
            blendshapes = emptyMap(),
            modelSha256 = FaceGeometrySnapshot.EXPECTED_MODEL_SHA256,
            faceIndex = 0
        )

        chain.processSingleSnapshot(snapshot, nowNs = 3_000_000_000L)
        assertFalse("Secondary slot must stay idle on the single-face path", chain.hasActiveSecondaryFace())
        val primaryState = chain.consumeLatestPrimaryState(
            renderElapsedNs = 3_000_000_000L,
            predictionEnabled = false
        )
        assertEquals(0, primaryState.faceIndex)
        assertTrue(primaryState.lifecycle != FaceLifecycle.State.NO_FACE)
        assertSame(primary, chain.pipelineFor(0))
    }

    @Test
    fun testMultiFaceCapabilitiesAreAdvertised() {
        val supported = CapabilityRegistry.getAllSupportedFeatures()
        assertTrue("runtime.multiFace@1" in supported)
        assertTrue("runtime.faceIndex@1" in supported)
        assertTrue("node.group@1" in supported)
    }
}
