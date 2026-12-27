package dev.weixiao.wxfilemanager.viewmodel

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import dev.weixiao.wxfilemanager.model.FileModel
import dev.weixiao.wxfilemanager.model.SmbServer
import dev.weixiao.wxfilemanager.R
import dev.weixiao.wxfilemanager.WXApplication
import dev.weixiao.wxfilemanager.utils.SavedServers
import dev.weixiao.wxfilemanager.utils.SecurePrefs
import dev.weixiao.wxfilemanager.utils.SmbManager

class SmbViewModel(application: Application) : AndroidViewModel(application), FileListViewModel {

    private val prefs = SecurePrefs.get(application)
    private val persistPasswords = SecurePrefs.isEncrypted(application)
    private val gson = Gson()

    /**
     * 旧版本将 SMB 密码以明文形式存放在 "smb_servers" 这一普通 SharedPreferences 中，
     * 迁移到加密存储后需要把旧数据搬过来并清空原文件。
     */
    private fun migrateLegacyPlainPrefs(context: Context) {
        val legacy = context.getSharedPreferences("smb_servers", Context.MODE_PRIVATE)
        if (legacy.all.isEmpty()) return
        prefs.edit {
            legacy.all.forEach { (key, value) ->
                when (value) {
                    is String -> when {
                        !persistPasswords && key == "last_pass" -> Unit
                        !persistPasswords && key == "server_list" -> {
                            sanitizeServerListJson(value)?.let { putString(key, it) }
                        }
                        else -> putString(key, value)
                    }
                    is Int -> putInt(key, value)
                    is Long -> putLong(key, value)
                    is Float -> putFloat(key, value)
                    is Boolean -> putBoolean(key, value)
                }
            }
        }
        legacy.edit { clear() }
    }

    private fun sanitizeServerListJson(json: String): String? {
        val type = object : TypeToken<List<SmbServer>>() {}.type
        return runCatching {
            val servers: List<SmbServer>? = gson.fromJson(json, type)
            gson.toJson(servers.orEmpty().map { it.copy(pass = "") })
        }.onFailure {
            Log.w(TAG, "Failed to sanitize legacy SMB server list", it)
        }.getOrNull()
    }

    enum class ViewState {
        SERVERS, SHARES, FILES
    }

    private val _viewState = MutableLiveData(ViewState.SERVERS)
    val viewState: LiveData<ViewState> = _viewState

    private val _servers = MutableLiveData<List<SmbServer>>()
    val servers: LiveData<List<SmbServer>> = _servers

    private val _files = MutableLiveData<List<FileModel>>()
    val files: LiveData<List<FileModel>> = _files

    private val _filteredFiles = MutableLiveData<List<FileModel>>()
    override val filteredFiles: LiveData<List<FileModel>> = _filteredFiles

    private val _currentPath = MutableLiveData<String>("")
    override val currentPath: LiveData<String> = _currentPath

    private val _currentShare = MutableLiveData<String?>(null)
    val currentShare: LiveData<String?> = _currentShare

    private val _currentServer = MutableLiveData<SmbServer?>(null)
    val currentServer: LiveData<SmbServer?> = _currentServer

    private val _loading = MutableLiveData(false)
    override val loading: LiveData<Boolean> = _loading

    private val _connected = MutableLiveData<Boolean>(false)
    val connected: LiveData<Boolean> = _connected

    private val _breadcrumbs = MutableLiveData<List<BreadcrumbItem>>()
    val breadcrumbs: LiveData<List<BreadcrumbItem>> = _breadcrumbs

    private val _errorMessage = MutableLiveData<String?>()
    val errorMessage: LiveData<String?> = _errorMessage

    private val _connectSuccess = MutableLiveData<Boolean>()
    val connectSuccess: LiveData<Boolean> = _connectSuccess

    private var currentSearchQuery = ""
    private var currentSortMode = FileModel.SortMode.NAME_ASC
    private var loadJob: Job? = null
    private var connectJob: Job? = null
    private var loadGeneration = 0

