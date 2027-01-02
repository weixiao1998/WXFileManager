package dev.weixiao.wxfilemanager.utils

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure frame-selection policy shared by the native MediaMetadataRetriever path and
 * the FFmpeg fallback path. Kept Android-free so it can be unit tested on the JVM.
 */
object VideoThumbnailPolicy {
    const val GOOD_SCORE = 0.50
    const val RELAXED_GOOD_SCORE = 0.35
    const val RELAXED_AFTER_FRAMES = 2
    const val USABLE_SCORE = 0.25
    const val SAMPLE_GRID_SIZE = 12
    const val SAMPLE_BORDER_FRACTION = 0.10

    private const val BLACK_LUMA = 18.0
    private const val DARK_LUMA = 28.0
    private const val DARK_STD_DEV = 6.0
    private const val HIGH_WHITE_LUMA = 242.0
    private const val WHITE_SOFT_LUMA = 225.0
    private const val WHITE_BRIGHT_RATIO = 0.75
    private const val WHITE_SOFT_PENALTY = 0.5
    private const val SOLID_STD_DEV = 6.0
    private const val DARK_PIXEL_LUMA = 24.0
    private const val BRIGHT_PIXEL_LUMA = 225.0
    private const val DARK_DOMINANT_RATIO = 0.78
    private const val BRIGHT_DOMINANT_RATIO = 0.80
    private const val MIN_NON_DOMINANT_RATIO = 0.25
    private const val COLOR_CONTRAST_FULL_STD = 24.0
    private const val MIN_USABLE_LUMA = 18.0
    private const val MAX_USABLE_LUMA = 240.0
    private const val MIN_USABLE_STD_DEV = 4.0

    // Main pass uses three sync points; time 0 is only tried when no frame decoded at all.
    private val INDEXED_DURATION_FRACTIONS_PER_THOUSAND = intArrayOf(250, 500, 150)
    private val UNKNOWN_DURATION_TIMES_US =
        longArrayOf(2_000_000L, 4_000_000L, 1_000_000L)

    // Format without a reliable random-access index: sample nearby, in ascending time order.
    private val SEQUENTIAL_OFFSETS_US = longArrayOf(2_000_000L, 5_000_000L, 10_000_000L)
    private val SEQUENTIAL_FRACTIONS_PER_THOUSAND = intArrayOf(250, 500, 750)
    private val SEQUENTIAL_UNKNOWN_TIMES_US =
        longArrayOf(1_000_000L, 2_000_000L, 5_000_000L)
    private val SEQUENTIAL_SCAN_EXTENSIONS = setOf(
        "ts", "m2ts", "mts", "flv", "rm", "rmvb", "avi", "wmv", "asf"
    )
    private val SEQUENTIAL_FALLBACK_FRACTIONS_PER_THOUSAND =
        intArrayOf(150, 250, 500)

    data class SampleRegion(
        val offsetX: Int,
        val offsetY: Int,
        val size: Int
    )

    /**
     * Container facts shared by the MMR and FFmpeg paths so a file resolves to
     * the same candidate time strategy on both sides.
     */
    data class SequentialSeekHints(
        val tailMoovStaged: Boolean = false,
        val tailIndexStaged: Boolean = false,
        val zeroDurationTs: Boolean = false,
        val tsSliceStaged: Boolean = false,
        val tsFallbackSequential: Boolean = false
    )

    data class FrameQuality(
        val averageLuma: Double,
        val lumaStdDev: Double,
        val colorSpread: Double,
        val score: Double,
        val darkRatio: Double = 0.0,
        val brightRatio: Double = 0.0,
        val nonDominantRatio: Double = 1.0
    ) {
        private val isDarkDominant: Boolean
            get() = darkRatio >= DARK_DOMINANT_RATIO &&
                nonDominantRatio < MIN_NON_DOMINANT_RATIO

        private val isBrightDominant: Boolean
            get() = brightRatio >= BRIGHT_DOMINANT_RATIO &&
                nonDominantRatio < MIN_NON_DOMINANT_RATIO

        val isLowInformation: Boolean
            get() = lumaStdDev < SOLID_STD_DEV ||
                averageLuma < BLACK_LUMA ||
                (averageLuma < DARK_LUMA && lumaStdDev < DARK_STD_DEV) ||
                averageLuma > HIGH_WHITE_LUMA ||
                isDarkDominant ||
                isBrightDominant

        val isUsable: Boolean
            get() = !isLowInformation &&
                averageLuma >= MIN_USABLE_LUMA &&
                averageLuma <= MAX_USABLE_LUMA &&
                lumaStdDev >= MIN_USABLE_STD_DEV &&
                score >= USABLE_SCORE

        val isGoodEnough: Boolean
            get() = isUsable && score >= GOOD_SCORE
    }

