package com.coveplayer.client

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.annotation.Keep
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.coveplayer.core.ServerError
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import okhttp3.Request
import java.io.DataInputStream

internal object IsoNative {
    val available: Boolean by lazy {
        try {
            System.loadLibrary("coveiso")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    external fun openVolume(fd: Int): Long
    external fun openRemoteVolume(reader: RemoteIsoReader, length: Long): Long
    external fun closeVolume(volume: Long)
    external fun list(volume: Long, path: String, directories: Boolean): Array<String>?
    external fun openFile(volume: Long, path: String): Long
    external fun size(file: Long): Long
    external fun seek(file: Long, position: Long): Long
    external fun read(file: Long, buffer: ByteArray, offset: Int, length: Int): Int
    external fun closeFile(file: Long)
}

internal class RemoteIsoReader(val size: Long, private val readRange: (Long, ByteArray, Int) -> Unit) {
    private val cache = ByteArray(256 * 1024)
    private var cacheStart = -1L
    private var cacheSize = 0

    @Keep
    fun readAt(position: Long, target: ByteArray, length: Int): Int {
        if (position < 0 || length < 0 || length > target.size || position > size - length) return -1
        var copied = 0
        while (copied < length) {
            val offset = position + copied
            if (offset < cacheStart || offset >= cacheStart + cacheSize) {
                val start = offset / cache.size * cache.size
                val amount = minOf(size - start, cache.size.toLong()).toInt()
                cacheSize = 0
                readRange(start, cache, amount)
                cacheStart = start
                cacheSize = amount
            }
            val found = (offset - cacheStart).toInt()
            val count = minOf(length - copied, cacheSize - found)
            System.arraycopy(cache, found, target, copied, count)
            copied += count
        }
        return copied
    }
}

@Suppress("DEPRECATION_ERROR")
internal fun com.coveplayer.core.HttpsOrigin.remoteIsoReader(uri: Uri,
                                                              headers: Map<String, String>): RemoteIsoReader {
    val url = uri.toString()
    if (!allowsResource(url)) throw ServerError("镜像地址超出服务器范围")
    val client = resourceClient(headers, playback = true).newBuilder().followRedirects(false).followSslRedirects(false).build()
    val contentRange = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
    fun readRange(start: Long, target: ByteArray, length: Int): Long {
        val request = Request.Builder().url(url)
            .header("Range", "bytes=$start-${start + length - 1}")
            .header("Accept-Encoding", "identity").build()
        client.newCall(request).execute().use { response ->
            val range = response.header("Content-Range")?.let(contentRange::matchEntire)
            val first = range?.groupValues?.get(1)?.toLongOrNull()
            val last = range?.groupValues?.get(2)?.toLongOrNull()
            val total = range?.groupValues?.get(3)?.toLongOrNull()
            if (response.code() != 206 || first != start || last != start + length - 1L ||
                total == null || total <= last) throw ServerError("服务器未按请求返回 ISO 文件范围")
            val body = response.body() ?: throw IOException("服务器返回的镜像数据为空")
            DataInputStream(body.byteStream()).use { it.readFully(target, 0, length) }
            return total
        }
    }
    val probe = ByteArray(1)
    val size = readRange(0, probe, 1)
    return RemoteIsoReader(size) { start, target, length ->
        val total = readRange(start, target, length)
        if (total != size) throw IOException("播放期间镜像大小发生变化")
    }
}

internal class BluRayIso(private val resolver: ContentResolver, private val image: Uri,
                         private val remote: ((Uri) -> RemoteIsoReader)? = null) {
    companion object {
        private const val prefix = "cove-disc="
        fun path(uri: Uri): String? = uri.fragment?.takeIf { it.startsWith(prefix) }
            ?.removePrefix(prefix)?.substringBefore(';')
    }

    private val base = image.buildUpon().fragment(null).build()
    private val fileId = Regex("[0-9]{5}")

    private fun open(): Volume {
        if (!IsoNative.available) throw ServerError("请打开解包后的本机 BDMV 目录。ISO 读取需要现代版。")
        val handle = if (remote == null) {
            val descriptor = if (base.scheme == "file") {
                ParcelFileDescriptor.open(File(base.path.orEmpty()), ParcelFileDescriptor.MODE_READ_ONLY)
            } else resolver.openFileDescriptor(base, "r") ?: throw ServerError("无法打开蓝光镜像")
            descriptor.use { IsoNative.openVolume(it.fd) }
        } else {
            val reader = remote.invoke(base)
            IsoNative.openRemoteVolume(reader, reader.size)
        }
        if (handle == 0L) throw ServerError("无法读取 UDF 镜像，请确认文件完整且支持随机读取")
        return Volume(handle)
    }

    private class Volume(private val handle: Long) : Closeable {
        fun names(path: String, directories: Boolean = false) =
            IsoNative.list(handle, path, directories).orEmpty()

        fun file(path: String): EntryFile {
            val file = IsoNative.openFile(handle, path)
            if (file == 0L) throw IOException("无法打开镜像内的蓝光文件")
            return EntryFile(file)
        }

        override fun close() = IsoNative.closeVolume(handle)
    }

    private class EntryFile(private val handle: Long) : InputStream() {
        val size get() = IsoNative.size(handle)
        fun seek(position: Long): Long = IsoNative.seek(handle, position)

        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte, 0, 1) == -1) -1 else byte[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val count = IsoNative.read(handle, buffer, offset, length)
            if (count < 0) throw IOException("蓝光镜像读取失败")
            return if (count == 0) -1 else count
        }

        override fun close() = IsoNative.closeFile(handle)
    }

