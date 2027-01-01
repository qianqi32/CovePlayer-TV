@file:Suppress("DEPRECATION_ERROR")

package com.coveplayer.client

import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject

// 不回显凭据字段之后的内容，兼容带空格的密码和多段认证头。
private val sensitive = Regex("""(?i)\b(?:[\w-]*(?:token|password|passwd|cookie|authorization|secret|signature|credential)|pw|pwd|api[_-]?key)["']?\s*[:=]|\b(?:bearer|basic)\s+""")

internal fun Response.serverReason(secrets: List<String> = emptyList()): String {
    val type = header("Content-Type").orEmpty()
    if (type.contains("html", true) || body() == null) return ""
    val text = try {
        peekBody(4096L).string().trimStart('\uFEFF', ' ', '\r', '\n', '\t')
    } catch (_: IOException) {
        // 错误体不可读时，仍保留 HTTP 状态供上层判断是否回退。
        return ""
    }
    val reason = when {
        text.startsWith("{") -> {
            val json = try { JSONObject(text) } catch (_: JSONException) { return "" }
            val status = json.optJSONObject("ResponseStatus")
            listOf(json.opt("error"), json.opt("message"), json.opt("Message"), json.opt("title"),
                json.opt("detail"), status?.opt("Message"), json.optJSONObject("error")?.opt("message"))
                .filterIsInstance<String>().firstOrNull { it.isNotBlank() }.orEmpty()
        }
        text.startsWith("[") || type.contains("json", true) -> return ""
        else -> text
    }
    val line = reason.lineSequence().firstOrNull().orEmpty().trim()
    if ('<' in line || secrets.any { it.isNotBlank() && line.contains(it) }) return ""
    val prefix = sensitive.find(line)?.let { line.take(it.range.first).trimEnd() } ?: line
    return mcpText(prefix).replace(Regex("""[\s\p{Cc}\p{Cf}]+"""), " ").take(120)
}

internal fun serverHttpErrorMessage(code: Int, reason: String): String {
    val (summary, hint) = when (code) {
        301, 302, 307, 308 -> "服务器返回重定向" to "请检查地址或 /emby 路径"
        400 -> "请求格式有误" to "请检查服务器地址或接口兼容性"
        401 -> "认证失败" to "请检查账号或重新登录"
        403 -> "无访问权限" to "请联系服主确认账号或 IP 限制"
        404 -> "资源不存在" to "请检查地址或刷新缓存"
        405 -> "请求方式不受支持" to "请检查客户端或代理配置"
        408 -> "服务器等待请求超时" to "请检查网络后重试"
        429 -> "服务器请求过于频繁" to ""
        500 -> "服务器内部错误" to "请稍后重试"
        501 -> "服务器暂不支持此功能" to "请检查接口兼容性"
        502, 503, 504 -> "网关或上游服务暂时不可用" to "请稍后重试"
        505 -> "服务器不支持当前 HTTP 版本" to "请检查反代配置"
        520 -> "源站响应异常" to "请稍后重试"
        521 -> "源站拒绝连接" to "请联系服主"
        522 -> "源站连接超时" to "请稍后重试"
        523 -> "无法访问源站" to "请检查源站地址和网络"
        524 -> "源站响应超时" to "请稍后重试"
        525 -> "源站 TLS 握手失败" to "请联系服主"
        526 -> "源站 HTTPS 证书无效" to "请联系服主"
        530 -> "CDN 无法访问源站" to "请联系服主检查域名解析"
        else -> "服务器请求失败" to "请稍后重试"
    }
    val detail = if (reason.isBlank() || code in 300..399) "" else "：$reason"
    val advice = if (detail.isEmpty() && hint.isNotEmpty()) "，$hint" else ""
    return "$summary（HTTP $code$detail）$advice"
}

// 同一 Call 的多次连接尝试共用一个监听器，复用连接时从连接池取实际代理。
internal class RequestTrace(val secrets: List<String>) : EventListener() {
    var phase = ""
        private set
    var channel = "直连"
        private set

    private fun route(proxy: Proxy) {
        channel = when {
            proxy.type() == Proxy.Type.DIRECT -> "直连"
            !AppProxy.enabled -> "代理：系统代理"
            AppProxy.embedded -> "代理：Mihomo"
            else -> "代理：局域网代理"
        }
    }

    override fun dnsStart(call: Call, domainName: String) {
        phase = "DNS 解析"
        if (!domainName.equals(call.request().url().host(), true)) channel = "代理：系统代理"
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        route(proxy)
        phase = "TCP 连接"
    }

    override fun secureConnectStart(call: Call) { phase = "TLS 握手" }
    override fun connectionAcquired(call: Call, connection: Connection) { route(connection.route().proxy()) }
    override fun requestHeadersStart(call: Call) { phase = "发送请求" }
    override fun requestHeadersEnd(call: Call, request: okhttp3.Request) {
        if (request.body() == null) phase = "等待响应"
    }
    override fun requestBodyEnd(call: Call, byteCount: Long) { phase = "等待响应" }
    override fun responseHeadersStart(call: Call) { phase = "等待响应" }
}

internal fun networkMessage(error: IOException, phase: String = "", channel: String = "直连"): String {
    val description = error.message.orEmpty()
    val reason = when {
        error is UnknownHostException -> "无法解析域名（DNS 失败），请检查网络或服务器地址"
        error is InterruptedIOException -> {
            when {
                error !is SocketTimeoutException && description == "timeout" ->
                    if (phase.isEmpty()) "请求总耗时超时" else "请求总耗时超时（$phase 阶段）"
                phase.isNotEmpty() -> "$phase 阶段超时"
                description.contains("connect", true) -> "连接服务器超时"
                error is SocketTimeoutException -> "等待服务器响应超时"
                else -> "请求总耗时超时"
            }
        }
        error is ConnectException -> "连接被拒绝或端口不可达，请检查地址、端口和防火墙"
        error is SSLPeerUnverifiedException || error is SSLException &&
            (generateSequence<Throwable>(error) { it.cause }.take(8).any { it is CertificateException } ||
                description.contains("certificat", true) || description.contains("trust anchor", true)) ->
            "HTTPS 证书校验失败，请检查证书链、域名和系统时间"
        error is SSLHandshakeException -> "TLS 握手失败，请检查系统时间和服务器 TLS 协议支持"
        error is SSLException -> "TLS 连接失败，请检查系统时间和 TLS 版本"
        error is EOFException || error is ProtocolException || error.cause is EOFException ||
            description.contains("unexpected end of stream", true) -> "连接被服务器提前中断，请检查反代、CDN 或代理配置"
        else -> "网络请求失败，请检查服务器地址和连接"
    }
    return "$reason · $channel"
}
