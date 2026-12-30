package com.example.engine.render

import java.io.File

/**
 * XACA A02 — GPU GLB model cache keyed by physical resource identity.
 *
 * Package-local manifest asset ids are not unique across packages, so they are never used as cache
 * keys. A model is identified by its canonical file path plus byte length and modification time
 * ([ResourceKey]); every consumer (preload, readiness, model draw, external faceMesh, TAA velocity,
 * context restore, eviction) resolves through the same key.
 *
 * Lifecycle rules:
 * - A failed or empty load (`null` or no meshes) is never cached as a usable model; readiness
 *   reports false. The failure is remembered per context generation only to avoid re-parsing the
 *   same broken file every frame; an explicit [preload] retries.
 * - Entries belong to one EGL context generation. On context loss they are dropped without GL
 *   deletes (the handles died with the context) and re-load on the new generation.
 * - Eviction (explicit [evict] or the resident-count LRU bound) never removes a model that is
 *   leased ([setLease]) or was used in the current/previous frame. Blocked explicit evictions stay
 *   pending and are retried at [beginFrame]. Evicted models release their GL handles through the
 *   [GlResourceOwner] deletion queue.
 *
 * All operations are synchronized; GL-handle release only happens from GL-thread entry points
 * ([beginFrame], [getOrLoad], [preload], [evict], [releaseAll]).
 */
