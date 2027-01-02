package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

class AviTailIndexStagerTest {

    @Test
    fun buildsAndPatchesStagedAviWithTrailingIdx1() {
        val all = syntheticAvi()
        val fileSize = all.size.toLong()
        val headSize = 1000
        val reader = reader(all)

        val plan = AviTailIndexStager.createStagedPlan(headSize, fileSize, reader)
        assertNotNull(plan)
        plan!!
        assertEquals(40, plan.moviOffset)
        assertEquals(952L, plan.newMoviSize)
        assertEquals(5080L, plan.idx1Offset)
        assertEquals(160L, plan.idx1Size)
        assertEquals(1160L, plan.newRiffSize)
        assertEquals(168, plan.idx1ChunkLength)

        val tmp = File.createTempFile("avi_stage_", ".avi")
        try {
            tmp.writeBytes(all.copyOfRange(0, headSize))
            tmp.appendBytes(all.copyOfRange(5080, 5080 + 168))
            RandomAccessFile(tmp, "rw").use {
                AviTailIndexStager.patchHeader(it, plan)
            }

            val staged = tmp.readBytes()
            assertEquals(1168, staged.size)
            assertEquals("RIFF", fourcc(staged, 0))
            assertEquals(1160L, readUInt32LE(staged, 4))
            assertEquals("AVI ", fourcc(staged, 8))
            assertEquals("LIST", fourcc(staged, 40))
            assertEquals(952L, readUInt32LE(staged, 44))
            assertEquals("movi", fourcc(staged, 48))
            assertEquals("idx1", fourcc(staged, 1000))
            assertEquals(160L, readUInt32LE(staged, 1004))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun rejectsIndexAlreadyInsideCopiedHead() {
        val all = syntheticAvi()
        assertNull(
            AviTailIndexStager.createStagedPlan(5100, 10000L, reader(all))
        )
    }

    @Test
    fun rejectsIndexLargerThanTrafficBudget() {
        val all = syntheticAvi()
        writeUInt32LE(
            all,
            5080 + 4,
            AviTailIndexStager.MAX_INDEX_BYTES + 16L
        )
        assertNull(
            AviTailIndexStager.createStagedPlan(
                1000,
                5080 + 8 + AviTailIndexStager.MAX_INDEX_BYTES + 16L,
                reader(all)
            )
        )
    }

    @Test
    fun rejectsNonAviOrTooSmallHead() {
        val all = syntheticAvi()
        all[8] = 'X'.code.toByte()
        assertNull(AviTailIndexStager.createStagedPlan(1000, all.size.toLong(), reader(all)))

        val valid = syntheticAvi()
        assertNull(AviTailIndexStager.createStagedPlan(20, valid.size.toLong(), reader(valid)))
    }

    @Test
    fun parsesLayoutFrameRateStreamsAndOpenDmlMarkers() {
        val built = DynamicAviBuilder(
            videoHandler = "H264",
            includeSuperIndex = true,
            includeOdml = true,
            appendSecondSegment = true
        ).build()
        val layout = AviTailIndexStager.parseLayout(
            built.bytes.size.toLong(),
            reader(built.bytes)
        )
        assertNotNull(layout)
        layout!!
        assertEquals(33333L, layout.microsPerFrame)
        assertEquals(320L, layout.totalFrames)
        assertEquals(2, layout.streams.size)
        val video = layout.videoStream!!
        assertEquals(0, video.index)
        assertEquals("vids", video.type)
        assertEquals("H264", video.handler)
        assertEquals(30L, video.rate)
        assertEquals(1L, video.scale)
        assertEquals(320L, video.length)
        assertEquals("auds", layout.streams[1].type)
        assertTrue(layout.hasOdml)
        assertTrue(layout.hasSuperIndex)
        assertTrue(layout.multiSegment)
        assertEquals(built.moviOffset.toLong(), layout.moviOffset)
        assertEquals(built.idx1Offset.toLong(), layout.idx1Offset)
        assertEquals((built.entries.size * 16).toLong(), layout.idx1Size)

        assertEquals(
            60L,
            AviTailIndexStager.targetFrameIndex(2_000_000L, video, 33333L)
        )
        assertEquals(
            150L,
            AviTailIndexStager.targetFrameIndex(5_000_000L, video, 33333L)
        )
        assertEquals(
            300L,
            AviTailIndexStager.targetFrameIndex(10_000_000L, video, 33333L)
        )
        val noRate = video.copy(scale = 0L, rate = 0L)
        assertEquals(
            299L,
            AviTailIndexStager.targetFrameIndex(10_000_000L, noRate, 33367L)
        )
    }

    @Test
    fun buildsDynamicPlanAndTrimsIndexForInterleavedAbsoluteOffsets() {
        val built = DynamicAviBuilder(absoluteOffsets = true).build()
        val marginBytes = 256L
        val plan = AviTailIndexStager.createDynamicPlan(
            built.bytes.size.toLong(),
            reader(built.bytes),
            marginBytes = marginBytes
        )
        assertNotNull(plan)
        plan!!
        assertEquals(listOf(60, 150, 300), plan.targetFrames)
        assertEquals(listOf(3, 3, 200), plan.keyframeFrames)
        val videoEntries = built.entries.filter { it.tag == "00dc" }
        assertEquals(
            listOf(
                videoEntries[60].offset,
                videoEntries[150].offset,
                videoEntries[300].offset
            ),
            plan.targetOffsets
        )
        assertFalse(plan.odml)
        assertFalse(plan.superIndex)
        assertFalse(plan.multiSegment)

        val target300End = videoEntries[300].chunkEnd
        val nextKeyframeEntry = videoEntries[310]
        val requiredLimit = maxOf(target300End + marginBytes, nextKeyframeEntry.chunkEnd)
        assertTrue(plan.copyEnd >= target300End)
        assertTrue(plan.copyEnd >= nextKeyframeEntry.chunkEnd)
        assertTrue(plan.copyEnd <= requiredLimit)
        assertEquals(310, plan.nextKeyframeFrame)
        assertEquals(10_333_333L, plan.availableDurationUs)
        val candidateTimes = VideoThumbnailPolicy.candidateTimesUs(
            plan.availableDurationUs,
            sequentialSeek = true
        )
        assertTrue(candidateTimes.all { it in 1L until plan.availableDurationUs })
        assertTrue(candidateTimes.all { it <= plan.availableDurationUs })
        val expectedIncluded = built.entries.filter { it.chunkEnd <= plan.copyEnd }
        assertEquals(expectedIncluded.size * 16, plan.idx1Entries.size)
        assertTrue(plan.idx1Entries.size < built.entries.size * 16)
        assertEquals(plan.copyEnd, expectedIncluded.maxOf { it.chunkEnd })
        assertEquals(
            plan.copyEnd - built.moviOffset - 8L,
            plan.newMoviSize
        )
        assertEquals(
            plan.copyEnd + 8L + plan.idx1Entries.size +
                (plan.idx1Entries.size and 1) - 8L,
            plan.newRiffSize
        )

        val staged = stageBytes(built.bytes, plan)
        assertEquals(plan.newRiffSize, readUInt32LE(staged, 4))
        assertEquals("LIST", fourcc(staged, built.moviOffset))
        assertEquals(plan.newMoviSize, readUInt32LE(staged, built.moviOffset + 4))
        assertEquals("idx1", fourcc(staged, plan.copyEnd.toInt()))
        assertEquals(
            plan.idx1Entries.size.toLong(),
            readUInt32LE(staged, plan.copyEnd.toInt() + 4)
        )
        val entries = parseEntries(
            staged,
            plan.copyEnd.toInt() + 8,
            plan.idx1Entries.size / 16
        )
        assertTrue(entries.isNotEmpty())
        assertTrue(entries.all { it.tag == "00dc" || it.tag == "01wb" })
        assertTrue(entries.any { it.tag == "00dc" && it.offset == videoEntries[60].offset })
        assertTrue(entries.any { it.tag == "00dc" && it.offset == videoEntries[300].offset })
        assertTrue(
            entries.any {
                it.tag == "00dc" && it.offset == nextKeyframeEntry.offset &&
                    (it.flags and 0x10L) != 0L
            }
        )
    }

    @Test
    fun buildsDynamicPlanForMoviRelativeOffsetsAndSecondVideoStream() {
        val built = DynamicAviBuilder(
            absoluteOffsets = false,
            videoStreamIndex = 1,
            keyframes = setOf(5, 210, 315)
        ).build()
        val plan = AviTailIndexStager.createDynamicPlan(
            built.bytes.size.toLong(),
            reader(built.bytes)
        )
        assertNotNull(plan)
        plan!!
        val videoEntries = built.entries.filter { it.tag == "01dc" }
        assertEquals(listOf(60, 150, 300), plan.targetFrames)
        assertEquals(listOf(5, 5, 210), plan.keyframeFrames)
        assertEquals(315, plan.nextKeyframeFrame)
        assertTrue(plan.availableDurationUs > 10_000_000L)
        assertEquals(
            listOf(
                videoEntries[60].offset,
                videoEntries[150].offset,
                videoEntries[300].offset
            ),
            plan.targetOffsets
        )
        val allTags = parseEntries(
            stageBytes(built.bytes, plan),
            plan.copyEnd.toInt() + 8,
            plan.idx1Entries.size / 16
        ).map { it.tag }.toSet()
        assertTrue(allTags.contains("01dc"))
        assertTrue(allTags.contains("00wb"))
        assertFalse(allTags.contains("01wb"))
        val staged = stageBytes(built.bytes, plan)
        val maxEntryEnd = parseEntries(
            staged,
            plan.copyEnd.toInt() + 8,
            plan.idx1Entries.size / 16
        ).maxOf { entry ->
            val base = if (built.absoluteOffsets) 0L else built.moviOffset + 8L
            base + entry.offset + 8L + entry.size + (entry.size and 1L)
        }
        assertTrue(maxEntryEnd <= plan.copyEnd)
    }

    @Test
    fun keyframeFallbackUsesFirstVideoChunkForEarlyTarget() {
        val built = DynamicAviBuilder(keyframes = setOf(100, 200, 310)).build()
        val plan = AviTailIndexStager.createDynamicPlan(
            built.bytes.size.toLong(),
            reader(built.bytes)
        )
        assertNotNull(plan)
        plan!!
        assertEquals(listOf(0, 100, 200), plan.keyframeFrames)
    }

    @Test
    fun returnsNullForMissingIdx1PureIndxBrokenLayoutOrMissingTargetFrames() {
        val noIdx1 = DynamicAviBuilder(includeIdx1 = false).build()
        assertNull(
            AviTailIndexStager.createDynamicPlan(
                noIdx1.bytes.size.toLong(),
                reader(noIdx1.bytes)
            )
        )

        val pureIndx = DynamicAviBuilder(
            includeIdx1 = false,
            includeSuperIndex = true,
            includeOdml = true
        ).build()
        assertNull(
            AviTailIndexStager.createDynamicPlan(
                pureIndx.bytes.size.toLong(),
                reader(pureIndx.bytes)
            )
        )

        val brokenRiff = DynamicAviBuilder().build().bytes.copyOf()
        brokenRiff[8] = 'X'.code.toByte()
        assertNull(
            AviTailIndexStager.createDynamicPlan(
                brokenRiff.size.toLong(),
                reader(brokenRiff)
            )
        )

        val badBuilt = DynamicAviBuilder().build()
        val badOffsets = badBuilt.bytes.copyOf()
        writeUInt32LE(badOffsets, badBuilt.idx1Offset + 8 + 8, 12L)
        assertNull(
            AviTailIndexStager.createDynamicPlan(
                badOffsets.size.toLong(),
                reader(badOffsets)
            )
        )

        val shortVideo = DynamicAviBuilder(
            frameCount = 10,
            totalFrames = 0L
        ).build()
        assertNull(
            AviTailIndexStager.createDynamicPlan(
                shortVideo.bytes.size.toLong(),
                reader(shortVideo.bytes)
            )
        )

        val noFutureKeyframe = DynamicAviBuilder(
            keyframes = setOf(3, 200)
        ).build()
        assertNull(
            AviTailIndexStager.createDynamicPlan(
                noFutureKeyframe.bytes.size.toLong(),
                reader(noFutureKeyframe.bytes)
            )
        )

        val noKeyframeFlags = DynamicAviBuilder(flagKeyframes = false).build()
        assertNull(
            AviTailIndexStager.createDynamicPlan(
                noKeyframeFlags.bytes.size.toLong(),
                reader(noKeyframeFlags.bytes)
            )
        )

        val truncatedIdx1 = DynamicAviBuilder().build()
        truncateChunkSize(truncatedIdx1.bytes, truncatedIdx1.idx1Offset, 0xFFFFFFL)
        assertNull(
            AviTailIndexStager.createDynamicPlan(
                truncatedIdx1.bytes.size.toLong(),
                reader(truncatedIdx1.bytes)
            )
        )
    }

    @Test
    fun buildsMinimalAviPlanForKnownDurationAndRewritesMoviIdx1Header() {
        val built = DynamicAviBuilder(
            frameCount = 300,
            totalFrames = 300,
            videoStreamLength = 300,
            keyframes = setOf(3, 40, 90, 200),
            includeSuperIndex = true
        ).build()
        val plan = AviTailIndexStager.createMinimalAviPlan(
            built.bytes.size.toLong(),
            reader(built.bytes)
        )
        assertNotNull(plan)
        plan!!
        assertTrue(plan.durationKnown)
        assertEquals(listOf(75, 150, 45), plan.targetFrames)
        assertEquals(listOf(40, 90, 40), plan.keyframeFrames)
        assertEquals(listOf(41, 102, 5), plan.syntheticTargetFrames)
        assertEquals(listOf(1_366_667L, 3_400_000L, 166_667L), plan.candidateTimesUs)
        assertEquals(103, plan.totalFrames)
        assertEquals(3, plan.gopPlans.size)
        assertFalse(String(plan.headerBytes, Charsets.ISO_8859_1).contains("indx"))

        val staged = materializeMinimalAvi(plan, built.bytes)
        val layout = AviTailIndexStager.parseLayout(staged.size.toLong(), reader(staged))
        assertNotNull(layout)
        layout!!
        assertEquals(plan.headerBytes.size.toLong(), layout.moviOffset)
        assertEquals(plan.moviListSize, readUInt32LE(staged, layout.moviOffset.toInt() + 4))
        assertEquals(103L, layout.totalFrames)
        assertEquals(103L, layout.videoStream!!.length)
        assertEquals(103L * 16L, layout.idx1Size)
        assertEquals(plan.idx1Entries.size / 16, 103)
        assertEquals(staged.size.toLong() - 8L, readUInt32LE(staged, 4))

        val moviDataStart = layout.moviOffset.toInt() + 12
        var expectedPos = moviDataStart
        val expectedFrames = ((40..45) + (40..75) + (90..150))
        val vEntries = built.entries.filter { it.tag == "00dc" }
        val segmentStarts = setOf(0, 6, 42)
        for (index in expectedFrames.indices) {
            val entry = AviTailIndexStager.parseIdx1Entry(
                staged,
                layout.idx1Offset.toInt() + 8 + index * 16
            )
            assertEquals("00dc", entry.tag)
            val absolute = (entry.offset + layout.moviOffset + 8L).toInt()
            assertEquals(expectedPos, absolute)
            assertEquals("00dc", fourcc(staged, absolute))
            assertEquals(readUInt32LE(staged, absolute + 4), entry.size)
            assertEquals(vEntries[expectedFrames[index]].size, entry.size)
            val isKeyframe = (entry.flags and 0x10L) != 0L
            assertEquals(index in segmentStarts, isKeyframe)
            expectedPos += 8 + entry.size.toInt() + (entry.size.toInt() and 1)
        }
        assertEquals(layout.moviEnd.toInt(), expectedPos)
        val moviPayload = String(
            staged,
            moviDataStart,
            (layout.moviEnd - moviDataStart).toInt(),
            Charsets.ISO_8859_1
        )
        assertFalse(moviPayload.contains("01wb"))
        val avihIndex = 24 + layout.avihPayloadOffset
        val strhIndex = 24 + layout.videoStrhPayloadOffset
        assertEquals(103L, readUInt32LE(staged, avihIndex + 16))
        assertEquals(0L, readUInt32LE(staged, strhIndex + 28))
        assertEquals(103L, readUInt32LE(staged, strhIndex + 32))
    }

    @Test
    fun minimalAviMaps2s5s10sWhenDurationUnknown() {
        val built = DynamicAviBuilder(
            frameCount = 310,
            totalFrames = 0L,
            videoStreamLength = 0L,
            keyframes = setOf(40, 100, 200)
        ).build()
        val plan = AviTailIndexStager.createMinimalAviPlan(
            built.bytes.size.toLong(),
            reader(built.bytes)
        )
        assertNotNull(plan)
        plan!!
        assertFalse(plan.durationKnown)
        assertEquals(listOf(60, 150, 300), plan.targetFrames)
        assertEquals(listOf(40, 100, 200), plan.keyframeFrames)
        assertEquals(listOf(20, 71, 172), plan.syntheticTargetFrames)
        assertEquals(listOf(666_667L, 2_366_667L, 5_733_333L), plan.candidateTimesUs)
        assertEquals(173, plan.totalFrames)
    }

    @Test
    fun minimalAviUsesSyncKeyframeSeekForH264() {
        val built = DynamicAviBuilder(
            frameCount = 300,
            totalFrames = 300,
            videoStreamLength = 300,
            keyframes = setOf(3, 40, 90, 200),
            videoHandler = "H264"
        ).build()
        val plan = AviTailIndexStager.createMinimalAviPlan(
            built.bytes.size.toLong(),
            reader(built.bytes)
        )
        assertNotNull(plan)
        plan!!
        assertTrue(plan.syncKeyframeSeek)
        assertEquals(listOf(75, 150, 45), plan.targetFrames)
        assertEquals(listOf(40, 90, 40), plan.keyframeFrames)
        assertEquals(listOf(6, 42, 0), plan.syntheticTargetFrames)
        assertEquals(103, plan.totalFrames)
        assertEquals(103, plan.idx1Entries.size / 16)
        val staged = materializeMinimalAvi(plan, built.bytes)
        val layout = AviTailIndexStager.parseLayout(staged.size.toLong(), reader(staged))
        assertNotNull(layout)
        layout!!
        assertEquals(103L, layout.videoStream!!.length)
        val starts = setOf(0, 6, 42)
        for (index in 0 until 103) {
            val entry = AviTailIndexStager.parseIdx1Entry(
                staged,
                layout.idx1Offset.toInt() + 8 + index * 16
            )
            assertEquals(index in starts, (entry.flags and 0x10L) != 0L)
        }
    }

    @Test
    fun minimalAviFallsBackToFirstVideoChunkWhenKeyframeFlagsMissing() {
        val built = DynamicAviBuilder(
            frameCount = 100,
            totalFrames = 100,
            videoStreamLength = 100,
            flagKeyframes = false
        ).build()
        val plan = AviTailIndexStager.createMinimalAviPlan(
            built.bytes.size.toLong(),
            reader(built.bytes)
        )
        assertNotNull(plan)
        plan!!
        assertEquals(listOf(24, 49, 14), plan.targetFrames)
        assertEquals(listOf(0, 0, 0), plan.keyframeFrames)
        assertEquals(listOf(39, 89, 14), plan.syntheticTargetFrames)
        assertEquals(90, plan.totalFrames)
        val staged = materializeMinimalAvi(plan, built.bytes)
        val layout = AviTailIndexStager.parseLayout(staged.size.toLong(), reader(staged))
        assertNotNull(layout)
        layout!!
        val starts = setOf(0, 15, 40)
        for (index in 0 until 90) {
            val entry = AviTailIndexStager.parseIdx1Entry(
                staged,
                layout.idx1Offset.toInt() + 8 + index * 16
            )
            assertEquals(index in starts, (entry.flags and 0x10L) != 0L)
        }
    }

    @Test
    fun minimalAviReturnsNullForMissingIdx1PureIndxOrUnresolvedTargets() {
        val noIdx1 = DynamicAviBuilder(includeIdx1 = false).build()
        assertNull(
            AviTailIndexStager.createMinimalAviPlan(
                noIdx1.bytes.size.toLong(),
                reader(noIdx1.bytes)
            )
        )
        val pureIndx = DynamicAviBuilder(
            frameCount = 300,
            totalFrames = 300,
            videoStreamLength = 300,
            includeIdx1 = false,
            includeSuperIndex = true,
            includeOdml = true
        ).build()
        assertNull(
            AviTailIndexStager.createMinimalAviPlan(
                pureIndx.bytes.size.toLong(),
                reader(pureIndx.bytes)
            )
        )
        val short = DynamicAviBuilder(
            frameCount = 20,
            totalFrames = 300,
            videoStreamLength = 300
        ).build()
        assertNull(
            AviTailIndexStager.createMinimalAviPlan(
                short.bytes.size.toLong(),
                reader(short.bytes)
            )
        )
        val broken = DynamicAviBuilder().build().bytes.copyOf()
        broken[8] = 'X'.code.toByte()
        assertNull(
            AviTailIndexStager.createMinimalAviPlan(
                broken.size.toLong(),
                reader(broken)
            )
        )
    }

    private fun materializeMinimalAvi(
        plan: AviTailIndexStager.MinimalAviPlan,
        source: ByteArray
    ): ByteArray {
        val out = ByteArrayOutputStream()
        assertTrue(AviTailIndexStager.writeMinimalAvi(out, plan, reader(source)))
        return out.toByteArray()
    }

    private data class BuiltEntry(
        val tag: String,
        val flags: Long,
        val offset: Long,
        val size: Long,
        val chunkEnd: Long
    )

    private data class BuiltAvi(
        val bytes: ByteArray,
        val moviOffset: Int,
        val idx1Offset: Int,
        val entries: List<BuiltEntry>,
        val absoluteOffsets: Boolean
    )

    private inner class DynamicAviBuilder(
        private val frameCount: Int = 320,
        private val totalFrames: Long = frameCount.toLong(),
        private val videoStreamLength: Long = frameCount.toLong(),
        private val microsPerFrame: Long = 33_333L,
        private val fpsScale: Long = 1L,
        private val fpsRate: Long = 30L,
        private val absoluteOffsets: Boolean = true,
        private val videoStreamIndex: Int = 0,
        private val keyframes: Set<Int> = setOf(3, 200, 310),
        private val flagKeyframes: Boolean = true,
        private val includeAudio: Boolean = true,
        private val includeIdx1: Boolean = true,
        private val includeSuperIndex: Boolean = false,
        private val includeOdml: Boolean = false,
        private val appendSecondSegment: Boolean = false,
        private val videoHandler: String = "XVID"
    ) {
        fun build(): BuiltAvi {
            val audioStreamIndex = if (videoStreamIndex == 0) 1 else 0
            val avih = ByteArray(56)
            writeUInt32LE(avih, 0, microsPerFrame)
            writeUInt32LE(avih, 16, totalFrames)
            writeUInt32LE(avih, 24, 2L)
            writeUInt32LE(avih, 32, 640L)
            writeUInt32LE(avih, 36, 360L)

            fun strh(type: String, handler: String, scale: Long, rate: Long, length: Long): ByteArray {
                val b = ByteArray(56)
                type.toByteArray(Charsets.ISO_8859_1).copyInto(b, 0)
                handler.toByteArray(Charsets.ISO_8859_1).copyInto(b, 4)
                writeUInt32LE(b, 20, scale)
                writeUInt32LE(b, 24, rate)
                writeUInt32LE(b, 32, length)
                return chunkBytes("strh", b)
            }

            fun strl(video: Boolean): ByteArray {
                val payload = ByteArrayOutputStream()
                if (video) {
                    payload.write(strh("vids", videoHandler, fpsScale, fpsRate, videoStreamLength))
                    if (includeSuperIndex) {
                        payload.write(chunkBytes("indx", ByteArray(24)))
                    }
                } else {
                    payload.write(strh("auds", "PCM ", 1L, 16_000L, 0L))
                }
                return listChunkBytes("strl", payload.toByteArray())
            }

            val hdrlPayload = ByteArrayOutputStream()
            hdrlPayload.write(chunkBytes("avih", avih))
            if (videoStreamIndex == 0) {
                hdrlPayload.write(strl(video = true))
                hdrlPayload.write(strl(video = false))
            } else {
                hdrlPayload.write(strl(video = false))
                hdrlPayload.write(strl(video = true))
            }
            if (includeOdml) {
                hdrlPayload.write(listChunkBytes("odml", chunkBytes("dmlh", ByteArray(8))))
            }
            val hdrl = listChunkBytes("hdrl", hdrlPayload.toByteArray())

            val moviOffset = 12 + hdrl.size
            val moviDataStart = moviOffset + 12
            val videoTag = "%02d".format(videoStreamIndex) + "dc"
            val audioTag = "%02d".format(audioStreamIndex) + "wb"
            val payload = ByteArrayOutputStream()
            val entries = ArrayList<BuiltEntry>()
            var cursor = moviDataStart.toLong()
            val relativeBase = moviOffset + 8L
            for (frame in 0 until frameCount) {
                val videoSize = 64L + (frame % 17)
                val videoFlags = if (flagKeyframes && frame in keyframes) 0x10L else 0L
                payload.write(chunkBytes(videoTag, ByteArray(videoSize.toInt())))
                val videoEnd = cursor + 8L + videoSize + (videoSize and 1L)
                entries.add(
                    BuiltEntry(
                        tag = videoTag,
                        flags = videoFlags,
                        offset = if (absoluteOffsets) cursor else cursor - relativeBase,
                        size = videoSize,
                        chunkEnd = videoEnd
                    )
                )
                cursor = videoEnd
                if (includeAudio) {
                    val audioSize = 32L
                    payload.write(chunkBytes(audioTag, ByteArray(audioSize.toInt())))
                    val audioEnd = cursor + 8L + audioSize
                    entries.add(
                        BuiltEntry(
                            tag = audioTag,
                            flags = 0x10L,
                            offset = if (absoluteOffsets) cursor else cursor - relativeBase,
                            size = audioSize,
                            chunkEnd = audioEnd
                        )
                    )
                    cursor = audioEnd
                }
            }
            val moviPayload = payload.toByteArray()
            val out = ByteArrayOutputStream()
            out.write(ByteArray(12))
            out.write(hdrl)
            out.write(listChunkBytes("movi", moviPayload))
            val idx1Offset = if (includeIdx1) out.size() else -1
            if (includeIdx1) {
                val raw = ByteArray(entries.size * 16)
                entries.forEachIndexed { index, entry ->
                    val base = index * 16
                    entry.tag.toByteArray(Charsets.ISO_8859_1).copyInto(raw, base)
                    writeUInt32LE(raw, base + 4, entry.flags)
                    writeUInt32LE(raw, base + 8, entry.offset)
                    writeUInt32LE(raw, base + 12, entry.size)
                }
                out.write(chunkBytes("idx1", raw))
            }
            val main = out.toByteArray()
            "RIFF".toByteArray(Charsets.ISO_8859_1).copyInto(main, 0)
            writeUInt32LE(main, 4, main.size.toLong() - 8L)
            "AVI ".toByteArray(Charsets.ISO_8859_1).copyInto(main, 8)
            if (!appendSecondSegment) {
                return BuiltAvi(main, moviOffset, idx1Offset, entries, absoluteOffsets)
            }
            writeUInt32LE(main, 4, main.size.toLong() - 8L)
            val secondPayload = chunkBytes("idx1", ByteArray(16))
            val second = ByteArray(12 + secondPayload.size)
            "RIFF".toByteArray(Charsets.ISO_8859_1).copyInto(second, 0)
            writeUInt32LE(second, 4, second.size.toLong() - 8L)
            "AVI ".toByteArray(Charsets.ISO_8859_1).copyInto(second, 8)
            secondPayload.copyInto(second, 12)
            return BuiltAvi(main + second, moviOffset, idx1Offset, entries, absoluteOffsets)
        }
    }

    private fun stageBytes(original: ByteArray, plan: AviTailIndexStager.DynamicPlan): ByteArray {
        val tmp = File.createTempFile("avi_dynamic_", ".avi")
        try {
            FileOutputStream(tmp).use {
                it.write(original.copyOfRange(0, plan.copyEnd.toInt()))
            }
            FileOutputStream(tmp, true).use {
                AviTailIndexStager.writeIndexChunk(it, plan)
            }
            RandomAccessFile(tmp, "rw").use {
                AviTailIndexStager.patchDynamicHeader(it, plan)
            }
            return tmp.readBytes()
        } finally {
            tmp.delete()
        }
    }

    private fun parseEntries(
        bytes: ByteArray,
        offset: Int,
        count: Int
    ): List<AviTailIndexStager.IndexEntry> {
        return (0 until count).map { index ->
            AviTailIndexStager.parseIdx1Entry(bytes, offset + index * 16)
        }
    }

    private fun truncateChunkSize(bytes: ByteArray, chunkOffset: Int, newSize: Long) {
        writeUInt32LE(bytes, chunkOffset + 4, newSize)
    }

    private fun listChunkBytes(type: String, payload: ByteArray): ByteArray {
        val size = 4 + payload.size
        val bytes = ByteArray(8 + size + (size and 1))
        "LIST".toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 0)
        writeUInt32LE(bytes, 4, size.toLong())
        type.toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 8)
        payload.copyInto(bytes, 12)
        return bytes
    }

