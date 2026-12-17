package com.example.engine.render

import android.opengl.EGL14
import android.opengl.GLES30

/**
 * RtPool (Flow 2 — Chunk G0):
 *
 * Reusable Render Target Pool managing FBO + texture attachments across `FULL` (1.0),
 * `HALF` (0.5), and `QUARTER` (0.25) resolution scales and formats (`RGBA8`, `R8`).
 *
 * Key guarantees:
 * - Zero per-frame heap or GPU allocations after initial warmup: temporary targets leased via
 *   [acquireTemp] are returned to the free pool at [endFrame] and reused on subsequent frames.
 * - Named render targets (`$rt:<name>`, `$mask:<id>`) leased via [acquireNamed] persist
 *   across frames at their requested resolution and scale until [resize] or [releaseAll].
 * - All GL handles (FBOs, textures, depth renderbuffers) are tracked via [GlResourceOwner].
 * - Safe on headless JVM unit tests where no active EGL context is present (assigns deterministic
 *   virtual handles so pool reuse, scale calculations, and memory budgets can be unit-tested).
 */
class RtPool {

    enum class RtFormat(val bytesPerPixel: Int) {
        RGBA8(4),
        R8(1),
        /** R6: half-float colour for post/RT chains (requires renderable RGBA16F). */
        RGBA16F(8),
        /** R6: half-float two-channel target (e.g. velocity-style buffers). */
        RG16F(4)
    }

    enum class RtScale(val factor: Float) {
        FULL(1.0f),
        HALF(0.5f),
        QUARTER(0.25f);

        companion object {
            fun fromFactor(factor: Float): RtScale {
                return when {
                    factor <= 0.30f -> QUARTER
                    factor <= 0.65f -> HALF
                    else -> FULL
                }
            }
        }
    }

    data class PooledRenderTarget(
        val poolSlotId: Int,
        var name: String,
        val width: Int,
        val height: Int,
        val format: RtFormat,
        val scaleFactor: Float,
        val withDepth: Boolean,
        val fboId: Int,
        val texId: Int,
        val depthRboId: Int,
        val byteSize: Long,
        var inUse: Boolean = true,
        var isNamed: Boolean = false,
        /** R4: sampleable depth texture handle (0 when depth is a renderbuffer or absent). */
        val depthTexId: Int = 0,
        /** R4: depth attachment uses D24S8 and the depth/stencil attachment point. */
        val stencil: Boolean = false
    )

    private val namedTargets = LinkedHashMap<String, PooledRenderTarget>(16)
    private val tempPool = ArrayList<PooledRenderTarget>(16)

    private var nextVirtualHandle: Int = 1000
    private var nextSlotId: Int = 1

    var allocationCount: Int = 0
        private set
    var cacheHitCount: Int = 0
        private set

    val totalAllocatedTargets: Int
        get() = namedTargets.size + tempPool.size

    val totalAllocatedBytes: Long
        get() {
            var sum = 0L
            for (t in namedTargets.values) sum += t.byteSize
            for (t in tempPool) sum += t.byteSize
            return sum
        }

    val activeNamedTargetNames: Set<String>
        get() = namedTargets.keys

    fun computeScaledDimension(baseDim: Int, scaleFactor: Float): Int {
        val clampedScale = scaleFactor.coerceIn(0.125f, 1.0f)
        return (baseDim.coerceAtLeast(1) * clampedScale).toInt().coerceAtLeast(1)
    }

    /**
     * Acquires or reuses a persistent named render target (e.g. `"$rt:blurTemp"`, `"$mask:skin"`, `"$scene"`).
     */
    fun acquireNamed(
        name: String,
        baseWidth: Int,
        baseHeight: Int,
        format: RtFormat = RtFormat.RGBA8,
        scaleFactor: Float = 1.0f,
        withDepth: Boolean = false,
        depthTexture: Boolean = false,
        stencil: Boolean = false,
        resourceOwner: GlResourceOwner? = null
    ): PooledRenderTarget {
        val targetW = computeScaledDimension(baseWidth, scaleFactor)
        val targetH = computeScaledDimension(baseHeight, scaleFactor)
        val normalizedName = normalizeTargetName(name)

        val existing = namedTargets[normalizedName]
        if (existing != null) {
            if (existing.width == targetW &&
                existing.height == targetH &&
                existing.format == format &&
                existing.withDepth == withDepth &&
                (existing.depthTexId != 0) == (withDepth && depthTexture) &&
                existing.stencil == (withDepth && stencil)
            ) {
                existing.inUse = true
                cacheHitCount++
                return existing
            }
            // Dimensions or format changed; destroy old target before reallocating
            deleteTargetGlResources(existing, resourceOwner)
            namedTargets.remove(normalizedName)
        }

        val created = allocateTarget(
            name = normalizedName,
            width = targetW,
            height = targetH,
            format = format,
            scaleFactor = scaleFactor.coerceIn(0.125f, 1.0f),
            withDepth = withDepth,
            depthTexture = depthTexture,
            stencil = stencil,
            isNamed = true,
            resourceOwner = resourceOwner
        )
        namedTargets[normalizedName] = created
        return created
    }

