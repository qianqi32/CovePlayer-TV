package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import com.coveplayer.core.ServerError
import com.coveplayer.core.Video
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** 播放完成后的 Trakt 已看同步。没有授权或没有可用外部 ID 时静默跳过。 */
@Suppress("DEPRECATION")
internal class TraktSync(private val context: Context, private val prefs: SharedPreferences) {
    private val client = http.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()

    fun scrobble(video: Video, position: Long, duration: Long, action: String) {
        val service = CoveServices.get(context).traktService(prefs)
        val clientId = service.clientId.takeIf { it.isNotBlank() } ?: return
        if (!prefs.contains("traktAccount") || duration <= 0L) return
        if (video.tmdbId <= 0 && video.tvdbId <= 0) return
        val percent = (position.coerceAtLeast(0L).toDouble() * 100.0 / duration).coerceIn(0.0, 100.0)
        Thread {
            try {
                val token = TraktAccount(prefs, clientId, service.apiBase, service.authBase, service.requiresSecret).accessToken()
                val ids = JSONObject().apply {
                    if (video.tvdbId > 0) put("tvdb", video.tvdbId)
                    if (video.tmdbId > 0) put("tmdb", video.tmdbId)
                }
                val item = JSONObject().put("ids", ids)
                val payload = if (video.series) JSONObject().put("episode", item)
                else JSONObject().put("movie", item)
                payload.put("progress", percent)
                val request = Request.Builder().url(service.apiBase + "/scrobble/" + action)
                    .header("Authorization", "Bearer $token")
                    .header("trakt-api-version", "2")
                    .header("trakt-api-key", clientId)
                    .header("Content-Type", "application/json")
                    .post(RequestBody.create(null, payload.toString())).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw ServerError("Trakt 播放进度同步失败")
                }
            } catch (_: Exception) {
                // 播放进度上报失败不影响本地和服务器播放。
            }
        }.start()
    }
    fun completed(video: Video) {
        val service = CoveServices.get(context).traktService(prefs)
        val clientId = service.clientId.takeIf { it.isNotBlank() } ?: return
        if (!prefs.contains("traktAccount")) return
        if (video.tmdbId <= 0 && video.tvdbId <= 0) return
        val key = "trakt-history-${clientId}-${video.id}"
        if (prefs.getBoolean(key, false)) return
        Thread {
            try {
                val token = TraktAccount(prefs, clientId, service.apiBase, service.authBase, service.requiresSecret).accessToken()
                val payload = if (video.series) {
                    val episodeIds = JSONObject().apply {
                        if (video.tvdbId > 0) put("tvdb", video.tvdbId)
                        if (video.tmdbId > 0) put("tmdb", video.tmdbId)
                    }
                    JSONObject().put("episodes", JSONArray().put(JSONObject()
                        .put("ids", episodeIds)
                        .put("watched_at", timestamp())))
                } else {
                    val movieIds = JSONObject().apply {
                        if (video.tmdbId > 0) put("tmdb", video.tmdbId)
                        if (video.tvdbId > 0) put("tvdb", video.tvdbId)
                    }
                    JSONObject().put("movies", JSONArray().put(JSONObject()
                        .put("ids", movieIds)
                        .put("watched_at", timestamp())))
                }
                val request = Request.Builder().url(service.apiBase + "/sync/history")
                    .header("Authorization", "Bearer $token")
                    .header("trakt-api-version", "2")
                    .header("trakt-api-key", clientId)
                    .header("Content-Type", "application/json")
                    .post(RequestBody.create(null, payload.toString())).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw ServerError("Trakt 同步失败")
                }
                prefs.edit().putBoolean(key, true).apply()
            } catch (_: Exception) {
                // 下次播放完成时重试，不能阻断本地或服务器进度保存。
            }
        }.start()
    }

    private fun timestamp(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())
}
