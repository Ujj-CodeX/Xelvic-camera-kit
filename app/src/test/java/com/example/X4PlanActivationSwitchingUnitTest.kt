package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.ExecutionPlanResolver
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.PlanResolution
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackagePreloader
import com.example.engine.pkg.PlanActivationResult
import com.example.engine.pkg.PlanActivationState
import com.example.engine.pkg.PlanPreparationResult
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.TextureCache
import com.example.engine.scene.AnchorResolver
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.PropertySlots
import com.example.engine.scene.SignalBus
import org.json.JSONArray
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
 * XACA X4.3 — GPU-readiness gated, generation-safe plan activation and atomic switching rollback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X4PlanActivationSwitchingUnitTest {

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
    fun preparationUsesSelectivePlanAssetsAndActivatesOnlyAfterGpuReady() {
        val (dir, plan) = buildXfilter4Package("x4_3_pkg_a")
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 8, maxTotalBytes = 512 * 1024L)
        val preloader = PackagePreloader()
        val previous = legacyEffect("pkg_previous")

        val prep = preloader.preparePlanActivation("x4_3_pkg_a", dir, plan, cache, 512)
        assertTrue("Expected Prepared but was $prep", prep is PlanPreparationResult.Prepared)
        val prepared = prep as PlanPreparationResult.Prepared
        val gen = prepared.ticket.activationGeneration
        assertEquals(1L, gen)
        assertEquals(PlanActivationState.AWAITING_GPU_UPLOAD, prepared.ticket.state)
        assertEquals(listOf("tex_main", "tex_normal"), prepared.ticket.requiredAssetIds)
        assertEquals(2, prepared.ticket.remainingGpuUploads)
        assertEquals(2, preloader.getPendingGpuUploadCount())
        assertNull("Plan must not be cached before a successful activation", preloader.getPreloaded("x4_3_pkg_a"))
        assertEquals(0L, plan.activationGeneration)
        assertEquals(gen, prepared.ticket.plan.activationGeneration)
        assertEquals(plan.planId, prepared.ticket.plan.planId)

        val pending = preloader.activatePreparedPlan(gen, previous, cache)
        assertTrue("Activation must wait for GPU readiness: $pending", pending is PlanActivationResult.Pending)

        assertEquals(
            1,
            preloader.stepGlUploads(
                renderGraph = null,
                textureCache = cache,
                maxUploadsPerFrame = 1,
                prioritizePackageId = "x4_3_pkg_a"
            )
        )
        val mid = preloader.getActivationTicket(gen)!!
        assertEquals(1, mid.remainingGpuUploads)
        assertEquals(PlanActivationState.AWAITING_GPU_UPLOAD, mid.state)
        assertTrue(preloader.activatePreparedPlan(gen, previous, cache) is PlanActivationResult.Pending)

        assertEquals(
            1,
            preloader.stepGlUploads(
                renderGraph = null,
                textureCache = cache,
                maxUploadsPerFrame = 1,
                prioritizePackageId = "x4_3_pkg_a"
            )
        )
        val ready = preloader.getActivationTicket(gen)!!
        assertEquals(PlanActivationState.READY_FOR_ACTIVATION, ready.state)
        assertEquals(owner.contextGeneration, ready.readyContextGeneration)
        assertEquals(0, ready.remainingGpuUploads)
        assertTrue(preloader.shadersWarmed)

        val result = preloader.activatePreparedPlan(gen, previous, cache)
        assertTrue("Expected Activated but was $result", result is PlanActivationResult.Activated)
        val activated = result as PlanActivationResult.Activated
        assertEquals("x4_3_pkg_a", activated.activeEffect.packageId)
        assertEquals(plan.planId, activated.plan.planId)
        assertEquals(gen, activated.plan.activationGeneration)
        assertEquals(gen, activated.activationGeneration)
        assertFalse(activated.cameraRestarted)
        assertFalse(activated.trackerRestarted)
        assertEquals("Authored asset table is preserved", 4, activated.activeEffect.assets.size)
        assertSame(activated.activeEffect, preloader.getPreloaded("x4_3_pkg_a"))
        val active = preloader.getActivePlanActivation()
        assertNotNull(active)
        assertEquals(gen, active!!.activationGeneration)
        assertEquals(plan.planId, active.plan.planId)
        assertEquals(activated.activeEffect.requiredLandmarkCount, activated.trackerFlags.requiredLandmarkCount)
        assertEquals(activated.activeEffect.requiresPose, activated.trackerFlags.requiresPose)
        preloader.shutdown()
    }

    @Test
    fun rapidSwitchingSupersedesStaleGenerationsEvenWhenAlreadyReady() {
        val (dirA, planA) = buildXfilter4Package("x4_3_pkg_a")
        val (dirB, planB) = buildXfilter4Package("x4_3_pkg_b")
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 8, maxTotalBytes = 512 * 1024L)
        val preloader = PackagePreloader()
        val previous = legacyEffect("pkg_previous")

        val prepA = preloader.preparePlanActivation("x4_3_pkg_a", dirA, planA, cache, 512) as PlanPreparationResult.Prepared
        val genA = prepA.ticket.activationGeneration
        drainUploads(preloader, cache, "x4_3_pkg_a")
        assertEquals(PlanActivationState.READY_FOR_ACTIVATION, preloader.getActivationTicket(genA)!!.state)

        val prepB = preloader.preparePlanActivation("x4_3_pkg_b", dirB, planB, cache, 512) as PlanPreparationResult.Prepared
        val genB = prepB.ticket.activationGeneration
        assertEquals(PlanActivationState.SUPERSEDED, preloader.getActivationTicket(genA)!!.state)
        assertEquals("Only the new generation's tasks remain", 2, preloader.getPendingGpuUploadCount())
        assertNull(preloader.getActivePlanActivation())

        val staleReady = preloader.activatePreparedPlan(genA, previous, cache)
        assertTrue("Ready-but-superseded generation must not activate", staleReady is PlanActivationResult.RolledBack)
        val rolled = staleReady as PlanActivationResult.RolledBack
        assertSame(previous, rolled.preservedEffect)
        assertTrue(rolled.failureReason.contains("Superseded") || rolled.failureReason.contains("stale"))
        assertNull(preloader.getActivePlanActivation())

        // Rapid A -> C while B is still awaiting uploads: B is superseded and its tasks are discarded.
        val prepC = preloader.preparePlanActivation("x4_3_pkg_a", dirA, planA, cache, 512) as PlanPreparationResult.Prepared
        val genC = prepC.ticket.activationGeneration
        assertEquals(PlanActivationState.SUPERSEDED, preloader.getActivationTicket(genB)!!.state)
        assertEquals(2, preloader.getPendingGpuUploadCount())

        drainUploads(preloader, cache, "x4_3_pkg_a")
        val activatedC = preloader.activatePreparedPlan(genC, previous, cache)
        assertTrue("Expected Activated but was $activatedC", activatedC is PlanActivationResult.Activated)
        val actC = activatedC as PlanActivationResult.Activated
        assertEquals("x4_3_pkg_a", actC.activeEffect.packageId)
        assertEquals(genC, actC.plan.activationGeneration)
        assertEquals(planA.planId, actC.plan.planId)

        val staleB = preloader.activatePreparedPlan(genB, actC.activeEffect, cache)
        assertTrue(staleB is PlanActivationResult.RolledBack)
        assertSame(actC.activeEffect, (staleB as PlanActivationResult.RolledBack).preservedEffect)
        preloader.shutdown()
    }

    @Test
    fun preparationFailurePreservesPreviousWorkingPlan() {
        val (dirA, planA) = buildXfilter4Package("x4_3_pkg_a")
        val (dirB, _) = buildXfilter4Package("x4_3_pkg_b")
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 8, maxTotalBytes = 512 * 1024L)
        val preloader = PackagePreloader()
        val previous = legacyEffect("pkg_previous")

        val activeA = prepareAndActivate(preloader, "x4_3_pkg_a", dirA, planA, cache, previous)
        val activeEffectA = activeA.activeEffect

        // Mismatched plan for package B fails at preparation and leaves A active.
        val prepFail = preloader.preparePlanActivation("x4_3_pkg_b", dirB, planA, cache, 512)
        assertTrue(prepFail is PlanPreparationResult.Failed)
        val failed = prepFail as PlanPreparationResult.Failed
        assertTrue(failed.reason.contains("does not match compiled package"))
        assertEquals(0, preloader.getPendingGpuUploadCount())
        assertNull(preloader.getPreloaded("x4_3_pkg_b"))
        assertSame(activeEffectA, preloader.getActivePlanActivation()!!.effect)

        val rolled = preloader.activatePreparedPlan(failed.activationGeneration, activeEffectA, cache)
        assertTrue(rolled is PlanActivationResult.RolledBack)
        val rb = rolled as PlanActivationResult.RolledBack
        assertSame(activeEffectA, rb.preservedEffect)
        assertEquals("x4_3_pkg_b", rb.failedPackageId)
        assertEquals(failed.activationGeneration, rb.activationGeneration)
        assertTrue(rb.failureReason.contains("does not match compiled package"))
        assertSame(activeEffectA, preloader.getActivePlanActivation()!!.effect)
        preloader.shutdown()
    }

    @Test
    fun uploadFailureRollsBackAndPreservesPreviousWorkingFilter() {
        val (dirA, planA) = buildXfilter4Package("x4_3_pkg_a")
        val (dirB, planB) = buildXfilter4Package("x4_3_pkg_b")
        val owner = GlResourceOwner().apply { bindGlThread() }
        // maxEntries = 1 evicts tex_main from staging when tex_normal is staged; deleting the file
        // then makes its upload fail deterministically.
        val cache = TextureCache(resourceOwner = owner, maxEntries = 1, maxTotalBytes = 512 * 1024L)
        val preloader = PackagePreloader()
        val previous = legacyEffect("pkg_previous")

        val activeA = prepareAndActivate(preloader, "x4_3_pkg_a", dirA, planA, cache, previous)
        val activeEffectA = activeA.activeEffect

        val prepB = preloader.preparePlanActivation("x4_3_pkg_b", dirB, planB, cache, 512)
        assertTrue("Expected Prepared but was $prepB", prepB is PlanPreparationResult.Prepared)
        val genB = (prepB as PlanPreparationResult.Prepared).ticket.activationGeneration
        assertTrue(File(dirB, "assets/tex_main.png").delete())

        preloader.stepGlUploads(
            renderGraph = null,
            textureCache = cache,
            maxUploadsPerFrame = 4,
            prioritizePackageId = "x4_3_pkg_b"
        )
        val ticketB = preloader.getActivationTicket(genB)!!
        assertEquals(PlanActivationState.FAILED, ticketB.state)
        assertTrue(
            "Unexpected failure: ${ticketB.failureReason}",
            ticketB.failureReason.orEmpty().contains("GPU upload failed for asset 'tex_main'")
        )
        assertEquals(0, preloader.getPendingGpuUploadCount())
        assertSame(activeEffectA, preloader.getActivePlanActivation()!!.effect)
        assertSame(activeEffectA, preloader.getPreloaded("x4_3_pkg_a"))

        val rolled = preloader.activatePreparedPlan(genB, activeEffectA, cache)
        assertTrue(rolled is PlanActivationResult.RolledBack)
        val rb = rolled as PlanActivationResult.RolledBack
        assertSame(activeEffectA, rb.preservedEffect)
        assertTrue(rb.failureReason.contains("GPU upload failed"))
        assertSame(activeEffectA, preloader.getActivePlanActivation()!!.effect)
        preloader.shutdown()
    }

    @Test
    fun contextGenerationChangeInvalidatesReadinessAndRollsBack() {
        val (dirA, planA) = buildXfilter4Package("x4_3_pkg_a")
        val (dirB, planB) = buildXfilter4Package("x4_3_pkg_b")
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 8, maxTotalBytes = 512 * 1024L)
        val preloader = PackagePreloader()
        val previous = legacyEffect("pkg_previous")

        val prepA = preloader.preparePlanActivation("x4_3_pkg_a", dirA, planA, cache, 512) as PlanPreparationResult.Prepared
        val genA = prepA.ticket.activationGeneration
        drainUploads(preloader, cache, "x4_3_pkg_a")
        assertEquals(PlanActivationState.READY_FOR_ACTIVATION, preloader.getActivationTicket(genA)!!.state)

        // EGL context loss after readiness: the ready generation belongs to the old context.
        owner.onContextLost()
        val rolled = preloader.activatePreparedPlan(genA, previous, cache)
        assertTrue(rolled is PlanActivationResult.RolledBack)
        val rb = rolled as PlanActivationResult.RolledBack
        assertSame(previous, rb.preservedEffect)
        assertTrue(rb.failureReason.contains("context generation"))
        assertEquals(PlanActivationState.FAILED, preloader.getActivationTicket(genA)!!.state)
        assertNull(preloader.getActivePlanActivation())

        // Context loss during the upload phase fails preparation before it can ever activate.
        val prepB = preloader.preparePlanActivation("x4_3_pkg_b", dirB, planB, cache, 512) as PlanPreparationResult.Prepared
        val genB = prepB.ticket.activationGeneration
        owner.onContextLost()
        preloader.stepGlUploads(
            renderGraph = null,
            textureCache = cache,
            maxUploadsPerFrame = 4,
            prioritizePackageId = "x4_3_pkg_b"
        )
        val ticketB = preloader.getActivationTicket(genB)!!
        assertEquals(PlanActivationState.FAILED, ticketB.state)
        assertTrue(
            "Unexpected failure: ${ticketB.failureReason}",
            ticketB.failureReason.orEmpty().contains("EGL context generation changed")
        )
        assertTrue(preloader.activatePreparedPlan(genB, previous, cache) is PlanActivationResult.RolledBack)
        preloader.shutdown()
    }

    @Test
    fun pauseDuringPlanActivationRollsBackWithoutTouchingPrevious() {
        val (dirA, planA) = buildXfilter4Package("x4_3_pkg_a")
        val (dirB, planB) = buildXfilter4Package("x4_3_pkg_b")
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 8, maxTotalBytes = 512 * 1024L)
        val preloader = PackagePreloader()
        val previous = legacyEffect("pkg_previous")

        val activeA = prepareAndActivate(preloader, "x4_3_pkg_a", dirA, planA, cache, previous)
        val activeEffectA = activeA.activeEffect

        val prepB = preloader.preparePlanActivation("x4_3_pkg_b", dirB, planB, cache, 512) as PlanPreparationResult.Prepared
        val genB = prepB.ticket.activationGeneration
        preloader.onPause(cache)
        val ticketB = preloader.getActivationTicket(genB)!!
        assertEquals(PlanActivationState.FAILED, ticketB.state)
        assertTrue(ticketB.failureReason.orEmpty().contains("paused"))
        assertEquals(0, preloader.getPendingGpuUploadCount())

        val rolled = preloader.activatePreparedPlan(genB, activeEffectA, cache)
        assertTrue(rolled is PlanActivationResult.RolledBack)
        assertSame(activeEffectA, (rolled as PlanActivationResult.RolledBack).preservedEffect)
        assertSame(activeEffectA, preloader.getActivePlanActivation()!!.effect)
        preloader.shutdown()
    }

    @Test
    fun legacyPreloadAndSwitchFilterBehaviourIsIsolatedFromPlanActivation() {
        val dir = writePackageDir("x4_3_legacy", legacyManifest("x4_3_legacy"), mapOf(
            "assets/tex.png" to realPng,
            "assets/unused.png" to realPng
        ))
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 8, maxTotalBytes = 512 * 1024L)
        val preloader = PackagePreloader()
        val legacyManifestWithTwo = legacyManifest("x4_3_legacy").apply {
            put("assets", JSONArray().apply {
                put(JSONObject().apply { put("id", "tex_a"); put("type", "image"); put("path", "assets/tex.png") })
                put(JSONObject().apply { put("id", "tex_b"); put("type", "image"); put("path", "assets/unused.png") })
            })
        }
        File(dir, "manifest.json").writeText(legacyManifestWithTwo.toString())

        val preload = preloader.preloadSync("x4_3_legacy", dir, cache, 512)
        assertTrue(preload is PackagePreloader.PreloadResult.Success)
        assertEquals("Legacy preload still stages every declared asset", 2, preloader.getPendingGpuUploadCount())
        assertEquals(0L, preloader.getLatestActivationGeneration())
        assertNull(preloader.getActivePlanActivation())

        // Legacy switchFilter remains synchronous and does not require GPU uploads to have drained.
        val switchResult = preloader.switchFilter("x4_3_legacy", dir, currentActive = null, textureCache = cache, tierMaxTextureSize = 512)
        assertTrue("Legacy switch must stay Activated: $switchResult", switchResult is PackagePreloader.SwitchResult.Activated)
        assertEquals("x4_3_legacy", (switchResult as PackagePreloader.SwitchResult.Activated).activeEffect.packageId)
        assertFalse(switchResult.cameraRestarted)
        assertFalse(switchResult.trackerRestarted)
        assertNull(preloader.getActivePlanActivation())
        preloader.shutdown()
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun drainUploads(preloader: PackagePreloader, cache: TextureCache, packageId: String) {
        var guard = 0
        while (preloader.getPendingGpuUploadCount() > 0 && guard < 64) {
            preloader.stepGlUploads(
                renderGraph = null,
                textureCache = cache,
                maxUploadsPerFrame = 4,
                prioritizePackageId = packageId
            )
            guard++
        }
        // Ensure shaders are warmed even when there were zero GPU tasks.
        preloader.stepGlUploads(
            renderGraph = null,
            textureCache = cache,
            maxUploadsPerFrame = 4,
            prioritizePackageId = packageId
        )
    }

    private fun prepareAndActivate(
        preloader: PackagePreloader,
        packageId: String,
        dir: File,
        plan: ExecutionPlan,
        cache: TextureCache,
        previous: CompiledEffect?
    ): PlanActivationResult.Activated {
        val prep = preloader.preparePlanActivation(packageId, dir, plan, cache, 512)
        assertTrue("Expected Prepared but was $prep", prep is PlanPreparationResult.Prepared)
        val gen = (prep as PlanPreparationResult.Prepared).ticket.activationGeneration
        drainUploads(preloader, cache, packageId)
        val result = preloader.activatePreparedPlan(gen, previous, cache)
        assertTrue("Expected Activated but was $result", result is PlanActivationResult.Activated)
        return result as PlanActivationResult.Activated
    }

    private fun buildXfilter4Package(id: String): Pair<File, ExecutionPlan> {
        val manifest = xfilter4Manifest(id)
        val dir = writePackageDir(
            id,
            manifest,
            mapOf(
                "assets/tex_main.png" to realPng,
                "assets/tex_normal.png" to realPng,
                "assets/tex_alt.png" to realPng,
                "assets/tex_unused.png" to realPng
            )
        )
        val compiled = Compiler.compile(manifest, dir)
        val snapshot = DeviceCapabilitySnapshot.unknown(compatKeys())
        val resolution = ExecutionPlanResolver.resolve(
            packageId = id,
            packageVersion = "1.0.0",
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = snapshot,
            options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        )
        val plan = (resolution as? PlanResolution.Selected)?.plan
        assertNotNull(resolution.toString(), plan)
        return dir to plan!!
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

    private fun xfilter4Manifest(id: String): JSONObject = JSONObject().apply {
        put("schema", "xfilter/4")
        put("id", id)
        put("name", id)
        put("version", "1.0.0")
        put("assets", JSONArray().apply {
            for (assetId in listOf("tex_main", "tex_normal", "tex_alt", "tex_unused")) {
                put(JSONObject().apply {
                    put("id", assetId)
                    put("type", "image")
                    put("path", "assets/$assetId.png")
                })
            }
        })
        put("materials", JSONObject().put("mat_main", JSONObject().apply {
            put("template", "pbr@1")
            put("params", JSONObject().apply {
                put("map", "tex_main")
                put("normalMap", "tex_normal")
            })
        }))
        put("nodes", JSONArray().put(JSONObject().apply {
            put("id", "sprite_main")
            put("type", "sprite")
            put("asset", "tex_main")
            put("material", "mat_main")
        }))
        put("visualContract", JSONObject().apply {
            put("requiredEffects", JSONArray().put(JSONObject().apply {
                put("id", "effect_main")
                put("nodes", JSONArray().put("sprite_main"))
                put("passes", JSONArray())
                put("materials", JSONArray().put("mat_main"))
                put("assets", JSONArray().put("tex_main"))
                put("parameters", JSONArray())
            }))
            put("preserve", JSONObject().apply {
                put("conditionalVisibility", true)
                put("animations", true)
                put("triggers", true)
                put("faceLifecycle", true)
                put("userParameters", true)
                put("multiFace", true)
            })
        })
        put("capabilityRequirements", JSONArray())
        put("variants", JSONArray().put(JSONObject().apply {
            put("id", "universal")
            put("status", "experimental")
            put("assets", JSONArray().put("tex_main"))
            put("execution", JSONObject().put("effect_main", "impl_universal"))
        }))
        put("budgets", JSONObject().apply {
            put("maxPackageBytes", 1048576)
            put("maxNodes", 8)
        })
    }

    private fun legacyManifest(id: String): JSONObject = JSONObject().apply {
        put("schema", "xfilter/3")
        put("id", id)
        put("name", id)
        put("version", "1.0.0")
        put("assets", JSONArray().put(JSONObject().apply {
            put("id", "tex_main")
            put("type", "image")
            put("path", "assets/tex.png")
        }))
        put("nodes", JSONArray())
        put("budgets", JSONObject().put("maxPackageBytes", 1048576))
    }

    private fun writePackageDir(name: String, manifest: JSONObject, assets: Map<String, ByteArray>): File {
        val dir = File(context.filesDir, "x4_3_test_$name").apply { deleteRecursively(); mkdirs() }
        File(dir, "manifest.json").writeText(manifest.toString())
        for ((path, bytes) in assets) {
            val file = File(dir, path)
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
        return dir
    }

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
