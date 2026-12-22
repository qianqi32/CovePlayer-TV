package com.coveplayer.client

import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.coveplayer.core.Video
import com.coveplayer.tv.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

private val brands = listOf(
    MetadataSource.TMDB to R.drawable.rating_tmdb,
    MetadataSource.IMDB to R.drawable.rating_imdb,
    MetadataSource.DOUBAN to R.drawable.rating_douban,
    MetadataSource.TRAKT to R.drawable.rating_trakt
)

@Composable
internal fun FilmMetadata(library: Library, video: Video, detail: Boolean = false) {
    val minutes = video.durationMs / 60000
    val length = when {
        video.series && video.episodeCount > 0 -> "${video.episodeCount} 集"
        minutes >= 60 -> "${minutes / 60} 小时" + if (minutes % 60 > 0) " ${minutes % 60} 分钟" else ""
        minutes > 0 -> "$minutes 分钟"
        else -> ""
    }
    val date = if (detail) video.premiereDate.ifBlank { video.year } else video.year
    val info = listOf(date, video.genres, length).filter { it.isNotBlank() }.joinToString("  ·  ")
    if (info.isNotEmpty() || video.officialRating.isNotBlank()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            if (info.isNotEmpty()) Text(info, Modifier.weight(1f, fill = false), color = Color.White.copy(alpha = 0.9f),
                fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (video.officialRating.isNotBlank()) Text(video.officialRating,
                Modifier.widthIn(max = 96.dp).border(0.8.dp, Color.White.copy(alpha = 0.65f), RoundedCornerShape(3.dp))
                    .padding(horizontal = 4.dp, vertical = 1.dp), color = Color.White, fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    val context = LocalContext.current
    val repository = remember(library.server) { MetadataRepository(context, library.server.account) }
    key(repository, video.id) {
        val scores = remember { mutableStateMapOf<MetadataSource, Double>() }
        if (video.kind == "Movie" || video.kind == "Series") {
            for ((source, _) in brands) {
                LaunchedEffect(source) {
                    if (!detail) delay(450)
                    val rating = withContext(Dispatchers.IO) { repository.rating(video, source) }
                    if (rating != null) scores[source] = rating
                }
            }
        }
        if (scores.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                for ((source, logo) in brands) {
                    val score = scores[source] ?: continue
                    val text = if (source == MetadataSource.TRAKT) "${(score * 10).roundToInt()}%"
                        else String.format(Locale.US, "%.1f", score)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Image(painterResource(logo), source.label, Modifier.height(if (source == MetadataSource.IMDB) 13.dp else 16.dp))
                        Text(text, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        } else video.communityRating?.let {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                TvIcon(R.drawable.ui_star, Color(0xFFFFD681), Modifier.size(15.dp), "综合评分")
                Text(String.format(Locale.US, "%.1f", it), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
