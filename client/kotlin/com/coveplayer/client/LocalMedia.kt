package com.coveplayer.client

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.coveplayer.core.ServerError
import com.coveplayer.core.Stream
import com.coveplayer.core.Video
import org.json.JSONArray

internal fun isVideoFile(name: String) = name.substringAfterLast('.').lowercase() in
    listOf("mkv", "mp4", "avi", "mov", "ts", "m4v", "webm", "flv")

internal class LocalMedia(private val activity: Activity) {
    class Entry(val uri: Uri, val name: String, val folder: Boolean = false, val source: String = "") {
        val key get() = if (source.isEmpty()) uri.toString() else "$source-$uri"
    }

    val prefs = activity.getSharedPreferences("localMedia", Activity.MODE_PRIVATE)
    private val resolver = activity.contentResolver

    fun pick(folder: Boolean) {
        val action = when {
            folder -> Intent.ACTION_OPEN_DOCUMENT_TREE
            Build.VERSION.SDK_INT >= 19 -> Intent.ACTION_OPEN_DOCUMENT
            else -> Intent.ACTION_GET_CONTENT
        }
        val intent = Intent(action).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (!folder) intent.addCategory(Intent.CATEGORY_OPENABLE).setType("video/*")
        activity.startActivityForResult(intent, if (folder) 714 else 713)
    }

    fun read(uri: Uri, folder: Boolean, persist: Boolean): Entry {
        if (uri.scheme != "content") throw ServerError("请选择系统文件提供器中的视频或目录")
        val document = if (folder) DocumentsContract.buildDocumentUriUsingTree(uri,
            DocumentsContract.getTreeDocumentId(uri)) else uri
        val name = resolver.query(document, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: document.lastPathSegment?.substringAfterLast('/') ?: "本地视频"
        if (persist && Build.VERSION.SDK_INT >= 19) {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Entry(document, name, folder)
    }

    fun saveRemote(protocol: String, address: String, username: String, password: String, previous: Entry?): Entry {
        val smb = protocol == "SMB"
        val uri = if (smb) SmbMedia.directory(address) else Uri.parse(address.trimEnd('/') + "/")
        val base = uri.toString()
        val source = previous?.source ?: java.util.UUID.randomUUID().toString()
        val folder = Entry(uri, "$protocol · $base", true, source)
        val auth = if (smb) {
            SmbMedia(username, password).list(folder)
            JSONArray().put(username).put(password).toString()
        } else {
            val basic = if (username.isEmpty()) "" else okhttp3.Credentials.basic(username, password, Charsets.UTF_8)
            WebDav(base, basic).list(folder)
            basic
        }
        val saved = if (Build.VERSION.SDK_INT >= 23) TokenKey.encrypt(source, auth) else auth
        val edit = prefs.edit().putString("base-$source", base).putString("auth-$source", saved)
            .putBoolean("encrypted-$source", Build.VERSION.SDK_INT >= 23)
        if (previous != null && previous.uri != uri) {
            for (key in listOf("history", "queue")) {
                val entries = list(key).map { entry ->
                    if (entry.source != source) return@map entry
                    val relative = entry.uri.toString().removePrefix(previous.uri.toString())
                    val updated = Entry(Uri.parse(base + relative), entry.name, false, source)
                    edit.remove("position-${entry.key}").putLong("position-${updated.key}", position(entry))
                    updated
                }
                edit.putString(key, encode(entries))
            }
        }
        edit.putString("folders", encode(listOf(folder) + list("folders").filter { it.source != source })).apply()
        return folder
    }

    private fun credentials(entry: Entry): Pair<String, String> {
        val id = entry.source
        val base = prefs.getString("base-$id", null) ?: throw ServerError("请重新添加网络目录")
        if (!entry.uri.toString().startsWith(base)) throw ServerError("文件超出网络目录")
        val saved = prefs.getString("auth-$id", null) ?: throw ServerError("请重新添加网络目录")
        val auth = if (prefs.getBoolean("encrypted-$id", false)) TokenKey.decrypt(id, saved) else saved
        return base to auth
    }

    private fun smb(entry: Entry): SmbMedia {
        val auth = JSONArray(credentials(entry).second)
        return SmbMedia(auth.getString(0), auth.getString(1))
    }

    fun webDav(entry: Entry): WebDav {
        val (base, auth) = credentials(entry)
        return WebDav(base, auth)
    }

    fun removeFolder(folder: Entry) {
        val id = folder.source
        if (id.isEmpty() && Build.VERSION.SDK_INT >= 21) {
            val tree = DocumentsContract.buildTreeDocumentUri(folder.uri.authority!!,
                DocumentsContract.getTreeDocumentId(folder.uri))
            if (resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }) {
                resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            for (key in listOf("history", "queue")) {
                save(key, list(key).filterNot { it.uri.toString().startsWith("$tree/") })
            }
        } else if (id.isNotEmpty()) {
            prefs.edit().remove("base-$id").remove("auth-$id").remove("encrypted-$id").apply()
            for (key in listOf("history", "queue")) save(key, list(key).filter { it.source != id })
        }
        save("folders", list("folders").filter { it.key != folder.key })
    }

    fun children(folder: Entry): List<Entry> {
        if (folder.uri.scheme == "smb") return smb(folder).list(folder)
        if (folder.source.isNotEmpty()) return webDav(folder).list(folder)
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(folder.uri, DocumentsContract.getDocumentId(folder.uri))
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, OpenableColumns.DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE)
        val result = mutableListOf<Entry>()
        val cursor = resolver.query(uri, columns, null, null, null) ?: throw ServerError("无法打开目录，请重新授权")
        cursor.use {
            while (it.moveToNext()) {
                val mime = it.getString(2).orEmpty()
                val directory = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val name = it.getString(1) ?: continue
                if (!directory && !mime.startsWith("video/") && !isVideoFile(name)) continue
                result.add(Entry(DocumentsContract.buildDocumentUriUsingTree(uri, it.getString(0)), name, directory))
            }
        }
        return result.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
    }

    fun list(key: String): List<Entry> {
        val data = JSONArray(prefs.getString(key, "[]")!!)
        return List(data.length()) { i ->
            val row = data.getJSONArray(i)
            Entry(Uri.parse(row.getString(0)), row.getString(1), key == "folders", row.optString(2, ""))
        }
    }

    private fun encode(values: List<Entry>): String {
        val data = JSONArray()
        values.distinctBy { it.key }.forEach { data.put(JSONArray().put(it.uri.toString()).put(it.name).put(it.source)) }
        return data.toString()
    }

    fun save(key: String, values: List<Entry>) {
        prefs.edit().putString(key, encode(values)).apply()
    }

    fun position(entry: Entry) = prefs.getLong("position-${entry.key}", 0)

    fun video(entry: Entry, position: Long) = Video(entry.key, entry.name, "", false, false, position,
        emptyList(), "", "", null, null, null, 0L, false)

    fun stream(entry: Entry, position: Long): Pair<Stream, SmbMedia?> {
        if (entry.uri.scheme == "smb") {
            return Stream(entry.uri.toString(), emptyMap(), false, entry.key, "", "", "SMB", position, null, null) to smb(entry)
        }
        val remote = if (entry.source.isEmpty()) null else webDav(entry)
        return Stream(entry.uri.toString(), remote?.headers.orEmpty(), false, entry.key, "", "",
            if (remote == null) "Local" else "WebDAV", position, null, null) to null
    }
}
