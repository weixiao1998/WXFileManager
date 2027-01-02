package dev.weixiao.wxfilemanager.utils

import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * Stages an AVI prefix plus a trailing `idx1` index so FFmpeg can seek early
 * sample points without downloading the whole file.
 *
 * The dynamic path trims the copied `movi` range to the 2s/5s/10s target
 * frames and only appends idx1 entries pointing inside that copied range.
 * The original fixed 20MB head + full tail idx1 plan remains as fallback.
 */
object AviTailIndexStager {
    const val MAX_INDEX_BYTES = 16L * 1024L * 1024L
    const val MAX_IDX1_PREFIX_BYTES = 256L * 1024L
    const val COPY_MARGIN_BYTES = 512L * 1024L
    internal const val MAX_DYNAMIC_COPY_BYTES = 16L * 1024L * 1024L
    internal const val MAX_MINIMAL_IDX1_BYTES = 16L * 1024L * 1024L
    internal const val MAX_MINIMAL_COPY_BYTES = 24L * 1024L * 1024L
    internal val DEFAULT_TARGET_TIMES_US = longArrayOf(2_000_000L, 5_000_000L, 10_000_000L)
    internal val DURATION_TARGET_PERMILLE = intArrayOf(250, 500, 150)

    private const val MAX_CHUNKS = 128
    private const val RIFF_HEADER_SIZE = 12
    private const val CHUNK_HEADER_SIZE = 8
    private const val LIST_HEADER_SIZE = 12
    private const val MAX_HDRL_BYTES = 4L * 1024L * 1024L
    private const val IDX1_STEP_BYTES = 16 * 1024
    private const val MINIMAL_IDX1_STEP_BYTES = 256 * 1024
    private const val MAX_BASE_PROBES = 3
    private const val BEYOND_LIMIT_ENTRIES = 32
    private const val REORDER_TAIL_FRAMES = 16
    private const val KEYFRAME_FLAG = 0x10L
    private const val AVI_MAX_SIZE = 0xFFFFFFFFL

    data class StreamInfo(
        val index: Int,
        val type: String,
        val handler: String,
        val flags: Long,
        val scale: Long,
        val rate: Long,
        val length: Long
    )

    data class AviLayout(
        val microsPerFrame: Long,
        val totalFrames: Long,
        val streams: List<StreamInfo>,
        val hasOdml: Boolean,
        val hasSuperIndex: Boolean,
        val multiSegment: Boolean,
        val hdrlOffset: Long,
        val hdrlListSize: Long,
        val avihPayloadOffset: Int,
        val videoStrhPayloadOffset: Int,
        val moviOffset: Long,
        val moviEnd: Long,
        val idx1Offset: Long,
        val idx1Size: Long
    ) {
        val videoStream: StreamInfo?
            get() = pickVideoStream(streams)
    }

    data class IndexEntry(
        val tag: String,
        val flags: Long,
        val offset: Long,
        val size: Long,
        val raw: ByteArray
    )

    data class TargetMatch(
        val targetFrame: Long,
        val entryFrame: Long,
        val entry: IndexEntry,
        val keyframe: IndexEntry,
        val keyframeFrame: Long
    )

    data class DynamicPlan(
        val copyEnd: Long,
        val moviOffset: Int,
        val newMoviSize: Long,
        val newRiffSize: Long,
        val idx1Entries: ByteArray,
        val targetFrames: List<Int>,
        val keyframeFrames: List<Int>,
        val targetOffsets: List<Long>,
        val nextKeyframeFrame: Int,
        val availableDurationUs: Long,
        val odml: Boolean,
        val superIndex: Boolean,
        val multiSegment: Boolean
    ) {
        val idx1ChunkLength: Int
            get() = CHUNK_HEADER_SIZE + idx1Entries.size + (idx1Entries.size and 1)

        val stagedSize: Long
            get() = copyEnd + idx1ChunkLength.toLong()
    }

    data class MinimalChunkPlan(
        val sourceOffset: Long,
        val length: Int,
        val newPayloadOffset: Long
    )

    data class MinimalGopPlan(
        val sourceStart: Long,
        val sourceLength: Int,
        val chunks: List<MinimalChunkPlan>
    )

    data class MinimalAviPlan(
        val headerBytes: ByteArray,
        val moviListSize: Long,
        val idx1Entries: ByteArray,
        val gopPlans: List<MinimalGopPlan>,
        val candidateTimesUs: List<Long>,
        val targetFrames: List<Int>,
        val keyframeFrames: List<Int>,
        val syntheticTargetFrames: List<Int>,
        val totalFrames: Int,
        val syntheticDurationUs: Long,
        val durationKnown: Boolean,
        val syncKeyframeSeek: Boolean
    )

    fun interface ChunkReader {
        fun read(offset: Long, length: Int): ByteArray
    }

    data class StagedPlan(
        val moviOffset: Int,
        val newMoviSize: Long,
        val idx1Offset: Long,
        val idx1Size: Long,
        val newRiffSize: Long
    ) {
        val idx1ChunkLength: Int
            get() = (CHUNK_HEADER_SIZE + idx1Size + (idx1Size and 1L)).toInt()
    }

