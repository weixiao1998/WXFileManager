package dev.weixiao.wxfilemanager.model

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

@Parcelize
data class FileModel(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    val mimeType: String? = null,
    val isSmb: Boolean = false,
    val smbUrl: String? = null,
    val itemType: ItemType = ItemType.FILE
) : Parcelable {

    enum class ItemType {
        FILE, SERVER, SHARE, ADD_BUTTON
    }

    enum class SortMode {
        NAME_ASC, NAME_DESC, DATE_ASC, DATE_DESC, SIZE_ASC, SIZE_DESC
    }

    enum class ViewMode {
        LIST_SMALL, LIST_MEDIUM, LIST_LARGE,
        GRID_SMALL, GRID_MEDIUM, GRID_LARGE
    }

    val isImage: Boolean
        get() = !isDirectory && mimeType?.startsWith("image/") == true

    val isVideo: Boolean
        get() {
            if (isDirectory) return false
            if (mimeType?.startsWith("video/") == true) return true
            val extension = name.substringAfterLast('.', "").lowercase()
            return extension in VIDEO_EXTENSIONS
        }

    val isText: Boolean
        get() {
            if (isDirectory) return false
            if (mimeType?.startsWith("text/") == true) return true
            if (mimeType != null && mimeType in TEXT_MIME_WHITELIST) return true
            val extension = name.substringAfterLast('.', "").lowercase()
            if (extension.isEmpty()) {
                val lowerName = name.lowercase()
                return lowerName in NO_EXT_TEXT_FILES
            }
            return extension in TEXT_EXTENSIONS
        }

    val isAudio: Boolean
        get() {
            if (isDirectory) return false
            if (mimeType?.startsWith("audio/") == true) return true
            val extension = name.substringAfterLast('.', "").lowercase()
            return extension in AUDIO_EXTENSIONS
        }

    val isArchive: Boolean
        get() {
            if (isDirectory) return false
            return name.substringAfterLast('.', "").lowercase() in ARCHIVE_EXTENSIONS
        }

    val isApk: Boolean
        get() {
            if (isDirectory) return false
            if (mimeType == "application/vnd.android.package-archive") return true
            return name.substringAfterLast('.', "").lowercase() == "apk"
        }

    companion object {
        fun filterAndSort(files: List<FileModel>, query: String, sortMode: SortMode): List<FileModel> {
            val filtered = if (query.isEmpty()) {
                files
            } else {
                files.filter { it.name.contains(query, ignoreCase = true) }
            }
            return when (sortMode) {
                SortMode.NAME_ASC -> filtered.sortedWith(compareByDescending<FileModel> { it.isDirectory }.thenBy { it.name.lowercase() })
                SortMode.NAME_DESC -> filtered.sortedWith(compareByDescending<FileModel> { it.isDirectory }.thenByDescending { it.name.lowercase() })
                SortMode.DATE_ASC -> filtered.sortedWith(compareByDescending<FileModel> { it.isDirectory }.thenBy { it.lastModified })
                SortMode.DATE_DESC -> filtered.sortedWith(compareByDescending<FileModel> { it.isDirectory }.thenByDescending { it.lastModified })
                SortMode.SIZE_ASC -> filtered.sortedWith(compareByDescending<FileModel> { it.isDirectory }.thenBy { it.size })
                SortMode.SIZE_DESC -> filtered.sortedWith(compareByDescending<FileModel> { it.isDirectory }.thenByDescending { it.size })
            }
        }

        private val TEXT_EXTENSIONS = setOf(
            "txt", "log", "md", "markdown", "rst",
            "json", "xml", "yml", "yaml", "toml", "ini", "conf", "properties", "csv", "tsv",
            "html", "htm", "css", "scss", "less", "js", "jsx", "ts", "tsx", "vue",
            "kt", "kts", "java", "py", "rb", "go", "rs", "swift", "dart", "groovy",
            "c", "cpp", "cc", "cxx", "h", "hpp", "m", "mm",
            "sh", "bash", "zsh", "bat", "cmd", "ps1",
            "sql", "gradle", "pro", "gitignore", "gitattributes", "env",
            "srt", "vtt", "ass", "lrc"
        )
        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "mov", "wmv", "flv", "3gp", "ts",
            "webm", "m4v", "rmvb", "rm", "avi"
        )
        private val TEXT_MIME_WHITELIST = setOf(
            "application/json", "application/xml", "application/javascript",
            "application/x-sh", "application/x-yaml", "application/x-properties",
            "application/x-shellscript", "application/sql"
        )
        private val NO_EXT_TEXT_FILES = setOf(
            "readme", "license", "makefile", "dockerfile", "changelog", "authors", "notice"
        )
        private val AUDIO_EXTENSIONS = setOf(
            "mp3", "flac", "wav", "aac", "ogg", "m4a", "opus", "wma", "ape", "mid", "midi", "aiff", "amr", "mka"
        )
        private val ARCHIVE_EXTENSIONS = setOf(
            "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz"
        )
    }
}
