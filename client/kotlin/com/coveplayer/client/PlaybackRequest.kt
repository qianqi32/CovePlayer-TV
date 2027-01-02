package com.coveplayer.client

import com.coveplayer.core.Video
import com.coveplayer.core.Stream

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
    val refreshes: Int = 0,
    val automatic: Boolean = false
) {
    // 重启同一媒体时使用实际播放位置，避免再次套用续播回退秒数。
    fun resume(source: String?, at: Long) = copy(sourceId = source, positionMs = at, resumeBack = false)

    fun canRefresh(stream: Stream, error: PlaybackFailure?) =
        (error == PlaybackFailure.FORBIDDEN || error == PlaybackFailure.MISSING) &&
            (stream.strm || stream.redirected) && stream.method != "Transcode" && refreshes < 2

    fun refreshed(stream: Stream, at: Long) = resume(stream.sourceId, at).copy(
        refreshes = refreshes + 1, kernel = stream.activeKernel ?: kernel
    )

    // 不同版本的轨道索引和光盘标题 ID 不通用。
    fun switchVersion(source: String, at: Long) = resume(source, at).copy(
        audio = null, subtitle = null, secondarySubtitle = null, discTitle = null,
        retryBaseLayer = false, refreshes = 0, automatic = false
    )
}
