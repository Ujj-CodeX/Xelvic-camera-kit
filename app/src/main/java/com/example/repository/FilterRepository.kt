package com.example.repository

import android.content.Context
import android.util.Log
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.DeviceIntelligence
import com.example.engine.capability.ExecutionPlanResolver
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanResolution
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.capability.XacaFeatureFlags
import com.example.engine.capability.XacaRuntimeDiagnostics
import com.example.engine.contract.CertificationEvidenceRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageBudgets
import com.example.engine.pkg.PackageInstaller
import com.example.engine.pkg.PackagePreloader
import com.example.engine.pkg.PlanActivationResult
import com.example.engine.pkg.PlanPreparationResult
import com.example.engine.render.TextureCache
import com.example.engine.scene.CompiledEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

data class InstalledFilter(
    val id: String,
    val name: String,
    val description: String,
    val previewPath: String?,
    val packageDir: File,
    val isBundled: Boolean
)

/**
 * FilterRepository: Single source of truth for installed filters.
 * Loads bundled reference packages and user packages, compiles them,
 * and handles filter switching without restarting the camera or tracker.
 */
class FilterRepository(private val context: Context) {

    companion object {
        private const val TAG = "FilterRepository"
    }

    private val installer = PackageInstaller(context)
    val preloader = PackagePreloader(installer)

    /**
     * Supplies the live tier texture cap for prefetch. Wired to the governor in CameraScreen;
     * defaults to the 1024 ceiling when unset (for example before the controller exists).
     */
    var textureCapProvider: () -> Int = { 1024 }

    /** X5.1: capability snapshot source for plan resolution (overridable by tests/UI). */
    internal val deviceIntelligence: DeviceIntelligence by lazy { DeviceIntelligence(context) }
    var capabilitySnapshotProvider: () -> DeviceCapabilitySnapshot = { deviceIntelligence.stableSnapshot }

    /** X5.1: GL resource source wired by CameraScreen once the surface exists. */
    var textureCacheProvider: () -> TextureCache? = { null }
    var planTextureMaxSizeProvider: () -> Int = { textureCapProvider() }
    var planResolverOptions: ExecutionPlanResolverOptions = ExecutionPlanResolverOptions()
    var certificationEvidence: CertificationEvidenceRegistry = CertificationEvidenceRegistry.EMPTY
        set(value) {
            field = value
            // X5.4: preloader plan/legacy compilation must use the same engine-approved evidence as
            // repository compilation (certified runtime controls and variants).
            preloader.certificationEvidence = value
        }

    private val _installedFilters = MutableStateFlow<List<InstalledFilter>>(emptyList())
    val installedFilters: StateFlow<List<InstalledFilter>> = _installedFilters.asStateFlow()

    private val _activeEffect = MutableStateFlow<CompiledEffect?>(null)
    val activeEffect: StateFlow<CompiledEffect?> = _activeEffect.asStateFlow()

    private val activeSnapshotLock = Any()
    private val _activeSnapshot = MutableStateFlow(RuntimeExecutionSnapshot.EMPTY)
    /** X5.1: authoritative atomic package + effect + immutable plan snapshot. */
    val activeSnapshot: StateFlow<RuntimeExecutionSnapshot> = _activeSnapshot.asStateFlow()
    private var activeSnapshotEpoch: Long = 0L

    private data class PendingPlanSelection(
        val filterId: String,
        val activationGeneration: Long,
        val textureCache: TextureCache?,
        val planId: String? = null,
        val variantId: String? = null,
        val packageSchema: String? = null
    )
    private val pendingLock = Any()
    private var pendingPlanSelection: PendingPlanSelection? = null
    private val _pendingPlanFilterId = MutableStateFlow<String?>(null)
    val pendingPlanFilterId: StateFlow<String?> = _pendingPlanFilterId.asStateFlow()

    private val _selectedFilterId = MutableStateFlow<String?>(null)
    val selectedFilterId: StateFlow<String?> = _selectedFilterId.asStateFlow()

    private val _lastSwitchError = MutableStateFlow<String?>(null)
    val lastSwitchError: StateFlow<String?> = _lastSwitchError.asStateFlow()

    private val compiledCache = HashMap<String, CompiledEffect>()

