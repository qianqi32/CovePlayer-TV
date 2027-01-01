package com.coveplayer.client

import android.annotation.TargetApi
import android.util.Base64
import com.coveplayer.core.Account
import com.coveplayer.core.HttpsOrigin
import com.coveplayer.core.ServerError
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

// 对照原版 WebDavBackupService 的 V7 文件。
internal object CovePreferences {
    // 设备专属配置，不进入本地导出和 WebDAV 同步。
    fun mcp(context: android.content.Context) = context.getSharedPreferences("cove-mcp", android.content.Context.MODE_PRIVATE)

    const val LOCAL = "coveplayer-local-configuration"
    const val ENCRYPTED = "coveplayer-encrypted-backup"
    private const val iterations = 600000

    fun local(file: JSONObject): JSONObject {
        if (file.optString("format") != LOCAL || file.opt("version") != 7 || file.optString("scope") != "preferences" ||
            file.optJSONObject("protection")?.optString("scheme") != "none") throw ServerError("请选择原版 V7 本地配置")
        return file.optJSONObject("preferences") ?: throw ServerError("文件缺少偏好设置")
    }

    @TargetApi(26)
    fun decrypt(file: JSONObject, password: String): JSONObject {
        if (file.optString("format") != ENCRYPTED || file.opt("version") != 1 || file.opt("iterations") != iterations ||
            file.optString("kdf") != "pbkdf2-hmac-sha256" || file.optString("cipher") != "aes-256-gcm") {
            throw ServerError("原版加密备份格式不受支持")
        }
        fun field(key: String): ByteArray = try {
            Base64.decode(file.optString(key), Base64.DEFAULT)
        } catch (error: IllegalArgumentException) {
            throw ServerError("加密备份格式无效")
        }
        val salt = field("salt")
        val nonce = field("nonce")
        val mac = field("mac")
        val ciphertext = field("ciphertext")
        if (salt.size != 16 || nonce.size != 12 || mac.size != 16 || ciphertext.isEmpty()) {
            throw ServerError("加密备份格式无效")
        }
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        val plain = try {
            val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD("$ENCRYPTED:1:pbkdf2-hmac-sha256:$iterations:aes-256-gcm".toByteArray())
            cipher.doFinal(ciphertext + mac)
        } catch (error: GeneralSecurityException) {
            throw ServerError("备份口令有误、文件损坏或系统不支持解密")
        } finally {
            spec.clearPassword()
        }
        val document = try {
            JSONObject(String(plain, Charsets.UTF_8))
        } finally {
            plain.fill(0)
        }
        if (document.opt("schemaVersion") != 7) throw ServerError("仅支持原版 V7 备份")
        return document
    }

