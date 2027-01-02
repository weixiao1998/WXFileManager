package dev.weixiao.wxfilemanager.utils

import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CancellationException

/**
 * Builds a tiny but structurally valid MP4 containing only selected video keyframes
 * for SMB files whose `moov` sits at the tail (or after a large `mdat`). Top-level
 * atoms and the `moov` tree are walked with small range reads, then the sample tables
 * (`stco`/`co64`, `stsz`, `stss`, `stts`, `stsc`) are queried selectively so only the
 * keyframes near the requested timestamps are downloaded from SMB.
 */
object Mp4KeyframeStager {
    private const val MIN_BOX_HEADER = 8
    private const val EXTENDED_BOX_HEADER = 16
    private const val MAX_TOP_LEVEL_ATOMS = 128
    private const val MAX_CHILD_BOXES = 4096
    private const val CACHE_WINDOW_BYTES = 16 * 1024
    private const val TABLE_CHUNK_BYTES = 64 * 1024
    private const val MAX_SMALL_BOX_BYTES = 128 * 1024
    private const val MAX_STSD_BYTES = 4 * 1024 * 1024
    private const val MAX_FTYP_BYTES = 64 * 1024
    private const val MAX_SCAN_BOX_BYTES = 4 * 1024 * 1024
    private const val MAX_STSC_ENTRIES = 100_000L
    private const val MAX_STSZ_CHUNK_ENTRIES = 65_536L
    private const val MAX_SAMPLE_BYTES = 64L * 1024L * 1024L
    private const val MAX_TOTAL_KEYFRAME_BYTES = 96L * 1024L * 1024L

    private val INDEXED_FRACTIONS_PER_THOUSAND = intArrayOf(250, 500, 150)
    private val UNKNOWN_DURATION_TARGETS_US = longArrayOf(2_000_000L, 4_000_000L, 1_000_000L)

    data class StageResult(
        val destinationBytes: Long,
        val durationUs: Long,
        val targetsUs: List<Long>,
        val keyframeCount: Int,
        val keyframeBytes: Long
    )

    /**
     * Stages keyframes for [targetsOverrideUs], or for the default policy targets
     * (25%/50%/15% when duration is known, 2s/4s/1s otherwise).
     * Returns null when the layout is unsupported or malformed so callers can fall
     * back to the legacy head-truncation stager.
     */
    fun stage(
        fileSize: Long,
        reader: Mp4DurationProbe.RangeReader,
        destination: File,
        targetsOverrideUs: List<Long>? = null
    ): StageResult? {
        val result = try {
            stageInternal(fileSize, reader, destination, targetsOverrideUs)
        } catch (e: CancellationException) {
            destination.delete()
            throw e
        } catch (_: Exception) {
            null
        }
        if (result == null) destination.delete()
        return result
    }

