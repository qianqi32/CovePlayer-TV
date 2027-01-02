package com.coveplayer.client

import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import javax.net.ssl.*
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient

internal fun OkHttpClient.Builder.configureServerTls() {
    val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    managers.init(null as KeyStore?)
    val trust = managers.trustManagers.filterIsInstance<X509TrustManager>().single()
    val context = SSLContext.getInstance("TLS")
    context.init(null, arrayOf(EndpointTrust(trust, null)), null)
    TrustedCertificates.configure(this, trust, LegacyTls(context.socketFactory, trust))
    if (android.os.Build.VERSION.SDK_INT in 16..20) connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT))
}

private class LegacyTls(private val delegate: SSLSocketFactory, private val system: X509TrustManager) : SSLSocketFactory() {
    private fun enable(socket: Socket): Socket {
        if (android.os.Build.VERSION.SDK_INT !in 16..20) return socket
        try {
            val ssl = socket as SSLSocket
            val protocols = ssl.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }
            if (protocols.isEmpty()) throw SSLHandshakeException("系统不支持 TLS 1.2")
            ssl.enabledProtocols = protocols.toTypedArray()
            return ssl
        } catch (error: Exception) {
            runCatching { socket.close() }
            throw error
        }
    }

    override fun getDefaultCipherSuites() = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites() = delegate.supportedCipherSuites
    override fun createSocket() = enable(delegate.createSocket())
    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
        val pin = TrustedCertificates.expected(host, port)
        val factory = if (pin == null) delegate else SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(EndpointTrust(system, pin)), null)
        }.socketFactory
        return enable(factory.createSocket(s, host, port, autoClose))
    }
    override fun createSocket(host: String, port: Int) = enable(delegate.createSocket(host, port))
    override fun createSocket(host: InetAddress, port: Int) = enable(delegate.createSocket(host, port))
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) =
        enable(delegate.createSocket(host, port, local, localPort))
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) =
        enable(delegate.createSocket(host, port, local, localPort))
}
