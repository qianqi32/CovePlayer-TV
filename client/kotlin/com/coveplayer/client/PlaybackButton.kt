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
    private val path = Path()
    private val box = RectF(3f, 5f, 21f, 19f)
    var symbol = label
        set(value) {
            if (field == value) return
            field = value
            contentDescription = value
            invalidate()
        }

    init {
        contentDescription = label
        isFocusable = true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.scale(width / 40f, height / 40f)
        ink.style = Paint.Style.FILL
        ink.color = if (isFocused) -1 else 0x52FFFFFF
        canvas.drawCircle(20f, 20f, 20f, ink)
        ink.color = if (isFocused) 0xFF10151B.toInt() else -1
        canvas.translate(8f, 8f)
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
            "暂停" -> {
                canvas.drawRect(6f, 5f, 10f, 19f, ink)
                canvas.drawRect(14f, 5f, 18f, 19f, ink)
            }
            "播放" -> triangle(8f, 1f)
            "上一集" -> { triangle(19f, -1f); line(5, 5, 5, 19) }
            "下一集" -> { triangle(5f, 1f); line(19, 5, 19, 19) }
            "队列", "选集" -> for (y in 6..18 step 6) {
                canvas.drawCircle(4f, y.toFloat(), 1.3f, ink)
                line(9, y, 20, y)
            }
            "音轨" -> for ((index, h) in listOf(3, 7, 5, 9, 3).withIndex()) {
                val x = 4 + index * 4
                line(x, 12 - h, x, 12 + h)
            }
            "字幕", "弹幕", "版本" -> {
                ink.style = Paint.Style.STROKE
                canvas.drawRoundRect(box, 3f, 3f, ink)
                when (symbol) {
                    "字幕" -> { line(6, 12, 18, 12); line(6, 15, 10, 15); line(13, 15, 18, 15) }
                    "弹幕" -> { line(6, 9, 13, 9); line(12, 12, 18, 12); line(7, 15, 11, 15) }
                    else -> line(12, 5, 12, 19)
                }
            }
            "更多" -> for (x in 5..19 step 7) canvas.drawCircle(x.toFloat(), 12f, 2f, ink)
            else -> {
                ink.textSize = 11f
                canvas.drawText(symbol, 12f, 12f - (ink.ascent() + ink.descent()) / 2, ink)
            }
        }
    }
}