    private fun stageInternal(
        fileSize: Long,
        reader: Mp4DurationProbe.RangeReader,
        destination: File,
        targetsOverrideUs: List<Long>?
    ): StageResult? {
        if (fileSize < MIN_BOX_HEADER) return null
        val cached = CachedRangeReader(reader, fileSize)
        val top = scanTopLevel(cached, fileSize) ?: return null
        val moov = top.moov ?: return null
        val track = parseVideoTrack(cached, moov) ?: return null
        if (track.timescale <= 0L) return null

        val sttsTotals = if (track.mdhdDuration > 0L) {
            null
        } else {
            sttsTotals(cached, track.stts) ?: return null
        }
        val durationTicks = if (track.mdhdDuration > 0L) {
            track.mdhdDuration
        } else {
            sttsTotals?.second ?: 0L
        }
        if (durationTicks <= 0L) return null
        val durationUs = ticksToUs(durationTicks, track.timescale)
        if (durationUs <= 0L) return null

        val targetsUs = targetsOverrideUs?.takeIf { it.isNotEmpty() }
            ?: defaultTargetsUs(durationUs)
        val targetTicks = targetsUs.map { usToTicksClamped(it, track.timescale, durationTicks) }
        val targetSamples = resolveTargetSamples(cached, track.stts, targetTicks)
            ?: return null
        val sampleIndices = targetSamples.map { it.sampleIndex }
        val syncSampleIndices = selectSyncSamples(cached, track.stss, sampleIndices)
            ?: return null
        val uniqueSync = syncSampleIndices.distinct().sorted()
        if (uniqueSync.isEmpty()) return null
        val minTargetBySync = HashMap<Long, Long>()
        val maxTargetBySync = HashMap<Long, Long>()
        for (index in syncSampleIndices.indices) {
            val sync = syncSampleIndices[index]
            val ticks = targetTicks[index]
            val currentMin = minTargetBySync[sync]
            if (currentMin == null || ticks < currentMin) minTargetBySync[sync] = ticks
            val currentMax = maxTargetBySync[sync]
            if (currentMax == null || ticks > currentMax) maxTargetBySync[sync] = ticks
        }
        val syntheticTicks = LongArray(uniqueSync.size)
        for (index in uniqueSync.indices) {
            val minTarget = minTargetBySync[uniqueSync[index]] ?: return null
            val maxTarget = maxTargetBySync[uniqueSync[index]] ?: return null
            val tick = if (index == 0) 0L else maxOf(syntheticTicks[index - 1] + 1L, minTarget)
            if (tick > maxTarget) return null
            syntheticTicks[index] = tick
        }

        val stszHeader = readStszHeader(cached, track.stsz) ?: return null
        val sampleCount = stszHeader.sampleCount
        if (sampleCount <= 0L) return null
        if (uniqueSync.any { it < 0L || it >= sampleCount }) return null

        val chunkCount = readChunkCount(cached, track.chunkOffsets) ?: return null
        val chunkLocations = mapSamplesToChunks(
            cached,
            track.stsc,
            chunkCount,
            uniqueSync
        ) ?: return null

        val chunkOffsets = HashMap<Long, Long>()
        val samples = ArrayList<SelectedSample>(uniqueSync.size)
        var totalKeyframeBytes = 0L
        for (index in uniqueSync.indices) {
            val location = chunkLocations[index]
            val chunkOffset = chunkOffsets.getOrPut(location.chunkIndex0) {
                readChunkOffset(
                    cached,
                    track.chunkOffsets,
                    track.chunkOffset64,
                    location.chunkIndex0
                ) ?: return null
            }
            val sampleLocation = resolveSampleLocation(
                cached,
                track.stsz,
                stszHeader,
                chunkOffset,
                location,
                sampleCount
            ) ?: return null
            if (!isInsideMdat(top.mdats, sampleLocation.fileOffset, sampleLocation.size)) {
                return null
            }
            totalKeyframeBytes += sampleLocation.size
            if (totalKeyframeBytes > MAX_TOTAL_KEYFRAME_BYTES) return null
            samples.add(
                SelectedSample(
                    fileOffset = sampleLocation.fileOffset,
                    size = sampleLocation.size,
                    sampleDescriptionIndex = location.sampleDescriptionIndex
                )
            )
        }

        val ftypBytes = readFtyp(cached, top.ftyp, fileSize) ?: return null
        val mdatHeaderSize = if (totalKeyframeBytes + 8L <= 0xFFFFFFFFL) 8 else 16
        val firstSampleOffset = ftypBytes.size.toLong() + mdatHeaderSize
        var runningOffset = firstSampleOffset
        val offsets = LongArray(samples.size)
        for (index in samples.indices) {
            offsets[index] = runningOffset
            runningOffset += samples[index].size
        }
        if (offsets.any { it > 0xFFFFFFFFL }) return null
        if (samples.any { it.sampleDescriptionIndex < 1L || it.sampleDescriptionIndex > track.stsdEntryCount }) {
            return null
        }

        val moovBytes = buildMoov(track, samples, offsets, syntheticTicks, durationTicks)
        if (moovBytes == null) {
            destination.delete()
            return null
        }
        val mdatHeader = buildMdatHeader(totalKeyframeBytes)
        FileOutputStream(destination).use { output ->
            output.write(ftypBytes)
            output.write(mdatHeader)
            for (sample in samples) {
                val bytes = cached.readDirectExact(sample.fileOffset, sample.size)
                    ?: error("short keyframe read")
                output.write(bytes)
            }
            output.write(moovBytes)
        }
        return StageResult(
            destinationBytes = destination.length(),
            durationUs = durationUs,
            targetsUs = targetsUs,
            keyframeCount = samples.size,
            keyframeBytes = totalKeyframeBytes
        )
    }

    private fun defaultTargetsUs(durationUs: Long): List<Long> {
        if (durationUs <= 0L) {
            return UNKNOWN_DURATION_TARGETS_US.toList()
        }
        val maxTimeUs = (durationUs - 1L).coerceAtLeast(0L)
        val minTimeUs = if (maxTimeUs > 0L) 1L else 0L
        val result = ArrayList<Long>(INDEXED_FRACTIONS_PER_THOUSAND.size)
        for (fraction in INDEXED_FRACTIONS_PER_THOUSAND) {
            val timeUs = ((durationUs * fraction) / 1000L).coerceIn(minTimeUs, maxTimeUs)
            if (timeUs !in result) result.add(timeUs)
        }
        return result
    }

    private fun usToTicksClamped(timeUs: Long, timescale: Long, durationTicks: Long): Long {
        val safeUs = timeUs.coerceAtLeast(0L)
        val ticks = if (safeUs > Long.MAX_VALUE / timescale) {
            Long.MAX_VALUE
        } else {
            (safeUs * timescale) / 1_000_000L
        }
        return ticks.coerceIn(0L, (durationTicks - 1L).coerceAtLeast(0L))
    }

    private fun ticksToUs(ticks: Long, timescale: Long): Long {
        if (timescale <= 0L || ticks <= 0L) return 0L
        val wholeSeconds = ticks / timescale
        val remainder = ticks % timescale
        return wholeSeconds * 1_000_000L + (remainder * 1_000_000L) / timescale
    }

    private data class Box(
        val type: String,
        val offset: Long,
        val headerSize: Int,
        val size: Long
    ) {
        val payloadStart: Long get() = offset + headerSize
        val end: Long get() = offset + size
        val payloadSize: Long get() = size - headerSize
    }

    private data class TopLevel(
        val ftyp: Box?,
        val moov: Box?,
        val mdats: List<Box>
    )

    private data class VideoTrack(
        val mvhdBytes: ByteArray,
        val tkhdBytes: ByteArray,
        val mdhdBytes: ByteArray,
        val hdlrBytes: ByteArray,
        val vmhdBytes: ByteArray?,
        val dinfBytes: ByteArray?,
        val stsdBytes: ByteArray,
        val stsdEntryCount: Long,
        val timescale: Long,
        val mdhdDuration: Long,
        val stts: Box,
        val stss: Box?,
        val stsc: Box,
        val stsz: Box,
        val chunkOffsets: Box,
        val chunkOffset64: Boolean
    )

