package com.coveplayer.client

import android.os.SystemClock
import com.coveplayer.core.ServerError
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

internal class Broadcast(val date: String, val season: Int, val number: Int, val title: String,
                         val show: String = "", val tmdbId: Int = 0, val episodeId: Int = 0) {
    val label: String get() {
        val prefix = if (season > 0) "第 $season 季 · " else ""
        val series = if (show.isEmpty()) "" else "$show · "
        return "$date   $series${prefix}第 $number 集   $title".trimEnd()
    }
}

internal class Programme(val id: Int, val title: String)

internal enum class TmdbShelf(val label: String, val endpoint: String, val type: String? = null, val filters: String = "") {
    Trending("本周热门", "trending/all/week"),
    Movies("热门电影", "movie/popular", "movie"),
    Series("热门剧集", "tv/popular", "tv"),
    Animation("热门动画", "discover/tv", "tv", "&with_genres=16&include_adult=false&sort_by=popularity.desc")
}

internal data class TmdbWork(val id: Int, val type: String, val title: String, val date: String, val overview: String) {
    val label get() = listOf(title, date.take(4), if (type == "movie") "电影" else "剧集")
        .filter { it.isNotBlank() }.joinToString(" · ")
}

internal data class TmdbPerson(val name: String, val profile: String, val works: List<TmdbWork>)

// 仅在用户打开对应的外部日历时请求，独立于媒体服务器的登录信息。
internal object BroadcastSchedule {
    private val client = http.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()
    private val lookup = client.newBuilder().followRedirects(true).followSslRedirects(false).build()
    private val lastRequest = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Suppress("DEPRECATION_ERROR")
    private fun get(host: String, path: String, traktId: String? = null, token: String? = null, baseUrl: String? = null): String {
        val wait = (lastRequest[host] ?: -550L) + 550L - SystemClock.elapsedRealtime()
        if (wait > 0) Thread.sleep(wait)
        lastRequest[host] = SystemClock.elapsedRealtime()
        val request = Request.Builder().url((baseUrl ?: ("https://" + host)) + path).header("Accept", "application/json")
        if (traktId != null) {
            require(host == "api.trakt.tv")
            request.header("Content-Type", "application/json").header("trakt-api-version", "2")
                .header("trakt-api-key", traktId)
        }
        if (token != null) {
            require(host == if (traktId != null) "api.trakt.tv" else "api.themoviedb.org")
            request.header("Authorization", "Bearer $token")
        }
        val transport = if (host == "api.tvmaze.com") lookup else client
        transport.newCall(request.build()).execute().use { response ->
            if (response.code() == 404) throw ServerError("$host 没有找到对应的剧集")
            if (response.code() != 200) throw ServerError("$host 日历请求失败（HTTP ${response.code()}）")
            val source = response.body()?.source() ?: throw ServerError("$host 日历响应为空")
            if (source.request(5L * 1024 * 1024 + 1)) throw ServerError("$host 日历数据过大")
            return source.readUtf8()
        }
    }

    private fun JSONObject.name(): String {
        val chinese = if (isNull("name_cn")) "" else optString("name_cn").trim()
        return chinese.ifEmpty { if (isNull("name")) "" else optString("name").trim() }
    }

    fun bangumiWeek(): Map<Int, List<Programme>> {
        val days = JSONArray(get("api.bgm.tv", "/calendar"))
        return (0 until days.length()).associate { index ->
            val day = days.getJSONObject(index)
            val weekday = day.getJSONObject("weekday").getInt("id")
            if (weekday !in 1..7) throw JSONException("星期无效")
            val items = day.getJSONArray("items")
            weekday to (0 until items.length()).mapNotNull { i ->
                val item = items.getJSONObject(i)
                val name = item.name()
                val id = item.optInt("id")
                if (id > 0 && name.isNotBlank()) Programme(id, name) else null
            }
        }.toSortedMap()
    }

    private val dayPattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

    fun bangumiTitle(id: Int): String {
        val subject = JSONObject(get("api.bgm.tv", "/v0/subjects/$id"))
        if (subject.optInt("type") != 2) throw ServerError("请填写动画条目 ID")
        return subject.name()
    }

