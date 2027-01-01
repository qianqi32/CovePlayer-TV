package com.coveplayer.client

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.coveplayer.tv.R

private val toggleOnValues = setOf("开", "已开启", "已启用")
private val toggleOffValues = setOf("关", "已关闭", "已停用", "未启用")

/** CapyPlayer TV 风格完全去框化两栏设置页：无大外框、无行底框、纯白焦点药丸、极简黑白开关。 */
@Composable
internal fun Settings(library: Library, browser: Browser, nav: FocusRequester?) {
    val sections = remember(library) { settingsSections(browser.settings(library)) }
    val restored = remember(library) { sections.settingsSectionAt(library.actionIndex) } ?: return
    var selected by remember { mutableStateOf(restored) }
    val categories = remember(sections) { sections.keys.associateWith { FocusRequester() } }
    val options = remember(sections) {
        sections.values.flatten().flatMap { it.second }.associate { it.index to FocusRequester() }
    }
    val lastOption = remember { mutableStateMapOf(restored to library.actionIndex) }
    fun target(section: SettingsSection): FocusRequester {
        val rows = sections.getValue(section).flatMap { it.second }
        return options.getValue(rows.firstOrNull { it.index == lastOption[section] }?.index ?: rows.first().index)
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(start = TvDesign.SAFE_H.dp, end = TvDesign.SAFE_H.dp, top = 8.dp, bottom = 22.dp)
    ) {
        Row(
            Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(34.dp)
        ) {
            // 左侧无边框分类栏
            Column(
                Modifier
                    .width(214.dp)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState())
                    .focusGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                for (section in sections.keys) {
                    val isSelected = selected == section
                    var focused by remember(section) { mutableStateOf(false) }
                    val scale by animateFloatAsState(
                        if (focused) TvDesign.FOCUS_SCALE_ROW else 1f,
                        tween(TvDesign.ANIM_FOCUS_MS),
                        label = "settings-cat-scale"
                    )
                    val bg by animateColorAsState(
                        when {
                            focused -> TvColors.FocusSurface
                            isSelected -> Color(0x22FFFFFF)
                            else -> Color.Transparent
                        },
                        tween(TvDesign.ANIM_FOCUS_MS),
                        label = "settings-cat-bg"
                    )
                    val fg by animateColorAsState(
                        when {
                            focused -> TvColors.OnFocus
                            isSelected -> TvColors.Text
                            else -> TvColors.TextSecondary
                        },
                        tween(TvDesign.ANIM_FOCUS_MS),
                        label = "settings-cat-fg"
                    )
                    val requester = categories.getValue(section)
                    val categoryIcon = when (section) {
                        SettingsSection.GENERAL -> R.drawable.nav_settings
                        SettingsSection.ACCOUNT -> R.drawable.settings_account
                        SettingsSection.LIBRARY -> R.drawable.nav_library
                        SettingsSection.PLAYBACK -> R.drawable.settings_playback
                        SettingsSection.HUD -> R.drawable.settings_hud
                        SettingsSection.REMOTE -> R.drawable.settings_remote
                        SettingsSection.VIDEO -> R.drawable.settings_video
                        SettingsSection.AUDIO -> R.drawable.settings_audio
                        SettingsSection.SUBTITLES -> R.drawable.settings_subtitle
                        SettingsSection.DANMAKU -> R.drawable.settings_danmaku
                        SettingsSection.STORAGE -> R.drawable.settings_storage
                        SettingsSection.DATA -> R.drawable.settings_about
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(40.dp)
                            .scale(scale)
                            .focusRequester(requester)
                            .focusProperties { right = target(section) }
                            .onFocusChanged {
                                focused = it.isFocused
                                if (focused) {
                                    selected = section
                                    library.actionIndex = section.focusIndex
                                }
                            }
                            .clip(TvShapes.Pill)
                            .background(bg)
                            .clickable {
                                if (focused && isSelected) runCatching { target(section).requestFocus() }
                                else {
                                    selected = section
                                    library.actionIndex = section.focusIndex
                                }
                            }
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Image(
                            painterResource(categoryIcon),
                            null,
                            Modifier.size(16.dp),
                            colorFilter = ColorFilter.tint(fg)
                        )
                        Text(
                            section.title,
                            Modifier.weight(1f),
                            color = fg,
                            fontSize = 14.sp,
                            fontWeight = if (isSelected || focused) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (isSelected || focused) {
                            TvIcon(R.drawable.detail_seen, fg, Modifier.size(15.dp), "已选")
                        }
                    }
                }
            }

            // 右侧通透留白列表（彻底去掉大外框与行底框）
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Text(
                    selected.title,
                    Modifier.padding(start = 12.dp, bottom = 10.dp),
                    color = TvColors.Text,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold
                )
                key(selected) {
                    val groups = sections.getValue(selected)
                    Column(
                        Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState())
                            .focusGroup()
                            .padding(bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        for ((title, rows) in groups) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (groups.size > 1 && title != selected.title) {
                                    Text(
                                        title,
                                        Modifier.padding(start = 12.dp, bottom = 4.dp),
                                        color = TvColors.TextMuted,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                for (row in rows) {
                                    var focused by remember(row.index) { mutableStateOf(false) }
                                    val isToggleOn = row.value in toggleOnValues
                                    val isToggle = isToggleOn || row.value in toggleOffValues
                                    val bg by animateColorAsState(
                                        when {
                                            focused && row.danger -> TvColors.DangerSurface
                                            focused -> TvColors.FocusSurface
                                            else -> Color.Transparent
                                        },
                                        tween(TvDesign.ANIM_FOCUS_MS),
                                        label = "settings-row-bg"
                                    )
                                    val titleColor = when {
                                        row.danger -> TvColors.Danger
                                        focused -> TvColors.OnFocus
                                        else -> TvColors.Text
                                    }
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 46.dp)
                                            .focusRequester(options.getValue(row.index))
                                            .focusProperties { left = categories.getValue(selected); right = FocusRequester.Cancel }
                                            .onFocusChanged {
                                                focused = it.isFocused
                                                if (focused) {
                                                    library.actionIndex = row.index
                                                    lastOption[selected] = row.index
                                                }
                                            }
                                            .clip(TvShapes.Pill)
                                            .background(bg)
                                            .clickable {
                                                library.actionIndex = row.index
                                                lastOption[selected] = row.index
                                                row.action()
                                            }
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                row.title,
                                                color = titleColor,
                                                fontSize = 15.sp,
                                                fontWeight = if (focused || row.danger) FontWeight.SemiBold else FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (row.value.isNotEmpty() && !isToggle) {
                                                Text(
                                                    row.value,
                                                    color = if (row.danger) TvColors.Danger else if (focused) TvColors.OnFocus.copy(alpha = 0.75f) else TvColors.TextSecondary,
                                                    fontSize = 12.sp,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        if (isToggle && !row.danger) {
                                            MonochromeSwitch(checked = isToggleOn, focused = focused)
                                        } else {
                                            TvIcon(R.drawable.ui_next, if (focused) titleColor else TvColors.TextSecondary, Modifier.size(14.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(library) {
        if (nav != null) nav.requestFocus()
        else if (library.actionIndex < 0) runCatching { categories.getValue(restored).requestFocus() }
        else runCatching { target(restored).requestFocus() }
    }
}

@Composable
private fun MonochromeSwitch(checked: Boolean, focused: Boolean) {
    val trackColor by animateColorAsState(
        if (checked) Color(0xFF69AFA7) else if (focused) Color(0x66000000) else Color(0x40FFFFFF),
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "sw-track"
    )
    val thumbOffset by animateDpAsState(
        if (checked) 18.dp else 2.dp,
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "sw-thumb"
    )
    Box(
        Modifier
            .size(40.dp, 22.dp)
            .clip(TvShapes.Pill)
            .background(trackColor),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            Modifier
                .offset(x = thumbOffset)
                .size(18.dp)
                .clip(CircleShape)
                .background(Color.White)
        )
    }
}
