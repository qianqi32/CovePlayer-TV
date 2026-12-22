package com.coveplayer.client

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.EOFException
import java.io.IOException

// 蓝光的 192 字节包带有 4 字节到达时间戳。向 TS 提取器暴露去掉该前缀的可定位视图。
internal class M2tsDataSource(private val upstream: DataSource, private val segment: BluRaySegment) : BaseDataSource(false) {
    private val packets = ByteArray(192 * 256)
    private var current: Uri? = null
    private var remaining = 0L
    private var physicalRemaining = 0L
    private var cursor = 0
    private var limit = 0
    private var layoutUri: Uri? = null
    private var packetSize = 192
    private var prefixSize = 4

    override fun getUri() = current

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        if (layoutUri != dataSpec.uri) {
            detectPacketLayout(dataSpec.uri)
            layoutUri = dataSpec.uri
        }
        cursor = 0
        limit = 0
        val startPacket = segment.firstPacket + dataSpec.position / 188
        val physicalPosition = startPacket * packetSize
        val skip = (dataSpec.position % 188).toInt()
        val segmentLength = segment.endPacket?.let { (it - startPacket).coerceAtLeast(0L) * packetSize }
        val requestedLength = dataSpec.length.takeIf { it >= 0 }?.let {
            ((it + skip + 187L) / 188L) * packetSize
        }
        val physicalLength = when {
            segmentLength != null && requestedLength != null -> minOf(segmentLength, requestedLength)
            else -> segmentLength ?: requestedLength ?: C.LENGTH_UNSET.toLong()
        }
        if (physicalLength == 0L) {
            remaining = 0
            current = dataSpec.uri
            transferStarted(dataSpec)
            return 0
        }
        val size = upstream.open(dataSpec.buildUpon().setPosition(physicalPosition).setLength(physicalLength).build())
        if (size >= 0 && size % packetSize.toLong() != 0L) throw IOException("蓝光片段不是完整的传输包")
        physicalRemaining = if (size >= 0) size else -1L
        remaining = if (size >= 0) {
            (physicalRemaining / packetSize * 188 - skip).coerceAtLeast(0L)
        } else {
            dataSpec.length
        }
        if (dataSpec.length != C.LENGTH_UNSET.toLong() && remaining >= 0) {
            remaining = minOf(remaining, dataSpec.length)
        }
        if (skip != 0) {
            fill()
            cursor = skip
        }
        current = dataSpec.uri
        transferStarted(dataSpec)
        return remaining
    }

    private fun detectPacketLayout(uri: Uri) {
        // 首包同时检查两个常见边界，避免只按文件长度猜测时误判短文件。
        val probe = ByteArray(384)
        var opened = false
        try {
            val size = upstream.open(DataSpec.Builder().setUri(uri).setPosition(0).setLength(probe.size.toLong()).build())
            opened = true
            var read = 0
            while (read < probe.size && (size < 0 || read < size)) {
                val available = if (size < 0) probe.size - read else minOf(probe.size - read, (size - read).toInt())
                val count = upstream.read(probe, read, available)
                if (count <= 0) break
                read += count
            }
            val ts188 = read >= 189 && probe[0] == 0x47.toByte() && probe[188] == 0x47.toByte()
            val ts192 = read >= 197 && probe[4] == 0x47.toByte() && probe[196] == 0x47.toByte()
            when {
                ts192 -> { packetSize = 192; prefixSize = 4 }
                ts188 -> { packetSize = 188; prefixSize = 0 }
                else -> throw IOException("蓝光片段的 TS 包无效")
            }
        } finally {
            if (opened) upstream.close()
        }
    }

    private fun fill() {
        val capacity = packets.size / packetSize * packetSize
        val needed = if (physicalRemaining < 0) capacity else minOf(physicalRemaining, capacity.toLong()).toInt()
        var read = 0
        while (read < needed) {
            val count = upstream.read(packets, read, needed - read)
            if (count < 0) {
                if (physicalRemaining < 0) {
                    physicalRemaining = 0
                    break
                }
                throw EOFException("蓝光片段数据不完整")
            }
            if (count == 0) throw IOException("蓝光片段读取停滞")
            read += count
        }
        if (read % packetSize != 0) throw EOFException("蓝光片段不是完整的传输包")
        if (physicalRemaining > 0) physicalRemaining -= read
        cursor = 0
        limit = 0
        for (offset in 0 until read step packetSize) {
            if (packets[offset + prefixSize] != 0x47.toByte()) throw IOException("蓝光片段的 TS 包无效")
            System.arraycopy(packets, offset + prefixSize, packets, limit, 188)
            limit += 188
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        if (cursor == limit) fill()
        if (cursor == limit) {
            remaining = 0
            return C.RESULT_END_OF_INPUT
        }
        val count = if (remaining < 0) {
            minOf(length, limit - cursor)
        } else {
            minOf(length.toLong(), (limit - cursor).toLong(), remaining).toInt()
        }
        if (count == 0) return C.RESULT_END_OF_INPUT
        System.arraycopy(packets, cursor, buffer, offset, count)
        cursor += count
        if (remaining >= 0) remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun close() {
        try {
            upstream.close()
        } finally {
            if (current != null) {
                current = null
                transferEnded()
            }
        }
    }
}
