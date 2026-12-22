package com.coveplayer.client

import android.content.SharedPreferences
import com.coveplayer.core.Folder
import com.coveplayer.core.Query
import com.coveplayer.core.Video

internal enum class Section(val title: String, val wide: Boolean = false) {
    Navigation("导航"), Feature("推荐"), Resume("继续观看", true), Next("下一集", true),
    Libraries("我的媒体库"), LibraryShelves("各媒体库最新"),
    Movies("最新电影"), Series("最新剧集"), Episodes("最新单集", true), Favorites("我的收藏"),
    Playlists("播放列表"), Collections("合集"), More("更多");

    val height get() = when {
        wide -> 228
        this == Libraries -> 204
        this == More -> 110
        else -> 292
    }
}

// 对齐原版 CovePlayer 首页按真实媒体库类型过滤内容，跳过音乐/书籍/照片/直播。
internal fun folderItemTypes(collectionType: String): String? = when (collectionType.lowercase()) {
    "music", "books", "audiobooks", "photos", "livetv" -> null
    "movies" -> "Movie"
    "tvshows" -> "Series"
    "boxsets" -> "BoxSet"
    "playlists" -> "Playlist"
    else -> "Movie,Series"
}

internal class HomeRows(private val prefs: SharedPreferences) {
    private val defaults = Section.entries.filter { it.ordinal in Section.Resume.ordinal until Section.More.ordinal }
    private fun defaultVisible(row: Section) = row !in setOf(Section.Movies, Section.Series, Section.Episodes)
    val order: List<Section> get() {
        val saved = prefs.getString("rowOrder", "").orEmpty().split(',')
        return (saved.mapNotNull { id -> defaults.find { it.name == id } } + defaults).distinct()
    }
    fun visible(row: Section) = prefs.getBoolean("row-${row.name}", defaultVisible(row))

    fun edit(choose: (String, List<Pair<String, () -> Unit>>) -> Unit) {
        val rows = order
        choose("首页栏目", rows.mapIndexed { index, row ->
            "${row.title}   ·   ${if (visible(row)) "显示" else "隐藏"}" to {
                fun move(target: Int) {
                    val updated = rows.toMutableList()
                    updated.removeAt(index)
                    updated.add(target, row)
                    prefs.edit().putString("rowOrder", updated.joinToString(",") { it.name }).apply()
                    edit(choose)
                }
                val actions = mutableListOf<Pair<String, () -> Unit>>()
                actions.add((if (visible(row)) "隐藏" else "显示") to {
                    prefs.edit().putBoolean("row-${row.name}", !visible(row)).apply()
                    edit(choose)
                })
                if (index > 0) actions.add("上移" to { move(index - 1) })
                if (index < rows.lastIndex) actions.add("下移" to { move(index + 1) })
                choose(row.title, actions)
            }
        })
    }

    fun loadFolder(folder: Folder, library: Library, read: MediaCache.Read = library.cache.Read()): List<Video> {
        val types = folderItemTypes(folder.collectionType) ?: return emptyList()
        val query = Query(title = folder.name, folder = folder.id, type = types,
            sort = "DateCreated", descending = true, home = true)
        return read.browse(query, limit = 16).videos
    }

    fun load(row: Section, library: Library, read: MediaCache.Read = library.cache.Read()): List<Video> {
        val query = when (row) {
            Section.Resume -> return library.resume
            Section.Next -> {
                val next = read.browse(Query(nextUp = true), limit = 16).videos
                return if (visible(Section.Resume)) next.filterNot { video -> library.resume.any { it.id == video.id } } else next
            }
            Section.Movies -> Query(type = "Movie")
            Section.Series -> Query(type = "Series")
            Section.Episodes -> Query(type = "Episode")
            Section.Favorites -> Query(favorites = true)
            Section.Playlists -> Query(type = "Playlist")
            Section.Collections -> Query(type = "BoxSet")
            else -> return emptyList()
        }
        return if (query.type == library.query.type && row in listOf(Section.Movies, Section.Series, Section.Episodes)) {
            library.videos
        } else read.browse(query, limit = 16).videos
    }
}
