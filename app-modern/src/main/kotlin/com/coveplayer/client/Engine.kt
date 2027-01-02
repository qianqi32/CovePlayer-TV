package com.coveplayer.client

import android.content.Context
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegSubtitleExtractorsFactory
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.withFfmpegSubtitles
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import android.app.ActivityManager
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.ts.TsExtractor

internal val texturePlayerLayout = com.coveplayer.tv.R.layout.player_texture
internal const val supportsSoftwareAudio = true
internal fun prefetchDiscardTrack() = androidx.media3.extractor.DiscardingTrackOutput()
internal fun bluRayTsExtractor(clock: androidx.media3.common.util.TimestampAdjuster, languages: Map<Int, String>) =
    TsExtractor(TsExtractor.MODE_SINGLE_PMT, 0, DefaultSubtitleParserFactory(), clock, BluRayPayloadReaders(languages),
        1500 * TsExtractor.TS_PACKET_SIZE)


internal fun Context.reducedMemory(): Boolean {
    val manager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    if (manager.isLowRamDevice) return true
    val memory = ActivityManager.MemoryInfo()
    manager.getMemoryInfo(memory)
    return memory.totalMem in 1L until 1152L * 1024 * 1024
}

// 保留 MKV 字体附件和 ASS 原始轨道，交给 NextRenderersFactory 的原生字幕渲染器。
internal fun mediaSources(data: DataSource.Factory, layer: com.coveplayer.core.DolbyVisionBaseLayer? = null) =
    DefaultMediaSourceFactory(data, baseLayerExtractors(FfmpegSubtitleExtractorsFactory(), layer)).withFfmpegSubtitles(data)

internal fun Context.parseAss(bytes: ByteArray): AssTrack {
    require(bytes.size <= 4 * 1024 * 1024) { "ASS 字幕文件过大" }
    val script = bytes.toString(Charsets.UTF_8)
    require(validAssScript(script)) {
        "ASS 字幕格式无效"
    }
    return NativeAss(this, bytes)
}

fun audioCodecs(): String {
    val extensions = mapOf("ac3" to "audio/ac3", "eac3" to "audio/eac3", "dts" to "audio/vnd.dts",
        "truehd" to "audio/true-hd", "flac" to "audio/flac")
    val supported = extensions.filterValues { FfmpegLibrary.supportsFormat(it) }
    return (listOf("aac", "mp3") + supported.keys).joinToString(",")
}

internal fun renderers(context: Context, softwareAudio: Boolean, pcmOnly: () -> Boolean,
                       @Suppress("UNUSED_PARAMETER") outputChanged: (ExoAudioOutput?) -> Unit) =
    object : NextRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean) =
            super.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams)?.let { FilteredAudioSink(it, pcmOnly) }
    }
    .setExtensionRendererMode(if (softwareAudio) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

internal fun observeExoAudioOutput(player: androidx.media3.exoplayer.ExoPlayer, outputChanged: (ExoAudioOutput?) -> Unit) {
    player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
        private var current: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig? = null

        override fun onAudioTrackInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                                             config: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) {
            current = config
            val encoded = !androidx.media3.common.util.Util.isEncodingLinearPcm(config.encoding)
            outputChanged(ExoAudioOutput(encoded && !config.offload, config.tunneling))
        }

        override fun onAudioTrackReleased(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                                          config: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) {
            if (current === config) {
                current = null
                outputChanged(null)
            }
        }
    })
}

internal fun com.coveplayer.core.HttpsOrigin.mediaDataSource(headers: Map<String, String>, stream: com.coveplayer.core.Stream? = null): DataSource.Factory {
    val session = SessionRedirectCache(this, stream)
    val client = resourceClient(headers, playback = true, session = session)
    return session.wrap(OkHttpDataSource.Factory(client))
}

internal fun setPreviewScrubbing(player: androidx.media3.exoplayer.ExoPlayer, enabled: Boolean) {
    if (player.isScrubbingModeEnabled != enabled) player.setScrubbingModeEnabled(enabled)
}
