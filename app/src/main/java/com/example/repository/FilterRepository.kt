package com.example.repository

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.DeviceIntelligence
import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.ExecutionPlanBinder
import com.example.engine.capability.ExecutionPlanBindingResult
import com.example.engine.capability.ExecutionPlanResolver
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.PlanResolution
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.capability.TransientWorkloadEvidence
import com.example.engine.capability.VariantResourceEvidence
import com.example.engine.capability.VariantResourceEvidenceCollector
import com.example.engine.capability.XacaRuntimeDiagnostics
import com.example.engine.contract.CertificationEvidenceRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageBudgets
import com.example.engine.pkg.PackageInstaller
import com.example.engine.pkg.PackagePreloader
import com.example.engine.pkg.PackageValidator
import com.example.engine.pkg.PlanActivationResult
import com.example.engine.pkg.PlanPreparationResult
import com.example.engine.render.GlbModelCache
import com.example.engine.render.TextureCache
import com.example.engine.runtime.RuntimeVisualConfig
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
 * FilterRepository (XACA A01 + A04 — Exclusive Standalone XACA Runtime):
 *
 * - Exposes ONLY validated, compatible `xfilter/4` packages in [installedFilters], preserving
 *   legacy source assets on disk untouched without bulk conversion.
 * - Defaults to [PlanExecutionMode.PRODUCTION] in both debug and release builds so experimental
 *   variants remain strictly test-only unless explicitly opted into by tests.
 * - Starts in Normal camera ([RuntimeExecutionSnapshot.EMPTY]) without an execution plan.
 * - Feeds provenanced [VariantResourceEvidence] (static variant census + measured runtime telemetry)
 *   into [ExecutionPlanResolver.resolve] (A04).
 * - Executes filter activation exclusively through bound [ExecutionPlan] preparation, selective GPU
 *   uploads, and atomic generation-scoped snapshot publication (A02/A03/A06/A10).
 * - Failed or incompatible filter activations fail closed and preserve the previous valid output.
 */
class FilterRepository(private val context: Context) {

    companion object {
        private const val TAG = "FilterRepository"
        private const val REQUIRED_SCHEMA = "xfilter/4"
    }

    private val installer = PackageInstaller(context)
    val preloader = PackagePreloader(installer)

    /** X2/A04: stable capability snapshot source + provenanced per-variant resource evidence. */
    internal val deviceIntelligence: DeviceIntelligence by lazy { DeviceIntelligence(context) }
    var capabilitySnapshotProvider: () -> DeviceCapabilitySnapshot = { deviceIntelligence.stableSnapshot }

    val variantEvidenceCollector = VariantResourceEvidenceCollector()
    var resourceEvidenceProvider: ((CompiledEffect, CapabilityCompatibilityKeys) -> List<VariantResourceEvidence>)? = null

    /** GL resource caches wired by CameraScreen once the GL surface exists. */
    var textureCacheProvider: () -> TextureCache? = { null }
    var glbModelCacheProvider: () -> GlbModelCache? = { null }

    /**
     * Optional test override for plan texture cap; production derives strictly from
     * `ExecutionPlan.budgets.maxTextureDim` bounded by measured device max texture size.
     */
    var planTextureMaxSizeOverride: (() -> Int)? = null

    /**
     * Production mode by default in BOTH debug and release builds: experimental variants never
     * activate unless a test explicitly configures [PlanExecutionMode.DEBUG_TESTING].
     */
    var planResolverOptions: ExecutionPlanResolverOptions =
        ExecutionPlanResolverOptions(mode = PlanExecutionMode.PRODUCTION)

    var certificationEvidence: CertificationEvidenceRegistry = CertificationEvidenceRegistry.EMPTY
        set(value) {
            field = value
            preloader.certificationEvidence = value
        }

    private val _installedFilters = MutableStateFlow<List<InstalledFilter>>(emptyList())
    val installedFilters: StateFlow<List<InstalledFilter>> = _installedFilters.asStateFlow()

    /** Discovered candidate directories on disk (including unexposed legacy/experimental packages). */
    private val discoveredCandidates = LinkedHashMap<String, InstalledFilter>()

    /**
     * Explicit local-QA admission for named experimental packages (debug builds only). Each id is
     * resolved with the existing [PlanExecutionMode.DEBUG_TESTING] experimental-variant gate while
     * production mode, certification enforcement, and all other packages remain unchanged.
     */
    private val localQaAdmittedExperiments = LinkedHashSet<String>()

    private fun resolverOptionsFor(packageId: String): ExecutionPlanResolverOptions {
        val base = planResolverOptions
        return if (base.mode == PlanExecutionMode.PRODUCTION &&
            packageId in localQaAdmittedExperiments
        ) {
            base.copy(mode = PlanExecutionMode.DEBUG_TESTING)
        } else {
            base
        }
    }

