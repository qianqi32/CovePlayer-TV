package com.coveplayer.client

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

internal data class OutputSlot(val key: String = "default", val label: String = "电视扬声器")
internal data class SyncDelay(val audio: Long = 0, val text: Long = 0)

internal class OutputDelays(private val load: (String) -> SyncDelay,
                            private val save: (String, SyncDelay) -> Unit,
                            private val apply: (SyncDelay) -> Unit) {
    var output = OutputSlot()
        private set
    var current = load(output.key)
        private set

    fun select(slot: OutputSlot) {
        output = slot
        current = load(slot.key)
        apply(current)
    }

    fun change(audio: Long = current.audio, text: Long = current.text) {
        current = SyncDelay(audio, text)
        save(output.key, current)
        apply(current)
    }

    fun reset() = change(0, 0)
}

internal fun SharedPreferences.outputDelays(apply: (SyncDelay) -> Unit) = OutputDelays(
    { key -> SyncDelay(getLong("audioDelay-$key", 0), getLong("textDelay-$key", 0)) },
    { key, delay -> edit().putLong("audioDelay-$key", delay.audio).putLong("textDelay-$key", delay.text).apply() },
    apply)

internal fun watchOutputs(context: Context, select: (OutputSlot) -> Unit): () -> Unit {
    if (Build.VERSION.SDK_INT < 23) {
        select(OutputSlot())
        return {}
    }
    return OutputWatcher(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager, select)::stop
}

@android.annotation.TargetApi(23)
private class OutputWatcher(private val audio: AudioManager, private val select: (OutputSlot) -> Unit) :
    android.media.AudioDeviceCallback() {
    private var stopped = false
    init {
        audio.registerAudioDeviceCallback(this, android.os.Handler(android.os.Looper.getMainLooper()))
        update()
    }
    override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = update()
    override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = update()
    fun stop() {
        stopped = true
        audio.unregisterAudioDeviceCallback(this)
    }

    private fun update() {
        if (stopped) return
        // 旧系统只提供连接列表，外接设备优先于内置扬声器。
        val types = listOf(
            "蓝牙" to listOf(8, 7, 26, 27, 30),
            "USB 音频" to listOf(11, 12, 22),
            "有线音频" to listOf(3, 4, 5, 19),
            "HDMI / 功放" to listOf(9, 10, 29, 6))
        val devices = audio.mediaAudioOutputs()
        for ((label, codes) in types) {
            val device = devices.firstOrNull { it.type in codes } ?: continue
            val name = device.productName.toString().trim()
            val id = if (Build.VERSION.SDK_INT >= 28) device.address.ifBlank { name } else name
            val key = java.util.UUID.nameUUIDFromBytes("${device.type}:$id".toByteArray()).toString()
            select(OutputSlot(key, if (name.isBlank()) label else "$label · ${name.take(32)}"))
            return
        }
        select(OutputSlot())
    }
}
