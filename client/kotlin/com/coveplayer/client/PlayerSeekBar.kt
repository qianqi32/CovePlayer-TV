package com.coveplayer.client

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View

internal class PlayerSeekBar(context: Context, private val reducedMemory: Boolean = false) : View(context) {
    var max: Int = 10000
        set(value) {
            field = value.coerceAtLeast(1)
            invalidate()
        }
    var progress: Int = 0
        set(value) {
            val next = value.coerceIn(0, max)
            if (field == next) return
            field = next
            invalidate()
        }
    var secondaryProgress: Int = 0
        set(value) {
            val next = value.coerceIn(0, max)
            if (field == next) return
            field = next
            invalidate()
        }
    var chapterFractions: List<Float> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    var isScrubbing: Boolean = false
        private set

    var onSeekChanged: ((value: Int, fromUser: Boolean) -> Unit)? = null
    var onSeekStart: (() -> Unit)? = null
    var onSeekStop: ((value: Int?) -> Unit)? = null

    private fun dpF(value: Float) = TvDesign.virtualScale(context) * value

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bufferPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val playedPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val notchPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val waveFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val waveStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rect = RectF()
    private val wavePath = Path()
    private val waveFillPath = Path()
    private var cachedWaveWidth = -1
    private var cachedWaveTop = -1f
    var preview: Float? = null
        set(value) { field = value; invalidate() }
    var heat: FloatArray = floatArrayOf()
        set(value) {
            field = value
            cachedWaveWidth = -1
            invalidate()
        }
    private var cachedWaveBottom = -1f

    init {
        isFocusable = true
        setOnFocusChangeListener { _, _ -> invalidate() }
    }

