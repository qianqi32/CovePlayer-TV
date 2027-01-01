package com.coveplayer.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ServerDetailsTest {
    private val root = "https://media.example/tv"
    private val item = JSONObject().put("Id", "a b").put("Name", "影片")
    private val paths = mutableListOf<String>()

    private fun server(jellyfin: Boolean = false, reply: (String, JSONObject?) -> JSONObject): Server {
        val transport = Transport { url, _, body, _ ->
            val path = url.removePrefix(root)
            paths.add(path)
            reply(path, body)
        }
        return Server(root, "tv", transport).apply {
            restore(Account(root, "tv", "user", "viewer", UUID.randomUUID().toString(), jellyfin))
        }
    }

    @Test fun rejectedBatchFallsBackToSingleDetail() {
        for (status in listOf(400, 404, 405, 500, 501, null)) {
            paths.clear()
            val server = server { path, _ ->
                if (path.startsWith("/Items?")) throw ServerError("拒绝", status, html = status == null)
                item
            }
            assertEquals("影片", server.details("a b").title)
            assertEquals(listOf("/Items", "/Users/user/Items/a%20b"), paths.map { it.substringBefore('?') })
        }
    }

    @Test fun mismatchAndUnknownFieldsRetryWithoutFields() {
        val server = server { path, _ ->
            when {
                path.startsWith("/Items?") -> JSONObject("""{"Items":[{"Id":"other"}]}""")
                "Fields=" in path -> throw ServerError("字段", 400)
                else -> item
            }
        }
        server.details("a b")
        assertEquals(3, paths.size)
        assertEquals("/Users/user/Items/a%20b?EnableUserData=true", paths.last())
    }

    @Test fun emptyBatchAndBadRootRememberEmbySubpath() {
        val server = server { path, _ ->
            when {
                path.startsWith("/Items?") -> JSONObject()
                !path.startsWith("/emby/") -> throw ServerError("根路径", 400)
                else -> item
            }
        }
        repeat(2) { server.details("a b") }
        assertEquals("$root/emby", server.account.address)
        assertEquals(5, paths.size)
        assertTrue(paths.takeLast(2).all { it.startsWith("/emby/Users/user/Items/a%20b?") })
    }

    @Test fun authenticationAndThrottlingNeverRetry() {
        for (status in listOf(401, 403, 429)) {
            paths.clear()
            val server = server { _, _ -> throw ServerError("停止", status, html = true) }
            assertEquals(status, assertThrows(ServerError::class.java) { server.details("a b") }.status)
            assertEquals(1, paths.size)
        }
    }

    @Test fun jellyfinRetriesWithoutFieldsOnItsOwnRoute() {
        val server = server(true) { path, _ ->
            if ("Fields=" in path) throw ServerError("字段", 400)
            item
        }
        server.details("a b")
        assertTrue(paths.all { it.startsWith("/Items") })
        assertEquals("/Items/a%20b?UserId=user&EnableUserData=true", paths.last())
    }

    @Test fun probeRetriesHtmlWithoutAuthentication() {
        val server = Server(root, "tv", Transport { url, headers, _, _ ->
            assertTrue(headers.isEmpty())
            if (url == "$root/System/Info/Public") throw ServerError("网页", html = true)
            assertEquals("$root/emby/System/Info/Public", url)
            JSONObject().put("ProductName", "Emby")
        })
        assertEquals("Emby", server.publicInfo().getString("ProductName"))
    }

    @Test fun playbackExhaustsPayloadsBeforeChangingRoute() {
        val payloads = mutableListOf<JSONObject>()
        val server = server { path, body ->
            if (body == null) return@server JSONObject().put("Items", org.json.JSONArray().put(item))
            assertTrue(path.contains("AudioStreamIndex=2&SubtitleStreamIndex=3"))
            payloads.add(body)
            if (!path.startsWith("/emby/")) throw ServerError("路径", 400)
            JSONObject("""{"MediaSources":[{"Id":"v","SupportsDirectPlay":true,"Container":"mp4"}]}""")
        }
        val stream = server.playback(server.details("a b"), false, "aac", sourceId = "v", audio = 2, subtitle = 3)
        assertTrue(payloads.first().has("DeviceProfile"))
        assertFalse(payloads[1].has("DeviceProfile"))
        assertFalse(payloads[2].has("MaxStreamingBitrate"))
        assertTrue(payloads.all { it.getString("MediaSourceId") == "v" })
        assertTrue(stream.url.startsWith("$root/emby/Videos/a%20b/stream.mp4?"))
    }
}
