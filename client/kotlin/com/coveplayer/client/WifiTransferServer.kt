package com.coveplayer.client

import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.UUID

internal class WifiTransferServer(address: Inet4Address, private val directory: File) : Closeable {
    private val listener = ServerSocket(0, 3, address)
    private val host = "${address.hostAddress}:${listener.localPort}"
    private val path = "/${UUID.randomUUID()}"
    val url = "http://$host$path"
    val code = (100000 + SecureRandom().nextInt(900000)).toString()
    @Volatile private var connection: Socket? = null
    @Volatile var status = "等待手机连接"
        private set
    private var attempts = 0

    fun serve() {
        while (!listener.isClosed) {
            val socket = try { listener.accept() } catch (e: java.io.IOException) {
                if (!listener.isClosed) status = "连接失败，请重新开启传片"
                return
            }
            connection = socket
            try {
                if (listener.isClosed || !socket.inetAddress.isSiteLocalAddress) continue
                socket.soTimeout = 15000
                handle(socket)
            } catch (error: Exception) {
                status = if (error is IllegalArgumentException) error.message ?: "请求无效" else "传输中断，请重试"
                runCatching { respond(socket, status, "400 Bad Request") }
            } finally {
                // API 17 的 Socket 未实现 Closeable，不能使用 use。
                connection = null
                socket.close()
            }
        }
    }

    private fun handle(socket: Socket) {
        val input = socket.getInputStream().buffered(65536)
        var consumed = 0L
        fun line(): String {
            val bytes = java.io.ByteArrayOutputStream()
            while (consumed++ < 16384) {
                val ch = input.read()
                if (ch < 0) throw java.io.EOFException()
                if (ch == 10) return bytes.toString("UTF-8").removeSuffix("\r")
                bytes.write(ch)
            }
            throw IllegalArgumentException("请求头过长")
        }
        fun headers(): Map<String, String> {
            val fields = mutableMapOf<String, String>()
            while (true) {
                val row = line()
                if (row.isEmpty()) return fields
                val key = row.substringBefore(':').lowercase()
                require(fields.put(key, row.substringAfter(':').trim()) == null) { "请求头重复" }
            }
        }
        val request = line().split(' ')
        val fields = headers()
        require(request.getOrNull(1) == path && fields["host"] == host) { "地址已失效" }
        if (request.first() == "GET") {
            status = "手机已连接，等待上传"
            return respond(socket, page, html = true)
        }
        val origin = fields["origin"]
        require(request.first() == "POST" && "transfer-encoding" !in fields &&
            (origin == null || origin.equals("null", true) || origin.equals("http://$host", true))) { "请求无效" }
        require(attempts < 6) { "尝试过多，请重新开启传片" }
        if (fields["x-pair-code"] != code) {
            attempts++
            throw IllegalArgumentException("配对码不正确")
        }
        val type = fields["content-type"].orEmpty().split(';')
        val boundary = type.drop(1).singleOrNull { it.substringBefore('=').trim().equals("boundary", true) }
            ?.substringAfter('=', "")?.trim()?.removeSurrounding("\"").orEmpty()
        require(type.first().trim().equals("multipart/form-data", true) &&
            boundary.matches(Regex("[a-zA-Z0-9._-]{1,100}"))) { "上传格式无效" }
        val before = consumed
        require(line() == "--$boundary") { "无效文件边界" }
        val part = headers()["content-disposition"].orEmpty()
        val name = part.substringAfter("filename=\"", "").substringBefore('"')
        val size = fields["x-file-size"]?.toLongOrNull() ?: 0
        val tail = "\r\n--$boundary--".toByteArray()
        val extra = (fields["content-length"]?.toLongOrNull() ?: 0) - (consumed - before) - size - tail.size
        require(extra == 0L || extra == 2L) { "文件长度不匹配" }
        val end = if (extra == 0L) tail else tail + byteArrayOf(13, 10)
        receiveFile(directory, input, name, size, end) { percent -> status = "接收中 $percent% · $name" }
        status = "接收完成 · $name"
        respond(socket, status)
    }

