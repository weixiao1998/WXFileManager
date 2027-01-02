package dev.weixiao.wxfilemanager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoThumbnailPolicyTest {

    @Test
    fun candidateTimesUseThreeSyncPointsWithoutOpeningFrame() {
        val durationUs = 60_000_000L
        val times = VideoThumbnailPolicy.candidateTimesUs(durationUs)

        assertEquals(listOf(15_000_000L, 30_000_000L, 9_000_000L), times)
        assertTrue(times.all { it in 1L until durationUs })
        assertFalse(times.contains(0L))
    }

    @Test
    fun candidateTimesKeepQuarterPointForLongIndexedVideos() {
        val durationUs = 2L * 60L * 60L * 1_000_000L
        val times = VideoThumbnailPolicy.candidateTimesUs(durationUs)

        assertEquals(3, times.size)
        assertEquals(durationUs / 4L, times.first())
        assertEquals(listOf(1_800_000_000L, 3_600_000_000L, 1_080_000_000L), times)
        assertTrue(times.all { it in 1L until durationUs })
        assertEquals(times.size, times.distinct().size)
    }

    @Test
    fun candidateTimesUseNearbyAscendingPointsForSequentialFormats() {
        val longDurationUs = 2L * 60L * 60L * 1_000_000L
        val longTimes = VideoThumbnailPolicy.candidateTimesUs(
            longDurationUs,
            sequentialSeek = true
        )
        assertEquals(listOf(2_000_000L, 5_000_000L, 10_000_000L), longTimes)
        assertEquals(longTimes.sorted(), longTimes)
        assertTrue(longTimes.first() <= 15_000_000L)

        val shortTimes = VideoThumbnailPolicy.candidateTimesUs(
            4_000_000L,
            sequentialSeek = true
        )
        assertEquals(listOf(1_000_000L, 2_000_000L, 3_000_000L), shortTimes)
        assertEquals(shortTimes.sorted(), shortTimes)
        assertFalse(shortTimes.contains(0L))
    }

    @Test
    fun candidateTimesKeepThreePointsForShortVideos() {
        val durationUs = 400_000L
        val times = VideoThumbnailPolicy.candidateTimesUs(durationUs)

        assertEquals(listOf(100_000L, 200_000L, 60_000L), times)
        assertTrue(times.all { it in 1L until durationUs })
        assertEquals(times.size, times.distinct().size)
    }

    @Test
    fun candidateTimesStayDeduplicatedForTinyDurations() {
        val times = VideoThumbnailPolicy.candidateTimesUs(10L)

        assertEquals(times.size, times.distinct().size)
        assertTrue(times.all { it in 1L until 10L })
    }

    @Test
    fun candidateTimesUseFallbackSequenceWhenDurationUnknown() {
        val indexed = VideoThumbnailPolicy.candidateTimesUs(0L)
        assertEquals(listOf(2_000_000L, 4_000_000L, 1_000_000L), indexed)
        assertEquals(indexed.size, indexed.distinct().size)
        assertFalse(indexed.contains(0L))

        val sequential = VideoThumbnailPolicy.candidateTimesUs(0L, sequentialSeek = true)
        assertEquals(listOf(1_000_000L, 2_000_000L, 5_000_000L), sequential)
        assertEquals(sequential.sorted(), sequential)
    }

    @Test
    fun fallbackCandidateTimesSpanLaterPartForSequentialFormats() {
        val durationUs = 2L * 60L * 60L * 1_000_000L
        val times = VideoThumbnailPolicy.fallbackCandidateTimesUs(
            durationUs,
            sequentialSeek = true
        )

        assertEquals(
            listOf(1_080_000_000L, 1_800_000_000L, 3_600_000_000L),
            times
        )
        assertTrue(
            VideoThumbnailPolicy.fallbackCandidateTimesUs(10_000_000L, true).isEmpty()
        )
        assertTrue(VideoThumbnailPolicy.fallbackCandidateTimesUs(0L, true).isEmpty())
        assertTrue(VideoThumbnailPolicy.fallbackCandidateTimesUs(durationUs, false).isEmpty())
    }

    @Test
    fun sequentialScanFormatDetection() {
        assertTrue(VideoThumbnailPolicy.isSequentialScanFormat("/a/b/clip.ts"))
        assertTrue(VideoThumbnailPolicy.isSequentialScanFormat("smb://share/dir/movie.RMVB"))
        assertTrue(VideoThumbnailPolicy.isSequentialScanFormat("C:\\videos\\old.AVI"))
        assertTrue(VideoThumbnailPolicy.isSequentialScanFormat("/tmp/x.flv"))

        assertFalse(VideoThumbnailPolicy.isSequentialScanFormat("/a/b/clip.mp4"))
        assertFalse(VideoThumbnailPolicy.isSequentialScanFormat("/a/b/clip.mkv"))
        assertFalse(VideoThumbnailPolicy.isSequentialScanFormat("/dir.mp4/video"))
        assertFalse(VideoThumbnailPolicy.isSequentialScanFormat(null))
        assertFalse(VideoThumbnailPolicy.isSequentialScanFormat(""))
    }

    @Test
    fun sequentialSeekDecisionUsesSharedContainerHints() {
        assertFalse(VideoThumbnailPolicy.shouldUseSequentialSeek("/a/b/clip.mp4"))
        assertTrue(
            VideoThumbnailPolicy.shouldUseSequentialSeek(
                "/a/b/clip.mp4",
                VideoThumbnailPolicy.SequentialSeekHints(tailMoovStaged = true)
            )
        )
        assertTrue(
            VideoThumbnailPolicy.shouldUseSequentialSeek(
                "/a/b/clip.mp4",
                VideoThumbnailPolicy.SequentialSeekHints(tailIndexStaged = true)
            )
        )
        assertTrue(
            VideoThumbnailPolicy.shouldUseSequentialSeek(
                "/a/b/clip.mp4",
                VideoThumbnailPolicy.SequentialSeekHints(zeroDurationTs = true)
            )
        )
        assertTrue(
            VideoThumbnailPolicy.shouldUseSequentialSeek(
                "/a/b/clip.mp4",
                VideoThumbnailPolicy.SequentialSeekHints(tsFallbackSequential = true)
            )
        )
        assertFalse(
            VideoThumbnailPolicy.shouldUseSequentialSeek(
                "/a/b/clip.ts",
                VideoThumbnailPolicy.SequentialSeekHints(tsSliceStaged = true)
            )
        )
        assertTrue(VideoThumbnailPolicy.shouldUseSequentialSeek("/a/b/clip.avi"))
        val durationUs = 60_000_000L
        assertEquals(
            VideoThumbnailPolicy.candidateTimesUs(durationUs, sequentialSeek = true),
            VideoThumbnailPolicy.candidateTimesUs(
                durationUs,
                VideoThumbnailPolicy.shouldUseSequentialSeek(
                    "/a/b/clip.mp4",
                    VideoThumbnailPolicy.SequentialSeekHints(tailMoovStaged = true)
                )
            )
        )
    }

    @Test
    fun samplePositionsIgnoreOuterTenPercentBorder() {
        val xs = VideoThumbnailPolicy.samplePositions(1920)
        val ys = VideoThumbnailPolicy.samplePositions(1080)

        assertEquals(12, xs.size)
        assertEquals(12, ys.size)
        assertTrue(xs.first() > 192)
        assertTrue(xs.last() < 1920 - 192)
        assertTrue(ys.first() > 108)
        assertTrue(ys.last() < 1080 - 108)
        // 2.35:1 letterbox bars on a 1080p frame occupy y < 132 and y > 948.
        assertTrue(ys.all { it in 132..948 })
        assertTrue(xs.all { it in 0 until 1920 })
    }

    @Test
    fun centerSampleRegionUsesCenteredSquare() {
        val landscape = VideoThumbnailPolicy.centerSampleRegion(1920, 1080)!!
        assertEquals(420, landscape.offsetX)
        assertEquals(0, landscape.offsetY)
        assertEquals(1080, landscape.size)

        val portrait = VideoThumbnailPolicy.centerSampleRegion(1080, 1920)!!
        assertEquals(0, portrait.offsetX)
        assertEquals(420, portrait.offsetY)
        assertEquals(1080, portrait.size)

        assertNull(VideoThumbnailPolicy.centerSampleRegion(0, 1080))
    }

    @Test
    fun pureBlackFrameIsRejected() {
        val quality = VideoThumbnailPolicy.evaluate(fill(BLACK))

        assertEquals(0.0, quality.averageLuma, 0.001)
        assertEquals(1.0, quality.darkRatio, 0.001)
        assertEquals(0.0, quality.brightRatio, 0.001)
        assertEquals(0.0, quality.nonDominantRatio, 0.001)
        assertTrue(quality.score < 0.05)
        assertTrue(quality.isLowInformation)
        assertFalse(quality.isUsable)
        assertFalse(quality.isGoodEnough)
    }

    @Test
    fun pureWhiteFrameIsRejected() {
        val quality = VideoThumbnailPolicy.evaluate(fill(WHITE))

        assertEquals(255.0, quality.averageLuma, 0.001)
        assertEquals(1.0, quality.brightRatio, 0.001)
        assertEquals(0.0, quality.nonDominantRatio, 0.001)
        assertTrue(quality.score < 0.05)
        assertTrue(quality.isLowInformation)
        assertFalse(quality.isUsable)
        assertFalse(quality.isGoodEnough)
    }

    @Test
    fun blackBackgroundWithWhiteTextIsLowInformation() {
        val quality = VideoThumbnailPolicy.evaluate(
            composedFrame(130 to BLACK, 14 to WHITE)
        )

        assertTrue(quality.darkRatio >= 0.85)
        assertTrue(quality.nonDominantRatio < 0.20)
        assertTrue(quality.averageLuma in 18.0..240.0)
        assertTrue(quality.isLowInformation)
        assertFalse(quality.isUsable)
        assertFalse(quality.isGoodEnough)
        assertTrue(quality.score < VideoThumbnailPolicy.USABLE_SCORE)
    }

    @Test
    fun blackBackgroundWithTwentyPercentBrightTextIsLowInformation() {
        val quality = VideoThumbnailPolicy.evaluate(
            composedFrame(115 to BLACK, 29 to WHITE)
        )

        assertTrue(quality.darkRatio >= 0.78)
        assertTrue(quality.nonDominantRatio < 0.25)
        assertTrue(quality.isLowInformation)
        assertFalse(quality.isUsable)
        assertFalse(quality.isGoodEnough)
    }

    @Test
    fun whiteBackgroundWithBlackTextIsLowInformation() {
        val quality = VideoThumbnailPolicy.evaluate(
            composedFrame(130 to WHITE, 14 to BLACK)
        )

        assertTrue(quality.brightRatio >= 0.80)
        assertTrue(quality.nonDominantRatio < 0.20)
        assertTrue(quality.averageLuma <= 240.0)
        assertTrue(quality.isLowInformation)
        assertFalse(quality.isUsable)
        assertFalse(quality.isGoodEnough)
        assertTrue(quality.score < VideoThumbnailPolicy.USABLE_SCORE)
    }

    @Test
    fun whiteBackgroundWithGrayTextIsLowInformation() {
        val quality = VideoThumbnailPolicy.evaluate(
            composedFrame(122 to WHITE, 22 to 0xFF808080.toInt())
        )

        assertTrue(quality.brightRatio >= 0.80)
        assertTrue(quality.nonDominantRatio < 0.20)
        assertTrue(quality.isLowInformation)
        assertFalse(quality.isUsable)
        assertFalse(quality.isGoodEnough)
        assertTrue(quality.score < VideoThumbnailPolicy.USABLE_SCORE)
    }

    @Test
    fun whiteLoadingPageWithSmallColoredLogoIsLowInformation() {
        val quality = VideoThumbnailPolicy.evaluate(
            composedFrame(130 to WHITE, 14 to 0xFF0000FF.toInt())
        )

        assertTrue(quality.colorSpread > 20.0)
        assertTrue(quality.brightRatio >= 0.80)
        assertTrue(quality.nonDominantRatio < 0.20)
        assertTrue(quality.isLowInformation)
        assertFalse(quality.isUsable)
        assertFalse(quality.isGoodEnough)
    }

    @Test
    fun eightyTwentyBrightContentIsRetainedButPenalized() {
        val quality = VideoThumbnailPolicy.evaluate(
            composedFrame(115 to WHITE, 29 to 0xFF808080.toInt())
        )

        assertTrue(quality.nonDominantRatio >= 0.20)
        assertFalse(quality.brightRatio >= 0.80)
        assertFalse(quality.isLowInformation)
        assertTrue(quality.isUsable)
        assertFalse(quality.isGoodEnough)
    }

    @Test
    fun noisyFlatColorScreenIsLowInformation() {
        val pixels = IntArray(144) { index ->
            if (index % 2 == 0) 0xFF1C54C4.toInt() else 0xFF205CC8.toInt()
        }
        val quality = VideoThumbnailPolicy.evaluate(pixels)

        assertTrue(quality.colorSpread > 100.0)
        assertTrue(quality.lumaStdDev in 3.0..6.0)
        assertTrue(quality.isLowInformation)
        assertFalse(quality.isUsable)
        assertFalse(quality.isGoodEnough)
        assertTrue(quality.score < VideoThumbnailPolicy.USABLE_SCORE)
    }

    @Test
    fun nearWhiteNoisyScreenIsLowInformation() {
        val pixels = IntArray(144) { index ->
            if (index % 2 == 0) 0xFFFAFAFA.toInt() else 0xFFF2F2F2.toInt()
        }
        val quality = VideoThumbnailPolicy.evaluate(pixels)

        assertTrue(quality.averageLuma > 242.0)
        assertTrue(quality.brightRatio > 0.80)
        assertTrue(quality.isLowInformation)
        assertFalse(quality.isUsable)
        assertFalse(quality.isGoodEnough)
    }

    @Test
    fun solidMidGrayFrameIsLowInformation() {
        val quality = VideoThumbnailPolicy.evaluate(fill(0xFF808080.toInt()))

        assertTrue(quality.score < 0.05)
        assertTrue(quality.isLowInformation)
        assertFalse(quality.isUsable)
        assertFalse(quality.isGoodEnough)
    }

    @Test
    fun colorfulBrightFrameIsGoodEnough() {
        val quality = VideoThumbnailPolicy.evaluate(colorfulFrame())

        assertTrue(quality.isUsable)
        assertTrue(quality.isGoodEnough)
        assertTrue(quality.score >= VideoThumbnailPolicy.GOOD_SCORE)
        assertTrue(quality.colorSpread > 0.0)
        assertFalse(quality.isLowInformation)
    }

    @Test
    fun letterboxedFrameWithResidualBarsStaysUsable() {
        val black = VideoThumbnailPolicy.evaluate(fill(BLACK))
        val letterboxed = VideoThumbnailPolicy.evaluate(letterboxedFrame())

        assertTrue(letterboxed.score > black.score)
        assertTrue(letterboxed.darkRatio < 0.85)
        assertTrue(letterboxed.isUsable)
        assertTrue(letterboxed.isGoodEnough)
        assertFalse(letterboxed.isLowInformation)
    }

    @Test
    fun letterboxed235FrameIsNotMisjudgedAsBlack() {
        val pixels = IntArray(144) { index ->
            val row = index / 12
            if (row == 0 || row == 11) {
                BLACK
            } else {
                colorfulPixel(index)
            }
        }
        val quality = VideoThumbnailPolicy.evaluate(pixels)

        assertTrue(quality.darkRatio < 0.20)
        assertFalse(quality.isLowInformation)
        assertTrue(quality.isUsable)
        assertTrue(quality.isGoodEnough)
    }

    @Test
    fun snowSceneIsNotMisjudgedAsWhiteScreen() {
        val quality = VideoThumbnailPolicy.evaluate(
            composedFrame(
                86 to 0xFFF5FAFF.toInt(),
                36 to 0xFF5A8CDC.toInt(),
                22 to 0xFF23372D.toInt()
            )
        )

        assertTrue(quality.brightRatio < 0.80)
        assertTrue(quality.nonDominantRatio >= 0.20)
        assertFalse(quality.isLowInformation)
        assertTrue(quality.isUsable)
        assertTrue(quality.isGoodEnough)
    }

    @Test
    fun nightSceneIsNotMisjudgedAsBlackScreen() {
        val quality = VideoThumbnailPolicy.evaluate(
            composedFrame(
                94 to 0xFF0A0F1E.toInt(),
                29 to 0xFF3C4B5F.toInt(),
                21 to 0xFFFFF0B4.toInt()
            )
        )

        assertTrue(quality.darkRatio < 0.85)
        assertTrue(quality.nonDominantRatio >= 0.20)
        assertFalse(quality.isLowInformation)
        assertTrue(quality.isUsable)
        assertTrue(quality.isGoodEnough)
    }

    @Test
    fun darkFadeInFrameIsNotGoodEnough() {
        val pixels = IntArray(144) { index ->
            if (index % 2 == 0) 0xFF202020.toInt() else 0xFF282828.toInt()
        }
        val quality = VideoThumbnailPolicy.evaluate(pixels)

        assertFalse(quality.isGoodEnough)
        assertFalse(quality.isUsable)
        assertTrue(quality.isLowInformation)
        assertTrue(quality.score < VideoThumbnailPolicy.GOOD_SCORE)
    }

    @Test
    fun darkButUsableFrameStopsEarlyOnlyAfterTwoPoints() {
        val dimUsable = VideoThumbnailPolicy.FrameQuality(
            averageLuma = 55.0,
            lumaStdDev = 28.0,
            colorSpread = 20.0,
            score = 0.40
        )

        assertFalse(dimUsable.isLowInformation)
        assertTrue(dimUsable.isUsable)
        assertFalse(dimUsable.isGoodEnough)
        assertFalse(VideoThumbnailPolicy.shouldStopEarly(dimUsable, 0))
        assertFalse(VideoThumbnailPolicy.shouldStopEarly(dimUsable, 1))
        assertTrue(VideoThumbnailPolicy.shouldStopEarly(dimUsable, 2))
    }

    @Test
    fun earlyStopRequiresUsableContentFrame() {
        val brightSolid = VideoThumbnailPolicy.FrameQuality(
            averageLuma = 250.0,
            lumaStdDev = 50.0,
            colorSpread = 10.0,
            score = 0.80
        )
        val lowScoreUsable = VideoThumbnailPolicy.FrameQuality(
            averageLuma = 60.0,
            lumaStdDev = 20.0,
            colorSpread = 10.0,
            score = 0.30
        )
        val relaxedUsable = lowScoreUsable.copy(score = VideoThumbnailPolicy.RELAXED_GOOD_SCORE)
        val mostlyWhiteHighScore = VideoThumbnailPolicy.FrameQuality(
            averageLuma = 230.0,
            lumaStdDev = 76.0,
            colorSpread = 0.0,
            score = 0.90,
            brightRatio = 0.90,
            nonDominantRatio = 0.10
        )

        assertFalse(brightSolid.isUsable)
        assertFalse(VideoThumbnailPolicy.shouldStopEarly(brightSolid, 2))
        assertTrue(lowScoreUsable.isUsable)
        assertFalse(VideoThumbnailPolicy.shouldStopEarly(lowScoreUsable, 2))
        assertTrue(VideoThumbnailPolicy.shouldStopEarly(relaxedUsable, 2))
        assertTrue(mostlyWhiteHighScore.isLowInformation)
        assertFalse(mostlyWhiteHighScore.isUsable)
        assertFalse(VideoThumbnailPolicy.shouldStopEarly(mostlyWhiteHighScore, 2))
    }

    @Test
    fun exactRetryOnlyWhenUsefulAndLimitedToSinglePoint() {
        assertTrue(VideoThumbnailPolicy.shouldRetryExact(false, true, 15_000_000L))
        assertFalse(VideoThumbnailPolicy.shouldRetryExact(false, false, 15_000_000L))
        assertFalse(VideoThumbnailPolicy.shouldRetryExact(true, true, 15_000_000L))
        assertFalse(VideoThumbnailPolicy.shouldRetryExact(false, true, 0L))
        assertEquals(0L, VideoThumbnailPolicy.fallbackZeroTimeUs())
    }

    @Test
    fun chooseBestIndexPicksHighestScore() {
        val black = VideoThumbnailPolicy.evaluate(fill(BLACK))
        val colorful = VideoThumbnailPolicy.evaluate(colorfulFrame())
        val white = VideoThumbnailPolicy.evaluate(fill(WHITE))

        assertEquals(1, VideoThumbnailPolicy.chooseBestIndex(listOf(black, colorful, white)))
        assertEquals(-1, VideoThumbnailPolicy.chooseBestIndex(emptyList()))
    }

    @Test
    fun emptySamplesReturnZeroLowInformationQuality() {
        val quality = VideoThumbnailPolicy.evaluate(IntArray(0))

        assertEquals(0.0, quality.score, 0.001)
        assertTrue(quality.isLowInformation)
        assertFalse(quality.isUsable)
        assertFalse(quality.isGoodEnough)
    }

    @Test
    fun scaledDimensionsPreserveAspectRatio() {
        assertEquals(
            533 to 300,
            VideoThumbnailPolicy.scaledDimensions(1920, 1080, 300, 300)
        )
    }

    @Test
    fun scaledDimensionsSwapForRotatedVideo() {
        assertEquals(
            300 to 533,
            VideoThumbnailPolicy.scaledDimensions(1920, 1080, 300, 300, 90)
        )
        assertEquals(
            300 to 533,
            VideoThumbnailPolicy.scaledDimensions(1920, 1080, 300, 300, 270)
        )
    }

    @Test
    fun scaledDimensionsDoNotUpscaleSmallVideos() {
        assertEquals(
            320 to 240,
            VideoThumbnailPolicy.scaledDimensions(320, 240, 300, 300)
        )
        assertEquals(320 to 240, VideoThumbnailPolicy.scaledDimensions(320, 240, 0, 0))
        assertEquals(0 to 0, VideoThumbnailPolicy.scaledDimensions(0, 0, 300, 300))
    }

    private fun fill(color: Int): IntArray = IntArray(144) { color }

    private fun composedFrame(vararg parts: Pair<Int, Int>): IntArray {
        val pixels = ArrayList<Int>(144)
        for ((count, color) in parts) {
            repeat(count) { pixels.add(color) }
        }
        require(pixels.size == 144) { "Expected 144 sampled pixels, got ${pixels.size}" }
        return pixels.toIntArray()
    }

    private fun colorfulPixel(index: Int): Int = when (index % 3) {
        0 -> 0xFFF03C3C.toInt()
        1 -> 0xFF3CF03C.toInt()
        else -> 0xFF3C3CF0.toInt()
    }

    private fun colorfulFrame(): IntArray = IntArray(144) { colorfulPixel(it) }

    private fun letterboxedFrame(): IntArray = IntArray(144) { index ->
        val row = index / 12
        if (row in 3..8) colorfulPixel(index) else BLACK
    }

    companion object {
        private const val BLACK = 0xFF000000.toInt()
        private const val WHITE = 0xFFFFFFFF.toInt()
    }
}
