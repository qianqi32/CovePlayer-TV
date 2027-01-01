package com.coveplayer.client

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.CountDownTimer
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 统一 TV 弹窗与面板系统（API 17+ 兼容），现代版与 Lite 版共享。
 * 拆分为：选择面板、确认面板、输入面板、信息面板，统一圆角、层级、描边、焦点与危险态。
 */
internal object TvDialogs {
    fun showSelectionPanel(
        activity: Activity,
        title: String,
        options: List<Pair<String, () -> Unit>>,
        side: Boolean = false,
        reduceEffects: Boolean = false,
        description: String? = null,
        status: TextView? = null,
        qr: ImageView? = null,
        countdown: (() -> Unit)? = null,
        focusIndex: Int? = null,
        onDismiss: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null,
        isActive: () -> Boolean = { true }
    ): Dialog = buildPanelDialog(
        activity = activity,
        title = title,
        options = options,
        side = side,
        reduceEffects = reduceEffects,
        description = description,
        input = null,
        status = status,
        qr = qr,
        countdown = countdown,
        focusIndex = focusIndex,
        horizontalActions = false,
        dangerPrimary = false,
        structuredInfo = description != null && qr == null && countdown == null,
        onDismiss = onDismiss,
        onCancel = onCancel,
        isActive = isActive
    )

    fun showConfirmPanel(
        activity: Activity,
        title: String,
        message: String,
        confirmLabel: String,
        cancelLabel: String = "取消",
        danger: Boolean = false,
        reduceEffects: Boolean = false,
        onConfirm: () -> Unit,
        onCancel: (() -> Unit)? = null
    ): Dialog = buildPanelDialog(
        activity = activity,
        title = title,
        options = listOf(cancelLabel to { onCancel?.invoke() }, confirmLabel to onConfirm),
        side = false,
        reduceEffects = reduceEffects,
        description = message,
        input = null,
        qr = null,
        countdown = null,
        focusIndex = 0,
        horizontalActions = true,
        dangerPrimary = danger,
        structuredInfo = false,
        onDismiss = null,
        onCancel = onCancel,
        isActive = { true }
    )

    fun showInputPanel(
        activity: Activity,
        title: String,
        input: EditText,
        options: List<Pair<String, () -> Unit>>,
        side: Boolean = false,
        reduceEffects: Boolean = false,
        description: String? = null,
        onDismiss: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ): Dialog = buildPanelDialog(
        activity = activity,
        title = title,
        options = options,
        side = side,
        reduceEffects = reduceEffects,
        description = description,
        input = input,
        qr = null,
        countdown = null,
        focusIndex = null,
        horizontalActions = options.size == 2 && description == null,
        dangerPrimary = false,
        structuredInfo = false,
        onDismiss = onDismiss,
        onCancel = onCancel,
        isActive = { true }
    )

    fun showInfoPanel(
        activity: Activity,
        title: String,
        text: String,
        side: Boolean = false,
        reduceEffects: Boolean = false,
        closeLabel: String = "关闭"
    ): Dialog = buildPanelDialog(
        activity = activity,
        title = title,
        options = listOf(closeLabel to {}),
        side = side,
        reduceEffects = reduceEffects,
        description = text,
        input = null,
        qr = null,
        countdown = null,
        focusIndex = 0,
        horizontalActions = false,
        dangerPrimary = false,
        structuredInfo = true,
        onDismiss = null,
        onCancel = null,
        isActive = { true }
    )

