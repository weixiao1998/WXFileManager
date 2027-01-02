@file:JvmName("FfmpegThumbnailExtractor")
package dev.weixiao.wxfilemanager.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Log
import com.hierynomus.smbj.share.File as SmbFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * 使用 FFmpegMediaMetadataRetriever (内置 FFmpeg) 提取视频缩略图。
 * 支持 Hi10P / 10-bit 等 Android 原生解码器不支持的格式。
 *
 * 本地文件：直接传入路径
 * SMB 文件：复制前 5MB 到临时文件后传入
 *
 * FFmpeg 在独立进程 (:ffmpeg_thumb) 中运行，原生崩溃不影响主进程。
 * 不使用 mutex 串行化——多个请求可并发提交到 Provider，SMB I/O 与 FFmpeg 解析可重叠。
 */

private const val TAG = "FfmpegThumbExtractor"
private const val SMB_HEADER_SIZE = 5 * 1024 * 1024L
private const val SMB_HEADER_SIZE_LARGE = 20 * 1024 * 1024L
private const val PROVIDER_AUTHORITY = "dev.weixiao.wxfilemanager.ffmpeg_thumb"
private val MP4_TAIL_MOOV_EXTENSIONS = setOf("mp4", "m4v", "mov", "3gp", "3g2", "f4v")
private val copyGate = PriorityRequestGate()
private val providerGate = PriorityRequestGate()

private data class StagedSmbFile(
    val file: File,
    val tailMoovStaged: Boolean = false,
    val tailIndexStaged: Boolean = false,
    val parsedDurationUs: Long = 0L,
    val zeroDurationTs: Boolean = false,
    val tsSliceStaged: Boolean = false,
    val tsFallbackSequential: Boolean = false,
    val aviTrimmed: Boolean = false,
    val aviMinimalStaged: Boolean = false,
    val aviMinimalDurationKnown: Boolean = false,
    val aviMinimalCandidateTimes: LongArray? = null,
    val aviMinimalSyncSeek: Boolean = false
)

private data class AviTrimResult(
    val plan: AviTailIndexStager.DynamicPlan,
    val planReadBytes: Long,
    val copyReadBytes: Long
)

private data class AviMinimalStageResult(
    val plan: AviTailIndexStager.MinimalAviPlan,
    val planReadBytes: Long,
    val copyReadBytes: Long
)

suspend fun extract(
    context: Context, uri: Uri, width: Int, height: Int,
    timeoutMs: Long = 8_000L,
    priority: Int = 2,
    isCancelled: () -> Boolean = { false }
) = withContext(Dispatchers.IO) {
    withTimeoutOrNull(timeoutMs) {
        try {
            extractImpl(context, uri, width, height, priority, isCancelled)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "ext fail", e)
            null
        }
    }
}

