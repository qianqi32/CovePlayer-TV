package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class CoveServices private constructor(config: JSONObject) {
    val tmdbToken = config.optString("tmdbToken").ifEmpty { null }
    val traktId = config.optString("traktId").ifEmpty { null }
    private val traktSecret = config.optString("traktSecret").ifEmpty { null }
    val dandanUrl = config.optString("dandanUrl")
    val dandanId = config.optString("dandanId")
    val dandanSecret = config.optString("dandanSecret")

    fun traktId(prefs: SharedPreferences) = prefs.getString("traktClientId", traktId)
    fun traktSecret(clientId: String) = traktSecret.takeIf { clientId == traktId }

    companion object {
        private var instance: CoveServices? = null

        @Synchronized fun get(context: Context): CoveServices {
            instance?.let { return it }
            val box = context.assets.open("cove-services.json").bufferedReader().use { JSONObject(it.readText()) }
            val key = SecretKeySpec(Base64.decode(ServiceKey.KEY, Base64.DEFAULT), "AES")
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(Base64.decode(box.getString("iv"), Base64.DEFAULT)))
            val bytes = cipher.doFinal(Base64.decode(box.getString("bundle"), Base64.DEFAULT))
            return CoveServices(JSONObject(String(bytes, Charsets.UTF_8))).also { instance = it }
        }
    }
}
