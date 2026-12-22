package com.coveplayer.client

import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.coveplayer.tv.lite.R
import kotlin.math.roundToInt

private val liteToggleOnValues = setOf("开", "已开启", "已启用")
private val liteToggleOffValues = setOf("关", "已关闭", "已停用", "未启用")

/** Lite 版 CapyPlayer TV 风格无边框两栏设置页（API 17+ 兼容）。 */
internal fun MainActivity.showSettings(library: Library, groups: List<SettingsGroup>) {
    val categories = findViewById<LinearLayout>(R.id.settingsCategories)
    val options = findViewById<LinearLayout>(R.id.settings)
    val scroll = findViewById<ScrollView>(R.id.settingsOptionsScroll)
    val title = findViewById<TextView>(R.id.settingsTitle)
    categories.removeAllViews()
    options.removeAllViews()
    val sections = settingsSections(groups)
    val restored = sections.settingsSectionAt(library.actionIndex) ?: return
    val density = resources.displayMetrics.density
    fun dp(value: Int) = (value * density).roundToInt()
    fun textLabel(label: String, size: Float, color: Int = TvDesign.TEXT) = TextView(this).apply {
        text = label
        textSize = size
        setTextColor(color)
    }

    val categoryViews = mutableMapOf<SettingsSection, LinearLayout>()
    val categoryChecks = mutableMapOf<SettingsSection, TextView>()
    val categoryTexts = mutableMapOf<SettingsSection, TextView>()
    val rowViews = mutableMapOf<Int, View>()
    val lastOption = mutableMapOf(restored to library.actionIndex)
    var selected: SettingsSection? = null

    fun styleCategory(section: SettingsSection, focused: Boolean) {
        val isSelected = section == selected
        val view = categoryViews[section] ?: return
        val check = categoryChecks[section] ?: return
        val label = categoryTexts[section] ?: return
        view.background = TvDesign.roundedRect(
            fill = when {
                focused -> TvDesign.FOCUS_SURFACE
                isSelected -> 0x22FFFFFF
                else -> Color.TRANSPARENT
            },
            radiusPx = dp(20).toFloat()
        )
        val fg = when {
            focused -> TvDesign.ON_FOCUS
            isSelected -> TvDesign.TEXT
            else -> TvDesign.TEXT_SECONDARY
        }
        label.setTextColor(fg)
        label.setTypeface(null, if (focused || isSelected) Typeface.BOLD else Typeface.NORMAL)
        check.setTextColor(fg)
        check.visibility = if (focused || isSelected) View.VISIBLE else View.GONE
    }

    fun makeToggleView(checked: Boolean): View {
        val track = FrameLayout(this).apply {
            background = TvDesign.roundedRect(
                if (checked) TvDesign.FOCUS_SURFACE else 0x2EFFFFFF,
                dp(11).toFloat()
            )
        }
        val thumb = View(this).apply {
            background = TvDesign.roundedRect(
                if (checked) TvDesign.ON_FOCUS else 0xCCFFFFFF.toInt(),
                dp(9).toFloat()
            )
        }
        val lp = FrameLayout.LayoutParams(dp(18), dp(18), if (checked) Gravity.RIGHT or Gravity.CENTER_VERTICAL else Gravity.LEFT or Gravity.CENTER_VERTICAL).apply {
            setMargins(dp(2), 0, dp(2), 0)
        }
        track.addView(thumb, lp)
        return track
    }

    fun render(section: SettingsSection) {
        if (selected == section) return
        selected = section
        title.text = section.title
        for (key in categoryViews.keys) {
            styleCategory(key, categoryViews[key]?.isFocused == true)
        }
        scroll.scrollTo(0, 0)
        options.removeAllViews()
        rowViews.clear()
        val category = categoryViews.getValue(section)
        val selectedGroups = sections.getValue(section)
        var previous: View? = null
        for ((heading, entries) in selectedGroups) {
            if (selectedGroups.size > 1 && heading != section.title) {
                options.addView(textLabel(heading, 12f, TvDesign.TEXT_MUTED).apply {
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(12), dp(10), 0, dp(4))
                })
            }
            for (option in entries) {
                val danger = option.danger
                val isToggleOn = option.value in liteToggleOnValues
                val isToggle = (isToggleOn || option.value in liteToggleOffValues) && !danger
                val textBlock = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val titleView = textLabel(option.title, 15f, if (danger) TvDesign.DANGER else TvDesign.TEXT).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    if (danger) setTypeface(null, Typeface.BOLD)
                }
                textBlock.addView(titleView)
                if (option.value.isNotEmpty() && !isToggle) {
                    textBlock.addView(textLabel(
                        option.value, 12f,
                        if (danger) TvDesign.DANGER else TvDesign.TEXT_MUTED
                    ).apply {
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(2), 0, 0)
                    })
                }
                val trailing: View = if (isToggle) {
                    makeToggleView(isToggleOn)
                } else {
                    textLabel("›", 18f, if (danger) TvDesign.DANGER else TvDesign.TEXT_MUTED)
                }
                val trailingParams = if (isToggle) {
                    LinearLayout.LayoutParams(dp(40), dp(22)).apply { leftMargin = dp(12) }
                } else {
                    LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(12) }
                }

                val row = LinearLayout(this).apply {
                    id = View.generateViewId()
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(44)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    isFocusable = true
                    nextFocusLeftId = category.id
                    nextFocusRightId = id
                    addView(textBlock, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(trailing, trailingParams)

                    fun paintRow(focused: Boolean) {
                        background = TvDesign.roundedRect(
                            fill = when {
                                focused && danger -> TvDesign.DANGER_SURFACE
                                focused -> 0x17FFFFFF
                                else -> Color.TRANSPARENT
                            },
                            radiusPx = dp(22).toFloat()
                        )
                        val mainColor = when {
                            danger -> TvDesign.DANGER
                            focused -> Color.WHITE
                            else -> TvDesign.TEXT
                        }
                        titleView.setTextColor(mainColor)
                        if (!isToggle && trailing is TextView) {
                            trailing.setTextColor(if (focused) mainColor else if (danger) TvDesign.DANGER else TvDesign.TEXT_MUTED)
                        }
                    }
                    paintRow(false)
                    setOnFocusChangeListener { _, focused ->
                        paintRow(focused)
                        if (focused) {
                            lastOption[section] = option.index
                            library.actionIndex = option.index
                            category.nextFocusRightId = id
                        }
                    }
                    setOnClickListener {
                        lastOption[section] = option.index
                        library.actionIndex = option.index
                        option.action()
                    }
                }
                previous?.nextFocusDownId = row.id
                previous?.let { row.nextFocusUpId = it.id }
                previous = row
                rowViews[option.index] = row
                options.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) })
            }
        }
        category.nextFocusRightId = (rowViews[lastOption[section]] ?: rowViews.values.first()).id
    }

    var previousCategory: View? = null
    for (section in sections.keys) {
        val label = textLabel(section.title, 14f, TvDesign.TEXT_SECONDARY).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val check = textLabel("✓", 13f, TvDesign.TEXT).apply {
            setTypeface(null, Typeface.BOLD)
            visibility = View.GONE
        }
        val row = LinearLayout(this).apply {
            id = View.generateViewId()
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            isFocusable = true
            addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            addView(check, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
            setOnFocusChangeListener { _, focused ->
                if (focused) {
                    library.actionIndex = section.focusIndex
                    render(section)
                }
                styleCategory(section, focused)
            }
            setOnClickListener {
                val wasSelected = selected == section
                render(section)
                library.actionIndex = section.focusIndex
                if (wasSelected && !isInTouchMode) options.findViewById<View>(nextFocusRightId)?.requestFocus()
            }
        }
        previousCategory?.nextFocusDownId = row.id
        previousCategory?.let { row.nextFocusUpId = it.id }
        previousCategory = row
        categoryViews[section] = row
        categoryChecks[section] = check
        categoryTexts[section] = label
        categories.addView(row, LinearLayout.LayoutParams(-1, dp(38)).apply { bottomMargin = dp(3) })
        styleCategory(section, false)
    }
    render(restored)
    val initial = rowViews[library.actionIndex] ?: categoryViews.getValue(restored)
    if (!initial.isInTouchMode) initial.requestFocus()
}
