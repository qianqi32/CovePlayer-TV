package com.coveplayer.client

import android.graphics.drawable.BitmapDrawable
import android.widget.TextClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.tv.material3.Text
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.coveplayer.core.Folder
import com.coveplayer.core.Video
import com.coveplayer.tv.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private val base = Color(0xFF101D24)
private val pill = RoundedCornerShape(50)
private val tile = RoundedCornerShape(9.dp)

internal class HomeState {
    var section = Section.Navigation
    var featureId: String? = null
    var folders by mutableStateOf(emptyList<Folder>())
    val rows = mutableStateMapOf<Section, List<Video>>()
    val selected = mutableMapOf<Section, String>()
    val scroll = mutableMapOf<Section, Pair<Int, Int>>()
}

@Composable
internal fun HomeScreen(library: Library, browser: Browser, loader: ImageLoader, state: HomeState, reduced: Boolean) {
    val features = remember(library) {
        val videos = (library.videos + library.resume).distinctBy { it.seriesId ?: it.id }
        videos.sortedByDescending { it.background != null }.take(7)
    }
    val actions = remember(library) { browser.actions(library) }
    val rows = remember(library) { browser.homeRows }
    val order = remember(library) { rows.order.filter(rows::visible) }
    var folderError by remember { mutableStateOf("") }
    val parallel = remember { Semaphore(if (reduced) 2 else 3) }
    var requested by remember(library) { mutableIntStateOf(maxOf(3, order.indexOf(state.section) + 3)) }
    for (section in order.take(requested)) {
        if (section == Section.Resume) continue
        LaunchedEffect(library, section) {
            try {
                parallel.withPermit {
                    suspend fun load(read: MediaCache.Read) {
                        if (section == Section.Libraries) {
                            state.folders = withContext(Dispatchers.IO) { read.folders() }
                        } else {
                            state.rows[section] = withContext(Dispatchers.IO) { rows.load(section, library, read) }
                        }
                    }
                    val cached = library.cache.Read(allowStale = true)
                    load(cached)
                    if (cached.stale) load(library.cache.Read())
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                folderError = "${section.title} · ${failureMessage(error)}"
            }
        }
    }
    fun videos(section: Section) = if (section == Section.Resume) library.resume else state.rows[section].orEmpty()
    val shelves = order.filter {
        if (it == Section.Libraries) true else videos(it).isNotEmpty()
    } + Section.More
    val sections = buildList {
        add(Section.Navigation)
        if (features.isNotEmpty()) add(Section.Feature)
        addAll(shelves)
    }
    val targets = remember { Section.entries.associateWith { FocusRequester() } }
    var active by remember { mutableStateOf(state.section.takeIf { it in sections } ?: Section.Navigation) }
    fun focus(section: Section) {
        active = section
        state.section = section
        if (section == Section.More) requested = order.size
        else if (section != Section.Navigation) requested = maxOf(requested, order.indexOf(section) + 4)
    }
    LaunchedEffect(Unit) { targets.getValue(active).requestFocus() }
    LaunchedEffect(sections) {
        if (active !in sections) targets.getValue(Section.Navigation).requestFocus()
    }
    BackHandler(active != Section.Navigation) {
        if (!browser.cancelLoading()) targets.getValue(Section.Navigation).requestFocus()
    }
    LaunchedEffect(folderError) {
        if (folderError.isNotEmpty()) {
            delay(5000)
            folderError = ""
        }
    }
    var tint by remember { mutableStateOf(base) }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xFF0B1117)).onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        val step = when (event.key) {
            Key.DirectionUp -> -1
            Key.DirectionDown -> 1
            else -> return@onPreviewKeyEvent false
        }
        sections.getOrNull(sections.indexOf(active) + step)?.let { targets.getValue(it).requestFocus() }
        true
    }) {
        // 以 960 × 540 为布局基准，避免电视系统不同的显示密度改变每行卡片数。
        val density = Density(constraints.maxWidth / 960f, LocalDensity.current.fontScale)
        val screen = with(density) { constraints.maxHeight.toDp() }
        CompositionLocalProvider(LocalDensity provides density) {
            val heroHeight = if (features.isEmpty()) 80.dp else screen * 0.833f
            val browsing = active != Section.Navigation && active != Section.Feature
            val before = shelves.takeWhile { it != active }.sumOf { it.height }.dp
            val end = shelves.sumOf { it.height }.dp + 15.dp
            val offset by animateDpAsState(if (browsing) heroHeight - 25.dp +
                minOf(before, (end - screen + 25.dp).coerceAtLeast(0.dp)) else 0.dp, tween(if (reduced) 0 else 240))
            val backdrop = if (browsing) Brush.radialGradient(
                listOf(lerp(tint, Color.White, 0.12f), Color(0xFF0B1117)),
                center = androidx.compose.ui.geometry.Offset(constraints.maxWidth * 0.18f, 0f),
                radius = constraints.maxWidth * 0.8f
            ) else Brush.verticalGradient(0f to tint, 0.84f to tint, 1f to Color(0xFF0B1117))
            Box(Modifier.fillMaxSize().background(backdrop)) {
                Column(Modifier.fillMaxWidth().wrapContentHeight(Alignment.Top, unbounded = true).offset(y = -offset)) {
                    Box(Modifier.fillMaxWidth().height(heroHeight)) {
                        if (features.isNotEmpty()) {
                            Feature(features, state, loader, reduced, active, targets.getValue(Section.Feature),
                                { focus(Section.Feature) }, browser::select, tint) { tint = it }
                        }
                        HomeNavigation(library, loader, browser, targets.getValue(Section.Navigation)) { focus(Section.Navigation) }
                    }
                    for (section in sections.dropWhile { it == Section.Navigation || it == Section.Feature }) {
                        key(section) {
                            val target = targets.getValue(section)
                            val onFocus = { focus(section) }
                            when (section) {
                                Section.Libraries -> {
                                    val folders = state.folders
                                    val ids = folders.map { it.id }.ifEmpty { listOf("__open_libraries__") }
                                    Shelf("我的媒体库", section, state, target, ids, onFocus,
                                        { index ->
                                            if (folders.isEmpty()) browser.openLibraries()
                                            else browser.openFolder(folders[index].id, folders[index].name)
                                        }) { index, focused, modifier ->
                                        Shortcut(if (folders.isEmpty()) "打开媒体库" else folders[index].name,
                                            focused, modifier, true)
                                    }
                                }
                                Section.More -> Shelf("更多", section, state, target, actions.map { it.first }, onFocus,
                                    { actions[it].second() }) { index, focused, modifier ->
                                    Shortcut(actions[index].first, focused, modifier, false)
                                }
                                else -> {
                                    val cards = videos(section)
                                    Shelf(section.title, section, state, target, cards.map { it.id }, onFocus,
                                        { browser.select(cards[it]) }) { index, focused, modifier ->
                                        HomePoster(cards[index], loader, section.wide, focused, modifier)
                                    }
                                }
                            }
                        }
                    }
                }
                if (folderError.isNotBlank()) Text(folderError, color = Color.White,
                    modifier = Modifier.align(Alignment.BottomCenter).background(base, pill).padding(12.dp))
            }
        }
    }
}

