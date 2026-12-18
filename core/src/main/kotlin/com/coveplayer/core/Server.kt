package com.coveplayer.core

import java.net.URI
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

fun interface Transport {
    fun request(url: String, headers: Map<String, String>, body: JSONObject?, delete: Boolean): JSONObject
}

class ServerError(message: String, val status: Int? = null) : Exception(message)

class Account(val address: String, val deviceId: String, val userId: String, val name: String,
              val token: String, val jellyfin: Boolean)

data class Video(val id: String, val title: String, val poster: String, val series: Boolean,
            val favorite: Boolean, val positionMs: Long, val sources: List<Version>,
            val overview: String, val metadata: String, val background: String?,
            val seriesId: String?, val seasonId: String?, val durationMs: Long, val played: Boolean)
class Track(val index: Int, val label: String)
class Version(val id: String, val name: String, val audio: List<Track>, val subtitles: List<Track>)
class Folder(val id: String, val name: String)
data class Query(val title: String = "最近添加", val search: String? = null,
            val favorites: Boolean = false, val seriesId: String? = null, val offset: Int = 0,
            val folder: String? = null, val season: String? = null, val resume: Boolean = false,
            val type: String = "Movie,Series,Episode", val sort: String = "DateCreated",
            val descending: Boolean = true, val filter: String? = null, val home: Boolean = false,
            val startItem: String? = null, val detail: String? = null, val settings: Boolean = false)
class Page(val videos: List<Video>, val hasMore: Boolean)
class Stream(val url: String, val headers: Map<String, String>, val hls: Boolean,
             val itemId: String, val sourceId: String, val sessionId: String, val method: String,
             val positionMs: Long, val audio: Int?, val subtitle: Int?)

enum class Event(val path: String) { START(""), PROGRESS("/Progress"), STOP("/Stopped") }

private fun String.encoded() = URLEncoder.encode(this, "UTF-8").replace("+", "%20")
private fun JSONObject.text(key: String) = if (isNull(key)) "" else getString(key)

class Server(address: String, private val deviceId: String, private val transport: Transport) {
    private val base = address.trim().trimEnd('/')
    private val origin = URI(base)
    private val client = "MediaBrowser Client=\"CovePlayer TV\", Device=\"Android TV\", " +
        "DeviceId=\"$deviceId\", Version=\"0.1.0\""
    lateinit var account: Account
        private set
    private val userId get() = account.userId.encoded()
    var headers = mapOf("Authorization" to client, "X-Emby-Authorization" to client)
        private set

    init {
        require(origin.scheme.equals("https", true) && origin.host != null &&
            origin.userInfo == null && origin.query == null && origin.fragment == null)
    }

    fun sameServer(url: String): Boolean {
        val target = try {
            URI(url)
        } catch (e: java.net.URISyntaxException) {
            return false
        }
        return target.scheme.equals("https", true) && origin.host.equals(target.host, true) &&
            target.userInfo == null && origin.httpsPort() == target.httpsPort()
    }

    private fun URI.httpsPort() = if (port == -1) 443 else port

    private fun request(path: String, body: JSONObject? = null, delete: Boolean = false) =
        transport.request(base + path, headers, body, delete)

    fun signIn(name: String, password: String) {
        val info = request("/System/Info/Public")
        val jellyfin = info.text("ProductName").contains("Jellyfin", ignoreCase = true)
        val credentials = JSONObject().put("Username", name.trim()).put("Pw", password)
        val result = request("/Users/AuthenticateByName", credentials)
        val user = result.getJSONObject("User")
        restore(Account(base, deviceId, user.text("Id"), user.text("Name").ifBlank { name.trim() },
            result.text("AccessToken"), jellyfin))
    }

    fun restore(saved: Account) {
        val token = saved.token
        if (token.isBlank() || saved.userId.isBlank()) throw ServerError("登录响应缺少会话信息")
        account = saved
        headers = headers + mapOf("Authorization" to "$client, Token=\"$token\"", "X-Emby-Token" to token)
    }

