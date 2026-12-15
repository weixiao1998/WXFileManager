package dev.weixiao.wxfilemanager

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.navigation.findNavController
import dev.weixiao.wxfilemanager.databinding.ActivityMainBinding
import dev.weixiao.wxfilemanager.utils.StoragePermission
import dev.weixiao.wxfilemanager.viewmodel.MainViewModel

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val mainViewModel: MainViewModel by viewModels()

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

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val navController = findNavController(R.id.nav_host_fragment_activity_main)
        
        // Handle TabLayout selection
        binding.tabLayout.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab?) {
                when (tab?.position) {
                    0 -> if (navController.currentDestination?.id != R.id.navigation_local) {
                        navController.navigate(R.id.navigation_local)
                    }
                    1 -> if (navController.currentDestination?.id != R.id.navigation_smb) {
                        navController.navigate(R.id.navigation_smb)
                    }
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
                // Navigate to SMB and then we need a way to tell SmbFragment to load path
                // For simplicity, let's use a shared event or argument
                val bundle = Bundle().apply { putString("start_path", path) }
                navController.navigate(R.id.navigation_smb, bundle)
            } else {
                val bundle = Bundle().apply { putString("start_path", path) }
                navController.navigate(R.id.navigation_local, bundle)
            }
        }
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
            data = Uri.parse("package:$packageName")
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
        Toast.makeText(this, R.string.storage_permission_denied, Toast.LENGTH_LONG).show()
    }

    override fun onSupportNavigateUp(): Boolean {
        val navController = findNavController(R.id.nav_host_fragment_activity_main)
        return navController.navigateUp() || super.onSupportNavigateUp()
    }
}
