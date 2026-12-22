package com.coveplayer.client

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.util.AtomicFile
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
    private val app = context.applicationContext
    private val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    private val network = context.getSharedPreferences("network", Context.MODE_PRIVATE)
    private val directory = File(app.filesDir, "videos")
    private val manifestFile = File(app.filesDir, "offline-download-manifest-v1.json")
    private val manifest = AtomicFile(manifestFile)

    class Download(val id: String, val title: String, val file: File, val status: String, val owner: String,
                   val bytes: Long = 0L, val total: Long = -1L) {
        fun entry() = LocalMedia.Entry(Uri.fromFile(file), title)
    }

    companion object {
        private const val spaceReserve = 8L * 1024 * 1024
        private val manifestLock = Any()
        private val storageLock = Any()
        private val reservedBytes = mutableMapOf<String, Long>()
        private val running = ConcurrentHashMap<String, Call>()
        private val retrying = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    }

    private fun records(): Map<String, JSONObject> = synchronized(manifestLock) {
        val result = linkedMapOf<String, JSONObject>()
        val legacy = prefs.all
        legacy.forEach { (id, value) ->
            if (value is String) runCatching { result[id] = JSONObject(value) }
        }
        val bytes = try {
            manifest.readFully()
        } catch (error: java.io.FileNotFoundException) {
            if (!manifestFile.exists() && !File(manifestFile.path + ".bak").exists()) return@synchronized result
            throw ServerError("无法读取离线下载清单")
        } catch (error: java.io.IOException) {
            throw ServerError("无法读取离线下载清单")
        }
        try {
            val root = JSONObject(bytes.toString(Charsets.UTF_8))
            val version = root.getInt("version")
            if (version !in 1..2) throw ServerError("离线下载清单版本不受支持")
            val entries = root.getJSONObject("entries")
            if (version == 2) result.clear()
            for (id in entries.keys()) {
                val entry = entries.getJSONObject(id)
                entry.getString("title")
                entry.getString("owner")
                result[id] = entry
            }
        } catch (error: org.json.JSONException) {
            throw ServerError("离线下载清单已损坏，原有记录和视频已保留")
        }
        result
    }

    private fun saveRecord(id: String, info: JSONObject): Boolean = synchronized(manifestLock) {
        writeRecords(records().toMutableMap().apply { put(id, info) })
    }

    private fun removeRecord(id: String): Boolean = synchronized(manifestLock) {
        if (!writeRecords(records().toMutableMap().apply { remove(id) })) return@synchronized false
        prefs.edit().remove(id).apply()
        true
    }

    private fun writeRecords(entries: Map<String, JSONObject>): Boolean {
        val root = JSONObject().put("version", 2).put("updatedAt", System.currentTimeMillis())
            .put("entries", JSONObject(entries))
        val output = try { manifest.startWrite() } catch (_: java.io.IOException) { return false }
        return try {
            output.write(root.toString().toByteArray(Charsets.UTF_8))
            manifest.finishWrite(output)
            true
        } catch (_: java.io.IOException) {
            manifest.failWrite(output)
            false
        }
    }

    fun list(): List<Download> = records().map { (id, info) ->
        val file = File(directory, id)
        val status = when {
            file.isFile -> "已完成"
            running.containsKey(id) -> "下载中 · ${File(directory, "$id.part").length() / 1048576} MB"
            info.optString("state") == "completed" -> "下载文件已丢失"
            eligible(id, info) && !allowsAutomaticTransfer() -> "等待不计流量的网络"
            eligible(id, info) -> info.optString("error", "等待自动续传")
            else -> info.optString("error", "下载中断")
        }
        Download(id, info.getString("title"), file, status, info.getString("owner"),
            if (file.isFile) file.length() else File(directory, "$id.part").length(), info.optLong("total", -1L))
    }.sortedBy { it.title }

    @Suppress("DEPRECATION_ERROR")
    fun start(server: Server, video: Video, expectedId: String? = null, automatically: Boolean = false,
              attempt: OfflineDownloadAttempt? = null) {
        val account = server.account
        val owner = "${account.deviceId}/${video.id}"
        val url = server.downloadUrl(video)
        val origin = server.origin
        val resource = origin.resourceClient(server.headers, playback = true)
        val client = attempt?.bind(resource) ?: resource
        val transfer = synchronized(manifestLock) {
            val entries = records()
            val old = entries.entries.firstOrNull { it.value.optString("owner") == owner }
            if (expectedId != null && old?.key != expectedId) throw ServerError("下载记录已移除")
            if (attempt?.stopped == true || (automatically && old?.value?.optBoolean("autoRetry") != true)) return
            val savedServer = old?.value?.optString("serverId").orEmpty()
            if (savedServer.isNotBlank() && account.serverId.isNotBlank() && savedServer != account.serverId) {
                throw ServerError("下载记录属于其他服务器")
            }
            val id = old?.key ?: UUID.randomUUID().toString()
            val target = File(directory, id)
            if (target.isFile) throw ServerError("该视频已下载")
            val partial = File(directory, "$id.part")
            val info = old?.value?.let { JSONObject(it.toString()) } ?: JSONObject()
            if (!automatically && !info.optBoolean("autoRetry")) info.remove("jobId")
            if (info.optString("downloadUrl") != url) info.remove("etag")
            info.put("title", video.title).put("owner", owner)
                .put("serverId", account.serverId).put("itemId", video.id)
                .put("downloadUrl", url).put("updatedAt", System.currentTimeMillis())
                .put("state", "running").put("autoRetry", true).remove("error")
            val tag = info.optString("etag")
            val offset = partial.length()
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
            if (offset > 0 && tag.isNotEmpty()) request.header("Range", "bytes=$offset-").header("If-Range", tag)
            val call = client.newCall(request.build())
            if (running.putIfAbsent(id, call) != null) {
                if (automatically) return
                throw ServerError("该视频正在下载")
            }
            if (!saveRecord(id, info)) {
                running.remove(id)
                throw ServerError("无法保存下载记录")
            }
            if (attempt == null) ensureJob(id, info, entries)
            Runnable {
                try {
                    if (!directory.mkdirs() && !directory.isDirectory) throw ServerError("无法创建下载目录")
                    (attempt?.execute(call) ?: call.execute()).use { response ->
                        val append = response.code() == 206
                        if (response.code() == 416) {
                            info.remove("etag")
                            throw ServerError("原片范围已变化，请重新下载")
                        }
                        if (!append && response.code() != 200) {
                            throw ServerError("下载失败（HTTP ${response.code()}）", response.code())
                        }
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
                        val required = if (total < 0) 0L else if (append) total - offset else total
                        synchronized(storageLock) {
                            requireSpace(required)
                            reservedBytes[id] = required
                        }
                        if (total >= 0) info.put("total", total) else info.remove("total")
                        val output = synchronized(manifestLock) {
                            if (running[id] !== call || call.isCanceled()) throw ServerError("已取消")
                            if (!append) {
                                info.put("etag", etag ?: "")
                                // 先截断旧片段，避免进程在写入新 ETag 和替换旧文件之间退出。
                                java.io.FileOutputStream(partial, false).close()
                                if (!saveRecord(id, info)) throw ServerError("无法保存续传记录")
                            }
                            java.io.FileOutputStream(partial, true)
                        }
                        output.use { file ->
                            val input = body.byteStream()
                            val buffer = ByteArray(65536)
                            var written = if (append) offset else 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (total >= 0 && count > total - written) {
                                    info.remove("etag")
                                    throw ServerError("下载响应超过声明的文件范围")
                                }
                                synchronized(storageLock) {
                                    if (total < 0) requireSpace(count.toLong())
                                    try {
                                        file.write(buffer, 0, count)
                                    } catch (error: java.io.IOException) {
                                        throw ServerError("无法写入离线文件，请检查剩余空间")
                                    }
                                    if (total >= 0) reservedBytes[id] = total - written - count
                                }
                                written += count
                            }
                        }
                        if (partial.length() == 0L || total >= 0 && partial.length() != total) {
                            throw ServerError("下载文件不完整")
                        }
                    }
                    synchronized(manifestLock) {
                        if (running[id] !== call || call.isCanceled()) throw ServerError("已取消")
                        if (!partial.renameTo(target)) throw ServerError("保存视频失败")
                        if (!saveRecord(id, info.put("state", "completed").put("autoRetry", false)
                                .put("updatedAt", System.currentTimeMillis()))) {
                            throw ServerError("视频已保存，下载记录更新失败")
                        }
                    }
                } catch (error: Exception) {
                    val canceled = call.isCanceled()
                    val stoppedBySystem = attempt?.stopped == true
                    val reason = when {
                        stoppedBySystem -> "等待系统恢复下载"
                        canceled -> "已暂停"
                        error is ServerError -> failureMessage(error)
                        else -> "下载失败，请检查网络与存储空间"
                    }
                    val retryable = stoppedBySystem || !canceled && isRetryable(error)
                    synchronized(manifestLock) {
                        if (running[id] === call && !target.isFile && records()[id]?.optBoolean("autoRetry") == true) {
                            saveRecord(id, info.put("state", "paused").put("autoRetry", retryable).put("error", reason)
                                .put("updatedAt", System.currentTimeMillis()))
                        }
                    }
                } finally {
                    synchronized(storageLock) { reservedBytes.remove(id) }
                    synchronized(manifestLock) {
                        if (running.remove(id, call) && info.optString("etag").isEmpty()) partial.delete()
                    }
                }
            }
        }
        if (attempt == null) Thread(transfer, "offline-download").start() else transfer.run()
    }

    private fun requireSpace(bytes: Long) {
        if (directory.usableSpace - spaceReserve - reservedBytes.values.sum() < bytes) {
            throw ServerError("存储空间不足，已暂停下载")
        }
    }

    fun active(download: Download) = running.containsKey(download.id)

    fun unmeteredOnly() = network.getBoolean("offlineUnmetered", true)

    fun setUnmeteredOnly(enabled: Boolean) {
        synchronized(manifestLock) {
            val entries = records()
            if (!network.edit().putBoolean("offlineUnmetered", enabled).commit()) {
                throw ServerError("无法保存后台下载网络设置")
            }
            entries.forEach { (id, info) ->
                if (eligible(id, info)) ensureJob(id, info, entries)
            }
        }
    }

    private fun allowsAutomaticTransfer(): Boolean {
        val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return !unmeteredOnly() || !connectivity.isActiveNetworkMetered
    }

    fun canPause(download: Download) =
        active(download) || records()[download.id]?.let { eligible(download.id, it) } == true

    private fun eligible(id: String, info: JSONObject) =
        info.optBoolean("autoRetry") && info.optString("state") in setOf("paused", "running") &&
            info.optString("itemId").isNotBlank() && !File(directory, id).isFile

    private fun isRetryable(error: Exception): Boolean {
        val status = (error as? ServerError)?.status
        return error is java.io.IOException || status == 408 || status == 429 || status != null && status in 500..599
    }

    private fun ensureJob(id: String, info: JSONObject, entries: Map<String, JSONObject>): Boolean {
        if (Build.VERSION.SDK_INT < 21) return false
        var jobId = info.optInt("jobId", 0)
        if (jobId == 0) {
            jobId = (entries.values.maxOfOrNull { it.optInt("jobId", 0) } ?: 0).coerceAtLeast(100_000) + 1
            info.put("jobId", jobId)
            if (!saveRecord(id, info)) return false
        }
        return OfflineDownloadJob.ensure(app, id, jobId, unmeteredOnly())
    }

    private fun cancelJob(info: JSONObject) {
        if (Build.VERSION.SDK_INT >= 21) {
            val jobId = info.optInt("jobId", 0)
            if (jobId > 0) OfflineDownloadJob.cancel(app, jobId)
        }
    }

    fun runScheduled(id: String, jobId: Int, attempt: OfflineDownloadAttempt): Boolean {
        val info = synchronized(manifestLock) {
            records()[id]?.takeIf { it.optInt("jobId") == jobId && eligible(id, it) }
                ?: return false
        }
        if (running.containsKey(id)) return true
        val owner = info.optString("owner").substringBefore('/')
        try {
            attempt.checkRunning()
            val saved = Accounts(app).get(owner)
            if (saved.address.startsWith("http://", true) &&
                !app.getSharedPreferences("network", Context.MODE_PRIVATE).getBoolean("lanHttp", true)) {
                throw ServerError("局域网 HTTP 已关闭")
            }
            val server = saved.server(downloadTransport(attempt))
            val video = server.details(info.getString("itemId"))
            start(server, video, expectedId = id, automatically = true, attempt = attempt)
        } catch (error: Exception) {
            if (attempt.stopped || running.containsKey(id)) return true
            synchronized(manifestLock) {
                val current = records()[id]?.takeIf { it.optInt("jobId") == jobId && eligible(id, it) }
                    ?: return false
                val retry = isRetryable(error)
                saveRecord(id, current.put("state", "paused").put("autoRetry", retry)
                    .put("error", failureMessage(error)).put("updatedAt", System.currentTimeMillis()))
                return retry
            }
        }
        return records()[id]?.let { eligible(id, it) } == true
    }

    fun resume(server: Server, download: Download, video: Video) {
        if (download.file.isFile) throw ServerError("该视频已下载")
        val expected = "${server.account.deviceId}/${video.id}"
        val saved = records()[download.id]
        if (saved != null && saved.optString("owner") != expected) throw ServerError("下载记录与当前账号或媒体不匹配")
        start(server, video, expectedId = download.id)
    }

    /** 为旧清单补登记系统任务。只有系统调度不可用时才在前台直接恢复。 */
    fun retryPending(server: Server) {
        val ownerPrefix = "${server.account.deviceId}/"
        val saved = try {
            records()
        } catch (error: ServerError) {
            android.util.Log.w("OfflineDownload", "无法恢复下载", error)
            return
        }
        val pending = saved.filter { (id, info) ->
            id !in running.keys && info.optString("owner").startsWith(ownerPrefix) && eligible(id, info)
        }
        for ((id, info) in pending) {
            val scheduled = synchronized(manifestLock) {
                val entries = records()
                val current = entries[id] ?: return@synchronized false
                eligible(id, current) && ensureJob(id, current, entries)
            }
            if (scheduled || !allowsAutomaticTransfer() || !retrying.add(id)) continue
            Thread {
                try {
                    val video = server.details(info.getString("itemId"))
                    start(server, video, expectedId = id, automatically = true)
                } catch (_: Exception) {
                    // 详情请求失败时保留清单，下一次前台进入再尝试。
                } finally {
                    retrying.remove(id)
                }
            }.start()
        }
    }

    fun cancel(download: Download) = synchronized(manifestLock) {
        val call = running[download.id]
        val info = records()[download.id] ?: throw ServerError("下载记录已移除")
        if (download.file.isFile || call == null && !eligible(download.id, info)) throw ServerError("该下载当前没有运行")
        if (!saveRecord(download.id, info.put("state", "paused").put("autoRetry", false)
                .put("error", "已暂停").put("updatedAt", System.currentTimeMillis()))) {
            throw ServerError("无法保存暂停状态")
        }
        cancelJob(info)
        call?.cancel()
    }

    fun pauseHttp() = synchronized(manifestLock) {
        val entries = try {
            records()
        } catch (error: ServerError) {
            @Suppress("DEPRECATION_ERROR")
            running.values.filter { it.request().url().scheme() == "http" }.forEach { it.cancel() }
            android.util.Log.w("OfflineDownload", "无法修改 HTTP 下载清单", error)
            return@synchronized
        }
        val paused = entries.filter { (id, info) ->
            eligible(id, info) && info.optString("downloadUrl").startsWith("http://", true)
        }
        if (paused.isEmpty()) return@synchronized
        paused.values.forEach {
            it.put("state", "paused").put("autoRetry", false).put("error", "局域网 HTTP 已关闭")
                .put("updatedAt", System.currentTimeMillis())
        }
        writeRecords(entries)
        paused.forEach { (id, info) ->
            cancelJob(info)
            running[id]?.cancel()
        }
    }

    fun remove(download: Download) = synchronized(manifestLock) {
        if (running.containsKey(download.id)) throw ServerError("请先取消下载")
        for (file in listOf(download.file, File(directory, "${download.id}.part"))) {
            if (file.exists() && !file.delete()) throw ServerError("无法移除下载文件")
        }
        val info = records()[download.id]
        if (!removeRecord(download.id)) throw ServerError("无法移除下载记录")
        info?.let(::cancelJob)
    }

    fun removeOwner(ownerId: String) = synchronized(manifestLock) {
        val entries = try {
            records()
        } catch (error: ServerError) {
            android.util.Log.w("OfflineDownload", "无法移除此账号的离线记录", error)
            return@synchronized
        }
        entries.filterValues { it.optString("owner").substringBefore('/') == ownerId }.forEach { (id, info) ->
            cancelJob(info)
            running.remove(id)?.cancel()
            File(directory, id).delete()
            File(directory, "$id.part").delete()
            removeRecord(id)
        }
    }
}
