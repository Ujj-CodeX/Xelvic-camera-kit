package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.render.GlbLoader
import com.example.engine.render.GlbMorph
import com.example.engine.render.GlbPoseEvaluator
import com.example.engine.render.GlbSkinning
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.CompiledNode
import com.example.engine.scene.JointBinding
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
 * Category 10 W2 (P-W2.3) — CPU fallback parity for morphed/skinned/joint-bound GLB models.
 *
 * Verifies the shared math the CPU photo fallback now calls (GlbMorph, GlbSkinning,
 * GlbPoseEvaluator/JointBindingApplier) produces the same vertex results as the GL path, that
 * animation evaluation order is base -> clips -> bindings -> matrices, and that static models
 * keep the historical path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W2CpuParityUnitTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun node(
        morphBindings: List<com.example.engine.scene.MorphBinding> = emptyList(),
        jointBindings: List<JointBinding> = emptyList()
    ): CompiledNode = CompiledNode(
        index = 0, id = "character", parentIndex = -1, tags = emptyList(), type = "model",
        anchor = "head_center", basePosition = floatArrayOf(0f, 0f, 0f),
        baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
        rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f,
        renderOrder = 0,
        morphBindings = morphBindings,
        jointBindings = jointBindings
    )

    private fun identity(): FloatArray = FloatArray(16).also {
        it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f
    }

    @Test
    fun morphPositionAndNormalParityBetweenCpuAndGpuInputs() {
        // A 2-vertex mesh with one position-only target and one normal-delta target.
        val mesh = GlbLoader.GlbMesh(
            vao = 0, vbo = 0, ibo = 0, indexCount = 0, materialIndex = 0,
            hasNormals = true, hasTexCoords = false,
            cpuPositions = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f),
            cpuNormals = floatArrayOf(0f, 1f, 0f, 0f, 1f, 0f),
            morphTargets = listOf(
                GlbLoader.MorphTarget(floatArrayOf(0f, 1f, 0f, 0f, 0f, 0f)),
                GlbLoader.MorphTarget(FloatArray(6), floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f))
            ),
            defaultMorphWeights = floatArrayOf(0.5f, 0.25f),
            morphPositionVbo = 1
        )
        val weights = FloatArray(2)
        GlbMorph.computeWeights(mesh, emptyList(), FloatArray(0), weights)
        val cpuPos = FloatArray(6)
        val cpuNorm = FloatArray(6)
        GlbMorph.computePositions(mesh, weights, cpuPos)
        GlbMorph.computeNormals(mesh, weights, cpuNorm)

        // Vertex 0: base (0,0,0) + 0.5 * (0,1,0) = (0,0.5,0)
        assertEquals(0f, cpuPos[0], 1e-6f)
        assertEquals(0.5f, cpuPos[1], 1e-6f)
        assertEquals(0f, cpuPos[2], 1e-6f)
        // Vertex 1: base (1,0,0) + 0.5 * (0,0,0) = (1,0,0)
        assertEquals(1f, cpuPos[3], 1e-6f)
        // Vertex 0 normal: (0,1,0) + 0.25*(1,0,0) = (0.25,1,0) normalized.
        val inv = 1f / kotlin.math.sqrt(0.25f * 0.25f + 1f)
        assertEquals(0.25f * inv, cpuNorm[0], 1e-4f)
        assertEquals(1f * inv, cpuNorm[1], 1e-4f)
        // Vertex 1 normal unchanged.
        assertEquals(0f, cpuNorm[3], 1e-6f)
        assertEquals(1f, cpuNorm[4], 1e-6f)
    }

    @Test
    fun skinningParityUsesSamePaletteMathAsGl() {
        val skin = GlbLoader.GlbSkin(intArrayOf(0, 1), identity() + identity())
        val nodes = listOf(
            glbNode("j0"),
            glbNode("j1")
        )
        // j1 translated +1 on X relative to root.
        nodes[1].rootRelativeMatrix[12] = 1f
        val palette = FloatArray(GlbLoader.MAX_JOINTS * 16)
        val count = GlbSkinning.computePalette(skin, nodes, palette)
        assertEquals(2, count)
        val joints = intArrayOf(0, 1, 0, 0)
        val weights = floatArrayOf(0.5f, 0.5f, 0f, 0f)
        val out = FloatArray(3)
        GlbSkinning.skinPosition(
            floatArrayOf(0f, 0f, 0f), 0, joints, 0, weights, 0, palette, count, out, 0
        )
        assertEquals(0.5f, out[0], 1e-5f)
        val nOut = FloatArray(3)
        GlbSkinning.skinNormal(
            floatArrayOf(0f, 1f, 0f), 0, joints, 0, weights, 0, palette, count, nOut, 0
        )
        assertEquals(1f, nOut[1], 1e-5f)
    }

    @Test
    fun poseEvaluatorOrderIsBaseThenClipsThenJointBindingsThenMatrices() {
        // Animation translates the joint +0.5 X; binding adds +1 X from signal 1.0; base is 0.
        val anim = GlbLoader.GlbAnimation(
            name = "move",
            durationSec = 1f,
            channels = listOf(
                GlbLoader.AnimationChannel(
                    targetNodeIndex = 0,
                    targetPath = "translation",
                    timestamps = floatArrayOf(0f, 1f),
                    keyframeValues = floatArrayOf(0f, 0f, 0f, 0.5f, 0f, 0f)
                )
            )
        )
        val model = GlbLoader.GlbModel(
            emptyList(),
            listOf(glbNode("ear")),
            listOf(anim),
            emptyList()
        )
        val clip = BehaviorRunner.CompiledClip(
            id = "c", targetNodeIndex = 0, animationName = "move", loop = false,
            startOn = null, speed = 1f, holdLast = true
        ).also { it.isPlaying = true; it.currentTimeSec = 1f }
        val binding = JointBinding(
            jointName = "ear", jointIndex = -1, property = "translation", signalSlot = 0,
            axis = floatArrayOf(1f, 0f, 0f), angleDeg = 0f, scale = 1f, offset = 0f
        )
        val unresolved = GlbPoseEvaluator.evaluatePose(
            model = model,
            node = node(jointBindings = listOf(binding)),
            rootWorldMatrix = identity(),
            clips = listOf(clip),
            signalSlots = floatArrayOf(1f)
        )
        assertEquals(0, unresolved)
        // clip (0.5) + binding (1.0) = 1.5 on X in the joint's local matrix.
        assertEquals(1.5f, model.nodes[0].localMatrix[12], 1e-5f)
        // world matrix == root * local (root identity) → translation 1.5.
        assertEquals(1.5f, model.nodes[0].worldMatrix[12], 1e-5f)
        // root-relative matrix carries the same local translation for the skin palette.
        assertEquals(1.5f, model.nodes[0].rootRelativeMatrix[12], 1e-5f)
    }

    @Test
    fun staticModelWithoutClipsOrBindingsIsUnchanged() {
        val model = GlbLoader.GlbModel(
            emptyList(),
            listOf(glbNode("static")),
            emptyList(),
            emptyList()
        )
        val unresolved = GlbPoseEvaluator.evaluatePose(
            model = model,
            node = node(),
            rootWorldMatrix = identity(),
            clips = emptyList(),
            signalSlots = floatArrayOf(0.7f)
        )
        assertEquals(0, unresolved)
        assertEquals(0f, model.nodes[0].currentTranslation[0], 1e-6f)
        assertEquals(1f, model.nodes[0].currentScale[0], 1e-6f)
        // Base TRS is identity, so the evaluated local matrix is the identity matrix.
        assertTrue(model.nodes[0].localMatrix.contentEquals(identity()))
    }

    @Test
    fun cpuFallbackLoadsIndependentModelPerDraw() {
        // Loading the same GLB twice yields independent GlbNode state, so a CPU draw cannot
        // disturb another face's pose (per-face isolation on the CPU fallback path).
        val dir = File(context.cacheDir, "w2_cpu_parity_${System.nanoTime()}").apply { mkdirs() }
        val file = writeMinimalGlb(dir, "model.glb")
        val a = GlbLoader().load(file)
        val b = GlbLoader().load(file)
        assertNotNull(a)
        assertNotNull(b)
        a!!.nodes[0].currentTranslation[0] = 5f
        assertEquals(0f, b!!.nodes[0].currentTranslation[0], 1e-6f)
    }

    // ---------------------------------------------------------------------------------------------

    private fun glbNode(name: String): GlbLoader.GlbNode = GlbLoader.GlbNode(
        name = name, meshIndex = -1, parentIndex = -1,
        baseTranslation = floatArrayOf(0f, 0f, 0f),
        baseRotation = floatArrayOf(0f, 0f, 0f, 1f),
        baseScale = floatArrayOf(1f, 1f, 1f),
        currentTranslation = floatArrayOf(0f, 0f, 0f),
        currentRotation = floatArrayOf(0f, 0f, 0f, 1f),
        currentScale = floatArrayOf(1f, 1f, 1f)
    )

    private fun writeMinimalGlb(dir: File, name: String): File {
        val bin = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
        repeat(9) { bin.putFloat(0f) }
        val json = JSONObject()
            .put("asset", JSONObject().put("version", "2.0"))
            .put("buffers", JSONArray().put(JSONObject().put("byteLength", 36)))
            .put("bufferViews", JSONArray().put(
                JSONObject().put("buffer", 0).put("byteOffset", 0).put("byteLength", 36)
            ))
            .put("accessors", JSONArray().put(
                JSONObject().put("bufferView", 0).put("componentType", 5126).put("count", 3)
                    .put("type", "VEC3").put("min", JSONArray(listOf(0f, 0f, 0f)))
                    .put("max", JSONArray(listOf(0f, 0f, 0f)))
            ))
            .put("meshes", JSONArray().put(JSONObject().put("primitives", JSONArray().put(
                JSONObject().put("attributes", JSONObject().put("POSITION", 0))
            ))))
            .put("nodes", JSONArray().put(JSONObject().put("name", "static").put("mesh", 0)))
        val raw = json.toString().toByteArray(Charsets.UTF_8)
        val jsonPad = (4 - raw.size % 4) % 4
        val jsonLen = raw.size + jsonPad
        val total = 12 + 8 + jsonLen + 8 + 36
        val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(0x46546C67).putInt(2).putInt(total)
        out.putInt(jsonLen).putInt(0x4E4F534A)
        out.put(raw); repeat(jsonPad) { out.put(' '.code.toByte()) }
        out.putInt(36).putInt(0x004E4942)
        out.put(bin.array())
        val f = File(dir, name)
        f.writeBytes(out.array())
        return f
    }
}
