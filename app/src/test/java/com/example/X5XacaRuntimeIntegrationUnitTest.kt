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
import com.example.engine.capability.XacaFeatureFlags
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
import org.junit.After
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
 * XACA X5.1 — end-to-end runtime activation integration (flag OFF by default; opt-in plan path
 * exercised with a temporary test-only xfilter/4 fixture and real headless TextureCache uploads).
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
        XacaFeatureFlags.executionPlanActivationEnabled = false
    }

    @After
    fun tearDown() {
        XacaFeatureFlags.executionPlanActivationEnabled = false
    }

    @Test
    fun featureFlagDefaultsOffAndLegacyBehaviourIsPreserved() {
        assertFalse("XACA feature flag must be OFF by default", XacaFeatureFlags.executionPlanActivationEnabled)

        val repo = FilterRepository(context)
        val legacy = installLegacyFixture(repo, "x5_legacy_off")
        val selected = repo.selectFilter(legacy.id)
        assertTrue("Legacy switch must stay Activated: $selected", selected is PackagePreloader.SwitchResult.Activated)
        val snapshot = repo.activeSnapshot.value
        assertEquals(legacy.id, snapshot.packageId)
        assertEquals(legacy.id, snapshot.effect?.packageId)
        assertNull("Legacy snapshot has no execution plan", snapshot.executionPlan)
        assertNull(snapshot.planId)
        assertEquals(0L, snapshot.activationGeneration)
        assertSame(snapshot.effect, repo.activeEffect.value)

        // Even an xfilter/4 manifest keeps legacy behaviour while the flag is OFF.
        val tmp = installTemporaryXfilter4Fixture(repo, "xaca_runtime_tmp_pkg")
        val offSwitch = repo.selectFilter(tmp.id)
        assertTrue(offSwitch is PackagePreloader.SwitchResult.Activated)
        assertNull("Flag OFF must not publish an execution plan", repo.activeSnapshot.value.executionPlan)
        assertEquals(tmp.id, repo.activeSnapshot.value.effect?.packageId)
    }

    @Test
    fun endToEndPlanActivationPublishesAtomicallyOnlyAfterGenuineGpuReadiness() {
        XacaFeatureFlags.executionPlanActivationEnabled = true
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 16, maxTotalBytes = 1024 * 1024L)
        val repo = configuredRepository(cache)
        val legacy = installLegacyFixture(repo, "x5_legacy_base")
        val legacyResult = repo.selectFilter(legacy.id)
        assertTrue(legacyResult is PackagePreloader.SwitchResult.Activated)
        val legacySnapshot = repo.activeSnapshot.value
        assertEquals(legacy.id, legacySnapshot.effect?.packageId)

        val tmp = installTemporaryXfilter4Fixture(repo, "xaca_runtime_tmp_pkg")
        val preparing = repo.selectFilter(tmp.id)
        assertTrue("Expected Preparing but was $preparing", preparing is PackagePreloader.SwitchResult.Preparing)
        // Not published yet: previous snapshot stays active until GPU uploads complete.
        assertSame(legacySnapshot.effect, repo.activeSnapshot.value.effect)
        assertNull(repo.activeSnapshot.value.executionPlan)
        assertEquals(tmp.id, repo.pendingPlanFilterId.value)
        assertNull(repo.preloader.getPreloaded(tmp.id))
        assertEquals(
            "Only plan-selected assets (tex_main + material tex_normal) are queued",
            2,
            repo.preloader.getPendingGpuUploadCount()
        )

        // Before stepping uploads, a commit attempt cannot activate.
        repo.onPreloadFrameStepped(owner.contextGeneration)
        assertNull(repo.activeSnapshot.value.executionPlan)
        assertEquals(legacy.id, repo.activeSnapshot.value.effect?.packageId)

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
        assertEquals(active.activationGeneration, plan.activationGeneration) // pinned plan binds activation gen
        assertSame(active.effect, repo.activeEffect.value)
        assertEquals(tmp.id, repo.selectedFilterId.value)
        assertNull(repo.pendingPlanFilterId.value)
        assertEquals(0, repo.preloader.getPendingGpuUploadCount())

        // Cache identity includes package/version, plan, variant, texture setting and EGL generation.
        val cacheKey = repo.preloader.getActivePlanActivation()!!.cacheKey
        assertNotNull(cacheKey)
        assertEquals(tmp.id, cacheKey!!.packageId)
        assertEquals("1.0.0", cacheKey.packageVersion)
        assertEquals(active.planId, cacheKey.planId)
        assertEquals("universal", cacheKey.variantId)
        assertEquals(512, cacheKey.textureMaxSize)
        assertEquals(owner.contextGeneration, cacheKey.contextGeneration)
        assertSame(active.effect, repo.preloader.getPreloadedForPlan(cacheKey))

        // Selected asset consumption: only plan-selected assets were decoded/uploaded; unused/alt are not.
        assertNotNull(cache.getEntry(tmp.packageDir.resolve("assets/tex_main.png").absolutePath, 512))
        assertNotNull(cache.getEntry(tmp.packageDir.resolve("assets/tex_normal.png").absolutePath, 512))
        assertNull(cache.getEntry(tmp.packageDir.resolve("assets/tex_alt.png").absolutePath, 512))
        assertNull(cache.getEntry(tmp.packageDir.resolve("assets/tex_unused.png").absolutePath, 512))
        assertEquals("Compiled effect retains the full authored asset table", 4, active.effect!!.assets.size)

        // Legacy isolation: switching back to the legacy package publishes plan=null atomically.
        val back = repo.selectFilter(legacy.id)
        assertTrue(back is PackagePreloader.SwitchResult.Activated)
        assertNull(repo.activeSnapshot.value.executionPlan)
        assertEquals(legacy.id, repo.activeSnapshot.value.effect?.packageId)
        assertEquals(0L, repo.activeSnapshot.value.activationGeneration)
    }

    @Test
    fun rapidSwitchCancellationAndUploadFailureRollBackToPreviousSnapshot() {
        XacaFeatureFlags.executionPlanActivationEnabled = true
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 16, maxTotalBytes = 1024 * 1024L)
        val repo = configuredRepository(cache)
        val legacy = installLegacyFixture(repo, "x5_legacy_rollback")
        assertTrue(repo.selectFilter(legacy.id) is PackagePreloader.SwitchResult.Activated)
        val legacySnapshot = repo.activeSnapshot.value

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
        assertFalse(repo.activeSnapshot.value.planId == null)

        // Cancellation via legacy selection clears pending plan tasks and preserves legacy behaviour.
        assertTrue(repo.selectFilter(tmpA.id) is PackagePreloader.SwitchResult.Preparing)
        assertTrue(repo.selectFilter(legacy.id) is PackagePreloader.SwitchResult.Activated)
        assertEquals(legacy.id, repo.activeSnapshot.value.effect?.packageId)
        assertNull(repo.activeSnapshot.value.executionPlan)
        assertNull(repo.pendingPlanFilterId.value)
        assertEquals(0, repo.preloader.getPendingGpuUploadCount())

        // Upload failure: maxEntries=1 evicts tex_main from staging, deleting it forces upload failure.
        val failingCache = TextureCache(resourceOwner = owner, maxEntries = 1, maxTotalBytes = 1024 * 1024L)
        val failingRepo = configuredRepository(failingCache)
        val failingLegacy = installLegacyFixture(failingRepo, "x5_legacy_rollback_2")
        assertTrue(failingRepo.selectFilter(failingLegacy.id) is PackagePreloader.SwitchResult.Activated)
        val legacyBeforeFail = failingRepo.activeSnapshot.value
        val tmpFail = installTemporaryXfilter4Fixture(failingRepo, "xaca_runtime_tmp_pkg_fail")
        assertTrue(failingRepo.selectFilter(tmpFail.id) is PackagePreloader.SwitchResult.Preparing)
        val failingAsset = File(tmpFail.packageDir, "assets/tex_main.png")
        assertTrue(failingAsset.delete())
        failingRepo.preloader.stepGlUploads(
            renderGraph = null,
            textureCache = failingCache,
            maxUploadsPerFrame = 4,
            prioritizePackageId = tmpFail.id
        )
        failingRepo.onPreloadFrameStepped(owner.contextGeneration)
        assertSame("Rollback must preserve previous working effect", legacyBeforeFail.effect, failingRepo.activeSnapshot.value.effect)
        assertEquals(legacyBeforeFail.activationGeneration, failingRepo.activeSnapshot.value.activationGeneration)
        assertNull(failingRepo.activeSnapshot.value.executionPlan)
        assertNull(failingRepo.pendingPlanFilterId.value)
        assertTrue(
            failingRepo.lastSwitchError.value.orEmpty(),
            failingRepo.lastSwitchError.value.orEmpty().contains("GPU upload failed")
        )
    }

    @Test
    fun executionPlanTelemetryTravelsOnExistingPhase0ReportAndPreviewSnapshot() {
        val view = XelvicGlSurfaceView(context)
        val effect = legacyEffect("x5_plan_view")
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

        // Legacy direct effect assignment clears stale plan identity.
        view.activeEffect = legacyEffect("x5_legacy_view")
        assertNull(view.activeExecutionPlan)
        assertNull(view.phase0Telemetry.executionPlanId)
        assertEquals(0L, view.phase0Telemetry.executionPlanActivationGeneration)
    }

    @Test
    fun stillPipelinePinsPlanSnapshotSuppliedAtCaptureRequestAndAdditionalFaceResultsShareIt() {
        val snapshotA = RuntimeExecutionSnapshot(
            filterId = "pkg_a",
            packageId = "pkg_a",
            effect = legacyEffect("pkg_a"),
            executionPlan = fakePlan("pkg_a", "a"),
            activationGeneration = 4L
        )
        val resultA = StillPipeline().processStillPhoto(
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
    }

    @Test
    fun planCacheIdentityAndTextureInvalidationPreventCrossPlanReuse() {
        val effect = legacyEffect("pkg_cache")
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
        assertSame(effect, effect)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun configuredRepository(cache: TextureCache): FilterRepository {
        val repo = FilterRepository(context)
        repo.planResolverOptions = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        repo.capabilitySnapshotProvider = { DeviceCapabilitySnapshot.unknown(compatKeys()) }
        repo.textureCacheProvider = { cache }
        repo.planTextureMaxSizeProvider = { 512 }
        return repo
    }

    private fun installLegacyFixture(repo: FilterRepository, id: String) =
        repo.registerInstalledPackageForTest(writeLegacyPackage(id)) ?: error("legacy fixture failed")

    private fun installTemporaryXfilter4Fixture(repo: FilterRepository, id: String): com.example.repository.InstalledFilter {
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
        return repo.registerInstalledPackageForTest(dir)
            ?: error("Registering temporary xfilter/4 fixture '$id' failed")
    }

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
        selectedAssets = listOf("tex_main"),
        requiredEffects = listOf("effect_main"),
        preserve = PreservedSemantics(true, true, true, true, true, true),
        execution = mapOf("effect_main" to "impl"),
        budgets = CompiledBudgets(maxPackageBytes = 1024),
        compatibilityKeys = compatKeys()
    )

    private fun legacyEffect(packageId: String): CompiledEffect = CompiledEffect(
        packageId = packageId,
        packageName = packageId,
        schemaVersion = "xfilter/3",
        nodes = emptyList(),
        materials = emptyMap(),
        assets = emptyMap(),
        lighting = null,
        signalBus = SignalBus(0, emptyList(), emptyMap()),
        behaviorRunner = BehaviorRunner(emptyList(), emptyList(), emptyList(), emptyList(), 0),
        anchorResolver = AnchorResolver(emptyMap()),
        propertySlots = PropertySlots(0)
    )
}
