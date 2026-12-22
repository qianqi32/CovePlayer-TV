package com.coveplayer.client

import com.coveplayer.core.ServerError
import org.json.JSONObject

internal val nodeEngine: NodeEngine? = EmbeddedProxy

internal object EmbeddedProxy : NodeEngine {
    private val loaded by lazy { System.loadLibrary("covemeta") }
    private external fun invokeNative(input: ByteArray): ByteArray

    override fun invoke(action: String, data: String, index: Int, key: String): JSONObject {
        val request = JSONObject().put("Action", action).put("Data", data).put("Index", index).put("Key", key)
        val result = try {
            loaded
            JSONObject(String(invokeNative(request.toString().toByteArray()), Charsets.UTF_8))
        } catch (_: LinkageError) { throw ServerError("当前设备无法载入 Mihomo 内核") }
        if (result.getString("Error").isNotBlank()) throw ServerError(result.getString("Error"))
        return result
    }
}
