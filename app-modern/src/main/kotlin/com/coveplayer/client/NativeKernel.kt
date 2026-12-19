package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.ui.AspectRatioFrameLayout
import com.coveplayer.core.Stream
import java.io.IOException

internal val kernels = listOf(EXO, "MPV", "MDK")

internal fun createKernel(context: Context, name: String, stream: Stream, data: DataSource.Factory,
                          prefs: SharedPreferences, decoderPrefs: SharedPreferences): PlaybackKernel {
    if (name == EXO) return ExoKernel(context, stream, data, prefs, decoderPrefs)
    val buffer = if (name == "MPV") decoderPrefs.getInt("mpvCacheMiB", 32)
        else decoderPrefs.getInt("mdkBufferSeconds", 4) * 1000
    return NativeKernel(context, name, stream, data, decoderPrefs.nativeDecoder(name) == "软件优先", buffer)
}

internal object NativeBridge {
    init {
        System.loadLibrary("mpv")
        System.loadLibrary("mdk")
        System.loadLibrary("cove")
    }

    external fun open(useMpv: Boolean, surface: Surface, width: Int, height: Int, source: String,
                      position: Long, play: Boolean, software: Boolean, buffer: Int): Long
    external fun videoInfo(handle: Long): String
    external fun close(handle: Long)
    external fun poll(handle: Long, result: LongArray)
    external fun play(handle: Long, play: Boolean)
    external fun seek(handle: Long, position: Long): Boolean
    external fun configure(handle: Long, speed: Float, aspect: Int, scale: Float, margin: Int, color: Int)
    external fun tracks(handle: Long, audio: Boolean): Array<String>
    external fun select(handle: Long, audio: Boolean, index: Int): Boolean
}

