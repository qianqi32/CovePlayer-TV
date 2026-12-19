package com.coveplayer.client

import android.net.Uri
import android.util.Xml
import com.coveplayer.core.HttpsOrigin
import com.coveplayer.core.ServerError
import okhttp3.Request
import okhttp3.RequestBody
import org.xmlpull.v1.XmlPullParser
import java.net.URI

internal class WebDav(private val base: String, private val credentials: String) {
    private val origin = HttpsOrigin(base)
    val headers = if (credentials.isEmpty()) emptyMap() else mapOf("Authorization" to credentials)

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
    fun list(folder: LocalMedia.Entry): List<LocalMedia.Entry> {
        val address = folder.uri.toString()
        if (!origin.sameServer(address) || !address.startsWith(base)) throw ServerError("目录超出 WebDAV 范围")
        val xml = """<d:propfind xmlns:d="DAV:"><d:prop><d:displayname/><d:resourcetype/></d:prop></d:propfind>"""
        val request = Request.Builder().url(address).header("Depth", "1").header("Content-Type", "application/xml")
            .method("PROPFIND", RequestBody.create(null, xml))
        headers.forEach { (key, value) -> request.header(key, value) }
        val entries = mutableListOf<LocalMedia.Entry>()
        http.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful) throw ServerError("WebDAV 目录读取失败（HTTP ${response.code()}）")
            val parser = Xml.newPullParser()
            parser.setInput(response.body()!!.byteStream(), "UTF-8")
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
                    if (!origin.sameServer(target.toString()) || target.query != null || target.fragment != null) continue
                    val url = target.toString().trimEnd('/') + if (directory) "/" else ""
                    if (url.trimEnd('/') == address.trimEnd('/') || !url.startsWith(address)) continue
                    val uri = Uri.parse(url)
                    if (uri.pathSegments.any { it == ".." || '/' in it }) continue
                    val title = name.ifBlank { uri.lastPathSegment ?: "" }
                    if (directory || isVideoFile(title)) entries.add(LocalMedia.Entry(uri, title, directory, folder.source))
                }
            }
            if (!found) throw ServerError("WebDAV 未返回目录信息")
        }
        return entries.distinctBy { it.key }.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
    }
}
