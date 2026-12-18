package com.example

import android.opengl.EGL14
import android.opengl.GLES30
import com.example.engine.pkg.Compiler
import com.example.engine.render.GlFramebufferInvalidator
import com.example.engine.render.GlResourceOwner
import com.example.engine.render.PostRenderer
import com.example.engine.render.RtPool
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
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
import kotlin.math.abs
import kotlin.math.floor

/**
 * BUG-05 regression: the scaled beauty pass must draw into the reduced-resolution target with a
 * matching viewport. The software GL shadow reproduces GL viewport clipping, so a stale full-res
 * viewport crops the quad to the lower-left quadrant and stretches it in the resulting pixels.
 *
 * Uses an asymmetric source image (bright marker only in the top-right quadrant) so any crop or
 * stretch is detected from rendered pixels, not from the render plan.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [SoftwareGles20Shadow::class, SoftwareGles30Shadow::class])
class Category9Bug05ScaledPostViewportUnitTest {

    private val w = 128
    private val h = 96

    @Before
    fun setUp() {
        SoftwareGl.reset()
    }

    @After
    fun tearDown() {
        SoftwareGl.reset()
    }

    private fun manifest(): JSONObject = JSONObject().apply {
        put("schema", "xfilter/3")
        put("id", "bug05_scaled_viewport")
        put("name", "BUG-05 scaled viewport")
        put("nodes", JSONArray().apply {
            put(JSONObject().apply {
                put("id", "skin_pass")
                put("type", "post")
                put("effect", "bilateral")
                put("renderOrder", 1)
                put("params", JSONObject().apply {
                    put("amount", 0.5)
                    put("radius", 2.0)
                    put("edgePreserve", 0.7)
                    put("detailPreserve", 0.25)
                    put("intensity", 1.0)
                })
            })
        })
    }

    /** RGBA8 bytes in GL bottom-left row order. Bright marker only in the top-right quadrant. */
    private fun asymmetricSourceBytes(): ByteArray {
        val bytes = ByteArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val topRight = x >= w / 2 && y >= h / 2
                val i = (y * w + x) * 4
                if (topRight) {
                    bytes[i] = 230.toByte(); bytes[i + 1] = 210.toByte()
                    bytes[i + 2] = 180.toByte(); bytes[i + 3] = 255.toByte()
                } else {
                    // Bottom-left is deliberately dark; the remaining quadrants are mid-dark.
                    val base = if (x < w / 2 && y < h / 2) 24 else if (x < w / 2) 72 else 64
                    bytes[i] = base.toByte(); bytes[i + 1] = (base + 8).toByte()
                    bytes[i + 2] = (base + 16).toByte(); bytes[i + 3] = 255.toByte()
                }
            }
        }
        return bytes
    }

    /**
     * Separate source for the mask test: coarse checkerboard in both image top quadrants (the
     * top-right one is outside the mask, so its checkerboard would visibly smooth if the mask
     * were ignored), uniform elsewhere.
     */
    private fun maskTestSourceBytes(): ByteArray {
        val bytes = ByteArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val topHalf = y >= h / 2
                val i = (y * w + x) * 4
                val v = if (topHalf) {
                    if (((x / 8) + (y / 8)) % 2 == 0) 120 else 20
                } else {
                    64
                }
                bytes[i] = v.toByte(); bytes[i + 1] = v.toByte()
                bytes[i + 2] = v.toByte(); bytes[i + 3] = 255.toByte()
            }
        }
        return bytes
    }

    private fun renderScaled(scale: Float, invalidator: GlFramebufferInvalidator? = null): IntArray {
        val owner = GlResourceOwner()
        owner.bindGlThread()
        val post = PostRenderer()
        post.init(owner)
        val pool = RtPool()
        val effect = Compiler.compile(manifest(), File("."))
        effect.signalBus.evaluate(FaceState.EMPTY, 0.5f)
        val evaluator = SceneEvaluator(maxNodes = 4)
        evaluator.evaluate(effect, FaceState.EMPTY, effect.propertySlots)

        val targetTex = SoftwareGl.createTexture(w, h, GLES30.GL_RGBA8)
        SoftwareGl.uploadRgbaBytes(targetTex, asymmetricSourceBytes())
        val targetFbo = SoftwareGl.createFbo(targetTex)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFbo)
        GLES30.glViewport(0, 0, w, h)

        post.renderPass(
            effect = effect,
            postIndices = intArrayOf(0),
            postCount = 1,
            viewportWidth = w,
            viewportHeight = h,
            resourceOwner = owner,
            faceState = FaceState.EMPTY,
            regionMask = null,
            rtPool = pool,
            postScales = floatArrayOf(scale),
            invalidator = invalidator
        )
        assertNotNull(post.lastPostPassPlans.firstOrNull())
        return SoftwareGl.readTexturePixels(targetTex)
    }

    private fun meanLuma(pixels: IntArray, x0: Int, y0: Int, x1: Int, y1: Int): Float {
        var sum = 0f
        var count = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val p = pixels[y * w + x]
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            sum += 0.299f * r + 0.587f * g + 0.114f * b
            count++
        }
        return sum / count
    }

    private fun lumaAt(pixels: IntArray, texW: Int, x: Int, y: Int): Float {
        val p = pixels[y * texW + x]
        return 0.299f * ((p ushr 16) and 0xFF) + 0.587f * ((p ushr 8) and 0xFF) + 0.114f * (p and 0xFF)
    }

    /** Bilinear sample of an RGBA texture's luma, matching the GL_LINEAR filter the composite uses. */
    private fun bilinearLuma(pixels: IntArray, texW: Int, texH: Int, u: Float, v: Float): Float {
        val x = u * texW - 0.5f
        val y = v * texH - 0.5f
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val fx = x - x0
        val fy = y - y0
        val xa = x0.coerceIn(0, texW - 1)
        val xb = (x0 + 1).coerceIn(0, texW - 1)
        val ya = y0.coerceIn(0, texH - 1)
        val yb = (y0 + 1).coerceIn(0, texH - 1)
        val l00 = lumaAt(pixels, texW, xa, ya)
        val l10 = lumaAt(pixels, texW, xb, ya)
        val l01 = lumaAt(pixels, texW, xa, yb)
        val l11 = lumaAt(pixels, texW, xb, yb)
        return (l00 * (1f - fx) + l10 * fx) * (1f - fy) + (l01 * (1f - fx) + l11 * fx) * fy
    }

    private fun bilinearFloat(grid: FloatArray, texW: Int, texH: Int, u: Float, v: Float): Float {
        val x = u * texW - 0.5f
        val y = v * texH - 0.5f
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val fx = x - x0
        val fy = y - y0
        val xa = x0.coerceIn(0, texW - 1)
        val xb = (x0 + 1).coerceIn(0, texW - 1)
        val ya = y0.coerceIn(0, texH - 1)
        val yb = (y0 + 1).coerceIn(0, texH - 1)
        val s00 = grid[ya * texW + xa]
        val s10 = grid[ya * texW + xb]
        val s01 = grid[yb * texW + xa]
        val s11 = grid[yb * texW + xb]
        return (s00 * (1f - fx) + s10 * fx) * (1f - fy) + (s01 * (1f - fx) + s11 * fx) * fy
    }

    /**
     * Expected full-resolution luma when the 1.0x reference is reduced to [scale] and the reduced
     * result is upsampled back with GL_LINEAR (the temp and composite filters are both GL_LINEAR).
     * This models the one-texel cross-fade a hard quadrant edge necessarily picks up at 0.5x/0.25x,
     * so the alignment assertion does not mistake that expected reconstruction blur for a crop or
     * stretch.
     */
    private fun expectedReconstruction(reference: IntArray, scale: Float): FloatArray {
        val rw = (w * scale).toInt()
        val rh = (h * scale).toInt()
        val reduced = FloatArray(rw * rh)
        for (y in 0 until rh) for (x in 0 until rw) {
            reduced[y * rw + x] = bilinearLuma(
                reference, w, h,
                (x + 0.5f) / rw, (y + 0.5f) / rh
            )
        }
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            out[y * w + x] = bilinearFloat(
                reduced, rw, rh,
                (x + 0.5f) / w, (y + 0.5f) / h
            )
        }
        return out
    }

    @Test
    fun oneX_zeroPointFiveX_and_zeroPointTwoFiveX_preserveAsymmetricContent() {
        val outputs = HashMap<Float, IntArray>()
        for (scale in listOf(1.0f, 0.5f, 0.25f)) {
            val pixels = renderScaled(scale)
            outputs[scale] = pixels

            // Top-right bright marker must remain bright: a stale full-res viewport against the
            // reduced FBO would fill the frame with the dark lower-left quadrant.
            val topRight = meanLuma(pixels, (w * 3) / 4, (h * 3) / 4, w, h)
            val bottomLeft = meanLuma(pixels, 0, 0, w / 4, h / 4)
            assertTrue(
                "scale=$scale: top-right marker must stay bright (was $topRight)",
                topRight > 170f
            )
            assertTrue(
                "scale=$scale: lower-left must stay dark (was $bottomLeft)",
                bottomLeft < 110f
            )
            assertTrue(
                "scale=$scale: top-right must be brighter than lower-left",
                topRight - bottomLeft > 60f
            )
        }

        // Reduced-resolution output must stay aligned with the full-resolution reference, not be
        // cropped or stretched. Compare per-block means against the 1.0x reference (tolerant to
        // resampling at the hard quadrant boundary) and against the bilinear reconstruction of that
        // reference at the same scale (which isolates alignment from the expected GL_LINEAR blur).
        val reference = outputs[1.0f]!!
        for (scale in listOf(0.5f, 0.25f)) {
            val pixels = outputs[scale]!!
            val block = if (scale == 0.5f) 2 else 4
            val expected = expectedReconstruction(reference, scale)
            var maxBlockDiff = 0f
            var maxReconstructionDiff = 0f
            var sumBlockDiff = 0f
            var sumReconstructionDiff = 0f
            var blocks = 0
            for (by in 0 until h step block) for (bx in 0 until w step block) {
                var refSum = 0f
                var outSum = 0f
                var expectedSum = 0f
                for (y in by until by + block) for (x in bx until bx + block) {
                    refSum += meanLuma(reference, x, y, x + 1, y + 1)
                    outSum += meanLuma(pixels, x, y, x + 1, y + 1)
                    expectedSum += expected[y * w + x]
                }
                val d = abs(refSum - outSum) / (block * block)
                if (d > maxBlockDiff) maxBlockDiff = d
                sumBlockDiff += d
                val dr = abs(outSum - expectedSum) / (block * block)
                if (dr > maxReconstructionDiff) maxReconstructionDiff = dr
                sumReconstructionDiff += dr
                blocks++
            }
            val meanBlockDiff = sumBlockDiff / blocks
            val meanReconstructionDiff = sumReconstructionDiff / blocks
            assertTrue(
                "scale=$scale: mean block difference from 1.0x must be small (was $meanBlockDiff)",
                meanBlockDiff < 6f
            )
            assertTrue(
                "scale=$scale: mean block difference from the GL_LINEAR reconstruction of 1.0x must be small (was $meanReconstructionDiff)",
                meanReconstructionDiff < 2f
            )
            assertTrue(
                "scale=$scale: no block may deviate from the GL_LINEAR reconstruction of 1.0x (max $maxReconstructionDiff; raw 1.0x max $maxBlockDiff)",
                maxReconstructionDiff < 10f
            )
        }
    }

    @Test
    fun everyPostDrawExplicitlyBindsDestinationViewportProgramAndVao() {
        val pixels = renderScaled(0.5f)
        assertTrue(pixels.isNotEmpty())
        val draws = SoftwareGl.drawRecords
        assertTrue("Expected at least the scaled post draw", draws.isNotEmpty())

        for (draw in draws) {
            assertEquals("draw must use the quad VAO", 1, draw.vao)
            assertEquals(
                "viewport must match the bound FBO dimensions (draw kind=${draw.kind})",
                draw.fboWidth to draw.fboHeight,
                draw.viewport[2] to draw.viewport[3]
            )
            assertTrue("draw must target a bound FBO", draw.fbo != 0)
            assertTrue("draw must have a bound program", draw.program != 0)
        }
        val postDraw = draws.first { it.kind == SoftwareGl.Kind.POST }
        assertEquals("the reduced pass viewport must be the 0.5x target", w / 2, postDraw.viewport[2])
        assertEquals(h / 2, postDraw.viewport[3])
        val compositeDraw = draws.first { it.kind == SoftwareGl.Kind.COMPOSITE }
        assertEquals(w, compositeDraw.viewport[2])
        assertEquals(h, compositeDraw.viewport[3])
    }

    @Test
    fun scaledPassInvalidatesItsTempAfterTheCompositeAndKeepsSingleEffectApplication() {
        val owner = GlResourceOwner()
        owner.bindGlThread()
        val invalidator = GlFramebufferInvalidator(owner)
        invalidator.beginFrame()
        val pixels = renderScaled(0.5f, invalidator)
        assertTrue(pixels.isNotEmpty())
        assertTrue(
            "scaled temp must be invalidated after the composite",
            invalidator.lastInvalidations.any { it.label == "postScaled" && it.color && !it.depth }
        )
        // Exactly one post draw at the reduced target and one full-res composite: no double effect.
        val postDraws = SoftwareGl.drawRecords.filter { it.kind == SoftwareGl.Kind.POST }
        val compositeDraws = SoftwareGl.drawRecords.filter { it.kind == SoftwareGl.Kind.COMPOSITE }
        assertEquals(1, postDraws.size)
        assertEquals(1, compositeDraws.size)
        assertFalse("no full-res post fallback draw should occur", postDraws.any { it.viewport[2] == w })
    }

    @Test
    fun scaledOutputIsMaskAlignedWhenMaskIsSupplied() {
        // Mask alignment is checked on the full-res composite: pixels with mask=0 keep base pixels.
        val owner = GlResourceOwner()
        owner.bindGlThread()
        val post = PostRenderer()
        post.init(owner)
        val pool = RtPool()
        val effect = Compiler.compile(manifest(), File("."))
        effect.signalBus.evaluate(FaceState.EMPTY, 0.5f)
        val evaluator = SceneEvaluator(maxNodes = 4)
        evaluator.evaluate(effect, FaceState.EMPTY, effect.propertySlots)

        val maskSource = maskTestSourceBytes()
        val targetTex = SoftwareGl.createTexture(w, h, GLES30.GL_RGBA8)
        SoftwareGl.uploadRgbaBytes(targetTex, maskSource)
        val targetFbo = SoftwareGl.createFbo(targetTex)

        // Pre-populate the named mask target with a top-left-only mask (image top-left = 1).
        // Mask textures store the image top at GL row 0 (see RegionMaskPass CPU upload / GPU
        // uFlipY=-1), which is why FS_POST and FS_SCALED_COMPOSITE sample masks with 1-v.
        val maskTarget = pool.acquireNamed(
            name = "\$mask:skin", baseWidth = w, baseHeight = h,
            format = RtPool.RtFormat.R8, scaleFactor = 0.5f, resourceOwner = owner
        )
        val maskTex = SoftwareGl.textures[maskTarget.texId]
        assertNotNull(maskTex)
        for (y in 0 until maskTex!!.height) for (x in 0 until maskTex.width) {
            val topLeft = x < maskTex.width / 2 && y < maskTex.height / 2
            val i = y * maskTex.width + x
            maskTex.r[i] = if (topLeft) 1f else 0f
            maskTex.g[i] = 0f; maskTex.b[i] = 0f; maskTex.a[i] = 1f
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFbo)
        GLES30.glViewport(0, 0, w, h)
        post.renderPass(
            effect = effect,
            postIndices = intArrayOf(0),
            postCount = 1,
            viewportWidth = w,
            viewportHeight = h,
            resourceOwner = owner,
            faceState = FaceState.EMPTY,
            regionMask = com.example.engine.render.RegionMaskPass(),
            rtPool = pool,
            postScales = floatArrayOf(0.5f)
        )
        val out = SoftwareGl.readTexturePixels(targetTex)
        val original = maskSource
        fun assertUnchanged(x: Int, y: Int, label: String) {
            val i = (y * w + x) * 4
            val p = out[y * w + x]
            assertEquals("$label pixel ($x,$y) must keep base R", original[i].toInt() and 0xFF, (p ushr 16) and 0xFF)
            assertEquals("$label pixel ($x,$y) must keep base G", original[i + 1].toInt() and 0xFF, (p ushr 8) and 0xFF)
            assertEquals("$label pixel ($x,$y) must keep base B", original[i + 2].toInt() and 0xFF, p and 0xFF)
        }
        fun pixelDiffers(x: Int, y: Int): Boolean {
            val i = (y * w + x) * 4
            val p = out[y * w + x]
            return abs((original[i].toInt() and 0xFF) - ((p ushr 16) and 0xFF)) > 2 ||
                abs((original[i + 1].toInt() and 0xFF) - ((p ushr 8) and 0xFF)) > 2 ||
                abs((original[i + 2].toInt() and 0xFF) - (p and 0xFF)) > 2
        }
        // Mask=0 in the image bottom half and top-right quadrant: those pixels stay base. The
        // top-right probe sits on a checkerboard cell edge so it would visibly smooth if the mask
        // were ignored.
        assertUnchanged(20, 20, "bottom-left (mask=0)")
        assertUnchanged(w - 20, 20, "bottom-right (mask=0)")
        assertUnchanged(w - 24, h - 20, "top-right checker edge (mask=0)")
        // Mask=1 in the image top-left: bilateral smooths the checkerboard. The probe sits near a
        // checkerboard cell edge; a cell-centre pixel only changes by ~1/255 under radius 2.
        assertTrue("top-left (mask=1) must receive the effect", pixelDiffers(20, h - 24))
        assertTrue(out.isNotEmpty())
    }
}
