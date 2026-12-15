package dev.weixiao.wxfilemanager.ui.viewer

import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.content.res.Configuration
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import dev.weixiao.wxfilemanager.R
import dev.weixiao.wxfilemanager.adapter.FileAdapter
import dev.weixiao.wxfilemanager.databinding.ActivitySearchBinding
import dev.weixiao.wxfilemanager.model.FileModel
import dev.weixiao.wxfilemanager.utils.SafManager
import dev.weixiao.wxfilemanager.utils.SmbManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SearchActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySearchBinding
    private lateinit var adapter: FileAdapter

    /** 搜索关键字状态流，按键变更直接写入此流，由下游 debounce + flatMapLatest 处理 */
    private val queryFlow = MutableStateFlow("")

    private var rootPath: String = ""
    private var isSmb: Boolean = false
    private var smbShare: String? = null

    /** 是否已在当前关键字下弹过"达到上限"提示，避免重复 Toast */
    private var limitToastShown: Boolean = false

    private data class SearchSnapshot(
        val query: String,
        val results: List<FileModel>
    )

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdgeInsets()

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_back)
        supportActionBar?.setDisplayShowTitleEnabled(false)

        rootPath = intent.getStringExtra("path") ?: ""
        isSmb = intent.getBooleanExtra("isSmb", false)
        smbShare = intent.getStringExtra("smb_share")

        adapter = FileAdapter { file ->
            handleFileClick(file)
        }

        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter

        binding.searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                queryFlow.value = query.orEmpty()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                queryFlow.value = newText.orEmpty()
                return true
            }
        })

        binding.searchView.requestFocus()

        // 通过 flatMapLatest 保证每次新关键字都会取消上一次未完成的搜索任务。
        // 不能用 sample 节流：它不会在 flow 完成时补发最后一个值，
        // 本地搜索这种只发射一次的流会因此完全看不到结果。
        // conflate 只丢弃中间值，最终结果一定会送达。
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                queryFlow
                    .debounce(300)
                    .distinctUntilChanged()
                    .flatMapLatest { query ->
                        // 每次关键字切换重置"已提示上限"标记
                        limitToastShown = false
                        val trimmedQuery = query.trim()
                        if (trimmedQuery.isEmpty()) {
                            flowOf(SearchSnapshot("", emptyList()))
                        } else {
                            searchAsFlow(rootPath, trimmedQuery, isSmb)
                                .flowOn(Dispatchers.IO)
                                .onStart { showLoading(true) }
                                .conflate()
                                .catch { emit(emptyList()) }
                                .map { results -> SearchSnapshot(trimmedQuery, results) }
                        }
                    }
                    .collect { snapshot ->
                        adapter.submitList(snapshot.results)
                        showLoading(false)
                        binding.emptyText.visibility =
                            if (snapshot.query.isNotEmpty() && snapshot.results.isEmpty()) {
                                View.VISIBLE
                            } else {
                                View.GONE
                            }
                        // 命中数达到上限时提示一次（同一次搜索内只提示一次）
                        if (isSmb && !limitToastShown &&
                            snapshot.results.size >= SmbManager.SEARCH_MAX_RESULTS
                        ) {
                            limitToastShown = true
                            android.widget.Toast.makeText(
                                this@SearchActivity,
                                "结果超过 ${SmbManager.SEARCH_MAX_RESULTS} 条，已停止搜索，请细化关键字",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                    }
            }
        }
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.appBar.updatePadding(top = safe.top)
            view.updatePadding(
                left = safe.left,
                right = safe.right,
                bottom = maxOf(safe.bottom, ime.bottom)
            )
            insets
        }

        val lightNavigationIcons =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) !=
                Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = lightNavigationIcons
            isAppearanceLightNavigationBars = lightNavigationIcons
        }
    }

    private fun showLoading(loading: Boolean) {
        binding.progressBar.visibility = if (loading) View.VISIBLE else View.GONE
        if (loading) {
            binding.emptyText.visibility = View.GONE
        }
    }

    /**
     * 把搜索调用包装成 Flow，便于配合 flatMapLatest 实现自动取消。
     * SMB 分支使用 [SmbManager.searchRecursiveFlow] 的增量结果，边搜边刷新。
     * 本地/SAF 分支保持一次性 emit（本地遍历本身很快）。
     */
    private fun searchAsFlow(path: String, query: String, isSmb: Boolean) = flow {
        if (isSmb) {
            SmbManager.searchRecursiveFlow(path, query).collect { emit(it) }
        } else {
            val results = if (SafManager.isRestrictedPath(path)) {
                SafManager.searchRecursive(this@SearchActivity, path, query)
            } else {
                searchLocalRecursive(File(path), query)
            }
            emit(results)
        }
    }

    /**
     * 本地文件递归搜索。每访问一个文件前检查协程是否仍 active，
     * 若已被 flatMapLatest 取消则立即退出，避免无谓 IO。
     */
    private suspend fun searchLocalRecursive(dir: File, query: String): List<FileModel> = coroutineScope {
        val results = mutableListOf<FileModel>()
        for (file in dir.walkTopDown()) {
            ensureActive()
            if (file.name.contains(query, ignoreCase = true) && file.absolutePath != dir.absolutePath) {
                val isDirectory = file.isDirectory
                val extension = file.extension.lowercase()
                val mimeType = if (isDirectory) null else {
                    android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                }
                results.add(
                    FileModel(
                        name = file.name,
                        path = file.absolutePath,
                        isDirectory = isDirectory,
                        size = if (isDirectory) 0 else file.length(),
                        lastModified = file.lastModified(),
                        mimeType = mimeType,
                        isSmb = false
                    )
                )
            }
        }
        results
    }

    private fun handleFileClick(file: FileModel) {
        if (file.isDirectory) {
            val intent = android.content.Intent(this, dev.weixiao.wxfilemanager.MainActivity::class.java).apply {
                flags = android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("navigate_path", file.path)
                putExtra("is_smb", file.isSmb)
                if (file.isSmb) {
                    (smbShare ?: SmbManager.getConnectionInfo()?.share)?.let {
                        putExtra("smb_share", it)
                    }
                }
            }
            startActivity(intent)
            finish()
            return
        }

        if (file.isImage) {
            val imageList = adapter.currentList.filter { it.isImage }
            val position = imageList.indexOfFirst { it.path == file.path }.coerceAtLeast(0)

            val intent = android.content.Intent(this, ImageViewerActivity::class.java).apply {
                putParcelableArrayListExtra("imageList", ArrayList(imageList))
                putExtra("position", position)
            }
            startActivity(intent)
        } else if (file.isVideo) {
            val intent = android.content.Intent(this, VlcVideoPlayerActivity::class.java).apply {
                putExtra("name", file.name)
                putExtra("path", file.path)
                putExtra("isSmb", file.isSmb)
            }
            startActivity(intent)
        } else if (file.isText) {
            val intent = android.content.Intent(this, TextViewerActivity::class.java).apply {
                putExtra("name", file.name)
                putExtra("path", file.path)
                putExtra("isSmb", file.isSmb)
                putExtra("size", file.size)
            }
            startActivity(intent)
        } else if (file.isSmb) {
            showSmbFileOpenDialog(file)
        } else {
            dev.weixiao.wxfilemanager.utils.FileOpener.openWithExternalApp(this, file)
        }
    }

    private fun showSmbFileOpenDialog(file: FileModel) {
        val sizeStr = android.text.format.Formatter.formatFileSize(this, file.size)
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(file.name)
            .setMessage("此文件类型暂不支持内置打开（大小: $sizeStr）\n是否下载到本地后用其他应用打开？")
            .setPositiveButton("下载并打开") { _, _ ->
                downloadAndOpenSmbFile(file)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun downloadAndOpenSmbFile(file: FileModel) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                dev.weixiao.wxfilemanager.utils.FileOpener.downloadSmbFile(this@SearchActivity, file)
            }
            binding.progressBar.visibility = View.GONE
            when (result) {
                is dev.weixiao.wxfilemanager.utils.FileOpener.DownloadResult.Success -> {
                    dev.weixiao.wxfilemanager.utils.FileOpener.openCachedFileWithExternalApp(
                        this@SearchActivity, result.file, file.mimeType
                    )
                }
                is dev.weixiao.wxfilemanager.utils.FileOpener.DownloadResult.InsufficientSpace -> {
                    val needStr = android.text.format.Formatter.formatFileSize(this@SearchActivity, result.required)
                    val haveStr = android.text.format.Formatter.formatFileSize(this@SearchActivity, result.available)
                    android.widget.Toast.makeText(
                        this@SearchActivity,
                        "缓存空间不足（需要 $needStr，剩余 $haveStr），请清理后重试",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
                is dev.weixiao.wxfilemanager.utils.FileOpener.DownloadResult.Failure -> {
                    android.widget.Toast.makeText(
                        this@SearchActivity, "下载失败，请检查网络连接", android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }
}
