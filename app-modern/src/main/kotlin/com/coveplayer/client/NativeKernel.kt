package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.media.AudioFormat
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
                          prefs: SharedPreferences, decoderPrefs: SharedPreferences, forceSoftware: Boolean): PlaybackKernel {
    if (name == EXO) return ExoKernel(context, stream, data, prefs, decoderPrefs)
    val buffer = if (name == "MPV") decoderPrefs.getInt("mpvCacheMiB", 32)
        else decoderPrefs.getInt("mdkBufferSeconds", 4) * 1000
    val passthrough = name == "MPV" && decoderPrefs.getBoolean("mpvAudioPassthrough", false)
    // Android 12L 的 x86_64 / ARM 混合模拟器上，MDK 硬解纹理重绘会在原生层崩溃。
    val mixedEmulator = android.os.Build.VERSION.SDK_INT == 32 &&
        android.os.Build.SUPPORTED_64_BIT_ABIS.firstOrNull() == "x86_64" &&
        "arm64-v8a" in android.os.Build.SUPPORTED_64_BIT_ABIS
    val decoder = if (forceSoftware) "软件优先" else decoderPrefs.nativeDecoder(name)
    val software = decoder == "软件优先"
    if (name == "MDK" && mixedEmulator && !software) {
        android.widget.Toast.makeText(context, "此模拟器的 MDK 硬解渲染不兼容，本次使用软件解码", android.widget.Toast.LENGTH_LONG).show()
    }
    return NativeKernel(context, name, stream, data, if (name == "MDK" && mixedEmulator) "软件优先" else decoder, buffer, passthrough,
        decoderPrefs.getString("mpvShader", "关闭") ?: "关闭", decoderPrefs.getString("assOverride", "原样") ?: "原样", decoderPrefs.getString("mpvOptions", "").orEmpty(),
        if (name == "MPV" && !context.reducedMemory() && !stream.live && !stream.hls &&
            !stream.discImage && !stream.discPlaylist && !stream.discDirectory &&
            stream.method in listOf("DirectPlay", "DirectStream", "WebDAV") &&
            stream.url.substringBefore(':') in listOf("http", "https") &&
            stream.url.substringBefore('?').substringAfterLast('.').lowercase() !in listOf("m3u8", "mpd", "iso", "mpls"))
            decoderPrefs.getInt("mpvLanes", 0) else 0)
}

internal object NativeBridge {
    init {
        System.loadLibrary("mpv")
        System.loadLibrary("mdk")
        System.loadLibrary("cove")
    }

    external fun open(useMpv: Boolean, surface: Surface, width: Int, height: Int, source: String,
                      position: Long, play: Boolean, software: Boolean, zeroCopy: Boolean, buffer: Int,
                      configDir: String, cacheDir: String, passthrough: String, shaders: String, options: String): Long
    external fun processing(handle: Long, mode: Int): Boolean
    external fun videoInfo(handle: Long): String
    external fun close(handle: Long)
    external fun poll(handle: Long, result: LongArray)
    external fun play(handle: Long, play: Boolean)
    external fun seek(handle: Long, position: Long): Boolean
    external fun stepFrame(handle: Long, backward: Boolean): Boolean
    external fun configure(handle: Long, speed: Float, aspect: Int, scale: Float, margin: Int, color: Int)
    external fun tracks(handle: Long, audio: Boolean): Array<String>
    external fun details(handle: Long): String
    external fun setDelay(handle: Long, audio: Boolean, delayMs: Long)
    external fun resize(handle: Long, width: Int, height: Int)
    external fun secondaryText(handle: Long): ByteArray
    external fun subtitleOption(handle: Long, index: Int, mode: String): Boolean
    external fun select(handle: Long, audio: Boolean, index: Int): Boolean
}

