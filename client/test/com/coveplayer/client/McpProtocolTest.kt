package com.coveplayer.client

import java.net.Socket
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpProtocolTest {
    private val token = mcpSecret()
    private var allowed = false
    private val calls = mutableListOf<String>()
    private val protocol = McpProtocol("android-tv-lite", "test", { allowed }) { name, _ ->
        calls.add(name)
        if (name == "get_playback_state") JSONObject().put("diagnostics", JSONObject().put("codec", "hevc")) else JSONArray()
    }

    private fun rpc(method: String, params: JSONObject = JSONObject()) =
        JSONObject().put("id", 1).put("jsonrpc", "2.0").put("method", method).put("params", params)

    @Test fun routes() {
        fun invoke(method: String, p: JSONObject = JSONObject()) =
            protocol.handle(rpc(method, p), "127.0.0.1")!!.getJSONObject("result")
        assertEquals("2025-03-26", invoke("initialize").getString("protocolVersion"))
        assertEquals("2024-11-05", invoke("initialize", JSONObject().put("protocolVersion", "2024-11-05")).getString("protocolVersion"))
        val tools = invoke("tools/list").getJSONArray("tools")
        assertEquals(10, tools.length())
        val args = listOf("{}", """{"query":"film"}""", "{}", """{"serverId":"s","itemId":"v"}""", "{}", "{}",
            """{"serverId":"s","itemId":"v"}""", """{"action":"pause"}""", """{"subtitleIndex":-1}""",
            """{"serverId":"s","itemId":"v","played":true}""")
        for (i in args.indices) {
            val name = tools.getJSONObject(i).getString("name")
            val p = JSONObject().put("name", name).put("arguments", JSONObject(args[i]))
            allowed = false
            assertEquals(i >= 6, invoke("tools/call", p).getBoolean("isError"))
            allowed = true
            assertFalse(invoke("tools/call", p).getBoolean("isError"))
            assertEquals(name, calls.last())
        }
        val resources = invoke("resources/list").getJSONArray("resources")
        assertEquals(3, resources.length())
        for (i in 0..2) assertEquals(1, invoke("resources/read", resources.getJSONObject(i)).getJSONArray("contents").length())
        assertFalse(mcpText("https://media.example/?token=$token").contains(token))
        assertEquals("Cookie: [redacted]", mcpText("Cookie: private"))
        assertFalse(McpServer.local("8.8.8.8"))
        assertTrue(McpServer.local("172.31.2.1"))
        assertFalse(McpServer.validOrigin("https://localhost.example.org"))
        repeat(25) { invoke("tools/call", JSONObject().put("name","list_servers")) }
        assertEquals(20, protocol.audit().size)
    }

    @Test fun metadataAndIds() {
        val file = "Frieren_S01E04_1080p_BluRay_x265_CHS.ass"
        assertEquals(file, mcpText(file))
        assertEquals("[redacted]@host", mcpText("user:pass@host"))
        assertEquals("简介 Cookie: [redacted] 结尾", mcpText("简介 Cookie: id=$token 结尾"))
        assertEquals("简介 https://host/x?lang=zh EN", mcpText("简介 https://host/x?lang=zh EN"))
        assertEquals("播放 https://[redacted]@host/x?api_key=[redacted]&lang=zh&X-Emby-Token=[redacted] 结束",
            mcpText("播放 https://user:pass@host/x?api_key=$token&lang=zh&X-Emby-Token=$token 结束"))
        for (key in listOf("token", "secret", "password", "cookie", "X-Plex-Token", "access_token")) {
            assertEquals("片名 $key=[redacted] 介绍", mcpText("片名 $key=$token 介绍"))
        }
        assertEquals("Authorization: [redacted] EN", mcpText("Authorization: Bearer $token EN"))
        assertEquals("Cookie: [redacted]\n片名", mcpText("Cookie: id=$token; key=$token\n片名"))
        fun detail(id: String, server: String = "s") = protocol.handle(rpc("tools/call",
            JSONObject().put("name", "get_media_detail").put("arguments",
                JSONObject().put("serverId", server).put("itemId", id))), "127.0.0.1")!!
        for (id in listOf("collection:17", "/library/metadata/42", "plex://movie/ab.12")) {
            assertFalse(detail(id).getJSONObject("result").getBoolean("isError"))
        }
        for (id in listOf("x y", "x\n", "x\u0000y", "../x", "a..b", "x?y", "x#y", "https://host/path", "%2e%2e/x")) {
            assertEquals(-32602, detail(id).getJSONObject("error").getInt("code"))
        }
        assertTrue(detail("v", "s/x").has("error"))
    }

    @Test(timeout = 3000) fun offlineServersShareOneDeadline() {
        val started = java.util.concurrent.CountDownLatch(3)
        val result = probeMcpServers(listOf("slow1", "slow2", "slow3", "ok", "failed"), 600) {
            when (it) {
                "ok" -> check(started.await(400, java.util.concurrent.TimeUnit.MILLISECONDS))
                "failed" -> error("offline")
                else -> { started.countDown(); Thread.sleep(10000) }
            }
        }
        assertEquals(listOf(false, false, false, true, false), result)
    }

    @Test fun trackBounds() {
        val selected = mutableListOf<String>()
        val choices = listOf("one" to { selected.add("one"); Unit })
        fun command(kind: String, index: Int) = mcpTrackCommand(kind, index, choices) { selected.add(it) }
        for (kind in listOf("audio", "subtitle", "secondarySubtitle")) {
            assertThrows(IllegalArgumentException::class.java) { command(kind, 1) }
            assertThrows(IllegalArgumentException::class.java) { command(kind, -2) }
        }
        assertThrows(IllegalArgumentException::class.java) { command("audio", -1) }
        command("audio", 0)()
        command("subtitle", -1)()
        assertEquals(listOf("one", "subtitle"), selected)
    }

    @Test fun http() {
        val service = McpServer(0, token, protocol)
        fun request(method: String, body: String = "", auth: Boolean = true, origin: String = "http://localhost",
                    length: Int = body.length, extra: String = ""): String {
            val socket = Socket("127.0.0.1", service.port)
            return try {
                socket.soTimeout = 5000
                val authHeader = if (auth) "Authorization: Bearer $token\r\n" else ""
                socket.getOutputStream().write(("$method HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: $origin\r\n" +
                    authHeader + extra + "Content-Length: $length\r\n\r\n$body").toByteArray())
                socket.getInputStream().bufferedReader().readText()
            } finally {
                socket.close()
            }
        }
        try {
            assertTrue(request("GET /health",auth=false).contains("CovePlayer"))
            assertTrue(request("POST /mcp",auth=false).startsWith("HTTP/1.1 401"))
            assertTrue(request("POST /mcp",origin="https://bad.example").startsWith("HTTP/1.1 403"))
            assertTrue(request("POST /mcp",length=262145).startsWith("HTTP/1.1 413"))
            assertTrue(request("GET /mcp").startsWith("HTTP/1.1 405"))
            assertTrue(request("POST /mcp", auth=false, extra="Authorization: Bearer " + mcpSecret() + "\r\n").startsWith("HTTP/1.1 401"))
            assertTrue(request("POST /mcp", "[".repeat(1000)).contains("-32700"))
            assertTrue(request("GET /health?client=tv", auth=false).startsWith("HTTP/1.1 200"))
            val accepted = request("POST /mcp?client=tv", rpc("ping").toString(), auth=false, origin="http://[::1]:1234",
                extra="Authorization: bearer $token\r\nAccept: application/json\r\nACCEPT: text/event-stream\r\n")
            assertTrue(accepted.startsWith("HTTP/1.1 200"))
            assertTrue(request("POST /mcp", extra="Origin: https://bad.example\r\n").startsWith("HTTP/1.1 403"))
            for (key in listOf("Authorization", "Host", "Content-Length", "Transfer-Encoding", "MCP-Session-Id")) {
                val extra = "$key: a\r\n" + key.lowercase() + ": b\r\n"
                assertTrue(request("POST /mcp", extra=extra).startsWith("HTTP/1.1 400"))
            }
            val hello = request("POST /mcp",rpc("initialize").toString())
            val session = hello.lineSequence().first { it.startsWith("MCP-Session-Id:") } + "\r\n"
            assertTrue(request("POST /mcp",rpc("tools/list").toString(),extra=session).contains("select_track"))
            val body = rpc("tools/call",JSONObject().put("name","list_servers")).toString()
            assertTrue(request("POST /mcp",body,extra=session).contains("isError"))
            assertEquals("list_servers",calls.single())
            assertTrue(request("DELETE /mcp", extra=session).startsWith("HTTP/1.1 204"))
            assertTrue(request("POST /mcp",body,extra=session).startsWith("HTTP/1.1 404"))
        } finally { service.close() }
    }
}
