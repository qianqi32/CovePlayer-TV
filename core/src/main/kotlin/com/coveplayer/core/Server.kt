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
    val blocksRetry get() = status == 401 || status == 403 || status == 429
    val routeFailure get() = !blocksRetry && (html || status in listOf(301, 302, 307, 308, 404, 405, 501))
}

class Account(val address: String, val deviceId: String, val userId: String, val name: String,
              val token: String, val jellyfin: Boolean, val serverId: String = "",
              val serverName: String = "", val avatarTag: String? = null,
              val originAddress: String = "", val fnos: Boolean = false) {
    val displayName get() = serverName.ifBlank { URI(address).host }
    val rootAddress get() = originAddress.ifBlank { address }
}

data class DomainRoute(val name: String, val url: String)

data class Video(val id: String, val title: String, val poster: String, val series: Boolean,
            val favorite: Boolean, val positionMs: Long, val sources: List<Version>,
            val overview: String, val metadata: String, val background: String?,
            val seriesId: String?, val seasonId: String?, val durationMs: Long, val played: Boolean,
            val credits: List<Person> = emptyList(), val chapters: List<Chapter> = emptyList(),
            val seriesName: String = "", val seasonNumber: Int = 0, val episodeNumber: Int = 0,
            val canDownload: Boolean = true, val tvdbId: Int = 0, val tmdbId: Int = 0,
            val logo: String? = null, val year: String = "", val genres: String = "",
            val communityRating: Double? = null, val premiereDate: String = "", val kind: String = "",
            val trickplay: Map<String, List<TrickplayTile>> = emptyMap(),
            val episodeCount: Int = 0, val officialRating: String = "", val imdbId: String = "",
            val lastPlayed: String = "", val originalTitle: String = "")
data class TrickplayTile(val width: Int, val height: Int, val columns: Int, val rows: Int,
                         val count: Int, val intervalMs: Int) {
    val valid get() = width in 1..1280 && height in 1..720 && columns in 1..64 && rows in 1..64 &&
        width * columns <= 8192 && height * rows <= 8192 && count in 1..200_000 && intervalMs > 0
}
data class Person(val id: String, val name: String, val role: String = "", val bio: String = "",
             val photo: String? = null, val tmdbId: Int = 0) {
    override fun toString() = if (role.isBlank()) name else "$name  ·  $role"
}
data class Chapter(val name: String, val startMs: Long, val marker: String)
class MediaSegment(val intro: Boolean, val startMs: Long, val endMs: Long)
data class Track(val index: Int, val label: String, val language: String = "", val codec: String = "")
data class Version(val id: String, val name: String, val audio: List<Track>, val subtitles: List<Track>,
              val format: String = "", val bitrate: Long = 0, val resolution: String = "",
              val range: String = "", val codec: String = "", val fps: Double = 0.0)
data class Folder(val id: String, val name: String, val collectionType: String = "", val image: String? = null)
data class Query(val title: String = "最近添加", val search: String? = null,
            val favorites: Boolean = false, val seriesId: String? = null, val offset: Int = 0,
            val folder: String? = null, val season: String? = null, val resume: Boolean = false,
            val type: String = "Movie,Series,Episode", val sort: String = "DateCreated",
            val descending: Boolean = true, val filter: String? = null, val home: Boolean = false,
            val startItem: String? = null, val detail: String? = null, val settings: Boolean = false,
            val similar: String? = null, val genre: String? = null, val year: String? = null,
            val person: String? = null, val showResume: Boolean = true, val airDate: String? = null,
            val nextUp: Boolean = false, val playlist: String? = null,
            val resources: Boolean = false, val folderPicker: Boolean = false, val searchPage: Boolean = false,
            val mediaWall: Boolean = false)
data class Page(val videos: List<Video>, val hasMore: Boolean, val total: Int = videos.size)
data class ExternalSubtitle(val index: Int, val label: String, val url: String, val language: String? = null)
data class ExternalAudio(val index: Int, val label: String, val url: String, val language: String? = null)data class RemoteSubtitle(val id: String, val name: String, val provider: String, val language: String,
                         val format: String, val comment: String)
enum class DolbyVisionBaseLayer(val label: String) {
    HDR10("HDR10"), HDR10_PLUS("HDR10+"), HLG("HLG"), SDR("SDR")
}

data class DolbyVisionInfo(val profile: Int?, val baseLayer: Boolean?, val enhancementLayer: Boolean?,
                           val rpu: Boolean?, val compatibilityId: Int?, val rangeType: String) {
    fun compatibleLayer(): DolbyVisionBaseLayer? {
        if (baseLayer == false || (profile != null && profile !in 7..8) ||
            rangeType.equals("DOVIInvalid", true)) return null
        return when {
            rangeType.equals("DOVIWithHDR10Plus", true) -> DolbyVisionBaseLayer.HDR10_PLUS
            rangeType.equals("DOVIWithHDR10", true) || profile == 7 || compatibilityId in setOf(1, 6) ->
                DolbyVisionBaseLayer.HDR10
            rangeType.equals("DOVIWithHLG", true) || compatibilityId == 4 -> DolbyVisionBaseLayer.HLG
            rangeType.equals("DOVIWithSDR", true) || compatibilityId == 2 -> DolbyVisionBaseLayer.SDR
            else -> null
        }
    }
}
class Stream(val url: String, val headers: Map<String, String>, val hls: Boolean,
             val itemId: String, val sourceId: String, val sessionId: String, val method: String,
             val positionMs: Long, val audio: Int?, val subtitle: Int?,
             val externalSubtitles: List<ExternalSubtitle> = emptyList(),
             val externalAudios: List<ExternalAudio> = emptyList(),
             val dolbyVision: DolbyVisionInfo? = null,
             val dolbyVisionBaseLayer: DolbyVisionBaseLayer? = null, val discImage: Boolean = false,
             val discPlaylist: Boolean = false, val discDirectory: Boolean = false,
             val strm: Boolean = false, val canRetryDolbyVisionBaseLayer: Boolean = false, val live: Boolean = false) {
    @Volatile var redirected = false
    @Volatile var activeKernel: String? = null
}

enum class Event(val path: String) { START(""), PROGRESS("/Progress"), STOP("/Stopped") }

private fun String.encoded() = URLEncoder.encode(this, "UTF-8").replace("+", "%20")
private fun JSONObject.text(key: String) = if (isNull(key)) "" else getString(key)