    fun logout() {
        request("/Sessions/Logout", JSONObject())
    }

    private val itemsPath get() = if (account.jellyfin) "/Items" else "/Users/$userId/Items"

    private fun video(item: JSONObject): Video {
        val id = item.getString("Id")
        val number = if (item.text("Type") == "Episode" && !item.isNull("IndexNumber")) {
            "S${item.optInt("ParentIndexNumber")}E${item.getInt("IndexNumber")}"
        } else ""
        val title = listOf(item.text("SeriesName"), number, item.getString("Name"))
            .filter { it.isNotBlank() }.joinToString(" · ")
        val data = item.optJSONObject("UserData")
        val sources = item.optJSONArray("MediaSources") ?: JSONArray()
        val versions = List(sources.length()) { index ->
            val source = sources.getJSONObject(index)
            val streams = source.optJSONArray("MediaStreams") ?: JSONArray()
            fun tracks(type: String) = (0 until streams.length()).mapNotNull { i ->
                val track = streams.getJSONObject(i)
                if (track.text("Type") != type) return@mapNotNull null
                val number = track.getInt("Index")
                Track(number, track.text("DisplayTitle").ifBlank {
                    "#$number  " + track.text("Language") + "  " + track.text("Codec")
                })
            }
            Version(source.getString("Id"), source.text("Name").ifBlank { "版本 ${index + 1}" },
                tracks("Audio"), tracks("Subtitle"))
        }
        val duration = item.optLong("RunTimeTicks") / 10000
        val meta = listOfNotNull(item.text("ProductionYear").ifBlank { null },
            item.text("OfficialRating").ifBlank { null },
            if (duration >= 60000) "${duration / 60000} 分钟" else null,
            item.text("CommunityRating").takeIf { it.isNotBlank() }?.let { "★ $it" },
            item.optJSONArray("Genres")?.let { genres ->
                List(minOf(3, genres.length())) { genres.getString(it) }.joinToString(" / ").ifBlank { null }
            }).joinToString("    ·    ")
        val background = if ((item.optJSONArray("BackdropImageTags")?.length() ?: 0) > 0)
            "$base/Items/${id.encoded()}/Images/Backdrop/0?MaxWidth=1280&Quality=85" else null
        return Video(id, title, "$base/Items/${id.encoded()}/Images/Primary?MaxWidth=300&Quality=85",
            item.text("Type") == "Series", data?.optBoolean("IsFavorite") == true,
            (data?.optLong("PlaybackPositionTicks") ?: 0L).coerceAtLeast(0) / 10000, versions,
            item.text("Overview"), meta, background, item.text("SeriesId").ifBlank { null },
            item.text("SeasonId").ifBlank { null }, duration, data?.optBoolean("Played") == true)
    }

    fun folders(series: String? = null): List<Folder> {
        val path = when {
            series != null -> "/Shows/${series.encoded()}/Seasons?UserId=$userId"
            account.jellyfin -> "/UserViews?UserId=$userId"
            else -> "/Users/$userId/Views?UserId=$userId"
        }
        val items = request(path).getJSONArray("Items")
        return List(items.length()) {
            val item = items.getJSONObject(it)
            Folder(item.getString("Id"), item.getString("Name"))
        }
    }

