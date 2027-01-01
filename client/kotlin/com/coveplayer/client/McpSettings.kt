package com.coveplayer.client

import android.app.Activity
import android.os.Build
import android.text.InputType
import android.widget.EditText
import android.widget.ImageView
import android.widget.Toast
import org.json.JSONObject

internal class McpSettings(private val activity: Activity, private val bridge: McpBridge) {
    private val prefs = CovePreferences.mcp(activity)
    private val discovery = McpDiscovery(activity)
    private var server: McpServer? = null
    private val port get() = prefs.getInt("mcpPort", 18933)
    private val enabled get() = prefs.getBoolean("mcpEnabled", false)
    private val control get() = prefs.getBoolean("mcpAllowControl", false)
    private val lite = activity.packageName.endsWith(".lite")
    private val platform = if (lite) "android-tv-lite" else "android-tv"
    private val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
    private val protocol = McpProtocol(platform, version, { control }, bridge::call)
    private val url get() = runCatching { PhoneSetup.addresses().firstOrNull()?.hostAddress }.getOrNull()?.let { "http://$it:$port/mcp" }
    private fun message(text: String) = activity.runOnUiThread { Toast.makeText(activity, text, Toast.LENGTH_LONG).show() }
    private fun token(reset: Boolean = false): String {
        val value = prefs.getString("mcpToken", null)
        if (value != null && !reset) return if (Build.VERSION.SDK_INT >= 23) TokenKey.decrypt("mcp", value) else value
        val key = mcpSecret()
        val stored = if (Build.VERSION.SDK_INT >= 23) TokenKey.encrypt("mcp", key) else key
        check(prefs.edit().putString("mcpToken", stored).commit())
        return key
    }
    fun start() {
        if (!enabled || server != null) return
        try {
            server = McpServer(port, token(), protocol)
            discovery.start(port, platform, version) { message("MCP 自动发现不可用，可直接连接地址") }
        } catch (_: java.net.BindException) { message("MCP 端口已占用，请更换端口") }
        catch (_: Exception) { message("MCP 服务启动失败，请检查网络或重置密钥") }
    }
    fun stop() { discovery.stop(); server?.close(); server = null }
    fun show() {
        val options = listOf("启用局域网 MCP · " + if (enabled) "开" else "关",
            "允许控播和修改状态 · " + if (control) "开" else "关", "端口 · $port",
            "扫码获取客户端配置", "重置密钥", "最近调用记录")
        TvDialogs.showSelectionPanel(activity, "MCP · " + (if (server == null) "未运行" else url ?: "未连接局域网"),
            options.mapIndexed { i, label -> label to {
                when (i) {
                    0 -> {
                        if (enabled) { prefs.edit().putBoolean("mcpEnabled", false).apply(); stop(); show() }
                        else TvDialogs.showConfirmPanel(activity, "启用 MCP", "仅在可信局域网启用。HTTP 未加密，持有密钥的设备可读取媒体和观看记录。",
                        "启用", onConfirm = { prefs.edit().putBoolean("mcpEnabled", true).apply(); start(); show() })
                    }
                    1 -> { prefs.edit().putBoolean("mcpAllowControl", !control).apply(); show() }
                    2 -> editPort()
                    3 -> pair()
                    4 -> TvDialogs.showConfirmPanel(activity, "重置 MCP 密钥", "重置后原客户端需要重新配对。", "重置", danger = true,
                        onConfirm = { stop(); runCatching { token(true); start() }.onFailure { message("密钥重置失败") }; show() })
                    5 -> TvDialogs.showInfoPanel(activity, "最近调用记录", protocol.audit().asReversed().joinToString("\n") {
                        java.text.DateFormat.getTimeInstance().format(java.util.Date(it.time)) + " " + it.ip + " " + it.name +
                            (if (it.success) " 成功 " else " 失败 ") + it.ms + " ms"
                    }.ifEmpty { "暂无调用" })
                }
            } })
    }
    private fun editPort() {
        val input = EditText(activity).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(port.toString()) }
        TvDialogs.showInputPanel(activity, "端口 1024–65535", input, listOf("取消" to {}, "确定" to {
            val next = input.text.toString().toIntOrNull()
            if (next == null || next !in 1024..65535) message("端口无效") else {
                stop(); prefs.edit().putInt("mcpPort", next).apply(); start()
            }
            show()
        }))
    }
    private fun pair() {
        val address = url
        if (address == null || server == null) return message("请先连接局域网并启用 MCP")
        try {
            val config = JSONObject().put("type", "http").put("url", address).put("headers", JSONObject().put("Authorization", "Bearer " + token()))
            val value = JSONObject().put("mcpServers", JSONObject().put("CovePlayer", config)).toString()
            val image = ImageView(activity).apply { setImageBitmap(PhoneSetup.qrBitmap(value)) }
            val dialog = TvDialogs.showSelectionPanel(activity, "扫码复制配置", listOf("关闭" to {}),
                description = "$address\n二维码含密钥，请勿分享，60 秒后自动关闭", qr = image)
            image.postDelayed({ if (dialog.isShowing) dialog.dismiss() }, 60000)
        } catch (_: Exception) { message("无法生成配对二维码") }
    }
}
