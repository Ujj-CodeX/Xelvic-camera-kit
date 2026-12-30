package com.example

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanCacheIdentity
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.PlanIdentity
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.capability.XacaRuntime
import com.example.engine.contract.PreservedSemantics
import com.example.engine.contract.VariantStatus
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.PackagePreloader
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.TextureCache
import com.example.engine.render.XelvicGlSurfaceView
import com.example.engine.scene.AnchorResolver
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.CompiledBudgets
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.PropertySlots
import com.example.engine.scene.SignalBus
import com.example.repository.FilterRepository
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * XACA X5.1 + A01 — end-to-end standalone XACA runtime activation integration:
 * - Exclusive XACA runtime is always ON in both debug and release (`PRODUCTION` resolver mode by default);
 * - Legacy schemas and unapproved experimental packages are excluded from the production catalog;
 * - Atomic plan activation publishes only after genuine GPU upload readiness;
 * - Rapid switching, deselection to Normal, and upload failure preserve previous valid active state;
 * - Phase0 telemetry, StillPipeline capture pinning, and PlanCacheIdentity enforce plan identity.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5XacaRuntimeIntegrationUnitTest {

    private lateinit var context: Context

    private val realPng: ByteArray by lazy {
        val candidates = listOf(
            File("app/src/main/assets/filters/ref_sticker_2d/assets/star.png"),
            File("src/main/assets/filters/ref_sticker_2d/assets/star.png"),
            File("../app/src/main/assets/filters/ref_sticker_2d/assets/star.png")
        )
        candidates.firstOrNull { it.isFile }?.readBytes()
            ?: error("bundled test PNG not found")
    }

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun standaloneXacaDefaultsToProductionNormalCameraAndRejectsLegacyAndExperimentalInProduction() {
        assertTrue(XacaRuntime.EXCLUSIVE_XACA_ENABLED)

        val repo = FilterRepository(context)
        assertEquals(PlanExecutionMode.PRODUCTION, repo.planResolverOptions.mode)
        assertEquals(RuntimeExecutionSnapshot.EMPTY, repo.activeSnapshot.value)
        assertNull(repo.activeEffect.value)

        // Legacy xfilter/3 is excluded from usable catalog and fails closed on selectFilter.
        val legacyDir = writeLegacyPackage("x5_legacy_rejected")
        assertNull(repo.registerInstalledPackageForTest(legacyDir))
        val legacySwitch = repo.selectFilter("x5_legacy_rejected")
        assertTrue(legacySwitch is PackagePreloader.SwitchResult.RolledBack)
        assertEquals(RuntimeExecutionSnapshot.EMPTY, repo.activeSnapshot.value)

        // Experimental xfilter/4 is also excluded in PRODUCTION mode.
        val expDir = writeTemporaryXfilter4Dir("xaca_exp_rejected")
        assertNull(repo.registerInstalledPackageForTest(expDir))
        assertTrue(repo.installedFilters.value.isEmpty())
        repo.preloader.shutdown()
    }

    @Test
    fun endToEndPlanActivationPublishesAtomicallyOnlyAfterGenuineGpuReadiness() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 16, maxTotalBytes = 1024 * 1024L)
        val repo = configuredRepository(cache)
        val base = installTemporaryXfilter4Fixture(repo, "xaca_runtime_base_pkg")
        assertTrue(repo.selectFilter(base.id) is PackagePreloader.SwitchResult.Preparing)
        repo.preloader.stepGlUploads(null, cache, maxUploadsPerFrame = 4, prioritizePackageId = base.id)
        repo.onPreloadFrameStepped(owner.contextGeneration)
        val baseSnapshot = repo.activeSnapshot.value
        assertEquals(base.id, baseSnapshot.effect?.packageId)
        assertNotNull(baseSnapshot.executionPlan)

        val tmp = installTemporaryXfilter4Fixture(repo, "xaca_runtime_tmp_pkg")
        val preparing = repo.selectFilter(tmp.id)
        assertTrue("Expected Preparing but was $preparing", preparing is PackagePreloader.SwitchResult.Preparing)
        // Not published yet: previous XACA snapshot stays active until GPU uploads complete.
        assertSame(baseSnapshot.effect, repo.activeSnapshot.value.effect)
        assertEquals(baseSnapshot.planId, repo.activeSnapshot.value.planId)
        assertEquals(tmp.id, repo.pendingPlanFilterId.value)
        assertNull(repo.preloader.getPreloaded(tmp.id))
        assertEquals(
            "Only plan-selected assets (tex_main + material tex_normal) are queued",
            2,
            repo.preloader.getPendingGpuUploadCount()
        )

        // Before stepping uploads, a commit attempt cannot activate.
        repo.onPreloadFrameStepped(owner.contextGeneration)
        assertEquals(base.id, repo.activeSnapshot.value.effect?.packageId)

        // Drive real GPU uploads on the GL path, then let the repository commit.
        repo.preloader.stepGlUploads(
            renderGraph = null,
            textureCache = cache,
            maxUploadsPerFrame = 4,
            prioritizePackageId = tmp.id
        )
        repo.onPreloadFrameStepped(owner.contextGeneration)

        val active = repo.activeSnapshot.value
        assertEquals(tmp.id, active.filterId)
        assertEquals(tmp.id, active.effect?.packageId)
        assertEquals(active.effect?.packageId, active.packageId)
        val plan = active.executionPlan
        assertNotNull("Active snapshot must carry the immutable execution plan", plan)
        assertEquals(plan!!.planId, active.planId)
        assertEquals(plan.contractHash, active.contractHash)
        assertEquals("universal", active.variantId)
        assertTrue(active.activationGeneration > 0L)
        assertEquals(active.activationGeneration, plan.activationGeneration)
        assertSame(active.effect, repo.activeEffect.value)
        assertEquals(tmp.id, repo.selectedFilterId.value)
        assertNull(repo.pendingPlanFilterId.value)
        assertEquals(0, repo.preloader.getPendingGpuUploadCount())

        // Cache identity includes package/version, plan, variant, texture setting and EGL generation.
        val cacheKey = repo.preloader.getActivePlanActivation()!!.cacheKey
        assertNotNull(cacheKey)
        val key = cacheKey!!
        assertEquals(tmp.id, key.packageId)
        assertEquals("1.0.0", key.packageVersion)
        assertEquals(active.planId, key.planId)
        assertEquals("universal", key.variantId)
        assertEquals(512, key.textureMaxSize)
        assertEquals(owner.contextGeneration, key.contextGeneration)
        assertSame(active.effect, repo.preloader.getPreloadedForPlan(key))

        // Selected asset consumption: only plan-selected assets were decoded/uploaded; unused/alt are not.
        assertNotNull(cache.getEntry(tmp.packageDir.resolve("assets/tex_main.png").absolutePath, 512))
        assertNotNull(cache.getEntry(tmp.packageDir.resolve("assets/tex_normal.png").absolutePath, 512))
        assertNull(cache.getEntry(tmp.packageDir.resolve("assets/tex_alt.png").absolutePath, 512))
        assertNull(cache.getEntry(tmp.packageDir.resolve("assets/tex_unused.png").absolutePath, 512))
        assertEquals(
            "A03: active bound effect restricts assets to the authoritative plan closure",
            setOf("tex_main", "tex_normal"),
            active.effect!!.assets.keys
        )
        assertEquals(plan.planId, active.effect!!.executionClosure?.planId)

        // Deselecting returns cleanly to Normal camera without an ExecutionPlan.
        repo.deselectFilter()
        val normal = repo.activeSnapshot.value
        assertTrue("Deselecting must publish a Normal snapshot", normal.isNormal)
        assertNull(normal.filterId)
        assertNull(normal.packageId)
        assertNull(normal.effect)
        assertNull(normal.executionPlan)
        assertNull(repo.activeEffect.value)
        repo.preloader.shutdown()
    }

    @Test
    fun rapidSwitchCancellationAndUploadFailureRollBackToPreviousSnapshot() {
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 16, maxTotalBytes = 1024 * 1024L)
        val repo = configuredRepository(cache)
        val base = installTemporaryXfilter4Fixture(repo, "x5_xaca_base")
        assertTrue(repo.selectFilter(base.id) is PackagePreloader.SwitchResult.Preparing)
        repo.preloader.stepGlUploads(null, cache, maxUploadsPerFrame = 4, prioritizePackageId = base.id)
        repo.onPreloadFrameStepped(owner.contextGeneration)

        // Rapid switch A -> B before uploads: A is superseded and can never become active.
        val tmpA = installTemporaryXfilter4Fixture(repo, "xaca_runtime_tmp_pkg_a")
        val tmpB = installTemporaryXfilter4Fixture(repo, "xaca_runtime_tmp_pkg_b")
        assertTrue(repo.selectFilter(tmpA.id) is PackagePreloader.SwitchResult.Preparing)
        assertTrue(repo.selectFilter(tmpB.id) is PackagePreloader.SwitchResult.Preparing)
        assertEquals("Only the newest pending selection's tasks remain", 2, repo.preloader.getPendingGpuUploadCount())
        repo.preloader.stepGlUploads(
            renderGraph = null,
            textureCache = cache,
            maxUploadsPerFrame = 4,
            prioritizePackageId = tmpB.id
        )
        repo.onPreloadFrameStepped(owner.contextGeneration)
        assertEquals(tmpB.id, repo.activeSnapshot.value.effect?.packageId)
        assertNotNull(repo.activeSnapshot.value.executionPlan)

        // Cancellation via deselectFilter clears pending plan tasks and returns to Normal camera.
        assertTrue(repo.selectFilter(tmpA.id) is PackagePreloader.SwitchResult.Preparing)
        repo.deselectFilter()
        assertNull(repo.activeSnapshot.value.effect)
        assertNull(repo.activeSnapshot.value.executionPlan)
        assertNull(repo.pendingPlanFilterId.value)
        assertEquals(0, repo.preloader.getPendingGpuUploadCount())

        // Upload failure: maxEntries=1 evicts tex_main from staging, deleting it forces upload failure
        // while preserving the previously active XACA filter!
        val failingCache = TextureCache(resourceOwner = owner, maxEntries = 4, maxTotalBytes = 1024 * 1024L)
        val failingRepo = configuredRepository(failingCache)
        val workingBase = installTemporaryXfilter4Fixture(failingRepo, "x5_xaca_rollback_base")
        assertTrue(failingRepo.selectFilter(workingBase.id) is PackagePreloader.SwitchResult.Preparing)
        failingRepo.preloader.stepGlUploads(null, failingCache, maxUploadsPerFrame = 4, prioritizePackageId = workingBase.id)
        failingRepo.onPreloadFrameStepped(owner.contextGeneration)
        val beforeFail = failingRepo.activeSnapshot.value
        assertNotNull(beforeFail.executionPlan)

        val singleSlotCache = TextureCache(resourceOwner = owner, maxEntries = 1, maxTotalBytes = 1024 * 1024L)
        failingRepo.textureCacheProvider = { singleSlotCache }
        val tmpFail = installTemporaryXfilter4Fixture(failingRepo, "xaca_runtime_tmp_pkg_fail")
        assertTrue(failingRepo.selectFilter(tmpFail.id) is PackagePreloader.SwitchResult.Preparing)
        val failingAsset = File(tmpFail.packageDir, "assets/tex_main.png")
        assertTrue(failingAsset.delete())
        failingRepo.preloader.stepGlUploads(
            renderGraph = null,
            textureCache = singleSlotCache,
            maxUploadsPerFrame = 4,
            prioritizePackageId = tmpFail.id
        )
        failingRepo.onPreloadFrameStepped(owner.contextGeneration)
        assertSame("Rollback must preserve previous working XACA effect", beforeFail.effect, failingRepo.activeSnapshot.value.effect)
        assertEquals(beforeFail.planId, failingRepo.activeSnapshot.value.planId)
        assertEquals(beforeFail.activationGeneration, failingRepo.activeSnapshot.value.activationGeneration)
        assertNull(failingRepo.pendingPlanFilterId.value)
        assertTrue(
            failingRepo.lastSwitchError.value.orEmpty(),
            failingRepo.lastSwitchError.value.orEmpty().contains("GPU upload failed")
        )
        repo.preloader.shutdown()
        failingRepo.preloader.shutdown()
    }

    @Test
    fun executionPlanTelemetryTravelsOnExistingPhase0ReportAndPreviewSnapshot() {
        val view = XelvicGlSurfaceView(context)
        val effect = minimalEffect("x5_plan_view")
        val plan = fakePlan("x5_plan_view", "view")
        val snapshot = RuntimeExecutionSnapshot(
            filterId = "x5_plan_view",
            packageId = "x5_plan_view",
            effect = effect,
            executionPlan = plan,
            activationGeneration = 7L
        )
        view.applyRuntimeSnapshot(snapshot)
        assertSame(effect, view.activeEffect)
        assertSame(plan, view.activeExecutionPlan)
        assertSame(snapshot, view.activeRuntimeSnapshot)
        assertSame(snapshot, view.compositionSurface.activeRuntimeSnapshot)
        assertEquals(plan.planId, view.phase0Telemetry.executionPlanId)
        assertEquals(plan.contractHash, view.phase0Telemetry.executionPlanContractHash)
        assertEquals("universal", view.phase0Telemetry.executionPlanVariantId)
        assertEquals(7L, view.phase0Telemetry.executionPlanActivationGeneration)
        val report = view.phase0Telemetry.report()
        assertTrue(report.contains("executionPlan planId=${plan.planId}"))
        assertTrue(report.contains("contractHash=${plan.contractHash}"))
        assertTrue(report.contains("variant=universal"))
        assertTrue(report.contains("activationGeneration=7"))

        // Returning to Normal clears plan identity; planless filter snapshot fails closed.
        view.applyRuntimeSnapshot(RuntimeExecutionSnapshot.EMPTY)
        assertNull(view.activeEffect)
        assertNull(view.activeExecutionPlan)
        assertNull(view.phase0Telemetry.executionPlanId)
        assertEquals(0L, view.phase0Telemetry.executionPlanActivationGeneration)
    }

    @Test
    fun stillPipelinePinsPlanSnapshotSuppliedAtCaptureRequest() {
        val snapshotA = RuntimeExecutionSnapshot(
            filterId = "pkg_a",
            packageId = "pkg_a",
            effect = minimalEffect("pkg_a"),
            executionPlan = fakePlan("pkg_a", "a"),
            activationGeneration = 4L
        )
        val pipeline = StillPipeline()
        try {
            val resultA = pipeline.processStillPhoto(
                rawCaptureBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888),
                effect = snapshotA.effect,
                isFrontCamera = true,
                rotationDegrees = 0,
                targetAspectRatio = 1f,
                sourceAlreadyMirrored = false,
                runtimeSnapshot = snapshotA
            )
            assertEquals(snapshotA.planId, resultA.planId)
            assertEquals(snapshotA.contractHash, resultA.contractHash)
            assertEquals("universal", resultA.variantId)
            assertEquals(4L, resultA.activationGeneration)
        } finally {
            pipeline.release()
        }
    }

    @Test
    fun planCacheIdentityAndTextureInvalidationPreventCrossPlanReuse() {
        val plan = fakePlan("pkg_cache", "cache")
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 8, maxTotalBytes = 1024 * 1024L)
        val path = File(context.filesDir, "x5_cache_asset.png").apply { writeBytes(realPng) }.absolutePath
        assertTrue(cache.preloadDecodeToStaging(path, 512))
        assertNotNull(cache.getOrLoad(path, 512))
        assertNotNull(cache.getEntry(path, 512))

        val keyG0 = PlanCacheIdentity.of(plan, 512, owner.contextGeneration)
        val keyOtherGen = PlanCacheIdentity.of(plan, 512, owner.contextGeneration + 1)
        val keyOtherSetting = PlanCacheIdentity.of(plan, 256, owner.contextGeneration)
        assertTrue(keyG0 != keyOtherGen && keyG0 != keyOtherSetting)
        assertTrue(keyG0.toString().contains(plan.packageId))
        assertTrue(keyG0.toString().contains(plan.planId))
        assertEquals("universal", keyG0.variantId)
        assertEquals("1.0.0", keyG0.packageVersion)

        cache.invalidateAssets(listOf(path))
        assertNull("Invalidated asset must not survive cross-plan reuse", cache.getEntry(path, 512))
    }

    private fun configuredRepository(cache: TextureCache): FilterRepository {
        val repo = FilterRepository(context)
        repo.planResolverOptions = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        repo.capabilitySnapshotProvider = { DeviceCapabilitySnapshot.unknown(compatKeys()) }
        repo.textureCacheProvider = { cache }
        repo.planTextureMaxSizeOverride = { 512 }
        return repo
    }

    private fun writeTemporaryXfilter4Dir(id: String): File {
        val fixture = JSONObject(
            javaClass.classLoader!!.getResourceAsStream("xaca/xfilter4_runtime_temporary.json")!!
                .bufferedReader().use { it.readText() }
        ).apply { put("id", id); put("name", id) }
        val dir = File(context.filesDir, "filters/$id").apply { deleteRecursively(); mkdirs() }
        File(dir, "manifest.json").writeText(fixture.toString())
        for (asset in listOf("tex_main", "tex_normal", "tex_alt", "tex_unused")) {
            val file = File(dir, "assets/$asset.png")
            file.parentFile?.mkdirs()
            file.writeBytes(realPng)
        }
        return dir
    }

    private fun installTemporaryXfilter4Fixture(repo: FilterRepository, id: String): com.example.repository.InstalledFilter =
        repo.registerInstalledPackageForTest(writeTemporaryXfilter4Dir(id))
            ?: error("Registering temporary xfilter/4 fixture '$id' failed")

    private fun writeLegacyPackage(id: String): File {
        val dir = File(context.filesDir, "filters/$id").apply { deleteRecursively(); mkdirs() }
        val manifest = JSONObject().apply {
            put("schema", "xfilter/3")
            put("id", id)
            put("name", id)
            put("version", "1.0.0")
            put("assets", org.json.JSONArray().put(JSONObject().apply {
                put("id", "tex_main"); put("type", "image"); put("path", "assets/tex.png")
            }))
            put("nodes", org.json.JSONArray())
            put("budgets", JSONObject().put("maxPackageBytes", 1048576))
        }
        File(dir, "manifest.json").writeText(manifest.toString())
        val asset = File(dir, "assets/tex.png")
        asset.parentFile?.mkdirs()
        asset.writeBytes(realPng)
        return dir
    }

    private fun compatKeys(): CapabilityCompatibilityKeys = CapabilityCompatibilityKeys(
        engineVersion = "test-engine",
        packageSchemaVersion = "xfilter/4",
        modelVersion = "test-model",
        topologyId = "test-topology",
        osSdkInt = 34,
        glRenderer = "Test GPU",
        glVendor = "Test Vendor",
        deviceModel = "test-device",
        socModel = "test-soc",
        appVersionCode = 1
    )

    private fun fakePlan(packageId: String, suffix: String): ExecutionPlan = ExecutionPlan(
        identity = PlanIdentity(
            planId = ("plan_" + suffix).padEnd(64, '0').take(64),
            contractHash = ("contract_" + suffix).padEnd(64, 'c').take(64)
        ),
        activationGeneration = 0L,
        packageId = packageId,
        packageVersion = "1.0.0",
        variantId = "universal",
        variantStatus = VariantStatus.EXPERIMENTAL,
        productionCompatible = false,
        selectedAssets = emptyList(),
        requiredEffects = emptyList(),
        preserve = PreservedSemantics(true, true, true, true, true, true),
        execution = emptyMap(),
        budgets = CompiledBudgets(maxPackageBytes = 1024),
        compatibilityKeys = compatKeys()
    )

    private fun minimalEffect(packageId: String): CompiledEffect = CompiledEffect(
        packageId = packageId,
        packageName = packageId,
        schemaVersion = "xfilter/4",
        nodes = emptyList(),
        materials = emptyMap(),
        assets = emptyMap(),
        lighting = null,
        signalBus = SignalBus(1, emptyList(), emptyMap()),
        behaviorRunner = BehaviorRunner(emptyList(), emptyList(), emptyList(), emptyList(), 0),
        anchorResolver = AnchorResolver(emptyMap()),
        propertySlots = PropertySlots(0)
    )
}
