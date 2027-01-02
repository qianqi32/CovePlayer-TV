package com.coveplayer.client

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.net.Uri
import android.graphics.drawable.GradientDrawable
import android.os.CountDownTimer
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.AutoCompleteTextView
import android.widget.ArrayAdapter
import com.coveplayer.core.Folder
import com.coveplayer.core.Person
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.coveplayer.core.Query
import com.coveplayer.core.Server
import com.coveplayer.core.ServerError
import com.coveplayer.core.Video
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

private const val EXPORT_PREFERENCES = 715
private const val IMPORT_BACKUP = 716
private const val EXPORT_WITH_MEDIA = 717
private const val IMPORT_ACCOUNTS = 718
private const val EXPORT_ACCOUNTS = 719
private const val INSTALL_PERMISSION = 720

class Browser(
    private val activity: Activity,
    private val baselineOnly: () -> Boolean,
    private val castSender: CastSender? = null,
    private val fullScreenSearch: Boolean = false,
    private val display: (Library?, String) -> Unit
) {
    data class ResourceCard(val id: String, val title: String, val subtitle: String,
                            val address: String, val jellyfin: Boolean, val active: Boolean)
    private var folderCards: List<com.coveplayer.core.Folder> = emptyList()

    fun mediaFolders(): List<com.coveplayer.core.Folder> = folderCards
    private val accounts = Accounts(activity.applicationContext)
    val aggregateResume get() = prefs.getBoolean("aggregateResume", false)
    val cardScale get() = when (prefs.getString("cardSize", "中")) { "大" -> 1.23; "小" -> 0.78; else -> 1.0 }
    private val network = activity.getSharedPreferences("network", Activity.MODE_PRIVATE)
    init {
        TrustedCertificates.load(activity)
        lanHttpEnabled = network.getBoolean("lanHttp", true)
        AppProxy.load(network)
        TvDiagnostics.install(activity)
    }
    private class Place(val query: Query, val row: Int, val index: Int, val id: String?, val card: Boolean, val action: Int)
    private val history = mutableListOf<Place>()
    private val queue = linkedMapOf<String, String>()
    private val services = CoveServices.get(activity)
    private val playbackDatabase = PlaybackDatabase.get(activity)
    private val legacy = playbackDatabase.preferences("playback")
    private val discoveredRoutes = mutableMapOf<String, List<com.coveplayer.core.DomainRoute>>()
    private var prefs = legacy
    private fun profile(id: String) = playbackDatabase.preferences("tracks-$id")
    private val homeTypes = mapOf("Movie,Series" to "最近添加", "Movie,Series,Episode" to "最近添加（含单集）",
        "Movie" to "最新电影", "Series" to "最新剧集", "Episode" to "最新单集")

    private fun home(id: String): Query {
        val settings = profile(id)
        val type = settings.getString("homeType", null)?.takeIf { it in homeTypes } ?: homeTypes.keys.first()
        return Query(homeTypes.getValue(type), home = true, type = type, showResume = settings.getBoolean("homeResume", true))
    }
    private val qualities = listOf("自动", "转码 · 6 Mbps", "转码 · 3 Mbps", "转码 · 1 Mbps")
    private val quality get() = prefs.getInt("quality", 0)
    private val autoNext get() = prefs.getBoolean("next", true)
    private var library: Library? = null
    internal var addingServer = false
        private set
    internal val serverForm = ServerForm { address, visit ->
        PhoneSetup(address, ::phoneState, ::phoneCommand, ::phoneUpload, onVisit = visit) {}
    }
    private val formVisible get() = !restoring && (library == null || addingServer)

    private fun render(current: Library?, message: String) {
        display(current, message)
        if (formVisible && visible) serverForm.start()
    }

    internal fun addServer() {
        if (busy) return
        cancelNavigation()
        closePhone()
        addingServer = library != null
        render(library, "")
    }

    internal fun restoreServers() {
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            choices("恢复服务器", listOf("选择 TV 或原版 V7 加密备份" to { pickBackup(IMPORT_ACCOUNTS) },
                "手机工作台上传加密备份" to ::phoneSetup, "批量导入账号" to ::importAccounts))
        } else importAccounts()
    }

    internal fun probe(address: String) {
        readMedia("正在测试连接…", {
            val base = com.coveplayer.core.HttpsOrigin.normalizeServerAddress(address, allowLanHttp = lanHttpEnabled)
            val server = Server(base, "", transport) { lanHttpEnabled }
            val start = android.os.SystemClock.elapsedRealtime()
            val info = atStage("测试连接") { server.publicInfo() }
            val elapsed = android.os.SystemClock.elapsedRealtime() - start
            val product = info.optString("ProductName")
            val type = when {
                product.contains("Jellyfin", true) -> "Jellyfin"
                product.contains("Emby", true) -> "Emby"
                product.contains("fnos", true) || "飞牛" in product -> "飞牛影视"
                info.optString("Id").isNotBlank() && info.optString("ServerName").isNotBlank() -> "类型未知"
                else -> throw ServerError("未识别到 Emby 或 Jellyfin 服务器")
            }
            "✓  $type · " + info.optString("ServerName").ifBlank { "未命名" } + " · $elapsed ms"
        }) { render(library, it) }
    }

    var restoring = true
        private set
    private var refreshDetail = false
    private var busy = false
    private var privacyGeneration = 0
    private data class TvEntry(val owner: String, val media: String, val resume: Boolean)
    private var pendingTv: TvEntry? = null
    private var openingTv: TvEntry? = null
    private var playingId: String? = null
    @Volatile private var remoteInput: EditText? = null
    private val browsing = Executors.newFixedThreadPool(if (activity.reducedMemory()) 2 else 3)
    private var navigationId = 0L
    private var loading: java.util.concurrent.Future<*>? = null
    private var detailWarm: java.util.concurrent.Future<*>? = null
    private var refreshing: java.util.concurrent.Future<*>? = null
    private var visible = false
    private var transitionJob: java.util.concurrent.Future<*>? = null
    private val playbackHost = PlaybackHost(onAbort = {
        menu?.dismiss()
        cancelNavigation()
        transitionJob?.let {
            it.cancel(true)
            transitionJob = null
            busy = false
        }
        if (visible) render(library, "")
    }) { previous -> if (player === previous) player = null }
    private var player: Dialog? = null
    private var menu: Dialog? = null
    private var remotePlayback: RemotePlayback? = null
    private var phoneSession: PhoneSetup? = null
    private var phoneResultServer: Server? = null
    private var phoneResults = emptyMap<String, Video>()
    private var dlna: DlnaRenderer? = null
    private val castController = DlnaController(activity, { castOrigin(it) }, ::launchCast)
    private var subtitleResult: ((Uri?) -> Unit)? = null
    private var backupOwner: String? = null

    init {
        playbackDatabase.migrateLegacyNamespaces()
    }

    private fun pickSubtitle(callback: (Uri?) -> Unit) {
        val intent = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        subtitleResult = callback
        try {
            activity.startActivityForResult(intent, 712)
        } catch (error: android.content.ActivityNotFoundException) {
            subtitleResult = null
            callback(null)
            information("外挂字幕", "电视上没有可用的文件选择器")
        }
    }

    private var pendingInstaller: Intent? = null

    private fun installUpdate(intent: Intent, requestPermission: Boolean) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
                if (!requestPermission) return information("更新未安装", "请在系统设置中允许 CovePlayer TV 安装未知应用")
                val settings = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse("package:" + activity.packageName))
                activity.startActivityForResult(settings, INSTALL_PERMISSION)
                pendingInstaller = intent
            } else activity.startActivity(intent)
        } catch (error: android.content.ActivityNotFoundException) {
            information("更新失败", "系统缺少安装器或安装授权页面，请检查系统设置")
        } catch (error: SecurityException) {
            information("更新失败", "系统禁止安装此应用，请检查安装权限")
        }
    }

    fun fileResult(code: Int, result: Int, data: Intent?) {
        if (code == INSTALL_PERMISSION) {
            val installer = pendingInstaller ?: return
            pendingInstaller = null
            activity.window.decorView.post { if (visible) installUpdate(installer, false) }
            return
        }
        if (code == EXPORT_ACCOUNTS) {
            backupOwner = null
            if (result != Activity.RESULT_OK) return
            val uri = data?.data ?: return information("迁移账号", "未获得文件地址")
            promptValue("为可见账号的登录会话设置迁移口令（至少 10 位）", true, false) { password ->
                if (password.length < 10) return@promptValue information("迁移账号", "口令至少 10 位")
                submit("正在加密账号…", {
                    val bytes = CovePreferences.exportSessions(accounts, password)
                    val output = activity.contentResolver.openOutputStream(uri, "wt") ?: throw ServerError("文件不可写")
                    output.use { it.write(bytes) }
                }, recover = { information("迁移失败", it) }) { information("迁移账号", "已导出加密文件，请在另一台电视选择批量迁移。") }
            }
            return
        }
        if (code in EXPORT_PREFERENCES..IMPORT_ACCOUNTS) {
            val owner = backupOwner
            backupOwner = null
            if (result != Activity.RESULT_OK) return
            val account = library?.server?.account
            if (code != IMPORT_ACCOUNTS && (account == null || owner != account.deviceId)) {
                return information("偏好备份", "账号已切换或页面已重建，请重新选择文件")
            }
            val uri = data?.data ?: return information("偏好备份", "未获得文件地址")
            if (code == IMPORT_BACKUP || code == IMPORT_ACCOUNTS) {
                submit("正在读取备份…", { ProfileBackup.readFile(activity.contentResolver, uri) },
                    recover = { information("读取失败", it) }) { restoreFile(it, code == IMPORT_ACCOUNTS) }
            } else {
                val settings = prefs
                val entries = if (code == EXPORT_WITH_MEDIA) queueEntries() else JSONArray()
                submit("正在导出…", {
                    ProfileBackup.writeFile(activity.contentResolver, uri, settings, account.takeIf { code == EXPORT_WITH_MEDIA }, entries)
                }, recover = { information("导出失败", it) }) { information("偏好备份", "已导出备份文件") }
            }
            return
        }
        if (code == 713 || code == 714) {
            val uri = data?.data ?: return
            if (result == Activity.RESULT_OK) {
                val persist = data.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0
                if (code == 714 && !persist) information("添加目录", "该文件管理器未提供长期访问权限")
                else openFile(uri, code == 714, persist)
            }
            return
        }
        if (code != 712) return
        val callback = subtitleResult ?: return
        subtitleResult = null
        callback(if (result == Activity.RESULT_OK) data?.data else null)
    }

    private fun inputText(title: String, accept: (String) -> Unit) {
        prompt(title, false, accept)
    }

    private fun prompt(title: String, secret: Boolean, accept: (String) -> Unit) {
        promptValue(title, secret, trim = true, accept)
    }

    private fun promptValue(title: String, secret: Boolean, trim: Boolean, accept: (String) -> Unit) {
        val input = EditText(activity).apply {
            setSingleLine()
            if (secret) {
                inputType = if (title.endsWith("PIN")) android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
                    else android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSaveEnabled = false
            }
        }
        panel(title, listOf("确定" to {
            val value = input.text.toString()
            input.text.clear()
            accept(if (trim) value.trim() else value)
        }), input = input)
    }

    private val mcpBridge by lazy {
        McpBridge(activity, accounts, { remotePlayback }, ::mcpPlay)
    }
    private val mcp by lazy { McpSettings(activity, mcpBridge) }
    internal fun openMcp() = mcp.show()

    private fun mcpPlay(owner: String, id: String, at: Long?) {
        val active = mcpBridge.openLibraryId { library?.server?.account?.deviceId }
        val target = if (active == owner) null else saved(owner)
        mcpBridge.open {
            check(visible && !busy && !accounts.hidden(owner))
            remotePlayback?.stop?.invoke()
            if (target != null) {
                accounts.select(target.server.account)
                switch(target)
            }
            val current = checkNotNull(library)
            check(current.server.account.deviceId == owner)
            episode(current, id, resumeAt = at)
        }
    }

    fun start() {
        mcp.start()
        playbackHost.closeExternal()
        visible = true
        if (formVisible) serverForm.start()
        if (network.getBoolean("dlnaEnabled", false) && lanHttpEnabled) startDlna()
        library?.server?.let(offline::retryPending)
        if (pendingTv != null) {
            refreshDetail = false
            openPendingTv()
        } else if (refreshDetail) {
            refreshDetail = false
            library?.let { browse(it.query, replace = true) }
        }
    }

    fun stop(destroy: Boolean = false) {
        library?.server?.clearPlaybackCache()
        if (destroy) mcp.stop()
        visible = false
        pendingTv = null
        openingTv = null
        playingId = null
        serverForm.stop()
        privacyGeneration++
        if (accounts.unlocked) lockSpace()
        detailWarm?.cancel(true)
        if (destroy) playbackHost.closeExternal()
        if (destroy) castSender?.close() else castSender?.cancelPending()
        closePhone()
        transfer?.close()
        activeScan?.cancelled = true
        stopDlna()
        if (loading != null) render(library, "")
        cancelNavigation()
        if (destroy) {
            library?.cache?.close()
            browsing.shutdown()
        }
        rememberFolder()
        if (subtitleResult != null && !destroy) return
        subtitleResult = null
        playbackHost.cancel()
        if (player != null) refreshDetail = true
        player?.dismiss()
        player = null
        menu?.dismiss()
    }

    private fun <T> submit(message: String, action: () -> T, recover: ((String) -> Unit)? = null,
                           playbackError: ((PlaybackFailure) -> Unit)? = null, success: (T) -> Unit) {
        if (busy) return playbackHost.abortPending()
        cancelNavigation()
        busy = true
        render(library, message)
        val privateRequest = accounts.unlocked
        val generation = privacyGeneration
        val held = playbackHost.pending
        val job = requests.submit {
            val result = try {
                Result.success(action())
            } catch (e: Exception) {
                Result.failure(e)
            }
            activity.runOnUiThread {
                // 网络层可能在取消后才返回，旧结果不能覆盖新会话或重新拉起播放器。
                if (privateRequest && !accounts.unlocked) {
                    busy = false
                    (result.getOrNull() as? Library)?.cache?.close()
                    return@runOnUiThread
                }
                if (held != null && (playbackHost.pending !== held || playbackHost.expirePending())) {
                    (result.getOrNull() as? Library)?.cache?.close()
                    return@runOnUiThread
                }
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                transitionJob = null
                busy = false
                val initial = restoring
                restoring = false
                if (playbackError != null && (generation != privacyGeneration || pendingTv != null)) {
                    playbackHost.abortPending()
                    render(library, "")
                    openPendingTv()
                    return@runOnUiThread
                }
                result.fold({ value ->
                    if (!initial) render(library, "")
                    success(value)
                }, { error ->
                    playbackHost.abortPending()
                    if (initial) pendingTv = null
                    val reason = if (playbackError == null) null else PlaybackFailure.classify(error).let {
                        if (it == PlaybackFailure.UNKNOWN) PlaybackFailure.NEGOTIATION else it
                    }
                    val message = reason?.hint ?: failureMessage(error)
                    render(library, message)
                    if (visible && playbackError != null && reason != null) {
                        playbackError(reason)
                    } else if (visible && recover != null) {
                        recover(message)
                    } else if (visible && (library != null || initial || error is java.io.IOException)) {
                        val repeat = { submit("正在重试…", action, success = success) }
                        choices(message, listOf("重试" to { repeat() }, "切换账号" to ::chooseAccount,
                            "本地视频" to ::localMedia))
                    }
                })
                if (pendingTv != null && !busy) openPendingTv()
            }
        }
        if (held != null) transitionJob = job
    }

    private fun cancelNavigation() {
        navigationId++
        // 已经开始的下载可能仍有首页或其他页面在等待，只取消当前页面的订阅。
        loading?.cancel(false)
        refreshing?.cancel(false)
        loading = null
        refreshing = null
    }

    private fun <T> readMedia(message: String, read: () -> T, display: (T) -> Unit) {
        if (busy || browsing.isShutdown) return playbackHost.abortPending()
        cancelNavigation()
        val owner = navigationId
        val formRequest = formVisible
        val current = library
        val root = activity.window.decorView
        root.postDelayed({
            if (owner == navigationId && loading != null && visible) render(current, message)
        }, 250)
        loading = browsing.submit {
            val version = current?.cache?.revision
            val result = runCatching(read)
            activity.runOnUiThread {
                if (owner != navigationId || library !== current || activity.isDestroyed || activity.isFinishing || playbackHost.expirePending()) {
                    (result.getOrNull() as? Library)?.takeIf { it.cache !== current?.cache }?.cache?.close()
                    return@runOnUiThread
                }
                loading = null
                val loaded = result.getOrNull() as? Library
                if (!formRequest && current?.cache?.revision != version && (loaded == null || loaded.cache === current?.cache)) {
                    readMedia(message, read, display)
                    return@runOnUiThread
                }
                render(current, "")
                result.fold(display) { error ->
                    playbackHost.abortPending()
                    val reason = failureMessage(error)
                    render(current, reason)
                    if (formRequest) {
                        val problem = generateSequence(error) { it.cause }.take(12).filterIsInstance<CertificatePrompt>().firstOrNull()
                        if (problem != null) TrustedCertificates.confirm(activity, problem) {
                            if (visible && owner == navigationId && formVisible) readMedia(message, read, display)
                        }
                        return@runOnUiThread
                    }
                    choices(reason, listOf("重试" to { readMedia(message, read, display) }, "切换账号" to ::chooseAccount,
                        "本地视频" to ::localMedia))
                }
            }
        }
    }

    private fun refresh(current: Library) {
        if (browsing.isShutdown) return
        val owner = navigationId
        val version = current.cache.revision
        refreshing = browsing.submit {
            val result = runCatching { current.load(current.query, allowStale = false) }
            activity.runOnUiThread {
                if (owner != navigationId || version != current.cache.revision || library !== current ||
                    player != null || menu?.isShowing == true ||
                    activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                result.fold({ next ->
                    if (next.page != current.page || next.item != current.item || next.resume != current.resume) {
                        next.restore(current.place())
                        show(next)
                    }
                }, { error ->
                    if (error is ServerError && error.status == 401) {
                        switch(null)
                        choices(failureMessage(error), listOf("切换账号" to ::chooseAccount, "重新登录" to {}))
                    } else if (visible) {
                        android.widget.Toast.makeText(activity, "刷新失败 · ${failureMessage(error)}",
                            android.widget.Toast.LENGTH_SHORT).show()
                    }
                })
            }
        }
    }

    private fun show(next: Library?, message: String = "") {
        if (next != null && !accounts.allowed(next.server.account.deviceId)) {
            next.cache.close()
            return
        }
        cancelNavigation()
        if (library?.cache !== next?.cache) library?.cache?.close()
        library = next
        detailWarm?.cancel(true)
        val detail = next?.item
        if (detail != null && !detail.series && detail.kind != "Season" && quality == 0 &&
            prefs.getBoolean("detailWarm", false) && prefs.getBoolean("prefetch", !activity.reducedMemory())) {
            val policy = DolbyVisionPolicy(activity.window.decorView.display, prefs.getString("dolbyVisionMode", "自动"))
            val at = resumePosition(detail.positionMs)
            val amount = prefs.getInt("rangeMiB", 0)
            val sourceOrder = prefs.getString("sourceOrder", "自动选择").orEmpty()
            activity.window.decorView.postDelayed({
                if (visible && library === next && player == null && !busy) {
                    detailWarm = PlaybackPrefetch.warmNext(activity.applicationContext, next.server, amount) {
                        val native = playbackKernel(prefs, detail.id) != EXO
                        next.server.playback(detail.copy(positionMs = at), false, audioCodecs(), !native && baselineOnly(),
                            videoCodecs = declaredVideoCodecs(native), nativeKernel = native, allowDolbyVision = policy::preserve, dolbyVisionBaseLayer = policy::baseLayer, sourceOrder = sourceOrder)
                    }
                }
            }, 450)
        }
        if (next?.query?.home == true) {
            TvSystemSync.sync(activity, next.server.account, next.videos,
                next.resume.takeIf { !next.stale && next.query.showResume })
        }
        val empty = next != null && !next.query.settings && !next.query.resources &&
            !next.query.folderPicker && !next.query.searchPage &&
            next.item == null && next.videos.isEmpty() && next.resume.isEmpty()
        render(next, when {
            !empty -> message
            next?.query?.similar != null -> "服务器暂无相似推荐"
            else -> "暂无媒体"
        })
        if (next?.stale == true) refresh(next)
    }

    private fun switch(next: Library?) {
        addingServer = false
        serverForm.stop()
        if (library?.server !== next?.server) {
            library?.server?.clearPlaybackCache()
            castSender?.close()
        }
        val previousAccount = library?.server?.account?.deviceId
        val nextAccount = next?.server?.account?.deviceId
        if (previousAccount != null && previousAccount != nextAccount) TvSystemSync.clear(activity, previousAccount)
        history.clear()
        queue.clear()
        if (next != null) {
            val id = next.server.account.deviceId
            prefs = profile(id)
            if (!prefs.contains("profileReady")) {
                val edit = prefs.edit()
                for ((key, value) in legacy.all) {
                    if (key.startsWith("queue-")) continue
                    when (value) {
                        is Float -> edit.putFloat(key, value)
                        is Int -> edit.putInt(key, value)
                        is Boolean -> edit.putBoolean(key, value)
                        is String -> edit.putString(key, value)
                    }
                }
                edit.putBoolean("profileReady", true).apply()
            }
            val saved = JSONArray(legacy.getString("queue-$id", "[]")!!)
            for (index in 0 until saved.length()) {
                val entry = saved.getJSONObject(index)
                queue[entry.getString("id")] = entry.getString("title")
            }
        }
        if (next != null && next.resume.isNotEmpty()) next.row = 1
        show(next)
        if (visible) next?.server?.let(offline::retryPending)
        openPendingTv()
    }

    private fun saved(id: String, candidate: com.coveplayer.core.Account? = null): Library {
        val saved = candidate ?: accounts.get(id)
        val server = saved.server()
        val settings = profile(id)
        if (settings.contains("syncFolder")) {
            try {
                ProfileBackup.sync(settings, local)
            } catch (error: Exception) {
                val message = "偏好同步失败 · ${failureMessage(error)}"
                activity.runOnUiThread {
                    if (visible) android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        try {
            val next = openLibrary(activity, server, home(id))
            if (candidate != null) return next
            runCatching {
                val resolved = server.homeName
                if (resolved.isNotBlank() && resolved != saved.serverName) {
                    accounts.updateServerName(id, resolved)
                }
            }
            if (server.account.address != saved.address) accounts.select(server.account)
            return next
        } catch (error: ServerError) {
            if (candidate == null && error.status == 401) accounts.remove(id)
            throw error
        }
    }

    fun restore(recreated: Boolean) {
        val intent = activity.intent
        val uri = intent.data
        if (intent.action == Intent.ACTION_VIEW && uri?.scheme == "content" && intent.type?.startsWith("video/") == true) {
            openFile(uri, false, false)
            return
        }
        if (!recreated) receiveTvIntent(intent)
        submit("正在恢复会话…", { accounts.restorable()?.let(::saved) }, success = ::switch)
    }

    fun receiveTvIntent(intent: Intent) {
        val uri = intent.data ?: return
        if (intent.action != Intent.ACTION_VIEW || uri.scheme != "coveplayer" || uri.host != "media") return
        activity.intent = Intent(Intent.ACTION_MAIN)
        val id = uri.pathSegments.singleOrNull()?.takeIf { it.length in 1..256 } ?: return
        val owner = uri.getQueryParameter("account") ?: return
        val entry = TvEntry(owner, id, uri.getQueryParameter("resume") == "1")
        if (entry == pendingTv || entry == openingTv && (loading != null || busy || menu?.isShowing == true)) return
        if (entry.resume && player?.isShowing == true && playingId == id && library?.server?.account?.deviceId == owner) return
        pendingTv = entry
        openPendingTv()
    }

    private fun openPendingTv() {
        val entry = pendingTv ?: return
        if (!visible || restoring || busy) return
        val current = library
        if (current == null || current.server.account.deviceId != entry.owner ||
            accounts.restorable() != entry.owner || accounts.hidden(entry.owner)) {
            pendingTv = null
            return information("电视桌面", "此卡片所属账号不可用，请检查当前账号和登录状态")
        }
        menu?.dismiss()
        playbackHost.abortPending()
        player?.let {
            it.dismiss()
            return
        }
        pendingTv = null
        openingTv = entry
        addingServer = false
        serverForm.stop()
        if (!entry.resume) {
            browse(Query("媒体详情", detail = entry.media))
            return
        }
        submit("正在读取最新续播进度…", {
            val video = current.server.details(entry.media)
            var listed = false
            if (video.positionMs > 0 && (video.durationMs <= 0 || video.positionMs < video.durationMs)) {
                var offset = 0
                do {
                    val page = current.server.browse(Query(resume = true, offset = offset), limit = 50)
                    listed = page.videos.any { it.id == video.id && it.positionMs > 0 }
                    offset += page.videos.size
                } while (!listed && page.hasMore && offset < page.total)
            }
            video to listed
        }, playbackError = { reason ->
            openingTv = null
            if (reason == PlaybackFailure.MISSING) TvSystemSync.removeWatch(activity, current.server.account, entry.media)
            choices(reason.hint, listOf("重试" to { pendingTv = entry; openPendingTv() },
                "查看详情" to { browse(Query("媒体详情", detail = entry.media)) }, "返回" to {}))
        }) { (video, listed) ->
            if (!visible || current !== library || entry.owner != accounts.restorable() || accounts.hidden(entry.owner)) return@submit
            if (current.item?.id != video.id) history.add(current.place())
            val detail = Library(current.server, current.images, Query(video.title, detail = video.id),
                com.coveplayer.core.Page(emptyList(), false), video, cache = current.cache)
            show(detail)
            if (listed && !video.series) play(detail, PlaybackRequest(video, quality))
            else {
                openingTv = null
                TvSystemSync.removeWatch(activity, current.server.account, entry.media)
                information("继续观看", "已看完或续播记录已移除，可从详情页重新播放")
            }
        }
    }

    fun login(address: String, name: String, password: String, alias: String = "") {
        if (loading != null && formVisible) return
        readMedia("正在登录认证…", {
            if (alias.trim().length > 80 || alias.any { it.isISOControl() }) throw ServerError("名称限 80 个字符")
            accounts.authenticate(address, name, password)
        }) { candidate ->
            readMedia("正在加载首页…", {
                atStage("加载首页") { saved(candidate.deviceId, candidate) }
            }) home@{ next ->
                // 只有页面仍在且首页加载成功后才替换之前的登录身份。
                try {
                    accounts.select(next.server.account, alias = alias)
                } catch (error: Exception) {
                    next.cache.close()
                    return@home render(library, failureMessage(error))
                }
                switch(next)
            }
        }
    }

    private fun choices(title: String, options: List<Pair<String, () -> Unit>>) {
        if (!visible || busy) return
        cancelLoading()
        if (options.isEmpty()) {
            render(library, "暂无可选内容")
            return
        }
        panel(title, options)
    }

    fun information(title: String, text: String) {
        if (activity.isDestroyed || activity.isFinishing) return
        val side = player?.isShowing == true
        (menu as? PlayerMenu)?.dismiss()
        val dialog = TvDialogs.showInfoPanel(activity, title, text, side = side, reduceEffects = reduceEffects)
        menu = dialog
        dialog.setOnDismissListener { if (menu === dialog) menu = null }
    }

    private fun confirmDanger(title: String, message: String, confirmLabel: String, onConfirm: () -> Unit) {
        if (!visible || activity.isDestroyed || activity.isFinishing) return
        (menu as? PlayerMenu)?.dismiss()
        val dialog = TvDialogs.showConfirmPanel(
            activity = activity,
            title = title,
            message = message,
            confirmLabel = confirmLabel,
            danger = true,
            reduceEffects = reduceEffects,
            onConfirm = onConfirm
        )
        menu = dialog
        dialog.setOnDismissListener { if (menu === dialog) menu = null }
    }

    private fun panel(title: String, options: List<Pair<String, () -> Unit>>,
                      description: String? = null, input: EditText? = null, countdown: (() -> Unit)? = null,
                      qr: android.widget.ImageView? = null, onDismiss: (() -> Unit)? = null,
                      back: (() -> Unit)? = null, focusIndex: Int? = null, status: TextView? = null) {
        remoteInput = input
        val side = player?.isShowing == true
        val floating = menu as? PlayerMenu
        if (side && options.isNotEmpty() && description == null && input == null && countdown == null &&
            qr == null && onDismiss == null && back == null) {
            val popup = floating?.takeIf { it.isShowing } ?: PlayerMenu(activity)
            menu = popup
            popup.setOnDismissListener { if (menu === popup) menu = null }
            popup.push(title, options, focusIndex)
            return
        }
        floating?.dismiss()
        var holder: Dialog? = null
        val dialog = when {
            input != null -> TvDialogs.showInputPanel(
                activity = activity,
                title = title,
                input = input,
                options = options,
                side = side,
                reduceEffects = reduceEffects,
                description = description,
                onDismiss = {
                    onDismiss?.invoke()
                    if (remoteInput === input) remoteInput = null
                    if (menu === holder) menu = null
                },
                onCancel = back
            )
            description != null && options.size == 1 && qr == null && countdown == null && onDismiss == null && back == null ->
                TvDialogs.showInfoPanel(
                    activity = activity,
                    title = title,
                    text = description,
                    side = side,
                    reduceEffects = reduceEffects,
                    closeLabel = options.first().first
                ).also { created ->
                    created.setOnDismissListener { if (menu === created) menu = null }
                }
            else -> TvDialogs.showSelectionPanel(
                activity = activity,
                title = title,
                options = options,
                side = side || fullScreenSearch && title in setOf("分类", "排序", "筛选", "年份", "类型", "多源元数据来源"),
                reduceEffects = reduceEffects,
                description = description,
                status = status,
                qr = qr,
                countdown = countdown,
                focusIndex = focusIndex,
                onDismiss = {
                    onDismiss?.invoke()
                    if (menu === holder) menu = null
                },
                onCancel = back,
                isActive = { visible && menu === holder }
            )
        }
        holder = dialog
        menu = dialog
    }

    fun chooseResource() = submit("正在读取资源…", { resourceCards() }) { cards ->
        val options = cards.map { card ->
            (if (card.active) "✓  ${card.title}" else card.title) to { selectResource(card.id) }
        } + listOf("添加服务器" to ::addServer, "管理资源" to ::manageAccounts)
        choices("切换资源", options)
    }

    fun resourceCards(): List<ResourceCard> = accounts.cards().map { card ->
        val host = runCatching { java.net.URI(card.address).host }.getOrNull().orEmpty()
        val displayTitle = if (card.alias.isNotBlank()) card.alias else if (card.active) {
            library?.server?.homeName?.takeIf { it.isNotBlank() } ?: card.serverName.ifBlank { host.ifBlank { card.label } }
        } else {
            card.serverName.ifBlank { host.ifBlank { card.label } }
        }
        ResourceCard(card.id, displayTitle,
            "${card.user} · ${if (card.jellyfin) "Jellyfin" else "Emby"}", card.address,
            card.jellyfin, card.active)
    }

    private fun selectResource(id: String) {
        if (resourceCards().none { it.id == id }) return
        activate(id)
    }

    fun selectResourceFromUi(id: String) = selectResource(id)

    private fun lockSpace() {
        accounts.lock()
        closePhone()
        activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        folderCards = emptyList()
        prefs = legacy
        switch(null)
    }

    private fun privateSpace(change: Boolean = false) {
        closePhone()
        val generation = privacyGeneration
        if (!accounts.unlocked || change) {
            val setup = !accounts.pinSet || change
            fun verify(pin: String) {
                submit("正在校验…", { accounts.checkPin(pin, change) }, recover = { information("隐藏空间", it) }) {
                    if (visible && generation == privacyGeneration) {
                        accounts.unlock()
                        activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                        privateSpace()
                    }
                }
            }
            prompt(if (setup) "设置四位数字 PIN" else "输入四位数字 PIN", true) { pin ->
                if (!setup) verify(pin) else prompt("再次输入 PIN", true) {
                    if (pin == it) verify(pin) else information("隐藏空间", "两次 PIN 不一致")
                }
            }
            return
        }
        val options = accounts.cards().map { card ->
            (if (accounts.hidden(card.id)) "取消隐藏" else "隐藏") + " · " + card.label to {
                accounts.toggleHidden(card.id)
                privateSpace()
            }
        }
        choices("隐藏空间 · 退出到后台自动锁定", listOf("浏览已解锁资源" to ::chooseResource,
            "立即锁定" to { lockSpace(); manageAccounts() }, "修改 PIN" to { privateSpace(true) }) + options)
    }

    fun manageAccounts() = submit("正在读取账号…", { accounts.list() }) { saved ->
        val options = mutableListOf<Pair<String, () -> Unit>>()
        for ((id, label) in saved) {
            val active = library?.server?.account?.deviceId == id
            options.add((if (active) "✓  $label" else label) to { selectAccount(id, label) })
        }
        if (library != null) options.add("添加服务器" to ::addServer)
        options.add("查找局域网服务器" to ::findServers)
        options.add("手机扫码配置" to ::phoneSetup)
        options.add("信任的服务器证书" to { TrustedCertificates.manage(activity) })
        options.add("应用内代理" to { proxySettings() })
        options.add(dlnaOption())
        options.add(lanHttpOption())
        options.add("隐藏空间" to { privateSpace() })
        options.add("批量导入账号" to ::importAccounts)
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            if (library != null) options.add("加密导出可见账号（不含隐藏账号）" to { pickBackup(EXPORT_ACCOUNTS) })
            options.add("手机扫码迁移 · 上传加密备份" to ::phoneSetup)
            options.add("批量迁移 · TV 或原版 V7 加密备份" to { pickBackup(IMPORT_ACCOUNTS) })
        }
        choices("管理服务器与账号", options)
    }

    fun chooseAccount() = chooseResource()

    internal var phoneSearchInput: ((String) -> String)? = null
    internal var phoneSearch: ((String, List<Video>) -> Unit)? = null

    fun phoneSetup() {
        if (!lanHttpEnabled) return information("手机扫码配置", "请先在账号列表开启局域网 HTTP")
        phoneSession?.let { session ->
            return choices(if (session.paired) "手机工作台已连接" else "二维码等待连接", listOf(
                "关闭工作台" to { closePhone() }, "重新生成二维码" to { closePhone(); phoneSetup() }))
        }
        submit("正在查找本机地址…", { PhoneSetup.addresses() }) { addresses ->
            if (!visible) return@submit
            when (addresses.size) {
                0 -> information("手机扫码配置", "请将电视和手机连到同一局域网，需要局域网 IPv4 地址")
                1 -> showCode(addresses.first())
                else -> choices("选择与手机同网的电视地址", addresses.map { ip -> ip.hostAddress!! to { showCode(ip) } })
            }
        }
    }

    private fun showCode(ip: java.net.Inet4Address) {
        val qr = android.widget.ImageView(activity)
        val handler = android.os.Handler(activity.mainLooper)
        var listener: PhoneSetup? = null
        lateinit var dialog: Dialog
        val expire = Runnable {
            if (dialog.isShowing) {
                dialog.dismiss()
                if (visible && menu === dialog) choices("二维码已过期", listOf("重新生成" to ::phoneSetup))
            }
        }
        val address = TextView(activity).apply {
            setTextColor(TvDesign.TEXT)
            gravity = Gravity.CENTER
        }
        panel("浏览器遥控与配置 · 2 分钟有效", listOf("取消" to { closePhone() }),
            status = address, qr = qr, onDismiss = {
                handler.removeCallbacks(expire)
                if (listener?.paired != true && phoneSession === listener) closePhone()
            })
        dialog = menu!!
        handler.postDelayed(expire, PhoneSetup.TIMEOUT)
        kotlin.concurrent.thread(name = "CovePhoneSetup") {
            val result = runCatching {
                PhoneSetup(ip, ::phoneState, ::phoneCommand, ::phoneUpload) {
                    activity.runOnUiThread {
                        if (visible && phoneSession === listener) {
                            dialog.dismiss()
                            android.widget.Toast.makeText(activity, "手机工作台已连接", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }.use { setup ->
                    val bitmap = setup.code()
                    activity.runOnUiThread {
                        if (visible && dialog.isShowing && menu === dialog) {
                            listener = setup
                            phoneSession = setup
                            address.text = "${setup.origin}   配对码 ${setup.pairCode}\n" +
                                "同一可信局域网内，手机扫码直接进入；电脑或平板浏览器打开上方地址并输入配对码即可遥控与配置。"
                            qr.contentDescription = "扫码打开工作台"
                            qr.setImageBitmap(bitmap)
                        } else setup.close()
                    }
                    setup.receive()
                }
            }
            activity.runOnUiThread {
                if (!visible || phoneSession !== listener || listener == null && !dialog.isShowing) return@runOnUiThread
                phoneSession = null
                if (dialog.isShowing) dialog.dismiss()
                val account = result.getOrNull()
                if (account == null) {
                    if (listener?.paired == true) android.widget.Toast.makeText(activity, "手机工作台已结束", android.widget.Toast.LENGTH_SHORT).show()
                    else information("手机扫码配置", result.exceptionOrNull()?.let(::failureMessage) ?: "二维码已过期")
                } else if (formVisible) {
                    serverForm.received(account)
                } else {
                    panel("确认添加账号", listOf("取消" to {}, "确认登录" to {
                        login(account.address, account.name, account.password, account.alias)
                    }), description = "服务器  ${account.address}\n用户名  ${account.name}")
                }
            }
        }
    }

    private fun closePhone() {
        phoneSession?.close()
        phoneSession = null
        phoneResultServer = null
        phoneResults = emptyMap()
    }

    private fun updateRemotePlayback(control: RemotePlayback?) {
        if (control == null && remotePlayback != null) closePhone()
        remotePlayback = control
    }

    private fun <T> phoneMain(action: () -> T): T {
        val caller = Thread.currentThread()
        val task = java.util.concurrent.FutureTask {
            if (!visible || phoneSession?.serves(caller) != true || !lanHttpEnabled) throw ServerError("工作台已关闭")
            action()
        }
        activity.runOnUiThread(task)
        try { return task.get(3, java.util.concurrent.TimeUnit.SECONDS) }
        catch (error: java.util.concurrent.ExecutionException) { throw error.cause ?: error }
        catch (error: java.util.concurrent.TimeoutException) { task.cancel(false); throw ServerError("电视正在忙，请重试") }
    }

    private fun phoneChoiceId(playback: RemotePlayback, index: Int, name: String) = "${playback.id}:$index:${name.hashCode()}"

    private fun fontDirectory() = java.io.File(activity.filesDir, "subtitle-fonts")
    private fun phoneFontFile(name: String): java.io.File? {
        if (name.length !in 1..100 || name in listOf(".", "..") || name.any { it.isISOControl() || it in "/\\:" } ||
            name.substringAfterLast('.', "").lowercase() !in setOf("ttf", "otf")) return null
        val directory = fontDirectory()
        val file = java.io.File(directory, name)
        return file.takeIf { file.canonicalFile.parentFile == directory.canonicalFile }
    }

    private fun phoneDisplayLabel(value: String, fallback: String): String {
        if ("://" in value || '\\' in value || value.trimStart().startsWith('/') ||
            Regex("""(?i)(authorization|api[_-]?key|token)\s*[=:]""").containsMatchIn(value)) return fallback
        return value.filterNot(Char::isISOControl).take(160).ifBlank { fallback }
    }

    private fun phoneState(): PhoneState = phoneMain {
        val remote = remotePlayback
        val state = remote?.state?.invoke()
        fun tracks(kind: String) = remote?.choices?.invoke(kind).orEmpty().mapIndexed { index, (label, _) ->
            val fallback = when (kind) {
                "version" -> "版本"
                "audio" -> "音轨"
                else -> "字幕选项"
            }
            PhoneChoice(phoneChoiceId(remote!!, index, label), phoneDisplayLabel(label, "$fallback ${index + 1}"))
        }
        PhoneState(library?.server?.let { if (it.account.jellyfin) "当前使用 Jellyfin" else "当前使用 Emby" } ?: "未选择服务器",
            state?.let { "${phoneDisplayLabel(it.title, "当前媒体")} · ${when (it.state) { "PLAYING" -> "播放中"; "TRANSITIONING" -> "缓冲中"; "PAUSED_PLAYBACK" -> "已暂停"; else -> "已停止" }}" } ?: "当前没有播放",
            resourceCards().mapIndexed { index, card ->
                val kind = if (card.jellyfin) "Jellyfin" else "Emby"
                PhoneChoice(card.id, "${if (card.active) "✓ " else ""}$kind · 账号 ${index + 1}")
            },
            tracks("version"), tracks("audio"), tracks("subtitle"),
            fontDirectory().listFiles().orEmpty().filter { it.isFile && phoneFontFile(it.name) != null }.map { PhoneChoice(it.name, it.name) },
            state?.position ?: 0, state?.duration ?: 0)
    }

    private fun phoneCommand(action: String, value: String, extra: String): PhoneReply {
        if (action == "search") {
            val term = value.trim().take(256)
            if (term.isEmpty()) return PhoneReply("请输入搜索词")
            val current = phoneMain { library } ?: return PhoneReply("请先连接服务器")
            val found = current.server.browse(Query(search = term), limit = 30).videos
            return phoneMain {
                if (library?.server !== current.server) return@phoneMain PhoneReply("账号已切换，请重新搜索", emptyList())
                phoneResultServer = current.server
                phoneResults = found.associateBy { it.id }
                if (visible && library === current && current.query.searchPage && player == null) {
                    phoneSearch?.invoke(term, found)
                }
                PhoneReply(if (found.isEmpty()) "没有搜索结果" else "选择媒体推送到电视", found.map { PhoneChoice(it.id, it.title) })
            }
        }
        if (action == "push") {
            val (current, selected) = phoneMain {
                val current = library?.takeIf { it.server === phoneResultServer } ?: throw ServerError("请重新搜索")
                current to (phoneResults[value] ?: throw ServerError("搜索结果已变化"))
            }
            val target = if (selected.series) {
                current.server.episodeToPlay(selected.id)
                    ?: return PhoneReply("没有可播放剧集")
            } else selected
            return phoneMain {
                if (busy || library?.server !== current.server) return@phoneMain PhoneReply("电视正在忙或账号已切换")
                menu?.dismiss(); player?.dismiss()
                activity.window.decorView.post { if (visible && library?.server === current.server) episode(current, target.id) }
                PhoneReply("已提交播放 · ${target.title}")
            }
        }
        return phoneMain {
            if (action == "danmaku" || action == "onlineSubs") {
                if (!visible || busy || player != null || menu?.isShowing == true)
                    return@phoneMain PhoneReply("请返回电视主界面并关闭弹窗")
                val source = runCatching { PhoneSource(action, JSONObject(value)) }.getOrNull()
                    ?: return@phoneMain PhoneReply("请检查 HTTPS 根地址和所选服务的必填凭据")
                val server = library?.server
                if (!source.local && server == null) return@phoneMain PhoneReply("请先登录，或选择本地播放与 DLNA")
                val store = if (source.local) local.prefs else prefs
                val scope = if (source.local) "本地播放与 DLNA" else "当前账号"
                val note = if (MediaServices.sessionOnly) "旧系统仅在本次运行保留凭据。" else ""
                panel("保存手机发来的配置", listOf("取消" to {}, "确认保存" to save@{
                    if (!visible || busy || !source.local && (library?.server !== server || prefs !== store))
                        return@save information("配置未保存", "账号或电视状态已变化，请重新发送")
                    if (action == "danmaku") {
                        DanmakuSettings(store, services, ::choices, ::prompt, ::information,
                            changed = { information("弹幕源", "已保存，下一次播放时生效") })
                            .saveEndpoint(source.address, false, source.fields.getOrNull(0).orEmpty(),
                                source.fields.getOrNull(1).orEmpty(), source.enabled)
                    } else {
                        submit("正在保存…", { MediaServices.save(store, source.provider, JSONArray(source.fields)) },
                            recover = { information("在线字幕", "无法保存，请检查设备密钥库") }) {
                            information("在线字幕", "已保存 ${source.provider} 配置")
                        }
                    }
                }), description = "$scope · ${source.summary}\n确认后将替换对应配置。$note", focusIndex = 0)
                proxyDialog = menu
                return@phoneMain PhoneReply("已送达，请在电视上确认保存")
            }
            if (action == "translation") {
                if (busy || player != null || menu?.isShowing == true) return@phoneMain PhoneReply("请先关闭电视上的弹窗或播放器")
                val profile = runCatching { TranslationProfile(JSONObject(value)) }.getOrNull()
                    ?: return@phoneMain PhoneReply("请核对档案、模型、批量参数和 HTTPS 或局域网接口地址")
                panel("保存 AI 字幕翻译档案", listOf("取消" to {}, "确认保存" to { profile.save(activity) }),
                    description = "${profile.name} · ${profile.model} → ${profile.target}\n${profile.base}\n同名档案会被替换。")
                proxyDialog = menu
                return@phoneMain PhoneReply("请用电视遥控器确认保存")
            }
            val remote = remotePlayback
            if (proxyDialog?.isShowing == true && action in setOf("key", "text", "proxy", "subscription")) {
                return@phoneMain PhoneReply("请在电视上确认或取消设置")
            }
            when (action) {
                "subscription" -> {
                    if (nodeEngine == null || busy || player != null || menu?.isShowing == true) return@phoneMain PhoneReply("当前电视无法接收订阅")
                    panel("手机发来的 Mihomo 订阅", listOf("取消" to {}, "读取节点列表" to { importNodes(value) }),
                        description = "仅接受自己发送的订阅。选定节点后会替换原订阅并启用代理。")
                    proxyDialog = menu
                    return@phoneMain PhoneReply("已送达，请在电视上确认并选择节点")
                }
                "proxy" -> {
                    if (busy || player != null || menu?.isShowing == true) return@phoneMain PhoneReply("请先在电视上关闭播放或弹窗")
                    val endpoint = ProxyEndpoint.parse(value) ?: return@phoneMain PhoneReply("请填写 HTTP 或 SOCKS5 局域网 IP 和端口，不支持账号密码")
                    editProxy(library?.server?.account?.address, endpoint.label)
                    return@phoneMain PhoneReply("已送到电视，请用电视遥控器确认保存并启用")
                }
                "account" -> {
                    if (busy || resourceCards().none { it.id == value }) return@phoneMain PhoneReply("账号不可用或电视正在忙")
                    menu?.dismiss(); player?.dismiss(); phoneResults = emptyMap(); phoneResultServer = null
                    activity.window.decorView.post { if (visible) activate(value) }
                    return@phoneMain PhoneReply("已提交账号切换", emptyList())
                }
                "key" -> {
                    val key = when (value) {
                        "DPAD_UP" -> android.view.KeyEvent.KEYCODE_DPAD_UP
                        "DPAD_DOWN" -> android.view.KeyEvent.KEYCODE_DPAD_DOWN
                        "DPAD_LEFT" -> android.view.KeyEvent.KEYCODE_DPAD_LEFT
                        "DPAD_RIGHT" -> android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                        "DPAD_CENTER" -> android.view.KeyEvent.KEYCODE_DPAD_CENTER
                        "BACK" -> android.view.KeyEvent.KEYCODE_BACK
                        else -> return@phoneMain PhoneReply("不支持的按键")
                    }
                    val now = android.os.SystemClock.uptimeMillis()
                    val target = menu?.takeIf { it.isShowing } ?: player?.takeIf { it.isShowing }
                    for (event in listOf(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, key, 0),
                        android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, key, 0))) {
                        if (target != null) target.dispatchKeyEvent(event) else activity.dispatchKeyEvent(event)
                    }
                }
                "text" -> {
                    if (value.isEmpty()) return@phoneMain PhoneReply("请输入文字")
                    val input = remoteInput
                    if (input == null) {
                        val insert = phoneSearchInput?.takeIf { activity.hasWindowFocus() && menu?.isShowing != true }
                        return@phoneMain PhoneReply(insert?.invoke(value) ?: "请先在电视上聚焦输入框")
                    }
                    if (!input.isFocused || !input.hasWindowFocus() || !input.isEnabled || !input.isShown)
                        return@phoneMain PhoneReply("请先在电视上聚焦输入框")
                    val start = minOf(input.selectionStart, input.selectionEnd).coerceAtLeast(0)
                    val end = maxOf(input.selectionStart, input.selectionEnd).coerceAtLeast(start)
                    if (input.length() - (end - start) + value.length > 4096) return@phoneMain PhoneReply("输入内容过长")
                    input.text.replace(start, end, value)
                }
                "deleteFont", "renameFont" -> {
                    val file = phoneFontFile(value)?.takeIf { it.isFile } ?: return@phoneMain PhoneReply("字体不存在")
                    if (action == "deleteFont") {
                        if (!file.delete()) return@phoneMain PhoneReply("删除失败")
                        updateSubtitleFont(file.name, null)
                        return@phoneMain PhoneReply("字体已删除")
                    }
                    val renamed = phoneFontFile(extra)?.takeUnless { it.exists() } ?: return@phoneMain PhoneReply("名称无效或已存在")
                    if (!file.extension.equals(renamed.extension, true)) return@phoneMain PhoneReply("请保留字体文件扩展名")
                    if (!file.renameTo(renamed)) return@phoneMain PhoneReply("重命名失败")
                    updateSubtitleFont(file.name, renamed.name)
                    return@phoneMain PhoneReply("字体已重命名")
                }
                else -> {
                    val playback = remote ?: return@phoneMain PhoneReply("电视当前没有播放")
                    val state = playback.state()
                    when (action) {
                        "play" -> playback.play()
                        "pause" -> playback.pause()
                        "toggle" -> if (state.state == "PLAYING" || state.state == "TRANSITIONING") playback.pause() else playback.play()
                        "stop" -> playback.stop()
                        "previous", "next" -> if (!playback.episode(action == "next")) return@phoneMain PhoneReply("当前媒体没有上一集或下一集")
                        "rewind", "forward", "seek" -> {
                            if (!state.seekable) return@phoneMain PhoneReply("当前媒体不支持定位")
                            val at = when (action) {
                                "rewind" -> state.position - 10000
                                "forward" -> state.position + 10000
                                else -> value.toLongOrNull()?.takeIf { it in 0..(Long.MAX_VALUE / 1000) }?.times(1000)
                                    ?: return@phoneMain PhoneReply("定位时间无效")
                            }
                            playback.seek(at.coerceIn(0, state.duration.takeIf { it > 0 } ?: Long.MAX_VALUE))
                        }
                        "version", "audio", "subtitle" -> {
                            val selected = playback.choices(action).withIndex().firstOrNull { (index, choice) -> phoneChoiceId(playback, index, choice.first) == value }
                                ?: return@phoneMain PhoneReply("播放选项已变化，请刷新")
                            selected.value.second.invoke()
                        }
                        else -> return@phoneMain PhoneReply("不支持的操作")
                    }
                }
            }
            PhoneReply("已发送操作")
        }
    }

    private fun updateSubtitleFont(oldName: String, newName: String?) {
        val currentChanged = prefs.getString("subtitleFont", null) == oldName
        for (settings in (listOf(prefs, legacy, local.prefs) + accounts.cards().map { profile(it.id) }).distinct()) {
            if (settings.getString("subtitleFont", null) != oldName) continue
            settings.edit().putString("subtitleFont", newName).apply()
        }
        if (currentChanged) remotePlayback?.refreshSubtitleStyle?.invoke()
    }

    private fun phoneUpload(field: String, name: String, bytes: ByteArray): String = phoneMain {
        if (field == "sessions") {
            if (android.os.Build.VERSION.SDK_INT < 26) return@phoneMain "需要 Android 8.0 或更高版本"
            if (busy || player != null || menu?.isShowing == true) return@phoneMain "请先关闭电视弹窗和播放器"
            if (bytes.size !in 1..1048576) return@phoneMain "备份文件须在 1 MiB 以内"
            val backup = try { JSONObject(String(bytes, Charsets.UTF_8)) }
                catch (error: org.json.JSONException) { return@phoneMain "无法读取备份文件" }
            if (backup.optString("format") != CovePreferences.ENCRYPTED) return@phoneMain "仅支持加密备份"
            choices("手机发来了加密备份", listOf("取消" to {}, "断开工作台并在电视上解密" to {
                closePhone()
                restoreFile(backup, true)
            }))
            return@phoneMain "已发送，请在电视上确认"
        }
        if (field == "subtitle") {
            if (!isSubtitleFile(name) || bytes.isEmpty() || bytes.size > MAX_SUBTITLE_BYTES) return@phoneMain "仅支持 8 MiB 以内的 SRT、VTT、ASS 和 SSA 字幕"
            val playback = remotePlayback ?: return@phoneMain "电视当前没有播放"
            playback.subtitle(name, bytes)
            return@phoneMain "已提交字幕加载，解析结果在电视显示"
        }
        installFont(name, bytes)
    }

    private fun installFont(name: String, bytes: ByteArray): String {
        val file = phoneFontFile(name) ?: return "字体名称无效"
        if (bytes.size !in 12..(8 * 1024 * 1024)) return "字体文件须在 8 MiB 以内"
        val tag = String(bytes, 0, 4, Charsets.ISO_8859_1)
        if (tag !in listOf("OTTO", "true", "typ1", "\u0000\u0001\u0000\u0000")) return "字体文件格式无效"
        val sfnt = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.BIG_ENDIAN)
        val tables = sfnt.getShort(4).toInt() and 0xffff
        if (tables !in 1..4096 || 12 + tables * 16 > bytes.size) return "字体文件表目录无效"
        for (table in 0 until tables) {
            val offset = sfnt.getInt(12 + table * 16 + 8).toLong() and 0xffffffffL
            val length = sfnt.getInt(12 + table * 16 + 12).toLong() and 0xffffffffL
            if (offset + length > bytes.size) return "字体文件表目录无效"
        }
        if (file.exists()) return "同名字体已存在，请先重命名或删除"
        fontDirectory().mkdirs()
        file.writeBytes(bytes)
        return "字体已保存，重新播放后生效"
    }

    private var proxyDialog: Dialog? = null

    @Suppress("DEPRECATION_ERROR") // Lite 使用 OkHttp 3 的连接池访问方式。
    private fun updateProxy(editor: android.content.SharedPreferences.Editor) {
        editor.apply()
        AppProxy.load(network)
        http.connectionPool().evictAll()
    }

    private fun proxySettings(address: String? = library?.server?.account?.address) {
        val endpoint = AppProxy.endpoint
        val options = mutableListOf<Pair<String, () -> Unit>>()
        fun toggle(label: String, key: String, enabled: Boolean) {
            options.add("$label · ${if (enabled) "开" else "关"}" to {
                updateProxy(network.edit().putBoolean(key, !enabled))
                proxySettings(address)
            })
        }
        if (endpoint != null) toggle("启用代理", "proxyEnabled", AppProxy.enabled)
        if (nodeEngine != null) {
            options.add("Mihomo · 导入订阅" to { prompt("输入 HTTPS 订阅地址", true, ::importNodes) })
            if (network.contains("nodeSubscription")) {
                options.add("Mihomo · 选择节点与测速" to { importNodes(null) })
                options.add("移除 Mihomo 订阅" to {
                    confirmDanger("移除订阅", "删除本机保存的订阅和节点？", "移除") {
                        val edit = network.edit().remove("nodeSubscription").remove("nodeIndex")
                        if (AppProxy.embedded) edit.remove("useMihomo").putBoolean("proxyEnabled", false)
                        updateProxy(edit)
                        proxySettings(address)
                    }
                })
            }
        }
        options.add("手动 HTTP / SOCKS5 代理" to { editProxy(address, network.getString("proxyEndpoint", null)) })
        options.add("手机扫码填写" to ::phoneSetup)
        toggle("播放流也走代理", "proxyMedia", AppProxy.media)
        val uri = address?.let { java.net.URI(it) }
        if (uri != null && !com.coveplayer.core.HttpsOrigin.isLanAddress(uri.host) && !uri.host.equals("localhost", true)) {
            val key = AppProxy.serverKey(uri)
            toggle("此服务器允许代理", key, network.getBoolean(key, true))
        }
        panel("应用内代理", options, description = listOfNotNull(
            endpoint ?: "尚未配置，请填写可信局域网代理。",
            uri?.let { "当前线路  ${it.rawAuthority}" },
            "默认代理外网接口、图片、字幕与元数据。播放开关同时控制预取和下载。局域网 IP 与本机始终直连。",
            "仅影响新请求。修改后请重新打开正在播放的影片。"
        ).joinToString("\n"))
        proxyDialog = menu
    }

    private fun importNodes(input: String?) {
        submit("正在读取订阅…", {
            val subscription = if (input == null) NodeSubscription.restore(network) else NodeSubscription.read(input)
            subscription to subscription.names
        }, recover = { information("Mihomo", it) }) { (subscription, names) ->
            fun list(offset: Int) {
                val options = mutableListOf<Pair<String, () -> Unit>>()
                if (subscription.source.isNotEmpty()) options.add("刷新订阅" to { importNodes(subscription.source) })
                if (offset > 0) options.add("上一页" to { list(offset - 30) })
                for (index in offset until minOf(names.size, offset + 30)) {
                    val label = "${index + 1} · ${names[index]}"
                    options.add(label to {
                        panel(label, listOf("使用此节点" to {
                            submit("正在启动 Mihomo…", { subscription.activate(network, index) }, recover = { information("Mihomo", it) }) {
                                updateProxy(network.edit())
                                proxySettings()
                            }
                        }, "测试延迟 · gstatic" to {
                            submit("正在测速…", { subscription.delay(index) }, recover = { information("Mihomo", it) }) {
                                information(label, "延迟 $it ms")
                            }
                        }), back = { list(offset) })
                        proxyDialog = menu
                    })
                }
                if (offset + 30 < names.size) options.add("下一页" to { list(offset + 30) })
                choices("Mihomo · ${names.size} 个节点", options)
                proxyDialog = menu
            }
            list(0)
        }
    }

    private fun editProxy(address: String?, initial: String?) {
        val field = EditText(activity).apply {
            setSingleLine()
            isSaveEnabled = false
            hint = "http://192.168.1.2:7890"
            setText(initial.orEmpty())
            setSelection(length())
        }
        panel("设置应用内代理", listOf("保存并启用" to {
            val endpoint = ProxyEndpoint.parse(field.text.toString())
            if (endpoint == null) {
                android.widget.Toast.makeText(activity, "请输入有效的局域网 IP 与端口，不支持账号密码", android.widget.Toast.LENGTH_LONG).show()
                editProxy(address, null)
            } else {
                updateProxy(network.edit().putString("proxyEndpoint", endpoint.label).putBoolean("useMihomo", false).putBoolean("proxyEnabled", true))
                proxySettings(address)
            }
        }, "取消" to { proxySettings(address) }), input = field,
            description = "输入 http://IP:端口 或 socks5://IP:端口。仅使用可信代理，保存后对本应用生效。")
        proxyDialog = menu
    }

    private fun lanHttpOption(): Pair<String, () -> Unit> {
        val label = if (lanHttpEnabled) "局域网 HTTP · 开" else "局域网 HTTP · 关"
        return label to {
            val enable = !lanHttpEnabled
            val message = if (enable) "仅限可信局域网 IP，HTTP 明文传输账号和密码。"
                else "将暂停 HTTP 下载并断开当前 HTTP 连接，已保存账号会保留。"
            val applyLanHttp = {
                network.edit().putBoolean("lanHttp", enable).apply()
                lanHttpEnabled = enable
                if (formVisible) serverForm.refresh()
                if (!enable) {
                    closePhone()
                    stopDlna()
                    offline.pauseHttp()
                    if (library?.server?.origin?.cleartext == true) switch(null)
                }
                val current = library
                if (current != null && current.query.settings) browse(current.query, replace = true)
                else manageAccounts()
            }
            if (enable) TvDialogs.showConfirmPanel(activity, "局域网 HTTP", message, "开启",
                reduceEffects = reduceEffects, onConfirm = applyLanHttp).also { created ->
                menu = created
                created.setOnDismissListener { if (menu === created) menu = null }
            } else confirmDanger("局域网 HTTP", message, "关闭", applyLanHttp)
        }
    }

    private fun dlnaOption(): Pair<String, () -> Unit> {
        val enabled = network.getBoolean("dlnaEnabled", false)
        val label = if (dlna != null) "DLNA 投屏 · 开" else if (enabled) "DLNA 投屏 · 未连接" else "DLNA 投屏 · 关"
        return label to {
            if (!lanHttpEnabled) information("DLNA 投屏", "请先开启局域网 HTTP")
            else choices("DLNA 投屏 · 仅在可信局域网启用", listOf("开启接收" to {
                network.edit().putBoolean("dlnaEnabled", true).apply()
                startDlna()
                dlna?.let { information("DLNA 投屏已开启", "手机投屏设备列表中选择 CovePlayer TV\n${it.location}") }
            }, "关闭接收" to {
                network.edit().putBoolean("dlnaEnabled", false).apply()
                stopDlna()
                information("DLNA 投屏", "已关闭")
            }))
        }
    }

    private fun startDlna() {
        if (!visible || dlna != null || !lanHttpEnabled) return
        try {
            val id = network.getString("dlnaId", null) ?: java.util.UUID.randomUUID().toString().also {
                network.edit().putString("dlnaId", it).apply()
            }
            val name = if (activity.packageName.endsWith(".lite")) "CovePlayer TV Lite" else "CovePlayer TV"
            dlna = DlnaRenderer(activity, name, id) { service, action, args ->
                val task = java.util.concurrent.FutureTask {
                    if (!visible || dlna == null) throw DlnaFault(501, "Renderer unavailable")
                    castController.action(service, action, args)
                }
                activity.runOnUiThread(task)
                try { task.get(3, java.util.concurrent.TimeUnit.SECONDS) }
                catch (error: java.util.concurrent.ExecutionException) { throw error.cause ?: error }
                catch (error: java.util.concurrent.TimeoutException) { task.cancel(false); throw DlnaFault(501, "Renderer busy") }
            }
        } catch (error: Exception) {
            android.widget.Toast.makeText(activity, "DLNA 启动失败 · ${failureMessage(error)}", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun stopDlna() {
        val receiver = dlna ?: return
        dlna = null
        receiver.close()
        castController.close()
    }

    private fun castOrigin(url: String): com.coveplayer.core.HttpsOrigin {
        val uri = runCatching { java.net.URI(url) }.getOrNull()
            ?: throw DlnaFault(714, "Illegal MIME-type or URI")
        if (url.length > 8192 || uri.host == null || uri.userInfo != null || uri.fragment != null ||
            uri.scheme?.lowercase() !in listOf("http", "https")) throw DlnaFault(714, "Illegal MIME-type or URI")
        val host = uri.host.removeSurrounding("[", "]")
        if (host.startsWith("127.") || host == "::1" || host.startsWith("169.254.") || host.equals("localhost", true))
            throw DlnaFault(714, "Illegal URI")
        val server = library?.server
        if (server != null && server.origin.sameServer(url) && server.origin.allowsResource(url)) return server.origin
        return try { com.coveplayer.core.HttpsOrigin("${uri.scheme}://${uri.rawAuthority}") { lanHttpEnabled } }
        catch (_: Exception) { throw DlnaFault(714, "Illegal MIME-type or URI") }
    }

    private fun launchCast(item: DlnaController.Item) {
        if (!visible || busy || dlna == null) throw DlnaFault(501, "Renderer busy")
        val origin = castOrigin(item.url)
        val headers = library?.server?.takeIf { it.origin.sameServer(item.url) }?.headers.orEmpty()
        val id = java.util.UUID.randomUUID().toString()
        val hls = Uri.parse(item.url).path.orEmpty().endsWith(".m3u8", true)
        val stream = com.coveplayer.core.Stream(item.url, headers, hls, id, "", "", "DLNA", 0, null, null)
        val video = Video(id, item.title, "", false, false, 0, emptyList(), "", "", null, null, null, 0L, false)
        menu?.dismiss()
        playbackHost.abortPending()
        player?.dismiss()
        // 等待旧播放器的关闭回调完成后，才替换当前播放窗口。
        activity.window.decorView.post {
            if (!visible || !castController.isPreparing(item)) return@post
            menu?.dismiss()
            try {
                player = activity.showPlayer(null, stream, video, local.prefs, ::choices, ::information, ::pickSubtitle, ::prompt,
                    settings = prefs, remoteOrigin = origin, remoteControl = { control ->
                        updateRemotePlayback(control)
                        castController.attached(item, control)
                    }, onClose = { ended, error, at ->
                        player = null
                        menu?.dismiss()
                        castController.closed(item, ended, error?.hint, at)
                        if (pendingTv != null) return@showPlayer openPendingTv()
                        if (visible && error != null && castController.isCurrent(item)) choices("投屏播放失败 · ${error.hint}", listOf(
                            "重试投屏" to { castController.action("AVTransport", "Play", mapOf("Speed" to "1")) },
                            "返回本机媒体" to ::localMedia))
                    }) { name, tracks, _ ->
                    if (name == "队列") information("DLNA 队列", "由投屏设备管理上一集和下一集")
                    else if (tracks.isEmpty()) information(name, "没有可用的$name") else choices(name, tracks)
                }
            } catch (error: Exception) {
                castController.closed(item, false, failureMessage(error), 0)
                information("投屏失败", failureMessage(error))
            }
        }
    }

    internal fun findServers() {
        readMedia("正在查找 Emby 和 Jellyfin…", ::discoverServers) { servers ->
            if (servers.isEmpty()) return@readMedia choices("局域网内没有服务器应答", listOf(
                "重新查找" to ::findServers, "手动添加" to ::addServer))
            choices("选择服务器 · 请核对地址", servers.entries.sortedBy { it.value }.map { (address, name) ->
                "$name · $address" to {
                    if (!formVisible) addServer()
                    serverForm.discover(address)
                }
            })
        }
    }

    private fun importAccounts() {
        val input = EditText(activity).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            maxLines = 5
            hint = "地址 | 用户名 | 密码 | 类型（可省略）"
        }
        panel("每行一个账号 · 使用竖线或逗号分隔", listOf("登录并添加" to {
            val lines = input.text.toString()
            input.text.clear()
            submit("正在逐行登录…", { accounts.importLines(lines) }) { result ->
                panel("导入结果", listOf("管理账号" to ::manageAccounts), description = result)
            }
        }, "取消" to {}), input = input)
    }

    private fun activate(id: String) {
        submit("正在连接…", {
            val next = saved(id)
            accounts.select(next.server.account)
            next
        }, success = ::switch)
    }

    private class RouteCandidate(val name: String, val url: String, val savedId: String?, val active: Boolean)

    private fun routeKey(url: String): String {
        val clean = url.trim().trimEnd('/')
        return (if (clean.endsWith("/emby", true)) clean.dropLast(5) else clean).lowercase()
    }

    private fun sameRouteUrl(first: String, second: String) = routeKey(first) == routeKey(second)

    private fun routes(current: Library, duringPlayback: ((RouteCandidate) -> Unit)? = null) {
        val account = current.server.account
        submit("正在检测可用线路…", {
            val savedMap = accounts.list(account)
            val savedCards = accounts.cards().associateBy { it.id }
            val discovered = if (account.jellyfin) emptyList() else {
                val fresh = try {
                    current.server.discoverRoutes()
                } catch (error: Exception) {
                    if (error is InterruptedException || Thread.currentThread().isInterrupted) throw error
                    if (savedMap.size <= 1 && account.rootAddress == account.address && discoveredRoutes[account.rootAddress].isNullOrEmpty()) throw error
                    activity.runOnUiThread {
                        if (visible && library === current) android.widget.Toast.makeText(activity,
                            "无法获取最新线路，显示已保存的线路", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    emptyList()
                }
                if (fresh.isNotEmpty()) {
                    discoveredRoutes[account.rootAddress] = fresh
                    fresh
                } else discoveredRoutes[account.rootAddress].orEmpty()
            }
            val merged = linkedMapOf<String, RouteCandidate>()
            val currentName = discovered.firstOrNull { sameRouteUrl(it.url, account.address) }?.name
                ?: savedCards[account.deviceId]?.label
                ?: account.name
            merged[routeKey(account.address)] = RouteCandidate(currentName, account.address, account.deviceId, true)
            if (!sameRouteUrl(account.rootAddress, account.address)) {
                val rootKey = routeKey(account.rootAddress)
                if (rootKey !in merged) {
                    val rootName = discovered.firstOrNull { sameRouteUrl(it.url, account.rootAddress) }?.name ?: "原始主线路"
                    merged[rootKey] = RouteCandidate(rootName, account.rootAddress, null, false)
                }
            }
            for (route in discovered) {
                val key = routeKey(route.url)
                if (key !in merged) merged[key] = RouteCandidate(route.name, route.url, null, false)
            }
            for ((id, label) in savedMap) {
                if (id == account.deviceId) continue
                val card = savedCards[id] ?: continue
                val key = routeKey(card.address)
                if (key !in merged) merged[key] = RouteCandidate(card.label.ifBlank { label }, card.address, id, false)
            }
            merged.values.toList()
        }) { candidates ->
            val options = candidates.map { candidate ->
                val text = "${candidate.name} · ${candidate.url}"
                when {
                    duringPlayback != null -> (if (candidate.active) "✓  $text" else text) to { if (!candidate.active) duringPlayback(candidate) }
                    candidate.active -> "✓  $text" to { selectAccount(account.deviceId, text) }
                    candidate.savedId != null -> text to { activate(candidate.savedId) }
                    else -> text to { switchToRoute(current, candidate) }
                }
            }
            if (duringPlayback != null) {
                if (candidates.none { !it.active }) return@submit information("切换播放线路", "当前账号没有其他可用线路")
                return@submit choices("切换播放线路", options)
            }
            choices("切换线路 · ${account.name}（共 ${candidates.size} 条）", options + listOf(
                "测速并选择线路" to { measureRoutes(current, candidates) },
                "登录另一条线路" to ::addServer, "全部服务器与账号" to ::manageAccounts))
        }
    }

    private fun switchToRoute(current: Library, candidate: RouteCandidate, play: ((Library) -> Unit)? = null) {
        submit("正在验证并切换至 ${candidate.name}…", {
            val expectedId = current.server.account.serverId.ifBlank { current.server.verifyRoute() }
            val switched = current.server.openRoute(candidate.url, expectedId)
            openLibrary(activity, switched, home(switched.account.deviceId))
        }) { target ->
            commitSource(target, route = true) { play?.invoke(target) }
        }
    }

    private class RouteResult(val candidate: RouteCandidate, val millis: Long?, val failure: String?)

    private fun measureRoutes(current: Library, candidates: List<RouteCandidate>) {
        submit("正在测量线路响应时间…", {
            val expectedId = current.server.account.serverId.ifBlank {
                runCatching { current.server.verifyRoute() }.getOrDefault("")
            }
            val workers = Executors.newFixedThreadPool(4)
            try {
                candidates.map { candidate ->
                    workers.submit<RouteResult> {
                        try {
                            val start = SystemClock.elapsedRealtime()
                            if (candidate.savedId != null) accounts.get(candidate.savedId).server().verifyRoute()
                            else current.server.openRoute(candidate.url, expectedId)
                            RouteResult(candidate, SystemClock.elapsedRealtime() - start, null)
                        } catch (error: Exception) {
                            RouteResult(candidate, null, failureMessage(error))
                        }
                    }
                }.map { it.get() }.sortedBy { it.millis ?: Long.MAX_VALUE }
            } finally {
                workers.shutdown()
            }
        }) { results ->
            fun apply(candidate: RouteCandidate) {
                when {
                    candidate.active -> selectAccount(current.server.account.deviceId, "${candidate.name} · ${candidate.url}")
                    candidate.savedId != null -> activate(candidate.savedId)
                    else -> switchToRoute(current, candidate)
                }
            }
            val options = mutableListOf<Pair<String, () -> Unit>>()
            val fastest = results.firstOrNull { it.millis != null }
            if (fastest != null) {
                options.add("自动选择最快线路 · ${fastest.millis} ms · ${fastest.candidate.name}" to { apply(fastest.candidate) })
            }
            for (result in results) {
                val label = "${result.candidate.name} · ${result.candidate.url}"
                if (result.millis != null) options.add("${result.millis} ms   $label" to { apply(result.candidate) })
                else options.add("$label · ${result.failure}" to { apply(result.candidate) })
            }
            options.add("重新测速" to { measureRoutes(current, candidates) })
            choices("线路响应时间", options)
        }
    }

    private fun editRoute(id: String) {
        submit("正在读取线路…", { accounts.get(id) }) { account ->
            val address = EditText(activity).apply {
                setSingleLine()
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
                hint = "例如 emby.example.com 或 192.168.1.10:8096"
                setText(account.address)
            }
            panel("编辑线路地址", listOf("下一步" to {
                val target = try {
                    com.coveplayer.core.HttpsOrigin.normalizeServerAddress(
                        address.text.toString(), allowLanHttp = lanHttpEnabled)
                } catch (error: Exception) {
                    return@to information("服务器地址", failureMessage(error))
                }
                val password = EditText(activity).apply {
                    setSingleLine()
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                    isSaveEnabled = false
                    hint = "输入密码重新登录"
                }
                panel("${account.name} · $target", listOf("登录并切换" to {
                    val secret = password.text.toString()
                    password.text.clear()
                    submit("正在验证新线路…", {
                        val server = connect(target, account.name, secret, id)
                        if (server.account.userId != account.userId ||
                            account.serverId.isNotBlank() && server.account.serverId != account.serverId) {
                            throw ServerError("新线路的账号或服务器不匹配，请单独添加")
                        }
                        val next = openLibrary(activity, server, home(id))
                        accounts.select(server.account, editing = true)
                        next
                    }, success = ::switch)
                }, "取消" to {}), input = password)
            }, "取消" to {}), input = address)
        }
    }

    private fun selectAccount(id: String, label: String) {
        choices(label, listOf(
            "使用此账号" to { activate(id) },
            "应用内代理" to {
                submit("正在读取线路…", { accounts.cards().first { it.id == id }.address }) { proxySettings(it) }
            },
            "编辑线路地址" to { editRoute(id) },
            "修改线路名称" to {
                val input = EditText(activity).apply {
                    setSingleLine()
                    hint = "留空恢复账号名"
                }
                panel("修改线路名称", listOf("保存" to {
                    val name = input.text.toString()
                    submit("正在保存…", { accounts.rename(id, name) }) { manageAccounts() }
                }, "取消" to {}), input = input)
            },
            "仅从本机移除" to {
                confirmDanger("移除账号", "将从本机移除「$label」，不会删除服务器上的账号和数据。", "移除") {
                    submit("正在移除…", { accounts.remove(id) }) {
                        if (library?.server?.account?.deviceId == id) switch(null)
                        render(library, "已从本机移除")
                    }
                }
            }
        ))
    }

    private fun logout(server: Server) {
        confirmDanger("退出当前账号", "退出「${server.account.displayName} · ${server.account.name}」并清除本机会话？", "退出登录") {
            submit("正在退出…", {
                accounts.remove(server.account.deviceId)
                try {
                    server.logout()
                    "已退出登录"
                } catch (e: Exception) {
                    "本机已退出，服务端注销失败 · ${failureMessage(e)}"
                }
            }) { message ->
                history.clear()
                queue.clear()
                show(null, message)
            }
        }
    }

    private fun Library.place(): Place {
        val list = if (row == 1) resume else videos
        return Place(query, row, focus, list.getOrNull(focus)?.id, cardSelected, actionIndex)
    }

    private fun Library.restore(place: Place) {
        cardSelected = place.card
        actionIndex = place.action
        row = when {
            resume.isEmpty() -> 0
            videos.isEmpty() -> 1
            else -> place.row
        }
        val list = if (row == 1) resume else videos
        focus = list.indexOfFirst { it.id == place.id }.takeIf { it >= 0 }
            ?: place.index.coerceIn(0, list.lastIndex.coerceAtLeast(0))
    }

    private fun browse(query: Query, back: Boolean = false, replace: Boolean = false, restoreId: String? = null) {
        val current = library ?: return
        if (query == current.query && !back && !replace) return
        rememberFolder()
        val target = if (query.home) home(current.server.account.deviceId) else query
        readMedia("正在读取媒体…", { current.load(target) }) { next ->
            val place = when {
                back -> history.removeAt(history.lastIndex)
                replace -> current.place()
                else -> {
                    history.add(current.place())
                    null
                }
            }
            if (place != null && place.query == target) next.restore(place)
            else if (target.settings) next.actionIndex = SettingsSection.GENERAL.focusIndex
            else if (target.home && next.resume.isNotEmpty()) next.row = 1
            else if (restoreId != null) next.focus = next.videos.indexOfFirst { it.id == restoreId }.coerceAtLeast(0)
            show(next)
        }
    }

    private fun rememberFolder() {
        val current = library ?: return
        val q = current.query
        val folder = q.folder ?: return
        val record = JSONObject().put("type", q.type).put("sort", q.sort).put("desc", q.descending)
            .put("filter", q.filter).put("year", q.year).put("genre", q.genre).put("offset", q.offset)
            .put("id", current.videos.getOrNull(current.focus)?.id)
        prefs.edit().putString("folder-$folder", record.toString()).apply()
    }

    fun openFolder(id: String, name: String, collectionType: String = "") {
        if (id.isBlank()) return browse(Query(name))
        val record = JSONObject(prefs.getString("folder-$id", "{}")!!)
        fun optional(key: String) = record.optString(key).ifBlank { null }
        val defaultType = folderItemTypes(collectionType) ?: "Movie,Series"
        val query = Query(name, folder = id, type = record.optString("type", defaultType),
            sort = record.optString("sort", "DateCreated"), descending = record.optBoolean("desc", true),
            filter = optional("filter"), year = optional("year"), genre = optional("genre"), offset = record.optInt("offset"))
        browse(query, restoreId = optional("id"))
    }

    internal fun cancelLoading(): Boolean {
        if (loading == null) return false
        cancelNavigation()
        render(library, "")
        return true
    }

    fun back() {
        if (busy) return
        if (addingServer) {
            cancelNavigation()
            addingServer = false
            serverForm.stop()
            closePhone()
            return render(library, "")
        }
        if (cancelLoading()) return
        if (history.isNotEmpty()) browse(history.last().query, back = true)
        else activity.finish()
    }

    private fun person(person: Person) {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (person.id.isNotBlank()) options.add("查看媒体库作品" to { browse(Query(person.name, person = person.id)) })
        if (person.tmdbId > 0) options.add("TMDB · 人物资料与作品" to {
            queryTmdb({ BroadcastSchedule.person(person.tmdbId, it) }) { profile ->
                panel(profile.name.ifBlank { person.name }, listOf(
                    "查看公开作品" to { showTmdbWorks("TMDB · ${person.name}", profile.works) },
                    "关闭" to {}
                ), description = person.bio.ifBlank { profile.profile.ifBlank { "暂无人物简介" } })
            }
        })
        options.add("关闭" to {})
        panel(person.name, options, description = person.bio.ifBlank { "服务器未提供人物简介" })
    }

    private fun search() {
        val historyKey = "searchHistory"
        val saved = JSONArray(prefs.getString(historyKey, "[]")!!)
        val recent = List(saved.length()) { saved.getString(it) }
        fun rememberTerm(term: String) {
            if (!prefs.getBoolean("rememberSearch", true)) return
            val updated = listOf(term) + recent.filterNot { it.equals(term, ignoreCase = true) }
            prefs.edit().putString(historyKey, JSONArray(updated.take(8)).toString()).apply()
        }
        fun find(term: String) {
            if (term.isEmpty()) return render(library, "请输入搜索词")
            rememberTerm(term)
            val query = Query("搜索 · $term", search = term)
            browse(query, replace = query == library?.query)
        }
        val server = library?.server ?: return
        val input = AutoCompleteTextView(activity).apply {
            setSingleLine()
            threshold = 1
            setDropDownBackgroundDrawable(TvDesign.roundedRect(TvDesign.OVERLAY_ELEVATED,
                TvDesign.virtualDp(activity, TvDesign.RADIUS_SM).toFloat(), 1, TvDesign.OUTLINE))
            dropDownHeight = (112 * resources.displayMetrics.density).toInt()
            hint = "电影、剧集或人物名称"
        }
        val worker = Executors.newSingleThreadExecutor()
        val suggest = Runnable {
            val term = input.text.toString().trim()
            if (term.isEmpty() || worker.isShutdown) return@Runnable
            worker.execute {
                val result = runCatching { server.suggestions(term) }
                activity.runOnUiThread {
                    if (worker.isShutdown || input.text.toString().trim() != term) return@runOnUiThread
                    result.fold({ names ->
                        input.setAdapter(object : ArrayAdapter<String>(activity, android.R.layout.simple_dropdown_item_1line, names) {
                            override fun getView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View {
                                val view = super.getView(position, convertView, parent) as TextView
                                view.setTextColor(TvDesign.TEXT)
                                view.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                                return view
                            }
                        })
                        if (input.hasFocus() && names.isNotEmpty()) input.showDropDown()
                    }, { input.error = "补全失败 · ${failureMessage(it)}" })
                }
            }
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                input.removeCallbacks(suggest)
                if (!input.isPerformingCompletion) input.postDelayed(suggest, 350)
            }
        })
        input.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: android.view.View) = Unit
            override fun onViewDetachedFromWindow(view: android.view.View) {
                input.removeCallbacks(suggest)
                worker.shutdownNow()
            }
        })
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions.add("手机扫码搜索" to ::phoneSetup)
        actions.add("搜索全部服务器" to { searchAll(input.text.toString()) })
        actions.add("搜索影视" to { find(input.text.toString().trim()) })
        actions.add("搜索人物" to {
            val text = input.text.toString().trim()
            if (text.isEmpty()) render(library, "请输入人物姓名")
            else {
                rememberTerm(text)
                submit("正在搜索人物…", { server.people(text) }) { people ->
                    choices("人物", people.map { value -> value.name to { person(value) } })
                }
            }
        })
        if (recent.isNotEmpty() && prefs.getBoolean("rememberSearch", true)) {
            recent.forEach { term -> actions.add("最近搜索    $term" to { find(term) }) }
            actions.add("清空搜索历史" to {
                confirmDanger("清空搜索历史", "将删除本机保存的全部搜索关键词。", "清空") {
                    prefs.edit().remove(historyKey).apply()
                    search()
                }
            })
        }
        actions.add("取消" to {})
        input.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        input.setOnEditorActionListener { _, action, _ ->
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) false else {
                menu?.dismiss()
                find(input.text.toString().trim())
                true
            }
        }
        panel("搜索", actions, input = input)
    }

    private val local = LocalMedia(activity)
    private val offline = OfflineVideos(activity.applicationContext)

    private fun downloads(selected: Int = 0) {
        val records = try {
            offline.list().filter { accounts.allowed(it.owner.substringBefore('/')) }
        } catch (error: ServerError) {
            return information("下载管理", failureMessage(error))
        }
        if (records.isEmpty()) return information("离线视频", "在电影或单集详情中选择下载原片")
        panel("下载管理 · ${records.size} 项", records.mapIndexed { index, record ->
            "${record.title} · ${record.status}" to {
                val actions = mutableListOf<Pair<String, () -> Unit>>()
                val active = offline.active(record)
                if (offline.canPause(record)) actions.add((if (active) "暂停下载" else "暂停自动续传") to {
                    submit("正在暂停下载…", { offline.cancel(record) },
                        recover = { information("暂停下载", it) }) { downloads() }
                })
                if (!active) {
                    val entry = record.entry()
                    if (record.file.isFile) {
                        actions.add("播放" to { playLocal(entry) { downloads(index) } })
                        actions.add("加入队列" to { local.save("queue", local.list("queue") + entry) })
                    } else {
                        val server = library?.server
                        if (server != null && server.account.deviceId == record.owner.substringBefore('/')) {
                            actions.add("继续下载 · 不支持续传时从头开始" to {
                                submit("正在重新获取原片…", {
                                    offline.resume(server, record, server.details(record.owner.substringAfter('/')))
                                }, recover = { information("继续下载", it) }) { downloads() }
                            })
                        } else actions.add("切换到下载账号" to ::chooseAccount)
                    }
                    actions.add("移除下载" to {
                        confirmDanger("移除下载", "将删除「${record.title}」的本机下载文件及记录。", "删除") {
                            submit("正在移除下载…", {
                                offline.remove(record)
                                for (key in listOf("queue", "history")) local.save(key, local.list(key).filter { it.key != entry.key })
                                local.prefs.edit().remove("position-${entry.key}").apply()
                            }, recover = { information("移除失败", it) }) { downloads() }
                        }
                    })
                }
                actions.add("刷新" to { downloads(index) })
                panel(record.title, actions, back = { downloads(index) })
            }
        }, focusIndex = selected)
    }

    private fun pickVideo(folder: Boolean) {
        try {
            local.pick(folder)
        } catch (error: android.content.ActivityNotFoundException) {
            information("本地视频", "系统没有可用的文件选择器")
        }
    }

    private fun addRemote(protocol: String, previous: LocalMedia.Entry? = null, preset: String? = null) {
        val smb = protocol == "SMB"
        val input = EditText(activity).apply {
            setSingleLine()
            hint = if (smb) "例如 192.168.1.10 或 192.168.1.10/Movies" else "https://服务器/目录/"
            setText(preset ?: previous?.uri?.toString().orEmpty())
            setSelection(text.length)
        }
        val title = if (previous == null) "添加 $protocol" else "编辑 $protocol"
        panel(title, listOf("下一步" to {
            val address = input.text.toString().trim()
            inputText(if (smb) "用户名或域名\\用户名 · 匿名留空" else "用户名 · 匿名访问留空") { username ->
                fun connect(password: String) {
                    submit("正在读取 $protocol…", { local.saveRemote(protocol, address, username, password, previous) },
                        recover = { message ->
                            panel("$title 失败", listOf("重试" to { addRemote(protocol, previous) },
                                "返回目录" to ::localMedia), description = message)
                        }) { folder -> openDirectory(folder) }
                }
                if (username.isEmpty()) connect("") else {
                    val password = EditText(activity).apply {
                        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                        isSaveEnabled = false
                    }
                    panel("$protocol 密码", listOf("连接并保存" to {
                        val value = password.text.toString()
                        password.text.clear()
                        connect(value)
                    }), input = password)
                }
            }
        }), input = input, back = ::localMedia)
    }

    private var transfer: WifiTransferServer? = null
    private val received get() = activity.filesDir.resolve("wifi-inbox")

    private fun wifiTransfer() {
        if (!lanHttpEnabled) return information("Wi-Fi 传片", "请先开启局域网 HTTP")
        submit("正在查找本机地址…", { PhoneSetup.addresses() }) { addresses ->
            if (addresses.isEmpty()) return@submit information("Wi-Fi 传片", "请连接可信局域网")
            fun open(ip: java.net.Inet4Address) {
                val server = try { WifiTransferServer(ip, received) } catch (_: java.io.IOException) {
                    return information("Wi-Fi 传片", "无法监听当前网络地址")
                }
                transfer = server
                val qr = android.widget.ImageView(activity).apply { setImageBitmap(PhoneSetup.qrBitmap(server.url)) }
                val status = android.widget.TextView(activity).apply {
                    setTextColor(TvDesign.TEXT)
                    maxLines = 3
                    gravity = android.view.Gravity.CENTER
                }
                val update = object : Runnable {
                    override fun run() {
                        if (transfer !== server) return
                        val files = received.listFiles().orEmpty().filterNot { it.name.startsWith('.') }
                        status.text = server.status + "\n已接收 ${files.size} 个文件 · " +
                            files.sortedByDescending { it.lastModified() }.take(3).joinToString("、") { it.name }
                        status.postDelayed(this, 650)
                    }
                }
                panel("Wi-Fi 传片 · 配对码 ${server.code}", listOf("结束接收并查看文件" to ::inbox, "关闭" to {}),
                    description = server.url, status = status, qr = qr, onDismiss = {
                        status.removeCallbacks(update)
                        if (transfer === server) transfer = null
                        server.close()
                    })
                update.run()
                kotlin.concurrent.thread(name = "WifiTransfer") { server.serve() }
            }
            if (addresses.size == 1) open(addresses.first())
            else choices("选择电视地址", addresses.map { ip -> ip.hostAddress.orEmpty() to { open(ip) } })
        }
    }

    private var activeScan: LibraryScan? = null
    private val scraped by lazy { ScrapedLibraryStore(activity) }

    private fun scrapedLibraries() {
        submit("正在读取媒体库…", { scraped.roots() }) { roots ->
            val actions = mutableListOf<Pair<String, () -> Unit>>()
            actions.add("添加刮削目录" to {
                val inbox = LocalMedia.Entry(Uri.fromFile(received), "Wi-Fi 接收目录", true)
                val folders = local.storageRoots() + local.list("folders") + inbox
                panel("选择目录 · 打开后可选子目录", folders.map { folder ->
                    "${folder.uri.scheme} · ${folder.name}" to {
                        if (folder === inbox) scanLibrary(inbox) else openDirectory(folder)
                    }
                }, back = ::scrapedLibraries)
            })
            for ((root, status) in roots) actions.add("${root.name} · $status" to { libraryMenu(root) })
            panel("我的刮削媒体库", actions, back = ::localMedia)
        }
    }

    private fun libraryMenu(root: LocalMedia.Entry) {
        panel(root.name, listOf(
            "海报墙" to { scrapedWall(root) },
            "匹配管理与纠错" to { scrapedWall(root, true) },
            "增量重扫" to { scanLibrary(root) },
            "移除刮削目录" to {
                if (activeScan?.root?.key == root.key) {
                    information("移除刮削目录", "此目录正在扫描，请等待扫描结束后再移除")
                } else {
                    confirmDanger("移除刮削目录", "移除「${root.name}」及其刮削索引？原视频和附件会保留。", "移除") {
                        submit("正在移除刮削目录…", { scraped.removeRoot(root.key) }, recover = {
                            information("移除刮削目录失败", it)
                        }) { scrapedLibraries() }
                    }
                }
            }
        ), back = ::scrapedLibraries)
    }

    private fun scanLibrary(root: LocalMedia.Entry, retryIds: Set<String>? = null) {
        if (activeScan != null) return information("媒体库", "请等待当前扫描结束")
        if (root.uri == Uri.fromFile(received)) received.mkdirs()
        val scan = LibraryScan(scraped, local, MetadataRepository(activity, library?.server?.account),
            activity.cacheDir.resolve("scraped-art"), root, retryIds)
        activeScan = scan
        var progressDialog: Dialog? = null
        fun showProgress() {
            val text = TextView(activity).apply { setTextColor(TvDesign.TEXT); maxLines = 3 }
            val update = object : Runnable {
                override fun run() {
                    text.text = scan.progress
                    text.postDelayed(this, 400)
                }
            }
            val cancel = { scan.cancelled = true }
            panel("扫描 · ${root.name}", listOf(
                (if (scan.paused) "继续" else "暂停") to { scan.paused = !scan.paused; showProgress() },
                "取消扫描" to cancel
            ), status = text, onDismiss = { text.removeCallbacks(update) }, back = cancel)
            progressDialog = menu
            update.run()
        }
        showProgress()
        kotlin.concurrent.thread(name = "LibraryScan") {
            val result = try { scan.scan() } catch (_: Exception) { "扫描失败，请检查存储空间和目录权限" }
            activity.runOnUiThread {
                activeScan = null
                if (!visible || scan.cancelled || progressDialog !== menu) return@runOnUiThread
                progressDialog?.dismiss()
                panel(root.name, listOf("海报墙" to { scrapedWall(root) }, "匹配管理与纠错" to { scrapedWall(root, true) }),
                    description = result, back = ::scrapedLibraries)
            }
        }
    }

    private fun scrapedWall(root: LocalMedia.Entry, manage: Boolean = false) {
        submit("读取作品…", { scraped.files(root.key) }) { files ->
            val back = { libraryMenu(root) }
            if (files.isEmpty()) return@submit panel(root.name, listOf("重新扫描" to { scanLibrary(root) }), "暂无媒体", back = back)
            if (manage) {
                val ordered = files.sortedBy { !it.data.has("issue") || it.data.optBoolean("ignored") }
                val retryIds = ordered.filter { it.data.has("issue") && !it.data.optBoolean("ignored") &&
                    !it.data.optBoolean("manual") }.mapTo(mutableSetOf()) { it.file.key }
                fun page(start: Int) {
                    val actions = mutableListOf<Pair<String, () -> Unit>>()
                    if (start == 0 && retryIds.isNotEmpty()) {
                        actions.add("批量重试未匹配文件 · ${retryIds.size} 个" to { scanLibrary(root, retryIds) })
                    }
                    for (row in ordered.drop(start).take(30)) {
                        val state = if (row.data.optBoolean("ignored")) "已忽略" else row.data.optString("issue", row.label)
                        actions.add("$state · ${row.file.name}" to { correctFile(root, row) { page(start) } })
                    }
                    if (start > 0) actions.add("上一页" to { page(start - 30) })
                    if (ordered.size > start + 30) actions.add("下一页" to { page(start + 30) })
                    panel("匹配管理与纠错", actions, back = back)
                }
                return@submit page(0)
            }
            val works = files.filterNot { it.data.optBoolean("ignored") }.groupBy { it.work }
            val cards = works.values.map { group ->
                val row = group.first()
                val data = row.data
                val video = local.video(row.file, 0, null).copy(title = row.title, poster = data.optString("poster"),
                    background = data.optString("background"), logo = data.optString("logo"), series = row.episode > 0,
                    year = data.optString("year"), overview = data.optString("overview"))
                val label = if (video.series) "${group.distinctBy { it.season to it.episode }.size} 集" else "${group.size} 个版本"
                AggregateCard("${video.year}  $label", null, video) { scrapedDetail(root, group) }
            }
            if (cards.isEmpty()) return@submit information(root.name, "全部文件已忽略")
            if (activity is AggregatePresenter) return@submit activity.presentAggregate(root.name, cards, cardScale)
            val grid = AggregateGrid(activity, root.name, cards, cardScale)
            menu = grid
            grid.setOnDismissListener { if (menu === grid) menu = null }
            grid.show()
        }
    }

    private fun scrapedDetail(root: LocalMedia.Entry, group: List<ScrapedFile>) {
        val row = group.first()
        val data = row.data
        val cast = data.optJSONArray("people")
        val people = if (cast == null) "" else (0 until cast.length()).joinToString("、") { cast.getString(it) }
        val detail = listOf(data.optString("year"), data.optString("genres"), data.optString("overview"), people)
            .filter { it.isNotBlank() }.joinToString("\n\n")
        val restore = { scrapedDetail(root, group) }
        fun versions(rows: List<ScrapedFile>, back: () -> Unit) {
            panel(rows.first().label, rows.map { item ->
                val at = local.position(item.file)
                val play = if (at > 0) "续播 ${at / 60000} 分钟" else "播放"
                "$play · ${item.data.optString("quality")} · ${item.file.name}" to {
                    playLocal(item.file, folder = item.folder, restore = restore)
                }
            } + listOf("加入播放队列" to {
                panel("选择版本", rows.map { item -> item.file.name to {
                    local.save("queue", local.list("queue") + item.file)
                    restore()
                } }, back = back)
            }), description = detail, back = back)
        }
        if (row.episode == 0) return versions(group) { scrapedWall(root) }
        val seasons = group.groupBy { it.season }.toSortedMap()
        panel(row.title, seasons.map { (number, files) ->
            val episodes = files.groupBy { it.episode }.toSortedMap()
            "第 $number 季 · ${episodes.size} 集" to {
                fun showSeason() {
                    val actions = episodes.values.map { rows ->
                        "${rows.first().label} · ${rows.size} 个版本" to { versions(rows, ::showSeason) }
                    }
                    panel("${row.title} · 第 $number 季", actions + listOf("本季加入播放队列" to {
                        local.save("queue", local.list("queue") + episodes.values.map { it.first().file })
                        restore()
                    }), back = restore)
                }
                showSeason()
            }
        }, description = detail, back = { scrapedWall(root) })
    }

    private fun correctFile(root: LocalMedia.Entry, row: ScrapedFile, back: () -> Unit) {
        val repo = MetadataRepository(activity, library?.server?.account)
        fun save(changes: JSONObject) {
            submit("保存匹配…", { scraped.correct(row, changes) }) { scrapedWall(root, true) }
        }
        fun search(series: Boolean) = prompt("输入片名", false) { term ->
            submit("正在搜索 TMDB…", { repo.searchTitles(term, series) }) { matches ->
                if (matches.isEmpty()) return@submit information("TMDB", "无匹配结果")
                panel("选择作品", matches.map { (id, title) -> title to {
                    submit("读取元数据…", { repo.scrape(local.video(row.file, 0, null).copy(tmdbId = id, series = series)) }) { data ->
                        if (data == null) information("TMDB", "未能读取作品") else {
                            data.put("season", if (series) row.season.coerceAtLeast(1) else 0)
                            data.put("episode", if (series) row.episode.coerceAtLeast(1) else 0)
                            save(data.put("ignored", false))
                        }
                    }
                } }, back = back)
            }
        }
        val ignored = row.data.optBoolean("ignored")
        panel(row.file.name, listOf(
            "播放原文件" to { playLocal(row.file, folder = row.folder, restore = back) },
            "搜索 TMDB 电影" to { search(false) }, "搜索 TMDB 剧集" to { search(true) },
            "修改季集号" to { prompt("输入季集号，如 S02E03", false) { value ->
                val parsed = scrapeTitle("$value.mkv")
                if (parsed.episode == 0) information("季集号", "请输入 S02E03 格式")
                else save(JSONObject().put("season", parsed.season).put("episode", parsed.episode).put("episodeName", ""))
            } },
            (if (ignored) "恢复显示" else "忽略文件") to { save(JSONObject().put("ignored", !ignored)) }
        ) + if (row.data.optBoolean("manual")) listOf("解除匹配锁定" to {
            confirmDanger("解除匹配锁定", "下次识别时允许替换「${row.file.name}」的手动匹配结果。", "解除") {
                save(JSONObject().put("manual", false))
            }
        }) else emptyList(), back = back)
    }

    private fun inbox() {
        val files = received.listFiles().orEmpty().filter { it.isFile && !it.name.startsWith('.') }.sortedBy { it.name }
        val folder = LocalMedia.Entry(Uri.fromFile(received), "Wi-Fi 接收目录", true)
        val rows = files.map { file -> file.name to {
            val actions = mutableListOf<Pair<String, () -> Unit>>()
            if (isVideoFile(file.name)) actions.add("播放" to {
                playLocal(LocalMedia.Entry(Uri.fromFile(file), file.name), folder = folder, restore = ::inbox)
            }) else if (isSidecarFile(file.name)) actions.add("选择影片加载附件" to {
                choices("选择影片", files.filter { isVideoFile(it.name) }.map { movie -> movie.name to {
                    val target = received.resolve(movie.nameWithoutExtension + "." + file.extension)
                    if (target != file && (target.exists() || !file.renameTo(target))) information("关联附件", "同名附件已存在或无法重命名")
                    else playLocal(LocalMedia.Entry(Uri.fromFile(movie), movie.name), folder = folder, restore = ::inbox)
                } })
            }) else actions.add("安装字幕字体" to {
                submit("正在安装字体…", { installFont(file.name, file.readBytes()) }) { information("字幕字体", it) }
            })
            actions.add("删除" to { confirmDanger("删除文件", file.name, "删除") {
                if (file.delete()) inbox() else information("删除失败", file.name)
            } })
            choices(file.name, actions)
        } }
        choices("Wi-Fi 接收目录", listOf("开始接收" to ::wifiTransfer, "加入刮削媒体库" to { scanLibrary(folder) }) + rows)
    }

    fun localMedia() {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add("我的刮削媒体库（海报墙）" to ::scrapedLibraries)
        options.add("Wi-Fi 传片" to ::wifiTransfer)
        options.add("Wi-Fi 接收目录" to ::inbox)
        options.add("打开视频" to { pickVideo(false) })
        for (root in local.storageRoots()) options.add("浏览 ${root.name}" to { openDirectory(root) })
        options.add("下载管理" to { downloads() })
        options.add("添加 SMB" to { addRemote("SMB") })
        options.add("发现局域网 SMB" to {
            submit("正在发现 SMB 主机…", { SmbMedia.discoverHosts(activity) }, recover = {
                information("SMB 发现", "无法扫描当前局域网")
            }) { hosts ->
                if (hosts.isEmpty()) information("SMB 发现", "没有发现开放 445 端口的主机")
                else choices("局域网 SMB 主机", hosts.map { host ->
                    val label = listOfNotNull(host.name, host.address,
                        host.shareCount?.let { "匿名可见共享 $it 个" }).joinToString(" · ")
                    label to { addRemote("SMB", preset = "smb://${host.address}") }
                })
            }
        })
        options.add("添加 WebDAV" to { addRemote("WebDAV") })
        if (android.os.Build.VERSION.SDK_INT >= 21) options.add("添加目录" to { pickVideo(true) })
        options.add("播放队列" to { localQueue() })
        val history = local.list("history")
        if (history.isNotEmpty()) options.add("最近播放" to { localList("最近播放", history) })
        for (folder in local.list("folders")) options.add("目录 · ${folder.name}" to { openDirectory(folder) })
        panel("本地与网络存储", options)
    }

    private fun openFile(uri: Uri, folder: Boolean, persist: Boolean) {
        submit("正在读取本地媒体…", { local.read(uri, folder, persist) }, recover = {
            information("本地视频", "无法读取文件或目录，请通过系统选择器重新授权")
        }) { entry ->
            if (folder) {
                local.save("folders", listOf(entry) + local.list("folders"))
                localMedia()
            } else if (visible) playLocal(entry)
        }
    }

    private fun removeFolder(folder: LocalMedia.Entry) {
        choices("移除目录及对应的历史与队列记录？", listOf("取消" to {}, "移除" to {
            submit("正在移除目录…", { local.removeFolder(folder) }, recover = {
                information("目录移除失败", it)
            }) { localMedia() }
        }))
    }

    private fun openDirectory(folder: LocalMedia.Entry, parent: (() -> Unit)? = null) {
        submit("正在读取目录…", { local.children(folder) }, recover = {
            val actions = mutableListOf<Pair<String, () -> Unit>>()
            actions.add("重试" to { openDirectory(folder, parent) })
            if (parent == null) actions.add("移除目录记录" to { removeFolder(folder) })
            if (parent == null && folder.source.isNotEmpty()) actions.add("编辑连接" to { editFolder(folder) })
            panel("无法读取目录", actions, description = it, back = parent ?: ::localMedia)
        }) { entries ->
            localList(folder.name, entries, folder = folder, parent = parent)
        }
    }

    private fun editFolder(folder: LocalMedia.Entry) {
        addRemote(if (folder.uri.scheme == "smb") "SMB" else "WebDAV", folder)
    }

    private fun localList(title: String, entries: List<LocalMedia.Entry>, offset: Int = 0,
                          folder: LocalMedia.Entry? = null, parent: (() -> Unit)? = null, selected: Int = 0) {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        fun page(start: Int, focus: Int = 0) = localList(title, entries, start, folder, parent, focus)
        if (parent != null) options.add("上级目录" to parent)
        if (folder != null) options.add("将此目录加入刮削媒体库" to { scanLibrary(folder) })
        for (entry in entries.drop(offset).take(30)) {
            val index = options.size
            val restore = { page(offset, index) }
            if (entry.folder) options.add("目录    ${entry.name}" to { openDirectory(entry, restore) })
            else if (entry.iso) options.add(entry.name to { openIso(entry, restore) })
            else options.add(entry.name to {
                val position = local.position(entry)
                val actions = mutableListOf<Pair<String, () -> Unit>>()
                if (position > 0) actions.add("继续播放 · %d:%02d".format(position / 60000, position / 1000 % 60) to {
                    playLocal(entry, folder = folder, restore = restore)
                })
                actions.add("从头播放" to { playLocal(entry, at = 0, folder = folder, restore = restore) })
                actions.add("加入播放队列" to {
                    local.save("queue", local.list("queue") + entry)
                    restore()
                })
                panel(entry.name, actions, back = restore)
            })
        }
        if (offset > 0) options.add("上一页" to { page(offset - 30) })
        if (offset + 30 < entries.size) options.add("下一页" to { page(offset + 30) })
        if (folder != null) {
            val videos = entries.filterNot { it.folder || it.iso }
            if (videos.isNotEmpty()) options.add("本目录视频加入队列" to {
                local.save("queue", local.list("queue") + videos)
                localQueue()
            })
            if (parent == null) {
                if (folder.source.isNotEmpty()) options.add("编辑连接" to { editFolder(folder) })
                options.add("移除目录记录" to { removeFolder(folder) })
            }
        }
        val count = if (entries.isEmpty()) "空目录" else "${offset + 1}–${minOf(offset + 30, entries.size)} / ${entries.size}"
        val path = if (folder != null && parent != null) folder.uri.lastPathSegment?.takeIf { folder.source.isEmpty() }
            ?: folder.uri.path else null
        panel("${path ?: title}   ·   $count", options, back = parent ?: ::localMedia, focusIndex = selected)
    }

    private fun strip(server: Server?, current: String, title: String, items: List<StripItem>,
                      previous: (() -> Unit)? = null, next: (() -> Unit)? = null,
                      ranges: (() -> Unit)? = null, play: (String) -> Unit) {
        val playing = player ?: return
        if (items.isEmpty()) return information(title, "没有可播放内容")
        menu?.dismiss()
        val dialog = PlayerStrip(activity, server, current, title, items, previous, next, ranges, {
            playing.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DPAD_UP))
            playing.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DPAD_UP))
        }, play)
        menu = dialog
        dialog.setOnDismissListener { if (menu === dialog) menu = null }
        dialog.show()
    }

    private fun localQueue(focusIndex: Int = 0, focusKey: String? = null,
                           start: (LocalMedia.Entry) -> Unit = { playLocal(it, true) }) {
        if (!visible || busy) return
        cancelLoading()
        val entries = local.list("queue")
        if (entries.isEmpty()) return information("本地播放队列", "从最近播放或目录加入视频")
        val selected = focusKey?.let { key -> entries.indexOfFirst { it.key == key } } ?: -1
        fun update(items: List<LocalMedia.Entry>, index: Int) {
            local.save("queue", items)
            remotePlayback?.refreshQueue?.invoke(local.list("queue").map { it.key })
            // 列表和操作页都捕获了编辑前的快照，返回时不能再选中已删除的项目。
            (menu as? PlayerMenu)?.dismiss()
            localQueue(index, start = start)
        }
        panel("本地播放队列", entries.mapIndexed { index, entry -> entry.name to {
            choices(entry.name, listOf("从这里播放" to { start(entry) },
                "移到队首" to { update(listOf(entry) + entries, 0) },
                "从队列移除" to { update(entries - entry, index) }))
        } }, focusIndex = if (selected >= 0) selected else focusIndex)
    }

    private fun nextPrompt(title: String, onCancel: () -> Unit, play: () -> Unit) {
        val held = playbackHost.pending
        fun active() = visible && player == null && playbackHost.pending === held && !playbackHost.expirePending()
        val next = { if (active()) play() }
        val cancel = { if (active()) onCancel() }
        if (autoNext) {
            panel(title, listOf("立即播放" to next, "取消连播" to cancel), countdown = next, back = cancel)
        } else {
            panel("下一集 · $title", listOf("立即播放" to next, "返回" to cancel), back = cancel)
        }
    }

    private fun resumePosition(raw: Long): Long {
        if (raw <= 0L) return 0L
        val backMs = prefs.getInt("resumeBackSeconds", 5) * 1000L
        return (raw - backMs).coerceAtLeast(0L)
    }

    private fun openIso(entry: LocalMedia.Entry, restore: (() -> Unit)?) {
        submit("正在读取蓝光镜像…", { local.isoEntries(entry) }, recover = {
            information(entry.name, it)
        }) { entries ->
            if (visible) localList(entry.name, entries, parent = restore ?: ::localMedia)
        }
    }

    private fun playLocal(entry: LocalMedia.Entry, queued: Boolean = false, at: Long = local.position(entry),
                          folder: LocalMedia.Entry? = null, resumeBack: Boolean = true,
                          restore: (() -> Unit)? = null) {
        if (!visible) return
        if (entry.iso) {
            playbackHost.abortPending()
            val back = if (queued && restore == null) ({ localQueue(focusKey = entry.key) }) else restore
            return openIso(entry, back)
        }
        val startAt = if (resumeBack && at > 0L) resumePosition(at) else at
        if (!privatePlayback) local.save("history", (listOf(entry) + local.list("history")).take(100))
        submit("正在打开视频…", {
            val (stream, smb) = local.stream(entry, startAt)
            Triple(stream, smb, local.bluRayTitle(entry))
        }, recover = { information(entry.name, it) }) { (stream, smb, title) ->
            if (visible) startLocal(entry, queued, stream, smb, folder, restore, title)
        }
    }

    private fun startLocal(entry: LocalMedia.Entry, queued: Boolean, stream: com.coveplayer.core.Stream,
                           smb: SmbMedia?, folder: LocalMedia.Entry?, restore: (() -> Unit)?, title: BluRayTitle?) {
        val sidecars = java.util.concurrent.atomic.AtomicReference<List<Pair<String, () -> java.io.InputStream>>>(emptyList())
        var receiveXml: ((List<Pair<String, () -> java.io.InputStream>>) -> Unit)? = null
        val activeDialog = arrayOfNulls<android.app.Dialog>(1)
        var nextAngle: (() -> Unit)? = null
        val queue = local.list("queue")
        val initialIndex = queue.indexOfFirst { it.key == entry.key }
        fun returnToSource() {
            if (!visible) return
            if (restore != null) restore()
            else if (queued) localQueue(initialIndex, entry.key)
        }
        fun adjacent(forward: Boolean): LocalMedia.Entry? {
            val entries = local.list("queue")
            val index = entries.indexOfFirst { it.key == entry.key }
            if (index < 0) return null
            return entries.getOrNull(index + if (forward) 1 else -1)
        }
        fun playQueued(next: LocalMedia.Entry) {
            playLocal(next, true, folder = folder?.takeIf { next.key == entry.key }, restore = restore)
        }
        val dialog = activity.showPlayer(null, stream, local.video(entry, stream.positionMs, title), local.prefs,
            ::choices, ::information, ::pickSubtitle, ::prompt, smb = smb, settings = prefs, queueKeys = queue.map { it.key },
            hasNextCandidate = queued, onTransitionCancelled = ::returnToSource,
            sidecarSubtitles = { sidecars.get() }, registerXml = { receiveXml = it }, remoteControl = ::updateRemotePlayback, host = playbackHost, ownsDialog = { player === it }, bluRay = title,
            remoteEpisode = if (queued) ({ forward, replace ->
                val next = adjacent(forward)
                if (next == null) false else {
                    replace { playQueued(next) }
                    true
                }
            }) else null,
            changeAngle = { angle, position ->
                val selected = BluRayMedia.withAngle(entry.uri, angle, BluRayMedia.playlist(entry.uri))
                val next = LocalMedia.Entry(selected, entry.name, entry.folder, entry.source)
                nextAngle = { playLocal(next, queued, position, folder, resumeBack = false, restore = restore) }
                activeDialog[0]?.dismiss()
            },
            onClose = { ended, error, position ->
                player = null
                if (pendingTv != null) return@showPlayer openPendingTv()
                if (visible) nextAngle?.let { return@showPlayer it() }
                menu?.dismiss()
                if (visible && error != null) choices(error.hint, listOf("重试" to { playLocal(entry, queued, position, folder, resumeBack = false, restore = restore) },
                    "重新选择文件" to { pickVideo(false) }))
                else if (visible && ended && queued) {
                    val next = adjacent(true)
                    val cancel = {
                        playbackHost.abortPending()
                        returnToSource()
                    }
                    if (next == null) cancel() else nextPrompt(next.name, cancel) { playQueued(next) }
                } else returnToSource()
            }) { name, tracks, change ->
                if (name == "浏览队列") {
                    val entries = local.list("queue")
                    strip(null, entry.key, "本地播放队列", entries.map { StripItem(it.key, it.name) }) { key ->
                        val next = entries.first { it.key == key }
                        change { playQueued(next) }
                    }
                } else if (name == "队列") localQueue { next -> change { playQueued(next) } }
                else if (tracks.isEmpty()) information(name, "没有可用的$name")
                else choices(name, tracks)
            }
        activeDialog[0] = dialog
        player = dialog
        browsing.execute {
            val found = local.siblingSubtitles(entry, folder)
            val (xml, subtitles) = found.partition { it.first.endsWith(".xml", true) }
            sidecars.set(subtitles)
            activity.runOnUiThread {
                if (visible && dialog.isShowing && player === dialog) receiveXml?.invoke(xml)
            }
        }
    }

    internal fun homeShortcuts(current: Library) = choices("更多", actions(current))

    private fun libraryStatistics(server: Server) {
        submit("正在读取媒体库统计…", { server.libraryCounts() },
            recover = { information("媒体库统计", it) }) { counts ->
            if (counts.isEmpty()) information("媒体库统计", "服务器没有提供统计数据")
            else information("媒体库统计", counts.entries.joinToString("\n") { (key, value) ->
                val label = when (key) {
                    "movies" -> "电影"
                    "series" -> "剧集"
                    "episodes" -> "单集"
                    "songs" -> "歌曲"
                    "albums" -> "专辑"
                    "videos" -> "视频"
                    else -> key
                }
                "$label  $value"
            })
        }
    }

    /** 播放对话框仍在显示时由宿主 Activity 请求进入系统画中画。 */
    internal fun enterPictureInPicture(): Boolean {
        if (accounts.unlocked || player?.isShowing != true || menu?.isShowing == true || android.os.Build.VERSION.SDK_INT < 26 ||
            !activity.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) return false
        return runCatching {
            val params = android.app.PictureInPictureParams.Builder()
                .setAspectRatio(android.util.Rational(16, 9)).build()
            activity.enterPictureInPictureMode(params)
        }.getOrDefault(false)
    }

    internal fun openLibraries() {
        val current = library ?: return
        val read = current.cache.Read(allowStale = true)
        readMedia("正在读取媒体库…", { read.folders() }) { folders ->
            if (read.stale) browsing.execute {
                runCatching { current.cache.Read().folders() }.onFailure { error ->
                    activity.runOnUiThread {
                        if (visible && library === current) android.widget.Toast.makeText(activity,
                            "媒体库刷新失败 · ${failureMessage(error)}", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
            folderCards = folders
            history.add(current.place())
            show(current.folderPage())
        }
    }

    internal fun openResources() {
        val current = library ?: return
        history.add(current.place())
        show(current.resourcePage())
    }

    internal fun openDownloads() = downloads()

    internal fun openRoutes() { library?.let(::routes) }

    internal fun cacheServerName(id: String, name: String) {
        runCatching { accounts.updateServerName(id, name) }
    }

    internal fun openHomeFromResource() {
        val current = library ?: return
        rememberFolder()
        readMedia("正在刷新…", { current.load(home(current.server.account.deviceId)) }, ::switch)
    }

    internal fun editServerCard(id: String, label: String) = selectAccount(id, label)

    internal fun editAccountAddress(id: String) = editRoute(id)

    internal fun renameAccountCard(id: String) {
        val input = EditText(activity).apply {
            setSingleLine()
            hint = "留空恢复账号名"
        }
        panel("修改显示名称", listOf("保存" to {
            val name = input.text.toString()
            submit("正在保存…", { accounts.rename(id, name) }) {
                val current = library
                if (current != null && current.query.resources) show(current.resourcePage())
                else manageAccounts()
            }
        }, "取消" to {}), input = input)
    }

    internal fun removeAccountCard(id: String, label: String) {
        confirmDanger("删除服务器卡片", "将从本机移除「$label」，不会删除服务器上的账号和数据。", "删除") {
            submit("正在移除…", { accounts.remove(id) }) {
                val current = library
                when {
                    current?.server?.account?.deviceId == id -> switch(null)
                    current != null && current.query.resources -> show(current.resourcePage(), "已从本机移除")
                    else -> render(current, "已从本机移除")
                }
            }
        }
    }

    internal fun browseSection(query: Query) = browse(query)

    internal fun searchHistory(): List<String> {
        if (!prefs.getBoolean("rememberSearch", true)) return emptyList()
        val saved = JSONArray(prefs.getString("searchHistory", "[]")!!)
        return List(saved.length()) { saved.getString(it) }
    }

    internal fun rememberSearchTerm(term: String) {
        val clean = term.trim()
        if (clean.isEmpty() || !prefs.getBoolean("rememberSearch", true)) return
        val saved = JSONArray(prefs.getString("searchHistory", "[]")!!)
        val recent = List(saved.length()) { saved.getString(it) }
        val updated = listOf(clean) + recent.filterNot { it.equals(clean, ignoreCase = true) }
        prefs.edit().putString("searchHistory", JSONArray(updated.take(8)).toString()).apply()
    }

    internal fun clearSearchHistory(onCleared: () -> Unit = {}) {
        confirmDanger("清空搜索历史", "将删除本机保存的全部搜索关键词。", "清空") {
            prefs.edit().remove("searchHistory").apply()
            onCleared()
        }
    }

    internal fun searchPeople(term: String) {
        val text = term.trim()
        val server = library?.server ?: return
        if (text.isEmpty()) return render(library, "请输入人物姓名")
        rememberSearchTerm(text)
        submit("正在搜索人物…", { server.people(text) }) { people ->
            choices("人物", people.map { value -> value.name to { person(value) } })
        }
    }

    internal fun openSearchPage() {
        val current = library ?: return
        if (fullScreenSearch) {
            if (current.query.searchPage) return
            history.add(current.place())
            show(current.searchPage())
        } else {
            search()
        }
    }

    fun navigation(): List<Pair<String, () -> Unit>> = listOf(
        "首页" to {
            val current = library
            rememberFolder()
            if (current != null) readMedia("正在刷新…", { current.load(home(current.server.account.deviceId)) }, ::switch)
        },
        "资源库" to ::openResources,
        "收藏" to { browse(Query("我的收藏", favorites = true)) },
        "搜索" to ::openSearchPage,
        "设置" to { browse(Query("设置", settings = true)) }
    )

    private fun pickQuality(selected: Int, apply: (Int) -> Unit) {
        choices("画质与播放方式", qualities.mapIndexed { i, name ->
            (if (i == selected) "✓  $name" else name) to { apply(i) }
        })
    }

    private fun queueEntries(): JSONArray {
        val entries = JSONArray()
        queue.forEach { (id, title) -> entries.put(JSONObject().put("id", id).put("title", title)) }
        return entries
    }

    private fun saveQueue(current: Library) {
        legacy.edit().putString("queue-${current.server.account.deviceId}", queueEntries().toString()).apply()
        remotePlayback?.refreshQueue?.invoke(queue.keys.toList())
        (menu as? PlayerMenu)?.dismiss()
    }

    private fun queueMenu(current: Library, start: (String) -> Unit) {
        if (queue.isEmpty()) {
            information("播放队列", "在电影或单集详情中选择「加入播放队列」。")
            return
        }
        val options = queue.map { (id, title) ->
            val label = if (current.item?.id == id) "✓  $title" else title
            label to {
                choices(title, listOf("从这里播放" to { start(id) }, "移到队首" to {
                    val rest = queue.toMap()
                    queue.clear()
                    queue[id] = title
                    queue.putAll(rest)
                    saveQueue(current)
                    queueMenu(current, start)
                }, "从队列移除" to {
                    queue.remove(id)
                    saveQueue(current)
                    queueMenu(current, start)
                }))
            }
        }
        choices("播放队列 · ${queue.size}", options + ("清空队列" to {
            confirmDanger("清空播放队列", "将清空当前全部 ${queue.size} 个待播项目。", "清空") {
                queue.clear()
                saveQueue(current)
            }
        }))
    }

    private fun onBackupSaved(folder: LocalMedia.Entry, name: String) {
        library?.let { current ->
            val refreshed = Library(current.server, current.images, current.query, current.page, current.item, current.resume, current.cache)
            refreshed.actionIndex = current.actionIndex
            show(refreshed)
        }
        if (prefs.getString("syncFolder", null) == folder.source && prefs.getString("syncName", null) == name) {
            ProfileBackup.link(prefs, folder, name)
            information("偏好已保存", "自动同步基准已更新")
            return
        }
        choices("操作成功 · 切换到此账号或启动时自动同步 $name？", listOf(
            "仅本次" to {}, "使用此备份自动同步" to { ProfileBackup.link(prefs, folder, name) }))
    }

    private fun syncPreferences() {
        if (android.os.Build.VERSION.SDK_INT < 19) return cloudPreferences()
        choices("偏好备份与同步", listOf(
            "仅导出偏好" to { pickBackup(EXPORT_PREFERENCES) },
            "导出偏好、播放队列与片段标记" to {
                choices("文件将明文包含片名、媒体编号、服务器和用户编号", listOf(
                    "取消" to {}, "继续导出" to { pickBackup(EXPORT_WITH_MEDIA) }))
            },
            "从文件恢复" to { pickBackup(IMPORT_BACKUP) },
            "WebDAV 备份与自动同步" to ::cloudPreferences))
    }

    private fun pickBackup(code: Int) {
        val account = library?.server?.account
        if (code != IMPORT_ACCOUNTS && account == null) return
        if (code == EXPORT_WITH_MEDIA && account?.serverId.isNullOrBlank()) return information("导出失败", "当前账号缺少服务器编号")
        backupOwner = account?.deviceId
        val export = code == EXPORT_ACCOUNTS || code == EXPORT_PREFERENCES || code == EXPORT_WITH_MEDIA
        val action = if (export) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT
        val intent = Intent(action).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(if (export) "application/json" else "*/*")
        if (export) intent.putExtra(Intent.EXTRA_TITLE, "coveplayer-tv.json")
        try {
            activity.startActivityForResult(intent, code)
        } catch (error: android.content.ActivityNotFoundException) {
            backupOwner = null
            information("偏好备份", "电视上没有可用的文件选择器")
        }
    }

    private fun restoreCove(source: () -> JSONObject) {
        val settings = prefs
        submit("正在读取原版偏好…", { ProfileBackup.importCove(settings, source()) },
            recover = { information("导入失败", it) }) { (backup, summary) ->
            if (!visible) return@submit
            panel("仅更新以下偏好 · 弹幕使用最接近的档位", listOf("取消" to {}, "确认导入" to {
                submit("正在保存偏好…", { ProfileBackup.restore(settings, backup) },
                    recover = { information("导入失败", it) }) { information("原版偏好", "已导入所列设置") }
            }), description = summary)
        }
    }

    private fun coveAccounts(servers: List<CovePreferences.ServerEntry>) {
        if (servers.isEmpty()) return information("添加账号", "备份中没有符合当前连接设置的 Emby 或 Jellyfin 账号")
        val sessions = servers.filter { it.token.isNotBlank() }
        val batch = if (sessions.isEmpty()) emptyList() else listOf("批量验证并导入全部会话（${sessions.size}）" to {
            panel("将向备份中列出的服务器验证登录会话，仅导入可信文件", listOf("取消" to {}, "验证并添加" to {
                submit("正在验证会话…", {
                    sessions.mapIndexed { index, entry ->
                        val status = try {
                            val account = com.coveplayer.core.Account(entry.address, java.util.UUID.randomUUID().toString(),
                                entry.user, entry.name, entry.token, entry.jellyfin)
                            account.server().verifySession()
                            accounts.select(account, importing = true)
                            "已添加"
                        } catch (error: Exception) { failureMessage(error) }
                        "${index + 1} · $status"
                    }.joinToString("\n")
                }) { result -> panel("迁移结果", listOf("管理账号" to ::manageAccounts), description = result) }
            }), description = sessions.joinToString("\n") { it.address })
        })
        choices("批量迁移或选择账号重新登录", batch + servers.map { entry ->
            "${entry.name} · ${entry.address}" to {
                promptValue("${entry.address} · 输入 ${entry.name} 的登录密码", secret = true, trim = false) { password ->
                    submit("正在登录…", {
                        accounts.login(entry.address, entry.name, password, importing = true,
                            jellyfin = entry.jellyfin, expectedUser = entry.user)
                    }, recover = { information("添加失败", it) }) { id ->
                        choices("已添加 ${entry.name}", listOf("使用此账号" to { activate(id) }, "返回账号列表" to ::manageAccounts))
                    }
                }
            }
        })
    }

    private fun importHistory(document: JSONObject, servers: List<CovePreferences.ServerEntry>) {
        val current = library ?: return
        val settings = prefs
        submit("正在匹配观看记录…", { CovePreferences.history(document, servers, current.server.account) },
            recover = { information("导入失败", it) }) { records ->
            choices("替换本机原版观看记录（${records.length()} 项）？服务器进度在播放时更新", listOf(
                "取消" to {}, "导入" to {
                    submit("正在保存观看记录…", {
                        if (!settings.edit().putString("coveHistory", records.toString()).commit()) throw ServerError("保存失败，请检查可用空间")
                    }, recover = { information("导入失败", it) }) {
                        browse(current.query, replace = true)
                        information("原版观看记录", "已导入 ${records.length()} 项，可在设置中查看")
                    }
                }))
        }
    }

    private fun coveHistory(current: Library, records: JSONArray, start: Int = 0) {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        val end = minOf(start + 20, records.length())
        if (start > 0) options.add("上一页" to { coveHistory(current, records, start - 20) })
        for (index in start until end) {
            val record = records.getJSONObject(index)
            val id = record.getString("id")
            val position = record.getLong("position")
            options.add(record.getString("title") to {
                submit("正在核对影片…", { current.server.details(id) }) { item ->
                    val actions = mutableListOf<Pair<String, () -> Unit>>("查看详情" to { select(item) })
                    if (item.id == id && !item.series && position > 0 && (item.durationMs <= 0 || position < item.durationMs)) {
                        val time = android.text.format.DateUtils.formatElapsedTime(position / 1000)
                        actions.add("从备份进度 $time 播放" to { play(current, PlaybackRequest(item, quality, positionMs = position)) })
                    }
                    choices(item.title, actions)
                }
            })
        }
        if (end < records.length()) options.add("下一页" to { coveHistory(current, records, end) })
        options.add("清除本机原版观看记录" to {
            confirmDanger("清除观看记录", "将清除已导入的 ${records.length()} 条本机观看记录。", "清除") {
                prefs.edit().remove("coveHistory").apply()
                browse(current.query, replace = true)
            }
        })
        choices("原版观看记录 · ${start + 1}–$end / ${records.length()}", options)
    }

    private fun restoreFile(backup: JSONObject, accountsOnly: Boolean) {
        if (!visible) return
        if (accountsOnly && backup.optString("format") != CovePreferences.ENCRYPTED) {
            return information("添加账号", "请选择包含服务器列表的原版 V7 加密备份")
        }
        when (backup.optString("format")) {
            CovePreferences.LOCAL -> return restoreCove { CovePreferences.local(backup) }
            CovePreferences.ENCRYPTED -> {
                if (android.os.Build.VERSION.SDK_INT < 26) {
                    return information("导入原版偏好", "加密文件需要 Android 8.0 及以上。请在原版导出本地配置后再导入。")
                }
                return promptValue("输入原版备份口令", secret = true, trim = false) { password ->
                    if (password.isEmpty()) return@promptValue information("导入失败", "备份口令不能为空")
                    submit("正在解密原版备份…", {
                        val document = CovePreferences.decrypt(backup, password)
                        val servers = CovePreferences.servers(document)
                        document.remove("servers")
                        document to servers
                    }, recover = { information("导入失败", it) }) { (document, servers) ->
                        if (accountsOnly) return@submit coveAccounts(servers)
                        val options = mutableListOf<Pair<String, () -> Unit>>()
                        document.optJSONObject("preferences")?.let { values ->
                            options.add("预览并导入偏好" to { restoreCove { values } })
                        }
                        if (document.has("serverPlaybackHistory") && !document.isNull("serverPlaybackHistory")) {
                            options.add("导入当前账号观看记录" to { importHistory(document, servers) })
                        }
                        if (servers.isNotEmpty()) options.add("添加服务器账号" to { coveAccounts(servers) })
                        choices("原版加密备份", options)
                    }
                }
            }
        }
        val account = library?.server?.account ?: return
        val settings = prefs
        val options = mutableListOf<Pair<String, () -> Unit>>()
        fun add(label: String, action: () -> Unit) {
            options.add(label to {
                choices("覆盖当前账号的$label？", listOf("取消" to {}, "恢复" to action))
            })
        }
        for (section in ProfileBackup.Section.values()) {
            add(section.label) {
                submit("正在恢复偏好…", { ProfileBackup.restore(settings, backup, section) },
                    recover = { information("恢复失败", it) }) {
                    library?.let { browse(it.query, replace = true) }
                }
            }
        }
        val sameAccount = account.serverId.isNotBlank() && account.serverId == backup.optString("serverId") &&
            account.userId == backup.optString("userId")
        if (sameAccount) {
            backup.optJSONArray("queue")?.let { entries ->
                add("播放队列（${entries.length()} 项）") {
                    submit("正在恢复播放队列…", {
                        val restored = ProfileBackup.readQueue(entries)
                        if (!legacy.edit().putString("queue-${account.deviceId}", entries.toString()).commit()) {
                            throw ServerError("保存队列失败，请检查存储空间")
                        }
                        restored
                    }, recover = { information("恢复失败", it) }) { restored ->
                        queue.clear()
                        queue.putAll(restored)
                        information("播放队列", "已恢复 ${queue.size} 项")
                    }
                }
            }
            backup.optJSONObject("markers")?.let { values ->
                add("片头片尾标记（${values.length()} 个时间点）") {
                    submit("正在恢复标记…", { ProfileBackup.restoreMarkers(settings, values) },
                        recover = { information("恢复失败", it) }) { information("片头片尾", "已恢复标记") }
                }
            }
        }
        val title = if (backup.has("queue") && !sameAccount) "账号不同，仅可恢复偏好" else "选择恢复范围"
        choices(title, options)
    }

    private fun cloudPreferences() {
        if (!prefs.contains("syncFolder")) return chooseBackup()
        choices("自动同步 · ${prefs.getString("syncName", "")}", listOf(
            "立即同步" to {
                submit("正在同步偏好…", { ProfileBackup.sync(prefs, local) }, recover = {
                    information("同步失败", it)
                }) { library?.let { browse(it.query, replace = true) } }
            }, "手动上传或恢复" to ::chooseBackup,
            "关闭自动同步" to { ProfileBackup.disconnect(prefs) }))
    }

    private fun chooseBackup() {
        val folders = local.list("folders").filter { it.source.isNotEmpty() && it.uri.scheme != "smb" }
        if (folders.isEmpty()) {
            choices("偏好备份与同步", listOf("添加 WebDAV" to { addRemote("WebDAV") }))
            return
        }
        choices("选择 WebDAV 目录", folders.map { folder -> folder.name to {
            inputText("备份名称 · 在另一台电视输入相同名称") { name ->
                if (!name.matches(Regex("[a-zA-Z0-9一-龥_-]{1,48}"))) {
                    information("备份名称", "请使用中文、字母、数字、下划线或短横线，最多 48 字")
                    return@inputText
                }
                val file = "coveplayer-tv-$name.json"
                choices(file, listOf("上传当前账号偏好" to {
                    choices("上传并覆盖同名备份？", listOf("取消" to {}, "上传" to {
                        submit("正在上传偏好…", {
                            local.webDav(folder).preferences(name, ProfileBackup.export(prefs))
                        }, recover = { information("上传失败", it) }) { onBackupSaved(folder, name) }
                    }))
                }, "下载并恢复偏好" to {
                    choices("用备份覆盖当前账号的首页、播放、字幕和弹幕样式？", listOf("取消" to {}, "恢复" to {
                        submit("正在恢复偏好…", {
                            val backup = local.webDav(folder).preferences(name) ?: throw ServerError("备份为空")
                            ProfileBackup.restore(prefs, backup.data)
                        }, recover = { information("恢复失败", it) }) {
                            onBackupSaved(folder, name)
                        }
                    }))
                }))
            }
        } })
    }

    private fun configureService(store: android.content.SharedPreferences, name: String) {
        val fields = MediaServices.fields.getValue(name)
        val values = JSONArray()
        fun read(index: Int) {
            if (index == fields.size) {
                submit("正在保存…", { MediaServices.save(store, name, values) }, recover = { information(name, it) }) {
                    information(name, if (MediaServices.sessionOnly) "仅在本次运行期间有效" else "已保存，首次请求时验证授权")
                }
                return
            }
            promptValue("$name · ${fields[index]}", true, trim = fields[index] != "密码") { value ->
                if (value.isBlank()) information(name, "内容不能为空") else { values.put(value); read(index + 1) }
            }
        }
        val existing = MediaServices.configured(store, name)
        panel(name, listOf((if (existing) "重新配置" else "输入凭据") to { read(0) }) +
            if (existing) listOf("停用并删除凭据" to {
                submit("正在停用…", { MediaServices.save(store, name, null) }, recover = { information(name, it) }) { information(name, "已停用") }
            }) else emptyList(),
            description = if (name == "SIMKL") "保存后自动向 SIMKL 上报播放标识与进度。令牌到期后需重新配置。"
                else "仅在手动搜索字幕时连接此服务，下载可能消耗账号额度。")
    }

    private fun bangumiAccount(current: Library) {
        val settings = prefs
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add("连接账号 · bgm.tv/demo/access-token" to {
            prompt("输入 Bangumi 个人访问令牌", true) { token ->
                submit("正在验证 Bangumi…", { BangumiSync.connect(settings, current.server.account.deviceId, token) },
                    recover = { information("Bangumi", it) }) { user ->
                    information("已连接 $user", "在剧集详情的更多操作中绑定对应季。绑定后，完整观看的正片会自动同步为看过。")
                }
            }
        })
        if (settings.contains("bgmAccess")) options.add("断开连接并清除分季绑定" to {
            confirmDanger("断开 Bangumi", "删除本机授权和本账号的分季绑定？", "断开") {
                val edit = settings.edit().remove("bgmAccess").remove("bgmUser")
                settings.all.keys.filter { it.startsWith("bgmSeason-") }.forEach { edit.remove(it) }
                edit.apply()
                bangumiAccount(current)
            }
        })
        choices("Bangumi · ${settings.getString("bgmUser", "未连接")}", options)
    }

    private fun bindBangumi(current: Library, series: String, season: Int, episode: Int) {
        val settings = prefs
        if (!settings.contains("bgmAccess")) return bangumiAccount(current)
        if (season <= 0) return inputText("输入媒体库中的季号（正片）") { text ->
            val n = text.toIntOrNull()
            if (n == null || n <= 0) information("Bangumi", "请输入正整数") else bindBangumi(current, series, n, 0)
        }
        val key = "bgmSeason-$series-$season"
        val bound = settings.getInt(key, 0)
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add("绑定条目并开启完播同步" to {
            inputText("输入 Bangumi 条目 ID 或条目网址") { text ->
                val subject = text.trimEnd('/').substringAfterLast('/').toIntOrNull()
                if (subject == null || subject <= 0) return@inputText information("Bangumi", "条目 ID 无效")
                submit("正在核对动画…", { BroadcastSchedule.bangumiTitle(subject) }, recover = { information("Bangumi", it) }) { title ->
                    panel("绑定第 $season 季 · $title", listOf("确认绑定" to {
                        settings.edit().putInt(key, subject).apply()
                        information("Bangumi", "第 $season 季已绑定 $title")
                    }, "取消" to {}), description = "请确认已收藏该条目且正片集号一致。完播后将自动在 Bangumi 标为看过。")
                }
            }
        })
        if (bound > 0) {
            if (episode > 0) options.add("同步第 $episode 集为看过" to {
                submit("正在同步…", { BangumiSync.mark(settings, current.server.account.deviceId, bound, episode) },
                    recover = { information("Bangumi", it) }) { information("Bangumi", "同步成功") }
            })
            options.add("解除绑定 · $bound" to { settings.edit().remove(key).apply() })
        }
        choices("Bangumi · 第 $season 季", options)
    }

    private fun bangumi() {
        submit("正在查询 Bangumi 周播节目…", { BroadcastSchedule.bangumiWeek() },
            recover = { information("Bangumi", it) }) { week ->
            val days = listOf("星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日")
            val today = (java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7
            choices("Bangumi · 本周节目", week.map { (day, shows) ->
                val prefix = if (day - 1 == today) "✓  今天 · " else ""
                "$prefix${days[day - 1]}   ${shows.size} 部" to {
                    choices(days[day - 1], shows.map { show ->
                        show.title to {
                            submit("正在读取分集日期…", { BroadcastSchedule.bangumiEpisodes(show.id) },
                                recover = { information("Bangumi", it) }) { entries ->
                                library?.let { matchSchedule(it, show, entries) }
                            }
                        }
                    })
                }
            })
        }
    }

    private fun matchSchedule(current: Library, show: Programme, entries: List<Broadcast>) {
        val query = Query(show.title, search = show.title, type = "Series")
        val settings = prefs
        submit("正在匹配当前媒体库…", {
            val binding = settings.all.entries.singleOrNull { it.key.startsWith("bgmSeason-") && it.value == show.id }
            val series = binding?.key?.removePrefix("bgmSeason-")?.substringBeforeLast('-')
                ?: current.server.browse(query).videos.singleOrNull { it.title.equals(show.title, true) }?.id
            val season = binding?.key?.substringAfterLast('-')?.toIntOrNull()
            val matches = mutableListOf<Video>()
            if (series != null) {
                var offset = 0
                do {
                    val page = current.server.browse(Query(seriesId = series, offset = offset), 100)
                    matches += page.videos.filter { if (season == null) it.seasonNumber > 0 else it.seasonNumber == season }
                    offset += page.videos.size
                } while (page.hasMore)
            }
            matches.groupBy { it.episodeNumber }.mapValues { it.value.singleOrNull() }
        }, recover = { message ->
            schedule("${show.title} · 匹配失败 · $message", entries) { browse(query) }
        }) { matches ->
            schedule(show.title, entries.map { entry ->
                if (matches[entry.number] == null) entry else Broadcast(entry.date, 0, entry.number, "库内可播 · ${entry.title}")
            }) { entry -> matches[entry.number]?.let { playFeature(current, it) } ?: browse(query) }
        }
    }

    private fun schedule(title: String, entries: List<Broadcast>, startAtFirst: Boolean = false,
                         selectEpisode: (Broadcast) -> Unit) {
        if (entries.isEmpty()) return information(title, "尚无已公布的分集播出日期")
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val next = entries.indexOfFirst { it.date >= today }.let { if (it < 0) entries.lastIndex else it }
        fun page(offset: Int) {
            val options = entries.drop(offset).take(30).mapIndexed { index, entry ->
                val prefix = if (!startAtFirst && offset + index == next) "✓  " else ""
                "$prefix${entry.label}" to { selectEpisode(entry) }
            }.toMutableList()
            if (offset > 0) options.add("更早的剧集" to { page(offset - 30) })
            if (offset + 30 < entries.size) options.add("更晚的剧集" to { page(offset + 30) })
            choices("$title · 分集播出日期", options)
        }
        page(if (startAtFirst) 0 else next / 30 * 30)
    }

    private fun seriesSchedule(current: Library, series: Video) {
        submit("正在查询 TVmaze…", { BroadcastSchedule.tvmaze(series.tvdbId) },
            recover = { information("TVmaze", it) }) { entries ->
            episodeSchedule(current, series, entries)
        }
    }

    private fun episodeSchedule(current: Library, series: Video, entries: List<Broadcast>) {
        schedule(series.title, entries) { entry ->
            submit("正在媒体库查找本集…", { findEpisode(current, series.id, entry) },
                recover = { information(entry.label, it) }, success = ::select)
        }
    }

    private fun configureTmdb(done: () -> Unit) {
        prompt("TMDB API 读取访问令牌", true) { value ->
            if (!value.matches(Regex("[a-zA-Z0-9._-]+"))) {
                return@prompt information("TMDB", "读取访问令牌格式无效")
            }
            val settings = prefs
            submit("正在保存 TMDB 配置…", {
                val encrypted = android.os.Build.VERSION.SDK_INT >= 23
                val stored = if (encrypted) TokenKey.encrypt("tmdb", value) else value
                if (!settings.edit().putString("tmdbToken", stored).putBoolean("tmdbEncrypted", encrypted).commit()) {
                    throw ServerError("保存 TMDB 配置失败")
                }
            }, recover = { information("TMDB", it) }) { done() }
        }
    }

    private fun <T> queryTmdb(action: (String) -> T, success: (T) -> Unit) {
        val stored = prefs.getString("tmdbToken", services.tmdbToken) ?: return configureTmdb { queryTmdb(action, success) }
        val encrypted = prefs.getBoolean("tmdbEncrypted", false)
        submit("正在查询 TMDB…", {
            val token = if (encrypted) TokenKey.decrypt("tmdb", stored) else stored
            action(token)
        }, recover = { information("TMDB", it) }, success = success)
    }

    fun tmdbDiscovery() {
        choices("TMDB 公开发现", TmdbShelf.values().map { shelf ->
            shelf.label to {
                queryTmdb({ BroadcastSchedule.discover(shelf, it) }) { works ->
                    showTmdbWorks("TMDB · ${shelf.label}", works)
                }
            }
        })
    }

    private fun showTmdbWorks(title: String, works: List<TmdbWork>) {
        if (works.isEmpty()) return information(title, "暂无可显示的作品")
        choices(title, works.map { work ->
            work.label to { information(work.title, listOf(work.date, work.overview.ifBlank { "TMDB 暂无简介" })
                .filter { it.isNotBlank() }.joinToString("\n\n")) }
        })
    }

    private fun tmdbSchedule(current: Library, series: Video) {
        queryTmdb({ BroadcastSchedule.seasons(series.tmdbId, it) }) { seasons ->
            choices("TMDB · ${series.title}", seasons.map { (number, name) ->
                name to {
                    queryTmdb({ BroadcastSchedule.season(series.tmdbId, number, it) }) { entries ->
                        episodeSchedule(current, series, entries)
                    }
                }
            })
        }
    }

    private fun traktEpisode(entry: Broadcast) {
        fun search(name: String) = browse(Query(name, search = name, type = "Series"))
        if (entry.tmdbId <= 0) return search(entry.show)
        choices(entry.label, listOf("搜索 ${entry.show}" to { search(entry.show) },
            "查询 TMDB 中文剧名与集名" to {
                queryTmdb({ BroadcastSchedule.localize(entry, it) }) { localized ->
                    choices(localized.label, listOf("搜索 ${localized.show}" to { search(localized.show) }))
                }
            }
        ))
    }

    private fun findEpisode(current: Library, seriesId: String, entry: Broadcast): Video {
        var offset = 0
        val seen = mutableSetOf<String>()
        while (true) {
            val page = if (offset == current.query.offset && current.query.season == null) current.page
                else current.server.browse(Query(seriesId = seriesId, offset = offset))
            page.videos.firstOrNull { it.seriesId == seriesId && it.seasonNumber == entry.season &&
                it.episodeNumber == entry.number }?.let { return it }
            if (!page.hasMore) throw ServerError("当前媒体库还没有这一集")
            if (!seen.add(page.videos.first().id)) throw ServerError("服务器返回了重复的分集列表")
            offset += page.videos.size
        }
    }

    private fun configureTrakt() {
        prompt("输入 Trakt Client ID", true) { id ->
            if (!id.matches(Regex("[a-zA-Z0-9_-]{1,128}"))) {
                information("Trakt", "Client ID 格式无效")
                return@prompt
            }
            val edit = prefs.edit()
            if (id != services.traktId(prefs)) edit.remove("traktAccount").remove("traktEncrypted")
            edit.putString("traktClientId", id).apply()
            calendar(trakt = true)
        }
    }

    private fun connectTrakt(service: CoveServices.TraktService, offset: Int) {
        val clientId = service.clientId
        val account = TraktAccount(prefs, service)
        fun authorize(secret: String) {
            if (service.requiresSecret && secret.isBlank()) return information(service.name, "Client Secret 不能为空")
            submit("正在申请设备码…", account::begin, recover = { information(service.name, it) }) { activation ->
                fun showCode(message: String) {
                    if (!visible) return
                    panel("${service.name} · $message", listOf("已授权，检查连接" to {
                        submit("正在确认授权…", { account.confirm(activation, secret) },
                            recover = { information(service.name, it) }) { connected ->
                            if (connected) calendar(offset, trakt = true, mine = true)
                            else showCode("尚未收到授权，请稍后再检查")
                        }
                    }, "取消" to {}), description = "请在手机打开 ${activation.url}，输入 ${activation.userCode}")
                }
                showCode("连接个人日历")
            }
        }
        val secret = services.traktSecret(clientId)
        if (!service.requiresSecret) authorize("")
        else if (secret != null) authorize(secret) else prompt("输入自己的 Trakt Client Secret", true, ::authorize)
    }

    private fun calendar(offset: Int = 0, trakt: Boolean = false, mine: Boolean = false) {
        val settings = prefs
        val service = services.traktService(settings)
        if (trakt && service.clientId.isBlank()) return choices("同步服务", listOf(
            "配置 Trakt Client ID" to ::configureTrakt, "使用 DuckLog" to {
                settings.edit().putString("traktProvider", "ducklog").apply()
                calendar(offset, true)
            }))
        val day = java.util.Calendar.getInstance()
        day.add(java.util.Calendar.DAY_OF_YEAR, offset - 3)
        val format = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val options = (-3..3).map { delta ->
            val date = format.format(day.time)
            val weekday = java.text.SimpleDateFormat("EEEE", java.util.Locale.CHINA).format(day.time)
            day.add(java.util.Calendar.DAY_OF_YEAR, 1)
            val prefix = if (offset + delta == 0) "✓  今天  " else ""
            "$prefix$date   $weekday" to {
                if (!trakt) {
                    browse(Query("播出日历 · $date", type = "Episode", airDate = date))
                } else {
                    submit("正在查询 ${service.name}…", {
                        val token = if (mine) TraktAccount(settings, service).accessToken() else null
                        BroadcastSchedule.trakt(date, service, token)
                    }, recover = { information(service.name, it) }) { entries ->
                        schedule("${service.name} · 选集搜索剧名", entries, startAtFirst = true, selectEpisode = ::traktEpisode)
                    }
                }
            }
        }.toMutableList()
        options.add("上一周" to { calendar(offset - 7, trakt, mine) })
        options.add("下一周" to { calendar(offset + 7, trakt, mine) })
        if (trakt) {
            if (settings.contains(service.accountKey)) {
                options.add((if (mine) "公共日历" else "我的日历") to { calendar(offset, true, !mine) })
                options.add("从本机移除 ${service.name} 授权" to {
                    settings.edit().remove(service.accountKey).remove(service.encryptedKey).apply()
                    calendar(offset, true)
                })
            } else {
                options.add("连接我的日历" to { connectTrakt(service, offset) })
            }
            options.add("同步服务：${service.name}" to {
                settings.edit().putString("traktProvider", if (service.requiresSecret) "ducklog" else "trakt").apply()
                calendar(offset, true, false)
            })
            if (service.requiresSecret) options.add("更换 Client ID" to ::configureTrakt)
            if (service.requiresSecret && settings.contains("traktClientId")) options.add((if (services.traktId == null) "清除 Client ID" else "恢复内置 Client ID 并断开授权") to {
                prefs.edit().remove("traktClientId").remove("traktAccount").remove("traktEncrypted").apply()
                calendar(offset)
            })
        } else {
            options.add("Bangumi · 本周节目" to ::bangumi)
            options.add("${service.name} · 公共日历" to { calendar(offset, true) })
        }
        val title = when {
            mine -> "${service.name} · 我的日历"
            trakt -> "${service.name} · 公共日历"
            else -> "播出日历 · 服务器剧集"
        }
        panel(title, options, focusIndex = 3)
    }

    internal fun episodeRanges(current: Library) {
        val series = current.item?.id ?: current.query.seriesId ?: return
        val total = current.page.total
        val query = current.query
        choices("选择区间", (0 until total step 50).map { start ->
            "${start + 1} – ${minOf(start + 50, total)}" to {
                browse(Query(query.title, seriesId = series, season = query.season, offset = start),
                    replace = query.seriesId != null)
            }
        })
    }

    private val textCodecs = setOf("srt", "subrip", "vtt", "webvtt", "ass", "ssa")

    internal fun remembered(video: Video) = prefs.choice(video)

    internal fun rememberChoice(video: Video, choice: PlaybackChoice) = prefs.saveChoice(video, choice)

    internal fun configureTracks(video: Video, choice: PlaybackChoice, update: (PlaybackChoice) -> Unit,
                                 back: (() -> Unit)? = null) {
        val version = video.sources.find { it.id == choice.source } ?: video.sources.firstOrNull()
            ?: return information("音轨与字幕", "没有可用的媒体版本")
        fun select(title: String, tracks: List<com.coveplayer.core.Track>, selected: Int?, set: (Int?) -> PlaybackChoice) {
            val rows = listOf(null to "默认") + (if (title == "音轨") emptyList() else listOf(-1 to "关闭")) +
                tracks.map { it.index to it.label }
            panel(title, rows.map { (index, label) ->
                (if (index == selected) "✓  $label" else label) to {
                    val next = set(index).copy(source = version.id)
                    update(next)
                    configureTracks(video, next, update, back)
                }
            }, back = { configureTracks(video, choice, update, back) })
        }
        panel("音轨与字幕 · ${version.name}", listOf(
            "音轨" to { select("音轨", version.audio, choice.audio) { choice.copy(audio = it) } },
            "主字幕" to { select("主字幕", version.subtitles, choice.subtitle) { index ->
                choice.copy(subtitle = index, secondary = choice.secondary?.takeUnless { it >= 0 && it == index })
            } },
            "次字幕" to { select("次字幕", version.subtitles.filter { it.codec.lowercase() in textCodecs && it.index != choice.subtitle }, choice.secondary) {
                choice.copy(secondary = it)
            } }
        ), back = back)
    }

    internal fun playDetail(current: Library, video: Video, source: String?, audio: Int? = null,
                            subtitle: Int? = null, secondarySubtitle: Int? = null, automatic: Boolean = false) {
        val explicit = if (automatic) PlaybackChoice() else source?.let { PlaybackChoice(it, audio, subtitle, secondarySubtitle) }
        if (video.id == current.item?.id) {
            val choice = explicit ?: remembered(video)
            if (explicit != null) prefs.saveChoice(video, explicit)
            play(current, PlaybackRequest(video, quality, sourceId = choice.source, audio = choice.audio,
                subtitle = choice.subtitle, secondarySubtitle = choice.secondary, automatic = automatic))
        } else episode(current, video.id, selection = explicit)
    }

    internal fun resources(current: Library, video: Video): List<DetailSource> {
        val account = current.server.account
        val local = video.sources.map { DetailSource(account.deviceId, account.displayName, video, it) }
        val others = matchingSources(current, video).flatMap { (card, result) ->
            if (!accounts.allowed(card.id)) emptyList() else result.getOrNull().orEmpty().flatMap { match ->
                match.sources.map { DetailSource(card.id, card.serverName.ifBlank { card.label }, match, it) }
            }
        }
        return (local + others).sortedWith(compareByDescending<DetailSource> {
            when (it.version.resolution) { "8K" -> 8000; "4K" -> 4000; else -> it.version.resolution.removeSuffix("P").toIntOrNull() ?: 0 }
        }.thenByDescending { it.version.bitrate })
    }

    internal fun launchResource(current: Library, video: Video, resource: DetailSource) {
        if (!accounts.allowed(resource.account)) return
        if (resource.account == current.server.account.deviceId) return playDetail(current, video, resource.version.id)
        submit("正在切换片源…", { openLibrary(activity, accounts.get(resource.account).server(), home(resource.account)) }) { target ->
            if (!accounts.allowed(resource.account) || library?.server !== current.server) target.cache.close()
            else commitSource(target, false) { episode(target, resource.video.id, resumeAt = video.positionMs, version = resource.version.id) }
        }
    }

    internal fun filterResources(rows: List<DetailSource>, choose: (DetailSource) -> Unit) {
        val filters = linkedMapOf<String, (com.coveplayer.core.Version) -> Boolean>()
        for (name in listOf("4K", "1080P")) filters[name] = { it.resolution == name }
        for (name in listOf("DV", "HDR", "SDR")) filters[name] = { it.range == name }
        filters["高帧率"] = { it.fps >= 48 }
        for (lang in rows.flatMap { it.version.audio }.map { it.language }.filter(String::isNotBlank).distinct())
            filters["音轨 · $lang"] = { v -> v.audio.any { it.language == lang } }
        for (lang in rows.flatMap { it.version.subtitles }.map { it.language }.filter(String::isNotBlank).distinct())
            filters["字幕 · $lang"] = { v -> v.subtitles.any { it.language == lang } }
        val active = mutableSetOf<String>()
        fun menu() {
            val matches = rows.filter { row -> active.all { filters.getValue(it)(row.version) } }
            choices("筛选全部资源 · ${matches.size}", matches.map { row ->
                "${row.server} · ${row.summary} · ${row.version.name}" to { choose(row) }
            } + filters.keys.map { key -> (if (key in active) "✓  $key" else key) to {
                if (!active.add(key)) active.remove(key)
                menu()
            } })
        }
        menu()
    }

    internal fun episodeVersions(current: Library, video: Video) {
        readMedia("正在读取版本…", { current.cache.Read().details(video.id) }) { target ->
            var selected = remembered(target)
            fun menu() {
                choices("选择版本 · ${target.title}", listOf(
                    "播放" to { playDetail(current, target, selected.source, selected.audio, selected.subtitle, selected.secondary, automatic = selected.source == null) },
                    "自动选版" to {
                        selected = PlaybackChoice()
                        prefs.saveChoice(target, selected)
                        menu()
                    },
                    "音轨与字幕" to { configureTracks(target, selected, {
                        selected = it
                        prefs.saveChoice(target, it)
                    }, ::menu) },
                    "筛选全部资源" to { submit("正在匹配…", { resources(current, target) }) { rows ->
                        filterResources(rows) { launchResource(current, target, it) }
                    } }
                ) + target.sources.map { v ->
                    (if (selected.source == v.id) "✓  " else "") + v.name + " · " + v.format to {
                        selected = PlaybackChoice(v.id)
                        prefs.saveChoice(target, selected)
                        menu()
                    }
                })
            }
            menu()
        }
    }

    fun toggleFavorite(current: Library, item: Video) {
        submit("正在更新收藏…", {
            current.server.setFavorite(item, !item.favorite)
            current.cache.changed(item.copy(favorite = !item.favorite), favorite = true)
        }) {
            browse(current.query, replace = true)
        }
    }

    fun togglePlayed(current: Library, item: Video) {
        submit("正在更新观看状态…", {
            current.server.setPlayed(item, !item.played)
            current.cache.changed(item.copy(played = !item.played, positionMs = 0))
            TvSystemSync.playback(activity, current.server.account, item.copy(positionMs = 0))
        }) {
            browse(current.query, replace = true)
        }
    }

    fun showCredit(current: Library, credit: Person) {
        submit("正在查找人物…", { current.server.people(credit.name) }, recover = { error ->
            person(credit.copy(bio = credit.bio.ifBlank { error }))
        }) { results ->
            val matched = if (credit.id.isNotBlank()) results.find { it.id == credit.id }
                else results.singleOrNull { it.name.equals(credit.name, true) }
            person(matched?.copy(role = credit.role, tmdbId = matched.tmdbId.takeIf { it > 0 } ?: credit.tmdbId) ?: credit)
        }
    }

    // 只有切换仍然有效时才提交账号或线路选择。
    private fun commitSource(target: Library, route: Boolean, open: () -> Unit) {
        try {
            if (route) accounts.switchRoute(target.server.account) else accounts.select(target.server.account)
        } catch (error: Exception) {
            target.cache.close()
            playbackHost.abortPending()
            return information("切换失败", failureMessage(error))
        }
        switch(target)
        if (visible) open()
    }

    private fun matchingSources(current: Library, item: Video): List<Pair<Accounts.Card, Result<List<Video>>>> {
        val series = lazy { item.seriesId?.let { current.server.details(it) } }
        return accounts.cards().filter { it.id != current.server.account.deviceId }.map { card ->
            card to browsing.submit<List<Video>> {
                val server = accounts.get(card.id).server()
                val direct = server.counterparts(item)
                if (direct.isNotEmpty() || item.kind != "Episode" || item.episodeNumber <= 0) direct
                else series.value?.let { parent ->
                    server.counterparts(parent).mapNotNull { show ->
                        server.matchEpisode(show.id, item.seasonNumber, item.episodeNumber)
                    }
                }.orEmpty()
            }
        }.let { jobs ->
            try {
                jobs.map { (card, future) ->
                    card to try { Result.success(future.get()) }
                    catch (e: java.util.concurrent.ExecutionException) { Result.failure(e) }
                }
            } finally {
                jobs.forEach { it.second.cancel(true) }
            }
        }
    }

    private fun sourceError(error: Throwable?, fallback: String): String {
        val cause = (error as? java.util.concurrent.ExecutionException)?.cause ?: error
        return when ((cause as? ServerError)?.status) {
            401 -> "会话已失效，请重新登录"
            403 -> "没有访问权限"
            429 -> "请求频繁，请稍后重试"
            else -> fallback
        }
    }

    private fun otherSources(current: Library, item: Video, replace: (((Long) -> Unit) -> Unit)? = null) {
        val active = player
        submit("正在按媒体标识匹配…", { matchingSources(current, item) }) { results ->
            if (library?.server !== current.server || !visible || (replace != null && (active !== player || active?.isShowing != true))) return@submit
            val options = mutableListOf<Pair<String, () -> Unit>>()
            val errors = mutableListOf<String>()
            for ((card, result) in results) {
                val label = card.serverName.ifBlank { card.label }
                if (result.isFailure) errors.add("$label · " + sourceError(result.exceptionOrNull(), "查询失败"))
                for (match in result.getOrNull().orEmpty()) {
                    val versions = match.sources.map { it.id to it.format.ifBlank { it.name } }.ifEmpty { listOf(null to match.title) }
                    for ((version, format) in versions) options.add("$label · ${card.user} · $format" to {
                        fun launch(at: Long) {
                            submit("正在切换片源…", {
                                openLibrary(activity, accounts.get(card.id).server(), home(card.id))
                            }) { target ->
                                commitSource(target, route = false) {
                                    if (item.series) select(match) else episode(target, match.id, resumeAt = at, version = version)
                                }
                            }
                        }
                        if (replace == null) launch(item.positionMs) else replace(::launch)
                    })
                }
            }
            val title = "其他服务器片源"
            if (options.isEmpty()) {
                if (results.any { it.second.isSuccess } || results.isEmpty()) errors.add("没有匹配的媒体标识与季集号")
                information(title, errors.joinToString("\n"))
            }
            else panel(title, options, description = errors.takeIf { it.isNotEmpty() }?.joinToString("\n"))
        }
    }

    fun detailExtras(current: Library, item: Video, source: String?, fromPoster: Boolean = false): List<Pair<String, () -> Unit>> {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (!fromPoster && item.kind in listOf("Episode", "Movie", "Series")) {
            options.add("其他服务器片源" to { otherSources(current, item) })
        }
        val showId = if (item.series) item.id else item.seriesId
        if (android.os.Build.VERSION.SDK_INT >= 23 && showId != null && !fromPoster) {
            options.add("Bangumi · 分季同步" to { bindBangumi(current, showId, item.seasonNumber, item.episodeNumber) })
        }
        if (item.series && item.tvdbId > 0) options.add("TVmaze · 分集播出日期" to { seriesSchedule(current, item) })
        if (item.series && item.tmdbId > 0) options.add("TMDB · 按季查看播出日期" to { tmdbSchedule(current, item) })
        if (!item.series) {
            if (castSender != null) options.add("投屏到 Google Cast" to { cast(current, item, source, item.positionMs) })
            if (item.positionMs > 0) options.add("从头播放" to { play(current, PlaybackRequest(item, quality, sourceId = source, positionMs = 0)) })
            options.add("加入播放队列" to {
                if (item.id !in queue) {
                    queue[item.id] = item.title
                    saveQueue(current)
                }
                queueMenu(current) { id -> episode(current, id, queued = true) }
            })
            if (item.canDownload) options.add("下载原片" to {
                choices("下载至本机，其他使用者可从本地视频播放", listOf("取消" to {}, "开始下载" to {
                    submit("正在检查下载权限…", { offline.start(current.server, item) },
                        recover = { information("下载原片", it) }) { downloads() }
                }))
            })
            if (item.positionMs > 0) options.add("移出继续观看" to {
                val message = if (current.server.account.jellyfin) "清零「${item.title}」的续播进度？" else "从继续观看中隐藏「${item.title}」？"
                confirmDanger("移出继续观看", message, "确定移出") {
                    submit("正在更新继续观看…", {
                        current.server.hideFromResume(item)
                        current.cache.changed(item.copy(positionMs = 0))
                        TvSystemSync.playback(activity, current.server.account, item.copy(positionMs = 0))
                    }) {
                        if (!fromPoster && history.isNotEmpty()) back() else browse(current.query, replace = true)
                    }
                }
            })
        }
        return options
    }

    private fun cast(current: Library, item: Video, source: String?, position: Long,
                     audio: Int? = null, subtitle: Int? = null, fromPlayer: Dialog? = null) {
        val sender = castSender ?: return
        val server = current.server
        val profile = prefs
        val app = activity.applicationContext
        fun valid() = visible && library?.server === server &&
            if (fromPlayer != null) player === fromPlayer else library?.item?.id == item.id
        fun feedback(message: String) {
            if (visible && library?.server === server) {
                android.widget.Toast.makeText(app, message, android.widget.Toast.LENGTH_LONG).show()
            }
        }
        submit("正在准备 Google Cast…", {
            server.castPlayback(item.copy(positionMs = position), source, audio, subtitle)
        }, recover = ::feedback) { (stream, url) ->
            if (!valid()) return@submit
            sender.send(url, item.title, stream.positionMs, ready = {
                if (!valid()) false else {
                    fromPlayer?.dismiss()
                    true
                }
            }, feedback = ::feedback) { event, at, duration, paused, completed ->
                // 本机播放器的结束上报先入队，再开始上报接收设备的会话。
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    requests.execute {
                        val updated = item.copy(positionMs = if (completed) 0 else at,
                            durationMs = duration.takeIf { it > 0 } ?: item.durationMs, played = item.played || completed)
                        try {
                            val saved = playbackDatabase.record(server.account, item, stream.sourceId, at,
                                updated.durationMs, completed, paused)
                            server.report(stream, event, at, paused)
                            if (saved != null) playbackDatabase.reported(server.account, item.id, saved)
                            val trakt = TraktSync(app, profile)
                            if (completed) trakt.completed(item)
                            else if (updated.durationMs > 0) trakt.scrobble(item, at, updated.durationMs, when (event) {
                                com.coveplayer.core.Event.START -> "start"
                                com.coveplayer.core.Event.PROGRESS -> if (paused) "pause" else "start"
                                com.coveplayer.core.Event.STOP -> "stop"
                            })
                        } catch (_: Exception) {
                            if (event != com.coveplayer.core.Event.PROGRESS) {
                                activity.runOnUiThread { feedback("Google Cast 进度同步失败") }
                            }
                        }
                        if (event == com.coveplayer.core.Event.STOP) {
                            current.cache.changed(updated)
                            TvSystemSync.playback(app, server.account, updated)
                        }
                    }
                }
            }
        }
    }

    internal val homeRows get() = HomeRows(prefs)

    internal fun loadHomeFolders(current: Library, display: (List<Folder>) -> Unit) {
        browsing.execute {
            val read = current.cache.Read(allowStale = true)
            val first = runCatching { read.folders().distinctBy { it.id } }
            activity.runOnUiThread {
                if (library !== current || !visible) return@runOnUiThread
                first.onSuccess(display)
            }
            if (first.isSuccess && read.stale) {
                val next = runCatching { current.cache.Read().folders().distinctBy { it.id } }
                activity.runOnUiThread {
                    if (library !== current || !visible) return@runOnUiThread
                    next.onSuccess { if (it != first.getOrNull()) display(it) }
                }
            }
        }
    }

    internal fun loadFolderShelf(current: Library, folder: Folder, display: (Result<List<Video>>) -> Unit) {
        val rows = homeRows
        browsing.execute {
            val read = current.cache.Read(allowStale = true)
            val first = runCatching { rows.loadFolder(folder, current, read) }
            activity.runOnUiThread { display(first) }
            if (first.isSuccess && read.stale) {
                val next = runCatching { rows.loadFolder(folder, current) }
                activity.runOnUiThread {
                    if (library !== current || !visible) return@runOnUiThread
                    next.onFailure { error ->
                        android.widget.Toast.makeText(activity, "刷新失败 · ${failureMessage(error)}", android.widget.Toast.LENGTH_SHORT).show()
                    }.onSuccess { if (it != first.getOrNull()) display(next) }
                }
            }
        }
    }

    internal fun loadShelf(current: Library, row: Section, display: (Result<List<Video>>) -> Unit) {
        val rows = homeRows
        browsing.execute {
            val read = current.cache.Read(allowStale = true)
            val first = runCatching { rows.load(row, current, read) }
            activity.runOnUiThread { display(first) }
            if (first.isSuccess && read.stale) {
                val next = runCatching { rows.load(row, current) }
                activity.runOnUiThread {
                    if (library !== current || !visible) return@runOnUiThread
                    next.onFailure { error ->
                        android.widget.Toast.makeText(activity, "刷新失败 · ${failureMessage(error)}", android.widget.Toast.LENGTH_SHORT).show()
                    }.onSuccess { if (it != first.getOrNull()) display(next) }
                }
            }
        }
    }
    val reduceEffects get() = activity.reducedMemory() || prefs.getBoolean("reduceEffects", false)

    internal fun carousel(current: Library): List<Video> {
        val store = profile(current.server.account.deviceId)
        val excluded = store.getStringSet("carouselFolders", emptySet()).orEmpty()
        val ratings = store.getString("carouselRatings", "").orEmpty().split(',', '，').map { it.trim().uppercase() }
        val types = store.getStringSet("carouselTypes", emptySet()).orEmpty()
        val videos = if (excluded.isEmpty()) current.videos + current.resume else {
            val read = current.cache.Read()
            val rows = HomeRows(store)
            read.folders().filterNot { it.id in excluded }.flatMap { rows.loadFolder(it, current, read) }
        }
        return videos.filterNot { it.kind in types || it.officialRating.trim().uppercase().ifBlank { "未分级" } in ratings }
            .distinctBy { it.seriesId ?: it.id }.sortedByDescending { it.background != null }.take(7)
    }

    private fun carouselRules(current: Library) {
        fun select(key: String, entries: List<Pair<String, String>>) {
            val excluded = prefs.getStringSet(key, emptySet()).orEmpty()
            choices("勾选后从轮播排除", entries.map { (id, name) ->
                (if (id in excluded) "✓  $name" else name) to {
                    prefs.edit().putStringSet(key, if (id in excluded) excluded - id else excluded + id).apply()
                    select(key, entries)
                }
            })
        }
        choices("仅影响首页轮播", listOf(
            "按媒体库排除" to { submit("读取媒体库…", { current.cache.Read().folders() }) { folders ->
                select("carouselFolders", folders.map { it.id to it.name })
            } },
            "按类型排除" to { select("carouselTypes", listOf("Movie" to "电影", "Series" to "剧集", "Episode" to "单集")) },
            "分级 · ${prefs.getString("carouselRatings", "").orEmpty().ifBlank { "无" }}" to {
                inputText("排除分级，例如 R,NC-17,TV-MA,未分级，留空清除") {
                    prefs.edit().putString("carouselRatings", it).apply()
                }
            }, "清除全部排除规则" to {
                prefs.edit().remove("carouselFolders").remove("carouselRatings").remove("carouselTypes").apply()
            }))
    }

    internal var clearPosters: (() -> Unit)? = null

    private fun storage(current: Library) {
        val cache = activity.cacheDir
        val categories = linkedMapOf<String, Pair<java.io.File, () -> Unit>>(
            "海报图片" to (cache.resolve("poster-images") to { checkNotNull(clearPosters).invoke() }),
            "刮削图片" to (cache.resolve("scraped-art") to {
                if (activeScan != null) throw ServerError("刮削进行中，请稍后再清理")
                cache.resolve("scraped-art").listFiles()?.forEach { if (!it.delete()) throw ServerError("部分图片清理失败") }
            }),
            "媒体列表与详情" to (cache.resolve("media-v1.db") to { current.cache.clearAll() }),
            "第三方元数据" to (activity.getDatabasePath("metadata-v1.db") to { MetadataRepository.clearAll(activity) }),
            "AI 字幕翻译" to (activity.getDatabasePath("translations.db") to {
                TranslationCache(activity).use { it.clear() }
            }),
            "播放预读" to (cache.resolve("playback-prefetch") to {
                if (!PlaybackPrefetch.clear(activity)) throw ServerError("播放预读正在使用，请结束播放后再清理")
            })
        )
        fun clear(keys: List<String>) {
            confirmDanger("清理缓存", keys.joinToString("、"), "确认清理") {
                val playing = player?.isShowing == true
                submit("正在清理缓存…", {
                    keys.mapNotNull { name ->
                        if (playing && name == "播放预读") "播放预读正在使用，已跳过"
                        else try { categories.getValue(name).second(); null }
                        catch (error: Exception) { "$name · ${failureMessage(error)}" }
                    }
                }) { errors ->
                    if (errors.isEmpty()) storage(current) else information("清理结果", errors.joinToString("\n"))
                }
            }
        }
        submit("正在统计缓存…", {
            categories.mapValues { (_, entry) ->
                val path = entry.first
                val bytes = if (path.name.endsWith(".db")) listOf("", "-wal", "-shm", "-journal").sumOf {
                    java.io.File(path.path + it).length()
                } else path.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                android.text.format.Formatter.formatFileSize(activity, bytes)
            }
        }) { sizes ->
            choices("存储与缓存管理", sizes.map { (name, size) -> "$name · $size" to { clear(listOf(name)) } } +
                ("一键清理全部缓存" to { clear(categories.keys.toList()) }))
        }
    }

    internal fun settings(current: Library): List<SettingsGroup> {
        fun reload() = browse(current.query, replace = true)
        fun toggle(label: String, key: String, default: Boolean = false): Pair<String, () -> Unit> {
            val enabled = prefs.getBoolean(key, default)
            return "$label · ${if (enabled) "开" else "关"}" to {
                prefs.edit().putBoolean(key, !enabled).apply()
                reload()
            }
        }
        val account = listOf(privacyOption(::reload), "隐藏空间" to { privateSpace() }, "管理服务器与账号" to ::manageAccounts, "手机扫码配置" to ::phoneSetup,
            "切换线路" to { routes(current) }, "退出当前账号" to { logout(current.server) })
        val home = mutableListOf<Pair<String, () -> Unit>>("推荐来源 · ${home(current.server.account.deviceId).title}" to {
            choices("推荐来源", homeTypes.map { (type, label) ->
                label to {
                    prefs.edit().putString("homeType", type).apply()
                    reload()
                }
            })
        }, toggle("续播推荐", "homeResume", true), toggle("继续观看直接播放", "directResume"), "栏目排序与显示" to { homeRows.edit(::choices) })
        if (activity is AggregatePresenter) home.add("轮播排除规则" to { carouselRules(current) })
        home.add(toggle("首页汇总所有服务器续播", "aggregateResume"))
        home.add("媒体库卡片大小 · ${prefs.getString("cardSize", "中")}" to {
            choices("媒体库卡片大小", listOf("大", "中", "小").map { value ->
                value to { prefs.edit().putString("cardSize", value).apply(); reload() }
            })
        })
        val playback = mutableListOf<Pair<String, () -> Unit>>()
        if (kernels.size > 1) {
            val selected = prefs.getString("kernel", AUTO)
            playback.add("默认播放内核 · $selected" to {
                choices("默认播放内核 · 自动优先 ExoPlayer", (listOf(AUTO) + kernels).map { name ->
                    (if (name == selected) "✓  $name" else name) to {
                        prefs.edit().putString("kernel", name).apply()
                        reload()
                    }
                })
            })
            playback.add(toggle("失败时自动切换内核", "kernelFallback", true))
            playback.add(toggle("按影片记住内核", "rememberKernel"))
        }
        playback.add(privacyOption(::reload))
        playback.addAll(listOf("默认画质 · ${qualities[quality]}" to {
            pickQuality(quality) {
                prefs.edit().putInt("quality", it).apply()
                reload()
            }
        }, toggle("自动连播", "next", true)))
        val controls = PlayerSettings(prefs, ::choices, ::reload, !activity.reducedMemory())
        playback.add(toggle("进入详情页预加载（需开启起播预取）", "detailWarm"))
        fun rangeLabel(n: Int) = if (n == 0) "关闭" else "$n MiB"
        playback.add("多线程分段预取 · ${rangeLabel(prefs.getInt("rangeMiB", 0))}" to {
            choices("单次预取量 · 仅支持 Range 的直连视频", ProfileBackup.numbers.getValue("rangeMiB")
                .filter { !activity.reducedMemory() || it <= 8 }.map { n ->
                    rangeLabel(n) to { prefs.edit().putInt("rangeMiB", n).apply(); reload() }
                })
        })
        playback.add("下一集智能预缓存 · ${rangeLabel(prefs.getInt("nextMiB", 32))}" to {
            choices("下一集智能预缓存 · 低内存设备及 Lite 关闭", ProfileBackup.numbers.getValue("nextMiB").map { n ->
                (rangeLabel(n) + if (n == 32) "（推荐）" else "") to { prefs.edit().putInt("nextMiB", n).apply(); reload() }
            })
        })
        playback.add(toggle("仅 Wi-Fi 预缓存", "nextWifi", true))
        playback.add("版本选择 · ${prefs.getString("sourceOrder", "自动选择")}" to {
            choices("版本选择", ProfileBackup.labels.getValue("sourceOrder").map { value ->
                value to { prefs.edit().putString("sourceOrder", value).apply(); reload() }
            })
        })
        playback.add(toggle("播放时继承其他服务器更新的进度", "inheritResume"))
        playback.add(controls.completion())
        playback.add(controls.resumeBack())
        playback.add(controls.adaptiveFrameRate())
        if (android.os.Build.VERSION.SDK_INT >= 23) playback.add(controls.refreshPause())
        val backup = mutableListOf<Pair<String, () -> Unit>>("偏好备份与同步" to ::syncPreferences)
        prefs.getString("coveHistory", null)?.let { records ->
            backup.add("原版观看记录" to { coveHistory(current, JSONArray(records)) })
        }
        val calendar = "TMDB 播出日历" to {
            val settings = mutableListOf<Pair<String, () -> Unit>>()
            settings.add("设置读取访问令牌" to { configureTmdb { information("TMDB", "已保存") } })
            if (prefs.contains("tmdbToken")) settings.add((if (services.tmdbToken == null) "清除访问令牌" else "恢复内置访问令牌") to {
                prefs.edit().remove("tmdbToken").remove("tmdbEncrypted").apply()
            })
            choices("日历数据来自 TMDB，未经 TMDB 认证或背书", settings)
        }
        val groups = mutableListOf("通用" to listOf(toggle("记录搜索历史", "rememberSearch", true)),
            "服务器与账号" to account, "首页" to home, "播放" to playback)
        groups.add("片头片尾" to (controls.skipPolicies() + ("社区片段 · ${prefs.getString("segmentSource", "关闭")}" to {
            choices("仅补充缺失标记 · 提交作品标识、时长和季集号", listOf("关闭", "IntroDB", "TheIntroDB").map { provider ->
                provider to { prefs.edit().putString("segmentSource", provider).apply(); reload() }
            })
        })))
        backup.add("SIMKL · 播放同步" to { configureService(prefs, "SIMKL") })
        groups.add("播放器界面" to listOf(toggle("简洁模式", "simpleHud"), toggle("显示影片 Logo", "hudLogo", true),
            toggle("显示服务器信息", "hudServer", true), toggle("显示时间", "hudClock", true),
            toggle("显示应用接收速度", "hudNetwork"), toggle("时间和网速跟随控制栏", "hudFollow", true),
            toggle("显示弹幕热力图", "hudHeat", true), toggle("显示进度缩略图", "hudThumbnail", true),
            toggle("播放信息 OSD", "hudOsd"), controls.timeout()))
        groups.add("遥控器" to listOf("MCP 远程控制（Agent）" to { mcp.show() }, controls.seekStep(true, ::prompt, ::information),
            controls.seekStep(false, ::prompt, ::information), controls.longPressSpeed(), toggle("返回键退出确认", "confirmExit", true)))
        groups.addAll(controls.groups())
        if ("MPV" in kernels) groups.add("MPV 高级设置" to listOf(
            "MPV 多线程加速 · ${prefs.getInt("mpvLanes", 0).let { if (it == 0 || activity.reducedMemory()) "关闭" else "$it 路" }}" to {
                choices("MPV 多线程加速 · 低内存设备自动关闭", ProfileBackup.numbers.getValue("mpvLanes").map { n ->
                    (if (n == 0) "关闭" else "$n 路") to { prefs.edit().putInt("mpvLanes", n).apply(); reload() }
                })
            },
            "自定义参数 · ${prefs.getString("mpvOptions", "").orEmpty().ifEmpty { "默认" }}" to {
                inputText("MPV · scale/cscale/dscale/deband/interpolation · 用分号分隔，留空重置") { raw ->
                    val options = raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }
                    if (options.any { !it.matches(Regex("(scale|cscale|dscale)=(bilinear|bicubic|lanczos|spline36|ewa_lanczos)|(deband|interpolation)=(yes|no)")) }) {
                        information("MPV 参数无效", "例如 scale=lanczos;deband=yes。缩放支持 bilinear、bicubic、lanczos、spline36、ewa_lanczos，开关支持 yes/no。")
                    } else {
                        prefs.edit().putString("mpvOptions", options.joinToString(";")).apply()
                        reload()
                    }
                }
            }))
        for ((scope, store) in listOf("当前账号" to prefs, "本地播放与 DLNA" to local.prefs)) {
            val styles = PlayerSettings(store, ::choices, ::reload)
            val connection = DanmakuSettings(store, services, ::choices, ::prompt, ::information, changed = ::reload)
            val providers = listOf("AI 字幕翻译档案" to {
                val profiles = TranslationProfile.all(activity)
                choices("AI 字幕翻译档案", listOf("手机扫码添加或更新" to ::phoneSetup) + profiles.map { profile ->
                    "${profile.name} · ${profile.model} · ${profile.target}" to {
                        confirmDanger("删除档案", profile.name, "删除") {
                            activity.getSharedPreferences("subtitle-profiles", 0).edit().remove(profile.name).apply()
                        }
                    }
                })
            }) + listOf("ASSRT", "OpenSubtitles").map { service ->
                "$service · 在线字幕" to { configureService(store, service) }
            }
            groups.add("字幕 · $scope" to (styles.subtitles(activity.filesDir) + providers))
            groups.add("弹幕 · $scope" to (connection.options() + styles.danmakuStyle(activity.reducedMemory())))
        }
        val offlineNetwork = if (offline.unmeteredOnly()) "不计流量的网络" else "任何网络"
        groups.add("网络存储" to listOf("存储与缓存管理" to { storage(current) }, "本地视频与网络目录" to ::localMedia, "下载管理" to { downloads() },
            "后台下载 · $offlineNetwork" to {
                choices("后台自动续传使用的网络", listOf("仅不计流量的网络" to true, "允许任何网络" to false).map { (label, enabled) ->
                    label to {
                        submit("正在保存下载设置…", { offline.setUnmeteredOnly(enabled) },
                            recover = { information("后台下载", it) }) { browse(current.query, replace = true) }
                    }
                })
            }))
        groups.add("网络访问" to listOf("信任的服务器证书" to { TrustedCertificates.manage(activity) },
            ("媒体流启用 HTTP/2 · " + if (AppProxy.mediaHttp2) "开" else "关") to {
            network.edit().putBoolean("mediaHttp2", !AppProxy.mediaHttp2).apply()
            information("媒体流协议", "下次播放生效，关闭时使用 HTTP/1.1")
        }, "网络诊断" to {
            submit("正在检查服务器连接…", { TvDiagnostics.diagnose(current.server.account.address) }) { result ->
                panel("服务器网络诊断", listOf("扫码导出脱敏日志" to ::phoneSetup, "关闭" to {}), description = result)
            }
        }, "扫码导出播放与崩溃日志" to ::phoneSetup, "应用内代理" to { proxySettings() }, lanHttpOption(), dlnaOption(), "清除当前账号媒体缓存" to {
            confirmDanger("清除媒体缓存", "将清除当前账号的媒体列表、详情与元数据本地缓存，下次打开会重新从服务器拉取。", "清除缓存") {
                submit("正在清除媒体缓存…", { current.cache.clear(); MetadataRepository.clear(activity, current.server.account.deviceId) }) {
                    information("媒体缓存", "已清除当前账号的媒体列表、详情和元数据缓存")
                }
            }
        }, "清除起播预取缓存" to {
            confirmDanger("清除起播预取缓存", "将删除本机已预取的视频头部缓存文件。", "清除缓存") {
                submit("正在清除起播预取缓存…", { PlaybackPrefetch.clear(activity) }) { cleared ->
                    information("起播预取", if (cleared) "预取缓存已清除" else "请退出播放后重新清理")
                }
            }
        }))
        groups.add("媒体资料" to listOf(calendar, toggle("自动补充多源元数据", "metadataAuto", services.tmdbToken != null), "多源元数据来源" to {
            val sources = MetadataSource.entries
            choices("多源元数据来源", sources.flatMap { source ->
                listOf((if (source.enabled(prefs, services)) "✓ " else "") + source.label to {
                    prefs.edit().putBoolean(source.enabledKey, !source.enabled(prefs, services)).apply()
                    reload()
                }) + if (source == MetadataSource.IMDB || source == MetadataSource.ROTTEN || source == MetadataSource.SEEKR) listOf(
                    "配置 ${source.label} 地址" to { prompt("${source.label} JSON 地址", false) { value ->
                        if (value.length !in 12..2048 || !value.startsWith("https://")) information(source.label, "只支持 HTTPS 地址")
                        else prefs.edit().putString(source.endpointKey, value).apply()
                    } }
                ) else emptyList()
            } + listOf("调整来源顺序" to {
                val order = MetadataSource.order(prefs).toMutableList()
                choices("来源顺序 · 选择置顶来源", order.map { source ->
                    "${order.indexOf(source) + 1}. ${source.label}" to {
                        order.remove(source)
                        order.add(0, source)
                        prefs.edit().putString("metadataSources", order.joinToString(",") { it.name }).apply()
                        reload()
                    }
                })
            }))
        }))
        if (android.os.Build.VERSION.SDK_INT >= 23) backup.add("Bangumi · 进度同步" to { bangumiAccount(current) })
        groups.add("备份与同步" to backup)
        if (!activity.reducedMemory()) groups.add("外观" to listOf(toggle("简化动效", "reduceEffects")))
        val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
        val includePreview = network.getBoolean("includePreviewUpdates", false)
        val channel = if (includePreview) "尝鲜版" else "正式版"
        groups.add("关于" to listOf("更新渠道 · $channel" to {
            choices("更新渠道 · 切换不会自动安装或降级", listOf(false, true).map { preview ->
                val label = if (preview) "尝鲜版 · 包含预发布版本，可能不稳定" else "正式版 · 仅接收正式发布"
                (if (preview == includePreview) "✓  $label" else label) to {
                    network.edit().putBoolean("includePreviewUpdates", preview).apply()
                    reload()
                }
            })
        }, "检查 GitHub 更新" to {
            submit("正在检查更新（$channel）…", { TvUpdate.latest(activity, includePreview) }, recover = { information("检查更新", it) }) { update ->
                if (update == null) information("检查更新", "$channel 暂无更高版本")
                else panel("${update.tag} · ${if (update.preview) "尝鲜版" else "正式版"}", listOf(
                    "取消" to {}, "下载并安装 · ${update.size / 1048576} MiB" to {
                        submit("下载并校验安装包…", { update.download(activity) }, recover = { information("更新失败", it) }) { intent ->
                            if (visible) installUpdate(intent, true)
                        }
                    }), description = update.asset)
            }
        }, "CovePlayer TV · ${info.versionName}" to {
            information("CovePlayer TV", "${info.versionName}    ·    Android ${android.os.Build.VERSION.RELEASE}\n" +
                "播放内核  ${kernels.joinToString(" / ")}\n${if (reduceEffects) "简化动效" else "完整动效"}")
        }))
        return groups
    }

    fun searchAll(text: String) {
        val term = text.trim()
        if (term.isEmpty()) inputText("搜索全部服务器") { if (it.isNotBlank()) searchAll(it) }
        else aggregate(Query("搜索 · $term", search = term))
    }

    private data class Hit(val account: String, val label: String, val video: Video, val server: Server)

    internal fun aggregatePage(origin: Library, query: Query, offsets: Map<String, Int>? = null,
                               seen: Set<String> = emptySet()): Pair<List<AggregateCard>, List<String>> {
        val recent = query.resume || query.sort == "DatePlayed"
        val pages = run {
            val cards = accounts.cards().filter { offsets == null || it.id in offsets }
            cards.map { card ->
                val start = offsets?.get(card.id) ?: 0
                val pending = browsing.submit<Pair<Server, com.coveplayer.core.Page>> {
                    val server = if (card.id == origin.server.account.deviceId) origin.server else accounts.get(card.id).server()
                    server to server.browse(query.copy(offset = start), limit = 30)
                }
                Triple(card, start, pending)
            }.map { (card, start, pending) -> Triple(card, start, runCatching { pending.get() }) }
        }
        val errors = mutableListOf<String>()
        val next = mutableMapOf<String, Int>()
        val hits = pages.flatMap { (card, start, result) ->
            val label = card.serverName.ifBlank { card.label } + " · " + card.user
            val response = result.getOrNull()
            val page = response?.second
            if (page == null) {
                errors.add("$label · " + sourceError(result.exceptionOrNull(), "读取失败"))
                emptyList()
            } else {
                if (page.hasMore) next[card.id] = start + page.videos.size
                page.videos.map { Hit(card.id, label, it, response.first) }
            }
        }
        val ids = seen.toMutableSet()
        val sorted = if (recent) hits.sortedByDescending { it.video.lastPlayed } else hits
        // 任一服务器还有下一页时，只消费所有服务器都已覆盖的时间区间。
        val boundary = if (recent) hits.filter { it.account in next }.groupBy { it.account }.values
            .mapNotNull { page -> page.minOfOrNull { it.video.lastPlayed } }.maxOrNull() else null
        val batch = if (boundary == null) sorted else {
            // 偏移量按照各服原始顺序推进，不能把某服后面的条目算在已消费的前缀内。
            hits.groupBy { it.account }.values.flatMap { page -> page.takeWhile { it.video.lastPlayed >= boundary } }
                .sortedByDescending { it.video.lastPlayed }
        }
        if (batch.size < sorted.size) {
            val consumed = batch.groupingBy { it.account }.eachCount()
            hits.groupingBy { it.account }.eachCount().forEach { (account, count) ->
                val used = consumed[account] ?: 0
                if (used < count) next[account] = (offsets?.get(account) ?: 0) + used
            }
        }
        val rows = batch.filter { hit ->
            val v = hit.video
            val provider = when {
                v.tmdbId > 0 -> "tmdb-${v.tmdbId}"
                v.imdbId.isNotBlank() -> v.imdbId
                v.tvdbId > 0 -> "tvdb-${v.tvdbId}"
                else -> null
            }
            !query.resume || provider == null || ids.add("${v.kind}:$provider:${v.seasonNumber}:${v.episodeNumber}")
        }.map { hit ->
            val video = hit.video
            val progress = if (video.positionMs > 0) " · ${video.positionMs / 60000} 分钟" else ""
            AggregateCard(hit.label + progress, hit.server, video) {
                fun open(current: Library) {
                    if (query.resume) episode(current, video.id, resumeAt = video.positionMs) else select(video)
                }
                if (hit.account == origin.server.account.deviceId) open(origin)
                else submit("正在切换到 ${hit.label}…", {
                    val target = openLibrary(activity, accounts.get(hit.account).server(), home(hit.account))
                    accounts.select(target.server.account)
                    target
                }) { target -> switch(target); if (visible) open(target) }
            }
        }.toMutableList()
        if (next.isNotEmpty()) rows.add(AggregateCard("加载下一批", null, null) { aggregate(query, next, ids) })
        if (errors.isNotEmpty()) rows.add(AggregateCard("重新读取", null, null) { aggregate(query, offsets, seen) })
        return rows to errors
    }

    fun aggregate(query: Query, offsets: Map<String, Int>? = null, seen: Set<String> = emptySet()) {
        val origin = library ?: return
        submit("正在读取全部服务器…", { aggregatePage(origin, query, offsets, seen) }) { (rows, errors) ->
            if (library !== origin || !visible) return@submit
            val title = "全部服务器 · ${query.title}"
            if (rows.isEmpty()) information(title, "暂无媒体")
            else {
                val heading = (listOf(title) + errors).joinToString("　")
                if (activity is AggregatePresenter) return@submit activity.presentAggregate(heading, rows, cardScale)
                val grid = AggregateGrid(activity, heading, rows, cardScale)
                menu = grid
                grid.setOnDismissListener { if (menu === grid) menu = null }
                grid.show()
            }
        }
    }

    fun actions(current: Library): List<Pair<String, () -> Unit>> {
        val q = current.query
        val item = current.item
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (q.settings) return settings(current).flatMap { it.second }
        if (q.resume || q.favorites || q.search != null || q.sort == "DatePlayed") {
            options.add("全部服务器" to { aggregate(q.copy(offset = 0)) })
        }
        if (item != null) {
            if (!item.series) {
                val seconds = item.positionMs / 1000
                val label = if (seconds > 0) "续播 · %d:%02d".format(seconds / 60, seconds % 60) else "播放"
                options.add(label to { playDetail(current, item, null) })
                options.add("音轨与字幕" to { episodeVersions(current, item) })
                if (item.sources.size > 1) options.add("选择版本" to {
                    choices(item.title, item.sources.map { source ->
                        val label = if (source.format.isNotBlank()) "${source.name} · ${source.format}" else source.name
                        label to { playDetail(current, item, source.id) }
                    })
                })
            }
            val series = if (item.series) item.id else item.seriesId
            if (item.series && current.videos.isNotEmpty()) {
                val next = current.videos.firstOrNull { it.positionMs > 0 }
                    ?: current.videos.firstOrNull { !it.played } ?: current.videos.first()
                options.add("播放 / 续播" to {
                    readMedia("正在读取续播记录…", {
                        current.cache.Read().browse(Query(resume = true)).videos.firstOrNull { it.seriesId == item.id } ?: next
                    }) { episode(current, it.id) }
                })
                options.add("选择版本" to { episodeVersions(current, current.videos.getOrNull(current.focus) ?: next) })
            }
            if (series != null) options.add("选择季" to {
                readMedia("正在读取季…", { current.cache.Read().folders(series) }) { seasons ->
                    choices("选择季", listOf("全部剧集" to { browse(Query(item.title, seriesId = series)) }) +
                        seasons.map { season -> season.name to {
                            browse(Query(season.name, seriesId = series, season = season.id))
                        } })
                }
            })
            options.add((if (item.favorite) "取消收藏" else "加入收藏") to { toggleFavorite(current, item) })
            if (!item.series) options.add((if (item.played) "标为未看" else "标为已看") to { togglePlayed(current, item) })
            options.addAll(detailExtras(current, item, null))
            options.add("多源元数据" to {
                submit("正在查询多源元数据…", { MetadataRepository(activity, current.server.account).query(item) },
                    recover = { information("多源元数据", it) }) { result ->
                    result?.let { information(item.title, it.text()) } ?: information("多源元数据", "没有可用结果")
                }
            })
            options.add("相似推荐" to { browse(Query("相似推荐 · ${item.title}", similar = series ?: item.id)) })
            if (item.credits.isNotEmpty()) options.add("演职人员" to {
                choices("演职人员", item.credits.map { credit -> credit.toString() to {
                    showCredit(current, credit)
                } })
            })
            options.add("媒体信息" to { information(item.title, item.mediaInformation().joinToString("\n")) })
            if (item.overview.isNotBlank()) options.add("完整简介" to {
                information(item.title, item.overview)
            })
        } else if (q.home) {
            options.add("电影" to { browse(Query("电影", type = "Movie")) })
            options.add("剧集" to { browse(Query("剧集", type = "Series")) })
            options.add("继续观看" to { browse(Query("继续观看", resume = true)) })
            options.add("全部服务器" to {
                choices("全部服务器", listOf(
                    "继续观看" to { aggregate(Query("继续观看", resume = true)) },
                    "收藏" to { aggregate(Query("收藏", favorites = true)) },
                    "观看记录" to { aggregate(Query("观看记录", type = "Movie,Episode", sort = "DatePlayed", filter = "IsPlayed")) },
                    "搜索" to { searchAll("") }))
            })
            options.add("观看记录" to {
                browse(Query("观看记录", type = "Movie,Episode", sort = "DatePlayed", filter = "IsPlayed"))
            })
            options.add("最近添加" to { browse(Query()) })
            if (castSender?.active == true) options.add("控制 Google Cast" to castSender::controls)
            options.add("媒体库统计" to { libraryStatistics(current.server) })
            options.add("本地视频" to ::localMedia)
            options.add("播出日历" to { calendar() })
            options.add("播放队列" to { queueMenu(current) { id -> episode(current, id, queued = true) } })
            return options
        } else if (q.sort == "DatePlayed") {
            options.add("继续观看" to { browse(Query("继续观看", resume = true)) })
        } else if (q.airDate != null) {
            options.add("选择日期" to { calendar() })
        } else if (q.seriesId == null && !q.resume && q.similar == null && q.playlist == null) {
            if (q.search != null) options.add("重新搜索" to ::search)
            val types = mapOf("Movie,Series,Episode" to "全部", "Movie,Series" to "影视", "Movie" to "电影", "Series" to "剧集", "Episode" to "单集")
            val sorts = mapOf("DateCreated" to "添加时间", "SortName" to "名称", "PremiereDate" to "上映日期", "CommunityRating" to "评分")
            val filters = mapOf(null to "所有状态", "IsUnplayed" to "未看", "IsPlayed" to "看过", "IsResumable" to "观看中")
            options.add(types.getValue(q.type) to {
                choices("分类", types.map { (key, label) -> label to {
                    val title = if (!q.mediaWall && q.folder == null && q.search == null && q.person == null && !q.favorites) label else q.title
                    browse(q.copy(title = title, type = key, genre = null, year = null, offset = 0), replace = true)
                } })
            })
            options.add((sorts.getValue(q.sort) + if (q.descending) " ↓" else " ↑") to {
                choices("排序", sorts.map { (key, label) -> label to {
                    browse(q.copy(sort = key, descending = key != "SortName", offset = 0), replace = true)
                } } + ("反转顺序" to { browse(q.copy(descending = !q.descending, offset = 0), replace = true) }))
            })
            options.add(filters.getValue(q.filter) to {
                choices("筛选", filters.map { (key, label) -> label to { browse(q.copy(filter = key, offset = 0), replace = true) } })
            })
            for (years in listOf(false, true)) {
                val title = if (years) "年份" else "类型"
                val selected = if (years) q.year else q.genre
                options.add((selected ?: title) to {
                    submit("正在读取$title…", {
                        try {
                            current.server.filterValues(q, years)
                        } catch (error: ServerError) {
                            if (error.status !in listOf(404, 405, 501) && !error.html) throw error
                            emptyList()
                        }
                    }) { values ->
                        if (values.isEmpty() && selected == null) render(current, "服务器未提供$title")
                        else choices(title, (listOf(null) + values).map { value ->
                            (value ?: "全部$title") to {
                                val changed = if (years) q.copy(year = value) else q.copy(genre = value)
                                browse(changed.copy(offset = 0), replace = true)
                            }
                        })
                    }
                })
            }
            if (q.genre != null || q.year != null || q.filter != null) options.add("清除筛选" to {
                browse(q.copy(genre = null, year = null, filter = null, offset = 0), replace = true)
            })
        }
        val step = if (q.seriesId != null || item?.series == true) 50 else 30
        if (step == 50 && current.page.total > 50) options.add("选择区间" to { episodeRanges(current) })
        if (q.offset > 0) options.add("上一页" to { browse(q.copy(offset = (q.offset - step).coerceAtLeast(0)), replace = true) })
        if (current.page.hasMore) options.add("下一页" to { browse(q.copy(offset = q.offset + current.videos.size), replace = true) })
        return options
    }

    fun select(video: Video) = browse(when (video.kind) {
        "Playlist" -> Query(video.title, playlist = video.id)
        "BoxSet" -> Query(video.title, folder = video.id, type = "Movie,Series")
        else -> Query(video.title, detail = video.id)
    })

    internal fun openPoster(current: Library, video: Video, resume: Boolean) {
        if (resume && prefs.getBoolean("directResume", false)) playFeature(current, video) else select(video)
    }

    internal fun posterActions(current: Library, video: Video) = buildList<Pair<String, () -> Unit>> {
        val playable = video.kind != "Playlist" && video.kind != "BoxSet"
        if (playable) add((if (video.positionMs > 0) "继续播放" else "立即播放") to { playFeature(current, video) })
        add((if (playable) "查看详情" else "打开") to { select(video) })
        add((if (video.favorite) "取消收藏" else "加入收藏") to { toggleFavorite(current, video) })
        if (playable && !video.series) {
            add((if (video.played) "标为未看" else "标为已看") to { togglePlayed(current, video) })
            addAll(detailExtras(current, video, null, fromPoster = true).filter {
                it.first == "移出继续观看" || it.first == "加入播放队列" && video.id !in queue
            })
        }
        if (video.overview.isNotBlank()) add("完整简介" to { information(video.title, video.overview) })
    }

    internal fun showPosterActions(current: Library, video: Video) = choices(video.title, posterActions(current, video))

    internal fun playFeature(current: Library, video: Video) {
        if (!video.series) return episode(current, video.id)
        readMedia("正在读取剧集…", {
            current.cache.Read().browse(Query(resume = true)).videos.firstOrNull { it.seriesId == video.id }
                ?: current.server.episodeToPlay(video.id)
        }) { target ->
            if (target == null) select(video) else episode(current, target.id)
        }
    }

    private fun episode(current: Library, id: String, queued: Boolean = false, resumeAt: Long? = null, version: String? = null, selection: PlaybackChoice? = null, restart: PlaybackRequest? = null) {
        readMedia("正在读取媒体…", { atStage("读取媒体详情") { current.cache.Read().details(id) } }) { next ->
            if (!visible) return@readMedia
            if (current.item == null || current.item.series || current.query.seriesId != null) history.add(current.place())
            show(Library(current.server, current.images, Query(next.title, detail = id),
                com.coveplayer.core.Page(emptyList(), false), next, cache = current.cache))
            if (restart != null) return@readMedia play(library!!, restart.copy(video = next))
            val choice = selection ?: version?.let { PlaybackChoice(it) } ?: remembered(next)
            if (selection != null || version != null) prefs.saveChoice(next, choice)
            play(library!!, PlaybackRequest(next, quality, sourceId = choice.source, positionMs = resumeAt ?: next.positionMs,
                audio = choice.audio, subtitle = choice.subtitle, secondarySubtitle = choice.secondary,
                queued = queued, resumeBack = resumeAt == null, automatic = selection != null && selection.source == null))
        }
    }

    private fun play(current: Library, request: PlaybackRequest) {
        val item = request.video
        val source = request.sourceId
        val position = request.positionMs
        val mode = request.quality
        val audio = request.audio
        val subtitle = request.subtitle
        val queued = request.queued
        val server = current.server
        detailWarm?.cancel(true)
        val generation = privacyGeneration
        val order = prefs.getString("sourceOrder", "自动选择").orEmpty()
        if (!request.automatic && order == "每次询问" && source == null && item.sources.size > 1) {
            return panel("选择播放版本", item.sources.map { version ->
                "${version.name} · ${version.format}" to {
                    play(current, request.copy(sourceId = version.id))
                }
            }, back = playbackHost::abortPending)
        }
        if (request.resumeBack && position == item.positionMs && prefs.getBoolean("inheritResume", false) && item.kind in listOf("Movie", "Episode")) {
            return submit("正在比较各服务器续播时间…", {
                val results = matchingSources(current, item)
                val latest = results.flatMap { it.second.getOrNull().orEmpty() }.filter { it.lastPlayed.isNotBlank() }
                    .maxByOrNull { it.lastPlayed }
                val here = server.details(item.id)
                val at = if (latest != null && latest.lastPlayed > here.lastPlayed) latest.positionMs else position
                at to results.count { it.second.isFailure }
            }, recover = { message ->
                choices(message, listOf("使用当前服务器进度" to {
                    play(current, request.resume(source, resumePosition(position)))
                }))
            }) { (at, errors) ->
                if (errors > 0) android.widget.Toast.makeText(activity, "$errors 个服务器无法读取进度", android.widget.Toast.LENGTH_SHORT).show()
                if (generation == privacyGeneration && visible && pendingTv == null && library?.server === server) {
                    play(current, request.resume(source, resumePosition(at)))
                }
            }
        }
        val discPrefs by lazy { profile(server.account.deviceId) }
        fun discKey(version: String) = "disc-title-" + org.json.JSONArray(
            listOf(PlaybackDatabase.scope(server.account), item.id, version))
        data class Prepared(val stream: com.coveplayer.core.Stream, val title: BluRayTitle?,
                            val fallback: Boolean = false, val titles: List<Pair<String, BluRayTitle>> = emptyList(),
                            val selected: String? = null)
        val series = item.seriesId
        val startPosition = if (request.resumeBack && position > 0L) resumePosition(position) else position
        val dolbyPolicy = DolbyVisionPolicy(activity.window.decorView.display,
            prefs.getString("dolbyVisionMode", "自动"))
        val transcode = mode != 0 || audio != null || (subtitle != null && subtitle >= 0 && item.sources.find { it.id == source }?.subtitles?.find { it.index == subtitle }?.codec?.lowercase() !in textCodecs)
        fun recover(reason: PlaybackFailure, at: Long, failedSource: String?) {
            openingTv = null
            if (reason == PlaybackFailure.CANCELLED) return
            val media = reason.compatibility || reason == PlaybackFailure.UNKNOWN || reason == PlaybackFailure.PREMATURE
            val options = mutableListOf<Pair<String, () -> Unit>>()
            if (reason == PlaybackFailure.AUTH) options.add("重新登录" to { editRoute(server.account.deviceId) })
            val retry = if (reason == PlaybackFailure.MISSING) "重新加载" else "重试"
            val retryRequest = request.resume(failedSource, at)
            options.add(retry to { play(current, retryRequest) })
            if (media && !transcode) options.add("改用转码" to { play(current, retryRequest.copy(quality = 1)) })
            else if (media) options.add("自动画质与默认轨道" to {
                play(current, retryRequest.copy(quality = 0, audio = null, subtitle = null, secondarySubtitle = null))
            })
            if (media && kernels.size > 1 && !transcode) options.add("切换播放内核" to {
                val currentKernel = request.kernel ?: prefs.getString("kernel", AUTO)
                choices("切换播放内核", (listOf(AUTO) + kernels).map { name ->
                    (if (name == currentKernel) "✓  $name" else name) to {
                        play(current, retryRequest.copy(kernel = name))
                    }
                })
            })
            if (media || reason == PlaybackFailure.MISSING) for (version in item.sources) {
                if (version.id != failedSource) {
                    val label = if (version.format.isNotBlank()) "${version.name} · ${version.format}" else version.name
                    options.add("切换版本 · $label" to {
                        play(current, request.switchVersion(version.id, at).copy(quality = 0))
                    })
                }
            }
            if (queued) options.add("播放队列" to { queueMenu(current) { id -> episode(current, id, true) } })
            options.add("切换线路" to {
                routes(current) { candidate ->
                    switchToRoute(current, candidate) { target -> episode(target, item.id, restart = retryRequest) }
                }
            })
            options.add("切换账号" to ::chooseAccount)
            options.add("返回" to {})
            choices(reason.hint, options)
        }

        fun offerNext(id: String?, title: String?) {
            val cancel = { playbackHost.abortPending(); browse(current.query, replace = true) }
            if (id == null || title == null) cancel()
            else nextPrompt(title, cancel) { episode(current, id, queued) }
        }
        submit("正在准备播放…", {
            atStage("获取播放地址") {
                val native = playbackKernel(prefs, item.id, request.kernel) != EXO
                fun negotiate(forceTranscode: Boolean, version: String?) =
                    server.playback(item.copy(positionMs = startPosition), forceTranscode, audioCodecs(), !native && baselineOnly(),
                        version, audio, subtitle, listOf(6000000, 6000000, 3000000, 1000000)[mode],
                        declaredVideoCodecs(native), { !request.retryBaseLayer && dolbyPolicy.preserve(it) }, dolbyPolicy::baseLayer,
                        allowDiscImage = IsoNative.available, sourceOrder = order,
                        nativeKernel = native, fresh = request.refreshes > 0)
                val stream = negotiate(transcode, source)
                val uri = android.net.Uri.parse(stream.url)
                val title = try {
                    when {
                        stream.discDirectory -> {
                            val base = uri.buildUpon().encodedQuery(null).build().toString().trimEnd('/') + "/"
                            val dav = WebDav(base, server.origin, stream.headers)
                            val metadata = server.origin.httpRangeSource(stream.headers, followRedirects = false,
                                callTimeoutSeconds = 5)
                            val reader = RemoteBluRay(dav::listDisc, metadata)
                            val media = server.origin.httpRangeSource(stream.headers, followRedirects = false)
                            val preferred = request.discTitle ?: discPrefs.getString(discKey(stream.sourceId), null)
                            val titles = reader.serverTitles(LocalMedia.Entry(uri, "BDMV", true, "server"), preferred, media)
                            if (Thread.currentThread().isInterrupted) throw InterruptedException()
                            val selected = if (preferred == null) titles.firstOrNull()
                                else titles.firstOrNull { it.first == preferred }
                            selected ?: throw ServerError("服务器蓝光目录中没有可读取的所选标题")
                            return@atStage Prepared(stream, selected.second, titles = titles, selected = selected.first)
                        }
                        stream.discImage -> BluRayIso(activity.contentResolver, uri) {
                            server.origin.remoteIsoReader(it, stream.headers)
                        }.title()
                        stream.discPlaylist -> ServerBluRay(uri, server.origin.mediaDataSource(stream.headers)).title()
                        // 服务器直接暴露 M2TS 时，仍需适配 192/188 字节传输包。
                        uri.lastPathSegment.orEmpty().endsWith(".m2ts", true) &&
                            stream.method in setOf("DirectPlay", "DirectStream") -> BluRayTitle(
                            listOf(BluRaySegment(uri)),
                            dataSource = androidx.media3.datasource.DataSource.Factory {
                                server.origin.mediaDataSource(stream.headers).createDataSource()
                            }
                        )
                        else -> null
                    }
                } catch (error: Exception) {
                    if (Thread.currentThread().isInterrupted || error is InterruptedException ||
                        !(stream.discImage || stream.discPlaylist || stream.discDirectory)) throw error
                    if (PlaybackFailure.classify(error) != PlaybackFailure.UNKNOWN) throw error
                    val fallback = negotiate(true, stream.sourceId)
                    if (!fallback.hls) throw ServerError("蓝光读取失败，服务器未提供 HLS 转码")
                    return@atStage Prepared(fallback, null, fallback = true)
                }
                Prepared(stream, title)
            }
        }, playbackError = { reason ->
            TvDiagnostics.record("播放协商 · $reason")
            recover(reason, startPosition, source)
        }) { prepared ->
            val (stream, bluRay, discFallback) = prepared
            if (!visible || library?.server !== server || !accounts.allowed(server.account.deviceId)) {
                playbackHost.abortPending()
                return@submit
            }
            if (discFallback) android.widget.Toast.makeText(activity, "蓝光读取失败，正在使用服务器转码",
                android.widget.Toast.LENGTH_SHORT).show()
            val playItem = bluRay?.let { title ->
                item.copy(chapters = if (stream.discDirectory || title.chapters.isNotEmpty()) title.chapters else item.chapters,
                    durationMs = (title.durationUs / 1000).takeIf { it > 0 } ?: item.durationMs)
            } ?: item
            val version = item.sources.find { it.id == stream.sourceId }
            val prepareNext: (() -> java.util.concurrent.Future<*>)? =
                if (autoNext && !queued && series != null && !stream.hls && !activity.reducedMemory() &&
                    prefs.getInt("nextMiB", 32) > 0) {
                    val codecs = audioCodecs()
                    val baseline = baselineOnly()
                    fun(): java.util.concurrent.Future<*> {
                        return PlaybackPrefetch.warmNext(activity.applicationContext, server, prefs.getInt("nextMiB", 32)) {
                            server.adjacentEpisode(series, item.id, true)?.let { next ->
                                val position = resumePosition(next.positionMs)
                                val native = playbackKernel(prefs, next.id) != EXO
                                server.playback(next.copy(positionMs = position), false, codecs, !native && baseline,
                                    videoCodecs = declaredVideoCodecs(native), nativeKernel = native, allowDolbyVision = dolbyPolicy::preserve,
                                    dolbyVisionBaseLayer = dolbyPolicy::baseLayer, sourceOrder = order)
                            }
                        }
                    }
                } else null
            val currentPage = series?.let { lazy { server.episodePage(it, item) } }
            var playbackStarted = false
            playingId = item.id
            openingTv = null
            player = activity.showPlayer(server, stream, playItem, prefs, ::choices, ::information,
                ::pickSubtitle, ::prompt, queueKeys = queue.keys.toList(), remoteControl = ::updateRemotePlayback, host = playbackHost, ownsDialog = { player === it },
                neighbors = if (queued) null else currentPage?.let { episodes ->
                    { update ->
                        browsing.submit {
                            try {
                                val (offset, page) = episodes.value
                                val index = page.videos.indexOfFirst { it.id == item.id }
                                activity.runOnUiThread {
                                    update(offset + index > 0, page.hasMore || index < page.videos.lastIndex)
                                }
                            } catch (error: Exception) {
                                if (!Thread.currentThread().isInterrupted) activity.runOnUiThread {
                                    if (library === current && player?.isShowing == true) android.widget.Toast.makeText(activity,
                                        "读取相邻剧集失败 · ${failureMessage(error)}", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                },
                remoteEpisode = if (queued) ({ forward, replace ->
                    val keys = queue.keys.toList()
                    val index = keys.indexOf(item.id)
                    val next = if (index < 0) null else keys.getOrNull(index + if (forward) 1 else -1)
                    if (next == null) false else {
                        replace { episode(current, next, true) }
                        true
                    }
                }) else null,
                hasNextCandidate = series != null || queued,
                prepareNext = prepareNext, explicitKernel = request.kernel, secondarySubtitle = request.secondarySubtitle, primarySubtitle = subtitle,
                onStarted = {
                    playbackStarted = true
                    if (!privatePlayback) prepared.selected?.let { selected ->
                        discPrefs.edit().putString(discKey(stream.sourceId), selected).apply()
                    }
                },
                castAction = castSender?.let {
                    { at -> player?.let { dialog -> cast(current, item, stream.sourceId, at,
                        stream.audio, stream.subtitle, dialog) } }
                },
                remoteVersion = { selected, at ->
                    val next = if (selected == stream.sourceId) request.resume(selected, at) else request.switchVersion(selected, at)
                    play(current, next)
                },
                remoteServerTrack = { type, index, at ->
                    val resumed = request.resume(stream.sourceId, at)
                    play(current, if (type == androidx.media3.common.C.TRACK_TYPE_AUDIO) resumed.copy(audio = index)
                        else resumed.copy(subtitle = index))
                }, stopped = { updated ->
                    current.cache.changed(updated)
                    activity.runOnUiThread {
                        val screen = library
                        if (screen?.server === server && !screen.query.settings && visible && !busy && player == null && loading == null) {
                            refresh(screen)
                        }
                    }
                }, onClose = { ended, error, at ->
                subtitleResult = null
                player = null
                playingId = null
                menu?.dismiss()
                if (pendingTv != null) return@showPlayer openPendingTv()
                if (visible) {
                    when {
                        request.canRefresh(stream, error) -> play(current, request.refreshed(stream, at))
                        !request.retryBaseLayer && stream.canRetryDolbyVisionBaseLayer && error?.canRetryBaseLayer == true -> {
                            TvDiagnostics.record("Dolby Vision · $error · 重试 HEVC 基础层")
                            android.widget.Toast.makeText(activity, "杜比视界播放失败，正在使用 HEVC 基础层",
                                android.widget.Toast.LENGTH_SHORT).show()
                            play(current, request.resume(stream.sourceId, at).copy(kernel = EXO, retryBaseLayer = true))
                        }
                        error != null && (error.compatibility || error == PlaybackFailure.PREMATURE) && !transcode &&
                            (!playbackStarted || stream.strm || stream.dolbyVision != null ||
                                stream.discDirectory || stream.discPlaylist || stream.discImage) &&
                            stream.method != "Transcode" ->
                            play(current, request.resume(stream.sourceId, at).copy(quality = 1))
                        error != null -> recover(error, at, stream.sourceId)
                        ended && queued -> {
                            val index = queue.keys.indexOf(item.id)
                            val next = if (index >= 0) queue.entries.elementAtOrNull(index + 1) else null
                            offerNext(next?.key, next?.value)
                        }
                        ended && series != null -> {
                            submit("正在查找下一集…", {
                                server.adjacentEpisode(series, item.id, true)
                            }) { next ->
                                if (visible) offerNext(next?.id, next?.title)
                            }
                        }
                        else -> if (!privatePlayback && current.item?.id == item.id) {
                            val updated = item.copy(positionMs = if (ended) 0 else at, played = ended || item.played)
                            val next = Library(server, current.images, current.query, current.page, updated, current.resume, current.cache)
                            next.restore(current.place())
                            show(next)
                        }
                    }
                }
            }, bluRay = bluRay, discTitles = prepared.titles.size > 1) { panel, tracks, change ->
                fun restart(selected: String = stream.sourceId, sound: Int? = audio,
                            text: Int? = subtitle, level: Int = mode) {
                    change { at ->
                        val next = if (selected == stream.sourceId) request.resume(selected, at).copy(audio = sound, subtitle = text)
                            else request.switchVersion(selected, at)
                        play(current, next.copy(quality = level))
                    }
                }
                when (panel) {
                    "其他服务器片源" -> otherSources(current, item, change)
                    "切换服务器线路" -> routes(current) { candidate ->
                        change { at ->
                            switchToRoute(current, candidate) { target ->
                                episode(target, item.id, restart = request.resume(stream.sourceId, at))
                            }
                        }
                    }
                    "蓝光标题" -> choices("蓝光标题", prepared.titles.map { (id, title) ->
                        val mark = if (id == prepared.selected) "✓  " else ""
                        val angle = if (title.angleCount > 1) " · 角度 ${title.angle + 1}" else ""
                        val duration = title.durationUs / 1_000_000
                        val time = "%02d:%02d:%02d".format(duration / 3600, duration / 60 % 60, duration % 60)
                        "$mark${id.substringBefore(':')}$angle · $time" to {
                            if (id != prepared.selected) change { at ->
                                val start = if (id.substringBefore(':') == prepared.selected?.substringBefore(':')) at else 0L
                                play(current, request.resume(stream.sourceId, start).copy(discTitle = id))
                            }
                        }
                    })
                    "浏览队列" -> strip(server, item.id, "播放队列", queue.map { (id, name) ->
                        StripItem(id, name, "${server.account.address.trimEnd('/')}/Items/${android.net.Uri.encode(id)}/Images/Primary?maxHeight=360")
                    }) { id -> change { episode(current, id, true) } }
                    "队列" -> queueMenu(current) { id -> change { episode(current, id, true) } }
                    "画质" -> pickQuality(mode) { restart(level = it) }
                    "版本" -> choices("媒体版本", item.sources.map { v ->
                        val name = if (v.format.isNotBlank()) "${v.name} · ${v.format}" else v.name
                        (if (v.id == stream.sourceId) "✓  $name" else name) to { restart(v.id, null, null) }
                    })
                    "音轨" -> choices("音轨", tracks + listOf("服务器默认" to {
                        if (!privatePlayback) prefs.edit().remove("audio").apply()
                        restart(sound = null)
                    }) +
                        version?.audio.orEmpty().map { track -> "服务器 · ${track.label}" to { restart(sound = track.index) } })
                    "字幕" -> {
                        val externalIndexes = stream.externalSubtitles.map { it.index }.toSet()
                        choices("字幕", tracks + listOf("关闭服务器字幕" to {
                            if (!privatePlayback) prefs.edit().remove("text").putBoolean("disabled", true).apply()
                            restart(text = -1)
                        },
                            "服务器默认" to {
                                if (!privatePlayback) prefs.edit().remove("text").remove("disabled").apply()
                                restart(text = null)
                            }) + version?.subtitles.orEmpty().filterNot { it.index in externalIndexes }.map { track ->
                            "服务器 · ${track.label}" to { restart(text = track.index) }
                        })
                    }
                    "上一集", "下一集" -> if (series != null) {
                        val playing = player
                        submit("正在查找$panel…", {
                            server.adjacentEpisode(series, item.id, panel == "下一集")
                        }) { adjacent ->
                            if (playing !== player || playing?.isShowing != true) return@submit
                            if (adjacent == null) information(panel, "没有可播放的$panel")
                            else change { episode(current, adjacent.id) }
                        }
                    }
                    "选集" -> if (series != null) {
                        val playing = player
                        fun listEpisodes(start: Int? = null) {
                            submit("正在读取剧集…", {
                                if (start == null) requireNotNull(currentPage).value
                                else start to server.browse(Query(seriesId = series, offset = start), limit = 50)
                            }) { (offset, page) ->
                                if (player !== playing || playing?.isShowing != true) return@submit
                                val cards = page.videos.map { video ->
                                    val season = if (video.seasonNumber == 0) "特别篇" else "S${video.seasonNumber}"
                                    StripItem(video.id, video.episodeTitle, video.poster.ifBlank { video.background.orEmpty() },
                                        "${season} E${video.episodeNumber}" + if (video.played) "  ✓" else "",
                                        if (video.durationMs > 0) video.positionMs.toFloat() / video.durationMs else 0f)
                                }
                                strip(server, item.id, "${item.seriesName}  ·  ${offset + 1}–${offset + cards.size} / ${page.total}", cards,
                                    previous = if (offset > 0) ({ listEpisodes((offset - 50).coerceAtLeast(0)) }) else null,
                                    next = if (page.hasMore) ({ listEpisodes(offset + cards.size) }) else null,
                                    ranges = if (page.total > 50) ({
                                        val ranges = (0 until page.total step 50).map { startIndex ->
                                            "${startIndex + 1} – ${minOf(startIndex + 50, page.total)}" to { listEpisodes(startIndex) }
                                        }
                                        panel("选择区间", ranges, focusIndex = offset / 50)
                                    }) else null) { id -> change { episode(current, id) } }
                            }
                        }
                        listEpisodes()
                    }
                }
            }
        }
    }
}


