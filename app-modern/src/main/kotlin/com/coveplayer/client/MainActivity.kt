package com.coveplayer.client

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.*
import coil.ImageLoader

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
                Box(Modifier.fillMaxSize().background(ink).safeDrawingPadding(), contentAlignment = Alignment.Center) {
                    if (current == null) {
                        if (!browser.restoring) BoxWithConstraints(Modifier.fillMaxSize()) {
                            val density = androidx.compose.ui.unit.Density(constraints.maxWidth / 960f)
                            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides density) { Login(browser) }
                        }
                    } else {
                        BackHandler { browser.back() }
                        Catalog(current, browser)
                    }
                    if (status.isNotEmpty()) Text(status, color = accent, fontSize = 15.sp,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)
                            .background(Color(0xF3213345), RoundedCornerShape(20.dp)).padding(18.dp, 9.dp))
                }
            }
        }
    }

    @Deprecated("兼容系统文件选择器")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        browser.fileResult(requestCode, resultCode, data)
    }

    override fun onStart() {
        super.onStart()
        browser.start()
    }

    override fun onStop() {
        browser.stop()
        super.onStop()
    }

    override fun onDestroy() {
        browser.stop(destroy = true)
        super.onDestroy()
    }
}

internal val accent = Color(0xFF81E5D2)
internal val ink = Color(0xFF080F18)

@Composable
private fun Catalog(library: Library, browser: Browser) {
    val context = LocalContext.current
    val reduced = browser.reduceEffects
    val loader = remember(library.images) { ImageLoader.Builder(context).okHttpClient(library.images)
        .diskCache(null).build() }
    DisposableEffect(loader) { onDispose { loader.shutdown() } }
    val homeState = remember(library.server, library.cache.clearGeneration) { HomeState() }
    val details = key(library.server) { androidx.compose.runtime.saveable.rememberSaveableStateHolder() }
    val item = library.item
    if (item != null) {
        details.SaveableStateProvider(item.id) {
            DetailScreen(library, item, browser, loader, reduced)
        }
        return
    }
    val q = library.query
    if (q.resources) {
        ResourceScreen(library, browser, loader)
        return
    }
    if (q.folderPicker) {
        MediaFolderScreen(library, browser, loader)
        return
    }
    if (q.home) {
        key(library) { HomeScreen(library, browser, loader, homeState, reduced) }
        return
    }
    key(library) {
        BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(
            listOf(Color(0xFF182731), Color(0xFF0B1117)), endY = 680f))) {
            val density = androidx.compose.ui.unit.Density(constraints.maxWidth / 960f,
                androidx.compose.ui.platform.LocalDensity.current.fontScale)
            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides density) {
                if (q.settings) {
                    Column {
                        HomeNavigation(library, loader, browser, remember { FocusRequester() }) {}
                        Settings(library, browser)
                    }
                } else LibraryScreen(library, browser, loader)
            }
        }
    }
}
