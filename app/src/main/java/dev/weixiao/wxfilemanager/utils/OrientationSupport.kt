package dev.weixiao.wxfilemanager.utils

import android.content.Context
import android.os.Build

/**
 * Android 16 对以 API 36 为目标的应用，在最小宽度 >= 600dp 的大屏设备上
 * 会忽略屏幕方向限制。此工具用于避免调用无效的 requestedOrientation。
 */
object OrientationSupport {

    private const val ANDROID_16_API = 36
    private const val LARGE_SCREEN_SMALLEST_WIDTH_DP = 600

    fun canOverrideOrientation(context: Context): Boolean =
        canOverrideOrientation(
            Build.VERSION.SDK_INT,
            context.resources.configuration.smallestScreenWidthDp
        )

    internal fun canOverrideOrientation(sdkInt: Int, smallestScreenWidthDp: Int): Boolean =
        sdkInt < ANDROID_16_API || smallestScreenWidthDp < LARGE_SCREEN_SMALLEST_WIDTH_DP
}
