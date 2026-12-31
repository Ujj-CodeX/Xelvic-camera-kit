package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.RenderGraph
import com.example.engine.render.RtMemoryBudget
import com.example.engine.render.SingleSceneCompositionSurface
import com.example.engine.render.SpriteRenderer
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * SS-P4 regression suite covering:
 * - SS-11: Accurate `requiresCameraCopy` derivation and lazy `cameraCopyFbo` path in `SingleSceneCompositionSurface`.
 * - SS-12: Direct FBO 0 display-only overlay rendering with zero `overlayFbo` allocation.
 * - SS-13: Accurate `RtMemoryBudget` modeling (no phantom post/mask bytes on canonical graphs without them,
 *   and `cameraCopyBytes` budgeted iff `$camera` is read).
 * - SS-14: Per-program cached uniform locations in `SpriteRenderer` with context-loss invalidation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SsP4EfficiencyAndBudgetUnitTest {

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
        dummyPkgDir = File(context.cacheDir, "ssp4_shared").apply {
            deleteRecursively()
            mkdirs()
        }
        File(dummyPkgDir, "assets").mkdirs()
        File(dummyPkgDir, "assets/tex.png").writeBytes(realPng)
    }

    @Test
    fun ss11_lazyCameraCopyEnabledOnlyWhenEffectReadsCamera() {
        val pureGrade = Compiler.compile(
            JSONObject(
                """
                {
                  "schema": "xfilter/3",
                  "id": "ssp4_grade_only",
                  "name": "Grade Only",
                  "nodes": [
                    { "id": "grade", "type": "post", "effect": "colorGrade" }
                  ]
                }
                """.trimIndent()
            ),
            dummyPkgDir
        )
        assertFalse("Global colorGrade reads scene, not cameraCopy", pureGrade.effectiveRequiresCameraCopy())

        val alphaFacePaint = Compiler.compile(
            JSONObject(
                """
                {
                  "schema": "xfilter/3",
                  "id": "ssp4_alpha_paint",
                  "name": "Alpha Paint",
                  "assets": [
                    { "id": "tex", "type": "image", "path": "assets/tex.png" }
                  ],
                  "materials": {
                    "mat_paint": { "template": "faceTexture@1", "blend": "alpha", "params": { "map": "tex" } }
                  },
                  "nodes": [
                    { "id": "paint", "type": "faceMesh", "material": "mat_paint" }
                  ]
                }
                """.trimIndent()
            ),
            dummyPkgDir
        )
        assertFalse("Alpha faceTexture does not sample cameraCopy", alphaFacePaint.effectiveRequiresCameraCopy())

        val softLightFacePaint = Compiler.compile(
            JSONObject(
                """
                {
                  "schema": "xfilter/3",
                  "id": "ssp4_softlight_paint",
                  "name": "SoftLight Paint",
                  "assets": [
                    { "id": "tex", "type": "image", "path": "assets/tex.png" }
                  ],
                  "materials": {
                    "mat_paint": { "template": "faceTexture@1", "blend": "softLight", "params": { "map": "tex" } }
                  },
                  "nodes": [
                    { "id": "paint", "type": "faceMesh", "material": "mat_paint" }
                  ]
                }
                """.trimIndent()
            ),
            dummyPkgDir
        )
        assertTrue("softLight faceTexture requires cameraCopy", softLightFacePaint.effectiveRequiresCameraCopy())

        val customCameraPass = Compiler.compile(
            JSONObject(
                """
                {
                  "schema": "xfilter/3",
                  "id": "ssp4_custom_cam_read",
                  "name": "Custom Camera Read",
                  "passes": [
                    { "id": "p_cam", "template": "pass.grain@1", "reads": ["${'$'}camera"], "writes": "${'$'}scene" }
                  ],
                  "nodes": []
                }
                """.trimIndent()
            ),
            dummyPkgDir
        )
        assertTrue("Custom pass reading camera requires cameraCopy", customCameraPass.effectiveRequiresCameraCopy())

        // Verify SingleSceneCompositionSurface Pass 1 toggles lazy camera copy accurately across switches
        val surface = SingleSceneCompositionSurface(RenderGraph(), SceneEvaluator(maxNodes = 64))
        surface.onSurfaceCreated(1080, 1920)

        // Normal camera (activeEffect == null)
        surface.activeEffect = null
        surface.renderFrame(FaceState.EMPTY, 0.016f, 0.1f, 100L)
        assertFalse("Normal camera must not use cameraCopy", surface.lastFrameUsedCameraCopy)
        assertEquals(0L, surface.estimatedCameraCopyBytes)

        // Pure grade
        surface.activeEffect = pureGrade
        surface.renderFrame(FaceState.EMPTY, 0.016f, 0.2f, 200L)
        assertFalse("Pure colorGrade must not use cameraCopy", surface.lastFrameUsedCameraCopy)
        assertEquals(0L, surface.estimatedCameraCopyBytes)

        // Camera-reading effect
        surface.activeEffect = softLightFacePaint
        surface.renderFrame(FaceState.EMPTY, 0.016f, 0.3f, 300L)
        assertTrue("softLight faceTexture must request cameraCopy", surface.lastFrameUsedCameraCopy)

        // Switch back to pure grade -> cameraCopy disabled again
        surface.activeEffect = pureGrade
        surface.renderFrame(FaceState.EMPTY, 0.016f, 0.4f, 400L)
        assertFalse("Switching back must disable cameraCopy", surface.lastFrameUsedCameraCopy)
        assertEquals(0L, surface.estimatedCameraCopyBytes)
    }

    @Test
    fun ss12_displayOnlyOverlayAllocatesZeroOverlayFboAndStaysOutOfScene() {
        val effect = Compiler.compile(
            JSONObject(
                """
                {
                  "schema": "xfilter/3",
                  "id": "ssp4_overlay_direct",
                  "name": "Overlay Direct",
                  "assets": [
                    { "id": "tex", "type": "image", "path": "assets/tex.png" }
                  ],
                  "materials": {
                    "mat_ov": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } }
                  },
                  "nodes": [
                    { "id": "grade", "type": "post", "effect": "colorGrade" },
                    { "id": "hud", "type": "overlay", "material": "mat_ov" }
                  ]
                }
                """.trimIndent()
            ),
            dummyPkgDir
        )
        val graph = RenderGraph()
        val surface = SingleSceneCompositionSurface(graph, SceneEvaluator(maxNodes = 64))
        assertTrue("Path B keeps display-only overlay separated from scene/capture", surface.separatesOverlayTarget)
        surface.onSurfaceCreated(1080, 1920)
        surface.activeEffect = effect
        surface.renderFrame(FaceState.EMPTY, 0.016f, 0.5f, 500L)

        assertEquals("SS-12 must allocate zero overlayFbo bytes", 0L, surface.estimatedOverlayFboBytes)
        assertFalse("Display-only overlay must not enter sceneFbo", graph.lastRenderedNodeIds.contains("hud"))
    }

    @Test
    fun ss13_rtMemoryBudgetOmitsPhantomPostAndMasksAndChargesCameraCopyOnlyWhenUsed() {
        // 1. Canonical graph with only an overlay: no post ping-pong, no region mask, no cameraCopy
        val overlayOnlyManifest = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "ssp4_budget_overlay_only",
              "name": "Overlay Only",
              "assets": [
                { "id": "tex", "type": "image", "path": "assets/tex.png" }
              ],
              "materials": {
                "mat_ov": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } }
              },
              "nodes": [
                { "id": "hud", "type": "overlay", "material": "mat_ov" }
              ],
              "budgets": {
                "maxRenderTargetBytes": 18000000
              }
            }
            """.trimIndent()
        )
        val overlayModel = PackageValidator.buildRtBudgetModel(JSONObject(), overlayOnlyManifest)
        val overlayBreakdown = overlayModel.estimateAt()
        assertEquals("No post nodes => 0 post ping-pong bytes", 0L, overlayBreakdown.postPingPongBytes)
        assertEquals("No camera-pixel/mask nodes => 0 mask bytes", 0L, overlayBreakdown.maskBytes)
        assertEquals("No camera reads => 0 cameraCopy bytes", 0L, overlayBreakdown.cameraCopyBytes)
        assertTrue(
            "Tight 18 MB RT budget must now pass without phantom post/mask bytes",
            PackageValidator.validateManifest(overlayOnlyManifest).isValid
        )

        // 2. Canonical graph WITH post node (colorGrade) -> charges post ping-pong, 0 mask, 0 cameraCopy
        val gradeManifest = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "ssp4_budget_grade",
              "name": "Grade",
              "nodes": [
                { "id": "grade", "type": "post", "effect": "colorGrade" }
              ]
            }
            """.trimIndent()
        )
        val gradeBreakdown = PackageValidator.buildRtBudgetModel(JSONObject(), gradeManifest).estimateAt()
        val expected1080pRgba8 = RtMemoryBudget.REFERENCE_WIDTH.toLong() * RtMemoryBudget.REFERENCE_HEIGHT.toLong() * 4L
        assertEquals(expected1080pRgba8, gradeBreakdown.postPingPongBytes)
        assertEquals(0L, gradeBreakdown.maskBytes)
        assertEquals(0L, gradeBreakdown.cameraCopyBytes)

        // 3. Canonical graph WITH softLight faceMesh -> charges $mask:regions AND cameraCopyFbo
        val softLightManifest = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "ssp4_budget_softlight",
              "name": "SoftLight",
              "assets": [
                { "id": "tex", "type": "image", "path": "assets/tex.png" }
              ],
              "materials": {
                "mat_paint": { "template": "faceTexture@1", "blend": "softLight", "params": { "map": "tex" } }
              },
              "nodes": [
                { "id": "paint", "type": "faceMesh", "material": "mat_paint" }
              ]
            }
            """.trimIndent()
        )
        val slBreakdown = PackageValidator.buildRtBudgetModel(JSONObject(), softLightManifest).estimateAt()
        assertEquals(0L, slBreakdown.postPingPongBytes)
        assertTrue("faceMesh must budget region mask", slBreakdown.maskBytes > 0L)
        assertEquals("softLight faceTexture must budget cameraCopyFbo", expected1080pRgba8, slBreakdown.cameraCopyBytes)
        assertTrue(slBreakdown.describe().contains("camera copy"))
    }

    @Test
    fun ss14_spriteRendererCachesUniformLocationsPerProgramAndInvalidatesOnReset() {
        val renderer = SpriteRenderer()
        assertEquals(0, renderer.uniformLookupMissCount)

        // Invoke resolveUniformLocations indirectly via reflection-free internal helper check or direct cache path:
        // In headless Robolectric without a real GL program, vao == 0 short-circuits GL draw calls;
        // verify cache invalidation & lookup miss tracking via package-visible invalidateUniformCache + resolve test seam.
        val method = SpriteRenderer::class.java.getDeclaredMethod("resolveUniformLocations", Int::class.javaPrimitiveType)
        method.isAccessible = true

        // First lookup for program 11 -> 1 miss
        method.invoke(renderer, 11)
        assertEquals(1, renderer.uniformLookupMissCount)
        // Repeated lookups for program 11 -> 0 additional misses
        method.invoke(renderer, 11)
        method.invoke(renderer, 11)
        assertEquals(1, renderer.uniformLookupMissCount)

        // Lookup for program 22 -> 1 additional miss (total 2)
        method.invoke(renderer, 22)
        assertEquals(2, renderer.uniformLookupMissCount)
        // Switching back to program 11 hits map cache -> still 2 misses
        method.invoke(renderer, 11)
        assertEquals(2, renderer.uniformLookupMissCount)

        // Context recreation (`release` / `init`) invalidates cache -> next lookup re-resolves
        renderer.release()
        method.invoke(renderer, 11)
        assertEquals(3, renderer.uniformLookupMissCount)
    }
}
