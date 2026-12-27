package dev.weixiao.wxfilemanager

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.navigation.NavController
import androidx.navigation.NavOptions
import androidx.navigation.findNavController
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.weixiao.wxfilemanager.databinding.ActivityMainBinding
import dev.weixiao.wxfilemanager.ui.settings.SettingsActivity
import dev.weixiao.wxfilemanager.utils.StoragePermission
import dev.weixiao.wxfilemanager.viewmodel.MainViewModel

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val mainViewModel: MainViewModel by viewModels()
    private var permissionDialog: AlertDialog? = null

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (!StoragePermission.hasStorageAccess(this)) {
            showStoragePermissionDenied()
        }
    }

    private val allFilesAccessLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (!StoragePermission.hasStorageAccess(this)) {
            showStoragePermissionDenied()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdgeInsets()

        val navController = findNavController(R.id.nav_host_fragment_activity_main)
        
        // Handle TabLayout selection
        binding.tabLayout.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab?) {
                when (tab?.position) {
                    0 -> navigateToTab(navController, R.id.navigation_local)
                    1 -> navigateToTab(navController, R.id.navigation_smb)
                }
            }
            override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab?) {}
            override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab?) {}
        })

        // Sync TabLayout with NavController
        navController.addOnDestinationChangedListener { _, destination, _ ->
            when (destination.id) {
                R.id.navigation_local -> binding.tabLayout.getTabAt(0)?.select()
                R.id.navigation_smb -> binding.tabLayout.getTabAt(1)?.select()
            }
        }

        // Handle Search and Sort clicks - delegated to current fragment via shared ViewModel event bus
        binding.btnSearch.setOnClickListener {
            mainViewModel.emit(MainViewModel.UiEvent.OpenSearch)
        }

        binding.btnSort.setOnClickListener {
            mainViewModel.emit(MainViewModel.UiEvent.OpenViewSettings)
        }

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // Hide default ActionBar to use custom top bar
        supportActionBar?.hide()
        
        handleIntent(intent)
        
        if (savedInstanceState == null) {
            requestPermissions()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handleIntent(it) }
    }

    private fun handleIntent(intent: Intent) {
        val path = intent.getStringExtra("navigate_path")
        val isSmb = intent.getBooleanExtra("is_smb", false)
        
        if (path != null) {
            val navController = findNavController(R.id.nav_host_fragment_activity_main)
            if (isSmb) {
                mainViewModel.requestSmbLocation(intent.getStringExtra("smb_share"), path)
                navigateToTab(navController, R.id.navigation_smb)
            } else {
                mainViewModel.requestLocalLocation(path)
                navigateToTab(navController, R.id.navigation_local)
            }
        }
    }

    private fun navigateToTab(navController: NavController, destinationId: Int) {
        if (navController.currentDestination?.id == destinationId) return
        val navOptions = NavOptions.Builder()
            .setPopUpTo(navController.graph.startDestinationId, false, true)
            .setLaunchSingleTop(true)
            .setRestoreState(true)
            .build()
        navController.navigate(destinationId, null, navOptions)
    }

    private fun requestPermissions() {
        if (StoragePermission.hasStorageAccess(this)) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            openAllFilesAccessSettings()
        } else {
            legacyStoragePermissionLauncher.launch(StoragePermission.runtimePermissions())
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun openAllFilesAccessSettings() {
        val appSettingsIntent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
            data = "package:$packageName".toUri()
        }
        try {
            allFilesAccessLauncher.launch(appSettingsIntent)
        } catch (e: ActivityNotFoundException) {
            try {
                allFilesAccessLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (e2: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    R.string.storage_permission_settings_unavailable,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showStoragePermissionDenied() {
        permissionDialog?.dismiss()
        permissionDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.storage_permission_title)
            .setMessage(R.string.storage_permission_denied)
            .setPositiveButton(R.string.storage_permission_open_settings) { _, _ ->
                openStoragePermissionSettings()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.container) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.appBar.updatePadding(top = safe.top)
            binding.container.updatePadding(
                left = safe.left,
                right = safe.right,
                bottom = safe.bottom
            )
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

    private fun openStoragePermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            openAllFilesAccessSettings()
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = "package:$packageName".toUri()
            })
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                this,
                R.string.storage_permission_settings_unavailable,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onDestroy() {
        permissionDialog?.dismiss()
        permissionDialog = null
        super.onDestroy()
    }

    override fun onSupportNavigateUp(): Boolean {
        val navController = findNavController(R.id.nav_host_fragment_activity_main)
        return navController.navigateUp() || super.onSupportNavigateUp()
    }
}
