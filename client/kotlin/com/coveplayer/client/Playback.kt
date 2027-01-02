package com.coveplayer.client

import android.app.Activity
import android.app.Dialog
import android.media.MediaCodecList
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import android.widget.Toast
import com.coveplayer.core.Video
import com.coveplayer.core.Event
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.datasource.ResolvingDataSource
import com.coveplayer.core.Server
import com.coveplayer.core.ServerError
import com.coveplayer.core.Stream
import java.io.IOException

// 使用 API 17 可用的常规解码器列表，排除编码器和仅支持安全播放的解码器。
@Suppress("DEPRECATION")
internal val videoCodecs by lazy {
    val names = mapOf("video/avc" to "h264", "video/hevc" to "hevc",
        "video/dolby-vision" to "dolby-vision", "video/x-vnd.on2.vp9" to "vp9", "video/av01" to "av1")
    val codecs = mutableSetOf<String>()
    for (index in 0 until MediaCodecList.getCodecCount()) {
        val codec = MediaCodecList.getCodecInfoAt(index)
        if (codec.isEncoder || codec.name.endsWith(".secure", true)) continue
        codec.supportedTypes.mapNotNullTo(codecs) { names[it.lowercase()] }
    }
    codecs.toSet()
}

internal fun playbackKernel(prefs: android.content.SharedPreferences, id: String, explicit: String? = null): String {
    if (kernels.size == 1) return EXO
    val remembered = if (prefs.getBoolean("rememberKernel", false)) prefs.getString("kernel-$id", null) else null
    val selected = explicit ?: remembered ?: prefs.getString("kernel", AUTO)
    val requested = kernels.firstOrNull { it == selected } ?: EXO
    fun cooling(name: String) = prefs.getLong("kernel-cooldown-v2-kernel-$id-$name", 0L) > System.currentTimeMillis()
    return if (explicit == null && prefs.getBoolean("kernelFallback", true) && cooling(requested))
        kernels.firstOrNull { !cooling(it) } ?: requested else requested
}

internal fun declaredVideoCodecs(native: Boolean) = if (native)
    setOf("h264", "hevc", "av1", "vp9", "vp8", "mpeg4", "mpeg2video", "dolby-vision") else videoCodecs

internal data class RemotePlaybackState(val title: String, val position: Long, val duration: Long,
                                       val state: String, val seekable: Boolean)

internal class RemotePlayback(val state: () -> RemotePlaybackState, val play: () -> Unit,
                              val pause: () -> Unit, val seek: (Long) -> Unit, val stop: () -> Unit,
                              val choices: (String) -> List<Pair<String, () -> Unit>> = { emptyList() },
                              val episode: (Boolean) -> Boolean = { false },
                              val subtitle: (String, ByteArray) -> Unit = { _, _ -> },
                              val refreshSubtitleStyle: () -> Unit = {},
                              val metadata: () -> org.json.JSONObject = { org.json.JSONObject() },
                              val speed: (Float) -> Unit = { error("speed") },
                              val disable: (String) -> Unit = { error("track") },
                              val danmaku: (Boolean) -> Unit = { error("danmaku") },
                              val refreshQueue: (List<String>) -> Unit = {}) {
    val id = java.util.UUID.randomUUID().toString()
}

