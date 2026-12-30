package com.coveplayer.client

internal data class ScrapedTitle(val title: String, val year: String, val season: Int, val episode: Int, val quality: String)

private val episodeTag = Regex("""(?i)(?:S(\d{1,3})[ ._-]*E(\d{1,4})|第\s*(\d{1,4})\s*[集话話])""")
private val releaseYear = Regex("""(?<!\d)(?:19|20)\d{2}(?!\d)""")
private val qualityTag = Regex("""(?i)(?<![a-z0-9])(?:2160p|1080[pi]|720p|4k|8k|HDR10\+?|HDR|DV|HEVC|AV1|[hx]\.?26[45]|BluRay|WEB-DL)(?![a-z0-9])""")

private val seasonDirectory = Regex("""(?i)(?:S(?:eason)?[ ._-]*(\d{1,3})|第\s*(\d{1,3})\s*季)""")
private val bareEpisode = Regex("""\d{1,3}""")

internal fun scrapeEpisode(name: String, folder: String, parent: String?, showTitle: String): ScrapedTitle {
    val parsed = scrapeTitle(name)
    val directory = seasonDirectory.matchEntire(folder.trim())
    val season = directory?.groupValues?.drop(1)?.firstNotNullOfOrNull { it.toIntOrNull() }
    val series = showTitle.ifBlank { if (season != null) parent.orEmpty() else folder }
    if (series.isBlank()) return parsed
    if (parsed.episode > 0) {
        val explicitSeason = episodeTag.find(name)?.groupValues?.get(1)?.isNotEmpty() == true
        return parsed.copy(title = parsed.title.ifBlank { series },
            season = if (explicitSeason) parsed.season else season ?: parsed.season)
    }
    // 仅在明确的剧集上下文中把纯数字作为集号，保留年份和数字电影名。
    if (season == null && showTitle.isBlank()) return parsed
    val number = bareEpisode.matchEntire(name.substringBeforeLast('.'))?.value?.toIntOrNull() ?: return parsed
    return if (number > 0) parsed.copy(title = series, season = season ?: 1, episode = number) else parsed
}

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
