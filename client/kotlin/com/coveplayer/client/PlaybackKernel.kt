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
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import com.coveplayer.core.ServerError
import androidx.media3.datasource.DataSource
import androidx.media3.ui.SubtitleView
import com.coveplayer.core.Stream

internal enum class PlaybackFailure(val hint: String, val compatibility: Boolean = false) {
    NETWORK("网络连接失败，请检查网络"), DNS("无法解析服务器地址"), TIMEOUT("读取超时，请重试"),
    AUTH("登录已失效，请重新登录"), FORBIDDEN("无权播放这个资源"), MISSING("播放地址已失效，请重新加载"),
    SERVER("服务器暂时不可用"), HTTP("服务器拒绝了播放请求"), NEGOTIATION("无法获取播放地址"),
    FORMAT("当前内核不支持该媒体格式", true), INIT("解码器初始化失败", true),
    VIDEO("视频解码失败", true), AUDIO("音频解码或输出失败", true), RENDER("视频渲染失败", true),
    FIRST_FRAME("等待视频首帧超时", true), STALL("播放时间推进但画面停滞", true),
    CANCELLED("已取消播放"), PREMATURE("媒体提前结束"), UNKNOWN("播放失败，请重新加载或选择其他版本");

    val canRetryBaseLayer get() = this == FIRST_FRAME || this == VIDEO || this == FORMAT || this == INIT

    companion object {
        fun classify(error: Throwable): PlaybackFailure {
            val causes = generateSequence(error) { it.cause }
            val status = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
                ?: causes.filterIsInstance<ServerError>().firstNotNullOfOrNull { it.status }
            if (status != null) return when (status) {
                401 -> AUTH
                403 -> FORBIDDEN
                404, 410 -> MISSING
                408, 504 -> TIMEOUT
                in 500..599 -> SERVER
                else -> HTTP
            }
            for (cause in causes) when (cause) {
                is InterruptedException, is java.util.concurrent.CancellationException -> return CANCELLED
                is java.net.UnknownHostException -> return DNS
                is java.net.SocketTimeoutException, is java.util.concurrent.TimeoutException -> return TIMEOUT
                is java.net.SocketException -> return NETWORK
                is android.view.Surface.OutOfResourcesException -> return RENDER
            }
            val audio = (error as? androidx.media3.exoplayer.ExoPlaybackException)?.rendererFormat
                ?.sampleMimeType?.startsWith("audio/") == true
            return when ((error as? PlaybackException)?.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> NETWORK
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, PlaybackException.ERROR_CODE_TIMEOUT -> TIMEOUT
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> HTTP
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> if (audio) AUDIO else FORMAT
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED -> if (audio) AUDIO else INIT
                PlaybackException.ERROR_CODE_DECODING_FAILED -> if (audio) AUDIO else VIDEO
                PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED, PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> AUDIO
                else -> UNKNOWN
            }
        }
    }
}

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

@androidx.annotation.RequiresApi(23)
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
    android.os.Build.VERSION.SDK_INT >= 23 && mediaAudioOutputs().any { device ->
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
    open val outputReady get() = true
    open val isPlaying get() = playbackState == Player.STATE_READY && playWhenReady
    abstract fun start(position: Long, play: Boolean)
    abstract fun setPlaying(play: Boolean)
    open fun scrubbing(enabled: Boolean) = Unit
    abstract fun seekTo(position: Long)
    abstract fun configure(speed: Float, resize: Int, size: Float, margin: Float, color: Int)
    abstract fun tracks(type: Int): List<AudioSubtitleTrack>
    abstract fun select(type: Int, index: Int)
    open fun secondary(index: Int, show: ((String) -> Unit)? = null) = Unit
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
    open fun processing(mode: String) = Unit
    open fun setAudioBoost(db: Int) = Unit
    open fun setFastSeek(fast: Boolean) = Unit
    var changed: () -> Unit = {}
    var failed: (PlaybackFailure) -> Unit = {}
    var tracksReady: () -> Unit = {}
}