    private data class SampleTime(
        val sampleIndex: Long,
        val decodeTicks: Long
    )

    private data class ChunkLocation(
        val chunkIndex0: Long,
        val sampleOffsetInChunk: Long,
        val chunkStartSample: Long,
        val sampleDescriptionIndex: Long
    )

    private data class SampleLocation(
        val fileOffset: Long,
        val size: Int
    )

    private data class StszHeader(
        val constantSize: Long,
        val sampleCount: Long
    )

    private data class SelectedSample(
        val fileOffset: Long,
        val size: Int,
        val sampleDescriptionIndex: Long
    )

    private class CachedRangeReader(
        private val delegate: Mp4DurationProbe.RangeReader,
        private val fileSize: Long
    ) {
        private var cacheStart = -1L
        private var cache = ByteArray(0)

        fun read(offset: Long, length: Int): ByteArray {
            if (length <= 0 || offset < 0L || offset >= fileSize) return ByteArray(0)
            val limited = minOf(length.toLong(), fileSize - offset).toInt()
            if (limited <= CACHE_WINDOW_BYTES) {
                if (cacheStart >= 0L &&
                    offset >= cacheStart &&
                    offset + limited <= cacheStart + cache.size
                ) {
                    val relative = (offset - cacheStart).toInt()
                    return cache.copyOfRange(relative, relative + limited)
                }
                val windowLength = minOf(CACHE_WINDOW_BYTES.toLong(), fileSize - offset).toInt()
                val data = delegate.read(offset, windowLength)
                cacheStart = offset
                cache = data
                val available = minOf(limited, data.size)
                return data.copyOfRange(0, available)
            }
            return delegate.read(offset, limited)
        }

        fun readExact(offset: Long, length: Int): ByteArray? {
            if (length < 0 || offset < 0L || offset > fileSize - length) return null
            if (length == 0) return ByteArray(0)
            val data = read(offset, length)
            return if (data.size == length) data else null
        }

        fun readDirectExact(offset: Long, length: Int): ByteArray? {
            if (length < 0 || offset < 0L || offset > fileSize - length) return null
            if (length == 0) return ByteArray(0)
            val data = delegate.read(offset, length)
            return if (data.size == length) data else null
        }
    }

    private fun scanTopLevel(reader: CachedRangeReader, fileSize: Long): TopLevel? {
        var offset = 0L
        var atoms = 0
        var ftyp: Box? = null
        var moov: Box? = null
        val mdats = ArrayList<Box>()
        while (offset + MIN_BOX_HEADER <= fileSize && atoms < MAX_TOP_LEVEL_ATOMS) {
            val box = parseBox(reader, offset, fileSize) ?: return null
            when (box.type) {
                "ftyp" -> if (ftyp == null) ftyp = box
                "moov" -> if (moov == null) moov = box
                "mdat" -> if (mdats.size < 64) mdats.add(box)
            }
            val next = box.end
            if (next <= offset) return null
            offset = next
            atoms++
        }
        if (moov == null) return null
        return TopLevel(ftyp, moov, mdats)
    }

    private fun parseBox(reader: CachedRangeReader, offset: Long, limit: Long): Box? {
        if (offset < 0L || offset + MIN_BOX_HEADER > limit) return null
        val headerLength = minOf(EXTENDED_BOX_HEADER.toLong(), limit - offset).toInt()
        val header = reader.readExact(offset, headerLength) ?: return null
        if (header.size < MIN_BOX_HEADER) return null
        val size32 = readUInt32(header, 0)
        val type = ascii(header, 4, 4)
        var headerSize = MIN_BOX_HEADER
        val size: Long
        when {
            size32 == 1L -> {
                if (header.size < EXTENDED_BOX_HEADER) return null
                size = readUInt64(header, 8) ?: return null
                headerSize = EXTENDED_BOX_HEADER
            }
            size32 == 0L -> size = limit - offset
            else -> size = size32
        }
        if (size < headerSize.toLong()) return null
        if (size > limit - offset) return null
        return Box(type, offset, headerSize, size)
    }

    private fun walkChildren(
        reader: CachedRangeReader,
        start: Long,
        end: Long,
        block: (Box) -> Boolean
    ): Boolean {
        var offset = start
        var count = 0
        while (offset < end) {
            if (end - offset < MIN_BOX_HEADER) return true
            if (count >= MAX_CHILD_BOXES) return false
            val child = parseBox(reader, offset, end) ?: return false
            if (!block(child)) return true
            val next = child.end
            if (next <= offset) return false
            offset = next
            count++
        }
        return offset == end
    }

    private fun readWholeBox(
        reader: CachedRangeReader,
        box: Box,
        maxBytes: Int
    ): ByteArray? {
        if (box.size < box.headerSize.toLong() || box.size > maxBytes.toLong()) return null
        return reader.readExact(box.offset, box.size.toInt())
    }

    private fun parseVideoTrack(reader: CachedRangeReader, moov: Box): VideoTrack? {
        var mvhdBox: Box? = null
        val trakBoxes = ArrayList<Box>()
        var fragmented = false
        val ok = walkChildren(reader, moov.payloadStart, moov.end) { box ->
            when (box.type) {
                "mvhd" -> if (mvhdBox == null) mvhdBox = box
                "trak" -> if (trakBoxes.size < 32) trakBoxes.add(box)
                "mvex" -> {
                    fragmented = true
                    return@walkChildren false
                }
                else -> {}
            }
            true
        }
        if (!ok || fragmented) return null
        val mvhd = mvhdBox ?: return null
        val mvhdBytes = readWholeBox(reader, mvhd, MAX_SMALL_BOX_BYTES) ?: return null
        for (trak in trakBoxes) {
            val track = parseSingleTrak(reader, trak, mvhdBytes)
            if (track != null) return track
        }
        return null
    }

