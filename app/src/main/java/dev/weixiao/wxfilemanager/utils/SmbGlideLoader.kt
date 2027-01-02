package dev.weixiao.wxfilemanager.utils

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.bumptech.glide.Priority
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.data.DataFetcher
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import com.bumptech.glide.signature.ObjectKey
import dev.weixiao.wxfilemanager.model.FileKind
import dev.weixiao.wxfilemanager.model.FileModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

const val VIDEO_THUMB_CACHE_VERSION = "v4"

/**
 * Glide model loader for video thumbnails from both local files and SMB shares.
 * Local sources use direct MediaMetadataRetriever/path handling; SMB sources use
 * MediaDataSource/FFmpeg fallback helpers in this class.
 */
class VideoThumbModelLoader(private val context: Context) : ModelLoader<FileModel, InputStream> {

    override fun buildLoadData(
        model: FileModel,
        width: Int,
        height: Int,
        options: Options
    ): ModelLoader.LoadData<InputStream>? {
        val cacheKey = if (model.kind == FileKind.VIDEO) {
            "video_thumb_$VIDEO_THUMB_CACHE_VERSION|${model.path}|${model.size}|${model.lastModified}"
        } else {
            "${model.path}_${model.size}"
        }
        return ModelLoader.LoadData(
            ObjectKey(cacheKey),
            VideoThumbDataFetcher(context, model, width, height)
        )
    }

    override fun handles(model: FileModel): Boolean =
        model.isSmb || model.kind == FileKind.VIDEO

