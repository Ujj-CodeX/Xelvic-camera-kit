package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.GlbCensus
import com.example.engine.pkg.PackageBudgets
import com.example.engine.render.AnimationCapacity
import com.example.engine.render.GlbLoader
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
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Category 10 W2 (P-W2.0) — conservative animation capacity negotiation, workload guards and
 * telemetry. Existing 8-target / 32-joint package behaviour is preserved; expanded capacity stays
 * gated until hardware verification.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W2AnimationCapacityUnitTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    // ---------------------------------------------------------------------------------------------
    // Negotiation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun defaultNegotiationIsConservativeAndGateStaysClosed() {
        val c = AnimationCapacity.negotiate(faceInstances = 1, uniformVectorProbe = { 1024 })
        assertEquals(8, c.maxMorphTargets)
        assertEquals(32, c.maxJoints)
        assertEquals(32_000, c.maxMorphVertexTargets)
        assertEquals(1, c.maxFaceInstances)
        assertFalse("expanded capacity must stay gated until hardware verification",
            AnimationCapacity.HIGH_CAPACITY_VERIFIED)
        assertFalse(AnimationCapacity.isHighCapacityAvailable())
        assertFalse(CapabilityRegistry.isFeatureSupported("model.morphTargets.high@1"))
        assertFalse(CapabilityRegistry.isFeatureSupported("model.skinning.high@1"))
    }

    @Test
    fun expandedCapacityRequiresBothVerificationGateAndUniformProbe() {
        val expanded = AnimationCapacity.negotiate(
            faceInstances = 1,
            uniformVectorProbe = { AnimationCapacity.REQUIRED_VERTEX_UNIFORM_VECTORS_AT_48 },
            highCapacityVerified = true
        )
        assertEquals(16, expanded.maxMorphTargets)
        assertEquals(48, expanded.maxJoints)

        val lowProbe = AnimationCapacity.negotiate(
            faceInstances = 1,
            uniformVectorProbe = { AnimationCapacity.REQUIRED_VERTEX_UNIFORM_VECTORS_AT_48 - 1 },
            highCapacityVerified = true
        )
        assertEquals(8, lowProbe.maxMorphTargets)
        assertEquals(32, lowProbe.maxJoints)
    }

    @Test
    fun workloadBudgetIsDividedByFaceCountAndCappedAtTwoFaces() {
        val one = AnimationCapacity.negotiate(faceInstances = 1, uniformVectorProbe = { 0 })
        val two = AnimationCapacity.negotiate(faceInstances = 2, uniformVectorProbe = { 0 })
        val many = AnimationCapacity.negotiate(faceInstances = 5, uniformVectorProbe = { 0 })
        assertEquals(32_000, one.maxMorphVertexTargets)
        assertEquals(16_000, two.maxMorphVertexTargets)
        assertEquals(2, two.maxFaceInstances)
        assertEquals(16_000, many.maxMorphVertexTargets)
        assertEquals(2, many.maxFaceInstances)
    }

    // ---------------------------------------------------------------------------------------------
    // Loader guards and telemetry
    // ---------------------------------------------------------------------------------------------

    @Test
    fun defaultLoaderPreservesEightTargetThirtyTwoJointCompatibility() {
        val loader = GlbLoader()
        val exact = load(loader, "exact.glb", morphTargets = 8, vertices = 10, joints = 32)
        assertNotNull(exact)
        assertFalse(exact!!.jointBudgetExceeded)
        assertFalse(exact.morphBudgetExceeded)
        assertFalse(exact.morphWorkloadClipped)
        assertFalse(exact.morphTargetsClipped)
        assertEquals(32, exact.skins.first().jointNodeIndices.size)
        assertEquals(8, exact.meshes.first().morphTargets.size)
        assertEquals(32, exact.appliedJointCap)
        assertEquals(8, exact.appliedMorphTargetCap)
        assertEquals(80L, exact.morphVertexTargets)

        val over = load(loader, "over.glb", morphTargets = 9, vertices = 10, joints = 40)
        assertTrue(over!!.jointBudgetExceeded)
        assertEquals(32, over.skins.first().jointNodeIndices.size)
        assertTrue(over.morphBudgetExceeded)
        assertTrue(over.morphTargetsClipped)
        assertFalse(over.morphWorkloadClipped)
        assertEquals(8, over.meshes.first().morphTargets.size)
    }

    @Test
    fun workloadGuardClipsWideMeshesEvenBelowTheTargetCap() {
        val loader = GlbLoader()
        // 3000 vertices × 16 targets = 48k > 32k; 32000 / 3000 = 10 targets allowed.
        val model = load(
            loader, "wide.glb", morphTargets = 16, vertices = 3000, joints = 0,
            capacity = AnimationCapacity.negotiate(1, { 256 }, highCapacityVerified = true)
        )
        assertNotNull(model)
        assertTrue(model!!.morphWorkloadClipped)
        assertFalse("16 is within the expanded target cap", model.morphTargetsClipped)
        assertTrue(model.morphBudgetExceeded)
        assertEquals(10, model.meshes.first().morphTargets.size)
        assertEquals(30_000L, model.morphVertexTargets)
        assertEquals(32_000, model.maxMorphVertexTargets)
    }

    @Test
    fun multiFaceWorkloadGuardDividesTheBudgetByFaceCount() {
        val loader = GlbLoader()
        // Two faces: per-face allowance 16000; 1500 vertices × 16 = 24000 → 16000/1500 = 10 targets.
        val model = load(
            loader, "multiface.glb", morphTargets = 16, vertices = 1500, joints = 0,
            capacity = AnimationCapacity.negotiate(2, { 256 }, highCapacityVerified = true)
        )
        assertNotNull(model)
        assertTrue(model!!.morphWorkloadClipped)
        assertEquals(10, model.meshes.first().morphTargets.size)
        assertEquals(15_000L, model.morphVertexTargets)
        assertEquals(16_000, model.maxMorphVertexTargets)
        assertEquals(2, model.maxFaceInstances)
    }

    @Test
    fun expandedCapacityLoadsWhenVerifiedAndProbePasses() {
        val loader = GlbLoader()
        val model = load(
            loader, "expanded.glb", morphTargets = 16, vertices = 100, joints = 48,
            capacity = AnimationCapacity.negotiate(1, { 256 }, highCapacityVerified = true)
        )
        assertNotNull(model)
        assertFalse(model!!.jointBudgetExceeded)
        assertFalse(model.morphBudgetExceeded)
        assertFalse(model.morphWorkloadClipped)
        assertEquals(48, model.skins.first().jointNodeIndices.size)
        assertEquals(16, model.meshes.first().morphTargets.size)
        assertEquals(48, model.appliedJointCap)
        assertEquals(16, model.appliedMorphTargetCap)
        assertEquals(1_600L, model.morphVertexTargets)
    }

    // ---------------------------------------------------------------------------------------------
    // Census + WARN-first package telemetry
    // ---------------------------------------------------------------------------------------------

    @Test
    fun censusReportsMorphAndSkinCounts() {
        val dir = tempDir("w2_census")
        val file = writeGlb(dir, "census.glb", morphTargets = 10, vertices = 50, joints = 40)
        val census = GlbCensus.read(file)
        assertTrue(census.readable)
        assertEquals(10, census.maxMorphTargetsPerPrimitive)
        assertEquals(40, census.maxSkinJoints)
        assertEquals(500L, census.morphVertexTargets)
    }

    @Test
    fun packageBudgetWarnsFirstOnOverDefaultCapacityAndMultiFaceWorkload() {
        val dir = tempDir("w2_budget")
        writeGlb(dir, "morph.glb", morphTargets = 10, vertices = 200, joints = 40)
        val manifest = JSONObject().apply {
            put("schema", "xfilter/3")
            put("id", "w2_budget")
            put("name", "W2 budget")
            put("compatibility", JSONObject().put("maxFaces", 2))
            put("assets", JSONArray().put(
                JSONObject().put("id", "m").put("type", "model").put("path", "morph.glb")
            ))
        }
        val result = PackageBudgets.validateContent(manifest, dir)
        assertTrue("WARN-first must not reject: ${result.errorReason}", result.isValid)
        assertTrue(result.warnings.any { it.startsWith("budget.morphTargets:") })
        assertTrue(result.warnings.any { it.startsWith("budget.skinJoints:") })
        // 200 vertices × 10 targets × 2 faces = 4000, below 32000 → no workload warning.
        assertFalse(result.warnings.any { it.startsWith("budget.morphWorkload:") })

        val heavyDir = tempDir("w2_budget_heavy")
        writeGlb(heavyDir, "morph.glb", morphTargets = 8, vertices = 3000, joints = 0)
        val heavy = PackageBudgets.validateContent(manifest, heavyDir)
        assertTrue(heavy.isValid)
        // 3000 × 8 × 2 faces = 48000 > 32000.
        assertTrue(heavy.warnings.any { it.startsWith("budget.morphWorkload:") })
        assertFalse(heavy.warnings.any { it.startsWith("budget.morphTargets:") })
    }

    @Test
    fun packageBudgetStaysSilentForEightTargetThirtyTwoJointAssets() {
        val dir = tempDir("w2_silent")
        writeGlb(dir, "ok.glb", morphTargets = 8, vertices = 100, joints = 32)
        val manifest = JSONObject().apply {
            put("schema", "xfilter/3")
            put("id", "w2_ok")
            put("name", "W2 ok")
            put("assets", JSONArray().put(
                JSONObject().put("id", "m").put("type", "model").put("path", "ok.glb")
            ))
        }
        val result = PackageBudgets.validateContent(manifest, dir)
        assertTrue(result.isValid)
        assertFalse(result.warnings.any {
            it.startsWith("budget.morphTargets:") || it.startsWith("budget.skinJoints:") ||
                it.startsWith("budget.morphWorkload:")
        })
    }

    // ---------------------------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------------------------

    private fun tempDir(name: String): File =
        File(context.cacheDir, "${name}_${System.nanoTime()}").apply { mkdirs() }

    private fun load(
        loader: GlbLoader,
        name: String,
        morphTargets: Int,
        vertices: Int,
        joints: Int,
        capacity: AnimationCapacity? = null
    ): GlbLoader.GlbModel? {
        if (capacity != null) loader.capacity = capacity
        val dir = tempDir("w2_load")
        val file = writeGlb(dir, name, morphTargets, vertices, joints)
        return loader.load(file)
    }

    private fun writeGlb(
        dir: File,
        name: String,
        morphTargets: Int,
        vertices: Int,
        joints: Int
    ): File {
        val vertexBytes = vertices * 12
        val buffer = ByteBuffer.allocate(vertexBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until vertices) {
            buffer.putFloat(0f).putFloat(0f).putFloat(0f)
        }
        val json = JSONObject()
            .put("asset", JSONObject().put("version", "2.0"))
            .put("buffers", JSONArray().put(JSONObject().put("byteLength", vertexBytes)))
            .put("bufferViews", JSONArray().put(
                JSONObject().put("buffer", 0).put("byteOffset", 0).put("byteLength", vertexBytes)
            ))
            .put("accessors", JSONArray().put(
                JSONObject().put("bufferView", 0).put("componentType", 5126)
                    .put("count", vertices).put("type", "VEC3")
                    .put("min", JSONArray(listOf(0f, 0f, 0f)))
                    .put("max", JSONArray(listOf(0f, 0f, 0f)))
            ))
        val targets = JSONArray()
        for (i in 0 until morphTargets) targets.put(JSONObject().put("POSITION", 0))
        json.put("meshes", JSONArray().put(JSONObject().put("primitives", JSONArray().put(
            JSONObject().put("attributes", JSONObject().put("POSITION", 0))
                .put("targets", targets)
        ))))
        if (joints > 0) {
            val jointArr = JSONArray()
            for (i in 0 until joints) jointArr.put(0)
            json.put("skins", JSONArray().put(JSONObject().put("joints", jointArr)))
        }
        val file = File(dir, name)
        writeGlbFile(file, json, buffer.array())
        return file
    }

    private fun writeGlbFile(file: File, json: JSONObject, bin: ByteArray) {
        val raw = json.toString().toByteArray(Charsets.UTF_8)
        val jsonPad = (4 - raw.size % 4) % 4
        val binPad = (4 - bin.size % 4) % 4
        val jsonLen = raw.size + jsonPad
        val binLen = bin.size + binPad
        val total = 12 + 8 + jsonLen + 8 + binLen
        val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(0x46546C67).putInt(2).putInt(total)
        out.putInt(jsonLen).putInt(0x4E4F534A)
        out.put(raw); repeat(jsonPad) { out.put(' '.code.toByte()) }
        out.putInt(binLen).putInt(0x004E4942)
        out.put(bin); repeat(binPad) { out.put(0) }
        file.parentFile?.mkdirs()
        file.writeBytes(out.array())
    }
}