    private fun parseSingleTrak(
        reader: CachedRangeReader,
        trak: Box,
        mvhdBytes: ByteArray
    ): VideoTrack? {
        var tkhd: Box? = null
        var mdia: Box? = null
        val trakOk = walkChildren(reader, trak.payloadStart, trak.end) { box ->
            when (box.type) {
                "tkhd" -> if (tkhd == null) tkhd = box
                "mdia" -> if (mdia == null) mdia = box
            }
            true
        }
        if (!trakOk) return null
        val tkhdBox = tkhd ?: return null
        val mdiaBox = mdia ?: return null

        var mdhd: Box? = null
        var hdlr: Box? = null
        var minf: Box? = null
        val mdiaOk = walkChildren(reader, mdiaBox.payloadStart, mdiaBox.end) { box ->
            when (box.type) {
                "mdhd" -> if (mdhd == null) mdhd = box
                "hdlr" -> if (hdlr == null) hdlr = box
                "minf" -> if (minf == null) minf = box
            }
            true
        }
        if (!mdiaOk) return null
        val mdhdBox = mdhd ?: return null
        val hdlrBox = hdlr ?: return null
        val minfBox = minf ?: return null

        if (hdlrBox.payloadSize < 12L) return null
        val hdlrHeader = reader.readExact(hdlrBox.payloadStart, 12) ?: return null
        if (ascii(hdlrHeader, 8, 4) != "vide") return null

        val tkhdBytes = readWholeBox(reader, tkhdBox, MAX_SMALL_BOX_BYTES) ?: return null
        val mdhdBytes = readWholeBox(reader, mdhdBox, MAX_SMALL_BOX_BYTES) ?: return null
        val hdlrBytes = readWholeBox(reader, hdlrBox, MAX_SMALL_BOX_BYTES) ?: return null
        val mdhdInfo = parseMdhd(mdhdBytes) ?: return null

        var stbl: Box? = null
        var vmhd: Box? = null
        var dinf: Box? = null
        val minfOk = walkChildren(reader, minfBox.payloadStart, minfBox.end) { box ->
            when (box.type) {
                "stbl" -> if (stbl == null) stbl = box
                "vmhd" -> if (vmhd == null) vmhd = box
                "dinf" -> if (dinf == null) dinf = box
            }
            true
        }
        if (!minfOk) return null
        val stblBox = stbl ?: return null
        val vmhdBytes = vmhd?.let { readWholeBox(reader, it, MAX_SMALL_BOX_BYTES) }
        val dinfBytes = dinf?.let { readWholeBox(reader, it, MAX_SMALL_BOX_BYTES) }

        var stsd: Box? = null
        var stts: Box? = null
        var stss: Box? = null
        var stsc: Box? = null
        var stsz: Box? = null
        var stco: Box? = null
        var co64: Box? = null
        val stblOk = walkChildren(reader, stblBox.payloadStart, stblBox.end) { box ->
            when (box.type) {
                "stsd" -> if (stsd == null) stsd = box
                "stts" -> if (stts == null) stts = box
                "stss" -> if (stss == null) stss = box
                "stsc" -> if (stsc == null) stsc = box
                "stsz" -> if (stsz == null) stsz = box
                "stco" -> if (stco == null) stco = box
                "co64" -> if (co64 == null) co64 = box
            }
            true
        }
        if (!stblOk) return null
        val stsdBox = stsd ?: return null
        val sttsBox = stts ?: return null
        val stscBox = stsc ?: return null
        val stszBox = stsz ?: return null
        val chunkBox = stco ?: co64 ?: return null
        val chunkOffset64 = stco == null

        if (stsdBox.payloadSize < 8L) return null
        val stsdHeader = reader.readExact(stsdBox.payloadStart, 8) ?: return null
        val stsdEntryCount = readUInt32(stsdHeader, 4)
        if (stsdEntryCount <= 0L) return null
        val stsdBytes = readWholeBox(reader, stsdBox, MAX_STSD_BYTES) ?: return null

        return VideoTrack(
            mvhdBytes = mvhdBytes,
            tkhdBytes = tkhdBytes,
            mdhdBytes = mdhdBytes,
            hdlrBytes = hdlrBytes,
            vmhdBytes = vmhdBytes,
            dinfBytes = dinfBytes,
            stsdBytes = stsdBytes,
            stsdEntryCount = stsdEntryCount,
            timescale = mdhdInfo.timescale,
            mdhdDuration = mdhdInfo.duration,
            stts = sttsBox,
            stss = stss,
            stsc = stscBox,
            stsz = stszBox,
            chunkOffsets = chunkBox,
            chunkOffset64 = chunkOffset64
        )
    }

    private data class MdhdInfo(
        val timescale: Long,
        val duration: Long
    )

