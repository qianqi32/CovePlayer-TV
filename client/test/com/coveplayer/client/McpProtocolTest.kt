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
        assertEquals("[redacted]", mcpText("Cookie: private"))
        assertFalse(McpServer.local("8.8.8.8"))
        assertTrue(McpServer.local("172.31.2.1"))
        assertFalse(McpServer.validOrigin("https://localhost.example.org"))
        repeat(25) { invoke("tools/call", JSONObject().put("name","list_servers")) }
        assertEquals(20, protocol.audit().size)
    }

    @Test fun http() {
        val service = McpServer(0, token, protocol)
        fun request(method: String, body: String = "", auth: Boolean = true, origin: String = "http://localhost",
                    length: Int = body.length, extra: String = ""): String {
            return Socket("127.0.0.1", service.port).use { socket ->
                socket.soTimeout = 5000
                val authHeader = if (auth) "Authorization: Bearer $token\r\n" else ""
                socket.getOutputStream().write(("$method HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: $origin\r\n" +
                    authHeader + extra + "Content-Length: $length\r\n\r\n$body").toByteArray())
                socket.getInputStream().bufferedReader().readText()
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
