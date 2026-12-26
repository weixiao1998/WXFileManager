package dev.weixiao.wxfilemanager.utils

import android.content.Context
import android.content.Intent
import android.content.UriPermission
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import dev.weixiao.wxfilemanager.model.FileModel
import java.io.File

object SafManager {

    private const val PREFS_NAME = "saf_prefs"
    private const val KEY_DATA_URI = "uri_android_data"
    private const val KEY_OBB_URI = "uri_android_obb"

    private fun isDataPath(path: String): Boolean {
        val root = Environment.getExternalStorageDirectory().absolutePath
        return path.contains("$root/Android/data")
    }

    private fun getSavedUriString(context: Context, path: String): String? {
        val key = if (isDataPath(path)) KEY_DATA_URI else KEY_OBB_URI
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(key, null)
    }

    fun isRestrictedPath(path: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val root = Environment.getExternalStorageDirectory().absolutePath
        return path == "$root/Android/data" || path.startsWith("$root/Android/data/") ||
               path == "$root/Android/obb" || path.startsWith("$root/Android/obb/")
    }

    fun needsPermission(context: Context, path: String): Boolean {
        if (!isRestrictedPath(path)) return false
        val uriString = getSavedUriString(context, path)
        if (uriString == null) return true

        val uri = Uri.parse(uriString)
        return !hasUriPermission(context, uri)
    }

    private fun hasUriPermission(context: Context, uri: Uri): Boolean {
        return context.contentResolver.persistedUriPermissions.any { 
            it.uri == uri && it.isReadPermission
        }
    }

    fun getActionOpenDocumentTreeIntent(path: String): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val targetPath = if (isDataPath(path)) "Android%2Fdata" else "Android%2Fobb"
        
        // Android 14+ / Xiaomi HyperOS often block the "Android/data" directory directly.
        // 指向目标目录的 document URI 作为初始位置，部分新设备响应更好。
        val uri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3A$targetPath")
        
        return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            // Essential for Android 13/14+ to show the "Use this folder" button in some cases
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, uri)
            // Some devices need this to bypass the restriction screen
            putExtra("android.provider.extra.SHOW_ADVANCED", true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or 
                     Intent.FLAG_GRANT_WRITE_URI_PERMISSION or 
                     Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                     Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun saveUriPermission(context: Context, path: String, uri: Uri) {
        val key = if (isDataPath(path)) KEY_DATA_URI else KEY_OBB_URI
        
        context.contentResolver.takePersistableUriPermission(
            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(key, uri.toString())
            .apply()
    }

    fun listFiles(context: Context, path: String): List<FileModel> {
        val uriString = getSavedUriString(context, path) ?: return emptyList()

        val rootUri = Uri.parse(uriString)
        val documentFile = getTargetDocumentFile(context, rootUri, path) ?: return emptyList()

        return documentFile.listFiles().map { doc ->
            val isDirectory = doc.isDirectory
            val extension = doc.name?.substringAfterLast('.', "")?.lowercase() ?: ""
            val mimeType = if (isDirectory) null else MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            
            FileModel(
                name = doc.name ?: "",
                path = if (path.endsWith("/")) "$path${doc.name}" else "$path/${doc.name}",
                isDirectory = isDirectory,
                size = if (isDirectory) 0 else doc.length(),
                lastModified = doc.lastModified(),
                mimeType = mimeType,
                isSmb = false
            )
        }
    }

    private fun getTargetDocumentFile(context: Context, rootUri: Uri, path: String): DocumentFile? {
        val root = Environment.getExternalStorageDirectory().absolutePath
        val baseRestrictedPath = if (isDataPath(path)) "$root/Android/data" else "$root/Android/obb"
        
        var currentDoc = DocumentFile.fromTreeUri(context, rootUri) ?: return null
        
        if (path == baseRestrictedPath) return currentDoc
        
        val relativePath = path.substring(baseRestrictedPath.length).trimStart('/')
        if (relativePath.isEmpty()) return currentDoc
        
        val segments = relativePath.split('/')
        for (segment in segments) {
            if (segment.isEmpty()) continue
            currentDoc = currentDoc.findFile(segment) ?: return null
        }
        
        return currentDoc
    }

    /**
     * SAF 文档树递归搜索。达到 [limit] 后停止，并通过 [isActive] 响应调用方协程取消。
     */
    fun searchRecursive(
        context: Context,
        path: String,
        query: String,
        limit: Int = SearchLimits.MAX_RESULTS,
        isActive: () -> Boolean = { true }
    ): List<FileModel> {
        if (limit <= 0) return emptyList()
        val uriString = getSavedUriString(context, path) ?: return emptyList()

        val rootUri = Uri.parse(uriString)
        val startDoc = getTargetDocumentFile(context, rootUri, path) ?: return emptyList()
        
        val results = mutableListOf<FileModel>()
        
        fun doSearch(currentDoc: DocumentFile, currentPath: String): Boolean {
            if (!isActive()) return false
            for (doc in currentDoc.listFiles()) {
                if (!isActive()) return false
                val docName = doc.name ?: continue
                val isDirectory = doc.isDirectory
                val fullPath = if (currentPath.endsWith("/")) "$currentPath$docName" else "$currentPath/$docName"
                
                if (docName.contains(query, ignoreCase = true)) {
                    val extension = docName.substringAfterLast('.', "").lowercase()
                    val mimeType = if (isDirectory) null else MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                    
                    results.add(FileModel(
                        name = docName,
                        path = fullPath,
                        isDirectory = isDirectory,
                        size = if (isDirectory) 0 else doc.length(),
                        lastModified = doc.lastModified(),
                        mimeType = mimeType,
                        isSmb = false
                    ))
                    if (results.size >= limit) return false
                }
                
                if (isDirectory) {
                    if (!doSearch(doc, fullPath)) return false
                }
            }
            return true
        }
        
        doSearch(startDoc, path)
        return results
    }

    fun getFileUri(context: Context, path: String): Uri? {
        if (!isRestrictedPath(path)) return Uri.fromFile(File(path))

        val uriString = getSavedUriString(context, path) ?: return null
        val rootUri = Uri.parse(uriString)
        val doc = getTargetDocumentFile(context, rootUri, path)
        return doc?.uri
    }

    fun createDirectory(context: Context, parentPath: String, name: String): Boolean {
        val uriString = getSavedUriString(context, parentPath) ?: return false
        val parent = getTargetDocumentFile(context, Uri.parse(uriString), parentPath) ?: return false
        if (!parent.isDirectory || parent.findFile(name) != null) return false
        return parent.createDirectory(name) != null
    }

    fun rename(context: Context, path: String, newName: String): Boolean {
        val uriString = getSavedUriString(context, path) ?: return false
        val rootUri = Uri.parse(uriString)
        val target = getTargetDocumentFile(context, rootUri, path) ?: return false
        val parentPath = path.substringBeforeLast('/', "")
        if (parentPath != path && isRestrictedPath(parentPath)) {
            val parent = getTargetDocumentFile(context, rootUri, parentPath)
            if (parent?.findFile(newName) != null) return false
        }
        return target.renameTo(newName)
    }

    fun delete(context: Context, path: String): Boolean {
        val uriString = getSavedUriString(context, path) ?: return false
        val target = getTargetDocumentFile(context, Uri.parse(uriString), path) ?: return false
        return target.delete()
    }
}
