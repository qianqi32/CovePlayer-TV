package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Xml
import android.view.View
import android.widget.Toast
import com.coveplayer.core.HttpsOrigin
import com.coveplayer.core.ServerError
import com.coveplayer.core.Video
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.net.URI

private class Work(val id: Long, val title: String)
private class Episode(val id: Long, val title: String, val number: Int)
private class Comment(val time: Long, val text: String, val mode: Int, val color: Int) {
    var lane = -1
}

private class DanmuApi(address: String, prefs: SharedPreferences) {
    private val endpoint = Uri.parse(address)
    private val appId = prefs.getString("dmAppId", "").orEmpty()
    private val secret = prefs.getString("dmAppSecret", "").orEmpty().let {
        if (prefs.getBoolean("dmEncrypted", false) && android.os.Build.VERSION.SDK_INT >= 23)
            TokenKey.decrypt("danmu-$appId", it) else it
    }

    @Suppress("DEPRECATION_ERROR")
    private fun read(uri: Uri, accept: String): String {
        val request = Request.Builder().url(uri.toString()).header("Accept", accept).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ServerError("弹幕请求失败（HTTP ${response.code()}）")
            val source = response.body()?.source() ?: throw ServerError("弹幕响应为空")
            if (source.request(3L * 1024 * 1024 + 1)) throw ServerError("弹幕文件超过 3 MiB")
            return source.readUtf8().removePrefix("\uFEFF")
        }
    }

    fun fongmi(title: String, video: Video): List<Comment> {
        val query = endpoint.buildUpon().appendQueryParameter("name", title)
        if (video.episodeNumber > 0) {
            val season = if (video.seasonNumber > 0) "S" + video.seasonNumber.toString().padStart(2, '0') else ""
            query.appendQueryParameter("episode", season + "E" + video.episodeNumber.toString().padStart(2, '0'))
        }
        val matches = JSONArray(read(query.build(), "application/json"))
        val origin = HttpsOrigin(endpoint.buildUpon().clearQuery().build().toString())
        val base = URI(endpoint.toString())
        for (i in 0 until matches.length()) {
            val path = matches.optJSONObject(i)?.optString("url")?.takeIf { it.isNotBlank() } ?: continue
            val url = runCatching { base.resolve(path).toString() }.getOrNull() ?: continue
            if (!origin.sameServer(url)) continue
            val target = Uri.parse(url)
            val request = target.buildUpon()
            for (key in endpoint.queryParameterNames) {
                if (key !in target.queryParameterNames) request.appendQueryParameter(key, endpoint.getQueryParameter(key))
            }
            val xml = Xml.newPullParser()
            xml.setInput(read(request.build(), "application/xml, text/xml").reader())
            val result = mutableListOf<Comment>()
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != XmlPullParser.START_TAG || xml.name != "d") continue
                val fields = xml.getAttributeValue(null, "p")?.split(',') ?: continue
                val time = fields.first().toDoubleOrNull() ?: continue
                val text = xml.nextText().trim()
                if (!time.isFinite() || time < 0 || text.isEmpty()) continue
                val mode = fields.getOrNull(1)?.toIntOrNull() ?: 1
                val color = fields.getOrNull(3)?.toIntOrNull() ?: 0xffffff
                result.add(Comment((time * 1000).toLong(), text.take(120), mode, Color.BLACK or color))
            }
            return result.sortedBy { it.time }
        }
        throw ServerError("没有找到同源的 FongMi 弹幕")
    }

    private fun get(path: String, params: Map<String, String> = emptyMap()): JSONObject {
        val url = endpoint.buildUpon().appendEncodedPath("api/v2/$path")
        params.forEach { (key, value) -> url.appendQueryParameter(key, value) }
        val headers = mutableMapOf("Accept" to "application/json")
        if (appId.isNotEmpty()) {
            val timestamp = System.currentTimeMillis() / 1000
            val payload = "$appId$timestamp${url.build().encodedPath}$secret"
            val signature = java.security.MessageDigest.getInstance("SHA-256").digest(payload.toByteArray())
            headers["X-AppId"] = appId
            headers["X-Timestamp"] = timestamp.toString()
            headers["X-Signature"] = android.util.Base64.encodeToString(signature, android.util.Base64.NO_WRAP)
        }
        val result = transport.request(url.toString(), headers, null, false)
        if (appId.isNotEmpty() && (!result.optBoolean("success", true) || result.optInt("errorCode") != 0)) {
            throw ServerError("弹弹Play 请求失败 · ${result.optInt("errorCode")}，请检查授权和系统时间")
        }
        return result
    }

    fun search(keyword: String): List<Work> {
        val items = get("search/anime", mapOf("keyword" to keyword)).getJSONArray("animes")
        return (0 until items.length()).mapNotNull { i ->
            val item = items.getJSONObject(i)
            val id = item.optLong("animeId")
            val title = item.optString("animeTitle", item.optString("title"))
            if (id > 0 && title.isNotBlank()) Work(id, title) else null
        }
    }

    fun episodes(id: Long): List<Episode> {
        val data = get("bangumi/$id")
        val items = (data.optJSONObject("bangumi") ?: data).getJSONArray("episodes")
        val pattern = Regex("""^(?:第\s*|EP\s*)?(\d+)(?:[集话話]|\s|[.:：-]|$)""", RegexOption.IGNORE_CASE)
        return (0 until items.length()).mapNotNull { i ->
            val item = items.getJSONObject(i)
            val episode = item.optLong("episodeId")
            val title = item.optString("episodeTitle", item.optString("title")).ifBlank { "第 ${i + 1} 集" }
            val number = pattern.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: item.optInt("episodeNumber")
            if (episode > 0) Episode(episode, title, number) else null
        }
    }

    fun comments(id: Long): List<Comment> {
        val items = get("comment/$id", mapOf("withRelated" to "true", "format" to "danmux")).getJSONArray("comments")
        return (0 until items.length()).mapNotNull { i ->
            val item = items.optJSONObject(i) ?: return@mapNotNull null
            val fields = item.optString("p").split(',')
            val time = fields.first().toDoubleOrNull() ?: item.optDouble("time")
            val text = item.optString("m", item.optString("text")).trim()
            if (!time.isFinite() || time < 0 || text.isEmpty()) return@mapNotNull null
            val mode = fields.getOrNull(1)?.toIntOrNull() ?: item.optInt("mode", 1)
            val color = fields.getOrNull(2)?.toIntOrNull() ?: item.optInt("color", 0xffffff)
            Comment((time * 1000).toLong(), text.take(120), mode, Color.BLACK or color)
        }.sortedBy { it.time }
    }
}

