package com.coveplayer.client

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.*
import coil.ImageLoader
import coil.compose.AsyncImage
import com.coveplayer.core.Video

@Composable
internal fun LibraryScreen(library: Library, browser: Browser, loader: ImageLoader) {
    val query = library.query
    val nav = remember { FocusRequester() }
    val first = remember { FocusRequester() }
    val actions = remember { browser.actions(library) }
    val focusCard = library.videos.isNotEmpty() && (actions.isEmpty() || library.cardSelected)
    val selectedAction = library.actionIndex.coerceIn(0, actions.lastIndex.coerceAtLeast(0))
    val wide = query.seriesId != null || query.type == "Episode" || query.resume || query.airDate != null
    val columns = if (wide) 4 else 6
    val focusedIndex = library.focus.coerceIn(0, library.videos.lastIndex.coerceAtLeast(0))
    var selected by remember { mutableIntStateOf(focusedIndex) }
    Column(Modifier.fillMaxSize()) {
        HomeNavigation(library, loader, browser, nav) {}
        Row(Modifier.fillMaxWidth().padding(horizontal = 43.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(query.title, Modifier.weight(1f), fontSize = 23.sp, fontWeight = FontWeight.Bold, color = Color.White,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (library.videos.isNotEmpty()) {
                val total = library.page.total
                Text("${query.offset + selected + 1}  /  $total", Modifier.padding(start = 16.dp),
                    fontSize = 14.sp, color = Color(0xFFC1CDD8))
            }
        }
        if (actions.isNotEmpty()) {
            LazyRow(state = rememberLazyListState(if (focusCard) 0 else selectedAction),
                contentPadding = PaddingValues(43.dp, 12.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                itemsIndexed(actions) { index, (label, action) ->
                    val initial = !focusCard && index == selectedAction
                    Action(label, Modifier.widthIn(max = 214.dp)
                        .then(if (initial) Modifier.focusRequester(first) else Modifier)
                        .onFocusChanged {
                            if (it.isFocused) {
                                library.actionIndex = index
                                library.cardSelected = false
                            }
                        }, click = action)
                }
            }
        }
        if (library.videos.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Action("返回上一页", Modifier.then(if (actions.isEmpty()) Modifier.focusRequester(first) else Modifier),
                    click = browser::back)
            }
        } else {
            LazyVerticalGrid(GridCells.Fixed(columns), state = rememberLazyGridState(focusedIndex / columns * columns),
                contentPadding = PaddingValues(43.dp, 12.dp), horizontalArrangement = Arrangement.spacedBy(15.dp),
                verticalArrangement = Arrangement.spacedBy(17.dp)) {
                itemsIndexed(library.videos, key = { _, video -> video.id }) { index, video ->
                    val target = if (focusCard && focusedIndex == index) first else null
                    Poster(video, loader, Modifier, wide, target, {
                        selected = index
                        library.focus = index
                        library.cardSelected = true
                    }, { browser.select(video) })
                }
            }
        }
    }
    LaunchedEffect(Unit) { first.requestFocus() }
}

@Composable
private fun Poster(video: Video, loader: ImageLoader, modifier: Modifier, wide: Boolean, first: FocusRequester?,
                   focus: () -> Unit, select: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    val title = if (wide && video.seriesId != null) video.title.substringAfter(" · ") else video.title
    Card(onClick = select, shape = CardDefaults.shape(shape),
        scale = CardDefaults.scale(focusedScale = 1.05f),
        colors = CardDefaults.colors(containerColor = Color(0xFF172635), contentColor = Color.White,
            focusedContainerColor = Color(0xFF283441), focusedContentColor = Color.White),
        border = CardDefaults.border(focusedBorder = Border(BorderStroke(3.dp, Color.White), shape = shape)),
        modifier = modifier.then(if (first != null) Modifier.focusRequester(first) else Modifier)
            .onFocusChanged { if (it.isFocused) focus() }) {
        Box(Modifier.fillMaxWidth().aspectRatio(if (wide) 1.78f else 0.67f).clip(shape)) {
            val image = if (wide && video.seriesId == null) video.background ?: video.poster else video.poster
            AsyncImage(image, null, loader, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            Spacer(Modifier.fillMaxSize().background(Brush.verticalGradient(0.4f to Color.Transparent, 1f to Color(0xEE040914))))
            if (video.favorite || video.played) Text(if (video.favorite) "★" else "✓", color = Color(0xFF81E5D2),
                modifier = Modifier.align(Alignment.TopEnd).padding(7.dp).background(Color(0xFF080F18).copy(alpha = 0.8f),
                    RoundedCornerShape(8.dp)).padding(6.dp, 2.dp))
            Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 14.sp, lineHeight = 18.sp,
                modifier = Modifier.align(Alignment.BottomStart).padding(10.dp), color = Color.White)
            if (video.positionMs > 0 && video.durationMs > 0) Box(Modifier.align(Alignment.BottomStart)
                .fillMaxWidth().height(4.dp).background(Color(0x66597785))) {
                Spacer(Modifier.fillMaxHeight().fillMaxWidth((video.positionMs.toFloat() / video.durationMs)
                    .coerceIn(0f, 1f)).background(Color(0xFF81E5D2)))
            }
        }
    }
}
