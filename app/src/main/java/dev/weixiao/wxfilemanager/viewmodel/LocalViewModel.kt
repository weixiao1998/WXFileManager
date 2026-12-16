package dev.weixiao.wxfilemanager.viewmodel

import android.app.Application
import android.os.Environment
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.weixiao.wxfilemanager.model.FileModel
import dev.weixiao.wxfilemanager.utils.SafManager
import dev.weixiao.wxfilemanager.utils.StoragePermission
import java.io.File

class LocalViewModel(application: Application) : AndroidViewModel(application), FileListViewModel {

    private val _files = MutableLiveData<List<FileModel>>()
    val files: LiveData<List<FileModel>> = _files

    private val _filteredFiles = MutableLiveData<List<FileModel>>()
    override val filteredFiles: LiveData<List<FileModel>> = _filteredFiles

    private val _currentPath = MutableLiveData<String>()
    override val currentPath: LiveData<String> = _currentPath

    private val _loading = MutableLiveData(false)
    override val loading: LiveData<Boolean> = _loading

    private val _breadcrumbs = MutableLiveData<List<BreadcrumbItem>>()
    val breadcrumbs: LiveData<List<BreadcrumbItem>> = _breadcrumbs

    private val _requestPermissionPath = MutableLiveData<String?>()
    val requestPermissionPath: LiveData<String?> = _requestPermissionPath

    private var currentSearchQuery = ""
    private var currentSortMode = FileModel.SortMode.NAME_ASC
    private var awaitingStoragePermission = false
    private var loadJob: Job? = null
    private var loadGeneration = 0

    private val _viewMode = MutableLiveData(FileModel.ViewMode.LIST_MEDIUM)
    override val viewMode: LiveData<FileModel.ViewMode> = _viewMode

    data class BreadcrumbItem(val name: String, val path: String)

    init {
        val rootPath = Environment.getExternalStorageDirectory().absolutePath
        _currentPath.value = rootPath
        loadFiles(rootPath)
    }

    fun loadFiles(path: String) {
        val generation = ++loadGeneration
        loadJob?.cancel()

        if (SafManager.needsPermission(getApplication(), path)) {
            _loading.value = false
            _requestPermissionPath.value = path
            return
        }

        if (!SafManager.isRestrictedPath(path) &&
            !StoragePermission.hasStorageAccess(getApplication())
        ) {
            awaitingStoragePermission = true
            _loading.value = false
            _currentPath.value = path
            updateBreadcrumbs(path)
            _files.value = emptyList()
            applyFilterAndSort()
            return
        }
        awaitingStoragePermission = false

        _loading.value = true
        _currentPath.value = path
        updateBreadcrumbs(path)
        loadJob = viewModelScope.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    if (SafManager.isRestrictedPath(path)) {
                        SafManager.listFiles(getApplication(), path)
                    } else {
                        val dir = File(path)
                        val files = dir.listFiles()?.toList() ?: emptyList()
                        files.map { file ->
                            val mimeType = if (file.isDirectory) null else {
                                val extension = file.extension.lowercase()
                                MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                            }
                            FileModel(
                                name = file.name,
                                path = file.absolutePath,
                                isDirectory = file.isDirectory,
                                size = if (file.isDirectory) 0 else file.length(),
                                lastModified = file.lastModified(),
                                mimeType = mimeType
                            )
                        }
                    }
                }
                if (generation != loadGeneration) return@launch
                _files.value = list
                applyFilterAndSort()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "loadFiles failed for $path", e)
                if (generation == loadGeneration) {
                    _files.value = emptyList()
                    applyFilterAndSort()
                }
            } finally {
                if (generation == loadGeneration) {
                    _loading.value = false
                }
            }
        }
    }

    fun reloadIfPermissionGranted() {
        if (!awaitingStoragePermission) return
        if (!StoragePermission.hasStorageAccess(getApplication())) return
        awaitingStoragePermission = false
        loadFiles(_currentPath.value ?: Environment.getExternalStorageDirectory().absolutePath)
    }

    fun onPermissionGranted(path: String) {
        _requestPermissionPath.value = null
        loadFiles(path)
    }

    fun clearPermissionRequest() {
        _requestPermissionPath.value = null
    }

    fun setSearchQuery(query: String) {
        currentSearchQuery = query
        applyFilterAndSort()
    }

    override fun setSortMode(mode: FileModel.SortMode) {
        currentSortMode = mode
        applyFilterAndSort()
    }

    override fun getSortMode(): FileModel.SortMode = currentSortMode

    override fun setViewMode(mode: FileModel.ViewMode) {
        _viewMode.value = mode
    }

    override fun refreshCurrentDirectory() {
        loadFiles(_currentPath.value ?: return)
    }

    private fun applyFilterAndSort() {
        val allFiles = _files.value ?: return
        _filteredFiles.value = FileModel.filterAndSort(allFiles, currentSearchQuery, currentSortMode)
    }

    private fun updateBreadcrumbs(path: String) {
        val rootPath = Environment.getExternalStorageDirectory().absolutePath
        val crumbs = mutableListOf<BreadcrumbItem>()
        
        // Always start with "Home" (External Storage)
        crumbs.add(BreadcrumbItem("存储主目录", rootPath))
        
        if (path != rootPath && path.startsWith(rootPath)) {
            val subPath = path.substring(rootPath.length).trimStart('/')
            if (subPath.isNotEmpty()) {
                val segments = subPath.split('/')
                var currentAccumulatedPath = rootPath
                for (segment in segments) {
                    if (segment.isEmpty()) continue
                    currentAccumulatedPath += "/$segment"
                    crumbs.add(BreadcrumbItem(segment, currentAccumulatedPath))
                }
            }
        }
        _breadcrumbs.value = crumbs
    }

    fun navigateUp(): Boolean {
        val current = _currentPath.value ?: return false
        val parent = File(current).parentFile
        if (parent != null && parent.canRead()) {
            loadFiles(parent.absolutePath)
            return true
        }
        return false
    }
    
    fun getParentPath(): String? {
        val current = _currentPath.value ?: return null
        return File(current).parentFile?.absolutePath
    }

    companion object {
        private const val TAG = "LocalViewModel"
    }
}
