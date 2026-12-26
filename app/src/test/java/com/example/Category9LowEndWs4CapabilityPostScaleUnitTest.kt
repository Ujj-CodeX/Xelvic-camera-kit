package com.example

import com.example.engine.governor.DeviceProfile
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.PerformanceGovernor.LoadCause
import com.example.engine.governor.TierPolicy
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.UvRegistry
import com.example.engine.render.PostRenderer
import com.example.engine.render.RenderGraph
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Low-end performance correction — WS-4: capability-scoped post-scale overlay.
 *
 * Headless: the plan and the recorded [PostRenderer.PostPassPlan]s are asserted; GL binding parity
 * and visual sign-off remain device gates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9LowEndWs4CapabilityPostScaleUnitTest {

    private fun activateGpuBound(gov: PerformanceGovernor, nowMs: Long = 1_000L) {
        gov.reportFrameAttribution(
            displayCapped = false,
            cadenceMs = Float.NaN,
            atMs = nowMs,
            loadCause = LoadCause.GPU_BOUND
        )
        gov.evaluate(nowMs)
        assertTrue("precondition: fresh GPU_BOUND must arm the overlay", gov.gpuBoundOverlayActive)
    }

    private fun renderPlans(
        effect: com.example.engine.scene.CompiledEffect,
        gov: PerformanceGovernor,
        size: Int = 256
    ): Map<String, PostRenderer.PostPassPlan> {
        val face = visibleFaceState()
        val evaluator = SceneEvaluator(maxNodes = 16)
        evaluator.evaluate(effect, face, effect.propertySlots)
        val graph = RenderGraph()
        graph.render(effect, face, evaluator, size, size, governor = gov)
        return graph.post.lastPostPassPlans.associateBy { it.nodeId }
    }

    @Test
    fun capableDeviceNeverGetsTheOverlayEvenWhenGpuBound() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        gov.reset(nowMs = 0L)
        val effect = Compiler.compile(manifest(), File("."))
        val baseline = gov.publishQualityPlan(effect).config
        // Tier A authors a blur override; it is present in the config but must never scale blur.
        assertEquals(mapOf("dream_blur" to 0.5f), baseline.passScaleOverrides)
        assertTrue(baseline.deviceGatedPassScales.isEmpty())

        activateGpuBound(gov)
        val config = gov.publishQualityPlan(effect).config
        assertEquals("Capable Tier A must stay byte-identical", baseline, config)

        val plans = renderPlans(effect, gov)
        assertEquals(1.0f, plans.getValue("skin_pass").appliedScale)
        assertEquals(1.0f, plans.getValue("soft_glow").appliedScale)
        assertEquals("blur must stay full-res on a capable device", 1.0f, plans.getValue("dream_blur").appliedScale)
        assertEquals(1.0f, plans.getValue("grade_pass").appliedScale)
    }

    @Test
    fun entryDeviceCapsOnlyAllowListedPostPassesWhenGpuBound() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = true)
        gov.reset(nowMs = 0L)
        val effect = Compiler.compile(manifest(), File("."))
        val before = gov.publishQualityPlan(effect).config

        activateGpuBound(gov)
        val plan = gov.publishQualityPlan(effect)
        val config = plan.config

        // Only the scale maps change; no global render-resolution/tier/texture change.
        assertEquals(before.tierId, config.tierId)
        assertEquals(before.textureMaxSize, config.textureMaxSize)
        assertEquals(before.disabledPasses, config.disabledPasses)
        assertEquals(before.disableTaa, config.disableTaa)
        assertEquals(before.disableMsaa, config.disableMsaa)
        assertEquals(before.disableOit, config.disableOit)

        assertEquals("bilateral capped to half-res", 0.5f, TierPolicy.resolvePostScale("skin_pass", "bilateral", config))
        assertEquals("softFocus capped to quarter-res", 0.25f, TierPolicy.resolvePostScale("soft_glow", "softFocus", config))
        assertEquals("blur is device-gated at half-res", 0.5f, TierPolicy.resolveDeviceGatedPostScale("dream_blur", "blur", config))
        assertEquals("non-allow-listed colorGrade stays full-res", 1f, TierPolicy.resolvePostScale("grade_pass", "colorGrade", config))
        assertEquals("tracking cadence untouched", 30, gov.targetTrackerCadenceHz)

        val plans = renderPlans(effect, gov)
        val skin = plans.getValue("skin_pass")
        assertEquals(0.5f, skin.appliedScale)
        assertEquals(128, skin.outputWidth)
        assertEquals(128, skin.outputHeight)
        assertTrue(skin.usedScaledTarget)

        val glow = plans.getValue("soft_glow")
        assertEquals(0.25f, glow.appliedScale)
        assertEquals(64, glow.outputWidth)
        assertEquals(64, glow.outputHeight)

        val blur = plans.getValue("dream_blur")
        assertEquals("blur scaled only through the device gate", 0.5f, blur.appliedScale)
        assertEquals(128, blur.outputWidth)
        assertEquals(128, blur.outputHeight)

        val grade = plans.getValue("grade_pass")
        assertEquals(1.0f, grade.appliedScale)
        assertEquals(256, grade.outputWidth)
        assertFalse(grade.usedScaledTarget)
    }

    @Test
    fun entryGpuProfileIsCapabilityScopedAndBlurGateCanBeDisabled() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        gov.reset(nowMs = 0L)
        // WS-1: an entry GPU selects starting Tier B without lowering the ceiling; it still
        // classifies the device as entry/low for the WS-4 overlay.
        gov.applyDeviceProfile(DeviceProfile.classify("Adreno (TM) 613", "Qualcomm"))
        assertEquals(PerformanceGovernor.Tier.A, gov.capability.ceilingTier)

        val effect = Compiler.compile(manifest(), File("."))
        activateGpuBound(gov)
        val config = gov.publishQualityPlan(effect).config
        assertEquals(0.5f, TierPolicy.resolvePostScale("skin_pass", "bilateral", config))
        assertEquals(0.5f, TierPolicy.resolveDeviceGatedPostScale("dream_blur", "blur", config))

        // Blur gate off: blur reverts to full-res while the allow-listed beauty caps remain.
        gov.deviceGatedBlurScalingEnabled = false
        val gatedOff = gov.publishQualityPlan(effect).config
        assertEquals(1f, TierPolicy.resolveDeviceGatedPostScale("dream_blur", "blur", gatedOff))
        assertEquals(0.5f, TierPolicy.resolvePostScale("skin_pass", "bilateral", gatedOff))
        val plans = renderPlans(effect, gov)
        assertEquals(1.0f, plans.getValue("dream_blur").appliedScale)
        assertEquals(0.5f, plans.getValue("skin_pass").appliedScale)
    }

    @Test
    fun authoredTierOverridesArePreservedAndNeverRaisedAndNeverScaleBlur() {
        // Capable device at Tier A: the manifest authors a blur override, which must be ignored
        // because blur is device-gated (not in the global allow-list).
        val capable = PerformanceGovernor(context = null, isLowEndDevice = false)
        capable.reset(nowMs = 0L)
        val effectA = Compiler.compile(manifest(), File("."))
        capable.publishQualityPlan(effectA)
        val plansA = renderPlans(effectA, capable)
        assertEquals("authored blur override must not scale blur on a capable device", 1.0f, plansA.getValue("dream_blur").appliedScale)

        // Entry device at Tier B: authored lower scales are kept (never raised), authored higher
        // scales are capped, authored blur remains device-gated.
        val entry = PerformanceGovernor(context = null, isLowEndDevice = true)
        entry.reset(nowMs = 0L)
        val effectB = Compiler.compile(manifest(tierBOverrides = true), File("."))
        activateGpuBound(entry)
        val config = entry.publishQualityPlan(effectB).config
        assertEquals("B", config.tierId)
        assertEquals("authored 0.25 for bilateral must not be raised", 0.25f, TierPolicy.resolvePostScale("skin_pass", "bilateral", config))
        assertEquals("authored 0.5 for softFocus is capped to 0.25", 0.25f, TierPolicy.resolvePostScale("soft_glow", "softFocus", config))
        assertEquals("blur override is device-gated", 0.5f, TierPolicy.resolveDeviceGatedPostScale("dream_blur", "blur", config))
        val plansB = renderPlans(effectB, entry)
        assertEquals(0.25f, plansB.getValue("skin_pass").appliedScale)
        assertEquals(64, plansB.getValue("skin_pass").outputWidth)
        assertEquals(0.25f, plansB.getValue("soft_glow").appliedScale)
        assertEquals(0.5f, plansB.getValue("dream_blur").appliedScale)
    }

    @Test
    fun staleOrAbsentAttributionDoesNotApplyTheOverlay() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = true)
        gov.reset(nowMs = 0L)
        val effect = Compiler.compile(manifest(), File("."))
        val baseline = gov.publishQualityPlan(effect).config

        // No attribution at all.
        gov.evaluate(1_000L)
        assertFalse(gov.gpuBoundOverlayActive)
        assertEquals(baseline, gov.publishQualityPlan(effect).config)

        // Stale attribution (> 3 s old) clears the flag.
        activateGpuBound(gov, nowMs = 2_000L)
        gov.evaluate(2_000L + PerformanceGovernor.ATTRIBUTION_FRESHNESS_MS + 1L)
        assertFalse(gov.gpuBoundOverlayActive)
        assertEquals(baseline, gov.publishQualityPlan(effect).config)
    }

    @Test
    fun qualityPlanEpochAndParityContractsArePreserved() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = true)
        gov.reset(nowMs = 0L)
        val effect = Compiler.compile(manifest(), File("."))
        val baselinePlan = gov.publishQualityPlan(effect)
        assertEquals(mapOf("dream_blur" to 0.5f), baselinePlan.config.passScaleOverrides)
        assertTrue(baselinePlan.config.deviceGatedPassScales.isEmpty())

        activateGpuBound(gov)
        val overlaid = gov.publishQualityPlan(effect)
        assertTrue("overlay changes the immutable plan config -> new epoch", overlaid.epochId > baselinePlan.epochId)
        assertEquals("tier is unchanged so no spring rebase boundary", baselinePlan.tierId, overlaid.tierId)

        // Preview / still / offscreen all consume the same snapshot for the epoch (D4).
        assertSame(overlaid, gov.currentQualityPlan(effect))
        assertSame(overlaid, gov.publishQualityPlan(effect))
        assertEquals(overlaid.config, gov.qualityPlanFor(effect))

        // Losing the GPU_BOUND attribution returns to the authored scales on a new epoch.
        gov.evaluate(1_000L + PerformanceGovernor.ATTRIBUTION_FRESHNESS_MS + 1L)
        val reverted = gov.publishQualityPlan(effect)
        assertTrue(reverted.epochId > overlaid.epochId)
        assertNotEquals(overlaid.config, reverted.config)
        assertEquals(mapOf("dream_blur" to 0.5f), reverted.config.passScaleOverrides)
        assertTrue(reverted.config.deviceGatedPassScales.isEmpty())
        assertNull(reverted.config.passScaleOverrides["skin_pass"])
    }

    private fun visibleFaceState(): FaceState {
        val uvs = UvRegistry.CANONICAL_UVS
        val landmarks = FloatArray(UvRegistry.TRACKER_LANDMARK_COUNT_WITH_IRIS * 3)
        for (i in 0 until UvRegistry.VERTEX_COUNT) {
            landmarks[i * 3] = 0.25f + uvs[i * 2] * 0.50f
            landmarks[i * 3 + 1] = 0.20f + uvs[i * 2 + 1] * 0.60f
            landmarks[i * 3 + 2] = -0.02f
        }
        val pose = FloatArray(16).apply { this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f; this[14] = -0.45f }
        return FaceState.create(
            timestampNs = 100_000_000L,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1.0f,
            isVisible = true,
            poseMatrix = pose,
            translation = floatArrayOf(0f, 0f, -0.45f),
            rotation = floatArrayOf(0f, 0f, 0f, 1f),
            scale = floatArrayOf(1f, 1f, 1f),
            yawDeg = 0f, pitchDeg = 0f, rollDeg = 0f,
            faceWidth = 0.14f,
            landmarks = landmarks,
            blendshapes = emptyMap(),
            acquisitionTimeNs = 100_000_000L,
            imageToViewTransform = null,
            imageWidth = 256, imageHeight = 256,
            isFrontCamera = false
        )
    }

    private fun manifest(tierBOverrides: Boolean = false): JSONObject {
        val json = JSONObject()
        json.put("schema", "xfilter/3")
        json.put("id", "ws4_post_scale")
        json.put("name", "WS-4 capability post scale")
        json.put("nodes", JSONArray().apply {
            put(JSONObject().apply {
                put("id", "skin_pass"); put("type", "post"); put("effect", "bilateral"); put("renderOrder", 1)
            })
            put(JSONObject().apply {
                put("id", "soft_glow"); put("type", "post"); put("effect", "softFocus"); put("renderOrder", 2)
            })
            put(JSONObject().apply {
                put("id", "dream_blur"); put("type", "post"); put("effect", "blur"); put("renderOrder", 3)
                put("params", JSONObject().apply { put("radius", 5.8); put("amount", 0.79) })
            })
            put(JSONObject().apply {
                put("id", "grade_pass"); put("type", "post"); put("effect", "colorGrade"); put("renderOrder", 4)
            })
        })
        val tierA = JSONObject()
        tierA.put("passScaleOverrides", JSONObject().apply {
            // Authored blur override: must never scale blur on a capable device.
            put("dream_blur", 0.5)
        })
        val tierB = JSONObject()
        tierB.put("passScaleOverrides", JSONObject().apply {
            if (tierBOverrides) {
                put("skin_pass", 0.25)
                put("soft_glow", 0.5)
                put("grade_pass", 0.25)
            }
            put("dream_blur", 0.5)
        })
        json.put("tiers", JSONObject().apply {
            put("A", tierA)
            put("B", tierB)
        })
        return json
    }
}
