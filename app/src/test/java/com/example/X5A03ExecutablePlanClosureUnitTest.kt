package com.example

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.CapabilityReading
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlan
import com.example.engine.capability.ExecutionPlanBinder
import com.example.engine.capability.ExecutionPlanBindingResult
import com.example.engine.capability.ExecutionPlanResolver
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.PlanResolution
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.capability.VariantResourceEvidence
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.photo.OffscreenRenderer
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageInstaller
import com.example.engine.pkg.PackagePreloader
import com.example.engine.pkg.PlanActivationResult
import com.example.engine.pkg.PlanPreparationResult
import com.example.engine.render.GlbLoader
import com.example.engine.render.RenderGraph
import com.example.engine.render.TextureCache
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Focused regression tests for XACA A03:
 * - ExecutionPlan.execution and selected resource closure are authoritative for actual rendering
 *   (node assets, material templates, post effects), not merely initial preload;
 * - Two distinct variants produce different upload sets and different actual draw bindings;
 * - Unselected assets never reload during EGL context recovery, multi-face instancing, or still photo;
 * - Unsupported execution mappings and undeclared/unselected resource references fail closed before activation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5A03ExecutablePlanClosureUnitTest {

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
    fun twoDistinctVariantsBindDifferentUploadSetsAndActualDrawBindings() {
        val pkg = buildTwoVariantPackage("multi_variant_pkg")
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val textureCache = renderGraph.textures
        val preloader = PackagePreloader(PackageInstaller(context))

        val hdModel = fakeModel(vao = 11, vbo = 12, ibo = 13, tex = 14)
        val liteModel = fakeModel(vao = 21, vbo = 22, ibo = 23, tex = 24)
        val loadedPaths = ArrayList<String>()
        renderGraph.setModelLoaderForTest { file ->
            loadedPaths.add(file.canonicalPath)
            when (file.canonicalPath) {
                pkg.hdGlb.canonicalPath -> hdModel
                pkg.liteGlb.canonicalPath -> liteModel
                else -> null
            }
        }

        // 1. Activate universal variant (prop_hd + pbr@1 + albedo_hd + normal_hd + bilateral)
        val prepUniv = preloader.preparePlanActivation(
            pkg.packageId, pkg.dir, pkg.universalPlan, textureCache
        ) as PlanPreparationResult.Prepared
        assertEquals(
            listOf("albedo_hd", "normal_hd", "prop_hd"),
            prepUniv.ticket.requiredAssetIds
        )
        preloader.stepGlUploads(renderGraph, textureCache, maxUploadsPerFrame = 8)
        val actUniv = preloader.activatePreparedPlan(
            prepUniv.ticket.activationGeneration, null, textureCache
        ) as PlanActivationResult.Activated
        val univEffect = actUniv.activeEffect

        // Verify bound draw metadata on CompiledEffect AND actual RenderGraph draw execution.
        assertEquals("universal", univEffect.executionClosure?.variantId)
        assertEquals(setOf("albedo_hd", "normal_hd", "prop_hd"), univEffect.assets.keys)
        assertEquals("prop_hd", univEffect.nodes.first { it.id == "prop_model" }.modelAssetId)
        assertEquals("pbr@1", univEffect.materials.getValue("mat_prop").template)
        assertEquals("albedo_hd", univEffect.materials.getValue("mat_prop").mapAssetId)
        assertEquals("normal_hd", univEffect.materials.getValue("mat_prop").normalMapAssetId)
        assertEquals("bilateral", univEffect.nodes.first { it.id == "skin_smooth" }.postEffect)

        val evaluator = SceneEvaluator()
        val face = visibleFaceState()
        evaluator.evaluate(univEffect, face, univEffect.propertySlots)
        renderGraph.render(univEffect, face, evaluator, viewportWidth = 360, viewportHeight = 640)

        assertEquals(pkg.universalPlan.planId, renderGraph.lastBoundExecutionPlanId)
        assertEquals("universal", renderGraph.lastBoundVariantId)
        assertEquals(listOf("prop_hd"), renderGraph.lastDrawnModelAssetIds)
        assertEquals("pbr@1", renderGraph.lastDrawnMaterialTemplates["mat_prop"])
        assertTrue(renderGraph.isModelResourceLoaded(pkg.hdGlb.absolutePath))
        assertFalse(renderGraph.isModelResourceLoaded(pkg.liteGlb.absolutePath))

        // 2. Activate lite variant (prop_lite + unlit@1 + albedo_lite + skinSoften)
        renderGraph.modelCache.beginFrame()
        renderGraph.modelCache.beginFrame()
        val prepLite = preloader.preparePlanActivation(
            pkg.packageId, pkg.dir, pkg.litePlan, textureCache
        ) as PlanPreparationResult.Prepared
        assertEquals(
            "Lite variant must only upload prop_lite + albedo_lite (no normal_hd, no prop_hd, no unused)",
            listOf("albedo_lite", "prop_lite"),
            prepLite.ticket.requiredAssetIds
        )
        preloader.stepGlUploads(renderGraph, textureCache, maxUploadsPerFrame = 8)
        val actLite = preloader.activatePreparedPlan(
            prepLite.ticket.activationGeneration, univEffect, textureCache
        ) as PlanActivationResult.Activated
        val liteEffect = actLite.activeEffect

        // Verify bound draw metadata actually switched implementations and pruned unused PBR maps.
        assertEquals("lite", liteEffect.executionClosure?.variantId)
        assertEquals(setOf("albedo_lite", "prop_lite"), liteEffect.assets.keys)
        assertEquals("prop_lite", liteEffect.nodes.first { it.id == "prop_model" }.modelAssetId)
        assertEquals("unlit@1", liteEffect.materials.getValue("mat_prop").template)
        assertEquals("albedo_lite", liteEffect.materials.getValue("mat_prop").mapAssetId)
        assertNull(
            "Switching material to unlit@1 must prune unused PBR normalMap from closure",
            liteEffect.materials.getValue("mat_prop").normalMapAssetId
        )
        assertEquals("skinSoften", liteEffect.nodes.first { it.id == "skin_smooth" }.postEffect)

        evaluator.evaluate(liteEffect, face, liteEffect.propertySlots)
        renderGraph.render(liteEffect, face, evaluator, viewportWidth = 360, viewportHeight = 640)

        assertEquals(pkg.litePlan.planId, renderGraph.lastBoundExecutionPlanId)
        assertEquals("lite", renderGraph.lastBoundVariantId)
        assertEquals(listOf("prop_lite"), renderGraph.lastDrawnModelAssetIds)
        assertEquals("unlit@1", renderGraph.lastDrawnMaterialTemplates["mat_prop"])
        assertTrue(renderGraph.isModelResourceLoaded(pkg.liteGlb.absolutePath))

        // Drain pending eviction for retired universal model.
        renderGraph.modelCache.beginFrame()
        renderGraph.modelCache.beginFrame()
        preloader.stepGlUploads(renderGraph, textureCache, maxUploadsPerFrame = 4)
        assertFalse("Retired universal model must be evicted", renderGraph.isModelResourceLoaded(pkg.hdGlb.absolutePath))
        preloader.shutdown()
    }

    @Test
    fun unselectedAssetsNeverReloadDuringContextRecoveryMultiFaceOrStillPhoto() {
        val pkg = buildTwoVariantPackage("closure_isolation_pkg")
        val boundLite = (ExecutionPlanBinder.bind(pkg.litePlan, pkg.compiled) as ExecutionPlanBindingResult.Bound).effect

        // 1. Multi-face instancing preserves exact bound closure and implementations.
        val face2Runtime = boundLite.newRuntimeInstance()
        assertEquals(boundLite.executionClosure, face2Runtime.executionClosure)
        assertEquals(setOf("albedo_lite", "prop_lite"), face2Runtime.assets.keys)
        assertEquals("prop_lite", face2Runtime.nodes.first { it.id == "prop_model" }.modelAssetId)
        assertEquals("unlit@1", face2Runtime.materials.getValue("mat_prop").template)
        assertEquals("skinSoften", face2Runtime.nodes.first { it.id == "skin_smooth" }.postEffect)

        // 2. EGL context loss & recovery restores ONLY lite assets; universal/unused never load.
        val renderGraph = RenderGraph().apply { resourceOwner.bindGlThread() }
        val loadedModelsOnRecovery = ArrayList<String>()
        renderGraph.setModelLoaderForTest { file ->
            loadedModelsOnRecovery.add(file.canonicalPath)
            if (file.canonicalPath == pkg.liteGlb.canonicalPath) {
                fakeModel(vao = 31, vbo = 32, ibo = 33, tex = 34)
            } else {
                error("Unselected GLB must never be loaded during context recovery: ${file.path}")
            }
        }
        renderGraph.markSurfaceLost()
        renderGraph.resourceOwner.onContextLost()
        renderGraph.restoreEffectResourcesOnGlThread(boundLite, tierMaxTexSize = 512)

        assertEquals(listOf(pkg.liteGlb.canonicalPath), loadedModelsOnRecovery)
        assertTrue(renderGraph.isModelResourceLoaded(pkg.liteGlb.absolutePath))
        assertFalse(renderGraph.isModelResourceLoaded(pkg.hdGlb.absolutePath))
        assertEquals("Only lite texture should be cached after recovery", 1, renderGraph.textures.size())

        // 3. Still photo (even if caller passes UNBOUND compiled effect with pinned lite plan!)
        // binds lite closure and never loads unselected assets on OffscreenRenderer for 2 faces.
        val offscreen = OffscreenRenderer()
        val photoLoadedModels = ArrayList<String>()
        offscreen.renderGraph.setModelLoaderForTest { file ->
            photoLoadedModels.add(file.canonicalPath)
            if (file.canonicalPath == pkg.liteGlb.canonicalPath) {
                fakeModel(vao = 41, vbo = 42, ibo = 43, tex = 44)
            } else {
                error("Unselected GLB must never load during still photo: ${file.path}")
            }
        }
        val stillPipeline = StillPipeline(
            faceProvider = null,
            offscreenRenderer = offscreen
        )
        val rawPhoto = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        val pinnedSnapshot = RuntimeExecutionSnapshot(
            filterId = pkg.packageId,
            packageId = pkg.packageId,
            effect = pkg.compiled, // intentionally unbound to test defensive photo binding
            executionPlan = pkg.litePlan,
            activationGeneration = 7L
        )
        val photoResult = stillPipeline.processStillPhoto(
            rawCaptureBitmap = rawPhoto,
            effect = pkg.compiled,
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 1f,
            forceCpuFallback = true,
            stillInferenceOverrideMulti = { bmp, rot, front, ts ->
                listOf(
                    syntheticStillSnapshot(bmp.width, bmp.height, rot, front, ts, faceIndex = 0),
                    syntheticStillSnapshot(bmp.width, bmp.height, rot, front, ts, faceIndex = 1)
                )
            },
            runtimeSnapshot = pinnedSnapshot
        )
        assertTrue(photoResult.faceDetected)
        assertEquals(pkg.litePlan.planId, photoResult.planId)
        assertEquals("lite", photoResult.variantId)
        assertEquals(1, photoResult.additionalFaceStates.size)
        assertFalse(
            "Universal GLB must never load on OffscreenRenderer",
            offscreen.renderGraph.isModelResourceLoaded(pkg.hdGlb.absolutePath)
        )
        assertTrue(
            "No unselected GLB may ever be loaded during photo",
            photoLoadedModels.all { it == pkg.liteGlb.canonicalPath }
        )
        stillPipeline.release()
    }

    @Test
    fun unsupportedMappingsAndUndeclaredOrUnselectedAssetsFailClosedBeforeActivation() {
        val pkg = buildTwoVariantPackage("reject_invalid_pkg")
        val textureCache = TextureCache()
        val preloader = PackagePreloader(PackageInstaller(context))

        // 1. Unknown/unsupported capability token
        val unknownImplPlan = pkg.universalPlan.copy(
            execution = mapOf(
                "prop_effect" to "impl_unsupported_magic",
                "skin_effect" to "post.bilateral@1"
            )
        )
        val res1 = preloader.preparePlanActivation(pkg.packageId, pkg.dir, unknownImplPlan, textureCache)
        assertTrue("Unknown mapping must fail closed: $res1", res1 is PlanPreparationResult.Failed)
        assertTrue((res1 as PlanPreparationResult.Failed).reason.contains("Unsupported execution mapping"))
        assertEquals(0, preloader.getPendingGpuUploadCount())

        // 2. Incompatible node/effect type (post effect bound to a model node)
        val wrongTypePlan = pkg.universalPlan.copy(
            execution = mapOf(
                "prop_effect" to "post.bilateral@1",
                "skin_effect" to "post.bilateral@1"
            )
        )
        val res2 = preloader.preparePlanActivation(pkg.packageId, pkg.dir, wrongTypePlan, textureCache)
        assertTrue("Incompatible node type must fail closed: $res2", res2 is PlanPreparationResult.Failed)
        assertEquals(0, preloader.getPendingGpuUploadCount())

        // 3. Undeclared asset in :asset= qualifier
        val undeclaredAssetPlan = pkg.universalPlan.copy(
            execution = mapOf(
                "prop_effect" to "node.model@1:asset=nonexistent_glb",
                "skin_effect" to "post.bilateral@1"
            )
        )
        val res3 = preloader.preparePlanActivation(pkg.packageId, pkg.dir, undeclaredAssetPlan, textureCache)
        assertTrue("Undeclared asset must fail closed: $res3", res3 is PlanPreparationResult.Failed)
        assertTrue((res3 as PlanPreparationResult.Failed).reason.contains("undeclared asset"))

        // 4. Asset declared in manifest but NOT in variant's selectedAssets
        val unselectedAssetPlan = pkg.litePlan.copy(
            execution = mapOf(
                "prop_effect" to "node.model@1:asset=prop_hd+material.unlit@1:asset=albedo_lite",
                "skin_effect" to "post.skinSoften@1"
            )
        )
        val res4 = preloader.preparePlanActivation(pkg.packageId, pkg.dir, unselectedAssetPlan, textureCache)
        assertTrue("Asset absent from variant selectedAssets must fail closed: $res4", res4 is PlanPreparationResult.Failed)
        assertTrue((res4 as PlanPreparationResult.Failed).reason.contains("not declared in variant"))

        // 5. Wrong asset type (image bound to model node)
        val wrongAssetTypePlan = pkg.litePlan.copy(
            execution = mapOf(
                "prop_effect" to "node.model@1:asset=albedo_lite",
                "skin_effect" to "post.skinSoften@1"
            )
        )
        val res5 = preloader.preparePlanActivation(pkg.packageId, pkg.dir, wrongAssetTypePlan, textureCache)
        assertTrue("Wrong asset type must fail closed: $res5", res5 is PlanPreparationResult.Failed)
        assertEquals(0, preloader.getPendingGpuUploadCount())
        preloader.shutdown()
    }

    @Test
    fun realRoseBloomXacaBindsCleanlyAndExcludesPreviewThumbFromClosure() {
        val candidates = listOf(
            File("app/src/main/assets/filters/rose_bloom_xaca"),
            File("src/main/assets/filters/rose_bloom_xaca"),
            File("../app/src/main/assets/filters/rose_bloom_xaca")
        )
        val roseDir = candidates.firstOrNull { File(it, "manifest.json").isFile }
            ?: error("rose_bloom_xaca package directory not found")
        val json = JSONObject(File(roseDir, "manifest.json").readText())
        val compiled = Compiler.compile(json, roseDir)
        assertEquals(2, compiled.assets.size) // flower_asset + preview_thumb

        val snapshot = DeviceCapabilitySnapshot.unknown(compatKeys()).let { base ->
            base.copy(
                graphics = base.graphics.copy(
                    requiredGlEsVersion = CapabilityReading.measured("3.0", "test")
                )
            )
        }
        val resolution = ExecutionPlanResolver.resolve(
            packageId = compiled.packageId,
            packageVersion = "1.0.0",
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = snapshot,
            options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        )
        assertTrue("Expected Selected for rose_bloom_xaca, got $resolution", resolution is PlanResolution.Selected)
        val plan = (resolution as PlanResolution.Selected).plan

        val bound = ExecutionPlanBinder.bind(plan, compiled)
        assertTrue("Expected Bound for rose_bloom_xaca, got $bound", bound is ExecutionPlanBindingResult.Bound)
        val boundEffect = (bound as ExecutionPlanBindingResult.Bound).effect
        assertEquals(
            "Closure must include only flower_asset and exclude preview_thumb",
            setOf("flower_asset"),
            boundEffect.assets.keys
        )
        assertFalse(boundEffect.assets.containsKey("preview_thumb"))
        assertEquals(7, bound.closure.effectBindings.size)
    }

    // ---------------------------------------------------------------------------------------------
    // Fixtures & helpers
    // ---------------------------------------------------------------------------------------------

    private data class TwoVariantFixture(
        val packageId: String,
        val dir: File,
        val compiled: com.example.engine.scene.CompiledEffect,
        val universalPlan: ExecutionPlan,
        val litePlan: ExecutionPlan,
        val hdGlb: File,
        val liteGlb: File
    )

    private fun buildTwoVariantPackage(packageId: String): TwoVariantFixture {
        val dir = tempFolder.newFolder(packageId)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        val hdBytes = minimalGlbBytes("${packageId}_hd")
        val liteBytes = minimalGlbBytes("${packageId}_lite_compact")
        val hdGlb = File(assetsDir, "prop_hd.glb").apply { writeBytes(hdBytes) }
        val liteGlb = File(assetsDir, "prop_lite.glb").apply { writeBytes(liteBytes) }
        val albedoHd = File(assetsDir, "albedo_hd.png").apply { writeBytes(realPng) }
        val normalHd = File(assetsDir, "normal_hd.png").apply { writeBytes(realPng) }
        val albedoLite = File(assetsDir, "albedo_lite.png").apply { writeBytes(realPng) }
        val unused = File(assetsDir, "unused_extra.png").apply { writeBytes(realPng) }

        fun assetEntry(id: String, type: String, relPath: String, file: File) = JSONObject().apply {
            val bytes = file.readBytes()
            put("id", id)
            put("type", type)
            put("path", relPath)
            put("bytes", bytes.size)
            put("sha256", sha256Hex(bytes))
        }

        val manifest = JSONObject().apply {
            put("schema", "xfilter/4")
            put("id", packageId)
            put("name", packageId)
            put("version", "1.0.0")
            put("requires", JSONObject().apply {
                put("runtime", 3)
                put("features", JSONArray().apply {
                    put("runtime@3")
                    put("node.model@1")
                    put("node.post@1")
                    put("post.bilateral@1")
                    put("post.skinSoften@1")
                    put("material.pbr@1")
                    put("material.unlit@1")
                })
                put("faces", 2)
            })
            put("assets", JSONArray().apply {
                put(assetEntry("prop_hd", "model", "assets/prop_hd.glb", hdGlb))
                put(assetEntry("prop_lite", "model", "assets/prop_lite.glb", liteGlb))
                put(assetEntry("albedo_hd", "image", "assets/albedo_hd.png", albedoHd))
                put(assetEntry("normal_hd", "image", "assets/normal_hd.png", normalHd))
                put(assetEntry("albedo_lite", "image", "assets/albedo_lite.png", albedoLite))
                put(assetEntry("unused_extra", "image", "assets/unused_extra.png", unused))
            })
            put("materials", JSONObject().put("mat_prop", JSONObject().apply {
                put("template", "pbr@1")
                put("params", JSONObject().apply {
                    put("map", "albedo_hd")
                    put("normalMap", "normal_hd")
                })
            }))
            put("nodes", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "prop_model")
                    put("type", "model")
                    put("anchor", "eyes_center")
                    put("asset", "prop_hd")
                    put("material", "mat_prop")
                    put("renderOrder", 20)
                })
                put(JSONObject().apply {
                    put("id", "skin_smooth")
                    put("type", "post")
                    put("effect", "bilateral")
                    put("params", JSONObject().put("amount", 0.5).put("intensity", 1.0))
                    put("renderOrder", 100)
                })
            })
            put("budgets", JSONObject().apply {
                put("maxNodes", 4)
                put("maxBehaviors", 1)
                put("maxPackageBytes", 1048576)
                put("maxTextureDim", 1024)
                put("maxTriangles", 2000)
            })
            put("visualContract", JSONObject().apply {
                put("requiredEffects", JSONArray().apply {
                    put(JSONObject().apply {
                        put("id", "prop_effect")
                        put("nodes", JSONArray().put("prop_model"))
                        put("materials", JSONArray().put("mat_prop"))
                        put("assets", JSONArray().put("prop_hd"))
                    })
                    put(JSONObject().apply {
                        put("id", "skin_effect")
                        put("nodes", JSONArray().put("skin_smooth"))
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
            put("variants", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "universal")
                    put("status", "experimental")
                    put("assets", JSONArray().put("prop_hd").put("albedo_hd").put("normal_hd"))
                    put("execution", JSONObject().apply {
                        put("prop_effect", "node.model@1:asset=prop_hd+material.pbr@1:asset=albedo_hd")
                        put("skin_effect", "post.bilateral@1")
                    })
                })
                put(JSONObject().apply {
                    put("id", "lite")
                    put("status", "experimental")
                    put("assets", JSONArray().put("prop_lite").put("albedo_lite"))
                    put("execution", JSONObject().apply {
                        put("prop_effect", "node.model@1:asset=prop_lite+material.unlit@1:asset=albedo_lite")
                        put("skin_effect", "post.skinSoften@1")
                    })
                })
            })
        }
        File(dir, "manifest.json").writeText(manifest.toString(2))
        val compiled = Compiler.compile(manifest, dir)
        val snapshot = DeviceCapabilitySnapshot.unknown(compatKeys())
        val debugOpts = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)

        val univRes = ExecutionPlanResolver.resolve(
            packageId = packageId,
            packageVersion = "1.0.0",
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = snapshot,
            options = debugOpts
        ) as PlanResolution.Selected

        val liteRes = ExecutionPlanResolver.resolve(
            packageId = packageId,
            packageVersion = "1.0.0",
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = snapshot,
            resourceEvidence = listOf(
                VariantResourceEvidence("universal", frameMsP95 = CapabilityReading.measured(14f, "test")),
                VariantResourceEvidence("lite", frameMsP95 = CapabilityReading.measured(7f, "test"))
            ),
            options = debugOpts
        ) as PlanResolution.Selected
        assertEquals("lite", liteRes.plan.variantId)

        return TwoVariantFixture(
            packageId = packageId,
            dir = dir,
            compiled = compiled,
            universalPlan = univRes.plan,
            litePlan = liteRes.plan,
            hdGlb = hdGlb,
            liteGlb = liteGlb
        )
    }

    private fun visibleFaceState(): FaceState {
        val landmarks = FloatArray(478 * 3) { i ->
            when (i % 3) {
                0 -> 0.5f
                1 -> 0.5f
                else -> 0f
            }
        }
        return FaceState(
            lifecycle = FaceLifecycle.State.TRACKING,
            isVisible = true,
            fadeWeight = 1f,
            faceWidth = 0.14f,
            translation = floatArrayOf(0f, 0f, -0.5f),
            rotation = floatArrayOf(0f, 0f, 0f, 1f),
            scale = floatArrayOf(1f, 1f, 1f),
            landmarks = landmarks,
            isFrontCamera = true
        )
    }

    private fun syntheticStillSnapshot(
        w: Int,
        h: Int,
        rot: Int,
        front: Boolean,
        ts: Long,
        faceIndex: Int
    ): FaceGeometrySnapshot {
        val landmarks = FloatArray(478 * 3) { i ->
            when (i % 3) {
                0 -> if (faceIndex == 0) 0.35f else 0.65f
                1 -> 0.5f
                else -> 0f
            }
        }
        val pose = FloatArray(16).apply {
            this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f
            this[12] = if (faceIndex == 0) -0.05f else 0.05f
            this[14] = -0.5f
        }
        return FaceGeometrySnapshot.create(
            timestampNs = ts,
            imageWidth = w,
            imageHeight = h,
            rotationDegrees = rot,
            isFrontCamera = front,
            isTracking = true,
            landmarks = landmarks,
            rawPoseMatrix = pose,
            blendshapes = emptyMap(),
            faceIndex = faceIndex
        )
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
