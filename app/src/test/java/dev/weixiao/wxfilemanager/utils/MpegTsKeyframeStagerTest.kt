package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MpegTsKeyframeStagerTest {

    @Test
    fun parsesPsiAndDetectsH264AndHevcIdrNalUnits() {
        val pat = patSection(pmtPid = 4095)
        assertEquals(4095, MpegTsKeyframeStager.parsePatPmtPid(pat))

        val pmt = pmtSection(videoPid = 256, streamType = 0x1B, includeAudio = true)
        val stream = MpegTsKeyframeStager.parsePmtVideoStream(pmt)
        assertNotNull(stream)
        assertEquals(256, stream!!.videoPid)
        assertEquals(0x1B, stream.streamType)

        val hevcPmt = pmtSection(videoPid = 300, streamType = 0x24, includeAudio = false)
        val hevcStream = MpegTsKeyframeStager.parsePmtVideoStream(hevcPmt)
        assertEquals(300, hevcStream!!.videoPid)
        assertEquals(0x24, hevcStream.streamType)

        val h264Idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte())
        val h264NonIdr = byteArrayOf(0, 0, 0, 1, 0x41, 0x88.toByte())
        assertTrue(MpegTsKeyframeStager.findKeyframeInPayload(h264Idr, 0x1B))
        assertFalse(MpegTsKeyframeStager.findKeyframeInPayload(h264NonIdr, 0x1B))

        val hevcIdr = byteArrayOf(0, 0, 1, 0x26, 0x01)
        val hevcCra = byteArrayOf(0, 0, 1, 0x2A, 0x01)
        val hevcNonIdr = byteArrayOf(0, 0, 1, 0x02, 0x01)
        assertTrue(MpegTsKeyframeStager.findKeyframeInPayload(hevcIdr, 0x24))
        assertTrue(MpegTsKeyframeStager.findKeyframeInPayload(hevcCra, 0x24))
        assertFalse(MpegTsKeyframeStager.findKeyframeInPayload(hevcNonIdr, 0x24))

        assertEquals(250_000L, MpegTsKeyframeStager.estimateByteOffset(1_000_000L, 250))
        assertEquals(
            999_972L,
            MpegTsKeyframeStager.correctWindowStart(
                windowStart = 2_000_000L,
                windowBytes = 4_000_000,
                firstPtsOffsetTicks = 0L,
                lastPtsOffsetTicks = 1_000L,
                targetOffsetTicks = 250L,
                alignment = 0,
                fileSize = 16_000_000L
            )
        )
    }

    @Test
    fun parsesTsPacketHeaderAndPesTimestamps() {
        val packet = ByteArray(188) { 0xFF.toByte() }
        packet[0] = 0x47
        packet[1] = 0x41
        packet[2] = 0x00
        packet[3] = 0x30
        packet[4] = 0x01
        packet[5] = 0x00
        val info = MpegTsKeyframeStager.parsePacketInfo(packet, 0)
        assertNotNull(info)
        info!!
        assertEquals(0x100, info.pid)
        assertTrue(info.pusi)
        assertEquals(3, info.afc)
        assertEquals(6, info.payloadOffset)
        assertTrue(info.hasPayload)
        assertNull(MpegTsKeyframeStager.parsePacketInfo(packet, 2))

        val pes = ByteArray(19)
        pes[0] = 0x00
        pes[1] = 0x00
        pes[2] = 0x01
        pes[3] = 0xE0.toByte()
        pes[7] = 0xC0.toByte()
        pes[8] = 0x0A
        encodePts5(pes, 9, 123_456_789L, prefix = 0x3)
        encodePts5(pes, 14, 123_000_000L, prefix = 0x1)
        val header = MpegTsKeyframeStager.parsePesHeader(pes, 0, pes.size)
        assertNotNull(header)
        header!!
        assertEquals(123_456_789L, header.pts)
        assertEquals(123_000_000L, header.dts)
        assertEquals(10, header.headerLength)

        val ptsOnly = ByteArray(14)
        ptsOnly[0] = 0x00
        ptsOnly[1] = 0x00
        ptsOnly[2] = 0x01
        ptsOnly[3] = 0xE0.toByte()
        ptsOnly[7] = 0x80.toByte()
        ptsOnly[8] = 0x00
        encodePts5(ptsOnly, 9, 45_000_000L, prefix = 0x2)
        val ptsOnlyHeader = MpegTsKeyframeStager.parsePesHeader(ptsOnly, 0, ptsOnly.size)
        assertNotNull(ptsOnlyHeader)
        assertEquals(45_000_000L, ptsOnlyHeader!!.pts)
        assertEquals(45_000_000L, ptsOnlyHeader.dts)
        val badPrefix = ptsOnly.copyOf()
        badPrefix[2] = 0x00
        assertNull(MpegTsKeyframeStager.parsePesHeader(badPrefix, 0, badPrefix.size))
    }

    @Test
    fun stagesH264KeyframesWithSyntheticTimelineAndPtsRewrite() {
        val builder = SyntheticTs(
            totalPackets = 400,
            pmtPid = 4095,
            streamType = 0x1B,
            includeAudio = true
        )
        builder.setPat(0)
        builder.setPmt(1)
        builder.putVideoPes(10, ptsOffsetTicks = 0L, keyframe = false, reorderTicks = 3_000L)
        builder.putVideoPes(50, ptsOffsetTicks = 55L * 90_000L, keyframe = true, reorderTicks = 3_000L)
        builder.putVideoPes(
            90,
            ptsOffsetTicks = 95L * 90_000L,
            keyframe = true,
            reorderTicks = 3_000L,
            continuationPackets = 1
        )
        builder.putVideoPes(180, ptsOffsetTicks = 195L * 90_000L, keyframe = true, reorderTicks = 3_000L)
        builder.putVideoPes(300, ptsOffsetTicks = 400L * 90_000L, keyframe = false, reorderTicks = 3_000L)
        val bytes = builder.build()
        val destination = File.createTempFile("ts_slice_", ".ts")
        try {
            val result = MpegTsKeyframeStager.stage(
                bytes.size.toLong(),
                sliceReader(bytes),
                destination
            )
            assertNotNull(result)
            result!!
            assertEquals(400_000_000L, result.durationOverrideUs)
            assertEquals(3, result.keyframeCount)
            assertEquals(listOf(50, 90, 180).map { it * 188L }, result.keyframeOffsets)
            assertEquals(listOf(5_409_000L, 9_009_000L, 18_009_000L), result.keyframePtsTicks)
            assertTrue(result.sliceBytes > 0L)
            assertTrue(result.rounds >= 1)

            val slice = inspectSlice(destination.readBytes(), videoPid = 256)
            assertTrue(slice.pidsSeen.contains(0))
            assertTrue(slice.pidsSeen.contains(4095))
            assertEquals(4, slice.videoPes.size)
            val first = slice.videoPes[0]
            assertEquals(5_409_000L, first.pts)
            assertEquals(5_406_000L, first.dts)
            val second = slice.videoPes[1]
            assertEquals(9_009_000L, second.pts)
            assertEquals(9_006_000L, second.dts)
            val third = slice.videoPes[2]
            assertEquals(18_009_000L, third.pts)
            assertEquals(18_006_000L, third.dts)
            val tail = slice.videoPes[3]
            assertEquals(5_409_000L + (400L - 55L) * 90_000L, tail.pts)
            assertEquals(5_406_000L + (400L - 55L) * 90_000L, tail.dts)
        } finally {
            destination.delete()
        }
    }

    @Test
    fun correctsWindowWhenLinearOffsetEstimateMissesTargetKeyframe() {
        val totalPackets = 90_000
        val fileSize = totalPackets * 188L
        val splitPacket = 16_740
        val splitBytes = splitPacket * 188L
        val durationTicks = 1_000L * 90_000L
        val targetTicks = 500L * 90_000L
        val builder = SyntheticTs(
            totalPackets = totalPackets,
            pmtPid = 4095,
            streamType = 0x1B,
            includeAudio = false
        )
        builder.setPat(0)
        builder.setPmt(1)
        builder.putVideoPes(10, ptsOffsetTicks = 0L, keyframe = false)
        builder.putVideoPes(splitPacket, ptsOffsetTicks = targetTicks, keyframe = true)
        for (packet in 510 until totalPackets - 20 step 500) {
            if (packet == splitPacket) continue
            val x = packet * 188L
            val pts = if (x < splitBytes) {
                (x * 45_000_000L) / splitBytes
            } else {
                45_000_000L + ((x - splitBytes) * 45_000_000L) / (fileSize - splitBytes)
            }
            builder.putVideoPes(packet, ptsOffsetTicks = pts, keyframe = false)
        }
        builder.putVideoPes(totalPackets - 20, ptsOffsetTicks = durationTicks, keyframe = false)
        val bytes = builder.build()
        val destination = File.createTempFile("ts_slice_", ".ts")
        try {
            val result = MpegTsKeyframeStager.stage(
                bytes.size.toLong(),
                sliceReader(bytes),
                destination,
                targetPermilleOverride = intArrayOf(500)
            )
            assertNotNull(result)
            result!!
            assertEquals(1, result.keyframeCount)
            assertEquals(listOf(splitBytes), result.keyframeOffsets)
            assertTrue("expected a second correction window, rounds=${result.rounds}", result.rounds >= 2)
            assertTrue(result.bytesRead <= MpegTsKeyframeStager.MAX_READ_BYTES)
        } finally {
            destination.delete()
        }
    }

    @Test
    fun stagesHevcIdrKeyframes() {
        val builder = SyntheticTs(
            totalPackets = 400,
            pmtPid = 100,
            streamType = 0x24,
            includeAudio = true
        )
        builder.setPat(0)
        builder.setPmt(1)
        builder.putVideoPes(10, ptsOffsetTicks = 0L, keyframe = false)
        builder.putVideoPes(50, ptsOffsetTicks = 55L * 90_000L, keyframe = true)
        builder.putVideoPes(90, ptsOffsetTicks = 95L * 90_000L, keyframe = true)
        builder.putVideoPes(180, ptsOffsetTicks = 195L * 90_000L, keyframe = true)
        builder.putVideoPes(300, ptsOffsetTicks = 400L * 90_000L, keyframe = false)
        val bytes = builder.build()
        val destination = File.createTempFile("ts_slice_", ".ts")
        try {
            val result = MpegTsKeyframeStager.stage(
                bytes.size.toLong(),
                sliceReader(bytes),
                destination
            )
            assertNotNull(result)
            assertEquals(3, result!!.keyframeCount)
            assertTrue(destination.length() > 0L)
        } finally {
            destination.delete()
        }
    }

    @Test
    fun returnsNullForUnsupportedOrBrokenStreams() {
        val nonTs = ByteArray(4_096) { 0x11 }
        assertNull(stageExpectingFailure(nonTs))

        val tooSmall = ByteArray(100)
        assertNull(stageExpectingFailure(tooSmall))

        val missingPat = SyntheticTs(totalPackets = 200).apply {
            putVideoPes(10, ptsOffsetTicks = 0L, keyframe = true)
            putVideoPes(120, ptsOffsetTicks = 10L * 90_000L, keyframe = false)
        }.build()
        assertNull(stageExpectingFailure(missingPat))

        val audioOnly = SyntheticTs(
            totalPackets = 200,
            includeVideoStream = false,
            includeAudio = true
        ).apply {
            setPat(0)
            setPmt(1)
            putVideoPes(10, ptsOffsetTicks = 0L, keyframe = true)
            putVideoPes(120, ptsOffsetTicks = 10L * 90_000L, keyframe = false)
        }.build()
        assertNull(stageExpectingFailure(audioOnly))

        val noIdr = SyntheticTs(totalPackets = 400).apply {
            setPat(0)
            setPmt(1)
            putVideoPes(10, ptsOffsetTicks = 0L, keyframe = false)
            putVideoPes(50, ptsOffsetTicks = 55L * 90_000L, keyframe = false)
            putVideoPes(90, ptsOffsetTicks = 95L * 90_000L, keyframe = false)
            putVideoPes(180, ptsOffsetTicks = 195L * 90_000L, keyframe = false)
            putVideoPes(300, ptsOffsetTicks = 400L * 90_000L, keyframe = false)
        }.build()
        assertNull(stageExpectingFailure(noIdr))

        val zeroDuration = SyntheticTs(totalPackets = 120).apply {
            setPat(0)
            setPmt(1)
            putVideoPes(10, ptsOffsetTicks = 0L, keyframe = true)
        }.build()
        assertNull(stageExpectingFailure(zeroDuration))
    }

    @Test
    fun returnsNullWhenRangeReaderStopsReturningData() {
        val bytes = SyntheticTs(totalPackets = 400).apply {
            setPat(0)
            setPmt(1)
            putVideoPes(10, ptsOffsetTicks = 0L, keyframe = false, reorderTicks = 3_000L)
            putVideoPes(50, ptsOffsetTicks = 55L * 90_000L, keyframe = true, reorderTicks = 3_000L)
            putVideoPes(90, ptsOffsetTicks = 95L * 90_000L, keyframe = true, reorderTicks = 3_000L)
            putVideoPes(180, ptsOffsetTicks = 195L * 90_000L, keyframe = true, reorderTicks = 3_000L)
            putVideoPes(300, ptsOffsetTicks = 400L * 90_000L, keyframe = false, reorderTicks = 3_000L)
        }.build()
        val destination = File.createTempFile("ts_slice_io_fail_", ".ts")
        var calls = 0
        val result = MpegTsKeyframeStager.stage(
            bytes.size.toLong(),
            MpegTsDurationProbe.RangeReader { offset, length ->
                calls++
                if (calls <= 2) {
                    val start = offset.toInt().coerceAtLeast(0)
                    val end = minOf(start + length, bytes.size)
                    if (start < end) bytes.copyOfRange(start, end) else ByteArray(0)
                } else {
                    ByteArray(0)
                }
            },
            destination
        )
        assertNull(result)
        assertFalse(destination.exists())
    }

    private fun stageExpectingFailure(bytes: ByteArray): File? {
        val destination = File.createTempFile("ts_slice_fail_", ".ts")
        val result = MpegTsKeyframeStager.stage(
            bytes.size.toLong(),
            sliceReader(bytes),
            destination
        )
        if (result == null) {
            assertFalse(destination.exists())
            destination.delete()
            return null
        }
        destination.delete()
        return destination.also { error("expected staging failure") }
    }

    private fun sliceReader(bytes: ByteArray) = MpegTsDurationProbe.RangeReader { offset, length ->
        if (offset >= bytes.size) {
            ByteArray(0)
        } else {
            val start = offset.toInt()
            val end = minOf(bytes.size, start + length)
            bytes.copyOfRange(start, end)
        }
    }

    private data class SlicePes(val pts: Long, val dts: Long?)

    private data class SliceInspect(
        val pidsSeen: Set<Int>,
        val videoPes: List<SlicePes>
    )

    private fun inspectSlice(bytes: ByteArray, videoPid: Int): SliceInspect {
        val pids = HashSet<Int>()
        val videoPes = ArrayList<SlicePes>()
        var pos = 0
        while (pos + 188 <= bytes.size) {
            if (bytes[pos] != 0x47.toByte()) {
                pos++
                continue
            }
            val pkt = bytes.copyOfRange(pos, pos + 188)
            pos += 188
            val pid = ((pkt[1].toInt() and 0x1F) shl 8) or (pkt[2].toInt() and 0xFF)
            pids.add(pid)
            if (pid != videoPid) continue
            val pusi = (pkt[1].toInt() and 0x40) != 0
            if (!pusi) continue
            val afc = (pkt[3].toInt() ushr 4) and 3
            var payloadStart = 4
            if ((afc and 2) != 0) payloadStart += 1 + (pkt[4].toInt() and 0xFF)
            if (!((afc and 1) != 0) || payloadStart + 9 > 188) continue
            if (pkt[payloadStart] != 0.toByte() ||
                pkt[payloadStart + 1] != 0.toByte() ||
                pkt[payloadStart + 2] != 1.toByte()
            ) {
                continue
            }
            val flags = pkt[payloadStart + 7].toInt() and 0xFF
            if ((flags and 0x80) == 0) continue
            val pts = readPts5(pkt, payloadStart + 9) ?: continue
            val dts = if ((flags and 0x40) != 0) {
                readPts5(pkt, payloadStart + 14)
            } else {
                null
            }
            videoPes.add(SlicePes(pts, dts))
        }
        return SliceInspect(pids, videoPes)
    }

    private fun readPts5(bytes: ByteArray, offset: Int): Long? {
        if (offset + 5 > bytes.size) return null
        val b0 = bytes[offset].toLong() and 0xFF
        val b1 = bytes[offset + 1].toLong() and 0xFF
        val b2 = bytes[offset + 2].toLong() and 0xFF
        val b3 = bytes[offset + 3].toLong() and 0xFF
        val b4 = bytes[offset + 4].toLong() and 0xFF
        return (((b0 ushr 1) and 0x07L) shl 30) or
            (b1 shl 22) or
            ((b2 ushr 1) shl 15) or
            (b3 shl 7) or
            (b4 ushr 1)
    }

    private fun encodePts5(
        target: ByteArray,
        offset: Int,
        value: Long,
        prefix: Int
    ) {
        val v = value and ((1L shl 33) - 1L)
        target[offset] = (((prefix shl 4) or
            ((((v ushr 30) and 0x07L).toInt()) shl 1) or 1)).toByte()
        target[offset + 1] = ((v ushr 22) and 0xFFL).toByte()
        target[offset + 2] = ((((v ushr 15) and 0x7FL).toInt() shl 1) or 1).toByte()
        target[offset + 3] = ((v ushr 7) and 0xFFL).toByte()
        target[offset + 4] = ((((v and 0x7FL).toInt()) shl 1) or 1).toByte()
    }

    private fun patSection(pmtPid: Int): ByteArray {
        val section = ByteArray(16)
        section[0] = 0x00
        section[1] = 0xB0.toByte()
        section[2] = 0x0D
        section[3] = 0x00
        section[4] = 0x01
        section[5] = 0xC1.toByte()
        section[6] = 0x00
        section[7] = 0x00
        section[8] = 0x00
        section[9] = 0x01
        section[10] = (0xE0 or ((pmtPid ushr 8) and 0x1F)).toByte()
        section[11] = (pmtPid and 0xFF).toByte()
        return section
    }

    private fun pmtSection(
        videoPid: Int,
        streamType: Int,
        includeAudio: Boolean,
        includeVideo: Boolean = true
    ): ByteArray {
        val streams = ArrayList<Pair<Int, Int>>()
        if (includeAudio) streams.add(0x0F to 257)
        if (includeVideo) streams.add(streamType to videoPid)
        val sectionLength = 9 + streams.size * 5 + 4
        val section = ByteArray(3 + sectionLength)
        section[0] = 0x02
        section[1] = (0xB0 or ((sectionLength ushr 8) and 0x0F)).toByte()
        section[2] = (sectionLength and 0xFF).toByte()
        section[3] = 0x00
        section[4] = 0x01
        section[5] = 0xC1.toByte()
        section[6] = 0x00
        section[7] = 0x00
        section[8] = (0xE0 or ((videoPid ushr 8) and 0x1F)).toByte()
        section[9] = (videoPid and 0xFF).toByte()
        section[10] = 0xF0.toByte()
        section[11] = 0x00
        var offset = 12
        for ((type, pid) in streams) {
            section[offset] = (type and 0xFF).toByte()
            section[offset + 1] = (0xE0 or ((pid ushr 8) and 0x1F)).toByte()
            section[offset + 2] = (pid and 0xFF).toByte()
            section[offset + 3] = 0xF0.toByte()
            section[offset + 4] = 0x00
            offset += 5
        }
        return section
    }

    private inner class SyntheticTs(
        private val totalPackets: Int,
        private val videoPid: Int = 256,
        private val pmtPid: Int = 4095,
        private val streamType: Int = 0x1B,
        private val firstPts: Long = 90_000L,
        private val includeAudio: Boolean = true,
        private val includeVideoStream: Boolean = true
    ) {
        private val data = ByteArray(totalPackets * 188)

        init {
            for (index in 0 until totalPackets) {
                val offset = index * 188
                data[offset] = 0x47
                data[offset + 1] = 0x1F
                data[offset + 2] = 0xFF.toByte()
                data[offset + 3] = 0x10
                for (i in 4 until 188) {
                    data[offset + i] = 0xFF.toByte()
                }
            }
        }

        fun setPat(packetIndex: Int) {
            val payload = byteArrayOf(0x00) + patSection(pmtPid)
            writePacket(packetIndex, 0, pusi = true, payload = payload)
        }

        fun setPmt(packetIndex: Int) {
            val section = pmtSection(videoPid, streamType, includeAudio, includeVideoStream)
            val payload = byteArrayOf(0x00) + section
            writePacket(packetIndex, pmtPid, pusi = true, payload = payload)
        }

        fun putVideoPes(
            packetIndex: Int,
            ptsOffsetTicks: Long,
            keyframe: Boolean,
            reorderTicks: Long = 0L,
            continuationPackets: Int = 0
        ) {
            val mask = (1L shl 33) - 1L
            val pts = (firstPts + ptsOffsetTicks) and mask
            val dts = (pts - reorderTicks) and mask
            val pesHeader = ByteArray(19)
            pesHeader[0] = 0x00
            pesHeader[1] = 0x00
            pesHeader[2] = 0x01
            pesHeader[3] = 0xE0.toByte()
            val nalHeader = when (streamType) {
                0x24 -> if (keyframe) byteArrayOf(0x26, 0x01) else byteArrayOf(0x02, 0x01)
                else -> if (keyframe) byteArrayOf(0x65) else byteArrayOf(0x41)
            }
            val payloadData = byteArrayOf(0, 0, 0, 1, 0x09, 0x10) +
                byteArrayOf(0, 0, 0, 1) +
                nalHeader +
                ByteArray(16) { 0x55 }
            val pesLength = 3 + 10 + payloadData.size
            pesHeader[4] = ((pesLength ushr 8) and 0xFF).toByte()
            pesHeader[5] = (pesLength and 0xFF).toByte()
            pesHeader[6] = 0x84.toByte()
            pesHeader[7] = 0xC0.toByte()
            pesHeader[8] = 0x0A
            encodePts(pesHeader, 9, pts, prefix = 0x3)
            encodePts(pesHeader, 14, dts, prefix = 0x1)
            val tsPayload = ByteArray(184) { 0xFF.toByte() }
            pesHeader.copyInto(tsPayload, 0)
            payloadData.copyInto(tsPayload, pesHeader.size)
            writePacket(packetIndex, videoPid, pusi = true, payload = tsPayload)
            for (i in 1..continuationPackets) {
                writePacket(
                    packetIndex + i,
                    videoPid,
                    pusi = false,
                    payload = ByteArray(184) { 0xAA.toByte() }
                )
            }
        }

        fun build(): ByteArray = data

        private fun writePacket(
            packetIndex: Int,
            pid: Int,
            pusi: Boolean,
            payload: ByteArray
        ) {
            val offset = packetIndex * 188
            data[offset] = 0x47
            data[offset + 1] = ((if (pusi) 0x40 else 0) or ((pid ushr 8) and 0x1F)).toByte()
            data[offset + 2] = (pid and 0xFF).toByte()
            data[offset + 3] = 0x10
            val copyLength = minOf(184, payload.size)
            payload.copyInto(data, offset + 4, 0, copyLength)
            for (i in copyLength until 184) {
                data[offset + 4 + i] = 0xFF.toByte()
            }
        }

        private fun encodePts(
            target: ByteArray,
            offset: Int,
            value: Long,
            prefix: Int
        ) {
            val v = value and ((1L shl 33) - 1L)
            target[offset] = (((prefix shl 4) or
                ((((v ushr 30) and 0x07L).toInt()) shl 1) or 1)).toByte()
            target[offset + 1] = ((v ushr 22) and 0xFFL).toByte()
            target[offset + 2] = ((((v ushr 15) and 0x7FL).toInt() shl 1) or 1).toByte()
            target[offset + 3] = ((v ushr 7) and 0xFFL).toByte()
            target[offset + 4] = ((((v and 0x7FL).toInt()) shl 1) or 1).toByte()
        }
    }
}
