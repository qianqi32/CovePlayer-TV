package com.coveplayer.client

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.*
import coil.ImageLoader
import coil.compose.AsyncImage
import com.coveplayer.core.Video
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary

class MainActivity : ComponentActivity() {
    private lateinit var browser: Browser
    private var library by mutableStateOf<Library?>(null)
    private var status by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        browser = Browser(this, { false }) { next, message ->
            library = next
            status = message
        }
        browser.restore()
        setContent {
            val current = library
            MaterialTheme(colorScheme = darkColorScheme(primary = accent, surface = Color(0xFF10151E),
                surfaceVariant = Color(0xFF233140), onSurface = Color(0xFFECF3FA),
                onSurfaceVariant = Color(0xFFD5DFEA), onPrimary = Color(0xFF09242A))) {
                Column(Modifier.fillMaxSize().background(Color(0xFF10151E)).safeDrawingPadding()
                    .padding(horizontal = 26.dp, vertical = 12.dp), Arrangement.Center) {
                    if (current == null) {
                        if (!browser.restoring) Login(browser::login, browser::chooseAccount)
                    } else {
                        Catalog(current, browser, Modifier.weight(1f))
                        BackHandler { browser.back() }
                    }
                    if (status.isNotEmpty()) Text(status, color = Color(0xFFFFCBA8), modifier = Modifier.padding(top = 8.dp))
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        browser.start()
    }

    override fun onStop() {
        browser.stop()
        super.onStop()
    }
}

private val accent = Color(0xFF81E5D2)

@Composable
private fun Login(login: (String, String, String) -> Unit, accounts: () -> Unit) {
    var server by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val first = remember { FocusRequester() }
    val submit = remember { FocusRequester() }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        Column {
            Text("CovePlayer TV", color = Color.White, fontSize = 32.sp)
            Text("Emby  /  Jellyfin", color = accent, fontSize = 18.sp)
            if (!remember { FfmpegLibrary.isAvailable() }) Text("音频扩展加载失败", color = Color.Yellow)
        }
        Column(Modifier.width(340.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
            Field("服务器 · https://", server, KeyboardType.Uri, Modifier.focusRequester(first)) { server = it }
            Field("用户名", name, KeyboardType.Text) { name = it }
            Field("密码", password, KeyboardType.Password, Modifier.focusProperties { down = submit }) { password = it }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(modifier = Modifier.focusRequester(submit), onClick = { login(server, name, password) }) { Text("登录") }
                Button(onClick = accounts) { Text("已保存账号") }
            }
        }
    }
    LaunchedEffect(Unit) { first.requestFocus() }
}

@Composable
private fun Field(hint: String, value: String, type: KeyboardType, modifier: Modifier = Modifier,
                  update: (String) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    BasicTextField(value, update, modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }
        .onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (event.key) {
                Key.DirectionDown -> focus.moveFocus(FocusDirection.Down)
                Key.DirectionUp -> focus.moveFocus(FocusDirection.Up)
                Key.DirectionCenter, Key.Enter -> {
                    keyboard?.show()
                    true
                }
                else -> false
            }
        }
        .background(Color(0xFF222C39), shape).border(2.dp, if (focused) accent else Color.Transparent, shape)
        .padding(14.dp), singleLine = true, cursorBrush = SolidColor(accent),
        keyboardOptions = KeyboardOptions(keyboardType = type, showKeyboardOnFocus = false),
        textStyle = TextStyle(Color.White, 17.sp),
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
        decorationBox = { input ->
            if (value.isEmpty()) Text(hint, color = Color.LightGray)
            input()
        })
}

