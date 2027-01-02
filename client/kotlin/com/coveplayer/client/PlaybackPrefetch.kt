package com.coveplayer.client

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

internal fun canWarmNext(ready: Boolean, privateMode: Boolean, wifiOnly: Boolean, wifi: Boolean,
                         position: Long, duration: Long) =
    ready && !privateMode && (!wifiOnly || wifi) &&
        (position >= 60_000L || duration > 0 && position >= (duration + 1) / 2)

@Suppress("DEPRECATION")
internal fun Context.onWifi(): Boolean {
    val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
    val network = manager.activeNetworkInfo
    return network?.isConnected == true && network.type == android.net.ConnectivityManager.TYPE_WIFI
}

internal object PlaybackPrefetch {
    private const val MAX_CACHE_BYTES = 320L * 1024 * 1024
    private const val LOW_CACHE_BYTES = 16L * 1024 * 1024
    private const val WARM_BYTES = 512L * 1024
    private const val MAX_WARM_BYTES = 4L * 1024 * 1024
    private const val INDEX_BYTES = 4L * 1024 * 1024
    private val executor = Executors.newSingleThreadExecutor()
    private val downloads = Executors.newFixedThreadPool(3)
    private var cache: SimpleCache? = null
    private var active = 0

    private fun cache(context: Context): SimpleCache = cache ?: SimpleCache(
        File(context.applicationContext.cacheDir, "playback-prefetch"),
        LeastRecentlyUsedCacheEvictor(if (context.reducedMemory()) LOW_CACHE_BYTES else MAX_CACHE_BYTES),
        StandaloneDatabaseProvider(context.applicationContext)).also { cache = it }

    @Synchronized
    fun open(context: Context, upstream: DataSource.Factory, server: com.coveplayer.core.Server?,
             stream: com.coveplayer.core.Stream, enabled: Boolean, mib: Int = 0): Session? {
        if (!enabled || server == null || stream.live || stream.hls || stream.method !in setOf("DirectPlay", "DirectStream")) return null
        val uri = Uri.parse(stream.url)
        val path = uri.path.orEmpty().lowercase()
        if (uri.scheme !in listOf("https", "http") || path.endsWith(".m3u8") || path.endsWith(".mpd") ||
            stream.discImage || stream.discPlaylist || stream.discDirectory) return null
        if (!stream.strm && path.substringAfterLast('.') !in setOf("mkv", "mp4", "m4v")) return null
        if (!server.origin.allowsResource(stream.url)) return null
        // 线路、用户和媒体源共同决定缓存身份，避免不同账户读取同一网址的缓存。
        val account = server.account
        val headers = stream.headers.toSortedMap(String.CASE_INSENSITIVE_ORDER)
            .flatMap { (name, value) -> listOf(name.lowercase(java.util.Locale.ROOT), value) }
        val scope = org.json.JSONArray(listOf(account.address, account.deviceId, account.userId, account.token,
            stream.itemId, stream.sourceId, stream.url, stream.method) + headers).toString()
        val key = UUID.nameUUIDFromBytes(scope.toByteArray(Charsets.UTF_8)).toString()
        return try {
            val bounded = server.origin.httpRangeSource(stream.headers, callTimeoutSeconds = 8)
            Session(cache(context), upstream, bounded, stream.url, key, if (context.reducedMemory()) minOf(mib, 8) else mib).also { active++ }
        } catch (_: Exception) {
            null
        }
    }

    // 清理与后台预热共用队列。播放中拒绝清理，防止播放器持有已释放的缓存实例。
    fun clear(context: Context): Boolean = executor.submit<Boolean> {
        synchronized(this) {
            if (active != 0) return@synchronized false
            val local = cache(context)
            local.keys.forEach { local.removeResource(it) }
            local.cacheSpace == 0L
        }
    }.get()

