package dev.weixiao.wxfilemanager

import android.app.Application
import android.content.Intent
import android.util.Log
import com.bumptech.glide.Glide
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
     * Periodically clear cache if it exceeds a threshold (e.g., 500MB)
     */
    private fun autoClearCache() {
        val prefs = getSharedPreferences("app_settings", MODE_PRIVATE)
        val lastClearTime = prefs.getLong("last_cache_clear", 0L)
        val currentTime = System.currentTimeMillis()

        // Clear every 7 days or if manually requested (not implemented yet)
        if (currentTime - lastClearTime > 7 * 24 * 60 * 60 * 1000L) {
            applicationScope.launch {
                try {
                    val cacheDir = cacheDir
                    val cacheSize = getDirSize(cacheDir)
                    if (cacheSize > 500 * 1024 * 1024) { // 500MB
                        Glide.get(this@WXApplication).clearDiskCache()
                        prefs.edit().putLong("last_cache_clear", currentTime).apply()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "auto clear cache failed", e)
                }
            }
        }
    }

    private fun getDirSize(dir: File): Long {
        var size = 0L
        dir.listFiles()?.forEach { file ->
            size += if (file.isDirectory) getDirSize(file) else file.length()
        }
        return size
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
