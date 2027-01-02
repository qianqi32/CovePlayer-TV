package com.coveplayer.client

import android.content.ContentResolver
import android.content.SharedPreferences
import android.net.Uri
import com.coveplayer.core.Account
import com.coveplayer.core.ServerError
import org.json.JSONArray
import org.json.JSONObject

// 云同步仅使用观影偏好白名单。队列和标记仅在用户明确选择时写入本地文件。
internal object ProfileBackup {
    private val flags = setOf("dmScroll", "dmTop", "dmBottom", "dmMerge", "dmLocal", "detailWarm", "nextWifi", "prefetch", "next", "skipIntro", "skipCredits", "disabled", "homeResume", "dmReduced",
        "rememberSearch", "reduceEffects", "kernelFallback", "rememberKernel", "directResume", "simpleHud",
        "hudLogo", "hudServer", "hudClock", "hudNetwork", "hudFollow", "hudHeat", "hudThumbnail", "hudOsd", "confirmExit")
    val numbers = mapOf(
        "refreshPauseMs" to listOf(0, 1500, 2500),
        "nextMiB" to listOf(0, 32, 64, 128),
        "rangeMiB" to listOf(0, 8, 16, 32, 64, 128),
        "seekForward" to (1..600).toList(), "seekBack" to (1..600).toList(),
        "hudSeconds" to listOf(3, 5, 8, 10, 15, 30),
        "seekSeconds" to listOf(5, 10, 15, 30, 60),
        "longPressSpeed" to listOf(20, 25, 30, 40),
        "resumeBackSeconds" to listOf(0, 3, 5, 10),
        "audioBoostDb" to listOf(0, 3, 6, 9, 12, 15),
        "exoBufferSeconds" to listOf(0, 6, 12, 18, 30, 60),
        "subtitleOpacity" to listOf(0, 25, 50, 75, 100),
        "mpvLanes" to listOf(0, 2, 3, 4),
        "mpvCacheMiB" to listOf(16, 32, 64, 128), "mdkBufferSeconds" to listOf(4, 8, 15, 30),
        "quality" to (0..3).toList(), "dmSize" to listOf(14, 18, 20, 24, 30),
        "dmOpacity" to listOf(30, 50, 70, 85, 100), "dmArea" to listOf(25, 50, 75, 100),
        "dmMinimum" to listOf(0, 1, 3, 5, 10),
        "dmDuration" to listOf(4000, 6000, 8000, 10000, 12000)
    )
    private val policies = setOf("关闭", "仅显示跳过按钮", "自动跳过")
    val labels = mapOf(
        "skipIntroPolicy" to policies, "skipCreditsPolicy" to policies,
        "completion" to setOf("原有逻辑", "85%", "90%", "95%", "98%"),
        "sourceOrder" to setOf("自动选择", "优先直放", "优先高分辨率", "优先高码率", "优先 Dolby Vision", "优先 HDR", "优先低码率", "每次询问"),
        "chineseSubs" to setOf("保留原文", "转简体", "转繁体"),
        "assOverride" to setOf("原样", "仅缩放", "强制覆盖", "剥离特效"),
        "cardSize" to setOf("大", "中", "小"),
        "mpvShader" to setOf("关闭", "Anime4K A · 高效", "Anime4K B · 高效", "Anime4K C · 高效",
            "Anime4K A · 画质", "Anime4K B · 画质", "Anime4K C · 画质", "FSR 1.0", "自适应锐化"),
        "mpvDecoder" to setOf(MPV_COPY, MPV_ZERO_COPY, "软件优先"), "mdkDecoder" to nativeDecoderModes,
        "kernel" to setOf(AUTO, EXO, "MPV", "MDK"),
        "exoSurface" to setOf(SURFACE_VIEW, TEXTURE_VIEW),
        "videoDecoder" to decoderModes, "audioDecoder" to decoderModes,
        "audioProcessing" to setOf("原始", "人声清晰", "夜间动态压缩"),
        "dmConversion" to setOf("保留原文", "转简体", "转繁体"),
        "seekCapture" to setOf("关闭", "仅本地与局域网（推荐）", "全部片源"),
        "secondarySize" to setOf("小", "标准", "大"),
        "resize" to setOf("适应屏幕", "裁剪铺满", "拉伸"), "size" to setOf("小", "标准", "大", "特大"),
        "color" to setOf("白色", "黄色", "青色"), "position" to setOf("底部", "稍高", "上移"),
        "subtitlePreset" to subtitlePresets.keys, "subtitleEdge" to setOf("描边", "阴影", "无"),
        "homeType" to setOf("Movie,Series", "Movie,Series,Episode", "Movie", "Series", "Episode"),
        "refreshRateMode" to RefreshRateMode.entries.map { it.name }.toSet()
    )
    private val keys = flags + numbers.keys + labels.keys + setOf("speed", "audio", "text", "subtitleFont")
    private const val format = "CovePlayer-TV-preferences-v1"
    private const val maxBytes = 1024 * 1024
    private val marker = Regex("markers-.+-(start|end|credits)")

