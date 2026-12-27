package dev.weixiao.wxfilemanager.utils

import android.util.Log
import android.util.LruCache
import android.webkit.MimeTypeMap
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import dev.weixiao.wxfilemanager.model.FileModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.InputStream
import java.util.EnumSet
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

object SmbManager {
    private const val TAG = "SmbManager"
    private const val SHARE_TYPE_MASK = 0xFF
    private const val STYPE_DISKTREE = 0

    /** 目录缓存最大条目数，防止长时间浏览造成内存膨胀 */
    private const val DIRECTORY_CACHE_MAX_ENTRIES = 64

    private var client: SMBClient = SMBClient()
    @Volatile private var connection: Connection? = null
    @Volatile private var session: Session? = null
    @Volatile private var diskShare: DiskShare? = null

    @Volatile private var lastHost: String? = null
    @Volatile private var lastUser: String? = null
    @Volatile private var lastPass: String? = null
    @Volatile private var lastShare: String? = null

    @Volatile private var lastConnectionTime: Long = 0
    /** 每次通过公共 connect() 发起连接时递增，用于让旧的异步断开请求失效。 */
    @Volatile private var connectionGeneration: Long = 0
    private val connectionTimeout: Long = 60_000L

    /**
     * 所有连接状态迁移和共享访问都在这一把锁内完成：
     * 建立连接、切换共享、断线重连、目录列举、查找媒体附带文件以及打开文件句柄。
     * 只在锁内做连接/元数据操作，文件流和缩略图的字节读取仍在锁外并发执行。
     */
    private val connectionMutex = Mutex()

    /** LRU 目录缓存：超过 [DIRECTORY_CACHE_MAX_ENTRIES] 条会自动淘汰最久未访问的条目 */
    private val directoryCache = LruCache<String, CacheEntry>(DIRECTORY_CACHE_MAX_ENTRIES)
    private val cacheLock = Any()
    private val cacheExpiryTime: Long = 30_000L

    data class CacheEntry(
        val files: List<FileModel>,
        val timestamp: Long
    )

    fun clearCache() {
        synchronized(cacheLock) {
            directoryCache.evictAll()
        }
    }

    private fun getCacheKey(path: String): String {
        val share = lastShare ?: ""
        return "$share:$path"
    }

    fun clearCacheForPath(path: String) {
        synchronized(cacheLock) {
            directoryCache.remove(getCacheKey(path))
        }
    }

    /**
     * 只失效 path 本身及其子目录缓存，用于重命名/删除目录。
     * 其余目录缓存不受影响。
     */
    private fun clearCacheForPathTree(path: String) {
        synchronized(cacheLock) {
            val prefix = getCacheKey(path) + "\\"
            directoryCache.snapshot().keys
                .filter { it.startsWith(prefix) }
                .forEach { directoryCache.remove(it) }
            directoryCache.remove(getCacheKey(path))
        }
    }

    private fun parentSmbPath(path: String): String = path.substringBeforeLast('\\', "")

    /**
     * 轻量状态检查（无 IO 探测）。原先会在超时后用 list("") 主动探测，
     * 但该调用阻塞且可能挂起，已移至挂起函数 [probeConnection] 中处理。
     */
    fun isConnected(): Boolean {
        if (connection?.isConnected != true || session == null) return false
        return true
    }

    /**
     * 主动探测一次共享是否可读。只能在持有 [connectionMutex] 且处于 IO 线程时调用。
     */
    private suspend fun probeConnectionLocked(): Boolean = try {
        diskShare?.list("") != null
    } catch (e: Exception) {
        false
    }

