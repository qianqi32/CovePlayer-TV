package com.coveplayer.client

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
                     private val play: (Video) -> Unit) : RecyclerView.Adapter<Videos.Holder>() {
    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val poster: ImageView = view.findViewById(R.id.poster)
        val title: TextView = view.findViewById(R.id.title)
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
        holder.poster.visibility = if (layout == 0) View.VISIBLE else View.GONE
        holder.title.gravity = if (layout == 2) android.view.Gravity.CENTER else android.view.Gravity.CENTER_VERTICAL
        val state = when {
            video.favorite -> "★ "
            video.positionMs > 0 -> "续看 · "
            video.played -> "✓ "
            else -> ""
        }
        holder.title.text = if (layout == 2 && video.episodeNumber > 0) video.episodeNumber.toString() else state + video.title
        holder.watched.pivotX = 0f
        holder.watched.scaleX = (video.positionMs.toFloat() / video.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f)
        val image = if (wide && video.seriesId == null) video.background ?: video.poster else video.poster
        if (layout == 0) loader.load(image).resize(if (wide) 320 else 240, if (wide) 180 else 360).centerCrop()
            .placeholder(R.drawable.feature).error(R.drawable.feature).into(holder.poster)
        holder.itemView.setOnFocusChangeListener { _, active -> if (active) focus(position) }
        holder.itemView.setOnClickListener { play(video) }
    }

    override fun onViewRecycled(holder: Holder) {
        loader.cancelRequest(holder.poster)
        holder.poster.setImageDrawable(null)
    }
}
