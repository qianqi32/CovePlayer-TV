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
internal class MediaRelay(private val source: DataSource.Factory, private val uri: String) : Closeable {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val path = "/${UUID.randomUUID()}"
    val url = "http://127.0.0.1:${server.localPort}$path"
    private val clients = mutableSetOf<Socket>()
    private val workers = Executors.newFixedThreadPool(4)
    private val range = Regex("bytes=(\\d+)-(\\d*)", RegexOption.IGNORE_CASE)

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
                                    socket.use { serve(it) }
                                } catch (_: IOException) {
                                    // 定位时内核会主动断开旧连接，读取失败也由内核按中断的响应处理。
                                } finally {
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

    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
        val request = reader.readLine()?.split(' ') ?: return
        if (request.getOrNull(1) != path || request[0] !in listOf("GET", "HEAD")) return
        var start = 0L
        var end: Long? = null
        var partial = false
        while (true) {
            val header = reader.readLine() ?: return
            if (header.isEmpty()) break
            if (header.startsWith("Range:", true)) {
                val match = range.matchEntire(header.substringAfter(':').trim()) ?: return
                start = match.groupValues[1].toLongOrNull() ?: return
                end = match.groupValues[2].toLongOrNull()
                if (end != null && end < start) return
                partial = true
            }
        }
        val output = socket.getOutputStream()
        val data = source.createDataSource()
        try {
            val remaining = data.open(DataSpec.Builder().setUri(uri).setPosition(start).build())
            val total = if (remaining >= 0) start + remaining else -1
            if (remaining == 0L && partial) {
                output.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\n\r\n".toByteArray())
                return
            }
            if (remaining < 0 && end == null && start == 0L) partial = false
            val last = if (remaining >= 0) minOf(end ?: Long.MAX_VALUE, total - 1) else end
            val length = last?.let { it - start + 1 } ?: -1L
            val headers = buildString {
                append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                if (total >= 0) append("Accept-Ranges: bytes\r\n")
                if (length >= 0) append("Content-Length: $length\r\n")
                if (partial && last != null) append("Content-Range: bytes $start-$last/${if (total < 0) "*" else total}\r\n")
                append("Content-Type: application/octet-stream\r\nConnection: close\r\n\r\n")
            }
            output.write(headers.toByteArray())
            if (request[0] == "HEAD") return
            val buffer = ByteArray(64 * 1024)
            var sent = 0L
            while (!server.isClosed && (length < 0 || sent < length)) {
                val count = if (length < 0) buffer.size else minOf(buffer.size.toLong(), length - sent).toInt()
                val bytes = data.read(buffer, 0, count)
                if (bytes < 0) break
                output.write(buffer, 0, bytes)
                sent += bytes
            }
        } finally {
            data.close()
        }
    }

    override fun close() {
        synchronized(clients) {
            server.close()
            clients.forEach { it.close() }
            workers.shutdownNow()
        }
    }
}
