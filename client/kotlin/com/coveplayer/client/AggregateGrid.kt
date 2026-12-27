package com.coveplayer.client

import android.app.Dialog
import android.content.Context
import android.view.*
import android.widget.*
import com.coveplayer.core.Server
import com.coveplayer.core.Video

internal interface LocalPosterPresenter {
    fun poster(view: ImageView, url: String?)
}

internal interface AggregatePresenter {
    fun presentAggregate(title: String, rows: List<AggregateCard>, scale: Double)
}

class AggregateCard(val label: String, val server: Server?, val video: Video?, val open: () -> Unit)

internal class AggregateGrid(context: Context, title: String, rows: List<AggregateCard>, scale: Double) :
    Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {
    private val images = mutableMapOf<Server, PlayerArtwork>()
    private fun dp(n: Int) = TvDesign.virtualDp(context, n)
    private fun label(value: String, size: Int) = TextView(context).apply {
        text = value
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(size).toFloat())
        setTextColor(TvDesign.TEXT)
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private inner class Cell(context: Context, height: Int) : LinearLayout(context) {
        private val cover = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        private val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressDrawable = android.graphics.drawable.ClipDrawable(
                android.graphics.drawable.ColorDrawable(TvDesign.PRIMARY), Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL)
        }
        private val heading = label("", 15).apply { setPadding(dp(9), dp(7), dp(9), 0) }
        private val caption = label("", 12).apply {
            setTextColor(TvDesign.TEXT_SECONDARY)
            setPadding(dp(9), dp(3), dp(9), dp(9))
        }
        private var artwork: PlayerArtwork? = null
        init {
            setPadding(dp(4), dp(4), dp(4), dp(4))
            val body = LinearLayout(context).apply {
                orientation = VERTICAL
                background = TvDesign.roundedRect(TvDesign.SURFACE_RAISED, dp(7).toFloat())
            }
            addView(body, -1, -2)
            body.addView(cover, -1, height)
            body.addView(bar, -1, dp(3))
            body.addView(heading, -1, -2)
            body.addView(caption, -1, -2)
        }
        fun recycle() {
            (context as? LocalPosterPresenter)?.poster(cover, null)
            artwork?.clear(cover)
            artwork = null
        }
        fun bind(row: AggregateCard) {
            // 复用可能跨服务器，须从上一个加载器中注销旧请求。
            recycle()
            val v = row.video
            val url = v?.background?.ifBlank { null } ?: v?.poster.orEmpty()
            if (row.server == null && v != null) {
                (context as? LocalPosterPresenter)?.poster(cover, v.poster.ifBlank { url })
            } else if (url.isNotBlank() && row.server != null) {
                artwork = images.getOrPut(row.server) { PlayerArtwork(row.server) }
                artwork?.load(cover, url, dp(260))
            }
            bar.progress = if (v == null || v.durationMs <= 0) 0 else (v.positionMs * 1000 / v.durationMs).toInt()
            heading.text = v?.title ?: row.label
            caption.text = if (v == null) "确认" else row.label
        }
    }

    init {
        val pane = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(TvDesign.BACKGROUND)
            setPadding(dp(38), dp(24), dp(38), 0)
        }
        pane.addView(label(title, 22).apply { setPadding(0, 0, 0, dp(16)) })
        if (rows.none { it.video != null }) {
            pane.addView(label(if (rows.isEmpty()) "暂无结果" else "本批没有可显示的媒体，请选择下方操作", 16).apply {
                setTextColor(TvDesign.TEXT_SECONDARY)
                setPadding(0, dp(16), 0, dp(18))
            })
        }
        val grid = GridView(context)
        grid.numColumns = Math.round(5 / scale).toInt()
        grid.horizontalSpacing = dp(12)
        grid.verticalSpacing = dp(12)
        grid.selector = TvDesign.roundedRect(TvDesign.SURFACE_GLASS, dp(10).toFloat(), dp(2).coerceAtLeast(1), TvDesign.OUTLINE_FOCUSED)
        grid.setRecyclerListener { (it as? Cell)?.recycle() }
        val height = if (rows.any { it.server == null && it.video != null }) 220 else 100
        grid.adapter = object : BaseAdapter() {
            override fun getCount() = rows.size
            override fun getItem(position: Int) = rows[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
                val cell = recycled as? Cell ?: Cell(context, dp((height * scale).toInt()))
                cell.bind(getItem(position))
                return cell
            }
        }
        grid.setOnItemClickListener { _, _, index, _ -> dismiss(); rows[index].open() }
        pane.addView(grid, -1, -1)
        setContentView(pane)
        grid.requestFocus()
    }
    override fun dismiss() { images.values.forEach { it.close() }; super.dismiss() }
}
