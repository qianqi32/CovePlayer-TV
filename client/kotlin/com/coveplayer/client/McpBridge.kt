package com.coveplayer.client

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.coveplayer.core.Query
import com.coveplayer.core.Video
import java.util.Calendar
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

// 整批共用截止时间，避免按离线服务器数量累加等待。
internal fun probeMcpServers(ids: List<String>, timeoutMs: Long = 1800, verify: (String) -> Unit): List<Boolean> {
    if (ids.isEmpty()) return emptyList()
    val pool = Executors.newFixedThreadPool(minOf(6, ids.size))
    try {
        val jobs = ids.map { id -> Callable {
            try {
                verify(id)
                true
            } catch (_: Exception) { false }
        } }
        return pool.invokeAll(jobs, timeoutMs, TimeUnit.MILLISECONDS).map { !it.isCancelled && it.get() }
    } finally {
        pool.shutdownNow()
    }
}

internal fun mcpTrackCommand(kind: String, index: Int, choices: List<Pair<String, () -> Unit>>,
    disable: (String) -> Unit): () -> Unit {
    if (index == -1 && kind != "audio") return { disable(kind) }
    require(index in choices.indices) { "轨道下标越界" }
    return choices[index].second
}

internal class McpBridge(context: Context, private val accounts: Accounts,
    private val current: () -> RemotePlayback?, private val launch: (String, String, Long?) -> Unit) {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    private val ids = mutableMapOf<String, String>()
    private fun alias(id: String) = synchronized(ids) { ids.getOrPut(id) { mcpSecret().take(20) } }
    private fun <T> ui(action: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return action()
        val task = FutureTask { action() }
        check(main.post(task))
        try { return task.get(6, TimeUnit.SECONDS) }
        finally { task.cancel(false) }
    }

    private fun summary(card: Accounts.Card, v: Video): JSONObject {
        require(validMcpItemId(v.id))
        return JSONObject().put("serverId", alias(card.id)).put("serverName", mcpText(card.serverName))
            .put("itemId", v.id).put("type", mcpText(v.kind)).put("title", mcpText(v.title))
            .put("seriesName", mcpText(v.seriesName)).put("overview", mcpText(v.overview))
            .put("year", v.year.toIntOrNull()).put("rating", v.communityRating)
            .put("positionSeconds", v.positionMs / 1000.0).put("durationSeconds", v.durationMs / 1000.0)
            .put("progressPercent", if (v.durationMs > 0) (v.positionMs * 100.0 / v.durationMs).coerceIn(0.0, 100.0) else 0)
            .put("lastPlayedAt", mcpText(v.lastPlayed)).put("seasonNumber", v.seasonNumber).put("episodeNumber", v.episodeNumber)
    }

    fun call(name: String, a: JSONObject): Any {
        if (name in listOf("get_playback_state", "control_playback", "select_track")) return ui { playback(name, a) }
        if (name == "get_watch_calendar") {
            val schedule = BroadcastSchedule.bangumiWeek()
            val date = Calendar.getInstance()
            val result = JSONArray()
            repeat(a.optInt("days", 7)) {
                val key = (date.get(Calendar.DAY_OF_WEEK) + 5) % 7 + 1
                val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(date.time)
                for (show in schedule[key].orEmpty()) result.put(JSONObject().put("title", mcpText(show.title)).put("date", day))
                date.add(Calendar.DAY_OF_MONTH, 1)
            }
            return result
        }
        val cards = accounts.cards().filter { !accounts.hidden(it.id) && (!a.has("serverId") || alias(it.id) == a.getString("serverId")) }
        if (a.has("serverId")) require(cards.size == 1)
        if (name == "list_servers") {
            val connected = probeMcpServers(cards.map { it.id }) { id ->
                accounts.get(id).server(mcpProbeTransport).verifySession()
            }
            return JSONArray(cards.mapIndexed { i, card ->
                JSONObject().put("serverId", alias(card.id)).put("name", mcpText(card.alias.ifBlank { card.serverName }))
                    .put("kind", if (card.jellyfin) "jellyfin" else "emby").put("connected", connected[i])
            })
        }
        if (name == "search_media" || name == "get_continue_watching") {
            val search = name == "search_media"
            val limit = a.optInt("limit", if (search) 20 else 15)
            val type = when (a.optString("mediaType")) {
                "series" -> "Series"; "movie" -> "Movie"; "episode" -> "Episode"; else -> "Movie,Series,Episode"
            }
            val rows = cards.flatMap { card ->
                val account = accounts.get(card.id)
                val page = account.server().browse(if (search) Query(search = a.getString("query"), type = type) else Query(resume = true), limit)
                page.videos.filter { validMcpItemId(it.id) }.map { summary(card, it).apply { check(!toString().contains(account.token)) } }
            }
            return JSONArray((if (search) rows else rows.sortedByDescending { it.optString("lastPlayedAt") }).take(limit))
        }
        val card = cards.single()
        val server = accounts.get(card.id).server()
        val id = a.getString("itemId")
        val v = server.details(id)
        require(v.id == id)
        if (name == "play_media") {
            val target = if (v.series) checkNotNull(server.episodeToPlay(id)) else v
            require(validMcpItemId(target.id))
            val at = if (a.optBoolean("fromStart")) 0L else if (a.has("positionSeconds")) (1000 * a.getDouble("positionSeconds")).toLong() else null
            launch(card.id, target.id, at)
            return JSONObject().put("accepted", true)
        }
        if (name == "update_watch_status") {
            if (a.has("played")) server.setPlayed(v, a.getBoolean("played"))
            if (a.has("favorite")) server.setFavorite(v, a.getBoolean("favorite"))
            return JSONObject().put("updated", true)
        }
        fun tracks(list: List<com.coveplayer.core.Track>) = JSONArray(list.map {
            JSONObject().put("index", it.index).put("language", mcpText(it.language)).put("codec", mcpText(it.codec))
        })
        val episodes = if (v.series) server.browse(Query(seriesId = id), 100).videos else emptyList()
        return summary(card, v).put("episodes", JSONArray(episodes.filter { validMcpItemId(it.id) &&
            (!a.has("seasonNumber") || it.seasonNumber == a.getInt("seasonNumber")) }.map { summary(card, it) }))
            .put("versions", JSONArray(v.sources.take(20).map {
                JSONObject().put("resolution", mcpText(it.resolution)).put("codec", mcpText(it.codec))
                    .put("audioTracks", tracks(it.audio)).put("subtitleTracks", tracks(it.subtitles))
            })).apply { check(!toString().contains(server.account.token)) }
    }

    private fun playback(name: String, a: JSONObject): JSONObject {
        val remote = current()
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        if (name == "get_playback_state") {
            val state = remote?.state?.invoke()
            val extra = remote?.metadata?.invoke() ?: JSONObject()
            val owner = extra.remove("owner") as? String
            if (owner != null) { check(!accounts.hidden(owner)); extra.put("serverId", alias(owner)) }
            if (!extra.has("diagnostics")) extra.put("diagnostics", JSONObject())
            if (!extra.has("speed")) extra.put("speed", 1)
            if (!extra.has("engine")) extra.put("engine", "")
            for (kind in listOf("audio", "subtitle", "secondarySubtitle")) {
                val choices = remote?.choices?.invoke(kind).orEmpty()
                extra.put(kind + "Tracks", JSONArray(choices.mapIndexed { i, row ->
                    JSONObject().put("index", i).put("label", mcpText(row.first)).put("selected", row.first.startsWith("✓"))
                }))
                extra.put("active" + kind.replaceFirstChar { it.uppercaseChar() } + "Index", choices.indexOfFirst { it.first.startsWith("✓") })
            }
            return extra.put("active", state != null).put("title", mcpText(state?.title.orEmpty()))
                .put("positionSeconds", (state?.position ?: 0L) / 1000.0).put("durationSeconds", (state?.duration ?: 0L) / 1000.0)
                .put("volume", audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100.0 / max)
                .put("state", when (state?.state) {
                    "PLAYING" -> "playing"; "TRANSITIONING" -> "buffering"; "PAUSED_PLAYBACK" -> "paused"; else -> "idle"
                })
        }
        requireNotNull(remote)
        remote.metadata().optString("owner").takeIf { it.isNotBlank() }?.let { check(!accounts.hidden(it)) }
        val state = remote.state()
        if (name == "select_track") {
            val commands = listOf("audio", "subtitle", "secondarySubtitle").mapNotNull { kind ->
                val key = kind + "Index"
                if (!a.has(key)) null else mcpTrackCommand(kind, a.getInt(key), remote.choices(kind), remote.disable)
            }
            commands.forEach { it() }
            if (a.has("danmakuEnabled")) remote.danmaku(a.getBoolean("danmakuEnabled"))
        } else when (val action = a.getString("action")) {
            "play" -> remote.play()
            "pause" -> remote.pause()
            "toggle" -> if (state.state == "PLAYING") remote.pause() else remote.play()
            "stop" -> remote.stop()
            "seek", "seek_relative" -> {
                check(state.seekable)
                val ms = if (action == "seek") a.getDouble("positionSeconds") * 1000 else state.position + a.getDouble("deltaSeconds") * 1000
                remote.seek(ms.toLong().coerceIn(0L, state.duration))
            }
            "next_episode", "previous_episode" -> check(remote.episode(action == "next_episode"))
            "set_speed" -> remote.speed(a.getDouble("speed").toFloat())
            "set_volume" -> audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(max * a.getDouble("volume") / 100).toInt(), 0)
            else -> error("action")
        }
        return JSONObject().put("accepted", true)
    }

    fun openLibraryId(block: () -> String?) = ui(block)
    fun open(block: () -> Unit) = ui(block)
}