private suspend fun extractImpl(
    context: Context,
    uri: Uri,
    width: Int,
    height: Int,
    priority: Int,
    isCancelled: () -> Boolean
): Bitmap? {
    val requestContext = currentCoroutineContext()
    val checkCancelled: () -> Unit = {
        requestContext.ensureActive()
        if (isCancelled()) throw CancellationException("thumbnail request cancelled")
    }
    var localPath: String?
    var tmpFile: File? = null
    var tailMoovStaged = false
    var tailIndexStaged = false
    var parsedDurationUs = 0L
    var zeroDurationTs = false
    var tsSliceStaged = false
    var tsFallbackSequential = false
    var aviTrimmed = false
    var aviMinimalStaged = false
    var aviMinimalDurationKnown = false
    var aviMinimalCandidateTimes: LongArray? = null
    var aviMinimalSyncSeek = false

    try {
        checkCancelled()
        localPath = when (uri.scheme) {
            "file" -> {
                val path = uri.path
                if (path != null) {
                    val tsProbe = MpegTsDurationProbe.probeFile(path)
                    if (tsProbe.isMpegTs) {
                        parsedDurationUs = tsProbe.durationUs
                        zeroDurationTs = tsProbe.durationUs <= 0L
                        if (tsProbe.durationUs > 0L) {
                            val stagedTs = stageLocalMpegTs(
                                context,
                                File(path),
                                checkCancelled
                            )
                            if (stagedTs != null) {
                                tmpFile = stagedTs.file
                                parsedDurationUs = stagedTs.durationOverrideUs
                                zeroDurationTs = false
                                tsSliceStaged = true
                                stagedTs.file.absolutePath
                            } else {
                                tsFallbackSequential = true
                                path
                            }
                        } else {
                            path
                        }
                    } else {
                        path
                    }
                } else {
                    null
                }
            }
            "smb" -> {
                val staged = copySmbSource(context, uri, priority, checkCancelled)
                    ?: run {
                        checkCancelled()
                        return null
                    }
                tmpFile = staged.file
                tailMoovStaged = staged.tailMoovStaged
                tailIndexStaged = staged.tailIndexStaged
                parsedDurationUs = staged.parsedDurationUs
                zeroDurationTs = staged.zeroDurationTs
                tsSliceStaged = staged.tsSliceStaged
                tsFallbackSequential = staged.tsFallbackSequential
                aviTrimmed = staged.aviTrimmed
                aviMinimalStaged = staged.aviMinimalStaged
                aviMinimalDurationKnown = staged.aviMinimalDurationKnown
                aviMinimalCandidateTimes = staged.aviMinimalCandidateTimes
                aviMinimalSyncSeek = staged.aviMinimalSyncSeek
                staged.file.absolutePath
            }
            else -> return null
        }

        checkCancelled()
        // 通过独立进程的 ContentProvider 调用 FFmpeg，隔离原生崩溃
        val sequential = if (aviMinimalStaged) {
            !aviMinimalDurationKnown
        } else {
            VideoThumbnailPolicy.shouldUseSequentialSeek(
                uri.lastPathSegment ?: uri.path,
                VideoThumbnailPolicy.SequentialSeekHints(
                    tailMoovStaged = tailMoovStaged,
                    tailIndexStaged = tailIndexStaged,
                    zeroDurationTs = zeroDurationTs,
                    tsSliceStaged = tsSliceStaged,
                    tsFallbackSequential = tsFallbackSequential
                )
            )
        }
        val extras = Bundle().apply {
            putInt("width", width)
            putInt("height", height)
            putBoolean("sequential", sequential)
            putString(
                "label",
                uri.pathSegments.lastOrNull()?.let { Uri.decode(it) } ?: ""
            )
            if (parsedDurationUs > 0L) putLong("durationUs", parsedDurationUs)
            if (aviMinimalStaged) {
                putBoolean("aviMinimal", true)
                putBoolean("aviMinimalSync", aviMinimalSyncSeek)
                aviMinimalCandidateTimes?.let { putLongArray("candidateTimesUs", it) }
            }
        }
        var result = providerGate.run(priority) {
            checkCancelled()
            try {
                context.contentResolver.call(
                    Uri.parse("content://$PROVIDER_AUTHORITY"),
                    "extract",
                    localPath,
                    extras
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Provider call failed", e)
                null
            }
        }
        if (result?.getBoolean("success") != true && uri.scheme == "smb" &&
            (aviMinimalStaged || aviTrimmed)
        ) {
            val policies = ArrayList<Int>()
            if (aviMinimalStaged) policies.add(1)
            policies.add(2)
            for (policy in policies) {
                if (result?.getBoolean("success") == true) break
                Log.i(
                    TAG,
                    if (policy == 1) {
                        "avi minimal provider failed; retry dynamic/untrimmed SMB plan"
                    } else {
                        "avi trimmed provider failed; retry untrimmed SMB plan"
                    }
                )
                tmpFile?.delete()
                tmpFile = null
                val retry = copySmbSource(
                    context,
                    uri,
                    priority,
                    checkCancelled,
                    forceAviUntrimmed = policy == 2,
                    skipAviMinimal = policy == 1
                ) ?: return null
                tmpFile = retry.file
                parsedDurationUs = retry.parsedDurationUs
                tailMoovStaged = retry.tailMoovStaged
                tailIndexStaged = retry.tailIndexStaged
                zeroDurationTs = retry.zeroDurationTs
                aviTrimmed = retry.aviTrimmed
                aviMinimalStaged = retry.aviMinimalStaged
                aviMinimalDurationKnown = retry.aviMinimalDurationKnown
                aviMinimalCandidateTimes = retry.aviMinimalCandidateTimes
                aviMinimalSyncSeek = retry.aviMinimalSyncSeek
                localPath = retry.file.absolutePath
                val retrySequential = if (retry.aviMinimalStaged) {
                    !retry.aviMinimalDurationKnown
                } else {
                    VideoThumbnailPolicy.shouldUseSequentialSeek(
                        uri.lastPathSegment ?: uri.path,
                        VideoThumbnailPolicy.SequentialSeekHints(
                            tailMoovStaged = retry.tailMoovStaged,
                            tailIndexStaged = retry.tailIndexStaged,
                            zeroDurationTs = retry.zeroDurationTs,
                            tsSliceStaged = retry.tsSliceStaged,
                            tsFallbackSequential = retry.tsFallbackSequential
                        )
                    )
                }
                val retryExtras = Bundle().apply {
                    putInt("width", width)
                    putInt("height", height)
                    putBoolean("sequential", retrySequential)
                    putString(
                        "label",
                        uri.pathSegments.lastOrNull()?.let { Uri.decode(it) } ?: ""
                    )
                    if (parsedDurationUs > 0L) putLong("durationUs", parsedDurationUs)
                    if (retry.aviMinimalStaged) {
                        putBoolean("aviMinimal", true)
                        putBoolean("aviMinimalSync", retry.aviMinimalSyncSeek)
                        retry.aviMinimalCandidateTimes?.let {
                            putLongArray("candidateTimesUs", it)
                        }
                    }
                }
                result = providerGate.run(priority) {
                    checkCancelled()
                    try {
                        context.contentResolver.call(
                            Uri.parse("content://$PROVIDER_AUTHORITY"),
                            "extract",
                            localPath,
                            retryExtras
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Provider retry call failed", e)
                        null
                    }
                }
                if (policy == 1 && !retry.aviTrimmed) break
            }
        }

        val outputPath = result?.getString("output")
        try {
            checkCancelled()
            return if (result?.getBoolean("success") == true && outputPath != null) {
                BitmapFactory.decodeFile(outputPath)
            } else {
                null
            }
        } finally {
            if (outputPath != null) {
                File(outputPath).delete()
            }
        }
    } finally {
        tmpFile?.delete()
    }
}

private suspend fun copySmbSource(
    context: Context,
    uri: Uri,
    priority: Int,
    checkCancelled: () -> Unit,
    forceAviUntrimmed: Boolean = false,
    skipAviMinimal: Boolean = false
): StagedSmbFile? {
    checkCancelled()
    return copyGate.run(priority) {
        checkCancelled()
        copySmbSourceLocked(
            context,
            uri,
            checkCancelled,
            forceAviUntrimmed,
            skipAviMinimal
        )
    }
}

private suspend fun copySmbSourceLocked(
    context: Context,
    uri: Uri,
    checkCancelled: () -> Unit,
    forceAviUntrimmed: Boolean,
    skipAviMinimal: Boolean
): StagedSmbFile? {
    val tmp = File(context.cacheDir, "ffmpeg_thumb_${System.nanoTime()}.tmp")
    return try {
        checkCancelled()
        val uriObj = Uri.parse(uri.toString())
        @Suppress("UNUSED_VARIABLE")
        val shareName = uriObj.pathSegments.getOrNull(0) ?: return null
        val filePath = uriObj.pathSegments.drop(1).joinToString("/").let { Uri.decode(it) }

        val smb = SmbManager

        checkCancelled()
        val f = smb.openFile(filePath) ?: return null
        return try {
            checkCancelled()
            val fileSize = f.getFileInformation().standardInformation.endOfFile
            val lowerPath = filePath.lowercase()
            val isMp4Like =
                lowerPath.substringAfterLast('.', "") in MP4_TAIL_MOOV_EXTENSIONS
            val isAvi = lowerPath.endsWith(".avi")
            // AVI/WMV 等格式索引可能在文件尾，需要更大头部
            val headerSize = if (lowerPath.let {
                    it.endsWith(".avi") || it.endsWith(".wmv") ||
                    it.endsWith(".rmvb") || it.endsWith(".rm") || it.endsWith(".flv")
                }) SMB_HEADER_SIZE_LARGE else SMB_HEADER_SIZE
            val copySize = minOf(headerSize, fileSize)
            if (copySize <= 0L) return null

            val sniff = readSmbRange(f, 0L, minOf(600L, fileSize).toInt(), checkCancelled)
            var probeBytes = 0L
            val tsProbe = if (MpegTsDurationProbe.isMpegTs(sniff)) {
                try {
                    MpegTsDurationProbe.probeDetails(
                        fileSize,
                        MpegTsDurationProbe.RangeReader { offset, length ->
                            val bytes = readSmbRange(f, offset, length, checkCancelled)
                            probeBytes += bytes.size.toLong()
                            bytes
                        }
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "MPEG-TS probe fail", e)
                    MpegTsDurationProbe.ProbeDetails(true, 0L, 0L, 0L, 0L)
                }
            } else {
                MpegTsDurationProbe.ProbeDetails(false, 0L, 0L, 0L, 0L)
            }

            if (tsProbe.isMpegTs && tsProbe.durationUs > 0L && tsProbe.durationTicks > 0L) {
                val tsSlice = try {
                    MpegTsKeyframeStager.stage(
                        fileSize,
                        MpegTsDurationProbe.RangeReader { offset, length ->
                            readSmbRange(f, offset, length, checkCancelled)
                        },
                        tmp,
                        probe = tsProbe
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "MPEG-TS keyframe stage fail", e)
                    null
                }
                if (tsSlice != null) {
                    Log.i(
                        TAG,
                        "staged mpegts slice: file=${filePath.substringAfterLast('/')} " +
                            "size=$fileSize slice=${tsSlice.sliceBytes} " +
                            "keyframes=${tsSlice.keyframeCount} " +
                            "targets=${tsSlice.targetsPermille} rounds=${tsSlice.rounds} " +
                            "stagedRead=${tsSlice.bytesRead} probeRead=$probeBytes " +
                            "smbRead=${sniff.size + probeBytes + tsSlice.bytesRead} " +
                            "durationUs=${tsSlice.durationOverrideUs}"
                    )
                    return StagedSmbFile(
                        tmp,
                        parsedDurationUs = tsSlice.durationOverrideUs,
                        tsSliceStaged = true
                    )
                }
                val fallbackHead = minOf(SMB_HEADER_SIZE, fileSize).toInt()
                if (!copySmbRangeToFile(
                        f,
                        0L,
                        fallbackHead,
                        tmp,
                        checkCancelled = checkCancelled
                    )
                ) {
                    tmp.delete()
                    return null
                }
                Log.i(
                    TAG,
                    "staged mpegts fallback head: file=${filePath.substringAfterLast('/')} " +
                        "size=$fileSize head=$fallbackHead fallback=seq2/5/10s " +
                        "probeRead=$probeBytes smbRead=${sniff.size + probeBytes + fallbackHead}"
                )
                return StagedSmbFile(
                    tmp,
                    parsedDurationUs = tsProbe.durationUs,
                    tsFallbackSequential = true
                )
            }

            if (isAvi && !tsProbe.isMpegTs && !forceAviUntrimmed) {
                if (!skipAviMinimal) {
                    val minimal = stageAviMinimal(
                        f,
                        tmp,
                        fileSize,
                        filePath.substringAfterLast('/'),
                        checkCancelled
                    )
                    if (minimal != null) {
                        val plan = minimal.plan
                        Log.i(
                            TAG,
                            "staged avi minimal: file=${filePath.substringAfterLast('/')} " +
                                "size=$fileSize targets=${plan.targetFrames} " +
                                "keyframes=${plan.keyframeFrames} " +
                                "gops=${plan.gopPlans.size} " +
                                "copiedFrames=${plan.totalFrames} " +
                                "idx1Entries=${plan.idx1Entries.size / 16} " +
                                "idx1Chunk=${8 + plan.idx1Entries.size} " +
                                "candidateTimesUs=${plan.candidateTimesUs} " +
                                "durationKnown=${plan.durationKnown} " +
                                "planRead=${minimal.planReadBytes} " +
                                "copyRead=${minimal.copyReadBytes} " +
                                "stagedBytes=${tmp.length()} " +
                                "smbRead=${sniff.size + minimal.planReadBytes + minimal.copyReadBytes}"
                        )
                        return StagedSmbFile(
                            tmp,
                            parsedDurationUs = plan.syntheticDurationUs,
                            aviMinimalStaged = true,
                            aviMinimalDurationKnown = plan.durationKnown,
                            aviMinimalCandidateTimes = plan.candidateTimesUs.toLongArray(),
                            aviMinimalSyncSeek = plan.syncKeyframeSeek
                        )
                    }
                    Log.i(
                        TAG,
                        "avi minimal fallback: file=${filePath.substringAfterLast('/')} " +
                            "size=$fileSize"
                    )
                }
                val trimmed = stageAviTrimmed(
                    f,
                    tmp,
                    fileSize,
                    filePath.substringAfterLast('/'),
                    checkCancelled
                )
                if (trimmed != null) {
                    val plan = trimmed.plan
                    Log.i(
                        TAG,
                        "staged avi trimmed: file=${filePath.substringAfterLast('/')} " +
                            "size=$fileSize copyEnd=${plan.copyEnd} " +
                            "movi=${plan.newMoviSize} targets=${plan.targetFrames} " +
                            "keyframes=${plan.keyframeFrames} " +
                            "nextKeyframe=${plan.nextKeyframeFrame} " +
                            "availableUs=${plan.availableDurationUs} " +
                            "idx1Entries=${plan.idx1Entries.size / 16} " +
                            "idx1Chunk=${plan.idx1ChunkLength} odml=${plan.odml} " +
                            "superIndex=${plan.superIndex} " +
                            "segments=${if (plan.multiSegment) 2 else 1} " +
                            "planRead=${trimmed.planReadBytes} " +
                            "copyRead=${trimmed.copyReadBytes} " +
                            "smbRead=${sniff.size + trimmed.planReadBytes + trimmed.copyReadBytes}"
                    )
                    return StagedSmbFile(
                        tmp,
                        tailIndexStaged = true,
                        parsedDurationUs = plan.availableDurationUs,
                        aviTrimmed = true
                    )
                }
                Log.i(
                    TAG,
                    "avi dynamic trim fallback: file=${filePath.substringAfterLast('/')} " +
                        "size=$fileSize"
                )
            }

            if (!isMp4Like) {
                val headSize = copySize.toInt()
                if (!copySmbRangeToFile(f, 0L, headSize, tmp, checkCancelled = checkCancelled)) {
                    tmp.delete()
                    return null
                }
                checkCancelled()
                val aviStaged = if (isAvi && !tsProbe.isMpegTs) {
                    stageAviTailIndex(
                        f,
                        tmp,
                        headSize,
                        fileSize,
                        filePath.substringAfterLast('/'),
                        checkCancelled
                    )
                } else {
                    false
                }
                checkCancelled()
                Log.i(
                    TAG,
                    "staged non-mp4: file=${filePath.substringAfterLast('/')} " +
                        "size=$fileSize head=$headSize aviIdx=$aviStaged " +
                        "smbRead=${sniff.size + headSize}"
                )
                return StagedSmbFile(
                    tmp,
                    tailMoovStaged = false,
                    tailIndexStaged = aviStaged,
                    parsedDurationUs = tsProbe.durationUs,
                    zeroDurationTs = tsProbe.isMpegTs && tsProbe.durationUs <= 0L
                )
            }

            if (tsProbe.isMpegTs) {
                val head = readSmbRange(f, 0L, copySize.toInt(), checkCancelled)
                checkCancelled()
                if (head.isEmpty()) {
                    tmp.delete()
                    return null
                }
                FileOutputStream(tmp).use { it.write(head) }
                Log.i(
                    TAG,
                    "staged mpegts: file=${filePath.substringAfterLast('/')} " +
                        "size=$fileSize head=${head.size} smbRead=${sniff.size + head.size}"
                )
                return StagedSmbFile(
                    tmp,
                    parsedDurationUs = tsProbe.durationUs,
                    zeroDurationTs = tsProbe.durationUs <= 0L
                )
            }

            var readBytes = sniff.size.toLong()
            val countingReader = Mp4DurationProbe.RangeReader { offset, length ->
                val bytes = readSmbRange(f, offset, length, checkCancelled)
                readBytes += bytes.size.toLong()
                bytes
            }
            val keyframeResult = try {
                Mp4KeyframeStager.stage(fileSize, countingReader, tmp)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "MP4 keyframe stage fail", e)
                null
            }
            if (keyframeResult != null) {
                Log.i(
                    TAG,
                    "staged mp4 keyframes: file=${filePath.substringAfterLast('/')} " +
                        "size=$fileSize durationUs=${keyframeResult.durationUs} " +
                        "targets=${keyframeResult.targetsUs} " +
                        "keyframes=${keyframeResult.keyframeCount} " +
                        "keyBytes=${keyframeResult.keyframeBytes} " +
                        "staged=${keyframeResult.destinationBytes} smbRead=$readBytes"
                )
                return StagedSmbFile(
                    tmp,
                    tailMoovStaged = false,
                    tailIndexStaged = false,
                    parsedDurationUs = keyframeResult.durationUs,
                    zeroDurationTs = false
                )
            }
            checkCancelled()

            val head = readSmbRange(f, 0L, copySize.toInt(), checkCancelled)
            checkCancelled()
            if (head.isEmpty()) {
                tmp.delete()
                return null
            }
            readBytes += head.size.toLong()

            if (fileSize > head.size &&
                !Mp4TailMoovStager.containsCompleteMoovInHead(head)
            ) {
                val tailSize = minOf(Mp4TailMoovStager.TAIL_PROBE_BYTES, fileSize).toInt()
                val tailStart = fileSize - tailSize
                val tail = readSmbRange(f, tailStart, tailSize, checkCancelled)
                checkCancelled()
                readBytes += tail.size.toLong()
                if (tail.size == tailSize) {
                    val plan = Mp4TailMoovStager.createStagedPlan(
                        head,
                        tail,
                        tailStart,
                        fileSize
                    )
                    if (plan != null) {
                        Mp4TailMoovStager.writeStagedFile(tmp, head, tail, plan)
                        Log.i(
                            TAG,
                            "staged tail moov: file=${filePath.substringAfterLast('/')} " +
                                "size=$fileSize head=${head.size} " +
                                "tail=$tailSize moov=${plan.moovSize} " +
                                "smbRead=$readBytes"
                        )
                        return StagedSmbFile(tmp, tailMoovStaged = true)
                    }
                }
            }

            FileOutputStream(tmp).use { it.write(head) }
            Log.i(
                TAG,
                "staged mp4 head: file=${filePath.substringAfterLast('/')} " +
                    "size=$fileSize head=${head.size} smbRead=$readBytes"
            )
            StagedSmbFile(tmp, tailMoovStaged = false)
        } finally {
            f.close()
        }
    } catch (e: CancellationException) {
        tmp.delete()
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "SMB header copy fail", e)
        tmp.delete()
        null
    }
}

