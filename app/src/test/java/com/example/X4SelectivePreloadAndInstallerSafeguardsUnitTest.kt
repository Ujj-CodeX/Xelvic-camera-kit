package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlanResolver
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.PlanResolution
import com.example.engine.capability.SelectivePreloadPlanner
import com.example.engine.capability.SelectivePreloadResult
import com.example.engine.capability.VariantResourceEvidence
import com.example.engine.capability.CapabilityReading
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageInstaller
import com.example.engine.pkg.PackagePreloader
import com.example.engine.pkg.PackageValidator
import org.json.JSONArray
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * XACA X4.2 — installer security/rollback safeguards and ExecutionPlan-driven selective preload.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X4SelectivePreloadAndInstallerSafeguardsUnitTest {

    private lateinit var context: Context
    private lateinit var installer: PackageInstaller

    private val pngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x00
    )

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        installer = PackageInstaller(context)
        File(context.filesDir, "filters/atomic_pkg").deleteRecursively()
        File(context.filesDir, "filters/bad_pkg_id").deleteRecursively()
    }

    // ---------------------------------------------------------------------------------------------
    // Installer safeguards
    // ---------------------------------------------------------------------------------------------

    @Test
    fun zipEntryContainmentIsComponentAwareAndRejectsSiblingPrefixAndTraversal() {
        val root = File(context.filesDir, "zip_root_probe").apply { mkdirs() }
        assertTrue(PackageInstaller.isEntryWithinRoot(root, "manifest.json"))
        assertTrue(PackageInstaller.isEntryWithinRoot(root, "assets/tex.png"))
        assertFalse(PackageInstaller.isEntryWithinRoot(root, "../outside.txt"))
        assertFalse(PackageInstaller.isEntryWithinRoot(root, "../${root.name}_evil/file.png"))
        assertFalse(PackageInstaller.isEntryWithinRoot(root, ""))
        assertFalse(PackageInstaller.isEntryWithinRoot(root, "."))

        val traversalZip = zipOf(mapOf("../evil.txt" to "x".toByteArray()))
        val traversal = installer.installFromStream(traversalZip.inputStream(), "user_pkg_slip")
        assertTrue(traversal is PackageInstaller.InstallResult.Failure)
        assertTrue((traversal as PackageInstaller.InstallResult.Failure).reason.contains("traversal"))
        assertFalse(File(context.filesDir, "filters/evil.txt").exists())

        val nestedTraversal = zipOf(mapOf("sub/../../evil2.txt" to "x".toByteArray()))
        val nested = installer.installFromStream(nestedTraversal.inputStream(), "user_pkg_slip2")
        assertTrue(nested is PackageInstaller.InstallResult.Failure)
        assertFalse(File(context.filesDir, "filters/evil2.txt").exists())
    }

    @Test
    fun manifestIdIsSanitizedBeforeBecomingDirectoryName() {
        assertNull(PackageInstaller.safeDirectoryName("../escape"))
        assertNull(PackageInstaller.safeDirectoryName("a/b"))
        assertNull(PackageInstaller.safeDirectoryName("a\\b"))
        assertNull(PackageInstaller.safeDirectoryName(".."))
        assertNull(PackageInstaller.safeDirectoryName(""))
        assertEquals("good.pkg-1", PackageInstaller.safeDirectoryName(" good.pkg-1 "))

        val manifest = legacyManifest(id = "../escape", name = "Escape")
        val zip = zipOf(
            mapOf(
                "manifest.json" to manifest.toString().toByteArray(),
                "assets/tex.png" to pngBytes
            )
        )
        val result = installer.installFromStream(zip.inputStream(), "user_pkg_badid")
        assertTrue(result is PackageInstaller.InstallResult.Failure)
        assertFalse(File(context.filesDir, "escape").exists())
        assertFalse(File(context.filesDir, "filters/../escape").exists())
    }

    @Test
    fun atomicReplacementPreservesPreviousPackageOnFailureAndCleansTransactions() {
        val filtersDir = File(context.filesDir, "filters").apply { mkdirs() }

        val v1 = installer.installFromStream(validLegacyZip("atomic_pkg", "V1").inputStream(), "user_pkg_v1")
        assertTrue(v1 is PackageInstaller.InstallResult.Success)
        val targetDir = File(filtersDir, "atomic_pkg")
        assertTrue(File(targetDir, "manifest.json").readText().contains("\"V1\""))

        // Failed replacement: declared asset is missing, so commit is never reached; old stays intact.
        val broken = legacyManifest(id = "atomic_pkg", name = "BROKEN").apply {
            getJSONArray("assets").getJSONObject(0).put("path", "assets/missing.png")
        }
        val brokenResult = installer.installFromStream(
            zipOf(mapOf(
                "manifest.json" to broken.toString().toByteArray(),
                "assets/tex.png" to pngBytes
            )).inputStream(),
            "user_pkg_v2"
        )
        assertTrue(brokenResult is PackageInstaller.InstallResult.Failure)
        assertTrue("Previous package must survive a failed replacement",
            File(targetDir, "manifest.json").readText().contains("\"V1\""))

        // Successful replacement replaces the old directory and removes the backup.
        val v2 = installer.installFromStream(validLegacyZip("atomic_pkg", "V2").inputStream(), "user_pkg_v3")
        assertTrue(v2 is PackageInstaller.InstallResult.Success)
        assertTrue(File(targetDir, "manifest.json").readText().contains("\"V2\""))

        val leftovers = filtersDir.listFiles()?.filter {
            it.name.contains("_tmp_") || it.name.contains("_backup_")
        } ?: emptyList()
        assertTrue("No temp/backup directories should remain: ${leftovers.map { it.name }}", leftovers.isEmpty())
    }

    @Test
    fun revalidatePersistedPackageAcceptsUriAssetPaths() {
        val dir = File(context.filesDir, "reval_uri_pkg").apply { deleteRecursively(); mkdirs() }
        File(dir, "assets").mkdirs()
        File(dir, "assets/tex.png").writeBytes(pngBytes)
        val manifest = legacyManifest(id = "reval_uri_pkg", name = "URI Assets", assetKey = "uri")
        File(dir, "manifest.json").writeText(manifest.toString())

        val validation = installer.revalidatePersistedPackage(dir)
        assertTrue("URI-based assets must revalidate: ${validation.errorReason}", validation.isValid)
    }

    // ---------------------------------------------------------------------------------------------
    // Preloader loader prerequisites
    // ---------------------------------------------------------------------------------------------

    @Test
    fun textureTypeAssetsAreStagedAndUploaded() {
        val dir = writePackageDir("texture_pkg", legacyManifest(id = "texture_pkg", name = "Texture"), mapOf("assets/tex.png" to pngBytes))
        // Rewrite asset type to the documented `texture` spelling.
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        manifest.getJSONArray("assets").getJSONObject(0).put("type", "texture")
        File(dir, "manifest.json").writeText(manifest.toString())

        val preloader = PackagePreloader()
        val result = preloader.preloadSync("texture_pkg", dir)
        assertTrue("Texture-type package must preload: ${(result as? PackagePreloader.PreloadResult.Failure)?.reason}", result is PackagePreloader.PreloadResult.Success)
        assertEquals("Texture asset must produce one GPU upload task", 1, preloader.getPendingGpuUploadCount())

        preloader.stepGlUploads(renderGraph = null, textureCache = null, maxUploadsPerFrame = 4)
        assertEquals(0, preloader.getPendingGpuUploadCount())
        assertTrue(preloader.getCompletedStages("texture_pkg").contains(PackagePreloader.Stage.GPU_RESOURCES_BUILT))
        preloader.shutdown()
    }

    @Test
    fun pausedPreloadFailsWithoutPreloadedEffectOrDecodedStage() {
        val dir = writePackageDir("paused_pkg", legacyManifest(id = "paused_pkg", name = "Paused"), mapOf("assets/tex.png" to pngBytes))
        val preloader = PackagePreloader()
        preloader.onPause()
        val result = preloader.preloadSync("paused_pkg", dir)
        assertTrue(result is PackagePreloader.PreloadResult.Failure)
        assertNull(preloader.getPreloaded("paused_pkg"))
        assertFalse(preloader.getCompletedStages("paused_pkg").contains(PackagePreloader.Stage.DECODED))
        assertEquals(0, preloader.getPendingGpuUploadCount())
        preloader.shutdown()
    }

    // ---------------------------------------------------------------------------------------------
    // ExecutionPlan-driven selective asset loading
    // ---------------------------------------------------------------------------------------------

    @Test
    fun selectivePlannerLoadsOnlyPlanAssetsAndPreservesSharedMaterialDependencies() {
        val manifest = xfilter4Manifest(
            universalAssets = listOf("tex_main", "tex_variant"),
            altAssets = listOf("tex_main", "tex_alt")
        )
        val assetFiles = mapOf(
            "assets/tex_main.png" to pngBytes,
            "assets/tex_normal.png" to pngBytes,
            "assets/tex_variant.png" to pngBytes,
            "assets/tex_alt.png" to pngBytes,
            "assets/tex_unused.png" to pngBytes
        )
        val dir = writePackageDir("selective_pkg", manifest, assetFiles)
        val validation = PackageValidator.validateManifest(manifest)
        assertTrue("xfilter/4 manifest must validate: ${validation.errorReason}", validation.isValid)
        val compiled = Compiler.compile(manifest, dir)
        assertNotNull(compiled.visualContract)
        val snapshot = DeviceCapabilitySnapshot.unknown(compatKeys())
        val debugOptions = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)

        val universalResolution = ExecutionPlanResolver.resolve(
            packageId = "selective_pkg",
            packageVersion = "1.0.0",
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = snapshot,
            options = debugOptions
        )
        val universalPlan = (universalResolution as? PlanResolution.Selected)?.plan
        assertNotNull(universalResolution.toString(), universalPlan)
        assertEquals("universal", universalPlan!!.variantId)

        val universalSelection = SelectivePreloadPlanner.forExecutionPlan(universalPlan, compiled)
        assertTrue("Expected Ready but was $universalSelection", universalSelection is SelectivePreloadResult.Ready)
        val universalSelected = (universalSelection as SelectivePreloadResult.Ready).plan
        assertEquals(listOf("tex_main", "tex_normal", "tex_variant"), universalSelected.assetIds)
        assertFalse(universalSelected.assetIds.contains("tex_alt"))
        assertFalse(universalSelected.assetIds.contains("tex_unused"))
        assertFalse(universalSelected.legacyFullLoad)
        assertEquals(universalPlan.planId, universalSelected.planId)

        // A variant plan selects only that variant's assets plus shared dependencies.
        val altResolution = ExecutionPlanResolver.resolve(
            packageId = "selective_pkg",
            packageVersion = "1.0.0",
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = snapshot,
            resourceEvidence = listOf(
                VariantResourceEvidence("universal", frameMsP95 = CapabilityReading.measured(10f, "test")),
                VariantResourceEvidence("alt", frameMsP95 = CapabilityReading.measured(5f, "test"))
            ),
            options = debugOptions
        )
        val altPlan = (altResolution as? PlanResolution.Selected)?.plan
        assertNotNull(altResolution.toString(), altPlan)
        assertEquals("alt", altPlan!!.variantId)
        val altSelection = SelectivePreloadPlanner.forExecutionPlan(altPlan, compiled)
        assertTrue("Expected Ready but was $altSelection", altSelection is SelectivePreloadResult.Ready)
        val altSelected = (altSelection as SelectivePreloadResult.Ready).plan
        assertEquals(listOf("tex_alt", "tex_main", "tex_normal"), altSelected.assetIds)
        assertFalse(altSelected.assetIds.contains("tex_variant"))
        assertFalse(altSelected.assetIds.contains("tex_unused"))

        // Legacy (no plan) preload stages every declared asset; plan preload stages only the closure.
        val legacyPreloader = PackagePreloader()
        val legacyResult = legacyPreloader.preloadSync("legacy_pkg", dir)
        assertTrue(
            "Legacy preload must succeed: ${(legacyResult as? PackagePreloader.PreloadResult.Failure)?.reason}",
            legacyResult is PackagePreloader.PreloadResult.Success
        )
        assertEquals("Legacy preload keeps loading every declared asset", 5, legacyPreloader.getPendingGpuUploadCount())
        legacyPreloader.shutdown()

        val planPreloader = PackagePreloader()
        val planResult = planPreloader.preloadSyncForPlan("plan_pkg", dir, altPlan)
        assertTrue(
            "Plan preload must succeed: ${(planResult as? PackagePreloader.PreloadResult.Failure)?.reason}",
            planResult is PackagePreloader.PreloadResult.Success
        )
        assertEquals("Plan preload stages only required plan assets", 3, planPreloader.getPendingGpuUploadCount())
        val preloaded = planPreloader.getPreloaded("plan_pkg")
        assertNotNull(preloaded)
        assertEquals(
            "A03: bound preloaded effect restricts assets to the authoritative plan closure",
            3,
            preloaded!!.assets.size
        )
        assertEquals(altPlan.planId, preloaded.executionClosure?.planId)
        assertEquals("alt", preloaded.executionClosure?.variantId)
        planPreloader.shutdown()
    }

    @Test
    fun selectivePlannerFailsClosedForMismatchedPlanOrLegacyPackage() {
        val manifest = xfilter4Manifest(
            universalAssets = listOf("tex_main", "tex_variant"),
            altAssets = listOf("tex_main", "tex_alt")
        )
        val dir = writePackageDir(
            "selective_invalid",
            manifest,
            mapOf(
                "assets/tex_main.png" to pngBytes,
                "assets/tex_normal.png" to pngBytes,
                "assets/tex_variant.png" to pngBytes,
                "assets/tex_alt.png" to pngBytes,
                "assets/tex_unused.png" to pngBytes
            )
        )
        val compiled = Compiler.compile(manifest, dir)
        val snapshot = DeviceCapabilitySnapshot.unknown(compatKeys())
        val options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        val resolution = ExecutionPlanResolver.resolve(
            "selective_pkg",
            "1.0.0",
            compiled.visualContract,
            compiled.budgets,
            snapshot,
            options = options
        )
        val plan = (resolution as PlanResolution.Selected).plan

        val mismatched = SelectivePreloadPlanner.forExecutionPlan(plan.copy(packageId = "other_pkg"), compiled)
        assertTrue(mismatched is SelectivePreloadResult.Invalid)
        assertTrue((mismatched as SelectivePreloadResult.Invalid).reason.contains("does not match"))

        val legacyDir = writePackageDir(
            "legacy_no_plan",
            legacyManifest("legacy_no_plan", "Legacy"),
            mapOf("assets/tex.png" to pngBytes)
        )
        val legacyCompiled = Compiler.compile(JSONObject(File(legacyDir, "manifest.json").readText()), legacyDir)
        val legacyResult = SelectivePreloadPlanner.forExecutionPlan(
            plan.copy(packageId = "legacy_no_plan", variantId = "universal"),
            legacyCompiled
        )
        assertTrue(legacyResult is SelectivePreloadResult.Invalid)
        assertTrue((legacyResult as SelectivePreloadResult.Invalid).reason.contains("legacy preload"))

        val preloader = PackagePreloader()
        val failed = preloader.preloadSyncForPlan("bad_plan_pkg", dir, plan.copy(packageId = "other_pkg"))
        assertTrue(failed is PackagePreloader.PreloadResult.Failure)
        assertNull(preloader.getPreloaded("bad_plan_pkg"))
        assertEquals(0, preloader.getPendingGpuUploadCount())
        preloader.shutdown()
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

    private fun validLegacyZip(id: String, name: String): ByteArray = zipOf(
        mapOf(
            "manifest.json" to legacyManifest(id, name).toString().toByteArray(),
            "assets/tex.png" to pngBytes
        )
    )

    private fun legacyManifest(
        id: String,
        name: String,
        assetKey: String = "path"
    ): JSONObject = JSONObject().apply {
        put("schema", "xfilter/3")
        put("id", id)
        put("name", name)
        put("version", "1.0.0")
        put("assets", JSONArray().put(JSONObject().apply {
            put("id", "tex_main")
            put("type", "image")
            put(assetKey, "assets/tex.png")
        }))
        put("nodes", JSONArray())
        put("budgets", JSONObject().put("maxPackageBytes", 65536))
    }

    private fun xfilter4Manifest(
        universalAssets: List<String>,
        altAssets: List<String>
    ): JSONObject = JSONObject().apply {
        put("schema", "xfilter/4")
        put("id", "selective_pkg")
        put("name", "Selective Package")
        put("version", "1.0.0")
        put("assets", JSONArray().apply {
            for (assetId in listOf("tex_main", "tex_normal", "tex_variant", "tex_alt", "tex_unused")) {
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
        put("nodes", JSONArray().apply {
            put(JSONObject().apply {
                put("id", "sprite_main")
                put("type", "sprite")
                put("asset", "tex_main")
                put("material", "mat_main")
            })
            put(JSONObject().apply {
                put("id", "sprite_shared")
                put("type", "sprite")
                put("asset", "tex_main")
                put("material", "mat_main")
            })
        })
        put("visualContract", JSONObject().apply {
            put("requiredEffects", JSONArray().apply {
                put(requiredEffect("effect_a", "sprite_main"))
                put(requiredEffect("effect_b", "sprite_shared"))
            })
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
                put("assets", JSONArray().apply { universalAssets.forEach { put(it) } })
                put("execution", JSONObject().apply {
                    put("effect_a", "node.sprite@1")
                    put("effect_b", "node.sprite@1")
                })
            })
            put(JSONObject().apply {
                put("id", "alt")
                put("status", "experimental")
                put("assets", JSONArray().apply { altAssets.forEach { put(it) } })
                put("execution", JSONObject().apply {
                    put("effect_a", "node.sprite@1")
                    put("effect_b", "node.sprite@1")
                })
            })
        })
        put("budgets", JSONObject().apply {
            put("maxPackageBytes", 1048576)
            put("maxNodes", 8)
        })
    }

    private fun requiredEffect(id: String, nodeId: String): JSONObject = JSONObject().apply {
        put("id", id)
        put("nodes", JSONArray().put(nodeId))
        put("passes", JSONArray())
        put("materials", JSONArray().put("mat_main"))
        put("assets", JSONArray().put("tex_main"))
        put("parameters", JSONArray())
    }

    private fun writePackageDir(
        name: String,
        manifest: JSONObject,
        assets: Map<String, ByteArray>
    ): File {
        val dir = File(context.filesDir, "x4_2_test_$name").apply { deleteRecursively(); mkdirs() }
        File(dir, "manifest.json").writeText(manifest.toString())
        for ((path, bytes) in assets) {
            val file = File(dir, path)
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
        return dir
    }

    private fun zipOf(entries: Map<String, ByteArray>): ByteArray =
        ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                for ((name, data) in entries) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(data)
                    zos.closeEntry()
                }
            }
        }.toByteArray()
}