@Composable
internal fun HomeNavigation(library: Library, loader: ImageLoader, browser: Browser,
                           target: FocusRequester, focus: () -> Unit) {
    val server = library.server
    val account = server.account
    val serverName by produceState(account.displayName, server) {
        value = withContext(Dispatchers.IO) { server.homeName }
    }
    val avatar by produceState<String?>(null, server) {
        value = withContext(Dispatchers.IO) { server.homeAvatar }
    }
    val icon = painterResource(if (account.jellyfin) R.drawable.jellyfin else R.drawable.emby)
    val nav = remember { browser.navigation().toMap() }
    val icons = remember { linkedMapOf("首页" to R.drawable.nav_home, "资源库" to R.drawable.nav_library,
        "收藏" to R.drawable.nav_favorite, "搜索" to R.drawable.nav_search, "设置" to R.drawable.nav_settings) }
    Box(Modifier.fillMaxWidth().padding(horizontal = 43.dp, vertical = 19.dp)) {
        var accountFocus by remember { mutableStateOf(false) }
        Row(Modifier.align(Alignment.CenterStart).widthIn(max = 174.dp).onFocusChanged {
            accountFocus = it.isFocused
            if (it.isFocused) focus()
            }.border(1.5.dp, if (accountFocus) Color.White else Color.Transparent, pill)
            .clip(pill).clickable(onClick = browser::chooseResource).padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            AsyncImage(avatar, "切换服务器", loader, Modifier.size(27.dp).clip(RoundedCornerShape(7.dp)),
                placeholder = icon, fallback = icon, error = icon, contentScale = ContentScale.Crop)
            Text(serverName, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 7.dp))
        }
        Row(Modifier.align(Alignment.Center).background(Color(0xDC20242B), pill).padding(3.dp)) {
            icons.forEach { (label, icon) ->
                val selected = label == library.section
                var focused by remember { mutableStateOf(false) }
                val color = if (focused) base else Color.White
                val fill = when {
                    focused -> Color.White
                    selected -> Color.White.copy(alpha = 0.13f)
                    else -> Color.Transparent
                }
                Row(Modifier.height(33.dp).then(if (selected) Modifier.focusRequester(target) else Modifier)
                    .onFocusChanged {
                        focused = it.isFocused
                        if (focused) focus()
                    }.clip(pill).background(fill).clickable(onClick = nav.getValue(label)).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(icon), null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(color))
                    Text(label, Modifier.padding(start = 6.dp), color = color, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        val clockSize = with(LocalDensity.current) { 16.sp.toPx() }
        AndroidView(factory = { context -> TextClock(context).apply {
            format12Hour = "HH:mm"
            format24Hour = "HH:mm"
            setTextColor(android.graphics.Color.WHITE)
        } }, modifier = Modifier.align(Alignment.CenterEnd), update = {
            it.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, clockSize)
        })
    }
}

@Composable
private fun Feature(videos: List<Video>, state: HomeState, loader: ImageLoader, reduced: Boolean,
                    active: Section, target: FocusRequester, focus: () -> Unit, select: (Video) -> Unit,
                    tint: Color, setTint: (Color) -> Unit) {
    var index by remember { mutableIntStateOf(videos.indexOfFirst { it.id == state.featureId }.coerceAtLeast(0)) }
    val video = videos[index]
    val focused = active == Section.Feature
    LaunchedEffect(active, index) {
        state.featureId = video.id
        if (active == Section.Navigation && videos.size > 1) {
            delay(8000)
            index = (index + 1) % videos.size
        }
    }
    Box(Modifier.fillMaxSize().focusRequester(target).onFocusChanged { if (it.isFocused) focus() }
        .onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (event.key) {
                Key.DirectionLeft -> index = (index + videos.size - 1) % videos.size
                Key.DirectionRight -> index = (index + 1) % videos.size
                else -> return@onPreviewKeyEvent false
            }
            true
        }.clickable(interactionSource = null, indication = null) {
            val selected = videos[index]
            state.featureId = selected.id
            select(selected)
        }.background(base)) {
        key(video.id) {
            val context = LocalContext.current
            LaunchedEffect(video.id) { if (video.background == null) setTint(base) }
            if (video.background != null) {
                val request = remember { ImageRequest.Builder(context).data(video.background)
                    .size(if (reduced) 854 else 1280, if (reduced) 480 else 720).allowHardware(false).build() }
                AsyncImage(request, null, loader, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                    onError = { setTint(base) }, onSuccess = { result ->
                        val bitmap = (result.result.drawable as? BitmapDrawable)?.bitmap
                        if (bitmap != null && !reduced) {
                            var sample = Color(bitmap.getPixel(0, 0))
                            for (i in 1..8) {
                                val pixel = bitmap.getPixel(bitmap.width * i / 9, bitmap.height * 3 / 4)
                                sample = lerp(sample, Color(pixel), 1f / (i + 1))
                            }
                            setTint(lerp(base, sample, 0.22f))
                        }
                    })
            } else if (video.poster != null) {
                AsyncImage(video.poster, null, loader, Modifier.align(Alignment.CenterEnd)
                    .padding(end = 72.dp, top = 50.dp).fillMaxHeight(0.78f).width(280.dp),
                    contentScale = ContentScale.Fit)
            }
            Spacer(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Color(0xAD081116),
                0.34f to Color(0x66081116), 0.7f to Color.Transparent))
                .background(Brush.verticalGradient(0f to Color(0x99060A10), 0.25f to Color.Transparent,
                    0.53f to Color.Transparent, 0.82f to Color(0x9909131A), 1f to tint)))
            FeatureInfo(video, loader, Modifier.align(Alignment.BottomStart).padding(start = 44.dp, bottom = 28.dp))
        }
        Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp)
            .background(Color(0x70070D11), pill).border(1.dp, if (focused) Color.White else Color.Transparent, pill)
            .padding(horizontal = 9.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            videos.indices.forEach { i ->
                Spacer(Modifier.size(if (index == i) 14.dp else 6.dp, 6.dp)
                    .background(if (index == i) Color.White else Color(0x70FFFFFF), pill))
            }
        }
    }
}

