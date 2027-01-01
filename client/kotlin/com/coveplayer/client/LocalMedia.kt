package com.coveplayer.client

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.media3.datasource.DataSource
import com.coveplayer.core.HttpsOrigin
import com.coveplayer.core.ServerError
import com.coveplayer.core.Stream
import com.coveplayer.core.Video
import org.json.JSONArray

internal fun isVideoFile(name: String) = name.substringAfterLast('.').lowercase() in
    listOf("mkv", "mp4", "avi", "mov", "ts", "m2ts", "m4v", "webm", "flv", "iso")

internal fun isSidecarFile(name: String) = isSubtitleFile(name) || name.endsWith(".xml", true)

internal fun isSubtitleFile(name: String) = name.substringAfterLast('.', "").lowercase() in
    listOf("srt", "vtt", "ass", "ssa")

internal fun bluRayEntries(titles: List<Pair<BluRayFile, BluRayTitle>>, clips: List<BluRayFile>,
                           source: String = ""): List<LocalMedia.Entry> =
    titles.mapIndexed { index, (file, title) ->
        val label = if (index == 0) "蓝光主标题" else "蓝光标题 ${index + 1}"
        val seconds = title.durationUs / 1_000_000
        val angle = if (title.angleCount > 1) " · 角度 ${title.angle + 1}/${title.angleCount}" else ""
        LocalMedia.Entry(BluRayMedia.withAngle(file.uri, title.angle, file.name),
            "$label$angle · ${file.stem} · ${seconds / 60}分${seconds % 60}秒", source = source)
    } + clips.sortedByDescending { it.size }.map {
        LocalMedia.Entry(it.uri, "蓝光片段 · ${it.name}", source = source)
    }

private fun sidecarMatches(candidateStem: String, filename: String, stem: String): Boolean {
    fun prefixMatch(candidate: String, media: String): Boolean {
        if (candidate == media) return true
        if (!candidate.startsWith(media) || candidate.length <= media.length) return false
        val boundary = candidate[media.length]
        if (boundary.isLetterOrDigit()) return false
        val qualifier = candidate.substring(media.length).trimStart('.', '_', '-', ' ', '[', '(')
        return qualifier.isNotEmpty() && !qualifier[0].isDigit()
    }
    val normalized = candidateStem.lowercase()
    return prefixMatch(normalized, filename.lowercase()) || prefixMatch(normalized, stem.lowercase())
}

// 对齐原版同目录字幕命名边界，避免 Movie 2.srt 误匹配 Movie.mp4。
internal fun matchSidecarSubtitles(mediaName: String, candidates: List<LocalMedia.Entry>): List<Pair<String, LocalMedia.Entry>> {
    val filename = mediaName.replace('\\', '/').substringAfterLast('/')
    val dot = filename.lastIndexOf('.')
    val stem = if (dot <= 0) filename else filename.substring(0, dot)
    if (stem.isEmpty()) return emptyList()
    return candidates
        .filter { !it.folder && isSidecarFile(it.name) }
        .distinctBy { it.uri.toString() }
        .sortedWith(compareBy({ it.name.lowercase() }, { it.uri.toString() }))
        .mapNotNull { candidate ->
            val candidateName = candidate.name.replace('\\', '/').substringAfterLast('/')
            val ext = candidateName.substringAfterLast('.', "").lowercase()
            val cDot = candidateName.lastIndexOf('.')
            val cStem = if (cDot <= 0) candidateName else candidateName.substring(0, cDot)
            if (!sidecarMatches(cStem, filename, stem)) return@mapNotNull null
            val lower = cStem.lowercase()
            val label = listOf(filename, stem).firstNotNullOfOrNull { prefix ->
                val pLower = prefix.lowercase()
                when {
                    lower == pLower -> "外挂字幕 ($ext)"
                    lower.startsWith("$pLower.") || lower.startsWith("$pLower-") ||
                        lower.startsWith("${pLower}_") || lower.startsWith("$pLower ") ->
                        cStem.substring(prefix.length + 1).trim().takeIf { it.isNotEmpty() }?.let { "$it.$ext" }
                    else -> null
                }
            } ?: candidateName
            (if (ext == "xml") candidateName else label) to candidate
        }
}

internal class LocalMedia(private val activity: Activity) {
    class Entry(val uri: Uri, val name: String, val folder: Boolean = false, val source: String = "") {
        val key get() = if (source.isEmpty()) uri.toString() else "$source-$uri"
        val iso get() = !folder && BluRayIso.path(uri) == null && name.endsWith(".iso", true)
    }

    val prefs = PlaybackDatabase.get(activity).preferences("localMedia")
    private val resolver = activity.contentResolver

    fun pick(folder: Boolean) {
        val action = when {
            folder -> Intent.ACTION_OPEN_DOCUMENT_TREE
            Build.VERSION.SDK_INT >= 19 -> Intent.ACTION_OPEN_DOCUMENT
            else -> Intent.ACTION_GET_CONTENT
        }
        val intent = Intent(action).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (!folder) intent.addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        activity.startActivityForResult(intent, if (folder) 714 else 713)
    }

