package dev.weixiao.wxfilemanager.utils

import android.content.Context
import android.util.Log
import dev.weixiao.wxfilemanager.R
import dev.weixiao.wxfilemanager.model.FileModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 本地 / SMB 文件管理操作：新建文件夹、重命名、删除。
 * 所有会读写存储的操作都在 IO 线程执行，调用方只需要处理 [Result]。
 */
object FileOperations {

    sealed class Result {
        data class Success(val message: String) : Result()
        data class Error(val message: String) : Result()
    }

    private const val TAG = "FileOperations"
    private const val MAX_NAME_LENGTH = 255

    /**
     * 校验新建或重命名时输入的名称。返回 null 表示合法，否则返回可直接显示的原因。
     */
    fun validateName(rawName: String, isSmb: Boolean): String? {
        val name = rawName.trim()
        if (name.isEmpty()) return "名称不能为空"
        if (name == "." || name == "..") return "名称无效"
        if (name.length > MAX_NAME_LENGTH) return "名称过长（最多 $MAX_NAME_LENGTH 个字符）"
        if (name.any { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }) {
            return "名称不能包含 /、\\ 或控制字符"
        }
        if (isSmb) {
            if (name.any { it in ":*?\"<>|" }) return "名称不能包含 : * ? \" < > |"
            if (name.endsWith('.') || name.endsWith(' ')) return "名称不能以空格或点结尾"
        }
        return null
    }

    suspend fun createFolder(
        context: Context,
        parentPath: String,
        isSmb: Boolean,
        rawName: String
    ): Result = withContext(Dispatchers.IO) {
        validateName(rawName, isSmb)?.let { return@withContext Result.Error(it) }
        val name = rawName.trim()
        if (!isSmb && StorageAccessPolicy.zoneOf(context, parentPath).isRestricted) {
            return@withContext Result.Error(
                context.getString(R.string.restricted_operation_not_allowed)
            )
        }
        try {
            val created = if (isSmb) {
                SmbManager.createDirectory(joinSmbPath(parentPath, name))
            } else {
                val parent = File(parentPath)
                val target = File(parent, name)
                when {
                    !parent.isDirectory -> return@withContext Result.Error("当前目录不存在")
                    target.exists() -> return@withContext Result.Error("已存在同名文件或文件夹")
                    else -> target.mkdir()
                }
            }
            if (created) {
                Result.Success("已新建文件夹")
            } else {
                Result.Error("新建文件夹失败，请检查名称、权限或网络连接")
            }
        } catch (e: Exception) {
            Log.w(TAG, "createFolder failed for $parentPath/$name", e)
            Result.Error("新建文件夹失败：${e.localizedMessage ?: "未知错误"}")
        }
    }

    suspend fun rename(
        context: Context,
        file: FileModel,
        rawNewName: String
    ): Result = withContext(Dispatchers.IO) {
        validateName(rawNewName, file.isSmb)?.let { return@withContext Result.Error(it) }
        if (file.path.isBlank()) return@withContext Result.Error("无效的路径")
        val name = rawNewName.trim()
        if (name == file.name) return@withContext Result.Error("名称未修改")
        if (!file.isSmb && StorageAccessPolicy.zoneOf(context, file.path).isRestricted) {
            return@withContext Result.Error(
                context.getString(R.string.restricted_operation_not_allowed)
            )
        }
        try {
            val renamed = if (file.isSmb) {
                val parentPath = file.path.substringBeforeLast('\\', "")
                SmbManager.rename(file.path, joinSmbPath(parentPath, name), file.isDirectory)
            } else {
                val source = File(file.path)
                val parent = source.parentFile
                    ?: return@withContext Result.Error("无法重命名此目录")
                val target = File(parent, name)
                when {
                    !source.exists() -> return@withContext Result.Error("文件或文件夹不存在")
                    target.exists() -> return@withContext Result.Error("已存在同名文件或文件夹")
                    else -> source.renameTo(target)
                }
            }
            if (renamed) {
                Result.Success("已重命名")
            } else {
                Result.Error("重命名失败，请检查名称、权限或网络连接")
            }
        } catch (e: Exception) {
            Log.w(TAG, "rename failed for ${file.path}", e)
            Result.Error("重命名失败：${e.localizedMessage ?: "未知错误"}")
        }
    }

    suspend fun delete(
        context: Context,
        file: FileModel
    ): Result = withContext(Dispatchers.IO) {
        if (file.path.isBlank()) return@withContext Result.Error("无效的路径")
        if (!file.isSmb && StorageAccessPolicy.zoneOf(context, file.path).isRestricted) {
            return@withContext Result.Error(
                context.getString(R.string.restricted_operation_not_allowed)
            )
        }
        try {
            val deleted = if (file.isSmb) {
                SmbManager.delete(file.path, file.isDirectory)
            } else {
                val target = File(file.path)
                when {
                    !target.exists() -> return@withContext Result.Error("文件或文件夹不存在")
                    target.parentFile == null -> return@withContext Result.Error("不能删除此目录")
                    else -> target.deleteRecursively()
                }
            }
            if (deleted) {
                Result.Success("已删除")
            } else {
                Result.Error("删除失败，部分内容可能正在使用或没有权限")
            }
        } catch (e: Exception) {
            Log.w(TAG, "delete failed for ${file.path}", e)
            Result.Error("删除失败：${e.localizedMessage ?: "未知错误"}")
        }
    }

    private fun joinSmbPath(parentPath: String, name: String): String =
        if (parentPath.isEmpty()) name else "$parentPath\\$name"
}
