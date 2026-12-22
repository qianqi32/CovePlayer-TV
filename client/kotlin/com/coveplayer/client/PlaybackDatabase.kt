package com.coveplayer.client

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.coveplayer.core.Account
import com.coveplayer.core.Video
import java.lang.ref.WeakReference
import org.json.JSONArray

/** 独立保存播放偏好、队列、本地媒体状态及服务器播放进度。 */
internal class PlaybackDatabase private constructor(private val app: Context) : SQLiteOpenHelper(app, "playback-state-v1.db", null, 1) {
    companion object {
        private var instance: PlaybackDatabase? = null
        @Synchronized fun get(context: Context): PlaybackDatabase = instance ?: PlaybackDatabase(context.applicationContext).also { instance = it }
        fun scope(account: Account) = JSONArray(listOf(account.address, account.serverId, account.userId, account.jellyfin)).toString()
    }

    private val opened = mutableMapOf<String, WeakReference<DatabasePreferences>>()
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE migrated(namespace TEXT PRIMARY KEY NOT NULL)")
        db.execSQL("CREATE TABLE preferences(namespace TEXT NOT NULL, name TEXT NOT NULL, type TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY(namespace,name))")
        db.execSQL("""CREATE TABLE progress(owner TEXT NOT NULL, scope TEXT NOT NULL, media TEXT NOT NULL,
            source TEXT NOT NULL, position INTEGER NOT NULL, duration INTEGER NOT NULL, played INTEGER NOT NULL,
            paused INTEGER NOT NULL, reported INTEGER NOT NULL, updated INTEGER NOT NULL,
            PRIMARY KEY(owner,scope,media))""")
        db.execSQL("CREATE INDEX progress_updated ON progress(owner,updated)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized fun preferences(namespace: String): SharedPreferences {
        opened[namespace]?.get()?.let { return it }
        opened.entries.removeAll { it.value.get() == null }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val migrated = db.rawQuery("SELECT 1 FROM migrated WHERE namespace=?", arrayOf(namespace)).use { it.moveToFirst() }
            if (!migrated) {
                val legacy = app.getSharedPreferences(namespace, Context.MODE_PRIVATE)
                legacy.all.forEach { (key, value) -> if (value != null) put(db, namespace, key, value) }
                db.insertOrThrow("migrated", null, ContentValues().apply { put("namespace", namespace) })
            }
            val values = linkedMapOf<String, Any>()
            db.rawQuery("SELECT name,type,value FROM preferences WHERE namespace=?", arrayOf(namespace)).use { cursor ->
                while (cursor.moveToNext()) values[cursor.getString(0)] = decode(cursor.getString(1), cursor.getString(2))
            }
            db.setTransactionSuccessful()
            return DatabasePreferences(this, namespace, values).also { opened[namespace] = WeakReference(it) }
        } finally { db.endTransaction() }
    }

    /** 启动时扫描旧 SharedPreferences 文件，确保未访问过的账号设置也完成迁移。 */
    @Synchronized fun migrateLegacyNamespaces() {
        val directory = java.io.File(app.applicationInfo.dataDir, "shared_prefs")
        directory.listFiles().orEmpty()
            .map { it.name.removeSuffix(".xml") }
            .filter { it == "playback" || it == "localMedia" || it.startsWith("tracks-") }
            .forEach { preferences(it) }
    }

    private fun decode(type: String, value: String): Any = when (type) {
        "string" -> value
        "boolean" -> value == "1"
        "int" -> value.toInt()
        "long" -> value.toLong()
        "float" -> value.toFloat()
        "set" -> JSONArray(value).let { array -> (0 until array.length()).map { array.getString(it) }.toSet() }
        else -> throw SQLiteException("未知播放状态类型")
    }

    private fun put(db: SQLiteDatabase, namespace: String, key: String, value: Any) {
        val (type, encoded) = when (value) {
            is String -> "string" to value
            is Boolean -> "boolean" to if (value) "1" else "0"
            is Int -> "int" to value.toString()
            is Long -> "long" to value.toString()
            is Float -> "float" to value.toString()
            is Set<*> -> "set" to JSONArray(value.map { it as String }).toString()
            else -> throw SQLiteException("不支持的播放状态类型")
        }
        db.replaceOrThrow("preferences", null, ContentValues().apply {
            put("namespace", namespace); put("name", key); put("type", type); put("value", encoded)
        })
    }

    @Synchronized private fun write(namespace: String, clear: Boolean, changes: Map<String, Any?>): Boolean {
        try {
            if (namespace.startsWith("tracks-") && !(clear && changes.isEmpty()) &&
                !AccountDatabase.get(app).exists(namespace.removePrefix("tracks-"))) return false
            val db = writableDatabase
            db.beginTransaction()
            try {
                if (clear) db.delete("preferences", "namespace=?", arrayOf(namespace))
                changes.forEach { (key, value) ->
                    if (value == null) db.delete("preferences", "namespace=? AND name=?", arrayOf(namespace, key))
                    else put(db, namespace, key, value)
                }
                db.setTransactionSuccessful()
                return true
            } finally { db.endTransaction() }
        } catch (error: SQLiteException) {
            Log.w("PlaybackDatabase", "播放状态保存失败：${error.javaClass.simpleName}")
            return false
        }
    }

    data class Progress(val position: Long, val duration: Long, val played: Boolean, val reported: Boolean, val updated: Long)

    @Synchronized fun record(account: Account, item: Video, source: String, position: Long, duration: Long,
                             completed: Boolean, paused: Boolean): Long? {
        if (!AccountDatabase.get(app).exists(account.deviceId)) return null
        val now = System.currentTimeMillis()
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.replaceOrThrow("progress", null, ContentValues().apply {
                put("owner", account.deviceId); put("scope", scope(account)); put("media", item.id); put("source", source)
                put("position", if (completed) 0L else position.coerceAtLeast(0)); put("duration", duration.coerceAtLeast(0))
                put("played", if (completed || item.played) 1 else 0); put("paused", if (paused) 1 else 0)
                put("reported", 0); put("updated", now)
            })
            // 低配设备仅保留最近 500 条服务器播放状态，现代版保留 3000 条。
            val limit = if (app.reducedMemory()) 500 else 3000
            db.execSQL("DELETE FROM progress WHERE rowid IN (SELECT rowid FROM progress WHERE owner=? ORDER BY updated DESC,rowid DESC LIMIT -1 OFFSET ?)",
                arrayOf<Any>(account.deviceId, limit))
            db.setTransactionSuccessful()
            return now
        } finally { db.endTransaction() }
    }

    @Synchronized fun reported(account: Account, id: String, updated: Long) {
        writableDatabase.update("progress", ContentValues().apply { put("reported", 1) },
            "owner=? AND scope=? AND media=? AND updated=?", arrayOf(account.deviceId, scope(account), id, updated.toString()))
    }

    @Synchronized fun progress(account: Account, ids: List<String>): Map<String, Progress> {
        if (ids.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, Progress>()
        for (batch in ids.distinct().chunked(100)) {
            val placeholders = batch.joinToString(",") { "?" }
            readableDatabase.rawQuery("SELECT media,position,duration,played,reported,updated FROM progress WHERE owner=? AND scope=? AND media IN ($placeholders)",
                (listOf(account.deviceId, scope(account)) + batch).toTypedArray()).use { cursor ->
                while (cursor.moveToNext()) result[cursor.getString(0)] = Progress(cursor.getLong(1), cursor.getLong(2),
                    cursor.getInt(3) != 0, cursor.getInt(4) != 0, cursor.getLong(5))
            }
        }
        return result
    }

    fun removeAccount(id: String) {
        val queue = preferences("playback").edit().remove("queue-$id")
        val profile = preferences("tracks-$id").edit().clear()
        if (!queue.commit() || !profile.commit()) throw com.coveplayer.core.ServerError("清除账号播放状态失败")
        synchronized(this) { writableDatabase.delete("progress", "owner=?", arrayOf(id)) }
        // 已显式移除的账号不能再由旧版本的数据恢复。
        app.getSharedPreferences("playback", Context.MODE_PRIVATE).edit().remove("queue-$id").apply()
        app.getSharedPreferences("tracks-$id", Context.MODE_PRIVATE).edit().clear().apply()
    }

    /** 保留现有播放器/备份对 SharedPreferences 的类型约定，实际数据由 SQLite 事务保存。 */
    private class DatabasePreferences(private val store: PlaybackDatabase, private val namespace: String,
                                      private val values: MutableMap<String, Any>) : SharedPreferences {
        private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
        @Synchronized override fun getAll(): MutableMap<String, *> = values.mapValues { (_, value) ->
            if (value is Set<*>) value.toSet() else value
        }.toMutableMap()
        @Synchronized override fun getString(key: String, defValue: String?): String? = values[key]?.let { it as String } ?: defValue
        @Synchronized override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (values[key] as? Set<String>)?.toMutableSet() ?: defValues?.toMutableSet()
        }
        @Synchronized override fun getInt(key: String, defValue: Int) = values[key]?.let { it as Int } ?: defValue
        @Synchronized override fun getLong(key: String, defValue: Long) = values[key]?.let { it as Long } ?: defValue
        @Synchronized override fun getFloat(key: String, defValue: Float) = values[key]?.let { it as Float } ?: defValue
        @Synchronized override fun getBoolean(key: String, defValue: Boolean) = values[key]?.let { it as Boolean } ?: defValue
        @Synchronized override fun contains(key: String) = values.containsKey(key)
        @Synchronized override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) { listeners.add(listener) }
        @Synchronized override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) { listeners.remove(listener) }
        override fun edit(): SharedPreferences.Editor = Editor()

        private inner class Editor : SharedPreferences.Editor {
            private val changes = linkedMapOf<String, Any?>()
            private var clear = false
            override fun putString(key: String, value: String?) = apply { changes[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { changes[key] = values?.toSet() }
            override fun putInt(key: String, value: Int) = apply { changes[key] = value }
            override fun putLong(key: String, value: Long) = apply { changes[key] = value }
            override fun putFloat(key: String, value: Float) = apply { changes[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { changes[key] = value }
            override fun remove(key: String) = apply { changes[key] = null }
            override fun clear() = apply { clear = true }
            override fun commit(): Boolean {
                val changed: Set<String>
                val observers: List<SharedPreferences.OnSharedPreferenceChangeListener>
                synchronized(this@DatabasePreferences) {
                    changed = buildSet {
                        if (clear) addAll(values.keys)
                        for ((name, value) in changes) if (values[name] != value) add(name)
                    }
                    if (!store.write(namespace, clear, changes)) return false
                    if (clear) values.clear()
                    for ((name, value) in changes) if (value == null) values.remove(name) else values[name] = value
                    observers = listeners.toList()
                }
                if (observers.isNotEmpty() && changed.isNotEmpty()) {
                    val notify = Runnable { for (key in changed) observers.forEach { it.onSharedPreferenceChanged(this@DatabasePreferences, key) } }
                    if (Looper.myLooper() == Looper.getMainLooper()) notify.run() else Handler(Looper.getMainLooper()).post(notify)
                }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
