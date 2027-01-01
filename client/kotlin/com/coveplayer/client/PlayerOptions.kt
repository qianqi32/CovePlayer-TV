package com.coveplayer.client

import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import androidx.media3.common.C
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import com.coveplayer.core.Stream
import com.coveplayer.core.MediaSegment
import com.coveplayer.core.Video

internal val decoderModes = setOf("自动", "硬件优先", "软件优先")
internal val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)

internal class PlayerOptions(
    private val player: KernelSession,
    private val video: Video,
    private val stream: Stream,
    private val prefs: SharedPreferences,
    private val choices: (String, List<Pair<String, () -> Unit>>) -> Unit,
    private val information: (String, String) -> Unit,
    private val timeline: SubtitleTimeline,
    private val second: SubtitleTimeline,
    private val prefetch: PlaybackPrefetch.Session? = null,
    private val bluRay: BluRayTitle? = null,
    private val changeAngle: ((Int, Long) -> Unit)? = null
) {
    private fun frameMenu() {
        if (!player.active.canStepFrame) return
        fun step(backward: Boolean) {
            player.stepFrame(backward)
            frameMenu()
        }
        choices("逐帧播放", listOf("下一帧" to { step(false) }, "上一帧" to { step(true) }, "完成" to {}))
    }

    private val sizes = linkedMapOf("小" to 0.04f, "标准" to 0.0533f, "大" to 0.07f, "特大" to 0.09f)
    private val colors = linkedMapOf("白色" to Color.WHITE, "黄色" to Color.YELLOW, "青色" to Color.CYAN)
    private val positions = linkedMapOf("底部" to 0.08f, "稍高" to 0.16f, "上移" to 0.26f)
    private val modes = linkedMapOf("适应屏幕" to AspectRatioFrameLayout.RESIZE_MODE_FIT,
        "裁剪铺满" to AspectRatioFrameLayout.RESIZE_MODE_ZOOM, "拉伸" to AspectRatioFrameLayout.RESIZE_MODE_FILL)
    private val speed get() = prefs.getFloat("speed", 1f)
    private val intro = video.chapters.firstOrNull { it.marker == "片头开始" }
    private val introEnd = video.chapters.firstOrNull { it.marker == "片头结束" && it.startMs > (intro?.startMs ?: -1) }
        ?: intro?.let { opening ->
            video.chapters.firstOrNull { it.startMs > opening.startMs && it.startMs - opening.startMs in 1..300_000L }
        }
    private val credits = video.chapters.firstOrNull { it.marker == "片尾开始" }
    private var skippedIntro = false
    private var skippedCredits = false
    private var draftStart: Long? = null
    private val markerKey = "markers-${video.id}"
    private val seasonMarkerKey = video.seasonId?.let { "markers-season-$it" } ?: video.seriesId?.let { "markers-series-$it" }
    var segments = emptyList<MediaSegment>()
    var community = emptyList<MediaSegment>()
    var segmentStatus = "正在读取服务器标记"

    private fun savedRange(prefix: String, introRange: Boolean, duration: Long): LongRange? {
        val custom = prefs.getLong(if (introRange) "$prefix-start" else "$prefix-credits", -1)
        if (custom < 0) return null
        val end = if (introRange) prefs.getLong("$prefix-end", -1) else duration
        return if (end in (custom + 1)..duration) custom until end else null
    }

    private fun range(introRange: Boolean, duration: Long): LongRange? {
        savedRange(markerKey, introRange, duration)?.let { return it }
        seasonMarkerKey?.let { savedRange(it, introRange, duration) }?.let { return it }
        val segment = segments.firstOrNull { it.intro == introRange && it.endMs <= duration }
        if (segment != null) return segment.startMs until segment.endMs
        if (introRange && intro != null && introEnd != null && introEnd.startMs < duration) {
            return intro.startMs until introEnd.startMs
        }
        if (!introRange && credits != null && credits.startMs in 1 until duration) return credits.startMs until duration
        return community.firstOrNull { it.intro == introRange && it.endMs <= duration }?.let { it.startMs until it.endMs }
    }

    fun creditsTarget(duration: Long): Long? = range(false, duration)?.let { span ->
        // 片尾跳过终点可能恰好是文件结束，预热实际可定位的最后一帧附近。
        minOf(span.last + 1, (duration - 1000).coerceAtLeast(span.first))
    }

    // 每段只跳一次，用户回退时可以重看。手动范围优先于服务端片段和章节。
    fun updateMarkedSection(prompt: (String?, Long) -> Unit, skip: (String, Long) -> Unit) {
        val position = player.currentPosition
        val duration = player.duration
        if (duration <= 0 || !player.isCurrentMediaItemSeekable) return prompt(null, 0)
        val opening = if (draftStart == null) range(true, duration) else null
        val ending = range(false, duration)
        if (opening != null && position in opening) {
            val policy = player.settings.skipPolicy("skipIntro")
            if (policy == "关闭") return prompt(null, 0)
            if (!skippedIntro && policy == "自动跳过") {
                skippedIntro = true
                skip("片头", opening.last + 1)
            } else return prompt("跳过片头  ›", opening.last + 1)
        } else if (ending != null && position in ending) {
            val policy = player.settings.skipPolicy("skipCredits")
            if (policy == "关闭") return prompt(null, 0)
            if (!skippedCredits && policy == "自动跳过") {
                if (duration - ending.last - 1 >= 20_000L) {
                    return prompt("检测到片尾后还有 ${((duration - ending.last - 1) / 1000)} 秒内容，可能含彩蛋 · 按确认跳过", ending.last + 1)
                }
                skippedCredits = true
                skip("片尾", ending.last + 1)
            } else return prompt("跳过片尾  ›", ending.last + 1)
        }
        prompt(null, 0)
    }

    private fun markers(skip: (String, Long) -> Unit) {
        val at = player.currentPosition
        val duration = player.duration
        if (duration <= 0 || !player.isCurrentMediaItemSeekable) {
            information("片头片尾", "当前媒体暂时无法定位")
            return
        }
        fun time(ms: Long) = "%02d:%02d:%02d".format(ms / 3600000, ms / 60000 % 60, ms / 1000 % 60)
        val options = mutableListOf<Pair<String, () -> Unit>>()
        for (opening in listOf(true, false)) {
            val span = range(opening, duration) ?: continue
            val name = if (opening) "片头" else "片尾"
            options.add("跳过$name   ${time(span.first)} – ${time(span.last + 1)}" to {
                if (opening) skippedIntro = true else skippedCredits = true
                skip(name, span.last + 1)
            })
        }
        options.add("标为片头起点" to { draftStart = at })
        if (draftStart != null) options.add("取消本次标记" to { draftStart = null })
        val start = draftStart ?: prefs.getLong("$markerKey-start",
            seasonMarkerKey?.let { prefs.getLong("$it-start", 0) } ?: 0)
        options.add("标为片头终点 · 起点 ${time(start)}" to {
            if (at <= start || at >= duration) information("片头", "片头终点须晚于起点且早于影片结束")
            else {
                val edit = prefs.edit().putLong("$markerKey-start", start).putLong("$markerKey-end", at)
                seasonMarkerKey?.let { edit.putLong("$it-start", start).putLong("$it-end", at) }
                edit.apply()
                draftStart = null
            }
        })
        if (at in 1 until duration) options.add("标为片尾起点" to {
            val edit = prefs.edit().putLong("$markerKey-credits", at)
            seasonMarkerKey?.let { edit.putLong("$it-credits", at) }
            edit.apply()
        })
        options.add("清除本片/本季手动标记" to {
            draftStart = null
            val edit = prefs.edit().remove("$markerKey-start").remove("$markerKey-end").remove("$markerKey-credits")
            seasonMarkerKey?.let { edit.remove("$it-start").remove("$it-end").remove("$it-credits") }
            edit.apply()
        })
        choices("片头片尾 · ${time(at)}\n$segmentStatus", options)
    }

    fun applyPreferences() {
        player.active.configure(player.speed, modes.getValue(selection("resize", modes)),
            sizes.getValue(selection("size", sizes)), positions.getValue(selection("position", positions)),
            colors.getValue(selection("color", colors)))
        applySubtitleStyle()
    }

    fun applySubtitleStyle() {
        player.active.subtitles?.let { style(it) }
        style(timeline.overlay)
        style(second.overlay)
        val size = sizes.getValue(selection("secondarySize", sizes))
        second.overlay.setFractionalTextSize(size)
    }

    private fun style(subtitles: androidx.media3.ui.SubtitleView) {
        val preset = prefs.getString("subtitlePreset", "影院默认")
        val presetSize = mapOf("动漫描边" to "大", "黑底高对比" to "大", "柔和护眼" to "标准", "纯净大字" to "特大")[preset]
        val presetColor = mapOf("动漫描边" to "白色", "黑底高对比" to "黄色", "柔和护眼" to "青色", "纯净大字" to "白色")[preset]
        subtitles.setFractionalTextSize(sizes.getValue(presetSize ?: selection("size", sizes)))
        subtitles.setBottomPaddingFraction(positions.getValue(selection("position", positions)))
        subtitles.setApplyEmbeddedStyles(selection("color", colors) == "白色" && selection("size", sizes) == "标准")
        subtitles.setStyle(CaptionStyleCompat(colors.getValue(presetColor ?: selection("color", colors)),
            if (preset == "黑底高对比") Color.BLACK else Color.TRANSPARENT, Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, subtitleTypeface(subtitles)))
    }

    private fun subtitleTypeface(subtitles: androidx.media3.ui.SubtitleView): Typeface? {
        val name = prefs.getString("subtitleFont", null)?.takeIf { it.isNotBlank() } ?: return null
        val file = java.io.File(subtitles.context.applicationContext.filesDir, "subtitle-fonts/$name")
        return runCatching { if (file.isFile) Typeface.createFromFile(file) else null }.getOrNull()
    }

    private fun selection(key: String, values: Map<String, *>): String {
        val saved = prefs.getString(key, null)
        return saved?.takeIf { it in values } ?: if (key == "size" || key == "secondarySize") "标准" else values.keys.first()
    }

    private fun setting(title: String, key: String, values: Map<String, *>): Pair<String, () -> Unit> {
        val selected = selection(key, values)
        return "$title · $selected" to {
            choices(title, values.keys.map { label ->
                (if (label == selected) "✓  $label" else label) to {
                    prefs.edit().putString(key, label).apply()
                    applyPreferences()
                }
            })
        }
    }

    fun chooseAspect() = setting("画面比例", "resize", modes).second()

    fun chooseSpeed() {
        choices("播放速度", speeds.map { value ->
            (if (speed == value) "✓  ${value}×" else "${value}×") to {
                prefs.edit().putFloat("speed", value).apply()
                applyPreferences()
            }
        })
    }

    fun show(
        danmaku: () -> Unit,
        toggleDanmaku: Pair<String, () -> Unit>?,
        queue: () -> Unit,
        cast: (() -> Unit)?,
        discTitles: (() -> Unit)?,
        skip: (String, Long) -> Unit,
        openPanel: ((String) -> Unit)? = null
    ) {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add(privacyOption())
        toggleDanmaku?.let { options.add(it) }
        for ((label, key) in listOf("播放信息 OSD" to "hudOsd", "弹幕热力图" to "hudHeat")) {
            fun enabled() = player.settings.getBoolean(key, key == "hudHeat")
            options.add("$label · ${if (enabled()) "开" else "关"}" to {
                player.settings.edit().putBoolean(key, !enabled()).apply()
            })
        }
        options.add("播放速度 · ${player.savedSpeed}×" to {
            val speedChoices = listOf(
                "当前速度 · ${player.savedSpeed}×" to ::chooseSpeed,
                "长按倍速 · ${player.longPressSpeed}×" to {
                    val current = player.settings.getInt("longPressSpeed", 20)
                    choices("长按倍速", ProfileBackup.numbers.getValue("longPressSpeed").map { value ->
                        (if (value == current) "✓  ${value / 10f}×" else "${value / 10f}×") to {
                            player.settings.edit().putInt("longPressSpeed", value).apply()
                        }
                    })
                }
            )
            choices("播放速度", speedChoices)
        })
        val sourceItems = mutableListOf<Pair<String, () -> Unit>>()
        if (openPanel != null && stream.method != "Local") sourceItems.add("画质" to { openPanel("画质") })
        if (openPanel != null && stream.method in listOf("DirectPlay", "DirectStream", "Transcode")) {
            sourceItems.add("其他服务器片源" to { openPanel("其他服务器片源") })
            sourceItems.add("切换服务器线路" to { openPanel("切换服务器线路") })
        }
        if (openPanel != null && video.sources.size > 1) sourceItems.add("版本" to { openPanel("版本") })
        if (discTitles != null) sourceItems.add("蓝光标题" to discTitles)
        if (bluRay != null && bluRay.angleCount > 1 && changeAngle != null) {
            val selected = bluRay.angle.coerceIn(0, bluRay.angleCount - 1)
            sourceItems.add("蓝光角度 · ${selected + 1}/${bluRay.angleCount}" to {
                choices("蓝光角度", (0 until bluRay.angleCount).map { angle ->
                    (if (angle == selected) "✓  角度 ${angle + 1}" else "角度 ${angle + 1}") to {
                        if (angle != selected) changeAngle(angle, player.currentPosition)
                    }
                })
            })
        }
        if (sourceItems.isNotEmpty()) options.add("画质与片源" to { choices("画质与片源", sourceItems) })

        val displayItems = mutableListOf<Pair<String, () -> Unit>>()
        displayItems.add(setting("画面比例", "resize", modes))
        displayItems.add("刷新率匹配 · ${player.refreshRateDetails()}" to {
            information("刷新率匹配", "当前状态\t${player.refreshRateDetails()}\n可在「设置 → 播放 → 刷新率匹配」中调整策略。")
        })
        if (player.active.canStepFrame) displayItems.add("逐帧播放" to ::frameMenu)
        options.add("画面与显示" to { choices("画面与显示", displayItems) })

        val audioItems = mutableListOf<Pair<String, () -> Unit>>()
        if (player.active.name == "MPV" || player.active.name == EXO && Build.VERSION.SDK_INT >= 28) {
            audioItems.add(PlayerSettings(player.settings, choices, {
                player.active.processing(player.settings.getString("audioProcessing", "原始") ?: "原始")
            }).processing())
        }
        if (player.active.supportsAudioDelay) {
            audioItems.add("音画同步偏移 · ${player.active.audioDelayMs} ms" to ::adjustAudioDelay)
        }
        if (player.active.supportsAudioBoost) {
            val db = player.active.audioBoostDb
            val boostText = if (db == 0) "关闭" else "+$db dB"
            audioItems.add("音量增强 · $boostText" to {
                choices("音量增强", ProfileBackup.numbers.getValue("audioBoostDb").map { value ->
                    val label = if (value == 0) "关闭" else "+$value dB"
                    (if (value == db) "✓  $label" else label) to {
                        player.settings.edit().putInt("audioBoostDb", value).apply()
                        player.active.setAudioBoost(value)
                    }
                })
            })
        }
        if (audioItems.isNotEmpty()) options.add("音频设置" to { choices("音频设置", audioItems) })

        options.add("字幕与弹幕" to {
            choices("字幕与弹幕", listOf("字幕样式" to ::subtitleStyle, "弹幕" to danmaku))
        })

        val chapterItems = mutableListOf<Pair<String, () -> Unit>>("片头片尾" to { markers(skip) })
        val at = player.currentPosition
        if (video.chapters.isNotEmpty()) {
            val current = video.chapters.indexOfLast { it.startMs <= at }
            chapterItems.add("章节" to {
                choices("章节", video.chapters.mapIndexed { index, chapter ->
                    val seconds = chapter.startMs / 1000
                    val time = "%02d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
                    val prefix = if (current == index) "✓  " else ""
                    "$prefix$time   ${chapter.name}" to { player.seekTo(chapter.startMs) }
                })
            })
        }
        chapterItems.addAll(PlayerSettings(player.settings, choices).skipPolicies())
        options.add("片头片尾与章节" to { choices("片头片尾与章节", chapterItems) })

        val kernel = player.active.name
        val advancedItems = mutableListOf<Pair<String, () -> Unit>>()
        if (kernels.size > 1) options.add("播放内核 · $kernel" to { player.menu(choices) })
        advancedItems.add("$kernel 高级设置" to {
            choices("$kernel · 下次启动内核生效",
                PlayerSettings(player.decoderPrefs, choices, bufferPrefs = player.settings).advanced(kernel))
        })
        if (openPanel != null && !stream.hls && bluRay == null && stream.method !in listOf("DLNA", "Transcode"))
            advancedItems.add("外部播放器" to { openPanel("外部播放器") })
        if (openPanel != null) options.add("睡眠定时" to { openPanel("睡眠定时") })
        options.add("管理播放队列" to queue)
        if (cast != null) advancedItems.add("投屏到 Google Cast" to cast)
        options.add("内核与高级" to { choices("内核与高级", advancedItems) })

        options.add("播放信息" to ::showInfo)
        choices("更多选项", options)
    }

    fun showInfo() = information(video.title, playbackInfo())

    fun adjustAudioDelay() {
        val current = player.active.audioDelayMs
        val steps = listOf(-500L, -100L, 100L, 500L).map { step ->
            val label = if (step > 0) "音频延后 $step ms" else "音频提前 ${-step} ms"
            label to {
                player.active.setAudioDelay(current + step)
                adjustAudioDelay()
            }
        }
        choices("音画同步偏移 · $current ms", steps + listOf("归零" to { player.active.setAudioDelay(0L) }, "完成" to {}))
    }

    fun adjustEmbeddedSubtitleDelay() {
        val current = player.active.embeddedSubtitleDelayMs
        val steps = listOf(-1000L, -100L, 100L, 1000L).map { step ->
            val label = if (step > 0) "延后 $step ms" else "提前 ${-step} ms"
            label to {
                player.active.setEmbeddedSubtitleDelay(current + step)
                adjustEmbeddedSubtitleDelay()
            }
        }
        choices("内置字幕偏移 · $current ms", steps + listOf("归零" to { player.active.setEmbeddedSubtitleDelay(0L) }, "完成" to {}))
    }

    fun subtitleStyle() {
        val controls = PlayerSettings(prefs, choices, ::applyPreferences)
        val preset = prefs.getString("subtitlePreset", "影院默认")
        choices("字幕样式", listOf("字幕预设 · $preset" to {
            choices("字幕预设", ProfileBackup.labels.getValue("subtitlePreset").map { value ->
                (if (value == preset) "✓  $value" else value) to { prefs.edit().putString("subtitlePreset", value).apply(); applyPreferences() }
            })
        }, controls.chineseSubs()) + controls.subtitleStyle(player.surface.context.filesDir))
    }

    fun tracks(type: Int): List<Pair<String, () -> Unit>> {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (type == C.TRACK_TYPE_TEXT && player.active.name == "MPV") {
            val mpv = player.active
            options.add("次字幕 · MPV 内置" to {
                choices("选择次字幕", listOf("关闭" to { mpv.secondary(-1); second.clear() }) + mpv.tracks(type).mapIndexedNotNull { i, track ->
                    if (track.selected) null else track.label to { second.clear(); mpv.secondary(i, second::showText) }
                })
            })
            options.add("ASS 样式覆盖" to {
                choices("ASS 样式覆盖", ProfileBackup.labels.getValue("assOverride").map { mode -> mode to {
                    player.decoderPrefs.edit().putString("assOverride", mode).apply()
                    mpv.assOverride(mode)
                } })
            })
        }
        player.active.tracks(type).forEachIndexed { index, track ->
            val selected = if (track.selected) "✓  " else ""
            options.add("${selected}内置 ${index + 1}   ${track.label}" to {
                if (type == C.TRACK_TYPE_TEXT) timeline.clear()
                player.select(type, index)
                val language = track.language?.takeUnless { it.isBlank() || it == "und" }
                val editor = prefs.edit()
                if (type == C.TRACK_TYPE_TEXT) editor.remove("disabled").putString("text", language)
                    .putString("text-label", track.label)
                else editor.putString("audio", language).putString("audio-label", track.label)
                if (!privatePlayback) editor.apply()
            })
        }
        if (type == C.TRACK_TYPE_TEXT && options.isNotEmpty() && stream.method != "Transcode") {
            options.add("关闭内置字幕" to {
                timeline.clear()
                if (!privatePlayback) prefs.edit().putBoolean("disabled", true).remove("text").remove("text-label").apply()
                player.select(type, -1)
            })
        }
        return options
    }

    private fun displayHdrStatus(): String {
        if (Build.VERSION.SDK_INT < 24) return "系统未提供 HDR 查询"
        val display = player.surface.display ?: return "未检测到显示器"
        val types = display.hdrCapabilities?.supportedHdrTypes?.toList().orEmpty()
        val names = types.mapNotNull {
            when (it) {
                android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "Dolby Vision"
                android.view.Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
                android.view.Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
                android.view.Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
                else -> null
            }
        }
        return names.distinct().ifEmpty { listOf("未声明 HDR") }.joinToString("、")
    }

    private fun playbackInfo(): String = buildString {
        appendLine("设备与输出")
        appendLine("设备\t${Build.MANUFACTURER} ${Build.MODEL}  ·  Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("显示器 HDR\t${displayHdrStatus()}")
        appendLine("刷新率匹配\t${player.refreshRateDetails()}")
        if (player.active is ExoKernel && !player.active.supportsEmbeddedSubtitleDelay) {
            appendLine("字幕偏移\t支持外挂字幕")
        }
        appendLine("")
        appendLine("片源与策略")
        val version = video.sources.find { it.id == stream.sourceId }
        if (version != null) appendLine("版本\t${version.name}")
        appendLine("播放方式\t${stream.method}  ·  ${player.speed}×")
        stream.dolbyVision?.let { dv ->
            fun flag(value: Boolean?) = when (value) { true -> "有"; false -> "无"; null -> "未知" }
            appendLine("Dolby Vision\tProfile ${dv.profile ?: "未知"}（基础层 ${flag(dv.baseLayer)} · 增强层 ${flag(dv.enhancementLayer)} · RPU ${flag(dv.rpu)}）")
            dv.compatibilityId?.let { appendLine("兼容标记\t$it") }
            val path = stream.dolbyVisionBaseLayer?.let { "HEVC ${it.label} 基础层" }
                ?: if (stream.method == "Transcode") "服务端 HLS 转码" else "保留 Dolby Vision"
            appendLine("DV 策略\t$path")
        }
        appendLine("")
        appendLine("播放器状态")
        appendLine("播放内核\t${player.active.name}")
        player.kernelHealth(player.active.name)?.let { appendLine("内核状态\t$it") }
        appendLine("受控预取\t${prefetch?.state() ?: "未启用"}")
        appendLine("已缓冲\t${(player.bufferedPosition - player.currentPosition).coerceAtLeast(0) / 1000} 秒")
        val extra = player.active.details().trim()
        if (extra.isNotEmpty()) {
            appendLine("")
            appendLine("解码与流详情")
            append(extra)
        }
    }
}
