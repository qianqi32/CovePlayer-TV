package com.coveplayer.client

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.widget.*
import com.coveplayer.core.Server

internal val com.coveplayer.core.Video.episodeTitle: String
    get() = title.removePrefix("$seriesName · ").removePrefix("S${seasonNumber}E$episodeNumber · ")

internal class StripItem(val id: String, val title: String, val image: String = "",
                        val label: String = "", val progress: Float = 0f)

internal class PlayerStrip(context: Context, server: Server?, current: String,
                          title: String, items: List<StripItem>, previous: (() -> Unit)?,
                          next: (() -> Unit)?, ranges: (() -> Unit)?, up: () -> Unit,
                          play: (String) -> Unit) : Dialog(context) {
    private val artwork = server?.let { PlayerArtwork(it) }
    private val visibleImages = mutableSetOf<ImageView>()
    private fun dp(n: Int) = TvDesign.virtualDp(context, n)
    private fun label(value: String, size: Int) = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(size).toFloat())
        setTextColor(Color.WHITE)
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(true)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0f)
            setGravity(Gravity.BOTTOM)
        }
        val panel = LinearLayout(context).apply {
            alpha = 0f
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0, 0xC6101218.toInt(), 0xFB090B0F.toInt()))
            setPadding(0, dp(62), 0, dp(24))
        }
        val heading = label(title, 18)
        panel.addView(heading, LinearLayout.LayoutParams(-1, -2).apply { leftMargin = dp(TvDesign.SAFE_H) })
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(TvDesign.SAFE_H), dp(14), dp(TvDesign.SAFE_H), dp(10))
        }
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            addView(row)
        }
        panel.addView(scroll)
        val selected = items.indexOfFirst { it.id == current }.coerceAtLeast(0)
        val images = mutableMapOf<View, Pair<ImageView, String>>()
        fun loadVisible() {
            if (!isShowing || artwork == null) return
            val start = scroll.scrollX - dp(220)
            val end = scroll.scrollX + scroll.width + dp(220)
            for ((card, pair) in images) {
                val (image, url) = pair
                if (card.right >= start && card.left <= end) {
                    if (visibleImages.add(image)) artwork.load(image, url, dp(192))
                } else if (visibleImages.remove(image)) artwork.clear(image)
            }
        }
        scroll.viewTreeObserver.addOnScrollChangedListener { loadVisible() }
        fun page(text: String, action: (() -> Unit)?) {
            if (action == null) return
            row.addView(label(text, 14).apply {
                gravity = Gravity.CENTER
                isFocusable = true
                setTextColor(Color.WHITE)
                setOnFocusChangeListener { _, focused ->
                    background = TvDesign.roundedRect(if (focused) Color.WHITE else 0x30FFFFFF, dp(12).toFloat())
                    setTextColor(if (focused) Color.BLACK else Color.WHITE)
                }
                setOnClickListener { dismiss(); action() }
            }, LinearLayout.LayoutParams(dp(92), dp(64)))
        }
        page("选择区间", ranges)
        page("上一页", previous)
        val first = row.childCount
        items.forEach { item ->
            val active = item.id == current
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                isFocusable = true
                setPadding(dp(4), dp(4), dp(4), dp(5))
            }
            val frame = FrameLayout(context).apply {
                background = TvDesign.roundedRect(0xFF272D38.toInt(), dp(9).toFloat())
                if (android.os.Build.VERSION.SDK_INT >= 21) clipToOutline = true
            }
            val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            frame.addView(image, FrameLayout.LayoutParams(-1, -1))
            frame.addView(label(item.title, 15).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), 0, dp(8), 0)
                setTextColor(TvDesign.TEXT_SECONDARY)
            }, 0, FrameLayout.LayoutParams(-1, -1))
            if (item.image.isNotBlank()) images[card] = image to item.image
            val badge = listOfNotNull("正在播放".takeIf { active }, item.label.takeIf { it.isNotBlank() }).joinToString("  ")
            if (badge.isNotEmpty()) frame.addView(label(badge, 12).apply {
                setPadding(dp(7),dp(3),dp(7),dp(3))
                if (active) setTextColor(TvDesign.ON_PRIMARY)
                background = TvDesign.roundedRect(if (active) TvDesign.PRIMARY else 0xB0000000.toInt(), dp(6).toFloat())
            }, FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM or Gravity.START).apply { leftMargin = dp(7); bottomMargin = dp(8) })
            if (item.progress > 0f) frame.addView(View(context).apply { setBackgroundColor(TvDesign.PRIMARY_STRONG) },
                FrameLayout.LayoutParams((dp(192) * item.progress.coerceAtMost(1f)).toInt(), dp(3), Gravity.BOTTOM))
            card.addView(frame, LinearLayout.LayoutParams(dp(192), dp(108)))
            card.addView(label(item.title, 14).apply { setPadding(dp(4),dp(6),dp(4),0) }, LinearLayout.LayoutParams(-1,-2))
            card.setOnFocusChangeListener { _, focused ->
                card.background = if (focused) TvDesign.roundedRect(0x20FFFFFF, dp(13).toFloat(), dp(2), Color.WHITE) else null
                val scale = if (focused) 1.035f else 1f
                card.animate().scaleX(scale).scaleY(scale).setDuration(150).start()
                if (focused) scroll.smoothScrollTo(card.left - (scroll.width - card.width) / 2, 0)
            }
            card.setOnClickListener { dismiss(); if (!active) play(item.id) }
            row.addView(card, LinearLayout.LayoutParams(-2,-2).apply { rightMargin = dp(10) })
        }
        page("下一页", next)
        setContentView(panel)
        window?.setLayout(-1,-2)
        setOnShowListener {
            panel.animate().alpha(1f).setDuration(160).start()
            scroll.post {
                val target = row.getChildAt(first + selected) ?: return@post
                target.requestFocus()
                scroll.scrollTo(target.left - (scroll.width - target.width) / 2, 0)
                loadVisible()
            }
        }
        setOnKeyListener { _, key, event ->
            if (key != KeyEvent.KEYCODE_DPAD_UP) false else {
                if (event.action == KeyEvent.ACTION_UP) { dismiss(); up() }
                true
            }
        }
    }

    override fun onStop() {
        visibleImages.forEach { artwork?.clear(it) }
        visibleImages.clear()
        artwork?.close()
        super.onStop()
    }
}