    private fun parseMdhd(bytes: ByteArray): MdhdInfo? {
        if (bytes.size < MIN_BOX_HEADER + 4) return null
        val size32 = readUInt32(bytes, 0)
        val headerSize = if (size32 == 1L) EXTENDED_BOX_HEADER else MIN_BOX_HEADER
        if (bytes.size < headerSize + 20) return null
        val version = bytes[headerSize].toInt() and 0xFF
        val timescale: Long
        var duration: Long
        if (version == 1) {
            if (bytes.size < headerSize + 32) return null
            timescale = readUInt32(bytes, headerSize + 20)
            duration = readUInt64(bytes, headerSize + 24) ?: return null
        } else {
            timescale = readUInt32(bytes, headerSize + 12)
            duration = readUInt32(bytes, headerSize + 16)
            if (duration == 0xFFFFFFFFL) duration = 0L
        }
        if (timescale <= 0L) return null
        return MdhdInfo(timescale, duration)
    }

    private fun forEachSttsEntry(
        reader: CachedRangeReader,
        stts: Box,
        action: (count: Long, delta: Long) -> Boolean
    ): Boolean {
        if (stts.payloadSize < 8L) return false
        val header = reader.readExact(stts.payloadStart, 8) ?: return false
        val entryCount = readUInt32(header, 4)
        if (entryCount > (stts.payloadSize - 8L) / 8L) return false
        val entriesStart = stts.payloadStart + 8L
        val entriesPerChunk = (TABLE_CHUNK_BYTES / 8).toLong()
        var index = 0L
        while (index < entryCount) {
            val chunkEntries = minOf(entriesPerChunk, entryCount - index).toInt()
            val bytes = reader.readExact(
                entriesStart + index * 8L,
                chunkEntries * 8
            ) ?: return false
            for (i in 0 until chunkEntries) {
                val count = readUInt32(bytes, i * 8)
                val delta = readUInt32(bytes, i * 8 + 4)
                if (count > 0L && delta > 0L && count > Long.MAX_VALUE / delta) return false
                if (!action(count, delta)) return true
            }
            index += chunkEntries
        }
        return true
    }

    private fun sttsTotals(
        reader: CachedRangeReader,
        stts: Box
    ): Pair<Long, Long>? {
        var totalSamples = 0L
        var totalTicks = 0L
        val ok = forEachSttsEntry(reader, stts) { count, delta ->
            totalSamples += count
            totalTicks += count * delta
            true
        }
        if (!ok || totalSamples <= 0L || totalTicks <= 0L) return null
        return totalSamples to totalTicks
    }

    private fun resolveTargetSamples(
        reader: CachedRangeReader,
        stts: Box,
        targetTicks: List<Long>
    ): List<SampleTime>? {
        if (targetTicks.isEmpty()) return emptyList()
        val results = arrayOfNulls<SampleTime>(targetTicks.size)
        val order = targetTicks.indices.sortedBy { targetTicks[it] }
        var next = 0
        var sampleStart = 0L
        var timeStart = 0L
        var lastSampleIndex = 0L
        var lastDecodeTicks = 0L
        var sawEntry = false
        val ok = forEachSttsEntry(reader, stts) { count, delta ->
            if (count <= 0L) return@forEachSttsEntry true
            val endTime = timeStart + count * delta
            lastSampleIndex = sampleStart + count - 1L
            lastDecodeTicks = timeStart + (count - 1L) * delta
            sawEntry = true
            while (next < order.size && targetTicks[order[next]] < endTime) {
                val target = targetTicks[order[next]]
                val local = if (delta == 0L) {
                    0L
                } else {
                    ((target - timeStart).coerceAtLeast(0L) / delta)
                        .coerceAtMost(count - 1L)
                }
                results[order[next]] = SampleTime(
                    sampleIndex = sampleStart + local,
                    decodeTicks = timeStart + local * delta
                )
                next++
            }
            sampleStart += count
            timeStart = endTime
            next < order.size
        }
        if (!ok || !sawEntry) return null
        while (next < order.size) {
            results[order[next]] = SampleTime(lastSampleIndex, lastDecodeTicks)
            next++
        }
        val output = ArrayList<SampleTime>(results.size)
        for (item in results) {
            output.add(item ?: return null)
        }
        return output
    }

    private fun selectSyncSamples(
        reader: CachedRangeReader,
        stss: Box?,
        targetSamples: List<Long>
    ): List<Long>? {
        if (targetSamples.isEmpty()) return emptyList()
        if (stss == null) return targetSamples
        if (stss.payloadSize < 8L) return null
        val header = reader.readExact(stss.payloadStart, 8) ?: return null
        val entryCount = readUInt32(header, 4)
        if (entryCount <= 0L) return null
        if (entryCount > (stss.payloadSize - 8L) / 4L) return null
        val targetNums = targetSamples.map { it + 1L }
        val maxTarget = targetNums.maxOrNull() ?: return emptyList()
        val resolved = LongArray(targetNums.size) { -1L }
        var firstSync = -1L
        var lastSync = -1L
        val entriesStart = stss.payloadStart + 8L
        val entriesPerChunk = (TABLE_CHUNK_BYTES / 4).toLong()
        var index = 0L
        var stop = false
        while (index < entryCount && !stop) {
            val chunkEntries = minOf(entriesPerChunk, entryCount - index).toInt()
            val bytes = reader.readExact(
                entriesStart + index * 4L,
                chunkEntries * 4
            ) ?: return null
            for (i in 0 until chunkEntries) {
                val syncNum = readUInt32(bytes, i * 4)
                if (syncNum <= 0L) return null
                if (firstSync < 0L) firstSync = syncNum
                if (lastSync >= 0L && syncNum <= lastSync) return null
                lastSync = syncNum
                for (targetIndex in targetNums.indices) {
                    if (syncNum <= targetNums[targetIndex]) {
                        resolved[targetIndex] = syncNum
                    }
                }
                if (syncNum > maxTarget) {
                    stop = true
                    break
                }
            }
            index += chunkEntries
        }
        val output = ArrayList<Long>(resolved.size)
        for (value in resolved) {
            val syncNum = if (value > 0L) value else firstSync
            if (syncNum <= 0L) return null
            output.add(syncNum - 1L)
        }
        return output
    }