    suspend fun initialize() = withContext(Dispatchers.IO) {
        val list = ArrayList<InstalledFilter>()
        val filtersDir = File(context.filesDir, "filters").apply { mkdirs() }

        // 1. Extract and install bundled .xfilter packages from assets
        try {
            val assetFilters = context.assets.list("filters") ?: emptyArray()
            val validPackageIds = assetFilters.map { it.removeSuffix(".xfilter") }.toSet()

            // Remove any stale directories from previous app sessions
            val currentDirs = filtersDir.listFiles { f -> f.isDirectory } ?: emptyArray()
            for (dir in currentDirs) {
                if (!validPackageIds.contains(dir.name)) {
                    dir.deleteRecursively()
                }
            }

            for (item in assetFilters) {
                if (item.endsWith(".xfilter")) {
                    val packageId = item.removeSuffix(".xfilter")
                    context.assets.open("filters/$item").use { input ->
                        val result = installer.installFromStream(input, packageId)
                        if (result is PackageInstaller.InstallResult.Success) {
                            compiledCache[packageId] = result.effect
                            if (!defersPlanPreload(result.effect)) {
                                preloader.putPreloaded(packageId, result.effect)
                            }
                        } else if (result is PackageInstaller.InstallResult.Failure) {
                            Log.w(TAG, "Failed to install $item: ${result.reason}")
                        }
                    }
                } else {
                    // Check if item is a directory package containing manifest.json
                    val subEntries = context.assets.list("filters/$item") ?: emptyArray()
                    if (subEntries.contains("manifest.json")) {
                        val targetDir = File(filtersDir, item)
                        copyAssetDirectory("filters/$item", targetDir)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error discovering asset filters: ${e.message}", e)
        }

        // 2. Discover all installed filters in filesDir/filters
        val installedDirs = filtersDir.listFiles { f -> f.isDirectory && !f.name.contains("_tmp_") } ?: emptyArray()
        for (dir in installedDirs) {
            val manifestFile = File(dir, "manifest.json")
            if (manifestFile.exists()) {
                try {
                    val json = JSONObject(manifestFile.readText())

                    // Category 9 Phase 2 (§3.3): this path copies the asset directory and compiles
                    // directly, so `validateManifest` never runs and a manifest-only check would be
                    // invisible on the shipped corpus. Run the budget-only entry point — content
                    // budgets without the schema gate, which the legacy packages were never run
                    // through. A failure skips the package but not the loop, so one bad package
                    // cannot stop startup.
                    val budgetVal = PackageBudgets.validateContent(json, dir)
                    if (!budgetVal.isValid) {
                        Log.w(TAG, "Skipping ${dir.name}: ${budgetVal.errorReason}")
                        continue
                    }
                    for (warning in budgetVal.warnings) {
                        Log.w(TAG, "${dir.name}: $warning")
                    }

                    val id = json.optString("id", dir.name)
                    val name = json.optString("name", dir.name)
                    val desc = json.optString("description", "")
                    val prevFile = File(dir, "preview.jpg").takeIf { it.exists() }
                        ?: File(dir, "thumbnail.png").takeIf { it.exists() }

                    val filter = InstalledFilter(
                        id = id,
                        name = name,
                        description = desc,
                        previewPath = prevFile?.absolutePath,
                        packageDir = dir,
                        isBundled = true
                    )
                    list.add(filter)

                    // Compile and cache
                    if (!compiledCache.containsKey(id)) {
                        val effect = Compiler.compile(json, dir, certificationEvidence = certificationEvidence)
                        compiledCache[id] = effect
                        if (!defersPlanPreload(effect)) {
                            preloader.putPreloaded(id, effect)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse filter in ${dir.name}: ${e.message}", e)
                }
            }
        }

        // Sort so standalone forehead/crown/eyewear/beauty filters appear first in carousel
        list.sortBy {
            when (it.id) {
                "sunflower_forehead" -> 0
                "periwinkle_forehead" -> 1
                "heart_mood_filter" -> 2
                "furry_glasses_filter" -> 3
                "no_makeup_beauty" -> 4
                "light_lens" -> 5
                else -> 6
            }
        }
        _installedFilters.value = list

        // Select standalone filter by default
        val defaultFilter = list.find { it.id == "sunflower_forehead" } ?: list.firstOrNull()
        if (defaultFilter != null) {
            selectFilter(defaultFilter.id)
        }
    }

    /**
     * Install a .xfilter or .zip package selected by the user at runtime and activate it immediately.
     */
    suspend fun installFromUri(uri: android.net.Uri): PackageInstaller.InstallResult = withContext(Dispatchers.IO) {
        val fallbackId = "user_pkg_${System.currentTimeMillis()}"
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: return@withContext PackageInstaller.InstallResult.Failure("Unable to open selected package URI")

        val result = inputStream.use { stream ->
            installer.installFromStream(stream, fallbackId)
        }

        if (result is PackageInstaller.InstallResult.Success) {
            val effect = result.effect
            val pkgDir = result.packageDir
            val prevFile = File(pkgDir, "preview.jpg").takeIf { it.exists() }
                ?: File(pkgDir, "thumbnail.png").takeIf { it.exists() }
            val newFilter = InstalledFilter(
                id = effect.packageId,
                name = effect.packageName,
                description = "",
                previewPath = prevFile?.absolutePath,
                packageDir = pkgDir,
                isBundled = false
            )
            compiledCache[effect.packageId] = effect
            if (!defersPlanPreload(effect)) {
                preloader.putPreloaded(effect.packageId, effect)
            }
            val updated = _installedFilters.value.filterNot { it.id == effect.packageId } + newFilter
            _installedFilters.value = updated
            selectFilter(effect.packageId)
        }
        result
    }

    /**
     * Switch active filter via PackagePreloader.
     * Legacy xfilter/3 keeps the synchronous path when XACA plan activation is OFF (or the package
     * has no xfilter/4 contract). With XACA enabled and an xfilter/4 contract, selection resolves
     * an immutable ExecutionPlan, prepares plan-scoped GPU uploads and returns
     * [PackagePreloader.SwitchResult.Preparing]; the active snapshot is published atomically only
     * after genuine GPU readiness via [onPreloadFrameStepped].
     */
    fun selectFilter(filterId: String): PackagePreloader.SwitchResult {
        val list = _installedFilters.value
        val installed = list.find { it.id == filterId }
        val cached = compiledCache[filterId]
        val effectForPlan = cached ?: installed?.packageDir?.let { dir ->
            runCatching {
                val json = JSONObject(File(dir, "manifest.json").readText())
                Compiler.compile(json, dir, certificationEvidence = certificationEvidence)
            }.getOrNull()?.also { compiledCache[filterId] = it }
        }
        val xacaEnabled = XacaFeatureFlags.executionPlanActivationEnabled
        val usePlanPath = xacaEnabled && effectForPlan?.visualContract != null

        if (!usePlanPath) {
            val targetSchema = effectForPlan?.schemaVersion
                ?: installed?.packageDir?.let { readPackageSchema(it) }
            val fallbackReason = when {
                !xacaEnabled -> "flag_disabled"
                effectForPlan == null && installed?.packageDir == null -> "package_not_installed"
                effectForPlan == null -> "compiled_effect_unavailable"
                effectForPlan.visualContract == null -> "no_xfilter4_visual_contract"
                else -> "plan_path_unavailable"
            }
            cancelPendingPlanSelection("Superseded by legacy selection '$filterId'")
            if (cached != null) {
                preloader.putPreloaded(filterId, cached)
            }
            val switchRes = preloader.switchFilter(
                targetPackageId = filterId,
                targetPackageDir = installed?.packageDir,
                currentActive = _activeEffect.value
            )
            when (switchRes) {
                is PackagePreloader.SwitchResult.Activated -> {
                    compiledCache[filterId] = switchRes.activeEffect
                    publishSnapshot(
                        RuntimeExecutionSnapshot(
                            filterId = filterId,
                            packageId = switchRes.activeEffect.packageId,
                            effect = switchRes.activeEffect,
                            executionPlan = null,
                            activationGeneration = 0L
                        )
                    )
                    _lastSwitchError.value = null
                    Log.i(TAG, "Switched active filter to: $filterId")
                    XacaRuntimeDiagnostics.log(
                        site = "FilterRepository.selectFilter",
                        packageId = switchRes.activeEffect.packageId,
                        packageSchema = switchRes.activeEffect.schemaVersion,
                        runtimePath = "legacy",
                        fallbackReason = fallbackReason,
                        enabled = xacaEnabled
                    )

                    // Preload neighbors in the carousel in background
                    val selectedIdx = list.indexOfFirst { it.id == filterId }
                    if (selectedIdx >= 0) {
                        val carouselPairs = list.map { it.id to it.packageDir }
                        preloader.preloadCarouselNeighbors(
                            carouselPairs,
                            selectedIdx,
                            tierMaxTextureSize = textureCapProvider()
                        )
                    }
                }
                is PackagePreloader.SwitchResult.RolledBack -> {
                    // Preserve previous active filter/snapshot and expose explicit failure reason
                    _activeEffect.value = switchRes.preservedEffect
                    _lastSwitchError.value = switchRes.failureReason
                    Log.w(TAG, "Filter switch to '$filterId' failed (${switchRes.failureReason}); preserved active filter")
                    XacaRuntimeDiagnostics.log(
                        site = "FilterRepository.selectFilter",
                        packageId = filterId,
                        packageSchema = targetSchema,
                        runtimePath = "legacy_rollback",
                        fallbackReason = switchRes.failureReason,
                        enabled = xacaEnabled
                    )
                }
                is PackagePreloader.SwitchResult.Preparing -> XacaRuntimeDiagnostics.log(
                    site = "FilterRepository.selectFilter",
                    packageId = filterId,
                    packageSchema = targetSchema,
                    runtimePath = "legacy_unexpected_preparing",
                    fallbackReason = fallbackReason,
                    enabled = xacaEnabled
                )
            }
            return switchRes
        }

        // XACA xfilter/4 plan activation path.
        cancelPendingPlanSelection("Superseded by selection '$filterId'")
        val dir = installed?.packageDir
        val effect = effectForPlan
        if (dir == null || effect == null) {
            return rollbackPlanSelection(
                filterId = filterId,
                reason = "Package directory or compiled effect unavailable for '$filterId'",
                packageSchema = effect?.schemaVersion,
                runtimePath = "xaca_plan_unavailable"
            )
        }
        val packageVersion = readPackageVersion(dir)
        val resolution = ExecutionPlanResolver.resolve(
            packageId = effect.packageId,
            packageVersion = packageVersion,
            contract = effect.visualContract,
            budgets = effect.budgets,
            snapshot = capabilitySnapshotProvider(),
            options = planResolverOptions
        )
        if (resolution !is PlanResolution.Selected) {
            val unsupported = resolution as? PlanResolution.Unsupported
            val reason = unsupported?.explanation
                ?: "No compatible execution plan for '$filterId'"
            val diagnosticReason = unsupported?.let { "${it.reason}: ${it.explanation}" } ?: reason
            return rollbackPlanSelection(
                filterId = filterId,
                reason = reason,
                packageSchema = effect.schemaVersion,
                runtimePath = "xaca_plan_unsupported",
                diagnosticFallbackReason = diagnosticReason
            )
        }
        val cache = textureCacheProvider()
        if (cache == null) {
            return rollbackPlanSelection(
                filterId = filterId,
                reason = "GPU resources not ready: TextureCache unavailable for '$filterId'",
                planId = resolution.plan.planId,
                variantId = resolution.plan.variantId,
                packageSchema = effect.schemaVersion,
                runtimePath = "xaca_plan_gpu_not_ready"
            )
        }
        val prepared = preloader.preparePlanActivation(
            packageId = filterId,
            packageDir = dir,
            executionPlan = resolution.plan,
            textureCache = cache,
            tierMaxTextureSize = planTextureMaxSizeProvider()
        )
        if (prepared !is PlanPreparationResult.Prepared) {
            val reason = (prepared as? PlanPreparationResult.Failed)?.reason ?: "Plan preparation failed for '$filterId'"
            return rollbackPlanSelection(
                filterId = filterId,
                reason = reason,
                planId = resolution.plan.planId,
                variantId = resolution.plan.variantId,
                packageSchema = effect.schemaVersion,
                runtimePath = "xaca_plan_prepare_failed"
            )
        }
        synchronized(pendingLock) {
            pendingPlanSelection = PendingPlanSelection(
                filterId = filterId,
                activationGeneration = prepared.ticket.activationGeneration,
                textureCache = cache,
                planId = resolution.plan.planId,
                variantId = resolution.plan.variantId,
                packageSchema = effect.schemaVersion
            )
            _pendingPlanFilterId.value = filterId
        }
        _lastSwitchError.value = null
        Log.i(TAG, "Preparing XACA plan activation for '$filterId' generation=${prepared.ticket.activationGeneration}")
        XacaRuntimeDiagnostics.log(
            site = "FilterRepository.selectFilter",
            packageId = filterId,
            packageSchema = effect.schemaVersion,
            runtimePath = "xaca_plan_preparing",
            planId = resolution.plan.planId,
            variantId = resolution.plan.variantId,
            enabled = xacaEnabled
        )
        return PackagePreloader.SwitchResult.Preparing(
            activationGeneration = prepared.ticket.activationGeneration,
            packageId = filterId
        )
    }

    /**
     * X5.1: called on the GL frame path immediately after `PackagePreloader.stepGlUploads`.
     * Commits a pending xfilter/4 plan only when the preloader reports genuine readiness for the
     * current EGL context generation; otherwise preserves the previous snapshot (rollback).
     */
    fun onPreloadFrameStepped(currentContextGeneration: Int) {
        if (!XacaFeatureFlags.executionPlanActivationEnabled) return
        val pending = synchronized(pendingLock) { pendingPlanSelection } ?: return
        val cache = pending.textureCache ?: textureCacheProvider()
        val current = _activeSnapshot.value.effect ?: _activeEffect.value
        val result = if (cache != null) {
            preloader.activatePreparedPlan(pending.activationGeneration, current, cache)
        } else {
            preloader.activatePreparedPlan(pending.activationGeneration, current, currentContextGeneration)
        }
        val stillCurrent = synchronized(pendingLock) {
            pendingPlanSelection?.activationGeneration == pending.activationGeneration
        }
        if (!stillCurrent) return
        when (result) {
            is PlanActivationResult.Pending -> Unit
            is PlanActivationResult.Activated -> {
                synchronized(pendingLock) {
                    pendingPlanSelection = null
                    _pendingPlanFilterId.value = null
                }
                compiledCache[pending.filterId] = result.activeEffect
                publishSnapshot(
                    RuntimeExecutionSnapshot(
                        filterId = pending.filterId,
                        packageId = result.activeEffect.packageId,
                        effect = result.activeEffect,
                        executionPlan = result.plan,
                        activationGeneration = result.activationGeneration
                    )
                )
                _lastSwitchError.value = null
                Log.i(TAG, "Activated XACA plan '${pending.filterId}' generation=${result.activationGeneration} plan=${result.plan.planId}")
                XacaRuntimeDiagnostics.log(
                    site = "FilterRepository.onPreloadFrameStepped",
                    packageId = pending.filterId,
                    packageSchema = result.activeEffect.schemaVersion,
                    runtimePath = "xaca_plan_active",
                    planId = result.plan.planId,
                    variantId = result.plan.variantId
                )
            }
            is PlanActivationResult.RolledBack -> {
                synchronized(pendingLock) {
                    pendingPlanSelection = null
                    _pendingPlanFilterId.value = null
                }
                _lastSwitchError.value = result.failureReason
                Log.w(TAG, "XACA plan activation for '${pending.filterId}' rolled back: ${result.failureReason}")
                XacaRuntimeDiagnostics.log(
                    site = "FilterRepository.onPreloadFrameStepped",
                    packageId = pending.filterId,
                    packageSchema = pending.packageSchema,
                    runtimePath = "xaca_plan_rolled_back",
                    planId = pending.planId,
                    variantId = pending.variantId,
                    fallbackReason = result.failureReason
                )
            }
        }
    }

    fun cancelPendingPlanActivation(reason: String = "Cancelled") {
        cancelPendingPlanSelection(reason)
    }

    private fun cancelPendingPlanSelection(reason: String) {
        val pending = synchronized(pendingLock) {
            val current = pendingPlanSelection
            pendingPlanSelection = null
            _pendingPlanFilterId.value = null
            current
        }
        if (pending != null) {
            preloader.cancelPendingPlanActivation(reason, pending.textureCache ?: textureCacheProvider())
        }
    }

    private fun rollbackPlanSelection(
        filterId: String,
        reason: String,
        planId: String? = null,
        variantId: String? = null,
        packageSchema: String? = null,
        runtimePath: String = "xaca_plan_rolled_back",
        diagnosticFallbackReason: String = reason
    ): PackagePreloader.SwitchResult.RolledBack {
        _lastSwitchError.value = reason
        Log.w(TAG, "Filter switch to '$filterId' failed before activation ($reason); preserved active snapshot")
        XacaRuntimeDiagnostics.log(
            site = "FilterRepository.selectFilter",
            packageId = filterId,
            packageSchema = packageSchema,
            runtimePath = runtimePath,
            planId = planId,
            variantId = variantId,
            fallbackReason = diagnosticFallbackReason
        )
        return PackagePreloader.SwitchResult.RolledBack(
            preservedEffect = _activeSnapshot.value.effect ?: _activeEffect.value,
            failedPackageId = filterId,
            failureReason = reason
        )
    }

    private fun publishSnapshot(snapshot: RuntimeExecutionSnapshot) {
        synchronized(activeSnapshotLock) {
            activeSnapshotEpoch++
            val atomic = snapshot.copy(epoch = activeSnapshotEpoch)
            _activeSnapshot.value = atomic
            _activeEffect.value = atomic.effect
            _selectedFilterId.value = atomic.filterId
        }
    }

    private fun defersPlanPreload(effect: CompiledEffect): Boolean =
        XacaFeatureFlags.executionPlanActivationEnabled && effect.visualContract != null

    private fun readPackageVersion(dir: File): String = runCatching {
        JSONObject(File(dir, "manifest.json").readText()).optString("version", "0.0.0")
    }.getOrDefault("0.0.0")

    private fun readPackageSchema(dir: File): String? = runCatching {
        JSONObject(File(dir, "manifest.json").readText()).optString("schema", "").takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * X5.1 test-only registration helper: adds a pre-existing package directory (for example the
     * temporary xfilter/4 fixture under src/test/resources) without touching bundled assets.
     */
    internal fun registerInstalledPackageForTest(packageDir: File): InstalledFilter? {
        val manifestFile = File(packageDir, "manifest.json")
        if (!manifestFile.exists()) return null
        return try {
            val json = JSONObject(manifestFile.readText())
            val budgetVal = PackageBudgets.validateContent(json, packageDir)
            if (!budgetVal.isValid) return null
            val id = json.optString("id", packageDir.name)
            val effect = Compiler.compile(json, packageDir, certificationEvidence = certificationEvidence)
            val prevFile = File(packageDir, "preview.jpg").takeIf { it.exists() }
                ?: File(packageDir, "thumbnail.png").takeIf { it.exists() }
            val filter = InstalledFilter(
                id = id,
                name = json.optString("name", id),
                description = json.optString("description", ""),
                previewPath = prevFile?.absolutePath,
                packageDir = packageDir,
                isBundled = false
            )
            compiledCache[id] = effect
            if (!defersPlanPreload(effect)) {
                preloader.putPreloaded(id, effect)
            }
            _installedFilters.value = _installedFilters.value.filterNot { it.id == id } + filter
            filter
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register package for test in ${packageDir.name}: ${e.message}", e)
            null
        }
    }

    fun deselectFilter() {
        cancelPendingPlanSelection("Filter deselected")
        publishSnapshot(RuntimeExecutionSnapshot.EMPTY)
        _lastSwitchError.value = null
    }

    private fun copyAssetDirectory(assetPath: String, destDir: File) {
        val entries = context.assets.list(assetPath) ?: emptyArray()
        if (entries.isEmpty()) {
            // It is a file
            destDir.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                destDir.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        } else {
            destDir.mkdirs()
            for (entry in entries) {
                copyAssetDirectory("$assetPath/$entry", File(destDir, entry))
            }
        }
    }
}