    /**
     * 在当前播放期间为下一集建立同一缓存命名空间的起始预读。
     * 预读失败只影响缓存，不影响当前播放和连播流程。
     */
    fun warmNext(context: Context, server: com.coveplayer.core.Server,
                 mib: Int = 0, prepare: () -> com.coveplayer.core.Stream?): java.util.concurrent.Future<*> =
        executor.submit {
            if (privatePlayback || context.reducedMemory()) return@submit
            val stream = runCatching(prepare).getOrNull() ?: return@submit
            if (privatePlayback || Thread.currentThread().isInterrupted) return@submit
            val upstream = server.origin.mediaDataSource(stream.headers)
            val session = open(context, upstream, server, stream, enabled = true, mib = mib) ?: return@submit
            try { session.warmNow(stream.positionMs, null) } finally { session.close() }
        }

    internal class Session(private val local: SimpleCache, upstream: DataSource.Factory, bounded: DataSource.Factory,
                           private val url: String, private val key: String, private val mib: Int) {
        private val lease = SourceLease()
        private val warmUpstream = lease.wrap(bounded)
        private val hits = AtomicLong()
        @Volatile private var closed = false
        private val writers = java.util.concurrent.CopyOnWriteArrayList<CacheWriter>()
        @Volatile private var status = "等待预热"
        private var total = C.LENGTH_UNSET.toLong()
        private var supportsRanges = false
        private var manifest = false
        private var seekMap: SeekMap? = null
        private val ranges = mutableSetOf<Long>()
        private var warmBytes = WARM_BYTES

        private fun factory(source: DataSource.Factory) = CacheDataSource.Factory().setCache(local)
            .setUpstreamDataSourceFactory(source)
            .setCacheKeyFactory { spec -> if (spec.uri.toString() == url) key else "$key:${spec.uri}" }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        // 播放只读取预热数据，未命中直接走原有网络，避免持续写入整部影片。
        val data: DataSource.Factory = factory(upstream).setCacheWriteDataSinkFactory(null)
            .setEventListener(object : CacheDataSource.EventListener {
                override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long) {
                    hits.addAndGet(cachedBytesRead)
                }
                override fun onCacheIgnored(reason: Int) = Unit
            })

        fun state(): String = "$status · ${if (hits.get() > 0) "已命中 ${hits.get() / 1024} KiB" else "尚未命中"}"

        @Volatile private var warmVersion = 0L

        fun warm(startMs: Long, endMs: Long?) {
            val version = ++warmVersion
            executor.execute { if (version == warmVersion) warmNow(startMs, endMs) }
        }

        fun warmNow(startMs: Long, endMs: Long?) {
            if (closed || Thread.currentThread().isInterrupted) return
            status = "预热中"
            try {
                if (ranges.isEmpty()) {
                    val probe = warmUpstream.createDataSource()
                    total = try {
                        probe.open(DataSpec.Builder().setUri(url).setLength(1).build())
                        val headers = probe.responseHeaders
                        val contentRange = headers.entries.firstOrNull { it.key.equals("Content-Range", true) }
                            ?.value?.singleOrNull()?.takeIf { it.startsWith("bytes 0-0/") }
                        val size = contentRange?.substringAfter('/')?.toLongOrNull()?.takeIf { it > 0 }
                        supportsRanges = size != null
                        manifest = headers.entries.any { (name, values) ->
                            name.equals("Content-Type", true) && values.any {
                                it.contains("mpegurl", true) || it.contains("dash+xml", true)
                            }
                        }
                        size ?: C.LENGTH_UNSET.toLong()
                    } finally { probe.close() }
                    if (manifest) {
                        status = "流式清单，跳过预热"
                        return
                    }
                    warmRange(0, small = startMs > 0)
                    if (supportsRanges && total > WARM_BYTES * 2) runCatching { warmRange(total - WARM_BYTES, small = true) }
                    if (!closed && supportsRanges && total > 0) seekMap = runCatching { readSeekMap() }.getOrNull()
                }
                val map = seekMap
                if (map != null && map.isSeekable) {
                    listOfNotNull(startMs.takeIf { it > 0 }, endMs).forEach { ms ->
                        val timeUs = (ms.coerceAtMost(Long.MAX_VALUE / 1000) * 1000).coerceAtLeast(0)
                        warmRange(map.getSeekPoints(timeUs).first.position, small = ms == endMs)
                    }
                }
                if (!closed) status = when {
                    map?.isSeekable == true -> "索引预热完成"
                    supportsRanges -> "文件范围预热完成"
                    else -> "文件起始预热完成"
                }
            } catch (_: Exception) {
                if (!closed) status = "预热中断，正常网络播放"
            }
        }

