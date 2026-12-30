package com.example

import com.example.engine.governor.DeviceProfile
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.PerformanceGovernor.LoadCause
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.UvRegistry
import com.example.engine.render.PostRenderer
import com.example.engine.render.RenderGraph
import com.example.engine.runtime.RuntimeVisualConfig
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Low-end performance correction — WS-4 + XACA A01: capability-scoped post-scale retirement.
 *
 * A01 migration: the legacy device-class / GPU-bound post-scale overlay (`TierPolicy`
 * `deviceGatedPassScales`, `publishQualityPlan`, `gpuBoundOverlayActive`) is permanently retired.
 * Post-pass scaling is owned exclusively by certified `ExecutionPlan.runtimeControls` carried in an
 * immutable [RuntimeVisualConfig]; device class and frame attribution never alter appearance.
 *
 * Headless: the recorded [PostRenderer.PostPassPlan]s are asserted; GL binding parity and visual
 * sign-off remain device gates.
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
    }

    private fun renderPlans(
        effect: com.example.engine.scene.CompiledEffect,
        gov: PerformanceGovernor? = null,
        visualConfig: RuntimeVisualConfig? = null,
        size: Int = 256
    ): Map<String, PostRenderer.PostPassPlan> {
        val face = visibleFaceState()
        val evaluator = SceneEvaluator(maxNodes = 16)
        evaluator.evaluate(effect, face, effect.propertySlots)
        val graph = RenderGraph()
        graph.render(effect, face, evaluator, size, size, governor = gov, visualConfig = visualConfig)
        return graph.post.lastPostPassPlans.associateBy { it.nodeId }
    }

    @Test
    fun deviceClassAndGpuBoundAttributionNeverAlterPlanOwnedVisualConfig() {
        val effect = Compiler.compile(manifest(), File("."))
        for (isLowEnd in listOf(true, false)) {
            val gov = PerformanceGovernor(context = null, isLowEndDevice = isLowEnd)
            gov.reset(nowMs = 0L)
            activateGpuBound(gov)

            // No legacy overlay APIs exist on the governor.
            val fieldNames = PerformanceGovernor::class.java.declaredFields.map { it.name }.toSet()
            val methodNames = PerformanceGovernor::class.java.declaredMethods.map { it.name }.toSet()
            assertFalse("gpuBoundOverlayActive must be retired", "gpuBoundOverlayActive" in fieldNames)
            assertFalse("deviceGatedBlurScalingEnabled must be retired", "deviceGatedBlurScalingEnabled" in fieldNames)
            assertFalse("publishQualityPlan must be retired", "publishQualityPlan" in methodNames)

            val plans = renderPlans(effect, gov = gov)
            assertEquals(1.0f, plans.getValue("skin_pass").appliedScale)
            assertEquals(1.0f, plans.getValue("soft_glow").appliedScale)
            assertEquals(1.0f, plans.getValue("dream_blur").appliedScale)
            assertEquals(1.0f, plans.getValue("grade_pass").appliedScale)
            assertEquals(256, plans.getValue("skin_pass").outputWidth)
            assertFalse(plans.getValue("skin_pass").usedScaledTarget)
        }
    }

    @Test
    fun certifiedVisualConfigScalesOnlyAllowListedPostPasses() {
        val effect = Compiler.compile(manifest(), File("."))
        val config = RuntimeVisualConfig(
            planId = "ws4_certified_plan",
            variantId = "universal",
            passScaleOverrides = mapOf(
                "skin_pass" to 0.5f,
                "soft_glow" to 0.25f,
                "dream_blur" to 0.5f,
                "grade_pass" to 0.25f
            )
        )
        val plans = renderPlans(effect, visualConfig = config)

        val skin = plans.getValue("skin_pass")
        assertEquals("bilateral capped to half-res", 0.5f, skin.appliedScale)
        assertEquals(128, skin.outputWidth)
        assertEquals(128, skin.outputHeight)
        assertTrue(skin.usedScaledTarget)

        val glow = plans.getValue("soft_glow")
        assertEquals("softFocus capped to quarter-res", 0.25f, glow.appliedScale)
        assertEquals(64, glow.outputWidth)
        assertEquals(64, glow.outputHeight)
        assertTrue(glow.usedScaledTarget)

        // Blur is not an approved scalable post effect: the legacy device-gated blur path is retired
        // and a scale entry for it is ignored.
        val blur = plans.getValue("dream_blur")
        assertEquals("blur must stay full-res", 1.0f, blur.appliedScale)
        assertEquals(256, blur.outputWidth)
        assertFalse(blur.usedScaledTarget)

        // Non-allow-listed colorGrade stays full-res.
        val grade = plans.getValue("grade_pass")
        assertEquals(1.0f, grade.appliedScale)
        assertEquals(256, grade.outputWidth)
        assertFalse(grade.usedScaledTarget)
    }

    @Test
    fun entryGpuProfileDoesNotApplyAnyPostScaleOverlay() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        gov.reset(nowMs = 0L)
        gov.applyDeviceProfile(DeviceProfile.classify("Adreno (TM) 613", "Qualcomm"))
        assertEquals(PerformanceGovernor.ANALYSIS_SIZE_LOW_PX, gov.capability.startingAnalysisSizePx)
        assertEquals(DeviceProfile.GpuClass.ENTRY, gov.capability.gpuClass)

        val effect = Compiler.compile(manifest(), File("."))
        activateGpuBound(gov)
        val plans = renderPlans(effect, gov = gov)
        assertEquals(1.0f, plans.getValue("skin_pass").appliedScale)
        assertEquals(1.0f, plans.getValue("soft_glow").appliedScale)
        assertEquals(1.0f, plans.getValue("dream_blur").appliedScale)
        assertEquals(30, gov.targetTrackerCadenceHz)
    }

    @Test
    fun authoredTierPassScaleOverridesAreIgnoredWithoutAPlanVisualConfig() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = true)
        gov.reset(nowMs = 0L)
        val effect = Compiler.compile(manifest(tierBOverrides = true), File("."))
        activateGpuBound(gov)

        // Legacy manifest tier overrides no longer reach the render path.
        val gated = renderPlans(effect, gov = gov)
        for (nodeId in listOf("skin_pass", "soft_glow", "dream_blur", "grade_pass")) {
            assertEquals("legacy tier override for $nodeId must be ignored", 1.0f, gated.getValue(nodeId).appliedScale)
            assertEquals(256, gated.getValue(nodeId).outputWidth)
        }

        // Only a certified RuntimeVisualConfig supplies authored scales (never raised by controls).
        val certified = RuntimeVisualConfig(
            planId = "ws4_plan",
            variantId = "universal",
            passScaleOverrides = mapOf("skin_pass" to 0.25f, "soft_glow" to 0.25f)
        )
        val plans = renderPlans(effect, gov = gov, visualConfig = certified)
        assertEquals(0.25f, plans.getValue("skin_pass").appliedScale)
        assertEquals(64, plans.getValue("skin_pass").outputWidth)
        assertEquals(0.25f, plans.getValue("soft_glow").appliedScale)
        assertEquals(1.0f, plans.getValue("dream_blur").appliedScale)
    }

    @Test
    fun staleOrAbsentGpuBoundAttributionLeavesVisualRenderingIdentical() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = true)
        gov.reset(nowMs = 0L)
        val effect = Compiler.compile(manifest(), File("."))

        // No attribution at all.
        gov.evaluate(1_000L)
        val absent = renderPlans(effect, gov = gov)
        assertEquals(1.0f, absent.getValue("skin_pass").appliedScale)

        // Stale attribution (> 3 s old) also yields no visual change.
        activateGpuBound(gov, nowMs = 2_000L)
        gov.evaluate(2_000L + PerformanceGovernor.ATTRIBUTION_FRESHNESS_MS + 1L)
        val stale = renderPlans(effect, gov = gov)
        assertEquals(1.0f, stale.getValue("skin_pass").appliedScale)
        assertEquals(1.0f, stale.getValue("soft_glow").appliedScale)
    }

    @Test
    fun runtimeControlStateRequiresABoundPlanAndCarriesNoLegacyQualityPlanEpoch() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = true)
        gov.reset(nowMs = 0L)
        gov.setRuntimeControlPlan(null)
        assertNull("No plan bound -> no runtime control state", gov.runtimeControlStateFor(null))

        val effect = Compiler.compile(manifest(), File("."))
        // CompiledEffect no longer exposes legacy tier state.
        val effectFields = com.example.engine.scene.CompiledEffect::class.java.declaredFields.map { it.name }.toSet()
        assertFalse("activeTier" in effectFields)
        assertFalse("tierOverrides" in effectFields)
        assertFalse("minTier" in effectFields)
        assertNull(gov.runtimeControlStateFor(null))
        // Rendering stays authored full-res regardless of governor state.
        val plans = renderPlans(effect, gov = gov)
        assertEquals(1.0f, plans.getValue("skin_pass").appliedScale)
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