@Composable
internal fun FilmTitle(video: Video, loader: ImageLoader) {
    var logoLoaded by remember(video.logo) { mutableStateOf(false) }
    Box(Modifier.height(94.dp), contentAlignment = Alignment.BottomStart) {
        if (video.logo != null) AsyncImage(video.logo, video.title, loader, Modifier.size(245.dp, 94.dp),
            alignment = Alignment.BottomStart, contentScale = ContentScale.Fit, onSuccess = { logoLoaded = true })
        if (!logoLoaded) Text(video.title, color = Color.White, fontWeight = FontWeight.Bold,
            fontSize = 36.sp, lineHeight = 43.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun FeatureInfo(video: Video, loader: ImageLoader, modifier: Modifier) {
    Column(modifier.width(345.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        FilmTitle(video, loader)
        val minutes = video.durationMs / 60000
        val duration = when {
            minutes >= 60 -> "${minutes / 60} 小时 ${minutes % 60} 分钟"
            minutes > 0 -> "$minutes 分钟"
            else -> ""
        }
        val info = listOf(video.year, video.genres, duration).filter { it.isNotBlank() }.joinToString("   •   ")
        if (info.isNotEmpty()) Text(info, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp,
            lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (video.overview.isNotBlank()) Text(video.overview, color = Color.White, fontSize = 13.sp,
            lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        video.communityRating?.let { rating ->
            Text("★  %.1f   社区评分".format(rating), color = Color.White, fontWeight = FontWeight.Bold,
                fontSize = 13.sp, lineHeight = 17.sp)
        }
    }
}

@Composable
private fun Shelf(title: String, section: Section, state: HomeState, target: FocusRequester,
                  ids: List<String>, focus: () -> Unit, click: (Int) -> Unit,
                  content: @Composable (Int, Boolean, Modifier) -> Unit) {
    val initial = ids.indexOf(state.selected[section]).coerceAtLeast(0)
    var selected by remember(ids) { mutableIntStateOf(initial) }
    val visibleCount = if (section.height == 260) 7 else 5
    val saved = state.scroll[section]?.takeIf { initial in it.first until it.first + visibleCount }
    val list = rememberLazyListState(saved?.first ?: initial, saved?.second ?: 0)
    // 触屏横滑可能把上次选中的卡片移出组合，此时让方向键落在可见项。
    val entry by remember(list, ids) {
        derivedStateOf {
            val visible = list.layoutInfo.visibleItemsInfo
            if (visible.isEmpty() || visible.any { it.index == selected }) selected
            else list.firstVisibleItemIndex.coerceAtMost(ids.lastIndex)
        }
    }
    DisposableEffect(list) {
        onDispose { state.scroll[section] = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset }
    }
    Column(Modifier.height(section.height.dp)) {
        Text("$title  ›", Modifier.padding(start = 44.dp).height(25.dp), fontSize = 17.sp,
            fontWeight = FontWeight.Bold, color = Color.White, lineHeight = 24.sp)
        LazyRow(state = list, contentPadding = PaddingValues(horizontal = 44.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(13.dp)) {
            itemsIndexed(ids, key = { _, id -> id }) { index, id ->
                var focused by remember { mutableStateOf(false) }
                val modifier = Modifier.then(if (entry == index) Modifier.focusRequester(target) else Modifier)
                    .onFocusChanged {
                        focused = it.isFocused
                        if (focused) {
                            selected = index
                            state.selected[section] = id
                            focus()
                        }
                    }.clickable(interactionSource = null, indication = null) { click(index) }
                content(index, focused, modifier)
            }
        }
    }
}

internal fun Modifier.highlight(focused: Boolean): Modifier = if (focused) {
    scale(1.045f).border(2.dp, Color.White, RoundedCornerShape(12.dp)).padding(3.dp)
} else padding(3.dp)

@Composable
internal fun HomePoster(video: Video, loader: ImageLoader, wide: Boolean, focused: Boolean, modifier: Modifier) {
    val width = if (wide) 178.dp else 118.dp
    val height = if (wide) 100.dp else 177.dp
    val progress = wide && video.durationMs > 0 && video.positionMs > 0
    Column(modifier.width(width)) {
        Box(Modifier.wrapContentSize(Alignment.Center, unbounded = true).requiredSize(width + 6.dp, height + 6.dp)
            .highlight(focused).clip(tile).background(Color(0xFF25323D))) {
            val image = if (wide && video.seriesId == null) video.background ?: video.poster else video.poster
            AsyncImage(image, null, loader, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            if (progress) {
                val fraction = (video.positionMs.toFloat() / video.durationMs).coerceIn(0f, 1f)
                Box(Modifier.align(Alignment.BottomCenter).padding(8.dp).fillMaxWidth().height(3.dp)
                    .background(Color(0x55FFFFFF), pill)) {
                    Spacer(Modifier.fillMaxHeight().fillMaxWidth(fraction)
                        .background(if (focused) Color(0xFF8CF0D8) else Color.White, pill))
                }
            }
        }
        Text(video.title, Modifier.padding(top = 4.dp), fontSize = 13.sp, lineHeight = 18.sp,
            color = Color.White, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (progress) {
            val left = (video.durationMs - video.positionMs).coerceAtLeast(0)
            Text("剩余 ${(left + 59999) / 60000} 分钟", color = Color(0xFFB9C8D6), fontSize = 11.sp, lineHeight = 16.sp)
        }
    }
}

@Composable
private fun Shortcut(label: String, focused: Boolean, modifier: Modifier, folder: Boolean) {
    Row(modifier.width(164.dp).height(60.dp).highlight(focused).background(Color(0x16FFFFFF), tile)
        .border(0.5.dp, Color(0x24FFFFFF), tile).padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        val icon = when {
            label.contains("动画") || label.contains("动漫") -> R.drawable.category_animation
            label.contains("纪录") -> R.drawable.category_documentary
            label.contains("综艺") -> R.drawable.category_show
            label.contains("电影") -> R.drawable.category_movie
            label.contains("剧") -> R.drawable.category_tv
            else -> R.drawable.nav_library
        }
        if (folder) Image(painterResource(icon), null, Modifier.padding(end = 10.dp).size(19.dp),
            colorFilter = ColorFilter.tint(Color.White))
        Text(label, fontSize = 15.sp, color = Color.White, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
