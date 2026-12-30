package com.coveplayer.client

import android.graphics.drawable.BitmapDrawable
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.coveplayer.core.*
import com.coveplayer.tv.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val night = TvColors.Background
private val secondary = TvColors.TextSecondary
private val capsule = TvShapes.Pill
private val gutter = TvDesign.SAFE_H.dp

private fun Video.episodeLabel() = if (episodeNumber > 0) "第 $seasonNumber 季 · 第 $episodeNumber 集" else title

internal fun timeLabel(ms: Long): String {
    val seconds = ms / 1000
    return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    else "%d:%02d".format(seconds / 60, seconds % 60)
}

@Composable
internal fun Action(label: String, modifier: Modifier = Modifier, icon: Int? = null,
                   selected: Boolean = false, compact: Boolean = false, click: () -> Unit) {
    TvButton(
        label = label,
        modifier = modifier,
        icon = icon,
        variant = TvButtonVariant.Secondary,
        selected = selected,
        compact = compact,
        click = click
    )
}

@Composable
internal fun SelectionDialog(title: String, choices: List<Pair<String, () -> Unit>>, selected: Int = 0,
                             dismiss: () -> Unit) {
    TvSelectionDialog(title = title, choices = choices, selected = selected, dismiss = dismiss)
}

@Composable
internal fun DetailScreen(library: Library, item: Video, browser: Browser, loader: ImageLoader, reduced: Boolean) {
    val context = LocalContext.current
    val series = if (item.series) item.id else item.seriesId
    var dialog by remember { mutableStateOf("") }
    var current by remember(library) { mutableStateOf(if (item.series) library.videos.firstOrNull { it.positionMs > 0 }
        ?: library.videos.firstOrNull { !it.played } ?: library.videos.firstOrNull() else item) }
    var focusedEpisode by remember(library) { mutableStateOf<Video?>(null) }
    val candidate = focusedEpisode ?: current ?: item
    var target by remember(library, candidate.id) { mutableStateOf(candidate) }
    var selection by remember(library, candidate.id) { mutableStateOf(browser.remembered(candidate)) }
    var resources by remember(library, candidate.id) { mutableStateOf(emptyList<DetailSource>()) }
    val sourceId = selection.source
    val version = target.sources.find { it.id == sourceId } ?: target.sources.firstOrNull()
    var picked by remember(library, candidate.id) { mutableStateOf(false) }
    fun choose(value: PlaybackChoice) {
        picked = true
        selection = value
        browser.rememberChoice(target, value)
    }
    fun selectResource(row: DetailSource) {
        if (row.account == library.server.account.deviceId) choose(PlaybackChoice(row.version.id))
        else browser.launchResource(library, target, row)
    }
    val extras = remember(library, target, selection) { browser.detailExtras(library, target, sourceId) }
    var resumeError by remember(library) { mutableStateOf("") }
    LaunchedEffect(library) {
        if (item.series) {
            try {
                val resume = withContext(Dispatchers.IO) {
                    library.cache.Read().browse(Query(resume = true)).videos.firstOrNull { it.seriesId == item.id }
                        ?: if (library.page.hasMore && library.videos.all { it.played }) {
                            library.server.episodeToPlay(item.id)
                        } else null
                }
                if (resume != null) current = resume
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                resumeError = "续播记录 · ${failureMessage(error)}"
            }
        }
    }
    LaunchedEffect(library, candidate.id) {
        if (candidate.series) return@LaunchedEffect
        kotlinx.coroutines.delay(220)
        try {
            val details = if (candidate.id == item.id) item else kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                library.cache.Read().details(candidate.id)
            }
            target = details
            if (!picked) selection = browser.remembered(details)
            val account = library.server.account
            resources = details.sources.map { DetailSource(account.deviceId, account.displayName, details, it) }
            resources = kotlinx.coroutines.runInterruptible(Dispatchers.IO) { browser.resources(library, details) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            resumeError = failureMessage(e)
        }
    }
    val primary = remember { FocusRequester() }
    val scroll = rememberScrollState()
    var section by rememberSaveable { mutableStateOf("详情") }
    var restore by remember { mutableStateOf(section) }
    var destination by remember { mutableIntStateOf(0) }
    @Composable
    fun Modifier.area(name: String): Modifier {
        val sectionDensity = LocalDensity.current
        var top by remember { mutableIntStateOf(0) }
        return onPlaced { top = it.positionInParent().y.toInt() }.onFocusChanged {
            if (it.hasFocus) {
                section = name
                // 选集时仍保留标题和影片资料，其他栏目直接对齐顶部安全区。
                val inset = if (name == "选集") 268.dp else 24.dp
                destination = (top - with(sectionDensity) { inset.roundToPx() }).coerceAtLeast(0)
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
    val background = item.background ?: item.poster
    var targetAmbient by remember(background) { mutableStateOf(TvAmbientCache.get(background) ?: night) }
    val ambient by animateColorAsState(targetAmbient, tween(TvDesign.ANIM_BACKDROP_MS), label = "detail-ambient")

    BoxWithConstraints(Modifier.fillMaxSize().background(night)) {
        val scale = minOf(constraints.maxWidth / 960f, constraints.maxHeight / 540f).coerceAtLeast(0.5f)
        val density = Density(scale, LocalDensity.current.fontScale)
        val screen = with(density) { constraints.maxHeight.toDp() }
        CompositionLocalProvider(LocalDensity provides density) {
            // 有横版剧照时整屏完整高清铺满，无横版剧照时才用虚化竖版海报兜底，消除硬竖线劈裂。
            Box(Modifier.fillMaxSize()) {
                val hasLandscapeBackdrop = item.background != null
                val backdropUrl = item.background ?: item.poster
                val backdropRequest = remember(backdropUrl, hasLandscapeBackdrop, reduced) {
                    if (backdropUrl.isNotBlank()) {
                        ImageRequest.Builder(context)
                            .data(backdropUrl)
                            .size(if (reduced) 854 else 1280, if (reduced) 480 else 720)
                            .allowHardware(reduced)
                            .build()
                    } else backdropUrl
                }
                if (backdropUrl.isNotBlank()) {
                    AsyncImage(
                        backdropRequest, null, loader,
                        Modifier.fillMaxSize().let { base ->
                            if (!hasLandscapeBackdrop && Build.VERSION.SDK_INT >= 31 && !reduced) base.blur(28.dp) else base
                        },
                        contentScale = ContentScale.Crop,
                        onSuccess = { result ->
                            if (!reduced) {
                                val bmp = (result.result.drawable as? BitmapDrawable)?.bitmap ?: return@AsyncImage
                                val sampled = TvAmbientCache.sampleBitmap(bmp, night, 0.36f)
                                TvAmbientCache.put(backdropUrl, sampled)
                                targetAmbient = sampled
                            }
                        }
                    )
                }
                Spacer(
                    Modifier.fillMaxSize()
                        .background(
                            Brush.horizontalGradient(
                                0f to night.copy(alpha = 0.96f),
                                0.30f to night.copy(alpha = 0.73f),
                                0.52f to night.copy(alpha = 0.36f),
                                0.80f to Color.Transparent
                            )
                        )
                        .background(
                            Brush.verticalGradient(
                                0f to night.copy(alpha = 0.20f),
                                0.45f to Color.Transparent,
                                0.78f to night.copy(alpha = 0.78f),
                                1f to night
                            )
                        )
                        .background(when (section) {
                            "详情" -> Color.Transparent
                            "选集" -> night.copy(alpha = 0.48f)
                            else -> night.copy(alpha = 0.84f)
                        })
                )
            }

            Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(bottom = 36.dp)) {
                Column(
                    Modifier
                        .area("详情")
                        .fillMaxWidth()
                        .heightIn(min = if (series != null) screen * 0.58f else screen * 0.68f)
                        .padding(start = gutter, end = gutter, top = 42.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp, Alignment.Bottom)
                ) {
                    Column(Modifier.widthIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilmTitle(item, loader)
                        FilmMetadata(library, item, detail = true)
                        if (item.overview.isNotBlank()) Text(
                            item.overview.trim(),
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            color = secondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    val playable = !target.series
                    // 主操作条（进度融入播放胶囊）+ 右侧克制圆形图标
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (playable) {
                            val progressFraction = if (target.durationMs > 0 && target.positionMs > 0) {
                                (target.positionMs.toFloat() / target.durationMs).coerceIn(0f, 1f)
                            } else 0f
                            val label = if (target.positionMs > 0) "继续" else "播放"
                            val subtitle = listOfNotNull(
                                if (series != null && target.episodeNumber > 0) "第${target.seasonNumber}季 · ${target.episodeNumber}集" else null,
                                if (target.positionMs > 0) timeLabel(target.positionMs) else null
                            ).joinToString(" · ")
                            TvProgressPlayButton(
                                label = label,
                                subtitle = subtitle,
                                progress = progressFraction,
                                modifier = Modifier.focusRequester(primary)
                            ) { browser.playDetail(library, target, sourceId, selection.audio, selection.subtitle, selection.secondary, automatic = picked && sourceId == null) }
                        } else {
                            TvButton("暂无剧集 · 返回", Modifier.focusRequester(primary), variant = TvButtonVariant.Primary, click = browser::back)
                        }
                        TvCircleIconButton(
                            icon = R.drawable.nav_favorite,
                            contentDescription = if (item.favorite) "取消收藏" else "加入收藏",
                            iconTint = if (item.favorite) TvColors.Favorite else TvColors.Text,
                            active = item.favorite
                        ) { browser.toggleFavorite(library, item) }
                        if (!item.series) TvCircleIconButton(
                            icon = R.drawable.detail_seen,
                            contentDescription = if (item.played) "标为未看" else "标为已看",
                            iconTint = if (item.played) TvColors.Success else TvColors.Text,
                            active = item.played
                        ) { browser.togglePlayed(library, item) }
                        if (target.sources.isNotEmpty()) TvCircleIconButton(
                            icon = R.drawable.detail_versions,
                            contentDescription = "选择版本"
                        ) { dialog = "选择版本" }
                        if (item.overview.isNotBlank()) TvCircleIconButton(
                            icon = R.drawable.detail_info,
                            contentDescription = "完整简介"
                        ) { browser.information(item.title, item.overview) }
                        if (extras.isNotEmpty()) TvCircleIconButton(
                            icon = R.drawable.detail_more,
                            contentDescription = "更多操作"
                        ) { dialog = "更多操作" }
                    }
                    if (resumeError.isNotEmpty()) Text(resumeError, color = TvColors.Warning, fontSize = 12.sp)
                }

                if (series != null) Episodes(
                    library, item, series, current, browser, loader, { focusedEpisode = it }, { episode ->
                        if (episode.id == target.id) browser.playDetail(library, target, sourceId, selection.audio, selection.subtitle, selection.secondary, automatic = picked && sourceId == null)
                        else browser.playDetail(library, episode, null)
                    },
                    Modifier.area("选集"), restore == "选集"
                )
                if (resources.isNotEmpty()) {
                    VersionStrip(
                        account = library.server.account.deviceId,
                        sources = resources,
                        selectedId = sourceId,
                        modifier = Modifier.area("资源与版本")
                    ) { selectResource(it) }
                }
                if (item.credits.isNotEmpty()) Credits(
                    item, loader, Modifier.area("演职人员"), restore == "演职人员"
                ) { browser.showCredit(library, it) }
                Similar(library, series ?: item.id, loader, browser, Modifier.area("相似推荐"), restore == "相似推荐")
                MediaInformation(target, version, browser, Modifier.area("媒体信息"), restore == "媒体信息")
            }

            if (section == "详情") Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(start = gutter, top = 16.dp)
                    .focusProperties { canFocus = false }
                    .clip(capsule)
                    .background(TvColors.Overlay.copy(alpha = 0.72f))
                    .border(0.75.dp, TvColors.OutlineSubtle, capsule)
                    .clickable(onClick = browser::back)
                    .padding(8.dp)
            ) {
                TvIcon(R.drawable.ui_back, TvColors.Text, Modifier.size(17.dp), "返回")
            }

            when (dialog) {
                "更多操作" -> SelectionDialog(dialog, extras, selected = -1) { dialog = "" }
                "选择版本" -> {
                    val versions = listOf<Pair<String, () -> Unit>>(
                        "自动选版" to { choose(PlaybackChoice()) },
                        "音轨与字幕" to { browser.configureTracks(target, selection, ::choose) },
                        "筛选全部资源" to { browser.filterResources(resources, ::selectResource) }
                    ) + target.sources.map { source ->
                        listOf(source.name, source.format).filter { it.isNotBlank() }.joinToString("  ·  ") to { choose(PlaybackChoice(source.id)) }
                    }
                    SelectionDialog(dialog, versions, target.sources.indexOfFirst { it.id == sourceId }.let { if (it < 0) 0 else it + 3 }) { dialog = "" }
                }
            }
        }
    }
}

@Composable
private fun VersionStrip(
    account: String,
    sources: List<DetailSource>,
    selectedId: String?,
    modifier: Modifier,
    onSelect: (DetailSource) -> Unit
) {
    Column(modifier.padding(top = 20.dp)) {
        RailTitle("资源与版本")
        LazyRow(
            contentPadding = PaddingValues(horizontal = gutter, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            itemsIndexed(sources, key = { _, row -> "${row.account}:${row.video.id}:${row.version.id}" }) { _, row ->
                val source = row.version
                val best = source.bitrate > 0 && source.bitrate == sources.maxOf { it.version.bitrate }
                val serverName = row.server + if (best) " · 最高码率" else ""
                var focused by remember { mutableStateOf(false) }
                val active = row.account == account && (source.id == selectedId || selectedId == null && sources.size == 1)
                val scale by animateFloatAsState(if (focused) TvDesign.FOCUS_SCALE_BUTTON else 1f, tween(TvDesign.ANIM_FOCUS_MS), label = "ver-scale")
                val bg = when {
                    focused -> TvColors.FocusSurface
                    active -> TvColors.SurfaceSelected
                    else -> TvColors.SurfaceGlass
                }
                val fg = if (focused) TvColors.OnFocus else TvColors.Text
                val sub = if (focused) TvColors.OnFocus.copy(alpha = 0.72f) else TvColors.TextSecondary
                val border = when {
                    focused -> TvColors.OutlineFocused
                    active -> Color.White.copy(alpha = 0.55f)
                    else -> TvColors.OutlineSubtle
                }
                Column(
                    Modifier
                        .widthIn(min = 210.dp, max = 300.dp)
                        .scale(scale)
                        .onFocusChanged { focused = it.isFocused }
                        .clip(TvShapes.Md)
                        .background(bg)
                        .border(if (focused || active) 1.5.dp else 0.75.dp, border, TvShapes.Md)
                        .clickable { onSelect(row) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(serverName, color = fg, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (active) {
                            Text(
                                "当前",
                                Modifier
                                    .clip(TvShapes.Xs)
                                    .background(if (focused) TvColors.OnFocus else Color.White)
                                    .padding(horizontal = 5.dp, vertical = 1.dp),
                                color = if (focused) Color.White else TvColors.OnFocus,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    if (source.format.isNotBlank()) {
                        Text(row.summary, color = fg.copy(alpha = 0.9f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(source.name, color = sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun RailTitle(label: String) {
    TvSectionHeader(label, Modifier.padding(start = gutter, end = gutter, top = 22.dp, bottom = 4.dp))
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
                val scale by animateFloatAsState(if (focused) TvDesign.FOCUS_SCALE_CARD else 1f, tween(TvDesign.ANIM_FOCUS_MS), label = "credit-scale")
                val border by animateColorAsState(if (focused) TvColors.OutlineFocused else Color.Transparent, tween(TvDesign.ANIM_FOCUS_MS), label = "credit-border")
                Column(Modifier.width(88.dp).scale(scale).then(if (start == i) Modifier.focusRequester(first) else Modifier)
                    .onFocusChanged {
                        focused = it.isFocused
                        if (focused) index = i
                    }.clickable { select(person) }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(72.dp).border(if (focused) 2.dp else 0.dp, border, CircleShape)
                        .padding(if (focused) 3.dp else 0.dp).clip(CircleShape).background(TvColors.SurfaceRaised), contentAlignment = Alignment.Center) {
                        Text(person.name.take(1), fontSize = 22.sp, color = secondary)
                        if (person.photo != null) AsyncImage(person.photo, null, loader, Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop)
                    }
                    Text(person.name, Modifier.padding(top = 6.dp), color = if (focused) TvColors.Text else TvColors.TextSecondary,
                        fontSize = 12.sp, fontWeight = if (focused) FontWeight.Bold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(person.role, color = TvColors.TextMuted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    LaunchedEffect(Unit) { if (restore) runCatching { first.requestFocus() } }
}

@Composable
private fun Similar(library: Library, id: String, loader: ImageLoader, browser: Browser, modifier: Modifier, restore: Boolean) {
    var retry by remember { mutableIntStateOf(0) }
    var selected by rememberSaveable { mutableStateOf("") }
    val result by produceState<Result<Page>?>(null, library, id, retry) {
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
                        }.cardMenu({ browser.select(video) }) { browser.showPosterActions(library, video) })
                }
            }
        } else if (page.isFailure || restore) {
            val reason = page.exceptionOrNull()?.let(::failureMessage) ?: "暂无内容"
            Action("相似推荐 · $reason · 重试", Modifier.padding(start = gutter, top = 22.dp).focusRequester(first)) { retry++ }
        }
    }
    LaunchedEffect(Unit) { if (restore) first.requestFocus() }
}

/** SenPlayer 风格横向磨砂参数卡片：聚焦时反转为纯白卡片黑字，点击可查看完整信息。 */
@Composable
private fun MediaInformation(item: Video, version: Version?, browser: Browser, modifier: Modifier, restore: Boolean) {
    val first = remember { FocusRequester() }
    val lines = item.mediaInformation(version)
    val cards = remember(lines) {
        val videoLines = lines.filter { it.contains("视频") || it.contains("分辨率") || it.contains("帧率") || it.contains("HDR") || it.contains("DV") || it.contains("编码") || it.contains("位深") || it.contains("HEVC") || it.contains("H264") || it.contains("AV1") }
        val audioLines = lines.filter { it.contains("音") || it.contains("声道") || it.contains("采样") || it.contains("AAC") || it.contains("DTS") || it.contains("Atmos") || it.contains("TrueHD") || it.contains("EAC3") || it.contains("FLAC") }
        val otherLines = lines.filterNot { it in videoLines || it in audioLines }
        listOfNotNull(
            videoLines.takeIf { it.isNotEmpty() }?.let { "视频" to it },
            audioLines.takeIf { it.isNotEmpty() }?.let { "音频" to it },
            otherLines.takeIf { it.isNotEmpty() }?.let { "文件与信息" to it }
        ).ifEmpty { listOf("媒体信息" to lines.ifEmpty { listOf("暂无详细信息") }) }
    }
    Column(modifier.padding(top = 18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        RailTitle("媒体信息")
        LazyRow(
            contentPadding = PaddingValues(horizontal = gutter, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            itemsIndexed(cards) { index, (cardTitle, entries) ->
                var focused by remember { mutableStateOf(false) }
                val scale by animateFloatAsState(if (focused) TvDesign.FOCUS_SCALE_BUTTON else 1f, tween(TvDesign.ANIM_FOCUS_MS), label = "info-scale")
                val bg by animateColorAsState(if (focused) Color(0xFFF4F4F6) else TvColors.SurfaceGlass, tween(TvDesign.ANIM_FOCUS_MS), label = "info-bg")
                val titleColor = if (focused) Color(0xFF101012) else TvColors.Text
                val lineColor = if (focused) Color(0xFF3A3A40) else TvColors.TextSecondary
                val border = if (focused) Color.White else TvColors.OutlineSubtle
                Column(
                    Modifier
                        .width(268.dp)
                        .heightIn(min = 112.dp)
                        .scale(scale)
                        .then(if (index == 0) Modifier.focusRequester(first) else Modifier)
                        .onFocusChanged { focused = it.isFocused }
                        .clip(TvShapes.Lg)
                        .background(bg)
                        .border(if (focused) 1.5.dp else 0.75.dp, border, TvShapes.Lg)
                        .clickable { browser.information(item.title, lines.joinToString("\n")) }
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(cardTitle, color = titleColor, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.fillMaxWidth().height(1.dp).background(if (focused) Color(0x1A000000) else TvColors.OutlineSubtle))
                    entries.take(5).forEach { line ->
                        Text(line, fontSize = 11.sp, lineHeight = 16.sp, color = lineColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    LaunchedEffect(Unit) { if (restore) runCatching { first.requestFocus() } }
}