// 同一播放会话只更换画面与解码器，弹幕、外挂字幕、服务器会话和遥控器焦点由外层持有。
internal class KernelSession(
    context: Context, private val stream: Stream, private val data: DataSource.Factory,
    private val prefs: SharedPreferences, val settings: SharedPreferences,
    private val memoryKey: String, window: Window?, private val bluRay: BluRayTitle? = null
) {
    val surface = FrameLayout(context)
    private val refreshRate: PlaybackRefreshRate = PlaybackRefreshRate(window, RefreshRateMode.read(settings),
        settings.getInt("refreshPauseMs", 0)) { hold ->
        if (!released && !switching && requestedPlay && ::active.isInitialized &&
            active.playbackState != Player.STATE_ENDED && active.playbackState != Player.STATE_IDLE) {
            active.setPlaying(!hold)
        }
    }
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
    private val startup by lazy { DecoderStartup(decoderPrefs) }
    private var softwareRetry = false
    private var recoveryCause: PlaybackFailure? = null
    fun monitorFrames() {
        if (switching || released || !::active.isInitialized) return
        if (active.outputReady && active.isPlaying) startup.sample(currentPosition, speed)
        else startup.resetProgress()
        val exo = active as? ExoKernel ?: return
        exo.frameFailure(refreshRate.pending || refreshRate.holding)?.let { exo.failed(it) }
    }
    private var switching = false
    private var afterRelease: (() -> Unit)? = null
    private var lastPosition = stream.positionMs
    private var requestedPlay = true
    private var rememberOnReady = false
    private var tempSpeed: Float? = null
    private var networkRetried = false
    private var recoveryAttempts = 0
    private val recoveryBudget = 2
    private val kernelCooldownMs = 30 * 60 * 1000L
    lateinit var active: PlaybackKernel
        private set
    var changed: () -> Unit = {}
    var failed: (PlaybackFailure) -> Unit = {}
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
    // 取消片末撤销窗口时，返回是否应解除为此临时施加的暂停。
    var cancelSkip: () -> Boolean = { false }

    fun setTempSpeed(rate: Float?) {
        if (tempSpeed != rate) {
            tempSpeed = rate
            configure()
        }
    }

    fun play() {
        cancelSkip()
        requestedPlay = true
        if (!switching && !refreshRate.holding) active.setPlaying(true) else changed()
    }

    fun pause() {
        cancelSkip()
        requestedPlay = false
        if (!switching) active.setPlaying(false)
    }

    fun stepFrame(backward: Boolean) {
        if (released || !active.canStepFrame) return
        pause()
        active.stepFrame(backward)
    }

    fun scrubbing(enabled: Boolean) { if (::active.isInitialized) active.scrubbing(enabled) }

    fun seekTo(position: Long) {
        val resume = cancelSkip()
        startup.resetProgress()
        lastPosition = position
        if (!switching) active.seekTo(position)
        seeked()
        if (resume) play()
    }

    fun start(explicit: String?) {
        val preferred = if (kernels.size > 1) settings.getString("kernel", AUTO) else EXO
        val remembered = if (available.size > 1 && settings.getBoolean("rememberKernel", false)) prefs.getString(memoryKey, null) else null
        val selected = explicit ?: remembered ?: preferred
        if (selected != AUTO && selected !in available) notice("此媒体使用 ExoPlayer 播放")
        val requested = available.firstOrNull { it == selected } ?: EXO
        val usable = if (explicit == null && settings.getBoolean("kernelFallback", true) && isCooling(requested)) {
            available.firstOrNull { !isCooling(it) } ?: requested
        } else requested
        rememberOnReady = explicit != null && explicit == requested
        if (usable != requested) notice("$requested 暂时冷却，改用 $usable")
        switchTo(usable)
    }

    private fun notice(message: String) = Toast.makeText(surface.context, message, Toast.LENGTH_LONG).show()

    private fun kernelKey(name: String) = "v2-$memoryKey-$name"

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
        return if (failures > 0) "连续兼容性失败 $failures 次" else null
    }

    private fun recordFailure(name: String) {
        val key = kernelKey(name)
        val failures = prefs.getInt("kernel-failures-$key", 0) + 1
        val editor = prefs.edit().putInt("kernel-failures-$key", failures)
        if (failures >= 2) editor.putLong("kernel-cooldown-$key", System.currentTimeMillis() + kernelCooldownMs)
        editor.apply()
        if (failures >= 2) TvDiagnostics.record("$name · 本片兼容性冷却 30 分钟")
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
                    recoveryCause = null
                    softwareRetry = false
                    rememberOnReady = true
                    switchTo(name)
                }
            }
        })
    }

    private fun switchTo(name: String) {
        if (switching || released) return
        stream.activeKernel = name
        if (cancelSkip()) requestedPlay = true
        tempSpeed = null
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
        val guarded = !(name == EXO && softwareRetry) && startup.begin(context, name)
        if (guarded) notice("$name 连续两次起播未正常结束，本次优先软件解码")
        val next = if (name == EXO) ExoKernel(context, stream, data, prefs, decoderPrefs, bluRay,
            settings.getInt("exoBufferSeconds", 0), softwareRetry || guarded)
            else createKernel(context, name, stream, data, prefs, decoderPrefs, guarded)
        active = next
        refreshRate.bind(next.videoSurfaceView)
        var failurePending = false
        var confirmed = false
        next.changed = changed@{
            if (released || switching || active !== next || failurePending) return@changed
            if (!next.isPlaying) startup.resetProgress()
            if (!refreshRate.holding && next.playbackState != Player.STATE_IDLE) requestedPlay = next.playWhenReady
            refreshRate.update(next.frameRate, next.videoHeight)
            if (next.playbackState == Player.STATE_READY && next.outputReady) {
                if (!confirmed) {
                    confirmed = true
                    recoveryCause = null
                    clearFailures(name)
                    if (recoveryAttempts > 0) TvDiagnostics.record("恢复就绪 $name · 第 $recoveryAttempts 次")
                }
                lastPosition = next.currentPosition
                if (!privatePlayback && rememberOnReady && settings.getBoolean("rememberKernel", false)) {
                    prefs.edit().putString(memoryKey, name).apply()
                }
                rememberOnReady = false
            }
            changed()
        }
        next.tracksReady = { restoreTracks() }
        next.failed = failure@{ failure ->
            if (released || switching || active !== next || failurePending) return@failure
            failurePending = true
            if (cancelSkip()) requestedPlay = true
            startup.finish()
            surface.post {
                if (released || switching || active !== next) return@post
                TvDiagnostics.record("$name · $failure · 状态=${next.playbackState} 位置=$currentPosition")
                // 备用内核未出画就返回未知错误时，沿用原兼容性错误继续换核或转码。
                val reason = if (failure == PlaybackFailure.UNKNOWN) recoveryCause ?: failure else failure
                // 基础层需要重新协商原始文件地址，优先交回浏览页，避免各内核重复打开同一条 DV 流。
                if (stream.canRetryDolbyVisionBaseLayer && reason.canRetryBaseLayer) return@post failed(reason)
                val software = next is ExoKernel && !softwareRetry && !guarded && reason in setOf(PlaybackFailure.VIDEO,
                    PlaybackFailure.INIT, PlaybackFailure.FIRST_FRAME, PlaybackFailure.STALL, PlaybackFailure.RENDER)
                val transient = !networkRetried && reason in setOf(PlaybackFailure.TIMEOUT, PlaybackFailure.NETWORK)
                val canRetry = recoveryAttempts < recoveryBudget
                val fallback = if (reason.compatibility && settings.getBoolean("kernelFallback", true))
                    available.firstOrNull { it !in attempted && !isCooling(it) } else null
                if (reason.compatibility && !(software && canRetry)) recordFailure(name)
                val target = when {
                    !canRetry -> null
                    transient -> { networkRetried = true; name }
                    software -> { softwareRetry = true; name }
                    else -> fallback
                }
                if (target == null) {
                    failed(reason)
                } else {
                    if (reason.compatibility) recoveryCause = reason
                    recoveryAttempts++
                    val action = when {
                        transient -> "重新连接"
                        software -> "优先使用软件解码"
                        else -> "切换至 $target"
                    }
                    if (target != name) rememberOnReady = true
                    notice("${reason.hint}，$action（$recoveryAttempts/$recoveryBudget）")
                    switchTo(target)
                }
            }
        }
        surface.addView(next.view, -1, -1)
        val cover = android.view.View(context).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        surface.addView(cover, -1, -1)
        val deadline = android.os.SystemClock.uptimeMillis() + 4500L
        cover.post(object : Runnable {
            override fun run() {
                if (released || switching || active !== next) return
                if (!requestedPlay || next.playbackState == Player.STATE_READY && next.outputReady ||
                    android.os.SystemClock.uptimeMillis() >= deadline)
                    surface.removeView(cover)
                else cover.postDelayed(this, 50L)
            }
        })
        configure()
        next.setAudioBoost(audioBoostDb)
        next.processing(settings.getString("audioProcessing", "原始") ?: "原始")
        next.start(lastPosition, requestedPlay && !refreshRate.holding)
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
        startup.finish()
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
