package com.example

import android.opengl.GLES30
import android.opengl.Matrix
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.AntiAliasingMode
import com.example.engine.render.AstcSupport
import com.example.engine.render.PostRenderer
import com.example.engine.render.RenderGraph
import com.example.engine.render.RtPool
import com.example.engine.scene.CompiledEffect
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 8 R6 — runtime hardening: RT budget + pass-graph validation, FP16 named targets and
 * post ping-pong, RT/AA telemetry, governor AA demotion, GLES 3.0 install guard and ASTC container
 * support.
 *
 * OIT and sRGB remain documented R6 remainder (see `docs/category8_r6_hardening.md`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R6HardeningUnitTest {

    private companion object {
        const val SCENE = "\$scene"
    }

    // ---------------------------------------------------------------------------------------------
    // 1. Validator: FP16 named targets + RT budget
    // ---------------------------------------------------------------------------------------------

    @Test
    fun validator_enforcesFp16NamedTargetsAndRtBudget() {
        assertTrue(
            PackageValidator.validateManifest(
                rtManifest("""[ { "id": "hdr", "format": "rgba16f", "resolutionScale": 1.0 } ]""")
            ).isValid
        )
        assertFails(
            rtManifest("""[ { "id": "$SCENE", "format": "rgba16f" } ]"""),
            "only supported on named render targets"
        )
        assertFails(
            rtManifest("""[ { "id": "hdr", "format": "rg16f" } ]"""),
            "rg16f"
        )

        val fullResTargets = (0 until 8).joinToString(",") {
            """{ "id": "t$it", "format": "rgba16f", "resolutionScale": 1.0, "depthBuffer": "forceOn" }"""
        }
        assertFails(
            rtManifest("[$fullResTargets]"),
            "budget"
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Validator: pass graph cycles and ambiguous writes
    // ---------------------------------------------------------------------------------------------

    @Test
    fun validator_rejectsPassCyclesAndAmbiguousWrites() {
        assertFails(
            passManifest(
                """
                [ { "id": "p0", "stage": "custom", "template": "post.grain@1",
                    "reads": ["$SCENE", "${'$'}rt:b"], "writes": "${'$'}rt:a" },
                  { "id": "p1", "stage": "custom", "template": "post.grain@1",
                    "reads": ["${'$'}rt:a"], "writes": "${'$'}rt:b" } ]
                """.trimIndent()
            ),
            "cycle"
        )
        assertFails(
            passManifest(
                """
                [ { "id": "p0", "stage": "custom", "template": "post.grain@1", "writes": "${'$'}rt:a" },
                  { "id": "p1", "stage": "custom", "template": "post.grain@1", "writes": "${'$'}rt:a" } ]
                """.trimIndent()
            ),
            "already written"
        )
        assertTrue(
            PackageValidator.validateManifest(
                passManifest(
                    """
                    [ { "id": "p0", "stage": "custom", "template": "post.grain@1",
                        "writes": "${'$'}rt:a" },
                      { "id": "p1", "stage": "custom", "template": "post.grain@1",
                        "reads": ["${'$'}rt:a"], "writes": "${'$'}rt:b" } ]
                    """.trimIndent()
                )
            ).isValid
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 3. RtPool FP16 accounting
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rtPool_fp16ByteAccounting() {
        val pool = RtPool()
        val fp16 = pool.acquireNamed(
            name = "\$rt:f16",
            baseWidth = 64,
            baseHeight = 64,
            format = RtPool.RtFormat.RGBA16F,
            scaleFactor = 1.0f,
            withDepth = true
        )
        assertEquals(64L * 64L * 8L + 64L * 64L * 4L, fp16.byteSize)

        val rg16 = pool.acquireNamed(
            name = "\$rt:rg16",
            baseWidth = 64,
            baseHeight = 64,
            format = RtPool.RtFormat.RG16F,
            scaleFactor = 1.0f
        )
        assertEquals(64L * 64L * 4L, rg16.byteSize)

        pool.releaseAll()
        assertEquals(0, pool.totalAllocatedTargets)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Post ping-pong format selection
    // ---------------------------------------------------------------------------------------------

    @Test
    fun postPingPongFormat_matchesTargetInternalFormat() {
        assertEquals(GLES30.GL_RGBA16F, PostRenderer.pingPongFormatFor(GLES30.GL_RGBA16F))
        assertEquals(GLES30.GL_RGBA8, PostRenderer.pingPongFormatFor(GLES30.GL_RGBA8))
        assertEquals(GLES30.GL_RGBA8, PostRenderer.pingPongFormatFor(GLES30.GL_R8))
    }

    // ---------------------------------------------------------------------------------------------
    // 5. RT/AA telemetry
    // ---------------------------------------------------------------------------------------------

    @Test
    fun renderGraph_diagnosticsSnapshot_reportsAaAndTargets() {
        val taaGraph = render(taaManifest(), sceneMsaaSamples = 1)
        val taa = taaGraph.diagnosticsSnapshot()
        assertEquals(AntiAliasingMode.TAA, taa.antiAliasing)
        assertTrue(taa.taaActive)
        assertTrue(taa.toHudLine().contains("AA: TAA"))

        val msaaGraph = render(plainManifest(), sceneMsaaSamples = 4)
        val msaa = msaaGraph.diagnosticsSnapshot()
        assertEquals(AntiAliasingMode.MSAA, msaa.antiAliasing)
        assertEquals(4, msaa.sceneSamples)

        val off = render(plainManifest(), sceneMsaaSamples = 1).diagnosticsSnapshot()
        assertEquals(AntiAliasingMode.DISABLED, off.antiAliasing)
        assertTrue(off.toHudLine().startsWith("RTs:"))
    }

    // ---------------------------------------------------------------------------------------------
    // 6. GLES 3.0 install guard
    // ---------------------------------------------------------------------------------------------

    @Test
    fun manifest_declaresGles30Feature() {
        val manifest = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        ).firstOrNull { it.exists() }
        assertNotNull("AndroidManifest.xml must be readable from the test working dir", manifest)
        val text = manifest!!.readText()
        assertTrue("Manifest must require GLES 3.0", text.contains("android:glEsVersion=\"0x00030000\""))
        assertTrue(text.contains("android:required=\"true\""))
    }

    // ---------------------------------------------------------------------------------------------
    // 7. ASTC container support
    // ---------------------------------------------------------------------------------------------

    @Test
    fun astcSupport_parsesHeaderAndMapsBlocks() {
        val header = astcHeader(blockX = 4, blockY = 4, width = 64, height = 32)
        val info = AstcSupport.parseHeader(header)
        assertNotNull(info)
        assertEquals(4, info!!.blockX)
        assertEquals(4, info.blockY)
        assertEquals(64, info.width)
        assertEquals(32, info.height)
        assertEquals(0x93B0, info.internalFormat)
        assertEquals(2048, info.dataByteSize)
        assertEquals(64L * 32L * 4L, AstcSupport.decodedByteSize(info))

        assertEquals(0x93B4, AstcSupport.parseHeader(astcHeader(6, 6, 16, 16))!!.internalFormat)
        assertNull("Unsupported 3x3 block footprint", AstcSupport.parseHeader(astcHeader(3, 3, 8, 8)))
        assertNull(AstcSupport.parseHeader(ByteArray(4)))
        val badMagic = astcHeader(4, 4, 8, 8).apply { this[0] = 0 }
        assertNull(AstcSupport.parseHeader(badMagic))
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun compile(manifest: JSONObject): CompiledEffect = Compiler.compile(manifest, File("."))

    private fun render(manifest: JSONObject, sceneMsaaSamples: Int): RenderGraph {
        val effect = compile(manifest)
        val evaluator = SceneEvaluator()
        val face = trackingFaceState()
        effect.signalBus.evaluate(face, 0.5f)
        evaluator.evaluate(effect, face, effect.propertySlots)
        val graph = RenderGraph()
        graph.render(
            effect = effect,
            faceState = face,
            evaluator = evaluator,
            viewportWidth = 64,
            viewportHeight = 64,
            sceneFboId = 222,
            sceneColorTexId = 333,
            sceneMsaaFboId = if (sceneMsaaSamples > 1) 111 else 0,
            sceneMsaaSamples = sceneMsaaSamples
        )
        return graph
    }

    private fun assertFails(manifest: JSONObject, fragment: String) {
        val result = PackageValidator.validateManifest(manifest)
        assertFalse("Expected failure for '$fragment'", result.isValid)
        assertTrue(
            "Error must contain '$fragment', was: ${result.errorReason}",
            result.errorReason!!.contains(fragment)
        )
    }

    private fun rtManifest(renderTargets: String): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "com.xelvic.test.category8.r6.rt",
          "name": "R6 RT budget",
          "version": "1.0.0",
          "nodes": [ { "id": "sprite", "type": "sprite", "anchor": "eye_left" } ],
          "renderGraph": {
            "layers": ["default"],
            "renderTargets": $renderTargets,
            "cameras": [ { "id": "main", "layers": ["default"], "target": "$SCENE" } ]
          }
        }
        """.trimIndent()
    )

    private fun passManifest(passes: String): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "com.xelvic.test.category8.r6.passes",
          "name": "R6 pass graph",
          "version": "1.0.0",
          "nodes": [ { "id": "sprite", "type": "sprite", "anchor": "eye_left" } ],
          "passes": $passes
        }
        """.trimIndent()
    )

    private fun plainManifest(): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "com.xelvic.test.category8.r6.plain",
          "name": "R6 plain",
          "version": "1.0.0",
          "nodes": [ { "id": "sprite", "type": "sprite", "anchor": "eye_left" } ]
        }
        """.trimIndent()
    )

    private fun taaManifest(): JSONObject = JSONObject(
        """
        {
          "schema": "xfilter/3",
          "id": "com.xelvic.test.category8.r6.taa",
          "name": "R6 TAA",
          "version": "1.0.0",
          "nodes": [ { "id": "sprite", "type": "sprite", "anchor": "eye_left" } ],
          "renderGraph": {
            "layers": ["default"],
            "renderTargets": [
              { "id": "$SCENE", "format": "rgba8", "depthBuffer": "forceOn",
                "depthTexture": true, "antialiasing": "taa" }
            ],
            "cameras": [ { "id": "main", "layers": ["default"], "target": "$SCENE" } ]
          }
        }
        """.trimIndent()
    )

    private fun astcHeader(blockX: Int, blockY: Int, width: Int, height: Int): ByteArray {
        val bytes = ByteArray(16)
        bytes[0] = 0x13
        bytes[1] = 0xAB.toByte()
        bytes[2] = 0xA1.toByte()
        bytes[3] = 0x5C
        bytes[4] = blockX.toByte()
        bytes[5] = blockY.toByte()
        bytes[6] = 1
        write24(bytes, 7, width)
        write24(bytes, 10, height)
        write24(bytes, 13, 1)
        return bytes
    }

    private fun write24(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value shr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value shr 16) and 0xFF).toByte()
    }

    private fun trackingFaceState(): FaceState {
        val landmarks = FloatArray(478 * 3) { 0.5f }
        val pose = FloatArray(16)
        Matrix.setIdentityM(pose, 0)
        pose[14] = -0.55f
        return FaceState.EMPTY.copy(
            timestampNs = 100_000_000L,
            lifecycle = FaceLifecycle.State.TRACKING,
            fadeWeight = 1.0f,
            isVisible = true,
            poseMatrix = pose,
            faceWidth = 0.16f,
            landmarks = landmarks,
            blendshapes = emptyMap(),
            imageWidth = 64,
            imageHeight = 64,
            isFrontCamera = true
        )
    }
}