class GlbModelCache(
    private val resourceOwner: GlResourceOwner,
    @Volatile var loader: (File) -> GlbLoader.GlbModel?,
    private val onLoaded: (GlbLoader.GlbModel) -> Unit = {},
    val maxResidentModels: Int = DEFAULT_MAX_RESIDENT_MODELS,
    /**
     * A10: optional GL-thread-only uploader for pre-parsed CPU GLB payloads staged off the GL
     * thread via [stageParsed]. When non-null and a staged payload exists for the file's physical
     * key, the GL thread uploads directly without re-reading or re-parsing the file.
     */
    @Volatile var parsedUploader: ((GlbLoader.ParsedGlb) -> GlbLoader.GlbModel?)? = null
) {
    companion object {
        const val DEFAULT_MAX_RESIDENT_MODELS = 16

        /** Physical identity for [file], or null when the file does not exist. */
        fun keyFor(file: File): ResourceKey? {
            if (!file.isFile) return null
            val canonical = try {
                file.canonicalPath
            } catch (_: Throwable) {
                file.absolutePath
            }
            return ResourceKey(canonical, file.length(), file.lastModified())
        }

        /** A model is usable only when it carries at least one mesh. */
        fun isUsable(model: GlbLoader.GlbModel?): Boolean = model != null && model.meshes.isNotEmpty()
    }

    data class ResourceKey(val canonicalPath: String, val byteLength: Long, val lastModifiedMs: Long) {
        override fun toString(): String = "$canonicalPath#$byteLength@$lastModifiedMs"
    }

    private class Entry(val model: GlbLoader.GlbModel, val generation: Int, var lastUsedFrame: Long)

    private val lock = Any()
    private val entries = LinkedHashMap<ResourceKey, Entry>(16, 0.75f, true)
    private val stagedParsed = LinkedHashMap<ResourceKey, GlbLoader.ParsedGlb>(8, 0.75f, true)
    private val failedLoads = HashMap<ResourceKey, Int>()
    private val leases = HashMap<Any, Set<ResourceKey>>()
    private val pendingEvictions = LinkedHashSet<ResourceKey>()
    private var frameCounter = 0L

    var evictionCount: Int = 0
        private set

    /** A10 observability: number of GL-thread uploads satisfied from CPU-staged [ParsedGlb]. */
    @Volatile
    var stagedUploadCount: Int = 0
        private set

    /** A10 observability: number of GL-thread loads that fell back to direct [loader]. */
    @Volatile
    var directLoaderCallCount: Int = 0
        private set

    val residentCount: Int
        get() = synchronized(lock) {
            purgeStaleLocked()
            entries.size
        }

    /** A10: stages CPU-parsed GLB data off the GL thread. Safe to call from any thread. */
    fun stageParsed(file: File, parsed: GlbLoader.ParsedGlb): Boolean {
        val key = keyFor(file)
        if (key == null) {
            parsed.recycleCpuBitmaps()
            return false
        }
        synchronized(lock) {
            purgeStaleLocked()
            val existing = entries[key]
            if (existing != null && existing.generation == resourceOwner.contextGeneration) {
                parsed.recycleCpuBitmaps()
                return true
            }
            val replaced = stagedParsed.put(key, parsed)
            if (replaced != null && replaced !== parsed) {
                replaced.recycleCpuBitmaps()
            }
            while (stagedParsed.size > maxResidentModels) {
                val eldest = stagedParsed.entries.iterator().next()
                if (eldest.key == key) break
                eldest.value.recycleCpuBitmaps()
                stagedParsed.remove(eldest.key)
            }
            return true
        }
    }

    fun hasStagedParsed(file: File): Boolean = synchronized(lock) {
        val key = keyFor(file) ?: return false
        stagedParsed.containsKey(key)
    }

    fun stagedParsedCount(): Int = synchronized(lock) { stagedParsed.size }

    /** A10: discards and recycles any CPU-staged GLB payloads for cancelled/failed/retired paths. */
    fun discardStaged(files: Collection<File>): Int {
        if (files.isEmpty()) return 0
        val canonicalPaths = files.mapTo(HashSet()) { file ->
            try {
                file.canonicalPath
            } catch (_: Throwable) {
                file.absolutePath
            }
        }
        var discarded = 0
        synchronized(lock) {
            val iterator = stagedParsed.entries.iterator()
            while (iterator.hasNext()) {
                val (key, parsed) = iterator.next()
                if (key.canonicalPath in canonicalPaths) {
                    parsed.recycleCpuBitmaps()
                    iterator.remove()
                    discarded++
                }
            }
        }
        return discarded
    }

    /** GL thread, once per rendered frame: advances recency and retries blocked evictions. */
    fun beginFrame() {
        synchronized(lock) {
            frameCounter++
            purgeStaleLocked()
            if (pendingEvictions.isNotEmpty()) {
                val iterator = pendingEvictions.iterator()
                while (iterator.hasNext()) {
                    val key = iterator.next()
                    val entry = entries[key]
                    if (entry == null) {
                        iterator.remove()
                    } else if (canEvictLocked(key, entry)) {
                        releaseLocked(key)
                        iterator.remove()
                    }
                }
            }
        }
    }

    /** Returns the usable model for [file], loading it on demand; null on missing/failed/empty. */
    fun getOrLoad(file: File): GlbLoader.GlbModel? = synchronized(lock) {
        val key = keyFor(file) ?: return null
        loadLocked(key, file, retryFailed = false)
    }

    /**
     * Explicit preload (activation/restore). Retries a previously failed file and cancels any
     * pending eviction for it, because the resource has been re-requested. Returns true only for a
     * usable model resident in the current context generation.
     */
    fun preload(file: File): Boolean = synchronized(lock) {
        val key = keyFor(file) ?: return false
        pendingEvictions.remove(key)
        loadLocked(key, file, retryFailed = true) != null
    }

    fun isLoaded(file: File): Boolean = synchronized(lock) {
        val key = keyFor(file) ?: return false
        purgeStaleLocked()
        val entry = entries[key] ?: return false
        entry.generation == resourceOwner.contextGeneration && isUsable(entry.model)
    }

    /** Replaces the lease held by [owner]; an empty collection releases it. Any thread. */
    fun setLease(owner: Any, files: Collection<File>) {
        synchronized(lock) {
            val keys = files.mapNotNullTo(HashSet()) { keyFor(it) }
            if (keys.isEmpty()) leases.remove(owner) else leases[owner] = keys
        }
    }

    fun releaseLease(owner: Any) {
        synchronized(lock) { leases.remove(owner) }
    }

    fun isLeased(file: File): Boolean = synchronized(lock) {
        val key = keyFor(file) ?: return false
        leases.values.any { key in it }
    }

    /**
     * Requests eviction of [files]. Models that are leased or used in the current/previous frame are
     * kept and retried at later [beginFrame] calls. Returns the number evicted immediately.
     */
    fun evict(files: Collection<File>): Int = synchronized(lock) {
        purgeStaleLocked()
        var evicted = 0
        for (file in files) {
            val key = keyFor(file) ?: continue
            failedLoads.remove(key)
            val entry = entries[key] ?: continue
            if (canEvictLocked(key, entry)) {
                releaseLocked(key)
                pendingEvictions.remove(key)
                evicted++
            } else {
                pendingEvictions += key
            }
        }
        evicted
    }

    fun hasPendingEviction(file: File): Boolean = synchronized(lock) {
        val key = keyFor(file) ?: return false
        key in pendingEvictions
    }

    /** Context lost: drop every entry without GL deletes (handles died with the old context). */
    fun onContextLost() {
        synchronized(lock) {
            entries.clear()
            for (staged in stagedParsed.values) staged.recycleCpuBitmaps()
            stagedParsed.clear()
            failedLoads.clear()
            pendingEvictions.clear()
        }
    }

    /** Full teardown on the GL thread: queue every handle for deletion. Leases are kept. */
    fun releaseAll() {
        synchronized(lock) {
            for (entry in entries.values) entry.model.release(resourceOwner)
            entries.clear()
            for (staged in stagedParsed.values) staged.recycleCpuBitmaps()
            stagedParsed.clear()
            failedLoads.clear()
            pendingEvictions.clear()
        }
    }

    // ---------------------------------------------------------------------------------------------

    private fun loadLocked(key: ResourceKey, file: File, retryFailed: Boolean): GlbLoader.GlbModel? {
        purgeStaleLocked()
        val gen = resourceOwner.contextGeneration
        val existing = entries[key]
        if (existing != null && existing.generation == gen) {
            existing.lastUsedFrame = frameCounter
            return existing.model
        }
        if (!retryFailed && failedLoads[key] == gen) return null
        val staged = stagedParsed.remove(key)
        val uploader = parsedUploader
        val loaded = if (staged != null && uploader != null) {
            stagedUploadCount++
            try {
                uploader(staged)
            } catch (_: Throwable) {
                staged.recycleCpuBitmaps()
                null
            }
        } else {
            staged?.recycleCpuBitmaps()
            directLoaderCallCount++
            try {
                loader(file)
            } catch (_: Throwable) {
                null
            }
        }
        if (loaded == null || !isUsable(loaded)) {
            // Never cache a failed/empty model as a usable resource; release any partial handles.
            loaded?.release(resourceOwner)
            if (loaded == null) staged?.recycleCpuBitmaps()
            failedLoads[key] = gen
            return null
        }
        failedLoads.remove(key)
        onLoaded(loaded)
        entries[key] = Entry(loaded, gen, frameCounter)
        enforceBoundLocked(key)
        return loaded
    }

    private fun canEvictLocked(key: ResourceKey, entry: Entry): Boolean {
        if (leases.values.any { key in it }) return false
        return entry.lastUsedFrame < frameCounter - 1
    }

    private fun releaseLocked(key: ResourceKey) {
        val entry = entries.remove(key) ?: return
        if (entry.generation == resourceOwner.contextGeneration) {
            entry.model.release(resourceOwner)
        }
        evictionCount++
    }

    private fun enforceBoundLocked(justInserted: ResourceKey) {
        if (entries.size <= maxResidentModels) return
        val iterator = entries.entries.iterator()
        while (entries.size > maxResidentModels && iterator.hasNext()) {
            val (key, entry) = iterator.next()
            if (key == justInserted || !canEvictLocked(key, entry)) continue
            iterator.remove()
            if (entry.generation == resourceOwner.contextGeneration) entry.model.release(resourceOwner)
            pendingEvictions.remove(key)
            evictionCount++
        }
    }

    private fun purgeStaleLocked() {
        val gen = resourceOwner.contextGeneration
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.generation != gen) iterator.remove()
        }
        if (failedLoads.isNotEmpty()) failedLoads.entries.removeAll { it.value != gen }
    }
}
