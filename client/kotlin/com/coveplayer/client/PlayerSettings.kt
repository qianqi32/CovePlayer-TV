package com.coveplayer.client

import android.content.SharedPreferences

internal typealias SettingsGroup = Pair<String, List<Pair<String, () -> Unit>>>

internal const val TEXTURE_VIEW = "TextureView（黑屏兼容）"
internal const val SURFACE_VIEW = "SurfaceView（默认）"
internal const val MPV_COPY = "硬解兼容（推荐）"
internal const val MPV_ZERO_COPY = "硬解零拷贝"
internal val nativeDecoderModes = setOf("硬件优先", "软件优先")

internal fun SharedPreferences.nativeDecoder(name: String): String {
    val previous = if (getString("videoDecoder", null) == "软件优先") "软件优先" else "硬件优先"
    val mode = getString("${name.lowercase()}Decoder", previous) ?: previous
    return if (name == "MPV" && mode in setOf("自动", "硬件优先")) MPV_COPY else mode
}

internal fun SharedPreferences.jumpSeconds(forward: Boolean) =
    getInt(if (forward) "seekForward" else "seekBack", getInt("seekSeconds", 10)).coerceIn(1, 600)

internal fun SharedPreferences.skipPolicy(key: String) =
    getString(key + "Policy", if (getBoolean(key, false)) "自动跳过" else "仅显示跳过按钮")

