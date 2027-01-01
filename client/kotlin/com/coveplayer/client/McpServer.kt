package com.coveplayer.client

import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

internal class McpServer(port: Int, private val token: String, val protocol: McpProtocol) {
    private val listener = ServerSocket(port, 12, InetAddress.getByName("0.0.0.0"))
    val port get() = listener.localPort
    private val workers = ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, ArrayBlockingQueue(8))
    private val sessions = LinkedHashSet<String>()
    private val clients = java.util.Collections.synchronizedSet(mutableSetOf<Socket>())
    init {
        Thread({
            while (!listener.isClosed) {
                val client = try { listener.accept() } catch (_: Exception) { break }
                clients.add(client)
                try {
                    workers.execute {
                        try {
                            try { serve(client) } catch (_: Exception) { runCatching { reply(client, 400) } }
                        } finally {
                            runCatching { client.close() }
                            clients.remove(client)
                        }
                    }
                } catch (_: Exception) {
                    clients.remove(client)
                    runCatching { client.close() }
                }
            }
        }, "CoveMcp").start()
    }

    fun close() {
        listener.close()
        workers.shutdownNow()
        synchronized(clients) {
            clients.forEach { runCatching { it.close() } }
            clients.clear()
        }
    }

    private fun reply(socket: Socket, code: Int, body: String = "", session: String? = null) {
        val bytes = body.toByteArray()
        val reason = mapOf(200 to "OK", 204 to "No Content", 202 to "Accepted", 401 to "Unauthorized",
            403 to "Forbidden", 405 to "Method Not Allowed", 404 to "Not Found", 413 to "Payload Too Large")
        val head = "HTTP/1.1 $code " + (reason[code] ?: "Bad Request") + "\r\nContent-Type: application/json\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\nContent-Length: " + bytes.size + "\r\n" +
            (if (code == 405) "Allow: POST, DELETE\r\n" else "") +
            (session?.let { "MCP-Session-Id: $it\r\n" } ?: "") + "\r\n"
        socket.getOutputStream().apply { write(head.toByteArray()); write(bytes); flush() }
    }

    private fun line(input: BufferedInputStream): String {
        val out = StringBuilder()
        while (out.length < 8192) {
            val ch = input.read()
            if (ch == 10) return out.toString().removeSuffix("\r")
            require(ch in 32..126 || ch == 13)
            out.append(ch.toChar())
        }
        error("header")
    }

    private fun body(input: BufferedInputStream, headers: Map<String, String>): ByteArray? {
        val max = 262144
        val chunked = headers["transfer-encoding"]?.lowercase(Locale.US) == "chunked"
        require(if (chunked) "content-length" !in headers else "transfer-encoding" !in headers)
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        do {
            val length = if (chunked) line(input).substringBefore(';').toLong(16) else headers.getValue("content-length").toLong()
            require(length >= 0)
            if (length > max - out.size()) return null
            var remaining = length.toInt()
            while (remaining > 0) {
                val n = input.read(buffer, 0, minOf(remaining, buffer.size))
                require(n > 0)
                out.write(buffer, 0, n)
                remaining -= n
            }
            if (!chunked || length == 0L) break
            require(line(input).isEmpty())
        } while (true)
        return out.toByteArray()
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 10000
        val ip = socket.inetAddress
        if (!(ip.isLoopbackAddress || ip is Inet4Address && ip.isSiteLocalAddress)) return reply(socket, 403)
        val input = socket.getInputStream().buffered()
        val (method, target) = line(input).split(" ")
        val path = target.substringBefore('?')
        val headers = mutableMapOf<String, String>()
        var size = 0
        while (true) {
            val field = line(input)
            if (field.isEmpty()) break
            size += field.length
            require(size <= 32768 && field.contains(':'))
            val key = field.substringBefore(':').lowercase(Locale.US)
            val value = field.substringAfter(':').trim()
            if (key == "origin" && !validOrigin(value)) return reply(socket, 403)
            if (key in headers) require(key !in uniqueHeaders) else headers[key] = value
        }
        if (!local(headers["host"]?.substringBefore(':'))) return reply(socket, 403)
        if (method == "GET" && path == "/health") return reply(socket, 200, JSONObject().put("ok", true)
            .put("app", "CovePlayer").put("platform", protocol.platform).put("version", protocol.version).toString())
        if (path != "/mcp") return reply(socket, 404)
        val auth = headers["authorization"].orEmpty()
        if (token.isBlank() || !auth.startsWith("Bearer ", ignoreCase = true) ||
            !MessageDigest.isEqual(token.toByteArray(), auth.substring(7).toByteArray())) return reply(socket, 401)
        if (method != "POST" && method != "DELETE") return reply(socket, 405)
        val key = headers["mcp-session-id"]
        synchronized(sessions) {
            if (key != null && key !in sessions) return reply(socket, 404)
            if (method == "DELETE") return reply(socket, if (sessions.remove(key)) 204 else 404)
        }
        val bytes = body(input, headers) ?: return reply(socket, 413)
        if (listener.isClosed) return
        val data = String(bytes, Charsets.UTF_8)
        val parseError = """{"jsonrpc":"2.0","id":null,"error":{"code":-32700,"message":"Parse error"}}"""
        // 在旧版 Android 的递归 JSON 解析器前限制嵌套层数。
        var depth = 0
        var quoted = false
        var escaped = false
        for (c in data) {
            if (escaped) escaped = false
            else if (quoted && c == '\\') escaped = true
            else if (c == '"') quoted = !quoted
            else if (!quoted && (c == '[' || c == '{') && ++depth > 64) return reply(socket, 200, parseError)
            else if (!quoted && (c == ']' || c == '}')) depth--
        }
        val request = try { JSONObject(data) } catch (_: StackOverflowError) { return reply(socket, 200, parseError) } catch (_: Exception) { return reply(socket, 200, parseError) }
        val result = protocol.handle(request, ip.hostAddress.orEmpty()) ?: return reply(socket, 202)
        val session = if (request.optString("method") == "initialize" && result.has("result")) synchronized(sessions) {
            if (sessions.size >= 64) sessions.remove(sessions.first())
            mcpSecret().also { sessions.add(it) }
        } else null
        reply(socket, 200, result.toString(), session)
    }

    companion object {
        private val uniqueHeaders = setOf("content-length", "host", "authorization", "transfer-encoding", "mcp-session-id")
        fun local(host: String?): Boolean {
            if (host == "localhost") return true
            if (host == null || !host.matches(Regex("""(0|[1-9]\d{0,2})(\.(0|[1-9]\d{0,2})){3}"""))) return false
            val v = host.split('.').map { it.toInt() }
            return v.all { it <= 255 } && (v[0] == 127 || v[0] == 10 || v[0] == 192 && v[1] == 168 || v[0] == 172 && v[1] in 16..31)
        }
        fun validOrigin(raw: String) = runCatching {
            val origin = URI(raw)
            origin.scheme in listOf("http", "https") && origin.userInfo == null && origin.path.isNullOrEmpty() &&
                origin.query == null && origin.fragment == null && (local(origin.host) || origin.host == "[::1]" || origin.host == "::1")
        }.getOrDefault(false)
    }
}