    private fun mapSamplesToChunks(
        reader: CachedRangeReader,
        stsc: Box,
        chunkCount: Long,
        sampleIndices: List<Long>
    ): List<ChunkLocation>? {
        if (sampleIndices.isEmpty()) return emptyList()
        if (stsc.payloadSize < 8L) return null
        val header = reader.readExact(stsc.payloadStart, 8) ?: return null
        val entryCount = readUInt32(header, 4)
        if (entryCount <= 0L || entryCount > MAX_STSC_ENTRIES) return null
        if (entryCount > (stsc.payloadSize - 8L) / 12L) return null
        val entries = reader.readExact(
            stsc.payloadStart + 8L,
            (entryCount * 12L).toInt()
        ) ?: return null

        val results = arrayOfNulls<ChunkLocation>(sampleIndices.size)
        val order = sampleIndices.indices.sortedBy { sampleIndices[it] }
        var next = 0
        var cumulativeSamples = 0L

        fun processRun(
            firstChunk: Long,
            samplesPerChunk: Long,
            descriptionIndex: Long,
            nextFirstChunk: Long
        ): Boolean {
            val rangeEndChunk = minOf(nextFirstChunk - 1L, chunkCount)
            if (rangeEndChunk < firstChunk) return true
            val chunksInRange = rangeEndChunk - firstChunk + 1L
            if (chunksInRange > Long.MAX_VALUE / samplesPerChunk) return false
            val rangeSamples = chunksInRange * samplesPerChunk
            if (rangeSamples > Long.MAX_VALUE - cumulativeSamples) return false
            val rangeEndSample = cumulativeSamples + rangeSamples
            while (next < order.size && sampleIndices[order[next]] < rangeEndSample) {
                val sampleIndex = sampleIndices[order[next]]
                if (sampleIndex < cumulativeSamples) return false
                val local = sampleIndex - cumulativeSamples
                if (local < 0L) return false
                val chunkInRange = local / samplesPerChunk
                val sampleInChunk = local % samplesPerChunk
                results[order[next]] = ChunkLocation(
                    chunkIndex0 = (firstChunk - 1L) + chunkInRange,
                    sampleOffsetInChunk = sampleInChunk,
                    chunkStartSample = cumulativeSamples + chunkInRange * samplesPerChunk,
                    sampleDescriptionIndex = descriptionIndex
                )
                next++
            }
            cumulativeSamples = rangeEndSample
            return true
        }

        var prevFirstChunk = -1L
        var prevSamplesPerChunk = 0L
        var prevDescription = 0L
        for (i in 0 until entryCount.toInt()) {
            val firstChunk = readUInt32(entries, i * 12)
            val samplesPerChunk = readUInt32(entries, i * 12 + 4)
            val descriptionIndex = readUInt32(entries, i * 12 + 8)
            if (firstChunk < 1L || firstChunk > chunkCount) return null
            if (samplesPerChunk <= 0L || descriptionIndex <= 0L) return null
            if (i == 0 && firstChunk != 1L) return null
            if (i > 0) {
                if (firstChunk <= prevFirstChunk) return null
                if (!processRun(
                        prevFirstChunk,
                        prevSamplesPerChunk,
                        prevDescription,
                        firstChunk
                    )
                ) {
                    return null
                }
                if (next >= order.size) return finishChunks(results)
            }
            prevFirstChunk = firstChunk
            prevSamplesPerChunk = samplesPerChunk
            prevDescription = descriptionIndex
        }
        if (!processRun(
                prevFirstChunk,
                prevSamplesPerChunk,
                prevDescription,
                Long.MAX_VALUE
            )
        ) {
            return null
        }
        if (next < order.size) return null
        return finishChunks(results)
    }

    private fun finishChunks(results: Array<ChunkLocation?>): List<ChunkLocation>? {
        val output = ArrayList<ChunkLocation>(results.size)
        for (item in results) {
            output.add(item ?: return null)
        }
        return output
    }

    private fun readChunkCount(reader: CachedRangeReader, chunkOffsets: Box): Long? {
        if (chunkOffsets.payloadSize < 8L) return null
        val header = reader.readExact(chunkOffsets.payloadStart, 8) ?: return null
        val count = readUInt32(header, 4)
        if (count <= 0L) return null
        val entrySize = if (chunkOffsets.type == "co64") 8L else 4L
        if (count > (chunkOffsets.payloadSize - 8L) / entrySize) return null
        return count
    }

    private fun readChunkOffset(
        reader: CachedRangeReader,
        chunkOffsets: Box,
        is64: Boolean,
        chunkIndex0: Long
    ): Long? {
        if (chunkOffsets.payloadSize < 8L) return null
        val header = reader.readExact(chunkOffsets.payloadStart, 8) ?: return null
        val count = readUInt32(header, 4)
        if (chunkIndex0 < 0L || chunkIndex0 >= count) return null
        val entrySize = if (is64) 8 else 4
        if (count > (chunkOffsets.payloadSize - 8L) / entrySize.toLong()) return null
        val entryOffset = chunkOffsets.payloadStart + 8L + chunkIndex0 * entrySize.toLong()
        val bytes = reader.readExact(entryOffset, entrySize) ?: return null
        return if (is64) readUInt64(bytes, 0) else readUInt32(bytes, 0)
    }

