package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class CoveServices private constructor(config: JSONObject) {
    val tmdbToken = config.optString("tmdbToken").ifEmpty { null }
    val traktId = config.optString("traktId").ifEmpty { null }
    private val traktSecret = config.optString("traktSecret").ifEmpty { null }
    val dandanUrl = config.optString("dandanUrl")
    val dandanId = config.optString("dandanId")
    val dandanSecret = config.optString("dandanSecret")

    data class TraktService(val name: String, val clientId: String, val apiBase: String, val authBase: String, val requiresSecret: Boolean) {
        val accountKey get() = if (requiresSecret) "traktAccount" else "ducklogAccount"
        val encryptedKey get() = if (requiresSecret) "traktEncrypted" else "ducklogEncrypted"
    }

    fun traktService(prefs: SharedPreferences): TraktService = synchronized(prefs) {
        val duck = prefs.getString("traktProvider", "trakt") == "ducklog"
        // 旧版 DuckLog 授权把公开 ID 和凭据写入了 Trakt 的同一组键。
        if (prefs.getString("traktClientId", null) == DUCKLOG_CLIENT_ID) {
            val edit = prefs.edit().remove("traktClientId").remove("traktAccount").remove("traktEncrypted")
            if (duck && !prefs.contains("ducklogAccount")) prefs.getString("traktAccount", null)?.let {
                edit.putString("ducklogAccount", it).putBoolean("ducklogEncrypted", prefs.getBoolean("traktEncrypted", false))
            }
            edit.apply()
        }
        if (duck) TraktService("DuckLog", DUCKLOG_CLIENT_ID, DUCKLOG_API, DUCKLOG_AUTH, false)
        else TraktService("Trakt", traktId(prefs).orEmpty(), "https://api.trakt.tv", "https://auth.trakt.tv", true)
    }

    fun traktId(prefs: SharedPreferences) = prefs.getString("traktClientId", traktId)
    fun traktSecret(clientId: String) = traktSecret.takeIf { clientId == traktId }

    companion object {
        private const val DUCKLOG_CLIENT_ID = "24e6e48b8946c9d03cd7fe6d8ced42fb121ab0fa2c4200a9"
        private const val DUCKLOG_API = "https://ducklog-api.feifeiduck.cn"
        private const val DUCKLOG_AUTH = "https://ducklog.feifeiduck.cn"
        private var instance: CoveServices? = null

        @Synchronized fun get(context: Context): CoveServices {
            instance?.let { return it }
            val box = context.assets.open("cove-services.json").bufferedReader().use { JSONObject(it.readText()) }
            val key = SecretKeySpec(Base64.decode(ServiceKey.KEY, Base64.DEFAULT), "AES")
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(Base64.decode(box.getString("iv"), Base64.DEFAULT)))
            val bytes = cipher.doFinal(Base64.decode(box.getString("bundle"), Base64.DEFAULT))
            return CoveServices(JSONObject(String(bytes, Charsets.UTF_8))).also { instance = it }
        }
    }
}
