package com.example

import android.opengl.GLES30
import android.opengl.Matrix
import com.example.engine.governor.TierPolicy
import com.example.engine.pkg.Compiler as EffectCompiler
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.GlDepthFormat
import com.example.engine.render.ModelRenderer
import com.example.engine.render.PassGraph
import com.example.engine.render.PassNode
import com.example.engine.render.PassStageKind
import com.example.engine.render.PostRenderer
import com.example.engine.render.RenderGraph
import com.example.engine.render.RenderTargetRef
import com.example.engine.render.RtPool
import com.example.engine.scene.PropertySlots
import com.example.engine.scene.SceneEvaluator
import com.example.engine.signal.FaceLifecycle
import com.example.engine.signal.FaceState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale

/**
 * Category 8 R0 — "Contract lock and baseline" for the Snap Category 6 render-target audit
 * (`docs/category8_snap6_render_audit.md`, Phase R0).
 *
 * This class adds no rendering behaviour. It pins:
 * 1. the canonical nine-stage [PassGraph] contract (ids, stages, templates, reads, writes, scale, blend);
 * 2. the `$camera` / `$scene` / `$output` / `$mask:<id>` / `$rt:<name>` reference grammar;
 * 3. the [RtPool] format/scale/depth-attachment contract;
 * 4. the implicit perspective-camera / `default` layer / `$scene` target contract that R1 must preserve;
 * 5. the data-driven pass enable/scale/parameter-precedence contract;
 * 6. the allow-listed post-effect registry used by `CUSTOM_PASS` nodes;
 * 7. a committed per-package compiled-render baseline for the 11 reference filters, asserted for drift.
 *
 * The baseline golden file is written on first run (when absent) and compared thereafter. Any
 * intended change to the compiled render contract must delete and regenerate it, exactly as
 * `Phase0ContractLockUnitTest` does for the geometry baseline.
 *
 * JVM/Robolectric only: GL calls are stubbed, so these tests lock contracts and compilation, not
 * on-device pixels. Device golden capture remains an R0 release gate documented in
 * `docs/category8_r0_contract_lock.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8R0ContractLockUnitTest {

    /** The 11 reference filters used by the geometry baseline; reuse them for render drift. */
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

    /** Expected canonical-pass shape used by [canonicalPassGraphContract_isExactAndStable]. */
    private data class ExpectedPass(
        val id: String,
        val stage: PassStageKind,
        val template: String,
        val reads: List<String>,
        val writes: String,
        val scale: Float,
        val blend: String
    )

    // ---------------------------------------------------------------------------------------------
    // 1. Canonical nine-stage PassGraph
    // ---------------------------------------------------------------------------------------------

    @Test
    fun canonicalPassGraphContract_isExactAndStable() {
        val graph = PassGraph.defaultCanonical9StageGraph()
        assertFalse("The default graph is the canonical graph, not a custom manifest graph", graph.isCustomManifestGraph)

        val expected = listOf(
            ExpectedPass(
                "camera_frame", PassStageKind.CAMERA_FRAME, "camera.input@1",
                listOf("\$camera"), "\$scene", 1.0f, "none"
            ),
            ExpectedPass(
                "camera_pixel_passes", PassStageKind.CAMERA_PIXEL_PASSES, "camera.pixelPasses@1",
                listOf("\$camera", "\$mask:regions"), "\$scene", 1.0f, "alpha"
            ),
            ExpectedPass(
                "clear_depth", PassStageKind.CLEAR_DEPTH, "scene.clearDepth@1",
                emptyList(), "\$scene", 1.0f, "none"
            ),
            ExpectedPass(
                "occluders", PassStageKind.OCCLUDERS, "scene.occluders@1",
                listOf("\$scene"), "\$scene", 1.0f, "none"
            ),
            ExpectedPass(
                "opaque_nodes", PassStageKind.OPAQUE_NODES, "scene.opaque@1",
                listOf("\$scene"), "\$scene", 1.0f, "none"
            ),
            ExpectedPass(
                "transparent_nodes", PassStageKind.TRANSPARENT_NODES, "scene.transparent@1",
                listOf("\$scene"), "\$scene", 1.0f, "alpha"
            ),
            ExpectedPass(
                "post_nodes", PassStageKind.POST_NODES, "post.chain@1",
                listOf("\$scene"), "\$scene", 1.0f, "none"
            ),
            ExpectedPass(
                "overlay_nodes", PassStageKind.OVERLAY_NODES, "scene.overlays@1",
                listOf("\$scene"), "\$scene", 1.0f, "alpha"
            ),
            ExpectedPass(
                "final_output", PassStageKind.FINAL_OUTPUT, "scene.present@1",
                listOf("\$scene"), "\$output", 1.0f, "none"
            )
        )

        assertEquals("Canonical graph must remain nine stages", 9, graph.passes.size)
        assertEquals(expected.size, graph.passes.size)
        graph.passes.forEachIndexed { i, actual ->
            val e = expected[i]
            assertEquals("pass[$i].id", e.id, actual.id)
            assertEquals("pass[$i].stageKind", e.stage, actual.stageKind)
            assertEquals("pass[$i].templateId", e.template, actual.templateId)
            assertEquals("pass[$i].reads", e.reads, actual.reads)
            assertEquals("pass[$i].writes", e.writes, actual.writes)
            assertEquals("pass[$i].scaleFactor", e.scale, actual.scaleFactor, 1e-6f)
            assertEquals("pass[$i].blendMode", e.blend, actual.blendMode)
            assertTrue("pass[$i] must be enabled by default", actual.enabledByDefault)
            assertTrue("pass[$i] must parse its reads", actual.parsedReads.size == e.reads.size)
        }

        // Absent or empty `passes` must fall back to the canonical graph, never an empty graph.
        assertEquals(9, PassGraph.compileFromJson(null).passes.size)
        assertEquals(9, PassGraph.compileFromJson(JSONArray()).passes.size)
        assertFalse(PassGraph.compileFromJson(null).isCustomManifestGraph)
    }

    /** Expected parse result used by [renderTargetReferenceGrammar_isExactAndStable]. */
    private data class RefCase(
        val raw: String,
        val kind: RenderTargetRef.TargetKind,
        val identifier: String,
        val normalizedRaw: String
    )

    // ---------------------------------------------------------------------------------------------
    // 2. Render-target reference grammar
    // ---------------------------------------------------------------------------------------------

    @Test
    fun renderTargetReferenceGrammar_isExactAndStable() {
        val cases = listOf(
            RefCase("\$camera", RenderTargetRef.TargetKind.CAMERA, "camera", "\$camera"),
            RefCase("\$scene", RenderTargetRef.TargetKind.SCENE, "scene", "\$scene"),
            RefCase("\$output", RenderTargetRef.TargetKind.OUTPUT, "output", "\$output"),
            RefCase("\$mask:skin", RenderTargetRef.TargetKind.MASK, "skin", "\$mask:skin"),
            RefCase("\$mask:", RenderTargetRef.TargetKind.MASK, "default", "\$mask:default"),
            RefCase("\$rt:blurTemp", RenderTargetRef.TargetKind.NAMED_RT, "blurTemp", "\$rt:blurTemp"),
            RefCase("\$rt:", RenderTargetRef.TargetKind.NAMED_RT, "temp", "\$rt:temp"),
            // Unprefixed names are accepted as named render targets for the legacy manifest path.
            RefCase("blurTemp", RenderTargetRef.TargetKind.NAMED_RT, "blurTemp", "\$rt:blurTemp"),
            RefCase("\$anything", RenderTargetRef.TargetKind.NAMED_RT, "anything", "\$rt:anything")
        )

        for (c in cases) {
            val parsed = RenderTargetRef.parse(c.raw)
            assertEquals("kind for '${c.raw}'", c.kind, parsed.kind)
            assertEquals("identifier for '${c.raw}'", c.identifier, parsed.identifier)
            assertEquals("normalized raw for '${c.raw}'", c.normalizedRaw, parsed.raw)
        }

        // Whitespace is trimmed, not silently accepted as part of the identifier.
        val trimmed = RenderTargetRef.parse("  \$rt:glow  ")
        assertEquals("\$rt:glow", trimmed.raw)
        assertEquals("glow", trimmed.identifier)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. RtPool contract: formats, scales, sizing, depth accounting, lifetime
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rtPoolFormatScaleAndDepthContract_isExactAndStable() {
        assertEquals(4, RtPool.RtFormat.RGBA8.bytesPerPixel)
        assertEquals(1, RtPool.RtFormat.R8.bytesPerPixel)

        assertEquals(1.0f, RtPool.RtScale.FULL.factor, 1e-6f)
        assertEquals(0.5f, RtPool.RtScale.HALF.factor, 1e-6f)
        assertEquals(0.25f, RtPool.RtScale.QUARTER.factor, 1e-6f)
        assertEquals(RtPool.RtScale.QUARTER, RtPool.RtScale.fromFactor(0.30f))
        assertEquals(RtPool.RtScale.HALF, RtPool.RtScale.fromFactor(0.31f))
        assertEquals(RtPool.RtScale.HALF, RtPool.RtScale.fromFactor(0.65f))
        assertEquals(RtPool.RtScale.FULL, RtPool.RtScale.fromFactor(0.66f))

        val pool = RtPool()
        assertEquals("Scale is clamped to [0.125, 1.0]", 135, pool.computeScaledDimension(1080, 0.125f))
        assertEquals("Scale is clamped to [0.125, 1.0]", 480, pool.computeScaledDimension(1920, 0.25f))
        assertEquals(1, pool.computeScaledDimension(1, 0.125f))
        assertEquals(1080, pool.computeScaledDimension(1080, 2.0f))

        // Named R8 half-res mask: 540 x 960 x 1 byte.
        val mask = pool.acquireNamed(
            name = "\$mask:skin",
            baseWidth = 1080,
            baseHeight = 1920,
            format = RtPool.RtFormat.R8,
            scaleFactor = 0.5f
        )
        assertEquals(540, mask.width)
        assertEquals(960, mask.height)
        assertEquals(540L * 960L, mask.byteSize)

        // Depth attachment contract: D24 renderbuffer costs 4 bytes/pixel and is accounted for.
        val depthRt = pool.acquireNamed(
            name = "\$rt:depthProbe",
            baseWidth = 100,
            baseHeight = 200,
            format = RtPool.RtFormat.RGBA8,
            scaleFactor = 1.0f,
            withDepth = true
        )
        assertEquals(100, depthRt.width)
        assertEquals(200, depthRt.height)
        assertEquals("colour (100*200*4) + D24 depth (100*200*4)", 160_000L, depthRt.byteSize)
        assertTrue("A withDepth target must record the depth-attachment contract", depthRt.withDepth)

        // A colour-only target is the control: the difference is exactly one D24 plane. The live
        // renderbuffer handle is GL-thread/device state and is deliberately not asserted on the JVM.
        val colorOnly = pool.acquireNamed(
            name = "\$rt:colorOnlyProbe",
            baseWidth = 100,
            baseHeight = 200,
            format = RtPool.RtFormat.RGBA8,
            scaleFactor = 1.0f,
            withDepth = false
        )
        assertFalse("A colour-only target must not request depth", colorOnly.withDepth)
        assertEquals("Colour-only target is colour bytes only", 80_000L, colorOnly.byteSize)
        assertEquals(
            "Depth adds exactly one D24 plane",
            colorOnly.byteSize + 100L * 200L * GlDepthFormat.BYTES_PER_PIXEL,
            depthRt.byteSize
        )
        assertEquals(
            "Depth byte accounting is tied to GlDepthFormat",
            GLES30.GL_DEPTH_COMPONENT24,
            GlDepthFormat.INTERNAL_FORMAT
        )
        assertEquals(4, GlDepthFormat.BYTES_PER_PIXEL)

        // Named targets persist across endFrame(); temporary targets are recycled.
        val allocationBefore = pool.allocationCount
        pool.endFrame()
        val maskAgain = pool.acquireNamed(
            name = "\$mask:skin",
            baseWidth = 1080,
            baseHeight = 1920,
            format = RtPool.RtFormat.R8,
            scaleFactor = 0.5f
        )
        assertEquals("Named targets persist across endFrame", mask.poolSlotId, maskAgain.poolSlotId)
        assertEquals("Named re-acquire must not allocate", allocationBefore, pool.allocationCount)

        val tempA = pool.acquireTemp(1080, 1920, RtPool.RtFormat.RGBA8, 0.5f, debugLabel = "a")
        val allocationsAfterFirstTemp = pool.allocationCount
        pool.endFrame()
        val tempA2 = pool.acquireTemp(1080, 1920, RtPool.RtFormat.RGBA8, 0.5f, debugLabel = "a")
        assertEquals("Temporary targets are recycled after endFrame", tempA.poolSlotId, tempA2.poolSlotId)
        assertEquals("Temp reuse must not allocate", allocationsAfterFirstTemp, pool.allocationCount)

        // A different size/format reallocates the named target rather than aliasing it.
        val resized = pool.acquireNamed(
            name = "\$mask:skin",
            baseWidth = 1080,
            baseHeight = 1920,
            format = RtPool.RtFormat.R8,
            scaleFactor = 0.25f
        )
        assertEquals(270, resized.width)
        assertEquals(480, resized.height)
        assertTrue("A size change must allocate a new slot", resized.poolSlotId != mask.poolSlotId)

        pool.releaseAll()
        assertEquals(0, pool.totalAllocatedTargets)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Implicit camera / layer / scene-target contract at runtime
    // ---------------------------------------------------------------------------------------------

    @Test
    fun implicitCameraLayerAndSceneTargetContract_isStable() {
        val effect = compileSyntheticNineStageEffect()
        assertFalse(effect.passGraph.isCustomManifestGraph)
        assertEquals(9, effect.passGraph.passes.size)

        val evaluator = SceneEvaluator()
        val renderGraph = RenderGraph()
        val faceState = createTrackingFaceState()

        effect.signalBus.evaluate(faceState, 0.5f)
        effect.behaviorRunner.step(0.016f, effect.signalBus, faceState, effect.propertySlots, 500L)
        evaluator.evaluate(effect, faceState, effect.propertySlots)
        renderGraph.render(effect, faceState, evaluator, 1080, 1920)

        assertEquals(
            listOf(
                RenderGraph.RenderPass.CAMERA_FRAME,
                RenderGraph.RenderPass.CAMERA_PIXEL_PASSES,
                RenderGraph.RenderPass.CLEAR_DEPTH,
                RenderGraph.RenderPass.OCCLUDERS,
                RenderGraph.RenderPass.OPAQUE_NODES,
                RenderGraph.RenderPass.TRANSPARENT_NODES,
                RenderGraph.RenderPass.POST_NODES,
                RenderGraph.RenderPass.OVERLAY_NODES,
                RenderGraph.RenderPass.FINAL_OUTPUT
            ),
            renderGraph.lastPassOrder
        )
        assertEquals(
            listOf(
                PassGraph.PASS_ID_CAMERA_FRAME,
                PassGraph.PASS_ID_CAMERA_PIXEL,
                PassGraph.PASS_ID_CLEAR_DEPTH,
                PassGraph.PASS_ID_OCCLUDERS,
                PassGraph.PASS_ID_OPAQUE,
                PassGraph.PASS_ID_TRANSPARENT,
                PassGraph.PASS_ID_POST,
                PassGraph.PASS_ID_OVERLAY,
                PassGraph.PASS_ID_FINAL_OUTPUT
            ),
            renderGraph.lastExecutedPassNodeIds
        )

        // One node per render stage; this is the current implicit camera/layer/target mapping.
        assertEquals(1, renderGraph.lastRenderedCameraPixelCount)
        assertEquals(1, renderGraph.lastRenderedOccluderCount)
        assertEquals(1, renderGraph.lastRenderedOpaqueCount)
        assertEquals(1, renderGraph.lastRenderedTransparentCount)
        assertEquals(1, renderGraph.lastRenderedPostCount)
        assertEquals(1, renderGraph.lastRenderedOverlayCount)

        assertEquals(
            listOf(
                "face_paint", "head_occ", "frame_prop",
                "alpha_lens", "warm_grade", "frame_overlay"
            ),
            renderGraph.lastRenderedNodeIds
        )

        assertEquals(9, renderGraph.lastExecutedPassRecords.size)
        for (record in renderGraph.lastExecutedPassRecords) {
            assertEquals(
                "All canonical passes run at full scale (${record.passId})",
                1.0f,
                record.effectiveScaleFactor,
                1e-6f
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Pass enable / scale / parameter-precedence contract
    // ---------------------------------------------------------------------------------------------

    @Test
    fun passEnableScaleAndParameterPrecedenceContract_isStable() {
        val pass = PassNode(
            id = "beauty_pass",
            stageKind = PassStageKind.CUSTOM_PASS,
            templateId = "post.grain@1",
            reads = listOf("\$scene", "\$mask:skin"),
            writes = "\$rt:beauty",
            scaleFactor = 0.5f,
            params = linkedMapOf("x" to 1f, "y" to 2f)
        )
        val graph = PassGraph(listOf(pass), isCustomManifestGraph = true)

        val tierC = TierPolicy.EffectiveTierConfig(
            tierId = "C",
            showNodes = emptySet(),
            hideNodes = emptySet(),
            disabledBehaviors = emptySet(),
            textureMaxSize = 512,
            disabledPasses = setOf("beauty_pass"),
            passScaleOverrides = mapOf("beauty_pass" to 0.25f),
            paramOverrides = mapOf("pass:beauty_pass.x" to 2f)
        )

        assertFalse(
            "A tier-disabled pass must not execute",
            graph.isPassEnabledInTier(pass, tierC)
        )
        assertFalse(
            "enabledByDefault=false must disable a pass regardless of tier",
            graph.isPassEnabledInTier(pass.copy(enabledByDefault = false), null)
        )
        assertTrue("A pass enabled by default runs without a tier", graph.isPassEnabledInTier(pass, null))

        assertEquals(
            "Tier scale override wins over the pass scale",
            0.25f,
            graph.resolveEffectiveScale(pass, tierC),
            1e-6f
        )
        assertEquals(
            "Pass scale is clamped to [0.125, 1.0]",
            0.125f,
            graph.resolveEffectiveScale(pass.copy(scaleFactor = 0.01f), null),
            1e-6f
        )
        assertEquals(
            "Pass scale is clamped to [0.125, 1.0]",
            1.0f,
            graph.resolveEffectiveScale(pass.copy(scaleFactor = 2f), null),
            1e-6f
        )

        // Precedence: compiled params -> tier override -> dynamic PropertySlots binding.
        val slots = PropertySlots(nodeCount = 0).apply {
            setDynamicParam("pass:beauty_pass.x", 3f)
        }
        val resolved = graph.resolvePassParams(pass, slots, tierC)
        assertEquals("Dynamic slot wins over tier and compiled value", 3f, resolved["x"]!!, 1e-6f)
        assertEquals("Untouched compiled param is preserved", 2f, resolved["y"]!!, 1e-6f)

        val tierOnly = graph.resolvePassParams(pass, null, tierC)
        assertEquals("Tier wins over compiled value", 2f, tierOnly["x"]!!, 1e-6f)
    }

    // ---------------------------------------------------------------------------------------------
    // 6. CUSTOM_PASS post-effect registry contract
    // ---------------------------------------------------------------------------------------------

    @Test
    fun postEffectRegistryContract_isExactAndStable() {
        assertEquals(
            setOf(
                "colorGrade", "blur", "skinSoften", "bilateral", "softFocus",
                "warp", "colorMatrix", "vignette", "lut", "grain", "sharpen",
                "depthFade"
            ),
            PostRenderer.SUPPORTED_EFFECTS
        )
        assertTrue(PostRenderer.ALLOW_LISTED_EFFECTS.containsAll(listOf("colorGrade", "blur", "skinSoften")))

        // normalizeEffectName strips only the `@1` suffix; template prefixes are stripped by callers.
        assertEquals("post.colorGrade", PostRenderer.normalizeEffectName("post.colorGrade@1"))
        assertEquals("colorGrade", PostRenderer.normalizeEffectName(" colorGrade "))
        assertTrue(PostRenderer.isEffectSupported("bilateral"))
        assertFalse("Custom GLSL is not a supported effect", PostRenderer.isEffectSupported("customShader"))
        assertEquals("post.grain@1", PostRenderer.getCapabilityForEffect("grain"))

        val lutDefaults = PostRenderer.getDefaultParamsForEffect("lut")
        assertEquals(1f, lutDefaults["amount"]!!, 1e-6f)
        assertEquals(64f, lutDefaults["gridSize"]!!, 1e-6f)
        assertEquals(1f, lutDefaults["intensity"]!!, 1e-6f)

        val caps = PostRenderer.getCapabilities()
        assertTrue("node.post@1 must be advertised", "node.post@1" in caps)
        assertTrue("pass.lut@1 must be advertised", "pass.lut@1" in caps)
        assertTrue("post.grain@1 must be advertised", "post.grain@1" in caps)
    }

    // ---------------------------------------------------------------------------------------------
    // 7. Unknown top-level manifest fields still fail closed (R1 must add fields intentionally)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun unknownTopLevelManifestFieldFailsClosed() {
        val manifest = JSONObject(
            """
            {
              "schema": "xfilter/3",
              "id": "category8_r0_unknown_field",
              "name": "Category 8 R0 unknown field",
              "version": "1.0.0",
              "renderGraphr": { "cameras": [] },
              "nodes": []
            }
            """.trimIndent()
        )
        val result = PackageValidator.validateManifest(manifest)
        assertFalse("Unknown top-level fields must fail closed", result.isValid)
        assertTrue(
            "The error must name the offending field, was: ${result.errorReason}",
            result.errorReason!!.contains("renderGraphr")
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 8. Committed compiled-render baseline for the 11 reference packages
    // ---------------------------------------------------------------------------------------------

    @Test
    fun referencePackageRenderBaselineMatchesCommittedFile() {
        val generated = buildRenderBaseline()
        val file = resolveBaselineFile()

        if (!file.exists()) {
            file.parentFile?.mkdirs()
            file.writeText(generated)
            println("Category 8 R0 baseline bootstrapped at ${file.absolutePath}; re-run to verify.")
            assertTrue("Baseline file must exist after bootstrap", file.exists())
            return
        }

        assertEquals(
            "Compiled render contract drifted from the committed Category 8 R0 baseline " +
                "(${file.path}). If the change is intended, regenerate the baseline and " +
                "docs/category8_r0_render_baseline.md.",
            file.readText().replace("\r\n", "\n").trim(),
            generated.replace("\r\n", "\n").trim()
        )
    }

    @Test
    fun referencePackageRenderBaselineCoversAllPackagesAndContract() {
        val baseline = buildRenderBaseline()
        assertTrue("Baseline must contain the resource-contract section", baseline.contains("[__contract__]"))
        for (pkg in referencePackages) {
            assertTrue("Baseline must contain a section for '$pkg'", baseline.contains("[$pkg]"))
        }
        assertEquals("Baseline must cover exactly the 11 reference filters", 11, referencePackages.size)

        // Every reference package currently compiles against the canonical nine-stage graph.
        for (pkg in referencePackages) {
            val effect = EffectCompiler.compile(
                JSONObject(File(resolveFilterDir(pkg), "manifest.json").readText()),
                resolveFilterDir(pkg)
            )
            assertFalse("'$pkg' unexpectedly declares a custom pass graph", effect.passGraph.isCustomManifestGraph)
            assertEquals("'$pkg' must compile the canonical nine-stage graph", 9, effect.passGraph.passes.size)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun createTrackingFaceState(): FaceState {
        val landmarks = FloatArray(478 * 3)
        for (i in 0 until 478) {
            landmarks[i * 3] = 0.5f + (i % 11 - 5) * 0.01f
            landmarks[i * 3 + 1] = 0.5f + (i % 7 - 3) * 0.01f
            landmarks[i * 3 + 2] = -0.02f
        }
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
            imageWidth = 1080,
            imageHeight = 1920,
            isFrontCamera = true
        )
    }

    /**
     * One node per canonical render stage, using only engine-supported primitives. This is the
     * synthetic witness for the implicit camera/layer/scene-target contract.
     */
    private fun compileSyntheticNineStageEffect() = EffectCompiler.compile(
        JSONObject(
            """
            {
              "schemaVersion": "1.12.0",
              "id": "com.xelvic.test.category8.r0.implicit",
              "name": "Category 8 R0 implicit resource contract",
              "assets": [
                { "id": "paint_tex", "type": "image", "path": "assets/paint.png" }
              ],
              "materials": {
                "paint_mat": { "template": "faceTexture@1", "blend": "alpha", "params": { "map": "paint_tex", "opacity": 0.9 } },
                "prop_mat": { "template": "unlit@1", "blend": "opaque", "params": { "opacity": 1.0 } },
                "lens_mat": { "template": "unlit@1", "blend": "alpha", "params": { "opacity": 0.6 } }
              },
              "nodes": [
                { "id": "face_paint", "type": "faceMesh", "material": "paint_mat", "renderOrder": 0 },
                { "id": "head_occ", "type": "occluder", "shape": "faceMesh", "pushBackFW": 0.015 },
                { "id": "frame_prop", "type": "sprite", "anchor": "eye_center", "material": "prop_mat", "renderOrder": 1 },
                { "id": "alpha_lens", "type": "sprite", "anchor": "eye_left", "material": "lens_mat", "renderOrder": 2 },
                { "id": "warm_grade", "type": "post", "effect": "colorGrade", "params": { "warmth": 0.2, "intensity": 0.8 }, "renderOrder": 10 },
                { "id": "frame_overlay", "type": "overlay", "renderOrder": 20 }
              ]
            }
            """.trimIndent()
        ),
        File(".")
    )

    /**
     * Deterministic, human-diffable fingerprint of the compiled render contract:
     * canonical pass graph, per-package pass resources, node stage classification, and the
     * material depth/blend state that drives opaque vs transparent routing.
     */
    private fun buildRenderBaseline(): String {
        val sb = StringBuilder()
        sb.append("# Xelvic Category 8 R0 compiled-render baseline — generated by ")
            .append("Category8R0ContractLockUnitTest; do not hand-edit.\n")
        sb.append("# Implicit resources: camera=perspective layer=default target=\$scene depth=D24-renderbuffer.\n")
        sb.append("# pass <index>|<id>|<stageKind>|<templateId>|reads=<a+b>|writes|scale|blend|enabled\n")
        sb.append("# node <index>|<id>|<type>|stage=<stage>|mat|blend|depthTest|depthWrite|cull|doubleSided\n")

        val canonical = PassGraph.defaultCanonical9StageGraph()
        sb.append("\n[__contract__]\n")
        sb.append("  canonical.passIds=")
            .append(canonical.passes.joinToString(",") { it.id }).append('\n')
        sb.append("  canonical.stages=")
            .append(canonical.passes.joinToString(",") { it.stageKind.name }).append('\n')
        sb.append("  canonical.templates=")
            .append(canonical.passes.joinToString(",") { it.templateId }).append('\n')
        sb.append("  canonical.reads=")
            .append(canonical.passes.joinToString(";") { p -> p.reads.joinToString("+") }).append('\n')
        sb.append("  canonical.writes=")
            .append(canonical.passes.joinToString(",") { it.writes }).append('\n')
        sb.append("  canonical.scales=")
            .append(canonical.passes.joinToString(",") { formatFloat(it.scaleFactor) }).append('\n')
        sb.append("  canonical.blends=")
            .append(canonical.passes.joinToString(",") { it.blendMode }).append('\n')
        sb.append("  rt.formats=")
            .append(RtPool.RtFormat.values().joinToString(",") { "${it.name}:${it.bytesPerPixel}B" })
            .append('\n')
        sb.append("  rt.scales=")
            .append(RtPool.RtScale.values().joinToString(",") { "${it.name}:${formatFloat(it.factor)}" })
            .append('\n')
        sb.append("  depth.format=GL_DEPTH_COMPONENT24 depth.bytesPerPixel=")
            .append(GlDepthFormat.BYTES_PER_PIXEL).append('\n')
        sb.append("  post.effects=")
            .append(PostRenderer.SUPPORTED_EFFECTS.sorted().joinToString(",")).append('\n')

        for (pkg in referencePackages) {
            val dir = resolveFilterDir(pkg)
            val json = JSONObject(File(dir, "manifest.json").readText())
            val validation = PackageValidator.validateManifest(json)
            assertTrue("'$pkg' must pass validation: ${validation.errorReason}", validation.isValid)

            val effect = EffectCompiler.compile(json, dir)
            sb.append("\n[$pkg] packageId=").append(effect.packageId)
                .append(" schema=").append(effect.schemaVersion)
                .append(" nodes=").append(effect.nodes.size)
                .append(" customGraph=").append(effect.passGraph.isCustomManifestGraph)
                .append(" passCount=").append(effect.passGraph.passes.size)
                .append('\n')

            effect.passGraph.passes.forEachIndexed { i, p ->
                sb.append("  pass ").append(i)
                    .append('|').append(p.id)
                    .append('|').append(p.stageKind.name)
                    .append('|').append(p.templateId)
                    .append("|reads=").append(p.reads.joinToString("+"))
                    .append("|writes=").append(p.writes)
                    .append("|scale=").append(formatFloat(p.scaleFactor))
                    .append("|blend=").append(p.blendMode)
                    .append("|enabled=").append(p.enabledByDefault)
                    .append('\n')
            }

            for (n in effect.nodes) {
                val m = n.materialId?.let { effect.materials[it] }
                sb.append("  node ").append(n.index)
                    .append('|').append(n.id)
                    .append('|').append(n.type)
                    .append("|stage=").append(stageFor(n, effect))
                    .append("|mat=").append(m?.template ?: "-")
                    .append("|blend=").append(m?.blend ?: "-")
                    .append("|depthTest=").append(m?.depthTest?.toString() ?: "-")
                    .append("|depthWrite=").append(m?.depthWrite?.toString() ?: "-")
                    .append("|cull=").append(m?.cull?.toString() ?: "-")
                    .append("|doubleSided=").append(m?.doubleSided?.toString() ?: "-")
                    .append('\n')
            }
        }
        return sb.toString()
    }

    /**
     * Mirrors the documented node-to-stage contract in `RenderGraph.render()`:
     * occluders, camera-pixel nodes, post, overlay, and everything else split by material blend.
     */
    private fun stageFor(node: com.example.engine.scene.CompiledNode, effect: com.example.engine.scene.CompiledEffect): String {
        return when (node.type) {
            "occluder" -> "OCCLUDERS"
            "group" -> "GROUP"
            "faceMesh", "eyeColor", "recolor" -> "CAMERA_PIXEL_PASSES"
            "post" -> "POST_NODES"
            "overlay" -> "OVERLAY_NODES"
            else -> {
                val mat = ModelRenderer.resolvePrimaryModelMaterial(node, effect.materials)
                if (mat?.blend == "opaque") "OPAQUE_NODES" else "TRANSPARENT_NODES"
            }
        }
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
        val roots = listOf(
            File("app/src/test/resources"),
            File("src/test/resources"),
            File("../app/src/test/resources")
        )
        val root = roots.firstOrNull { it.isDirectory } ?: roots.first()
        return File(root, "category8_r0_render_baseline.txt")
    }

    private fun formatFloat(v: Float): String = String.format(Locale.US, "%.4f", v)
}
