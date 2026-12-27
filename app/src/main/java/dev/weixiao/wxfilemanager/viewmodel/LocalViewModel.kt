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
import dev.weixiao.wxfilemanager.utils.StorageAccessPolicy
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

    private val _restrictedDirectory = MutableLiveData<RestrictedDirectory?>()
    val restrictedDirectory: LiveData<RestrictedDirectory?> = _restrictedDirectory

    private var currentSearchQuery = ""
    private var currentSortMode = FileModel.SortMode.NAME_ASC
    private var awaitingStoragePermission = false
    private var loadJob: Job? = null
    private var loadGeneration = 0

    private val _viewMode = MutableLiveData(FileModel.ViewMode.LIST_MEDIUM)
    override val viewMode: LiveData<FileModel.ViewMode> = _viewMode

    data class BreadcrumbItem(val name: String, val path: String)
    data class RestrictedDirectory(
        val path: String,
        val zone: StorageAccessPolicy.Zone,
        val ownAppDataPath: String
    )

    init {
        val rootPath = Environment.getExternalStorageDirectory().absolutePath
        _currentPath.value = rootPath
        loadFiles(rootPath)
    }

    fun loadFiles(path: String) {
        val generation = ++loadGeneration
        loadJob?.cancel()

        val app = getApplication<Application>()
        val zone = StorageAccessPolicy.zoneOf(app, path)
        if (zone.isRestricted) {
            awaitingStoragePermission = false
            _loading.value = false
            _currentPath.value = path
            updateBreadcrumbs(path)
            _restrictedDirectory.value = RestrictedDirectory(
                path = path,
                zone = zone,
                ownAppDataPath = StorageAccessPolicy.ownAppDataDirectory(app)
            )
            _files.value = emptyList()
            applyFilterAndSort()
            return
        }

        if (!zone.isOwnApp && !StoragePermission.hasStorageAccess(app)) {
            awaitingStoragePermission = true
            _loading.value = false
            _restrictedDirectory.value = null
            _currentPath.value = path
            updateBreadcrumbs(path)
            _files.value = emptyList()
            applyFilterAndSort()
            return
        }
        awaitingStoragePermission = false

        _loading.value = true
        _restrictedDirectory.value = null
        _currentPath.value = path
        updateBreadcrumbs(path)
        loadJob = viewModelScope.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    listLocalFiles(path)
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

    /** 受限目录页面上的“查看本应用数据目录”入口。 */
    fun openOwnAppDataDirectory() {
        val path = _restrictedDirectory.value?.ownAppDataPath
            ?: StorageAccessPolicy.ownAppDataDirectory(getApplication())
        loadFiles(path)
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
        val zone = StorageAccessPolicy.zoneOf(getApplication(), current)
        if (parent != null && (zone.isRestricted || zone.isOwnApp || parent.canRead())) {
            loadFiles(parent.absolutePath)
            return true
        }
        return false
    }
    
    fun getParentPath(): String? {
        val current = _currentPath.value ?: return null
        return File(current).parentFile?.absolutePath
    }

    private fun listLocalFiles(path: String): List<FileModel> {
        val dir = File(path)
        val files = dir.listFiles()?.toList() ?: emptyList()
        return files.map { file ->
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

    companion object {
        private const val TAG = "LocalViewModel"
    }
}