    @TargetApi(26)
    fun exportSessions(accounts: Accounts, password: String): ByteArray {
        val servers = JSONArray()
        for (card in accounts.cards().filterNot { accounts.hidden(it.id) }) {
            val account = accounts.get(card.id)
            servers.put(JSONObject().put("id", card.id).put("userId", account.userId).put("userName", account.name)
                .put("url", account.address).put("deviceId", card.id).put("token", account.token)
                .put("kind", if (account.jellyfin) "jellyfin" else "emby").put("serverName", account.serverName))
        }
        if (servers.length() == 0) throw ServerError("没有可导出的账号")
        val document = JSONObject().put("schemaVersion", 7).put("includesLoginSessions", true).put("servers", servers)
        val random = java.security.SecureRandom()
        val salt = ByteArray(16).also(random::nextBytes)
        val nonce = ByteArray(12).also(random::nextBytes)
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
            finally { spec.clearPassword() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("$ENCRYPTED:1:pbkdf2-hmac-sha256:$iterations:aes-256-gcm".toByteArray())
        val bytes = cipher.doFinal(document.toString().toByteArray())
        fun encode(data: ByteArray) = Base64.encodeToString(data, Base64.NO_WRAP)
        return JSONObject().put("format", ENCRYPTED).put("version", 1).put("iterations", iterations)
            .put("kdf", "pbkdf2-hmac-sha256").put("cipher", "aes-256-gcm").put("nonce", encode(nonce))
            .put("salt", encode(salt)).put("mac", encode(bytes.copyOfRange(bytes.size - 16, bytes.size)))
            .put("ciphertext", encode(bytes.copyOf(bytes.size - 16))).toString().toByteArray().also {
                if (it.size > 1024 * 1024) throw ServerError("账号文件超过 1 MiB")
            }
    }

    class ServerEntry(val id: String, val user: String, val name: String, val jellyfin: Boolean, val address: String, val token: String)

    fun servers(document: JSONObject): List<ServerEntry> {
        if (document.opt("includesLoginSessions") != true) return emptyList()
        val entries = document.optJSONArray("servers") ?: return emptyList()
        return (0 until entries.length()).mapNotNull { index ->
            val entry = entries.getJSONObject(index)
            val kind = entry.optString("kind")
            if (kind != "emby" && kind != "jellyfin") return@mapNotNull null
            val id = entry.opt("id") as? String ?: return@mapNotNull null
            val user = entry.opt("userId") as? String ?: return@mapNotNull null
            val name = entry.opt("userName") as? String ?: return@mapNotNull null
            if (id.isBlank() || user.isBlank() || name.isBlank()) return@mapNotNull null
            val address = entry.optString("url").trim().trimEnd('/')
            val uri = try { URI(address) } catch (_: java.net.URISyntaxException) { return@mapNotNull null }
            if (uri.host == null || uri.userInfo != null ||
                uri.query != null || uri.fragment != null) return@mapNotNull null
            if (!uri.scheme.equals("https", true) && !(uri.scheme.equals("http", true) &&
                    lanHttpEnabled && HttpsOrigin.isLanAddress(uri.host))) return@mapNotNull null
            ServerEntry(id, user, name, kind == "jellyfin", address, entry.opt("token") as? String ?: "")
        }
    }

    fun history(document: JSONObject, servers: List<ServerEntry>, account: Account): JSONArray {
        val history = document.optJSONObject("serverPlaybackHistory") ?: throw ServerError("备份缺少观看记录")
        val records = history.optJSONArray("records") ?: throw ServerError("观看记录格式错误")
        if (history.opt("schemaVersion") != 1 || records.length() > 512) throw ServerError("不支持的观看记录格式")
        // 原版 ServerAuthenticator 用 url::userId 生成编号，切换线路后仍可能沿用原编号。
        val origin = HttpsOrigin(account.address) { lanHttpEnabled }
        val path = URI(account.address).rawPath.trimEnd('/')
        val ids = servers.filter { entry ->
            entry.user == account.userId && entry.jellyfin == account.jellyfin &&
                origin.sameServer(entry.address) && URI(entry.address).rawPath == path
        }.map { it.id }.toMutableSet()
        if (document.opt("includesLoginSessions") == false) {
            ids.add("${account.address.trimEnd('/')}::${account.userId}")
        }
        if (ids.isEmpty()) throw ServerError("请登录与备份相同的服务器地址和用户")
        val matching = (0 until records.length()).map { records.getJSONObject(it) }.filter {
            it.optString("serverId") in ids && it.optString("userId") == account.userId &&
                it.optString("mediaType") in listOf("movie", "episode", "video")
        }.sortedByDescending { it.getString("updatedAt") }.distinctBy { it.getString("itemId") }
        if (matching.isEmpty()) throw ServerError("备份中没有当前账号的影片记录")
        val result = JSONArray()
        for (record in matching) {
            val id = record.getString("itemId")
            val title = record.getString("title")
            val position = record.getLong("positionMilliseconds")
            val duration = record.optLong("durationMilliseconds")
            if (id.isBlank() || id.length > 512 || title.isBlank() || title.length > 512 ||
                position !in 0L..604800000L) throw ServerError("观看记录内容无效")
            val remaining = duration - position
            val finished = duration > 0 && (remaining <= 90000 || remaining <= duration / 20)
            result.put(JSONObject().put("id", id).put("title", title).put("position", if (finished) 0L else position))
        }
        return result
    }
}
