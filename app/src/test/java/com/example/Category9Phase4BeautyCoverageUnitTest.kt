package com.example

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.GLES30
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.UvRegistry
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.PostRenderer
import com.example.engine.render.RegionMaskPass
import com.example.engine.render.RtPool
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * P4.6a — conservative empty / fully-off-screen beauty coverage skip.
 *
 * A mask-driven beauty pass (`skinSoften`, `bilateral`, mask-scoped `softFocus`) is skipped only
 * when the region is provably empty or fully off-screen; the frame is left unchanged. Visible,
 * partial and unknown coverage always draws.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [SoftwareGles20Shadow::class, SoftwareGles30Shadow::class])
class Category9Phase4BeautyCoverageUnitTest {

    private val w = 64
    private val h = 48

    @Before
    fun setUp() {
        SoftwareGl.reset()
    }

    @After
    fun tearDown() {
        SoftwareGl.reset()
    }

    private fun manifest(maskExpr: JSONObject? = null, extraEffect: String? = null): JSONObject =
        JSONObject().apply {
            put("schema", "xfilter/3")
            put("id", "p46a_beauty_coverage")
            put("name", "P4.6a beauty coverage")
            put("nodes", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "skin_pass")
                    put("type", "post")
                    put("effect", "bilateral")
                    put("mask", "\$mask:skin")
                    put("renderOrder", 1)
                    put("params", JSONObject().apply {
                        put("amount", 0.6)
                        put("radius", 2.0)
                        put("intensity", 1.0)
                    })
                })
                if (extraEffect != null) {
                    put(JSONObject().apply {
                        put("id", "soft_pass")
                        put("type", "post")
                        put("effect", extraEffect)
                        put("mask", "\$mask:skin")
                        put("renderOrder", 2)
                        put("params", JSONObject().apply { put("amount", 0.5); put("intensity", 1.0) })
                    })
                }
            })
            if (maskExpr != null) {
                put("masks", JSONObject().apply { put("skin", maskExpr) })
            }
        }

    private fun visibleFace(offX: Float = 0f, offY: Float = 0f): FaceState {
        val uvs = UvRegistry.CANONICAL_UVS
        val landmarks = FloatArray(UvRegistry.TRACKER_LANDMARK_COUNT_WITH_IRIS * 3)
        for (i in 0 until UvRegistry.VERTEX_COUNT) {
            landmarks[i * 3] = 0.25f + uvs[i * 2] * 0.50f + offX
            landmarks[i * 3 + 1] = 0.20f + uvs[i * 2 + 1] * 0.60f + offY
            landmarks[i * 3 + 2] = -0.02f
        }
        val pose = FloatArray(16).apply {
            this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f; this[14] = -0.45f
        }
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
            imageWidth = w, imageHeight = h,
            isFrontCamera = false
        )
    }

    private fun sourceBytes(): ByteArray {
        val bytes = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val v = if (((x / 4) + (y / 4)) % 2 == 0) 180 else 40
            val i = (y * w + x) * 4
            bytes[i] = v.toByte(); bytes[i + 1] = v.toByte()
            bytes[i + 2] = v.toByte(); bytes[i + 3] = 255.toByte()
        }
        return bytes
    }

    private fun renderGl(
        manifest: JSONObject,
        faceState: FaceState,
        regionMask: RegionMaskPass?,
        prePopulateMask: Boolean = false
    ): Triple<PostRenderer, IntArray, ByteArray> {
        val owner = GlResourceOwner()
        owner.bindGlThread()
        val post = PostRenderer()
        post.init(owner)
        val pool = RtPool()
        val effect = Compiler.compile(manifest, File("."))
        effect.signalBus.evaluate(faceState, 0.5f)
        val evaluator = SceneEvaluator(maxNodes = 4)
        evaluator.evaluate(effect, faceState, effect.propertySlots)

        val source = sourceBytes()
        val targetTex = SoftwareGl.createTexture(w, h, GLES30.GL_RGBA8)
        SoftwareGl.uploadRgbaBytes(targetTex, source)
        val targetFbo = SoftwareGl.createFbo(targetTex)
        if (prePopulateMask) {
            pool.acquireNamed(
                name = "\$mask:skin", baseWidth = w, baseHeight = h,
                format = RtPool.RtFormat.R8, scaleFactor = 0.5f, resourceOwner = owner
            )
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFbo)
        GLES30.glViewport(0, 0, w, h)
        post.renderPass(
            effect = effect,
            postIndices = IntArray(effect.nodes.size) { it },
            postCount = effect.nodes.size,
            viewportWidth = w,
            viewportHeight = h,
            resourceOwner = owner,
            faceState = faceState,
            regionMask = regionMask,
            rtPool = pool
        )
        return Triple(post, SoftwareGl.readTexturePixels(targetTex), source)
    }

    @Test
    fun invisibleFaceSkipsMaskDrivenBeautyAndLeavesTheFrameUnchanged() {
        val (post, out, source) = renderGl(manifest(), FaceState.EMPTY, RegionMaskPass())
        assertEquals(0, post.lastExecutedPostCount)
        assertTrue(post.lastPostPassPlans.isEmpty())
        assertEquals(1, post.lastSkippedBeautyCoveragePasses)
        assertEquals(listOf("skin_pass:faceNotVisible"), post.lastBeautyCoverageSkipReasons)
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 4
            val p = out[y * w + x]
            assertEquals(source[i].toInt() and 0xFF, (p ushr 16) and 0xFF)
            assertEquals(source[i + 1].toInt() and 0xFF, (p ushr 8) and 0xFF)
            assertEquals(source[i + 2].toInt() and 0xFF, p and 0xFF)
        }
    }

    @Test
    fun visibleFaceStillDrawsAndProducesItsPlan() {
        val (post, out, source) = renderGl(manifest(), visibleFace(), RegionMaskPass())
        assertEquals(1, post.lastExecutedPostCount)
        assertEquals(1, post.lastPostPassPlans.size)
        assertEquals(0, post.lastSkippedBeautyCoveragePasses)
        var changed = 0
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 4
            val p = out[y * w + x]
            if ((source[i].toInt() and 0xFF) != ((p ushr 16) and 0xFF)) changed++
        }
        assertTrue("visible face must receive the beauty effect", changed > 0)
    }

    @Test
    fun fullyOffscreenFaceSkipsAndLeavesTheFrameUnchanged() {
        val (post, out, source) = renderGl(manifest(), visibleFace(offX = 2f), RegionMaskPass())
        assertEquals(0, post.lastExecutedPostCount)
        assertEquals(1, post.lastSkippedBeautyCoveragePasses)
        assertEquals(listOf("skin_pass:offscreen"), post.lastBeautyCoverageSkipReasons)
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 4
            val p = out[y * w + x]
            assertEquals(source[i].toInt() and 0xFF, (p ushr 16) and 0xFF)
        }
    }

    @Test
    fun unknownCoverageAndSuppliedMaskAlwaysDraw() {
        // Invert mask: coverage is unbounded, so the gate must treat it as unknown and draw.
        val invertManifest = manifest(
            maskExpr = JSONObject().apply {
                put("op", "invert")
                put("input", JSONObject().apply { put("op", "landmarkLoop"); put("region", "lips_outer") })
            }
        )
        val (invertPost, _, _) = renderGl(invertManifest, visibleFace(), RegionMaskPass())
        assertEquals(0, invertPost.lastSkippedBeautyCoveragePasses)
        assertEquals(1, invertPost.lastExecutedPostCount)

        // BUG-05: a pre-populated mask target with an invisible face has unknown contents -> draw.
        val (maskPost, _, _) = renderGl(manifest(), FaceState.EMPTY, RegionMaskPass(), prePopulateMask = true)
        assertEquals(0, maskPost.lastSkippedBeautyCoveragePasses)
        assertEquals(1, maskPost.lastExecutedPostCount)

        // No mask machinery supplied: the gate cannot prove emptiness -> draw as before.
        val (noMaskPost, _, _) = renderGl(manifest(), FaceState.EMPTY, regionMask = null)
        assertEquals(0, noMaskPost.lastSkippedBeautyCoveragePasses)
        assertEquals(1, noMaskPost.lastExecutedPostCount)
    }

    @Test
    fun maskScopedSoftFocusSkipsOnlyWhenEmptyAndUnmaskedSoftFocusDraws() {
        val (maskedPost, _, _) = renderGl(manifest(extraEffect = "softFocus"), FaceState.EMPTY, RegionMaskPass())
        assertEquals(0, maskedPost.lastExecutedPostCount)
        assertEquals(2, maskedPost.lastSkippedBeautyCoveragePasses)
        assertEquals(listOf("skin_pass:faceNotVisible", "soft_pass:faceNotVisible"), maskedPost.lastBeautyCoverageSkipReasons)

        // Unmasked softFocus is not mask-driven, so it is never gated.
        val unmasked = manifest().apply {
            getJSONArray("nodes").getJSONObject(0).apply {
                put("effect", "softFocus")
                remove("mask")
            }
        }
        val (softPost, _, _) = renderGl(unmasked, FaceState.EMPTY, RegionMaskPass())
        assertEquals(1, softPost.lastExecutedPostCount)
        assertEquals(0, softPost.lastSkippedBeautyCoveragePasses)
    }

    @Test
    fun zeroMaskWeightSkipsBeautyEvenForAVisibleFace() {
        val effect = Compiler.compile(manifest(), File("."))
        effect.propertySlots.setDynamicParam("mask:skin.weight", 0f)
        val faceState = visibleFace()
        effect.signalBus.evaluate(faceState, 0.5f)
        val evaluator = SceneEvaluator(maxNodes = 4)
        evaluator.evaluate(effect, faceState, effect.propertySlots)
        val owner = GlResourceOwner()
        owner.bindGlThread()
        val post = PostRenderer()
        post.init(owner)
        val pool = RtPool()
        val targetTex = SoftwareGl.createTexture(w, h, GLES30.GL_RGBA8)
        SoftwareGl.uploadRgbaBytes(targetTex, sourceBytes())
        val targetFbo = SoftwareGl.createFbo(targetTex)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFbo)
        post.renderPass(
            effect = effect, postIndices = intArrayOf(0), postCount = 1,
            viewportWidth = w, viewportHeight = h, resourceOwner = owner,
            faceState = faceState, regionMask = RegionMaskPass(), rtPool = pool
        )
        assertEquals(0, post.lastExecutedPostCount)
        assertEquals(listOf("skin_pass:maskWeightZero"), post.lastBeautyCoverageSkipReasons)
    }

    @Test
    fun cpuPhotoPathMirrorsTheCoverageGate() {
        val effect = Compiler.compile(manifest(), File("."))
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(180, 140, 120))
        val post = PostRenderer()

        val appliedHidden = post.applyPostNodesToBitmap(bmp, effect, BooleanArray(1) { true }, FaceState.EMPTY)
        assertEquals(0, appliedHidden)
        assertEquals(1, post.lastSkippedBeautyCoveragePasses)
        assertEquals(listOf("skin_pass:faceNotVisible"), post.lastBeautyCoverageSkipReasons)
        assertEquals(Color.rgb(180, 140, 120), bmp.getPixel(16, 16))

        val appliedVisible = post.applyPostNodesToBitmap(bmp, effect, BooleanArray(1) { true }, visibleFace())
        assertEquals(1, appliedVisible)
        assertEquals(0, post.lastSkippedBeautyCoveragePasses)

        // A supplied skin-mask array is unknown contents: always draws.
        val supplied = FloatArray(32 * 32) { 1f }
        val appliedSupplied = post.applyPostNodesToBitmap(
            bmp, effect, BooleanArray(1) { true }, FaceState.EMPTY, skinMaskWeights = supplied
        )
        assertEquals(1, appliedSupplied)
        assertFalse(post.lastBeautyCoverageSkipReasons.isNotEmpty())
    }
}
