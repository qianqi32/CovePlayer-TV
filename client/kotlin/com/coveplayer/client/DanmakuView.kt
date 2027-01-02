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
    var widthPx = -1f
}

private fun SharedPreferences.danmuAddress(services: CoveServices): String {
    val address = getString("dmAddress", services.dandanUrl).orEmpty()
    return when (address) {
        "session" -> if (MediaServices.configured(this, "danmu"))
            MediaServices.credentials(this, "danmu").getString(0) else ""
        "encrypted" -> runCatching { TokenKey.decrypt("danmu-url", getString("dmProtectedUrl", "")!!) }.getOrDefault("")
        else -> address
    }
}

private class DanmuApi(address: String, prefs: SharedPreferences, services: CoveServices) {
    private val endpoint = Uri.parse(address)
    // 地址与凭据必须来自同一套配置，自定义接口不能使用内置应用签名。
    private val builtin = !prefs.contains("dmAddress") && address == services.dandanUrl
    private val appId = if (builtin) services.dandanId else prefs.getString("dmAppId", "").orEmpty()
    private val secret = if (builtin) services.dandanSecret else prefs.getString("dmAppSecret", "").orEmpty().let {
        if (prefs.getString("dmAddress", "") == "session") MediaServices.credentials(prefs, "danmu").getString(1)
        else if (prefs.getBoolean("dmEncrypted", false) && android.os.Build.VERSION.SDK_INT >= 23)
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
    private val services = CoveServices.get(context)
    private var worker: Thread? = null
    private var heatJob: java.util.concurrent.Future<*>? = null
    private var heatDuration = -1L
    private var heatDelay = 0L
    private var heat = floatArrayOf()
    private var filterJob: Thread? = null
    private var original = emptyList<Comment>()
    private var comments = emptyList<Comment>()
        set(value) {
            heatJob?.cancel(false)
            field = value
            heatDuration = -1L
            heat = floatArrayOf()
        }

    // 同一批评论只在时长或弹幕偏移变化后重新分桶。绘制时不扫描评论。
    fun heatmap(length: Long): FloatArray {
        if (length == heatDuration && delay == heatDelay) return heat
        heatDuration = length
        heatDelay = delay
        heat = floatArrayOf()
        if (length <= 0L || comments.isEmpty()) return heat
        val source = comments
        val offset = delay
        heatJob?.cancel(false)
        heatJob = requests.submit {
            val result = density(source, length, offset)
            main.post { if (comments === source && heatDuration == length && delay == offset) heat = result }
        }
        return heat
    }

    private fun density(source: List<Comment>, length: Long, offset: Long): FloatArray {
        val n = (length / 3000).coerceIn(32L, if (defaultReduced) 96L else 240L).toInt()
        val bins = FloatArray(n)
        for (comment in source) {
            val at = comment.time + offset
            if (at in 0 until length) bins[(at * n / length).toInt()]++
        }
        val peak = bins.maxOrNull() ?: return floatArrayOf()
        if (peak == 0f) return floatArrayOf()
        val heat = FloatArray(n * 2)
        for (i in bins.indices) {
            val value = (bins[(i - 1).coerceAtLeast(0)] + 2f * bins[i] + bins[(i + 1).coerceAtMost(n - 1)]) / 4f
            heat[2 * i] = i.toFloat() / (n - 1)
            heat[2 * i + 1] = 1f - kotlin.math.sqrt(value / peak)
        }
        return heat
    }
    private var scheduledLanes = 0
    private var smoothPos = -1L
    private var lastDrawAt = 0L
    private val fongmi get() = prefs.getBoolean("dmFongmi", false)
    private var status = "未加载"
    var subtitleOffset = 0L
    private var manualOffset = 0L
    private val delay get() = manualOffset + subtitleOffset
    private var xmlFiles = emptyList<Pair<String, () -> java.io.InputStream>>()
    private val seriesMatch = video.seriesId?.let { "dmSeries-$it-${video.seasonNumber}" }
    private val season = video.seasonId?.let { "dmSeason-$it" }
    private val item = "dmItem-${video.id}"
    private val address get() = prefs.danmuAddress(services)
    private val enabled get() = prefs.getBoolean("dmEnabled", false)
    private val keyword = video.seriesName.ifBlank { video.title }
    private var duration = 8000
    private var area = 50
    private var opacity = 85
    private var reduced = defaultReduced

    init {
        applyStyle()
    }

    private fun shortClip() = (video.durationMs.takeIf { it > 0 } ?: player.duration) in
        1 until prefs.getInt("dmMinimum", 0) * 60000L

    private val autoMatch = object : Runnable {
        var attempts = 0
        override fun run() {
            if (!enabled || worker != null) return
            if (xmlFiles.size == 1 && (prefs.getBoolean("dmLocal", true) || address.isEmpty() || shortClip())) {
                loadXml(xmlFiles.first().second)
            } else if (address.isNotEmpty()) {
                if (prefs.getInt("dmMinimum", 0) > 0 && video.durationMs <= 0 && player.duration <= 0 && attempts++ < 40)
                    main.postDelayed(this, 250)
                else match()
            }
        }
    }

    private fun applyStyle() {
        paint.textSize = resources.displayMetrics.density * prefs.getInt("dmSize", 20)
        duration = prefs.getInt("dmDuration", 8000)
        area = prefs.getInt("dmArea", 50)
        opacity = prefs.getInt("dmOpacity", 85)
        reduced = prefs.getBoolean("dmReduced", defaultReduced)
        scheduledLanes = 0
        for (comment in comments) comment.widthPx = -1f
        invalidate()
    }

    fun resetClock() {
        smoothPos = -1L
        lastDrawAt = 0L
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (comments.isEmpty()) return
        val now = android.os.SystemClock.elapsedRealtime()
        val rawPos = player.currentPosition
        if (player.isPlaying) {
            if (smoothPos < 0L || lastDrawAt == 0L || kotlin.math.abs(rawPos - smoothPos) > 1000L) {
                smoothPos = rawPos
            } else {
                val dt = (now - lastDrawAt).coerceIn(0L, 120L)
                val predicted = smoothPos + (dt * player.speed).toLong()
                smoothPos = predicted + ((rawPos - predicted) * 0.08f).toLong()
            }
            lastDrawAt = now
        } else {
            smoothPos = rawPos
            lastDrawAt = now
        }
        val at = smoothPos - delay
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
        val shift = maxOf(1f, paint.textSize * 0.05f)
        val shadowAlpha = opacity * 190 / 100
        val textAlpha = opacity * 255 / 100
        var i = comments.binarySearch { if (it.time <= at - duration) -1 else 1 }.inv()
        while (i < comments.size && comments[i].time <= at) {
            val comment = comments[i++]
            val lane = comment.lane
            if (lane < 0) continue
            val progress = (at - comment.time).toFloat() / duration
            val textWidth = if (comment.widthPx >= 0f) comment.widthPx
                else paint.measureText(comment.text).also { comment.widthPx = it }
            val x = if (comment.mode in 4..5) (width - textWidth) / 2 else width - progress * (width + textWidth)
            val y = (lane + 1) * heightPerLine
            paint.color = Color.BLACK
            paint.alpha = shadowAlpha
            canvas.drawText(comment.text, x + shift, y + shift, paint)
            paint.color = comment.color
            paint.alpha = textAlpha
            canvas.drawText(comment.text, x, y, paint)
        }
        if (player.isPlaying) postInvalidateDelayed(if (reduced) 33 else 16)
    }

    fun stop() {
        main.removeCallbacks(autoMatch)
        filterJob?.interrupt()
        filterJob = null
        worker?.interrupt()
        worker = null
        original = emptyList()
        comments = emptyList()
        smoothPos = -1L
        lastDrawAt = 0L
        status = "未加载"
        invalidate()
    }

    private fun <T> request(load: (DanmuApi) -> T, success: (T) -> Unit) {
        val base = address
        if (base.isEmpty()) return connection.configure()
        worker?.interrupt()
        status = "正在加载"
        val task = Thread {
            val taskThread = Thread.currentThread()
            try {
                val result = load(DanmuApi(base, prefs, services))
                main.post { if (taskThread === worker) success(result) }
            } catch (error: Exception) {
                main.post {
                    if (taskThread !== worker) return@post
                    fallbackXml(if (error is ServerError) failureMessage(error) else "弹幕接口请求失败，请检查地址和响应格式")
                    Toast.makeText(context, status, Toast.LENGTH_SHORT).show()
                }
            }
        }
        worker = task
        task.start()
    }

    fun localFiles(files: List<Pair<String, () -> java.io.InputStream>>) {
        xmlFiles = files
        autoMatch.run()
    }

    private fun loadXml(open: () -> java.io.InputStream) {
        worker?.interrupt()
        worker = Thread {
            val owner = Thread.currentThread()
            try {
                val bytes = open().use { readSubtitleBytes(it) }
                val parser = android.util.Xml.newPullParser()
                parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                parser.setInput(bytes.inputStream(), null)
                val rows = mutableListOf<Comment>()
                while (parser.nextToken() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (owner.isInterrupted) return@Thread
                    if (parser.eventType == org.xmlpull.v1.XmlPullParser.DOCDECL) throw ServerError("不支持带 DTD 的弹幕文件")
                    if (parser.eventType != org.xmlpull.v1.XmlPullParser.START_TAG || parser.name != "d") continue
                    val fields = parser.getAttributeValue(null, "p").orEmpty().split(',')
                    val seconds = fields.first().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: continue
                    val text = parser.nextText().trim().take(120)
                    if (text.isEmpty()) continue
                    rows.add(Comment((seconds * 1000).toLong(), text, fields.getOrNull(1)?.toIntOrNull() ?: 1,
                        Color.BLACK or (fields.getOrNull(3)?.toIntOrNull() ?: 0xffffff)))
                    if (rows.size > 100000) throw ServerError("弹幕数量超过十万条")
                }
                rows.sortBy { it.time }
                main.post { if (worker === owner) showComments(rows) }
            } catch (error: Exception) {
                main.post { if (worker === owner) information("读取 XML 弹幕失败", failureMessage(error)) }
            }
        }.apply { start() }
    }

    private fun fallbackXml(message: String) {
        status = message
        if (xmlFiles.size == 1 && !prefs.getBoolean("dmLocal", true)) loadXml(xmlFiles.first().second)
    }

    private fun match() {
        if (prefs.getBoolean("dmLocal", true) && xmlFiles.size == 1) return loadXml(xmlFiles.first().second)
        if (shortClip()) return
        if (fongmi) return loadFongmi(keyword)
        val saved = prefs.getLong(item, 0)
        val binding = season?.takeIf { prefs.contains(it) } ?: seriesMatch
        val work = binding?.let { prefs.getLong(it, 0) } ?: 0L
        when {
            saved > 0 -> loadComments(saved)
            work > 0 -> request({ it.episodes(work) }) { episodes ->
                val anchor = prefs.getLong("$binding-anchor", 0)
                val start = episodes.indexOfFirst { it.id == anchor }
                val delta = video.episodeNumber - prefs.getInt("$binding-number", 0)
                val episode = if (start >= 0) episodes.getOrNull(start + delta) else null
                if (episode != null) loadComments(episode.id) else fallbackXml("请手动选择本集")
            }
            else -> request({ it.search(keyword) }) { works ->
                val exact = works.singleOrNull { it.title.equals(keyword, true) }
                if (exact == null || video.seasonNumber > 1) fallbackXml("请手动匹配作品与季")
                else request({ it.episodes(exact.id) }) { episodes ->
                    val result = if (video.seriesId == null) episodes.singleOrNull()
                        else episodes.singleOrNull { it.number > 0 && it.number == video.episodeNumber }
                    if (result == null) fallbackXml("请手动选择本集") else loadComments(result.id)
                }
            }
        }
    }

    private fun loadFongmi(title: String) {
        request({ it.fongmi(title, video) }) { result -> if (result.isEmpty()) fallbackXml("本集没有可用弹幕") else showComments(result) }
    }

    private fun loadComments(id: Long, save: (() -> Unit)? = null) {
        request({ it.comments(id) }) { result -> if (result.isEmpty() && save == null) fallbackXml("本集没有可用弹幕") else showComments(result, save) }
    }

    private fun showComments(result: List<Comment>, save: (() -> Unit)? = null) {
        filterJob?.interrupt()
        filterJob = null
        if (result.isEmpty()) {
            original = emptyList()
            comments = emptyList()
            status = "本集没有可用弹幕"
            Toast.makeText(context, status, Toast.LENGTH_SHORT).show()
        } else {
            save?.invoke()
            scheduledLanes = 0
            original = result
            val words = prefs.getStringSet("dmBlocked", emptySet()).orEmpty()
            val patterns = prefs.getStringSet("dmPatterns", emptySet()).orEmpty().map { Regex(it, RegexOption.IGNORE_CASE) }
            fun publish(rows: List<Comment>) {
                comments = rows
                scheduledLanes = 0
                smoothPos = -1L
                lastDrawAt = 0L
                status = "${comments.size} 条 · 已过滤 ${result.size - comments.size} 条"
                invalidate()
            }
            val top = prefs.getBoolean("dmTop", true)
            val bottom = prefs.getBoolean("dmBottom", true)
            val scroll = prefs.getBoolean("dmScroll", true)
            val merge = prefs.getBoolean("dmMerge", false)
            val conversion = prefs.getString("dmConversion", null)
            filterJob = Thread {
                val owner = Thread.currentThread()
                val convert = chineseConverter(context, conversion)
                val recent = mutableMapOf<String, Long>()
                val filtered = result.mapNotNull { comment ->
                    if (owner.isInterrupted) return@Thread
                    val visible = when (comment.mode) { 4 -> bottom; 5 -> top; else -> scroll }
                    if (!visible || words.any { comment.text.contains(it, true) } || patterns.any { it.containsMatchIn(comment.text) }) return@mapNotNull null
                    val text = convert(comment.text)
                    if (merge) {
                        if (comment.time - (recent[text] ?: -10000L) < 5000) return@mapNotNull null
                        recent[text] = comment.time
                    }
                    Comment(comment.time, text, comment.mode, comment.color)
                }
                main.post { if (filterJob === owner) publish(filtered) }
            }.apply { start() }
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
                        fun remember(all: Boolean, series: Boolean = false) {
                            loadComments(episode.id) {
                                val edit = prefs.edit().putBoolean("dmEnabled", true).putLong(item, episode.id)
                                if (all && season != null) {
                                    edit.putLong(season, work.id).putLong("$season-anchor", episode.id)
                                        .putInt("$season-number", video.episodeNumber)
                                }
                                if (series && seriesMatch != null) edit.putLong(seriesMatch, work.id)
                                    .putLong("$seriesMatch-anchor", episode.id).putInt("$seriesMatch-number", video.episodeNumber)
                                edit.apply()
                            }
                        }
                        if (season != null && video.episodeNumber > 0) choices(episode.title, listOf(
                            "只记住本集" to { remember(false) }, "按本集顺序匹配整季" to { remember(true) },
                            "记住剧集与季号" to { remember(true, true) }))
                        else remember(false)
                    }
                }
            }
        }
    }

    private val connection = DanmakuSettings(prefs, services, choices, input, information, {
        if (original.isNotEmpty()) showComments(original)
    }) {
        stop()
        if (enabled) match()
    }

    fun toggleOption() = if (xmlFiles.isNotEmpty()) ("显示弹幕 · ${if (enabled) "开" else "关"}" to {
        prefs.edit().putBoolean("dmEnabled", !enabled).apply()
        if (enabled) {
            if (address.isEmpty() || shortClip()) loadXml(xmlFiles.first().second) else match()
        } else stop()
    }) else if (address.isNotEmpty()) connection.options()[1] else null

    fun menu() {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.addAll(connection.options())
        if (xmlFiles.isNotEmpty()) options[1] = requireNotNull(toggleOption())
        for ((label, open) in xmlFiles) options.add("同目录弹幕 · $label" to {
            prefs.edit().putBoolean("dmEnabled", true).apply()
            loadXml(open)
        })
        if (address.isNotEmpty()) {
            fun search(title: String) {
                if (fongmi) loadFongmi(title) else manual(title)
            }
            options.add("按片名查找 · $keyword" to { search(keyword) })
            options.add("手动搜索" to { input("输入作品名", false) { if (it.isNotEmpty()) search(it) } })
            if (!fongmi) options.add("清除本集及本季匹配" to {
                val edit = prefs.edit().remove(item)
                if (seriesMatch != null) edit.remove(seriesMatch).remove("$seriesMatch-anchor").remove("$seriesMatch-number")
                if (season != null) edit.remove(season).remove("$season-anchor").remove("$season-number")
                edit.apply()
                stop()
                if (enabled) match()
            })
        }
        options.addAll(PlayerSettings(prefs, choices, { applyStyle(); if (original.isNotEmpty()) showComments(original) }).danmakuStyle(defaultReduced))
        options.add("弹幕额外偏移 · $manualOffset ms" to {
            choices("弹幕时间偏移", listOf(-5000, -1000, -100, 0, 100, 1000, 5000).map { step ->
                (if (step == 0) "归零" else "$step ms") to {
                    manualOffset = if (step == 0) 0L else manualOffset + step
                    invalidate()
                }
            })
        })
        choices("弹幕 · $status", options)
    }
}

