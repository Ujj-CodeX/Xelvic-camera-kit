package com.example.engine.debug

/**
 * Category 9 Phase 0 — process and engine-owned memory telemetry.
 *
 * The engine previously measured **no** memory at all. The only process-context read anywhere was
 * `Debug.getRuntimeStat("art.gc.gc-count")` inside `LatencyProbe`; there was no resident-RAM figure
 * (so the reference's 150 MB Lens budget was unverifiable), no engine-owned GPU accounting surfaced
 * as telemetry, and no memory-reclaim (`kswapd`) visibility — the reference's documented
 * out-of-memory signal.
 *
 * Three distinct kinds of number, deliberately not blended:
 *  - **Resident RAM (PSS)** — [MetricAvailability.MEASURED]. Read from the platform.
 *  - **Engine-owned GPU bytes** — [MetricAvailability.ESTIMATED]. This is the engine's *own model* of
 *    what its render targets and textures cost by `w * h * bytesPerPixel`. It is not a driver figure;
 *    the real allocation may be padded, tiled or compressed by the driver.
 *  - **Page-scan counters** — [MetricAvailability.MEASURED] when `/proc/vmstat` is readable. A rising
 *    `pgscan_kswapd` rate is the direct-memory-reclaim signal; its absence on a locked-down kernel is
 *    reported as [MetricAvailability.UNAVAILABLE], not as zero.
 *
 * PSS is comparatively expensive to read, so sampling is rate-limited rather than per-frame.
 */