    fun createStagedPlan(
        headSize: Int,
        fileSize: Long,
        reader: ChunkReader
    ): StagedPlan? {
        if (headSize <= RIFF_HEADER_SIZE || fileSize <= headSize.toLong()) return null
        val header = reader.read(0L, RIFF_HEADER_SIZE)
        if (header.size < RIFF_HEADER_SIZE) return null
        if (fourcc(header, 0) != "RIFF" || fourcc(header, 8) != "AVI ") return null

        var offset = RIFF_HEADER_SIZE.toLong()
        var moviOffset = -1L
        var idx1Offset = -1L
        var idx1Size = -1L
        var steps = 0
        while (offset + CHUNK_HEADER_SIZE <= fileSize && steps < MAX_CHUNKS) {
            val chunk = reader.read(offset, LIST_HEADER_SIZE)
            if (chunk.size < CHUNK_HEADER_SIZE) return null
            val id = fourcc(chunk, 0)
            val size = readUInt32LE(chunk, 4)
            if (id == "LIST") {
                if (chunk.size < LIST_HEADER_SIZE || size < 4L) return null
                if (fourcc(chunk, 8) == "movi" && moviOffset < 0L) {
                    moviOffset = offset
                }
                offset += CHUNK_HEADER_SIZE + size + (size and 1L)
            } else if (id == "idx1") {
                idx1Offset = offset
                idx1Size = size
                break
            } else {
                if (size <= 0L) return null
                offset += CHUNK_HEADER_SIZE + size + (size and 1L)
            }
            steps++
        }

        if (idx1Offset < 0L || idx1Size <= 0L || idx1Size > MAX_INDEX_BYTES) return null
        if (moviOffset < 0L) return null
        if (moviOffset + LIST_HEADER_SIZE > headSize.toLong()) return null
        if (idx1Offset < headSize.toLong()) return null
        if (idx1Offset + CHUNK_HEADER_SIZE + idx1Size > fileSize) return null

        val newMoviSize = headSize.toLong() - moviOffset - CHUNK_HEADER_SIZE
        if (newMoviSize <= 4L) return null
        val stagedSize = headSize.toLong() + CHUNK_HEADER_SIZE + idx1Size + (idx1Size and 1L)
        val newRiffSize = stagedSize - 8L
        if (newRiffSize > 0xFFFFFFFFL) return null

        return StagedPlan(
            moviOffset = moviOffset.toInt(),
            newMoviSize = newMoviSize,
            idx1Offset = idx1Offset,
            idx1Size = idx1Size,
            newRiffSize = newRiffSize
        )
    }

    fun patchHeader(file: RandomAccessFile, plan: StagedPlan) {
        file.seek(4L)
        writeUInt32LE(file, plan.newRiffSize)
        file.seek(plan.moviOffset.toLong() + 4L)
        writeUInt32LE(file, plan.newMoviSize)
    }

    fun patchDynamicHeader(file: RandomAccessFile, plan: DynamicPlan) {
        file.seek(4L)
        writeUInt32LE(file, plan.newRiffSize)
        file.seek(plan.moviOffset.toLong() + 4L)
        writeUInt32LE(file, plan.newMoviSize)
    }

    fun writeIndexChunk(output: OutputStream, plan: DynamicPlan) {
        val header = ByteArray(CHUNK_HEADER_SIZE)
        "idx1".toByteArray(Charsets.ISO_8859_1).copyInto(header, 0)
        writeUInt32LE(header, 4, plan.idx1Entries.size.toLong())
        output.write(header)
        output.write(plan.idx1Entries)
        if ((plan.idx1Entries.size and 1) != 0) output.write(0)
    }

    internal fun parseLayout(fileSize: Long, reader: ChunkReader): AviLayout? {
        if (fileSize <= RIFF_HEADER_SIZE) return null
        val header = reader.read(0L, RIFF_HEADER_SIZE)
        if (header.size < RIFF_HEADER_SIZE) return null
        if (fourcc(header, 0) != "RIFF" || fourcc(header, 8) != "AVI ") return null
        val riffSize = readUInt32LE(header, 4)
        val riffEnd = 8L + riffSize
        if (riffSize <= 0L || riffEnd > fileSize) return null

        var offset = RIFF_HEADER_SIZE.toLong()
        var steps = 0
        var hdrlPayload: ByteArray? = null
        var moviOffset = -1L
        var moviSize = -1L
        var idx1Offset = -1L
        var idx1Size = -1L
        var hdrlOffset = -1L
        var hdrlListSize = -1L
        val nextTag = if (riffEnd < fileSize) reader.read(riffEnd, 4) else ByteArray(0)
        var multiSegment = nextTag.size == 4 && fourcc(nextTag, 0) == "RIFF"
        while (offset + CHUNK_HEADER_SIZE <= fileSize && steps < MAX_CHUNKS) {
            val chunk = reader.read(offset, LIST_HEADER_SIZE)
            if (chunk.size < CHUNK_HEADER_SIZE) return null
            val id = fourcc(chunk, 0)
            val size = readUInt32LE(chunk, 4)
            if (id == "RIFF") {
                multiSegment = true
                break
            }
            if (id == "LIST") {
                if (chunk.size < LIST_HEADER_SIZE || size < 4L) return null
                val listType = fourcc(chunk, 8)
                if (listType == "hdrl") {
                    if (size > MAX_HDRL_BYTES) return null
                    val payloadLength = (size - 4L).toInt()
                    val payload = reader.read(offset + LIST_HEADER_SIZE, payloadLength)
                    if (payload.size != payloadLength) return null
                    hdrlPayload = payload
                    hdrlOffset = offset
                    hdrlListSize = size
                } else if (listType == "movi" && moviOffset < 0L) {
                    moviOffset = offset
                    moviSize = size
                }
                offset += CHUNK_HEADER_SIZE + size + (size and 1L)
            } else if (id == "idx1") {
                idx1Offset = offset
                idx1Size = size
                break
            } else {
                if (size <= 0L) return null
                offset += CHUNK_HEADER_SIZE + size + (size and 1L)
            }
            steps++
        }

        if (moviOffset < 0L || moviSize < 4L) return null
        if (idx1Offset < 0L || idx1Size < 16L) return null
        val moviEnd = moviOffset + CHUNK_HEADER_SIZE + moviSize + (moviSize and 1L)
        if (moviEnd > fileSize || moviEnd <= moviOffset + LIST_HEADER_SIZE) return null
        if (idx1Offset < moviOffset) return null
        if (idx1Offset > fileSize - CHUNK_HEADER_SIZE) return null
        if (idx1Size > fileSize - idx1Offset - CHUNK_HEADER_SIZE) return null

        val hdrl = parseHdrl(hdrlPayload ?: return null) ?: return null
        return AviLayout(
            microsPerFrame = hdrl.microsPerFrame,
            totalFrames = hdrl.totalFrames,
            streams = hdrl.streams,
            hasOdml = hdrl.hasOdml,
            hasSuperIndex = hdrl.hasSuperIndex,
            multiSegment = multiSegment,
            hdrlOffset = hdrlOffset,
            hdrlListSize = hdrlListSize,
            avihPayloadOffset = hdrl.avihPayloadOffset,
            videoStrhPayloadOffset = hdrl.videoStrhPayloadOffset,
            moviOffset = moviOffset,
            moviEnd = moviEnd,
            idx1Offset = idx1Offset,
            idx1Size = idx1Size
        )
    }

