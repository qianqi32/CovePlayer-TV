package com.coveplayer.client

import java.net.URI
import org.json.JSONObject

internal class PhoneSource(action: String, form: JSONObject) {
    val local = when (form.getString("scope")) {
        "local" -> true
        "account" -> false
        else -> error("配置范围无效")
    }
    val provider = form.getString("provider")
    val enabled = form.optString("enabled") == "on"
    val address: String
    val fields: List<String>
    val summary: String

    init {
        fun field(name: String, limit: Int = 1024) = form.getString(name).also { value ->
            require(value.isNotBlank() && value.length <= limit && value.none { it.isISOControl() })
        }
        when (action) {
            "danmaku" -> {
                address = field("endpoint", 2048).trim()
                val uri = URI(address)
                require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null &&
                    uri.fragment == null && (uri.port == -1 || uri.port in 1..65535))
                uri.rawQuery?.split('&')?.forEach {
                    require(it.substringBefore('=').lowercase() in listOf("token", "apikey", "api_key", "key", "access_token"))
                }
                fields = when (provider) {
                    "LogVar v2" -> emptyList()
                    "弹弹Play" -> listOf(field("appId", 128), field("appSecret"))
                    else -> error("弹幕源无效")
                }
                summary = "$provider · ${uri.host} · ${if (enabled) "开启" else "关闭"}"
            }
            "onlineSubs" -> {
                address = ""
                fields = when (provider) {
                    "ASSRT" -> listOf(field("assrt"))
                    "OpenSubtitles" -> listOf(field("apiKey"), field("username", 256), field("password"))
                    else -> error("字幕服务无效")
                }
                summary = "$provider · 更新授权"
            }
            else -> error("配置类型无效")
        }
    }
}
