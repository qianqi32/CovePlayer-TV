package com.coveplayer.client

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kotlin.math.sin

/**
 * 极简影院风纯白弧形加载动画（API 17+ 原生 Canvas 实现）。
 * 仅在可见且附着到窗口时请求下一帧重绘，隐藏时零 CPU 开销。
 */
internal class TvLoadingSpinner(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * density
        color = 0x22FFFFFF
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.8f * density
        color = 0xFFFFFFFF.toInt()
    }
    private val bounds = RectF()
    private var attached = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        if (visibility == VISIBLE) postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        attached = false
        super.onDetachedFromWindow()
    }

    override fun setVisibility(visibility: Int) {
        val changed = this.visibility != visibility
        super.setVisibility(visibility)
        if (changed && visibility == VISIBLE && attached) {
            postInvalidateOnAnimation()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val inset = 2.8f * density * 0.5f + 1f
        bounds.set(inset, inset, w - inset, h - inset)
    }

    override fun onDraw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val t = SystemClock.uptimeMillis()
        val rotation = (t % 1100L) / 1100f * 360f
        val phase = (t % 1600L) / 1600.0 * Math.PI * 2.0
        val sweep = 146.5f + 98.5f * sin(phase).toFloat() // 48° ~ 245°
        canvas.drawOval(bounds, trackPaint)
        canvas.drawArc(bounds, rotation - 90f, sweep, false, arcPaint)
        if (attached && visibility == VISIBLE) {
            postInvalidateOnAnimation()
        }
    }
}
