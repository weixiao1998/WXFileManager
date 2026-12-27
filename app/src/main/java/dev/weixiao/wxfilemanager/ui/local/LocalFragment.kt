package dev.weixiao.wxfilemanager.ui.local

import android.view.View
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.weixiao.wxfilemanager.R
import dev.weixiao.wxfilemanager.model.FileModel
import dev.weixiao.wxfilemanager.ui.BaseFileListFragment
import dev.weixiao.wxfilemanager.utils.FileOpener
import dev.weixiao.wxfilemanager.utils.StorageAccessPolicy
import dev.weixiao.wxfilemanager.viewmodel.FileListViewModel
import dev.weixiao.wxfilemanager.viewmodel.LocalViewModel
import dev.weixiao.wxfilemanager.viewmodel.MainViewModel
import kotlinx.coroutines.launch

class LocalFragment : BaseFileListFragment() {

    private val viewModel: LocalViewModel by viewModels()
    override val mainViewModel: MainViewModel by activityViewModels()
    override val fileListViewModel: FileListViewModel get() = viewModel

    override fun isSmb(): Boolean = false

    override fun isNewFolderActionAvailable(): Boolean =
        viewModel.restrictedDirectory.value == null

    override fun shouldShowEmptyState(): Boolean =
        viewModel.restrictedDirectory.value == null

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
            renderContentState()
        }

        viewModel.restrictedDirectory.observe(viewLifecycleOwner) {
            renderContentState()
        }

        viewModel.loading.observe(viewLifecycleOwner) {
            renderContentState()
        }

        viewModel.breadcrumbs.observe(viewLifecycleOwner) { crumbs ->
            updateBreadcrumbUI(crumbs)
        }

        binding.restrictedStateAction.setOnClickListener {
            viewModel.openOwnAppDataDirectory()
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

    private fun renderContentState() {
        val restricted = viewModel.restrictedDirectory.value
        if (restricted != null) {
            binding.restrictedState.visibility = View.VISIBLE
            binding.recyclerView.visibility = View.GONE
            binding.emptyText.visibility = View.GONE
            binding.restrictedStateMessage.text = getString(
                R.string.restricted_state_message,
                StorageAccessPolicy.restrictedAreaName(restricted.zone)
            )
        } else {
            binding.restrictedState.visibility = View.GONE
            binding.recyclerView.visibility = View.VISIBLE
            val showEmpty = viewModel.loading.value != true &&
                viewModel.filteredFiles.value.isNullOrEmpty()
            binding.emptyText.visibility = if (showEmpty) View.VISIBLE else View.GONE
        }
        updateNewFolderActionVisibility()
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