    private fun <T> withFiles(block: (List<BluRayFile>, List<BluRayFile>, List<BluRayFile>) -> T): T =
        open().use { volume ->
            val root = volume.names("/", true).firstOrNull { it.equals("BDMV", true) }
                ?.let { "/$it" } ?: throw ServerError("镜像中没有 BDMV 目录")
            val directories = volume.names(root, true)
            fun files(directory: String, extension: String): List<BluRayFile> {
                val name = directories.firstOrNull { it.equals(directory, true) } ?: return emptyList()
                val parent = "$root/$name"
                return volume.names(parent).filter {
                    fileId.matches(it.substringBeforeLast('.')) && it.substringAfterLast('.').equals(extension, true)
                }.mapNotNull { filename ->
                    val path = "$parent/$filename"
                    val uri = base.buildUpon().fragment(prefix + path).build()
                    val size = volume.file(path).use { it.size }
                    if (size <= 0) null else BluRayFile(filename, uri, size) { volume.file(path) }
                }
            }
            block(files("PLAYLIST", "mpls"), files("STREAM", "m2ts"), files("CLIPINF", "clpi"))
        }

    fun entries(source: String): List<LocalMedia.Entry> = withFiles { playlists, clips, info ->
        bluRayEntries(BluRayMedia.titles(playlists, clips, info), clips, source)
            .ifEmpty { throw ServerError("镜像中没有可用的蓝光标题或片段") }
    }

    fun title(): BluRayTitle = withFiles { playlists, clips, info ->
        val angle = BluRayMedia.angle(image)
        val playlist = BluRayMedia.playlist(image)
        val selectedPath = path(image)
        val result = clips.firstOrNull { selectedPath != null && path(it.uri) == selectedPath }
            ?.let(BluRayMedia::standalone)
            ?: BluRayMedia.titles(playlists.filter { selectedPath == null || path(it.uri) == selectedPath }, clips, info)
                .firstOrNull { (file, title) ->
                    title.angle == angle && (playlist == null || file.name.equals(playlist, true))
                }?.second
            ?: throw ServerError("无法读取镜像中的蓝光标题或片段")
        val paths = result.segments.associate { it.uri to requireNotNull(path(it.uri)) }
        result.copy(dataSource = DataSource.Factory { Source(paths) })
    }

    private inner class Source(private val paths: Map<Uri, String>) : BaseDataSource(false) {
        private var volume: Volume? = null
        private var file: EntryFile? = null
        private var current: Uri? = null
        private var remaining = 0L

        override fun getUri() = current

        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            val path = paths[dataSpec.uri] ?: throw IOException("文件不属于当前蓝光标题")
            try {
                val disc = this@BluRayIso.open().also { volume = it }
                val entry = disc.file(path).also { file = it }
                val size = entry.size
                if (dataSpec.position > size || entry.seek(dataSpec.position) != dataSpec.position) throw EOFException()
                remaining = size - dataSpec.position
                if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining, dataSpec.length)
                current = dataSpec.uri
                transferStarted(dataSpec)
                return remaining
            } catch (failure: Exception) {
                close()
                throw failure
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return C.RESULT_END_OF_INPUT
            val count = checkNotNull(file).read(buffer, offset, minOf(remaining, length.toLong()).toInt())
            if (count < 0) throw EOFException("蓝光镜像中的片段提前结束")
            remaining -= count
            bytesTransferred(count)
            return count
        }

        override fun close() {
            file?.close()
            file = null
            volume?.close()
            volume = null
            remaining = 0L
            if (current != null) {
                current = null
                transferEnded()
            }
        }
    }
}
