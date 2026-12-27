package com.coveplayer.client

import android.content.SharedPreferences
import com.coveplayer.core.Track
import com.coveplayer.core.Version
import com.coveplayer.core.Video
import org.json.JSONObject

@Volatile internal var privatePlayback = false

internal fun privacyOption(refresh: () -> Unit = {}): Pair<String, () -> Unit> =
    "临时无痕播放 · ${if (privatePlayback) "开启" else "关闭"}" to {
        privatePlayback = !privatePlayback
        refresh()
    }

internal data class PlaybackChoice(val source: String? = null, val audio: Int? = null,
                                   val subtitle: Int? = null, val secondary: Int? = null)

internal data class DetailSource(val account: String, val server: String, val video: Video, val version: Version) {
    val summary get() = with(version) {
        listOf(resolution, range, codec, if (fps > 0) "${fps.toInt()}fps" else "",
            if (bitrate > 0) "%.1f Mbps".format(bitrate / 1e6) else "").filter(String::isNotBlank).joinToString(" · ")
    }
}

private fun Video.scopes() = listOfNotNull("item-$id", seriesId?.let { "season-$it-$seasonNumber" },
    seriesId?.let { "series-$it" })
private fun Version.signature() = "$resolution/$codec/$range"
private fun Track.signature() = "$language/$codec/$label"

internal fun SharedPreferences.saveChoice(video: Video, choice: PlaybackChoice) {
    if (privatePlayback) return
    val version = video.sources.find { it.id == choice.source }
    val edit = edit()
    val data = JSONObject().put("id", version?.id).put("format", version?.signature())
    fun save(key: String, index: Int?, tracks: List<Track>) {
        if (index == -1) data.put(key, "off")
        tracks.find { it.index == index }?.let { data.put(key, it.signature()).put("$key-index", index) }
    }
    if (version != null) {
        save("audio", choice.audio, version.audio)
        save("sub", choice.subtitle, version.subtitles)
        save("second", choice.secondary, version.subtitles)
    }
    for (scope in video.scopes()) {
        if (version == null) edit.remove("choice-$scope") else edit.putString("choice-$scope", data.toString())
    }
    edit.apply()
}

internal fun SharedPreferences.choice(video: Video): PlaybackChoice {
    for (scope in video.scopes()) {
        val saved = getString("choice-$scope", null) ?: continue
        val data = JSONObject(saved)
        val version = video.sources.find { it.id == data.optString("id") }
            ?: video.sources.find { it.signature() == data.optString("format") } ?: continue
        fun match(key: String, tracks: List<Track>): Int? {
            val value = data.optString(key)
            if (value == "off") return -1
            if (value.isBlank()) return null
            return (tracks.find { it.index == data.optInt("$key-index") && it.signature() == value }
                ?: tracks.find { it.signature() == value }
                ?: tracks.find { it.language.isNotBlank() && it.language == value.substringBefore('/') })?.index
        }
        return PlaybackChoice(version.id, match("audio", version.audio), match("sub", version.subtitles),
            match("second", version.subtitles))
    }
    return PlaybackChoice()
}