    fun isSequentialScanFormat(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val fileName = path.substringAfterLast('/').substringAfterLast('\\')
        val extension = fileName.substringAfterLast('.', "").lowercase()
        return extension in SEQUENTIAL_SCAN_EXTENSIONS
    }

    fun shouldUseSequentialSeek(
        path: String?,
        hints: SequentialSeekHints = SequentialSeekHints()
    ): Boolean {
        if (hints.tsSliceStaged) {
            return false
        }
        if (hints.tailMoovStaged || hints.tailIndexStaged || hints.zeroDurationTs ||
            hints.tsFallbackSequential
        ) {
            return true
        }
        return isSequentialScanFormat(path)
    }

    fun candidateTimesUs(durationUs: Long, sequentialSeek: Boolean = false): List<Long> {
        if (durationUs <= 0L) {
            return (if (sequentialSeek) SEQUENTIAL_UNKNOWN_TIMES_US
            else UNKNOWN_DURATION_TIMES_US).toList()
        }

        val maxTimeUs = (durationUs - 1L).coerceAtLeast(0L)
        val minTimeUs = if (maxTimeUs > 0L) 1L else 0L
        if (sequentialSeek) {
            val result = ArrayList<Long>(SEQUENTIAL_OFFSETS_US.size)
            for (index in SEQUENTIAL_OFFSETS_US.indices) {
                val byFraction =
                    (durationUs * SEQUENTIAL_FRACTIONS_PER_THOUSAND[index]) / 1000L
                val timeUs = minOf(byFraction, SEQUENTIAL_OFFSETS_US[index])
                    .coerceIn(minTimeUs, maxTimeUs)
                if (timeUs !in result) result.add(timeUs)
            }
            return result
        }

        val result = ArrayList<Long>(INDEXED_DURATION_FRACTIONS_PER_THOUSAND.size)
        val first = ((durationUs * INDEXED_DURATION_FRACTIONS_PER_THOUSAND[0]) / 1000L)
            .coerceIn(minTimeUs, maxTimeUs)
        result.add(first)
        for (index in 1 until INDEXED_DURATION_FRACTIONS_PER_THOUSAND.size) {
            val timeUs =
                ((durationUs * INDEXED_DURATION_FRACTIONS_PER_THOUSAND[index]) / 1000L)
                    .coerceIn(minTimeUs, maxTimeUs)
            if (timeUs !in result) result.add(timeUs)
        }
        return result
    }

    /**
     * Additional points used only when every near-start sequential sample is
     * low-information (black intro card, title screen, solid color, etc.).
     */
    fun fallbackCandidateTimesUs(
        durationUs: Long,
        sequentialSeek: Boolean = false
    ): List<Long> {
        if (!sequentialSeek || durationUs <= 20_000_000L) return emptyList()
        val maxTimeUs = (durationUs - 1L).coerceAtLeast(0L)
        val minTimeUs = if (maxTimeUs > 0L) 1L else 0L
        val result = ArrayList<Long>(SEQUENTIAL_FALLBACK_FRACTIONS_PER_THOUSAND.size)
        for (fraction in SEQUENTIAL_FALLBACK_FRACTIONS_PER_THOUSAND) {
            val timeUs = ((durationUs * fraction) / 1000L).coerceIn(minTimeUs, maxTimeUs)
            if (timeUs !in result) result.add(timeUs)
        }
        return result
    }

    /**
     * Center-cropped square used by list/grid thumbnails, so frame quality is
     * judged on the same region users actually see.
     */
    fun centerSampleRegion(width: Int, height: Int): SampleRegion? {
        if (width <= 0 || height <= 0) return null
        val side = minOf(width, height)
        return SampleRegion(
            offsetX = (width - side) / 2,
            offsetY = (height - side) / 2,
            size = side
        )
    }

    fun samplePositions(
        size: Int,
        grid: Int = SAMPLE_GRID_SIZE,
        borderFraction: Double = SAMPLE_BORDER_FRACTION
    ): IntArray {
        if (size <= 0 || grid <= 0) return IntArray(0)
        val border = (size * borderFraction).toInt().coerceIn(0, size / 2)
        val span = (size - border * 2).coerceAtLeast(1).toDouble()
        return IntArray(grid) { index ->
            (border + (index + 0.5) * span / grid)
                .toInt()
                .coerceIn(0, size - 1)
        }
    }

    fun shouldStopEarly(quality: FrameQuality, successfulFrames: Int): Boolean {
        val threshold = if (successfulFrames >= RELAXED_AFTER_FRAMES) {
            RELAXED_GOOD_SCORE
        } else {
            GOOD_SCORE
        }
        return quality.isUsable && quality.score >= threshold
    }

