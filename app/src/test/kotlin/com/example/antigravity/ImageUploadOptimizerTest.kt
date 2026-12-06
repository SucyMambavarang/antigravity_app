package com.example.antigravity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ImageUploadOptimizerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `batch output filenames remain distinct within same millisecond and identical displayName`() {
        val fixedTs = 1_733_500_000_000L
        val names = (0 until 5).map { idx ->
            ImageUploadOptimizer.buildUniqueOutputFilename("photo.png", index = idx, timestampMs = fixedTs)
        }
        assertEquals(5, names.toSet().size)
        names.forEach { name ->
            assertTrue(name.startsWith("photo_${fixedTs}_"))
            assertTrue(name.endsWith(".jpg"))
        }

        val fallbackA = ImageUploadOptimizer.buildUniqueOutputFilename(null, index = 0, timestampMs = fixedTs)
        val fallbackB = ImageUploadOptimizer.buildUniqueOutputFilename("   ", index = 1, timestampMs = fixedTs)
        assertNotEquals(fallbackA, fallbackB)
        assertTrue(fallbackA.startsWith("image_"))
    }

    @Test
    fun `shouldSkipByMimeType preserves non-images, gifs, svgs, and nulls while optimizing raster images`() {
        assertTrue(ImageUploadOptimizer.shouldSkipByMimeType(null))
        assertTrue(ImageUploadOptimizer.shouldSkipByMimeType("application/pdf"))
        assertTrue(ImageUploadOptimizer.shouldSkipByMimeType("image/gif"))
        assertTrue(ImageUploadOptimizer.shouldSkipByMimeType("image/svg+xml"))
        assertFalse(ImageUploadOptimizer.shouldSkipByMimeType("image/png"))
        assertFalse(ImageUploadOptimizer.shouldSkipByMimeType("IMAGE/JPEG"))
        assertFalse(ImageUploadOptimizer.shouldSkipByMimeType("image/heic"))
    }

    @Test
    fun `cleanupExpiredFilesInDir deletes files older than 6 hours and keeps recent files`() {
        val dir = tempFolder.newFolder("upload_opt")
        val now = 1_733_500_000_000L
        val oldFile = File(dir, "old.jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(now - ImageUploadOptimizer.MAX_CACHE_AGE_MS - 1_000L)
        }
        val freshFile = File(dir, "fresh.jpg").apply {
            writeBytes(byteArrayOf(4, 5, 6))
            setLastModified(now - 60_000L)
        }

        val deleted = ImageUploadOptimizer.cleanupExpiredFilesInDir(dir, nowMs = now)
        assertEquals(1, deleted)
        assertFalse(oldFile.exists())
        assertTrue(freshFile.exists())
    }
}
