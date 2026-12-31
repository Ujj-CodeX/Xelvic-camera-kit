package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.Matrix
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capability.CapabilityCompatibilityKeys
import com.example.engine.capability.DeviceCapabilitySnapshot
import com.example.engine.capability.ExecutionPlanBinder
import com.example.engine.capability.ExecutionPlanBindingResult
import com.example.engine.capability.ExecutionPlanResolver
import com.example.engine.capability.ExecutionPlanResolverOptions
import com.example.engine.capability.PlanExecutionMode
import com.example.engine.capability.PlanResolution
import com.example.engine.capability.RuntimeExecutionSnapshot
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.photo.OffscreenRenderer
import com.example.engine.photo.StillPipeline
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.pkg.XFilter4ContractValidator
import com.example.engine.render.SingleSceneCompositionSurface
import com.example.engine.render.SpriteRenderer
import com.example.engine.scene.CompiledScreenComposition
import com.example.engine.scene.ScreenAnchorPreset
import com.example.engine.scene.ScreenCompositionStage
import com.example.engine.scene.ScreenCompositionTarget
import com.example.engine.scene.ScreenLayoutMode
import com.example.engine.scene.ScreenLayoutSolver
import com.example.engine.scene.ScreenLayoutSpec
import com.example.engine.scene.ScreenLifecycleScope
import com.example.engine.scene.ScreenMirrorPolicy
import com.example.engine.scene.ScreenSizeUnits
import com.example.engine.scene.ScreenSpaceManifestContract
import com.example.engine.signal.ProjectionParams
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * SS-P3 end-to-end regression suite:
 * - Versioned capability exposure (`compose.screenSpace@1`, `lifecycle.faceIndependent@1`).
 * - Strict fail-closed `xfilter/4` schema validation & `ExecutionPlanBinder` closure/rebinding.
 * - Face-independent still capture (zero face inference), hybrid `renderFaceIndependent` vs
 *   default `skipAllAndRetake`, multi-face single-draw, and explicit `CONTRACT_FIDELITY_VIOLATION`
 *   when CPU fallback cannot satisfy a required capture effect.
 * - Deterministic layout/mirroring parity across preview and photo, plus SS-10 aspect alignment.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SsP3EndToEndScreenSpaceUnitTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Capabilities, Validation & ExecutionPlanBinder Closure / Asset Rebinding
    // ---------------------------------------------------------------------------------------------

    @Test
    fun capabilitiesRegisteredAndFailClosedValidationEnforcesContract() {
        assertTrue(CapabilityRegistry.isFeatureSupported("compose.screenSpace@1"))
        assertTrue(CapabilityRegistry.isFeatureSupported("lifecycle.faceIndependent@1"))

        val (dir, validManifest) = buildValidScreenSpaceXFilter4Package(
            id = "ssp3_valid_pkg",
            includeFaceModel = true,
            noFacePolicy = "renderFaceIndependent"
        )
        val pkgVal = PackageValidator.validateManifest(validManifest)
        assertTrue("Valid xfilter/4 screen-space package must pass: ${pkgVal.errorReason}", pkgVal.isValid)
        val x4Val = XFilter4ContractValidator.validate(validManifest)
        assertTrue("Valid xfilter/4 contract must pass: ${x4Val.errorReason}", x4Val.isValid)

        // Reject space='screen' on xfilter/3
        val x3Bad = JSONObject(validManifest.toString()).apply {
            put("schema", "xfilter/3")
            remove("visualContract")
            remove("variants")
            remove("capabilityRequirements")
        }
        assertNotNull(
            "xfilter/3 must reject space='screen'",
            ScreenSpaceManifestContract.validationError(x3Bad)
        )

        // Reject missing compose.screenSpace@1 capability
        val missingCap = JSONObject(validManifest.toString()).apply {
            getJSONObject("requires").put("features", JSONArray().put("lifecycle.faceIndependent@1"))
            val v0 = getJSONArray("variants").getJSONObject(0)
            val exec = v0.getJSONObject("execution")
            exec.put("eff_pre", "node.sprite@1")
            exec.put("eff_post_frame", "node.sprite@1")
            exec.put("eff_hud", "node.sprite@1")
        }
        assertNotNull(
            "Must fail closed without compose.screenSpace@1",
            ScreenSpaceManifestContract.validationError(missingCap)
        )

        // Reject displayOnly with stage='postPost'
        val badDisplayStage = JSONObject(validManifest.toString())
        badDisplayStage.getJSONArray("nodes").getJSONObject(3)
            .getJSONObject("composition").put("stage", "postPost")
        assertNotNull(
            "displayOnly with stage='postPost' must fail closed",
            ScreenSpaceManifestContract.validationError(badDisplayStage)
        )

        // Reject unknown screenLayout key
        val badLayoutKey = JSONObject(validManifest.toString())
        badLayoutKey.getJSONArray("nodes").getJSONObject(2)
            .getJSONObject("screenLayout").put("unknownField", 123)
        assertNotNull(
            "Unknown screenLayout key must fail closed",
            ScreenSpaceManifestContract.validationError(badLayoutKey)
        )

        // Reject photo.noFacePolicy='renderFaceIndependent' without lifecycle.faceIndependent@1
        val missingLifecycleCap = JSONObject(validManifest.toString()).apply {
            getJSONObject("requires").put("features", JSONArray().put("compose.screenSpace@1"))
        }
        assertNotNull(
            "renderFaceIndependent must require lifecycle.faceIndependent@1",
            ScreenSpaceManifestContract.validationError(missingLifecycleCap)
        )
    }

    @Test
    fun executionPlanBinderRebindsScreenSpaceAssetAndTrimsClosure() {
        val (dir, manifest) = buildValidScreenSpaceXFilter4Package(
            id = "ssp3_rebind_pkg",
            includeFaceModel = false,
            noFacePolicy = null,
            rebindFrameAssetId = "tex_frame_low"
        )
        val compiled = Compiler.compile(manifest, dir)
        val plan = resolveUniversalPlan(compiled)
        val bindResult = ExecutionPlanBinder.bind(plan, compiled)
        assertTrue("Expected Bound, got $bindResult", bindResult is ExecutionPlanBindingResult.Bound)
        val bound = bindResult as ExecutionPlanBindingResult.Bound

        val frameNode = bound.effect.nodes.first { it.id == "post_frame" }
        assertEquals("tex_frame_low", frameNode.spriteAssetId)
        assertEquals("tex_frame_low", bound.effect.materials[frameNode.materialId]?.mapAssetId)
        assertTrue(bound.closure.containsAsset("tex_frame_low"))
        assertFalse(
            "Unused baseline HD texture must be trimmed from bound closure",
            bound.closure.containsAsset("tex_frame_hd")
        )
        assertFalse(
            "Pure screen-space + colorGrade bound plan must require zero face tracking",
            bound.effect.requiresFaceTracking
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Still Capture Parity: Face-Independent Zero-Inference, Hybrid Policies & Multi-Face
    // ---------------------------------------------------------------------------------------------

    @Test
    fun faceIndependentStillCaptureSkipsFaceInferenceAndRendersPrePostAndPostPostExcludingDisplayOnly() {
        val (dir, manifest) = buildValidScreenSpaceXFilter4Package(
            id = "ssp3_still_face_indep",
            includeFaceModel = false,
            noFacePolicy = null
        )
        val compiled = Compiler.compile(manifest, dir)
        assertFalse("Pure screen-space + colorGrade must require no face tracking", compiled.requiresFaceTracking)

        val plan = resolveUniversalPlan(compiled)
        val bound = (ExecutionPlanBinder.bind(plan, compiled) as ExecutionPlanBindingResult.Bound).effect
        val snapshot = RuntimeExecutionSnapshot(
            filterId = bound.packageId,
            packageId = bound.packageId,
            effect = bound,
            executionPlan = plan,
            activationGeneration = 1L
        )

        val inferenceCalls = AtomicInteger(0)
        val offscreen = OffscreenRenderer()
        val pipeline = StillPipeline(faceProvider = null, offscreenRenderer = offscreen)
        val baseBmp = solidBitmap(180, 320, Color.rgb(40, 60, 80))

        val result = pipeline.processStillPhoto(
            rawCaptureBitmap = baseBmp,
            effect = bound,
            isFrontCamera = true,
            rotationDegrees = 0,
            targetAspectRatio = 180f / 320f,
            forceCpuFallback = true,
            runtimeSnapshot = snapshot,
            stillInferenceOverride = { _, _, _, _ ->
                inferenceCalls.incrementAndGet()
                error("Face inference must NOT be invoked for face-independent still capture")
            }
        )

        assertEquals("Face inference must be skipped completely", 0, inferenceCalls.get())
        assertFalse(result.usedFreshInference)
        assertFalse(result.faceDetected)
        assertTrue("Effect must be applied on face-independent still", result.effectApplied)
        assertEquals(null, result.captureFailureCode)
        assertTrue(result.toCaptureOutcome() is StillPipeline.CaptureOutcome.Success)

        // Stage order: POST_ONCE strictly precedes CAPTURE_SCREEN_NODES; OVERLAY_NODES excluded
        val stages = offscreen.lastPhotoStageOrder
        assertTrue("Expected POST_ONCE in $stages", stages.contains("POST_ONCE"))
        assertTrue("Expected CAPTURE_SCREEN_NODES in $stages", stages.contains("CAPTURE_SCREEN_NODES"))
        assertTrue(
            "POST_ONCE must precede CAPTURE_SCREEN_NODES: $stages",
            stages.indexOf("POST_ONCE") < stages.indexOf("CAPTURE_SCREEN_NODES")
        )
        assertFalse("Still capture must exclude displayOnly OVERLAY_NODES", stages.contains("OVERLAY_NODES"))

        val rendered = offscreen.lastRenderedNodeIds
        assertEquals(1, rendered.count { it == "pre_badge" })
        assertEquals(1, rendered.count { it == "grade" })
        assertEquals(1, rendered.count { it == "post_frame" })
        assertFalse("Display-only HUD must never reach still capture", rendered.contains("display_hud"))
        // Verify pixel output was actually composited (post_frame paints solid red on bottom-right)
        assertNotEquals(Color.rgb(40, 60, 80), result.bitmap.getPixel(160, 300))
    }

    @Test
    fun hybridStillCaptureHonorsNoFacePoliciesAndMultiFaceSingleDraw() {
        // A. Default noFacePolicy (skipAllAndRetake) preserves legacy NoFaceRetake behavior
        val (dirDefault, manifestDefault) = buildValidScreenSpaceXFilter4Package(
            id = "ssp3_hybrid_default_policy",
            includeFaceModel = true,
            noFacePolicy = null
        )
        val compiledDefault = Compiler.compile(manifestDefault, dirDefault)
        val planDefault = resolveUniversalPlan(compiledDefault)
        val boundDefault = (ExecutionPlanBinder.bind(planDefault, compiledDefault) as ExecutionPlanBindingResult.Bound).effect
        val snapDefault = RuntimeExecutionSnapshot(boundDefault.packageId, boundDefault.packageId, boundDefault, planDefault, 1L)

        val pipeline = StillPipeline(faceProvider = null, offscreenRenderer = OffscreenRenderer())
        val baseBmp = solidBitmap(180, 320, Color.rgb(30, 30, 30))
        val noFaceDefault = pipeline.processStillPhoto(
            rawCaptureBitmap = baseBmp,
            effect = boundDefault,
            isFrontCamera = false,
            targetAspectRatio = 180f / 320f,
            forceCpuFallback = true,
            runtimeSnapshot = snapDefault,
            stillInferenceOverride = { bmp, rot, front, ts ->
                FaceGeometrySnapshot.noFace(ts, bmp.width, bmp.height, front, rot)
            }
        )
        assertTrue(noFaceDefault.toCaptureOutcome() is StillPipeline.CaptureOutcome.NoFaceRetake)
        assertFalse(noFaceDefault.effectApplied)
        assertTrue(noFaceDefault.canOneTapRetake)

        // B. Opt-in photo.noFacePolicy = 'renderFaceIndependent' renders ALWAYS screen + post layers
        val (dirOptIn, manifestOptIn) = buildValidScreenSpaceXFilter4Package(
            id = "ssp3_hybrid_render_indep",
            includeFaceModel = true,
            noFacePolicy = "renderFaceIndependent"
        )
        val compiledOptIn = Compiler.compile(manifestOptIn, dirOptIn)
        val planOptIn = resolveUniversalPlan(compiledOptIn)
        val boundOptIn = (ExecutionPlanBinder.bind(planOptIn, compiledOptIn) as ExecutionPlanBindingResult.Bound).effect
        val snapOptIn = RuntimeExecutionSnapshot(boundOptIn.packageId, boundOptIn.packageId, boundOptIn, planOptIn, 1L)

        val offscreenOptIn = OffscreenRenderer()
        val pipelineOptIn = StillPipeline(faceProvider = null, offscreenRenderer = offscreenOptIn)
        val noFaceOptIn = pipelineOptIn.processStillPhoto(
            rawCaptureBitmap = baseBmp,
            effect = boundOptIn,
            isFrontCamera = false,
            targetAspectRatio = 180f / 320f,
            forceCpuFallback = true,
            runtimeSnapshot = snapOptIn,
            stillInferenceOverride = { bmp, rot, front, ts ->
                FaceGeometrySnapshot.noFace(ts, bmp.width, bmp.height, front, rot)
            }
        )
        assertTrue(
            "Opt-in renderFaceIndependent must succeed without a face, got ${noFaceOptIn.captureFailureReason}",
            noFaceOptIn.toCaptureOutcome() is StillPipeline.CaptureOutcome.Success
        )
        assertTrue(noFaceOptIn.effectApplied)
        assertFalse("Face model must stay hidden when no face detected", offscreenOptIn.lastRenderedNodeIds.contains("face_model"))
        assertEquals(1, offscreenOptIn.lastRenderedNodeIds.count { it == "post_frame" })
        assertFalse(offscreenOptIn.lastRenderedNodeIds.contains("display_hud"))

        // C. Multi-face still capture (2 faces): global screen-space nodes render ONCE, not twice
        val offscreenMulti = OffscreenRenderer()
        val pipelineMulti = StillPipeline(faceProvider = null, offscreenRenderer = offscreenMulti)
        val multiRes = pipelineMulti.processStillPhoto(
            rawCaptureBitmap = baseBmp,
            effect = boundOptIn,
            isFrontCamera = false,
            targetAspectRatio = 180f / 320f,
            forceCpuFallback = true,
            runtimeSnapshot = snapOptIn,
            stillInferenceOverrideMulti = { bmp, rot, front, ts ->
                listOf(
                    trackedStillSnapshot(bmp.width, bmp.height, rot, front, ts, tx = -0.05f),
                    trackedStillSnapshot(bmp.width, bmp.height, rot, front, ts, tx = 0.05f)
                )
            }
        )
        assertTrue(multiRes.faceDetected)
        assertEquals(1, multiRes.additionalFaceStates.size)
        assertEquals("PRE_POST screen sprite must draw once across 2 faces", 1, offscreenMulti.lastRenderedNodeIds.count { it == "pre_badge" })
        assertEquals("POST_POST screen sprite must draw once across 2 faces", 1, offscreenMulti.lastRenderedNodeIds.count { it == "post_frame" })
        assertFalse("Display-only HUD must remain excluded", offscreenMulti.lastRenderedNodeIds.contains("display_hud"))
    }

    @Test
    fun missingRequiredCaptureScreenAssetFailsClosedOnCpuFallback() {
        val (dir, manifest) = buildValidScreenSpaceXFilter4Package(
            id = "ssp3_missing_asset_fail",
            includeFaceModel = false,
            noFacePolicy = null
        )
        val compiled = Compiler.compile(manifest, dir)
        val plan = resolveUniversalPlan(compiled)
        val bound = (ExecutionPlanBinder.bind(plan, compiled) as ExecutionPlanBindingResult.Bound).effect
        val snapshot = RuntimeExecutionSnapshot(bound.packageId, bound.packageId, bound, plan, 1L)

        // Delete required frame image before capture to force CPU fallback asset failure
        File(dir, "assets/frame_hd.png").delete()

        val pipeline = StillPipeline(faceProvider = null, offscreenRenderer = OffscreenRenderer())
        val baseBmp = solidBitmap(180, 320, Color.rgb(40, 40, 40))
        val res = pipeline.processStillPhoto(
            rawCaptureBitmap = baseBmp,
            effect = bound,
            isFrontCamera = false,
            targetAspectRatio = 180f / 320f,
            forceCpuFallback = true,
            runtimeSnapshot = snapshot
        )
        val outcome = res.toCaptureOutcome()
        assertTrue("Expected Failed outcome, got $outcome", outcome is StillPipeline.CaptureOutcome.Failed)
        assertEquals(
            StillPipeline.FailureCode.CONTRACT_FIDELITY_VIOLATION,
            (outcome as StillPipeline.CaptureOutcome.Failed).code
        )
        assertFalse(res.effectApplied)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Deterministic Preview/Photo Mirroring Parity & SS-10 Aspect-Ratio Alignment
    // ---------------------------------------------------------------------------------------------

    @Test
    fun cpuScreenSpaceCompositorMatchesLayoutSolverMirroringOnFrontAndRear() {
        // Left half red, right half blue 40x20 sprite anchored top-left
        val src = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)
        for (y in 0 until 20) {
            for (x in 0 until 40) {
                src.setPixel(x, y, if (x < 20) Color.RED else Color.BLUE)
            }
        }
        val layout = ScreenLayoutSpec(
            mode = ScreenLayoutMode.ANCHOR,
            anchor = ScreenAnchorPreset.TOP_LEFT,
            sizeWidth = 0.4f,
            sizeHeight = 0.2f,
            sizeUnits = ScreenSizeUnits.VIEWPORT_WIDTH,
            preserveAspect = true
        )

        // NEVER on front camera: stays top-left, left side RED, right side BLUE
        val neverTarget = solidBitmap(100, 100, Color.BLACK)
        val neverSolved = SpriteRenderer.applyScreenSpaceToBitmap(
            targetBitmap = neverTarget,
            sourceBitmap = src,
            composition = CompiledScreenComposition.forCapturePostScreen(layout, ScreenLifecycleScope.ALWAYS, ScreenMirrorPolicy.NEVER),
            isFrontCamera = true
        )
        assertFalse(neverSolved.isMirroredHorizontally)
        assertEquals(Color.RED, neverTarget.getPixel(5, 10))
        assertEquals(Color.BLUE, neverTarget.getPixel(35, 10))
        assertEquals(Color.BLACK, neverTarget.getPixel(90, 10))

        // MATCH_CAMERA on front camera: mirrors to top-right AND mirrors image horizontally (left side BLUE, right side RED)
        val matchTarget = solidBitmap(100, 100, Color.BLACK)
        val matchSolved = SpriteRenderer.applyScreenSpaceToBitmap(
            targetBitmap = matchTarget,
            sourceBitmap = src,
            composition = CompiledScreenComposition.forCapturePostScreen(layout, ScreenLifecycleScope.ALWAYS, ScreenMirrorPolicy.MATCH_CAMERA),
            isFrontCamera = true
        )
        assertTrue(matchSolved.isMirroredHorizontally)
        assertEquals(Color.BLACK, matchTarget.getPixel(10, 10))
        assertEquals(Color.BLUE, matchTarget.getPixel(65, 10))
        assertEquals(Color.RED, matchTarget.getPixel(95, 10))
    }

    @Test
    fun ss10FillCenterPresentationMatrixPreservesAspectForAlignedRecordingDimensions() {
        val mat = FloatArray(16)

        // Matching aspects -> exact identity
        SingleSceneCompositionSurface.computeFillCenterTexMatrix(1080, 1920, 1080, 1920, mat)
        assertEquals(1f, mat[0], 1e-6f)
        assertEquals(1f, mat[5], 1e-6f)
        assertEquals(0f, mat[12], 1e-6f)
        assertEquals(0f, mat[13], 1e-6f)

        // Encoder aligned wider (1088x1920) presented onto 1080x1920 -> crops U symmetrically
        SingleSceneCompositionSurface.computeFillCenterTexMatrix(1088, 1920, 1080, 1920, mat)
        val expectedUScale = (1080f / 1920f) / (1088f / 1920f)
        assertEquals(expectedUScale, mat[0], 1e-5f)
        assertEquals(1f, mat[5], 1e-6f)
        assertEquals((1f - expectedUScale) * 0.5f, mat[12], 1e-5f)
        assertEquals(0f, mat[13], 1e-6f)

        // Encoder aligned taller (720x1600) presented onto 720x1584 -> crops V symmetrically
        SingleSceneCompositionSurface.computeFillCenterTexMatrix(720, 1600, 720, 1584, mat)
        val expectedVScale = (720f / 1600f) / (720f / 1584f)
        assertEquals(1f, mat[0], 1e-6f)
        assertEquals(expectedVScale, mat[5], 1e-5f)
        assertEquals(0f, mat[12], 1e-6f)
        assertEquals((1f - expectedVScale) * 0.5f, mat[13], 1e-5f)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun resolveUniversalPlan(compiled: com.example.engine.scene.CompiledEffect): com.example.engine.capability.ExecutionPlan {
        val keys = CapabilityCompatibilityKeys(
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
        val res = ExecutionPlanResolver.resolve(
            packageId = compiled.packageId,
            packageVersion = "1.0.0",
            contract = compiled.visualContract,
            budgets = compiled.budgets,
            snapshot = DeviceCapabilitySnapshot.unknown(keys),
            options = ExecutionPlanResolverOptions(mode = PlanExecutionMode.DEBUG_TESTING)
        )
        assertTrue("Expected Selected plan, got $res", res is PlanResolution.Selected)
        return (res as PlanResolution.Selected).plan
    }

    private fun buildValidScreenSpaceXFilter4Package(
        id: String,
        includeFaceModel: Boolean,
        noFacePolicy: String?,
        rebindFrameAssetId: String? = null
    ): Pair<File, JSONObject> {
        val dir = File(context.cacheDir, "ssp3_$id").apply {
            deleteRecursively()
            mkdirs()
        }
        File(dir, "assets").mkdirs()
        val redPng = encodePng(solidBitmap(32, 32, Color.argb(255, 220, 40, 40)))
        val greenPng = encodePng(solidBitmap(32, 32, Color.argb(255, 40, 220, 40)))
        val bluePng = encodePng(solidBitmap(32, 32, Color.argb(255, 40, 40, 220)))
        File(dir, "assets/frame_hd.png").writeBytes(redPng)
        File(dir, "assets/frame_low.png").writeBytes(redPng)
        File(dir, "assets/badge.png").writeBytes(greenPng)
        File(dir, "assets/hud.png").writeBytes(bluePng)

        val features = JSONArray().apply {
            put("compose.screenSpace@1")
            if (noFacePolicy == "renderFaceIndependent") put("lifecycle.faceIndependent@1")
        }
        val assets = JSONArray().apply {
            put(JSONObject().put("id", "tex_frame_hd").put("type", "image").put("path", "assets/frame_hd.png"))
            put(JSONObject().put("id", "tex_frame_low").put("type", "image").put("path", "assets/frame_low.png"))
            put(JSONObject().put("id", "tex_badge").put("type", "image").put("path", "assets/badge.png"))
            put(JSONObject().put("id", "tex_hud").put("type", "image").put("path", "assets/hud.png"))
        }
        val materials = JSONObject().apply {
            put("mat_frame", JSONObject().put("template", "unlit@1").put("blend", "alpha").put("depthTest", false).put("depthWrite", false).put("params", JSONObject().put("map", "tex_frame_hd")))
            put("mat_badge", JSONObject().put("template", "unlit@1").put("blend", "alpha").put("depthTest", false).put("depthWrite", false).put("params", JSONObject().put("map", "tex_badge")))
            put("mat_hud", JSONObject().put("template", "unlit@1").put("blend", "alpha").put("depthTest", false).put("depthWrite", false).put("params", JSONObject().put("map", "tex_hud")))
        }
        val nodes = JSONArray().apply {
            put(
                JSONObject()
                    .put("id", "pre_badge")
                    .put("type", "sprite")
                    .put("space", "screen")
                    .put("asset", "tex_badge")
                    .put("material", "mat_badge")
                    .put("renderOrder", 1)
                    .put("composition", JSONObject().put("target", "capture").put("stage", "prePost").put("lifecycleScope", "always").put("mirrorPolicy", "never"))
                    .put("screenLayout", JSONObject().put("mode", "anchor").put("anchor", "top_left").put("size", JSONObject().put("width", 0.25).put("height", 0.25).put("units", "viewportMin").put("preserveAspect", true)))
            )
            put(
                JSONObject()
                    .put("id", "grade")
                    .put("type", "post")
                    .put("effect", "colorGrade")
                    .put("renderOrder", 2)
                    .put("params", JSONObject().put("saturation", 1.2))
            )
            put(
                JSONObject()
                    .put("id", "post_frame")
                    .put("type", "sprite")
                    .put("space", "screen")
                    .put("asset", "tex_frame_hd")
                    .put("material", "mat_frame")
                    .put("renderOrder", 10)
                    .put("composition", JSONObject().put("target", "capture").put("stage", "postPost").put("lifecycleScope", "always").put("mirrorPolicy", "never"))
                    .put("screenLayout", JSONObject().put("mode", "anchor").put("anchor", "bottom_right").put("safeArea", "none").put("size", JSONObject().put("width", 0.4).put("height", 0.4).put("units", "viewportMin").put("preserveAspect", true)))
            )
            put(
                JSONObject()
                    .put("id", "display_hud")
                    .put("type", "sprite")
                    .put("space", "screen")
                    .put("asset", "tex_hud")
                    .put("material", "mat_hud")
                    .put("renderOrder", 20)
                    .put("composition", JSONObject().put("target", "displayOnly").put("stage", "displayAfterPresent").put("lifecycleScope", "always").put("mirrorPolicy", "never"))
                    .put("screenLayout", JSONObject().put("mode", "contain").put("safeArea", "inset"))
            )
            if (includeFaceModel) {
                put(
                    JSONObject()
                        .put("id", "face_model")
                        .put("type", "model")
                        .put("anchor", "forehead")
                        .put("renderOrder", 0)
                )
            }
        }
        val requiredEffects = JSONArray().apply {
            put(JSONObject().put("id", "eff_pre").put("nodes", JSONArray().put("pre_badge")).put("passes", JSONArray()).put("materials", JSONArray().put("mat_badge")).put("assets", JSONArray().put("tex_badge")).put("parameters", JSONArray()))
            put(JSONObject().put("id", "eff_grade").put("nodes", JSONArray().put("grade")).put("passes", JSONArray()).put("materials", JSONArray()).put("assets", JSONArray()).put("parameters", JSONArray()))
            put(JSONObject().put("id", "eff_post_frame").put("nodes", JSONArray().put("post_frame")).put("passes", JSONArray()).put("materials", JSONArray().put("mat_frame")).put("assets", JSONArray().put("tex_frame_hd")).put("parameters", JSONArray()))
            put(JSONObject().put("id", "eff_hud").put("nodes", JSONArray().put("display_hud")).put("passes", JSONArray()).put("materials", JSONArray().put("mat_hud")).put("assets", JSONArray().put("tex_hud")).put("parameters", JSONArray()))
            if (includeFaceModel) {
                put(JSONObject().put("id", "eff_face").put("nodes", JSONArray().put("face_model")).put("passes", JSONArray()).put("materials", JSONArray()).put("assets", JSONArray()).put("parameters", JSONArray()))
            }
        }
        val variantAssets = JSONArray().apply {
            put("tex_badge")
            put(rebindFrameAssetId ?: "tex_frame_hd")
            put("tex_hud")
        }
        val frameExec = if (rebindFrameAssetId != null) {
            "compose.screenSpace@1:asset=$rebindFrameAssetId"
        } else {
            "compose.screenSpace@1"
        }
        val execution = JSONObject().apply {
            put("eff_pre", "compose.screenSpace@1")
            put("eff_grade", "post.colorGrade@1")
            put("eff_post_frame", frameExec)
            put("eff_hud", "compose.screenSpace@1")
            if (includeFaceModel) put("eff_face", "node.model@1")
        }
        val manifest = JSONObject().apply {
            put("schema", "xfilter/4")
            put("id", id)
            put("name", id)
            put("version", "1.0.0")
            put("requires", JSONObject().put("features", features))
            put("assets", assets)
            put("materials", materials)
            put("nodes", nodes)
            if (noFacePolicy != null) {
                put("photo", JSONObject().put("noFacePolicy", noFacePolicy))
            }
            put(
                "visualContract",
                JSONObject()
                    .put("requiredEffects", requiredEffects)
                    .put(
                        "preserve",
                        JSONObject()
                            .put("conditionalVisibility", true)
                            .put("animations", true)
                            .put("triggers", true)
                            .put("faceLifecycle", true)
                            .put("userParameters", true)
                            .put("multiFace", true)
                    )
            )
            put("capabilityRequirements", JSONArray())
            put(
                "variants",
                JSONArray().put(
                    JSONObject()
                        .put("id", "universal")
                        .put("status", "experimental")
                        .put("assets", variantAssets)
                        .put("execution", execution)
                )
            )
            put("budgets", JSONObject().put("maxPackageBytes", 1048576).put("maxNodes", 16))
        }
        File(dir, "manifest.json").writeText(manifest.toString())
        return dir to manifest
    }

    private fun trackedStillSnapshot(
        w: Int,
        h: Int,
        rot: Int,
        front: Boolean,
        ts: Long,
        tx: Float
    ): FaceGeometrySnapshot {
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[12] = tx
        pose[14] = -0.5f
        return FaceGeometrySnapshot.create(
            timestampNs = ts,
            imageWidth = w,
            imageHeight = h,
            rotationDegrees = rot,
            isFrontCamera = front,
            isTracking = true,
            landmarks = FloatArray(478 * 3) { 0.5f },
            rawPoseMatrix = pose,
            blendshapes = emptyMap(),
            projectionParams = ProjectionParams(
                fovYDeg = 60f,
                fovXDeg = 36f,
                cropAspectRatio = w.toFloat() / h.toFloat(),
                isCalibratedFromIntrinsics = true
            )
        )
    }

    private fun solidBitmap(w: Int, h: Int, color: Int): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun encodePng(bmp: Bitmap): ByteArray {
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        return bos.toByteArray()
    }
}
