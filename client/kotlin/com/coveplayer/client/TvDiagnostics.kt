@file:Suppress("DEPRECATION_ERROR")

package com.coveplayer.client

import android.content.Context
import android.os.SystemClock
import okhttp3.*
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

// 仅记录固定事件与数字，不采集请求、响应、标题、异常消息或设备标识。
internal object TvDiagnostics {
    private var store: android.content.SharedPreferences? = null
    @Synchronized fun install(context: Context) {
        if (store != null) return
        store = context.applicationContext.getSharedPreferences("tv-diagnostics", Context.MODE_PRIVATE)
        val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val frames = error.stackTrace.filter { it.className.startsWith("com.coveplayer.") }.take(6)
                    .joinToString(" ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                record("崩溃 ${error.javaClass.simpleName} $frames", true)
            } finally { previous.uncaughtException(thread, error) }
        }
    }
    @Synchronized fun record(event: String, immediate: Boolean = false) {
        val prefs = store ?: return
        val rows = prefs.getString("events", "").orEmpty().lines().takeLast(79)
        val line = "${System.currentTimeMillis()} $event"
        val edit = prefs.edit().putString("events", (rows + line).joinToString("\n"))
        if (immediate) edit.commit() else edit.apply()
    }
    fun report() = "CovePlayer TV · Android API ${android.os.Build.VERSION.SDK_INT}\n" + store?.getString("events", "暂无记录")

    fun diagnose(address: String): String {
        val lines = mutableListOf<String>()
        val start = SystemClock.elapsedRealtime()
        val listener = object : EventListener() {
            var dns = start
            var connect = start
            var tls = 0L
            override fun dnsStart(call: Call, domainName: String) { dns = SystemClock.elapsedRealtime() }
            override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
                lines.add("DNS · ${SystemClock.elapsedRealtime() - dns} ms · ${inetAddressList.size} 个地址")
            }
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                connect = SystemClock.elapsedRealtime()
                lines.add("连接方式 · ${if (AppProxy.embedded && proxy.type() == Proxy.Type.HTTP) "Mihomo" else proxy.type().name}")
            }
            override fun secureConnectStart(call: Call) {
                tls = SystemClock.elapsedRealtime()
                lines.add("TCP / 隧道 · ${tls - connect} ms")
            }
            override fun secureConnectEnd(call: Call, handshake: Handshake?) {
                lines.add("TLS · ${SystemClock.elapsedRealtime() - tls} ms · ${handshake?.tlsVersion()?.javaName()}")
            }
            override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
                if (tls == 0L) lines.add("TCP · ${SystemClock.elapsedRealtime() - connect} ms")
            }
        }
        val client = http.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .eventListener(listener).callTimeout(12, TimeUnit.SECONDS).build()
        try {
            client.newCall(Request.Builder().url(address.trimEnd('/') + "/System/Info/Public").build()).execute().use {
                lines.add("HTTP ${it.code()} · 总耗时 ${SystemClock.elapsedRealtime() - start} ms")
            }
        } catch (error: Exception) {
            lines.add("诊断失败 · ${error.javaClass.simpleName}")
        }
        record(lines.joinToString(" / "))
        return lines.joinToString("\n")
    }
}
