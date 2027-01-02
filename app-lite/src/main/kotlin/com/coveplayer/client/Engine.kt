package com.coveplayer.client

import android.content.Context
import androidx.media3.common.text.Cue
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.os.Build
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.SameOriginHttpDataSource
import com.coveplayer.core.HttpsOrigin
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.text.ssa.SsaDecoder
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor

internal val nodeEngine: NodeEngine? = null

@Suppress("DEPRECATION")
fun needsBaselineAvc(): Boolean {
    if (Build.VERSION.SDK_INT >= 21) return false
    for (index in 0 until MediaCodecList.getCodecCount()) {
        val codec = MediaCodecList.getCodecInfoAt(index)
        if (codec.isEncoder || "video/avc" !in codec.supportedTypes) continue
        val levels = codec.getCapabilitiesForType("video/avc").profileLevels
        if (levels.any { it.profile == CodecProfileLevel.AVCProfileHigh && it.level >= CodecProfileLevel.AVCLevel31 }) {
            return false
        }
    }
    return true
}

internal val texturePlayerLayout = com.coveplayer.tv.lite.R.layout.player_texture
internal const val supportsSoftwareAudio = false
internal fun prefetchDiscardTrack() = androidx.media3.extractor.DummyTrackOutput()
internal fun bluRayTsExtractor(clock: androidx.media3.common.util.TimestampAdjuster, languages: Map<Int, String>) =
    TsExtractor(TsExtractor.MODE_SINGLE_PMT, clock, BluRayPayloadReaders(languages),
        1500 * TsExtractor.TS_PACKET_SIZE)

@Suppress("UNUSED_PARAMETER")
internal fun frameReader(context: Context, stream: com.coveplayer.core.Stream, all: Boolean): ((Long) -> android.graphics.Bitmap?)? = null

internal val kernels = listOf(EXO)

internal fun createKernel(context: Context, name: String, stream: com.coveplayer.core.Stream,
                          data: DataSource.Factory, prefs: android.content.SharedPreferences,
                          decoderPrefs: android.content.SharedPreferences, forceSoftware: Boolean): PlaybackKernel {
    require(name == EXO)
    return ExoKernel(context, stream, data, prefs, decoderPrefs, forceSoftware = forceSoftware)
}

internal fun Context.reducedMemory() = true

internal fun mediaSources(data: DataSource.Factory, layer: com.coveplayer.core.DolbyVisionBaseLayer? = null) =
    DefaultMediaSourceFactory(data, baseLayerExtractors(
        DefaultExtractorsFactory()
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
            .setTsExtractorTimestampSearchBytes(1500 * TsExtractor.TS_PACKET_SIZE),
        layer
    ))

// Media3 1.1 的字幕解码器异步输出，读取完成后立即释放缓冲区和解码线程。
internal fun Context.parseAss(bytes: ByteArray): AssTrack {
    val decoder = SsaDecoder()
    try {
        val input = checkNotNull(decoder.dequeueInputBuffer())
        input.ensureSpaceForWrite(bytes.size)
        input.data!!.put(bytes)
        input.flip()
        decoder.queueInputBuffer(input)
        while (true) {
            val output = decoder.dequeueOutputBuffer()
            if (output != null) {
                try {
                    val times = LongArray(output.eventTimeCount) { output.getEventTime(it) }
                    val cues = times.map { output.getCues(it).toList() }
                    return object : AssTrack {
                        private var previous = -2

                        override fun render(positionMs: Long, width: Int, height: Int): List<Cue>? {
                            val match = times.binarySearch(positionMs * 1000)
                            val index = if (match >= 0) match else match.inv() - 1
                            if (previous == index) return null
                            previous = index
                            return cues.getOrNull(index).orEmpty()
                        }

                        override fun reset() { previous = -2 }
                        override fun close() = Unit
                    }
                } finally {
                    output.release()
                }
            }
            Thread.sleep(10)
        }
    } finally {
        decoder.release()
    }
}

fun audioCodecs() = "aac,mp3"
// Lite 仅使用系统提供的编解码器，统一由 MediaCodecSelector 排序。
internal fun renderers(context: Context, @Suppress("UNUSED_PARAMETER") softwareAudio: Boolean,
                       pcmOnly: () -> Boolean, outputChanged: (ExoAudioOutput?) -> Unit) =
    object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                                    enableAudioTrackPlaybackParams: Boolean, enableOffload: Boolean) =
            super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams, false)?.let { sink ->
                object : FilteredAudioSink(sink, pcmOnly) {
                    private var tunnel = false
                    override fun enableTunnelingV21() {
                        super.enableTunnelingV21()
                        tunnel = true
                    }
                    override fun disableTunneling() {
                        super.disableTunneling()
                        tunnel = false
                    }
                    override fun configure(format: androidx.media3.common.Format, bufferSize: Int, channels: IntArray?) {
                        super.configure(format, bufferSize, channels)
                        outputChanged(ExoAudioOutput(format.sampleMimeType != androidx.media3.common.MimeTypes.AUDIO_RAW, tunnel))
                    }
                    override fun reset() {
                        super.reset()
                        outputChanged(null)
                    }
                }
            }
    }

internal fun observeExoAudioOutput(
    @Suppress("UNUSED_PARAMETER") player: androidx.media3.exoplayer.ExoPlayer,
    @Suppress("UNUSED_PARAMETER") outputChanged: (ExoAudioOutput?) -> Unit
) = Unit
internal fun HttpsOrigin.mediaDataSource(headers: Map<String, String>, stream: com.coveplayer.core.Stream? = null): DataSource.Factory {
    val session = SessionRedirectCache(this, stream)
    val client = resourceClient(headers, playback = true, session = session)
    return session.wrap(DataSource.Factory { SameOriginHttpDataSource(client) })
}

// Lite 的 Media3 1.1.1 仅合并定位请求。
@Suppress("UNUSED_PARAMETER")
internal fun setPreviewScrubbing(player: androidx.media3.exoplayer.ExoPlayer, enabled: Boolean) = Unit
