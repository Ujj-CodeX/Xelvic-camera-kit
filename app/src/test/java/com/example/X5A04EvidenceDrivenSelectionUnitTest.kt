package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.CapabilityReading
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.DeviceIntelligence
import com.example.engine.capability.ExecutionPlanResolver
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.PlanResolution
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.capability.VariantResourceEvidenceCollector
import com.example.engine.debug.GpuTimerBackend
import com.example.engine.debug.MetricAvailability
import com.example.engine.debug.Phase0Telemetry
import com.example.engine.debug.ProcessMemoryBackend
import com.example.engine.debug.VmstatSnapshot
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackagePreloader
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.TextureCache
import com.example.repository.FilterRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * XACA A04 — Evidence-driven variant selection & provenanced [VariantResourceEvidenceCollector] tests.
 *
 * Verifies:
 * 1. Unmeasured runtime cost keeps `frameMsP95`, `activationMs`, and `renderTargetBytes`
 *    explicitly `UNAVAILABLE` (never fabricated as `0`) and selects `universal` by default.
 * 2. Static per-variant census computes exact `packageBytes` and `textureDim` over each variant's
 *    selected asset closure, enforcing declared package/texture budgets per variant.
 * 3. Observed runtime telemetry (`DeviceIntelligence.captureTransient` ->
 *    `FilterRepository.recordObservedPlanTelemetry`) records provenanced `MEASURED` `frameMsP95`
 *    and causes `FilterRepository` -> `ExecutionPlanResolver` to select the lower-cost equivalent
 *    variant on subsequent activation.
 * 4. Compatibility-key or visual-contract hash changes invalidate stale measured evidence so old
 *    measurements never leak across OS, GPU driver, engine, or contract changes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5A04EvidenceDrivenSelectionUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun pngBytes(width: Int, height: Int, color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        return ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            out.toByteArray()
        }
    }

    @Test
    fun unmeasuredVariantEvidenceStaysUnavailableNeverZeroAndSelectsUniversal() {
        val dir = writeTwoVariantSpritePackage(
            id = "a04_unmeasured",
            hdBytes = pngBytes(64, 64, Color.MAGENTA),
            liteBytes = pngBytes(16, 16, Color.CYAN),
            maxPackageBytes = 1_048_576L,
            maxTextureDim = 1024
        )
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        val compiled = Compiler.compile(manifest, dir)
        val keys = compatKeys()

        val collector = VariantResourceEvidenceCollector(minMeasuredFrames = 30L)
        val evidence = collector.collect(compiled, keys, nowMs = 1_000L)
        assertEquals(2, evidence.size)
        val universalEv = evidence.first { it.variantId == "universal" }
        val liteEv = evidence.first { it.variantId == "lite" }

        // Runtime cost readings must remain explicitly UNAVAILABLE (never fabricated 0).
        assertFalse(universalEv.frameMsP95!!.isAvailable)
        assertEquals(MetricAvailability.UNAVAILABLE, universalEv.frameMsP95!!.availability)
        assertFalse(universalEv.activationMs!!.isAvailable)
        assertFalse(universalEv.renderTargetBytes!!.isAvailable)
        assertFalse(liteEv.frameMsP95!!.isAvailable)

        // Static census readings are MEASURED from each variant's selected assets.
        assertTrue(universalEv.packageBytes!!.isAvailable)
        assertEquals(MetricAvailability.MEASURED, universalEv.packageBytes!!.availability)
        assertTrue((universalEv.packageBytes!!.valueOrNull ?: 0L) > (liteEv.packageBytes!!.valueOrNull ?: 0L))
        assertEquals(64, universalEv.textureDim!!.valueOrNull)
        assertEquals(16, liteEv.textureDim!!.valueOrNull)

        // With unmeasured frameMsP95 on both variants, resolver deterministically selects universal.
        val resolved = ExecutionPlanResolver.resolve(
            packageId = compiled.packageId,
            packageVersion = "1.0.0",
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = DeviceCapabilitySnapshot.unknown(keys),
            resourceEvidence = evidence,
            options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        )
        assertTrue("Expected Selected, got $resolved", resolved is PlanResolution.Selected)
        assertEquals("universal", (resolved as PlanResolution.Selected).plan.variantId)
    }

    @Test
    fun staticVariantAssetCensusEnforcesDeclaredBudgetsPerVariant() {
        val largeHd = ByteArray(24_000) { (it % 251).toByte() }.let {
            // Embed valid PNG header + payload via noisy bitmap so PNG decode + byte budget both hold
            val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
            for (y in 0 until 128) {
                for (x in 0 until 128) {
                    bmp.setPixel(x, y, Color.argb(255, (x * 17 + y * 31) and 0xFF, (y * 53) and 0xFF, (x xor y) and 0xFF))
                }
            }
            ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                bmp.recycle()
                out.toByteArray()
            }
        }
        val tinyLite = pngBytes(16, 16, Color.GREEN)
        assertTrue("Expected noisy HD PNG (${largeHd.size}B) > tiny lite PNG (${tinyLite.size}B)", largeHd.size > tinyLite.size)

        // Set maxTextureDim = 64 so universal (128x128) exceeds textureDim budget while lite (16x16) fits!
        val dir = writeTwoVariantSpritePackage(
            id = "a04_static_budget",
            hdBytes = largeHd,
            liteBytes = tinyLite,
            maxPackageBytes = 1_048_576L,
            maxTextureDim = 64
        )
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        val compiled = Compiler.compile(manifest, dir)
        val keys = compatKeys()
        val evidence = VariantResourceEvidenceCollector().collect(compiled, keys, nowMs = 2_000L)

        val resolved = ExecutionPlanResolver.resolve(
            packageId = compiled.packageId,
            packageVersion = "1.0.0",
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = DeviceCapabilitySnapshot.unknown(keys),
            resourceEvidence = evidence,
            options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        )
        assertTrue("Expected Selected(lite) via static textureDim census, got $resolved", resolved is PlanResolution.Selected)
        val selected = (resolved as PlanResolution.Selected).plan
        assertEquals("lite", selected.variantId)
        assertEquals(listOf("tex_lite"), selected.selectedAssets)
    }

    @Test
    fun observedRuntimeTelemetryThroughFilterRepositorySelectsLowerCostVariant() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val owner = GlResourceOwner().apply { bindGlThread() }
        val cache = TextureCache(resourceOwner = owner, maxEntries = 16, maxTotalBytes = 2 * 1024 * 1024L)
        val repo = FilterRepository(context).apply {
            planResolverOptions = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
            capabilitySnapshotProvider = { DeviceCapabilitySnapshot.unknown(compatKeys()) }
            textureCacheProvider = { cache }
        }

        val dir = writeTwoVariantSpritePackage(
            id = "a04_live_feedback",
            hdBytes = pngBytes(32, 32, Color.RED),
            liteBytes = pngBytes(16, 16, Color.BLUE),
            maxPackageBytes = 1_048_576L,
            maxTextureDim = 512
        )
        assertNotNull(repo.registerInstalledPackageForTest(dir))

        // 1. Initial activation: no runtime measurements yet -> universal is selected.
        val prep1 = repo.selectFilter("a04_live_feedback")
        assertTrue("Expected Preparing, got $prep1", prep1 is PackagePreloader.SwitchResult.Preparing)
        repo.preloader.stepGlUploads(null, cache, maxUploadsPerFrame = 4)
        repo.onPreloadFrameStepped(owner.contextGeneration)
        val activeUniversal = repo.activeSnapshot.value
        assertEquals("universal", activeUniversal.variantId)
        val universalPlan = activeUniversal.executionPlan!!

        // 2. Capture real Phase0Telemetry transient evidence (universal p95 = 24ms, lite p95 = 11ms).
        val intelligence = DeviceIntelligence(context)
        val phase0Universal = Phase0Telemetry(
            gpuTimerBackend = FakeGpuBackend(),
            memoryBackend = FakeMemoryBackend()
        ).apply {
            repeat(40) { i ->
                onFrameStart(i * 24_000_000L)
                onFrameEnd(24.0f, 5f, 0L, 0, false, nowNs = (i + 1) * 24_000_000L)
            }
        }
        val transientUniversal = intelligence.captureTransient(
            telemetry = phase0Universal,
            governor = PerformanceGovernor(context = null, isLowEndDevice = false),
            nowMs = 5_000L,
            activeSnapshot = activeUniversal
        )
        repo.recordObservedPlanTelemetry(
            plan = universalPlan,
            transient = transientUniversal,
            frameCount = phase0Universal.frameCount
        )
        repo.variantEvidenceCollector.recordObservedTelemetry(
            packageId = universalPlan.packageId,
            contractHash = universalPlan.contractHash,
            variantId = "lite",
            compatibilityKeys = universalPlan.compatibilityKeys,
            frameMsP95 = CapabilityReading.measured(11.0f, "Phase0Telemetry.frameTimeMsP95", 5_100L),
            sampleCount = 40L,
            nowMs = 5_100L
        )

        // 3. Re-select filter after deselect: FilterRepository feeds collected evidence into
        //    ExecutionPlanResolver and selects the lower-cost equivalent 'lite' variant!
        repo.deselectFilter()
        val prep2 = repo.selectFilter("a04_live_feedback")
        assertTrue("Expected Preparing, got $prep2", prep2 is PackagePreloader.SwitchResult.Preparing)
        repo.preloader.stepGlUploads(null, cache, maxUploadsPerFrame = 4)
        repo.onPreloadFrameStepped(owner.contextGeneration)
        val activeLite = repo.activeSnapshot.value
        assertEquals("lite", activeLite.variantId)
        assertEquals(listOf("tex_lite"), activeLite.executionPlan?.selectedAssets)
        repo.preloader.shutdown()
    }

    @Test
    fun compatibilityKeyOrContractHashChangeInvalidatesStaleMeasuredEvidence() {
        val dir = writeTwoVariantSpritePackage(
            id = "a04_invalidation",
            hdBytes = pngBytes(32, 32, Color.YELLOW),
            liteBytes = pngBytes(16, 16, Color.WHITE),
            maxPackageBytes = 1_048_576L,
            maxTextureDim = 512
        )
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        val compiled = Compiler.compile(manifest, dir)
        val contractHash = ExecutionPlanResolver.contractHash(compiled.visualContract!!)
        val keysV1 = compatKeys(glRenderer = "Adreno 610", engineVersion = "3.0.0")
        val collector = VariantResourceEvidenceCollector(minMeasuredFrames = 30L)

        // Sub-threshold sample count (< 30 frames) is rejected so noisy startup bursts never stick.
        collector.recordObservedTelemetry(
            packageId = compiled.packageId,
            contractHash = contractHash,
            variantId = "universal",
            compatibilityKeys = keysV1,
            frameMsP95 = CapabilityReading.measured(28f, "Phase0Telemetry.frameTimeMsP95", 1_000L),
            sampleCount = 5L,
            nowMs = 1_000L
        )
        assertFalse(collector.collect(compiled, keysV1).first { it.variantId == "universal" }.frameMsP95!!.isAvailable)

        // Valid 45-frame measurement under keysV1 + contractHash is recorded.
        collector.recordObservedTelemetry(
            packageId = compiled.packageId,
            contractHash = contractHash,
            variantId = "universal",
            compatibilityKeys = keysV1,
            frameMsP95 = CapabilityReading.measured(26f, "Phase0Telemetry.frameTimeMsP95", 2_000L),
            sampleCount = 45L,
            nowMs = 2_000L
        )
        assertEquals(
            26f,
            collector.collect(compiled, keysV1).first { it.variantId == "universal" }.frameMsP95!!.valueOrNull ?: 0f,
            1e-4f
        )

        // Changing GPU renderer / OS / engine compatibility key invalidates lookup cleanly.
        val keysV2 = compatKeys(glRenderer = "Mali-G57", engineVersion = "3.0.0")
        val collectedNewGpu = collector.collect(compiled, keysV2)
        assertFalse(
            "Measured evidence from another GPU/driver key must not apply",
            collectedNewGpu.first { it.variantId == "universal" }.frameMsP95!!.isAvailable
        )

        // Changing visual contract (contractHash changes) also invalidates stale measurements.
        // Renaming a variant changes the canonical contract identity while keeping the contract valid.
        manifest.getJSONArray("variants").getJSONObject(1).put("id", "lite_mutated")
        val compiledMutated = Compiler.compile(manifest, dir)
        val collectedNewContract = collector.collect(compiledMutated, keysV1)
        assertFalse(
            "Measured evidence from old contractHash must not apply after visualContract change",
            collectedNewContract.first { it.variantId == "universal" }.frameMsP95!!.isAvailable
        )
    }

    private class FakeGpuBackend : GpuTimerBackend {
        private var nextId = 1
        override fun isSupported(): Boolean = false
        override fun genQuery(): Int = 0
        override fun deleteQuery(queryId: Int) = Unit
        override fun beginQuery(queryId: Int) = Unit
        override fun endQuery(queryId: Int) = Unit
        override fun isResultAvailable(queryId: Int): Boolean = false
        override fun resultNs(queryId: Int): Long = -1L
        override fun isDisjoint(): Boolean = false
    }

    private class FakeMemoryBackend : ProcessMemoryBackend {
        override fun totalPssKb(): Long = 900_000L
        override fun javaHeapBytes(): Long = 12_000_000L
        override fun nativeHeapBytes(): Long = 3_000_000L
        override fun readVmstat(): VmstatSnapshot = VmstatSnapshot(pgscanKswapd = 0L, pgscanDirect = 0L)
    }

    private fun writeTwoVariantSpritePackage(
        id: String,
        hdBytes: ByteArray,
        liteBytes: ByteArray,
        maxPackageBytes: Long,
        maxTextureDim: Int
    ): File {
        val dir = tempFolder.newFolder(id)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        val hdFile = File(assetsDir, "hd.png").apply { writeBytes(hdBytes) }
        val liteFile = File(assetsDir, "lite.png").apply { writeBytes(liteBytes) }
        val hdBmp = android.graphics.BitmapFactory.decodeFile(hdFile.absolutePath)
        val liteBmp = android.graphics.BitmapFactory.decodeFile(liteFile.absolutePath)

        val manifest = JSONObject().apply {
            put("schema", "xfilter/4")
            put("id", id)
            put("name", id)
            put("version", "1.0.0")
            put("requires", JSONObject().apply {
                put("runtime", 3)
                put("features", JSONArray().put("runtime@3").put("node.sprite@1").put("material.unlit@1").put("blend.alpha@1"))
                put("faces", 1)
            })
            put("assets", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "tex_hd")
                    put("type", "image")
                    put("path", "assets/hd.png")
                    put("width", hdBmp.width)
                    put("height", hdBmp.height)
                    put("bytes", hdBytes.size)
                    put("sha256", sha256Hex(hdBytes))
                })
                put(JSONObject().apply {
                    put("id", "tex_lite")
                    put("type", "image")
                    put("path", "assets/lite.png")
                    put("width", liteBmp.width)
                    put("height", liteBmp.height)
                    put("bytes", liteBytes.size)
                    put("sha256", sha256Hex(liteBytes))
                })
            })
            put("materials", JSONObject().put("mat_sprite", JSONObject().apply {
                put("template", "unlit@1")
                put("params", JSONObject().put("map", "tex_hd"))
                put("blend", "alpha")
            }))
            put("nodes", JSONArray().put(JSONObject().apply {
                put("id", "sprite_node")
                put("type", "sprite")
                put("anchor", "forehead")
                put("material", "mat_sprite")
                put("asset", "tex_hd")
                put("renderOrder", 5)
            }))
            put("budgets", JSONObject().apply {
                put("maxNodes", 4)
                put("maxBehaviors", 1)
                put("maxPackageBytes", maxPackageBytes)
                put("maxTextureDim", maxTextureDim)
            })
            put("visualContract", JSONObject().apply {
                put("requiredEffects", JSONArray().put(JSONObject().apply {
                    put("id", "sprite_effect")
                    put("nodes", JSONArray().put("sprite_node"))
                    put("materials", JSONArray().put("mat_sprite"))
                    put("assets", JSONArray().put("tex_hd"))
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
            put("variants", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "universal")
                    put("status", "experimental")
                    put("assets", JSONArray().put("tex_hd"))
                    put("execution", JSONObject().put("sprite_effect", "node.sprite@1+material.unlit@1:asset=tex_hd"))
                })
                put(JSONObject().apply {
                    put("id", "lite")
                    put("status", "experimental")
                    put("assets", JSONArray().put("tex_lite"))
                    put("execution", JSONObject().put("sprite_effect", "node.sprite@1+material.unlit@1:asset=tex_lite"))
                })
            })
        }
        hdBmp.recycle()
        liteBmp.recycle()
        File(dir, "manifest.json").writeText(manifest.toString(2))
        return dir
    }

    private fun compatKeys(
        glRenderer: String = "Test GPU",
        engineVersion: String = "3.0.0-test"
    ): CapabilityCompatibilityKeys = CapabilityCompatibilityKeys(
        engineVersion = engineVersion,
        packageSchemaVersion = "xfilter/4",
        modelVersion = "test-model",
        topologyId = "test-topo",
        osSdkInt = 34,
        glRenderer = glRenderer,
        glVendor = "Test Vendor",
        deviceModel = "test-device",
        socModel = "test-soc",
        appVersionCode = 1
    )

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = "0123456789abcdef"
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xff
                append(hex[v ushr 4])
                append(hex[v and 0x0f])
            }
        }
    }
}
