package com.coveplayer.client

import android.content.SharedPreferences
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.Window
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class RefreshRateMode(val label: String) {
    OFF("关闭"), AUTO("自动"), FORCE("强制匹配");

    companion object {
        fun read(prefs: SharedPreferences): RefreshRateMode {
            val saved = prefs.getString("refreshRateMode", null)
            return entries.firstOrNull { it.name == saved }
                ?: if (prefs.getBoolean("adaptiveFrameRate", true)) AUTO else OFF
        }
    }
}

internal class PlaybackRefreshRate(
    private val window: Window?, private val mode: RefreshRateMode, private val pauseMs: Int,
    private val protect: (Boolean) -> Unit
) : SurfaceHolder.Callback, DisplayManager.DisplayListener {
    // 23.976/24、29.97/30 和 59.94/60 是设备模式中常见的等价组合。
    private val frameRateTolerance = 0.08f
    private val handler = Handler(Looper.getMainLooper())
    private val originalMode = if (Build.VERSION.SDK_INT >= 23) window?.attributes?.preferredDisplayModeId ?: 0 else 0
    private var view: SurfaceView? = null
    private var frameRate = 0f
    private var videoHeight = 0
    private var requested: Display.Mode? = null
    private var surfaceVote: Surface? = null
    private var windowOverride = false
    private var status = "等待片源帧率"
    private val displays = window?.context?.getSystemService(android.content.Context.DISPLAY_SERVICE) as? DisplayManager
    var pending = false
        private set
    var holding = false
        private set
    private val resume = Runnable {
        if (holding) {
            holding = false
            protect(false)
        }
    }
    private fun finishRequest() {
        pending = false
        handler.removeCallbacks(timeout)
        displays?.unregisterDisplayListener(this)
    }
    override fun onDisplayAdded(id: Int) = Unit
    override fun onDisplayRemoved(id: Int) {
        if (view?.display?.displayId == id || view?.display == null) {
            reset()
            status = "显示设备已断开"
        }
    }
    override fun onDisplayChanged(id: Int) {
        if (pending && view?.display?.displayId == id && matched()) {
            status = "已匹配"
            finishRequest()
        }
    }
    private val timeout: Runnable = Runnable {
        finishRequest()
        if (matched()) status = "已匹配"
        else {
            restore()
            status = "系统未切换，已撤销请求"
        }
        resume.run()
    }

    fun bind(surface: SurfaceView?) {
        view?.holder?.removeCallback(this)
        reset(detach = true)
        frameRate = 0f
        videoHeight = 0
        view = surface
        surface?.holder?.addCallback(this)
    }

    fun update(rate: Float, height: Int) {
        val valid = rate.takeIf { it in 12f..240f } ?: 0f
        if (abs(valid - frameRate) < 0.005f && height == videoHeight) return
        if (pending || holding) {
            if (valid == 0f || abs(valid - frameRate) < frameRateTolerance) return
        }
        frameRate = valid
        videoHeight = height
        request()
    }

    private fun request() {
        reset()
        val surface = view?.holder?.surface ?: return
        if (mode == RefreshRateMode.OFF || Build.VERSION.SDK_INT < 23 || !surface.isValid || frameRate == 0f) return
        val display = view?.display ?: return
        val current = display.mode
        if (mode == RefreshRateMode.AUTO && error(current.refreshRate) <= frameRateTolerance) {
            requested = current
            status = "当前模式已匹配"
            return
        }
        val ranking = compareBy<Display.Mode> { multiple(it.refreshRate) }.thenBy { error(it.refreshRate) }
        val compatible = display.supportedModes.filter { error(it.refreshRate) <= frameRateTolerance }
        requested = compatible.filter { sameResolution(it, current) }.minWithOrNull(ranking)
        if (requested == null && (mode == RefreshRateMode.FORCE || videoHeight > 0)) {
            val minimumHeight = if (mode == RefreshRateMode.AUTO) minOf(videoHeight, current.physicalHeight) else 0
            val targetHeight = if (videoHeight > 0) videoHeight else current.physicalHeight
            val aspect = current.physicalWidth.toDouble() / current.physicalHeight
            requested = compatible.filter {
                it.physicalHeight >= minimumHeight &&
                    abs(it.physicalWidth.toDouble() / it.physicalHeight - aspect) <= 0.03 * aspect
            }.minWithOrNull(compareBy<Display.Mode> { abs(it.physicalHeight - targetHeight) }
                .then(ranking).thenByDescending { it.physicalWidth })
        }
        val target = requested
        if (target == null) {
            status = "屏幕没有兼容模式"
            return
        }
        if (target.modeId == current.modeId) {
            status = "当前模式已匹配"
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= 31 && mode == RefreshRateMode.AUTO && sameResolution(target, current)) {
                surface.setFrameRate(frameRate, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ALWAYS)
                surfaceVote = surface
            } else {
                val playbackWindow = window ?: return
                playbackWindow.attributes = playbackWindow.attributes.apply { preferredDisplayModeId = target.modeId }
                windowOverride = true
            }
            pending = true
            displays?.registerDisplayListener(this, handler)
            val seamless = Build.VERSION.SDK_INT >= 31 && sameResolution(target, current) &&
                current.alternativeRefreshRates.any { abs(it - target.refreshRate) <= frameRateTolerance }
            if (pauseMs > 0 && !seamless) {
                holding = true
                handler.postDelayed(resume, pauseMs.toLong())
                protect(true)
            }
            status = "等待系统切换"
            handler.postDelayed(timeout, 4500)
        } catch (_: RuntimeException) {
            reset()
            status = "切换请求失败"
        }
    }

    private fun multiple(refreshRate: Float) = (refreshRate / frameRate).roundToInt().coerceAtLeast(1)
    private fun error(refreshRate: Float) = abs(refreshRate / multiple(refreshRate) - frameRate)
    @androidx.annotation.RequiresApi(23)
    private fun sameResolution(a: Display.Mode, b: Display.Mode) =
        a.physicalWidth == b.physicalWidth && a.physicalHeight == b.physicalHeight

    private fun matched(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return false
        val display = view?.display ?: return false
        val target = requested ?: return false
        return if (mode == RefreshRateMode.FORCE) display.mode.modeId == target.modeId
        else sameResolution(display.mode, target) && error(display.refreshRate) <= frameRateTolerance
    }

    fun details(): String {
        if (mode == RefreshRateMode.OFF) return "关闭"
        if (Build.VERSION.SDK_INT < 23) return "系统版本不支持"
        val source = if (frameRate > 0) "${hz(frameRate)} fps" else "未知帧率"
        val actual = view?.display?.mode?.let(::modeLabel) ?: "未取得"
        val target = requested?.let(::modeLabel) ?: "—"
        val result = if (status == "等待系统切换" && matched()) "已匹配" else status
        return "${mode.label} · 片源 $source · 当前 $actual · 目标 $target · $result"
    }

    private fun hz(rate: Float) = String.format(Locale.ROOT, "%.3f", rate)
    @androidx.annotation.RequiresApi(23)
    private fun modeLabel(mode: Display.Mode) =
        "${mode.physicalWidth}×${mode.physicalHeight} ${hz(mode.refreshRate)} Hz"

    private fun restore() {
        if (Build.VERSION.SDK_INT >= 31) surfaceVote?.takeIf { it.isValid }?.let { surface ->
            runCatching { surface.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) }
        }
        surfaceVote = null
        if (Build.VERSION.SDK_INT >= 23 && windowOverride) window?.let { playbackWindow ->
            runCatching {
                playbackWindow.attributes = playbackWindow.attributes.apply { preferredDisplayModeId = originalMode }
            }
        }
        windowOverride = false
    }

    private fun reset(detach: Boolean = false) {
        finishRequest()
        handler.removeCallbacks(resume)
        if (detach) holding = false else resume.run()
        restore()
        requested = null
        status = "等待片源帧率"
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (!windowOverride && !pending && !holding) request()
    }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // 刷新率切换可能重建 Surface，窗口模式请求应保留到切换完成。
        if (!windowOverride && !pending && !holding) reset()
    }
}
