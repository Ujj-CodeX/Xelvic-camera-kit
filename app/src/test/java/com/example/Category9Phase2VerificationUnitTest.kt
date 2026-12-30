package com.example

import android.opengl.Matrix
import com.example.engine.pkg.Compiler
import com.example.engine.render.RenderGraph
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File

/**
 * Category 9 Phase 2 (P2.5) — the verification gate.
 *
 * Most of the plan's §6.1 rows are asserted by the phase tests themselves (budget contract,
 * declaration and content enforcement, node capacity, capability/ceiling, frame bounds,
 * display-capped suppression, plan stability). This class covers the three rows those tests did
 * **not** pin:
 *
 * 1. the F2 capacity diagnostic is logged **once per package**, not once per frame;
 * 2. a package within capacity produces **no** diagnostic at all;
 * 3. removing a `budgets` block changes **nothing** in the compiled render contract of any shipped
 *    package — the "golden output unchanged for no-budget packages" condition, checked at the stage
 *    every render path consumes rather than at pixels (which need a device).
 *
 * The remaining §6.3 items are restated in `docs/category9_phase2_verification.md`; they are
 * unverifiable headless by construction and are not dressed up as tests here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase2VerificationUnitTest {

    // =============================================================================================
    // F2 diagnostic — once per package, and silent when within capacity
    // =============================================================================================

    @Test
    fun theCapacityDiagnosticIsEmittedOncePerPackage() {
        ShadowLog.clear()
        val effect = Compiler.compile(longManifest(65), File("."))
        val evaluator = SceneEvaluator()
        val state = faceState()
        effect.signalBus.evaluate(state, 0.5f)
        evaluator.evaluate(effect, state, effect.propertySlots)

        val graph = RenderGraph()
        // Two frames of the same package: the second must not repeat the diagnostic.
        graph.render(effect, state, evaluator, 1080, 1920)
        graph.render(effect, state, evaluator, 1080, 1920)

        val capacityLogs = ShadowLog.getLogs()
            .filter { it.tag == "RenderGraph" && it.msg.contains("tier node capacity exceeded") }
        assertEquals(
            "the diagnostic must be per package, not per frame: ${capacityLogs.map { it.msg }}",
            1,
            capacityLogs.size
        )
        assertTrue(
            "the line must name the count and the capacity: ${capacityLogs.first().msg}",
            capacityLogs.first().msg.contains("65") && capacityLogs.first().msg.contains("64")
        )
    }

    @Test
    fun aWithinCapacityPackageEmitsNoCapacityDiagnostic() {
        ShadowLog.clear()
        val effect = Compiler.compile(longManifest(64), File("."))
        val evaluator = SceneEvaluator()
        val state = faceState()
        effect.signalBus.evaluate(state, 0.5f)
        evaluator.evaluate(effect, state, effect.propertySlots)

        RenderGraph().render(effect, state, evaluator, 1080, 1920)

        val capacityLogs = ShadowLog.getLogs()
            .filter { it.tag == "RenderGraph" && it.msg.contains("tier node capacity exceeded") }
        assertTrue("64 nodes is exactly the capacity: ${capacityLogs.map { it.msg }}", capacityLogs.isEmpty())
    }

    // =============================================================================================
    // Zero regression: a budget declaration changes no compiled render contract
    // =============================================================================================

    @Test
    fun everyBundledPackageCompilesToTheSameRenderContractWithAndWithoutItsBudget() {
        val dirs = bundledPackageDirs()
        assertTrue("the corpus must actually be walked (found ${dirs.size})", dirs.size >= 15)

        var declaring = 0
        for (dir in dirs) {
            val manifest = JSONObject(File(dir, "manifest.json").readText())
            if (manifest.optJSONObject("budgets") != null) declaring++
            val schema = manifest.optString("schema", "")
            if (schema == "xfilter/4") {
                // xfilter/4 mandates a non-empty typed budgets block as part of its execution
                // contract (A01), so the optional-budget parity comparison does not apply.
                assertNotNull("${dir.name}: xfilter/4 must declare budgets", manifest.optJSONObject("budgets"))
                continue
            }
            val withoutBudgets = JSONObject(manifest.toString()).apply { remove("budgets") }

            val withBudget = Compiler.compile(manifest, dir)
            val without = Compiler.compile(withoutBudgets, dir)

            assertEquals(
                "${dir.name}: a budget block must not change what is compiled",
                fingerprint(without),
                fingerprint(withBudget)
            )
        }

        assertTrue(
            "The corpus is expected to contain declaring packages (§0.3 of the phase plan)",
            declaring >= 3
        )
    }

    @Test
    fun aDeclaringPackageStillCarriesItsBudgetIntoTheEffect() {
        // The other half of the parity claim: nothing changed *except* the declaration itself.
        val dir = bundledPackageDirs().first { dir ->
            JSONObject(File(dir, "manifest.json").readText()).optJSONObject("budgets") != null
        }
        val effect = Compiler.compile(JSONObject(File(dir, "manifest.json").readText()), dir)
        assertNotNull("${dir.name} declares budgets", effect.budgets.maxPackageBytes)
        assertTrue(effect.budgets.isDeclared)
    }

    // =============================================================================================
    // Helpers
    // =============================================================================================

    /**
     * A content fingerprint of everything the render path consumes from a [CompiledEffect].
     *
     * `CompiledEffect` is a data class but several of its fields are arrays whose `equals` is
     * identity, so two compiles of the same manifest are never `==`. This flattens the parts that
     * could plausibly change when a budget block is added — nodes, tiers, pass graph, requirements —
     * into a comparable string.
     */
    private fun fingerprint(effect: CompiledEffect): String = buildString(4096) {
        append("id=").append(effect.packageId).append(';')
        append("name=").append(effect.packageName).append(';')
        append("schema=").append(effect.schemaVersion).append(';')
        append("req=").append(effect.requiresPose).append('/')
            .append(effect.requiresBlendshapes).append('/')
            .append(effect.requiresIris).append('/')
            .append(effect.requiredLandmarkCount).append(';')
        append("blendshapes=").append(effect.requestedBlendshapes.sorted()).append(';')
        append("assets=").append(effect.assets.keys.sorted()).append(';')
        append("materials=").append(effect.materials.keys.sorted()).append(';')
        for (node in effect.nodes) {
            append(node.index).append(':').append(node.id).append(':').append(node.type).append(':')
            append(node.anchor).append(':').append(node.materialId).append(':')
            append(node.renderOrder).append(':').append(node.layer).append(':')
            append(node.baseVisible).append(':').append(node.baseOpacity).append(':')
            append(node.basePosition.toList()).append(':')
            append(node.baseRotation.toList()).append(':')
            append(node.baseScale.toList()).append(':')
            append(node.spriteAssetId).append(':').append(node.modelAssetId).append(';')
        }
        append("passes=").append(
            effect.passGraph.passes.joinToString(",") { "${it.id}/${it.stageKind}/${it.templateId}" }
        ).append(';')
        append("masks=").append(effect.maskDefs.keys.sorted()).append(';')
        // String templates render primitive arrays by content, which is what makes this comparable;
        // `CompiledRenderResources`' own `equals` is identity-based on its FloatArrays.
        append("renderResources=").append(effect.renderResources).append(';')
        append("passGraphCustom=").append(effect.passGraph.isCustomManifestGraph).append(';')
    }

    private fun longManifest(nodeCount: Int): JSONObject {
        val json = JSONObject()
        json.put("schema", "xfilter/3")
        json.put("id", "p25_capacity_probe")
        json.put("name", "P2.5 capacity probe")
        val nodes = JSONArray()
        for (i in 0 until nodeCount) {
            val node = JSONObject()
            node.put("id", "n$i")
            node.put("type", "group")
            nodes.put(node)
        }
        json.put("nodes", nodes)
        return json
    }

    private fun faceState(): FaceState {
        val landmarks = FloatArray(478 * 3)
        for (i in 0 until 478) {
            landmarks[i * 3] = 0.5f + (i % 11 - 5) * 0.01f
            landmarks[i * 3 + 1] = 0.5f + (i % 7 - 3) * 0.01f
            landmarks[i * 3 + 2] = -0.02f
        }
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
            imageWidth = 1080,
            imageHeight = 1920,
            isFrontCamera = true
        )
    }

    private fun bundledPackageDirs(): List<File> {
        val root = listOf(
            File("app/src/main/assets/filters"),
            File("src/main/assets/filters"),
            File("../app/src/main/assets/filters")
        ).firstOrNull { it.isDirectory }
        assertNotNull("Bundled filters directory must be locatable", root)
        return root!!.listFiles { f: File -> f.isDirectory && File(f, "manifest.json").exists() }
            ?.sortedBy { it.name }
            ?: emptyList()
    }
}