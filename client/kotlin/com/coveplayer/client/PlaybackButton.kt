package com.coveplayer.client

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

internal class PlaybackButton(context: Context, label: String) : View(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.65f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val bars = intArrayOf(3, 7, 5, 8, 3)
    private val path = Path()
    private val box = RectF(3f, 5f, 21f, 19f)
    var expandable = false
    private var expansion = 0f
    private val expand = android.animation.ValueAnimator().apply {
        duration = 210L
        interpolator = android.view.animation.DecelerateInterpolator()
        addUpdateListener {
            expansion = it.animatedValue as Float
            requestLayout()
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!expandable) return
        expand.cancel()
        expand.setFloatValues(expansion, if (gainFocus) 1f else 0f)
        expand.start()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension((size * (1f + 1.23f * expansion)).toInt(), size)
    }

    override fun onDetachedFromWindow() {
        expand.cancel()
        super.onDetachedFromWindow()
    }

    var symbol = label
        set(value) {
            if (field == value) return
            field = value
            contentDescription = value
            invalidate()
        }
    var highlighted = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    var primaryCircle = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    init {
        contentDescription = label
        isFocusable = true
        setOnFocusChangeListener { _, focused ->
            animate().scaleX(if (focused) 1.08f else 1f).scaleY(if (focused) 1.08f else 1f)
                .setDuration(TvDesign.ANIM_FOCUS_MS.toLong()).start()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width * 40f / height
        canvas.scale(height / 40f, height / 40f)
        box.set(1f, 1f, w - 1f, 39f)
        val focused = isFocused
        // 圆形底与柔和描边（primaryCircle 用于左下大号纯白圆形播放键）
        ink.style = Paint.Style.FILL
        ink.color = when {
            focused -> 0xFFFFFFFF.toInt()
            primaryCircle -> 0xCCFFFFFF.toInt()
            highlighted -> TvDesign.SURFACE_SELECTED
            else -> TvDesign.SURFACE_GLASS
        }
        if (symbol != "下拉") canvas.drawRoundRect(box, 19f, 19f, ink)

        ink.style = Paint.Style.STROKE
        ink.strokeWidth = if (focused) 1.5f else 0.9f
        ink.color = when {
            focused -> 0xFFFFFFFF.toInt()
            primaryCircle -> 0x00000000
            highlighted -> 0x55FFFFFF
            else -> TvDesign.OUTLINE
        }
        if (ink.color != 0) if (symbol != "下拉") canvas.drawRoundRect(box, 19f, 19f, ink)

        ink.style = Paint.Style.FILL
        ink.strokeWidth = 1.65f
        ink.color = when {
            focused || primaryCircle -> TvDesign.ON_FOCUS
            else -> TvDesign.TEXT
        }
        if (expansion > 0f) {
            ink.textSize = 14.5f
            val alpha = ink.alpha
            ink.alpha = (alpha * ((expansion - 0.4f) / 0.6f).coerceIn(0f, 1f)).toInt()
            canvas.drawText(symbol, w - 26f, 20f - (ink.ascent() + ink.descent()) / 2, ink)
            ink.alpha = alpha
        }
        box.set(3f, 5f, 21f, 19f)
        canvas.translate(8f + 3f * expansion, 8f)
        fun line(x: Int, y: Int, end: Int, bottom: Int) =
            canvas.drawLine(x.toFloat(), y.toFloat(), end.toFloat(), bottom.toFloat(), ink)
        fun triangle(x: Float, direction: Float) {
            path.reset()
            path.moveTo(x, 5f)
            path.lineTo(x + direction * 11f, 12f)
            path.lineTo(x, 19f)
            path.close()
            canvas.drawPath(path, ink)
        }
        when (symbol) {
            "返回" -> {
                line(15, 5, 8, 12)
                line(8, 12, 15, 19)
            }
            "下拉" -> { line(5, 9, 12, 16); line(12, 16, 19, 9) }
            "比例" -> {
                ink.style = Paint.Style.STROKE
                canvas.drawRoundRect(box, 2f, 2f, ink)
                line(7, 12, 7, 9); line(7, 9, 10, 9)
                line(14, 15, 17, 15); line(17, 15, 17, 12)
            }
            "暂停" -> {
                canvas.drawRect(6.5f, 5f, 10f, 19f, ink)
                canvas.drawRect(14f, 5f, 17.5f, 19f, ink)
            }
            "播放" -> triangle(8.5f, 1f)
            "上一集" -> { triangle(18.5f, -1f); line(5, 5, 5, 19) }
            "下一集" -> { triangle(5.5f, 1f); line(19, 5, 19, 19) }
            "队列", "选集" -> for (y in 6..18 step 6) {
                canvas.drawCircle(4.5f, y.toFloat(), 1.25f, ink)
                line(9, y, 20, y)
            }
            "音轨" -> for ((index, h) in bars.withIndex()) {
                val x = 4 + index * 4
                line(x, 12 - h, x, 12 + h)
            }
            "字幕", "弹幕", "资源" -> {
                ink.style = Paint.Style.STROKE
                canvas.drawRoundRect(box, 3f, 3f, ink)
                when (symbol) {
                    "字幕" -> { line(6, 12, 18, 12); line(6, 15, 10, 15); line(13, 15, 18, 15) }
                    "弹幕" -> { line(6, 9, 13, 9); line(12, 12, 18, 12); line(7, 15, 11, 15) }
                    else -> line(12, 5, 12, 19)
                }
            }
            "倍速" -> {
                ink.style = Paint.Style.STROKE
                canvas.drawCircle(12f, 12f, 8.5f, ink)
                line(12, 12, 16, 8)
                line(12, 12, 9, 12)
            }
            "画质" -> {
                ink.style = Paint.Style.STROKE
                canvas.drawRoundRect(box, 2.5f, 2.5f, ink)
                ink.style = Paint.Style.FILL
                ink.textSize = 8f
                canvas.drawText("HD", 12f, 12f - (ink.ascent() + ink.descent()) / 2, ink)
            }
            "更多" -> for (x in 5..19 step 7) canvas.drawCircle(x.toFloat(), 12f, 1.85f, ink)
            else -> {
                ink.textSize = 9.5f
                canvas.drawText(symbol, 12f, 12f - (ink.ascent() + ink.descent()) / 2, ink)
            }
        }
    }
}
