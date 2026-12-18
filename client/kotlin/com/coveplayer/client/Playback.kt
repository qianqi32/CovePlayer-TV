package com.coveplayer.client

import android.app.Activity
import android.app.Dialog
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.Gravity
import android.widget.*
import android.graphics.drawable.GradientDrawable
import com.coveplayer.core.Video
import com.coveplayer.core.Event
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.coveplayer.core.Server
import com.coveplayer.core.Stream
import java.io.IOException

fun Activity.showPlayer(
    server: Server, stream: Stream, video: Video,
    onClose: (Boolean, String?, Long) -> Unit,
    panel: (String, Long, (() -> Unit) -> Unit) -> Unit
): Dialog {
    val data = ResolvingDataSource.Factory(server.mediaDataSource()) { spec ->
        // 包括 HLS 子清单、密钥和分片，逐请求限制凭据的发送范围。
        if (!server.sameServer(spec.uri.toString())) throw IOException("媒体请求地址与服务器不符")
        spec.withAdditionalHeaders(stream.headers)
    }
    val player = ExoPlayer.Builder(this, renderers(this))
        .setLoadControl(loadControl())
        .setMediaSourceFactory(DefaultMediaSourceFactory(data))
        .setAudioAttributes(AudioAttributes.DEFAULT, true)
        .build()
    val handler = Handler(Looper.getMainLooper())
    var started = false
    var released = false
    var warned = false
    val app = applicationContext
    fun report(event: Event) {
        val position = player.currentPosition
        val paused = !player.playWhenReady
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
    val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
    val view = PlayerView(dialog.context).apply { setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING) }
    view.useController = false
    val root = FrameLayout(dialog.context)
    root.addView(view)
    val controls = LinearLayout(dialog.context).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x0010151E, 0xED10151E.toInt(), 0xFF10151E.toInt()))
    }
    fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    controls.setPadding(dp(32), dp(42), dp(32), dp(20))
    root.addView(controls, FrameLayout.LayoutParams(MATCH_PARENT, -2, Gravity.BOTTOM))
    val heading = TextView(dialog.context).apply {
        text = video.title
        setSingleLine()
        textSize = 21f
        setTextColor(-1)
    }
    controls.addView(heading)
    val progress = SeekBar(dialog.context).apply {
        max = 10000
        isFocusable = true
        setOnFocusChangeListener { _, focused ->
            setBackgroundColor(if (focused) 0x6657ADA2 else 0)
        }
    }
    controls.addView(progress, MATCH_PARENT, dp(32))
    val time = TextView(dialog.context).apply {
        setTextColor(0xFFADDBD7.toInt())
        textSize = 15f
    }
    controls.addView(time)
    val buttons = LinearLayout(dialog.context).apply { gravity = Gravity.CENTER }
    controls.addView(buttons)
    var replacement: (() -> Unit)? = null
    var failure: String? = null
    var ended = false
    val hide = Runnable { if (player.isPlaying && root.hasWindowFocus()) controls.visibility = View.GONE }
    fun scheduleHide() {
        handler.removeCallbacks(hide)
        handler.postDelayed(hide, 5000)
    }
    fun seek(delta: Long) {
        val target = (player.currentPosition + delta).coerceAtLeast(0)
        player.seekTo(if (player.duration > 0) minOf(target, player.duration) else target)
    }
    fun button(label: String, action: () -> Unit): TextView {
        val control = TextView(dialog.context).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 16f
            isFocusable = true
            setTextColor(-1)
            setOnClickListener { action() }
            setOnFocusChangeListener { _, focused ->
                setTextColor(if (focused) 0xFF09242A.toInt() else -1)
                background = GradientDrawable().apply {
                    cornerRadius = dp(24).toFloat()
                    setColor(if (focused) 0xFF81E5D2.toInt() else 0)
                }
            }
        }
        buttons.addView(control, LinearLayout.LayoutParams(0, dp(46), 1f))
        return control
    }
    fun toggle() {
        if (player.playWhenReady) player.pause() else player.play()
    }
    button("−10 秒") { seek(-10000) }
    val pause = button("暂停", ::toggle)
    button("+10 秒") { seek(10000) }
    val panels = mutableListOf("音轨", "字幕", "画质")
    if (video.sources.size > 1) panels.add("版本")
    if (video.seriesId != null) panels.add("选集")
    for (name in panels) button(name) {
        player.pause()
        panel(name, player.currentPosition) { action ->
            if (!released) {
                replacement = action
                dialog.dismiss()
            }
        }
    }
    fun clock(ms: Long) = "%02d:%02d:%02d".format(ms / 3600000, ms / 60000 % 60, ms / 1000 % 60)
    val method = when (stream.method) {
        "DirectPlay" -> "直放"
        "DirectStream" -> "直传"
        else -> "转码"
    }
    val refresh = object : Runnable {
        override fun run() {
            if (released) return
            val duration = player.duration.takeIf { it > 0 } ?: video.durationMs
            val position = player.currentPosition
            if (duration > 0 && !progress.isPressed) progress.progress = (position * 10000 / duration).toInt()
            val state = if (player.playbackState == Player.STATE_BUFFERING) "缓冲中" else method
            time.text = "${clock(position)}   /   ${clock(duration)}      ·      $state"
            pause.text = if (player.playWhenReady) "暂停" else "播放"
            if (controls.visibility == View.VISIBLE) handler.postDelayed(this, 400)
        }
    }
    progress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) = Unit
        override fun onStartTrackingTouch(bar: SeekBar) { handler.removeCallbacks(hide) }
        override fun onStopTrackingTouch(bar: SeekBar) {
            if (player.duration > 0) player.seekTo(player.duration * bar.progress / bar.max)
            scheduleHide()
        }
    })
    fun reveal() {
        controls.visibility = View.VISIBLE
        pause.requestFocus()
        handler.removeCallbacks(refresh)
        refresh.run()
        scheduleHide()
    }
    view.setOnClickListener { reveal() }
    dialog.setContentView(root)
    dialog.setOnKeyListener { _, key, event ->
        val shown = controls.visibility == View.VISIBLE
        val down = event.action == KeyEvent.ACTION_DOWN
        if (down) scheduleHide()
        when (key) {
            KeyEvent.KEYCODE_BACK -> {
                if (!down) {
                    if (shown) controls.visibility = View.GONE else dialog.dismiss()
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (down) {
                    when (key) {
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(10000)
                        KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-10000)
                        KeyEvent.KEYCODE_MEDIA_PLAY -> player.play()
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> player.pause()
                        else -> if (event.repeatCount == 0) toggle()
                    }
                    reveal()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (shown && progress.hasFocus() && (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    if (down) {
                        val step = if (event.repeatCount >= 5) 60000L else 10000L
                        seek(if (key == KeyEvent.KEYCODE_DPAD_LEFT) -step else step)
                    }
                    true
                } else if (!shown && down) {
                    if (key == KeyEvent.KEYCODE_DPAD_LEFT) seek(-10000)
                    if (key == KeyEvent.KEYCODE_DPAD_RIGHT) seek(10000)
                    reveal()
                    true
                } else false
            }
            else -> false
        }
    }
    dialog.window?.apply {
        setLayout(MATCH_PARENT, MATCH_PARENT)
        addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    dialog.setOnDismissListener {
        released = true
        handler.removeCallbacks(tick)
        if (started) report(Event.STOP)
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(hide)
        val position = if (started) player.currentPosition else stream.positionMs
        view.player = null
        player.release()
        replacement?.invoke() ?: onClose(ended, failure, position)
    }
    player.addListener(object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (released) return
            handler.removeCallbacks(tick)
            if (isPlaying) {
                scheduleHide()
                if (!started) {
                    started = true
                    report(Event.START)
                }
                handler.postDelayed(tick, 10000)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (started && !released) report(Event.PROGRESS)
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (started && !released && reason == Player.DISCONTINUITY_REASON_SEEK) report(Event.PROGRESS)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                ended = true
                dialog.dismiss()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            failure = "播放失败（${error.errorCodeName}）"
            dialog.dismiss()
        }
    })
    if (stream.subtitle == -1) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
    }
    view.player = player
    val item = MediaItem.Builder().setUri(stream.url)
    if (stream.hls) item.setMimeType(MimeTypes.APPLICATION_M3U8)
    // 直放和完整 HLS 时间线均由播放器定位，避免服务端与本地重复偏移。
    player.setMediaItem(item.build(), stream.positionMs)
    dialog.show()
    reveal()
    player.prepare()
    player.play()
    return dialog
}
