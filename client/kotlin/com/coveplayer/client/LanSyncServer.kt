package com.coveplayer.client

import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 仅绑定局域网的配置同步服务。载荷始终使用 AES-256-GCM 加密。 */
internal class LanSyncServer(private val store: LanSyncStore, port: Int = 18934) {
    private val listener = ServerSocket(port, 8, InetAddress.getByName("0.0.0.0"))
    val port get() = listener.localPort
    private val random = SecureRandom()

    init { Thread({ while (!listener.isClosed) runCatching { listener.accept() }.getOrNull()?.let { serve(it) } }, "CoveLanSync").start() }
    fun close() = runCatching { listener.close() }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 10000
            val source = socket.inetAddress
            if (!(source.isLoopbackAddress || source is Inet4Address && source.isSiteLocalAddress)) return
            val input = BufferedInputStream(socket.getInputStream())
            val request = readRequest(input) ?: return
            if (request.first != "POST") { reply(socket, 404, "{}"); return }
            if (request.second == "/sync") {
                val body = JSONObject(String(request.third, Charsets.UTF_8))
                val deviceId = body.optString("deviceId")
                val nonce = decode(body.optString("nonce"))
                val ciphertext = decode(body.optString("ciphertext"))
                if (nonce.size != 12 || ciphertext.size < 16) { reply(socket, 400, "{}"); return }
                try {
                    decrypt(deviceId, nonce, ciphertext)
                    reply(socket, 200, JSONObject().put("ok", true).put("deviceId", deviceId).put("appliedGroups", 0).toString())
                } catch (_: Exception) { reply(socket, 401, "{}") }
                return
            }
            if (request.second != "/pair") { reply(socket, 404, "{}"); return }
            val body = JSONObject(String(request.third, Charsets.UTF_8))
            val pairingId = body.optString("pairingId")
            val key = decode(body.optString("key"))
            if (!store.consumePairing(pairingId, key)) { reply(socket, 401, "{}"); return }
            val deviceId = body.optString("deviceId").ifBlank { randomId() }
            store.saveDevice(deviceId, key, body.optString("deviceName", "手机"))
            reply(socket, 200, JSONObject().put("deviceId", deviceId).put("expiresIn", 86400).toString())
        } finally {
            runCatching { socket.close() }
        }
    }

    fun decrypt(deviceId: String, nonce: ByteArray, ciphertext: ByteArray): ByteArray {
        if (android.os.Build.VERSION.SDK_INT < 19) throw UnsupportedOperationException("局域网同步需要 Android 4.4 或更高版本")
        val key = store.keyFor(deviceId) ?: throw SecurityException("device revoked")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        return cipher.doFinal(ciphertext)
    }

    fun encrypt(deviceId: String, plain: ByteArray): JSONObject {
        if (android.os.Build.VERSION.SDK_INT < 19) throw UnsupportedOperationException("局域网同步需要 Android 4.4 或更高版本")
        val key = store.keyFor(deviceId) ?: throw SecurityException("device revoked")
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        return JSONObject().put("nonce", encode(nonce)).put("ciphertext", encode(cipher.doFinal(plain)))
    }

    private fun readRequest(input: BufferedInputStream): Triple<String, String, ByteArray>? {
        val line = readLine(input) ?: return null
        val parts = line.split(" ")
        if (parts.size != 3) return null
        var length = 0
        while (true) {
            val header = readLine(input) ?: return null
            if (header.isEmpty()) break
            if (header.startsWith("content-length:", true)) length = header.substringAfter(':').trim().toIntOrNull() ?: return null
        }
        if (length !in 0..262144) return null
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) { val n = input.read(body, offset, length - offset); if (n <= 0) return null; offset += n }
        return Triple(parts[0], parts[1].substringBefore('?'), body)
    }
    private fun readLine(input: BufferedInputStream): String? { val out = StringBuilder(); while (true) { val c = input.read(); if (c < 0) return null; if (c == 10) return out.toString().removeSuffix("\r"); out.append(c.toChar()); if (out.length > 8192) return null } }
    private fun reply(socket: Socket, code: Int, body: String) { val bytes = body.toByteArray(); val head = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"; socket.getOutputStream().apply { write(head.toByteArray()); write(bytes); flush() } }
    private fun randomId(): String = encode(ByteArray(12).also(random::nextBytes))
    private fun encode(value: ByteArray) = Base64.encodeToString(value, Base64.NO_WRAP)
    private fun decode(value: String) = runCatching { Base64.decode(value, Base64.NO_WRAP) }.getOrDefault(ByteArray(0))
}
