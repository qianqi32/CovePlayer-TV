package com.coveplayer.client

import android.content.SharedPreferences
import android.os.SystemClock
import com.coveplayer.core.HttpsOrigin
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal class ProxyEndpoint private constructor(val label: String, val proxy: Proxy) {
    companion object {
        fun parse(raw: String): ProxyEndpoint? {
            val uri = try { URI(raw.trim()) } catch (_: java.net.URISyntaxException) { return null }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            val type = when (scheme) {
                "http" -> Proxy.Type.HTTP
                "socks5" -> Proxy.Type.SOCKS
                else -> return null
            }
            val host = uri.host?.removeSurrounding("[", "]") ?: return null
            if (!HttpsOrigin.isLanAddress(host) || uri.port !in 1..65535 || uri.rawUserInfo != null ||
                uri.rawQuery != null || uri.rawFragment != null || uri.rawPath !in listOf("", "/")) return null
            val display = if (':' in host) "[$host]" else host
            return ProxyEndpoint("$scheme://$display:${uri.port}", Proxy(type, InetSocketAddress(host, uri.port)))
        }
    }
}

// 只供本应用的网络客户端使用，不替换 Android 的默认代理。
internal object AppProxy {
    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var configured: ProxyEndpoint? = null
    val embedded get() = nodeEngine != null && prefs?.getBoolean("useMihomo", false) == true
    val endpoint get() = if (embedded) "Mihomo · 节点 ${(prefs?.getInt("nodeIndex", 0) ?: 0) + 1}" else configured?.label
    val enabled get() = prefs?.getBoolean("proxyEnabled", false) == true
    val mediaHttp2 get() = prefs?.getBoolean("mediaHttp2", false) == true
    val media get() = prefs?.getBoolean("proxyMedia", false) == true

    fun load(network: SharedPreferences) {
        configured = ProxyEndpoint.parse(network.getString("proxyEndpoint", null).orEmpty())
        prefs = network
        if (!embedded || !enabled) NodeSubscription.stopIfDisabled()
    }

    fun serverKey(address: URI) = "proxyServer-" + originKey(address)

    private fun select(target: URI, owner: URI?, playback: Boolean): Proxy? {
        if (!enabled) return null
        val host = target.host ?: return Proxy.NO_PROXY
        if (host.equals("localhost", true) || HttpsOrigin.isLanAddress(host) || playback && !media ||
            prefs?.getBoolean(serverKey(owner ?: target), true) == false) return Proxy.NO_PROXY
        if (embedded) return NodeSubscription.proxy(requireNotNull(prefs))
        return configured?.proxy ?: Proxy.NO_PROXY
    }

    class Selector(private val owner: URI? = null, private val playback: Boolean = false) : ProxySelector() {
        private val system get() = ProxySelector.getDefault()?.takeUnless { it === this }
        override fun select(uri: URI): List<Proxy> {
            val route = AppProxy.select(uri, owner, playback)
            return if (route != null) listOf(route) else system?.select(uri) ?: listOf(Proxy.NO_PROXY)
        }

        override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {
            if (!enabled) system?.connectFailed(uri, sa, ioe)
        }
    }

    @JvmStatic fun mediaProxy(url: URL, server: HttpsOrigin): Proxy? =
        select(URI(url.protocol, null, url.host, url.port, null, null, null), server.endpoint, true)
}

private fun originKey(uri: URI): String {
    val host = uri.host ?: uri.rawAuthority.substringAfterLast('@').substringBefore(':')
    val port = if (uri.port >= 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
    return "${uri.scheme.lowercase(Locale.ROOT)}://${host.lowercase(Locale.ROOT)}:$port"
}

internal class RateLimited(seconds: Long, reason: String = "") : java.net.ProtocolException(
    serverHttpErrorMessage(429, reason) + "，请在 $seconds 秒后重试")

// 只存来源和单调时钟截止时间，不保存路径、查询参数或认证信息。
internal object RequestCooldown {
    private class Limit(val until: Long, val backoff: Long)
    private val limits = mutableMapOf<String, Limit>()

    @Synchronized fun check(uri: URI) {
        if (limits.isEmpty()) return
        val key = originKey(uri)
        val entry = limits[key] ?: return
        val remaining = entry.until - SystemClock.elapsedRealtime()
        if (remaining > 0) throw RateLimited((remaining + 999) / 1000)
    }

    @JvmOverloads
    @Synchronized fun limit(uri: URI, retryAfter: String?, reason: String = ""): RateLimited {
        val now = SystemClock.elapsedRealtime()
        val key = originKey(uri)
        limits.entries.iterator().run { while (hasNext()) if (next().value.until < now - 120_000) remove() }
        val previous = limits[key]
        // 同一批并发海报的 429 只算一轮，不让一次刷屏直接耗尽退避档位。
        val delay = when {
            previous == null -> 5L
            previous.until > now -> previous.backoff
            else -> minOf(previous.backoff * 2, 120L)
        }
        val value = retryAfter?.trim().orEmpty()
        val seconds = value.toLongOrNull()?.takeIf { it >= 0 } ?: if (value.isEmpty()) null else {
            val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
                isLenient = false
            }
            val date = format.parse(value, java.text.ParsePosition(0))
            date?.let { (it.time - System.currentTimeMillis() + 999) / 1000 }
        }
        val until = maxOf(previous?.until ?: 0L, now + (seconds ?: delay).coerceIn(1, 86400) * 1000)
        limits[key] = Limit(until, delay)
        return RateLimited((until - now + 999) / 1000, reason)
    }

    @Synchronized fun success(uri: URI) {
        if (limits.isEmpty()) return
        val key = originKey(uri)
        val limit = limits[key] ?: return
        if (limit.until <= SystemClock.elapsedRealtime()) limits.remove(key)
    }
}
