package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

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

        @Synchronized fun get(context: Context): CoveServices = instance ?: context.assets.open("cove-services.json")
            .bufferedReader().use { CoveServices(JSONObject(it.readText())) }.also { instance = it }
    }
}