    /**
     * 开始新的导航操作时取消旧的加载/连接任务并递增代次。
     * 即使阻塞中的网络调用无法立刻取消，旧结果也会因代次不匹配而丢弃。
     */
    private fun beginNavigation(): Int {
        loadJob?.cancel()
        loadJob = null
        connectJob?.cancel()
        connectJob = null
        return ++loadGeneration
    }

    private val _viewMode = MutableLiveData(FileModel.ViewMode.LIST_MEDIUM)
    override val viewMode: LiveData<FileModel.ViewMode> = _viewMode

    init {
        migrateLegacyPlainPrefs(application)
        loadSavedServers()
        updateBreadcrumbs("", null)

        if (!persistPasswords) {
            prefs.edit { remove("last_pass") }
            _errorMessage.value = getApplication<Application>().getString(
                R.string.smb_secure_storage_unavailable
            )
        }

        // Try to restore last connection if it was active
        val lastHost = prefs.getString("last_host", null)
        val lastUser = prefs.getString("last_user", null)
        val lastPass = if (persistPasswords) prefs.getString("last_pass", null) else null
        val lastShare = prefs.getString("last_share", null)

        if (lastHost != null && lastUser != null && lastPass != null) {
            connect(lastHost, lastUser, lastPass, lastShare)
        }
    }

    fun resetConnectionEvent() {
        _connectSuccess.value = false
    }

    data class BreadcrumbItem(val name: String, val path: String, val share: String? = null)