    private data class HdrlParse(
        val microsPerFrame: Long,
        val totalFrames: Long,
        val streams: List<StreamInfo>,
        val hasOdml: Boolean,
        val hasSuperIndex: Boolean,
        val avihPayloadOffset: Int,
        val videoStrhPayloadOffset: Int
    )

    private fun parseHdrl(bytes: ByteArray): HdrlParse? {
        var offset = 0
        var microsPerFrame = 0L
        var totalFrames = 0L
        var hasOdml = false
        var hasSuperIndex = false
        var avihPayloadOffset = -1
        val strhPayloadOffsets = ArrayList<Int>()
        val streams = ArrayList<StreamInfo>()
        while (offset + CHUNK_HEADER_SIZE <= bytes.size) {
            val id = fourcc(bytes, offset)
            val size = readUInt32LE(bytes, offset + 4)
            if (size <= 0L || offset + CHUNK_HEADER_SIZE + size > bytes.size) return null
            if (id == "LIST") {
                if (size < 4L) return null
                val listType = fourcc(bytes, offset + 8)
                if (listType == "odml") {
                    hasOdml = true
                } else if (listType == "strl") {
                    val start = offset + 12
                    val end = (offset + CHUNK_HEADER_SIZE + size.toInt()).coerceAtMost(bytes.size)
                    var p = start
                    var stream: StreamInfo? = null
                    var strlHasIndex = false
                    while (p + CHUNK_HEADER_SIZE <= end) {
                        val subId = fourcc(bytes, p)
                        val subSize = readUInt32LE(bytes, p + 4)
                        if (subSize <= 0L || p + CHUNK_HEADER_SIZE + subSize > end) return null
                        if (subId == "strh") {
                            if (subSize < 36L) return null
                            stream = parseStrh(bytes, p + 8, streams.size)
                            strhPayloadOffsets.add(p + 8)
                        } else if (subId == "indx") {
                            strlHasIndex = true
                        }
                        p += (CHUNK_HEADER_SIZE + subSize + (subSize and 1L)).toInt()
                    }
                    val parsed = stream ?: return null
                    streams.add(parsed)
                    if (strlHasIndex) hasSuperIndex = true
                }
            } else if (id == "avih") {
                if (size < 40L) return null
                avihPayloadOffset = offset + 8
                microsPerFrame = readUInt32LE(bytes, offset + 8)
                totalFrames = readUInt32LE(bytes, offset + 8 + 16)
            } else if (id == "indx") {
                hasSuperIndex = true
            }
            offset += (CHUNK_HEADER_SIZE + size + (size and 1L)).toInt()
        }
        if (streams.isEmpty()) return null
        val video = pickVideoStream(streams)
        val videoStrhOffset = if (video != null && video.index < strhPayloadOffsets.size) {
            strhPayloadOffsets[video.index]
        } else {
            -1
        }
        if (videoStrhOffset < 0) return null
        return HdrlParse(
            microsPerFrame = microsPerFrame,
            totalFrames = totalFrames,
            streams = streams,
            hasOdml = hasOdml,
            hasSuperIndex = hasSuperIndex,
            avihPayloadOffset = avihPayloadOffset,
            videoStrhPayloadOffset = videoStrhOffset
        )
    }

    private fun pickVideoStream(streams: List<StreamInfo>): StreamInfo? =
        streams.firstOrNull {
            it.type == "vids" && it.length > 0L && it.scale > 0L && it.rate > 0L
        } ?: streams.firstOrNull {
            it.type == "vids" && it.scale > 0L && it.rate > 0L
        } ?: streams.firstOrNull { it.type == "vids" }

    private fun parseStrh(bytes: ByteArray, offset: Int, index: Int): StreamInfo {
        return StreamInfo(
            index = index,
            type = fourcc(bytes, offset),
            handler = fourcc(bytes, offset + 4),
            flags = readUInt32LE(bytes, offset + 8),
            scale = readUInt32LE(bytes, offset + 20),
            rate = readUInt32LE(bytes, offset + 24),
            length = readUInt32LE(bytes, offset + 32)
        )
    }

