package dev.weixiao.wxfilemanager.utils

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * 加密的 SharedPreferences 封装。
 *
 * 主要用于保存 SMB 密码等敏感信息。当 EncryptedSharedPreferences 初始化失败
 * （例如 Keystore 异常），不能继续以明文保存密码：此时改用独立的降级文件，
 * 调用方通过 [isEncrypted] 判断并只保存非敏感数据。
 */
object SecurePrefs {

    private const val TAG = "SecurePrefs"
    private const val FILE_NAME = "smb_servers_secure"
    private const val FALLBACK_FILE_NAME = "smb_servers_fallback"

    @Volatile
    private var instance: SharedPreferences? = null

    @Volatile
    private var encrypted: Boolean = false

    fun get(context: Context): SharedPreferences {
        return instance ?: initialize(context.applicationContext)
    }

    /** 当前后台存储是否处于加密状态。false 时不应向其中写入密码。 */
    fun isEncrypted(context: Context): Boolean {
        get(context)
        return encrypted
    }

    @Synchronized
    private fun initialize(context: Context): SharedPreferences {
        instance?.let { return it }

        val prefs: SharedPreferences = try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
                .also { encrypted = true }
        } catch (e: Exception) {
            Log.w(TAG, "EncryptedSharedPreferences 初始化失败，降级为明文存储（不保存密码）", e)
            encrypted = false
            context.getSharedPreferences(FALLBACK_FILE_NAME, Context.MODE_PRIVATE)
        }
        instance = prefs
        return prefs
    }
}
