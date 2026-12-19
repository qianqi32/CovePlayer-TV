package com.coveplayer.core

import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

fun interface Transport {
    fun request(url: String, headers: Map<String, String>, body: JSONObject?, delete: Boolean): JSONObject
}

class ServerError(message: String, val status: Int? = null, val html: Boolean = false) : Exception(message) {
    val routeFailure get() = html || status in listOf(301, 302, 307, 308, 404, 405, 501)
}

class Account(val address: String, val deviceId: String, val userId: String, val name: String,
              val token: String, val jellyfin: Boolean, val serverId: String = "",
              val serverName: String = "", val avatarTag: String? = null) {
    val displayName get() = serverName.ifBlank { URI(address).host }
}

data class Video(val id: String, val title: String, val poster: String, val series: Boolean,
            val favorite: Boolean, val positionMs: Long, val sources: List<Version>,
            val overview: String, val metadata: String, val background: String?,
            val seriesId: String?, val seasonId: String?, val durationMs: Long, val played: Boolean,
            val credits: List<Person> = emptyList(), val chapters: List<Chapter> = emptyList(),
            val seriesName: String = "", val seasonNumber: Int = 0, val episodeNumber: Int = 0,
            val canDownload: Boolean = true, val tvdbId: Int = 0, val tmdbId: Int = 0,
            val logo: String? = null, val year: String = "", val genres: String = "",
            val communityRating: Double? = null, val premiereDate: String = "", val kind: String = "")
data class Person(val id: String, val name: String, val role: String = "", val bio: String = "",
             val photo: String? = null) {
    override fun toString() = if (role.isBlank()) name else "$name  ·  $role"
}
data class Chapter(val name: String, val startMs: Long, val marker: String)
class MediaSegment(val intro: Boolean, val startMs: Long, val endMs: Long)
data class Track(val index: Int, val label: String)
data class Version(val id: String, val name: String, val audio: List<Track>, val subtitles: List<Track>,
              val format: String = "")
data class Folder(val id: String, val name: String)
data class Query(val title: String = "最近添加", val search: String? = null,
            val favorites: Boolean = false, val seriesId: String? = null, val offset: Int = 0,
            val folder: String? = null, val season: String? = null, val resume: Boolean = false,
            val type: String = "Movie,Series,Episode", val sort: String = "DateCreated",
            val descending: Boolean = true, val filter: String? = null, val home: Boolean = false,
            val startItem: String? = null, val detail: String? = null, val settings: Boolean = false,
            val similar: String? = null, val genre: String? = null, val year: String? = null,
            val person: String? = null, val showResume: Boolean = true, val airDate: String? = null,
            val nextUp: Boolean = false, val playlist: String? = null,
            val resources: Boolean = false, val folderPicker: Boolean = false)
data class Page(val videos: List<Video>, val hasMore: Boolean, val total: Int = videos.size)
class Stream(val url: String, val headers: Map<String, String>, val hls: Boolean,
             val itemId: String, val sourceId: String, val sessionId: String, val method: String,
             val positionMs: Long, val audio: Int?, val subtitle: Int?)

enum class Event(val path: String) { START(""), PROGRESS("/Progress"), STOP("/Stopped") }

private fun String.encoded() = URLEncoder.encode(this, "UTF-8").replace("+", "%20")
private fun JSONObject.text(key: String) = if (isNull(key)) "" else getString(key)

