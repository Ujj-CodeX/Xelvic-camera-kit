package com.example.engine.debug

import android.app.ActivityManager
import android.content.Context
import android.opengl.EGL14
import android.opengl.GLES30
import android.os.Debug
import java.io.File

/**
 * Category 9 Phase 0 — concrete platform backends for the instrumentation layer.
 *
 * Every read here is defensive: none of these methods may throw into a render or capture path, and a
 * metric the platform refuses to provide must surface as "unavailable" rather than as a zero.
 */

/**
 * Reads process memory from the platform.
 *
 * PSS comes from [Debug.MemoryInfo.getTotalPss], which walks `/proc/self/smaps` and is therefore
 * comparatively expensive — [ProcessMemorySampler] rate-limits it to ~1 Hz.
 *
 * `/proc/vmstat` supplies the reclaim counters. Reading it allocates the file's lines, so it is only
 * ever called at the same ~1 Hz cadence, never per frame.
 */
class AndroidProcessMemoryBackend(private val context: Context? = null) : ProcessMemoryBackend {

    override fun totalPssKb(): Long {
        return try {
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            val pss = info.totalPss.toLong()
            if (pss > 0L) pss else -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    override fun javaHeapBytes(): Long = try {
        Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
    } catch (_: Throwable) {
        -1L
    }

    override fun nativeHeapBytes(): Long = try {
        Debug.getNativeHeapAllocatedSize()
    } catch (_: Throwable) {
        -1L
    }

    override fun readVmstat(): VmstatSnapshot? {
        return try {
            val file = File("/proc/vmstat")
            if (!file.canRead()) return null
            var kswapd = -1L
            var direct = -1L
            var stealKswapd = -1L
            var stealDirect = -1L
            file.forEachLine { line ->
                // Lines are "<key> <value>" with a single space.
                when {
                    line.startsWith("pgscan_kswapd ") -> kswapd = parseVmstatValue(line)
                    line.startsWith("pgscan_direct ") -> direct = parseVmstatValue(line)
                    line.startsWith("pgsteal_kswapd ") -> stealKswapd = parseVmstatValue(line)
                    line.startsWith("pgsteal_direct ") -> stealDirect = parseVmstatValue(line)
                }
            }
            if (kswapd < 0L && direct < 0L) {
                null
            } else {
                VmstatSnapshot(
                    pgscanKswapd = kswapd.coerceAtLeast(0L),
                    pgscanDirect = direct.coerceAtLeast(0L),
                    pgstealKswapd = stealKswapd.coerceAtLeast(0L),
                    pgstealDirect = stealDirect.coerceAtLeast(0L)
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseVmstatValue(line: String): Long {
        val idx = line.indexOf(' ')
        if (idx < 0 || idx == line.length - 1) return -1L
        return line.substring(idx + 1).trim().toLongOrNull() ?: -1L
    }

    /** Device total RAM in MiB, or `-1` when the platform will not report it. Used for context. */
    fun totalRamMb(): Long {
        val ctx = context ?: return -1L
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return -1L
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            if (info.totalMem > 0L) info.totalMem / (1024L * 1024L) else -1L
        } catch (_: Throwable) {
            -1L
        }
    }
}

/**
 * `EXT_disjoint_timer_query` implementation of [GpuTimerBackend].
 *
 * Notes on the Android API surface:
 *  - `GL_TIME_ELAPSED_EXT` (0x88BF) and `GL_GPU_DISJOINT_EXT` (0x8FBB) are extension enums with no
 *    constant in `android.opengl.GLES30`, so they are declared here.
 *  - Android exposes the 32-bit `glGetQueryObjectuiv`, not the 64-bit `…ui64vEXT`. The elapsed value
 *    is an unsigned nanosecond count, so it is exact below ~4.29 s and wraps above it. A single
 *    frame that long has already failed every budget in the reference, so the sample is discarded
 *    rather than mis-reported; see [MAX_RELIABLE_QUERY_NS].
 *  - Support is probed once per context: the extension string is checked *and* a real query is
 *    created, because some drivers advertise the extension but refuse query objects.
 */
class GlTimerQueryBackend : GpuTimerBackend {

    private var supported: Boolean? = null
    private var probedContextGeneration: Long = -1L

    private val scratch = IntArray(1)

    override fun isSupported(): Boolean {
        val generation = EGL14.eglGetCurrentContext()?.let { it.hashCode().toLong() } ?: -1L
        val cached = supported
        if (cached != null && generation == probedContextGeneration) return cached

        val detected = try {
            if (EGL14.eglGetCurrentContext() == null || EGL14.eglGetCurrentContext() == EGL14.EGL_NO_CONTEXT) {
                false
            } else {
                val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
                extensions.contains("GL_EXT_disjoint_timer_query") && probeQueryCreation()
            }
        } catch (_: Throwable) {
            false
        }
        supported = detected
        probedContextGeneration = generation
        return detected
    }

    private fun probeQueryCreation(): Boolean {
        return try {
            GLES30.glGenQueries(1, scratch, 0)
            val id = scratch[0]
            if (id == 0) return false
            GLES30.glDeleteQueries(1, scratch, 0)
            scratch[0] = 0
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun genQuery(): Int {
        return try {
            GLES30.glGenQueries(1, scratch, 0)
            val id = scratch[0]
            scratch[0] = 0
            id
        } catch (_: Throwable) {
            0
        }
    }

    override fun deleteQuery(queryId: Int) {
        try {
            scratch[0] = queryId
            GLES30.glDeleteQueries(1, scratch, 0)
            scratch[0] = 0
        } catch (_: Throwable) {
        }
    }

    override fun beginQuery(queryId: Int) {
        GLES30.glBeginQuery(GL_TIME_ELAPSED_EXT, queryId)
    }

    override fun endQuery(queryId: Int) {
        GLES30.glEndQuery(GL_TIME_ELAPSED_EXT)
    }

    override fun isResultAvailable(queryId: Int): Boolean {
        return try {
            GLES30.glGetQueryObjectuiv(queryId, GLES30.GL_QUERY_RESULT_AVAILABLE, scratch, 0)
            scratch[0] != 0
        } catch (_: Throwable) {
            false
        }
    }

    override fun resultNs(queryId: Int): Long {
        return try {
            GLES30.glGetQueryObjectuiv(queryId, GLES30.GL_QUERY_RESULT, scratch, 0)
            // Interpret as unsigned: a value above Int.MAX_VALUE is a real elapsed count, not a
            // negative one, up to the 32-bit ceiling.
            val unsigned = scratch[0].toLong() and 0xFFFFFFFFL
            if (unsigned >= MAX_RELIABLE_QUERY_NS) -1L else unsigned
        } catch (_: Throwable) {
            -1L
        }
    }

    override fun isDisjoint(): Boolean {
        return try {
            GLES30.glGetIntegerv(GL_GPU_DISJOINT_EXT, scratch, 0)
            scratch[0] != 0
        } catch (_: Throwable) {
            false
        }
    }

    private companion object {
        /** `GL_TIME_ELAPSED_EXT` — elapsed time for the query's begin/end pair. */
        const val GL_TIME_ELAPSED_EXT = 0x88BF

        /** `GL_GPU_DISJOINT_EXT` — set when the GPU clock was reset; clears on read. */
        const val GL_GPU_DISJOINT_EXT = 0x8FBB

        /** 32-bit unsigned ceiling minus one second of headroom. */
        const val MAX_RELIABLE_QUERY_NS = 0xFFFFFFFFL - 1_000_000_000L
    }
}
