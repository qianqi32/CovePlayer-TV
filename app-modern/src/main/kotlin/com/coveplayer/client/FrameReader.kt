@file:Suppress("DEPRECATION_ERROR")
package com.coveplayer.client

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.coveplayer.core.Stream
import okhttp3.Request
import java.util.concurrent.TimeUnit

internal fun frameReader(context: Context, stream: Stream, all: Boolean): ((Long) -> Bitmap?)? {
    val uri = Uri.parse(stream.url)
    val local = uri.scheme in listOf("file", "content")
    if (!local && (stream.method !in listOf("DirectPlay", "DirectStream", "WebDAV") || uri.scheme !in listOf("http", "https"))) return null
    if (!local && !all) {
        val host = uri.host ?: return null
        if (!android.util.Patterns.IP_ADDRESS.matcher(host).matches() || !java.net.InetAddress.getByName(host).isSiteLocalAddress) return null
    }
    return { at ->
        val retriever = MediaMetadataRetriever()
        val source = if (local) null else PreviewRange(stream)
        try {
            if (source != null) retriever.setDataSource(source) else retriever.setDataSource(context, uri)
            if (Build.VERSION.SDK_INT >= 27) retriever.getScaledFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)
            else retriever.getFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { frame ->
                try { Bitmap.createScaledBitmap(frame, 320, 180, true) }
                finally { if (frame.width != 320 || frame.height != 180) frame.recycle() }
            }
        } finally {
            source?.close()
            retriever.release()
        }
    }
}

// 抓帧使用独立小范围请求，禁止跟随重定向，避免鉴权头跨域和整片下载。
private class PreviewRange(private val stream: Stream) : MediaDataSource() {
    private val deadline = SystemClock.elapsedRealtime() + 1500
    private var remaining = 2 * 1024 * 1024
    private var size = -1L
    private val client = http.newBuilder().followRedirects(false).retryOnConnectionFailure(false).build()
    override fun getSize() = size
    override fun close() { remaining = 0 }
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val limit = minOf(remaining, length, 128 * 1024)
        val time = deadline - SystemClock.elapsedRealtime()
        if (time <= 0 || limit <= 0 || size >= 0 && position >= size) return -1
        val request = Request.Builder().url(stream.url)
        stream.headers.forEach { (key, value) -> request.header(key, value) }
        request.header("Range", "bytes=$position-${position + limit - 1}")
        val call = client.newCall(request.build())
        call.timeout().timeout(time, TimeUnit.MILLISECONDS)
        call.execute().use { response ->
            if (response.code() != 206) return -1
            val range = response.header("Content-Range") ?: return -1
            if (!range.startsWith("bytes $position-")) return -1
            size = range.substringAfter('/').toLongOrNull() ?: -1
            val input = response.body()?.byteStream() ?: return -1
            var count = 0
            while (count < limit) {
                val n = input.read(buffer, offset + count, limit - count)
                if (n <= 0) break
                count += n
            }
            remaining -= count
            return if (count > 0) count else -1
        }
    }
}
