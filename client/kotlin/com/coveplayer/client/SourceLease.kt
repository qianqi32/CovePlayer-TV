package com.coveplayer.client

import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.common.C
import java.io.IOException

/** 播放会话拥有的远端数据源租约。会话结束时主动关闭所有未完成读取。 */
internal class SourceLease {
    private val active = linkedSetOf<DataSource>()
    private var closed = false

    fun wrap(factory: DataSource.Factory, readAheadBytes: Int = 0): DataSource.Factory = DataSource.Factory {
        LeasedDataSource(factory, this, readAheadBytes.coerceAtLeast(0))
    }

    @Synchronized
    private fun attach(source: DataSource) {
        if (closed) throw IOException("远端播放租约已释放")
        active.add(source)
    }

    private fun release(source: DataSource) {
        val owned = synchronized(this) { active.remove(source) }
        if (owned || source is SmbMedia.Source) source.close()
    }

    @Synchronized
    private fun owns(source: DataSource) = source in active

    fun close() {
        val sources = synchronized(this) {
            if (closed) return
            closed = true
            active.toList().also { active.clear() }
        }
        sources.forEach {
            if (it is SmbMedia.Source) it.cancelRead()
            else runCatching { it.close() }
        }
    }

    private class LeasedDataSource(
        private val factory: DataSource.Factory, private val lease: SourceLease, private val readAheadBytes: Int
    ) : DataSource {
        private class Read(val source: DataSource) {
            var remaining = C.LENGTH_UNSET.toLong()
            var buffered = 0
            var offset = 0
        }

        @Volatile private var current: Read? = null
        private val listeners = linkedSetOf<TransferListener>()
        private val readAhead by lazy { ByteArray(readAheadBytes) }

        override fun addTransferListener(transferListener: TransferListener) {
            synchronized(this) {
                if (listeners.add(transferListener)) current?.source?.addTransferListener(transferListener)
            }
        }

        override fun open(dataSpec: DataSpec): Long {
            val read = synchronized(this) {
                check(current == null) { "远端数据源已打开" }
                val source = factory.createDataSource()
                listeners.forEach(source::addTransferListener)
                lease.attach(source)
                Read(source).also { current = it }
            }
            try {
                if (!lease.owns(read.source)) throw IOException("远端播放租约已释放")
                val size = read.source.open(dataSpec)
                if (!lease.owns(read.source)) throw IOException("远端读取已取消")
                read.remaining = size
                return size
            } catch (error: Exception) {
                synchronized(this) { if (current === read) current = null }
                runCatching {
                    if (lease.owns(read.source)) lease.release(read.source)
                    else read.source.close()
                }
                throw error
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = current ?: throw IOException("远端数据源未打开")
            if (!lease.owns(read.source)) throw IOException("远端读取已取消")
            if (length == 0) return 0
            if (readAheadBytes == 0) return read.source.read(buffer, offset, length)
            if (read.remaining == 0L) return C.RESULT_END_OF_INPUT
            val wanted = if (read.remaining < 0) length else minOf(length.toLong(), read.remaining).toInt()
            if (read.offset == read.buffered) {
                val fetch = if (read.remaining < 0) readAheadBytes else minOf(readAheadBytes.toLong(), read.remaining).toInt()
                val count = read.source.read(readAhead, 0, fetch)
                if (count <= 0) return count
                read.buffered = count
                read.offset = 0
            }
            val count = minOf(wanted, read.buffered - read.offset)
            readAhead.copyInto(buffer, offset, read.offset, read.offset + count)
            read.offset += count
            if (read.remaining >= 0) read.remaining -= count
            return count
        }

        override fun getUri() = current?.source?.uri
        override fun getResponseHeaders() = current?.source?.responseHeaders.orEmpty()

        override fun close() {
            val read = synchronized(this) { current.also { current = null } }
            if (read != null) lease.release(read.source)
        }
    }
}
