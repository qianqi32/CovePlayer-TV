@file:Suppress("DEPRECATION_ERROR")

package com.coveplayer.client

import android.content.SharedPreferences
import com.coveplayer.core.ServerError
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONObject

internal object BangumiSync {
    val queue = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val client = http.newBuilder().callTimeout(20, java.util.concurrent.TimeUnit.SECONDS).build()

    fun connect(settings: SharedPreferences, account: String, token: String): String {
        if (token.isBlank() || token.any { it.code !in 33..126 }) throw ServerError("令牌格式不正确")
        val request = Request.Builder().url("https://api.bgm.tv/v0/me").header("Authorization", "Bearer $token").build()
        val user = client.newCall(request).execute().use { response ->
            if (response.code() != 200) throw ServerError("Bangumi 授权失败（HTTP ${response.code()}）")
            JSONObject(response.body()!!.string()).getString("username")
        }
        val edit = settings.edit()
        if (settings.getString("bgmUser", null) != user) settings.all.keys.filter { it.startsWith("bgmSeason-") }.forEach { edit.remove(it) }
        edit.putString("bgmAccess", TokenKey.encrypt("bgm-$account", token)).putString("bgmUser", user).apply()
        return user
    }

    fun mark(settings: SharedPreferences, account: String, subject: Int, number: Int) {
        val encrypted = settings.getString("bgmAccess", null) ?: throw ServerError("请先连接 Bangumi")
        val episode = BroadcastSchedule.bangumiEpisodes(subject).singleOrNull { it.number == number }
            ?: throw ServerError("未找到唯一对应的第 $number 集，请检查分季绑定")
        val token = TokenKey.decrypt("bgm-$account", encrypted)
        val request = Request.Builder().url("https://api.bgm.tv/v0/users/-/collections/-/episodes/${episode.episodeId}")
            .header("Authorization", "Bearer $token")
            .put(RequestBody.create(MediaType.parse("application/json"), """{"type":2}""")).build()
        client.newCall(request).execute().use { response ->
            when (response.code()) {
                204 -> return
                400 -> throw ServerError("请先在 Bangumi 收藏该动画并核对章节")
                401 -> throw ServerError("请重新连接 Bangumi")
                else -> throw ServerError("Bangumi 更新失败（HTTP ${response.code()}）")
            }
        }
    }
}
