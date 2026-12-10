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
 * Category 9 S1-1 — the governor's AA demotion must reach the live render path.
 *
 * Before this fix `degradeOneStep` latched `governorDisableTaa` / `governorDisableMsaa` and
 * `applyAaOverlays` folded them into the published [com.example.engine.governor.QualityPlan], but
 * both live AA decision points re-resolved the *static* tier and so never saw the overlay:
 *
 *  - `RenderGraph`'s `tierDisablesTaa` fallback consulted `TierPolicy.resolveEffectiveTier` directly.
 *  - `SingleSceneCompositionSurface.ensureSceneMsaa` did the same for the MSAA allocation.
 *
 * Net effect: under sustained overload the ladder's AA step consumed a dwell cycle while the live
 * preview kept paying MSAA resolve and TAA history cost, and the live and still paths could disagree
 * about AA for the same moment.
 *
 * These tests pin the *live-path wiring* rather than the latch (already covered by
 * `GovernorPreloadStep6UnitTest.testExactFiveStepDegradationPriorityOrderAnd15HzFloor`) or the
 * policy (covered by `Category8R3MsaaUnitTest` / `Category8R5TaaUnitTest`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GovernorLivePathAaUnitTest {

    // ---------------------------------------------------------------------------------------------
    // TAA — the RenderGraph decision point
    // ---------------------------------------------------------------------------------------------

    @Test
    fun governorAaStepDisablesTaaOnTheLiveRenderPath() {
        val effect = compile(sceneManifest(antialiasing = "taa", depthTexture = true))
        val evaluator = SceneEvaluator()
        val face = trackingFaceState()
        effect.signalBus.evaluate(face, 0.5f)
        evaluator.evaluate(effect, face, effect.propertySlots)

        val governor = aaTestGovernor()
        var now = FIRST_FRAME_MS

        // Control: at max quality the live path runs TAA. TAA stays on only because the *plan* says
        // so — the package declares no tiers, so the static tier carries no AA opinion either way.
        governor.publishQualityPlan(effect)
        val graph = RenderGraph()
        graph.render(effect, face, evaluator, 64, 64, governor = governor)
        assertTrue("Control: TAA must be active at max quality", graph.lastTaaActive)
        assertFalse(governor.governorDisableTaa)

        // Walk the ladder to the AA step (priority 1c). Bounded so a regression fails loudly here
        // rather than spinning.
        var steps = 0
        while (!governor.governorDisableTaa && steps < MAX_LADDER_STEPS) {
            now = sustainOverloadAndTriggerStep(governor, now)
            steps++
        }
        assertTrue(
            "Governor must reach its AA demotion step within $MAX_LADDER_STEPS ladder steps",
            governor.governorDisableTaa
        )
        assertEquals(
            "AA demotion must be the step that fired, not a visual tier change",
            PerformanceGovernor.DegradationStep.AA_QUALITY,
            governor.lastDegradationStep
        )

        // Publish the next frame's plan exactly as CompositionSurface does, then render.
        val demoted = governor.publishQualityPlan(effect)
        assertTrue("AA overlay must be folded into the published plan", demoted.config.disableTaa)

        graph.render(effect, face, evaluator, 64, 64, governor = governor)
        assertFalse(
            "S1-1: the ladder's AA step must actually disable TAA on the live path",
            graph.lastTaaActive
        )
    }

    @Test
    fun explicitTierConfigAndGovernorPlanAgreeOnTaaDemotion() {
        val effect = compile(sceneManifest(antialiasing = "taa", depthTexture = true))
        val evaluator = SceneEvaluator()
        val face = trackingFaceState()
        effect.signalBus.evaluate(face, 0.5f)
        evaluator.evaluate(effect, face, effect.propertySlots)

        val governor = aaTestGovernor()
        var now = FIRST_FRAME_MS
        var steps = 0
        while (!governor.governorDisableTaa && steps < MAX_LADDER_STEPS) {
            now = sustainOverloadAndTriggerStep(governor, now)
            steps++
        }
        assertTrue(governor.governorDisableTaa)

        val plan = governor.publishQualityPlan(effect)

        // D4: the snapshot CompositionSurface now hands the render graph, and the plan the graph
        // would have resolved for itself, must be the same object — live and still cannot disagree.
        val graph = RenderGraph()
        graph.render(effect, face, evaluator, 64, 64, governor = governor, tierConfig = plan.config)
        assertFalse("Explicit plan snapshot must disable TAA", graph.lastTaaActive)
    }

    // ---------------------------------------------------------------------------------------------
    // MSAA — the CompositionSurface Pass-1 decision point
    // ---------------------------------------------------------------------------------------------

    @Test
    fun governorAaStepDisablesSceneMsaaOnTheLivePath() {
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

        // Walk the ladder until both AA halves are shed.
        var steps = 0
        while (!governor.governorDisableMsaa && steps < MAX_LADDER_STEPS) {
            now = sustainOverloadAndTriggerStep(governor, now)
            steps++
        }
        assertTrue(
            "Governor must reach its MSAA demotion step within $MAX_LADDER_STEPS ladder steps",
            governor.governorDisableMsaa
        )

        surface.renderFrame(face, dtSec = 0.016f, renderTimeSec = 0.033f, nowMs = now, governor = governor)
        assertEquals(
            "S1-1: the ladder's AA step must actually drop the live scene target to 1x",
            1,
            surface.lastResolvedSceneSamples
        )
    }

    /**
     * Non-regression guard: this passes before *and* after the S1-1 fix, because the old code path
     * also read the package's own tier array. It pins the other half of the contract — a package's
     * static `disableMsaa` must keep reaching the live allocation once the plan takes over.
     */
    @Test
    fun staticTierDisableMsaaStillReachesTheLiveAllocation() {
        val effect = compile(sceneManifest(antialiasing = "msaa", depthTexture = false))
        val face = trackingFaceState()

        val governor = aaTestGovernor()
        val surface = SingleSceneCompositionSurface()
        surface.onSurfaceCreated(1080, 1920)
        surface.activeEffect = effect

        surface.renderFrame(face, dtSec = 0.016f, renderTimeSec = 0f, nowMs = FIRST_FRAME_MS, governor = governor)
        assertEquals(4, surface.lastResolvedSceneSamples)

        // A package tier that disables MSAA statically must still be honoured.
        val tiered = compile(sceneManifest(antialiasing = "msaa", depthTexture = false, tierDisableMsaa = true))
        surface.activeEffect = tiered
        surface.renderFrame(face, dtSec = 0.016f, renderTimeSec = 0.033f, nowMs = FIRST_FRAME_MS + 33L, governor = governor)
        assertEquals(
            "A static tier disableMsaa must still reach the live allocation",
            1,
            surface.lastResolvedSceneSamples
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun aaTestGovernor() = PerformanceGovernor(
        context = null,
        isLowEndDevice = false,
        // Reach the analysis-size floor so the ladder is not blocked short of the AA step.
        minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
    )

    /**
     * Advances past the dwell window and the demotion delay so exactly one ladder step fires, and
     * returns the new clock. Mirrors the `feedWindowAt` style already used by the governor suite.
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
