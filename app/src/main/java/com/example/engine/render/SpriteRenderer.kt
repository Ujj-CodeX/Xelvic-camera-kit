package com.example.engine.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix as AndroidMatrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.opengl.GLES30
import android.opengl.Matrix
import com.example.engine.scene.CompiledNode
import com.example.engine.scene.CompiledScreenComposition
import com.example.engine.scene.SafeMargins
import com.example.engine.scene.ScreenLayoutMode
import com.example.engine.scene.ScreenLayoutSolver
import com.example.engine.scene.ScreenLayoutSpec
import com.example.engine.scene.ScreenMirrorPolicy
import com.example.engine.signal.FacePoseAdapter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * SpriteRenderer: Draws textured 2D quads in face-local FW space (`node.sprite@1`)
 * and screen-space 2D overlays in Stage 8 `OVERLAY_NODES` (`node.overlay@1`).
 */
class SpriteRenderer {

    data class OverlayPlacement(
        val dstLeftPx: Float,
        val dstTopPx: Float,
        val dstRightPx: Float,
        val dstBottomPx: Float,
        val u0: Float,
        val v0: Float,
        val u1: Float,
        val v1: Float,
        val isMirroredHorizontally: Boolean = false
    )

    /**
     * Resolved Phase 1 sprite layout for one node.
     *
     * - [sizeScaleX]/[sizeScaleY] multiply the node's `widthFW × heightFW` box in
     *   [com.example.engine.scene.SceneEvaluator]; only `fit`/`contain` change the geometry
     *   (they shrink one axis). `cover` and `tile` keep the declared box.
     * - `u0/v0/uScale/vScale` is the UV window over the sprite's own `[0..1]` UV space:
     *   cover crops symmetrically, tile repeats (`uScale > 1`), and a flip is a negative scale
     *   with the offset shifted to the far edge.
     *
     * All other modes (notably the default `stretch`) return `1, 1` and an untransformed window,
     * so packages that do not opt in are bit-identical to the Phase 0 baseline.
     */
    data class SpriteLayout(
        val sizeScaleX: Float,
        val sizeScaleY: Float,
        val u0: Float,
        val v0: Float,
        val uScale: Float,
        val vScale: Float
    )

    /**
     * Allocation-free output for [computeSpriteLayoutInto] (frame-loop callers reuse one instance).
     */
    class SpriteLayoutOut {
        var sizeScaleX: Float = 1f
        var sizeScaleY: Float = 1f
        var u0: Float = 0f
        var v0: Float = 0f
        var uScale: Float = 1f
        var vScale: Float = 1f

        fun toLayout(): SpriteLayout = SpriteLayout(sizeScaleX, sizeScaleY, u0, v0, uScale, vScale)
    }

    /**
     * Fixed-function blend state for one named sprite blend mode. Exposed as a pure value so the
     * mapping is unit-testable without a GL context.
     *
     * GL ES 3.0 fixed-function blending cannot express Overlay or SoftLight (both need per-channel
     * destination reads). The two new modes therefore use the closest fixed-function equations,
     * documented on [glBlendModeFor]; the offscreen CPU path mirrors those exact equations so the
     * two backends agree. The `faceTexture@1` shader continues to implement the true W3C formulas.
     */
    data class GlBlendMode(
        val enabled: Boolean,
        val srcFactor: Int,
        val dstFactor: Int
    )

