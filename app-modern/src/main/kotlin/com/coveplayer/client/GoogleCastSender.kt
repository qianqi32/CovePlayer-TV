package com.coveplayer.client

import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import androidx.mediarouter.app.MediaRouteChooserDialog
import androidx.mediarouter.media.MediaRouter
import com.coveplayer.core.Event
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.GoogleApiAvailability

internal class GoogleCastSender(private val activity: Activity) : CastSender {
    private class Request(
        val url: String, val title: String, val start: Long,
        val ready: () -> Boolean, val feedback: (String) -> Unit,
        val progress: (Event, Long, Long, Boolean, Boolean) -> Unit
    ) {
        var position = start
        var duration = 0L
        var paused = false
        var started = false
    }

    private val main = Handler(Looper.getMainLooper())
    private var framework: CastContext? = null
    private var chooser: MediaRouteChooserDialog? = null
    private var controller: AlertDialog? = null
    private var request: Request? = null
    private var remote: RemoteMediaClient? = null
    private var expiry: Runnable? = null
    override val active get() = request?.started == true

    private val status = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val target = request ?: return
            val client = remote ?: return
            if (client.mediaInfo?.contentId != target.url) {
                if (target.started) clear()
                return
            }
            val state = client.mediaStatus ?: return
            if (state.playerState == MediaStatus.PLAYER_STATE_IDLE) {
                if (state.idleReason == MediaStatus.IDLE_REASON_ERROR) {
                    target.feedback("接收设备无法播放此媒体，请检查服务器线路或改用本机播放")
                }
                if (target.started || state.idleReason == MediaStatus.IDLE_REASON_ERROR) {
                    clear(completed = state.idleReason == MediaStatus.IDLE_REASON_FINISHED)
                }
                return
            }
            if (!target.started && (client.isPlaying || client.isPaused)) {
                if (!target.ready()) {
                    clear(stop = true)
                    return
                }
                expiry?.let(main::removeCallbacks)
                expiry = null
                target.started = true
                target.position = client.approximateStreamPosition
                target.duration = client.streamDuration.coerceAtLeast(0)
                target.paused = client.isPaused
                target.progress(Event.START, target.position, target.duration, target.paused, false)
                target.feedback("Google Cast 已开始播放")
                controls()
            } else if (target.started && target.paused != client.isPaused) {
                target.paused = client.isPaused
                updateProgress(client.approximateStreamPosition, client.streamDuration)
            }
        }
    }

    private val clock = RemoteMediaClient.ProgressListener { position, duration ->
        if (remote?.mediaInfo?.contentId == request?.url) updateProgress(position, duration)
    }

    private fun updateProgress(position: Long, duration: Long) {
        val target = request?.takeIf { it.started } ?: return
        target.position = position.coerceAtLeast(0)
        target.duration = duration.coerceAtLeast(0)
        target.progress(Event.PROGRESS, target.position, target.duration, target.paused, false)
    }

    private val sessions = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) = Unit
        override fun onSessionStarted(session: CastSession, id: String) = load(session)
        override fun onSessionStartFailed(session: CastSession, error: Int) = fail("连接 Cast 设备失败（$error）")
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionEnded(session: CastSession, error: Int) = fail("Cast 设备已断开")
        override fun onSessionResuming(session: CastSession, id: String) = Unit
        override fun onSessionResumed(session: CastSession, suspended: Boolean) {
            if (active) attach(session.remoteMediaClient)
            else load(session)
        }
        override fun onSessionResumeFailed(session: CastSession, error: Int) = fail("Cast 设备重连失败（$error）")
        override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
    }

    override fun send(
        url: String, title: String, positionMs: Long,
        ready: () -> Boolean, feedback: (String) -> Unit,
        progress: (Event, Long, Long, Boolean, Boolean) -> Unit
    ) {
        clear(stop = true)
        if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(activity) != 0) {
            feedback("此设备上的 Google Play 服务不可用，可继续使用本机播放或 DLNA")
            return
        }
        val target = Request(url, title, positionMs.coerceAtLeast(0), ready, feedback, progress)
        request = target
        expiry = Runnable { fail("连接或载入 Cast 媒体超时，请重试或继续本机播放", stop = true) }
            .also { main.postDelayed(it, 60_000) }
        feedback("正在查找 Google Cast 设备…")
        val existing = framework
        if (existing != null) {
            openChooser(existing)
            return
        }
        // SDK 的动态模块初始化在后台完成，设备选择和会话操作仍走主线程。
        try {
            CastContext.getSharedInstance(activity.applicationContext, java.util.concurrent.Executor { task ->
                Thread(task, "cast-init").start()
            }).addOnCompleteListener { task ->
                if (request !== target) return@addOnCompleteListener
                if (!task.isSuccessful) {
                    fail("Google Cast 初始化失败，可继续使用本机播放或 DLNA")
                    return@addOnCompleteListener
                }
                val context = task.result
                try {
                    context.sessionManager.addSessionManagerListener(sessions, CastSession::class.java)
                    framework = context
                    openChooser(context)
                } catch (_: RuntimeException) {
                    fail("无法连接 Google Cast 服务")
                }
            }
        } catch (_: RuntimeException) {
            fail("无法启动 Google Cast 服务")
        }
    }

    private fun openChooser(context: CastContext) {
        try {
            choose(context)
        } catch (_: RuntimeException) {
            fail("无法打开 Google Cast 设备列表")
        }
    }

    private fun choose(context: CastContext) {
        val session = context.sessionManager.currentCastSession
        if (session?.isConnected == true) {
            load(session)
            return
        }
        val selector = context.mergedSelector ?: return fail("Google Cast 设备发现不可用")
        val target = request ?: return
        chooser = MediaRouteChooserDialog(activity).apply {
            routeSelector = selector
            setTitle("选择 Google Cast 设备")
            setOnDismissListener {
                chooser = null
                if (request === target && !MediaRouter.getInstance(activity).selectedRoute.matchesSelector(selector)) {
                    fail("已取消 Google Cast 设备选择")
                }
            }
            show()
        }
    }

    private fun attach(client: RemoteMediaClient?) {
        if (remote === client) return
        remote?.unregisterCallback(status)
        remote?.removeProgressListener(clock)
        remote = client
        client?.registerCallback(status)
        client?.addProgressListener(clock, 10_000)
    }

    private fun load(session: CastSession) {
        val target = request?.takeUnless { it.started || remote != null } ?: return
        val client = session.remoteMediaClient ?: return fail("接收设备尚未准备好")
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, target.title)
        }
        val media = MediaInfo.Builder(target.url).setContentType("application/x-mpegURL")
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED).setMetadata(metadata).build()
        val load = MediaLoadRequestData.Builder().setMediaInfo(media).setAutoplay(true)
            .setCurrentTime(target.start).build()
        attach(client)
        target.feedback("接收设备正在载入媒体…")
        client.load(load).setResultCallback { result ->
            if (request !== target) return@setResultCallback
            if (!result.status.isSuccess) {
                fail("接收设备载入失败（${result.status.statusCode}），可以继续本机播放")
            } else status.onStatusUpdated()
        }
    }

    override fun controls() {
        if (activity.isFinishing || activity.isDestroyed || controller?.isShowing == true) return
        val target = request?.takeIf { it.started } ?: return
        val client = remote ?: return
        fun seek(delta: Long) {
            val end = client.streamDuration.takeIf { it > 0 } ?: Long.MAX_VALUE
            client.seek(MediaSeekOptions.Builder()
                .setPosition((client.approximateStreamPosition + delta).coerceIn(0, end)).build())
                .setResultCallback { if (!it.status.isSuccess) target.feedback("Cast 定位失败") }
        }
        val items = arrayOf("播放 / 暂停", "快退 10 秒", "快进 30 秒", "停止投屏")
        val dialog = AlertDialog.Builder(activity).setTitle(target.title)
            .setItems(items) { _, which ->
                if (request !== target) return@setItems
                when (which) {
                    0 -> (if (client.isPaused) client.play() else client.pause())
                        .setResultCallback { if (!it.status.isSuccess) target.feedback("Cast 播放控制失败") }
                    1 -> seek(-10_000)
                    2 -> seek(30_000)
                    3 -> clear(stop = true)
                }
                if (which < 3) main.post(::controls)
            }.setNegativeButton("返回", null).create()
        dialog.setOnDismissListener { if (controller === dialog) controller = null }
        controller = dialog
        dialog.show()
    }

    private fun fail(message: String, stop: Boolean = false) {
        val target = request ?: return
        clear(stop = stop)
        target.feedback(message)
    }

    private fun clear(stop: Boolean = false, completed: Boolean = false) {
        val target = request
        val client = remote
        request = null
        expiry?.let(main::removeCallbacks)
        expiry = null
        chooser?.dismiss()
        chooser = null
        controller?.dismiss()
        controller = null
        attach(null)
        if (target != null && client?.mediaInfo?.contentId == target.url) {
            if (!completed && client.mediaStatus?.playerState != MediaStatus.PLAYER_STATE_IDLE) {
                target.position = client.approximateStreamPosition.coerceAtLeast(0)
            }
            if (stop) client.stop()
        }
        if (target?.started == true) {
            val position = if (completed && target.duration > 0) target.duration else target.position
            target.progress(Event.STOP, position, target.duration, target.paused, completed)
        }
    }

    override fun cancelPending() {
        if (!active) clear(stop = true)
        controller?.dismiss()
    }

    override fun close() {
        clear(stop = true)
        framework?.sessionManager?.removeSessionManagerListener(sessions, CastSession::class.java)
        framework = null
    }
}