    fun browse(query: Query): Page {
        val path = when {
            query.seriesId != null -> "/Shows/${query.seriesId.encoded()}/Episodes?UserId=$userId" +
                (query.season?.let { "&SeasonId=${it.encoded()}" } ?: "")
            query.resume -> (if (account.jellyfin) "/UserItems/Resume" else "$itemsPath/Resume") +
                "?UserId=$userId&MediaTypes=Video"
            else -> buildString {
                append("$itemsPath?UserId=$userId&Recursive=true&IncludeItemTypes=${query.type}")
                append("&SortBy=${query.sort}&SortOrder=${if (query.descending) "Descending" else "Ascending"}")
                query.folder?.let { append("&ParentId=${it.encoded()}") }
                query.search?.let { append("&SearchTerm=${it.encoded()}") }
                val filters = listOfNotNull(if (query.favorites) "IsFavorite" else null, query.filter)
                if (filters.isNotEmpty()) append("&Filters=" + filters.joinToString(","))
            }
        }
        val start = query.startItem?.let { "&StartItemId=${it.encoded()}" } ?: ""
        val result = request("$path$start&Fields=Overview,Genres&EnableUserData=true&StartIndex=${query.offset}&Limit=30")
        val items = result.getJSONArray("Items")
        val videos = List(items.length()) { video(items.getJSONObject(it)) }
        return Page(videos, videos.isNotEmpty() && query.offset + videos.size < result.optInt("TotalRecordCount"))
    }

    fun details(id: String): Video {
        val result = request("$itemsPath?UserId=$userId&Ids=${id.encoded()}&Fields=MediaSources,MediaStreams,Overview,Genres&EnableUserData=true&Limit=1")
        val item = result.getJSONArray("Items").optJSONObject(0)
        if (item == null || item.text("Id") != id) throw ServerError("媒体已不可用，请刷新列表")
        return video(item)
    }

    fun setFavorite(video: Video, favorite: Boolean) {
        val legacy = "/Users/$userId/FavoriteItems/${video.id.encoded()}"
        val path = if (account.jellyfin) "/UserFavoriteItems/${video.id.encoded()}" else legacy
        val body = if (favorite) JSONObject() else null
        try {
            request(path, body, !favorite)
        } catch (error: ServerError) {
            if (!account.jellyfin || error.status !in listOf(404, 405)) throw error
            request(legacy, body, !favorite)
        }
    }

    fun report(stream: Stream, event: Event, positionMs: Long, paused: Boolean) {
        val body = JSONObject().put("ItemId", stream.itemId).put("MediaSourceId", stream.sourceId)
            .put("PositionTicks", positionMs.coerceAtLeast(0) * 10000)
        if (stream.sessionId.isNotBlank()) body.put("PlaySessionId", stream.sessionId)
        if (event != Event.STOP) {
            body.put("PlayMethod", stream.method).put("IsPaused", paused).put("CanSeek", true)
                .put("AudioStreamIndex", stream.audio).put("SubtitleStreamIndex", stream.subtitle)
        }
        if (event == Event.PROGRESS) body.put("EventName", "timeupdate")
        request("/Sessions/Playing${event.path}", body)
    }

