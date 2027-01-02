package com.coveplayer.core

import java.io.IOException
import org.json.JSONObject

internal class RecentSources(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val entries = linkedMapOf<Triple<String, String, String>, Pair<Long, String>>()
    private fun key(a: Account, id: String) = Triple(a.deviceId, a.address, id)

    @Synchronized fun clear() = entries.clear()
    @Synchronized fun remove(a: Account, id: String) { entries.remove(key(a, id)) }

    @Synchronized fun save(a: Account, id: String, source: JSONObject) {
        val copy = JSONObject(source.toString())
        for (field in listOf("TranscodingUrl", "PlaySessionId", "LiveStreamId")) copy.remove(field)
        entries[key(a, id)] = now() to copy.toString()
        if (entries.size > 12) entries.remove(entries.keys.first())
    }

    @Synchronized fun read(a: Account, id: String, error: IOException): JSONObject? {
        val chain = generateSequence<Throwable>(error) { it.cause }.take(12).toList()
        if (Thread.currentThread().isInterrupted || chain.any { it is javax.net.ssl.SSLException ||
                it is java.net.ProtocolException || it is ServerError || it is InterruptedException } ||
            chain.none { it is java.net.SocketException || it is java.net.SocketTimeoutException ||
                it is java.net.UnknownHostException || it is java.io.EOFException ||
                it is java.io.InterruptedIOException && it.message == "timeout" }) return null
        val (time, data) = entries[key(a, id)] ?: return null
        if (now() - time !in 0 until 300_000L) return null
        return JSONObject(data)
    }
}