class Server(address: String, private val deviceId: String, private val transport: Transport,
             allowLanHttp: () -> Boolean = { false }) {
    private var base = address.trim().trimEnd('/')
    val origin = HttpsOrigin(base, allowLanHttp)
    private val client = "MediaBrowser Client=\"CovePlayer TV\", Device=\"Android TV\", " +
        "DeviceId=\"$deviceId\", Version=\"0.1.0\""
    lateinit var account: Account
        private set
    private val userId get() = account.userId.encoded()
    var headers = mapOf("Authorization" to client, "X-Emby-Authorization" to client)
        private set

    fun sameServer(url: String) = origin.sameServer(url)

    fun downloadUrl(video: Video): String {
        if (!video.canDownload || request("/Users/$userId").optJSONObject("Policy")
                ?.optBoolean("EnableContentDownloading", true) == false) throw ServerError("服务器已禁用下载")
        return "$base/Items/${video.id.encoded()}/Download"
    }

    private fun request(path: String, body: JSONObject? = null, delete: Boolean = false) =
        transport.request(base + path, headers, body, delete)

    // 只对登录、媒体查询和播放协商探测路径，避免重发收藏、上报等写请求。
    private fun <T> withEmbyRoute(action: (String) -> T): T {
        try {
            return action(base)
        } catch (error: ServerError) {
            if (!error.routeFailure || base.endsWith("/emby", true) ||
                (::account.isInitialized && account.jellyfin)) throw error
        }
        val candidate = "$base/emby"
        val result = action(candidate)
        base = candidate
        if (::account.isInitialized) {
            account = Account(base, deviceId, account.userId, account.name, account.token, account.jellyfin,
                account.serverId, account.serverName, account.avatarTag)
        }
        return result
    }

    fun signIn(name: String, password: String, jellyfinHint: Boolean = false) {
        val result = withEmbyRoute { address ->
            val url = "$address/Users/AuthenticateByName"
            val credentials = JSONObject().put("Username", name.trim()).put("Pw", password)
            try {
                transport.request(url, headers, credentials, false)
            } catch (error: ServerError) {
                if (error.status != 400 && error.status != 422) throw error
                val lowercase = JSONObject().put("username", name.trim()).put("pw", password)
                transport.request(url, headers, lowercase, false)
            }
        }
        val user = result.getJSONObject("User")
        val id = user.text("Id")
        val token = result.text("AccessToken")
        if (token.isBlank() || id.isBlank()) throw ServerError("登录响应缺少会话信息")
        // 与 CovePlayer 一致，登录后再识别服务类型。部分 Emby 代理未开放公开信息接口。
        val info = optionalInfo { transport.request("$base/System/Info/Public", mapOf("X-Emby-Token" to token), null, false) }
        val jellyfin = info?.text("ProductName")?.takeIf { it.isNotBlank() }
            ?.contains("Jellyfin", ignoreCase = true) ?: jellyfinHint
        val serverId = result.text("ServerId").ifBlank { user.text("ServerId") }.ifBlank { info?.text("Id").orEmpty() }
        restore(Account(base, deviceId, id, user.text("Name").ifBlank { name.trim() }, token, jellyfin, serverId,
            info?.text("ServerName").orEmpty().trim(), user.text("PrimaryImageTag")))
    }

    fun restore(saved: Account) {
        val token = saved.token
        if (token.isBlank() || saved.userId.isBlank()) throw ServerError("登录响应缺少会话信息")
        account = saved
        headers = headers + mapOf("Authorization" to "$client, Token=\"$token\"", "X-Emby-Token" to token)
    }

    private fun optionalInfo(fetch: () -> JSONObject): JSONObject? = try {
        fetch()
    } catch (_: IOException) {
        null
    } catch (_: ServerError) {
        null
    } catch (_: JSONException) {
        null
    }

    // 旧账号未保存服名和头像标签，首次打开首页时按需补取。
    val homeName by lazy {
        account.serverName.ifBlank {
            optionalInfo { request("/System/Info/Public") }?.text("ServerName").orEmpty().trim()
        }.ifBlank { account.displayName }
    }

    val homeAvatar by lazy {
        val tag = account.avatarTag ?: optionalInfo { request("/Users/$userId") }?.text("PrimaryImageTag")
        tag?.takeIf { it.isNotBlank() }?.let { "$base/Users/$userId/Images/Primary?tag=${it.encoded()}" }
    }

    fun verifyRoute() {
        val id = request("/System/Info/Public").text("Id")
        if (id.isBlank()) throw ServerError("服务器未提供线路标识")
        if (account.serverId.isNotBlank() && id != account.serverId) throw ServerError("服务器标识不匹配")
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
            val video = (0 until streams.length()).asSequence().map { streams.getJSONObject(it) }
                .firstOrNull { it.text("Type").equals("Video", true) }
            val width = video?.optInt("Width") ?: 0
            val height = video?.optInt("Height") ?: 0
            val audio = tracks("Audio")
            val format = listOfNotNull(
                if (width > 0 && height > 0) "${width}×$height" else null,
                video?.text("Codec")?.uppercase(), video?.text("VideoRangeType"),
                source.text("Container").uppercase(), audio.firstOrNull()?.label
            ).filter { it.isNotBlank() }.joinToString("  ·  ")
            Version(source.getString("Id"), source.text("Name").ifBlank { "版本 ${index + 1}" },
                audio, tracks("Subtitle"), format)
        }
        val duration = item.optLong("RunTimeTicks") / 10000
        val year = item.text("ProductionYear")
        val genres = item.optJSONArray("Genres")?.let { values ->
            List(minOf(3, values.length())) { values.getString(it) }.joinToString(" / ")
        }.orEmpty()
        val meta = listOfNotNull(year.ifBlank { null },
            item.text("OfficialRating").ifBlank { null },
            if (duration >= 60000) "${duration / 60000} 分钟" else null,
            item.text("CommunityRating").takeIf { it.isNotBlank() }?.let { "★ $it" },
            genres.ifBlank { null }).joinToString("    ·    ")
        fun image(owner: String, type: String, height: Int, tag: String): String {
            val path = "$base/Items/${owner.encoded()}/Images/$type?maxHeight=$height"
            return if (tag.isBlank()) path else "$path&tag=${tag.encoded()}"
        }
        val tags = item.optJSONObject("ImageTags")
        val primary = tags?.text("Primary").orEmpty()
        val logoTag = tags?.text("Logo").orEmpty()
        val parentLogo = item.text("ParentLogoItemId")
        val logo = when {
            logoTag.isNotBlank() -> image(id, "Logo", 240, logoTag)
            parentLogo.isNotBlank() -> image(parentLogo, "Logo", 240, item.text("ParentLogoImageTag"))
            else -> null
        }
        val series = item.text("SeriesId")
        val seriesTag = item.text("SeriesPrimaryImageTag")
        val backdrop = item.optJSONArray("BackdropImageTags")?.optString(0).orEmpty()
        val parent = item.text("ParentBackdropItemId")
        val parentTag = item.optJSONArray("ParentBackdropImageTags")?.optString(0).orEmpty()
        val background = when {
            backdrop.isNotBlank() -> image(id, "Backdrop/0", 720, backdrop)
            parent.isNotBlank() && parentTag.isNotBlank() -> image(parent, "Backdrop/0", 720, parentTag)
            else -> null
        }
        val poster = when {
            primary.isNotBlank() -> image(id, "Primary", 450, primary)
            series.isNotBlank() && seriesTag.isNotBlank() -> image(series, "Primary", 450, seriesTag)
            else -> background ?: image(id, "Primary", 450, "")
        }
        val people = item.optJSONArray("People")
        val credits = (0 until (people?.length() ?: 0)).mapNotNull { index ->
            val person = people?.optJSONObject(index) ?: return@mapNotNull null
            val name = person.text("Name").trim().ifBlank { return@mapNotNull null }
            val role = person.text("Role").ifBlank {
                when (person.text("Type")) {
                    "Director" -> "导演"
                    "Actor" -> "演员"
                    "Writer" -> "编剧"
                    "Producer" -> "制片人"
                    else -> person.text("Type")
                }
            }
            val personId = person.text("Id")
            val tag = person.text("PrimaryImageTag")
            val photo = if (personId.isNotBlank() && tag.isNotBlank()) image(personId, "Primary", 180, tag) else null
            Person(personId, name, role, photo = photo)
        }
        val chapters = item.optJSONArray("Chapters")
        val timeline = (0 until (chapters?.length() ?: 0)).mapNotNull { index ->
            val chapter = chapters?.optJSONObject(index) ?: return@mapNotNull null
            val ticks = chapter.optLong("StartPositionTicks", -1)
            if (ticks < 0 || duration > 0 && ticks / 10000 >= duration) return@mapNotNull null
            val marker = when (chapter.text("MarkerType").trim().lowercase()) {
                "1", "introstart" -> "片头开始"
                "2", "introend" -> "片头结束"
                "3", "creditsstart" -> "片尾开始"
                else -> ""
            }
            val name = chapter.text("Name").trim().ifBlank { marker.ifBlank { "章节 ${index + 1}" } }
            Chapter(name, ticks / 10000, marker)
        }.sortedBy { it.startMs }
        return Video(id, title, poster,
            item.text("Type") == "Series", data?.optBoolean("IsFavorite") == true,
            (data?.optLong("PlaybackPositionTicks") ?: 0L).coerceAtLeast(0) / 10000, versions,
            item.text("Overview"), meta, background, series.ifBlank { null },
            item.text("SeasonId").ifBlank { null }, duration, data?.optBoolean("Played") == true, credits, timeline,
            item.text("SeriesName"), item.optInt("ParentIndexNumber"), item.optInt("IndexNumber"),
            item.optBoolean("CanDownload", true), item.optJSONObject("ProviderIds")?.optInt("Tvdb") ?: 0,
            item.optJSONObject("ProviderIds")?.optInt("Tmdb") ?: 0, logo, year, genres,
            item.optDouble("CommunityRating").takeIf { it > 0 && it <= 10 }, item.text("PremiereDate").take(10),
            item.text("Type"))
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

    fun filterValues(query: Query, years: Boolean): List<String> {
        val folder = query.folder?.let { "&ParentId=${it.encoded()}" }.orEmpty()
        val filters = request("/Items/Filters?UserId=$userId&Recursive=true&IncludeItemTypes=${query.type}$folder")
        val values = filters.optJSONArray(if (years) "Years" else "Genres") ?: return emptyList()
        val labels = List(values.length()) { values.optString(it) }.filter { it.isNotBlank() }.distinct()
        return if (years) labels.sortedDescending() else labels
    }

    fun people(term: String): List<Person> {
        val path = "/Persons?UserId=$userId&SearchTerm=${term.encoded()}&Limit=50&Fields=Overview,ProductionLocations,PremiereDate,EndDate"
        val items = request(path).getJSONArray("Items")
        return List(items.length()) { i ->
            val person = items.getJSONObject(i)
            val locations = person.optJSONArray("ProductionLocations")
            val bio = listOf(person.text("PremiereDate").take(10), person.text("EndDate").take(10),
                locations?.optString(0).orEmpty(), person.text("Overview")).filter { it.isNotBlank() }.joinToString("\n")
            Person(person.getString("Id"), person.getString("Name"), bio = bio)
        }
    }

    fun suggestions(term: String): List<String> {
        val path = "$itemsPath?UserId=$userId&Recursive=true&IncludeItemTypes=Movie,Series&SearchTerm=${term.encoded()}&Limit=8"
        val items = request(path).getJSONArray("Items")
        return List(items.length()) { items.getJSONObject(it).getString("Name") }.distinct()
    }

    fun adjacentEpisode(series: String, current: String, forward: Boolean): Video? {
        // StartItemId 可直接定位下一集。上一集需要保留前一页末项，兼容跨季和缺集。
        var query = Query(seriesId = series, startItem = if (forward) current else null)
        var previous: Video? = null
        var found = false
        do {
            val page = browse(query, limit = if (forward) 2 else 50)
            for (episode in page.videos) {
                if (found) return episode
                if (episode.id == current) {
                    if (!forward) return previous
                    found = true
                }
                previous = episode
            }
            query = query.copy(offset = query.offset + page.videos.size)
        } while (page.hasMore && !forward)
        return null
    }

    fun episodePage(series: String, current: Video): Pair<Int, Page> {
        val estimate = (current.episodeNumber - 1).coerceAtLeast(0) / 50 * 50
        fun load(offset: Int) = browse(Query(seriesId = series, offset = offset), limit = 50)
        val guessed = load(estimate)
        if (guessed.videos.any { it.id == current.id }) return estimate to guessed
        // 缺集、特别篇和跨季时按实际 ID 定位，不能把集号当作列表下标。
        var offset = 0
        do {
            val page = if (offset == estimate) guessed else load(offset)
            if (page.videos.any { it.id == current.id }) return offset to page
            offset += page.videos.size
        } while (page.hasMore)
        throw ServerError("剧集列表中未找到当前单集")
    }

    fun browse(query: Query, limit: Int = 30): Page {
        if (query.similar != null) {
            val path = "/Items/${query.similar.encoded()}/Similar?UserId=$userId&Limit=20&Fields=Overview,Genres,UserData,ImageTags"
            val items = request(path).getJSONArray("Items")
            return Page(List(items.length()) { video(items.getJSONObject(it)) }, false)
        }
        val path = when {
            query.seriesId != null -> "/Shows/${query.seriesId.encoded()}/Episodes?UserId=$userId" +
                (query.season?.let { "&seasonid=${it.encoded()}" } ?: "")
            query.nextUp -> "/Shows/NextUp?UserId=$userId"
            query.playlist != null -> "/Playlists/${query.playlist.encoded()}/Items?UserId=$userId"
            query.resume -> (if (account.jellyfin) "/UserItems/Resume" else "$itemsPath/Resume") +
                "?UserId=$userId&MediaTypes=Video"
            else -> buildString {
                append("$itemsPath?UserId=$userId&Recursive=true&IncludeItemTypes=${query.type}")
                append("&SortBy=${query.sort}&SortOrder=${if (query.descending) "Descending" else "Ascending"}")
                query.folder?.let { append("&ParentId=${it.encoded()}") }
                query.search?.let { append("&SearchTerm=${it.encoded()}") }
                query.person?.let { append("&PersonIds=${it.encoded()}") }
                query.airDate?.let { date ->
                    append("&MinPremiereDate=${date}T00:00:00Z&MaxPremiereDate=${date}T23:59:59.999Z")
                }
                query.genre?.let { append("&Genres=${it.encoded()}") }
                query.year?.let { append("&Years=${it.encoded()}") }
                val filters = listOfNotNull(if (query.favorites) "IsFavorite" else null, query.filter)
                if (filters.isNotEmpty()) append("&Filters=" + filters.joinToString(","))
            }
        }
        val start = query.startItem?.let { "&StartItemId=${it.encoded()}" } ?: ""
        val fields = if (query.home || query.resume) {
            "Overview,Genres,ImageTags,BackdropImageTags,ProductionYear,CommunityRating,RunTimeTicks,SeriesPrimaryImageTag"
        } else if (query.seriesId != null) {
            "Overview,Genres,SeriesName,SeriesId,SeasonId,ParentIndexNumber,IndexNumber,RunTimeTicks,ImageTags"
        } else "Overview,Genres"
        val page = "$path$start&Fields=$fields&EnableUserData=true&StartIndex=${query.offset}&Limit=$limit"
        val (items, total) = withEmbyRoute { address ->
            val result = transport.request(address + page, headers, null, false)
            result.getJSONArray("Items") to result.optInt("TotalRecordCount")
        }
        val videos = List(items.length()) { index ->
            val item = items.getJSONObject(index)
            if (query.airDate != null && item.text("PremiereDate").take(10) != query.airDate) {
                throw ServerError("服务器未按播出日期返回剧集")
            }
            video(item)
        }
        return Page(videos, videos.isNotEmpty() && query.offset + videos.size < total, maxOf(total, query.offset + videos.size))
    }

    fun details(id: String): Video {
        val fields = "Fields=MediaSources,MediaStreams,Overview,Genres,People,Chapters,ProviderIds,PremiereDate,ImageTags,BackdropImageTags&EnableUserData=true"
        val item = withEmbyRoute { address ->
            // Emya 的列表接口不按 Ids 过滤，直接读取用户的单条详情。
            if (!address.endsWith("/emby", true) || account.jellyfin) {
                val url = "$address/Items?UserId=$userId&Ids=${id.encoded()}&$fields&Limit=1"
                try {
                    val page = transport.request(url, headers, null, false)
                    val first = page.optJSONArray("Items")?.optJSONObject(0)
                    if (first != null && first.text("Id") == id) return@withEmbyRoute first
                } catch (error: ServerError) {
                    if (!error.routeFailure || account.jellyfin) throw error
                }
                if (account.jellyfin) throw ServerError("媒体已不可用，请刷新列表")
            }
            val url = "$address/Users/$userId/Items/${id.encoded()}?$fields"
            transport.request(url, headers, null, false)
        }
        if (item.text("Id") != id) throw ServerError("服务器返回的媒体详情与所选影片不符")
        return video(item)
    }

    fun mediaSegments(id: String): List<MediaSegment> {
        val path = if (account.jellyfin) "/MediaSegments/${id.encoded()}" else "/Items/${id.encoded()}/MediaSegments"
        val values = request(path).optJSONArray("Items") ?: return emptyList()
        return (0 until values.length()).mapNotNull { index ->
            val segment = values.optJSONObject(index) ?: return@mapNotNull null
            val intro = when (segment.text("Type").lowercase()) {
                "intro" -> true
                "outro" -> false
                else -> return@mapNotNull null
            }
            val start = segment.optLong("StartTicks", segment.optLong("StartPositionTicks", -1))
            val end = segment.optLong("EndTicks", segment.optLong("EndPositionTicks", -1))
            if (start < 0 || end / 10000 <= start / 10000) return@mapNotNull null
            MediaSegment(intro, start / 10000, end / 10000)
        }.sortedBy { it.startMs }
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

    fun setPlayed(video: Video, played: Boolean) {
        val id = video.id.encoded()
        val legacy = "/Users/$userId/PlayedItems/$id"
        if (!account.jellyfin) {
            // Emya 按 HTTP 方法判断已看状态，只有不支持 DELETE 的 Emby 才改用后缀。
            if (played) request(legacy, JSONObject()) else try {
                request(legacy, delete = true)
            } catch (error: ServerError) {
                if (error.status !in listOf(404, 405)) throw error
                request("$legacy/Delete", JSONObject())
            }
            return
        }
        val body = if (played) JSONObject() else null
        try {
            request("/UserPlayedItems/$id", body, !played)
        } catch (error: ServerError) {
            if (error.status !in listOf(404, 405)) throw error
            request(legacy, body, !played)
        }
    }

    fun hideFromResume(video: Video) {
        val id = video.id.encoded()
        if (account.jellyfin) {
            request("/UserItems/$id/UserData?userId=$userId", JSONObject().put("PlaybackPositionTicks", 0))
        } else {
            request("/Users/$userId/Items/$id/HideFromResume?Hide=true", JSONObject())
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
        audio: Int? = null, subtitle: Int? = null, bitrate: Int = 6000000,
        videoCodecs: Set<String> = setOf("h264")
    ): Stream {
        val direct = JSONObject().put("Type", "Video").put("Container", "mp4,m4v,mkv,mov,ts,webm")
            .put("VideoCodec", videoCodecs.joinToString(",")).put("AudioCodec", audioCodecs)
        val hls = JSONObject().put("Type", "Video").put("Context", "Streaming")
            .put("Protocol", "hls").put("Container", "ts").put("VideoCodec", "h264")
            .put("AudioCodec", "aac").put("MaxAudioChannels", "2")
        val profile = JSONObject().put("Name", "CovePlayer TV")
            .put("DirectPlayProfiles", if (transcode || videoCodecs.isEmpty()) JSONArray() else JSONArray().put(direct))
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
        val limit = if (transcode) bitrate else 80000000
        val body = JSONObject().put("UserId", account.userId)
            .put("AutoOpenLiveStream", true)
            .put("EnableDirectPlay", !transcode).put("EnableDirectStream", !transcode)
            .put("AllowVideoStreamCopy", !transcode).put("AllowAudioStreamCopy", !transcode)
            .put("EnableTranscoding", true).put("MaxStreamingBitrate", limit)
        val path = buildString {
            append("/Items/${video.id.encoded()}/PlaybackInfo?UserId=$userId&MaxStreamingBitrate=$limit")
            sourceId?.let { append("&MediaSourceId=${it.encoded()}") }
            audio?.let { append("&AudioStreamIndex=$it") }
            subtitle?.let { append("&SubtitleStreamIndex=$it") }
        }
        body.put("MediaSourceId", sourceId).put("AudioStreamIndex", audio).put("SubtitleStreamIndex", subtitle)
        val result = withEmbyRoute { address ->
            fun negotiate(payload: JSONObject): JSONObject? = try {
                transport.request(address + path, headers, payload, false)
            } catch (error: ServerError) {
                if (error.status !in listOf(400, 422, 500)) throw error
                null
            }
            // 与原版一致，仅在服务端拒绝请求体时逐步精简，保留选定版本和轨道。
            val minimal = JSONObject().put("UserId", account.userId).put("AutoOpenLiveStream", true)
                .put("MediaSourceId", sourceId)
            val full = JSONObject(body.toString()).put("DeviceProfile", profile)
            negotiate(full) ?: negotiate(body) ?: transport.request(address + path, headers, minimal, false)
        }
        val sources = result.optJSONArray("MediaSources") ?: JSONArray()
        val options = List(sources.length()) { sources.getJSONObject(it) }
            .filter { sourceId == null || it.text("Id") == sourceId }
        if (sourceId != null && options.isEmpty()) throw ServerError("所选版本已不可用，请重新选择")
        if (options.isEmpty()) throw ServerError("服务器未返回媒体源")
        val directSource = if (transcode) null else options.firstOrNull { source ->
            val streams = source.optJSONArray("MediaStreams") ?: JSONArray()
            val codec = (0 until streams.length()).asSequence().map { streams.getJSONObject(it) }
                .firstOrNull { it.text("Type").equals("Video", true) }?.text("Codec")?.lowercase()
            val compatible = codec.isNullOrBlank() || codec in videoCodecs
            val directUrl = source.text("DirectStreamUrl").isNotBlank()
            val canStream = source.optBoolean("SupportsDirectStream", true) && directUrl
            // 部分服务省略能力标志和地址，只在已识别编码且没有转码地址时尝试静态流。
            val staticFallback = !baselineOnly && codec in videoCodecs && !source.has("SupportsDirectPlay") &&
                !directUrl && source.text("TranscodingUrl").isBlank()
            compatible && (source.optBoolean("SupportsDirectPlay") || canStream || staticFallback)
        }
        val source = directSource ?: options.firstOrNull { it.text("TranscodingUrl").isNotBlank() }
            ?: throw ServerError(if (transcode) "服务器未返回转码地址，请使用自动画质和默认音轨"
                else "没有可直放的媒体源，服务器也未提供转码地址")
        val id = source.text("Id").ifBlank { video.id }
        val method = when {
            directSource == null -> "Transcode"
            source.text("DirectStreamUrl").isNotBlank() -> "DirectStream"
            else -> "DirectPlay"
        }
        val mediaPath = when {
            method == "Transcode" -> source.getString("TranscodingUrl")
            method == "DirectStream" -> source.getString("DirectStreamUrl")
            source.text("Path").startsWith("https://", true) ||
                origin.cleartext && sameServer(source.text("Path")) -> source.getString("Path")
            else -> buildString {
                append("/Videos/${video.id.encoded()}/stream")
                val container = source.text("Container").trim()
                if (container.matches(Regex("[a-zA-Z0-9]+"))) append(".$container")
                append("?Static=true&MediaSourceId=${id.encoded()}&DeviceId=${deviceId.encoded()}")
                val tag = source.text("ETag")
                if (tag.isNotBlank()) append("&Tag=${tag.encoded()}")
            }
        }
        val url = mediaUrl(mediaPath.trim())
        val required = source.optJSONObject("RequiredHttpHeaders") ?: JSONObject()
        val extra = required.keys().asSequence().associateWith { required.getString(it) }
        val isHls = url.substringBefore('?').endsWith(".m3u8", true) ||
            (method == "Transcode" && source.text("TranscodingSubProtocol").ifBlank { "hls" }.equals("hls", true))
        return Stream(url, extra + headers, isHls,
            video.id, id, result.text("PlaySessionId"), method, video.positionMs,
            audio ?: source.optInt("DefaultAudioStreamIndex").takeUnless { source.isNull("DefaultAudioStreamIndex") },
            subtitle ?: source.optInt("DefaultSubtitleStreamIndex").takeUnless { source.isNull("DefaultSubtitleStreamIndex") })
    }

    private fun mediaUrl(path: String): String {
        val uri = try {
            URI(if (path.startsWith("//")) "${URI(base).scheme}:$path" else path)
        } catch (_: java.net.URISyntaxException) {
            throw ServerError("服务器返回的播放地址格式无效")
        }
        if (uri.isAbsolute) {
            if (!origin.allowsResource(uri.toString())) {
                throw ServerError("播放地址须使用 HTTPS 或当前局域网服务器的 HTTP 地址")
            }
            if (!sameServer(uri.toString())) return uri.toString()
        }
        // 保留签名参数和线路选择，避免反向代理子路径及 /emby 重复拼接。
        val prefix = URI(base).rawPath
        val route = "/${uri.rawPath.trimStart('/')}"
        val root = when {
            route.startsWith("$prefix/", true) -> base.removeSuffix(prefix)
            prefix.endsWith("/emby", true) && route.startsWith("/emby/", true) -> base.dropLast(5)
            else -> base
        }
        return root + route + (uri.rawQuery?.let { "?$it" } ?: "")
    }
}
