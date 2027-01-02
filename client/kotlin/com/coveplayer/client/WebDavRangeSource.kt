package com.coveplayer.client

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.coveplayer.core.HttpsOrigin
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.net.SocketException
import java.io.IOException

internal fun HttpsOrigin.httpRangeSource(headers: Map<String, String>, followRedirects: Boolean = true,
                                          callTimeoutSeconds: Long = 0): DataSource.Factory {
    val client = resourceClient(headers, playback = true).newBuilder().followRedirects(followRedirects)
        .callTimeout(callTimeoutSeconds, java.util.concurrent.TimeUnit.SECONDS).build()
    return DataSource.Factory { HttpRangeSource(client) }
}

@Suppress("DEPRECATION_ERROR")
internal open class HttpRangeSource(private val client: Call.Factory, private val media: Boolean = false) : BaseDataSource(true) {
    private var call: Call? = null
    private var response: Response? = null
    private var current: Uri? = null
    private var remaining = C.LENGTH_UNSET.toLong()
    private val range = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""")

    override fun open(dataSpec: DataSpec): Long {
        val position = dataSpec.position
        val requested = dataSpec.length
        val builder = Request.Builder().url(dataSpec.uri.toString()).header("Accept-Encoding", "identity")
        if (media) {
            dataSpec.httpRequestHeaders.forEach { (key, value) -> builder.header(key, value) }
            if (dataSpec.httpMethod == DataSpec.HTTP_METHOD_HEAD) builder.head()
        }
        if (position > 0 || requested >= 0) {
            val end = if (requested >= 0) {
                if (requested - 1 > Long.MAX_VALUE - position) throw IOException("HTTP 请求范围过大")
                (position + requested - 1).toString()
            } else ""
            builder.header("Range", "bytes=$position-$end")
        }
        val request = synchronized(this) {
            check(call == null) { "HTTP 数据源已打开" }
            transferInitializing(dataSpec)
            client.newCall(builder.build()).also { call = it }
        }
        try {
            val reply = request.execute()
            synchronized(this) {
                if (call !== request) {
                    reply.close()
                    throw IOException("HTTP 读取已取消")
                }
                response = reply
                val contentRange = reply.header("Content-Range").orEmpty()
                val size = when (reply.code()) {
                    200 -> {
                        if (position > 0 && !media) throw IOException("HTTP 未按请求返回媒体范围")
                        val body = reply.body() ?: throw SocketException("HTTP 响应没有媒体内容")
                        if (position > 0) body.source().skip(position)
                        if (body.contentLength() < 0) -1L else body.contentLength() - position
                    }
                    206 -> {
                        val match = range.matchEntire(contentRange)
                        val start = match?.groupValues?.get(1)?.toLongOrNull()
                        val last = match?.groupValues?.get(2)?.toLongOrNull()
                        val total = match?.groupValues?.get(3)?.toLongOrNull()
                        if (start != position || last == null || last < position || last == Long.MAX_VALUE ||
                            (total != null && last >= total) || (requested >= 0 && last - position >= requested)) {
                            throw IOException("HTTP 返回的媒体范围无效")
                        }
                        last - position + 1
                    }
                    416 -> if (contentRange == "bytes */$position") 0L
                        else throw IOException("HTTP 播放位置超出文件大小")
                    else -> throw IOException("HTTP 播放读取失败（HTTP ${reply.code()}）", com.coveplayer.core.ServerError("读取媒体失败", reply.code()))
                }
                val mime = reply.header("Content-Type").orEmpty().lowercase()
                if (size != 0L && (mime.startsWith("text/html") || mime.startsWith("application/json"))) {
                    throw IOException("HTTP 地址未返回媒体文件")
                }
                remaining = if (requested < 0) size else if (size < 0) requested else minOf(size, requested)
                current = Uri.parse(reply.request().url().toString())
                transferStarted(dataSpec)
                return remaining
            }
        } catch (error: Exception) {
            synchronized(this) { if (call === request) close() }
            throw error
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val reply: Response
        val count: Int
        synchronized(this) {
            reply = response ?: throw IOException("HTTP 读取已关闭")
            if (remaining == 0L) return C.RESULT_END_OF_INPUT
            count = if (remaining < 0) length else minOf(length.toLong(), remaining).toInt()
        }
        val read = try {
            reply.body()?.byteStream()?.read(buffer, offset, count) ?: C.RESULT_END_OF_INPUT
        } catch (error: IOException) {
            if (error !is java.io.EOFException && error !is java.net.ProtocolException) throw error
            throw SocketException("HTTP 媒体连接提前结束").apply { initCause(error) }
        }
        synchronized(this) {
            if (reply !== response) throw IOException("HTTP 读取已取消")
            if (read == C.RESULT_END_OF_INPUT && remaining > 0) throw SocketException("HTTP 媒体内容不完整")
            if (read > 0) {
                if (remaining > 0) remaining -= read
                bytesTransferred(read)
            }
        }
        return read
    }

    @Synchronized override fun getUri() = current
    @Synchronized override fun getResponseHeaders() = response?.headers()?.toMultimap().orEmpty()

    @Synchronized
    override fun close() {
        call?.cancel()
        call = null
        val opened = response
        response = null
        try {
            opened?.close()
        } finally {
            if (current != null) {
                current = null
                transferEnded()
            }
        }
    }
}
