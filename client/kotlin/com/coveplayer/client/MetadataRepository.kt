package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.coveplayer.core.Account
import com.coveplayer.core.Person
import com.coveplayer.core.ServerError
import com.coveplayer.core.Video
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

private fun JSONObject.field(name: String) = if (isNull(name)) "" else optString(name).trim()
private fun JSONArray.objects() = (0 until length()).asSequence().mapNotNull(::optJSONObject)
private fun String.encoded() = URLEncoder.encode(this, "UTF-8")

internal data class MetadataResult(val source: String, val title: String, val overview: String, val poster: String,
                                   val rating: Double?, val date: String, val genres: String, val people: List<String>) {
    fun fill(item: Video) = item.copy(
        title = item.title.ifBlank { title },
        overview = item.overview.ifBlank { overview },
        poster = item.poster.ifBlank { poster },
        communityRating = item.communityRating ?: rating,
        premiereDate = item.premiereDate.ifBlank { date },
        genres = item.genres.ifBlank { genres },
        credits = item.credits.ifEmpty { people.map { Person("", it) } }
    )

    fun text() = listOf(source, title, date, genres, rating?.let { "评分 %.1f".format(it) }.orEmpty(),
        overview, people.joinToString("、"), poster).filter { it.isNotBlank() }.joinToString("\n\n")

    fun json() = JSONObject().put("title", title).put("overview", overview).put("poster", poster)
        .put("rating", rating).put("releaseDate", date).put("genres", genres).put("people", JSONArray(people))

}

internal enum class MetadataSource(val label: String) {
    TMDB("TMDB"), DOUBAN("豆瓣"), IMDB("IMDb GraphQL"), TRAKT("Trakt"), ROTTEN("Rotten Tomatoes"), SEEKR("Seekr / 自定义");
    val endpointKey get() = "metadataEndpoint-$name"
    val enabledKey get() = "metadataEnabled-$name"

    fun enabled(prefs: SharedPreferences, services: CoveServices) = prefs.getBoolean(enabledKey,
        this == TMDB || this == IMDB || this == TRAKT && services.traktId(prefs) != null)

    companion object {
        fun order(prefs: SharedPreferences): List<MetadataSource> {
            val names = prefs.getString("metadataSources", "").orEmpty().split(',')
            return (names.mapNotNull { name -> entries.find { it.name == name } } + entries).distinct()
        }
    }
}

