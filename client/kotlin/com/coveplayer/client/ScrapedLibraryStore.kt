package com.coveplayer.client

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.util.Xml
import com.coveplayer.client.LocalMedia.Entry
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.util.UUID

internal fun parseNfo(bytes: ByteArray): JSONObject {
    val xml = Xml.newPullParser()
    xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
    xml.setInput(bytes.inputStream(), null)
    val result = JSONObject()
    val people = JSONArray()
    var actor = false
    while (true) {
        when (xml.nextToken()) {
            XmlPullParser.END_DOCUMENT -> break
            XmlPullParser.DOCDECL -> error("不支持带 DTD 的 NFO")
            XmlPullParser.START_TAG -> {
                val tag = xml.name.lowercase()
                if (xml.depth == 2) actor = tag == "actor"
                if (actor && xml.depth == 3 && tag == "name" && people.length() < 20) {
                    people.put(xml.nextText().trim().take(120))
                }
                if (xml.depth != 2) continue
                val key = when (tag) {
                    "uniqueid" -> if (xml.getAttributeValue(null, "type") == "tmdb") "tmdb" else continue
                    "tmdbid" -> "tmdb"
                    "plot" -> "overview"
                    "title", "showtitle", "year", "season", "episode" -> tag
                    else -> continue
                }
                result.put(key, xml.nextText().trim().take(if (key == "overview") 8192 else 240))
            }
        }
    }
    require(result.length() > 0) { "未识别的 NFO" }
    if (people.length() > 0) result.put("people", people)
    return result
}

internal data class ScrapedFile(val root: String, val file: Entry, val folder: Entry, val data: JSONObject) {
    val episode get() = data.optInt("episode")
    val season get() = data.optInt("season")
    val title get() = data.optString("title").ifBlank { file.name }
    val work get() = if (data.optInt("tmdb") > 0) "${episode > 0}:tmdb:${data.getInt("tmdb")}"
        else "${episode > 0}:${title.lowercase()}:${data.optString("year")}"
    val label get() = if (episode > 0) "S${season}E$episode  ${data.optString("episodeName")}" else title
}

internal class ScrapedLibraryStore(context: Context) : SQLiteOpenHelper(context.applicationContext, "scraped.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE roots(id TEXT PRIMARY KEY, uri TEXT, source TEXT, name TEXT, status TEXT)")
        db.execSQL("""CREATE TABLE files(root TEXT, id TEXT, uri TEXT, name TEXT, source TEXT, folder TEXT,
            signature TEXT, payload TEXT, PRIMARY KEY(root,id))""")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun roots() = readableDatabase.rawQuery("SELECT uri,name,source,status FROM roots ORDER BY name", null).use { rows ->
        buildList {
            while (rows.moveToNext()) add(Entry(Uri.parse(rows.getString(0)), rows.getString(1), true, rows.getString(2)) to rows.getString(3))
        }
    }

    fun removeRoot(root: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("files", "root=?", arrayOf(root))
            db.delete("roots", "id=?", arrayOf(root))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun files(root: String) = readableDatabase.rawQuery(
        "SELECT uri,name,source,folder,payload FROM files WHERE root=? ORDER BY name", arrayOf(root)).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val entry = Entry(Uri.parse(rows.getString(0)), rows.getString(1), source = rows.getString(2))
                val folder = Entry(Uri.parse(rows.getString(3)), "", true, entry.source)
                add(ScrapedFile(root, entry, folder, JSONObject(rows.getString(4))))
            }
        }
    }

    fun correct(row: ScrapedFile, changes: JSONObject) {
        val data = JSONObject(row.data.toString())
        for (key in changes.keys()) data.put(key, changes.get(key))
        if (changes.has("tmdb")) data.remove("issue")
        if (changes.has("manual") && !changes.getBoolean("manual")) data.put("issue", "待重新识别")
        if (changes.has("tmdb") || changes.has("episode")) data.put("manual", true)
        writableDatabase.execSQL("UPDATE files SET payload=? WHERE root=? AND id=?", arrayOf(data.toString(), row.root, row.file.key))
    }
}

