package com.example.engine.render

/**
 * Static render-target memory model behind the manifest budget (A1.6).
 *
 * Every term mirrors a real allocation path, evaluated at the 1080x1920 reference viewport that the
 * budget has always used. Nothing here is a fixed allowance: each constant is the actual per-pixel
 * cost or capacity of the code that allocates it, cited below.
 *
 * | Term | Allocation site |
 * |---|---|
 * | Declared targets | `RtPool.allocateTarget` (colour texture + D24/D24S8 depth RBO/texture) |
 * | Scene MSAA | `CompositionSurface.ensureSceneMsaa` (2 multisampled renderbuffers, colour + D24) |
 * | TAA buffers | `TaaRenderer.ensureTargets` (velocity, resolve, 2x history) |
 * | OIT layers | `OitRenderer.ensureTargets` (`OitPolicy.MAX_LAYERS` x colour + D24) |
 * | Post ping-pong | `PostRenderer.resize` (one texture per distinct target key, LRU-capped) |
 * | Post effect temps | `PostRenderer.renderPass` half/quarter leases, reused by `RtPool.acquireTemp` |
 * | Region masks | `RegionMaskPass.evaluateMaskToRtPool` (named half-resolution `GL_R8`) |
 *
 * Deliberately outside the model, because the manifest does not determine them:
 * display-surface FBOs (`CompositionSurface.ensureSceneFbo` is the declared `$scene` target;
 * `XelvicGlSurfaceView` owns the window surface), the still-photo path (`OffscreenRenderer`, sized by
 * the capture resolution rather than the manifest) and texture allocations (not render targets).
 *
 * Sizes follow the traced paths, not the declarations: the live `$scene` target is acquired at the
 * render size with `scaleFactor = 1.0f` (`CompositionSurface.ensureSceneFbo`), so a declared
 * `$scene` `resolutionScale` is not applied to it — only named RTs are scaled (`RenderGraph`
 * `renderCameraContent`).
 */
object RtMemoryBudget {

    /** Reference viewport of the budget contract (unchanged from R6). */
    const val REFERENCE_WIDTH: Int = RenderGraphContract.REFERENCE_RT_WIDTH
    const val REFERENCE_HEIGHT: Int = RenderGraphContract.REFERENCE_RT_HEIGHT

    /** Per-pixel costs, mirroring `RtPool.RtFormat.bytesPerPixel` and `GlDepthFormat`. */
    private const val BPP_RGBA8 = 4
    private const val BPP_R8 = 1
    private const val BPP_RGBA16F = 8
    private const val BPP_DEPTH = GlDepthFormat.BYTES_PER_PIXEL

    /** `TaaRenderer.ensureTargets`: velocity + resolve + two history textures. */
    const val TAA_BYTES_PER_PIXEL: Int = BPP_RGBA16F + BPP_RGBA8 + 2 * BPP_RGBA16F

    /** `OitRenderer.ensureTargets`: `MAX_LAYERS` x (RGBA8 colour + D24 depth). */
    const val OIT_BYTES_PER_PIXEL: Int = OitPolicy.MAX_LAYERS * (BPP_RGBA8 + BPP_DEPTH)

    /** `CompositionSurface.ensureSceneMsaa` per sample: multisampled colour + multisampled D24. */
    const val MSAA_BYTES_PER_PIXEL_PER_SAMPLE: Int = BPP_RGBA8 + BPP_DEPTH

    /** `RegionMaskPass` half-resolution `GL_R8` targets. */
    private const val MASK_SCALE = 0.5f

    /**
     * Owner-scoped live estimates for the targets held outside `RtPool`. `0` is a valid answer when
     * the owner has no targets allocated; callers must not confuse it with "accounting unavailable".
     */
    fun taaTargetBytes(width: Int, height: Int): Long =
        pixels(width, height) * TAA_BYTES_PER_PIXEL

    fun oitTargetBytes(width: Int, height: Int): Long =
        pixels(width, height) * OIT_BYTES_PER_PIXEL

    fun msaaTargetBytes(width: Int, height: Int, samples: Int): Long =
        if (samples <= 1) 0L
        else pixels(width, height) * samples.toLong() * MSAA_BYTES_PER_PIXEL_PER_SAMPLE

    private fun pixels(width: Int, height: Int): Long =
        if (width <= 0 || height <= 0) 0L else width.toLong() * height.toLong()

    /** Effects that lease a half-resolution RGBA8 temp (`PostRenderer.renderPass`). */
    private val HALF_TEMP_EFFECTS = setOf("skinsoften", "bilateral")