private fun JSONObject.dolbyVision(): DolbyVisionInfo? {
    val descriptor = listOf(text("Profile"), text("VideoRangeType"), text("CodecTag"), text("Codec"))
        .joinToString(" ").lowercase()
    val dvProfile = optInt("DvProfile", -1).takeIf { it > 0 }
        ?: Regex("""dv(?:he|h1)\.(\d+)""").find(descriptor)?.groupValues?.get(1)?.toIntOrNull()
    if (dvProfile == null && !descriptor.contains("dolby vision") && !descriptor.contains("dolbyvision") &&
        !descriptor.contains("dovi") &&
        !descriptor.contains("dvhe") && !descriptor.contains("dvh1") &&
        !Regex("""\bdv(?:[0-9.]+|[_a-z]+)?\b""").containsMatchIn(descriptor)) return null
    fun flag(name: String): Boolean? = when (text(name).lowercase()) {
        "1", "true" -> true
        "0", "false" -> false
        else -> null
    }
    return DolbyVisionInfo(dvProfile, flag("BlPresentFlag") ?: flag("DvBlPresentFlag"),
        flag("ElPresentFlag") ?: flag("DvElPresentFlag"), flag("RpuPresentFlag") ?: flag("DvRpuPresentFlag"),
        optInt("DvBlSignalCompatibilityId", -1).takeIf { it >= 0 }, text("VideoRangeType"))
}

