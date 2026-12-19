package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.ui.PlayerView
import com.coveplayer.core.Stream

internal class ExoKernel(context: Context, private val stream: Stream, data: DataSource.Factory,
                         private val prefs: SharedPreferences, decoderPrefs: SharedPreferences) : PlaybackKernel(EXO) {
    private val player: ExoPlayer
    override val view = PlayerView(context).apply {
        useController = false
        setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
    }
    override val subtitles get() = view.subtitleView
    override val currentPosition get() = player.currentPosition
    override val duration get() = player.duration
    override val bufferedPosition get() = player.bufferedPosition
    override val playbackState get() = player.playbackState
    override val playWhenReady get() = player.playWhenReady
    override val isPlaying get() = player.isPlaying
    override val isCurrentMediaItemSeekable get() = player.isCurrentMediaItemSeekable

    init {
        val videoDecoder = decoderPrefs.getString("videoDecoder", "自动")
        val audioDecoder = decoderPrefs.getString("audioDecoder", "自动")
        val factory = renderers(context, audioDecoder == "软件优先").setEnableDecoderFallback(true)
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
        if (context.reducedMemory()) {
            loadControl.setBufferDurationsMs(6000, 18000, 1500, 3000)
                .setTargetBufferBytes(16 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
        }
        player = ExoPlayer.Builder(context, factory)
            .setLoadControl(loadControl.build())
            .setMediaSourceFactory(mediaSources(data))
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .build()
        view.player = player
    }

    private var videoDecoder: String? = null
    private var audioDecoder: String? = null

    init {
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                                   initializedTimestampMs: Long, initializationDurationMs: Long) {
                videoDecoder = decoderName
            }

            override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                                   initializedTimestampMs: Long, initializationDurationMs: Long) {
                audioDecoder = decoderName
            }

            override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                if (videoDecoder == decoderName) videoDecoder = null
            }

            override fun onAudioDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                if (audioDecoder == decoderName) audioDecoder = null
            }
        })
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
        player.trackSelectionParameters = settings.build()
    }

    override fun start(position: Long, play: Boolean) {
        restoreTracks()
        player.addListener(object : Player.Listener {
            private var initialized = false
            override fun onTracksChanged(tracks: Tracks) {
                if (!initialized && tracks.groups.isNotEmpty()) {
                    initialized = true
                    tracksReady()
                }
            }

            override fun onEvents(player: Player, events: Player.Events) = changed()

            override fun onPlayerError(error: PlaybackException) {
                val causes = generateSequence<Throwable>(error) { it.cause }
                val response = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
                val message = when {
                    response != null -> "读取视频失败（HTTP ${response.responseCode}）"
                    causes.any { it is java.io.InterruptedIOException } -> "读取视频超时，请重试"
                    else -> "播放失败（${error.errorCodeName}）"
                }
                failed(message)
            }
        })
        val item = MediaItem.Builder().setUri(stream.url)
        if (stream.hls) item.setMimeType(MimeTypes.APPLICATION_M3U8)
        player.setMediaItem(item.build(), position)
        player.playWhenReady = play
        player.prepare()
    }

    override fun setPlaying(play: Boolean) { player.playWhenReady = play }
    override fun seekTo(position: Long) = player.seekTo(position)
    override fun configure(speed: Float, resize: Int, size: Float, margin: Float, color: Int) {
        player.setPlaybackSpeed(speed)
        view.resizeMode = resize
    }

    private fun supported(type: Int) = player.currentTracks.groups.filter { it.type == type }.flatMap { group ->
        (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
    }

    override val videoTags get() = player.videoFormat?.let { format ->
        buildList {
            format.sampleMimeType?.substringAfter('/')?.let { add(it.uppercase()) }
            if (format.height > 0) add("${format.height}P")
            if (format.frameRate > 0) add("%.2f FPS".format(format.frameRate))
            if (format.bitrate > 0) add("%.1f Mbps".format(format.bitrate / 1000000f))
        }
    }.orEmpty()

    override fun tracks(type: Int) = supported(type).map { (group, index) ->
        val format = group.getTrackFormat(index)
        val name = listOfNotNull(format.label, format.language, format.sampleMimeType?.substringAfter('/'),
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

    override fun details() = buildString {
        player.videoFormat?.let { format ->
            append("视频   ${format.codecs ?: format.sampleMimeType.orEmpty()}")
            if (format.width > 0 && format.height > 0) append("   ${format.width} × ${format.height}")
            if (format.frameRate > 0) append("   %.2f fps".format(format.frameRate))
            if (format.bitrate > 0) append("   %.2f Mbps".format(format.bitrate / 1000000f))
            appendLine()
            format.colorInfo?.let { appendLine("片源色彩   $it") }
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

    override fun release() {
        view.player = null
        player.release()
    }
}
