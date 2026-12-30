package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.capability.XacaRuntime
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackagePreloader
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.TextureCache
import com.example.engine.render.XelvicGlSurfaceView
import com.example.repository.FilterRepository
import org.json.JSONObject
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
 * Standalone XACA activation diagnostics verification (A01):
 * - XACA is exclusively enabled in both debug and release (`XacaRuntime.EXCLUSIVE_XACA_ENABLED == true`);
 *   `FilterRepository` defaults to `PlanExecutionMode.PRODUCTION` so experimental variants stay test-only;
 * - Legacy `xfilter/3` packages are rejected from the usable catalog and rejected fail-closed by
 *   both `FilterRepository.selectFilter` and `XelvicGlSurfaceView.applyRuntimeSnapshot`;
 * - Structured `XacaActivation` diagnostics record schema/path/planId/variantId/fallbackReason
 *   across preparing, active, preview, and GPU-not-ready rollback transitions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5XacaDebugActivationDiagnosticsUnitTest {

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
        ShadowLog.clear()
    }

    @Test
    fun exclusiveXacaIsAlwaysEnabledAndProductionModeIsDefaultInDebugAndRelease() {
        assertTrue(XacaRuntime.EXCLUSIVE_XACA_ENABLED)
        val repo = FilterRepository(context)
        assertEquals(PlanExecutionMode.PRODUCTION, repo.planResolverOptions.mode)
        assertEquals(RuntimeExecutionSnapshot.EMPTY, repo.activeSnapshot.value)
        repo.preloader.shutdown()
    }

    @Test
    fun standaloneActivationPathAndDiagnosticsRecordPlanTransitionsAndFailClosedRejections() {
        ShadowLog.clear()

        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 16, maxTotalBytes = 1024 * 1024L)
        val repo = configuredRepository(cache)

        // 1. Legacy xfilter/3 package is excluded from catalog and rejected fail-closed on selectFilter.
        val legacyDir = writeLegacyPackage("x5_debug_legacy")
        assertNull(repo.registerInstalledPackageForTest(legacyDir))
        val legacyResult = repo.selectFilter("x5_debug_legacy")
        assertTrue(legacyResult is PackagePreloader.SwitchResult.RolledBack)
        assertNull(repo.activeSnapshot.value.executionPlan)
        val legacyLog = diagnosticLogs().lastOrNull {
            it.contains("site=FilterRepository.selectFilter") &&
                it.contains("packageId=x5_debug_legacy")
        }
        assertNotNull("Legacy rejection must emit a diagnostic line: ${diagnosticLogs()}", legacyLog)
        assertTrue(legacyLog!!.contains("xacaEnabled=true"))
        assertTrue(legacyLog.contains("packageSchema=xfilter/3"))
        assertTrue(legacyLog.contains("runtimePath=xaca_rejected_non_catalog_package"))

        // View also rejects planless snapshots fail-closed.
        val legacyCompiled = Compiler.compile(JSONObject(File(legacyDir, "manifest.json").readText()), legacyDir)
        val view = XelvicGlSurfaceView(context)
        view.applyRuntimeSnapshot(
            RuntimeExecutionSnapshot(
                filterId = "x5_debug_legacy",
                packageId = "x5_debug_legacy",
                effect = legacyCompiled,
                executionPlan = null,
                activationGeneration = 0L
            )
        )
        assertNull(view.activeEffect)
        assertNull(view.activeExecutionPlan)
        val rejectedViewLog = diagnosticLogs().lastOrNull {
            it.contains("site=XelvicGlSurfaceView.applyRuntimeSnapshot") &&
                it.contains("packageId=x5_debug_legacy")
        }
        assertNotNull(rejectedViewLog)
        assertTrue(rejectedViewLog!!.contains("runtimePath=xaca_rejected_missing_plan"))

        // 2. Test-only experimental xfilter/4 fixture reaches plan preparation when test sets DEBUG_TESTING.
        val tmp = installTemporaryXfilter4Fixture(repo, "xaca_debug_plan")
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
        repo.preloader.stepGlUploads(
            renderGraph = null,
            textureCache = cache,
            maxUploadsPerFrame = 4,
            prioritizePackageId = tmp.id
        )
        repo.onPreloadFrameStepped(owner.contextGeneration)
        val active = repo.activeSnapshot.value
        val plan = active.executionPlan
        assertNotNull("Activation must publish ExecutionPlan-backed snapshot", plan)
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

        // 4. View applies the active snapshot and logs xaca_plan_preview.
        view.applyRuntimeSnapshot(active)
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

        // 5. Missing GPU readiness rolls back cleanly with plan identity + reason.
        val noCacheRepo = configuredRepository(cache = null)
        val noCacheTmp = installTemporaryXfilter4Fixture(noCacheRepo, "xaca_debug_no_cache")
        val rolledBack = noCacheRepo.selectFilter(noCacheTmp.id)
        assertTrue(rolledBack is PackagePreloader.SwitchResult.RolledBack)
        val fallbackLog = diagnosticLogs().lastOrNull {
            it.contains("packageId=${noCacheTmp.id}") &&
                it.contains("runtimePath=xaca_plan_gpu_not_ready")
        }
        assertNotNull(fallbackLog)
        assertTrue(fallbackLog!!.contains("fallbackReason=GPU resources not ready: TextureCache unavailable for '${noCacheTmp.id}'"))
        assertFalse(fallbackLog.contains("planId=-"))
        assertTrue(fallbackLog.contains("variantId=universal"))

        repo.preloader.shutdown()
        noCacheRepo.preloader.shutdown()
    }

    private fun diagnosticLogs(): List<String> = ShadowLog.getLogs()
        .filter { it.tag == "XacaActivation" }
        .map { it.msg }

    private fun configuredRepository(cache: TextureCache?): FilterRepository {
        val repo = FilterRepository(context)
        repo.planResolverOptions = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        repo.capabilitySnapshotProvider = { DeviceCapabilitySnapshot.unknown(compatKeys()) }
        repo.textureCacheProvider = { cache }
        repo.planTextureMaxSizeOverride = { 512 }
        return repo
    }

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
