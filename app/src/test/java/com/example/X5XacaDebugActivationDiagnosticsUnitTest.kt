package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.XacaFeatureFlags
import com.example.engine.pkg.PackagePreloader
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.TextureCache
import com.example.engine.render.XelvicGlSurfaceView
import com.example.repository.FilterRepository
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File

/**
 * Temporary X5 debug activation verification:
 * - debug builds default the XACA plan flag ON and allow toggling; release build-type defaults OFF
 *   (the flag setter clamps true -> false outside debug);
 * - the repo -> preloader -> GL view activation path is reachable without changing any package;
 * - structured XacaActivation diagnostics record enabled/schema/path/planId/variantId/fallback;
 * - legacy xfilter/3 packages keep the legacy path and fallbacks are explicit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5XacaDebugActivationDiagnosticsUnitTest {

    private lateinit var context: Context
    private var originalFlag: Boolean = false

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
        originalFlag = XacaFeatureFlags.executionPlanActivationEnabled
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        XacaFeatureFlags.executionPlanActivationEnabled = originalFlag
    }

    @Test
    fun debugBuildEnablementIsDebugOnlyAndTogglable() {
        assertTrue("Unit tests run against the debug variant BuildConfig", BuildConfig.DEBUG)
        assertEquals(BuildConfig.DEBUG, XacaFeatureFlags.debugBuildDefaultEnabled)

        // Debug allows explicit on/off; the production release gate clamps to false in release builds.
        XacaFeatureFlags.executionPlanActivationEnabled = true
        assertTrue("Debug build must allow enabling XACA plan activation", XacaFeatureFlags.executionPlanActivationEnabled)
        XacaFeatureFlags.executionPlanActivationEnabled = false
        assertFalse(XacaFeatureFlags.executionPlanActivationEnabled)
    }

    @Test
    fun debugActivationPathIsReachableAndDiagnosticsRecordPathPlanAndFallbacks() {
        XacaFeatureFlags.executionPlanActivationEnabled = true
        ShadowLog.clear()

        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 16, maxTotalBytes = 1024 * 1024L)
        val repo = configuredRepository(cache)
        val legacy = installLegacyFixture(repo, "x5_debug_legacy")

        // 1. Legacy xfilter/3 package stays on the legacy path and logs the explicit fallback.
        val legacyResult = repo.selectFilter(legacy.id)
        assertTrue(legacyResult is PackagePreloader.SwitchResult.Activated)
        assertNull(repo.activeSnapshot.value.executionPlan)
        val legacySnapshot = repo.activeSnapshot.value
        val legacyLog = diagnosticLogs().lastOrNull {
            it.contains("site=FilterRepository.selectFilter") &&
                it.contains("packageId=${legacy.id}")
        }
        assertNotNull("Legacy selection must emit a diagnostic line: ${diagnosticLogs()}", legacyLog)
        assertTrue(legacyLog!!.contains("xacaEnabled=true"))
        assertTrue(legacyLog.contains("packageSchema=xfilter/3"))
        assertTrue(legacyLog.contains("runtimePath=legacy"))
        assertTrue(legacyLog.contains("fallbackReason=no_xfilter4_visual_contract"))

        val view = XelvicGlSurfaceView(context)
        view.applyRuntimeSnapshot(legacySnapshot)
        assertFalse("Legacy package must not enable pinned plan mode", view.governor.isXacaPinnedPlanMode)
        val legacyViewLog = diagnosticLogs().lastOrNull {
            it.contains("site=XelvicGlSurfaceView.applyRuntimeSnapshot") &&
                it.contains("packageId=${legacy.id}")
        }
        assertNotNull(legacyViewLog)
        assertTrue(legacyViewLog!!.contains("runtimePath=legacy_preview"))
        assertTrue(legacyViewLog.contains("packageSchema=xfilter/3"))

        // 2. xfilter/4 test fixture reaches the plan-preparation path without package migration.
        // Installed after the legacy selection so the legacy path's carousel-neighbor preload does
        // not queue unpaused legacy upload tasks for this fixture ahead of the plan tasks.
        val tmp = installTemporaryXfilter4Fixture(repo, "xaco_debug_plan")
        val preparing = repo.selectFilter(tmp.id)
        assertTrue("Expected XACA plan preparation: $preparing", preparing is PackagePreloader.SwitchResult.Preparing)
        val prepareLog = diagnosticLogs().lastOrNull {
            it.contains("site=FilterRepository.selectFilter") &&
                it.contains("packageId=${tmp.id}") &&
                it.contains("runtimePath=xaca_plan_preparing")
        }
        assertNotNull("Plan preparation must emit a diagnostic line", prepareLog)
        assertTrue(prepareLog!!.contains("xacaEnabled=true"))
        assertTrue(prepareLog.contains("packageSchema=xfilter/4"))
        assertTrue(prepareLog.contains("variantId=universal"))
        assertFalse(prepareLog.contains("planId=-"))

        // 3. Real GPU upload readiness commits the plan and logs the active path/identity.
        val stepped = repo.preloader.stepGlUploads(
            renderGraph = null,
            textureCache = cache,
            maxUploadsPerFrame = 4,
            prioritizePackageId = tmp.id
        )
        repo.onPreloadFrameStepped(owner.contextGeneration)
        val active = repo.activeSnapshot.value
        val plan = active.executionPlan
        assertNotNull(
            "Activation must reach the ExecutionPlan-backed runtime path " +
                "(stepped=$stepped paused=${repo.preloader.isPaused}, " +
                "lastSwitchError=${repo.lastSwitchError.value}, pending=${repo.pendingPlanFilterId.value}, " +
                "uploads=${repo.preloader.getPendingGpuUploadCount()}, logs=${diagnosticLogs()})",
            plan
        )
        assertEquals("universal", active.variantId)
        val activeLog = diagnosticLogs().lastOrNull {
            it.contains("site=FilterRepository.onPreloadFrameStepped") &&
                it.contains("runtimePath=xaca_plan_active")
        }
        assertNotNull(activeLog)
        assertTrue(activeLog!!.contains("packageId=${tmp.id}"))
        assertTrue(activeLog.contains("packageSchema=xfilter/4"))
        assertTrue(activeLog.contains("planId=${plan!!.planId}"))
        assertTrue(activeLog.contains("variantId=universal"))

        // 4. View applies the active snapshot into pinned plan mode and logs the preview path.
        view.applyRuntimeSnapshot(active)
        assertTrue("Alive plan snapshot must enter pinned XACA mode", view.governor.isXacaPinnedPlanMode)
        assertEquals(plan.planId, view.activeExecutionPlan?.planId)
        val previewLog = diagnosticLogs().lastOrNull {
            it.contains("site=XelvicGlSurfaceView.applyRuntimeSnapshot") &&
                it.contains("planId=${plan.planId}")
        }
        assertNotNull(previewLog)
        assertTrue(previewLog!!.contains("xacaEnabled=true"))
        assertTrue(previewLog.contains("packageSchema=xfilter/4"))
        assertTrue(previewLog.contains("runtimePath=xaca_plan_preview"))
        assertTrue(previewLog.contains("variantId=universal"))
        assertTrue(previewLog.contains("fallbackReason=-"))

        // 5. Missing GPU readiness is an explicit fallback with plan identity + reason.
        val noCacheRepo = configuredRepository(cache = null)
        val noCacheTmp = installTemporaryXfilter4Fixture(noCacheRepo, "xaco_debug_no_cache")
        val rolledBack = noCacheRepo.selectFilter(noCacheTmp.id)
        assertTrue(rolledBack is PackagePreloader.SwitchResult.RolledBack)
        val fallbackLog = diagnosticLogs().lastOrNull {
            it.contains("packageId=${noCacheTmp.id}") &&
                it.contains("runtimePath=xaca_plan_gpu_not_ready")
        }
        assertNotNull(fallbackLog)
        assertTrue(fallbackLog!!.contains("fallbackReason=GPU resources not ready"))
        assertTrue(fallbackLog.contains("fallbackReason=GPU resources not ready: TextureCache unavailable for '${noCacheTmp.id}'"))
        assertTrue(fallbackLog.contains("planId=-") || fallbackLog.contains("planId="))
        assertFalse(fallbackLog.contains("planId=-"))
        assertTrue(fallbackLog.contains("variantId=universal"))

        // 6. Flag disabled keeps xfilter/4 on legacy with explicit flag_disabled reason.
        XacaFeatureFlags.executionPlanActivationEnabled = false
        val disabledTmp = installTemporaryXfilter4Fixture(repo, "xaco_debug_flag_off")
        val offResult = repo.selectFilter(disabledTmp.id)
        assertTrue(offResult is PackagePreloader.SwitchResult.Activated)
        assertNull(repo.activeSnapshot.value.executionPlan)
        val offLog = diagnosticLogs().lastOrNull {
            it.contains("packageId=${disabledTmp.id}") &&
                it.contains("runtimePath=legacy")
        }
        assertNotNull(offLog)
        assertTrue(offLog!!.contains("xacaEnabled=false"))
        assertTrue(offLog.contains("packageSchema=xfilter/4"))
        assertTrue(offLog.contains("fallbackReason=flag_disabled"))
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun diagnosticLogs(): List<String> = ShadowLog.getLogs()
        .filter { it.tag == "XacaActivation" }
        .map { it.msg }

    private fun configuredRepository(cache: TextureCache?): FilterRepository {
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
}