private fun readSmbRange(
    f: SmbFile,
    offset: Long,
    length: Int,
    checkCancelled: () -> Unit
): ByteArray {
    val buf = ByteArray(length)
    var totalRead = 0
    val chunkSize = 256 * 1024
    while (totalRead < length) {
        checkCancelled()
        val chunk = minOf(chunkSize, length - totalRead)
        val n = f.read(buf, offset + totalRead, totalRead, chunk)
        if (n <= 0) break
        totalRead += n
    }
    return if (totalRead == length) buf else buf.copyOf(totalRead)
}

private fun copySmbRangeToFile(
    f: SmbFile,
    offset: Long,
    length: Int,
    destination: File,
    append: Boolean = false,
    requireFull: Boolean = false,
    checkCancelled: () -> Unit = {}
): Boolean {
    val buffer = ByteArray(256 * 1024)
    var remaining = length
    var position = offset
    var totalRead = 0
    FileOutputStream(destination, append).use { output ->
        while (remaining > 0) {
            checkCancelled()
            val chunk = minOf(buffer.size, remaining)
            var read = 0
            while (read < chunk) {
                val n = f.read(buffer, position + read, read, chunk - read)
                if (n <= 0) break
                read += n
            }
            if (read > 0) {
                output.write(buffer, 0, read)
                totalRead += read
                position += read
                remaining -= read
            }
            if (read < chunk) break
        }
    }
    return if (requireFull) totalRead == length else totalRead > 0
}

