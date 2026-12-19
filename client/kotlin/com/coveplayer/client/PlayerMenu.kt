package com.coveplayer.client

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal class PlayerMenu(context: Context) : Dialog(context) {
    private class Page(val title: String, val rows: List<Pair<String, () -> Unit>>, var focus: Int)
    private val pages = mutableListOf<Page>()
    private val metrics = context.resources.displayMetrics
    private fun dp(value: Int) = (metrics.widthPixels * value / 960f).toInt()
    private val columns = LinearLayout(context).apply { gravity = Gravity.BOTTOM or Gravity.END }
    private var opening = false

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.12f)
            setGravity(Gravity.BOTTOM or Gravity.END)
            attributes = attributes.apply {
                x = dp(32)
                y = minOf(dp(136), metrics.heightPixels / 4)
            }
        }
        setContentView(columns)
        setOnKeyListener { _, key, event ->
            if (key != KeyEvent.KEYCODE_BACK && key != KeyEvent.KEYCODE_DPAD_RIGHT) false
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
        val selected = index ?: rows.indexOfFirst { it.first.startsWith("✓  ") }
        pages.add(Page(title, rows, selected.coerceIn(rows.indices)))
        if (!isShowing) show()
        render()
    }

    private fun render() {
        columns.removeAllViews()
        val visible = pages.takeLast(2).asReversed()
        window?.setLayout(dp(304) * visible.size, -2)
        for (page in visible) {
            val active = page === pages.last()
            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            fun row(label: String) = TextView(context).apply {
                text = label
                setTextColor(-1)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(14).toFloat())
                setPadding(dp(12), dp(10), dp(12), dp(10))
                body.addView(this, LinearLayout.LayoutParams(-1, -2))
            }
            row(page.title).apply {
                setTextColor(0xFFB9C8D7.toInt())
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            page.rows.forEachIndexed { index, (label, action) ->
                row(label).apply {
                    isFocusable = active
                    val fill = GradientDrawable().apply { cornerRadius = dp(9).toFloat() }
                    background = fill
                    if (active) {
                        setOnFocusChangeListener { _, focused ->
                            if (focused) page.focus = index
                            fill.setColor(if (focused) -1 else Color.TRANSPARENT)
                            setTextColor(if (focused) 0xFF10151B.toInt() else -1)
                        }
                        setOnClickListener {
                            opening = true
                            try {
                                action()
                            } finally {
                                opening = false
                                if (pages.last() === page) dismiss()
                            }
                        }
                    } else if (index == page.focus) fill.setColor(0x35FFFFFF)
                }
            }
            val scroll = object : ScrollView(context) {
                override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                    val maxHeight = minOf(metrics.heightPixels * 2 / 3, MeasureSpec.getSize(heightSpec))
                    super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST))
                }
            }.apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(0xEE15191F.toInt())
                }
                isFocusable = false
                addView(body)
            }
            val target = body.getChildAt(page.focus + 1)
            columns.addView(scroll, LinearLayout.LayoutParams(dp(296), -2).apply { leftMargin = dp(8) })
            if (active) target.requestFocus()
            scroll.post { scroll.scrollTo(0, (target.top - (scroll.height - target.height) / 2).coerceAtLeast(0)) }
        }
    }
}
