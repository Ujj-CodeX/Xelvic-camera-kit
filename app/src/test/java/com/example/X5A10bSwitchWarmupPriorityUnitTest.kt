package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.pkg.PackagePreloader
import com.example.engine.pkg.PlanActivationResult
import com.example.engine.pkg.PlanActivationState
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

/**
 * Focused regression tests for XACA A10-B:
 * - Switching to a pending XACA filter while the old active filter is still in warm-up;
 * - Pending XACA activation upload priority over neighbor staged textures and legacy tasks;
 * - Rapid A -> B -> C selection discarding stale generations without wasting upload budget;
 * - Generation/context-aware XACA warm-up readiness (ending warm-up on genuine readiness,
 *   never faking readiness after EGL context loss, and preserving legacy WS-7 warm-up).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5A10bSwitchWarmupPriorityUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private val modelRegistry = HashMap<String, GlbLoader.GlbModel>()
    private var nextHandleBase = 100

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
        modelRegistry.clear()
    }

    @Test
    fun switchingDuringOldActiveFilterWarmupPrioritizesPendingXacaWithoutRestart() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val repo = configuredRepository(renderGraph)
        val governor = PerformanceGovernor()
        val legacyA = bundledPackageDir("ref_face_image_parity")
        val xacaB = installSpriteXacaPackage(repo, "a10b_xaca_b")

        // Preload legacy filter A with a pending legacy GPU upload and keep it in warm-up.
        val preloadA = repo.preloader.preloadSync(
            "ref_face_image_parity",
            legacyA,
            renderGraph.textures,
            tierMaxTextureSize = 512
        )
        assertTrue(preloadA is PackagePreloader.PreloadResult.Success)
        governor.warmupResourceReady = {
            repo.preloader.isWarmupReady("ref_face_image_parity", renderGraph.resourceOwner.contextGeneration)
        }
        val nowMs = 5_000L
        governor.startWarmup(nowMs, reason = "filterSwitch:ref_face_image_parity")
        assertTrue("Old legacy filter A should be in warm-up", governor.isInWarmup(nowMs + 100L))

        // While A is actively in warm-up, select XACA package B.
        val switchB = repo.selectFilter(xacaB.id)
        assertTrue("Expected Preparing for B, got $switchB", switchB is PackagePreloader.SwitchResult.Preparing)
        val prepB = switchB as PackagePreloader.SwitchResult.Preparing
        assertEquals(
            PlanActivationState.AWAITING_GPU_UPLOAD,
            repo.preloader.getActivationTicket(prepB.activationGeneration)?.state
        )

        // Frame passes old active filter A as prioritizePackageId (the exact A10-B starvation case).
        // Pending XACA B MUST preempt A's warm-up instead of returning 0 work for 3 seconds.
        val uploaded = repo.preloader.stepGlUploads(
            renderGraph = renderGraph,
            textureCache = renderGraph.textures,
            maxUploadsPerFrame = 1,
            prioritizePackageId = "ref_face_image_parity"
        )
        assertEquals("Pending XACA B must upload immediately during A's warm-up", 1, uploaded)
        assertNotNull(
            "B's texture must be uploaded on the very next frame",
            renderGraph.textures.getEntryForPath(xacaB.texFile.absolutePath)
        )
        assertFalse(
            "Old active filter A must not steal the upload frame from pending XACA B",
            repo.preloader.isPackageGpuValidForGeneration(
                "ref_face_image_parity",
                renderGraph.resourceOwner.contextGeneration
            )
        )

        // Commit via repository (and verify zero camera/tracker restart semantics on the plan commit).
        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        assertEquals(xacaB.id, repo.activeEffect.value?.packageId)
        assertNotNull("Active snapshot must carry committed ExecutionPlan", repo.activeSnapshot.value.executionPlan)
        assertNull("Pending filter id must clear after commit", repo.pendingPlanFilterId.value)
        assertEquals(
            PlanActivationState.ACTIVATED,
            repo.preloader.getActivationTicket(prepB.activationGeneration)?.state
        )
        assertTrue(
            "Newly activated XACA B must immediately report warm-up ready on its ready context generation",
            repo.preloader.isWarmupReady(xacaB.id, renderGraph.resourceOwner.contextGeneration)
        )

        // Also verify direct activatePreparedPlan preserves cameraRestarted=false, trackerRestarted=false.
        val directResult = repo.preloader.activatePreparedPlan(
            activationGeneration = prepB.activationGeneration,
            currentActive = repo.activeEffect.value,
            currentContextGeneration = renderGraph.resourceOwner.contextGeneration,
            textureCache = renderGraph.textures
        )
        assertTrue(directResult is PlanActivationResult.Activated)
        val activated = directResult as PlanActivationResult.Activated
        assertFalse("Switching must never restart camera", activated.cameraRestarted)
        assertFalse("Switching must never restart tracker", activated.trackerRestarted)
        repo.preloader.shutdown()
    }

    @Test
    fun pendingXacaUploadPreemptsNeighborStagedTexturesAndLegacyPreloadQueue() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val repo = configuredRepository(renderGraph)
        val neighbor1 = bundledPackageDir("ref_sticker_2d")
        val neighbor2 = bundledPackageDir("ref_face_image_parity")
        val xacaSelected = installModelAndTextureXacaPackage(repo, "a10b_selected_xaca")

        // Stage two neighbor packages into both TextureCache's FIFO staged queue and pendingGpuTasks.
        assertTrue(
            repo.preloader.preloadSync("ref_sticker_2d", neighbor1, renderGraph.textures, 512)
                is PackagePreloader.PreloadResult.Success
        )
        assertTrue(
            repo.preloader.preloadSync("ref_face_image_parity", neighbor2, renderGraph.textures, 512)
                is PackagePreloader.PreloadResult.Success
        )
        val neighborStagedBefore = renderGraph.textures.pendingUploadCount()
        assertEquals("Expected 2 neighbor textures staged", 2, neighborStagedBefore)

        // Select XACA package (requires 1 model + 1 texture = 2 uploads).
        val res = repo.selectFilter(xacaSelected.id)
        assertTrue(res is PackagePreloader.SwitchResult.Preparing)

        // Step with prioritizePackageId = null and budget = 1: normally TextureCache FIFO would
        // drain neighbor textures first; A10-B must upload ONLY the pending XACA plan first.
        assertEquals(
            1,
            repo.preloader.stepGlUploads(
                renderGraph,
                renderGraph.textures,
                maxUploadsPerFrame = 1,
                prioritizePackageId = null
            )
        )
        assertEquals(
            "Neighbor staged textures must wait while XACA activation uploads",
            neighborStagedBefore,
            renderGraph.textures.pendingUploadCount()
        )
        assertFalse(
            repo.preloader.isPackageGpuValidForGeneration(
                "ref_sticker_2d",
                renderGraph.resourceOwner.contextGeneration
            )
        )

        assertEquals(
            1,
            repo.preloader.stepGlUploads(
                renderGraph,
                renderGraph.textures,
                maxUploadsPerFrame = 1,
                prioritizePackageId = null
            )
        )
        assertEquals(
            "Neighbor staged textures must still stay off XACA's final switch upload frame",
            neighborStagedBefore,
            renderGraph.textures.pendingUploadCount()
        )
        assertNotNull(renderGraph.textures.getEntryForPath(xacaSelected.texFile.absolutePath))
        assertTrue(renderGraph.isModelResourceLoaded(xacaSelected.glbFile.absolutePath))

        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        assertEquals(xacaSelected.id, repo.activeEffect.value?.packageId)
        assertNotNull(repo.activeSnapshot.value.executionPlan)

        // Once the pending XACA activation is done, normal FIFO neighbor draining resumes cleanly.
        assertEquals(
            1,
            repo.preloader.stepGlUploads(
                renderGraph,
                renderGraph.textures,
                maxUploadsPerFrame = 1,
                prioritizePackageId = null
            )
        )
        assertEquals(
            "Neighbor staged uploads must resume after XACA activation completes",
            neighborStagedBefore - 1,
            renderGraph.textures.pendingUploadCount()
        )
        repo.preloader.shutdown()
    }

    @Test
    fun rapidABCSwitchingDiscardsStaleGenerationsAndUploadsOnlyLatestC() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val repo = configuredRepository(renderGraph)
        val pkgA = installSpriteXacaPackage(repo, "a10b_rapid_a")
        val pkgB = installSpriteXacaPackage(repo, "a10b_rapid_b")
        val pkgC = installSpriteXacaPackage(repo, "a10b_rapid_c")

        val prepA = repo.selectFilter(pkgA.id) as PackagePreloader.SwitchResult.Preparing
        val prepB = repo.selectFilter(pkgB.id) as PackagePreloader.SwitchResult.Preparing
        val prepC = repo.selectFilter(pkgC.id) as PackagePreloader.SwitchResult.Preparing

        val stateA = repo.preloader.getActivationTicket(prepA.activationGeneration)?.state
        val stateB = repo.preloader.getActivationTicket(prepB.activationGeneration)?.state
        assertTrue(
            "Stale A must be cancelled/superseded, got $stateA",
            stateA == PlanActivationState.SUPERSEDED || stateA == PlanActivationState.FAILED
        )
        assertTrue(
            "Stale B must be cancelled/superseded, got $stateB",
            stateB == PlanActivationState.SUPERSEDED || stateB == PlanActivationState.FAILED
        )
        assertEquals(
            PlanActivationState.AWAITING_GPU_UPLOAD,
            repo.preloader.getActivationTicket(prepC.activationGeneration)?.state
        )

        // Single budget=1 GL step must upload ONLY C (zero budget spent on stale A or B),
        // even when prioritizePackageId still points at old pkgA.
        val done = repo.preloader.stepGlUploads(
            renderGraph = renderGraph,
            textureCache = renderGraph.textures,
            maxUploadsPerFrame = 1,
            prioritizePackageId = pkgA.id
        )
        assertEquals(1, done)
        assertNull("Stale A texture must never upload", renderGraph.textures.getEntryForPath(pkgA.texFile.absolutePath))
        assertNull("Stale B texture must never upload", renderGraph.textures.getEntryForPath(pkgB.texFile.absolutePath))
        assertNotNull("Latest C texture must upload immediately", renderGraph.textures.getEntryForPath(pkgC.texFile.absolutePath))

        repo.onPreloadFrameStepped(renderGraph.resourceOwner.contextGeneration)
        assertEquals(pkgC.id, repo.activeEffect.value?.packageId)
        assertNotNull(repo.activeSnapshot.value.executionPlan)
        assertEquals(
            PlanActivationState.ACTIVATED,
            repo.preloader.getActivationTicket(prepC.activationGeneration)?.state
        )
        assertFalse(repo.preloader.isWarmupReady(pkgA.id, renderGraph.resourceOwner.contextGeneration))
        assertFalse(repo.preloader.isWarmupReady(pkgB.id, renderGraph.resourceOwner.contextGeneration))
        assertTrue(repo.preloader.isWarmupReady(pkgC.id, renderGraph.resourceOwner.contextGeneration))
        repo.preloader.shutdown()
    }

    @Test
    fun staleContextGenerationRejectedAndXacaWarmupReadinessIsContextScopedWithoutFaking() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val repo = configuredRepository(renderGraph)
        val governor = PerformanceGovernor()
        val pkgX = installSpriteXacaPackage(repo, "a10b_ctx_x")
        val pkgY = installSpriteXacaPackage(repo, "a10b_ctx_y")

        val initialGen = renderGraph.resourceOwner.contextGeneration
        governor.warmupResourceReady = {
            val activeId = repo.activeEffect.value?.packageId
            if (activeId == null) {
                true
            } else {
                repo.preloader.isWarmupReady(activeId, renderGraph.resourceOwner.contextGeneration)
            }
        }

        // Before activation/upload, X is NOT warm-up ready.
        val prepX = repo.selectFilter(pkgX.id) as PackagePreloader.SwitchResult.Preparing
        assertFalse(repo.preloader.isWarmupReady(pkgX.id, initialGen))
        assertEquals(
            PlanActivationState.AWAITING_GPU_UPLOAD,
            repo.preloader.getActivationTicket(prepX.activationGeneration)?.state
        )

        // Upload & commit X on initialGen.
        assertEquals(1, repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 1))
        repo.onPreloadFrameStepped(initialGen)
        assertEquals(pkgX.id, repo.activeEffect.value?.packageId)

        // Governor warm-up ends immediately because XACA X is genuinely ready on initialGen.
        val t0 = 10_000L
        governor.startWarmup(t0, reason = "filterSwitch:${pkgX.id}")
        assertTrue(repo.preloader.isWarmupReady(pkgX.id, initialGen))
        assertFalse(
            "Genuinely GPU-ready XACA plan must end warm-up immediately instead of stalling 3s",
            governor.isInWarmup(t0 + 10L)
        )

        // Prepare Y on initialGen, then lose EGL context before Y's upload runs -> Y must be
        // rejected as FAILED (stale context generation), never uploaded or falsely marked ready.
        val prepY = repo.selectFilter(pkgY.id) as PackagePreloader.SwitchResult.Preparing
        renderGraph.resourceOwner.onContextLost()
        val lostGen = renderGraph.resourceOwner.contextGeneration
        assertTrue("Context generation must advance on context loss", lostGen > initialGen)

        // Active X must immediately stop reporting warm-up ready on lostGen (no faking!).
        assertFalse(
            "Active XACA plan must NOT fake warm-up readiness after EGL context loss",
            repo.preloader.isWarmupReady(pkgX.id, lostGen)
        )
        assertTrue(
            "Governor must treat active XACA plan as not warm-up ready after context loss",
            governor.isInWarmup(t0 + 20L)
        )

        // Stepping uploads on lostGen fails stale Y and warms shaders, yet X MUST remain NOT ready
        // because X's GPU assets have not been restored on lostGen yet.
        assertEquals(0, repo.preloader.stepGlUploads(renderGraph, renderGraph.textures, maxUploadsPerFrame = 1))
        assertEquals(
            PlanActivationState.FAILED,
            repo.preloader.getActivationTicket(prepY.activationGeneration)?.state
        )
        assertNull("Stale-context Y texture must never upload", renderGraph.textures.getEntryForPath(pkgY.texFile.absolutePath))
        assertFalse(
            "Warming shaders alone must never fake XACA readiness without restored assets",
            repo.preloader.isWarmupReady(pkgX.id, lostGen)
        )
        assertFalse(
            "syncActivePlanReadinessAfterContextRestore must reject unrestored RenderGraph",
            repo.preloader.syncActivePlanReadinessAfterContextRestore(renderGraph)
        )

        // Simulate genuine RenderGraph context restoration of active X on new context.
        renderGraph.onContextRecreated(repo.activeEffect.value, tierMaxTexSize = 512)
        val restoredGen = renderGraph.resourceOwner.contextGeneration
        assertTrue(
            "Genuine context restoration of active XACA closure must validate true",
            repo.preloader.syncActivePlanReadinessAfterContextRestore(renderGraph)
        )
        assertTrue(
            "After genuine restoration, XACA readiness must match restoredGen only",
            repo.preloader.isWarmupReady(pkgX.id, restoredGen)
        )
        assertFalse(repo.preloader.isWarmupReady(pkgX.id, restoredGen + 1))
        assertFalse("Warm-up ends again once genuine restore completes", governor.isInWarmup(t0 + 30L))
        repo.preloader.shutdown()
    }

    @Test
    fun legacyWarmupSafeguardsRemainPreservedWhenNoPendingXacaActivationExists() {
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val preloader = PackagePreloader()
        val selected = "ref_face_image_parity"
        val neighbor = "ref_sticker_2d"

        assertTrue(
            preloader.preloadSync(selected, bundledPackageDir(selected), renderGraph.textures, 512)
                is PackagePreloader.PreloadResult.Success
        )
        assertTrue(
            preloader.preloadSync(neighbor, bundledPackageDir(neighbor), renderGraph.textures, 512)
                is PackagePreloader.PreloadResult.Success
        )
        val gen = renderGraph.resourceOwner.contextGeneration
        assertFalse(preloader.isWarmupReady(selected, gen))

        // With no pending XACA plan, legacy prioritizePackageId still prioritizes selected and holds neighbor.
        assertEquals(
            1,
            preloader.stepGlUploads(
                renderGraph,
                renderGraph.textures,
                maxUploadsPerFrame = 1,
                prioritizePackageId = selected
            )
        )
        assertTrue(preloader.isWarmupReady(selected, gen))
        assertFalse(preloader.isWarmupReady(neighbor, gen))
        assertFalse(preloader.isWarmupReady(selected, gen + 1))
        assertEquals("Neighbor staged upload must stay queued during legacy warm-up", 1, renderGraph.textures.pendingUploadCount())
        preloader.shutdown()
    }

    private data class TestSpritePkg(val id: String, val dir: File, val texFile: File)
    private data class TestModelPkg(val id: String, val dir: File, val glbFile: File, val texFile: File)

    private fun configuredRepository(renderGraph: RenderGraph): FilterRepository {
        renderGraph.setModelLoaderForTest { file -> modelRegistry[file.canonicalPath] }
        val repo = FilterRepository(context)
        repo.planResolverOptions = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        repo.capabilitySnapshotProvider = { DeviceCapabilitySnapshot.unknown(compatKeys()) }
        repo.textureCacheProvider = { renderGraph.textures }
        repo.planTextureMaxSizeOverride = { 512 }
        return repo
    }

    private fun installSpriteXacaPackage(repo: FilterRepository, id: String): TestSpritePkg {
        val dir = tempFolder.newFolder(id)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        val texFile = File(assetsDir, "sprite.png").apply { writeBytes(realPng) }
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
            put("assets", JSONArray().put(JSONObject().apply {
                put("id", "sprite_tex")
                put("type", "image")
                put("path", "assets/sprite.png")
                put("bytes", realPng.size)
                put("sha256", sha256Hex(realPng))
            }))
            put("materials", JSONObject().put("mat_sprite", JSONObject().apply {
                put("template", "unlit@1")
                put("params", JSONObject().put("map", "sprite_tex"))
                put("blend", "alpha")
            }))
            put("nodes", JSONArray().put(JSONObject().apply {
                put("id", "sprite_node")
                put("type", "sprite")
                put("anchor", "cheek_left")
                put("material", "mat_sprite")
                put("asset", "sprite_tex")
                put("renderOrder", 10)
            }))
            put("budgets", JSONObject().apply {
                put("maxNodes", 4)
                put("maxBehaviors", 1)
                put("maxPackageBytes", 1048576)
                put("maxTextureDim", 1024)
                put("maxTriangles", 100)
            })
            put("visualContract", JSONObject().apply {
                put("requiredEffects", JSONArray().put(JSONObject().apply {
                    put("id", "sprite_effect")
                    put("nodes", JSONArray().put("sprite_node"))
                    put("materials", JSONArray().put("mat_sprite"))
                    put("assets", JSONArray().put("sprite_tex"))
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
                put("assets", JSONArray().put("sprite_tex"))
                put("execution", JSONObject().put("sprite_effect", "node.sprite@1+material.unlit@1"))
            }))
        }
        File(dir, "manifest.json").writeText(manifest.toString(2))
        assertNotNull(repo.registerInstalledPackageForTest(dir))
        return TestSpritePkg(id, dir, texFile)
    }

    private fun installModelAndTextureXacaPackage(
        repo: FilterRepository,
        id: String
    ): TestModelPkg {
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
        return TestModelPkg(id, dir, glbFile, texFile)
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