        private fun warmRange(position: Long, small: Boolean = false) {
            if (closed || Thread.currentThread().isInterrupted || position < 0 || (total >= 0 && position >= total) || !ranges.add(position)) return
            val parallel = supportsRanges && !small && mib > 0
            val target = if (parallel) mib * 1024L * 1024 else warmBytes
            val length = if (total >= 0) minOf(target, total - position) else target
            val chunk = if (parallel) 2L * 1024 * 1024 else length
            val jobs = (0L until length step chunk).map { offset ->
                downloads.submit {
                    if (closed || Thread.currentThread().isInterrupted) return@submit
                    val source = factory(warmUpstream).createDataSource()
                    val spec = DataSpec.Builder().setUri(url).setPosition(position + offset)
                        .setLength(minOf(chunk, length - offset)).build()
                    val task = CacheWriter(source, spec, null, null)
                    writers.add(task)
                    try {
                        if (!closed) task.cache()
                    } finally {
                        writers.remove(task)
                        source.close()
                    }
                }
            }
            try {
                jobs.forEach { it.get() }
                if (!closed && ranges.size > 1) warmBytes = (warmBytes * 2).coerceAtMost(MAX_WARM_BYTES)
            } catch (error: Exception) {
                jobs.forEach { it.cancel(true) }
                ranges.remove(position)
                throw error
            }
        }

        // 从 MKV/MP4 的真实索引获取字节落点。最多读取 4 MiB，禁止按码率猜测时间位置。
        private fun readSeekMap(): SeekMap? {
            val source = warmUpstream.createDataSource()
            var remaining = INDEX_BYTES
            var result: SeekMap? = null
            fun input(position: Long): DefaultExtractorInput {
                source.open(DataSpec.Builder().setUri(url).setPosition(position).setLength(minOf(remaining, total - position)).build())
                return DefaultExtractorInput(DataReader { buffer, offset, length ->
                    if (closed || Thread.currentThread().isInterrupted || remaining <= 0) throw IOException("索引读取已结束")
                    source.read(buffer, offset, minOf(length.toLong(), remaining).toInt()).also {
                        if (it > 0) remaining -= it
                    }
                }, position, total)
            }
            val candidates = DefaultExtractorsFactory().createExtractors().filter { it is MatroskaExtractor || it is Mp4Extractor }
            try {
                var current = input(0)
                val extractor = candidates.firstOrNull { candidate ->
                    try { candidate.sniff(current) } catch (_: IOException) { false }
                    finally { current.resetPeekPosition() }
                } ?: return null
                extractor.init(object : ExtractorOutput {
                    override fun track(id: Int, type: Int) = prefetchDiscardTrack()
                    override fun endTracks() = Unit
                    override fun seekMap(seekMap: SeekMap) { result = seekMap }
                })
                val seek = PositionHolder()
                var redirects = 0
                while (!closed && result == null && remaining > 0) {
                    when (extractor.read(current, seek)) {
                        Extractor.RESULT_END_OF_INPUT -> break
                        Extractor.RESULT_SEEK -> {
                            if (++redirects > 8 || seek.position !in 0 until total) break
                            source.close()
                            current = input(seek.position)
                        }
                    }
                }
                return result
            } finally {
                try { source.close() } finally { candidates.forEach { it.release() } }
            }
        }

        fun close() {
            synchronized(PlaybackPrefetch) {
                if (closed) return
                closed = true
                writers.forEach { it.cancel() }
                active--
            }
            lease.close()
        }
    }
}
