package com.coveplayer.client

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** 右侧悬浮菜单（API 17+ 兼容，不遮挡视频正中画面）。 */
internal class PlayerMenu(context: Context) : Dialog(context) {
    private class Page(val title: String, val rows: List<Pair<String, () -> Unit>>, var focus: Int)
    private val pages = mutableListOf<Page>()
    private val metrics = context.resources.displayMetrics
    private fun dp(value: Int) = TvDesign.virtualDp(context, value)
    private val columns = LinearLayout(context).apply {
        gravity = Gravity.END
        orientation = LinearLayout.HORIZONTAL
    }
    private var opening = false

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(true)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.24f)
            setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
            attributes = attributes.apply {
                x = dp(18)
                y = 0
            }
        }
        setContentView(columns)
        setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_MENU) {
                if (event.action == KeyEvent.ACTION_UP) dismiss()
                true
            } else if (key != KeyEvent.KEYCODE_BACK && key != KeyEvent.KEYCODE_DPAD_RIGHT) false
            else {
                if (event.action == KeyEvent.ACTION_UP) {
                    if (pages.size > 1) {
                        pages.removeAt(pages.lastIndex)
                        render()
                    } else if (key == KeyEvent.KEYCODE_BACK) dismiss()
                }
                true
            }
        }
    }

    fun push(title: String, rows: List<Pair<String, () -> Unit>>, index: Int?) {
        if (!opening) pages.clear()
        val selected = index ?: rows.indexOfFirst { it.first.startsWith("✓  ") || it.first.startsWith("✓ ") }
        pages.add(Page(title, rows, selected.coerceIn(rows.indices)))
        if (!isShowing) show()
        render()
    }

    private fun render() {
        columns.removeAllViews()
        val visible = pages.takeLast(1)
        val singleW = dp(312).coerceAtMost((metrics.widthPixels * 0.42f).toInt())
        val totalW = (singleW * visible.size).coerceAtMost((metrics.widthPixels * 0.72f).toInt())
        val colW = totalW / visible.size
        window?.setLayout(totalW, (metrics.heightPixels * 0.92f).toInt())
        for ((colIdx, page) in visible.withIndex()) {
            val active = page === pages.last()
            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(22), dp(18), dp(22))
            }
            val header = TextView(context).apply {
                text = if (active && pages.size > 1) "‹  ${page.title}" else page.title
                setTextColor(if (active) TvDesign.TEXT else TvDesign.TEXT_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(16).toFloat())
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(10), dp(4), dp(10), dp(14))
                if (active && pages.size > 1) {
                    setOnClickListener {
                        pages.removeAt(pages.lastIndex)
                        render()
                    }
                }
            }
            body.addView(header, LinearLayout.LayoutParams(-1, -2))

            page.rows.forEachIndexed { index, (raw, action) ->
                val checked = raw.startsWith("✓  ") || raw.startsWith("✓ ")
                val danger = TvDesign.isDangerLabel(raw)
                val clean = raw.removePrefix("✓  ").removePrefix("✓ ")
                val hasSplit = " · " in clean
                val mainText = if (hasSplit) clean.substringBefore(" · ") else clean
                val rightText = if (hasSplit) clean.substringAfter(" · ") else ""

                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(38)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    isFocusable = active
                }
                val titleView = TextView(context).apply {
                    text = mainText
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(13).toFloat())
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    if (checked) setTypeface(typeface, Typeface.BOLD)
                    row.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
                }
                val inlineToggle = mainText in listOf("播放信息 OSD", "显示弹幕", "弹幕热力图") && rightText in listOf("开", "关")
                val valueView = if (rightText.isNotEmpty()) TextView(context).apply {
                    text = rightText
                    if (inlineToggle) gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(11).toFloat())
                    maxWidth = dp(116)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(8), 0, 0, 0)
                    row.addView(this)
                } else null
                val checkView = if (checked) TextView(context).apply {
                    text = "✓"
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(13).toFloat())
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(dp(8), 0, 0, 0)
                    row.addView(this)
                } else null

                fun paint(focused: Boolean) {
                    val fill = when {
                        focused && danger -> TvDesign.DANGER_SURFACE_FOCUSED
                        focused -> Color.WHITE
                        !active && index == page.focus -> 0x1AFFFFFF
                        else -> Color.TRANSPARENT
                    }
                    val mainFg = when {
                        focused && danger -> TvDesign.ON_DANGER
                        focused -> 0xFF101012.toInt()
                        !active -> TvDesign.TEXT_MUTED
                        danger -> TvDesign.DANGER
                        else -> TvDesign.TEXT
                    }
                    val subFg = when {
                        focused && danger -> TvDesign.ON_DANGER
                        focused -> 0xB8101012.toInt()
                        !active -> TvDesign.TEXT_MUTED
                        danger -> TvDesign.DANGER
                        else -> TvDesign.TEXT_SECONDARY
                    }
                    row.background = TvDesign.roundedRect(
                        fill = fill,
                        radiusPx = dp(9).toFloat()
                    )
                    titleView.setTextColor(mainFg)
                    checkView?.setTextColor(mainFg)
                    if (inlineToggle && valueView != null) {
                        valueView.setPadding(dp(10), dp(2), dp(10), dp(2))
                        valueView.background = TvDesign.roundedRect(if (valueView.text == "开") 0xFF267B70.toInt() else 0xFF545861.toInt(), dp(12).toFloat())
                        valueView.setTextColor(Color.WHITE)
                    } else valueView?.setTextColor(subFg)
                }
                paint(false)
                if (active) {
                    row.setOnFocusChangeListener { _, focused ->
                        if (focused) page.focus = index
                        paint(focused)
                    }
                    row.setOnClickListener {
                        opening = true
                        try {
                            action()
                        } finally {
                            opening = false
                            if (pages.last() === page) {
                                if (inlineToggle && valueView != null && isShowing) {
                                    valueView.text = if (valueView.text == "开") "关" else "开"
                                    paint(row.isFocused)
                                } else dismiss()
                            }
                        }
                    }
                } else {
                    row.setOnClickListener {
                        while (pages.size > 1 && pages.last() !== page) pages.removeAt(pages.lastIndex)
                        render()
                    }
                }
                body.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) })
            }

            val wrapper = LinearLayout(context).apply {
                setPadding(0, dp(8), 0, dp(8))
                background = TvDesign.roundedRect(0xF217191F.toInt(), dp(18).toFloat())
            }
            val scroll = ScrollView(context).apply {
                isFocusable = false
                addView(body)
            }
            wrapper.addView(scroll, LinearLayout.LayoutParams(0, -1, 1f))
            columns.addView(wrapper, LinearLayout.LayoutParams(colW, -1))
            val target = body.getChildAt(page.focus + 1)
            if (active) target?.requestFocus()
            if (target != null) {
                scroll.post { scroll.scrollTo(0, (target.top - (scroll.height - target.height) / 2).coerceAtLeast(0)) }
            }
        }
        columns.translationX = dp(40).toFloat()
        columns.alpha = 0.7f
        columns.animate().translationX(0f).alpha(1f).setDuration(TvDesign.ANIM_PANEL_MS.toLong()).start()
    }
}
