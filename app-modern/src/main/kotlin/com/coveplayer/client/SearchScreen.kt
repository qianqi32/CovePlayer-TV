package com.coveplayer.client

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil.ImageLoader
import com.coveplayer.core.Query
import com.coveplayer.core.Video
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun SearchScreen(library: Library, browser: Browser, loader: ImageLoader) {
    val keyboard = LocalSoftwareKeyboardController.current
    var resultId by rememberSaveable { mutableStateOf("") }
    val resultFocus = remember { FocusRequester() }
    var request by remember { mutableIntStateOf(0) }
    val nav = remember { FocusRequester() }
    val searchFocus = remember { FocusRequester() }
    val inputFocus = remember { FocusRequester() }
    var input by rememberSaveable(stateSaver = androidx.compose.ui.text.input.TextFieldValue.Saver) {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue())
    }
    val term = input.text
    var submitted by rememberSaveable { mutableStateOf("") }
    var history by remember { mutableStateOf(browser.searchHistory()) }
    var inputFocused by remember { mutableStateOf(false) }

    var searching by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<Video>>(emptyList()) }

    fun submitSearch(raw: String) {
        val clean = raw.trim()
        if (clean.isEmpty()) return
        input = androidx.compose.ui.text.input.TextFieldValue(clean, androidx.compose.ui.text.TextRange(clean.length))
        keyboard?.hide()
        resultId = ""
        request++
        submitted = clean
        browser.rememberSearchTerm(clean)
        history = browser.searchHistory()
    }

    var fromPhone by remember(library) { mutableStateOf<List<Video>?>(null) }
    DisposableEffect(browser, library) {
        browser.phoneSearch = { query, found ->
            submitSearch(query)
            fromPhone = found
        }
        onDispose { browser.phoneSearch = null }
    }
    if (inputFocused && androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused) {
        DisposableEffect(browser) {
            browser.phoneSearchInput = { value ->
                val start = input.selection.min
                val end = input.selection.max
                if (input.text.length - (end - start) + value.length > 4096) "输入内容过长" else {
                    input = androidx.compose.ui.text.input.TextFieldValue(
                        input.text.replaceRange(start, end, value), androidx.compose.ui.text.TextRange(start + value.length))
                    "已输入"
                }
            }
            onDispose { browser.phoneSearchInput = null }
        }
    }
    LaunchedEffect(submitted, request, library) {
        fromPhone?.let {
            fromPhone = null
            results = it
            errorMessage = ""
            searching = false
            return@LaunchedEffect
        }
        val q = submitted.trim()
        if (q.isEmpty()) {
            results = emptyList()
            errorMessage = ""
            searching = false
            return@LaunchedEffect
        }
        searching = true
        errorMessage = ""
        val fetched = withContext(Dispatchers.IO) {
            runCatching {
                library.cache.Read().browse(Query("搜索 · $q", search = q), limit = 30).videos
            }
        }
        searching = false
        fetched.fold({ found ->
            results = found
        }, { err ->
            results = emptyList()
            errorMessage = failureMessage(err)
        })
    }

    val target = results.indexOfFirst { it.id == resultId }.coerceAtLeast(0)
    val targetId = results.getOrNull(target)?.id
    val grid = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    LaunchedEffect(results, searching, submitted) {
        if (!searching) {
            if (results.isNotEmpty()) grid.scrollToItem(target)
            withFrameNanos { }
            if (results.isNotEmpty()) resultFocus.requestFocus() else inputFocus.requestFocus()
        }
    }

    Column(Modifier.fillMaxSize().padding(bottom = 18.dp)) {
        HomeNavigation(library, loader, browser, nav) {}
        Row(
            Modifier.fillMaxWidth().padding(horizontal = TvDesign.SAFE_H.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .height(42.dp)
                    .clip(TvShapes.Pill)
                    .background(if (inputFocused) TvColors.SurfaceRaised else TvColors.SurfaceGlass)
                    .border(
                        if (inputFocused) 1.5.dp else 0.75.dp,
                        if (inputFocused) TvColors.OutlineFocused else TvColors.OutlineSubtle,
                        TvShapes.Pill
                    )
                    .padding(horizontal = 18.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (term.isEmpty()) {
                    Text("输入片名、剧集或演员姓名…", color = TvColors.TextMuted, fontSize = 14.sp)
                }
                BasicTextField(
                    value = input,
                    onValueChange = {
                        input = it
                        if (it.text.isBlank()) submitted = ""
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(inputFocus)
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Final)
                                    if (event.changes.any { it.changedToUpIgnoreConsumed() }) keyboard?.show()
                                }
                            }
                        }
                        .onPreviewKeyEvent {
                            if (it.key == Key.DirectionCenter || it.key == Key.Enter) {
                                if (it.type == KeyEventType.KeyDown) keyboard?.show()
                                true
                            } else if (it.type == KeyEventType.KeyDown && it.key == Key.DirectionRight &&
                                input.selection.collapsed && input.selection.end == term.length && input.composition == null) {
                                keyboard?.hide()
                                searchFocus.requestFocus()
                                true
                            } else if (it.type == KeyEventType.KeyDown && it.key == Key.DirectionDown && results.isNotEmpty() && !searching) {
                                keyboard?.hide()
                                resultFocus.requestFocus()
                                true
                            } else false
                        }
                        .onFocusChanged { inputFocused = it.isFocused },
                    singleLine = true,
                    textStyle = TextStyle(color = TvColors.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium),
                    cursorBrush = SolidColor(TvColors.FocusSurface),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, showKeyboardOnFocus = false),
                    keyboardActions = KeyboardActions(onSearch = { submitSearch(term) })
                )
            }
            TvButton("搜索", Modifier.focusRequester(searchFocus), variant = TvButtonVariant.Primary) { submitSearch(term) }
            TvButton("全部服务器") { browser.searchAll(term) }
            TvButton("手机扫码") { browser.phoneSetup() }
            TvButton("搜人物", variant = TvButtonVariant.Secondary) { browser.searchPeople(term) }
        }

        if (history.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = TvDesign.SAFE_H.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                items(history, key = { it }) { item ->
                    TvButton(item, variant = TvButtonVariant.Secondary) { submitSearch(item) }
                }
                item {
                    TvButton("清空历史", variant = TvButtonVariant.Danger) {
                        browser.clearSearchHistory { history = emptyList() }
                    }
                }
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp)) {
            when {
                searching -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("正在搜索「$submitted」…", color = TvColors.TextSecondary, fontSize = 14.sp)
                }
                errorMessage.isNotEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(errorMessage, color = TvColors.Warning, fontSize = 14.sp)
                }
                submitted.isNotEmpty() && results.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("未找到与「$submitted」相关的影视内容", color = TvColors.TextMuted, fontSize = 14.sp)
                }
                submitted.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("输入关键词开始搜索", color = TvColors.TextMuted, fontSize = 14.sp)
                }
                else -> LazyVerticalGrid(
                    columns = GridCells.Fixed(6), state = grid,
                    contentPadding = PaddingValues(horizontal = TvDesign.SAFE_H.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    items(results, key = { it.id }) { video ->
                        var focused by remember { mutableStateOf(false) }
                        TvPosterCard(
                            video = video,
                            loader = loader,
                            wide = false,
                            focused = focused,
                            modifier = Modifier
                                .then(if (video.id == targetId) Modifier.focusRequester(resultFocus) else Modifier)
                                .onFocusChanged {
                                    focused = it.isFocused
                                    if (focused) resultId = video.id
                                }
                                .cardMenu({ browser.select(video) }) { browser.showPosterActions(library, video) },
                            overlayTitle = false
                        )
                    }
                }
            }
        }
    }
}
