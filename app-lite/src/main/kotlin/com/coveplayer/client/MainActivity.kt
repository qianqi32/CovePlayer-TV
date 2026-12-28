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
import com.coveplayer.core.Folder
import com.coveplayer.core.Video
import com.coveplayer.tv.lite.R
import com.squareup.picasso.OkHttp3Downloader
import com.squareup.picasso.Picasso
import okhttp3.Cache

class MainActivity : Activity(), LocalPosterPresenter {
    override fun poster(view: android.widget.ImageView, url: String?) {
        val loader = Picasso.get()
        loader.cancelRequest(view)
        view.setImageDrawable(null)
        if (!url.isNullOrBlank()) loader.load(url).fit().centerCrop().into(view)
    }

    private lateinit var browser: Browser
    private var current: Library? = null
    private lateinit var status: TextView
    private lateinit var login: View
    private lateinit var shelf: RecyclerView
    private lateinit var server: EditText
    private var client: okhttp3.OkHttpClient? = null
    private var images: Picasso? = null
    private val posterCache by lazy { Cache(cacheDir.resolve("poster-images"), 64L * 1024 * 1024) }
    private val posterMemory = com.squareup.picasso.LruCache(6 * 1024 * 1024)
    private var homeSectionKey = Section.Feature.name
    private val selectedIndices = mutableMapOf<String, Int>()
    private val selectedIds = mutableMapOf<String, String>()
    private var homeFolders = emptyList<Folder>()
    private var episodeLayout = 0
    private var shelfRequest = 0
    private var previewVideo: Video? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        status = findViewById(R.id.status)
        login = findViewById(R.id.login)
        login.visibility = View.GONE
        shelf = findViewById(R.id.shelf)
        server = findViewById(R.id.server)
        val alias = findViewById<EditText>(R.id.alias)
        val name = findViewById<EditText>(R.id.name)
        val password = findViewById<EditText>(R.id.password)
        val feedback = findViewById<TextView>(R.id.loginMessage)
        val accounts = findViewById<TextView>(R.id.accounts)
        val submit = findViewById<View>(R.id.submit)
        browser = Browser(this, ::needsBaselineAvc) { library, message ->
            val form = !browser.restoring && (library == null || browser.addingServer)
            status.text = message
            status.visibility = if (message.isEmpty() || form) View.GONE else View.VISIBLE
            if (form) {
                accounts.text = if (browser.addingServer) "取消" else "已保存账号"
                findViewById<View>(R.id.firstTools).visibility = if (browser.addingServer) View.GONE else View.VISIBLE
                feedback.text = message
                feedback.setTextColor(if (message.startsWith("正在") || message.startsWith("✓")) TvDesign.TEXT else TvDesign.DANGER)
                if (login.visibility != View.VISIBLE) {
                    if (library == null) {
                        current = null
                        display(null)
                    } else {
                        for (id in listOf(R.id.tools, R.id.settingsScroll, R.id.shelf)) findViewById<View>(id).visibility = View.GONE
                        login.visibility = View.VISIBLE
                        server.requestFocusFromTouch()
                    }
                }
            } else if (!browser.restoring && (library !== current || login.visibility == View.VISIBLE)) {
                current = library
                listOf(server, name, password, alias).forEach { it.text.clear() }
                display(library)
            }
        }
        val form = browser.serverForm
        val label = findViewById<TextView>(R.id.serverLabel)
        val network = findViewById<View>(R.id.networkCard)
        label.text = "服务器地址   HTTPS"
        val watcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (login.visibility == View.VISIBLE) browser.cancelLoading()
                label.text = "服务器地址   " + form.protocol(server.text.toString())
                feedback.text = ""
            }
        }
        listOf(server, name, password, alias).forEach { it.addTextChangedListener(watcher) }
        form.bind({ scan ->
            findViewById<ImageView>(R.id.loginCode).setImageBitmap(scan.code)
            findViewById<TextView>(R.id.loginScan).text = listOf(scan.origin, scan.pairCode.takeIf { it.isNotEmpty() }?.let { "配对码 $it" }.orEmpty(), scan.message).filter { it.isNotEmpty() }.joinToString("\n")
            network.visibility = if (scan.multiple) View.VISIBLE else View.GONE
        }) { address, account ->
            server.setText(address)
            name.setText(account?.name.orEmpty())
            password.setText(account?.password.orEmpty())
            alias.setText(account?.alias.orEmpty())
            (if (account == null) name else submit).requestFocusFromTouch()
        }
        submit.setOnClickListener { browser.login(server.text.toString(), name.text.toString(), password.text.toString(), alias.text.toString()) }
        accounts.setOnClickListener { if (browser.addingServer) browser.back() else browser.chooseAccount() }
        findViewById<View>(R.id.probe).setOnClickListener { browser.probe(server.text.toString()) }
        findViewById<View>(R.id.findServers).setOnClickListener { browser.findServers() }
        findViewById<View>(R.id.restoreServers).setOnClickListener { browser.restoreServers() }
        findViewById<View>(R.id.local).setOnClickListener { browser.localMedia() }
        findViewById<View>(R.id.discover).setOnClickListener { browser.tmdbDiscovery() }
        findViewById<View>(R.id.scan).setOnClickListener { form.refresh() }
        network.setOnClickListener { form.refresh(next = true) }
        findViewById<View>(R.id.account).setOnClickListener { browser.chooseAccount() }
        findViewById<View>(R.id.feature).setOnClickListener {
            val target = previewVideo
            if (current?.query?.home == true && target != null) browser.select(target)
        }
        browser.restore(recreated = savedInstanceState != null)
    }

    override fun onUserLeaveHint() {
        if (!browser.enterPictureInPicture()) super.onUserLeaveHint()
    }

    private fun buttons(container: Int, actions: List<Pair<String, () -> Unit>>): LinearLayout {
        val row = findViewById<LinearLayout>(container)
        row.removeAllViews()
        val unit = resources.displayMetrics.density
        val isNav = container == R.id.nav
        val isRowTab = container == R.id.rows
        for ((index, entry) in actions.withIndex()) {
            val (label, action) = entry
            val isPrimary = container == R.id.actions && index == 0 && current?.item != null
            val selected = isNav && label == current?.section
            val button = TextView(this).apply {
                tag = index
                text = label
                isSelected = selected
                setBackgroundResource(
                    when {
                        isNav -> R.drawable.bg_nav_item
                        isRowTab -> R.drawable.bg_tab_item
                        isPrimary -> R.drawable.bg_button_primary
                        else -> R.drawable.bg_button
                    }
                )
                TvDesign.setElevationCompat(this, if (isNav || isRowTab) 0f else 1.5f * unit)
                fun syncText(focused: Boolean) {
                    setTextColor(
                        when {
                            focused -> TvDesign.ON_FOCUS
                            isPrimary -> TvDesign.ON_PRIMARY
                            isSelected -> TvDesign.TEXT
                            isNav || isRowTab -> TvDesign.TEXT_SECONDARY
                            else -> TvDesign.TEXT
                        }
                    )
                }
                syncText(false)
                textSize = if (isNav || isRowTab) 13f else 14f
                if (isPrimary || selected) setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                val padding = ((if (isNav || isRowTab) 12 else 14) * unit).toInt()
                setPadding(padding, 0, padding, 0)
                isFocusable = true
                setOnFocusChangeListener { _, focused ->
                    syncText(focused)
                    if (focused && container != R.id.nav && container != R.id.rows) current?.let {
                        it.actionIndex = index
                        it.cardSelected = false
                    }
                }
                setOnClickListener { action() }
            }
            val heightDp = when {
                isNav -> 32
                isRowTab -> 30
                else -> 36
            }
            row.addView(button, LinearLayout.LayoutParams(-2, (heightDp * unit).toInt()).apply {
                setMargins(if (index == 0) 0 else (6 * unit).toInt(), (2 * unit).toInt(), 0, (2 * unit).toInt())
            })
        }
        return row
    }

    private fun display(library: Library?) {
        shelf.adapter = null
        if (library == null || library.images !== client) {
            homeSectionKey = Section.Feature.name
            selectedIndices.clear()
            selectedIds.clear()
            homeFolders = emptyList()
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
        val imageClient = library.images.newBuilder()
            .cache(posterCache)
            .build()
        val loader = images ?: Picasso.Builder(this).downloader(OkHttp3Downloader(imageClient))
            .memoryCache(posterMemory).defaultBitmapConfig(Bitmap.Config.RGB_565).build()
        images = loader
        browser.clearPosters = { posterCache.evictAll(); posterMemory.clear() }
        val query = library.query
        val nav = buttons(R.id.nav, browser.navigation())
        if (query.settings) {
            for (id in listOf(R.id.feature, R.id.rowScroll, R.id.actionScroll, R.id.shelf)) {
                findViewById<View>(id).visibility = View.GONE
            }
            val account = library.server.account
            findViewById<TextView>(R.id.source).text = account.displayName
            findViewById<ImageView>(R.id.avatar).setImageResource(if (account.jellyfin) R.drawable.jellyfin else R.drawable.emby)
            showSettings(library, browser.settings(library))
            return
        }
        if (query.resources || query.folderPicker) {
            val featureView = findViewById<View>(R.id.feature)
            featureView.visibility = View.VISIBLE
            featureView.minimumHeight = 0
            findViewById<View>(R.id.rowScroll).visibility = View.GONE
            findViewById<View>(R.id.actionScroll).visibility = View.GONE
            findViewById<ImageView>(R.id.cover).visibility = View.GONE
            val heading = findViewById<TextView>(R.id.heading)
            val desc = findViewById<TextView>(R.id.description)
            heading.maxLines = 1
            heading.textSize = 20f
            desc.visibility = View.VISIBLE
            val account = library.server.account
            findViewById<TextView>(R.id.source).text = account.displayName
            findViewById<ImageView>(R.id.avatar).setImageResource(if (account.jellyfin) R.drawable.jellyfin else R.drawable.emby)

            data class GridCard(val title: String, val subtitle: String, val meta: String, val active: Boolean, val image: String? = null, val resourceId: String? = null, val onClick: () -> Unit)
            val isFolderPicker = query.folderPicker
            val gridItems = if (query.resources) {
                heading.text = "资源库"
                desc.text = "点击切换服务器  ·  长按或点击当前卡片可编辑/删除"
                browser.resourceCards().map { card ->
                    GridCard(card.title, card.subtitle, card.address, card.active, resourceId = card.id) {
                        if (card.active) browser.editServerCard(card.id, card.title)
                        else browser.selectResourceFromUi(card.id)
                    }
                } + listOf(GridCard("＋  添加服务器", "扫码或手动登录", "", false) { browser.addServer() },
                    GridCard("管理资源", "账号、代理与隐藏空间", "", false) { browser.manageAccounts() })
            } else {
                heading.text = "我的媒体库"
                desc.text = "选择要浏览的媒体库"
                listOf(GridCard("全部媒体", "浏览当前服务器全部内容", "", false) { browser.openFolder("", "全部媒体") }) +
                    browser.mediaFolders().map { folder ->
                        GridCard(folder.name, "媒体库", "", false, folder.image) { browser.openFolder(folder.id, folder.name, folder.collectionType) }
                    }
            }
            val density = resources.displayMetrics.density
            val columns = (resources.configuration.screenWidthDp / 220).coerceIn(2, 4)
            shelf.layoutManager = GridLayoutManager(this, columns)
            shelf.visibility = View.VISIBLE
            shelf.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount() = gridItems.size
                override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    val card = LinearLayout(parent.context).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_VERTICAL
                        val pad = if (isFolderPicker) (8 * density).toInt() else (14 * density).toInt()
                        setPadding(pad, pad, pad, pad)
                        isFocusable = true
                        setBackgroundResource(R.drawable.bg_card)
                        val cardHeight = if (isFolderPicker) (152 * density).toInt() else (98 * density).toInt()
                        layoutParams = RecyclerView.LayoutParams(-1, cardHeight).apply {
                            val m = (6 * density).toInt()
                            setMargins(m, m, m, m)
                        }
                        if (isFolderPicker) {
                            addView(ImageView(parent.context).apply {
                                id = R.id.cover
                                scaleType = ImageView.ScaleType.CENTER_CROP
                                setBackgroundResource(R.drawable.bg_feature)
                            }, LinearLayout.LayoutParams(-1, (96 * density).toInt()).apply {
                                bottomMargin = (6 * density).toInt()
                            })
                        }
                        addView(TextView(parent.context).apply {
                            id = R.id.title
                            textSize = if (isFolderPicker) 14f else 15f
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        })
                        addView(TextView(parent.context).apply {
                            id = R.id.description
                            textSize = 12f
                            setPadding(0, (3 * density).toInt(), 0, 0)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        })
                        addView(TextView(parent.context).apply {
                            id = R.id.status
                            textSize = 11f
                            setPadding(0, (3 * density).toInt(), 0, 0)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        })
                    }
                    return object : RecyclerView.ViewHolder(card) {}
                }
                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                    val item = gridItems[position]
                    val card = holder.itemView
                    card.isSelected = item.active
                    if (isFolderPicker) {
                        val coverV = card.findViewById<ImageView>(R.id.cover)
                        if (coverV != null) {
                            loader.cancelRequest(coverV)
                            if (item.image != null) {
                                loader.load(item.image).resize(384, 216).centerCrop()
                                    .placeholder(R.drawable.bg_feature).error(R.drawable.bg_feature).into(coverV)
                            } else {
                                coverV.setImageResource(R.drawable.bg_feature)
                            }
                        }
                    }
                    val titleV = card.findViewById<TextView>(R.id.title)
                    val subV = card.findViewById<TextView>(R.id.description)
                    val metaV = card.findViewById<TextView>(R.id.status)
                    titleV.text = if (item.active) "●  ${item.title}" else item.title
                    titleV.setTextColor(if (item.active) TvDesign.SUCCESS else TvDesign.TEXT)
                    subV.text = item.subtitle
                    subV.setTextColor(TvDesign.TEXT_SECONDARY)
                    subV.visibility = if (isFolderPicker) View.GONE else View.VISIBLE
                    metaV.text = item.meta
                    metaV.visibility = if (item.meta.isEmpty()) View.GONE else View.VISIBLE
                    metaV.setTextColor(TvDesign.TEXT_MUTED)
                    card.setOnFocusChangeListener { v, focused ->
                        titleV.setTextColor(if (focused) TvDesign.TEXT else if (item.active) TvDesign.SUCCESS else TvDesign.TEXT)
                        v.animate().scaleX(if (focused) 1.03f else 1f).scaleY(if (focused) 1.03f else 1f)
                            .setDuration(TvDesign.ANIM_FOCUS_MS.toLong()).start()
                    }
                    card.setOnClickListener { item.onClick() }
                    val resId = item.resourceId
                    if (resId != null) {
                        card.setOnLongClickListener {
                            browser.editServerCard(resId, item.title)
                            true
                        }
                    } else {
                        card.setOnLongClickListener(null)
                    }
                }
            }
            shelf.post {
                if (!shelf.isInTouchMode) shelf.layoutManager?.findViewByPosition(0)?.requestFocus()
            }
            return
        }
        findViewById<View>(R.id.feature).visibility = View.VISIBLE
        findViewById<View>(R.id.actionScroll).visibility = if (query.home) View.GONE else View.VISIBLE
        val item = library.item
        val episodes = item?.series == true || query.seriesId != null
        val options = browser.actions(library).toMutableList()
        if (episodes) {
            val modes = listOf("剧照", "列表", "数字")
            options.add(minOf(2, options.size), "选集样式 · ${modes[episodeLayout]}" to {
                episodeLayout = (episodeLayout + 1) % modes.size
                display(library)
            })
        }
        val actions = buttons(R.id.actions, options)
        val account = library.server.account
        val source = findViewById<TextView>(R.id.source)
        val avatar = findViewById<ImageView>(R.id.avatar)
        val icon = if (account.jellyfin) R.drawable.jellyfin else R.drawable.emby
        source.text = account.displayName
        avatar.setImageResource(icon)
        requests.execute {
            val name = library.server.homeName
            if (name.isNotBlank() && name != account.serverName) {
                browser.cacheServerName(account.deviceId, name)
            }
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
            query.home -> (120 * density).toInt()
            else -> 0
        }
        val heading = findViewById<TextView>(R.id.heading)
        heading.maxLines = if (detail) 2 else 1
        heading.textSize = if (detail) 28f else 19f
        cover.layoutParams = cover.layoutParams.apply {
            width = ((if (detail) 256 else 192) * density).toInt()
            height = ((if (detail) 160 else 108) * density).toInt()
        }
        fun preview(video: Video?) {
            previewVideo = video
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
            heading.text = video?.title ?: if (library.videos.isEmpty()) query.title
                else "${query.title}    ·    ${query.offset + 1}–${query.offset + library.videos.size} / ${library.page.total}"
            findViewById<TextView>(R.id.description).apply {
                maxLines = if (detail) ((heightDp - 230) / 21).coerceIn(3, 9) else 3
                text = when {
                    video != null -> listOf(video.metadata, video.credits.take(2).joinToString("    "), video.overview)
                        .filter { it.isNotBlank() }.joinToString("\n")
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
            val columns = (config.screenWidthDp / (width * if (mode == 0) browser.cardScale else 1.0)).toInt().coerceIn(2, 12)
            val height = if (mode != 0) 64 else (if (landscape) 158 else 214)
                .coerceAtMost((config.screenHeightDp - 260).coerceAtLeast(106))
            val saved = if (query.home) videos.indexOfFirst { it.id == selectedIds[homeSectionKey] } else -1
            val fallback = if (query.home) selectedIndices[homeSectionKey] ?: start else start
            val index = if (saved >= 0) saved else fallback.coerceIn(0, videos.lastIndex.coerceAtLeast(0))
            preview(item ?: videos.getOrNull(index)?.takeIf { query.home })
            shelf.layoutManager = GridLayoutManager(this, columns)
            shelf.visibility = if (videos.isEmpty()) View.GONE else View.VISIBLE
            shelf.adapter = Videos(videos, loader, landscape, (height * resources.displayMetrics.density).toInt(), mode, {
                if (query.home) {
                    preview(videos[it])
                    selectedIndices[homeSectionKey] = it
                    selectedIds[homeSectionKey] = videos[it].id
                    library.row = if (homeSectionKey == Section.Resume.name) 1 else 0
                }
                library.focus = it
                library.cardSelected = true
            }, { video ->
                if (episodes) browser.playDetail(library, video, null)
                else browser.openPoster(library, video, query.home && homeSectionKey == Section.Resume.name)
            }, { if (episodes) browser.episodeVersions(library, it) else browser.showPosterActions(library, it) })
            shelf.scrollToPosition(index)
            if (restore && videos.isNotEmpty()) {
                val request = shelfRequest
                var focusAttempts = 0
                shelf.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                        shelf.removeOnLayoutChangeListener(this)
                        if (current === library && request == shelfRequest && library.cardSelected) {
                            fun retryFocus() {
                                if (current !== library || request != shelfRequest || !library.cardSelected) return
                                val target = shelf.layoutManager?.findViewByPosition(index)
                                if (target != null) target.requestFocus()
                                else if (focusAttempts++ < 3) shelf.post(::retryFocus)
                            }
                            retryFocus()
                        }
                    }
                })
            }
        }
        val index = if (query.home && homeSectionKey == Section.Feature.name) {
            library.videos.indexOfFirst { it.id == selectedIds[homeSectionKey] }.takeIf { it >= 0 }
                ?: (selectedIndices[homeSectionKey] ?: 0).coerceAtMost(library.videos.lastIndex.coerceAtLeast(0))
        } else library.focus
        if (query.home) {
            data class HomeTab(val key: String, val title: String, val section: Section? = null, val folder: Folder? = null)
            val rows = browser.homeRows
            val order = rows.order.filter(rows::visible)
            var pendingTab: Runnable? = null
            val tabsView = findViewById<LinearLayout>(R.id.rows)
            var items = emptyList<HomeTab>()
            fun buildTabs(): List<HomeTab> = buildList {
                add(HomeTab(Section.Feature.name, Section.Feature.title, section = Section.Feature))
                for (row in order) {
                    if (row == Section.LibraryShelves) {
                        homeFolders.filter { folderItemTypes(it.collectionType) != null }.forEach { folder ->
                            add(HomeTab("folder:${folder.id}", folder.name, folder = folder))
                        }
                    } else add(HomeTab(row.name, row.title, section = row))
                }
                add(HomeTab(Section.More.name, Section.More.title, section = Section.More))
            }
            fun highlightTabs() {
                for (i in items.indices) {
                    val child = tabsView.getChildAt(i) as? TextView ?: continue
                    val selectedTab = items[i].key == homeSectionKey
                    child.isSelected = selectedTab
                    child.setTypeface(null, if (selectedTab || child.isFocused) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                    child.setTextColor(
                        when {
                            child.isFocused -> TvDesign.ON_FOCUS
                            selectedTab -> TvDesign.TEXT
                            else -> TvDesign.TEXT_SECONDARY
                        }
                    )
                }
            }
            fun openTab(tab: HomeTab, restore: Boolean) {
                homeSectionKey = tab.key
                val request = ++shelfRequest
                highlightTabs()
                status.visibility = View.GONE
                val folder = tab.folder
                if (folder != null) {
                    shelf.visibility = View.GONE
                    browser.loadFolderShelf(library, folder) { result ->
                        if (current !== library || request != shelfRequest || isDestroyed) return@loadFolderShelf
                        val videos = result.getOrDefault(emptyList())
                        showCards(videos, false, 0, restore)
                        status.visibility = if (videos.isEmpty()) View.VISIBLE else View.GONE
                        status.text = result.exceptionOrNull()?.let(::failureMessage) ?: "暂无${folder.name}"
                    }
                    return
                }
                val row = tab.section ?: Section.Feature
                if (row == Section.Resume && browser.aggregateResume) {
                    browser.aggregate(com.coveplayer.core.Query("继续观看", resume = true))
                    return
                }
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
            fun renderTabs() {
                items = buildTabs()
                buttons(R.id.rows, items.map { tab -> tab.title to {
                    pendingTab?.let { tabsView.removeCallbacks(it) }
                    when (tab.section) {
                        Section.Libraries -> browser.openLibraries()
                        Section.More -> browser.homeShortcuts(library)
                        else -> {
                            val task = Runnable { if (current === library && !isDestroyed) openTab(tab, false) }
                            pendingTab = task
                            tabsView.postDelayed(task, 100)
                            Unit
                        }
                    }
                } })
                highlightTabs()
            }
            renderTabs()
            val selected = items.firstOrNull { it.key == homeSectionKey } ?: items.first()
            openTab(selected, library.cardSelected && selected.key in selectedIds)
            if (Section.LibraryShelves in order) {
                browser.loadHomeFolders(library) { folders ->
                    if (current !== library || isDestroyed) return@loadHomeFolders
                    if (folders != homeFolders) {
                        homeFolders = folders
                        renderTabs()
                    }
                }
            }
        } else showCards(library.videos, wide, index)
        // 列表完成布局后才能按原位置找到实际卡片，尤其是冷启动和跨页返回。
        tools.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                tools.viewTreeObserver.removeOnPreDrawListener(this)
                if (library !== current) return true
                val card = shelf.layoutManager?.findViewByPosition(index)
                val action: View? = actions.findViewWithTag<View>(library.actionIndex) ?: actions.findViewWithTag<View>(0)
                val target = when {
                    query.home && homeSectionKey !in selectedIds -> nav.getChildAt(0)
                    library.cardSelected -> card ?: action
                    else -> action ?: card
                }
                val initial = target ?: findViewById<LinearLayout>(R.id.nav).getChildAt(0)
                if (!initial.isInTouchMode) initial.requestFocus()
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

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        browser.receiveTvIntent(intent)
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
