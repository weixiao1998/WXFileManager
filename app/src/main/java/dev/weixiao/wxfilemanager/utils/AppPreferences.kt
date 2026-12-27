package dev.weixiao.wxfilemanager.utils

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit

/**
 * 应用级偏好设置，统一存放在 app_settings。
 */
object AppPreferences {

    private const val PREFS_NAME = "app_settings"
    private const val KEY_THEME = "theme_mode"
    private const val KEY_AUTO_CLEAR_CACHE = "auto_clear_cache"
    private const val KEY_LAST_CACHE_CLEAR = "last_cache_clear"

    enum class ThemeMode(val storageValue: String, val nightMode: Int) {
        SYSTEM("system", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
        LIGHT("light", AppCompatDelegate.MODE_NIGHT_NO),
        DARK("dark", AppCompatDelegate.MODE_NIGHT_YES)
    }

    fun themeMode(context: Context): ThemeMode {
        val stored = prefs(context).getString(KEY_THEME, null)
        return ThemeMode.entries.firstOrNull { it.storageValue == stored } ?: ThemeMode.SYSTEM
    }

    fun setThemeMode(context: Context, mode: ThemeMode) {
        prefs(context).edit { putString(KEY_THEME, mode.storageValue) }
    }

    fun applyTheme(context: Context) {
        AppCompatDelegate.setDefaultNightMode(themeMode(context).nightMode)
    }

    fun isAutoClearCacheEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_CLEAR_CACHE, true)

    fun setAutoClearCacheEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit { putBoolean(KEY_AUTO_CLEAR_CACHE, enabled) }
    }

    fun lastCacheClearTime(context: Context): Long =
        prefs(context).getLong(KEY_LAST_CACHE_CLEAR, 0L)

    fun setLastCacheClearTime(context: Context, timestamp: Long) {
        prefs(context).edit { putLong(KEY_LAST_CACHE_CLEAR, timestamp) }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