    private fun respond(socket: Socket, body: String, result: String = "200 OK", html: Boolean = false) {
        val data = body.toByteArray()
        val type = if (html) "text/html" else "text/plain"
        val head = "HTTP/1.1 $result\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${data.size}\r\n" +
            "Connection: close\r\nReferrer-Policy: same-origin\r\nCache-Control: no-store\r\nX-Frame-Options: DENY\r\n\r\n"
        socket.getOutputStream().apply { write(head.toByteArray()); write(data); flush() }
    }

    override fun close() {
        listener.close()
        connection?.close()
    }

    private val page = """<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
        <style>body{font:17px system-ui;max-width:540px;margin:10vh auto;padding:24px;background:#181818;color:white}
        input,button,progress{display:block;width:100%;margin:20px 0;padding:12px;box-sizing:border-box;border:0;border-radius:18px}</style>
        <h2>CovePlayer TV · Wi-Fi 传片</h2><p>仅用于可信局域网。字幕和 XML 请与影片同名。</p>
        <input id=pin placeholder="电视上的 6 位配对码" inputmode=numeric maxlength=6>
        <input type=file id=file multiple><button id=send>开始上传</button><button id=stop>取消</button><progress id=bar max=100 value=0></progress><p id=msg></p>
        <script>let current;const el=id=>document.getElementById(id);
        el('stop').onclick=()=>current?.abort();
        el('send').onclick=async()=>{el('send').disabled=true;try{for(const file of el('file').files){
        await new Promise((ok,fail)=>{const x=current=new XMLHttpRequest();x.open('POST',location.pathname);
        x.setRequestHeader('X-Pair-Code',el('pin').value);x.setRequestHeader('X-File-Size',String(file.size));
        x.upload.onprogress=e=>{el('msg').textContent=file.name;el('bar').value=e.loaded/e.total*100};
        x.onload=()=>{el('msg').textContent=x.responseText;x.status===200?ok():fail()};
        x.onerror=x.onabort=()=>{el('msg').textContent='传输已中断';fail()};
        const data=new FormData();data.append('file',file);x.send(data)})}}finally{el('send').disabled=false}};</script>"""
}

internal fun receiveFile(directory: File, input: InputStream, name: String, size: Long, end: ByteArray,
                         progress: (Int) -> Unit) {
    val ext = name.substringAfterLast('.', "").lowercase()
    val media = ext in setOf("mkv", "mp4", "mov", "ts", "m2ts", "m4v", "webm", "avi")
    require(media || ext in setOf("srt", "vtt", "ass", "ssa", "xml", "ttf", "otf")) { "不支持此文件类型" }
    require(name.toByteArray().size in 1..240 && !name.startsWith('.') && name.none { it in "/\\:" || it.isISOControl() }) { "文件名无效" }
    require(directory.isDirectory || directory.mkdirs()) { "无法创建接收目录" }
    val target = File(directory, name)
    require(target.canonicalFile.parentFile == directory.canonicalFile && !target.exists()) { "文件已存在或路径无效" }
    require(size > 0 && (media || size <= 8L * 1024 * 1024)) { "附件须在 8 MiB 以内" }
    val reserve = 256L * 1024 * 1024
    require(size <= directory.usableSpace - reserve) { "空间不足，须保留 256 MiB" }
    val temp = File.createTempFile(".receiving", ".part", directory)
    try {
        temp.outputStream().use { out ->
            val buffer = ByteArray(64 * 1024)
            var done = 0L
            var checkAt = 0L
            while (done < size) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                if (done >= checkAt) {
                    require(size - done <= directory.usableSpace - reserve) { "存储空间不足" }
                    checkAt = done + 8L * 1024 * 1024
                }
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), size - done).toInt())
                if (count <= 0) throw java.io.EOFException()
                out.write(buffer, 0, count)
                done += count
                progress((done * 100 / size).toInt())
            }
            require(end.all { input.read() == it.toInt() }) { "上传未完成" }
        }
        require(!target.exists() && temp.renameTo(target)) { "保存文件失败" }
    } finally { if (temp.exists()) temp.delete() }
}
