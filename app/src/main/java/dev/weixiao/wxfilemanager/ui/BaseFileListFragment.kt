package dev.weixiao.wxfilemanager.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.google.android.material.bottomsheet.BottomSheetDialog
import dev.weixiao.wxfilemanager.R
import dev.weixiao.wxfilemanager.adapter.FileAdapter
import dev.weixiao.wxfilemanager.databinding.FragmentFileListBinding
import dev.weixiao.wxfilemanager.databinding.SheetViewSettingsBinding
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
    private var viewSettingsDialog: BottomSheetDialog? = null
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
        val dialogView = SheetViewSettingsBinding.inflate(layoutInflater)
        val dialog = BottomSheetDialog(requireContext())
        dialog.setContentView(dialogView.root)
        dialog.behavior.skipCollapsed = true

        val initialMode = fileListViewModel.viewMode.value ?: FileModel.ViewMode.LIST_MEDIUM
        var isGrid = initialMode.name.startsWith("GRID")
        var size = when (initialMode) {
            FileModel.ViewMode.LIST_SMALL, FileModel.ViewMode.GRID_SMALL -> 0
            FileModel.ViewMode.LIST_MEDIUM, FileModel.ViewMode.GRID_MEDIUM -> 1
            else -> 2
        }

        if (isGrid) {
            dialogView.btnViewGrid.isChecked = true
        } else {
            dialogView.btnViewList.isChecked = true
        }
        when (size) {
            0 -> dialogView.btnSizeSmall.isChecked = true
            1 -> dialogView.btnSizeMedium.isChecked = true
            else -> dialogView.btnSizeLarge.isChecked = true
        }

        fun applyViewMode() {
            val mode = when (size) {
                0 -> if (isGrid) FileModel.ViewMode.GRID_SMALL else FileModel.ViewMode.LIST_SMALL
                1 -> if (isGrid) FileModel.ViewMode.GRID_MEDIUM else FileModel.ViewMode.LIST_MEDIUM
                else -> if (isGrid) FileModel.ViewMode.GRID_LARGE else FileModel.ViewMode.LIST_LARGE
            }
            fileListViewModel.setViewMode(mode)
        }

        dialogView.viewTypeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            isGrid = checkedId == R.id.btn_view_grid
            applyViewMode()
        }
        dialogView.sizeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            size = when (checkedId) {
                R.id.btn_size_small -> 0
                R.id.btn_size_medium -> 1
                else -> 2
            }
            applyViewMode()
        }

        val sortOptions = listOf(
            R.string.sort_name_asc to FileModel.SortMode.NAME_ASC,
            R.string.sort_name_desc to FileModel.SortMode.NAME_DESC,
            R.string.sort_date_desc to FileModel.SortMode.DATE_DESC,
            R.string.sort_date_asc to FileModel.SortMode.DATE_ASC,
            R.string.sort_size_desc to FileModel.SortMode.SIZE_DESC,
            R.string.sort_size_asc to FileModel.SortMode.SIZE_ASC
        )
        val sortLabels = sortOptions.map { getString(it.first) }
        dialogView.sortDropdown.setAdapter(
            ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1, sortLabels)
        )
        val currentSort = fileListViewModel.getSortMode()
        val currentSortIndex = sortOptions.indexOfFirst { it.second == currentSort }.coerceAtLeast(0)
        dialogView.sortDropdown.setText(sortLabels[currentSortIndex], false)
        dialogView.sortDropdown.setOnItemClickListener { _, _, position, _ ->
            fileListViewModel.setSortMode(sortOptions[position].second)
        }
        dialogView.btnDone.setOnClickListener { dialog.dismiss() }

        updateCacheSize(dialogView)

        dialogView.btnClearThumbnailCache.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                Glide.get(requireContext()).clearDiskCache()
                withContext(Dispatchers.Main) {
                    Glide.get(requireContext()).clearMemory()
                    Toast.makeText(context, R.string.cache_thumbnail_cleared, Toast.LENGTH_SHORT).show()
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
                    Toast.makeText(context, R.string.cache_temp_cleared, Toast.LENGTH_SHORT).show()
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

    private fun updateCacheSize(dialogBinding: SheetViewSettingsBinding) {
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

            val thumbnailSizeStr = android.text.format.Formatter.formatShortFileSize(requireContext(), thumbnailSize)
            val tempSizeStr = android.text.format.Formatter.formatShortFileSize(requireContext(), tempSize)

            withContext(Dispatchers.Main) {
                dialogBinding.tvThumbnailCacheSize.text =
                    getString(R.string.cache_thumbnail_size, thumbnailSizeStr)
                dialogBinding.tvTempCacheSize.text =
                    getString(R.string.cache_temp_size, tempSizeStr)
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
