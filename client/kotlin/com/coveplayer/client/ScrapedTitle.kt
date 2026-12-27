package com.coveplayer.client

internal data class ScrapedTitle(val title: String, val year: String, val season: Int, val episode: Int, val quality: String)

private val episodeTag = Regex("""(?i)(?:S(\d{1,3})[ ._-]*E(\d{1,4})|第\s*(\d{1,4})\s*[集话話])""")
private val releaseYear = Regex("""(?<!\d)(?:19|20)\d{2}(?!\d)""")
private val qualityTag = Regex("""(?i)(?<![a-z0-9])(?:2160p|1080[pi]|720p|4k|8k|HDR10\+?|HDR|DV|HEVC|AV1|[hx]\.?26[45]|BluRay|WEB-DL)(?![a-z0-9])""")

internal fun scrapeTitle(name: String): ScrapedTitle {
    val stem = name.substringBeforeLast('.', name)
    val tag = episodeTag.find(stem)
    val year = releaseYear.findAll(stem).firstOrNull { it.range.first > 0 }
    val quality = qualityTag.findAll(stem).toList()
    val end = listOfNotNull(tag, year, quality.firstOrNull()).minOfOrNull { it.range.first } ?: stem.length
    val title = stem.take(end).replace('.', ' ').replace('_', ' ').trim(' ', '-', '(', '[', '（', '【')
    val season = tag?.groupValues?.get(1)?.toIntOrNull() ?: if (tag == null) 0 else 1
    val episode = tag?.groupValues?.drop(2)?.firstNotNullOfOrNull { it.toIntOrNull() } ?: 0
    return ScrapedTitle(title, year?.value.orEmpty(), season, episode, quality.joinToString(" ") { it.value.uppercase() })
}
