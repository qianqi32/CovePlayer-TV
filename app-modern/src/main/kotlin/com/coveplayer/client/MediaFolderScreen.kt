package com.coveplayer.client

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil.ImageLoader
import com.coveplayer.core.Folder

@Composable
internal fun MediaFolderScreen(library: Library, browser: Browser, loader: ImageLoader) {
    val nav = remember { androidx.compose.ui.focus.FocusRequester() }
    val first = remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) { androidx.compose.runtime.withFrameNanos { }; first.requestFocus() }
    Column(Modifier.fillMaxSize().padding(bottom = 22.dp)) {
        HomeNavigation(library, loader, browser, nav) {}
        Text("我的媒体库", Modifier.padding(horizontal = 43.dp, vertical = 8.dp),
            color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Bold)
        LazyVerticalGrid(columns = GridCells.Fixed(4), contentPadding = PaddingValues(43.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item { FolderCard("全部媒体", Modifier.fillMaxWidth().height(112.dp).focusRequester(first)) {
                browser.openFolder("", "全部媒体")
            } }
            items(browser.mediaFolders(), key = { it.id }) { folder ->
                FolderCard(folder.name, Modifier.fillMaxWidth().height(112.dp)) {
                    browser.openFolder(folder.id, folder.name)
                }
            }
        }
    }
}

@Composable
private fun FolderCard(title: String, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    var focused by remember { mutableStateOf(false) }
    Box(modifier.onFocusChanged { focused = it.isFocused }.background(Color(0xFF202B38), shape)
        .border(2.dp, if (focused) accent else Color.Transparent, shape).clickable(onClick = onClick)
        .padding(18.dp), contentAlignment = Alignment.CenterStart) {
        Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}
