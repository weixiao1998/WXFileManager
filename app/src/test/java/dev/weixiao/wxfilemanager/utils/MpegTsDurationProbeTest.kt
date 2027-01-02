package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MpegTsDurationProbeTest {

    @Test
    fun probesDurationWithSmallHeadAndTailWindows() {
        val fileSize = 10_000_000L
        val startPts = 90_000L
        val durationSeconds = 3600L
        val endPts = startPts + durationSeconds * 90_000L
        val head = tsBuffer(1_048_576, alignment = 0, pts = startPts, tailPts = false)
        val tailStart = fileSize - 1_048_576L
        val tailAlignment = ((188 - (tailStart % 188)) % 188).toInt()
        val tail = tsBuffer(1_048_576, alignment = tailAlignment, pts = endPts, tailPts = true)
        val reader = CountingReader(rangeReader(head, tail, tailStart))

        val result = MpegTsDurationProbe.probeResult(fileSize, reader)

        assertTrue(result.isMpegTs)
        assertEquals(durationSeconds * 1_000_000L, result.durationUs)
        assertEquals(64L * 1024L + 256L * 1024L, reader.totalBytes)
    }

    @Test
    fun escalatesHeadWindowWhenPtsIsBeyond64Kb() {
        val fileSize = 10_000_000L
        val durationSeconds = 1200L
        val startPts = 90_000L
        val endPts = startPts + durationSeconds * 90_000L
        val head = tsBuffer(1_048_576, alignment = 0, pts = startPts, packetIndex = 500)
        val tailStart = fileSize - 1_048_576L
        val tailAlignment = ((188 - (tailStart % 188)) % 188).toInt()
        val tail = tsBuffer(1_048_576, alignment = tailAlignment, pts = endPts, tailPts = true)
        val reader = CountingReader(rangeReader(head, tail, tailStart))

        val result = MpegTsDurationProbe.probeResult(fileSize, reader)

        assertTrue(result.isMpegTs)
        assertEquals(durationSeconds * 1_000_000L, result.durationUs)
        assertEquals(256L * 1024L + 256L * 1024L, reader.totalBytes)
    }

    @Test
    fun escalatesTailWindowWhenPtsIsBeyond256KbFromEnd() {
        val fileSize = 10_000_000L
        val durationSeconds = 900L
        val startPts = 90_000L
        val endPts = startPts + durationSeconds * 90_000L
        val head = tsBuffer(1_048_576, alignment = 0, pts = startPts, tailPts = false)
        val tailStart = fileSize - 1_048_576L
        val tailAlignment = ((188 - (tailStart % 188)) % 188).toInt()
        val tail = tsBuffer(1_048_576, alignment = tailAlignment, pts = endPts, packetIndex = 500)
        val reader = CountingReader(rangeReader(head, tail, tailStart))

        val result = MpegTsDurationProbe.probeResult(fileSize, reader)

        assertTrue(result.isMpegTs)
        assertEquals(durationSeconds * 1_000_000L, result.durationUs)
        assertEquals(64L * 1024L + 1024L * 1024L, reader.totalBytes)
    }

    @Test
    fun toleratesLeadingJunkBeforeSyncBytes() {
        val fileSize = 10_000_000L
        val head = tsBuffer(1_048_576, alignment = 5, pts = 90_000L, tailPts = false)
        val tailStart = fileSize - 1_048_576L
        val tailAlignment = ((188 - (tailStart % 188)) % 188).toInt()
        val tail = tsBuffer(
            1_048_576,
            alignment = tailAlignment,
            pts = 90_000L + 1_800L * 90_000L,
            tailPts = true
        )
        val reader = rangeReader(head, tail, tailStart)

        assertEquals(1_800L * 1_000_000L, MpegTsDurationProbe.probe(fileSize, reader))
    }

    @Test
    fun nonTsDataStopsAfterSmallSniffRead() {
        val fileSize = 10_000_000L
        val reader = CountingReader(
            MpegTsDurationProbe.RangeReader { _, length -> ByteArray(length) { 0x11 } }
        )

        val result = MpegTsDurationProbe.probeResult(fileSize, reader)

        assertFalse(result.isMpegTs)
        assertEquals(0L, result.durationUs)
        assertEquals(1, reader.requests.size)
        assertEquals(MpegTsDurationProbe.SNIFF_BYTES, reader.requests.first().second)
        assertEquals(MpegTsDurationProbe.SNIFF_BYTES.toLong(), reader.totalBytes)
    }

    @Test
    fun returnsZeroForTooSmallFiles() {
        val reader = MpegTsDurationProbe.RangeReader { _, length -> ByteArray(length) }

        assertEquals(0L, MpegTsDurationProbe.probe(100L, reader))
    }

    @Test
    fun probeResultIdentifiesMpegTsEvenWithoutVideoPts() {
        val buffer = ByteArray(1_048_576)
        buffer[0] = 0x47
        buffer[188] = 0x47
        buffer[376] = 0x47
        assertTrue(MpegTsDurationProbe.isMpegTs(buffer))
        val result = MpegTsDurationProbe.probeResult(
            10_000_000L,
            MpegTsDurationProbe.RangeReader { offset, length ->
                slice(buffer, offset, length)
            }
        )
        assertTrue(result.isMpegTs)
        assertEquals(0L, result.durationUs)
    }

    @Test
    fun nonTsBytesAreNotMpegTs() {
        val bytes = ByteArray(1024) { 0x11 }
        assertFalse(MpegTsDurationProbe.isMpegTs(bytes))
        val result = MpegTsDurationProbe.probeResult(
            10_000_000L,
            MpegTsDurationProbe.RangeReader { offset, length ->
                slice(bytes, offset, length)
            }
        )
        assertFalse(result.isMpegTs)
        assertEquals(0L, result.durationUs)
    }

    private class CountingReader(
        private val delegate: MpegTsDurationProbe.RangeReader
    ) : MpegTsDurationProbe.RangeReader {
        var totalBytes = 0L
        val requests = ArrayList<Pair<Long, Int>>()

        override fun read(offset: Long, length: Int): ByteArray {
            requests.add(offset to length)
            totalBytes += length
            return delegate.read(offset, length)
        }
    }

    private fun rangeReader(
        head: ByteArray,
        tail: ByteArray,
        tailStart: Long
    ): MpegTsDurationProbe.RangeReader =
        MpegTsDurationProbe.RangeReader { offset, length ->
            val out = ByteArray(length)
            copyRegion(out, offset, head, 0L)
            copyRegion(out, offset, tail, tailStart)
            out
        }

    private fun copyRegion(
        out: ByteArray,
        outOffset: Long,
        source: ByteArray,
        sourceStart: Long
    ) {
        val sourceEnd = sourceStart + source.size.toLong()
        val from = maxOf(outOffset, sourceStart)
        val to = minOf(outOffset + out.size.toLong(), sourceEnd)
        if (from < to) {
            source.copyInto(
                out,
                (from - outOffset).toInt(),
                (from - sourceStart).toInt(),
                (to - sourceStart).toInt()
            )
        }
    }

    private fun slice(bytes: ByteArray, offset: Long, length: Int): ByteArray {
        if (offset >= bytes.size) return ByteArray(length)
        val start = offset.toInt()
        val end = minOf(bytes.size, start + length)
        val out = ByteArray(length)
        bytes.copyInto(out, 0, start, end)
        return out
    }

    private fun tsBuffer(
        size: Int,
        alignment: Int,
        pts: Long,
        tailPts: Boolean = false,
        packetIndex: Int = -1
    ): ByteArray {
        val bytes = ByteArray(size)
        val totalPackets = (size - alignment) / 188
        val targetPacket = when {
            packetIndex >= 0 -> packetIndex
            tailPts -> totalPackets - 3
            else -> 3
        }
        var offset = alignment
        var index = 0
        while (offset + 188 <= size) {
            writePacket(bytes, offset, if (index == targetPacket) pts else null)
            offset += 188
            index++
        }
        return bytes
    }

    private fun writePacket(bytes: ByteArray, offset: Int, pts: Long?) {
        bytes[offset] = 0x47
        bytes[offset + 1] = if (pts == null) 0x01 else 0x41
        bytes[offset + 2] = 0x00
        bytes[offset + 3] = if (pts == null) 0x1F else 0x50
        if (pts == null) return
        val p = offset + 4
        bytes[p] = 0
        bytes[p + 1] = 0
        bytes[p + 2] = 1
        bytes[p + 3] = 0xE0.toByte()
        bytes[p + 4] = 0
        bytes[p + 5] = 0
        bytes[p + 6] = 0x80.toByte()
        bytes[p + 7] = 0x80.toByte()
        bytes[p + 8] = 5
        bytes[p + 9] = ((((pts ushr 30) and 0x07).toInt() shl 1) or 0x01).toByte()
        bytes[p + 10] = ((pts ushr 22) and 0xFF).toByte()
        bytes[p + 11] = ((((pts ushr 15) and 0x7F).toInt() shl 1) or 0x01).toByte()
        bytes[p + 12] = ((pts ushr 7) and 0xFF).toByte()
        bytes[p + 13] = (((pts and 0x7F).toInt() shl 1) or 0x01).toByte()
    }
}
