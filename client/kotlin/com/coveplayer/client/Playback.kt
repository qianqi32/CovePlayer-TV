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
        "video/x-vnd.on2.vp9" to "vp9", "video/av01" to "av1")
    val codecs = mutableSetOf<String>()
    for (index in 0 until MediaCodecList.getCodecCount()) {
        val codec = MediaCodecList.getCodecInfoAt(index)
        if (codec.isEncoder || codec.name.endsWith(".secure", true)) continue
        codec.supportedTypes.mapNotNullTo(codecs) { names[it.lowercase()] }
    }
    codecs.toSet()
}

internal fun Activity.showPlayer(
    server: Server?, stream: Stream, video: Video,
    prefs: android.content.SharedPreferences,
    choices: (String, List<Pair<String, () -> Unit>>) -> Unit,
    information: (String, String) -> Unit,
    pickSubtitle: ((android.net.Uri?) -> Unit) -> Unit,
    prompt: (String, Boolean, (String) -> Unit) -> Unit,
    onClose: (Boolean, String?, Long) -> Unit,
    stopped: ((Video) -> Unit)? = null,
    smb: SmbMedia? = null,
    settings: android.content.SharedPreferences = prefs,
    panel: (String, List<Pair<String, () -> Unit>>, ((Long) -> Unit) -> Unit) -> Unit
): Dialog {
    val origin = server?.origin ?: if (stream.method == "WebDAV") com.coveplayer.core.HttpsOrigin(stream.url) else null
    val upstream = if (smb != null) androidx.media3.datasource.DataSource.Factory { smb.Source() }
        else origin?.mediaDataSource(stream.headers) ?: androidx.media3.datasource.DefaultDataSource.Factory(this)
    val data = ResolvingDataSource.Factory(upstream) { spec ->
        // 不把令牌放在 DataSpec 中，避免 Media3 在跳转时复用原请求头。
        if (server == null && spec.uri.toString() != stream.url) throw IOException("仅允许读取所选文件")
        if (server != null && !server.origin.allowsResource(spec.uri.toString())) {
            throw IOException("媒体请求须使用 HTTPS 或当前局域网服务器的 HTTP 地址")
        }
        spec
    }
    val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
    val player = KernelSession(dialog.context, stream, data, prefs, settings, "kernel-${video.id}")
    val view = player.surface
    val handler = Handler(Looper.getMainLooper())
    var started = false
    var released = false
    var warned = false
    val app = applicationContext
    fun report(event: Event) {
        val position = player.currentPosition
        if (server == null) {
            val completed = player.playbackState == Player.STATE_ENDED
            prefs.edit().putLong("position-${video.id}", if (completed) 0L else position).apply()
            return
        }
        val paused = !player.playWhenReady
        val completed = player.playbackState == Player.STATE_ENDED
        requests.execute {
            try {
                server.report(stream, event, position, paused)
            } catch (e: Exception) {
                if (!warned || event == Event.STOP) {
                    warned = true
                    handler.post {
                        Toast.makeText(app, "进度同步失败 · ${failureMessage(e)}", Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                if (event == Event.STOP) stopped?.invoke(video.copy(
                    positionMs = if (completed) 0 else position, played = completed || video.played))
            }
        }
    }
    val tick = object : Runnable {
        override fun run() {
            if (released || !player.isPlaying) return
            report(Event.PROGRESS)
            handler.postDelayed(this, 10000)
        }
    }
    val timeline = SubtitleTimeline(player, androidx.media3.ui.SubtitleView(dialog.context), choices,
        { title, accept -> prompt(title, false, accept) }, information)
    val options = PlayerOptions(player, video, stream, prefs, choices, information, timeline)
    player.configure = options::applyPreferences
    if (server == null) options.segmentStatus = "本地标记"
    val segmentReader = if (server == null) null else Thread {
        try {
            val segments = server.mediaSegments(video.id)
            handler.post {
                if (released) return@post
                options.segments = segments
                options.segmentStatus = if (segments.isEmpty()) "服务器没有片段标记" else "服务器提供了 ${segments.size} 个片段"
            }
        } catch (error: Exception) {
            handler.post {
                if (released) return@post
                options.segmentStatus = if (error is ServerError && error.routeFailure) "服务器未提供片段接口"
                    else "读取标记失败 · ${failureMessage(error)}"
            }
        }
    }.apply { start() }
    val root = FrameLayout(dialog.context)
    root.addView(view)
    val danmaku = DanmakuView(dialog.context, player, video, prefs, choices, prompt, information)
    root.addView(danmaku)
    root.addView(timeline.overlay)
    var replacement: (() -> Unit)? = null
    var failure: String? = null
    var ended = false
    fun openPanel(name: String) {
        when (name) {
            "更多" -> return options.show(danmaku::menu) { openPanel("队列") }
            "弹幕" -> return danmaku.menu()
            "倍速" -> return options.chooseSpeed()
        }
        val tracks = when (name) {
            "音轨" -> options.tracks(C.TRACK_TYPE_AUDIO)
            "字幕" -> timeline.actions() + listOf("加载外挂字幕" to {
                val resume = player.playWhenReady
                player.pause()
                pickSubtitle { uri ->
                    if (!released) {
                        if (uri != null) timeline.load {
                            contentResolver.openInputStream(uri) ?: throw IOException("无法打开字幕")
                        }
                        if (resume) player.play()
                    }
                }
            }, "字幕样式" to options::subtitleStyle) + options.tracks(C.TRACK_TYPE_TEXT)
            else -> emptyList()
        }
        panel(name, tracks) { action ->
            if (!released) {
                val at = player.currentPosition
                replacement = { action(at) }
                dialog.dismiss()
            }
        }
    }
    val controls = attachControls(dialog, root, view, player, video, stream.method, server?.account?.displayName, ::openPanel)
    val skip = object : Runnable {
        override fun run() {
            if (released || !player.isPlaying) return
            options.updateMarkedSection(controls.updateSkip)
            handler.postDelayed(this, 500)
        }
    }
    dialog.setContentView(root)
    dialog.window?.apply {
        setLayout(MATCH_PARENT, MATCH_PARENT)
        addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    dialog.setOnDismissListener {
        released = true
        segmentReader?.interrupt()
        timeline.release()
        danmaku.stop()
        handler.removeCallbacks(tick)
        handler.removeCallbacks(skip)
        if (started) report(Event.STOP)
        controls.release()
        val position = if (started) player.currentPosition else stream.positionMs
        player.release()
        replacement?.invoke() ?: onClose(ended, failure, position)
    }
    var playing = false
    var requested = true
    player.changed = {
        if (playing != player.isPlaying) {
            playing = player.isPlaying
            danmaku.invalidate()
            handler.removeCallbacks(tick)
            handler.removeCallbacks(skip)
            if (playing) {
                handler.post(skip)
                controls.scheduleHide()
                if (!started) {
                    started = true
                    report(Event.START)
                }
                handler.postDelayed(tick, 10000)
            }
        }
        if (requested != player.playWhenReady) {
            requested = player.playWhenReady
            if (started) report(Event.PROGRESS)
        }
        if (player.playbackState == Player.STATE_ENDED) {
            ended = true
            dialog.dismiss()
        }
    }
    player.seeked = {
        danmaku.invalidate()
        if (started) report(Event.PROGRESS)
    }
    player.failed = { message ->
        failure = message
        dialog.dismiss()
    }
    player.start()
    dialog.show()
    controls.reveal()
    return dialog
}
