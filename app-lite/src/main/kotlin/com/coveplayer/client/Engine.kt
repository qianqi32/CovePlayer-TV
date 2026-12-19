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
import androidx.media3.extractor.text.ssa.SsaDecoder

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

internal val kernels = listOf(EXO)

internal fun createKernel(context: Context, name: String, stream: com.coveplayer.core.Stream,
                          data: DataSource.Factory, prefs: android.content.SharedPreferences,
                          decoderPrefs: android.content.SharedPreferences): PlaybackKernel {
    require(name == EXO)
    return ExoKernel(context, stream, data, prefs, decoderPrefs)
}

internal fun Context.reducedMemory() = true

fun mediaSources(data: DataSource.Factory) = DefaultMediaSourceFactory(data)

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
fun renderers(context: Context, @Suppress("UNUSED_PARAMETER") softwareAudio: Boolean) = DefaultRenderersFactory(context)
fun HttpsOrigin.mediaDataSource(headers: Map<String, String>) = DataSource.Factory {
    SameOriginHttpDataSource(this, http.sslSocketFactory(), headers)
}
