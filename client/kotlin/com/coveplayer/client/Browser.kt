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

class Browser(
    private val activity: Activity,
    private val baselineOnly: () -> Boolean,
    private val render: (Library?, String) -> Unit
) {
    data class ResourceCard(val id: String, val title: String, val subtitle: String,
                            val address: String, val jellyfin: Boolean, val active: Boolean)
    private var folderCards: List<com.coveplayer.core.Folder> = emptyList()

    fun mediaFolders(): List<com.coveplayer.core.Folder> = folderCards
    private val accounts = Accounts(activity.applicationContext)
    private val network = activity.getSharedPreferences("network", Activity.MODE_PRIVATE)
    init {
        lanHttpEnabled = network.getBoolean("lanHttp", true)
    }
    private class Place(val query: Query, val row: Int, val index: Int, val id: String?, val card: Boolean, val action: Int)
    private val history = mutableListOf<Place>()
    private val queue = linkedMapOf<String, String>()
    private val legacy = activity.getSharedPreferences("playback", Activity.MODE_PRIVATE)
    private var prefs = legacy
    private fun profile(id: String) = activity.getSharedPreferences("tracks-$id", Activity.MODE_PRIVATE)
    private val homeTypes = mapOf("Movie,Series,Episode" to "最近添加", "Movie" to "最新电影",
        "Series" to "最新剧集", "Episode" to "最新单集")

    private fun home(id: String): Query {
        val settings = profile(id)
        val type = settings.getString("homeType", null)?.takeIf { it in homeTypes } ?: homeTypes.keys.first()
        return Query(homeTypes.getValue(type), home = true, type = type, showResume = settings.getBoolean("homeResume", true))
    }
    private val qualities = listOf("自动", "转码 · 6 Mbps", "转码 · 3 Mbps", "转码 · 1 Mbps")
    private val quality get() = prefs.getInt("quality", 0)
    private val autoNext get() = prefs.getBoolean("next", true)
    private var library: Library? = null
    var restoring = true
        private set
    private var refreshDetail = false
    private var busy = false
    private val browsing = Executors.newFixedThreadPool(if (activity.reducedMemory()) 2 else 3)
    private var navigationId = 0L
    private var loading: java.util.concurrent.Future<*>? = null
    private var refreshing: java.util.concurrent.Future<*>? = null
    private var visible = false
    private var player: Dialog? = null
    private var menu: Dialog? = null
    private var subtitleResult: ((Uri?) -> Unit)? = null
    private var backupOwner: String? = null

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

    fun fileResult(code: Int, result: Int, data: Intent?) {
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
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSaveEnabled = false
            }
        }
        panel(title, listOf("确定" to {
            val value = input.text.toString()
            input.text.clear()
            accept(if (trim) value.trim() else value)
        }), input = input)
    }

    fun start() {
        visible = true
        if (refreshDetail) {
            refreshDetail = false
            library?.let { browse(it.query, replace = true) }
        }
    }

    fun stop(destroy: Boolean = false) {
        visible = false
        if (loading != null) render(library, "")
        cancelNavigation()
        if (destroy) {
            library?.cache?.close()
            browsing.shutdown()
        }
        rememberFolder()
        if (subtitleResult != null && !destroy) return
        subtitleResult = null
        if (player != null) refreshDetail = true
        player?.dismiss()
        player = null
        menu?.dismiss()
    }

    private fun <T> submit(message: String, action: () -> T, recover: ((String) -> Unit)? = null, success: (T) -> Unit) {
        if (busy) return
        cancelNavigation()
        busy = true
        render(library, message)
        requests.execute {
            val result = try {
                Result.success(action())
            } catch (e: Exception) {
                Result.failure(e)
            }
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                busy = false
                val initial = restoring
                restoring = false
                result.fold({ value ->
                    if (!initial) render(library, "")
                    success(value)
                }, { error ->
                    val message = failureMessage(error)
                    render(library, message)
                    if (visible && recover != null) {
                        recover(message)
                    } else if (visible && (library != null || initial || error is java.io.IOException)) {
                        val repeat = { submit("正在重试…", action, success = success) }
                        choices(message, listOf("重试" to { repeat() }, "切换账号" to ::chooseAccount,
                            "本地视频" to ::localMedia))
                    }
                })
            }
        }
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
        if (busy || browsing.isShutdown) return
        cancelNavigation()
        val owner = navigationId
        val current = library
        val root = activity.window.decorView
        root.postDelayed({
            if (owner == navigationId && loading != null && visible) render(current, message)
        }, 250)
        loading = browsing.submit {
            val version = current?.cache?.revision
            val result = runCatching(read)
            activity.runOnUiThread {
                if (owner != navigationId || library !== current || activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                loading = null
                if (current?.cache?.revision != version) {
                    readMedia(message, read, display)
                    return@runOnUiThread
                }
                render(current, "")
                result.fold(display) { error ->
                    val reason = failureMessage(error)
                    render(current, reason)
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
        cancelNavigation()
        if (library?.cache !== next?.cache) library?.cache?.close()
        library = next
        val empty = next != null && !next.query.settings && next.item == null && next.videos.isEmpty() && next.resume.isEmpty()
        render(next, when {
            !empty -> message
            next?.query?.similar != null -> "服务器暂无相似推荐"
            else -> "暂无媒体"
        })
        if (next?.stale == true) refresh(next)
    }

    private fun switch(next: Library?) {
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
    }

    private fun saved(id: String): Library {
        val saved = accounts.get(id)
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
            if (server.account.address != saved.address) accounts.select(server.account)
            return next
        } catch (error: ServerError) {
            if (error.status == 401) accounts.remove(id)
            throw error
        }
    }

    fun restore() {
        val intent = activity.intent
        val uri = intent.data
        if (intent.action == Intent.ACTION_VIEW && uri?.scheme == "content" && intent.type?.startsWith("video/") == true) {
            openFile(uri, false, false)
        } else submit("正在恢复会话…", { accounts.restorable()?.let(::saved) }, success = ::switch)
    }

    fun login(address: String, name: String, password: String, port: String = "") {
        val base = if (port.isBlank()) address else {
            val number = port.trim().toIntOrNull()
            if (number == null || number !in 1..65535) return render(library, "端口范围为 1–65535")
            val uri = Uri.parse(address.trim())
            val authority = uri.encodedAuthority ?: return render(library, "请填写包含 https:// 或 http:// 的地址")
            if ('@' in authority) return render(library, "请单独填写用户名和密码")
            val host = if (authority.lastIndexOf(':') > authority.lastIndexOf(']')) authority.substringBeforeLast(':') else authority
            uri.buildUpon().encodedAuthority("$host:$number").build().toString()
        }
        submit("正在登录…", { accounts.login(base, name, password) }) { id ->
            submit("登录成功，正在加载首页…", { saved(id) }, success = ::switch)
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
        panel(title, listOf("关闭" to {}), description = text)
    }

    private fun panel(title: String, options: List<Pair<String, () -> Unit>>,
                      description: String? = null, input: EditText? = null, countdown: (() -> Unit)? = null,
                      qr: android.widget.ImageView? = null, onDismiss: (() -> Unit)? = null,
                      back: (() -> Unit)? = null, focusIndex: Int? = null) {
        val metrics = activity.resources.displayMetrics
        fun dp(value: Int) = (value * metrics.density).toInt()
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
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
            cornerRadius = if (side) 0f else dp(22).toFloat()
            setColor(if (side) 0xF50D151E.toInt() else 0xFA111B26.toInt())
        })
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(18))
        }
        body.addView(TextView(activity).apply {
            text = title
            textSize = 21f
            setTextColor(-1)
            setPadding(dp(8), 0, dp(8), dp(14))
        })
        if (input != null) {
            input.setTextColor(-1)
            input.setHintTextColor(0xFFB6C6D7.toInt())
            input.setPadding(dp(12), dp(12), dp(12), dp(12))
            fun highlight(focused: Boolean) {
                input.background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(0xFF223546.toInt())
                    if (focused) setStroke(dp(2), -1)
                }
            }
            highlight(false)
            input.setOnFocusChangeListener { _, focused -> highlight(focused) }
            body.addView(input, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
        if (description != null) body.addView(TextView(activity).apply {
            text = description
            textSize = 16f
            setTextColor(0xFFD3E2EA.toInt())
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(8), 0, dp(8), dp(14))
        })
        if (qr != null) body.addView(qr, -1, minOf(dp(240), metrics.heightPixels / 2))
        for ((label, action) in options) {
            val button = TextView(activity).apply {
                text = label
                textSize = 16f
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(46)
                setPadding(dp(16), dp(9), dp(16), dp(9))
                isFocusable = true
                setTextColor(-1)
                fun fill(active: Boolean) = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(if (active) -1 else 0x10FFFFFF)
                }
                background = fill(false)
                setOnFocusChangeListener { _, focused ->
                    setTextColor(if (focused) 0xFF0C1117.toInt() else -1)
                    background = fill(focused)
                }
                setOnClickListener {
                    dialog.dismiss()
                    action()
                }
            }
            body.addView(button, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }
        val scroll = ScrollView(activity).apply {
            addView(body)
            isFocusable = description != null
            if (description != null) descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        }
        menu = dialog
        val timer = countdown?.let { playNext ->
            object : CountDownTimer(5000, 1000) {
                override fun onTick(remaining: Long) {
                    (body.getChildAt(0) as TextView).text = "${(remaining + 999) / 1000} 秒后播放 · $title"
                }

                override fun onFinish() {
                    if (!visible || !dialog.isShowing || menu !== dialog) return
                    dialog.dismiss()
                    playNext()
                }
            }
        }
        dialog.setOnDismissListener {
            timer?.cancel()
            onDismiss?.invoke()
            if (menu === dialog) menu = null
        }
        dialog.setOnCancelListener { back?.invoke() }
        dialog.setContentView(scroll)
        dialog.show()
        timer?.start()
        val width = minOf(dp(if (description == null) 420 else 580), metrics.widthPixels - dp(64))
        if (side) {
            val panelWidth = (metrics.widthPixels * if (description == null) 0.39f else 0.5f).toInt()
            dialog.window?.apply {
                setGravity(Gravity.END)
                setDimAmount(0.24f)
                setLayout(panelWidth, -1)
            }
            if (!reduceEffects) {
                scroll.translationX = panelWidth.toFloat()
                scroll.animate().translationX(0f).setDuration(220).start()
            }
        } else dialog.window?.setLayout(width, -2)
        when {
            input != null -> input.requestFocus()
            description != null -> {
                scroll.requestFocus()
                scroll.post {
                    if (dialog.isShowing && body.height <= scroll.height && options.isNotEmpty()) {
                        body.getChildAt(body.childCount - options.size).requestFocus()
                    }
                }
            }
            else -> {
                val selected = focusIndex?.coerceIn(options.indices)
                    ?: options.indexOfFirst { it.first.startsWith("✓  ") }.coerceAtLeast(0)
                body.getChildAt(selected + 1).requestFocus()
            }
        }
    }

    fun chooseResource() = submit("正在读取资源…", { resourceCards() }) { cards ->
        val options = cards.map { card ->
            (if (card.active) "✓  ${card.title}" else card.title) to { selectResource(card.id) }
        } + listOf("管理资源" to ::manageAccounts)
        choices("切换资源", options)
    }

    fun resourceCards(): List<ResourceCard> = accounts.cards().map { card ->
        val host = runCatching { java.net.URI(card.address).host }.getOrNull().orEmpty()
        ResourceCard(card.id, card.serverName.ifBlank { host.ifBlank { card.label } },
            "${card.user} · ${if (card.jellyfin) "Jellyfin" else "Emby"}", card.address,
            card.jellyfin, card.active)
    }

    private fun selectResource(id: String) {
        if (resourceCards().none { it.id == id }) return
        activate(id)
    }

    fun selectResourceFromUi(id: String) = selectResource(id)

    fun manageAccounts() = submit("正在读取账号…", { accounts.list() }) { saved ->
        val options = mutableListOf<Pair<String, () -> Unit>>()
        for ((id, label) in saved) {
            val active = library?.server?.account?.deviceId == id
            options.add((if (active) "✓  $label" else label) to { selectAccount(id, label) })
        }
        if (library != null) options.add("添加服务器或账号" to { switch(null) })
        options.add("查找局域网服务器" to ::findServers)
        options.add("手机扫码配置" to ::phoneSetup)
        options.add(lanHttpOption())
        options.add("批量导入账号" to ::importAccounts)
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            options.add("从原版加密备份添加账号" to { pickBackup(IMPORT_ACCOUNTS) })
        }
        choices("管理服务器与账号", options)
    }

    fun chooseAccount() = chooseResource()

    fun phoneSetup() {
        if (!lanHttpEnabled) return information("手机扫码配置", "请先在账号列表开启局域网 HTTP")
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
        panel("手机扫码配置 · 2 分钟有效", listOf("取消" to {}),
            description = "手机与电视需在同一可信局域网。扫码后通过 HTTP 明文传输账号和密码。",
            qr = qr, onDismiss = {
                handler.removeCallbacks(expire)
                listener?.close()
            })
        dialog = menu!!
        handler.postDelayed(expire, PhoneSetup.TIMEOUT)
        kotlin.concurrent.thread(name = "CovePhoneSetup") {
            val result = runCatching {
                PhoneSetup(ip).use { setup ->
                    val bitmap = setup.code()
                    activity.runOnUiThread {
                        if (visible && dialog.isShowing && menu === dialog) {
                            listener = setup
                            qr.setImageBitmap(bitmap)
                        } else setup.close()
                    }
                    setup.receive()
                }
            }
            activity.runOnUiThread {
                if (!visible || !dialog.isShowing || menu !== dialog) return@runOnUiThread
                dialog.dismiss()
                val account = result.getOrNull()
                if (account == null) {
                    information("手机扫码配置", result.exceptionOrNull()?.let(::failureMessage) ?: "二维码已过期")
                } else {
                    panel("确认添加账号", listOf("取消" to {}, "确认登录" to {
                        login(account.address, account.name, account.password)
                    }), description = "服务器  ${account.address}\n用户名  ${account.name}")
                }
            }
        }
    }

    private fun lanHttpOption(): Pair<String, () -> Unit> {
        val label = if (lanHttpEnabled) "局域网 HTTP · 开" else "局域网 HTTP · 关"
        return label to {
            val enable = !lanHttpEnabled
            val message = if (enable) "仅限可信局域网 IP，HTTP 明文传输账号和密码。"
                else "将暂停 HTTP 下载并断开当前 HTTP 连接，已保存账号会保留。"
            panel("局域网 HTTP", listOf("取消" to {}, (if (enable) "开启" else "关闭") to {
                network.edit().putBoolean("lanHttp", enable).apply()
                lanHttpEnabled = enable
                if (!enable) {
                    offline.pauseHttp()
                    if (library?.server?.origin?.cleartext == true) switch(null)
                }
                val current = library
                if (current != null && current.query.settings) browse(current.query, replace = true)
                else manageAccounts()
            }), description = message)
        }
    }

    private fun findServers() {
        submit("正在查找 Emby 和 Jellyfin…", ::discoverServers, recover = { information("发现失败", it) }) { servers ->
            if (servers.isEmpty()) return@submit choices("局域网内没有服务器应答", listOf(
                "重新查找" to ::findServers, "手动添加" to { switch(null) }))
            choices("选择服务器 · 请核对地址", servers.entries.sortedBy { it.value }.map { (address, name) ->
                "$name · $address" to {
                    val input = EditText(activity).apply {
                        setSingleLine()
                        setText(address)
                    }
                    panel("确认服务器地址和端口", listOf("下一步" to {
                        val base = input.text.toString().trim().trimEnd('/')
                        val error = try {
                            com.coveplayer.core.HttpsOrigin(base) { lanHttpEnabled }
                            null
                        } catch (error: Exception) {
                            failureMessage(error)
                        }
                        if (error != null) {
                            information("服务器地址", error)
                        } else {
                            inputText("$base · 用户名") { user ->
                                promptValue("$base · $user 的密码", secret = true, trim = false) { password ->
                                    login(base, user, password)
                                }
                            }
                        }
                    }), input = input)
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

    private fun routes(current: Library) {
        val account = current.server.account
        submit("正在读取线路…", { accounts.list(account) }) { saved ->
            val options = saved.map { (id, label) ->
                if (id == account.deviceId) "✓  $label" to { selectAccount(id, label) }
                else label to { activate(id) }
            }
            choices("切换线路 · ${account.name}", options + listOf(
                "测速并选择线路" to { measureRoutes(saved) },
                "登录另一条线路" to { switch(null) }, "全部服务器与账号" to ::manageAccounts))
        }
    }

    private class RouteResult(val id: String, val label: String, val millis: Long?, val failure: String?)

    private fun measureRoutes(saved: Map<String, String>) {
        submit("正在测量线路响应时间…", {
            val workers = Executors.newFixedThreadPool(4)
            try {
                saved.map { (id, label) ->
                    val route = runCatching { accounts.get(id).server() }
                    workers.submit<RouteResult> {
                        try {
                            val server = route.getOrThrow()
                            val start = SystemClock.elapsedRealtime()
                            server.verifyRoute()
                            RouteResult(id, label, SystemClock.elapsedRealtime() - start, null)
                        } catch (error: Exception) {
                            RouteResult(id, label, null, failureMessage(error))
                        }
                    }
                }.map { it.get() }.sortedBy { it.millis ?: Long.MAX_VALUE }
            } finally {
                workers.shutdown()
            }
        }) { results ->
            val options = mutableListOf<Pair<String, () -> Unit>>()
            val fastest = results.firstOrNull { it.millis != null }
            if (fastest != null) options.add("自动选择最快线路 · ${fastest.millis} ms" to { activate(fastest.id) })
            for (result in results) {
                if (result.millis != null) options.add("${result.millis} ms   ${result.label}" to { activate(result.id) })
                else options.add("${result.label} · ${result.failure}" to { selectAccount(result.id, result.label) })
            }
            options.add("重新测速" to { measureRoutes(saved) })
            choices("线路响应时间", options)
        }
    }

    private fun editRoute(id: String) {
        submit("正在读取线路…", { accounts.get(id) }) { account ->
            val address = EditText(activity).apply {
                setSingleLine()
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
                setText(account.address)
            }
            panel("编辑线路地址", listOf("下一步" to {
                val target = address.text.toString().trim()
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
                submit("正在移除…", { accounts.remove(id) }) {
                    if (library?.server?.account?.deviceId == id) switch(null)
                    render(library, "已从本机移除")
                }
            }
        ))
    }

    private fun logout(server: Server) {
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

    fun openFolder(id: String, name: String) {
        if (id.isBlank()) return browse(Query(name))
        val record = JSONObject(prefs.getString("folder-$id", "{}")!!)
        fun optional(key: String) = record.optString(key).ifBlank { null }
        val query = Query(name, folder = id, type = record.optString("type", "Movie,Series"),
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
        if (busy || cancelLoading()) return
        if (history.isNotEmpty()) browse(history.last().query, back = true)
        else activity.finish()
    }

    private fun person(person: Person) {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (person.id.isNotBlank()) options.add("查看作品" to { browse(Query(person.name, person = person.id)) })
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
            setDropDownBackgroundDrawable(android.graphics.drawable.ColorDrawable(0xFF17212C.toInt()))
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
                        input.setAdapter(ArrayAdapter(activity, android.R.layout.simple_dropdown_item_1line, names))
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
                prefs.edit().remove(historyKey).apply()
                search()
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
        val records = offline.list()
        if (records.isEmpty()) return information("离线视频", "在电影或单集详情中选择下载原片")
        panel("下载管理 · ${records.size} 项", records.mapIndexed { index, record ->
            "${record.title} · ${record.status}" to {
                val actions = mutableListOf<Pair<String, () -> Unit>>()
                val active = offline.active(record)
                if (active != null) actions.add("暂停下载" to { active.cancel() })
                else {
                    val entry = record.entry()
                    if (record.file.isFile) {
                        actions.add("播放" to { playLocal(entry) { downloads(index) } })
                        actions.add("加入队列" to { local.save("queue", local.list("queue") + entry) })
                    } else {
                        val server = library?.server
                        if (server != null && server.account.deviceId == record.owner.substringBefore('/')) {
                            actions.add("继续下载 · 不支持续传时从头开始" to {
                                submit("正在重新获取原片…", {
                                    offline.start(server, server.details(record.owner.substringAfter('/')))
                                }, recover = { information("继续下载", it) }) { downloads() }
                            })
                        } else actions.add("切换到下载账号" to ::chooseAccount)
                    }
                    actions.add("移除下载" to {
                        choices("删除本机下载文件及记录？", listOf("取消" to {}, "删除" to {
                            submit("正在移除下载…", {
                                offline.remove(record)
                                for (key in listOf("queue", "history")) local.save(key, local.list(key).filter { it.key != entry.key })
                                local.prefs.edit().remove("position-${entry.key}").apply()
                            }, recover = { information("移除失败", it) }) { downloads() }
                        }))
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

    private fun addRemote(protocol: String, previous: LocalMedia.Entry? = null) {
        val smb = protocol == "SMB"
        val input = EditText(activity).apply {
            setSingleLine()
            hint = if (smb) "smb://192.168.1.10/Movies/" else "https://服务器/目录/"
            setText(previous?.uri?.toString().orEmpty())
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

    fun localMedia() {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add("打开视频" to { pickVideo(false) })
        options.add("下载管理" to { downloads() })
        options.add("添加 SMB" to { addRemote("SMB") })
        options.add("添加 WebDAV" to { addRemote("WebDAV") })
        if (android.os.Build.VERSION.SDK_INT >= 21) options.add("添加目录" to { pickVideo(true) })
        options.add("播放队列" to { localQueue { playLocal(it, true) } })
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
        for (entry in entries.drop(offset).take(30)) {
            val index = options.size
            val restore = { page(offset, index) }
            if (entry.folder) options.add("目录    ${entry.name}" to { openDirectory(entry, restore) })
            else options.add(entry.name to {
                val position = local.position(entry)
                val actions = mutableListOf<Pair<String, () -> Unit>>()
                if (position > 0) actions.add("继续播放 · %d:%02d".format(position / 60000, position / 1000 % 60) to {
                    playLocal(entry, restore = restore)
                })
                actions.add("从头播放" to { playLocal(entry, at = 0, restore = restore) })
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
            val videos = entries.filterNot { it.folder }
            if (videos.isNotEmpty()) options.add("本目录视频加入队列" to {
                local.save("queue", local.list("queue") + videos)
                localQueue { playLocal(it, true) }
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

    private fun localQueue(start: (LocalMedia.Entry) -> Unit) {
        val entries = local.list("queue")
        if (entries.isEmpty()) return information("本地播放队列", "从最近播放或目录加入视频")
        choices("本地播放队列", entries.map { entry -> entry.name to {
            choices(entry.name, listOf("从这里播放" to { start(entry) }, "移到队首" to {
                local.save("queue", listOf(entry) + entries)
                localQueue(start)
            }, "从队列移除" to {
                local.save("queue", entries - entry)
                localQueue(start)
            }))
        } })
    }

    private fun playLocal(entry: LocalMedia.Entry, queued: Boolean = false, at: Long = local.position(entry),
                          restore: (() -> Unit)? = null) {
        if (!visible) return
        local.save("history", (listOf(entry) + local.list("history")).take(100))
        submit("正在打开视频…", { local.stream(entry, at) }, recover = { information(entry.name, it) }) { (stream, smb) ->
            if (visible) startLocal(entry, queued, stream, smb, restore)
        }
    }

    private fun startLocal(entry: LocalMedia.Entry, queued: Boolean, stream: com.coveplayer.core.Stream,
                           smb: SmbMedia?, restore: (() -> Unit)?) {
        player = activity.showPlayer(null, stream, local.video(entry, stream.positionMs), local.prefs,
            ::choices, ::information, ::pickSubtitle, ::prompt, smb = smb, settings = prefs, onClose = { ended, error, position ->
                player = null
                menu?.dismiss()
                if (visible && error != null) choices(error, listOf("重试" to { playLocal(entry, queued, position, restore) },
                    "重新选择文件" to { pickVideo(false) }))
                else if (visible && ended && queued) {
                    val entries = local.list("queue")
                    val index = entries.indexOfFirst { it.key == entry.key }
                    if (index >= 0) entries.getOrNull(index + 1)?.let { next ->
                        val play = { playLocal(next, true) }
                        panel(next.name, listOf("立即播放" to play, "取消连播" to {}), countdown = play)
                    }
                } else if (visible) restore?.invoke()
            }) { name, tracks, change ->
                if (name == "队列") localQueue { next -> change { playLocal(next, true, restore = restore) } }
                else if (tracks.isEmpty()) information(name, "没有可用的$name")
                else choices(name, tracks)
            }
    }

    internal fun homeShortcuts(current: Library) = choices("更多", actions(current))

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

    fun navigation(): List<Pair<String, () -> Unit>> = listOf(
        "首页" to {
            val current = library
            rememberFolder()
            if (current != null) readMedia("正在刷新…", { current.load(home(current.server.account.deviceId)) }, ::switch)
        },
        "资源库" to ::openResources,
        "收藏" to { browse(Query("我的收藏", favorites = true)) },
        "搜索" to ::search,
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
            choices("清空播放队列？", listOf("取消" to {}, "清空" to {
                queue.clear()
                saveQueue(current)
            }))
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
        val export = code == EXPORT_PREFERENCES || code == EXPORT_WITH_MEDIA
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
        choices("选择账号并重新登录", servers.map { entry ->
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
                        actions.add("从备份进度 $time 播放" to { play(current, item, position = position) })
                    }
                    choices(item.title, actions)
                }
            })
        }
        if (end < records.length()) options.add("下一页" to { coveHistory(current, records, end) })
        options.add("清除本机原版观看记录" to {
            choices("清除已导入的 ${records.length()} 条记录？", listOf("取消" to {}, "清除" to {
                prefs.edit().remove("coveHistory").apply()
                browse(current.query, replace = true)
            }))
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
                                schedule(show.title, entries) { browse(Query(show.title, search = show.title, type = "Series")) }
                            }
                        }
                    })
                }
            })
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
        val stored = prefs.getString("tmdbToken", null) ?: return configureTmdb { queryTmdb(action, success) }
        val encrypted = prefs.getBoolean("tmdbEncrypted", false)
        submit("正在查询 TMDB…", {
            val token = if (encrypted) TokenKey.decrypt("tmdb", stored) else stored
            action(token)
        }, recover = { information("TMDB", it) }, success = success)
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
            if (id != prefs.getString("traktClientId", null)) edit.remove("traktAccount").remove("traktEncrypted")
            edit.putString("traktClientId", id).apply()
            calendar(trakt = true)
        }
    }

    private fun connectTrakt(clientId: String, offset: Int) {
        val account = TraktAccount(prefs, clientId)
        prompt("输入自己的 Trakt Client Secret", true) { secret ->
            if (secret.isBlank()) return@prompt information("Trakt", "Client Secret 不能为空")
            submit("正在申请设备码…", account::begin, recover = { information("Trakt", it) }) { activation ->
                fun showCode(message: String) {
                    if (!visible) return
                    panel("Trakt · $message", listOf("已授权，检查连接" to {
                        submit("正在确认授权…", { account.confirm(activation, secret) },
                            recover = { information("Trakt", it) }) { connected ->
                            if (connected) calendar(offset, trakt = true, mine = true)
                            else showCode("尚未收到授权，请稍后再检查")
                        }
                    }, "取消" to {}), description = "请在手机打开 ${activation.url}，输入 ${activation.userCode}")
                }
                showCode("连接个人日历")
            }
        }
    }

    private fun calendar(offset: Int = 0, trakt: Boolean = false, mine: Boolean = false) {
        val clientId = if (trakt) prefs.getString("traktClientId", null) ?: return configureTrakt() else null
        val day = java.util.Calendar.getInstance()
        day.add(java.util.Calendar.DAY_OF_YEAR, offset - 3)
        val format = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val options = (-3..3).map { delta ->
            val date = format.format(day.time)
            val weekday = java.text.SimpleDateFormat("EEEE", java.util.Locale.CHINA).format(day.time)
            day.add(java.util.Calendar.DAY_OF_YEAR, 1)
            val prefix = if (offset + delta == 0) "✓  今天  " else ""
            "$prefix$date   $weekday" to {
                if (clientId == null) {
                    browse(Query("播出日历 · $date", type = "Episode", airDate = date))
                } else {
                    val settings = prefs
                    submit("正在查询 Trakt…", {
                        val token = if (mine) TraktAccount(settings, clientId).accessToken() else null
                        BroadcastSchedule.trakt(date, clientId, token)
                    },
                        recover = { information("Trakt", it) }) { entries ->
                        schedule("Trakt · 选集搜索剧名", entries, startAtFirst = true, selectEpisode = ::traktEpisode)
                    }
                }
            }
        }.toMutableList()
        options.add("上一周" to { calendar(offset - 7, trakt, mine) })
        options.add("下一周" to { calendar(offset + 7, trakt, mine) })
        if (clientId != null) {
            if (prefs.contains("traktAccount")) {
                options.add((if (mine) "公共日历" else "我的日历") to { calendar(offset, true, !mine) })
                options.add("从本机移除 Trakt 授权" to {
                    prefs.edit().remove("traktAccount").remove("traktEncrypted").apply()
                    calendar(offset, true)
                })
            } else {
                options.add("连接我的日历" to { connectTrakt(clientId, offset) })
            }
            options.add("更换 Client ID" to ::configureTrakt)
            options.add("清除 Client ID" to {
                prefs.edit().remove("traktClientId").remove("traktAccount").remove("traktEncrypted").apply()
                calendar(offset)
            })
        } else {
            options.add("Bangumi · 本周节目" to ::bangumi)
            options.add("Trakt · 公共日历" to { calendar(offset, true) })
        }
        val title = when {
            mine -> "Trakt · 我的日历"
            trakt -> "Trakt · 公共日历"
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

    fun playDetail(current: Library, video: Video, source: String?) {
        if (video.id == current.item?.id) play(current, video, source)
        else episode(current, video.id)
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
        }) {
            browse(current.query, replace = true)
        }
    }

    fun showCredit(current: Library, credit: Person) {
        submit("正在查找人物…", { current.server.people(credit.name) }, recover = { error ->
            person(Person(credit.id, credit.name, bio = error))
        }) { results ->
            val matched = if (credit.id.isNotBlank()) results.find { it.id == credit.id }
                else results.singleOrNull { it.name.equals(credit.name, true) }
            person(matched ?: credit)
        }
    }

    fun detailExtras(current: Library, item: Video, source: String?): List<Pair<String, () -> Unit>> {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (item.series && item.tvdbId > 0) options.add("TVmaze · 分集播出日期" to { seriesSchedule(current, item) })
        if (item.series && item.tmdbId > 0) options.add("TMDB · 按季查看播出日期" to { tmdbSchedule(current, item) })
        if (!item.series) {
            if (item.positionMs > 0) options.add("从头播放" to { play(current, item, source, position = 0) })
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
                val title = if (current.server.account.jellyfin) "清零此影片的续播进度？" else "从继续观看中隐藏此影片？"
                choices(title, listOf("取消" to {}, "确定" to {
                    submit("正在更新继续观看…", {
                        current.server.hideFromResume(item)
                        current.cache.changed(item.copy(positionMs = 0))
                    }) {
                        if (history.isNotEmpty()) back() else browse(current.query, replace = true)
                    }
                }))
            })
        }
        return options
    }

    internal val homeRows get() = HomeRows(prefs)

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

    internal fun settings(current: Library): List<SettingsGroup> {
        fun reload() = browse(current.query, replace = true)
        fun toggle(label: String, key: String, default: Boolean = false): Pair<String, () -> Unit> {
            val enabled = prefs.getBoolean(key, default)
            return "$label · ${if (enabled) "开" else "关"}" to {
                prefs.edit().putBoolean(key, !enabled).apply()
                reload()
            }
        }
        val account = listOf("管理服务器与账号" to ::manageAccounts, "手机扫码配置" to ::phoneSetup,
            "切换线路" to { routes(current) }, "退出当前账号" to { logout(current.server) })
        val home = listOf("推荐来源 · ${home(current.server.account.deviceId).title}" to {
            choices("推荐来源", homeTypes.map { (type, label) ->
                label to {
                    prefs.edit().putString("homeType", type).apply()
                    reload()
                }
            })
        }, toggle("续播推荐", "homeResume", true), "栏目排序与显示" to { homeRows.edit(::choices) })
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
        playback.addAll(listOf("默认画质 · ${qualities[quality]}" to {
            pickQuality(quality) {
                prefs.edit().putInt("quality", it).apply()
                reload()
            }
        }, toggle("自动连播", "next", true)))
        val controls = PlayerSettings(prefs, ::choices, ::reload)
        playback.add(controls.seekStep())
        val backup = mutableListOf<Pair<String, () -> Unit>>("偏好备份与同步" to ::syncPreferences)
        prefs.getString("coveHistory", null)?.let { records ->
            backup.add("原版观看记录" to { coveHistory(current, JSONArray(records)) })
        }
        val calendar = "TMDB 播出日历" to {
            val settings = mutableListOf<Pair<String, () -> Unit>>()
            settings.add("设置读取访问令牌" to { configureTmdb { information("TMDB", "已保存") } })
            if (prefs.contains("tmdbToken")) settings.add("清除访问令牌" to {
                prefs.edit().remove("tmdbToken").remove("tmdbEncrypted").apply()
            })
            choices("日历数据来自 TMDB，未经 TMDB 认证或背书", settings)
        }
        val groups = mutableListOf("通用" to listOf(toggle("记录搜索历史", "rememberSearch", true), calendar),
            "服务器与账号" to account, "首页" to home, "播放" to playback)
        groups.add("片头片尾" to listOf(toggle("自动跳过片头", "skipIntro"), toggle("自动跳过片尾", "skipCredits")))
        groups.addAll(controls.groups())
        groups.add("网络存储" to listOf("本地视频与网络目录" to ::localMedia, "下载管理" to { downloads() }))
        groups.add("网络访问" to listOf(lanHttpOption(), "清除当前账号媒体缓存" to {
            submit("正在清除媒体缓存…", { current.cache.clear() }) { information("媒体缓存", "已清除当前账号的媒体列表和详情缓存") }
        }))
        groups.add("备份与同步" to backup)
        if (!activity.reducedMemory()) groups.add("外观" to listOf(toggle("简化动效", "reduceEffects")))
        val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
        groups.add("关于" to listOf("CovePlayer TV · ${info.versionName}" to {
            information("CovePlayer TV", "${info.versionName}    ·    Android ${android.os.Build.VERSION.RELEASE}\n" +
                "播放内核  ${kernels.joinToString(" / ")}\n${if (reduceEffects) "简化动效" else "完整动效"}")
        }))
        return groups
    }

    fun actions(current: Library): List<Pair<String, () -> Unit>> {
        val q = current.query
        val item = current.item
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (q.settings) return settings(current).flatMap { it.second }
        if (item != null) {
            if (!item.series) {
                val seconds = item.positionMs / 1000
                val label = if (seconds > 0) "续播 · %d:%02d".format(seconds / 60, seconds % 60) else "播放"
                options.add(label to { play(current, item) })
                if (item.sources.size > 1) options.add("选择版本" to {
                    choices(item.title, item.sources.map { source -> source.name to { play(current, item, source.id) } })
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
            options.add("观看记录" to {
                browse(Query("观看记录", type = "Movie,Episode", sort = "DatePlayed", filter = "IsPlayed"))
            })
            options.add("最近添加" to { browse(Query()) })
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
                    val title = if (q.folder == null && q.search == null && q.person == null && !q.favorites) label else q.title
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

    private fun episode(current: Library, id: String, queued: Boolean = false) {
        readMedia("正在读取媒体…", { atStage("读取媒体详情") { current.cache.Read().details(id) } }) { next ->
            if (!visible) return@readMedia
            if (current.item?.series == true || current.query.seriesId != null || current.query.home) history.add(current.place())
            show(Library(current.server, current.images, Query(next.title, detail = id),
                com.coveplayer.core.Page(emptyList(), false), next, cache = current.cache))
            play(library!!, next, queued = queued)
        }
    }

    private fun play(current: Library, item: Video, source: String? = null,
                     position: Long = item.positionMs, mode: Int = quality,
                     audio: Int? = null, subtitle: Int? = null, queued: Boolean = false) {
        val server = current.server
        val series = item.seriesId
        val transcode = mode != 0 || audio != null || (subtitle != null && subtitle >= 0)
        fun recover(message: String, at: Long, failedSource: String?) {
            val options = mutableListOf<Pair<String, () -> Unit>>()
            options.add("重试" to { play(current, item, failedSource, at, mode, audio, subtitle, queued) })
            if (!transcode) options.add("改用转码" to { play(current, item, failedSource, at, 1, queued = queued) })
            else options.add("自动画质与默认轨道" to { play(current, item, failedSource, at, 0, queued = queued) })
            for (version in item.sources) {
                if (version.id != failedSource) options.add("切换版本 · ${version.name}" to {
                    play(current, item, version.id, at, 0, queued = queued)
                })
            }
            if (queued) options.add("播放队列" to { queueMenu(current) { id -> episode(current, id, true) } })
            options.add("切换账号" to ::chooseAccount)
            choices(message, options)
        }

        fun offerNext(id: String?, title: String?) {
            val cancel = { browse(current.query, replace = true) }
            if (id == null || title == null) {
                cancel()
                return
            }
            val playNext = { episode(current, id, queued) }
            panel(title, listOf("立即播放" to playNext, "取消连播" to cancel), countdown = playNext)
            menu?.setOnCancelListener { cancel() }
        }
        submit("正在准备播放…", {
            atStage("获取播放地址") {
                server.playback(item.copy(positionMs = position), transcode, audioCodecs(), baselineOnly(),
                    source, audio, subtitle, listOf(6000000, 6000000, 3000000, 1000000)[mode], videoCodecs)
            }
        }, recover = { recover(it, position, source) }) { stream ->
            if (!visible) return@submit
            val version = item.sources.find { it.id == stream.sourceId }
            player = activity.showPlayer(server, stream, item, prefs, ::choices, ::information,
                ::pickSubtitle, ::prompt, stopped = { updated ->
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
                menu?.dismiss()
                if (visible) {
                    when {
                        error != null -> recover(error, at, stream.sourceId)
                        ended && autoNext && queued -> {
                            val index = queue.keys.indexOf(item.id)
                            val next = if (index >= 0) queue.entries.elementAtOrNull(index + 1) else null
                            offerNext(next?.key, next?.value)
                        }
                        ended && autoNext && series != null -> {
                            submit("正在查找下一集…", {
                                server.adjacentEpisode(series, item.id, true)
                            }) { next ->
                                if (visible) offerNext(next?.id, next?.title)
                            }
                        }
                        else -> if (current.item?.id == item.id) {
                            val updated = item.copy(positionMs = if (ended) 0 else at, played = ended || item.played)
                            val next = Library(server, current.images, current.query, current.page, updated, current.resume, current.cache)
                            next.restore(current.place())
                            show(next)
                        }
                    }
                }
            }) { panel, tracks, change ->
                fun restart(selected: String = stream.sourceId, sound: Int? = audio,
                            text: Int? = subtitle, level: Int = mode) {
                    change { at -> play(current, item, selected, at, level, sound, text, queued) }
                }
                when (panel) {
                    "队列" -> queueMenu(current) { id -> change { episode(current, id, true) } }
                    "画质" -> pickQuality(mode) { restart(level = it) }
                    "版本" -> choices("媒体版本", item.sources.map { v ->
                        (if (v.id == stream.sourceId) "✓  ${v.name}" else v.name) to { restart(v.id, null, null) }
                    })
                    "音轨" -> choices("音轨", tracks + listOf("服务器默认" to {
                        prefs.edit().remove("audio").apply()
                        restart(sound = null)
                    }) +
                        version?.audio.orEmpty().map { track -> "服务器 · ${track.label}" to { restart(sound = track.index) } })
                    "字幕" -> choices("字幕", tracks + listOf("关闭服务器字幕" to {
                        prefs.edit().remove("text").putBoolean("disabled", true).apply()
                        restart(text = -1)
                    },
                        "服务器默认" to {
                            prefs.edit().remove("text").remove("disabled").apply()
                            restart(text = null)
                        }) + version?.subtitles.orEmpty().map { track ->
                        "服务器 · ${track.label}" to { restart(text = track.index) }
                    })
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
                                if (start == null) server.episodePage(series, item)
                                else start to server.browse(Query(seriesId = series, offset = start), limit = 50)
                            }) { (offset, page) ->
                                if (player !== playing || playing?.isShowing != true) return@submit
                                val options = page.videos.map { video ->
                                    val label = if (video.id == item.id) "✓  ${video.title}" else video.title
                                    label to { change { episode(current, video.id) } }
                                }.toMutableList()
                                if (page.total > 50) {
                                    options.add(0, "选择区间" to {
                                        val ranges = (0 until page.total step 50).map { startIndex ->
                                            val end = minOf(startIndex + 50, page.total)
                                            "${startIndex + 1} – $end" to { listEpisodes(startIndex) }
                                        }
                                        panel("选择区间", ranges, focusIndex = offset / 50)
                                    })
                                }
                                if (offset > 0) options.add("上一页" to { listEpisodes((offset - 50).coerceAtLeast(0)) })
                                if (page.hasMore) options.add("下一页" to { listEpisodes(offset + page.videos.size) })
                                val title = "选集 · ${offset + 1}–${offset + page.videos.size} / ${page.total}"
                                val selected = page.videos.indexOfFirst { it.id == item.id }.coerceAtLeast(0)
                                if (page.total > 50) panel(title, options, focusIndex = selected + 1)
                                else choices(title, options)
                            }
                        }
                        listEpisodes()
                    }
                }
            }
        }
    }
}