class Server(address: String, private val deviceId: String, private val transport: Transport,
             private val allowLanHttp: () -> Boolean = { false }) {
    private val recent = RecentSources()
    fun clearPlaybackCache() = recent.clear()
    @Volatile private var base = address.trim().trimEnd('/')
    val origin = HttpsOrigin(base, allowLanHttp)
    private val client = "MediaBrowser Client=\"CovePlayer TV\", Device=\"Android TV\", " +
        "DeviceId=\"$deviceId\", Version=\"0.1.0\""
    lateinit var account: Account
        private set
    private val userId get() = account.userId.encoded()
    var headers = mapOf("Authorization" to client, "X-Emby-Authorization" to client,
        "X-Emby-Client" to "CovePlayer TV", "X-Emby-Device-Name" to "Android TV",
        "X-Emby-Device-Id" to deviceId, "X-Emby-Client-Version" to "0.1.0")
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
    private fun <T> withEmbyRoute(retryBadRequest: Boolean = false, negotiation: Boolean = false, action: (String) -> T): T {
        val original = base
        try {
            return action(original)
        } catch (error: ServerError) {
            val retry = error.routeFailure || retryBadRequest && error.status == 400 ||
                negotiation && error.status != null && !error.blocksRetry
            if (!retry || original.endsWith("/emby", true) ||
                (::account.isInitialized && account.jellyfin)) throw error
        }
        val candidate = "$original/emby"
        val result = action(candidate)
        base = candidate
        if (::account.isInitialized) {
            account = Account(base, deviceId, account.userId, account.name, account.token, account.jellyfin,
                account.serverId, account.serverName, account.avatarTag, account.originAddress, account.fnos)
        }
        return result
    }

    fun signIn(name: String, password: String, jellyfinHint: Boolean = false) {
        val detected = checkNativeEntry()
        if (jellyfinHint || detected?.optString("ProductName")?.contains("Jellyfin", true) == true)
            headers = headers + ("X-Emby-Language" to "zh-cn")
        fun authenticate(address: String): JSONObject {
            val url = "$address/Users/AuthenticateByName"
            val credentials = JSONObject().put("Username", name.trim()).put("Pw", password)
            return try {
                transport.request(url, headers, credentials, false)
            } catch (error: ServerError) {
                if (error.status != 400 && error.status != 422) throw error
                val lowercase = JSONObject().put("username", name.trim()).put("pw", password)
                transport.request(url, headers, lowercase, false)
            }
        }
        val result = try {
            withEmbyRoute(action = ::authenticate)
        } catch (error: ServerError) {
            if (error.status == 401) throw ServerError("用户名或密码错误 · ${error.message}", status = 401)
            if (jellyfinHint && base.endsWith("/emby", true) && error.routeFailure) {
                val stripped = base.dropLast(5).trimEnd('/')
                authenticate(stripped).also { base = stripped }
            } else throw error
        }
        val user = result.getJSONObject("User")
        val id = user.text("Id")
        val token = result.text("AccessToken")
        if (token.isBlank() || id.isBlank()) throw ServerError("登录响应缺少会话信息")
        // 与 CovePlayer 一致，登录后再识别服务类型。部分 Emby 代理未开放公开信息接口。
        val info = detected ?: optionalInfo { transport.request("$base/System/Info/Public",
            headers + mapOf("X-Emby-Token" to token), null, false) }
        val jellyfin = info?.text("ProductName")?.takeIf { it.isNotBlank() }
            ?.contains("Jellyfin", ignoreCase = true) ?: jellyfinHint
        val serverId = result.text("ServerId").ifBlank { user.text("ServerId") }.ifBlank { info?.text("Id").orEmpty() }
        restore(Account(base, deviceId, id, user.text("Name").ifBlank { name.trim() }, token, jellyfin, serverId,
            info?.text("ServerName").orEmpty().trim(), user.text("PrimaryImageTag"), fnos = info?.isFn() == true))
    }

    fun restore(saved: Account) {
        val token = saved.token
        if (token.isBlank() || saved.userId.isBlank()) throw ServerError("登录响应缺少会话信息")
        recent.clear()
        account = saved
        origin.embyStreams = !saved.jellyfin && !saved.fnos
        headers = (headers - "X-Emby-Language") + mapOf("Authorization" to "$client, Token=\"$token\"", "X-Emby-Token" to token) +
            if (saved.jellyfin) mapOf("X-Emby-Language" to "zh-cn") else emptyMap()
    }

    internal fun authenticatedMediaUrl(url: String): String {
        if (!sameServer(url) || account.token.isBlank()) return url
        val uri = try { URI(url) } catch (_: java.net.URISyntaxException) { return url }
        val query = uri.rawQuery.orEmpty()
        if (query.split('&').any {
                java.net.URLDecoder.decode(it.substringBefore('='), "UTF-8").replace("_", "").equals("apikey", true)
            }) return url
        val key = if (account.jellyfin) "ApiKey" else "api_key"
        val suffix = "$key=${account.token.encoded()}"
        return url.substringBefore('#') + (if (uri.rawQuery == null) "?" else if (query.isEmpty()) "" else "&") + suffix +
            url.substringAfter('#', "").let { if (it.isBlank()) "" else "#$it" }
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

    fun verifySession() {
        val user = request("/Users/$userId")
        if (user.text("Id") != account.userId) throw ServerError("会话身份不匹配")
    }

    fun verifyRoute(): String {
        val id = withEmbyRoute { address ->
            transport.request("$address/System/Info/Public", headers, null, false)
        }.text("Id")
        if (id.isBlank()) throw ServerError("服务器未提供线路标识")
        if (account.serverId.isNotBlank() && id != account.serverId) throw ServerError("服务器标识不匹配")
        return id
    }

    // 对齐原版 emby_ext_domains：读取服务器下发的多节点列表，失败时静默返回空列表。
    fun discoverRoutes(): List<DomainRoute> {
        if (account.jellyfin) return emptyList()
        fun extensionUrl(raw: String): String {
            val clean = raw.trim().trimEnd('/')
            val root = if (clean.endsWith("/emby", true)) clean else "$clean/emby"
            return "$root/System/Ext/ServerDomains"
        }
        val candidates = listOf(account.rootAddress, account.address).map { it.trim().trimEnd('/') }.distinct()
        for (root in candidates) {
            val data = try {
                val result = transport.request(extensionUrl(root), mapOf("X-Emby-Token" to account.token), null, false)
                if (!result.optBoolean("ok")) continue
                result.optJSONArray("data") ?: continue
            } catch (_: ServerError) {
                continue
            } catch (_: IOException) {
                continue
            } catch (_: JSONException) {
                continue
            } catch (_: IllegalArgumentException) {
                continue
            }
            val routes = mutableListOf<DomainRoute>()
            val seen = mutableSetOf<String>()
            for (index in 0 until data.length()) {
                val item = data.optJSONObject(index) ?: continue
                val name = item.text("name").trim()
                val rawUrl = item.text("url").trim()
                if (name.isEmpty() || rawUrl.isEmpty()) continue
                val uri = try { URI(rawUrl) } catch (_: java.net.URISyntaxException) { continue }
                val scheme = uri.scheme?.lowercase() ?: continue
                if (scheme !in listOf("http", "https") || uri.host.isNullOrBlank() ||
                    uri.userInfo != null || uri.query != null || uri.fragment != null) continue
                val normalized = rawUrl.trimEnd('/')
                if (runCatching { HttpsOrigin(normalized, allowLanHttp) }.isFailure) continue
                if (seen.add(normalized)) routes.add(DomainRoute(name, normalized))
            }
            if (routes.isNotEmpty()) return routes
        }
        return emptyList()
    }

    fun openRoute(candidateUrl: String, expectedServerId: String): Server {
        val target = candidateUrl.trim().trimEnd('/')
        val serverId = expectedServerId.ifBlank { account.serverId }
        val next = Server(target, deviceId, transport, allowLanHttp)
        next.restore(Account(target, deviceId, account.userId, account.name, account.token, account.jellyfin,
            serverId, account.serverName, account.avatarTag, account.rootAddress, account.fnos))
        next.verifyRoute()
        return next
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
                }, track.text("Language"), track.text("Codec"))
            }
            val video = (0 until streams.length()).asSequence().map { streams.getJSONObject(it) }
                .firstOrNull { it.text("Type").equals("Video", true) }
            val width = video?.optInt("Width") ?: 0
            val height = video?.optInt("Height") ?: 0
            val bitrate = source.optLong("Bitrate").takeIf { it > 0 } ?: video?.optLong("BitRate") ?: 0L
            val bitrateText = if (bitrate > 0) {
                if (bitrate >= 1_000_000L) "%.1f Mbps".format(bitrate / 1_000_000.0) else "${bitrate / 1000} kbps"
            } else null
            val audio = tracks("Audio")
            val format = listOfNotNull(
                if (width > 0 && height > 0) "${width}×$height" else null,
                bitrateText,
                video?.text("Codec")?.uppercase(), video?.text("VideoRangeType"),
                source.text("Container").uppercase(), audio.firstOrNull()?.label
            ).filter { it.isNotBlank() }.joinToString("  ·  ")
            Version(source.getString("Id"), source.text("Name").ifBlank { "版本 ${index + 1}" },
                audio, tracks("Subtitle"), format, bitrate, when {
                    width >= 7600 || height >= 4200 -> "8K"
                    width >= 3800 || height >= 2100 -> "4K"
                    width >= 1900 || height >= 1040 -> "1080P"
                    height > 0 -> "${height}P"
                    else -> ""
                }, when {
                    video?.dolbyVision() != null -> "DV"
                    video?.text("VideoRangeType").orEmpty().contains("HDR", true) || video?.text("VideoRange").equals("HDR", true) -> "HDR"
                    else -> "SDR"
                }, video?.text("Codec").orEmpty().uppercase(),
                video?.optDouble("RealFrameRate", video.optDouble("AverageFrameRate", 0.0)) ?: 0.0)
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
            series.isNotBlank() -> image(series, "Primary", 450, "")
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
            Person(personId, name, role, photo = photo, tmdbId = person.optJSONObject("ProviderIds")?.optInt("Tmdb") ?: 0)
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
        val isSeries = item.text("Type") == "Series"
        val episodeCount = if (isSeries) {
            item.optInt("RecursiveItemCount", 0).coerceAtLeast(0)
        } else 0
        return Video(id, title, poster,
            isSeries, data?.optBoolean("IsFavorite") == true,
            (data?.optLong("PlaybackPositionTicks") ?: 0L).coerceAtLeast(0) / 10000, versions,
            item.text("Overview"), meta, background, series.ifBlank { null },
            item.text("SeasonId").ifBlank { null }, duration, data?.optBoolean("Played") == true, credits, timeline,
            item.text("SeriesName"), item.optInt("ParentIndexNumber"), item.optInt("IndexNumber"),
            item.optBoolean("CanDownload", true), item.optJSONObject("ProviderIds")?.optInt("Tvdb") ?: 0,
            item.optJSONObject("ProviderIds")?.optInt("Tmdb") ?: 0, logo, year, genres,
            item.optDouble("CommunityRating").takeIf { it > 0 && it <= 10 }, item.text("PremiereDate").take(10),
            item.text("Type"), item.optJSONObject("Trickplay")?.let(::trickplay).orEmpty(), episodeCount,
            item.text("OfficialRating"), item.optJSONObject("ProviderIds")?.text("Imdb").orEmpty(),
            data?.text("LastPlayedDate").orEmpty(), item.text("OriginalTitle"))
    }

    private fun trickplay(sources: JSONObject): Map<String, List<TrickplayTile>> = buildMap {
        for (source in sources.keys().asSequence().take(32)) {
            val sizes = sources.optJSONObject(source) ?: continue
            val tiles = sizes.keys().asSequence().take(16).mapNotNull(sizes::optJSONObject).map {
                TrickplayTile(it.optInt("Width"), it.optInt("Height"), it.optInt("TileWidth"),
                    it.optInt("TileHeight"), it.optInt("ThumbnailCount"), it.optInt("Interval"))
            }.filter { it.valid }.toList()
            if (tiles.isNotEmpty()) put(source, tiles)
        }
    }

    fun previewUrl(itemId: String, sourceId: String, width: Int, tile: Int? = null): String {
        val path = "/Videos/${itemId.encoded()}"
        val source = sourceId.encoded()
        return if (tile == null) "$base$path/index.bif?Width=$width&MediaSourceId=$source"
        else "$base$path/Trickplay/$width/$tile.jpg?MediaSourceId=$source"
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
            val folderId = item.getString("Id")
            val primaryTag = item.optJSONObject("ImageTags")?.text("Primary").orEmpty()
            val backdropTag = item.optJSONArray("BackdropImageTags")?.optString(0).orEmpty()
            val cover = when {
                primaryTag.isNotBlank() -> "$base/Items/${folderId.encoded()}/Images/Primary?maxWidth=640&tag=${primaryTag.encoded()}"
                backdropTag.isNotBlank() -> "$base/Items/${folderId.encoded()}/Images/Backdrop/0?maxWidth=640&tag=${backdropTag.encoded()}"
                series == null -> "$base/Items/${folderId.encoded()}/Images/Primary?maxWidth=640"
                else -> null
            }
            Folder(folderId, item.getString("Name"),
                if (series == null) item.text("CollectionType").lowercase() else "", cover)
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
        val path = "/Persons?UserId=$userId&SearchTerm=${term.encoded()}&Limit=50&Fields=Overview,ProductionLocations,PremiereDate,EndDate,ProviderIds"
        val items = request(path).getJSONArray("Items")
        return List(items.length()) { i ->
            val person = items.getJSONObject(i)
            val locations = person.optJSONArray("ProductionLocations")
            val bio = listOf(person.text("PremiereDate").take(10), person.text("EndDate").take(10),
                locations?.optString(0).orEmpty(), person.text("Overview")).filter { it.isNotBlank() }.joinToString("\n")
            Person(person.getString("Id"), person.getString("Name"), bio = bio,
                tmdbId = person.optJSONObject("ProviderIds")?.optInt("Tmdb") ?: 0)
        }
    }

    fun suggestions(term: String): List<String> {
        val path = "$itemsPath?UserId=$userId&Recursive=true&IncludeItemTypes=Movie,Series&SearchTerm=${term.encoded()}&Limit=8"
        val items = request(path).getJSONArray("Items")
        return List(items.length()) { items.getJSONObject(it).getString("Name") }.distinct()
    }

    /** 读取媒体库汇总，供电视端统计页和工作台复用。 */
    fun libraryCounts(): Map<String, Int> {
        val path = if (account.jellyfin) "/Items/Counts?UserId=$userId" else
            "/Users/$userId/Items/Counts?UserId=$userId"
        return runCatching {
            val json = request(path)
            mapOf("movies" to json.optInt("MovieCount"), "series" to json.optInt("SeriesCount"),
                "episodes" to json.optInt("EpisodeCount"), "songs" to json.optInt("SongCount"),
                "albums" to json.optInt("AlbumCount"), "videos" to json.optInt("VideoCount"))
                .filterValues { it > 0 }
        }.getOrDefault(emptyMap())
    }

    fun adjacentEpisode(series: String, current: String, forward: Boolean): Video? {
        // 支持 StartItemId 的服务可以直接定位。忽略该参数的线路仍可通过分页查找。
        if (forward) {
            val page = try {
                browse(Query(seriesId = series, startItem = current), limit = 2)
            } catch (error: ServerError) {
                if (error.status !in listOf(400, 422)) throw error
                null
            }
            if (page?.videos?.firstOrNull()?.id == current) {
                page.videos.getOrNull(1)?.takeIf { it.id != current }?.let { return it }
            }
        }
        var previous: Video? = null
        for (page in episodePages(series)) for (episode in page.videos) {
            if (episode.id != current && forward && previous?.id == current) return episode
            if (!forward && episode.id == current) return previous
            previous = episode
        }
        return null
    }

    fun episodeToPlay(series: String): Video? {
        var first: Video? = null
        for (page in episodePages(series)) {
            if (first == null) first = page.videos.firstOrNull()
            val remaining = page.videos.filterNot { it.played }
            if (remaining.isNotEmpty()) {
                return remaining.firstOrNull { it.positionMs > 0 } ?: remaining.first()
            }
        }
        return first
    }

    private fun episodePages(series: String): Sequence<Page> = sequence {
        var offset = 0
        val visited = mutableSetOf<String>()
        do {
            val page = browse(Query(seriesId = series, offset = offset), limit = 50)
            val first = page.videos.firstOrNull() ?: break
            if (!visited.add(first.id)) throw ServerError("服务器重复返回相同的剧集页")
            yield(page)
            offset += page.videos.size
        } while (page.hasMore)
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

    fun matchEpisode(series: String, season: Int, episode: Int): Video? {
        val matches = episodePages(series).flatMap { it.videos.asSequence() }
            .filter { it.seasonNumber == season && it.episodeNumber == episode }.take(2).toList()
        return matches.singleOrNull()?.let { details(it.id) }
    }

    fun counterparts(video: Video): List<Video> {
        val ids = listOfNotNull(video.tmdbId.takeIf { it > 0 }?.let { "tmdb.$it" },
            video.tvdbId.takeIf { it > 0 }?.let { "tvdb.$it" }, video.imdbId.takeIf { it.isNotBlank() }?.let { "imdb.$it" })
        if (video.kind !in listOf("Movie", "Episode", "Series")) return emptyList()
        if (ids.isEmpty()) {
            if (video.kind == "Episode") return emptyList() // 分集通过剧名和季集号匹配。
            fun normalize(value: String) = value.lowercase().filter { it.isLetterOrDigit() }
            val terms = listOf(video.title, video.originalTitle).filter { normalize(it).isNotEmpty() }.distinct()
            val names = terms.map(::normalize)
            return terms.flatMap { term ->
                val rows = request("$itemsPath?UserId=$userId&Recursive=true&IncludeItemTypes=${video.kind}" +
                    "&SearchTerm=${term.encoded()}&Fields=OriginalTitle,ProductionYear,MediaSources,MediaStreams&Limit=30").getJSONArray("Items")
                List(rows.length()) { this.video(rows.getJSONObject(it)) }
            }.distinctBy { it.id }.filter { other ->
                other.kind == video.kind && (video.year.isBlank() || other.year.isBlank() || video.year == other.year) &&
                    (normalize(other.title) in names || normalize(other.originalTitle) in names)
            }
        }
        val path = "$itemsPath?UserId=$userId&Recursive=true&IncludeItemTypes=${video.kind}" +
            "&AnyProviderIdEquals=${ids.joinToString(",").encoded()}&Fields=ProviderIds,MediaSources,MediaStreams,SeriesName,ParentIndexNumber,IndexNumber&Limit=30&EnableUserData=true"
        val items = request(path).getJSONArray("Items")
        return List(items.length()) { this.video(items.getJSONObject(it)) }.filter { other ->
            other.kind == video.kind && (video.kind != "Episode" || video.seasonNumber == other.seasonNumber && video.episodeNumber == other.episodeNumber) &&
                (video.tmdbId > 0 && video.tmdbId == other.tmdbId || video.tvdbId > 0 && video.tvdbId == other.tvdbId ||
                    video.imdbId.isNotBlank() && video.imdbId == other.imdbId)
        }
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
            "Overview,Genres,ImageTags,BackdropImageTags,ProductionYear,CommunityRating,OfficialRating,ProviderIds,RunTimeTicks,SeriesPrimaryImageTag,RecursiveItemCount,ChildCount"
        } else if (query.seriesId != null) {
            "Overview,Genres,SeriesName,SeriesId,SeasonId,ParentIndexNumber,IndexNumber,RunTimeTicks,ImageTags"
        } else "Overview,Genres,ProductionYear,CommunityRating,OfficialRating,ProviderIds,ImageTags,RecursiveItemCount,ChildCount"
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

    private fun JSONObject.isFn() = text("ProductName").let { it.contains("fnos", true) || "飞牛" in it }

    private fun checkNativeEntry(): JSONObject? {
        val uri = URI(base)
        val host = uri.host.lowercase().trimEnd('.')
        val warning = "未确认 Emby 兼容服务，暂不支持飞牛原生登录或 fnConnect，请填写兼容服务地址和端口"
        if (!uri.path.endsWith("/emby", true) && listOf("fnos.net", "5ddd.com").any { host == it || host.endsWith(".$it") })
            throw ServerError(warning)
        if (uri.port !in listOf(5666, 5667) && !uri.path.split('/').contains("v")) return null
        for (address in listOf(base, "$base/emby".takeUnless { base.endsWith("/emby", true) }).filterNotNull()) {
            val info = try {
                transport.request("$address/System/Info/Public", emptyMap(), null, false)
            } catch (error: ServerError) {
                if (error.blocksRetry) throw error
                continue
            } catch (_: JSONException) { continue }
            val product = info.text("ProductName")
            if (product.contains("Emby", true) || product.contains("Jellyfin", true) ||
                info.text("Id").isNotBlank() && info.text("ServerName").isNotBlank() &&
                (info.isFn() || info.text("Version").isNotBlank())) {
                base = address
                return info
            }
        }
        throw ServerError(warning)
    }

    fun publicInfo(): JSONObject = checkNativeEntry() ?: withEmbyRoute { address ->
        transport.request("$address/System/Info/Public", emptyMap(), null, false)
    }

    fun details(id: String): Video {
        val fields = "Fields=Overview,OriginalTitle,Genres,Taglines,People,Studios,ProductionLocations," +
            "PrimaryImageAspectRatio,ProductionYear,CommunityRating,RecursiveItemCount,CriticRating,OfficialRating," +
            "UserData,ImageTags,BackdropImageTags,ParentBackdropItemId,ParentBackdropImageTags,SeriesPrimaryImageTag," +
            "MediaSources,RunTimeTicks,SeriesId,SeasonId,SeriesName,IndexNumber,ParentIndexNumber,Path,ProviderIds,ExternalUrls,DateCreated"
        val key = id.encoded()
        fun get(url: String) = transport.request(url, headers, null, false)
        fun detail(address: String): JSONObject {
            val batch = "$address/Items?UserId=$userId&Ids=$key&EnableUserData=true&Limit=1&$fields"
            if (account.jellyfin) {
                val page = try {
                    get("$batch,MediaStreams,Chapters,PremiereDate,Trickplay")
                } catch (error: ServerError) {
                    if (error.status != 400) throw error
                    try {
                        get(batch)
                    } catch (retry: ServerError) {
                        if (retry.status != 400) throw retry
                        return get("$address/Items/$key?UserId=$userId&EnableUserData=true")
                    }
                }
                return page.optJSONArray("Items")?.optJSONObject(0)
                    ?: throw ServerError("媒体已不可用，请刷新列表")
            }
            // 部分兼容服不支持批量查询，或忽略 Ids 返回其他影片。
            if (!address.endsWith("/emby", true)) {
                try {
                    val first = get(batch).optJSONArray("Items")?.optJSONObject(0)
                    if (first != null && first.text("Id") == id) return first
                } catch (error: ServerError) {
                    if (error.blocksRetry) throw error
                }
            }
            val single = "$address/Users/$userId/Items/$key"
            return try {
                get("$single?$fields&EnableUserData=true")
            } catch (error: ServerError) {
                if (error.status != 400) throw error
                get("$single?EnableUserData=true")
            }
        }
        val item = withEmbyRoute(retryBadRequest = true) { address ->
            val result = detail(address)
            if (result.text("Id") != id) throw ServerError("服务器返回的媒体详情与所选影片不符")
            result
        }
        return video(item)
    }

    fun searchRemoteSubtitles(id: String, language: String): List<RemoteSubtitle> {
        val code = language.trim().lowercase()
        if (!Regex("^[a-z]{2,8}([_-][a-z]{2,8})?$").matches(code)) throw ServerError("字幕语言代码无效")
        val path = "/Items/${id.encoded()}/RemoteSearch/Subtitles/${code.encoded()}"
        val values = withEmbyRoute { address ->
            val response = transport.request(address + path, headers, null, false)
            response.optJSONArray("Items") ?: JSONArray()
        }
        return (0 until values.length()).mapNotNull { index ->
            val item = values.optJSONObject(index) ?: return@mapNotNull null
            val subtitleId = item.text("Id").trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val name = item.text("Name").ifBlank { item.text("Title") }.trim().take(160)
            if (name.isEmpty()) return@mapNotNull null
            RemoteSubtitle(subtitleId, name, item.text("ProviderName").trim().take(80),
                item.text("Language").ifBlank { code }.take(20), item.text("Format").trim().take(12),
                item.text("Comment").trim().take(240))
        }.distinctBy { it.id }
    }

    fun downloadRemoteSubtitle(id: String, subtitleId: String) {
        val safe = subtitleId.trim().takeIf { it.isNotEmpty() && it.length <= 256 && !it.contains('/') }
            ?: throw ServerError("字幕编号无效")
        val path = "/Items/${id.encoded()}/RemoteSearch/Subtitles/${safe.encoded()}"
        withEmbyRoute { address -> transport.request(address + path, headers, JSONObject(), false) }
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

    fun castPlayback(video: Video, sourceId: String?, audio: Int?, subtitle: Int?): Pair<Stream, String> {
        val stream = playback(video, transcode = true, audioCodecs = "aac",
            sourceId = sourceId, audio = audio, subtitle = subtitle)
        val address = URI(stream.url)
        val host = address.host.lowercase().removeSurrounding("[", "]").trimEnd('.')
        if (host == "localhost" || host.endsWith(".localhost") || host.startsWith("127.") ||
            host == "0.0.0.0" || host.contains(':') &&
            java.net.InetAddress.getByName(host).let { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress }) {
            throw ServerError("接收设备需要能直接访问服务器，请先切换到可达线路")
        }
        val mediaPath = URI(base).path.trimEnd('/') + "/Videos/${video.id}/"
        if (!stream.hls || stream.method != "Transcode" || !origin.allowsResource(stream.url) ||
            !sameServer(stream.url) || address.path != address.normalize().path ||
            !address.path.startsWith(mediaPath, ignoreCase = true) ||
            !address.path.endsWith(".m3u8", ignoreCase = true) ||
            stream.headers != headers) {
            throw ServerError("服务器未提供接收设备可直接读取的同源 HLS 转码流")
        }
        val auth = if (account.jellyfin) "ApiKey" else "api_key"
        val query = address.rawQuery.orEmpty().split('&').filter { parameter ->
            val name = java.net.URLDecoder.decode(parameter.substringBefore('='), "UTF-8")
            name.isNotBlank() && !name.replace("_", "").equals("apikey", ignoreCase = true)
        }
        val url = stream.url.substringBefore('#').substringBefore('?') + "?" +
            (query + "$auth=${account.token.encoded()}").joinToString("&")
        return stream to url
    }

    fun playback(
        video: Video,
        transcode: Boolean,
        audioCodecs: String,
        baselineOnly: Boolean = false,
        sourceId: String? = null,
        audio: Int? = null, subtitle: Int? = null, bitrate: Int = 6000000,
        videoCodecs: Set<String> = setOf("h264"),
        allowDolbyVision: (DolbyVisionInfo) -> Boolean = { "dolby-vision" in videoCodecs },
        dolbyVisionBaseLayer: (DolbyVisionInfo) -> DolbyVisionBaseLayer? = { null },
        allowDiscImage: Boolean = false, sourceOrder: String = "自动选择", nativeKernel: Boolean = false,
        fresh: Boolean = false
    ): Stream {
        // ISO 由现代版通过 UDF 随机读取，必须在设备档案中声明为可直放容器，
        // 否则 Emby/Jellyfin 可能在返回媒体源前就把镜像排除掉。
        val containers = if (nativeKernel) "mp4,mkv,webm,ts,mpegts,m2ts,m4v,mov,avi,flv,wmv,asf,rmvb,iso"
            else "mp4,m4v,mkv,mov,ts,webm,iso"
        val direct = JSONObject().put("Type", "Video").put("Container", containers)
            .put("VideoCodec", videoCodecs.joinToString(","))
            .put("AudioCodec", if (nativeKernel) "aac,mp3,opus,flac,vorbis,ac3,eac3,dts,truehd" else audioCodecs)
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
            if (transcode) append("&EnableDirectPlay=false&EnableDirectStream=false&AllowVideoStreamCopy=false")
            sourceId?.let { append("&MediaSourceId=${it.encoded()}") }
            audio?.let { append("&AudioStreamIndex=$it") }
            subtitle?.let { append("&SubtitleStreamIndex=$it") }
        }
        body.put("MediaSourceId", sourceId).put("AudioStreamIndex", audio).put("SubtitleStreamIndex", subtitle)
        val cacheable = !account.jellyfin && !transcode
        if (fresh) recent.remove(account, video.id)
        var reused = false
        fun fetch() = withEmbyRoute(retryBadRequest = true, negotiation = true) { address ->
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
        val result = try { fetch() } catch (error: IOException) {
            if (!cacheable || fresh) throw error
            val cached = recent.read(account, video.id, error) ?: throw error
            reused = true
            JSONObject().put("MediaSources", JSONArray().put(cached))
        }
        val sources = result.optJSONArray("MediaSources") ?: JSONArray()
        val options = List(sources.length()) { sources.getJSONObject(it) }
            .filter { sourceId == null || it.text("Id") == sourceId }
        if (sourceId != null && options.isEmpty()) throw ServerError("所选版本已不可用，请重新选择")
        if (options.isEmpty()) throw ServerError("服务器未返回媒体源")
        fun videoStream(source: JSONObject): JSONObject? {
            val streams = source.optJSONArray("MediaStreams") ?: return null
            return (0 until streams.length()).asSequence().mapNotNull { streams.optJSONObject(it) }
                .firstOrNull { it.text("Type").equals("Video", true) }
        }
        fun baseLayer(source: JSONObject, dv: DolbyVisionInfo): DolbyVisionBaseLayer? {
            val containers = source.text("Container").lowercase().split(',')
            if (baselineOnly || "hevc" !in videoCodecs ||
                containers.none { it in setOf("mkv", "mp4", "mov", "m4v") }) return null
            return dolbyVisionBaseLayer(dv)
        }
        fun isoImage(source: JSONObject) = source.text("VideoType").equals("Iso", true) ||
            source.text("Container").equals("iso", true) ||
            source.text("Path").substringBefore('?').endsWith(".iso", true)
        // 只探测服务器明确提供的同源 HTTP(S) 目录或直放 URL。
        // PlaybackInfo 中的本地文件路径无法从电视访问。
        fun bluRayDirectory(source: JSONObject): String? {
            if (!source.text("VideoType").equals("BluRay", true)) return null
            return sequenceOf("DirectStreamUrl", "Path").mapNotNull { field ->
                val path = runCatching { URI(source.text(field).trim()) }.getOrNull() ?: return@mapNotNull null
                if (path.rawPath.orEmpty().trimEnd('/').substringAfterLast('/').equals("BDMV", true) &&
                    path.path.orEmpty().split('/').none { it == "." || it == ".." || '\\' in it } &&
                    path.rawFragment == null && (path.isAbsolute || field == "DirectStreamUrl" && path.rawAuthority == null)) {
                    val url = if (path.isAbsolute) path.toString() else runCatching { mediaUrl(path.toString()) }.getOrNull()
                    url?.takeIf { sameServer(it) && origin.allowsResource(it) }
                } else null
            }.firstOrNull()
        }
        fun bluRayFile(source: JSONObject): Boolean {
            if (!source.text("VideoType").equals("BluRay", true)) return false
            val paths = listOf(source.text("DirectStreamUrl"), source.text("Path"), source.text("TranscodingUrl"))
            return paths.any {
                val path = it.substringBefore('?').substringBefore('#')
                path.endsWith(".m2ts", true) ||
                    path.endsWith(".mpls", true) && Regex("/BDMV/PLAYLIST/", RegexOption.IGNORE_CASE).containsMatchIn(path)
            }
        }
        val ordered = options.sortedByDescending { candidate ->
            val track = videoStream(candidate)
            val rate = candidate.optLong("Bitrate").takeIf { it > 0 } ?: track?.optLong("BitRate") ?: 0L
            when (sourceOrder) {
                "优先直放" -> if (candidate.optBoolean("SupportsDirectPlay")) 1L else 0L
                "优先高分辨率" -> track?.optLong("Width") ?: 0L
                "优先高码率" -> rate
                "优先低码率" -> if (rate > 0) -rate else Long.MIN_VALUE
                "优先 Dolby Vision" -> if (track?.dolbyVision()?.let(allowDolbyVision) == true) 1L else 0L
                "优先 HDR" -> if (track?.text("VideoRange")?.contains("HDR", true) == true) 1L else 0L
                else -> 0L
            }
        }
        val directSource = if (transcode) null else ordered.firstOrNull { source ->
            if (isoImage(source)) return@firstOrNull allowDiscImage
            val directory = bluRayDirectory(source) != null
            if (source.text("VideoType").equals("BluRay", true) && !directory && !bluRayFile(source)) return@firstOrNull false
            val video = videoStream(source)
            val codec = video?.text("Codec")?.lowercase()?.let(::normalizeCodec)
            val dv = video?.dolbyVision()
            val compatible = if (dv != null) !dv.rangeType.equals("DOVIInvalid", true) &&
                (allowDolbyVision(dv) || !directory && baseLayer(source, dv) != null)
                else codec.isNullOrBlank() || codec in videoCodecs
            val directUrl = source.text("DirectStreamUrl").isNotBlank()
            val canStream = directUrl && source.optBoolean("SupportsDirectStream", true)
            val method = source.text("DefaultPlayMethod")
            val reasons = (source.opt("TranscodingReasons") ?: source.opt("TranscodeReasons"))?.toString().orEmpty().lowercase()
            if (source.text("TranscodingUrl").isNotBlank() && (method.equals("Transcode", true) ||
                    listOf("videocodec", "videoprofile", "videolevel", "videobitrate", "videorange", "containerbitrate")
                        .any { it in reasons })) return@firstOrNull false
            // 部分服务省略能力标志和地址，只在已识别编码且没有转码地址时尝试静态流。
            val staticFallback = !baselineOnly && codec in videoCodecs && !source.has("SupportsDirectPlay") &&
                !directUrl && source.text("TranscodingUrl").isBlank()
            compatible && (directory || source.optBoolean("SupportsDirectPlay") || canStream || staticFallback ||
                method.equals("DirectPlay", true) || source.text("Protocol").equals("fnos", true))
        }
        val transcodingSource = ordered.firstOrNull { it.text("TranscodingUrl").isNotBlank() }
        if (!transcode && directSource == null) {
            val fallback = transcodingSource ?: options.first()
            if (videoStream(fallback)?.dolbyVision() != null || isoImage(fallback) ||
                fallback.text("VideoType").equals("BluRay", true)) {
                return playback(video, true, audioCodecs, baselineOnly, fallback.text("Id").ifBlank { sourceId },
                    audio, subtitle, bitrate, videoCodecs, allowDolbyVision, dolbyVisionBaseLayer)
            }
        }
        val source = directSource ?: transcodingSource
            ?: options.firstOrNull()?.takeIf { transcode }
            ?: throw ServerError(if (transcode) "服务器未返回转码地址，请使用自动画质和默认音轨"
                else "没有可直放的媒体源，服务器也未提供转码地址")
        val id = source.text("Id").ifBlank { video.id }
        val dv = videoStream(source)?.dolbyVision()
        val discImage = directSource != null && isoImage(source)
        val discDirectory = directSource?.let(::bluRayDirectory)
        val compatibleLayer = if (directSource != null && !discImage && discDirectory == null && dv != null)
            baseLayer(source, dv) else null
        val layer = compatibleLayer?.takeUnless { dv != null && allowDolbyVision(dv) }
        val method = when {
            directSource == null -> "Transcode"
            discImage || discDirectory != null -> "DirectPlay"
            layer == null && source.text("DirectStreamUrl").isNotBlank() -> "DirectStream"
            else -> "DirectPlay"
        }
        val fn = account.fnos || source.text("Protocol").equals("fnos", true)
        val mediaPath = discDirectory ?: when {
            method == "Transcode" -> source.text("TranscodingUrl").ifBlank {
                buildString {
                    append("/Videos/${video.id.encoded()}/master.m3u8?MediaSourceId=${id.encoded()}")
                    append("&DeviceId=${deviceId.encoded()}&VideoCodec=h264&AudioCodec=aac&AllowVideoStreamCopy=false")
                    audio?.let { append("&AudioStreamIndex=$it") }
                    subtitle?.let { append("&SubtitleStreamIndex=$it") }
                }
            }
            method == "DirectStream" -> source.getString("DirectStreamUrl")
            !fn && !discImage && (source.text("Path").startsWith("https://", true) ||
                source.text("Path").startsWith("http://", true)) -> source.getString("Path")
            else -> buildString {
                append(if (fn) "/emby/videos/${video.id.encoded()}/stream" else "/Videos/${video.id.encoded()}/stream")
                val container = source.text("Container").trim()
                val extension = if (discImage) "iso" else container.substringBefore(',')
                if (extension.matches(Regex("[a-zA-Z0-9]+"))) append("." + if (fn) extension.uppercase() else extension)
                append("?Static=true&MediaSourceId=${id.encoded()}&DeviceId=${deviceId.encoded()}")
                val tag = source.text("ETag")
                if (tag.isNotBlank()) append("&Tag=${tag.encoded()}")
            }
        }
        val url = (discDirectory ?: mediaUrl(mediaPath.trim())).let { resolved ->
            if (method != "Transcode" || dv == null || !sameServer(resolved)) resolved
            else {
                val beforeFragment = resolved.substringBefore('#')
                val query = beforeFragment.substringAfter('?', "").split('&').filter {
                    it.isNotBlank() && !it.substringBefore('=').equals("AllowVideoStreamCopy", true)
                }
                val fragment = resolved.substringAfter('#', "").let { if (it.isEmpty()) "" else "#$it" }
                beforeFragment.substringBefore('?') + "?" + (query + "AllowVideoStreamCopy=false").joinToString("&") + fragment
            }
        }
        val discPlaylist = directSource != null && source.text("VideoType").equals("BluRay", true) &&
            url.substringBefore('?').substringBefore('#').let { path ->
                path.endsWith(".mpls", true) && Regex("/BDMV/PLAYLIST/", RegexOption.IGNORE_CASE).containsMatchIn(path)
            }
        val required = source.optJSONObject("RequiredHttpHeaders") ?: JSONObject()
        val extra = required.keys().asSequence().filter { it.lowercase() in setOf("accept", "accept-language") }
            .associateWith { required.getString(it) }.filterValues { v -> v.all { it in ' '..'~' } && !v.contains(account.token) }
        val isHls = url.substringBefore('?').endsWith(".m3u8", true) ||
            (method == "Transcode" && source.text("TranscodingSubProtocol").ifBlank { "hls" }.equals("hls", true))
        val sourceStreams = source.optJSONArray("MediaStreams") ?: JSONArray()
        val externalSubtitles = (0 until sourceStreams.length()).mapNotNull { i ->
            val entry = sourceStreams.optJSONObject(i) ?: return@mapNotNull null
            if (!entry.text("Type").equals("Subtitle", true)) return@mapNotNull null
            val delivery = entry.text("DeliveryUrl")
            val deliveryExt = delivery.substringBefore('?').substringAfterLast('.', "").lowercase()
            val codec = entry.text("Codec").lowercase()
            val ext = when (deliveryExt.ifBlank { codec }) {
                "srt", "subrip" -> "srt"
                "vtt", "webvtt" -> "vtt"
                "ass", "ssa" -> "ass"
                else -> when (codec) {
                    "srt", "subrip" -> "srt"
                    "vtt", "webvtt" -> "vtt"
                    "ass", "ssa" -> "ass"
                    else -> return@mapNotNull null
                }
            }
            val subIndex = entry.optInt("Index", -1)
            if (subIndex < 0) return@mapNotNull null
            val subPath = delivery.ifBlank {
                "/Videos/${video.id.encoded()}/${id.encoded()}/Subtitles/$subIndex/0/Stream.$ext"
            }
            val subUrl = runCatching { authenticatedMediaUrl(mediaUrl(subPath.trim())) }.getOrNull() ?: return@mapNotNull null
            val lang = entry.text("Language").ifBlank { null }
            val label = entry.text("DisplayTitle").ifBlank {
                listOf("#$subIndex", lang.orEmpty(), codec).filter { it.isNotBlank() }.joinToString(" ")
            }
            ExternalSubtitle(subIndex, label, subUrl, lang)
        }
        val externalAudios = (0 until sourceStreams.length()).mapNotNull { i ->
            val entry = sourceStreams.optJSONObject(i) ?: return@mapNotNull null
            if (!entry.text("Type").equals("Audio", true)) return@mapNotNull null
            val delivery = entry.text("DeliveryUrl")
            if (!entry.optBoolean("IsExternal") || delivery.isBlank()) return@mapNotNull null
            val audioIndex = entry.optInt("Index", -1)
            if (audioIndex < 0) return@mapNotNull null
            val codec = entry.text("Codec").lowercase()
            val audioUrl = runCatching { authenticatedMediaUrl(mediaUrl(delivery.trim())) }.getOrNull() ?: return@mapNotNull null
            val lang = entry.text("Language").ifBlank { null }
            val label = entry.text("DisplayTitle").ifBlank {
                listOf("#$audioIndex", lang.orEmpty(), codec).filter { it.isNotBlank() }.joinToString(" ")
            }
            ExternalAudio(audioIndex, label, audioUrl, lang)
        }
        if (cacheable && !reused && directSource != null && !isHls && !source.optBoolean("IsInfiniteStream") &&
            source.text("LiveStreamId").isBlank()) recent.save(account, video.id, source)
        val authenticatedUrl = authenticatedMediaUrl(if (!isHls) origin.streamUrl(url) else url)
        val streamHeaders = if (sameServer(url)) extra + headers else extra
        return Stream(authenticatedUrl, streamHeaders, isHls,
            video.id, id, result.text("PlaySessionId"), method, video.positionMs,
            audio ?: source.optInt("DefaultAudioStreamIndex").takeUnless { source.isNull("DefaultAudioStreamIndex") },
            subtitle ?: source.optInt("DefaultSubtitleStreamIndex").takeUnless { source.isNull("DefaultSubtitleStreamIndex") },
            externalSubtitles, externalAudios, dv, layer, discImage, discPlaylist, discDirectory != null,
            source.optBoolean("IsRemote") || !sameServer(url) || url.substringBefore('?').endsWith(".strm", true) ||
                source.text("Container").equals("strm", true) ||
                source.text("Path").substringBefore('?').substringBefore('#').endsWith(".strm", true),
            canRetryDolbyVisionBaseLayer = compatibleLayer != null && layer == null,
            live = source.optBoolean("IsInfiniteStream") || source.text("LiveStreamId").isNotBlank())
    }

    private fun mediaUrl(path: String): String {
        val uri = try {
            URI(if (path.startsWith("//")) "${URI(base).scheme}:$path" else path)
        } catch (_: java.net.URISyntaxException) {
            throw ServerError("服务器返回的播放地址格式无效")
        }
        if (uri.isAbsolute) {
            if (uri.host == null || uri.userInfo != null || uri.scheme?.lowercase() !in setOf("http", "https"))
                throw ServerError("服务器返回的播放地址格式无效")
            if (!sameServer(uri.toString())) {
                if ((uri.path.orEmpty() + "?" + uri.query.orEmpty()).contains(account.token)) throw ServerError("跨域播放地址含服务器凭据")
                return uri.toString()
            }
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

    private fun normalizeCodec(codec: String): String = when (codec.lowercase().substringBefore('.')) {
        "h265", "hev1", "hvc1", "x265" -> "hevc"
        "avc", "avc1", "x264" -> "h264"
        else -> codec.lowercase()
    }
}