    private fun readStszHeader(
        reader: CachedRangeReader,
        stsz: Box
    ): StszHeader? {
        if (stsz.payloadSize < 12L) return null
        val header = reader.readExact(stsz.payloadStart, 12) ?: return null
        val constantSize = readUInt32(header, 4)
        val sampleCount = readUInt32(header, 8)
        if (sampleCount <= 0L) return null
        if (constantSize == 0L) {
            if (sampleCount > (stsz.payloadSize - 12L) / 4L) return null
        } else if (constantSize > MAX_SAMPLE_BYTES) {
            return null
        }
        return StszHeader(constantSize, sampleCount)
    }

    private fun resolveSampleLocation(
        reader: CachedRangeReader,
        stsz: Box,
        header: StszHeader,
        chunkOffset: Long,
        location: ChunkLocation,
        sampleCount: Long
    ): SampleLocation? {
        val sampleIndex = location.chunkStartSample + location.sampleOffsetInChunk
        if (sampleIndex < 0L || sampleIndex >= sampleCount) return null
        val size: Long
        val offsetInChunk: Long
        val constantSize = header.constantSize
        if (constantSize > 0L) {
            size = constantSize
            if (location.sampleOffsetInChunk > Long.MAX_VALUE / constantSize) return null
            offsetInChunk = location.sampleOffsetInChunk * constantSize
        } else {
            val count = location.sampleOffsetInChunk + 1L
            if (count <= 0L || count > MAX_STSZ_CHUNK_ENTRIES) return null
            val entriesOffset = stsz.payloadStart + 12L + location.chunkStartSample * 4L
            val entryBytes = reader.readExact(entriesOffset, (count * 4L).toInt())
                ?: return null
            var running = 0L
            var targetSize = 0L
            for (i in 0 until count.toInt()) {
                val sampleSize = readUInt32(entryBytes, i * 4)
                if (i == count.toInt() - 1) {
                    targetSize = sampleSize
                } else {
                    if (running > Long.MAX_VALUE - sampleSize) return null
                    running += sampleSize
                }
            }
            if (targetSize <= 0L || targetSize > MAX_SAMPLE_BYTES) return null
            if (targetSize > Int.MAX_VALUE) return null
            size = targetSize
            offsetInChunk = running
        }
        if (size <= 0L || size > MAX_SAMPLE_BYTES || size > Int.MAX_VALUE) return null
        if (chunkOffset < 0L || offsetInChunk > Long.MAX_VALUE - chunkOffset) return null
        val fileOffset = chunkOffset + offsetInChunk
        if (fileOffset > Long.MAX_VALUE - size) return null
        return SampleLocation(fileOffset, size.toInt())
    }

    private fun isInsideMdat(mdats: List<Box>, offset: Long, size: Int): Boolean {
        if (mdats.isEmpty() || offset < 0L || size <= 0) return false
        val endOffset = offset + size.toLong()
        if (endOffset <= offset) return false
        return mdats.any { box ->
            offset >= box.payloadStart && endOffset <= box.end
        }
    }

    private fun readFtyp(
        reader: CachedRangeReader,
        ftyp: Box?,
        fileSize: Long
    ): ByteArray? {
        if (ftyp != null) {
            if (ftyp.size < MIN_BOX_HEADER || ftyp.size > MAX_FTYP_BYTES) return null
            val bytes = reader.readExact(ftyp.offset, ftyp.size.toInt()) ?: return null
            if (ascii(bytes, 4, 4) != "ftyp") return null
            return bytes
        }
        if (fileSize <= 0L) return null
        val payload = ByteArray(20)
        writeAscii(payload, 0, "isom")
        writeUInt32(payload, 4, 512L)
        writeAscii(payload, 8, "isom")
        writeAscii(payload, 12, "iso2")
        writeAscii(payload, 16, "mp41")
        return boxBytes("ftyp", payload)
    }

