package com.coveplayer.client

import android.annotation.TargetApi
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.coveplayer.core.Account
import com.coveplayer.core.HttpsOrigin
import com.coveplayer.core.ServerError
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

// 所有读写都在客户端串行队列中执行。每个登录身份使用独立设备 ID，避免服务端合并会话。
class Accounts(private val context: Context) {
    private val database = AccountDatabase.get(context)

    private val privacy = context.getSharedPreferences("tvPrivacy", Context.MODE_PRIVATE)
    @Volatile var unlocked = false
        private set
    val pinSet get() = privacy.contains("pin")
    fun hidden(id: String) = privacy.getBoolean("hidden-$id", false)
    fun allowed(id: String) = unlocked || !hidden(id)
    fun lock() { unlocked = false }
    fun checkPin(pin: String, change: Boolean = false) {
        if (!pin.matches(Regex("[0-9]{4}"))) throw ServerError("请输入四位数字")
        val now = System.currentTimeMillis()
        if (now < privacy.getLong("retry", 0)) throw ServerError("尝试次数过多，请稍后再试")
        val setup = !pinSet || change && unlocked
        val salt = if (setup) ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            else Base64.decode(privacy.getString("salt", ""), Base64.DEFAULT)
        val spec = javax.crypto.spec.PBEKeySpec(pin.toCharArray(), salt, 100000, 256)
        val hash = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
        spec.clearPassword()
        val edit = privacy.edit()
        if (setup) {
            edit.putString("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString("pin", Base64.encodeToString(hash, Base64.NO_WRAP))
        } else if (!java.security.MessageDigest.isEqual(hash, Base64.decode(privacy.getString("pin", ""), Base64.DEFAULT))) {
            val count = privacy.getInt("attempts", 0) + 1
            if (count >= 5) edit.putLong("retry", now + 60000).remove("attempts") else edit.putInt("attempts", count)
            edit.apply()
            throw ServerError(if (count >= 5) "请一分钟后再试" else "PIN 错误")
        }
        edit.remove("attempts").remove("retry").apply()
    }
    internal fun unlock() { unlocked = true }
    fun toggleHidden(id: String) {
        check(unlocked && pinSet)
        privacy.edit().putBoolean("hidden-$id", !hidden(id)).apply()
        if (hidden(id)) TvSystemSync.clear(context, id)
    }
    fun current() = database.current()?.takeIf(::allowed)

    data class Card(val id: String, val label: String, val address: String, val user: String,
                    val serverName: String, val jellyfin: Boolean, val active: Boolean, val alias: String)

    fun cards(): List<Card> {
        val active = current()
        return database.all().entries.filter { allowed(it.key) }.map { (id, entry) ->
            Card(id, entry.optString("label").ifBlank { entry.getString("name") },
                entry.getString("address"), entry.getString("name"), entry.optString("serverName"),
                entry.getBoolean("jellyfin"), id == active, entry.optString("label"))
        }.sortedWith(compareByDescending<Card> { it.active }.thenBy { it.label.lowercase() })
    }

    fun restorable(): String? = current()?.takeIf { id ->
        lanHttpEnabled || database.get(id)?.optString("address")?.startsWith("http://", true) == false
    }

    fun list(routesFor: Account? = null): Map<String, String> = buildMap {
        for ((id, entry) in database.all()) {
            if (!allowed(id)) continue
            if (routesFor != null && id != routesFor.deviceId && (routesFor.serverId.isBlank() ||
                routesFor.serverId != entry.optString("serverId") || routesFor.userId != entry.getString("user"))) continue
            val label = entry.optString("label").ifBlank { entry.getString("name") }
            put(id, "$label · ${entry.getString("address")}")
        }
    }

    fun rename(id: String, label: String) {
        synchronized(database) {
            val entry = database.get(id) ?: throw ServerError("账号已移除")
            entry.put("label", label.trim())
            database.save(id, entry)
        }
    }

    fun updateServerName(id: String, serverName: String) {
        val clean = serverName.trim()
        if (clean.isEmpty()) return
        synchronized(database) {
            val entry = database.get(id) ?: return
            if (entry.optString("serverName") == clean) return
            entry.put("serverName", clean)
            database.save(id, entry)
        }
    }

    fun get(id: String): Account {
        if (!allowed(id)) throw ServerError("账号不可用")
        val entry = database.get(id) ?: throw ServerError("账号已移除")
        val token = if (entry.has("encrypted")) {
            TokenKey.decrypt(id, entry.getString("encrypted"))
        } else entry.getString("token")
        return Account(entry.getString("address"), id, entry.getString("user"),
            entry.getString("name"), token, entry.getBoolean("jellyfin"), entry.optString("serverId"),
            entry.optString("serverName"), entry.opt("avatarTag") as? String,
            entry.optString("origin"), entry.optBoolean("fnos"))
    }

    fun login(address: String, name: String, password: String, importing: Boolean = false,
              jellyfin: Boolean = false, expectedUser: String? = null): String {
        val account = authenticate(address, name, password, importing, jellyfin, expectedUser)
        select(account, importing = importing)
        return account.deviceId
    }

    internal fun authenticate(address: String, name: String, password: String, importing: Boolean = false,
                              jellyfin: Boolean = false, expectedUser: String? = null): Account {
        val base = HttpsOrigin.normalizeServerAddress(address, allowLanHttp = lanHttpEnabled)
        val previous = database.all().entries.firstOrNull { (_, entry) ->
            entry.getString("name") == name.trim() && entry.getString("address") == base
        }
        if (previous != null && !allowed(previous.key)) throw ServerError("账号不可用")
        if (importing && previous != null) throw ServerError("此线路已保存，请直接切换")
        val id = previous?.key ?: java.util.UUID.randomUUID().toString()
        val account = connect(base, name, password, id, jellyfin).account
        if (expectedUser != null && (account.userId != expectedUser || account.jellyfin != jellyfin)) {
            throw ServerError("登录结果与备份的用户或服务器类型不一致")
        }
        if (previous != null) {
            val old = previous.value
            val serverId = old.optString("serverId")
            if (old.getString("user") != account.userId || serverId.isNotEmpty() && account.serverId.isNotEmpty() &&
                serverId != account.serverId) throw ServerError("该地址的账号身份已变化，请先移除旧记录")
        }
        return account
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

    fun select(account: Account, editing: Boolean = false, importing: Boolean = false, alias: String = "") {
        val entry = JSONObject().put("address", account.address).put("user", account.userId)
            .put("name", account.name).put("jellyfin", account.jellyfin).put("serverId", account.serverId)
            .put("serverName", account.serverName).put("avatarTag", account.avatarTag)
            .put("origin", account.rootAddress).put("fnos", account.fnos)
        if (Build.VERSION.SDK_INT >= 23) {
            entry.put("encrypted", TokenKey.encrypt(account.deviceId, account.token))
        } else {
            // 老系统缺少 AndroidKeyStore AES，使用应用私有、禁止备份的存储。
            entry.put("token", account.token)
        }
        synchronized(database) {
            val remove = mutableListOf<String>()
            for ((id, old) in database.all()) {
                if (id == account.deviceId || old.getString("address") == account.address && old.getString("user") == account.userId) {
                    if (!allowed(id)) throw ServerError("账号不可用")
                    if (importing || editing && id != account.deviceId) throw ServerError("此线路已保存，请直接切换")
                    entry.put("label", old.optString("label"))
                    if (account.originAddress.isBlank() && old.optString("origin").isNotBlank()) {
                        entry.put("origin", old.optString("origin"))
                    }
                    remove.add(id)
                }
            }
            if (alias.isNotBlank()) entry.put("label", alias.trim())
            database.save(account.deviceId, entry, remove, activate = !importing)
        }
    }

    fun switchRoute(account: Account) {
        synchronized(database) {
            val entry = database.get(account.deviceId) ?: throw ServerError("账号已移除")
            entry.put("address", account.address)
            if (entry.optString("origin").isBlank()) entry.put("origin", account.rootAddress)
            entry.put("fnos", account.fnos)
            if (entry.optString("serverId").isBlank() && account.serverId.isNotBlank()) {
                entry.put("serverId", account.serverId)
            }
            database.save(account.deviceId, entry)
        }
    }

    fun remove(id: String) {
        database.remove(id)
        privacy.edit().remove("hidden-$id").apply()
        TvSystemSync.clear(context, id)
        OfflineVideos(context).removeOwner(id)
        PlaybackDatabase.get(context).removeAccount(id)
        MediaCache.removeAccount(context, id)
        MetadataRepository.clear(context, id)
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
