@file:Suppress("DEPRECATION_ERROR")

package com.coveplayer.client

import android.os.SystemClock
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.coveplayer.core.HttpsOrigin
import com.coveplayer.core.Stream
import okhttp3.*
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal fun redirectTtl(url: HttpUrl, headers: Headers, now: Long): Long {
    var left = 105000L
    fun date(value: String, pattern: String) = runCatching {
        SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
            isLenient = false
        }.parse(value)?.time
    }.getOrNull()
    for (directive in headers.values("Cache-Control").flatMap { it.split(',') }) {
        val key = directive.substringBefore('=').trim().lowercase()
        if (key in listOf("no-store", "no-cache")) return 0
        if (key == "max-age") {
            val seconds = directive.substringAfter('=').trim(' ', '"').toLongOrNull() ?: return 0
            val age = headers["Age"]?.toLongOrNull()?.coerceAtLeast(0) ?: 0L
            if (seconds <= age) return 0
            left = minOf(left, (seconds - age).coerceAtMost(105) * 1000)
        }
    }
    headers["Expires"]?.let {
        left = minOf(left, (date(it, "EEE, dd MMM yyyy HH:mm:ss z") ?: return 0) - now)
    }
    for (name in url.queryParameterNames()) {
        val key = name.lowercase()
        if (key !in setOf("expires", "expire", "exp", "e", "x-amz-expires")) continue
        for (value in url.queryParameterValues(name)) {
            val n = value?.toLongOrNull()?.takeIf { it > 0 } ?: return 0
            val expiry = when {
                key == "x-amz-expires" -> {
                    val stamp = url.queryParameter("X-Amz-Date") ?: return 0
                    (date(stamp, "yyyyMMdd'T'HHmmss'Z'") ?: return 0) + n.coerceAtMost(604800) * 1000
                }
                n >= 100000000000L -> n
                else -> n * 1000
            }
            left = minOf(left, expiry - now)
        }
    }
    return (left - 15000).coerceIn(0, 90000)
}

internal fun initialRange(request: Request): Boolean {
    val path = request.url().encodedPath().lowercase()
    return request.method() == "GET" && request.header("Range") == null &&
        "/subtitles/" !in path && path.substringAfterLast('.') !in
        setOf("m3u8", "m3u", "mpd", "srt", "vtt", "webvtt", "ass", "ssa", "sub", "idx", "sup", "ttml", "xml", "smi")
}

internal class SessionRedirectCache(
    private val origin: HttpsOrigin,
    private val stream: Stream?,
    private val elapsed: () -> Long = { SystemClock.elapsedRealtime() }
) : Interceptor {
    private val main = stream?.takeUnless { it.hls }?.url?.let { HttpUrl.parse(it) }
    @Volatile private var cached: Pair<HttpUrl, Long>? = null

    override fun intercept(chain: Interceptor.Chain): Response {
        val raw = chain.request()
        val mainRequest = raw.url() == main && raw.method() == "GET"
        val start = raw.newBuilder().tag(SessionRedirectCache::class.java, this)
            .header("Accept-Encoding", "identity").build()
        val range = mainRequest && initialRange(start)
        fun fetch(request: Request): Response {
            if (!range) return chain.proceed(request)
            val first = chain.proceed(request.newBuilder().header("Range", "bytes=0-").build())
            if (first.code() != 400 && first.code() != 416) return first
            first.close()
            return chain.proceed(request)
        }
        if (!mainRequest) return fetch(start)
        val hit = cached
        if (hit != null && elapsed() >= hit.second) cached = null
        else if (hit != null) {
            try {
                val response = fetch(start.newBuilder().url(hit.first).build())
                if (response.isSuccessful) return response
                response.close()
            } catch (error: IOException) {
                if (chain.call().isCanceled() || Thread.currentThread().isInterrupted) throw error
            }
            cached = null
        }
        val original = start.url().toString()
        val preferred = origin.streamUrl(original)
        var response = fetch(start.newBuilder().url(preferred).build())
        if (response.code() in listOf(404, 405) && response.priorResponse() == null) {
            origin.alternateStream(preferred)?.let {
                response.close()
                response = fetch(start.newBuilder().url(it).build())
                if (response.isSuccessful) origin.rememberStreamPrefix()
            }
        }
        val final = response.request().url()
        if (response.priorResponse() != null && !origin.sameServer(final.toString())) stream?.redirected = true
        if (response.isSuccessful && response.priorResponse() != null && final != main) {
            val now = System.currentTimeMillis()
            val ttl = generateSequence(response) { it.priorResponse() }.minOf {
                redirectTtl(it.request().url(), it.headers(), now)
            }
            if (ttl > 0) cached = final to (elapsed() + ttl)
        }
        return response
    }

    // 命中后即使已向解码器交付部分字节，也从原链接的准确偏移继续。
    fun wrap(factory: DataSource.Factory) = DataSource.Factory {
        val source = factory.createDataSource()
        object : DataSource by source {
            @Volatile private var resume: DataSpec? = null
            private var consumed = 0L

            override fun open(spec: DataSpec): Long {
                consumed = 0
                resume = spec.takeIf { cached?.let { hit -> elapsed() < hit.second } == true && it.uri.toString() == stream?.url }
                return source.open(spec)
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                try {
                    val n = source.read(buffer, offset, length)
                    if (n > 0) consumed += n
                    return n
                } catch (error: IOException) {
                    val spec = resume ?: throw error
                    if (Thread.currentThread().isInterrupted || spec.length == consumed) throw error
                    resume = null
                    cached = null
                    runCatching { source.close() }
                    source.open(spec.subrange(consumed))
                    return source.read(buffer, offset, length)
                }
            }

            override fun close() {
                resume = null
                source.close()
            }
        }
    }
}
