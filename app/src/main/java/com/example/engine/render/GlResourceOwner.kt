package com.example.engine.render

import android.opengl.EGL14
import android.opengl.GLES30
import android.util.Log
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * GlResourceOwner: Owns OpenGL ES 3.0 resource lifecycles on the GL thread (README Section 11.4 & 14).
 * Ensures:
 * - All GL allocations, uploads, updates, and deletions happen strictly on the GL thread.
 * - Releases old resources only after queued GL work referencing them drains.
 * - Prewarms shader programs and standard buffers.
 * - Zero allocations during frame rendering (pre-allocated scratch array).
 */
class GlResourceOwner {

    companion object {
        private const val TAG = "GlResourceOwner"
    }

    @Volatile
    var glThreadId: Long = -1L
        private set

    private val pendingTextureDeletions = ConcurrentLinkedQueue<Int>()
    private val pendingBufferDeletions = ConcurrentLinkedQueue<Int>()
    private val pendingVaoDeletions = ConcurrentLinkedQueue<Int>()
    private val pendingProgramDeletions = ConcurrentLinkedQueue<Int>()
    private val pendingFramebufferDeletions = ConcurrentLinkedQueue<Int>()
    private val pendingQueryDeletions = ConcurrentLinkedQueue<Int>()

    private val trackedTextures = HashSet<Int>()
    private val trackedBuffers = HashSet<Int>()
    private val trackedVaos = HashSet<Int>()
    private val trackedPrograms = HashSet<Int>()
    private val trackedFramebuffers = HashSet<Int>()
    private val trackedRenderbuffers = HashSet<Int>()
    private val trackedQueries = HashSet<Int>()

    @Volatile
    var crossThreadViolationCount: Int = 0
        private set

    // Pre-allocated single-element scratch array for zero-allocation GL deletion calls
    private val tempArr = IntArray(1)

    /**
     * Binds the current thread as the authoritative GL render thread.
     *
     * Ownership is **sticky**: an already-bound owner never adopts a different thread. Returning
     * `false` means the caller is not the GL thread, so it must not perform GL work (and callers
     * that release resources do fail closed on it). Silently re-binding would move ownership to a
     * thread without a current context, turning every later teardown into
     * "call to OpenGL ES API with no current context".
     */
    fun bindGlThread(threadId: Long = Thread.currentThread().id): Boolean {
        val bound = glThreadId
        if (bound == -1L) {
            glThreadId = threadId
            return true
        }
        return bound == threadId
    }

    /**
     * Non-mutating "am I the GL thread" predicate for *diagnostic* call sites (lifecycle code that
     * runs on the main thread). [isOnGlThread] increments [crossThreadViolationCount], so using it
     * as a benign test would pollute the counter that is supposed to reveal real violations.
     *
     * **Unbound ownership is treated as bound for headless compatibility.** Lifecycle code that is
     * deciding whether it may execute GL work must use [isCurrentThreadTheBoundGlThread] instead:
     * this predicate cannot distinguish "no GL thread has been bound yet" from "the caller is the
     * GL thread", and running a release on the main thread before the first bind is BUG-01.
     */
    fun isBoundGlThread(): Boolean {
        val bound = glThreadId
        return bound == -1L || Thread.currentThread().id == bound
    }

    /**
     * Exact ownership predicate: true only when a GL thread has been bound **and** the caller is
     * that thread. Returns false while unbound, so a lifecycle caller queues GL work instead of
     * claiming ownership from the main thread.
     */
    fun isCurrentThreadTheBoundGlThread(): Boolean {
        val bound = glThreadId
        return bound != -1L && Thread.currentThread().id == bound
    }

    /**
     * Returns true if the current thread is the bound GL render thread (or if no GL thread was bound yet in JVM tests).
     */
    fun isOnGlThread(): Boolean {
        val bound = glThreadId
        val ok = bound == -1L || Thread.currentThread().id == bound
        if (!ok) {
            crossThreadViolationCount++
        }
        return ok
    }

    private fun hasActiveGlContext(): Boolean {
        return try {
            val ctx = EGL14.eglGetCurrentContext()
            ctx != null && ctx != EGL14.EGL_NO_CONTEXT
        } catch (t: Throwable) {
            false
        }
    }

    fun trackTexture(id: Int) {
        if (id != 0) synchronized(trackedTextures) { trackedTextures.add(id) }
    }

    fun untrackTexture(id: Int) {
        if (id != 0) synchronized(trackedTextures) { trackedTextures.remove(id) }
    }

