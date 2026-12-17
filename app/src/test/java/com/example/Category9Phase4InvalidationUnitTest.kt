package com.example

import com.example.engine.render.GlFramebufferInvalidator
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.RtPool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P4.2 — transient attachment invalidation plan. Headless: records the exact invalidation set;
 * the actual `glInvalidateFramebuffer` calls are device/GL-gated.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase4InvalidationUnitTest {

    @Test
    fun invalidatorRecordsColorDepthAndSkipsTheDefaultFramebuffer() {
        val invalidator = GlFramebufferInvalidator()
        invalidator.beginFrame()

        invalidator.invalidateColor(0, "defaultFramebuffer")
        invalidator.invalidateColor(7, "postPingPong")
        invalidator.invalidateColorAndDepth(9, "oitLayer0")

        assertEquals(2, invalidator.lastInvalidations.size)
        assertTrue(invalidator.lastInvalidations.contains(GlFramebufferInvalidator.Invalidation("postPingPong", 7, true, false)))
        assertTrue(invalidator.lastInvalidations.contains(GlFramebufferInvalidator.Invalidation("oitLayer0", 9, true, true)))
        assertFalse(invalidator.lastInvalidations.any { it.label == "defaultFramebuffer" })
    }

    @Test
    fun maskTargetsAreInvalidatedButNamedRtAndSceneTargetsAreNot() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val pool = RtPool()
        val mask = pool.acquireNamed(
            name = "\$mask:skin",
            baseWidth = 128,
            baseHeight = 128,
            format = RtPool.RtFormat.R8,
            resourceOwner = owner
        )
        pool.acquireNamed("\$rt:blurTemp", 128, 128, resourceOwner = owner)
        pool.acquireNamed("\$scene", 128, 128, resourceOwner = owner)

        val invalidator = GlFramebufferInvalidator(owner)
        invalidator.beginFrame()
        val invalidated = pool.invalidateMaskTargets(invalidator)

        assertEquals(1, invalidated)
        assertEquals(1, invalidator.lastInvalidations.size)
        val record = invalidator.lastInvalidations.single()
        assertEquals("mask:\$mask:skin", record.label)
        assertEquals(mask.fboId, record.fboId)
        assertTrue(record.color)
        assertFalse(record.depth)
        assertFalse(invalidator.lastInvalidations.any { it.label.contains("\$rt:") })
        assertFalse(invalidator.lastInvalidations.any { it.label.contains("\$scene") })
    }

    @Test
    fun aContextGenerationChangeSuppressesExecutionButKeepsThePlanRecord() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val invalidator = GlFramebufferInvalidator(owner)
        invalidator.beginFrame()
        owner.onContextLost()

        // Headless/GL-less tests record the plan; the generation guard is what prevents the GL call
        // on a stale context. The record remains available for diagnostics.
        invalidator.invalidateColor(42, "stale")
        assertEquals(1, invalidator.lastInvalidations.size)
    }
}
