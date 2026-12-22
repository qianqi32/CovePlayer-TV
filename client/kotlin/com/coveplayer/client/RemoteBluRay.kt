package com.coveplayer.client

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.coveplayer.core.ServerError
import java.io.InputStream

internal class RemoteBluRay(
    private val list: (LocalMedia.Entry, (String) -> Boolean) -> List<LocalMedia.Entry>,
    private val data: DataSource.Factory
) {
    private val id = Regex("[0-9]{5}")
    private val directoryNames = setOf("PLAYLIST", "STREAM", "CLIPINF")

    private fun files(folder: LocalMedia.Entry, entry: LocalMedia.Entry? = null, deadline: Long = Long.MAX_VALUE):
        Triple<List<BluRayFile>, List<BluRayFile>, List<BluRayFile>> {
        // 远端目录可能同时包含同名的普通文件夹。只接受 BDMV 的三个固定子目录，
        // 并按 URI 去重，避免 WebDAV 返回重复 href 时重复解析同一片段。
        val directories = list(folder) { false }
            .filter { it.folder && it.name.uppercase() in directoryNames }
            .distinctBy { it.uri.toString() }
        fun byExtension(directory: String, extension: String, probeOnly: Boolean = false): List<BluRayFile> {
            val parents = directories.filter { it.name.equals(directory, true) }
            if (parents.isEmpty()) return emptyList()
            val parent = parents.first()
            val entries = list(parent) { it.substringAfterLast('.', "").equals(extension, true) }
            return entries.filter { file ->
                val name = file.uri.lastPathSegment.orEmpty()
                !file.folder && name.endsWith(".$extension", true) && id.matches(name.substringBeforeLast('.')) &&
                    (entry == null || extension != "mpls" || file.uri.toString() == entry.uri.toString())
            }.map { file ->
                BluRayFile(file.uri.lastPathSegment.orEmpty(), file.uri, -1) {
                    if (Thread.currentThread().isInterrupted || SystemClock.elapsedRealtime() >= deadline) {
                        throw java.io.InterruptedIOException("蓝光标题读取已停止")
                    }
                    FileStream(data, file.uri, if (probeOnly) 192L * 5 else C.LENGTH_UNSET.toLong())
                }
            }.distinctBy { it.uri.toString() }
        }
        return Triple(byExtension("PLAYLIST", "mpls"), byExtension("STREAM", "m2ts", true),
            byExtension("CLIPINF", "clpi"))
    }

    fun entries(folder: LocalMedia.Entry): List<LocalMedia.Entry> {
        val (playlists, clips, info) = files(folder)
        return bluRayEntries(BluRayMedia.titles(playlists, clips, info), clips, folder.source)
    }

    fun serverTitles(folder: LocalMedia.Entry, preferred: String?, playbackData: DataSource.Factory):
        List<Pair<String, BluRayTitle>> {
        val (playlists, clips, info) = files(folder, deadline = SystemClock.elapsedRealtime() + 18_000L)
        // 先解析上次播放的列表；目录很大或线路慢时，优先保住原来的续播标题。
        val lastPlaylist = preferred?.substringBefore(':')
        val last = playlists.firstOrNull { it.name == lastPlaylist }
        val previous = if (last != null) BluRayMedia.titles(listOf(last), clips, info) else emptyList()
        val others = BluRayMedia.titles(playlists.filter { it != last }, clips, info)
        return (previous + others).sortedByDescending { it.second.durationUs }.map { (file, title) ->
            "${file.name}:${title.angle}" to title.copy(dataSource = playbackData)
        }
    }

    fun title(entry: LocalMedia.Entry): BluRayTitle? {
        val filename = entry.uri.lastPathSegment.orEmpty()
        if (filename.endsWith(".m2ts", true)) {
            val file = BluRayFile(filename, entry.uri, 0) { FileStream(data, entry.uri, 192L * 5) }
            return BluRayMedia.standalone(file)?.copy(dataSource = DataSource.Factory { data.createDataSource() })
        }
        val cleanEntryUri = entry.uri.buildUpon().fragment(null).build()
        val segments = cleanEntryUri.pathSegments
        val playlistIndex = segments.indexOfLast { it.equals("PLAYLIST", true) }
        val bdmvIndex = playlistIndex - 1
        if (playlistIndex <= 0 || bdmvIndex < 0 ||
            !segments.getOrNull(bdmvIndex).orEmpty().equals("BDMV", true) ||
            segments.lastOrNull().orEmpty().substringAfterLast('.', "").equals("mpls", true).not()) {
            throw ServerError("播放列表不在蓝光目录中")
        }
        val encodedPath = entry.uri.encodedPath.orEmpty().trimEnd('/')
        val playlistPath = encodedPath.substringBeforeLast('/')
        val bdmv = playlistPath.substringBeforeLast('/')
        val bdmvUri = cleanEntryUri.buildUpon().encodedPath("$bdmv/").build()
        val (playlists, clips, info) = files(LocalMedia.Entry(bdmvUri, "BDMV", true, entry.source),
            LocalMedia.Entry(cleanEntryUri, entry.name, false, entry.source))
        val angle = BluRayMedia.angle(entry.uri)
        val selectedPlaylist = BluRayMedia.playlist(entry.uri)
        return BluRayMedia.titles(playlists, clips, info).firstOrNull { (file, title) ->
            title.angle == angle && (selectedPlaylist == null || file.name.equals(selectedPlaylist, true))
        }?.second
            ?.copy(dataSource = DataSource.Factory { data.createDataSource() })
            ?: throw ServerError("蓝光标题无法读取，请返回目录选择可用片段")
    }

    private class FileStream(factory: DataSource.Factory, uri: Uri, length: Long = C.LENGTH_UNSET.toLong()) : InputStream() {
        private val source = factory.createDataSource()

        init {
            try {
                source.open(DataSpec.Builder().setUri(uri).setLength(length).build())
            } catch (failure: Exception) {
                source.close()
                throw failure
            }
        }

        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte, 0, 1) == -1) -1 else byte[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int) = source.read(buffer, offset, length)
        override fun close() = source.close()
    }
}