private fun stageAviTailIndex(
    f: SmbFile,
    tmp: File,
    headSize: Int,
    fileSize: Long,
    fileLabel: String,
    checkCancelled: () -> Unit
): Boolean {
    val plan = try {
        AviTailIndexStager.createStagedPlan(
            headSize,
            fileSize,
            AviTailIndexStager.ChunkReader { offset, length ->
                readSmbRange(f, offset, length, checkCancelled)
            }
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "AVI index probe fail", e)
        null
    } ?: return false

    val appended = copySmbRangeToFile(
        f,
        plan.idx1Offset,
        plan.idx1ChunkLength,
        tmp,
        append = true,
        requireFull = true,
        checkCancelled = checkCancelled
    )
    if (!appended) {
        truncateTo(tmp, headSize)
        return false
    }
    try {
        RandomAccessFile(tmp, "rw").use { AviTailIndexStager.patchHeader(it, plan) }
        Log.i(
            TAG,
            "staged AVI idx1: file=$fileLabel size=$fileSize head=$headSize " +
                "idx1=${plan.idx1Size} idxBytes=${plan.idx1ChunkLength}"
        )
        return true
    } catch (e: Exception) {
        Log.w(TAG, "AVI header patch fail", e)
        truncateTo(tmp, headSize)
        return false
    }
}

