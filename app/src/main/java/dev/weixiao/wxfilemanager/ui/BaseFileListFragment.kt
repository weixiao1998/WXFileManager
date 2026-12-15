package dev.weixiao.wxfilemanager.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import dev.weixiao.wxfilemanager.R
import dev.weixiao.wxfilemanager.adapter.FileAdapter
import dev.weixiao.wxfilemanager.databinding.DialogViewSettingsBinding
import dev.weixiao.wxfilemanager.databinding.FragmentFileListBinding
import dev.weixiao.wxfilemanager.model.FileModel
import dev.weixiao.wxfilemanager.ui.viewer.ImageViewerActivity
import dev.weixiao.wxfilemanager.ui.viewer.SearchActivity
import dev.weixiao.wxfilemanager.ui.viewer.TextViewerActivity
import dev.weixiao.wxfilemanager.ui.viewer.VlcVideoPlayerActivity
import dev.weixiao.wxfilemanager.viewmodel.FileListViewModel
import dev.weixiao.wxfilemanager.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

abstract class BaseFileListFragment : Fragment() {

    protected var _binding: FragmentFileListBinding? = null
    protected val binding get() = _binding!!
    protected lateinit var adapter: FileAdapter
    private val loadingRunnable = Runnable { binding.loadingIndicator.visibility = View.VISIBLE }
    private var viewSettingsDialog: AlertDialog? = null
    protected val scrollPositions = mutableMapOf<String, Int>()

    protected abstract val fileListViewModel: FileListViewModel
    protected abstract val mainViewModel: MainViewModel

    protected abstract fun isSmb(): Boolean
    protected abstract fun getScrollPositionKey(): String?
    protected abstract fun onItemClicked(file: FileModel)
    protected abstract fun openUnsupportedFile(file: FileModel)
    protected abstract fun navigateUp(): Boolean
    protected abstract fun onSwipeRefresh()
    protected abstract fun setupObservers()
    protected open fun getSearchShareName(): String? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentFileListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = FileAdapter { file -> onItemClicked(file) }
        binding.recyclerView.layoutManager = LinearLayoutManager(context)
        binding.recyclerView.adapter = adapter

        fileListViewModel.viewMode.observe(viewLifecycleOwner) { mode ->
            adapter.setViewMode(mode)
            updateRecyclerViewLayout(mode)
        }

        fileListViewModel.loading.observe(viewLifecycleOwner) { loading ->
            if (!loading) {
                binding.swipeRefresh.isRefreshing = false
                binding.loadingIndicator.removeCallbacks(loadingRunnable)
                binding.loadingIndicator.visibility = View.GONE
            } else {
                binding.loadingIndicator.removeCallbacks(loadingRunnable)
                binding.loadingIndicator.postDelayed(loadingRunnable, 300)
            }
        }

