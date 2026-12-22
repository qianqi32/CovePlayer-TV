@file:Suppress("DEPRECATION_ERROR")

package com.coveplayer.client

import android.content.SharedPreferences
import com.coveplayer.core.ServerError
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.UUID

internal interface NodeEngine {
    fun invoke(action: String, data: String = "", index: Int = 0, key: String = ""): JSONObject
}

internal class NodeSubscription(val source: String, val data: String) {
    val names by lazy {
        val rows = requireNotNull(nodeEngine).invoke("list", data).getJSONArray("Names")
        List(rows.length()) { rows.getString(it).filterNot(Char::isISOControl).take(90) }
    }

    fun delay(index: Int) = requireNotNull(nodeEngine).invoke("delay", data, index).getInt("Delay")

    fun activate(settings: SharedPreferences, index: Int) {
        require(index in names.indices)
        val json = JSONObject().put("source", source).put("data", data).put("index", index)
        val encrypted = TokenKey.encrypt("mihomo", json.toString())
        synchronized(Companion) {
            start(data, index)
            settings.edit().putString("nodeSubscription", encrypted).putInt("nodeIndex", index)
                .putBoolean("useMihomo", true).putBoolean("proxyEnabled", true).apply()
        }
    }

    companion object {
        private const val MAX_BYTES = 2 * 1024 * 1024
        private val key by lazy { UUID.randomUUID().toString() }
        @Volatile private var route: Proxy? = null

        fun read(input: String): NodeSubscription {
            val text = input.trim()
            if (!text.startsWith("https://", true)) {
                if (text.startsWith("http://", true)) throw ServerError("订阅地址须使用 HTTPS")
                if (text.toByteArray().size > MAX_BYTES) throw ServerError("订阅不能超过 2 MiB")
                return NodeSubscription("", text)
            }
            val uri = URI(text)
            if (uri.host == null || uri.userInfo != null) throw ServerError("订阅地址无效")
            val request = Request.Builder().url(text).build()
            fun fetch(direct: Boolean): String {
                val builder = http.newBuilder().followRedirects(true).followSslRedirects(false)
                if (direct) builder.proxy(Proxy.NO_PROXY)
                builder.build().newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw ServerError("订阅请求失败（HTTP ${response.code()}）")
                    val body = response.body()?.source() ?: throw ServerError("订阅为空")
                    if (body.request(MAX_BYTES + 1L)) throw ServerError("订阅不能超过 2 MiB")
                    return body.readUtf8()
                }
            }
            val data = try { fetch(true) } catch (e: IOException) {
                if (!AppProxy.enabled || e is RateLimited) throw e
                fetch(false)
            }
            return NodeSubscription(text, data)
        }

        private fun saved(settings: SharedPreferences): JSONObject {
            val value = settings.getString("nodeSubscription", null) ?: throw ServerError("请先导入订阅")
            return JSONObject(TokenKey.decrypt("mihomo", value))
        }

        fun restore(settings: SharedPreferences): NodeSubscription {
            val json = saved(settings)
            return NodeSubscription(json.getString("source"), json.getString("data"))
        }

        private fun start(data: String, index: Int): Proxy {
            val port = requireNotNull(nodeEngine).invoke("start", data, index, key).getInt("Port")
            return Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)).also { route = it }
        }

        @Synchronized fun proxy(settings: SharedPreferences): Proxy {
            route?.let { return it }
            return try {
                val json = saved(settings)
                start(json.getString("data"), json.getInt("index"))
            } catch (e: Exception) { throw IOException("内置代理启动失败，请检查订阅", e) }
        }

        fun authorization(proxy: Proxy): String? = if (route == proxy) "Bearer $key" else null

        fun stopIfDisabled() {
            if (route == null) return
            kotlin.concurrent.thread(name = "CoveProxyStop") {
                synchronized(this) {
                    if (AppProxy.embedded && AppProxy.enabled) return@thread
                    stop()
                }
            }
        }

        private fun stop() {
            if (route != null) nodeEngine?.invoke("stop")
            route = null
        }
    }
}