@Composable
private fun Catalog(library: Library, browser: Browser, modifier: Modifier) {
    val context = LocalContext.current
    val loader = remember(library.images) { ImageLoader.Builder(context).okHttpClient(library.images)
        .diskCache(null).build() }
    DisposableEffect(loader) { onDispose { loader.shutdown() } }
    key(library) {
        val q = library.query
        val first = remember { FocusRequester() }
        val actions = remember { browser.actions(library) }
        val nav = remember { browser.navigation() }
        var expanded by remember { mutableStateOf(false) }
        val width by animateDpAsState(if (expanded) 148.dp else 90.dp)
        var feature by remember { mutableStateOf(library.videos.firstOrNull { !it.played && it.seriesId == null }
            ?: library.videos.firstOrNull()) }
        val hero = library.item ?: if (q.home) feature else null
        Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Column(Modifier.width(width).fillMaxHeight().onFocusChanged { expanded = it.hasFocus }
                .then(Modifier.focusGroup()).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                Text(if (expanded) "CovePlayer" else "Cove", color = accent, fontSize = 21.sp,
                    modifier = Modifier.padding(start = 8.dp, bottom = 14.dp), maxLines = 1)
                nav.forEachIndexed { i, (label, action) ->
                    val initial = actions.isEmpty() && library.videos.isEmpty() && i == 0
                    Button(onClick = action, modifier = Modifier.fillMaxWidth()
                        .then(if (initial) Modifier.focusRequester(first) else Modifier),
                        contentPadding = PaddingValues(vertical = 10.dp, horizontal = 4.dp)) {
                        Text(label, maxLines = 1, fontSize = 15.sp)
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                if (q.settings) {
                    val account = library.server.account
                    Text("设置", color = Color.White, fontSize = 30.sp, modifier = Modifier.padding(vertical = 16.dp))
                    Text("${account.name}   ·   ${account.address}", color = accent, maxLines = 1)
                    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        itemsIndexed(actions) { index, (title, action) ->
                            ListItem(selected = false, onClick = action, headlineContent = { Text(title) },
                                modifier = if (index == 0) Modifier.focusRequester(first) else Modifier)
                        }
                    }
                } else {
                    val initialCard = library.videos.isNotEmpty() && (library.item == null || library.cardSelected)
                    if (hero != null) {
                        Hero(hero, loader, q.home, if (library.item != null && !hero.series) Modifier.weight(1f)
                            else Modifier.fillMaxHeight(if (!q.home) 0.31f else if (library.resume.isEmpty()) 0.5f else 0.31f))
                    } else Text(q.title, fontSize = 26.sp, color = Color.White, maxLines = 1,
                        modifier = Modifier.padding(vertical = 10.dp))
                    if (actions.isNotEmpty()) LazyRow(contentPadding = PaddingValues(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        itemsIndexed(actions) { index, (title, action) ->
                            Button(onClick = action, modifier = if (!initialCard && index == 0) Modifier.focusRequester(first) else Modifier) {
                                Text(title)
                            }
                        }
                    }
                    if (q.home) {
                        val rows = listOf(1 to library.resume, 0 to library.videos).filter { it.second.isNotEmpty() }
                        val start = rows.indexOfFirst { it.first == library.row }.coerceAtLeast(0)
                        LazyColumn(state = rememberLazyListState(start)) {
                            itemsIndexed(rows) { _, (row, videos) ->
                                Text(if (row == 1) "继续观看" else "最近添加", color = Color.White, fontSize = 19.sp)
                                val selected = row == library.row
                                LazyRow(state = rememberLazyListState(if (selected) library.focus else 0),
                                    contentPadding = PaddingValues(10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    itemsIndexed(videos, key = { _, video -> video.id }) { index, video ->
                                        Poster(video, loader, Modifier.width(170.dp), true,
                                            if (selected && library.focus == index) first else null,
                                            {
                                                library.row = row
                                                library.focus = index
                                                feature = video
                                            }, { browser.select(video) })
                                    }
                                }
                            }
                        }
                    } else if (library.videos.isNotEmpty()) {
                        LazyVerticalGrid(GridCells.Adaptive(118.dp), state = rememberLazyGridState(library.focus),
                            contentPadding = PaddingValues(10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            itemsIndexed(library.videos, key = { _, video -> video.id }) { index, video ->
                                Poster(video, loader, Modifier, library.item != null || q.seriesId != null, if (initialCard && library.focus == index) first else null,
                                    {
                                        library.focus = index
                                        library.cardSelected = true
                                    }, { browser.select(video) })
                            }
                        }
                    }
                }
            }
        }
        LaunchedEffect(Unit) { first.requestFocus() }
    }
}

@Composable
private fun Hero(video: Video, loader: ImageLoader, home: Boolean, modifier: Modifier) {
    Box(modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color(0xFF213242))) {
        AsyncImage(video.background ?: video.poster, null, loader, Modifier.fillMaxHeight().fillMaxWidth(0.63f)
            .align(Alignment.CenterEnd), contentScale = ContentScale.Crop)
        Column(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Color(0xFF192938),
            Color(0xFA192938), Color.Transparent))).padding(horizontal = 24.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.Center) {
            if (home) {
                val label = when {
                    video.positionMs > 0 -> "已观看 ${video.positionMs / 60000} 分 ${video.positionMs / 1000 % 60} 秒"
                    video.series -> "剧集推荐"
                    video.seriesId != null -> "单集"
                    else -> "电影推荐"
                }
                Text(label, color = accent, fontSize = 14.sp)
            }
            Text(video.title, color = Color.White, fontSize = 27.sp, maxLines = if (home) 1 else 2, overflow = TextOverflow.Ellipsis)
            if (video.metadata.isNotEmpty()) Text(video.metadata, color = accent, maxLines = 1)
            if (video.overview.isNotBlank()) Text(video.overview, modifier = Modifier.fillMaxWidth(0.62f)
                .padding(top = 6.dp), color = Color(0xFFD1DBE3), maxLines = if (home) 1 else 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun Poster(video: Video, loader: ImageLoader, modifier: Modifier, wide: Boolean, first: FocusRequester?,
                   focus: () -> Unit, select: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Card(onClick = select, shape = CardDefaults.shape(shape),
        scale = CardDefaults.scale(focusedScale = 1.06f),
        colors = CardDefaults.colors(containerColor = Color(0xFF202C3B), contentColor = Color.White,
            focusedContainerColor = Color(0xFF244353), focusedContentColor = Color.White),
        border = CardDefaults.border(focusedBorder = Border(BorderStroke(3.dp, accent), shape = shape)),
        modifier = modifier.then(if (first != null) Modifier.focusRequester(first) else Modifier)
        .onFocusChanged { if (it.isFocused) focus() }) {
        AsyncImage(video.poster, null, loader, Modifier.fillMaxWidth().aspectRatio(if (wide) 1.78f else 0.74f)
            .clip(shape), contentScale = ContentScale.Crop, error = painterResource(android.R.drawable.ic_menu_report_image))
        if (video.positionMs > 0 && video.durationMs > 0) Spacer(Modifier.height(3.dp)
            .fillMaxWidth((video.positionMs.toFloat() / video.durationMs).coerceIn(0f, 1f)).background(accent))
        Text((if (video.favorite) "★ " else if (video.played) "✓ " else "") + video.title,
            maxLines = if (wide) 1 else 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(9.dp), color = Color.White)
    }
}