    companion object {
        const val SAFE_AREA_VERTICAL_INSET_FRACTION = 0.05f
        const val SAFE_AREA_HORIZONTAL_INSET_FRACTION = 0.03f

        /**
         * Computes deterministic screen-space placement and UV window for `node.overlay@1`
         * (`fit = "cover" | "contain"`, `safeArea = true | false`).
         *
         * Single-Mirror Rule (Flow 5 — Chunk Primitives-2):
         * Screen-space overlays (frames, Polaroid borders, date stamps, text badges) are NEVER
         * mirrored horizontally on the front camera (`u0 < u1` always, `isMirroredHorizontally = false`),
         * ensuring text and asymmetric branding remain readable in both preview and captured photos.
         */
        fun computeOverlayPlacement(
            viewportWidth: Int,
            viewportHeight: Int,
            assetWidth: Int,
            assetHeight: Int,
            fit: String = "cover",
            safeArea: Boolean = false
        ): OverlayPlacement {
            val mode = if (fit.equals("contain", ignoreCase = true)) {
                ScreenLayoutMode.CONTAIN
            } else {
                ScreenLayoutMode.COVER
            }
            val solved = ScreenLayoutSolver.solve(
                layout = ScreenLayoutSpec(
                    mode = mode,
                    safeArea = safeArea
                ),
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight,
                assetWidth = assetWidth,
                assetHeight = assetHeight,
                mirrorPolicy = ScreenMirrorPolicy.NEVER,
                isFrontCamera = false
            )
            return OverlayPlacement(
                dstLeftPx = solved.dstLeftPx,
                dstTopPx = solved.dstTopPx,
                dstRightPx = solved.dstRightPx,
                dstBottomPx = solved.dstBottomPx,
                u0 = solved.u0,
                v0 = solved.v0,
                u1 = solved.u1,
                v1 = solved.v1,
                isMirroredHorizontally = solved.isMirroredHorizontally
            )
        }

        /**
         * Computes the active frame's `(uOffset, vOffset, uScale, vScale)` UV sub-rectangle
         * for a grid sprite-sheet (`rows x cols`) at `renderTimeSec` and `fps`.
         * Supports explicit `frameIndex`, `frameCount` (< rows*cols), `startFrame` phase offset,
         * and optional half-texel border inset when `texWidth`/`texHeight` are provided.
         */
        @JvmOverloads
        fun computeFlipbookUvRect(
            rows: Int,
            cols: Int,
            fps: Float,
            loop: Boolean = true,
            renderTimeSec: Float = 0f,
            outRect4: FloatArray = FloatArray(4),
            frameCount: Int = 0,
            explicitFrameIndex: Int = -1,
            startFrame: Int = 0,
            texWidth: Int = 0,
            texHeight: Int = 0
        ): FloatArray {
            val r = rows.coerceAtLeast(1)
            val c = cols.coerceAtLeast(1)
            val gridCapacity = r * c
            val totalFrames = if (frameCount in 1..gridCapacity) frameCount else gridCapacity
            if (gridCapacity <= 1 || (fps <= 0f && explicitFrameIndex < 0 && startFrame <= 0)) {
                outRect4[0] = 0f
                outRect4[1] = 0f
                outRect4[2] = 1f
                outRect4[3] = 1f
                return outRect4
            }
            val start = startFrame.coerceAtLeast(0)
            val frameIdx = when {
                explicitFrameIndex >= 0 -> {
                    val idx = explicitFrameIndex + start
                    if (loop) (idx % totalFrames) else idx.coerceIn(0, totalFrames - 1)
                }
                fps > 0f -> {
                    val rawFrame = (renderTimeSec.coerceAtLeast(0f) * fps).toInt().coerceAtLeast(0) + start
                    if (loop) (rawFrame % totalFrames) else rawFrame.coerceAtMost(totalFrames - 1)
                }
                else -> {
                    if (loop) (start % totalFrames) else start.coerceIn(0, totalFrames - 1)
                }
            }
            val colIdx = (frameIdx % c).coerceIn(0, c - 1)
            val rowIdx = (frameIdx / c).coerceIn(0, r - 1)
            val uScale = 1f / c.toFloat()
            val vScale = 1f / r.toFloat()
            val insetU = if (c > 1 && texWidth >= c * 4) (0.5f / texWidth.toFloat()).coerceAtMost(uScale * 0.1f) else 0f
            val insetV = if (r > 1 && texHeight >= r * 4) (0.5f / texHeight.toFloat()).coerceAtMost(vScale * 0.1f) else 0f
            outRect4[0] = colIdx * uScale + insetU
            outRect4[1] = rowIdx * vScale + insetV
            outRect4[2] = (uScale - 2f * insetU).coerceAtLeast(1e-5f)
            outRect4[3] = (vScale - 2f * insetV).coerceAtLeast(1e-5f)
            return outRect4
        }

        /**
         * Composes an [OverlayPlacement] UV crop window (`u0..u1, v0..v1` from `fit = "cover"`)
         * inside the active flipbook cell (`fbU0, fbV0, fbUScale, fbVScale`).
         */
        @JvmOverloads
        fun composeOverlayUvRect(
            placement: OverlayPlacement,
            flipbookRect4: FloatArray,
            outRect4: FloatArray = FloatArray(4)
        ): FloatArray {
            val fbU0 = flipbookRect4[0]
            val fbV0 = flipbookRect4[1]
            val fbUScale = flipbookRect4[2]
            val fbVScale = flipbookRect4[3]
            val cropU0 = placement.u0.coerceIn(0f, 1f)
            val cropV0 = placement.v0.coerceIn(0f, 1f)
            val cropUScale = (placement.u1 - placement.u0).coerceIn(0f, 1f)
            val cropVScale = (placement.v1 - placement.v0).coerceIn(0f, 1f)
            outRect4[0] = fbU0 + cropU0 * fbUScale
            outRect4[1] = fbV0 + cropV0 * fbVScale
            outRect4[2] = cropUScale * fbUScale
            outRect4[3] = cropVScale * fbVScale
            return outRect4
        }

        /**
         * Resolves the Phase 1 stretch/flip layout for a sprite node.
         *
         * [boxWidthFW]/[boxHeightFW] are the node's declared `widthFW × heightFW`; [texWidth]/
         * [texHeight] are the intrinsic texture dimensions (`0` when unknown). Because
         * [com.example.engine.scene.SceneEvaluator] and both draw paths call this one function, the
         * geometry and the UV window can never disagree between live GL, still GL and the CPU
         * fallback.
         *
         * Modes:
         * - `stretch` (default) — exact box, texture aspect ignored (historical behaviour).
         * - `fit` / `contain` — the box shrinks uniformly to fit entirely inside it.
         * - `cover` — the box keeps its declared size and the overflowing axis of the texture is
         *   cropped symmetrically through the UV window (scaling the geometry *and* cropping the
         *   UVs would apply the correction twice and stretch the image).
         * - `tile` — the box keeps its declared size; one tile tall, repeated horizontally at the
         *   texture's aspect.
         *
         * A flip mirrors the resolved UV window (negative scale) rather than the geometry, so it is
         * independent of the stretch mode and needs no texture dimensions.
         */
        @JvmOverloads
        fun computeSpriteLayout(
            stretchMode: String?,
            boxWidthFW: Float,
            boxHeightFW: Float,
            texWidth: Int,
            texHeight: Int,
            flipH: Boolean = false,
            flipV: Boolean = false
        ): SpriteLayout {
            val out = SpriteLayoutOut()
            computeSpriteLayoutInto(out, stretchMode, boxWidthFW, boxHeightFW, texWidth, texHeight, flipH, flipV)
            return out.toLayout()
        }

        /** Allocation-free form of [computeSpriteLayout] for the per-frame paths. */
        @JvmOverloads
        fun computeSpriteLayoutInto(
            out: SpriteLayoutOut,
            stretchMode: String?,
            boxWidthFW: Float,
            boxHeightFW: Float,
            texWidth: Int,
            texHeight: Int,
            flipH: Boolean = false,
            flipV: Boolean = false
        ) {
            var scaleX = 1f
            var scaleY = 1f
            var u0 = 0f
            var v0 = 0f
            var uScale = 1f
            var vScale = 1f

            val mode = stretchMode?.trim()?.lowercase() ?: CompiledNode.STRETCH_STRETCH
            val hasTex = texWidth > 0 && texHeight > 0
            val boxW = boxWidthFW.coerceAtLeast(1e-5f)
            val boxH = boxHeightFW.coerceAtLeast(1e-5f)

            if (hasTex) {
                val texAspect = texWidth.toFloat() / texHeight.toFloat()
                val boxAspect = boxW / boxH
                when (mode) {
                    CompiledNode.STRETCH_FIT, CompiledNode.STRETCH_CONTAIN -> {
                        if (boxAspect > texAspect) {
                            // Box wider than the image: height-limited.
                            scaleX = texAspect / boxAspect
                        } else {
                            // Box taller than the image: width-limited.
                            scaleY = boxAspect / texAspect
                        }
                    }
                    CompiledNode.STRETCH_COVER -> {
                        // Keep the declared box and crop the texture through the UV window. Scaling
                        // the quad *and* narrowing the UV window would stretch the visible crop.
                        if (texAspect > boxAspect) {
                            // Image wider than the box: crop U symmetrically.
                            uScale = (boxAspect / texAspect).coerceIn(1e-5f, 1f)
                            u0 = (1f - uScale) * 0.5f
                        } else {
                            // Image taller than the box: crop V symmetrically.
                            vScale = (texAspect / boxAspect).coerceIn(1e-5f, 1f)
                            v0 = (1f - vScale) * 0.5f
                        }
                    }
                    CompiledNode.STRETCH_TILE -> {
                        // One tile tall: cell width = boxH * texAspect. Repeat horizontally to fill.
                        val repeatU = boxAspect / texAspect
                        if (repeatU < 1f) {
                            // A single tile is wider than the box: show its centre, like cover.
                            uScale = repeatU.coerceIn(1e-5f, 1f)
                            u0 = (1f - uScale) * 0.5f
                        } else {
                            uScale = repeatU
                            u0 = 0f
                        }
                    }
                    else -> Unit // stretch / unknown: exact box, full UV window.
                }
            }

            if (flipH) {
                u0 += uScale
                uScale = -uScale
            }
            if (flipV) {
                v0 += vScale
                vScale = -vScale
            }
            out.sizeScaleX = scaleX
            out.sizeScaleY = scaleY
            out.u0 = u0
            out.v0 = v0
            out.uScale = uScale
            out.vScale = vScale
        }

        /**
         * Composes a sprite [SpriteLayout] UV window with the active flipbook cell.
         *
         * `out[0..1]` is the cell-relative offset, `out[2..3]` the signed (flippable, tileable)
         * scale. The unlit shader evaluates `uv = uUvRect.xy + aTexCoord * uUvRect.zw`, so a
         * negative scale mirrors and a scale > 1 repeats (with `GL_REPEAT` set for tile).
         */
        @JvmOverloads
        fun composeSpriteUvWindow(
            flipbookRect4: FloatArray,
            layout: SpriteLayout,
            outRect4: FloatArray = FloatArray(4)
        ): FloatArray {
            outRect4[0] = flipbookRect4[0] + layout.u0 * flipbookRect4[2]
            outRect4[1] = flipbookRect4[1] + layout.v0 * flipbookRect4[3]
            outRect4[2] = layout.uScale * flipbookRect4[2]
            outRect4[3] = layout.vScale * flipbookRect4[3]
            return outRect4
        }

        /** Allocation-free [composeSpriteUvWindow] for the per-frame paths. */
        fun composeSpriteUvWindow(
            flipbookRect4: FloatArray,
            layout: SpriteLayoutOut,
            outRect4: FloatArray
        ): FloatArray {
            outRect4[0] = flipbookRect4[0] + layout.u0 * flipbookRect4[2]
            outRect4[1] = flipbookRect4[1] + layout.v0 * flipbookRect4[3]
            outRect4[2] = layout.uScale * flipbookRect4[2]
            outRect4[3] = layout.vScale * flipbookRect4[3]
            return outRect4
        }

        /**
         * Pure mapping of a sprite blend-mode name to fixed-function GL state.
         *
         * Exactly expressible: alpha, opaque, additive, screen, multiply.
         * Approximations (documented, mirrored by the CPU path):
         * - `overlay`  -> `(GL_SRC_COLOR, GL_ONE_MINUS_SRC_ALPHA)`:
         *   `out = src² + dst·(1−α)` (with premultiplied `src`), i.e. a squared-source overlay.
         * - `softLight` -> `(GL_DST_COLOR, GL_ONE)`:
         *   `out = dst·(1 + src)` (with premultiplied `src`), i.e. an additive-multiply soft light.
         * A bit-exact Overlay/SoftLight needs a destination-sampling pass, which is out of Phase 1
         * scope; see `docs/phase1_face_image_parity.md`.
         */
        fun glBlendModeFor(blendMode: String?): GlBlendMode {
            return when (blendMode?.lowercase()) {
                "opaque" -> GlBlendMode(enabled = false, srcFactor = GLES30.GL_ONE, dstFactor = GLES30.GL_ZERO)
                "additive", "add" -> GlBlendMode(true, GLES30.GL_ONE, GLES30.GL_ONE)
                "screen" -> GlBlendMode(true, GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_COLOR)
                "multiply" -> GlBlendMode(true, GLES30.GL_DST_COLOR, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                "overlay" -> GlBlendMode(true, GLES30.GL_SRC_COLOR, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                "softlight" -> GlBlendMode(true, GLES30.GL_DST_COLOR, GLES30.GL_ONE)
                else -> GlBlendMode(true, GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            }
        }

        /**
         * The `overlay` approximation in straight-alpha 0..1 channels, matching
         * [glBlendModeFor]'s `(GL_SRC_COLOR, GL_ONE_MINUS_SRC_ALPHA)` equation exactly:
         * `out = (src·α)² + dst·(1 − α)`.
         * Returns the blended *base* colour; the caller composites alpha as usual.
         */
        fun blendOverlay(src: Float, dst: Float, alpha: Float): Float {
            val premultiplied = src * alpha
            return (premultiplied * premultiplied + dst * (1f - alpha)).coerceIn(0f, 1f)
        }

        /**
         * The `softLight` approximation in straight-alpha 0..1 channels, matching
         * [glBlendModeFor]'s `(GL_DST_COLOR, GL_ONE)` equation exactly:
         * `out = dst·(1 + src·α)`.
         */
        fun blendSoftLight(src: Float, dst: Float, alpha: Float): Float {
            val premultiplied = src * alpha
            return (dst * (1f + premultiplied)).coerceIn(0f, 1f)
        }

        /**
         * Evaluates deterministic zero-allocation particle state `[offsetX, offsetY, scale, twinkleAlpha, frameOffset]`
         * for particle `particleIndex` in `[0, node.particleCount)`.
         */
        @JvmOverloads
        fun evaluateParticleInstance(
            node: CompiledNode,
            particleIndex: Int,
            renderTimeSec: Float,
            outState5: FloatArray = FloatArray(5)
        ): FloatArray {
            val count = node.particleCount.coerceIn(1, 32)
            val t = renderTimeSec.coerceAtLeast(0f)
            if (count <= 1 && particleIndex <= 0) {
                val dx = node.particleDriftX * t
                val dy = node.particleDriftY * t
                val twinkle = if (node.particleTwinkleSpeed > 0f) {
                    val wave = 0.5f + 0.5f * kotlin.math.sin(t * node.particleTwinkleSpeed * (2f * Math.PI.toFloat()))
                    (0.2f + 0.8f * wave).coerceIn(0f, 1f)
                } else {
                    1f
                }
                outState5[0] = dx
                outState5[1] = dy
                outState5[2] = 1f
                outState5[3] = twinkle
                outState5[4] = 0f
                return outState5
            }

            // Deterministic integer hash (zero heap allocations)
            var h = (node.particleSeed xor (particleIndex * 0x45d9f3b) xor (node.index * 7919))
            h = ((h ushr 16) xor h) * 0x45d9f3b
            h = ((h ushr 16) xor h) * 0x45d9f3b
            h = (h ushr 16) xor h
            val h0 = ((h and 0x3FF) / 1023f)
            val h1 = (((h ushr 10) and 0x3FF) / 1023f)
            val h2 = (((h ushr 20) and 0x3FF) / 1023f)
            val h3 = (((h * 31) and 0x3FF) / 1023f)

            val baseX = (h0 * 2f - 1f) * node.particleSpreadX
            val baseY = (h1 * 2f - 1f) * node.particleSpreadY
            val hasDrift = kotlin.math.abs(node.particleDriftX) > 1e-4f || kotlin.math.abs(node.particleDriftY) > 1e-4f
            val lifeT: Float
            val lifeEnvelope: Float
            val offsetX: Float
            val offsetY: Float
            if (hasDrift) {
                val rawPhase = (t * 0.45f + h2) % 1.0f
                lifeT = if (rawPhase < 0f) rawPhase + 1.0f else rawPhase
                offsetX = baseX + node.particleDriftX * lifeT
                offsetY = baseY + node.particleDriftY * lifeT
                lifeEnvelope = kotlin.math.sin(lifeT * Math.PI.toFloat()).coerceIn(0.05f, 1f)
            } else {
                offsetX = baseX
                offsetY = baseY
                lifeEnvelope = 1f
            }

            val baseScale = node.particleScaleMin + h3 * (node.particleScaleMax - node.particleScaleMin)
            val twinkleAlpha: Float
            val finalScale: Float
            if (node.particleTwinkleSpeed > 0f) {
                val phase = h2 * (2f * Math.PI.toFloat())
                val wave = 0.5f + 0.5f * kotlin.math.sin(t * node.particleTwinkleSpeed * (2f * Math.PI.toFloat()) + phase)
                twinkleAlpha = ((0.18f + 0.82f * wave) * lifeEnvelope).coerceIn(0f, 1f)
                finalScale = baseScale * (0.85f + 0.15f * wave)
            } else {
                twinkleAlpha = lifeEnvelope.coerceIn(0f, 1f)
                finalScale = baseScale
            }
            val frameOffset = if (particleIndex == 0) 0f else (particleIndex * 2 + (h0 * 5f).toInt()).toFloat()

            outState5[0] = offsetX
            outState5[1] = offsetY
            outState5[2] = finalScale.coerceAtLeast(0.05f)
            outState5[3] = twinkleAlpha
            outState5[4] = frameOffset
            return outState5
        }

        /**
         * Configures GLES30 blend state for `FS_UNLIT` premultiplied-alpha output.
         * The mode -> factor mapping is the pure, unit-tested [glBlendModeFor].
         */
        fun applyGlBlendMode(blendMode: String?) {
            val mode = glBlendModeFor(blendMode)
            if (!mode.enabled) {
                GLES30.glDisable(GLES30.GL_BLEND)
                return
            }
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(mode.srcFactor, mode.dstFactor)
        }

        /**
         * Composites a screen-space `overlay` bitmap onto `targetBitmap` in Stage 8 (`OVERLAY_NODES`),
         * respecting `fit` (`"cover"` | `"contain"`), `safeArea`, `opacity`, `colorTint`, and unmirrored text orientation.
         * Supports animated flipbook sprite sheets (`rows`, `cols`, `fps`, `loop`, `renderTimeSec`, `frameCount`, `explicitFrameIndex`, `startFrame`).
         */
        @JvmOverloads
        fun applyOverlayToBitmap(
            targetBitmap: Bitmap,
            overlayBitmap: Bitmap,
            fit: String = "cover",
            safeArea: Boolean = false,
            opacity: Float = 1f,
            blendMode: String = "alpha",
            @Suppress("UNUSED_PARAMETER") isFrontCamera: Boolean = true,
            rows: Int = 1,
            cols: Int = 1,
            fps: Float = 0f,
            loop: Boolean = true,
            renderTimeSec: Float = 0f,
            frameCount: Int = 0,
            explicitFrameIndex: Int = -1,
            startFrame: Int = 0,
            colorTint: FloatArray? = null,
            offsetNormX: Float = 0f,
            offsetNormY: Float = 0f,
            scaleFactor: Float = 1f
        ): OverlayPlacement {
            val vw = targetBitmap.width.coerceAtLeast(1)
            val vh = targetBitmap.height.coerceAtLeast(1)
            val r = rows.coerceAtLeast(1)
            val c = cols.coerceAtLeast(1)
            val frameW = (overlayBitmap.width / c).coerceAtLeast(1)
            val frameH = (overlayBitmap.height / r).coerceAtLeast(1)
            val aw = overlayBitmap.width.coerceAtLeast(1)
            val ah = overlayBitmap.height.coerceAtLeast(1)
            val placement = computeOverlayPlacement(
                viewportWidth = vw,
                viewportHeight = vh,
                assetWidth = frameW,
                assetHeight = frameH,
                fit = fit,
                safeArea = safeArea
            )
            val effOpacity = opacity.coerceIn(0f, 1f)
            if (effOpacity <= 1e-4f) return placement

            val uvRect = computeFlipbookUvRect(
                rows = r,
                cols = c,
                fps = fps,
                loop = loop,
                renderTimeSec = renderTimeSec,
                frameCount = frameCount,
                explicitFrameIndex = explicitFrameIndex,
                startFrame = startFrame,
                texWidth = aw,
                texHeight = ah
            )
            val fbU0 = uvRect[0]
            val fbV0 = uvRect[1]
            val fbUScale = uvRect[2]
            val fbVScale = uvRect[3]

            val tintR = colorTint?.getOrElse(0) { 1f }?.coerceIn(0f, 1f) ?: 1f
            val tintG = colorTint?.getOrElse(1) { 1f }?.coerceIn(0f, 1f) ?: 1f
            val tintB = colorTint?.getOrElse(2) { 1f }?.coerceIn(0f, 1f) ?: 1f

            val sf = scaleFactor.coerceAtLeast(0.01f)
            val baseCx = (placement.dstLeftPx + placement.dstRightPx) * 0.5f + offsetNormX * vw.toFloat() * 0.5f
            val baseCy = (placement.dstTopPx + placement.dstBottomPx) * 0.5f - offsetNormY * vh.toFloat() * 0.5f
            val halfW = (placement.dstRightPx - placement.dstLeftPx) * 0.5f * sf
            val halfH = (placement.dstBottomPx - placement.dstTopPx) * 0.5f * sf
            val rawX0 = (baseCx - halfW).roundToInt()
            val rawY0 = (baseCy - halfH).roundToInt()
            val rawX1 = (baseCx + halfW).roundToInt()
            val rawY1 = (baseCy + halfH).roundToInt()
            val fullW = (rawX1 - rawX0).coerceAtLeast(1)
            val fullH = (rawY1 - rawY0).coerceAtLeast(1)
            val dstX0 = rawX0.coerceIn(0, vw)
            val dstY0 = rawY0.coerceIn(0, vh)
            val dstX1 = rawX1.coerceIn(dstX0, vw)
            val dstY1 = rawY1.coerceIn(dstY0, vh)
            if (dstX1 <= dstX0 || dstY1 <= dstY0) return placement

            val targetPixels = IntArray(vw * vh)
            val overlayPixels = IntArray(aw * ah)
            targetBitmap.getPixels(targetPixels, 0, vw, 0, 0, vw, vh)
            overlayBitmap.getPixels(overlayPixels, 0, aw, 0, 0, aw, ah)

            val mode = blendMode.lowercase()
            for (dy in dstY0 until dstY1) {
                val ty = ((dy - rawY0) + 0.5f) / fullH.toFloat()
                val localV = (placement.v0 + (placement.v1 - placement.v0) * ty).coerceIn(0f, 1f)
                val v = (fbV0 + localV * fbVScale).coerceIn(0f, 1f)
                val sy = (v * ah.toFloat()).toInt().coerceIn(0, ah - 1)
                val dstRow = dy * vw
                val srcRow = sy * aw
                for (dx in dstX0 until dstX1) {
                    val tx = ((dx - rawX0) + 0.5f) / fullW.toFloat()
                    // Unmirrored horizontal UV sampling (u0 -> u1 left-to-right even on front camera)
                    val localU = (placement.u0 + (placement.u1 - placement.u0) * tx).coerceIn(0f, 1f)
                    val u = (fbU0 + localU * fbUScale).coerceIn(0f, 1f)
                    val sx = (u * aw.toFloat()).toInt().coerceIn(0, aw - 1)

                    val srcPx = overlayPixels[srcRow + sx]
                    val srcA = (((srcPx ushr 24) and 0xFF) / 255f) * effOpacity
                    if (srcA <= 1e-4f) continue

                    val srcR = (((srcPx ushr 16) and 0xFF) / 255f) * tintR
                    val srcG = (((srcPx ushr 8) and 0xFF) / 255f) * tintG
                    val srcB = ((srcPx and 0xFF) / 255f) * tintB

                    val dstPx = targetPixels[dstRow + dx]
                    val dstA = (dstPx ushr 24) and 0xFF
                    val dstR = ((dstPx ushr 16) and 0xFF) / 255f
                    val dstG = ((dstPx ushr 8) and 0xFF) / 255f
                    val dstB = (dstPx and 0xFF) / 255f

                    if (mode == "overlay" || mode == "softlight") {
                        val outR = if (mode == "overlay") {
                            blendOverlay(srcR, dstR, srcA)
                        } else {
                            blendSoftLight(srcR, dstR, srcA)
                        }
                        val outG = if (mode == "overlay") {
                            blendOverlay(srcG, dstG, srcA)
                        } else {
                            blendSoftLight(srcG, dstG, srcA)
                        }
                        val outB = if (mode == "overlay") {
                            blendOverlay(srcB, dstB, srcA)
                        } else {
                            blendSoftLight(srcB, dstB, srcA)
                        }
                        val dstAF = dstA / 255f
                        val outA = if (mode == "overlay") {
                            srcA * srcA + dstAF * (1f - srcA)
                        } else {
                            dstAF * (1f + srcA)
                        }
                        targetPixels[dstRow + dx] = (outA.coerceIn(0f, 1f) * 255f).roundToInt().let { a ->
                            ((a.coerceIn(0, 255)) shl 24) or
                                ((outR * 255f).roundToInt().coerceIn(0, 255) shl 16) or
                                ((outG * 255f).roundToInt().coerceIn(0, 255) shl 8) or
                                ((outB * 255f).roundToInt().coerceIn(0, 255))
                        }
                        continue
                    }

                    val (blendR, blendG, blendB) = when (mode) {
                        "screen" -> Triple(
                            1f - (1f - dstR) * (1f - srcR),
                            1f - (1f - dstG) * (1f - srcG),
                            1f - (1f - dstB) * (1f - srcB)
                        )
                        "multiply" -> Triple(dstR * srcR, dstG * srcG, dstB * srcB)
                        "additive", "add" -> Triple(
                            (dstR + srcR).coerceIn(0f, 1f),
                            (dstG + srcG).coerceIn(0f, 1f),
                            (dstB + srcB).coerceIn(0f, 1f)
                        )
                        else -> Triple(srcR, srcG, srcB)
                    }

                    val outR = ((dstR + (blendR - dstR) * srcA).coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
                    val outG = ((dstG + (blendG - dstG) * srcA).coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
                    val outB = ((dstB + (blendB - dstB) * srcA).coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
                    val outA = max(dstA, (srcA * 255f).roundToInt().coerceIn(0, 255))
                    targetPixels[dstRow + dx] = (outA shl 24) or (outR shl 16) or (outG shl 8) or outB
                }
            }
            targetBitmap.setPixels(targetPixels, 0, vw, 0, 0, vw, vh)
            return placement
        }

        /**
         * SS-P3: deterministic CPU fallback compositor for any [CompiledScreenComposition] node
         * (`CAPTURE` `PRE_POST`/`POST_POST` or `DISPLAY_ONLY`), sharing [ScreenLayoutSolver] math,
         * intrinsic aspect ratio, explicit mirroring policy, flipbook, particles, and all 7 blend
         * modes with the OpenGL ES 3.0 path.
         */
        @JvmOverloads
        fun applyScreenSpaceToBitmap(
            targetBitmap: Bitmap,
            sourceBitmap: Bitmap,
            composition: CompiledScreenComposition,
            opacity: Float = 1.0f,
            blendMode: String = "alpha",
            isFrontCamera: Boolean = false,
            intrinsicAssetWidth: Int = sourceBitmap.width,
            intrinsicAssetHeight: Int = sourceBitmap.height,
            runtimeSafeMargins: SafeMargins? = null,
            rows: Int = 1,
            cols: Int = 1,
            fps: Float = 0f,
            loop: Boolean = true,
            renderTimeSec: Float = 0f,
            frameCount: Int = 0,
            explicitFrameIndex: Int = -1,
            startFrame: Int = 0,
            colorTint: FloatArray? = null,
            offsetNormX: Float = 0f,
            offsetNormY: Float = 0f,
            scaleFactorX: Float = 1f,
            scaleFactorY: Float = 1f
        ): ScreenLayoutSolver.SolvedScreenLayout {
            val vw = targetBitmap.width.coerceAtLeast(1)
            val vh = targetBitmap.height.coerceAtLeast(1)
            val aw = sourceBitmap.width.coerceAtLeast(1)
            val ah = sourceBitmap.height.coerceAtLeast(1)
            val r = rows.coerceAtLeast(1)
            val c = cols.coerceAtLeast(1)
            val layoutW = (if (intrinsicAssetWidth > 0) intrinsicAssetWidth else aw) / c
            val layoutH = (if (intrinsicAssetHeight > 0) intrinsicAssetHeight else ah) / r

            val solved = ScreenLayoutSolver.solve(
                layout = composition.layout,
                viewportWidth = vw,
                viewportHeight = vh,
                assetWidth = layoutW.coerceAtLeast(1),
                assetHeight = layoutH.coerceAtLeast(1),
                mirrorPolicy = composition.mirrorPolicy,
                isFrontCamera = isFrontCamera,
                runtimeSafeMargins = runtimeSafeMargins
            )
            val effOpacity = opacity.coerceIn(0f, 1f)
            if (effOpacity <= 1e-4f) return solved

            val uvRect = computeFlipbookUvRect(
                rows = r,
                cols = c,
                fps = fps,
                loop = loop,
                renderTimeSec = renderTimeSec,
                frameCount = frameCount,
                explicitFrameIndex = explicitFrameIndex,
                startFrame = startFrame,
                texWidth = aw,
                texHeight = ah
            )
            val fbU0 = uvRect[0]
            val fbV0 = uvRect[1]
            val fbUScale = uvRect[2]
            val fbVScale = uvRect[3]

            val tintR = colorTint?.getOrElse(0) { 1f }?.coerceIn(0f, 1f) ?: 1f
            val tintG = colorTint?.getOrElse(1) { 1f }?.coerceIn(0f, 1f) ?: 1f
            val tintB = colorTint?.getOrElse(2) { 1f }?.coerceIn(0f, 1f) ?: 1f

            val sfX = scaleFactorX.coerceAtLeast(0.01f)
            val sfY = scaleFactorY.coerceAtLeast(0.01f)
            val baseCx = (solved.dstLeftPx + solved.dstRightPx) * 0.5f + offsetNormX * vw.toFloat() * 0.5f
            val baseCy = (solved.dstTopPx + solved.dstBottomPx) * 0.5f - offsetNormY * vh.toFloat() * 0.5f
            val halfW = (solved.dstRightPx - solved.dstLeftPx) * 0.5f * sfX
            val halfH = (solved.dstBottomPx - solved.dstTopPx) * 0.5f * sfY
            val rawX0 = (baseCx - halfW).roundToInt()
            val rawY0 = (baseCy - halfH).roundToInt()
            val rawX1 = (baseCx + halfW).roundToInt()
            val rawY1 = (baseCy + halfH).roundToInt()
            val fullW = (rawX1 - rawX0).coerceAtLeast(1)
            val fullH = (rawY1 - rawY0).coerceAtLeast(1)
            val dstX0 = rawX0.coerceIn(0, vw)
            val dstY0 = rawY0.coerceIn(0, vh)
            val dstX1 = rawX1.coerceIn(dstX0, vw)
            val dstY1 = rawY1.coerceIn(dstY0, vh)
            if (dstX1 <= dstX0 || dstY1 <= dstY0) return solved

            val targetPixels = IntArray(vw * vh)
            val srcPixels = IntArray(aw * ah)
            targetBitmap.getPixels(targetPixels, 0, vw, 0, 0, vw, vh)
            sourceBitmap.getPixels(srcPixels, 0, aw, 0, 0, aw, ah)

            val mode = blendMode.lowercase()
            for (dy in dstY0 until dstY1) {
                val ty = ((dy - rawY0) + 0.5f) / fullH.toFloat()
                val localV = (solved.v0 + solved.vScale * ty).coerceIn(0f, 1f)
                val v = (fbV0 + localV * fbVScale).coerceIn(0f, 1f)
                val sy = (v * ah.toFloat()).toInt().coerceIn(0, ah - 1)
                val dstRow = dy * vw
                val srcRow = sy * aw
                for (dx in dstX0 until dstX1) {
                    val tx = ((dx - rawX0) + 0.5f) / fullW.toFloat()
                    val localU = (solved.u0 + solved.uScale * tx).coerceIn(0f, 1f)
                    val u = (fbU0 + localU * fbUScale).coerceIn(0f, 1f)
                    val sx = (u * aw.toFloat()).toInt().coerceIn(0, aw - 1)

                    val srcPx = srcPixels[srcRow + sx]
                    val srcA = if (mode == "opaque") {
                        effOpacity
                    } else {
                        (((srcPx ushr 24) and 0xFF) / 255f) * effOpacity
                    }
                    if (srcA <= 1e-4f) continue

                    val srcR = (((srcPx ushr 16) and 0xFF) / 255f) * tintR
                    val srcG = (((srcPx ushr 8) and 0xFF) / 255f) * tintG
                    val srcB = ((srcPx and 0xFF) / 255f) * tintB

                    val dstPx = targetPixels[dstRow + dx]
                    val dstA = (dstPx ushr 24) and 0xFF
                    val dstR = ((dstPx ushr 16) and 0xFF) / 255f
                    val dstG = ((dstPx ushr 8) and 0xFF) / 255f
                    val dstB = ((dstPx and 0xFF) / 255f)

                    if (mode == "overlay" || mode == "softlight") {
                        val outR = if (mode == "overlay") blendOverlay(srcR, dstR, srcA) else blendSoftLight(srcR, dstR, srcA)
                        val outG = if (mode == "overlay") blendOverlay(srcG, dstG, srcA) else blendSoftLight(srcG, dstG, srcA)
                        val outB = if (mode == "overlay") blendOverlay(srcB, dstB, srcA) else blendSoftLight(srcB, dstB, srcA)
                        val dstAF = dstA / 255f
                        val outA = if (mode == "overlay") srcA * srcA + dstAF * (1f - srcA) else dstAF * (1f + srcA)
                        targetPixels[dstRow + dx] = ((outA.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255) shl 24) or
                            ((outR * 255f).roundToInt().coerceIn(0, 255) shl 16) or
                            ((outG * 255f).roundToInt().coerceIn(0, 255) shl 8) or
                            ((outB * 255f).roundToInt().coerceIn(0, 255))
                        continue
                    }

                    val (blendR, blendG, blendB) = when (mode) {
                        "screen" -> Triple(
                            1f - (1f - dstR) * (1f - srcR),
                            1f - (1f - dstG) * (1f - srcG),
                            1f - (1f - dstB) * (1f - srcB)
                        )
                        "multiply" -> Triple(dstR * srcR, dstG * srcG, dstB * srcB)
                        "additive", "add" -> Triple(
                            (dstR + srcR).coerceIn(0f, 1f),
                            (dstG + srcG).coerceIn(0f, 1f),
                            (dstB + srcB).coerceIn(0f, 1f)
                        )
                        else -> Triple(srcR, srcG, srcB)
                    }

                    val outR = ((dstR + (blendR - dstR) * srcA).coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
                    val outG = ((dstG + (blendG - dstG) * srcA).coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
                    val outB = ((dstB + (blendB - dstB) * srcA).coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
                    val outA = max(dstA, (srcA * 255f).roundToInt().coerceIn(0, 255))
                    targetPixels[dstRow + dx] = (outA shl 24) or (outR shl 16) or (outG shl 8) or outB
                }
            }
            targetBitmap.setPixels(targetPixels, 0, vw, 0, 0, vw, vh)
            return solved
        }
    }

    private var vao = 0
    private var vbo = 0
    private var ibo = 0
    private val overlayMvpScratch = FloatArray(16)
    private val particleMvpScratch = FloatArray(16)
    private val particleStateScratch = FloatArray(5)
    private val flipbookUvScratch = floatArrayOf(0f, 0f, 1f, 1f)
    private val composedOverlayUvScratch = floatArrayOf(0f, 0f, 1f, 1f)
    private val spriteLayoutScratch = SpriteLayoutOut()
    private val spriteUvWindowScratch = floatArrayOf(0f, 0f, 1f, 1f)
    private val screenLayoutScratch = ScreenLayoutSolver.MutableSolvedScreenLayout()
    private val lastColorUniformScratch = floatArrayOf(1f, 1f, 1f, 1f)

    var lastFrontFaceMode: Int = GLES30.GL_CCW
        private set

    var lastOverlayPlacement: OverlayPlacement? = null
        private set

    /** SS-P2: solved screen-space layout from the most recent [renderScreenSpace] call. */
    var lastScreenLayout: ScreenLayoutSolver.SolvedScreenLayout? = null
        private set

    val lastFlipbookUvRect: FloatArray
        get() = flipbookUvScratch

    val lastComposedOverlayUvRect: FloatArray
        get() = composedOverlayUvScratch

    /** Composed sprite UV window after stretch (cover/tile) and flip, for the last [render] call. */
    val lastSpriteUvWindow: FloatArray
        get() = spriteUvWindowScratch

    val lastColorUniform: FloatArray
        get() = lastColorUniformScratch

    var lastRenderedInstanceCount: Int = 0
    /** Category 10 W4 (P-W4.0): camera-source texture bound for facial transfer (0 = none). */
    var lastCameraTextureId: Int = 0
        private set
    /** Category 10 W4 (P-W4.2): true when the last sprite bound landmark-driven transfer. */
    var lastTransferActive: Boolean = false
        private set

    /** SS-P4 (SS-14): cached GL uniform locations keyed by program handle. */
    private data class UniformLocations(
        val program: Int,
        val uMvp: Int,
        val uColor: Int,
        val uHasTexture: Int,
        val uUvRect: Int,
        val uTexture: Int,
        val uHasTransfer: Int,
        val uTransferStrength: Int,
        val uTransferFeather: Int,
        val uTransferFrame: Int,
        val uHasCameraTexture: Int,
        val uCameraTexture: Int
    )

    private val uniformCache = HashMap<Int, UniformLocations>(4)
    private var lastUniformLocations: UniformLocations? = null

    /** SS-P4 (SS-14): count of cache misses triggering `glGetUniformLocation` (exposed for tests). */
    internal var uniformLookupMissCount: Int = 0
        private set

    internal fun invalidateUniformCache() {
        uniformCache.clear()
        lastUniformLocations = null
    }

    private fun resolveUniformLocations(program: Int): UniformLocations {
        val last = lastUniformLocations
        if (last != null && last.program == program) return last
        val existing = uniformCache[program]
        if (existing != null) {
            lastUniformLocations = existing
            return existing
        }
        uniformLookupMissCount++
        val resolved = UniformLocations(
            program = program,
            uMvp = GLES30.glGetUniformLocation(program, "uMVP"),
            uColor = GLES30.glGetUniformLocation(program, "uColor"),
            uHasTexture = GLES30.glGetUniformLocation(program, "uHasTexture"),
            uUvRect = GLES30.glGetUniformLocation(program, "uUvRect"),
            uTexture = GLES30.glGetUniformLocation(program, "uTexture"),
            uHasTransfer = GLES30.glGetUniformLocation(program, "uHasTransfer"),
            uTransferStrength = GLES30.glGetUniformLocation(program, "uTransferStrength"),
            uTransferFeather = GLES30.glGetUniformLocation(program, "uTransferFeather"),
            uTransferFrame = GLES30.glGetUniformLocation(program, "uTransferFrame"),
            uHasCameraTexture = GLES30.glGetUniformLocation(program, "uHasCameraTexture"),
            uCameraTexture = GLES30.glGetUniformLocation(program, "uCameraTexture")
        )
        uniformCache[program] = resolved
        lastUniformLocations = resolved
        return resolved
    }

    @JvmOverloads
    fun init(resourceOwner: GlResourceOwner? = null) {
        invalidateUniformCache()
        vao = 0
        vbo = 0
        ibo = 0
        // Unit quad [-0.5, 0.5] with UVs
        val vertices = floatArrayOf(
            // x, y, z,   u, v
            -0.5f, -0.5f, 0f, 0f, 1f,
             0.5f, -0.5f, 0f, 1f, 1f,
             0.5f,  0.5f, 0f, 1f, 0f,
            -0.5f,  0.5f, 0f, 0f, 0f
        )
        val indices = shortArrayOf(0, 1, 2, 0, 2, 3)

        try {
            val vaos = IntArray(1); GLES30.glGenVertexArrays(1, vaos, 0)
            val vbos = IntArray(1); GLES30.glGenBuffers(1, vbos, 0)
            val ibos = IntArray(1); GLES30.glGenBuffers(1, ibos, 0)
            vao = vaos[0]; vbo = vbos[0]; ibo = ibos[0]

            resourceOwner?.trackVao(vao)
            resourceOwner?.trackBuffer(vbo)
            resourceOwner?.trackBuffer(ibo)

            if (vao != 0) {
                GLES30.glBindVertexArray(vao)

                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
                val fb = ByteBuffer.allocateDirect(vertices.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                fb.put(vertices).position(0)
                GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.size * 4, fb, GLES30.GL_STATIC_DRAW)

                GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, ibo)
                val sb = ByteBuffer.allocateDirect(indices.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
                sb.put(indices).position(0)
                GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, indices.size * 2, sb, GLES30.GL_STATIC_DRAW)

                val stride = 5 * 4
                GLES30.glEnableVertexAttribArray(0)
                GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, stride, 0)

                GLES30.glEnableVertexAttribArray(1)
                GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, stride, 3 * 4)

                GLES30.glEnableVertexAttribArray(2)
                GLES30.glVertexAttribPointer(2, 2, GLES30.GL_FLOAT, false, stride, 3 * 4)

                GLES30.glBindVertexArray(0)
            }
        } catch (_: Throwable) {
            // Headless JVM test environment
        }
    }

    @JvmOverloads
    fun render(
        node: CompiledNode,
        mvpMatrix: FloatArray,
        textureId: Int,
        opacity: Float,
        program: Int,
        frontFacing: Boolean = false,
        renderTimeSec: Float = 0f,
        colorTint: FloatArray? = null,
        explicitFrameIndex: Int = node.spriteFrameIndex,
        texWidth: Int = 0,
        texHeight: Int = 0,
        // Intrinsic (compile-time, full-resolution) dimensions used for stretch-mode geometry and
        // UV cropping. The uploaded texture may be tier-capped/downsampled, so its dimensions are
        // only used for the flipbook half-texel inset. Kept separate so SceneEvaluator (which reads
        // the compiled asset) and the GL draw agree on the aspect ratio.
        layoutTexWidth: Int = texWidth,
        layoutTexHeight: Int = texHeight,
        // R4c: bind the logarithmic-depth program variant's uniforms (no-op for linear).
        logDepthEnabled: Boolean = false,
        logDepthFarScale: Float = 0f,
        // R7: OIT peel layer state (no-op for linear programs).
        oitEnabled: Boolean = false,
        oitPass: Int = -1,
        oitPrevDepthTexId: Int = 0,
        oitInvViewportX: Float = 0f,
        oitInvViewportY: Float = 0f,
        // Category 10 W4 (P-W4.0): independent camera-source texture for facial transfer (0 = none).
        cameraTextureId: Int = 0,
        // Category 10 W4 (P-W4.2): live landmark frame [centerU, centerV, halfU, halfV].
        transferFrame: FloatArray? = null,
        transferStrength: Float = 0f,
        transferFeather: Float = 0.15f,
        // Category 10 W4.6: opt-in live landmark-driven deformable contour geometry.
        transferContour: FacialTransferContourFrame? = null
    ) {
        lastCameraTextureId = cameraTextureId
        lastTransferActive = false
        val frontFaceMode = FacePoseAdapter.glFrontFaceForCamera(frontFacing)
        lastFrontFaceMode = frontFaceMode
        val instanceCount = node.particleCount.coerceIn(1, 32)
        lastRenderedInstanceCount = instanceCount
        val tintR = colorTint?.getOrElse(0) { 1f }?.coerceIn(0f, 1f) ?: 1f
        val tintG = colorTint?.getOrElse(1) { 1f }?.coerceIn(0f, 1f) ?: 1f
        val tintB = colorTint?.getOrElse(2) { 1f }?.coerceIn(0f, 1f) ?: 1f
        val baseOpacity = opacity.coerceIn(0f, 1f)

        computeFlipbookUvRect(
            rows = node.spriteRows,
            cols = node.spriteCols,
            fps = node.spriteFps,
            loop = node.spriteLoop,
            renderTimeSec = renderTimeSec,
            outRect4 = flipbookUvScratch,
            frameCount = node.spriteFrameCount,
            explicitFrameIndex = explicitFrameIndex,
            startFrame = node.spriteStartFrame,
            texWidth = texWidth,
            texHeight = texHeight
        )
        computeSpriteLayoutInto(
            spriteLayoutScratch,
            node.spriteStretch,
            node.spriteWidthFW,
            node.spriteHeightFW,
            layoutTexWidth,
            layoutTexHeight,
            node.spriteFlipH,
            node.spriteFlipV
        )
        composeSpriteUvWindow(flipbookUvScratch, spriteLayoutScratch, spriteUvWindowScratch)
        lastColorUniformScratch[0] = tintR
        lastColorUniformScratch[1] = tintG
        lastColorUniformScratch[2] = tintB
        lastColorUniformScratch[3] = baseOpacity

        val contourActive = transferContour != null && transferContour.valid && transferContour.plan != null
        val transferActive = (transferFrame != null || contourActive) &&
            cameraTextureId != 0 && transferStrength > 0f
        if (transferActive) lastTransferActive = true
        if (vao == 0) return

        GLES30.glFrontFace(frontFaceMode)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glUseProgram(program)
        MaterialRegistry.applyLogDepthUniforms(program, logDepthEnabled, logDepthFarScale)
        MaterialRegistry.applyOitUniforms(
            program, oitEnabled, oitPass, oitPrevDepthTexId, oitInvViewportX, oitInvViewportY
        )
        val locs = resolveUniformLocations(program)
        val uMvpLoc = locs.uMvp
        val uColorLoc = locs.uColor
        val uHasTexLoc = locs.uHasTexture
        val uUvRectLoc = locs.uUvRect

        // Category 10 W4 (P-W4.2): landmark-driven transfer on the sprite's authored region.
        val uHasTransferLoc = locs.uHasTransfer
        val uTransferStrengthLoc = locs.uTransferStrength
        val uTransferFeatherLoc = locs.uTransferFeather
        val uTransferFrameLoc = locs.uTransferFrame
        val uHasCamLoc = locs.uHasCameraTexture
        if (uHasTransferLoc >= 0) GLES30.glUniform1i(uHasTransferLoc, if (transferActive) 1 else 0)
        if (uTransferStrengthLoc >= 0) GLES30.glUniform1f(uTransferStrengthLoc, transferStrength.coerceIn(0f, 1f))
        if (uTransferFeatherLoc >= 0) GLES30.glUniform1f(uTransferFeatherLoc, transferFeather.coerceIn(0f, 1f))
        if (uHasCamLoc >= 0) GLES30.glUniform1i(uHasCamLoc, if (cameraTextureId != 0) 1 else 0)
        // W4.6: upload contour mode/flags for every draw so a reused program cannot leak mode 1.
        FacialTransferContourBinder.bind(program, if (transferActive) transferContour else null)
        if (transferActive) {
            if (transferFrame != null && uTransferFrameLoc >= 0) {
                GLES30.glUniform4f(uTransferFrameLoc, transferFrame[0], transferFrame[1], transferFrame[2], transferFrame[3])
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cameraTextureId)
            if (locs.uCameraTexture >= 0) GLES30.glUniform1i(locs.uCameraTexture, 5)
        }

        GLES30.glUniform1i(uHasTexLoc, if (textureId != 0) 1 else 0)
        val tileWrap = textureId != 0 &&
            node.spriteStretch.trim().equals(CompiledNode.STRETCH_TILE, ignoreCase = true)
        if (textureId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
            if (tileWrap) {
                // Tile repeats the sprite's UV window; the cache uploads CLAMP_TO_EDGE by default.
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_REPEAT)
            }
            GLES30.glUniform1i(locs.uTexture, 0)
        }

        GLES30.glBindVertexArray(vao)
        for (pIdx in 0 until instanceCount) {
            evaluateParticleInstance(node, pIdx, renderTimeSec, particleStateScratch)
            val pDx = particleStateScratch[0]
            val pDy = particleStateScratch[1]
            val pScale = particleStateScratch[2]
            val pTwinkle = particleStateScratch[3]
            val pFrameOffset = particleStateScratch[4].toInt()
            val instOpacity = (baseOpacity * pTwinkle).coerceIn(0f, 1f)
            if (instOpacity <= 1e-4f) continue

            if (pIdx > 0 || pFrameOffset != 0) {
                computeFlipbookUvRect(
                    rows = node.spriteRows,
                    cols = node.spriteCols,
                    fps = node.spriteFps,
                    loop = node.spriteLoop,
                    renderTimeSec = renderTimeSec,
                    outRect4 = flipbookUvScratch,
                    frameCount = node.spriteFrameCount,
                    explicitFrameIndex = explicitFrameIndex,
                    startFrame = node.spriteStartFrame + pFrameOffset,
                    texWidth = texWidth,
                    texHeight = texHeight
                )
                composeSpriteUvWindow(flipbookUvScratch, spriteLayoutScratch, spriteUvWindowScratch)
            }
            if (pDx != 0f || pDy != 0f || pScale != 1f) {
                System.arraycopy(mvpMatrix, 0, particleMvpScratch, 0, 16)
                Matrix.translateM(particleMvpScratch, 0, pDx, pDy, 0f)
                Matrix.scaleM(particleMvpScratch, 0, pScale, pScale, 1f)
                GLES30.glUniformMatrix4fv(uMvpLoc, 1, false, particleMvpScratch, 0)
            } else {
                GLES30.glUniformMatrix4fv(uMvpLoc, 1, false, mvpMatrix, 0)
            }

            GLES30.glUniform4f(uColorLoc, tintR, tintG, tintB, instOpacity)
            if (uUvRectLoc >= 0) {
                GLES30.glUniform4f(
                    uUvRectLoc,
                    spriteUvWindowScratch[0],
                    spriteUvWindowScratch[1],
                    spriteUvWindowScratch[2],
                    spriteUvWindowScratch[3]
                )
            }
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, 6, GLES30.GL_UNSIGNED_SHORT, 0)
        }
        GLES30.glBindVertexArray(0)
        if (transferActive) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        if (textureId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            if (tileWrap) {
                // Restore the cache's default wrap so other draws of this texture are unaffected.
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
    }

    /**
     * Renders a screen-space `node.overlay@1` (`OVERLAY_NODES`, Stage 8) after post-processing.
     * Uses unmirrored NDC placement so text/timestamps/frames are never horizontally flipped,
     * and composes `placement.u0..u1, v0..v1` cover-crop UVs with the active flipbook frame cell.
     */
    @JvmOverloads
    fun renderOverlay(
        node: CompiledNode,
        textureId: Int,
        opacity: Float,
        program: Int,
        viewportWidth: Int,
        viewportHeight: Int,
        assetWidth: Int = viewportWidth,
        assetHeight: Int = viewportHeight,
        renderTimeSec: Float = 0f,
        colorTint: FloatArray? = null,
        explicitFrameIndex: Int = node.spriteFrameIndex
    ): OverlayPlacement {
        val r = node.spriteRows.coerceAtLeast(1)
        val c = node.spriteCols.coerceAtLeast(1)
        val placement = computeOverlayPlacement(
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            assetWidth = (assetWidth / c).coerceAtLeast(1),
            assetHeight = (assetHeight / r).coerceAtLeast(1),
            fit = node.overlayFit,
            safeArea = node.overlaySafeArea
        )
        computeFlipbookUvRect(
            rows = r,
            cols = c,
            fps = node.spriteFps,
            loop = node.spriteLoop,
            renderTimeSec = renderTimeSec,
            outRect4 = flipbookUvScratch,
            frameCount = node.spriteFrameCount,
            explicitFrameIndex = explicitFrameIndex,
            startFrame = node.spriteStartFrame,
            texWidth = assetWidth,
            texHeight = assetHeight
        )
        composeOverlayUvRect(placement, flipbookUvScratch, composedOverlayUvScratch)
        val tintR = colorTint?.getOrElse(0) { 1f }?.coerceIn(0f, 1f) ?: 1f
        val tintG = colorTint?.getOrElse(1) { 1f }?.coerceIn(0f, 1f) ?: 1f
        val tintB = colorTint?.getOrElse(2) { 1f }?.coerceIn(0f, 1f) ?: 1f
        val baseOpacity = opacity.coerceIn(0f, 1f)
        lastColorUniformScratch[0] = tintR
        lastColorUniformScratch[1] = tintG
        lastColorUniformScratch[2] = tintB
        lastColorUniformScratch[3] = baseOpacity
        val instanceCount = node.particleCount.coerceIn(1, 32)
        lastOverlayPlacement = placement
        lastFrontFaceMode = GLES30.GL_CCW
        lastRenderedInstanceCount = instanceCount
        if (vao == 0 || program == 0) return placement

        val vw = viewportWidth.coerceAtLeast(1).toFloat()
        val vh = viewportHeight.coerceAtLeast(1).toFloat()
        val ndcLeft = (placement.dstLeftPx / vw) * 2f - 1f
        val ndcRight = (placement.dstRightPx / vw) * 2f - 1f
        val ndcTop = 1f - (placement.dstTopPx / vh) * 2f
        val ndcBottom = 1f - (placement.dstBottomPx / vh) * 2f

        val centerX = (ndcLeft + ndcRight) * 0.5f
        val centerY = (ndcBottom + ndcTop) * 0.5f
        val scaleX = (ndcRight - ndcLeft)
        val scaleY = (ndcTop - ndcBottom)

        Matrix.setIdentityM(overlayMvpScratch, 0)
        Matrix.translateM(overlayMvpScratch, 0, centerX, centerY, 0f)
        Matrix.scaleM(overlayMvpScratch, 0, scaleX, scaleY, 1f)

        GLES30.glFrontFace(GLES30.GL_CCW)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(program)

        val locs = resolveUniformLocations(program)
        val uMvpLoc = locs.uMvp
        val uColorLoc = locs.uColor
        val uHasTexLoc = locs.uHasTexture
        val uUvRectLoc = locs.uUvRect

        GLES30.glUniform1i(uHasTexLoc, if (textureId != 0) 1 else 0)
        if (textureId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
            GLES30.glUniform1i(locs.uTexture, 0)
        }

        GLES30.glBindVertexArray(vao)
        for (pIdx in 0 until instanceCount) {
            evaluateParticleInstance(node, pIdx, renderTimeSec, particleStateScratch)
            val pDx = particleStateScratch[0]
            val pDy = particleStateScratch[1]
            val pScale = particleStateScratch[2]
            val pTwinkle = particleStateScratch[3]
            val pFrameOffset = particleStateScratch[4].toInt()
            val instOpacity = (baseOpacity * pTwinkle).coerceIn(0f, 1f)
            if (instOpacity <= 1e-4f) continue

            if (pIdx > 0 || pFrameOffset != 0) {
                computeFlipbookUvRect(
                    rows = r,
                    cols = c,
                    fps = node.spriteFps,
                    loop = node.spriteLoop,
                    renderTimeSec = renderTimeSec,
                    outRect4 = flipbookUvScratch,
                    frameCount = node.spriteFrameCount,
                    explicitFrameIndex = explicitFrameIndex,
                    startFrame = node.spriteStartFrame + pFrameOffset,
                    texWidth = assetWidth,
                    texHeight = assetHeight
                )
                composeOverlayUvRect(placement, flipbookUvScratch, composedOverlayUvScratch)
            }
            if (pDx != 0f || pDy != 0f || pScale != 1f) {
                Matrix.setIdentityM(particleMvpScratch, 0)
                Matrix.translateM(particleMvpScratch, 0, centerX + pDx, centerY + pDy, 0f)
                Matrix.scaleM(particleMvpScratch, 0, scaleX * pScale, scaleY * pScale, 1f)
                GLES30.glUniformMatrix4fv(uMvpLoc, 1, false, particleMvpScratch, 0)
            } else {
                GLES30.glUniformMatrix4fv(uMvpLoc, 1, false, overlayMvpScratch, 0)
            }
            GLES30.glUniform4f(uColorLoc, tintR, tintG, tintB, instOpacity)
            if (uUvRectLoc >= 0) {
                GLES30.glUniform4f(
                    uUvRectLoc,
                    composedOverlayUvScratch[0],
                    composedOverlayUvScratch[1],
                    composedOverlayUvScratch[2],
                    composedOverlayUvScratch[3]
                )
            }
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, 6, GLES30.GL_UNSIGNED_SHORT, 0)
        }
        GLES30.glBindVertexArray(0)
        if (textureId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        return placement
    }

    /**
     * SS-P2: renders any screen-space composition node (`CAPTURE` `PRE_POST`/`POST_POST` or
     * `DISPLAY_ONLY`) using [ScreenLayoutSolver] and the existing unit-quad VAO + unlit shader
     * (zero extra render targets, copies, or readbacks).
     */
    @JvmOverloads
    fun renderScreenSpace(
        node: CompiledNode,
        composition: CompiledScreenComposition,
        textureId: Int,
        opacity: Float,
        program: Int,
        viewportWidth: Int,
        viewportHeight: Int,
        assetWidth: Int = viewportWidth,
        assetHeight: Int = viewportHeight,
        isFrontCamera: Boolean = false,
        runtimeSafeMargins: SafeMargins? = null,
        renderTimeSec: Float = 0f,
        colorTint: FloatArray? = null,
        explicitFrameIndex: Int = node.spriteFrameIndex,
        extraOffsetX: Float = 0f,
        extraOffsetY: Float = 0f,
        extraScaleX: Float = 1f,
        extraScaleY: Float = 1f,
        extraRotZRad: Float = 0f
    ): ScreenLayoutSolver.SolvedScreenLayout {
        val r = node.spriteRows.coerceAtLeast(1)
        val c = node.spriteCols.coerceAtLeast(1)
        val cellW = (if (assetWidth > 0) assetWidth else viewportWidth.coerceAtLeast(1)) / c
        val cellH = (if (assetHeight > 0) assetHeight else viewportHeight.coerceAtLeast(1)) / r
        ScreenLayoutSolver.solveInto(
            out = screenLayoutScratch,
            layout = composition.layout,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            assetWidth = cellW.coerceAtLeast(1),
            assetHeight = cellH.coerceAtLeast(1),
            mirrorPolicy = composition.mirrorPolicy,
            isFrontCamera = isFrontCamera,
            runtimeSafeMargins = runtimeSafeMargins
        )
        val solved = screenLayoutScratch.toImmutable()
        lastScreenLayout = solved
        computeFlipbookUvRect(
            rows = r,
            cols = c,
            fps = node.spriteFps,
            loop = node.spriteLoop,
            renderTimeSec = renderTimeSec,
            outRect4 = flipbookUvScratch,
            frameCount = node.spriteFrameCount,
            explicitFrameIndex = explicitFrameIndex,
            startFrame = node.spriteStartFrame,
            texWidth = assetWidth,
            texHeight = assetHeight
        )
        ScreenLayoutSolver.composeUvWithFlipbook(
            solved = screenLayoutScratch,
            flipbookRect4 = flipbookUvScratch,
            outRect4 = composedOverlayUvScratch
        )
        val tintR = colorTint?.getOrElse(0) { 1f }?.coerceIn(0f, 1f) ?: 1f
        val tintG = colorTint?.getOrElse(1) { 1f }?.coerceIn(0f, 1f) ?: 1f
        val tintB = colorTint?.getOrElse(2) { 1f }?.coerceIn(0f, 1f) ?: 1f
        val baseOpacity = opacity.coerceIn(0f, 1f)
        lastColorUniformScratch[0] = tintR
        lastColorUniformScratch[1] = tintG
        lastColorUniformScratch[2] = tintB
        lastColorUniformScratch[3] = baseOpacity
        val instanceCount = node.particleCount.coerceIn(1, 32)
        lastFrontFaceMode = GLES30.GL_CCW
        lastRenderedInstanceCount = instanceCount
        if (vao == 0 || program == 0) return solved

        screenLayoutScratch.writeMvp(
            out16 = overlayMvpScratch,
            extraOffsetX = extraOffsetX,
            extraOffsetY = extraOffsetY,
            extraScaleX = extraScaleX,
            extraScaleY = extraScaleY,
            extraRotZRad = extraRotZRad
        )

        GLES30.glFrontFace(GLES30.GL_CCW)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(program)

        val locs = resolveUniformLocations(program)
        val uMvpLoc = locs.uMvp
        val uColorLoc = locs.uColor
        val uHasTexLoc = locs.uHasTexture
        val uUvRectLoc = locs.uUvRect
        if (locs.uHasTransfer >= 0) GLES30.glUniform1i(locs.uHasTransfer, 0)
        FacialTransferContourBinder.bind(program, null)

        GLES30.glUniform1i(uHasTexLoc, if (textureId != 0) 1 else 0)
        if (textureId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
            GLES30.glUniform1i(locs.uTexture, 0)
        }

        GLES30.glBindVertexArray(vao)
        for (pIdx in 0 until instanceCount) {
            evaluateParticleInstance(node, pIdx, renderTimeSec, particleStateScratch)
            val pDx = particleStateScratch[0]
            val pDy = particleStateScratch[1]
            val pScale = particleStateScratch[2]
            val pTwinkle = particleStateScratch[3]
            val pFrameOffset = particleStateScratch[4].toInt()
            val instOpacity = (baseOpacity * pTwinkle).coerceIn(0f, 1f)
            if (instOpacity <= 1e-4f) continue

            if (pIdx > 0 || pFrameOffset != 0) {
                computeFlipbookUvRect(
                    rows = r,
                    cols = c,
                    fps = node.spriteFps,
                    loop = node.spriteLoop,
                    renderTimeSec = renderTimeSec,
                    outRect4 = flipbookUvScratch,
                    frameCount = node.spriteFrameCount,
                    explicitFrameIndex = explicitFrameIndex,
                    startFrame = node.spriteStartFrame + pFrameOffset,
                    texWidth = assetWidth,
                    texHeight = assetHeight
                )
                ScreenLayoutSolver.composeUvWithFlipbook(
                    solved = screenLayoutScratch,
                    flipbookRect4 = flipbookUvScratch,
                    outRect4 = composedOverlayUvScratch
                )
            }
            if (pDx != 0f || pDy != 0f || pScale != 1f) {
                screenLayoutScratch.writeMvp(
                    out16 = particleMvpScratch,
                    extraOffsetX = extraOffsetX + pDx,
                    extraOffsetY = extraOffsetY + pDy,
                    extraScaleX = extraScaleX * pScale,
                    extraScaleY = extraScaleY * pScale,
                    extraRotZRad = extraRotZRad
                )
                GLES30.glUniformMatrix4fv(uMvpLoc, 1, false, particleMvpScratch, 0)
            } else {
                GLES30.glUniformMatrix4fv(uMvpLoc, 1, false, overlayMvpScratch, 0)
            }
            GLES30.glUniform4f(uColorLoc, tintR, tintG, tintB, instOpacity)
            if (uUvRectLoc >= 0) {
                GLES30.glUniform4f(
                    uUvRectLoc,
                    composedOverlayUvScratch[0],
                    composedOverlayUvScratch[1],
                    composedOverlayUvScratch[2],
                    composedOverlayUvScratch[3]
                )
            }
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, 6, GLES30.GL_UNSIGNED_SHORT, 0)
        }
        GLES30.glBindVertexArray(0)
        if (textureId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        return solved
    }

    @JvmOverloads
    fun release(resourceOwner: GlResourceOwner? = null) {
        invalidateUniformCache()
        if (resourceOwner != null) {
            if (vao != 0) resourceOwner.queueDeleteVao(vao)
            if (vbo != 0) resourceOwner.queueDeleteBuffer(vbo)
            if (ibo != 0) resourceOwner.queueDeleteBuffer(ibo)
        } else {
            try {
                if (vao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
                if (vbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(vbo), 0)
                if (ibo != 0) GLES30.glDeleteBuffers(1, intArrayOf(ibo), 0)
            } catch (_: Throwable) {
            }
        }
        vao = 0; vbo = 0; ibo = 0
    }
}
