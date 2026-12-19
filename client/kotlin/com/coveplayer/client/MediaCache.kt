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
    File(context.cacheDir, "media-v1.db").absolutePath, null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE snapshots(owner TEXT, scope TEXT, category TEXT, resource TEXT,
            saved INTEGER, bytes INTEGER, media TEXT, payload TEXT, PRIMARY KEY(owner,scope,category,resource))""")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE snapshots")
        onCreate(db)
    }
}

internal class MediaCache(context: Context, private val server: Server) {
    private val owner = server.account.deviceId
    private val scope = with(server.account) { JSONArray(listOf(address, serverId, userId, jellyfin)).toString() }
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
            if (age in 0 until ttl) return cached.data
            if (request.allowStale && age in 0..MAX_AGE) {
                request.stale = true
                return cached.data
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
            if (latest != null && System.currentTimeMillis() - latest.saved in 0 until ttl) return latest.data
            pending.getOrPut(key) {
                val version = revision
                FutureTask { fetch().also { save(key, it, version) } }
            }
        }
        task.run()
        try {
            return task.get()
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } finally {
            synchronized(this) { if (task.isDone && pending[key] === task) pending.remove(key) }
        }
    }

    inner class Read(val allowStale: Boolean = false) {
        var stale = false

        fun folders(series: String? = null): List<Folder> {
            val key = SnapshotKey(owner, scope, "folders", JSONArray(listOf(series)).toString())
            return load(key, if (series == null) DAY else 30 * MINUTE, this) {
                MediaSnapshot(folders = server.folders(series))
            }.folders
        }

        fun details(id: String): Video = load(SnapshotKey(owner, scope, "detail", id), DAY, this) {
            MediaSnapshot(Page(listOf(server.details(id)), false))
        }.page.videos.single()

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
        for ((key, entry) in memory.snapshot()) {
            val page = entry.data.page
            val membershipChanged = key.group == category || key.group == "filtered"
            if (!membershipChanged && page.videos.none { it.id == item.id }) continue
            val remove = key.group == category && if (favorite) !item.favorite else item.positionMs == 0L
            val updated = page.videos.mapNotNull { video ->
                when {
                    video.id != item.id -> video
                    remove -> null
                    favorite -> video.copy(favorite = item.favorite)
                    else -> video.copy(played = item.played, positionMs = item.positionMs)
                }
            }
            val total = (page.total - (page.videos.size - updated.size)).coerceAtLeast(0)
            val saved = if (membershipChanged || !favorite && key.group == "detail") System.currentTimeMillis() - DAY else entry.saved
            memory.put(key, entry.copy(data = MediaSnapshot(Page(updated, page.hasMore, total)), saved = saved))
        }
        val pattern = JSONObject.quote(item.id).replace("!", "!!").replace("%", "!%").replace("_", "!_")
        disk { it.delete("snapshots", "owner=? AND (category IN (?, 'filtered') OR media LIKE ? ESCAPE '!')",
            arrayOf(owner, category, "%$pattern%")) }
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