    internal fun targetFrameIndex(
        timeUs: Long,
        stream: StreamInfo,
        microsPerFrame: Long
    ): Long {
        if (timeUs <= 0L) return 0L
        if (stream.scale > 0L && stream.rate > 0L) {
            return (timeUs * stream.rate) / (stream.scale * 1_000_000L)
        }
        if (microsPerFrame > 0L) return timeUs / microsPerFrame
        return -1L
    }

    internal fun parseIdx1Entry(bytes: ByteArray, offset: Int): IndexEntry {
        val raw = bytes.copyOfRange(offset, offset + 16)
        return IndexEntry(
            tag = fourcc(bytes, offset),
            flags = readUInt32LE(bytes, offset + 4),
            offset = readUInt32LE(bytes, offset + 8),
            size = readUInt32LE(bytes, offset + 12),
            raw = raw
        )
    }

    private fun inferOffsetBase(
        layout: AviLayout,
        fileSize: Long,
        reader: ChunkReader
    ): Long? {
        val sampleSize = minOf(layout.idx1Size, 128L).toInt() / 16 * 16
        if (sampleSize <= 0) return null
        val sample = reader.read(layout.idx1Offset + CHUNK_HEADER_SIZE, sampleSize)
        val probes = ArrayList<IndexEntry>()
        var pos = 0
        while (pos + 16 <= sample.size && probes.size < MAX_BASE_PROBES) {
            val entry = parseIdx1Entry(sample, pos)
            if (entry.size > 0L) probes.add(entry)
            pos += 16
        }
        if (probes.isEmpty()) return null
        val moviDataStart = layout.moviOffset + LIST_HEADER_SIZE
        val candidates = longArrayOf(
            0L,
            layout.moviOffset + CHUNK_HEADER_SIZE,
            moviDataStart
        )
        for (base in candidates) {
            var matches = true
            for (entry in probes) {
                val chunkAbs = base + entry.offset
                if (chunkAbs < moviDataStart ||
                    chunkAbs + CHUNK_HEADER_SIZE > fileSize ||
                    chunkAbs + CHUNK_HEADER_SIZE + entry.size > layout.moviEnd
                ) {
                    matches = false
                    break
                }
                val chunkHeader = reader.read(chunkAbs, CHUNK_HEADER_SIZE)
                if (chunkHeader.size < CHUNK_HEADER_SIZE ||
                    fourcc(chunkHeader, 0) != entry.tag ||
                    readUInt32LE(chunkHeader, 4) != entry.size
                ) {
                    matches = false
                    break
                }
            }
            if (matches) return base
        }
        return null
    }