    enum class Section(val label: String) {
        ALL("全部偏好"), PLAYER("首页、播放和字幕"), DANMAKU("弹幕样式")
    }

    fun writeFile(resolver: ContentResolver, uri: Uri, prefs: SharedPreferences, account: Account?,
                  queue: JSONArray) {
        val backup = export(prefs)
        if (account != null) {
            val markers = JSONObject()
            prefs.all.forEach { (key, value) ->
                if (marker.matches(key) && value is Long) markers.put(key, value)
            }
            backup.put("serverId", account.serverId).put("userId", account.userId)
                .put("queue", queue).put("markers", markers)
        }
        val bytes = backup.toString().toByteArray()
        if (bytes.size > maxBytes) throw ServerError("备份超过 1 MiB，请单独导出偏好")
        val output = resolver.openOutputStream(uri, "wt") ?: throw ServerError("无法写入备份文件")
        output.use { it.write(bytes) }
    }

    fun readFile(resolver: ContentResolver, uri: Uri): JSONObject {
        val input = resolver.openInputStream(uri) ?: throw ServerError("无法读取备份文件")
        val bytes = ByteArray(maxBytes + 1)
        var size = 0
        input.use {
            while (size < bytes.size) {
                val count = it.read(bytes, size, bytes.size - size)
                if (count < 0) break
                size += count
            }
        }
        if (size == bytes.size) throw ServerError("偏好备份超过 1 MiB")
        val backup = try {
            JSONObject(String(bytes, 0, size, Charsets.UTF_8))
        } catch (error: org.json.JSONException) {
            throw ServerError("备份文件的 JSON 格式无效")
        }
        if (backup.optString("format") in listOf(CovePreferences.LOCAL, CovePreferences.ENCRYPTED)) return backup
        if (backup.optString("format") != format || backup.optJSONObject("preferences") == null) {
            throw ServerError("请选择 CovePlayer TV 偏好备份")
        }
        return backup
    }

    fun restoreMarkers(prefs: SharedPreferences, values: JSONObject) {
        val edit = prefs.edit()
        prefs.all.keys.filter(marker::matches).forEach { edit.remove(it) }
        for (key in values.keys()) {
            val value = values.opt(key)
            if (!marker.matches(key) || (value !is Int && value !is Long)) throw ServerError("片段标记格式无效")
            val time = values.getLong(key)
            if (time < 0 || time == Long.MAX_VALUE) throw ServerError("片段时间无效")
            val prefix = key.substringBeforeLast('-')
            if (!key.endsWith("-credits")) {
                val start = values.optLong("$prefix-start", -1)
                val end = values.optLong("$prefix-end", -1)
                if (start < 0 || end <= start) throw ServerError("片头标记起止时间无效")
            }
            edit.putLong(key, time)
        }
        if (!edit.commit()) throw ServerError("保存标记失败，请检查存储空间")
    }

    fun readQueue(entries: JSONArray): Map<String, String> {
        val result = linkedMapOf<String, String>()
        for (index in 0 until entries.length()) {
            val entry = entries.optJSONObject(index) ?: throw ServerError("播放队列格式无效")
            val id = entry.opt("id")
            val title = entry.opt("title")
            if (id !is String || id.isBlank() || id in result || title !is String) throw ServerError("播放队列条目无效")
            result[id] = title
        }
        return result
    }

    fun export(prefs: SharedPreferences): JSONObject {
        val values = JSONObject()
        prefs.all.filterKeys { it in keys }.forEach { (key, value) -> values.put(key, value) }
        return JSONObject().put("format", format).put("preferences", values)
    }

    fun importCove(prefs: SharedPreferences, source: JSONObject): Pair<JSONObject, String> {
        val backup = export(prefs)
        val target = backup.getJSONObject("preferences")
        val summary = mutableListOf<String>()
        fun set(key: String, name: String, value: Any) {
            target.put(key, value)
            val label = if (value is Boolean) (if (value) "开" else "关") else value.toString()
            summary.add("$name  $label")
        }
        (source.opt("autoPlayNext") as? Boolean)?.let { set("next", "自动连播", it) }
        val speed = (source.opt("defaultSpeed") as? Number)?.toFloat()
        if (speed != null && speed in speeds) set("speed", "倍速", speed)
        fun skip(field: String, key: String, name: String) {
            val value = source.optString(field)
            val policy = when (value) {
                "off" -> "关闭"
                "showButton" -> "仅显示跳过按钮"
                "automatic" -> "自动跳过"
                else -> return
            }
            set(key + "Policy", name, policy)
        }
        skip("introSkipPolicy", "skipIntro", "自动跳片头")
        skip("outroSkipPolicy", "skipCredits", "自动跳片尾")
        val modes = mapOf("automatic" to "自动", "preferSoftware" to "软件优先", "preferHardware" to "硬件优先")
        modes[source.optString("exoVideoDecoderPreference")]?.let { set("videoDecoder", "视频解码", it) }
        modes[source.optString("exoAudioDecoderPreference")]?.let { set("audioDecoder", "音频解码", it) }
        val languages = mapOf("chinese" to "zh", "english" to "en", "japanese" to "ja", "korean" to "ko")
        languages[source.optString("audioLanguage")]?.let { set("audio", "音轨", it) }
        languages[source.optString("subtitleLanguage")]?.let { set("text", "字幕语言", it) }
        fun danmaku(field: String, key: String, name: String, scale: Int) {
            val value = (source.opt(field) as? Number)?.toDouble() ?: return
            if (value <= 0 || value > 100) return
            val nearest = numbers.getValue(key).minBy { kotlin.math.abs(it - value * scale) }
            set(key, name, nearest)
        }
        danmaku("danmakuFontSize", "dmSize", "弹幕字号 (dp)", 1)
        danmaku("danmakuDuration", "dmDuration", "穿屏时间 (ms)", 1000)
        danmaku("danmakuOpacity", "dmOpacity", "不透明度 (%)", 100)
        danmaku("danmakuArea", "dmArea", "显示区域 (%)", 100)
        if (summary.isEmpty()) throw ServerError("文件中没有可迁移的电视端偏好")
        return backup to summary.joinToString("\n")
    }

