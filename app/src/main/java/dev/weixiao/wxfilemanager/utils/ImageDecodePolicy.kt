package dev.weixiao.wxfilemanager.utils

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class ImageDecodeSize(val width: Int, val height: Int)

/**
 * 为图片查看器计算有上限的解码尺寸。
 *
 * 目标分辨率对应双击放大的 2.5 倍，同时按堆内存预算和单边 4096 像素限制缩小，
 * 避免直接解码超大原图导致 OOM 或硬件纹理尺寸超限。
 */
object ImageDecodePolicy {
    const val TARGET_ZOOM_SCALE = 2.5f
    const val MAX_EDGE_PX = 4096
    const val BYTES_PER_PIXEL = 4L
    private const val MEMORY_BUDGET_DIVISOR = 8L

    fun calculate(
        viewportWidth: Int,
        viewportHeight: Int,
        maxMemoryBytes: Long
    ): ImageDecodeSize {
        require(viewportWidth > 0 && viewportHeight > 0) {
            "Viewport dimensions must be positive"
        }
        require(maxMemoryBytes > 0) { "maxMemoryBytes must be positive" }

        val viewportMaxEdge = max(viewportWidth, viewportHeight).toLong()
        val maxTargetEdge = max(viewportMaxEdge, MAX_EDGE_PX.toLong())
        val desiredWidth = ceil(viewportWidth * TARGET_ZOOM_SCALE.toDouble()).toLong()
        val desiredHeight = ceil(viewportHeight * TARGET_ZOOM_SCALE.toDouble()).toLong()

        val edgeScale = min(
            1.0,
            maxTargetEdge.toDouble() / max(desiredWidth, desiredHeight)
        )
        var targetWidth = floor(desiredWidth * edgeScale).toLong()
        var targetHeight = floor(desiredHeight * edgeScale).toLong()

        val memoryBudgetBytes = maxMemoryBytes / MEMORY_BUDGET_DIVISOR
        val maxPixels = max(1L, memoryBudgetBytes / BYTES_PER_PIXEL)
        val targetPixels = targetWidth * targetHeight
        if (targetPixels > maxPixels) {
            val memoryScale = sqrt(maxPixels.toDouble() / targetPixels.toDouble())
            targetWidth = floor(targetWidth * memoryScale).toLong()
            targetHeight = floor(targetHeight * memoryScale).toLong()
        }

        // 允许的预算再紧，也不能低于当前适应屏幕所需的解码尺寸。
        targetWidth = max(targetWidth, viewportWidth.toLong())
        targetHeight = max(targetHeight, viewportHeight.toLong())
        return ImageDecodeSize(targetWidth.toInt(), targetHeight.toInt())
    }
}
