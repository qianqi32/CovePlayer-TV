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
class Accounts(private val context: Context) {
    private val prefs = context.getSharedPreferences("accounts", Context.MODE_PRIVATE)
    private val active = "active"

    fun current() = prefs.getString(active, null)

    data class Card(val id: String, val label: String, val address: String, val user: String,
                    val serverName: String, val jellyfin: Boolean, val active: Boolean)

    fun cards(): List<Card> = prefs.all.entries.mapNotNull { (id, raw) ->
        if (id == active) return@mapNotNull null
        val entry = JSONObject(raw as String)
        Card(id, entry.optString("label").ifBlank { entry.getString("name") },
            entry.getString("address"), entry.getString("name"), entry.optString("serverName"),
            entry.getBoolean("jellyfin"), id == current())
    }.sortedWith(compareByDescending<Card> { it.active }.thenBy { it.label.lowercase() })

    fun restorable(): String? = current()?.takeIf { id ->
        lanHttpEnabled || !JSONObject(prefs.getString(id, "{}")!!).optString("address").startsWith("http://", true)
    }

    fun list(routesFor: Account? = null): Map<String, String> = buildMap {
        for ((id, raw) in prefs.all) {
            if (id == active) continue
            val entry = JSONObject(raw as String)
            if (routesFor != null && id != routesFor.deviceId && (routesFor.serverId.isBlank() ||
                routesFor.serverId != entry.optString("serverId") || routesFor.userId != entry.getString("user"))) continue
            val label = entry.optString("label").ifBlank { entry.getString("name") }
            put(id, "$label · ${entry.getString("address")}")
        }
    }

    fun rename(id: String, label: String) {
        val entry = JSONObject(prefs.getString(id, null) ?: throw ServerError("账号已移除"))
        entry.put("label", label.trim())
        if (!prefs.edit().putString(id, entry.toString()).commit()) throw ServerError("保存名称失败")
    }

    fun get(id: String): Account {
        val entry = JSONObject(prefs.getString(id, null) ?: throw ServerError("账号已移除"))
        val token = if (entry.has("encrypted")) {
            TokenKey.decrypt(id, entry.getString("encrypted"))
        } else entry.getString("token")
        return Account(entry.getString("address"), id, entry.getString("user"),
            entry.getString("name"), token, entry.getBoolean("jellyfin"), entry.optString("serverId"),
            entry.optString("serverName"), entry.opt("avatarTag") as? String)
    }

    fun login(address: String, name: String, password: String, importing: Boolean = false,
              jellyfin: Boolean = false, expectedUser: String? = null): String {
        val base = address.trim().trimEnd('/')
        val previous = prefs.all.entries.firstOrNull { (id, raw) ->
            if (id == active) return@firstOrNull false
            val entry = JSONObject(raw as String)
            entry.getString("name") == name.trim() && entry.getString("address") == base
        }
        if (importing && previous != null) throw ServerError("此线路已保存，请直接切换")
        val id = previous?.key ?: java.util.UUID.randomUUID().toString()
        val account = connect(base, name, password, id, jellyfin).account
        if (expectedUser != null && (account.userId != expectedUser || account.jellyfin != jellyfin)) {
            throw ServerError("登录结果与备份的用户或服务器类型不一致")
        }
        if (previous != null) {
            val old = JSONObject(previous.value as String)
            val serverId = old.optString("serverId")
            if (old.getString("user") != account.userId || serverId.isNotEmpty() && account.serverId.isNotEmpty() &&
                serverId != account.serverId) throw ServerError("该地址的账号身份已变化，请先移除旧记录")
        }
        select(account, importing = importing)
        return id
    }

    fun importLines(text: String): String {
        val results = mutableListOf<String>()
        for ((index, raw) in text.lineSequence().withIndex()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#')) continue
            if (Thread.currentThread().isInterrupted) break
            val fields = line.split(if ('|' in line) '|' else ',').map { it.trim() }
            val result = try {
                if (fields.size !in 3..4 || fields.take(3).any { it.isEmpty() }) {
                    throw ServerError("请填写地址、用户名和密码")
                }
                val type = fields.getOrNull(3)?.lowercase()
                if (type != null && type !in listOf("jellyfin", "emby")) throw ServerError("类型应为 emby 或 jellyfin")
                login(fields[0], fields[1], fields[2], importing = true, jellyfin = type == "jellyfin")
                "已添加"
            } catch (error: Exception) {
                failureMessage(error)
            }
            results.add("第 ${index + 1} 行 · $result")
        }
        return results.joinToString("\n").ifBlank { "没有可导入的账号" }
    }

    fun select(account: Account, editing: Boolean = false, importing: Boolean = false) {
        val entry = JSONObject().put("address", account.address).put("user", account.userId)
            .put("name", account.name).put("jellyfin", account.jellyfin).put("serverId", account.serverId)
            .put("serverName", account.serverName).put("avatarTag", account.avatarTag)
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
            if (id == account.deviceId || old.getString("address") == account.address && old.getString("user") == account.userId) {
                if (importing || editing && id != account.deviceId) throw ServerError("此线路已保存，请直接切换")
                entry.put("label", old.optString("label"))
                edit.remove(id)
            }
        }
        edit.putString(account.deviceId, entry.toString())
        if (!importing) edit.putString(active, account.deviceId)
        if (!edit.commit()) throw ServerError("保存账号失败，请检查可用空间")
    }

    fun remove(id: String) {
        val edit = prefs.edit().remove(id)
        if (current() == id) edit.remove(active)
        if (!edit.commit()) throw ServerError("移除账号失败，请检查可用空间")
        context.getSharedPreferences("playback", Context.MODE_PRIVATE).edit().remove("queue-$id").apply()
        context.getSharedPreferences("tracks-$id", Context.MODE_PRIVATE).edit().clear().apply()
        MediaCache.removeAccount(context, id)
    }
}

@TargetApi(23)
internal object TokenKey {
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