    /**
     * Exact decoding can be expensive over SMB, so allow a single retry only when
     * some decoded frame is not low-information (black/white/solid) and no usable
     * sync frame was found.
     */
    fun shouldRetryExact(
        bestUsable: Boolean,
        sawContentFrame: Boolean,
        bestTimeUs: Long
    ): Boolean = !bestUsable && sawContentFrame && bestTimeUs > 0L

    fun fallbackZeroTimeUs(): Long = 0L

    fun evaluate(argbPixels: IntArray): FrameQuality {
        if (argbPixels.isEmpty()) return FrameQuality(0.0, 0.0, 0.0, 0.0)

        var sumLuma = 0.0
        var sumLumaSq = 0.0
        var sumColorSpread = 0.0
        var darkPixelCount = 0
        var brightPixelCount = 0
        for (pixel in argbPixels) {
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val luma = 0.299 * r + 0.587 * g + 0.114 * b
            sumLuma += luma
            sumLumaSq += luma * luma
            sumColorSpread += maxOf(r, g, b) - minOf(r, g, b)
            if (luma < DARK_PIXEL_LUMA) darkPixelCount++
            if (luma > BRIGHT_PIXEL_LUMA) brightPixelCount++
        }

        val count = argbPixels.size.toDouble()
        val averageLuma = sumLuma / count
        val variance = (sumLumaSq / count - averageLuma * averageLuma).coerceAtLeast(0.0)
        val lumaStdDev = sqrt(variance)
        val colorSpread = sumColorSpread / count
        val darkRatio = darkPixelCount / count
        val brightRatio = brightPixelCount / count
        val nonDominantRatio = (1.0 - maxOf(darkRatio, brightRatio)).coerceIn(0.0, 1.0)

        val exposureScore = (1.0 - abs(averageLuma - 128.0) / 128.0).coerceIn(0.0, 1.0)
        val contrastScore = (lumaStdDev / 56.0).coerceIn(0.0, 1.0)
        val contrastFactor = (lumaStdDev / COLOR_CONTRAST_FULL_STD).coerceIn(0.0, 1.0)
        val colorScore = (colorSpread / 50.0).coerceIn(0.0, 1.0) * contrastFactor
        var score = exposureScore * 0.30 + contrastScore * 0.50 + colorScore * 0.20

        val isDarkDominant = darkRatio >= DARK_DOMINANT_RATIO &&
            nonDominantRatio < MIN_NON_DOMINANT_RATIO
        val isBrightDominant = brightRatio >= BRIGHT_DOMINANT_RATIO &&
            nonDominantRatio < MIN_NON_DOMINANT_RATIO
        val penalized = averageLuma < BLACK_LUMA ||
            (averageLuma < DARK_LUMA && lumaStdDev < DARK_STD_DEV) ||
            averageLuma > HIGH_WHITE_LUMA ||
            lumaStdDev < SOLID_STD_DEV ||
            isDarkDominant ||
            isBrightDominant
        if (penalized) {
            score *= 0.05
        } else if (averageLuma > WHITE_SOFT_LUMA && brightRatio >= WHITE_BRIGHT_RATIO) {
            score *= WHITE_SOFT_PENALTY
        }
        return FrameQuality(
            averageLuma = averageLuma,
            lumaStdDev = lumaStdDev,
            colorSpread = colorSpread,
            score = score.coerceIn(0.0, 1.0),
            darkRatio = darkRatio,
            brightRatio = brightRatio,
            nonDominantRatio = nonDominantRatio
        )
    }

    fun chooseBestIndex(qualities: List<FrameQuality>): Int {
        var bestIndex = -1
        var bestScore = -1.0
        for (index in qualities.indices) {
            val score = qualities[index].score
            if (score > bestScore) {
                bestScore = score
                bestIndex = index
            }
        }
        return bestIndex
    }

    /**
     * Computes decode dimensions that preserve the video aspect ratio while fitting
     * the requested (possibly cropped) target. Never upscales.
     */
    fun scaledDimensions(
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
        rotationDegrees: Int = 0
    ): Pair<Int, Int> {
        if (sourceWidth <= 0 || sourceHeight <= 0) return 0 to 0

        val rotated = rotationDegrees == 90 || rotationDegrees == 270
        val width = if (rotated) sourceHeight else sourceWidth
        val height = if (rotated) sourceWidth else sourceHeight
        if (targetWidth <= 0 || targetHeight <= 0) return width to height

        val scale = maxOf(
            targetWidth.toDouble() / width,
            targetHeight.toDouble() / height
        )
        if (scale >= 1.0) return width to height
        return (width * scale).roundToInt().coerceAtLeast(1) to
            (height * scale).roundToInt().coerceAtLeast(1)
    }
}
