package com.coveplayer.client

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackHostTest {
    private val host = PlaybackHost()

    @Test fun episodeTimerStopsAtEndEvenWithoutADeadline() {
        assertTrue(host.allowsNext(1000))
        host.endOfEpisode = true
        assertFalse(host.allowsNext(1000))
        host.cancel()
        assertTrue(host.allowsNext(1000))
    }

    @Test fun manualNextPreservesAnActiveSleepDeadline() {
        assertFalse(host.shouldHoldNext(automatic = false))
        assertTrue(host.shouldHoldNext(automatic = true))
        host.until = 6000L
        assertTrue(host.shouldHoldNext(automatic = false))
        host.cancel()
        assertFalse(host.shouldHoldNext(automatic = false))
    }

    @Test fun timerExpiringDuringCountdownBlocksTheNextItem() {
        host.until = 6000L
        assertTrue(host.allowsNext(5999))
        assertFalse(host.allowsNext(6000))
        assertFalse(host.allowsNext(6001))
        host.cancel()
        assertTrue(host.allowsNext(6001))
    }
}
