package com.coveplayer.client

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Process
import android.os.SystemClock

// 仅记录解码模式和进程信息，不保存片名、地址或播放位置。
internal class DecoderStartup(private val prefs: SharedPreferences) {
    companion object {
        fun reset(editor: SharedPreferences.Editor, name: String, mode: String) {
            val key = "startup-$name-$mode"
            editor.remove(key).remove("$key-count").remove("$key-time")
        }
    }

    private val protectedModes = mutableSetOf<String>()
    private var pending: String? = null
    private var previousTime = 0L
    private var previousPosition = 0L
    private var elapsed = 0L

    fun begin(context: Context, name: String): Boolean {
        val is64Bit = if (Build.VERSION.SDK_INT >= 23) Process.is64Bit()
            else Build.VERSION.SDK_INT >= 21 && System.getProperty("os.arch").orEmpty().contains("64")
        if (is64Bit) return false
        val mode = if (name == EXO) prefs.getString("videoDecoder", null) ?: "自动" else prefs.nativeDecoder(name)
        if (mode == "软件优先") return false
        val key = "startup-$name-$mode"
        if (key in protectedModes) return true
        val pid = prefs.getInt(key, 0)
        var failures = prefs.getInt("$key-count", 0)
        if (pid != 0 && pid != Process.myPid()) {
            // 老系统没有进程退出记录，只能根据未结束的起播判断。
            val crashed = if (Build.VERSION.SDK_INT < 30) true else {
                val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val exit = manager.getHistoricalProcessExitReasons(context.packageName, pid, 1).firstOrNull()
                exit != null && exit.timestamp >= prefs.getLong("$key-time", 0) &&
                    (exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || exit.reason == ApplicationExitInfo.REASON_CRASH)
            }
            if (crashed) failures++
        }
        if (failures >= 2) {
            protectedModes.add(key)
            prefs.edit().also { reset(it, name, mode) }.apply()
            return true
        }
        if (prefs.edit().putInt(key, Process.myPid()).putInt("$key-count", failures)
                .putLong("$key-time", System.currentTimeMillis()).commit()) {
            pending = key
            resetProgress()
        } else TvDiagnostics.record("$name · 无法记录解码起播状态")
        return false
    }

    fun resetProgress() {
        previousTime = 0L
        elapsed = 0L
    }

    fun sample(position: Long, speed: Float) {
        if (pending == null) return
        val now = SystemClock.elapsedRealtime()
        val interval = now - previousTime
        val delta = position - previousPosition
        if (previousTime != 0L && interval in 1..1500L && delta in 1..(interval * speed + 250).toLong()) {
            elapsed += interval
        } else elapsed = 0L
        previousPosition = position
        previousTime = now
        if (elapsed >= 2000L) finish(stable = true)
    }

    fun finish(stable: Boolean = false) {
        val key = pending ?: return
        pending = null
        val editor = prefs.edit().remove(key).remove("$key-time")
        if (stable) editor.remove("$key-count")
        editor.apply()
    }
}