    private fun chunkBytes(type: String, payload: ByteArray): ByteArray {
        val bytes = ByteArray(8 + payload.size + (payload.size and 1))
        type.toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 0)
        writeUInt32LE(bytes, 4, payload.size.toLong())
        payload.copyInto(bytes, 8)
        return bytes
    }

    private fun syntheticAvi(): ByteArray {
        val hdrl = listChunk("hdrl", 16)
        val movi = listChunk("movi", 5000)
        val junk = chunk("JUNK", 20)
        val idx1 = chunk("idx1", 160)
        val all = ByteArray(12) + hdrl + movi + junk + idx1
        "RIFF".toByteArray(Charsets.ISO_8859_1).copyInto(all, 0)
        writeUInt32LE(all, 4, (all.size - 8).toLong())
        "AVI ".toByteArray(Charsets.ISO_8859_1).copyInto(all, 8)
        return all
    }

    private fun reader(bytes: ByteArray) = AviTailIndexStager.ChunkReader { offset, length ->
        if (offset < 0L || offset >= bytes.size) {
            ByteArray(0)
        } else {
            val start = offset.toInt()
            val end = minOf(bytes.size, start + length)
            bytes.copyOfRange(start, end)
        }
    }

    private fun listChunk(type: String, payloadSize: Int): ByteArray {
        val size = 4 + payloadSize
        val bytes = ByteArray(8 + size + (size and 1))
        "LIST".toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 0)
        writeUInt32LE(bytes, 4, size.toLong())
        type.toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 8)
        return bytes
    }

    private fun chunk(type: String, size: Int): ByteArray {
        val bytes = ByteArray(8 + size + (size and 1))
        type.toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 0)
        writeUInt32LE(bytes, 4, size.toLong())
        return bytes
    }

    private fun fourcc(bytes: ByteArray, offset: Int): String =
        String(bytes, offset, 4, Charsets.ISO_8859_1)

    private fun readUInt32LE(bytes: ByteArray, offset: Int): Long {
        return (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }

    private fun writeUInt32LE(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
