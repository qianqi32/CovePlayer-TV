package com.coveplayer.client

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.Text
import coil.ImageLoader
import coil.compose.AsyncImage
import com.coveplayer.core.*
import com.coveplayer.tv.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val night = Color(0xFF0B1117)
private val secondary = Color(0xFFCAD2DC)
private val capsule = RoundedCornerShape(50)
private val gutter = 44.dp

private fun Video.episodeLabel() = if (episodeNumber > 0) "第 $seasonNumber 季 · 第 $episodeNumber 集" else title

private fun timeLabel(ms: Long): String {
    val seconds = ms / 1000
    return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    else "%d:%02d".format(seconds / 60, seconds % 60)
}

@Composable
internal fun Action(label: String, modifier: Modifier = Modifier, icon: Int? = null,
                   selected: Boolean = false, compact: Boolean = false, click: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val text = if (focused) night else Color.White
    val fill = when {
        focused -> Color.White
        selected -> Color(0x665EAFAB)
        else -> Color(0x33DCE6F0)
    }
    Row(modifier.heightIn(min = 37.dp).onFocusChanged { focused = it.isFocused }
        .clip(capsule).background(fill).clickable(onClick = click)
        .padding(horizontal = if (compact) 9.dp else 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) Image(painterResource(icon), if (compact) label else null, Modifier.size(19.dp),
            colorFilter = ColorFilter.tint(text))
        if (!compact) Text(label, Modifier.padding(start = if (icon == null) 0.dp else 8.dp), color = text,
            fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 19.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun SelectionDialog(title: String, choices: List<Pair<String, () -> Unit>>, selected: Int = 0,
                             dismiss: () -> Unit) {
    Dialog(onDismissRequest = dismiss) {
        val first = remember { FocusRequester() }
        Column(Modifier.width(410.dp).heightIn(max = 400.dp).background(Color(0xFA151D26), RoundedCornerShape(20.dp))
            .padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 21.sp)
            LazyColumn(state = rememberLazyListState(selected), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                itemsIndexed(choices) { index, (name, action) ->
                    Action(name, Modifier.fillMaxWidth().then(if (index == selected) Modifier.focusRequester(first) else Modifier)) {
                        dismiss()
                        action()
                    }
                }
            }
        }
        LaunchedEffect(Unit) { first.requestFocus() }
    }
}

@Composable
internal fun DetailScreen(library: Library, item: Video, browser: Browser, loader: ImageLoader, reduced: Boolean) {
    val series = if (item.series) item.id else item.seriesId
    var sourceId by rememberSaveable { mutableStateOf<String?>(null) }
    val version = item.sources.firstOrNull { it.id == sourceId } ?: item.sources.singleOrNull()
    val playbackSource = version?.id?.takeIf { it == sourceId }
    val extras = remember(library, playbackSource) { browser.detailExtras(library, item, playbackSource) }
    var dialog by remember { mutableStateOf("") }
    var current by remember(library) { mutableStateOf(if (item.series) library.videos.firstOrNull { it.positionMs > 0 }
        ?: library.videos.firstOrNull { !it.played } ?: library.videos.firstOrNull() else item) }
    var resumeError by remember(library) { mutableStateOf("") }
    LaunchedEffect(library) {
        if (item.series) {
            try {
                val resume = withContext(Dispatchers.IO) {
                    library.cache.Read().browse(Query(resume = true)).videos.firstOrNull { it.seriesId == item.id }
                }
                if (resume != null) current = resume
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                resumeError = "续播记录 · ${failureMessage(error)}"
            }
        }
    }
    val primary = remember { FocusRequester() }
    val scroll = rememberScrollState()
    var section by rememberSaveable { mutableStateOf("详情") }
    var restore by remember { mutableStateOf(section) }
    var destination by remember { mutableIntStateOf(0) }
    @Composable
    fun Modifier.area(name: String): Modifier {
        var top by remember { mutableIntStateOf(0) }
        return onPlaced { top = it.positionInParent().y.toInt() }.onFocusChanged {
            if (it.hasFocus) {
                section = name
                destination = top
                restore = ""
            }
        }.focusGroup()
    }
    LaunchedEffect(destination) {
        if (restore.isEmpty()) {
            if (reduced) scroll.scrollTo(destination) else scroll.animateScrollTo(destination)
        }
    }
    LaunchedEffect(library) {
        if (section == "详情") primary.requestFocus()
    }
    BackHandler(section != "详情") {
        if (!browser.cancelLoading()) primary.requestFocus()
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(night)) {
        val density = Density(constraints.maxWidth / 960f, LocalDensity.current.fontScale)
        val screen = with(density) { constraints.maxHeight.toDp() }
        CompositionLocalProvider(LocalDensity provides density) {
            val background = item.background ?: item.poster
            AsyncImage(background, null, loader, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            Spacer(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Color(0xF5091017),
                0.35f to Color(0xCB091017), 0.78f to Color.Transparent))
                .background(Brush.verticalGradient(0.25f to Color.Transparent, 0.78f to night.copy(alpha = 0.74f), 1f to night))
                .background(if (section == "详情") Color.Transparent else night.copy(alpha = 0.82f)))
            Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(bottom = 35.dp)) {
                Column(Modifier.area("详情").heightIn(min = screen * 0.77f).padding(start = gutter, top = 24.dp)
                    .width(410.dp), verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom)) {
                    FilmTitle(item, loader)
                    val metadata = listOf(item.premiereDate.ifBlank { item.year }, item.genres,
                        if (item.durationMs >= 60000) "${item.durationMs / 60000} 分钟" else "",
                        item.communityRating?.let { "★ %.1f".format(it) }.orEmpty())
                    val summary = metadata.filter { it.isNotEmpty() }.joinToString("    ·    ")
                    if (summary.isNotEmpty()) Text(summary, color = Color.White, fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (item.overview.isNotBlank()) Text(item.overview.trim(), fontSize = 13.sp, lineHeight = 20.sp,
                        color = secondary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    val format = version?.format.orEmpty().ifBlank { version?.name.orEmpty() }
                    if (format.isNotBlank()) Text(format, color = secondary, fontSize = 12.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        if (!item.series) Action(if (item.played) "标为未看" else "标为已看", icon = R.drawable.detail_seen,
                            selected = item.played, compact = true) { browser.togglePlayed(library, item) }
                        Action(if (item.favorite) "取消收藏" else "加入收藏", icon = R.drawable.nav_favorite,
                            selected = item.favorite, compact = true) { browser.toggleFavorite(library, item) }
                        if (item.sources.size > 1) Action(version?.name ?: "自动选版", Modifier.widthIn(max = 185.dp),
                            icon = R.drawable.detail_versions) { dialog = "选择版本" }
                        if (item.overview.isNotBlank()) Action("完整简介", icon = R.drawable.detail_info, compact = true) {
                            browser.information(item.title, item.overview)
                        }
                        if (extras.isNotEmpty()) Action("更多操作", icon = R.drawable.detail_more, compact = true) { dialog = "更多操作" }
                    }
                    val target = current
                    if (target != null) {
                        val label = buildString {
                            append(if (target.positionMs > 0) "继续播放" else "播放")
                            if (series != null) append("   ${target.episodeLabel()}")
                            if (target.positionMs > 0) append("   ${timeLabel(target.positionMs)}")
                        }
                        Action(label, Modifier.focusRequester(primary).width(354.dp).height(46.dp), R.drawable.detail_play) {
                            browser.playDetail(library, target, playbackSource)
                        }
                    } else Action("暂无剧集 · 返回", Modifier.focusRequester(primary), click = browser::back)
                    if (resumeError.isNotEmpty()) Text(resumeError, color = secondary, fontSize = 12.sp)
                }
                if (series != null) Episodes(library, item, series, current, browser, loader, playbackSource,
                    Modifier.area("选集"), restore == "选集")
                if (item.credits.isNotEmpty()) Credits(item, loader, Modifier.area("演职人员"), restore == "演职人员") {
                    browser.showCredit(library, it)
                }
                Similar(library, series ?: item.id, loader, browser, Modifier.area("相似推荐"), restore == "相似推荐")
                MediaInformation(item, version, browser, Modifier.area("媒体信息"), restore == "媒体信息")
            }
            when (dialog) {
                "更多操作" -> SelectionDialog(dialog, extras) { dialog = "" }
                "选择版本" -> {
                    val versions = listOf("自动选版" to { sourceId = null }) + item.sources.map { source ->
                        listOf(source.name, source.format).filter { it.isNotBlank() }.joinToString("  ·  ") to { sourceId = source.id }
                    }
                    SelectionDialog(dialog, versions, item.sources.indexOfFirst { it.id == sourceId } + 1) { dialog = "" }
                }
            }
        }
    }
}

@Composable
private fun RailTitle(label: String) {
    Text(label, Modifier.padding(start = gutter, top = 24.dp, bottom = 4.dp), color = Color.White,
        fontSize = 18.sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun Credits(item: Video, loader: ImageLoader, modifier: Modifier, restore: Boolean, select: (Person) -> Unit) {
    var index by rememberSaveable { mutableIntStateOf(0) }
    val start = index.coerceAtMost(item.credits.lastIndex)
    val first = remember { FocusRequester() }
    Column(modifier) {
        RailTitle("演职人员")
        LazyRow(state = rememberLazyListState(start), contentPadding = PaddingValues(gutter, 10.dp),
            horizontalArrangement = Arrangement.spacedBy(15.dp)) {
            itemsIndexed(item.credits) { i, person ->
                var focused by remember { mutableStateOf(false) }
                Column(Modifier.width(92.dp).then(if (start == i) Modifier.focusRequester(first) else Modifier)
                    .onFocusChanged {
                        focused = it.isFocused
                        if (focused) index = i
                    }.clickable { select(person) }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(76.dp).border(2.dp, if (focused) Color.White else Color.Transparent, CircleShape)
                        .padding(4.dp).clip(CircleShape).background(Color(0xFF293747)), contentAlignment = Alignment.Center) {
                        Text(person.name.take(1), fontSize = 25.sp, color = secondary)
                        if (person.photo != null) AsyncImage(person.photo, null, loader, Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop)
                    }
                    Text(person.name, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(person.role, color = secondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    LaunchedEffect(Unit) { if (restore) first.requestFocus() }
}

@Composable
private fun Similar(library: Library, id: String, loader: ImageLoader, browser: Browser, modifier: Modifier, restore: Boolean) {
    var retry by remember { mutableIntStateOf(0) }
    var selected by rememberSaveable { mutableStateOf("") }
    val result by produceState<Result<Page>?>(null, library.server, id, retry) {
        value = null
        value = withContext(Dispatchers.IO) { runCatching { library.cache.Read().browse(Query(similar = id)) } }
    }
    val page = result ?: return
    val videos = page.getOrNull()?.videos.orEmpty()
    val first = remember { FocusRequester() }
    Column(modifier) {
        if (videos.isNotEmpty()) {
            RailTitle("相似推荐")
            val start = videos.indexOfFirst { it.id == selected }.coerceAtLeast(0)
            LazyRow(state = rememberLazyListState(start), contentPadding = PaddingValues(gutter, 10.dp),
                horizontalArrangement = Arrangement.spacedBy(13.dp)) {
                itemsIndexed(videos) { i, video ->
                    var focused by remember { mutableStateOf(false) }
                    HomePoster(video, loader, false, focused, Modifier
                        .then(if (i == start) Modifier.focusRequester(first) else Modifier)
                        .onFocusChanged {
                            focused = it.isFocused
                            if (focused) selected = video.id
                        }.clickable { browser.select(video) })
                }
            }
        } else if (page.isFailure || restore) {
            val reason = page.exceptionOrNull()?.let(::failureMessage) ?: "暂无内容"
            Action("相似推荐 · $reason · 重试", Modifier.padding(start = gutter, top = 22.dp).focusRequester(first)) { retry++ }
        }
    }
    LaunchedEffect(Unit) { if (restore) first.requestFocus() }
}

@Composable
private fun MediaInformation(item: Video, version: Version?, browser: Browser, modifier: Modifier, restore: Boolean) {
    val first = remember { FocusRequester() }
    val lines = item.mediaInformation(version)
    Column(modifier.padding(start = gutter, end = gutter, top = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Action("媒体信息", Modifier.focusRequester(first), R.drawable.detail_info) {
            browser.information(item.title, lines.joinToString("\n"))
        }
        Text(lines.take(3).joinToString("\n"), fontSize = 13.sp, color = secondary, maxLines = 3,
            lineHeight = 21.sp, overflow = TextOverflow.Ellipsis)
    }
    LaunchedEffect(Unit) { if (restore) first.requestFocus() }
}
