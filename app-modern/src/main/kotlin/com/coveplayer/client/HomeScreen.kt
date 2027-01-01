package com.coveplayer.client

import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.widget.TextClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.coveplayer.core.Folder
import com.coveplayer.core.Query
import com.coveplayer.core.Video
import com.coveplayer.tv.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private val base = TvColors.Background
private val pill = TvShapes.Pill
private val tile = TvShapes.Md

internal class TabNavigation {
    var pending: String? = null
    fun consume(section: String): Boolean {
        val match = section == pending
        pending = null
        return match
    }
}

internal val LocalTabNavigation = staticCompositionLocalOf<TabNavigation> { error("Missing navigation") }

internal class HomeState {
    var section = Section.Feature.name
    var vertical = 0
    var order = emptyList<String>()
    var navigation by mutableStateOf<String?>(null)
    val indices = mutableMapOf<String, Int>()
    var infoFocused by mutableStateOf(false)
    var featureId: String? = null
    var artwork: String? = null
    var folders by mutableStateOf(emptyList<Folder>())
    val rows = mutableStateMapOf<Section, List<Video>>()
    val folderRows = mutableStateMapOf<String, List<Video>>()
    val selected = mutableMapOf<String, String>()
    val scroll = mutableMapOf<String, Pair<Int, Int>>()
}

private data class HomeShelf(val key: String, val title: String, val height: Int, val wide: Boolean,
                             val section: Section? = null, val folder: Folder? = null)

