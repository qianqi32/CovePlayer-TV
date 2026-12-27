package com.coveplayer.client

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import coil.ImageLoader

@Composable
internal fun AggregateScreen(title: String, rows: List<AggregateCard>, scale: Double, close: () -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        TvViewport {
            val context = androidx.compose.ui.platform.LocalContext.current
            val loaders = remember(rows) { rows.mapNotNull { it.server }.distinct().associateWith {
                ImageLoader.Builder(context).okHttpClient(it.origin.resourceClient(it.headers)).diskCache(null).build()
            } }
            val local = remember(rows) {
                if (rows.any { it.server == null && it.video != null }) ImageLoader.Builder(context).diskCache(null).build() else null
            }
            DisposableEffect(local) { onDispose { local?.shutdown() } }
            DisposableEffect(loaders) { onDispose { loaders.values.forEach { it.shutdown() } } }
            val first = remember { FocusRequester() }
            Column(Modifier.fillMaxSize().background(TvColors.Background).padding(36.dp)) {
                Text(title, color = TvColors.Text, fontSize = 24.sp)
                if (loaders.isEmpty() && local == null) Text("本批没有媒体，请选择下方操作", color = TvColors.TextSecondary)
                LazyVerticalGrid(GridCells.Fixed((4 / scale).toInt().coerceIn(3, 5)),
                    contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(20.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    itemsIndexed(rows) { i, row ->
                        val modifier = if (i == 0) Modifier.focusRequester(first) else Modifier
                        if (row.video == null) {
                            TvButton(row.label, modifier.fillMaxWidth()) { close(); row.open() }
                        } else {
                            var focused by remember { mutableStateOf(false) }
                            Column(modifier.onFocusChanged { focused = it.isFocused }.clickable { close(); row.open() },
                                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                TvPosterCard(row.video, row.server?.let(loaders::getValue) ?: checkNotNull(local), true, focused, Modifier.fillMaxWidth())
                                TvBadge(row.label, active = focused)
                            }
                        }
                    }
                }
            }
            LaunchedEffect(rows) { if (rows.isNotEmpty()) first.requestFocus() }
        }
    }
}
