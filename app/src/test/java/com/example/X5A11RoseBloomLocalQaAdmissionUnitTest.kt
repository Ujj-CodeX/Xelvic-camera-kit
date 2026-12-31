package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.CapabilityReading
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.pkg.PackagePreloader
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.TextureCache
import com.example.repository.FilterRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * XACA local QA admission: the bundled experimental rose_bloom_xaca package is excluded from the
 * default PRODUCTION catalog, and becomes selectable only after explicit local QA admission through
 * the existing DEBUG_TESTING experimental-variant mechanism. Production mode and legacy exclusion
 * stay unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5A11RoseBloomLocalQaAdmissionUnitTest {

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

    private fun capazSnapshot(): DeviceCapabilitySnapshot =
        DeviceCapabilitySnapshot.unknown(compatKeys()).let { base ->
            base.copy(
                graphics = base.graphics.copy(
                    requiredGlEsVersion = CapabilityReading.measured("3.0", "test")
                )
            )
        }

    @Test
    fun roseBloomRequiresExplicitLocalQaAdmissionAndStaysOnXacaPipeline() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 16, maxTotalBytes = 4 * 1024 * 1024L)
        val repo = FilterRepository(context).apply {
            capabilitySnapshotProvider = { capazSnapshot() }
            textureCacheProvider = { cache }
            planTextureMaxSizeOverride = { 512 }
        }
        repo.initialize()

        // Default production behavior: no experimental package and no legacy package in catalog.
        assertEquals(PlanExecutionMode.PRODUCTION, repo.planResolverOptions.mode)
        assertTrue(
            "Default catalog must stay empty: ${repo.installedFilters.value.map { it.id }}",
            repo.installedFilters.value.isEmpty()
        )

        // Explicit local QA admission exposes rose_bloom_xaca through the existing experimental gate.
        ShadowLog.clear()
        val admitted = repo.admitExperimentalPackageForLocalQa("rose_bloom_xaca")
        assertNotNull(
            "rose_bloom_xaca must be admitted for local QA in debug builds; logs=" +
                ShadowLog.getLogs().filter { it.tag == "XacaActivation" }.joinToString(" | ") { it.msg },
            admitted
        )
        assertEquals(listOf("rose_bloom_xaca"), repo.installedFilters.value.map { it.id })
        assertEquals(
            "Admission must not change the repository's production resolver mode",
            PlanExecutionMode.PRODUCTION,
            repo.planResolverOptions.mode
        )
        assertTrue(
            "Legacy packages must remain excluded after QA admission",
            repo.installedFilters.value.none { it.id == "round_glasses" || it.id == "sunflower_forehead" }
        )

        // Selecting through the normal async carousel path uses the full XACA preparation pipeline.
        val prep = repo.selectFilterAsync("rose_bloom_xaca")
        assertTrue("Expected Preparing, got $prep", prep is PackagePreloader.SwitchResult.Preparing)
        assertTrue(repo.awaitLatestAsyncPreparationForTest())
        assertTrue(
            "Async plan preparation must stage the bound rose_bloom_xaca plan for GPU upload",
            repo.preloader.hasPendingActivationUploads()
        )
        val pendingGen = (prep as PackagePreloader.SwitchResult.Preparing).activationGeneration
        assertTrue(repo.preloader.isGenerationLatest(pendingGen))
        // The active snapshot stays Normal until real GPU upload readiness commits the plan; the
        // model asset requires a live GL context, so commit is exercised by device validation and
        // existing preloader activation tests.
        assertTrue(repo.activeSnapshot.value.isNormal)
        assertEquals(null, repo.activeSnapshot.value.executionPlan)

        // Explicit Normal deselection cancels the pending activation and returns to plan-free Normal.
        repo.deselectFilter()
        assertTrue(repo.activeSnapshot.value.isNormal)
        assertEquals(null, repo.activeSnapshot.value.executionPlan)
        assertTrue(!repo.preloader.hasPendingActivationUploads())
        repo.preloader.shutdown()
    }
}
