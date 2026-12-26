package dev.weixiao.wxfilemanager.utils

import android.content.Context
import dev.weixiao.wxfilemanager.model.FileModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.mozilla.universalchardet.UniversalDetector
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import kotlin.coroutines.coroutineContext

object TextFileLoader {

    /** 文本会在内存中完整解码、加高亮 span 并参与搜索，因此按内存上限而非磁盘大小控制。 */
    const val MEMORY_LIMIT_BYTES: Long = 10L * 1024 * 1024

    sealed class LoadResult {
        data class Success(
            val content: String,
            val charset: Charset,
            val autoDetected: Boolean
        ) : LoadResult()

        data class TooLarge(val size: Long) : LoadResult()
        data class Error(val throwable: Throwable) : LoadResult()
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun load(
        context: Context,
        file: FileModel,
        charsetOverride: Charset? = null
    ): LoadResult = withContext(Dispatchers.IO) {
        try {
            if (file.size > MEMORY_LIMIT_BYTES) {
                return@withContext LoadResult.TooLarge(file.size)
            }

            val bytes: ByteArray = if (file.isSmb) {
                loadFromSmb(file)
            } else {
                loadFromLocal(file)
            }

            val charset = charsetOverride ?: detectCharset(bytes)
            val content = String(bytes, charset)
            LoadResult.Success(content, charset, autoDetected = charsetOverride == null)
        } catch (e: TooLargeTextException) {
            LoadResult.TooLarge(e.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoadResult.Error(e)
        }
    }

    /**
     * 清理本工具产生的所有临时缓存文件。
     */
    fun cleanupCache(context: Context) {
        try {
            context.cacheDir.listFiles { f ->
                f.name.startsWith(CACHE_PREFIX) && f.name.endsWith(CACHE_SUFFIX)
            }?.forEach { it.delete() }
        } catch (_: Throwable) {
            // 忽略清理失败
        }
    }

    private fun detectCharset(bytes: ByteArray): Charset {
        if (bytes.isEmpty()) return Charsets.UTF_8
        val detector = UniversalDetector(null)
        val sampleLen = minOf(bytes.size, 8192)
        detector.handleData(bytes, 0, sampleLen)
        detector.dataEnd()
        val detected = detector.detectedCharset
        detector.reset()
        return if (detected.isNullOrEmpty()) {
            Charsets.UTF_8
        } else {
            runCatching { Charset.forName(detected) }.getOrDefault(Charsets.UTF_8)
        }
    }

    private suspend fun loadFromLocal(file: FileModel): ByteArray {
        val localFile = File(file.path)
        val length = localFile.length()
        if (length > MEMORY_LIMIT_BYTES) throw TooLargeTextException(length)
        return localFile.inputStream().use { it.readAtMost(MEMORY_LIMIT_BYTES) }
    }

    private suspend fun loadFromSmb(file: FileModel): ByteArray {
        val input: InputStream = SmbManager.getInputStream(file.path)
            ?: throw IOException("Failed to open SMB stream: ${file.path}")
        return input.use { it.readAtMost(MEMORY_LIMIT_BYTES) }
    }

    /**
     * 最多读取 [limit] 字节。即使文件大小信息缺失或过期，也不会把超大文件整个读入堆。
     * 每读取一块检查一次协程取消，切换编码或离开页面时可以尽早停止。
     */
    private suspend fun InputStream.readAtMost(limit: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            coroutineContext.ensureActive()
            val read = read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) throw TooLargeTextException(total)
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private class TooLargeTextException(val size: Long) : Exception()

    private const val CACHE_PREFIX = "text_viewer_"
    private const val CACHE_SUFFIX = ".tmp"
}
