package com.coveplayer.client

import android.app.Dialog
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.*
import androidx.media3.common.Player
import com.coveplayer.core.Video

internal class PlayerControls(
    val reveal: () -> Unit,
    val scheduleHide: () -> Unit,
    val updateSkip: (String?, Long) -> Unit,
    val release: () -> Unit
)

internal fun attachControls(dialog: Dialog, root: FrameLayout, surface: View, player: KernelSession,
                            video: Video, methodName: String, serverName: String?,
                            openPanel: (String) -> Unit): PlayerControls {
    val handler = Handler(dialog.context.mainLooper)
    val controls = LinearLayout(dialog.context).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x00080F18, 0xEB080F18.toInt(), 0xFF080F18.toInt()))
    }
    fun dp(value: Int) = (dialog.context.resources.displayMetrics.widthPixels * value / 960f).toInt()
    fun TextView.font(size: Int) = setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(size).toFloat())
    controls.setPadding(dp(32), dp(66), dp(32), dp(24))
    root.addView(controls, FrameLayout.LayoutParams(MATCH_PARENT, -2, Gravity.BOTTOM))
    val info = LinearLayout(dialog.context).apply { gravity = Gravity.CENTER_VERTICAL }
    info.setPadding(dp(42), dp(24), dp(42), dp(54))
    info.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(0xED080F18.toInt(), 0x00080F18))
    root.addView(info, FrameLayout.LayoutParams(MATCH_PARENT, -2, Gravity.TOP))
    info.addView(TextClock(dialog.context).apply {
        format12Hour = "HH:mm"
        format24Hour = "HH:mm"
        setTextColor(-1)
        font(19)
    })
    if (serverName != null) info.addView(TextView(dialog.context).apply {
        text = serverName
        setSingleLine()
        ellipsize = android.text.TextUtils.TruncateAt.END
        setTextColor(0xCCDDE6F0.toInt())
        setPadding(dp(14), 0, 0, 0)
        font(14)
    })
    val row = LinearLayout(dialog.context).apply { gravity = Gravity.CENTER_VERTICAL }
    controls.addView(row)
    val details = LinearLayout(dialog.context).apply { orientation = LinearLayout.VERTICAL }
    row.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
    details.addView(TextView(dialog.context).apply {
        text = video.title
        setSingleLine()
        ellipsize = android.text.TextUtils.TruncateAt.END
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        font(21)
        setTextColor(-1)
    })
    val tags = LinearLayout(dialog.context).apply { setPadding(0, dp(6), 0, 0) }
    details.addView(tags)
    val buttons = LinearLayout(dialog.context)
    row.addView(buttons)
    val timeline = LinearLayout(dialog.context).apply { gravity = Gravity.CENTER_VERTICAL }
    fun counter() = TextView(dialog.context).apply {
        font(13)
        setTextColor(-1)
        timeline.addView(this)
    }
    val elapsed = counter()
    val total = counter().apply { setTextColor(0xBFFFFFFF.toInt()) }
    val hint = counter().apply {
        gravity = Gravity.END
        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
    }
    val state = counter().apply { setPadding(dp(18), 0, 0, 0) }
    val progress = SeekBar(dialog.context).apply {
        max = 10000
        setPadding(dp(7), dp(12), dp(7), dp(12))
        thumb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(dp(14), dp(14))
            setColor(-1)
        }
        thumbOffset = dp(7)
        isFocusable = true
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            val accent = android.content.res.ColorStateList.valueOf(0xFF81E5D2.toInt())
            progressTintList = accent
            thumbTintList = android.content.res.ColorStateList.valueOf(-1)
            secondaryProgressTintList = android.content.res.ColorStateList.valueOf(0x99FFFFFF.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x45FFFFFF)
        }
        setOnFocusChangeListener { _, focused ->
            background = if (focused) GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(0x44225657)
                setStroke(dp(2), -1)
            } else null
        }
    }
    controls.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, dp(32)))
    controls.addView(timeline)
    var skipEnd = 0L
    val skip = TextView(dialog.context).apply {
        visibility = View.GONE
        font(15)
        gravity = Gravity.CENTER
        setTextColor(0xFF091017.toInt())
        background = GradientDrawable().apply {
            setColor(-1)
            cornerRadius = dp(20).toFloat()
        }
        setOnClickListener { player.seekTo(skipEnd) }
    }
    root.addView(skip, FrameLayout.LayoutParams(dp(130), dp(40), Gravity.END or Gravity.BOTTOM).apply {
        setMargins(0, 0, dp(40), dp(135))
    })
    fun collapse() {
        controls.visibility = View.GONE
        info.visibility = View.GONE
    }
    val hide = object : Runnable {
        override fun run() {
            if (!player.isPlaying || controls.visibility != View.VISIBLE) return
            if (root.hasWindowFocus()) collapse() else handler.postDelayed(this, 5000)
        }
    }
    fun scheduleHide() {
        handler.removeCallbacks(hide)
        handler.postDelayed(hide, 5000)
    }
    fun seek(delta: Long) {
        val target = (player.currentPosition + delta).coerceAtLeast(0)
        player.seekTo(if (player.duration > 0) minOf(target, player.duration) else target)
    }
    fun button(label: String, action: () -> Unit): PlaybackButton {
        val control = PlaybackButton(dialog.context, label).apply {
            setOnClickListener {
                scheduleHide()
                action()
            }
            setOnFocusChangeListener { _, focused ->
                invalidate()
                hint.text = if (focused) contentDescription else ""
            }
        }
        buttons.addView(control, LinearLayout.LayoutParams(dp(37), dp(37)).apply { leftMargin = dp(6) })
        return control
    }
    fun toggle() {
        if (player.playWhenReady) player.pause() else player.play()
    }
    val step = player.seekStep
    if (video.seriesId != null) button("上一集") { openPanel("上一集") }
    button("−${step / 1000}s") { seek(-step) }
    val pause = button("暂停", ::toggle)
    button("+${step / 1000}s") { seek(step) }
    if (video.seriesId != null) button("下一集") { openPanel("下一集") }
    val panels = buildList {
        add(if (video.seriesId != null) "选集" else "队列")
        if (serverName != null) add("画质")
        if (video.sources.size > 1) add("版本")
        addAll(listOf("音轨", "字幕", "弹幕", "倍速", "更多"))
    }
    for (name in panels) button(name) { openPanel(name) }
    fun clock(ms: Long) = "%02d:%02d:%02d".format(ms / 3600000, ms / 60000 % 60, ms / 1000 % 60)
    val method = when (methodName) {
        "Local" -> "本地播放"
        "WebDAV" -> "WebDAV"
        "SMB" -> "SMB"
        "DirectPlay" -> "直放"
        "DirectStream" -> "直传"
        else -> "转码"
    }
    var lastTags = emptyList<String>()
    val refresh = object : Runnable {
        override fun run() {
            val duration = player.duration.takeIf { it > 0 } ?: video.durationMs
            val position = player.currentPosition
            if (duration > 0 && !progress.isPressed) {
                progress.progress = (position * progress.max / duration).toInt()
                progress.secondaryProgress = (player.bufferedPosition * progress.max / duration).toInt()
            }
            elapsed.text = clock(position)
            total.text = if (duration > 0) "  /  ${clock(duration)}" else "  /  --:--"
            val labels = listOf(player.active.name, method) + player.active.videoTags
            if (lastTags != labels) {
                lastTags = labels
                tags.removeAllViews()
                for (label in labels) {
                    tags.addView(TextView(dialog.context).apply {
                        text = label
                        font(10)
                        setSingleLine()
                        setTextColor(-1)
                        setPadding(dp(5), dp(2), dp(5), dp(2))
                        background = GradientDrawable().apply {
                            cornerRadius = dp(4).toFloat()
                            setColor(0x38FFFFFF)
                        }
                    }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(4) })
                }
            }
            val buffered = (player.bufferedPosition - position) / 1000
            state.text = buildString {
                if (player.playbackState == Player.STATE_BUFFERING) append("缓冲中    ")
                else if (buffered > 0) append("已缓冲 $buffered 秒    ")
                append("${player.speed}×")
            }
            pause.symbol = if (player.playWhenReady) "暂停" else "播放"
            if (pause.isFocused) hint.text = pause.symbol
            if (controls.visibility == View.VISIBLE) handler.postDelayed(this, 400)
        }
    }
    progress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) = Unit
        override fun onStartTrackingTouch(bar: SeekBar) { handler.removeCallbacks(hide) }
        override fun onStopTrackingTouch(bar: SeekBar) {
            if (player.duration > 0) player.seekTo(player.duration * bar.progress / bar.max)
            scheduleHide()
        }
    })
    fun reveal() {
        controls.visibility = View.VISIBLE
        info.visibility = View.VISIBLE
        skip.visibility = View.GONE
        pause.requestFocus()
        handler.removeCallbacks(refresh)
        refresh.run()
        scheduleHide()
    }
    surface.setOnClickListener { reveal() }
    dialog.setOnKeyListener { _, key, event ->
        val shown = controls.visibility == View.VISIBLE
        val down = event.action == KeyEvent.ACTION_DOWN
        if (down) scheduleHide()
        when (key) {
            KeyEvent.KEYCODE_MENU -> {
                if (down && event.repeatCount == 0) openPanel("更多")
                true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (!down) {
                    if (shown) collapse() else dialog.dismiss()
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (down) {
                    when (key) {
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(step)
                        KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-step)
                        KeyEvent.KEYCODE_MEDIA_PLAY -> player.play()
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> player.pause()
                        else -> if (event.repeatCount == 0) toggle()
                    }
                    reveal()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if ((!shown || progress.hasFocus()) && (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    if (down) {
                        if (!shown) {
                            reveal()
                            progress.requestFocus()
                        }
                        val delta = if (event.repeatCount >= 5) 60000L else step
                        seek(if (key == KeyEvent.KEYCODE_DPAD_LEFT) -delta else delta)
                    }
                    true
                } else if (!shown && down) {
                    if (event.repeatCount == 0) when {
                        key == KeyEvent.KEYCODE_DPAD_DOWN -> openPanel(if (video.seriesId != null) "选集" else "队列")
                        skip.visibility == View.VISIBLE && key != KeyEvent.KEYCODE_DPAD_UP -> skip.performClick()
                        else -> reveal()
                    }
                    true
                } else false
            }
            else -> false
        }
    }

    return PlayerControls(::reveal, ::scheduleHide, { name, end ->
        skipEnd = end
        if (skip.text != name.orEmpty()) skip.text = name
        skip.visibility = if (name != null && controls.visibility != View.VISIBLE) View.VISIBLE else View.GONE
    }, {
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(hide)
    })
}