    private fun buildMoov(
        track: VideoTrack,
        samples: List<SelectedSample>,
        offsets: LongArray,
        syntheticTicks: LongArray,
        durationTicks: Long
    ): ByteArray? {
        if (samples.isEmpty() ||
            offsets.size != samples.size ||
            syntheticTicks.size != samples.size
        ) {
            return null
        }
        val deltas = LongArray(samples.size)
        for (index in samples.indices) {
            val delta: Long
            if (index + 1 < samples.size) {
                delta = syntheticTicks[index + 1] - syntheticTicks[index]
                if (delta <= 0L) return null
            } else {
                val remaining = durationTicks - syntheticTicks[index]
                delta = if (remaining > 0L) remaining else 1L
            }
            if (delta <= 0L || delta > 0xFFFFFFFFL) return null
            deltas[index] = delta
        }

        val sttsCounts = ArrayList<LongArray>()
        for (delta in deltas) {
            if (sttsCounts.isNotEmpty() && sttsCounts.last()[1] == delta) {
                sttsCounts.last()[0]++
            } else {
                sttsCounts.add(longArrayOf(1L, delta))
            }
        }
        val sttsPayload = ByteArray(8 + sttsCounts.size * 8)
        writeUInt32(sttsPayload, 0, 0L)
        writeUInt32(sttsPayload, 4, sttsCounts.size.toLong())
        for (index in sttsCounts.indices) {
            writeUInt32(sttsPayload, 8 + index * 8, sttsCounts[index][0])
            writeUInt32(sttsPayload, 12 + index * 8, sttsCounts[index][1])
        }

        val stssPayload = ByteArray(8 + samples.size * 4)
        writeUInt32(stssPayload, 0, 0L)
        writeUInt32(stssPayload, 4, samples.size.toLong())
        for (index in samples.indices) {
            writeUInt32(stssPayload, 8 + index * 4, index + 1L)
        }

        val stscEntries = ArrayList<LongArray>()
        for (index in samples.indices) {
            val description = samples[index].sampleDescriptionIndex
            if (index == 0 || description != samples[index - 1].sampleDescriptionIndex) {
                stscEntries.add(longArrayOf(index + 1L, 1L, description))
            }
        }
        val stscPayload = ByteArray(8 + stscEntries.size * 12)
        writeUInt32(stscPayload, 0, 0L)
        writeUInt32(stscPayload, 4, stscEntries.size.toLong())
        for (index in stscEntries.indices) {
            writeUInt32(stscPayload, 8 + index * 12, stscEntries[index][0])
            writeUInt32(stscPayload, 12 + index * 12, stscEntries[index][1])
            writeUInt32(stscPayload, 16 + index * 12, stscEntries[index][2])
        }

        val stszPayload = ByteArray(12 + samples.size * 4)
        writeUInt32(stszPayload, 0, 0L)
        writeUInt32(stszPayload, 4, 0L)
        writeUInt32(stszPayload, 8, samples.size.toLong())
        for (index in samples.indices) {
            writeUInt32(stszPayload, 12 + index * 4, samples[index].size.toLong())
        }

        val stcoPayload = ByteArray(8 + offsets.size * 4)
        writeUInt32(stcoPayload, 0, 0L)
        writeUInt32(stcoPayload, 4, offsets.size.toLong())
        for (index in offsets.indices) {
            writeUInt32(stcoPayload, 8 + index * 4, offsets[index])
        }

        val stblPayload = concat(
            track.stsdBytes,
            boxBytes("stts", sttsPayload),
            boxBytes("stss", stssPayload),
            boxBytes("stsc", stscPayload),
            boxBytes("stsz", stszPayload),
            boxBytes("stco", stcoPayload)
        )
        val stblBox = boxBytes("stbl", stblPayload)
        val vmhdBytes = track.vmhdBytes ?: defaultVmhdBox()
        val dinfBytes = track.dinfBytes ?: defaultDinfBox()
        val minfBox = boxBytes("minf", concat(vmhdBytes, dinfBytes, stblBox))
        val mdiaBox = boxBytes(
            "mdia",
            concat(track.mdhdBytes, track.hdlrBytes, minfBox)
        )
        val trakBox = boxBytes("trak", concat(track.tkhdBytes, mdiaBox))
        return boxBytes("moov", concat(track.mvhdBytes, trakBox))
    }

    private fun defaultVmhdBox(): ByteArray {
        val payload = ByteArray(12)
        writeUInt32(payload, 0, 1L)
        return boxBytes("vmhd", payload)
    }

    private fun defaultDinfBox(): ByteArray {
        val url = boxBytes("url ", byteArrayOf(0, 0, 0, 1))
        val drefPayload = ByteArray(8 + url.size)
        writeUInt32(drefPayload, 0, 0L)
        writeUInt32(drefPayload, 4, 1L)
        url.copyInto(drefPayload, 8)
        return boxBytes("dinf", boxBytes("dref", drefPayload))
    }

    private fun buildMdatHeader(payloadBytes: Long): ByteArray {
        val total = payloadBytes + 8L
        if (total <= 0xFFFFFFFFL) {
            val header = ByteArray(8)
            writeUInt32(header, 0, total)
            writeAscii(header, 4, "mdat")
            return header
        }
        val header = ByteArray(16)
        writeUInt32(header, 0, 1L)
        writeAscii(header, 4, "mdat")
        writeUInt64(header, 8, payloadBytes + 16L)
        return header
    }

    private fun boxBytes(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        val output = ByteArray(total)
        writeUInt32(output, 0, total.toLong())
        writeAscii(output, 4, type)
        payload.copyInto(output, 8)
        return output
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        var total = 0
        for (part in parts) total += part.size
        val output = ByteArray(total)
        var offset = 0
        for (part in parts) {
            part.copyInto(output, offset)
            offset += part.size
        }
        return output
    }

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String {
        return String(bytes, offset, length, Charsets.ISO_8859_1)
    }

    private fun writeAscii(bytes: ByteArray, offset: Int, value: String) {
        for (index in value.indices) {
            bytes[offset + index] = value[index].code.toByte()
        }
    }

    private fun readUInt32(bytes: ByteArray, offset: Int): Long {
        return ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)
    }

    private fun readUInt64(bytes: ByteArray, offset: Int): Long? {
        if (offset + 8 > bytes.size) return null
        if (bytes[offset].toInt() and 0x80 != 0) return null
        var value = 0L
        for (index in 0 until 8) {
            value = (value shl 8) or (bytes[offset + index].toLong() and 0xFF)
        }
        return value
    }

    private fun writeUInt32(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = (value ushr 24).toByte()
        bytes[offset + 1] = (value ushr 16).toByte()
        bytes[offset + 2] = (value ushr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }

    private fun writeUInt64(bytes: ByteArray, offset: Int, value: Long) {
        for (index in 0 until 8) {
            bytes[offset + index] = (value ushr (56 - index * 8)).toByte()
        }
    }
}

