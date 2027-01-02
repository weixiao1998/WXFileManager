package dev.weixiao.wxfilemanager.utils

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log

/**
 * Selects a representative, non-black video frame using a shared policy.
 * All frames that are not returned to the caller are recycled.
 */
object VideoThumbnailSampler {
    private const val TAG = "VideoThumbSampler"

    enum class SeekMode {
        SYNC,
        EXACT
    }

    fun durationUs(retriever: MediaMetadataRetriever): Long =
        (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull() ?: 0L) * 1000L

    fun selectBestFrame(
        retriever: MediaMetadataRetriever,
        durationUs: Long,
        requestedWidth: Int,
        requestedHeight: Int,
        sequentialSeek: Boolean = false,
        label: String = ""
    ): Bitmap? {
        val sourceWidth = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
        )?.toIntOrNull() ?: 0
        val sourceHeight = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
        )?.toIntOrNull() ?: 0
        val rotation = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
        )?.toIntOrNull() ?: 0
        val (decodeWidth, decodeHeight) = VideoThumbnailPolicy.scaledDimensions(
            sourceWidth, sourceHeight, requestedWidth, requestedHeight, rotation
        )

        return selectBestBitmap(durationUs, sequentialSeek, label) { timeUs, mode ->
            val option = when (mode) {
                SeekMode.SYNC -> MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                SeekMode.EXACT -> MediaMetadataRetriever.OPTION_CLOSEST
            }
            grabMediaMetadataFrame(retriever, timeUs, option, decodeWidth, decodeHeight)
        }
    }

    fun selectBestBitmap(
        durationUs: Long,
        sequentialSeek: Boolean = false,
        label: String = "",
        candidateTimesUsOverride: List<Long>? = null,
        grab: (timeUs: Long, mode: SeekMode) -> Bitmap?
    ): Bitmap? {
        val candidateTimesUs = candidateTimesUsOverride?.takeIf { it.isNotEmpty() }
            ?: VideoThumbnailPolicy.candidateTimesUs(durationUs, sequentialSeek)
        var bestBitmap: Bitmap? = null
        var bestQuality: VideoThumbnailPolicy.FrameQuality? = null
        var bestScore = -1.0
        var bestUsable = false
        var bestTimeUs = 0L
        var bestStage = "main"
        var bestMode = "SYNC"
        var sawContentFrame = false
        var successfulFrames = 0
        val triedTimes = HashSet<Long>()

        fun consider(bitmap: Bitmap, timeUs: Long, stage: String, mode: String) {
            val quality = sampleQuality(bitmap)
            Log.d(
                TAG,
                "candidate file=$label timeUs=$timeUs stage=$stage mode=$mode " +
                    "luma=${"%.1f".format(quality.averageLuma)} " +
                    "std=${"%.1f".format(quality.lumaStdDev)} score=${"%.3f".format(quality.score)} " +
                    "darkRatio=${"%.3f".format(quality.darkRatio)} " +
                    "brightRatio=${"%.3f".format(quality.brightRatio)} " +
                    "color=${"%.1f".format(quality.colorSpread)} " +
                    "low=${quality.isLowInformation} usable=${quality.isUsable}"
            )
            if (!quality.isLowInformation) sawContentFrame = true
            val isBetter = (quality.isUsable && !bestUsable) ||
                (quality.isUsable == bestUsable && quality.score > bestScore)
            if (isBetter) {
                bestBitmap?.recycle()
                bestBitmap = bitmap
                bestQuality = quality
                bestScore = quality.score
                bestUsable = quality.isUsable
                bestTimeUs = timeUs
                bestStage = stage
                bestMode = mode
            } else {
                bitmap.recycle()
            }
        }

        fun logSelected() {
            val quality = bestQuality ?: return
            Log.i(
                TAG,
                "selected file=$label timeUs=$bestTimeUs stage=$bestStage mode=$bestMode " +
                    "luma=${"%.1f".format(quality.averageLuma)} " +
                    "std=${"%.1f".format(quality.lumaStdDev)} score=${"%.3f".format(quality.score)} " +
                    "darkRatio=${"%.3f".format(quality.darkRatio)} " +
                    "brightRatio=${"%.3f".format(quality.brightRatio)} " +
                    "color=${"%.1f".format(quality.colorSpread)} " +
                    "usable=${bestUsable} frames=$successfulFrames"
            )
        }

        for (timeUs in candidateTimesUs) {
            triedTimes.add(timeUs)
            val bitmap = grabSafe(grab, timeUs, SeekMode.SYNC)
            if (bitmap != null) {
                successfulFrames++
                consider(bitmap, timeUs, "main", "SYNC")
            }
            val currentBest = bestQuality
            if (currentBest != null &&
                VideoThumbnailPolicy.shouldStopEarly(currentBest, successfulFrames)
            ) {
                logSelected()
                return bestBitmap
            }
        }

        // Time 0 is only a last-resort fallback when no candidate produced a frame.
        if (bestBitmap == null) {
            triedTimes.add(VideoThumbnailPolicy.fallbackZeroTimeUs())
            val fallback = grabSafe(
                grab,
                VideoThumbnailPolicy.fallbackZeroTimeUs(),
                SeekMode.SYNC
            )
            if (fallback != null) {
                successfulFrames++
                consider(fallback, 0L, "zero", "SYNC")
                val currentBest = bestQuality
                if (currentBest != null &&
                    VideoThumbnailPolicy.shouldStopEarly(currentBest, successfulFrames)
                ) {
                    logSelected()
                    return bestBitmap
                }
            }
        }

        // Dark intro cards/title screens are rejected as low-information; only
        // then try later fraction points so a real scene can still be found.
        if (!bestUsable) {
            val extendedTimes = VideoThumbnailPolicy.fallbackCandidateTimesUs(
                durationUs,
                sequentialSeek
            )
            for (timeUs in extendedTimes) {
                if (!triedTimes.add(timeUs)) continue
                val bitmap = grabSafe(grab, timeUs, SeekMode.SYNC)
                if (bitmap != null) {
                    successfulFrames++
                    consider(bitmap, timeUs, "extended", "SYNC")
                }
                val currentBest = bestQuality
                if (currentBest != null &&
                    VideoThumbnailPolicy.shouldStopEarly(currentBest, successfulFrames)
                ) {
                    logSelected()
                    return bestBitmap
                }
            }
        }

        // Sparse keyframes can make CLOSEST_SYNC land on a black intro keyframe.
        // Retry exactly one point, and skip it entirely for all-black/solid samples.
        if (VideoThumbnailPolicy.shouldRetryExact(
                bestUsable,
                sawContentFrame,
                bestTimeUs
            )
        ) {
            val exact = grabSafe(grab, bestTimeUs, SeekMode.EXACT)
            if (exact != null) {
                consider(exact, bestTimeUs, "exact", "EXACT")
            }
        }
        logSelected()
        return bestBitmap
    }

    private fun grabSafe(
        grab: (timeUs: Long, mode: SeekMode) -> Bitmap?,
        timeUs: Long,
        mode: SeekMode
    ): Bitmap? = try {
        grab(timeUs, mode)
    } catch (_: Exception) {
        null
    }

    fun sampleQuality(bitmap: Bitmap): VideoThumbnailPolicy.FrameQuality {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) {
            return VideoThumbnailPolicy.evaluate(IntArray(0))
        }

        val region = VideoThumbnailPolicy.centerSampleRegion(width, height)
            ?: return VideoThumbnailPolicy.evaluate(IntArray(0))
        val xs = VideoThumbnailPolicy.samplePositions(region.size)
        val ys = VideoThumbnailPolicy.samplePositions(region.size)
        if (xs.isEmpty() || ys.isEmpty()) {
            return VideoThumbnailPolicy.evaluate(IntArray(0))
        }
        val pixels = IntArray(xs.size * ys.size)
        var index = 0
        for (y in ys) {
            for (x in xs) {
                pixels[index++] = bitmap.getPixel(region.offsetX + x, region.offsetY + y)
            }
        }
        return VideoThumbnailPolicy.evaluate(pixels)
    }

    fun scaleDown(bitmap: Bitmap, width: Int, height: Int): Bitmap {
        if (width <= 0 || height <= 0) return bitmap
        if (bitmap.width <= width && bitmap.height <= height) return bitmap
        return try {
            val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
            if (scaled !== bitmap) bitmap.recycle()
            scaled
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun grabMediaMetadataFrame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        option: Int,
        decodeWidth: Int,
        decodeHeight: Int
    ): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 &&
            decodeWidth > 0 && decodeHeight > 0
        ) {
            val scaled = try {
                retriever.getScaledFrameAtTime(timeUs, option, decodeWidth, decodeHeight)
            } catch (_: Exception) {
                null
            }
            if (scaled != null) return scaled
        }

        val original = try {
            retriever.getFrameAtTime(timeUs, option)
        } catch (_: Exception) {
            null
        } ?: return null
        return scaleDown(original, decodeWidth, decodeHeight)
    }
}