@Suppress("DEPRECATION")
private class NativeKernel(context: Context, name: String, private val stream: Stream,
                           private val data: DataSource.Factory, private val decoder: String, private val buffer: Int,
                           private val passthroughRequested: Boolean, private val shader: String, private var assMode: String, private val options: String, private val lanes: Int) :
    PlaybackKernel(name), SurfaceHolder.Callback {
    override val view = SurfaceView(context)
    override val videoSurfaceView get() = view
    override var frameRate = 0f
        private set
    override var videoHeight = 0
        private set
    override var currentPosition = 0L
    override var duration = 0L
    override var videoTags = emptyList<String>()
    override var bufferedPosition = 0L
    override var playbackState = Player.STATE_IDLE
    override var playWhenReady = false
    override val isCurrentMediaItemSeekable get() = duration > 0 && playbackState == Player.STATE_READY
    override val supportsAudioDelay get() = name == "MPV" && passthroughCodecs.isEmpty()
    override val supportsEmbeddedSubtitleDelay = name == "MPV"
    override val canStepFrame get() = name == "MPV" && isCurrentMediaItemSeekable && activeSurface != null && videoHeight > 0
    @Volatile override var audioDelayMs = 0L
        private set
    @Volatile override var embeddedSubtitleDelayMs = 0L
        private set
    @Volatile private var runtimeDetails = ""
    override val outputReady get() = videoHeight == 0 || lastFrame > 0L
    private var lastFrame = 0L
    private var frozenSince = 0L
    private var pollCount = 0
    private var activeSurface: Surface? = null
    private val audio = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var passthroughCodecs = supportedPassthroughCodecs()
    private val audioDeviceCallback = if (android.os.Build.VERSION.SDK_INT >= 23) {
        object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out android.media.AudioDeviceInfo>) = updateAudioOutput()
            override fun onAudioDevicesRemoved(removedDevices: Array<out android.media.AudioDeviceInfo>) = updateAudioOutput()
        }
    } else null
    private val focus = AudioManager.OnAudioFocusChangeListener { if (it < 0 && playWhenReady) setPlaying(false) }
    private val thread = HandlerThread("Cove-$name").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val available = mutableMapOf<Int, List<AudioSubtitleTrack>>()
    private val selectedTracks = mutableMapOf<Int, Int>()
    @Volatile private var generation = 0
    private var applyStyle: (Long) -> Unit = {}
    private var pendingSeek: Long? = null
    private var lastReady = 0L

    // 句柄和文件服务只由播放线程读写，界面回调按 Surface 代次丢弃过期结果。
    private var handle = 0L
    @Volatile private var relay: MediaRelay? = null

    private fun supportedPassthroughCodecs(): String {
        if (!passthroughRequested || android.os.Build.VERSION.SDK_INT < 24) return ""
        val supported = audio.mediaAudioOutputs().asSequence()
            .filter { it.digitalAudioOutput() }
            .flatMap { it.encodings.asSequence() }
            .toSet()
        return buildList {
            if (AudioFormat.ENCODING_AC3 in supported) add("ac3")
            if (AudioFormat.ENCODING_E_AC3 in supported || AudioFormat.ENCODING_E_AC3_JOC in supported) add("eac3")
            if (AudioFormat.ENCODING_DTS_HD in supported) add("dts-hd")
            else if (AudioFormat.ENCODING_DTS in supported) add("dts")
            if (AudioFormat.ENCODING_DOLBY_TRUEHD in supported) add("truehd")
        }.joinToString(",")
    }

    private fun updateAudioOutput() {
        val codecs = supportedPassthroughCodecs()
        if (codecs != passthroughCodecs) {
            passthroughCodecs = codecs
            if (activeSurface != null && playbackState != Player.STATE_ENDED) {
                val bounds = view.holder.surfaceFrame
                if (bounds.width() > 0 && bounds.height() > 0) openSurface(view.holder.surface, bounds.width(), bounds.height())
            }
        }
        changed()
    }

    override fun start(position: Long, play: Boolean) {
        if (android.os.Build.VERSION.SDK_INT >= 23) audioDeviceCallback?.let { audio.registerAudioDeviceCallback(it, null) }
        currentPosition = position
        playbackState = Player.STATE_BUFFERING
        setPlaying(play)
        view.holder.addCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val surface = holder.surface
        if (activeSurface === surface) {
            val owner = generation
            worker.post { if (owner == generation && handle != 0L) NativeBridge.resize(handle, width, height) }
            return
        }
        openSurface(surface, width, height)
    }

    private fun openSurface(surface: Surface, width: Int, height: Int) {
        stopSurface()
        activeSurface = surface
        lastFrame = 0L
        frozenSince = 0L
        val owner = generation
        pendingSeek = null
        val position = currentPosition
        val play = playWhenReady
        val codecs = passthroughCodecs
        val style = applyStyle
        val aDelay = if (codecs.isEmpty()) audioDelayMs else 0
        val sDelay = embeddedSubtitleDelayMs
        playbackState = Player.STATE_BUFFERING
        changed()
        lastReady = SystemClock.elapsedRealtime()
        worker.post {
            try {
                if (owner != generation) return@post
                val (configDir, cacheDir) = if (name == "MPV") prepareMpvDirs(view.context) else "" to ""
                val file = MediaRelay(data, stream.url, lanes)
                relay = file
                val shaders = if (name == "MPV") shaderPaths() else ""
                val zeroCopy = decoder == MPV_ZERO_COPY && shaders.isEmpty()
                if (name == "MPV") {
                    val hwdec = when {
                        decoder == "软件优先" -> "no"
                        zeroCopy -> "mediacodec,mediacodec-copy"
                        else -> "mediacodec-copy"
                    }
                    TvDiagnostics.record("MPV · $decoder · hwdec=$hwdec")
                }
                if (owner != generation) return@post
                if (!surface.isValid) {
                    main.post { if (owner == generation) failed(PlaybackFailure.RENDER) }
                    return@post
                }
                handle = NativeBridge.open(name == "MPV", surface, width, height, file.url, position, play,
                    decoder == "软件优先", zeroCopy, buffer, configDir, cacheDir, codecs, shaders, options)
                if (handle != 0L) {
                    style(handle)
                    if (name == "MPV") applyProcessing()
                    if (aDelay != 0L) NativeBridge.setDelay(handle, true, aDelay)
                    if (sDelay != 0L) NativeBridge.setDelay(handle, false, sDelay)
                }
                val opened = handle != 0L
                main.post {
                    if (owner == generation) {
                        if (opened) {
                            if (name == "MPV") assOverride(assMode)
                            poll(true)
                        } else failed(relay?.upstreamFailure ?: PlaybackFailure.UNKNOWN)
                    }
                }
            } catch (_: LinkageError) {
                main.post { if (owner == generation) failed(PlaybackFailure.INIT) }
            } catch (error: IOException) {
                main.post { if (owner == generation) failed(PlaybackFailure.classify(error)) }
            }
        }
    }

    private fun poll(initial: Boolean) {
        val owner = generation
        val showSecond = secondaryOutput
        val preferredTracks = if (initial) selectedTracks.toMap() else emptyMap()
        worker.post {
            val result = LongArray(5)
            NativeBridge.poll(handle, result)
            val ready = result[0] == 1L
            val caption = if (ready && showSecond != null) NativeBridge.secondaryText(handle).toString(Charsets.UTF_8) else ""
            if (ready && (initial || pollCount++ % 5 == 0)) {
                runtimeDetails = NativeBridge.details(handle)
            }
            val tags = if (initial && ready) NativeBridge.videoInfo(handle).split('|').filter { it.isNotBlank() }
                else emptyList()
            val tracks = if (initial && ready) listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT).associateWith { type ->
                val audioTrack = type == C.TRACK_TYPE_AUDIO
                val labels = NativeBridge.tracks(handle, audioTrack).toList().chunked(3)
                val selected = preferredTracks[type]?.takeIf { it in labels.indices || !audioTrack && it == -1 }
                    ?: if (audioTrack && labels.isNotEmpty()) 0 else -1
                if (labels.isNotEmpty() && !NativeBridge.select(handle, audioTrack, selected)) {
                    main.post { if (owner == generation) failed(PlaybackFailure.UNKNOWN) }
                    return@post
                }
                labels.mapIndexed { index, parts ->
                    val language = parts.getOrNull(0).orEmpty()
                    val title = parts.getOrNull(1).orEmpty()
                    val codec = parts.getOrNull(2).orEmpty()
                    val text = listOf(title, language, codec).filter { it.isNotBlank() }.distinct().joinToString(" · ")
                    AudioSubtitleTrack(text, language.ifBlank { null }, index == selected)
                }
            } else emptyMap()
            main.post update@{
                if (owner != generation) return@update
                val now = SystemClock.elapsedRealtime()
                if (secondaryOutput === showSecond) showSecond?.invoke(caption)
                val before = playbackState
                val hadFrame = lastFrame > 0L
                when (result[0]) {
                    -3L -> {
                        TvDiagnostics.record("MPV · 起播失败 code=${result[1]}")
                        return@update failed(relay?.upstreamFailure ?: PlaybackFailure.INIT)
                    }
                    -2L -> {
                        TvDiagnostics.record("MPV · 存在视频轨但未建立视频输出 code=${result[1]}")
                        return@update failed(PlaybackFailure.RENDER)
                    }
                    -1L -> {
                        if (name == "MPV") TvDiagnostics.record("MPV · 播放失败 code=${result[1]}")
                        return@update failed(relay?.upstreamFailure ?: PlaybackFailure.UNKNOWN)
                    }
                    2L -> {
                        if (duration > 0) currentPosition = duration
                        playbackState = Player.STATE_ENDED
                        return@update changed()
                    }
                    1L -> {
                        lastReady = now
                        playbackState = Player.STATE_READY
                        duration = result[2]
                        // 有视频轨道且时钟推进时，从首帧开始监测，包括帧计数始终为零的情况。
                        if (!initial && before == Player.STATE_READY && playWhenReady && pendingSeek == null &&
                            result[1] - currentPosition in 1..4000 && videoHeight > 0 && result[4] == lastFrame) {
                            if (frozenSince == 0L) frozenSince = now
                            if (now - frozenSince >= 10000) {
                                TvDiagnostics.record("$name · 画面停滞 帧=$lastFrame 进度增量=${result[1] - currentPosition} ms")
                                return@update failed(if (lastFrame == 0L) PlaybackFailure.FIRST_FRAME else PlaybackFailure.STALL)
                            }
                        } else frozenSince = 0L
                        lastFrame = result[4]
                        currentPosition = pendingSeek ?: result[1].coerceAtLeast(0)
                        bufferedPosition = currentPosition + result[3].coerceAtLeast(0)
                        if (initial) {
                            videoTags = tags
                            frameRate = tags.firstOrNull { it.endsWith(" FPS") }
                                ?.substringBefore(" FPS")?.toFloatOrNull() ?: 0f
                            videoHeight = tags.firstOrNull { it.endsWith('P') }?.dropLast(1)?.toIntOrNull() ?: 0
                            available.putAll(tracks)
                            tracksReady()
                            if (secondaryIndex >= 0) {
                                val track = tracks(C.TRACK_TYPE_TEXT).getOrNull(secondaryIndex)
                                if (track != null && !track.selected) updateSubtitle(secondaryIndex, "")
                                else secondary(-1)
                            }
                        }
                        pendingSeek?.let { seekTo(it) }
                    }
                    else -> {
                        if (now - lastReady > 30000) return@update failed(relay?.upstreamFailure ?: PlaybackFailure.TIMEOUT)
                        playbackState = Player.STATE_BUFFERING
                    }
                }
                if (before != playbackState || initial && ready || !hadFrame && lastFrame > 0L) changed()
                main.postDelayed({ if (owner == generation) poll(initial && !ready) }, 200)
            }
        }
    }

    override fun setPlaying(play: Boolean) {
        if (!play) frozenSince = 0L
        playWhenReady = play && audio.requestAudioFocus(focus, AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!play) audio.abandonAudioFocus(focus)
        if (play && !playWhenReady) android.widget.Toast.makeText(view.context, "未获得音频焦点，已暂停",
            android.widget.Toast.LENGTH_SHORT).show()
        val requested = playWhenReady
        worker.post { if (handle != 0L) NativeBridge.play(handle, requested) }
        changed()
    }

    override fun stepFrame(backward: Boolean) {
        if (!canStepFrame) return
        val owner = generation
        worker.post {
            if (handle == 0L || !NativeBridge.stepFrame(handle, backward)) main.post {
                if (owner == generation) android.widget.Toast.makeText(view.context, "无法逐帧播放",
                    android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun seekTo(position: Long) {
        relay?.cancelWindow()
        frozenSince = 0L
        currentPosition = position
        if (playbackState != Player.STATE_READY) {
            pendingSeek = position
            return
        }
        pendingSeek = null
        val owner = generation
        worker.post {
            if (!NativeBridge.seek(handle, position)) main.post { if (owner == generation) failed(PlaybackFailure.UNKNOWN) }
        }
    }

    @Volatile private var audioMode = 0
    override fun processing(mode: String) {
        if (name != "MPV") return
        audioMode = when (mode) { "人声清晰" -> 1; "夜间动态压缩" -> 2; else -> 0 }
        worker.post { if (handle != 0L) applyProcessing() }
    }

    private fun applyProcessing() {
        val bypass = passthroughCodecs.isNotEmpty()
        val ok = NativeBridge.processing(handle, if (bypass) 0 else audioMode)
        if (!ok || bypass && audioMode != 0) main.post {
            android.widget.Toast.makeText(view.context, if (ok) "音频直通时已旁路音频处理" else "MPV 无法应用音频滤镜",
                android.widget.Toast.LENGTH_SHORT).show()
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

    private var secondaryIndex = -1
    private var secondaryOutput: ((String) -> Unit)? = null
    override fun secondary(index: Int, show: ((String) -> Unit)?) {
        if (name != "MPV") return
        secondaryOutput?.invoke("")
        secondaryIndex = index
        secondaryOutput = show
        updateSubtitle(index, "")
    }
    override fun assOverride(mode: String) {
        assMode = mode
        updateSubtitle(-1, when (mode) { "仅缩放" -> "scale"; "强制覆盖" -> "force"; "剥离特效" -> "strip"; else -> "no" })
    }
    private fun updateSubtitle(index: Int, mode: String) {
        val owner = generation
        worker.post {
            if (handle != 0L && !NativeBridge.subtitleOption(handle, index, mode)) main.post {
                if (generation == owner) android.widget.Toast.makeText(view.context, "当前 MPV 不支持该字幕设置", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun select(type: Int, index: Int) {
        val tracks = tracks(type)
        if (tracks.isEmpty() || index >= tracks.size || index < if (type == C.TRACK_TYPE_AUDIO) 0 else -1) return
        selectedTracks[type] = index
        available[type] = tracks.mapIndexed { i, track -> track.copy(selected = i == index) }
        val owner = generation
        worker.post {
            if (handle != 0L && !NativeBridge.select(handle, type == C.TRACK_TYPE_AUDIO, index)) {
                main.post { if (owner == generation) failed(PlaybackFailure.UNKNOWN) }
            }
        }
    }

    override fun setAudioDelay(delayMs: Long) {
        if (!supportsAudioDelay) return
        audioDelayMs = delayMs
        worker.post { if (handle != 0L) NativeBridge.setDelay(handle, true, delayMs) }
    }

    override fun setEmbeddedSubtitleDelay(delayMs: Long) {
        if (!supportsEmbeddedSubtitleDelay) return
        embeddedSubtitleDelayMs = delayMs
        worker.post { if (handle != 0L) NativeBridge.setDelay(handle, false, delayMs) }
    }

    override fun osdInfo() = runtimeDetails.lineSequence().filter { line ->
        line.startsWith("视频") || line.startsWith("音频") || line.startsWith("解码后色彩")
    }.take(6).joinToString("\n").ifBlank { super.osdInfo() }.let { "媒体与解码信息\n$it" + if (name == "MPV") "\n拉流 · ${relay?.status ?: "单路"}" else "" }

    override fun details() = buildString {
        if (name == "MPV") appendLine("拉流 · ${relay?.status ?: "单路"}")
        appendLine("音频输出   ${audioOutputStatus()}")
        appendLine("隧道播放   关闭")
        if (name == "MDK") appendLine("音频直通   未接入 · 普通解码")
        appendLine("视频解码偏好   $decoder")
        if (runtimeDetails.isNotBlank()) append(runtimeDetails)
        else tracks(C.TRACK_TYPE_AUDIO).find { it.selected }?.let { appendLine("音频   ${it.label}") }
    }

    private fun audioOutputStatus(): String {
        return describeAudioOutput(audio)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopSurface(sync = true)
        if (playbackState != Player.STATE_ENDED) {
            playbackState = Player.STATE_BUFFERING
            changed()
        }
    }

    private fun shaderPaths(): String {
        if (shader == "关闭") return ""
        val size = if (shader.endsWith("画质")) "VL" else "M"
        val files = when (shader) {
            "FSR 1.0" -> listOf("FSR")
            "自适应锐化" -> listOf("adaptive-sharpen")
            else -> buildList {
                add("Anime4K_Clamp_Highlights")
                when (shader.substringBefore(" ·")) {
                    "Anime4K A" -> add("Anime4K_Restore_CNN_$size")
                    "Anime4K B" -> add("Anime4K_Restore_CNN_Soft_$size")
                }
                add(if (shader.startsWith("Anime4K C")) "Anime4K_Upscale_Denoise_CNN_x2_$size" else "Anime4K_Upscale_CNN_x2_$size")
            }
        }
        val dir = java.io.File(view.context.cacheDir, "glsl").apply { mkdirs() }
        return files.joinToString(":") { file ->
            val dest = java.io.File(dir, "$file.glsl")
            view.context.assets.open("shaders/${dest.name}").use { src -> dest.outputStream().use { src.copyTo(it) } }
            dest.absolutePath
        }
    }

    private fun prepareMpvDirs(context: Context): Pair<String, String> = runCatching {
        val base = context.applicationContext.cacheDir
        val configDir = java.io.File(base, "mpv").apply { mkdirs() }
        val shaderDir = java.io.File(base, "mpv-shaders").apply { mkdirs() }
        val fontCacheDir = java.io.File(base, "mpv-fontcache").apply { mkdirs() }
        val uploadedFonts = java.io.File(context.applicationContext.filesDir, "subtitle-fonts")
        val fontsConf = java.io.File(configDir, "fonts.conf")
        if (!fontsConf.exists() || !fontsConf.readText().contains(uploadedFonts.absolutePath)) {
            fontsConf.writeText(
                """<?xml version="1.0"?>
<!DOCTYPE fontconfig SYSTEM "fonts.dtd">
<fontconfig>
    <dir>/system/fonts/</dir>
    <dir>/product/fonts/</dir>
    <dir>/system/product/fonts/</dir>
    <dir>${uploadedFonts.absolutePath}</dir>
    <cachedir>${fontCacheDir.absolutePath}</cachedir>
    <alias>
        <family>sans-serif</family>
        <prefer>
            <family>Roboto</family>
            <family>Noto Sans CJK SC</family>
            <family>Noto Sans</family>
        </prefer>
    </alias>
</fontconfig>
"""
            )
        }
        configDir.absolutePath to shaderDir.absolutePath
    }.getOrDefault("" to "")

    private fun stopSurface(sync: Boolean = false) {
        generation++
        secondaryOutput?.invoke("")
        activeSurface = null
        runtimeDetails = ""
        pollCount = 0
        available.clear()
        if (sync) {
            val latch = java.util.concurrent.CountDownLatch(1)
            val posted = worker.post {
                try {
                    relay?.close()
                    relay = null
                    if (handle != 0L) NativeBridge.close(handle)
                    handle = 0L
                } finally {
                    latch.countDown()
                }
            }
            if (posted) {
                try {
                    latch.await(1500L, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        } else {
            worker.post {
                relay?.close()
                relay = null
                if (handle != 0L) NativeBridge.close(handle)
                handle = 0L
            }
        }
    }

    override fun release() = releaseThen {}

    override fun releaseThen(done: () -> Unit) {
        view.holder.removeCallback(this)
        if (android.os.Build.VERSION.SDK_INT >= 23) audioDeviceCallback?.let { audio.unregisterAudioDeviceCallback(it) }
        audio.abandonAudioFocus(focus)
        stopSurface()
        secondaryOutput = null
        worker.post { main.post { done() } }
        thread.quitSafely()
    }
}
