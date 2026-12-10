package com.example.engine.render

import android.opengl.EGL14

/**
 * Single source of truth for "is an EGL context current on this thread?".
 *
 * GL thread ownership and context currentness are **different** guarantees: a task queued on the GL
 * thread can still run after `GLSurfaceView` has destroyed the EGL surface/context on pause, so
 * being on the GL thread does not mean a context is current. Every GPU destruction entry point must
 * therefore check this before issuing `glDelete*`.
 *
 * When no context is current, the objects are already gone with that context: callers must drop the
 * handles (and their tracking) without issuing GL calls, and count the skip through
 * [missingContextDeletionSkips] so the condition is observable on device instead of silent.
 */
object GlContextGuard {

    /**
     * Number of destruction entry points that could not issue `glDelete*` because no EGL context was
     * current on the calling thread. Non-zero means cleanup ran after context detachment — the
     * lifecycle ordering that produced "call to OpenGL ES API with no current context".
     */
    @Volatile
    var missingContextDeletionSkips: Int = 0
        private set

    /**
     * Test seam: when set, replaces the EGL probe. The JVM harness exposes a stub EGL context, so
     * the "no context current" branch can only be exercised by overriding the probe. Production
     * never sets this.
     */
    internal var contextProbeOverride: (() -> Boolean)? = null

    fun isCurrent(): Boolean =
        contextProbeOverride?.invoke() ?: try {
            val ctx = EGL14.eglGetCurrentContext()
            ctx != null && ctx != EGL14.EGL_NO_CONTEXT
        } catch (_: Throwable) {
            // Some harnesses have no EGL; treat as "no context" so release paths take the safe branch.
            false
        }

    /** Records that a GL deletion was skipped because no context was current. */
    fun recordMissingContextSkip() {
        missingContextDeletionSkips++
    }

    /** Test/diagnostic hook. */
    fun reset() {
        missingContextDeletionSkips = 0
        contextProbeOverride = null
    }
}
