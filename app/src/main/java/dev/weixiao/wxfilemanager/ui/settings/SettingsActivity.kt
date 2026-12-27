package dev.weixiao.wxfilemanager.ui.settings

import android.content.res.Configuration
import android.os.Bundle
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import dev.weixiao.wxfilemanager.R
import dev.weixiao.wxfilemanager.databinding.ActivitySettingsBinding
import dev.weixiao.wxfilemanager.utils.CacheManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private var clearingCache = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdgeInsets()

        binding.btnBack.setOnClickListener { finish() }
        binding.btnClearThumbnailCache.setOnClickListener { clearThumbnailCache() }
        binding.btnClearTempCache.setOnClickListener { clearTempCache() }

        refreshCacheSizes()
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
    }

    private fun clearThumbnailCache() {
        if (clearingCache) return
        clearingCache = true
        setCacheButtonsEnabled(false)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    Glide.get(applicationContext).clearDiskCache()
                }
                Glide.get(applicationContext).clearMemory()
                toast(R.string.cache_thumbnail_cleared)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "clear thumbnail cache failed", e)
                toast(R.string.cache_clear_failed)
            } finally {
                clearingCache = false
                refreshCacheSizes()
            }
        }
    }

    private fun clearTempCache() {
        if (clearingCache) return
        clearingCache = true
        setCacheButtonsEnabled(false)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    CacheManager.clearTempFiles(cacheDir)
                }
                toast(R.string.cache_temp_cleared)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "clear temp cache failed", e)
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
    }

    private fun toast(messageRes: Int) {
        Toast.makeText(this, messageRes, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val TAG = "SettingsActivity"
    }
}
