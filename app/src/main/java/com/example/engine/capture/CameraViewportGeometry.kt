package com.example.engine.capture

import android.graphics.Rect
import android.media.ExifInterface
import android.opengl.Matrix
import java.io.ByteArrayInputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A07 — Unified camera geometry ownership across OES preview/video, MediaPipe analysis, and still
 * photo capture.
 *
 * All stages derive crop, sensor/display rotation, FILL_CENTER viewport fitting, and single-stage
 * front-camera mirroring from this common descriptor so there is never double rotation, double
 * crop, or double mirror.
 */
data class NormalizedCropRect(
    val left: Float = 0f,
    val top: Float = 0f,
    val width: Float = 1f,
    val height: Float = 1f
) {
    val right: Float get() = (left + width).coerceIn(0f, 1f)
    val bottom: Float get() = (top + height).coerceIn(0f, 1f)

    val isFullFrame: Boolean
        get() = left <= 1e-4f && top <= 1e-4f && width >= 0.9999f && height >= 0.9999f

    fun normalizedClamped(): NormalizedCropRect {
        val l = left.coerceIn(0f, 0.99f)
        val t = top.coerceIn(0f, 0.99f)
        val w = width.coerceIn(0.01f, (1f - l).coerceAtLeast(0.01f))
        val h = height.coerceIn(0.01f, (1f - t).coerceAtLeast(0.01f))
        return NormalizedCropRect(l, t, w, h)
    }

    /** Converts this normalized crop rect into clamped pixel bounds inside [bufferWidth]x[bufferHeight]. */
    fun toPixelRect(bufferWidth: Int, bufferHeight: Int): Rect {
        val bw = bufferWidth.coerceAtLeast(1)
        val bh = bufferHeight.coerceAtLeast(1)
        val clamped = normalizedClamped()
        val l = (clamped.left * bw).roundToInt().coerceIn(0, bw - 1)
        val t = (clamped.top * bh).roundToInt().coerceIn(0, bh - 1)
        val r = ((clamped.left + clamped.width) * bw).roundToInt().coerceIn(l + 1, bw)
        val b = ((clamped.top + clamped.height) * bh).roundToInt().coerceIn(t + 1, bh)
        return Rect(l, t, r, b)
    }

    /**
     * Transforms a raw-buffer normalized crop rect through a clockwise image rotation (`0/90/180/270`)
     * into the rotated buffer's normalized coordinate space.
     */
    fun rotateClockwise(rotationDegrees: Int): NormalizedCropRect {
        val c = normalizedClamped()
        return when (CameraViewportGeometry.normalizeRotationDegrees(rotationDegrees)) {
            90 -> NormalizedCropRect(
                left = (1f - (c.top + c.height)).coerceIn(0f, 1f),
                top = c.left,
                width = c.height,
                height = c.width
            ).normalizedClamped()
            180 -> NormalizedCropRect(
                left = (1f - (c.left + c.width)).coerceIn(0f, 1f),
                top = (1f - (c.top + c.height)).coerceIn(0f, 1f),
                width = c.width,
                height = c.height
            ).normalizedClamped()
            270 -> NormalizedCropRect(
                left = c.top,
                top = (1f - (c.left + c.width)).coerceIn(0f, 1f),
                width = c.height,
                height = c.width
            ).normalizedClamped()
            else -> c
        }
    }

    companion object {
        val FULL = NormalizedCropRect(0f, 0f, 1f, 1f)

        fun fromPixelRect(rect: Rect?, bufferWidth: Int, bufferHeight: Int): NormalizedCropRect {
            if (rect == null || bufferWidth <= 0 || bufferHeight <= 0) return FULL
            val wPx = rect.width()
            val hPx = rect.height()
            if (wPx <= 0 || hPx <= 0) return FULL
            val bw = bufferWidth.toFloat()
            val bh = bufferHeight.toFloat()
            val left = (rect.left / bw).coerceIn(0f, 1f)
            val top = (rect.top / bh).coerceIn(0f, 1f)
            val width = (wPx / bw).coerceIn(0.01f, (1f - left).coerceAtLeast(0.01f))
            val height = (hPx / bh).coerceIn(0.01f, (1f - top).coerceAtLeast(0.01f))
            return NormalizedCropRect(left, top, width, height)
        }
    }
}

/**
 * Shared FILL_CENTER aspect-fitting result between an oriented crop and a target viewport.
 * - `scaleU`, `scaleV` in `(0, 1]`: UV span sampled from the upright crop by OES preview/video.
 * - `imageToViewScaleX`, `imageToViewScaleY` in `[1, inf)`: scale from upright crop -> view for landmarks.
 */
