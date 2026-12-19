package com.coveplayer.client

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import com.coveplayer.core.ServerError
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbFile
import jcifs.smb.SmbRandomAccessFile
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.util.Properties

internal class SmbMedia(user: String, password: String) {
    companion object {
        fun directory(address: String): Uri {
            val uri = Uri.parse(address.trimEnd('/') + "/")
            val authority = uri.encodedAuthority.orEmpty()
            if (uri.scheme != "smb" || !authority.matches(Regex("[a-zA-Z0-9._-]+(:[0-9]+)?")) ||
                (':' in authority && uri.port !in 1..65535) || uri.query != null || uri.fragment != null ||
                uri.pathSegments.isEmpty() || uri.pathSegments.any { !validName(it) }) {
                throw ServerError("请输入共享目录，例如 smb://192.168.1.10/Movies/")
            }
            return uri
        }

        private fun validName(name: String) = name != "." && name != ".." &&
            name.isNotBlank() && name.none { it in "/\\?*:\u0000" }
    }

    private val credentials = if (user.isEmpty()) NtlmPasswordAuthenticator() else
        NtlmPasswordAuthenticator(user.substringBefore('\\', ""), user.substringAfter('\\'), password)

    private class Session(uri: Uri, credentials: NtlmPasswordAuthenticator) : Closeable {
        private val context = BaseContext(PropertyConfiguration(Properties().apply {
            setProperty("jcifs.smb.client.minVersion", "SMB202")
            setProperty("jcifs.smb.client.maxVersion", "SMB302")
            setProperty("jcifs.smb.client.useSMB2Negotiation", "true")
            setProperty("jcifs.smb.client.dfs.disabled", "true")
        }))
        // jcifs 使用原始文件名，Android Uri 在保存和传给 Media3 时保留转义。
        val file = try {
            SmbFile("smb://${uri.encodedAuthority}${uri.path}", context.withCredentials(credentials))
        } catch (error: Exception) {
            context.close()
            throw error
        }

        override fun close() {
            try { file.close() } finally { context.close() }
        }
    }

    fun list(folder: LocalMedia.Entry): List<LocalMedia.Entry> = try {
        Session(folder.uri, credentials).use { session ->
            session.file.listFiles().mapNotNull { child ->
                child.use {
                    val name = it.name.trimEnd('/')
                    val directory = it.isDirectory
                    if (!validName(name) || !directory && !isVideoFile(name)) return@mapNotNull null
                    val uri = folder.uri.buildUpon().appendPath(name).build()
                    LocalMedia.Entry(if (directory) Uri.parse("$uri/") else uri, name, directory, folder.source)
                }
            }.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
        }
    } catch (_: SmbAuthException) {
        throw ServerError("SMB 登录失败，请检查域、账号和共享权限")
    } catch (_: IOException) {
        throw ServerError("无法读取 SMB 共享，请检查地址、目录和 SMB2/3 支持")
    }

    inner class Source : BaseDataSource(true) {
        private var session: Session? = null
        private var file: SmbRandomAccessFile? = null
        private var current: Uri? = null
        private var remaining = 0L

        override fun getUri() = current

        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            try {
                val connection = Session(dataSpec.uri, credentials)
                session = connection
                val reader = connection.file.openRandomAccess("r")
                file = reader
                remaining = reader.length() - dataSpec.position
                if (remaining < 0) throw EOFException()
                if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining, dataSpec.length)
                reader.seek(dataSpec.position)
                current = dataSpec.uri
                transferStarted(dataSpec)
                return remaining
            } catch (error: Exception) {
                close()
                throw IOException("无法打开 SMB 视频", error)
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return C.RESULT_END_OF_INPUT
            val count = file!!.read(buffer, offset, minOf(remaining, length.toLong()).toInt())
            if (count < 0) throw EOFException()
            remaining -= count
            bytesTransferred(count)
            return count
        }

        override fun close() {
            try {
                session.use { file?.close() }
            } finally {
                file = null
                session = null
                if (current != null) {
                    current = null
                    transferEnded()
                }
            }
        }
    }
}