    suspend fun checkAndReconnect(): Boolean = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            if (isConnected()) {
                if (System.currentTimeMillis() - lastConnectionTime <= connectionTimeout) {
                    return@withLock true
                }
                if (probeConnectionLocked()) {
                    lastConnectionTime = System.currentTimeMillis()
                    return@withLock true
                }
            }
            tryReconnectLocked()
        }
    }

    fun getConnectionInfo(): ConnectionInfo? {
        val host = lastHost ?: return null
        val user = lastUser ?: return null
        val pass = lastPass ?: return null
        val share = lastShare ?: return null
        return ConnectionInfo(host, user, pass, share)
    }

    /**
     * 当前（或最近一次）连接是否属于指定服务器。
     * 用于编辑/删除已保存服务器时判断是否需要断开并清理连接状态。
     */
    fun isConnectionFor(host: String, user: String): Boolean =
        lastHost?.equals(host, ignoreCase = true) == true &&
            lastUser?.equals(user, ignoreCase = true) == true

    /**
     * 构造 VLC 使用的 smb:// URI。VLC 自带 SMB 模块，与 smbj 无关。
     * 传入的 [path] 应为共享内相对路径（可能使用反斜杠）。
     * 用户名、密码、共享名和路径都会分别进行 URL 编码；IPv6 主机地址会自动加方括号。
     */
    fun buildVlcSmbUri(path: String): android.net.Uri? {
        val info = getConnectionInfo() ?: return null
        val normalizedPath = path.replace('\\', '/').trim('/')
        val encodedPath = normalizedPath.split('/')
            .filter { it.isNotEmpty() }
            .joinToString("/") { android.net.Uri.encode(it) }
        val host = info.host.trim().let { host ->
            if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        }
        val authority = if (info.user.isEmpty() && info.pass.isEmpty()) {
            host
        } else {
            "${android.net.Uri.encode(info.user)}:${android.net.Uri.encode(info.pass)}@$host"
        }
        val encodedShare = android.net.Uri.encode(info.share.trim('/'))
        val uri = buildString {
            append("smb://").append(authority).append('/').append(encodedShare)
            if (encodedPath.isNotEmpty()) append('/').append(encodedPath)
        }
        return android.net.Uri.parse(uri)
    }

    data class ConnectionInfo(
        val host: String,
        val user: String,
        val pass: String,
        val share: String
    )

    /**
     * 用最近一次连接的凭据重建连接。只能在持有 [connectionMutex] 且处于 IO 线程时调用。
     */
    private suspend fun tryReconnectLocked(): Boolean {
        val host = lastHost ?: return false
        val user = lastUser ?: return false
        val pass = lastPass ?: return false
        val share = lastShare

        repeat(3) { attempt ->
            try {
                disconnectInternal()

                connection = client.connect(host)
                val auth = AuthenticationContext(user, pass.toCharArray(), "")
                session = connection?.authenticate(auth)

                if (share != null) {
                    diskShare = session?.connectShare(share) as? DiskShare
                }

                if (diskShare != null || share == null) {
                    lastConnectionTime = System.currentTimeMillis()
                    return true
                }
            } catch (e: Exception) {
                Log.w(TAG, "reconnect attempt #${attempt + 1} failed", e)
            }

            // 使用协作式 delay，避免阻塞 Dispatcher 线程
            delay(500L * (attempt + 1))
        }
        disconnectInternal()
        return false
    }

    suspend fun connect(host: String, user: String, pass: String, share: String? = null): Boolean = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            connectionGeneration++
            connectLocked(host, user, pass, share)
        }
    }

    private suspend fun connectLocked(
        host: String,
        user: String,
        pass: String,
        share: String?
    ): Boolean {
        try {
            if (isConnected() && lastHost == host && lastUser == user && lastPass == pass) {
                if (share != null && lastShare != share) {
                    return connectShareLocked(share)
                }
                lastConnectionTime = System.currentTimeMillis()
                return true
            }

            disconnectInternal()
            lastHost = host
            lastUser = user
            lastPass = pass
            lastShare = share

            connection = client.connect(host)
            val auth = AuthenticationContext(user, pass.toCharArray(), "")
            session = connection?.authenticate(auth)
            if (share != null) {
                diskShare = session?.connectShare(share) as? DiskShare
                if (diskShare == null) {
                    disconnectInternal()
                    return false
                }
            } else {
                diskShare = null
            }
            lastConnectionTime = System.currentTimeMillis()
            clearCache()
            return true
        } catch (e: Exception) {
            Log.w(TAG, "connect failed", e)
            disconnectInternal()
            return false
        }
    }

    /**
     * 返回当前是否可用；连接断开时会沿用最近一次凭据自动重连。只能在持有
     * [connectionMutex] 且处于 IO 线程时调用。
     */
    private suspend fun ensureConnectedLocked(): Boolean {
        if (isConnected()) return true
        return tryReconnectLocked()
    }

    suspend fun listShares(): List<String> = withContext(Dispatchers.IO) {
        connectionMutex.withLock { listSharesLocked() }
    }

    private suspend fun listSharesLocked(): List<String> {
        if (!ensureConnectedLocked()) return emptyList()
        val currentSession = session ?: return emptyList()
        return try {
            val transport = SMBTransportFactories.SRVSVC.getTransport(currentSession)
            val serverService = ServerService(transport)

            // SHARE_INFO_1 自带共享类型，可以直接过滤掉打印队列、设备、IPC$ 等非磁盘共享，
            // 不再逐个 connectShare/close。访问权限等用户选中共享时再验证。
            val names = try {
                serverService.shares1
                    .filter { it.type and SHARE_TYPE_MASK == STYPE_DISKTREE }
                    .map { it.netName }
            } catch (e: Exception) {
                Log.w(TAG, "listShares level 1 failed, falling back to level 0", e)
                serverService.shares0.map { it.netName }
            }
            names.filterNot { it.endsWith("$") }.distinct()
        } catch (e: Exception) {
            Log.w(TAG, "listShares failed", e)
            emptyList()
        }
    }

    suspend fun connectShare(share: String): Boolean = withContext(Dispatchers.IO) {
        connectionMutex.withLock { connectShareLocked(share) }
    }

    private suspend fun connectShareLocked(share: String): Boolean {
        if (!ensureConnectedLocked()) return false
        // 已连接到同一共享时直接返回，避免 close 重建导致并发操作失败
        if (diskShare != null && lastShare == share) return true
        val currentSession = session ?: return false
        val oldShare = diskShare
        diskShare = null
        try {
            oldShare?.close()
        } catch (e: Exception) {
            Log.w(TAG, "close previous share failed", e)
        }

        return try {
            val newShare = currentSession.connectShare(share) as? DiskShare ?: return false
            try {
                // 只在用户真正选中共享时验证根目录可读，避免列共享阶段对每个共享都发一轮请求。
                newShare.list("")
            } catch (e: Exception) {
                Log.w(TAG, "share is not readable: $share", e)
                try {
                    newShare.close()
                } catch (closeError: Exception) {
                    Log.w(TAG, "close unreadable share failed", closeError)
                }
                return false
            }
            diskShare = newShare
            lastShare = share
            clearCache()
            lastConnectionTime = System.currentTimeMillis()
            true
        } catch (e: Exception) {
            Log.w(TAG, "connectShare failed", e)
            false
        }
    }

    suspend fun listFiles(path: String, useCache: Boolean = true): List<FileModel> = withContext(Dispatchers.IO) {
        connectionMutex.withLock { listFilesLocked(path, useCache) }
    }

    private suspend fun listFilesLocked(path: String, useCache: Boolean): List<FileModel> {
        val cacheKey = getCacheKey(path)

        if (useCache) {
            synchronized(cacheLock) {
                val cached = directoryCache.get(cacheKey)
                if (cached != null && System.currentTimeMillis() - cached.timestamp < cacheExpiryTime) {
                    return cached.files
                }
            }
        }

        if (!ensureConnectedLocked()) return emptyList()

        var share = diskShare ?: return emptyList()

        return try {
            val fileList = try {
                share.list(path)
            } catch (e: Exception) {
                if (ensureConnectedLocked()) {
                    share = diskShare ?: return emptyList()
                    share.list(path)
                } else {
                    throw e
                }
            }

            val result = fileList.filter { it.fileName != "." && it.fileName != ".." }
                .map { fileInfo ->
                    val isDirectory = fileInfo.fileAttributes.and(0x10L) != 0L
                    val fullPath = if (path.isEmpty()) fileInfo.fileName else "$path\\${fileInfo.fileName}"
                    val extension = fileInfo.fileName.substringAfterLast('.', "").lowercase()
                    val mimeType = if (isDirectory) null else MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)

                    FileModel(
                        name = fileInfo.fileName,
                        path = fullPath,
                        isDirectory = isDirectory,
                        size = fileInfo.endOfFile,
                        lastModified = fileInfo.changeTime.toEpochMillis(),
                        mimeType = mimeType,
                        isSmb = true,
                        smbUrl = "smb://$fullPath"
                    )
                }
                .sortedWith(compareByDescending<FileModel> { it.isDirectory }.thenBy { it.name.lowercase() })

            synchronized(cacheLock) {
                directoryCache.put(cacheKey, CacheEntry(result, System.currentTimeMillis()))
            }

            result
        } catch (e: Exception) {
            Log.w(TAG, "listFiles failed for $path", e)
            emptyList()
        }
    }

    /** 搜索时跳过的系统噪声目录（大小写不敏感匹配） */
    private val SEARCH_SKIP_DIR_NAMES = setOf(
        "\$recycle.bin",
        "\$recycle-bin",
        "recycle.bin",
        "recycler",
        "system volume information",
        "\$winreagent",
        "\$sysreset",
        "config.msi",
        "found.000",
        ".ds_store",
        ".thumbnails",
        ".trash",
        ".trash-1000"
    )

    private fun shouldSkipDir(name: String): Boolean {
        val lower = name.lowercase()
        if (lower in SEARCH_SKIP_DIR_NAMES) return true
        // 以 .Trash- 开头的 Linux 回收站目录
        if (lower.startsWith(".trash-")) return true
        return false
    }

    /** 搜索结果上限，达到后停止遍历 */
    const val SEARCH_MAX_RESULTS = SearchLimits.MAX_RESULTS

    /** 目录并发遍历度 */
    private const val SEARCH_CONCURRENCY = 6

    /**
     * 流式增量搜索：每积累一定数量或每完成一个目录就发射一次已命中的结果。
     * 收集端可用 conflate/sample 节流刷新，避免频繁 submitList。
     *
     * 特性：
     *  - 增量 emit：首批结果 ~百毫秒级可见，不再"整棵树扫完才出"
     *  - 跳过系统噪声目录（$RECYCLE.BIN 等）
     *  - 有界并发（Semaphore）：缓存命中的目录并行遍历；共享上的 list 统一经过连接锁
     *  - 结果上限：命中 [SEARCH_MAX_RESULTS] 后停止，避免 UI 被压垮
     *  - 优先读取 [directoryCache] 中已缓存的目录，无需再走网络
     */
    fun searchRecursiveFlow(path: String, query: String): Flow<List<FileModel>> = channelFlow {
        val connected = withContext(Dispatchers.IO) {
            connectionMutex.withLock { ensureConnectedLocked() }
        }
        if (!connected) {
            send(emptyList())
            return@channelFlow
        }

        val results = mutableListOf<FileModel>()
        val resultsLock = Mutex()
        val reachedLimit = AtomicBoolean(false)
        val semaphore = Semaphore(SEARCH_CONCURRENCY)

        suspend fun tryEmitSnapshot() {
            val snapshot = resultsLock.withLock { results.toList() }
            send(snapshot)
        }

        // 使用 coroutineScope 让并发子任务共享结构化并发；任一失败/取消都会向上传播
        coroutineScope {
            suspend fun doSearch(currentPath: String) {
                if (reachedLimit.get()) return
                coroutineContext.ensureActive()

                val list = try {
                    semaphore.withPermit {
                        // 优先复用已缓存的目录（若在缓存有效期内）
                        val cacheKey = getCacheKey(currentPath)
                        val cached = synchronized(cacheLock) {
                            directoryCache.get(cacheKey)?.takeIf {
                                System.currentTimeMillis() - it.timestamp < cacheExpiryTime
                            }
                        }
                        if (cached != null) {
                            // 缓存里的 FileModel 已经解析好，直接过滤匹配即可
                            null to cached.files
                        } else {
                            val raw = withContext(Dispatchers.IO) {
                                connectionMutex.withLock {
                                    if (!ensureConnectedLocked()) {
                                        throw IllegalStateException("SMB connection unavailable")
                                    }
                                    diskShare?.list(currentPath)
                                        ?.filter { it.fileName != "." && it.fileName != ".." }
                                        ?: throw IllegalStateException("SMB share unavailable")
                                }
                            }
                            raw to null
                        }
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    // 权限受限等，跳过
                    return
                }

                val (rawList, cachedFiles) = list
                val childDirs = mutableListOf<String>()
                var hitInThisDir = false

                if (cachedFiles != null) {
                    // 走缓存分支
                    for (f in cachedFiles) {
                        if (reachedLimit.get()) return
                        coroutineContext.ensureActive()
                        if (f.isDirectory && shouldSkipDir(f.name)) continue

                        if (f.name.contains(query, ignoreCase = true)) {
                            val added = resultsLock.withLock {
                                if (results.size >= SEARCH_MAX_RESULTS) {
                                    reachedLimit.set(true)
                                    false
                                } else {
                                    results.add(f)
                                    true
                                }
                            }
                            if (added) hitInThisDir = true else return
                        }
                        if (f.isDirectory) childDirs.add(f.path)
                    }
                } else {
                    // 走原始 FileIdBothDirectoryInformation 分支
                    for (fileInfo in rawList!!) {
                        if (reachedLimit.get()) return
                        coroutineContext.ensureActive()
                        val isDirectory = fileInfo.fileAttributes.and(0x10L) != 0L
                        val fileName = fileInfo.fileName

                        if (isDirectory && shouldSkipDir(fileName)) continue

                        val fullPath = if (currentPath.isEmpty()) fileName else "$currentPath\\$fileName"

                        if (fileName.contains(query, ignoreCase = true)) {
                            val extension = fileName.substringAfterLast('.', "").lowercase()
                            val mimeType = if (isDirectory) null
                                else MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                            val model = FileModel(
                                name = fileName,
                                path = fullPath,
                                isDirectory = isDirectory,
                                size = fileInfo.endOfFile,
                                lastModified = fileInfo.changeTime.toEpochMillis(),
                                mimeType = mimeType,
                                isSmb = true,
                                smbUrl = "smb://$fullPath"
                            )
                            val added = resultsLock.withLock {
                                if (results.size >= SEARCH_MAX_RESULTS) {
                                    reachedLimit.set(true)
                                    false
                                } else {
                                    results.add(model)
                                    true
                                }
                            }
                            if (added) hitInThisDir = true else return
                        }

                        if (isDirectory) childDirs.add(fullPath)
                    }
                }

                if (hitInThisDir) tryEmitSnapshot()

                // 并发下探子目录
                val jobs = childDirs.map { child ->
                    launch { doSearch(child) }
                }
                jobs.forEach { it.join() }
            }

            doSearch(path)
        }

        // 最终快照，保证收集端至少能拿到完整结果一次
        tryEmitSnapshot()
    }

    /**
     * 兼容旧调用方的一次性搜索。内部收集流式版本并返回最终列表。
     */
    suspend fun searchRecursive(path: String, query: String): List<FileModel> {
        var last: List<FileModel> = emptyList()
        searchRecursiveFlow(path, query).collect { last = it }
        return last
    }

    /**
     * smbj 的 FileInputStream.close() 只会关闭流，不会关闭底层的 File，
     * 因此包装一层，调用方关闭输入流时同时释放服务器端文件句柄。
     */
    private class SmbInputStream(
        input: InputStream,
        private val file: File
    ) : FilterInputStream(input) {
        private var closed = false

        override fun close() {
            if (closed) return
            closed = true
            try {
                super.close()
            } finally {
                file.close()
            }
        }
    }

    suspend fun getInputStream(path: String): InputStream? = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            if (!ensureConnectedLocked()) return@withLock null
            try {
                val file = openFileLocked(path) ?: return@withLock null
                val stream = try {
                    file.inputStream
                } catch (e: Exception) {
                    try {
                        file.close()
                    } catch (_: Exception) {
                        // Preserve the original open failure below.
                    }
                    throw e
                }
                SmbInputStream(stream, file)
            } catch (e: Exception) {
                Log.w(TAG, "getInputStream failed for $path", e)
                null
            }
        }
    }

    suspend fun findSubtitles(videoPath: String): List<FileModel> = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            if (!ensureConnectedLocked()) return@withLock emptyList()
            val share = diskShare ?: return@withLock emptyList()
            try {
                val parentPath = videoPath.substringBeforeLast('\\', "")
                val videoBaseName = videoPath.substringAfterLast('\\').substringBeforeLast('.')

                // 列出目录内所有字幕，按与视频名的相关度排序。
                // 不再要求“字幕名必须以完整视频名开头”，避免
                // Show.S01E01.1080p.mkv 找不到 Show.S01E01.chs.srt 这类常见命名。
                share.list(parentPath)
                    .filter { fileInfo ->
                        fileInfo.fileName.substringAfterLast('.', "").lowercase() in MediaSidecar.SUBTITLE_EXTENSIONS
                    }
                    .map { fileInfo ->
                        val fullPath = if (parentPath.isEmpty()) fileInfo.fileName else "$parentPath\\${fileInfo.fileName}"
                        FileModel(
                            name = fileInfo.fileName,
                            path = fullPath,
                            isDirectory = false,
                            size = fileInfo.endOfFile,
                            lastModified = fileInfo.changeTime.toEpochMillis(),
                            mimeType = "application/x-subrip",
                            isSmb = true
                        )
                    }
                    .sortedWith(
                        compareByDescending<FileModel> {
                            MediaSidecar.relevance(videoBaseName, it.name.substringBeforeLast('.'))
                        }.thenBy { it.name.lowercase() }
                    )
            } catch (e: Exception) {
                Log.w(TAG, "findSubtitles failed", e)
                emptyList()
            }
        }
    }

    suspend fun findAudioTracks(videoPath: String): List<FileModel> = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            if (!ensureConnectedLocked()) return@withLock emptyList()
            val share = diskShare ?: return@withLock emptyList()
            try {
                val parentPath = videoPath.substringBeforeLast('\\', "")
                val videoBaseName = videoPath.substringAfterLast('\\').substringBeforeLast('.')

                share.list(parentPath)
                    .filter { fileInfo ->
                        fileInfo.fileName.substringAfterLast('.', "").lowercase() in MediaSidecar.AUDIO_TRACK_EXTENSIONS
                    }
                    .map { fileInfo ->
                        val fullPath = if (parentPath.isEmpty()) fileInfo.fileName else "$parentPath\\${fileInfo.fileName}"
                        FileModel(
                            name = fileInfo.fileName,
                            path = fullPath,
                            isDirectory = false,
                            size = fileInfo.endOfFile,
                            lastModified = fileInfo.changeTime.toEpochMillis(),
                            mimeType = "audio/*",
                            isSmb = true
                        )
                    }
                    .sortedWith(
                        compareByDescending<FileModel> {
                            MediaSidecar.relevance(videoBaseName, it.name.substringBeforeLast('.'))
                        }.thenBy { it.name.lowercase() }
                    )
            } catch (e: Exception) {
                Log.w(TAG, "findAudioTracks failed", e)
                emptyList()
            }
        }
    }

    /**
     * 打开文件句柄。连接锁只保护建立句柄的过程；返回后的读取由调用方并发执行。
     */
    suspend fun openFile(path: String): File? = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            if (!ensureConnectedLocked()) return@withLock null
            openFileLocked(path)
        }
    }

    private fun openFileLocked(path: String): File? {
        val share = diskShare ?: return null
        return try {
            share.openFile(
                path,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_RANDOM_ACCESS)
            )
        } catch (e: Exception) {
            Log.w(TAG, "openFile failed for $path", e)
            null
        }
    }

    data class FileMetadata(val size: Long, val lastModified: Long)

    /**
     * 读取单个文件的元数据（用于补全 SMB 列表里大小为 0 的条目）。
     */
    suspend fun getFileMetadata(path: String): FileMetadata? = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            if (!ensureConnectedLocked()) return@withLock null
            try {
                val info = diskShare?.getFileInformation(path) ?: return@withLock null
                FileMetadata(
                    size = info.standardInformation.endOfFile,
                    lastModified = info.basicInformation.changeTime.toEpochMillis()
                )
            } catch (e: Exception) {
                Log.w(TAG, "getFileMetadata failed for $path", e)
                null
            }
        }
    }

    suspend fun createDirectory(path: String): Boolean = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            if (!ensureConnectedLocked()) return@withLock false
            val share = diskShare ?: return@withLock false
            try {
                if (share.fileExists(path) || share.folderExists(path)) return@withLock false
                share.mkdir(path)
                clearCacheForPath(parentSmbPath(path))
                true
            } catch (e: Exception) {
                Log.w(TAG, "createDirectory failed for $path", e)
                false
            }
        }
    }

    suspend fun rename(path: String, newPath: String, isDirectory: Boolean): Boolean = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            if (!ensureConnectedLocked()) return@withLock false
            val share = diskShare ?: return@withLock false
            try {
                if (share.fileExists(newPath) || share.folderExists(newPath)) return@withLock false
                val options = EnumSet.of(
                    if (isDirectory) SMB2CreateOptions.FILE_DIRECTORY_FILE
                    else SMB2CreateOptions.FILE_NON_DIRECTORY_FILE,
                    SMB2CreateOptions.FILE_OPEN_REPARSE_POINT
                )
                val entry = share.open(
                    path,
                    EnumSet.of(AccessMask.DELETE),
                    null,
                    EnumSet.of(
                        SMB2ShareAccess.FILE_SHARE_READ,
                        SMB2ShareAccess.FILE_SHARE_WRITE,
                        SMB2ShareAccess.FILE_SHARE_DELETE
                    ),
                    SMB2CreateDisposition.FILE_OPEN,
                    options
                )
                try {
                    entry.rename(newPath, false)
                    clearCacheForPath(parentSmbPath(path))
                    clearCacheForPath(parentSmbPath(newPath))
                    if (isDirectory) {
                        clearCacheForPathTree(path)
                        clearCacheForPathTree(newPath)
                    }
                    true
                } finally {
                    try {
                        entry.close()
                    } catch (e: Exception) {
                        Log.w(TAG, "close rename handle failed", e)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "rename failed from $path to $newPath", e)
                false
            }
        }
    }

    suspend fun delete(path: String, isDirectory: Boolean): Boolean = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            if (!ensureConnectedLocked()) return@withLock false
            val share = diskShare ?: return@withLock false
            try {
                if (isDirectory) {
                    share.rmdir(path, true)
                } else {
                    share.rm(path)
                }
                clearCacheForPath(parentSmbPath(path))
                if (isDirectory) {
                    clearCacheForPathTree(path)
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "delete failed for $path", e)
                false
            }
        }
    }

    fun connectionEpoch(): Long = connectionGeneration

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        connectionMutex.withLock { disconnectInternal() }
    }

    /**
     * 异步断开用：只断开调用时还属于同一连接代次的连接。
     * 如果期间已有新的 connect() 发起，延迟执行的旧断开请求不会误杀新连接。
     */
    suspend fun disconnectIfUnchanged(epoch: Long) = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            if (epoch == connectionGeneration) disconnectInternal()
        }
    }

    private suspend fun disconnectInternal() {
        try {
            diskShare?.close()
        } catch (e: Exception) {
            Log.w(TAG, "close diskShare failed", e)
        }
        try {
            session?.close()
        } catch (e: Exception) {
            Log.w(TAG, "close session failed", e)
        }
        try {
            connection?.close()
        } catch (e: Exception) {
            Log.w(TAG, "close connection failed", e)
        }
        diskShare = null
        session = null
        connection = null

        // 关闭并重建 SMBClient，释放其内部线程池/连接池等资源；
        // 重建是为了避免上次握手残留状态影响下一次连接。
        try {
            client.close()
        } catch (e: Exception) {
            Log.w(TAG, "close client failed", e)
        }
        client = SMBClient()
    }
}