internal class DanmakuSettings(
    private val prefs: SharedPreferences,
    private val services: CoveServices,
    private val choices: (String, List<Pair<String, () -> Unit>>) -> Unit,
    private val input: (String, Boolean, (String) -> Unit) -> Unit,
    private val information: (String, String) -> Unit,
    private val filterChanged: (() -> Unit)? = null,
    private val changed: () -> Unit
) {
    private val address get() = prefs.danmuAddress(services)
    private val fongmi get() = prefs.getBoolean("dmFongmi", false)

    private fun blocked(key: String = "dmBlocked") = prefs.getStringSet(key, emptySet()).orEmpty()

    private fun editBlocked(key: String = "dmBlocked") {
        fun save(words: Set<String>) {
            prefs.edit().putStringSet(key, words).apply()
            (filterChanged ?: changed)()
            editBlocked(key)
        }
        val label = if (key == "dmPatterns") "正则表达式" else "屏蔽词"
        choices("弹幕$label（忽略大小写）", listOf("添加$label" to {
            input("输入$label", false) { value ->
                if (key == "dmPatterns" && (value.length > 120 || runCatching { Regex(value.trim()) }.isFailure)) {
                    information("正则表达式无效", "请检查格式，最多 120 个字符")
                } else if (value.isNotBlank()) save(blocked(key) + value.trim())
            }
        }) + blocked(key).sorted().map { word -> "删除 · $word" to { save(blocked(key) - word) } })
    }

    fun options(): List<Pair<String, () -> Unit>> {
        val source = when {
            address.isEmpty() -> "未设置"
            !prefs.contains("dmAddress") -> "弹弹Play（内置）"
            fongmi -> "FongMi"
            !prefs.getString("dmAppId", null).isNullOrEmpty() -> "弹弹Play"
            else -> "LogVar v2"
        }
        val enabled = address.isNotEmpty() && prefs.getBoolean("dmEnabled", false)
        return listOf("弹幕接口 · $source" to { configure() }, "显示弹幕 · ${if (enabled) "开" else "关"}" to {
            if (address.isEmpty()) configure() else {
                prefs.edit().putBoolean("dmEnabled", !prefs.getBoolean("dmEnabled", false)).apply()
                changed()
            }
        }, "弹幕屏蔽词 · ${blocked().size}" to { editBlocked() },
            "弹幕正则过滤 · ${blocked("dmPatterns").size}" to { editBlocked("dmPatterns") })
    }

    fun configure() {
        choices("选择弹幕接口", buildList {
            if (services.dandanUrl.isNotEmpty()) add("弹弹Play（内置）" to {
                val edit = prefs.edit().putBoolean("dmEnabled", true)
                if (prefs.contains("dmAddress")) {
                    edit.remove("dmAddress").remove("dmProtectedUrl").remove("dmFongmi").remove("dmAppId").remove("dmAppSecret").remove("dmEncrypted")
                    clearMatches(edit)
                }
                edit.apply()
                changed()
            })
            add("LogVar v2" to { configure(false) })
            add("FongMi" to { configure(true) })
            add("弹弹Play（自定义）" to { configure(false, official = true) })
        })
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

    fun saveEndpoint(value: String, useFongmi: Boolean, id: String = "", secret: String = "", enabled: Boolean = true) {
        val prior = address
        val session = MediaServices.sessionOnly && (secret.isNotEmpty() || '?' in value)
        val encrypted = !session && secret.isNotEmpty()
        val edit = prefs.edit().remove("dmProtectedUrl")
        try {
            val addressKey = when {
                session -> {
                    MediaServices.save(prefs, "danmu", org.json.JSONArray(listOf(value, secret)))
                    "session"
                }
                '?' in value -> {
                    edit.putString("dmProtectedUrl", TokenKey.encrypt("danmu-url", value))
                    "encrypted"
                }
                else -> value
            }
            edit.putString("dmAddress", addressKey).putBoolean("dmEnabled", enabled && value.isNotEmpty())
                .putBoolean("dmFongmi", useFongmi).putString("dmAppId", id)
                .putString("dmAppSecret", if (encrypted) TokenKey.encrypt("danmu-$id", secret) else "")
                .putBoolean("dmEncrypted", encrypted)
        } catch (_: Exception) {
            return information("弹幕接口", "无法保存授权信息，请检查设备密钥库")
        }
        if (!prefs.contains("dmAddress") || value != prior || useFongmi != fongmi || id != prefs.getString("dmAppId", "")) {
            clearMatches(edit)
        }
        if (!edit.commit()) return information("弹幕接口", "配置保存失败")
        changed()
    }

    private fun clearMatches(edit: SharedPreferences.Editor) {
        prefs.all.keys.filter { it.startsWith("dmSeries-") || it.startsWith("dmSeason-") || it.startsWith("dmItem-") }.forEach { edit.remove(it) }
    }
}
