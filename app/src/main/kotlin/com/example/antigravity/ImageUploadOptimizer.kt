package com.example.antigravity

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Accelerates mobile file uploads over remote tunnels / proxies by compressing oversized
 * screenshots and camera photos (e.g. 8-15 MB PNG/RAW/JPEG -> ~220-350 KB crisp JPEG at max 2048px)
 * on a background thread while keeping non-image files, GIFs, SVGs, and small images 100% untouched.
 */
object ImageUploadOptimizer {

    private const val MIN_COMPRESS_BYTES = 450 * 1024L // Skip small images < 450 KB
    private const val MAX_DIMENSION_PX = 2048
    private const val JPEG_QUALITY = 86
    private const val CACHE_SUBDIR = "upload_opt"
    internal const val MAX_CACHE_AGE_MS = 6 * 60 * 60 * 1000L // Clean up temp files older than 6h
    private val outputSeq = AtomicInteger(0)

    internal fun shouldSkipByMimeType(mimeType: String?): Boolean {
        val lower = mimeType?.lowercase()?.trim() ?: return true
        return !lower.startsWith("image/") || lower.contains("gif") || lower.contains("svg")
    }

    internal fun sanitizeBaseName(displayName: String?): String {
        return (displayName ?: "")
            .substringBeforeLast('.')
            .replace(Regex("""[^\w\-\u4e00-\u9fa5]"""), "_")
            .take(48)
            .ifBlank { "image" }
    }

    internal fun buildUniqueOutputFilename(
        displayName: String?,
        index: Int,
        timestampMs: Long = System.currentTimeMillis(),
        seq: Int = outputSeq.incrementAndGet()
    ): String {
        val baseName = sanitizeBaseName(displayName)
        return "${baseName}_${timestampMs}_${index}_${seq}.jpg"
    }

    internal fun cleanupExpiredFilesInDir(dir: File, nowMs: Long = System.currentTimeMillis()): Int {
        if (!dir.exists() || !dir.isDirectory) return 0
        val cutoff = nowMs - MAX_CACHE_AGE_MS
        var deleted = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.lastModified() < cutoff && f.delete()) {
                deleted++
            }
        }
        return deleted
    }

    fun optimizeUrisIfNeeded(
        context: Context,
        uris: Array<Uri>,
        enabled: Boolean
    ): Array<Uri> {
        if (!enabled || uris.isEmpty()) return uris
        cleanupOldCacheFiles(context)

        return Array(uris.size) { index ->
            optimizeSingleUri(context, uris[index], index) ?: uris[index]
        }
    }

    private fun optimizeSingleUri(context: Context, uri: Uri, index: Int): Uri? {
        try {
            val resolver = context.contentResolver
            val mimeType = resolver.getType(uri)?.lowercase() ?: return null

            // Keep animated GIFs, vector SVGs, and non-images strictly untouched
            if (shouldSkipByMimeType(mimeType)) {
                return null
            }

            var displayName = "upload_${System.currentTimeMillis()}"
            var fileSize = -1L
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                            displayName = cursor.getString(nameIdx)
                        }
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            fileSize = cursor.getLong(sizeIdx)
                        }
                    }
                }

            if (fileSize in 1 until MIN_COMPRESS_BYTES) {
                return null
            }

            // 1. Probe bounds without allocating pixel memory
            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            }
            val srcWidth = boundsOpts.outWidth
            val srcHeight = boundsOpts.outHeight
            if (srcWidth <= 0 || srcHeight <= 0) return null

            // 2. Read EXIF orientation
            val rotationDegrees = resolver.openInputStream(uri)?.use { stream ->
                readExifRotation(stream)
            } ?: 0

            // 3. Calculate power-of-two sample size + exact target scale
            var sampleSize = 1
            val longestSide = max(srcWidth, srcHeight)
            while ((longestSide / sampleSize) > MAX_DIMENSION_PX * 2) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: return null

            val curLongest = max(decoded.width, decoded.height)
            val scale = if (curLongest > MAX_DIMENSION_PX) {
                MAX_DIMENSION_PX.toFloat() / curLongest.toFloat()
            } else {
                1f
            }

            val finalBitmap = if (scale < 0.999f || rotationDegrees != 0) {
                val matrix = Matrix().apply {
                    if (scale < 0.999f) {
                        postScale(scale, scale)
                    }
                    if (rotationDegrees != 0) {
                        postRotate(rotationDegrees.toFloat())
                    }
                }
                val transformed = Bitmap.createBitmap(
                    decoded,
                    0,
                    0,
                    decoded.width,
                    decoded.height,
                    matrix,
                    true
                )
                if (transformed !== decoded) {
                    decoded.recycle()
                }
                transformed
            } else {
                decoded
            }

            // Composite onto opaque white/dark background only if PNG had alpha? JPEG has no alpha,
            // flatten onto clean white canvas if bitmap has transparency so transparent UI captures stay readable.
            val jpegReadyBitmap = if (finalBitmap.hasAlpha()) {
                val flattened = Bitmap.createBitmap(
                    finalBitmap.width,
                    finalBitmap.height,
                    Bitmap.Config.RGB_565
                )
                val canvas = android.graphics.Canvas(flattened)
                canvas.drawColor(android.graphics.Color.WHITE)
                canvas.drawBitmap(finalBitmap, 0f, 0f, null)
                finalBitmap.recycle()
                flattened
            } else {
                finalBitmap
            }

            val outDir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
            val outFile = File(outDir, buildUniqueOutputFilename(displayName, index))

            FileOutputStream(outFile).use { fos ->
                jpegReadyBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos)
                fos.flush()
            }
            jpegReadyBitmap.recycle()

            // Only use compressed version if it actually reduced payload size
            if (fileSize > 0 && outFile.length() >= fileSize) {
                outFile.delete()
                return null
            }

            return FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
        } catch (_: Throwable) {
            return null
        }
    }

    private fun readExifRotation(stream: java.io.InputStream): Int {
        return try {
            val exif = ExifInterface(stream)
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun cleanupOldCacheFiles(context: Context) {
        try {
            cleanupExpiredFilesInDir(File(context.cacheDir, CACHE_SUBDIR))
        } catch (_: Exception) {}
    }
}