    private fun loadSavedServers() {
        val json = prefs.getString("server_list", null)
        val serverList: List<SmbServer> = if (json != null) {
            val type = object : TypeToken<List<SmbServer>>() {}.type
            runCatching {
                gson.fromJson<List<SmbServer>>(json, type) ?: emptyList()
            }.onFailure {
                Log.w(TAG, "Failed to parse saved SMB servers", it)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        _servers.value = serverList
    }

    fun saveServer(server: SmbServer) {
        val stored = if (persistPasswords) server else server.copy(pass = "")
        val current = SavedServers.upsert(_servers.value.orEmpty(), stored)
        _servers.value = current
        persistServerList(current)
    }

    /**
     * 编辑已保存的服务器配置。若该服务器正是当前连接，会断开连接，
     * 下次点击服务器时使用新配置重新连接。
     */
    fun updateServer(
        original: SmbServer,
        host: String,
        user: String,
        pass: String
    ): SavedServers.UpdateResult {
        val updated = SmbServer(
            host = host.trim(),
            user = user.trim(),
            pass = if (persistPasswords) pass else ""
        )
        val result = SavedServers.replace(_servers.value.orEmpty(), original, updated)
        if (result is SavedServers.UpdateResult.Updated) {
            _servers.value = result.servers
            persistServerList(result.servers)
            afterServerChanged(original)
        }
        return result
    }

    /** 删除已保存的服务器；若正在使用则同时断开连接。返回是否找到并删除。 */
    fun deleteServer(server: SmbServer): Boolean {
        val current = _servers.value.orEmpty()
        val remaining = SavedServers.remove(current, server)
        if (remaining.size == current.size) return false
        _servers.value = remaining
        persistServerList(remaining)
        afterServerChanged(server)
        return true
    }

    fun isPasswordStorageAvailable(): Boolean = persistPasswords

    private fun persistServerList(servers: List<SmbServer>) {
        prefs.edit { putString("server_list", gson.toJson(servers)) }
    }

    /**
     * 保存或删除配置后回到服务器列表，取消可能仍在进行的连接/加载。
     * 若当前连接属于被修改的服务器，再安全断开；使用连接代次避免
     * 延迟执行的断开误伤随后新建的连接。
     */
    private fun afterServerChanged(server: SmbServer) {
        val wasActive = SmbManager.isConnectionFor(server.host, server.user)
        navigateToServers()
        if (!wasActive) return
        val epoch = SmbManager.connectionEpoch()
        viewModelScope.launch {
            SmbManager.disconnectIfUnchanged(epoch)
        }
    }

    fun shouldPromptForPassword(server: SmbServer): Boolean =
        !persistPasswords && server.pass.isEmpty()

    fun connect(server: SmbServer) {
        connect(server.host, server.user, server.pass, null)
    }

    fun connect(host: String, user: String, pass: String, share: String? = null) {
        val generation = beginNavigation()
        _loading.value = true
        _errorMessage.value = null
        _connectSuccess.value = false
        connectJob = viewModelScope.launch {
            try {
                val result = SmbManager.connect(host, user, pass, share)
                if (generation != loadGeneration) return@launch
                _connected.value = result
                if (result) {
                    val server = SmbServer(host, user, pass)
                    saveServer(server)
                    _currentServer.value = server
                    
                    // Save last connection for recovery
                    prefs.edit().apply {
                        putString("last_host", host)
                        putString("last_user", user)
                        putString("last_share", share)
                        if (persistPasswords) putString("last_pass", pass) else remove("last_pass")
                    }.apply()

                    _connectSuccess.value = true
                    if (share != null) {
                        _currentShare.value = share
                        _viewState.value = ViewState.FILES
                        loadFilesForGeneration(prefs.getString("last_path", "").orEmpty())
                    } else {
                        _currentShare.value = null
                        _viewState.value = ViewState.SHARES
                        loadShares()
                    }
                } else {
                    _errorMessage.value = "无法连接到服务器或共享目录"
                    _loading.value = false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "connect failed", e)
                if (generation == loadGeneration) {
                    _errorMessage.value = "连接失败: ${e.localizedMessage ?: e.message}"
                    _loading.value = false
                    _connected.value = false
                    _connectSuccess.value = false
                }
            }
        }
    }

    private fun loadShares() {
        val generation = ++loadGeneration
        loadJob?.cancel()
        _loading.value = true
        updateBreadcrumbs("", null)
        loadJob = viewModelScope.launch {
            try {
                val shares = SmbManager.listShares()
                if (generation != loadGeneration) return@launch
                _files.value = shares.map { shareName ->
                    FileModel(
                        name = shareName,
                        path = shareName,
                        isDirectory = true,
                        size = 0,
                        lastModified = 0,
                        isSmb = true,
                        smbUrl = "smb://$shareName",
                        itemType = FileModel.ItemType.SHARE
                    )
                }
                applyFilterAndSort()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "load shares failed", e)
            } finally {
                if (generation == loadGeneration) {
                    _loading.value = false
                }
            }
        }
    }

    fun selectShare(shareName: String) {
        val generation = beginNavigation()
        _loading.value = true
        _errorMessage.value = null
        connectJob = viewModelScope.launch {
            try {
                if (SmbManager.connectShare(shareName)) {
                    if (generation != loadGeneration) return@launch
                    _currentShare.value = shareName
                    _viewState.value = ViewState.FILES
                    prefs.edit().putString("last_share", shareName).apply()
                    loadFilesForGeneration("")
                } else if (generation == loadGeneration) {
                    _errorMessage.value = "无法打开SMB共享目录"
                    _loading.value = false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "selectShare failed for $shareName", e)
                if (generation == loadGeneration) {
                    _errorMessage.value = "无法打开SMB共享目录"
                    _loading.value = false
                }
            }
        }
    }

    /**
     * 打开指定共享下的目录，用于搜索结果直接跳转到 SMB 文件夹。
     */
    fun openLocation(share: String?, path: String) {
        val targetShare = share ?: _currentShare.value ?: prefs.getString("last_share", null)
        if (targetShare.isNullOrEmpty()) {
            _errorMessage.value = "无法确定SMB共享目录"
            return
        }

        val generation = beginNavigation()
        _loading.value = true
        _errorMessage.value = null
        connectJob = viewModelScope.launch {
            try {
                if (SmbManager.connectShare(targetShare)) {
                    if (generation != loadGeneration) return@launch
                    _currentShare.value = targetShare
                    _viewState.value = ViewState.FILES
                    _connected.value = true
                    SmbManager.getConnectionInfo()?.let { info ->
                        _currentServer.value = SmbServer(info.host, info.user, info.pass)
                    }
                    prefs.edit().putString("last_share", targetShare).apply()
                    loadFilesForGeneration(path)
                } else if (generation == loadGeneration) {
                    _errorMessage.value = "无法打开SMB共享目录"
                    _loading.value = false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "openLocation failed for $targetShare/$path", e)
                if (generation == loadGeneration) {
                    _errorMessage.value = "无法打开SMB共享目录"
                    _loading.value = false
                }
            }
        }
    }

    fun loadFiles(path: String, useCache: Boolean = true) {
        connectJob?.cancel()
        connectJob = null
        loadFilesForGeneration(path, useCache)
    }

    /**
     * 不取消当前 connectJob 的加载入口，供连接/共享选择成功后在同一个任务里继续加载。
     */
    private fun loadFilesForGeneration(path: String, useCache: Boolean = true) {
        val generation = ++loadGeneration
        loadJob?.cancel()
        _loading.value = true
        _currentPath.value = path
        updateBreadcrumbs(path, _currentShare.value)
        
        prefs.edit().putString("last_path", path).apply()
        
        loadJob = viewModelScope.launch {
            try {
                val list = SmbManager.listFiles(path, useCache)
                if (generation != loadGeneration) return@launch
                _files.value = list
                applyFilterAndSort()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "list files failed for $path", e)
                if (generation == loadGeneration) {
                    _errorMessage.value = "连接已断开，请尝试刷新"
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

    private fun clearLastConnection() {
        prefs.edit().apply {
            remove("last_host")
            remove("last_user")
            remove("last_pass")
            remove("last_share")
            remove("last_path")
        }.apply()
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
        if (_viewState.value != ViewState.FILES) return
        val path = _currentPath.value ?: ""
        SmbManager.clearCacheForPath(path)
        loadFiles(path, useCache = false)
    }

    private fun applyFilterAndSort() {
        val allFiles = _files.value ?: return
        _filteredFiles.value = FileModel.filterAndSort(allFiles, currentSearchQuery, currentSortMode)
    }

    private fun updateBreadcrumbs(path: String, share: String?) {
        val crumbs = mutableListOf<BreadcrumbItem>()
        crumbs.add(BreadcrumbItem("局域网 SMB", "", null))
        
        if (share != null) {
            crumbs.add(BreadcrumbItem(share, "", share))
            if (path.isNotEmpty()) {
                val segments = path.split('\\')
                var currentAccumulatedPath = ""
                for (segment in segments) {
                    if (segment.isEmpty()) continue
                    currentAccumulatedPath = if (currentAccumulatedPath.isEmpty()) segment else "$currentAccumulatedPath\\$segment"
                    crumbs.add(BreadcrumbItem(segment, currentAccumulatedPath, share))
                }
            }
        }
        _breadcrumbs.value = crumbs
    }

    fun navigateUp(): Boolean {
        when (_viewState.value) {
            ViewState.SERVERS -> return false
            ViewState.SHARES -> {
                navigateToServers()
                return true
            }
            ViewState.FILES -> {
                val current = _currentPath.value ?: ""
                if (current.isEmpty()) {
                    connectJob?.cancel()
                    connectJob = null
                    _viewState.value = ViewState.SHARES
                    _currentShare.value = null
                    loadShares()
                    return true
                }
                val lastBackslash = current.lastIndexOf('\\')
                val parent = if (lastBackslash == -1) "" else current.substring(0, lastBackslash)
                loadFiles(parent)
                return true
            }
            else -> return false
        }
    }

    fun navigateToServers() {
        beginNavigation()
        _loading.value = false
        _viewState.value = ViewState.SERVERS
        _connected.value = false
        _currentShare.value = null
        _currentServer.value = null
        _currentPath.value = ""
        _files.value = emptyList()
        applyFilterAndSort()
        updateBreadcrumbs("", null)
        clearLastConnection()
    }
    
    fun getParentPath(): String? {
        val current = _currentPath.value ?: return null
        if (current.isEmpty()) return null
        val lastBackslash = current.lastIndexOf('\\')
        return if (lastBackslash == -1) "" else current.substring(0, lastBackslash)
    }

    override fun onCleared() {
        super.onCleared()
        val application = getApplication<Application>()
        if (application is WXApplication) {
            val epoch = SmbManager.connectionEpoch()
            application.applicationScope.launch {
                SmbManager.disconnectIfUnchanged(epoch)
            }
        } else {
            Log.w(TAG, "Cannot disconnect SMB asynchronously with unexpected Application type")
        }
    }

    companion object {
        private const val TAG = "SmbViewModel"
    }
}
