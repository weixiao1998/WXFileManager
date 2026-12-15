package dev.weixiao.wxfilemanager.ui.local

import android.app.Activity
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.weixiao.wxfilemanager.model.FileModel
import dev.weixiao.wxfilemanager.ui.BaseFileListFragment
import dev.weixiao.wxfilemanager.utils.FileOpener
import dev.weixiao.wxfilemanager.utils.SafManager
import dev.weixiao.wxfilemanager.viewmodel.FileListViewModel
import dev.weixiao.wxfilemanager.viewmodel.LocalViewModel
import dev.weixiao.wxfilemanager.viewmodel.MainViewModel
import kotlinx.coroutines.launch

class LocalFragment : BaseFileListFragment() {

    private val viewModel: LocalViewModel by viewModels()
    override val mainViewModel: MainViewModel by activityViewModels()
    override val fileListViewModel: FileListViewModel get() = viewModel
    private var permissionDialog: AlertDialog? = null

    private val safLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.data
            val path = viewModel.requestPermissionPath.value
            if (uri != null && path != null) {
                SafManager.saveUriPermission(requireContext(), path, uri)
                viewModel.onPermissionGranted(path)
            }
        } else {
            viewModel.clearPermissionRequest()
        }
    }

    override fun isSmb(): Boolean = false

    override fun getScrollPositionKey(): String? = viewModel.currentPath.value

    override fun onItemClicked(file: FileModel) {
        if (file.isDirectory) {
            saveScrollPosition()
            viewModel.loadFiles(file.path)
        } else {
            handleFileClick(file)
        }
    }

    override fun openUnsupportedFile(file: FileModel) {
        FileOpener.openWithExternalApp(requireContext(), file)
    }

    override fun navigateUp(): Boolean = viewModel.navigateUp()

    override fun onSwipeRefresh() {
        viewModel.loadFiles(viewModel.currentPath.value ?: "")
    }

    override fun onResume() {
        super.onResume()
        viewModel.reloadIfPermissionGranted()
    }

    override fun setupObservers() {
        viewModel.filteredFiles.observe(viewLifecycleOwner) { files ->
            submitFileList(files)
        }

        viewModel.breadcrumbs.observe(viewLifecycleOwner) { crumbs ->
            updateBreadcrumbUI(crumbs)
        }

        viewModel.requestPermissionPath.observe(viewLifecycleOwner) { path ->
            if (path != null) {
                showSafPermissionDialog(path)
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                mainViewModel.localLocationRequest.collect { path ->
                    if (path != null) {
                        viewModel.loadFiles(path)
                        mainViewModel.consumeLocalLocation()
                    }
                }
            }
        }
    }

    private fun showSafPermissionDialog(path: String) {
        permissionDialog?.dismiss()
        permissionDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle("需要权限")
            .setMessage("Android 系统限制访问 $path 目录。请在接下来的界面中点击\"使用此文件夹\"并授予权限。")
            .setPositiveButton("去授权") { _, _ ->
                val intent = SafManager.getActionOpenDocumentTreeIntent(path)
                if (intent != null) {
                    safLauncher.launch(intent)
                } else {
                    Toast.makeText(context, "无法发起授权请求", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消") { _, _ ->
                viewModel.clearPermissionRequest()
            }
            .setCancelable(false)
            .show()
    }

    override fun onDestroyView() {
        permissionDialog?.dismiss()
        permissionDialog = null
        super.onDestroyView()
    }

    private fun updateBreadcrumbUI(crumbs: List<LocalViewModel.BreadcrumbItem>) {
        binding.breadcrumbContainer.removeAllViews()
        for (i in crumbs.indices) {
            val crumb = crumbs[i]
            val crumbBinding = dev.weixiao.wxfilemanager.databinding.ItemBreadcrumbBinding.inflate(layoutInflater, binding.breadcrumbContainer, false)
            crumbBinding.breadcrumbName.text = crumb.name
            crumbBinding.breadcrumbDivider.visibility = if (i == crumbs.size - 1) View.GONE else View.VISIBLE

            crumbBinding.root.setOnClickListener {
                saveScrollPosition()
                viewModel.loadFiles(crumb.path)
            }
            binding.breadcrumbContainer.addView(crumbBinding.root)
        }

        binding.breadcrumbScroll.post {
            binding.breadcrumbScroll.fullScroll(View.FOCUS_RIGHT)
        }
    }
}
