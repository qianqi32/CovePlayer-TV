package com.coveplayer.client

import android.net.Uri
import android.util.Xml
import com.coveplayer.core.HttpsOrigin
import com.coveplayer.core.ServerError
import okhttp3.Request
import okhttp3.RequestBody
import org.xmlpull.v1.XmlPullParser
import java.io.DataInputStream
import java.io.IOException
import java.net.URI

internal class WebDav(private val base: String, private val origin: HttpsOrigin, val headers: Map<String, String>) {
    constructor(base: String, credentials: String) : this(base, HttpsOrigin(base),
        if (credentials.isEmpty()) emptyMap() else mapOf("Authorization" to credentials))

    @Suppress("DEPRECATION_ERROR")
    fun preferences(name: String, upload: org.json.JSONObject? = null, ifMatch: String? = null): Backup? {
        val url = Uri.parse(base).buildUpon().appendPath("coveplayer-tv-$name.json").build()
        val request = Request.Builder().url(url.toString())
        if (ifMatch != null) request.header("If-Match", ifMatch)
        headers.forEach { (key, value) -> request.header(key, value) }
        if (upload != null) request.header("Content-Type", "application/json; charset=utf-8")
            .put(RequestBody.create(null, upload.toString()))
        http.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful) throw ServerError("偏好同步失败（HTTP ${response.code()}）")
            if (upload != null) return null
            val body = response.body() ?: throw ServerError("备份为空")
            val source = body.source()
            if (source.request(65537L)) throw ServerError("偏好备份过大")
            return Backup(org.json.JSONObject(body.string()), response.header("ETag"))
        }
    }

    class Backup(val data: org.json.JSONObject, val tag: String?)

    @Suppress("DEPRECATION_ERROR")
    fun isoReader(uri: Uri): RemoteIsoReader {
        val url = uri.toString()
        if (!origin.sameServer(url) || !url.startsWith(base)) throw ServerError("镜像地址超出 WebDAV 范围")
        val rangeHeader = Regex("""bytes (\d+)-(\d+)/(\d+)""")
        val client = http.newBuilder().followRedirects(false).build()
        fun range(start: Long, end: Long, consume: (okhttp3.ResponseBody, Long) -> Unit) {
            val request = Request.Builder().url(url).header("Range", "bytes=$start-$end")
                .header("Accept-Encoding", "identity")
            headers.forEach { (key, value) -> request.header(key, value) }
            client.newCall(request.build()).execute().use { response ->
                val match = response.header("Content-Range")?.let(rangeHeader::matchEntire)
                val size = match?.groupValues?.get(3)?.toLongOrNull()
                if (response.code() != 206 || match?.groupValues?.get(1)?.toLongOrNull() != start ||
                    match.groupValues[2].toLongOrNull() != end || size == null || size <= end) {
                    throw ServerError("WebDAV 服务器未按请求返回 ISO 文件范围")
                }
                consume(response.body() ?: throw IOException("WebDAV 返回的镜像数据为空"), size)
            }
        }
        var size = 0L
        range(0, 0) { _, total -> size = total }
        return RemoteIsoReader(size) { start, bytes, length ->
            range(start, start + length - 1) { body, total ->
                if (total != size) throw IOException("播放期间镜像大小发生变化")
                DataInputStream(body.byteStream()).use { it.readFully(bytes, 0, length) }
            }
        }
    }

    fun list(folder: LocalMedia.Entry, acceptFile: (String) -> Boolean = ::isVideoFile): List<LocalMedia.Entry> =
        listBy(folder.uri, folder.source, includeDirectories = true, acceptFile)

    fun listDisc(folder: LocalMedia.Entry, acceptFile: (String) -> Boolean): List<LocalMedia.Entry> =
        listBy(folder.uri, folder.source, includeDirectories = true, acceptFile, disc = true)

    fun listSubtitles(folderUri: Uri, source: String): List<LocalMedia.Entry> = try {
        listBy(folderUri, source, includeDirectories = false, ::isSidecarFile)
    } catch (_: Exception) {
        emptyList()
    }

    @Suppress("DEPRECATION_ERROR")
    fun openSubtitleBytes(uri: Uri): ByteArray {
        val url = uri.toString()
        if (!origin.sameServer(url)) throw ServerError("字幕地址超出 WebDAV 范围")
        val request = Request.Builder().url(url)
        headers.forEach { (key, value) -> request.header(key, value) }
        http.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful) throw ServerError("下载字幕失败（HTTP ${response.code()}）")
            val body = response.body() ?: throw ServerError("字幕内容为空")
            return readSubtitleBytes(body.byteStream())
        }
    }

    @Suppress("DEPRECATION_ERROR")
    private fun listBy(folderUri: Uri, source: String, includeDirectories: Boolean,
                       acceptFile: (String) -> Boolean, disc: Boolean = false): List<LocalMedia.Entry> {
        val folder = if (disc) folderUri.buildUpon()
            .encodedPath(folderUri.encodedPath.orEmpty().trimEnd('/') + "/").build()
        else Uri.parse(folderUri.toString().trimEnd('/') + "/")
        val address = folder.toString()
        if (!origin.sameServer(address) || !address.startsWith(base)) throw ServerError("目录超出 WebDAV 范围")
        val xml = """<d:propfind xmlns:d="DAV:"><d:prop><d:displayname/><d:resourcetype/></d:prop></d:propfind>"""
        val request = Request.Builder().url(address).header("Depth", "1").header("Content-Type", "application/xml")
            .method("PROPFIND", RequestBody.create(null, xml))
        headers.forEach { (key, value) -> request.header(key, value) }
        val entries = mutableListOf<LocalMedia.Entry>()
        val client = if (disc) discClient else http
        client.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful) throw ServerError("WebDAV 目录读取失败（HTTP ${response.code()}）")
            val parser = Xml.newPullParser()
            val body = response.body() ?: throw ServerError("WebDAV 目录内容为空")
            if (disc && body.source().request(1024 * 1024L + 1)) throw ServerError("服务器蓝光目录过大")
            parser.setInput(body.byteStream(), "UTF-8")
            val directoryPath = folder.encodedPath.orEmpty()
            var href = ""
            var name = ""
            var directory = false
            var found = false
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "response" -> {
                            found = true
                            href = ""
                            name = ""
                            directory = false
                        }
                        "href" -> href = parser.nextText().trim()
                        "displayname" -> name = parser.nextText().trim()
                        "collection" -> directory = true
                    }
                } else if (parser.eventType == XmlPullParser.END_TAG && parser.name == "response" && href.isNotBlank()) {
                    val target = URI(address).resolve(href).normalize()
                    if (!origin.sameServer(target.toString()) || target.fragment != null ||
                        target.rawQuery != null && (!disc || target.rawQuery != folder.encodedQuery)) continue
                    val targetUri = Uri.parse(target.toString())
                    val path = targetUri.encodedPath.orEmpty().trimEnd('/')
                    if (!path.startsWith(directoryPath) || path == directoryPath.trimEnd('/')) continue
                    if (disc && '/' in path.removePrefix(directoryPath)) continue
                    val uri = targetUri.buildUpon().encodedPath(path + if (directory) "/" else "")
                        .encodedQuery(if (disc) folder.encodedQuery else null).build()
                    if (uri.pathSegments.any { it == "." || it == ".." || '/' in it || '\\' in it }) continue
                    val title = if (disc) uri.lastPathSegment.orEmpty() else name.ifBlank { uri.lastPathSegment ?: "" }
                    if ((directory && includeDirectories) || (!directory && acceptFile(title))) {
                        entries.add(LocalMedia.Entry(uri, title, directory, source))
                        if (disc && entries.size > 1024) throw ServerError("服务器蓝光目录条目过多")
                    }
                }
            }
            if (!found) throw ServerError("WebDAV 未返回目录信息")
        }
        return entries.distinctBy { it.key }.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
    }

    private companion object {
        val discClient = http.newBuilder().callTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build()
    }
}
