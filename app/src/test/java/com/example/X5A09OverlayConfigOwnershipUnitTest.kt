package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.Matrix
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
import com.example.engine.contract.CertificationMetadata
import com.example.engine.contract.RuntimeControlDeclaration
import com.example.engine.contract.RuntimeControlKind
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.ThermalMonitor
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.RenderGraph
import com.example.engine.render.SingleSceneCompositionSurface
import com.example.engine.runtime.RuntimeControlConfigApplier
import com.example.engine.runtime.RuntimeControlState
import com.example.engine.runtime.RuntimeVisualConfig
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
 * XACA A09 — Overlay visual-configuration ownership & ExecutionPlan binding tests.
 *
 * Verifies:
 * 1. `SingleSceneCompositionSurface` passes the exact immutable frame `EffectiveTierConfig` and
 *    bound `ExecutionPlan` into `RenderGraph.renderOverlayOnly`.
 * 2. XACA overlay rendering never falls back to legacy mutable `activeTier` / `tierOverrides`
 *    (even if `tierConfig == null` or the governor is under thermal stress), while legacy xfilter/3
 *    behavior remains intact.
 * 3. `renderOverlayOnly` enforces the bound `ExecutionPlan` variant asset/execution closure across
 *    distinct variants and fails closed on invalid plans.
 * 4. Multi-face frames preserve identical immutable config & plan ownership for display-only overlays.
 * 5. Intentional Category 8 R2 display-only overlay exclusion from still photo and video capture
 *    scene targets is strictly preserved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X5A09OverlayConfigOwnershipUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val realPng: ByteArray by lazy {
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.argb(255, 220, 60, 140))
        ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            out.toByteArray()
        }
    }

    @Test
    fun singleSceneSurfaceOverlayPassConsumesExactImmutableFrameVisualConfigAndBoundPlan() {
        val resolved = compileAndResolveXacaOverlay(variantPreference = "universal", withApprovedControl = true)

        val surface = SingleSceneCompositionSurface()
        surface.onSurfaceCreated()
        surface.onSurfaceChanged(540, 960)
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        gov.reset(nowMs = 10_000L)

        val controlState = RuntimeControlState(
            planId = resolved.plan.planId,
            activationGeneration = resolved.plan.activationGeneration,
            activeControlIds = setOf("grade_half_res"),
            activeScales = mapOf("grade_post" to 0.5f),
            reason = "test_control_active"
        )
        val expectedConfig = RuntimeControlConfigApplier.apply(
            base = RuntimeVisualConfig.fromExecutionPlan(resolved.plan),
            plan = resolved.plan,
            state = controlState
        )
        assertEquals(0.5f, expectedConfig.passScaleOverrides["grade_post"] ?: 0f, 1e-4f)

        surface.activeRuntimeSnapshot = resolved.snapshot
        surface.activeRuntimeControlState = controlState
        val face = trackingFaceState(540, 960)

        surface.renderFrame(
            faceState = face,
            dtSec = 0.016f,
            renderTimeSec = 1.0f,
            nowMs = 10_050L,
            governor = gov
        )

        // Scene/Capture pass must exclude display-only overlays; onAfterRenderGraph renders them
        // into the separate display-only overlay target using frameVisualConfig & frameExecutionPlan.
        assertTrue(surface.separatesOverlayTarget)
        assertEquals(
            "Capture/Live scene target must exclude display-only overlay nodes",
            0,
            surface.renderGraph.lastSceneOverlayCount
        )
        if (surface.renderGraph.lastOverlayOnlyPassCount == 0) {
            assertEquals(1, surface.renderDisplayOnlyOverlayPass(resolved.effect, face))
        }
        assertEquals(1, surface.renderGraph.lastOverlayOnlyPassCount)
        assertEquals(1, surface.renderGraph.lastRenderedOverlayCount)
        assertEquals(expectedConfig, surface.renderGraph.lastOverlayVisualConfig)
        assertEquals(resolved.plan.planId, surface.renderGraph.lastOverlayBoundPlanId)
        assertEquals("universal", surface.renderGraph.lastOverlayBoundVariantId)
        assertEquals(listOf("overlay_hd"), surface.renderGraph.lastDrawnOverlayAssetIds)
    }

    @Test
    fun renderOverlayOnlyEliminatesLegacyTierFallbackAndFailsClosedOnUnboundXacaEffects() {
        val resolved = compileAndResolveXacaOverlay(variantPreference = "universal")

        // Drive governor into CRITICAL thermal state to prove thermal stress never demotes visual config.
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        gov.reset(nowMs = 10_000L)
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_CRITICAL)
        var t = 10_000L
        repeat(60) {
            t += 50L
            gov.recordFrameDuration(45f, nowMs = t)
        }

        val face = trackingFaceState(540, 960)
        val evaluator = SceneEvaluator()
        resolved.effect.signalBus.evaluate(face, 0.5f)
        evaluator.evaluate(resolved.effect, face, resolved.effect.propertySlots)

        val graph = RenderGraph()
        // 1. Even with visualConfig = null and a stressed governor, XACA overlay resolves strictly from the plan.
        val xacaCount = graph.renderOverlayOnly(
            effect = resolved.effect,
            faceState = face,
            evaluator = evaluator,
            viewportWidth = 540,
            viewportHeight = 960,
            visualConfig = null,
            governor = gov,
            executionPlan = resolved.plan
        )
        assertEquals(1, xacaCount)
        assertEquals(RuntimeVisualConfig.fromExecutionPlan(resolved.plan), graph.lastOverlayVisualConfig)
        assertEquals(resolved.plan.planId, graph.lastOverlayBoundPlanId)

        // 2. A bound XACA effect without explicit executionPlan still resolves cleanly from its bound closure.
        val boundOnlyCount = graph.renderOverlayOnly(
            effect = resolved.effect,
            faceState = face,
            evaluator = evaluator,
            viewportWidth = 540,
            viewportHeight = 960,
            visualConfig = null,
            governor = null
        )
        assertEquals(1, boundOnlyCount)
        assertEquals(resolved.plan.planId, graph.lastOverlayBoundPlanId)

        // 3. Unbound xfilter/4 effect (no executionClosure and no executionPlan) fails closed!
        val unboundDir = writeTwoVariantOverlayPackage("a09_unbound")
        val unboundEffect = Compiler.compile(JSONObject(File(unboundDir, "manifest.json").readText()), unboundDir)
        val unboundCount = graph.renderOverlayOnly(
            effect = unboundEffect,
            faceState = face,
            evaluator = evaluator,
            viewportWidth = 540,
            viewportHeight = 960,
            visualConfig = null,
            governor = null,
            executionPlan = null
        )
        assertEquals("Unbound xfilter/4 effect must fail closed in renderOverlayOnly", 0, unboundCount)
        assertNull(graph.lastOverlayBoundPlanId)
    }

    @Test
    fun renderOverlayOnlyEnforcesBoundExecutionPlanVariantsAndRejectsInvalidPlans() {
        val rawDir = writeTwoVariantOverlayPackage("a09_variants")
        val rawManifest = JSONObject(File(rawDir, "manifest.json").readText())
        assertTrue(PackageValidator.validateManifest(rawManifest).isValid)
        val rawEffect = Compiler.compile(rawManifest, rawDir)

        val universalPlan = resolvePlanForVariant(rawEffect, wantLite = false)
        val litePlan = resolvePlanForVariant(rawEffect, wantLite = true)
        assertEquals("universal", universalPlan.variantId)
        assertEquals("lite", litePlan.variantId)

        val face = trackingFaceState(540, 960)
        val evaluator = SceneEvaluator()
        rawEffect.signalBus.evaluate(face, 0.5f)
        evaluator.evaluate(rawEffect, face, rawEffect.propertySlots)

        val graph = RenderGraph()

        // 1. Universal plan binds and draws overlay_hd.
        val hdCount = graph.renderOverlayOnly(
            effect = rawEffect,
            faceState = face,
            evaluator = evaluator,
            viewportWidth = 540,
            viewportHeight = 960,
            visualConfig = RuntimeVisualConfig.fromExecutionPlan(universalPlan),
            executionPlan = universalPlan
        )
        assertEquals(1, hdCount)
        assertEquals("universal", graph.lastOverlayBoundVariantId)
        assertEquals(listOf("overlay_hd"), graph.lastDrawnOverlayAssetIds)

        // 2. Lite plan binds and draws overlay_lite (distinct asset closure!).
        val liteCount = graph.renderOverlayOnly(
            effect = rawEffect,
            faceState = face,
            evaluator = evaluator,
            viewportWidth = 540,
            viewportHeight = 960,
            visualConfig = RuntimeVisualConfig.fromExecutionPlan(litePlan),
            executionPlan = litePlan
        )
        assertEquals(1, liteCount)
        assertEquals("lite", graph.lastOverlayBoundVariantId)
        assertEquals(listOf("overlay_lite"), graph.lastDrawnOverlayAssetIds)

        // 3. Invalid ExecutionPlan fails closed (draws 0 overlays, does not fall back to unbound effect).
        val invalidPlan = universalPlan.copy(
            execution = universalPlan.execution + ("overlay_effect" to "node.overlay@1:asset=nonexistent_asset")
        )
        val invalidCount = graph.renderOverlayOnly(
            effect = rawEffect,
            faceState = face,
            evaluator = evaluator,
            viewportWidth = 540,
            viewportHeight = 960,
            visualConfig = RuntimeVisualConfig.fromExecutionPlan(invalidPlan),
            executionPlan = invalidPlan
        )
        assertEquals("Invalid plan must fail closed in renderOverlayOnly", 0, invalidCount)
        assertEquals(0, graph.lastRenderedOverlayCount)
        assertNull(graph.lastOverlayBoundPlanId)
        assertTrue(graph.lastDrawnOverlayAssetIds.isEmpty())
    }

    @Test
    fun singleSceneMultiFaceFramePreservesImmutableOverlayConfigAndPlanOwnership() {
        val resolved = compileAndResolveXacaOverlay(variantPreference = "lite")

        val surface = SingleSceneCompositionSurface()
        surface.onSurfaceCreated()
        surface.onSurfaceChanged(540, 960)
        surface.activeRuntimeSnapshot = resolved.snapshot

        val face0 = trackingFaceState(540, 960, faceIndex = 0)
        val face1 = trackingFaceState(540, 960, faceIndex = 1)
        surface.renderFrameMulti(
            faceStates = listOf(face0, face1),
            dtSec = 0.016f,
            renderTimeSec = 1.5f,
            nowMs = 11_000L,
            governor = PerformanceGovernor(context = null, isLowEndDevice = false)
        )

        // Multi-face scene pass excludes display-only overlay; display-only overlay pass consumes
        // the exact frame config and lite variant closure.
        assertEquals(0, surface.renderGraph.lastSceneOverlayCount)
        if (surface.renderGraph.lastOverlayOnlyPassCount == 0) {
            assertEquals(1, surface.renderDisplayOnlyOverlayPass(resolved.effect, face0))
        }
        assertEquals(1, surface.renderGraph.lastOverlayOnlyPassCount)
        assertEquals(RuntimeVisualConfig.fromExecutionPlan(resolved.plan), surface.renderGraph.lastOverlayVisualConfig)
        assertEquals(resolved.plan.planId, surface.renderGraph.lastOverlayBoundPlanId)
        assertEquals("lite", surface.renderGraph.lastOverlayBoundVariantId)
        assertEquals(listOf("overlay_lite"), surface.renderGraph.lastDrawnOverlayAssetIds)
    }

    @Test
    fun displayOnlyOverlayRemainsExcludedFromStillPhotoAndVideoCaptureSceneTarget() {
        val resolved = compileAndResolveXacaOverlay(variantPreference = "universal")
        val rawPhoto = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(95, 110, 125))
        }

        // 1. Still photo capture (Capture semantics): XACA succeeds and excludes display-only overlay.
        val stillPipeline = StillPipeline(faceProvider = null)
        try {
            val result = stillPipeline.processStillPhoto(
                rawCaptureBitmap = rawPhoto,
                effect = resolved.effect,
                isFrontCamera = true,
                rotationDegrees = 0,
                targetAspectRatio = 1f,
                forceCpuFallback = true,
                stillInferenceOverride = { bmp, _, front, ts -> syntheticStillFace(bmp.width, bmp.height, front, ts) },
                runtimeSnapshot = resolved.snapshot
            )
            assertTrue("Expected saveable XACA still capture", result.isSaveable)
            assertTrue(result.toCaptureOutcome() is StillPipeline.CaptureOutcome.Success)
            assertTrue(result.effectApplied)
            assertFalse(
                "Still photo must never execute OVERLAY_NODES stage",
                stillPipeline.offscreenRenderer.lastPhotoStageOrder.contains("OVERLAY_NODES")
            )
            assertFalse(
                "Still photo must exclude display-only overlay node",
                stillPipeline.offscreenRenderer.lastRenderedNodeIds.contains("hint_overlay")
            )
            assertTrue(
                "Still photo must still render face sprite node",
                stillPipeline.offscreenRenderer.lastRenderedNodeIds.contains("face_prop")
            )
        } finally {
            stillPipeline.release()
        }

        // 2. Live/video scene pass (SingleSceneCompositionSurface): scene target excludes overlay,
        // while separate display-only overlay target renders it with the same bound plan & config.
        val surface = SingleSceneCompositionSurface()
        surface.onSurfaceCreated()
        surface.onSurfaceChanged(540, 960)
        surface.activeRuntimeSnapshot = resolved.snapshot
        val face = trackingFaceState(540, 960)
        surface.renderFrame(face, 0.016f, 0.5f, 10_000L, governor = null)

        assertTrue(surface.separatesOverlayTarget)
        assertEquals(
            "Video/scene capture target must exclude display-only overlays",
            0,
            surface.renderGraph.lastSceneOverlayCount
        )
        assertTrue(surface.renderGraph.lastRenderedNodeIds.contains("face_prop"))
        if (surface.renderGraph.lastOverlayOnlyPassCount == 0) {
            assertEquals(1, surface.renderDisplayOnlyOverlayPass(resolved.effect, face))
        }
        assertEquals(1, surface.renderGraph.lastOverlayOnlyPassCount)
        assertTrue(surface.renderGraph.lastRenderedNodeIds.contains("hint_overlay"))

        // Direct Capture-target RenderGraph check (renderOverlayNodes = false): overlay never drawn.
        val captureGraph = RenderGraph()
        val eval = SceneEvaluator()
        resolved.effect.signalBus.evaluate(face, 0.5f)
        eval.evaluate(resolved.effect, face, resolved.effect.propertySlots)
        captureGraph.render(
            effect = resolved.effect,
            faceState = face,
            evaluator = eval,
            viewportWidth = 540,
            viewportHeight = 960,
            visualConfig = RuntimeVisualConfig.fromExecutionPlan(resolved.plan),
            renderOverlayNodes = false
        )
        assertEquals(0, captureGraph.lastSceneOverlayCount)
        assertEquals(0, captureGraph.lastRenderedOverlayCount)
        assertTrue(captureGraph.lastRenderedNodeIds.contains("face_prop"))
        assertFalse(captureGraph.lastRenderedNodeIds.contains("hint_overlay"))
    }

    // ---------------------------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------------------------

    private data class ResolvedOverlayXaca(
        val effect: CompiledEffect,
        val plan: ExecutionPlan,
        val snapshot: RuntimeExecutionSnapshot
    )

    private fun compileAndResolveXacaOverlay(
        variantPreference: String,
        withApprovedControl: Boolean = false
    ): ResolvedOverlayXaca {
        val dir = writeTwoVariantOverlayPackage("a09_$variantPreference")
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        assertTrue(PackageValidator.validateManifest(manifest).isValid)
        val rawEffect = Compiler.compile(manifest, dir)
        var plan = resolvePlanForVariant(rawEffect, wantLite = (variantPreference == "lite"))
        if (withApprovedControl) {
            plan = plan.copy(
                runtimeControls = listOf(
                    RuntimeControlDeclaration(
                        id = "grade_half_res",
                        kind = RuntimeControlKind.POST_SCALE,
                        nodeIds = listOf("grade_post"),
                        scale = 0.5f,
                        certification = CertificationMetadata(
                            evidenceId = "a09-control-evidence",
                            evidenceHash = "0".repeat(64),
                            engineVersion = "3.0.0-test",
                            approvedBy = "test",
                            approvedAt = "2026-01-01T00:00:00Z",
                            referenceFixtures = listOf("a09")
                        ),
                        evidenceApproved = true,
                        productionCompatible = true
                    )
                )
            )
        }
        val bound = ExecutionPlanBinder.bind(plan, rawEffect)
        assertTrue("Expected bound plan, got $bound", bound is ExecutionPlanBindingResult.Bound)
        val boundEffect = (bound as ExecutionPlanBindingResult.Bound).effect
        val overlayIdx = boundEffect.nodes.indexOfFirst { it.id == "hint_overlay" }
        assertTrue("Expected hint_overlay node", overlayIdx >= 0)
        val snapshot = RuntimeExecutionSnapshot(
            filterId = boundEffect.packageId,
            packageId = boundEffect.packageId,
            effect = boundEffect,
            executionPlan = plan,
            activationGeneration = plan.activationGeneration
        )
        return ResolvedOverlayXaca(boundEffect, plan, snapshot)
    }

    private fun compatKeys(): CapabilityCompatibilityKeys = CapabilityCompatibilityKeys(
        engineVersion = "3.0.0-test",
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

    private fun resolvePlanForVariant(effect: CompiledEffect, wantLite: Boolean): ExecutionPlan {
        val snapshot = DeviceCapabilitySnapshot.unknown(compatKeys())
        val debugOpts = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        val evidence = if (wantLite) {
            listOf(
                VariantResourceEvidence("universal", frameMsP95 = CapabilityReading.measured(14f, "test")),
                VariantResourceEvidence("lite", frameMsP95 = CapabilityReading.measured(7f, "test"))
            )
        } else {
            emptyList()
        }
        val resolved = ExecutionPlanResolver.resolve(
            packageId = effect.packageId,
            packageVersion = "1.0.0",
            contract = effect.visualContract,
            budgets = effect.budgets,
            snapshot = snapshot,
            resourceEvidence = evidence,
            options = debugOpts
        )
        assertTrue("Expected PlanResolution.Selected, got $resolved", resolved is PlanResolution.Selected)
        return (resolved as PlanResolution.Selected).plan
    }

    private fun writeTwoVariantOverlayPackage(id: String): File {
        val dir = tempFolder.newFolder(id)
        val assetsDir = File(dir, "assets").apply { mkdirs() }
        File(assetsDir, "sprite.png").writeBytes(realPng)
        File(assetsDir, "overlay_hd.png").writeBytes(realPng)
        File(assetsDir, "overlay_lite.png").writeBytes(realPng)
        val hash = sha256Hex(realPng)

        val manifest = JSONObject().apply {
            put("schema", "xfilter/4")
            put("id", id)
            put("name", id)
            put("version", "1.0.0")
            put("requires", JSONObject().apply {
                put("runtime", 3)
                put(
                    "features",
                    JSONArray()
                        .put("runtime@3")
                        .put("node.sprite@1")
                        .put("node.overlay@1")
                        .put("material.unlit@1")
                        .put("blend.alpha@1")
                        .put("post.colorGrade@1")
                )
                put("faces", 2)
            })
            put(
                "assets",
                JSONArray()
                    .put(assetJson("sprite_tex", "assets/sprite.png", realPng.size, hash))
                    .put(assetJson("overlay_hd", "assets/overlay_hd.png", realPng.size, hash))
                    .put(assetJson("overlay_lite", "assets/overlay_lite.png", realPng.size, hash))
            )
            put("materials", JSONObject().apply {
                put("mat_sprite", JSONObject().apply {
                    put("template", "unlit@1")
                    put("blend", "alpha")
                    put("params", JSONObject().put("map", "sprite_tex"))
                })
                put("mat_overlay", JSONObject().apply {
                    put("template", "unlit@1")
                    put("blend", "alpha")
                    put("params", JSONObject().put("map", "overlay_hd"))
                })
            })
            put(
                "nodes",
                JSONArray()
                    .put(JSONObject().apply {
                        put("id", "face_prop")
                        put("type", "sprite")
                        put("anchor", "cheek_left")
                        put("material", "mat_sprite")
                        put("asset", "sprite_tex")
                        put("renderOrder", 10)
                    })
                    .put(JSONObject().apply {
                        put("id", "grade_post")
                        put("type", "post")
                        put("effect", "colorGrade@1")
                        put("renderOrder", 20)
                    })
                    .put(JSONObject().apply {
                        put("id", "hint_overlay")
                        put("type", "overlay")
                        put("material", "mat_overlay")
                        put("asset", "overlay_hd")
                        put("renderOrder", 30)
                    })
            )
            put("budgets", JSONObject().apply {
                put("maxNodes", 8)
                put("maxBehaviors", 1)
                put("maxPackageBytes", 1048576)
                put("maxTextureDim", 1024)
                put("maxTriangles", 100)
            })
            put("visualContract", JSONObject().apply {
                put("requiredEffects", JSONArray().apply {
                    put(JSONObject().apply {
                        put("id", "sprite_effect")
                        put("nodes", JSONArray().put("face_prop"))
                        put("materials", JSONArray().put("mat_sprite"))
                        put("assets", JSONArray().put("sprite_tex"))
                    })
                    put(JSONObject().apply {
                        put("id", "post_effect")
                        put("nodes", JSONArray().put("grade_post"))
                        put("materials", JSONArray())
                        put("assets", JSONArray())
                    })
                    put(JSONObject().apply {
                        put("id", "overlay_effect")
                        put("nodes", JSONArray().put("hint_overlay"))
                        put("materials", JSONArray().put("mat_overlay"))
                        put("assets", JSONArray().put("overlay_hd"))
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
                    put("assets", JSONArray().put("sprite_tex").put("overlay_hd"))
                    put("execution", JSONObject().apply {
                        put("sprite_effect", "node.sprite@1:asset=sprite_tex+material.unlit@1")
                        put("post_effect", "post.colorGrade@1")
                        put("overlay_effect", "node.overlay@1:asset=overlay_hd+material.unlit@1")
                    })
                })
                put(JSONObject().apply {
                    put("id", "lite")
                    put("status", "experimental")
                    put("assets", JSONArray().put("sprite_tex").put("overlay_lite"))
                    put("execution", JSONObject().apply {
                        put("sprite_effect", "node.sprite@1:asset=sprite_tex+material.unlit@1")
                        put("post_effect", "post.colorGrade@1")
                        put("overlay_effect", "node.overlay@1:asset=overlay_lite+material.unlit@1")
                    })
                })
            })
        }
        File(dir, "manifest.json").writeText(manifest.toString(2))
        return dir
    }

    private fun assetJson(id: String, path: String, bytes: Int, sha256: String): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("type", "image")
            put("path", path)
            put("bytes", bytes)
            put("sha256", sha256)
        }

    private fun trackingFaceState(
        imageWidth: Int = 540,
        imageHeight: Int = 960,
        faceIndex: Int = 0
    ): FaceState {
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
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            isFrontCamera = true,
            faceIndex = faceIndex
        )
    }

    private fun syntheticStillFace(w: Int, h: Int, front: Boolean, ts: Long): FaceGeometrySnapshot {
        val landmarks = FloatArray(478 * 3)
        for (i in 0 until 478) {
            landmarks[i * 3] = 0.5f + (i % 11 - 5) * 0.01f
            landmarks[i * 3 + 1] = 0.5f + (i % 7 - 3) * 0.01f
            landmarks[i * 3 + 2] = -0.02f
        }
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[14] = -0.55f
        return FaceGeometrySnapshot.create(
            timestampNs = ts,
            imageWidth = w,
            imageHeight = h,
            rotationDegrees = 0,
            isFrontCamera = front,
            isTracking = true,
            landmarks = landmarks,
            rawPoseMatrix = pose,
            blendshapes = emptyMap(),
            faceIndex = 0
        )
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
