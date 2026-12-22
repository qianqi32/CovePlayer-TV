package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.view.View
import android.view.SurfaceView
import android.view.Window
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

private val encodedAudioNames = mapOf(
    AudioFormat.ENCODING_AC3 to "AC-3",
    AudioFormat.ENCODING_E_AC3 to "E-AC-3",
    AudioFormat.ENCODING_E_AC3_JOC to "E-AC-3 Atmos",
    AudioFormat.ENCODING_DTS to "DTS",
    AudioFormat.ENCODING_DTS_HD to "DTS-HD",
    AudioFormat.ENCODING_DOLBY_TRUEHD to "TrueHD"
)

internal fun AudioDeviceInfo.digitalAudioOutput() = type in setOf(
    AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC,
    AudioDeviceInfo.TYPE_HDMI_EARC, AudioDeviceInfo.TYPE_LINE_DIGITAL
)

internal fun AudioManager.mediaAudioOutputs(): List<AudioDeviceInfo> {
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        val attributes = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val routed = getAudioDevicesForAttributes(attributes)
        if (routed.isNotEmpty()) return routed
    }
    return if (android.os.Build.VERSION.SDK_INT >= 23) getDevices(AudioManager.GET_DEVICES_OUTPUTS).asList() else emptyList()
}

internal fun describeAudioOutput(audioManager: AudioManager): String {
    if (android.os.Build.VERSION.SDK_INT < 23) return "系统音频输出"
    val devices = audioManager.mediaAudioOutputs()
    val names = devices.mapNotNull { device ->
        when (device.type) {
            AudioDeviceInfo.TYPE_HDMI -> "HDMI"
            AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI ARC"
            AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI eARC"
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> "S/PDIF"
            AudioDeviceInfo.TYPE_AUX_LINE, AudioDeviceInfo.TYPE_LINE_ANALOG -> "模拟线路"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "蓝牙"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "扬声器"
            else -> null
        }
    }.distinct()
    val formats = devices.flatMap { it.encodings.toList() }.distinct().mapNotNull(encodedAudioNames::get)
    val output = names.ifEmpty { listOf("系统音频输出") }.joinToString("、")
    return if (formats.isEmpty()) output else "$output · ${formats.joinToString("/")}"
}

internal fun AudioManager.hasEncodedAudioOutput(): Boolean =
    mediaAudioOutputs().any { device ->
        device.digitalAudioOutput() && device.encodings.any(encodedAudioNames::containsKey)
    }

internal data class AudioSubtitleTrack(val label: String, val language: String?, val selected: Boolean)

internal abstract class PlaybackKernel(val name: String) {
    abstract val view: View
    open val videoSurfaceView: SurfaceView? = null
    open val frameRate: Float get() = 0f
    open val videoHeight: Int get() = 0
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
    open fun secondary(index: Int) = Unit
    open fun assOverride(mode: String) = Unit
    abstract fun details(): String
    open fun osdInfo(): String = videoTags.joinToString("   ")
    abstract fun release()
    open fun releaseThen(done: () -> Unit) { release(); done() }
    open val canStepFrame: Boolean get() = false
    open fun stepFrame(backward: Boolean) = Unit
    open val supportsAudioDelay: Boolean get() = false
    open val supportsEmbeddedSubtitleDelay: Boolean get() = false
    open val audioDelayMs: Long get() = 0L
    open val embeddedSubtitleDelayMs: Long get() = 0L
    open fun setAudioDelay(delayMs: Long) = Unit
    open fun setEmbeddedSubtitleDelay(delayMs: Long) = Unit
    open val supportsAudioBoost: Boolean get() = false
    open val audioBoostDb: Int get() = 0
    open fun setAudioBoost(db: Int) = Unit
    open fun setFastSeek(fast: Boolean) = Unit
    var changed: () -> Unit = {}
    var failed: (String) -> Unit = {}
    var tracksReady: () -> Unit = {}
}

