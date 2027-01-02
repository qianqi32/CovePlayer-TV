package com.coveplayer.client

import android.content.Context
import android.util.Base64
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** 局域网同步的设备密钥存储，密钥只保存在 TV 私有 SharedPreferences。 */
internal class LanSyncStore(context: Context) {
    private val prefs = context.getSharedPreferences("cove-lan-sync", Context.MODE_PRIVATE)
    private val random = SecureRandom()
    private val revoked = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    data class Pairing(val id: String, val key: ByteArray, val expiresAt: Long)

    fun createPairing(): Pairing {
        val id = encode(randomBytes(12))
        val key = randomBytes(32)
        val expires = System.currentTimeMillis() + 60_000L
        prefs.edit().putString("pair:$id", encode(key)).putLong("pair-exp:$id", expires).apply()
        return Pairing(id, key, expires)
    }

    fun consumePairing(id: String, key: ByteArray): Boolean {
        val stored = prefs.getString("pair:$id", null) ?: return false
        if (prefs.getLong("pair-exp:$id", 0L) < System.currentTimeMillis()) return false
        if (!java.security.MessageDigest.isEqual(decode(stored), key)) return false
        prefs.edit().remove("pair:$id").remove("pair-exp:$id").apply()
        return true
    }

    fun saveDevice(id: String, key: ByteArray, name: String) {
        prefs.edit().putString("device:$id", encode(key)).putString("name:$id", name.take(120)).apply()
    }

    fun keyFor(id: String): ByteArray? = if (revoked.contains(id)) null else prefs.getString("device:$id", null)?.let(::decode)

    fun revoke(id: String) { revoked.add(id); prefs.edit().remove("device:$id").remove("name:$id").apply() }

    private fun randomBytes(size: Int) = ByteArray(size).also(random::nextBytes)
    private fun encode(value: ByteArray) = Base64.encodeToString(value, Base64.NO_WRAP)
    private fun decode(value: String) = Base64.decode(value, Base64.NO_WRAP)
}
