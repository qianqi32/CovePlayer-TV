package com.coveplayer.client

import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import android.text.InputType
import android.view.WindowManager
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
        } catch (_: java.net.BindException) {
            message("MCP 端口已占用，请更换端口")
        } catch (_: Exception) {
            message("MCP 服务启动失败，请检查网络或重置密钥")
        }
    }

    fun stop() {
        discovery.stop()
        server?.close()
        server = null
    }

    fun show() {
        val options = listOf(
            "启用局域网 MCP · " + if (enabled) "开" else "关",
            "允许控播和修改状态 · " + if (control) "开" else "关",
            "端口 · $port", "扫码获取客户端配置", "重置密钥", "最近调用记录"
        )
        AlertDialog.Builder(activity).setTitle("MCP · " + (if (server == null) "未运行" else url ?: "未连接局域网"))
            .setItems(options.toTypedArray()) { _, i ->
                when (i) {
                    0 -> if (enabled) {
                        prefs.edit().putBoolean("mcpEnabled", false).apply()
                        stop()
                        show()
                    } else AlertDialog.Builder(activity).setMessage("仅在可信局域网启用。HTTP 未加密，持有密钥的设备可读取媒体和观看记录。")
                        .setPositiveButton("启用") { _, _ -> prefs.edit().putBoolean("mcpEnabled", true).apply(); start(); show() }
                        .setNegativeButton("取消", null).show()
                    1 -> { prefs.edit().putBoolean("mcpAllowControl", !control).apply(); show() }
                    2 -> editPort()
                    3 -> pair()
                    4 -> AlertDialog.Builder(activity).setMessage("重置后原客户端需要重新配对。")
                        .setPositiveButton("重置") { _, _ ->
                            stop()
                            runCatching { token(true); start() }.onFailure { message("密钥重置失败") }
                            show()
                        }.setNegativeButton("取消", null).show()
                    5 -> AlertDialog.Builder(activity).setTitle("最近调用记录").setMessage(protocol.audit().asReversed().joinToString("\n") {
                        java.text.DateFormat.getTimeInstance().format(java.util.Date(it.time)) + " " + it.ip + " " + it.name +
                            (if (it.success) " 成功 " else " 失败 ") + it.ms + " ms"
                    }.ifEmpty { "暂无调用" }).setPositiveButton("关闭", null).show()
                }
            }.show()
    }

    private fun editPort() {
        val input = EditText(activity).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(port.toString()) }
        AlertDialog.Builder(activity).setTitle("端口 1024–65535").setView(input).setPositiveButton("确定") { _, _ ->
            val next = input.text.toString().toIntOrNull()
            if (next == null || next !in 1024..65535) message("端口无效") else {
                stop()
                prefs.edit().putInt("mcpPort", next).apply()
                start()
            }
            show()
        }.setNegativeButton("取消", null).show()
    }

    private fun pair() {
        val address = url
        if (address == null || server == null) return message("请先连接局域网并启用 MCP")
        try {
            val config = JSONObject().put("type", "http").put("url", address)
                .put("headers", JSONObject().put("Authorization", "Bearer " + token()))
            val value = JSONObject().put("mcpServers", JSONObject().put("CovePlayer", config)).toString()
            val image = ImageView(activity).apply { setImageBitmap(PhoneSetup.qrBitmap(value)) }
            val dialog = AlertDialog.Builder(activity).setTitle("扫码复制配置 · 含密钥，请勿分享").setView(image)
                .setPositiveButton("关闭", null).create()
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.show()
            image.postDelayed({ if (dialog.isShowing) dialog.dismiss() }, 60000)
        } catch (_: Exception) { message("无法生成配对二维码") }
    }
}
