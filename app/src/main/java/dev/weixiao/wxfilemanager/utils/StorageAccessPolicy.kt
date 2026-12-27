package dev.weixiao.wxfilemanager.utils

import android.content.Context
import android.os.Build
import android.os.Environment

/**
 * 本地共享存储的访问边界。
 *
 * Android 11（API 30）起，系统禁止应用浏览其他应用的 `Android/data`、`Android/obb`
 * 目录，`MANAGE_EXTERNAL_STORAGE` 和 SAF 都无法突破。本应用只能直接访问
 * 自身包名对应的数据目录；普通目录和无限制目录仍走原有逻辑。
 */
object StorageAccessPolicy {

    enum class Zone {
        GENERAL,
        OWN_APP_DATA,
        OWN_APP_OBB,
        RESTRICTED_DATA,
        RESTRICTED_OBB;

        val isRestricted: Boolean
            get() = this == RESTRICTED_DATA || this == RESTRICTED_OBB

        val isOwnApp: Boolean
            get() = this == OWN_APP_DATA || this == OWN_APP_OBB
    }

    fun zoneOf(context: Context, path: String): Zone = zoneOf(
        path = path,
        storageRoot = Environment.getExternalStorageDirectory().absolutePath,
        packageName = context.packageName,
        apiLevel = Build.VERSION.SDK_INT
    )

    /**
     * 纯路径分类，便于在 JVM 单元测试中覆盖 Android 11+ 的边界规则。
     *
     * [apiLevel] >= 30 时，其他应用（以及 `Android/data`、`Android/obb` 容器本身）
     * 的目录归为受限；本应用包名下的目录在任意版本都归为本应用目录。
     */
    fun zoneOf(
        path: String,
        storageRoot: String,
        packageName: String,
        apiLevel: Int
    ): Zone {
        val normalizedPath = normalize(path)
        val normalizedRoot = normalize(storageRoot)
        val dataRoot = normalize("$normalizedRoot/Android/data")
        val obbRoot = normalize("$normalizedRoot/Android/obb")
        val enforceRestrictions = apiLevel >= Build.VERSION_CODES.R

        fun classify(base: String, ownZone: Zone, restrictedZone: Zone): Zone? {
            val isDataRoot = normalizedPath == base
            val isUnderBase = normalizedPath.startsWith("$base/")
            if (!isDataRoot && !isUnderBase) return null
            if (isDataRoot) return if (enforceRestrictions) restrictedZone else Zone.GENERAL

            val owner = normalizedPath.removePrefix("$base/").substringBefore('/')
            return when {
                owner == packageName -> ownZone
                enforceRestrictions -> restrictedZone
                else -> Zone.GENERAL
            }
        }

        return classify(dataRoot, Zone.OWN_APP_DATA, Zone.RESTRICTED_DATA)
            ?: classify(obbRoot, Zone.OWN_APP_OBB, Zone.RESTRICTED_OBB)
            ?: Zone.GENERAL
    }

    fun restrictedAreaName(zone: Zone): String = when (zone) {
        Zone.RESTRICTED_DATA, Zone.OWN_APP_DATA -> "Android/data"
        Zone.RESTRICTED_OBB, Zone.OWN_APP_OBB -> "Android/obb"
        Zone.GENERAL -> ""
    }

    fun ownAppDataDirectory(
        storageRoot: String,
        packageName: String
    ): String = normalize("$storageRoot/Android/data/$packageName")

    /**
     * 优先通过系统 API 获取本应用外部数据目录，同时确保目录存在；
     * 外部存储不可用时退回到按路径拼接。
     */
    fun ownAppDataDirectory(context: Context): String {
        val externalFilesDir = context.getExternalFilesDir(null)
        val ownDir = externalFilesDir?.parentFile
        if (ownDir != null) return ownDir.absolutePath
        return ownAppDataDirectory(
            Environment.getExternalStorageDirectory().absolutePath,
            context.packageName
        )
    }

    /** 词法规范化绝对路径，消解 `.`、`..` 与重复/末尾斜杠。 */
    private fun normalize(path: String): String {
        val segments = ArrayDeque<String>()
        for (segment in path.replace('\\', '/').split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeLast()
                else -> segments.addLast(segment)
            }
        }
        return if (segments.isEmpty()) "/" else segments.joinToString(prefix = "/", separator = "/")
    }
}
