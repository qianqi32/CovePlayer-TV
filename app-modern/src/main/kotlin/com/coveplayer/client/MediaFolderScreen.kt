package com.coveplayer.client

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil.ImageLoader
import coil.compose.AsyncImage
import com.coveplayer.tv.R

@Composable
internal fun MediaFolderScreen(library: Library, browser: Browser, loader: ImageLoader) {
    val nav = remember { FocusRequester() }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { first.requestFocus() }
    }
    Column(Modifier.fillMaxSize().padding(bottom = 22.dp)) {
        HomeNavigation(library, loader, browser, nav) {}
        Text(
            "我的媒体库",
            Modifier.padding(horizontal = TvDesign.SAFE_H.dp, vertical = 8.dp),
            color = TvColors.Text,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold
        )
        LazyVerticalGrid(
            columns = GridCells.Fixed(4),
            contentPadding = PaddingValues(horizontal = TvDesign.SAFE_H.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            item {
                FolderCard("全部媒体", null, loader, Modifier.fillMaxWidth().focusRequester(first)) {
                    browser.openFolder("", "全部媒体")
                }
            }
            items(browser.mediaFolders(), key = { it.id }) { folder ->
                FolderCard(folder.name, folder.image, loader, Modifier.fillMaxWidth()) {
                    browser.openFolder(folder.id, folder.name, folder.collectionType)
                }
            }
        }
    }
}

@Composable
private fun FolderCard(title: String, image: String?, loader: ImageLoader, modifier: Modifier, onClick: () -> Unit) {
    val shape = TvShapes.Md
    var focused by remember { mutableStateOf(false) }
    var failed by remember(image) { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) TvDesign.FOCUS_SCALE_CARD else 1f, tween(TvDesign.ANIM_FOCUS_MS), label = "folder-scale")
    val border by animateColorAsState(if (focused) TvColors.OutlineFocused else TvColors.OutlineSubtle, tween(TvDesign.ANIM_FOCUS_MS), label = "folder-border")
    val icon = when {
        title.contains("动画") || title.contains("动漫") -> R.drawable.category_animation
        title.contains("纪录") -> R.drawable.category_documentary
        title.contains("综艺") -> R.drawable.category_show
        title.contains("电影") -> R.drawable.category_movie
        title.contains("剧") -> R.drawable.category_tv
        else -> R.drawable.nav_library
    }
    val tone = when ((title.hashCode() and 0x7FFFFFFF) % 4) {
        0 -> Color(0xFF3A2A1E)
        1 -> Color(0xFF212B25)
        2 -> Color(0xFF2D1F28)
        else -> Color(0xFF232533)
    }
    Column(
        modifier
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = null, indication = null, onClick = onClick)
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .scale(scale)
                .clip(shape)
                .background(Brush.linearGradient(listOf(tone, Color(0xFF16161A))))
                .border(if (focused) 2.dp else 0.75.dp, border, shape),
            contentAlignment = Alignment.Center
        ) {
            if (image != null && !failed) {
                AsyncImage(
                    image, null, loader, Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    onError = { failed = true }
                )
            } else {
                Image(
                    painterResource(icon),
                    null,
                    Modifier.size(28.dp),
                    colorFilter = ColorFilter.tint(Color.White.copy(alpha = if (focused) 0.95f else 0.78f))
                )
            }
        }
        Text(
            title,
            Modifier.padding(top = 7.dp),
            color = if (focused) TvColors.Text else TvColors.TextSecondary,
            fontSize = 13.sp,
            fontWeight = if (focused) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
