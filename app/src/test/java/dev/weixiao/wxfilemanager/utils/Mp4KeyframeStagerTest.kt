package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Mp4KeyframeStagerTest {

    @Test
    fun stagesDefaultFractionKeyframesWithStco() {
        val source = SyntheticMp4()
        val bytes = source.build()
        val destination = File.createTempFile("keyframe_stage_", ".mp4")
        try {
            val result = Mp4KeyframeStager.stage(
                bytes.size.toLong(),
                sliceReader(bytes),
                destination
            )
            assertNotNull(result)
            result!!
            assertEquals(60_000_000L, result.durationUs)
            assertEquals(
                listOf(15_000_000L, 30_000_000L, 9_000_000L),
                result.targetsUs
            )
            assertEquals(3, result.keyframeCount)

            val output = destination.readBytes()
            val boxes = parseRemuxed(output)
            assertArrayEquals(
                concatBytes(
                    source.samplePayloads[5],
                    source.samplePayloads[15],
                    source.samplePayloads[30]
                ),
                boxes.mdatPayload
            )
            assertEquals(listOf(15_000L, 15_000L, 30_000L), boxes.sttsDeltas)
            assertEquals(
                listOf(
                    source.sampleSizes[5].toLong(),
                    source.sampleSizes[15].toLong(),
                    source.sampleSizes[30].toLong()
                ),
                boxes.stszSizes
            )
            assertEquals(listOf(1L, 2L, 3L), boxes.stssSamples)
            assertEquals(boxes.mdatPayloadStart.toLong(), boxes.stcoOffsets.first())
            assertEquals(1, boxes.trakCount)
        } finally {
            destination.delete()
        }
    }

    @Test
    fun stagesSequentialTwoFiveTenSecondTargets() {
        val source = SyntheticMp4()
        val bytes = source.build()
        val destination = File.createTempFile("keyframe_stage_", ".mp4")
        try {
            val result = Mp4KeyframeStager.stage(
                bytes.size.toLong(),
                sliceReader(bytes),
                destination,
                listOf(2_000_000L, 5_000_000L, 10_000_000L)
            )
            assertNotNull(result)
            assertEquals(3, result!!.keyframeCount)
            val boxes = parseRemuxed(destination.readBytes())
            assertArrayEquals(
                concatBytes(
                    source.samplePayloads[0],
                    source.samplePayloads[5],
                    source.samplePayloads[10]
                ),
                boxes.mdatPayload
            )
            assertEquals(listOf(5_000L, 5_000L, 50_000L), boxes.sttsDeltas)
        } finally {
            destination.delete()
        }
    }

    @Test
    fun usesStssNearestPreviousAndMultiSampleChunks() {
        val source = SyntheticMp4(
            sampleCount = 40,
            samplesPerChunk = 4,
            syncSamples1Based = listOf(1L, 10L, 20L, 31L)
        )
        val bytes = source.build()
        val destination = File.createTempFile("keyframe_stage_", ".mp4")
        try {
            val result = Mp4KeyframeStager.stage(
                bytes.size.toLong(),
                sliceReader(bytes),
                destination,
                listOf(5_000_000L, 12_000_000L, 25_000_000L)
            )
            assertNotNull(result)
            assertEquals(3, result!!.keyframeCount)
            val boxes = parseRemuxed(destination.readBytes())
            assertArrayEquals(
                concatBytes(
                    source.samplePayloads[0],
                    source.samplePayloads[9],
                    source.samplePayloads[19]
                ),
                boxes.mdatPayload
            )
            assertEquals(listOf(12_000L, 13_000L, 15_000L), boxes.sttsDeltas)
        } finally {
            destination.delete()
        }
    }

    @Test
    fun readsCo64ChunkOffsetsAndExtendedMdatHeader() {
        val source = SyntheticMp4(
            sampleCount = 20,
            useCo64 = true,
            extendedMdatSize = true,
            syncSamples1Based = listOf(1L, 6L, 11L, 16L)
        )
        val bytes = source.build()
        val destination = File.createTempFile("keyframe_stage_", ".mp4")
        try {
            val result = Mp4KeyframeStager.stage(
                bytes.size.toLong(),
                sliceReader(bytes),
                destination,
                listOf(2_000_000L, 5_000_000L, 10_000_000L)
            )
            assertNotNull(result)
            val boxes = parseRemuxed(destination.readBytes())
            assertArrayEquals(
                concatBytes(
                    source.samplePayloads[0],
                    source.samplePayloads[5],
                    source.samplePayloads[10]
                ),
                boxes.mdatPayload
            )
        } finally {
            destination.delete()
        }
    }

    @Test
    fun skipsAudioTrackBeforeVideoTrack() {
        val source = SyntheticMp4(audioTrackFirst = true)
        val bytes = source.build()
        val destination = File.createTempFile("keyframe_stage_", ".mp4")
        try {
            val result = Mp4KeyframeStager.stage(
                bytes.size.toLong(),
                sliceReader(bytes),
                destination
            )
            assertNotNull(result)
            assertEquals(60_000_000L, result!!.durationUs)
            val output = destination.readBytes()
            val boxes = parseRemuxed(output)
            assertEquals(1, boxes.trakCount)
            assertFalse(String(output, Charsets.ISO_8859_1).contains("soun"))
            assertTrue(String(output, Charsets.ISO_8859_1).contains("vide"))
        } finally {
            destination.delete()
        }
    }

    @Test
    fun treatsMissingStssAsAllSyncAndSupportsConstantStsz() {
        val source = SyntheticMp4(
            sampleCount = 20,
            withStss = false,
            constantSampleSize = 64L
        )
        val bytes = source.build()
        val destination = File.createTempFile("keyframe_stage_", ".mp4")
        try {
            val result = Mp4KeyframeStager.stage(
                bytes.size.toLong(),
                sliceReader(bytes),
                destination,
                listOf(2_000_000L, 5_000_000L, 10_000_000L)
            )
            assertNotNull(result)
            assertEquals(3, result!!.keyframeCount)
            val boxes = parseRemuxed(destination.readBytes())
            assertArrayEquals(
                concatBytes(
                    source.samplePayloads[2],
                    source.samplePayloads[5],
                    source.samplePayloads[10]
                ),
                boxes.mdatPayload
            )
            assertEquals(listOf(64L, 64L, 64L), boxes.stszSizes)
            assertEquals(listOf(5_000L, 5_000L, 10_000L), boxes.sttsDeltas)
        } finally {
            destination.delete()
        }
    }

    @Test
    fun handlesMoovLargerThanSixteenMegabytesWithTinyReads() {
        val fillerBytes = 17 * 1024 * 1024
        val source = SyntheticMp4(moovFillerBytes = fillerBytes)
        val bytes = source.build()
        assertTrue(bytes.size > 16 * 1024 * 1024)
        val destination = File.createTempFile("keyframe_stage_", ".mp4")
        val reader = CountingReader(sliceReader(bytes))
        try {
            val result = Mp4KeyframeStager.stage(
                bytes.size.toLong(),
                reader,
                destination
            )
            assertNotNull(result)
            assertEquals(3, result!!.keyframeCount)
            assertTrue(
                "expected tiny SMB reads, got ${reader.totalBytes}",
                reader.totalBytes < 1024L * 1024L
            )
            val boxes = parseRemuxed(destination.readBytes())
            assertArrayEquals(
                concatBytes(
                    source.samplePayloads[5],
                    source.samplePayloads[15],
                    source.samplePayloads[30]
                ),
                boxes.mdatPayload
            )
        } finally {
            destination.delete()
        }
    }

    @Test
    fun returnsNullOnAnomalousLayoutAndLegacyFallbackStillWorks() {
        val broken = SyntheticMp4(corruptChunkOffset = true).build()
        val destination = File.createTempFile("keyframe_stage_", ".mp4")
        try {
            assertNull(
                Mp4KeyframeStager.stage(
                    broken.size.toLong(),
                    sliceReader(broken),
                    destination
                )
            )
            assertFalse(destination.exists())
        } finally {
            destination.delete()
        }

        val valid = SyntheticMp4().build()
        val headSize = 1024
        val head = valid.copyOf(headSize)
        val tailStart = headSize.toLong()
        val tail = valid.copyOfRange(headSize, valid.size)
        val plan = Mp4TailMoovStager.createStagedPlan(
            head,
            tail,
            tailStart,
            valid.size.toLong()
        )
        assertNotNull(plan)
    }

    @Test
    fun returnsNullForTruncatedFile() {
        val bytes = SyntheticMp4().build()
        val truncated = bytes.copyOf(bytes.size - 100)
        val destination = File.createTempFile("keyframe_stage_", ".mp4")
        try {
            assertNull(
                Mp4KeyframeStager.stage(
                    truncated.size.toLong(),
                    sliceReader(truncated),
                    destination
                )
            )
        } finally {
            destination.delete()
        }
    }

    @Test
    fun propagatesCancellationFromRangeReader() {
        val bytes = SyntheticMp4().build()
        val destination = File.createTempFile("keyframe_stage_", ".mp4")
        try {
            var cancelled = false
            try {
                Mp4KeyframeStager.stage(
                    bytes.size.toLong(),
                    Mp4DurationProbe.RangeReader { _, _ ->
                        throw java.util.concurrent.CancellationException("cancelled")
                    },
                    destination
                )
            } catch (_: java.util.concurrent.CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertFalse(destination.exists())
        } finally {
            destination.delete()
        }
    }

    private class CountingReader(
        private val delegate: Mp4DurationProbe.RangeReader
    ) : Mp4DurationProbe.RangeReader {
        var totalBytes = 0L
        override fun read(offset: Long, length: Int): ByteArray {
            val data = delegate.read(offset, length)
            totalBytes += data.size.toLong()
            return data
        }
    }

    private fun sliceReader(bytes: ByteArray) = Mp4DurationProbe.RangeReader { offset, length ->
        if (offset >= bytes.size) {
            ByteArray(0)
        } else {
            val start = offset.toInt()
            val end = minOf(bytes.size, start + length)
            bytes.copyOfRange(start, end)
        }
    }

    private data class TestBox(
        val type: String,
        val offset: Int,
        val headerSize: Int,
        val size: Int
    )

    private data class RemuxInfo(
        val mdatPayload: ByteArray,
        val mdatPayloadStart: Int,
        val sttsDeltas: List<Long>,
        val stszSizes: List<Long>,
        val stssSamples: List<Long>,
        val stcoOffsets: List<Long>,
        val trakCount: Int
    )

    private fun parseRemuxed(bytes: ByteArray): RemuxInfo {
        val top = childrenOf(bytes, 0, bytes.size)
        val mdat = top.first { it.type == "mdat" }
        val moov = top.first { it.type == "moov" }
        val mdatPayloadStart = mdat.offset + mdat.headerSize
        val mdatPayload = bytes.copyOfRange(mdatPayloadStart, mdat.offset + mdat.size)
        val moovChildren = childrenOf(
            bytes,
            moov.offset + moov.headerSize,
            moov.offset + moov.size
        )
        val traks = moovChildren.filter { it.type == "trak" }
        val mdia = childBox(bytes, traks.first(), "mdia")!!
        val minf = childBox(bytes, mdia, "minf")!!
        val stbl = childBox(bytes, minf, "stbl")!!
        val stts = childBox(bytes, stbl, "stts")!!
        val stsz = childBox(bytes, stbl, "stsz")!!
        val stss = childBox(bytes, stbl, "stss")!!
        val stco = childBox(bytes, stbl, "stco") ?: childBox(bytes, stbl, "co64")!!

        val sttsPayload = payloadOf(bytes, stts)
        val sttsCount = readUInt32BE(sttsPayload, 4).toInt()
        val deltas = ArrayList<Long>(sttsCount)
        for (index in 0 until sttsCount) {
            val count = readUInt32BE(sttsPayload, 8 + index * 8)
            val delta = readUInt32BE(sttsPayload, 12 + index * 8)
            repeat(count.toInt()) { deltas.add(delta) }
        }

        val stszPayload = payloadOf(bytes, stsz)
        val stszCount = readUInt32BE(stszPayload, 8).toInt()
        val sizes = ArrayList<Long>(stszCount)
        for (index in 0 until stszCount) {
            sizes.add(readUInt32BE(stszPayload, 12 + index * 4))
        }

        val stssPayload = payloadOf(bytes, stss)
        val stssCount = readUInt32BE(stssPayload, 4).toInt()
        val syncSamples = ArrayList<Long>(stssCount)
        for (index in 0 until stssCount) {
            syncSamples.add(readUInt32BE(stssPayload, 8 + index * 4))
        }

        val stcoPayload = payloadOf(bytes, stco)
        val stcoCount = readUInt32BE(stcoPayload, 4).toInt()
        val offsets = ArrayList<Long>(stcoCount)
        for (index in 0 until stcoCount) {
            if (stco.type == "co64") {
                offsets.add(readUInt64BE(stcoPayload, 8 + index * 8))
            } else {
                offsets.add(readUInt32BE(stcoPayload, 8 + index * 4))
            }
        }
        return RemuxInfo(
            mdatPayload = mdatPayload,
            mdatPayloadStart = mdatPayloadStart,
            sttsDeltas = deltas,
            stszSizes = sizes,
            stssSamples = syncSamples,
            stcoOffsets = offsets,
            trakCount = traks.size
        )
    }

    private fun childrenOf(bytes: ByteArray, start: Int, end: Int): List<TestBox> {
        val result = ArrayList<TestBox>()
        var offset = start
        while (offset + 8 <= end) {
            val size32 = readUInt32BE(bytes, offset)
            val type = String(bytes, offset + 4, 4, Charsets.ISO_8859_1)
            var headerSize = 8
            val size: Int
            if (size32 == 1L) {
                headerSize = 16
                size = readUInt64BE(bytes, offset + 8).toInt()
            } else {
                size = size32.toInt()
            }
            if (size < headerSize || offset + size > end) break
            result.add(TestBox(type, offset, headerSize, size))
            offset += size
        }
        return result
    }

    private fun childBox(bytes: ByteArray, parent: TestBox, type: String): TestBox? {
        return childrenOf(
            bytes,
            parent.offset + parent.headerSize,
            parent.offset + parent.size
        ).firstOrNull { it.type == type }
    }

    private fun payloadOf(bytes: ByteArray, box: TestBox): ByteArray {
        return bytes.copyOfRange(box.offset + box.headerSize, box.offset + box.size)
    }

    private inner class SyntheticMp4(
        val sampleCount: Int = 60,
        val sampleDurationTicks: Long = 1000L,
        val timescale: Long = 1000L,
        rawSampleSizes: List<Int> = List(sampleCount) { 40 + (it % 7) },
        private val constantSampleSize: Long? = null,
        val samplesPerChunk: Long = 1L,
        val syncSamples1Based: List<Long> = (1..sampleCount step 5).map { it.toLong() },
        val withStss: Boolean = true,
        val useCo64: Boolean = false,
        val extendedMdatSize: Boolean = false,
        val audioTrackFirst: Boolean = false,
        val moovFillerBytes: Int = 0,
        val corruptChunkOffset: Boolean = false,
        val mdhdDurationTicks: Long = sampleCount * sampleDurationTicks,
        val sttsEntries: List<Pair<Long, Long>> =
            listOf(sampleCount.toLong() to sampleDurationTicks)
    ) {
        val sampleSizes: List<Int> = if (constantSampleSize != null) {
            List(sampleCount) { constantSampleSize.toInt() }
        } else {
            rawSampleSizes
        }
        val samplePayloads: List<ByteArray> = sampleSizes.mapIndexed { index, size ->
            ByteArray(size) { ((index * 17 + it) % 251).toByte() }
        }

        fun build(): ByteArray {
            val ftyp = box("ftyp", ftypPayload())
            val mdatPayload = concatBytes(*samplePayloads.toTypedArray())
            val mdatHeaderSize = if (extendedMdatSize) 16 else 8
            val mdatHeader = ByteArray(mdatHeaderSize)
            if (extendedMdatSize) {
                writeUInt32BE(mdatHeader, 0, 1L)
                writeAscii(mdatHeader, 4, "mdat")
                writeUInt64BE(mdatHeader, 8, 16L + mdatPayload.size)
            } else {
                writeUInt32BE(mdatHeader, 0, 8L + mdatPayload.size)
                writeAscii(mdatHeader, 4, "mdat")
            }

            val mdatPayloadStart = ftyp.size + mdatHeaderSize
            val sampleOffsets = LongArray(sampleCount)
            var cursor = mdatPayloadStart.toLong()
            for (index in 0 until sampleCount) {
                sampleOffsets[index] = cursor
                cursor += sampleSizes[index]
            }
            val chunkCount = ((sampleCount + samplesPerChunk - 1L) / samplesPerChunk).toInt()
            val chunkOffsets = LongArray(chunkCount)
            for (chunk in 0 until chunkCount) {
                val firstSample = (chunk * samplesPerChunk).toInt()
                chunkOffsets[chunk] = if (corruptChunkOffset) {
                    ftyp.size.toLong()
                } else if (firstSample < sampleCount) {
                    sampleOffsets[firstSample]
                } else {
                    cursor
                }
            }

            val movieTimescale = 1000L
            val movieDuration = mdhdDurationTicks * movieTimescale / timescale
            val mvhd = box("mvhd", mvhdPayload(movieTimescale, movieDuration))
            val videoTrak = videoTrak(sampleOffsets, chunkOffsets)
            val audioTrak = if (audioTrackFirst) audioTrak() else null
            val filler = if (moovFillerBytes > 0) {
                box("free", ByteArray(moovFillerBytes))
            } else {
                null
            }
            val moovPayload = concatBytes(
                mvhd,
                filler ?: ByteArray(0),
                audioTrak ?: ByteArray(0),
                videoTrak
            )
            val moov = box("moov", moovPayload)
            return concatBytes(ftyp, mdatHeader, mdatPayload, moov)
        }

        private fun videoTrak(
            sampleOffsets: LongArray,
            chunkOffsets: LongArray
        ): ByteArray {
            val tkhd = box("tkhd", tkhdPayload(1L, 1920, 1080))
            val mdhd = box("mdhd", mdhdPayload(timescale, mdhdDurationTicks))
            val hdlr = box("hdlr", hdlrPayload("vide"))
            val sttsPayload = ByteArray(8 + sttsEntries.size * 8)
            writeUInt32BE(sttsPayload, 0, 0L)
            writeUInt32BE(sttsPayload, 4, sttsEntries.size.toLong())
            for (index in sttsEntries.indices) {
                writeUInt32BE(sttsPayload, 8 + index * 8, sttsEntries[index].first)
                writeUInt32BE(sttsPayload, 12 + index * 8, sttsEntries[index].second)
            }
            val stts = box("stts", sttsPayload)
            val boxes = ArrayList<ByteArray>()
            boxes.add(box("stsd", stsdPayload()))
            boxes.add(stts)
            if (withStss) {
                val stssPayload = ByteArray(8 + syncSamples1Based.size * 4)
                writeUInt32BE(stssPayload, 0, 0L)
                writeUInt32BE(stssPayload, 4, syncSamples1Based.size.toLong())
                for (index in syncSamples1Based.indices) {
                    writeUInt32BE(stssPayload, 8 + index * 4, syncSamples1Based[index])
                }
                boxes.add(box("stss", stssPayload))
            }
            val stscPayload = ByteArray(8 + 12)
            writeUInt32BE(stscPayload, 0, 0L)
            writeUInt32BE(stscPayload, 4, 1L)
            writeUInt32BE(stscPayload, 8, 1L)
            writeUInt32BE(stscPayload, 12, samplesPerChunk)
            writeUInt32BE(stscPayload, 16, 1L)
            boxes.add(box("stsc", stscPayload))
            val stszPayload = if (constantSampleSize != null) {
                val payload = ByteArray(12)
                writeUInt32BE(payload, 0, 0L)
                writeUInt32BE(payload, 4, constantSampleSize)
                writeUInt32BE(payload, 8, sampleCount.toLong())
                payload
            } else {
                val payload = ByteArray(12 + sampleSizes.size * 4)
                writeUInt32BE(payload, 0, 0L)
                writeUInt32BE(payload, 4, 0L)
                writeUInt32BE(payload, 8, sampleSizes.size.toLong())
                for (index in sampleSizes.indices) {
                    writeUInt32BE(payload, 12 + index * 4, sampleSizes[index].toLong())
                }
                payload
            }
            boxes.add(box("stsz", stszPayload))
            val entrySize = if (useCo64) 8 else 4
            val chunkPayload = ByteArray(8 + chunkOffsets.size * entrySize)
            writeUInt32BE(chunkPayload, 0, 0L)
            writeUInt32BE(chunkPayload, 4, chunkOffsets.size.toLong())
            for (index in chunkOffsets.indices) {
                if (useCo64) {
                    writeUInt64BE(chunkPayload, 8 + index * 8, chunkOffsets[index])
                } else {
                    writeUInt32BE(chunkPayload, 8 + index * 4, chunkOffsets[index])
                }
            }
            boxes.add(box(if (useCo64) "co64" else "stco", chunkPayload))
            val stbl = box("stbl", concatBytes(*boxes.toTypedArray()))
            val minf = box(
                "minf",
                concatBytes(box("vmhd", vmhdPayload()), dinfBox(), stbl)
            )
            val mdia = box("mdia", concatBytes(mdhd, hdlr, minf))
            return box("trak", concatBytes(tkhd, mdia))
        }

        private fun audioTrak(): ByteArray {
            val tkhd = box("tkhd", tkhdPayload(2L, 0, 0))
            val mdhd = box("mdhd", mdhdPayload(48_000L, 30L * 48_000L))
            val hdlr = box("hdlr", hdlrPayload("soun"))
            val minf = box("minf", ByteArray(0))
            val mdia = box("mdia", concatBytes(mdhd, hdlr, minf))
            return box("trak", concatBytes(tkhd, mdia))
        }

        private fun ftypPayload(): ByteArray {
            val payload = ByteArray(20)
            writeAscii(payload, 0, "isom")
            writeUInt32BE(payload, 4, 512L)
            writeAscii(payload, 8, "isom")
            writeAscii(payload, 12, "iso2")
            writeAscii(payload, 16, "mp41")
            return payload
        }

        private fun mvhdPayload(movieTimescale: Long, movieDuration: Long): ByteArray {
            val payload = ByteArray(100)
            writeUInt32BE(payload, 0, 0L)
            writeUInt32BE(payload, 12, movieTimescale)
            writeUInt32BE(payload, 16, movieDuration)
            writeUInt32BE(payload, 20, 0x00010000L)
            writeUInt32BE(payload, 32, 0x00010000L)
            writeUInt32BE(payload, 48, 0x40000000L)
            writeUInt32BE(payload, 64, 0x40000000L)
            writeUInt32BE(payload, 96, 3L)
            return payload
        }

        private fun tkhdPayload(trackId: Long, width: Int, height: Int): ByteArray {
            val payload = ByteArray(84)
            writeUInt32BE(payload, 0, 3L)
            writeUInt32BE(payload, 12, trackId)
            writeUInt32BE(payload, 20, mdhdDurationTicks * 1000L / timescale)
            writeUInt32BE(payload, 40, 0x00010000L)
            writeUInt32BE(payload, 56, 0x40000000L)
            writeUInt32BE(payload, 72, 0x40000000L)
            writeUInt32BE(payload, 76, width.toLong() shl 16)
            writeUInt32BE(payload, 80, height.toLong() shl 16)
            return payload
        }

        private fun mdhdPayload(trackTimescale: Long, trackDuration: Long): ByteArray {
            val payload = ByteArray(24)
            writeUInt32BE(payload, 0, 0L)
            writeUInt32BE(payload, 12, trackTimescale)
            writeUInt32BE(payload, 16, trackDuration)
            writeUInt32BE(payload, 20, 0x55C4L)
            return payload
        }

        private fun hdlrPayload(handlerType: String): ByteArray {
            val payload = ByteArray(25)
            writeUInt32BE(payload, 4, 0L)
            writeAscii(payload, 8, handlerType)
            return payload
        }

        private fun vmhdPayload(): ByteArray {
            val payload = ByteArray(12)
            writeUInt32BE(payload, 0, 1L)
            return payload
        }

        private fun dinfBox(): ByteArray {
            val drefPayload = ByteArray(4 + 4 + 12)
            writeUInt32BE(drefPayload, 0, 0L)
            writeUInt32BE(drefPayload, 4, 1L)
            writeUInt32BE(drefPayload, 8, 12L)
            writeAscii(drefPayload, 12, "url ")
            writeUInt32BE(drefPayload, 16, 1L)
            return box("dinf", box("dref", drefPayload))
        }

        private fun stsdPayload(): ByteArray {
            val entry = box("avc1", ByteArray(78))
            val payload = ByteArray(8 + entry.size)
            writeUInt32BE(payload, 0, 0L)
            writeUInt32BE(payload, 4, 1L)
            entry.copyInto(payload, 8)
            return payload
        }
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val output = ByteArray(8 + payload.size)
        writeUInt32BE(output, 0, output.size.toLong())
        writeAscii(output, 4, type)
        payload.copyInto(output, 8)
        return output
    }

    private fun concatBytes(vararg parts: ByteArray): ByteArray {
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

    private fun readUInt32BE(bytes: ByteArray, offset: Int): Long {
        return ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)
    }

    private fun readUInt64BE(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = (value shl 8) or (bytes[offset + index].toLong() and 0xFF)
        }
        return value
    }

    private fun writeUInt32BE(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = (value ushr 24).toByte()
        bytes[offset + 1] = (value ushr 16).toByte()
        bytes[offset + 2] = (value ushr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }

    private fun writeUInt64BE(bytes: ByteArray, offset: Int, value: Long) {
        for (index in 0 until 8) {
            bytes[offset + index] = (value ushr (56 - index * 8)).toByte()
        }
    }

    private fun writeAscii(bytes: ByteArray, offset: Int, value: String) {
        for (index in value.indices) {
            bytes[offset + index] = value[index].code.toByte()
        }
    }
}