internal class DanmakuView(
    context: Context,
    private val player: KernelSession,
    private val video: Video,
    private val prefs: SharedPreferences,
    private val choices: (String, List<Pair<String, () -> Unit>>) -> Unit,
    private val input: (String, Boolean, (String) -> Unit) -> Unit,
    private val information: (String, String) -> Unit
) : View(context) {
    private val main = Handler(Looper.getMainLooper())
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val defaultReduced = context.reducedMemory()
    private var worker: Thread? = null
    private var comments = emptyList<Comment>()
    private var scheduledLanes = 0
    private val fongmi get() = prefs.getBoolean("dmFongmi", false)
    private var status = "未加载"
    private var delay = 0L
    private val season = video.seasonId?.let { "dmSeason-$it" }
    private val item = "dmItem-${video.id}"
    private val address get() = prefs.getString("dmAddress", "").orEmpty()
    private val enabled get() = prefs.getBoolean("dmEnabled", false)
    private val keyword = video.seriesName.ifBlank { video.title }
    private var duration = 8000
    private var area = 50
    private var opacity = 85
    private var reduced = defaultReduced

    init {
        applyStyle()
        if (enabled && address.isNotEmpty()) match()
    }

    private fun applyStyle() {
        paint.textSize = resources.displayMetrics.density * prefs.getInt("dmSize", 20)
        duration = prefs.getInt("dmDuration", 8000)
        area = prefs.getInt("dmArea", 50)
        opacity = prefs.getInt("dmOpacity", 85)
        reduced = prefs.getBoolean("dmReduced", defaultReduced)
        scheduledLanes = 0
        paint.setShadowLayer(if (reduced) 1f else 3f, 1f, 1f, Color.BLACK)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (comments.isEmpty()) return
        val at = player.currentPosition - delay
        val heightPerLine = paint.textSize * 1.35f
        val lanes = (height * area / 100 / heightPerLine).toInt().coerceIn(1, if (reduced) 4 else 16)
        if (scheduledLanes != lanes) {
            // 每行留出完整穿屏时间，跳转后也从相同的轨道和位置继续。
            val freeAt = LongArray(lanes)
            var lane = 0
            for (comment in comments) {
                comment.lane = -1
                if (comment.time < freeAt[lane]) continue
                comment.lane = lane
                freeAt[lane] = comment.time + duration
                lane = (lane + 1) % lanes
            }
            scheduledLanes = lanes
        }
        var i = comments.binarySearch { if (it.time <= at - duration) -1 else 1 }.inv()
        while (i < comments.size && comments[i].time <= at) {
            val comment = comments[i++]
            val lane = comment.lane
            if (lane < 0) continue
            val progress = (at - comment.time).toFloat() / duration
            val textWidth = paint.measureText(comment.text)
            val x = if (comment.mode in 4..5) (width - textWidth) / 2 else width - progress * (width + textWidth)
            paint.color = comment.color
            paint.alpha = opacity * 255 / 100
            canvas.drawText(comment.text, x, (lane + 1) * heightPerLine, paint)
        }
        if (player.isPlaying) postInvalidateDelayed(if (reduced) 66 else 32)
    }

    fun stop() {
        worker?.interrupt()
        worker = null
        comments = emptyList()
        status = "未加载"
        invalidate()
    }

    private fun <T> request(load: (DanmuApi) -> T, success: (T) -> Unit) {
        val base = address
        if (base.isEmpty()) return configure()
        worker?.interrupt()
        status = "正在加载"
        val task = Thread {
            val taskThread = Thread.currentThread()
            try {
                val result = load(DanmuApi(base, prefs))
                main.post { if (taskThread === worker) success(result) }
            } catch (error: Exception) {
                main.post {
                    if (taskThread !== worker) return@post
                    status = if (error is ServerError) failureMessage(error) else "弹幕接口请求失败，请检查地址和响应格式"
                    Toast.makeText(context, status, Toast.LENGTH_SHORT).show()
                }
            }
        }
        worker = task
        task.start()
    }

    private fun match() {
        if (fongmi) return loadFongmi(keyword)
        val saved = prefs.getLong(item, 0)
        val work = season?.let { prefs.getLong(it, 0) } ?: 0L
        when {
            saved > 0 -> loadComments(saved)
            work > 0 -> request({ it.episodes(work) }) { episodes ->
                val anchor = prefs.getLong("$season-anchor", 0)
                val start = episodes.indexOfFirst { it.id == anchor }
                val delta = video.episodeNumber - prefs.getInt("$season-number", 0)
                val episode = if (start >= 0) episodes.getOrNull(start + delta) else null
                if (episode != null) loadComments(episode.id) else status = "请手动选择本集"
            }
            else -> request({ it.search(keyword) }) { works ->
                val exact = works.singleOrNull { it.title.equals(keyword, true) }
                if (exact == null || video.seasonNumber > 1) status = "请手动匹配作品与季"
                else request({ it.episodes(exact.id) }) { episodes ->
                    val result = if (video.seriesId == null) episodes.singleOrNull()
                        else episodes.singleOrNull { it.number > 0 && it.number == video.episodeNumber }
                    if (result == null) status = "请手动选择本集" else loadComments(result.id)
                }
            }
        }
    }

    private fun loadFongmi(title: String) {
        request({ it.fongmi(title, video) }) { result -> showComments(result) }
    }

    private fun loadComments(id: Long, save: (() -> Unit)? = null) {
        request({ it.comments(id) }) { result -> showComments(result, save) }
    }

    private fun showComments(result: List<Comment>, save: (() -> Unit)? = null) {
        if (result.isEmpty()) {
            status = "本集没有可用弹幕"
            Toast.makeText(context, status, Toast.LENGTH_SHORT).show()
        } else {
            save?.invoke()
            scheduledLanes = 0
            comments = result
            status = "${result.size} 条"
            invalidate()
        }
    }

    private fun <T> select(title: String, items: List<T>, label: (T) -> String, offset: Int = 0, pick: (T) -> Unit) {
        if (items.isEmpty()) return information(title, "没有匹配结果")
        val options = items.drop(offset).take(30).map { value -> label(value) to { pick(value) } }.toMutableList()
        if (offset > 0) options.add("上一页" to { select(title, items, label, offset - 30, pick) })
        if (offset + 30 < items.size) options.add("下一页" to { select(title, items, label, offset + 30, pick) })
        choices(title, options)
    }

    private fun manual(query: String) {
        request({ it.search(query) }) { works ->
            status = "请选择作品"
            select("选择作品", works, { it.title }) { work ->
                request({ it.episodes(work.id) }) { episodes ->
                    status = "请选择集数"
                    select(work.title, episodes, { it.title }) { episode ->
                        fun remember(all: Boolean) {
                            loadComments(episode.id) {
                                val edit = prefs.edit().putBoolean("dmEnabled", true).putLong(item, episode.id)
                                if (all && season != null) {
                                    edit.putLong(season, work.id).putLong("$season-anchor", episode.id)
                                        .putInt("$season-number", video.episodeNumber)
                                }
                                edit.apply()
                            }
                        }
                        if (season != null && video.episodeNumber > 0) choices(episode.title, listOf(
                            "只记住本集" to { remember(false) }, "按本集顺序匹配整季" to { remember(true) }))
                        else remember(false)
                    }
                }
            }
        }
    }

    private fun configure() {
        choices("选择弹幕接口", listOf("LogVar v2" to { configure(false) }, "FongMi" to { configure(true) },
            "弹弹Play" to { configure(false, official = true) }))
    }

    private fun configure(useFongmi: Boolean, official: Boolean = false) {
        val label = when {
            official -> "弹弹Play HTTPS 根地址"
            useFongmi -> "FongMi HTTPS 接口"
            else -> "LogVar HTTPS 根地址"
        }
        input("$label，留空移除", true) { value ->
            val uri = runCatching { URI(value) }.getOrNull()
            if (value.isNotEmpty() && (uri?.scheme != "https" || uri.host.isNullOrEmpty() || uri.userInfo != null ||
                uri.fragment != null || Uri.parse(value).queryParameterNames.any {
                    it.lowercase() !in listOf("token", "apikey", "api_key", "key", "access_token")
                })) {
                information("弹幕接口", "请填写有效的 HTTPS 根地址，可包含认证参数")
                return@input
            }
            if (official && value.isNotEmpty()) {
                input("弹弹Play App ID", false) { id ->
                    input("弹弹Play App Secret", true) { secret ->
                        if (id.isEmpty() || secret.isEmpty()) information("弹弹Play", "请填入完整授权信息")
                        else saveEndpoint(value, false, id, secret)
                    }
                }
            } else saveEndpoint(value, useFongmi)
        }
    }

    private fun saveEndpoint(value: String, useFongmi: Boolean, id: String = "", secret: String = "") {
        val encrypted = secret.isNotEmpty() && android.os.Build.VERSION.SDK_INT >= 23
        val stored = try {
            if (encrypted) TokenKey.encrypt("danmu-$id", secret) else secret
        } catch (error: Exception) {
            return information("弹弹Play", "无法保存授权信息，请检查设备密钥库")
        }
        stop()
        val edit = prefs.edit().putString("dmAddress", value).putBoolean("dmEnabled", value.isNotEmpty())
            .putBoolean("dmFongmi", useFongmi).putString("dmAppId", id).putString("dmAppSecret", stored)
            .putBoolean("dmEncrypted", encrypted)
        if (value != address || useFongmi != fongmi || id != prefs.getString("dmAppId", "")) {
            prefs.all.keys.filter { it.startsWith("dmSeason-") || it.startsWith("dmItem-") }.forEach { edit.remove(it) }
        }
        edit.apply()
        if (enabled) match()
    }

    fun menu() {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add("弹幕接口 · ${Uri.parse(address).host ?: "未设置"}" to ::configure)
        if (address.isNotEmpty()) {
            options.add((if (enabled) "关闭弹幕" else "开启弹幕") to {
                prefs.edit().putBoolean("dmEnabled", !enabled).apply()
                if (enabled) match() else stop()
            })
            fun search(title: String) {
                if (fongmi) loadFongmi(title) else manual(title)
            }
            options.add("按片名查找 · $keyword" to { search(keyword) })
            options.add("手动搜索" to { input("输入作品名", false) { if (it.isNotEmpty()) search(it) } })
            if (!fongmi) options.add("清除本集及本季匹配" to {
                val edit = prefs.edit().remove(item)
                if (season != null) edit.remove(season).remove("$season-anchor").remove("$season-number")
                edit.apply()
                stop()
                if (enabled) match()
            })
        }
        fun setting(name: String, key: String, values: List<Int>, unit: String) {
            options.add(name to {
                choices(name, values.map { value ->
                    "$value$unit" to {
                        prefs.edit().putInt(key, value).apply()
                        applyStyle()
                    }
                })
            })
        }
        setting("字号", "dmSize", listOf(14, 18, 20, 24, 30), " dp")
        setting("不透明度", "dmOpacity", listOf(30, 50, 70, 85, 100), "%")
        setting("滚动速度 · 穿屏时间", "dmDuration", listOf(4000, 6000, 8000, 10000, 12000), " ms")
        setting("显示区域", "dmArea", listOf(25, 50, 75, 100), "%")
        options.add("低负载 · ${if (reduced) "开" else "关"}" to {
            prefs.edit().putBoolean("dmReduced", !reduced).apply()
            applyStyle()
        })
        options.add("时间偏移 · $delay ms" to {
            choices("弹幕时间偏移", listOf(-5000, -1000, -100, 0, 100, 1000, 5000).map { step ->
                (if (step == 0) "归零" else "$step ms") to {
                    delay = if (step == 0) 0L else delay + step
                    invalidate()
                }
            })
        })
        choices("弹幕 · $status", options)
    }
}
