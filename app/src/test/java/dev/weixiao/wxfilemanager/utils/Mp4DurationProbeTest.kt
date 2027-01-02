package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mp4DurationProbeTest {

    @Test
    fun parsesVersion0MvhdFromTailMoovWithTinyReads() {
        val bytes = mp4File(mvhdV0(timescale = 1000, duration = 12_719_974))
        val reader = CountingReader(sliceReader(bytes))

        val result = Mp4DurationProbe.probe(bytes.size.toLong(), reader)

        assertTrue(result.isMp4)
        assertEquals(12_719_974_000L, result.durationUs)
        assertTrue(reader.totalBytes < Mp4DurationProbe.MOOV_READ_BYTES + 1024L)
    }

    @Test
    fun parsesVersion1MvhdDuration() {
        val bytes = mp4File(mvhdV1(timescale = 90_000, duration = 648_000_000L))
        val result = Mp4DurationProbe.probe(bytes.size.toLong(), sliceReader(bytes))

        assertTrue(result.isMp4)
        assertEquals(7_200_000_000L, result.durationUs)
    }

    @Test
    fun returnsZeroWhenMvhdDurationIsUnknownOrMissing() {
        val unknown = mp4File(mvhdV0(timescale = 1000, duration = -1))
        assertEquals(0L, Mp4DurationProbe.probe(unknown.size.toLong(), sliceReader(unknown)).durationUs)

        val noMoov = concat(
            box("ftyp", ByteArray(24)),
            box("mdat", ByteArray(64))
        )
        val result = Mp4DurationProbe.probe(noMoov.size.toLong(), sliceReader(noMoov))
        assertTrue(result.isMp4)
        assertEquals(0L, result.durationUs)
    }

    @Test
    fun rejectsNonMp4DataAfterTinyHeaderRead() {
        val bytes = ByteArray(1024) { 0x47 }
        val reader = CountingReader(sliceReader(bytes))

        val result = Mp4DurationProbe.probe(bytes.size.toLong(), reader)

        assertFalse(result.isMp4)
        assertEquals(0L, result.durationUs)
        assertEquals(Mp4DurationProbe.ATOM_HEADER_BYTES, reader.totalBytes.toInt())
    }

    private class CountingReader(
        private val delegate: Mp4DurationProbe.RangeReader
    ) : Mp4DurationProbe.RangeReader {
        var totalBytes = 0L

        override fun read(offset: Long, length: Int): ByteArray {
            totalBytes += length
            return delegate.read(offset, length)
        }
    }

    private fun sliceReader(bytes: ByteArray) = Mp4DurationProbe.RangeReader { offset, length ->
        if (offset >= bytes.size) {
            ByteArray(length)
        } else {
            val start = offset.toInt()
            val end = minOf(bytes.size, start + length)
            val out = ByteArray(length)
            bytes.copyInto(out, 0, start, end)
            out
        }
    }

    private fun mp4File(mvhd: ByteArray): ByteArray {
        val ftyp = box("ftyp", ByteArray(24) { 1 })
        val free = box("free", ByteArray(0))
        val mdat = box("mdat", ByteArray(1024))
        val moov = box("moov", mvhd)
        return concat(ftyp, free, mdat, moov)
    }

    private fun mvhdV0(timescale: Int, duration: Int): ByteArray {
        val bytes = ByteArray(32)
        writeUInt32BE(bytes, 0, bytes.size.toLong())
        "mvhd".toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 4)
        bytes[8] = 0
        writeUInt32BE(bytes, 20, timescale.toLong() and 0xFFFFFFFFL)
        writeUInt32BE(bytes, 24, duration.toLong() and 0xFFFFFFFFL)
        return bytes
    }

    private fun mvhdV1(timescale: Int, duration: Long): ByteArray {
        val bytes = ByteArray(48)
        writeUInt32BE(bytes, 0, bytes.size.toLong())
        "mvhd".toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 4)
        bytes[8] = 1
        writeUInt32BE(bytes, 28, timescale.toLong() and 0xFFFFFFFFL)
        writeUInt32BE(bytes, 32, duration ushr 32)
        writeUInt32BE(bytes, 36, duration and 0xFFFFFFFFL)
        return bytes
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val bytes = ByteArray(8 + payload.size)
        writeUInt32BE(bytes, 0, bytes.size.toLong())
        type.toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 4)
        payload.copyInto(bytes, 8)
        return bytes
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var offset = 0
        for (part in parts) {
            part.copyInto(out, offset)
            offset += part.size
        }
        return out
    }

    private fun writeUInt32BE(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = (value ushr 24).toByte()
        bytes[offset + 1] = (value ushr 16).toByte()
        bytes[offset + 2] = (value ushr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }
}
