package dev.weixiao.wxfilemanager.ui.smb

import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.weixiao.wxfilemanager.R
import dev.weixiao.wxfilemanager.databinding.DialogSmbConnectBinding
import dev.weixiao.wxfilemanager.model.FileModel
import dev.weixiao.wxfilemanager.model.SmbServer
import dev.weixiao.wxfilemanager.ui.BaseFileListFragment
import dev.weixiao.wxfilemanager.utils.FileOpener
import dev.weixiao.wxfilemanager.utils.SavedServers
import dev.weixiao.wxfilemanager.utils.SmbManager
import dev.weixiao.wxfilemanager.viewmodel.FileListViewModel
import dev.weixiao.wxfilemanager.viewmodel.MainViewModel
import dev.weixiao.wxfilemanager.viewmodel.SmbViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SmbFragment : BaseFileListFragment() {

    private val viewModel: SmbViewModel by viewModels()
    override val mainViewModel: MainViewModel by activityViewModels()
    override val fileListViewModel: FileListViewModel get() = viewModel
    private var connectDialog: AlertDialog? = null
    private var isEditingServer = false
    private var unsupportedFileDialog: AlertDialog? = null

    override fun isSmb(): Boolean = true

    override fun getSearchShareName(): String? = viewModel.currentShare.value

    override fun getScrollPositionKey(): String? {
        return when (viewModel.viewState.value) {
            SmbViewModel.ViewState.SHARES -> "shares_${viewModel.currentServer.value?.host ?: ""}"
            SmbViewModel.ViewState.FILES -> viewModel.currentPath.value ?: ""
            else -> null
        }
    }

    override fun onItemClicked(file: FileModel) {
        when (viewModel.viewState.value) {
            SmbViewModel.ViewState.SERVERS -> {
                if (file.itemType == FileModel.ItemType.ADD_BUTTON) {
                    showConnectDialog()
                } else {
                    val server = viewModel.servers.value?.find { serverLabel(it) == file.name }
                    if (server != null) {
                        if (viewModel.shouldPromptForPassword(server)) {
                            showConnectDialog(server)
                        } else {
                            viewModel.connect(server)
                        }
                    }
                }
            }
            SmbViewModel.ViewState.SHARES -> {
                saveScrollPosition()
                viewModel.selectShare(file.name)
            }
            SmbViewModel.ViewState.FILES -> {
                if (file.isDirectory) {
                    saveScrollPosition()
                    viewModel.loadFiles(file.path)
                } else {
                    handleFileClick(file)
                }
            }
            else -> {}
        }
    }

    override fun openUnsupportedFile(file: FileModel) {
        val sizeStr = android.text.format.Formatter.formatFileSize(requireContext(), file.size)
        unsupportedFileDialog?.dismiss()
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(file.name)
            .setMessage("此文件类型暂不支持内置打开（大小: $sizeStr）\n是否下载到本地后用其他应用打开？")
            .setPositiveButton("下载并打开") { _, _ ->
                downloadAndOpenSmbFile(file)
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnDismissListener {
            if (unsupportedFileDialog === dialog) unsupportedFileDialog = null
        }
        unsupportedFileDialog = dialog
        dialog.show()
    }

    override fun navigateUp(): Boolean = viewModel.navigateUp()

    override fun onSwipeRefresh() {
        when (viewModel.viewState.value) {
            SmbViewModel.ViewState.FILES -> {
                SmbManager.clearCacheForPath(viewModel.currentPath.value ?: "")
                viewModel.loadFiles(viewModel.currentPath.value ?: "", useCache = false)
            }
            else -> {
                binding.swipeRefresh.isRefreshing = false
            }
        }
    }

    override fun setupObservers() {
        viewModel.filteredFiles.observe(viewLifecycleOwner) { files ->
            if (viewModel.viewState.value != SmbViewModel.ViewState.SERVERS) {
                submitFileList(files)
            }
        }

        viewModel.servers.observe(viewLifecycleOwner) { servers ->
            if (viewModel.viewState.value == SmbViewModel.ViewState.SERVERS) {
                showServers(servers)
            }
        }

        viewModel.viewState.observe(viewLifecycleOwner) { state ->
            updateNewFolderActionVisibility()
            when (state) {
                SmbViewModel.ViewState.SERVERS -> {
                    showServers(viewModel.servers.value ?: emptyList())
                }
                SmbViewModel.ViewState.SHARES -> {
                    adapter.submitList(viewModel.filteredFiles.value)
                    binding.emptyText.visibility = if (viewModel.filteredFiles.value?.isEmpty() == true) View.VISIBLE else View.GONE
                }
                SmbViewModel.ViewState.FILES -> {
                    adapter.submitList(viewModel.filteredFiles.value)
                    binding.emptyText.visibility = if (viewModel.filteredFiles.value?.isEmpty() == true) View.VISIBLE else View.GONE
                }
                else -> {}
            }
        }

        viewModel.errorMessage.observe(viewLifecycleOwner) { error ->
            if (error != null) {
                Toast.makeText(context, error, Toast.LENGTH_LONG).show()
            }
        }

        viewModel.connectSuccess.observe(viewLifecycleOwner) { success ->
            if (success && !isEditingServer) {
                connectDialog?.dismiss()
                connectDialog = null
            }
        }

        viewModel.breadcrumbs.observe(viewLifecycleOwner) { crumbs ->
            updateBreadcrumbUI(crumbs)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                mainViewModel.smbLocationRequest.collect { request ->
                    if (request != null) {
                        viewModel.openLocation(request.share, request.path)
                        mainViewModel.consumeSmbLocation()
                    }
                }
            }
        }
    }

    override fun isNewFolderActionAvailable(): Boolean =
        viewModel.viewState.value == SmbViewModel.ViewState.FILES

    override fun showFileActions(file: FileModel) {
        if (file.itemType != FileModel.ItemType.SERVER) {
            super.showFileActions(file)
            return
        }
        val server = viewModel.servers.value
            ?.firstOrNull { serverLabel(it) == file.name }
            ?: return
        showServerActions(server)
    }

    override fun onResume() {
        super.onResume()
        if (viewModel.viewState.value != SmbViewModel.ViewState.SERVERS) {
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                if (!SmbManager.checkAndReconnect()) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, "SMB连接已断开，请刷新", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun showServers(servers: List<SmbServer>) {
        val serverFiles = servers.map { server ->
            FileModel(
                name = "${server.user}@${server.host}",
                path = server.host,
                isDirectory = true,
                size = 0,
                lastModified = 0,
                isSmb = true,
                smbUrl = "smb://${server.host}",
                itemType = FileModel.ItemType.SERVER
            )
        }.toMutableList()

        serverFiles.add(0, FileModel(
            name = "+ 添加新服务器",
            path = "ADD_SERVER",
            isDirectory = false,
            size = 0,
            lastModified = 0,
            isSmb = true,
            itemType = FileModel.ItemType.ADD_BUTTON
        ))

        adapter.submitList(serverFiles)
        binding.emptyText.visibility = View.GONE
    }

    private fun updateBreadcrumbUI(crumbs: List<SmbViewModel.BreadcrumbItem>) {
        binding.breadcrumbContainer.removeAllViews()
        for (i in crumbs.indices) {
            val crumb = crumbs[i]
            val crumbBinding = dev.weixiao.wxfilemanager.databinding.ItemBreadcrumbBinding.inflate(layoutInflater, binding.breadcrumbContainer, false)
            crumbBinding.breadcrumbName.text = crumb.name
            crumbBinding.breadcrumbDivider.visibility = if (i == crumbs.size - 1) View.GONE else View.VISIBLE

            crumbBinding.root.setOnClickListener {
                saveScrollPosition()
                if (crumb.share == null) {
                    viewModel.navigateToServers()
                } else if (crumb.path.isEmpty()) {
                    viewModel.selectShare(crumb.share)
                } else {
                    viewModel.loadFiles(crumb.path)
                }
            }
            binding.breadcrumbContainer.addView(crumbBinding.root)
        }
        binding.breadcrumbScroll.post {
            binding.breadcrumbScroll.fullScroll(View.FOCUS_RIGHT)
        }
    }

    private fun showServerActions(server: SmbServer) {
        val actions = arrayOf(
            getString(R.string.smb_server_edit),
            getString(R.string.smb_server_delete)
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(serverLabel(server))
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> showConnectDialog(server, edit = true)
                    1 -> confirmDeleteServer(server)
                }
            }
            .show()
    }

    private fun confirmDeleteServer(server: SmbServer) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.smb_server_delete_title)
            .setMessage(getString(R.string.smb_server_delete_confirm, serverLabel(server)))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                val message = if (viewModel.deleteServer(server)) {
                    R.string.smb_server_deleted
                } else {
                    R.string.smb_server_delete_failed
                }
                Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun serverLabel(server: SmbServer): String = "${server.user}@${server.host}"

    private fun showConnectDialog(prefill: SmbServer? = null, edit: Boolean = false) {
        connectDialog?.dismiss()
        val dialogBinding = DialogSmbConnectBinding.inflate(layoutInflater)
        if (prefill != null) {
            dialogBinding.etHost.setText(prefill.host)
            dialogBinding.etUser.setText(prefill.user)
            dialogBinding.etPass.setText(prefill.pass)
        }
        if (edit && !viewModel.isPasswordStorageAvailable()) {
            dialogBinding.etPass.isEnabled = false
            dialogBinding.tilPass.helperText = getString(R.string.smb_password_not_saved)
        }
        if (!edit) {
            viewModel.resetConnectionEvent()
        }
        isEditingServer = edit
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (edit) getString(R.string.smb_server_edit_title) else "连接 SMB 服务器")
            .setView(dialogBinding.root)
            .setPositiveButton(if (edit) getString(R.string.action_save) else "连接", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialogBinding.tilHost.error = null
            dialogBinding.tilUser.error = null
            dialogBinding.tilPass.error = null
            dialogBinding.etHost.doAfterTextChanged { dialogBinding.tilHost.error = null }
            dialogBinding.etUser.doAfterTextChanged { dialogBinding.tilUser.error = null }
            dialogBinding.etPass.doAfterTextChanged { dialogBinding.tilPass.error = null }
            val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            button.setOnClickListener {
                val host = dialogBinding.etHost.text.toString().trim()
                val user = dialogBinding.etUser.text.toString().trim()
                val pass = dialogBinding.etPass.text.toString()

                if (host.isBlank()) {
                    dialogBinding.tilHost.error = getString(R.string.smb_host_required)
                    return@setOnClickListener
                }

                if (!edit) {
                    viewModel.connect(host, user, pass, null)
                    return@setOnClickListener
                }

                val original = prefill ?: return@setOnClickListener
                when (val result = viewModel.updateServer(original, host, user, pass)) {
                    is SavedServers.UpdateResult.Updated -> {
                        dialog.dismiss()
                        Toast.makeText(
                            requireContext(),
                            R.string.smb_server_updated,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    SavedServers.UpdateResult.Duplicate -> {
                        dialogBinding.tilUser.error =
                            getString(R.string.smb_server_duplicate)
                    }
                    SavedServers.UpdateResult.InvalidHost -> {
                        dialogBinding.tilHost.error = getString(R.string.smb_host_required)
                    }
                    SavedServers.UpdateResult.NotFound -> {
                        dialog.dismiss()
                        Toast.makeText(
                            requireContext(),
                            R.string.smb_server_missing,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            if (connectDialog === dialog) {
                connectDialog = null
                isEditingServer = false
            }
        }
        connectDialog = dialog
        dialog.show()
    }

    override fun onDestroyView() {
        connectDialog?.dismiss()
        connectDialog = null
        isEditingServer = false
        unsupportedFileDialog?.dismiss()
        unsupportedFileDialog = null
        super.onDestroyView()
    }

    private fun downloadAndOpenSmbFile(file: FileModel) {
        binding.loadingIndicator.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            val result = FileOpener.downloadSmbFile(requireContext(), file)
            binding.loadingIndicator.visibility = View.GONE
            when (result) {
                is FileOpener.DownloadResult.Success -> {
                    FileOpener.openCachedFileWithExternalApp(
                        requireContext(), result.file, file.mimeType
                    )
                }
                is FileOpener.DownloadResult.InsufficientSpace -> {
                    val ctx = requireContext()
                    val needStr = android.text.format.Formatter.formatFileSize(ctx, result.required)
                    val haveStr = android.text.format.Formatter.formatFileSize(ctx, result.available)
                    Toast.makeText(
                        ctx,
                        "缓存空间不足（需要 $needStr，剩余 $haveStr），请清理后重试",
                        Toast.LENGTH_LONG
                    ).show()
                }
                is FileOpener.DownloadResult.Failure -> {
                    Toast.makeText(context, "下载失败，请检查网络连接", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
