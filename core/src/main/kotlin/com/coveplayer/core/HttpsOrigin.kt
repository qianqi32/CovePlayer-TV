package com.coveplayer.core

import java.net.URI

class HttpsOrigin(address: String, private val allowLanHttp: () -> Boolean = { false }) {
    private val origin = URI(address)
    val cleartext = origin.scheme.equals("http", true)
    val endpoint: URI get() = URI(origin.scheme, null, origin.host, origin.port, null, null, null)

    init {
        require(origin.host != null && origin.userInfo == null && origin.query == null && origin.fragment == null)
        if (cleartext) {
            if (!allowLanHttp()) throw ServerError("局域网 HTTP 已关闭，请使用 HTTPS 地址或在账号列表中开启")
            if (!isLanAddress(origin.host)) throw ServerError("HTTP 仅支持局域网 IP 地址，其他地址请使用 HTTPS")
        } else require(origin.scheme.equals("https", true))
    }

    companion object {
        fun normalizeServerAddress(raw: String, port: String = "", preferredScheme: String? = null,
                                   allowLanHttp: Boolean = false): String {
            val cleaned = raw.trim().trimEnd('/')
            if (cleaned.isEmpty()) throw ServerError("请输入服务器地址，例如 emby.example.com")
            val portNumber = if (port.isBlank()) null else {
                val number = port.trim().toIntOrNull()
                if (number == null || number !in 1..65535) throw ServerError("端口范围为 1–65535")
                number
            }
            val withScheme = if ("://" in cleaned) {
                val scheme = cleaned.substringBefore("://").lowercase()
                if (scheme != "http" && scheme != "https") {
                    throw ServerError("仅支持 HTTP 或 HTTPS 地址，例如 emby.example.com")
                }
                scheme + "://" + cleaned.substringAfter("://")
            } else {
                val beforePath = cleaned.substringBefore('/').substringBefore('?').substringBefore('#')
                val hostPart = when {
                    '@' in beforePath -> beforePath.substringAfterLast('@')
                    beforePath.startsWith('[') -> {
                        val end = beforePath.indexOf(']')
                        if (end > 0) beforePath.substring(0, end + 1) else beforePath
                    }
                    else -> beforePath.substringBefore(':')
                }
                val preferred = preferredScheme?.lowercase()?.takeIf { it == "http" || it == "https" }
                val scheme = preferred ?: if (allowLanHttp && isLanAddress(hostPart)) "http" else "https"
                "$scheme://$cleaned"
            }
            val uri = try {
                URI(withScheme)
            } catch (_: java.net.URISyntaxException) {
                throw ServerError("服务器地址格式无效，例如 emby.example.com")
            }
            val host = uri.host
            if (host.isNullOrBlank()) throw ServerError("服务器地址格式无效，例如 emby.example.com")
            if (uri.userInfo != null) throw ServerError("请单独填写用户名和密码")
            if (uri.query != null || uri.fragment != null) {
                throw ServerError("服务器地址不要包含查询参数或 # 片段")
            }
            val scheme = uri.scheme.lowercase()
            val formattedHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
            val finalPort = portNumber ?: uri.port.takeIf { it != -1 }
            val portSuffix = if (finalPort != null) ":$finalPort" else ""
            val path = uri.rawPath.orEmpty().trimEnd('/')
            return "$scheme://$formattedHost$portSuffix$path"
        }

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

    @Volatile var embyStreams = false
    @Volatile var streamUrlPrefix = ""
        private set

    fun alternateStream(url: String): String? {
        if (!embyStreams || !sameServer(url)) return null
        val path = origin.rawPath.trimEnd('/')
        if (path.endsWith("/emby", true)) return null
        val target = URI(url)
        if (!target.rawPath.startsWith("$path/Videos/", true)) return null
        val offset = target.scheme.length + 3 + target.rawAuthority.length + path.length
        return url.substring(0, offset) + "/emby" + url.substring(offset)
    }

    fun rememberStreamPrefix() { streamUrlPrefix = "/emby" }
    fun streamUrl(url: String) = if (streamUrlPrefix.isEmpty()) url else alternateStream(url) ?: url

    fun allowsMedia(url: String): Boolean {
        val target = parse(url) ?: return false
        return target.host != null && target.rawUserInfo == null && target.scheme.lowercase() in setOf("http", "https")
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
