@file:Suppress("DEPRECATION_ERROR", "DEPRECATION")

package com.coveplayer.client

import com.coveplayer.core.HttpsOrigin
import com.coveplayer.core.Stream
import okhttp3.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.security.KeyStore
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class MediaSessionTest {
    private val root = "https://origin.example"
    private val url = "$root/Videos/v/stream.mp4"
    private val origin = HttpsOrigin(root).apply { embyStreams = true }
    private val stream = Stream(url, emptyMap(), false, "v", "s", "", "DirectPlay", 0, null, null)
    private val request = Request.Builder().url(url).build()

    @Test fun signatureLimits() {
        fun ttl(query: String, vararg headers: String) = redirectTtl(HttpUrl.parse("$url?$query")!!,
            Headers.of(*headers), 1704067200000L)
        assertEquals(90000L, ttl(""))
        for (key in listOf("expires", "expire", "exp", "e"))
            assertEquals(5000L, ttl("$key=1704067220"))
        assertEquals(15000L, ttl("X-Amz-Date=20240101T000000Z&X-Amz-Expires=30"))
        assertEquals(0L, ttl("exp=1704067201"))
        assertEquals(0L, ttl("", "Cache-Control", "no-store"))
        assertEquals(15000L, ttl("", "Cache-Control", "private, max-age=30"))
        assertEquals(5000L, ttl("", "Expires", "Mon, 01 Jan 2024 00:00:20 GMT"))
    }

    private fun response(r: Request, status: Int) = Response.Builder().request(r)
        .protocol(Protocol.HTTP_1_1).message("fixture").code(status).body(ResponseBody.create(null, "")).build()

    @Test fun rangeWithdrawalAndPrefix() {
        assertTrue(initialRange(request))
        for (ext in listOf("m3u8", "MPD", "srt", "vtt", "ass"))
            assertFalse(initialRange(request.newBuilder().url("$url.$ext?q=1").build()))
        assertFalse(initialRange(request.newBuilder().head().build()))
        assertFalse(initialRange(request.newBuilder().header("Range", "bytes=7-").build()))
        for (code in listOf(400, 416)) {
            val calls = mutableListOf<String?>()
            val client = OkHttpClient.Builder().addInterceptor(SessionRedirectCache(origin, stream) { 0 })
                .addInterceptor { chain ->
                    val r = chain.request()
                    calls.add(r.header("Range"))
                    response(r, when {
                        calls.size == 1 -> code
                        "/emby/" !in r.url().encodedPath() -> 405
                        else -> 200
                    })
                }.build()
            client.newCall(request).execute().use { assertTrue(it.isSuccessful) }
            assertEquals("bytes=0-", calls[0])
            assertNull(calls[1])
            assertEquals("/emby", origin.streamUrlPrefix)
        }
    }

    @Test fun cacheFallsBackToOriginalAfterIoFailure() {
        val hosts = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor(SessionRedirectCache(origin, stream) { 0 })
            .addInterceptor { chain ->
                val r = chain.request()
                hosts.add(r.url().host())
                if (hosts.size == 2) throw IOException("expired")
                val redirect = response(r, 302).newBuilder().body(null).build()
                val final = r.newBuilder().url("http://cdn.example/video").build()
                response(final, 200).newBuilder().priorResponse(redirect).build()
            }.build()
        repeat(2) { client.newCall(request).execute().use { assertTrue(it.isSuccessful) } }
        assertEquals(listOf("origin.example", "cdn.example", "origin.example"), hosts)
        assertTrue(stream.redirected)
    }

    @Test fun crossOriginStripsSecrets() {
        val headers = mapOf("Authorization" to "private", "Cookie" to "private",
            "X-Emby-Token" to "sample-token", "X-Emby-Device-Id" to "tv")
        for (scheme in listOf("https", "http")) {
            val target = request.newBuilder().url("$scheme://cdn.example/stream").header("Range", "bytes=8-")
            headers.forEach { (k, v) -> target.header(k, v) }
            val safe = origin.resourceRequest(target.build(), headers, true)
            for (name in headers.keys) assertNull(safe.header(name))
            assertEquals("bytes=8-", safe.header("Range"))
            assertEquals("identity", safe.header("Accept-Encoding"))
        }
        assertEquals("private", origin.resourceRequest(request, headers, true).header("Authorization"))
        assertThrows(IOException::class.java) {
            origin.resourceRequest(request.newBuilder().url("https://user:pass@cdn.example").build(), headers, true)
        }
        assertFalse(origin.allowsMedia("file:///etc/foo"))
        assertFalse(origin.allowsResource("http://cdn.example/stream"))
    }

    @Test fun expiredStreamRestoresTracksAndStopsAfterTwoAttempts() {
        val video = com.coveplayer.core.Video("v", "", "", false, false, 0, emptyList(), "", "", null, null, null, 0, false)
        var playback = PlaybackRequest(video, 0, audio = 2, subtitle = 3, secondarySubtitle = 4)
        assertFalse(playback.canRefresh(stream, PlaybackFailure.FORBIDDEN))
        stream.redirected = true
        stream.activeKernel = "MPV"
        assertFalse(playback.canRefresh(stream, PlaybackFailure.AUTH))
        for (failure in listOf(PlaybackFailure.FORBIDDEN, PlaybackFailure.MISSING)) {
            assertTrue(playback.canRefresh(stream, failure))
            playback = playback.refreshed(stream, 12345)
            assertEquals("MPV", playback.kernel)
            assertEquals(12345L, playback.positionMs)
            assertFalse(playback.resumeBack)
            assertEquals(listOf(2, 3, 4), listOf(playback.audio, playback.subtitle, playback.secondarySubtitle))
        }
        assertFalse(playback.canRefresh(stream, PlaybackFailure.MISSING))
        assertTrue("mpeg2video" in declaredVideoCodecs(true))
    }

    @Test fun exactCertificateAndPort() {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        val system = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
        val leaf = system.acceptedIssuers.first { runCatching { it.checkValidity() }.isSuccess }
        val pin = fingerprint(leaf)
        EndpointTrust(system, pin).checkServerTrusted(arrayOf(leaf), "RSA")
        assertThrows(RejectedCertificate::class.java) {
            EndpointTrust(system, pin.reversed()).checkServerTrusted(arrayOf(leaf), "RSA")
        }
        assertNotEquals(certificateKey("tv", 443), certificateKey("tv", 8443))
        assertEquals(certificateKey("TV", 443), certificateKey("tv", 443))
    }
}
