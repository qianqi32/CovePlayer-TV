@file:Suppress("DEPRECATION_ERROR")

package com.coveplayer.client

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.text.DateFormat
import java.util.Locale
import javax.net.ssl.*
import okhttp3.OkHttpClient

internal fun certificateKey(host: String, port: Int) = host.lowercase(Locale.US).removeSurrounding("[", "]").let {
    if (':' in it) "[$it]:$port" else "$it:$port"
}

internal fun fingerprint(leaf: X509Certificate) = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
    .joinToString(":") { "%02X".format(Locale.US, it.toInt() and 255) }

internal class RejectedCertificate(val leaf: X509Certificate, cause: CertificateException? = null) :
    CertificateException("证书不受信任或指纹已更改", cause)

internal class CertificatePrompt(val endpoint: String, val leaf: X509Certificate, cause: Throwable) :
    java.io.IOException("服务器证书未信任", cause)

internal object TrustedCertificates {
    @Volatile private var storage: SharedPreferences? = null
    @Volatile private var pins = emptyMap<String, String>()
    @Volatile private var retired = emptySet<Pair<String, String>>()

    @Synchronized fun load(context: Context) {
        if (storage != null) return
        val prefs = context.applicationContext.getSharedPreferences("server-certificates", Context.MODE_PRIVATE)
        pins = prefs.all.mapValues { it.value as String }
        storage = prefs
    }

    fun expected(host: String, port: Int) = pins[certificateKey(host, port)]

    @Synchronized private fun change(activity: Activity, key: String, value: String?): Boolean {
        if (storage?.edit()?.putString(key, value)?.commit() != true) {
            TvDialogs.showInfoPanel(activity, "保存失败", "请检查电视可用存储空间")
            return false
        }
        pins[key]?.let { retired = retired + (key to it) }
        pins = if (value == null) pins - key else pins + (key to value)
        http.connectionPool().evictAll()
        return true
    }

    fun confirm(activity: Activity, problem: CertificatePrompt, retry: () -> Unit) {
        val leaf = problem.leaf
        val key = problem.endpoint
        val date = DateFormat.getDateInstance()
        val digest = fingerprint(leaf)
        if (pins.containsKey(key)) {
            TvDialogs.showInfoPanel(activity, "证书已变化，已阻止连接",
                "$key\n新指纹 SHA-256\n$digest\n请先向管理员核对，再到「信任的服务器证书」撤销旧记录。")
            return
        }
        TvDialogs.showConfirmPanel(activity, "确认服务器证书",
            "$key\n颁发者  ${leaf.issuerX500Principal.name.take(160)}\n有效期  ${date.format(leaf.notBefore)} 至 ${date.format(leaf.notAfter)}" +
                "\nSHA-256\n$digest\n请与管理员独立核对指纹。确认后仅信任此地址和端口的这张证书。",
            "信任并重试", danger = true, onConfirm = { if (change(activity, key, digest)) retry() })
    }

    fun manage(activity: Activity) {
        val items = pins.toSortedMap()
        if (items.isEmpty()) {
            TvDialogs.showInfoPanel(activity, "信任的服务器证书", "暂无手动信任的证书")
            return
        }
        TvDialogs.showSelectionPanel(activity, "信任的服务器证书", items.map { (key, digest) ->
            key to {
                TvDialogs.showConfirmPanel(activity, "撤销证书信任", "$key\nSHA-256\n$digest",
                    "撤销", danger = true, onConfirm = { change(activity, key, null) })
            }
        })
    }

    fun configure(builder: OkHttpClient.Builder, system: X509TrustManager, factory: SSLSocketFactory) {
        val verifier = OkHttpClient().hostnameVerifier()
        builder.sslSocketFactory(factory, system).hostnameVerifier { host, session ->
            val expected = expected(host, session.peerPort)
            if (expected == null) verifier.verify(host, session)
            else fingerprint(session.peerCertificates.first() as X509Certificate) == expected
        }.addNetworkInterceptor { chain ->
            val url = chain.request().url()
            if (url.isHttps) {
                val key = certificateKey(url.host(), url.port())
                val pin = pins[key]
                if (pin != null || retired.any { it.first == key }) {
                    // OkHttp 4 的清理链可能剔除自签证书，核对实际 TLS 会话中的叶证书。
                    val socket = chain.connection()?.socket() as? SSLSocket
                    val cert = socket?.session?.peerCertificates?.firstOrNull() as? X509Certificate
                        ?: throw SSLPeerUnverifiedException("无法核对服务器证书")
                    val actual = fingerprint(cert)
                    if (if (pin != null) pin != actual else (key to actual) in retired)
                        throw SSLPeerUnverifiedException("服务器证书已变化或被撤销")
                }
            }
            chain.proceed(chain.request())
        }
    }
}

// API 17 没有 X509ExtendedTrustManager。仅为当前 TLS 目标创建专属上下文，不向其他主机共享例外。
internal class EndpointTrust(private val system: X509TrustManager, private val pin: String?) :
    X509TrustManager by system {
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException("服务器未提供证书")
        if (pin != null) {
            if (pin != fingerprint(leaf)) throw RejectedCertificate(leaf)
            leaf.checkValidity()
            return
        }
        try {
            system.checkServerTrusted(chain, authType)
        } catch (error: CertificateException) {
            throw RejectedCertificate(leaf, error)
        }
    }
}
