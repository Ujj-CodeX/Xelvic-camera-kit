package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.engine.perception.FaceGeometrySnapshot
import com.example.engine.perception.FaceLandmarkContract
import com.example.engine.pkg.CapabilityRegistry
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.pkg.UvRegistry
import com.example.engine.scene.AnchorResolver
import com.example.engine.scene.CompiledNode
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale

/**
 * Phase 0 — "Contract lock and baseline" (Geometry & Head Binding audit, Section 6).
 *
 * Covers the six Phase 0 scope items:
 * 1. the tracker/mesh landmark contract is stated once and iris is optional;
 * 2. the `head_center` construction matches its documentation;
 * 3. unknown anchor names fail closed with a named error, and the resolver's fallback is observable;
 * 4. `rotationFollow` accepts only implemented values (`eyeLine` is gone);
 * 5. [CapabilityRegistry] advertises what is actually implemented;
 * 6. a committed per-package baseline for the 11 reference filters, asserted for drift.
 *
 * The baseline golden file is written on first run (when absent) and compared thereafter, so any
 * future behaviour change to a reference package fails loudly here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase0ContractLockUnitTest {

    private lateinit var context: Context

    /** The 11 reference filters audited in Section 3 of the Geometry & Head Binding audit. */
    private val referencePackages = listOf(
        "periwinkle_forehead",
        "sunflower_forehead",
        "multi_prop",
        "round_glasses",
        "ref_sticker_2d",
        "furry_glasses_filter",
        "heart_mood_filter",
        "light_lens",
        "no_makeup_beauty",
        "ref_beauty",
        "ref_face_paint"
    )

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Landmark contract
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testLandmarkContractIsStatedOnceAndIrisIsOptional() {
        // The three numbers and their relationship.
        assertEquals(468, FaceLandmarkContract.FACE_MESH_LANDMARK_COUNT)
        assertEquals(10, FaceLandmarkContract.IRIS_LANDMARK_COUNT)
        assertEquals(478, FaceLandmarkContract.TRACKER_LANDMARK_COUNT)
        assertEquals(468, FaceLandmarkContract.MIN_ACCEPTED_LANDMARK_COUNT)
        assertEquals(478, FaceLandmarkContract.MAX_ACCEPTED_LANDMARK_COUNT)

        // UvRegistry re-exports the same numbers (single source of truth, no second literal).
        assertEquals(FaceLandmarkContract.FACE_MESH_LANDMARK_COUNT, UvRegistry.VERTEX_COUNT)
        assertEquals(FaceLandmarkContract.TRACKER_LANDMARK_COUNT, UvRegistry.TRACKER_LANDMARK_COUNT_WITH_IRIS)
        assertEquals(FaceLandmarkContract.TRACKER_LANDMARK_COUNT, UvRegistry.TRACKER_LANDMARK_COUNT)

        // The mesh needs 468; only iris consumers need 478.
        assertTrue(FaceLandmarkContract.hasFaceMesh(468))
        assertFalse(FaceLandmarkContract.hasIris(468))
        assertTrue(FaceLandmarkContract.hasIris(478))
        assertTrue(FaceLandmarkContract.meets(468, requiresIris = false))
        assertFalse(FaceLandmarkContract.meets(468, requiresIris = true))
        assertFalse(FaceLandmarkContract.meets(467, requiresIris = false))
        assertTrue(FaceLandmarkContract.meets(478, requiresIris = true))
    }

    @Test
    fun testHasFiniteLandmarksAcceptsIrisLess468AndRejectsShortOrNonFinite() {
        // A 468-point provider (iris disabled) is now accepted — this is the Phase 0 fix.
        val lm468 = FloatArray(468 * 3) { 0.4f }
        val snap468 = trackedSnapshot(lm468)
        assertTrue("468 finite landmarks must satisfy the mesh contract", snap468.hasFiniteLandmarks())
        assertTrue(snap468.isValid())
        assertEquals(468, snap468.landmarkCount)
        assertFalse("A 468-point snapshot carries no iris", snap468.hasIrisLandmarks())

        // The full 478-point tracker output is still accepted, and is recognised as iris-bearing.
        val snap478 = trackedSnapshot(FloatArray(478 * 3) { 0.4f })
        assertTrue(snap478.hasFiniteLandmarks())
        assertTrue(snap478.hasIrisLandmarks())
        assertEquals(478, snap478.landmarkCount)

        // 467 landmarks are below the mesh contract.
        assertFalse(trackedSnapshot(FloatArray(467 * 3) { 0.4f }).hasFiniteLandmarks())

        // Non-finite detection still applies to a 468-point array.
        val withNan = FloatArray(468 * 3) { 0.4f }
        withNan[10] = Float.NaN
        assertFalse(trackedSnapshot(withNan).hasFiniteLandmarks())
    }

    // ---------------------------------------------------------------------------------------------
    // 2. head_center documentation matches the implementation
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testHeadCenterStaticConstructionMatchesDocumentedConstants() {
        // No live face: the canonical constant documented in AnchorResolver's class doc.
        val resolver = AnchorResolver()
        val out = FloatArray(3)
        resolver.resolveAnchor("head_center", FaceState(isVisible = true, faceWidth = 0.2f), out)
        assertEquals(AnchorResolver.DEFAULT_HEAD_CENTER_X_FW, out[0], 1e-6f)
        assertEquals(AnchorResolver.DEFAULT_HEAD_CENTER_Y_FW, out[1], 1e-6f)
        assertEquals(AnchorResolver.DEFAULT_HEAD_CENTER_Z_FW, out[2], 1e-6f)

        // The documented live-path constants are still the ones subtracted from the temple average.
        assertEquals(0.40f, AnchorResolver.HEAD_CENTER_LIVE_TEMPLE_Y_FW, 1e-6f)
        assertEquals(0.44f, AnchorResolver.HEAD_CENTER_LIVE_TEMPLE_Z_FW, 1e-6f)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Unknown anchors fail closed; the resolver fallback is observable
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testUnknownAnchorFailsManifestValidationWithNamedError() {
        val manifest = canonicalManifest(
            nodeAnchor = "head_centerr",
            rotationFollow = "full"
        )
        val result = PackageValidator.validateManifest(manifest)
        assertFalse("A typo'd anchor must fail validation", result.isValid)
        assertTrue(
            "Error must name the offending anchor, was: ${result.errorReason}",
            result.errorReason!!.contains("head_centerr")
        )
    }

    @Test
    fun testUnknownAnchorFailsCompilationAndDeclaredAnchorsStillCompile() {
        val dir = File(context.filesDir, "phase0_anchor_dir").apply { mkdirs() }

        // Unknown anchor -> named IllegalArgumentException.
        try {
            Compiler.compile(canonicalManifest(nodeAnchor = "not_an_anchor", rotationFollow = "full"), dir)
            fail("Compilation of an unknown anchor must throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "Compiler error must name the offending anchor, was: ${e.message}",
                e.message!!.contains("not_an_anchor")
            )
        }

        // A package-declared custom anchor is legitimate and must compile.
        val withCustom = canonicalManifest(nodeAnchor = "brow_custom", rotationFollow = "full")
        withCustom.put(
            "anchors",
            JSONObject().put(
                "brow_custom",
                JSONObject().put("offsetFW", org.json.JSONArray(listOf(0.0, 0.1, 0.05)))
            )
        )
        val compiled = Compiler.compile(withCustom, dir)
        assertEquals("brow_custom", compiled.nodes.first { it.type != "occluder" }.anchor)
    }

    @Test
    fun testResolverFallbackIsObservable() {
        val resolver = AnchorResolver()
        val faceState = FaceState(isVisible = true, faceWidth = 0.2f)
        val out = FloatArray(3)

        resolver.resolveAnchor("head_center", faceState, out)
        assertEquals("Resolving a known anchor must not record a fallback", 0L, resolver.unresolvedAnchorCount)
        assertNull(resolver.lastUnresolvedAnchorName)

        resolver.resolveAnchor("totally_unknown", faceState, out)
        assertEquals(0f, out[0], 1e-6f)
        assertEquals(0f, out[1], 1e-6f)
        assertEquals(0f, out[2], 1e-6f)
        assertEquals(1L, resolver.unresolvedAnchorCount)
        assertEquals("totally_unknown", resolver.lastUnresolvedAnchorName)
    }

    @Test
    fun testBuiltInAnchorTableIsCompleteAndNoneResolveToOrigin() {
        val resolver = AnchorResolver()
        val faceState = FaceState(isVisible = true, faceWidth = 0.2f)
        val out = FloatArray(3)

        for (name in AnchorResolver.BUILT_IN_ANCHOR_NAMES) {
            out[0] = 0f; out[1] = 0f; out[2] = 0f
            resolver.resolveAnchor(name, faceState, out)
            val isOrigin = out[0] == 0f && out[1] == 0f && out[2] == 0f
            assertFalse("Built-in anchor '$name' must resolve to a defined position, not the origin", isOrigin)
        }
        assertEquals(
            "Every built-in anchor must resolve without hitting the zero-origin fallback",
            0L,
            resolver.unresolvedAnchorCount
        )

        // Conversely, a name outside the table must be reported as unknown by the shared predicate.
        assertTrue(AnchorResolver.isKnownAnchor("head_center", emptyMap()))
        assertFalse(AnchorResolver.isKnownAnchor("head_centerr", emptyMap()))
        assertTrue(
            AnchorResolver.isKnownAnchor(
                "only_custom",
                mapOf("only_custom" to AnchorResolver.CustomAnchorDef(emptyList(), floatArrayOf(0f, 0f, 0f)))
            )
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 4. rotationFollow: only implemented values
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testRotationFollowRejectsEyeLineAndUnknownValues() {
        assertEquals(
            setOf("full", "roll", "none"),
            CompiledNode.ALLOWED_ROTATION_FOLLOW_VALUES
        )
        assertFalse(
            "eyeLine was a dead branch and must no longer be an allowed value",
            "eyeLine" in CompiledNode.ALLOWED_ROTATION_FOLLOW_VALUES
        )

        for (bad in listOf("eyeLine", "EyesLine", "nolook", "true")) {
            val manifest = canonicalManifest(nodeAnchor = "head_center", rotationFollow = bad)
            val result = PackageValidator.validateManifest(manifest)
            assertFalse("rotationFollow '$bad' must fail validation", result.isValid)
            assertTrue(
                "Error for '$bad' must name the value, was: ${result.errorReason}",
                result.errorReason!!.contains(bad)
            )

            val dir = File(context.filesDir, "phase0_rot_dir").apply { mkdirs() }
            try {
                Compiler.compile(manifest, dir)
                fail("rotationFollow '$bad' must fail compilation")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains(bad))
            }
        }

        // Every allowed value validates and compiles.
        val dir = File(context.filesDir, "phase0_rot_ok_dir").apply { mkdirs() }
        for (good in CompiledNode.ALLOWED_ROTATION_FOLLOW_VALUES) {
            val manifest = canonicalManifest(nodeAnchor = "head_center", rotationFollow = good)
            assertTrue(
                "rotationFollow '$good' must validate",
                PackageValidator.validateManifest(manifest).isValid
            )
            assertEquals(good, Compiler.compile(manifest, dir).nodes.last().rotationFollow)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. CapabilityRegistry matches reality
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testCapabilityRegistryAdvertisesOnlyImplementedFeatures() {
        val supported = CapabilityRegistry.getAllSupportedFeatures()

        // Phase 0 withheld softLight while only the faceTexture@1 shader implemented it. Phase 1
        // added overlay + softLight to the sprite blend path (and the CPU fallback), so both are
        // now advertised. See docs/phase1_face_image_parity.md.
        assertTrue(
            "blend.softLight@1 is implemented by the sprite path after Phase 1 and must be advertised",
            "blend.softLight@1" in supported
        )
        assertTrue(
            "blend.overlay@1 is implemented by the sprite path after Phase 1 and must be advertised",
            "blend.overlay@1" in supported
        )
        for (mode in listOf(
            "blend.opaque@1",
            "blend.alpha@1",
            "blend.additive@1",
            "blend.multiply@1",
            "blend.screen@1"
        )) {
            assertTrue("$mode is implemented by SpriteRenderer and must stay advertised", mode in supported)
        }

        // Every advertised anchor capability maps to a built-in anchor that really resolves.
        val anchorCapabilityToResolverName = mapOf(
            "anchor.headCenter@1" to "head_center",
            "anchor.eyesCenter@1" to "eyes_center"
        )
        val resolver = AnchorResolver()
        val out = FloatArray(3)
        for ((capability, anchorName) in anchorCapabilityToResolverName) {
            assertTrue("$capability must be advertised", capability in supported)
            assertTrue(
                "$capability claims a built-in anchor that must exist",
                anchorName in AnchorResolver.BUILT_IN_ANCHOR_NAMES
            )
            resolver.resolveAnchor(anchorName, FaceState(isVisible = true, faceWidth = 0.2f), out)
        }
        assertEquals(0L, resolver.unresolvedAnchorCount)

        // Occlusion behaviours advertised must correspond to an occluder implementation.
        for (capability in listOf("occlusion.faceMesh@1", "occlusion.headProxyEllipsoid@1", "occlusion.earTempleProxy@1")) {
            assertTrue("$capability is implemented and must stay advertised", capability in supported)
        }
        for (shape in listOf("occluder.faceMesh@1", "occluder.ellipsoid@1", "occluder.box@1")) {
            assertTrue("$shape is implemented and must stay advertised", shape in supported)
        }

        // Every feature the reference packages require must negotiate successfully.
        for (pkg in referencePackages) {
            val json = JSONObject(File(resolveFilterDir(pkg), "manifest.json").readText())
            val requires = json.optJSONObject("requires") ?: continue
            val features = requires.optJSONArray("features") ?: continue
            for (i in 0 until features.length()) {
                val feature = features.getString(i)
                assertTrue(
                    "Reference package '$pkg' requires unsupported feature '$feature'",
                    CapabilityRegistry.isFeatureSupported(feature)
                )
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 6. Per-package baseline for the 11 reference filters
    // ---------------------------------------------------------------------------------------------

    @Test
    fun testReferencePackageBaselineMatchesCommittedFile() {
        val generated = buildReferenceBaseline()
        val file = resolveBaselineFile()

        if (!file.exists()) {
            file.parentFile?.mkdirs()
            file.writeText(generated)
            println("Phase 0 baseline bootstrapped at ${file.absolutePath}; re-run to verify.")
            assertTrue("Baseline file must exist after bootstrap", file.exists())
            return
        }

        assertEquals(
            "Reference-package behaviour drifted from the committed Phase 0 baseline " +
                "(${file.path}). If the change is intended, regenerate the baseline and the " +
                "docs/phase0_reference_baseline.md table.",
            file.readText().replace("\r\n", "\n").trim(),
            generated.replace("\r\n", "\n").trim()
        )
    }

    @Test
    fun testReferenceBaselineCoversAllElevenPackages() {
        val baseline = buildReferenceBaseline()
        for (pkg in referencePackages) {
            assertTrue(
                "Baseline must contain a section for '$pkg'",
                baseline.contains("[$pkg]")
            )
        }
        assertEquals("Baseline must cover exactly the 11 reference filters", 11, referencePackages.size)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun trackedSnapshot(landmarks: FloatArray): FaceGeometrySnapshot =
        FaceGeometrySnapshot(
            timestampNs = 1_000L,
            imageWidth = 640,
            imageHeight = 480,
            rotationDegrees = 0,
            isFrontCamera = true,
            isTracking = true,
            landmarks = landmarks,
            rawPoseMatrix = FloatArray(16) { if (it % 5 == 0) 1f else 0f },
            blendshapes = emptyMap(),
            modelSha256 = FaceGeometrySnapshot.EXPECTED_MODEL_SHA256
        )

    /** Minimal valid canonical manifest with a single sprite node. */
    private fun canonicalManifest(nodeAnchor: String, rotationFollow: String): JSONObject {
        return JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "phase0_test_pkg",
              "name": "Phase 0 Test",
              "version": "1.0.0",
              "assets": [ { "id": "tex", "type": "image", "path": "tex.png" } ],
              "materials": {
                "mat_sprite": {
                  "template": "unlit@1",
                  "params": { "map": "tex" }
                }
              },
              "nodes": [
                {
                  "id": "prop",
                  "type": "sprite",
                  "anchor": "$nodeAnchor",
                  "material": "mat_sprite",
                  "asset": "tex",
                  "transform": { "rotationFollow": "$rotationFollow" }
                }
              ]
            }
            """.trimIndent()
        )
    }

    private fun resolveFilterDir(filterName: String): File {
        val candidates = listOf(
            File("app/src/main/assets/filters", filterName),
            File("src/main/assets/filters", filterName),
            File("../app/src/main/assets/filters", filterName)
        )
        val dir = candidates.firstOrNull { it.exists() && it.isDirectory }
        assertNotNull("Filter directory for '$filterName' must exist", dir)
        return dir!!
    }

    private fun resolveBaselineFile(): File {
        // Prefer the resource root that actually exists for the current test working directory
        // (Gradle may run tests with the repo root or the `app` module as cwd).
        val roots = listOf(
            File("app/src/test/resources"),
            File("src/test/resources"),
            File("../app/src/test/resources")
        )
        val root = roots.firstOrNull { it.isDirectory } ?: roots.first()
        return File(root, "phase0_reference_baseline.txt")
    }

    /**
     * Deterministic, human-diffable fingerprint of every reference package's compiled behaviour:
     * resolved anchors, occluder shapes/radii, sprite size/pivot, material blend and depth state,
     * tier/effect requirements and the pass-graph order.
     */
    private fun buildReferenceBaseline(): String {
        val sb = StringBuilder()
        sb.append("# Xelvic Phase 0 reference-package baseline — generated by ")
            .append("Phase0ContractLockUnitTest; do not hand-edit.\n")
        sb.append("# Columns: node <index>|<id>|<type>|anchor|rotFollow|shape|radii|size|pivot|")
            .append("mat|blend|depthTest|depthWrite|doubleSided\n")
        sb.append("# passes: <id>:<stageKind>:<blendMode>@<scaleFactor>\n")

        for (pkg in referencePackages) {
            val dir = resolveFilterDir(pkg)
            val json = JSONObject(File(dir, "manifest.json").readText())
            val validation = PackageValidator.validateManifest(json)
            assertTrue("'$pkg' must pass validation: ${validation.errorReason}", validation.isValid)

            val effect = Compiler.compile(json, dir)
            sb.append("\n[${effect.packageId}] schema=${effect.schemaVersion} nodes=${effect.nodes.size}")
                .append(" requiresPose=${effect.requiresPose}")
                .append(" requiresBlendshapes=${effect.requiresBlendshapes}")
                .append(" requiresIris=${effect.requiresIris}")
                .append(" requestedBlendshapes=${effect.requestedBlendshapes.sorted().joinToString(",")}")
                .append(" requiredLandmarkCount=${effect.requiredLandmarkCount}")
                .append('\n')

            for (n in effect.nodes) {
                val m = n.materialId?.let { effect.materials[it] }
                sb.append("  node ").append(n.index).append('|').append(n.id).append('|').append(n.type)
                sb.append("|anchor=").append(n.anchor ?: "-")
                sb.append("|rotFollow=").append(n.rotationFollow)
                sb.append("|shape=").append(if (n.type == "occluder") (n.occluderShape ?: "-") else "-")
                sb.append("|radii=").append(formatFloats(n.radiiFW))
                sb.append("|size=").append(if (n.type == "sprite") {
                    formatFloat(n.spriteWidthFW) + "x" + formatFloat(n.spriteHeightFW)
                } else "-")
                sb.append("|pivot=").append(if (n.type == "sprite") formatFloats(n.spritePivot) else "-")
                sb.append("|mat=").append(m?.template ?: "-")
                sb.append("|blend=").append(m?.blend ?: "-")
                sb.append("|depthTest=").append(m?.depthTest?.toString() ?: "-")
                sb.append("|depthWrite=").append(m?.depthWrite?.toString() ?: "-")
                sb.append("|doubleSided=").append(m?.doubleSided?.toString() ?: "-")
                sb.append('\n')
            }

            val passes = effect.passGraph.passes.joinToString(",") {
                "${it.id}:${it.stageKind}:${it.blendMode}@${formatFloat(it.scaleFactor)}"
            }
            sb.append("  passes=").append(passes).append('\n')
        }
        return sb.toString()
    }

    private fun formatFloat(v: Float): String = String.format(Locale.US, "%.4f", v)

    private fun formatFloats(values: FloatArray?): String =
        if (values == null) "-" else values.joinToString(",") { formatFloat(it) }
}