    /**
     * Local QA admission entry point: explicitly admits [packageId]'s experimental variant for
     * on-device validation. Only available in debug builds; release builds reject the request and
     * leave the production catalog untouched.
     */
    @Synchronized
    fun admitExperimentalPackageForLocalQa(packageId: String): InstalledFilter? {
        if (!BuildConfig.DEBUG) {
            XacaRuntimeDiagnostics.log(
                site = "FilterRepository.admitExperimentalPackageForLocalQa",
                packageId = packageId,
                packageSchema = discoveredCandidates[packageId]?.let { readPackageSchema(it.packageDir) },
                runtimePath = "xaca_qa_admission_rejected",
                fallbackReason = "debug_build_required"
            )
            return null
        }
        localQaAdmittedExperiments += packageId
        refreshCompatibleCatalog()
        val admitted = _installedFilters.value.find { it.id == packageId }
        XacaRuntimeDiagnostics.log(
            site = "FilterRepository.admitExperimentalPackageForLocalQa",
            packageId = packageId,
            packageSchema = discoveredCandidates[packageId]?.let { readPackageSchema(it.packageDir) },
            runtimePath = if (admitted != null) "xaca_qa_admitted" else "xaca_qa_admission_rejected",
            fallbackReason = if (admitted != null) null else "not_compatible_in_debug_testing"
        )
        return admitted
    }

    private val _activeEffect = MutableStateFlow<CompiledEffect?>(null)
    val activeEffect: StateFlow<CompiledEffect?> = _activeEffect.asStateFlow()

    /**
     * A06: single transaction lock unifying selection sequence, pending-plan ownership,
     * preloader commit verification, pending-state clearing and active-snapshot publication.
     * Strict lock order: `activationTransactionLock` -> `preloader.activationLock`.
     */
    private val activationTransactionLock = Any()
    private var selectionSequence: Long = 0L
    private val _activeSnapshot = MutableStateFlow(RuntimeExecutionSnapshot.EMPTY)
    val activeSnapshot: StateFlow<RuntimeExecutionSnapshot> = _activeSnapshot.asStateFlow()
    private var activeSnapshotEpoch: Long = 0L

    private data class PendingPlanSelection(
        val filterId: String,
        val activationGeneration: Long,
        val selectionSequence: Long,
        val textureCache: TextureCache?,
        val glbModelCache: GlbModelCache? = null,
        val planId: String? = null,
        val variantId: String? = null,
        val packageSchema: String? = null,
        val isCpuPrepared: Boolean = true
    )

    private var pendingPlanSelection: PendingPlanSelection? = null
    private val _pendingPlanFilterId = MutableStateFlow<String?>(null)
    val pendingPlanFilterId: StateFlow<String?> = _pendingPlanFilterId.asStateFlow()

    /** A05: when returning true (STARTING/RECORDING/STOPPING), filter select/deselect/import fail closed. */
    @Volatile
    var recordingMutationGuard: (() -> Boolean)? = null

    /** A06 / A10 deterministic concurrency & async-preparation test hooks (null in production). */
    internal var onAfterPrepareBeforeRegisterForTest: ((Long) -> Unit)? = null
    internal var onBeforeCommitTransactionForTest: (() -> Unit)? = null
    internal var onAsyncPrepPhaseForTest: ((String, Long) -> Unit)? = null
    @Volatile
    private var latestAsyncPrepFuture: java.util.concurrent.Future<*>? = null

