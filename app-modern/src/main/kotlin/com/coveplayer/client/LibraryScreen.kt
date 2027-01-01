package com.coveplayer.client

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import com.coveplayer.tv.R
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil.ImageLoader

@Composable
internal fun LibraryScreen(library: Library, browser: Browser, loader: ImageLoader, focusTab: Boolean) {
    val query = library.query
    val showNav = query.favorites || query.mediaWall
    val nav = remember { FocusRequester() }
    val first = remember { FocusRequester() }
    val tools = remember { FocusRequester() }
    val actions = remember(library) {
        val filters = browser.actions(library)
        if (query.mediaWall) listOf("分类" to browser::openLibraries) + filters else filters
    }
    val focusCard = library.videos.isNotEmpty() && (actions.isEmpty() || library.cardSelected)
    val selectedAction = library.actionIndex.coerceIn(0, actions.lastIndex.coerceAtLeast(0))
    val wide = query.seriesId != null || query.type == "Episode" || query.resume || query.airDate != null
    val columns = Math.round((if (wide) 4 else 6) / browser.cardScale).toInt()
    val focusedIndex = library.focus.coerceIn(0, library.videos.lastIndex.coerceAtLeast(0))
    var selected by remember { mutableIntStateOf(focusedIndex) }
    var targetAmbient by remember { mutableStateOf(TvColors.Background) }
    val ambient by animateColorAsState(
        targetAmbient,
        tween(TvDesign.ANIM_BACKDROP_MS),
        label = "lib-ambient"
    )
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val w = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val h = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val glowBrush = Brush.radialGradient(
            colorStops = arrayOf(
                0f to lerp(ambient, TvColors.Background, 0.22f),
                0.55f to lerp(ambient, TvColors.Background, 0.68f),
                1f to TvColors.Background
            ),
            center = Offset(w * 0.28f, h * 0.16f),
            radius = maxOf(w, h) * 1.25f
        )
        Box(Modifier.fillMaxSize().background(glowBrush)) {
            Column(Modifier.fillMaxSize()) {
                if (showNav) {
                    HomeNavigation(library, loader, browser, nav) {}
                }
                // CapyPlayer TV 极简三段式顶栏：左（返回 + 标题）｜中/右（轻量操作胶囊 + 计数）
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(
                            start = TvDesign.SAFE_H.dp,
                            end = TvDesign.SAFE_H.dp,
                            top = if (showNav) 4.dp else 18.dp,
                            bottom = 10.dp
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (!showNav) {
                        var backFocused by remember { mutableStateOf(false) }
                        Box(
                            Modifier
                                .requiredSize(34.dp)
                                .onFocusChanged { backFocused = it.isFocused }
                                .clip(CircleShape)
                                .background(if (backFocused) TvColors.FocusSurface else TvColors.SurfaceGlass)
                                .border(0.75.dp, if (backFocused) TvColors.OutlineFocused else TvColors.OutlineSubtle, CircleShape)
                                .clickable(onClick = browser::back),
                            contentAlignment = Alignment.Center
                        ) {
                            TvIcon(R.drawable.ui_back, if (backFocused) TvColors.OnFocus else TvColors.Text,
                                Modifier.size(18.dp), "返回")
                        }
                    }
                    Text(
                        query.title,
                        Modifier.widthIn(max = 260.dp),
                        fontSize = 23.sp,
                        fontWeight = FontWeight.Bold,
                        color = TvColors.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (actions.isNotEmpty()) {
                        LazyRow(
                            Modifier.weight(1f),
                            state = rememberLazyListState(if (focusCard) 0 else selectedAction),
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            itemsIndexed(actions) { index, (label, action) ->
                                val initial = !focusCard && index == selectedAction
                                var focused by remember { mutableStateOf(false) }
                                Box(
                                    Modifier
                                        .height(32.dp)
                                        .then(if (index == selectedAction) Modifier.focusRequester(tools) else Modifier)
                                        .then(if (initial) Modifier.focusRequester(first) else Modifier)
                                        .onFocusChanged {
                                            focused = it.isFocused
                                            if (it.isFocused) {
                                                library.actionIndex = index
                                                library.cardSelected = false
                                            }
                                        }
                                        .clip(TvShapes.Pill)
                                        .background(if (focused) TvColors.FocusSurface else Color(0x28FFFFFF))
                                        .border(0.75.dp, if (focused) TvColors.OutlineFocused else Color.Transparent, TvShapes.Pill)
                                        .clickable(onClick = action)
                                        .padding(horizontal = 12.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    val tint = if (focused) TvColors.OnFocus else TvColors.TextSecondary
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                        if (label.endsWith(" ↓") || label.endsWith(" ↑")) {
                                            TvIcon(R.drawable.ui_sort, tint, Modifier.size(14.dp))
                                        }
                                        Text(
                                            label.replace(" ↓", " 降序").replace(" ↑", " 升序"),
                                            color = tint,
                                            fontSize = 12.sp,
                                            fontWeight = if (focused) FontWeight.Bold else FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (library.videos.isNotEmpty()) {
                        val total = library.page.total
                        Text(
                            "${query.offset + selected + 1} / $total",
                            color = TvColors.TextMuted,
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                    }
                }
                if (library.videos.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            TvIcon(if (query.favorites) R.drawable.nav_favorite else R.drawable.nav_library,
                                TvColors.TextSecondary, Modifier.size(34.dp))
                            Text(if (query.favorites && query.filter == null && query.year == null && query.genre == null) "暂无收藏" else "没有符合条件的影片",
                                color = TvColors.TextSecondary, fontSize = 15.sp)
                            TvButton(
                            "返回上一页",
                            Modifier.then(if (actions.isEmpty()) Modifier.focusRequester(first) else Modifier),
                            variant = TvButtonVariant.Primary,
                            click = browser::back
                            )
                        }
                    }
                } else {
                    LazyVerticalGrid(
                        GridCells.Fixed(columns),
                        state = rememberLazyGridState(focusedIndex / columns * columns),
                        contentPadding = PaddingValues(horizontal = TvDesign.SAFE_H.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        itemsIndexed(library.videos, key = { _, video -> video.id }) { index, video ->
                            var focused by remember { mutableStateOf(false) }
                            var menu by remember { mutableStateOf(false) }
                            val target = if (focusCard && focusedIndex == index) first else null
                            TvPosterCard(
                                video = video,
                                loader = loader,
                                wide = wide,
                                focused = focused,
                                modifier = Modifier
                                    .focusProperties { if (index < columns && actions.isNotEmpty()) up = tools }
                                    .then(if (target != null) Modifier.focusRequester(target) else Modifier)
                                    .onFocusChanged {
                                        focused = it.isFocused
                                        if (focused) {
                                            selected = index
                                            library.focus = index
                                            library.cardSelected = true
                                        }
                                    }
                                    .cardMenu({ browser.select(video) }) { menu = true },
                                overlayTitle = false,
                                onAmbientColor = { c -> targetAmbient = c }
                            )
                            if (menu) {
                                val options = browser.posterActions(library, video)
                                TvSelectionDialog(video.title, options, selected = -1) { menu = false }
                            }
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { (if (showNav && focusTab) nav else first).requestFocus() } }
}
