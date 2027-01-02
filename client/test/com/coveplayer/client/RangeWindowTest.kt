package com.coveplayer.client

import java.io.*
import java.util.concurrent.*
import org.junit.Assert.*
import org.junit.Test

class RangeWindowTest {
    @Test fun orderedAndFallback() {
        val bytes = ByteArray(53) { it.toByte() }
        val w = RangeWindow(3, 8)
        val out = ByteArrayOutputStream()
        val barrier = CountDownLatch(3)
        try {
            assertEquals(53L, w.transfer(0, 53, out) { _, at, n ->
                barrier.countDown()
                check(barrier.await(2, TimeUnit.SECONDS))
                bytes.copyOfRange(at.toInt(), at.toInt() + n)
            })
            assertArrayEquals(bytes, out.toByteArray())
            out.reset()
            val sent = w.transfer(0, 53, out) { _, at, n ->
                if (at == 16L) throw IOException("HTTP 429")
                bytes.copyOfRange(at.toInt(), at.toInt() + n)
            }
            assertEquals(16L, sent)
            assertTrue(w.degraded)
            out.write(bytes, sent.toInt(), bytes.size - sent.toInt())
            assertArrayEquals(bytes, out.toByteArray())
        } finally { w.close() }
    }

    @Test fun seekCancelsPendingReads() {
        val w = RangeWindow(2, 8)
        val started = CountDownLatch(1)
        val task = FutureTask<Boolean> {
            try {
                w.transfer(0, 40, ByteArrayOutputStream()) { _, _, n ->
                    started.countDown()
                    Thread.sleep(5000)
                    ByteArray(n)
                }
                false
            } catch (_: IOException) { true }
        }
        try {
            Thread(task).start()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            w.cancel()
            assertTrue(task.get(2, TimeUnit.SECONDS))
            assertFalse(w.degraded)
        } finally { w.close() }
    }
}
