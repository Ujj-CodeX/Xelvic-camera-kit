package com.example

import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.GlbLoader
import com.example.engine.render.GlbPoseEvaluator
import com.example.engine.render.GlbPoseState
import com.example.engine.scene.BehaviorRunner
import com.example.engine.scene.CompiledNode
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
import kotlin.math.cos
import kotlin.math.sin

/**
 * Category 10 W2 (P-W2.4) — weighted clip blending: `behavior.clip.weight` (default 1.0),
 * weighted translation/scale accumulation, hemisphere-aligned normalized quaternion blending,
 * single-clip exactness, and photo `settle`/`disarmed` policy preservation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category10W2ClipBlendUnitTest {

    private fun node(): CompiledNode = CompiledNode(
        index = 0, id = "character", parentIndex = -1, tags = emptyList(), type = "model",
        anchor = "head_center", basePosition = floatArrayOf(0f, 0f, 0f),
        baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
        rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f,
        renderOrder = 0
    )

    private fun identity(): FloatArray = FloatArray(16).also {
        it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f
    }

    private fun glbNode(): GlbLoader.GlbNode = GlbLoader.GlbNode(
        name = "ear", meshIndex = -1, parentIndex = -1,
        baseTranslation = floatArrayOf(0f, 0f, 0f),
        baseRotation = floatArrayOf(0f, 0f, 0f, 1f),
        baseScale = floatArrayOf(1f, 1f, 1f),
        currentTranslation = floatArrayOf(0f, 0f, 0f),
        currentRotation = floatArrayOf(0f, 0f, 0f, 1f),
        currentScale = floatArrayOf(1f, 1f, 1f)
    )

    private fun translationAnim(name: String, x: Float) = GlbLoader.GlbAnimation(
        name = name, durationSec = 1f,
        channels = listOf(
            GlbLoader.AnimationChannel(
                targetNodeIndex = 0, targetPath = "translation",
                timestamps = floatArrayOf(0f, 1f),
                keyframeValues = floatArrayOf(x, 0f, 0f, x, 0f, 0f)
            )
        )
    )

    private fun rotationAnim(name: String, angleDeg: Float) = GlbLoader.GlbAnimation(
        name = name, durationSec = 1f,
        channels = listOf(
            GlbLoader.AnimationChannel(
                targetNodeIndex = 0, targetPath = "rotation",
                timestamps = floatArrayOf(0f, 1f),
                keyframeValues = floatArrayOf(0f, 0f, sin(Math.toRadians(angleDeg / 2.0)).toFloat(),
                    cos(Math.toRadians(angleDeg / 2.0)).toFloat()).let { q ->
                    floatArrayOf(q[0], q[1], q[2], q[3], q[0], q[1], q[2], q[3])
                }
            )
        )
    )

    private fun clip(id: String, anim: String, weight: Float, time: Float = 0f) =
        BehaviorRunner.CompiledClip(
            id = id, targetNodeIndex = 0, animationName = anim, loop = false,
            startOn = null, speed = 1f, holdLast = true, weight = weight
        ).also { it.isPlaying = true; it.currentTimeSec = time }

    @Test
    fun twoClipsBlendByWeightInsteadOfLastWriterOverwrite() {
        val model = GlbLoader.GlbModel(
            emptyList(), listOf(glbNode()),
            listOf(translationAnim("a", 1f), translationAnim("b", 3f)), emptyList()
        )
        val state = GlbPoseState(model.nodes.size)
        GlbPoseEvaluator.evaluatePose(
            model, node(), identity(),
            listOf(clip("ca", "a", 0.5f), clip("cb", "b", 0.5f)),
            floatArrayOf(0f), state
        )
        // (1×0.5 + 3×0.5) / 1.0 = 2.0, not the last clip's 3.0.
        assertEquals(2f, state.currentTranslation[0], 1e-5f)
        assertEquals(2f, state.localMatrix[12], 1e-5f)

        // Unequal weights: (1×0.25 + 3×0.75) / 1.0 = 2.5.
        GlbPoseEvaluator.evaluatePose(
            model, node(), identity(),
            listOf(clip("ca", "a", 0.25f), clip("cb", "b", 0.75f)),
            floatArrayOf(0f), state
        )
        assertEquals(2.5f, state.currentTranslation[0], 1e-5f)

        // Weight 0 clip contributes nothing.
        GlbPoseEvaluator.evaluatePose(
            model, node(), identity(),
            listOf(clip("ca", "a", 1f), clip("cb", "b", 0f)),
            floatArrayOf(0f), state
        )
        assertEquals(1f, state.currentTranslation[0], 1e-5f)
    }

    @Test
    fun rotationBlendUsesHemisphereAlignedNormalizedQuaternionSum() {
        val model = GlbLoader.GlbModel(
            emptyList(), listOf(glbNode()),
            listOf(rotationAnim("a", 0f), rotationAnim("b", 90f)), emptyList()
        )
        val state = GlbPoseState(model.nodes.size)
        GlbPoseEvaluator.evaluatePose(
            model, node(), identity(),
            listOf(clip("ca", "a", 0.5f), clip("cb", "b", 0.5f)),
            floatArrayOf(0f), state
        )
        // Identity and +90° Z at 0.5/0.5 → 45° Z: z = sin(22.5°), w = cos(22.5°).
        assertEquals(sin(Math.toRadians(22.5)).toFloat(), state.currentRotation[2], 1e-4f)
        assertEquals(cos(Math.toRadians(22.5)).toFloat(), state.currentRotation[3], 1e-4f)
        val len = kotlin.math.sqrt(
            state.currentRotation[0] * state.currentRotation[0] +
                state.currentRotation[1] * state.currentRotation[1] +
                state.currentRotation[2] * state.currentRotation[2] +
                state.currentRotation[3] * state.currentRotation[3]
        )
        assertEquals(1f, len, 1e-4f)

        // Opposite-sign quaternion pair is hemisphere-aligned, not cancelled to zero.
        val opposite = GlbLoader.GlbModel(
            emptyList(), listOf(glbNode()),
            listOf(rotationAnim("a", 90f), rotationAnim("b", 90f)), emptyList()
        )
        val negated = GlbLoader.GlbAnimation(
            name = "neg", durationSec = 1f,
            channels = listOf(
                GlbLoader.AnimationChannel(
                    targetNodeIndex = 0, targetPath = "rotation",
                    timestamps = floatArrayOf(0f, 1f),
                    keyframeValues = floatArrayOf(0f, 0f, -sin(Math.toRadians(45.0)).toFloat(),
                        -cos(Math.toRadians(45.0)).toFloat()).let { q ->
                        floatArrayOf(q[0], q[1], q[2], q[3], q[0], q[1], q[2], q[3])
                    }
                )
            )
        )
        val oppositeModel = GlbLoader.GlbModel(
            emptyList(), listOf(glbNode()),
            listOf(rotationAnim("a", 90f), negated), emptyList()
        )
        val state2 = GlbPoseState(oppositeModel.nodes.size)
        GlbPoseEvaluator.evaluatePose(
            oppositeModel, node(), identity(),
            listOf(clip("ca", "a", 0.5f), clip("cn", "neg", 0.5f)),
            floatArrayOf(0f), state2
        )
        assertEquals(sin(Math.toRadians(45.0)).toFloat(), state2.currentRotation[2], 1e-4f)
        assertEquals(cos(Math.toRadians(45.0)).toFloat(), state2.currentRotation[3], 1e-4f)
    }

    @Test
    fun singleClipWeightOneIsIdenticalToLegacyEvaluation() {
        val model = GlbLoader.GlbModel(
            emptyList(), listOf(glbNode()), listOf(translationAnim("a", 2f)), emptyList()
        )
        val state = GlbPoseState(model.nodes.size)
        GlbPoseEvaluator.evaluatePose(model, node(), identity(), listOf(clip("ca", "a", 1f)), floatArrayOf(0f), state)
        val stateLocal = state.localMatrix.copyOf()
        GlbPoseEvaluator.evaluatePose(model, node(), identity(), listOf(clip("ca", "a", 1f)), floatArrayOf(0f))
        assertTrue(stateLocal.contentEquals(model.nodes[0].localMatrix))
        assertEquals(2f, state.currentTranslation[0], 1e-6f)
    }

    @Test
    fun compilerParsesWeightAndValidatorRejectsOutOfRangeWeight() {
        fun manifest(weight: Any?): JSONObject = JSONObject().apply {
            put("schema", "xfilter/3")
            put("id", "w2_clip_blend")
            put("name", "W2 clip blend")
            put("assets", JSONArray().put(
                JSONObject().put("id", "mesh").put("type", "model").put("path", "mesh.glb")
            ))
            put("nodes", JSONArray().put(
                JSONObject().put("id", "character").put("type", "model").put("asset", "mesh")
            ))
            put("behaviors", JSONArray().put(JSONObject().apply {
                put("id", "blend_clip")
                put("type", "clip")
                put("target", "node:character")
                put("animation", "wave")
                if (weight != null) put("weight", weight)
            }))
        }
        val defaultEffect = Compiler.compile(manifest(null), tempDir("w2_clip_default"))
        assertEquals(1f, defaultEffect.behaviorRunner.clips.single().weight, 1e-6f)

        val half = manifest(0.5)
        assertTrue(PackageValidator.validateManifest(half).isValid)
        val halfEffect = Compiler.compile(half, tempDir("w2_clip_half"))
        assertEquals(0.5f, halfEffect.behaviorRunner.clips.single().weight, 1e-6f)
        // freshCopy carries the weight (per-face isolation).
        assertEquals(0.5f, halfEffect.behaviorRunner.freshCopy().clips.single().weight, 1e-6f)

        assertFalse(PackageValidator.validateManifest(manifest(1.5)).isValid)
        assertFalse(PackageValidator.validateManifest(manifest(-0.1)).isValid)
        assertFalse(PackageValidator.validateManifest(manifest("half")).isValid)
    }

    @Test
    fun photoPolicySettleAndDisarmedRemainUnchangedWithWeightedClips() {
        val clipA = clip("a", "anim", 0.5f)
        val clipB = clip("b", "anim", 0.25f)
        val runner = BehaviorRunner(listOf(clipA, clipB), emptyList(), emptyList(), emptyList(), 1)
        val bus = com.example.engine.scene.SignalBus(1, emptyList(), emptyMap())
        val slots = com.example.engine.scene.PropertySlots(1)
        val face = com.example.engine.signal.FaceState(isVisible = true, fadeWeight = 1f, faceWidth = 0.14f)
        val report = runner.evaluateForPhoto(
            photoPolicy = com.example.engine.scene.CompiledPhotoPolicy(clips = "settle", triggers = "disarmed"),
            signalBus = bus, faceState = face, slots = slots
        )
        assertEquals("settle", report.clipsPolicyApplied)
        assertEquals("disarmed", report.triggersPolicyApplied)
        assertTrue(report.settledClipTimesSec.containsKey("a"))
        assertTrue(report.settledClipTimesSec.containsKey("b"))
        // Photo policy leaves the clip weights untouched.
        assertEquals(0.5f, clipA.weight, 1e-6f)
        assertEquals(0.25f, clipB.weight, 1e-6f)
    }

    private fun tempDir(name: String): File =
        File(System.getProperty("java.io.tmpdir") ?: ".", "${name}_${System.nanoTime()}").apply { mkdirs() }
}
