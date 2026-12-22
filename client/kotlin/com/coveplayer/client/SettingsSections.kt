package com.coveplayer.client

internal enum class SettingsSection(val title: String) {
    GENERAL("通用"),
    ACCOUNT("账号与线路"),
    LIBRARY("首页与媒体库"),
    PLAYBACK("播放"),
    HUD("播放器界面"),
    REMOTE("遥控器"),
    VIDEO("画面与解码"),
    AUDIO("音频"),
    SUBTITLES("字幕"),
    DANMAKU("弹幕"),
    STORAGE("网络与存储"),
    DATA("备份与关于");

    val focusIndex: Int get() = -ordinal - 1
}

internal class SettingsRow(val index: Int, label: String, val action: () -> Unit) {
    val title = label.substringBefore(" · ")
    val value = label.substringAfter(" · ", "")
    val danger: Boolean = TvDesign.isDangerLabel(title)
}

internal fun settingsSections(groups: List<SettingsGroup>): Map<SettingsSection, List<Pair<String, List<SettingsRow>>>> {
    var index = 0
    val grouped = groups.map { (title, entries) ->
        title to entries.map { (label, action) -> SettingsRow(index++, label, action) }
    }.filter { it.second.isNotEmpty() }.groupBy { (title, _) ->
        when (title.substringBefore(" · ")) {
            "服务器与账号" -> SettingsSection.ACCOUNT
            "首页", "媒体资料" -> SettingsSection.LIBRARY
            "播放", "片头片尾" -> SettingsSection.PLAYBACK
            "播放器界面" -> SettingsSection.HUD
            "遥控器" -> SettingsSection.REMOTE
            "画面" -> SettingsSection.VIDEO
            "音频" -> SettingsSection.AUDIO
            "字幕" -> SettingsSection.SUBTITLES
            "弹幕" -> SettingsSection.DANMAKU
            "网络存储", "网络访问" -> SettingsSection.STORAGE
            "备份与同步", "关于" -> SettingsSection.DATA
            else -> if (title.endsWith("高级设置")) SettingsSection.VIDEO else SettingsSection.GENERAL
        }
    }
    return SettingsSection.entries.mapNotNull { section -> grouped[section]?.let { section to it } }.toMap()
}

internal fun Map<SettingsSection, List<Pair<String, List<SettingsRow>>>>.settingsSectionAt(index: Int): SettingsSection? =
    entries.firstOrNull { (section, groups) ->
        section.focusIndex == index || groups.any { (_, rows) -> rows.any { it.index == index } }
    }?.key ?: keys.firstOrNull()
