package dev.weixiao.wxfilemanager.utils

import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CancellationException

/**
 * Locates keyframes near target timeline fractions for unindexed MPEG-TS streams
 * using small SMB range windows instead of letting MediaMetadataRetriever scan the
 * stream linearly to 25%. Selected GOPs are rewritten into a small local TS slice
 * with a consistent synthetic timeline for FFmpeg extraction.
 */
object MpegTsKeyframeStager {
    const val TS_PACKET_SIZE = 188
    const val WINDOW_BYTES = 4 * 1024 * 1024
    internal const val MAX_READ_BYTES = 25_600_000L
    private const val TS_SYNC_BYTE = 0x47
    private const val PTS_CLOCK_HZ = 90_000L
    private const val PTS_MASK = (1L shl 33) - 1L
    private const val HEAD_BYTES = 64 * 1024
    private const val HEAD_FALLBACK_BYTES = 1024 * 1024
    private const val MAX_ROUNDS_PER_TARGET = 3
    private const val SYNTHETIC_MARGIN_TICKS = 9_000L
    private const val TARGET_TOLERANCE_TICKS = 15L * PTS_CLOCK_HZ
    private const val MAX_PES_SCAN_BYTES = 64 * 1024
    private const val MAX_GOP_BYTES = 8 * 1024 * 1024
    private const val MAX_KEYFRAMES = 8
    private val DEFAULT_TARGET_PERMILLE = intArrayOf(250, 500, 150)

    data class StagedSlice(
        val file: File,
        val durationOverrideUs: Long,
        val originalDurationUs: Long,
        val keyframeCount: Int,
        val targetsPermille: List<Int>,
        val keyframeOffsets: List<Long>,
        val keyframePtsTicks: List<Long>,
        val sliceBytes: Long,
        val rounds: Int,
        val bytesRead: Long
    )

    data class PmtStream(
        val videoPid: Int,
        val streamType: Int
    )

    data class PsiSection(
        val packets: List<ByteArray>,
        val section: ByteArray
    )

    private data class ProgramInfo(
        val patPackets: List<ByteArray>,
        val pmtPackets: List<ByteArray>,
        val patPid: Int,
        val pmtPid: Int,
        val videoPid: Int,
        val streamType: Int
    )

    private data class WindowKeyframe(
        val offsetRel: Int,
        val offsetAbs: Long,
        val ptsAbs: Long,
        val dtsAbs: Long,
        val ptsOffsetTicks: Long,
        val reorderTicks: Long
    )

    private data class WindowAnalysis(
        val firstPtsOffsetTicks: Long?,
        val lastPtsOffsetTicks: Long?,
        val keyframes: List<WindowKeyframe>
    )

    private data class LocatedKeyframe(
        val keyframe: WindowKeyframe,
        val gopSpanTicks: Long,
        val gopVideoPackets: ByteArray,
        val roundsUsed: Int,
        val readBytesUsed: Long
    )

    private data class SelectedKeyframe(
        val located: LocatedKeyframe,
        val targetsPermille: MutableList<Int> = ArrayList()
    )

    private data class SliceKeyframe(
        val located: LocatedKeyframe,
        val targetsPermille: List<Int>,
        val syntheticPtsTicks: Long,
        val syntheticDtsTicks: Long
    )

