package com.example.util

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream

object MediaStoreSaver {

    /** A08: explicit save outcome for MediaStore photo and video persistence. */
    sealed class SaveResult {
        data class Saved(val uri: Uri, val bytesWritten: Long) : SaveResult()
        data class Failed(val reason: String, val cause: Throwable? = null) : SaveResult()
    }

    /**
     * A08: writes [bitmap] as JPEG to MediaStore, verifying `compress(...) == true` and
     * `bytesWritten > 0L` before clearing `IS_PENDING = 0`. Cleans up failed pending entries (or
     * partial legacy files) on any failure.
     */
    suspend fun saveBitmapResult(
        context: Context,
        bitmap: Bitmap,
        title: String = "Xelvic_Photo"
    ): SaveResult = withContext(Dispatchers.IO) {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return@withContext SaveResult.Failed("Invalid or recycled bitmap")
        }
        val filename = "${title}_${System.currentTimeMillis()}.jpg"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Xelvic")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = try {
                resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
            } catch (t: Throwable) {
                return@withContext SaveResult.Failed("MediaStore insert failed: ${t.message}", t)
            } ?: return@withContext SaveResult.Failed("MediaStore insert returned null URI")

            return@withContext try {
                val rawStream = resolver.openOutputStream(uri)
                    ?: throw IOException("MediaStore openOutputStream returned null for $uri")
                val counting = CountingOutputStream(rawStream)
                val compressed = counting.use { out ->
                    val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    out.flush()
                    ok
                }
                if (!compressed || counting.bytesWritten <= 0L) {
                    throw IOException("JPEG compression failed (compressed=$compressed, bytes=${counting.bytesWritten})")
                }
                val publishValues = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(uri, publishValues, null, null)
                SaveResult.Saved(uri = uri, bytesWritten = counting.bytesWritten)
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                SaveResult.Failed("Failed to write photo to MediaStore: ${t.message}", t)
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Xelvic")
            dir.mkdirs()
            val file = File(dir, filename)
            return@withContext try {
                val compressed = FileOutputStream(file).use { stream ->
                    val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)
                    stream.flush()
                    ok
                }
                val size = file.length()
                if (!compressed || size <= 0L) {
                    throw IOException("JPEG compression failed (compressed=$compressed, bytes=$size)")
                }
                SaveResult.Saved(uri = Uri.fromFile(file), bytesWritten = size)
            } catch (t: Throwable) {
                runCatching { file.delete() }
                SaveResult.Failed("Failed to write photo file: ${t.message}", t)
            }
        }
    }

    suspend fun saveBitmap(context: Context, bitmap: Bitmap, title: String = "Xelvic_Photo"): Uri? =
        (saveBitmapResult(context, bitmap, title) as? SaveResult.Saved)?.uri

    /**
     * A08: writes [videoFile] to MediaStore, verifying all bytes were written (`bytesCopied ==
     * expectedBytes > 0`) before clearing `IS_PENDING = 0`. Cleans up failed pending entries (or
     * partial legacy files) on any failure.
     */
    suspend fun saveVideoResult(
        context: Context,
        videoFile: File,
        title: String = "Xelvic_Video"
    ): SaveResult = withContext(Dispatchers.IO) {
        if (!videoFile.isFile) {
            return@withContext SaveResult.Failed("Recorded video file does not exist")
        }
        val expectedBytes = videoFile.length()
        if (expectedBytes <= 0L) {
            return@withContext SaveResult.Failed("Recorded video file is empty")
        }
        val filename = "${title}_${System.currentTimeMillis()}.mp4"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Xelvic")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = try {
                resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, contentValues)
            } catch (t: Throwable) {
                return@withContext SaveResult.Failed("MediaStore video insert failed: ${t.message}", t)
            } ?: return@withContext SaveResult.Failed("MediaStore video insert returned null URI")

            return@withContext try {
                val rawStream = resolver.openOutputStream(uri)
                    ?: throw IOException("MediaStore openOutputStream returned null for $uri")
                val copied = rawStream.use { outStream ->
                    videoFile.inputStream().use { inStream ->
                        val n = inStream.copyTo(outStream)
                        outStream.flush()
                        n
                    }
                }
                if (copied <= 0L || copied != expectedBytes) {
                    throw IOException("Incomplete video copy (copied=$copied, expected=$expectedBytes)")
                }
                val publishValues = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                resolver.update(uri, publishValues, null, null)
                SaveResult.Saved(uri = uri, bytesWritten = copied)
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                SaveResult.Failed("Failed to write video to MediaStore: ${t.message}", t)
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Xelvic")
            dir.mkdirs()
            val destFile = File(dir, filename)
            return@withContext try {
                val copied = videoFile.inputStream().use { inStream ->
                    FileOutputStream(destFile).use { outStream ->
                        val n = inStream.copyTo(outStream)
                        outStream.flush()
                        n
                    }
                }
                if (copied <= 0L || copied != expectedBytes || destFile.length() != expectedBytes) {
                    throw IOException("Incomplete video file copy (copied=$copied, expected=$expectedBytes)")
                }
                SaveResult.Saved(uri = Uri.fromFile(destFile), bytesWritten = copied)
            } catch (t: Throwable) {
                runCatching { destFile.delete() }
                SaveResult.Failed("Failed to write video file: ${t.message}", t)
            }
        }
    }

    suspend fun saveVideo(context: Context, videoFile: File, title: String = "Xelvic_Video"): Uri? =
        (saveVideoResult(context, videoFile, title) as? SaveResult.Saved)?.uri

    /**
     * A08: unified manual & auto-stop video finalization decision helper so both paths reject
     * errored/empty recordings, clean invalid files, and report explicit save outcomes consistently.
     */
    suspend fun finalizeAndSaveVideoRecording(
        context: Context,
        result: com.example.engine.capture.VideoRecorderPipeline.RecordingResult
    ): SaveResult {
        if (result.errorMessage != null) {
            runCatching { result.outputFile.delete() }
            return SaveResult.Failed("Video recording failed: ${result.errorMessage}")
        }
        if (!result.outputFile.isFile || result.outputFile.length() <= 0L) {
            runCatching { result.outputFile.delete() }
            return SaveResult.Failed("Video recording produced an empty or missing file")
        }
        return saveVideoResult(context, result.outputFile)
    }

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            bytesWritten += len.toLong()
        }
    }
}
