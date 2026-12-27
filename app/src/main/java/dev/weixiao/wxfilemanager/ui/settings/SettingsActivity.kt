package dev.weixiao.wxfilemanager.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.weixiao.wxfilemanager.R
import dev.weixiao.wxfilemanager.databinding.ActivitySettingsBinding
import dev.weixiao.wxfilemanager.utils.AppPreferences
import dev.weixiao.wxfilemanager.utils.CacheManager
import dev.weixiao.wxfilemanager.utils.StoragePermission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private var clearingCache = false

    private val themeModes = listOf(
        AppPreferences.ThemeMode.SYSTEM,
        AppPreferences.ThemeMode.LIGHT,
        AppPreferences.ThemeMode.DARK
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdgeInsets()

        binding.btnBack.setOnClickListener { finish() }
        setupTheme()
        binding.btnStoragePermission.setOnClickListener {
            if (!StoragePermission.openSettings(this)) {
                toast(R.string.storage_permission_settings_unavailable)
            }
        }
        setupAutoClearCache()
        binding.btnClearThumbnailCache.setOnClickListener { clearThumbnailCache() }
        binding.btnClearTempCache.setOnClickListener { clearTempCache() }
        binding.btnClearAllCache.setOnClickListener { clearAllCaches() }
        setupAbout()

        refreshCacheSizes()
    }

    override fun onResume() {
        super.onResume()
        refreshStoragePermissionStatus()
    }

    private fun applyEdgeToEdgeInsets() {
        val headerTopPadding = binding.settingsHeader.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.settingsHeader.updatePadding(top = safe.top + headerTopPadding)
            view.updatePadding(left = safe.left, right = safe.right, bottom = safe.bottom)
            insets
        }

        val lightSystemBars =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) !=
                Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = lightSystemBars
            isAppearanceLightNavigationBars = lightSystemBars
        }
    }

    private fun setupTheme() {
        binding.tvThemeValue.setText(themeLabelRes(AppPreferences.themeMode(this)))
        binding.rowTheme.setOnClickListener { showThemeDialog() }
    }

    private fun showThemeDialog() {
        val current = AppPreferences.themeMode(this)
        val labels = themeModes.map { getString(themeLabelRes(it)) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_theme_title)
            .setSingleChoiceItems(labels, themeModes.indexOf(current)) { dialog, which ->
                dialog.dismiss()
                applyThemeMode(themeModes[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun applyThemeMode(mode: AppPreferences.ThemeMode) {
        val changed = AppPreferences.themeMode(this) != mode
        if (changed) {
            AppPreferences.setThemeMode(this, mode)
        }
        binding.tvThemeValue.setText(themeLabelRes(mode))
        if (changed) {
            AppCompatDelegate.setDefaultNightMode(mode.nightMode)
        }
    }

    private fun themeLabelRes(mode: AppPreferences.ThemeMode): Int = when (mode) {
        AppPreferences.ThemeMode.SYSTEM -> R.string.theme_follow_system
        AppPreferences.ThemeMode.LIGHT -> R.string.theme_light
        AppPreferences.ThemeMode.DARK -> R.string.theme_dark
    }

    private fun refreshStoragePermissionStatus() {
        val granted = StoragePermission.hasStorageAccess(this)
        binding.tvStoragePermissionStatus.setText(
            if (granted) R.string.settings_permission_granted
            else R.string.settings_permission_denied
        )
    }

    private fun setupAutoClearCache() {
        binding.switchAutoClearCache.isChecked = AppPreferences.isAutoClearCacheEnabled(this)
        binding.switchAutoClearCache.setOnCheckedChangeListener { _, isChecked ->
            AppPreferences.setAutoClearCacheEnabled(this, isChecked)
        }
    }

    private fun setupAbout() {
        binding.tvAppVersion.text = appVersionName()
        binding.rowGithub.setOnClickListener { openLink(GITHUB_URL) }
        binding.rowLicenses.setOnClickListener { showLicensesDialog() }
    }

    @Suppress("DEPRECATION")
    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "—"
    } catch (_: PackageManager.NameNotFoundException) {
        "—"
    }

    private fun openLink(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (_: ActivityNotFoundException) {
            toast(R.string.settings_about_link_unavailable)
        }
    }

    private fun showLicensesDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_about_licenses)
            .setMessage(R.string.settings_about_licenses_body)
            .setPositiveButton(R.string.action_close, null)
            .show()
    }

    private fun refreshCacheSizes() {
        binding.tvThumbnailCacheSize.setText(R.string.cache_calculating)
        binding.tvTempCacheSize.setText(R.string.cache_calculating)
        setCacheButtonsEnabled(false)

        lifecycleScope.launch {
            val appCacheDir = cacheDir
            val sizes = withContext(Dispatchers.IO) {
                CacheManager.cacheSizes(appCacheDir)
            }
            showCacheSizes(sizes)
        }
    }

    private fun showCacheSizes(sizes: CacheManager.CacheSizes) {
        if (clearingCache) return
        binding.tvThumbnailCacheSize.text =
            getString(R.string.cache_usage, Formatter.formatShortFileSize(this, sizes.thumbnail))
        binding.tvTempCacheSize.text =
            getString(R.string.cache_usage, Formatter.formatShortFileSize(this, sizes.temp))
        binding.btnClearThumbnailCache.isEnabled = sizes.thumbnail > 0L
        binding.btnClearTempCache.isEnabled = sizes.temp > 0L
        binding.btnClearAllCache.isEnabled = sizes.thumbnail + sizes.temp > 0L
    }

    private fun clearThumbnailCache() {
        clearCache(clearThumbnails = true, clearTemp = false, successRes = R.string.cache_thumbnail_cleared)
    }

    private fun clearTempCache() {
        clearCache(clearThumbnails = false, clearTemp = true, successRes = R.string.cache_temp_cleared)
    }

    private fun clearAllCaches() {
        clearCache(clearThumbnails = true, clearTemp = true, successRes = R.string.cache_all_cleared)
    }

    private fun clearCache(clearThumbnails: Boolean, clearTemp: Boolean, successRes: Int) {
        if (clearingCache) return
        clearingCache = true
        setCacheButtonsEnabled(false)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (clearTemp) CacheManager.clearTempFiles(cacheDir)
                    if (clearThumbnails) Glide.get(applicationContext).clearDiskCache()
                }
                if (clearThumbnails) Glide.get(applicationContext).clearMemory()
                toast(successRes)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "clear cache failed", e)
                toast(R.string.cache_clear_failed)
            } finally {
                clearingCache = false
                refreshCacheSizes()
            }
        }
    }

    private fun setCacheButtonsEnabled(enabled: Boolean) {
        binding.btnClearThumbnailCache.isEnabled = enabled
        binding.btnClearTempCache.isEnabled = enabled
        binding.btnClearAllCache.isEnabled = enabled
    }

    private fun toast(messageRes: Int) {
        Toast.makeText(this, messageRes, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val TAG = "SettingsActivity"
        const val GITHUB_URL = "https://github.com/weixiao1998/WXFileManager"
    }
}
