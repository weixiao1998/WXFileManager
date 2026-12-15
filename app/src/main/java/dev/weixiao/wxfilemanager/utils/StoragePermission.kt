package dev.weixiao.wxfilemanager.utils

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment

/**
 * 本地共享存储访问权限的统一判断。
 *
 * Android 11+ 需要“所有文件访问权限”才能按路径浏览共享存储；
 * Android 10 及以下使用传统的读写运行时权限。
 */
object StoragePermission {

    fun hasStorageAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * Android 10 及以下需要申请的运行时权限（仅在 API < 30 时调用）。
     */
    fun runtimePermissions(): Array<String> = arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE
    )
}
