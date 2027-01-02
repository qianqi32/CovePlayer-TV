package com.coveplayer.client

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Handler
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.*
import androidx.media3.common.Player
import com.coveplayer.core.Server
import com.coveplayer.core.Stream
import com.coveplayer.core.Video
import kotlin.math.abs

internal class PlayerControls(
    val reveal: () -> Unit,
    val adjacent: (Boolean, Boolean) -> Unit,
    val updateQueue: (List<String>) -> Unit,
    val scheduleHide: () -> Unit,
    val updateSkip: (String?, Long) -> Unit,
    val skip: (String, Long) -> Unit,
    val pendingUndo: () -> Boolean,
    val updateBuffering: (Boolean) -> Unit,
    val release: () -> Unit
)

internal fun attachControls(dialog: Dialog, root: FrameLayout, surface: View, player: KernelSession,
                            video: Video, stream: Stream, server: Server?,
                            danmaku: DanmakuView, queued: Boolean, openPanel: (String) -> Unit, finishEnded: (Boolean) -> Unit): PlayerControls {
    val handler = Handler(dialog.context.mainLooper)
    val settings = player.settings
    val simple = settings.getBoolean("simpleHud", false)
    val artwork = server?.let { PlayerArtwork(it) }
    val reducedMemory = dialog.context.reducedMemory()
    fun dp(value: Int) = TvDesign.virtualDp(dialog.context, value)
    fun TextView.font(size: Int) = setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(size).toFloat())

    val controls = LinearLayout(dialog.context).apply {
        orientation = LinearLayout.VERTICAL
        isClickable = true
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(TvDesign.SCRIM_TRANSPARENT, 0x66101012, 0xBD101012.toInt(), 0xE6101012.toInt())
        )
    }
    val touchLayer = View(dialog.context)
    root.addView(touchLayer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

    // 居中极简纯白弧形缓冲动画 + 可选实时网速（独立于控制栏显隐）
    val bufferingOverlay = LinearLayout(dialog.context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        isFocusable = false
        isClickable = false
        visibility = View.GONE
    }
    val bufferingSpinner = TvLoadingSpinner(dialog.context)
    val bufferingSpeed = TextView(dialog.context).apply {
        font(11)
        setTextColor(0xCCF5F5F7.toInt())
        gravity = Gravity.CENTER
        setSingleLine()
        visibility = View.GONE
    }
    bufferingOverlay.addView(bufferingSpinner, LinearLayout.LayoutParams(dp(40), dp(40)))
    bufferingOverlay.addView(bufferingSpeed, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
    root.addView(bufferingOverlay, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

    controls.setPadding(dp(TvDesign.SAFE_H), dp(68), dp(TvDesign.SAFE_H), dp(26))
    root.addView(controls, FrameLayout.LayoutParams(MATCH_PARENT, -2, Gravity.BOTTOM))

    // 顶部为片名与来源预留空间，加载 Logo 时不移动其他控件。
    val info = LinearLayout(dialog.context).apply {
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
    }
    info.setPadding(dp(TvDesign.SAFE_H), dp(22), dp(TvDesign.SAFE_H), dp(72))
    info.background = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(0xAA101012.toInt(), TvDesign.SCRIM_TRANSPARENT)
    )
    root.addView(info, FrameLayout.LayoutParams(MATCH_PARENT, -2, Gravity.TOP))

    val backButton = PlaybackButton(dialog.context, "返回").apply { isFocusable = false }
    backButton.visibility = if (root.isInTouchMode) View.VISIBLE else View.GONE
    info.addView(backButton, LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(12) })

    val topTitleCol = LinearLayout(dialog.context).apply { orientation = LinearLayout.VERTICAL }
    val heading = FrameLayout(dialog.context)
    val headingText = TextView(dialog.context).apply {
        text = video.seriesName.ifBlank { video.title }
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setTypeface(typeface, Typeface.BOLD)
        font(if (simple) 16 else 22)
        setTextColor(TvDesign.TEXT)
    }
    heading.addView(headingText, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))
    topTitleCol.addView(heading, LinearLayout.LayoutParams(dp(510), dp(if (simple) 40 else 66)))
    val logo = video.logo
    if (!simple && settings.getBoolean("hudLogo", true) && logo != null && artwork != null) {
        val mark = ImageView(dialog.context).apply { scaleType = ImageView.ScaleType.FIT_START }
        heading.addView(mark, FrameLayout.LayoutParams(dp(220), dp(62)))
        artwork.load(mark, logo, 440) { headingText.visibility = View.GONE }
    }
    if (!simple && settings.getBoolean("hudServer", true)) {
        val serverLabel = TextView(dialog.context).apply {
            text = server?.account?.let { it.serverName.ifBlank { if (it.jellyfin) "Jellyfin" else "Emby" } } ?: when (stream.method) {
                "Local" -> "本地播放"
                else -> stream.method
            }
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(TvDesign.TEXT_SECONDARY)
            font(13)
        }
        topTitleCol.addView(serverLabel)
        if (server != null && server.account.serverName.isBlank()) {
            requests.execute {
                val resolved = runCatching { server.homeName }.getOrNull().orEmpty()
                if (resolved.isNotBlank() && resolved != serverLabel.text.toString()) {
                    handler.post { serverLabel.text = resolved }
                }
            }
        }
    }
    info.addView(topTitleCol, LinearLayout.LayoutParams(0, -2, 1f))

    // 影片信息不占用进度条的横向空间。
    val metaRow = LinearLayout(dialog.context).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
    val details = LinearLayout(dialog.context).apply { orientation = LinearLayout.VERTICAL }
    metaRow.addView(details, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(12) })
    val specLine = TextView(dialog.context).apply {
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
        font(12)
        setTextColor(0xD8F5F5F7.toInt())
        setPadding(0, dp(2), 0, 0)
    }
    if (video.seriesId != null || video.seriesName.isNotBlank()) {
        details.addView(TextView(dialog.context).apply {
            text = buildString {
                if (video.episodeNumber > 0) append("S${video.seasonNumber} E${video.episodeNumber}   ")
                append(video.episodeTitle)
            }
            font(19)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(TvDesign.TEXT)
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
        })
    } else if (!simple && video.year.isNotBlank()) {
        details.addView(TextView(dialog.context).apply {
            text = listOf(video.year, video.genres).filter { it.isNotBlank() }.joinToString("  ·  ")
            font(16)
            setTextColor(TvDesign.TEXT)
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
        })
    }
    if (!simple) details.addView(specLine)

    val statusRight = LinearLayout(dialog.context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val hint = TextView(dialog.context).apply {
        font(11)
        setTextColor(TvDesign.TEXT_SECONDARY)
        setSingleLine()
    }
    val stateText = TextView(dialog.context).apply {
        font(12)
        setTextColor(TvDesign.TEXT)
        setPadding(dp(12), 0, 0, 0)
        setSingleLine()
    }
    statusRight.addView(hint)
    if (!simple) statusRight.addView(stateText)
    metaRow.addView(statusRight)
    controls.addView(metaRow)


    val barRow = LinearLayout(dialog.context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(4), 0, dp(6))
    }
    val elapsed = TextView(dialog.context).apply {
        font(12)
        setTextColor(TvDesign.TEXT)
        setTypeface(typeface, Typeface.NORMAL)
        gravity = Gravity.START
    }
    val remain = TextView(dialog.context).apply {
        font(12)
        setTextColor(TvDesign.TEXT_SECONDARY)
        gravity = Gravity.END
    }
    val progress = PlayerSeekBar(dialog.context, reducedMemory).apply {
        id = View.generateViewId()
    }
    barRow.addView(elapsed)
    barRow.addView(progress, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
        leftMargin = dp(8); rightMargin = dp(8)
    })
    barRow.addView(remain)
    controls.addView(barRow)


    val actionRow = LinearLayout(dialog.context).apply {
        clipChildren = false
        clipToPadding = false
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(2), 0, 0)
    }
    val leftButtons = LinearLayout(dialog.context).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
    val spacer = View(dialog.context)
    val rightButtons = LinearLayout(dialog.context).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
    actionRow.addView(leftButtons)
    actionRow.addView(spacer, LinearLayout.LayoutParams(0, 0, 1f))
    actionRow.addView(rightButtons)

    // 浮层缩略图预览（含时间与章节名）
    val thumbnailWidth = dp(192)
    val thumbnailHeight = dp(108)
    val thumbnailCard = LinearLayout(dialog.context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        background = TvDesign.roundedRect(
            TvDesign.OVERLAY_ELEVATED,
            dp(TvDesign.RADIUS_SM).toFloat(),
            dp(1).coerceAtLeast(1),
            TvDesign.OUTLINE
        )
        setPadding(dp(3), dp(3), dp(3), dp(4))
    }
    val thumbnail = ImageView(dialog.context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        scaleType = ImageView.ScaleType.CENTER_CROP
    }
    val thumbnailCaption = TextView(dialog.context).apply {
        font(12)
        setTextColor(TvDesign.TEXT)
        gravity = Gravity.CENTER
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(4), dp(3), dp(4), 0)
    }
    thumbnailCard.addView(thumbnail, LinearLayout.LayoutParams(thumbnailWidth, thumbnailHeight))
    thumbnailCard.addView(thumbnailCaption, LinearLayout.LayoutParams(thumbnailWidth, -2))

    fun clock(ms: Long): String {
        val seconds = ms.coerceAtLeast(0) / 1000
        return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
        else "%02d:%02d".format(seconds / 60, seconds % 60)
    }

    fun chapterAt(posMs: Long): String {
        val list = video.chapters
        if (list.isEmpty()) return ""
        var current = list.first()
        for (c in list) {
            if (c.startMs <= posMs) current = c else break
        }
        return current.name.trim()
    }

    fun placePreview() {
        val w = thumbnailWidth + dp(6)
        val h = (if (thumbnail.visibility == View.VISIBLE) thumbnailHeight else 0) + dp(28)
        val fraction = progress.preview ?: (progress.progress.toFloat() / progress.max)
        val center = controls.left + barRow.left + progress.left + progress.width * fraction
        thumbnailCard.x = (center - w / 2f).coerceIn(dp(8).toFloat(), (root.width - w - dp(8)).coerceAtLeast(dp(8)).toFloat())
        thumbnailCard.y = (controls.top + barRow.top + progress.top - h).coerceAtLeast(0).toFloat()
        thumbnailCard.visibility = View.VISIBLE
    }
    thumbnail.visibility = View.GONE
    thumbnailCaption.width = thumbnailWidth
    val thumbnails = if (!settings.getBoolean("hudThumbnail", true)) null else
        SeekThumbnails.open(handler, server, stream, video, reducedMemory, dialog.context, settings) { bitmap ->
            if (controls.visibility == View.VISIBLE && (progress.preview != null || progress.isScrubbing)) {
                thumbnail.setImageBitmap(bitmap)
                thumbnail.visibility = if (bitmap == null) View.GONE else View.VISIBLE
                placePreview()
            }
        }
    root.addView(thumbnailCard, FrameLayout.LayoutParams(-2, -2))

    var skipEnd = 0L
    class SkipUndo(val position: Long, val resume: Boolean, val toEnd: Boolean)
    var undo: SkipUndo? = null
    val privacyBadge = TextView(dialog.context).apply {
        text = "无痕"
        font(14)
        setTextColor(TvDesign.TEXT)
        visibility = if (privatePlayback) View.VISIBLE else View.GONE
    }
    info.addView(privacyBadge)
    val skip = TextView(dialog.context).apply {
        visibility = View.GONE
        font(13)
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(TvDesign.ON_FOCUS)
        background = TvDesign.roundedRect(
            TvDesign.FOCUS_SURFACE,
            dp(TvDesign.RADIUS_LG).toFloat()
        )
        isFocusable = false
    }
    root.addView(skip, FrameLayout.LayoutParams(dp(216), dp(36), Gravity.END or Gravity.BOTTOM).apply {
        setMargins(0, 0, dp(38), dp(128))
    })

    val expireUndo = Runnable {
        val pending = undo ?: return@Runnable
        undo = null
        skip.visibility = View.GONE
        if (pending.toEnd || player.playbackState == Player.STATE_ENDED) finishEnded(pending.toEnd)
    }
    player.cancelSkip = {
        val pending = undo
        if (pending != null) {
            handler.removeCallbacks(expireUndo)
            undo = null
            skip.visibility = View.GONE
        }
        pending != null && pending.toEnd && pending.resume
    }
    fun performSkip(label: String, end: Long) {
        if (undo?.toEnd == true || !dialog.isShowing || !player.active.outputReady) return
        val pending = SkipUndo(player.currentPosition, player.playWhenReady, label == "片尾" && end == player.duration)
        // 到达文件末尾后部分内核停止接收定位。先保留当前帧，撤销期满再提交完播。
        if (pending.toEnd) player.pause() else player.seekTo(end)
        undo = pending
        handler.postDelayed(expireUndo, 7000)
        skip.text = "已跳过$label · 按确定撤销"
        skip.visibility = View.VISIBLE
    }
    skip.setOnClickListener {
        val pending = undo
        if (pending == null) performSkip(if (skip.text.contains("片尾")) "片尾" else "片头", skipEnd)
        else {
            player.cancelSkip()
            if (!pending.toEnd) player.seekTo(pending.position)
            if (pending.resume) player.play() else player.pause()
        }
    }
    val gestureBanner = TextView(dialog.context).apply {
        visibility = View.GONE
        isFocusable = false
        font(14)
        gravity = Gravity.CENTER
        setTextColor(TvDesign.TEXT)
        setPadding(dp(18), dp(9), dp(18), dp(9))
        background = TvDesign.roundedRect(
            TvDesign.OVERLAY_ELEVATED,
            dp(26).toFloat(),
            dp(1).coerceAtLeast(1),
            TvDesign.OUTLINE
        )
    }
    root.addView(gestureBanner, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply {
        topMargin = dp(30)
    })

    val hideBanner = Runnable { gestureBanner.visibility = View.GONE }
    fun showBanner(text: String, autoHide: Boolean = true) {
        gestureBanner.text = text
        gestureBanner.visibility = View.VISIBLE
        handler.removeCallbacks(hideBanner)
        if (autoHide) handler.postDelayed(hideBanner, 900)
    }

    var previewTarget: Long? = null
    var previewSteps = 0
    var previewDir = 0
    var lastBackAt = 0L
    var lastRxBytes = -1L
    var lastRxAt = 0L
    var netSpeedBps = 0L
    var okDownHidden = false
    var okLongPressActive = false
    var touchLongPress = false
    var lastChapterDuration = -1L

    val startOkLongPress = Runnable {
        if (okDownHidden && player.isPlaying) {
            okLongPressActive = true
            player.setTempSpeed(player.longPressSpeed)
            showBanner("${player.longPressSpeed}×  ▸▸  松开恢复", autoHide = false)
        }
    }
    fun cancelPreview() {
        player.scrubbing(false)
        thumbnails?.clear()
        thumbnailCard.visibility = View.GONE
        previewTarget = null
        progress.preview = null
        metaRow.alpha = 1f
        previewSteps = 0
        previewDir = 0
    }
    fun acceleratedDelta(dir: Int): Long {
        if (previewDir != dir) {
            previewDir = dir
            previewSteps = 0
        }
        previewSteps++
        val step = player.seekStep(dir > 0)
        val magnitude = when {
            previewSteps <= 3 -> step
            previewSteps <= 9 -> maxOf(step, 30_000L)
            previewSteps <= 19 -> maxOf(step, 60_000L)
            else -> maxOf(step, 300_000L)
        }
        return dir * magnitude
    }
    // 快跳只合并短时间内的连续请求。精准定位没有定时提交路径。
    var quickTarget: Long? = null
    var quickBase = 0L
    val commitQuick = Runnable {
        val target = quickTarget ?: return@Runnable
        quickTarget = null
        player.scrubbing(false)
        previewSteps = 0
        previewDir = 0
        if (player.isCurrentMediaItemSeekable) player.seekTo(target)
    }
    fun jump(dir: Int, repeated: Boolean = false, precise: Boolean = false) {
        val duration = player.duration.takeIf { it > 0 } ?: video.durationMs
        if (duration <= 0 || !player.isCurrentMediaItemSeekable) return showBanner("当前媒体暂时无法定位")
        // 遥控器快跳延迟合并，精准定位还要等待确认。按键生效时就结束撤销计时。
        if (player.cancelSkip()) player.play()
        if (!repeated) previewSteps = 0
        if (precise || repeated) player.scrubbing(true)
        val delta = acceleratedDelta(dir)
        if (precise) {
            val target = ((previewTarget ?: player.currentPosition) + delta).coerceIn(0L, duration)
            previewTarget = target
            progress.preview = target.toFloat() / duration
            metaRow.alpha = 0f
            val chapter = chapterAt(target)
            thumbnailCaption.text = "${clock(target)}   按确认跳转" + if (chapter.isBlank()) "" else " · $chapter"
            thumbnail.visibility = View.GONE
            placePreview()
            thumbnails?.preview(target)
        } else {
            val base = quickTarget ?: player.currentPosition
            if (quickTarget == null || (base - quickBase) * dir <= 0) quickBase = base
            val target = (base + delta).coerceIn(0L, duration)
            quickTarget = target
            val difference = (target - quickBase) / 1000
            val label = if (difference > 0) "+$difference" else "$difference"
            showBanner("$label 秒\n${clock(target)} / ${clock(duration)}")
            handler.removeCallbacks(commitQuick)
            handler.postDelayed(commitQuick, 180)
        }
    }
    val corner = TextView(dialog.context).apply {
        font(14)
        setTextColor(Color.WHITE)
        setShadowLayer(5f, 0f, 2f, Color.BLACK)
    }
    root.addView(corner, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.TOP).apply {
        topMargin = dp(30); rightMargin = dp(TvDesign.SAFE_H)
    })
    fun collapse() {
        cancelPreview()
        controls.visibility = View.GONE
        info.visibility = View.GONE
        if (settings.getBoolean("hudFollow", true)) corner.visibility = View.GONE
    }
    backButton.setOnClickListener {
        handler.removeCallbacks(startOkLongPress)
        okDownHidden = false
        okLongPressActive = false
        touchLongPress = false
        player.setTempSpeed(null)
        cancelPreview()
        dialog.dismiss()
    }
    val hide = object : Runnable {
        override fun run() {
            if (!player.isPlaying || controls.visibility != View.VISIBLE || progress.hasFocus() || progress.isScrubbing) return
            if (root.hasWindowFocus()) {
                collapse()
            } else handler.postDelayed(this, 5000)
        }
    }
    fun scheduleHide() {
        handler.removeCallbacks(hide)
        handler.postDelayed(hide, settings.getInt("hudSeconds", 5) * 1000L)
    }
    controls.setOnClickListener { scheduleHide() }
    info.setOnClickListener { scheduleHide() }

    fun addBtn(container: LinearLayout, label: String, sizeDp: Int, primary: Boolean = false, marginLeft: Int = 0, marginRight: Int = 0, action: () -> Unit): PlaybackButton {
        val control = PlaybackButton(dialog.context, label).apply {
            id = View.generateViewId()
            nextFocusUpId = progress.id
            primaryCircle = primary
            expandable = container === rightButtons
            setOnClickListener {
                scheduleHide()
                action()
            }
            setOnFocusChangeListener { _, focused ->
                invalidate()
                if (!reducedMemory) {
                    val scale = if (focused) 1.06f else 1f
                    animate().scaleX(scale).scaleY(scale).setDuration(TvDesign.ANIM_FOCUS_MS.toLong()).start()
                }
                if (focused) scheduleHide()
            }
        }
        container.addView(control, LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
            leftMargin = dp(marginLeft)
            rightMargin = dp(marginRight)
        })
        return control
    }

    fun toggle() {
        if (player.playWhenReady) player.pause() else player.play()
    }

    val previous = addBtn(leftButtons, "上一集", 36, marginRight = 8) { openPanel("上一集") }
    previous.visibility = View.GONE
    val pause = addBtn(leftButtons, "暂停", 44, primary = true, action = ::toggle)
    progress.nextFocusDownId = pause.id
    val next = addBtn(leftButtons, "下一集", 36, marginLeft = 8) { openPanel("下一集") }
    next.visibility = View.GONE

    fun adjacent(before: Boolean, after: Boolean) {
        previous.visibility = if (before) View.VISIBLE else View.GONE
        next.visibility = if (after) View.VISIBLE else View.GONE
    }
    var listAction: String? = null
    fun showList() {
        val action = listAction ?: return
        collapse()
        openPanel(action)
    }
    val down = PlaybackButton(dialog.context, "下拉").apply {
        isFocusable = false
        setOnClickListener { showList() }
    }
    fun updateQueue(keys: List<String>) {
        if (queued) {
            val index = keys.indexOf(video.id)
            adjacent(index > 0, index >= 0 && index < keys.lastIndex)
        }
        listAction = when {
            video.seriesId != null -> "选集"
            keys.isNotEmpty() -> "浏览队列"
            else -> null
        }
        down.contentDescription = listAction
        down.visibility = if (listAction == null) View.GONE else View.VISIBLE
    }
    val actionLayer = FrameLayout(dialog.context)
    controls.addView(actionLayer)
    actionLayer.addView(actionRow, FrameLayout.LayoutParams(-1, -2))
    actionLayer.addView(down, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
    val rightActions = buildList {
        addAll(listOf("倍速", "字幕", "音轨"))
        if (server != null && video.sources.size > 1) add("资源")
        addAll(listOf("比例", "弹幕", "更多"))
    }
    for ((i, name) in rightActions.withIndex()) {
        addBtn(rightButtons, name, 38, marginLeft = if (i == 0) 0 else 8) { openPanel(if (name == "资源") "版本" else name) }
    }

    val method = when (stream.method) {
        "Local" -> "本地"
        "WebDAV" -> "WebDAV"
        "SMB" -> "SMB"
        "DirectPlay" -> "直放"
        "DirectStream" -> "直传"
        else -> "转码"
    }

    fun sampleNetSpeed() {
        val rxNow = android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid())
        val timeNow = android.os.SystemClock.elapsedRealtime()
        if (rxNow >= 0L && lastRxBytes >= 0L && rxNow >= lastRxBytes) {
            val dt = timeNow - lastRxAt
            if (dt >= 300L) {
                netSpeedBps = (rxNow - lastRxBytes) * 1000L / dt
                lastRxBytes = rxNow
                lastRxAt = timeNow
            }
        } else if (rxNow >= 0L) {
            lastRxBytes = rxNow
            lastRxAt = timeNow
        }
    }

    fun formatSpeed(bps: Long): String = if (bps >= 1024L * 1024L) {
        "%.1f MB/s".format(bps / (1024.0 * 1024.0))
    } else "${bps / 1024L} KB/s"

    val refreshBuffering = object : Runnable {
        override fun run() {
            if (bufferingOverlay.visibility != View.VISIBLE) return
            sampleNetSpeed()
            if (netSpeedBps > 0L) {
                bufferingSpeed.text = formatSpeed(netSpeedBps)
                bufferingSpeed.visibility = View.VISIBLE
            } else {
                bufferingSpeed.visibility = View.GONE
            }
            handler.postDelayed(this, 400)
        }
    }

    fun updateBuffering(active: Boolean) {
        val target = if (active) View.VISIBLE else View.GONE
        if (bufferingOverlay.visibility == target) return
        bufferingOverlay.visibility = target
        handler.removeCallbacks(refreshBuffering)
        if (active) {
            refreshBuffering.run()
        } else {
            bufferingSpeed.visibility = View.GONE
        }
    }

    val osd = TextView(dialog.context).apply {
        font(11)
        setTextColor(Color.WHITE)
        maxWidth = dp(475)
        maxLines = 9
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = TvDesign.roundedRect(0xCB090B10.toInt(), dp(9).toFloat())
    }
    root.addView(osd, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.TOP).apply {
        topMargin = dp(24); leftMargin = dp(TvDesign.SAFE_H)
    })
    val stats = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            val debug = settings.getBoolean("hudOsd", false)
            val follow = settings.getBoolean("hudFollow", true)
            val show = !simple && (!follow || controls.visibility == View.VISIBLE)
            val time = show && settings.getBoolean("hudClock", true)
            val network = show && settings.getBoolean("hudNetwork", false)
            if (network || debug) sampleNetSpeed()
            corner.visibility = if (time || network) View.VISIBLE else View.GONE
            if (time || network) corner.text = listOfNotNull(
                if (network) formatSpeed(netSpeedBps) else null,
                if (time) android.text.format.DateFormat.getTimeFormat(dialog.context).format(java.util.Date()) else null
            ).joinToString("    ")
            osd.visibility = if (debug) View.VISIBLE else View.GONE
            info.visibility = if (debug) View.GONE else controls.visibility
            if (debug) {
                val buffer = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0) / 1000
                osd.text = buildString {
                    appendLine("${player.active.name}   $method   缓冲 $buffer 秒   应用接收 ${formatSpeed(netSpeedBps)}")
                    append(player.active.osdInfo())
                }.trimEnd()
            }
            if (debug || time || network) handler.postDelayed(this, if (debug || network) 1000L else 5000L)
        }
    }
    val observer = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "hudOsd" || key == "hudHeat") handler.post(stats)
    }
    settings.registerOnSharedPreferenceChangeListener(observer)
    val refresh = object : Runnable {
        override fun run() {
            privacyBadge.visibility = if (privatePlayback) View.VISIBLE else View.GONE
            val duration = player.duration.takeIf { it > 0 } ?: video.durationMs
            val position = player.currentPosition
            if (duration > 0 && duration != lastChapterDuration) {
                lastChapterDuration = duration
                progress.chapterFractions = video.chapters.map { (it.startMs.toFloat() / duration).coerceIn(0f, 1f) }
            }
            progress.isEnabled = duration > 0 && player.isCurrentMediaItemSeekable
            if (!progress.isScrubbing) {
                if (duration > 0) {
                    progress.progress = (position * progress.max / duration).toInt()
                    progress.secondaryProgress = (player.bufferedPosition * progress.max / duration).toInt()
                }
                elapsed.text = clock(position)
            }
            remain.text = if (duration > 0) "−" + clock(duration - position) else "--:--"
            val heat = if (settings.getBoolean("hudHeat", true)) danmaku.heatmap(duration) else null
            if (heat != null && heat !== progress.heat) progress.heat = heat
            if (heat == null && progress.heat.isNotEmpty()) progress.heat = floatArrayOf()

            val labels = (listOf(player.active.name, method) + player.active.videoTags).take(5)
            val ch = chapterAt(previewTarget ?: position)
            specLine.text = buildString {
                append(labels.joinToString("   "))
                if (ch.isNotEmpty()) {
                    append("   ·   ")
                    append(ch)
                }
            }

            stateText.text = buildString {
                if (player.playbackState == Player.STATE_BUFFERING) {
                    append("缓冲中")
                    if (netSpeedBps > 0L) {
                        append("  ${formatSpeed(netSpeedBps)}")
                    }
                    append("   ")
                }
                append("${player.speed}×")
            }
            pause.symbol = if (player.playWhenReady) "暂停" else "播放"

            if (controls.visibility == View.VISIBLE) handler.postDelayed(this, 400)
        }
    }

    progress.onSeekStart = {
        if (player.cancelSkip()) player.play()
        cancelPreview()
        player.scrubbing(true)
        handler.removeCallbacks(hide)
    }
    progress.onSeekChanged = { value, user ->
        if (user) {
            val duration = player.duration.takeIf { it > 0 } ?: video.durationMs
            if (duration > 0) {
                val target = duration * value / progress.max
                elapsed.text = clock(target)
                remain.text = "−" + clock(duration - target)
                val ch = chapterAt(target)
                hint.text = if (ch.isNotEmpty()) "${clock(target)} · $ch" else "拖动至 ${clock(target)}"
                thumbnailCaption.text = hint.text
                thumbnails?.preview(target)
            }
        }
    }
    progress.onSeekStop = { value ->
        player.scrubbing(false)
        thumbnails?.clear()
        thumbnailCard.visibility = View.GONE
        val duration = player.duration.takeIf { it > 0 } ?: video.durationMs
        if (duration > 0 && value != null && player.isCurrentMediaItemSeekable) player.seekTo(duration * value / progress.max)
        hint.text = ""
        scheduleHide()
    }

    fun reveal() {
        if (quickTarget != null) {
            handler.removeCallbacks(commitQuick)
            commitQuick.run()
        }
        if (controls.visibility != View.VISIBLE) {
            controls.alpha = 0f
            controls.animate().alpha(1f).setDuration(160).start()
        }
        controls.visibility = View.VISIBLE
        info.visibility = View.VISIBLE
        stats.run()
        backButton.visibility = if (root.isInTouchMode) View.VISIBLE else View.GONE
        if (undo == null) skip.visibility = View.GONE
        if (!pause.isInTouchMode) pause.requestFocus()
        handler.removeCallbacks(refresh)
        refresh.run()
        scheduleHide()
    }

    val audioManager = dialog.context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    val swipeSlop = dp(18).coerceAtLeast(12)
    var downX = 0f
    var downY = 0f
    var gestureMode = 0
    var startPosition = 0L
    var startVolume = 0
    var startBrightness = 0.5f
    var dragTarget: Long? = null
    val detector = GestureDetector(dialog.context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (controls.visibility == View.VISIBLE) collapse() else reveal()
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            if (gestureMode == 0 && player.isPlaying) {
                touchLongPress = true
                player.setTempSpeed(player.longPressSpeed)
                showBanner("${player.longPressSpeed}×  ▸▸  松开恢复", autoHide = false)
            }
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val width = touchLayer.width.coerceAtLeast(1)
            val x = e.x
            when {
                x < width / 3f -> jump(-1)
                x > width * 2f / 3f -> jump(1)
                else -> {
                    toggle()
                    showBanner(if (player.playWhenReady) "继续播放" else "已暂停")
                }
            }
            return true
        }
    })
    touchLayer.setOnTouchListener { _, event ->
        detector.onTouchEvent(event)
        val width = touchLayer.width.coerceAtLeast(1)
        val height = touchLayer.height.coerceAtLeast(1)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                gestureMode = 0
                dragTarget = null
                startPosition = previewTarget ?: player.currentPosition
                startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                val attrBrightness = dialog.window?.attributes?.screenBrightness ?: -1f
                startBrightness = if (attrBrightness in 0f..1f) attrBrightness else 0.5f
            }
            MotionEvent.ACTION_MOVE -> {
                if (touchLongPress) return@setOnTouchListener true
                val dx = event.x - downX
                val dy = event.y - downY
                if (gestureMode == 0 && (abs(dx) > swipeSlop || abs(dy) > swipeSlop)) {
                    gestureMode = when {
                        abs(dx) > abs(dy) -> 1
                        downX < width / 2f -> 2
                        else -> 3
                    }
                    if (gestureMode == 1) {
                        if (player.cancelSkip()) player.play()
                        cancelPreview()
                    }
                }
                when (gestureMode) {
                    1 -> {
                        val duration = player.duration.takeIf { it > 0 } ?: video.durationMs
                        val delta = (dx / width * 120_000f).toLong()
                        val target = (startPosition + delta).coerceAtLeast(0).let {
                            if (duration > 0) minOf(it, duration) else it
                        }
                        dragTarget = target
                        player.scrubbing(true)
                        previewTarget = target
                                if (duration > 0) progress.progress = (target * progress.max / duration).toInt()
                        elapsed.text = clock(target)
                        val diffSec = (target - startPosition) / 1000
                        val sign = if (diffSec >= 0) "+${diffSec}s" else "${diffSec}s"
                        val totalText = if (duration > 0) " / ${clock(duration)}" else ""
                        showBanner("${clock(target)}$totalText（$sign）", autoHide = false)
                    }
                    2 -> {
                        val next = (startBrightness - dy / (height * 0.7f)).coerceIn(0.05f, 1f)
                        dialog.window?.let { window ->
                            window.attributes = window.attributes.apply { screenBrightness = next }
                        }
                        showBanner("亮度 ${(next * 100).toInt()}%", autoHide = false)
                    }
                    3 -> {
                        val next = (startVolume - (dy / (height * 0.7f) * maxVolume)).toInt().coerceIn(0, maxVolume)
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                        showBanner("音量 ${(next * 100 / maxVolume)}%", autoHide = false)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (touchLongPress) {
                    touchLongPress = false
                    player.setTempSpeed(null)
                    handler.removeCallbacks(hideBanner)
                    gestureBanner.visibility = View.GONE
                    gestureMode = 0
                    return@setOnTouchListener true
                }
                if (gestureMode == 1) {
                    player.scrubbing(false)
                    val target = dragTarget
                    dragTarget = null
                    previewTarget = null
                    if (event.actionMasked == MotionEvent.ACTION_UP && target != null && player.isCurrentMediaItemSeekable) {
                        player.seekTo(target)
                    }
                    handler.postDelayed(hideBanner, 500)
                } else if (gestureMode == 2 || gestureMode == 3) {
                    handler.postDelayed(hideBanner, 600)
                }
                gestureMode = 0
            }
        }
        true
    }

    fun resetHold() {
        handler.removeCallbacks(startOkLongPress)
        if (touchLongPress || okLongPressActive) {
            player.setTempSpeed(null)
            gestureBanner.visibility = View.GONE
        }
        okDownHidden = false
        okLongPressActive = false
        touchLongPress = false
    }
    val focusListener = if (android.os.Build.VERSION.SDK_INT >= 18) android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (!focused) {
            resetHold()
            cancelPreview()
        } else scheduleHide()
    } else null
    if (android.os.Build.VERSION.SDK_INT >= 18) root.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
    dialog.setOnKeyListener { _, key, event ->
        val shown = controls.visibility == View.VISIBLE
        val down = event.action == KeyEvent.ACTION_DOWN
        if (down) {
            scheduleHide()
            if (okDownHidden && key != KeyEvent.KEYCODE_DPAD_CENTER && key != KeyEvent.KEYCODE_ENTER &&
                key != KeyEvent.KEYCODE_NUMPAD_ENTER && key != KeyEvent.KEYCODE_BUTTON_A) resetHold()
            if (key != KeyEvent.KEYCODE_BACK && key != KeyEvent.KEYCODE_ESCAPE && key != KeyEvent.KEYCODE_BUTTON_B) lastBackAt = 0
            if (!root.isInTouchMode) backButton.visibility = View.GONE
        }
        when (key) {
            KeyEvent.KEYCODE_MENU -> {
                if (down && event.repeatCount == 0) { cancelPreview(); openPanel("更多") }
                true
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_B -> {
                if (!down) {
                    when {
                        previewTarget != null || (shown && progress.hasFocus()) -> {
                            cancelPreview()
                            pause.requestFocus()
                            scheduleHide()
                        }
                        shown -> collapse()
                        else -> {
                            val now = android.os.SystemClock.elapsedRealtime()
                            when {
                                !settings.getBoolean("confirmExit", true) -> dialog.dismiss()
                                now - lastBackAt <= 2500L -> dialog.dismiss()
                                else -> {
                                    lastBackAt = now
                                    showBanner("再按一次返回退出播放")
                                }
                            }
                        }
                    }
                }
                true
            }
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                if (down && event.repeatCount == 0) {
                    val duration = player.duration.takeIf { it > 0 } ?: video.durationMs
                    if (duration > 0 && player.isCurrentMediaItemSeekable) {
                        val digit = key - KeyEvent.KEYCODE_0
                        val target = duration * digit / 10
                        player.seekTo(target)
                        showBanner("跳转至 ${digit * 10}%（${clock(target)}）")
                    }
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (down && event.repeatCount == 0 && next.visibility == View.VISIBLE) next.performClick()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (down && event.repeatCount == 0 && previous.visibility == View.VISIBLE) previous.performClick()
                true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                if (down && event.repeatCount == 0) {
                    cancelPreview()
                    dialog.dismiss()
                }
                true
            }
            KeyEvent.KEYCODE_CAPTIONS -> {
                if (down && event.repeatCount == 0) openPanel("字幕")
                true
            }
            KeyEvent.KEYCODE_INFO -> {
                if (down && event.repeatCount == 0) openPanel("播放信息")
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (key == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || key == KeyEvent.KEYCODE_MEDIA_REWIND) {
                    if (down) {
                        cancelPreview()
                        jump(if (key == KeyEvent.KEYCODE_MEDIA_REWIND) -1 else 1, event.repeatCount > 0)
                    }
                } else if (down) {
                    when (key) {
                        KeyEvent.KEYCODE_MEDIA_PLAY -> player.play()
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> player.pause()
                        else -> if (event.repeatCount == 0) toggle()
                    }
                    reveal()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val isOk = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER ||
                    key == KeyEvent.KEYCODE_NUMPAD_ENTER || key == KeyEvent.KEYCODE_BUTTON_A
                val horizontal = key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT
                when {
                    isOk && undo != null -> {
                        if (!down && !event.isCanceled) skip.performClick()
                        true
                    }
                    isOk && shown && progress.hasFocus() -> {
                        if (down && event.repeatCount == 0) {
                            val target = previewTarget
                            cancelPreview()
                            if (target != null && player.isCurrentMediaItemSeekable) player.seekTo(target)
                            pause.requestFocus()
                        }
                        true
                    }
                    isOk && (!shown || okDownHidden) -> {
                        if (down && event.repeatCount == 0) {
                            okDownHidden = true
                            handler.postDelayed(startOkLongPress, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                        } else if (down && event.isLongPress && okDownHidden && !okLongPressActive) {
                            handler.removeCallbacks(startOkLongPress)
                            startOkLongPress.run()
                        } else if (!down) {
                            val short = okDownHidden && !okLongPressActive && !event.isCanceled &&
                                event.eventTime - event.downTime < android.view.ViewConfiguration.getLongPressTimeout()
                            resetHold()
                            if (short) {
                                if (skip.visibility == View.VISIBLE) skip.performClick() else {
                                    toggle()
                                    reveal()
                                }
                            }
                        }
                        true
                    }
                    horizontal && (!shown || progress.hasFocus()) -> {
                        if (down) jump(if (key == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1,
                            event.repeatCount > 0, precise = shown)
                        true
                    }
                    key == KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (down && event.repeatCount == 0) {
                            if (shown && progress.hasFocus()) {
                                cancelPreview()
                                pause.requestFocus()
                            } else showList()
                        }
                        true
                    }
                    key == KeyEvent.KEYCODE_DPAD_UP -> {
                        if (down && event.repeatCount == 0) {
                            if (!shown) reveal() else progress.requestFocus()
                        }
                        true
                    }
                    else -> false
                }
            }
            else -> false
        }
    }

    return PlayerControls(::reveal, ::adjacent, ::updateQueue, ::scheduleHide, { name, end ->
        if (undo == null) {
            skipEnd = end
            if (skip.text != name.orEmpty()) skip.text = name
            skip.visibility = if (name != null && controls.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        }
    }, ::performSkip, { undo != null }, ::updateBuffering, {
        handler.removeCallbacks(refresh)
        settings.unregisterOnSharedPreferenceChangeListener(observer)
        if (android.os.Build.VERSION.SDK_INT >= 18 && root.viewTreeObserver.isAlive) {
            root.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
        }
        artwork?.close()
        handler.removeCallbacksAndMessages(null)
        handler.removeCallbacks(hide)
        handler.removeCallbacks(hideBanner)
        handler.removeCallbacks(startOkLongPress)
        okDownHidden = false
        okLongPressActive = false
        touchLongPress = false
        player.setTempSpeed(null)
        cancelPreview()
        thumbnails?.close()
    })
}
