package com.coveplayer.client

import android.content.Context
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.os.Build
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.SameOriginHttpDataSource
import com.coveplayer.core.Server
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DefaultLoadControl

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

fun loadControl() = DefaultLoadControl.Builder()
    .setBufferDurationsMs(6000, 18000, 1500, 3000)
    .setTargetBufferBytes(16 * 1024 * 1024)
    .setPrioritizeTimeOverSizeThresholds(false)
    .build()

fun audioCodecs() = "aac,mp3"
fun renderers(context: Context) = DefaultRenderersFactory(context)
fun Server.mediaDataSource() = DataSource.Factory { SameOriginHttpDataSource(this, http.sslSocketFactory()) }
