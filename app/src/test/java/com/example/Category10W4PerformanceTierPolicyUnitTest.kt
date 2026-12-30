package com.example

import com.example.engine.governor.DeviceProfile
import com.example.engine.governor.PerformanceGovernor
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 10 W4 (P-W4.4) + XACA A01 — facial transfer performance policy.
 *
 * A01 migration: legacy Tier A/B/C `paramOverrides`/`disablePasses` transfer reduction and
 * `TierPolicy`/`FacialTransferPolicy` are permanently retired. Authored transfer strength is the
 * sole appearance source; device class and frame budgets never lower the authored transfer.
 * Preserved: compile-time material strength keys, zero per-frame allocation, `maxFrameMsP95`
 * budget application, and authored-texture fallback when authored strength is 0.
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
    private fun faceMeshEffect(
        tiers: JSONArray? = null,
        strength: Double = 0.8
    ): CompiledEffect {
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
        transfer.put("source", "left_eye"); transfer.put("strength", strength); transfer.put("feather", 0.2)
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
    fun authoredStrengthIsKeptAndLegacyTierOverridesAreRetired() {
        val noTiers = stickerEffect(tiers = null, strength = 0.8)
        val t = transferOf(noTiers)
        assertEquals(
            "compiled transfer precomputes material tier keys (no per-frame string building)",
            listOf("mat:mat_star.transferStrength", "mat_star.transferStrength", "mat:mat_star.transfer.strength"),
            t.tierStrengthKeys
        )
        assertEquals("authored strength is the sole appearance source", 0.8f, t.strength, 1e-6f)

        // Legacy tier manifests still compile but never alter the authored transfer strength:
        // no tier paramOverrides / disablePasses reduction path exists any more.
        val withTiers = stickerEffect(
            tiers = tiersArray(
                tier("A"),
                tier("B", paramOverrides = mapOf("facialTransfer.strength" to 0.6)),
                tier("C", paramOverrides = mapOf("facialTransfer.strength" to 0.25), disablePasses = listOf("facialTransfer"))
            ),
            strength = 0.8
        )
        assertEquals(0.8f, transferOf(withTiers).strength, 1e-6f)

        // TierPolicy / FacialTransferPolicy are removed from the production classpath; CompiledEffect
        // carries no legacy tier state.
        assertTrue(runCatching { Class.forName("com.example.engine.governor.TierPolicy") }.isFailure)
        assertTrue(runCatching { Class.forName("com.example.engine.governor.FacialTransferPolicy") }.isFailure)
        val effectFields = CompiledEffect::class.java.declaredFields.map { it.name }.toSet()
        for (legacy in listOf("minTier", "tierOverrides", "activeTier")) {
            assertFalse("CompiledEffect must not retain legacy field '$legacy'", legacy in effectFields)
        }
    }

    // ---- capability + frame-budget arbitration --------------------------------------------

    @Test
    fun capabilityAndFrameBudgetNeverAlterAuthoredTransferStrength() {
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

        // Capable device: declared maxFrameMsP95 budget is applied; authored strength stays 0.8.
        val capable = PerformanceGovernor(context = null, isLowEndDevice = false)
        capable.applyPackageFrameBudget(effect.budgets.maxFrameMsP95)
        assertEquals("the declared maxFrameMsP95 target is applied", 20f, capable.packageMaxFrameMsP95!!, 1e-6f)
        assertEquals(0.8f, t.strength, 1e-6f)

        // Low-end device + weak GPU profile: authored transfer strength is still unchanged.
        val lowEnd = PerformanceGovernor(context = null, isLowEndDevice = true)
        lowEnd.applyPackageFrameBudget(effect.budgets.maxFrameMsP95)
        lowEnd.applyDeviceProfile(
            DeviceProfile("Mali-T830", "ARM", DeviceProfile.GpuClass.LOW, DeviceProfile.ProfileSource.GL_PROBE)
        )
        assertEquals(DeviceProfile.GpuClass.LOW, lowEnd.capability.gpuClass)
        assertEquals(20f, lowEnd.packageMaxFrameMsP95!!, 1e-6f)
        assertEquals(0.8f, t.strength, 1e-6f)

        // No new RT/per-face state: the budget model and runtime buffers are unchanged.
        assertEquals(budgetModel, effect.rtBudgetModel)
        val runtime = effect.newRuntimeInstance()
        assertEquals(effect.budgets, runtime.budgets)
        assertEquals(0.8f, transferOf(runtime).strength, 1e-6f)
    }

    // ---- render behavior -------------------------------------------------------------------

    @Test
    fun renderGraphAlwaysAppliesAuthoredTransferStrengthRegardlessOfLegacyTiers() {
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
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78
        )
        assertEquals(listOf(0), graph.lastCharacterTransferFaceIndices)
        assertNotNull(graph.lastCharacterTransferFrameFor(0))
        assertTrue("authored transfer stays active despite legacy tiers", graph.sprites.lastTransferActive)

        // Returning to a fresh render is deterministic and non-sticky.
        graph.render(
            effect = effect, faceState = state, evaluator = evaluator,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78
        )
        assertEquals(listOf(0), graph.lastCharacterTransferFaceIndices)
        assertTrue(graph.sprites.lastTransferActive)

        // Authored strength 0 disables transfer deterministically (authored texture fallback).
        val zeroEffect = stickerEffect(tiers = tiers, strength = 0.0)
        val zeroEvaluator = SceneEvaluator()
        zeroEvaluator.evaluate(zeroEffect, state, zeroEffect.propertySlots)
        graph.render(
            effect = zeroEffect, faceState = state, evaluator = zeroEvaluator,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78
        )
        assertTrue(graph.lastCharacterTransferFaceIndices.isEmpty())
        assertFalse(graph.sprites.lastTransferActive)

        // Original effect still renders transfer afterwards (no sticky state).
        graph.render(
            effect = effect, faceState = state, evaluator = evaluator,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78
        )
        assertEquals(listOf(0), graph.lastCharacterTransferFaceIndices)
    }

    @Test
    fun authoredZeroStrengthSkipsFaceMaskEvaluationForAuthoredFallback() {
        val effect = faceMeshEffect(strength = 0.8)
        val state = faceState()
        val evaluator = SceneEvaluator()
        evaluator.evaluate(effect, state, effect.propertySlots)
        val graph = RenderGraph()

        graph.render(
            effect = effect, faceState = state, evaluator = evaluator,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78
        )
        assertTrue(
            "authored transfer evaluates the per-face transfer mask",
            graph.regionMask.lastEvaluatedMaskIds.any { it.contains("transfer_left_eye") }
        )

        // Authored strength 0 disables transfer, skipping mask work entirely (authored fallback).
        val zeroEffect = faceMeshEffect(strength = 0.0)
        val zeroEvaluator = SceneEvaluator()
        zeroEvaluator.evaluate(zeroEffect, state, zeroEffect.propertySlots)
        graph.render(
            effect = zeroEffect, faceState = state, evaluator = zeroEvaluator,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78
        )
        assertFalse(
            "authored strength 0 must skip transfer mask work entirely",
            graph.regionMask.lastEvaluatedMaskIds.any { it.contains("transfer_left_eye") }
        )
    }
}