@Composable
internal fun HomeScreen(library: Library, browser: Browser, loader: ImageLoader, state: HomeState, reduced: Boolean) {
    var folderError by remember(library) { mutableStateOf("") }
    val loaded = remember(library) { mutableStateMapOf<String, Boolean>() }
    val features by key(library) { produceState<List<Video>>(emptyList()) {
        try {
            value = withContext(Dispatchers.IO) { browser.carousel(library) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            folderError = "轮播 · " + failureMessage(error)
        } finally {
            loaded[Section.Feature.name] = true
        }
    } }
    var posterMenu by remember(library) { mutableStateOf<Video?>(null) }
    posterMenu?.let { video ->
        TvSelectionDialog(video.title, browser.posterActions(library, video), selected = -1) { posterMenu = null }
    }
    val actions = remember(library) { browser.actions(library) }
    val rows = remember(library) { browser.homeRows }
    val order = remember(library) { rows.order.filter(rows::visible) }
    val parallel = remember { Semaphore(if (reduced) 2 else 3) }
    val needFolders = Section.Libraries in order || Section.LibraryShelves in order
    if (needFolders) {
        LaunchedEffect(library, "folders") {
            try {
                parallel.withPermit {
                    suspend fun load(read: MediaCache.Read) {
                        state.folders = withContext(Dispatchers.IO) { read.folders().distinctBy { it.id } }
                    }
                    val cached = library.cache.Read(allowStale = true)
                    load(cached)
                    if (cached.stale) load(library.cache.Read())
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                folderError = "我的媒体库 · ${failureMessage(error)}"
            } finally {
                loaded[Section.Libraries.name] = true
            }
        }
    }
    val mediaFolders = remember(state.folders) {
        state.folders.filter { folderItemTypes(it.collectionType) != null }
    }
    val showFolderShelves = Section.LibraryShelves in order
    val libraryCounts by produceState<Map<String, Int>>(emptyMap(), library.server) {
        value = withContext(Dispatchers.IO) { library.server.libraryCounts() }
    }
    val previous = remember { state.order }
    val savedKey = remember { state.section }
    val savedOffset = remember { state.vertical }
    val folderIndex = mediaFolders.indexOfFirst { "folder:${it.id}" == savedKey }
    val rowIndex = order.indexOfFirst { it.name == savedKey || it == Section.LibraryShelves && savedKey.startsWith("folder:") }
    var requested by remember { mutableIntStateOf(maxOf(4, rowIndex + 2)) }
    var folderLimit by remember { mutableIntStateOf(4) }
    val folderRequested = maxOf(folderLimit, folderIndex + 2)
    for (section in order.take(requested)) {
        if (section == Section.Resume || section == Section.Libraries || section == Section.LibraryShelves) continue
        LaunchedEffect(library, section) {
            try {
                parallel.withPermit {
                    suspend fun load(read: MediaCache.Read) {
                        state.rows[section] = withContext(Dispatchers.IO) { rows.load(section, library, read) }
                    }
                    val cached = library.cache.Read(allowStale = true)
                    load(cached)
                    if (cached.stale) load(library.cache.Read())
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                folderError = "${section.title} · ${failureMessage(error)}"
            } finally {
                loaded[section.name] = true
            }
        }
    }
    if (showFolderShelves) {
        for (folder in mediaFolders.take(folderRequested)) {
            LaunchedEffect(library, folder.id) {
                try {
                    parallel.withPermit {
                        suspend fun load(read: MediaCache.Read) {
                            state.folderRows[folder.id] = withContext(Dispatchers.IO) { rows.loadFolder(folder, library, read) }
                        }
                        val cached = library.cache.Read(allowStale = true)
                        load(cached)
                        if (cached.stale) load(library.cache.Read())
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    folderError = "${folder.name} · ${failureMessage(error)}"
                } finally {
                    loaded["folder:${folder.id}"] = true
                }
            }
        }
    }
    var combined by remember(library) { mutableStateOf<List<AggregateCard>?>(null) }
    if (browser.aggregateResume && Section.Resume in order) {
        LaunchedEffect(library) {
            try {
                val (cards, failures) = withContext(Dispatchers.IO) { browser.aggregatePage(library, Query("继续观看", resume = true)) }
                combined = cards.filter { it.video != null }.take(24)
                if (failures.isNotEmpty()) folderError = failures.joinToString(" · ")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { folderError = failureMessage(error) }
            finally { loaded[Section.Resume.name] = true }
        }
    }
    val context = LocalContext.current
    val remoteLoaders = remember(combined) {
        combined.orEmpty().mapNotNull { it.server }.distinct().filterNot { it === library.server }.associateWith { server ->
            ImageLoader.Builder(context).okHttpClient(server.origin.resourceClient(server.headers)).diskCache(null).build()
        }
    }
    androidx.compose.runtime.DisposableEffect(remoteLoaders) { onDispose { remoteLoaders.values.forEach { it.shutdown() } } }
    fun videos(section: Section) = if (section == Section.Resume) combined?.mapNotNull { it.video } ?: library.resume else state.rows[section].orEmpty()
    val shelves = buildList {
        for (section in order) {
            when (section) {
                Section.Libraries -> add(HomeShelf(section.name, "我的媒体库", section.height, false, section = section))
                Section.LibraryShelves -> {
                    for (folder in mediaFolders) {
                        if (state.folderRows[folder.id].orEmpty().isNotEmpty()) {
                            add(HomeShelf("folder:${folder.id}", folder.name, 292, false, folder = folder))
                        }
                    }
                }
                else -> if (videos(section).isNotEmpty()) {
                    add(HomeShelf(section.name, section.title, section.height, section.wide, section = section))
                }
            }
        }
        add(HomeShelf(Section.More.name, "更多", Section.More.height, false, section = Section.More))
    }
    val navKey = Section.Navigation.name
    val featureKey = Section.Feature.name
    val sections = buildList {
        add(navKey)
        if (features.isNotEmpty()) add(featureKey)
        addAll(shelves.map { it.key })
    }
    val targets = remember { mutableMapOf<String, FocusRequester>() }
    fun targetOf(key: String) = targets.getOrPut(key) { FocusRequester() }
    var active by remember { mutableStateOf(savedKey) }
    var restoring by remember { mutableStateOf(true) }
    val verticalScroll = rememberScrollState(savedOffset)
    DisposableEffect(verticalScroll) { onDispose { state.vertical = verticalScroll.value } }
    val scope = rememberCoroutineScope()
    fun focus(key: String) {
        restoring = false
        active = key
        state.order = sections
        state.section = key
        if (key != featureKey) state.infoFocused = false
        if (key != navKey) state.navigation = null
        if (key == Section.More.name) {
            requested = minOf(order.size, requested + 4)
            folderLimit = maxOf(folderRequested, minOf(mediaFolders.size, folderRequested + 4))
        } else if (key.startsWith("folder:")) {
            val id = key.removePrefix("folder:")
            val index = mediaFolders.indexOfFirst { it.id == id }
            if (index >= 0) folderLimit = maxOf(folderRequested, index + 4)
        } else if (key != navKey) {
            val index = order.indexOfFirst { it.name == key }
            if (index >= 0) requested = maxOf(requested, index + 4)
        }
    }
    fun pending(key: String): Boolean = when {
        loaded[key] == true -> false
        key == featureKey -> true
        key.startsWith("folder:") -> showFolderShelves && (loaded[Section.Libraries.name] != true ||
            mediaFolders.take(folderRequested).any { "folder:${it.id}" == key })
        key == Section.Resume.name -> browser.aggregateResume && Section.Resume in order
        else -> order.take(requested).any { it.name == key }
    }
    val waiting = pending(active) && (active !in sections || restoring &&
        active in listOf(Section.Libraries.name, Section.Resume.name))
    LaunchedEffect(sections, waiting, active) {
        if (waiting || !restoring && active in sections) return@LaunchedEffect
        val old = if (restoring) previous else state.order
        val index = old.indexOf(active)
        val destination = if (active in sections) active else old.withIndex()
            .filter { it.value in sections && it.value != navKey && it.value != Section.More.name }
            .minByOrNull { kotlin.math.abs(it.index - index) }?.value
            ?: sections.firstOrNull { it != navKey && it != Section.More.name } ?: navKey
        val focusBeforeLayout = active
        withFrameNanos { }
        if (active != focusBeforeLayout || !restoring && active in sections) return@LaunchedEffect
        if (destination == savedKey && previous == sections) verticalScroll.scrollTo(savedOffset)
        if (active == focusBeforeLayout) targetOf(destination).requestFocus()
    }
    // 前一批全为空时继续按批加载，避免遥控器只能落在“更多”。
    LaunchedEffect(requested, folderRequested, loaded.size, sections) {
        if (order.take(requested).none { pending(it.name) && it != Section.LibraryShelves } &&
            shelves.none { it.section != Section.More && it.section != Section.Libraries } && requested < order.size) requested += 4
        if (showFolderShelves && folderRequested < mediaFolders.size &&
            mediaFolders.take(folderRequested).all { loaded["folder:${it.id}"] == true } &&
            shelves.none { it.folder != null }) folderLimit += 4
    }
    BackHandler(active != navKey || verticalScroll.value > 0) {
        restoring = false
        if (!browser.cancelLoading()) {
            scope.launch {
                if (reduced) verticalScroll.scrollTo(0) else verticalScroll.animateScrollTo(0)
            }
            runCatching { targetOf(navKey).requestFocus() }
        }
    }
    LaunchedEffect(folderError) {
        if (folderError.isNotEmpty()) {
            delay(5000)
            folderError = ""
        }
    }
    var targetTint by remember { mutableStateOf(base) }
    val tint by animateColorAsState(targetTint, tween(TvDesign.ANIM_BACKDROP_MS), label = "hero-tint")
    var lastVerticalKeyAt by remember { mutableLongStateOf(0L) }
    BoxWithConstraints(Modifier.fillMaxSize().background(TvColors.Background).onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        restoring = false
        val now = event.nativeKeyEvent.eventTime
        val step = when (event.key) {
            Key.DirectionUp -> -1
            Key.DirectionDown -> 1
            else -> return@onPreviewKeyEvent false
        }
        if (event.nativeKeyEvent.repeatCount > 0 && now - lastVerticalKeyAt < 100L) return@onPreviewKeyEvent true
        lastVerticalKeyAt = now
        sections.getOrNull(sections.indexOf(active) + step)?.let { runCatching { targetOf(it).requestFocus() } }
        true
    }) {
        // 以 960 × 540 为布局基准，兼容 720p / 1080p / 4K 电视。
        val scale = minOf(constraints.maxWidth / 960f, constraints.maxHeight / 540f).coerceAtLeast(0.5f)
        val density = Density(scale, LocalDensity.current.fontScale)
        val screen = with(density) { constraints.maxHeight.toDp() }
        CompositionLocalProvider(LocalDensity provides density) {
            val heroHeight = if (features.isEmpty()) 80.dp else screen * 0.85f
            val browsing = active != navKey && active != featureKey ||
                verticalScroll.value > with(density) { (heroHeight * 0.45f).roundToPx() }
            val before = shelves.takeWhile { it.key != active }.sumOf { it.height }.dp
            val end = shelves.sumOf { it.height }.dp + 36.dp
            val shelfIsResume = active == Section.Resume.name
            val targetOffsetDp = if (active != navKey && active != featureKey) {
                if (before == 0.dp && shelfIsResume) screen * 0.25f
                else heroHeight - 25.dp + minOf(before, (end - screen + 25.dp).coerceAtLeast(0.dp))
            } else 0.dp
            val targetOffsetPx = with(density) { targetOffsetDp.roundToPx() }
            LaunchedEffect(active, targetOffsetPx, restoring) {
                if (restoring || active !in sections) return@LaunchedEffect
                if (active == savedKey && previous == sections && verticalScroll.value == savedOffset) return@LaunchedEffect
                if (reduced) verticalScroll.scrollTo(targetOffsetPx) else verticalScroll.animateScrollTo(targetOffsetPx)
            }
            val backdrop = if (browsing) {
                Brush.radialGradient(
                    colorStops = arrayOf(
                        0f to lerp(TvColors.Background, tint, 0.14f),
                        0.65f to lerp(TvColors.Background, tint, 0.05f),
                        1f to TvColors.Background
                    ),
                    center = androidx.compose.ui.geometry.Offset(constraints.maxWidth * 0.65f, constraints.maxHeight * 0.48f),
                    radius = maxOf(constraints.maxWidth, constraints.maxHeight) * 1.2f
                )
            } else {
                Brush.verticalGradient(listOf(TvColors.Background, TvColors.Background))
            }
            Box(Modifier.fillMaxSize().background(backdrop)) {
                Column(Modifier.fillMaxSize().verticalScroll(verticalScroll).padding(bottom = 28.dp)) {
                    Box(Modifier.fillMaxWidth().height(heroHeight)) {
                        if (features.isNotEmpty()) {
                            Feature(library, browser, features, state, loader, reduced, active, targetOf(featureKey),
                                { focus(featureKey) }) { targetTint = it }
                        }
                        HomeNavigation(library, loader, browser, targetOf(navKey), state) { focus(navKey) }
                    }
                    val onPosterAmbient: ((Color) -> Unit)? = if (reduced) null else { c -> targetTint = c }
                    for (shelf in shelves) {
                        key(shelf.key) {
                            val target = targetOf(shelf.key)
                            val onFocus = { focus(shelf.key) }
                            val folder = shelf.folder
                            when {
                                folder != null -> {
                                    val cards = state.folderRows[folder.id].orEmpty()
                                    val showSeeAll = cards.size >= 3
                                    val ids = cards.map { it.id } + if (showSeeAll) listOf("__see_all__") else emptyList()
                                    val openAll = { browser.openFolder(folder.id, folder.name, folder.collectionType) }
                                    Shelf(shelf.title, shelf.key, shelf.height, state, target, ids, onFocus,
                                        { index -> if (index < cards.size) browser.select(cards[index]) else openAll() },
                                        longClick = { index -> posterMenu = cards.getOrNull(index) },
                                        onTitleClick = openAll) { index, focused, modifier ->
                                        if (index < cards.size) {
                                            HomePoster(cards[index], loader, shelf.wide, focused, modifier, onPosterAmbient)
                                        } else {
                                            SeeAllCard(shelf.wide, focused, modifier)
                                        }
                                    }
                                }
                                shelf.section == Section.Libraries -> {
                                    val folders = state.folders
                                    val ids = folders.map { it.id }.ifEmpty { listOf("__open_libraries__") }
                                    Shelf("我的媒体库", shelf.key, shelf.height, state, target, ids, onFocus,
                                        { index ->
                                            if (folders.isEmpty()) browser.openLibraries()
                                            else browser.openFolder(folders[index].id, folders[index].name, folders[index].collectionType)
                                        },
                                        onTitleClick = browser::openLibraries) { index, focused, modifier ->
                                        if (folders.isEmpty()) {
                                            Shortcut("打开媒体库", focused, modifier, true)
                                        } else {
                                            val f = folders[index]
                                            val fallback = state.folderRows[f.id]?.firstOrNull()?.let { it.background ?: it.poster }
                                            LibraryCoverCard(f, fallback, loader, focused, modifier)
                                        }
                                    }
                                }
                                shelf.section == Section.More -> Shelf("更多", shelf.key, shelf.height, state, target,
                                    actions.map { it.first }, onFocus, { actions[it].second() }) { index, focused, modifier ->
                                    Shortcut(actions[index].first, focused, modifier, false)
                                }
                                shelf.section != null -> {
                                    val sec = shelf.section
                                    val cards = videos(sec)
                                    val allQuery = when (sec) {
                                        Section.Resume -> Query("继续观看", resume = true)
                                        Section.Favorites -> Query("我的收藏", favorites = true)
                                        Section.Movies -> Query("电影", type = "Movie")
                                        Section.Series -> Query("剧集", type = "Series")
                                        Section.Episodes -> Query("最新单集", type = "Episode")
                                        Section.Playlists -> Query("播放列表", type = "Playlist")
                                        Section.Collections -> Query("合集", type = "BoxSet")
                                        else -> null
                                    }
                                    val merged = combined.takeIf { sec == Section.Resume }
                                    val showSeeAll = allQuery != null && if (sec == Section.Resume) cards.isNotEmpty() else cards.size >= 3
                                    val ids = cards.mapIndexed { index, v -> merged?.get(index)?.server?.account?.deviceId?.let { "$it:${v.id}" } ?: v.id } + if (showSeeAll) listOf("__see_all__") else emptyList()
                                    val across = sec == Section.Resume || sec == Section.Favorites
                                    val openAll = allQuery?.let { q -> { if (merged != null) browser.aggregate(q) else browser.browseSection(q) } }
                                    Shelf(if (merged == null) shelf.title else "继续观看 · 全部服务器", shelf.key, shelf.height, state, target, ids, onFocus,
                                        { index -> when {
                                            index >= cards.size -> openAll?.invoke()
                                            merged != null -> merged[index].open()
                                            else -> browser.openPoster(library, cards[index], sec == Section.Resume)
                                        } },
                                        longClick = { index ->
                                            val hit = merged?.getOrNull(index)
                                            if (hit != null && hit.server !== library.server) browser.aggregate(Query("继续观看", resume = true))
                                            else posterMenu = cards.getOrNull(index)
                                        },
                                        onTitleClick = if (across && allQuery != null) ({ browser.aggregate(allQuery) }) else openAll) { index, focused, modifier ->
                                        if (index < cards.size) {
                                            val hit = merged?.get(index)
                                            val video = if (hit == null) cards[index] else cards[index].copy(title = "${hit.label.substringBefore(" · ")} · ${cards[index].title}")
                                            HomePoster(video, remoteLoaders[hit?.server] ?: loader, shelf.wide, focused, modifier, onPosterAmbient)
                                        } else {
                                            SeeAllCard(shelf.wide, focused, modifier)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val statsText = remember(libraryCounts) {
                        listOfNotNull(
                            libraryCounts["movies"]?.let { "电影 $it" },
                            libraryCounts["series"]?.let { "剧集 $it" },
                            libraryCounts["episodes"]?.let { "单集 $it" }
                        ).joinToString("   ·   ")
                    }
                    if (statsText.isNotEmpty()) {
                        Box(
                            Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(statsText, color = TvColors.TextMuted, fontSize = 12.sp)
                        }
                    }
                }
                if (folderError.isNotBlank()) Text(
                    folderError,
                    color = TvColors.Text,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 16.dp)
                        .background(TvColors.OverlayElevated, pill)
                        .border(1.dp, TvColors.Outline, pill)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }
    }
}

@Composable
internal fun HomeNavigation(library: Library, loader: ImageLoader, browser: Browser,
                           target: FocusRequester, home: HomeState? = null, focus: () -> Unit) {
    val clockSize = with(LocalDensity.current) { 13.sp.toPx() }
    val server = library.server
    val account = server.account
    val serverName by produceState(account.displayName, server) {
        val resolved = withContext(Dispatchers.IO) { server.homeName }
        value = resolved
        if (resolved.isNotBlank() && resolved != account.serverName) {
            withContext(Dispatchers.IO) { browser.cacheServerName(account.deviceId, resolved) }
        }
    }
    val avatar by produceState<String?>(null, server) {
        value = withContext(Dispatchers.IO) { server.homeAvatar }
    }
    val icon = painterResource(if (account.jellyfin) R.drawable.jellyfin else R.drawable.emby)
    val nav = remember(library) {
        browser.navigation().toMap() + ("媒体库" to {
            if (!library.query.mediaWall) browser.browseSection(Query("媒体库", type = "Movie,Series", mediaWall = true))
        })
    }
    val icons = remember { linkedMapOf("首页" to R.drawable.nav_home, "媒体库" to R.drawable.nav_library,
        "收藏" to R.drawable.nav_favorite, "搜索" to R.drawable.nav_search, "设置" to R.drawable.nav_settings) }
    val entry = home?.navigation ?: library.section
    val tabs = LocalTabNavigation.current
    var restoringTab by remember(library) { mutableStateOf(home?.navigation) }
    var pending by remember(library) { mutableStateOf<String?>(null) }
    fun select(label: String) {
        pending = null
        tabs.pending = label.takeUnless { it == "搜索" }
        nav.getValue(label)()
    }
    LaunchedEffect(pending) {
        val label = pending ?: return@LaunchedEffect
        delay(150)
        if (pending == label) select(label)
    }
    Box(Modifier.fillMaxWidth().padding(horizontal = TvDesign.SAFE_H.dp, vertical = 18.dp)) {
        var accountFocus by remember { mutableStateOf(false) }
        var serverMenuOpen by remember { mutableStateOf(false) }
        val accountScale by animateFloatAsState(if (accountFocus || serverMenuOpen) TvDesign.FOCUS_SCALE_BUTTON else 1f, tween(TvDesign.ANIM_FOCUS_MS), label = "nav-acct-scale")
        Box(Modifier.align(Alignment.CenterStart)) {
            Row(
                Modifier
                    .widthIn(max = 184.dp)
                    .scale(accountScale)
                    .then(if (entry == "account") Modifier.focusRequester(target) else Modifier)
                    .onFocusChanged {
                        accountFocus = it.isFocused
                        if (it.isFocused) { home?.navigation = "account"; focus() }
                    }
                    .clip(pill)
                    .background(if (accountFocus || serverMenuOpen) TvColors.FocusSurface else TvColors.Overlay.copy(alpha = 0.72f))
                    .border(if (accountFocus || serverMenuOpen) 1.5.dp else 0.75.dp, if (accountFocus || serverMenuOpen) TvColors.OutlineFocused else TvColors.OutlineSubtle, pill)
                    .clickable { serverMenuOpen = !serverMenuOpen }
                    .padding(start = 5.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AsyncImage(avatar, "切换服务器", loader, Modifier.size(24.dp).clip(RoundedCornerShape(8.dp)),
                    placeholder = icon, fallback = icon, error = icon, contentScale = ContentScale.Crop)
                Text(serverName, color = if (accountFocus || serverMenuOpen) TvColors.OnFocus else TvColors.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).padding(start = 8.dp))
                TvIcon(R.drawable.ui_down, if (accountFocus || serverMenuOpen) TvColors.OnFocus else TvColors.Text,
                    Modifier.padding(start = 5.dp).size(13.dp))
            }
            if (serverMenuOpen) {
                val cards = remember(serverMenuOpen, library.server) { browser.resourceCards() }
                val firstItem = remember { FocusRequester() }
                val activeIndex = cards.indexOfFirst { it.active }.coerceAtLeast(0)
                Dialog(onDismissRequest = { serverMenuOpen = false },
                    properties = DialogProperties(usePlatformDefaultWidth = false)) {
                    TvViewport(backdrop = Brush.verticalGradient(listOf(Color(0xFF232536), TvColors.Background))) {
                        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center) {
                            Text("选择媒体源", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = TvColors.Text)
                            LazyRow(Modifier.fillMaxWidth(), state = rememberLazyListState(activeIndex),
                                horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
                                contentPadding = PaddingValues(horizontal = 42.dp, vertical = 34.dp)) {
                                itemsIndexed(cards, key = { _, card -> card.id }) { idx, card ->
                                    var focused by remember { mutableStateOf(false) }
                                    val tint = if (card.jellyfin) Color(0xFF8573DF) else Color(0xFF348975)
                                    Column(Modifier.width(142.dp)
                                        .then(if (idx == activeIndex) Modifier.focusRequester(firstItem) else Modifier)
                                        .onFocusChanged { focused = it.isFocused }
                                        .clickable(interactionSource = null, indication = null) {
                                            serverMenuOpen = false
                                            if (!card.active) browser.selectResourceFromUi(card.id)
                                        }, horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                        Box(Modifier.size(92.dp).scale(if (focused) 1.08f else 1f)
                                            .border(2.dp, if (focused) Color.White else Color.Transparent, pill)
                                            .padding(5.dp).background(Brush.linearGradient(listOf(tint, tint.copy(alpha = 0.34f))), pill),
                                            contentAlignment = Alignment.Center) {
                                            Image(painterResource(if (card.jellyfin) R.drawable.jellyfin else R.drawable.emby),
                                                null, Modifier.size(46.dp))
                                        }
                                        Text(card.title, color = TvColors.Text, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(if (card.active) "当前使用" else if (card.jellyfin) "Jellyfin" else "Emby", color = TvColors.TextSecondary,
                                            fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                TvButton("管理资源", if (cards.isEmpty()) Modifier.focusRequester(firstItem) else Modifier) {
                                    serverMenuOpen = false
                                    if (!library.query.resources) browser.openResources()
                                }
                                TvButton("切换线路") { serverMenuOpen = false; browser.openRoutes() }
                                TvButton("返回") { serverMenuOpen = false }
                            }
                        }
                        LaunchedEffect(Unit) { withFrameNanos { }; firstItem.requestFocus() }
                    }
                }
            }
        }
        Row(
            Modifier
                .align(Alignment.Center)
                .background(TvColors.Overlay.copy(alpha = 0.84f), pill)
                .border(0.75.dp, TvColors.OutlineSubtle, pill)
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            icons.forEach { (label, icon) ->
                val selected = label == library.section || (label == "媒体库" && library.query.folderPicker)
                var focused by remember { mutableStateOf(false) }
                val color = when {
                    focused -> TvColors.OnFocus
                    selected -> TvColors.Text
                    else -> TvColors.TextSecondary
                }
                val fill = when {
                    focused -> TvColors.FocusSurface
                    selected -> TvColors.SurfaceSelected
                    else -> Color.Transparent
                }
                Row(
                    Modifier
                        .height(27.dp)
                        .then(if (label == entry || home == null && selected) Modifier.focusRequester(target) else Modifier)
                        .onFocusChanged {
                            focused = it.isFocused
                            if (focused) {
                                val restored = restoringTab == label
                                restoringTab = null
                                home?.navigation = label
                                focus()
                                pending = label.takeUnless { selected || restored || it == "搜索" }
                            } else if (pending == label) {
                                pending = null
                            }
                        }
                        .clip(pill)
                        .background(fill)
                        .clickable { select(label) }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Image(painterResource(icon), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(color))
                    Text(label, Modifier.padding(start = 6.dp), color = color, fontSize = 12.sp,
                        fontWeight = if (focused || selected) FontWeight.Bold else FontWeight.Medium)
                }
            }
        }
        AndroidView(factory = { context ->
            TextClock(context).apply {
                format12Hour = "HH:mm"
                format24Hour = "HH:mm"
                setTextColor(android.graphics.Color.WHITE)
            }
        }, modifier = Modifier.align(Alignment.CenterEnd), update = {
            it.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, clockSize)
        })
    }
}

@Composable
private fun Feature(library: Library, browser: Browser, videos: List<Video>, state: HomeState, loader: ImageLoader, reduced: Boolean,
                    active: String, target: FocusRequester, focus: () -> Unit,
                    setTint: (Color) -> Unit) {
    var index by remember { mutableIntStateOf(videos.indexOfFirst { it.id == state.featureId }.coerceAtLeast(0)) }
    val video = videos[index]
    var infoHasFocus by remember { mutableStateOf(false) }
    val details = remember { FocusRequester() }
    val playButton = remember { FocusRequester() }
    val resume = library.resume.firstOrNull { it.id == video.id || video.series && it.seriesId == video.id }
    val playable = resume ?: video
    fun change(step: Int) {
        state.infoFocused = false
        index = (index + step + videos.size) % videos.size
        playButton.requestFocus()
    }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(active, index, windowFocused, videos.size) {
        state.featureId = video.id
        if (windowFocused && active == Section.Navigation.name && videos.size > 1) {
            delay(8000)
            index = (index + 1) % videos.size
        }
    }
    Box(Modifier.fillMaxSize()
        .pointerInput(videos.size) {
            if (videos.size <= 1) return@pointerInput
            var dragTotal = 0f
            detectHorizontalDragGestures(
                onDragStart = { dragTotal = 0f },
                onHorizontalDrag = { _, dragAmount -> dragTotal += dragAmount },
                onDragEnd = {
                    if (kotlin.math.abs(dragTotal) > 60f) {
                        change(if (dragTotal < 0f) 1 else -1)
                    }
                }
            )
        }.background(base)) {
        key(video.id) {
            val context = LocalContext.current
            var loaded by remember { mutableStateOf(false) }
            var failed by remember { mutableStateOf(false) }
            var showPoster by remember { mutableStateOf(video.background == null) }
            LaunchedEffect(video.id, loaded, failed) {
                if (!loaded) {
                    if (!failed && video.background != null) delay(260)
                    showPoster = true
                    setTint(base)
                }
            }
            if (!loaded && showPoster && video.poster.isNotBlank()) {
                AsyncImage(video.poster, null, loader, Modifier.align(Alignment.CenterEnd)
                    .padding(end = 72.dp, top = 50.dp).fillMaxHeight(0.78f).width(280.dp),
                    contentScale = ContentScale.Fit)
            }
            if (video.background != null) {
                val request = remember { ImageRequest.Builder(context).data(video.background)
                    .size(if (reduced) 854 else 1280, if (reduced) 480 else 720).allowHardware(false).build() }
                AsyncImage(request, null, loader, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                    onError = { failed = true }, onSuccess = { result ->
                        loaded = true
                        state.artwork = video.background
                        val bitmap = (result.result.drawable as? BitmapDrawable)?.bitmap
                        if (bitmap != null && !reduced) {
                            var sample = Color(bitmap.getPixel(0, 0))
                            for (i in 1..8) {
                                val pixel = bitmap.getPixel(bitmap.width * i / 9, bitmap.height * 3 / 4)
                                sample = lerp(sample, Color(pixel), 1f / (i + 1))
                            }
                            setTint(lerp(base, sample, 0.16f))
                        }
                    })
            }
            Spacer(
                Modifier.fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            0f to TvColors.Background.copy(alpha = 0.97f),
                            0.24f to TvColors.Background.copy(alpha = 0.78f),
                            0.52f to TvColors.Background.copy(alpha = 0.33f),
                            0.81f to Color.Transparent
                        )
                    )
                    .background(
                        Brush.verticalGradient(
                            0f to TvColors.Background.copy(alpha = 0.52f),
                            0.22f to Color.Transparent,
                            0.48f to Color.Transparent,
                            0.70f to TvColors.Background.copy(alpha = 0.27f),
                            1f to TvColors.Background
                        )
                    )
            )
        }
        Column(Modifier.align(Alignment.BottomStart).padding(start = TvDesign.SAFE_H.dp, bottom = 36.dp)
            .width(440.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            FilmTitle(video, loader)
            FilmMetadata(library, video)
            if (video.overview.isNotBlank()) Text(video.overview.trim(), Modifier.width(375.dp),
                color = Color.White.copy(alpha = 0.87f), fontSize = 12.sp, lineHeight = 19.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val label = if (playable.positionMs > 0) "继续观看　" + timeLabel(playable.positionMs) else "播放"
                TvButton(label, Modifier.focusRequester(playButton)
                    .then(if (!state.infoFocused) Modifier.focusRequester(target) else Modifier)
                    .onFocusChanged { if (it.isFocused) { state.infoFocused = false; focus() } }
                    .onPreviewKeyEvent {
                        if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (it.key) {
                            Key.DirectionLeft -> change(-1)
                            Key.DirectionRight -> details.requestFocus()
                            else -> return@onPreviewKeyEvent false
                        }
                        true
                    }, icon = R.drawable.detail_play,
                    variant = if (active == Section.Navigation.name || active == Section.Feature.name && !infoHasFocus) TvButtonVariant.Primary else TvButtonVariant.Secondary
                ) { browser.playFeature(library, playable) }
                TvButton("影片信息", Modifier.focusRequester(details)
                    .then(if (state.infoFocused) Modifier.focusRequester(target) else Modifier)
                    .onFocusChanged { infoHasFocus = it.isFocused; if (it.isFocused) { state.infoFocused = true; focus() } }
                    .onPreviewKeyEvent {
                        if (it.type != KeyEventType.KeyDown || it.key != Key.DirectionRight) return@onPreviewKeyEvent false
                        change(1)
                        true
                    }) {
                    state.infoFocused = true
                    browser.select(video)
                }
            }
        }
        Row(
            Modifier.align(Alignment.BottomEnd).padding(end = TvDesign.SAFE_H.dp, bottom = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            videos.indices.forEach { i ->
                Spacer(Modifier.size(if (index == i) 18.dp else 5.dp, 5.dp)
                    .focusProperties { canFocus = false }
                    .clip(pill)
                    .background(if (index == i) Color.White else Color(0x59FFFFFF), pill)
                    .clickable(interactionSource = null, indication = null) { index = i })
            }
        }
    }
}

@Composable
internal fun FilmTitle(video: Video, loader: ImageLoader) {
    var logoLoaded by remember(video.logo) { mutableStateOf(false) }
    Box(Modifier.heightIn(max = 88.dp), contentAlignment = Alignment.BottomStart) {
        if (video.logo != null) AsyncImage(video.logo, video.title, loader, Modifier.size(224.dp, 88.dp),
            alignment = Alignment.BottomStart, contentScale = ContentScale.Fit, onSuccess = { logoLoaded = true })
        if (!logoLoaded) Text(video.title, color = Color.White, fontWeight = FontWeight.Bold,
            fontSize = 36.sp, lineHeight = 43.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Shelf(title: String, key: String, height: Int, state: HomeState, target: FocusRequester,
                  ids: List<String>, focus: () -> Unit, click: (Int) -> Unit,
                  onTitleClick: (() -> Unit)? = null,
                  longClick: ((Int) -> Unit)? = null,
                  content: @Composable (Int, Boolean, Modifier) -> Unit) {
    val initial = ids.indexOf(state.selected[key]).takeIf { it >= 0 }
        ?: (state.indices[key] ?: 0).coerceIn(0, ids.lastIndex.coerceAtLeast(0))
    var selected by remember(ids) { mutableIntStateOf(initial) }
    val visibleCount = if (height == 260) 7 else 5
    val saved = state.scroll[key]?.takeIf { initial in it.first until it.first + visibleCount }
    val list = rememberLazyListState(saved?.first ?: initial, saved?.second ?: 0)
    // 触屏横滑可能把上次选中的卡片移出组合，此时让方向键落在可见项。
    val entry by remember(list, ids) {
        derivedStateOf {
            val visible = list.layoutInfo.visibleItemsInfo
            if (visible.isEmpty() || visible.any { it.index == selected }) selected
            else list.firstVisibleItemIndex.coerceAtMost(ids.lastIndex)
        }
    }
    var lastIds by remember { mutableStateOf(ids) }
    LaunchedEffect(ids) {
        val changed = lastIds != ids
        lastIds = ids
        if (changed && ids.isNotEmpty() && state.section == key) {
            if (list.layoutInfo.visibleItemsInfo.none { it.index == initial }) list.scrollToItem(initial)
            withFrameNanos { }
            if (state.section == key && selected == initial && list.layoutInfo.visibleItemsInfo.any { it.index == initial }) {
                target.requestFocus()
            }
        }
    }
    DisposableEffect(list) {
        onDispose { state.scroll[key] = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset }
    }
    Column(Modifier.height(height.dp)) {
        val titleModifier = Modifier.padding(start = TvDesign.SAFE_H.dp).height(25.dp).let { baseModifier ->
            if (onTitleClick != null) baseModifier.focusProperties { canFocus = false }
                .clickable(interactionSource = null, indication = null, onClick = onTitleClick)
            else baseModifier
        }
        Row(titleModifier, verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = TvColors.Text, lineHeight = 22.sp)
            if (onTitleClick != null) TvIcon(R.drawable.ui_next, TvColors.TextSecondary, Modifier.padding(start = 5.dp).size(14.dp))
        }
        LazyRow(state = list, contentPadding = PaddingValues(start = TvDesign.SAFE_H.dp, end = TvDesign.SAFE_H.dp, top = 12.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            itemsIndexed(ids, key = { _, id -> id }) { index, id ->
                var focused by remember { mutableStateOf(false) }
                val modifier = Modifier.then(if (entry == index) Modifier.focusRequester(target) else Modifier)
                    .onFocusChanged {
                        focused = it.isFocused
                        if (focused) {
                            selected = index
                            state.selected[key] = id
                            state.indices[key] = index
                            focus()
                        }
                    }.then(if (longClick != null && id != "__see_all__") {
                        Modifier.cardMenu({ click(index) }) { longClick(index) }
                    } else Modifier.clickable(interactionSource = null, indication = null) { click(index) })
                content(index, focused, modifier)
            }
        }
    }
}

internal fun Modifier.highlight(focused: Boolean): Modifier = if (focused) {
    scale(TvDesign.FOCUS_SCALE_CARD).border(2.dp, TvColors.OutlineFocused, tile).padding(2.dp)
} else border(0.75.dp, TvColors.OutlineSubtle, tile).padding(2.dp)

@Composable
internal fun HomePoster(
    video: Video,
    loader: ImageLoader,
    wide: Boolean,
    focused: Boolean,
    modifier: Modifier,
    onAmbientColor: ((Color) -> Unit)? = null
) {
    TvPosterCard(
        video = video,
        loader = loader,
        wide = wide,
        focused = focused,
        modifier = modifier,
        width = if (wide) 209.dp else 135.dp,
        overlayTitle = false,
        onAmbientColor = onAmbientColor
    )
}

@Composable
private fun LibraryCoverCard(
    folder: Folder,
    fallbackImage: String?,
    loader: ImageLoader,
    focused: Boolean,
    modifier: Modifier
) {
    val context = LocalContext.current
    val scale by animateFloatAsState(if (focused) TvDesign.FOCUS_SCALE_CARD else 1f, tween(TvDesign.ANIM_FOCUS_MS), label = "lib-cover-scale")
    val border by animateColorAsState(if (focused) TvColors.OutlineFocused else Color.Transparent, tween(TvDesign.ANIM_FOCUS_MS), label = "lib-cover-border")
    var primaryFailed by remember(folder.image) { mutableStateOf(false) }
    var fallbackFailed by remember(fallbackImage) { mutableStateOf(false) }
    val coverUrl = when {
        folder.image != null && !primaryFailed -> folder.image
        fallbackImage != null && !fallbackFailed -> fallbackImage
        else -> null
    }
    var glowColor by remember(coverUrl) { mutableStateOf(coverUrl?.let { TvAmbientCache.getGlow(it) } ?: Color(0xFFD0D2DE)) }
    val glowAlpha by animateFloatAsState(if (focused) 1f else 0f, tween(TvDesign.ANIM_FOCUS_MS), label = "lib-glow-alpha")
    val icon = when {
        folder.name.contains("动画") || folder.name.contains("动漫") -> R.drawable.category_animation
        folder.name.contains("纪录") -> R.drawable.category_documentary
        folder.name.contains("综艺") -> R.drawable.category_show
        folder.name.contains("电影") -> R.drawable.category_movie
        folder.name.contains("剧") -> R.drawable.category_tv
        else -> R.drawable.nav_library
    }
    val tone = when ((folder.name.hashCode() and 0x7FFFFFFF) % 4) {
        0 -> Color(0xFF3A2A1E)
        1 -> Color(0xFF212B25)
        2 -> Color(0xFF2D1F28)
        else -> Color(0xFF232533)
    }
    Column(modifier.width(209.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .scale(scale)
                .then(
                    if (Build.VERSION.SDK_INT < 31 || coverUrl == null) Modifier.tvCardGlow(focused, glowColor, TvDesign.RADIUS_MD.dp)
                    else Modifier
                )
        ) {
            TvArtworkAura(
                model = coverUrl,
                loader = loader,
                glowAlpha = glowAlpha,
                cornerRadius = TvDesign.RADIUS_MD.dp,
                modifier = Modifier.matchParentSize()
            )
            Box(
                Modifier
                    .matchParentSize()
                    .clip(tile)
                    .background(Brush.linearGradient(listOf(tone, Color(0xFF16161A))))
                    .border(if (focused) 1.75.dp else 0.75.dp, if (focused) border else TvColors.OutlineSubtle, tile),
                contentAlignment = Alignment.Center
            ) {
                if (coverUrl != null) {
                    val request = remember(coverUrl) {
                        // 图片返回前取色缓存可能被淘汰，始终请求可读取像素的封面。
                        ImageRequest.Builder(context)
                            .data(coverUrl)
                            .size(320, 180)
                            .allowHardware(false)
                            .build()
                    }
                    AsyncImage(
                        request, null, loader, Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                        onSuccess = { result ->
                            val bmp = (result.result.drawable as? BitmapDrawable)?.bitmap ?: return@AsyncImage
                            if (TvAmbientCache.getGlow(coverUrl) == null) {
                                val vivid = TvAmbientCache.sampleGlow(bmp)
                                TvAmbientCache.putGlow(coverUrl, vivid)
                                glowColor = vivid
                            }
                        },
                        onError = {
                            if (coverUrl == folder.image) primaryFailed = true
                            else fallbackFailed = true
                        }
                    )
                } else {
                    Image(
                        painterResource(icon), null, Modifier.size(26.dp),
                        colorFilter = ColorFilter.tint(Color.White.copy(alpha = if (focused) 0.95f else 0.78f))
                    )
                }
            }
        }
        Text(
            folder.name,
            Modifier.padding(top = 6.dp),
            fontSize = 13.sp,
            lineHeight = 17.sp,
            color = if (focused) TvColors.Text else TvColors.TextSecondary,
            fontWeight = if (focused) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SeeAllCard(wide: Boolean, focused: Boolean, modifier: Modifier) {
    val scale by animateFloatAsState(if (focused) TvDesign.FOCUS_SCALE_CARD else 1f, tween(TvDesign.ANIM_FOCUS_MS), label = "see-all-scale")
    val bg by animateColorAsState(if (focused) TvColors.FocusSurface else TvColors.SurfaceGlass, tween(TvDesign.ANIM_FOCUS_MS), label = "see-all-bg")
    val border by animateColorAsState(if (focused) TvColors.OutlineFocused else TvColors.OutlineSubtle, tween(TvDesign.ANIM_FOCUS_MS), label = "see-all-border")
    val fg = if (focused) TvColors.OnFocus else TvColors.TextSecondary
    Column(modifier.width(if (wide) 209.dp else 135.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .aspectRatio(if (wide) 16f / 9f else 2f / 3f)
                .scale(scale)
                .clip(tile)
                .background(bg)
                .border(if (focused) 2.dp else 0.75.dp, border, tile),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            TvIcon(R.drawable.ui_next, fg, Modifier.size(24.dp))
            Text("查看全部", Modifier.padding(top = 4.dp), color = fg, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun Shortcut(label: String, focused: Boolean, modifier: Modifier, folder: Boolean) {
    val scale by animateFloatAsState(if (focused) TvDesign.FOCUS_SCALE_CARD else 1f, tween(TvDesign.ANIM_FOCUS_MS), label = "shortcut-scale")
    val border by animateColorAsState(if (focused) TvColors.OutlineFocused else TvColors.OutlineSubtle, tween(TvDesign.ANIM_FOCUS_MS), label = "shortcut-border")
    val icon = when {
        label.contains("动画") || label.contains("动漫") -> R.drawable.category_animation
        label.contains("纪录") -> R.drawable.category_documentary
        label.contains("综艺") -> R.drawable.category_show
        label.contains("电影") -> R.drawable.category_movie
        label.contains("剧") -> R.drawable.category_tv
        else -> R.drawable.nav_library
    }
    if (folder) {
        val tone = when ((label.hashCode() and 0x7FFFFFFF) % 4) {
            0 -> Color(0xFF3A2A1E)
            1 -> Color(0xFF212B25)
            2 -> Color(0xFF2D1F28)
            else -> Color(0xFF232533)
        }
        Column(
            modifier
                .width(166.dp)
                .height(92.dp)
                .scale(scale)
                .clip(tile)
                .background(Brush.linearGradient(listOf(tone, Color(0xFF16161A))))
                .border(if (focused) 2.dp else 0.75.dp, border, tile)
                .padding(14.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Image(
                painterResource(icon), null, Modifier.size(20.dp),
                colorFilter = ColorFilter.tint(Color.White.copy(alpha = if (focused) 1f else 0.78f))
            )
            Text(
                label,
                Modifier.padding(top = 6.dp),
                fontSize = 15.sp,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    } else {
        val bg by animateColorAsState(if (focused) TvColors.FocusSurface else TvColors.SurfaceGlass, tween(TvDesign.ANIM_FOCUS_MS), label = "shortcut-bg")
        Row(
            modifier
                .width(156.dp)
                .height(54.dp)
                .scale(scale)
                .clip(tile)
                .background(bg)
                .border(if (focused) 1.5.dp else 0.75.dp, border, tile)
                .padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                label,
                fontSize = 13.sp,
                color = if (focused) TvColors.OnFocus else TvColors.Text,
                fontWeight = if (focused) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
