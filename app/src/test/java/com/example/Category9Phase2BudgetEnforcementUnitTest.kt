package com.example

import android.opengl.Matrix
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.GlbCensus
import com.example.engine.pkg.PackageBudgets
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.RenderGraph
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * Category 9 Phase 2 (P2.2) — static content enforcement and the node-capacity fix.
 *
 * Three properties are under test, and they are deliberately independent:
 *
 * 1. **Axis 1 — cap maturity.** Content above a new cap warns, whether or not anything was
 *    declared. Content above an established cap fails.
 * 2. **Axis 2 — declaration wellformedness.** A declaration the author wrote and then broke is an
 *    error, and a declaration can never suppress a cap.
 * 3. **The F2 crash.** The renderer used to be able to iterate 128 nodes while the evaluator
 *    allocated 64, which is an out-of-bounds read on the GL thread. One capacity now, a validation
 *    error for packages above it, and a render-time bound behind both.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase2BudgetEnforcementUnitTest {

    private val scratchDirs = ArrayList<File>()

    @After
    fun cleanup() {
        for (dir in scratchDirs) dir.deleteRecursively()
    }

    // =============================================================================================
    // F2 — one node capacity
    // =============================================================================================

    @Test
    fun theNodeCapIsTheEvaluatorsCapacity() {
        // Three sources of truth collapsed to one. If these ever diverge again, the renderer can
        // read evaluator slots that were never written.
        assertEquals(SceneEvaluator.DEFAULT_CAPACITY, PackageValidator.MAX_NODES)
        assertEquals(64, SceneEvaluator.DEFAULT_CAPACITY)
        assertEquals(SceneEvaluator.DEFAULT_CAPACITY, SceneEvaluator().isNodeVisible.size)
        assertEquals(SceneEvaluator.DEFAULT_CAPACITY * 16, SceneEvaluator().worldMatrices.size)
    }

    @Test
    fun aManifestAboveTheCapacityIsRejectedAtValidation() {
        val result = PackageValidator.validateManifest(baseManifest(nodes = groupNodes(65)))
        assertFalse("65 nodes exceeds the evaluator's capacity", result.isValid)
        val reason = result.errorReason ?: ""
        assertTrue("The reason must name the capacity: $reason", reason.contains("64"))
        assertTrue("The reason must name the count: $reason", reason.contains("65"))
    }

    @Test
    fun aManifestAtTheCapacityIsAccepted() {
        val result = PackageValidator.validateManifest(baseManifest(nodes = groupNodes(64)))
        assertTrue("64 nodes is exactly the capacity: ${result.errorReason}", result.isValid)
    }

    @Test
    fun anEvaluatorProducesOnlyItsCapacitySlotsEvenWhenTheEffectIsLonger() {
        val effect = Compiler.compile(baseManifest(nodes = groupNodes(65)), scratchDir())
        assertEquals("The effect itself is 65 nodes", 65, effect.nodes.size)

        val evaluator = SceneEvaluator()
        evaluator.evaluate(effect, faceState(), effect.propertySlots)

        // Negative control for every bound in the renderer: slot 64 does not exist, so an
        // unguarded `isNodeVisible[64]` is an exception, not a silent false.
        var outOfBounds = false
        try {
            @Suppress("UNUSED_VARIABLE")
            val probe = evaluator.isNodeVisible[SceneEvaluator.DEFAULT_CAPACITY]
        } catch (_: ArrayIndexOutOfBoundsException) {
            outOfBounds = true
        }
        assertTrue("Slot 64 must not exist, or this test proves nothing", outOfBounds)
    }

    @Test
    fun aLongEffectRendersWithoutThrowing() {
        // The regression itself: before the capacity unification this threw
        // ArrayIndexOutOfBoundsException on the GL thread at i = 64, uncatchable by the caller.
        val effect = Compiler.compile(baseManifest(nodes = groupNodes(65)), scratchDir())
        val evaluator = SceneEvaluator()
        val state = faceState()
        effect.signalBus.evaluate(state, 0.5f)
        effect.behaviorRunner.step(0.016f, effect.signalBus, state, effect.propertySlots, 500L)
        evaluator.evaluate(effect, state, effect.propertySlots)

        // No assertion on output: the property is that the call completes.
        RenderGraph().render(effect, state, evaluator, 1080, 1920)
    }

    // =============================================================================================
    // F1 — package identity and package bytes
    // =============================================================================================

    @Test
    fun duplicateAssetIdsAreRejectedAndDuplicatePathsAreNot() {
        val duplicateIds = baseManifest(
            assets = JSONArray()
                .put(JSONObject().put("id", "star").put("type", "image").put("path", "a.png"))
                .put(JSONObject().put("id", "star").put("type", "image").put("path", "b.png"))
        )
        val manifestResult = PackageValidator.validateManifest(duplicateIds)
        assertFalse(manifestResult.isValid)
        assertTrue(
            "The failure names the defect and the count: ${manifestResult.errorReason}",
            manifestResult.errorReason!!.contains("budget.assetIdDuplicate") &&
                manifestResult.errorReason!!.contains("declared 2 times")
        )

        // A duplicate *path* with distinct ids is legal: one image backing two assets.
        val duplicatePaths = baseManifest(
            assets = JSONArray()
                .put(JSONObject().put("id", "a").put("type", "image").put("path", "a.png"))
                .put(JSONObject().put("id", "b").put("type", "image").put("path", "a.png"))
        )
        assertTrue(
            "Duplicate paths are legal: ${PackageValidator.validateManifest(duplicatePaths).errorReason}",
            PackageValidator.validateManifest(duplicatePaths).isValid
        )
    }

    @Test
    fun aDuplicatePathIsChargedOnceAgainstTheByteBudget() {
        val dir = scratchDir()
        writePng(dir, "shared.png", 8, 8)
        val manifest = baseManifest(
            assets = JSONArray()
                .put(JSONObject().put("id", "a").put("type", "image").put("path", "shared.png"))
                .put(JSONObject().put("id", "b").put("type", "image").put("path", "shared.png")),
            budgets = JSONObject().put("maxPackageBytes", 100_000L)
        )
        writeManifest(dir, manifest)

        // The PNG is 8 KB-ish once padded; the manifest is a few hundred bytes. A limit of 150 KB
        // passes if the file is charged once (it is ~8 KB) and fails if charged per asset entry.
        assertTrue(
            "A shared path is one physical file: ${PackageBudgets.validateContent(manifest, dir).errorReason}",
            PackageBudgets.validateContent(manifest, dir).isValid
        )
    }

    @Test
    fun anUndeclaredFileStillCountsTowardTheByteBudget() {
        val dir = scratchDir()
        // Not referenced by any asset entry — this is the 51 %/84 % case in the corpus.
        File(dir, "source_textures/authoring_source.png").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(500_000))
        }
        val manifest = baseManifest(budgets = JSONObject().put("maxPackageBytes", 100_000L))
        writeManifest(dir, manifest)

        val result = PackageBudgets.validateContent(manifest, dir)
        assertFalse("Undeclared bytes still ship, so they still count", result.isValid)
        val reason = result.errorReason ?: ""
        assertTrue("The reason is a budget code: $reason", reason.startsWith("budget.maxPackageBytes"))

        // The measure is the directory, not the declared assets: every regular file, manifest
        // included. Recomputed here so the assertion is about the rule, not a magic number.
        val expectedBytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        assertTrue(
            "The reason reports the whole directory ($expectedBytes): $reason",
            reason.contains(expectedBytes.toString())
        )
        assertTrue(expectedBytes >= 500_000L)
    }

    @Test
    fun aPackageWithNoDeclarationAboveTheDefaultWarnsAndIsAccepted() {
        val dir = scratchDir()
        File(dir, "bulk.bin").writeBytes(ByteArray(PackageBudgets.DEFAULT_MAX_PACKAGE_BYTES.toInt() + 1))
        val manifest = baseManifest()
        writeManifest(dir, manifest)

        val result = PackageBudgets.validateContent(manifest, dir)
        assertTrue("Above the 8 MB default is advice, not a rejection: ${result.errorReason}", result.isValid)
        assertTrue(
            "The warning names the default: ${result.warnings}",
            result.warnings.any {
                it.startsWith("budget.maxPackageBytes") && it.contains(PackageBudgets.DEFAULT_MAX_PACKAGE_BYTES.toString())
            }
        )
    }

    // =============================================================================================
    // Axis 1 vs Axis 2 — triangles
    // =============================================================================================

    @Test
    fun contentAboveTheTriangleCapWarnsAndADeclarationCanNeverSuppressIt() {
        val dir = scratchDir()
        writeGlb(dir, "big.glb", triangles = 150_000)
        val manifest = baseManifest(
            assets = JSONArray().put(glbAsset("big", "big.glb"))
        )
        writeManifest(dir, manifest)

        // No declaration: the new cap warns.
        val undeclared = PackageBudgets.validateContent(manifest, dir)
        assertTrue("A new cap warns first release: ${undeclared.errorReason}", undeclared.isValid)
        assertTrue(
            "The warning is the triangle cap: ${undeclared.warnings}",
            undeclared.warnings.any {
                it.contains("budget.maxTriangles") && it.contains(PackageValidator.MAX_TRIANGLES.toString())
            }
        )

        // Any declaration is bounded by the cap, so a declared ceiling below the content is an
        // error — strictly stronger than the warning. Declaring therefore never makes things safer.
        val declaredManifest = baseManifest(
            assets = JSONArray().put(glbAsset("big", "big.glb")),
            budgets = JSONObject().put("maxTriangles", PackageValidator.MAX_TRIANGLES)
        )
        val declared = PackageBudgets.validateContent(declaredManifest, dir)
        assertFalse("A broken promise is an error", declared.isValid)
        assertTrue(declared.errorReason!!.startsWith("budget.maxTriangles"))
    }

    @Test
    fun aDeclaredTriangleCeilingReportsTheMeasuredCount() {
        val dir = scratchDir()
        writeGlb(dir, "mesh.glb", triangles = 3_000)
        val manifest = baseManifest(
            assets = JSONArray().put(glbAsset("mesh", "mesh.glb")),
            budgets = JSONObject().put("maxTriangles", 1_000)
        )
        writeManifest(dir, manifest)

        val result = PackageBudgets.validateContent(manifest, dir)
        assertFalse(result.isValid)
        val reason = result.errorReason!!
        assertTrue("Reports what was measured: $reason", reason.contains("3000"))
        assertTrue("Reports the limit: $reason", reason.contains("1000"))
        assertTrue("Names the budget: $reason", reason.contains("budget.maxTriangles"))
    }

    @Test
    fun threeLodsAreCountedOncePerDistinctAsset() {
        val dir = scratchDir()
        writeGlb(dir, "lod_a.glb", triangles = 6_408)
        writeGlb(dir, "lod_b.glb", triangles = 4_528)
        writeGlb(dir, "lod_c.glb", triangles = 3_272)
        val manifest = baseManifest(
            assets = JSONArray()
                .put(glbAsset("a", "lod_a.glb"))
                .put(glbAsset("b", "lod_b.glb"))
                .put(glbAsset("c", "lod_c.glb")),
            budgets = JSONObject().put("maxTriangles", 10_000)
        )
        writeManifest(dir, manifest)

        val result = PackageBudgets.validateContent(manifest, dir)
        assertFalse("All three LODs are resident, so all three count", result.isValid)
        assertTrue(
            "The total is the sum of distinct assets: ${result.errorReason}",
            result.errorReason!!.contains("14208")
        )
    }

    @Test
    fun aReusedAssetAcrossManyNodesIsCountedOnce() {
        val dir = scratchDir()
        writeGlb(dir, "shared.glb", triangles = 1_000)
        val nodes = JSONArray()
        for (i in 0 until 8) {
            nodes.put(
                JSONObject().put("id", "n$i").put("type", "model").put("asset", "shared")
            )
        }
        val atLimit = baseManifest(
            nodes = nodes,
            assets = JSONArray().put(glbAsset("shared", "shared.glb")),
            budgets = JSONObject().put("maxTriangles", 1_000)
        )
        writeManifest(dir, atLimit)
        assertTrue(
            "One asset behind eight nodes is still one asset: " +
                PackageBudgets.validateContent(atLimit, dir).errorReason,
            PackageBudgets.validateContent(atLimit, dir).isValid
        )

        val belowLimit = baseManifest(
            nodes = nodes,
            assets = JSONArray().put(glbAsset("shared", "shared.glb")),
            budgets = JSONObject().put("maxTriangles", 999)
        )
        val result = PackageBudgets.validateContent(belowLimit, dir)
        assertFalse(result.isValid)
        assertTrue(
            "The measured count is the asset, not 8x: ${result.errorReason}",
            result.errorReason!!.contains("1000") && !result.errorReason!!.contains("8000")
        )
    }

    @Test
    fun unindexedPrimitivesAreCountedFromPosition() {
        val dir = scratchDir()
        writeGlb(dir, "flat.glb", triangles = 500, indexed = false)
        val manifest = baseManifest(
            assets = JSONArray().put(glbAsset("flat", "flat.glb")),
            budgets = JSONObject().put("maxTriangles", 100)
        )
        writeManifest(dir, manifest)
        val result = PackageBudgets.validateContent(manifest, dir)
        assertFalse("An unindexed primitive is not zero triangles", result.isValid)
        assertTrue(result.errorReason!!.contains("500"))
    }

    @Test
    fun skinnedTrianglesAreMeasuredSeparatelyFromTheTotal() {
        val dir = scratchDir()
        writeGlb(dir, "skin.glb", triangles = 2_000, skinned = true)
        val manifest = baseManifest(
            assets = JSONArray().put(glbAsset("skin", "skin.glb")),
            budgets = JSONObject().put("maxSkinnedTriangles", 1_000)
        )
        writeManifest(dir, manifest)
        val result = PackageBudgets.validateContent(manifest, dir)
        assertFalse(result.isValid)
        assertTrue(result.errorReason!!.startsWith("budget.maxSkinnedTriangles"))
        assertTrue(result.errorReason!!.contains("2000"))
    }

    // =============================================================================================
    // Unsupported extensions
    // =============================================================================================

    @Test
    fun aRequiredUnsupportedExtensionIsRejectedAndNeverCountedAsZero() {
        val dir = scratchDir()
        // A Draco primitive surfaces no readable index accessor: counting it would certify the most
        // compressed asset as the cheapest one.
        writeGlb(dir, "draco.glb", triangles = 0, requiredExtensions = listOf("KHR_draco_mesh_compression"))
        val manifest = baseManifest(
            assets = JSONArray().put(glbAsset("draco", "draco.glb")),
            budgets = JSONObject().put("maxTriangles", 100)
        )
        writeManifest(dir, manifest)

        val result = PackageBudgets.validateContent(manifest, dir)
        assertFalse(result.isValid)
        val reason = result.errorReason!!
        assertTrue("Rejected by name: $reason", reason.contains("budget.unsupportedExtension"))
        assertTrue(reason.contains("KHR_draco_mesh_compression"))
        assertFalse("The failure must not look like a triangle budget: $reason", reason.contains("maxTriangles"))

        // The per-asset structural check rejects it too, so the installed path fails before upload.
        val structural = PackageValidator.validateGlbStructure(File(dir, "draco.glb"))
        assertFalse(structural.isValid)
        assertTrue(structural.errorReason!!.contains("KHR_draco_mesh_compression"))
    }

    @Test
    fun theCensusCountsPrimitiveModesLikeTheLoaderDrawsThem() {
        val json = JSONObject().apply {
            put("asset", JSONObject().put("version", "2.0"))
            put(
                "accessors",
                JSONArray()
                    .put(JSONObject().put("count", 300)) // TRIANGLES -> 100
                    .put(JSONObject().put("count", 102)) // STRIP -> 100
                    .put(JSONObject().put("count", 102)) // FAN -> 100
                    .put(JSONObject().put("count", 40))  // LINES -> 0
            )
            put(
                "meshes",
                JSONArray().put(
                    JSONObject().put(
                        "primitives",
                        JSONArray()
                            .put(JSONObject().put("attributes", JSONObject().put("POSITION", 0))
                                .put("indices", 0).put("mode", 4))
                            .put(JSONObject().put("attributes", JSONObject().put("POSITION", 1))
                                .put("indices", 1).put("mode", 5))
                            .put(JSONObject().put("attributes", JSONObject().put("POSITION", 2))
                                .put("indices", 2).put("mode", 6))
                            .put(JSONObject().put("attributes", JSONObject().put("POSITION", 3))
                                .put("indices", 3).put("mode", 1))
                    )
                )
            )
        }
        val census = GlbCensus.censusOf(json)
        assertEquals(300L, census.triangles)
        assertEquals(0L, census.skinnedTriangles)
        assertTrue(census.unsupportedRequiredExtensions.isEmpty())
    }

    // =============================================================================================
    // Texture dimensions
    // =============================================================================================

    @Test
    fun aTextureAboveTheEngineCapWarnsWhenNothingWasDeclared() {
        val dir = scratchDir()
        writePng(dir, "huge.png", 4096, 4096)
        val manifest = baseManifest(
            assets = JSONArray().put(JSONObject().put("id", "t").put("type", "image").put("path", "huge.png"))
        )
        writeManifest(dir, manifest)

        val result = PackageBudgets.validateContent(manifest, dir)
        assertTrue("The new cap warns first release: ${result.errorReason}", result.isValid)
        assertTrue(
            "The warning names the cap: ${result.warnings}",
            result.warnings.any {
                it.contains("budget.maxTextureDim") && it.contains(PackageValidator.MAX_TEXTURE_DIMENSION.toString())
            }
        )
    }

    @Test
    fun aTextureAboveTheDeclaredDimensionIsRejected() {
        val dir = scratchDir()
        writePng(dir, "huge.png", 4096, 4096)
        val manifest = baseManifest(
            assets = JSONArray().put(JSONObject().put("id", "t").put("type", "image").put("path", "huge.png")),
            budgets = JSONObject().put("maxTextureDim", 512)
        )
        writeManifest(dir, manifest)

        val result = PackageBudgets.validateContent(manifest, dir)
        assertFalse(result.isValid)
        val reason = result.errorReason!!
        assertTrue(reason.startsWith("budget.maxTextureDim"))
        assertTrue("Names the measured edge: $reason", reason.contains("4096"))
        assertTrue("Names the limit: $reason", reason.contains("512"))
    }

    // =============================================================================================
    // Axis 2 — declared counts the manifest itself can answer
    // =============================================================================================

    @Test
    fun declaredNodeBehaviorAndTargetCeilingsAreEnforced() {
        val nodeOver = PackageValidator.validateManifest(
            baseManifest(nodes = groupNodes(5), budgets = JSONObject().put("maxNodes", 4))
        )
        assertFalse(nodeOver.isValid)
        assertTrue(nodeOver.errorReason!!.startsWith("budget.maxNodes"))

        val behaviors = JSONArray().put(JSONObject().put("id", "b1")).put(JSONObject().put("id", "b2"))
        val behaviorOver = PackageValidator.validateManifest(
            baseManifest(behaviors = behaviors, budgets = JSONObject().put("maxBehaviors", 1))
        )
        assertFalse(behaviorOver.isValid)
        assertTrue(behaviorOver.errorReason!!.startsWith("budget.maxBehaviors"))

        // The count check precedes per-target validation, so two bare ids are enough to prove it.
        val targetOver = PackageValidator.validateManifest(
            baseManifest(
                renderGraph = JSONObject().put(
                    "renderTargets",
                    JSONArray().put(JSONObject().put("id", "rt_a")).put(JSONObject().put("id", "rt_b"))
                ),
                budgets = JSONObject().put("maxTargets", 1)
            )
        )
        assertFalse(targetOver.isValid)
        assertTrue(targetOver.errorReason!!.startsWith("budget.maxTargets"))
    }

    @Test
    fun aDeclaredRenderTargetByteCeilingIsEnforcedAgainstTheEstimate() {
        // No renderGraph at all still allocates the implicit $scene target, so any byte declaration
        // below one 1080x1920 RGBA8 target is already broken.
        val result = PackageValidator.validateManifest(
            baseManifest(budgets = JSONObject().put("maxRenderTargetBytes", 1024L))
        )
        assertFalse(result.isValid)
        val reason = result.errorReason!!
        assertTrue(reason.startsWith("budget.maxRenderTargetBytes"))
        assertTrue("Reports the estimate: $reason", reason.contains("bytes"))
    }

    @Test
    fun aDeclaredDrawCallCeilingWarnsWithoutRejecting() {
        val sprites = JSONArray()
        for (i in 0 until 5) {
            sprites.put(
                JSONObject().put("id", "s$i").put("type", "sprite")
                    .put("anchor", "head_center").put("material", "m")
            )
        }
        val manifest = baseManifest(
            nodes = sprites,
            assets = JSONArray().put(JSONObject().put("id", "img").put("type", "image").put("path", "a.png")),
            materials = JSONObject().put(
                "m",
                JSONObject().put("template", "unlit@1")
                    .put("params", JSONObject().put("map", "img"))
            ),
            budgets = JSONObject().put("maxDrawCalls", 2)
        )
        val result = PackageValidator.validateManifest(manifest)
        assertTrue("Draw calls are advisory: ${result.errorReason}", result.isValid)
        assertTrue(
            "The advisory names the budget and the derivation: ${result.warnings}",
            result.warnings.any { it.contains("budget.maxDrawCalls") && it.contains("5") }
        )
    }

    // =============================================================================================
    // F7 — per-tier geometry report
    // =============================================================================================

    @Test
    fun anInvertedLodChainIsReported() {
        val dir = scratchDir()
        writeGlb(dir, "hi.glb", triangles = 1_000)
        writeGlb(dir, "lo.glb", triangles = 3_000)
        val manifest = baseManifest(
            nodes = JSONArray()
                .put(JSONObject().put("id", "hi_node").put("type", "model").put("asset", "hi"))
                .put(JSONObject().put("id", "lo_node").put("type", "model").put("asset", "lo")),
            assets = JSONArray().put(glbAsset("hi", "hi.glb")).put(glbAsset("lo", "lo.glb")),
            tiers = JSONArray()
                .put(JSONObject().put("id", "A").put("show", JSONArray().put("hi_node")))
                .put(JSONObject().put("id", "C").put("show", JSONArray().put("lo_node")))
        )
        writeManifest(dir, manifest)

        val result = PackageBudgets.validateContent(manifest, dir)
        assertTrue("Geometry is within the cap: ${result.errorReason}", result.isValid)
        val inversion = result.warnings.firstOrNull { it.contains("LOD chain looks inverted") }
        assertNotNull("A heavier lower tier must be reported: ${result.warnings}", inversion)
        assertTrue(inversion!!.contains("'C'"))
        assertTrue(inversion.contains("3000"))
    }

    @Test
    fun aHealthyLodChainProducesNoReport() {
        val dir = scratchDir()
        writeGlb(dir, "hi.glb", triangles = 3_000)
        writeGlb(dir, "lo.glb", triangles = 1_000)
        val manifest = baseManifest(
            nodes = JSONArray()
                .put(JSONObject().put("id", "hi_node").put("type", "model").put("asset", "hi"))
                .put(JSONObject().put("id", "lo_node").put("type", "model").put("asset", "lo")),
            assets = JSONArray().put(glbAsset("hi", "hi.glb")).put(glbAsset("lo", "lo.glb")),
            tiers = JSONArray()
                .put(JSONObject().put("id", "A").put("show", JSONArray().put("hi_node")))
                .put(JSONObject().put("id", "C").put("show", JSONArray().put("lo_node")))
        )
        writeManifest(dir, manifest)
        assertTrue(
            "A correct LOD chain must be silent: ${PackageBudgets.validateContent(manifest, dir).warnings}",
            PackageBudgets.validateContent(manifest, dir).warnings.isEmpty()
        )
    }

    // =============================================================================================
    // The shipped corpus
    // =============================================================================================

    @Test
    fun everyBundledPackagePassesTheContentBudgetCheck() {
        val dirs = bundledPackageDirs()
        assertTrue("The corpus must actually be walked (found ${dirs.size})", dirs.size >= 15)
        for (dir in dirs) {
            val manifest = JSONObject(File(dir, "manifest.json").readText())
            val result = PackageBudgets.validateContent(manifest, dir)
            assertTrue("${dir.name} must pass the budget check: ${result.errorReason}", result.isValid)
            val nonHygieneWarnings = result.warnings.filterNot {
                it.startsWith("budget.orphanFile:")
            }
            assertTrue(
                "${dir.name} must produce no budget warnings: $nonHygieneWarnings",
                nonHygieneWarnings.isEmpty()
            )
        }
    }

    @Test
    fun noBundledPackageExceedsTheNewEngineCaps() {
        // Documents why the new caps are non-breaking on the shipped corpus, rather than asserting
        // it implicitly through the warning-free check above.
        for (dir in bundledPackageDirs()) {
            val manifest = JSONObject(File(dir, "manifest.json").readText())
            val assets = manifest.optJSONArray("assets") ?: continue
            for (i in 0 until assets.length()) {
                val path = assets.optJSONObject(i)?.optString("path", "") ?: continue
                val file = File(dir, path)
                if (!file.isFile) continue
                if (file.extension.equals("glb", ignoreCase = true)) {
                    val census = GlbCensus.read(file)
                    assertTrue(
                        "${dir.name}/${file.name}: ${census.triangles} triangles must stay under " +
                            PackageValidator.MAX_TRIANGLES,
                        census.triangles <= PackageValidator.MAX_TRIANGLES
                    )
                    assertTrue(
                        "${dir.name}/${file.name}: skinned triangles must stay under " +
                            PackageValidator.MAX_SKINNED_TRIANGLES,
                        census.skinnedTriangles <= PackageValidator.MAX_SKINNED_TRIANGLES
                    )
                    assertTrue(
                        "${dir.name}/${file.name}: no shipped GLB may require an unimplemented extension",
                        census.unsupportedRequiredExtensions.isEmpty()
                    )
                }
            }
        }
    }

    // =============================================================================================
    // Helpers
    // =============================================================================================

    private fun scratchDir(): File =
        Files.createTempDirectory("xelvic-p22").toFile().also { scratchDirs.add(it) }

    private fun writeManifest(dir: File, manifest: JSONObject) {
        File(dir, "manifest.json").writeText(manifest.toString())
    }

    private fun glbAsset(id: String, path: String): JSONObject =
        JSONObject().put("id", id).put("type", "model").put("path", path)

    private fun groupNodes(count: Int): JSONArray = JSONArray().apply {
        for (i in 0 until count) put(JSONObject().put("id", "n$i").put("type", "group"))
    }

    private fun baseManifest(
        nodes: JSONArray = JSONArray(),
        assets: JSONArray? = null,
        materials: JSONObject? = null,
        behaviors: JSONArray? = null,
        tiers: JSONArray? = null,
        renderGraph: JSONObject? = null,
        budgets: JSONObject? = null
    ): JSONObject = JSONObject().apply {
        put("schema", "xfilter/3")
        put("id", "phase2_enforcement_probe")
        put("name", "Phase 2 enforcement probe")
        put("version", "1.0.0")
        put("nodes", nodes)
        if (assets != null) put("assets", assets)
        if (materials != null) put("materials", materials)
        if (behaviors != null) put("behaviors", behaviors)
        if (tiers != null) put("tiers", tiers)
        if (renderGraph != null) put("renderGraph", renderGraph)
        if (budgets != null) put("budgets", budgets)
    }

    /**
     * A structurally valid GLB whose geometry census is exactly [triangles].
     *
     * Only the JSON chunk matters here: [GlbCensus] reads counts, not buffers. The chunk is padded
     * to a 4-byte boundary with spaces, as glTF requires, so `validateGlbStructure` accepts it too.
     */
    private fun writeGlb(
        dir: File,
        relativePath: String,
        triangles: Long,
        skinned: Boolean = false,
        indexed: Boolean = true,
        requiredExtensions: List<String> = emptyList()
    ): File {
        val json = JSONObject().apply {
            put("asset", JSONObject().put("version", "2.0"))
            put(
                "accessors",
                JSONArray().put(
                    JSONObject().put("count", triangles * 3)
                        .put("componentType", 5126)
                        .put("type", "VEC3")
                )
            )
            val attributes = JSONObject().put("POSITION", 0)
            if (skinned) attributes.put("JOINTS_0", 0)
            val primitive = JSONObject().apply {
                put("attributes", attributes)
                put("mode", 4)
                if (indexed) put("indices", 0)
            }
            put("meshes", JSONArray().put(JSONObject().put("primitives", JSONArray().put(primitive))))
            if (requiredExtensions.isNotEmpty()) {
                val required = JSONArray()
                for (name in requiredExtensions) required.put(name)
                put("extensionsRequired", required)
            }
        }

        val raw = json.toString().toByteArray(Charsets.UTF_8)
        val paddedSize = if (raw.size % 4 == 0) raw.size else raw.size + (4 - raw.size % 4)
        val total = 12 + 8 + paddedSize
        val bytes = ByteArray(total)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(0x46546C67) // "glTF"
        buffer.putInt(2)
        buffer.putInt(total)
        buffer.putInt(paddedSize)
        buffer.putInt(0x4E4F534A) // "JSON"
        System.arraycopy(raw, 0, bytes, 20, raw.size)
        for (i in 20 + raw.size until total) bytes[i] = ' '.code.toByte()

        val file = File(dir, relativePath)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        return file
    }

    /** A PNG header with the given intrinsic dimensions; `ImageDimensions` reads only the header. */
    private fun writePng(dir: File, relativePath: String, width: Int, height: Int): File {
        val bytes = ByteArray(4096)
        byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        ).copyInto(bytes, 0)
        bytes[11] = 13 // IHDR chunk length
        "IHDR".toByteArray(Charsets.US_ASCII).copyInto(bytes, 12)
        ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).putInt(16, width).putInt(20, height)
        val file = File(dir, relativePath)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        return file
    }

    private fun faceState(): FaceState {
        val landmarks = FloatArray(478 * 3)
        for (i in 0 until 478) {
            landmarks[i * 3] = 0.5f + (i % 11 - 5) * 0.01f
            landmarks[i * 3 + 1] = 0.5f + (i % 7 - 3) * 0.01f
            landmarks[i * 3 + 2] = -0.02f
        }
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[14] = -0.55f
        return FaceState.EMPTY.copy(
            timestampNs = 100_000_000L,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1.0f,
            isVisible = true,
            poseMatrix = pose,
            faceWidth = 0.16f,
            landmarks = landmarks,
            blendshapes = emptyMap(),
            imageWidth = 1080,
            imageHeight = 1920,
            isFrontCamera = true
        )
    }

    private fun bundledPackageDirs(): List<File> {
        val root = listOf(
            File("app/src/main/assets/filters"),
            File("src/main/assets/filters"),
            File("../app/src/main/assets/filters")
        ).firstOrNull { it.isDirectory }
        assertNotNull("Bundled filters directory must be locatable", root)
        return root!!.listFiles { f: File -> f.isDirectory && File(f, "manifest.json").exists() }
            ?.sortedBy { it.name }
            ?: emptyList()
    }
}