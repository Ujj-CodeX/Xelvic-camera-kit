package com.example.engine.scene

/**
 * SS-P2 internal screen-space composition ownership and layout model.
 *
 * Unifies the runtime representation for:
 * - legacy display-only `type: "overlay"` nodes (`DISPLAY_ONLY`, `DISPLAY_AFTER_PRESENT`, `ALWAYS`),
 * - legacy `captureScreenRect` sprites (`CAPTURE`, `PRE_POST`, `COVER` with `canvasAspect`), and
 * - internal capture-integrated post-processing-ordered screen-space nodes (`CAPTURE`, `POST_POST`).
 *
 * Public manifest schema / capability exposure (`compose.screenSpace@1`) is intentionally deferred
 * to SS-P3.
 */
enum class ScreenCompositionTarget {
    /** Rendered into `$scene` (present in Live preview, Video recording, and Capture). */
    CAPTURE,

    /** Rendered strictly to the display-only overlay target (excluded from recording/capture). */
    DISPLAY_ONLY
}

enum class ScreenCompositionStage {
    /** Stage 5/6 (before `POST_NODES`), affected by downstream post-processing. */
    PRE_POST,

    /** Stage 7b (`CAPTURE_SCREEN_NODES`, strictly after `POST_NODES` and before `OVERLAY_NODES`). */
    POST_POST,

    /** Stage 8 (`OVERLAY_NODES` / display-only overlay pass after scene presentation). */
    DISPLAY_AFTER_PRESENT
}

enum class ScreenLifecycleScope {
    /** Continues rendering without a tracked face (including across camera switches). */
    ALWAYS,

    /** Follows the face tracking lifecycle (fades/hides when no face is tracked). */
    FACE
}

enum class ScreenMirrorPolicy {
    /** Never mirrored horizontally (default for text, logos, frames, and `captureScreenRect`). */
    NEVER,

    /** Mirrors horizontally on the front camera (`isFrontCamera == true`) to match selfie view. */
    MATCH_CAMERA,

    /** Always mirrored horizontally regardless of camera facing. */
    ALWAYS
}

enum class ScreenLayoutMode {
    COVER,
    CONTAIN,
    STRETCH,
    ANCHOR
}

enum class ScreenAnchorPreset {
    TOP_LEFT,
    TOP_CENTER,
    TOP_RIGHT,
    CENTER_LEFT,
    CENTER,
    CENTER_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_CENTER,
    BOTTOM_RIGHT
}

enum class ScreenSizeUnits {
    VIEWPORT_MIN,
    VIEWPORT_MAX,
    VIEWPORT_WIDTH,
    VIEWPORT_HEIGHT,
    SAFE_MIN,
    SAFE_WIDTH,
    SAFE_HEIGHT
}

/**
 * Normalized viewport-fraction safe margins (all in `[0, 0.45]`, opposing sums `< 0.99`).
 */
data class SafeMargins(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f
) {
    init {
        require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite()) {
            "SafeMargins must be finite"
        }
        require(left >= 0f && top >= 0f && right >= 0f && bottom >= 0f) {
            "SafeMargins must be non-negative"
        }
        require(left + right < 0.99f && top + bottom < 0.99f) {
            "SafeMargins opposing edges must sum to < 0.99"
        }
    }

    fun unionWith(other: SafeMargins?): SafeMargins {
        if (other == null || other == NONE) return this
        if (this == NONE) return other
        val l = maxOf(left, other.left)
        val t = maxOf(top, other.top)
        val r = maxOf(right, other.right)
        val b = maxOf(bottom, other.bottom)
        // Guard against combined edges exceeding safe bounds.
        val hSum = l + r
        val vSum = t + b
        val safeL = if (hSum >= 0.98f) l * (0.98f / hSum) else l
        val safeR = if (hSum >= 0.98f) r * (0.98f / hSum) else r
        val safeT = if (vSum >= 0.98f) t * (0.98f / vSum) else t
        val safeB = if (vSum >= 0.98f) b * (0.98f / vSum) else b
        return SafeMargins(safeL, safeT, safeR, safeB)
    }

    companion object {
        val NONE = SafeMargins(0f, 0f, 0f, 0f)

        /** Matches historical `SpriteRenderer` overlay safe-area fractions (3% H, 5% V). */
        val DEFAULT_INSET = SafeMargins(left = 0.03f, top = 0.05f, right = 0.03f, bottom = 0.05f)
    }
}

/**
 * Pure, deterministic screen-space layout descriptor consumed by [ScreenLayoutSolver].
 */
