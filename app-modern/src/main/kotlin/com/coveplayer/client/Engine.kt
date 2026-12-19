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

internal fun Context.reducedMemory(): Boolean {
    val manager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    if (manager.isLowRamDevice) return true
    val memory = ActivityManager.MemoryInfo()
    manager.getMemoryInfo(memory)
    return memory.totalMem in 1L until 1152L * 1024 * 1024
}

// 保留 MKV 字体附件和 ASS 原始轨道，交给 NextRenderersFactory 的原生字幕渲染器。
fun mediaSources(data: DataSource.Factory) =
    DefaultMediaSourceFactory(data, FfmpegSubtitleExtractorsFactory()).withFfmpegSubtitles(data)

internal fun Context.parseAss(bytes: ByteArray): AssTrack = NativeAss(this, bytes)

fun audioCodecs(): String {
    val extensions = mapOf("ac3" to "audio/ac3", "eac3" to "audio/eac3", "dts" to "audio/vnd.dts",
        "truehd" to "audio/true-hd", "flac" to "audio/flac")
    val supported = extensions.filterValues { FfmpegLibrary.supportsFormat(it) }
    return (listOf("aac", "mp3") + supported.keys).joinToString(",")
}

fun renderers(context: Context, softwareAudio: Boolean) = NextRenderersFactory(context)
    .setExtensionRendererMode(if (softwareAudio) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

fun com.coveplayer.core.HttpsOrigin.mediaDataSource(headers: Map<String, String>) =
    OkHttpDataSource.Factory(resourceClient(headers))
