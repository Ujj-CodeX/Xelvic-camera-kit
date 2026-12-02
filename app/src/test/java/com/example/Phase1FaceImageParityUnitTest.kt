package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.opengl.GLES30
import android.opengl.Matrix
import androidx.test.core.app.ApplicationProvider
import com.example.engine.photo.OffscreenRenderer
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.SpriteRenderer
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.CompiledNode
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Phase 1 — "2D Face Image parity" (Geometry & Head Binding audit, Section 06).
 *
 * Covers every control the audit lists for the 2D Face Image:
 *  - Align to Camera (full / Y-axis billboard), including anchor tracking under yaw/pitch/roll;
 *  - Stretch Mode (stretch / fit / contain / cover / tile);
 *  - Pivot Presets vs the numeric pivot escape hatch;
 *  - Flip H/V;
 *  - Overlay and SoftLight blends on the GL mapping, in the pure CPU equations, and end-to-end
 *    through [OffscreenRenderer.renderCpuFallback];
 *  - Arbitrary local rotation from `transform.rotation`;
 *  - the compiler/validator contract and the dedicated reference package.
 *
 * The suite is JVM/Robolectric: GL calls are stubbed, so these tests prove contracts and math, not
 * on-device rendering. Device capture remains a release gate (audit Section 07).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase1FaceImageParityUnitTest {

    private lateinit var context: Context
    private lateinit var assetsRoot: File

    private val referencePackageId = "ref_face_image_parity"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        assetsRoot = listOf(
            File("src/main/assets"),
            File("app/src/main/assets"),
            File("../app/src/main/assets")
        ).firstOrNull { it.exists() }
            ?: throw IllegalStateException("Could not locate assets directory")
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Align to Camera (billboard)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testFullBillboardStaysScreenFacingAndTracksAnchorUnderYawPitchRoll() {
        val dir = tempDir("billboard_full")
        val effect = Compiler.compile(billboardManifest("full", anchor = "test_anchor"), dir)
        val nodeIndex = effect.nodes.indexOfFirst { it.id == "sticker" }

        val poses = listOf(
            pose(rotYDeg = 0f, rotXDeg = 0f, rotZDeg = 0f),
            pose(rotYDeg = 40f, rotXDeg = 0f, rotZDeg = 0f),
            pose(rotYDeg = -40f, rotXDeg = 30f, rotZDeg = 0f),
            pose(rotYDeg = 25f, rotXDeg = -30f, rotZDeg = 180f),
            pose(rotYDeg = 0f, rotXDeg = 0f, rotZDeg = -90f)
        )

        val fw = 0.14f
        // Custom anchor offset from the manifest below.
        val anchorLocal = floatArrayOf(0.30f, 0.20f, -0.10f)
        val localX = FacePoseAdapter.faceLocalXToPoseMeters(anchorLocal[0], fw)
        val localY = anchorLocal[1] * fw
        val localZ = anchorLocal[2] * fw

        for (m in poses) {
            val evaluator = SceneEvaluator()
            val faceState = faceState(m, fw)
            evaluator.evaluate(effect, faceState, effect.propertySlots)
            val o = nodeIndex * 16

            // Anchor in camera space is M * anchor, not poseTranslation + anchor.
            val expectedX = m[0] * localX + m[4] * localY + m[8] * localZ + m[12]
            val expectedY = m[1] * localX + m[5] * localY + m[9] * localZ + m[13]
            val expectedZ = m[2] * localX + m[6] * localY + m[10] * localZ + m[14]
            assertEquals("Billboard anchor X drifted", expectedX, evaluator.worldMatrices[o + 12], 1e-4f)
            assertEquals("Billboard anchor Y drifted", expectedY, evaluator.worldMatrices[o + 13], 1e-4f)
            assertEquals("Billboard anchor Z drifted", expectedZ, evaluator.worldMatrices[o + 14], 1e-4f)

            // The quad's basis is camera-aligned: head yaw/pitch/roll must not rotate it.
            assertDirection(Triple(1f, 0f, 0f), evaluator.worldMatrices, o)
            assertDirection(Triple(0f, 1f, 0f), evaluator.worldMatrices, o + 4)
            assertDirection(Triple(0f, 0f, 1f), evaluator.worldMatrices, o + 8)
        }
    }

    @Test
    fun testYAxisBillboardKeepsOnlyYawAndNeverProducesNaN() {
        val dir = tempDir("billboard_y")
        val effect = Compiler.compile(billboardManifest("yAxis", anchor = "test_anchor"), dir)
        val nodeIndex = effect.nodes.indexOfFirst { it.id == "sticker" }
        val fw = 0.14f
        val anchorLocal = floatArrayOf(0.30f, 0.20f, -0.10f)
        val localX = FacePoseAdapter.faceLocalXToPoseMeters(anchorLocal[0], fw)
        val localY = anchorLocal[1] * fw
        val localZ = anchorLocal[2] * fw

        for (m in listOf(
            pose(rotYDeg = 40f, rotXDeg = 0f, rotZDeg = 0f),
            pose(rotYDeg = -40f, rotXDeg = 30f, rotZDeg = 120f),
            // Pitch ±90° is the gimbal-lock stress case: forward ±Z is vertical.
            pose(rotYDeg = 15f, rotXDeg = 90f, rotZDeg = 0f),
            pose(rotYDeg = -20f, rotXDeg = -90f, rotZDeg = 45f)
        )) {
            val evaluator = SceneEvaluator()
            evaluator.evaluate(effect, faceState(m, fw), effect.propertySlots)
            val o = nodeIndex * 16

            val expectedX = m[0] * localX + m[4] * localY + m[8] * localZ + m[12]
            val expectedY = m[1] * localX + m[5] * localY + m[9] * localZ + m[13]
            val expectedZ = m[2] * localX + m[6] * localY + m[10] * localZ + m[14]
            assertEquals(expectedX, evaluator.worldMatrices[o + 12], 1e-4f)
            assertEquals(expectedY, evaluator.worldMatrices[o + 13], 1e-4f)
            assertEquals(expectedZ, evaluator.worldMatrices[o + 14], 1e-4f)

            for (k in o until o + 16) {
                assertTrue("Y-axis billboard produced a non-finite matrix element at $k", evaluator.worldMatrices[k].isFinite())
            }

            // Yaw is derived from the pose forward (+Z) column; the billboard basis must match it.
            val yaw = atan2(m[8], m[10])
            assertDirection(Triple(cos(yaw).toFloat(), 0f, -sin(yaw).toFloat()), evaluator.worldMatrices, o)
            assertDirection(Triple(0f, 1f, 0f), evaluator.worldMatrices, o + 4)
            assertDirection(Triple(sin(yaw).toFloat(), 0f, cos(yaw).toFloat()), evaluator.worldMatrices, o + 8)
        }
    }

    @Test
    fun testBillboardWithLocalRotationStillFacesCameraButKeepsScreenRoll() {
        val dir = tempDir("billboard_local_rot")
        val manifest = billboardManifest("full", anchor = "test_anchor")
        // Add a local 30° roll to the single sprite node.
        manifest.getJSONArray("nodes").getJSONObject(0)
            .getJSONObject("transform").put("rotation", 30)
        val effect = Compiler.compile(manifest, dir)
        val nodeIndex = effect.nodes.indexOfFirst { it.id == "sticker" }

        // Head roll must not reach the quad; only the local rotation does.
        val evaluator = SceneEvaluator()
        evaluator.evaluate(
            effect,
            faceState(pose(rotYDeg = 30f, rotXDeg = 0f, rotZDeg = 80f), 0.14f),
            effect.propertySlots
        )
        val o = nodeIndex * 16
        val c = cos(Math.toRadians(30.0)).toFloat()
        val s = sin(Math.toRadians(30.0)).toFloat()
        assertDirection(Triple(c, s, 0f), evaluator.worldMatrices, o)
        assertDirection(Triple(-s, c, 0f), evaluator.worldMatrices, o + 4)
        assertDirection(Triple(0f, 0f, 1f), evaluator.worldMatrices, o + 8)
    }

    @Test
    fun testBillboardKeepsNonCentrePivotOffsetInScreenSpace() {
        val dir = tempDir("billboard_pivot")
        val centerEffect = Compiler.compile(billboardManifest("full", anchor = "test_anchor"), dir)

        val pivotJson = billboardManifest("full", anchor = "test_anchor")
        pivotJson.getJSONArray("nodes").getJSONObject(0).put("pivotPreset", "bottom_right")
        val pivotEffect = Compiler.compile(pivotJson, dir)

        val fs = faceState(pose(0f, 0f, 0f), 0.14f)
        val evCenter = SceneEvaluator().also { it.evaluate(centerEffect, fs, centerEffect.propertySlots) }
        val evPivot = SceneEvaluator().also { it.evaluate(pivotEffect, fs, pivotEffect.propertySlots) }
        val oCenter = centerEffect.nodes.indexOfFirst { it.id == "sticker" } * 16
        val oPivot = pivotEffect.nodes.indexOfFirst { it.id == "sticker" } * 16

        // bottom_right = (1, 0) => pivot offset (-0.5·sx, +0.5·sy) in the screen-facing basis.
        val halfExtent = 0.5f * (0.4f * 0.14f)
        assertEquals(
            "Billboard must add the non-centre pivot offset on X",
            evCenter.worldMatrices[oCenter + 12] - halfExtent,
            evPivot.worldMatrices[oPivot + 12],
            1e-4f
        )
        assertEquals(
            "Billboard must add the non-centre pivot offset on Y",
            evCenter.worldMatrices[oCenter + 13] + halfExtent,
            evPivot.worldMatrices[oPivot + 13],
            1e-4f
        )
        assertEquals(evCenter.worldMatrices[oCenter + 14], evPivot.worldMatrices[oPivot + 14], 1e-4f)
        assertDirection(Triple(1f, 0f, 0f), evPivot.worldMatrices, oPivot)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Stretch modes
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testStretchModesUseTextureAspect() {
        // 2:1 texture in a 1:1 box.
        val stretch = SpriteRenderer.computeSpriteLayout("stretch", 1f, 1f, 200, 100)
        assertEquals(1f, stretch.sizeScaleX, 1e-6f)
        assertEquals(1f, stretch.sizeScaleY, 1e-6f)
        assertEquals(0f, stretch.u0, 1e-6f)
        assertEquals(1f, stretch.uScale, 1e-6f)

        // fit/contain: height-limited, uniform shrink; full UV window.
        for (mode in listOf("fit", "contain")) {
            val fit = SpriteRenderer.computeSpriteLayout(mode, 1f, 1f, 200, 100)
            assertEquals("$mode must shrink Y only", 1f, fit.sizeScaleX, 1e-6f)
            assertEquals("$mode must shrink Y only", 0.5f, fit.sizeScaleY, 1e-6f)
            assertEquals(0f, fit.u0, 1e-6f)
            assertEquals(1f, fit.uScale, 1e-6f)
            assertEquals(1f, fit.vScale, 1e-6f)
        }

        // cover: keep the declared box, crop U symmetrically. Scaling the geometry as well would
        // stretch the crop (this was the pre-Phase-1 double correction).
        val cover = SpriteRenderer.computeSpriteLayout("cover", 1f, 1f, 200, 100)
        assertEquals("cover must not rescale the box X", 1f, cover.sizeScaleX, 1e-6f)
        assertEquals("cover must not rescale the box Y", 1f, cover.sizeScaleY, 1e-6f)
        assertEquals(0.5f, cover.uScale, 1e-6f)
        assertEquals(0.25f, cover.u0, 1e-6f)
        assertEquals(1f, cover.vScale, 1e-6f)

        // A tall texture (1:2) in a wide box crops V instead. Visible fraction = A_t / A_b = 0.25.
        val coverTall = SpriteRenderer.computeSpriteLayout("cover", 2f, 1f, 100, 200)
        assertEquals(1f, coverTall.sizeScaleX, 1e-6f)
        assertEquals(1f, coverTall.sizeScaleY, 1e-6f)
        assertEquals(0.25f, coverTall.vScale, 1e-6f)
        assertEquals(0.375f, coverTall.v0, 1e-6f)

        // tile: one tile tall, repeated horizontally. A 1:2 texture in a 1:1 box repeats twice.
        val tile = SpriteRenderer.computeSpriteLayout("tile", 1f, 1f, 100, 200)
        assertEquals(1f, tile.sizeScaleX, 1e-6f)
        assertEquals(1f, tile.sizeScaleY, 1e-6f)
        assertEquals(2f, tile.uScale, 1e-6f)
        assertEquals(0f, tile.u0, 1e-6f)
    }

    @Test
    fun testFlipMirrorsTheUvWindowWithoutChangingGeometry() {
        val flipH = SpriteRenderer.computeSpriteLayout("stretch", 1f, 1f, 100, 100, flipH = true)
        assertEquals(1f, flipH.sizeScaleX, 1e-6f)
        assertEquals(1f, flipH.u0, 1e-6f)
        assertEquals(-1f, flipH.uScale, 1e-6f)
        assertEquals(1f, flipH.vScale, 1e-6f)

        val flipV = SpriteRenderer.computeSpriteLayout("stretch", 1f, 1f, 100, 100, flipV = true)
        assertEquals(1f, flipV.v0, 1e-6f)
        assertEquals(-1f, flipV.vScale, 1e-6f)
        assertEquals(1f, flipV.uScale, 1e-6f)

        // Flip composes with a crop: the mirrored window still spans exactly the crop.
        val coverFlip = SpriteRenderer.computeSpriteLayout("cover", 1f, 1f, 200, 100, flipH = true)
        assertEquals(0.75f, coverFlip.u0, 1e-6f)
        assertEquals(-0.5f, coverFlip.uScale, 1e-6f)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Pivot presets vs the numeric pivot
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testPivotPresetsMapToTheirNumericPivot() {
        val expected = mapOf(
            "top_left" to floatArrayOf(0f, 1f),
            "top_center" to floatArrayOf(0.5f, 1f),
            "top_right" to floatArrayOf(1f, 1f),
            "center_left" to floatArrayOf(0f, 0.5f),
            "center" to floatArrayOf(0.5f, 0.5f),
            "center_right" to floatArrayOf(1f, 0.5f),
            "bottom_left" to floatArrayOf(0f, 0f),
            "bottom_center" to floatArrayOf(0.5f, 0f),
            "bottom_right" to floatArrayOf(1f, 0f)
        )
        for ((name, pivot) in expected) {
            val resolved = CompiledNode.pivotForPreset(name)
            assertNotNull("Preset '$name' must resolve", resolved)
            val r = resolved!!
            assertEquals(pivot[0], r[0], 1e-6f)
            assertEquals(pivot[1], r[1], 1e-6f)
            // Case / separator-insensitive aliases.
            assertEquals(pivot[0], CompiledNode.pivotForPreset(name.replace('_', '-').uppercase())!![0], 1e-6f)
        }
        assertEquals(0.5f, CompiledNode.pivotForPreset("middle")!![0], 1e-6f)
        assertEquals(0f, CompiledNode.pivotForPreset("top-left")!![0], 1e-6f)
        assertEquals(1f, CompiledNode.pivotForPreset("top-left")!![1], 1e-6f)
    }

    @Test
    fun testPivotPresetEvaluatesIdenticallyToNumericPivot() {
        val dir = tempDir("pivot_equivalence")
        val preset = Compiler.compile(pivotManifest(pivotPreset = "top_left", pivot = null), dir)
        val numeric = Compiler.compile(pivotManifest(pivotPreset = null, pivot = floatArrayOf(0f, 1f)), dir)

        val presetNode = preset.nodes.first { it.type == "sprite" }
        val numericNode = numeric.nodes.first { it.type == "sprite" }
        assertEquals(0f, presetNode.spritePivot[0], 1e-6f)
        assertEquals(1f, presetNode.spritePivot[1], 1e-6f)
        assertEquals(numericNode.spritePivot[0], presetNode.spritePivot[0], 1e-6f)
        assertEquals(numericNode.spritePivot[1], presetNode.spritePivot[1], 1e-6f)

        val fs = faceState(pose(0f, 0f, 0f), 0.14f)
        val evA = SceneEvaluator().also { it.evaluate(preset, fs, preset.propertySlots) }
        val evB = SceneEvaluator().also { it.evaluate(numeric, fs, numeric.propertySlots) }
        for (k in 0 until 16) {
            assertEquals(
                "Preset and numeric pivot must produce the same world matrix",
                evB.worldMatrices[k],
                evA.worldMatrices[k],
                1e-5f
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Overlay / SoftLight blend
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testGlBlendMappingAndCpuEquationsMatch() {
        val overlay = SpriteRenderer.glBlendModeFor("overlay")
        assertTrue(overlay.enabled)
        assertEquals(GLES30.GL_SRC_COLOR, overlay.srcFactor)
        assertEquals(GLES30.GL_ONE_MINUS_SRC_ALPHA, overlay.dstFactor)

        val softLight = SpriteRenderer.glBlendModeFor("softLight")
        assertTrue(softLight.enabled)
        assertEquals(GLES30.GL_DST_COLOR, softLight.srcFactor)
        assertEquals(GLES30.GL_ONE, softLight.dstFactor)

        // overlay: out = (src * alpha)² + dst * (1 - alpha)
        assertEquals(0.25f, SpriteRenderer.blendOverlay(0.5f, 0.25f, 1f), 1e-6f)
        assertEquals(0.1875f, SpriteRenderer.blendOverlay(0.5f, 0.25f, 0.5f), 1e-6f)
        // softLight: out = dst * (1 + src * alpha)
        assertEquals(0.375f, SpriteRenderer.blendSoftLight(0.5f, 0.25f, 1f), 1e-6f)
        assertEquals(0.3125f, SpriteRenderer.blendSoftLight(0.5f, 0.25f, 0.5f), 1e-6f)
    }

    @Test
    fun testCpuFallbackAppliesOverlayAndSoftLightIdenticallyToTheGlApproximation() {
        val baseRgb = 100
        for ((blend, expected) in listOf(
            "overlay" to intArrayOf(
                Math.round(200f / 255f * (200f / 255f) * 255f),
                Math.round(50f / 255f * (50f / 255f) * 255f),
                Math.round(25f / 255f * (25f / 255f) * 255f)
            ),
            "softLight" to intArrayOf(
                Math.round(100f * (1f + 200f / 255f)),
                Math.round(100f * (1f + 50f / 255f)),
                Math.round(100f * (1f + 25f / 255f))
            )
        )) {
            val dir = tempDir("cpu_blend_$blend")
            val tex = File(dir, "assets/tex.png")
            writePng(tex, 4, 4) { _, _ -> Color.rgb(200, 50, 25) }
            val effect = Compiler.compile(
                spriteManifest(
                    id = "cpu_$blend",
                    materialBlend = blend,
                    stretchMode = null,
                    pivotPreset = null,
                    pivot = null,
                    nodeExtra = null
                ),
                dir
            )
            val fs = faceState(pose(0f, 0f, 0f), 0.14f)
            val evaluator = SceneEvaluator()
            evaluator.evaluate(effect, fs, effect.propertySlots)
            val base = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(baseRgb, baseRgb, baseRgb))
            }
            val out = OffscreenRenderer().renderCpuFallback(base, effect, fs, evaluator).bitmap
            val bounds = diffBounds(base, out)
            assertNotNull("$blend sprite must draw pixels", bounds)
            val b = bounds!!
            val px = out.getPixel((b.left + b.right) / 2, (b.top + b.bottom) / 2)
            assertColor("$blend CPU fallback", expected, intArrayOf(Color.red(px), Color.green(px), Color.blue(px)), 2)
            assertEquals("$blend must stay opaque over an opaque base", 255, Color.alpha(px))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Local rotation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testTransformRotationIsParsedAndComposedIntoTheLocalMatrix() {
        val dir = tempDir("local_rotation")

        // Scalar: degrees about Z.
        val scalar = Compiler.compile(rotationManifest("30"), dir)
        val q = scalar.nodes.first { it.type == "sprite" }.baseRotation
        assertQuaternion(floatArrayOf(0f, 0f, sin(Math.toRadians(15.0)).toFloat(), cos(Math.toRadians(15.0)).toFloat()), q)

        val evaluator = SceneEvaluator()
        val fs = faceState(pose(0f, 0f, 0f), 0.14f)
        evaluator.evaluate(scalar, fs, scalar.propertySlots)
        val o = scalar.nodes.indexOfFirst { it.type == "sprite" } * 16
        val c = cos(Math.toRadians(30.0)).toFloat()
        val s = sin(Math.toRadians(30.0)).toFloat()
        assertDirection(Triple(c, s, 0f), evaluator.worldMatrices, o)

        // Euler [x, y, z] degrees and a quaternion are both accepted.
        val euler = Compiler.compile(rotationManifest("[0, 0, 90]"), dir)
        assertQuaternion(floatArrayOf(0f, 0f, sin(Math.toRadians(45.0)).toFloat(), cos(Math.toRadians(45.0)).toFloat()),
            euler.nodes.first { it.type == "sprite" }.baseRotation)

        // The legacy object form uses the same Euler conversion: {x:0, y:0, z:90} is a Z rotation,
        // not a Y rotation (the Phase 1 draft mixed the qz*qy components).
        val eulerObject = Compiler.compile(rotationManifest("""{"x": 0, "y": 0, "z": 90}"""), dir)
        assertQuaternion(floatArrayOf(0f, 0f, sin(Math.toRadians(45.0)).toFloat(), cos(Math.toRadians(45.0)).toFloat()),
            eulerObject.nodes.first { it.type == "sprite" }.baseRotation)

        val quat = Compiler.compile(rotationManifest("[0, 0, 0.38268343, 0.92387953]"), dir)
        assertQuaternion(floatArrayOf(0f, 0f, 0.38268343f, 0.92387953f),
            quat.nodes.first { it.type == "sprite" }.baseRotation)
    }

    // ---------------------------------------------------------------------------------------------
    // 6. Compiler / validator contract + defaults
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testNewFieldsDefaultToHistoricalBehaviour() {
        val dir = tempDir("defaults")
        val effect = Compiler.compile(spriteManifest("defaults"), dir)
        val sprite = effect.nodes.first { it.type == "sprite" }
        assertEquals(CompiledNode.STRETCH_STRETCH, sprite.spriteStretch)
        assertFalse(sprite.spriteFlipH)
        assertFalse(sprite.spriteFlipV)
        assertEquals(CompiledNode.ALIGN_OFF, sprite.alignToCamera)
        assertQuaternion(floatArrayOf(0f, 0f, 0f, 1f), sprite.baseRotation)
    }

    @Test
    fun testUnknownPhase1ValuesFailClosedInValidatorAndCompiler() {
        val cases = listOf(
            Triple("stretchMode", "\"stretchMode\": \"squish\"", "squish"),
            Triple("pivotPreset", "\"pivotPreset\": \"middle_ish\"", "middle_ish"),
            Triple("alignToCamera", "\"alignToCamera\": \"sideways\"", "sideways")
        )
        val dir = tempDir("bad_values")
        for ((field, json, token) in cases) {
            val manifest = spriteManifest("bad_$field", nodeExtra = json)
            val validation = PackageValidator.validateManifest(manifest)
            assertFalse("$field value must fail validation", validation.isValid)
            assertTrue(
                "Validator error must name the bad value",
                validation.errorReason!!.contains(token)
            )
            try {
                Compiler.compile(manifest, dir)
                fail("$field value must fail compilation")
            } catch (e: IllegalArgumentException) {
                assertTrue("Compiler error must name the bad value", e.message!!.contains(token))
            }
        }
    }

    @Test
    fun testDocumentedAliasesCompile() {
        val dir = tempDir("aliases")
        assertEquals(
            CompiledNode.STRETCH_STRETCH,
            Compiler.compile(spriteManifest("fill_alias", nodeExtra = "\"stretchMode\": \"fill\""), dir)
                .nodes.first { it.type == "sprite" }.spriteStretch
        )
        assertEquals(
            CompiledNode.STRETCH_CONTAIN,
            Compiler.compile(spriteManifest("contain_alias", nodeExtra = "\"stretchMode\": \"contain\""), dir)
                .nodes.first { it.type == "sprite" }.spriteStretch
        )
        for ((raw, expected) in listOf(
            "true" to CompiledNode.ALIGN_FULL,
            "\"billboard\"" to CompiledNode.ALIGN_FULL,
            "\"yAxis\"" to CompiledNode.ALIGN_Y_AXIS,
            "\"cylinder\"" to CompiledNode.ALIGN_Y_AXIS,
            "false" to CompiledNode.ALIGN_OFF
        )) {
            val effect = Compiler.compile(
                spriteManifest("align_alias", nodeExtra = "\"alignToCamera\": $raw"),
                dir
            )
            assertEquals("alignToCamera $raw", expected, effect.nodes.first { it.type == "sprite" }.alignToCamera)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 7. Capability registry + reference package
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testOverlayAndSoftLightCapabilitiesAreReAdvertised() {
        val supported = CapabilityRegistry.getAllSupportedFeatures()
        for (feature in listOf("blend.overlay@1", "blend.softLight@1")) {
            assertTrue("$feature must be advertised after Phase 1", feature in supported)
            val (ok, missing) = CapabilityRegistry.negotiate(listOf(feature))
            assertTrue("$feature must negotiate", ok)
            assertTrue(missing.isEmpty())
        }
    }

    @Test
    fun testReferencePackageExercisesEveryPhase1Control() {
        val dir = File(assetsRoot, "filters/$referencePackageId")
        assertTrue("Reference package must exist at ${dir.absolutePath}", dir.isDirectory)

        val json = JSONObject(File(dir, "manifest.json").readText())
        val validation = PackageValidator.validateManifest(json)
        assertTrue("Reference package must validate: ${validation.errorReason}", validation.isValid)

        val effect = Compiler.compile(json, dir)
        assertEquals(referencePackageId, effect.packageId)

        val byId = effect.nodes.associateBy { it.id }
        val stretchFit = byId.getValue("stretch_fit")
        assertEquals(CompiledNode.STRETCH_FIT, stretchFit.spriteStretch)
        assertEquals(0.5f, stretchFit.spritePivot[0], 1e-6f)
        assertEquals(0.5f, stretchFit.spritePivot[1], 1e-6f)

        val stretchCover = byId.getValue("stretch_cover")
        assertEquals(CompiledNode.STRETCH_COVER, stretchCover.spriteStretch)
        assertEquals(0.5f, stretchCover.spritePivot[0], 1e-6f)
        assertEquals(0f, stretchCover.spritePivot[1], 1e-6f)

        assertEquals(CompiledNode.STRETCH_TILE, byId.getValue("stretch_tile").spriteStretch)

        val flipped = byId.getValue("flip_hv_rotated")
        assertTrue(flipped.spriteFlipH)
        assertTrue(flipped.spriteFlipV)
        // transform.rotation 15° about Z.
        assertQuaternion(
            floatArrayOf(0f, 0f, sin(Math.toRadians(7.5)).toFloat(), cos(Math.toRadians(7.5)).toFloat()),
            flipped.baseRotation
        )

        assertEquals(CompiledNode.ALIGN_FULL, byId.getValue("billboard_full").alignToCamera)
        assertEquals(CompiledNode.ALIGN_Y_AXIS, byId.getValue("billboard_y_axis").alignToCamera)

        assertEquals("overlay", effect.materials.getValue(byId.getValue("blend_overlay").materialId!!).blend)
        assertEquals("softLight", effect.materials.getValue(byId.getValue("blend_soft_light").materialId!!).blend)

        // Intrinsic texture dimensions are available at compile time (stretch modes need them).
        val asset = effect.assets.getValue("star")
        assertTrue("Reference texture dimensions must be readable", asset.width > 0 && asset.height > 0)
        assertEquals(asset.width.toFloat() / asset.height.toFloat(), asset.aspectRatio, 1e-6f)

        // Every required feature must negotiate.
        val features = json.getJSONObject("requires").getJSONArray("features")
        val required = ArrayList<String>()
        for (i in 0 until features.length()) required.add(features.getString(i))
        val (ok, missing) = CapabilityRegistry.negotiate(required)
        assertTrue("Reference package requires unsupported features: $missing", ok)
    }

    @Test
    fun testReferencePackageRendersEveryNodeInTheCpuStillPath() {
        val dir = File(assetsRoot, "filters/$referencePackageId")
        val effect = Compiler.compile(JSONObject(File(dir, "manifest.json").readText()), dir)
        val fs = faceState(pose(0f, 0f, 0f), 0.14f)
        val evaluator = SceneEvaluator()
        evaluator.evaluate(effect, fs, effect.propertySlots)
        val base = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(100, 100, 100))
        }
        val result = OffscreenRenderer().renderCpuFallback(base, effect, fs, evaluator)
        val spriteCount = effect.nodes.count { it.type == "sprite" }
        assertTrue(
            "Every sprite in the reference package must render in the CPU still path " +
                "(expected $spriteCount, got ${result.renderedNodeCount})",
            result.renderedNodeCount >= spriteCount
        )
        assertNotNull(
            "The still path must modify pixels for the reference package",
            diffBounds(base, result.bitmap)
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 8. CPU fallback size/pivot/flip parity
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testCpuFallbackFitAndCoverMatchTheDeclaredBoxAspect() {
        // 2:1 texture, square declared box.
        val fitBounds = renderCpuSprite(
            dirName = "cpu_fit",
            textureWidth = 2,
            textureHeight = 1,
            pixel = { _, _ -> Color.rgb(200, 60, 40) },
            nodeExtra = "\"stretchMode\": \"fit\""
        )
        val coverBounds = renderCpuSprite(
            dirName = "cpu_cover",
            textureWidth = 2,
            textureHeight = 1,
            pixel = { _, _ -> Color.rgb(200, 60, 40) },
            nodeExtra = "\"stretchMode\": \"cover\""
        )
        // fit shrinks Y so the drawn quad is 2:1; cover keeps the square box.
        assertEquals(2f, (fitBounds.width().toFloat() / fitBounds.height().toFloat()), 0.15f)
        assertEquals(1f, (coverBounds.width().toFloat() / coverBounds.height().toFloat()), 0.15f)
        // Cover must not overflow the declared square box the way a double-corrected implementation does.
        assertTrue("cover width ${coverBounds.width()} must not exceed fit width ${fitBounds.width()} by more than 10%",
            coverBounds.width() <= fitBounds.width() * 1.10f)
    }

    @Test
    fun testCpuFallbackPivotPresetPlacesTheAnchorAtTheNamedCorner() {
        val center = renderCpuSprite(
            dirName = "cpu_pivot_center",
            textureWidth = 2,
            textureHeight = 2,
            pixel = { _, _ -> Color.rgb(220, 40, 40) },
            nodeExtra = "\"pivotPreset\": \"center\""
        )
        val topLeft = renderCpuSprite(
            dirName = "cpu_pivot_tl",
            textureWidth = 2,
            textureHeight = 2,
            pixel = { _, _ -> Color.rgb(220, 40, 40) },
            nodeExtra = "\"pivotPreset\": \"top_left\""
        )

        // The anchor projects to the screen centre for this pose.
        val anchorX = 120f
        val anchorY = 120f

        assertTrue("centre pivot must straddle the anchor on X", center.left < anchorX - 4 && center.right > anchorX + 4)
        assertTrue("centre pivot must straddle the anchor on Y", center.top < anchorY - 4 && center.bottom > anchorY + 4)

        // top_left: the quad extends right and down from the anchor (rear camera: no X mirror).
        assertTrue("top_left pivot must start at the anchor X (was ${topLeft.left})", abs(topLeft.left - anchorX) <= 3f)
        assertTrue("top_left pivot must start at the anchor Y (was ${topLeft.top})", abs(topLeft.top - anchorY) <= 3f)
        assertTrue(topLeft.right > anchorX + 8f)
        assertTrue(topLeft.bottom > anchorY + 8f)
    }

    @Test
    fun testCpuFallbackFlipMirrorsTheTexture() {
        // 2x1 texture: left column red, right column blue.
        val pixel = { x: Int, _: Int -> if (x == 0) Color.RED else Color.BLUE }

        // Baseline (no flip): capture the output before rendering the flipped version.
        val noFlipDir = tempDir("cpu_flip_off")
        writePng(File(noFlipDir, "assets/tex.png"), 2, 1, pixel)
        val noFlipEffect = Compiler.compile(spriteManifest("cpu_flip_off"), noFlipDir)
        val fs = faceState(pose(0f, 0f, 0f), 0.14f)
        val noFlipOut = renderCpu(noFlipEffect, fs)
        val baseForFlip = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(100, 100, 100))
        }
        val noFlipBounds = diffBounds(baseForFlip, noFlipOut)
            ?: throw AssertionError("Unflipped sprite must draw pixels")

        // Flipped render at the same anchor/size.
        val flipDir = tempDir("cpu_flip_on")
        writePng(File(flipDir, "assets/tex.png"), 2, 1, pixel)
        val flipEffect = Compiler.compile(spriteManifest("cpu_flip_on", nodeExtra = "\"flipH\": true"), flipDir)
        val flipOut = renderCpu(flipEffect, fs)
        val flipBounds = diffBounds(baseForFlip, flipOut)
            ?: throw AssertionError("Flipped sprite must draw pixels")

        // Flip changes UVs, not geometry (allow one pixel for edge anti-aliasing).
        assertTrue("Flip X bounds: ${noFlipBounds} vs ${flipBounds}", abs(noFlipBounds.left - flipBounds.left) <= 1)
        assertTrue("Flip X bounds: ${noFlipBounds} vs ${flipBounds}", abs(noFlipBounds.right - flipBounds.right) <= 1)
        assertTrue("Flip Y bounds: ${noFlipBounds} vs ${flipBounds}", abs(noFlipBounds.top - flipBounds.top) <= 1)
        assertTrue("Flip Y bounds: ${noFlipBounds} vs ${flipBounds}", abs(noFlipBounds.bottom - flipBounds.bottom) <= 1)

        val midY = (noFlipBounds.top + noFlipBounds.bottom) / 2
        val leftX = noFlipBounds.left + maxOf(2, noFlipBounds.width() / 8)
        val rightX = noFlipBounds.right - maxOf(2, noFlipBounds.width() / 8)

        val normalLeft = noFlipOut.getPixel(leftX, midY)
        val normalRight = noFlipOut.getPixel(rightX, midY)
        assertTrue("Unflipped left side must be red (was ${Integer.toHexString(normalLeft)})",
            Color.red(normalLeft) > 180 && Color.blue(normalLeft) < 80)
        assertTrue("Unflipped right side must be blue (was ${Integer.toHexString(normalRight)})",
            Color.blue(normalRight) > 180 && Color.red(normalRight) < 80)

        val flipLeft = flipOut.getPixel(leftX, midY)
        val flipRight = flipOut.getPixel(rightX, midY)
        assertTrue("Flipped left side must be blue", Color.blue(flipLeft) > 180 && Color.red(flipLeft) < 80)
        assertTrue("Flipped right side must be red", Color.red(flipRight) > 180 && Color.blue(flipRight) < 80)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    /** Base/output pair captured by [renderCpuSpriteOut] for its [renderCpuSprite] wrapper. */
    private lateinit var lastBaseAndOut: Pair<Bitmap, Bitmap>

    private fun renderCpuSprite(
        dirName: String,
        textureWidth: Int,
        textureHeight: Int,
        pixel: (Int, Int) -> Int,
        nodeExtra: String?
    ): Rect {
        val out = renderCpuSpriteOut(dirName, textureWidth, textureHeight, pixel, nodeExtra)
        return diffBounds(lastBaseAndOut.first, out)
            ?: throw AssertionError("Expected the sprite to draw pixels")
    }

    private fun renderCpuSpriteOut(
        dirName: String,
        textureWidth: Int,
        textureHeight: Int,
        pixel: (Int, Int) -> Int,
        nodeExtra: String?
    ): Bitmap {
        val dir = tempDir(dirName)
        writePng(File(dir, "assets/tex.png"), textureWidth, textureHeight, pixel)
        val effect = Compiler.compile(
            spriteManifest(
                id = dirName,
                materialBlend = "alpha",
                stretchMode = null,
                pivotPreset = null,
                pivot = null,
                nodeExtra = nodeExtra
            ),
            dir
        )
        val fs = faceState(pose(0f, 0f, 0f), 0.14f)
        val pair = renderCpuPair(effect, fs)
        lastBaseAndOut = pair
        return pair.second
    }

    /** Renders an effect through the documented CPU fallback over a uniform 240x240 grey base. */
    private fun renderCpuPair(effect: CompiledEffect, fs: FaceState): Pair<Bitmap, Bitmap> {
        val evaluator = SceneEvaluator()
        evaluator.evaluate(effect, fs, effect.propertySlots)
        val base = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(100, 100, 100))
        }
        val out = OffscreenRenderer().renderCpuFallback(base, effect, fs, evaluator).bitmap
        return base to out
    }

    private fun renderCpu(effect: CompiledEffect, fs: FaceState): Bitmap = renderCpuPair(effect, fs).second

    private fun writePng(file: File, width: Int, height: Int, pixel: (Int, Int) -> Int) {
        file.parentFile?.mkdirs()
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        for (y in 0 until height) {
            for (x in 0 until width) {
                bmp.setPixel(x, y, pixel(x, y))
            }
        }
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()
    }

    private fun diffBounds(base: Bitmap, out: Bitmap): Rect? {
        val w = out.width
        val h = out.height
        if (base.width != w || base.height != h) return Rect(0, 0, w, h)
        val basePixels = IntArray(w * h)
        val outPixels = IntArray(w * h)
        base.getPixels(basePixels, 0, w, 0, 0, w, h)
        out.getPixels(outPixels, 0, w, 0, 0, w, h)
        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = Int.MIN_VALUE
        var bottom = Int.MIN_VALUE
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (outPixels[row + x] != basePixels[row + x]) {
                    if (x < left) left = x
                    if (x > right) right = x
                    if (y < top) top = y
                    if (y > bottom) bottom = y
                }
            }
        }
        if (left == Int.MAX_VALUE) return null
        return Rect(left, top, right + 1, bottom + 1)
    }

    private fun tempDir(name: String): File =
        File(context.cacheDir, "phase1_$name").apply { mkdirs() }

    private fun faceState(pose: FloatArray, faceWidth: Float): FaceState {
        // Rear camera so projection does not mirror X, which keeps pivot/flip expectations readable.
        return FaceState(
            isVisible = true,
            fadeWeight = 1f,
            poseMatrix = pose,
            faceWidth = faceWidth,
            isFrontCamera = false
        )
    }

    /** Pose with independent XYZ rotation (degrees) and a fixed camera-space translation. */
    private fun pose(rotYDeg: Float, rotXDeg: Float, rotZDeg: Float): FloatArray {
        val m = FloatArray(16)
        Matrix.setIdentityM(m, 0)
        val r = FloatArray(16)
        Matrix.setIdentityM(r, 0)
        Matrix.rotateM(r, 0, rotXDeg, 1f, 0f, 0f)
        Matrix.rotateM(r, 0, rotYDeg, 0f, 1f, 0f)
        Matrix.rotateM(r, 0, rotZDeg, 0f, 0f, 1f)
        System.arraycopy(r, 0, m, 0, 16)
        m[12] = 0f
        m[13] = 0f
        m[14] = -0.5f
        m[15] = 1f
        return m
    }

    private fun assertDirection(expected: Triple<Float, Float, Float>, m: FloatArray, offset: Int) {
        val x = m[offset]; val y = m[offset + 1]; val z = m[offset + 2]
        val len = sqrt(x * x + y * y + z * z)
        assertTrue("Direction at $offset must be finite and non-zero", len.isFinite() && len > 1e-5f)
        assertEquals("Direction X at $offset", expected.first, x / len, 1e-3f)
        assertEquals("Direction Y at $offset", expected.second, y / len, 1e-3f)
        assertEquals("Direction Z at $offset", expected.third, z / len, 1e-3f)
    }

    private fun assertQuaternion(expected: FloatArray, actual: FloatArray) {
        // q and -q represent the same rotation.
        val same = abs(expected[0] - actual[0]) < 1e-4f &&
            abs(expected[1] - actual[1]) < 1e-4f &&
            abs(expected[2] - actual[2]) < 1e-4f &&
            abs(expected[3] - actual[3]) < 1e-4f
        val negated = abs(expected[0] + actual[0]) < 1e-4f &&
            abs(expected[1] + actual[1]) < 1e-4f &&
            abs(expected[2] + actual[2]) < 1e-4f &&
            abs(expected[3] + actual[3]) < 1e-4f
        assertTrue("Quaternion mismatch: expected ${expected.toList()}, was ${actual.toList()}", same || negated)
    }

    private fun assertColor(label: String, expected: IntArray, actual: IntArray, tolerance: Int) {
        for (c in 0..2) {
            assertTrue(
                "$label channel $c: expected ${expected[c]} ± $tolerance, was ${actual[c]}",
                abs(expected[c] - actual[c]) <= tolerance
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Manifest builders
    // ---------------------------------------------------------------------------------------------

    private fun spriteManifest(
        id: String,
        materialBlend: String = "alpha",
        stretchMode: String? = null,
        pivotPreset: String? = null,
        pivot: FloatArray? = null,
        nodeExtra: String? = null
    ): JSONObject {
        val size = StringBuilder("\"widthFW\": 0.6, \"heightFW\": 0.6")
        if (stretchMode != null) size.append(", \"stretchMode\": \"$stretchMode\"")
        if (pivotPreset != null) size.append(", \"pivotPreset\": \"$pivotPreset\"")
        if (pivot != null) size.append(", \"pivot\": [${pivot[0]}, ${pivot[1]}]")

        val extra = nodeExtra?.let { ", $it" } ?: ""
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "$id",
              "name": "Phase 1 Test",
              "version": "1.0.0",
              "assets": [ { "id": "tex", "type": "image", "path": "assets/tex.png" } ],
              "materials": {
                "mat": {
                  "template": "unlit@1",
                  "params": { "map": "tex" },
                  "blend": "$materialBlend"
                }
              },
              "nodes": [
                {
                  "id": "sticker",
                  "type": "sprite",
                  "material": "mat",
                  "asset": "tex",
                  "size": { $size },
                  "transform": {
                    "position": [0.0, 0.0, 0.0],
                    "rotationFollow": "full"
                  }$extra
                }
              ]
            }
            """.trimIndent()
        )
    }

    private fun pivotManifest(pivotPreset: String?, pivot: FloatArray?): JSONObject =
        spriteManifest("pivot_eq", pivotPreset = pivotPreset, pivot = pivot, nodeExtra = null)

    private fun rotationManifest(rotationJson: String): JSONObject {
        val json = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "rotation_test",
              "name": "Rotation Test",
              "version": "1.0.0",
              "assets": [ { "id": "tex", "type": "image", "path": "assets/tex.png" } ],
              "materials": {
                "mat": { "template": "unlit@1", "params": { "map": "tex" }, "blend": "alpha" }
              },
              "nodes": [
                {
                  "id": "sticker",
                  "type": "sprite",
                  "material": "mat",
                  "asset": "tex",
                  "size": { "widthFW": 0.4, "heightFW": 0.4 },
                  "transform": {
                    "position": [0.0, 0.0, 0.0],
                    "rotationFollow": "none"
                  }
                }
              ]
            }
            """.trimIndent()
        )
        json.getJSONArray("nodes").getJSONObject(0)
            .getJSONObject("transform")
            .put("rotation", org.json.JSONTokener(rotationJson).nextValue())
        return json
    }

    private fun billboardManifest(align: String, anchor: String): JSONObject {
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "billboard_test",
              "name": "Billboard Test",
              "version": "1.0.0",
              "anchors": {
                "test_anchor": { "offsetFW": [0.30, 0.20, -0.10] }
              },
              "assets": [ { "id": "tex", "type": "image", "path": "assets/tex.png" } ],
              "materials": {
                "mat": { "template": "unlit@1", "params": { "map": "tex" }, "blend": "alpha" }
              },
              "nodes": [
                {
                  "id": "sticker",
                  "type": "sprite",
                  "anchor": "$anchor",
                  "material": "mat",
                  "asset": "tex",
                  "size": { "widthFW": 0.4, "heightFW": 0.4 },
                  "alignToCamera": "$align",
                  "transform": {
                    "position": [0.0, 0.0, 0.0],
                    "rotationFollow": "full"
                  }
                }
              ]
            }
            """.trimIndent()
        )
    }
}