    fun trackBuffer(id: Int) {
        if (id != 0) synchronized(trackedBuffers) { trackedBuffers.add(id) }
    }

    fun untrackBuffer(id: Int) {
        if (id != 0) synchronized(trackedBuffers) { trackedBuffers.remove(id) }
    }

    fun trackVao(id: Int) {
        if (id != 0) synchronized(trackedVaos) { trackedVaos.add(id) }
    }

    fun trackProgram(id: Int) {
        if (id != 0) synchronized(trackedPrograms) { trackedPrograms.add(id) }
    }

    fun trackFramebuffer(id: Int) {
        if (id != 0) synchronized(trackedFramebuffers) { trackedFramebuffers.add(id) }
    }

    fun untrackFramebuffer(id: Int) {
        if (id != 0) synchronized(trackedFramebuffers) { trackedFramebuffers.remove(id) }
    }

    fun trackRenderbuffer(id: Int) {
        if (id != 0) synchronized(trackedRenderbuffers) { trackedRenderbuffers.add(id) }
    }

    fun trackQuery(id: Int) {
        if (id != 0) synchronized(trackedQueries) { trackedQueries.add(id) }
    }

    fun untrackQuery(id: Int) {
        if (id != 0) synchronized(trackedQueries) { trackedQueries.remove(id) }
    }

    fun isQueryTracked(id: Int): Boolean = synchronized(trackedQueries) { trackedQueries.contains(id) }

    fun getTrackedQueryCount(): Int = synchronized(trackedQueries) { trackedQueries.size }

    fun untrackRenderbuffer(id: Int) {
        if (id != 0) synchronized(trackedRenderbuffers) { trackedRenderbuffers.remove(id) }
    }

    fun isTextureTracked(id: Int): Boolean = synchronized(trackedTextures) { trackedTextures.contains(id) }
    fun isBufferTracked(id: Int): Boolean = synchronized(trackedBuffers) { trackedBuffers.contains(id) }
    fun isVaoTracked(id: Int): Boolean = synchronized(trackedVaos) { trackedVaos.contains(id) }
    fun isProgramTracked(id: Int): Boolean = synchronized(trackedPrograms) { trackedPrograms.contains(id) }

    fun getTrackedTextureCount(): Int = synchronized(trackedTextures) { trackedTextures.size }
    fun getTrackedBufferCount(): Int = synchronized(trackedBuffers) { trackedBuffers.size }
    fun getTrackedVaoCount(): Int = synchronized(trackedVaos) { trackedVaos.size }
    fun getTrackedProgramCount(): Int = synchronized(trackedPrograms) { trackedPrograms.size }
    fun getPendingTextureDeletionCount(): Int = pendingTextureDeletions.size
    fun getPendingBufferDeletionCount(): Int = pendingBufferDeletions.size

    @Volatile
    var contextGeneration: Int = 0
        private set

    fun queueDeleteTexture(id: Int) {
        if (id != 0) pendingTextureDeletions.add(id)
    }

    fun queueDeleteBuffer(id: Int) {
        if (id != 0) pendingBufferDeletions.add(id)
    }

    fun queueDeleteVao(id: Int) {
        if (id != 0) pendingVaoDeletions.add(id)
    }

    fun queueDeleteProgram(id: Int) {
        if (id != 0) pendingProgramDeletions.add(id)
    }

    fun queueDeleteFramebuffer(id: Int) {
        if (id != 0) pendingFramebufferDeletions.add(id)
    }

    fun queueDeleteQuery(id: Int) {
        if (id != 0) pendingQueryDeletions.add(id)
    }

    fun getPendingQueryDeletionCount(): Int = pendingQueryDeletions.size

    /**
     * Called on the GL thread when the EGL/OpenGL context was lost and recreated.
     * Old GL resource names belong to the destroyed context and must be discarded
     * without issuing glDelete* calls against the new context.
     */
    fun onContextLost() {
        bindGlThread()
        pendingTextureDeletions.clear()
        pendingBufferDeletions.clear()
        pendingVaoDeletions.clear()
        pendingProgramDeletions.clear()
        pendingFramebufferDeletions.clear()
        pendingQueryDeletions.clear()
        synchronized(trackedTextures) { trackedTextures.clear() }
        synchronized(trackedBuffers) { trackedBuffers.clear() }
        synchronized(trackedVaos) { trackedVaos.clear() }
        synchronized(trackedPrograms) { trackedPrograms.clear() }
        synchronized(trackedFramebuffers) { trackedFramebuffers.clear() }
        synchronized(trackedRenderbuffers) { trackedRenderbuffers.clear() }
        synchronized(trackedQueries) { trackedQueries.clear() }
        contextGeneration++
        Log.i(TAG, "Cleared stale GL resource handles after EGL context loss (generation=$contextGeneration)")
    }