@Suppress("DEPRECATION")
private class NativeKernel(context: Context, name: String, private val stream: Stream,
                           private val data: DataSource.Factory, private val software: Boolean, private val buffer: Int) :
    PlaybackKernel(name), SurfaceHolder.Callback {
    override val view = SurfaceView(context)
    override var currentPosition = 0L
    override var duration = 0L
    override var videoTags = emptyList<String>()
    override var bufferedPosition = 0L
    override var playbackState = Player.STATE_IDLE
    override var playWhenReady = false
    override val isCurrentMediaItemSeekable get() = duration > 0 && playbackState == Player.STATE_READY
    private val audio = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val focus = AudioManager.OnAudioFocusChangeListener { if (it < 0 && playWhenReady) setPlaying(false) }
    private val thread = HandlerThread("Cove-$name").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val available = mutableMapOf<Int, List<AudioSubtitleTrack>>()
    private var generation = 0
    private var applyStyle: (Long) -> Unit = {}
    private var pendingSeek: Long? = null
    private var lastReady = 0L

    // 句柄和文件服务只由播放线程读写，界面回调按 Surface 代次丢弃过期结果。
    private var handle = 0L
    private var relay: MediaRelay? = null

    override fun start(position: Long, play: Boolean) {
        currentPosition = position
        playbackState = Player.STATE_BUFFERING
        setPlaying(play)
        view.holder.addCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        stopSurface()
        val owner = generation
        val surface = holder.surface
        pendingSeek = null
        val position = currentPosition
        val play = playWhenReady
        val style = applyStyle
        playbackState = Player.STATE_BUFFERING
        changed()
        lastReady = SystemClock.elapsedRealtime()
        worker.post {
            try {
                val file = MediaRelay(data, stream.url)
                relay = file
                handle = NativeBridge.open(name == "MPV", surface, width, height, file.url, position, play, software, buffer)
                if (handle != 0L) style(handle)
                val opened = handle != 0L
                main.post {
                    if (owner == generation) {
                        if (opened) poll(true) else failed("无法启动解码器")
                    }
                }
            } catch (_: LinkageError) {
                main.post { if (owner == generation) failed("原生库加载失败") }
            } catch (_: IOException) {
                main.post { if (owner == generation) failed("无法打开媒体通道") }
            }
        }
    }

    private fun poll(initial: Boolean) {
        val owner = generation
        worker.post {
            val result = LongArray(4)
            NativeBridge.poll(handle, result)
            val ready = result[0] == 1L
            val tags = if (initial && ready) NativeBridge.videoInfo(handle).split('|').filter { it.isNotBlank() }
                else emptyList()
            val tracks = if (initial && ready) listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT).associateWith { type ->
                val audioTrack = type == C.TRACK_TYPE_AUDIO
                val labels = NativeBridge.tracks(handle, audioTrack).toList().chunked(2)
                val selected = if (audioTrack && labels.isNotEmpty()) 0 else -1
                if (labels.isNotEmpty() && !NativeBridge.select(handle, audioTrack, selected)) {
                    main.post { if (owner == generation) failed("无法初始化轨道") }
                    return@post
                }
                labels.mapIndexed { index, (language, codec) ->
                    AudioSubtitleTrack(listOf(language, codec).filter { it.isNotBlank() }.joinToString(" · "),
                        language.ifBlank { null }, index == selected)
                }
            } else emptyMap()
            main.post update@{
                if (owner != generation) return@update
                val now = SystemClock.elapsedRealtime()
                val before = playbackState
                when (result[0]) {
                    -1L -> return@update failed("媒体读取或解码失败")
                    2L -> {
                        if (duration > 0) currentPosition = duration
                        playbackState = Player.STATE_ENDED
                        return@update changed()
                    }
                    1L -> {
                        lastReady = now
                        playbackState = Player.STATE_READY
                        duration = result[2]
                        currentPosition = pendingSeek ?: result[1].coerceAtLeast(0)
                        bufferedPosition = currentPosition + result[3].coerceAtLeast(0)
                        if (initial) {
                            videoTags = tags
                            available.putAll(tracks)
                            tracksReady()
                        }
                        pendingSeek?.let { seekTo(it) }
                    }
                    else -> {
                        if (now - lastReady > 30000) return@update failed("缓冲超时")
                        playbackState = Player.STATE_BUFFERING
                    }
                }
                if (before != playbackState) changed()
                main.postDelayed({ if (owner == generation) poll(initial && !ready) }, 200)
            }
        }
    }

    override fun setPlaying(play: Boolean) {
        playWhenReady = play && audio.requestAudioFocus(focus, AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!play) audio.abandonAudioFocus(focus)
        if (play && !playWhenReady) android.widget.Toast.makeText(view.context, "未获得音频焦点，已暂停",
            android.widget.Toast.LENGTH_SHORT).show()
        val requested = playWhenReady
        worker.post { if (handle != 0L) NativeBridge.play(handle, requested) }
        changed()
    }

    override fun seekTo(position: Long) {
        currentPosition = position
        if (playbackState != Player.STATE_READY) {
            pendingSeek = position
            return
        }
        pendingSeek = null
        val owner = generation
        worker.post {
            if (!NativeBridge.seek(handle, position)) main.post { if (owner == generation) failed("无法定位") }
        }
    }

    override fun configure(speed: Float, resize: Int, size: Float, margin: Float, color: Int) {
        val aspect = when (resize) {
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> 1
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> 2
            else -> 0
        }
        val tint = when (color) {
            Color.YELLOW -> 1
            Color.CYAN -> 2
            else -> 0
        }
        val style = { id: Long -> NativeBridge.configure(id, speed, aspect, size / 0.0533f, (margin * 100).toInt(), tint) }
        applyStyle = style
        worker.post { if (handle != 0L) style(handle) }
    }

    override fun tracks(type: Int) = available[type].orEmpty()

    override fun select(type: Int, index: Int) {
        val tracks = tracks(type)
        if (tracks.isEmpty() || index >= tracks.size) return
        available[type] = tracks.mapIndexed { i, track -> track.copy(selected = i == index) }
        val owner = generation
        worker.post {
            if (!NativeBridge.select(handle, type == C.TRACK_TYPE_AUDIO, index)) {
                main.post { if (owner == generation) failed("切换轨道失败") }
            }
        }
    }

    override fun details() = buildString {
        appendLine("视频解码偏好   ${if (software) "软件优先" else "硬件优先"}")
        tracks(C.TRACK_TYPE_AUDIO).find { it.selected }?.let { appendLine("音频   ${it.label}") }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopSurface()
        if (playbackState != Player.STATE_ENDED) {
            playbackState = Player.STATE_BUFFERING
            changed()
        }
    }

    private fun stopSurface() {
        generation++
        available.clear()
        worker.post {
            relay?.close()
            relay = null
            if (handle != 0L) NativeBridge.close(handle)
            handle = 0L
        }
    }

    override fun release() {
        view.holder.removeCallback(this)
        audio.abandonAudioFocus(focus)
        stopSurface()
        thread.quitSafely()
    }
}