        binding.swipeRefresh.setOnRefreshListener { onSwipeRefresh() }

        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                saveScrollPosition()
                if (!navigateUp()) {
                    isEnabled = false
                    requireActivity().onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                mainViewModel.events.collect { event ->
                    when (event) {
                        MainViewModel.UiEvent.OpenSearch -> showSearchDialog()
                        MainViewModel.UiEvent.OpenViewSettings -> showViewSettingsDialog()
                    }
                }
            }
        }

        setupObservers()
    }

    protected fun submitFileList(files: List<FileModel>) {
        adapter.submitList(files) {
            binding.emptyText.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
            if (fileListViewModel.loading.value != true) {
                restoreScrollPosition()
            }
        }
    }

    protected fun handleFileClick(file: FileModel) {
        if (file.isImage) {
            val imageList = fileListViewModel.filteredFiles.value?.filter { it.isImage } ?: emptyList()
            val position = imageList.indexOfFirst { it.path == file.path }.coerceAtLeast(0)
            val intent = Intent(requireContext(), ImageViewerActivity::class.java).apply {
                putParcelableArrayListExtra("imageList", ArrayList(imageList))
                putExtra("position", position)
            }
            startActivity(intent)
        } else if (file.isVideo) {
            val intent = Intent(requireContext(), VlcVideoPlayerActivity::class.java).apply {
                putExtra("name", file.name)
                putExtra("path", file.path)
                putExtra("isSmb", isSmb())
            }
            startActivity(intent)
        } else if (file.isText) {
            val intent = Intent(requireContext(), TextViewerActivity::class.java).apply {
                putExtra("name", file.name)
                putExtra("path", file.path)
                putExtra("isSmb", isSmb())
                putExtra("size", file.size)
            }
            startActivity(intent)
        } else {
            openUnsupportedFile(file)
        }
    }

    fun showSearchDialog() {
        val intent = Intent(requireContext(), SearchActivity::class.java).apply {
            putExtra("path", fileListViewModel.currentPath.value ?: "")
            putExtra("isSmb", isSmb())
            getSearchShareName()?.let { putExtra("smb_share", it) }
        }
        startActivity(intent)
    }

    fun showViewSettingsDialog() {
        viewSettingsDialog?.dismiss()
        val dialogView = DialogViewSettingsBinding.inflate(layoutInflater)
        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView.root)
            .create()

        when (fileListViewModel.viewMode.value) {
            FileModel.ViewMode.LIST_SMALL -> dialogView.chipListSmall.isChecked = true
            FileModel.ViewMode.LIST_MEDIUM -> dialogView.chipListMedium.isChecked = true
            FileModel.ViewMode.LIST_LARGE -> dialogView.chipListLarge.isChecked = true
            FileModel.ViewMode.GRID_SMALL -> dialogView.chipGridSmall.isChecked = true
            FileModel.ViewMode.GRID_MEDIUM -> dialogView.chipGridMedium.isChecked = true
            FileModel.ViewMode.GRID_LARGE -> dialogView.chipGridLarge.isChecked = true
            else -> {}
        }

        val viewModeListener = com.google.android.material.chip.ChipGroup.OnCheckedStateChangeListener { group, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@OnCheckedStateChangeListener
            if (group == dialogView.chipGroupViewList) {
                dialogView.chipGroupViewGrid.clearCheck()
            } else {
                dialogView.chipGroupViewList.clearCheck()
            }
            val mode = when (checkedId) {
                R.id.chip_list_small -> FileModel.ViewMode.LIST_SMALL
                R.id.chip_list_medium -> FileModel.ViewMode.LIST_MEDIUM
                R.id.chip_list_large -> FileModel.ViewMode.LIST_LARGE
                R.id.chip_grid_small -> FileModel.ViewMode.GRID_SMALL
                R.id.chip_grid_medium -> FileModel.ViewMode.GRID_MEDIUM
                R.id.chip_grid_large -> FileModel.ViewMode.GRID_LARGE
                else -> null
            }
            mode?.let { fileListViewModel.setViewMode(it) }
        }

        dialogView.chipGroupViewList.setOnCheckedStateChangeListener(viewModeListener)
        dialogView.chipGroupViewGrid.setOnCheckedStateChangeListener(viewModeListener)

        dialogView.chipGroupSort.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val sort = when (checkedId) {
                R.id.chip_sort_name_asc -> FileModel.SortMode.NAME_ASC
                R.id.chip_sort_name_desc -> FileModel.SortMode.NAME_DESC
                R.id.chip_sort_date_desc -> FileModel.SortMode.DATE_DESC
                R.id.chip_sort_date_asc -> FileModel.SortMode.DATE_ASC
                R.id.chip_sort_size_desc -> FileModel.SortMode.SIZE_DESC
                R.id.chip_sort_size_asc -> FileModel.SortMode.SIZE_ASC
                else -> null
            }
            sort?.let { fileListViewModel.setSortMode(it) }
        }

        updateCacheSize(dialogView)

        dialogView.btnClearThumbnailCache.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                Glide.get(requireContext()).clearDiskCache()
                withContext(Dispatchers.Main) {
                    Glide.get(requireContext()).clearMemory()
                    Toast.makeText(context, "缩略图缓存已清理", Toast.LENGTH_SHORT).show()
                    updateCacheSize(dialogView)
                }
            }
        }

        dialogView.btnClearTempCache.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val cacheDir = requireContext().cacheDir
                cacheDir.listFiles()?.forEach { file ->
                    if (file.name != ".nomedia" && file.name != "image_manager_disk_cache") {
                        deleteRecursively(file)
                    }
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "临时文件已清理", Toast.LENGTH_SHORT).show()
                    updateCacheSize(dialogView)
                }
            }
        }

        dialog.setOnDismissListener {
            if (viewSettingsDialog === dialog) viewSettingsDialog = null
        }
        viewSettingsDialog = dialog
        dialog.show()
    }

    private fun updateCacheSize(dialogBinding: DialogViewSettingsBinding) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val cacheDir = requireContext().cacheDir
            val glideCacheDir = java.io.File(cacheDir, "image_manager_disk_cache")

            val thumbnailSize = if (glideCacheDir.exists()) getDirSize(glideCacheDir) else 0L

            var tempSize = 0L
            cacheDir.listFiles()?.forEach { file ->
                if (file.name != ".nomedia" && file.name != "image_manager_disk_cache") {
                    tempSize += if (file.isDirectory) getDirSize(file) else file.length()
                }
            }

            val thumbnailSizeStr = android.text.format.Formatter.formatFileSize(requireContext(), thumbnailSize)
            val tempSizeStr = android.text.format.Formatter.formatFileSize(requireContext(), tempSize)

            withContext(Dispatchers.Main) {
                dialogBinding.tvThumbnailCacheSize.text = "缩略图缓存: $thumbnailSizeStr"
                dialogBinding.tvTempCacheSize.text = "临时文件: $tempSizeStr"
            }
        }
    }

    private fun getDirSize(dir: java.io.File): Long {
        var size = 0L
        dir.listFiles()?.forEach { file ->
            size += if (file.isDirectory) getDirSize(file) else file.length()
        }
        return size
    }

    private fun deleteRecursively(file: java.io.File) {
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteRecursively(it) }
        }
        file.delete()
    }

    protected fun updateRecyclerViewLayout(mode: FileModel.ViewMode) {
        val isGrid = mode.name.startsWith("GRID")
        if (isGrid) {
            val spanCount = when (mode) {
                FileModel.ViewMode.GRID_SMALL -> 5
                FileModel.ViewMode.GRID_MEDIUM -> 4
                FileModel.ViewMode.GRID_LARGE -> 3
                else -> 4
            }
            binding.recyclerView.layoutManager = GridLayoutManager(context, spanCount)
        } else {
            binding.recyclerView.layoutManager = LinearLayoutManager(context)
        }
    }

    protected fun saveScrollPosition() {
        val key = getScrollPositionKey() ?: return
        val layoutManager = binding.recyclerView.layoutManager as? LinearLayoutManager ?: return
        val position = layoutManager.findFirstVisibleItemPosition()
        if (position != RecyclerView.NO_POSITION) {
            scrollPositions[key] = position
        }
    }

    protected fun restoreScrollPosition() {
        val key = getScrollPositionKey() ?: return
        val position = scrollPositions[key] ?: return
        val layoutManager = binding.recyclerView.layoutManager as? LinearLayoutManager ?: return
        layoutManager.scrollToPositionWithOffset(position, 0)
    }

    override fun onDestroyView() {
        _binding?.loadingIndicator?.removeCallbacks(loadingRunnable)
        viewSettingsDialog?.dismiss()
        viewSettingsDialog = null
        super.onDestroyView()
        _binding = null
    }
}
