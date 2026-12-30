package com.example

import android.content.ComponentCallbacks2
import com.example.engine.debug.AttributionInputs
import com.example.engine.debug.Bottleneck
import com.example.engine.debug.BottleneckAttributor
import com.example.engine.debug.MetricAvailability
import com.example.engine.governor.DeviceProfile
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.ThermalMonitor
import com.example.engine.pkg.Compiler
import com.example.engine.render.RtMemoryBudget
import com.example.engine.render.RenderGraphContract
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Category 9 Phase 2 (P2.4) — cadence-aware frame bounds, display-capped suppression and
 * allocation-aware render-target estimation.
 *
 * The properties that matter, and that the tests are built around:
 *
 * 1. **No declaration ⇒ no change.** `40 / 34` exactly, for every Lens that declares nothing.
 * 2. **The bounds cannot break the ladder.** `headroom < max` in every combination, a 60 Hz-authored
 *    budget is not permanently overloaded on a slower panel, and promotion stays reachable.
 * 3. **Suppression is narrow.** It needs a *fresh*, *valid*, *positive* display-capped verdict and a
 *    p95 that is actually at the panel period. Thermal, memory and genuine workload overload are
 *    never suppressed, and evidence expires.
 * 4. **RT comparison is re-estimated, never scaled, and never enforced.**
 *
 * Runs headless: every input these decisions consume is a settable field, which is why the policy is
 * separable from the GL thread that feeds it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase2RuntimeArbitrationUnitTest {

    private companion object {
        const val T0 = 10_000L
        const val AFTER_DWELL = 13_000L
        const val PANEL_60HZ_MS = 16.6667f
        const val PANEL_30HZ_MS = 33.3333f
        const val PANEL_25HZ_MS = 40.0f
    }

    // =============================================================================================
    // 1. Bounds — zero regression and the plan's invariants
    // =============================================================================================

    @Test
    fun noDeclarationAndNoCadenceReproducesTodaysThresholdsExactly() {
        val gov = governor()
        assertEquals(PerformanceGovernor.MAX_P95_MS, gov.maxFrameP95Ms, 0f)
        assertEquals(PerformanceGovernor.HEADROOM_P95_MS, gov.headroomFrameP95Ms, 0f)
        assertNull(gov.packageMaxFrameMsP95)
        assertTrue(gov.displayCadenceMs.isNaN())
    }

    @Test
    fun a16msTargetOnA60HzPanelIsRaisedAboveThePanelPeriod() {
        val gov = governor(declared = 16.0f, cadenceMs = PANEL_60HZ_MS)

        assertTrue(
            "effectiveMax must clear the panel period by 10 %: ${gov.maxFrameP95Ms}",
            gov.maxFrameP95Ms >= PANEL_60HZ_MS * PerformanceGovernor.CADENCE_BUDGET_MARGIN - 0.001f
        )
        assertTrue(gov.maxFrameP95Ms > PANEL_60HZ_MS)
        assertTrue(gov.maxFrameP95Ms >= PerformanceGovernor.MIN_FRAME_BUDGET_MS)
        assertTrue("headroom < max always", gov.headroomFrameP95Ms < gov.maxFrameP95Ms)
        assertTrue(
            "promotion must be reachable at the panel's own period",
            gov.headroomFrameP95Ms >= PANEL_60HZ_MS * PerformanceGovernor.CADENCE_HEADROOM_MARGIN - 0.001f
        )
    }

    @Test
    fun a20msTargetOnA30HzPanelKeepsPromotionReachable() {
        val gov = governor(declared = 20.0f, cadenceMs = PANEL_30HZ_MS)

        assertTrue(
            "a 30 Hz panel tolerates a 60 Hz-authored budget: ${gov.maxFrameP95Ms}",
            gov.maxFrameP95Ms >= PANEL_30HZ_MS * PerformanceGovernor.CADENCE_BUDGET_MARGIN - 0.001f
        )
        assertTrue(gov.headroomFrameP95Ms < gov.maxFrameP95Ms)
        assertTrue(
            "the panel period itself must meet the promotion headroom: ${gov.headroomFrameP95Ms}",
            PANEL_30HZ_MS <= gov.headroomFrameP95Ms
        )
    }

    @Test
    fun anAbsurdDeclarationCannotCollapseTheWindow() {
        val gov = governor(declared = 0.001f)
        assertEquals(PerformanceGovernor.MIN_FRAME_BUDGET_MS, gov.maxFrameP95Ms, 0.001f)
        assertEquals(PerformanceGovernor.MIN_FRAME_BUDGET_MS - 1.0f, gov.headroomFrameP95Ms, 0.001f)
        assertTrue(gov.headroomFrameP95Ms < gov.maxFrameP95Ms)

        // Non-finite or non-positive declarations are treated as undeclared, never as a zero window.
        gov.applyPackageFrameBudget(Float.NaN)
        assertEquals(PerformanceGovernor.MAX_P95_MS, gov.maxFrameP95Ms, 0.001f)
        gov.applyPackageFrameBudget(-5.0f)
        assertEquals(PerformanceGovernor.MAX_P95_MS, gov.maxFrameP95Ms, 0.001f)
    }

    @Test
    fun theLadderInvariantHoldsInEveryCombination() {
        val cadences = listOf(Float.NaN, PANEL_60HZ_MS, 30.0f, PANEL_30HZ_MS, 11.1f, 120.0f)
        val declarations = listOf(null, 1.0f, 8.0f, 16.0f, 20.0f, 40.0f, 10_000.0f)
        for (cadence in cadences) {
            for (declared in declarations) {
                val gov = governor(declared = declared, cadenceMs = cadence)
                val label = "declared=$declared cadence=$cadence"
                assertTrue("$label: headroom must stay below max", gov.headroomFrameP95Ms < gov.maxFrameP95Ms)
                assertTrue(
                    "$label: max must never fall below the floor",
                    gov.maxFrameP95Ms >= PerformanceGovernor.MIN_FRAME_BUDGET_MS - 0.001f
                )
                if (cadence.isFinite()) {
                    assertTrue(
                        "$label: a capped panel must clear its own period",
                        gov.maxFrameP95Ms >= cadence * PerformanceGovernor.CADENCE_BUDGET_MARGIN - 0.001f
                    )
                }
            }
        }
    }

    @Test
    fun aRefreshRateChangeRecomputesTheBoundsWithoutDeclaringOverload() {
        val gov = governor(declared = 16.0f)

        gov.setDisplayCadenceMs(PANEL_60HZ_MS)
        val at60 = gov.maxFrameP95Ms
        gov.setDisplayCadenceMs(PANEL_30HZ_MS)
        val at30 = gov.maxFrameP95Ms

        assertNotEquals("a real refresh-rate change must move the bound", at60, at30, 0.5f)
        assertTrue("the slower panel needs the larger bound", at30 > at60)
        assertTrue("the 60 Hz panel period is inside its own bound", PANEL_60HZ_MS < at60)
        assertTrue("the 30 Hz panel period is inside its own bound", PANEL_30HZ_MS < at30)

        // Back to 60 Hz: the value returns, so the thresholds are a pure function of (declaration,
        // cadence) rather than a ratchet.
        gov.setDisplayCadenceMs(PANEL_60HZ_MS)
        assertEquals(at60, gov.maxFrameP95Ms, 0.001f)
    }

    @Test
    fun cadenceJitterInsideTheDeadbandDoesNotRewriteTheBounds() {
        val gov = governor(declared = 16.0f, cadenceMs = PANEL_60HZ_MS)
        val before = gov.maxFrameP95Ms
        gov.setDisplayCadenceMs(PANEL_60HZ_MS + 0.5f)
        assertEquals("sub-millisecond jitter must not move the bound", before, gov.maxFrameP95Ms, 0.0f)

        // Losing the cadence is a real signal change: the bound falls back to the declaration alone
        // rather than keeping a stale period forever.
        gov.setDisplayCadenceMs(Float.NaN)
        assertTrue(gov.displayCadenceMs.isNaN())
        assertEquals("no cadence ⇒ the declared base, not the last measured one", 16.0f, gov.maxFrameP95Ms, 0.001f)
    }

    // =============================================================================================
    // 2. Suppression — fresh, valid, positive, and narrow
    // =============================================================================================

    @Test
    fun aFreshDisplayCappedVerdictSuppressesFrameP95Demotion() {
        val gov = governor(declared = 16.0f)
        // The governor believes the panel is 60 Hz; the attributor observed a 25 Hz panel period.
        gov.setDisplayCadenceMs(PANEL_60HZ_MS)
        gov.reportFrameAttribution(displayCapped = true, cadenceMs = PANEL_25HZ_MS, atMs = AFTER_DWELL)

        feed(gov, durationMs = PANEL_25HZ_MS, nowMs = AFTER_DWELL)
        gov.evaluate(AFTER_DWELL)
        gov.evaluate(AFTER_DWELL + 1_600L)

        assertTrue("40 ms p95 exceeds the 60 Hz-derived budget", gov.frameTimeP95Ms > gov.maxFrameP95Ms)
        assertTrue("the verdict must be what suppressed it", gov.frameP95SuppressedByDisplayCap)
        assertEquals(
            "a display-capped frame is not a demotion cause",
            PerformanceGovernor.MAX_TRACKER_CADENCE_HZ,
            gov.targetTrackerCadenceHz
        )
        assertEquals("none", gov.lastTransitionReason)
    }

    @Test
    fun aVerdictThatIsNotFreshCannotSuppress() {
        val gov = governor(declared = 16.0f)
        gov.setDisplayCadenceMs(PANEL_60HZ_MS)
        // Produced before the freshness window opened relative to the evaluation.
        gov.reportFrameAttribution(
            displayCapped = true,
            cadenceMs = PANEL_25HZ_MS,
            atMs = 1_000L,
            loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
        )

        feed(gov, durationMs = PANEL_25HZ_MS, nowMs = AFTER_DWELL)
        gov.evaluate(AFTER_DWELL)
        gov.evaluate(AFTER_DWELL + 1_600L)

        assertFalse(gov.frameP95SuppressedByDisplayCap)

        // With fresh, non-suppressed attribution the tracker demotion still fires (A01: only
        // independent tracker safety steps remain; there is no legacy visual ladder).
        gov.reportFrameAttribution(
            displayCapped = false,
            cadenceMs = PANEL_25HZ_MS,
            atMs = AFTER_DWELL + 1_600L,
            loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
        )
        gov.evaluate(AFTER_DWELL + 1_600L)
        gov.evaluate(AFTER_DWELL + 3_200L)
        assertTrue(
            "stale display-capped evidence must not hide an overload: ${gov.lastTransitionReason}",
            gov.lastTransitionReason.startsWith("demote:")
        )
    }

    @Test
    fun freshnessIsInclusiveAtTheBoundary() {
        // age == ATTRIBUTION_FRESHNESS_MS is still fresh; one millisecond more is not.
        val fresh = governor(declared = 16.0f)
        fresh.setDisplayCadenceMs(PANEL_60HZ_MS)
        val at = AFTER_DWELL - PerformanceGovernor.ATTRIBUTION_FRESHNESS_MS
        fresh.reportFrameAttribution(true, PANEL_25HZ_MS, at)
        feed(fresh, PANEL_25HZ_MS, AFTER_DWELL)
        fresh.evaluate(AFTER_DWELL)
        assertTrue("exactly one window old is fresh", fresh.frameP95SuppressedByDisplayCap)

        val stale = governor(declared = 16.0f)
        stale.setDisplayCadenceMs(PANEL_60HZ_MS)
        stale.reportFrameAttribution(true, PANEL_25HZ_MS, at - 1L)
        feed(stale, PANEL_25HZ_MS, AFTER_DWELL)
        stale.evaluate(AFTER_DWELL)
        assertFalse("one millisecond past the window is stale", stale.frameP95SuppressedByDisplayCap)
    }

    @Test
    fun aNegativeVerdictDoesNotSuppress() {
        val gov = governor(declared = 16.0f)
        gov.setDisplayCadenceMs(PANEL_60HZ_MS)
        gov.reportFrameAttribution(
            displayCapped = false,
            cadenceMs = PANEL_25HZ_MS,
            atMs = AFTER_DWELL,
            loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
        )

        feed(gov, PANEL_25HZ_MS, AFTER_DWELL)
        gov.evaluate(AFTER_DWELL)
        gov.evaluate(AFTER_DWELL + 1_600L)

        assertFalse(gov.frameP95SuppressedByDisplayCap)
        assertTrue(gov.lastTransitionReason.startsWith("demote:"))
    }

    @Test
    fun suppressionRequiresAMeasuredSlowCadence() {
        // A display-capped verdict only means something when the panel period is long.
        for (cadence in listOf(Float.NaN, PANEL_60HZ_MS, 20.0f)) {
            val gov = governor(declared = 16.0f)
            gov.setDisplayCadenceMs(PANEL_60HZ_MS)
            gov.reportFrameAttribution(true, cadence, AFTER_DWELL)
            feed(gov, PANEL_25HZ_MS, AFTER_DWELL)
            gov.evaluate(AFTER_DWELL)
            assertFalse("cadence=$cadence must not qualify", gov.frameP95SuppressedByDisplayCap)
        }
    }

    @Test
    fun suppressionNeverHidesAnOverloadSlowerThanThePanelPeriod() {
        // The decisive negative control: the verdict is fresh and positive, the panel is slow, but
        // the p95 is 25 % past the panel period — that is the workload, not the display.
        val gov = governor(declared = 16.0f)
        gov.setDisplayCadenceMs(PANEL_60HZ_MS)
        gov.reportFrameAttribution(
            displayCapped = true,
            cadenceMs = PANEL_25HZ_MS,
            atMs = AFTER_DWELL,
            loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
        )

        val tooSlow = PANEL_25HZ_MS * PerformanceGovernor.DISPLAY_CAP_P95_TOLERANCE + 1.0f
        feed(gov, tooSlow, AFTER_DWELL)
        gov.evaluate(AFTER_DWELL)
        gov.evaluate(AFTER_DWELL + 1_600L)

        assertFalse(
            "a p95 beyond the panel tolerance is genuine overload",
            gov.frameP95SuppressedByDisplayCap
        )
        assertTrue(gov.lastTransitionReason.startsWith("demote:"))
    }

    @Test
    fun suppressionNeverBlocksThermalDemotion() {
        val gov = governor(declared = 16.0f)
        gov.setDisplayCadenceMs(PANEL_60HZ_MS)
        gov.thermalMonitor.reportThermalStatus(ThermalMonitor.THERMAL_STATUS_MODERATE)
        gov.reportFrameAttribution(
            displayCapped = true,
            cadenceMs = PANEL_25HZ_MS,
            atMs = AFTER_DWELL,
            loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
        )

        feed(gov, PANEL_25HZ_MS, AFTER_DWELL)
        gov.evaluate(AFTER_DWELL)
        gov.evaluate(AFTER_DWELL + 1_600L)

        assertTrue("frame-p95 was suppressed", gov.frameP95SuppressedByDisplayCap)
        assertTrue(
            "thermal pressure must still demote: ${gov.lastTransitionReason}",
            gov.lastTransitionReason.startsWith("demote:thermal")
        )
    }

    @Test
    fun suppressionNeverBlocksMemoryPressureDemotion() {
        val gov = governor(declared = 16.0f)
        gov.setDisplayCadenceMs(PANEL_60HZ_MS)
        gov.thermalMonitor.reportMemoryTrim(
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            lowMemory = true
        )
        assertTrue(gov.isMemoryPressured)
        gov.reportFrameAttribution(
            displayCapped = true,
            cadenceMs = PANEL_25HZ_MS,
            atMs = AFTER_DWELL,
            loadCause = PerformanceGovernor.LoadCause.CPU_BOUND
        )

        feed(gov, PANEL_25HZ_MS, AFTER_DWELL)
        gov.evaluate(AFTER_DWELL)
        gov.evaluate(AFTER_DWELL + 1_600L)

        assertTrue(gov.frameP95SuppressedByDisplayCap)
        assertTrue(
            "memory pressure must still demote: ${gov.lastTransitionReason}",
            gov.lastTransitionReason.startsWith("demote:memPressure")
        )
    }

    @Test
    fun aResetClearsSuppressionEvidenceButKeepsTheMeasuredCadence() {
        val gov = governor(declared = 16.0f, cadenceMs = PANEL_30HZ_MS)
        gov.reportFrameAttribution(true, PANEL_30HZ_MS, AFTER_DWELL)
        feed(gov, PANEL_30HZ_MS, AFTER_DWELL)
        assertEquals(PANEL_30HZ_MS, gov.displayCadenceMs, 0.001f)

        gov.reset(nowMs = 20_000L)

        assertTrue("cadence is a device fact and survives", gov.displayCadenceMs.isFinite())
        assertNull("the previous Lens's declaration does not survive", gov.packageMaxFrameMsP95)
        assertFalse("evidence from the previous session does not survive", gov.frameP95SuppressedByDisplayCap)
        // A stale verdict must not be resurrected by the next evaluation.
        feed(gov, PANEL_30HZ_MS, 23_000L)
        gov.evaluate(23_000L)
        assertFalse(gov.frameP95SuppressedByDisplayCap)
    }

    @Test
    fun theSuppressionThresholdsRelateToTheAttributorsAsDocumented() {
        // The cadence floor must agree: if it drifts, a verdict the attributor produces is silently
        // rejected by the governor, or vice versa, and suppression stops working with no error.
        assertEquals(
            BottleneckAttributor.LOW_CADENCE_MS,
            PerformanceGovernor.DISPLAY_CAP_LOW_CADENCE_MS,
            0.001f
        )
        // The p95 gate must be *stricter* than the classifier's tolerance, so a verdict that was
        // generously reached can still not speak for a window well past the panel period.
        assertTrue(
            PerformanceGovernor.DISPLAY_CAP_P95_TOLERANCE < BottleneckAttributor.CADENCE_TOLERANCE
        )
    }

    @Test
    fun theAttributorReallyProducesDisplayCappedAtThatCadence() {
        // The other half of the contract: the governor trusts a bit the attributor sets.
        val attributor = BottleneckAttributor()
        val inputs = AttributionInputs()
        inputs.frameIntervalMs = PANEL_30HZ_MS
        inputs.cadenceMs = PANEL_30HZ_MS
        inputs.reclaimAvailability = MetricAvailability.UNAVAILABLE
        assertEquals(Bottleneck.DISPLAY_CAPPED, attributor.attribute(inputs))
    }

    // =============================================================================================
    // 3. Budget isolation and plan stability
    // =============================================================================================

    @Test
    fun aLensSwitchReplacesTheFrameTargetAndAResetClearsIt() {
        val gov = governor()
        gov.applyPackageFrameBudget(16.0f)
        assertEquals(16.0f, gov.maxFrameP95Ms, 0.001f)

        gov.applyPackageFrameBudget(20.0f)
        assertEquals(20.0f, gov.maxFrameP95Ms, 0.001f)

        gov.reset(nowMs = 20_000L)
        assertNull(gov.packageMaxFrameMsP95)
        assertEquals(PerformanceGovernor.MAX_P95_MS, gov.maxFrameP95Ms, 0.001f)
    }

    @Test
    fun theCompilerStampsTheDeclaredTargetOntoTheEffect() {
        val withBudget = Compiler.compile(manifest(maxFrameMsP95 = 20.0), java.io.File("."))
        assertEquals(20.0f, withBudget.budgets.maxFrameMsP95!!, 0.001f)

        val gov = governor()
        gov.applyPackageFrameBudget(withBudget.budgets.maxFrameMsP95)
        assertEquals("applying the effect budget re-derives the target", 20.0f, gov.maxFrameP95Ms, 0.001f)

        val without = Compiler.compile(manifest(maxFrameMsP95 = null), java.io.File("."))
        gov.applyPackageFrameBudget(without.budgets.maxFrameMsP95)
        assertEquals(
            "a Lens with no declaration must restore the defaults",
            PerformanceGovernor.MAX_P95_MS,
            gov.maxFrameP95Ms,
            0.001f
        )
    }

    @Test
    fun changingTheFrameTargetOnlyUpdatesBudgetTelemetry() {
        val gov = governor()
        gov.applyPackageFrameBudget(20.0f)
        assertEquals(20.0f, gov.packageMaxFrameMsP95!!, 0.001f)
        val firstConfig = com.example.engine.runtime.RuntimeVisualConfig.AUTHORED_DEFAULT

        gov.applyPackageFrameBudget(25.0f)
        assertEquals(25.0f, gov.packageMaxFrameMsP95!!, 0.001f)
        assertEquals(25.0f, gov.maxFrameP95Ms, 0.001f)
        // A01: the governor holds no mutable visual plan/epoch; the budget is telemetry only.
        val methodNames = PerformanceGovernor::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse("publishQualityPlan must be retired", "publishQualityPlan" in methodNames)
        assertEquals(firstConfig, com.example.engine.runtime.RuntimeVisualConfig.AUTHORED_DEFAULT)
    }

    @Test
    fun theBindingBudgetIsVisibleAsTelemetry() {
        val gov = governor(declared = 16.0f, cadenceMs = PANEL_60HZ_MS)
        val telemetry = gov.frameBudgetTelemetry()
        assertTrue(telemetry, telemetry.contains("budget="))
        assertTrue(telemetry, telemetry.contains("headroom="))

        val summary = gov.formatHudGovernorSummary(11_000L)
        assertTrue("the HUD line must carry the binding budget: $summary", summary.contains("budget="))
        assertTrue("and the pre-existing fields: $summary", summary.contains("Gov: "))
    }

    // =============================================================================================
    // 4. Render-target estimation at the actual viewport
    // =============================================================================================

    @Test
    fun theReferenceViewportEstimateIsUnchangedByTheNewParameter() {
        val model = modelWith(
            targets = listOf(target("\$scene", 1.0f, withDepth = true)),
            samples = 4,
            chains = listOf(RtMemoryBudget.PostChain("\$scene", 1.0f, 4))
        )
        val byDefault = RtMemoryBudget.estimate(
            model.declared, model.sceneAa, model.sceneMsaaSamples, model.oitRequested,
            model.postChains, model.maskIds
        )
        val explicit = model.estimateAt(
            RtMemoryBudget.REFERENCE_WIDTH,
            RtMemoryBudget.REFERENCE_HEIGHT
        )
        assertEquals(byDefault.totalBytes, explicit.totalBytes)
    }

    @Test
    fun sceneDerivedTermsShrinkWithTheViewport() {
        val model = modelWith(
            targets = listOf(target("\$scene", 1.0f, withDepth = true)),
            samples = 4,
            chains = listOf(RtMemoryBudget.PostChain("\$scene", 1.0f, 4)),
            masks = setOf("cheeks")
        )
        val reference = model.estimateAt(1080, 1920)
        val half = model.estimateAt(540, 960)

        assertTrue("half the pixels must cost fewer bytes", half.totalBytes < reference.totalBytes)
        // Every term in this model is viewport-sized, so the ratio is a quarter to within rounding.
        val ratio = half.totalBytes.toDouble() / reference.totalBytes.toDouble()
        assertTrue("ratio was $ratio", ratio in 0.24..0.26)
    }

    @Test
    fun aNamedTargetAtHalfResolutionIsAQuarterOfAFullOnesBytes() {
        val full = modelWith(targets = listOf(target("\$rt:a", 1.0f))).estimateAt(1080, 1920)
        val half = modelWith(targets = listOf(target("\$rt:a", 0.5f))).estimateAt(1080, 1920)
        assertEquals(
            full.declaredBytes / 4,
            half.declaredBytes
        )
    }

    @Test
    fun runtimeAaAndOitResolutionLowerTheEstimate() {
        // MSAA demotion / TAA-off / OIT-off are runtime facts, not viewport facts — this is why the
        // model is re-evaluated with resolved parameters instead of scaling the declared figure.
        val declared = modelWith(
            targets = listOf(target("\$scene", 1.0f, withDepth = true)),
            samples = 4,
            oit = true,
            aa = RtMemoryBudget.SceneAa.MSAA
        )
        val resolved = declared.resolved(sceneAa = RtMemoryBudget.SceneAa.OFF, sceneMsaaSamples = 1, oitRequested = false)

        val declaredBytes = declared.estimateAt(1080, 1920).totalBytes
        val resolvedBytes = resolved.estimateAt(1080, 1920).totalBytes
        assertTrue(
            "AA/OIT demotion must lower the live estimate ($resolvedBytes vs $declaredBytes)",
            resolvedBytes < declaredBytes
        )
    }

    @Test
    fun thePostPingPongTermIsCountCappedNotLinear() {
        // The cache is keyed by (pixel count, format), so the chains have to differ in scale and
        // format to be distinct entries at all. Eight distinct entries exceed the cap of four.
        val many = (0 until 8).map {
            RtMemoryBudget.PostChain("rt$it", 0.50f + it * 0.05f, if (it % 2 == 0) 4 else 8)
        }
        val manyBytes = modelWith(chains = many).estimateAt(1080, 1920).postPingPongBytes

        fun bytesOf(chains: List<RtMemoryBudget.PostChain>) = chains.sumOf {
            RtMemoryBudget.pixelsOf(it.scale, 1080, 1920) * it.bytesPerPixel.toLong()
        }
        assertEquals("only the cheapest four entries are resident", bytesOf(many.take(4)), manyBytes)
        assertTrue(
            "eight chains must not cost eight textures — the term saturates",
            manyBytes < bytesOf(many)
        )
    }

    @Test
    fun theViewportReportIsTelemetryAndComparesAgainstTheAbsoluteCap() {
        val model = modelWith(
            targets = listOf(target("\$scene", 1.0f, withDepth = true)),
            samples = 4,
            chains = listOf(RtMemoryBudget.PostChain("\$scene", 1.0f, 4))
        )
        val live = RtMemoryBudget.compareAtViewport(model, 720, 1280, declaredLimit = 1L)

        assertEquals(720, live.viewportWidth)
        assertEquals(1280, live.viewportHeight)
        assertTrue(live.referenceBytes > 0L)
        assertTrue("a smaller viewport still costs fewer bytes", live.liveBytes < live.referenceBytes)
        assertTrue("the declared cap is compared unscaled", live.overDeclaredLimitAtLive)
        assertFalse(live.overEngineCapAtLive)
        assertFalse(live.overEngineCapAtReference)
        assertTrue(live.describe().contains("RT budget live="))

        // The engine cap is a reference-viewport number; a 4K surface can legitimately exceed it.
        val huge = RtMemoryBudget.compareAtViewport(model, 10_000, 10_000, declaredLimit = null)
        assertTrue(huge.liveBytes > RenderGraphContract.MAX_RT_BYTES_1080P)
        assertTrue(huge.overEngineCapAtLive)
        assertFalse("the reference contract is unchanged", huge.overEngineCapAtReference)
    }

    @Test
    fun theCompiledEffectCarriesTheModelItWasCompiledFrom() {
        val effect = Compiler.compile(manifest(maxFrameMsP95 = null), java.io.File("."))
        assertTrue(
            "every compiled effect retains its model so the runtime can re-estimate it",
            effect.rtBudgetModel != null
        )
        val reference = effect.rtBudgetModel!!.estimateAt()
        assertTrue(reference.totalBytes > 0L)
        // The default implicit `$scene` target alone exceeds the byte model's zero point.
        assertTrue(reference.totalBytes >= 1080L * 1920L * 4L)
        assertEquals("instancing must not lose the model", effect.rtBudgetModel, effect.newRuntimeInstance().rtBudgetModel)
    }

    // =============================================================================================
    // 5. P2.3 hardening: publication is thread-safe
    // =============================================================================================

    @Test
    fun concurrentDeviceProfilePublicationRemainsConsistent() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        val threads = 8
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val workers = (0 until threads).map { i ->
            Thread {
                start.await()
                repeat(250) {
                    val profile = if ((i + it) % 2 == 0) {
                        DeviceProfile("Mali-T830", "ARM", DeviceProfile.GpuClass.LOW, DeviceProfile.ProfileSource.GL_PROBE)
                    } else {
                        DeviceProfile("Adreno (TM) 640", "Qualcomm", DeviceProfile.GpuClass.HIGH, DeviceProfile.ProfileSource.GL_PROBE)
                    }
                    gov.applyDeviceProfile(profile, nowMs = 10_000L)
                }
                done.countDown()
            }.apply { start() }
        }
        start.countDown()
        assertTrue("workers must finish", done.await(10, TimeUnit.SECONDS))
        workers.forEach { it.join() }

        // A01: only non-tier recorded GPU facts remain; a LOW/HIGH race leaves a valid class and
        // never moves the tracker analysis starting size.
        assertTrue(
            gov.capability.gpuClass == DeviceProfile.GpuClass.LOW ||
                gov.capability.gpuClass == DeviceProfile.GpuClass.HIGH
        )
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_HIGH_PX, gov.capability.startingAnalysisSizePx)
        val capabilityFields = PerformanceGovernor.DeviceCapability::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("ceilingTier must be retired", "ceilingTier" in capabilityFields)
        assertFalse("startingTier must be retired", "startingTier" in capabilityFields)
    }

    // =============================================================================================
    // Helpers
    // =============================================================================================

    private fun governor(
        declared: Float? = null,
        cadenceMs: Float = Float.NaN
    ): PerformanceGovernor {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        gov.reset(nowMs = T0)
        if (cadenceMs.isFinite()) gov.setDisplayCadenceMs(cadenceMs)
        gov.applyPackageFrameBudget(declared)
        return gov
    }

    /**
     * Frames at a fixed timestamp. The 60-entry window is what the p95 is taken over, so this fills
     * it with a single value before [PerformanceGovernor.evaluate] runs.
     */
    private fun feed(gov: PerformanceGovernor, durationMs: Float, nowMs: Long, count: Int = 60) {
        repeat(count) {
            gov.recordFrameDuration(
                durationMs = durationMs,
                nowMs = nowMs,
                isContinuousRender = true
            )
        }
    }

    private fun manifest(maxFrameMsP95: Double?): JSONObject {
        // No chained `put` calls: on this SDK stub `JSONObject.put` is a platform type that can
        // return null, so `.put(...).put(...)` NPEs at runtime.
        val json = JSONObject()
        json.put("schema", "xfilter/3")
        json.put("id", "p24_runtime_probe")
        json.put("name", "P2.4 runtime probe")
        val node = JSONObject()
        node.put("id", "root")
        node.put("type", "group")
        json.put("nodes", JSONArray().apply { put(node) })
        if (maxFrameMsP95 != null) {
            val budgets = JSONObject()
            budgets.put("maxFrameMsP95", maxFrameMsP95)
            json.put("budgets", budgets)
        }
        return json
    }

    private fun target(id: String, scale: Float, withDepth: Boolean = false) =
        RtMemoryBudget.DeclaredTarget(id = id, bytesPerPixel = 4, scale = scale, withDepth = withDepth)

    private fun modelWith(
        targets: List<RtMemoryBudget.DeclaredTarget> = emptyList(),
        samples: Int = 1,
        aa: RtMemoryBudget.SceneAa = RtMemoryBudget.SceneAa.OFF,
        oit: Boolean = false,
        chains: List<RtMemoryBudget.PostChain> = emptyList(),
        masks: Set<String> = emptySet()
    ) = RtMemoryBudget.Model(
        declared = targets,
        sceneAa = aa,
        sceneMsaaSamples = samples,
        oitRequested = oit,
        postChains = chains,
        maskIds = masks
    )
}