    private fun buildPanelDialog(
        activity: Activity,
        title: String,
        options: List<Pair<String, () -> Unit>>,
        side: Boolean,
        reduceEffects: Boolean,
        description: String?,
        input: EditText?,
        status: TextView? = null,
        qr: ImageView?,
        countdown: (() -> Unit)?,
        focusIndex: Int?,
        horizontalActions: Boolean,
        dangerPrimary: Boolean,
        structuredInfo: Boolean,
        onDismiss: (() -> Unit)?,
        onCancel: (() -> Unit)?,
        isActive: () -> Boolean
    ): Dialog {
        fun dp(value: Int) = TvDesign.virtualDp(activity, value)
        fun TextView.spFont(value: Int) = setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(value).toFloat())
        val metrics = activity.resources.displayMetrics
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)
        val panelRadius = if (side) 0f else dp(24).toFloat()
        dialog.window?.apply {
            setBackgroundDrawable(
                TvDesign.roundedRect(
                    fill = 0xF21B1C20.toInt(),
                    radiusPx = panelRadius,
                    strokePx = if (side) 0 else dp(1).coerceAtLeast(1),
                    strokeColor = 0x38FFFFFF
                )
            )
            setDimAmount(if (side) 0.24f else 0.48f)
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        val titleView = TextView(activity).apply {
            text = title
            spFont(if (structuredInfo || horizontalActions) 16 else 14)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (structuredInfo || horizontalActions) TvDesign.TEXT else TvDesign.TEXT_SECONDARY)
            setPadding(dp(12), dp(2), dp(12), dp(8))
        }
        root.addView(titleView)

        if (!horizontalActions && !structuredInfo && input == null && qr == null) {
            root.addView(View(activity).apply {
                setBackgroundColor(0x1CFFFFFF)
            }, LinearLayout.LayoutParams(-1, 1).apply {
                leftMargin = dp(10)
                rightMargin = dp(10)
                bottomMargin = dp(6)
            })
        }

        val contentScroll = ScrollView(activity).apply {
            isFocusable = false
            isFillViewport = false
        }
        val contentBody = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        contentScroll.addView(contentBody)

        if (input != null) {
            input.setTextColor(TvDesign.TEXT)
            input.setHintTextColor(TvDesign.TEXT_MUTED)
            input.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(14).toFloat())
            input.setPadding(dp(16), dp(10), dp(16), dp(10))
            fun styleInput(focused: Boolean) {
                input.background = TvDesign.roundedRect(
                    fill = if (focused) 0x2EFFFFFF else 0x1EFFFFFF,
                    radiusPx = dp(20).toFloat(),
                    strokePx = if (focused) dp(1).coerceAtLeast(1) else 0,
                    strokeColor = Color.WHITE
                )
            }
            styleInput(false)
            input.setOnFocusChangeListener { _, focused -> styleInput(focused) }
            contentBody.addView(input, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }

        if (description != null) {
            val infoView = buildInfoView(activity, description, structuredInfo, ::dp)
            contentBody.addView(infoView, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }

        if (status != null) contentBody.addView(status, -1, -2)
        if (qr != null) {
            val qrCard = LinearLayout(activity).apply {
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = TvDesign.roundedRect(Color.WHITE, dp(TvDesign.RADIUS_MD).toFloat())
                addView(qr, LinearLayout.LayoutParams(dp(190), dp(190)))
            }
            contentBody.addView(qrCard, LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            })
        }

        val actionViews = mutableListOf<View>()
        if (horizontalActions && options.isNotEmpty()) {
            // 底部固定双按钮（取消 + 确认 / 危险确认）
            root.addView(contentScroll, LinearLayout.LayoutParams(-1, 0, 1f))
            val bar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(10), 0, 0)
            }
            options.forEachIndexed { index, (label, action) ->
                val isPrimaryAction = index == options.lastIndex
                val isDanger = (dangerPrimary && isPrimaryAction) || TvDesign.isDangerLabel(label)
                val btn = buildOptionButton(
                    activity, label, isDanger, isPrimaryAction && !isDanger,
                    checked = false, compact = true, dp = ::dp
                ) {
                    dialog.dismiss()
                    action()
                }
                actionViews.add(btn)
                bar.addView(btn, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (index > 0) leftMargin = dp(10)
                })
            }
            root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        } else {
            // 选项列表 + 内容滚区
            val hasTopInfo = description != null || input != null || qr != null
            if (hasTopInfo && options.size == 1 && structuredInfo) {
                // 纯信息面板：可滚信息区在上，固定「关闭」按钮在下，避免盲滚找不到关闭按钮
                contentScroll.isFocusable = true
                contentScroll.setPadding(dp(2), dp(2), dp(2), dp(2))
                contentScroll.setOnFocusChangeListener { v, focused ->
                    v.background = if (focused) TvDesign.roundedRect(
                        Color.TRANSPARENT, dp(TvDesign.RADIUS_MD).toFloat(),
                        dp(1).coerceAtLeast(1), TvDesign.OUTLINE_FOCUSED
                    ) else null
                }
                root.addView(contentScroll, LinearLayout.LayoutParams(-1, 0, 1f))
                val (label, action) = options.first()
                val closeBtn = buildOptionButton(
                    activity, label, danger = false, primary = false, checked = false, compact = true, dp = ::dp
                ) {
                    dialog.dismiss()
                    action()
                }
                actionViews.add(closeBtn)
                root.addView(closeBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            } else {
                options.forEach { (raw, action) ->
                    val checked = raw.startsWith("✓  ") || raw.startsWith("✓ ")
                    val danger = TvDesign.isDangerLabel(raw)
                    val btn = buildOptionButton(
                        activity, raw, danger = danger, primary = false, checked = checked, compact = false, dp = ::dp
                    ) {
                        dialog.dismiss()
                        action()
                    }
                    actionViews.add(btn)
                    contentBody.addView(btn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) })
                }
                root.addView(contentScroll, LinearLayout.LayoutParams(-1, -2))
            }
        }

        val timer = countdown?.let { playNext ->
            object : CountDownTimer(5000, 1000) {
                override fun onTick(remaining: Long) {
                    titleView.text = "${(remaining + 999) / 1000} 秒后播放 · $title"
                }

                override fun onFinish() {
                    if (!isActive() || !dialog.isShowing) return
                    dialog.dismiss()
                    playNext()
                }
            }
        }

        dialog.setOnDismissListener {
            timer?.cancel()
            onDismiss?.invoke()
        }
        dialog.setOnCancelListener { onCancel?.invoke() }
        dialog.setContentView(root)
        if (qr != null) dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        timer?.start()

        val maxDialogHeight = (metrics.heightPixels * if (side) 1f else 0.84f).toInt()
        if (side) {
            val panelWidth = (metrics.widthPixels * if (description != null) 0.48f else 0.36f).toInt()
            dialog.window?.apply {
                setGravity(Gravity.END)
                setLayout(panelWidth, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            if (!reduceEffects) {
                root.translationX = panelWidth.toFloat()
                root.animate().translationX(0f).setDuration(TvDesign.ANIM_PANEL_MS.toLong()).start()
            }
        } else {
            val targetWidth = minOf(
                dp(if (structuredInfo || (description != null && description.length > 90)) 480 else 356),
                metrics.widthPixels - dp(56)
            )
            dialog.window?.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            root.post {
                if (dialog.isShowing && root.height > maxDialogHeight) {
                    dialog.window?.setLayout(targetWidth, maxDialogHeight)
                }
            }
            if (!reduceEffects) {
                root.alpha = 0f
                root.scaleX = 0.96f
                root.scaleY = 0.96f
                root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(TvDesign.ANIM_PANEL_MS.toLong()).start()
            }
        }

        when {
            input != null -> input.requestFocus()
            actionViews.isNotEmpty() -> {
                val targetIndex = focusIndex?.coerceIn(actionViews.indices)
                    ?: options.indexOfFirst { it.first.startsWith("✓  ") || it.first.startsWith("✓ ") }.coerceAtLeast(0)
                val target = actionViews[targetIndex]
                target.requestFocusFromTouch()
                contentScroll.post {
                    if (dialog.isShowing && target.parent === contentBody) {
                        if (!root.hasFocus()) target.requestFocusFromTouch()
                        val scrollTo = (target.top - (contentScroll.height - target.height) / 2).coerceAtLeast(0)
                        contentScroll.scrollTo(0, scrollTo)
                    }
                }
            }
        }
        return dialog
    }

    private fun buildOptionButton(
        activity: Activity,
        raw: String,
        danger: Boolean,
        primary: Boolean,
        checked: Boolean,
        compact: Boolean,
        dp: (Int) -> Int,
        onClick: () -> Unit
    ): View {
        val clean = raw.removePrefix("✓  ").removePrefix("✓ ")
        val hasSplit = !compact && " · " in clean
        val mainText = if (hasSplit) clean.substringBefore(" · ") else clean
        val rightText = if (hasSplit) clean.substringAfter(" · ") else ""

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (compact) 38 else 40)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            isFocusable = true
        }
        val titleView = TextView(activity).apply {
            text = mainText
            setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(14).toFloat())
            maxLines = if (compact) 1 else 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = if (compact) Gravity.CENTER else Gravity.START
            if (primary || checked) setTypeface(typeface, Typeface.BOLD)
            row.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val valueView = if (rightText.isNotEmpty()) TextView(activity).apply {
            text = rightText
            setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(12).toFloat())
            maxWidth = dp(156)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, 0, 0)
            row.addView(this)
        } else null
        val checkView = if (checked) TextView(activity).apply {
            text = "✓"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(13).toFloat())
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), 0, 0, 0)
            row.addView(this)
        } else null

        fun applyVisual(focused: Boolean) {
            val fill = when {
                focused && danger -> TvDesign.DANGER_SURFACE_FOCUSED
                focused -> Color.WHITE
                compact && danger -> 0x30FF453A
                compact && primary -> 0x2EFFFFFF
                compact -> 0x22FFFFFF
                else -> Color.TRANSPARENT
            }
            val mainFg = when {
                focused && danger -> TvDesign.ON_DANGER
                focused -> 0xFF101012.toInt()
                danger -> TvDesign.DANGER
                else -> TvDesign.TEXT
            }
            val subFg = when {
                focused && danger -> TvDesign.ON_DANGER
                focused -> 0xB8101012.toInt()
                danger -> TvDesign.DANGER
                else -> TvDesign.TEXT_MUTED
            }
            row.background = TvDesign.roundedRect(
                fill = fill,
                radiusPx = dp(22).toFloat()
            )
            titleView.setTextColor(mainFg)
            checkView?.setTextColor(mainFg)
            valueView?.setTextColor(subFg)
        }
        applyVisual(false)
        row.setOnFocusChangeListener { _, focused -> applyVisual(focused) }
        row.setOnClickListener { onClick() }
        return row
    }

    /** 将信息文本智能渲染为分组标题 + 键值卡片，普通大段说明保持清晰段落排版。 */
    private fun buildInfoView(activity: Activity, text: String, structured: Boolean, dp: (Int) -> Int): View {
        val lines = text.lines()
        val hasPairs = structured && lines.any { it.contains("\t") || it.contains("   ") }
        if (!hasPairs) {
            return TextView(activity).apply {
                this.text = text.trim()
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(13).toFloat())
                setTextColor(TvDesign.TEXT_SECONDARY)
                setLineSpacing(dp(4).toFloat(), 1f)
                setPadding(dp(12), dp(4), dp(12), dp(10))
            }
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        var currentCard: LinearLayout? = null
        fun ensureCard(): LinearLayout {
            currentCard?.let { return it }
            return LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = TvDesign.roundedRect(
                    TvDesign.OVERLAY_ELEVATED, dp(TvDesign.RADIUS_MD).toFloat(),
                    dp(1).coerceAtLeast(1), TvDesign.OUTLINE_SUBTLE
                )
            }.also {
                currentCard = it
                container.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
        }
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) {
                currentCard = null
                continue
            }
            val splitPair = when {
                "\t" in line -> line.substringBefore("\t").trim() to line.substringAfter("\t").trim()
                "   " in line -> line.substringBefore("   ").trim() to line.substringAfter("   ").trim()
                else -> null
            }
            if (splitPair != null && splitPair.first.isNotEmpty() && splitPair.second.isNotEmpty()) {
                val card = ensureCard()
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(3), 0, dp(3))
                }
                row.addView(TextView(activity).apply {
                    this.text = splitPair.first
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(12).toFloat())
                    setTextColor(TvDesign.TEXT_MUTED)
                    maxWidth = dp(120)
                }, LinearLayout.LayoutParams(dp(106), -2))
                row.addView(TextView(activity).apply {
                    this.text = splitPair.second
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(12).toFloat())
                    setTextColor(TvDesign.TEXT)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                card.addView(row)
            } else if (line.length <= 16 && !line.endsWith("。") && !line.endsWith(".")) {
                currentCard = null
                container.addView(TextView(activity).apply {
                    this.text = line
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(12).toFloat())
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(TvDesign.TEXT_SECONDARY)
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                })
            } else {
                val card = ensureCard()
                card.addView(TextView(activity).apply {
                    this.text = line
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(12).toFloat())
                    setTextColor(TvDesign.TEXT_SECONDARY)
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(2), 0, dp(2))
                })
            }
        }
        return container
    }
}
