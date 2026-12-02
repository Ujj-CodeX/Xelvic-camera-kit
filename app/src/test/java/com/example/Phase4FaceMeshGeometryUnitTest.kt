package com.example

import android.content.Context
import android.opengl.Matrix
import androidx.test.core.app.ApplicationProvider
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.pkg.UvRegistry
import com.example.engine.render.FaceMeshParts
import com.example.engine.render.FaceMeshRenderer
import com.example.engine.render.GlbLoader
import com.example.engine.scene.CompiledNode
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Phase 4 — "Face Mesh geometry parity" (Geometry & Head Binding audit, Section 06).
 *
 * Covers the implementable, additive parts of Phase 4:
 *  - a disjoint Face / Eye / Eye Corner / Mouth partition of the pinned 898-triangle mesh;
 *  - manifest `parts` toggles (Snap default Face + Eye Corner when the object is present; the
 *    historical full mesh when absent);
 *  - external glTF mesh mapping (468 vertices), External Scale, Mesh Map UV 0..3 and the
 *    Expression Multiplier, with validator/compiler fail-closed checks;
 *  - versioned topology ids.
 *
 * **Data gap reported, not faked:** Skull/Ear geometry and UV1 require a 468+skull+ears topology
 * asset that is not bundled in this repository. Enabling those toggles fails closed with a named
 * "data prerequisite" error; `CapabilityRegistry` does not advertise them.
 *
 * JVM/Robolectric: GL is stubbed, so geometry math/partitioning/contracts are proven, not GPU output.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase4FaceMeshGeometryUnitTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Part partition
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testTrianglePartitionIsDisjointAndCoversTheWholeMesh() {
        val partition = FaceMeshParts.defaultPartition
        assertEquals(898, partition.trianglePartMasks.size)
        assertEquals(2694, partition.fullIndexCount)

        val partBits = setOf(
            FaceMeshParts.PART_FACE,
            FaceMeshParts.PART_EYE,
            FaceMeshParts.PART_EYE_CORNER,
            FaceMeshParts.PART_MOUTH
        )
        for (mask in partition.trianglePartMasks) {
            assertTrue("Every triangle must belong to exactly one part, was $mask", mask in partBits)
        }

        val countsByPart = IntArray(4)
        for (mask in partition.trianglePartMasks) {
            countsByPart[ordinalOf(mask)] += 3
        }
        var total = 0
        for (p in 0 until 4) {
            assertEquals("Part $p index count", countsByPart[p], partition.partCounts[p])
            total += partition.partCounts[p]
        }
        assertEquals("Parts must cover all indices", 2694, total)

        // Every part is non-empty for the pinned mesh.
        for (p in 0 until 4) {
            assertTrue("Part $p must contain triangles", partition.partCounts[p] > 0)
        }

        // The grouped ranges contain exactly the triangles assigned to that part.
        for (p in 0 until 4) {
            val start = partition.partOffsets[p]
            for (i in start until start + partition.partCounts[p] step 3) {
                val groupedTriangle = (i - partition.fullIndexCount) / 3
                val sourceTriangle = partition.groupedSource[groupedTriangle]
                assertEquals(
                    "Grouped range $p must match triangle classification",
                    FaceMeshParts.bitForOrdinal(p),
                    partition.trianglePartMasks[sourceTriangle]
                )
            }
        }

        // The historical full mask is one original-order draw; Snap's default omits Eye + Mouth.
        assertEquals(1, FaceMeshParts.countDrawCalls(FaceMeshParts.ALL, partition))
        assertEquals(2694, FaceMeshParts.drawnIndexCount(FaceMeshParts.ALL, partition))
        assertEquals(
            partition.partCounts[0] + partition.partCounts[2],
            FaceMeshParts.drawnIndexCount(FaceMeshParts.SNAP_DEFAULT, partition)
        )
        assertTrue(FaceMeshParts.countDrawCalls(FaceMeshParts.SNAP_DEFAULT, partition) in 1..2)

        // triangleEnabled agrees with the mask.
        for (t in 0 until 16) {
            assertTrue(FaceMeshParts.triangleEnabled(t, partition.trianglePartMasks[t], partition))
            assertFalse(FaceMeshParts.triangleEnabled(t, FaceMeshParts.ALL, partition).not())
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Manifest part toggles
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testManifestPartTogglesAndDefaults() {
        val legacy = Compiler.compile(faceMeshManifest(), tempDir("p4_legacy"))
        val legacyNode = legacy.nodes.first { it.type == "faceMesh" }
        assertEquals(
            "A faceMesh without a parts object keeps the historical full mesh",
            CompiledNode.FACE_MESH_PARTS_ALL,
            legacyNode.faceMeshPartsMask
        )

        val snapDefault = Compiler.compile(
            faceMeshManifest(nodeExtra = "\"parts\": {}"),
            tempDir("p4_snap_default")
        ).nodes.first { it.type == "faceMesh" }
        assertEquals(CompiledNode.FACE_MESH_PARTS_SNAP_DEFAULT, snapDefault.faceMeshPartsMask)

        val explicit = Compiler.compile(
            faceMeshManifest(
                nodeExtra = "\"parts\": { \"face\": true, \"eye\": true, \"eyeCorner\": false, \"mouth\": true }"
            ),
            tempDir("p4_explicit")
        ).nodes.first { it.type == "faceMesh" }
        assertEquals(
            CompiledNode.FACE_MESH_PART_FACE or CompiledNode.FACE_MESH_PART_EYE or
                CompiledNode.FACE_MESH_PART_MOUTH,
            explicit.faceMeshPartsMask
        )

        val geometryAlias = Compiler.compile(
            faceMeshManifest(nodeExtra = "\"geometry\": { \"mouth\": true }"),
            tempDir("p4_geometry_alias")
        ).nodes.first { it.type == "faceMesh" }
        assertEquals(
            "geometry{} defaults to Face + EyeCorner, with mouth enabled",
            CompiledNode.FACE_MESH_PART_FACE or CompiledNode.FACE_MESH_PART_EYE_CORNER or
                CompiledNode.FACE_MESH_PART_MOUTH,
            geometryAlias.faceMeshPartsMask
        )
    }

    @Test
    fun testSkullAndEarTogglesFailClosedWithADataPrerequisiteError() {
        for (part in listOf("skull", "ear")) {
            val manifest = faceMeshManifest(nodeExtra = "\"parts\": { \"$part\": true }")
            val validation = PackageValidator.validateManifest(manifest)
            assertFalse("Enabling $part must fail validation", validation.isValid)
            val reason = validation.errorReason!!
            assertTrue(
                "Error must name the $part data prerequisite",
                reason.contains(part) && reason.contains("not bundled")
            )
            try {
                Compiler.compile(manifest, tempDir("p4_${part}"))
                fail("Enabling $part must fail compilation")
            } catch (e: IllegalArgumentException) {
                val msg = e.message!!
                assertTrue(msg.contains(part) && msg.contains("not bundled"))
            }
        }

        // Unknown part names also fail closed.
        val unknown = faceMeshManifest(nodeExtra = "\"parts\": { \"nose\": true }")
        assertFalse(PackageValidator.validateManifest(unknown).isValid)
        try {
            Compiler.compile(unknown, tempDir("p4_unknown_part"))
            fail("Unknown part must fail compilation")
        } catch (_: IllegalArgumentException) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 3. External mesh contract + runtime mapping
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testExternalMeshFieldsValidateAndCompile() {
        val manifest = faceMeshManifest(
            nodeExtra = "\"externalMesh\": { \"asset\": \"mesh\", \"scale\": 1.25, \"uvSet\": 2, " +
                "\"expressionMultiplier\": 0.5 }"
        )
        val validation = PackageValidator.validateManifest(manifest)
        assertTrue("External mesh manifest must validate: ${validation.errorReason}", validation.isValid)

        val effect = Compiler.compile(manifest, tempDir("p4_external"))
        val node = effect.nodes.first { it.type == "faceMesh" }
        assertEquals("mesh", node.faceMeshExternalAssetId)
        assertEquals(1.25f, node.faceMeshExternalScale, 1e-6f)
        assertEquals(2, node.faceMeshExternalUvSet)
        assertEquals(0.5f, node.faceMeshExpressionMultiplier, 1e-6f)
    }

    @Test
    fun testInvalidExternalMeshFieldsFailClosed() {
        val cases = listOf(
            "\"externalMesh\": { \"asset\": \"unknown\" }",
            "\"externalMesh\": { \"asset\": \"tex\" }",
            "\"externalMesh\": { \"asset\": \"mesh\", \"scale\": 0 }",
            "\"externalMesh\": { \"asset\": \"mesh\", \"uvSet\": 4 }",
            "\"externalMesh\": { \"asset\": \"mesh\", \"expressionMultiplier\": -1 }"
        )
        for (extra in cases) {
            val manifest = faceMeshManifest(nodeExtra = extra)
            assertFalse("External mesh case must fail validation: $extra", PackageValidator.validateManifest(manifest).isValid)
            try {
                Compiler.compile(manifest, tempDir("p4_bad_external"))
                fail("External mesh case must fail compilation: $extra")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun testExternalMeshRuntimeMaps468VerticesAndAppliesScaleAndExpressionMultiplier() {
        val renderer = FaceMeshRenderer()
        val synthetic = syntheticExternalMesh(uvSetCount = 4)
        assertTrue(renderer.configureExternalMesh("synthetic", synthetic, uvSet = 2))
        assertEquals(468, renderer.lastExternalMeshVertexCount)
        assertEquals(2, renderer.lastExternalUvSet)
        assertEquals(2694, synthetic.indexCount)

        val state = staticFaceState()
        assertTrue(renderer.updateExternalVertices(state, viewportAspect = 9f / 16f, scale = 1.5f))
        assertEquals(1.5f, renderer.lastExternalScale, 1e-6f)
        for (v in renderer.externalLivePositions) {
            assertTrue("External vertex must be finite", v.isFinite())
        }

        // program=0 means no GL draw in Robolectric, but the CPU-side telemetry is still set.
        renderer.renderExternal(
            viewProjectionMatrix = FloatArray(16),
            textureId = 0,
            maskId = null,
            opacity = 1f,
            program = 0,
            faceState = state,
            scale = 1.25f,
            expressionMultiplier = 0.5f,
            viewportAspect = 9f / 16f
        )
        assertEquals(1.25f, renderer.lastExternalScale, 1e-6f)
        assertEquals(0.5f, renderer.lastExternalExpressionMultiplier, 1e-6f)
        assertEquals(0, renderer.lastExternalDrawCount)
        assertTrue(renderer.lastRenderedMouthOpen <= 1f)

        // Unsupported meshes fail closed.
        assertFalse(renderer.configureExternalMesh("bad_count", synthetic467(), uvSet = 0))
        assertFalse(renderer.configureExternalMesh("bad_uv", syntheticExternalMesh(uvSetCount = 1), uvSet = 3))
        renderer.release()
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Topology versioning + capabilities
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testTopologyIdsAreVersionedAndExtendedTopologyFailsClosed() {
        assertEquals("mediapipe_canonical_468_v1", UvRegistry.TOPOLOGY_ID_FACE_ONLY)
        assertNotEquals(UvRegistry.TOPOLOGY_ID_FACE_ONLY, UvRegistry.TOPOLOGY_ID_FACE_SKULL_EARS)
        assertFalse("The extended skull/ear topology is a data prerequisite", UvRegistry.EXTENDED_TOPOLOGY_AVAILABLE)

        val manifest = faceMeshManifest(uvLayout = UvRegistry.TOPOLOGY_ID_FACE_SKULL_EARS)
        try {
            Compiler.compile(manifest, tempDir("p4_extended_topology"))
            fail("The unavailable extended topology must fail compilation")
        } catch (e: IllegalArgumentException) {
            val msg = e.message!!
            assertTrue(
                "Error must explain the missing data prerequisite",
                msg.contains("not bundled") || msg.contains("unsupported")
            )
        }
    }

    @Test
    fun testPhase4CapabilitiesAdvertiseOnlyImplementedControls() {
        val supported = CapabilityRegistry.getAllSupportedFeatures()
        for (feature in listOf(
            "faceMesh.geometryParts@1",
            "faceMesh.externalMesh@1",
            "faceMesh.externalScale@1",
            "faceMesh.meshMapUvSets@1",
            "faceMesh.expressionMultiplier@1"
        )) {
            assertTrue("$feature must be advertised", feature in supported)
        }
        for (notImplemented in listOf("faceMesh.skull@1", "faceMesh.ear@1", "faceMesh.uv1@1")) {
            assertFalse("$notImplemented is a data prerequisite and must not be advertised", notImplemented in supported)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun ordinalOf(mask: Int): Int = when (mask) {
        FaceMeshParts.PART_FACE -> 0
        FaceMeshParts.PART_EYE -> 1
        FaceMeshParts.PART_EYE_CORNER -> 2
        FaceMeshParts.PART_MOUTH -> 3
        else -> -1
    }

    private fun staticFaceState(): FaceState {
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[14] = -0.5f
        val landmarks = FloatArray(478 * 3) { 0.5f }
        // Keep the mesh centroid well-defined; non-0.5 values are not required for unprojection.
        return FaceState(
            isVisible = true,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1f,
            poseMatrix = pose,
            landmarkPoseMatrix = pose.clone(),
            faceWidth = 0.14f,
            landmarks = landmarks
        )
    }

    private fun syntheticExternalMesh(uvSetCount: Int): GlbLoader.GlbMesh {
        val vertexCount = UvRegistry.VERTEX_COUNT
        val indices = ShortArray(UvRegistry.INDEX_COUNT) { (it % vertexCount).toShort() }
        val uvSets = List(4) { s ->
            if (s < uvSetCount) FloatArray(vertexCount * 2) { idx -> (idx % 97) / 97f }
            else FloatArray(0)
        }
        return GlbLoader.GlbMesh(
            vao = 0,
            vbo = 0,
            ibo = 0,
            indexCount = indices.size,
            materialIndex = 0,
            hasNormals = false,
            hasTexCoords = uvSets[0].isNotEmpty(),
            cpuPositions = FloatArray(vertexCount * 3),
            cpuIndices = indices,
            cpuNormals = FloatArray(0),
            cpuTexCoords = uvSets[0],
            cpuTexCoordSets = uvSets
        )
    }

    private fun synthetic467(): GlbLoader.GlbMesh {
        val vertexCount = 467
        return GlbLoader.GlbMesh(
            vao = 0,
            vbo = 0,
            ibo = 0,
            indexCount = 0,
            materialIndex = 0,
            hasNormals = false,
            hasTexCoords = false,
            cpuPositions = FloatArray(vertexCount * 3),
            cpuIndices = ShortArray(0),
            cpuNormals = FloatArray(0),
            cpuTexCoords = FloatArray(0)
        )
    }

    private fun tempDir(name: String): File = File(context.cacheDir, name).apply { mkdirs() }

    private fun faceMeshManifest(
        nodeExtra: String = "",
        uvLayout: String = UvRegistry.TOPOLOGY_ID
    ): JSONObject {
        val extra = if (nodeExtra.isBlank()) "" else ", $nodeExtra"
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "phase4_face_mesh",
              "name": "Phase 4 Face Mesh",
              "version": "1.0.0",
              "assets": [
                { "id": "tex", "type": "image", "path": "tex.png" },
                { "id": "mesh", "type": "model", "path": "mesh.glb" }
              ],
              "materials": {
                "mat_face": {
                  "template": "faceTexture@1",
                  "params": { "map": "tex", "uvLayout": "$uvLayout" },
                  "blend": "alpha"
                }
              },
              "nodes": [
                {
                  "id": "face_mesh",
                  "type": "faceMesh",
                  "material": "mat_face"$extra
                }
              ]
            }
            """.trimIndent()
        )
    }
}