    fun bangumiEpisodes(id: Int): List<Broadcast> {
        val episodes = mutableListOf<Broadcast>()
        var offset = 0
        do {
            val page = JSONObject(get("api.bgm.tv", "/v0/episodes?subject_id=$id&limit=100&offset=$offset"))
            val items = page.getJSONArray("data")
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val date = item.optString("airdate")
                val number = item.optInt("ep", item.optInt("sort"))
                if (item.optInt("type", -1) == 0 && number > 0 && dayPattern.matches(date)) {
                    episodes.add(Broadcast(date, 0, number, item.name(), episodeId = item.getInt("id")))
                }
            }
            offset += items.length()
            if (items.length() == 0) break
        } while (offset < page.getInt("total"))
        return episodes.sortedBy { it.date }
    }

    private class LocalTime {
        private val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)
        private val local = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        private val fraction = Regex("[.][0-9]+")

        fun parse(value: String): String? {
            val raw = value.replace(fraction, "").replace("Z", "+0000")
            val stamp = if (raw.length == 25 && raw[22] == ':') raw.removeRange(22, 23) else raw
            return timestamp.parse(stamp, java.text.ParsePosition(0))?.let { local.format(it) }
        }
    }

    fun trakt(day: String, clientId: String, token: String?, apiBase: String = "https://api.trakt.tv"): List<Broadcast> {
        val scope = if (token == null) "all" else "my"
        val items = JSONArray(get("api.trakt.tv", "/calendars/$scope/shows/$day/1?extended=full", clientId, token, apiBase))
        val time = LocalTime()
        return (0 until items.length()).mapNotNull { i ->
            val item = items.getJSONObject(i)
            val show = item.getJSONObject("show")
            val name = show.getString("title").trim()
            if (name.isEmpty()) return@mapNotNull null
            val episode = item.getJSONObject("episode")
            val date = time.parse(item.optString("first_aired")) ?: return@mapNotNull null
            val title = if (episode.isNull("title")) "" else episode.getString("title")
            Broadcast(date, episode.getInt("season"), episode.getInt("number"), title, name,
                show.optJSONObject("ids")?.optInt("tmdb") ?: 0)
        }.sortedBy { it.date }
    }

    private fun tmdb(path: String, token: String) =
        JSONObject(get("api.themoviedb.org", "/3/tv/$path?language=zh-CN", token = token))

    private fun works(items: JSONArray?, defaultType: String? = null): List<TmdbWork> =
        (0 until (items?.length() ?: 0)).mapNotNull { index ->
            val item = items?.optJSONObject(index) ?: return@mapNotNull null
            val type = defaultType ?: item.optString("media_type")
            val id = item.optInt("id")
            if (id <= 0 || item.optBoolean("adult") || type !in setOf("movie", "tv")) return@mapNotNull null
            val title = if (type == "movie") item.text("title").ifBlank { item.text("original_title") }
                else item.name().ifBlank { item.text("original_name") }
            if (title.isBlank()) return@mapNotNull null
            val date = item.text(if (type == "movie") "release_date" else "first_air_date")
            TmdbWork(id, type, title, date, item.text("overview"))
        }

    private fun JSONObject.text(key: String) = if (isNull(key)) "" else optString(key).trim()

    fun discover(shelf: TmdbShelf, token: String): List<TmdbWork> {
        val result = JSONObject(get("api.themoviedb.org", "/3/${shelf.endpoint}?language=zh-CN${shelf.filters}", token = token))
        return works(result.optJSONArray("results"), shelf.type)
    }

    fun person(id: Int, token: String): TmdbPerson {
        require(id > 0)
        val result = JSONObject(get("api.themoviedb.org",
            "/3/person/$id?language=zh-CN&append_to_response=combined_credits", token = token))
        val profile = listOf(result.text("birthday"), result.text("place_of_birth"), result.text("biography"))
            .filter { it.isNotBlank() }.joinToString("\n")
        val credits = result.optJSONObject("combined_credits")
        val works = (works(credits?.optJSONArray("cast")) + works(credits?.optJSONArray("crew")))
            .distinctBy { it.type to it.id }.sortedByDescending { it.date }
        return TmdbPerson(result.text("name"), profile, works)
    }

    fun seasons(id: Int, token: String): Map<Int, String> {
        val seasons = tmdb(id.toString(), token).getJSONArray("seasons")
        return (0 until seasons.length()).associate { index ->
            val item = seasons.getJSONObject(index)
            val number = item.getInt("season_number")
            number to item.name().ifEmpty { if (number == 0) "特别篇" else "第 $number 季" }
        }
    }

    fun season(id: Int, number: Int, token: String): List<Broadcast> {
        val episodes = tmdb("$id/season/$number", token).getJSONArray("episodes")
        return (0 until episodes.length()).map { i ->
            val item = episodes.getJSONObject(i)
            val day = item.optString("air_date").takeIf(dayPattern::matches) ?: "待定"
            Broadcast(day, number, item.getInt("episode_number"), item.name())
        }
    }

    fun localize(entry: Broadcast, token: String): Broadcast {
        val show = tmdb(entry.tmdbId.toString(), token).name().ifEmpty { entry.show }
        val episode = season(entry.tmdbId, entry.season, token).find { it.number == entry.number }
        return Broadcast(entry.date, entry.season, entry.number,
            episode?.title?.takeIf { it.isNotBlank() } ?: entry.title, show, entry.tmdbId)
    }

    fun tvmaze(tvdbId: Int): List<Broadcast> {
        val show = JSONObject(get("api.tvmaze.com", "/lookup/shows?thetvdb=$tvdbId"))
        val id = show.getInt("id")
        if (id <= 0) throw ServerError("TVmaze 剧集编号无效")
        val items = JSONArray(get("api.tvmaze.com", "/shows/$id/episodes"))
        val time = LocalTime()
        return (0 until items.length()).mapNotNull { i ->
            val item = items.getJSONObject(i)
            val season = item.optInt("season")
            val number = item.optInt("number")
            if (season <= 0 || number <= 0) return@mapNotNull null
            val date = time.parse(item.optString("airstamp"))
                ?: item.optString("airdate").takeIf(dayPattern::matches) ?: return@mapNotNull null
            Broadcast(date, season, number, item.name())
        }.sortedBy { it.date }
    }
}
