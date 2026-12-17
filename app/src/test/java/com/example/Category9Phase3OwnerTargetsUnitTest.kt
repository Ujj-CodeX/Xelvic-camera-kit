package com.example

import com.example.engine.render.GlResourceOwner
import com.example.engine.render.OitRenderer
import com.example.engine.render.RenderGraph
import com.example.engine.render.RtMemoryBudget
import com.example.engine.render.SingleSceneCompositionSurface
import com.example.engine.render.TaaRenderer
import com.example.engine.scene.SceneEvaluator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Category 9 Phase 3 (P3.3) — owner-scoped render-target accounting and idle release.
 *
 * Everything here is headless: the renderers' GL allocation paths need an EGL context, so the tests
 * exercise the logical state via the explicit JVM seam and the pure byte model. The production paths
 * still allocate/deallocate through `GlResourceOwner`, and the generation guard is tested against a
 * real `contextGeneration` transition.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase3OwnerTargetsUnitTest {

    @Test
    fun ownerByteModelMatchesTheCategory8AllocationPaths() {
        // TAA: velocity RGBA16F (8) + resolve RGBA8 (4) + 2 x history RGBA16F (16) = 28 B/px.
        assertEquals(
            1080L * 1920L * 28L,
            RtMemoryBudget.taaTargetBytes(1080, 1920)
        )
        // OIT: 4 layers x (RGBA8 colour + D24 depth) = 32 B/px.
        assertEquals(
            1080L * 1920L * 32L,
            RtMemoryBudget.oitTargetBytes(1080, 1920)
        )
        // MSAA: (RGBA8 + D24) per sample; 1x means no multisample target.
        assertEquals(
            1080L * 1920L * 8L * 4L,
            RtMemoryBudget.msaaTargetBytes(1080, 1920, 4)
        )
        assertEquals(0L, RtMemoryBudget.msaaTargetBytes(1080, 1920, 1))
        assertEquals(0L, RtMemoryBudget.taaTargetBytes(0, 1920))
        assertEquals(0L, RtMemoryBudget.oitTargetBytes(1080, -1))
    }

    @Test
    fun taaAccountingIsZeroWhenIdleAndReportsTheModelWhenReady() {
        val taa = TaaRenderer()
        assertEquals("no targets is a valid zero, not unavailable", 0L, taa.estimatedTargetBytes)

        taa.setTargetStateForTest(1080, 1920, ready = true)
        assertEquals(RtMemoryBudget.taaTargetBytes(1080, 1920), taa.estimatedTargetBytes)
    }

    @Test
    fun oitAccountingIsZeroWhenIdleAndReportsTheModelWhenReady() {
        val oit = OitRenderer()
        assertEquals(0L, oit.estimatedTargetBytes)

        oit.setTargetStateForTest(1080, 1920, ready = true)
        assertEquals(RtMemoryBudget.oitTargetBytes(1080, 1920), oit.estimatedTargetBytes)
    }

    @Test
    fun idleTrimReleasesOnlyWhenTheContextGenerationIsUnchanged() {
        val owner = GlResourceOwner()
        val taa = TaaRenderer()
        taa.setTargetStateForTest(1080, 1920, ready = true)
        val expectedBytes = taa.estimatedTargetBytes
        val generation = owner.contextGeneration

        assertEquals(
            "a context loss between request and GL execution must discard the trim",
            0L,
            taa.trimIdleTargets(owner, generation + 1)
        )
        assertTrue("the guard must not free the target", taa.targetsReady)

        assertEquals(expectedBytes, taa.trimIdleTargets(owner, generation))
        assertFalse("a trimmed owner is not ready and will reallocate via ensureTargets", taa.targetsReady)
        assertEquals(0L, taa.estimatedTargetBytes)
    }

    @Test
    fun oitIdleTrimReleasesAndLeavesTheRendererReadyToReactivate() {
        val owner = GlResourceOwner()
        val oit = OitRenderer()
        oit.setTargetStateForTest(1080, 1920, ready = true)
        val expectedBytes = oit.estimatedTargetBytes

        assertEquals(expectedBytes, oit.trimIdleTargets(owner, owner.contextGeneration))
        assertFalse(oit.targetsReady)
        assertEquals(0L, oit.estimatedTargetBytes)

        // Reactivation is the existing `ensureTargets` path; the logical state it starts from is the
        // one asserted here (not ready, zero bytes), so a suspended/trimmed owner is safe to reuse.
        oit.setTargetStateForTest(1080, 1920, ready = true)
        assertEquals(expectedBytes, oit.estimatedTargetBytes)
    }

    @Test
    fun renderGraphAggregatesOwnerBytesAndTrimsBothIdleOwners() {
        val graph = RenderGraph()
        assertEquals(0L, graph.ownerTargetBytes)

        graph.taa.setTargetStateForTest(1080, 1920, ready = true)
        graph.oit.setTargetStateForTest(1080, 1920, ready = true)
        val taaBytes = RtMemoryBudget.taaTargetBytes(1080, 1920)
        val oitBytes = RtMemoryBudget.oitTargetBytes(1080, 1920)
        assertEquals(taaBytes + oitBytes, graph.ownerTargetBytes)

        val generation = graph.resourceOwner.contextGeneration
        assertEquals(
            "a stale generation must release neither owner",
            0L,
            graph.trimIdlePostTargets(generation + 1)
        )
        assertEquals(taaBytes + oitBytes, graph.ownerTargetBytes)

        assertEquals(taaBytes + oitBytes, graph.trimIdlePostTargets(generation))
        assertEquals(0L, graph.ownerTargetBytes)
        assertFalse(graph.taa.targetsReady)
        assertFalse(graph.oit.targetsReady)
    }

    @Test
    fun workloadSuspensionMakesOwnersIdleForTrim() {
        val graph = RenderGraph()
        graph.taa.setTargetStateForTest(1080, 1920, ready = true)
        // No public setter for activity: `onWorkloadSuspended` is the only state transition exposed
        // here, and it makes both owners idle. The active case is covered by rendering's existing
        // `lastTaaActive`/`lastOitActive` gates; this test pins the idle aggregate path.
        graph.onWorkloadSuspended()
        assertFalse(graph.lastTaaActive)
        assertFalse(graph.lastOitActive)
        assertEquals(
            RtMemoryBudget.taaTargetBytes(1080, 1920),
            graph.trimIdlePostTargets(graph.resourceOwner.contextGeneration)
        )
    }

    @Test
    fun msaaAccountingIsScopedToTheSingleSceneSurfaceAndIdleTrimIsSafe() {
        val graph = RenderGraph()
        val surface = SingleSceneCompositionSurface(graph, SceneEvaluator(maxNodes = 64))
        assertEquals(0L, surface.estimatedMsaaBytes)
        assertEquals(0L, surface.trimIdleMsaa(graph.resourceOwner.contextGeneration))
        assertEquals(
            0L,
            surface.trimIdleMsaa(graph.resourceOwner.contextGeneration + 1)
        )
    }
}