    fun stage(
        fileSize: Long,
        reader: MpegTsDurationProbe.RangeReader,
        destination: File,
        targetPermilleOverride: IntArray? = null,
        probe: MpegTsDurationProbe.ProbeDetails? = null
    ): StagedSlice? {
        val result = try {
            stageInternal(fileSize, reader, destination, targetPermilleOverride, probe)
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
        reader: MpegTsDurationProbe.RangeReader,
        destination: File,
        targetPermilleOverride: IntArray?,
        providedProbe: MpegTsDurationProbe.ProbeDetails?
    ): StagedSlice? {
        if (fileSize < TS_PACKET_SIZE * 3L) return null
        val budget = BudgetReader(reader, fileSize)
        val sniff = budget.read(0L, minOf(4_096L, fileSize).toInt())
        val alignment = findSyncAlignment(sniff) ?: return null
        val probe = providedProbe ?: MpegTsDurationProbe.probeDetails(
            fileSize,
            MpegTsDurationProbe.RangeReader { offset, length ->
                budget.read(offset, length)
            }
        )
        if (!probe.isMpegTs || probe.durationUs <= 0L || probe.durationTicks <= 0L) {
            return null
        }

        var head = budget.read(0L, minOf(HEAD_BYTES.toLong(), fileSize).toInt())
        var program = parseProgram(head, alignment)
        if (program == null && fileSize > HEAD_BYTES) {
            head = budget.read(0L, minOf(HEAD_FALLBACK_BYTES.toLong(), fileSize).toInt())
            program = parseProgram(head, alignment)
        }
        val programInfo = program ?: return null

        val targets = (targetPermilleOverride ?: DEFAULT_TARGET_PERMILLE)
            .filter { it in 1..999 }
            .ifEmpty { return null }
        val selected = LinkedHashMap<Long, SelectedKeyframe>()
        var totalRounds = 0
        for (permille in targets) {
            if (!budget.canRead(WINDOW_BYTES)) break
            val located = locateTarget(
                permille = permille,
                budget = budget,
                fileSize = fileSize,
                alignment = alignment,
                program = programInfo,
                durationTicks = probe.durationTicks,
                firstPts = probe.firstPts
            ) ?: continue
            totalRounds += located.roundsUsed
            val existing = selected[located.keyframe.offsetAbs]
            if (existing != null) {
                existing.targetsPermille.add(permille)
            } else if (selected.size < MAX_KEYFRAMES) {
                val entry = SelectedKeyframe(located)
                entry.targetsPermille.add(permille)
                selected[located.keyframe.offsetAbs] = entry
            }
        }
        if (selected.isEmpty()) return null

        val ordered = selected.values.sortedBy { it.located.keyframe.ptsOffsetTicks }
        val sliceKeyframes = assignSyntheticTimeline(ordered, probe.durationTicks)
        if (sliceKeyframes.isEmpty()) return null

        val singleKeyframe = sliceKeyframes.size == 1
        val durationOverrideTicks = if (singleKeyframe) {
            val span = sliceKeyframes[0].located.gopSpanTicks
            if (span <= 0L) return null
            span
        } else {
            probe.durationTicks
        }
        if (!writeSlice(destination, programInfo, sliceKeyframes, probe.firstPts)) {
            return null
        }
        val durationOverrideUs = ticksToUs(durationOverrideTicks)
        if (durationOverrideUs <= 0L) return null

        return StagedSlice(
            file = destination,
            durationOverrideUs = durationOverrideUs,
            originalDurationUs = probe.durationUs,
            keyframeCount = sliceKeyframes.size,
            targetsPermille = targets,
            keyframeOffsets = sliceKeyframes.map { it.located.keyframe.offsetAbs },
            keyframePtsTicks = sliceKeyframes.map { it.syntheticPtsTicks },
            sliceBytes = destination.length(),
            rounds = totalRounds,
            bytesRead = budget.bytesRead
        )
    }

    private class BudgetReader(
        private val delegate: MpegTsDurationProbe.RangeReader,
        private val fileSize: Long
    ) {
        var bytesRead = 0L
            private set

        fun canRead(length: Int): Boolean = bytesRead + length <= MAX_READ_BYTES

        fun read(offset: Long, length: Int): ByteArray {
            if (length <= 0 || offset < 0L || offset >= fileSize) return ByteArray(0)
            val clamped = minOf(length.toLong(), fileSize - offset).toInt()
            if (clamped <= 0 || bytesRead + clamped > MAX_READ_BYTES) return ByteArray(0)
            val data = delegate.read(offset, clamped)
            bytesRead += data.size.toLong()
            return data
        }
    }

    private fun findSyncAlignment(bytes: ByteArray): Int? {
        if (bytes.size < TS_PACKET_SIZE * 3) return null
        val limit = minOf(TS_PACKET_SIZE - 1, bytes.size - TS_PACKET_SIZE * 3)
        for (offset in 0..limit) {
            if (bytes[offset] == TS_SYNC_BYTE.toByte() &&
                bytes[offset + TS_PACKET_SIZE] == TS_SYNC_BYTE.toByte() &&
                bytes[offset + TS_PACKET_SIZE * 2] == TS_SYNC_BYTE.toByte()
            ) {
                return offset
            }
        }
        return null
    }

    private fun parseProgram(head: ByteArray, alignment: Int): ProgramInfo? {
        val pat = collectPsiSection(head, alignment, 0) { it == 0x00 } ?: return null
        val pmtPid = parsePatPmtPid(pat.section) ?: return null
        val pmt = collectPsiSection(head, alignment, pmtPid) { it == 0x02 } ?: return null
        val stream = parsePmtVideoStream(pmt.section) ?: return null
        return ProgramInfo(
            patPackets = pat.packets,
            pmtPackets = pmt.packets,
            patPid = 0,
            pmtPid = pmtPid,
            videoPid = stream.videoPid,
            streamType = stream.streamType
        )
    }

    internal fun parsePatPmtPid(section: ByteArray): Int? {
        if (section.size < 12 || (section[0].toInt() and 0xFF) != 0x00) return null
        val sectionLength = ((section[1].toInt() and 0x0F) shl 8) or
            (section[2].toInt() and 0xFF)
        val end = minOf(section.size, 3 + sectionLength - 4)
        var offset = 8
        while (offset + 4 <= end) {
            val program = ((section[offset].toInt() and 0xFF) shl 8) or
                (section[offset + 1].toInt() and 0xFF)
            val pid = ((section[offset + 2].toInt() and 0x1F) shl 8) or
                (section[offset + 3].toInt() and 0xFF)
            if (program != 0) return pid
            offset += 4
        }
        return null
    }

    internal fun parsePmtVideoStream(section: ByteArray): PmtStream? {
        if (section.size < 16 || (section[0].toInt() and 0xFF) != 0x02) return null
        val sectionLength = ((section[1].toInt() and 0x0F) shl 8) or
            (section[2].toInt() and 0xFF)
        val end = minOf(section.size, 3 + sectionLength - 4)
        val programInfoLength = ((section[10].toInt() and 0x0F) shl 8) or
            (section[11].toInt() and 0xFF)
        var offset = 12 + programInfoLength
        while (offset + 5 <= end) {
            val streamType = section[offset].toInt() and 0xFF
            val pid = ((section[offset + 1].toInt() and 0x1F) shl 8) or
                (section[offset + 2].toInt() and 0xFF)
            val esInfoLength = ((section[offset + 3].toInt() and 0x0F) shl 8) or
                (section[offset + 4].toInt() and 0xFF)
            if (streamType == 0x1B || streamType == 0x24) {
                return PmtStream(pid, streamType)
            }
            offset += 5 + esInfoLength
        }
        return null
    }

    internal data class PacketInfo(
        val pid: Int,
        val pusi: Boolean,
        val afc: Int,
        val payloadOffset: Int,
        val hasPayload: Boolean
    )

    internal data class PesHeader(
        val pts: Long?,
        val dts: Long?,
        val headerLength: Int
    )

    private data class PesMeta(
        val offsetAbs: Long,
        val ptsAbs: Long?,
        val dtsAbs: Long?,
        val keyframe: Boolean
    )

    internal fun parsePacketInfo(bytes: ByteArray, offset: Int): PacketInfo? {
        if (offset < 0 || offset + TS_PACKET_SIZE > bytes.size) return null
        if (bytes[offset] != TS_SYNC_BYTE.toByte()) return null
        val pid = ((bytes[offset + 1].toInt() and 0x1F) shl 8) or
            (bytes[offset + 2].toInt() and 0xFF)
        val pusi = (bytes[offset + 1].toInt() and 0x40) != 0
        val afc = (bytes[offset + 3].toInt() ushr 4) and 0x03
        var payloadOffset = 4
        if ((afc and 2) != 0) {
            val adaptationLength = bytes[offset + 4].toInt() and 0xFF
            payloadOffset += 1 + adaptationLength
        }
        if (payloadOffset > TS_PACKET_SIZE) payloadOffset = TS_PACKET_SIZE
        val hasPayload = (afc and 1) != 0 && payloadOffset < TS_PACKET_SIZE
        return PacketInfo(pid, pusi, afc, payloadOffset, hasPayload)
    }

    internal fun parsePesHeader(payload: ByteArray, start: Int, end: Int): PesHeader? {
        if (start + 9 > end) return null
        if (payload[start] != 0.toByte() ||
            payload[start + 1] != 0.toByte() ||
            payload[start + 2] != 1.toByte()
        ) {
            return null
        }
        val flags = payload[start + 7].toInt() and 0xFF
        val headerLength = payload[start + 8].toInt() and 0xFF
        var pos = start + 9
        var pts: Long? = null
        var dts: Long? = null
        if ((flags and 0x80) != 0 && pos + 5 <= end) {
            pts = readPts5(payload, pos)
            pos += 5
        }
        if ((flags and 0x40) != 0 && pos + 5 <= end) {
            dts = readPts5(payload, pos)
        }
        if (dts == null) dts = pts
        return PesHeader(pts, dts, headerLength)
    }

    private fun collectPsiSection(
        bytes: ByteArray,
        alignment: Int,
        pid: Int,
        acceptTableId: (Int) -> Boolean
    ): PsiSection? {
        val packets = ArrayList<ByteArray>()
        var section: ByteArray? = null
        var expected = 0
        var collected = 0
        var pos = alignment
        while (pos + TS_PACKET_SIZE <= bytes.size) {
            val info = parsePacketInfo(bytes, pos)
            if (info != null && info.pid == pid) {
                val packet = bytes.copyOfRange(pos, pos + TS_PACKET_SIZE)
                if (info.pusi && info.hasPayload) {
                    val payloadStart = pos + info.payloadOffset
                    if (payloadStart + 3 <= pos + TS_PACKET_SIZE) {
                        val pointer = bytes[payloadStart].toInt() and 0xFF
                        val sectionStart = payloadStart + 1 + pointer
                        if (sectionStart + 3 <= pos + TS_PACKET_SIZE &&
                            acceptTableId(bytes[sectionStart].toInt() and 0xFF)
                        ) {
                            val sectionLength =
                                ((bytes[sectionStart + 1].toInt() and 0x0F) shl 8) or
                                    (bytes[sectionStart + 2].toInt() and 0xFF)
                            val total = 3 + sectionLength
                            if (total in 3..4096) {
                                val out = ByteArray(total)
                                val packetEnd = pos + TS_PACKET_SIZE
                                val copyLength = minOf(total, packetEnd - sectionStart)
                                bytes.copyInto(out, 0, sectionStart, sectionStart + copyLength)
                                packets.clear()
                                packets.add(packet)
                                if (copyLength == total) return PsiSection(packets, out)
                                section = out
                                expected = total
                                collected = copyLength
                            }
                        }
                    }
                } else if (section != null && info.hasPayload) {
                    val payloadStart = pos + info.payloadOffset
                    val packetEnd = pos + TS_PACKET_SIZE
                    val copyLength = minOf(expected - collected, packetEnd - payloadStart)
                    if (copyLength > 0) {
                        bytes.copyInto(section, collected, payloadStart, payloadStart + copyLength)
                        collected += copyLength
                        packets.add(packet)
                        if (collected >= expected) {
                            return PsiSection(packets, section)
                        }
                    }
                }
            }
            pos += TS_PACKET_SIZE
        }
        return null
    }

    private fun readPts5(bytes: ByteArray, offset: Int): Long? {
        if (offset + 5 > bytes.size) return null
        val b0 = bytes[offset].toLong() and 0xFF
        val b1 = bytes[offset + 1].toLong() and 0xFF
        val b2 = bytes[offset + 2].toLong() and 0xFF
        val b3 = bytes[offset + 3].toLong() and 0xFF
        val b4 = bytes[offset + 4].toLong() and 0xFF
        if ((b0 and 1L) == 0L || (b2 and 1L) == 0L || (b4 and 1L) == 0L) return null
        return (((b0 ushr 1) and 0x07L) shl 30) or
            (b1 shl 22) or
            ((b2 ushr 1) shl 15) or
            (b3 shl 7) or
            (b4 ushr 1)
    }

    private fun writePts5(bytes: ByteArray, offset: Int, value: Long) {
        val prefix = bytes[offset].toInt() and 0xF0
        val v = value and PTS_MASK
        bytes[offset] = (prefix or
            ((((v ushr 30) and 0x07L).toInt()) shl 1) or 1).toByte()
        bytes[offset + 1] = ((v ushr 22) and 0xFFL).toByte()
        bytes[offset + 2] = ((((v ushr 15) and 0x7FL).toInt() shl 1) or 1).toByte()
        bytes[offset + 3] = ((v ushr 7) and 0xFFL).toByte()
        bytes[offset + 4] = ((((v and 0x7FL).toInt()) shl 1) or 1).toByte()
    }

    private fun unwrapPts(pts: Long, firstPts: Long): Long =
        (pts - firstPts) and PTS_MASK

    private fun ptsDelta(value: Long, base: Long): Long {
        var delta = (value - base) and PTS_MASK
        if (delta > (PTS_MASK ushr 1)) delta -= (PTS_MASK + 1L)
        return delta
    }

    internal fun findKeyframeInPayload(payload: ByteArray, streamType: Int): Boolean {
        var index = 0
        val size = payload.size
        while (index + 4 < size) {
            if (payload[index] == 0.toByte() && payload[index + 1] == 0.toByte()) {
                var startCode = 0
                if (payload[index + 2] == 1.toByte()) {
                    startCode = 3
                } else if (index + 3 < size &&
                    payload[index + 2] == 0.toByte() &&
                    payload[index + 3] == 1.toByte()
                ) {
                    startCode = 4
                }
                if (startCode == 0) {
                    index++
                    continue
                }
                val nalOffset = index + startCode
                if (nalOffset < size) {
                    if (streamType == 0x1B) {
                        if ((payload[nalOffset].toInt() and 0x1F) == 5) return true
                    } else if (streamType == 0x24) {
                        val nalType = ((payload[nalOffset].toInt() and 0xFF) ushr 1) and 0x3F
                        if (nalType == 19 || nalType == 20 || nalType == 21) return true
                    }
                }
                index = nalOffset + 1
            } else {
                index++
            }
        }
        return false
    }

    internal fun estimateByteOffset(fileSize: Long, permille: Int): Long =
        (fileSize * permille) / 1000L

    private fun alignWindowStart(
        rawStart: Long,
        alignment: Int,
        fileSize: Long
    ): Long {
        val minStart = alignment.toLong()
        val window = minOf(WINDOW_BYTES.toLong(), (fileSize - alignment).coerceAtLeast(0L))
        val maxStart = (fileSize - window).coerceAtLeast(minStart)
        val clamped = rawStart.coerceIn(minStart, maxStart)
        var start = alignment + ((clamped - alignment) / TS_PACKET_SIZE) * TS_PACKET_SIZE
        if (start + TS_PACKET_SIZE > fileSize) {
            start = alignment +
                (((fileSize - alignment) / TS_PACKET_SIZE - 1L).coerceAtLeast(0L)) *
                TS_PACKET_SIZE
        }
        return start
    }

    internal fun correctWindowStart(
        windowStart: Long,
        windowBytes: Int,
        firstPtsOffsetTicks: Long?,
        lastPtsOffsetTicks: Long?,
        targetOffsetTicks: Long,
        alignment: Int,
        fileSize: Long
    ): Long? {
        if (firstPtsOffsetTicks == null ||
            lastPtsOffsetTicks == null ||
            lastPtsOffsetTicks <= firstPtsOffsetTicks ||
            windowBytes <= 0
        ) {
            return null
        }
        val spanTicks = lastPtsOffsetTicks - firstPtsOffsetTicks
        val deltaTicks = targetOffsetTicks - firstPtsOffsetTicks
        val byteDelta = (deltaTicks * windowBytes.toLong()) / spanTicks
        val targetByte = windowStart + byteDelta
        return alignWindowStart(
            targetByte - windowBytes / 2L,
            alignment,
            fileSize
        )
    }

    private fun analyzeWindow(
        data: ByteArray,
        windowStart: Long,
        program: ProgramInfo,
        firstPts: Long
    ): WindowAnalysis {
        val pesList = ArrayList<PesMeta>()
        val pesBuffer = ByteArray(MAX_PES_SCAN_BYTES)
        var pesLength = 0
        var hasCurrent = false
        var currentStartAbs = 0L
        var currentPts: Long? = null
        var currentDts: Long? = null

        fun appendPes(buffer: ByteArray, start: Int, end: Int) {
            val remaining = MAX_PES_SCAN_BYTES - pesLength
            if (remaining <= 0) return
            val copyLength = minOf(remaining, end - start)
            if (copyLength <= 0) return
            buffer.copyInto(pesBuffer, pesLength, start, start + copyLength)
            pesLength += copyLength
        }

        fun finalizePes() {
            if (!hasCurrent) return
            val keyframe = currentPts != null &&
                pesLength > 0 &&
                findKeyframeInPayload(pesBuffer.copyOf(pesLength), program.streamType)
            pesList.add(PesMeta(currentStartAbs, currentPts, currentDts, keyframe))
            hasCurrent = false
            pesLength = 0
        }

        var pos = 0
        while (pos + TS_PACKET_SIZE <= data.size) {
            val info = parsePacketInfo(data, pos)
            if (info == null || info.pid != program.videoPid) {
                pos += TS_PACKET_SIZE
                continue
            }
            val packetEnd = pos + TS_PACKET_SIZE
            if (info.pusi) {
                finalizePes()
                hasCurrent = true
                currentStartAbs = windowStart + pos
                currentPts = null
                currentDts = null
                pesLength = 0
                val payloadStart = pos + info.payloadOffset
                if (info.hasPayload) {
                    val header = parsePesHeader(data, payloadStart, packetEnd)
                    if (header != null) {
                        currentPts = header.pts
                        currentDts = header.dts
                        val videoStart = payloadStart + 9 + header.headerLength
                        if (videoStart < packetEnd) {
                            appendPes(data, videoStart, packetEnd)
                        }
                    }
                }
            } else if (hasCurrent && info.hasPayload) {
                val payloadStart = pos + info.payloadOffset
                if (payloadStart < packetEnd) {
                    appendPes(data, payloadStart, packetEnd)
                }
            }
            pos += TS_PACKET_SIZE
        }
        finalizePes()

        var first: Long? = null
        var last: Long? = null
        val keyframes = ArrayList<WindowKeyframe>()
        for (pes in pesList) {
            val pts = pes.ptsAbs ?: continue
            val ptsOffset = unwrapPts(pts, firstPts)
            if (first == null || ptsOffset < first) first = ptsOffset
            if (last == null || ptsOffset > last) last = ptsOffset
            if (pes.keyframe) {
                val dts = pes.dtsAbs ?: pts
                var reorder = ptsDelta(pts, dts)
                if (reorder < 0L || reorder > 900_000L) reorder = 0L
                keyframes.add(
                    WindowKeyframe(
                        offsetRel = (pes.offsetAbs - windowStart).toInt().coerceAtLeast(0),
                        offsetAbs = pes.offsetAbs,
                        ptsAbs = pts,
                        dtsAbs = dts,
                        ptsOffsetTicks = ptsOffset,
                        reorderTicks = reorder
                    )
                )
            }
        }
        return WindowAnalysis(
            firstPtsOffsetTicks = first,
            lastPtsOffsetTicks = last,
            keyframes = keyframes.sortedBy { it.offsetAbs }
        )
    }

    private fun locateTarget(
        permille: Int,
        budget: BudgetReader,
        fileSize: Long,
        alignment: Int,
        program: ProgramInfo,
        durationTicks: Long,
        firstPts: Long
    ): LocatedKeyframe? {
        val targetOffsetTicks = (durationTicks * permille) / 1000L
        val estimateByte = estimateByteOffset(fileSize, permille)
        var windowStart = alignWindowStart(
            estimateByte - WINDOW_BYTES / 2L,
            alignment,
            fileSize
        )
        val bytesBefore = budget.bytesRead
        var roundsUsed = 0
        for (round in 0 until MAX_ROUNDS_PER_TARGET) {
            val remaining = fileSize - windowStart
            if (remaining < TS_PACKET_SIZE) return null
            val length = minOf(WINDOW_BYTES.toLong(), remaining).toInt() /
                TS_PACKET_SIZE * TS_PACKET_SIZE
            if (length < TS_PACKET_SIZE || !budget.canRead(length)) return null
            val data = budget.read(windowStart, length)
            if (data.size < TS_PACKET_SIZE) return null
            roundsUsed++
            val analysis = analyzeWindow(data, windowStart, program, firstPts)
            val candidate = analysis.keyframes
                .filter { it.ptsOffsetTicks <= targetOffsetTicks }
                .maxByOrNull { it.ptsOffsetTicks }
            val targetWithinWindow = analysis.lastPtsOffsetTicks != null &&
                targetOffsetTicks <= analysis.lastPtsOffsetTicks
            if (candidate != null &&
                (targetWithinWindow ||
                    targetOffsetTicks - candidate.ptsOffsetTicks <= TARGET_TOLERANCE_TICKS)
            ) {
                val gop = extractGop(analysis, candidate, data, program.videoPid)
                if (gop != null) {
                    return LocatedKeyframe(
                        keyframe = candidate,
                        gopSpanTicks = gop.first,
                        gopVideoPackets = gop.second,
                        roundsUsed = roundsUsed,
                        readBytesUsed = budget.bytesRead - bytesBefore
                    )
                }
            }
            val nextStart = correctWindowStart(
                windowStart = windowStart,
                windowBytes = data.size,
                firstPtsOffsetTicks = analysis.firstPtsOffsetTicks,
                lastPtsOffsetTicks = analysis.lastPtsOffsetTicks,
                targetOffsetTicks = targetOffsetTicks,
                alignment = alignment,
                fileSize = fileSize
            ) ?: return null
            if (kotlin.math.abs(nextStart - windowStart) < TS_PACKET_SIZE) return null
            windowStart = nextStart
        }
        return null
    }

    private fun extractGop(
        analysis: WindowAnalysis,
        candidate: WindowKeyframe,
        data: ByteArray,
        videoPid: Int
    ): Pair<Long, ByteArray>? {
        val nextKeyframe = analysis.keyframes.firstOrNull {
            it.offsetRel > candidate.offsetRel
        }
        val windowEndRel = (data.size / TS_PACKET_SIZE) * TS_PACKET_SIZE
        var endRel = nextKeyframe?.offsetRel ?: windowEndRel
        val maxEndRel = candidate.offsetRel + MAX_GOP_BYTES
        if (endRel > maxEndRel) endRel = maxEndRel
        endRel = (endRel / TS_PACKET_SIZE) * TS_PACKET_SIZE
        if (endRel <= candidate.offsetRel + TS_PACKET_SIZE) return null

        val spanTicks = when {
            nextKeyframe != null ->
                nextKeyframe.ptsOffsetTicks - candidate.ptsOffsetTicks
            analysis.lastPtsOffsetTicks != null &&
                analysis.lastPtsOffsetTicks > candidate.ptsOffsetTicks ->
                analysis.lastPtsOffsetTicks - candidate.ptsOffsetTicks
            else -> 0L
        }
        if (spanTicks <= 0L) return null

        val capacity = ((endRel - candidate.offsetRel) / TS_PACKET_SIZE) * TS_PACKET_SIZE
        val output = ByteArray(capacity)
        var outputSize = 0
        var rel = candidate.offsetRel
        while (rel + TS_PACKET_SIZE <= endRel && rel + TS_PACKET_SIZE <= data.size) {
            val info = parsePacketInfo(data, rel)
            if (info != null && info.pid == videoPid) {
                data.copyInto(output, outputSize, rel, rel + TS_PACKET_SIZE)
                outputSize += TS_PACKET_SIZE
            }
            rel += TS_PACKET_SIZE
        }
        if (outputSize == 0) return null
        return spanTicks to output.copyOf(outputSize)
    }

    private fun assignSyntheticTimeline(
        ordered: List<SelectedKeyframe>,
        durationTicks: Long
    ): List<SliceKeyframe> {
        val result = ArrayList<SliceKeyframe>()
        var previousEndTicks = -1L
        val single = ordered.size == 1
        for (entry in ordered) {
            val keyframe = entry.located.keyframe
            val mappedTargets = entry.targetsPermille.map {
                (durationTicks * it.toLong()) / 1000L
            }
            val minTarget = mappedTargets.minOrNull() ?: continue
            val desired = if (single) {
                entry.located.gopSpanTicks.coerceAtLeast(keyframe.reorderTicks)
            } else {
                val margin = minOf(
                    SYNTHETIC_MARGIN_TICKS,
                    ((durationTicks - minTarget) / 2L).coerceAtLeast(1L)
                )
                minTarget + margin
            }
            if (result.isNotEmpty() && desired < previousEndTicks) continue
            val syntheticDts = (desired - keyframe.reorderTicks).coerceAtLeast(0L)
            result.add(
                SliceKeyframe(
                    located = entry.located,
                    targetsPermille = entry.targetsPermille.toList(),
                    syntheticPtsTicks = desired,
                    syntheticDtsTicks = syntheticDts
                )
            )
            previousEndTicks = desired + entry.located.gopSpanTicks.coerceAtLeast(1L)
        }
        return result
    }

    private fun writeSlice(
        destination: File,
        program: ProgramInfo,
        keyframes: List<SliceKeyframe>,
        firstPts: Long
    ): Boolean {
        FileOutputStream(destination).use { output ->
            val ccState = HashMap<Int, Int>()
            for (packet in program.patPackets) {
                writeRawPacket(output, packet, ccState)
            }
            for (packet in program.pmtPackets) {
                writeRawPacket(output, packet, ccState)
            }
            for (entry in keyframes) {
                val keyframe = entry.located.keyframe
                val packets = entry.located.gopVideoPackets
                var pos = 0
                while (pos + TS_PACKET_SIZE <= packets.size) {
                    val copy = packets.copyOfRange(pos, pos + TS_PACKET_SIZE)
                    val info = parsePacketInfo(copy, 0)
                    if (info == null) {
                        pos += TS_PACKET_SIZE
                        continue
                    }
                    rewritePesTimestamps(copy, info, entry, keyframe)
                    rewritePcr(copy, entry.syntheticDtsTicks, keyframe.dtsAbs)
                    applyContinuity(copy, info, ccState)
                    output.write(copy)
                    pos += TS_PACKET_SIZE
                }
            }
        }
        return true
    }

    private fun writeRawPacket(
        output: FileOutputStream,
        packet: ByteArray,
        ccState: MutableMap<Int, Int>
    ) {
        val copy = packet.copyOf()
        val info = parsePacketInfo(copy, 0) ?: return
        applyContinuity(copy, info, ccState)
        output.write(copy)
    }

    private fun rewritePesTimestamps(
        packet: ByteArray,
        info: PacketInfo,
        slice: SliceKeyframe,
        keyframe: WindowKeyframe
    ) {
        if (!info.hasPayload || !info.pusi) return
        val start = info.payloadOffset
        if (start + 9 > TS_PACKET_SIZE) return
        if (packet[start] != 0.toByte() ||
            packet[start + 1] != 0.toByte() ||
            packet[start + 2] != 1.toByte()
        ) {
            return
        }
        val flags = packet[start + 7].toInt() and 0xFF
        if ((flags and 0x80) == 0) return
        var pos = start + 9
        val oldPts = readPts5(packet, pos) ?: return
        val newPts = (slice.syntheticPtsTicks +
            ptsDelta(oldPts, keyframe.ptsAbs)) and PTS_MASK
        writePts5(packet, pos, newPts)
        pos += 5
        if ((flags and 0x40) != 0 && pos + 5 <= TS_PACKET_SIZE) {
            val oldDts = readPts5(packet, pos)
            if (oldDts != null) {
                val newDts = (slice.syntheticDtsTicks +
                    ptsDelta(oldDts, keyframe.dtsAbs)) and PTS_MASK
                writePts5(packet, pos, newDts)
            }
        }
    }

    private fun rewritePcr(
        packet: ByteArray,
        syntheticDtsTicks: Long,
        keyframeDtsAbs: Long
    ) {
        val afc = (packet[3].toInt() ushr 4) and 0x03
        if ((afc and 2) == 0) return
        val adaptationLength = packet[4].toInt() and 0xFF
        if (adaptationLength < 7) return
        val flags = packet[5].toInt() and 0xFF
        if ((flags and 0x10) == 0) return
        val b0 = packet[6].toLong() and 0xFFL
        val b1 = packet[7].toLong() and 0xFFL
        val b2 = packet[8].toLong() and 0xFFL
        val b3 = packet[9].toLong() and 0xFFL
        val b4 = packet[10].toLong() and 0xFFL
        val oldBase = (b0 shl 25) or (b1 shl 17) or (b2 shl 9) or
            (b3 shl 1) or ((b4 and 0x80L) ushr 7)
        val newBase = (syntheticDtsTicks +
            ptsDelta(oldBase, keyframeDtsAbs)) and PTS_MASK
        packet[6] = ((newBase ushr 25) and 0xFFL).toByte()
        packet[7] = ((newBase ushr 17) and 0xFFL).toByte()
        packet[8] = ((newBase ushr 9) and 0xFFL).toByte()
        packet[9] = ((newBase ushr 1) and 0xFFL).toByte()
        packet[10] = ((packet[10].toInt() and 0x7F) or
            (((newBase and 1L).toInt()) shl 7)).toByte()
    }

    private fun applyContinuity(
        packet: ByteArray,
        info: PacketInfo,
        ccState: MutableMap<Int, Int>
    ) {
        val next = ccState[info.pid] ?: 0
        val value = if (info.hasPayload) {
            ccState[info.pid] = (next + 1) and 0x0F
            next
        } else {
            (next - 1) and 0x0F
        }
        packet[3] = ((packet[3].toInt() and 0xF0) or value).toByte()
    }

    private fun ticksToUs(ticks: Long): Long =
        (ticks * 1_000_000L) / PTS_CLOCK_HZ
}


