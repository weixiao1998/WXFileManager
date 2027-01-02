package dev.weixiao.wxfilemanager.utils

import java.io.File
import java.io.RandomAccessFile

/**
 * Estimates MPEG-TS duration from the first and last video PES timestamps.
 * Some containers (e.g. TS files named .mp4) make MediaMetadataRetriever
 * report duration 0; reading only a small head and tail slice restores
 * fraction-based candidate selection without downloading the whole file.
 */
object MpegTsDurationProbe {
    const val PROBE_BYTES = 1L * 1024L * 1024L
    const val SNIFF_BYTES = 4 * 1024
    private val HEAD_PROBE_SIZES = intArrayOf(64 * 1024, 256 * 1024, 1024 * 1024)
    private val TAIL_PROBE_SIZES = intArrayOf(256 * 1024, 1024 * 1024)

    private const val TS_PACKET_SIZE = 188
    private const val TS_SYNC_BYTE = 0x47
    private const val PTS_CLOCK_HZ = 90_000L
    private const val PTS_WRAP = 1L shl 33

    fun interface RangeReader {
        fun read(offset: Long, length: Int): ByteArray
    }

    data class ProbeResult(
        val isMpegTs: Boolean,
        val durationUs: Long
    )

    data class ProbeDetails(
        val isMpegTs: Boolean,
        val durationUs: Long,
        val durationTicks: Long,
        val firstPts: Long,
        val lastPts: Long
    )

    fun isMpegTs(bytes: ByteArray): Boolean = findSyncOffset(bytes) != null

    fun probe(fileSize: Long, reader: RangeReader): Long =
        probeResult(fileSize, reader).durationUs

    fun probeResult(fileSize: Long, reader: RangeReader): ProbeResult {
        val details = probeDetails(fileSize, reader)
        return ProbeResult(details.isMpegTs, details.durationUs)
    }

    fun probeDetails(fileSize: Long, reader: RangeReader): ProbeDetails {
        if (fileSize < TS_PACKET_SIZE * 2L) {
            return ProbeDetails(false, 0L, 0L, 0L, 0L)
        }
        val sniffLength = minOf(SNIFF_BYTES.toLong(), fileSize).toInt()
        val sniff = reader.read(0L, sniffLength)
        val headAlignment = findSyncOffset(sniff)
            ?: return ProbeDetails(false, 0L, 0L, 0L, 0L)

        var head = sniff
        var firstPts: Long? = null
        for (windowSize in HEAD_PROBE_SIZES) {
            val targetSize = minOf(windowSize.toLong(), fileSize).toInt()
            head = growHead(head, targetSize, reader)
            firstPts = scanVideoPts(head, headAlignment, pickMax = false)
            if (firstPts != null) break
            if (head.size.toLong() >= fileSize) break
        }
        if (firstPts == null) return ProbeDetails(true, 0L, 0L, 0L, 0L)

        var tail: ByteArray? = null
        var tailStart = 0L
        var lastPts: Long? = null
        for (windowSize in TAIL_PROBE_SIZES) {
            val targetSize = minOf(windowSize.toLong(), fileSize).toInt()
            val newStart = (fileSize - targetSize).coerceAtLeast(0L)
            val currentTail = growTail(tail, tailStart, newStart, targetSize, reader)
            tail = currentTail
            tailStart = newStart
            val tailAlignment =
                ((TS_PACKET_SIZE - (tailStart % TS_PACKET_SIZE)) % TS_PACKET_SIZE).toInt()
            if (currentTail.size > tailAlignment) {
                lastPts = scanVideoPts(currentTail, tailAlignment, pickMax = true)
                if (lastPts != null) break
            }
        }
        if (lastPts == null) return ProbeDetails(true, 0L, 0L, firstPts, 0L)

        var diff = lastPts - firstPts
        if (diff <= 0L) diff += PTS_WRAP
        if (diff <= 0L) return ProbeDetails(true, 0L, 0L, firstPts, lastPts)
        return ProbeDetails(
            isMpegTs = true,
            durationUs = (diff * 1_000_000L) / PTS_CLOCK_HZ,
            durationTicks = diff,
            firstPts = firstPts,
            lastPts = lastPts
        )
    }

