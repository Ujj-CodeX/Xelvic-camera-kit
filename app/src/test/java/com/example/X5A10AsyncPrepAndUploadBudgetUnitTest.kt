package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.pkg.PackagePreloader
import com.example.engine.pkg.PlanActivationState
import com.example.engine.render.GlbLoader
import com.example.engine.render.RenderGraph
import com.example.repository.FilterRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Focused regression tests for XACA A10 (remaining scope):
 * - Off-UI / off-GL async preparation (validation, SHA-256 hashing, compilation, texture decode,
 *   and real binary GLB CPU parsing) followed by GL-thread-only upload of pre-parsed GLB payloads;
 * - Generation-aware cancellation aborting in-flight CPU work early and cleaning up staged assets;
 * - Rapid async A -> B -> C switching preserving old active filter continuity until C commits;
 * - Bounded, measured per-frame GL upload time-budget scheduling preserving forward progress and
 *   A10-B pending XACA priority;
 * - Failure cleanup on corrupt GLB / SHA-256 mismatch preserving the active filter and leases.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5A10AsyncPrepAndUploadBudgetUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private var nextHandleBase = 500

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
    fun asyncPreparationRunsOffCallerThreadAndGlThreadConsumesCpuParsedGlbWithoutReparsing() {
        val renderGraph = RenderGraph().apply {
            resourceOwner.bindGlThread()
            setParsedModelUploaderForTest { parsed -> fakeUploadFromParsed(parsed) }
        }
        val repo = configuredRepository(renderGraph)
        val pkgA = installRealGlbXacaPackage(repo, "a10_async_a")
        val pkgB = installRealGlbXacaPackage(repo, "a10_async_b")

        // Activate A first so we also verify old-filter continuity while B prepares asynchronously.
        assertTrue(repo.selectFilterAsync(pkgA.id) is PackagePreloader.SwitchResult.Preparing)
        assertTrue(repo.awaitLatestAsyncPreparationForTest())
        assertEquals(2, repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 4))
        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        assertEquals(pkgA.id, repo.activeSnapshot.value.packageId)
        val initialStagedUploads = renderGraph.modelCache.stagedUploadCount
        assertEquals("A must upload via CPU-parsed staged GLB path", 1, initialStagedUploads)
        assertEquals("GL thread must not fall back to direct file loader", 0, renderGraph.modelCache.directLoaderCallCount)

        // Track threads executing every CPU phase for B, and pause briefly to verify A continues
        // uninterrupted while B is preparing off the caller thread.
        val callerThreadName = Thread.currentThread().name
        val phaseThreads = Collections.synchronizedList(ArrayList<Pair<String, String>>())
        val enteredPrepLatch = CountDownLatch(1)
        val releasePrepLatch = CountDownLatch(1)
        repo.onAsyncPrepPhaseForTest = { phase, _ ->
            phaseThreads.add(phase to Thread.currentThread().name)
            if (phase == "validate_and_compile") {
                enteredPrepLatch.countDown()
                assertTrue("Timed out waiting to release async prep", releasePrepLatch.await(5, TimeUnit.SECONDS))
            }
        }

        val switchB = repo.selectFilterAsync(pkgB.id)
        assertTrue("selectFilterAsync must return Preparing immediately", switchB is PackagePreloader.SwitchResult.Preparing)
        assertEquals(pkgB.id, repo.pendingPlanFilterId.value)
        assertTrue("Background prep worker must start off caller thread", enteredPrepLatch.await(5, TimeUnit.SECONDS))

        // While B's CPU preparation is still in-flight, GL frame commit ticks must NOT disturb A.
        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        assertEquals("Active filter A must continue uninterrupted while B prepares", pkgA.id, repo.activeSnapshot.value.packageId)
        assertNull("No spurious error while B is preparing", repo.lastSwitchError.value)

        // Release B's CPU prep and wait deterministically for completion.
        releasePrepLatch.countDown()
        assertTrue("Async prep for B must settle cleanly", repo.awaitLatestAsyncPreparationForTest())

        // Every CPU phase (resolve, validate/hash/compile, bind, texture decode, GLB parse) must
        // have executed on the background PlanPrep worker, NEVER on the caller thread.
        assertTrue("Expected validate_and_compile phase", phaseThreads.any { it.first == "validate_and_compile" })
        assertTrue("Expected decode_texture phase", phaseThreads.any { it.first.startsWith("decode_texture:") })
        assertTrue("Expected parse_glb phase", phaseThreads.any { it.first.startsWith("parse_glb:") })
        for ((phase, threadName) in phaseThreads) {
            assertNotEquals("Phase '$phase' must not run on caller/UI thread", callerThreadName, threadName)
            assertTrue("Phase '$phase' should run on Xelvic-PlanPrep worker, was $threadName", threadName.startsWith("Xelvic-PlanPrep"))
        }

        // Before GL step: B's GLB is CPU-parsed and staged, NOT yet uploaded to GPU.
        assertTrue("B GLB must be CPU-parsed and staged off GL thread", renderGraph.modelCache.hasStagedParsed(pkgB.glbFile))
        assertFalse("B GLB must not be resident on GPU before GL step", renderGraph.isModelResourceLoaded(pkgB.glbFile.absolutePath))

        // Step uploads on bound GL thread: consumes pre-parsed GLB without re-reading/re-parsing!
        assertEquals(2, repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 4))
        assertEquals("B must upload from CPU-staged ParsedGlb", initialStagedUploads + 1, renderGraph.modelCache.stagedUploadCount)
        assertEquals("Direct GLB loader must remain unused", 0, renderGraph.modelCache.directLoaderCallCount)
        assertTrue(renderGraph.isModelResourceLoaded(pkgB.glbFile.absolutePath))
        assertNotNull(renderGraph.textures.getEntryForPath(pkgB.texFile.absolutePath))

        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        assertEquals(pkgB.id, repo.activeSnapshot.value.packageId)
        assertNotNull(repo.activeSnapshot.value.executionPlan)
        assertNull(repo.pendingPlanFilterId.value)
        repo.preloader.shutdown()
    }

    @Test
    fun generationAwareCancellationAbortsInFlightPrepEarlyAndCleansUpStagedResources() {
        val renderGraph = RenderGraph().apply {
            resourceOwner.bindGlThread()
            setParsedModelUploaderForTest { parsed -> fakeUploadFromParsed(parsed) }
        }
        val repo = configuredRepository(renderGraph)
        val pkgA = installRealGlbXacaPackage(repo, "a10_cancel_a")
        val pkgB = installRealGlbXacaPackage(repo, "a10_cancel_b")

        // Activate A and hold a lease on A's assets.
        assertTrue(repo.selectFilterAsync(pkgA.id) is PackagePreloader.SwitchResult.Preparing)
        assertTrue(repo.awaitLatestAsyncPreparationForTest())
        assertEquals(2, repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 4))
        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        assertEquals(pkgA.id, repo.activeSnapshot.value.packageId)

        // Start async prep for B, pausing right after texture decode (before GLB parse).
        val pausedAtDecode = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val executedPhasesForB = Collections.synchronizedList(ArrayList<String>())
        repo.onAsyncPrepPhaseForTest = { phase, _ ->
            executedPhasesForB.add(phase)
            if (phase.startsWith("decode_texture:")) {
                pausedAtDecode.countDown()
                assertTrue(releaseB.await(5, TimeUnit.SECONDS))
            }
        }

        val prepB = repo.selectFilterAsync(pkgB.id) as PackagePreloader.SwitchResult.Preparing
        assertTrue("B should pause at decode_texture", pausedAtDecode.await(5, TimeUnit.SECONDS))

        // Cancel B via deselectFilter() while B is mid-preparation.
        repo.deselectFilter()
        assertNull("Deselect must clear active filter to Normal", repo.activeSnapshot.value.packageId)
        assertNull("Deselect must clear pending filter", repo.pendingPlanFilterId.value)

        // Release B's worker: it must detect cancellation immediately, skip GLB parse, and clean up.
        releaseB.countDown()
        assertTrue(repo.awaitLatestAsyncPreparationForTest())

        assertFalse(
            "Cancelled B must abort before parse_glb phase",
            executedPhasesForB.any { it.startsWith("parse_glb:") }
        )
        assertFalse("Cancelled B must leave no staged parsed GLB", renderGraph.modelCache.hasStagedParsed(pkgB.glbFile))
        assertEquals("Cancelled B must clean up its staged textures", 0, renderGraph.textures.pendingUploadCount())
        assertEquals("Cancelled B must not leave pending GPU tasks", 0, repo.preloader.getPendingGpuUploadCount())
        assertNull("Cancelled B must never publish over Normal state", repo.activeSnapshot.value.packageId)
        assertFalse(repo.preloader.isGenerationCurrent(prepB.activationGeneration))
        repo.preloader.shutdown()
    }

    @Test
    fun rapidAsyncABCSwitchingCancelsStaleGenerationsAndActivatesOnlyC() {
        val renderGraph = RenderGraph().apply {
            resourceOwner.bindGlThread()
            setParsedModelUploaderForTest { parsed -> fakeUploadFromParsed(parsed) }
        }
        val repo = configuredRepository(renderGraph)
        val pkgA = installRealGlbXacaPackage(repo, "a10_rapid_a")
        val pkgB = installRealGlbXacaPackage(repo, "a10_rapid_b")
        val pkgC = installRealGlbXacaPackage(repo, "a10_rapid_c")

        val aEntered = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val aGenRef = AtomicLong(-1L)
        repo.onAsyncPrepPhaseForTest = { phase, gen ->
            if (gen == aGenRef.get() && phase == "resolve_plan") {
                aEntered.countDown()
                assertTrue(releaseA.await(5, TimeUnit.SECONDS))
            }
        }

        val resA = repo.selectFilterAsync(pkgA.id) as PackagePreloader.SwitchResult.Preparing
        aGenRef.set(resA.activationGeneration)
        assertTrue("A should reach resolve_plan barrier", aEntered.await(5, TimeUnit.SECONDS))

        // Rapidly switch to B and then C while A is still blocked on background worker.
        val resB = repo.selectFilterAsync(pkgB.id) as PackagePreloader.SwitchResult.Preparing
        val resC = repo.selectFilterAsync(pkgC.id) as PackagePreloader.SwitchResult.Preparing
        assertEquals(pkgC.id, repo.pendingPlanFilterId.value)

        releaseA.countDown()
        assertTrue("Latest async prep C must finish cleanly", repo.awaitLatestAsyncPreparationForTest())

        // Only C should have staged parsed GLB & pending GPU uploads; A and B must be discarded.
        assertFalse("Stale A must have no staged parsed GLB", renderGraph.modelCache.hasStagedParsed(pkgA.glbFile))
        assertFalse("Stale B must have no staged parsed GLB", renderGraph.modelCache.hasStagedParsed(pkgB.glbFile))
        assertTrue("Latest C must have staged parsed GLB", renderGraph.modelCache.hasStagedParsed(pkgC.glbFile))

        assertEquals(2, repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 4))
        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)

        assertEquals(pkgC.id, repo.activeSnapshot.value.packageId)
        assertEquals(PlanActivationState.ACTIVATED, repo.preloader.getActivationTicket(resC.activationGeneration)?.state)
        assertFalse(renderGraph.isModelResourceLoaded(pkgA.glbFile.absolutePath))
        assertFalse(renderGraph.isModelResourceLoaded(pkgB.glbFile.absolutePath))
        assertTrue(renderGraph.isModelResourceLoaded(pkgC.glbFile.absolutePath))
        assertFalse(repo.preloader.isGenerationCurrent(resA.activationGeneration))
        assertFalse(repo.preloader.isGenerationCurrent(resB.activationGeneration))
        repo.preloader.shutdown()
    }

    @Test
    fun measuredGlUploadTimeBudgetStopsAfterBudgetExceededWhilePreservingForwardProgressAndPriority() {
        val renderGraph = RenderGraph().apply {
            resourceOwner.bindGlThread()
            setParsedModelUploaderForTest { parsed -> fakeUploadFromParsed(parsed) }
        }
        val repo = configuredRepository(renderGraph)
        val neighborDir = bundledPackageDir("ref_sticker_2d")
        val multiAssetPkg = installMultiAssetXacaPackage(repo, "a10_budget_multi")

        // Queue a neighbor texture upload to confirm A10-B priority holds under time budgeting.
        assertTrue(
            repo.preloader.preloadSync("ref_sticker_2d", neighborDir, renderGraph.textures, 512)
                is PackagePreloader.PreloadResult.Success
        )
        assertEquals(1, renderGraph.textures.pendingUploadCount())

        // Prepare multi-asset XACA package (2 textures + 1 GLB = 3 GPU uploads).
        assertTrue(repo.selectFilterAsync(multiAssetPkg.id) is PackagePreloader.SwitchResult.Preparing)
        assertTrue(repo.awaitLatestAsyncPreparationForTest())

        // Fake clock: each upload step call advances clock past the 2 ms budget after the 1st upload.
        var fakeNowNs = 1_000_000_000L
        var clockStepNs = 2_500_000L // 2.5 ms per nanoTime probe after start
        var callCount = 0
        repo.preloader.nanoTimeProvider = {
            callCount++
            if (callCount > 1) fakeNowNs += clockStepNs
            fakeNowNs
        }

        // Frame 1: maxUploadsPerFrame=4, maxUploadBudgetNs=2ms -> MUST perform exactly 1 upload
        // (forward progress) and stop immediately due to time budget!
        val frame1Done = repo.preloader.stepGlUploads(
            renderGraph = renderGraph,
            textureCache = renderGraph.textures,
            maxUploadsPerFrame = 4,
            prioritizePackageId = null,
            maxUploadBudgetNs = 2_000_000L
        )
        assertEquals("Time budget must cap frame 1 at 1 upload when elapsed >= budget", 1, frame1Done)
        val metrics1 = repo.preloader.lastUploadStepMetrics
        assertNotNull(metrics1)
        assertTrue("Frame 1 metrics must report stoppedByTimeBudget=true", metrics1!!.stoppedByTimeBudget)
        assertNotNull("Pending XACA generation must be prioritized", metrics1.prioritizedActivationGeneration)
        assertNull(
            "Neighbor texture must NOT upload while XACA uploads are pending",
            renderGraph.textures.getEntryForPath(File(neighborDir, "assets/star.png").absolutePath)
        )
        assertTrue("Neighbor staged upload must remain queued", renderGraph.textures.pendingUploadCount() >= 2)

        // Frame 2: fast uploads (0.3 ms each, well inside 2 ms budget) with cap=2 -> completes remaining 2 uploads!
        clockStepNs = 300_000L
        callCount = 0
        val frame2Done = repo.preloader.stepGlUploads(
            renderGraph = renderGraph,
            textureCache = renderGraph.textures,
            maxUploadsPerFrame = 2,
            prioritizePackageId = null,
            maxUploadBudgetNs = 2_000_000L
        )
        assertEquals("Fast uploads within 2ms budget must complete remaining 2 uploads", 2, frame2Done)
        val metrics2 = repo.preloader.lastUploadStepMetrics
        assertNotNull(metrics2)
        assertFalse("Frame 2 finished inside time budget", metrics2!!.stoppedByTimeBudget)
        assertFalse("Neighbor must still stay off XACA's switch frame", repo.preloader.isPackageGpuValidForGeneration("ref_sticker_2d", renderGraph.resourceOwner.contextGeneration))

        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        assertEquals(multiAssetPkg.id, repo.activeSnapshot.value.packageId)
        assertTrue(renderGraph.isModelResourceLoaded(multiAssetPkg.glbFile.absolutePath))
        repo.preloader.shutdown()
    }

    @Test
    fun asyncPrepFailureOnCorruptGlbOrBadShaCleansUpStagedAssetsAndPreservesActiveFilterAndLeases() {
        val renderGraph = RenderGraph().apply {
            resourceOwner.bindGlThread()
            setParsedModelUploaderForTest { parsed -> fakeUploadFromParsed(parsed) }
        }
        val repo = configuredRepository(renderGraph)
        val goodA = installRealGlbXacaPackage(repo, "a10_good_a")
        val corruptGlb = installCorruptGlbXacaPackage(repo, "a10_corrupt_glb")
        val badSha = installBadShaXacaPackage(repo, "a10_bad_sha")

        // Activate A and attach an explicit recording lease on A's texture and GLB.
        assertTrue(repo.selectFilterAsync(goodA.id) is PackagePreloader.SwitchResult.Preparing)
        assertTrue(repo.awaitLatestAsyncPreparationForTest())
        assertEquals(2, repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 4))
        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        assertEquals(goodA.id, repo.activeSnapshot.value.packageId)
        val leaseOwner = Any()
        renderGraph.textures.setLease(leaseOwner, listOf(goodA.texFile.absolutePath))
        renderGraph.modelCache.setLease(leaseOwner, listOf(goodA.glbFile))

        // 1. Corrupt/empty GLB fails during CPU parse (after texture was staged) -> staged texture
        // MUST be cleaned up, active A and its leases MUST stay intact!
        assertTrue(repo.selectFilterAsync(corruptGlb.id) is PackagePreloader.SwitchResult.Preparing)
        assertTrue(repo.awaitLatestAsyncPreparationForTest())

        assertEquals("Active A must remain preserved after corrupt GLB failure", goodA.id, repo.activeSnapshot.value.packageId)
        assertNull("Pending filter must clear after failure", repo.pendingPlanFilterId.value)
        assertNotNull("Explicit failure reason must be reported", repo.lastSwitchError.value)
        assertEquals("Staged texture from failed corruptGlb must be cleaned up", 0, renderGraph.textures.pendingUploadCount())
        assertEquals("No staged parsed GLB may remain after failure", 0, renderGraph.modelCache.stagedParsedCount())
        assertTrue("Active A model must remain resident and leased", renderGraph.isModelResourceLoaded(goodA.glbFile.absolutePath))
        assertTrue(renderGraph.modelCache.isLeased(goodA.glbFile))
        assertTrue(renderGraph.textures.isLeased(goodA.texFile.absolutePath))

        // 2. SHA-256 hash mismatch fails during off-UI validation -> preserves A cleanly.
        assertTrue(repo.selectFilterAsync(badSha.id) is PackagePreloader.SwitchResult.Preparing)
        assertTrue(repo.awaitLatestAsyncPreparationForTest())

        assertEquals("Active A must remain preserved after SHA failure", goodA.id, repo.activeSnapshot.value.packageId)
        assertNull(repo.pendingPlanFilterId.value)
        assertNotNull(repo.lastSwitchError.value)
        assertEquals(0, renderGraph.textures.pendingUploadCount())
        assertEquals(0, renderGraph.modelCache.stagedParsedCount())
        assertTrue(renderGraph.isModelResourceLoaded(goodA.glbFile.absolutePath))

        renderGraph.textures.releaseLease(leaseOwner)
        renderGraph.modelCache.releaseLease(leaseOwner)
        repo.preloader.shutdown()
    }

    // ---- Helpers --------------------------------------------------------------------------------

    private data class TestGlbPkg(val id: String, val dir: File, val glbFile: File, val texFile: File)

    private fun configuredRepository(renderGraph: RenderGraph): FilterRepository {
        val repo = FilterRepository(context)
        repo.planResolverOptions = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        repo.capabilitySnapshotProvider = { DeviceCapabilitySnapshot.unknown(compatKeys()) }
        repo.textureCacheProvider = { renderGraph.textures }
        repo.glbModelCacheProvider = { renderGraph.modelCache }
        repo.planTextureMaxSizeOverride = { 512 }
        return repo
    }

    private fun fakeUploadFromParsed(parsed: GlbLoader.ParsedGlb): GlbLoader.GlbModel {
        assertTrue("ParsedGlb passed to GL uploader must have parsed CPU meshes", parsed.parsedMeshes.isNotEmpty())
        val h = nextHandleBase
        nextHandleBase += 10
        val meshes = parsed.parsedMeshes.mapIndexed { idx, pm ->
            GlbLoader.GlbMesh(
                vao = h + idx * 4 + 1,
                vbo = h + idx * 4 + 2,
                ibo = h + idx * 4 + 3,
                indexCount = pm.indexCount,
                materialIndex = pm.matIdx,
                hasNormals = pm.normals != null,
                hasTexCoords = pm.uvs != null,
                cpuPositions = pm.positions,
                cpuIndices = pm.indices
            )
        }
        return GlbLoader.GlbModel(
            meshes = meshes,
            nodes = parsed.nodes,
            animations = parsed.animations,
            textures = emptyList()
        )
    }

    private fun installRealGlbXacaPackage(repo: FilterRepository, id: String): TestGlbPkg {
        val dir = tempFolder.newFolder(id)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        val glbBytes = validTriangleGlbBytes(id)
        val glbFile = File(assetsDir, "prop.glb").apply { writeBytes(glbBytes) }
        val texFile = File(assetsDir, "albedo.png").apply { writeBytes(realPng) }
        writeModelXacaManifest(dir, id, glbBytes, realPng, glbShaOverride = null)
        assertNotNull(repo.registerInstalledPackageForTest(dir))
        return TestGlbPkg(id, dir, glbFile, texFile)
    }

    private fun installMultiAssetXacaPackage(repo: FilterRepository, id: String): TestGlbPkg {
        val dir = tempFolder.newFolder(id)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        val glbBytes = validTriangleGlbBytes(id)
        val glbFile = File(assetsDir, "prop.glb").apply { writeBytes(glbBytes) }
        val tex1 = File(assetsDir, "albedo.png").apply { writeBytes(realPng) }
        val tex2 = File(assetsDir, "badge.png").apply { writeBytes(realPng) }
        val manifest = JSONObject().apply {
            put("schema", "xfilter/4")
            put("id", id)
            put("name", id)
            put("version", "1.0.0")
            put("requires", JSONObject().apply {
                put("runtime", 3)
                put("features", JSONArray().put("runtime@3").put("node.model@1").put("node.sprite@1").put("material.unlit@1").put("blend.alpha@1"))
                put("faces", 1)
            })
            put("assets", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "prop_albedo")
                    put("type", "image")
                    put("path", "assets/albedo.png")
                    put("bytes", realPng.size)
                    put("sha256", sha256Hex(realPng))
                })
                put(JSONObject().apply {
                    put("id", "badge_tex")
                    put("type", "image")
                    put("path", "assets/badge.png")
                    put("bytes", realPng.size)
                    put("sha256", sha256Hex(realPng))
                })
                put(JSONObject().apply {
                    put("id", "prop_model_asset")
                    put("type", "model")
                    put("path", "assets/prop.glb")
                    put("bytes", glbBytes.size)
                    put("sha256", sha256Hex(glbBytes))
                })
            })
            put("materials", JSONObject().apply {
                put("mat_prop", JSONObject().apply {
                    put("template", "unlit@1")
                    put("params", JSONObject().put("map", "prop_albedo"))
                })
                put("mat_badge", JSONObject().apply {
                    put("template", "unlit@1")
                    put("params", JSONObject().put("map", "badge_tex"))
                    put("blend", "alpha")
                })
            })
            put("nodes", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "prop_node")
                    put("type", "model")
                    put("anchor", "eyes_center")
                    put("asset", "prop_model_asset")
                    put("material", "mat_prop")
                    put("renderOrder", 10)
                })
                put(JSONObject().apply {
                    put("id", "badge_node")
                    put("type", "sprite")
                    put("anchor", "cheek_left")
                    put("asset", "badge_tex")
                    put("material", "mat_badge")
                    put("renderOrder", 11)
                })
            })
            put("budgets", JSONObject().apply {
                put("maxNodes", 4)
                put("maxBehaviors", 1)
                put("maxPackageBytes", 1048576)
                put("maxTextureDim", 1024)
                put("maxTriangles", 1000)
            })
            put("visualContract", JSONObject().apply {
                put("requiredEffects", JSONArray().apply {
                    put(JSONObject().apply {
                        put("id", "prop_effect")
                        put("nodes", JSONArray().put("prop_node"))
                        put("materials", JSONArray().put("mat_prop"))
                        put("assets", JSONArray().put("prop_model_asset").put("prop_albedo"))
                    })
                    put(JSONObject().apply {
                        put("id", "badge_effect")
                        put("nodes", JSONArray().put("badge_node"))
                        put("materials", JSONArray().put("mat_badge"))
                        put("assets", JSONArray().put("badge_tex"))
                    })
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
            put("variants", JSONArray().put(JSONObject().apply {
                put("id", "universal")
                put("status", "experimental")
                put("assets", JSONArray().put("prop_albedo").put("badge_tex").put("prop_model_asset"))
                put("execution", JSONObject().apply {
                    put("prop_effect", "node.model@1+material.unlit@1")
                    put("badge_effect", "node.sprite@1+material.unlit@1")
                })
            }))
        }
        File(dir, "manifest.json").writeText(manifest.toString(2))
        assertNotNull(repo.registerInstalledPackageForTest(dir))
        return TestGlbPkg(id, dir, glbFile, tex1)
    }

    private fun installCorruptGlbXacaPackage(repo: FilterRepository, id: String): TestGlbPkg {
        val dir = tempFolder.newFolder(id)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        // Valid GLB header with 0 meshes -> passes manifest/census, stages texture first, then
        // fails GLB CPU parse because parsedMeshes is empty!
        val emptyGlb = emptyMeshGlbBytes(id)
        val glbFile = File(assetsDir, "prop.glb").apply { writeBytes(emptyGlb) }
        val texFile = File(assetsDir, "albedo.png").apply { writeBytes(realPng) }
        writeModelXacaManifest(dir, id, emptyGlb, realPng, glbShaOverride = null, textureFirst = true)
        assertNotNull(repo.registerInstalledPackageForTest(dir))
        return TestGlbPkg(id, dir, glbFile, texFile)
    }

    private fun installBadShaXacaPackage(repo: FilterRepository, id: String): TestGlbPkg {
        val dir = tempFolder.newFolder(id)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        val glbBytes = validTriangleGlbBytes(id)
        val glbFile = File(assetsDir, "prop.glb").apply { writeBytes(glbBytes) }
        val texFile = File(assetsDir, "albedo.png").apply { writeBytes(realPng) }
        // Register cleanly first, then corrupt manifest SHA-256 on disk to exercise off-UI hash failure.
        writeModelXacaManifest(dir, id, glbBytes, realPng, glbShaOverride = null)
        assertNotNull(repo.registerInstalledPackageForTest(dir))
        writeModelXacaManifest(dir, id, glbBytes, realPng, glbShaOverride = "0".repeat(64))
        return TestGlbPkg(id, dir, glbFile, texFile)
    }

    private fun writeModelXacaManifest(
        dir: File,
        id: String,
        glbBytes: ByteArray,
        pngBytes: ByteArray,
        glbShaOverride: String?,
        textureFirst: Boolean = false
    ) {
        val glbAsset = JSONObject().apply {
            put("id", "prop_model_asset")
            put("type", "model")
            put("path", "assets/prop.glb")
            put("bytes", glbBytes.size)
            put("sha256", glbShaOverride ?: sha256Hex(glbBytes))
        }
        val texAsset = JSONObject().apply {
            put("id", "prop_albedo")
            put("type", "image")
            put("path", "assets/albedo.png")
            put("bytes", pngBytes.size)
            put("sha256", sha256Hex(pngBytes))
        }
        val assetsArr = JSONArray().apply {
            if (textureFirst) {
                put(texAsset); put(glbAsset)
            } else {
                put(glbAsset); put(texAsset)
            }
        }
        val variantAssets = JSONArray().apply {
            if (textureFirst) {
                put("prop_albedo"); put("prop_model_asset")
            } else {
                put("prop_model_asset"); put("prop_albedo")
            }
        }
        val manifest = JSONObject().apply {
            put("schema", "xfilter/4")
            put("id", id)
            put("name", id)
            put("version", "1.0.0")
            put("requires", JSONObject().apply {
                put("runtime", 3)
                put("features", JSONArray().put("runtime@3").put("node.model@1").put("material.unlit@1"))
                put("faces", 1)
            })
            put("assets", assetsArr)
            put("materials", JSONObject().put("mat_prop", JSONObject().apply {
                put("template", "unlit@1")
                put("params", JSONObject().put("map", "prop_albedo"))
            }))
            put("nodes", JSONArray().put(JSONObject().apply {
                put("id", "prop_node")
                put("type", "model")
                put("anchor", "eyes_center")
                put("asset", "prop_model_asset")
                put("material", "mat_prop")
                put("renderOrder", 10)
            }))
            put("budgets", JSONObject().apply {
                put("maxNodes", 4)
                put("maxBehaviors", 1)
                put("maxPackageBytes", 1048576)
                put("maxTextureDim", 1024)
                put("maxTriangles", 1000)
            })
            put("visualContract", JSONObject().apply {
                put("requiredEffects", JSONArray().put(JSONObject().apply {
                    put("id", "prop_effect")
                    put("nodes", JSONArray().put("prop_node"))
                    put("materials", JSONArray().put("mat_prop"))
                    put("assets", JSONArray().put("prop_model_asset").put("prop_albedo"))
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
                put("assets", variantAssets)
                put("execution", JSONObject().put("prop_effect", "node.model@1+material.unlit@1"))
            }))
        }
        File(dir, "manifest.json").writeText(manifest.toString(2))
    }

    /**
     * Builds a real, valid glTF 2.0 binary `.glb` containing 1 triangle mesh (3 vertices with
     * POSITION, NORMAL, TEXCOORD_0 + 3 uint16 indices) so [GlbLoader.parseCpu] genuinely parses
     * geometry and interleaves buffers on the background CPU thread.
     */
    private fun validTriangleGlbBytes(tag: String): ByteArray {
        val bin = ByteBuffer.allocate(36 + 36 + 24 + 8).order(ByteOrder.LITTLE_ENDIAN)
        // Positions (3 * vec3 = 36 bytes, offset 0)
        val positions = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)
        for (f in positions) bin.putFloat(f)
        // Normals (3 * vec3 = 36 bytes, offset 36)
        val normals = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f)
        for (f in normals) bin.putFloat(f)
        // UVs (3 * vec2 = 24 bytes, offset 72)
        val uvs = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
        for (f in uvs) bin.putFloat(f)
        // Indices (3 * uint16 = 6 bytes + 2 bytes pad = 8 bytes, offset 96)
        bin.putShort(0); bin.putShort(1); bin.putShort(2); bin.putShort(0)
        val binBytes = bin.array()

        val jsonStr = """{
            "asset":{"version":"2.0","generator":"$tag"},
            "buffers":[{"byteLength":${binBytes.size}}],
            "bufferViews":[
                {"buffer":0,"byteOffset":0,"byteLength":36},
                {"buffer":0,"byteOffset":36,"byteLength":36},
                {"buffer":0,"byteOffset":72,"byteLength":24},
                {"buffer":0,"byteOffset":96,"byteLength":6}
            ],
            "accessors":[
                {"bufferView":0,"componentType":5126,"count":3,"type":"VEC3","min":[0,0,0],"max":[1,1,0]},
                {"bufferView":1,"componentType":5126,"count":3,"type":"VEC3"},
                {"bufferView":2,"componentType":5126,"count":3,"type":"VEC2"},
                {"bufferView":3,"componentType":5123,"count":3,"type":"SCALAR"}
            ],
            "meshes":[{"primitives":[{"attributes":{"POSITION":0,"NORMAL":1,"TEXCOORD_0":2},"indices":3}]}],
            "nodes":[{"name":"root","mesh":0}]
        }""".trimIndent()
        val rawJson = jsonStr.toByteArray(Charsets.UTF_8)
        val jsonPad = (4 - (rawJson.size % 4)) % 4
        val jsonChunkLen = rawJson.size + jsonPad
        val binPad = (4 - (binBytes.size % 4)) % 4
        val binChunkLen = binBytes.size + binPad
        val totalLen = 12 + 8 + jsonChunkLen + 8 + binChunkLen

        val out = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(0x46546C67)
        out.putInt(2)
        out.putInt(totalLen)
        out.putInt(jsonChunkLen)
        out.putInt(0x4E4F534A)
        out.put(rawJson)
        repeat(jsonPad) { out.put(0x20.toByte()) }
        out.putInt(binChunkLen)
        out.putInt(0x004E4942)
        out.put(binBytes)
        repeat(binPad) { out.put(0x00.toByte()) }
        return out.array()
    }

    private fun emptyMeshGlbBytes(tag: String): ByteArray {
        val rawJson = """{"asset":{"version":"2.0","generator":"$tag"}}""".toByteArray(Charsets.UTF_8)
        val pad = (4 - (rawJson.size % 4)) % 4
        val chunkLen = rawJson.size + pad
        val totalLen = 12 + 8 + chunkLen
        val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0x46546C67)
        buf.putInt(2)
        buf.putInt(totalLen)
        buf.putInt(chunkLen)
        buf.putInt(0x4E4F534A)
        buf.put(rawJson)
        repeat(pad) { buf.put(0x20.toByte()) }
        return buf.array()
    }

    private fun bundledPackageDir(name: String): File {
        val candidates = listOf(
            File("app/src/main/assets/filters/$name"),
            File("src/main/assets/filters/$name"),
            File("../app/src/main/assets/filters/$name")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("bundled package '$name' not found")
    }

    private fun compatKeys(): CapabilityCompatibilityKeys = CapabilityCompatibilityKeys(
        engineVersion = "test",
        packageSchemaVersion = "xfilter/4",
        modelVersion = "test-model",
        topologyId = "test-topo",
        osSdkInt = 34,
        glRenderer = "test-gpu",
        glVendor = "test-vendor",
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
