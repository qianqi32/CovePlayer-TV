package com.coveplayer.client

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import com.coveplayer.core.HttpsOrigin
import java.net.Inet4Address

internal class ServerForm(private val open: (Inet4Address, () -> Unit) -> PhoneSetup) {
    data class Scan(val message: String, val code: Bitmap? = null, val origin: String = "", val multiple: Boolean = false, val pairCode: String = "")
    var scan = Scan("正在获取局域网地址…")
        private set(value) {
            field = value
            changed?.invoke(value)
        }
    private var changed: ((Scan) -> Unit)? = null
    private var fill: ((String, PhoneSetup.Account?) -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private var listener: PhoneSetup? = null
    private var generation = 0
    private var selected: Inet4Address? = null
    private var started = false
    private var pendingAddress: String? = null

    fun discover(address: String) {
        val callback = fill
        if (callback == null) pendingAddress = address else callback(address, null)
    }
    fun bind(onScan: (Scan) -> Unit, onFill: (String, PhoneSetup.Account?) -> Unit) {
        changed = onScan
        fill = onFill
        onScan(scan)
        pendingAddress?.let { onFill(it, null) }
        pendingAddress = null
    }
    fun unbind() {
        changed = null
        fill = null
    }

    fun stop() {
        generation++
        started = false
        listener?.close()
        listener = null
        scan = Scan("扫码已暂停")
    }
    fun received(account: PhoneSetup.Account) {
        generation++
        listener?.close()
        listener = null
        started = true
        scan = Scan("已收到，请核对后登录", multiple = scan.multiple)
        fill?.invoke(account.address, account)
    }

    fun refresh(next: Boolean = false) {
        stop()
        start(next)
    }

    fun start(next: Boolean = false) {
        if (started) return
        if (!lanHttpEnabled) {
            scan = Scan("请先在管理中开启局域网 HTTP")
            return
        }
        started = true
        val owner = generation
        val previous = selected
        scan = Scan("正在生成二维码…")
        kotlin.concurrent.thread(name = "CoveAddServer") {
            val result = runCatching {
                val addresses = PhoneSetup.addresses()
                if (addresses.isEmpty()) throw com.coveplayer.core.ServerError("未找到局域网 IPv4 地址")
                val index = addresses.indexOf(previous)
                val ip = addresses[if (index < 0) 0 else (index + if (next) 1 else 0) % addresses.size]
                open(ip) {
                    main.post { if (owner == generation) scan = scan.copy(message = "已连接，请在浏览器填写") }
                }.use { setup ->
                    val bitmap = setup.code()
                    main.post {
                        if (owner != generation) setup.close() else {
                            selected = ip
                            listener = setup
                            scan = Scan("扫码或在浏览器输入配对码", bitmap, setup.origin, addresses.size > 1, setup.pairCode)
                        }
                    }
                    setup.receive()
                }
            }
            main.post {
                if (owner != generation) return@post
                listener = null
                val account = result.getOrNull()
                if (account != null) received(account)
                else scan = Scan(result.exceptionOrNull()?.let(::failureMessage) ?: "二维码已过期，请刷新", multiple = scan.multiple)
            }
        }
    }
    fun protocol(address: String): String = try {
        HttpsOrigin.normalizeServerAddress(address, allowLanHttp = lanHttpEnabled).substringBefore(":").uppercase()
    } catch (_: Exception) { if (address.trim().startsWith("http://", true)) "HTTP" else "HTTPS" }
}