    private fun growHead(
        existing: ByteArray,
        targetSize: Int,
        reader: RangeReader
    ): ByteArray {
        if (existing.size >= targetSize) return existing
        val extra = reader.read(existing.size.toLong(), targetSize - existing.size)
        if (extra.isEmpty()) return existing
        return existing + extra
    }

    private fun growTail(
        existing: ByteArray?,
        oldStart: Long,
        newStart: Long,
        targetSize: Int,
        reader: RangeReader
    ): ByteArray {
        if (existing == null) return reader.read(newStart, targetSize)
        val prefixLength = (oldStart - newStart).coerceAtLeast(0L).toInt()
        if (prefixLength <= 0) return existing
        val prefix = reader.read(newStart, prefixLength)
        if (prefix.size != prefixLength) return reader.read(newStart, targetSize)
        return prefix + existing
    }

    fun probeFile(path: String): ProbeResult {
        val file = File(path)
        val size = file.length()
        if (size < TS_PACKET_SIZE * 2L) return ProbeResult(false, 0L)
        return try {
            probeResult(
                size,
                RangeReader { offset, length -> readFileRange(file, offset, length) }
            )
        } catch (_: Exception) {
            ProbeResult(false, 0L)
        }
    }

    private fun readFileRange(file: File, offset: Long, length: Int): ByteArray {
        RandomAccessFile(file, "r").use { randomAccess ->
            randomAccess.seek(offset)
            val buffer = ByteArray(length)
            var totalRead = 0
            while (totalRead < length) {
                val read = randomAccess.read(buffer, totalRead, length - totalRead)
                if (read <= 0) break
                totalRead += read
            }
            return if (totalRead == length) buffer else buffer.copyOf(totalRead)
        }
    }

    private fun findSyncOffset(bytes: ByteArray): Int? {
        if (bytes.size < TS_PACKET_SIZE * 3) return null
        val limit = minOf(TS_PACKET_SIZE - 1, bytes.size - TS_PACKET_SIZE * 2 - 1)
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

    private fun scanVideoPts(bytes: ByteArray, alignment: Int, pickMax: Boolean): Long? {
        var best: Long? = null
        var offset = alignment
        while (offset + TS_PACKET_SIZE <= bytes.size) {
            if (bytes[offset] == TS_SYNC_BYTE.toByte()) {
                val pts = parseVideoPesPts(bytes, offset)
                if (pts != null) {
                    best = when {
                        best == null -> pts
                        pickMax && pts > best -> pts
                        !pickMax && pts < best -> pts
                        else -> best
                    }
                }
            }
            offset += TS_PACKET_SIZE
        }
        return best
    }

    private fun parseVideoPesPts(bytes: ByteArray, packetOffset: Int): Long? {
        val b1 = bytes[packetOffset + 1].toInt() and 0xFF
        if ((b1 and 0x40) == 0) return null
        val b3 = bytes[packetOffset + 3].toInt() and 0xFF
        val adaptationControl = (b3 ushr 4) and 0x03
        var payloadOffset = packetOffset + 4
        if (adaptationControl == 2) return null
        if (adaptationControl == 3) {
            val adaptationLength = bytes[payloadOffset].toInt() and 0xFF
            payloadOffset += 1 + adaptationLength
        }
        if (payloadOffset + 14 > packetOffset + TS_PACKET_SIZE) return null
        if (bytes[payloadOffset] != 0.toByte() ||
            bytes[payloadOffset + 1] != 0.toByte() ||
            bytes[payloadOffset + 2] != 1.toByte()
        ) {
            return null
        }
        val streamId = bytes[payloadOffset + 3].toInt() and 0xFF
        if (streamId !in 0xE0..0xEF) return null
        val ptsDtsFlags = (bytes[payloadOffset + 7].toInt() ushr 6) and 0x03
        if (ptsDtsFlags != 2 && ptsDtsFlags != 3) return null
        val p0 = bytes[payloadOffset + 9].toLong() and 0xFF
        val p1 = bytes[payloadOffset + 10].toLong() and 0xFF
        val p2 = bytes[payloadOffset + 11].toLong() and 0xFF
        val p3 = bytes[payloadOffset + 12].toLong() and 0xFF
        val p4 = bytes[payloadOffset + 13].toLong() and 0xFF
        return (((p0 ushr 1) and 0x07L) shl 30) or
            (p1 shl 22) or
            ((p2 ushr 1) shl 15) or
            (p3 shl 7) or
            (p4 ushr 1)
    }
}
