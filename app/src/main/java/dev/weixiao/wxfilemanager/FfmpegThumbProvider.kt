package dev.weixiao.wxfilemanager

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.util.Log
import dev.weixiao.wxfilemanager.utils.VideoThumbnailPolicy
import dev.weixiao.wxfilemanager.utils.VideoThumbnailSampler
import wseemann.media.FFmpegMediaMetadataRetriever
import java.io.File
import java.io.FileOutputStream

/**
 * 在独立进程 (:ffmpeg_thumb) 中运行 FFmpeg 缩略图提取。
 * 当 FFmpeg 原生层发生 SIGABRT 时，仅本进程崩溃，主进程不受影响。
 */
class FfmpegThumbProvider : ContentProvider() {

    companion object {
        private const val TAG = "FfmpegThumbProvider"
        const val AUTHORITY = "dev.weixiao.wxfilemanager.ffmpeg_thumb"
        const val METHOD_EXTRACT = "extract"
        private val ffmpegLock = Any()
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_EXTRACT || arg == null) return null
        val inputPath = arg
        val width = extras?.getInt("width", 320) ?: 320
        val height = extras?.getInt("height", 320) ?: 320
        val sequentialSeek = extras?.getBoolean("sequential", false) ?: false
        val durationOverrideUs = extras?.getLong("durationUs", 0L) ?: 0L
        val sourceLabel = extras?.getString("label") ?: ""
        val aviMinimal = extras?.getBoolean("aviMinimal", false) ?: false
        val aviMinimalSync = extras?.getBoolean("aviMinimalSync", false) ?: false
        val candidateTimesUs = extras?.getLongArray("candidateTimesUs")?.toList()
        val ctx = context ?: return null

        // 串行化 FFmpeg 调用，避免原生库并发问题
        synchronized(ffmpegLock) {
            return extractThumbnail(
                ctx,
                inputPath,
                width,
                height,
                sequentialSeek,
                durationOverrideUs,
                sourceLabel,
                aviMinimal,
                aviMinimalSync,
                candidateTimesUs
            )
        }
    }

    private fun extractThumbnail(
        ctx: android.content.Context,
        inputPath: String,
        width: Int,
        height: Int,
        sequentialSeek: Boolean,
        durationOverrideUs: Long,
        sourceLabel: String,
        aviMinimal: Boolean,
        aviMinimalSync: Boolean,
        candidateTimesUs: List<Long>?
    ): Bundle {
        val result = Bundle()
        val retriever = FFmpegMediaMetadataRetriever()
        var bmp: Bitmap? = null
        try {
            retriever.setDataSource(inputPath)
            val outW = width.coerceIn(160, 720)
            val outH = height.coerceIn(160, 720)

            val sourceWidth = retriever.extractMetadata(
                FFmpegMediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 0
            val sourceHeight = retriever.extractMetadata(
                FFmpegMediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(
                FFmpegMediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            val (decodeWidth, decodeHeight) = if (sourceWidth > 0 && sourceHeight > 0) {
                VideoThumbnailPolicy.scaledDimensions(
                    sourceWidth, sourceHeight, outW, outH, rotation
                )
            } else {
                outW to outH
            }
            val metadataDurationMs = retriever.extractMetadata(
                FFmpegMediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L
            val durationUs = if (durationOverrideUs > 0L) {
                durationOverrideUs
            } else {
                metadataDurationMs * 1000L
            }

            bmp = VideoThumbnailSampler.selectBestBitmap(
                durationUs,
                sequentialSeek,
                sourceLabel.ifEmpty {
                    inputPath.substringAfterLast('/').substringAfterLast('\\')
                },
                candidateTimesUs
            ) { timeUs, mode ->
                val option = when {
                    aviMinimal && aviMinimalSync ->
                        FFmpegMediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    aviMinimal -> FFmpegMediaMetadataRetriever.OPTION_CLOSEST
                    mode == VideoThumbnailSampler.SeekMode.SYNC ->
                        FFmpegMediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    else -> FFmpegMediaMetadataRetriever.OPTION_CLOSEST
                }
                grabFrame(retriever, timeUs, option, decodeWidth, decodeHeight)
            }

            if (bmp != null) {
                val outputFile = File(ctx.cacheDir, "ffmpeg_thumb_out_${System.nanoTime()}.jpg")
                FileOutputStream(outputFile).use {
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, it)
                }
                result.putString("output", outputFile.absolutePath)
                result.putBoolean("success", true)
            } else {
                result.putBoolean("success", false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "extract failed", e)
            result.putBoolean("success", false)
        } finally {
            try { bmp?.recycle() } catch (_: Exception) {}
            try { retriever.release() } catch (_: Exception) {}
        }
        return result
    }

    private fun grabFrame(
        retriever: FFmpegMediaMetadataRetriever,
        timeUs: Long,
        option: Int,
        decodeWidth: Int,
        decodeHeight: Int
    ): Bitmap? {
        if (decodeWidth > 0 && decodeHeight > 0) {
            val scaled = try {
                retriever.getScaledFrameAtTime(timeUs, option, decodeWidth, decodeHeight)
            } catch (_: Exception) {
                null
            }
            if (scaled != null) return scaled
        }
        val original = try {
            retriever.getFrameAtTime(timeUs, option)
        } catch (_: Exception) {
            null
        } ?: return null
        return VideoThumbnailSampler.scaleDown(original, decodeWidth, decodeHeight)
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0
}
