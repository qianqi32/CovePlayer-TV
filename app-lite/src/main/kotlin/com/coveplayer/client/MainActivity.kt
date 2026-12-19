package com.coveplayer.client

import android.app.Activity
import android.os.Bundle
import android.graphics.Bitmap
import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.coveplayer.core.Video
import com.coveplayer.tv.lite.R
import com.squareup.picasso.OkHttp3Downloader
import com.squareup.picasso.Picasso

class MainActivity : Activity() {
    private lateinit var browser: Browser
    private var current: Library? = null
    private lateinit var status: TextView
    private lateinit var login: View
    private lateinit var shelf: RecyclerView
    private lateinit var server: EditText
    private var client: okhttp3.OkHttpClient? = null
    private var images: Picasso? = null
    private var homeSection = Section.Feature
    private val selectedIds = mutableMapOf<Section, String>()
    private var episodeLayout = 0
    private var shelfRequest = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        status = findViewById(R.id.status)
        login = findViewById(R.id.login)
        login.visibility = View.GONE
        shelf = findViewById(R.id.shelf)
        server = findViewById(R.id.server)
        val port = findViewById<EditText>(R.id.port)
        val name = findViewById<EditText>(R.id.name)
        val password = findViewById<EditText>(R.id.password)
        browser = Browser(this, ::needsBaselineAvc) { library, message ->
            status.text = message
            status.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
            if (!browser.restoring && (library !== current || library == null && login.visibility != View.VISIBLE)) {
                current = library
                server.text.clear()
                port.text.clear()
                name.text.clear()
                password.text.clear()
                display(library)
            }
        }
        findViewById<View>(R.id.submit).setOnClickListener {
            browser.login(server.text.toString(), name.text.toString(), password.text.toString(), port.text.toString())
        }
        findViewById<View>(R.id.accounts).setOnClickListener { browser.chooseAccount() }
        findViewById<View>(R.id.local).setOnClickListener { browser.localMedia() }
        findViewById<View>(R.id.scan).setOnClickListener { browser.phoneSetup() }
        findViewById<View>(R.id.account).setOnClickListener { browser.chooseAccount() }
        browser.restore()
    }

    private fun buttons(container: Int, actions: List<Pair<String, () -> Unit>>,
                        headings: Map<Int, String> = emptyMap()): LinearLayout {
        val row = findViewById<LinearLayout>(container)
        row.removeAllViews()
        val unit = resources.displayMetrics.density
        val settings = container == R.id.settings
        for ((index, entry) in actions.withIndex()) {
            headings[index]?.let { title ->
                row.addView(TextView(this).apply {
                    text = title
                    textSize = 15f
                    setTextColor(0xFFB8CBDC.toInt())
                    setPadding((12 * unit).toInt(), (14 * unit).toInt(), 0, 0)
                })
            }
            val (label, action) = entry
            val button = TextView(this).apply {
                tag = index
                text = label
                setBackgroundResource(R.drawable.focus)
                setTextColor(-1)
                textSize = 16f
                isSelected = container == R.id.nav && label == current?.section
                gravity = if (settings) Gravity.CENTER_VERTICAL else Gravity.CENTER
                val padding = (12 * unit).toInt()
                setPadding(padding, 0, padding, 0)
                isFocusable = true
                if (container != R.id.nav && container != R.id.rows) setOnFocusChangeListener { _, focused ->
                    if (focused) current?.let {
                        it.actionIndex = index
                        it.cardSelected = false
                    }
                }
                setOnClickListener { action() }
            }
            row.addView(button, LinearLayout.LayoutParams(if (settings) -1 else -2, (40 * unit).toInt()).apply {
                setMargins((6 * unit).toInt(), (4 * unit).toInt(), 0, (4 * unit).toInt())
            })
        }
        return row
    }

    private fun display(library: Library?) {
        shelf.adapter = null
        if (library == null || library.images !== client) {
            homeSection = Section.Feature
            selectedIds.clear()
            images?.shutdown()
            images = null
            client = library?.images
        }
        val tools = findViewById<View>(R.id.tools)
        val settings = findViewById<View>(R.id.settingsScroll)
        settings.visibility = if (library?.query?.settings == true) View.VISIBLE else View.GONE
        if (library == null) {
            shelf.visibility = View.GONE
            tools.visibility = View.GONE
            login.visibility = View.VISIBLE
            server.requestFocusFromTouch()
            return
        }
        if (login.hasFocus()) login.clearFocus()
        login.visibility = View.GONE
        tools.visibility = View.VISIBLE
        val loader = images ?: Picasso.Builder(this).downloader(OkHttp3Downloader(library.images))
            .memoryCache(com.squareup.picasso.LruCache(6 * 1024 * 1024)).defaultBitmapConfig(Bitmap.Config.RGB_565).build()
        images = loader
        val query = library.query
        val nav = buttons(R.id.nav, browser.navigation())
        if (query.resources) {
            findViewById<View>(R.id.feature).visibility = View.GONE
            findViewById<View>(R.id.rowScroll).visibility = View.GONE
            findViewById<View>(R.id.shelf).visibility = View.GONE
            findViewById<View>(R.id.actionScroll).visibility = View.VISIBLE
            findViewById<TextView>(R.id.heading).text = "资源库"
            findViewById<TextView>(R.id.description).text = "选择要使用的服务器资源，或进入管理资源"
            findViewById<ImageView>(R.id.cover).visibility = View.GONE
            val cards = browser.resourceCards()
            val choices = cards.map { card ->
                (if (card.active) "✓  ${card.title}\n${card.subtitle}" else "${card.title}\n${card.subtitle}") to {
                    browser.selectResourceFromUi(card.id)
                }
            } + listOf("管理资源\n添加、编辑或移除服务器" to { browser.manageAccounts() })
            buttons(R.id.actions, choices)
            findViewById<View>(R.id.actions).requestFocus()
            return
        }
        if (query.folderPicker) {
            findViewById<View>(R.id.feature).visibility = View.GONE
            findViewById<View>(R.id.rowScroll).visibility = View.GONE
            findViewById<View>(R.id.shelf).visibility = View.GONE
            findViewById<View>(R.id.actionScroll).visibility = View.VISIBLE
            findViewById<TextView>(R.id.heading).text = "我的媒体库"
            findViewById<TextView>(R.id.description).text = "选择要浏览的媒体库"
            findViewById<ImageView>(R.id.cover).visibility = View.GONE
            val choices = listOf("全部媒体" to { browser.openFolder("", "全部媒体") }) +
                browser.mediaFolders().map { folder -> folder.name to { browser.openFolder(folder.id, folder.name) } }
            buttons(R.id.actions, choices)
            findViewById<View>(R.id.actions).requestFocus()
            return
        }
        findViewById<View>(R.id.actionScroll).visibility = if (query.settings || query.home) View.GONE else View.VISIBLE
        val item = library.item
        val episodes = item?.series == true || query.seriesId != null
        val headings = mutableMapOf<Int, String>()
        val options = if (query.settings) {
            val rows = mutableListOf<Pair<String, () -> Unit>>()
            for ((group, entries) in browser.settings(library)) {
                headings[rows.size] = group
                rows.addAll(entries)
            }
            rows
        } else browser.actions(library).toMutableList()
        if (episodes) {
            val modes = listOf("剧照", "列表", "数字")
            options.add(minOf(2, options.size), "选集样式 · ${modes[episodeLayout]}" to {
                episodeLayout = (episodeLayout + 1) % modes.size
                display(library)
            })
        }
        val actions = buttons(if (query.settings) R.id.settings else R.id.actions, options, headings)
        val account = library.server.account
        val source = findViewById<TextView>(R.id.source)
        val avatar = findViewById<ImageView>(R.id.avatar)
        val icon = if (account.jellyfin) R.drawable.jellyfin else R.drawable.emby
        source.text = account.displayName
        avatar.setImageResource(icon)
        requests.execute {
            val name = library.server.homeName
            val url = library.server.homeAvatar
            runOnUiThread {
                if (current !== library || isDestroyed) return@runOnUiThread
                source.text = name
                if (url != null) loader.load(url).resize(64, 64).centerCrop().placeholder(icon).error(icon).into(avatar)
            }
        }
        val cover = findViewById<ImageView>(R.id.cover)
        val detail = item != null && !episodes
        val density = resources.displayMetrics.density
        val heightDp = resources.configuration.screenHeightDp
        findViewById<View>(R.id.feature).minimumHeight = when {
            detail -> (heightDp * density * 0.58f).toInt()
            query.home -> (114 * density).toInt()
            else -> 0
        }
        val heading = findViewById<TextView>(R.id.heading)
        heading.maxLines = if (detail) 2 else 1
        heading.textSize = if (detail) 28f else 22f
        cover.layoutParams = cover.layoutParams.apply {
            width = ((if (detail) 256 else 160) * density).toInt()
            height = ((if (detail) 180 else 90) * density).toInt()
        }
        fun preview(video: Video?) {
            loader.cancelRequest(cover)
            cover.visibility = View.GONE
            if (video != null) {
                val image = loader.load(video.background ?: video.poster).resize(if (detail) 512 else 320, if (detail) 360 else 180)
                if (video.background != null) image.centerCrop() else image.centerInside()
                image.into(cover, object : com.squareup.picasso.Callback {
                    override fun onSuccess() { cover.visibility = View.VISIBLE }
                    override fun onError(error: Exception) { cover.visibility = View.GONE }
                })
            }
            heading.text = video?.title ?: if (library.videos.isEmpty() || query.settings) query.title
                else "${query.title}    ·    ${query.offset + 1}–${query.offset + library.videos.size} / ${library.page.total}"
            findViewById<TextView>(R.id.description).apply {
                maxLines = if (detail) ((heightDp - 230) / 21).coerceIn(3, 9) else 3
                text = when {
                    video != null -> listOf(video.metadata, video.credits.take(2).joinToString("    "), video.overview)
                        .filter { it.isNotBlank() }.joinToString("\n")
                    query.settings -> "${account.name}   ·   ${account.displayName}"
                    else -> ""
                }
                visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            }
        }
        val rowScroll = findViewById<View>(R.id.rowScroll)
        rowScroll.visibility = if (query.home) View.VISIBLE else View.GONE
        val wide = episodes || query.type == "Episode" || query.resume || query.airDate != null
        fun showCards(videos: List<Video>, landscape: Boolean, start: Int, restore: Boolean = false) {
            val mode = if (episodes) episodeLayout else 0
            val width = when (mode) {
                1 -> 280
                2 -> 78
                else -> if (landscape) 209 else 145
            }
            val config = resources.configuration
            val columns = (config.screenWidthDp / width).coerceIn(2, 12)
            val height = if (mode != 0) 64 else (if (landscape) 158 else 214)
                .coerceAtMost((config.screenHeightDp - 260).coerceAtLeast(106))
            val saved = if (query.home) videos.indexOfFirst { it.id == selectedIds[homeSection] } else -1
            val index = if (saved >= 0) saved else start.coerceIn(0, videos.lastIndex.coerceAtLeast(0))
            preview(item ?: videos.getOrNull(index)?.takeIf { query.home })
            shelf.layoutManager = GridLayoutManager(this, columns)
            shelf.visibility = if (videos.isEmpty()) View.GONE else View.VISIBLE
            shelf.adapter = Videos(videos, loader, landscape, (height * resources.displayMetrics.density).toInt(), mode, {
                if (query.home) {
                    preview(videos[it])
                    selectedIds[homeSection] = videos[it].id
                    library.row = if (homeSection == Section.Resume) 1 else 0
                }
                library.focus = it
                library.cardSelected = true
            }, { video ->
                if (episodes) browser.playDetail(library, video, null) else browser.select(video)
            })
            shelf.scrollToPosition(index)
            if (restore && videos.isNotEmpty()) {
                val request = shelfRequest
                shelf.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                        shelf.removeOnLayoutChangeListener(this)
                        if (current === library && request == shelfRequest && library.cardSelected) {
                            shelf.layoutManager?.findViewByPosition(index)?.requestFocus()
                        }
                    }
                })
            }
        }
        val index = if (query.home && homeSection == Section.Feature) {
            library.videos.indexOfFirst { it.id == selectedIds[homeSection] }.coerceAtLeast(0)
        } else library.focus
        if (query.home) {
            val rows = browser.homeRows
            val sections = listOf(Section.Feature) + rows.order.filter(rows::visible) + Section.More
            if (homeSection !in sections) homeSection = Section.Feature
            val tabs = findViewById<LinearLayout>(R.id.rows)
            fun open(row: Section, restore: Boolean) {
                homeSection = row
                val request = ++shelfRequest
                for (i in sections.indices) tabs.getChildAt(i).isSelected = sections[i] == row
                status.visibility = View.GONE
                if (row == Section.Feature) {
                    showCards(library.videos, false, 0)
                    return
                }
                shelf.visibility = View.GONE
                browser.loadShelf(library, row) { result ->
                    if (current !== library || request != shelfRequest || isDestroyed) return@loadShelf
                    val videos = result.getOrDefault(emptyList())
                    showCards(videos, row.wide, 0, restore)
                    status.visibility = if (videos.isEmpty()) View.VISIBLE else View.GONE
                    status.text = result.exceptionOrNull()?.let(::failureMessage) ?: "暂无${row.title}"
                }
            }
            buttons(R.id.rows, sections.map { row -> row.title to {
                when (row) {
                    Section.Libraries -> browser.openLibraries()
                    Section.More -> browser.homeShortcuts(library)
                    else -> open(row, false)
                }
            } })
            open(homeSection, library.cardSelected && homeSection in selectedIds)
        } else showCards(library.videos, wide, index)
        // 列表完成布局后才能按原位置找到实际卡片，尤其是冷启动和跨页返回。
        tools.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                tools.viewTreeObserver.removeOnPreDrawListener(this)
                if (library !== current) return true
                val card = shelf.layoutManager?.findViewByPosition(index)
                val action: View? = actions.findViewWithTag<View>(library.actionIndex) ?: actions.findViewWithTag<View>(0)
                val target = when {
                    query.home && homeSection !in selectedIds -> nav.getChildAt(0)
                    library.cardSelected -> card ?: action
                    else -> action ?: card
                }
                val initial = target ?: findViewById<LinearLayout>(R.id.nav).getChildAt(0)
                initial.isFocusableInTouchMode = true
                initial.requestFocus()
                return true
            }
        })
    }

    @Deprecated("兼容 API 17 的返回键入口")
    override fun onBackPressed() = browser.back()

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
        images?.shutdown()
        super.onDestroy()
    }
}
