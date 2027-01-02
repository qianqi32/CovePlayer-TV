package com.coveplayer.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

class PlaybackCompatibilityTest {
    private val root = "https://media.example/proxy"
    private val video = Video("v", "", "", false, false, 0, emptyList(), "", "", null, null, null, 0, false)
    private fun account(jelly: Boolean = false) = Account(root, "tv", "user", "", "sample-value", jelly)
    private fun reply(fields: String) = JSONObject("""{"MediaSources":[{"Id":"s","Container":"mp4",$fields}]}""")

    @Test fun profilesAndMediaCredentials() {
        for (jelly in listOf(true, false)) {
            val server = Server(root, "tv", Transport { _, headers, body, _ ->
                assertEquals(jelly, headers["X-Emby-Language"] == "zh-cn")
                val profile = body!!.getJSONObject("DeviceProfile").getJSONArray("DirectPlayProfiles").getJSONObject(0)
                assertTrue("rmvb" in profile.getString("Container"))
                assertTrue("truehd" in profile.getString("AudioCodec"))
                reply(""""DirectStreamUrl":"/Videos/v/video?a=x%20y","MediaStreams":[
                    {"Type":"Video","Codec":"h265"},{"Type":"Subtitle","Index":1,"Codec":"srt"},
                    {"Type":"Audio","Index":2,"IsExternal":true,"DeliveryUrl":"/audio.aac"}]""")
            })
            assertEquals(4, server.headers.keys.count { it.startsWith("X-Emby") && it != "X-Emby-Authorization" })
            server.restore(account(jelly))
            val stream = server.playback(video, false, "", videoCodecs = setOf("hevc"), nativeKernel = true)
            val key = if (jelly) "ApiKey" else "api_key"
            assertEquals("$root/Videos/v/video?a=x%20y&$key=sample-value", stream.url)
            assertTrue(stream.externalAudios.single().url.endsWith("$key=sample-value"))
            assertTrue(stream.externalSubtitles.single().url.endsWith("$key=sample-value"))
            assertEquals(stream.url, server.authenticatedMediaUrl(stream.url))
        }
    }

    @Test fun remoteRouteAndNetworkOnlyReuse() {
        var status = 502
        val server = Server(root, "tv", Transport { url, _, _, _ ->
            if (status == 0) throw SocketTimeoutException()
            if (status == 403 || "/emby/" !in url) throw ServerError("status", status)
            reply(""""DirectStreamUrl":"http://cdn.example/original.strm","RequiredHttpHeaders":{"Cookie":"private","X-Emby-Token":"private"},
                "MediaStreams":[{"Type":"Video","Codec":"avc"}]""")
        })
        server.restore(account())
        val first = server.playback(video, false, "")
        assertTrue(first.strm && first.headers.isEmpty())
        assertEquals("http://cdn.example/original.strm", first.url)
        assertEquals("$root/emby", server.account.address)
        status = 403
        assertThrows(ServerError::class.java) { server.playback(video, false, "") }
        status = 0
        assertEquals(first.url, server.playback(video, false, "").url)
        server.clearPlaybackCache()
        assertThrows(SocketTimeoutException::class.java) { server.playback(video, false, "") }
    }

    @Test fun fnosNativeNeverReceivesCredentials() {
        for (url in listOf("https://home.fnos.net", "https://abc.5ddd.com", "https://home.example:5666/v")) {
            val server = Server(url, "tv", Transport { _, headers, body, _ ->
                assertNull(body)
                assertTrue(headers.isEmpty())
                JSONObject()
            })
            assertThrows(ServerError::class.java) { server.signIn("viewer", "sample") }
        }
        val server = Server(root, "tv", Transport { _, _, _, _ -> reply(""""Protocol":"fnos"""") })
        server.restore(account())
        assertTrue(server.playback(video, false, "").url.startsWith("$root/emby/videos/v/stream.MP4?Static=true&MediaSourceId=s&DeviceId=tv"))
    }

    @Test fun streamPrefixAndExpiry() {
        val origin = HttpsOrigin(root).apply { embyStreams = true }
        val url = "$root/Videos/a/stream?a=%20"
        assertEquals("$root/emby/Videos/a/stream?a=%20", origin.alternateStream(url))
        origin.rememberStreamPrefix()
        assertEquals(origin.streamUrl(url), origin.streamUrl(origin.streamUrl(url)))
        var now = 0L
        val cache = RecentSources { now }
        cache.save(account(), "v", JSONObject())
        now = 300000
        assertNull(cache.read(account(), "v", SocketTimeoutException()))
    }
}