    private fun rebuildWave(left: Float, right: Float, top: Float, bottom: Float) {
        val w = (right - left).toInt()
        if (w <= 0 || (w == cachedWaveWidth && top == cachedWaveTop && bottom == cachedWaveBottom)) return
        cachedWaveWidth = w
        cachedWaveTop = top
        cachedWaveBottom = bottom
        val h = (bottom - top).coerceAtLeast(1f)
        val points = heat
        wavePath.reset()
        val count = points.size / 2
        val firstX = left + points[0] * w
        val firstY = top + points[1] * h
        wavePath.moveTo(firstX, firstY)
        for (i in 1 until count) {
            val prevX = left + points[(i - 1) * 2] * w
            val prevY = top + points[(i - 1) * 2 + 1] * h
            val curX = left + points[i * 2] * w
            val curY = top + points[i * 2 + 1] * h
            val midX = (prevX + curX) * 0.5f
            wavePath.cubicTo(midX, prevY, midX, curY, curX, curY)
        }
        waveFillPath.reset()
        waveFillPath.addPath(wavePath)
        waveFillPath.lineTo(right, bottom)
        waveFillPath.lineTo(left, bottom)
        waveFillPath.close()
        waveFillPaint.shader = LinearGradient(
            0f, top, 0f, bottom,
            0x36FFFFFF, 0x00FFFFFF,
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val active = isFocused || isScrubbing
        val padH = dpF(4f)
        val left = paddingLeft + padH
        val right = width - paddingRight - padH
        val barWidth = (right - left).coerceAtLeast(1f)
        val barHeight = dpF(if (active) 6f else 3.5f)
        val barBottom = (height + barHeight) * 0.5f
        val barTop = barBottom - barHeight
        val radius = barHeight * 0.5f
        val barCenterY = (barTop + barBottom) * 0.5f

        if (heat.isNotEmpty()) {
            val waveHeight = dpF(if (reducedMemory) 9f else 12f)
            val waveTop = (barTop - waveHeight).coerceAtLeast(0f)
            val waveBottom = barTop + dpF(1f)
            if (waveBottom > waveTop + 4f) {
                rebuildWave(left, right, waveTop, waveBottom)
                canvas.drawPath(waveFillPath, waveFillPaint)
                waveStrokePaint.color = if (active) 0x80FFFFFF.toInt() else 0x5CFFFFFF
                waveStrokePaint.strokeWidth = dpF(1.3f).coerceAtLeast(1f)
                canvas.drawPath(wavePath, waveStrokePaint)
            }
        }

        // 底轨
        trackPaint.color = if (active) 0x45FFFFFF else TvDesign.PROGRESS_TRACK
        rect.set(left, barTop, right, barBottom)
        canvas.drawRoundRect(rect, radius, radius, trackPaint)

        // 缓冲段
        val bufferFraction = (secondaryProgress.toFloat() / max).coerceIn(0f, 1f)
        if (bufferFraction > 0.002f) {
            bufferPaint.color = TvDesign.PROGRESS_BUFFER
            rect.set(left, barTop, left + barWidth * bufferFraction, barBottom)
            canvas.drawRoundRect(rect, radius, radius, bufferPaint)
        }

        // 纯白已播放胶囊
        val playedFraction = (progress.toFloat() / max).coerceIn(0f, 1f)
        val playedEnd = left + barWidth * playedFraction
        if (playedFraction > 0.002f) {
            playedPaint.color = 0xFFFFFFFF.toInt()
            rect.set(left, barTop, playedEnd.coerceAtLeast(left + barHeight), barBottom)
            if (rect.right > right) rect.right = right
            canvas.drawRoundRect(rect, radius, radius, playedPaint)
        }

        // 高对比章节刻度（SenPlayer 清晰切口 + 未播放段外侧白竖标，3 米电视距离一眼辨识）
        if (chapterFractions.isNotEmpty()) {
            val notchHalf = dpF(1.2f).coerceAtLeast(1f)
            val glintHalf = dpF(1.0f).coerceAtLeast(1f)
            val glintExt = dpF(2.5f)
            notchPaint.color = TvDesign.BACKGROUND
            glintPaint.color = if (active) 0xDCFFFFFF.toInt() else 0x8CFFFFFF.toInt()
            for (f in chapterFractions) {
                if (f <= 0.008f || f >= 0.992f) continue
                val cx = left + barWidth * f
                if (f > playedFraction) {
                    rect.set(cx - glintHalf, barTop - glintExt, cx + glintHalf, barBottom + glintExt)
                    canvas.drawRoundRect(rect, glintHalf, glintHalf, glintPaint)
                }
                rect.set(cx - notchHalf, barTop - 0.5f, cx + notchHalf, barBottom + 0.5f)
                canvas.drawRect(rect, notchPaint)
            }
        }

        indicatorPaint.color = android.graphics.Color.WHITE
        canvas.drawCircle(playedEnd, barCenterY, dpF(3.3f), indicatorPaint)
        if (active) {
            val cx = left + barWidth * (preview ?: playedFraction)
            canvas.drawCircle(cx, barCenterY, dpF(6.2f), indicatorPaint)
            indicatorPaint.color = TvDesign.BACKGROUND
            canvas.drawCircle(cx, barCenterY, dpF(4f), indicatorPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        val padH = dpF(4f)
        val left = paddingLeft + padH
        val right = width - paddingRight - padH
        val barWidth = (right - left).coerceAtLeast(1f)
        fun valueFor(x: Float) = (((x - left) / barWidth).coerceIn(0f, 1f) * max).toInt()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isScrubbing = true
                onSeekStart?.invoke()
                val next = valueFor(event.x)
                progress = next
                onSeekChanged?.invoke(next, true)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (isScrubbing) {
                    val next = valueFor(event.x)
                    progress = next
                    onSeekChanged?.invoke(next, true)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isScrubbing) {
                    isScrubbing = false
                    val next = valueFor(event.x)
                    progress = next
                    onSeekStop?.invoke(next.takeIf { event.actionMasked == MotionEvent.ACTION_UP })
                    invalidate()
                }
            }
        }
        return true
    }
}