internal class PlaybackHost(
    private val onAbort: () -> Unit = {},
    private val onDetach: (Dialog) -> Unit = {}
) {
    var external: MediaRelay? = null
    fun closeExternal() {
        external?.close()
        external = null
    }
    var pending: Dialog? = null
        private set
    var until = 0L
    var endOfEpisode = false
    private var onInterrupted: (() -> Unit)? = null
    private val sleepDuringTransition = Runnable { interrupt() }

    fun allowsNext(now: Long = android.os.SystemClock.elapsedRealtime()) =
        !endOfEpisode && (until == 0L || now < until)

    fun shouldHoldNext(automatic: Boolean) = automatic || until > 0L

    fun expirePending(): Boolean {
        if (pending == null || until == 0L || android.os.SystemClock.elapsedRealtime() < until) return false
        interrupt()
        return true
    }

    private fun interrupt() {
        if (pending == null) return
        val restore = onInterrupted
        cancel()
        restore?.invoke()
    }

    private fun detachPending(): Dialog? {
        val previous = pending
        previous?.window?.decorView?.removeCallbacks(sleepDuringTransition)
        onInterrupted = null
        pending = null
        return previous
    }

    fun take(activity: Activity): Dialog {
        val previous = detachPending()
        previous?.setOnCancelListener(null)
        previous?.setOnKeyListener(null)
        return previous?.takeIf { it.isShowing } ?: Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
    }
    fun hold(dialog: Dialog, restore: (() -> Unit)?) {
        pending = dialog
        onInterrupted = restore
        // 释放内核、等待倒计时和打开下一项期间沿用原截止时间。
        if (until > 0L) {
            val delay = (until - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            dialog.window?.decorView?.postDelayed(sleepDuringTransition, delay)
        }
        dialog.setOnDismissListener(null)
        dialog.setCancelable(true)
        dialog.setOnCancelListener { if (pending === dialog) interrupt() }
        dialog.setOnKeyListener { _, key, event ->
            if (key != android.view.KeyEvent.KEYCODE_BACK) false else {
                if (event.action == android.view.KeyEvent.ACTION_UP && !event.isCanceled && pending === dialog) interrupt()
                true
            }
        }
        val cover = FrameLayout(dialog.context).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        val size = TvDesign.virtualDp(dialog.context, 40)
        cover.addView(TvLoadingSpinner(dialog.context), FrameLayout.LayoutParams(size, size, android.view.Gravity.CENTER))
        dialog.addContentView(cover, android.view.ViewGroup.LayoutParams(-1, -1))
    }
    fun releaseWindow(dialog: Dialog) { onDetach(dialog) }
    fun cancel() {
        val held = detachPending()
        if (held != null) {
            onDetach(held)
            held.dismiss()
            onAbort()
        }
        until = 0L
        endOfEpisode = false
    }
    fun abortPending() { if (pending != null) cancel() }
}

internal fun Activity.showPlayer(
    server: Server?, stream: Stream, video: Video,
    prefs: android.content.SharedPreferences,
    choices: (String, List<Pair<String, () -> Unit>>) -> Unit,
    information: (String, String) -> Unit,
    pickSubtitle: ((android.net.Uri?) -> Unit) -> Unit,
    prompt: (String, Boolean, (String) -> Unit) -> Unit,
    onClose: (Boolean, PlaybackFailure?, Long) -> Unit,
    stopped: ((Video) -> Unit)? = null,
    queueKeys: List<String> = emptyList(),
    neighbors: (((Boolean, Boolean) -> Unit) -> java.util.concurrent.Future<*>?)? = null,
    smb: SmbMedia? = null,
    settings: android.content.SharedPreferences = prefs,
    registerXml: ((((List<Pair<String, () -> java.io.InputStream>>) -> Unit)) -> Unit)? = null,
    sidecarSubtitles: () -> List<Pair<String, () -> java.io.InputStream>> = { emptyList() },
    remoteOrigin: com.coveplayer.core.HttpsOrigin? = null,
    remoteControl: (RemotePlayback?) -> Unit = {},
    host: PlaybackHost = PlaybackHost(),
    hasNextCandidate: Boolean = false,
    onTransitionCancelled: (() -> Unit)? = null,
    ownsDialog: (Dialog) -> Boolean = { true },
    remoteVersion: ((String, Long) -> Unit)? = null,
    remoteServerTrack: ((Int, Int, Long) -> Unit)? = null,
    remoteEpisode: ((Boolean, ((Long) -> Unit) -> Unit) -> Boolean)? = null,
    castAction: ((Long) -> Unit)? = null,
    bluRay: BluRayTitle? = null,
    changeAngle: ((Int, Long) -> Unit)? = null,
    discTitles: Boolean = false,
    primarySubtitle: Int? = null, secondarySubtitle: Int? = null,
    onStarted: (() -> Unit)? = null,
    explicitKernel: String? = null,
    prepareNext: (() -> java.util.concurrent.Future<*>)? = null,
    panel: (String, List<Pair<String, () -> Unit>>, ((Long) -> Unit) -> Unit) -> Unit
): Dialog {
    val origin = server?.origin ?: remoteOrigin ?: if (stream.method == "WebDAV" && bluRay?.dataSource == null) {
        com.coveplayer.core.HttpsOrigin(stream.url)
    } else null
    val baseUpstream = bluRay?.dataSource ?: when {
        smb != null -> androidx.media3.datasource.DataSource.Factory { smb.Source() }
        stream.method == "WebDAV" -> requireNotNull(origin).httpRangeSource(stream.headers)
        origin != null -> origin.mediaDataSource(stream.headers, stream)
        else -> androidx.media3.datasource.DefaultDataSource.Factory(this)
    }
    // SMB/WebDAV 的随机读取属于当前播放会话，退出时统一释放底层响应，避免跳播后旧请求继续占用线路。
    val sourceLease = if (smb != null || stream.method in setOf("SMB", "WebDAV")) SourceLease() else null
    val reduced = reducedMemory()
    val readAhead = if (reduced) 32 * 1024 else 256 * 1024
    val upstream = sourceLease?.wrap(baseUpstream,
        readAheadBytes = if (stream.method == "WebDAV" && bluRay == null) readAhead else 0) ?: baseUpstream
    val prefetchEnabled = settings.getBoolean("prefetch", !reduced)
    val readNextCache = !reduced && !privatePlayback && settings.getInt("nextMiB", 32) > 0
    val prefetch = if (bluRay == null) PlaybackPrefetch.open(this, upstream, server, stream,
        prefetchEnabled || readNextCache, settings.getInt("rangeMiB", 0)) else null
    val startup = prefetch.takeIf { prefetchEnabled }
    val cachedUpstream = prefetch?.data ?: upstream
    // 外挂音轨由服务器在 PlaybackInfo 中返回，合并播放时也必须通过同一鉴权数据源。
    // 将这些精确地址加入允许集合，避免 CDN 或独立音轨域名被媒体请求保护误拦截。
    val localUris = (bluRay?.segments?.map { it.uri.toString() } ?: listOf(stream.url))
        .toMutableSet().apply { addAll(stream.externalAudios.map { it.url }) }
    val data = ResolvingDataSource.Factory(cachedUpstream) { spec ->
        // 不把令牌放在 DataSpec 中，避免 Media3 在跳转时复用原请求头。
        if (server == null && remoteOrigin == null && spec.uri.toString() !in localUris) throw IOException("仅允许读取所选文件")
        if (remoteOrigin != null && !remoteOrigin.allowsResource(spec.uri.toString())) throw IOException("投屏媒体请求地址不受允许")
        if (server != null && spec.uri.toString() !in localUris && !server.origin.allowsMedia(spec.uri.toString())) {
            throw IOException("媒体地址格式无效")
        }
        spec
    }
    val dialog = host.take(this)
    dialog.setCancelable(true)
    val player = KernelSession(dialog.context, stream, data, prefs, settings, "kernel-${video.id}", dialog.window, bluRay)
    val mediaSession = if (android.os.Build.VERSION.SDK_INT >= 21) {
        android.media.session.MediaSession(dialog.context, "CovePlayer").apply {
            setCallback(object : android.media.session.MediaSession.Callback() {
                override fun onPlay() = player.play()
                override fun onPause() = player.pause()
                override fun onSeekTo(pos: Long) = player.seekTo(pos)
                override fun onFastForward() = player.seekTo(player.currentPosition + player.seekStep(true))
                override fun onRewind() = player.seekTo(player.currentPosition - player.seekStep(false))
            })
            setFlags(android.media.session.MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                android.media.session.MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            setMetadata(android.media.MediaMetadata.Builder()
                .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, video.title)
                .putString(android.media.MediaMetadata.METADATA_KEY_ALBUM, video.seriesName)
                .build())
            isActive = true
        }
    } else null
    fun updateMediaSession() {
        if (android.os.Build.VERSION.SDK_INT < 21) return
        val session = mediaSession ?: return
        val state = when {
            player.playbackState == Player.STATE_ENDED -> android.media.session.PlaybackState.STATE_STOPPED
            player.isPlaying -> android.media.session.PlaybackState.STATE_PLAYING
            player.playbackState == Player.STATE_BUFFERING -> android.media.session.PlaybackState.STATE_BUFFERING
            else -> android.media.session.PlaybackState.STATE_PAUSED
        }
        session.setPlaybackState(android.media.session.PlaybackState.Builder()
            .setActions(android.media.session.PlaybackState.ACTION_PLAY or
                android.media.session.PlaybackState.ACTION_PAUSE or
                android.media.session.PlaybackState.ACTION_SEEK_TO or
                android.media.session.PlaybackState.ACTION_FAST_FORWARD or
                android.media.session.PlaybackState.ACTION_REWIND)
            .setState(state, player.currentPosition, player.speed)
            .build())
    }
    val view = player.surface
    val handler = Handler(Looper.getMainLooper())
    var started = false
    var nextPrefetch: java.util.concurrent.Future<*>? = null
    var failure: PlaybackFailure? = null
    var locallyCompleted = false
    val progress = PlaybackProgress()
    var released = false
    var warned = false
    var storageWarned = false
    val app = applicationContext
    val threshold = settings.getString("completion", null)?.removeSuffix("%")?.toIntOrNull()
    fun sampleProgress() = progress.sample(player.currentPosition, android.os.SystemClock.elapsedRealtime(), player.speed)
    val simklWork by lazy { video.seriesId?.let { server?.details(it) } ?: video }
    var simklAction = ""
    fun report(event: Event) {
        if (privatePlayback) return
        val position = player.currentPosition
        val duration = video.durationMs.takeIf { stream.strm && it > 0 }
            ?: player.duration.takeIf { it > 0 } ?: video.durationMs
        val stop = if (event == Event.STOP) progress.stop(position, duration, threshold,
            player.isCurrentMediaItemSeekable, failure != null) else null
        val completed = stop?.completed == true
        val syncCompleted = stop?.syncCompleted == true
        val stopAction = stop?.action ?: "pause"
        if (stop != null) locallyCompleted = completed
        val reportedPosition = stop?.position ?: position
        if (server == null) {
            if (stream.method != "DLNA") prefs.edit().putLong("position-${video.id}", if (completed) 0L else reportedPosition).apply()
            return
        }
        if (syncCompleted && video.seriesId != null && video.seasonNumber > 0 && video.episodeNumber > 0 && prefs.contains("bgmAccess")) {
            val subject = prefs.getInt("bgmSeason-${video.seriesId}-${video.seasonNumber}", 0)
            if (subject > 0) BangumiSync.queue.execute {
                if (privatePlayback) return@execute
                try {
                    BangumiSync.mark(prefs, server.account.deviceId, subject, video.episodeNumber)
                } catch (error: Exception) {
                    handler.post { Toast.makeText(app, "Bangumi 同步失败 · ${failureMessage(error)}", Toast.LENGTH_LONG).show() }
                }
            }
        }
        val paused = !player.playWhenReady
        if (MediaServices.configured(prefs, "SIMKL") && duration > 0) {
            val action = if (event == Event.STOP) stopAction else if (paused) "pause" else "start"
            if (event == Event.STOP || action != simklAction) {
                simklAction = action
                MediaServices.sync.execute {
                    if (privatePlayback) return@execute
                    try {
                        val auth = MediaServices.credentials(prefs, "SIMKL")
                        MediaServices.report(auth, simklWork, video, action, reportedPosition * 100.0 / duration)
                    } catch (error: Exception) {
                        handler.post { Toast.makeText(app, "SIMKL 同步失败 · ${failureMessage(error)}", Toast.LENGTH_LONG).show() }
                    }
                }
            }
        }
        if (event == Event.STOP || paused && event == Event.PROGRESS) {
            TvSystemSync.playback(app, server.account,
                video.copy(positionMs = if (completed) 0 else reportedPosition, durationMs = duration))
        }
        requests.execute {
            if (privatePlayback) return@execute
            val database = PlaybackDatabase.get(app)
            fun storageFailure(error: Exception) {
                if (storageWarned) return
                storageWarned = true
                handler.post { Toast.makeText(app, "本机进度保存失败 · ${failureMessage(error)}", Toast.LENGTH_LONG).show() }
            }
            val saved = try {
                database.record(server.account, video, stream.sourceId, reportedPosition, duration, completed, paused)
            } catch (error: Exception) { storageFailure(error); null }
            try {
                server.report(stream, event, reportedPosition, paused)
                val trakt = TraktSync(app, prefs)
                if (syncCompleted) trakt.completed(video)
                else if (duration > 0) trakt.scrobble(video, reportedPosition, duration, when (event) {
                    Event.START -> "start"
                    Event.PROGRESS -> if (paused) "pause" else "start"
                    Event.STOP -> stopAction
                })
                if (saved != null) try { database.reported(server.account, stream.itemId, saved) }
                catch (error: Exception) { storageFailure(error) }
            } catch (e: Exception) {
                if (!warned || event == Event.STOP) {
                    warned = true
                    handler.post {
                        Toast.makeText(app, "进度同步失败 · ${failureMessage(e)}", Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                if (event == Event.STOP) stopped?.invoke(video.copy(
                    positionMs = if (completed) 0 else reportedPosition, played = completed || video.played))
            }
        }
    }
    val tick = object : Runnable {
        override fun run() {
            if (released || !player.isPlaying) return
            if (started) report(Event.PROGRESS)
            handler.postDelayed(this, 10000)
        }
    }
    val timeline = SubtitleTimeline(player, androidx.media3.ui.SubtitleView(dialog.context), choices,
        { title, accept -> prompt(title, false, accept) }, information)
    val second = SubtitleTimeline(player, androidx.media3.ui.SubtitleView(dialog.context), choices,
        { title, accept -> prompt(title, false, accept) }, information, secondary = true)
    val options = PlayerOptions(player, video, stream, prefs, choices, information, timeline, second, prefetch,
        bluRay, changeAngle)
    startup?.warm(stream.positionMs, options.creditsTarget(video.durationMs))
    if (server == null) options.segmentStatus = "本地标记"
    val segmentReader = if (server == null) null else Thread {
        val remote = runCatching { server.mediaSegments(video.id) }
        val segments = remote.getOrDefault(emptyList())
        val status = mutableListOf(remote.exceptionOrNull()?.let { "服务器 · ${failureMessage(it)}" } ?: "服务器 ${segments.size} 个片段")
        val serverStatus = status.first()
        handler.post {
            if (released) return@post
            options.segments = segments
            options.segmentStatus = serverStatus
            startup?.warm(stream.positionMs, options.creditsTarget(video.durationMs))
        }
        val provider = settings.getString("segmentSource", "关闭").orEmpty()
        val extras = if (provider != "关闭" && segments.map { it.intro }.distinct().size < 2 && !Thread.currentThread().isInterrupted) {
            runCatching { MediaServices.segments(server, video, provider) }.fold({ rows ->
                status.add("$provider ${rows.size} 个片段")
                rows.filter { extra -> segments.none { it.intro == extra.intro } }
            }, { status.add("$provider · ${failureMessage(it)}"); emptyList() })
        } else return@Thread
        handler.post {
            if (released) return@post
            options.community = extras
            startup?.warm(stream.positionMs, options.creditsTarget(video.durationMs))
            options.segmentStatus = status.joinToString(" / ")
        }
    }.apply { start() }
    val root = FrameLayout(dialog.context)
    root.addView(view)
    val danmaku = DanmakuView(dialog.context, player, video, prefs, choices, prompt, information)
    val delays = prefs.outputDelays { delay ->
        player.active.setAudioDelay(delay.audio)
        player.active.setEmbeddedSubtitleDelay(delay.text)
        danmaku.subtitleOffset = delay.text
        danmaku.resetClock()
    }
    options.delays = delays
    timeline.delays = delays
    second.delays = delays
    var stopOutputs: (() -> Unit)? = null
    player.configure = {
        options.applyPreferences()
        if (stopOutputs == null) stopOutputs = watchOutputs(app, delays::select)
        else delays.select(delays.output)
    }
    if (registerXml == null) danmaku.localFiles(emptyList())
    else registerXml { files ->
        if (released) return@registerXml
        danmaku.localFiles(files)
        val count = sidecarSubtitles().size
        if (count > 0) Toast.makeText(app, "发现 $count 条同目录字幕，可在「字幕」中切换", Toast.LENGTH_SHORT).show()
    }
    root.addView(danmaku)
    root.addView(timeline.overlay)
    root.addView(second.overlay, FrameLayout.LayoutParams(-1, -1, android.view.Gravity.TOP))
    val translationProgress = android.widget.TextView(dialog.context).apply {
        setTextColor(TvDesign.TEXT)
        setBackgroundColor(0x99000000.toInt())
        visibility = android.view.View.GONE
        setPadding(12, 6, 12, 6)
    }
    root.addView(translationProgress, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.END))
    val translationLabels = mutableMapOf<SubtitleTimeline, String>()
    for (track in listOf(timeline, second)) track.translationProgress = { value ->
        if (value.isEmpty()) translationLabels.remove(track) else translationLabels[track] = value
        translationProgress.text = translationLabels.map { (source, status) ->
            (if (source === second) "次字幕翻译 " else "字幕翻译 ") + status
        }.joinToString("\n")
        translationProgress.visibility = if (translationLabels.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }
    lateinit var finishSession: () -> Unit
    var replacement: (() -> Unit)? = null
    fun replaceWith(action: (Long) -> Unit) {
        if (!released && replacement == null) {
            val at = player.currentPosition
            replacement = { action(at) }
            finishSession()
        }
    }
    fun subtitleSearch(service: String, text: String, destination: SubtitleTimeline) {
        fun <T> read(action: () -> T, display: (T) -> Unit) {
            Thread {
                val result = runCatching(action)
                handler.post {
                    if (!released) result.fold(display) { information(service, failureMessage(it)) }
                }
            }.start()
        }
        if (text.isBlank()) return information(service, "请输入片名")
        read({ MediaServices.search(service, MediaServices.credentials(prefs, service), text) }) { rows ->
            if (rows.isEmpty()) return@read information(service, "没有匹配的字幕")
            choices("$service · 选择字幕（下载可能消耗额度）", rows.map { (name, id) ->
                name to {
                    read({ MediaServices.links(service, MediaServices.credentials(prefs, service), id) }) { links ->
                        if (links.isEmpty()) information(service, "没有支持的字幕文件")
                        else choices("加载字幕", links.map { (file, url) ->
                            file to {
                                read({ MediaServices.subtitle(url, file) }) { entries ->
                                    val actions = entries.mapIndexed { index, (name, bytes) ->
                                        name to { destination.load(tag = "$service-$id-$index") { bytes.inputStream() } }
                                    }
                                    if (actions.size == 1) actions.first().second() else choices("选择包内字幕", actions)
                                }
                            }
                        })
                    }
                }
            })
        }
    }
    fun loadServerSubtitle(sub: com.coveplayer.core.ExternalSubtitle, destination: SubtitleTimeline) {
        val tag = "server-${sub.index}"
        val subOrigin = server?.origin ?: com.coveplayer.core.HttpsOrigin(sub.url)
        val client = subOrigin.resourceClient(server?.headers ?: stream.headers, playback = server != null)
        val language = sub.language?.takeUnless { it.isBlank() || it == "und" }
        if (destination === timeline && !privatePlayback && language != null) prefs.edit().remove("disabled").putString("text", language).apply()
        destination.load(tag = tag) {
            @Suppress("DEPRECATION_ERROR")
            val req = okhttp3.Request.Builder().url(sub.url).build()
            client.newCall(req).execute().use { response ->
                @Suppress("DEPRECATION_ERROR")
                if (!response.isSuccessful) throw ServerError("下载字幕失败（HTTP ${response.code()}）")
                @Suppress("DEPRECATION_ERROR")
                val body = response.body() ?: throw ServerError("字幕内容为空")
                java.io.ByteArrayInputStream(readSubtitleBytes(body.byteStream()))
            }
        }
    }
    fun trackChoices(name: String, remote: Boolean = false, destination: SubtitleTimeline = timeline): List<Pair<String, () -> Unit>> = when (name) {
            "音轨" -> options.tracks(C.TRACK_TYPE_AUDIO)
            "字幕" -> {
                val secondary = destination === second
                val embedded = if (secondary) emptyList() else options.tracks(C.TRACK_TYPE_TEXT)
                val serverSubs = stream.externalSubtitles.map { sub ->
                    val tag = "server-${sub.index}"
                    val mark = if (destination.activeTag == tag) "✓  " else ""
                    "${mark}服务器外挂 · ${sub.label}" to {
                        loadServerSubtitle(sub, destination)
                    }
                }
                val localSubs = sidecarSubtitles().map { (label, opener) ->
                    val tag = "local-$label"
                    val mark = if (destination.activeTag == tag) "✓  " else ""
                    "${mark}同目录 · $label" to { destination.load(tag = tag, open = opener) }
                }
                val onlineSearch = if (!remote && server != null) listOf("在线搜索字幕" to {
                    prompt("字幕语言代码（如 zh、zh-CN、en）", false) { language ->
                        if (language.isBlank()) return@prompt
                        Thread {
                            try {
                                val found = server.searchRemoteSubtitles(video.id, language)
                                handler.post {
                                    if (released) return@post
                                    if (found.isEmpty()) information("在线字幕", "服务器没有找到可用字幕")
                                    else choices("选择在线字幕", found.map { subtitle ->
                                        val detail = listOf(subtitle.provider, subtitle.language, subtitle.format)
                                            .filter { it.isNotBlank() }.joinToString(" · ")
                                        "${subtitle.name}${if (detail.isBlank()) "" else " · $detail"}" to {
                                            Thread {
                                                try {
                                                    server.downloadRemoteSubtitle(video.id, subtitle.id)
                                                    handler.post {
                                                        if (released) return@post
                                                        information("在线字幕", "已下载 ${subtitle.name}")
                                                        if (remoteVersion != null) replaceWith { at ->
                                                            remoteVersion.invoke(stream.sourceId, at)
                                                        }
                                                    }
                                                } catch (error: Exception) {
                                                    handler.post { if (!released) information("在线字幕", failureMessage(error)) }
                                                }
                                            }.start()
                                        }
                                    })
                                }
                            } catch (error: Exception) {
                                handler.post { if (!released) information("在线字幕", failureMessage(error)) }
                            }
                        }.start()
                    }
                }) else emptyList()
                val providers = listOf("ASSRT", "OpenSubtitles").filter { MediaServices.configured(prefs, it) }.map { service ->
                    "搜索 $service" to {
                        choices(service, listOf(video.title to { subtitleSearch(service, video.title, destination) }, "输入关键词" to {
                            prompt("搜索 $service", false) { subtitleSearch(service, it, destination) }
                        }))
                    }
                }
                val embeddedDelay = if (player.active.supportsEmbeddedSubtitleDelay && timeline.actions().isEmpty()) {
                    listOf("内置字幕偏移 · ${player.active.embeddedSubtitleDelayMs} ms" to options::adjustEmbeddedSubtitleDelay)
                } else emptyList()
                if (secondary) listOf("关闭次字幕" to { second.clear(); player.active.secondary(-1) }) +
                    second.actions() + providers + serverSubs + localSubs
                else if (remote) serverSubs + localSubs + embedded + listOf("卸载外挂字幕" to timeline::clear)
                else listOf("次字幕 · 外挂与在线" to { choices("顶部次字幕", trackChoices("字幕", destination = second)) }) +
                    timeline.actions() + embeddedDelay + onlineSearch + providers + listOf("加载外挂字幕" to {
                    val resume = player.cancelSkip() || player.playWhenReady
                    player.pause()
                    pickSubtitle { uri ->
                        if (!released) {
                            if (uri != null) timeline.load(tag = "manual-$uri") {
                                contentResolver.openInputStream(uri) ?: throw IOException("无法打开字幕")
                            }
                            if (resume) player.play()
                        }
                    }
                }, "字幕样式" to options::subtitleStyle) + serverSubs + localSubs + embedded
            }
            else -> emptyList()
        }
    val sleep = Runnable { if (!released) dialog.dismiss() }
    fun armSleep() {
        handler.removeCallbacks(sleep)
        if (host.until > 0) handler.postDelayed(sleep, (host.until - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
    }
    armSleep()
    lateinit var controls: PlayerControls
    fun openPanel(name: String) {
        when (name) {
            "上一集", "下一集" -> if (remoteEpisode != null) {
                if (!remoteEpisode(name == "下一集", ::replaceWith)) information("播放队列", "没有相邻项目")
                return
            }
            "更多" -> return options.show(danmaku::menu, danmaku.toggleOption(), { openPanel("队列") },
                castAction?.let { action -> { action(player.currentPosition) } },
                if (discTitles) ({ openPanel("蓝光标题") }) else null,
                controls.skip, ::openPanel)
            "外部播放器" -> {
                if (stream.hls || bluRay != null || stream.method == "Transcode" || stream.method == "DLNA")
                    return information(name, "仅支持本地文件及直连媒体，暂不支持转码、光盘和投屏。")
                try {
                    host.closeExternal()
                    val relay = MediaRelay(baseUpstream, stream.url)
                    host.external = relay
                    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                        .setDataAndType(android.net.Uri.parse(relay.url), "video/*")
                        .putExtra("position", player.currentPosition.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
                    startActivity(android.content.Intent.createChooser(intent, "选择播放器"))
                    dialog.dismiss()
                } catch (error: Exception) {
                    host.closeExternal()
                    information(name, failureMessage(error))
                }
                return
            }
            "睡眠定时" -> {
                val remaining = (host.until - android.os.SystemClock.elapsedRealtime() + 59999) / 60000
                val state = when { host.endOfEpisode -> "播完本集"; host.until > 0 -> "剩余 $remaining 分钟"; else -> "未开启" }
                return choices("睡眠定时 · $state", listOf(0, -1, 15, 30, 45, 60, 90).map { minutes ->
                    val label = when (minutes) { 0 -> "关闭"; -1 -> "播完本集"; else -> "$minutes 分钟后" }
                    label to {
                        host.endOfEpisode = minutes == -1
                        host.until = if (minutes > 0) android.os.SystemClock.elapsedRealtime() + minutes * 60000L else 0L
                        armSleep()
                    }
                })
            }
            "弹幕" -> return danmaku.menu()
            "倍速" -> return options.chooseSpeed()
            "比例" -> return options.chooseAspect()
            "播放信息" -> return options.showInfo()
        }
        val tracks = trackChoices(name)
        panel(name, tracks, ::replaceWith)
    }
    fun finishEnded(skippedCredits: Boolean) {
        if (released || !dialog.isShowing) return
        val at = if (skippedCredits) player.duration else player.currentPosition
        val premature = stream.strm && stream.method != "Transcode" && video.durationMs > 0 &&
            video.durationMs - at > maxOf(10_000L, video.durationMs / 20)
        if (!started || premature) {
            failure = PlaybackFailure.PREMATURE
        } else {
            if (!skippedCredits) sampleProgress()
            progress.end(skippedCredits)
        }
        finishSession()
    }
    controls = attachControls(dialog, root, view, player, video, stream, server, danmaku, remoteEpisode != null, ::openPanel, ::finishEnded)
    controls.updateQueue(queueKeys)
    val neighborRead = neighbors?.invoke { before, after ->
        if (!released) controls.adjacent(before, after)
    }
    var stableSince = android.os.SystemClock.elapsedRealtime()
    fun pauseNext() {
        stableSince = android.os.SystemClock.elapsedRealtime()
        if (nextPrefetch?.cancel(true) == true) nextPrefetch = null
    }
    val skip = object : Runnable {
        override fun run() {
            if (released || !player.isPlaying) return
            sampleProgress()
            player.monitorFrames()
            if (!player.isPlaying) return
            if (prepareNext != null && nextPrefetch?.isDone != true) {
                val wifiOnly = settings.getBoolean("nextWifi", true)
                val ready = started && player.active.outputReady && player.playbackState == Player.STATE_READY &&
                    android.os.SystemClock.elapsedRealtime() - stableSince >= 2000
                if (canWarmNext(ready, privatePlayback, wifiOnly, !wifiOnly || app.onWifi(),
                        player.currentPosition, player.duration)) {
                    if (nextPrefetch == null) nextPrefetch = prepareNext()
                } else if (nextPrefetch != null) pauseNext()
            }
            if (started && player.active.outputReady) options.updateMarkedSection(controls.updateSkip, controls.skip)
            if (player.isPlaying) handler.postDelayed(this, 500)
        }
    }
    dialog.setContentView(root)
    dialog.window?.apply {
        setLayout(MATCH_PARENT, MATCH_PARENT)
        addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            attributes = attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 19) {
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        }
    }
    finishSession = finish@{
        if (released) return@finish
        released = true
        handler.removeCallbacks(sleep)
        TvDiagnostics.record("停止 · 起播=$started 完播=${progress.ended} 异常=${failure != null}")
        val advance = progress.ended && host.allowsNext()
        val holdNext = advance && hasNextCandidate && host.shouldHoldNext(settings.getBoolean("next", true))
        val retain = dialog.isShowing && (replacement != null || holdNext)
        remoteControl(null)
        nextPrefetch?.cancel(true)
        neighborRead?.cancel(true)
        segmentReader?.interrupt()
        stopOutputs?.invoke()
        timeline.release()
        second.release()
        danmaku.stop()
        handler.removeCallbacks(tick)
        handler.removeCallbacks(skip)
        if (started) report(Event.STOP)
        controls.release()
        val position = if (started) player.currentPosition else stream.positionMs
        if (android.os.Build.VERSION.SDK_INT >= 21) mediaSession?.run { isActive = false; release() }
        if (retain) host.hold(dialog, onTransitionCancelled) else {
            host.cancel()
            if (dialog.isShowing) dialog.dismiss()
        }
        sourceLease?.close()
        prefetch?.close()
        player.release {
            if (!isFinishing && !isDestroyed && ownsDialog(dialog) && !host.expirePending()) {
                if (replacement != null) {
                    host.releaseWindow(dialog)
                    replacement.invoke()
                } else onClose(advance, failure, if (locallyCompleted) 0L else position)
            }
        }
    }
    dialog.setOnDismissListener { finishSession() }
    var playing = false
    var requested = true
    player.changed = changed@{
        if (released) return@changed
        updateMediaSession()
        controls.updateBuffering(player.playbackState == Player.STATE_BUFFERING && player.playWhenReady)
        if (!player.isPlaying || player.playbackState == Player.STATE_BUFFERING) pauseNext()
        if (playing != player.isPlaying) {
            playing = player.isPlaying
            danmaku.invalidate()
            handler.removeCallbacks(tick)
            handler.removeCallbacks(skip)
            if (playing) {
                handler.post(skip)
                controls.scheduleHide()
                handler.postDelayed(tick, 10000)
            }
        }
        if (playing && !started && player.active.outputReady) {
            started = true
            onStarted?.invoke()
            startup?.warm(stream.positionMs, options.creditsTarget(player.duration))
            report(Event.START)
        }
        if (requested != player.playWhenReady) {
            requested = player.playWhenReady
            if (started) report(Event.PROGRESS)
        }
        if (player.playbackState == Player.STATE_ENDED && !controls.pendingUndo()) {
            finishEnded(skippedCredits = false)
        }
    }
    player.seeked = {
        pauseNext()
        progress.seeked()
        if (settings.getInt("rangeMiB", 0) > 0) startup?.warm(player.currentPosition, null)
        updateMediaSession()
        danmaku.resetClock()
        if (started) report(Event.PROGRESS)
    }
    player.failed = failed@{ message ->
        if (released) return@failed
        failure = message.takeUnless { it == PlaybackFailure.CANCELLED }
        dialog.dismiss()
    }
    player.start(explicitKernel)
    if (stream.method != "Transcode" && primarySubtitle != null) {
        stream.externalSubtitles.find { it.index == primarySubtitle }?.let { loadServerSubtitle(it, timeline) }
    }
    if (secondarySubtitle != null && secondarySubtitle >= 0) {
        val sub = stream.externalSubtitles.find { it.index == secondarySubtitle }
        if (sub == null) information("次字幕", "服务器未提供该字幕的文本地址")
        else loadServerSubtitle(sub, second)
    }
    controls.updateBuffering(player.playbackState == Player.STATE_BUFFERING && player.playWhenReady)
    dialog.show()
    remoteControl(RemotePlayback({
        RemotePlaybackState(video.title, player.currentPosition, player.duration.coerceAtLeast(0), when {
            player.playbackState == Player.STATE_ENDED -> "STOPPED"
            player.playbackState == Player.STATE_BUFFERING -> "TRANSITIONING"
            player.isPlaying -> "PLAYING"
            else -> "PAUSED_PLAYBACK"
        }, player.isCurrentMediaItemSeekable)
    }, player::play, player::pause, player::seekTo, dialog::dismiss, choices = { kind ->
        val selected = video.sources.firstOrNull { it.id == stream.sourceId }
        when (kind) {
            "version" -> if (remoteVersion == null) emptyList() else video.sources.map { version ->
                "${if (version.id == stream.sourceId) "✓ " else ""}${version.name}" to {
                    replaceWith { at -> remoteVersion(version.id, at) }
                }
            }
            "audio" -> trackChoices("音轨", true) + if (remoteServerTrack == null) emptyList() else selected?.audio.orEmpty().map { track ->
                "服务器 · ${track.label}" to { replaceWith { at -> remoteServerTrack(C.TRACK_TYPE_AUDIO, track.index, at) } }
            }
            "secondarySubtitle" -> trackChoices("字幕", true, second).filter {
                it.first.contains("服务器外挂 ·") || it.first.contains("同目录 ·")
            }
            "subtitle" -> trackChoices("字幕", true) + if (remoteServerTrack == null) emptyList() else
                selected?.subtitles.orEmpty().filterNot { track -> stream.externalSubtitles.any { it.index == track.index } }.map { track ->
                    "服务器 · ${track.label}" to { replaceWith { at -> remoteServerTrack(C.TRACK_TYPE_TEXT, track.index, at) } }
                }
            else -> emptyList()
        }
    }, episode = { next ->
        when {
            remoteEpisode != null -> remoteEpisode(next, ::replaceWith)
            video.seriesId != null -> { openPanel(if (next) "下一集" else "上一集"); true }
            else -> false
        }
    },
        subtitle = { name, bytes -> timeline.load(tag = "phone-$name") { bytes.inputStream() } },
        speed = player::setTempSpeed,
        disable = { kind ->
            if (kind == "secondarySubtitle") { second.clear(); player.active.secondary(-1) }
            else { timeline.clear(); player.select(C.TRACK_TYPE_TEXT, -1) }
        },
        danmaku = { enabled ->
            if (prefs.getBoolean("dmEnabled", false) != enabled) checkNotNull(danmaku.toggleOption()).second()
        },
        metadata = {
            val source = video.sources.firstOrNull { it.id == stream.sourceId }
            org.json.JSONObject().put("speed", player.speed.toDouble()).put("engine", mcpText(player.active.name))
                .put("owner", server?.account?.deviceId)
                .put("itemId", video.id.takeIf { server != null && validMcpItemId(it) })
                .put("episodeLabel", "S" + video.seasonNumber + "E" + video.episodeNumber)
                .put("danmakuEnabled", prefs.getBoolean("dmEnabled", false))
                .put("diagnostics", org.json.JSONObject().put("resolution", mcpText(source?.resolution.orEmpty()))
                    .put("codec", mcpText(source?.codec.orEmpty())).put("hdr", mcpText(source?.range.orEmpty()))
                    .put("decoder", mcpText(player.active.videoTags.joinToString(" ")))
                    .put("bufferedSeconds", player.bufferedPosition / 1000.0))
        },
        refreshSubtitleStyle = options::applySubtitleStyle, refreshQueue = controls.updateQueue))
    controls.reveal()
    return dialog
}
