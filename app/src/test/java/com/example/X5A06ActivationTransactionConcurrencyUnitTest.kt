package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.pkg.PackagePreloader
import com.example.engine.render.GlbLoader
import com.example.engine.render.RenderGraph
import com.example.repository.FilterRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic concurrency regression tests for XACA A06:
 * - A -> B -> C rapid switching across threads with barrier-forced interleaving;
 * - Deselection during commit boundary;
 * - Stale completion during concurrent switch (preserving newer pending selection and active resources);
 * - Post-publish retirement respecting active texture & GLB leases on the GL thread;
 * - EGL context loss right before commit rolling back cleanly while preserving active snapshot.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5A06ActivationTransactionConcurrencyUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
    fun rapidABCSwitchingWithConcurrentPreparationNeverLosesPendingCOrPublishesStale() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val repo = configuredRepository(renderGraph)
        val pkgA = installModelAndTexturePackage(repo, renderGraph, "a06_pkg_a")
        val pkgB = installModelAndTexturePackage(repo, renderGraph, "a06_pkg_b")
        val pkgC = installModelAndTexturePackage(repo, renderGraph, "a06_pkg_c")

        val aPreparedLatch = CountDownLatch(1)
        val releaseALatch = CountDownLatch(1)
        val aResultRef = AtomicReference<PackagePreloader.SwitchResult>()

        // Pause Thread 1 right after preparePlanActivation(A) succeeds, before registering pending A.
        repo.onAfterPrepareBeforeRegisterForTest = { _ ->
            repo.onAfterPrepareBeforeRegisterForTest = null
            aPreparedLatch.countDown()
            assertTrue("Timed out waiting to release thread A", releaseALatch.await(5, TimeUnit.SECONDS))
        }

        val threadA = Thread {
            aResultRef.set(repo.selectFilter(pkgA.id))
        }
        threadA.start()
        assertTrue("Thread A did not reach post-prepare barrier", aPreparedLatch.await(5, TimeUnit.SECONDS))

        // While Thread A is paused before registration, select B then C on the main/caller thread.
        val resB = repo.selectFilter(pkgB.id)
        assertTrue("Expected Preparing for B, got $resB", resB is PackagePreloader.SwitchResult.Preparing)
        val resC = repo.selectFilter(pkgC.id)
        assertTrue("Expected Preparing for C, got $resC", resC is PackagePreloader.SwitchResult.Preparing)
        assertEquals(pkgC.id, repo.pendingPlanFilterId.value)

        // Release Thread A: stale A MUST reject itself and NEVER overwrite pending C.
        releaseALatch.countDown()
        threadA.join(5_000L)
        assertFalse("Thread A failed to terminate", threadA.isAlive)
        assertTrue(
            "Superseded preparation for A must roll back: ${aResultRef.get()}",
            aResultRef.get() is PackagePreloader.SwitchResult.RolledBack
        )
        assertEquals("Pending selection C must remain intact", pkgC.id, repo.pendingPlanFilterId.value)

        // Step GL uploads on the GL thread and commit: C activates cleanly, A/B never publish.
        repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 8)
        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)

        assertEquals(pkgC.id, repo.activeSnapshot.value.packageId)
        assertNotNull(repo.activeSnapshot.value.executionPlan)
        assertNull(repo.pendingPlanFilterId.value)
        assertTrue(renderGraph.isModelResourceLoaded(pkgC.glbFile.absolutePath))
        assertNotNull(renderGraph.textures.getEntry(pkgC.texFile.absolutePath, 512))
        repo.preloader.shutdown()
    }

    @Test
    fun deselectionDuringCommitRejectsReadyPlanAndPreservesNormalState() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val repo = configuredRepository(renderGraph)
        val pkgA = installModelAndTexturePackage(repo, renderGraph, "a06_deselect_a")
        val pkgB = installModelAndTexturePackage(repo, renderGraph, "a06_deselect_b")

        // 1. Activate A cleanly.
        activateFilterSync(repo, renderGraph, pkgA.id)
        assertEquals(pkgA.id, repo.activeSnapshot.value.packageId)

        // 2. Prepare B and upload B's GPU resources so B is READY_FOR_ACTIVATION.
        val prepB = repo.selectFilter(pkgB.id)
        assertTrue(prepB is PackagePreloader.SwitchResult.Preparing)
        repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 8)

        // 3. Pause commit thread right before the atomic transaction while UI calls deselectFilter().
        val commitEntered = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        repo.onBeforeCommitTransactionForTest = {
            repo.onBeforeCommitTransactionForTest = null
            commitEntered.countDown()
            assertTrue("Timed out waiting to release commit thread", releaseCommit.await(5, TimeUnit.SECONDS))
        }

        val commitThread = Thread {
            repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        }
        commitThread.start()
        assertTrue(commitEntered.await(5, TimeUnit.SECONDS))

        // Deselect to Normal concurrently.
        repo.deselectFilter()
        assertEquals(RuntimeExecutionSnapshot.EMPTY.packageId, repo.activeSnapshot.value.packageId)
        assertNull(repo.activeSnapshot.value.effect)
        assertNull(repo.pendingPlanFilterId.value)

        // Release commit thread: B must NOT resurrect over Normal.
        releaseCommit.countDown()
        commitThread.join(5_000L)
        assertFalse(commitThread.isAlive)

        assertNull("Normal deselection must not be overwritten by stale ready plan B", repo.activeSnapshot.value.effect)
        assertNull(repo.activeSnapshot.value.executionPlan)
        assertNull(repo.pendingPlanFilterId.value)
        repo.preloader.shutdown()
    }

    @Test
    fun staleCompletionDuringConcurrentSwitchPreservesNewerPendingAndActiveResources() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val repo = configuredRepository(renderGraph)
        val pkgA = installModelAndTexturePackage(repo, renderGraph, "a06_stale_a")
        val pkgB = installModelAndTexturePackage(repo, renderGraph, "a06_stale_b")
        val pkgC = installModelAndTexturePackage(repo, renderGraph, "a06_stale_c")

        // 1. Activate A cleanly.
        activateFilterSync(repo, renderGraph, pkgA.id)
        assertEquals(pkgA.id, repo.activeSnapshot.value.packageId)
        assertNotNull(renderGraph.textures.getEntry(pkgA.texFile.absolutePath, 512))
        assertTrue(renderGraph.isModelResourceLoaded(pkgA.glbFile.absolutePath))

        // 2. Prepare B and upload it to READY_FOR_ACTIVATION.
        assertTrue(repo.selectFilter(pkgB.id) is PackagePreloader.SwitchResult.Preparing)
        repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 8)

        // 3. Pause commit thread right before transaction while UI switches to C.
        val commitEntered = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        repo.onBeforeCommitTransactionForTest = {
            repo.onBeforeCommitTransactionForTest = null
            commitEntered.countDown()
            assertTrue(releaseCommit.await(5, TimeUnit.SECONDS))
        }

        val commitThread = Thread {
            repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        }
        commitThread.start()
        assertTrue(commitEntered.await(5, TimeUnit.SECONDS))

        // Switch to C concurrently.
        assertTrue(repo.selectFilter(pkgC.id) is PackagePreloader.SwitchResult.Preparing)
        assertEquals(pkgC.id, repo.pendingPlanFilterId.value)

        // Release stale commit thread: B must NOT commit, C stays pending, A stays active & intact!
        releaseCommit.countDown()
        commitThread.join(5_000L)
        assertFalse(commitThread.isAlive)

        assertEquals("Active snapshot A must remain preserved", pkgA.id, repo.activeSnapshot.value.packageId)
        assertEquals("Pending selection C must not be cleared", pkgC.id, repo.pendingPlanFilterId.value)
        assertNotNull(
            "Active texture A must never be prematurely invalidated",
            renderGraph.textures.getEntry(pkgA.texFile.absolutePath, 512)
        )
        assertTrue(
            "Active model A must never be prematurely evicted",
            renderGraph.isModelResourceLoaded(pkgA.glbFile.absolutePath)
        )

        // Now finish C's uploads and commit C cleanly.
        repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 8)
        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        assertEquals(pkgC.id, repo.activeSnapshot.value.packageId)
        assertNull(repo.pendingPlanFilterId.value)
        repo.preloader.shutdown()
    }

    @Test
    fun postPublishRetirementRespectsActiveLeasesAndDrainsAfterLeaseRelease() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val repo = configuredRepository(renderGraph)
        val pkgA = installModelAndTexturePackage(repo, renderGraph, "a06_lease_a")
        val pkgB = installModelAndTexturePackage(repo, renderGraph, "a06_lease_b")

        // 1. Activate A and acquire recording leases on both A's texture and GLB model.
        activateFilterSync(repo, renderGraph, pkgA.id)
        val leaseOwner = Any()
        renderGraph.textures.setLease(leaseOwner, listOf(pkgA.texFile.absolutePath))
        renderGraph.modelCache.setLease(leaseOwner, listOf(pkgA.glbFile))

        // 2. Advance frames, switch A -> B, publish B.
        renderGraph.modelCache.beginFrame()
        renderGraph.modelCache.beginFrame()
        activateFilterSync(repo, renderGraph, pkgB.id)
        assertEquals(pkgB.id, repo.activeSnapshot.value.packageId)

        // While leased, A's texture and GLB model MUST remain resident (deferred retirement only).
        assertNotNull(
            "Leased texture A must remain resident after B publishes",
            renderGraph.textures.getEntry(pkgA.texFile.absolutePath, 512)
        )
        assertTrue(renderGraph.textures.hasPendingInvalidation(pkgA.texFile.absolutePath))
        assertTrue(
            "Leased GLB model A must remain resident after B publishes",
            renderGraph.isModelResourceLoaded(pkgA.glbFile.absolutePath)
        )

        // 3. Release recording leases and step GL thread: A retires cleanly while B stays resident.
        renderGraph.textures.releaseLease(leaseOwner)
        renderGraph.modelCache.releaseLease(leaseOwner)
        renderGraph.modelCache.beginFrame()
        renderGraph.modelCache.beginFrame()
        repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 4)
        renderGraph.modelCache.beginFrame()

        assertNull(
            "Retired texture A must evict once lease is released",
            renderGraph.textures.getEntry(pkgA.texFile.absolutePath, 512)
        )
        assertFalse(
            "Retired model A must evict once lease is released",
            renderGraph.isModelResourceLoaded(pkgA.glbFile.absolutePath)
        )
        assertNotNull(
            "Published B texture must remain resident",
            renderGraph.textures.getEntry(pkgB.texFile.absolutePath, 512)
        )
        assertTrue(
            "Published B model must remain resident",
            renderGraph.isModelResourceLoaded(pkgB.glbFile.absolutePath)
        )
        repo.preloader.shutdown()
    }

    @Test
    fun contextLossBeforeCommitRollsBackAndPreservesPreviousSnapshot() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val repo = configuredRepository(renderGraph)
        val pkgA = installModelAndTexturePackage(repo, renderGraph, "a06_ctx_a")
        val pkgB = installModelAndTexturePackage(repo, renderGraph, "a06_ctx_b")

        // 1. Activate A on generation 0.
        activateFilterSync(repo, renderGraph, pkgA.id)
        val snapshotA = repo.activeSnapshot.value
        assertEquals(pkgA.id, snapshotA.packageId)

        // 2. Prepare B and finish GPU uploads on generation 0 so B is READY_FOR_ACTIVATION.
        assertTrue(repo.selectFilter(pkgB.id) is PackagePreloader.SwitchResult.Preparing)
        repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 8)

        // 3. Simulate EGL context loss right before the commit transaction executes.
        val commitEntered = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        repo.onBeforeCommitTransactionForTest = {
            repo.onBeforeCommitTransactionForTest = null
            commitEntered.countDown()
            assertTrue(releaseCommit.await(5, TimeUnit.SECONDS))
        }

        val commitThread = Thread {
            repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        }
        commitThread.start()
        assertTrue(commitEntered.await(5, TimeUnit.SECONDS))

        // Context loss increments contextGeneration (0 -> 1).
        renderGraph.markSurfaceLost()
        renderGraph.resourceOwner.onContextLost()
        assertEquals(1, renderGraph.resourceOwner.contextGeneration)

        releaseCommit.countDown()
        commitThread.join(5_000L)
        assertFalse(commitThread.isAlive)

        // B must roll back; previous active snapshot A is preserved untouched.
        assertEquals(pkgA.id, repo.activeSnapshot.value.packageId)
        assertEquals(snapshotA.epoch, repo.activeSnapshot.value.epoch)
        assertNull(repo.pendingPlanFilterId.value)
        assertNotNull(repo.lastSwitchError.value)
        assertTrue(
            "Expected context-generation rollback reason, got ${repo.lastSwitchError.value}",
            repo.lastSwitchError.value!!.contains("context generation", ignoreCase = true)
        )
        repo.preloader.shutdown()
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private data class TestPkg(
        val id: String,
        val dir: File,
        val glbFile: File,
        val texFile: File
    )

    private val modelRegistry = HashMap<String, GlbLoader.GlbModel>()
    private var nextHandleBase = 100

    private fun configuredRepository(renderGraph: RenderGraph): FilterRepository {
        renderGraph.setModelLoaderForTest { file -> modelRegistry[file.canonicalPath] }
        val repo = FilterRepository(context)
        repo.planResolverOptions = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        repo.capabilitySnapshotProvider = { DeviceCapabilitySnapshot.unknown(compatKeys()) }
        repo.textureCacheProvider = { renderGraph.textures }
        repo.planTextureMaxSizeOverride = { 512 }
        return repo
    }

    private fun activateFilterSync(repo: FilterRepository, renderGraph: RenderGraph, filterId: String) {
        val sel = repo.selectFilter(filterId)
        assertTrue("Expected Preparing for $filterId, got $sel", sel is PackagePreloader.SwitchResult.Preparing)
        repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 8)
        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        assertEquals(filterId, repo.activeSnapshot.value.packageId)
    }

    private fun installModelAndTexturePackage(
        repo: FilterRepository,
        renderGraph: RenderGraph,
        id: String
    ): TestPkg {
        val dir = tempFolder.newFolder(id)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        val glbBytes = minimalGlbBytes(id)
        val glbFile = File(assetsDir, "prop.glb").apply { writeBytes(glbBytes) }
        val texFile = File(assetsDir, "albedo.png").apply { writeBytes(realPng) }

        val h = nextHandleBase
        nextHandleBase += 10
        modelRegistry[glbFile.canonicalPath] = GlbLoader.GlbModel(
            meshes = listOf(
                GlbLoader.GlbMesh(
                    vao = h + 1,
                    vbo = h + 2,
                    ibo = h + 3,
                    indexCount = 3,
                    materialIndex = 0,
                    hasNormals = true,
                    hasTexCoords = true
                )
            ),
            nodes = emptyList(),
            animations = emptyList(),
            textures = listOf(h + 4)
        )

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
            put("assets", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "prop_model_asset")
                    put("type", "model")
                    put("path", "assets/prop.glb")
                    put("bytes", glbBytes.size)
                    put("sha256", sha256Hex(glbBytes))
                })
                put(JSONObject().apply {
                    put("id", "prop_albedo")
                    put("type", "image")
                    put("path", "assets/albedo.png")
                    put("bytes", realPng.size)
                    put("sha256", sha256Hex(realPng))
                })
            })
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
                put("assets", JSONArray().put("prop_model_asset").put("prop_albedo"))
                put("execution", JSONObject().put("prop_effect", "node.model@1+material.unlit@1"))
            }))
        }
        File(dir, "manifest.json").writeText(manifest.toString(2))
        assertNotNull(repo.registerInstalledPackageForTest(dir))
        return TestPkg(id, dir, glbFile, texFile)
    }

    private fun minimalGlbBytes(tag: String): ByteArray {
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
