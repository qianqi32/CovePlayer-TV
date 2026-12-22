package com.coveplayer.client

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.coveplayer.core.ServerError
import java.io.InputStream

/** 服务器直接暴露明文 BDMV/PLAYLIST 时的按需蓝光读取器。 */
internal class ServerBluRay(private val playlistUri: Uri, private val data: DataSource.Factory) {
    private val segments = playlistUri.pathSegments
    private val playlistIndex = segments.indexOfLast { it.equals("PLAYLIST", true) }
    private val bdmvIndex = playlistIndex - 1

    private fun ensureLayout() {
        if (playlistIndex <= 0 || bdmvIndex < 0 ||
            !segments.getOrNull(bdmvIndex).orEmpty().equals("BDMV", true) ||
            !playlistUri.lastPathSegment.orEmpty().endsWith(".mpls", true)) {
            throw ServerError("服务器播放地址不是可读取的 BDMV 播放列表")
        }
    }

    private fun sibling(directory: String, filename: String): Uri {
        val encoded = playlistUri.encodedPath.orEmpty().trim('/').split('/')
        val root = encoded.take(bdmvIndex + 1).joinToString("/", prefix = "/")
        return playlistUri.buildUpon().encodedPath("$root/$directory/$filename").build()
    }

    private fun file(name: String, uri: Uri, probeOnly: Boolean = false): BluRayFile =
        BluRayFile(name, uri, -1) {
            FileStream(data, uri, if (probeOnly) 192L * 5 else C.LENGTH_UNSET.toLong())
        }

    fun title(): BluRayTitle {
        ensureLayout()
        val playlist = file(playlistUri.lastPathSegment.orEmpty(), playlistUri)
        val title = BluRayMedia.title(playlist,
            clip = { id -> file("$id.m2ts", sibling("STREAM", "$id.m2ts"), probeOnly = true) },
            info = { id -> file("$id.clpi", sibling("CLIPINF", "$id.clpi")) })
            ?: throw ServerError("服务器蓝光播放列表无法解析，请改用 M2TS 或转码")
        return title.copy(dataSource = DataSource.Factory { data.createDataSource() })
    }

    private class FileStream(factory: DataSource.Factory, uri: Uri, length: Long) : InputStream() {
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
