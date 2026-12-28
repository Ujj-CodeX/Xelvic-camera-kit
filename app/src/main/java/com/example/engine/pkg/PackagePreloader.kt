package com.example.engine.pkg

import android.util.Log
import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.PlanCacheIdentity
import com.example.engine.capability.SelectivePreloadPlanner
import com.example.engine.capability.SelectivePreloadResult
import com.example.engine.contract.CertificationEvidenceRegistry
import com.example.engine.render.RenderGraph
import com.example.engine.render.TextureCache
import com.example.engine.scene.CompiledEffect
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

/**
 * PackagePreloader (README Section 15 & 21 Step 6):
 *
 * Preloads upcoming carousel filters in the background following the exact sequence:
 *   Validate -> Compile -> Decode -> Build GPU resources -> Warm shaders/pipelines
 *
 * Guarantees:
 * - Spreads large GPU uploads across frames on the GL thread (`stepGlUploads`).
 * - Filter switching replaces ONLY the active `CompiledEffect` and its GPU state;
 *   camera and tracker keep running with only requested tracker output flags updated.
 * - Any preload or activation failure leaves the previous active filter untouched
 *   and records an explicit failure reason.
 */
class PackagePreloader @JvmOverloads constructor(
    private val installer: PackageInstaller? = null,
    private val maxCachedEffects: Int = 12
) {
    companion object {
        private const val TAG = "PackagePreloader"
    }

    /**
     * X5.4: engine-approved evidence used when validating/compiling packages in preload paths
     * (kept in sync by FilterRepository; default EMPTY keeps legacy behavior).
     */
    var certificationEvidence: CertificationEvidenceRegistry = CertificationEvidenceRegistry.EMPTY

    enum class Stage {
        VALIDATED,
        COMPILED,
        DECODED,
        GPU_RESOURCES_BUILT,
        SHADERS_WARMED
    }

    sealed class PreloadResult {
        data class Success(
            val packageId: String,
            val effect: CompiledEffect,
            val completedStages: List<Stage>
        ) : PreloadResult()

        data class Failure(
            val packageId: String,
            val reason: String
        ) : PreloadResult()
    }

    data class TrackerOutputFlags(
        val requiresPose: Boolean,
        val requiresBlendshapes: Boolean,
        val requiredLandmarkCount: Int,
        val requestedBlendshapes: Set<String>
    )

    sealed class SwitchResult {
        data class Activated(
            val activeEffect: CompiledEffect,
            val trackerFlags: TrackerOutputFlags,
            val cameraRestarted: Boolean = false,
            val trackerRestarted: Boolean = false
        ) : SwitchResult()

        data class RolledBack(
            val preservedEffect: CompiledEffect?,
            val failedPackageId: String,
            val failureReason: String
        ) : SwitchResult()

        /** X5.1: xfilter/4 plan activation is being prepared/uploaded; not yet active. */
        data class Preparing(
            val activationGeneration: Long,
            val packageId: String
        ) : SwitchResult()
    }

    data class GpuPreloadTask(
        val packageId: String,
        val assetId: String,
        val assetType: String,
        val localPath: String,
        val maxTextureSize: Int,
        /** 0 = legacy preload task; >0 = XACA plan-activation task for that activation generation. */
        val activationGeneration: Long = 0L
    )

    private val ioExecutor = Executors.newSingleThreadExecutor()

    // Bounded LRU of preloaded CompiledEffects
    private val effectLru = object : LinkedHashMap<String, CompiledEffect>(maxCachedEffects + 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CompiledEffect>?): Boolean {
            return size > maxCachedEffects
        }
    }

    private val failureReasons = ConcurrentHashMap<String, String>()
    private val stageHistory = ConcurrentHashMap<String, MutableList<Stage>>()
    private val pendingGpuTasks = ConcurrentLinkedQueue<GpuPreloadTask>()
    private val packageGpuGeneration = ConcurrentHashMap<String, Int>()

    // X4.3 plan activation state. All reads/writes are guarded by activationLock; GPU tasks carry
    // their activation generation so a superseded preparation can never mark a newer one ready.
    private data class ActivationRecord(
        val generation: Long,
        val packageId: String,
        val pinnedPlan: ExecutionPlan,
        val effect: CompiledEffect,
        val requiredAssetIds: List<String>,
        val preparedContextGeneration: Int,
        val cacheKey: PlanCacheIdentity,
        val assetPaths: List<String>,
        var state: PlanActivationState,
        var readyContextGeneration: Int? = null,
        var failureReason: String? = null
    )

    private data class PlanCacheEntry(
        val key: PlanCacheIdentity,
        val effect: CompiledEffect,
        val assetPaths: List<String>
    )

    private val activationLock = Any()
    private var latestActivationGeneration: Long = 0L
    private val activationRecords = LinkedHashMap<Long, ActivationRecord>()
    private val activationFailures = LinkedHashMap<Long, String>()
    private val activationFailurePackageIds = LinkedHashMap<Long, String>()
    private var activePlanActivation: ActivePlanActivation? = null
    private val planCache = object : LinkedHashMap<PlanCacheIdentity, PlanCacheEntry>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PlanCacheIdentity, PlanCacheEntry>?): Boolean =
            size > 8
    }
    private val maxActivationHistory = 16

    @Volatile
    var isPaused: Boolean = false
        private set

    @Volatile
    var shadersWarmed: Boolean = false
        private set

    @Volatile
    var warmedContextGeneration: Int = -1
        private set

    fun onPause(textureCache: TextureCache? = null) {
        isPaused = true
        pendingGpuTasks.clear()
        synchronized(activationLock) {
            failPendingActivationOnPauseLocked("PackagePreloader paused during plan activation")
        }
        textureCache?.onPause()
    }

    fun onResume(textureCache: TextureCache? = null) {
        isPaused = false
        textureCache?.onResume()
    }

    fun shutdown() {
        isPaused = true
        pendingGpuTasks.clear()
        synchronized(activationLock) {
            failPendingActivationOnPauseLocked("PackagePreloader shut down during plan activation")
        }
        ioExecutor.shutdown()
    }

    val isShutdown: Boolean
        get() = ioExecutor.isShutdown

    fun getPreloaded(id: String): CompiledEffect? = synchronized(effectLru) { effectLru[id] }

    fun putPreloaded(id: String, effect: CompiledEffect) {
        synchronized(effectLru) {
            effectLru[id] = effect
        }
        failureReasons.remove(id)
    }

    fun getFailureReason(id: String): String? = failureReasons[id]

    fun getCompletedStages(id: String, currentContextGeneration: Int? = null): List<Stage> {
        val stages = stageHistory[id]?.toMutableList() ?: return emptyList()
        if (currentContextGeneration != null) {
            val builtGen = packageGpuGeneration[id]
            if (builtGen != null && builtGen != currentContextGeneration) {
                stages.remove(Stage.GPU_RESOURCES_BUILT)
                stages.remove(Stage.SHADERS_WARMED)
            }
        }
        return stages
    }

    /**
     * WS-7: generation-scoped warm-up readiness (D7). True only when the package's GPU resources
     * and shaders were built for [currentContextGeneration] — a stage left over from a previous
     * EGL context must not end the warm-up window early.
     */
    fun isWarmupReady(packageId: String, currentContextGeneration: Int): Boolean {
        if (currentContextGeneration < 0) return false
        val stages = getCompletedStages(packageId, currentContextGeneration)
        return Stage.GPU_RESOURCES_BUILT in stages && Stage.SHADERS_WARMED in stages
    }

    fun isPackageGpuValidForGeneration(packageId: String, currentContextGeneration: Int): Boolean {
        val builtGen = packageGpuGeneration[packageId] ?: return false
        return builtGen == currentContextGeneration
    }

    /**
     * Re-stages and rebuilds GPU resources on demand if a preloaded package's GPU objects were
     * created before an EGL context loss or ON_STOP GL release (`builtGen != currentGen`).
     */
    fun rebuildPackageGpuResourcesOnDemand(
        packageId: String,
        renderGraph: RenderGraph,
        tierMaxTextureSize: Int = 1024
    ): Boolean {
        val effect = getPreloaded(packageId) ?: return false
        val currentGen = renderGraph.resourceOwner.contextGeneration
        if (packageGpuGeneration[packageId] == currentGen) {
            return true
        }
        renderGraph.restoreEffectResourcesOnGlThread(effect, tierMaxTextureSize)
        if (warmedContextGeneration != currentGen || !shadersWarmed) {
            renderGraph.warmShaders()
            shadersWarmed = true
            warmedContextGeneration = currentGen
        }
        packageGpuGeneration[packageId] = currentGen
        val stages = stageHistory.getOrPut(packageId) { ArrayList() }
        if (!stages.contains(Stage.GPU_RESOURCES_BUILT)) {
            stages.add(Stage.GPU_RESOURCES_BUILT)
        }
        if (!stages.contains(Stage.SHADERS_WARMED)) {
            stages.add(Stage.SHADERS_WARMED)
        }
        return true
    }

    fun getPendingGpuUploadCount(): Int = pendingGpuTasks.size

    /**
     * Synchronous preload sequence for background workers or deterministic testing:
     * Validate -> Compile -> Decode -> Stage GPU resource tasks -> Mark for shader warming.
     */
    fun preloadSync(
        packageId: String,
        packageDir: File,
        textureCache: TextureCache? = null,
        tierMaxTextureSize: Int = 1024,
        executionPlan: ExecutionPlan? = null
    ): PreloadResult {
        if (isPaused) {
            val reason = "PackagePreloader is paused; skipping preload for '$packageId'"
            failureReasons[packageId] = reason
            return PreloadResult.Failure(packageId, reason)
        }
        val stages = ArrayList<Stage>()
        try {
            // 1-2. VALIDATE + COMPILE
            val compiled = when (val outcome = validateAndCompile(packageId, packageDir, "preload")) {
                is CompileOutcome.Failure -> {
                    failureReasons[packageId] = outcome.reason
                    return PreloadResult.Failure(packageId, outcome.reason)
                }
                is CompileOutcome.Success -> {
                    stages.add(Stage.VALIDATED)
                    stages.add(Stage.COMPILED)
                    outcome.effect
                }
            }

            if (isPaused) {
                val reason = "PackagePreloader paused before decode for '$packageId'"
                failureReasons[packageId] = reason
                return PreloadResult.Failure(packageId, reason)
            }

            // ExecutionPlan-driven selection: stage only assets required by the selected plan.
            // Legacy/xfilter/3 preloads (no plan) keep staging every declared asset.
            val selectivePlan = if (executionPlan != null) {
                when (val selection = SelectivePreloadPlanner.forExecutionPlan(executionPlan, compiled)) {
                    is SelectivePreloadResult.Invalid -> {
                        failureReasons[packageId] = selection.reason
                        return PreloadResult.Failure(packageId, selection.reason)
                    }
                    is SelectivePreloadResult.Ready -> selection.plan
                }
            } else {
                SelectivePreloadPlanner.legacyFullLoad(compiled)
            }
            val assetsToStage = if (selectivePlan.legacyFullLoad) {
                compiled.assets.values.toList()
            } else {
                selectivePlan.assetIds.mapNotNull { compiled.assets[it] }
            }

            // 3. DECODE (background CPU decode & staging)
            for (asset in assetsToStage) {
                if (isPaused) {
                    discardPendingGpuTasks(packageId)
                    val reason = "PackagePreloader paused during decode for '$packageId'"
                    failureReasons[packageId] = reason
                    return PreloadResult.Failure(packageId, reason)
                }
                when (asset.type) {
                    "image", "texture", "mask", "lut" -> {
                        val isLutAsset = com.example.engine.render.PostRenderer.isAssetUsedAsLut(compiled, asset.id)
                        textureCache?.preloadDecodeToStaging(asset.localPath, tierMaxTextureSize, isLut = isLutAsset)
                        pendingGpuTasks.add(
                            GpuPreloadTask(
                                packageId = packageId,
                                assetId = asset.id,
                                assetType = if (isLutAsset) "lut" else asset.type,
                                localPath = asset.localPath,
                                maxTextureSize = tierMaxTextureSize
                            )
                        )
                    }
                    "model", "glb" -> {
                        pendingGpuTasks.add(
                            GpuPreloadTask(
                                packageId = packageId,
                                assetId = asset.id,
                                assetType = "model",
                                localPath = asset.localPath,
                                maxTextureSize = tierMaxTextureSize
                            )
                        )
                    }
                }
            }
            if (isPaused) {
                discardPendingGpuTasks(packageId)
                val reason = "PackagePreloader paused during decode for '$packageId'"
                failureReasons[packageId] = reason
                return PreloadResult.Failure(packageId, reason)
            }
            stages.add(Stage.DECODED)

            val currentGen = textureCache?.resourceOwner?.contextGeneration ?: 0
            // If no GPU tasks were queued, mark GPU resources and shaders ready immediately
            if (pendingGpuTasks.none { it.packageId == packageId }) {
                stages.add(Stage.GPU_RESOURCES_BUILT)
                packageGpuGeneration[packageId] = currentGen
                if (shadersWarmed && warmedContextGeneration == currentGen) {
                    stages.add(Stage.SHADERS_WARMED)
                }
            }

            stageHistory[packageId] = stages
            putPreloaded(packageId, compiled)
            return PreloadResult.Success(packageId, compiled, stages.toList())
        } catch (e: Exception) {
            val reason = "Unexpected preload error for '$packageId': ${e.message}"
            failureReasons[packageId] = reason
            return PreloadResult.Failure(packageId, reason)
        }
    }

    /**
     * Asynchronous preload on background IO worker.
     */
    fun preload(
        packageId: String,
        packageDir: File? = null,
        textureCache: TextureCache? = null,
        tierMaxTextureSize: Int = 1024,
        onLoaded: (CompiledEffect?) -> Unit = {}
    ) {
        if (isPaused || ioExecutor.isShutdown) {
            onLoaded(null)
            return
        }
        val cached = getPreloaded(packageId)
        if (cached != null && packageDir == null) {
            onLoaded(cached)
            return
        }

        ioExecutor.execute {
            if (isPaused) {
                onLoaded(null)
                return@execute
            }
            val existing = getPreloaded(packageId)
            if (existing != null) {
                onLoaded(existing)
                return@execute
            }

            if (packageDir != null) {
                when (val res = preloadSync(packageId, packageDir, textureCache, tierMaxTextureSize)) {
                    is PreloadResult.Success -> onLoaded(res.effect)
                    is PreloadResult.Failure -> {
                        Log.w(TAG, "Preload failed for $packageId: ${res.reason}")
                        onLoaded(null)
                    }
                }
            } else {
                onLoaded(null)
            }
        }
    }

    /**
     * Preloads adjacent filters in the carousel in the background.
     */
    fun preloadCarouselNeighbors(
        carousel: List<Pair<String, File>>,
        selectedIndex: Int,
        radius: Int = 2,
        textureCache: TextureCache? = null,
        tierMaxTextureSize: Int = 1024
    ) {
        if (isPaused || carousel.isEmpty()) return
        val center = selectedIndex.coerceIn(0, carousel.size - 1)
        for (offset in 1..radius) {
            val nextIdx = center + offset
            if (nextIdx in carousel.indices) {
                val (id, dir) = carousel[nextIdx]
                preload(id, dir, textureCache, tierMaxTextureSize)
            }
            val prevIdx = center - offset
            if (prevIdx in carousel.indices) {
                val (id, dir) = carousel[prevIdx]
                preload(id, dir, textureCache, tierMaxTextureSize)
            }
        }
    }

    /**
     * Executed on the GL render thread once per frame:
     * 1. Warms shader programs/pipelines if not yet warmed for the current contextGeneration.
     * 2. Spreads staged texture and GLB GPU uploads across frames (`maxUploadsPerFrame`).
     *
     * WS-7: when [prioritizePackageId] is non-null (the Lens just selected, during its warm-up
     * window) only that package's pending tasks are drained — the newly selected Lens's own
     * resources finish first while preloaded neighbour packages wait, keeping unrelated uploads off
     * the switch frames. Null preserves the original FIFO order.
     */
    fun stepGlUploads(
        renderGraph: RenderGraph?,
        textureCache: TextureCache? = renderGraph?.textures,
        maxUploadsPerFrame: Int = 1,
        prioritizePackageId: String? = null
    ): Int {
        if (isPaused) return 0
        val budget = maxUploadsPerFrame.coerceAtLeast(1)
        val currentGen = renderGraph?.resourceOwner?.contextGeneration
            ?: textureCache?.resourceOwner?.contextGeneration
            ?: 0
        var workDone = 0

        if (!shadersWarmed || warmedContextGeneration != currentGen) {
            renderGraph?.warmShaders()
            shadersWarmed = true
            warmedContextGeneration = currentGen
            for (stages in stageHistory.values) {
                if (!stages.contains(Stage.SHADERS_WARMED)) {
                    stages.add(Stage.SHADERS_WARMED)
                }
            }
        }
        synchronized(activationLock) { updateActivationReadinessLocked(currentGen) }

        // 1. Drain up to `budget` staged texture uploads on the GL thread. WS-7: skipped while a
        // selected package is prioritized — that generic FIFO queue belongs to arbitrary packages
        // (preloaded neighbours); the prioritized tasks below upload exactly the selected Lens's
        // own textures via getOrLoad's bounded per-key path.
        if (prioritizePackageId == null && textureCache != null && textureCache.pendingUploadCount() > 0) {
            workDone += textureCache.stepFrameUploads(budget)
        }

        // 2. Process remaining budget from pendingGpuTasks
        while (workDone < budget) {
            val task = pollNextGpuTask(prioritizePackageId) ?: break
            if (task.activationGeneration > 0L) {
                // X4.3 plan-activation task: verify the upload really produced the GPU resource and
                // advance only that activation generation's readiness (never legacy package stages).
                val uploadSucceeded: Boolean = when (task.assetType) {
                    "image", "texture", "mask", "lut" -> {
                        val id = textureCache?.getOrLoad(
                            task.localPath,
                            task.maxTextureSize,
                            isLut = (task.assetType == "lut")
                        ) ?: 0
                        workDone++
                        textureCache != null && id != 0
                    }
                    "model" -> {
                        if (renderGraph != null) {
                            renderGraph.preloadModelOnGlThread(task.assetId, File(task.localPath))
                            workDone++
                            renderGraph.isModelLoaded(task.assetId)
                        } else {
                            workDone++
                            false
                        }
                    }
                    else -> {
                        workDone++
                        true
                    }
                }
                synchronized(activationLock) {
                    val record = activationRecords[task.activationGeneration]
                    if (!uploadSucceeded) {
                        if (record != null) {
                            failActivationLocked(record, "GPU upload failed for asset '${task.assetId}'")
                        }
                    } else {
                        updateActivationReadinessLocked(currentGen)
                    }
                }
            } else {
                when (task.assetType) {
                    "image", "texture", "mask", "lut" -> {
                        textureCache?.getOrLoad(task.localPath, task.maxTextureSize, isLut = (task.assetType == "lut"))
                        workDone++
                    }
                    "model" -> {
                        renderGraph?.preloadModelOnGlThread(task.assetId, File(task.localPath))
                        workDone++
                    }
                }

                // Record stage completion and generation when all legacy tasks for this package have drained
                if (pendingGpuTasks.none { it.packageId == task.packageId && it.activationGeneration == 0L }) {
                    packageGpuGeneration[task.packageId] = currentGen
                    val stages = stageHistory.getOrPut(task.packageId) { ArrayList() }
                    if (!stages.contains(Stage.GPU_RESOURCES_BUILT)) {
                        stages.add(Stage.GPU_RESOURCES_BUILT)
                    }
                    if (shadersWarmed && !stages.contains(Stage.SHADERS_WARMED)) {
                        stages.add(Stage.SHADERS_WARMED)
                    }
                }
            }
        }
        synchronized(activationLock) { updateActivationReadinessLocked(currentGen) }
        return workDone
    }

    /**
     * Convenience wrapper for callers that already selected an XACA ExecutionPlan. The plan must
     * belong to a compiled xfilter/4 package; legacy packages keep using [preloadSync].
     */
    fun preloadSyncForPlan(
        packageId: String,
        packageDir: File,
        executionPlan: ExecutionPlan,
        textureCache: TextureCache? = null,
        tierMaxTextureSize: Int = 1024
    ): PreloadResult = preloadSync(
        packageId = packageId,
        packageDir = packageDir,
        textureCache = textureCache,
        tierMaxTextureSize = tierMaxTextureSize,
        executionPlan = executionPlan
    )

    /**
     * X4.3: prepare a GPU-ready, generation-safe activation for an xfilter/4 [executionPlan].
     *
     * Validates/compiles the package, resolves the plan's selective asset closure, decodes/stages
     * only those assets and queues GPU upload tasks tagged with the new activation generation.
     * The currently active plan/filter is untouched; [activatePreparedPlan] is the only commit
     * point and requires every required upload to finish for the current EGL context generation.
     */
    fun preparePlanActivation(
        packageId: String,
        packageDir: File,
        executionPlan: ExecutionPlan,
        textureCache: TextureCache?,
        tierMaxTextureSize: Int = 1024
    ): PlanPreparationResult {
        val generation: Long
        val supersededAssetPaths: Set<String>
        val activeAssetPaths: Set<String>
        synchronized(activationLock) {
            generation = ++latestActivationGeneration
            supersededAssetPaths = supersedePendingActivationsLocked(generation)
            activeAssetPaths = activePlanActivation?.assetPaths?.toSet() ?: emptySet()
            if (isPaused) {
                val reason = "PackagePreloader is paused; skipping plan preparation for '$packageId'"
                failureReasons[packageId] = reason
                activationFailures[generation] = reason
                activationFailurePackageIds[generation] = packageId
                pruneActivationHistoryLocked()
                return PlanPreparationResult.Failed(generation, packageId, reason)
            }
        }
        // Superseded pending preparations must not leave staged/uploaded textures behind; shared
        // paths still owned by the active plan are retained until a replacement succeeds.
        val stalePendingPaths = supersededAssetPaths - activeAssetPaths
        if (textureCache != null && stalePendingPaths.isNotEmpty()) {
            textureCache.invalidateAssets(stalePendingPaths)
        }

        val stagedAssetPaths = ArrayList<String>()
        fun fail(reason: String): PlanPreparationResult.Failed {
            failureReasons[packageId] = reason
            val stalePaths = stagedAssetPaths.filter { it !in activeAssetPaths }.toSet()
            if (textureCache != null && stalePaths.isNotEmpty()) {
                textureCache.invalidateAssets(stalePaths)
            }
            synchronized(activationLock) {
                activationFailures[generation] = reason
                activationFailurePackageIds[generation] = packageId
                pruneActivationHistoryLocked()
            }
            return PlanPreparationResult.Failed(generation, packageId, reason)
        }

        val compiled = when (val outcome = validateAndCompile(packageId, packageDir, "planPrepare")) {
            is CompileOutcome.Failure -> return fail(outcome.reason)
            is CompileOutcome.Success -> outcome.effect
        }
        val selective = when (val selection = SelectivePreloadPlanner.forExecutionPlan(executionPlan, compiled)) {
            is SelectivePreloadResult.Invalid -> return fail(selection.reason)
            is SelectivePreloadResult.Ready -> selection.plan
        }
        if (isPaused) return fail("PackagePreloader paused during plan preparation for '$packageId'")

        val preparedContextGeneration = textureCache?.resourceOwner?.contextGeneration ?: 0
        val assetPaths = selective.assetIds.mapNotNull { id -> compiled.assets[id]?.localPath }
        val stagedTasks = ArrayList<GpuPreloadTask>()
        for (assetId in selective.assetIds) {
            val asset = compiled.assets[assetId]
                ?: return fail("ExecutionPlan required asset '$assetId' is missing from the compiled package")
            when (asset.type) {
                "image", "texture", "mask", "lut" -> {
                    if (textureCache == null) {
                        return fail("No TextureCache available for GPU staging of plan asset '${asset.id}'")
                    }
                    val isLutAsset = com.example.engine.render.PostRenderer.isAssetUsedAsLut(compiled, asset.id)
                    stagedAssetPaths += asset.localPath
                    val staged = textureCache.preloadDecodeToStaging(
                        asset.localPath,
                        tierMaxTextureSize,
                        isLut = isLutAsset
                    )
                    if (!staged) return fail("Failed to stage plan asset '${asset.id}' for decode")
                    stagedTasks.add(
                        GpuPreloadTask(
                            packageId = packageId,
                            assetId = asset.id,
                            assetType = if (isLutAsset) "lut" else asset.type,
                            localPath = asset.localPath,
                            maxTextureSize = tierMaxTextureSize,
                            activationGeneration = generation
                        )
                    )
                }
                "model", "glb" -> {
                    if (textureCache == null) {
                        return fail("No TextureCache/GL context available for GPU staging of plan model asset '${asset.id}'")
                    }
                    stagedAssetPaths += asset.localPath
                    stagedTasks.add(
                        GpuPreloadTask(
                            packageId = packageId,
                            assetId = asset.id,
                            assetType = "model",
                            localPath = asset.localPath,
                            maxTextureSize = tierMaxTextureSize,
                            activationGeneration = generation
                        )
                    )
                }
                else -> return fail("Unsupported plan asset type '${asset.type}' for asset '${asset.id}'")
            }
        }

        val cacheKey = PlanCacheIdentity.of(executionPlan, tierMaxTextureSize, preparedContextGeneration)
        val record = ActivationRecord(
            generation = generation,
            packageId = packageId,
            pinnedPlan = executionPlan.withActivationGeneration(generation),
            effect = compiled,
            requiredAssetIds = selective.assetIds,
            preparedContextGeneration = preparedContextGeneration,
            cacheKey = cacheKey,
            assetPaths = assetPaths,
            state = PlanActivationState.AWAITING_GPU_UPLOAD
        )
        val ticket: PlanActivationTicket
        synchronized(activationLock) {
            if (isPaused) {
                val reason = "PackagePreloader paused during plan preparation for '$packageId'"
                failureReasons[packageId] = reason
                activationFailures[generation] = reason
                activationFailurePackageIds[generation] = packageId
                return PlanPreparationResult.Failed(generation, packageId, reason)
            }
            if (generation != latestActivationGeneration) {
                val reason = "Activation generation $generation was superseded by $latestActivationGeneration"
                activationFailures[generation] = reason
                activationFailurePackageIds[generation] = packageId
                return PlanPreparationResult.Failed(generation, packageId, reason)
            }
            val contextNow = textureCache?.resourceOwner?.contextGeneration ?: 0
            if (contextNow != preparedContextGeneration) {
                val reason = "EGL context generation changed from $preparedContextGeneration to $contextNow " +
                    "during plan preparation for '$packageId'"
                failureReasons[packageId] = reason
                activationFailures[generation] = reason
                activationFailurePackageIds[generation] = packageId
                if (textureCache != null && assetPaths.isNotEmpty()) {
                    textureCache.invalidateAssets(assetPaths)
                }
                return PlanPreparationResult.Failed(generation, packageId, reason)
            }
            for (task in stagedTasks) pendingGpuTasks.add(task)
            activationRecords[generation] = record
            activationFailures.remove(generation)
            activationFailurePackageIds.remove(generation)
            updateActivationReadinessLocked(preparedContextGeneration)
            ticket = toTicketLocked(record)
            pruneActivationHistoryLocked()
        }
        return PlanPreparationResult.Prepared(ticket, compiled)
    }

    /**
     * X4.3 commit point: activates [activationGeneration] only when its plan's GPU resources are
     * ready for [currentContextGeneration] and the generation is still the latest request. Any
     * failure returns a rollback carrying [currentActive] untouched.
     */
    fun activatePreparedPlan(
        activationGeneration: Long,
        currentActive: CompiledEffect?,
        currentContextGeneration: Int,
        textureCache: TextureCache? = null
    ): PlanActivationResult = synchronized(activationLock) {
        val record = activationRecords[activationGeneration]
        if (record == null) {
            val reason = activationFailures[activationGeneration]
                ?: if (activationGeneration != latestActivationGeneration) {
                    "Activation generation $activationGeneration is stale; latest is $latestActivationGeneration"
                } else {
                    "Unknown activation generation $activationGeneration"
                }
            PlanActivationResult.RolledBack(
                preservedEffect = currentActive,
                failedPackageId = activationFailurePackageIds[activationGeneration]
                    ?: activePlanActivation?.packageId
                    ?: "",
                activationGeneration = activationGeneration,
                failureReason = reason
            )
        } else if (record.generation != latestActivationGeneration || record.state == PlanActivationState.SUPERSEDED) {
            PlanActivationResult.RolledBack(
                preservedEffect = currentActive,
                failedPackageId = record.packageId,
                activationGeneration = activationGeneration,
                failureReason = record.failureReason
                    ?: "Activation generation $activationGeneration is stale; latest is $latestActivationGeneration"
            )
        } else {
            when (record.state) {
                PlanActivationState.FAILED -> PlanActivationResult.RolledBack(
                    preservedEffect = currentActive,
                    failedPackageId = record.packageId,
                    activationGeneration = activationGeneration,
                    failureReason = record.failureReason ?: "Plan activation preparation failed"
                )

                PlanActivationState.AWAITING_GPU_UPLOAD -> PlanActivationResult.Pending(
                    activationGeneration = activationGeneration,
                    packageId = record.packageId,
                    remainingGpuUploads = remainingActivationTasksLocked(activationGeneration)
                )

                PlanActivationState.READY_FOR_ACTIVATION -> {
                    val readyGen = record.readyContextGeneration
                    if (currentContextGeneration < 0 ||
                        readyGen != currentContextGeneration ||
                        record.preparedContextGeneration != currentContextGeneration
                    ) {
                        val reason = "GPU resources ready for context generation " +
                            "${readyGen ?: record.preparedContextGeneration}, current context is $currentContextGeneration"
                        record.state = PlanActivationState.FAILED
                        record.failureReason = reason
                        failureReasons[record.packageId] = reason
                        activationFailures[record.generation] = reason
                        activationFailurePackageIds[record.generation] = record.packageId
                        PlanActivationResult.RolledBack(currentActive, record.packageId, activationGeneration, reason)
                    } else if (remainingActivationTasksLocked(activationGeneration) != 0 ||
                        !shadersWarmed || warmedContextGeneration != currentContextGeneration
                    ) {
                        PlanActivationResult.Pending(
                            activationGeneration = activationGeneration,
                            packageId = record.packageId,
                            remainingGpuUploads = remainingActivationTasksLocked(activationGeneration)
                        )
                    } else {
                        val previousActive = activePlanActivation
                        previousActive?.let { previous ->
                            activationRecords[previous.activationGeneration]?.let { previousRecord ->
                                if (previousRecord.generation != activationGeneration &&
                                    previousRecord.state == PlanActivationState.ACTIVATED
                                ) {
                                    previousRecord.state = PlanActivationState.SUPERSEDED
                                }
                            }
                        }
                        record.effect.reset()
                        val flags = trackerFlagsFor(record.effect)
                        putPreloaded(record.packageId, record.effect)
                        // Plan-scoped cache: one current entry per package; older plan identities
                        // and superseded package entries are dropped after the replacement commits.
                        planCache[record.cacheKey] = PlanCacheEntry(
                            key = record.cacheKey,
                            effect = record.effect,
                            assetPaths = record.assetPaths
                        )
                        val cacheIterator = planCache.entries.iterator()
                        while (cacheIterator.hasNext()) {
                            val entry = cacheIterator.next().value
                            if (entry.key != record.cacheKey &&
                                (entry.key.packageId == record.packageId ||
                                    entry.key == previousActive?.cacheKey)
                            ) {
                                cacheIterator.remove()
                            }
                        }
                        record.state = PlanActivationState.ACTIVATED
                        activePlanActivation = ActivePlanActivation(
                            activationGeneration = activationGeneration,
                            packageId = record.packageId,
                            plan = record.pinnedPlan,
                            effect = record.effect,
                            trackerFlags = flags,
                            cacheKey = record.cacheKey,
                            assetPaths = record.assetPaths
                        )
                        // Retain previous-plan GL resources until this replacement has committed.
                        val stalePaths = previousActive?.assetPaths
                            ?.filter { it !in record.assetPaths }
                            ?.toSet()
                            ?: emptySet()
                        if (textureCache != null && stalePaths.isNotEmpty()) {
                            textureCache.invalidateAssets(stalePaths)
                        }
                        PlanActivationResult.Activated(
                            activeEffect = record.effect,
                            plan = record.pinnedPlan,
                            trackerFlags = flags,
                            activationGeneration = activationGeneration,
                            cameraRestarted = false,
                            trackerRestarted = false
                        )
                    }
                }

                PlanActivationState.ACTIVATED -> {
                    val flags = activePlanActivation
                        ?.takeIf { it.activationGeneration == activationGeneration }
                        ?.trackerFlags ?: trackerFlagsFor(record.effect)
                    PlanActivationResult.Activated(
                        activeEffect = record.effect,
                        plan = record.pinnedPlan,
                        trackerFlags = flags,
                        activationGeneration = activationGeneration,
                        cameraRestarted = false,
                        trackerRestarted = false
                    )
                }

                PlanActivationState.SUPERSEDED -> PlanActivationResult.RolledBack(
                    preservedEffect = currentActive,
                    failedPackageId = record.packageId,
                    activationGeneration = activationGeneration,
                    failureReason = record.failureReason ?: "Activation generation $activationGeneration was superseded"
                )
            }
        }
    }

    fun activatePreparedPlan(
        activationGeneration: Long,
        currentActive: CompiledEffect?,
        textureCache: TextureCache
    ): PlanActivationResult = activatePreparedPlan(
        activationGeneration,
        currentActive,
        textureCache.resourceOwner.contextGeneration,
        textureCache
    )

    fun getLatestActivationGeneration(): Long = synchronized(activationLock) { latestActivationGeneration }

    /** Plan/resource/EGL-generation-scoped effect lookup; never returns another plan's effect. */
    fun getPreloadedForPlan(cacheKey: PlanCacheIdentity): CompiledEffect? = synchronized(activationLock) {
        planCache[cacheKey]?.effect
    }

    fun getPlanCacheSize(): Int = synchronized(activationLock) { planCache.size }

    /** Cancels the latest pending plan activation and discards its stale upload tasks. */
    fun cancelPendingPlanActivation(
        reason: String = "Cancelled",
        textureCache: TextureCache? = null
    ): Boolean = synchronized(activationLock) {
        val record = activationRecords[latestActivationGeneration] ?: return false
        if (record.state == PlanActivationState.AWAITING_GPU_UPLOAD ||
            record.state == PlanActivationState.READY_FOR_ACTIVATION
        ) {
            val activePaths = activePlanActivation?.assetPaths?.toSet() ?: emptySet()
            failActivationLocked(record, reason)
            val stalePaths = record.assetPaths.filter { it !in activePaths }.toSet()
            if (textureCache != null && stalePaths.isNotEmpty()) {
                textureCache.invalidateAssets(stalePaths)
            }
            true
        } else {
            false
        }
    }

    fun getActivationTicket(generation: Long): PlanActivationTicket? = synchronized(activationLock) {
        activationRecords[generation]?.let { toTicketLocked(it) }
    }

    fun getActivePlanActivation(): ActivePlanActivation? = synchronized(activationLock) {
        activePlanActivation
    }

    private fun trackerFlagsFor(effect: CompiledEffect): TrackerOutputFlags = TrackerOutputFlags(
        requiresPose = effect.requiresPose,
        requiresBlendshapes = effect.requiresBlendshapes,
        requiredLandmarkCount = effect.requiredLandmarkCount,
        requestedBlendshapes = effect.requestedBlendshapes
    )

    private fun toTicketLocked(record: ActivationRecord): PlanActivationTicket = PlanActivationTicket(
        activationGeneration = record.generation,
        packageId = record.packageId,
        plan = record.pinnedPlan,
        requiredAssetIds = record.requiredAssetIds.toList(),
        state = record.state,
        preparedContextGeneration = record.preparedContextGeneration,
        readyContextGeneration = record.readyContextGeneration,
        remainingGpuUploads = remainingActivationTasksLocked(record.generation),
        failureReason = record.failureReason,
        cacheKey = record.cacheKey
    )

    private fun remainingActivationTasksLocked(generation: Long): Int =
        pendingGpuTasks.count { it.activationGeneration == generation }

    private fun supersedePendingActivationsLocked(newGeneration: Long): Set<String> {
        val superseded = HashSet<Long>()
        val supersededAssetPaths = HashSet<String>()
        for (record in activationRecords.values) {
            if (record.generation != newGeneration &&
                (record.state == PlanActivationState.AWAITING_GPU_UPLOAD ||
                    record.state == PlanActivationState.READY_FOR_ACTIVATION)
            ) {
                record.state = PlanActivationState.SUPERSEDED
                record.failureReason = "Superseded by activation generation $newGeneration"
                superseded += record.generation
                supersededAssetPaths += record.assetPaths
            }
        }
        if (superseded.isNotEmpty()) discardPendingGpuTasksForGenerations(superseded)
        return supersededAssetPaths
    }

    private fun updateActivationReadinessLocked(currentContextGeneration: Int) {
        val record = activationRecords[latestActivationGeneration] ?: return
        if (record.generation != latestActivationGeneration) return
        when (record.state) {
            PlanActivationState.AWAITING_GPU_UPLOAD -> {
                if (record.preparedContextGeneration != currentContextGeneration) {
                    failActivationLocked(
                        record,
                        "EGL context generation changed from ${record.preparedContextGeneration} " +
                            "to $currentContextGeneration during activation preparation"
                    )
                    return
                }
                if (remainingActivationTasksLocked(record.generation) != 0) return
                if (!shadersWarmed || warmedContextGeneration != currentContextGeneration) return
                record.readyContextGeneration = currentContextGeneration
                record.state = PlanActivationState.READY_FOR_ACTIVATION
            }

            PlanActivationState.READY_FOR_ACTIVATION -> {
                if (record.readyContextGeneration != currentContextGeneration) {
                    failActivationLocked(
                        record,
                        "EGL context generation changed from ${record.readyContextGeneration} " +
                            "to $currentContextGeneration after readiness"
                    )
                }
            }

            else -> Unit
        }
    }

    private fun failActivationLocked(record: ActivationRecord, reason: String) {
        record.state = PlanActivationState.FAILED
        record.failureReason = reason
        failureReasons[record.packageId] = reason
        activationFailures[record.generation] = reason
        activationFailurePackageIds[record.generation] = record.packageId
        discardPendingGpuTasksForGenerations(setOf(record.generation))
    }

    private fun failPendingActivationOnPauseLocked(reason: String) {
        val record = activationRecords[latestActivationGeneration]
        if (record != null &&
            (record.state == PlanActivationState.AWAITING_GPU_UPLOAD ||
                record.state == PlanActivationState.READY_FOR_ACTIVATION)
        ) {
            record.state = PlanActivationState.FAILED
            record.failureReason = reason
            failureReasons[record.packageId] = reason
            activationFailures[record.generation] = reason
            activationFailurePackageIds[record.generation] = record.packageId
        }
    }

    private fun discardPendingGpuTasksForGenerations(generations: Set<Long>) {
        if (generations.isEmpty()) return
        val iterator = pendingGpuTasks.iterator()
        while (iterator.hasNext()) {
            val task = iterator.next()
            if (task.activationGeneration > 0L && task.activationGeneration in generations) {
                iterator.remove()
            }
        }
    }

    private fun pruneActivationHistoryLocked() {
        while (activationRecords.size > maxActivationHistory) {
            val oldest = activationRecords.keys.firstOrNull { it != latestActivationGeneration } ?: break
            activationRecords.remove(oldest)
        }
        while (activationFailures.size > maxActivationHistory) {
            val oldest = activationFailures.keys.firstOrNull { it != latestActivationGeneration } ?: break
            activationFailures.remove(oldest)
            activationFailurePackageIds.remove(oldest)
        }
    }

    private sealed class CompileOutcome {
        data class Success(val effect: CompiledEffect) : CompileOutcome()
        data class Failure(val reason: String) : CompileOutcome()
    }

    private fun validateAndCompile(
        packageId: String,
        packageDir: File,
        logAction: String
    ): CompileOutcome {
        if (!packageDir.exists() || !packageDir.isDirectory) {
            return CompileOutcome.Failure("Package directory missing for '$packageId': ${packageDir.path}")
        }
        val manifestFile = File(packageDir, "manifest.json")
        if (!manifestFile.exists()) {
            return CompileOutcome.Failure("Missing manifest.json in package '$packageId'")
        }
        val manifestJson = try {
            JSONObject(manifestFile.readText())
        } catch (e: Exception) {
            return CompileOutcome.Failure("Invalid JSON in manifest for '$packageId': ${e.message}")
        }
        val manifestVal = PackageValidator.validateManifest(manifestJson, certificationEvidence)
        if (!manifestVal.isValid) {
            return CompileOutcome.Failure(
                manifestVal.errorReason ?: "Manifest validation failed for '$packageId'"
            )
        }
        for (warning in manifestVal.warnings) Log.w(TAG, "$logAction $packageId: $warning")

        val assetsArr = manifestJson.optJSONArray("assets")
        if (assetsArr != null) {
            for (i in 0 until assetsArr.length()) {
                val a = assetsArr.getJSONObject(i)
                val assetPath = a.optString("path", "").ifEmpty { a.optString("uri", "") }
                if (assetPath.isBlank()) {
                    return CompileOutcome.Failure(
                        "Missing asset path/uri in package '$packageId' (asset $i)"
                    )
                }
                val assetFile = File(packageDir, assetPath)
                val sha = a.optString("sha256", null)
                val bytes = if (a.has("bytes")) a.getLong("bytes") else null
                val assetVal = PackageValidator.validateAssetFile(assetFile, sha, bytes)
                if (!assetVal.isValid) {
                    return CompileOutcome.Failure(
                        assetVal.errorReason ?: "Asset validation failed for $assetPath"
                    )
                }
            }
        }
        val contentVal = PackageBudgets.validateContent(manifestJson, packageDir)
        if (!contentVal.isValid) {
            return CompileOutcome.Failure(
                contentVal.errorReason ?: "Package budget check failed for '$packageId'"
            )
        }
        for (warning in contentVal.warnings) Log.w(TAG, "$logAction $packageId: $warning")

        val compiled = try {
            Compiler.compile(manifestJson, packageDir, certificationEvidence = certificationEvidence)
        } catch (e: Exception) {
            return CompileOutcome.Failure("Compilation failed for '$packageId': ${e.message}")
        }
        return CompileOutcome.Success(compiled)
    }

    private fun discardPendingGpuTasks(packageId: String) {
        val iterator = pendingGpuTasks.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().packageId == packageId) iterator.remove()
        }
    }

    /**
     * WS-7: with a [prioritizePackageId] only that package's next pending task is selected (other
     * packages are skipped, not drained); null keeps the original FIFO order.
     */
    private fun pollNextGpuTask(prioritizePackageId: String?): GpuPreloadTask? {
        if (prioritizePackageId == null) return pendingGpuTasks.poll()
        val iterator = pendingGpuTasks.iterator()
        while (iterator.hasNext()) {
            val task = iterator.next()
            if (task.packageId == prioritizePackageId) {
                iterator.remove()
                return task
            }
        }
        return null
    }

    /**
     * Switches the active filter without restarting the camera or face tracker (README Section 3 & 15).
     * If the target filter failed validation/compilation or cannot be loaded, preserves `currentActive`
     * and returns `SwitchResult.RolledBack` with an explicit failure reason.
     */
    fun switchFilter(
        targetPackageId: String,
        targetPackageDir: File?,
        currentActive: CompiledEffect?,
        textureCache: TextureCache? = null,
        tierMaxTextureSize: Int = 1024
    ): SwitchResult {
        var effect = getPreloaded(targetPackageId)
        if (effect == null && targetPackageDir != null) {
            when (val res = preloadSync(targetPackageId, targetPackageDir, textureCache, tierMaxTextureSize)) {
                is PreloadResult.Success -> effect = res.effect
                is PreloadResult.Failure -> {
                    return SwitchResult.RolledBack(
                        preservedEffect = currentActive,
                        failedPackageId = targetPackageId,
                        failureReason = res.reason
                    )
                }
            }
        }

        if (effect == null) {
            val reason = failureReasons[targetPackageId] ?: "Filter '$targetPackageId' is not preloaded or valid"
            return SwitchResult.RolledBack(
                preservedEffect = currentActive,
                failedPackageId = targetPackageId,
                failureReason = reason
            )
        }

        effect.reset()
        val flags = TrackerOutputFlags(
            requiresPose = effect.requiresPose,
            requiresBlendshapes = effect.requiresBlendshapes,
            requiredLandmarkCount = effect.requiredLandmarkCount,
            requestedBlendshapes = effect.requestedBlendshapes
        )
        return SwitchResult.Activated(
            activeEffect = effect,
            trackerFlags = flags,
            cameraRestarted = false,
            trackerRestarted = false
        )
    }
}
