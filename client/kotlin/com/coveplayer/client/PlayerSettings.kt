package com.coveplayer.client

import android.content.SharedPreferences

internal typealias SettingsGroup = Pair<String, List<Pair<String, () -> Unit>>>

internal val nativeDecoderModes = setOf("硬件优先", "软件优先")

internal fun SharedPreferences.nativeDecoder(name: String): String {
    val previous = if (getString("videoDecoder", null) == "软件优先") "软件优先" else "硬件优先"
    return getString("${name.lowercase()}Decoder", previous) ?: previous
}

internal class PlayerSettings(
    private val prefs: SharedPreferences,
    private val choose: (String, List<Pair<String, () -> Unit>>) -> Unit,
    private val refresh: () -> Unit = {}
) {
    private fun label(title: String, key: String, default: String): Pair<String, () -> Unit> {
        val selected = prefs.getString(key, default)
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

    fun seekStep() = number("快进快退步长", "seekSeconds", 10, " 秒")

    fun advanced(name: String) = when (name) {
        EXO -> listOf(label("视频解码", "videoDecoder", "自动"), label("音频解码", "audioDecoder", "自动"))
        "MPV" -> listOf(label("视频解码", "mpvDecoder", prefs.nativeDecoder(name)),
            number("前向缓存上限", "mpvCacheMiB", 32, " MiB"))
        "MDK" -> listOf(label("视频解码", "mdkDecoder", prefs.nativeDecoder(name)),
            number("缓冲时长上限", "mdkBufferSeconds", 4, " 秒"))
        else -> error("未知内核 $name")
    }

    private fun audioLanguage(): Pair<String, () -> Unit> {
        val languages = linkedMapOf(null to "自动", "zh" to "中文", "en" to "英语", "ja" to "日语", "ko" to "韩语")
        val current = prefs.getString("audio", null)?.let(::trackLanguage)
        if (current != null && current !in languages) languages[current] = current
        return "首选音轨语言 · ${languages[current]}" to {
            choose("首选音轨语言", languages.map { (code, title) ->
                (if (current == code) "✓  $title" else title) to {
                    prefs.edit().putString("audio", code).apply()
                    refresh()
                }
            })
        }
    }

    fun groups(): List<SettingsGroup> = listOf(
        "音频" to listOf(audioLanguage()),
        "画面" to listOf(label("画面比例", "resize", "适应屏幕")),
        "字幕" to listOf(label("大小", "size", "标准"), label("颜色", "color", "白色"), label("位置", "position", "底部")),
        "弹幕" to listOf(number("字号", "dmSize", 20, " dp"), number("不透明度", "dmOpacity", 85, "%"),
            number("穿屏时间", "dmDuration", 8000, " ms"), number("显示区域", "dmArea", 50, "%"))
    ) + kernels.map { "$it 高级设置" to advanced(it) }
}