    fun link(prefs: SharedPreferences, folder: LocalMedia.Entry, name: String) {
        prefs.edit().putString("syncFolder", folder.source).putString("syncName", name)
            .putString("syncBase", export(prefs).getJSONObject("preferences").toString()).apply()
    }

    fun disconnect(prefs: SharedPreferences) {
        prefs.edit().remove("syncFolder").remove("syncName").remove("syncBase").apply()
    }

    fun sync(prefs: SharedPreferences, local: LocalMedia) {
        val source = prefs.getString("syncFolder", null) ?: return
        val name = prefs.getString("syncName", null) ?: throw ServerError("未设置备份名称")
        val folder = local.list("folders").find { it.source == source } ?: throw ServerError("同步目录已移除")
        val dav = local.webDav(folder)
        val remote = dav.preferences(name) ?: throw ServerError("备份为空")
        val baseline = JSONObject(prefs.getString("syncBase", null) ?: throw ServerError("请重新关联备份"))
        val device = export(prefs).getJSONObject("preferences")
        val cloud = remote.data.getJSONObject("preferences")
        var upload = false
        // 分别与上次同步值比较，避免一台电视覆盖另一台刚改过的偏好。
        for (key in keys) {
            val before = baseline.opt(key)
            val here = device.opt(key)
            val there = cloud.opt(key)
            if (here == there || here == before) continue
            if (there != before) throw ServerError("两端修改了同一偏好，请手动选择上传或恢复")
            if (here == null) cloud.remove(key) else cloud.put(key, here)
            upload = true
        }
        val edit = prepare(prefs, remote.data)
        if (upload) {
            val tag = remote.tag?.takeIf { it.startsWith('"') && it.endsWith('"') }
                ?: throw ServerError("服务器未提供强 ETag，请手动上传")
            dav.preferences(name, remote.data, tag)
        }
        if (!edit.putString("syncBase", cloud.toString()).commit()) throw ServerError("保存同步偏好失败")
    }

    fun restore(prefs: SharedPreferences, backup: JSONObject, section: Section = Section.ALL) {
        if (!prepare(prefs, backup, section).commit()) throw ServerError("保存偏好失败，请检查存储空间")
    }

    private fun prepare(prefs: SharedPreferences, backup: JSONObject,
                        section: Section = Section.ALL): SharedPreferences.Editor {
        if (backup.optString("format") != format) throw ServerError("请选择 CovePlayer TV 偏好备份")
        val values = backup.getJSONObject("preferences")
        val edit = prefs.edit()
        for (key in keys) {
            if (section == Section.PLAYER && key.startsWith("dm")) continue
            if (section == Section.DANMAKU && !key.startsWith("dm")) continue
            val value = values.opt(key)
            when {
                value == null -> edit.remove(key)
                key in flags && value is Boolean -> edit.putBoolean(key, value)
                value is Int && value in numbers[key].orEmpty() -> edit.putInt(key, value)
                key == "mpvDecoder" && (value == "自动" || value == "硬件优先") -> edit.putString(key, MPV_COPY)
                value is String && value in labels[key].orEmpty() -> edit.putString(key, value)
                key in listOf("audio", "text") && value is String && value.length in 1..64 -> edit.putString(key, value)
                key == "subtitleFont" && value is String && value.length in 1..100 &&
                    value.substringAfterLast('/').substringAfterLast('\\') == value &&
                    value.substringAfterLast('.').lowercase() in setOf("ttf", "otf", "ttc") -> edit.putString(key, value)
                key == "speed" && value is Number && value.toFloat() in speeds ->
                    edit.putFloat(key, value.toFloat())
                else -> throw ServerError("备份包含无效的偏好值")
            }
        }
        return edit
    }
}
