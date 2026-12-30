package com.coveplayer.client

import org.junit.Assert.assertEquals
import org.junit.Test

class ScrapedTitleTest {
    @Test fun numberedEpisodeUsesSeasonDirectoryAndParentSeries() {
        val parsed = scrapeEpisode("007.mkv", "Season 02", "旅行日记", "")
        assertEquals("旅行日记", parsed.title)
        assertEquals(2, parsed.season)
        assertEquals(7, parsed.episode)
    }

    @Test fun explicitSeasonWinsOverDirectory() {
        val parsed = scrapeEpisode("旅行日记.S03E08.1080p.mkv", "第2季", "旅行日记", "")
        assertEquals(3, parsed.season)
        assertEquals(8, parsed.episode)
        assertEquals("1080P", parsed.quality)
    }

    @Test fun numericMoviesRemainMovies() {
        assertEquals(0, scrapeEpisode("300.mp4", "电影", null, "").episode)
        assertEquals(0, scrapeEpisode("1917.mkv", "Season 1", "电影", "").episode)
    }
}
