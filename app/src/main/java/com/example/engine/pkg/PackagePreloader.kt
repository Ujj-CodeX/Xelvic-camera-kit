package com.example.engine.pkg

import android.util.Log
import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.ExecutionPlanBinder
import com.example.engine.capability.ExecutionPlanBindingResult
import com.example.engine.capability.PlanCacheIdentity
import com.example.engine.capability.SelectivePreloadPlan
import com.example.engine.capability.SelectivePreloadPlanner
import com.example.engine.capability.SelectivePreloadResult
import com.example.engine.contract.CertificationEvidenceRegistry
import com.example.engine.perception.MultiFaceSupport
import com.example.engine.render.AnimationCapacity
import com.example.engine.render.GlbLoader
import com.example.engine.render.GlbModelCache
import com.example.engine.render.RenderGraph
import com.example.engine.render.TextureCache
import com.example.engine.scene.CompiledEffect
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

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
        /**
         * A10: default per-frame GL-thread upload time budget (2.0 ms). Always permits at least
         * one upload per frame for forward progress, then stops immediately once elapsed upload
         * work reaches this budget so frame pacing stays bounded.
         */
        const val DEFAULT_MAX_UPLOAD_BUDGET_NS = 2_000_000L
        private val planPrepThreadCounter = AtomicInteger(0)
    }

    /** A10: measured telemetry for the most recent [stepGlUploads] frame step. */
    data class UploadStepMetrics(
        val uploadsExecuted: Int,
        val elapsedNs: Long,
        val budgetNs: Long,
        val stoppedByTimeBudget: Boolean,
        val prioritizedActivationGeneration: Long?
    )

    /** A10: injectable monotonic clock for deterministic upload time-budget testing. */
    @Volatile
    var nanoTimeProvider: () -> Long = { System.nanoTime() }

    /** A10: measured metrics from the last [stepGlUploads] execution. */
    @Volatile
    var lastUploadStepMetrics: UploadStepMetrics? = null
        private set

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
    /**
     * A10: dedicated background executor for XACA plan CPU preparation (validation, SHA-256
     * hashing, compilation, texture decoding, GLB CPU parsing), isolated from carousel-neighbor
     * [ioExecutor] work so neighbor preloads can never stall a user-initiated switch.
     */
    private val planPrepExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Xelvic-PlanPrep-${planPrepThreadCounter.incrementAndGet()}").apply {
            isDaemon = true
        }
    }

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
    /** A10: reserved generations whose async CPU preparation is currently in-flight off UI/GL. */
    private val inFlightPreparationPackages = LinkedHashMap<Long, String>()
    private val activationFailures = LinkedHashMap<Long, String>()
    private val activationFailurePackageIds = LinkedHashMap<Long, String>()
    private var activePlanActivation: ActivePlanActivation? = null
    private val planCache = object : LinkedHashMap<PlanCacheIdentity, PlanCacheEntry>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PlanCacheIdentity, PlanCacheEntry>?): Boolean =
            size > 8
    }
    /** A02: model paths retired by superseded/cancelled/replaced plans; drained on the GL thread. */
    private val pendingModelEvictions = LinkedHashSet<String>()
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
            inFlightPreparationPackages.clear()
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
            inFlightPreparationPackages.clear()
        }
        ioExecutor.shutdown()
        planPrepExecutor.shutdown()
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
     * WS-7 / A10-B: generation- and context-scoped warm-up readiness (D7).
     * True only when shaders are genuinely warmed for [currentContextGeneration] AND:
     * - for an active XACA plan, its [ActivationRecord] is `ACTIVATED` with
     *   `readyContextGeneration == currentContextGeneration` (and no newer plan for the same
     *   package is awaiting GPU upload), OR
     * - for a legacy package, its GPU resources and shaders were built for
     *   [currentContextGeneration].
     * Never fakes readiness on context loss or missing uploads.
     */
    fun isWarmupReady(packageId: String, currentContextGeneration: Int): Boolean {
        if (currentContextGeneration < 0) return false
        if (!shadersWarmed || warmedContextGeneration != currentContextGeneration) return false
        val xacaReady: Boolean? = synchronized(activationLock) {
            val inFlightPkg = inFlightPreparationPackages[latestActivationGeneration]
            if (inFlightPkg != null && inFlightPkg == packageId) {
                false
            } else {
                val latestRecord = activationRecords[latestActivationGeneration]
                if (latestRecord != null &&
                    latestRecord.packageId == packageId &&
                    (latestRecord.state == PlanActivationState.AWAITING_GPU_UPLOAD ||
                        latestRecord.state == PlanActivationState.READY_FOR_ACTIVATION)
                ) {
                    false
                } else {
                    val active = activePlanActivation
                    if (active != null && active.packageId == packageId) {
                        val record = activationRecords[active.activationGeneration]
                        record != null &&
                            record.state == PlanActivationState.ACTIVATED &&
                            record.readyContextGeneration == currentContextGeneration
                    } else {
                        null
                    }
                }
            }
        }
        if (xacaReady != null) return xacaReady
        val stages = getCompletedStages(packageId, currentContextGeneration)
        return Stage.GPU_RESOURCES_BUILT in stages && Stage.SHADERS_WARMED in stages
    }

    /**
     * A10-B: after EGL context recreation genuinely restores the active XACA plan's closure
     * assets and shaders on the new context generation, verifies every required asset is resident
     * in [renderGraph] before updating [ActivationRecord.readyContextGeneration]. Never fakes
     * readiness if shaders or any required texture/model failed to restore.
     */
    fun syncActivePlanReadinessAfterContextRestore(renderGraph: RenderGraph): Boolean {
        val currentGen = renderGraph.resourceOwner.contextGeneration
        if (currentGen < 0) return false
        if (!renderGraph.areGlResourcesAllocated || renderGraph.allocatedContextGeneration != currentGen) {
            return false
        }
        val active = synchronized(activationLock) { activePlanActivation } ?: return false
        val closure = active.effect.executionClosure
        val requiredAssets = active.effect.assets.values.filter { asset ->
            closure == null || closure.containsAsset(asset.id)
        }
        for (asset in requiredAssets) {
            when (asset.type) {
                "texture", "mask", "image", "lut" -> {
                    val entry = renderGraph.textures.getEntryForPath(asset.localPath)
                    if (entry == null || entry.contextGeneration != currentGen || entry.textureId == 0) {
                        return false
                    }
                }
                "model", "glb" -> {
                    if (!renderGraph.isModelResourceLoaded(asset.localPath)) {
                        return false
                    }
                }
            }
        }
        shadersWarmed = true
        warmedContextGeneration = currentGen
        return synchronized(activationLock) {
            val live = activePlanActivation
            val record = live?.let { activationRecords[it.activationGeneration] }
            if (live != null &&
                live.activationGeneration == active.activationGeneration &&
                record != null &&
                record.state == PlanActivationState.ACTIVATED
            ) {
                record.readyContextGeneration = currentGen
                true
            } else {
                false
            }
        }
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
            val compiled = when (val outcome = validateAndCompile(packageId, packageDir, "preload") { isPaused }) {
                is CompileOutcome.Cancelled -> {
                    val reason = "PackagePreloader paused during validation/compile for '$packageId'"
                    failureReasons[packageId] = reason
                    return PreloadResult.Failure(packageId, reason)
                }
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

            // A03: ExecutionPlan-driven binding & selective resource closure.
            // Legacy/xfilter/3 preloads (no plan) keep staging every declared asset.
            val boundEffect: CompiledEffect
            val selectivePlan: SelectivePreloadPlan
            if (executionPlan != null) {
                when (val binding = ExecutionPlanBinder.bind(executionPlan, compiled)) {
                    is ExecutionPlanBindingResult.Invalid -> {
                        failureReasons[packageId] = binding.reason
                        return PreloadResult.Failure(packageId, binding.reason)
                    }
                    is ExecutionPlanBindingResult.Bound -> {
                        boundEffect = binding.effect
                        selectivePlan = binding.preloadPlan
                    }
                }
            } else {
                boundEffect = compiled
                selectivePlan = SelectivePreloadPlanner.legacyFullLoad(compiled)
            }
            val assetsToStage = if (selectivePlan.legacyFullLoad) {
                boundEffect.assets.values.toList()
            } else {
                selectivePlan.assetIds.mapNotNull { boundEffect.assets[it] }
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
                        val isLutAsset = com.example.engine.render.PostRenderer.isAssetUsedAsLut(boundEffect, asset.id)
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
            putPreloaded(packageId, boundEffect)
            return PreloadResult.Success(packageId, boundEffect, stages.toList())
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

    /** A10: true when the latest XACA activation has pending GPU uploads awaiting GL frames. */
    fun hasPendingActivationUploads(): Boolean = synchronized(activationLock) {
        val latestGen = latestActivationGeneration
        if (latestGen <= 0L) return false
        val record = activationRecords[latestGen] ?: return false
        record.state == PlanActivationState.AWAITING_GPU_UPLOAD &&
            remainingActivationTasksLocked(latestGen) > 0
    }

    /**
     * Executed on the GL render thread once per frame:
     * 1. Warms shader programs/pipelines if not yet warmed for the current contextGeneration.
     * 2. Spreads staged texture and GLB GPU uploads across frames bounded by BOTH count
     *    ([maxUploadsPerFrame]) and measured elapsed time ([maxUploadBudgetNs]).
     *
     * A10-B / A10: pending XACA activation uploads strictly preempt old active-filter warm-up and
     * neighbor preload queues; at least one upload executes per frame for forward progress, after
     * which elapsed upload time is checked against [maxUploadBudgetNs].
     */
    fun stepGlUploads(
        renderGraph: RenderGraph?,
        textureCache: TextureCache? = renderGraph?.textures,
        maxUploadsPerFrame: Int = 1,
        prioritizePackageId: String? = null,
        maxUploadBudgetNs: Long = 0L
    ): Int {
        if (isPaused) return 0
        val budget = maxUploadsPerFrame.coerceAtLeast(1)
        val stepStartNs = nanoTimeProvider()
        val currentGen = renderGraph?.resourceOwner?.contextGeneration
            ?: textureCache?.resourceOwner?.contextGeneration
            ?: 0
        var workDone = 0
        var stoppedByTimeBudget = false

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
        val failedPathsBeforeStep: Set<String>
        val initialPendingPlanGen: Long?
        synchronized(activationLock) {
            failedPathsBeforeStep = updateActivationReadinessLocked(currentGen)
            discardStaleActivationGpuTasksLocked()
            initialPendingPlanGen = latestPendingActivationGenerationLocked(currentGen)
        }
        if (failedPathsBeforeStep.isNotEmpty()) {
            retirePlanResources(failedPathsBeforeStep, textureCache, renderGraph?.modelCache)
        }

        if (initialPendingPlanGen != null) {
            // A10-B: a pending XACA plan activation takes strict priority over BOTH generic
            // neighbor staged texture uploads (textureCache.stepFrameUploads) AND an old active
            // filter's warm-up prioritizePackageId so switching during warm-up is never starved.
            while (workDone < budget) {
                if (workDone > 0 && maxUploadBudgetNs > 0L &&
                    (nanoTimeProvider() - stepStartNs) >= maxUploadBudgetNs
                ) {
                    stoppedByTimeBudget = true
                    break
                }
                val activePendingGen = synchronized(activationLock) {
                    discardStaleActivationGpuTasksLocked()
                    latestPendingActivationGenerationLocked(currentGen)
                } ?: break
                val task = pollNextActivationGpuTask(activePendingGen) ?: break
                // Re-verify generation currency immediately before uploading so a concurrent
                // A->B->C supersession never consumes budget or uploads stale generation assets.
                val stillCurrent = synchronized(activationLock) {
                    isPendingActivationCurrentLocked(task.activationGeneration, currentGen)
                }
                if (!stillCurrent) {
                    synchronized(activationLock) { discardStaleActivationGpuTasksLocked() }
                    continue
                }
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
                            val loaded = renderGraph.preloadModelOnGlThread(task.assetId, File(task.localPath))
                            workDone++
                            loaded && renderGraph.isModelResourceLoaded(task.localPath)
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
                val failedPathsOnTask: Set<String> = synchronized(activationLock) {
                    val record = activationRecords[task.activationGeneration]
                    if (record != null &&
                        record.generation == latestActivationGeneration &&
                        record.state == PlanActivationState.AWAITING_GPU_UPLOAD
                    ) {
                        if (!uploadSucceeded) {
                            failActivationLocked(record, "GPU upload failed for asset '${task.assetId}'")
                            record.assetPaths.toSet()
                        } else {
                            updateActivationReadinessLocked(currentGen)
                        }
                    } else {
                        discardStaleActivationGpuTasksLocked()
                        emptySet()
                    }
                }
                if (failedPathsOnTask.isNotEmpty()) {
                    retirePlanResources(failedPathsOnTask, textureCache, renderGraph?.modelCache)
                }
            }
        } else {
            // Legacy WS-7 warm-up path (preserved until standalone XACA cutover):
            // 1. Drain up to `budget` staged texture uploads on the GL thread when no legacy
            //    package warm-up is prioritizing a specific package.
            if (prioritizePackageId == null && textureCache != null && textureCache.pendingUploadCount() > 0) {
                while (workDone < budget && textureCache.pendingUploadCount() > 0) {
                    if (workDone > 0 && maxUploadBudgetNs > 0L &&
                        (nanoTimeProvider() - stepStartNs) >= maxUploadBudgetNs
                    ) {
                        stoppedByTimeBudget = true
                        break
                    }
                    val stepped = textureCache.stepFrameUploads(1)
                    if (stepped <= 0) break
                    workDone += stepped
                }
            }

            // 2. Process remaining budget from legacy pendingGpuTasks (stale activation tasks are
            //    never executed here).
            while (workDone < budget) {
                if (workDone > 0 && maxUploadBudgetNs > 0L &&
                    (nanoTimeProvider() - stepStartNs) >= maxUploadBudgetNs
                ) {
                    stoppedByTimeBudget = true
                    break
                }
                val task = pollNextLegacyGpuTask(prioritizePackageId) ?: break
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
        val failedPathsAfterStep: Set<String> = synchronized(activationLock) {
            val failed = updateActivationReadinessLocked(currentGen)
            discardStaleActivationGpuTasksLocked()
            failed
        }
        if (failedPathsAfterStep.isNotEmpty()) {
            retirePlanResources(failedPathsAfterStep, textureCache, renderGraph?.modelCache)
        }
        textureCache?.drainPendingInvalidations()
        drainPendingModelEvictions(renderGraph)
        val totalElapsedNs = (nanoTimeProvider() - stepStartNs).coerceAtLeast(0L)
        lastUploadStepMetrics = UploadStepMetrics(
            uploadsExecuted = workDone,
            elapsedNs = totalElapsedNs,
            budgetNs = maxUploadBudgetNs,
            stoppedByTimeBudget = stoppedByTimeBudget,
            prioritizedActivationGeneration = initialPendingPlanGen
        )
        return workDone
    }

    /** A02: GL-thread drain of retired model paths; leases & in-flight frames stay protected. */
    private fun drainPendingModelEvictions(renderGraph: RenderGraph?) {
        if (renderGraph == null) return
        val toEvict: List<String> = synchronized(activationLock) {
            if (pendingModelEvictions.isEmpty()) return
            val keep = HashSet<String>()
            activePlanActivation?.assetPaths?.let { keep.addAll(it) }
            for (record in activationRecords.values) {
                if (record.state == PlanActivationState.AWAITING_GPU_UPLOAD ||
                    record.state == PlanActivationState.READY_FOR_ACTIVATION
                ) {
                    keep.addAll(record.assetPaths)
                }
            }
            val list = pendingModelEvictions.filter { it !in keep }
            pendingModelEvictions.clear()
            list
        }
        if (toEvict.isNotEmpty()) {
            renderGraph.evictModelResources(toEvict)
        }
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
     * A10: result of reserving a new activation generation for off-UI-thread async preparation.
     * Callers must retire [stalePendingAssetPaths] outside upper-layer locks.
     */
    data class ReservedActivationGeneration(
        val generation: Long,
        val stalePendingAssetPaths: Set<String>,
        val pausedFailureReason: String? = null
    )

    /**
     * A10: reserves a monotonic activation generation atomically under [activationLock],
     * superseding any previous pending or in-flight preparation so stale workers cancel promptly.
     * Does ZERO disk/CPU/GPU work and never touches the active plan.
     */
    fun reserveActivationGeneration(packageId: String): ReservedActivationGeneration = synchronized(activationLock) {
        val generation = ++latestActivationGeneration
        val supersededAssetPaths = supersedePendingActivationsLocked(generation)
        inFlightPreparationPackages.clear()
        val activeAssetPaths = activePlanActivation?.assetPaths?.toSet() ?: emptySet()
        val stalePendingPaths = supersededAssetPaths - activeAssetPaths
        if (isPaused) {
            val reason = "PackagePreloader is paused; skipping plan preparation for '$packageId'"
            failureReasons[packageId] = reason
            activationFailures[generation] = reason
            activationFailurePackageIds[generation] = packageId
            pruneActivationHistoryLocked()
            ReservedActivationGeneration(generation, stalePendingPaths, pausedFailureReason = reason)
        } else {
            inFlightPreparationPackages[generation] = packageId
            ReservedActivationGeneration(generation, stalePendingPaths, pausedFailureReason = null)
        }
    }

    /** A10: submits off-UI-thread plan preparation work onto the dedicated [planPrepExecutor]. */
    fun submitAsyncPlanPreparation(task: () -> Unit): Future<*>? {
        if (planPrepExecutor.isShutdown) return null
        return planPrepExecutor.submit(task)
    }

    /** A10: true while [generation] is still the latest unpaused activation generation. */
    fun isGenerationCurrent(generation: Long): Boolean = synchronized(activationLock) {
        !isPaused && generation > 0L && generation == latestActivationGeneration
    }

    /**
     * X4.3 / A10: prepare a GPU-ready, generation-safe activation for an xfilter/4 [executionPlan].
     *
     * Validates/compiles the package, resolves the plan's selective asset closure, decodes/stages
     * textures and (when [glbModelCache] has a parsed uploader) CPU-parses GLB models off the GL
     * thread, then queues GPU upload tasks tagged with the new activation generation.
     */
    fun preparePlanActivation(
        packageId: String,
        packageDir: File,
        executionPlan: ExecutionPlan,
        textureCache: TextureCache?,
        tierMaxTextureSize: Int = 1024,
        glbModelCache: GlbModelCache? = null
    ): PlanPreparationResult {
        val reserved = reserveActivationGeneration(packageId)
        if (reserved.stalePendingAssetPaths.isNotEmpty()) {
            retirePlanResources(reserved.stalePendingAssetPaths, textureCache, glbModelCache)
        }
        if (reserved.pausedFailureReason != null) {
            return PlanPreparationResult.Failed(reserved.generation, packageId, reserved.pausedFailureReason)
        }
        return prepareReservedPlanActivation(
            generation = reserved.generation,
            packageId = packageId,
            packageDir = packageDir,
            executionPlan = executionPlan,
            textureCache = textureCache,
            tierMaxTextureSize = tierMaxTextureSize,
            glbModelCache = glbModelCache
        )
    }

    /**
     * A10: runs the CPU preparation pipeline (manifest validation, SHA-256 hashing, compilation,
     * plan binding, texture decode staging, and GLB CPU parsing/staging) for an already-reserved
     * [generation] with cooperative generation cancellation between every stage and full staged
     * resource cleanup on cancellation or failure.
     */
    fun prepareReservedPlanActivation(
        generation: Long,
        packageId: String,
        packageDir: File,
        executionPlan: ExecutionPlan,
        textureCache: TextureCache?,
        tierMaxTextureSize: Int = 1024,
        glbModelCache: GlbModelCache? = null,
        onPhaseForTest: ((String, Long) -> Unit)? = null
    ): PlanPreparationResult {
        val isCancelled: () -> Boolean = { !isGenerationCurrent(generation) }
        val stagedAssetPaths = ArrayList<String>()

        fun cleanupStagedAndFinish(reason: String, recordPackageFailure: Boolean): PlanPreparationResult.Failed {
            val stalePaths: Set<String> = synchronized(activationLock) {
                inFlightPreparationPackages.remove(generation)
                val activePaths = activePlanActivation?.assetPaths?.toSet() ?: emptySet()
                val stale = stagedAssetPaths.filterTo(HashSet()) { it !in activePaths }
                if (stale.isNotEmpty()) pendingModelEvictions.addAll(stale)
                if (recordPackageFailure) failureReasons[packageId] = reason
                activationFailures[generation] = reason
                activationFailurePackageIds[generation] = packageId
                pruneActivationHistoryLocked()
                stale
            }
            if (stalePaths.isNotEmpty()) {
                textureCache?.invalidateAssets(stalePaths)
                glbModelCache?.discardStaged(stalePaths.map { File(it) })
            }
            return PlanPreparationResult.Failed(generation, packageId, reason)
        }

        fun cancelledResult(): PlanPreparationResult.Failed {
            val reason = if (isPaused) {
                "PackagePreloader paused during plan preparation for '$packageId'"
            } else {
                "Activation generation $generation was cancelled or superseded for '$packageId'"
            }
            return cleanupStagedAndFinish(reason, recordPackageFailure = isPaused)
        }

        if (isCancelled()) return cancelledResult()
        onPhaseForTest?.invoke("validate_and_compile", generation)
        val compiled = when (val outcome = validateAndCompile(packageId, packageDir, "planPrepare", isCancelled)) {
            is CompileOutcome.Cancelled -> return cancelledResult()
            is CompileOutcome.Failure -> return cleanupStagedAndFinish(outcome.reason, recordPackageFailure = true)
            is CompileOutcome.Success -> outcome.effect
        }
        if (isCancelled()) return cancelledResult()

        onPhaseForTest?.invoke("bind_plan", generation)
        val binding = when (val bound = ExecutionPlanBinder.bind(executionPlan, compiled)) {
            is ExecutionPlanBindingResult.Invalid -> return cleanupStagedAndFinish(bound.reason, recordPackageFailure = true)
            is ExecutionPlanBindingResult.Bound -> bound
        }
        val boundEffect = binding.effect
        val selective = binding.preloadPlan
        if (isCancelled()) return cancelledResult()

        val preparedContextGeneration = textureCache?.resourceOwner?.contextGeneration ?: 0
        val assetPaths = selective.assetIds.mapNotNull { id -> boundEffect.assets[id]?.localPath }
        val stagedTasks = ArrayList<GpuPreloadTask>()
        val glbCpuLoader = if (glbModelCache?.parsedUploader != null) {
            GlbLoader(AnimationCapacity.negotiate(faceInstances = MultiFaceSupport.MAX_SUPPORTED_FACES))
        } else {
            null
        }

        for (assetId in selective.assetIds) {
            if (isCancelled()) return cancelledResult()
            val asset = boundEffect.assets[assetId]
                ?: return cleanupStagedAndFinish(
                    "ExecutionPlan required asset '$assetId' is missing from the bound resource closure",
                    recordPackageFailure = true
                )
            when (asset.type) {
                "image", "texture", "mask", "lut" -> {
                    if (textureCache == null) {
                        return cleanupStagedAndFinish(
                            "No TextureCache available for GPU staging of plan asset '${asset.id}'",
                            recordPackageFailure = true
                        )
                    }
                    onPhaseForTest?.invoke("decode_texture:${asset.id}", generation)
                    val isLutAsset = com.example.engine.render.PostRenderer.isAssetUsedAsLut(boundEffect, asset.id)
                    stagedAssetPaths += asset.localPath
                    val staged = textureCache.preloadDecodeToStaging(
                        asset.localPath,
                        tierMaxTextureSize,
                        isLut = isLutAsset
                    )
                    if (isCancelled()) return cancelledResult()
                    if (!staged) {
                        return cleanupStagedAndFinish(
                            "Failed to stage plan asset '${asset.id}' for decode",
                            recordPackageFailure = true
                        )
                    }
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
                        return cleanupStagedAndFinish(
                            "No TextureCache/GL context available for GPU staging of plan model asset '${asset.id}'",
                            recordPackageFailure = true
                        )
                    }
                    stagedAssetPaths += asset.localPath
                    if (glbCpuLoader != null && glbModelCache != null) {
                        onPhaseForTest?.invoke("parse_glb:${asset.id}", generation)
                        val glbFile = File(asset.localPath)
                        if (!glbModelCache.isLoaded(glbFile) && !glbModelCache.hasStagedParsed(glbFile)) {
                            val parsed = glbCpuLoader.parseCpu(glbFile, isCancelled)
                            if (isCancelled()) {
                                parsed?.recycleCpuBitmaps()
                                return cancelledResult()
                            }
                            if (parsed == null || parsed.parsedMeshes.isEmpty()) {
                                parsed?.recycleCpuBitmaps()
                                return cleanupStagedAndFinish(
                                    "Failed to parse GLB model asset '${asset.id}'",
                                    recordPackageFailure = true
                                )
                            }
                            if (!glbModelCache.stageParsed(glbFile, parsed)) {
                                return cleanupStagedAndFinish(
                                    "Failed to stage parsed GLB model asset '${asset.id}'",
                                    recordPackageFailure = true
                                )
                            }
                        }
                    }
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
                else -> return cleanupStagedAndFinish(
                    "Unsupported plan asset type '${asset.type}' for asset '${asset.id}'",
                    recordPackageFailure = true
                )
            }
        }

        val cacheKey = PlanCacheIdentity.of(executionPlan, tierMaxTextureSize, preparedContextGeneration)
        val record = ActivationRecord(
            generation = generation,
            packageId = packageId,
            pinnedPlan = executionPlan.withActivationGeneration(generation),
            effect = boundEffect,
            requiredAssetIds = selective.assetIds,
            preparedContextGeneration = preparedContextGeneration,
            cacheKey = cacheKey,
            assetPaths = assetPaths,
            state = PlanActivationState.AWAITING_GPU_UPLOAD
        )
        var postLockFailureReason: String? = null
        var postLockRecordFailure = false
        var ticket: PlanActivationTicket? = null
        synchronized(activationLock) {
            inFlightPreparationPackages.remove(generation)
            if (isPaused) {
                postLockFailureReason = "PackagePreloader paused during plan preparation for '$packageId'"
                postLockRecordFailure = true
            } else if (generation != latestActivationGeneration) {
                postLockFailureReason = "Activation generation $generation was superseded by $latestActivationGeneration"
                postLockRecordFailure = false
            } else {
                val contextNow = textureCache?.resourceOwner?.contextGeneration ?: 0
                if (contextNow != preparedContextGeneration) {
                    postLockFailureReason = "EGL context generation changed from $preparedContextGeneration to $contextNow " +
                        "during plan preparation for '$packageId'"
                    postLockRecordFailure = true
                } else {
                    for (task in stagedTasks) pendingGpuTasks.add(task)
                    activationRecords[generation] = record
                    activationFailures.remove(generation)
                    activationFailurePackageIds.remove(generation)
                    updateActivationReadinessLocked(preparedContextGeneration)
                    ticket = toTicketLocked(record)
                    pruneActivationHistoryLocked()
                }
            }
        }
        if (postLockFailureReason != null) {
            return cleanupStagedAndFinish(postLockFailureReason!!, recordPackageFailure = postLockRecordFailure)
        }
        return PlanPreparationResult.Prepared(ticket!!, boundEffect)
    }

    /**
     * A06: atomic commit outcome separating state transition from post-publication resource
     * retirement. Callers (such as `FilterRepository.onPreloadFrameStepped`) must publish the new
     * active snapshot first and then invoke [retirePlanResources] with [retiredAssetPaths].
     */
    data class PlanCommitOutcome(
        val result: PlanActivationResult,
        val retiredAssetPaths: Set<String> = emptySet()
    )

    /**
     * X4.3 / A06 commit point: validates readiness, EGL context generation, and generation
     * currency atomically without immediately invalidating previous resources. Returns the
     * [PlanActivationResult] together with any [PlanCommitOutcome.retiredAssetPaths] that the
     * caller may retire only after publishing the new active snapshot.
     */
    fun commitPreparedPlan(
        activationGeneration: Long,
        currentActive: CompiledEffect?,
        currentContextGeneration: Int
    ): PlanCommitOutcome = synchronized(activationLock) {
        val record = activationRecords[activationGeneration]
        if (record == null) {
            val inFlightPkg = inFlightPreparationPackages[activationGeneration]
            if (inFlightPkg != null && activationGeneration == latestActivationGeneration && !isPaused) {
                return@synchronized PlanCommitOutcome(
                    PlanActivationResult.Pending(
                        activationGeneration = activationGeneration,
                        packageId = inFlightPkg,
                        remainingGpuUploads = 0
                    )
                )
            }
            val reason = activationFailures[activationGeneration]
                ?: if (activationGeneration != latestActivationGeneration) {
                    "Activation generation $activationGeneration is stale; latest is $latestActivationGeneration"
                } else {
                    "Unknown activation generation $activationGeneration"
                }
            PlanCommitOutcome(
                PlanActivationResult.RolledBack(
                    preservedEffect = currentActive,
                    failedPackageId = activationFailurePackageIds[activationGeneration]
                        ?: activePlanActivation?.packageId
                        ?: "",
                    activationGeneration = activationGeneration,
                    failureReason = reason
                )
            )
        } else if (record.generation != latestActivationGeneration || record.state == PlanActivationState.SUPERSEDED) {
            PlanCommitOutcome(
                PlanActivationResult.RolledBack(
                    preservedEffect = currentActive,
                    failedPackageId = record.packageId,
                    activationGeneration = activationGeneration,
                    failureReason = record.failureReason
                        ?: "Activation generation $activationGeneration is stale; latest is $latestActivationGeneration"
                )
            )
        } else {
            when (record.state) {
                PlanActivationState.FAILED -> PlanCommitOutcome(
                    PlanActivationResult.RolledBack(
                        preservedEffect = currentActive,
                        failedPackageId = record.packageId,
                        activationGeneration = activationGeneration,
                        failureReason = record.failureReason ?: "Plan activation preparation failed"
                    )
                )

                PlanActivationState.AWAITING_GPU_UPLOAD -> PlanCommitOutcome(
                    PlanActivationResult.Pending(
                        activationGeneration = activationGeneration,
                        packageId = record.packageId,
                        remainingGpuUploads = remainingActivationTasksLocked(activationGeneration)
                    )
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
                        PlanCommitOutcome(
                            PlanActivationResult.RolledBack(currentActive, record.packageId, activationGeneration, reason)
                        )
                    } else if (remainingActivationTasksLocked(activationGeneration) != 0 ||
                        !shadersWarmed || warmedContextGeneration != currentContextGeneration
                    ) {
                        PlanCommitOutcome(
                            PlanActivationResult.Pending(
                                activationGeneration = activationGeneration,
                                packageId = record.packageId,
                                remainingGpuUploads = remainingActivationTasksLocked(activationGeneration)
                            )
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
                        // Cancel any queued eviction for assets needed by the newly activated plan.
                        pendingModelEvictions.removeAll(record.assetPaths.toSet())
                        val stalePaths = previousActive?.assetPaths
                            ?.filter { it !in record.assetPaths }
                            ?.toSet()
                            ?: emptySet()
                        PlanCommitOutcome(
                            result = PlanActivationResult.Activated(
                                activeEffect = record.effect,
                                plan = record.pinnedPlan,
                                trackerFlags = flags,
                                activationGeneration = activationGeneration,
                                cameraRestarted = false,
                                trackerRestarted = false
                            ),
                            retiredAssetPaths = stalePaths
                        )
                    }
                }

                PlanActivationState.ACTIVATED -> {
                    val flags = activePlanActivation
                        ?.takeIf { it.activationGeneration == activationGeneration }
                        ?.trackerFlags ?: trackerFlagsFor(record.effect)
                    PlanCommitOutcome(
                        PlanActivationResult.Activated(
                            activeEffect = record.effect,
                            plan = record.pinnedPlan,
                            trackerFlags = flags,
                            activationGeneration = activationGeneration,
                            cameraRestarted = false,
                            trackerRestarted = false
                        )
                    )
                }

                PlanActivationState.SUPERSEDED -> PlanCommitOutcome(
                    PlanActivationResult.RolledBack(
                        preservedEffect = currentActive,
                        failedPackageId = record.packageId,
                        activationGeneration = activationGeneration,
                        failureReason = record.failureReason ?: "Activation generation $activationGeneration was superseded"
                    )
                )
            }
        }
    }

    /**
     * A06: retires [retiredAssetPaths] strictly AFTER upper-layer snapshot publication. Re-checks
     * live active/pending ownership so a delayed retirement can never evict an asset claimed by a
     * newer selection, and delegates to lease-aware [TextureCache.invalidateAssets] + GL-thread
     * [pendingModelEvictions].
     */
    fun retirePlanResources(
        retiredAssetPaths: Collection<String>,
        textureCache: TextureCache? = null,
        glbModelCache: GlbModelCache? = null
    ) {
        if (retiredAssetPaths.isEmpty()) return
        val safeToRetire: Set<String> = synchronized(activationLock) {
            val protectedPaths = HashSet<String>()
            activePlanActivation?.assetPaths?.let { protectedPaths.addAll(it) }
            for (record in activationRecords.values) {
                if (record.state == PlanActivationState.AWAITING_GPU_UPLOAD ||
                    record.state == PlanActivationState.READY_FOR_ACTIVATION
                ) {
                    protectedPaths.addAll(record.assetPaths)
                }
            }
            val safe = retiredAssetPaths.filterTo(HashSet()) { it !in protectedPaths }
            if (safe.isNotEmpty()) pendingModelEvictions.addAll(safe)
            safe
        }
        if (safeToRetire.isNotEmpty()) {
            textureCache?.invalidateAssets(safeToRetire)
            glbModelCache?.discardStaged(safeToRetire.map { File(it) })
        }
    }

    /**
     * X4.3 direct commit convenience wrapper: commits the prepared plan and immediately retires
     * superseded resources. Repository callers should use [commitPreparedPlan] inside their
     * publication transaction followed by [retirePlanResources] after publication.
     */
    fun activatePreparedPlan(
        activationGeneration: Long,
        currentActive: CompiledEffect?,
        currentContextGeneration: Int,
        textureCache: TextureCache? = null
    ): PlanActivationResult {
        val outcome = commitPreparedPlan(activationGeneration, currentActive, currentContextGeneration)
        if (outcome.result is PlanActivationResult.Activated && outcome.retiredAssetPaths.isNotEmpty()) {
            retirePlanResources(outcome.retiredAssetPaths, textureCache)
        }
        return outcome.result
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

    fun isGenerationLatest(generation: Long): Boolean = synchronized(activationLock) {
        generation > 0L && generation == latestActivationGeneration
    }

    /**
     * A06: cancels one specific pending [activationGeneration] without disturbing any newer
     * generation. Returns any unshared asset paths eligible for retirement.
     */
    fun cancelActivationGeneration(
        activationGeneration: Long,
        reason: String = "Cancelled",
        textureCache: TextureCache? = null,
        glbModelCache: GlbModelCache? = null
    ): Boolean {
        var cancelledInFlight = false
        val stalePaths: Set<String> = synchronized(activationLock) {
            val inFlightPkg = inFlightPreparationPackages.remove(activationGeneration)
            if (inFlightPkg != null) {
                cancelledInFlight = true
                if (activationGeneration == latestActivationGeneration) {
                    latestActivationGeneration++
                }
                activationFailures[activationGeneration] = reason
                activationFailurePackageIds[activationGeneration] = inFlightPkg
            }
            val record = activationRecords[activationGeneration]
            if (record == null) {
                emptySet()
            } else if (record.state != PlanActivationState.AWAITING_GPU_UPLOAD &&
                record.state != PlanActivationState.READY_FOR_ACTIVATION
            ) {
                emptySet()
            } else {
                failActivationLocked(record, reason)
                record.assetPaths.toSet()
            }
        }
        if (stalePaths.isNotEmpty()) {
            retirePlanResources(stalePaths, textureCache, glbModelCache)
            return true
        }
        return cancelledInFlight
    }

    /**
     * A06: clears active plan ownership when an external switch (e.g. Normal deselection or legacy
     * filter selection) replaces an active XACA plan. Returns retired paths for post-publication
     * [retirePlanResources].
     */
    fun clearActivePlanForExternalSwitch(): Set<String> = synchronized(activationLock) {
        val previous = activePlanActivation ?: return emptySet()
        activationRecords[previous.activationGeneration]?.let { prevRecord ->
            if (prevRecord.state == PlanActivationState.ACTIVATED) {
                prevRecord.state = PlanActivationState.SUPERSEDED
            }
        }
        planCache.entries.removeAll { it.value.key == previous.cacheKey }
        activePlanActivation = null
        previous.assetPaths.toSet()
    }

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
            if (stalePaths.isNotEmpty()) {
                textureCache?.invalidateAssets(stalePaths)
                pendingModelEvictions.addAll(stalePaths)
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

    private fun updateActivationReadinessLocked(currentContextGeneration: Int): Set<String> {
        val record = activationRecords[latestActivationGeneration] ?: return emptySet()
        if (record.generation != latestActivationGeneration) return emptySet()
        when (record.state) {
            PlanActivationState.AWAITING_GPU_UPLOAD -> {
                if (record.preparedContextGeneration != currentContextGeneration) {
                    failActivationLocked(
                        record,
                        "EGL context generation changed from ${record.preparedContextGeneration} " +
                            "to $currentContextGeneration during activation preparation"
                    )
                    return record.assetPaths.toSet()
                }
                if (remainingActivationTasksLocked(record.generation) != 0) return emptySet()
                if (!shadersWarmed || warmedContextGeneration != currentContextGeneration) return emptySet()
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
                    return record.assetPaths.toSet()
                }
            }

            else -> Unit
        }
        return emptySet()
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
        object Cancelled : CompileOutcome()
    }

    private fun validateAndCompile(
        packageId: String,
        packageDir: File,
        logAction: String,
        isCancelled: (() -> Boolean)? = null
    ): CompileOutcome {
        if (isCancelled?.invoke() == true) return CompileOutcome.Cancelled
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
        if (isCancelled?.invoke() == true) return CompileOutcome.Cancelled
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
                if (isCancelled?.invoke() == true) return CompileOutcome.Cancelled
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
        if (isCancelled?.invoke() == true) return CompileOutcome.Cancelled
        val contentVal = PackageBudgets.validateContent(manifestJson, packageDir)
        if (!contentVal.isValid) {
            return CompileOutcome.Failure(
                contentVal.errorReason ?: "Package budget check failed for '$packageId'"
            )
        }
        for (warning in contentVal.warnings) Log.w(TAG, "$logAction $packageId: $warning")

        if (isCancelled?.invoke() == true) return CompileOutcome.Cancelled
        val compiled = try {
            Compiler.compile(manifestJson, packageDir, certificationEvidence = certificationEvidence)
        } catch (e: Exception) {
            return CompileOutcome.Failure("Compilation failed for '$packageId': ${e.message}")
        }
        return CompileOutcome.Success(compiled)
    }

    private fun latestPendingActivationGenerationLocked(currentContextGeneration: Int): Long? {
        val latestGen = latestActivationGeneration
        if (latestGen <= 0L) return null
        val record = activationRecords[latestGen] ?: return null
        return if (record.state == PlanActivationState.AWAITING_GPU_UPLOAD &&
            record.preparedContextGeneration == currentContextGeneration &&
            remainingActivationTasksLocked(latestGen) > 0
        ) {
            latestGen
        } else {
            null
        }
    }

    private fun isPendingActivationCurrentLocked(generation: Long, currentContextGeneration: Int): Boolean {
        if (generation <= 0L || generation != latestActivationGeneration) return false
        val record = activationRecords[generation] ?: return false
        return record.state == PlanActivationState.AWAITING_GPU_UPLOAD &&
            record.preparedContextGeneration == currentContextGeneration
    }

    private fun discardStaleActivationGpuTasksLocked() {
        val iterator = pendingGpuTasks.iterator()
        while (iterator.hasNext()) {
            val task = iterator.next()
            if (task.activationGeneration > 0L) {
                val record = activationRecords[task.activationGeneration]
                if (task.activationGeneration != latestActivationGeneration ||
                    record == null ||
                    record.state != PlanActivationState.AWAITING_GPU_UPLOAD
                ) {
                    iterator.remove()
                }
            }
        }
    }

    private fun discardPendingGpuTasks(packageId: String) {
        val iterator = pendingGpuTasks.iterator()
        while (iterator.hasNext()) {
            val task = iterator.next()
            if (task.activationGeneration == 0L && task.packageId == packageId) iterator.remove()
        }
    }

    private fun pollNextActivationGpuTask(activationGeneration: Long): GpuPreloadTask? {
        val iterator = pendingGpuTasks.iterator()
        while (iterator.hasNext()) {
            val task = iterator.next()
            if (task.activationGeneration == activationGeneration) {
                iterator.remove()
                return task
            }
        }
        return null
    }

    /**
     * WS-7: with a [prioritizePackageId] only that legacy package's next pending task is selected
     * (other packages are skipped, not drained); null keeps FIFO order for legacy tasks while
     * never touching plan-activation (`activationGeneration > 0`) tasks.
     */
    private fun pollNextLegacyGpuTask(prioritizePackageId: String?): GpuPreloadTask? {
        val iterator = pendingGpuTasks.iterator()
        while (iterator.hasNext()) {
            val task = iterator.next()
            if (task.activationGeneration != 0L) continue
            if (prioritizePackageId == null || task.packageId == prioritizePackageId) {
                iterator.remove()
                return task
            }
        }
        return null
    }
}
