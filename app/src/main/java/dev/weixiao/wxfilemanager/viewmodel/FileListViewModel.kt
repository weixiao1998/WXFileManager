package dev.weixiao.wxfilemanager.viewmodel

import androidx.lifecycle.LiveData
import dev.weixiao.wxfilemanager.model.FileModel

interface FileListViewModel {
    val filteredFiles: LiveData<List<FileModel>>
    val viewMode: LiveData<FileModel.ViewMode>
    val loading: LiveData<Boolean>
    val currentPath: LiveData<String>
    fun setViewMode(mode: FileModel.ViewMode)
    fun setSortMode(mode: FileModel.SortMode)
    fun getSortMode(): FileModel.SortMode
    fun refreshCurrentDirectory()
}