class ProcessMemorySampler(
    private val backend: ProcessMemoryBackend,
    /** Engine-owned render-target bytes. Supplied as a lambda so this class owns no render types. */
    private val engineRenderTargetBytes: () -> Long = { 0L },
    /** Engine-owned cached-texture bytes. */
    private val engineTextureBytes: () -> Long = { 0L },
    private val minSampleIntervalMs: Long = 1_000L
) {

    var totalPssKb: Long = -1L
        private set

    var javaHeapBytes: Long = -1L
        private set

    var nativeHeapBytes: Long = -1L
        private set

    var engineOwnedGpuBytes: Long = 0L
        private set

    /** The render-target pool's share of [engineOwnedGpuBytes] (`RtPool.totalAllocatedBytes`). */
    var rtPoolBytes: Long = 0L
        private set

    /** The texture cache's share of [engineOwnedGpuBytes] (`TextureCache.totalBytes`). */
    var textureCacheBytes: Long = 0L
        private set

    var sampleCount: Long = 0L
        private set

    /** True once `/proc/vmstat` failed to parse on this device. */
    var vmstatUnavailable: Boolean = false
        private set

    private var lastSampleNs: Long = Long.MIN_VALUE

    private var lastPgscanKswapd: Long = -1L
    private var lastPgscanDirect: Long = -1L
    private var lastPgscanSampleNs: Long = -1L

    /** Direct-reclaim page-scan delta between samples. Direct reclaim stalls the allocating thread. */
    var pgscanDirectDelta: Long = 0L
        private set

    /** kswapd background-reclaim page-scan delta between samples. */
    var pgscanKswapdDelta: Long = 0L
        private set

    val pssAvailability: MetricAvailability
        get() = if (totalPssKb >= 0L) MetricAvailability.MEASURED else MetricAvailability.UNAVAILABLE

    val engineOwnedAvailability: MetricAvailability
        get() = if (engineOwnedGpuBytes > 0L) MetricAvailability.ESTIMATED else MetricAvailability.UNAVAILABLE

    val pageScanAvailability: MetricAvailability
        get() = if (!vmstatUnavailable && lastPgscanSampleNs >= 0L) {
            MetricAvailability.MEASURED
        } else {
            MetricAvailability.UNAVAILABLE
        }

    /** Resident set in MiB, or [Float.NaN] when the platform did not report it. */
    val residentRamMb: Float
        get() = if (totalPssKb < 0L) Float.NaN else totalPssKb / 1024.0f

    /**
     * What [residentRamMb] measures, stated so it is never compared against a Lens budget.
     *
     * `totalPss` is **whole-process** proportional set size: the entire Xelvic process, including
     * code, stack, Ashmem, dex/oat mappings and the camera and encoder pipelines. The reference's
     * 150 MB figure is a **Lens-package** target measured inside a host app, and the device evidence
     * bears out the difference: on the reference capture the process PSS was 347 MB of which only
     * 21–27 MB was engine-owned render-target and texture memory, i.e. most of the resident set is
     * not attributable to the Lens at all.
     *
     * The two figures are therefore different quantities and must not be compared. This sampler can
     * produce the process figure directly; it **cannot** produce a Lens-scoped one, because the
     * platform exposes no per-subsystem attribution. [lensAttributableMbAvailability] records that
     * limitation rather than substituting a guess.
     */
    val residentScope: MemoryScope get() = MemoryScope.WHOLE_PROCESS

    /**
     * Lens-attributable resident memory, or [Float.NaN] because no such measurement exists.
     *
     * Deliberately not approximated: the only Lens-owned figures the engine holds are its own
     * modelled GPU bytes ([engineOwnedGpuBytes], itself an estimate), which exclude the EGL/GL
     * surfaces, the camera pipeline and code — the bulk of the resident set.
     */
    val lensAttributableMb: Float get() = Float.NaN

    val lensAttributableMbAvailability: MetricAvailability
        get() = MetricAvailability.UNAVAILABLE

    /**
     * Samples if [minSampleIntervalMs] has elapsed since the last sample. Cheap when it declines:
     * a single long comparison, so it is safe to call once per frame.
     */
    fun maybeSample(nowNs: Long) {
        if (lastSampleNs != Long.MIN_VALUE &&
            nowNs - lastSampleNs < minSampleIntervalMs * 1_000_000L
        ) {
            return
        }
        lastSampleNs = nowNs

        totalPssKb = try {
            backend.totalPssKb()
        } catch (_: Throwable) {
            -1L
        }
        javaHeapBytes = try {
            backend.javaHeapBytes()
        } catch (_: Throwable) {
            -1L
        }
        nativeHeapBytes = try {
            backend.nativeHeapBytes()
        } catch (_: Throwable) {
            -1L
        }
        // Kept as two components as well as a sum: on device 2 the total rose ~4 MB while the governor was
        // demoting to the lowest texture cap, and a single number cannot say which pool did it.
        rtPoolBytes = safeBytes(engineRenderTargetBytes)
        textureCacheBytes = safeBytes(engineTextureBytes)
        engineOwnedGpuBytes = rtPoolBytes + textureCacheBytes
        sampleCount++

        samplePageScans(nowNs)
    }

    private fun samplePageScans(nowNs: Long) {
        if (vmstatUnavailable) return
        val snapshot = try {
            backend.readVmstat()
        } catch (_: Throwable) {
            null
        }
        if (snapshot == null) {
            vmstatUnavailable = true
            return
        }
        if (lastPgscanDirect >= 0L) {
            // Counters are monotonic; guard against a wrap or a re-mounted procfs.
            pgscanDirectDelta = (snapshot.pgscanDirect - lastPgscanDirect).coerceAtLeast(0L)
            pgscanKswapdDelta = (snapshot.pgscanKswapd - lastPgscanKswapd).coerceAtLeast(0L)
        }
        lastPgscanDirect = snapshot.pgscanDirect
        lastPgscanKswapd = snapshot.pgscanKswapd
        lastPgscanSampleNs = nowNs
    }

    private fun safeBytes(source: () -> Long): Long = try {
        source().coerceAtLeast(0L)
    } catch (_: Throwable) {
        0L
    }

    /** True when direct reclaim is climbing, i.e. the kernel is scanning to satisfy allocations. */
    val isUnderMemoryReclaim: Boolean
        get() = pageScanAvailability == MetricAvailability.MEASURED &&
            (pgscanDirectDelta > 0L || pgscanKswapdDelta > 0L)

    fun reset() {
        lastSampleNs = Long.MIN_VALUE
        lastPgscanKswapd = -1L
        lastPgscanDirect = -1L
        lastPgscanSampleNs = -1L
        pgscanDirectDelta = 0L
        pgscanKswapdDelta = 0L
        totalPssKb = -1L
        javaHeapBytes = -1L
        nativeHeapBytes = -1L
        engineOwnedGpuBytes = 0L
        rtPoolBytes = 0L
        textureCacheBytes = 0L
        sampleCount = 0L
        vmstatUnavailable = false
    }
}

/** The measurement scope of a resident-memory figure. */
enum class MemoryScope {
    /** `totalPss` — the whole Xelvic process. Not a Lens budget. */
    WHOLE_PROCESS,

    /** Memory attributable to the active Lens alone. Not measurable from the engine. */
    LENS
}

/** Platform surface for [ProcessMemorySampler]; injectable so the sampler is testable headlessly. */
interface ProcessMemoryBackend {
    /** Total proportional set size in KiB, or `-1` when the platform will not report it. */
    fun totalPssKb(): Long

    /** Dalvik/ART heap in bytes, or `-1` when unavailable. */
    fun javaHeapBytes(): Long

    /** Native heap in bytes, or `-1` when unavailable. */
    fun nativeHeapBytes(): Long

    /** Parsed `/proc/vmstat` reclaim counters, or `null` when unreadable. */
    fun readVmstat(): VmstatSnapshot?
}

/** The memory-reclaim counters the reference names as the out-of-memory signal. */
data class VmstatSnapshot(
    val pgscanKswapd: Long,
    val pgscanDirect: Long,
    val pgstealKswapd: Long = 0L,
    val pgstealDirect: Long = 0L
)
