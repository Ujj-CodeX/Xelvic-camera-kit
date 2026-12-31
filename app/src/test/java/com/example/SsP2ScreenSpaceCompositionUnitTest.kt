package com.example

import android.content.Context
import android.opengl.Matrix
import androidx.test.core.app.ApplicationProvider
import com.example.engine.pkg.Compiler
import com.example.engine.render.RenderGraph
import com.example.engine.render.SingleSceneCompositionSurface
import com.example.engine.render.SpriteRenderer
import com.example.engine.scene.CaptureScreenRect
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.CompiledNode
import com.example.engine.scene.CompiledScreenComposition
import com.example.engine.scene.FaceRenderInstance
import com.example.engine.scene.FaceTrackingDependencyAnalyzer
import com.example.engine.scene.SafeMargins
import com.example.engine.scene.SceneEvaluator
import com.example.engine.scene.ScreenAnchorPreset
import com.example.engine.scene.ScreenCompositionStage
import com.example.engine.scene.ScreenCompositionTarget
import com.example.engine.scene.ScreenLayoutMode
import com.example.engine.scene.ScreenLayoutSolver
import com.example.engine.scene.ScreenLayoutSpec
import com.example.engine.scene.ScreenLifecycleScope
import com.example.engine.scene.ScreenMirrorPolicy
import com.example.engine.scene.ScreenSizeUnits
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * SS-P2 regression suite covering:
 * - Unified deterministic [ScreenLayoutSolver] (`cover`, `contain`, `stretch`, `anchor`,
 *   safe margins, intrinsic aspect ratio, orientation stability, explicit mirroring policies).
 * - Internal [CompiledScreenComposition] ownership & Stage 7b (`CAPTURE_SCREEN_NODES`) ordering.
 * - Multi-face single-pass-per-frame guarantee for global screen-space nodes.
 * - Legacy `captureScreenRect`, display-only `overlay`, and SS-P1 compatibility.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SsP2ScreenSpaceCompositionUnitTest {

    private lateinit var context: Context
    private lateinit var dummyPkgDir: File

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
        dummyPkgDir = File(context.cacheDir, "ssp2_shared").apply {
            deleteRecursively()
            mkdirs()
        }
        File(dummyPkgDir, "assets").mkdirs()
        File(dummyPkgDir, "assets/frame.png").writeBytes(realPng)
    }

    // ---------------------------------------------------------------------------------------------
    // 1. ScreenLayoutSolver: Geometry, Modes, Intrinsic Aspect, Safe Margins & Orientation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun coverWithCanvasAspectMatchesCaptureScreenRectMvpAcrossOrientations() {
        val rect = CaptureScreenRect(x = 0.25f, y = 0.15f, width = 0.4f, height = 0.3f, aspect = 9f / 16f)
        val spec = ScreenLayoutSpec(
            mode = ScreenLayoutMode.COVER,
            rectX = rect.x,
            rectY = rect.y,
            rectWidth = rect.width,
            rectHeight = rect.height,
            canvasAspect = rect.aspect
        )
        val viewports = listOf(
            1080 to 1920, // 9:16 portrait
            1080 to 2400, // 20:9 tall phone
            1200 to 1600, // 3:4
            1920 to 1080  // 16:9 landscape
        )
        val legacyMvp = FloatArray(16)
        val solverMvp = FloatArray(16)
        for ((vw, vh) in viewports) {
            rect.writeMvp(legacyMvp, vw, vh)
            val solved = ScreenLayoutSolver.solve(spec, vw, vh, mirrorPolicy = ScreenMirrorPolicy.NEVER)
            solved.writeMvp(solverMvp)
            for (k in 0 until 16) {
                assertEquals("MVP[$k] mismatch at ${vw}x${vh}", legacyMvp[k], solverMvp[k], 1e-5f)
            }
            assertFalse(solved.isMirroredHorizontally)
            assertEquals(0f, solved.u0, 1e-6f)
            assertEquals(1f, solved.uScale, 1e-6f)
        }
    }

    @Test
    fun containAndStretchPreserveBoundsWithoutClippingAcrossOrientations() {
        // Contain with 9:16 authored canvas must fit entirely inside viewport in portrait, 20:9, and 16:9 landscape.
        val containSpec = ScreenLayoutSpec(
            mode = ScreenLayoutMode.CONTAIN,
            rectX = 0f,
            rectY = 0f,
            rectWidth = 1f,
            rectHeight = 1f,
            canvasAspect = 9f / 16f,
            safeArea = true
        )
        for ((vw, vh) in listOf(1080 to 1920, 1080 to 2400, 1920 to 1080)) {
            val s = ScreenLayoutSolver.solve(containSpec, vw, vh)
            val safeLeft = vw * SafeMargins.DEFAULT_INSET.left
            val safeTop = vh * SafeMargins.DEFAULT_INSET.top
            val safeRight = vw * (1f - SafeMargins.DEFAULT_INSET.right)
            val safeBottom = vh * (1f - SafeMargins.DEFAULT_INSET.bottom)
            assertTrue("dstLeft >= safeLeft at ${vw}x$vh", s.dstLeftPx >= safeLeft - 1e-3f)
            assertTrue("dstTop >= safeTop at ${vw}x$vh", s.dstTopPx >= safeTop - 1e-3f)
            assertTrue("dstRight <= safeRight at ${vw}x$vh", s.dstRightPx <= safeRight + 1e-3f)
            assertTrue("dstBottom <= safeBottom at ${vw}x$vh", s.dstBottomPx <= safeBottom + 1e-3f)
            assertEquals("Contained aspect must stay 9:16 at ${vw}x$vh", 9f / 16f, s.dstWidthPx / s.dstHeightPx, 1e-3f)
        }

        // Stretch fills safe box exactly regardless of asset aspect ratio.
        val stretchSpec = ScreenLayoutSpec(
            mode = ScreenLayoutMode.STRETCH,
            rectX = 0.1f,
            rectY = 0.2f,
            rectWidth = 0.8f,
            rectHeight = 0.5f,
            safeMargins = SafeMargins(left = 0.05f, top = 0.1f, right = 0.05f, bottom = 0.1f)
        )
        val stretched = ScreenLayoutSolver.solve(stretchSpec, 1000, 2000, assetWidth = 200, assetHeight = 200)
        // Safe box: left=50, right=950 (w=900); top=200, bottom=1800 (h=1600)
        assertEquals(50f + 90f, stretched.dstLeftPx, 1e-3f)
        assertEquals(200f + 320f, stretched.dstTopPx, 1e-3f)
        assertEquals(720f, stretched.dstWidthPx, 1e-3f)
        assertEquals(800f, stretched.dstHeightPx, 1e-3f)
    }

    @Test
    fun anchorModeHonorsPresetsIntrinsicAspectSafeMarginsAndUnitsAcrossOrientations() {
        // 2:1 badge anchored bottom-right with VIEWPORT_MIN units and safe margins.
        val spec = ScreenLayoutSpec(
            mode = ScreenLayoutMode.ANCHOR,
            anchor = ScreenAnchorPreset.BOTTOM_RIGHT,
            sizeWidth = 0.30f,
            sizeHeight = 0.30f,
            sizeUnits = ScreenSizeUnits.VIEWPORT_MIN,
            preserveAspect = true,
            offsetX = -0.02f,
            offsetY = -0.02f,
            safeArea = true
        )
        val cutoutMargins = SafeMargins(left = 0.02f, top = 0.08f, right = 0.04f, bottom = 0.07f)

        for ((vw, vh) in listOf(1080 to 1920, 1920 to 1080)) {
            val s = ScreenLayoutSolver.solve(
                layout = spec,
                viewportWidth = vw,
                viewportHeight = vh,
                assetWidth = 400,
                assetHeight = 200, // 2:1 intrinsic aspect
                runtimeSafeMargins = cutoutMargins
            )
            // Intrinsic 2:1 aspect preserved inside 0.30 * min(vw, vh) = 324px square -> 324 x 162 px
            assertEquals(324f, s.dstWidthPx, 1e-2f)
            assertEquals(162f, s.dstHeightPx, 1e-2f)
            // Right edge pinned inside max(0.03, 0.04) = 0.04 right margin, shifted left by 0.02 * 1080 = 21.6px
            val expectedRight = vw * (1f - 0.04f) - 0.02f * 1080f
            val expectedBottom = vh * (1f - 0.07f) - 0.02f * 1080f
            assertEquals(expectedRight, s.dstRightPx, 1e-2f)
            assertEquals(expectedBottom, s.dstBottomPx, 1e-2f)
        }

        // Verify TOP_LEFT vs CENTER vs BOTTOM_RIGHT ordering on 1000x1000 viewport
        val tl = ScreenLayoutSolver.solve(spec.copy(anchor = ScreenAnchorPreset.TOP_LEFT, offsetX = 0f, offsetY = 0f, safeArea = false), 1000, 1000, 200, 200)
        val ctr = ScreenLayoutSolver.solve(spec.copy(anchor = ScreenAnchorPreset.CENTER, offsetX = 0f, offsetY = 0f, safeArea = false), 1000, 1000, 200, 200)
        val br = ScreenLayoutSolver.solve(spec.copy(anchor = ScreenAnchorPreset.BOTTOM_RIGHT, offsetX = 0f, offsetY = 0f, safeArea = false), 1000, 1000, 200, 200)
        assertEquals(0f, tl.dstLeftPx, 1e-3f)
        assertEquals(0f, tl.dstTopPx, 1e-3f)
        assertEquals(350f, ctr.dstLeftPx, 1e-3f)
        assertEquals(350f, ctr.dstTopPx, 1e-3f)
        assertEquals(1000f, br.dstRightPx, 1e-3f)
        assertEquals(1000f, br.dstBottomPx, 1e-3f)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Explicit Mirroring Policies
    // ---------------------------------------------------------------------------------------------

    @Test
    fun mirrorPoliciesBehaveExplicitlyOnFrontAndRearCameras() {
        val badge = ScreenLayoutSpec(
            mode = ScreenLayoutMode.ANCHOR,
            anchor = ScreenAnchorPreset.TOP_LEFT,
            sizeWidth = 0.2f,
            sizeHeight = 0.2f,
            sizeUnits = ScreenSizeUnits.VIEWPORT_WIDTH,
            preserveAspect = false
        )

        // NEVER: unmirrored on both front and rear cameras
        val neverFront = ScreenLayoutSolver.solve(badge, 1000, 1000, mirrorPolicy = ScreenMirrorPolicy.NEVER, isFrontCamera = true)
        val neverRear = ScreenLayoutSolver.solve(badge, 1000, 1000, mirrorPolicy = ScreenMirrorPolicy.NEVER, isFrontCamera = false)
        assertFalse(neverFront.isMirroredHorizontally)
        assertEquals(0f, neverFront.dstLeftPx, 1e-3f)
        assertEquals(1f, neverFront.uScale, 1e-5f)
        assertEquals(neverRear, neverFront)

        // MATCH_CAMERA: unmirrored on rear, mirrored placement + UVs on front
        val matchRear = ScreenLayoutSolver.solve(badge, 1000, 1000, mirrorPolicy = ScreenMirrorPolicy.MATCH_CAMERA, isFrontCamera = false)
        val matchFront = ScreenLayoutSolver.solve(badge, 1000, 1000, mirrorPolicy = ScreenMirrorPolicy.MATCH_CAMERA, isFrontCamera = true)
        assertFalse(matchRear.isMirroredHorizontally)
        assertEquals(0f, matchRear.dstLeftPx, 1e-3f)
        assertTrue(matchFront.isMirroredHorizontally)
        assertEquals(800f, matchFront.dstLeftPx, 1e-3f)
        assertEquals(1000f, matchFront.dstRightPx, 1e-3f)
        assertEquals(1f, matchFront.u0, 1e-5f)
        assertEquals(-1f, matchFront.uScale, 1e-5f)

        // ALWAYS: mirrored on rear camera as well
        val alwaysRear = ScreenLayoutSolver.solve(badge, 1000, 1000, mirrorPolicy = ScreenMirrorPolicy.ALWAYS, isFrontCamera = false)
        assertTrue(alwaysRear.isMirroredHorizontally)
        assertEquals(800f, alwaysRear.dstLeftPx, 1e-3f)
        assertEquals(-1f, alwaysRear.uScale, 1e-5f)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Stage 7b Ordering, Capture vs Display-Only Ownership, and Multi-Face Single-Draw
    // ---------------------------------------------------------------------------------------------

    @Test
    fun stage7bExecutesAfterPostAndBeforeOverlayOncePerFrameWithDisplayOnlyExcludedFromCapture() {
        val effect = buildMixedStageAndMultiFaceEffect()
        val primaryFace = trackedFaceState(faceIndex = 0, isFront = true)
        val secondFace = trackedFaceState(faceIndex = 1, isFront = true)
        val primaryEval = SceneEvaluator(maxNodes = 64)
        val secondEval = SceneEvaluator(maxNodes = 64)
        val secondEffect = effect.newRuntimeInstance()

        evaluateInstance(effect, primaryFace, primaryEval)
        evaluateInstance(secondEffect, secondFace, secondEval)

        val renderGraph = RenderGraph()
        // Recording / SingleScene pass: renderOverlayNodes = false excludes DISPLAY_ONLY from $scene
        renderGraph.render(
            effect = effect,
            faceState = primaryFace,
            evaluator = primaryEval,
            viewportWidth = 1080,
            viewportHeight = 1920,
            renderOverlayNodes = false,
            additionalInstances = listOf(FaceRenderInstance(secondEffect, secondFace, secondEval))
        )

        // 1. Verify exact Stage 7b placement: POST_NODES -> CAPTURE_SCREEN_NODES -> OVERLAY_NODES -> FINAL_OUTPUT
        val passOrder = renderGraph.lastPassOrder
        val postIdx = passOrder.indexOf(RenderGraph.RenderPass.POST_NODES)
        val captureScreenIdx = passOrder.indexOf(RenderGraph.RenderPass.CAPTURE_SCREEN_NODES)
        val overlayIdx = passOrder.indexOf(RenderGraph.RenderPass.OVERLAY_NODES)
        val finalIdx = passOrder.indexOf(RenderGraph.RenderPass.FINAL_OUTPUT)
        assertTrue("POST_NODES must precede CAPTURE_SCREEN_NODES: $passOrder", postIdx in 0 until captureScreenIdx)
        assertTrue("CAPTURE_SCREEN_NODES must precede OVERLAY_NODES: $passOrder", captureScreenIdx < overlayIdx)
        assertTrue("OVERLAY_NODES must precede FINAL_OUTPUT: $passOrder", overlayIdx < finalIdx)

        // 2. Verify node ordering and ownership inside $scene (capture target):
        // - face_hat renders TWICE (once per face)
        // - pre_screen_sprite renders ONCE (PRE_POST, Stage 6)
        // - post_capture_badge + post_capture_frame render ONCE each in renderOrder (Stage 7b)
        // - display_hud and display_screen_sprite are EXCLUDED from $scene
        val rendered = renderGraph.lastRenderedNodeIds
        assertEquals("Face-anchored hat must render once per tracked face (2x)", 2, rendered.count { it == "face_hat" })
        assertEquals("PRE_POST capture screen sprite must render once per frame", 1, rendered.count { it == "pre_screen_sprite" })
        assertEquals("POST_POST capture frame must render once per frame", 1, rendered.count { it == "post_capture_frame" })
        assertEquals("POST_POST capture badge must render once per frame", 1, rendered.count { it == "post_capture_badge" })
        assertFalse("DISPLAY_ONLY legacy overlay must be excluded from scene", rendered.contains("display_hud"))
        assertFalse("DISPLAY_ONLY screen sprite must be excluded from scene", rendered.contains("display_screen_sprite"))

        assertEquals(
            "Stage 7b must execute in ascending renderOrder",
            listOf("post_capture_frame", "post_capture_badge"),
            renderGraph.lastCaptureScreenNodeIds
        )
        assertEquals(2, renderGraph.lastRenderedCaptureScreenCount)
        assertEquals(0, renderGraph.lastRenderedOverlayCount)
        assertTrue(
            "PRE_POST sprite must render before POST_POST Stage 7b nodes",
            rendered.indexOf("pre_screen_sprite") < rendered.indexOf("post_capture_frame")
        )

        // 3. Display-only pass renders ONLY DISPLAY_ONLY nodes (legacy overlay + DISPLAY_ONLY screen sprite)
        val overlayCount = renderGraph.renderOverlayOnly(
            effect = effect,
            faceState = primaryFace,
            evaluator = primaryEval,
            viewportWidth = 1080,
            viewportHeight = 1920
        )
        assertEquals(2, overlayCount)
        assertEquals(1, renderGraph.lastRenderedNodeIds.count { it == "display_hud" })
        assertEquals(1, renderGraph.lastRenderedNodeIds.count { it == "display_screen_sprite" })
        // Stage 7b capture nodes must NOT be re-rendered in display-only pass
        assertEquals(1, renderGraph.lastRenderedNodeIds.count { it == "post_capture_frame" })
    }

    @Test
    fun legacyPackagesWithoutPostPostScreenNodesPreserveExact9StageContractAndLowering() {
        val manifest = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "ssp2_legacy_overlay",
              "name": "Legacy Overlay",
              "assets": [
                { "id": "tex_frame", "type": "image", "path": "assets/frame.png" }
              ],
              "materials": {
                "mat_ov": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex_frame" } }
              },
              "nodes": [
                { "id": "grade", "type": "post", "effect": "colorGrade" },
                { "id": "ov", "type": "overlay", "material": "mat_ov", "fit": "contain", "safeArea": true }
              ]
            }
            """.trimIndent()
        )
        val compiled = Compiler.compile(manifest, dummyPkgDir)
        assertFalse("SS-P1 preserved: pure colorGrade + overlay requires no face tracking", compiled.requiresFaceTracking)

        val ovComp = compiled.nodes[1].screenComposition
        assertNotNull("Legacy overlay must lower to CompiledScreenComposition", ovComp)
        assertEquals(ScreenCompositionTarget.DISPLAY_ONLY, ovComp!!.target)
        assertEquals(ScreenCompositionStage.DISPLAY_AFTER_PRESENT, ovComp.stage)
        assertEquals(ScreenLifecycleScope.ALWAYS, ovComp.lifecycleScope)
        assertEquals(ScreenMirrorPolicy.NEVER, ovComp.mirrorPolicy)
        assertEquals(ScreenLayoutMode.CONTAIN, ovComp.layout.mode)
        assertTrue(ovComp.layout.safeArea)

        // Exact 9-stage contract preserved (no CAPTURE_SCREEN_NODES inserted for legacy packages).
        val eval = SceneEvaluator(maxNodes = 64)
        evaluateInstance(compiled, FaceState.EMPTY, eval)
        val graph = RenderGraph()
        graph.render(compiled, FaceState.EMPTY, eval, viewportWidth = 1080, viewportHeight = 1920)
        assertEquals(
            listOf(
                RenderGraph.RenderPass.CAMERA_FRAME,
                RenderGraph.RenderPass.CAMERA_PIXEL_PASSES,
                RenderGraph.RenderPass.CLEAR_DEPTH,
                RenderGraph.RenderPass.OCCLUDERS,
                RenderGraph.RenderPass.OPAQUE_NODES,
                RenderGraph.RenderPass.TRANSPARENT_NODES,
                RenderGraph.RenderPass.POST_NODES,
                RenderGraph.RenderPass.OVERLAY_NODES,
                RenderGraph.RenderPass.FINAL_OUTPUT
            ),
            graph.lastPassOrder
        )
        // SS-08: SpriteRenderer.computeOverlayPlacement matches ScreenLayoutSolver identically
        val legacyPlacement = SpriteRenderer.computeOverlayPlacement(1080, 1920, 600, 300, fit = "contain", safeArea = true)
        val solved = ScreenLayoutSolver.solve(ovComp.layout, 1080, 1920, 600, 300)
        assertEquals(solved.dstLeftPx, legacyPlacement.dstLeftPx, 1e-4f)
        assertEquals(solved.dstTopPx, legacyPlacement.dstTopPx, 1e-4f)
        assertEquals(solved.dstRightPx, legacyPlacement.dstRightPx, 1e-4f)
        assertEquals(solved.dstBottomPx, legacyPlacement.dstBottomPx, 1e-4f)
        assertFalse(legacyPlacement.isMirroredHorizontally)
    }

    @Test
    fun ssP1PreservedForPostPostCaptureScreenNodesWithoutFaceAndAcrossCameraSwitch() {
        val effect = buildMixedStageAndMultiFaceEffect()
        // Re-analyze with SS-P1 analyzer to verify hybrid effect flags
        val analysis = FaceTrackingDependencyAnalyzer.analyze(
            nodes = effect.nodes,
            materials = effect.materials,
            passGraph = effect.passGraph,
            maskDefs = effect.maskDefs,
            signalBus = effect.signalBus,
            behaviorRunner = effect.behaviorRunner,
            propertySlots = effect.propertySlots
        )
        assertTrue("Hybrid effect has face_hat so requires tracking", analysis.requiresFaceTracking)
        assertTrue("Hybrid effect has face-independent screen nodes", analysis.hasFaceIndependentNodes)
        // Index 0 = face_hat (follows face), indices 1..5 = global post / ALWAYS screen nodes
        assertTrue(analysis.nodeFollowsFaceLifecycle[0])
        assertFalse(analysis.nodeFollowsFaceLifecycle[1]) // pre_screen_sprite (ALWAYS)
        assertFalse(analysis.nodeFollowsFaceLifecycle[2]) // grade (global post)
        assertFalse(analysis.nodeFollowsFaceLifecycle[3]) // post_capture_frame (ALWAYS)
        assertFalse(analysis.nodeFollowsFaceLifecycle[4]) // post_capture_badge (ALWAYS)
        assertFalse(analysis.nodeFollowsFaceLifecycle[5]) // display_hud (ALWAYS)

        val analyzedEffect = effect.copy(
            requiresPose = analysis.requiresPose,
            requiredLandmarkCount = analysis.requiredLandmarkCount,
            requiresBlendshapes = analysis.requiresBlendshapes,
            requiresIris = analysis.requiresIris,
            requestedBlendshapes = analysis.requestedBlendshapes,
            nodeFollowsFaceLifecycle = analysis.nodeFollowsFaceLifecycle,
            hasFaceIndependentNodes = analysis.hasFaceIndependentNodes
        )

        val graph = RenderGraph()
        val eval = SceneEvaluator(maxNodes = 64)
        val surface = SingleSceneCompositionSurface(graph, eval)
        surface.onSurfaceCreated(1080, 1920)
        surface.activeEffect = analyzedEffect
        // Simulate lens switch (awaitingFreshCameraTracking = true) with no face tracked
        surface.onCameraConfigChanged(isFrontCamera = false, rotationDegrees = 0, cameraGeneration = 2L)
        surface.renderFrame(FaceState.EMPTY, dtSec = 0.016f, renderTimeSec = 1.0f, nowMs = 1000L)

        assertFalse("face_hat must remain suppressed during lens switch", eval.isNodeVisible[0])
        assertTrue("POST_POST capture frame must render across lens switch without face", eval.isNodeVisible[3])
        assertTrue("Stage 7b must execute without face during lens switch", graph.lastPassOrder.contains(RenderGraph.RenderPass.CAPTURE_SCREEN_NODES))
        assertEquals(listOf("post_capture_frame", "post_capture_badge"), graph.lastCaptureScreenNodeIds)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun evaluateInstance(effect: CompiledEffect, faceState: FaceState, evaluator: SceneEvaluator) {
        effect.signalBus.evaluate(faceState, 0.5f)
        effect.behaviorRunner.step(
            dt = 0.016f,
            signalBus = effect.signalBus,
            faceState = faceState,
            slots = effect.propertySlots,
            nowMs = 500L,
            nodeFollowsFaceLifecycle = effect.effectiveNodeFollowsFaceLifecycle()
        )
        evaluator.evaluate(effect, faceState, effect.propertySlots)
    }

    private fun buildMixedStageAndMultiFaceEffect(): CompiledEffect {
        val baseManifest = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "ssp2_mixed_stages",
              "name": "SS-P2 Mixed Stages",
              "assets": [
                { "id": "tex_frame", "type": "image", "path": "assets/frame.png" }
              ],
              "materials": {
                "mat_alpha": {
                  "template": "unlit@1",
                  "blend": "alpha",
                  "depthTest": false,
                  "depthWrite": false,
                  "params": { "map": "tex_frame" }
                }
              },
              "nodes": [
                { "id": "face_hat", "type": "model", "anchor": "forehead" },
                { "id": "grade", "type": "post", "effect": "colorGrade" },
                { "id": "display_hud", "type": "overlay", "material": "mat_alpha" }
              ]
            }
            """.trimIndent()
        )
        val compiled = Compiler.compile(baseManifest, dummyPkgDir)
        val matId = "mat_alpha"
        val existingAsset = compiled.assets["tex_frame"]!!
        val assets = compiled.assets + ("tex_frame" to existingAsset.copy(width = 1080, height = 1920))

        val hat = compiled.nodes[0].copy(index = 0, renderOrder = 1)
        val grade = compiled.nodes[1].copy(index = 2, renderOrder = 3)
        val displayHud = compiled.nodes[2].copy(index = 5, renderOrder = 30)

        fun screenSprite(
            index: Int,
            id: String,
            renderOrder: Int,
            composition: CompiledScreenComposition
        ): CompiledNode = displayHud.copy(
            index = index,
            id = id,
            type = "sprite",
            materialId = matId,
            spriteAssetId = "tex_frame",
            renderOrder = renderOrder,
            captureScreenRect = null,
            screenComposition = composition
        )

        val preScreen = screenSprite(
            index = 1,
            id = "pre_screen_sprite",
            renderOrder = 2,
            composition = CompiledScreenComposition(
                target = ScreenCompositionTarget.CAPTURE,
                stage = ScreenCompositionStage.PRE_POST,
                lifecycleScope = ScreenLifecycleScope.ALWAYS,
                mirrorPolicy = ScreenMirrorPolicy.NEVER,
                layout = ScreenLayoutSpec(mode = ScreenLayoutMode.CONTAIN, canvasAspect = 9f / 16f)
            )
        )
        val postCaptureFrame = screenSprite(
            index = 3,
            id = "post_capture_frame",
            renderOrder = 10,
            composition = CompiledScreenComposition.forCapturePostScreen(
                layout = ScreenLayoutSpec(mode = ScreenLayoutMode.COVER, safeArea = false),
                lifecycleScope = ScreenLifecycleScope.ALWAYS,
                mirrorPolicy = ScreenMirrorPolicy.NEVER
            )
        )
        val postCaptureBadge = screenSprite(
            index = 4,
            id = "post_capture_badge",
            renderOrder = 20,
            composition = CompiledScreenComposition.forCapturePostScreen(
                layout = ScreenLayoutSpec(
                    mode = ScreenLayoutMode.ANCHOR,
                    anchor = ScreenAnchorPreset.BOTTOM_RIGHT,
                    sizeWidth = 0.25f,
                    sizeHeight = 0.12f,
                    sizeUnits = ScreenSizeUnits.VIEWPORT_MIN,
                    safeArea = true
                ),
                lifecycleScope = ScreenLifecycleScope.ALWAYS,
                mirrorPolicy = ScreenMirrorPolicy.NEVER
            )
        )
        val displayScreenSprite = screenSprite(
            index = 6,
            id = "display_screen_sprite",
            renderOrder = 40,
            composition = CompiledScreenComposition(
                target = ScreenCompositionTarget.DISPLAY_ONLY,
                stage = ScreenCompositionStage.DISPLAY_AFTER_PRESENT,
                lifecycleScope = ScreenLifecycleScope.ALWAYS,
                mirrorPolicy = ScreenMirrorPolicy.NEVER,
                layout = ScreenLayoutSpec(
                    mode = ScreenLayoutMode.ANCHOR,
                    anchor = ScreenAnchorPreset.TOP_LEFT,
                    sizeWidth = 0.15f,
                    sizeHeight = 0.15f,
                    sizeUnits = ScreenSizeUnits.VIEWPORT_MIN
                )
            )
        )

        val nodes = listOf(hat, preScreen, grade, postCaptureFrame, postCaptureBadge, displayHud, displayScreenSprite)
        val slots = com.example.engine.scene.PropertySlots(nodes.size)
        val runner = com.example.engine.scene.BehaviorRunner(emptyList(), emptyList(), emptyList(), emptyList(), nodes.size)
        val analysis = FaceTrackingDependencyAnalyzer.analyze(
            nodes = nodes,
            materials = compiled.materials,
            passGraph = compiled.passGraph,
            maskDefs = compiled.maskDefs,
            signalBus = compiled.signalBus,
            behaviorRunner = runner,
            propertySlots = slots
        )
        return compiled.copy(
            nodes = nodes,
            assets = assets,
            behaviorRunner = runner,
            propertySlots = slots,
            requiresPose = analysis.requiresPose,
            requiredLandmarkCount = analysis.requiredLandmarkCount,
            requiresBlendshapes = analysis.requiresBlendshapes,
            requiresIris = analysis.requiresIris,
            requestedBlendshapes = analysis.requestedBlendshapes,
            nodeFollowsFaceLifecycle = analysis.nodeFollowsFaceLifecycle,
            hasFaceIndependentNodes = analysis.hasFaceIndependentNodes
        )
    }

    private fun trackedFaceState(faceIndex: Int, isFront: Boolean): FaceState {
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[14] = -0.5f
        return FaceState(
            lifecycle = FaceLifecycle.State.TRACKING,
            isVisible = true,
            fadeWeight = 1f,
            poseMatrix = pose,
            faceWidth = 0.14f,
            isFrontCamera = isFront,
            faceIndex = faceIndex,
            timestampNs = 1_000_000_000L,
            acquisitionTimeNs = 1_000_000_000L
        )
    }
}
