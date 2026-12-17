package com.example

import com.example.engine.render.GlResourceOwner
import com.example.engine.render.TransparentOverlayCompositionSurface
import com.example.engine.render.XelvicGlSurfaceView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * BUG-01 lifecycle regression: GL-thread ownership must distinguish "unbound" from "this is the
 * bound GL thread", and surface destruction must invalidate old-context handles without issuing GL
 * calls. Both are headless; no EGL context is created.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase3Bug01LifecycleUnitTest {

    @Test
    fun unboundOwnershipIsNotTheSameAsCurrentGlThreadOwnership() {
        val owner = GlResourceOwner()

        // Compatibility predicate: unbound is tolerated for diagnostics/headless call sites.
        assertTrue(owner.isBoundGlThread())
        // Exact predicate: unbound must never authorize GL work on the calling thread.
        assertFalse(owner.isCurrentThreadTheBoundGlThread())

        owner.bindGlThread()
        assertTrue(owner.isBoundGlThread())
        assertTrue(owner.isCurrentThreadTheBoundGlThread())
    }

    @Test
    fun aForeignThreadIsNeverTheBoundGlThread() {
        val owner = GlResourceOwner()
        val mainId = Thread.currentThread().id
        assertTrue(owner.bindGlThread(mainId))

        var foreignExact = true
        var foreignSticky = true
        val foreign = Thread {
            foreignExact = owner.isCurrentThreadTheBoundGlThread()
            foreignSticky = owner.bindGlThread()
        }
        foreign.start()
        foreign.join()

        assertFalse("a non-bound thread must not claim GL ownership", foreignExact)
        assertFalse("the sticky bind must refuse the foreign thread", foreignSticky)
        assertEquals("ownership stays with the original thread", mainId, owner.glThreadId)
    }

    @Test
    fun onStopDoesNotBindTheLifecycleThreadAsGlThread() {
        val context = RuntimeEnvironment.getApplication()
        val view = XelvicGlSurfaceView(context)
        val owner = view.renderGraph.resourceOwner
        val lifecycleThreadId = Thread.currentThread().id

        assertFalse(owner.isCurrentThreadTheBoundGlThread())
        view.onStop()

        assertNotEquals(
            "onStop must queue GL release, never bind the lifecycle thread",
            lifecycleThreadId,
            owner.glThreadId
        )
    }

    @Test
    fun surfaceDestructionInvalidatesHandlesAndRecreatesOnce() {
        val surface = TransparentOverlayCompositionSurface()
        val graph = surface.renderGraph

        surface.onSurfaceCreated(1080, 1920)
        assertTrue(surface.areGlResourcesAllocated)
        assertTrue(graph.areGlResourcesAllocated)
        val generationBefore = graph.resourceOwner.contextGeneration
        val createsBefore = surface.glCreateCount
        val recoveriesBefore = surface.contextLossRecoveryCount

        surface.onSurfaceDestroyed()
        assertFalse("the surface must not claim live GL resources", surface.areGlResourcesAllocated)
        assertFalse("the render graph must not keep old-context handles valid", graph.areGlResourcesAllocated)
        assertEquals(-1, graph.allocatedContextGeneration)

        surface.onSurfaceCreated(1080, 1920)
        assertTrue(graph.areGlResourcesAllocated)
        assertEquals(
            "surface recreation must advance the context generation once",
            generationBefore + 1,
            graph.resourceOwner.contextGeneration
        )
        assertEquals("resources must be restored exactly once", createsBefore + 1, surface.glCreateCount)
        assertEquals(
            "the recreate must be treated as context-loss recovery",
            recoveriesBefore + 1,
            surface.contextLossRecoveryCount
        )
    }
}
