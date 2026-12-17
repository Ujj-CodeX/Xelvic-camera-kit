package com.example.engine.render

import android.opengl.EGL14
import android.opengl.GLES30

/**
 * P4.2: invalidates transient framebuffer attachments after their last read.
 *
 * GLES 3 has no tile load-op API, so the useful "Don't-care" primitive is
 * `glInvalidateFramebuffer`: it tells the driver the contents need not be preserved. The class
 * fails closed off the bound GL thread and after a context-generation change, and records every
 * planned invalidation so the headless suite can assert the plan without an EGL context.
 */
class GlFramebufferInvalidator(
    private val resourceOwner: GlResourceOwner? = null
) {

    data class Invalidation(
        val label: String,
        val fboId: Int,
        val color: Boolean,
        val depth: Boolean
    )

    private val records = ArrayList<Invalidation>(16)
    val lastInvalidations: List<Invalidation>
        get() = records

    private var frameGeneration: Int = -1
    private val prevDrawFbo = IntArray(1)
    private val prevReadFbo = IntArray(1)

    /** Starts a render frame and captures the generation the invalidations belong to. */
    fun beginFrame() {
        records.clear()
        frameGeneration = resourceOwner?.contextGeneration ?: -1
    }

    fun invalidateColor(fboId: Int, label: String) {
        invalidate(Invalidation(label, fboId, color = true, depth = false))
    }

    fun invalidateColorAndDepth(fboId: Int, label: String) {
        invalidate(Invalidation(label, fboId, color = true, depth = true))
    }

    private fun invalidate(record: Invalidation) {
        if (record.fboId == 0) return
        records.add(record)

        val owner = resourceOwner ?: return          // headless: plan recorded, no GL
        if (!owner.isCurrentThreadTheBoundGlThread()) return
        if (owner.contextGeneration != frameGeneration) return
        if (!hasActiveGlContext()) return

        try {
            GLES30.glGetIntegerv(GLES30.GL_DRAW_FRAMEBUFFER_BINDING, prevDrawFbo, 0)
            GLES30.glGetIntegerv(GLES30.GL_READ_FRAMEBUFFER_BINDING, prevReadFbo, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, record.fboId)
            val attachments = ArrayList<Int>(2)
            if (record.color) attachments.add(GLES30.GL_COLOR_ATTACHMENT0)
            if (record.depth) attachments.add(GLES30.GL_DEPTH_ATTACHMENT)
            if (attachments.isNotEmpty()) {
                val arr = attachments.toIntArray()
                GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, arr.size, arr, 0)
            }
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, prevDrawFbo[0])
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, prevReadFbo[0])
        } catch (_: Throwable) {
        }
    }

    private fun hasActiveGlContext(): Boolean = try {
        val ctx = EGL14.eglGetCurrentContext()
        ctx != null && ctx != EGL14.EGL_NO_CONTEXT
    } catch (_: Throwable) {
        false
    }
}