data class ScreenLayoutSpec(
    val mode: ScreenLayoutMode = ScreenLayoutMode.COVER,
    val rectX: Float = 0f,
    val rectY: Float = 0f,
    val rectWidth: Float = 1f,
    val rectHeight: Float = 1f,
    /**
     * Optional authored canvas aspect ratio (`width / height`).
     * - When non-null (`COVER` / `CONTAIN`), maps `[rectX, rectY, rectWidth, rectHeight]` inside an
     *   authored canvas of this aspect ratio onto the viewport (exact superset of [CaptureScreenRect]).
     * - When null (`COVER` / `CONTAIN`), fits/covers the asset's intrinsic aspect ratio inside the
     *   target box (exact match to legacy `node.overlay@1`).
     */
    val canvasAspect: Float? = null,
    val anchor: ScreenAnchorPreset = ScreenAnchorPreset.CENTER,
    val sizeWidth: Float = 1f,
    val sizeHeight: Float = 1f,
    val sizeUnits: ScreenSizeUnits = ScreenSizeUnits.VIEWPORT_MIN,
    val preserveAspect: Boolean = true,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val safeArea: Boolean = false,
    val safeMargins: SafeMargins? = null,
    val flipH: Boolean = false,
    val flipV: Boolean = false
) {
    init {
        require(
            rectX.isFinite() && rectY.isFinite() && rectWidth.isFinite() && rectHeight.isFinite() &&
                sizeWidth.isFinite() && sizeHeight.isFinite() && offsetX.isFinite() && offsetY.isFinite()
        ) {
            "ScreenLayoutSpec numeric fields must be finite"
        }
        require(rectWidth > 0f && rectHeight > 0f) { "ScreenLayoutSpec rectWidth/rectHeight must be > 0" }
        require(sizeWidth > 0f && sizeHeight > 0f) { "ScreenLayoutSpec sizeWidth/sizeHeight must be > 0" }
        if (canvasAspect != null) {
            require(canvasAspect.isFinite() && canvasAspect in 0.05f..20f) {
                "ScreenLayoutSpec canvasAspect must be finite and in [0.05, 20.0]"
            }
        }
    }

    fun resolvedSafeMargins(runtimeSafeMargins: SafeMargins? = null): SafeMargins {
        val base = safeMargins ?: if (safeArea) SafeMargins.DEFAULT_INSET else SafeMargins.NONE
        return if (safeArea || safeMargins != null) {
            base.unionWith(runtimeSafeMargins)
        } else {
            SafeMargins.NONE
        }
    }
}

/**
 * Compiled internal screen-space composition descriptor attached to a [CompiledNode].
 */
data class CompiledScreenComposition(
    val target: ScreenCompositionTarget,
    val stage: ScreenCompositionStage,
    val lifecycleScope: ScreenLifecycleScope,
    val mirrorPolicy: ScreenMirrorPolicy = ScreenMirrorPolicy.NEVER,
    val layout: ScreenLayoutSpec = ScreenLayoutSpec()
) {
    init {
        when (target) {
            ScreenCompositionTarget.DISPLAY_ONLY -> {
                require(stage == ScreenCompositionStage.DISPLAY_AFTER_PRESENT) {
                    "DISPLAY_ONLY screen composition must use stage DISPLAY_AFTER_PRESENT"
                }
            }
            ScreenCompositionTarget.CAPTURE -> {
                require(
                    stage == ScreenCompositionStage.PRE_POST ||
                        stage == ScreenCompositionStage.POST_POST
                ) {
                    "CAPTURE screen composition must use stage PRE_POST or POST_POST"
                }
            }
        }
    }

    companion object {
        fun forLegacyOverlay(node: CompiledNode): CompiledScreenComposition {
            val mode = if (node.overlayFit.equals("contain", ignoreCase = true)) {
                ScreenLayoutMode.CONTAIN
            } else {
                ScreenLayoutMode.COVER
            }
            return CompiledScreenComposition(
                target = ScreenCompositionTarget.DISPLAY_ONLY,
                stage = ScreenCompositionStage.DISPLAY_AFTER_PRESENT,
                lifecycleScope = ScreenLifecycleScope.ALWAYS,
                mirrorPolicy = ScreenMirrorPolicy.NEVER,
                layout = ScreenLayoutSpec(
                    mode = mode,
                    safeArea = node.overlaySafeArea,
                    flipH = node.spriteFlipH,
                    flipV = node.spriteFlipV
                )
            )
        }

        fun forCaptureScreenRect(
            rect: CaptureScreenRect,
            hasFacialTransfer: Boolean
        ): CompiledScreenComposition {
            return CompiledScreenComposition(
                target = ScreenCompositionTarget.CAPTURE,
                stage = ScreenCompositionStage.PRE_POST,
                lifecycleScope = if (hasFacialTransfer) {
                    ScreenLifecycleScope.FACE
                } else {
                    ScreenLifecycleScope.ALWAYS
                },
                mirrorPolicy = ScreenMirrorPolicy.NEVER,
                layout = ScreenLayoutSpec(
                    mode = ScreenLayoutMode.COVER,
                    rectX = rect.x,
                    rectY = rect.y,
                    rectWidth = rect.width,
                    rectHeight = rect.height,
                    canvasAspect = rect.aspect
                )
            )
        }

        fun forCapturePostScreen(
            layout: ScreenLayoutSpec,
            lifecycleScope: ScreenLifecycleScope = ScreenLifecycleScope.ALWAYS,
            mirrorPolicy: ScreenMirrorPolicy = ScreenMirrorPolicy.NEVER
        ): CompiledScreenComposition {
            return CompiledScreenComposition(
                target = ScreenCompositionTarget.CAPTURE,
                stage = ScreenCompositionStage.POST_POST,
                lifecycleScope = lifecycleScope,
                mirrorPolicy = mirrorPolicy,
                layout = layout
            )
        }
    }
}
