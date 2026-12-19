package com.coveplayer.client

import android.content.SharedPreferences
import android.graphics.Color
import android.os.Build
import androidx.media3.common.C
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import com.coveplayer.core.Stream
import com.coveplayer.core.MediaSegment
import com.coveplayer.core.Video

internal val decoderModes = setOf("自动", "硬件优先", "软件优先")
internal val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

internal class PlayerOptions(
    private val player: KernelSession,
    private val video: Video,
    private val stream: Stream,
    private val prefs: SharedPreferences,
    private val choices: (String, List<Pair<String, () -> Unit>>) -> Unit,
    private val information: (String, String) -> Unit,
    private val timeline: SubtitleTimeline
) {
    private val sizes = linkedMapOf("小" to 0.04f, "标准" to 0.0533f, "大" to 0.07f, "特大" to 0.09f)
    private val colors = linkedMapOf("白色" to Color.WHITE, "黄色" to Color.YELLOW, "青色" to Color.CYAN)
    private val positions = linkedMapOf("底部" to 0.08f, "稍高" to 0.16f, "上移" to 0.26f)
    private val modes = linkedMapOf("适应屏幕" to AspectRatioFrameLayout.RESIZE_MODE_FIT,
        "裁剪铺满" to AspectRatioFrameLayout.RESIZE_MODE_ZOOM, "拉伸" to AspectRatioFrameLayout.RESIZE_MODE_FILL)
    private val speed get() = prefs.getFloat("speed", 1f)
    private val intro = video.chapters.firstOrNull { it.marker == "片头开始" }
    private val introEnd = video.chapters.firstOrNull { it.marker == "片头结束" && it.startMs > (intro?.startMs ?: -1) }
    private val credits = video.chapters.firstOrNull { it.marker == "片尾开始" }
    private var skippedIntro = false
    private var skippedCredits = false
    private var draftStart: Long? = null
    private val markerKey = "markers-${video.id}"
    var segments = emptyList<MediaSegment>()
    var segmentStatus = "正在读取服务器标记"

    private fun range(introRange: Boolean, duration: Long): LongRange? {
        val custom = prefs.getLong(if (introRange) "$markerKey-start" else "$markerKey-credits", -1)
        if (custom >= 0) {
            val end = if (introRange) prefs.getLong("$markerKey-end", -1) else duration
            if (end in (custom + 1)..duration) return custom until end
        }
        val segment = segments.firstOrNull { it.intro == introRange && it.endMs <= duration }
        if (segment != null) return segment.startMs until segment.endMs
        if (introRange && intro != null && introEnd != null && introEnd.startMs < duration) {
            return intro.startMs until introEnd.startMs
        }
        if (!introRange && credits != null && credits.startMs in 1 until duration) return credits.startMs until duration
        return null
    }

    // 每段只跳一次，用户回退时可以重看。手动范围优先于服务端片段和章节。
    fun updateMarkedSection(prompt: (String?, Long) -> Unit) {
        val position = player.currentPosition
        val duration = player.duration
        if (duration <= 0 || !player.isCurrentMediaItemSeekable) return prompt(null, 0)
        val opening = if (draftStart == null) range(true, duration) else null
        val ending = range(false, duration)
        if (opening != null && position in opening) {
            if (!skippedIntro && prefs.getBoolean("skipIntro", false)) {
                skippedIntro = true
                player.seekTo(opening.last + 1)
            } else return prompt("跳过片头  ›", opening.last + 1)
        } else if (ending != null && position in ending) {
            if (!skippedCredits && prefs.getBoolean("skipCredits", false)) {
                skippedCredits = true
                player.seekTo(ending.last + 1)
            } else return prompt("跳过片尾  ›", ending.last + 1)
        }
        prompt(null, 0)
    }

    private fun markers() {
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
            options.add("跳过$name   ${time(span.first)} – ${time(span.last + 1)}" to { player.seekTo(span.last + 1) })
        }
        options.add("标为片头起点" to { draftStart = at })
        if (draftStart != null) options.add("取消本次标记" to { draftStart = null })
        val start = draftStart ?: prefs.getLong("$markerKey-start", 0)
        options.add("标为片头终点 · 起点 ${time(start)}" to {
            if (at <= start || at >= duration) information("片头", "片头终点须晚于起点且早于影片结束")
            else {
                prefs.edit().putLong("$markerKey-start", start).putLong("$markerKey-end", at).apply()
                draftStart = null
            }
        })
        if (at in 1 until duration) options.add("标为片尾起点" to {
            prefs.edit().putLong("$markerKey-credits", at).apply()
        })
        options.add("清除本片手动标记" to {
            draftStart = null
            prefs.edit().remove("$markerKey-start").remove("$markerKey-end").remove("$markerKey-credits").apply()
        })
        choices("片头片尾 · ${time(at)}\n$segmentStatus", options)
    }

    fun applyPreferences() {
        player.active.configure(speed, modes.getValue(selection("resize", modes)),
            sizes.getValue(selection("size", sizes)), positions.getValue(selection("position", positions)),
            colors.getValue(selection("color", colors)))
        player.active.subtitles?.let { style(it) }
        style(timeline.overlay)
    }

    private fun style(subtitles: androidx.media3.ui.SubtitleView) {
        subtitles.setFractionalTextSize(sizes.getValue(selection("size", sizes)))
        subtitles.setBottomPaddingFraction(positions.getValue(selection("position", positions)))
        subtitles.setApplyEmbeddedStyles(selection("color", colors) == "白色" && selection("size", sizes) == "标准")
        subtitles.setStyle(CaptionStyleCompat(colors.getValue(selection("color", colors)), Color.TRANSPARENT,
            Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
    }

    private fun selection(key: String, values: Map<String, *>): String {
        val saved = prefs.getString(key, null)
        return saved?.takeIf { it in values } ?: if (key == "size") "标准" else values.keys.first()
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

    fun chooseSpeed() {
        choices("播放速度", speeds.map { value ->
            (if (speed == value) "✓  ${value}×" else "${value}×") to {
                prefs.edit().putFloat("speed", value).apply()
                applyPreferences()
            }
        })
    }

    fun show(danmaku: () -> Unit, queue: () -> Unit) {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (kernels.size > 1) options.add("播放内核 · ${player.active.name}" to { player.menu(choices) })
        options.add("弹幕" to danmaku)
        options.add("播放队列" to queue)
        val kernel = player.active.name
        options.add("$kernel 高级设置" to {
            choices("$kernel · 下次启动内核生效", PlayerSettings(player.decoderPrefs, choices).advanced(kernel))
        })
        options.add("片头片尾" to ::markers)
        options.add("播放速度 · ${speed}×" to ::chooseSpeed)
        val at = player.currentPosition
        if (video.chapters.isNotEmpty()) {
            val current = video.chapters.indexOfLast { it.startMs <= at }
            options.add("章节" to {
                choices("章节", video.chapters.mapIndexed { index, chapter ->
                    val seconds = chapter.startMs / 1000
                    val time = "%02d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
                    val prefix = if (current == index) "✓  " else ""
                    "$prefix$time   ${chapter.name}" to { player.seekTo(chapter.startMs) }
                })
            })
        }
        options.add(setting("画面比例", "resize", modes))
        options.add("字幕样式" to ::subtitleStyle)
        options.add("播放信息" to { information(video.title, playbackInfo()) })
        choices("播放选项", options)
    }

    fun subtitleStyle() {
        choices("字幕样式", listOf(setting("字号", "size", sizes), setting("颜色", "color", colors),
            setting("位置", "position", positions)))
    }

    fun tracks(type: Int): List<Pair<String, () -> Unit>> {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        player.active.tracks(type).forEachIndexed { index, track ->
            val selected = if (track.selected) "✓  " else ""
            options.add("${selected}内置 ${index + 1}   ${track.label}" to {
                if (type == C.TRACK_TYPE_TEXT) timeline.clear()
                player.select(type, index)
                val language = track.language?.takeUnless { it.isBlank() || it == "und" }
                val editor = prefs.edit()
                if (type == C.TRACK_TYPE_TEXT) editor.remove("disabled").putString("text", language)
                else editor.putString("audio", language)
                editor.apply()
            })
        }
        if (type == C.TRACK_TYPE_TEXT && options.isNotEmpty() && stream.method != "Transcode") {
            options.add("关闭内置字幕" to {
                timeline.clear()
                prefs.edit().putBoolean("disabled", true).remove("text").apply()
                player.select(type, -1)
            })
        }
        return options
    }

    private fun playbackInfo(): String = buildString {
        appendLine("设备   ${Build.MANUFACTURER} ${Build.MODEL}  ·  Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        player.surface.display?.let { appendLine("屏幕刷新率   %.2f Hz".format(it.refreshRate)) }
        val version = video.sources.find { it.id == stream.sourceId }
        if (version != null) appendLine("版本   ${version.name}")
        appendLine("播放方式   ${stream.method}   ·   ${player.speed}×")
        appendLine("播放内核   ${player.active.name}")
        append(player.active.details())
        append("已缓冲   ${(player.bufferedPosition - player.currentPosition).coerceAtLeast(0) / 1000} 秒")
    }
}
