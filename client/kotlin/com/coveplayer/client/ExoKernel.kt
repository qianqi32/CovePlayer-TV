package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.media.AudioDeviceInfo
import android.media.AudioDeviceCallback
import android.view.SurfaceView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.ui.PlayerView
import com.coveplayer.core.Stream

internal data class ExoAudioOutput(val passthrough: Boolean, val tunneling: Boolean)

internal open class FilteredAudioSink(sink: AudioSink, private val pcmOnly: () -> Boolean) : ForwardingAudioSink(sink) {
    override fun supportsFormat(format: Format) = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun getFormatSupport(format: Format): Int =
        if (pcmOnly() && format.sampleMimeType != MimeTypes.AUDIO_RAW) AudioSink.SINK_FORMAT_UNSUPPORTED
        else super.getFormatSupport(format)
}

internal class ExoKernel(context: Context, private val stream: Stream, private val data: DataSource.Factory,
                         private val prefs: SharedPreferences, private val decoderPrefs: SharedPreferences,
                         private val bluRay: BluRayTitle? = null,
                         bufferSeconds: Int = 0, forceSoftware: Boolean = false) : PlaybackKernel(EXO) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val lowMemory = context.reducedMemory()
    private val bufferMaxMs = when {
        bufferSeconds in 6..60 -> bufferSeconds * 1000
        lowMemory -> 18_000
        else -> null
    }
    private val texture = decoderPrefs.getString("exoSurface", null) == TEXTURE_VIEW
    private val tunnelRequested = !texture && !forceSoftware && decoderPrefs.getBoolean("audioPassthrough", false)
    // 隧道播放需要编码音频输出设备。功放或 HDMI 断开时直接退回普通解码，
    // 避免 ExoPlayer 继续向不存在的隧道输出提交音频轨道。
    private var tunnelFailed = false
    @Volatile private var tunnelPlayback = tunnelRequested && audioManager.hasEncodedAudioOutput()
    private var requestedSpeed = 1f
    private var audioOutput: ExoAudioOutput? = null
    private val restrictAudioProcessing get() = tunnelPlayback || audioOutput?.passthrough == true
    private val audioDeviceCallback = if (android.os.Build.VERSION.SDK_INT >= 23) {
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                updateTunnelOutput(false)
            }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                updateTunnelOutput(true)
            }
        }
    } else null

    private fun updateTunnelOutput(showFallback: Boolean) {
        val available = tunnelRequested && !tunnelFailed && audioManager.hasEncodedAudioOutput()
        if (available == tunnelPlayback) {
            changed()
            return
        }
        tunnelPlayback = available
        trackSelector.setParameters(
            trackSelector.buildUponParameters().setTunnelingEnabled(available).build()
        )
        updateAudioProcessing()
        if (!available && showFallback) {
            android.widget.Toast.makeText(view.context, "音频输出已断开，已切换普通解码",
                android.widget.Toast.LENGTH_SHORT).show()
        }
        changed()
    }

    private fun updateAudioProcessing() {
        player.setPlaybackSpeed(if (restrictAudioProcessing) 1f else requestedSpeed)
        refreshProcessing()
        if (restrictAudioProcessing) {
            runCatching { enhancer?.release() }
            enhancer = null
        } else {
            applyAudioBoost()
        }
    }
    private val player: ExoPlayer
    private lateinit var trackSelector: androidx.media3.exoplayer.trackselection.DefaultTrackSelector
    // 只有所有片段都有可信 IN/OUT 时才启用整标题时间线，避免缺少 CLPI 时把未知时长折算成负偏移。
    private val segmentOffsets = bluRay?.segments?.takeIf { segments ->
        segments.isNotEmpty() && segments.all { it.endUs != null && it.endUs!! > it.startUs }
    }?.let { segments ->
        segments.runningFold(0L) { total, segment -> total + (segment.endUs!! - segment.startUs) }
            .map { it / 1000 }
    }.orEmpty()
    private val titleDuration = segmentOffsets.lastOrNull()?.takeIf { it > 0 }
    override val view = (if (texture) {
        android.view.LayoutInflater.from(context).inflate(texturePlayerLayout, null) as PlayerView
    } else PlayerView(context)).apply {
        useController = false
        setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
    }
    override val subtitles get() = view.subtitleView
    override val videoSurfaceView get() = view.videoSurfaceView as? SurfaceView
    override val frameRate get() = player.videoFormat?.frameRate ?: 0f
    override val videoHeight get() = player.videoFormat?.height?.coerceAtLeast(0) ?: 0
    override val currentPosition get() = titlePosition(player.currentPosition)
    override val duration get() = titleDuration ?: player.duration
    override val bufferedPosition get() = titlePosition(player.bufferedPosition)
    override val playbackState get() = player.playbackState
    override val playWhenReady get() = player.playWhenReady
    override val isPlaying get() = player.isPlaying
    override val isCurrentMediaItemSeekable get() = player.isCurrentMediaItemSeekable
    override val supportsAudioBoost get() = android.os.Build.VERSION.SDK_INT >= 19 && !restrictAudioProcessing
    override var audioBoostDb = 0
        private set
    private var audioSessionId = C.AUDIO_SESSION_ID_UNSET
    private var enhancer: android.media.audiofx.LoudnessEnhancer? = null

    private fun titlePosition(position: Long): Long {
        if (titleDuration == null) return position
        val index = player.currentMediaItemIndex.coerceIn(0, segmentOffsets.lastIndex - 1)
        return (segmentOffsets[index] + position).coerceIn(segmentOffsets[index], segmentOffsets[index + 1])
    }

    private fun segmentAt(position: Long): Pair<Int, Long> {
        val at = position.coerceIn(0, checkNotNull(titleDuration))
        val index = segmentOffsets.indexOfLast { it <= at }.coerceAtMost(segmentOffsets.lastIndex - 1)
        return index to at - segmentOffsets[index]
    }

    init {
        val videoDecoder = if (forceSoftware) "软件优先" else decoderPrefs.getString("videoDecoder", "自动")
        val audioDecoder = decoderPrefs.getString("audioDecoder", "自动")
        val factory = renderers(context, audioDecoder == "软件优先", { tunnelPlayback }, ::reportAudioOutput)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector { mime, secure, tunneling ->
                val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
                val preference = if (mime.startsWith("audio/")) audioDecoder else videoDecoder
                when (preference) {
                    "硬件优先" -> codecs.sortedByDescending { it.hardwareAccelerated }
                    "软件优先" -> codecs.sortedBy { it.hardwareAccelerated }
                    else -> codecs
                }
            }
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
        bufferMaxMs?.let { loadControl.setBufferDurationsMs(6000, it, 1500, 3000) }
        if (lowMemory) {
            loadControl.setTargetBufferBytes(16 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
        }
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        trackSelector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context).apply {
            setParameters(buildUponParameters().setTunnelingEnabled(tunnelPlayback).build())
        }
        player = ExoPlayer.Builder(context, factory)
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl.build())
            .setMediaSourceFactory(mediaSources(data, stream.dolbyVisionBaseLayer))
            .setAudioAttributes(audioAttrs, true)
            .build()
        TvDiagnostics.record("Exo 渲染视图 · ${view.videoSurfaceView?.javaClass?.simpleName}")
        view.player = player
    }

    private var lastFrames = -1
    private var lastFramePosition = 0L
    private var lastSample = 0L
    private var frozenSince = 0L
    private val frameSurface = object : android.view.SurfaceHolder.Callback {
        override fun surfaceCreated(holder: android.view.SurfaceHolder) { lastFrames = -1 }
        override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) { lastFrames = -1 }
        override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {
            firstVideoFrameRendered = false
            lastFrames = -1
        }
    }
    private val createdAt = android.os.SystemClock.elapsedRealtime()
    private val hasVideoTrack get() = player.currentTracks.containsType(C.TRACK_TYPE_VIDEO)
    private val videoSelected get() = player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
    override val outputReady get() = playbackState == Player.STATE_READY && player.currentTracks.groups.isNotEmpty() &&
        (!hasVideoTrack || videoSelected && firstVideoFrameRendered)

    private var rejectedVideo = false
    private fun checkVideoSelection() {
        if (rejectedVideo || playbackState != Player.STATE_READY || !hasVideoTrack || videoSelected ||
            C.TRACK_TYPE_VIDEO in player.trackSelectionParameters.disabledTrackTypes) return
        rejectedVideo = true
        for (group in player.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                TvDiagnostics.record("Exo 视频未选中 · ${format.sampleMimeType} ${format.codecs} " +
                    "${format.width}×${format.height} support=${group.getTrackSupport(i)}")
            }
        }
        failed(PlaybackFailure.FORMAT)
    }

    fun frameFailure(switchingDisplay: Boolean): PlaybackFailure? {
        val surface = view.videoSurfaceView
        val available = when (surface) {
            is SurfaceView -> surface.holder.surface.isValid
            is android.view.TextureView -> surface.isAvailable
            else -> false
        }
        if (switchingDisplay || !isPlaying || !available || surface?.isShown != true || !view.hasWindowFocus() ||
            !videoSelected || tunnelPlayback && firstVideoFrameRendered) {
            lastFrames = -1
            return null
        }
        // 首帧只认渲染回调。某些固件即使没有创建视频解码器，音频时钟也会一直推进。
        val counters = player.videoDecoderCounters
        counters?.ensureUpdated()
        val frames = if (firstVideoFrameRendered) counters?.renderedOutputBufferCount ?: 0 else 0
        val now = android.os.SystemClock.elapsedRealtime()
        val at = currentPosition
        val delta = at - lastFramePosition
        if (frames != lastFrames || now - lastSample !in 1..1500 ||
            delta !in 1..5000 || (frames == 0 && firstVideoFrameRendered)) frozenSince = now
        lastFrames = frames
        lastFramePosition = at
        lastSample = now
        val timeout = if (firstVideoFrameRendered) 10000L else 8000L
        if (now - frozenSince < timeout) return null
        val failure = if (firstVideoFrameRendered) PlaybackFailure.STALL else PlaybackFailure.FIRST_FRAME
        val format = player.videoFormat
        TvDiagnostics.record("Exo $failure · $videoDecoder ${format?.sampleMimeType} ${format?.width}×${format?.height} " +
            "帧=$frames 进度增量=$delta ms 状态=$playbackState")
        if (tunnelPlayback) {
            val position = player.currentPosition
            val index = player.currentMediaItemIndex
            lastFrames = -1
            tunnelFailed = true
            player.stop()
            updateTunnelOutput(false)
            player.seekTo(index, position)
            player.prepare()
            val message = "隧道播放无画面，已自动切换普通解码"
            TvDiagnostics.record("Exo $message · 位置=$at")
            android.widget.Toast.makeText(view.context, message, android.widget.Toast.LENGTH_SHORT).show()
            return null
        }
        return failure
    }

    private var videoDecoder: String? = null
    private var firstVideoFrameRendered = false
    @Volatile private var decoderColorTransfer: Int? = null
    private var audioDecoder: String? = null

    init {
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            audioDeviceCallback?.let { audioManager.registerAudioDeviceCallback(it, null) }
        }
        videoSurfaceView?.holder?.addCallback(frameSurface)
        player.setVideoFrameMetadataListener { _, _, _, mediaFormat ->
            decoderColorTransfer = mediaFormat?.let {
                if (it.containsKey(android.media.MediaFormat.KEY_COLOR_TRANSFER))
                    it.getInteger(android.media.MediaFormat.KEY_COLOR_TRANSFER) else null
            }
        }
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                if (view.player !== player) return
                firstVideoFrameRendered = true
                lastFrames = -1
                TvDiagnostics.record("Exo 首帧 ${android.os.SystemClock.elapsedRealtime() - createdAt} ms · $videoDecoder")
                changed()
            }


            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                                   initializedTimestampMs: Long, initializationDurationMs: Long) {
                lastFrames = -1
                videoDecoder = decoderName
            }

            override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                                   initializedTimestampMs: Long, initializationDurationMs: Long) {
                audioDecoder = decoderName
            }

            override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                if (videoDecoder == decoderName) {
                    videoDecoder = null
                    firstVideoFrameRendered = false
                    decoderColorTransfer = null
                }
            }

            override fun onAudioDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                if (audioDecoder == decoderName) audioDecoder = null
            }

            override fun onAudioSessionIdChanged(eventTime: AnalyticsListener.EventTime, sessionId: Int) {
                if (audioSessionId != sessionId) {
                    audioSessionId = sessionId
                    refreshProcessing()
                    runCatching { enhancer?.release() }
                    enhancer = null
                    applyAudioBoost()
                }
            }

            override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime,
                                                   format: androidx.media3.common.Format,
                                                   decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
                view.post { if (view.player === player) changed() }
            }
        })
        observeExoAudioOutput(player, ::reportAudioOutput)
    }

    private fun reportAudioOutput(output: ExoAudioOutput?) {
        view.post {
            if (view.player !== player || output == audioOutput) return@post
            audioOutput = output
            updateAudioProcessing()
            changed()
        }
    }

    private var soundMode = "原始"
    private var dynamics: android.media.audiofx.AudioEffect? = null
    override fun processing(mode: String) {
        soundMode = mode
        refreshProcessing()
    }

    private fun refreshProcessing() {
        dynamics?.release()
        dynamics = null
        if (soundMode == "原始" || audioSessionId <= 0) return
        val warning = when {
            restrictAudioProcessing -> "直通或隧道播放时已旁路音频处理"
            android.os.Build.VERSION.SDK_INT < 28 -> "音频处理需要 Android 9 或更高版本"
            else -> try {
                dynamics = createDynamics(audioSessionId, soundMode == "夜间动态压缩")
                return
            } catch (_: RuntimeException) { "设备不支持动态音频处理" }
        }
        android.widget.Toast.makeText(view.context, warning, android.widget.Toast.LENGTH_SHORT).show()
    }

    private val restoreGain = object : Runnable {
        override fun run() {
            if (view.player !== player || audioBoostDb == 0) return
            if (isPlaying) applyAudioBoost()
            view.postDelayed(this, 60000L)
        }
    }

    private fun applyAudioBoost() {
        if (restrictAudioProcessing) return
        if (android.os.Build.VERSION.SDK_INT < 19) return
        if (audioSessionId == C.AUDIO_SESSION_ID_UNSET || audioSessionId == 0) return
        if (audioBoostDb <= 0 && enhancer == null) return
        runCatching {
            val effect = enhancer ?: android.media.audiofx.LoudnessEnhancer(audioSessionId).also { enhancer = it }
            effect.setTargetGain(audioBoostDb.coerceIn(0, 15) * 100)
            effect.enabled = audioBoostDb > 0
        }
    }

    override fun setAudioBoost(db: Int) {
        audioBoostDb = db.coerceIn(0, 15)
        view.removeCallbacks(restoreGain)
        if (audioBoostDb > 0) view.postDelayed(restoreGain, 60000L)
        applyAudioBoost()
    }

    override fun setFastSeek(fast: Boolean) {
        player.setSeekParameters(if (fast) SeekParameters.CLOSEST_SYNC else SeekParameters.DEFAULT)
    }

    private fun restoreTracks() {
        val settings = player.trackSelectionParameters.buildUpon()
        val local = stream.method != "Transcode"
        if (local || stream.audio == null) {
            prefs.getString("audio", null)?.let { settings.setPreferredAudioLanguage(it) }
        }
        val language = prefs.getString("text", null)
        if (local || stream.subtitle == null) {
            if (language != null) settings.setPreferredTextLanguage(language)
            val disabled = prefs.getBoolean("disabled", false) || language == null && stream.subtitle == -1
            settings.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, disabled)
        } else if (stream.subtitle == -1) {
            settings.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        }
        // 蓝光每个 M2TS 都会重新建立轨道组。语言相同的音轨或 PGS 可能有多条，
        // 先按用户上次选中的完整显示名恢复，找不到时才让 Media3 按语言选择。
        fun restoreLabel(type: Int, key: String) {
            val label = prefs.getString(key, null) ?: return
            val selected = tracks(type).indexOfFirst { it.label == label }
            val (group, index) = supported(type).getOrNull(selected) ?: return
            settings.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
        }
        restoreLabel(C.TRACK_TYPE_AUDIO, "audio-label")
        if (!prefs.getBoolean("disabled", false)) restoreLabel(C.TRACK_TYPE_TEXT, "text-label")
        player.trackSelectionParameters = settings.build()
    }

    override fun start(position: Long, play: Boolean) {
        restoreTracks()
        val item = MediaItem.Builder().setUri(stream.url)
        if (stream.hls) item.setMimeType(MimeTypes.APPLICATION_M3U8)
        val factory = mediaSources(data, stream.dolbyVisionBaseLayer)
        val discSources = bluRay?.let { title ->
            title.segments.map { segment ->
                val segmentExtractors = ExtractorsFactory {
                    val clock = TimestampAdjuster(0)
                    val extractor = bluRayTsExtractor(clock, segment.subtitleLanguages)
                    arrayOf(segment.access?.let { BluRayTsExtractor(it, clock, extractor) } ?: extractor)
                }
                val ts = ProgressiveMediaSource.Factory(
                    { M2tsDataSource(data.createDataSource(), segment) }, segmentExtractors)
                val source = ts.createMediaSource(MediaItem.Builder().setUri(segment.uri)
                    .setMimeType(MimeTypes.VIDEO_MP2T).build())
                val end = segment.endUs
                if (end == null) source else ClippingMediaSource(source, segment.startUs, end)
            }
        }.orEmpty()
        val externalSources = if (discSources.isEmpty() && !stream.hls &&
            stream.method in setOf("DirectPlay", "DirectStream")) {
            stream.externalAudios.map { audio ->
                factory.createMediaSource(MediaItem.Builder().setUri(audio.url).build())
            }
        } else emptyList()
        var merged = externalSources.isNotEmpty()
        player.addListener(object : Player.Listener {
            private var tracksItem = -1
            override fun onTracksChanged(tracks: Tracks) {
                val itemIndex = if (bluRay != null) player.currentMediaItemIndex else 0
                if (tracksItem != itemIndex && tracks.groups.isNotEmpty()) {
                    tracksItem = itemIndex
                    // 每个 M2TS 片段都有独立的轨道组。切换片段后，旧的
                    // TrackSelectionOverride 不能跨 MediaItem 复用，重新应用
                    // 语言偏好，避免多音轨或 PGS 字幕在片段边界回到默认轨道。
                    if (bluRay != null && player.playbackState != Player.STATE_IDLE) restoreTracks()
                    tracksReady()
                }
            }

            override fun onEvents(player: Player, events: Player.Events) {
                checkVideoSelection()
                if (!player.isPlaying || events.contains(Player.EVENT_POSITION_DISCONTINUITY)) lastFrames = -1
                changed()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (view.player !== player) return
                val reason = PlaybackFailure.classify(error)
                TvDiagnostics.record("Exo ${error.errorCodeName} · $reason")
                if (tunnelPlayback && reason.compatibility) {
                    tunnelFailed = true
                    updateTunnelOutput(false)
                    android.widget.Toast.makeText(view.context, "隧道播放失败，正在改用普通解码",
                        android.widget.Toast.LENGTH_SHORT).show()
                    player.prepare()
                    return
                }
                if (merged && reason in setOf(PlaybackFailure.AUDIO, PlaybackFailure.FORMAT, PlaybackFailure.UNKNOWN)) {
                    merged = false
                    tracksItem = -1
                    val at = player.currentPosition
                    android.widget.Toast.makeText(view.context, "外挂音轨不可用，已恢复内置音轨",
                        android.widget.Toast.LENGTH_SHORT).show()
                    player.setMediaSource(factory.createMediaSource(item.build()), at)
                    player.prepare()
                    return
                }
                failed(reason)
            }
        })
        if (discSources.isNotEmpty()) {
            val (index, at) = if (titleDuration != null) segmentAt(position) else 0 to position
            player.setMediaSources(discSources, index, at)
        } else {
            val source = factory.createMediaSource(item.build())
            val mergedSource = if (merged) MergingMediaSource(source, *externalSources.toTypedArray()) else source
            player.setMediaSource(mergedSource, position)
        }
        player.playWhenReady = play
        player.prepare()
    }

    override fun setPlaying(play: Boolean) { player.playWhenReady = play }
    override fun scrubbing(enabled: Boolean) = setPreviewScrubbing(player, enabled)

    override fun seekTo(position: Long) {
        lastFrames = -1
        if (titleDuration != null) {
            val (index, at) = segmentAt(position)
            player.seekTo(index, at)
        } else player.seekTo(position)
    }
    override fun configure(speed: Float, resize: Int, size: Float, margin: Float, color: Int) {
        requestedSpeed = speed
        player.setPlaybackSpeed(if (restrictAudioProcessing) 1f else speed)
        view.resizeMode = resize
    }

    private fun supported(type: Int) = player.currentTracks.groups.filter { it.type == type }.flatMap { group ->
        (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
    }

    private fun formatCodecName(mime: String?): String? = when (mime?.lowercase()) {
        null, "" -> null
        "video/hevc" -> "HEVC"
        "video/avc" -> "H.264"
        "video/av01" -> "AV1"
        "video/dolby-vision" -> "Dolby Vision"
        "audio/true-hd" -> "TrueHD"
        "audio/eac3-joc" -> "E-AC-3 Atmos"
        "audio/eac3" -> "E-AC-3"
        "audio/ac3" -> "AC-3"
        "audio/vnd.dts.hd" -> "DTS-HD"
        "audio/vnd.dts" -> "DTS"
        "audio/flac" -> "FLAC"
        "audio/mp4a-latm" -> "AAC"
        "application/pgs" -> "PGS"
        "application/vobsub" -> "VobSub"
        "text/x-ssa" -> "ASS/SSA"
        "application/x-subrip" -> "SRT"
        else -> mime.substringAfter('/').uppercase()
    }

    private fun dolbyVisionProfile(format: androidx.media3.common.Format): String? {
        val codec = format.codecs.orEmpty().lowercase()
        val profile = Regex("""dv(?:he|h1)\.(\d+)""").find(codec)?.groupValues?.getOrNull(1)
        return profile?.let { "Profile $it" } ?: format.sampleMimeType?.takeIf { it == MimeTypes.VIDEO_DOLBY_VISION }?.let { "Profile 未知" }
    }

    override val videoTags get() = player.videoFormat?.let { format ->
        buildList {
            formatCodecName(format.sampleMimeType)?.let { add(it) }
            dolbyVisionProfile(format)?.let { add("Dolby Vision $it") }
            if (format.height > 0) add("${format.height}P")
            if (format.frameRate > 0) add("%.2f FPS".format(format.frameRate))
            if (format.bitrate > 0) add("%.1f Mbps".format(format.bitrate / 1000000f))
        }
    }.orEmpty()

    override fun tracks(type: Int) = supported(type).map { (group, index) ->
        val format = group.getTrackFormat(index)
        val name = listOfNotNull(format.label, format.language, formatCodecName(format.sampleMimeType),
            format.channelCount.takeIf { it > 0 }?.let { "$it 声道" },
            format.sampleRate.takeIf { it > 0 }?.let { "$it Hz" },
            format.bitrate.takeIf { it >= 1000 }?.let { "${it / 1000} kbps" })
            .distinct().joinToString(" · ")
        AudioSubtitleTrack(name, format.language, group.isTrackSelected(index))
    }

    override fun select(type: Int, index: Int) {
        val settings = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, index < 0)
        if (index >= 0) {
            val (group, track) = supported(type).getOrNull(index) ?: return
            settings.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, track))
        }
        player.trackSelectionParameters = settings.build()
    }

    override fun osdInfo() = buildString {
        player.videoFormat?.let { f ->
            appendLine("媒体规格  " + videoTags.joinToString("  "))
            if (f.width > 0 && f.height > 0) appendLine("${f.width} × ${f.height}")
            videoDecoder?.let { appendLine("解码器  $it") }
            if (decoderColorTransfer != null) appendLine(when (decoderColorTransfer) {
                6 -> "解码输出  PQ"
                7 -> "解码输出  HLG"
                3 -> "解码输出  SDR"
                else -> "解码色彩传递编号  $decoderColorTransfer"
            })
            player.videoDecoderCounters?.let { appendLine("已渲染 ${it.renderedOutputBufferCount} 帧   丢帧 ${it.droppedBufferCount}") }
        }
        player.audioFormat?.let { f ->
            append(f.codecs ?: f.sampleMimeType.orEmpty())
            if (f.channelCount > 0) append("   ${f.channelCount} 声道")
            if (f.sampleRate > 0) append("   ${f.sampleRate} Hz")
        }
    }

    override fun details() = buildString {
        val buffer = bufferMaxMs?.let { "${it / 1000} 秒" } ?: "自动"
        appendLine("前向缓冲目标   $buffer${if (lowMemory) " · 16 MiB 内存目标" else ""}")
        appendLine("音频输出   ${audioOutputStatus()}")
        appendLine("音频直通   ${when (audioOutput?.passthrough) {
            true -> "开启"
            false -> "关闭"
            null -> "等待音频输出"
        }}")
        appendLine("隧道播放   ${when {
            audioOutput?.tunneling == true -> "开启"
            tunnelPlayback -> "已请求 · 由内核匹配可用轨道"
            tunnelFailed -> "关闭 · 已回退普通解码"
            tunnelRequested -> "关闭 · 当前输出不支持"
            else -> "关闭"
        }}")
        val decodedTransfer = when (val transfer = decoderColorTransfer) {
            android.media.MediaFormat.COLOR_TRANSFER_ST2084 -> "PQ"
            android.media.MediaFormat.COLOR_TRANSFER_HLG -> "HLG"
            android.media.MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> "SDR"
            null -> "解码器未提供色彩传递信息"
            else -> "色彩传递编号 $transfer"
        }
        if (firstVideoFrameRendered) appendLine("Surface 已收到视频帧 · $decodedTransfer")
        else if (player.videoFormat != null) appendLine("Surface 等待首帧")
        player.videoFormat?.let { format ->
            append("视频   ${format.codecs ?: format.sampleMimeType.orEmpty()}")
            if (format.width > 0 && format.height > 0) append("   ${format.width} × ${format.height}")
            if (format.frameRate > 0) append("   %.2f fps".format(format.frameRate))
            if (format.bitrate > 0) append("   %.2f Mbps".format(format.bitrate / 1000000f))
            appendLine()
            format.colorInfo?.let { appendLine("片源色彩   $it") }
            dolbyVisionProfile(format)?.let {
                val strategy = prefs.getString("dolbyVisionMode", "自动") ?: "自动"
                appendLine("Dolby Vision   $it · 策略 $strategy")
            }
            videoDecoder?.let { appendLine("视频解码器   $it") }
            player.videoDecoderCounters?.let { appendLine("已渲染 ${it.renderedOutputBufferCount} 帧   丢帧 ${it.droppedBufferCount}") }
        }
        player.audioFormat?.let { format ->
            append("音频   ${format.codecs ?: format.sampleMimeType.orEmpty()}")
            if (format.channelCount > 0) append("   ${format.channelCount} 声道")
            if (format.sampleRate > 0) append("   ${format.sampleRate} Hz")
            appendLine()
            audioDecoder?.let { appendLine("音频解码器   $it") }
        }
    }

    private fun audioOutputStatus(): String {
        return describeAudioOutput(audioManager)
    }

    override fun release() {
        view.removeCallbacks(restoreGain)
        dynamics?.release()
        if (android.os.Build.VERSION.SDK_INT >= 23) audioDeviceCallback?.let { audioManager.unregisterAudioDeviceCallback(it) }
        runCatching { enhancer?.release() }
        enhancer = null
        videoSurfaceView?.holder?.removeCallback(frameSurface)
        view.player = null
        player.release()
    }
}
