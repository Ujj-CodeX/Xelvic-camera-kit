package com.example

import com.example.engine.render.GlbLoader
import com.example.engine.render.GlbPoseEvaluator
import com.example.engine.render.GlbPoseState
import com.example.engine.render.GlbSkinning
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.CompiledNode
import com.example.engine.scene.JointBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Category 10 W2 (P-W2.5) — per-face/per-node animation pose isolation.
 *
 * The GL renderer evaluates pose into a per-face [GlbPoseState] instead of the shared cached
 * [GlbLoader.GlbNode], so two faces (or two nodes sharing one GLB asset) never overwrite each
 * other's clip time/pose, and the TAA velocity pass reads the same per-face state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W2PoseIsolationUnitTest {

    private fun node(
        id: String = "character",
        jointBindings: List<JointBinding> = emptyList()
    ): CompiledNode = CompiledNode(
        index = 0, id = id, parentIndex = -1, tags = emptyList(), type = "model",
        anchor = "head_center", basePosition = floatArrayOf(0f, 0f, 0f),
        baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
        rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f,
        renderOrder = 0, jointBindings = jointBindings
    )

    private fun glbNode(name: String): GlbLoader.GlbNode = GlbLoader.GlbNode(
        name = name, meshIndex = -1, parentIndex = -1,
        baseTranslation = floatArrayOf(0f, 0f, 0f),
        baseRotation = floatArrayOf(0f, 0f, 0f, 1f),
        baseScale = floatArrayOf(1f, 1f, 1f),
        currentTranslation = floatArrayOf(0f, 0f, 0f),
        currentRotation = floatArrayOf(0f, 0f, 0f, 1f),
        currentScale = floatArrayOf(1f, 1f, 1f)
    )

    private fun identity(): FloatArray = FloatArray(16).also {
        it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f
    }

    private fun animatedModel(): GlbLoader.GlbModel {
        val anim = GlbLoader.GlbAnimation(
            name = "wave",
            durationSec = 1f,
            channels = listOf(
                GlbLoader.AnimationChannel(
                    targetNodeIndex = 0,
                    targetPath = "translation",
                    timestamps = floatArrayOf(0f, 1f),
                    keyframeValues = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f)
                )
            )
        )
        return GlbLoader.GlbModel(emptyList(), listOf(glbNode("ear")), listOf(anim), emptyList())
    }

    private fun clip(id: String, time: Float): BehaviorRunner.CompiledClip =
        BehaviorRunner.CompiledClip(
            id = id, targetNodeIndex = 0, animationName = "wave", loop = false,
            startOn = null, speed = 1f, holdLast = true
        ).also { it.isPlaying = true; it.currentTimeSec = time }

    @Test
    fun twoFacesWithDifferentClipTimesKeepIndependentPoses() {
        val model = animatedModel()
        val face0 = GlbPoseState(model.nodes.size)
        val face1 = GlbPoseState(model.nodes.size)

        // Face 0 at t=0.25 → x = 0.25; face 1 at t=0.75 → x = 0.75.
        GlbPoseEvaluator.evaluatePose(model, node(), identity(), listOf(clip("wave", 0.25f)), floatArrayOf(0f), face0)
        GlbPoseEvaluator.evaluatePose(model, node(), identity(), listOf(clip("wave", 0.75f)), floatArrayOf(0f), face1)

        assertEquals(0.25f, face0.localMatrix[12], 1e-5f)
        assertEquals(0.75f, face1.localMatrix[12], 1e-5f)
        assertEquals(0.25f, face0.worldMatrix[12], 1e-5f)
        assertEquals(0.75f, face1.worldMatrix[12], 1e-5f)
        assertNotEquals(face0.localMatrix[12], face1.localMatrix[12], 1e-5f)

        // Re-evaluating face 0 at t=0.5 does not disturb face 1.
        GlbPoseEvaluator.evaluatePose(model, node(), identity(), listOf(clip("wave", 0.5f)), floatArrayOf(0f), face0)
        assertEquals(0.5f, face0.localMatrix[12], 1e-5f)
        assertEquals(0.75f, face1.localMatrix[12], 1e-5f)
        // The shared GlbNode was never mutated by the state-based path.
        assertEquals(0f, model.nodes[0].currentTranslation[0], 1e-6f)
        assertEquals(0f, model.nodes[0].localMatrix[12], 1e-6f)
    }

    @Test
    fun jointBindingsAndSkinPaletteUsePerFaceState() {
        val model = animatedModel()
        val binding = JointBinding(
            jointName = "ear", jointIndex = -1, property = "translation", signalSlot = 0,
            axis = floatArrayOf(1f, 0f, 0f), angleDeg = 0f, scale = 1f, offset = 0f
        )
        val face0 = GlbPoseState(model.nodes.size)
        val face1 = GlbPoseState(model.nodes.size)
        GlbPoseEvaluator.evaluatePose(model, node(jointBindings = listOf(binding)), identity(),
            listOf(clip("wave", 0.5f)), floatArrayOf(1f), face0)
        GlbPoseEvaluator.evaluatePose(model, node(jointBindings = listOf(binding)), identity(),
            listOf(clip("wave", 0.5f)), floatArrayOf(2f), face1)
        // clip 0.5 + binding 1.0 = 1.5 vs clip 0.5 + binding 2.0 = 2.5.
        assertEquals(1.5f, face0.localMatrix[12], 1e-5f)
        assertEquals(2.5f, face1.localMatrix[12], 1e-5f)

        // Skin palette from the per-face state uses the face's own root-relative joint matrix.
        val skin = GlbLoader.GlbSkin(intArrayOf(0), identity())
        val palette0 = FloatArray(GlbLoader.MAX_JOINTS * 16)
        val palette1 = FloatArray(GlbLoader.MAX_JOINTS * 16)
        assertEquals(1, GlbSkinning.computePalette(skin, face0, palette0))
        assertEquals(1, GlbSkinning.computePalette(skin, face1, palette1))
        assertEquals(1.5f, palette0[12], 1e-5f)
        assertEquals(2.5f, palette1[12], 1e-5f)
    }

    @Test
    fun twoNodesSharingOneModelKeepIndependentStates() {
        val model = animatedModel()
        val nodeA = GlbPoseState(model.nodes.size)
        val nodeB = GlbPoseState(model.nodes.size)
        val rootA = identity().also { it[12] = 10f }
        val rootB = identity().also { it[12] = 20f }
        GlbPoseEvaluator.evaluatePose(model, node("a"), rootA, listOf(clip("wave", 0.25f)), floatArrayOf(0f), nodeA)
        GlbPoseEvaluator.evaluatePose(model, node("b"), rootB, listOf(clip("wave", 0.75f)), floatArrayOf(0f), nodeB)
        assertEquals(10.25f, nodeA.worldMatrix[12], 1e-5f)
        assertEquals(20.75f, nodeB.worldMatrix[12], 1e-5f)
        // State-based evaluation leaves the shared node at base.
        assertEquals(0f, model.nodes[0].worldMatrix[12], 1e-6f)
    }

    @Test
    fun singleFaceOutputMatchesLegacyGlbNodeEvaluation() {
        // The state-based path must produce the same matrices as the legacy GlbNode path.
        val model = animatedModel()
        val state = GlbPoseState(model.nodes.size)
        val root = identity().also { it[12] = 3f }
        GlbPoseEvaluator.evaluatePose(model, node(), root, listOf(clip("wave", 0.4f)), floatArrayOf(0f), state)
        val stateLocal = state.localMatrix.copyOf()
        val stateWorld = state.worldMatrix.copyOf()

        GlbPoseEvaluator.evaluatePose(model, node(), root, listOf(clip("wave", 0.4f)), floatArrayOf(0f))
        assertTrue(stateLocal.contentEquals(model.nodes[0].localMatrix))
        assertTrue(stateWorld.contentEquals(model.nodes[0].worldMatrix))
    }
}
