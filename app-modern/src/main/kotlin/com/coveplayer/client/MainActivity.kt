package com.coveplayer.client

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.*
import coil.ImageLoader
import coil.disk.DiskCache

class MainActivity : ComponentActivity(), AggregatePresenter {
    private var aggregate by mutableStateOf<(@Composable () -> Unit)?>(null)
    override fun presentAggregate(title: String, rows: List<AggregateCard>, scale: Double) {
        aggregate = { AggregateScreen(title, rows, scale) { aggregate = null } }
    }
    private lateinit var browser: Browser
    private var library by mutableStateOf<Library?>(null)
    private var adding by mutableStateOf(false)
    private var status by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        browser = Browser(this, { false }, GoogleCastSender(this), fullScreenSearch = true) { next, message ->
            library = next
            adding = browser.addingServer
            status = message
        }
        browser.restore(recreated = savedInstanceState != null)
        setContent {
            val input = androidx.compose.ui.platform.LocalInputModeManager.current
            val current = library
            LaunchedEffect(current) { input.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard) }
            MaterialTheme(colorScheme = darkColorScheme(primary = accent, surface = TvColors.Surface,
                surfaceVariant = TvColors.SurfaceRaised, onSurface = TvColors.Text,
                onSurfaceVariant = TvColors.TextSecondary, onPrimary = TvColors.OnPrimary)) {
                Box(Modifier.fillMaxSize().background(ink).safeDrawingPadding(), contentAlignment = Alignment.Center) {
                    if (current == null || adding) {
                        if (!browser.restoring) {
                            BackHandler { browser.back() }
                            TvViewport { Login(browser, adding, status) }
                        }
                    } else {
                        BackHandler { browser.back() }
                        val tabs = remember(browser) { TabNavigation() }
                        CompositionLocalProvider(LocalTabNavigation provides tabs) {
                            Catalog(current, browser)
                        }
                    }
                    aggregate?.invoke()
                    if (status.isNotEmpty() && (browser.restoring || current != null && !adding)) Text(
                        status,
                        color = TvColors.Text,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(18.dp)
                            .background(TvColors.OverlayElevated, TvShapes.Pill)
                            .border(1.dp, TvColors.Outline, TvShapes.Pill)
                            .padding(horizontal = 18.dp, vertical = 8.dp)
                    )
                }
            }
        }
    }

    @Deprecated("兼容系统文件选择器")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        browser.fileResult(requestCode, resultCode, data)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        browser.receiveTvIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        browser.start()
    }

    override fun onUserLeaveHint() {
        if (!browser.enterPictureInPicture()) super.onUserLeaveHint()
    }

    override fun onStop() {
        aggregate = null
        browser.stop()
        super.onStop()
    }

    override fun onDestroy() {
        browser.stop(destroy = true)
        super.onDestroy()
    }
}

internal val accent = TvColors.Primary
internal val ink = TvColors.Background

@Composable
@OptIn(coil.annotation.ExperimentalCoilApi::class)
private fun Catalog(library: Library, browser: Browser) {
    val context = LocalContext.current
    val reduced = browser.reduceEffects
    val loader = remember(library.images) {
        ImageLoader.Builder(context).okHttpClient(library.images)
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("poster-images"))
                    .maxSizeBytes(64L * 1024 * 1024)
                    .build()
            }
            .build()
    }
    DisposableEffect(loader) {
        browser.clearPosters = { loader.diskCache?.clear(); loader.memoryCache?.clear() }
        onDispose { browser.clearPosters = null; loader.shutdown() }
    }
    val homeState = remember(library.server, library.cache.clearGeneration) { HomeState() }
    val details = key(library.server) { androidx.compose.runtime.saveable.rememberSaveableStateHolder() }
    val tabs = LocalTabNavigation.current
    val focusTab = remember(library) {
        val requested = tabs.consume(library.section)
        if (requested && library.query.home) {
            homeState.section = Section.Navigation.name
            homeState.navigation = library.section
            homeState.vertical = 0
        }
        requested
    }
    val item = library.item
    if (item != null) {
        details.SaveableStateProvider(item.id) {
            DetailScreen(library, item, browser, loader, reduced)
        }
        return
    }
    val q = library.query
    if (q.home) {
        key(library) { HomeScreen(library, browser, loader, homeState, reduced) }
        return
    }
    if (q.searchPage) {
        details.SaveableStateProvider("page:search") {
            TvViewport(backdrop = Brush.verticalGradient(listOf(TvColors.BackgroundRaised, TvColors.Background))) {
                SearchScreen(library, browser, loader)
            }
        }
        return
    }
    key(library) {
        TvViewport(backdrop = Brush.verticalGradient(listOf(TvColors.BackgroundRaised, TvColors.Background))) {
            when {
                q.resources -> ResourceScreen(library, browser, loader, homeState.artwork)
                q.folderPicker -> MediaFolderScreen(library, browser, loader)
                q.settings -> Column(Modifier.fillMaxSize()) {
                    val nav = remember { FocusRequester() }
                    HomeNavigation(library, loader, browser, nav) {}
                    Settings(library, browser, if (focusTab) nav else null)
                }
                else -> LibraryScreen(library, browser, loader, focusTab)
            }
        }
    }
}