    /**
     * Leases a temporary render target for the current frame. Recycled automatically at [endFrame].
     */
    fun acquireTemp(
        baseWidth: Int,
        baseHeight: Int,
        format: RtFormat = RtFormat.RGBA8,
        scaleFactor: Float = 1.0f,
        withDepth: Boolean = false,
        debugLabel: String = "temp",
        resourceOwner: GlResourceOwner? = null
    ): PooledRenderTarget {
        val targetW = computeScaledDimension(baseWidth, scaleFactor)
        val targetH = computeScaledDimension(baseHeight, scaleFactor)

        for (i in 0 until tempPool.size) {
            val candidate = tempPool[i]
            if (!candidate.inUse &&
                candidate.width == targetW &&
                candidate.height == targetH &&
                candidate.format == format &&
                candidate.withDepth == withDepth
            ) {
                candidate.inUse = true
                candidate.name = debugLabel
                cacheHitCount++
                return candidate
            }
        }

        val created = allocateTarget(
            name = debugLabel,
            width = targetW,
            height = targetH,
            format = format,
            scaleFactor = scaleFactor.coerceIn(0.125f, 1.0f),
            withDepth = withDepth,
            isNamed = false,
            resourceOwner = resourceOwner
        )
        tempPool.add(created)
        return created
    }

    fun getNamedTarget(name: String): PooledRenderTarget? {
        return namedTargets[normalizeTargetName(name)]
    }

    /**
     * R1.2: releases one persistent named target (e.g. `$scene`) without touching other targets.
     * Used when a composition surface owns a pool-backed scene target across frames.
     */
    fun releaseNamed(name: String, resourceOwner: GlResourceOwner? = null) {
        val target = namedTargets.remove(normalizeTargetName(name)) ?: return
        deleteTargetGlResources(target, resourceOwner)
        if (resourceOwner != null && resourceOwner.isOnGlThread()) {
            resourceOwner.drainPendingDeletions()
        }
    }

    /**
     * Marks all temporary render targets as free at the end of a frame without freeing GL memory.
     */
    fun endFrame() {
        for (i in 0 until tempPool.size) {
            tempPool[i].inUse = false
        }
    }

    /**
     * Releases all pooled FBOs, textures, and depth renderbuffers on context loss or teardown.
     */
    fun releaseAll(resourceOwner: GlResourceOwner? = null) {
        for (t in namedTargets.values) {
            deleteTargetGlResources(t, resourceOwner)
        }
        namedTargets.clear()
        for (t in tempPool) {
            deleteTargetGlResources(t, resourceOwner)
        }
        tempPool.clear()
    }

    /**
     * Drops every pooled handle **without** issuing GL calls.
     *
     * Used after an EGL context loss: the names belong to the destroyed context. Deleting them
     * against the new context is invalid and can destroy unrelated live objects whose names have
     * been reused. The memory is already gone with the old context.
     */
    fun discardAllReferences() {
        namedTargets.clear()
        tempPool.clear()
    }

