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
import com.example.engine.pkg.PackageInstaller
import com.example.engine.pkg.PackagePreloader
import com.example.engine.pkg.PlanActivationResult
import com.example.engine.pkg.PlanPreparationResult
import com.example.engine.render.GlbLoader
import com.example.engine.render.GlbModelCache
import com.example.engine.render.RenderGraph
import com.example.engine.render.TextureCache
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

/**
 * Focused regression tests for XACA A02 (GLB resource identity, failed/empty load rejection,
 * context-generation recovery, and lease-safe eviction).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5A02GlbResourceIdentityUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun crossPackageSameLocalAssetIdNeverCollidesInPreloadReadinessOrLookup() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val fileA = writeFakeGlb("pkg_a", "a_bytes".toByteArray())
        val fileB = writeFakeGlb("pkg_b", "different_b_bytes".toByteArray())
        val modelA = fakeModel(vao = 11, vbo = 12, ibo = 13, tex = 14)
        val modelB = fakeModel(vao = 21, vbo = 22, ibo = 23, tex = 24)
        val loadCalls = ArrayList<String>()

        renderGraph.setModelLoaderForTest { file ->
            loadCalls.add(file.canonicalPath)
            when (file.canonicalPath) {
                fileA.canonicalPath -> modelA
                fileB.canonicalPath -> modelB
                else -> null
            }
        }

        // Both packages declare the identical package-local asset id "shared_prop".
        assertTrue(renderGraph.preloadModelOnGlThread("shared_prop", fileA))
        assertTrue("Package A model must be ready", renderGraph.isModelResourceLoaded(fileA.absolutePath))
        assertFalse(
            "Package B sharing local id 'shared_prop' must NOT appear ready before its own file loads",
            renderGraph.isModelResourceLoaded(fileB.absolutePath)
        )

        // Preloading package B must actually load fileB rather than short-circuiting on 'shared_prop'.
        assertTrue(renderGraph.preloadModelOnGlThread("shared_prop", fileB))
        assertTrue(renderGraph.isModelResourceLoaded(fileB.absolutePath))
        assertEquals(2, renderGraph.getLoadedModelCount())
        assertEquals(2, loadCalls.size)

        // Lookups return each package's exact model and distinct physical keys (used by draw/velocity/faceMesh).
        assertSame(modelA, renderGraph.modelCache.getOrLoad(fileA))
        assertSame(modelB, renderGraph.modelCache.getOrLoad(fileB))
        assertNotEquals(GlbModelCache.keyFor(fileA), GlbModelCache.keyFor(fileB))
    }

    @Test
    fun failedOrEmptyModelLoadIsRejectedAndBlocksPlanActivation() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val textureCache = TextureCache(resourceOwner = renderGraph.resourceOwner)
        val preloader = PackagePreloader(PackageInstaller(context))

        val (dirA, planA, fileA) = buildModelXfilter4Package("pkg_good", "prop", minimalGlbBytes("good"))
        val (dirB, planB, fileB) = buildModelXfilter4Package("pkg_bad_empty", "prop", minimalGlbBytes("empty_payload"))
        val (dirC, planC, fileC) = buildModelXfilter4Package("pkg_bad_null", "prop", minimalGlbBytes("null_payload_longer"))

        val modelA = fakeModel(vao = 31, vbo = 32, ibo = 33, tex = 34)
        val emptyModel = GlbLoader.GlbModel(emptyList(), emptyList(), emptyList(), listOf(99))
        renderGraph.setModelLoaderForTest { file ->
            when (file.canonicalPath) {
                fileA.canonicalPath -> modelA
                fileB.canonicalPath -> emptyModel // empty meshes -> unusable
                fileC.canonicalPath -> null       // parse failure -> unusable
                else -> null
            }
        }

        // 1. Activate valid package A first.
        val prepARes = preloader.preparePlanActivation("pkg_good", dirA, planA, textureCache)
        assertTrue("Expected Prepared for pkg_good, got $prepARes", prepARes is PlanPreparationResult.Prepared)
        val prepA = prepARes as PlanPreparationResult.Prepared
        preloader.stepGlUploads(renderGraph, textureCache, maxUploadsPerFrame = 4)
        val actA = preloader.activatePreparedPlan(prepA.ticket.activationGeneration, null, textureCache)
        assertTrue("Valid model package must activate: $actA", actA is PlanActivationResult.Activated)
        val activeEffectA = (actA as PlanActivationResult.Activated).activeEffect
        assertTrue(renderGraph.isModelResourceLoaded(fileA.absolutePath))

        // 2. Empty model package B sharing local id "prop" must fail upload and roll back to A.
        val prepB = preloader.preparePlanActivation("pkg_bad_empty", dirB, planB, textureCache) as PlanPreparationResult.Prepared
        preloader.stepGlUploads(renderGraph, textureCache, maxUploadsPerFrame = 4)
        assertFalse("Empty model must never report ready", renderGraph.isModelResourceLoaded(fileB.absolutePath))
        val actB = preloader.activatePreparedPlan(prepB.ticket.activationGeneration, activeEffectA, textureCache)
        assertTrue("Empty model upload must roll back: $actB", actB is PlanActivationResult.RolledBack)
        assertSame(activeEffectA, (actB as PlanActivationResult.RolledBack).preservedEffect)

        // 3. Null-returning model package C sharing local id "prop" must also fail and roll back to A.
        val prepC = preloader.preparePlanActivation("pkg_bad_null", dirC, planC, textureCache) as PlanPreparationResult.Prepared
        preloader.stepGlUploads(renderGraph, textureCache, maxUploadsPerFrame = 4)
        assertFalse("Failed model must never report ready", renderGraph.isModelResourceLoaded(fileC.absolutePath))
        val actC = preloader.activatePreparedPlan(prepC.ticket.activationGeneration, activeEffectA, textureCache)
        assertTrue("Failed model upload must roll back: $actC", actC is PlanActivationResult.RolledBack)
        assertSame(activeEffectA, (actC as PlanActivationResult.RolledBack).preservedEffect)

        // 4. Lazy getOrLoad must not cache broken models either, and only A stays resident.
        assertNull(renderGraph.modelCache.getOrLoad(fileB))
        assertNull(renderGraph.modelCache.getOrLoad(fileC))
        assertEquals(1, renderGraph.getLoadedModelCount())
        assertSame(modelA, renderGraph.modelCache.getOrLoad(fileA))
    }

    @Test
    fun contextRecreationInvalidatesOldGenerationAndReloadsCorrectModel() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val fileA = writeFakeGlb("ctx_a", "ctx_a_bytes".toByteArray())
        var loadGen = 0
        renderGraph.setModelLoaderForTest {
            loadGen++
            fakeModel(vao = 100 + loadGen, vbo = 200 + loadGen, ibo = 300 + loadGen, tex = 400 + loadGen)
        }

        assertTrue(renderGraph.preloadModelOnGlThread("prop", fileA))
        val firstModel = renderGraph.modelCache.getOrLoad(fileA)
        assertNotNull(firstModel)
        assertTrue(renderGraph.isModelResourceLoaded(fileA.absolutePath))

        // Simulate EGL context loss + generation bump (no GL deletes issued for dead handles).
        val pendingTexBefore = renderGraph.resourceOwner.getPendingTextureDeletionCount()
        renderGraph.markSurfaceLost()
        renderGraph.resourceOwner.onContextLost()
        assertFalse(
            "Model from dead EGL generation must not report loaded",
            renderGraph.isModelResourceLoaded(fileA.absolutePath)
        )
        assertEquals(0, renderGraph.getLoadedModelCount())
        assertEquals(
            "Context loss must drop dead handles without queueing glDelete",
            pendingTexBefore,
            renderGraph.resourceOwner.getPendingTextureDeletionCount()
        )

        // Reload on the new context generation produces a fresh model instance.
        assertTrue(renderGraph.preloadModelOnGlThread("prop", fileA))
        val restoredModel = renderGraph.modelCache.getOrLoad(fileA)
        assertNotNull(restoredModel)
        assertNotEquals(firstModel, restoredModel)
        assertTrue(renderGraph.isModelResourceLoaded(fileA.absolutePath))
    }

    @Test
    fun leasesAndInFlightFrameProtectModelsFromEvictionUntilReleased() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val fileA = writeFakeGlb("lease_a", "lease_a_bytes".toByteArray())
        val fileB = writeFakeGlb("lease_b", "lease_b_bytes".toByteArray())
        val modelA = fakeModel(vao = 51, vbo = 52, ibo = 53, tex = 54)
        val modelB = fakeModel(vao = 61, vbo = 62, ibo = 63, tex = 64)

        renderGraph.setModelLoaderForTest { file ->
            when (file.canonicalPath) {
                fileA.canonicalPath -> modelA
                fileB.canonicalPath -> modelB
                else -> null
            }
        }

        // Load A and lease it for an active recording/capture.
        renderGraph.modelCache.beginFrame()
        assertTrue(renderGraph.preloadModelOnGlThread("prop", fileA))
        val captureLeaseOwner = Any()
        renderGraph.modelCache.setLease(captureLeaseOwner, listOf(fileA))

        // Advance frames so A is no longer in-flight, then request eviction while leased.
        renderGraph.modelCache.beginFrame()
        renderGraph.modelCache.beginFrame()
        val evictedWhileLeased = renderGraph.evictModelResources(listOf(fileA.absolutePath))
        assertEquals("Leased model must not be evicted", 0, evictedWhileLeased)
        assertTrue(renderGraph.isModelResourceLoaded(fileA.absolutePath))
        assertTrue(renderGraph.modelCache.hasPendingEviction(fileA))
        assertEquals(0, renderGraph.resourceOwner.getPendingTextureDeletionCount())

        // Releasing the lease allows the next frame boundary to evict A and queue its GL handles.
        renderGraph.modelCache.releaseLease(captureLeaseOwner)
        renderGraph.modelCache.beginFrame()
        assertFalse(renderGraph.isModelResourceLoaded(fileA.absolutePath))
        assertFalse(renderGraph.modelCache.hasPendingEviction(fileA))
        assertTrue(
            "Evicted model must queue texture deletion on GlResourceOwner",
            renderGraph.resourceOwner.getPendingTextureDeletionCount() >= 1
        )
        assertTrue(
            "Evicted model must queue buffer deletions on GlResourceOwner",
            renderGraph.resourceOwner.getPendingBufferDeletionCount() >= 2
        )

        // In-flight frame protection: model B used on current frame cannot be evicted immediately.
        renderGraph.modelCache.beginFrame()
        assertNotNull(renderGraph.modelCache.getOrLoad(fileB))
        assertEquals(0, renderGraph.evictModelResources(listOf(fileB.absolutePath)))
        assertTrue(renderGraph.isModelResourceLoaded(fileB.absolutePath))
        renderGraph.modelCache.beginFrame()
        renderGraph.modelCache.beginFrame()
        assertFalse("Pending eviction drains once model is no longer in-flight", renderGraph.isModelResourceLoaded(fileB.absolutePath))
    }

    @Test
    fun switchABARetiresPreviousPlanModelAndRestoresCorrectModelOnReturn() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val textureCache = TextureCache(resourceOwner = renderGraph.resourceOwner)
        val preloader = PackagePreloader(PackageInstaller(context))

        val (dirA, planA, fileA) = buildModelXfilter4Package("pkg_switch_a", "flower_asset", minimalGlbBytes("model_a"))
        val (dirB, planB, fileB) = buildModelXfilter4Package("pkg_switch_b", "flower_asset", minimalGlbBytes("model_b_longer"))
        val modelA = fakeModel(vao = 71, vbo = 72, ibo = 73, tex = 74)
        val modelB = fakeModel(vao = 81, vbo = 82, ibo = 83, tex = 84)

        renderGraph.setModelLoaderForTest { file ->
            when (file.canonicalPath) {
                fileA.canonicalPath -> modelA
                fileB.canonicalPath -> modelB
                else -> null
            }
        }

        // A -> activate
        val prepARes = preloader.preparePlanActivation("pkg_switch_a", dirA, planA, textureCache)
        assertTrue("Expected Prepared for pkg_switch_a, got $prepARes", prepARes is PlanPreparationResult.Prepared)
        val prepA = prepARes as PlanPreparationResult.Prepared
        preloader.stepGlUploads(renderGraph, textureCache, maxUploadsPerFrame = 4)
        val actA = preloader.activatePreparedPlan(prepA.ticket.activationGeneration, null, textureCache) as PlanActivationResult.Activated
        assertSame(modelA, renderGraph.modelCache.getOrLoad(fileA))

        // Advance frames past A's recency window, then switch A -> B (same local id "flower_asset").
        renderGraph.modelCache.beginFrame()
        renderGraph.modelCache.beginFrame()
        val prepB = preloader.preparePlanActivation("pkg_switch_b", dirB, planB, textureCache) as PlanPreparationResult.Prepared
        preloader.stepGlUploads(renderGraph, textureCache, maxUploadsPerFrame = 4)
        val actB = preloader.activatePreparedPlan(prepB.ticket.activationGeneration, actA.activeEffect, textureCache) as PlanActivationResult.Activated
        assertSame(modelB, renderGraph.modelCache.getOrLoad(fileB))

        // Next GL step drains pending eviction for A's retired model while keeping B resident.
        renderGraph.modelCache.beginFrame()
        renderGraph.modelCache.beginFrame()
        preloader.stepGlUploads(renderGraph, textureCache, maxUploadsPerFrame = 4)
        assertFalse("Retired model A must be evicted after replacement commit", renderGraph.isModelResourceLoaded(fileA.absolutePath))
        assertTrue("Active model B must stay resident", renderGraph.isModelResourceLoaded(fileB.absolutePath))

        // Switch B -> A: A reloads cleanly and returns modelA (never modelB).
        val prepA2 = preloader.preparePlanActivation("pkg_switch_a", dirA, planA, textureCache) as PlanPreparationResult.Prepared
        preloader.stepGlUploads(renderGraph, textureCache, maxUploadsPerFrame = 4)
        val actA2 = preloader.activatePreparedPlan(prepA2.ticket.activationGeneration, actB.activeEffect, textureCache)
        assertTrue(actA2 is PlanActivationResult.Activated)
        assertSame(modelA, renderGraph.modelCache.getOrLoad(fileA))
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun minimalGlbBytes(tag: String): ByteArray {
        val rawJson = """{"asset":{"version":"2.0","generator":"$tag"}}""".toByteArray(Charsets.UTF_8)
        val pad = (4 - (rawJson.size % 4)) % 4
        val chunkLen = rawJson.size + pad
        val totalLen = 12 + 8 + chunkLen
        val buf = java.nio.ByteBuffer.allocate(totalLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0x46546C67) // "glTF"
        buf.putInt(2)          // version 2
        buf.putInt(totalLen)
        buf.putInt(chunkLen)
        buf.putInt(0x4E4F534A) // "JSON"
        buf.put(rawJson)
        repeat(pad) { buf.put(0x20.toByte()) }
        return buf.array()
    }

    private fun writeFakeGlb(name: String, bytes: ByteArray): File {
        val dir = tempFolder.newFolder(name)
        val file = File(dir, "model.glb")
        file.writeBytes(bytes)
        return file
    }

    private fun fakeModel(vao: Int, vbo: Int, ibo: Int, tex: Int): GlbLoader.GlbModel {
        val mesh = GlbLoader.GlbMesh(
            vao = vao,
            vbo = vbo,
            ibo = ibo,
            indexCount = 3,
            materialIndex = 0,
            hasNormals = true,
            hasTexCoords = true
        )
        return GlbLoader.GlbModel(
            meshes = listOf(mesh),
            nodes = emptyList(),
            animations = emptyList(),
            textures = listOf(tex)
        )
    }

    private fun buildModelXfilter4Package(
        packageId: String,
        localAssetId: String,
        glbBytes: ByteArray
    ): Triple<File, ExecutionPlan, File> {
        val dir = tempFolder.newFolder(packageId)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        val glbFile = File(assetsDir, "$localAssetId.glb").apply { writeBytes(glbBytes) }
        val sha = sha256Hex(glbBytes)

        val manifest = JSONObject().apply {
            put("schema", "xfilter/4")
            put("id", packageId)
            put("name", packageId)
            put("version", "1.0.0")
            put("requires", JSONObject().apply {
                put("runtime", 3)
                put("features", JSONArray().put("runtime@3").put("node.model@1"))
                put("faces", 1)
            })
            put("assets", JSONArray().put(JSONObject().apply {
                put("id", localAssetId)
                put("type", "model")
                put("path", "assets/$localAssetId.glb")
                put("bytes", glbBytes.size)
                put("sha256", sha)
            }))
            put("nodes", JSONArray().put(JSONObject().apply {
                put("id", "prop_node")
                put("type", "model")
                put("anchor", "eyes_center")
                put("asset", localAssetId)
                put("renderOrder", 10)
            }))
            put("budgets", JSONObject().apply {
                put("maxNodes", 4)
                put("maxBehaviors", 1)
                put("maxPackageBytes", 65536)
                put("maxTextureDim", 512)
                put("maxTriangles", 1000)
            })
            put("visualContract", JSONObject().apply {
                put("requiredEffects", JSONArray().put(JSONObject().apply {
                    put("id", "prop_effect")
                    put("nodes", JSONArray().put("prop_node"))
                    put("assets", JSONArray().put(localAssetId))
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
                put("assets", JSONArray().put(localAssetId))
                put("execution", JSONObject().put("prop_effect", "node.model@1"))
                put("capabilityRequirements", JSONArray())
            }))
        }
        File(dir, "manifest.json").writeText(manifest.toString(2))
        val compiled = Compiler.compile(manifest, dir)
        val snapshot = DeviceCapabilitySnapshot.unknown(
            capturedAtMs = 1L,
            compatibilityKeys = CapabilityCompatibilityKeys(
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
        )
        val resolution = ExecutionPlanResolver.resolve(
            packageId = packageId,
            packageVersion = "1.0.0",
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = snapshot,
            options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        )
        val plan = (resolution as PlanResolution.Selected).plan
        return Triple(dir, plan, glbFile)
    }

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