    /** Effects that lease a quarter-resolution RGBA8 temp (`PostRenderer.renderPass`). */
    private val QUARTER_TEMP_EFFECTS = setOf("softfocus")

    /** Enabled AA path on the scene target. MSAA and TAA are mutually exclusive per target. */
    enum class SceneAa { OFF, MSAA, TAA }

    /** A declared render target: `renderGraph.renderTargets[]`, or the implicit `$scene`. */
    data class DeclaredTarget(
        val id: String,
        val bytesPerPixel: Int,
        val scale: Float,
        val withDepth: Boolean,
        /** Declared MSAA samples; only the scene target can carry them (validator). */
        val msaaSamples: Int = 1
    )

    /** A camera target that runs a post chain, i.e. one `PostRenderer` ping-pong cache key. */
    data class PostChain(
        val label: String,
        val scale: Float,
        val bytesPerPixel: Int,
        /** Declared post effects on this chain (drives the half/quarter temp leases). */
        val effects: List<String> = emptyList()
    )

    data class Breakdown(
        val declaredBytes: Long,
        val aaBytes: Long,
        val sceneAa: SceneAa,
        val oitBytes: Long,
        val postPingPongBytes: Long,
        val postTempBytes: Long,
        val maskBytes: Long,
        /** SS-P4 (SS-11/SS-13): lazy 2D camera copy target allocated only when `$camera` is read. */
        val cameraCopyBytes: Long = 0L
    ) {
        val totalBytes: Long
            get() = declaredBytes + aaBytes + oitBytes + postPingPongBytes + postTempBytes + maskBytes + cameraCopyBytes

        /** Human-readable term summary for the validator's failure message. */
        fun describe(): String {
            val parts = ArrayList<String>(7)
            parts.add("targets ${mb(declaredBytes)}MB")
            when (sceneAa) {
                SceneAa.MSAA -> parts.add("scene MSAA ${mb(aaBytes)}MB")
                SceneAa.TAA -> parts.add("TAA ${mb(aaBytes)}MB")
                SceneAa.OFF -> Unit
            }
            if (oitBytes > 0) parts.add("OIT ${mb(oitBytes)}MB")
            if (postPingPongBytes > 0) parts.add("post ping-pong ${mb(postPingPongBytes)}MB")
            if (postTempBytes > 0) parts.add("post temps ${mb(postTempBytes)}MB")
            if (maskBytes > 0) parts.add("region masks ${mb(maskBytes)}MB")
            if (cameraCopyBytes > 0) parts.add("camera copy ${mb(cameraCopyBytes)}MB")
            return parts.joinToString(", ")
        }

        private fun mb(bytes: Long): Long = bytes / (1024L * 1024L)
    }

