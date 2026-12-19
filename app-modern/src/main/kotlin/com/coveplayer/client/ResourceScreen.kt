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

@Composable
internal fun ResourceScreen(library: Library, browser: Browser, loader: ImageLoader) {
    val nav = remember { androidx.compose.ui.focus.FocusRequester() }
    val first = remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) { androidx.compose.runtime.withFrameNanos { }; first.requestFocus() }
    Column(Modifier.fillMaxSize().padding(bottom = 22.dp)) {
        HomeNavigation(library, loader, browser, nav) {}
        Text("资源库", Modifier.padding(horizontal = 43.dp, vertical = 8.dp),
            color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Bold)
        LazyVerticalGrid(columns = GridCells.Fixed(4), contentPadding = PaddingValues(43.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            items(browser.resourceCards(), key = { it.id }) { card ->
                ResourceCardView(card, Modifier.fillMaxWidth().height(126.dp).then(if (card == browser.resourceCards().firstOrNull()) Modifier.focusRequester(first) else Modifier)) {
                    browser.selectResourceFromUi(card.id)
                }
            }
            item {
                ResourceAction("管理资源", "添加、编辑或移除服务器",
                    Modifier.fillMaxWidth().height(126.dp)) { browser.manageAccounts() }
            }
        }
    }
}

@Composable
private fun ResourceCardView(card: Browser.ResourceCard, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    var focused by remember { mutableStateOf(false) }
    Column(modifier.onFocusChanged { focused = it.isFocused }.background(Color(0xFF202B38), shape).border(2.dp,
        if (focused || card.active) accent else Color.Transparent, shape).clickable(onClick = onClick)
        .padding(18.dp), verticalArrangement = Arrangement.SpaceBetween) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(card.title, color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f), maxLines = 1)
            if (card.active) Text("✓", color = accent, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Text(card.subtitle, color = Color(0xFFC2CEDA), fontSize = 14.sp, maxLines = 1)
        Text(card.address, color = Color(0xFF8494A6), fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun ResourceAction(title: String, subtitle: String,
                           modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    var focused by remember { mutableStateOf(false) }
    Row(modifier.onFocusChanged { focused = it.isFocused }.background(Color(0xFF18222D), shape)
        .border(2.dp, if (focused) accent else Color.Transparent, shape).clickable(onClick = onClick).padding(18.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("＋", color = accent, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Column(Modifier.padding(start = 12.dp)) {
            Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(subtitle, color = Color(0xFFC2CEDA), fontSize = 13.sp)
        }
    }
}
