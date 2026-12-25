package com.example

import android.opengl.Matrix
import com.example.engine.governor.DeviceProfile
import com.example.engine.governor.FacialTransferPolicy
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.TierPolicy
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.FaceRegions
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.RenderGraph
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.FacialTransfer
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 10 W4 (P-W4.4) — facial transfer performance tier policy: zero-allocation resolution
 * from the published effective tier config, opt-in Tier C `disablePasses` / `paramOverrides`
 * reduction with authored-texture fallback, capability-aware selection and `maxFrameMsP95`
 * arbitration participation. No new RT / pass stage / per-frame allocation is introduced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W4PerformanceTierPolicyUnitTest {

    private lateinit var assetsRoot: File

    @Before
    fun setUp() {
        assetsRoot = listOf(
            File("src/main/assets"), File("app/src/main/assets"), File("../app/src/main/assets")
        ).first { it.exists() }
    }

    private fun tier(
        id: String,
        disablePasses: List<String>? = null,
        paramOverrides: Map<String, Double>? = null
    ): JSONObject {
        val obj = JSONObject()
        obj.put("id", id)
        if (disablePasses != null) obj.put("disablePasses", JSONArray(disablePasses))
        if (paramOverrides != null) {
            val params = JSONObject()
            for ((k, v) in paramOverrides) params.put(k, v)
            obj.put("paramOverrides", params)
        }
        return obj
    }

    private fun tiersArray(vararg entries: JSONObject): JSONArray {
        val arr = JSONArray()
        for (e in entries) arr.put(e)
        return arr
    }

    /** ref_sticker_2d (PNG sprite target) with additive transfer/tiers/budgets. */
    private fun stickerEffect(
        tiers: JSONArray?,
        strength: Double = 0.8,
        maxFrameMsP95: Double? = null
    ): CompiledEffect {
        val dir = File(assetsRoot, "filters/ref_sticker_2d")
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        val transfer = JSONObject()
        transfer.put("source", "left_eye")
        transfer.put("strength", strength)
        transfer.put("feather", 0.2)
        manifest.getJSONObject("materials").getJSONObject("mat_star").put("transfer", transfer)
        val features = manifest.getJSONObject("requires").getJSONArray("features")
        val updated = JSONArray()
        for (i in 0 until features.length()) updated.put(features.getString(i))
        updated.put("material.facialTransfer@1")
        manifest.getJSONObject("requires").put("features", updated)
        if (tiers != null) manifest.put("tiers", tiers)
        if (maxFrameMsP95 != null) {
            val budgets = JSONObject()
            budgets.put("maxFrameMsP95", maxFrameMsP95)
            manifest.put("budgets", budgets)
        }
        return Compiler.compile(manifest, dir)
    }

    /** Face-mesh transfer package (exercises the mask RT path in RenderGraph). */
    private fun faceMeshEffect(tiers: JSONArray?): CompiledEffect {
        val manifest = JSONObject()
        manifest.put("schema", "xfilter/3")
        manifest.put("id", "w4_perf_face")
        manifest.put("name", "W4 perf face")
        val asset = JSONObject()
        asset.put("id", "tex"); asset.put("type", "image"); asset.put("path", "tex.png")
        manifest.put("assets", JSONArray().put(asset))
        val params = JSONObject()
        params.put("map", "tex")
        val transfer = JSONObject()
        transfer.put("source", "left_eye"); transfer.put("strength", 0.8); transfer.put("feather", 0.2)
        val mat = JSONObject()
        mat.put("template", "faceTexture@1")
        mat.put("params", params)
        mat.put("transfer", transfer)
        val materials = JSONObject()
        materials.put("mat_face", mat)
        manifest.put("materials", materials)
        val node = JSONObject()
        node.put("id", "face"); node.put("type", "faceMesh"); node.put("material", "mat_face")
        manifest.put("nodes", JSONArray().put(node))
        if (tiers != null) manifest.put("tiers", tiers)
        assertTrue(
            "synthetic transfer manifest must validate: ${PackageValidator.validateManifest(manifest).errorReason}",
            PackageValidator.validateManifest(manifest).isValid
        )
        return Compiler.compile(manifest, File("."))
    }

    private fun faceState(faceIndex: Int = 0): FaceState {
        val landmarks = FloatArray(478 * 3) { 0.5f }
        for ((i, id) in FaceRegions.LEFT_EYE_CONTOUR.withIndex()) {
            landmarks[id * 3] = 0.32f + ((i % 2) * 0.04f - 0.02f)
            landmarks[id * 3 + 1] = 0.42f + ((i % 2) * 0.04f - 0.02f)
            landmarks[id * 3 + 2] = 0f
        }
        val transform = FloatArray(9).also { it[0] = 1f; it[4] = 1f; it[8] = 1f }
        val pose = FloatArray(16).also {
            it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f; it[14] = -0.5f
        }
        return FaceState.EMPTY.copy(
            timestampNs = 100_000_000L,
            poseTimestampNs = 100_000_000L,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            isVisible = true,
            poseMatrix = pose,
            landmarkPoseMatrix = pose,
            faceWidth = 0.16f,
            landmarks = landmarks,
            blendshapes = emptyMap(),
            imageWidth = 64,
            imageHeight = 64,
            isFrontCamera = false,
            imageToViewTransform = transform,
            faceIndex = faceIndex
        )
    }

    private fun transferOf(effect: CompiledEffect, matId: String = "mat_star"): FacialTransfer =
        effect.materials[matId]!!.facialTransfer!!

    // ---- defaults and compile-time keys ----------------------------------------------------

    @Test
    fun defaultsKeepAuthoredStrengthOnEveryTierWhenNoOverrideIsDeclared() {
        val noTiers = stickerEffect(tiers = null, strength = 0.8)
        val t = transferOf(noTiers)
        assertEquals(
            "compiled transfer precomputes material tier keys (no per-frame string building)",
            listOf("mat:mat_star.transferStrength", "mat_star.transferStrength", "mat:mat_star.transfer.strength"),
            t.tierStrengthKeys
        )
        for (tier in listOf(
            PerformanceGovernor.Tier.A, PerformanceGovernor.Tier.B, PerformanceGovernor.Tier.C
        )) {
            val cfg = TierPolicy.resolveEffectiveTier(noTiers, tier)
            assertEquals(
                "no tier override keeps the authored strength on $tier",
                0.8f, FacialTransferPolicy.effectiveStrength(t, "mat_star", cfg), 1e-6f
            )
        }
        // Explicit empty tier entries are also no-ops.
        val emptyTiers = stickerEffect(
            tiers = tiersArray(tier("A"), tier("B"), tier("C")), strength = 0.8
        )
        for (tier in listOf(
            PerformanceGovernor.Tier.A, PerformanceGovernor.Tier.B, PerformanceGovernor.Tier.C
        )) {
            assertEquals(
                0.8f,
                FacialTransferPolicy.effectiveStrength(
                    transferOf(emptyTiers), "mat_star", TierPolicy.resolveEffectiveTier(emptyTiers, tier)
                ),
                1e-6f
            )
        }
    }

    @Test
    fun tierCOverridesReduceOrDisableTransferDeterministically() {
        val tiers = tiersArray(
            tier("A"),
            tier("B", paramOverrides = mapOf("facialTransfer.strength" to 0.6)),
            tier("C", paramOverrides = mapOf("facialTransfer.strength" to 0.9, "mat:mat_star.transferStrength" to 0.25))
        )
        val effect = stickerEffect(tiers = tiers, strength = 0.8)
        val t = transferOf(effect)
        val a = TierPolicy.resolveEffectiveTier(effect, PerformanceGovernor.Tier.A)
        val b = TierPolicy.resolveEffectiveTier(effect, PerformanceGovernor.Tier.B)
        val c = TierPolicy.resolveEffectiveTier(effect, PerformanceGovernor.Tier.C)

        assertEquals(0.8f, FacialTransferPolicy.effectiveStrength(t, "mat_star", a), 1e-6f)
        assertEquals("global tier override lowers strength", 0.6f, FacialTransferPolicy.effectiveStrength(t, "mat_star", b), 1e-6f)
        assertEquals("material key wins over global key", 0.25f, FacialTransferPolicy.effectiveStrength(t, "mat_star", c), 1e-6f)
        assertEquals("deterministic repeated resolution", 0.25f, FacialTransferPolicy.effectiveStrength(t, "mat_star", c), 1e-6f)
        assertEquals("a lower tier does not stick to the next frame", 0.8f, FacialTransferPolicy.effectiveStrength(t, "mat_star", a), 1e-6f)

        val disabledTiers = tiersArray(
            tier("A"),
            tier("C", disablePasses = listOf("facialTransfer"))
        )
        val disabledEffect = stickerEffect(tiers = disabledTiers, strength = 0.8)
        val cDisabled = TierPolicy.resolveEffectiveTier(disabledEffect, PerformanceGovernor.Tier.C)
        assertTrue(FacialTransferPolicy.isDisabledInTier(cDisabled))
        assertEquals(0f, FacialTransferPolicy.effectiveStrength(transferOf(disabledEffect), "mat_star", cDisabled), 0f)
        assertEquals(
            "Tier A stays enabled",
            0.8f,
            FacialTransferPolicy.effectiveStrength(
                transferOf(disabledEffect), "mat_star",
                TierPolicy.resolveEffectiveTier(disabledEffect, PerformanceGovernor.Tier.A)
            ),
            1e-6f
        )

        val capEffect = stickerEffect(
            tiers = tiersArray(tier("A"), tier("C", disablePasses = listOf("material.facialTransfer@1"))),
            strength = 0.8
        )
        val capabilityToken = TierPolicy.resolveEffectiveTier(capEffect, PerformanceGovernor.Tier.C)
        assertTrue(FacialTransferPolicy.isDisabledInTier(capabilityToken))
        assertEquals(
            0f,
            FacialTransferPolicy.effectiveStrength(transferOf(capEffect), "mat_star", capabilityToken),
            0f
        )

        // Out-of-range values clamp to 0..1 (0 disables, the authored fallback).
        val clamped = stickerEffect(
            tiers = tiersArray(tier("A"), tier("B", paramOverrides = mapOf("facialTransfer.strength" to 5.0)),
                tier("C", paramOverrides = mapOf("facialTransfer.strength" to -1.0))),
            strength = 0.8
        )
        assertEquals(
            1f,
            FacialTransferPolicy.effectiveStrength(
                transferOf(clamped), "mat_star", TierPolicy.resolveEffectiveTier(clamped, PerformanceGovernor.Tier.B)
            ),
            0f
        )
        assertEquals(
            0f,
            FacialTransferPolicy.effectiveStrength(
                transferOf(clamped), "mat_star", TierPolicy.resolveEffectiveTier(clamped, PerformanceGovernor.Tier.C)
            ),
            0f
        )
    }

    // ---- capability + frame-budget arbitration --------------------------------------------

    @Test
    fun capabilityAwarePlanAndFrameBudgetDriveTheTierTransferUses() {
        val tiers = tiersArray(
            tier("A"),
            tier("B", paramOverrides = mapOf("facialTransfer.strength" to 0.5)),
            tier("C", paramOverrides = mapOf("facialTransfer.strength" to 0.2))
        )
        val effect = stickerEffect(tiers = tiers, strength = 0.8, maxFrameMsP95 = 20.0)
        val t = transferOf(effect)
        assertEquals(20f, effect.budgets.maxFrameMsP95!!, 1e-6f)
        val budgetModel = effect.rtBudgetModel
        assertNotNull("RT budget model must be present and unchanged", budgetModel)

        // Capable device starts at Tier A: authored strength, budget applied from the effect.
        val capable = PerformanceGovernor(context = null, isLowEndDevice = false)
        val planA = capable.publishQualityPlan(effect)
        assertEquals("A", planA.config.tierId)
        assertEquals("the declared maxFrameMsP95 target is applied", 20f, capable.packageMaxFrameMsP95!!, 1e-6f)
        assertEquals(0.8f, FacialTransferPolicy.effectiveStrength(t, "mat_star", planA.config), 1e-6f)

        // Low-end device capability starts at Tier B -> its transfer override applies.
        val lowEnd = PerformanceGovernor(context = null, isLowEndDevice = true)
        val planB = lowEnd.publishQualityPlan(effect)
        assertEquals(PerformanceGovernor.Tier.B, lowEnd.capability.startingTier)
        assertEquals("B", planB.config.tierId)
        assertEquals(0.5f, FacialTransferPolicy.effectiveStrength(t, "mat_star", planB.config), 1e-6f)

        // A LOW GPU profile lowers the ceiling to B one-way; the B config remains what renders.
        lowEnd.applyDeviceProfile(
            DeviceProfile("Mali-T830", "ARM", DeviceProfile.GpuClass.LOW, DeviceProfile.ProfileSource.GL_PROBE)
        )
        assertEquals(PerformanceGovernor.Tier.B, lowEnd.capability.ceilingTier)
        assertEquals(PerformanceGovernor.Tier.B, lowEnd.maxAttainableTier())
        assertEquals(
            0.5f,
            FacialTransferPolicy.effectiveStrength(t, "mat_star", lowEnd.publishQualityPlan(effect).config),
            1e-6f
        )

        // Frame-p95 arbited Tier C uses the Tier C transfer reduction deterministically.
        val planC = TierPolicy.resolveEffectiveTier(effect, PerformanceGovernor.Tier.C)
        assertEquals("C", planC.tierId)
        assertEquals(0.2f, FacialTransferPolicy.effectiveStrength(t, "mat_star", planC), 1e-6f)

        // No new RT/per-face state: budget model and runtime buffers are unchanged by tier policy.
        assertEquals(budgetModel, effect.rtBudgetModel)
        val runtime = effect.newRuntimeInstance()
        assertSame("shared compiled tier policy is not duplicated per face", effect.tierOverrides, runtime.tierOverrides)
        assertEquals(effect.budgets, runtime.budgets)
        assertEquals(0.2f, FacialTransferPolicy.effectiveStrength(transferOf(runtime), "mat_star", planC), 1e-6f)
    }

    // ---- render fallback and mask-skip behaviour -------------------------------------------

    @Test
    fun renderGraphAppliesTierStrengthAndSkipsTransferWorkWhenDisabled() {
        val tiers = tiersArray(
            tier("A"),
            tier("B", paramOverrides = mapOf("facialTransfer.strength" to 0.25)),
            tier("C", disablePasses = listOf("facialTransfer"))
        )
        val effect = stickerEffect(tiers = tiers, strength = 0.8)
        val state = faceState()
        val evaluator = SceneEvaluator()
        evaluator.evaluate(effect, state, effect.propertySlots)
        val graph = RenderGraph()

        graph.render(
            effect = effect, faceState = state, evaluator = evaluator,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78,
            tierConfig = TierPolicy.resolveEffectiveTier(effect, PerformanceGovernor.Tier.A)
        )
        assertEquals(listOf(0), graph.lastCharacterTransferFaceIndices)
        assertNotNull(graph.lastCharacterTransferFrameFor(0))
        assertTrue(graph.sprites.lastTransferActive)

        // Tier B reduced strength: transfer remains active (0.25 > 0).
        graph.render(
            effect = effect, faceState = state, evaluator = evaluator,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78,
            tierConfig = TierPolicy.resolveEffectiveTier(effect, PerformanceGovernor.Tier.B)
        )
        assertEquals(listOf(0), graph.lastCharacterTransferFaceIndices)
        assertTrue(graph.sprites.lastTransferActive)

        // Tier C disabled: no frame resolved, renderer receives no transfer -> authored texture.
        graph.render(
            effect = effect, faceState = state, evaluator = evaluator,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78,
            tierConfig = TierPolicy.resolveEffectiveTier(effect, PerformanceGovernor.Tier.C)
        )
        assertTrue(graph.lastCharacterTransferFaceIndices.isEmpty())
        assertEquals(null, graph.lastCharacterTransferFrameFor(0))
        assertFalse("disabled tier falls back to the authored sprite texture", graph.sprites.lastTransferActive)

        // A strength override of 0 disables deterministically too.
        val zeroTiers = tiersArray(tier("A"), tier("C", paramOverrides = mapOf("facialTransfer.strength" to 0.0)))
        val zeroEffect = stickerEffect(tiers = zeroTiers, strength = 0.8)
        val zeroEvaluator = SceneEvaluator()
        zeroEvaluator.evaluate(zeroEffect, state, zeroEffect.propertySlots)
        graph.render(
            effect = zeroEffect, faceState = state, evaluator = zeroEvaluator,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78,
            tierConfig = TierPolicy.resolveEffectiveTier(zeroEffect, PerformanceGovernor.Tier.C)
        )
        assertTrue(graph.lastCharacterTransferFaceIndices.isEmpty())
        assertFalse(graph.sprites.lastTransferActive)

        // Returning to Tier A re-enables transfer (no sticky tier state).
        graph.render(
            effect = effect, faceState = state, evaluator = evaluator,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78,
            tierConfig = TierPolicy.resolveEffectiveTier(effect, PerformanceGovernor.Tier.A)
        )
        assertEquals(listOf(0), graph.lastCharacterTransferFaceIndices)
    }

    @Test
    fun disabledTransferSkipsFaceMaskEvaluationForAuthoredFallback() {
        val tiers = tiersArray(tier("A"), tier("C", disablePasses = listOf("facialTransfer")))
        val effect = faceMeshEffect(tiers = tiers)
        val state = faceState()
        val evaluator = SceneEvaluator()
        evaluator.evaluate(effect, state, effect.propertySlots)
        val graph = RenderGraph()

        graph.render(
            effect = effect, faceState = state, evaluator = evaluator,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78,
            tierConfig = TierPolicy.resolveEffectiveTier(effect, PerformanceGovernor.Tier.A)
        )
        assertTrue(
            "Tier A evaluates the per-face transfer mask",
            graph.regionMask.lastEvaluatedMaskIds.any { it.contains("transfer_left_eye") }
        )

        graph.render(
            effect = effect, faceState = state, evaluator = evaluator,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78,
            tierConfig = TierPolicy.resolveEffectiveTier(effect, PerformanceGovernor.Tier.C)
        )
        assertFalse(
            "a disabled tier must skip transfer mask work entirely (authored fallback)",
            graph.regionMask.lastEvaluatedMaskIds.any { it.contains("transfer_left_eye") }
        )
    }
}
