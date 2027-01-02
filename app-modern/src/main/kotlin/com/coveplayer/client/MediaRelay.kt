package com.coveplayer.client

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors

// 只提供本次选中的文件。鉴权、跳转、局域网策略和 SMB 定位仍由原数据源处理。
internal class MediaRelay(private val source: DataSource.Factory, private val uri: String, lanes: Int = 0) : Closeable {
    private val window = lanes.takeIf { it in 2..4 }?.let { RangeWindow(it) }
    val status get() = window?.status ?: "单路"
    fun cancelWindow() = window?.cancel() ?: Unit
    @Volatile private var ranges = false
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val path = "/${UUID.randomUUID()}"
    val url = "http://127.0.0.1:${server.localPort}$path"
    private val clients = mutableSetOf<Socket>()
    private val workers = Executors.newFixedThreadPool(4)
    private val connections = SourceLease()
    private val upstream = connections.wrap(source)
    private val range = Regex("bytes\\s*=\\s*(\\d*)-(\\d*)", RegexOption.IGNORE_CASE)

    init {
        Thread({
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    synchronized(clients) {
                        if (server.isClosed || clients.size >= 4) socket.close()
                        else {
                            clients.add(socket)
                            workers.execute {
                                try {
                                    serve(socket)
                                } catch (_: IOException) {
                                    // 定位时内核会主动断开旧连接，读取失败也由内核按中断的响应处理。
                                } finally {
                                    runCatching { socket.close() }
                                    synchronized(clients) { clients.remove(socket) }
                                }
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                close()
            }
        }, "CoveMediaRelay").start()
    }

    @Volatile private var fileLength = -1L
    @Volatile var upstreamFailure: PlaybackFailure? = null
        private set

    private inline fun <T> readSource(read: () -> T): T = try {
        read().also { upstreamFailure = null }
    } catch (error: IOException) {
        if (!server.isClosed) upstreamFailure = PlaybackFailure.classify(error)
        throw error
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
        val request = reader.readLine()?.split(' ') ?: return
        if (request.getOrNull(1) != path || request[0] !in listOf("GET", "HEAD")) return
        var start: Long? = null
        var end: Long? = null
        var partial = false
        var suffix = false
        while (true) {
            val header = reader.readLine() ?: return
            if (header.isEmpty()) break
            if (header.startsWith("Range:", true)) {
                val match = range.matchEntire(header.substringAfter(':').trim()) ?: return
                val startText = match.groupValues[1]
                val endText = match.groupValues[2]
                if (startText.isEmpty() && endText.isEmpty()) return
                start = startText.toLongOrNull()
                end = endText.toLongOrNull()
                if (startText.isNotEmpty() && start == null || endText.isNotEmpty() && end == null) return
                suffix = start == null
                if (start == null && (end == null || end <= 0)) return
                partial = true
            }
        }
        val output = socket.getOutputStream()
        var data = upstream.createDataSource()
        try {
            val head = request[0] == "HEAD"
            val cached = fileLength
            val probe = cached < 0 || !head && !suffix && (start ?: 0L) == 0L
            val total = if (probe) {
                val size = readSource { data.open(DataSpec.Builder().setUri(uri).build()) }
                // 只有完整响应的长度可以复用于后续跳播，206 可能只返回一段。
                val rangeHeader = data.responseHeaders.entries.firstOrNull { it.key.equals("Content-Range", true) }
                val full = rangeHeader?.value?.singleOrNull()?.substringAfter('/')?.toLongOrNull()
                if (rangeHeader == null && size >= 0) fileLength = size
                if (full != null && full == size) fileLength = full
                ranges = fileLength > 0 && data.responseHeaders.any { (k, v) ->
                    k.equals("Accept-Ranges", true) && v.any { it.equals("bytes", true) }
                } && data.responseHeaders.none { (k, v) ->
                    k.equals("Content-Type", true) && v.any { it.contains("mpegurl", true) || it.contains("dash+xml", true) }
                }
                size
            } else cached
            val actualStart = when {
                !partial -> 0L
                start != null -> start
                total > 0 -> (total - end!!).coerceAtLeast(0L)
                else -> -1L
            }
            if (partial && (actualStart < 0 || total >= 0 && actualStart >= total ||
                    !suffix && end != null && end < actualStart)) {
                val size = if (total >= 0) total.toString() else "*"
                output.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            val remaining = if (!head && (!probe || actualStart != 0L)) {
                if (probe) {
                    data.close()
                    data = upstream.createDataSource()
                }
                readSource { data.open(DataSpec.Builder().setUri(uri).setPosition(actualStart).build()) }
            } else if (total >= 0) total - actualStart else total
            val knownTotal = if (remaining >= 0) actualStart + remaining else total
            val last = when {
                suffix -> knownTotal - 1
                end != null && knownTotal >= 0 -> minOf(end, knownTotal - 1)
                end != null -> end
                knownTotal >= 0 -> knownTotal - 1
                else -> null
            }
            if (partial && (last == null || last < actualStart)) {
                val size = if (knownTotal >= 0) knownTotal.toString() else "*"
                output.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            val length = last?.let { it - actualStart + 1 } ?: -1L
            val headers = buildString {
                append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                if (knownTotal >= 0) append("Accept-Ranges: bytes\r\n")
                if (length >= 0) append("Content-Length: $length\r\n")
                if (partial && last != null) append("Content-Range: bytes $actualStart-$last/${if (knownTotal < 0) "*" else knownTotal}\r\n")
                append("Content-Type: ${contentType(uri)}\r\nConnection: close\r\n\r\n")
            }
            output.write(headers.toByteArray())
            if (head) return
            val buffer = ByteArray(32 * 1024)
            var sent = 0L
            if (window != null && !window.degraded && ranges && knownTotal == fileLength && length > 2 * 1024 * 1024) {
                data.close()
                sent = window.transfer(actualStart, length, output) { lease, offset, count ->
                    val chunk = lease.wrap(source).createDataSource()
                    try {
                        chunk.open(DataSpec.Builder().setUri(uri).setPosition(offset).setLength(count.toLong()).build())
                        val expected = "bytes $offset-${offset + count - 1}/$knownTotal"
                        if (chunk.responseHeaders.none { (k, v) -> k.equals("Content-Range", true) && expected in v })
                            throw IOException("分段范围不匹配")
                        val bytes = ByteArray(count)
                        var n = 0
                        while (n < count) {
                            val read = chunk.read(bytes, n, count - n)
                            if (read <= 0) throw IOException("分段提前结束")
                            n += read
                        }
                        bytes
                    } finally { chunk.close() }
                }
                if (sent == length) return
                data = upstream.createDataSource()
                readSource { data.open(DataSpec.Builder().setUri(uri).setPosition(actualStart + sent).build()) }
            }
            while (!server.isClosed && (length < 0 || sent < length)) {
                val count = if (length < 0) buffer.size else minOf(buffer.size.toLong(), length - sent).toInt()
                val bytes = readSource {
                    val read = data.read(buffer, 0, count)
                    if (read <= 0 && length >= 0) {
                        val scheme = uri.substringBefore(':')
                        if (scheme in listOf("http", "https", "smb")) throw java.net.SocketException("远端媒体提前结束")
                        throw java.io.EOFException("媒体文件提前结束")
                    }
                    read
                }
                if (bytes <= 0) break
                output.write(buffer, 0, bytes)
                sent += bytes
            }
        } finally {
            data.close()
        }
    }

    private fun contentType(value: String): String = when (value.substringBefore('?').substringAfterLast('.').lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv", "mka" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "ts", "m2ts" -> "video/mp2t"
        else -> "application/octet-stream"
    }

    override fun close() {
        synchronized(clients) {
            runCatching { server.close() }
            clients.forEach { runCatching { it.close() } }
            workers.shutdownNow()
        }
        window?.close()
        connections.close()
    }
}
