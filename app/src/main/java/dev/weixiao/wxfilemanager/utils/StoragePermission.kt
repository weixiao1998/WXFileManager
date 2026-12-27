package dev.weixiao.wxfilemanager.utils

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.net.toUri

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

    /**
     * 打开系统存储权限设置页。Android 11+ 优先进入本应用的「所有文件访问权限」页面，
     * 不支持时退回所有文件访问权限总入口；Android 10 及以下进入应用详情页。
     */
    fun openSettings(context: Context): Boolean {
        val packageUri = "package:${context.packageName}".toUri()
        val intents = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            listOf(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            )
        } else {
            listOf(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
        }
        for (intent in intents) {
            try {
                if (context !is Activity) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                // 尝试下一个系统入口
            }
        }
        return false
    }
}
