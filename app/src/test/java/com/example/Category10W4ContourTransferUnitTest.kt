package com.example

import android.opengl.Matrix
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.FaceRegions
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.FacialTransferContour
import com.example.engine.render.FacialTransferContourBinder
import com.example.engine.render.FacialTransferContourFrame
import com.example.engine.render.FacialTransferFrame
import com.example.engine.render.MaterialRegistry
import com.example.engine.render.RenderGraph
import com.example.engine.render.SpriteRenderer
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.FaceRenderInstance
import com.example.engine.scene.SceneEvaluator
import com.example.engine.scene.FacialTransfer
import com.example.engine.scene.FacialTransferContourPlan
import com.example.engine.governor.PerformanceGovernor
import com.example.engine.governor.TierPolicy
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs

/**
 * Category 10 W4.6 — opt-in contour-driven deformable facial transfer:
 * contour deformation/blink/mouth expressions, temporal and head-motion stability, mirror/crop
 * correspondence, per-face isolation, tier/tracking fallback, uniform forwarding and W4 legacy
 * compatibility; plus the recalibrated Corporate Orange Billu package contract.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [SoftwareGles20Shadow::class, SoftwareGles30Shadow::class])
class Category10W4ContourTransferUnitTest {

    private lateinit var assetsRoot: File

    @Before
    fun setUp() {
        SoftwareGl.reset()
        assetsRoot = listOf(
            File("src/main/assets"), File("app/src/main/assets"), File("../app/src/main/assets")
        ).first { it.exists() }
    }

    @After
    fun tearDown() {
        SoftwareGl.reset()
    }

    // ---- test data helpers ----------------------------------------------------------------

    private fun identity9(): FloatArray = FloatArray(9).also { it[0] = 1f; it[4] = 1f; it[8] = 1f }

    private fun identity16(): FloatArray = FloatArray(16).also {
        it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f
    }

    private fun billuManifest(): JSONObject {
        val dir = File(assetsRoot, "filters/corporate_orange_billu")
        return JSONObject(File(dir, "manifest.json").readText())
    }

    private fun billuEffect(): CompiledEffect {
        val dir = File(assetsRoot, "filters/corporate_orange_billu")
        return Compiler.compile(billuManifest(), dir)
    }

    private fun eyePlan(): FacialTransferContourPlan =
        billuEffect().materials["eye_screen_left_mat"]!!.facialTransfer!!.contourPlan!!

    private fun mouthPlan(): FacialTransferContourPlan =
        billuEffect().materials["mouth_mat"]!!.facialTransfer!!.contourPlan!!

    private fun baseLandmarks(): FloatArray = FloatArray(478 * 3) { 0.5f }

    private fun FaceState.landmarkState(
        landmarks: FloatArray,
        faceIndex: Int = 0,
        transform: FloatArray? = identity9(),
        isFrontCamera: Boolean = false
    ): FaceState {
        val pose = identity16().also { it[14] = -0.5f }
        return copy(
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
            isFrontCamera = isFrontCamera,
            imageToViewTransform = transform,
            faceIndex = faceIndex
        )
    }

    private fun eyeState(
        cx: Float,
        cy: Float = 0.45f,
        rx: Float = 0.08f,
        ry: Float = 0.04f,
        faceIndex: Int = 0,
        transform: FloatArray? = identity9(),
        isFrontCamera: Boolean = false
    ): FaceState {
        val lm = baseLandmarks()
        val loop = FaceRegions.LEFT_EYE_CONTOUR
        // Same loop order as LEFT_EYE_CONTOUR: inner corner -> lower lid -> outer -> upper.
        val points = ArrayList<Pair<Float, Float>>()
        points.add(cx + rx to cy)
        for (i in 1..7) {
            val t = i / 8f
            points.add(cx + rx - t * 2f * rx to cy + ry * kotlin.math.sin(Math.PI * t).toFloat())
        }
        points.add(cx - rx to cy)
        for (k in 1..7) {
            val t = k / 8f
            points.add(cx - rx + t * 2f * rx to cy - ry * kotlin.math.sin(Math.PI * t).toFloat())
        }
        for (i in loop.indices) {
            lm[loop[i] * 3] = points[i].first
            lm[loop[i] * 3 + 1] = points[i].second
            lm[loop[i] * 3 + 2] = 0f
        }
        return FaceState.EMPTY.landmarkState(lm, faceIndex, transform, isFrontCamera)
    }

    /** Builds outer (20) + inner (20) lip landmarks in loop order. */
    private fun mouthLandmarks(
        outerCornersX: Float = 0.14f,
        innerCornersX: Float = 0.07f,
        outerTopV: Float = 0.44f,
        outerBottomV: Float = 0.66f,
        innerTopV: Float = 0.48f,
        innerBottomV: Float = 0.59f,
        cornerV: Float = 0.55f,
        centerU: Float = 0.5f
    ): FloatArray {
        val lm = baseLandmarks()
        val outer = FaceRegions.LIPS_OUTER
        val inner = FaceRegions.MOUTH_INNER
        fun set(id: Int, u: Float, v: Float) {
            lm[id * 3] = u; lm[id * 3 + 1] = v; lm[id * 3 + 2] = 0f
        }
        for (i in 0 until 20) {
            val u: Float
            val v: Float
            when {
                i == 0 || i == 10 -> {
                    u = if (i == 0) centerU + outerCornersX else centerU - outerCornersX
                    v = cornerV
                }
                i in 1..9 -> {
                    val t = i / 10f
                    u = centerU + outerCornersX - t * 2f * outerCornersX
                    v = cornerV + (outerBottomV - cornerV) * kotlin.math.sin(Math.PI * t).toFloat()
                }
                else -> {
                    val k = i - 10
                    val t = k / 10f
                    u = centerU - outerCornersX + t * 2f * outerCornersX
                    v = cornerV - (cornerV - outerTopV) * kotlin.math.sin(Math.PI * t).toFloat()
                }
            }
            set(outer[i], u, v)
        }
        for (i in 0 until 20) {
            val u: Float
            val v: Float
            when {
                i == 0 || i == 10 -> {
                    u = if (i == 0) centerU + innerCornersX else centerU - innerCornersX
                    v = cornerV
                }
                i in 1..9 -> {
                    val t = i / 10f
                    u = centerU + innerCornersX - t * 2f * innerCornersX
                    v = cornerV + (innerBottomV - cornerV) * kotlin.math.sin(Math.PI * t).toFloat()
                }
                else -> {
                    val k = i - 10
                    val t = k / 10f
                    u = centerU - innerCornersX + t * 2f * innerCornersX
                    v = cornerV - (cornerV - innerTopV) * kotlin.math.sin(Math.PI * t).toFloat()
                }
            }
            set(inner[i], u, v)
        }
        return lm
    }

    private fun mouthState(lm: FloatArray, faceIndex: Int = 0): FaceState =
        FaceState.EMPTY.landmarkState(lm, faceIndex)

    private fun contourPoints(count: Int, cx: Float = 0.5f, cy: Float = 0.5f, rx: Float = 0.3f, ry: Float = 0.25f): JSONArray {
        val arr = JSONArray()
        for (i in 0 until count) {
            val a = 2.0 * Math.PI * i / count
            val pt = JSONArray()
            pt.put((cx + rx * Math.cos(a)).toFloat())
            pt.put((cy + ry * Math.sin(a)).toFloat())
            arr.put(pt)
        }
        return arr
    }

    private fun stickerManifest(source: String = "left_eye", transfer: JSONObject? = null): JSONObject {
        val dir = File(assetsRoot, "filters/ref_sticker_2d")
        val manifest = JSONObject(File(dir, "manifest.json").readText())
        if (transfer != null) {
            manifest.getJSONObject("materials").getJSONObject("mat_star").put("transfer", transfer)
            val features = manifest.getJSONObject("requires").getJSONArray("features")
            val updated = JSONArray()
            for (i in 0 until features.length()) updated.put(features.getString(i))
            updated.put("material.facialTransfer@1")
            manifest.getJSONObject("requires").put("features", updated)
        }
        return manifest
    }

    private fun contourTransfer(
        source: String,
        strength: Double = 1.0,
        feather: Double = 0.2,
        withInner: Boolean = false,
        colorMatch: Double = 0.35
    ): JSONObject {
        val count = if (source == "mouth") 20 else 16
        val t = JSONObject()
        t.put("source", source)
        t.put("strength", strength)
        t.put("feather", feather)
        t.put("mapping", "contour")
        t.put("contour", contourPoints(count))
        if (withInner) t.put("inner", contourPoints(count, rx = 0.12f, ry = 0.10f))
        t.put("colorMatch", colorMatch)
        return t
    }

    private fun createContourManifest(withTierC: Boolean = false): JSONObject {
        val manifest = stickerManifest(transfer = contourTransfer("left_eye"))
        if (withTierC) {
            val tiers = JSONArray()
            val a = JSONObject(); a.put("id", "A"); tiers.put(a)
            val c = JSONObject(); c.put("id", "C")
            c.put("disablePasses", JSONArray().put("facialTransfer"))
            tiers.put(c)
            manifest.put("tiers", tiers)
        }
        return manifest
    }

    // ---- tests ----------------------------------------------------------------------------

    @Test
    fun contourManifestValidatesAndCompilesOptInGeometry() {
        // Corporate Orange Billu: recalibrated with opt-in contour geometry, artwork untouched.
        val manifest = billuManifest()
        val validation = PackageValidator.validateManifest(manifest)
        assertTrue("Billu manifest must validate: ${validation.errorReason}", validation.isValid)
        val effect = billuEffect()
        for (matId in listOf("eye_screen_left_mat", "eye_screen_right_mat")) {
            val transfer = effect.materials[matId]!!.facialTransfer!!
            assertEquals("contour", transfer.mapping)
            val plan = transfer.contourPlan!!
            assertEquals(16, plan.outerCount)
            assertEquals(0, plan.innerCount)
            assertEquals(0.35f, plan.colorMatch, 1e-6f)
            assertTrue(plan.scale > 0.05f)
            for (i in 0 until plan.outerCount) {
                assertTrue(plan.outer[i * 2] in 0f..1f)
                assertTrue(plan.outer[i * 2 + 1] in 0f..1f)
            }
        }
        val mouth = effect.materials["mouth_mat"]!!.facialTransfer!!
        assertEquals("contour", mouth.mapping)
        val mplan = mouth.contourPlan!!
        assertEquals(20, mplan.outerCount)
        assertEquals("mouth inner aperture contour", 20, mplan.innerCount)
        // Approved artwork is not replaced: all four images remain present.
        for (asset in listOf("corporate_cat.png", "eye_screen_left.png", "eye_screen_right.png", "mouth.png")) {
            assertTrue(File(assetsRoot, "filters/corporate_orange_billu/assets/$asset").exists())
        }
        // Legacy transfer blocks without mapping stay frame-mode and byte-compatible.
        val legacy = Compiler.compile(stickerManifest(transfer = JSONObject().apply {
            put("source", "left_eye"); put("strength", 0.8)
        }), File(assetsRoot, "filters/ref_sticker_2d")).materials["mat_star"]!!.facialTransfer!!
        assertEquals("frame", legacy.mapping)
        assertNull(legacy.contourPlan)
    }

    @Test
    fun invalidContourBlocksFailClosed() {
        fun invalid(transfer: JSONObject): Boolean =
            !PackageValidator.validateManifest(stickerManifest(transfer = transfer)).isValid

        assertTrue("unknown mapping rejected", invalid(JSONObject().put("source", "left_eye").put("mapping", "ellipse")))
        assertTrue("missing contour rejected", invalid(JSONObject().put("source", "left_eye").put("mapping", "contour")))
        val wrongCount = contourTransfer("left_eye")
        wrongCount.put("contour", contourPoints(12))
        assertTrue("wrong eye point count rejected", invalid(wrongCount))
        val outOfRange = contourTransfer("mouth")
        val badPts = contourPoints(20)
        val badPt = JSONArray(); badPt.put(1.4f); badPt.put(0.5f)
        badPts.put(0, badPt)
        outOfRange.put("contour", badPts)
        assertTrue("out-of-range point rejected", invalid(outOfRange))
        val innerOnEye = contourTransfer("left_eye", withInner = true)
        assertTrue("inner contour on eye rejected", invalid(innerOnEye))
        val frameWithContour = JSONObject().put("source", "left_eye").put("contour", contourPoints(16))
        assertTrue("contour data without mapping contour rejected", invalid(frameWithContour))
        val badColor = contourTransfer("mouth")
        badColor.put("colorMatch", 1.5)
        assertTrue("colorMatch range rejected", invalid(badColor))

        try {
            Compiler.compile(stickerManifest(transfer = missingContourManifest()), File(assetsRoot, "filters/ref_sticker_2d"))
            throw AssertionError("compiler must reject missing contour")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("transfer.contour"))
        }
    }

    private fun missingContourManifest(): JSONObject =
        JSONObject().put("source", "left_eye").put("mapping", "contour")

    @Test
    fun contourWarpTracksEyeBlinkAndKeepsDestinationAnchorsStable() {
        val plan = eyePlan()
        val planBefore = plan.outer.clone()
        val frame = FacialTransferContourFrame()
        val open = eyeState(cx = 0.35f, cy = 0.45f, rx = 0.08f, ry = 0.045f)
        assertTrue(FacialTransferContour.computeInto(frame, plan, open, "left_eye", open.landmarks, false))
        val outerCount = 16
        // Source points follow the mapped landmarks in the authored loop order.
        val loop = FaceRegions.LEFT_EYE_CONTOUR
        val openSpan = eyeVerticalSpan(frame.sourceOuter, outerCount)
        val p0x = open.landmarks!![loop[0] * 3]
        val p0y = open.landmarks!![loop[0] * 3 + 1]
        assertEquals(p0x, frame.sourceOuter[0], 1e-4f)
        assertEquals(1f - p0y, frame.sourceOuter[1], 1e-4f)

        // Blink: upper eyelid landmarks collapse onto the lower lid.
        val blinkLm = open.landmarks!!.clone()
        var lowerSum = 0f
        var lowerN = 0
        for (i in 1..7) {
            lowerSum += blinkLm[loop[i] * 3 + 1]; lowerN++
        }
        val lowerAvg = lowerSum / lowerN
        for (i in 9..15) blinkLm[loop[i] * 3 + 1] = lowerAvg - 0.003f
        val blink = open.copy(landmarks = blinkLm)
        assertTrue(FacialTransferContour.computeInto(frame, plan, blink, "left_eye", blinkLm, false))
        val blinkSpan = eyeVerticalSpan(frame.sourceOuter, outerCount)
        assertTrue("blink must collapse the sampled eye contour ($openSpan -> $blinkSpan)",
            blinkSpan < openSpan * 0.55f)
        // Destination anchors never move.
        assertEquals(planBefore.toList(), plan.outer.toList())

        // Head translation moves the source contour only; normalized shape is unchanged.
        val shiftedLm = open.landmarks!!.clone()
        for (i in 0 until 478) { shiftedLm[i * 3] += 0.12f; shiftedLm[i * 3 + 1] -= 0.04f }
        val shifted = open.copy(
            landmarks = shiftedLm,
            poseMatrix = identity16().also { it[12] = 0f; it[13] = 0f; it[14] = -0.5f }
        )
        assertTrue(FacialTransferContour.computeInto(frame, plan, open, "left_eye", open.landmarks, false))
        val basePt = frame.sourceOuter.copyOf()
        val baseCenterU = frame.srcCenterU
        val baseCenterV = frame.srcCenterV
        assertTrue(FacialTransferContour.computeInto(frame, plan, shifted, "left_eye", shiftedLm, false))
        assertEquals(baseCenterU + 0.12f, frame.srcCenterU, 1e-3f)
        assertEquals(baseCenterV + 0.04f, frame.srcCenterV, 1e-3f) // camera V bottom-up flips view y
        for (i in 0 until outerCount) {
            assertEquals("relative U shape stable under head motion",
                basePt[i * 2] - baseCenterU, frame.sourceOuter[i * 2] - frame.srcCenterU, 1e-4f)
            assertEquals("relative V shape stable under head motion",
                basePt[i * 2 + 1] - baseCenterV, frame.sourceOuter[i * 2 + 1] - frame.srcCenterV, 1e-4f)
        }
        assertEquals(planBefore.toList(), plan.outer.toList())
    }

    private fun eyeVerticalSpan(pts: FloatArray, count: Int): Float {
        var minV = Float.MAX_VALUE
        var maxV = -Float.MAX_VALUE
        for (i in 0 until count) {
            val v = pts[i * 2 + 1]
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        return maxV - minV
    }

    @Test
    fun contourWarpPreservesMouthContoursCupidBowCornersAndExpressions() {
        val plan = mouthPlan()
        val planOuterBefore = plan.outer.clone()
        val planInnerBefore = plan.inner!!.clone()
        val frame = FacialTransferContourFrame()
        val lm = mouthLandmarks()
        val base = mouthState(lm)
        assertTrue(FacialTransferContour.computeInto(frame, plan, base, "mouth", lm, false))
        assertEquals(20, frame.outerCount)
        assertEquals(20, frame.innerCount)

        // Loop correspondence: right corner (#61), left corner (#291), Cupid's bow top (#0),
        // and the inner aperture corners/top/bottom (#78/#308/#13/#14).
        fun camUV(id: Int): Pair<Float, Float> = Pair(lm[id * 3], 1f - lm[id * 3 + 1])
        // Outer loop index 15 is landmark #0 (top centre Cupid's bow), index 0 is #61.
        val cupid = camUV(0)
        assertEquals(cupid.first, frame.sourceOuter[15 * 2], 1e-4f)
        assertEquals(cupid.second, frame.sourceOuter[15 * 2 + 1], 1e-4f)
        val rightCorner = camUV(61)
        assertEquals(rightCorner.first, frame.sourceOuter[0], 1e-4f)
        assertEquals(rightCorner.second, frame.sourceOuter[1], 1e-4f)
        val leftCorner = camUV(291)
        assertEquals(leftCorner.first, frame.sourceOuter[10 * 2], 1e-4f)
        assertEquals(leftCorner.second, frame.sourceOuter[10 * 2 + 1], 1e-4f)
        val innerBottom = camUV(14)
        assertEquals(innerBottom.first, frame.sourceInner[5 * 2], 1e-4f)
        assertEquals(innerBottom.second, frame.sourceInner[5 * 2 + 1], 1e-4f)
        val innerTop = camUV(13)
        assertEquals(innerTop.first, frame.sourceInner[15 * 2], 1e-4f)
        assertEquals(innerTop.second, frame.sourceInner[15 * 2 + 1], 1e-4f)

        val outerSpanBase = eyeVerticalSpan(frame.sourceOuter, 20)
        val innerSpanBase = eyeVerticalSpan(frame.sourceInner, 20)
        val cornerCamV = frame.sourceOuter[1]

        // Jaw opening: lower lip outer + inner lower landmarks move down in view (camera V down).
        val jawLm = lm.clone()
        for (i in 1..9) {
            jawLm[FaceRegions.LIPS_OUTER[i] * 3 + 1] += 0.06f
            jawLm[FaceRegions.MOUTH_INNER[i] * 3 + 1] += 0.06f
        }
        val jaw = base.copy(landmarks = jawLm)
        assertTrue(FacialTransferContour.computeInto(frame, plan, jaw, "mouth", jawLm, false))
        assertTrue("jaw open expands outer mouth contour",
            eyeVerticalSpan(frame.sourceOuter, 20) > outerSpanBase + 0.03f)
        assertTrue("jaw open expands inner aperture (teeth/mouth visibility)",
            eyeVerticalSpan(frame.sourceInner, 20) > innerSpanBase + 0.02f)

        // Smile: corners move up (view y decreases -> camera V increases).
        val smileLm = lm.clone()
        for (id in listOf(61, 291, 78, 308)) smileLm[id * 3 + 1] -= 0.03f
        val smile = base.copy(landmarks = smileLm)
        assertTrue(FacialTransferContour.computeInto(frame, plan, smile, "mouth", smileLm, false))
        assertTrue("smile lifts outer corner", frame.sourceOuter[1] > cornerCamV + 0.02f)

        // Pout: corners move inward horizontally; destination artwork stays fixed.
        val poutLm = lm.clone()
        poutLm[61 * 3] -= 0.03f
        poutLm[291 * 3] += 0.03f
        val pout = base.copy(landmarks = poutLm)
        assertTrue(FacialTransferContour.computeInto(frame, plan, pout, "mouth", poutLm, false))
        assertTrue("pout narrows right corner inward", frame.sourceOuter[0] < rightCorner.first - 0.02f)
        assertTrue("pout narrows left corner inward", frame.sourceOuter[10 * 2] > leftCorner.first + 0.02f)
        assertEquals(planOuterBefore.toList(), plan.outer.toList())
        assertEquals(planInnerBefore.toList(), plan.inner!!.toList())
    }

    @Test
    fun contourMappingFollowsMirrorAndCaptureScreenConventions() {
        val plan = eyePlan()
        val frame = FacialTransferContourFrame()
        val crop = 0.75f
        val view = 9f / 16f
        val front = FacePoseAdapter.computeManualFillCenterImageToViewTransform(crop, view, true)
        // Source landmarks placed asymmetrically so all axes are observable.
        val lm = baseLandmarks()
        val loop = FaceRegions.LEFT_EYE_CONTOUR
        for (i in loop.indices) {
            lm[loop[i] * 3] = 0.30f + (i % 4) * 0.03f
            lm[loop[i] * 3 + 1] = 0.40f + (i / 4) * 0.02f
        }
        val frontState = FaceState.EMPTY.landmarkState(lm, transform = front, isFrontCamera = true)
        assertTrue(FacialTransferFrame.isViewMirroredInX(frontState))

        val pt = FloatArray(2)
        FacePoseAdapter.mapLandmarkToViewWithPoseDelta(
            lm[loop[0] * 3], lm[loop[0] * 3 + 1], lm[loop[0] * 3 + 2],
            frontState, 1f, 1f, pt
        )
        val rawX = pt[0]
        val rawY = pt[1]
        // Average view U of the contour is the pivot for sprite mirroring.
        var avgU = 0f
        val tmp = FloatArray(2)
        for (id in loop) {
            FacePoseAdapter.mapLandmarkToViewWithPoseDelta(
                lm[id * 3], lm[id * 3 + 1], lm[id * 3 + 2], frontState, 1f, 1f, tmp
            )
            avgU += tmp[0]
        }
        avgU /= loop.size

        // Ordinary anchored sprite under front mirror: source contour reflects about its centre.
        assertTrue(FacialTransferContour.computeInto(frame, plan, frontState, "left_eye", lm, false))
        assertEquals(2f * avgU - rawX, frame.sourceOuter[0], 1e-4f)
        assertEquals(1f - rawY, frame.sourceOuter[1], 1e-4f)

        // Capture-screen fixed canvas: screen axes match camera axes (no mirror reflection).
        assertTrue(FacialTransferContour.computeInto(frame, plan, frontState, "left_eye", lm, true))
        assertEquals(rawX, frame.sourceOuter[0], 1e-4f)
        assertEquals(1f - rawY, frame.sourceOuter[1], 1e-4f)

        // Fixed canvas in a non-mirrored view remaps correspondence by half-turn reversal.
        val rearState = FaceState.EMPTY.landmarkState(lm, transform = identity9(), isFrontCamera = false)
        assertFalse(FacialTransferFrame.isViewMirroredInX(rearState))
        assertTrue(FacialTransferContour.computeInto(frame, plan, rearState, "right_eye", lm, true))
        val expectLoop = FaceRegions.RIGHT_EYE_CONTOUR
        // dest index 0 -> source loop index 8; dest index 8 -> source index 0.
        fun rawCamUV(id: Int): Pair<Float, Float> = Pair(lm[id * 3], 1f - lm[id * 3 + 1])
        val src8 = rawCamUV(expectLoop[8])
        val src0 = rawCamUV(expectLoop[0])
        assertEquals(src8.first, frame.sourceOuter[0], 1e-4f)
        assertEquals(src0.first, frame.sourceOuter[8 * 2], 1e-4f)
        // Tracking loss (no landmarks) -> no contour (authored fallback).
        assertFalse(
            FacialTransferContour.computeInto(
                frame, plan, rearState.copy(landmarks = null), "right_eye", null, true
            )
        )
    }

    @Test
    fun contourTransferIsPerFaceAndFallsBackOnTierDisableOrTrackingLoss() {
        val effect = Compiler.compile(createContourManifest(withTierC = true), File(assetsRoot, "filters/ref_sticker_2d"))
        val runtime0 = effect.newRuntimeInstance()
        val runtime1 = effect.newRuntimeInstance()
        val state0 = eyeState(cx = 0.32f, cy = 0.45f, faceIndex = 0)
        val state1 = eyeState(cx = 0.68f, cy = 0.45f, faceIndex = 1)
        val eval0 = SceneEvaluator()
        val eval1 = SceneEvaluator()
        eval0.evaluate(runtime0, state0, runtime0.propertySlots)
        eval1.evaluate(runtime1, state1, runtime1.propertySlots)
        val graph = RenderGraph()

        graph.render(
            effect = runtime0, faceState = state0, evaluator = eval0,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78,
            tierConfig = TierPolicy.resolveEffectiveTier(runtime0, PerformanceGovernor.Tier.A),
            additionalInstances = listOf(FaceRenderInstance(runtime1, state1, eval1))
        )
        assertEquals(listOf(0, 1), graph.lastContourTransferFaceIndices)
        val src0 = graph.lastContourTransferSourceFor(0)!!
        val src1 = graph.lastContourTransferSourceFor(1)!!
        assertTrue("two faces keep independent contours", src1[0] - src0[0] > 0.2f)
        assertTrue(graph.lastContourTransferInnerFor(0) == null)
        assertTrue("contour mode does not populate the legacy frame table", graph.lastCharacterTransferFaceIndices.isEmpty())

        // Tier C disablePasses -> no contour resolved (authored fallback).
        graph.render(
            effect = runtime0, faceState = state0, evaluator = eval0,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78,
            tierConfig = TierPolicy.resolveEffectiveTier(runtime0, PerformanceGovernor.Tier.C),
            additionalInstances = listOf(FaceRenderInstance(runtime1, state1, eval1))
        )
        assertTrue(graph.lastContourTransferFaceIndices.isEmpty())
        assertFalse(graph.sprites.lastTransferActive)

        // Re-enable Tier A -> contour resolves again.
        graph.render(
            effect = runtime0, faceState = state0, evaluator = eval0,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78,
            tierConfig = TierPolicy.resolveEffectiveTier(runtime0, PerformanceGovernor.Tier.A)
        )
        assertEquals(listOf(0), graph.lastContourTransferFaceIndices)

        // Tracking loss -> authored fallback, no transfer active.
        graph.render(
            effect = runtime0, faceState = state0.copy(landmarks = null), evaluator = eval0,
            viewportWidth = 64, viewportHeight = 64, cameraColorTextureId = 78,
            tierConfig = TierPolicy.resolveEffectiveTier(runtime0, PerformanceGovernor.Tier.A)
        )
        assertTrue(graph.lastContourTransferFaceIndices.isEmpty())
        assertFalse(graph.sprites.lastTransferActive)
    }

    @Test
    fun contourTemporalStabilitySmoothsJitterDeterministically() {
        val plan = eyePlan()
        val frame = FacialTransferContourFrame()
        val masks = com.example.engine.render.RegionMaskPass()
        val base = eyeState(cx = 0.4f, cy = 0.45f)
        var prevX = 0f
        var prevY = 0f
        var maxStep = 0f
        var seed = 12345L
        for (step in 0 until 12) {
            seed = (seed * 6364136223846793005L + 1442695040888963407L)
            val jitter = ((seed ushr 33) % 100L) / 10000f // ±0.01 view units
            val lm = base.landmarks!!.clone()
            for (i in 0 until 478) {
                lm[i * 3] += jitter
                lm[i * 3 + 1] -= jitter * 0.5f
            }
            val ts = 100_000_000L + step * 16_000_000L
            val state = base.copy(
                landmarks = lm,
                timestampNs = ts,
                poseTimestampNs = ts
            )
            val smoothed = masks.smoothedLandmarksFor(state)!!
            assertTrue(FacialTransferContour.computeInto(frame, plan, state, "left_eye", smoothed, false))
            val cx = frame.srcCenterU
            val cy = frame.srcCenterV
            if (step > 0) {
                val d = kotlin.math.hypot((cx - prevX).toDouble(), (cy - prevY).toDouble()).toFloat()
                if (d > maxStep) maxStep = d
            }
            prevX = cx; prevY = cy
        }
        assertTrue("smoothed contour must not jump under small jitter (max step $maxStep)", maxStep < 0.05f)
        // Deterministic repeat of the exact same state/timestamp.
        val repeatState = base.copy(timestampNs = 100_000_000L, poseTimestampNs = 100_000_000L)
        val masks2 = com.example.engine.render.RegionMaskPass()
        val smoothed2 = masks2.smoothedLandmarksFor(repeatState)!!
        assertTrue(FacialTransferContour.computeInto(frame, plan, repeatState, "left_eye", smoothed2, false))
        val a = frame.sourceOuter.copyOf()
        val masks3 = com.example.engine.render.RegionMaskPass()
        val smoothed3 = masks3.smoothedLandmarksFor(repeatState)!!
        assertTrue(FacialTransferContour.computeInto(frame, plan, repeatState, "left_eye", smoothed3, false))
        assertEquals(a.toList(), frame.sourceOuter.toList())
    }

    @Test
    fun spriteRendererForwardsContourUniformsAndPreservesLegacyMode() {
        val materials = MaterialRegistry()
        materials.init()
        assertTrue(materials.programUnlit != 0)
        val sprites = SpriteRenderer()
        sprites.init()
        val plan = eyePlan()
        val frame = FacialTransferContourFrame()
        val state = eyeState(cx = 0.35f)
        assertTrue(FacialTransferContour.computeInto(frame, plan, state, "left_eye", state.landmarks, false))
        val node = com.example.engine.scene.CompiledNode(
            index = 0, id = "char", parentIndex = -1, tags = emptyList(), type = "sprite",
            anchor = "head_center", basePosition = floatArrayOf(0f, 0f, 0f),
            baseRotation = floatArrayOf(0f, 0f, 0f, 1f), baseScale = floatArrayOf(1f, 1f, 1f),
            rotationFollow = "full", materialId = null, baseVisible = true, baseOpacity = 1f,
            renderOrder = 0
        )
        sprites.render(
            node = node, mvpMatrix = identity16(), textureId = 0, opacity = 1f,
            program = materials.programUnlit, cameraTextureId = 78,
            transferStrength = 0.8f, transferFeather = 0.2f, transferContour = frame
        )
        var rec = SoftwareGl.elementDrawRecords.last()
        assertEquals(1f, rec.uniforms["uHasTransfer"]!![0])
        assertEquals(1f, rec.uniforms["uHasCameraTexture"]!![0])
        assertEquals("contour mode flag", 1f, rec.uniforms["uTransferMode"]!![0])
        assertEquals(16f, rec.uniforms["uTransferContourCount"]!![0])
        assertEquals(0f, rec.uniforms["uTransferInnerCount"]!![0])
        assertEquals(0.8f, rec.uniforms["uTransferStrength"]!![0], 1e-6f)
        assertEquals(plan.colorMatch, rec.uniforms["uTransferColorMatch"]!![0], 1e-6f)
        assertEquals(plan.scale, rec.uniforms["uTransferDestScale"]!![0], 1e-6f)
        assertEquals(plan.centerU, rec.uniforms["uTransferDestCenter"]!![0], 1e-4f)
        assertEquals(plan.centerV, rec.uniforms["uTransferDestCenter"]!![1], 1e-4f)
        val destArr = rec.uniforms["uTransferDestContour[0]"]!!
        assertEquals(plan.outer.size, destArr.size)
        assertEquals(plan.outer[0], destArr[0], 1e-6f)
        assertEquals(plan.outer[3], destArr[3], 1e-6f)
        val srcArr = rec.uniforms["uTransferSrcContour[0]"]!!
        assertEquals(frame.sourceOuter[0], srcArr[0], 1e-6f)
        assertEquals(78, rec.boundTextures[5])

        // Legacy W4.0–W4.5 frame mode remains available and clears contour mode.
        val legacyFrame = floatArrayOf(0.4f, 0.6f, 0.08f, -0.05f)
        sprites.render(
            node = node, mvpMatrix = identity16(), textureId = 0, opacity = 1f,
            program = materials.programUnlit, cameraTextureId = 78,
            transferFrame = legacyFrame, transferStrength = 0.7f, transferFeather = 0.2f
        )
        rec = SoftwareGl.elementDrawRecords.last()
        assertEquals(1f, rec.uniforms["uHasTransfer"]!![0])
        assertEquals("legacy frame mode flag", 0f, rec.uniforms["uTransferMode"]!![0])
        assertEquals(legacyFrame.toList(), rec.uniforms["uTransferFrame"]!!.toList())
        assertEquals(78, rec.boundTextures[5])
    }
}
