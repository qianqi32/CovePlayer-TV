package com.coveplayer.core

import java.net.URI

class HttpsOrigin(address: String, private val allowLanHttp: () -> Boolean = { false }) {
    private val origin = URI(address)
    val cleartext = origin.scheme.equals("http", true)

    init {
        require(origin.host != null && origin.userInfo == null && origin.query == null && origin.fragment == null)
        if (cleartext) {
            if (!allowLanHttp()) throw ServerError("局域网 HTTP 已关闭，请使用 HTTPS 地址或在账号列表中开启")
            if (!isLanAddress(origin.host)) throw ServerError("HTTP 仅支持局域网 IP 地址，其他地址请使用 HTTPS")
        } else require(origin.scheme.equals("https", true))
    }

    companion object {
        // 只接受明确的内网 IP，避免域名解析结果在检查后发生变化。
        fun isLanAddress(host: String): Boolean {
            val ip = host.removeSurrounding("[", "]")
            if (':' in ip) {
                if ('%' in ip) return false
                val address = try { java.net.InetAddress.getByName(ip) } catch (_: java.net.UnknownHostException) { return false }
                return address is java.net.Inet6Address && (address.isLinkLocalAddress || address.isLoopbackAddress ||
                    (address.address[0].toInt() and 0xfe) == 0xfc)
            }
            val parts = ip.split('.')
            if (parts.size != 4) return false
            val bytes = parts.map { part ->
                val value = part.toIntOrNull() ?: return false
                if (value !in 0..255 || value.toString() != part) return false
                value
            }
            return when (bytes[0]) {
                10, 127 -> true
                169 -> bytes[1] == 254
                172 -> bytes[1] in 16..31
                192 -> bytes[1] == 168
                else -> false
            }
        }
    }

    fun allowsResource(url: String): Boolean {
        val target = parse(url) ?: return false
        return target.host != null && target.userInfo == null &&
            (target.scheme.equals("https", true) || cleartext && allowLanHttp() && sameServer(target))
    }

    fun sameServer(url: String): Boolean = parse(url)?.let { sameServer(it) } ?: false

    private fun sameServer(target: URI): Boolean {
        if (!origin.scheme.equals(target.scheme, true) || target.userInfo != null ||
            origin.effectivePort() != target.effectivePort()) return false
        val host = target.host ?: return false
        if (origin.host.equals(host, true)) return true
        // OkHttp 会将 IPv6 字面量压缩为短格式。
        if (':' !in origin.host || ':' !in host || '%' in host || '%' in origin.host) return false
        return try {
            java.net.InetAddress.getByName(origin.host) == java.net.InetAddress.getByName(host)
        } catch (_: java.net.UnknownHostException) {
            false
        }
    }

    private fun parse(url: String) = try { URI(url) } catch (_: java.net.URISyntaxException) { null }

    private fun URI.effectivePort() = if (port != -1) port else if (cleartext) 80 else 443
}
