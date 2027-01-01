package com.coveplayer.client

import java.security.SecureRandom
import org.json.JSONArray
import org.json.JSONObject

internal fun mcpSecret(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { (256 + (it.toInt() and 255)).toString(16).substring(1) }
}

private val mediaId = Regex("[A-Za-z0-9_./:~+-]+")
private val directUrl = Regex("(?i)^(?:https?|file):")
internal fun validMcpItemId(id: String) = id.length <= 256 && mediaId.matches(id) &&
    ".." !in id && !id.startsWith("//") && !directUrl.containsMatchIn(id)

private val userInfo = Regex("""(://|(?:^|[\s(])(?=[^/\s?#@:]+:))[^/\s?#@]+@""")
private val cookie = Regex("""(?i)(\b(?:set-cookie|cookie)\s*:\s*)[^\s;，。]+(?:[ \t]*;[ \t]*[^\s;=，。]+=[^\s;，。]*)*""")
private val credential = Regex("""(?i)(\b(?:(?:x-emby-|x-plex-|x-mediabrowser-|access[_-]|refresh[_-]|auth[_-]?)?token|api[_-]?key|secret|password|authorization|cookie|passwd|credential|signature)["']?\s*[:=]\s*|\bbearer\s+)(?:(?:basic|bearer)\s+)?(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s&#,;"'，。；]+)""")

internal fun mcpText(text: String): String {
    val safe = userInfo.replace(text) { it.groupValues[1] + "[redacted]@" }
    val headers = cookie.replace(safe) { it.groupValues[1] + "[redacted]" }
    return credential.replace(headers) { it.groupValues[1] + "[redacted]" }.take(1000)
}

