package com.coveplayer.client

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build

internal class McpDiscovery(context: Context) {
    private val nsd by lazy { context.getSystemService(Context.NSD_SERVICE) as NsdManager }
    @Volatile private var listener: NsdManager.RegistrationListener? = null

    fun start(port: Int, platform: String, version: String, failure: () -> Unit) {
        stop()
        val callback = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                if (listener === this) { listener = null; failure() }
            }
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
            override fun onServiceRegistered(info: NsdServiceInfo) {
                if (listener !== this) runCatching { nsd.unregisterService(this) }
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
        }
        listener = callback
        try {
            val info = NsdServiceInfo().apply {
                serviceName = "CovePlayer-$platform"
                serviceType = "_coveplayer-mcp._tcp."
                setPort(port)
                if (Build.VERSION.SDK_INT >= 21) {
                    setAttribute("name", "CovePlayer")
                    setAttribute("platform", platform)
                    setAttribute("version", version)
                    setAttribute("path", "/mcp")
                    setAttribute("auth", "bearer")
                }
            }
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, callback)
        } catch (_: Exception) {
            listener = null
            failure()
        }
    }

    fun stop() {
        val old = listener ?: return
        listener = null
        runCatching { nsd.unregisterService(old) }
    }
}
