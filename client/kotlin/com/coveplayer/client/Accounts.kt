package com.coveplayer.client

import android.annotation.TargetApi
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.coveplayer.core.Account
import com.coveplayer.core.ServerError
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

// 所有读写都在客户端串行队列中执行。每个登录身份使用独立设备 ID，避免服务端合并会话。
class Accounts(context: Context) {
    private val prefs = context.getSharedPreferences("accounts", Context.MODE_PRIVATE)
    private val active = "active"

    fun current() = prefs.getString(active, null)

    fun list(): Map<String, String> = prefs.all.filterKeys { it != active }.mapValues { (_, raw) ->
        val entry = JSONObject(raw as String)
        "${entry.getString("name")} · ${entry.getString("address")}"
    }

    fun get(id: String): Account {
        val entry = JSONObject(prefs.getString(id, null) ?: throw ServerError("账号已移除"))
        val token = if (entry.has("encrypted")) {
            TokenKey.decrypt(id, entry.getString("encrypted"))
        } else entry.getString("token")
        return Account(entry.getString("address"), id, entry.getString("user"),
            entry.getString("name"), token, entry.getBoolean("jellyfin"))
    }

    fun select(account: Account) {
        val entry = JSONObject().put("address", account.address).put("user", account.userId)
            .put("name", account.name).put("jellyfin", account.jellyfin)
        if (Build.VERSION.SDK_INT >= 23) {
            entry.put("encrypted", TokenKey.encrypt(account.deviceId, account.token))
        } else {
            // 老系统缺少 AndroidKeyStore AES，使用应用私有、禁止备份的存储。
            entry.put("token", account.token)
        }
        val edit = prefs.edit()
        for ((id, raw) in prefs.all) {
            if (id == active) continue
            val old = JSONObject(raw as String)
            if (old.getString("address") == account.address && old.getString("user") == account.userId) {
                edit.remove(id)
            }
        }
        edit.putString(account.deviceId, entry.toString()).putString(active, account.deviceId)
        if (!edit.commit()) throw ServerError("保存账号失败，请检查可用空间")
    }

    fun remove(id: String) {
        val edit = prefs.edit().remove(id)
        if (current() == id) edit.remove(active)
        if (!edit.commit()) throw ServerError("移除账号失败，请检查可用空间")
    }
}

@TargetApi(23)
private object TokenKey {
    private const val alias = "cove.tv.sessions"
    private const val provider = "AndroidKeyStore"
    private const val algorithm = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(provider).apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, provider)
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return generator.generateKey()
    }

    fun encrypt(id: String, token: String): String {
        val cipher = Cipher.getInstance(algorithm)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(id.toByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(token.toByteArray()), Base64.NO_WRAP)
    }

    fun decrypt(id: String, value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(algorithm)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(id.toByteArray())
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }
}
