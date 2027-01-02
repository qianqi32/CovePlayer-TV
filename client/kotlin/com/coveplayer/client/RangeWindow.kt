package com.coveplayer.client

import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.*

internal class RangeWindow(private val lanes: Int, private val block: Int = 2 * 1024 * 1024) {
    private val pool = Executors.newFixedThreadPool(lanes)
    @Volatile private var current: Batch? = null
    @Volatile var degraded = false
        private set
    val status get() = if (current != null && !degraded) "多线程 · $lanes 路" else "单路"

    private class Batch {
        val lease = SourceLease()
        val jobs = java.util.concurrent.CopyOnWriteArrayList<Future<ByteArray>>()
        fun stop() {
            jobs.forEach { it.cancel(true) }
            lease.close()
        }
    }

    @Synchronized fun cancel() {
        val old = current
        current = null
        old?.stop()
    }

    fun close() {
        cancel()
        pool.shutdownNow()
    }

    // 只在整块校验完成后写出，失败时返回已交付字节数，单路从此处接续。
    fun transfer(start: Long, length: Long, output: OutputStream,
                 read: (SourceLease, Long, Int) -> ByteArray): Long {
        val batch = Batch()
        synchronized(this) {
            if (degraded || pool.isShutdown) return 0
            cancel()
            current = batch
        }
        var sent = 0L
        var queued = 0L
        try {
            while (sent < length) {
                synchronized(this) {
                    if (current !== batch) throw IOException("已重新定位")
                    while (queued < length && batch.jobs.size < lanes) {
                        val offset = start + queued
                        val size = minOf(length - queued, block.toLong()).toInt()
                        batch.jobs.add(pool.submit<ByteArray> {
                            speculative.set(true)
                            try {
                                read(batch.lease, offset, size).also { if (it.size != size) throw IOException("分段长度错误") }
                            } finally { speculative.remove() }
                        })
                        queued += size
                    }
                }
                val bytes = try {
                    batch.jobs.first().get()
                } catch (error: ExecutionException) {
                    if (current !== batch) throw IOException("已重新定位", error)
                    degraded = true
                    return sent
                } catch (error: CancellationException) {
                    throw IOException("分段取消", error)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("分段中断", error)
                }
                if (current !== batch) throw IOException("已重新定位")
                output.write(bytes)
                sent += bytes.size
                batch.jobs.removeAt(0)
            }
            return sent
        } finally {
            synchronized(this) { if (current === batch) cancel() }
        }
    }

    companion object {
        val speculative = ThreadLocal<Boolean>()
    }
}
