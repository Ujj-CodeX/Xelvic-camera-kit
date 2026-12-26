package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.capture.FrameClock
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.pkg.Compiler
import com.example.engine.render.RtPool
import com.example.engine.render.XelvicGlSurfaceView
import com.example.engine.scene.CompiledEffect
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 9 Phase-1 closure — the four bounded items left after S1-1.
 *
 *  - **(b) S3-1** OIT joins the degradation ladder, ahead of the package-tier step.
 *  - **(d) S2-1** the analysis-size floor is a named constant, separated from the high size.
 *  - **(e) S3-4** `governor.reset()` runs at the real session boundary.
 *  - **(f) S2-3** memory pressure trims the render-target pool, not just the texture cache.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GovernorPhase1ClosureUnitTest {

    // ---------------------------------------------------------------------------------------------
    // (b) OIT in the degradation ladder
    // ---------------------------------------------------------------------------------------------

    @Test
    fun oitStepFiresBeforeThePackageTierStep() {
        val effect = compile(manifest("com.xelvic.test.phase1.oit"))
        val governor = overloadGovernor()
        var now = FIRST_FRAME_MS
        governor.reset(nowMs = now)

        var steps = 0
        while (!governor.governorDisableOit && steps < MAX_LADDER_STEPS) {
            now = sustainOverloadAndTriggerStep(governor, now)
            steps++
        }

        assertTrue(
            "Governor must reach its OIT demotion step within $MAX_LADDER_STEPS ladder steps",
            governor.governorDisableOit
        )
        assertEquals(
            "OIT demotion must be the step that fired",
            PerformanceGovernor.DegradationStep.OIT_QUALITY,
            governor.lastDegradationStep
        )
        assertEquals(
            "S3-1: OIT must be shed before any package-tier change",
            PerformanceGovernor.Tier.A,
            governor.currentTier
        )
        assertTrue(
            "The overlay must be folded into the published plan, not held only on the governor",
            governor.publishQualityPlan(effect).config.disableOit
        )
    }

    /**
     * Ordering guard. This passes before *and* after the S3-1 change (with the OIT step absent, the
     * latch is simply never set), so it does not detect that regression — `oitStepFiresBeforeThe-
     * PackageTierStep` does. What it pins is the relative order: by the time AA has been shed, OIT
     * must still be intact.
     */
    @Test
    fun aaStepStillPrecedesTheOitStep() {
        val governor = overloadGovernor()
        var now = FIRST_FRAME_MS
        governor.reset(nowMs = now)

        // Walk to the AA step and stop there.
        var steps = 0
        while (!governor.governorDisableTaa && steps < MAX_LADDER_STEPS) {
            now = sustainOverloadAndTriggerStep(governor, now)
            steps++
        }
        assertTrue(governor.governorDisableTaa)
        assertFalse(
            "OIT must not be shed ahead of the AA steps it follows",
            governor.governorDisableOit
        )
    }

    /**
     * S3-1 preserves the standing rule that visual output is never demoted by tracker age or cost
     * alone (audit §11).
     *
     * The tracker-cost path is additionally gated by `canDegradeTrackerCost()`, which is false once
     * the cadence and analysis-size knobs are both at their floors — so a tracker-only overload stops
     * at the analysis floor and can never reach the AA or OIT steps at all. This test pins that whole
     * boundary: the tracker knobs move, nothing else does.
     */
    @Test
    fun trackerCostAloneDemotesTrackerKnobsButNoVisualQuality() {
        val governor = PerformanceGovernor(
            context = null,
            isLowEndDevice = false,
            minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX,
            enableTrackerCostThrottle = true
        )
        var now = FIRST_FRAME_MS
        governor.reset(nowMs = now)

        // Low frame time (no render overload) but high result age and conversion+inference cost.
        fun triggerTrackerCostStep() {
            now += PerformanceGovernor.DWELL_WINDOW_MS + 100L
            repeat(20) {
                governor.recordFrameDuration(
                    durationMs = 12.0f,
                    nowMs = now,
                    resultAgeAtRenderMs = 200.0f,
                    conversionMs = 30.0f,
                    inferenceMs = 30.0f
                )
            }
            now += PerformanceGovernor.DEMOTE_DELAY_MS + 100L
            governor.recordFrameDuration(
                durationMs = 12.0f,
                nowMs = now,
                resultAgeAtRenderMs = 200.0f,
                conversionMs = 30.0f,
                inferenceMs = 30.0f
            )
        }
        repeat(MAX_LADDER_STEPS) { triggerTrackerCostStep() }

        assertEquals(
            "Sanity: the tracker-cost path must have driven the cadence to its floor",
            PerformanceGovernor.MIN_TRACKER_CADENCE_HZ,
            governor.targetTrackerCadenceHz
        )
        assertEquals(
            "Sanity: the tracker-cost path must have driven the analysis size to its floor",
            PerformanceGovernor.ANALYSIS_SIZE_LOW_PX,
            governor.targetAnalysisSizePx
        )

        assertFalse("AA must not be shed by tracker age/cost alone", governor.governorDisableTaa)
        assertFalse("MSAA must not be shed by tracker age/cost alone", governor.governorDisableMsaa)
        assertFalse("OIT must not be shed by tracker age/cost alone", governor.governorDisableOit)
        assertEquals(PerformanceGovernor.Tier.A, governor.currentTier)
        assertEquals(
            PerformanceGovernor.DegradationStep.TRACKER_CADENCE_AND_ANALYSIS_SIZE,
            governor.lastDegradationStep
        )
    }

    // ---------------------------------------------------------------------------------------------
    // (d) analysis-size floor separation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun analysisFloorIsDistinctFromTheHighSizeAndLadderReachesIt() {
        // The named floor exists independently of the high operating point (S2-1).
        assertEquals(
            PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX,
            PerformanceGovernor.DEFAULT_MIN_ANALYSIS_LONG_EDGE_PX
        )

        // With the floor configured below the high size, both lower rungs are reachable. This is the
        // reachability the audit asks for; the default itself is deliberately left at the high size
        // pending Phase 0 calibration (see the constant's docs).
        val governor = overloadGovernor()
        var now = FIRST_FRAME_MS
        governor.reset(nowMs = now)

        var steps = 0
        while (governor.targetAnalysisSizePx > PerformanceGovernor.ANALYSIS_SIZE_MED_PX &&
            steps < MAX_LADDER_STEPS
        ) {
            now = sustainOverloadAndTriggerStep(governor, now)
            steps++
        }
        assertEquals(
            "Mid rung must be reachable",
            PerformanceGovernor.ANALYSIS_SIZE_MED_PX,
            governor.targetAnalysisSizePx
        )

        while (governor.targetAnalysisSizePx > PerformanceGovernor.ANALYSIS_SIZE_LOW_PX &&
            steps < MAX_LADDER_STEPS
        ) {
            now = sustainOverloadAndTriggerStep(governor, now)
            steps++
        }
        assertEquals(
            "Low rung must be reachable",
            PerformanceGovernor.ANALYSIS_SIZE_LOW_PX,
            governor.targetAnalysisSizePx
        )
    }

    // ---------------------------------------------------------------------------------------------
    // (e) governor reset at the session boundary
    // ---------------------------------------------------------------------------------------------

    @Test
    fun packageChangeResetsGovernorButRecompositionDoesNot() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = XelvicGlSurfaceView(context)
        val governor = view.governor

        val effectA = compile(manifest("com.xelvic.test.phase1.session_a"))
        val effectB = compile(manifest("com.xelvic.test.phase1.session_b"))

        view.activeEffect = effectA
        var now = FrameClock.elapsedRealtimeNs() / 1_000_000L
        var steps = 0
        // WS-2: this manifest requests no AA/OIT, so those inert steps are skipped; the applicable
        // demotion is the package tier (A -> B), which is what the session boundary must clear.
        while (governor.currentTier == governor.capability.startingTier && steps < MAX_LADDER_STEPS) {
            now = sustainOverloadAndTriggerStep(governor, now)
            steps++
        }
        assertTrue(
            "Precondition: governor must be in a demoted state",
            governor.currentTier != governor.capability.startingTier
        )

        // CameraScreen assigns `activeEffect` from an `AndroidView(update = { ... })` lambda, which
        // re-runs on every recomposition with an unchanged value. That must NOT restart the session.
        view.activeEffect = effectA
        assertTrue(
            "Re-assigning the same package must not wipe governor state",
            governor.currentTier != governor.capability.startingTier
        )

        // A genuinely different package IS a session boundary (S3-4).
        view.activeEffect = effectB
        assertEquals(
            "S3-4: a package change must reset the governor's runtime tier",
            governor.capability.startingTier,
            governor.currentTier
        )
        assertEquals(PerformanceGovernor.DegradationStep.NONE, governor.lastDegradationStep)
        assertEquals("none", governor.lastTransitionReason)
    }

    // ---------------------------------------------------------------------------------------------
    // (f) render-target pool trim on memory pressure
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rtPoolTrimReleasesFreeTempsAndKeepsNamedTargets() {
        val pool = RtPool()
        val named = pool.acquireNamed("\$scene", 64, 64)
        repeat(4) { pool.acquireTemp(64, 64, debugLabel = "temp$it") }
        pool.endFrame()

        val freeBefore = pool.freeTempBytes
        assertTrue("Precondition: temps must be free after endFrame", freeBefore > 0L)

        val released = pool.trimToFraction(0.5f)

        assertEquals(
            "Trim must release down to half the temporary byte budget",
            freeBefore / 2,
            released
        )
        assertTrue(
            "A named target is this frame's live render target and must survive the trim",
            pool.getNamedTarget("\$scene") != null
        )
        assertEquals("Named target must be untouched", named.fboId, pool.getNamedTarget("\$scene")!!.fboId)
    }

    @Test
    fun rtPoolTrimNeverReleasesAnInUseTarget() {
        val pool = RtPool()
        repeat(4) { pool.acquireTemp(64, 64, debugLabel = "free$it") }
        pool.endFrame()
        pool.acquireTemp(64, 64, debugLabel = "leased") // leased by the frame in flight

        // Ask for an aggressive trim: every free target is a candidate.
        pool.trimToFraction(0f)

        assertEquals(
            "Only the target leased by the frame in flight may remain",
            1,
            pool.totalAllocatedTargets
        )
        assertEquals(0L, pool.freeTempBytes)
    }

    @Test
    fun memoryPressureCallbackTrimsRenderTargetsNotJustTextures() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = XelvicGlSurfaceView(context)
        val pool = view.renderGraph.rtPool

        repeat(4) { pool.acquireTemp(64, 64, debugLabel = "t$it") }
        pool.endFrame()
        val before = pool.totalAllocatedBytes
        assertTrue(before > 0L)

        view.governor.onMemoryTrimRequested?.invoke()

        assertTrue(
            "S2-3: memory pressure must release pooled render targets, not just cached textures",
            pool.totalAllocatedBytes < before
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun overloadGovernor() = PerformanceGovernor(
        context = null,
        isLowEndDevice = false,
        // Reach the analysis-size floor so the ladder is not blocked short of the later steps.
        minAnalysisLongEdgePx = PerformanceGovernor.ANALYSIS_SIZE_LOW_PX
    )

    private fun sustainOverloadAndTriggerStep(governor: PerformanceGovernor, nowMs: Long): Long {
        var now = nowMs
        now += PerformanceGovernor.DWELL_WINDOW_MS + 100L
        repeat(20) { governor.recordFrameDuration(durationMs = 45.0f, nowMs = now) }
        now += PerformanceGovernor.DEMOTE_DELAY_MS + 100L
        // WS-2: these ladder tests walk the tracker-first order, which requires demonstrated
        // CPU/tracker contention.
        governor.reportFrameAttribution(
            displayCapped = false,
            cadenceMs = Float.NaN,
            atMs = now,
            loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
        )
        governor.recordFrameDuration(durationMs = 45.0f, nowMs = now)
        return now
    }

    private fun compile(manifest: JSONObject): CompiledEffect = Compiler.compile(manifest, File("."))

    /** Minimal package opting into the R7 OIT peel on its scene camera. */
    private fun manifest(packageId: String): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "$packageId",
          "name": "Phase 1 closure",
          "version": "1.0.0",
          "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
          "materials": { "mat": { "template": "unlit@1", "blend": "alpha", "params": { "map": "tex" } } },
          "nodes": [ { "id": "sprite", "type": "sprite", "anchor": "eye_left",
            "asset": "tex", "material": "mat" } ],
          "renderGraph": {
            "layers": ["default"],
            "renderTargets": [
              { "id": "$SCENE", "format": "rgba8", "resolutionScale": 1.0,
                "depthBuffer": "forceOn", "depthTexture": true }
            ],
            "cameras": [ { "id": "main", "type": "perspective", "layers": ["default"],
              "target": "$SCENE", "near": 0.1, "far": 100.0, "oitLayers": ["default"] } ]
          }
        }
        """.trimIndent()
    )

    private companion object {
        const val SCENE = "\$scene"
        const val FIRST_FRAME_MS = 10_000L
        const val MAX_LADDER_STEPS = 12
    }
}