data class FillCenterScale(
    val scaleU: Float,
    val scaleV: Float,
    val imageToViewScaleX: Float,
    val imageToViewScaleY: Float,
    val cropAspectRatio: Float,
    val viewAspectRatio: Float
)

/**
 * Reconciled still-capture geometry produced from `ImageProxy` metadata, decoded JPEG dimensions,
 * and JPEG EXIF orientation so `StillPipeline` applies crop, rotation, and front-camera mirroring
 * at most once.
 */
data class StillCaptureGeometry(
    val effectiveRotationDegrees: Int,
    val effectiveSourceAlreadyMirrored: Boolean,
    val bufferCropRect: NormalizedCropRect,
    val targetAspectRatio: Float?,
    val isFrontCamera: Boolean,
    val jpegWasPreRotated: Boolean = false,
    val jpegWasPreCropped: Boolean = false
)

/**
 * Pixel crop box inside an upright bitmap matching `FILL_CENTER` to a target aspect ratio.
 */
data class PixelCropBox(
    val leftPx: Int,
    val topPx: Int,
    val widthPx: Int,
    val heightPx: Int
)

/**
 * Single authoritative camera viewport geometry descriptor shared by:
 * - OES Preview & Video (`computeOesInputMatrix`)
 * - MediaPipe Analysis (`forAnalysisFrame` + `computeAnalysisImageToViewTransform`)
 * - Still Capture (`reconcileStillCaptureGeometry` + `computeFillCenterPixelCrop`)
 */