private fun stageAviMinimal(
    f: SmbFile,
    tmp: File,
    fileSize: Long,
    fileLabel: String,
    checkCancelled: () -> Unit
): AviMinimalStageResult? {
    var planReadBytes = 0L
    val plan = try {
        AviTailIndexStager.createMinimalAviPlan(
            fileSize,
            AviTailIndexStager.ChunkReader { offset, length ->
                checkCancelled()
                val bytes = readSmbRange(f, offset, length, checkCancelled)
                planReadBytes += bytes.size.toLong()
                bytes
            }
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "AVI minimal plan fail: $fileLabel", e)
        null
    } ?: return null

    var copyReadBytes = 0L
    val written = try {
        FileOutputStream(tmp).use { output ->
            AviTailIndexStager.writeMinimalAvi(
                output,
                plan,
                AviTailIndexStager.ChunkReader { offset, length ->
                    checkCancelled()
                    val bytes = readSmbRange(f, offset, length, checkCancelled)
                    copyReadBytes += bytes.size.toLong()
                    bytes
                }
            )
        }
    } catch (e: CancellationException) {
        tmp.delete()
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "AVI minimal write fail: $fileLabel", e)
        false
    }
    checkCancelled()
    if (!written) {
        tmp.delete()
        return null
    }
    return AviMinimalStageResult(
        plan = plan,
        planReadBytes = planReadBytes,
        copyReadBytes = copyReadBytes
    )
}