internal class PlayerSettings(
    private val prefs: SharedPreferences,
    private val choose: (String, List<Pair<String, () -> Unit>>) -> Unit,
    private val refresh: () -> Unit = {},
    private val prefetchDefault: Boolean = true,
    private val bufferPrefs: SharedPreferences = prefs
) {
    private fun label(title: String, key: String, default: String): Pair<String, () -> Unit> {
        val selected = if (key == "mpvDecoder") prefs.nativeDecoder("MPV") else prefs.getString(key, default)
        return "$title · $selected" to {
            choose(title, ProfileBackup.labels.getValue(key).map { value ->
                (if (value == selected) "✓  $value" else value) to {
                    val editor = prefs.edit()
                    if (key == "videoDecoder") {
                        // 老版本三个内核共用解码偏好，首次更改 ExoPlayer 时保留原生内核原值。
                        for (name in kernels.filter { it != EXO }) {
                            editor.putString("${name.lowercase()}Decoder", prefs.nativeDecoder(name))
                        }
                    }
                    val kernel = when (key) {
                        "videoDecoder" -> EXO
                        "mpvDecoder" -> "MPV"
                        "mdkDecoder" -> "MDK"
                        else -> null
                    }
                    if (kernel != null) DecoderStartup.reset(editor, kernel, value)
                    editor.putString(key, value).apply()
                    refresh()
                }
            })
        }
    }

    private fun number(title: String, key: String, default: Int, unit: String): Pair<String, () -> Unit> {
        val selected = prefs.getInt(key, default)
        return "$title · $selected$unit" to {
            choose(title, ProfileBackup.numbers.getValue(key).map { value ->
                (if (value == selected) "✓  $value$unit" else "$value$unit") to {
                    prefs.edit().putInt(key, value).apply()
                    refresh()
                }
            })
        }
    }

    fun seekStep(forward: Boolean, input: (String, Boolean, (String) -> Unit) -> Unit,
                 error: (String, String) -> Unit): Pair<String, () -> Unit> {
        val title = if (forward) "快进步长" else "快退步长"
        val current = prefs.jumpSeconds(forward)
        fun save(value: Int) {
            prefs.edit().putInt(if (forward) "seekForward" else "seekBack", value).apply()
            refresh()
        }
        return "$title · $current 秒" to {
            val steps = listOf(1, 5, 10, 15, 20, 30, 60, 90, 120, 300, 600, current).distinct().sorted()
            choose(title, steps.map { n ->
                (if (current == n) "✓  $n 秒" else "$n 秒") to { save(n) }
            } + ("自定义" to {
                input("$title（1–600 秒）", false) { text ->
                    val value = text.toIntOrNull()
                    if (value != null && value in 1..600) save(value) else error(title, "请输入 1 到 600 之间的整数")
                }
            }))
        }
    }

    fun skipPolicies() = listOf("片头" to "skipIntro", "片尾" to "skipCredits").map { (title, key) ->
        label(title, key + "Policy", checkNotNull(prefs.skipPolicy(key)))
    }

    fun timeout() = number("控制栏自动隐藏", "hudSeconds", 5, " 秒")
    fun completion() = label("播放完成阈值", "completion", "原有逻辑")

    fun longPressSpeed(): Pair<String, () -> Unit> {
        val selected = prefs.getInt("longPressSpeed", 20)
        return "长按倍速 · ${selected / 10f}×" to {
            choose("长按倍速", ProfileBackup.numbers.getValue("longPressSpeed").map { value ->
                (if (value == selected) "✓  ${value / 10f}×" else "${value / 10f}×") to {
                    prefs.edit().putInt("longPressSpeed", value).apply()
                    refresh()
                }
            })
        }
    }

    fun resumeBack(): Pair<String, () -> Unit> {
        val selected = prefs.getInt("resumeBackSeconds", 5)
        fun labelOf(value: Int) = if (value == 0) "关闭" else "$value 秒"
        return "续播回退 · ${labelOf(selected)}" to {
            choose("续播回退", ProfileBackup.numbers.getValue("resumeBackSeconds").map { value ->
                (if (value == selected) "✓  ${labelOf(value)}" else labelOf(value)) to {
                    prefs.edit().putInt("resumeBackSeconds", value).apply()
                    refresh()
                }
            })
        }
    }

    fun adaptiveFrameRate(): Pair<String, () -> Unit> {
        val selected = RefreshRateMode.read(prefs)
        return "刷新率匹配 · ${selected.label}" to {
            val current = RefreshRateMode.read(prefs)
            choose("刷新率匹配 · Android 6 及以上", RefreshRateMode.entries.map { mode ->
                val label = if (mode == RefreshRateMode.FORCE) "强制匹配（切换时可能黑屏）" else mode.label
                (if (mode == current) "✓  $label" else label) to {
                    prefs.edit().putString("refreshRateMode", mode.name)
                        .putBoolean("adaptiveFrameRate", mode != RefreshRateMode.OFF).apply()
                    refresh()
                }
            })
        }
    }

    fun refreshPause(): Pair<String, () -> Unit> {
        val selected = prefs.getInt("refreshPauseMs", 0)
        fun label(ms: Int) = if (ms == 0) "关闭" else "${ms / 1000.0} 秒"
        return "切换刷新率时暂停播放 · ${label(selected)}" to {
            choose("切换刷新率时暂停播放", ProfileBackup.numbers.getValue("refreshPauseMs").map { ms ->
                (if (ms == selected) "✓  ${label(ms)}" else label(ms)) to {
                    prefs.edit().putInt("refreshPauseMs", ms).apply()
                    refresh()
                }
            })
        }
    }

    fun audioBoost(): Pair<String, () -> Unit> {
        val selected = prefs.getInt("audioBoostDb", 0)
        fun labelOf(value: Int) = if (value == 0) "关闭" else "+$value dB"
        return "音量增强 · ${labelOf(selected)}" to {
            choose("音量增强", ProfileBackup.numbers.getValue("audioBoostDb").map { value ->
                (if (value == selected) "✓  ${labelOf(value)}" else labelOf(value)) to {
                    prefs.edit().putInt("audioBoostDb", value).apply()
                    refresh()
                }
            })
        }
    }

    fun audioTunnel(): Pair<String, () -> Unit> {
        val selected = prefs.getBoolean("audioPassthrough", false)
        return "ExoPlayer 隧道播放 · ${if (selected) "开启" else "关闭"}" to {
            val current = prefs.getBoolean("audioPassthrough", false)
            choose("ExoPlayer 隧道播放", listOf(false, true).map { value ->
                val label = if (value) "开启" else "关闭"
                (if (value == current) "✓  $label" else label) to {
                    prefs.edit().putBoolean("audioPassthrough", value).apply()
                    refresh()
                }
            })
        }
    }

    private fun mpvPassthrough(): Pair<String, () -> Unit> {
        val selected = prefs.getBoolean("mpvAudioPassthrough", false)
        return "MPV 功放直通 · ${if (selected) "开启" else "关闭"}" to {
            choose("MPV 功放直通", listOf(false, true).map { value ->
                val label = if (value) "开启（可用时采用原始音频）" else "关闭"
                (if (value == selected) "✓  $label" else label) to {
                    prefs.edit().putBoolean("mpvAudioPassthrough", value).apply()
                    refresh()
                }
            })
        }
    }

    fun dolbyVisionMode(): Pair<String, () -> Unit> {
        val values = linkedMapOf("自动" to "自动", "忽略增强层" to "忽略 DV 增强层", "强制 HDR10" to "优先 HDR10 基础层，必要时转码")
        val selected = prefs.getString("dolbyVisionMode", "自动")?.takeIf { it in values } ?: "自动"
        return "Dolby Vision · ${values.getValue(selected)}" to {
            choose("Dolby Vision 策略", values.map { (value, label) ->
                (if (value == selected) "✓  $label" else label) to {
                    prefs.edit().putString("dolbyVisionMode", value).apply()
                    refresh()
                }
            })
        }
    }

    fun prefetch(): Pair<String, () -> Unit> {
        val selected = prefs.getBoolean("prefetch", prefetchDefault)
        return "起播预取 · ${if (selected) "开启" else "关闭"}" to {
            val current = prefs.getBoolean("prefetch", prefetchDefault)
            choose("起播预取", listOf(false, true).map { value ->
                val label = if (value) "开启" else "关闭"
                (if (value == current) "✓  $label" else label) to {
                    prefs.edit().putBoolean("prefetch", value).apply()
                    refresh()
                }
            })
        }
    }

    fun advanced(name: String) = when (name) {
        EXO -> buildList {
            add(label("视频解码", "videoDecoder", "自动"))
            add(label("视频渲染视图", "exoSurface", SURFACE_VIEW))
            if (supportsSoftwareAudio) add(label("音频解码", "audioDecoder", "自动"))
            val seconds = bufferPrefs.getInt("exoBufferSeconds", 0)
            fun bufferLabel(value: Int) = if (value == 0) "自动" else "$value 秒"
            add("前向缓冲时长 · ${bufferLabel(seconds)}" to {
                choose("ExoPlayer 前向缓冲时长", ProfileBackup.numbers.getValue("exoBufferSeconds").map { value ->
                    (if (value == seconds) "✓  ${bufferLabel(value)}" else bufferLabel(value)) to {
                        bufferPrefs.edit().putInt("exoBufferSeconds", value).apply()
                        refresh()
                    }
                })
            })
        }
        "MPV" -> listOf(label("ASS 样式覆盖", "assOverride", "原样"), label("视频解码", "mpvDecoder", MPV_COPY), mpvPassthrough(),
            label("画面增强（SDR）", "mpvShader", "关闭"),
            number("前向缓存上限", "mpvCacheMiB", 32, " MiB"))
        "MDK" -> listOf(label("视频解码", "mdkDecoder", prefs.nativeDecoder(name)),
            number("缓冲时长上限", "mdkBufferSeconds", 4, " 秒"))
        else -> error("未知内核 $name")
    }

    private fun language(subtitles: Boolean): Pair<String, () -> Unit> {
        val languages = linkedMapOf(null to "自动", "zh" to "中文", "en" to "英语", "ja" to "日语", "ko" to "韩语")
        val key = if (subtitles) "text" else "audio"
        val label = if (subtitles) "首选字幕语言" else "首选音轨语言"
        val current = prefs.getString(key, null)?.let(::trackLanguage)
        if (current != null && current !in languages) languages[current] = current
        return "$label · ${languages[current]}" to {
            choose(label, languages.map { (code, title) ->
                (if (current == code) "✓  $title" else title) to {
                    val edit = prefs.edit().putString(key, code)
                    if (subtitles) edit.remove("disabled").remove("text-label")
                    edit.apply()
                    refresh()
                }
            })
        }
    }

    fun subtitleStyle(filesDir: java.io.File): List<Pair<String, () -> Unit>> {
        val fonts = listOf("系统默认" to null) + java.io.File(filesDir,
            "subtitle-fonts").listFiles().orEmpty().filter { it.isFile && it.extension.lowercase() in setOf("ttf", "otf", "ttc") }
            .sortedBy { it.name.lowercase() }.map { it.name to it.name }
        val selected = prefs.getString("subtitleFont", null)
        val fontChoice = "字体 · ${selected ?: "系统默认"}" to {
            choose("字幕字体", fonts.map { (label, value) ->
                (if (value == selected) "✓  $label" else label) to {
                    prefs.edit().putString("subtitleFont", value).apply()
                    refresh()
                }
            })
        }
        val preset = "字幕预设 · ${prefs.getString("subtitlePreset", "影院默认")}" to {
            choose("套用后可继续微调", subtitlePresets.map { (name, style) ->
                "$name · ${style.size} · ${style.color} · ${style.edge} · 黑底 ${style.opacity}% · ${style.position}" to {
                    val edit = prefs.edit().putString("subtitlePreset", name)
                    style.write { key, value -> edit.putString(key, value) }
                    edit.putInt("subtitleOpacity", style.opacity).apply()
                    refresh()
                }
            })
        }
        return listOf(preset, label("字幕边缘", "subtitleEdge", "描边"), number("背景不透明度", "subtitleOpacity", 0, "%"),
            label("字号", "size", "标准"), label("次字幕字号", "secondarySize", "标准"), label("颜色", "color", "白色"),
            label("位置", "position", "底部"), fontChoice)
    }

    fun chineseSubs() = label("外挂字幕简繁转换（重新加载生效）", "chineseSubs", "保留原文")

    fun subtitles(filesDir: java.io.File): List<Pair<String, () -> Unit>> {
        val disabled = prefs.getBoolean("disabled", false)
        val toggle = "内置字幕 · ${if (disabled) "关" else "开"}" to {
            prefs.edit().putBoolean("disabled", !disabled).apply()
            refresh()
        }
        return listOf(toggle, language(subtitles = true), chineseSubs()) + subtitleStyle(filesDir)
    }

    fun danmakuStyle(defaultReduced: Boolean): List<Pair<String, () -> Unit>> {
        val reduced = prefs.getBoolean("dmReduced", defaultReduced)
        fun toggle(title: String, key: String, default: Boolean = true): Pair<String, () -> Unit> {
            val on = prefs.getBoolean(key, default)
            return "$title · ${if (on) "开" else "关"}" to {
                prefs.edit().putBoolean(key, !on).apply()
                refresh()
            }
        }
        return listOf(toggle("优先同目录 XML（关闭优先在线）", "dmLocal"),
            number("短视频跳过自动匹配（0 关闭）", "dmMinimum", 0, " 分钟"),
            toggle("滚动弹幕", "dmScroll"), toggle("顶部弹幕", "dmTop"), toggle("底部弹幕", "dmBottom"),
            toggle("合并重复弹幕", "dmMerge", false), label("弹幕简繁转换", "dmConversion", "保留原文"),
            number("字号", "dmSize", 20, " dp"), number("不透明度", "dmOpacity", 85, "%"),
            number("穿屏时间", "dmDuration", 8000, " ms"), number("显示区域", "dmArea", 50, "%"),
            "低负载模式 · ${if (reduced) "开" else "关"}" to {
                prefs.edit().putBoolean("dmReduced", !reduced).apply()
                refresh()
            })
    }

    fun processing() = label("音频处理", "audioProcessing", "原始")

    fun groups(): List<SettingsGroup> = listOf(
        "音频" to buildList {
            add(language(subtitles = false))
            if (android.os.Build.VERSION.SDK_INT >= 19) add(audioBoost())
            add(audioTunnel())
            if (android.os.Build.VERSION.SDK_INT >= 28 || "MPV" in kernels) add(processing())
        },
        "画面" to buildList {
            add(label("画面比例", "resize", "适应屏幕"))
            add(dolbyVisionMode())
            add(prefetch())
            if (kernels.size > 1) add(label("无缩略图时实时抓帧", "seekCapture", "关闭"))
        },
    ) + kernels.map { "$it 高级设置" to advanced(it) }
}

internal data class SubtitlePreset(val size: String, val color: String, val position: String, val edge: String, val opacity: Int) {
    fun write(put: (String, String) -> Unit) {
        put("size", size)
        put("color", color)
        put("position", position)
        put("subtitleEdge", edge)
    }
}

internal val subtitlePresets = linkedMapOf(
    "影院默认" to SubtitlePreset("标准", "白色", "底部", "描边", 0),
    "动漫描边" to SubtitlePreset("大", "白色", "稍高", "描边", 0),
    "黑底高对比" to SubtitlePreset("大", "黄色", "底部", "无", 100),
    "柔和护眼" to SubtitlePreset("标准", "青色", "稍高", "阴影", 25),
    "纯净大字" to SubtitlePreset("特大", "白色", "底部", "阴影", 0))