    fun createDynamicPlan(
        fileSize: Long,
        reader: ChunkReader,
        targetTimesUs: LongArray = DEFAULT_TARGET_TIMES_US,
        marginBytes: Long = COPY_MARGIN_BYTES
    ): DynamicPlan? {
        if (fileSize <= RIFF_HEADER_SIZE) return null
        val layout = parseLayout(fileSize, reader) ?: return null
        val video = layout.videoStream ?: return null
        val videoPrefix = if (video.index in 0..9) {
            "0" + video.index
        } else {
            video.index.toString()
        }
        val targets = ArrayList<Long>(targetTimesUs.size)
        for (timeUs in targetTimesUs) {
            var frame = targetFrameIndex(timeUs, video, layout.microsPerFrame)
            if (frame < 0L) return null
            if (layout.totalFrames > 0L) {
                frame = minOf(frame, layout.totalFrames - 1L)
            }
            if (frame !in targets) targets.add(frame)
        }
        if (targets.isEmpty()) return null
        targets.sort()
        val maxTarget = targets.last()

        val offsetBase = inferOffsetBase(layout, fileSize, reader) ?: return null
        val moviDataStart = layout.moviOffset + LIST_HEADER_SIZE
        val totalEntries = layout.idx1Size / 16L
        val prefixEntries = minOf(totalEntries, MAX_IDX1_PREFIX_BYTES / 16L)
        val pending = targets.toMutableSet()
        val resolved = HashMap<Long, TargetMatch>()
        val scanned = ArrayList<IndexEntry>()
        var videoOrdinal = 0L
        var lastKeyframe: IndexEntry? = null
        var lastKeyframeOrdinal = -1L
        var firstValid: IndexEntry? = null
        var firstValidOrdinal = -1L
        var copyEndLimit: Long? = null
        var targetMaxEnd = 0L
        var nextEntry = 0L
        var beyondLimit = 0
        var stop = false
        var nextKeyframeAfterTarget: IndexEntry? = null
        var nextKeyframeOrdinal = -1L
        var nextKeyframeEnd = 0L
        while (nextEntry < prefixEntries && !stop) {
            val remaining = (prefixEntries - nextEntry) * 16L
            val step = minOf(IDX1_STEP_BYTES.toLong(), remaining).toInt() / 16 * 16
            if (step <= 0) break
            val chunk = reader.read(
                layout.idx1Offset + CHUNK_HEADER_SIZE + nextEntry * 16L,
                step
            )
            val usable = (chunk.size / 16) * 16
            if (usable <= 0) break
            var pos = 0
            while (pos + 16 <= usable) {
                val entry = parseIdx1Entry(chunk, pos)
                pos += 16
                scanned.add(entry)
                val cluster = entry.tag.length == 4 &&
                    entry.tag.startsWith(videoPrefix) &&
                    (entry.tag.endsWith("dc") || entry.tag.endsWith("db"))
                val chunkAbs = offsetBase + entry.offset
                val chunkEnd = chunkAbs + CHUNK_HEADER_SIZE + entry.size +
                    (entry.size and 1L)
                val inside = chunkAbs >= moviDataStart &&
                    chunkAbs + CHUNK_HEADER_SIZE <= layout.moviEnd &&
                    chunkEnd <= layout.moviEnd
                if (cluster) {
                    if (inside) {
                        if (entry.size > 0L && firstValid == null) {
                            firstValid = entry
                            firstValidOrdinal = videoOrdinal
                        }
                        if ((entry.flags and KEYFRAME_FLAG) != 0L && entry.size > 0L) {
                            lastKeyframe = entry
                            lastKeyframeOrdinal = videoOrdinal
                            if (nextKeyframeAfterTarget == null &&
                                videoOrdinal >= maxTarget
                            ) {
                                nextKeyframeAfterTarget = entry
                                nextKeyframeOrdinal = videoOrdinal
                                nextKeyframeEnd = chunkEnd
                            }
                        }
                        if (entry.size > 0L) {
                            for (target in targets) {
                                if (target in pending && videoOrdinal >= target) {
                                    val keyframe = lastKeyframe ?: firstValid ?: entry
                                    val keyframeFrame = when {
                                        lastKeyframe != null -> lastKeyframeOrdinal
                                        firstValid != null -> firstValidOrdinal
                                        else -> videoOrdinal
                                    }
                                    resolved[target] = TargetMatch(
                                        targetFrame = target,
                                        entryFrame = videoOrdinal,
                                        entry = entry,
                                        keyframe = keyframe,
                                        keyframeFrame = keyframeFrame
                                    )
                                    pending.remove(target)
                                    if (chunkEnd > targetMaxEnd) targetMaxEnd = chunkEnd
                                }
                            }
                        }
                    }
                    videoOrdinal++
                }
                if (pending.isEmpty() && copyEndLimit == null &&
                    nextKeyframeAfterTarget != null
                ) {
                    val clampedTarget = targetMaxEnd.coerceAtLeast(moviDataStart)
                    val primaryLimit = clampedTarget + marginBytes.coerceAtLeast(0L)
                    val requiredLimit = maxOf(primaryLimit, nextKeyframeEnd)
                    if (requiredLimit > MAX_DYNAMIC_COPY_BYTES) return null
                    copyEndLimit = minOf(requiredLimit, layout.moviEnd)
                }
                val limit = copyEndLimit
                if (limit != null) {
                    if (chunkAbs > limit || chunkEnd > limit) {
                        beyondLimit++
                        if (beyondLimit >= BEYOND_LIMIT_ENTRIES) {
                            stop = true
                            break
                        }
                    } else {
                        beyondLimit = 0
                    }
                }
            }
            nextEntry += usable / 16
        }

        val limit = copyEndLimit
        if (pending.isNotEmpty() || limit == null ||
            nextKeyframeAfterTarget == null ||
            nextKeyframeEnd > MAX_DYNAMIC_COPY_BYTES
        ) {
            return null
        }

        val included = ArrayList<IndexEntry>()
        var finalCopyEnd = targetMaxEnd
        for (entry in scanned) {
            val chunkAbs = offsetBase + entry.offset
            val chunkEnd = chunkAbs + CHUNK_HEADER_SIZE + entry.size +
                (entry.size and 1L)
            if (chunkAbs >= moviDataStart &&
                chunkEnd <= limit &&
                chunkEnd <= layout.moviEnd
            ) {
                included.add(entry)
                if (chunkEnd > finalCopyEnd) finalCopyEnd = chunkEnd
            }
        }
        if (included.isEmpty() || finalCopyEnd <= moviDataStart) return null
        if (finalCopyEnd > Int.MAX_VALUE.toLong()) return null
        if (finalCopyEnd < nextKeyframeEnd) return null
        val targetEntries = targets.map { resolved[it] ?: return null }
        val availableDurationUs = if (video.scale > 0L && video.rate > 0L) {
            (nextKeyframeOrdinal * video.scale * 1_000_000L) / video.rate
        } else if (layout.microsPerFrame > 0L) {
            nextKeyframeOrdinal * layout.microsPerFrame
        } else {
            0L
        }
        if (availableDurationUs <= 0L) return null

        val idx1Bytes = ByteArray(included.size * 16)
        included.forEachIndexed { index, entry ->
            entry.raw.copyInto(idx1Bytes, index * 16)
        }
        val newMoviSize = finalCopyEnd - layout.moviOffset - CHUNK_HEADER_SIZE
        if (newMoviSize <= 4L || newMoviSize > AVI_MAX_SIZE) return null
        val stagedSize = finalCopyEnd + CHUNK_HEADER_SIZE + idx1Bytes.size +
            (idx1Bytes.size and 1)
        val newRiffSize = stagedSize - 8L
        if (newRiffSize <= 0L || newRiffSize > AVI_MAX_SIZE) return null

        return DynamicPlan(
            copyEnd = finalCopyEnd,
            moviOffset = layout.moviOffset.toInt(),
            newMoviSize = newMoviSize,
            newRiffSize = newRiffSize,
            idx1Entries = idx1Bytes,
            targetFrames = targetEntries.map { it.entryFrame.toInt() },
            keyframeFrames = targetEntries.map { it.keyframeFrame.toInt() },
            targetOffsets = targetEntries.map { it.entry.offset },
            nextKeyframeFrame = nextKeyframeOrdinal.toInt(),
            availableDurationUs = availableDurationUs,
            odml = layout.hasOdml,
            superIndex = layout.hasSuperIndex,
            multiSegment = layout.multiSegment
        )
    }

