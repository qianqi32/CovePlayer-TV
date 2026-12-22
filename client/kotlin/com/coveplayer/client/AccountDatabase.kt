package com.coveplayer.client

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject

/** 单独存储账号身份，凭据字段仍沿用 Accounts 的 AndroidKeyStore 加密格式。 */
internal class AccountDatabase private constructor(private val app: Context) : SQLiteOpenHelper(app, "accounts-v1.db", null, 1) {
    companion object {
        private var instance: AccountDatabase? = null
        @Synchronized fun get(context: Context): AccountDatabase = instance ?: AccountDatabase(context.applicationContext).also { instance = it }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE accounts(id TEXT PRIMARY KEY NOT NULL, address TEXT NOT NULL, user_id TEXT NOT NULL,
            server_id TEXT NOT NULL, jellyfin INTEGER NOT NULL, label TEXT NOT NULL, payload TEXT NOT NULL)""")
        db.execSQL("CREATE INDEX accounts_identity ON accounts(server_id,user_id,address)")
        db.execSQL("CREATE TABLE account_meta(name TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    private fun meta(db: SQLiteDatabase, key: String): String? = db.rawQuery("SELECT value FROM account_meta WHERE name=?", arrayOf(key)).use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
    private fun setMeta(db: SQLiteDatabase, key: String, value: String) {
        db.replaceOrThrow("account_meta", null, ContentValues().apply { put("name", key); put("value", value) })
    }
    private fun put(db: SQLiteDatabase, id: String, entry: JSONObject) {
        db.replaceOrThrow("accounts", null, ContentValues().apply {
            put("id", id); put("address", entry.getString("address")); put("user_id", entry.getString("user"))
            put("server_id", entry.optString("serverId")); put("jellyfin", if (entry.getBoolean("jellyfin")) 1 else 0)
            put("label", entry.optString("label").ifBlank { entry.getString("name") }); put("payload", entry.toString())
        })
    }
    private fun ready(): SQLiteDatabase {
        val db = writableDatabase
        if (meta(db, "legacy_migrated") == "1") return db
        db.beginTransaction()
        try {
            val legacy = app.getSharedPreferences("accounts", Context.MODE_PRIVATE)
            val ids = mutableSetOf<String>()
            for ((id, raw) in legacy.all) {
                if (id == "active") continue
                put(db, id, JSONObject(raw as String))
                ids.add(id)
            }
            legacy.getString("active", null)?.takeIf { it in ids }?.let { setMeta(db, "active", it) }
            setMeta(db, "legacy_migrated", "1")
            db.setTransactionSuccessful()
            return db
        } finally { db.endTransaction() }
    }

    @Synchronized fun current(): String? = meta(ready(), "active")
    @Synchronized fun exists(id: String): Boolean = ready().rawQuery("SELECT 1 FROM accounts WHERE id=?", arrayOf(id)).use { it.moveToFirst() }
    @Synchronized fun get(id: String): JSONObject? = ready().rawQuery("SELECT payload FROM accounts WHERE id=?", arrayOf(id)).use { cursor ->
        if (cursor.moveToFirst()) JSONObject(cursor.getString(0)) else null
    }
    @Synchronized fun all(): Map<String, JSONObject> = buildMap {
        ready().rawQuery("SELECT id,payload FROM accounts ORDER BY label COLLATE NOCASE,id", null).use { cursor ->
            while (cursor.moveToNext()) put(cursor.getString(0), JSONObject(cursor.getString(1)))
        }
    }
    @Synchronized fun save(id: String, entry: JSONObject, remove: List<String> = emptyList(), activate: Boolean = false) {
        val db = ready()
        db.beginTransaction()
        try {
            remove.forEach { db.delete("accounts", "id=?", arrayOf(it)) }
            put(db, id, entry)
            if (activate) setMeta(db, "active", id)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    @Synchronized fun remove(id: String) {
        val db = ready()
        db.beginTransaction()
        try {
            db.delete("accounts", "id=?", arrayOf(id))
            if (meta(db, "active") == id) db.delete("account_meta", "name=?", arrayOf("active"))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val legacy = app.getSharedPreferences("accounts", Context.MODE_PRIVATE)
        val edit = legacy.edit().remove(id)
        if (legacy.getString("active", null) == id) edit.remove("active")
        edit.apply()
    }
}
