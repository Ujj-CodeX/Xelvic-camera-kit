package com.example

import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.TierPolicy
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.UvRegistry
import com.example.engine.render.PostRenderer
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceState
import com.example.engine.render.RenderGraph
import org.json.JSONArray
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
 * P4.1 — canonical post-node scale resolution and the actual reduced-resolution pass plan.
 * Headless: the plan records the selected target dimensions; GL binding parity is the device gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase4PostScaleUnitTest {

    @Test
    fun postScalePrecedenceSnapsAndHonoursTheNodePostAndEffectKeys() {
        val config = TierPolicy.EffectiveTierConfig(
            tierId = "B",
            showNodes = emptySet(),
            hideNodes = emptySet(),
            disabledBehaviors = emptySet(),
            textureMaxSize = 512,
            passScaleOverrides = mapOf(
                "skin_pass" to 0.5f,
                "post:soft_pass" to 0.25f,
                "bilateral" to 0.25f
            )
        )
        assertEquals(0.5f, TierPolicy.resolvePostScale("skin_pass", "bilateral", config))
        assertEquals(0.25f, TierPolicy.resolvePostScale("other", "bilateral", config))
        assertEquals(0.25f, TierPolicy.resolvePostScale("soft_pass", "softFocus", config))
        assertEquals(1f, TierPolicy.resolvePostScale("none", "colorGrade", config))
        assertEquals(0.25f, TierPolicy.snapPostScale(0.125f))
        assertEquals(0.5f, TierPolicy.snapPostScale(0.4f))
        assertEquals(1f, TierPolicy.snapPostScale(0.9f))
        assertEquals(1f, TierPolicy.snapPostScale(Float.NaN))
    }

    @Test
    fun onlyTheBeautyAllowListIsScalable() {
        assertTrue(PostRenderer.isScalablePostEffect("skinSoften"))
        assertTrue(PostRenderer.isScalablePostEffect("bilateral"))
        assertTrue(PostRenderer.isScalablePostEffect("softFocus"))
        assertFalse(PostRenderer.isScalablePostEffect("colorGrade"))
        assertFalse(PostRenderer.isScalablePostEffect("warp"))
    }

    @Test
    fun tierOverrideProducesARealHalfResPlanAndLeavesUnsupportedEffectsFullRes() {
        val effect = Compiler.compile(manifest(), File("."))
        effect.activeTier = "B"
        // P4.6a: the coverage gate skips mask-driven beauty for an invisible face, so use a
        // visible tracking face to exercise the scale plan.
        val faceState = visibleFaceState()
        val evaluator = SceneEvaluator(maxNodes = 16)
        evaluator.evaluate(effect, faceState, effect.propertySlots)

        val graph = RenderGraph()
        graph.render(effect, faceState, evaluator, 256, 256)

        val skin = graph.post.lastPostPassPlans.first { it.nodeId == "skin_pass" }
        assertEquals(0.5f, skin.appliedScale)
        assertEquals(128, skin.outputWidth)
        assertEquals(128, skin.outputHeight)
        assertTrue(skin.usedScaledTarget)

        // A tier key on a non-allow-listed effect is ignored: no accidental grading at half-res.
        val grade = graph.post.lastPostPassPlans.first { it.nodeId == "grade_pass" }
        assertEquals(1.0f, grade.appliedScale)
        assertEquals(256, grade.outputWidth)
        assertFalse(grade.usedScaledTarget)
    }

    @Test
    fun aTierOverrideDoesNotChangeTheQualityPlanShape() {
        val gov = PerformanceGovernor(context = null, isLowEndDevice = false)
        val effect = Compiler.compile(manifest(), File("."))
        effect.activeTier = "B"
        val plan = gov.publishQualityPlan(effect)
        assertEquals("B", plan.config.tierId)
        assertEquals(0.5f, plan.config.passScaleOverrides["skin_pass"])
        // The plan still exposes only the existing config shape; no budget/scale side channel.
        assertEquals(plan, gov.currentQualityPlan(effect))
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
            lifecycle = com.example.engine.signal.FaceLifecycle.State.TRACKING,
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

    private fun manifest(): JSONObject {
        val json = JSONObject()
        json.put("schema", "xfilter/3")
        json.put("id", "p41_post_scale")
        json.put("name", "P4.1 post scale")
        json.put("nodes", JSONArray().apply {
            put(JSONObject().apply {
                put("id", "skin_pass")
                put("type", "post")
                put("effect", "bilateral")
                put("renderOrder", 1)
            })
            put(JSONObject().apply {
                put("id", "grade_pass")
                put("type", "post")
                put("effect", "colorGrade")
                put("renderOrder", 2)
            })
        })
        val tierB = JSONObject()
        tierB.put("passScaleOverrides", JSONObject().apply {
            put("skin_pass", 0.5)
            put("grade_pass", 0.25)
        })
        json.put("tiers", JSONObject().apply { put("B", tierB) })
        return json
    }
}
