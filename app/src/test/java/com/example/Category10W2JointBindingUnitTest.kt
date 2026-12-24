package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.GlbLoader
import com.example.engine.render.JointBindingApplier
import com.example.engine.scene.JointBinding
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs

/**
 * Category 10 W2 (P-W2.2) — expression-driven joint bindings: manifest validation/compilation,
 * rotation/translation/scale application after clips, fail-closed unknown signal/joint, and
 * per-render isolation (bindings read per-face signal slots; no state stored on GlbNode).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W2JointBindingUnitTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun manifest(jointBindings: String?): JSONObject {
        val node = JSONObject(
            """
            {
              "id": "character",
              "type": "model",
              "asset": "mesh",
              "transform": { "rotationFollow": "full" }
            }
            """.trimIndent()
        )
        if (jointBindings != null) node.put("jointBindings", JSONArray(jointBindings))
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "w2_joint_binding",
              "name": "W2 joint binding",
              "assets": [ { "id": "mesh", "type": "model", "path": "mesh.glb" } ],
              "nodes": [ $node ]
            }
            """.trimIndent()
        )
    }

    private fun model(vararg nodeNames: String): GlbLoader.GlbModel {
        val nodes = nodeNames.mapIndexed { i, name ->
            GlbLoader.GlbNode(
                name = name,
                meshIndex = -1,
                parentIndex = -1,
                baseTranslation = floatArrayOf(0f, 0f, 0f),
                baseRotation = floatArrayOf(0f, 0f, 0f, 1f),
                baseScale = floatArrayOf(1f, 1f, 1f),
                currentTranslation = floatArrayOf(0f, 0f, 0f),
                currentRotation = floatArrayOf(0f, 0f, 0f, 1f),
                currentScale = floatArrayOf(1f, 1f, 1f)
            )
        }
        return GlbLoader.GlbModel(emptyList(), nodes, emptyList(), emptyList())
    }

    @Test
    fun validatorAndCompilerAcceptJointBindingsAndRejectUnknownSignal() {
        val valid = manifest(
            """[ { "joint": "ear_left", "property": "rotation", "signal": "face.blend.browInnerUp", "axis": [0,0,1], "angleDeg": 25, "scale": 1, "offset": 0 } ]"""
        )
        val valResult = PackageValidator.validateManifest(valid)
        assertTrue("valid jointBindings must validate: ${valResult.errorReason}", valResult.isValid)
        val effect = Compiler.compile(valid, tempDir("w2_jb_valid"))
        val node = effect.nodes.first { it.id == "character" }
        assertEquals(1, node.jointBindings.size)
        val binding = node.jointBindings[0]
        assertEquals("ear_left", binding.jointName)
        assertEquals("rotation", binding.property)
        assertTrue(binding.signalSlot >= 0)
        assertEquals(25f, binding.angleDeg, 1e-6f)
        assertEquals(1f, binding.axis[2], 1e-6f)

        // Unknown signal fails compilation (not a SignalBus slot).
        val unknownSignal = manifest(
            """[ { "joint": "ear_left", "property": "rotation", "signal": "not.a.signal" } ]"""
        )
        assertTrue(PackageValidator.validateManifest(unknownSignal).isValid)
        try {
            Compiler.compile(unknownSignal, tempDir("w2_jb_bad"))
            fail("unknown joint binding signal must fail compilation")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("jointBindings"))
        }

        // Invalid property / missing joint / non-model node fail validation.
        val badProperty = manifest(
            """[ { "joint": "ear_left", "property": "skew", "signal": "face.blend.jawOpen" } ]"""
        )
        assertFalse(PackageValidator.validateManifest(badProperty).isValid)
        val missingJoint = manifest(
            """[ { "property": "rotation", "signal": "face.blend.jawOpen" } ]"""
        )
        assertFalse(PackageValidator.validateManifest(missingJoint).isValid)
        val nonModel = manifest(
            """[ { "joint": "ear_left", "property": "rotation", "signal": "face.blend.jawOpen" } ]"""
        )
        nonModel.getJSONArray("nodes").getJSONObject(0).put("type", "sprite")
        assertFalse(PackageValidator.validateManifest(nonModel).isValid)
    }

    @Test
    fun rotationBindingAppliesToNamedJointFromSignalSlot() {
        val m = model("root", "ear_left", "ear_right")
        val slots = floatArrayOf(0.5f)
        val binding = JointBinding(
            jointName = "ear_left", jointIndex = -1, property = "rotation", signalSlot = 0,
            axis = floatArrayOf(0f, 0f, 1f), angleDeg = 60f, scale = 1f, offset = 0f
        )
        val unresolved = JointBindingApplier.applyToCurrent(m, listOf(binding), slots)
        assertEquals(0, unresolved)
        // 0.5 × 60° = 30° around Z → quaternion z = sin(15°), w = cos(15°).
        val ear = m.nodes[1]
        assertEquals(0f, ear.currentRotation[0], 1e-5f)
        assertEquals(0f, ear.currentRotation[1], 1e-5f)
        assertEquals(Math.toRadians(15.0).let { kotlin.math.sin(it).toFloat() }, ear.currentRotation[2], 1e-4f)
        assertEquals(Math.toRadians(15.0).let { kotlin.math.cos(it).toFloat() }, ear.currentRotation[3], 1e-4f)
        // Other joints untouched.
        assertEquals(0f, m.nodes[2].currentRotation[2], 1e-6f)
        assertEquals(1f, m.nodes[2].currentRotation[3], 1e-6f)

        // Zero signal leaves the joint at rest after the per-render base reset (ModelRenderer).
        System.arraycopy(m.nodes[1].baseRotation, 0, m.nodes[1].currentRotation, 0, 4)
        JointBindingApplier.applyToCurrent(m, listOf(binding), floatArrayOf(0f))
        assertEquals(0f, m.nodes[1].currentRotation[2], 1e-6f)
        assertEquals(1f, m.nodes[1].currentRotation[3], 1e-6f)
    }

    @Test
    fun translationAndScaleBindingsApplyAndUnknownJointIsReported() {
        val m = model("whisker")
        val slots = floatArrayOf(2f)
        val bindings = listOf(
            JointBinding(
                jointName = "whisker", jointIndex = -1, property = "translation", signalSlot = 0,
                axis = floatArrayOf(1f, 0f, 0f), angleDeg = 0f, scale = 1f, offset = 0f
            ),
            JointBinding(
                jointName = "whisker", jointIndex = -1, property = "scale", signalSlot = 0,
                axis = floatArrayOf(0f, 0f, 1f), angleDeg = 0f, scale = 0.5f, offset = 0f
            ),
            JointBinding(
                jointName = "missing", jointIndex = -1, property = "rotation", signalSlot = 0,
                axis = floatArrayOf(0f, 0f, 1f), angleDeg = 10f, scale = 1f, offset = 0f
            )
        )
        val unresolved = JointBindingApplier.applyToCurrent(m, bindings, slots)
        assertEquals("unknown joint must be reported, not guessed", 1, unresolved)
        val whisker = m.nodes[0]
        assertEquals(2f, whisker.currentTranslation[0], 1e-5f)
        // value = 2 * 0.5 = 1 → scale × (1 + 1) = 2.
        assertEquals(2f, whisker.currentScale[0], 1e-5f)
        assertEquals(2f, whisker.currentScale[1], 1e-5f)
        assertEquals(2f, whisker.currentScale[2], 1e-5f)
    }

    @Test
    fun cpuBoundLocalMatrixMatchesGlCurrentStateWithoutMutatingSharedNode() {
        val m = model("ear_left")
        val slots = floatArrayOf(0.5f)
        val binding = JointBinding(
            jointName = "ear_left", jointIndex = -1, property = "rotation", signalSlot = 0,
            axis = floatArrayOf(0f, 0f, 1f), angleDeg = 90f, scale = 1f, offset = 0f
        )
        // GL path: apply to current TRS (base already reset by ModelRenderer).
        JointBindingApplier.applyToCurrent(m, listOf(binding), slots)
        val glRotation = m.nodes[0].currentRotation.copyOf()

        // CPU path: build local matrix from base TRS + binding without touching current TRS.
        val out = FloatArray(16)
        val unresolved = JointBindingApplier.computeBoundLocalMatrix(m, 0, listOf(binding), slots, out)
        assertEquals(0, unresolved)
        // currentRotation on the shared node was not mutated by computeBoundLocalMatrix.
        assertTrue(m.nodes[0].currentRotation.contentEquals(glRotation))
        // The matrix equals the rotation quaternion's matrix (45° around Z).
        val c = kotlin.math.cos(Math.toRadians(22.5)).toFloat()
        val s = kotlin.math.sin(Math.toRadians(22.5)).toFloat()
        val c2 = c * c - s * s
        val s2 = 2f * s * c
        assertEquals(c2, out[0], 1e-4f)
        assertEquals(-s2, out[4], 1e-4f)
        assertEquals(s2, out[1], 1e-4f)
        assertEquals(c2, out5(out), 1e-4f)
    }

    private fun out5(out: FloatArray): Float = out[5]

    @Test
    fun packageWithoutJointBindingsIsUnchanged() {
        val plain = manifest(null)
        val effect = Compiler.compile(plain, tempDir("w2_jb_plain"))
        assertTrue(effect.nodes.first { it.id == "character" }.jointBindings.isEmpty())
        // applyToCurrent with an empty binding list is a no-op.
        val m = model("ear_left")
        assertEquals(0, JointBindingApplier.applyToCurrent(m, emptyList(), floatArrayOf(1f)))
        assertEquals(1f, m.nodes[0].currentRotation[3], 1e-6f)
        assertTrue(abs(m.nodes[0].currentRotation[2]) < 1e-6f)
    }

    private fun tempDir(name: String): File =
        File(context.cacheDir, "${name}_${System.nanoTime()}").apply { mkdirs() }
}
