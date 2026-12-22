package com.coveplayer.client

import android.content.Context
import android.media.AudioManager
import android.util.Xml
import java.net.URI
import java.util.Locale
import org.xmlpull.v1.XmlPullParser

/** 所有方法都在电视主线程执行，保持投屏队列和播放器状态一致。 */
internal class DlnaController(context: Context, private val validate: (String) -> Unit,
                              private val launch: (Item) -> Unit) {
    data class Item(val url: String, val title: String, val metadata: String)
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val stream = AudioManager.STREAM_MUSIC
    private var current: Item? = null
    private var next: Item? = null
    private var previous: Item? = null
    private var playback: RemotePlayback? = null
    private var preparing = false
    private var failed = false
    private var position = 0L
    private var duration = 0L
    private var unmutedVolume = 0

    fun attached(item: Item, control: RemotePlayback?) {
        if (current !== item) return
        playback = control
        preparing = false
    }

    fun closed(item: Item, ended: Boolean, error: String?, at: Long) {
        if (current !== item) return
        playback = null
        preparing = false
        failed = error != null
        position = if (ended) 0 else at.coerceAtLeast(0)
        if (ended && next != null) advance()
    }

    fun isCurrent(item: Item) = current === item
    fun isPreparing(item: Item) = current === item && preparing

    private fun item(url: String, metadata: String): Item {
        if (url.length !in 1..8192 || metadata.length > 49152) throw DlnaFault(402, "Invalid Args")
        validate(url)
        val title = runCatching {
            if (metadata.contains("<!DOCTYPE", true) || metadata.contains("<!ENTITY", true)) return@runCatching ""
            val parser = Xml.newPullParser().apply { setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true); setInput(metadata.reader()) }
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "title") return@runCatching parser.nextText()
                parser.next()
            }
            ""
        }.getOrDefault("").trim().take(160)
        return Item(url, title.ifBlank { URI(url).path.orEmpty().substringAfterLast('/').ifBlank { "局域网投屏" }.take(160) }, metadata)
    }

    private fun replace(item: Item?) {
        val old = playback
        playback = null
        current = item
        preparing = false
        failed = false
        position = 0
        duration = 0
        old?.stop?.invoke()
    }

    private fun play() {
        val item = current ?: throw DlnaFault(701, "Transition not available")
        val active = playback
        if (active != null) { active.play(); return }
        if (preparing) return
        preparing = true
        failed = false
        try { launch(item) } catch (error: Exception) { preparing = false; failed = true; throw error }
    }

    private fun advance() {
        val item = next ?: throw DlnaFault(701, "Transition not available")
        previous = current
        next = null
        replace(item)
        play()
    }

    private fun snapshot(): RemotePlaybackState {
        val active = playback?.state?.invoke()
        if (active != null) {
            position = active.position.coerceAtLeast(0)
            duration = active.duration.coerceAtLeast(0)
            return active
        }
        return RemotePlaybackState(current?.title.orEmpty(), position, duration,
            when { preparing -> "TRANSITIONING"; current == null -> "NO_MEDIA_PRESENT"; else -> "STOPPED" }, false)
    }

    private fun time(ms: Long): String {
        val seconds = ms.coerceAtLeast(0) / 1000
        return String.format(Locale.US, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }

    private fun parseTime(text: String): Long {
        val parts = Regex("""(\d{1,6}):([0-5]\d):([0-5]\d)(?:\.(\d{1,3}))?""").matchEntire(text)?.groupValues
            ?: throw DlnaFault(711, "Illegal seek target")
        return (parts[1].toLong() * 3600 + parts[2].toLong() * 60 + parts[3].toLong()) * 1000 +
            parts[4].padEnd(3, '0').toLong()
    }

    private fun actions(state: RemotePlaybackState): String = buildList {
        if (current != null) add("Play")
        if (state.state == "PLAYING") add("Pause")
        if (playback != null || preparing) add("Stop")
        if (state.seekable) add("Seek")
        if (next != null) add("Next")
        if (previous != null) add("Previous")
    }.joinToString(",")

    private fun volume() = (audio.getStreamVolume(stream) * 100 / audio.getStreamMaxVolume(stream).coerceAtLeast(1)).coerceIn(0, 100)
    private fun setVolume(value: Int) {
        if (value !in 0..100) throw DlnaFault(601, "Argument value out of range")
        audio.setStreamVolume(stream, (value * audio.getStreamMaxVolume(stream) + 50) / 100, 0)
    }
    private fun muted() = if (android.os.Build.VERSION.SDK_INT >= 23) audio.isStreamMute(stream) else volume() == 0
    private fun setMute(value: Boolean) {
        if (value == muted()) return
        if (value) { unmutedVolume = volume(); setVolume(0) }
        else setVolume(unmutedVolume.takeIf { it > 0 } ?: 30)
    }

    fun action(service: String, action: String, args: Map<String, String>): Map<String, String> {
        fun arg(name: String) = args[name] ?: throw DlnaFault(402, "Invalid Args")
        val state = snapshot()
        val uri = current?.url.orEmpty()
        val metadata = current?.metadata.orEmpty()
        val status = if (failed) "ERROR_OCCURRED" else "OK"
        if (service == "ConnectionManager") {
            val sink = "http-get:*:video/mp4:*,http-get:*:video/x-matroska:*,http-get:*:video/mpeg:*,http-get:*:application/vnd.apple.mpegurl:*,http-get:*:audio/mpeg:*,http-get:*:*:*"
            return when (action) {
                "GetProtocolInfo" -> mapOf("Source" to "", "Sink" to sink)
                "GetCurrentConnectionIDs" -> mapOf("ConnectionIDs" to "0")
                "GetCurrentConnectionInfo" -> {
                    if (arg("ConnectionID") != "0") throw DlnaFault(706, "No Such Connection")
                    mapOf("RcsID" to "0", "AVTransportID" to "0", "ProtocolInfo" to "http-get:*:*:*",
                        "PeerConnectionManager" to "", "PeerConnectionID" to "-1", "Direction" to "Input", "Status" to "OK")
                }
                "_Event" -> mapOf("SourceProtocolInfo" to "", "SinkProtocolInfo" to sink, "CurrentConnectionIDs" to "0")
                else -> throw DlnaFault(401, "Invalid Action")
            }
        }
        if (service == "RenderingControl") {
            if (action != "_Event" && arg("Channel") != "Master") throw DlnaFault(402, "Invalid Channel")
            return when (action) {
                "GetVolume" -> mapOf("CurrentVolume" to volume().toString())
                "GetMute" -> mapOf("CurrentMute" to if (muted()) "1" else "0")
                "SetVolume" -> { setVolume(arg("DesiredVolume").toIntOrNull() ?: throw DlnaFault(402, "Invalid Args")); emptyMap() }
                "SetMute" -> { setMute(when (arg("DesiredMute").lowercase()) { "1", "true" -> true; "0", "false" -> false; else -> throw DlnaFault(402, "Invalid Args") }); emptyMap() }
                "_Event" -> mapOf("Volume" to volume().toString(), "Mute" to if (muted()) "1" else "0")
                else -> throw DlnaFault(401, "Invalid Action")
            }
        }
        return when (action) {
            "SetAVTransportURI" -> {
                val url = arg("CurrentURI")
                val item = if (url.isBlank()) null else item(url, args["CurrentURIMetaData"].orEmpty())
                previous = current
                next = null
                replace(item)
                emptyMap()
            }
            "SetNextAVTransportURI" -> { val url = arg("NextURI"); next = if (url.isBlank()) null else item(url, args["NextURIMetaData"].orEmpty()); emptyMap() }
            "Play" -> { if (arg("Speed") != "1") throw DlnaFault(717, "Play speed not supported"); play(); emptyMap() }
            "Pause" -> { (playback ?: throw DlnaFault(701, "Transition not available")).pause(); emptyMap() }
            "Stop" -> { val active = playback; playback = null; preparing = false; active?.stop?.invoke(); position = 0; emptyMap() }
            "Seek" -> {
                val active = playback ?: throw DlnaFault(701, "Transition not available")
                if (arg("Unit") !in listOf("REL_TIME", "ABS_TIME") || !state.seekable) throw DlnaFault(710, "Seek mode not supported")
                val at = parseTime(arg("Target"))
                if (state.duration > 0 && at > state.duration) throw DlnaFault(711, "Illegal seek target")
                active.seek(at); emptyMap()
            }
            "Next" -> { advance(); emptyMap() }
            "Previous" -> { val old = previous ?: throw DlnaFault(701, "Transition not available"); next = current; previous = null; replace(old); play(); emptyMap() }
            "GetMediaInfo" -> mapOf("NrTracks" to if (current != null) "1" else "0", "MediaDuration" to time(state.duration),
                "CurrentURI" to uri, "CurrentURIMetaData" to metadata, "NextURI" to next?.url.orEmpty(), "NextURIMetaData" to next?.metadata.orEmpty(),
                "PlayMedium" to "NETWORK", "RecordMedium" to "NOT_IMPLEMENTED", "WriteStatus" to "NOT_IMPLEMENTED")
            "GetTransportInfo" -> mapOf("CurrentTransportState" to state.state, "CurrentTransportStatus" to status, "CurrentSpeed" to "1")
            "GetPositionInfo" -> mapOf("Track" to if (current != null) "1" else "0", "TrackDuration" to time(state.duration), "TrackMetaData" to metadata,
                "TrackURI" to uri, "RelTime" to time(state.position), "AbsTime" to time(state.position), "RelCount" to "2147483647", "AbsCount" to "2147483647")
            "GetDeviceCapabilities" -> mapOf("PlayMedia" to "NETWORK", "RecMedia" to "NOT_IMPLEMENTED", "RecQualityModes" to "NOT_IMPLEMENTED")
            "GetTransportSettings" -> mapOf("PlayMode" to "NORMAL", "RecQualityMode" to "NOT_IMPLEMENTED")
            "GetCurrentTransportActions" -> mapOf("Actions" to actions(state))
            "_Event" -> mapOf("TransportState" to state.state, "TransportStatus" to status, "TransportPlaySpeed" to "1",
                "AVTransportURI" to uri, "AVTransportURIMetaData" to metadata, "CurrentTrackURI" to uri,
                "CurrentTrackDuration" to time(state.duration), "CurrentMediaDuration" to time(state.duration), "CurrentTransportActions" to actions(state))
            else -> throw DlnaFault(401, "Invalid Action")
        }
    }

    fun close() { replace(null); next = null; previous = null }
}
