package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CacheManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sizesSeparateThumbnailCacheFromTempFiles() {
        val cacheDir = tempFolder.newFolder("cache")
        writeFile(File(cacheDir, ".nomedia"), 8)
        writeFile(File(cacheDir, "${CacheManager.GLIDE_CACHE_DIR}/nested/thumb.jpg"), 100)
        writeFile(File(cacheDir, "smb_open_cache/video.mp4"), 40)
        writeFile(File(cacheDir, "text_preview.txt"), 2)

        val sizes = CacheManager.cacheSizes(cacheDir)

        assertEquals(100L, sizes.thumbnail)
        assertEquals(42L, sizes.temp)
    }

    @Test
    fun clearTempFilesKeepsThumbnailsAndNomedia() {
        val cacheDir = tempFolder.newFolder("cache")
        val nomedia = writeFile(File(cacheDir, ".nomedia"), 1)
        val thumbnail = writeFile(File(cacheDir, "${CacheManager.GLIDE_CACHE_DIR}/thumb.jpg"), 10)
        val smbCache = writeFile(File(cacheDir, "smb_open_cache/file.bin"), 20)
        val textCache = writeFile(File(cacheDir, "text_preview.txt"), 30)

        CacheManager.clearTempFiles(cacheDir)

        assertTrue(nomedia.exists())
        assertTrue(thumbnail.exists())
        assertFalse(smbCache.exists())
        assertFalse(smbCache.parentFile!!.exists())
        assertFalse(textCache.exists())
        assertEquals(0L, CacheManager.tempCacheSize(cacheDir))
        assertEquals(10L, CacheManager.thumbnailCacheSize(cacheDir))
    }

    @Test
    fun missingCacheDirectoryReportsEmptySizes() {
        val missing = File(tempFolder.root, "missing")

        assertEquals(0L, CacheManager.thumbnailCacheSize(missing))
        assertEquals(0L, CacheManager.tempCacheSize(missing))
        CacheManager.clearTempFiles(missing)
        assertEquals(0L, CacheManager.tempCacheSize(missing))
    }

    @Test
    fun autoClearRequiresThresholdAndElapsedInterval() {
        val overThreshold = CacheManager.CacheSizes(
            thumbnail = 400L * 1024 * 1024,
            temp = 101L * 1024 * 1024
        )
        val interval = CacheManager.AUTO_CLEAR_INTERVAL_MS

        assertTrue(
            CacheManager.shouldAutoClear(overThreshold, lastClearTime = 0L, now = interval + 1)
        )
        assertFalse(
            CacheManager.shouldAutoClear(
                overThreshold,
                lastClearTime = 100L,
                now = 100L + interval
            )
        )
    }

    @Test
    fun autoClearSkipsWhenCacheAtOrBelowThreshold() {
        val atThreshold = CacheManager.CacheSizes(
            thumbnail = 400L * 1024 * 1024,
            temp = 100L * 1024 * 1024
        )
        val belowThreshold = CacheManager.CacheSizes(thumbnail = 0L, temp = 100L)
        val now = CacheManager.AUTO_CLEAR_INTERVAL_MS + 1

        assertFalse(CacheManager.shouldAutoClear(atThreshold, lastClearTime = 0L, now = now))
        assertFalse(CacheManager.shouldAutoClear(belowThreshold, lastClearTime = 0L, now = now))
    }

    private fun writeFile(file: File, size: Int): File {
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(size))
        return file
    }
}