private fun stageAviTrimmed(
    f: SmbFile,
    tmp: File,
    fileSize: Long,
    fileLabel: String,
    checkCancelled: () -> Unit
): AviTrimResult? {
    var planReadBytes = 0L
    val plan = try {
        AviTailIndexStager.createDynamicPlan(
            fileSize,
            AviTailIndexStager.ChunkReader { offset, length ->
                checkCancelled()
                val bytes = readSmbRange(f, offset, length, checkCancelled)
                planReadBytes += bytes.size.toLong()
                bytes
            }
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "AVI dynamic plan fail: $fileLabel", e)
        null
    } ?: return null

    if (plan.copyEnd <= 0L || plan.copyEnd > Int.MAX_VALUE.toLong()) return null
    val copyLength = plan.copyEnd.toInt()
    if (!copySmbRangeToFile(
            f,
            0L,
            copyLength,
            tmp,
            requireFull = true,
            checkCancelled = checkCancelled
        )
    ) {
        tmp.delete()
        return null
    }
    val appended = try {
        FileOutputStream(tmp, true).use { output ->
            AviTailIndexStager.writeIndexChunk(output, plan)
        }
        true
    } catch (e: Exception) {
        Log.w(TAG, "AVI trimmed index append fail: $fileLabel", e)
        false
    }
    if (!appended) {
        tmp.delete()
        return null
    }
    try {
        RandomAccessFile(tmp, "rw").use {
            AviTailIndexStager.patchDynamicHeader(it, plan)
        }
    } catch (e: Exception) {
        Log.w(TAG, "AVI trimmed header patch fail: $fileLabel", e)
        tmp.delete()
        return null
    }
    return AviTrimResult(
        plan = plan,
        planReadBytes = planReadBytes,
        copyReadBytes = copyLength.toLong()
    )
}

