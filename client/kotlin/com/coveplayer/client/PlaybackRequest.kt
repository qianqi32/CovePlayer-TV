package com.coveplayer.client

import com.coveplayer.core.Video

internal data class PlaybackRequest(
    val video: Video,
    val quality: Int,
    val sourceId: String? = null,
    val positionMs: Long = video.positionMs,
    val audio: Int? = null,
    val subtitle: Int? = null,
    val secondarySubtitle: Int? = null,
    val kernel: String? = null,
    val queued: Boolean = false,
    val resumeBack: Boolean = true,
    val discTitle: String? = null,
    val retryBaseLayer: Boolean = false,
    val automatic: Boolean = false
) {
    // 重启同一媒体时使用实际播放位置，避免再次套用续播回退秒数。
    fun resume(source: String?, at: Long) = copy(sourceId = source, positionMs = at, resumeBack = false)

    // 不同版本的轨道索引和光盘标题 ID 不通用。
    fun switchVersion(source: String, at: Long) = resume(source, at).copy(
        audio = null, subtitle = null, secondarySubtitle = null, discTitle = null,
        retryBaseLayer = false, automatic = false
    )
}
