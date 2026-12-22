package com.coveplayer.client

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil.ImageLoader
import coil.compose.AsyncImage
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.rotate
import com.coveplayer.tv.R

@Composable
internal fun ResourceScreen(library: Library, browser: Browser, loader: ImageLoader, artwork: String?) {
    val nav = remember { FocusRequester() }
    val first = remember { FocusRequester() }
    var filter by remember { mutableStateOf("") }
    val query = filter.trim()
    fun matches(text: String) = text.contains(query, ignoreCase = true)
    val cards = remember(library) { browser.resourceCards() }.filter { matches(it.title) || matches(it.subtitle) }
    val local = matches("本地与网络存储 SMB WebDAV 本机目录")
    val downloads = matches("离线下载 管理已下载影片")
    val discovery = matches("TMDB 发现 热门电影与剧集")
    val folders = matches("媒体库 浏览媒体分类")
    val hasTools = local || downloads || discovery || folders
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { first.requestFocus() }
    }
    Column(Modifier.fillMaxSize().padding(bottom = 18.dp)) {
        HomeNavigation(library, loader, browser, nav) {}
        Row(Modifier.fillMaxWidth().padding(horizontal = TvDesign.SAFE_H.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("管理资源", Modifier.weight(1f), color = TvColors.Text, fontSize = 23.sp, fontWeight = FontWeight.Bold)
            var editing by remember { mutableStateOf(false) }
            Row(Modifier.width(224.dp).height(36.dp).background(TvColors.SurfaceGlass, TvShapes.Pill)
                .border(1.dp, if (editing) Color.White else TvColors.OutlineSubtle, TvShapes.Pill)
                .padding(horizontal = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                TvIcon(R.drawable.nav_search, TvColors.TextSecondary, Modifier.size(15.dp))
                Box(Modifier.weight(1f).padding(start = 8.dp)) {
                    if (filter.isEmpty()) Text("搜索入口或服务器", color = TvColors.TextSecondary, fontSize = 12.sp)
                    BasicTextField(filter, { filter = it }, Modifier.fillMaxWidth().onFocusChanged { editing = it.isFocused },
                        textStyle = TextStyle(color = TvColors.Text, fontSize = 12.sp),
                        singleLine = true, cursorBrush = SolidColor(Color.White))
                }
            }
            TvButton("切换线路") { browser.openRoutes() }
            TvButton("添加服务器", icon = R.drawable.ui_add) { browser.addServer() }
            TvButton("管理") { browser.manageAccounts() }
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(4),
            contentPadding = PaddingValues(horizontal = TvDesign.SAFE_H.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!hasTools && cards.isEmpty()) item(span = { GridItemSpan(4) }) {
                Text("没有匹配的入口或服务器", color = TvColors.TextSecondary, fontSize = 14.sp)
            }
            if (hasTools) item(span = { GridItemSpan(4) }) {
                Text("快捷入口", color = TvColors.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
            if (local) item {
                ExtensionCard("本地与网络存储", "SMB · WebDAV · 本机目录", R.drawable.settings_storage,
                    Color(0xFFF2AA49), Modifier.fillMaxWidth().height(116.dp)
                        .then(if (cards.isEmpty()) Modifier.focusRequester(first) else Modifier)) { browser.localMedia() }
            }
            if (downloads) item {
                ExtensionCard("离线下载", "管理已下载影片", R.drawable.ui_download,
                    Color(0xFF59B2F6), Modifier.fillMaxWidth().height(116.dp)) { browser.openDownloads() }
            }
            if (discovery) item {
                ExtensionCard("TMDB 发现", "热门电影与剧集", R.drawable.nav_search,
                    Color(0xFFAC8AF5), Modifier.fillMaxWidth().height(116.dp)) { browser.tmdbDiscovery() }
            }
            if (folders) item {
                ExtensionCard("媒体库", "浏览媒体分类", R.drawable.nav_library,
                    Color(0xFF50C7AF), Modifier.fillMaxWidth().height(116.dp)) { browser.openLibraries() }
            }
            if (cards.isNotEmpty()) item(span = { GridItemSpan(4) }) {
                Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("我的服务器", Modifier.weight(1f), color = TvColors.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text("确认切换  ·  长按或按菜单键管理", color = TvColors.TextSecondary, fontSize = 12.sp)
                }
            }
            items(cards, key = { it.id }, span = { GridItemSpan(2) }) { card ->
                ResourceCardView(card, browser, loader, artwork, Modifier.fillMaxWidth().height(136.dp)
                    .then(if (card == cards.firstOrNull()) Modifier.focusRequester(first) else Modifier))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ResourceCardView(card: Browser.ResourceCard, browser: Browser, loader: ImageLoader, artwork: String?, modifier: Modifier) {
    val shape = TvShapes.Lg
    var focused by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused || menuOpen) TvDesign.FOCUS_SCALE_BUTTON else 1f, tween(TvDesign.ANIM_FOCUS_MS), label = "res-scale")
    val bg by animateColorAsState(
        when {
            focused || menuOpen -> TvColors.SurfaceRaised
            card.active -> TvColors.SurfaceSelected
            else -> TvColors.SurfaceGlass
        },
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "res-bg"
    )
    val border by animateColorAsState(
        when {
            focused || menuOpen -> TvColors.OutlineFocused
            card.active -> TvColors.Outline
            else -> TvColors.OutlineSubtle
        },
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "res-border"
    )
    val accentGlow = if (card.jellyfin) Color(0xFF8A7CFF) else Color(0xFF52B54B)
    Box(modifier) {
        Box(
            Modifier
                .fillMaxSize()
                .scale(scale)
                .tvCardGlow(focused || menuOpen, accentGlow, TvDesign.RADIUS_LG.dp)
                .onFocusChanged { focused = it.isFocused }
                .clip(shape)
                .background(bg)
                .background(Brush.horizontalGradient(listOf(accentGlow.copy(alpha = 0.18f), Color.Transparent)))
                .border(if (focused || menuOpen) 2.dp else 0.75.dp, border, shape)
                .cardMenu(
                    onClick = {
                        if (card.active) menuOpen = true
                        else browser.selectResourceFromUi(card.id)
                    },
                    open = { menuOpen = true }
                )
        ) {
            if (card.active && artwork != null) {
                AsyncImage(artwork, null, loader, Modifier.align(Alignment.CenterEnd).fillMaxWidth(0.78f).fillMaxHeight(),
                    contentScale = ContentScale.Crop)
                Spacer(Modifier.fillMaxSize().background(Brush.horizontalGradient(
                    0f to TvColors.Surface, 0.25f to TvColors.Surface, 0.85f to Color(0x4D101012))))
            }
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        if (card.active) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(TvColors.Success))
                        }
                        Text(
                            card.title,
                            color = TvColors.Text,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Box(
                        Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(Color(0x1FFFFFFF)),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            painterResource(if (card.jellyfin) R.drawable.jellyfin else R.drawable.emby),
                            if (card.jellyfin) "Jellyfin" else "Emby",
                            Modifier.size(28.dp)
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(if (card.jellyfin) "Jellyfin" else "Emby", color = TvColors.TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (card.active) "当前使用" else "确认切换", color = if (card.active) TvColors.Success else TvColors.TextSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (menuOpen) {
            val actions = buildList<Pair<String, () -> Unit>> {
                if (card.active) {
                    add("进入首页" to browser::openHomeFromResource)
                    add("切换线路与测速" to browser::openRoutes)
                } else add("切换至此服务器" to { browser.selectResourceFromUi(card.id) })
                add("编辑线路地址" to { browser.editAccountAddress(card.id) })
                add("修改显示名称" to { browser.renameAccountCard(card.id) })
                add("从本机移除" to { browser.removeAccountCard(card.id, card.title) })
            }
            TvSelectionDialog(card.title, actions, selected = -1, subtitle = if (card.jellyfin) "Jellyfin" else "Emby") { menuOpen = false }
        }
    }
}

@Composable
private fun ExtensionCard(title: String, subtitle: String, icon: Int, tint: Color, modifier: Modifier, onClick: () -> Unit) {
    val shape = TvShapes.Lg
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) TvDesign.FOCUS_SCALE_BUTTON else 1f, tween(TvDesign.ANIM_FOCUS_MS), label = "ext-scale")
    val bg by animateColorAsState(if (focused) TvColors.FocusSurface else TvColors.SurfaceGlass, tween(TvDesign.ANIM_FOCUS_MS), label = "ext-bg")
    val border by animateColorAsState(if (focused) TvColors.OutlineFocused else TvColors.OutlineSubtle, tween(TvDesign.ANIM_FOCUS_MS), label = "ext-border")
    val fg = if (focused) TvColors.OnFocus else TvColors.Text
    val sub = if (focused) TvColors.OnFocus.copy(alpha = 0.72f) else TvColors.TextSecondary
    Box(
        modifier
            .scale(scale)
            .onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .background(bg)
            .background(Brush.linearGradient(listOf(tint.copy(alpha = if (focused) 0.4f else 0.2f), Color.Transparent)))
            .border(if (focused) 2.dp else 0.75.dp, border, shape)
            .clickable(onClick = onClick)
            .padding(15.dp)
    ) {
        Image(painterResource(icon), null,
            Modifier.align(Alignment.TopEnd).size(55.dp).rotate(-9f),
            colorFilter = ColorFilter.tint(if (focused) fg else tint))
        TvIcon(R.drawable.ui_next, sub, Modifier.align(Alignment.BottomEnd).size(13.dp))
        Column(Modifier.align(Alignment.BottomStart), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, color = fg, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