internal class McpProtocol(
    val platform: String, val version: String,
    private val control: () -> Boolean,
    private val execute: (String, JSONObject) -> Any
) {
    data class Entry(val time: Long, val ip: String, val name: String, val success: Boolean, val ms: Long)
    private val log = ArrayList<Entry>()
    fun audit() = synchronized(log) { log.toList() }
    private val schema = JSONObject(MCP_CATALOG)
    private val tools = schema.getJSONArray("tools")
    private val resources = schema.getJSONArray("resources")
    private val needs = mapOf("seek" to "positionSeconds", "seek_relative" to "deltaSeconds",
        "set_speed" to "speed", "set_volume" to "volume")
    private fun valid(name: String, spec: JSONObject, args: JSONObject): Boolean {
        val required = spec.getJSONArray("required")
        for (i in 0 until required.length()) if (!args.has(required.getString(i))) return false
        val fields = spec.getJSONObject("properties")
        for (key in args.keys()) {
            val field = fields.optJSONObject(key) ?: return false
            val value = args.get(key)
            val choices = field.optJSONArray("enum")
            if (choices != null && (0 until choices.length()).none { choices.get(it) == value }) return false
            when (field.getString("type")) {
                "string" -> {
                    if (value !is String || value.isBlank() || value.length > 256) return false
                    if (key == "itemId" && !validMcpItemId(value)) return false
                    if (key == "serverId" && !value.matches(Regex("[a-zA-Z0-9_-]+"))) return false
                }
                "boolean" -> if (value !is Boolean) return false
                else -> {
                    if (value !is Number || !value.toDouble().isFinite()) return false
                    if (field.getString("type") == "integer" && value !is Int && value !is Long) return false
                    if (value.toDouble() !in field.getDouble("minimum")..field.getDouble("maximum")) return false
                }
            }
        }
        return when (name) {
            "update_watch_status" -> args.has("played") || args.has("favorite")
            "select_track" -> args.length() > 0
            "control_playback" -> needs[args.getString("action")]?.let { args.length() == 2 && args.has(it) } ?: (args.length() == 1)
            else -> true
        }
    }

    fun handle(request: JSONObject, ip: String): JSONObject? {
        val id = request.opt("id") ?: JSONObject.NULL
        val base = JSONObject().put("jsonrpc", "2.0").put("id", if (id is String || id is Int || id is Long) id else JSONObject.NULL)
        fun error(code: Int, message: String) = base.put("error", JSONObject().put("code", code).put("message", message))
        fun result(value: JSONObject) = base.put("result", value)
        if (request.optString("jsonrpc") != "2.0" || request.opt("method") !is String ||
            id != JSONObject.NULL && id !is String && id !is Int && id !is Long) return error(-32600, "Invalid Request")
        if (!request.has("id")) return null
        val p = if (request.isNull("params")) JSONObject() else request.optJSONObject("params") ?: return error(-32602, "Invalid params")
        val method = request.getString("method")
        when (method) {
            "initialize" -> return result(JSONObject().put("protocolVersion",
                if (p.optString("protocolVersion") == "2024-11-05") "2024-11-05" else "2025-03-26")
                .put("serverInfo", JSONObject().put("name", "CovePlayer").put("version", version))
                .put("capabilities", JSONObject().put("tools", JSONObject()).put("resources", JSONObject())))
            "ping" -> return result(JSONObject())
            "tools/list" -> return result(JSONObject().put("tools", tools))
            "resources/list" -> return result(JSONObject().put("resources", resources))
            "tools/call", "resources/read" -> Unit
            else -> return error(-32601, "Method not found")
        }
        val resource = method == "resources/read"
        val uri = p.optString("uri")
        val name = if (!resource) p.optString("name") else when (uri) {
            "cove://player/now-playing", "cove://player/diagnostics" -> "get_playback_state"
            "cove://library/continue-watching" -> "get_continue_watching"
            else -> return error(-32002, "Unknown tool or resource")
        }
        val spec = (0 until tools.length()).map { tools.getJSONObject(it) }.firstOrNull { it.getString("name") == name }
            ?: return error(-32602, "Unknown tool or resource")
        val args = if (resource || p.isNull("arguments")) JSONObject() else p.optJSONObject("arguments") ?: return error(-32602, "Invalid params")
        if (!valid(name, spec.getJSONObject("inputSchema"), args)) return error(-32602, "Invalid params")
        val start = System.currentTimeMillis()
        var ok = false
        fun content(text: String) = result(JSONObject().put("isError", !ok).put("content",
            JSONArray().put(JSONObject().put("type", "text").put("text", text))))
        return try {
            if (!spec.getJSONObject("annotations").getBoolean("readOnlyHint") && !control()) return content("播放控制与状态修改未授权")
            val value = execute(name, args)
            val text = if (resource && uri.endsWith("/diagnostics")) (value as JSONObject).getJSONObject("diagnostics").toString() else value.toString()
            ok = true
            if (resource) result(JSONObject().put("contents", JSONArray().put(JSONObject().put("uri", uri)
                .put("mimeType", "application/json").put("text", text)))) else content(text)
        } catch (_: Exception) {
            if (resource) error(-32603, "Resource unavailable") else content("操作失败，请检查媒体、连接或播放器状态")
        } finally {
            synchronized(log) {
                if (log.size >= 20) log.removeAt(0)
                log.add(Entry(start, ip, if (resource) uri else name, ok, System.currentTimeMillis() - start))
            }
        }
    }
}

