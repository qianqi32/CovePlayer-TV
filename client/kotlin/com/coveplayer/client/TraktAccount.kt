package com.coveplayer.client

import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import com.coveplayer.core.ServerError
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal class TraktAccount(private val prefs: SharedPreferences, private val service: CoveServices.TraktService) {
    private val clientId = service.clientId
    private val requiresSecret = service.requiresSecret
    private val client = http.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()

    class Activation(json: JSONObject) {
        val code = json.getString("device_code")
        val userCode = json.getString("user_code")
        val url = json.getString("verification_url")
        val interval = json.getLong("interval") * 1000
        val expires = SystemClock.elapsedRealtime() + json.getLong("expires_in") * 1000
        var next = SystemClock.elapsedRealtime() + interval
    }

    @Suppress("DEPRECATION_ERROR", "DEPRECATION")
    private fun oauth(path: String, body: JSONObject): JSONObject? {
        body.put("client_id", clientId)
        val request = Request.Builder().url(service.authBase + "/oauth/" + path)
            .header("Content-Type", "application/json").header("trakt-api-version", "2")
            .header("trakt-api-key", clientId).post(RequestBody.create(null, body.toString())).build()
        client.newCall(request).execute().use { response ->
            if (response.code() == 400 && path == "device/token") return null
            if (!response.isSuccessful) throw ServerError("${service.name} 授权失败（HTTP ${response.code()}），请检查配置或重新授权")
            val source = response.body()?.source() ?: throw ServerError("${service.name} 授权响应为空")
            if (source.request(65537L)) throw ServerError("${service.name} 授权响应过大")
            return JSONObject(source.readUtf8())
        }
    }

    fun begin() = Activation(checkNotNull(oauth("device/code", JSONObject())))

    fun confirm(activation: Activation, secret: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now >= activation.expires) throw ServerError("${service.name} 设备码已过期，请重新授权")
        if (now < activation.next) return false
        activation.next = now + activation.interval
        val body = JSONObject().put("code", activation.code)
        if (requiresSecret) body.put("client_secret", secret)
        val response = oauth("device/token", body) ?: return false
        save(response, secret)
        return true
    }

    private fun save(response: JSONObject, secret: String, previous: String? = null): String {
        val token = response.getString("access_token")
        val expires = response.optLong("created_at", System.currentTimeMillis() / 1000) + response.getLong("expires_in")
        val data = JSONObject().put("access", token).put("refresh", response.getString("refresh_token"))
            .put("expires", expires).put("secret", secret).toString()
        val encrypted = Build.VERSION.SDK_INT >= 23
        val value = if (encrypted) TokenKey.encrypt("trakt-$clientId", data) else data
        synchronized(prefs) {
            if (prefs.getString(service.accountKey, null) != previous) throw ServerError("授权已变更，请重新连接")
            val edit = prefs.edit().putString(service.accountKey, value).putBoolean(service.encryptedKey, encrypted)
            if (requiresSecret) edit.putString("traktClientId", clientId)
            if (!edit.commit()) throw ServerError("保存 ${service.name} 账号失败，请检查存储空间")
        }
        return token
    }

    fun accessToken(): String {
        val value = prefs.getString(service.accountKey, null) ?: throw ServerError("请先连接 ${service.name}")
        val data = if (prefs.getBoolean(service.encryptedKey, false)) TokenKey.decrypt("trakt-$clientId", value) else value
        val saved = JSONObject(data)
        if (saved.getLong("expires") > System.currentTimeMillis() / 1000 + 120) return saved.getString("access")
        val secret = saved.optString("secret")
        val body = JSONObject().put("refresh_token", saved.getString("refresh"))
            .put("redirect_uri", "coveplayer://oauth/trakt").put("grant_type", "refresh_token")
        if (requiresSecret) body.put("client_secret", secret)
        val response = oauth("token", body)
        return save(checkNotNull(response), secret, value)
    }
}