    class VideoThumbDataFetcher(
        private val context: Context,
        private val model: FileModel,
        private val width: Int,
        private val height: Int
    ) : DataFetcher<InputStream> {

        // 用 SupervisorJob 包装的独立 scope，便于在 cancel() 中取消任务
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var loadJob: Job? = null
        private var inputStream: InputStream? = null
        @Volatile
        private var smbFileRef: com.hierynomus.smbj.share.File? = null
        @Volatile
        private var cancelled = false

        override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in InputStream>) {
            val fileLabel = shortLabel(model.path)
            Log.d(TAG, "thumb req start file=$fileLabel priority=${priority.ordinal}")
            loadJob = scope.launch {
                try {
                    if (cancelled || !isActive) {
                        Log.i(TAG, "thumb req skip cancelled file=$fileLabel stage=start")
                        return@launch
                    }
                    // If size is 0, try to get real size for better thumbnail generation
                    var currentModel = model
                    if (currentModel.size <= 0 && currentModel.isSmb) {
                        SmbManager.getFileMetadata(currentModel.path)?.let { info ->
                            currentModel = currentModel.copy(
                                size = info.size,
                                lastModified = info.lastModified
                            )
                        }
                    }

                    if (currentModel.kind == FileKind.VIDEO) {
                        // 先尝试 MMR（通过 MediaDataSource 随机访问完整文件，不受截断影响）
                        var bitmap: Bitmap? = if (currentModel.isSmb) {
                            getSmbVideoThumbnail(currentModel, width, height)
                        } else {
                            getLocalVideoThumbnail(currentModel, width, height)
                        }
                        if (bitmap == null) {
                            if (cancelled || !isActive) {
                                Log.i(TAG, "thumb req skip cancelled file=$fileLabel stage=after_mmr")
                                return@launch
                            }
                            Log.i(TAG, "FFmpeg fallback for ${currentModel.path}")
                            // FFmpeg 回退（支持 Hi10P / HEVC 10bit 等 MMR 不支持的格式）
                            bitmap = getVideoThumbnailByFfmpeg(
                                currentModel,
                                width,
                                height,
                                priority.ordinal
                            )
                        }
                        if (cancelled || !isActive) {
                            if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
                            Log.i(TAG, "thumb req skip cancelled file=$fileLabel stage=before_callback")
                            return@launch
                        }
                        if (bitmap != null) {
                            val data = try {
                                ByteArrayOutputStream().use { bos ->
                                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bos)
                                    bos.toByteArray()
                                }
                            } finally {
                                if (!bitmap.isRecycled) bitmap.recycle()
                            }
                            val bis = ByteArrayInputStream(data)
                            inputStream = bis
                            callback.onDataReady(bis)
                        } else {
                            callback.onLoadFailed(Exception("Failed to get video thumbnail"))
                        }
                    } else {
                        if (cancelled || !isActive) {
                            Log.i(TAG, "thumb req skip cancelled file=$fileLabel stage=stream")
                            return@launch
                        }
                        val stream = SmbManager.getInputStream(currentModel.path)
                        if (stream != null) {
                            val bufferedStream = java.io.BufferedInputStream(stream, 64 * 1024)
                            inputStream = bufferedStream
                            callback.onDataReady(bufferedStream)
                        } else {
                            callback.onLoadFailed(Exception("Failed to open SMB stream for: ${currentModel.path}"))
                        }
                    }
                } catch (ce: CancellationException) {
                    // 任务被 Glide 取消，直接返回，cleanup() 会负责释放资源
                    throw ce
                } catch (e: Exception) {
                    if (cancelled || !isActive) return@launch
                    Log.e(TAG, "Error loading data for: ${model.path}", e)
                    callback.onLoadFailed(e)
                }
            }
        }

        private suspend fun getVideoThumbnailByFfmpeg(
            model: FileModel,
            requestedWidth: Int,
            requestedHeight: Int,
            priority: Int
        ): Bitmap? {
            val fileLabel = shortLabel(model.path)
            if (cancelled) {
                Log.i(TAG, "thumb ffmpeg skip cancelled file=$fileLabel stage=enter")
                return null
            }
            val uri = if (model.isSmb) {
                SmbManager.buildVlcSmbUri(model.path) ?: run {
                    Log.w(TAG, "Cannot build VLC SMB uri: ${model.path}")
                    return null
                }
            } else {
                Uri.fromFile(File(model.path))
            }
            val scaleFactor = 2
            val w = (requestedWidth * scaleFactor).coerceAtLeast(320)
            val h = (requestedHeight * scaleFactor).coerceAtLeast(320)
            Log.i(TAG, "thumb ffmpeg enter file=$fileLabel cancelled=$cancelled")
            val result = try {
                extract(
                    context,
                    uri,
                    w,
                    h,
                    timeoutMs = if (model.isSmb) 15_000L else 8_000L,
                    priority = priority,
                    isCancelled = { cancelled }
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "VLC thumbnail failed: ${model.path}", e)
                null
            }
            Log.i(
                TAG,
                "thumb ffmpeg exit file=$fileLabel cancelled=$cancelled ok=${result != null}"
            )
            if (cancelled) {
                if (result != null && !result.isRecycled) result.recycle()
                return null
            }
            return result
        }

        private fun getLocalVideoThumbnail(
            model: FileModel,
            requestedWidth: Int,
            requestedHeight: Int
        ): Bitmap? {
            val localTsProbe = MpegTsDurationProbe.probeFile(model.path)
            if (localTsProbe.isMpegTs && localTsProbe.durationUs > 0L) {
                Log.i(
                    TAG,
                    "skip mmr for unindexed mpegts file=${shortLabel(model.path)} " +
                        "durationUs=${localTsProbe.durationUs}"
                )
                return null
            }
            val scaleFactor = 2
            val width = (requestedWidth * scaleFactor).coerceAtLeast(300)
            val height = (requestedHeight * scaleFactor).coerceAtLeast(300)
            val retriever = MediaMetadataRetriever()
            return try {
                retriever.setDataSource(model.path)
                val mmrDurationUs = VideoThumbnailSampler.durationUs(retriever)
                if (cancelled) throw CancellationException("thumbnail request cancelled")
                val probe = if (mmrDurationUs > 0L) {
                    MpegTsDurationProbe.ProbeResult(false, 0L)
                } else {
                    MpegTsDurationProbe.probeFile(model.path)
                }
                var durationUs = if (mmrDurationUs > 0L) {
                    mmrDurationUs
                } else {
                    probe.durationUs
                }
                var mp4DurationUs = 0L
                if (durationUs <= 0L && !probe.isMpegTs) {
                    mp4DurationUs = Mp4DurationProbe.probeFile(model.path).durationUs
                    if (mp4DurationUs > 0L) durationUs = mp4DurationUs
                }
                val sequential = VideoThumbnailPolicy.shouldUseSequentialSeek(
                    model.path,
                    VideoThumbnailPolicy.SequentialSeekHints(
                        zeroDurationTs = probe.isMpegTs && durationUs <= 0L
                    )
                )
                Log.d(
                    TAG,
                    "local duration for ${model.path.substringAfterLast('/')}: " +
                        "mmr=$mmrDurationUs resolved=$durationUs " +
                        "mp4=$mp4DurationUs seq=$sequential"
                )
                VideoThumbnailSampler.selectBestFrame(
                    retriever,
                    durationUs,
                    width,
                    height,
                    sequential,
                    label = shortLabel(model.path)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Local video thumbnail failed: ${model.path}", e)
                null
            } finally {
                try {
                    retriever.release()
                } catch (_: Exception) {}
            }
        }

        private suspend fun getSmbVideoThumbnail(
            model: FileModel,
            requestedWidth: Int,
            requestedHeight: Int
        ): Bitmap? {
            val path = model.path
            // Scale up the requested size to support high-density screens
            val scaleFactor = 2
            val width = (requestedWidth * scaleFactor).coerceAtLeast(300)
            val height = (requestedHeight * scaleFactor).coerceAtLeast(300)

            val retriever = MediaMetadataRetriever()
            val smbFile = SmbManager.openFile(path) ?: run {
                Log.e(TAG, "Failed to open SMB file for: $path")
                return null
            }
            smbFileRef = smbFile

            return try {
                if (model.size > 0L) {
                    val tsSniff = readSmbSlice(
                        smbFile,
                        0L,
                        minOf(600L, model.size).toInt()
                    )
                    if (MpegTsDurationProbe.isMpegTs(tsSniff)) {
                        val tsProbe = probeMpegTs(smbFile, model.size)
                        if (tsProbe.isMpegTs && tsProbe.durationUs > 0L) {
                            Log.i(
                                TAG,
                                "skip mmr for unindexed mpegts file=${shortLabel(path)} " +
                                    "durationUs=${tsProbe.durationUs}"
                            )
                            return null
                        }
                    }
                }
                retriever.setDataSource(object : android.media.MediaDataSource() {
                    private val buffer = ByteArray(128 * 1024)
                    private var bufferPos = -1L
                    private var bufferSize = 0

                    @Synchronized
                    override fun readAt(position: Long, dest: ByteArray, offset: Int, size: Int): Int {
                        if (cancelled || position >= model.size) return -1
                        if (size == 0) return 0

                        if (position >= bufferPos && position + size <= bufferPos + bufferSize && bufferPos != -1L) {
                            System.arraycopy(buffer, (position - bufferPos).toInt(), dest, offset, size)
                            return size
                        }

                        return try {
                            if (size >= buffer.size) {
                                readFromSmb(position, dest, offset, size)
                            } else {
                                bufferPos = position
                                bufferSize = readFromSmb(position, buffer, 0, buffer.size)

                                if (bufferSize <= 0) {
                                    bufferPos = -1L
                                    -1
                                } else {
                                    val toCopy = Math.min(size, bufferSize)
                                    System.arraycopy(buffer, 0, dest, offset, toCopy)
                                    toCopy
                                }
                            }
                        } catch (e: Exception) {
                            -1
                        }
                    }

                    private fun readFromSmb(pos: Long, buf: ByteArray, off: Int, sz: Int): Int {
                        var totalRead = 0
                        var curPos = pos
                        var curOff = off
                        var remaining = sz

                        if (curPos + remaining > model.size) {
                            remaining = (model.size - curPos).toInt()
                        }
                        if (remaining <= 0) return -1

                        while (remaining > 0) {
                            if (cancelled) break
                            val read = smbFile.read(buf, curPos, curOff, remaining)
                            if (read <= 0) break
                            totalRead += read
                            curPos += read
                            curOff += read
                            remaining -= read
                        }
                        return if (totalRead == 0) -1 else totalRead
                    }

                    @Synchronized
                    override fun getSize(): Long = model.size

                    override fun close() {}
                })

                val mmrDurationUs = VideoThumbnailSampler.durationUs(retriever)
                val probe = if (mmrDurationUs > 0L) {
                    MpegTsDurationProbe.ProbeResult(false, 0L)
                } else {
                    probeMpegTs(smbFile, model.size)
                }
                var durationUs = if (mmrDurationUs > 0L) {
                    mmrDurationUs
                } else {
                    probe.durationUs
                }
                var mp4DurationUs = 0L
                if (durationUs <= 0L && !probe.isMpegTs) {
                    if (cancelled) throw CancellationException("thumbnail request cancelled")
                    mp4DurationUs = probeMp4Duration(smbFile, model.size)
                    if (mp4DurationUs > 0L) durationUs = mp4DurationUs
                }
                val sequential = VideoThumbnailPolicy.shouldUseSequentialSeek(
                    path,
                    VideoThumbnailPolicy.SequentialSeekHints(
                        zeroDurationTs = probe.isMpegTs && durationUs <= 0L
                    )
                )
                Log.d(
                    TAG,
                    "duration for ${path.substringAfterLast('/')}: " +
                        "mmr=$mmrDurationUs resolved=$durationUs " +
                        "ts=${probe.isMpegTs} mp4=$mp4DurationUs seq=$sequential"
                )
                if (cancelled) throw CancellationException("thumbnail request cancelled")
                VideoThumbnailSampler.selectBestFrame(
                    retriever,
                    durationUs,
                    width,
                    height,
                    sequential,
                    label = shortLabel(path)
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e(TAG, "Error setting data source or getting frame: $path", e)
                null
            } finally {
                try {
                    retriever.release()
                } catch (e: Exception) {}
                try {
                    smbFile.close()
                } catch (e: Exception) {}
                smbFileRef = null
            }
        }

        override fun cleanup() {
            try {
                inputStream?.close()
            } catch (e: Exception) {}
            inputStream = null
            try {
                smbFileRef?.close()
            } catch (e: Exception) {}
            smbFileRef = null
        }

        override fun cancel() {
            val firstCancel = !cancelled
            cancelled = true
            if (firstCancel) {
                Log.i(TAG, "thumb req cancel file=${shortLabel(model.path)}")
            }
            // 主动取消正在进行的加载任务并关闭底层资源，避免 Glide 滑动取消时仍持续拉流
            loadJob?.cancel()
            loadJob = null
            scope.cancel()
            try {
                smbFileRef?.close()
            } catch (e: Exception) {}
            smbFileRef = null
        }

        override fun getDataClass(): Class<InputStream> = InputStream::class.java

        override fun getDataSource(): DataSource =
            if (model.isSmb) DataSource.REMOTE else DataSource.LOCAL

        companion object {
            private const val TAG = "SmbGlideLoader"
        }
    }

    class Factory(private val context: Context) : ModelLoaderFactory<FileModel, InputStream> {
        override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<FileModel, InputStream> {
            return VideoThumbModelLoader(context)
        }

        override fun teardown() {}
    }
}

