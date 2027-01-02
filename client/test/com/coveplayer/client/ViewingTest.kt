package com.coveplayer.client

import org.junit.Assert.*
import org.junit.Test

class ViewingTest {
    @Test fun delaySlots() {
        val store = mutableMapOf<String, SyncDelay>()
        var applied = SyncDelay()
        val delays = OutputDelays({ store[it] ?: SyncDelay() }, { k, v -> store[k] = v }, { applied = it })
        delays.change(120, -100)
        delays.select(OutputSlot("hdmi", "功放"))
        assertEquals(SyncDelay(), applied)
        delays.change(text = 500)
        delays.select(OutputSlot())
        assertEquals(SyncDelay(120, -100), applied)
        delays.reset()
        assertEquals(SyncDelay(), store["default"])
        assertEquals(500L, store["hdmi"]?.text)
    }

    @Test fun presetsAreEditable() {
        assertEquals(5, subtitlePresets.size)
        val prefs = mutableMapOf<String, String>()
        subtitlePresets.getValue("动漫描边").write { k, v -> prefs[k] = v }
        assertEquals("大", prefs["size"])
        prefs["size"] = "小"
        assertEquals("小", prefs["size"])
        assertEquals("描边", prefs["subtitleEdge"])
    }

    @Test fun creditsBoundary() {
        assertTrue(protectOutro(90000, 70000))
        assertFalse(protectOutro(90000, 70001))
        assertFalse(protectOutro(90000, 90000))
    }
}
