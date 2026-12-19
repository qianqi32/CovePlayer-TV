package com.coveplayer.client

import android.content.Context
import android.net.Uri
import com.coveplayer.core.Server
import com.coveplayer.core.ServerError
import com.coveplayer.core.Video
import okhttp3.Call
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class OfflineVideos(context: Context) {
    private val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    private val directory = File(context.filesDir, "videos")

    class Download(val id: String, val title: String, val file: File, val status: String, val owner: String) {
        fun entry() = LocalMedia.Entry(Uri.fromFile(file), title)
    }

    companion object {
        private val running = ConcurrentHashMap<String, Call>()
    }

    fun list(): List<Download> = prefs.all.map { (id, value) ->
        val info = JSONObject(value as String)
        val file = File(directory, id)
        val status = when {
            file.isFile -> "已完成"
            running.containsKey(id) -> "下载中 · ${File(directory, "$id.part").length() / 1048576} MB"
            else -> info.optString("error", "下载中断")
        }
        Download(id, info.getString("title"), file, status, info.getString("owner"))
    }.sortedBy { it.title }

    @Suppress("DEPRECATION_ERROR")
    fun start(server: Server, video: Video) {
        val account = server.account
        val owner = "${account.deviceId}/${video.id}"
        val url = server.downloadUrl(video)
        val origin = server.origin
        val client = origin.resourceClient(server.headers)
        val old = prefs.all.entries.firstOrNull { JSONObject(it.value as String).getString("owner") == owner }
        val id = old?.key ?: UUID.randomUUID().toString()
        val target = File(directory, id)
        if (target.isFile) throw ServerError("该视频已下载")
        val partial = File(directory, "$id.part")
        val info = old?.let { JSONObject(it.value as String) } ?: JSONObject()
        info.put("title", video.title).put("owner", owner).remove("error")
        val tag = info.optString("etag")
        val offset = partial.length()
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
        if (offset > 0 && tag.isNotEmpty()) request.header("Range", "bytes=$offset-").header("If-Range", tag)
        val call = client.newCall(request.build())
        if (running.putIfAbsent(id, call) != null) throw ServerError("该视频正在下载")
        if (!prefs.edit().putString(id, info.toString()).commit()) {
            running.remove(id)
            throw ServerError("无法保存下载记录")
        }
        Thread {
            try {
                if (!directory.mkdirs() && !directory.isDirectory) throw ServerError("无法创建下载目录")
                call.execute().use { response ->
                    val append = response.code() == 206
                    if (response.code() == 416) {
                        info.remove("etag")
                        throw ServerError("原片范围已变化，请重新下载")
                    }
                    if (!append && response.code() != 200) throw ServerError("下载失败（HTTP ${response.code()}）")
                    val body = response.body() ?: throw ServerError("下载内容为空")
                    val mime = response.header("Content-Type").orEmpty().lowercase()
                    if (mime.startsWith("text/") || mime.contains("json") || mime.contains("html")) {
                        throw ServerError("下载地址未返回媒体文件")
                    }
                    val etag = response.header("ETag")?.takeIf { it.startsWith('"') && it.endsWith('"') }
                    val total = if (append) {
                        val range = response.header("Content-Range").orEmpty()
                        val length = range.substringAfterLast('/').toLongOrNull()
                        if (offset == 0L || tag.isEmpty() || etag != null && tag != etag || length == null ||
                            length <= offset || range != "bytes $offset-${length - 1}/$length") {
                            info.remove("etag")
                            throw ServerError("续传范围不匹配，请重新下载")
                        }
                        length
                    } else body.contentLength()
                    java.io.FileOutputStream(partial, append).use { output ->
                        if (!append) {
                            info.put("etag", etag ?: "")
                            if (!prefs.edit().putString(id, info.toString()).commit()) throw ServerError("无法保存续传记录")
                        }
                        body.byteStream().copyTo(output, 65536)
                    }
                    if (partial.length() == 0L || total >= 0 && partial.length() != total) {
                        throw ServerError("下载文件不完整")
                    }
                }
                if (call.isCanceled()) throw ServerError("已取消")
                if (!partial.renameTo(target)) throw ServerError("保存视频失败")
            } catch (error: Exception) {
                val reason = when {
                    call.isCanceled() -> "已暂停"
                    error is ServerError -> failureMessage(error)
                    else -> "下载失败，请检查网络与存储空间"
                }
                prefs.edit().putString(id, info.put("error", reason).toString()).apply()
            } finally {
                if (info.optString("etag").isEmpty()) partial.delete()
                running.remove(id)
            }
        }.start()
    }

    fun active(download: Download) = running[download.id]

    @Suppress("DEPRECATION_ERROR")
    fun pauseHttp() {
        for (call in running.values) {
            if (!call.request().url().isHttps) call.cancel()
        }
    }

    fun remove(download: Download) {
        if (running.containsKey(download.id)) throw ServerError("请先取消下载")
        for (file in listOf(download.file, File(directory, "${download.id}.part"))) {
            if (file.exists() && !file.delete()) throw ServerError("无法移除下载文件")
        }
        if (!prefs.edit().remove(download.id).commit()) throw ServerError("无法移除下载记录")
    }
}