    fun createMinimalAviPlan(
        fileSize: Long,
        reader: ChunkReader
    ): MinimalAviPlan? {
        if (fileSize <= RIFF_HEADER_SIZE) return null
        val layout = parseLayout(fileSize, reader) ?: return null
        if (layout.hdrlOffset != RIFF_HEADER_SIZE.toLong()) return null
        val video = layout.videoStream ?: return null
        if (video.scale <= 0L || video.rate <= 0L) return null
        val effectiveTotalFrames = maxOf(layout.totalFrames, video.length)
        val durationKnown = effectiveTotalFrames > 0L
        val targetTimesUs: List<Long>
        if (durationKnown) {
            val totalDurationUs =
                (effectiveTotalFrames * video.scale * 1_000_000L) / video.rate
            if (totalDurationUs <= 0L) return null
            targetTimesUs = DURATION_TARGET_PERMILLE.map {
                (totalDurationUs * it.toLong()) / 1000L
            }
        } else {
            targetTimesUs = DEFAULT_TARGET_TIMES_US.toList()
        }
        val targetFramesInput = ArrayList<Long>(targetTimesUs.size)
        for (timeUs in targetTimesUs) {
            var frame = targetFrameIndex(timeUs, video, layout.microsPerFrame)
            if (frame < 0L) return null
            if (effectiveTotalFrames > 0L) {
                frame = minOf(frame, effectiveTotalFrames - 1L)
            }
            targetFramesInput.add(frame)
        }
        if (targetFramesInput.isEmpty()) return null
        val distinctTargets = targetFramesInput.distinct().sorted()
        val syncKeyframeSeek = requiresSyncKeyframeSeek(video.handler)
        val tailFrames = 0

        val offsetBase = inferOffsetBase(layout, fileSize, reader) ?: return null
        val moviDataStart = layout.moviOffset + LIST_HEADER_SIZE
        val videoPrefix = if (video.index in 0..9) {
            "0" + video.index
        } else {
            video.index.toString()
        }
        val totalEntries = layout.idx1Size / 16L
        val maxEntries = minOf(totalEntries, MAX_MINIMAL_IDX1_BYTES / 16L)
        val pending = distinctTargets.toMutableSet()
        val resolved = HashMap<Long, TargetMatch>()
        val prefixOut = java.io.ByteArrayOutputStream()
        var videoOrdinal = 0L
        var lastKeyframe: IndexEntry? = null
        var lastKeyframeOrdinal = -1L
        var firstValid: IndexEntry? = null
        var firstValidOrdinal = -1L
        var nextEntry = 0L
        var stop = false
        while (nextEntry < maxEntries && !stop) {
            val remaining = (maxEntries - nextEntry) * 16L
            val step = minOf(MINIMAL_IDX1_STEP_BYTES.toLong(), remaining)
                .toInt() / 16 * 16
            if (step <= 0) break
            val chunk = reader.read(
                layout.idx1Offset + CHUNK_HEADER_SIZE + nextEntry * 16L,
                step
            )
            val usable = (chunk.size / 16) * 16
            if (usable <= 0) break
            prefixOut.write(chunk, 0, usable)
            var pos = 0
            while (pos + 16 <= usable) {
                val entry = parseIdx1Entry(chunk, pos)
                pos += 16
                val cluster = entry.tag.length == 4 &&
                    entry.tag.startsWith(videoPrefix) &&
                    (entry.tag.endsWith("dc") || entry.tag.endsWith("db"))
                val chunkAbs = offsetBase + entry.offset
                val chunkEnd = chunkAbs + CHUNK_HEADER_SIZE + entry.size +
                    (entry.size and 1L)
                val inside = chunkAbs >= moviDataStart &&
                    chunkAbs + CHUNK_HEADER_SIZE <= layout.moviEnd &&
                    chunkEnd <= layout.moviEnd
                if (cluster) {
                    if (inside && entry.size > 0L) {
                        if (firstValid == null) {
                            firstValid = entry
                            firstValidOrdinal = videoOrdinal
                        }
                        if ((entry.flags and KEYFRAME_FLAG) != 0L) {
                            lastKeyframe = entry
                            lastKeyframeOrdinal = videoOrdinal
                        }
                        for (target in distinctTargets) {
                            if (target in pending && videoOrdinal >= target) {
                                val keyframe = lastKeyframe ?: firstValid ?: entry
                                val keyframeFrame = when {
                                    lastKeyframe != null -> lastKeyframeOrdinal
                                    firstValid != null -> firstValidOrdinal
                                    else -> videoOrdinal
                                }
                                resolved[target] = TargetMatch(
                                    targetFrame = target,
                                    entryFrame = videoOrdinal,
                                    entry = entry,
                                    keyframe = keyframe,
                                    keyframeFrame = keyframeFrame
                                )
                                pending.remove(target)
                            }
                        }
                    }
                    videoOrdinal++
                }
                if (pending.isEmpty() &&
                    videoOrdinal > distinctTargets.last() + tailFrames
                ) {
                    stop = true
                    break
                }
            }
            nextEntry += usable / 16
        }
        if (pending.isNotEmpty()) return null
        val prefix = prefixOut.toByteArray()
        val uniqueMatches = distinctTargets.map { resolved[it] ?: return null }
        val chunksByTarget = HashMap<Long, ArrayList<Pair<Long, IndexEntry>>>()
        val maxEntryFrame = uniqueMatches.maxOf { it.entryFrame } + tailFrames
        var q = 0
        var ord = 0L
        while (q + 16 <= prefix.size && ord <= maxEntryFrame) {
            val entry = parseIdx1Entry(prefix, q)
            q += 16
            val cluster = entry.tag.length == 4 &&
                entry.tag.startsWith(videoPrefix) &&
                (entry.tag.endsWith("dc") || entry.tag.endsWith("db"))
            if (!cluster) continue
            val chunkAbs = offsetBase + entry.offset
            val chunkEnd = chunkAbs + CHUNK_HEADER_SIZE + entry.size +
                (entry.size and 1L)
            val inside = chunkAbs >= moviDataStart &&
                chunkAbs + CHUNK_HEADER_SIZE <= layout.moviEnd &&
                chunkEnd <= layout.moviEnd
            if (inside && entry.size > 0L) {
                for (match in uniqueMatches) {
                    if (ord >= match.keyframeFrame &&
                        ord <= match.entryFrame + tailFrames
                    ) {
                        chunksByTarget.getOrPut(match.targetFrame) { ArrayList() }
                            .add(ord to entry)
                    }
                }
            }
            ord++
        }

        val idxRaw = java.io.ByteArrayOutputStream()
        val gopPlans = ArrayList<MinimalGopPlan>()
        val syntheticTargetByTarget = HashMap<Long, Int>()
        var payloadOffset = 0L
        var runningFrames = 0
        var totalSourceCopy = 0L
        var maxChunkLength = 0L
        for (match in uniqueMatches.sortedBy { it.entryFrame }) {
            val chunks = chunksByTarget[match.targetFrame] ?: return null
            if (chunks.isEmpty()) return null
            val chunkPlans = ArrayList<MinimalChunkPlan>(chunks.size)
            val targetChunkIndex = chunks.indexOfLast { it.first <= match.entryFrame }
            if (targetChunkIndex < 0) return null
            val sourceStart = offsetBase + chunks.first().second.offset
            var sourceEnd = sourceStart
            for ((chunkIndex, pair) in chunks.withIndex()) {
                val entry = pair.second
                val length = CHUNK_HEADER_SIZE + entry.size + (entry.size and 1L)
                if (length <= 0L || length > Int.MAX_VALUE.toLong()) return null
                val sourceAbs = offsetBase + entry.offset
                if (sourceAbs < moviDataStart) return null
                val sourceChunkEnd = sourceAbs + length
                if (sourceChunkEnd > layout.moviEnd) return null
                if (sourceChunkEnd > sourceEnd) sourceEnd = sourceChunkEnd
                chunkPlans.add(
                    MinimalChunkPlan(
                        sourceOffset = sourceAbs,
                        length = length.toInt(),
                        newPayloadOffset = payloadOffset
                    )
                )
                payloadOffset += length
                if (length > maxChunkLength) maxChunkLength = length
                val raw = ByteArray(16)
                entry.tag.toByteArray(Charsets.ISO_8859_1).copyInto(raw, 0)
                var flags = entry.flags
                if (chunkIndex == 0) flags = flags or KEYFRAME_FLAG
                else flags = flags and KEYFRAME_FLAG.inv()
                writeUInt32LE(raw, 4, flags)
                writeUInt32LE(raw, 8, 4L + chunkPlans.last().newPayloadOffset)
                writeUInt32LE(raw, 12, entry.size)
                idxRaw.write(raw)
            }
            val sourceLength = sourceEnd - sourceStart
            if (sourceLength <= 0L || sourceLength > Int.MAX_VALUE.toLong()) return null
            totalSourceCopy += sourceLength
            if (totalSourceCopy > MAX_MINIMAL_COPY_BYTES) return null
            syntheticTargetByTarget[match.targetFrame] =
                if (syncKeyframeSeek) runningFrames else runningFrames + targetChunkIndex
            runningFrames += chunks.size
            gopPlans.add(
                MinimalGopPlan(
                    sourceStart = sourceStart,
                    sourceLength = sourceLength.toInt(),
                    chunks = chunkPlans
                )
            )
        }
        if (runningFrames <= 0 || payloadOffset <= 0L) return null

        val idx1Bytes = idxRaw.toByteArray()
        if (idx1Bytes.isEmpty()) return null
        val hdrlTotal = layout.hdrlListSize + CHUNK_HEADER_SIZE +
            (layout.hdrlListSize and 1L)
        val headerLength = (RIFF_HEADER_SIZE + hdrlTotal).toInt()
        val rawHeader = reader.read(0L, headerLength)
        if (rawHeader.size != headerLength) return null
        val header = rawHeader.copyOf()
        neutralizeIndexChunks(header, 24, 20 + layout.hdrlListSize.toInt())
        val avihIndex = 24 + layout.avihPayloadOffset
        val strhIndex = 24 + layout.videoStrhPayloadOffset
        if (layout.avihPayloadOffset < 0 || layout.videoStrhPayloadOffset < 0) return null
        if (avihIndex + 40 > header.size || strhIndex + 44 > header.size) return null

        val idx1ChunkLength = CHUNK_HEADER_SIZE + idx1Bytes.size +
            (idx1Bytes.size and 1)
        val moviListSize = 4L + payloadOffset
        val stagedSize = header.size.toLong() + CHUNK_HEADER_SIZE + moviListSize +
            idx1ChunkLength.toLong()
        val riffSize = stagedSize - 8L
        if (riffSize <= 0L || riffSize > AVI_MAX_SIZE) return null
        writeUInt32LE(header, 4, riffSize)
        writeUInt32LE(header, avihIndex + 16, runningFrames.toLong())
        val avihFlags = readUInt32LE(header, avihIndex + 12)
        writeUInt32LE(header, avihIndex + 12, avihFlags or 0x10L)
        writeUInt32LE(header, avihIndex + 28, maxChunkLength)
        writeUInt32LE(header, strhIndex + 28, 0L)
        writeUInt32LE(header, strhIndex + 32, runningFrames.toLong())
        writeUInt32LE(header, strhIndex + 36, maxChunkLength)

        val syntheticDurationUs =
            (runningFrames.toLong() * video.scale * 1_000_000L + video.rate / 2L) /
                video.rate
        if (syntheticDurationUs <= 0L) return null
        fun frameToTimeUs(frame: Int): Long =
            (frame.toLong() * video.scale * 1_000_000L + video.rate / 2L) /
                video.rate

        val syntheticTargetFrames = targetFramesInput.map {
            syntheticTargetByTarget[it] ?: return null
        }
        return MinimalAviPlan(
            headerBytes = header,
            moviListSize = moviListSize,
            idx1Entries = idx1Bytes,
            gopPlans = gopPlans,
            candidateTimesUs = syntheticTargetFrames.map { frameToTimeUs(it) },
            targetFrames = targetFramesInput.map { it.toInt() },
            keyframeFrames = targetFramesInput.map {
                resolved[it]?.keyframeFrame?.toInt() ?: return null
            },
            syntheticTargetFrames = syntheticTargetFrames,
            totalFrames = runningFrames,
            syntheticDurationUs = syntheticDurationUs,
            durationKnown = durationKnown,
            syncKeyframeSeek = syncKeyframeSeek
        )
    }

