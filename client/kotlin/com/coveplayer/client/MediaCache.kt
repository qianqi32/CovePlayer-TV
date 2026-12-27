package com.coveplayer.client

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import android.util.LruCache
import com.coveplayer.core.Folder
import com.coveplayer.core.Page
import com.coveplayer.core.Query
import com.coveplayer.core.Server
import com.coveplayer.core.Video
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

private const val MINUTE = 60000L
private const val DAY = 1440 * MINUTE
private const val MAX_AGE = 7 * DAY
private const val MAX_ENTRY = 512 * 1024

private data class SnapshotKey(val owner: String, val scope: String, val group: String, val resource: String)
private data class Entry(val data: MediaSnapshot, val saved: Long, val bytes: Int)

private class SnapshotDatabase(context: Context) : SQLiteOpenHelper(context,
    File(context.cacheDir, "media-v1.db").absolutePath, null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE snapshots(owner TEXT, scope TEXT, category TEXT, resource TEXT,
            saved INTEGER, bytes INTEGER, media TEXT, payload TEXT, PRIMARY KEY(owner,scope,category,resource))""")
        createIndexes(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createIndexes(db)
    }
    private fun createIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS snapshots_owner_category ON snapshots(owner,category)")
        db.execSQL("CREATE INDEX IF NOT EXISTS snapshots_saved ON snapshots(saved)")
    }
}

internal class MediaCache(private val context: Context, private val server: Server) {
    private val owner = server.account.deviceId
    private val scope = PlaybackDatabase.scope(server.account)
    private val playback = PlaybackDatabase.get(context)
    private val lowMemory = context.reducedMemory()
    private val diskLimit = (if (lowMemory) 8 else 32) * 1024 * 1024
    private val memory = object : LruCache<SnapshotKey, Entry>(if (lowMemory) 1024 * 1024 else 4 * 1024 * 1024) {
        override fun sizeOf(key: SnapshotKey, value: Entry) = value.bytes + 1024
    }
    private val pending = mutableMapOf<SnapshotKey, FutureTask<MediaSnapshot>>()
    @Volatile var revision = 0L
        private set
    @Volatile var clearGeneration = 0L
        private set
    private val accountGeneration: Long
    @Volatile private var closed = false

    companion object {
        private var database: SnapshotDatabase? = null
        private val removed = mutableMapOf<String, Long>()

        @Synchronized private fun <T> disk(action: (SQLiteDatabase) -> T): T? = try {
            action(checkNotNull(database).writableDatabase)
        } catch (error: SQLiteException) {
            Log.w("MediaCache", "媒体缓存暂不可用：${error.javaClass.simpleName}")
            null
        }

        @Synchronized fun removeAccount(context: Context, id: String) {
            if (database == null) database = SnapshotDatabase(context.applicationContext)
            removed[id] = (removed[id] ?: 0L) + 1
            disk { it.delete("snapshots", "owner=?", arrayOf(id)) }
        }
    }

    init {
        synchronized(Companion) {
            accountGeneration = removed[owner] ?: 0L
            if (database == null) database = SnapshotDatabase(context.applicationContext)
        }
    }

    private fun read(key: SnapshotKey): Entry? {
        memory.get(key)?.let { return it }
        val version = revision
        val entry = disk { db ->
            db.rawQuery("SELECT payload,saved,bytes FROM snapshots WHERE owner=? AND scope=? AND category=? AND resource=?",
                arrayOf(owner, scope, key.group, key.resource)).use { cursor ->
                if (!cursor.moveToFirst()) return@disk null
                try {
                    Entry(MediaSnapshot.decode(cursor.getString(0)), cursor.getLong(1), cursor.getInt(2))
                } catch (_: JSONException) {
                    Log.w("MediaCache", "媒体快照损坏，将从服务器重新读取")
                    null
                }
            }
        } ?: return null
        synchronized(this) {
            if (revision != version || closed) return null
            return memory.get(key) ?: entry.also { memory.put(key, it) }
        }
    }

    private fun save(key: SnapshotKey, data: MediaSnapshot, version: Long) {
        val payload = data.encode()
        val bytes = payload.toByteArray().size
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (revision != version || closed) return
            memory.put(key, Entry(data, now, bytes))
            disk { db ->
                if (closed || accountGeneration != (removed[owner] ?: 0L)) return@disk
                if (bytes > MAX_ENTRY) {
                    db.delete("snapshots", "owner=? AND scope=? AND category=? AND resource=?",
                        arrayOf(owner, scope, key.group, key.resource))
                    return@disk
                }
                val values = ContentValues().apply {
                    put("owner", owner)
                    put("scope", scope)
                    put("category", key.group)
                    put("resource", key.resource)
                    put("saved", now)
                    put("bytes", bytes)
                    put("media", JSONArray(data.page.videos.map { it.id }).toString())
                    put("payload", payload)
                }
                db.beginTransaction()
                try {
                    db.replaceOrThrow("snapshots", null, values)
                    db.delete("snapshots", "saved < ? OR saved > ?", arrayOf((now - MAX_AGE).toString(), now.toString()))
                    val excess = db.rawQuery("SELECT SUM(bytes) FROM snapshots", null).use { rows ->
                        rows.moveToFirst()
                        rows.getLong(0) - diskLimit
                    }
                    if (excess > 0) {
                        var freed = 0L
                        val oldest = mutableListOf<Long>()
                        db.rawQuery("SELECT rowid,bytes FROM snapshots ORDER BY saved,rowid", null).use { rows ->
                            while (freed < excess && rows.moveToNext()) {
                                oldest.add(rows.getLong(0))
                                freed += rows.getLong(1)
                            }
                        }
                        db.delete("snapshots", "rowid IN (${oldest.joinToString()})", null)
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        }
    }

    private fun load(key: SnapshotKey, ttl: Long, request: Read, deferMiss: Boolean = false,
                     fetch: () -> MediaSnapshot): MediaSnapshot {
        val cached = read(key)
        if (cached != null) {
            val age = System.currentTimeMillis() - cached.saved
            if (age in 0 until ttl) return localProgress(key, cached.data, cached.saved)
            if (request.allowStale && age in 0..MAX_AGE) {
                request.stale = true
                return localProgress(key, cached.data, cached.saved)
            }
        }
        if (deferMiss && request.allowStale) {
            request.stale = true
            return MediaSnapshot()
        }
        // 多处同时打开同一栏目时，共用一次下载。网络请求期间不持有缓存锁。
        val task = synchronized(this) {
            if (closed) throw java.util.concurrent.CancellationException()
            val latest = memory.get(key)
            if (latest != null && System.currentTimeMillis() - latest.saved in 0 until ttl) return localProgress(key, latest.data, latest.saved)
            pending.getOrPut(key) {
                val version = revision
                FutureTask { fetch().also { save(key, it, version) } }
            }
        }
        task.run()
        try {
            return localProgress(key, task.get(), System.currentTimeMillis())
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } finally {
            synchronized(this) { if (task.isDone && pending[key] === task) pending.remove(key) }
        }
    }

    private fun isResume(key: SnapshotKey): Boolean = key.group == "progress" &&
        runCatching { JSONArray(key.resource).optBoolean(6) }.getOrDefault(false)

    private fun localProgress(key: SnapshotKey, data: MediaSnapshot, saved: Long): MediaSnapshot {
        if (data.page.videos.isEmpty()) return data
        val records = try { playback.progress(server.account, data.page.videos.map { it.id }) }
        catch (error: SQLiteException) {
            Log.w("MediaCache", "本机进度暂不可读：${error.javaClass.simpleName}")
            return data
        }
        val now = System.currentTimeMillis()
        val page = data.page
        val resume = isResume(key)
        val videos = page.videos.mapNotNull { video ->
            val record = records[video.id]?.takeIf { it.updated > saved || !it.reported && now - it.updated in 0..MAX_AGE }
                ?: return@mapNotNull video
            if (resume && record.position == 0L) null else video.copy(positionMs = record.position, played = record.played)
        }
        return data.copy(page = page.copy(videos = videos, total = (page.total - page.videos.size + videos.size).coerceAtLeast(0)))
    }

    inner class Read(val allowStale: Boolean = false) {
        var stale = false

        fun folders(series: String? = null): List<Folder> {
            val key = SnapshotKey(owner, scope, "folders", JSONArray(listOf(series)).toString())
            val cached = load(key, if (series == null) DAY else 30 * MINUTE, this) {
                MediaSnapshot(folders = server.folders(series))
            }.folders
            if (series == null && cached.isNotEmpty() && cached.all { it.image == null }) {
                stale = true
                if (!allowStale) {
                    val fresh = server.folders(null)
                    save(key, MediaSnapshot(folders = fresh), revision)
                    return fresh
                }
            }
            return cached
        }

        fun details(id: String): Video {
            var fetched = false
            val item = load(SnapshotKey(owner, scope, "detail", id), DAY, this) {
                val details = server.details(id)
                fetched = true
                MediaSnapshot(Page(listOf(details), false))
            }.page.videos.single()
            return MetadataRepository(context, server.account).enrich(item, cachedOnly = stale || !fetched && allowStale)
        }

        fun browse(query: Query, limit: Int = 30, deferMiss: Boolean = false): Page {
            val (group, ttl) = when {
                query.resume || query.nextUp -> "progress" to MINUTE
                query.favorites || query.filter == "IsFavorite" -> "favorites" to 5 * MINUTE
                query.filter != null || query.sort == "DatePlayed" -> "filtered" to 5 * MINUTE
                query.seriesId != null -> "episodes" to 30 * MINUTE
                query.home || limit == 16 -> "home" to 10 * MINUTE
                else -> "page" to 15 * MINUTE
            }
            val resource = with(query) {
                JSONArray(listOf(search, favorites, seriesId, offset, folder, season, resume, type, sort,
                    descending, filter, home, startItem, similar, genre, year, person, airDate, nextUp, playlist, limit)).toString()
            }
            return load(SnapshotKey(owner, scope, group, resource), ttl, this, deferMiss) {
                MediaSnapshot(server.browse(query, limit))
            }.page
        }
    }

    @Synchronized fun changed(item: Video, favorite: Boolean = false) {
        revision++
        pending.clear()
        val category = if (favorite) "favorites" else "progress"
        fun update(key: SnapshotKey, entry: Entry): Entry? {
            val page = entry.data.page
            val membershipChanged = key.group == category || key.group == "filtered"
            val contains = page.videos.any { it.id == item.id }
            if (!membershipChanged && !contains) return null
            val resume = isResume(key)
            val remove = if (favorite) key.group == category && !item.favorite else resume && item.positionMs == 0L
            var updated = page.videos.mapNotNull { video ->
                when {
                    video.id != item.id -> video
                    remove -> null
                    favorite -> video.copy(favorite = item.favorite)
                    else -> video.copy(played = item.played, positionMs = item.positionMs)
                }
            }
            var total = (page.total - (page.videos.size - updated.size)).coerceAtLeast(0)
            // 首屏继续观看应包含新开始的影片，即使服务器暂时离线。
            if (!favorite && resume && !contains && item.positionMs > 0 && !item.series) {
                val query = runCatching { JSONArray(key.resource) }.getOrNull()
                if (query != null && query.optInt(3) == 0 && query.isNull(0) && query.isNull(2) && query.isNull(4) && query.isNull(5)) {
                    val limit = query.optInt(query.length() - 1, 30).coerceAtLeast(1)
                    updated = (listOf(item) + updated).take(limit)
                    total++
                }
            }
            val saved = if (membershipChanged || !favorite && key.group == "detail") System.currentTimeMillis() - DAY else entry.saved
            val data = entry.data.copy(page = Page(updated, page.hasMore || total > updated.size, total))
            return Entry(data, minOf(saved, entry.saved), data.encode().toByteArray().size)
        }
        for ((key, entry) in memory.snapshot()) update(key, entry)?.let { memory.put(key, it) }
        val pattern = JSONObject.quote(item.id).replace("!", "!!").replace("%", "!%").replace("_", "!_")
        disk { db ->
            // 保留可离线读取的快照，只修改受影响的行，并让成员变化的列表尽快重新校验。
            val affectedRows = mutableListOf<Long>()
            db.rawQuery("SELECT rowid FROM snapshots WHERE owner=? AND scope=? AND (category IN (?, 'filtered') OR media LIKE ? ESCAPE '!')",
                arrayOf(owner, scope, category, "%$pattern%")).use { rows ->
                while (rows.moveToNext()) affectedRows.add(rows.getLong(0))
            }
            db.beginTransaction()
            try {
                for (id in affectedRows) {
                    val entry = db.rawQuery("SELECT category,resource,payload,saved,bytes FROM snapshots WHERE rowid=?", arrayOf(id.toString())).use { row ->
                        if (!row.moveToFirst()) return@use null
                        val key = SnapshotKey(owner, scope, row.getString(0), row.getString(1))
                        val old = try { Entry(MediaSnapshot.decode(row.getString(2)), row.getLong(3), row.getInt(4)) }
                        catch (_: JSONException) { return@use null }
                        update(key, old)?.takeIf { it.bytes <= MAX_ENTRY }
                    } ?: continue
                    val values = ContentValues().apply {
                        put("saved", entry.saved); put("bytes", entry.bytes); put("payload", entry.data.encode())
                        put("media", JSONArray(entry.data.page.videos.map { it.id }).toString())
                    }
                    db.update("snapshots", values, "rowid=?", arrayOf(id.toString()))
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    @Synchronized fun clearAll() {
        revision++
        pending.clear()
        memory.evictAll()
        clearGeneration++
        checkNotNull(disk { db ->
            db.delete("snapshots", null, null)
            db.execSQL("VACUUM")
        })
    }

    @Synchronized fun clear() {
        revision++
        pending.clear()
        memory.evictAll()
        clearGeneration++
        if (disk { it.delete("snapshots", "owner=?", arrayOf(owner)) } == null) {
            throw com.coveplayer.core.ServerError("无法清除磁盘媒体缓存")
        }
    }

    fun close() {
        closed = true
        memory.evictAll()
    }
}
