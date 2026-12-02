package com.example

import android.content.Context
import android.opengl.GLES30
import android.opengl.Matrix
import androidx.test.core.app.ApplicationProvider
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.GlDepthFormat
import com.example.engine.render.OccluderPass
import com.example.engine.render.RtPool
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FacePoseAdapter
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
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
import java.io.File
import kotlin.math.sqrt

/**
 * Phase 3 — "Occlusion completeness" (Geometry & Head Binding audit, Section 06).
 *
 * Covers:
 *  - deterministic, restorable occluder GL state (`GL_LEQUAL`, blend off, cull off, colour writes
 *    off, depth test/write on);
 *  - the dedicated `noseBridge` box anchored to `nose_bridge` (and its default radii);
 *  - asset-backed `customMesh` occluders via GlbLoader + the `occluder@1` material template,
 *    with validator/compiler fail-closed checks;
 *  - the unified D24 depth format across live, pool and photo paths;
 *  - capability advertising.
 *
 * JVM/Robolectric: GL calls are stubbed, so the state assertions verify the pass's captured/restored
 * state machine; optical parity and device capture remain release gates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase3OcclusionCompletenessUnitTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    // ---------------------------------------------------------------------------------------------
    // 1. GL state isolation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testOccluderPassForcesDeterministicStateAndRestoresIt() {
        val pass = OccluderPass()
        pass.beginPass(frontFacing = true)

        assertEquals("Depth func during the pass", GLES30.GL_LEQUAL, pass.lastDepthFuncDuring)
        assertTrue("Depth test must be enabled during the pass", pass.lastDepthTestDuring)
        assertTrue("Depth writes must be enabled during the pass", pass.lastDepthMaskDuring)
        assertFalse("Blending must be disabled during the pass", pass.lastBlendEnabledDuring)
        assertFalse("Culling must be disabled during the pass", pass.lastCullFaceEnabledDuring)
        assertFalse("Colour writes must be disabled", pass.lastColorMaskDuring.any { it })
        assertEquals(
            "Front face follows the camera mirror policy",
            FacePoseAdapter.glFrontFaceForCamera(true),
            pass.lastFrontFaceDuring
        )

        pass.endPass()

        assertEquals("Depth func must be restored", pass.lastDepthFuncBefore, pass.lastDepthFuncAfter)
        assertEquals("Depth test must be restored", pass.lastDepthTestBefore, pass.lastDepthTestAfter)
        assertEquals("Depth mask must be restored", pass.lastDepthMaskBefore, pass.lastDepthMaskAfter)
        assertEquals("Blend must be restored", pass.lastBlendEnabledBefore, pass.lastBlendEnabledAfter)
        assertEquals("Cull enable must be restored", pass.lastCullFaceEnabledBefore, pass.lastCullFaceEnabledAfter)
        assertEquals("Cull mode must be restored", pass.lastCullFaceModeBefore, pass.lastCullFaceModeAfter)
        assertEquals("Front face must be restored", pass.lastFrontFaceBefore, pass.lastFrontFaceAfter)
        assertArrayEquals("Colour mask must be restored", pass.lastColorMaskBefore, pass.lastColorMaskAfter)
    }

    @Test
    fun testOccluderPassFrontFaceFollowsRearCameraToo() {
        val pass = OccluderPass()
        pass.beginPass(frontFacing = false)
        assertEquals(GLES30.GL_CCW, pass.lastFrontFaceDuring)
        pass.endPass()
        assertEquals(pass.lastFrontFaceBefore, pass.lastFrontFaceAfter)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Nose-bridge occluder
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testNoseBridgeOccluderDefaultsAndSitsBehindANosePropAcrossPitch() {
        val dir = tempDir("phase3_nose")
        val manifest = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "phase3_nose",
              "name": "Phase 3 Nose",
              "version": "1.0.0",
              "nodes": [
                {
                  "id": "nose_occ",
                  "type": "occluder",
                  "shape": "noseBridge",
                  "anchor": "nose_bridge"
                },
                {
                  "id": "nose_prop",
                  "type": "group",
                  "anchor": "nose_bridge",
                  "transform": { "position": [0.0, 0.0, 0.10] }
                }
              ]
            }
            """.trimIndent()
        )
        val validation = PackageValidator.validateManifest(manifest)
        assertTrue("noseBridge package must validate: ${validation.errorReason}", validation.isValid)

        val effect = Compiler.compile(manifest, dir)
        val occ = effect.nodes.first { it.id == "nose_occ" }
        val prop = effect.nodes.first { it.id == "nose_prop" }
        assertEquals("noseBridge", occ.occluderShape)
        assertEquals("nose_bridge", occ.anchor)
        assertNotNull(occ.radiiFW)
        assertEquals(0.18f, occ.radiiFW!![0], 1e-6f)
        assertEquals(0.22f, occ.radiiFW!![1], 1e-6f)
        assertEquals(0.14f, occ.radiiFW!![2], 1e-6f)
        assertEquals(0.10f, prop.basePosition[2], 1e-6f)

        // The prop and the box share the face-local frame, so the prop sits in front of the
        // occluder's front face for every head pose. The relative vector is pose-invariant.
        val fw = 0.14f
        val occluderFrontOffsetFW = 0.5f * occ.radiiFW!![2]
        val propOffsetFW = prop.basePosition[2]
        assertTrue(
            "Nose prop must sit in front of the box front face",
            propOffsetFW > occluderFrontOffsetFW
        )

        for (pitchDeg in listOf(-60f, 0f, 60f)) {
            val evaluator = SceneEvaluator(maxNodes = 8)
            evaluator.evaluate(effect, faceState(pitchDeg, fw), effect.propertySlots)
            val occOffset = occ.index * 16
            val propOffset = prop.index * 16
            val dx = evaluator.worldMatrices[propOffset + 12] - evaluator.worldMatrices[occOffset + 12]
            val dy = evaluator.worldMatrices[propOffset + 13] - evaluator.worldMatrices[occOffset + 13]
            val dz = evaluator.worldMatrices[propOffset + 14] - evaluator.worldMatrices[occOffset + 14]
            val distanceMeters = sqrt(dx * dx + dy * dy + dz * dz)
            assertEquals(
                "Pitch=$pitchDeg: the prop-to-occluder distance is pose-invariant",
                propOffsetFW * fw,
                distanceMeters,
                1e-5f
            )
            assertTrue(
                "Pitch=$pitchDeg: prop must be outside the occluder's half-depth",
                distanceMeters > occluderFrontOffsetFW * fw
            )
        }

        // The dedicated shape is fail-closed about its attachment point.
        val wrongAnchor = JSONObject(manifest.toString())
        wrongAnchor.getJSONArray("nodes").getJSONObject(0).put("anchor", "forehead")
        assertFalse(PackageValidator.validateManifest(wrongAnchor).isValid)
        try {
            Compiler.compile(wrongAnchor, dir)
            fail("noseBridge with a non-nose anchor must fail compilation")
        } catch (_: IllegalArgumentException) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Custom glTF occluder mesh
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testCustomMeshOccluderValidatesCompilesAndLoadsGeometry() {
        val packageDir = resolveFilterDir("multi_prop")
        val manifest = customMeshManifest(materialTemplate = "occluder@1", assetType = "model")

        val validation = PackageValidator.validateManifest(manifest)
        assertTrue("Custom-mesh occluder must validate: ${validation.errorReason}", validation.isValid)

        val effect = Compiler.compile(manifest, packageDir)
        val occ = effect.nodes.first { it.id == "custom_occ" }
        assertEquals("customMesh", occ.occluderShape)
        assertEquals("occ_mesh", occ.modelAssetId)
        assertEquals("occluder@1", effect.materials.getValue("mat_occ").template)

        // Geometry loads through GlbLoader even without a GL context; draw count is 0 headless.
        val assetPath = File(packageDir, "assets/hat.glb").absolutePath
        val pass = OccluderPass()
        val identity = FloatArray(16).apply { this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f }
        pass.renderCustomMesh(assetPath, identity, program = 0)
        assertTrue("The occluder asset must contain at least one mesh", pass.lastCustomOccluderMeshCount > 0)
        assertEquals("No GL draw happens headless", 0, pass.lastCustomOccluderDrawCount)
        pass.release()
    }

    @Test
    fun testCustomMeshOccluderFailsClosedOnBadAssetOrMaterial() {
        val packageDir = resolveFilterDir("multi_prop")
        val cases = listOf(
            "missing asset" to customMeshManifest(assetId = "", materialTemplate = "occluder@1", assetType = "model"),
            "image asset" to customMeshManifest(materialTemplate = "occluder@1", assetType = "image"),
            "wrong material" to customMeshManifest(materialTemplate = "unlit@1", assetType = "model")
        )
        for ((label, manifest) in cases) {
            val validation = PackageValidator.validateManifest(manifest)
            assertFalse("$label must fail validation", validation.isValid)
            assertNotNull(validation.errorReason)
            try {
                Compiler.compile(manifest, packageDir)
                fail("$label must fail compilation")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun testUnknownOccluderShapeFailsClosedAndMissingShapeDefaultsToEllipsoid() {
        val unknown = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "phase3_bad_shape",
              "name": "Bad Shape",
              "version": "1.0.0",
              "nodes": [ { "id": "occ", "type": "occluder", "shape": "sphere" } ]
            }
            """.trimIndent()
        )
        assertFalse(PackageValidator.validateManifest(unknown).isValid)
        try {
            Compiler.compile(unknown, tempDir("phase3_bad_shape"))
            fail("Unknown occluder shape must fail compilation")
        } catch (_: IllegalArgumentException) {
        }

        // Historical manifests may omit the shape; the renderer defaulted to the ellipsoid.
        val legacy = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "phase3_default_shape",
              "name": "Default Shape",
              "version": "1.0.0",
              "nodes": [ { "id": "occ", "type": "occluder" } ]
            }
            """.trimIndent()
        )
        assertTrue(PackageValidator.validateManifest(legacy).isValid)
        val effect = Compiler.compile(legacy, tempDir("phase3_default_shape"))
        assertEquals("ellipsoid", effect.nodes.first { it.type == "occluder" }.occluderShape)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Depth format unification
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testDepthFormatIsUnifiedAtD24() {
        assertEquals(GLES30.GL_DEPTH_COMPONENT24, GlDepthFormat.INTERNAL_FORMAT)
        assertEquals(4, GlDepthFormat.BYTES_PER_PIXEL)

        val pool = RtPool()
        val rt = pool.acquireNamed(
            name = "\$rt:phase3Depth",
            baseWidth = 100,
            baseHeight = 80,
            format = RtPool.RtFormat.RGBA8,
            scaleFactor = 1f,
            withDepth = true
        )
        val expected = 100L * 80L * 4L + 100L * 80L * 4L
        assertEquals("Depth accounting must match D24", expected, rt.byteSize)
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Capability advertising
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testOcclusionCompletenessCapabilitiesAreAdvertised() {
        val supported = CapabilityRegistry.getAllSupportedFeatures()
        for (feature in listOf(
            "material.occluder@1",
            "occluder.noseBridge@1",
            "occluder.customMesh@1",
            "occlusion.noseBridge@1",
            "occlusion.customMesh@1"
        )) {
            assertTrue("$feature must be advertised", feature in supported)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun faceState(pitchDeg: Float, fw: Float): FaceState {
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        Matrix.rotateM(pose, 0, pitchDeg, 1f, 0f, 0f)
        pose[14] = -0.5f
        return FaceState(
            isVisible = true,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            poseMatrix = pose,
            landmarkPoseMatrix = pose.clone(),
            faceWidth = fw
        )
    }

    private fun resolveFilterDir(filterName: String): File {
        val dir = listOf(
            File("app/src/main/assets/filters", filterName),
            File("src/main/assets/filters", filterName),
            File("../app/src/main/assets/filters", filterName)
        ).firstOrNull { it.exists() && it.isDirectory }
        assertNotNull("Filter directory for '$filterName' must exist", dir)
        return dir!!
    }

    private fun tempDir(name: String): File = File(context.cacheDir, name).apply { mkdirs() }

    /**
     * A minimal custom-mesh occluder manifest. [assetId] empty omits the `asset` field; the
     * `hat_model` asset declaration is always present so the invalid cases exercise the
     * contract check rather than a missing-asset lookup.
     */
    private fun customMeshManifest(
        materialTemplate: String,
        assetType: String,
        assetId: String = "occ_mesh"
    ): JSONObject {
        val assetField = if (assetId.isEmpty()) "" else ", \"asset\": \"$assetId\""
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "phase3_custom_occ",
              "name": "Phase 3 Custom Occluder",
              "version": "1.0.0",
              "assets": [
                { "id": "occ_mesh", "type": "$assetType", "path": "assets/hat.glb" }
              ],
              "materials": {
                "mat_occ": { "template": "$materialTemplate" }
              },
              "nodes": [
                {
                  "id": "custom_occ",
                  "type": "occluder",
                  "shape": "customMesh",
                  "anchor": "forehead",
                  "material": "mat_occ"$assetField
                }
              ]
            }
            """.trimIndent()
        )
    }
}
