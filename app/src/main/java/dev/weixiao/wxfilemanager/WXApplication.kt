package dev.weixiao.wxfilemanager

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.util.Log
import com.bumptech.glide.Glide
import dev.weixiao.wxfilemanager.utils.AppPreferences
import dev.weixiao.wxfilemanager.utils.CacheManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class WXApplication : Application() {

    /**
     * 进程级协程作用域，仅用于无法绑定 UI 生命周期的后台任务（如启动期缓存清理）。
     * 使用 SupervisorJob 防止单个任务失败影响其它任务。
     */
    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()

        AppPreferences.applyTheme(this)
        releaseLegacySafGrants()
        ensureCachePrivacy()
        autoClearCache()
    }

    /**
     * 旧版本曾保存 Android/data 的 SAF 目录授权，但该方案在 Android 11+ 无法生效。
     * 启动时释放遗留的持久化 URI 授权并清掉旧偏好，避免残留状态干扰判断。
     */
    private fun releaseLegacySafGrants() {
        try {
            contentResolver.persistedUriPermissions.forEach { permission ->
                var modes = 0
                if (permission.isReadPermission) {
                    modes = modes or Intent.FLAG_GRANT_READ_URI_PERMISSION
                }
                if (permission.isWritePermission) {
                    modes = modes or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                }
                if (modes != 0) {
                    try {
                        contentResolver.releasePersistableUriPermission(permission.uri, modes)
                    } catch (e: SecurityException) {
                        Log.w(TAG, "release legacy SAF grant failed: ${permission.uri}", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "release legacy SAF grants failed", e)
        }
        getSharedPreferences(LEGACY_SAF_PREFS, MODE_PRIVATE).edit().clear().apply()
    }

    /**
     * 缓存超过 500 MB 且距上次自动清理超过 7 天时，在启动时清理缩略图与临时文件。
     * 仅主进程执行，避免 :ffmpeg_thumb 进程启动时删除正在生成的缩略图。
     */
    private fun autoClearCache() {
        if (!isMainProcess()) return
        if (!AppPreferences.isAutoClearCacheEnabled(this)) return
        val lastClearTime = AppPreferences.lastCacheClearTime(this)
        val currentTime = System.currentTimeMillis()

        applicationScope.launch {
            try {
                val cacheDir = cacheDir
                val sizes = CacheManager.cacheSizes(cacheDir)
                if (!CacheManager.shouldAutoClear(sizes, lastClearTime, currentTime)) {
                    return@launch
                }
                CacheManager.clearTempFiles(cacheDir)
                Glide.get(this@WXApplication).clearDiskCache()
                AppPreferences.setLastCacheClearTime(this@WXApplication, currentTime)
            } catch (e: Exception) {
                Log.w(TAG, "auto clear cache failed", e)
            }
        }
    }

    private fun isMainProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            activityManager?.runningAppProcesses
                ?.firstOrNull { it.pid == Process.myPid() }
                ?.processName
        }
        return processName == packageName
    }

    /**
     * Ensures that cached thumbnails are not scanned by system gallery.
     */
    private fun ensureCachePrivacy() {
        try {
            // Glide default disk cache is in internal cacheDir, which is private.
            // But we add .nomedia to the entire cache directory as a double safety measure.
            val nomedia = File(cacheDir, ".nomedia")
            if (!nomedia.exists()) {
                nomedia.createNewFile()
            }

            // Also check external cache dir if it exists
            externalCacheDir?.let {
                val extNomedia = File(it, ".nomedia")
                if (!extNomedia.exists()) {
                    extNomedia.createNewFile()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "ensure cache privacy failed", e)
        }
    }

    companion object {
        private const val TAG = "WXApplication"
        private const val LEGACY_SAF_PREFS = "saf_prefs"
    }
}