private fun probeMpegTs(
    file: com.hierynomus.smbj.share.File,
    fileSize: Long
): MpegTsDurationProbe.ProbeResult {
    if (fileSize <= 0L) return MpegTsDurationProbe.ProbeResult(false, 0L)
    return try {
        MpegTsDurationProbe.probeResult(
            fileSize,
            MpegTsDurationProbe.RangeReader { offset, length ->
                readSmbSlice(file, offset, length)
            }
        )
    } catch (e: Exception) {
        Log.d("SmbGlideLoader", "MPEG-TS duration probe failed", e)
        MpegTsDurationProbe.ProbeResult(false, 0L)
    }
}

private fun probeMp4Duration(file: com.hierynomus.smbj.share.File, fileSize: Long): Long {
    if (fileSize < 8L) return 0L
    return try {
        Mp4DurationProbe.probe(
            fileSize,
            Mp4DurationProbe.RangeReader { offset, length ->
                readSmbSlice(file, offset, length)
            }
        ).durationUs
    } catch (e: Exception) {
        Log.d("SmbGlideLoader", "MP4 duration probe failed", e)
        0L
    }
}

private fun readSmbSlice(
    file: com.hierynomus.smbj.share.File,
    offset: Long,
    length: Int
): ByteArray {
    val buffer = ByteArray(length)
    var totalRead = 0
    while (totalRead < length) {
        val read = file.read(buffer, offset + totalRead, totalRead, length - totalRead)
        if (read <= 0) break
        totalRead += read
    }
    return if (totalRead == length) buffer else buffer.copyOf(totalRead)
}

private fun shortLabel(path: String): String =
    path.substringAfterLast('/').substringAfterLast('\\')
