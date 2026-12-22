package com.coveplayer.client

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View

/**
 * CovePlayer TV 统一视觉令牌与跨端工具（API 17+ 兼容）。
 * 零青色纯中性深炭影院色阶，以纯白焦点高光与语义红/绿图标点缀，让海报成为画面主角。
 */
internal object TvDesign {
    // ── 背景与表面层级（纯中性炭黑，零蓝青偏色） ───────────────────
    const val BACKGROUND = 0xFF101012.toInt()
    const val BACKGROUND_RAISED = 0xFF17171B.toInt()
    const val SURFACE = 0xFF1D1D22.toInt()
    const val SURFACE_GLASS = 0x18FFFFFF
    const val SURFACE_RAISED = 0xFF28282F.toInt()
    const val SURFACE_SELECTED = 0x29FFFFFF
    const val OVERLAY = 0xEB121216.toInt()
    const val OVERLAY_ELEVATED = 0xF51A1A20.toInt()

    // ── 遮罩与进度轨道 ─────────────────────────────────────────────
    const val SCRIM_STRONG = 0xEB101012.toInt()
    const val SCRIM_MID = 0x99101012.toInt()
    const val SCRIM_SOFT = 0x4D101012.toInt()
    const val SCRIM_TRANSPARENT = 0x00101012
    const val PROGRESS_TRACK = 0x38FFFFFF
    const val PROGRESS_BUFFER = 0x52FFFFFF

    // ── 描边与纯白遥控器焦点 ───────────────────────────────────────
    const val OUTLINE = 0x24FFFFFF
    const val OUTLINE_SUBTLE = 0x14FFFFFF
    const val OUTLINE_FOCUSED = 0xF0FFFFFF.toInt()
    const val FOCUS_SURFACE = 0xFFF2F2F5.toInt()
    const val ON_FOCUS = 0xFF101012.toInt()

    // ── 主操作色（纯中性柔和白，彻底去除青绿色） ───────────────────
    const val PRIMARY = 0xFFF2F2F5.toInt()
    const val PRIMARY_STRONG = 0xFFFFFFFF.toInt()
    const val PRIMARY_TINT = 0x24FFFFFF
    const val ON_PRIMARY = 0xFF101012.toInt()

    // ── 文字层级 ───────────────────────────────────────────────────
    const val TEXT = 0xFFF5F5F7.toInt()
    const val TEXT_SECONDARY = 0xFFA1A1AA.toInt()
    const val TEXT_MUTED = 0xFF6E6E78.toInt()

    // ── 危险与语义状态 ─────────────────────────────────────────────
    const val DANGER = 0xFFFF5C5C.toInt()
    const val DANGER_SURFACE = 0x24FF453A
    const val DANGER_SURFACE_FOCUSED = 0xFFE5484D.toInt()
    const val DANGER_OUTLINE = 0x66FF5C5C
    const val ON_DANGER = 0xFFFFFFFF.toInt()
    const val FAVORITE = 0xFFFF453A.toInt()
    const val WARNING = 0xFFF4C56A.toInt()
    const val SUCCESS = 0xFF34C759.toInt()

    // ── 几何圆角与安全区（基于 960×540 虚拟 dp） ───────────────────
    const val RADIUS_XS = 6
    const val RADIUS_SM = 10
    const val RADIUS_MD = 14
    const val RADIUS_LG = 18
    const val RADIUS_XL = 22
    const val SAFE_H = 44
    const val SAFE_V = 20

    // ── 焦点缩放与动效时长 ─────────────────────────────────────────
    const val FOCUS_SCALE_CARD = 1.045f
    const val FOCUS_SCALE_BUTTON = 1.03f
    const val FOCUS_SCALE_ROW = 1.012f
    const val ANIM_FOCUS_MS = 140
    const val ANIM_PANEL_MS = 180
    const val ANIM_BACKDROP_MS = 380

    fun virtualScale(context: Context): Float {
        val m = context.resources.displayMetrics
        return minOf(m.widthPixels / 960f, m.heightPixels / 540f).coerceAtLeast(0.5f)
    }

    fun virtualDp(context: Context, value: Int): Int = (virtualScale(context) * value).toInt()

    fun setElevationCompat(view: View, px: Float) {
        if (Build.VERSION.SDK_INT >= 21) {
            view.elevation = px
        }
    }

    fun roundedRect(fill: Int, radiusPx: Float, strokePx: Int = 0, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = radiusPx
            setColor(fill)
            if (strokePx > 0 && strokeColor != 0) setStroke(strokePx, strokeColor)
        }

    fun isDangerLabel(raw: String): Boolean {
        val label = raw.removePrefix("✓  ").substringBefore(" · ").trim()
        if (label.isEmpty()) return false
        return label in exactDangerLabels || dangerPrefixes.any { label.startsWith(it) }
    }

    private val exactDangerLabels = setOf(
        "删除", "移除", "清空", "清除", "退出登录", "退出当前账号", "确定移除",
        "仅从本机移除", "关闭自动同步", "移出继续观看", "关闭局域网 HTTP"
    )

    private val dangerPrefixes = listOf(
        "删除", "移除", "清空", "清除当前", "清除本机", "清除起播", "清除 Client",
        "清除访问令牌", "清除本片", "退出当前账号", "仅从本机移除", "从队列移除",
        "从本机移除", "关闭自动同步", "移出继续观看"
    )
}
