package com.example

import android.opengl.Matrix
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.pkg.Compiler
import com.example.engine.render.RenderGraph
import com.example.engine.render.SingleSceneCompositionSurface
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 9 S1-1 + XACA A01 — live-path AA ownership.
 *
 * A01 permanently retires legacy tier-driven AA demotion: the governor never disables TAA or MSAA
 * and [SingleSceneCompositionSurface] always resolves the package-authored AA policy. Sustained
 * frame-p95 overload still drives independent safety/tracking policy and certified runtime controls
 * (which only scale allow-listed post passes — never AA), so the live preview keeps authored AA.
 *
 * These tests pin the live-path wiring rather than the governor's independent tracking ladder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GovernorLivePathAaUnitTest {

    // ---------------------------------------------------------------------------------------------
    // TAA — the RenderGraph decision point
    // ---------------------------------------------------------------------------------------------

    @Test
    fun governorOverloadNeverDisablesTaaOnLiveRenderPath() {
        val effect = compile(sceneManifest(antialiasing = "taa", depthTexture = true))
        val evaluator = SceneEvaluator()
        val face = trackingFaceState()
        effect.signalBus.evaluate(face, 0.5f)
        evaluator.evaluate(effect, face, effect.propertySlots)

        val governor = aaTestGovernor()
        var now = FIRST_FRAME_MS

        // Control: at max quality the live path runs TAA.
        val graph = RenderGraph()
        graph.render(effect, face, evaluator, 64, 64, governor = governor)
        assertTrue("Control: TAA must be active at max quality", graph.lastTaaActive)

        // Sustained overload (well beyond the legacy demotion delay) must never disable TAA.
        repeat(MAX_LADDER_STEPS) { now = sustainOverloadAndTriggerStep(governor, now) }
        graph.render(effect, face, evaluator, 64, 64, governor = governor)
        assertTrue(
            "A01: legacy AA demotion is retired; authored TAA must remain active under overload",
            graph.lastTaaActive
        )

        // Legacy tier/AA state is gone from the governor API.
        val methodNames = PerformanceGovernor::class.java.declaredMethods.map { it.name }.toSet()
        val fieldNames = PerformanceGovernor::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("governorDisableTaa" in fieldNames)
        assertFalse("governorDisableMsaa" in fieldNames)
        assertFalse("publishQualityPlan" in methodNames)
        assertFalse("Tier" in PerformanceGovernor::class.java.declaredClasses.map { it.simpleName }.toSet())
    }

    @Test
    fun explicitVisualConfigStillRunsAuthoredTaa() {
        val effect = compile(sceneManifest(antialiasing = "taa", depthTexture = true))
        val evaluator = SceneEvaluator()
        val face = trackingFaceState()
        effect.signalBus.evaluate(face, 0.5f)
        evaluator.evaluate(effect, face, effect.propertySlots)

        val governor = aaTestGovernor()
        var now = FIRST_FRAME_MS
        repeat(MAX_LADDER_STEPS) { now = sustainOverloadAndTriggerStep(governor, now) }

        val planConfig = com.example.engine.runtime.RuntimeVisualConfig(
            planId = "s1_1_plan",
            variantId = "universal"
        )
        val graph = RenderGraph()
        graph.render(effect, face, evaluator, 64, 64, governor = governor, visualConfig = planConfig)
        assertTrue("Plan-owned config carries no AA demotion; authored TAA stays active", graph.lastTaaActive)
    }

    // ---------------------------------------------------------------------------------------------
    // MSAA — the CompositionSurface Pass-1 decision point
    // ---------------------------------------------------------------------------------------------

    @Test
    fun governorOverloadNeverShedsSceneMsaaOnTheLivePath() {
        val effect = compile(sceneManifest(antialiasing = "msaa", depthTexture = false))
        val face = trackingFaceState()

        val governor = aaTestGovernor()
        var now = FIRST_FRAME_MS

        val surface = SingleSceneCompositionSurface()
        surface.onSurfaceCreated(1080, 1920)
        surface.activeEffect = effect

        // Control: the package requests 4x MSAA and nothing has demoted yet.
        surface.renderFrame(face, dtSec = 0.016f, renderTimeSec = 0f, nowMs = now, governor = governor)
        assertEquals(
            "Control: the live scene target must request the package's 4x MSAA at max quality",
            4,
            surface.lastResolvedSceneSamples
        )

        // Sustained overload must never shed MSAA.
        repeat(MAX_LADDER_STEPS) { now = sustainOverloadAndTriggerStep(governor, now) }
        surface.renderFrame(face, dtSec = 0.016f, renderTimeSec = 0.033f, nowMs = now, governor = governor)
        assertEquals(
            "A01: legacy AA demotion is retired; authored 4x MSAA must remain requested",
            4,
            surface.lastResolvedSceneSamples
        )
    }

    @Test
    fun legacyStaticTierDisableMsaaIsIgnoredByLiveAllocation() {
        val effect = compile(sceneManifest(antialiasing = "msaa", depthTexture = false))
        val face = trackingFaceState()

        val governor = aaTestGovernor()
        val surface = SingleSceneCompositionSurface()
        surface.onSurfaceCreated(1080, 1920)
        surface.activeEffect = effect

        surface.renderFrame(face, dtSec = 0.016f, renderTimeSec = 0f, nowMs = FIRST_FRAME_MS, governor = governor)
        assertEquals(4, surface.lastResolvedSceneSamples)

        // A legacy package tier that disables MSAA must no longer reach the live allocation.
        val tiered = compile(sceneManifest(antialiasing = "msaa", depthTexture = false, tierDisableMsaa = true))
        surface.activeEffect = tiered
        surface.renderFrame(face, dtSec = 0.016f, renderTimeSec = 0.033f, nowMs = FIRST_FRAME_MS + 33L, governor = governor)
        assertEquals(
            "A01: legacy tier disableMsaa must be ignored; authored MSAA stays 4x",
            4,
            surface.lastResolvedSceneSamples
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun aaTestGovernor() = PerformanceGovernor(
        context = null,
        isLowEndDevice = false,
        // Reach the analysis-size floor so the tracker ladder is not blocked.
        minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
    )

    /**
     * Advances past the dwell window and the demotion delay so overload evaluation runs, and
     * returns the new clock.
     */
    private fun sustainOverloadAndTriggerStep(governor: PerformanceGovernor, nowMs: Long): Long {
        var now = nowMs
        now += PerformanceGovernor.DWELL_WINDOW_MS + 100L
        repeat(20) { governor.recordFrameDuration(durationMs = 45.0f, nowMs = now) }
        now += PerformanceGovernor.DEMOTE_DELAY_MS + 100L
        governor.recordFrameDuration(durationMs = 45.0f, nowMs = now)
        return now
    }

    private fun compile(manifest: JSONObject): CompiledEffect = Compiler.compile(manifest, File("."))

    private fun trackingFaceState(): FaceState {
        val landmarks = FloatArray(478 * 3) { 0.5f }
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
            imageWidth = 64,
            imageHeight = 64,
            isFrontCamera = true
        )
    }

    /**
     * Minimal single-`$scene`-target package with one 2D sprite. `msaaStrategy: "always"` keeps the
     * MSAA request independent of 3D content, so the AA decision is the only variable under test.
     */
    private fun sceneManifest(
        antialiasing: String,
        depthTexture: Boolean,
        tierDisableMsaa: Boolean = false
    ): JSONObject {
        val tiers = if (tierDisableMsaa) {
            """, "tiers": [ { "id": "C", "disableMsaa": true } ]"""
        } else {
            ""
        }
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "com.xelvic.test.category9.s1_1",
              "name": "S1-1 live-path AA",
              "version": "1.0.0",
              "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
              "materials": { "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } } },
              "nodes": [ { "id": "sprite", "type": "sprite", "anchor": "eye_left",
                "asset": "tex", "material": "mat" } ],
              "renderGraph": {
                "layers": ["default"],
                "renderTargets": [
                  { "id": "$SCENE", "format": "rgba8", "resolutionScale": 1.0,
                    "depthBuffer": "forceOn", "depthTexture": $depthTexture,
                    "antialiasing": "$antialiasing", "msaaSamples": 4,
                    "msaaStrategy": "always" }
                ],
                "cameras": [ { "id": "main", "type": "perspective", "layers": ["default"],
                  "target": "$SCENE", "near": 0.1, "far": 100.0 } ]
              }$tiers
            }
            """.trimIndent()
        )
    }

    private companion object {
        const val SCENE = "\$scene"
        const val FIRST_FRAME_MS = 10_000L
        const val MAX_LADDER_STEPS = 12
    }
}