    /**
     * Estimates the render-target footprint of one manifest at the reference viewport.
     *
     * @param declared every declared target plus the implicit `$scene`.
     * @param sceneAa the AA path the scene target declares.
     * @param sceneMsaaSamples the MSAA sample count that can be resident on the scene target: the
     *   declared count when the target requests MSAA, or the declared `msaaSamples` when a TAA
     *   target keeps it as its demotion fallback; `1` when neither applies. Because MSAA and TAA
     *   cannot be active at once (`MsaaPolicy.resolveSamples` returns 1 while TAA is active), the
     *   larger of the two terms is budgeted and the smaller is dropped — never both.
     * @param oitRequested any camera declares a non-empty `oitLayers`.
     * @param postChains one entry per camera that runs a post chain.
     * @param maskIds distinct region-mask ids the manifest declares or references.
     */
    fun estimate(
        declared: List<DeclaredTarget>,
        sceneAa: SceneAa,
        sceneMsaaSamples: Int,
        oitRequested: Boolean,
        postChains: List<PostChain>,
        maskIds: Set<String>,
        viewportWidth: Int = REFERENCE_WIDTH,
        viewportHeight: Int = REFERENCE_HEIGHT,
        cameraCopyRequested: Boolean = false
    ): Breakdown {
        // All terms are evaluated at one viewport so they stay mutually consistent. The default is
        // the Category 8 reference (1080x1920), so every pre-existing caller and test is unchanged.
        val w = viewportWidth.coerceAtLeast(1)
        val h = viewportHeight.coerceAtLeast(1)
        // The scene target is allocated at the render size regardless of its declared scale
        // (CompositionSurface.ensureSceneFbo passes scaleFactor = 1.0f), so every buffer derived from
        // the scene viewport — MSAA attachments, TAA, OIT, the scene post chain — uses the full
        // reference viewport. Only declared named RTs are scaled.
        val scenePixels = pixelsOf(1.0f, w, h)

        var declaredBytes = 0L
        for (target in declared) {
            val px = if (target.id == CompiledRenderResources.SCENE_TARGET) {
                scenePixels
            } else {
                pixelsOf(target.scale, w, h)
            }
            // MSAA attachments are budgeted once, below; the declared target stays single-sample
            // because it is the resolve destination (CompositionSurface.ensureSceneMsaa).
            declaredBytes += px * target.bytesPerPixel.toLong()
            if (target.withDepth) declaredBytes += px * BPP_DEPTH.toLong()
        }

        val msaaBytes = if (sceneMsaaSamples >= MsaaPolicy.MIN_SAMPLES) {
            scenePixels * MSAA_BYTES_PER_PIXEL_PER_SAMPLE.toLong() * sceneMsaaSamples.toLong()
        } else {
            0L
        }
        val taaBytes = if (sceneAa == SceneAa.TAA) {
            scenePixels * TAA_BYTES_PER_PIXEL.toLong()
        } else {
            0L
        }

        val oitBytes = if (oitRequested) scenePixels * OIT_BYTES_PER_PIXEL.toLong() else 0L

        // PostRenderer.resize keys its cache by (width, height, format) and evicts beyond the cap, so
        // the resident cost is one texture per distinct key — two chains that resolve to the same
        // key share one entry and must not be counted twice.
        val pingPongKeys = LinkedHashSet<Pair<Long, Int>>()
        for (chain in postChains) {
            val px = if (chain.label == CompiledRenderResources.SCENE_TARGET) {
                scenePixels
            } else {
                pixelsOf(chain.scale, w, h)
            }
            pingPongKeys.add(px to chain.bytesPerPixel)
        }
        var pingPongBytes = 0L
        for ((px, bpp) in pingPongKeys.take(PostRenderer.MAX_PING_PONG_TARGETS)) {
            pingPongBytes += px * bpp.toLong()
        }

        // `RtPool.acquireTemp` reuses a free target by (size, format, depth) and holds a lease until
        // `endFrame`, so each chain's declared effects keep their own temp for the frame.
        var tempBytes = 0L
        for (chain in postChains) {
            val chainScale = if (chain.label == CompiledRenderResources.SCENE_TARGET) 1.0f else chain.scale
            if (chain.effects.any { isHalfResolutionTempEffect(it) }) {
                tempBytes += pixelsOf(chainScale * 0.5f, w, h) * BPP_RGBA8.toLong()
            }
            if (chain.effects.any { isQuarterResolutionTempEffect(it) }) {
                tempBytes += pixelsOf(chainScale * 0.25f, w, h) * BPP_RGBA8.toLong()
            }
        }

        val maskBytes = maskIds.size * pixelsOf(MASK_SCALE, w, h) * BPP_R8.toLong()
        val cameraCopyBytes = if (cameraCopyRequested) scenePixels * BPP_RGBA8.toLong() else 0L

        return Breakdown(
            declaredBytes = declaredBytes,
            aaBytes = maxOf(msaaBytes, taaBytes),
            sceneAa = when {
                msaaBytes == 0L && taaBytes == 0L -> SceneAa.OFF
                msaaBytes >= taaBytes -> SceneAa.MSAA
                else -> SceneAa.TAA
            },
            oitBytes = oitBytes,
            postPingPongBytes = pingPongBytes,
            postTempBytes = tempBytes,
            maskBytes = maskBytes,
            cameraCopyBytes = cameraCopyBytes
        )
    }

    /** Matches `RtPool.computeScaledDimension`: the scaled dimension, floored at 1. */
    /**
     * The model inputs, retained so one manifest can be re-estimated at any viewport.
     *
     * Category 9 F5 is why this exists: the A1.6 terms do not scale uniformly with pixels (a
     * declared named RT uses its own `resolutionScale`, MSAA is runtime-resolved, ping-pong is
     * count-capped), so "the limit at another viewport" cannot be obtained by multiplying a scalar.
     * It is obtained by evaluating the same model there.
     */
    data class Model(
        val declared: List<DeclaredTarget>,
        val sceneAa: SceneAa,
        val sceneMsaaSamples: Int,
        val oitRequested: Boolean,
        val postChains: List<PostChain>,
        val maskIds: Set<String>,
        val cameraCopyRequested: Boolean = false
    ) {
        /**
         * The same manifest model with the **runtime-resolved** AA/OIT choices substituted.
         *
         * MSAA demotion, TAA-off and OIT-off are decisions the governor and the composition surface
         * make per frame; they change what is allocated without changing the declaration. Evaluating
         * this form is why the live figure cannot be a scaled copy of the install-time one.
         */
        fun resolved(
            sceneAa: SceneAa = this.sceneAa,
            sceneMsaaSamples: Int = this.sceneMsaaSamples,
            oitRequested: Boolean = this.oitRequested
        ): Model = copy(
            sceneAa = sceneAa,
            sceneMsaaSamples = sceneMsaaSamples,
            oitRequested = oitRequested
        )

        fun estimateAt(
            viewportWidth: Int = REFERENCE_WIDTH,
            viewportHeight: Int = REFERENCE_HEIGHT
        ): Breakdown = estimate(
            declared = declared,
            sceneAa = sceneAa,
            sceneMsaaSamples = sceneMsaaSamples,
            oitRequested = oitRequested,
            postChains = postChains,
            maskIds = maskIds,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            cameraCopyRequested = cameraCopyRequested
        )
    }

