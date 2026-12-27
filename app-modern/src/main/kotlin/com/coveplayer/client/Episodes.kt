package com.coveplayer.client

import com.coveplayer.tv.R
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil.ImageLoader
import coil.compose.AsyncImage
import com.coveplayer.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val batch = 50
private val layouts = listOf("剧照", "列表", "数字")

@Composable
internal fun Episodes(library: Library, item: Video, series: String, current: Video?, browser: Browser,
                      loader: ImageLoader, focusedEpisode: (Video) -> Unit, play: (Video) -> Unit, modifier: Modifier, restore: Boolean) {
    var mode by rememberSaveable { mutableIntStateOf(0) }
    var season by rememberSaveable { mutableStateOf<String?>(null) }
    var offset by rememberSaveable { mutableIntStateOf(-1) }
    var selected by rememberSaveable { mutableStateOf("") }
    var dialog by remember { mutableStateOf("") }
    var focusEpisodes by remember { mutableStateOf(restore) }
    var retry by remember { mutableIntStateOf(0) }
    val entry = remember { FocusRequester() }
    val picker = remember { FocusRequester() }
    val seasons by produceState<Result<List<Folder>>?>(null, library.server, series, retry) {
        value = withContext(Dispatchers.IO) { runCatching { library.cache.Read().folders(series) } }
    }
    val folders = seasons?.getOrNull().orEmpty()
    val seasonId = season ?: current?.seasonId.orEmpty()
    val start = if (offset >= 0) offset else ((current?.episodeNumber ?: 1) - 1).coerceAtLeast(0) / batch * batch
    val query = Query(seriesId = series, season = seasonId.ifBlank { null }, offset = start)
    val result by key(library, query, retry) {
        produceState<Result<Page>?>(null, query) {
            val complete = item.series && !library.page.hasMore && start == 0 && library.videos.isNotEmpty()
            value = if (complete && (seasonId.isEmpty() || library.videos.all { it.seasonId == seasonId })) {
                Result.success(library.page)
            } else {
                withContext(Dispatchers.IO) { runCatching { library.cache.Read().browse(query, limit = batch) } }
            }
        }
    }
    val page = result?.getOrNull()
    val episodes = page?.videos.orEmpty()
    val target = selected.ifBlank { current?.id.orEmpty() }
    val index = episodes.indexOfFirst { it.id == target }.coerceAtLeast(0)
    val preview = episodes.getOrNull(index)
    val total = page?.total ?: 0
    val ranges = remember(total) {
        (0 until total step batch).map { from -> "${from + 1} – ${minOf(from + batch, total)}" }
    }
    val choices = listOf(Folder("", "全部剧集")) + folders
    val seasonIndex = choices.indexOfFirst { it.id == seasonId }.coerceAtLeast(0)
    val label = if (seasonId.isNotBlank() && seasonIndex == 0) "第 ${current?.seasonNumber ?: 0} 季" else choices[seasonIndex].name
    fun changePage(id: String, from: Int) {
        season = id
        offset = from
        selected = ""
        focusEpisodes = true
    }
    Column(modifier.padding(top = 22.dp)) {
        Row(Modifier.padding(horizontal = TvDesign.SAFE_H.dp).focusProperties {
            if (episodes.isNotEmpty()) down = entry
        }.focusGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("选集", Modifier.padding(end = 6.dp), color = TvColors.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Action(label, Modifier.focusRequester(picker).widthIn(max = 220.dp), icon = R.drawable.ui_down) { dialog = "选择季" }
            Action(layouts[mode], icon = R.drawable.ui_down) { dialog = "选集样式" }
            if (ranges.size > 1) Action(ranges.getOrNull(start / batch) ?: "选择区间") { dialog = "选择区间" }
            if (seasons?.isFailure == true) Action("季列表加载失败 · 重试") { retry++ }
        }
        if (episodes.isNotEmpty()) {
            key(query, mode, page) {
                val list = rememberLazyListState(index)
                val visibleIndex by remember(list, index) {
                    derivedStateOf {
                        val visible = list.layoutInfo.visibleItemsInfo
                        if (visible.isEmpty() || visible.any { it.index == index }) index else list.firstVisibleItemIndex
                    }
                }
                LaunchedEffect(target, focusEpisodes) {
                    if (selected.isEmpty() || focusEpisodes) list.scrollToItem(index)
                    if (focusEpisodes) {
                        withFrameNanos { }
                        entry.requestFocus()
                        focusEpisodes = false
                    }
                }
                LazyRow(state = list,
                    contentPadding = PaddingValues(44.dp, 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    itemsIndexed(episodes) { i, episode ->
                        var focused by remember { mutableStateOf(false) }
                        val active = current?.id == episode.id
                        EpisodeCard(episode, loader, mode, focused, active, Modifier
                            .then(if (visibleIndex == i) Modifier.focusRequester(entry) else Modifier)
                            .onFocusChanged {
                                focused = it.isFocused
                                if (focused) {
                                    // 续播请求可能晚于方向键操作返回，保留用户已经进入的季和区间。
                                    season = seasonId
                                    offset = start
                                    selected = episode.id
                                    focusedEpisode(episode)
                                }
                            }.clickable {
                                selected = episode.id
                                play(episode)
                            })
                    }
                }
            }
            if (preview != null) {
                Text(preview.title, Modifier.padding(horizontal = TvDesign.SAFE_H.dp), fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    color = TvColors.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (preview.overview.isNotBlank()) Text(preview.overview.trim(), Modifier.padding(horizontal = TvDesign.SAFE_H.dp, vertical = 5.dp),
                    fontSize = 13.sp, lineHeight = 20.sp, color = TvColors.TextSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        } else if (result == null) {
            Text("正在读取剧集…", Modifier.padding(TvDesign.SAFE_H.dp, 15.dp), color = TvColors.TextSecondary)
        } else {
            val reason = result?.exceptionOrNull()?.let(::failureMessage) ?: "暂无剧集"
            Action("$reason · 重试", Modifier.padding(44.dp, 10.dp)) {
                if (start > 0) changePage(seasonId, 0) else retry++
            }
        }
    }
    LaunchedEffect(result, focusEpisodes) {
        if (focusEpisodes && result != null && episodes.isEmpty()) {
            picker.requestFocus()
            focusEpisodes = false
        }
    }
    when (dialog) {
        "选择季" -> SelectionDialog(dialog, choices.map { it.name to { changePage(it.id, 0) } }, seasonIndex) { dialog = "" }
        "选集样式" -> SelectionDialog(dialog, layouts.mapIndexed { i, name -> name to {
            mode = i
            focusEpisodes = true
        } }, mode) { dialog = "" }
        "选择区间" -> if (ranges.isNotEmpty()) SelectionDialog(dialog, ranges.mapIndexed { i, name -> name to { changePage(seasonId, i * batch) } },
            (start / batch).coerceIn(ranges.indices)) { dialog = "" }
    }
}

@Composable
private fun EpisodeCard(video: Video, loader: ImageLoader, mode: Int, focused: Boolean, current: Boolean, modifier: Modifier) {
    val shape = if (mode == 2) TvShapes.Sm else TvShapes.Md
    val scale by animateFloatAsState(if (focused) TvDesign.FOCUS_SCALE_CARD else 1f, tween(TvDesign.ANIM_FOCUS_MS), label = "ep-scale")
    val border by animateColorAsState(
        when {
            focused -> TvColors.OutlineFocused
            current && mode != 0 -> Color.White.copy(alpha = 0.55f)
            else -> Color.Transparent
        },
        tween(TvDesign.ANIM_FOCUS_MS),
        label = "ep-border"
    )
    val bg = when {
        focused && mode != 0 -> TvColors.SurfaceRaised
        current && mode != 0 -> TvColors.SurfaceSelected
        else -> TvColors.Surface
    }
    val epTitle = if (mode == 2 && video.episodeNumber > 0) video.episodeNumber.toString() else video.title.substringAfter(" · ")
    val subtitle = buildList {
        if (current) add("当前")
        if (mode != 2 && video.durationMs > 0) add("${video.durationMs / 60000} 分钟")
    }.joinToString(" · ")

    if (mode == 0) {
        // CapyPlayer / SenPlayer 风格：无框 16:9 剧照 + 标题与时长写在图片下方
        Column(modifier.width(196.dp)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .scale(scale)
                    .clip(shape)
                    .background(TvColors.Surface)
                    .border(if (focused) 2.dp else 0.dp, border, shape)
            ) {
                AsyncImage(video.poster, null, loader, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                if (video.played) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .size(18.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(TvColors.Success),
                        contentAlignment = Alignment.Center
                    ) {
                        TvIcon(R.drawable.detail_seen, Color.White, Modifier.size(12.dp), "已看")
                    }
                }
                if (video.positionMs > 0 && video.durationMs > 0) {
                    val progress = (video.positionMs.toFloat() / video.durationMs).coerceIn(0f, 1f)
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 7.dp, vertical = 6.dp)
                            .height(3.dp)
                            .clip(TvShapes.Pill)
                            .background(TvColors.ProgressTrack)
                    ) {
                        Spacer(
                            Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(progress)
                                .clip(TvShapes.Pill)
                                .background(Color.White)
                        )
                    }
                }
            }
            Text(
                epTitle,
                Modifier.padding(top = 6.dp),
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = if (focused || current) FontWeight.Bold else FontWeight.Medium,
                color = if (focused || current) TvColors.Text else TvColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle.isNotEmpty()) {
                Text(subtitle, color = TvColors.TextMuted, fontSize = 11.sp, lineHeight = 14.sp, maxLines = 1)
            }
        }
        return
    }

    val size = if (mode == 1) Modifier.size(296.dp, 112.dp) else Modifier.size(72.dp, 54.dp)
    Box(
        modifier
            .then(size)
            .scale(scale)
            .clip(shape)
            .background(bg)
            .border(if (focused) 2.dp else if (current) 1.dp else 0.75.dp, if (border == Color.Transparent) TvColors.OutlineSubtle else border, shape)
    ) {
        if (video.played) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(16.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(TvColors.Success),
                contentAlignment = Alignment.Center
            ) {
                TvIcon(R.drawable.detail_seen, Color.White, Modifier.size(12.dp), "已看")
            }
        }
        Column(
            Modifier
                .align(if (mode == 2) Alignment.Center else Alignment.BottomStart)
                .padding(if (mode == 2) 4.dp else 10.dp),
            horizontalAlignment = if (mode == 2) Alignment.CenterHorizontally else Alignment.Start
        ) {
            Text(epTitle, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Bold, color = TvColors.Text,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (mode == 1 && video.overview.isNotBlank()) Text(video.overview.trim(), fontSize = 12.sp,
                lineHeight = 17.sp, color = TvColors.TextSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotEmpty()) Text(subtitle, color = if (current) TvColors.Text else TvColors.TextSecondary,
                fontSize = 11.sp, lineHeight = 15.sp, maxLines = 1)
        }
        if (video.positionMs > 0 && video.durationMs > 0) {
            val progress = (video.positionMs.toFloat() / video.durationMs).coerceIn(0f, 1f)
            Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(TvColors.ProgressTrack)) {
                Spacer(Modifier.fillMaxHeight().fillMaxWidth(progress).background(Color.White))
            }
        }
    }
}