    fun storageRoot(): Entry {
        val root = android.os.Environment.getExternalStorageDirectory()
        return Entry(Uri.fromFile(root), "本机存储", true, "file")
    }

    fun storageRoots(): List<Entry> {
        if (Build.VERSION.SDK_INT < 19) return listOf(storageRoot())
        val roots = activity.getExternalFilesDirs(null).mapNotNull { directory ->
            var root = directory
            repeat(4) { root = root?.parentFile }
            root?.takeIf { it.isDirectory && it.canRead() }
        }.distinctBy { it.absolutePath }
        return roots.mapIndexed { index, root ->
            val title = if (index == 0) "本机存储" else "可移动存储 ${index}"
            Entry(Uri.fromFile(root), title, true, "file")
        }.ifEmpty { listOf(storageRoot()) }
    }

    fun read(uri: Uri, folder: Boolean, persist: Boolean): Entry {
        if (uri.scheme != "content") throw ServerError("请选择系统文件提供器中的视频或目录")
        val document = if (folder) {
            if (Build.VERSION.SDK_INT < 21) throw ServerError("系统目录授权需要 Android 5.0 或更高版本")
            DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        } else uri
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

    private fun remoteBluRay(entry: Entry): RemoteBluRay {
        if (entry.uri.scheme == "smb") {
            val client = smb(entry)
            return RemoteBluRay({ folder, accept -> credentials(folder); client.list(folder, accept) },
                DataSource.Factory { client.Source() })
        }
        val (base, auth) = credentials(entry)
        val client = WebDav(base, auth)
        return RemoteBluRay(client::list, HttpsOrigin(base).mediaDataSource(client.headers))
    }

    fun removeFolder(folder: Entry) {
        val id = folder.source
        if (id == "file") return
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

    fun readAsset(entry: Entry): ByteArray = when (entry.uri.scheme) {
        "smb" -> smb(entry).openSubtitleBytes(entry.uri)
        "file", "content" -> resolver.openInputStream(entry.uri)?.use(::readSubtitleBytes) ?: throw ServerError("文件不可读")
        else -> webDav(entry).openSubtitleBytes(entry.uri)
    }

    fun children(folder: Entry, incomplete: (() -> Unit)? = null): List<Entry> {
        val scraping = incomplete != null
        fun accept(name: String) = isVideoFile(name) || scraping && name.substringAfterLast('.').lowercase() in
            listOf("nfo", "jpg", "jpeg", "png", "webp")
        if (folder.uri.scheme == "file") {
            val directory = java.io.File(folder.uri.path.orEmpty())
            if (!directory.isDirectory) throw ServerError("无法打开本机目录")
            BluRayMedia.directory(directory)?.let { bdmv ->
                val entries = bluRayEntries(BluRayMedia.titles(bdmv), BluRayMedia.clips(bdmv))
                if (entries.isNotEmpty()) {
                    if (!scraping) return entries
                    val assets = directory.listFiles() ?: throw ServerError("目录不可读")
                    return entries + assets.filter {
                        it.isFile && it.canonicalFile.parentFile == directory.canonicalFile && accept(it.name) && !isVideoFile(it.name)
                    }.map { Entry(Uri.fromFile(it), it.name) }
                }
            }
            val files = directory.listFiles() ?: if (scraping) throw ServerError("目录不可读") else return emptyList()
            return files.mapNotNull { file ->
                if (file.name.startsWith('.')) return@mapNotNull null
                if (!file.canRead()) {
                    if (file.isDirectory || accept(file.name)) incomplete?.invoke()
                    return@mapNotNull null
                }
                val isFolder = file.isDirectory
                if (scraping && file.canonicalFile.parentFile != directory.canonicalFile) return@mapNotNull null
                if (!isFolder && !accept(file.name)) return@mapNotNull null
                Entry(Uri.fromFile(file), file.name, isFolder)
            }.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
        }
        if (folder.source.isNotEmpty() && folder.uri.lastPathSegment.equals("BDMV", true)) {
            val entries = remoteBluRay(folder).entries(folder)
            if (entries.isNotEmpty()) return entries
        }
        if (folder.uri.scheme == "smb") return smb(folder).list(folder, ::accept)
        if (folder.source.isNotEmpty()) return webDav(folder).list(folder, ::accept)
        if (Build.VERSION.SDK_INT < 21) throw ServerError("系统目录授权需要 Android 5.0 或更高版本")
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(folder.uri, DocumentsContract.getDocumentId(folder.uri))
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, OpenableColumns.DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE)
        val result = mutableListOf<Entry>()
        val cursor = resolver.query(uri, columns, null, null, null) ?: throw ServerError("无法打开目录，请重新授权")
        cursor.use {
            if (scraping && (it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    it.extras.containsKey(DocumentsContract.EXTRA_ERROR))) throw ServerError("目录尚未完整加载")
            while (it.moveToNext()) {
                val mime = it.getString(2).orEmpty()
                val directory = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val name = it.getString(1) ?: continue
                if (!directory && !mime.startsWith("video/") && !accept(name)) continue
                result.add(Entry(DocumentsContract.buildDocumentUriUsingTree(uri, it.getString(0)), name, directory))
            }
        }
        return result.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
    }

    private fun iso(entry: Entry): BluRayIso {
        val remote = when (entry.uri.scheme) {
            "file", "content" -> null
            "smb" -> smb(entry)::isoReader
            else -> webDav(entry)::isoReader
        }
        return BluRayIso(resolver, entry.uri, remote)
    }

    fun isoEntries(entry: Entry) = iso(entry).entries(entry.source)

    fun siblingSubtitles(video: Entry, folder: Entry?): List<Pair<String, () -> java.io.InputStream>> = try {
        fun parentUri(uri: Uri): Uri? {
            val text = uri.toString().trimEnd('/')
            val slash = text.lastIndexOf('/')
            return if (slash > uri.scheme.orEmpty().length + 3) Uri.parse(text.substring(0, slash + 1)) else null
        }
        when {
            BluRayIso.path(video.uri) != null || video.uri.lastPathSegment.orEmpty().endsWith(".mpls", true) -> emptyList()
            video.uri.scheme == "smb" -> {
                val dir = folder?.uri ?: parentUri(video.uri) ?: return emptyList()
                val client = smb(video)
                matchSidecarSubtitles(video.name, client.listSubtitles(dir, video.source))
                    .map { (label, sub) -> label to { client.openSubtitleBytes(sub.uri).inputStream() } }
            }
            video.uri.scheme == "file" -> {
                val parent = java.io.File(video.uri.path.orEmpty()).parentFile ?: return emptyList()
                val candidates = parent.listFiles().orEmpty().filter { it.isFile && isSidecarFile(it.name) }
                    .map { Entry(Uri.fromFile(it), it.name) }
                matchSidecarSubtitles(video.name, candidates).map { (label, sub) ->
                    label to { java.io.File(sub.uri.path.orEmpty()).inputStream() }
                }
            }
            video.source.isNotEmpty() -> {
                val dir = folder?.uri ?: parentUri(video.uri) ?: return emptyList()
                val client = webDav(video)
                matchSidecarSubtitles(video.name, client.listSubtitles(dir, video.source))
                    .map { (label, sub) -> label to { client.openSubtitleBytes(sub.uri).inputStream() } }
            }
            folder != null && Build.VERSION.SDK_INT >= 21 -> {
                val tree = DocumentsContract.buildChildDocumentsUriUsingTree(folder.uri, DocumentsContract.getDocumentId(folder.uri))
                val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, OpenableColumns.DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE)
                val candidates = mutableListOf<Entry>()
                resolver.query(tree, columns, null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val mime = cursor.getString(2).orEmpty()
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                        val name = cursor.getString(1) ?: continue
                        if (!isSidecarFile(name)) continue
                        candidates.add(Entry(DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0)), name))
                    }
                }
                matchSidecarSubtitles(video.name, candidates).map { (label, sub) ->
                    label to { resolver.openInputStream(sub.uri) ?: throw java.io.IOException("无法打开字幕") }
                }
            }
            else -> emptyList()
        }
    } catch (_: Exception) {
        emptyList()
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

    fun video(entry: Entry, position: Long, title: BluRayTitle?) = Video(entry.key, entry.name, "", false, false, position,
        emptyList(), "", "", null, null, null, 0L, false, chapters = title?.chapters.orEmpty())

    fun bluRayTitle(entry: Entry): BluRayTitle? {
        if (BluRayIso.path(entry.uri) != null) return iso(entry).title()
        val name = entry.uri.lastPathSegment.orEmpty()
        if (entry.uri.scheme != "file" && entry.source.isNotEmpty() &&
            (name.endsWith(".mpls", true) || name.endsWith(".m2ts", true))) return remoteBluRay(entry).title(entry)
        if (entry.uri.scheme != "file") return null
        val file = java.io.File(entry.uri.path.orEmpty())
        if (file.extension.equals("mpls", true)) {
            return BluRayMedia.reopen(file, BluRayMedia.angle(entry.uri))
                ?: throw ServerError("蓝光标题无法读取，请返回目录选择可用片段")
        }
        return BluRayMedia.standalone(file)
    }

    fun stream(entry: Entry, position: Long): Pair<Stream, SmbMedia?> {
        if (entry.uri.scheme == "file" && entry.uri.path?.let { !java.io.File(it).isFile } != false) {
            throw ServerError("本机视频文件不存在")
        }
        if (entry.uri.scheme == "smb") {
            return Stream(entry.uri.toString(), emptyMap(), false, entry.key, "", "", "SMB", position, null, null) to smb(entry)
        }
        val remote = if (entry.source.isEmpty() || entry.uri.scheme == "file") null else webDav(entry)
        return Stream(entry.uri.toString(), remote?.headers.orEmpty(), false, entry.key, "", "",
            if (remote == null) "Local" else "WebDAV", position, null, null) to null
    }
}
