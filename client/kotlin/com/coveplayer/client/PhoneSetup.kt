package com.coveplayer.client

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import com.coveplayer.core.HttpsOrigin
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.UUID

internal data class PhoneChoice(val value: String, val label: String)
internal data class PhoneState(val server: String, val playback: String, val accounts: List<PhoneChoice> = emptyList(),
                               val versions: List<PhoneChoice> = emptyList(), val audio: List<PhoneChoice> = emptyList(),
                               val subtitles: List<PhoneChoice> = emptyList(), val fonts: List<PhoneChoice> = emptyList(),
                               val position: Long = 0, val duration: Long = 0)
internal data class PhoneReply(val message: String, val results: List<PhoneChoice>? = null)

internal class PhoneSetup(address: Inet4Address, private val state: () -> PhoneState,
                          private val command: (String, String, String) -> PhoneReply,
                          private val upload: (String, String, ByteArray) -> String,
                          private val onVisit: (() -> Unit)? = null,
                          private val onPaired: () -> Unit) : Closeable {
    class Account(val address: String, val name: String, val password: String, val alias: String)

    companion object {
        const val TIMEOUT = 120_000L
        private const val WORKBENCH_TIMEOUT = 30 * 60_000L
        private const val MAX_FONT = 8 * 1024 * 1024

        fun addresses(): List<Inet4Address> = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }.distinct()
    }

    private val path = "/" + UUID.randomUUID().toString()
    private val token = UUID.randomUUID().toString().replace("-", "")
    private val remotePath = "$path/remote"
    private val listener = ServerSocket(0, 4, address).apply { soTimeout = 1000 }
    private val host = "${address.hostAddress}:${listener.localPort}"
    val origin get() = "http://$host"
    val url get() = "$origin$path"
    @Volatile private var client: Socket? = null
    @Volatile var paired = false
        private set
    @Volatile private var deadline = SystemClock.elapsedRealtime() + if (onVisit == null) TIMEOUT else 10 * 60_000L
    private var results = emptyList<PhoneChoice>()

    fun code(): Bitmap {
        val matrix = QRCodeWriter().encode(if (onVisit == null) "$url#$token" else url, BarcodeFormat.QR_CODE, 384, 384)
        val pixels = IntArray(matrix.width * matrix.height) { index ->
            if (matrix[index % matrix.width, index / matrix.width]) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.RGB_565)
    }

    override fun close() {
        try { listener.close() } finally { client?.close() }
    }

    private val owner = Thread.currentThread()

    fun serves(thread: Thread) = owner === thread && !listener.isClosed

    fun receive(): Account? {
        while (!listener.isClosed && SystemClock.elapsedRealtime() < deadline) {
            val socket = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
            client = socket
            try {
                socket.use {
                    if (listener.isClosed) return null
                    if (it.inetAddress.isSiteLocalAddress) {
                        it.soTimeout = 4000
                        try { request(it)?.let { account -> return account } }
                        catch (_: IOException) { /* 手机浏览器可能提前断开连接。 */ }
                    }
                }
            } finally { client = null }
        }
        return null
    }

    private fun pair() {
        deadline = SystemClock.elapsedRealtime() + WORKBENCH_TIMEOUT
        if (!paired) { paired = true; onPaired() }
    }

    private fun request(socket: Socket): Account? {
        val input = DataInputStream(socket.getInputStream().buffered())
        val header = StringBuilder()
        val headerDeadline = minOf(deadline, SystemClock.elapsedRealtime() + 4000)
        while (!header.endsWith("\r\n\r\n")) {
            if (header.length >= 16384) return respond(socket, "请求头过长", "400 Bad Request")
            if (SystemClock.elapsedRealtime() >= headerDeadline) throw SocketTimeoutException()
            header.append(input.readUnsignedByte().toChar())
        }
        val lines = header.toString().split("\r\n")
        val fields = lines.drop(1).filter { ':' in it }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        if (fields["host"] != host || !lanHttpEnabled || SystemClock.elapsedRealtime() >= deadline) return respond(socket, "二维码已过期", "403 Forbidden")
        val request = lines.first().split(' ')
        if (request.size != 3) return respond(socket, "页面不存在", "404 Not Found")
        val target = request[1]
        // 自动展示的添加码不开放工作台、日志或遥控权限。
        if (onVisit != null && target != path) return respond(socket, "页面不存在", "404 Not Found")
        val isRemote = target == remotePath
        if (target == "$path/logs" && request[0] == "GET" && fields["authorization"] == "Bearer $token" && paired) {
            return respond(socket, TvDiagnostics.report(), type = "text/plain")
        }
        val isState = target == "$path/api/state"
        if (target != path && !isRemote && !isState) return respond(socket, "页面不存在", "404 Not Found")
        val bearer = fields["authorization"] == "Bearer $token"
        if (isRemote && request[0] == "GET" && !bearer) return respond(socket, workbenchShell())
        if ((isRemote || isState) && !bearer) return respond(socket, "工作台授权已失效", "401 Unauthorized")
        if (request[0] == "GET") {
            if (isState) {
                val info = runCatching { state() }.getOrElse {
                    return respond(socket, "工作台已关闭", "403 Forbidden")
                }
                val status = org.json.JSONObject().put("playback", info.playback)
                    .put("positionMs", info.position).put("durationMs", info.duration)
                return respond(socket, status.toString(), type = "application/json")
            }
            if (isRemote) { pair(); return respond(socket, workbench()) }
            onVisit?.invoke()
            return respond(socket, accountPage())
        }
        if (isState) return respond(socket, "请求无效", "405 Method Not Allowed")
        if (request[0] != "POST" || fields["transfer-encoding"] != null || fields["origin"]?.let { it != "http://$host" } == true)
            return respond(socket, "请求无效", "400 Bad Request")
        val size = fields["content-length"]?.toIntOrNull() ?: return respond(socket, "请求长度无效", "411 Length Required")
        val contentType = fields["content-type"].orEmpty()
        val multipart = contentType.startsWith("multipart/form-data", true)
        val max = if (isRemote && multipart) MAX_FONT + 65536 else if (isRemote && nodeEngine != null) 3 * 1024 * 1024 else 65536
        if (size !in 1..max) return respond(socket, "上传内容过大", "413 Payload Too Large")
        val bodyDeadline = minOf(deadline, SystemClock.elapsedRealtime() + if (size > 64 * 1024) 30_000 else 4000)
        val body = ByteArray(size)
        var read = 0
        while (read < size) {
            val timeLeft = bodyDeadline - SystemClock.elapsedRealtime()
            if (timeLeft <= 0L) throw SocketTimeoutException()
            socket.soTimeout = timeLeft.toInt()
            val count = input.read(body, read, size - read)
            if (count < 0) return null
            read += count
        }
        if (SystemClock.elapsedRealtime() >= deadline) return respond(socket, "二维码已过期", "403 Forbidden")
        if (isRemote) {
            pair()
            val reply = try {
                if (multipart) {
                    val file = parseUpload(body, contentType) ?: return respond(socket, workbench("无法读取上传文件"))
                    PhoneReply(upload(file.field, file.name, file.bytes))
                } else {
                    if (contentType.substringBefore(';') != "application/x-www-form-urlencoded") return respond(socket, "请求格式无效", "400 Bad Request")
                    val values = form(body)
                    if (values["action"] == "disconnect") {
                        try { respond(socket, page("工作台已关闭", "<p>请在电视重新生成二维码后连接。</p>")) }
                        finally { close() }
                        return null
                    }
                    val action = values["action"].orEmpty().take(32)
                    val value = values["value"].orEmpty()
                    command(action, if (action == "subscription") value else value.take(4096), values["extra"].orEmpty().take(256))
                }
            } catch (_: Exception) { PhoneReply("操作失败，请刷新状态后重试") }
            reply.results?.let { results = it }
            return respond(socket, workbench(reply.message))
        }
        if (contentType.substringBefore(';') != "application/x-www-form-urlencoded") return respond(socket, "请求格式无效", "400 Bad Request")
        val account = try {
            val values = form(body)
            val address = values.getValue("address").takeIf { it.length <= 2048 } ?: throw IllegalArgumentException()
            val url = HttpsOrigin.normalizeServerAddress(address, allowLanHttp = lanHttpEnabled)
            val name = values.getValue("name").trim()
            val password = values.getValue("password")
            require(name.length in 1..256 && name.none { it.isISOControl() } && password.length <= 1024)
            HttpsOrigin(url) { lanHttpEnabled }
            val alias = values["alias"].orEmpty().trim()
            require(alias.length <= 80 && alias.none { it.isISOControl() })
            Account(url, name, password, alias)
        } catch (_: Exception) { return respond(socket, accountPage("地址或用户名无效，请返回修改。")) }
        respond(socket, page("账号配置", "<p>请在电视上核对服务器和用户名，确认登录。</p>"))
        return account
    }

    private fun form(body: ByteArray): Map<String, String> = String(body, Charsets.UTF_8).split('&').associate {
        URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
    }

    private fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
    private fun page(title: String, body: String) = """<!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${escape(title)}</title><style>
        body{font:16px system-ui,sans-serif;background:#101012;color:#f5f5f7;margin:0 auto;padding:24px;max-width:34rem}h2{margin:0 0 16px}section{background:#1d1d22;border:1px solid rgba(255,255,255,.12);padding:16px;border-radius:14px;margin:16px 0}h3{font-size:17px;margin:0 0 12px}p{line-height:1.5;white-space:pre-wrap;overflow-wrap:anywhere}input,select,button{box-sizing:border-box;font:inherit;padding:12px;border-radius:10px;border:0;margin:5px 0;width:100%}input,select{background:#28282f;color:#f5f5f7;border:1px solid rgba(255,255,255,.14)}button,a.button{background:#f2f2f5;color:#101012;font-weight:600;text-align:center;display:block;text-decoration:none;padding:12px;box-sizing:border-box;border-radius:10px}.grid{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:6px}.grid button{height:46px;font-size:14px;padding:6px;background:#28282f;color:#f5f5f7}.muted{color:#a1a1aa}.notice{color:#f5f5f7}a{color:#f5f5f7}progress{width:100%}form{margin:8px 0}</style><h2>${escape(title)}</h2>$body</html>"""
    private fun accountPage(message: String = "") = page("CovePlayer TV", """<p class="notice">${escape(message)}</p><p>请仅在可信局域网使用。账号和密码通过 HTTP 传输，提交后在电视确认。</p><a class="button" id="open-workbench" style="display:none">打开手机工作台</a><section><h3>添加服务器与账号</h3><form method="post" autocomplete="off"><label>服务器地址<input name="address" required maxlength="2048" placeholder="192.168.1.10:8096"></label><label>用户名<input name="name" required maxlength="256"></label><label>密码<input name="password" type="password" maxlength="1024"></label><label>名称（可选）<input name="alias" maxlength="80" placeholder="默认使用服务器名称"></label><button>发送到电视</button></form></section><script>
        const credential = location.hash.slice(1);
        history.replaceState(null, '', '$path');
        if (/^[0-9a-f]{32}$/.test(credential)) {
            const link = document.getElementById('open-workbench');
            link.href = '$remotePath#' + credential;
            link.style.display = '';
        }
        </script>""")

    private fun select(action: String, values: List<PhoneChoice>, label: String): String {
        if (values.isEmpty()) return ""
        val options = values.joinToString("") { "<option value=\"${escape(it.value)}\">${escape(it.label)}</option>" }
        return "<form method=\"post\" action=\"$remotePath\"><label>${escape(label)}<select name=\"value\">$options</select></label><button name=\"action\" value=\"$action\">${escape(label)}</button></form>"
    }

    private fun workbenchShell() = page("CovePlayer TV 工作台", """
        <main id="workbench">正在连接…</main>
        <script>
        const panel = document.getElementById('workbench');
        const credential = location.hash.slice(1);
        history.replaceState(null, '', '$remotePath');
        let busy = false;
        async function load(body) {
            if (busy) return;
            busy = true;
            try {
                if (!credential) throw Error();
                const response = await fetch('$remotePath', {
                    method: body ? 'POST' : 'GET', body,
                    headers: {'Authorization': 'Bearer ' + credential}, cache: 'no-store',
                    redirect: 'error'
                });
                if (!response.ok) throw Error();
                const page = new DOMParser().parseFromString(await response.text(), 'text/html');
                panel.replaceChildren(...page.body.childNodes);
            } catch (_) {
                panel.textContent = '连接已失效。请返回二维码页面或在电视上重新配对。';
            } finally {
                busy = false;
            }
        }
        panel.addEventListener('click', async event => {
            if (event.target.closest('#logs')) {
                try {
                    const response = await fetch('$path/logs', {headers: {'Authorization': 'Bearer ' + credential}, redirect: 'error'});
                    if (!response.ok) throw Error();
                    const a = document.createElement('a');
                    a.href = URL.createObjectURL(await response.blob());
                    a.download = 'CovePlayer-TV.txt';
                    a.click();
                    setTimeout(() => URL.revokeObjectURL(a.href), 10000);
                } catch (_) { alert('下载失败，请重新配对'); }
                return;
            }
            const link = event.target.closest('a');
            if (link && link.pathname === '$remotePath') {
                event.preventDefault();
                load();
            }
        });
        panel.addEventListener('submit', event => {
            event.preventDefault();
            const form = event.target;
            const fields = new FormData(form);
            const button = event.submitter;
            if (button && button.name) fields.append(button.name, button.value);
            load(form.enctype === 'multipart/form-data' ? fields : new URLSearchParams(fields));
        });
        load();
        </script>""")

    private fun workbench(message: String = ""): String {
        val info = runCatching { state() }.getOrElse { PhoneState("未连接", "电视暂时不可用") }
        fun button(action: String, label: String, value: String = "") = "<form method=\"post\" action=\"$remotePath\"><input type=\"hidden\" name=\"value\" value=\"${escape(value)}\"><button name=\"action\" value=\"$action\">${escape(label)}</button></form>"
        val position = info.position.coerceAtLeast(0) / 1000
        val duration = info.duration.coerceAtLeast(0) / 1000
        val subscription = if (nodeEngine == null) "" else """<section><h3>Mihomo 订阅</h3><form method="post" action="$remotePath" autocomplete="off"><textarea name="value" rows="5" style="width:100%" placeholder="HTTPS 订阅地址、Clash YAML 或 Base64 节点列表" required></textarea><p class="muted">工作台通过局域网明文传输，请只在可信网络使用。导入及节点选择需要电视确认。</p><button name="action" value="subscription">发送订阅</button></form></section>"""
        val migration = if (android.os.Build.VERSION.SDK_INT < 26) "" else """<section><h3>批量迁移服务器</h3><form method="post" action="$remotePath" enctype="multipart/form-data"><input type="file" name="sessions" accept=".json,application/json" required><p class="muted">仅上传 TV 或原版 V7 加密备份。请在电视上输入口令，确认后工作台会断开。</p><button>发送加密备份</button></form></section>"""
        val files = info.fonts.joinToString("") { "<option value=\"${escape(it.value)}\">${escape(it.label)}</option>" }
        return page("CovePlayer TV 工作台", """<p class="muted">已连接 · 闲置 30 分钟后过期</p>${button("disconnect", "结束工作台")}<p class="notice">${escape(message)}</p><section><h3>${escape(info.server)}</h3><p>${escape(info.playback)}</p><progress value="$position" max="${duration.coerceAtLeast(1)}"></progress><p class="muted">${position}s / ${duration}s · <a href="$remotePath">刷新状态</a></p><div class="grid">${button("play", "播放")}${button("pause", "暂停")}${button("stop", "停止")}${button("rewind", "快退")}${button("forward", "快进")}${button("key", "返回", "BACK")}${button("previous", "上一集")}${button("next", "下一集")}</div><form method="post" action="$remotePath"><input name="value" type="number" min="0" max="${duration.coerceAtLeast(1)}" value="$position"><button name="action" value="seek">定位到秒</button></form>${select("version", info.versions, "切换版本")}${select("audio", info.audio, "切换音轨")}${select("subtitle", info.subtitles, "切换字幕")}</section><section><h3>服务器与搜索</h3>${select("account", info.accounts, "切换账号")}<a href="$path">添加服务器与账号</a><form method="post" action="$remotePath"><input name="value" maxlength="256" placeholder="影视名称" required><button name="action" value="search">搜索</button></form>${results.joinToString("") { button("push", it.label, it.value) }}</section><section><h3>遥控器</h3><div class="grid">${listOf("DPAD_UP" to "上", "DPAD_LEFT" to "左", "DPAD_CENTER" to "确认", "DPAD_RIGHT" to "右", "DPAD_DOWN" to "下", "BACK" to "返回").joinToString("") { button("key", it.second, it.first) }}</div><form method="post" action="$remotePath"><input name="value" maxlength="4096" placeholder="输入文字"><button name="action" value="text">发送</button></form></section><section><button id="logs" type="button">下载脱敏播放与崩溃日志</button></section>$migration$subscription<section><h3>应用内代理</h3><form method="post" action="$remotePath" autocomplete="off"><label>可信局域网代理<input name="value" placeholder="http://192.168.1.2:7890" required maxlength="128" autocapitalize="off" spellcheck="false"></label><p class="muted">支持 http://IP:端口 或 socks5://IP:端口。无需账号密码，发送后须在电视确认。</p><button name="action" value="proxy">发送到电视</button></form></section><section><h3>字幕与字体</h3><form method="post" action="$remotePath" enctype="multipart/form-data"><input type="file" name="subtitle" accept=".srt,.vtt,.ass,.ssa" required><button>加载外挂字幕</button></form><form method="post" action="$remotePath" enctype="multipart/form-data"><input type="file" name="font" accept=".ttf,.otf" required><button>上传字体</button></form>${if (files.isEmpty()) "" else "<form method=\"post\" action=\"$remotePath\"><select name=\"value\">$files</select><input name=\"extra\" maxlength=\"100\" placeholder=\"新的字体名称（含扩展名）\"><button name=\"action\" value=\"renameFont\">重命名字体</button><button name=\"action\" value=\"deleteFont\">删除字体</button></form>"}</section>""")
    }

    private fun respond(socket: Socket, content: String, status: String = "200 OK", type: String = "text/html"): Account? {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $status\r\nContent-Type: $type; charset=utf-8\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply { write(headers.toByteArray()); write(bytes); flush() }
        return null
    }

    private data class Upload(val field: String, val name: String, val bytes: ByteArray)
    private fun parseUpload(body: ByteArray, contentType: String): Upload? {
        val boundary = contentType.substringAfter("boundary=", "").trim().trim('"')
        if (boundary.length !in 1..200 || boundary.any { it.isISOControl() }) return null
        val marker = "--$boundary\r\n".toByteArray()
        if (!body.copyOfRange(0, minOf(marker.size, body.size)).contentEquals(marker)) return null
        val headerEnd = body.indexOf("\r\n\r\n".toByteArray())
        if (headerEnd !in marker.size..16384) return null
        val header = String(body, marker.size, headerEnd - marker.size, Charsets.UTF_8)
        val field = Regex("(?:^|;)\\s*name=\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(header)?.groupValues?.get(1) ?: return null
        val name = Regex("filename=\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(header)?.groupValues?.get(1) ?: return null
        if (name.length !in 1..100 || name.any { it.isISOControl() || it == '/' || it == '\\' } || name in setOf(".", "..")) return null
        val start = headerEnd + 4
        val end = body.indexOf("\r\n--$boundary--".toByteArray(), start)
        if (end <= start || end - start > if (field == "subtitle") MAX_SUBTITLE_BYTES else MAX_FONT) return null
        if (field !in listOf("font", "subtitle", "sessions")) return null
        return Upload(field, name, body.copyOfRange(start, end))
    }

    private fun ByteArray.indexOf(needle: ByteArray, from: Int = 0): Int {
        if (needle.isEmpty() || size < needle.size) return -1
        for (index in from..(size - needle.size)) if (needle.indices.all { this[index + it] == needle[it] }) return index
        return -1
    }
}
