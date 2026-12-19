package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.ui.SubtitleView
import com.coveplayer.core.Stream

internal const val EXO = "ExoPlayer"
internal const val AUTO = "自动选择"

internal fun trackLanguage(code: String) = when (val normalized = code.lowercase()) {
    "chi", "zho" -> "zh"
    "eng" -> "en"
    "jpn" -> "ja"
    "kor" -> "ko"
    else -> normalized
}

internal data class AudioSubtitleTrack(val label: String, val language: String?, val selected: Boolean)

internal abstract class PlaybackKernel(val name: String) {
    abstract val view: View
    open val subtitles: SubtitleView? = null
    abstract val currentPosition: Long
    abstract val duration: Long
    abstract val videoTags: List<String>
    abstract val bufferedPosition: Long
    abstract val playbackState: Int
    abstract val playWhenReady: Boolean
    abstract val isCurrentMediaItemSeekable: Boolean
    open val isPlaying get() = playbackState == Player.STATE_READY && playWhenReady
    abstract fun start(position: Long, play: Boolean)
    abstract fun setPlaying(play: Boolean)
    abstract fun seekTo(position: Long)
    abstract fun configure(speed: Float, resize: Int, size: Float, margin: Float, color: Int)
    abstract fun tracks(type: Int): List<AudioSubtitleTrack>
    abstract fun select(type: Int, index: Int)
    abstract fun details(): String
    abstract fun release()
    var changed: () -> Unit = {}
    var failed: (String) -> Unit = {}
    var tracksReady: () -> Unit = {}
}