private const val MCP_CATALOG = """
{ "tools": [ { "name": "list_servers", "description": "List visible media servers", "inputSchema": { "type": "object", "properties": {}, "required": [], "additionalProperties": false }, "annotations": { "readOnlyHint": true } },
{ "name": "search_media", "description": "Search media across visible servers", "inputSchema": { "type": "object", "properties": { "query": { "type": "string", "minLength": 1, "maxLength": 256 }, "serverId": { "type": "string", "minLength": 1, "maxLength": 256 }, "mediaType": { "type": "string", "enum": [ "all", "movie", "series", "episode" ], "default": "all" }, "limit": { "type": "integer", "minimum": 1, "maximum": 50, "default": 20 } }, "required": [ "query" ], "additionalProperties": false }, "annotations": { "readOnlyHint": true } },
{ "name": "get_continue_watching", "description": "List in-progress items", "inputSchema": { "type": "object", "properties": { "serverId": { "type": "string", "minLength": 1, "maxLength": 256 }, "limit": { "type": "integer", "minimum": 1, "maximum": 30, "default": 15 } }, "required": [], "additionalProperties": false }, "annotations": { "readOnlyHint": true } },
{ "name": "get_media_detail", "description": "Read metadata, episodes and versions", "inputSchema": { "type": "object", "properties": { "serverId": { "type": "string", "minLength": 1, "maxLength": 256 }, "itemId": { "type": "string", "minLength": 1, "maxLength": 256 }, "seasonNumber": { "type": "integer", "minimum": 0, "maximum": 2147483647 } }, "required": [ "serverId", "itemId" ], "additionalProperties": false }, "annotations": { "readOnlyHint": true } },
{ "name": "get_watch_calendar", "description": "Upcoming Bangumi broadcast schedule", "inputSchema": { "type": "object", "properties": { "days": { "type": "integer", "minimum": 1, "maximum": 14, "default": 7 } }, "required": [], "additionalProperties": false }, "annotations": { "readOnlyHint": true } },
{ "name": "get_playback_state", "description": "Current player and diagnostics", "inputSchema": { "type": "object", "properties": {}, "required": [], "additionalProperties": false }, "annotations": { "readOnlyHint": true } },
{ "name": "play_media", "description": "Play by serverId and itemId", "inputSchema": { "type": "object", "properties": { "serverId": { "type": "string", "minLength": 1, "maxLength": 256 }, "itemId": { "type": "string", "minLength": 1, "maxLength": 256 }, "fromStart": { "type": "boolean" }, "positionSeconds": { "type": "number", "minimum": 0, "maximum": 2147483647 } }, "required": [ "serverId", "itemId" ], "additionalProperties": false }, "annotations": { "readOnlyHint": false } },
{ "name": "control_playback", "description": "Control active player. Seek uses seconds.", "inputSchema": { "type": "object", "properties": { "action": { "type": "string", "enum": [ "play", "pause", "toggle", "stop", "seek", "seek_relative", "next_episode", "previous_episode", "set_speed", "set_volume" ] }, "positionSeconds": { "type": "number", "minimum": 0, "maximum": 2147483647 }, "deltaSeconds": { "type": "number", "minimum": -2147483647, "maximum": 2147483647 }, "speed": { "type": "number", "minimum": 0.25, "maximum": 4 }, "volume": { "type": "number", "minimum": 0, "maximum": 100 } }, "required": [ "action" ], "additionalProperties": false }, "annotations": { "readOnlyHint": false } },
{ "name": "select_track", "description": "Select tracks by index, -1 disables subtitles", "inputSchema": { "type": "object", "properties": { "audioIndex": { "type": "integer", "minimum": 0, "maximum": 2147483647 }, "subtitleIndex": { "type": "integer", "minimum": -1, "maximum": 2147483647 }, "secondarySubtitleIndex": { "type": "integer", "minimum": -1, "maximum": 2147483647 }, "danmakuEnabled": { "type": "boolean" } }, "required": [], "additionalProperties": false }, "annotations": { "readOnlyHint": false } },
{ "name": "update_watch_status", "description": "Set played or favorite status", "inputSchema": { "type": "object", "properties": { "serverId": { "type": "string", "minLength": 1, "maxLength": 256 }, "itemId": { "type": "string", "minLength": 1, "maxLength": 256 }, "played": { "type": "boolean" }, "favorite": { "type": "boolean" } }, "required": [ "serverId", "itemId" ], "additionalProperties": false }, "annotations": { "readOnlyHint": false } } ], "resources": [ { "uri": "cove://player/now-playing", "name": "now-playing", "mimeType": "application/json" }, { "uri": "cove://player/diagnostics", "name": "diagnostics", "mimeType": "application/json" }, { "uri": "cove://library/continue-watching", "name": "continue-watching", "mimeType": "application/json" } ]
}
"""
