package com.coveplayer.client

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import com.coveplayer.core.HttpsOrigin
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.UUID

internal class PhoneSetup(address: Inet4Address) : Closeable {
    class Account(val address: String, val name: String, val password: String)

    companion object {
        const val TIMEOUT = 120_000L

        fun addresses(): List<Inet4Address> = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }.distinct()

        private const val FORM = """<!doctype html><html lang="zh-CN"><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1"><title>CovePlayer TV</title>
            <style>body{font:17px sans-serif;margin:8vh auto;padding:0 6%;max-width:26rem;background:#14222d;color:white}
            input,button{box-sizing:border-box;width:100%;padding:14px;margin:8px 0 22px;font:inherit;border:0;border-radius:10px}
            button{background:#81e5d2;color:#06272a}</style>
            <h2>CovePlayer TV</h2><p>请仅在可信局域网使用。手机通过 HTTP 明文发送账号和密码，提交后请在电视上确认。</p>
            <form method="post" autocomplete="off">
            <label>Emby 或 Jellyfin 地址<input name="address" type="url" required placeholder="https://example.com"></label>
            <label>用户名<input name="name" required></label><label>密码<input name="password" type="password"></label>
            <button>发送到电视</button></form></html>"""
    }

    private val path = "/" + UUID.randomUUID().toString()
    private val listener = ServerSocket(0, 4, address)
    private val host = "${address.hostAddress}:${listener.localPort}"
    @Volatile private var client: Socket? = null

    fun code(): Bitmap {
        val matrix = QRCodeWriter().encode("http://$host$path", BarcodeFormat.QR_CODE, 384, 384)
        val pixels = IntArray(matrix.width * matrix.height) { index ->
            if (matrix[index % matrix.width, index / matrix.width]) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.RGB_565)
    }

    override fun close() {
        try { listener.close() } finally { client?.close() }
    }

    fun receive(): Account? {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT
        while (!listener.isClosed && SystemClock.elapsedRealtime() < deadline) {
            val socket = listener.accept()
            client = socket
            socket.use {
                if (listener.isClosed) return null
                if (it.inetAddress.isSiteLocalAddress) {
                    it.soTimeout = 4000
                    try {
                        val account = request(it)
                        if (account != null && SystemClock.elapsedRealtime() < deadline) return account
                    } catch (_: IOException) {
                        // 手机浏览器会预建连接，单个连接提前断开时继续等候表单。
                    }
                }
            }
            client = null
        }
        return null
    }

    private fun request(socket: Socket): Account? {
        val input = DataInputStream(socket.getInputStream().buffered())
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            if (header.length >= 16384) return null
            header.append(input.readUnsignedByte().toChar())
        }
        val lines = header.toString().split("\r\n")
        val fields = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        if (fields["host"] != host || !lanHttpEnabled) return null
        if (lines.first() == "GET $path HTTP/1.1") {
            respond(socket, FORM)
            return null
        }
        if (lines.first() != "POST $path HTTP/1.1" || fields["transfer-encoding"] != null ||
            fields["content-type"]?.substringBefore(';') != "application/x-www-form-urlencoded" ||
            fields["origin"]?.let { it != "http://$host" } == true) return null
        val size = fields["content-length"]?.toIntOrNull() ?: return null
        if (size !in 1..16384) return null
        val body = ByteArray(size)
        input.readFully(body)
        val account = try {
            val values = String(body, Charsets.UTF_8).split('&').associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
            }
            val url = values.getValue("address").trim()
            val name = values.getValue("name").trim()
            require(name.isNotBlank() && name.none { it.isISOControl() })
            HttpsOrigin(url) { lanHttpEnabled }
            Account(url, name, values.getValue("password"))
        } catch (_: Exception) {
            respond(socket, "地址或用户名无效，请返回修改。请使用 HTTPS 或局域网 HTTP IP 地址。")
            return null
        }
        respond(socket, "请在电视上核对服务器和用户名，确认登录。")
        return account
    }

    private fun respond(socket: Socket, content: String) {
        val bytes = content.toByteArray()
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(headers.toByteArray())
            write(bytes)
            flush()
        }
    }
}