internal class LibraryScan(private val store: ScrapedLibraryStore, private val local: LocalMedia,
                           private val metadata: MetadataRepository, private val artwork: File, val root: Entry,
                           private val retryIds: Set<String>? = null) {
    @Volatile var paused = false
    @Volatile var cancelled = false
    @Volatile var progress = "正在打开目录…"
    private val visited = hashSetOf<String>()
    private val previous = hashMapOf<String, String>()
    private val works = mutableMapOf<List<Any>, JSONObject?>()
    private val seasons = mutableMapOf<Pair<Int, Int>, Map<Int, String>>()
    private var count = 0
    private var skipped = 0
    private var traversalErrors = 0
    private var fileErrors = 0
    private val errors get() = traversalErrors + fileErrors
    private val db get() = store.writableDatabase

    fun scan(): String {
        db.execSQL("INSERT OR REPLACE INTO roots VALUES(?,?,?,?,?)", arrayOf(root.key, root.uri.toString(), root.source, root.name, "待完成"))
        db.rawQuery("SELECT id,signature FROM files WHERE root=?", arrayOf(root.key)).use {
            while (it.moveToNext()) previous[it.getString(0)] = it.getString(1)
        }
        visit(root, 0, null, root.name, emptyMap())
        if (!cancelled && traversalErrors == 0 && retryIds == null) {
            db.beginTransaction()
            try {
                for (id in previous.keys) db.delete("files", "root=? AND id=?", arrayOf(root.key, id))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        val status = if (cancelled) "已取消" else if (retryIds != null) "已重试" else "已扫描"
        val summary = "$status $count 个文件 · 复用 $skipped · 异常 $errors" +
            if (traversalErrors > 0) " · 遍历不完整，已保留旧索引" else ""
        db.execSQL("UPDATE roots SET status=? WHERE id=?", arrayOf(summary, root.key))
        return summary
    }

    private fun stop(): Boolean {
        while (paused && !cancelled) Thread.sleep(120)
        return cancelled
    }

    private fun visit(folder: Entry, depth: Int, inherited: JSONObject?, parent: String, inheritedArt: Map<String, Entry>) {
        if (stop() || !visited.add(folder.key)) return
        if (depth > 48) { traversalErrors++; return }
        progress = "已扫描 $count · ${folder.name}"
        val entries = try { local.children(folder) { traversalErrors++ } } catch (_: Exception) { traversalErrors++; return }
        val assets = entries.filterNot { it.folder }.associateBy { it.name.lowercase() }
        val sharedArt = if ("tvshow.nfo" in assets || entries.any { it.folder && it.name.equals("BDMV", true) })
            assets.filterKeys { it.substringBeforeLast('.') in listOf("poster", "fanart", "logo", "folder", "movie") } else inheritedArt
        val show = assets["tvshow.nfo"]?.let {
            try { parseNfo(local.readAsset(it)) } catch (_: Exception) { fileErrors++; null }
        } ?: inherited
        val disc = entries.firstOrNull { it.name.startsWith("蓝光主标题 ·") }
            ?: entries.firstOrNull { it.name.startsWith("蓝光片段 ·") }
        val folderName = if (folder.name.equals("BDMV", true)) parent else folder.name
        for (file in entries) {
            if (stop()) return
            if (file.folder) {
                visit(file, depth + 1, show, folderName, sharedArt)
                continue
            }
            if (disc != null && file !== disc || disc == null && !isVideoFile(file.name)) continue
            if (retryIds != null && file.key !in retryIds) continue
            count++
            progress = "已扫描 $count · 复用 $skipped · 异常 $errors\n${file.name}"
            val parsed = if (disc != null) scrapeTitle("$folderName.iso") else
                scrapeEpisode(file.name, folderName, parent.takeIf { depth > 0 }, show?.optString("title").orEmpty())
            val stem = file.name.substringBeforeLast('.').lowercase()
            val nfo = assets["$stem.nfo"] ?: (assets["movie.nfo"] ?: inheritedArt["movie.nfo"])?.takeIf { parsed.episode == 0 }
            val data = JSONObject().put("title", parsed.title.ifBlank { show?.optString("title").orEmpty().ifBlank { folderName } })
                .put("year", parsed.year).put("season", parsed.season).put("episode", parsed.episode).put("quality", parsed.quality)
            val old = previous.remove(file.key)
            val saved = if (old == null) null else db.rawQuery("SELECT payload FROM files WHERE root=? AND id=?", arrayOf(root.key, file.key)).use {
                it.moveToFirst()
                JSONObject(it.getString(0))
            }
            if (saved?.optBoolean("ignored") == true) { skipped++; continue }
            var signature = ""
            try {
                val pictures = listOf("poster", "fanart", "logo").map { type ->
                    val names = listOf("$stem-$type", type) + if (type == "poster") listOf(stem, "folder") else emptyList()
                    names.firstNotNullOfOrNull { name -> listOf("jpg", "png", "webp", "jpeg").firstNotNullOfOrNull { assets["$name.$it"] ?: sharedArt["$name.$it"] } }
                }
                if (saved?.optBoolean("manual") == true) {
                    // 纠错锁定匹配结果，图片仍可从源目录恢复。
                    val before = artworkKeys.map { saved.optString(it) }
                    loadArtwork(saved, pictures, repair = true)
                    if (stop()) return
                    if (before != artworkKeys.map { saved.optString(it) }) {
                        db.execSQL("UPDATE files SET payload=? WHERE root=? AND id=?",
                            arrayOf(saved.toString(), root.key, file.key))
                    }
                    skipped++
                    continue
                }
                val bytes = nfo?.let { local.readAsset(it) }
                val stamps = (pictures + file).map { entry ->
                    if (entry?.uri?.scheme == "file") File(entry.uri.path!!).let { "${it.lastModified()}-${it.length()}" } else entry?.key
                }
                signature = "${bytes?.contentHashCode()}-$show-$stamps-${file.name}"
                if (parsed.episode > 0 && parsed != scrapeTitle(file.name)) {
                    signature += "-${parsed.title}-${parsed.season}-${parsed.episode}"
                }
                if (saved != null) {
                    if (old == signature && !saved.has("issue") &&
                        artworkKeys.none { key ->
                            val uri = Uri.parse(saved.optString(key))
                            uri.scheme == "file" && !File(uri.path!!).exists()
                        }) { skipped++; continue }
                }
                enrich(file, data, show, bytes?.let(::parseNfo), pictures)
            } catch (_: Exception) {
                fileErrors++
                if (saved != null && (saved.optBoolean("manual") || !saved.has("issue"))) continue
                data.put("issue", "附件或元数据异常")
            }
            if (stop()) return
            db.execSQL("INSERT OR REPLACE INTO files VALUES(?,?,?,?,?,?,?,?)", arrayOf(root.key, file.key,
                file.uri.toString(), file.name, file.source, folder.uri.toString(), signature, data.toString()))
        }
    }

    private val artworkKeys = listOf("poster", "background", "logo")

    private fun loadArtwork(data: JSONObject, pictures: List<Entry?>, repair: Boolean = false) {
        pictures.forEachIndexed { index, asset ->
            if (asset == null) return@forEachIndexed
            val key = artworkKeys[index]
            val current = Uri.parse(data.optString(key))
            if (repair && current.toString().isNotBlank() && (current.scheme != "file" || File(current.path.orEmpty()).exists())) {
                return@forEachIndexed
            }
            val uri = if (asset.uri.scheme == "file") asset.uri else {
                artwork.mkdirs()
                val dest = File(artwork, UUID.nameUUIDFromBytes(asset.key.toByteArray()).toString() + ".jpg")
                if (!dest.exists()) {
                    val temp = File.createTempFile("cover", null, artwork)
                    try { temp.writeBytes(local.readAsset(asset)); check(temp.renameTo(dest)) } finally { temp.delete() }
                }
                Uri.fromFile(dest)
            }
            data.put(key, uri.toString())
        }
    }

    private fun enrich(file: Entry, data: JSONObject, show: JSONObject?, nfo: JSONObject?, pictures: List<Entry?>) {
        val episode = nfo?.optInt("episode", data.getInt("episode")) ?: data.getInt("episode")
        if (episode > 0) {
            data.put("episode", episode).put("season", nfo?.optInt("season", data.getInt("season")) ?: data.getInt("season"))
            data.put("episodeName", nfo?.optString("title").orEmpty())
            val title = nfo?.optString("showtitle").orEmpty().ifBlank { show?.optString("title").orEmpty() }
            if (title.isNotBlank()) data.put("title", title)
        }
        val info = if (episode > 0) show else nfo
        for (key in listOf("title", "year", "tmdb", "overview", "people")) {
            if (info?.optString(key).orEmpty().isNotBlank()) data.put(key, info!!.get(key))
        }
        if (nfo != null) data.put("nfo", nfo)
        loadArtwork(data, pictures)
        val title = data.getString("title")
        if (listOf("poster", "overview", "people", "year").any { data.optString(it).isBlank() }) {
            val key = listOf(title, data.optString("year"), episode > 0, data.optInt("tmdb"))
            if (key !in works) works[key] = try {
                metadata.scrape(local.video(file, 0, null).copy(title = title, series = episode > 0,
                    year = data.optString("year"), tmdbId = data.optInt("tmdb")))
            } catch (_: Exception) { fileErrors++; null }
            val result = works[key]
            if (result != null) {
                for (field in result.keys()) if (data.optString(field).isBlank() || field == "title" && info == null)
                    data.put(field, result.get(field))
            } else if (info?.optString("title").isNullOrBlank() && nfo?.optString("showtitle").isNullOrBlank()) {
                data.put("issue", "未匹配或存在同名冲突")
            }
        }
        val id = data.optInt("tmdb")
        if (episode > 0 && id > 0 && data.optString("episodeName").isBlank() && !stop()) {
            val season = data.getInt("season")
            val names = seasons.getOrPut(id to season) {
                try { metadata.season(id, season) } catch (_: Exception) { fileErrors++; emptyMap() }
            }
            data.put("episodeName", names[episode])
        }
    }
}