    private fun requiresSyncKeyframeSeek(handler: String): Boolean {
        val h = handler.trim().uppercase()
        return h == "H264" || h == "X264" || h == "AVC1" || h == "AVC3" ||
            h == "H265" || h == "HEVC" || h == "HVC1" || h == "HEV1"
    }

    fun writeMinimalAvi(
        output: OutputStream,
        plan: MinimalAviPlan,
        reader: ChunkReader
    ): Boolean {
        return try {
            output.write(plan.headerBytes)
            val moviHeader = ByteArray(LIST_HEADER_SIZE)
            "LIST".toByteArray(Charsets.ISO_8859_1).copyInto(moviHeader, 0)
            writeUInt32LE(moviHeader, 4, plan.moviListSize)
            "movi".toByteArray(Charsets.ISO_8859_1).copyInto(moviHeader, 8)
            output.write(moviHeader)
            for (gop in plan.gopPlans) {
                val data = reader.read(gop.sourceStart, gop.sourceLength)
                if (data.size != gop.sourceLength) return false
                for (chunk in gop.chunks) {
                    val local = (chunk.sourceOffset - gop.sourceStart).toInt()
                    if (local < 0 || local + chunk.length > data.size) return false
                    output.write(data, local, chunk.length)
                }
            }
            val idxHeader = ByteArray(CHUNK_HEADER_SIZE)
            "idx1".toByteArray(Charsets.ISO_8859_1).copyInto(idxHeader, 0)
            writeUInt32LE(idxHeader, 4, plan.idx1Entries.size.toLong())
            output.write(idxHeader)
            output.write(plan.idx1Entries)
            if ((plan.idx1Entries.size and 1) != 0) output.write(0)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun neutralizeIndexChunks(bytes: ByteArray, start: Int, end: Int) {
        val limit = minOf(end, bytes.size)
        var offset = start
        while (offset + CHUNK_HEADER_SIZE <= limit) {
            val id = fourcc(bytes, offset)
            val size = readUInt32LE(bytes, offset + 4)
            if (size <= 0L || offset + CHUNK_HEADER_SIZE + size > limit.toLong()) break
            if (id == "indx") {
                bytes[offset] = 'J'.code.toByte()
                bytes[offset + 1] = 'U'.code.toByte()
                bytes[offset + 2] = 'N'.code.toByte()
                bytes[offset + 3] = 'K'.code.toByte()
            } else if (id == "LIST" && size >= 4L && offset + 12 <= limit) {
                val listType = fourcc(bytes, offset + 8)
                if (listType == "strl" || listType == "odml") {
                    val childEnd = (offset + CHUNK_HEADER_SIZE + size.toInt())
                        .coerceAtMost(limit)
                    neutralizeIndexChunks(bytes, offset + 12, childEnd)
                }
            }
            offset += (CHUNK_HEADER_SIZE + size + (size and 1L)).toInt()
        }
    }

    private fun fourcc(bytes: ByteArray, offset: Int): String =
        String(bytes, offset, 4, Charsets.ISO_8859_1)

    private fun readUInt32LE(bytes: ByteArray, offset: Int): Long {
        return (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }

    private fun writeUInt32LE(file: RandomAccessFile, value: Long) {
        file.write((value and 0xFF).toInt())
        file.write(((value ushr 8) and 0xFF).toInt())
        file.write(((value ushr 16) and 0xFF).toInt())
        file.write(((value ushr 24) and 0xFF).toInt())
    }

    private fun writeUInt32LE(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