    /**
     * The live-viewport re-estimate. **Telemetry only** — nothing rejects, demotes or fails on it.
     *
     * Allocation is driven by the surface size, so at a larger viewport the same package legitimately
     * needs more bytes; blaming the package for a display the engine chose would be blaming the wrong
     * party. The numbers are reported so the estimator is exercised for real, which is the
     * precondition for enforcement later.
     *
     * The declared limit is compared **unscaled**. Rescaling it by this model's own
     * live-to-reference ratio makes the comparison algebraically viewport-invariant
     * (`live > limit * live / reference` ⇔ `reference > limit`), which would report the same answer
     * as the install-time check while looking viewport-aware. Reporting both byte figures and the
     * absolute comparison is the honest form.
     */
    data class ViewportReport(
        val viewportWidth: Int,
        val viewportHeight: Int,
        val referenceBytes: Long,
        val liveBytes: Long,
        val declaredLimit: Long?,
        val overDeclaredLimitAtLive: Boolean,
        val overEngineCapAtLive: Boolean,
        val overEngineCapAtReference: Boolean
    ) {
        fun describe(): String = buildString(160) {
            append("RT budget live=").append(liveBytes)
            append("B@").append(viewportWidth).append('x').append(viewportHeight)
            append(" reference=").append(referenceBytes)
            append("B@").append(REFERENCE_WIDTH).append('x').append(REFERENCE_HEIGHT)
            append(" declared=").append(declaredLimit ?: "none")
            append(" overDeclaredAtLive=").append(overDeclaredLimitAtLive)
            append(" overEngineCapAtLive=").append(overEngineCapAtLive)
        }
    }

    /** Re-estimates [model] at [viewportWidth]x[viewportHeight] and compares it honestly. */
    fun compareAtViewport(
        model: Model,
        viewportWidth: Int,
        viewportHeight: Int,
        declaredLimit: Long?
    ): ViewportReport {
        val reference = model.estimateAt()
        val live = model.estimateAt(viewportWidth, viewportHeight)
        return ViewportReport(
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            referenceBytes = reference.totalBytes,
            liveBytes = live.totalBytes,
            declaredLimit = declaredLimit,
            overDeclaredLimitAtLive = declaredLimit != null && live.totalBytes > declaredLimit,
            overEngineCapAtLive = live.totalBytes > RenderGraphContract.MAX_RT_BYTES_1080P,
            overEngineCapAtReference = reference.totalBytes > RenderGraphContract.MAX_RT_BYTES_1080P
        )
    }

    fun pixelsOf(scale: Float): Long = pixelsOf(scale, REFERENCE_WIDTH, REFERENCE_HEIGHT)

    /** `RtPool.computeScaledDimension` at an arbitrary viewport; each axis floored at 1. */
    fun pixelsOf(scale: Float, viewportWidth: Int, viewportHeight: Int): Long {
        val w = (viewportWidth * scale).toInt().coerceAtLeast(1)
        val h = (viewportHeight * scale).toInt().coerceAtLeast(1)
        return w.toLong() * h.toLong()
    }

    /** `PostRenderer.renderPass` leases a half-resolution temp for these effects. */
    private fun isHalfResolutionTempEffect(raw: String): Boolean = normalizeEffect(raw) in HALF_TEMP_EFFECTS

    /** ...and a quarter-resolution temp for these. */
    private fun isQuarterResolutionTempEffect(raw: String): Boolean =
        normalizeEffect(raw) in QUARTER_TEMP_EFFECTS

    private fun normalizeEffect(raw: String): String =
        raw.trim().lowercase().removePrefix("post.").removeSuffix("@1")
}