data class CameraViewportGeometry(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val viewportWidth: Int,
    val viewportHeight: Int,
    /** Total clockwise rotation (0/90/180/270) from raw buffer to upright display orientation. */
    val rotationDegrees: Int = 0,
    /** Display target rotation (0/90/180/270); applied as remaining rotation when [hasCameraTransform] is true. */
    val targetRotationDegrees: Int = 0,
    /** CameraX `TransformationInfo.hasCameraTransform()`. */
    val hasCameraTransform: Boolean = false,
    /** Desired output horizontal mirror (`true` for front camera preview/video/photo). */
    val mirrorH: Boolean = true,
    val mirrorV: Boolean = false,
    /** CameraX `TransformationInfo.isMirroring()` — true when the SurfaceTexture transform already mirrors H. */
    val sourceTransformMirroredH: Boolean = false,
    val cropCenter: Boolean = true,
    /** Normalized crop rect in raw buffer coordinates (`TransformationInfo.cropRect` / `ImageProxy.cropRect`). */
    val cropRect: NormalizedCropRect = NormalizedCropRect.FULL
) {
    val viewportAspectRatio: Float
        get() = viewportWidth.coerceAtLeast(1).toFloat() / viewportHeight.coerceAtLeast(1).toFloat()

    /**
     * Oriented crop dimensions `(width, height)` in display-upright coordinates.
     *
     * Matches CameraX `PreviewTransformation.getRotatedViewportSize()`: dimension swap reflects the
     * TOTAL orientation swap between the raw buffer (`sourceWidth x sourceHeight`, `cropRect`) and
     * the upright viewport — NOT `targetRotationDegrees` alone when `hasCameraTransform == true`.
     */
    fun orientedCropDimensions(rawSurfaceTransform16: FloatArray? = null): Pair<Float, Float> {
        val rawRotNorm = normalizeRotationDegrees(rotationDegrees)
        val targetRotNorm = normalizeRotationDegrees(targetRotationDegrees)
        val isIdentityRawSt = isIdentityMatrix(rawSurfaceTransform16)
        val hasRot90Or270InRawSt = !isIdentityRawSt &&
            rawSurfaceTransform16 != null &&
            abs(rawSurfaceTransform16[1]) > abs(rawSurfaceTransform16[0])

        val swapDims = if (hasCameraTransform) {
            if (!isIdentityRawSt) {
                hasRot90Or270InRawSt xor (targetRotNorm == 90 || targetRotNorm == 270)
            } else {
                rawRotNorm == 90 || rawRotNorm == 270
            }
        } else {
            rawRotNorm == 90 || rawRotNorm == 270
        }

        val c = cropRect.normalizedClamped()
        val srcW = sourceWidth.coerceAtLeast(1).toFloat()
        val srcH = sourceHeight.coerceAtLeast(1).toFloat()
        val orientedW = (if (swapDims) srcH * c.height else srcW * c.width).coerceAtLeast(1f)
        val orientedH = (if (swapDims) srcW * c.width else srcH * c.height).coerceAtLeast(1f)
        return orientedW to orientedH
    }

    fun orientedCropAspectRatio(rawSurfaceTransform16: FloatArray? = null): Float {
        val (w, h) = orientedCropDimensions(rawSurfaceTransform16)
        return w / h.coerceAtLeast(1f)
    }

    /**
     * Computes the single-owner 4x4 OES/2D UV texture transform matrix mapping viewport UVs
     * `[0, 1]^2` -> sampled camera texture UVs:
     * 1. Single-stage mirror (`mirrorH != sourceTransformMirroredH`) — metadata-driven, never
     *    guessed from `SurfaceTexture` determinant.
     * 2. Single-stage `FILL_CENTER` crop fitting `orientedCropDimensions` into `viewportWidth x viewportHeight`.
     * 3. Remaining rotation (`targetRotationDegrees` when `hasCameraTransform == true`, else `rotationDegrees`).
     * 4. Buffer crop rect mapping `[0, 1]^2` into `cropRect` (applied once).
     * 5. `rawSurfaceTransform16` composition (if present).
     */
    fun computeOesInputMatrix(
        rawSurfaceTransform16: FloatArray? = null,
        outMatrix16: FloatArray = FloatArray(16)
    ): FloatArray {
        val rawRotNorm = normalizeRotationDegrees(rotationDegrees)
        val targetRotNorm = normalizeRotationDegrees(targetRotationDegrees)
        val effectiveRotNorm = if (hasCameraTransform) targetRotNorm else rawRotNorm
        val isIdentityRawSt = isIdentityMatrix(rawSurfaceTransform16)

        val (orientedSrcW, orientedSrcH) = orientedCropDimensions(rawSurfaceTransform16)
        val fill = computeFillCenterScale(
            cropAspectRatio = orientedSrcW / orientedSrcH.coerceAtLeast(1f),
            viewAspectRatio = viewportAspectRatio,
            cropCenter = cropCenter
        )

        // Single-stage metadata-driven horizontal mirror: never inferred from rawSt determinant.
        val shouldMirrorU = mirrorH != sourceTransformMirroredH
        val signU = if (shouldMirrorU) -1f else 1f
        val signV = if (mirrorV) -1f else 1f

        val contentAdjust = FloatArray(16)
        val cropAdjust = FloatArray(16)
        val scratch = FloatArray(16)
        val scratch2 = FloatArray(16)

        Matrix.setIdentityM(contentAdjust, 0)
        Matrix.translateM(contentAdjust, 0, 0.5f, 0.5f, 0f)
        if (effectiveRotNorm != 0) {
            val hasVerticalFlipInRawSt = !isIdentityRawSt &&
                rawSurfaceTransform16 != null &&
                rawSurfaceTransform16[5] < 0f
            val angleDeg = if (hasVerticalFlipInRawSt) {
                effectiveRotNorm.toFloat()
            } else {
                -effectiveRotNorm.toFloat()
            }
            Matrix.rotateM(contentAdjust, 0, angleDeg, 0f, 0f, 1f)
        }
        Matrix.scaleM(contentAdjust, 0, signU * fill.scaleU, signV * fill.scaleV, 1f)
        Matrix.translateM(contentAdjust, 0, -0.5f, -0.5f, 0f)

        // A07: the raw SurfaceTexture matrix maps upright-frame UVs into raw buffer pixel
        // coordinates, which is the coordinate domain of `cropRect`. Apply the crop AFTER the raw
        // matrix so a rotated camera transform (hasCameraTransform == true) crops the raw X/Y axes
        // instead of rotating a pre-raw crop rectangle onto the wrong axis.
        val upright = if (rawSurfaceTransform16 != null && rawSurfaceTransform16.size >= 16) {
            Matrix.multiplyMM(scratch2, 0, rawSurfaceTransform16, 0, contentAdjust, 0)
            scratch2
        } else {
            contentAdjust
        }
        val c = cropRect.normalizedClamped()
        if (c.isFullFrame) {
            System.arraycopy(upright, 0, outMatrix16, 0, 16)
        } else {
            Matrix.setIdentityM(cropAdjust, 0)
            Matrix.translateM(cropAdjust, 0, c.left, c.top, 0f)
            Matrix.scaleM(cropAdjust, 0, c.width, c.height, 1f)
            Matrix.multiplyMM(scratch, 0, cropAdjust, 0, upright, 0)
            System.arraycopy(scratch, 0, outMatrix16, 0, 16)
        }
        return outMatrix16
    }

    /**
     * Computes the row-major 3x3 normalized `upright-analysis-crop [0,1]^2 -> visible-view [0,1]^2`
     * transform using the exact same `FILL_CENTER` scale and single-stage front-camera mirror as
     * [computeOesInputMatrix].
     */
    fun computeAnalysisImageToViewTransform(outMatrix9: FloatArray = FloatArray(9)): FloatArray {
        return computeFillCenterImageToViewTransform(
            cropAspectRatio = orientedCropAspectRatio(),
            viewAspectRatio = viewportAspectRatio,
            isFrontCamera = mirrorH,
            outMatrix9 = outMatrix9
        )
    }

    fun toInputOptions(pausable: Boolean = true): CameraInputSurface.InputOptions {
        val c = cropRect.normalizedClamped()
        return CameraInputSurface.InputOptions(
            cropCenter = cropCenter,
            mirrorH = mirrorH,
            mirrorV = mirrorV,
            pausable = pausable,
            rotationDegrees = rotationDegrees,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            hasCameraTransform = hasCameraTransform,
            targetRotationDegrees = targetRotationDegrees,
            cropLeft = c.left,
            cropTop = c.top,
            cropWidth = c.width,
            cropHeight = c.height,
            sourceTransformMirroredH = sourceTransformMirroredH
        )
    }

    companion object {
        fun normalizeRotationDegrees(rotationDegrees: Int): Int {
            val snapped = ((rotationDegrees % 360) + 360) % 360
            return when (snapped) {
                90, 180, 270 -> snapped
                else -> 0
            }
        }

        fun isIdentityMatrix(m: FloatArray?): Boolean {
            if (m == null || m.size < 16) return true
            return abs(m[0] - 1f) < 1e-4f &&
                abs(m[5] - 1f) < 1e-4f &&
                abs(m[1]) < 1e-4f &&
                abs(m[4]) < 1e-4f
        }

        fun fromInputOptions(options: CameraInputSurface.InputOptions): CameraViewportGeometry =
            CameraViewportGeometry(
                sourceWidth = options.sourceWidth.coerceAtLeast(1),
                sourceHeight = options.sourceHeight.coerceAtLeast(1),
                viewportWidth = options.viewportWidth.coerceAtLeast(1),
                viewportHeight = options.viewportHeight.coerceAtLeast(1),
                rotationDegrees = options.rotationDegrees,
                targetRotationDegrees = options.targetRotationDegrees,
                hasCameraTransform = options.hasCameraTransform,
                mirrorH = options.mirrorH,
                mirrorV = options.mirrorV,
                sourceTransformMirroredH = options.sourceTransformMirroredH,
                cropCenter = options.cropCenter,
                cropRect = NormalizedCropRect(
                    left = options.cropLeft,
                    top = options.cropTop,
                    width = options.cropWidth,
                    height = options.cropHeight
                ).normalizedClamped()
            )

        fun forAnalysisFrame(
            bufferWidth: Int,
            bufferHeight: Int,
            cropRect: Rect?,
            rotationDegrees: Int,
            viewportWidth: Int,
            viewportHeight: Int,
            isFrontCamera: Boolean
        ): CameraViewportGeometry = CameraViewportGeometry(
            sourceWidth = bufferWidth.coerceAtLeast(1),
            sourceHeight = bufferHeight.coerceAtLeast(1),
            viewportWidth = viewportWidth.coerceAtLeast(1),
            viewportHeight = viewportHeight.coerceAtLeast(1),
            rotationDegrees = normalizeRotationDegrees(rotationDegrees),
            targetRotationDegrees = 0,
            hasCameraTransform = false,
            mirrorH = isFrontCamera,
            mirrorV = false,
            sourceTransformMirroredH = false,
            cropCenter = true,
            cropRect = NormalizedCropRect.fromPixelRect(cropRect, bufferWidth, bufferHeight)
        )

        fun computeFillCenterScale(
            cropAspectRatio: Float,
            viewAspectRatio: Float,
            cropCenter: Boolean = true
        ): FillCenterScale {
            val safeCrop = if (cropAspectRatio.isFinite() && cropAspectRatio > 0.01f) cropAspectRatio else 9f / 16f
            val safeView = if (viewAspectRatio.isFinite() && viewAspectRatio > 0.01f) viewAspectRatio else safeCrop

            var scaleU = 1f
            var scaleV = 1f
            var imgToViewX = 1f
            var imgToViewY = 1f

            if (cropCenter && abs(safeCrop - safeView) > 1e-4f) {
                if (safeCrop > safeView) {
                    // Crop is wider than viewport: trim horizontal edges (scaleU < 1, imgToViewX > 1)
                    scaleU = (safeView / safeCrop).coerceIn(0.05f, 1f)
                    imgToViewX = safeCrop / safeView
                } else {
                    // Crop is taller than viewport: trim vertical edges (scaleV < 1, imgToViewY > 1)
                    scaleV = (safeCrop / safeView).coerceIn(0.05f, 1f)
                    imgToViewY = safeView / safeCrop
                }
            }
            return FillCenterScale(
                scaleU = scaleU,
                scaleV = scaleV,
                imageToViewScaleX = imgToViewX,
                imageToViewScaleY = imgToViewY,
                cropAspectRatio = safeCrop,
                viewAspectRatio = safeView
            )
        }

        fun computeFillCenterImageToViewTransform(
            cropAspectRatio: Float,
            viewAspectRatio: Float,
            isFrontCamera: Boolean,
            outMatrix9: FloatArray = FloatArray(9)
        ): FloatArray {
            val fill = computeFillCenterScale(cropAspectRatio, viewAspectRatio, cropCenter = true)
            val scaleX = fill.imageToViewScaleX
            val scaleY = fill.imageToViewScaleY

            outMatrix9[0] = if (isFrontCamera) -scaleX else scaleX
            outMatrix9[1] = 0f
            outMatrix9[2] = if (isFrontCamera) 0.5f * (1f + scaleX) else 0.5f * (1f - scaleX)

            outMatrix9[3] = 0f
            outMatrix9[4] = scaleY
            outMatrix9[5] = 0.5f * (1f - scaleY)

            outMatrix9[6] = 0f
            outMatrix9[7] = 0f
            outMatrix9[8] = 1f
            return outMatrix9
        }

        /**
         * Computes the exact `FILL_CENTER` pixel crop box inside an upright bitmap to fit
         * [targetAspectRatio], matching [computeFillCenterScale].
         */
        fun computeFillCenterPixelCrop(
            orientedWidth: Int,
            orientedHeight: Int,
            targetAspectRatio: Float?
        ): PixelCropBox {
            val w = orientedWidth.coerceAtLeast(1)
            val h = orientedHeight.coerceAtLeast(1)
            if (targetAspectRatio == null || !targetAspectRatio.isFinite() || targetAspectRatio <= 0f) {
                return PixelCropBox(0, 0, w, h)
            }
            val currentAspect = w.toFloat() / h.toFloat()
            if (abs(currentAspect - targetAspectRatio) < 0.01f) {
                return PixelCropBox(0, 0, w, h)
            }
            val fill = computeFillCenterScale(currentAspect, targetAspectRatio, cropCenter = true)
            return if (currentAspect > targetAspectRatio) {
                val newW = (w * fill.scaleU).roundToInt().coerceIn(1, w)
                val left = ((w - newW) / 2).coerceAtLeast(0)
                PixelCropBox(left, 0, newW, h)
            } else {
                val newH = (h * fill.scaleV).roundToInt().coerceIn(1, h)
                val top = ((h - newH) / 2).coerceAtLeast(0)
                PixelCropBox(0, top, w, newH)
            }
        }

        /** Reads EXIF orientation tag from raw JPEG bytes; returns `ORIENTATION_UNDEFINED` on non-JPEG/error. */
        fun readJpegExifOrientation(jpegBytes: ByteArray): Int {
            if (jpegBytes.size < 4) return ExifInterface.ORIENTATION_UNDEFINED
            return try {
                ExifInterface(ByteArrayInputStream(jpegBytes)).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_UNDEFINED
                )
            } catch (_: Throwable) {
                ExifInterface.ORIENTATION_UNDEFINED
            }
        }

        /** Maps an `ExifInterface.ORIENTATION_*` constant to `(clockwiseRotationDegrees, isMirroredH)`. */
        fun decodeExifOrientation(exifOrientation: Int): Pair<Int, Boolean> = when (exifOrientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> 0 to true
            ExifInterface.ORIENTATION_ROTATE_180 -> 180 to false
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180 to true
            ExifInterface.ORIENTATION_TRANSPOSE -> 90 to true
            ExifInterface.ORIENTATION_ROTATE_90 -> 90 to false
            ExifInterface.ORIENTATION_TRANSVERSE -> 270 to true
            ExifInterface.ORIENTATION_ROTATE_270 -> 270 to false
            else -> 0 to false
        }

        /**
         * Reconciles `ImageProxy` dimensions, `ImageProxy.cropRect`, `ImageProxy.imageInfo.rotationDegrees`,
         * decoded JPEG pixel dimensions, and JPEG EXIF orientation into ONE authoritative still-capture
         * geometry so rotation, crop, and front-camera mirroring are each applied at most once.
         */
        fun reconcileStillCaptureGeometry(
            decodedWidth: Int,
            decodedHeight: Int,
            proxyWidth: Int = 0,
            proxyHeight: Int = 0,
            proxyCropRect: Rect? = null,
            imageInfoRotationDegrees: Int = 0,
            exifOrientation: Int = ExifInterface.ORIENTATION_UNDEFINED,
            isFrontCamera: Boolean = true,
            sourceAlreadyMirrored: Boolean = false,
            targetAspectRatio: Float? = null
        ): StillCaptureGeometry {
            val decW = decodedWidth.coerceAtLeast(1)
            val decH = decodedHeight.coerceAtLeast(1)
            val infoRot = normalizeRotationDegrees(imageInfoRotationDegrees)
            val (exifRot, exifMirroredH) = decodeExifOrientation(exifOrientation)

            // Detect HAL-pre-rotated JPEG: proxy reports unrotated WxH (or cropRect) and 90/270
            // rotation, while decoded JPEG already has swapped HxW pixels and no remaining EXIF
            // rotation. Handles both full-frame pre-rotated and pre-rotated + pre-cropped JPEGs.
            val cropMatchesPreRotated = proxyCropRect != null &&
                proxyCropRect.width() > 0 && proxyCropRect.height() > 0 &&
                proxyCropRect.width() != proxyCropRect.height() &&
                decW == proxyCropRect.height() && decH == proxyCropRect.width()
            val jpegPreRotatedByInfoRot = proxyWidth > 0 && proxyHeight > 0 &&
                (infoRot == 90 || infoRot == 270) &&
                exifRot == 0 &&
                ((proxyWidth != proxyHeight && decW == proxyHeight && decH == proxyWidth) ||
                    cropMatchesPreRotated)

            val effectiveRotation = when {
                jpegPreRotatedByInfoRot -> 0
                infoRot != 0 -> infoRot
                exifRot != 0 -> exifRot
                else -> 0
            }

            val effectiveSourceMirrored = sourceAlreadyMirrored || exifMirroredH

            var jpegPreCropped = false
            val rawCrop = if (proxyCropRect != null && proxyWidth > 0 && proxyHeight > 0) {
                NormalizedCropRect.fromPixelRect(proxyCropRect, proxyWidth, proxyHeight)
            } else {
                NormalizedCropRect.FULL
            }

            val effectiveCrop = if (rawCrop.isFullFrame || proxyCropRect == null) {
                NormalizedCropRect.FULL
            } else if (!jpegPreRotatedByInfoRot &&
                decW == proxyCropRect.width() && decH == proxyCropRect.height() &&
                (decW != proxyWidth || decH != proxyHeight)
            ) {
                // HAL already cropped JPEG pixels to proxyCropRect -> do NOT double-crop!
                jpegPreCropped = true
                NormalizedCropRect.FULL
            } else if (jpegPreRotatedByInfoRot) {
                if (decW == proxyCropRect.height() && decH == proxyCropRect.width() &&
                    (proxyCropRect.width() != proxyWidth || proxyCropRect.height() != proxyHeight)
                ) {
                    // HAL already rotated AND cropped JPEG pixels -> do NOT double-crop or double-rotate!
                    jpegPreCropped = true
                    NormalizedCropRect.FULL
                } else {
                    // HAL rotated full buffer without cropping -> transform cropRect into rotated space.
                    rawCrop.rotateClockwise(infoRot)
                }
            } else {
                rawCrop
            }

            return StillCaptureGeometry(
                effectiveRotationDegrees = effectiveRotation,
                effectiveSourceAlreadyMirrored = effectiveSourceMirrored,
                bufferCropRect = effectiveCrop,
                targetAspectRatio = targetAspectRatio,
                isFrontCamera = isFrontCamera,
                jpegWasPreRotated = jpegPreRotatedByInfoRot,
                jpegWasPreCropped = jpegPreCropped
            )
        }
    }
}
