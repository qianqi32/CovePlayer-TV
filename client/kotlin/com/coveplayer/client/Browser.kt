package com.coveplayer.client

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.widget.EditText
import com.coveplayer.core.Query
import com.coveplayer.core.Server
import com.coveplayer.core.ServerError
import com.coveplayer.core.Video

class Browser(
    private val activity: Activity,
    private val baselineOnly: () -> Boolean,
    private val render: (Library?, String) -> Unit
) {
    private val accounts = Accounts(activity.applicationContext)
    private class Place(val query: Query, val row: Int, val index: Int, val id: String?, val card: Boolean)
    private val history = mutableListOf<Place>()
    private val prefs = activity.getSharedPreferences("playback", Activity.MODE_PRIVATE)
    private val qualities = listOf("自动", "转码 · 6 Mbps", "转码 · 3 Mbps", "转码 · 1 Mbps")
    private val quality get() = prefs.getInt("quality", 0)
    private val autoNext get() = prefs.getBoolean("next", true)
    private var library: Library? = null
    var restoring = true
        private set
    private var refreshDetail = false
    private var busy = false
    private var visible = false
    private var player: Dialog? = null
    private var menu: Dialog? = null

    fun start() {
        visible = true
        if (refreshDetail) {
            refreshDetail = false
            library?.let { browse(it.query, replace = true) }
        }
    }

    fun stop() {
        visible = false
        if (player != null) refreshDetail = true
        player?.dismiss()
        player = null
        menu?.dismiss()
    }

    private fun <T> submit(message: String, action: () -> T, success: (T) -> Unit) {
        if (busy) return
        busy = true
        render(library, message)
        requests.execute {
            val result = try {
                Result.success(action())
            } catch (e: Exception) {
                Result.failure(e)
            }
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                busy = false
                val initial = restoring
                restoring = false
                result.fold({ value ->
                    if (!initial) render(library, "")
                    success(value)
                }, { error ->
                    val message = failureMessage(error)
                    render(library, message)
                    if (visible && (library != null || initial || error is java.io.IOException)) {
                        val repeat = { submit("正在重试…", action, success) }
                        choices(message, listOf("重试" to { repeat() }, "切换账号" to ::chooseAccount))
                    }
                })
            }
        }
    }

    private fun show(next: Library?, message: String = "") {
        library = next
        render(next, if (next != null && !next.query.settings && next.item == null && next.videos.isEmpty()) "暂无媒体" else message)
    }

    private fun switch(next: Library?) {
        history.clear()
        if (next != null && next.resume.isNotEmpty()) next.row = 1
        show(next)
    }

    private fun saved(id: String): Library {
        val server = accounts.get(id).server()
        try {
            return openLibrary(server)
        } catch (error: ServerError) {
            if (error.status == 401) accounts.remove(id)
            throw error
        }
    }

    fun restore() = submit("正在恢复会话…", { accounts.current()?.let(::saved) }, ::switch)

    fun login(address: String, name: String, password: String) = submit("正在登录…", {
        val next = openLibrary(connect(address, name, password))
        accounts.select(next.server.account)
        next
    }, ::switch)

    private fun choices(title: String, options: List<Pair<String, () -> Unit>>) {
        if (!visible || busy) return
        if (options.isEmpty()) {
            render(library, "暂无可选内容")
            return
        }
        menu = AlertDialog.Builder(activity).setTitle(title)
            .setItems(options.map { it.first }.toTypedArray()) { _, index -> options[index].second() }
            .show()
    }

    fun chooseAccount() = submit("正在读取账号…", { accounts.list() }) { saved ->
        val options = mutableListOf<Pair<String, () -> Unit>>()
        for ((id, label) in saved) {
            options.add(label to { selectAccount(id, label) })
        }
        if (library != null) options.add("添加服务器或账号" to { switch(null) })
        if (options.isEmpty()) render(null, "暂无已保存账号") else choices("选择账号", options)
    }

    private fun selectAccount(id: String, label: String) {
        choices(label, listOf(
            "使用此账号" to {
                submit("正在切换账号…", {
                    val next = saved(id)
                    accounts.select(next.server.account)
                    next
                }, ::switch)
            },
            "仅从本机移除" to {
                submit("正在移除…", { accounts.remove(id) }) {
                    if (library?.server?.account?.deviceId == id) switch(null)
                    render(library, "已从本机移除")
                }
            }
        ))
    }

    private fun logout(server: Server) {
        submit("正在退出…", {
            accounts.remove(server.account.deviceId)
            try {
                server.logout()
                "已退出登录"
            } catch (e: Exception) {
                "本机已退出，服务端注销失败 · ${failureMessage(e)}"
            }
        }) { message ->
            history.clear()
            show(null, message)
        }
    }

    private fun Library.place(): Place {
        val list = if (row == 1) resume else videos
        return Place(query, row, focus, list.getOrNull(focus)?.id, cardSelected)
    }

    private fun browse(query: Query, back: Boolean = false, replace: Boolean = false) {
        val current = library ?: return
        if (query == current.query && !back && !replace) return
        submit("正在读取媒体…", { current.load(query) }) { next ->
            val place = when {
                back -> history.removeAt(history.lastIndex)
                replace -> current.place()
                else -> {
                    history.add(current.place())
                    null
                }
            }
            if (place != null && place.query == query) {
                next.cardSelected = place.card
                next.row = if (place.row == 1 && next.resume.isEmpty()) 0 else place.row
                val list = if (next.row == 1) next.resume else next.videos
                next.focus = list.indexOfFirst { it.id == place.id }.takeIf { it >= 0 }
                    ?: place.index.coerceIn(0, list.lastIndex.coerceAtLeast(0))
            } else if (query.home && next.resume.isNotEmpty()) next.row = 1
            show(next)
        }
    }

    fun back() {
        if (busy) return
        if (history.isNotEmpty()) browse(history.last().query, back = true)
        else activity.finish()
    }

    private fun search() {
        val input = EditText(activity).apply {
            setSingleLine()
            hint = "电影、剧集或单集名称"
        }
        menu = AlertDialog.Builder(activity).setTitle("搜索").setView(input)
            .setPositiveButton("搜索") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) browse(Query("搜索 · $text", search = text))
                else render(library, "请输入搜索词")
            }.setNegativeButton("取消", null).show()
        input.requestFocus()
    }

    fun navigation(): List<Pair<String, () -> Unit>> = listOf(
        "首页" to {
            val home = Query("首页", home = true)
            val current = library
            if (current != null) submit("正在刷新…", { current.load(home) }, ::switch)
        },
        "媒体库" to {
            val server = library!!.server
            submit("正在读取媒体库…", { server.folders() }) { folders ->
                choices("媒体库", listOf("全部媒体" to { browse(Query("全部媒体")) }) + folders.map { folder ->
                    folder.name to { browse(Query(folder.name, folder = folder.id, type = "Movie,Series")) }
                })
            }
        },
        "搜索" to ::search,
        "收藏" to { browse(Query("我的收藏", favorites = true)) },
        "设置" to { browse(Query("设置", settings = true)) }
    )

    private fun pickQuality(selected: Int, apply: (Int) -> Unit) {
        choices("画质与播放方式", qualities.mapIndexed { i, name ->
            (if (i == selected) "✓  $name" else name) to { apply(i) }
        })
    }

    fun actions(current: Library): List<Pair<String, () -> Unit>> {
        val q = current.query
        val item = current.item
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (q.settings) {
            options.add("默认画质 · ${qualities[quality]}" to {
                pickQuality(quality) {
                    prefs.edit().putInt("quality", it).apply()
                    browse(q, replace = true)
                }
            })
            options.add("自动连播 · ${if (autoNext) "开" else "关"}" to {
                prefs.edit().putBoolean("next", !autoNext).apply()
                browse(q, replace = true)
            })
            options.add("管理服务器与账号" to ::chooseAccount)
            options.add("退出当前账号" to { logout(current.server) })
            return options
        }
        if (item != null) {
            if (!item.series) {
                val seconds = item.positionMs / 1000
                val label = if (seconds > 0) "续播 · %d:%02d".format(seconds / 60, seconds % 60) else "播放"
                options.add(label to { play(current, item) })
                if (seconds > 0) options.add("从头播放" to { play(current, item, position = 0) })
                if (item.sources.size > 1) options.add("选择版本" to {
                    choices(item.title, item.sources.map { source -> source.name to { play(current, item, source.id) } })
                })
            }
            val series = if (item.series) item.id else item.seriesId
            if (series != null) options.add("选择季" to {
                submit("正在读取季…", { current.server.folders(series) }) { seasons ->
                    choices("选择季", listOf("全部剧集" to { browse(Query(item.title, seriesId = series)) }) +
                        seasons.map { season -> season.name to {
                            browse(Query(season.name, seriesId = series, season = season.id))
                        } })
                }
            })
            options.add((if (item.favorite) "取消收藏" else "加入收藏") to {
                submit("正在更新收藏…", { current.server.setFavorite(item, !item.favorite) }) {
                    browse(q, replace = true)
                }
            })
            if (item.overview.isNotBlank()) options.add("完整简介" to {
                menu = AlertDialog.Builder(activity).setTitle(item.title).setMessage(item.overview)
                    .setPositiveButton("关闭", null).show()
            })
        } else if (q.home) {
            options.add("继续观看" to { browse(Query("继续观看", resume = true)) })
            options.add("最近添加" to { browse(Query()) })
        } else if (q.seriesId == null && !q.resume) {
            val types = mapOf("Movie,Series,Episode" to "全部", "Movie,Series" to "影视", "Movie" to "电影", "Series" to "剧集", "Episode" to "单集")
            val sorts = mapOf("DateCreated" to "添加时间", "SortName" to "名称", "PremiereDate" to "上映日期", "CommunityRating" to "评分")
            val filters = mapOf(null to "所有状态", "IsUnplayed" to "未看", "IsPlayed" to "看过", "IsResumable" to "观看中")
            options.add(types.getValue(q.type) to {
                choices("分类", types.map { (key, label) -> label to { browse(q.copy(type = key, offset = 0), replace = true) } })
            })
            options.add((sorts.getValue(q.sort) + if (q.descending) " ↓" else " ↑") to {
                choices("排序", sorts.map { (key, label) -> label to {
                    browse(q.copy(sort = key, descending = key != "SortName", offset = 0), replace = true)
                } } + ("反转顺序" to { browse(q.copy(descending = !q.descending, offset = 0), replace = true) }))
            })
            options.add(filters.getValue(q.filter) to {
                choices("筛选", filters.map { (key, label) -> label to { browse(q.copy(filter = key, offset = 0), replace = true) } })
            })
        }
        if (q.offset > 0) options.add("上一页" to { browse(q.copy(offset = (q.offset - 30).coerceAtLeast(0)), replace = true) })
        if (current.page.hasMore) options.add("下一页" to { browse(q.copy(offset = q.offset + current.videos.size), replace = true) })
        return options
    }

    fun select(video: Video) = browse(Query(video.title, detail = video.id))

    private fun episode(current: Library, id: String) {
        submit("正在读取剧集…", { current.server.details(id) }) { next ->
            if (!visible) return@submit
            show(Library(current.server, current.images, Query(next.title, detail = id),
                com.coveplayer.core.Page(emptyList(), false), next))
            play(library!!, next)
        }
    }

    private fun play(current: Library, item: Video, source: String? = null,
                     position: Long = item.positionMs, mode: Int = quality,
                     audio: Int? = null, subtitle: Int? = null) {
        val server = current.server
        val series = item.seriesId
        val transcode = mode != 0 || audio != null || (subtitle != null && subtitle >= 0)
        submit("正在准备播放…", {
            server.playback(item.copy(positionMs = position), transcode, audioCodecs(), baselineOnly(),
                source, audio, subtitle, listOf(6000000, 6000000, 3000000, 1000000)[mode])
        }) { stream ->
            if (!visible) return@submit
            val version = item.sources.find { it.id == stream.sourceId }
            player = activity.showPlayer(server, stream, item, onClose = { ended, error, at ->
                player = null
                if (visible) {
                    when {
                        error != null -> {
                            val options = mutableListOf<Pair<String, () -> Unit>>()
                            if (!transcode) options.add("改用转码" to { play(current, item, source, at, 1) })
                            options.add("重试" to { play(current, item, source, at, mode, audio, subtitle) })
                            choices(error, options)
                        }
                        ended && autoNext && series != null -> {
                            submit("正在查找下一集…", {
                                server.browse(Query(seriesId = series, startItem = item.id)).videos
                            }) { episodes ->
                                if (episodes.firstOrNull()?.id == item.id && episodes.size > 1) episode(current, episodes[1].id)
                                else browse(current.query, replace = true)
                            }
                        }
                        else -> browse(current.query, replace = true)
                    }
                }
            }) { panel, at, change ->
                fun restart(selected: String = stream.sourceId, sound: Int? = audio,
                            text: Int? = subtitle, level: Int = mode) {
                    change { play(current, item, selected, at, level, sound, text) }
                }
                when (panel) {
                    "画质" -> pickQuality(mode) { restart(level = it) }
                    "版本" -> choices("媒体版本", item.sources.map { v ->
                        v.name to { restart(v.id, null, null) }
                    })
                    "音轨" -> choices("音轨", listOf("服务器默认" to { restart(sound = null) }) +
                        version?.audio.orEmpty().map { track -> track.label to { restart(sound = track.index) } })
                    "字幕" -> choices("字幕", listOf("关闭字幕" to { restart(text = -1) },
                        "服务器默认" to { restart(text = null) }) + version?.subtitles.orEmpty().map { track ->
                        track.label to { restart(text = track.index) }
                    })
                    "选集" -> if (series != null) {
                        fun listEpisodes(offset: Int) {
                            submit("正在读取剧集…", { server.browse(Query(seriesId = series, offset = offset)) }) { page ->
                                val options = page.videos.map { video ->
                                    video.title to { change { episode(current, video.id) } }
                                }.toMutableList()
                                if (offset > 0) options.add("上一页" to { listEpisodes(offset - 30) })
                                if (page.hasMore) options.add("下一页" to { listEpisodes(offset + page.videos.size) })
                                if (player != null) choices("选集", options)
                            }
                        }
                        listEpisodes(0)
                    }
                }
            }
        }
    }
}