// 同一播放会话只更换画面与解码器，弹幕、外挂字幕、服务器会话和遥控器焦点由外层持有。
internal class KernelSession(
    context: Context, private val stream: Stream, private val data: DataSource.Factory,
    private val prefs: SharedPreferences, private val settings: SharedPreferences,
    private val memoryKey: String
) {
    val surface = FrameLayout(context)
    private val extension = android.net.Uri.parse(stream.url).lastPathSegment?.substringAfterLast('.')?.lowercase()
    private val available = if (stream.hls || extension == "m3u8" || extension == "mpd") listOf(EXO) else kernels
    private val attempted = mutableSetOf<String>()
    private val chosen = mutableMapOf<Int, Int>()
    private var hidden = false
    private var released = false
    private var lastPosition = stream.positionMs
    private var requestedPlay = true
    private var rememberOnReady = false
    lateinit var active: PlaybackKernel
        private set
    var changed: () -> Unit = {}
    var failed: (String) -> Unit = {}
    var configure: () -> Unit = {}
    val currentPosition: Long get() {
        val position = active.currentPosition
        return if (active.playbackState == Player.STATE_IDLE && position <= 0) lastPosition else position
    }
    val duration get() = active.duration
    val bufferedPosition get() = active.bufferedPosition
    val isCurrentMediaItemSeekable get() = active.isCurrentMediaItemSeekable
    val playWhenReady get() = requestedPlay
    val playbackState get() = active.playbackState
    val isPlaying get() = active.isPlaying
    val speed get() = prefs.getFloat("speed", 1f)
    val seekStep get() = settings.getInt("seekSeconds", 10) * 1000L
    val decoderPrefs = if (prefs.contains("videoDecoder") || prefs.contains("audioDecoder")) prefs else settings
    var seeked: () -> Unit = {}

    fun play() {
        requestedPlay = true
        active.setPlaying(true)
    }

    fun pause() {
        requestedPlay = false
        active.setPlaying(false)
    }

    fun seekTo(position: Long) {
        lastPosition = position
        active.seekTo(position)
        seeked()
    }

    fun start() {
        val preferred = if (kernels.size > 1) settings.getString("kernel", AUTO) else EXO
        val remembered = if (available.size > 1 && settings.getBoolean("rememberKernel", false)) prefs.getString(memoryKey, null) else null
        val selected = remembered ?: preferred
        if (selected != AUTO && selected !in available) notice("此媒体使用 ExoPlayer 播放")
        switchTo(available.firstOrNull { it == selected } ?: EXO)
    }

    private fun notice(message: String) = Toast.makeText(surface.context, message, Toast.LENGTH_LONG).show()

    fun menu(choices: (String, List<Pair<String, () -> Unit>>) -> Unit) {
        val title = if (available.size == 1) "当前流仅支持 ExoPlayer" else "切换播放内核"
        choices(title, available.map { name ->
            (if (name == active.name) "✓  $name" else name) to {
                if (!released && name != active.name) {
                    attempted.clear()
                    rememberOnReady = true
                    switchTo(name)
                }
            }
        })
    }

    private fun switchTo(name: String) {
        if (::active.isInitialized) {
            lastPosition = currentPosition
            for (type in listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)) {
                val index = active.tracks(type).indexOfFirst { it.selected }
                if (index >= 0 && !(hidden && type == C.TRACK_TYPE_TEXT)) chosen[type] = index
            }
            detach()
        }
        attempted.add(name)
        val context = surface.context
        val next = createKernel(context, name, stream, data, prefs, decoderPrefs)
        active = next
        next.changed = {
            if (next.playbackState != Player.STATE_IDLE) requestedPlay = next.playWhenReady
            if (next.playbackState == Player.STATE_READY) {
                lastPosition = next.currentPosition
                if (rememberOnReady && settings.getBoolean("rememberKernel", false)) {
                    prefs.edit().putString(memoryKey, name).apply()
                }
                rememberOnReady = false
            }
            changed()
        }
        next.tracksReady = { restoreTracks() }
        next.failed = { message ->
            surface.post {
                if (!released && active === next) {
                    val fallback = available.firstOrNull { it !in attempted }
                    if (fallback != null && settings.getBoolean("kernelFallback", true)) {
                        notice("$name · $message，切换至 $fallback")
                        rememberOnReady = true
                        switchTo(fallback)
                    } else failed("$name · $message")
                }
            }
        }
        surface.addView(next.view, -1, -1)
        configure()
        next.start(lastPosition, requestedPlay)
        changed()
    }

    private fun restoreTracks() {
        for (type in listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)) {
            val text = type == C.TRACK_TYPE_TEXT
            val serverSelected = stream.method == "Transcode" && (if (text) stream.subtitle else stream.audio) != null
            val language = prefs.getString(if (text) "text" else "audio", null)
            val tracks = active.tracks(type)
            if (active.name == EXO && !(hidden && text) && type !in chosen) continue
            val saved = chosen[type]
            val disabled = if (serverSelected) stream.subtitle == -1
                else prefs.getBoolean("disabled", false) || language == null && stream.subtitle == -1
            if (text && (hidden || saved == -1 || saved == null && disabled)) {
                active.select(type, -1)
                continue
            }
            val preferred = language?.takeUnless { serverSelected }?.let(::trackLanguage)
            val index = saved?.takeIf { it in tracks.indices } ?: tracks.indexOfFirst {
                preferred != null && it.language?.let(::trackLanguage) == preferred
            }
            if (index >= 0) active.select(type, index)
        }
    }

    fun select(type: Int, index: Int) {
        chosen[type] = index
        active.select(type, index)
    }

    fun externalSubtitle(enabled: Boolean) {
        if (enabled) {
            val index = active.tracks(C.TRACK_TYPE_TEXT).indexOfFirst { it.selected }
            chosen[C.TRACK_TYPE_TEXT] = index
        }
        hidden = enabled
        active.select(C.TRACK_TYPE_TEXT, if (enabled) -1 else chosen[C.TRACK_TYPE_TEXT] ?: -1)
    }

    private fun detach() {
        active.changed = {}
        active.tracksReady = {}
        active.failed = {}
        active.release()
        surface.removeView(active.view)
    }

    fun release() {
        released = true
        detach()
    }
}