    fun playback(
        video: Video,
        transcode: Boolean,
        audioCodecs: String,
        baselineOnly: Boolean = false,
        sourceId: String? = null,
        audio: Int? = null, subtitle: Int? = null, bitrate: Int = 6000000
    ): Stream {
        val direct = JSONObject().put("Type", "Video").put("Container", "mp4,m4v,mkv,mov,ts")
            .put("VideoCodec", "h264").put("AudioCodec", audioCodecs)
        val hls = JSONObject().put("Type", "Video").put("Context", "Streaming")
            .put("Protocol", "hls").put("Container", "ts").put("VideoCodec", "h264")
            .put("AudioCodec", "aac").put("MaxAudioChannels", "2")
        val profile = JSONObject().put("Name", "CovePlayer TV")
            .put("DirectPlayProfiles", if (transcode) JSONArray() else JSONArray().put(direct))
            .put("TranscodingProfiles", JSONArray().put(hls))
        if (baselineOnly) {
            // 同时约束直放和转码，避免服务端重新编码成旧解码器不支持的 High Profile。
            val limits = JSONArray()
                .put(JSONObject().put("Property", "VideoProfile").put("Condition", "EqualsAny")
                    .put("Value", "baseline|constrained baseline").put("IsRequired", true))
            for ((property, value) in mapOf("Width" to "720", "Height" to "480")) {
                limits.put(JSONObject().put("Property", property).put("Condition", "LessThanEqual")
                    .put("Value", value).put("IsRequired", true))
            }
            val avc = JSONObject().put("Type", "Video").put("Codec", "h264").put("Conditions", limits)
            profile.put("CodecProfiles", JSONArray().put(avc))
        }
        val body = JSONObject().put("UserId", userId).put("DeviceProfile", profile)
            .put("EnableDirectPlay", !transcode).put("EnableDirectStream", !transcode)
            .put("AllowVideoStreamCopy", !transcode).put("AllowAudioStreamCopy", !transcode)
            .put("EnableTranscoding", true).put("MaxStreamingBitrate", if (transcode) bitrate else 80000000)
        audio?.let { body.put("AudioStreamIndex", it) }
        subtitle?.let { body.put("SubtitleStreamIndex", it) }
        val selection = if (sourceId == null) "" else {
            body.put("MediaSourceId", sourceId)
            "&MediaSourceId=${sourceId.encoded()}"
        }
        val result = try {
            request("/Items/${video.id.encoded()}/PlaybackInfo?UserId=$userId$selection", body)
        } catch (error: ServerError) {
            if (sourceId != null && error.status == 404) throw ServerError("所选版本已不可用，请重新选择")
            throw error
        }
        val sources = result.optJSONArray("MediaSources") ?: JSONArray()
        val options = List(sources.length()) { sources.getJSONObject(it) }
            .filter { sourceId == null || it.text("Id") == sourceId }
        if (sourceId != null && options.isEmpty()) throw ServerError("所选版本已不可用，请重新选择")
        val directSource = options.firstOrNull {
            !transcode && (it.optBoolean("SupportsDirectPlay") ||
                (it.optBoolean("SupportsDirectStream") && it.text("DirectStreamUrl").isNotBlank()))
        }
        val source = directSource ?: options.firstOrNull { it.text("TranscodingUrl").isNotBlank() }
            ?: throw ServerError(if (sourceId != null) "所选版本无法播放，请检查转码权限或选择其他版本"
                else "服务器未提供可用的播放地址，请检查转码权限")
        val useHls = directSource == null
        val mediaPath = if (useHls) source.getString("TranscodingUrl") else
            source.text("DirectStreamUrl").ifBlank {
                "$base/Videos/${video.id.encoded()}/stream?Static=true&MediaSourceId=${source.getString("Id").encoded()}"
            }
        // 服务端可能在播放地址中回填令牌，统一改用认证头。
        val query = mediaPath.substringAfter('?', "").split('&').filterNot {
            it.substringBefore('=').equals("api_key", ignoreCase = true)
        }.joinToString("&")
        val path = mediaPath.substringBefore('?') + if (query.isEmpty()) "" else "?$query"
        val url = when {
            URI(path).isAbsolute -> path
            origin.path.isNotEmpty() && path.startsWith("${origin.path}/") -> origin.resolve(path).toString()
            else -> "$base/${path.trimStart('/')}"
        }
        if (!sameServer(url)) throw ServerError("仅支持同一 HTTPS 服务器的媒体地址")
        val required = source.optJSONObject("RequiredHttpHeaders") ?: JSONObject()
        val extra = required.keys().asSequence().associateWith { required.getString(it) }
        val method = when {
            useHls -> "Transcode"
            source.optBoolean("SupportsDirectPlay") -> "DirectPlay"
            else -> "DirectStream"
        }
        return Stream(url, extra + headers, useHls || url.substringBefore('?').endsWith(".m3u8"),
            video.id, source.getString("Id"), result.text("PlaySessionId"), method, video.positionMs,
            audio ?: source.optInt("DefaultAudioStreamIndex").takeUnless { source.isNull("DefaultAudioStreamIndex") },
            subtitle ?: source.optInt("DefaultSubtitleStreamIndex").takeUnless { source.isNull("DefaultSubtitleStreamIndex") })
    }
}
