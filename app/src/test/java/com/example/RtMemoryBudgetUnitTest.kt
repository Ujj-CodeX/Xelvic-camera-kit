package com.example

import com.example.engine.pkg.PackageValidator
import com.example.engine.render.RtMemoryBudget
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A1.6 — render-target memory budget.
 *
 * The model terms are asserted against the same numbers the allocating code uses (per-pixel costs
 * from `RtPool.RtFormat`/`GlDepthFormat`, capacities from `OitPolicy`/`MsaaPolicy`/
 * `PostRenderer.MAX_PING_PONG_TARGETS`), and the validator wiring is asserted end to end so a term
 * cannot be computed correctly but never applied.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RtMemoryBudgetUnitTest {

    private companion object {
        const val SCENE = "\$scene"

        // Reference viewport of the budget contract.
        val PX_FULL = RtMemoryBudget.pixelsOf(1.0f)      // 1080 x 1920
        val PX_HALF = RtMemoryBudget.pixelsOf(0.5f)      // 540 x 960
        val PX_QUARTER = RtMemoryBudget.pixelsOf(0.25f)  // 270 x 480
        const val MB = 1024L * 1024L
        const val BUDGET = 128L * MB
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Declared targets
    // ---------------------------------------------------------------------------------------------

    @Test
    fun declaredTargets_useTheTracedPerPixelCosts() {
        val scene = RtMemoryBudget.DeclaredTarget(SCENE, bytesPerPixel = 4, scale = 1.0f, withDepth = true)
        val hdr = RtMemoryBudget.DeclaredTarget("hdr", bytesPerPixel = 8, scale = 0.5f, withDepth = false)
        val r8 = RtMemoryBudget.DeclaredTarget("mask_rt", bytesPerPixel = 1, scale = 0.5f, withDepth = true)

        val breakdown = RtMemoryBudget.estimate(
            declared = listOf(scene, hdr, r8),
            sceneAa = RtMemoryBudget.SceneAa.OFF,
            sceneMsaaSamples = 1,
            oitRequested = false,
            postChains = emptyList(),
            maskIds = emptySet()
        )

        val expected = PX_FULL * 4 +               // RGBA8 colour
            PX_FULL * 4 +                          // D24 depth (GlDepthFormat.BYTES_PER_PIXEL)
            PX_HALF * 8 +                          // RGBA16F, no depth
            PX_HALF * 1 +                          // R8
            PX_HALF * 4                            // D24 on the R8 target
        assertEquals(expected, breakdown.declaredBytes)
        assertEquals(expected, breakdown.totalBytes)
    }

    @Test
    fun sceneTarget_isBudgetedAtTheRenderSizeNotTheDeclaredScale() {
        // The live `$scene` target is acquired with scaleFactor = 1.0f
        // (CompositionSurface.ensureSceneFbo), so a declared scale does not shrink it. Named RTs are
        // scaled in RenderGraph.renderCameraContent, so theirs does apply.
        val scaled = listOf(
            RtMemoryBudget.DeclaredTarget(SCENE, bytesPerPixel = 4, scale = 0.5f, withDepth = true),
            RtMemoryBudget.DeclaredTarget("ui_rt", bytesPerPixel = 4, scale = 0.5f, withDepth = true)
        )
        val breakdown = RtMemoryBudget.estimate(
            declared = scaled,
            sceneAa = RtMemoryBudget.SceneAa.OFF,
            sceneMsaaSamples = 1,
            oitRequested = false,
            postChains = emptyList(),
            maskIds = emptySet()
        )
        assertEquals("scene stays full-size, named RT is scaled", PX_FULL * 8 + PX_HALF * 8, breakdown.declaredBytes)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. MSAA (F1)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun msaaAttachments_multiplyByTheResolvedSampleCount() {
        val declared = listOf(
            RtMemoryBudget.DeclaredTarget(SCENE, bytesPerPixel = 4, scale = 1.0f, withDepth = true)
        )
        fun aaBytes(samples: Int) = RtMemoryBudget.estimate(
            declared = declared,
            sceneAa = RtMemoryBudget.SceneAa.MSAA,
            sceneMsaaSamples = samples,
            oitRequested = false,
            postChains = emptyList(),
            maskIds = emptySet()
        ).aaBytes

        // CompositionSurface.ensureSceneMsaa: multisampled RGBA8 colour + multisampled D24.
        assertEquals(PX_FULL * 8 * 2, aaBytes(2))
        assertEquals(PX_FULL * 8 * 4, aaBytes(4))
        assertEquals("samples below MsaaPolicy.MIN_SAMPLES add no attachment", 0L, aaBytes(1))
    }

    @Test
    fun msaaResolveDestination_isNotDoubleCounted() {
        // The declared `$scene` target is the single-sample resolve destination, already counted in
        // the declared term; MSAA attachments are the only extra.
        val breakdown = RtMemoryBudget.estimate(
            declared = listOf(
                RtMemoryBudget.DeclaredTarget(SCENE, bytesPerPixel = 4, scale = 1.0f, withDepth = true)
            ),
            sceneAa = RtMemoryBudget.SceneAa.MSAA,
            sceneMsaaSamples = 4,
            oitRequested = false,
            postChains = emptyList(),
            maskIds = emptySet()
        )
        assertEquals("one single-sample scene target", PX_FULL * 8, breakdown.declaredBytes)
        assertEquals("four multisampled attachments on top", PX_FULL * 8 * 4, breakdown.aaBytes)
    }

    @Test
    fun msaaAndTaa_areMutuallyExclusiveInTheBudget() {
        val declared = listOf(
            RtMemoryBudget.DeclaredTarget(SCENE, bytesPerPixel = 4, scale = 1.0f, withDepth = true)
        )
        // A TAA target that also declares 4x MSAA keeps it as the demotion fallback: MSAA and TAA
        // cannot be active together (MsaaPolicy.resolveSamples returns 1 while TAA is active), so the
        // budget takes the larger term — never their sum.
        val taaWithFallback = RtMemoryBudget.estimate(
            declared = declared,
            sceneAa = RtMemoryBudget.SceneAa.TAA,
            sceneMsaaSamples = 4,
            oitRequested = false,
            postChains = emptyList(),
            maskIds = emptySet()
        )
        val msaaTerm = PX_FULL * 8 * 4
        val taaTerm = PX_FULL * RtMemoryBudget.TAA_BYTES_PER_PIXEL
        assertEquals(maxOf(msaaTerm, taaTerm), taaWithFallback.aaBytes)
        assertTrue("must not sum both AA paths", taaWithFallback.aaBytes < msaaTerm + taaTerm)
        assertEquals(RtMemoryBudget.SceneAa.MSAA, taaWithFallback.sceneAa)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Internal buffers (F2)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun taaSamples_areNotAddedToTheTaaTerm() {
        val declared = listOf(
            RtMemoryBudget.DeclaredTarget(SCENE, bytesPerPixel = 4, scale = 1.0f, withDepth = true)
        )
        // TaaRenderer.ensureTargets: velocity RGBA16F + resolve RGBA8 + 2x history RGBA16F, all at
        // the render size. Its depth attachment is the declared `$scene` depth texture — shared, so
        // the TAA term adds no depth bytes.
        val taa = RtMemoryBudget.estimate(
            declared = declared,
            sceneAa = RtMemoryBudget.SceneAa.TAA,
            sceneMsaaSamples = 1,
            oitRequested = false,
            postChains = emptyList(),
            maskIds = emptySet()
        )
        assertEquals(28, RtMemoryBudget.TAA_BYTES_PER_PIXEL)
        assertEquals(PX_FULL * 28, taa.aaBytes)
        assertEquals(RtMemoryBudget.SceneAa.TAA, taa.sceneAa)
    }

    @Test
    fun oitLayers_matchFourColourPlusDepthTargets() {
        val declared = listOf(
            RtMemoryBudget.DeclaredTarget(SCENE, bytesPerPixel = 4, scale = 1.0f, withDepth = true)
        )
        fun oitBytes(requested: Boolean) = RtMemoryBudget.estimate(
            declared = declared,
            sceneAa = RtMemoryBudget.SceneAa.OFF,
            sceneMsaaSamples = 1,
            oitRequested = requested,
            postChains = emptyList(),
            maskIds = emptySet()
        ).oitBytes

        // OitRenderer.ensureTargets: OitPolicy.MAX_LAYERS x (RGBA8 colour + D24 depth) at the viewport.
        assertEquals(32, RtMemoryBudget.OIT_BYTES_PER_PIXEL)
        assertEquals(PX_FULL * 32, oitBytes(true))
        assertEquals("no oitLayers, no OIT buffers", 0L, oitBytes(false))
    }

    @Test
    fun postPingPong_isOneTexturePerCacheKeyAndCappedAtTheCacheCapacity() {
        // Six chains at distinct sizes => six cache keys; PostRenderer.resize evicts beyond the cap,
        // so only that many are resident.
        val scales = listOf(1.0f, 0.75f, 0.5f, 0.375f, 0.25f, 0.125f)
        val chains = scales.map {
            RtMemoryBudget.PostChain(label = "cam$it", scale = it, bytesPerPixel = 4)
        }
        val breakdown = RtMemoryBudget.estimate(
            declared = emptyList(),
            sceneAa = RtMemoryBudget.SceneAa.OFF,
            sceneMsaaSamples = 1,
            oitRequested = false,
            postChains = chains,
            maskIds = emptySet()
        )
        assertEquals(4, com.example.engine.render.PostRenderer.MAX_PING_PONG_TARGETS)
        val resident = scales.take(com.example.engine.render.PostRenderer.MAX_PING_PONG_TARGETS)
            .sumOf { RtMemoryBudget.pixelsOf(it) * 4 }
        assertEquals(resident, breakdown.postPingPongBytes)
    }

    @Test
    fun postPingPong_chainsSharingACacheKey_areNotDoubleCounted() {
        // Two chains at the same size and format resolve to one (width, height, format) key, which
        // the LRU cache holds once.
        val shared = listOf(
            RtMemoryBudget.PostChain(SCENE, scale = 1.0f, bytesPerPixel = 4),
            RtMemoryBudget.PostChain("ui_cam", scale = 1.0f, bytesPerPixel = 4)
        )
        val breakdown = RtMemoryBudget.estimate(
            declared = emptyList(),
            sceneAa = RtMemoryBudget.SceneAa.OFF,
            sceneMsaaSamples = 1,
            oitRequested = false,
            postChains = shared,
            maskIds = emptySet()
        )
        assertEquals(PX_FULL * 4, breakdown.postPingPongBytes)

        // A different format (the per-camera NT passes the target's FP16 format through) is its own
        // key, so that case does cost a second entry.
        val mixed = shared + RtMemoryBudget.PostChain("hdr_cam", scale = 1.0f, bytesPerPixel = 8)
        val mixedBreakdown = RtMemoryBudget.estimate(
            declared = emptyList(),
            sceneAa = RtMemoryBudget.SceneAa.OFF,
            sceneMsaaSamples = 1,
            oitRequested = false,
            postChains = mixed,
            maskIds = emptySet()
        )
        assertEquals(PX_FULL * 4 + PX_FULL * 8, mixedBreakdown.postPingPongBytes)
    }

    @Test
    fun postTemps_areLeasedPerChainNotPerCacheKey() {
        // RtPool.acquireTemp holds its lease until endFrame, so two chains on the same key still
        // lease one temp each.
        val chains = listOf(
            RtMemoryBudget.PostChain(SCENE, scale = 1.0f, bytesPerPixel = 4, effects = listOf("skinSoften")),
            RtMemoryBudget.PostChain("ui_cam", scale = 1.0f, bytesPerPixel = 4, effects = listOf("skinSoften"))
        )
        val breakdown = RtMemoryBudget.estimate(
            declared = emptyList(),
            sceneAa = RtMemoryBudget.SceneAa.OFF,
            sceneMsaaSamples = 1,
            oitRequested = false,
            postChains = chains,
            maskIds = emptySet()
        )
        assertEquals(PX_HALF * 4 * 2, breakdown.postTempBytes)
    }

    @Test
    fun postTemps_followTheDeclaredEffects() {
        val declared = listOf(
            RtMemoryBudget.DeclaredTarget(SCENE, bytesPerPixel = 4, scale = 1.0f, withDepth = true)
        )
        fun tempBytes(effects: List<String>) = RtMemoryBudget.estimate(
            declared = declared,
            sceneAa = RtMemoryBudget.SceneAa.OFF,
            sceneMsaaSamples = 1,
            oitRequested = false,
            postChains = listOf(
                RtMemoryBudget.PostChain(SCENE, scale = 1.0f, bytesPerPixel = 4, effects = effects)
            ),
            maskIds = emptySet()
        ).postTempBytes

        assertEquals("no effect uses a multi-scale temp", 0L, tempBytes(listOf("lut", "grain")))
        // PostRenderer.renderPass leases a half-resolution temp for skinSoften/bilateral.
        assertEquals(PX_HALF * 4, tempBytes(listOf("skinSoften")))
        // ...and a quarter-resolution temp for softFocus.
        assertEquals(PX_QUARTER * 4, tempBytes(listOf("softFocus")))
        assertEquals(PX_HALF * 4 + PX_QUARTER * 4, tempBytes(listOf("skinSoften", "softFocus")))
    }

    @Test
    fun regionMasks_areHalfResolutionR8Targets() {
        val breakdown = RtMemoryBudget.estimate(
            declared = emptyList(),
            sceneAa = RtMemoryBudget.SceneAa.OFF,
            sceneMsaaSamples = 1,
            oitRequested = false,
            postChains = emptyList(),
            maskIds = setOf("regions", "skin")
        )
        // RegionMaskPass.evaluateMaskToRtPool: one half-resolution GL_R8 target per mask id.
        assertEquals(2 * PX_HALF * 1, breakdown.maskBytes)
    }

    @Test
    fun breakdown_totalIsTheSumOfItsTerms() {
        val breakdown = RtMemoryBudget.estimate(
            declared = listOf(
                RtMemoryBudget.DeclaredTarget(SCENE, bytesPerPixel = 4, scale = 1.0f, withDepth = true)
            ),
            sceneAa = RtMemoryBudget.SceneAa.TAA,
            sceneMsaaSamples = 1,
            oitRequested = true,
            postChains = listOf(
                RtMemoryBudget.PostChain(SCENE, 1.0f, 4, listOf("skinSoften"))
            ),
            maskIds = setOf("regions")
        )
        assertEquals(
            breakdown.declaredBytes + breakdown.aaBytes + breakdown.oitBytes +
                breakdown.postPingPongBytes + breakdown.postTempBytes + breakdown.maskBytes,
            breakdown.totalBytes
        )
        assertTrue(breakdown.describe().contains("TAA"))
        assertTrue(breakdown.describe().contains("OIT"))
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Validator wiring and boundaries
    // ---------------------------------------------------------------------------------------------

    @Test
    fun validator_budgetsSceneMsaaAttachments() {
        // 2 x rgba16f+depth named targets + scene + 4x MSAA: the MSAA term is what pushes this over.
        val manifest = budgetManifest(namedTargets = 2, antialiasing = "msaa", msaaSamples = 4)
        val result = PackageValidator.validateManifest(manifest)
        assertFalse("4x MSAA attachments must be budgeted", result.isValid)
        assertTrue("reason=${result.errorReason}", result.errorReason!!.contains("budget"))
        assertTrue("reason=${result.errorReason}", result.errorReason!!.contains("scene MSAA"))

        // The same declaration at 2x stays inside the budget.
        val twoX = PackageValidator.validateManifest(
            budgetManifest(namedTargets = 2, antialiasing = "msaa", msaaSamples = 2)
        )
        assertTrue("reason=${twoX.errorReason}", twoX.isValid)
    }

    @Test
    fun validator_budgetsOitAndTaaBuffers() {
        val oitOnly = PackageValidator.validateManifest(budgetManifest(namedTargets = 0, oit = true, depthTexture = true))
        assertTrue("reason=${oitOnly.errorReason}", oitOnly.isValid)

        val taaOnly = PackageValidator.validateManifest(
            budgetManifest(namedTargets = 0, antialiasing = "taa", depthTexture = true)
        )
        assertTrue("reason=${taaOnly.errorReason}", taaOnly.isValid)

        // OIT layers (32 B/px) + TAA buffers (28 B/px) do not fit alongside the scene target at 1080p.
        val both = budgetManifest(namedTargets = 0, oit = true, antialiasing = "taa", depthTexture = true)
        val result = PackageValidator.validateManifest(both)
        assertFalse("combined feature buffers must be budgeted together", result.isValid)
        assertTrue("reason=${result.errorReason}", result.errorReason!!.contains("budget"))
        assertTrue("reason=${result.errorReason}", result.errorReason!!.contains("OIT"))
    }

    @Test
    fun validator_budgetBoundary_usesTheSame128MbContract() {
        // Declared term per rgba16f+depth target, plus the canonical scene post ping-pong and the
        // built-in `$mask:regions` target.
        val perHdr = PX_FULL * 12
        val fixed = PX_FULL * 8 + PX_FULL * 4 + PX_HALF
        assertEquals(4, ((BUDGET - fixed) / perHdr).toInt())
        assertTrue("4 HDR targets must fit", fixed + perHdr * 4 <= BUDGET)
        assertTrue("5 HDR targets must not", fixed + perHdr * 5 > BUDGET)

        assertTrue(
            "4 HDR targets accepted",
            PackageValidator.validateManifest(budgetManifest(namedTargets = 4)).isValid
        )
        val over = PackageValidator.validateManifest(budgetManifest(namedTargets = 5))
        assertFalse("5 HDR targets rejected", over.isValid)
        assertTrue("reason=${over.errorReason}", over.errorReason!!.contains("128 MB budget"))
    }

    @Test
    fun validator_keepsTheR6RegressionShape() {
        // The R6 shape (8 full-resolution rgba16f targets) must still fail, and a small FP16 target
        // must still pass: the wider model must not change either verdict.
        val eightHdr = JSONObject(
            """
            {
              "schema": "xfilter/3", "id": "com.xelvic.test.budget.r6", "name": "R6 shape",
              "version": "1.0.0",
              "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
              "materials": { "mat": { "template": "unlit@1", "params": { "map": "tex" } } },
              "nodes": [ { "id": "s", "type": "sprite", "anchor": "eye_left", "asset": "tex",
                "material": "mat" } ],
              "renderGraph": { "renderTargets": [
                { "id": "t0", "format": "rgba16f", "resolutionScale": 1.0, "depthBuffer": "forceOn" },
                { "id": "t1", "format": "rgba16f", "resolutionScale": 1.0, "depthBuffer": "forceOn" },
                { "id": "t2", "format": "rgba16f", "resolutionScale": 1.0, "depthBuffer": "forceOn" },
                { "id": "t3", "format": "rgba16f", "resolutionScale": 1.0, "depthBuffer": "forceOn" },
                { "id": "t4", "format": "rgba16f", "resolutionScale": 1.0, "depthBuffer": "forceOn" },
                { "id": "t5", "format": "rgba16f", "resolutionScale": 1.0, "depthBuffer": "forceOn" },
                { "id": "t6", "format": "rgba16f", "resolutionScale": 1.0, "depthBuffer": "forceOn" },
                { "id": "t7", "format": "rgba16f", "resolutionScale": 1.0, "depthBuffer": "forceOn" }
              ] }
            }
            """.trimIndent()
        )
        assertFalse(PackageValidator.validateManifest(eightHdr).isValid)
        assertTrue(PackageValidator.validateManifest(budgetManifest(namedTargets = 1)).isValid)
    }

    @Test
    fun validator_budgetsMaterialReferencedRegions() {
        // A material `params.mask` is compiled into the effect and evaluated into a `$mask:<id>`
        // target, so it must be budgeted even though no pass mentions it. 17 extra regions fit;
        // the 18th crosses 128 MB.
        val fits = PackageValidator.validateManifest(budgetManifest(namedTargets = 4, materialMasks = 17))
        assertTrue("reason=${fits.errorReason}", fits.isValid)

        val over = PackageValidator.validateManifest(budgetManifest(namedTargets = 4, materialMasks = 18))
        assertFalse("material-referenced regions must be budgeted", over.isValid)
        assertTrue("reason=${over.errorReason}", over.errorReason!!.contains("region masks"))
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun budgetManifest(
        namedTargets: Int = 0,
        antialiasing: String = "disabled",
        msaaSamples: Int = 4,
        oit: Boolean = false,
        depthTexture: Boolean = false,
        materialMasks: Int = 0
    ): JSONObject {
        val targets = (0 until namedTargets).joinToString(",\n") {
            """{ "id": "hdr$it", "format": "rgba16f", "resolutionScale": 1.0,
                "depthBuffer": "forceOn" }"""
        }
        val sceneTarget =
            """{ "id": "$SCENE", "format": "rgba8", "resolutionScale": 1.0,
                "depthBuffer": "forceOn", "depthTexture": $depthTexture,
                "antialiasing": "$antialiasing", "msaaSamples": $msaaSamples }"""
        val oitLayers = if (oit) """, "oitLayers": ["default"]""" else ""
        val extraMaterials = (0 until materialMasks).joinToString("") {
            """, "mask$it": { "template": "unlit@1", "params": { "map": "tex", "mask": "region$it" } }"""
        }
        val materialList = """{ "mat": { "template": "unlit@1", "params": { "map": "tex" } }$extraMaterials }"""
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.budget",
              "name": "A1.6 budget",
              "version": "1.0.0",
              "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
              "materials": $materialList,
              "nodes": [ { "id": "s", "type": "sprite", "anchor": "eye_left", "asset": "tex",
                "material": "mat" } ],
              "renderGraph": {
                "layers": ["default"],
                "renderTargets": [ $sceneTarget${if (targets.isEmpty()) "" else ",\n$targets"} ],
                "cameras": [ { "id": "main", "type": "perspective", "layers": ["default"],
                  "target": "$SCENE", "near": 0.1, "far": 100.0$oitLayers } ]
              }
            }
            """.trimIndent()
        )
    }
}