package com.coveplayer.client

import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.coveplayer.core.Video
import com.coveplayer.tv.lite.R
import com.squareup.picasso.Picasso

internal class Videos(private val videos: List<Video>, private val loader: Picasso,
                     private val wide: Boolean, private val height: Int,
                     private val layout: Int, private val focus: (Int) -> Unit,
                     private val play: (Video) -> Unit, private val menu: (Video) -> Unit) : RecyclerView.Adapter<Videos.Holder>() {
    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val posterFrame: View = view.findViewById(R.id.posterFrame)
        val placeholderTitle: TextView = view.findViewById(R.id.placeholderTitle)
        val poster: ImageView = view.findViewById(R.id.poster)
        val badge: TextView = view.findViewById(R.id.badge)
        val episodeBadge: TextView = view.findViewById(R.id.episodeBadge)
        val title: TextView = view.findViewById(R.id.title)
        val watchedTrack: View = view.findViewById(R.id.watchedTrack)
        val watched: View = view.findViewById(R.id.watched)
    }

    override fun getItemCount() = videos.size

    override fun onCreateViewHolder(parent: ViewGroup, type: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.video, parent, false)
        view.layoutParams.height = height
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val video = videos[position]
        val density = holder.itemView.resources.displayMetrics.density
        val focused = holder.itemView.isFocused
        holder.poster.visibility = if (layout == 0) View.VISIBLE else View.GONE
        holder.title.gravity = if (layout == 2) Gravity.CENTER else Gravity.CENTER_VERTICAL
        holder.title.text = if (layout == 2 && video.episodeNumber > 0) video.episodeNumber.toString() else video.title
        holder.title.setTextColor(if (focused) TvDesign.TEXT else TvDesign.TEXT_SECONDARY)

        fun paintFocus(active: Boolean) {
            holder.posterFrame.background = TvDesign.roundedRect(
                fill = if (layout == 0) 0xFF18181C.toInt() else if (active) TvDesign.SURFACE_RAISED else TvDesign.SURFACE,
                radiusPx = 10f * density,
                strokePx = if (active) (2f * density).toInt().coerceAtLeast(2) else 0,
                strokeColor = TvDesign.OUTLINE_FOCUSED
            )
            holder.title.setTextColor(if (active) TvDesign.TEXT else TvDesign.TEXT_SECONDARY)
        }
        paintFocus(focused)

        if (layout == 0 && (video.favorite || video.played)) {
            val isFav = video.favorite
            holder.badge.text = if (isFav) "♥" else "✓"
            holder.badge.setTextColor(if (isFav) TvDesign.FAVORITE else 0xFFFFFFFF.toInt())
            holder.badge.background = TvDesign.roundedRect(
                if (isFav) 0xCC101012.toInt() else TvDesign.SUCCESS,
                9f * density
            )
            holder.badge.visibility = View.VISIBLE
        } else {
            holder.badge.visibility = View.GONE
        }

        if (layout == 0 && !wide && video.series && video.episodeCount > 0) {
            holder.episodeBadge.text = "${video.episodeCount} 集"
            holder.episodeBadge.background = TvDesign.roundedRect(0xB8101012.toInt(), 5f * density)
            holder.episodeBadge.visibility = View.VISIBLE
        } else {
            holder.episodeBadge.visibility = View.GONE
        }

        val hasProgress = video.durationMs > 0L && video.positionMs > 0L
        holder.watchedTrack.visibility = if (hasProgress) View.VISIBLE else View.GONE
        if (hasProgress) {
            holder.watched.pivotX = 0f
            holder.watched.scaleX = (video.positionMs.toFloat() / video.durationMs).coerceIn(0f, 1f)
        }

        val image = if (wide && video.seriesId == null) video.background ?: video.poster else video.poster
        holder.placeholderTitle.text = video.title
        if (layout == 0) {
            holder.placeholderTitle.visibility = View.VISIBLE
            loader.load(image).resize(if (wide) 320 else 240, if (wide) 180 else 360).centerCrop()
                .into(holder.poster, object : com.squareup.picasso.Callback {
                    override fun onSuccess() { holder.placeholderTitle.visibility = View.GONE }
                    override fun onError(e: Exception) { holder.placeholderTitle.visibility = View.VISIBLE }
                })
        } else {
            holder.placeholderTitle.visibility = View.GONE
        }
        TvDesign.setElevationCompat(holder.itemView, 2f * density)
        holder.itemView.scaleX = if (focused) TvDesign.FOCUS_SCALE_CARD else 1f
        holder.itemView.scaleY = if (focused) TvDesign.FOCUS_SCALE_CARD else 1f
        holder.itemView.setOnFocusChangeListener { view, active ->
            paintFocus(active)
            view.animate().scaleX(if (active) TvDesign.FOCUS_SCALE_CARD else 1f).scaleY(if (active) TvDesign.FOCUS_SCALE_CARD else 1f)
                .setDuration(TvDesign.ANIM_FOCUS_MS.toLong()).start()
            if (active) {
                val index = holder.bindingAdapterPosition
                if (index in videos.indices) focus(index)
            }
        }
        holder.itemView.setOnClickListener { play(video) }
        holder.itemView.setOnLongClickListener { menu(video); true }
        holder.itemView.setOnKeyListener { _, key, event ->
            if (key != android.view.KeyEvent.KEYCODE_MENU) false else {
                if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) menu(video)
                true
            }
        }
    }

    override fun onViewRecycled(holder: Holder) {
        loader.cancelRequest(holder.poster)
        holder.poster.setImageDrawable(null)
    }
}
