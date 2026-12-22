@file:Suppress("DEPRECATION_ERROR")

package com.coveplayer.client

import android.content.SharedPreferences
import android.net.Uri
import com.coveplayer.core.MediaSegment
import com.coveplayer.core.Server
import com.coveplayer.core.ServerError
import com.coveplayer.core.Video
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal object MediaServices {
    private val client = http.newBuilder().callTimeout(18, TimeUnit.SECONDS).build()
    val sync = java.util.concurrent.Executors.newSingleThreadExecutor()
    val fields = mapOf("ASSRT" to listOf("Token"), "OpenSubtitles" to listOf("API Key", "用户名", "密码"),
        "SIMKL" to listOf("Client ID", "Access Token"))
    // Android 6 以下没有项目使用的 KeyStore AES 密钥，仅保留当前进程的凭据。
    val sessionOnly = android.os.Build.VERSION.SDK_INT < 23
    private val sessions = java.util.WeakHashMap<SharedPreferences, MutableMap<String, String>>()
    @Synchronized fun configured(store: SharedPreferences, name: String) =
        if (sessionOnly) sessions[store]?.containsKey(name) == true else store.contains("service-$name")

    @Synchronized fun save(store: SharedPreferences, name: String, values: JSONArray?) {
        if (sessionOnly) {
            if (values == null) sessions[store]?.remove(name)
            else sessions.getOrPut(store) { mutableMapOf() }[name] = values.toString()
            return
        }
        val key = "service-$name"
        val secret = values?.let { TokenKey.encrypt(key, it.toString()) }
        if (!store.edit().putString(key, secret).commit()) throw ServerError("凭据保存失败")
    }
    @Synchronized fun credentials(store: SharedPreferences, name: String): JSONArray {
        if (sessionOnly) return JSONArray(sessions[store]?.get(name) ?: throw ServerError("请重新配置 $name"))
        val value = store.getString("service-$name", null) ?: throw ServerError("请先在设置中配置 $name")
        return JSONArray(TokenKey.decrypt("service-$name", value))
    }

    private fun json(url: String, token: String? = null, key: String? = null, body: JSONObject? = null): JSONObject {
        val request = Request.Builder().url(url).header("Accept", "application/json")
        if (token != null) request.header("Authorization", "Bearer $token")
        if (key != null) request.header("Api-Key", key)
        if (body != null) request.post(RequestBody.create(MediaType.parse("application/json"), body.toString()))
        client.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful) throw ServerError("服务请求失败（HTTP ${response.code()}）")
            val source = response.body()?.source() ?: throw ServerError("服务未返回数据")
            if (source.request(2097153L)) throw ServerError("服务响应过大")
            return JSONObject(source.readUtf8())
        }
    }

    private fun assrt(token: String, path: String): JSONArray {
        val result = json("https://api.assrt.net/v1/sub/$path", token)
        if (result.getInt("status") != 0) throw ServerError("ASSRT 错误 ${result.getInt("status")}")
        return result.getJSONObject("sub").getJSONArray("subs")
    }
    fun search(service: String, auth: JSONArray, keyword: String): List<Pair<String, Int>> {
        val q = Uri.encode(keyword)
        if (service == "ASSRT") {
            val rows = assrt(auth.getString(0), "search?q=$q")
            return List(rows.length()) { i ->
                val r = rows.getJSONObject(i)
                r.optString("native_name").ifBlank { r.optString("videoname") } to r.getInt("id")
            }
        }
        val data = json("https://api.opensubtitles.com/api/v1/subtitles?query=$q", key = auth.getString(0)).getJSONArray("data")
        return buildList {
            for (i in 0 until data.length()) {
                val attr = data.getJSONObject(i).getJSONObject("attributes")
                val files = attr.getJSONArray("files")
                for (j in 0 until files.length()) {
                    val file = files.getJSONObject(j)
                    add("${attr.optString("language")} · ${file.optString("file_name", attr.optString("release"))}" to file.getInt("file_id"))
                }
            }
        }
    }
    fun links(service: String, auth: JSONArray, id: Int): List<Pair<String, String>> {
        if (service == "ASSRT") {
            val sub = assrt(auth.getString(0), "detail?id=$id").getJSONObject(0)
            val files = sub.optJSONArray("filelist")
            val candidates = if (files == null || files.length() == 0) {
                listOf(sub.optString("filename") to sub.optString("url"))
            } else List(files.length()) { i ->
                val file = files.optJSONObject(i)
                file?.optString("f").orEmpty() to file?.optString("url").orEmpty()
            }
            val subtitles = candidates.filter { (name, link) ->
                (isSubtitleFile(name) || name.endsWith(".zip", true) ||
                    Uri.parse(link).lastPathSegment?.endsWith(".zip", true) == true) && link.isNotBlank() && link != "null" &&
                    Uri.parse(link).lastPathSegment?.substringAfterLast('.')?.lowercase() !in setOf("rar", "7z")
            }
            if (subtitles.isEmpty()) throw ServerError("ASSRT 未提供可直接加载的字幕。仅支持 SRT、VTT、ASS、SSA，以及 ZIP 字幕包。")
            return subtitles
        }
        val key = auth.getString(0)
        val login = json("https://api.opensubtitles.com/api/v1/login", key = key,
            body = JSONObject().put("username", auth.getString(1)).put("password", auth.getString(2)))
        val host = login.optString("base_url").takeIf { Regex("[a-z0-9-]+[.]opensubtitles[.]com").matches(it) } ?: "api.opensubtitles.com"
        val response = json("https://$host/api/v1/download", login.getString("token"), key,
            JSONObject().put("file_id", id).put("sub_format", "srt"))
        return listOf("OpenSubtitles · SRT" to response.getString("link"))
    }
    fun subtitle(link: String, label: String): List<Pair<String, ByteArray>> {
        val uri = java.net.URI(link)
        if (uri.scheme != "https" || uri.userInfo != null || uri.host == null) throw ServerError("字幕下载地址须为 HTTPS")
        client.newCall(Request.Builder().url(link).build()).execute().use {
            if (!it.isSuccessful) throw ServerError("字幕下载失败（HTTP ${it.code()}）")
            val bytes = readSubtitleBytes(it.body()!!.byteStream())
            // 下载链接可能没有扩展名，也可能指向与文件名不符的压缩包。
            if (bytes.size >= 4 && (bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte())) {
                val files = mutableListOf<Pair<String, ByteArray>>()
                var total = 0
                java.util.zip.ZipInputStream(bytes.inputStream()).use { zip ->
                    var count = 0
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (++count > 128) throw ServerError("字幕包文件过多")
                        // 所有条目都计入解压上限，不向文件系统写入路径。
                        val data = readSubtitleBytes(zip)
                        total += data.size
                        if (total > MAX_SUBTITLE_BYTES) throw ServerError("字幕包解压后超过 8 MiB")
                        if (!entry.isDirectory && isSubtitleFile(entry.name) && data.isNotEmpty()) files.add(entry.name to data)
                    }
                }
                return files.ifEmpty { throw ServerError("ZIP 内没有支持的字幕") }
            }
            if (bytes.size >= 4 && (
                    bytes[0] == 0x37.toByte() && bytes[1] == 0x7a.toByte() && bytes[2] == 0xbc.toByte() ||
                    String(bytes, 0, 4, Charsets.US_ASCII) == "Rar!")) {
                throw ServerError("下载结果是压缩包，请解压后手动加载字幕。")
            }
            return listOf(label to bytes)
        }
    }

    fun segments(server: Server, video: Video, provider: String): List<MediaSegment> {
        val work = video.seriesId?.let { server.details(it) } ?: video
        if (provider == "TheIntroDB") {
            if (work.tvdbId <= 0) throw ServerError("缺少作品 TVDB 标识")
            val query = Uri.parse("https://api.theintrodb.org/v4/media").buildUpon()
                .appendQueryParameter("tvdb_id", work.tvdbId.toString())
            if (video.durationMs > 0) query.appendQueryParameter("duration_ms", video.durationMs.toString())
            if (video.seriesId != null) query.appendQueryParameter("season", video.seasonNumber.toString())
                .appendQueryParameter("episode", video.episodeNumber.toString())
            val result = json(query.toString())
            return listOf("intro", "credits").mapNotNull { key ->
                val rows = result.optJSONArray(key) ?: return@mapNotNull null
                // 片尾可能有彩蛋，只使用最后一段，避免跨过中间正片。
                val row = rows.optJSONObject(if (key == "intro") 0 else rows.length() - 1) ?: return@mapNotNull null
                val start = row.optLong("start_ms", if (key == "intro") 0L else -1L)
                val end = row.optLong("end_ms", if (key == "credits") video.durationMs else -1L)
                if (start < 0 || end <= start || video.durationMs > 0 && end > video.durationMs) return@mapNotNull null
                MediaSegment(key == "intro", start, end)
            }
        }
        val id = work.imdbId
        if (!id.matches(Regex("tt[0-9]+"))) throw ServerError("缺少作品 IMDb 标识")
        val args = if (video.seriesId == null) "is_movie=true" else "season=${video.seasonNumber}&episode=${video.episodeNumber}"
        val result = json("https://api.introdb.app/segments?imdb_id=$id&$args")
        return listOf("intro", "outro").mapNotNull { key ->
            val row = result.optJSONObject(key) ?: return@mapNotNull null
            val start = if (key == "intro" && row.isNull("start_ms")) 0L else row.optLong("start_ms", -1L)
            val end = if (key == "outro" && row.isNull("end_ms")) video.durationMs else row.optLong("end_ms", -1L)
            if (start < 0 || end <= start || video.durationMs > 0 && end > video.durationMs) return@mapNotNull null
            MediaSegment(key == "intro", start, end)
        }
    }

    fun report(auth: JSONArray, work: Video, video: Video, action: String, percent: Double) {
        val ids = JSONObject()
        if (work.tmdbId > 0) ids.put("tmdb", work.tmdbId)
        if (work.tvdbId > 0) ids.put("tvdb", work.tvdbId)
        if (work.imdbId.isNotBlank()) ids.put("imdb", work.imdbId)
        if (ids.length() == 0) throw ServerError("缺少媒体标识")
        val media = JSONObject().put("ids", ids)
        val payload = JSONObject().put("progress", percent.coerceIn(0.0, 100.0))
        if (video.seriesId == null) payload.put("movie", media) else {
            if (video.episodeNumber < 1) throw ServerError("缺少集号")
            payload.put("show", media).put("episode", JSONObject().put("season", video.seasonNumber).put("number", video.episodeNumber))
        }
        val url = "https://api.simkl.com/scrobble/$action?client_id=${Uri.encode(auth.getString(0))}&app-name=coveplayer&app-version=0.1.0"
        val result = json(url, auth.getString(1), body = payload).optString("action")
        if (if (action == "stop") result !in listOf("pause", "scrobble") else result != action) throw ServerError("SIMKL 未接受进度")
    }
}
