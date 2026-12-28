package com.coveplayer.client

import com.coveplayer.core.Chapter
import com.coveplayer.core.Folder
import com.coveplayer.core.Page
import com.coveplayer.core.Person
import com.coveplayer.core.Track
import com.coveplayer.core.TrickplayTile
import com.coveplayer.core.Version
import com.coveplayer.core.Video
import org.json.JSONArray
import org.json.JSONObject

// 只保存客户端展示模型。原始响应可能带有临时播放地址、请求头或服务器文件路径。
internal data class MediaSnapshot(val page: Page = Page(emptyList(), false), val folders: List<Folder> = emptyList()) {
    fun encode(): String = JSONObject().apply {
        put("schema", SCHEMA)
        put("folders", JSONArray(folders.map {
            JSONObject().put("id", it.id).put("name", it.name).put("type", it.collectionType).put("image", it.image)
        }))
        put("more", page.hasMore)
        put("total", page.total)
        put("videos", JSONArray(page.videos.map { it.snapshot() }))
    }.toString()

    companion object {
        private const val SCHEMA = 2

        fun decode(value: String): MediaSnapshot {
            val data = JSONObject(value)
            // 旧视频快照缺少选轨指纹，交由 MediaCache 按缓存未命中重新拉取。
            if (data.optInt("schema") < SCHEMA && data.getJSONArray("videos").length() > 0) {
                throw org.json.JSONException("媒体快照需要更新")
            }
            val videos = data.list("videos") { it.video() }
            val folders = data.list("folders") {
                Folder(it.getString("id"), it.getString("name"), it.optString("type", ""), it.optional("image"))
            }
            return MediaSnapshot(Page(videos, data.getBoolean("more"), data.getInt("total")), folders)
        }
    }
}

private fun <T> JSONObject.list(key: String, read: (JSONObject) -> T): List<T> {
    val array = getJSONArray(key)
    return List(array.length()) { read(array.getJSONObject(it)) }
}

private fun Video.snapshot(): JSONObject {
    fun tracks(values: List<Track>) = JSONArray(values.map {
        JSONObject().put("index", it.index).put("label", it.label).put("language", it.language).put("codec", it.codec)
    })
    return JSONObject().apply {
        put("id", id).put("title", title).put("poster", poster).put("series", series)
        put("originalTitle", originalTitle)
        put("favorite", favorite).put("position", positionMs).put("played", played)
        put("overview", overview).put("metadata", metadata).put("background", background)
        put("seriesId", seriesId).put("seasonId", seasonId).put("duration", durationMs)
        put("seriesName", seriesName).put("season", seasonNumber).put("episode", episodeNumber)
        put("download", canDownload).put("tvdb", tvdbId).put("tmdb", tmdbId)
        put("logo", logo).put("year", year).put("genres", genres).put("rating", communityRating?.takeIf { it.isFinite() })
        put("classification", officialRating).put("imdb", imdbId)
        put("premiere", premiereDate).put("kind", kind).put("episodeCount", episodeCount)
        put("sources", JSONArray(sources.map {
            JSONObject().put("id", it.id).put("name", it.name).put("format", it.format)
                .put("resolution", it.resolution).put("bitrate", it.bitrate).put("range", it.range)
                .put("codec", it.codec).put("fps", it.fps.takeIf { fps -> fps.isFinite() } ?: 0.0)
                .put("audio", tracks(it.audio)).put("subtitles", tracks(it.subtitles))
        }))
        put("credits", JSONArray(credits.map {
            JSONObject().put("id", it.id).put("name", it.name).put("role", it.role).put("bio", it.bio).put("photo", it.photo).put("tmdbId", it.tmdbId)
        }))
        put("chapters", JSONArray(chapters.map {
            JSONObject().put("name", it.name).put("start", it.startMs).put("marker", it.marker)
        }))
        if (trickplay.isNotEmpty()) put("trickplay", JSONObject().apply {
            trickplay.forEach { (source, tiles) ->
                put(source, JSONArray(tiles.map {
                    JSONArray(listOf(it.width, it.height, it.columns, it.rows, it.count, it.intervalMs))
                }))
            }
        })
    }
}

private fun JSONObject.optional(key: String) = if (isNull(key)) null else getString(key)

private fun JSONObject.video(): Video {
    fun JSONObject.tracks(key: String) = list(key) {
        Track(it.getInt("index"), it.getString("label"), it.getString("language"), it.getString("codec"))
    }
    val previews = optJSONObject("trickplay")
    return Video(
        id = getString("id"), title = getString("title"), poster = getString("poster"), series = getBoolean("series"),
        originalTitle = getString("originalTitle"),
        favorite = getBoolean("favorite"), positionMs = getLong("position"), played = getBoolean("played"),
        overview = getString("overview"), metadata = getString("metadata"), background = optional("background"),
        seriesId = optional("seriesId"), seasonId = optional("seasonId"), durationMs = getLong("duration"),
        seriesName = getString("seriesName"), seasonNumber = getInt("season"), episodeNumber = getInt("episode"),
        canDownload = getBoolean("download"), tvdbId = getInt("tvdb"), tmdbId = getInt("tmdb"),
        logo = optional("logo"), year = getString("year"), genres = getString("genres"),
        communityRating = if (isNull("rating")) null else getDouble("rating"),
        officialRating = optString("classification"), imdbId = optString("imdb"),
        premiereDate = getString("premiere"), kind = getString("kind"), episodeCount = optInt("episodeCount", 0),
        sources = list("sources") {
            Version(it.getString("id"), it.getString("name"), it.tracks("audio"), it.tracks("subtitles"),
                it.getString("format"), it.getLong("bitrate"), it.getString("resolution"),
                it.getString("range"), it.getString("codec"), it.getDouble("fps"))
        },
        credits = list("credits") {
            Person(it.getString("id"), it.getString("name"), it.getString("role"), it.getString("bio"),
                it.optional("photo"), it.optInt("tmdbId"))
        },
        chapters = list("chapters") { Chapter(it.getString("name"), it.getLong("start"), it.getString("marker")) },
        trickplay = previews?.keys()?.asSequence()?.associateWith { source ->
            val entries = previews.getJSONArray(source)
            List(entries.length()) {
                val tile = entries.getJSONArray(it)
                TrickplayTile(tile.getInt(0), tile.getInt(1), tile.getInt(2), tile.getInt(3), tile.getInt(4), tile.getInt(5))
            }.filter { it.valid }
        }.orEmpty()
    )
}
