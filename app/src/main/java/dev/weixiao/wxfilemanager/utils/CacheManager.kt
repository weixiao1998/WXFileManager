package dev.weixiao.wxfilemanager.utils

import java.io.File

/**
 * 应用缓存目录的统一入口。
 *
 * 缓存目录分为两类：
 * - 缩略图缓存（Glide 磁盘缓存），由 Glide 负责清理；
 * - 临时文件（SMB 下载缓存、文本预览、FFmpeg 缩略图等），可直接删除。
 */
object CacheManager {

    const val GLIDE_CACHE_DIR = "image_manager_disk_cache"
    const val AUTO_CLEAR_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000
    const val AUTO_CLEAR_THRESHOLD_BYTES = 500L * 1024 * 1024
    private const val NOMEDIA_FILE = ".nomedia"

    data class CacheSizes(val thumbnail: Long, val temp: Long)

    fun cacheSizes(cacheDir: File): CacheSizes =
        CacheSizes(thumbnailCacheSize(cacheDir), tempCacheSize(cacheDir))

    /** 距上次清理超过 7 天，且缩略图与临时文件总量超过 500 MB 时才自动清理。 */
    fun shouldAutoClear(sizes: CacheSizes, lastClearTime: Long, now: Long): Boolean {
        val total = sizes.thumbnail + sizes.temp
        return total > AUTO_CLEAR_THRESHOLD_BYTES &&
            now - lastClearTime > AUTO_CLEAR_INTERVAL_MS
    }

    fun thumbnailCacheSize(cacheDir: File): Long =
        sizeOf(File(cacheDir, GLIDE_CACHE_DIR))

    fun tempCacheSize(cacheDir: File): Long =
        cacheDir.listFiles()
            ?.filter { isTempEntry(it) }
            ?.sumOf { sizeOf(it) }
            ?: 0L

    /** 删除临时文件，保留 .nomedia 与缩略图缓存。 */
    fun clearTempFiles(cacheDir: File) {
        cacheDir.listFiles()
            ?.filter { isTempEntry(it) }
            ?.forEach { it.deleteRecursively() }
    }

    private fun isTempEntry(file: File): Boolean =
        file.name != NOMEDIA_FILE && file.name != GLIDE_CACHE_DIR

    private fun sizeOf(file: File): Long =
        if (file.isDirectory) file.listFiles()?.sumOf { sizeOf(it) } ?: 0L else file.length()
}