private class MetadataDatabase(context: Context) : SQLiteOpenHelper(context, "metadata-v1.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE metadata(owner TEXT NOT NULL, scope TEXT NOT NULL, media TEXT NOT NULL,
            source TEXT NOT NULL, saved INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(owner,scope,media,source))""")
        db.execSQL("CREATE INDEX metadata_saved ON metadata(owner,saved)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
}

internal class MetadataRepository(context: Context, private val account: Account?) {
    private val app = context.applicationContext
    private val services = CoveServices.get(app)
    private val prefs get() = PlaybackDatabase.get(app).preferences(account?.let { "tracks-${it.deviceId}" } ?: "localMedia")
    private val scope = account?.let { PlaybackDatabase.scope(it) }.orEmpty()

    companion object {
        private val client = http.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()
        private const val DAY = 86400000L
        private var database: MetadataDatabase? = null
        // 同一账号、影片及来源共用一次刷新，列表滚动时短暂抑制失败重试。
        private val refreshing = mutableSetOf<List<String>>()
        private val retryAfter = object : LinkedHashMap<List<String>, Long>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<String>, Long>?) = size > 256
        }

        @Synchronized private fun database(context: Context) =
            database ?: MetadataDatabase(context.applicationContext).also { database = it }

        fun clearAll(context: Context) {
            synchronized(refreshing) { retryAfter.clear() }
            val db = database(context).writableDatabase
            db.delete("metadata", null, null)
            db.execSQL("VACUUM")
        }

        fun clear(context: Context, owner: String) {
            synchronized(refreshing) { retryAfter.keys.removeAll { it.first() == owner } }
            database(context).writableDatabase.delete("metadata", "owner=?", arrayOf(owner))
        }
    }

    fun enrich(item: Video, cachedOnly: Boolean): Video {
        if (!(prefs.getBoolean("metadataAuto", services.tmdbToken != null) && item.kind in listOf("Movie", "Series")) ||
            (item.overview.isNotBlank() && item.poster.isNotBlank() && item.communityRating != null &&
                item.premiereDate.isNotBlank() && item.genres.isNotBlank() && item.credits.isNotEmpty())) return item
        return query(item, cachedOnly)?.fill(item) ?: item
    }

    fun rating(item: Video, source: MetadataSource): Double? {
        val settings = prefs
        if (!source.enabled(settings, services)) return null
        return query(item, !settings.getBoolean("metadataAuto", services.tmdbToken != null), source)?.rating?.takeIf { it > 0 }
    }

    fun query(item: Video, cachedOnly: Boolean = false, only: MetadataSource? = null): MetadataResult? {
        if (item.kind !in listOf("Movie", "Series")) return null
        val settings = prefs
        val db = database(app)
        val started = android.os.SystemClock.elapsedRealtime()
        var stale: MetadataResult? = null
        // Trakt 仅用于独立评分，不能抢占简介、海报等资料的来源顺序。
        val sources = if (only != null) listOf(only) else MetadataSource.order(settings).filter {
            it != MetadataSource.TRAKT && (it != MetadataSource.IMDB || settings.contains(it.endpointKey)) &&
                it.enabled(settings, services)
        }
        for (source in sources) {
            if (Thread.currentThread().isInterrupted) return null
            val account = checkNotNull(account)
            val args = arrayOf(account.deviceId, scope, item.id, source.name)
            val cached = runCatching {
                db.readableDatabase.rawQuery("SELECT saved,payload FROM metadata WHERE owner=? AND scope=? AND media=? AND source=?", args)
                    .use { if (it.moveToFirst()) it.getLong(0) to decode(source, JSONObject(it.getString(1))) else null }
            }.getOrNull()
            val current = cached?.second
            if (current != null) {
                val missingScore = only == MetadataSource.DOUBAN && current.rating == null
                if (!missingScore && System.currentTimeMillis() - cached.first in 0..7 * DAY) return current
                if (stale == null) stale = current
            }
            if (cachedOnly) continue
            if (android.os.SystemClock.elapsedRealtime() - started > 8000) continue
            val key = args.toList()
            val acquired = synchronized(refreshing) {
                val blocked = (retryAfter[key] ?: 0L) > android.os.SystemClock.elapsedRealtime()
                !blocked && refreshing.add(key)
            }
            if (!acquired) continue
            try {
                val result = try {
                    when (source) {
                        MetadataSource.TMDB -> tmdb(item, settings)
                        MetadataSource.DOUBAN -> douban(item, includeRating = only != null)
                        MetadataSource.IMDB -> imdb(item, settings)
                        MetadataSource.TRAKT -> trakt(item, settings)
                        else -> configured(item, source, settings)
                    }
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                } catch (_: Exception) {
                    null
                }
                if (result == null) {
                    synchronized(refreshing) { retryAfter[key] = android.os.SystemClock.elapsedRealtime() + 60_000 }
                    continue
                }
                if (Thread.currentThread().isInterrupted) return null
                runCatching {
                    synchronized(db) {
                        if (AccountDatabase.get(app).exists(account.deviceId)) {
                            val writable = db.writableDatabase
                            writable.execSQL("INSERT OR REPLACE INTO metadata(owner,scope,media,source,saved,payload) VALUES(?,?,?,?,?,?)",
                                arrayOf<Any?>(account.deviceId, scope, item.id, source.name, System.currentTimeMillis(), result.json().toString()))
                            val limit = if (app.reducedMemory()) 64 else 256
                            writable.execSQL("DELETE FROM metadata WHERE rowid IN (SELECT rowid FROM metadata WHERE owner=? AND scope=? ORDER BY saved DESC,rowid DESC LIMIT -1 OFFSET ?)",
                                arrayOf<Any>(account.deviceId, scope, limit))
                        }
                    }
                }
                if (only == MetadataSource.DOUBAN && result.rating == null) {
                    synchronized(refreshing) { retryAfter[key] = android.os.SystemClock.elapsedRealtime() + 3_600_000 }
                }
                return result
            } finally {
                synchronized(refreshing) { refreshing.remove(key) }
            }
        }
        return stale
    }

    private fun decode(source: MetadataSource, json: JSONObject): MetadataResult? {
        val poster = json.field("poster").takeIf { link ->
            runCatching { URI(link).let { it.scheme == "https" && it.host != null && it.userInfo == null } }.getOrDefault(false)
        }.orEmpty()
        val people = json.optJSONArray("people")?.let { array ->
            (0 until minOf(12, array.length())).mapNotNull { (array.opt(it) as? String)?.trim()?.take(120)?.takeIf(String::isNotEmpty) }
        }.orEmpty()
        val result = MetadataResult(source.label, json.field("title").take(240), json.field("overview").take(8192),
            poster.take(2048), json.optDouble("rating").takeIf { it in 0.0..10.0 }, json.field("releaseDate").take(24),
            json.field("genres").take(350), people)
        return result.takeIf { it.title.isNotBlank() || it.overview.isNotBlank() || it.poster.isNotBlank() ||
            it.rating != null || it.date.isNotBlank() || it.genres.isNotBlank() || it.people.isNotEmpty() }
    }

    @Suppress("DEPRECATION_ERROR")
    private fun fetch(request: Request): String = client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw ServerError("元数据请求失败（HTTP ${response.code()}）")
        val source = response.body()?.source() ?: throw ServerError("元数据响应为空")
        if (source.request(1024 * 1024L + 1)) throw ServerError("元数据响应过大")
        source.readUtf8()
    }

    private fun get(url: String) = Request.Builder().url(url).header("Accept", "application/json")

    private fun matches(item: Video, candidates: Sequence<JSONObject>, title: (JSONObject) -> Boolean,
                        year: (JSONObject) -> String): JSONObject? {
        val rows = candidates.filter(title).take(20).toList()
        if (rows.isEmpty()) return null
        val wantedYear = item.year.take(4)
        return if (wantedYear.isBlank()) rows.singleOrNull()
        else rows.firstOrNull { year(it).take(4) == wantedYear }
    }

    private fun tmdbRequest(path: String, settings: SharedPreferences): JSONObject? {
        val stored = settings.getString("tmdbToken", services.tmdbToken) ?: return null
        val token = if (settings.getBoolean("tmdbEncrypted", false)) TokenKey.decrypt("tmdb", stored) else stored
        return JSONObject(fetch(get("https://api.themoviedb.org/3$path")
            .header("Authorization", "Bearer $token").build()))
    }

    fun searchTitles(term: String, series: Boolean): List<Pair<Int, String>> {
        val kind = if (series) "tv" else "movie"
        val results = tmdbRequest("/search/$kind?query=${term.encoded()}&language=zh-CN", prefs)
            ?: throw ServerError("请先配置 TMDB")
        return results.getJSONArray("results").objects().map { row ->
            val name = row.field(if (series) "name" else "title")
            val year = row.field(if (series) "first_air_date" else "release_date").take(4)
            row.getInt("id") to "$name · $year"
        }.toList()
    }

    fun scrape(item: Video): JSONObject? {
        var id = 0
        var background = ""
        val result = tmdb(item, prefs) { row ->
            id = row.getInt("id")
            background = row.field("backdrop_path").takeIf { it.startsWith("/") }
                ?.let { "https://image.tmdb.org/t/p/w1280$it" }.orEmpty()
        } ?: return null
        return result.json().put("tmdb", id).put("background", background).put("year", result.date.take(4))
    }

    fun season(id: Int, number: Int): Map<Int, String> =
        tmdbRequest("/tv/$id/season/$number?language=zh-CN", prefs)?.getJSONArray("episodes")?.objects()
            ?.associate { it.getInt("episode_number") to it.field("name") }.orEmpty()

    private fun tmdb(item: Video, settings: SharedPreferences, onResult: ((JSONObject) -> Unit)? = null): MetadataResult? {
        val kind = if (item.series) "tv" else "movie"
        val id = item.tmdbId.takeIf { it > 0 } ?: run {
            val rows = tmdbRequest("/search/${kind}?query=${item.title.encoded()}&language=zh-CN", settings)?.optJSONArray("results") ?: return null
            val match = matches(item, rows.objects(), { row ->
                listOf("name", "title", "original_name", "original_title").any { row.field(it).equals(item.title, true) }
            }, { it.field(if (item.series) "first_air_date" else "release_date") }) ?: return null
            match.optInt("id").takeIf { it > 0 } ?: return null
        }
        val row = tmdbRequest("/$kind/$id?language=zh-CN&append_to_response=credits", settings) ?: return null
        onResult?.invoke(row)
        return decode(MetadataSource.TMDB, JSONObject()
            .put("title", row.field(if (item.series) "name" else "title"))
            .put("overview", row.field("overview")).put("rating", row.opt("vote_average"))
            .put("poster", row.field("poster_path").takeIf { it.startsWith("/") }?.let { "https://image.tmdb.org/t/p/w780${it}" })
            .put("releaseDate", row.field(if (item.series) "first_air_date" else "release_date"))
            .put("genres", row.optJSONArray("genres")?.objects()?.map { it.field("name") }?.joinToString(" / "))
            .put("people", JSONArray(row.optJSONObject("credits")?.optJSONArray("cast")?.objects()?.take(12)?.map { it.field("name") }?.toList().orEmpty())))
    }

    private fun trakt(item: Video, settings: SharedPreferences): MetadataResult? {
        val service = services.traktService(settings)
        val clientId = service.clientId.takeIf { it.isNotBlank() } ?: return null
        val id = item.imdbId.takeIf { it.matches(Regex("tt[0-9]+")) } ?: return null
        val kind = if (item.series) "shows" else "movies"
        val result = JSONObject(fetch(get(service.apiBase + "/" + kind + "/" + id + "/ratings")
            .header("trakt-api-version", "2").header("trakt-api-key", clientId).build()))
        if (result.optInt("votes") <= 0) return null
        return decode(MetadataSource.TRAKT, JSONObject().put("rating", result.opt("rating")))
    }

    private fun douban(item: Video, includeRating: Boolean): MetadataResult? {
        val rows = JSONArray(fetch(get("https://movie.douban.com/j/subject_suggest?q=${item.title.encoded()}").build()))
        val row = matches(item, rows.objects().filter { it.field("type") in listOf("", "movie", "tv") }, {
            it.field("title").equals(item.title, true) || it.field("sub_title").equals(item.title, true)
        }, { it.field("year") }) ?: return null
        val id = row.field("id").takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        val score = if (includeRating && id != null) {
            val html = fetch(get("https://movie.douban.com/subject/$id/").header("Accept", "text/html").build())
            Regex("""property=["']v:average["'][^>]*>\s*([0-9.]+)""").find(html)?.groupValues?.get(1)?.toDoubleOrNull()
        } else null
        return decode(MetadataSource.DOUBAN, JSONObject().put("rating", score)
            .put("title", row.field("title")).put("poster", row.field("img"))
            .put("releaseDate", row.field("year")))
    }

    @Suppress("DEPRECATION_ERROR")
    private fun imdb(item: Video, settings: SharedPreferences): MetadataResult? {
        val endpoint = settings.getString(MetadataSource.IMDB.endpointKey, null)
        if (endpoint == null) {
            val id = item.imdbId.takeIf { it.matches(Regex("tt[0-9]+")) } ?: return null
            val body = JSONObject().put("query", "query Rating(\$id: ID!) { title(id: \$id) { id ratingsSummary { aggregateRating } } }")
                .put("variables", JSONObject().put("id", id))
            val request = get("https://api.graphql.imdb.com/")
                .post(RequestBody.create(MediaType.parse("application/json"), body.toString())).build()
            val title = JSONObject(fetch(request)).optJSONObject("data")?.optJSONObject("title") ?: return null
            if (title.optString("id") != id) return null
            return decode(MetadataSource.IMDB, JSONObject().put("rating", title.optJSONObject("ratingsSummary")?.opt("aggregateRating")))
        }
        val query = "query Search(\$title: String!) { mainSearch(query: \$title, first: 10) { edges { node { entity { ... on Title { id titleText { text } originalTitleText { text } ratingsSummary { aggregateRating } releaseYear { year } } } } } } }"
        val body = JSONObject().put("query", query).put("variables", JSONObject().put("title", item.title))
        val reply = JSONObject(fetch(get(endpoint).post(RequestBody.create(MediaType.parse("application/json"), body.toString())).build()))
        val edges = reply.optJSONObject("data")?.optJSONObject("mainSearch")?.optJSONArray("edges") ?: return null
        val rows = edges.objects().mapNotNull { it.optJSONObject("node")?.optJSONObject("entity") }
        val row = if (item.imdbId.isNotBlank()) {
            rows.firstOrNull { it.field("id") == item.imdbId } ?: return null
        } else matches(item, rows, { candidate ->
            listOf("titleText", "originalTitleText").any { candidate.optJSONObject(it)?.field("text").equals(item.title, true) }
        }, { it.optJSONObject("releaseYear")?.field("year").orEmpty() }) ?: return null
        return decode(MetadataSource.IMDB, JSONObject().put("title", row.optJSONObject("titleText")?.field("text"))
            .put("rating", row.optJSONObject("ratingsSummary")?.opt("aggregateRating"))
            .put("releaseDate", row.optJSONObject("releaseYear")?.field("year")))
    }

    private fun configured(item: Video, source: MetadataSource, settings: SharedPreferences): MetadataResult? {
        val endpoint = settings.getString(source.endpointKey, null) ?: return null
        val separator = if ('?' in endpoint) '&' else '?'
        val url = endpoint + separator + "title=${item.title.encoded()}&year=${item.year.encoded()}" +
            "&type=${if (item.series) "tv" else "movie"}&tmdbId=${item.tmdbId}"
        return decode(source, JSONObject(fetch(get(url).build())))
    }
}