// 同一播放会话只更换画面与解码器，弹幕、外挂字幕、服务器会话和遥控器焦点由外层持有。
internal class KernelSession(
    context: Context, private val stream: Stream, private val data: DataSource.Factory,
    private val prefs: SharedPreferences, val settings: SharedPreferences,
    private val memoryKey: String, window: Window?, private val bluRay: BluRayTitle? = null
) {
    val surface = FrameLayout(context)
    private val refreshRate = PlaybackRefreshRate(window, RefreshRateMode.read(settings))
    fun refreshRateDetails() = refreshRate.details()
    private val extension = android.net.Uri.parse(stream.url).lastPathSegment?.substringAfterLast('.')?.lowercase()
    // 原生内核可通过 MediaRelay 读取独立 M2TS。带裁剪或拼接的标题仍需要 Media3 时间线。
    private val standaloneM2ts = bluRay?.segments?.singleOrNull()?.let {
        it.uri.toString() == stream.url && it.startUs == 0L && it.endUs == null &&
            it.firstPacket == 0L && it.endPacket == null
    } == true
    private val available = if ((bluRay != null && !standaloneM2ts) || stream.dolbyVisionBaseLayer != null ||
        stream.hls || extension == "m3u8" || extension == "mpd") listOf(EXO) else kernels
    private val attempted = mutableSetOf<String>()
    private val chosen = mutableMapOf<Int, Int>()
    private val chosenLanguage = mutableMapOf<Int, String>()
    private val chosenLabel = mutableMapOf<Int, String>()
    private var hidden = false
    private var released = false
    private var softwareRetry = false
    fun monitorFrames() {
        if (switching || released || !::active.isInitialized) return
        val exo = active as? ExoKernel ?: return
        if (!exo.stalled()) return
        if (softwareRetry) {
            exo.failed("视频帧持续停滞")
        } else {
            TvDiagnostics.record("视频帧停滞，软件解码重试")
            softwareRetry = true
            notice("音频推进但画面停滞，正在重启并优先使用软件解码")
            switchTo(EXO)
        }
    }
    private var switching = false
    private var afterRelease: (() -> Unit)? = null
    private var lastPosition = stream.positionMs
    private var requestedPlay = true
    private var rememberOnReady = false
    private var tempSpeed: Float? = null
    private var readyOnce = false
    private var retriedCurrent = false
    private var recoveryAttempts = 0
    private var recoveryWindowStarted = 0L
    private val recoveryWindowMs = 15_000L
    private val recoveryBudget = 2
    private val kernelCooldownMs = 30 * 60 * 1000L
    lateinit var active: PlaybackKernel
        private set
    var changed: () -> Unit = {}
    var failed: (String) -> Unit = {}
    var configure: () -> Unit = {}
    val currentPosition: Long get() {
        if (switching || !::active.isInitialized) return lastPosition
        val position = active.currentPosition
        return if (active.playbackState == Player.STATE_IDLE && position <= 0) lastPosition else position
    }
    val duration get() = if (::active.isInitialized) active.duration else 0L
    val bufferedPosition get() = if (::active.isInitialized) active.bufferedPosition else 0L
    val isCurrentMediaItemSeekable get() = ::active.isInitialized && active.isCurrentMediaItemSeekable
    val playWhenReady get() = requestedPlay
    val playbackState get() = if (::active.isInitialized) active.playbackState else Player.STATE_IDLE
    val isPlaying get() = ::active.isInitialized && active.isPlaying
    val speed get() = tempSpeed ?: prefs.getFloat("speed", 1f)
    val savedSpeed get() = prefs.getFloat("speed", 1f)
    val longPressSpeed get() = settings.getInt("longPressSpeed", 20) / 10f
    val audioBoostDb get() = settings.getInt("audioBoostDb", 0)
    fun seekStep(forward: Boolean) = settings.jumpSeconds(forward) * 1000L
    val subtitleConversion get() = prefs.getString("chineseSubs", "保留原文")
    val decoderPrefs = if (prefs.contains("videoDecoder") || prefs.contains("audioDecoder")) prefs else settings
    var seeked: () -> Unit = {}

    fun setTempSpeed(rate: Float?) {
        if (tempSpeed != rate) {
            tempSpeed = rate
            configure()
        }
    }

    fun play() {
        requestedPlay = true
        if (!switching) active.setPlaying(true)
    }

    fun pause() {
        requestedPlay = false
        if (!switching) active.setPlaying(false)
    }

    fun stepFrame(backward: Boolean) {
        if (released || !active.canStepFrame) return
        pause()
        active.stepFrame(backward)
    }

    fun seekTo(position: Long) {
        lastPosition = position
        if (!switching) active.seekTo(position)
        seeked()
    }

    fun start() {
        val preferred = if (kernels.size > 1) settings.getString("kernel", AUTO) else EXO
        val remembered = if (available.size > 1 && settings.getBoolean("rememberKernel", false)) prefs.getString(memoryKey, null) else null
        val selected = remembered ?: preferred
        if (selected != AUTO && selected !in available) notice("此媒体使用 ExoPlayer 播放")
        val requested = available.firstOrNull { it == selected } ?: EXO
        val usable = if (isCooling(requested)) available.firstOrNull { !isCooling(it) } ?: requested else requested
        if (usable != requested) notice("$requested 暂时冷却，改用 $usable")
        switchTo(usable)
    }

    private fun notice(message: String) = Toast.makeText(surface.context, message, Toast.LENGTH_LONG).show()

    private fun kernelKey(name: String) = name.lowercase().replace(Regex("[^a-z0-9]+"), "-")

    private fun remainingCooldown(name: String): Long {
        val key = kernelKey(name)
        val until = prefs.getLong("kernel-cooldown-$key", 0L)
        if (until <= 0L) return 0L
        val remaining = until - System.currentTimeMillis()
        if (remaining <= 0L) {
            prefs.edit().remove("kernel-cooldown-$key").remove("kernel-failures-$key").apply()
        }
        return remaining.coerceAtLeast(0L)
    }

    private fun isCooling(name: String) = remainingCooldown(name) > 0

    fun kernelHealth(name: String): String? {
        val remaining = remainingCooldown(name)
        if (remaining > 0) return "冷却剩余 ${(remaining + 59_999) / 60_000} 分钟"
        val failures = prefs.getInt("kernel-failures-${kernelKey(name)}", 0)
        return if (failures > 0) "连续起播失败 $failures 次" else null
    }

    private fun recordFailure(name: String): Boolean {
        val key = kernelKey(name)
        val failures = prefs.getInt("kernel-failures-$key", 0) + 1
        val editor = prefs.edit().putInt("kernel-failures-$key", failures)
        if (failures >= 2) editor.putLong("kernel-cooldown-$key", System.currentTimeMillis() + kernelCooldownMs)
        editor.apply()
        return failures >= 2
    }

    private fun clearFailures(name: String) {
        val key = kernelKey(name)
        prefs.edit().remove("kernel-failures-$key").remove("kernel-cooldown-$key").apply()
    }

    fun menu(choices: (String, List<Pair<String, () -> Unit>>) -> Unit) {
        val title = if (available.size == 1) "当前流仅支持 ExoPlayer" else "切换播放内核"
        choices(title, available.map { name ->
            val label = if (name == active.name) "✓  $name" else name
            (label + kernelHealth(name)?.let { " · $it" }.orEmpty()) to {
                if (!released && name != active.name) {
                    attempted.clear()
                    rememberOnReady = true
                    switchTo(name)
                }
            }
        })
    }

    private fun switchTo(name: String, retry: Boolean = false) {
        if (switching || released) return
        tempSpeed = null
        if (!retry) {
            retriedCurrent = false
            recoveryAttempts = 0
            recoveryWindowStarted = System.currentTimeMillis()
        }
        if (::active.isInitialized) {
            lastPosition = currentPosition
            for (type in listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)) {
                val index = active.tracks(type).indexOfFirst { it.selected }
                if (index >= 0 && !(hidden && type == C.TRACK_TYPE_TEXT)) chosen[type] = index
            }
            detach { attach(name) }
        } else attach(name)
    }

    private fun attach(name: String) {
        TvDiagnostics.record("启动内核 $name")
        attempted.add(name)
        val context = surface.context
        val next = if (name == EXO) ExoKernel(context, stream, data, prefs, decoderPrefs, bluRay,
            settings.getInt("exoBufferSeconds", 0), softwareRetry)
            else createKernel(context, name, stream, data, prefs, decoderPrefs)
        active = next
        refreshRate.bind(next.videoSurfaceView)
        var nextReady = false
        next.changed = {
            refreshRate.update(next.frameRate, next.videoHeight)
            if (next.playbackState != Player.STATE_IDLE) requestedPlay = next.playWhenReady
            if (next.playbackState == Player.STATE_READY) {
                nextReady = true
                readyOnce = true
                retriedCurrent = false
                recoveryAttempts = 0
                recoveryWindowStarted = 0L
                clearFailures(name)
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
            TvDiagnostics.record("内核失败 $name")
            surface.post {
                if (!released && !switching && active === next) {
                    val cooled = if (!nextReady) recordFailure(name) else false
                    val now = System.currentTimeMillis()
                    if (recoveryWindowStarted == 0L || now - recoveryWindowStarted > recoveryWindowMs) {
                        recoveryWindowStarted = now
                        recoveryAttempts = 0
                    }
                    if (!nextReady && recoveryAttempts < recoveryBudget) {
                        recoveryAttempts++
                        retriedCurrent = true
                        notice(if (cooled) "$name 连续起播失败，已冷却 30 分钟" else "$name 起播异常，正在自动恢复（${recoveryAttempts}/$recoveryBudget）…")
                        switchTo(name, retry = true)
                    } else {
                        val fallback = available.firstOrNull { it !in attempted && !isCooling(it) }
                        if (fallback != null && settings.getBoolean("kernelFallback", true)) {
                            notice("$name · $message，切换至 $fallback")
                            rememberOnReady = true
                            switchTo(fallback)
                        } else {
                            val label = if (retriedCurrent) "$name（已自动重试 1 次）" else name
                            failed("$label · $message")
                        }
                    }
                }
            }
        }
        surface.addView(next.view, -1, -1)
        val cover = android.view.View(context).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        surface.addView(cover, -1, -1)
        val initial = lastPosition
        val deadline = android.os.SystemClock.uptimeMillis() + 4500L
        cover.post(object : Runnable {
            override fun run() {
                if (released || switching || active !== next) return
                if (!requestedPlay || next.currentPosition > initial || android.os.SystemClock.uptimeMillis() >= deadline)
                    surface.removeView(cover)
                else cover.postDelayed(this, 50L)
            }
        })
        configure()
        next.setAudioBoost(audioBoostDb)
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
            val label = chosenLabel[type] ?: prefs.getString(if (text) "text-label" else "audio-label", null)
            val remembered = label?.takeUnless { serverSelected }?.let { target ->
                tracks.indexOfFirst { it.label == target }
            }?.takeIf { it >= 0 } ?: chosenLanguage[type]?.let { target ->
                tracks.indexOfFirst { it.language?.takeUnless(String::isBlank)?.let(::trackLanguage) == target }
            }?.takeIf { it >= 0 }
            val index = remembered ?: saved?.takeIf { it in tracks.indices } ?: tracks.indexOfFirst {
                preferred != null && it.language?.let(::trackLanguage) == preferred
            }
            if (index >= 0) active.select(type, index)
        }
    }

    fun select(type: Int, index: Int) {
        chosen[type] = index
        if (index >= 0) active.tracks(type).getOrNull(index)?.let { track ->
            track.language?.takeUnless(String::isBlank)?.let { chosenLanguage[type] = trackLanguage(it) }
            chosenLabel[type] = track.label
        } else {
            chosenLanguage.remove(type)
            chosenLabel.remove(type)
        }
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

    private fun detach(done: () -> Unit) {
        switching = true
        refreshRate.bind(null)
        active.changed = {}
        active.tracksReady = {}
        active.failed = {}
        active.releaseThen {
            surface.removeAllViews()
            switching = false
            if (released) afterRelease?.invoke() else done()
            afterRelease = null
        }
    }

    fun release(done: () -> Unit) {
        released = true
        afterRelease = done
        if (!switching) detach {}
    }
}
