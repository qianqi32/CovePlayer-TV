package com.coveplayer.client

import android.content.Context
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DefaultLoadControl
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import okhttp3.OkHttpClient

fun loadControl() = DefaultLoadControl.Builder().build()

fun audioCodecs(): String {
    val extensions = mapOf("ac3" to "audio/ac3", "eac3" to "audio/eac3", "dts" to "audio/vnd.dts",
        "truehd" to "audio/true-hd", "flac" to "audio/flac")
    val supported = extensions.filterValues { FfmpegLibrary.supportsFormat(it) }
    return (listOf("aac", "mp3") + supported.keys).joinToString(",")
}

fun renderers(context: Context) = NextRenderersFactory(context)
    .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

fun com.coveplayer.core.Server.mediaDataSource() =
    OkHttpDataSource.Factory(OkHttpClient.Builder().followRedirects(false).build())