    internal fun awaitLatestAsyncPreparationForTest(timeoutMs: Long = 5_000L): Boolean {
        val future = latestAsyncPrepFuture ?: return true
        return try {
            future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private val _selectedFilterId = MutableStateFlow<String?>(null)
    val selectedFilterId: StateFlow<String?> = _selectedFilterId.asStateFlow()

    private val _lastSwitchError = MutableStateFlow<String?>(null)
    val lastSwitchError: StateFlow<String?> = _lastSwitchError.asStateFlow()

    private val compiledCache = HashMap<String, CompiledEffect>()

    /**
     * A04: records real observed telemetry from an active [ExecutionPlan] epoch into
     * [variantEvidenceCollector].
     */
    fun recordObservedPlanTelemetry(
        plan: ExecutionPlan,
        transient: TransientWorkloadEvidence,
        frameCount: Long,
        activationMs: Float? = null,
        renderTargetBytes: Long? = null
    ) {
        variantEvidenceCollector.recordFromTransientEvidence(
            plan = plan,
            transient = transient,
            frameCount = frameCount,
            activationMs = activationMs,
            renderTargetBytes = renderTargetBytes
        )
    }

    private fun resolveVariantResourceEvidence(
        effect: CompiledEffect,
        compatibilityKeys: CapabilityCompatibilityKeys
    ): List<VariantResourceEvidence> =
        resourceEvidenceProvider?.invoke(effect, compatibilityKeys)
            ?: variantEvidenceCollector.collect(effect, compatibilityKeys)

    /**
     * Optional measured GL_MAX_TEXTURE_SIZE hardware ceiling provider; when null, the selected
     * ExecutionPlan's declared `budgets.maxTextureDim` is authoritative.
     */
    var deviceMaxTextureSizeProvider: (() -> Int?)? = null

    private fun resolvePlanTextureMaxSize(
        plan: ExecutionPlan,
        @Suppress("UNUSED_PARAMETER") snapshot: DeviceCapabilitySnapshot
    ): Int = planTextureMaxSizeOverride?.invoke()
        ?: RuntimeVisualConfig.resolveTextureMaxSize(
            plan = plan,
            deviceMaxTextureSize = deviceMaxTextureSizeProvider?.invoke()
        )

    suspend fun initialize() = withContext(Dispatchers.IO) {
        val filtersDir = File(context.filesDir, "filters").apply { mkdirs() }
        discoveredCandidates.clear()

        // 1. Copy bundled filter packages to filesDir/filters (preserving legacy assets untouched).
        try {
            // Some AssetManager implementations (and Robolectric) return flattened nested paths such
            // as `pkg/assets/file.png` instead of only direct children; normalize to the top-level
            // entry names under `filters/` so both direct and flattened listings behave identically.
            val rawAssetEntries = context.assets.list("filters") ?: emptyArray()
            val assetFilters: Array<String> = rawAssetEntries
                .map { it.substringBefore('/') }
                .filter { it.isNotEmpty() }
                .distinct()
                .toTypedArray()
            val validPackageIds = assetFilters.map { it.removeSuffix(".xfilter") }.toSet()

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
                        } else if (result is PackageInstaller.InstallResult.Failure) {
                            Log.w(TAG, "Skipping bundled archive $item: ${result.reason}")
                        }
                    }
                } else {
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

        // 2. Scan discovered package directories and expose ONLY compatible xfilter/4 packages.
        val installedDirs = filtersDir
            .listFiles { f -> f.isDirectory && !f.name.contains("_tmp_") }
            ?.sortedBy { it.name }
            ?: emptyList()

        for (dir in installedDirs) {
            val manifestFile = File(dir, "manifest.json")
            if (!manifestFile.exists()) continue
            val candidate = buildCandidateDescriptor(dir, isBundled = true) ?: continue
            discoveredCandidates[candidate.id] = candidate
        }

        refreshCompatibleCatalog()
        // Requirement 5: Normal camera operates by default without an execution plan.
    }

    /**
     * Re-evaluates all discovered packages against the current [capabilitySnapshotProvider],
     * [certificationEvidence], and [planResolverOptions], exposing ONLY valid compatible
     * `xfilter/4` packages in [installedFilters].
     */
    @Synchronized
    fun refreshCompatibleCatalog() {
        val snapshot = capabilitySnapshotProvider()
        val compatible = ArrayList<InstalledFilter>()
        for (candidate in discoveredCandidates.values) {
            val eligibility = evaluateXacaPackageEligibility(
                packageDir = candidate.packageDir,
                snapshot = snapshot,
                options = resolverOptionsFor(candidate.id)
            )
            if (eligibility is PackageEligibility.Compatible) {
                compiledCache[candidate.id] = eligibility.effect
                compatible.add(candidate)
            } else if (eligibility is PackageEligibility.Excluded) {
                XacaRuntimeDiagnostics.log(
                    site = "FilterRepository.refreshCompatibleCatalog",
                    packageId = candidate.id,
                    packageSchema = eligibility.schema,
                    runtimePath = "catalog_excluded",
                    fallbackReason = eligibility.reason
                )
            }
        }
        compatible.sortWith(compareBy<InstalledFilter> { it.name.lowercase() }.thenBy { it.id })
        _installedFilters.value = compatible
    }

    private sealed class PackageEligibility {
        data class Compatible(
            val effect: CompiledEffect,
            val plan: ExecutionPlan
        ) : PackageEligibility()

        data class Excluded(
            val schema: String?,
            val reason: String
        ) : PackageEligibility()
    }

    private fun buildCandidateDescriptor(dir: File, isBundled: Boolean): InstalledFilter? {
        val manifestFile = File(dir, "manifest.json")
        if (!manifestFile.exists()) return null
        return try {
            val json = JSONObject(manifestFile.readText())
            val id = json.optString("id", dir.name).takeIf { it.isNotBlank() } ?: dir.name
            val name = json.optString("name", id)
            val desc = json.optString("description", "")
            val prevFile = File(dir, "preview.jpg").takeIf { it.exists() }
                ?: File(dir, "thumbnail.png").takeIf { it.exists() }
            InstalledFilter(
                id = id,
                name = name,
                description = desc,
                previewPath = prevFile?.absolutePath,
                packageDir = dir,
                isBundled = isBundled
            )
        } catch (e: Exception) {
            Log.w(TAG, "Skipping unreadable manifest in ${dir.name}: ${e.message}")
            null
        }
    }

    private fun evaluateXacaPackageEligibility(
        packageDir: File,
        snapshot: DeviceCapabilitySnapshot,
        options: ExecutionPlanResolverOptions
    ): PackageEligibility {
        val manifestFile = File(packageDir, "manifest.json")
        if (!manifestFile.exists()) {
            return PackageEligibility.Excluded(null, "missing_manifest")
        }
        val json = try {
            JSONObject(manifestFile.readText())
        } catch (e: Exception) {
            return PackageEligibility.Excluded(null, "malformed_json:${e.message}")
        }
        val rawSchema = json.optString("schema", "").takeIf { it.isNotBlank() }
        if (rawSchema != REQUIRED_SCHEMA) {
            return PackageEligibility.Excluded(rawSchema, "non_xfilter4_schema:${rawSchema ?: "legacy"}")
        }
        val manifestValidation = PackageValidator.validateManifest(json, certificationEvidence)
        if (!manifestValidation.isValid) {
            return PackageEligibility.Excluded(
                rawSchema,
                "invalid_manifest:${manifestValidation.errorReason ?: "unknown"}"
            )
        }
        val budgetValidation = PackageBudgets.validateContent(json, packageDir)
        if (!budgetValidation.isValid) {
            return PackageEligibility.Excluded(
                rawSchema,
                "budget_invalid:${budgetValidation.errorReason ?: "unknown"}"
            )
        }
        val effect = try {
            Compiler.compile(json, packageDir, certificationEvidence = certificationEvidence)
        } catch (e: Exception) {
            return PackageEligibility.Excluded(rawSchema, "compile_failed:${e.message}")
        }
        if (effect.visualContract == null) {
            return PackageEligibility.Excluded(rawSchema, "missing_visual_contract")
        }
        val packageVersion = json.optString("version", "0.0.0")
        val evidence = resolveVariantResourceEvidence(effect, snapshot.compatibilityKeys)
        val resolution = ExecutionPlanResolver.resolve(
            packageId = effect.packageId,
            packageVersion = packageVersion,
            contract = effect.visualContract,
            budgets = effect.budgets,
            snapshot = snapshot,
            resourceEvidence = evidence,
            options = options
        )
        if (resolution !is PlanResolution.Selected) {
            val unsupported = resolution as? PlanResolution.Unsupported
            return PackageEligibility.Excluded(
                rawSchema,
                "plan_unsupported:${unsupported?.reason ?: "unknown"}:${unsupported?.explanation ?: ""}"
            )
        }
        val binding = ExecutionPlanBinder.bind(resolution.plan, effect)
        if (binding !is ExecutionPlanBindingResult.Bound) {
            val invalid = binding as ExecutionPlanBindingResult.Invalid
            return PackageEligibility.Excluded(rawSchema, "plan_bind_invalid:${invalid.reason}")
        }
        return PackageEligibility.Compatible(effect = effect, plan = resolution.plan)
    }

    /**
     * Install a `.xfilter` or `.zip` package selected by the user at runtime. Only valid,
     * compatible `xfilter/4` packages are accepted into the usable catalog and activated;
     * non-`xfilter/4` or uncertified/incompatible packages fail closed without disturbing the
     * active snapshot.
     */
    suspend fun installFromUri(uri: android.net.Uri): PackageInstaller.InstallResult = withContext(Dispatchers.IO) {
        if (recordingMutationGuard?.invoke() == true) {
            return@withContext PackageInstaller.InstallResult.Failure(
                "Filter import is disabled while video recording is active"
            )
        }
        val fallbackId = "user_pkg_${System.currentTimeMillis()}"
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: return@withContext PackageInstaller.InstallResult.Failure("Unable to open selected package URI")

        val result = inputStream.use { stream ->
            installer.installFromStream(stream, fallbackId, certificationEvidence = certificationEvidence)
        }

        if (result is PackageInstaller.InstallResult.Success) {
            val pkgDir = result.packageDir
            val snapshot = capabilitySnapshotProvider()
            val eligibility = evaluateXacaPackageEligibility(pkgDir, snapshot, resolverOptionsFor(result.effect.packageId))
            if (eligibility !is PackageEligibility.Compatible) {
                val reason = (eligibility as? PackageEligibility.Excluded)?.reason
                    ?: "Package is incompatible with standalone XACA runtime"
                if (discoveredCandidates[result.effect.packageId]?.isBundled != true) {
                    runCatching { pkgDir.deleteRecursively() }
                }
                return@withContext PackageInstaller.InstallResult.Failure(
                    "Rejected package '${result.effect.packageId}': $reason"
                )
            }
            val effect = eligibility.effect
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
            synchronized(this@FilterRepository) {
                discoveredCandidates[effect.packageId] = newFilter
                compiledCache[effect.packageId] = effect
                val updated = (_installedFilters.value.filterNot { it.id == effect.packageId } + newFilter)
                    .sortedWith(compareBy<InstalledFilter> { it.name.lowercase() }.thenBy { it.id })
                _installedFilters.value = updated
            }
            selectFilter(effect.packageId)
            return@withContext PackageInstaller.InstallResult.Success(effect, pkgDir)
        }
        result
    }

    /**
     * Exclusive XACA synchronous-preparation entry point: resolves an immutable [ExecutionPlan]
     * using provenanced [VariantResourceEvidence], binds its concrete closure, prepares selective
     * GPU uploads, and returns [PackagePreloader.SwitchResult.Preparing]. Active output changes
     * atomically only after genuine GPU readiness in [onPreloadFrameStepped].
     */
    fun selectFilter(filterId: String): PackagePreloader.SwitchResult {
        if (recordingMutationGuard?.invoke() == true) {
            val reason = "Filter switching is disabled while video recording is active"
            _lastSwitchError.value = reason
            return PackagePreloader.SwitchResult.RolledBack(
                preservedEffect = _activeSnapshot.value.effect ?: _activeEffect.value,
                failedPackageId = filterId,
                failureReason = reason
            )
        }
        val (seq, supersededPending) = synchronized(activationTransactionLock) {
            val nextSeq = ++selectionSequence
            val prev = pendingPlanSelection
            pendingPlanSelection = null
            _pendingPlanFilterId.value = null
            nextSeq to prev
        }
        if (supersededPending != null) {
            preloader.cancelActivationGeneration(
                supersededPending.activationGeneration,
                "Superseded by selection '$filterId'",
                supersededPending.textureCache ?: textureCacheProvider(),
                supersededPending.glbModelCache ?: glbModelCacheProvider()
            )
        }

        val installed = _installedFilters.value.find { it.id == filterId }
        val dir = installed?.packageDir
        if (dir == null || !dir.exists()) {
            val discoveredDir = discoveredCandidates[filterId]?.packageDir
            val excludedSchema = discoveredDir?.let { readPackageSchema(it) }
            val reason = if (discoveredDir != null) {
                "Package '$filterId' (schema=${excludedSchema ?: "legacy"}) is not eligible in the standalone XACA catalog"
            } else {
                "Package '$filterId' is not installed in the usable XACA catalog"
            }
            return rollbackPlanSelection(
                filterId = filterId,
                reason = reason,
                packageSchema = excludedSchema,
                runtimePath = "xaca_rejected_non_catalog_package"
            )
        }

        val effect = compiledCache[filterId] ?: runCatching {
            val json = JSONObject(File(dir, "manifest.json").readText())
            if (json.optString("schema", "") != REQUIRED_SCHEMA) null
            else Compiler.compile(json, dir, certificationEvidence = certificationEvidence)
        }.getOrNull()?.also { compiledCache[filterId] = it }

        if (effect == null || effect.schemaVersion != REQUIRED_SCHEMA || effect.visualContract == null) {
            return rollbackPlanSelection(
                filterId = filterId,
                reason = "Package '$filterId' is not a valid xfilter/4 visual-contract package",
                packageSchema = effect?.schemaVersion ?: readPackageSchema(dir),
                runtimePath = "xaca_rejected_invalid_schema"
            )
        }

        val snapshot = capabilitySnapshotProvider()
        val packageVersion = readPackageVersion(dir)
        val evidence = resolveVariantResourceEvidence(effect, snapshot.compatibilityKeys)
        val resolution = ExecutionPlanResolver.resolve(
            packageId = effect.packageId,
            packageVersion = packageVersion,
            contract = effect.visualContract,
            budgets = effect.budgets,
            snapshot = snapshot,
            resourceEvidence = evidence,
            options = resolverOptionsFor(effect.packageId)
        )
        if (resolution !is PlanResolution.Selected) {
            val unsupported = resolution as? PlanResolution.Unsupported
            val reason = unsupported?.explanation ?: "No compatible execution plan for '$filterId'"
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
        val glbCache = glbModelCacheProvider()
        val maxTexSize = resolvePlanTextureMaxSize(resolution.plan, snapshot)
        val prepared = preloader.preparePlanActivation(
            packageId = filterId,
            packageDir = dir,
            executionPlan = resolution.plan,
            textureCache = cache,
            tierMaxTextureSize = maxTexSize,
            glbModelCache = glbCache
        )
        if (prepared !is PlanPreparationResult.Prepared) {
            val reason = (prepared as? PlanPreparationResult.Failed)?.reason
                ?: "Plan preparation failed for '$filterId'"
            return rollbackPlanSelection(
                filterId = filterId,
                reason = reason,
                planId = resolution.plan.planId,
                variantId = resolution.plan.variantId,
                packageSchema = effect.schemaVersion,
                runtimePath = "xaca_plan_prepare_failed"
            )
        }
        onAfterPrepareBeforeRegisterForTest?.invoke(prepared.ticket.activationGeneration)
        val registered = synchronized(activationTransactionLock) {
            if (seq != selectionSequence || !preloader.isGenerationLatest(prepared.ticket.activationGeneration)) {
                false
            } else {
                pendingPlanSelection = PendingPlanSelection(
                    filterId = filterId,
                    activationGeneration = prepared.ticket.activationGeneration,
                    selectionSequence = seq,
                    textureCache = cache,
                    glbModelCache = glbCache,
                    planId = resolution.plan.planId,
                    variantId = resolution.plan.variantId,
                    packageSchema = effect.schemaVersion,
                    isCpuPrepared = true
                )
                _pendingPlanFilterId.value = filterId
                _lastSwitchError.value = null
                true
            }
        }
        if (!registered) {
            preloader.cancelActivationGeneration(
                prepared.ticket.activationGeneration,
                "Superseded during preparation for '$filterId'",
                cache,
                glbCache
            )
            return PackagePreloader.SwitchResult.RolledBack(
                preservedEffect = _activeSnapshot.value.effect ?: _activeEffect.value,
                failedPackageId = filterId,
                failureReason = "Selection '$filterId' superseded during preparation"
            )
        }
        Log.i(TAG, "Preparing XACA plan activation for '$filterId' generation=${prepared.ticket.activationGeneration}")
        XacaRuntimeDiagnostics.log(
            site = "FilterRepository.selectFilter",
            packageId = filterId,
            packageSchema = effect.schemaVersion,
            runtimePath = "xaca_plan_preparing",
            planId = resolution.plan.planId,
            variantId = resolution.plan.variantId
        )
        return PackagePreloader.SwitchResult.Preparing(
            activationGeneration = prepared.ticket.activationGeneration,
            packageId = filterId
        )
    }

    /**
     * A10 + A01 + A04: Non-blocking UI-thread selection entry point for standalone XACA.
     * Reserves a monotonic generation atomically, preserves the active output uninterrupted, and
     * dispatches plan resolution (with provenanced [VariantResourceEvidence]), validation, hashing,
     * compilation, binding, texture decoding, and GLB CPU parsing onto [PackagePreloader]'s
     * background preparation executor with generation-aware cancellation.
     */
    fun selectFilterAsync(filterId: String): PackagePreloader.SwitchResult {
        if (recordingMutationGuard?.invoke() == true) {
            val reason = "Filter switching is disabled while video recording is active"
            _lastSwitchError.value = reason
            return PackagePreloader.SwitchResult.RolledBack(
                preservedEffect = _activeSnapshot.value.effect ?: _activeEffect.value,
                failedPackageId = filterId,
                failureReason = reason
            )
        }
        val installed = _installedFilters.value.find { it.id == filterId }
        val dir = installed?.packageDir
        val effect = compiledCache[filterId]
        if (dir == null || !dir.exists() || effect == null ||
            effect.schemaVersion != REQUIRED_SCHEMA || effect.visualContract == null
        ) {
            return selectFilter(filterId)
        }
        val cache = textureCacheProvider()
        if (cache == null) {
            return rollbackPlanSelection(
                filterId = filterId,
                reason = "GPU resources not ready: TextureCache unavailable for '$filterId'",
                packageSchema = effect.schemaVersion,
                runtimePath = "xaca_plan_gpu_not_ready"
            )
        }
        val glbCache = glbModelCacheProvider()
        val snapshotForPlan = capabilitySnapshotProvider()
        val resolverOptionsSnapshot = resolverOptionsFor(filterId)

        val seq: Long
        val reserved: PackagePreloader.ReservedActivationGeneration
        val prevPending: PendingPlanSelection?
        synchronized(activationTransactionLock) {
            seq = ++selectionSequence
            prevPending = pendingPlanSelection
            reserved = preloader.reserveActivationGeneration(filterId)
            if (reserved.pausedFailureReason == null) {
                pendingPlanSelection = PendingPlanSelection(
                    filterId = filterId,
                    activationGeneration = reserved.generation,
                    selectionSequence = seq,
                    textureCache = cache,
                    glbModelCache = glbCache,
                    packageSchema = effect.schemaVersion,
                    isCpuPrepared = false
                )
                _pendingPlanFilterId.value = filterId
                _lastSwitchError.value = null
            } else {
                pendingPlanSelection = null
                _pendingPlanFilterId.value = null
            }
        }
        if (reserved.stalePendingAssetPaths.isNotEmpty()) {
            preloader.retirePlanResources(
                reserved.stalePendingAssetPaths,
                prevPending?.textureCache ?: cache,
                prevPending?.glbModelCache ?: glbCache
            )
        }
        if (reserved.pausedFailureReason != null) {
            return rollbackPlanSelection(
                filterId = filterId,
                reason = reserved.pausedFailureReason,
                packageSchema = effect.schemaVersion,
                runtimePath = "xaca_plan_prepare_failed"
            )
        }

        val generation = reserved.generation
        val submitted = preloader.submitAsyncPlanPreparation {
            val stillSelectedBeforeResolve = synchronized(activationTransactionLock) {
                seq == selectionSequence && preloader.isGenerationCurrent(generation)
            }
            if (!stillSelectedBeforeResolve) {
                preloader.cancelActivationGeneration(
                    generation,
                    "Superseded before async resolution for '$filterId'",
                    cache,
                    glbCache
                )
                return@submitAsyncPlanPreparation
            }
            onAsyncPrepPhaseForTest?.invoke("resolve_plan", generation)
            val packageVersion = readPackageVersion(dir)
            val evidence = resolveVariantResourceEvidence(effect, snapshotForPlan.compatibilityKeys)
            val resolution = ExecutionPlanResolver.resolve(
                packageId = effect.packageId,
                packageVersion = packageVersion,
                contract = effect.visualContract,
                budgets = effect.budgets,
                snapshot = snapshotForPlan,
                resourceEvidence = evidence,
                options = resolverOptionsSnapshot
            )
            if (resolution !is PlanResolution.Selected) {
                val unsupported = resolution as? PlanResolution.Unsupported
                val reason = unsupported?.explanation ?: "No compatible execution plan for '$filterId'"
                preloader.cancelActivationGeneration(generation, reason, cache, glbCache)
                val shouldPublishError = synchronized(activationTransactionLock) {
                    if (seq == selectionSequence && pendingPlanSelection?.activationGeneration == generation) {
                        pendingPlanSelection = null
                        _pendingPlanFilterId.value = null
                        true
                    } else {
                        false
                    }
                }
                if (shouldPublishError) {
                    rollbackPlanSelection(
                        filterId = filterId,
                        reason = reason,
                        packageSchema = effect.schemaVersion,
                        runtimePath = "xaca_plan_unsupported",
                        diagnosticFallbackReason = unsupported?.let { "${it.reason}: ${it.explanation}" } ?: reason
                    )
                }
                return@submitAsyncPlanPreparation
            }

            val maxTexSize = resolvePlanTextureMaxSize(resolution.plan, snapshotForPlan)
            val prepared = preloader.prepareReservedPlanActivation(
                generation = generation,
                packageId = filterId,
                packageDir = dir,
                executionPlan = resolution.plan,
                textureCache = cache,
                tierMaxTextureSize = maxTexSize,
                glbModelCache = glbCache,
                onPhaseForTest = onAsyncPrepPhaseForTest
            )
            if (prepared !is PlanPreparationResult.Prepared) {
                val reason = (prepared as? PlanPreparationResult.Failed)?.reason
                    ?: "Plan preparation failed for '$filterId'"
                val shouldPublishError = synchronized(activationTransactionLock) {
                    if (seq == selectionSequence && pendingPlanSelection?.activationGeneration == generation) {
                        pendingPlanSelection = null
                        _pendingPlanFilterId.value = null
                        true
                    } else {
                        false
                    }
                }
                if (shouldPublishError) {
                    rollbackPlanSelection(
                        filterId = filterId,
                        reason = reason,
                        planId = resolution.plan.planId,
                        variantId = resolution.plan.variantId,
                        packageSchema = effect.schemaVersion,
                        runtimePath = "xaca_plan_prepare_failed"
                    )
                }
                return@submitAsyncPlanPreparation
            }

            onAfterPrepareBeforeRegisterForTest?.invoke(generation)
            val registered = synchronized(activationTransactionLock) {
                val current = pendingPlanSelection
                if (seq != selectionSequence ||
                    current == null ||
                    current.activationGeneration != generation ||
                    !preloader.isGenerationLatest(generation)
                ) {
                    false
                } else {
                    pendingPlanSelection = current.copy(
                        planId = resolution.plan.planId,
                        variantId = resolution.plan.variantId,
                        packageSchema = effect.schemaVersion,
                        isCpuPrepared = true
                    )
                    _lastSwitchError.value = null
                    true
                }
            }
            if (!registered) {
                preloader.cancelActivationGeneration(
                    generation,
                    "Superseded during async preparation for '$filterId'",
                    cache,
                    glbCache
                )
            } else {
                Log.i(TAG, "Async CPU prep completed for XACA plan '$filterId' generation=$generation")
            }
        }

        if (submitted == null) {
            synchronized(activationTransactionLock) {
                if (seq == selectionSequence && pendingPlanSelection?.activationGeneration == generation) {
                    pendingPlanSelection = null
                    _pendingPlanFilterId.value = null
                }
            }
            preloader.cancelActivationGeneration(generation, "PackagePreloader shut down", cache, glbCache)
            return rollbackPlanSelection(
                filterId = filterId,
                reason = "PackagePreloader is shut down; cannot prepare '$filterId'",
                packageSchema = effect.schemaVersion,
                runtimePath = "xaca_plan_prepare_failed"
            )
        }
        latestAsyncPrepFuture = submitted
        Log.i(TAG, "Queued async XACA plan preparation for '$filterId' generation=$generation")
        XacaRuntimeDiagnostics.log(
            site = "FilterRepository.selectFilterAsync",
            packageId = filterId,
            packageSchema = effect.schemaVersion,
            runtimePath = "xaca_plan_preparing"
        )
        return PackagePreloader.SwitchResult.Preparing(
            activationGeneration = generation,
            packageId = filterId
        )
    }

    /**
     * A06/A01: called on the GL frame path immediately after `PackagePreloader.stepGlUploads`.
     * Executes generation validation, readiness commit, pending-state clearing and active snapshot
     * publication as ONE atomic transaction under [activationTransactionLock].
     */
    fun onPreloadFrameStepped(currentContextGeneration: Int) {
        onBeforeCommitTransactionForTest?.invoke()
        val pending: PendingPlanSelection
        val cache: TextureCache?
        val glbCache: GlbModelCache?
        val outcome: PackagePreloader.PlanCommitOutcome
        synchronized(activationTransactionLock) {
            val currentPending = pendingPlanSelection ?: return
            if (currentPending.selectionSequence != selectionSequence) {
                pendingPlanSelection = null
                _pendingPlanFilterId.value = null
                return
            }
            if (!currentPending.isCpuPrepared) {
                return
            }
            pending = currentPending
            cache = pending.textureCache ?: textureCacheProvider()
            glbCache = pending.glbModelCache ?: glbModelCacheProvider()
            val effectiveContextGen = cache?.resourceOwner?.contextGeneration ?: currentContextGeneration
            val current = _activeSnapshot.value.effect ?: _activeEffect.value
            outcome = preloader.commitPreparedPlan(
                activationGeneration = pending.activationGeneration,
                currentActive = current,
                currentContextGeneration = effectiveContextGen
            )
            when (val res = outcome.result) {
                is PlanActivationResult.Pending -> Unit
                is PlanActivationResult.Activated -> {
                    pendingPlanSelection = null
                    _pendingPlanFilterId.value = null
                    compiledCache[pending.filterId] = res.activeEffect
                    publishSnapshotLocked(
                        RuntimeExecutionSnapshot(
                            filterId = pending.filterId,
                            packageId = res.activeEffect.packageId,
                            effect = res.activeEffect,
                            executionPlan = res.plan,
                            activationGeneration = res.activationGeneration
                        )
                    )
                    _lastSwitchError.value = null
                }
                is PlanActivationResult.RolledBack -> {
                    pendingPlanSelection = null
                    _pendingPlanFilterId.value = null
                    _lastSwitchError.value = res.failureReason
                }
            }
        }

        when (val res = outcome.result) {
            is PlanActivationResult.Pending -> Unit
            is PlanActivationResult.Activated -> {
                if (outcome.retiredAssetPaths.isNotEmpty()) {
                    preloader.retirePlanResources(outcome.retiredAssetPaths, cache, glbCache)
                }
                Log.i(TAG, "Activated XACA plan '${pending.filterId}' generation=${res.activationGeneration} plan=${res.plan.planId}")
                XacaRuntimeDiagnostics.log(
                    site = "FilterRepository.onPreloadFrameStepped",
                    packageId = pending.filterId,
                    packageSchema = res.activeEffect.schemaVersion,
                    runtimePath = "xaca_plan_active",
                    planId = res.plan.planId,
                    variantId = res.plan.variantId
                )
            }
            is PlanActivationResult.RolledBack -> {
                Log.w(TAG, "XACA plan activation for '${pending.filterId}' rolled back: ${res.failureReason}")
                XacaRuntimeDiagnostics.log(
                    site = "FilterRepository.onPreloadFrameStepped",
                    packageId = pending.filterId,
                    packageSchema = pending.packageSchema,
                    runtimePath = "xaca_plan_rolled_back",
                    planId = pending.planId,
                    variantId = pending.variantId,
                    fallbackReason = res.failureReason
                )
            }
        }
    }

    fun cancelPendingPlanActivation(reason: String = "Cancelled") {
        cancelPendingPlanSelection(reason)
    }

    private fun cancelPendingPlanSelection(reason: String) {
        val pending = synchronized(activationTransactionLock) {
            val current = pendingPlanSelection
            if (current != null) {
                selectionSequence++
                pendingPlanSelection = null
                _pendingPlanFilterId.value = null
            }
            current
        }
        if (pending != null) {
            preloader.cancelActivationGeneration(
                pending.activationGeneration,
                reason,
                pending.textureCache ?: textureCacheProvider(),
                pending.glbModelCache ?: glbModelCacheProvider()
            )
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

    private fun publishSnapshotLocked(snapshot: RuntimeExecutionSnapshot) {
        activeSnapshotEpoch++
        val atomic = snapshot.copy(epoch = activeSnapshotEpoch)
        _activeSnapshot.value = atomic
        _activeEffect.value = atomic.effect
        _selectedFilterId.value = atomic.filterId
    }

    private fun readPackageVersion(dir: File): String = runCatching {
        JSONObject(File(dir, "manifest.json").readText()).optString("version", "0.0.0")
    }.getOrDefault("0.0.0")

    private fun readPackageSchema(dir: File): String? = runCatching {
        JSONObject(File(dir, "manifest.json").readText()).optString("schema", "").takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * Test registration helper: registers a package directory on disk and evaluates its standalone
     * XACA catalog eligibility under the repository's current [planResolverOptions] and
     * [certificationEvidence]. Returns the [InstalledFilter] only when compatible (`xfilter/4` +
     * valid contract + viable plan in the current mode); otherwise excludes it from [installedFilters]
     * and returns `null`.
     */
    @Synchronized
    internal fun registerInstalledPackageForTest(packageDir: File): InstalledFilter? {
        val candidate = buildCandidateDescriptor(packageDir, isBundled = false) ?: return null
        discoveredCandidates[candidate.id] = candidate
        val eligibility = evaluateXacaPackageEligibility(
            packageDir = packageDir,
            snapshot = capabilitySnapshotProvider(),
            options = resolverOptionsFor(candidate.id)
        )
        return if (eligibility is PackageEligibility.Compatible) {
            compiledCache[candidate.id] = eligibility.effect
            val updated = (_installedFilters.value.filterNot { it.id == candidate.id } + candidate)
                .sortedWith(compareBy<InstalledFilter> { it.name.lowercase() }.thenBy { it.id })
            _installedFilters.value = updated
            candidate
        } else {
            _installedFilters.value = _installedFilters.value.filterNot { it.id == candidate.id }
            null
        }
    }

    fun deselectFilter() {
        if (recordingMutationGuard?.invoke() == true) {
            _lastSwitchError.value = "Filter deselection is disabled while video recording is active"
            return
        }
        val prevPending: PendingPlanSelection?
        val retiredActivePaths: Set<String>
        synchronized(activationTransactionLock) {
            selectionSequence++
            prevPending = pendingPlanSelection
            pendingPlanSelection = null
            _pendingPlanFilterId.value = null
            publishSnapshotLocked(RuntimeExecutionSnapshot.EMPTY)
            _lastSwitchError.value = null
            retiredActivePaths = preloader.clearActivePlanForExternalSwitch()
        }
        val cache = prevPending?.textureCache ?: textureCacheProvider()
        val glbCache = prevPending?.glbModelCache ?: glbModelCacheProvider()
        if (prevPending != null) {
            preloader.cancelActivationGeneration(
                prevPending.activationGeneration,
                "Filter deselected",
                cache,
                glbCache
            )
        }
        if (retiredActivePaths.isNotEmpty()) {
            preloader.retirePlanResources(retiredActivePaths, cache, glbCache)
        }
    }

    private fun copyAssetDirectory(assetPath: String, destDir: File) {
        val entries = context.assets.list(assetPath) ?: emptyArray()
        if (entries.isEmpty()) {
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