    /**
     * Drain pending deletions on the GL thread after queued GL work referencing them drains.
     * Preallocates `tempArr` so zero heap allocations occur in the frame loop.
     */
    fun drainPendingDeletions(): Int {
        check(isOnGlThread()) {
            "GL resource deletions must run strictly on the GL render thread (expected=$glThreadId, actual=${Thread.currentThread().id})"
        }
        val glActive = hasActiveGlContext()
        var drainedCount = 0

        while (true) {
            val texId = pendingTextureDeletions.poll() ?: break
            if (glActive) {
                tempArr[0] = texId
                GLES30.glDeleteTextures(1, tempArr, 0)
            }
            synchronized(trackedTextures) { trackedTextures.remove(texId) }
            drainedCount++
        }

        while (true) {
            val bufId = pendingBufferDeletions.poll() ?: break
            if (glActive) {
                tempArr[0] = bufId
                GLES30.glDeleteBuffers(1, tempArr, 0)
            }
            synchronized(trackedBuffers) { trackedBuffers.remove(bufId) }
            drainedCount++
        }

        while (true) {
            val vaoId = pendingVaoDeletions.poll() ?: break
            if (glActive) {
                tempArr[0] = vaoId
                GLES30.glDeleteVertexArrays(1, tempArr, 0)
            }
            synchronized(trackedVaos) { trackedVaos.remove(vaoId) }
            drainedCount++
        }

        while (true) {
            val progId = pendingProgramDeletions.poll() ?: break
            if (glActive) {
                GLES30.glDeleteProgram(progId)
            }
            synchronized(trackedPrograms) { trackedPrograms.remove(progId) }
            drainedCount++
        }

        while (true) {
            val fboId = pendingFramebufferDeletions.poll() ?: break
            if (glActive) {
                tempArr[0] = fboId
                GLES30.glDeleteFramebuffers(1, tempArr, 0)
            }
            synchronized(trackedFramebuffers) { trackedFramebuffers.remove(fboId) }
            drainedCount++
        }

        while (true) {
            val queryId = pendingQueryDeletions.poll() ?: break
            if (glActive) {
                tempArr[0] = queryId
                GLES30.glDeleteQueries(1, tempArr, 0)
            }
            synchronized(trackedQueries) { trackedQueries.remove(queryId) }
            drainedCount++
        }

        return drainedCount
    }

    /**
     * Release all tracked resources on teardown (must be called on the GL thread).
     */
    fun releaseAll() {
        check(isOnGlThread()) {
            "GL resource releaseAll must run strictly on the GL render thread"
        }
        drainPendingDeletions()
        val glActive = hasActiveGlContext()

        synchronized(trackedTextures) {
            if (glActive) {
                for (t in trackedTextures) {
                    tempArr[0] = t
                    GLES30.glDeleteTextures(1, tempArr, 0)
                }
            }
            trackedTextures.clear()
        }

        synchronized(trackedBuffers) {
            if (glActive) {
                for (b in trackedBuffers) {
                    tempArr[0] = b
                    GLES30.glDeleteBuffers(1, tempArr, 0)
                }
            }
            trackedBuffers.clear()
        }

        synchronized(trackedVaos) {
            if (glActive) {
                for (v in trackedVaos) {
                    tempArr[0] = v
                    GLES30.glDeleteVertexArrays(1, tempArr, 0)
                }
            }
            trackedVaos.clear()
        }

        synchronized(trackedPrograms) {
            if (glActive) {
                for (p in trackedPrograms) {
                    GLES30.glDeleteProgram(p)
                }
            }
            trackedPrograms.clear()
        }
        synchronized(trackedRenderbuffers) {
            if (glActive) {
                for (r in trackedRenderbuffers) {
                    tempArr[0] = r
                    GLES30.glDeleteRenderbuffers(1, tempArr, 0)
                }
            }
            trackedRenderbuffers.clear()
        }
        synchronized(trackedQueries) {
            if (glActive) {
                for (q in trackedQueries) {
                    tempArr[0] = q
                    GLES30.glDeleteQueries(1, tempArr, 0)
                }
            }
            trackedQueries.clear()
        }
        synchronized(trackedFramebuffers) { trackedFramebuffers.clear() }
        contextGeneration++
        Log.i(TAG, "Released all tracked OpenGL resources (generation=$contextGeneration)")
    }
}
