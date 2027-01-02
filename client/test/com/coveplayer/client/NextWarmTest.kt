package com.coveplayer.client

import org.junit.Assert.*
import org.junit.Test

class NextWarmTest {
    @Test fun gate() {
        assertFalse(canWarmNext(true, false, true, false, 60000, 200000))
        assertFalse(canWarmNext(true, true, true, true, 60000, 200000))
        assertFalse(canWarmNext(false, false, false, false, 60000, 200000))
        assertFalse(canWarmNext(true, false, true, true, 59999, 200000))
        assertTrue(canWarmNext(true, false, true, true, 60000, 200000))
        assertTrue(canWarmNext(true, false, false, false, 20000, 40000))
    }
}
