package com.coveplayer.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackProgressTest {
    private val progress = PlaybackProgress()

    @Test fun acceptedCreditsCompleteEvenImmediatelyAfterSeek() {
        progress.seeked()
        progress.end(skippedCredits = true)
        assertTrue(progress.ended)
        val stop = progress.stop(4_100, 20_000, 95, seekable = true, failed = false)
        assertEquals(20_000L, stop.position)
        assertTrue(stop.completed)
        assertTrue(stop.syncCompleted)
        assertEquals("stop", stop.action)
    }

    @Test fun seekToEndAloneDoesNotCountAsWatching() {
        progress.sample(1_000, 100, 1f)
        progress.sample(1_500, 600, 1f)
        progress.seeked()
        progress.sample(20_000, 700, 1f)
        progress.end(skippedCredits = false)
        assertFalse(progress.ended)
        val stop = progress.stop(20_000, 20_000, null, seekable = true, failed = false)
        assertFalse(stop.completed)
        assertFalse(stop.syncCompleted)
        assertEquals("pause", stop.action)
    }

    @Test fun localThresholdDoesNotFinishRemoteHistory() {
        progress.sample(16_500, 100, 1f)
        progress.sample(19_000, 2_600, 1f)
        val stop = progress.stop(19_000, 20_000, 90, seekable = true, failed = false)
        assertTrue(stop.completed)
        assertFalse(stop.syncCompleted)
        assertEquals(19_000L, stop.position)
        assertFalse(progress.ended)
    }

    @Test fun playbackFailureRetainsActualPosition() {
        progress.sample(17_000, 100, 1f)
        progress.sample(19_000, 2_100, 1f)
        val stop = progress.stop(19_000, 20_000, null, seekable = true, failed = true)
        assertEquals(19_000L, stop.position)
        assertFalse(stop.completed)
        assertFalse(stop.syncCompleted)
        assertEquals("pause", stop.action)
    }

    @Test fun naturalEndPreservesActualPosition() {
        progress.sample(19_400, 100, 1f)
        progress.sample(19_980, 680, 1f)
        progress.end(skippedCredits = false)
        val stop = progress.stop(19_980, 20_000, 100, seekable = true, failed = false)
        assertTrue(progress.ended)
        assertTrue(stop.completed)
        assertTrue(stop.syncCompleted)
        assertEquals(19_980L, stop.position)
    }
}
