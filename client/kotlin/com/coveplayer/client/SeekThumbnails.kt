@file:Suppress("DEPRECATION_ERROR")

package com.coveplayer.client

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Handler
import android.util.LruCache
import com.coveplayer.core.Server
import com.coveplayer.core.Stream
import com.coveplayer.core.TrickplayTile
import com.coveplayer.core.Video
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response

private val seekHttp = http.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()
private val seekDecoder = Executors.newSingleThreadExecutor()

internal class SeekThumbnails private constructor(
    private val handler: Handler,
    private val server: Server?,
    private val capture: ((Long) -> Bitmap?)?,
    private val stream: Stream,
    private val tile: TrickplayTile?,
    private val lowMemory: Boolean,
    private val show: (Bitmap?) -> Unit
) {
    private var position: Long? = null
    private var loaded: Archive? = null
    private var loading: Call? = null
    private var loadingIndex = -1
    private var failedIndex = -1
    private var decoding = false
    @Volatile private var closed = false
    private val cache = object : LruCache<Int, Bitmap>(if (lowMemory) 512 * 1024 else 2 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }
    private var updateScheduled = false
    private val update = Runnable {
        updateScheduled = false
        display()
    }

    fun preview(at: Long) {
        position = at
        val index = frame(at)
        val cached = index?.let(cache::get)
        show(cached)
        // 保留已排队的更新，长按方向键时也能不断刷新。
        if (cached == null && !updateScheduled) {
            updateScheduled = true
            handler.postDelayed(update, 40)
        }
    }

    fun clear() {
        position = null
        handler.removeCallbacks(update)
        updateScheduled = false
        show(null)
    }

    fun close() {
        closed = true
        clear()
        loading?.cancel()
        loading = null
        loaded = null
        cache.evictAll()
    }

    private fun frame(at: Long): Int? = if (tile == null) loaded?.bif?.frame(at)
        else (at / tile.intervalMs).coerceIn(0, (tile.count - 1).toLong()).toInt()

    private fun display() {
        val at = position ?: return
        val frame = frame(at)
        if (frame != null) cache.get(frame)?.let {
            show(it)
            return
        }
        val index = if (tile == null) 0 else requireNotNull(frame) / (tile.columns * tile.rows)
        if (server == null || failedIndex == index || loaded?.invalidFrame == frame && frame != null) {
            val read = capture ?: return
            val key = -1 - (at / 1000).toInt()
            cache.get(key)?.let { show(it); return }
            if (decoding) return
            decoding = true
            seekDecoder.execute {
                val bitmap = if (closed) null else runCatching { read(at) }.getOrNull()
                handler.post {
                    decoding = false
                    if (closed) return@post
                    if (bitmap != null) cache.put(key, bitmap)
                    if (position == at) show(bitmap) else display()
                }
            }
            return
        }
        if (loaded?.index != index) {
            if (index != failedIndex && (loading == null || loadingIndex != index)) fetch(index)
            return
        }
        val archive = loaded ?: return
        if (decoding || frame == null || archive.invalidFrame == frame) return
        decoding = true
        seekDecoder.execute {
            val picture = runCatching { archive.decode(tile, frame) }.getOrNull()
            handler.post {
                decoding = false
                if (closed) return@post
                if (picture != null) cache.put(frame, picture) else archive.invalidFrame = frame
                display()
            }
        }
    }

    private fun fetch(index: Int) {
        loading?.cancel()
        val server = server ?: return
        val url = server.previewUrl(stream.itemId, stream.sourceId, tile?.width ?: 320, index.takeIf { tile != null })
        if (!server.sameServer(url)) return
        val request = Request.Builder().url(url)
        server.headers.forEach { (name, value) -> request.header(name, value) }
        val limit = (if (tile != null) 4 else if (lowMemory) 6 else 16) * 1024 * 1024
        val call = seekHttp.newCall(request.build())
        loading = call
        loadingIndex = index
        fun complete(archive: Archive?) = handler.post {
            if (closed || loading !== call) return@post
            loading = null
            if (archive == null) failedIndex = index else loaded = archive
            display()
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { complete(null) }
            override fun onResponse(call: Call, response: Response) {
                val archive = runCatching {
                    response.use {
                        val body = it.body()
                        if (!it.isSuccessful || body == null || body.contentLength() > limit) return@use null
                        val source = body.source()
                        if (source.request(limit.toLong() + 1)) return@use null
                        val bytes = source.readByteArray()
                        val bif = if (tile == null) BifIndex.read(bytes) ?: return@use null else null
                        Archive(index, bytes, bif)
                    }
                }.getOrNull()
                complete(archive)
            }
        })
    }

    private class Archive(val index: Int, val bytes: ByteArray, val bif: BifIndex?) {
        var invalidFrame: Int? = null

        fun decode(tile: TrickplayTile?, frame: Int): Bitmap? {
            if (tile == null) return bif?.decode(frame)
            val offset = frame % (tile.columns * tile.rows)
            val left = offset % tile.columns * tile.width
            val top = offset / tile.columns * tile.height
            @Suppress("DEPRECATION")
            val decoder = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
            return try {
                if (decoder.width > 8192 || decoder.height > 8192 ||
                    decoder.width < left + tile.width || decoder.height < top + tile.height) return null
                decoder.decodeRegion(Rect(left, top, left + tile.width, top + tile.height),
                    BitmapFactory.Options().apply { inSampleSize = sampleSize(tile.width, tile.height) })
            } finally {
                decoder.recycle()
            }
        }
    }

    private class BifIndex(private val data: ByteBuffer, private val count: Int, private val unitMs: Long) {
        private fun timestamp(frame: Int) = data.getInt(64 + frame * 8).toLong() and 0xffffffffL
        private fun offset(frame: Int) = data.getInt(68 + frame * 8)

        fun frame(at: Long): Int {
            var left = 0
            var right = count
            while (left < right) {
                val middle = (left + right) ushr 1
                if (timestamp(middle) <= at / unitMs) left = middle + 1 else right = middle
            }
            return (left - 1).coerceAtLeast(0)
        }

        fun decode(frame: Int): Bitmap? {
            val start = offset(frame)
            val length = offset(frame + 1) - start
            if (length !in 1..512 * 1024) return null
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data.array(), start, length, options)
            if (options.outWidth !in 1..2048 || options.outHeight !in 1..2048) return null
            options.inSampleSize = sampleSize(options.outWidth, options.outHeight)
            options.inJustDecodeBounds = false
            return BitmapFactory.decodeByteArray(data.array(), start, length, options)
        }

        companion object {
            private val magic = byteArrayOf(0x89.toByte(), 0x42, 0x49, 0x46, 13, 10, 26, 10)

            fun read(bytes: ByteArray): BifIndex? {
                if (bytes.size < 80 || magic.indices.any { bytes[it] != magic[it] }) return null
                val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val count = data.getInt(12)
                if (data.getInt(8) != 0 || count !in 1..200_000) return null
                var previousOffset = 64 + (count + 1) * 8
                var previousTime = -1L
                if (previousOffset > bytes.size) return null
                val unit = (data.getInt(16).toLong() and 0xffffffffL).takeIf { it > 0 } ?: 1000L
                val index = BifIndex(data, count, unit)
                for (i in 0..count) {
                    val offset = index.offset(i)
                    val time = index.timestamp(i)
                    if (offset !in previousOffset..bytes.size ||
                        (i > 0 && offset == previousOffset) || time <= previousTime) return null
                    previousOffset = offset
                    previousTime = time
                }
                return index.takeIf { previousTime == 0xffffffffL }
            }
        }
    }

    companion object {
        fun open(handler: Handler, server: Server?, stream: Stream, video: Video, lowMemory: Boolean,
                 context: android.content.Context, settings: android.content.SharedPreferences,
                 show: (Bitmap?) -> Unit): SeekThumbnails? {
            val tile = video.trickplay.entries.firstOrNull { it.key.equals(stream.sourceId, true) }?.value
                ?.filter { it.valid }?.minByOrNull { kotlin.math.abs(it.width - if (lowMemory) 160 else 320) }
            val archive = server?.takeIf { stream.itemId == video.id && stream.sourceId.isNotBlank() &&
                stream.method in setOf("DirectPlay", "DirectStream", "Transcode") && (!it.account.jellyfin || tile != null) }
            val mode = settings.getString("seekCapture", "关闭")
            val reader = if (mode == "关闭" || stream.hls) null else
                frameReader(context.applicationContext, stream, mode == "全部片源")
            if (reader == null && archive == null) return null
            return SeekThumbnails(handler, archive, reader, stream, tile, lowMemory, show)
        }

        private fun sampleSize(width: Int, height: Int): Int {
            var sample = 1
            while (width / sample > 384 || height / sample > 256) sample *= 2
            return sample
        }
    }
}
