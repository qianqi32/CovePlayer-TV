@file:Suppress("DEPRECATION_ERROR")

package com.coveplayer.client

import com.coveplayer.core.ServerError
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.*
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConnectionTest {
    private fun failure(status: Int, text: String, type: String = "application/json"): ServerError {
        val transport = serverTransport { call ->
            Response.Builder().request(call.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("error").header("Content-Type", type).body(ResponseBody.create(null, text)).build()
        }
        return assertThrows(ServerError::class.java) {
            transport.request("https://media.example/Items", emptyMap(), null, false)
        }
    }

    @Test fun extractsSafeServerReasonOnly() {
        val value = mcpSecret()
        for (key in listOf("error", "message", "Message", "title", "detail", "ResponseStatus")) {
            val reason = "Invalid parameter token=$value"
            val content = if (key == "ResponseStatus") JSONObject().put("Message", reason) else reason
            val error = failure(400, JSONObject().put(key, content).toString())
            assertEquals(400, error.status)
            assertTrue(error.message!!.contains("请求格式有误（HTTP 400：Invalid parameter"))
            assertFalse(error.message!!.contains(value))
        }
        for (header in listOf("Cookie: a=1; b=", "Authorization: Bearer ", "password = ", "Pw: ", "api_key=", "Basic ")) {
            val message = failure(400, "Invalid $header$value\n$value", "text/plain").message!!
            assertTrue(message.contains("Invalid"))
            assertFalse(message.contains(value))
        }
        assertFalse(failure(400, "bad\n$value", "text/plain").message!!.contains(value))
        assertFalse(failure(400, "x".repeat(5000) + value, "text/plain").message!!.contains(value))
        assertFalse(failure(400, """{"error":"$value"""").message!!.contains(value))
    }

    @Test fun cloudflareAndRedirectKeepStatusAndIgnoreHtml() {
        for (code in listOf(520, 521, 522, 523, 524, 525, 526, 530)) {
            val error = failure(code, "<html>private</html>", "text/html")
            assertEquals(code, error.status)
            assertTrue(error.message!!.contains("源站"))
            assertFalse(error.message!!.contains("private"))
        }
        assertTrue(failure(302, "").routeFailure)
        assertTrue(failure(302, "").message!!.contains("/emby"))
        assertFalse(failure(403, "<html>", "text/html").routeFailure)
    }

    @Test fun separatesNetworkFailuresAndStages() {
        fun message(error: IOException) = failureMessage(assertThrows(IOException::class.java) {
            atStage("登录") { throw error }
        })
        assertTrue(message(UnknownHostException()).contains("DNS"))
        assertTrue(message(ConnectException()).contains("端口"))
        assertTrue(message(SSLPeerUnverifiedException("private")).contains("证书"))
        assertTrue(message(SSLHandshakeException("handshake")).contains("TLS"))
        assertTrue(message(SSLHandshakeException("handshake").apply { initCause(CertificateException()) }).contains("证书"))
        assertTrue(message(EOFException()).contains("提前中断"))
        assertTrue(message(ProtocolException()).contains("反代"))
        assertTrue(message(SocketTimeoutException("connect timed out")).contains("连接服务器超时"))
        assertTrue(message(SocketTimeoutException("Read timed out")).contains("等待服务器响应超时"))
        assertTrue(message(InterruptedIOException("timeout")).contains("请求总耗时超时"))
        for (phase in listOf("DNS 解析", "TCP 连接", "TLS 握手", "发送请求", "等待响应")) {
            val text = networkMessage(SocketTimeoutException(), phase, "代理：系统代理")
            assertTrue(text.contains(phase))
            assertTrue(text.endsWith("· 代理：系统代理"))
        }
        assertTrue(message(UnknownHostException()).endsWith("· 直连"))
    }

    @Test fun ipv4FirstKeepsOrderAndIpv6OnlyHosts() {
        val a = InetAddress.getByName("192.0.2.1")
        val b = InetAddress.getByName("192.0.2.2")
        val v6 = InetAddress.getByName("2001:db8::1")
        val other = InetAddress.getByName("2001:db8::2")
        assertEquals(listOf(b, a, other, v6), ipv4First(listOf(other, b, v6, a)))
        assertEquals(listOf(v6, other), ipv4First(listOf(v6, other)))
    }

    @Test fun selectorTracksSystemChangesAndAvoidsRecursion() {
        val original = ProxySelector.getDefault()
        val selector = AppProxy.Selector()
        val uri = URI("https://media.example/")
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 8000))
        var notified = false
        try {
            ProxySelector.setDefault(object : ProxySelector() {
                override fun select(uri: URI) = listOf(proxy)
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) { notified = true }
            })
            assertEquals(listOf(proxy), selector.select(uri))
            selector.connectFailed(uri, proxy.address(), IOException())
            assertTrue(notified)
            ProxySelector.setDefault(selector)
            assertEquals(listOf(Proxy.NO_PROXY), selector.select(uri))
        } finally {
            ProxySelector.setDefault(original)
        }
    }
}