private fun truncateTo(file: File, length: Int) {
    try {
        RandomAccessFile(file, "rw").use { it.setLength(length.toLong()) }
    } catch (_: Exception) {
    }
}

private fun stageLocalMpegTs(
    context: Context,
    source: File,
    checkCancelled: () -> Unit
): MpegTsKeyframeStager.StagedSlice? {
    val fileSize = source.length()
    if (fileSize < MpegTsKeyframeStager.TS_PACKET_SIZE * 3L) return null
    val destination =
        File(context.cacheDir, "ffmpeg_thumb_ts_${System.nanoTime()}.tmp")
    val random = try {
        RandomAccessFile(source, "r")
    } catch (e: Exception) {
        Log.w(TAG, "local MPEG-TS open fail", e)
        return null
    }
    return try {
        MpegTsKeyframeStager.stage(
            fileSize,
            MpegTsDurationProbe.RangeReader { offset, length ->
                checkCancelled()
                readLocalRange(random, offset, length)
            },
            destination
        )
    } catch (e: CancellationException) {
        destination.delete()
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "local MPEG-TS keyframe stage fail", e)
        destination.delete()
        null
    } finally {
        try {
            random.close()
        } catch (_: Exception) {
        }
    }
}

private fun readLocalRange(
    random: RandomAccessFile,
    offset: Long,
    length: Int
): ByteArray {
    random.seek(offset)
    val buffer = ByteArray(length)
    var totalRead = 0
    while (totalRead < length) {
        val read = random.read(buffer, totalRead, length - totalRead)
        if (read <= 0) break
        totalRead += read
    }
    return if (totalRead == length) buffer else buffer.copyOf(totalRead)
}