    /**
     * Category 9 S2-3: memory-pressure trim. Releases **free** (not in-use) temporary targets until
     * the pool retains at most [targetFraction] of its current temporary byte budget, mirroring
     * [TextureCache.trimToFraction].
     *
     * Only the temporary pool is trimmed. Named targets hold this frame's live render targets — the
     * `$scene` target, declared `$rt:*` chains and `$mask:*` region masks — and releasing them
     * mid-session would break the pass graph, not relieve pressure. They are re-acquired on demand
     * by [acquireNamed] and are reclaimed by [releaseAll] at teardown.
     *
     * Safe to call from any thread: deletion is queued on [GlResourceOwner].
     *
     * @return the number of bytes released.
     */
    fun trimToFraction(targetFraction: Float = 0.5f, resourceOwner: GlResourceOwner? = null): Long {
        val fraction = targetFraction.coerceIn(0f, 1f)
        var totalTempBytes = 0L
        for (t in tempPool) {
            totalTempBytes += t.byteSize
        }
        var targetBytes = (totalTempBytes * fraction).toLong()
        var released = 0L
        val iterator = tempPool.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next()
            // Never release a target still leased by the frame in flight.
            if (candidate.inUse) continue
            if (totalTempBytes - released <= targetBytes) break
            iterator.remove()
            released += candidate.byteSize
            deleteTargetGlResources(candidate, resourceOwner)
        }
        return released
    }

    /**
     * P4.2: invalidates the colour attachments of named `$mask:*` targets after their last reader
     * in the frame. Mask contents are re-evaluated before every read; named `$rt:*`/`$scene` outputs
     * are deliberately untouched because their consumers are graph-dependent.
     */
    fun invalidateMaskTargets(invalidator: GlFramebufferInvalidator): Int {
        var count = 0
        for ((name, target) in namedTargets) {
            if (!name.startsWith("\$mask:")) continue
            if (target.fboId == 0) continue
            invalidator.invalidateColor(target.fboId, "mask:$name")
            count++
        }
        return count
    }

    /** Bytes held by temporary targets currently free for reuse. */
    val freeTempBytes: Long
        get() {
            var sum = 0L
            for (t in tempPool) {
                if (!t.inUse) sum += t.byteSize
            }
            return sum
        }

    private fun normalizeTargetName(name: String): String {
        val trimmed = name.trim()
        return if (trimmed.startsWith("$")) trimmed else "\$rt:$trimmed"
    }

    private fun allocateTarget(
        name: String,
        width: Int,
        height: Int,
        format: RtFormat,
        scaleFactor: Float,
        withDepth: Boolean,
        depthTexture: Boolean = false,
        stencil: Boolean = false,
        isNamed: Boolean,
        resourceOwner: GlResourceOwner?
    ): PooledRenderTarget {
        allocationCount++
        val slotId = nextSlotId++
        val depthBytesPerPixel = if (stencil) GlDepthFormat.STENCIL_BYTES_PER_PIXEL else GlDepthFormat.BYTES_PER_PIXEL
        val depthBytes = if (withDepth) width.toLong() * height.toLong() * depthBytesPerPixel.toLong() else 0L
        val colorBytes = width.toLong() * height.toLong() * format.bytesPerPixel.toLong()
        val totalBytes = colorBytes + depthBytes

        if (hasActiveGlContext()) {
            val fbos = IntArray(1)
            val texs = IntArray(1)
            GLES30.glGenFramebuffers(1, fbos, 0)
            GLES30.glGenTextures(1, texs, 0)
            val fbo = fbos[0]
            val tex = texs[0]
            var rbo = 0
            var depthTex = 0
            if (withDepth && depthTexture) {
                val depthTexs = IntArray(1)
                GLES30.glGenTextures(1, depthTexs, 0)
                depthTex = depthTexs[0]
            } else if (withDepth) {
                val rbos = IntArray(1)
                GLES30.glGenRenderbuffers(1, rbos, 0)
                rbo = rbos[0]
            }

            if (fbo != 0 && tex != 0) {
                resourceOwner?.trackFramebuffer(fbo)
                resourceOwner?.trackTexture(tex)
                if (rbo != 0) {
                    resourceOwner?.trackRenderbuffer(rbo)
                }
                if (depthTex != 0) {
                    resourceOwner?.trackTexture(depthTex)
                }

                val prevDrawFbo = IntArray(1)
                val prevReadFbo = IntArray(1)
                val prevTex2D = IntArray(1)
                GLES30.glGetIntegerv(GLES30.GL_DRAW_FRAMEBUFFER_BINDING, prevDrawFbo, 0)
                GLES30.glGetIntegerv(GLES30.GL_READ_FRAMEBUFFER_BINDING, prevReadFbo, 0)
                GLES30.glGetIntegerv(GLES30.GL_TEXTURE_BINDING_2D, prevTex2D, 0)

                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
                val internalFormat = when (format) {
                    RtFormat.R8 -> GLES30.GL_R8
                    RtFormat.RGBA16F -> GLES30.GL_RGBA16F
                    RtFormat.RG16F -> GLES30.GL_RG16F
                    else -> GLES30.GL_RGBA8
                }
                val pixelFormat = when (format) {
                    RtFormat.R8 -> GLES30.GL_RED
                    RtFormat.RG16F -> GLES30.GL_RG
                    else -> GLES30.GL_RGBA
                }
                val pixelType = when (format) {
                    RtFormat.RGBA16F, RtFormat.RG16F -> GLES30.GL_HALF_FLOAT
                    else -> GLES30.GL_UNSIGNED_BYTE
                }
                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D,
                    0,
                    internalFormat,
                    width,
                    height,
                    0,
                    pixelFormat,
                    pixelType,
                    null
                )
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER,
                    GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D,
                    tex,
                    0
                )

                if (depthTex != 0) {
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depthTex)
                    val depthInternal = if (stencil) {
                        GlDepthFormat.STENCIL_INTERNAL_FORMAT
                    } else {
                        GlDepthFormat.INTERNAL_FORMAT
                    }
                    val depthFormat = if (stencil) GLES30.GL_DEPTH_STENCIL else GLES30.GL_DEPTH_COMPONENT
                    val depthType = if (stencil) GLES30.GL_UNSIGNED_INT_24_8 else GLES30.GL_UNSIGNED_INT
                    GLES30.glTexImage2D(
                        GLES30.GL_TEXTURE_2D, 0, depthInternal, width, height, 0,
                        depthFormat, depthType, null
                    )
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                    GLES30.glFramebufferTexture2D(
                        GLES30.GL_FRAMEBUFFER,
                        if (stencil) GLES30.GL_DEPTH_STENCIL_ATTACHMENT else GLES30.GL_DEPTH_ATTACHMENT,
                        GLES30.GL_TEXTURE_2D,
                        depthTex,
                        0
                    )
                } else if (rbo != 0) {
                    val prevRbo = IntArray(1)
                    GLES30.glGetIntegerv(GLES30.GL_RENDERBUFFER_BINDING, prevRbo, 0)
                    GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, rbo)
                    GLES30.glRenderbufferStorage(
                        GLES30.GL_RENDERBUFFER,
                        if (stencil) GlDepthFormat.STENCIL_INTERNAL_FORMAT else GlDepthFormat.INTERNAL_FORMAT,
                        width,
                        height
                    )
                    GLES30.glFramebufferRenderbuffer(
                        GLES30.GL_FRAMEBUFFER,
                        if (stencil) GLES30.GL_DEPTH_STENCIL_ATTACHMENT else GLES30.GL_DEPTH_ATTACHMENT,
                        GLES30.GL_RENDERBUFFER,
                        rbo
                    )
                    GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, prevRbo[0])
                }

                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, prevTex2D[0])
                GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, prevDrawFbo[0])
                GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, prevReadFbo[0])

                return PooledRenderTarget(
                    poolSlotId = slotId,
                    name = name,
                    width = width,
                    height = height,
                    format = format,
                    scaleFactor = scaleFactor,
                    withDepth = withDepth,
                    fboId = fbo,
                    texId = tex,
                    depthRboId = rbo,
                    byteSize = totalBytes,
                    inUse = true,
                    isNamed = isNamed,
                    depthTexId = depthTex,
                    stencil = stencil
                )
            }
        }

        // Headless JVM test environment fallback: assign deterministic virtual handles and track in GlResourceOwner
        val vFbo = nextVirtualHandle++
        val vTex = nextVirtualHandle++
        val vDepthTex = if (withDepth && depthTexture) nextVirtualHandle++ else 0
        val vRbo = if (withDepth && !depthTexture) nextVirtualHandle++ else 0
        resourceOwner?.trackFramebuffer(vFbo)
        resourceOwner?.trackTexture(vTex)
        if (vDepthTex != 0) resourceOwner?.trackTexture(vDepthTex)
        if (vRbo != 0) {
            resourceOwner?.trackRenderbuffer(vRbo)
        }

        return PooledRenderTarget(
            poolSlotId = slotId,
            name = name,
            width = width,
            height = height,
            format = format,
            scaleFactor = scaleFactor,
            withDepth = withDepth,
            fboId = vFbo,
            texId = vTex,
            depthRboId = vRbo,
            byteSize = totalBytes,
            inUse = true,
            isNamed = isNamed,
            depthTexId = vDepthTex,
            stencil = stencil
        )
    }

    private fun deleteTargetGlResources(target: PooledRenderTarget, resourceOwner: GlResourceOwner?) {
        if (resourceOwner != null) {
            if (target.fboId != 0) resourceOwner.queueDeleteFramebuffer(target.fboId)
            if (target.texId != 0) resourceOwner.queueDeleteTexture(target.texId)
            if (target.depthTexId != 0) resourceOwner.queueDeleteTexture(target.depthTexId)
            if (target.depthRboId != 0) {
                resourceOwner.untrackRenderbuffer(target.depthRboId)
                if (hasActiveGlContext()) {
                    try {
                        GLES30.glDeleteRenderbuffers(1, intArrayOf(target.depthRboId), 0)
                    } catch (_: Throwable) {
                    }
                }
            }
            if (resourceOwner.isCurrentThreadTheBoundGlThread()) {
                resourceOwner.drainPendingDeletions()
            }
        } else if (hasActiveGlContext()) {
            try {
                if (target.fboId != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(target.fboId), 0)
                if (target.texId != 0) GLES30.glDeleteTextures(1, intArrayOf(target.texId), 0)
                if (target.depthRboId != 0) GLES30.glDeleteRenderbuffers(1, intArrayOf(target.depthRboId), 0)
            } catch (_: Throwable) {
            }
        }
    }

    private fun hasActiveGlContext(): Boolean {
        return try {
            val ctx = EGL14.eglGetCurrentContext()
            ctx != null && ctx != EGL14.EGL_NO_CONTEXT
        } catch (_: Throwable) {
            false
        }
    }
}
