package com.coveplayer.client

import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import com.coveplayer.core.ServerError
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbFile
import jcifs.smb.SmbFileInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Properties
import java.net.InetSocketAddress
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class SmbMedia(user: String, password: String) {
    companion object {
        data class DiscoveredHost(val address: String, val name: String? = null, val shareCount: Int? = null)

        fun discoverHosts(context: Context): List<DiscoveredHost> {
            val lowMemory = context.reducedMemory()
            val addresses = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .asSequence()
                .filter {
                    val name = it.name.lowercase()
                    it.isUp && !it.isLoopback && !it.isVirtual && !it.isPointToPoint &&
                        listOf("tun", "tap", "ppp", "vpn", "wg", "rmnet", "ccmni").none(name::startsWith)
                }
                .flatMap { it.interfaceAddresses.asSequence() }
                .filter { it.address is Inet4Address && it.networkPrefixLength in 1..31 &&
                    !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress && !it.address.isAnyLocalAddress }
                .toList()
            val maxHosts = if (lowMemory) 256 else 1024
            val perAddress = maxOf(1, maxHosts / addresses.size.coerceAtLeast(1))
            val local = addresses.mapTo(hashSetOf()) { it.address.hostAddress }
            val targets = addresses.asSequence()
                .flatMap { address ->
                    subnetHosts(address.address as Inet4Address, address.networkPrefixLength.toInt())
                        .asSequence().filterNot(local::contains).take(perAddress)
                }
                .take(maxHosts)
                .toSet()
            val executor = Executors.newFixedThreadPool(if (lowMemory) 9 else 33)
            try {
                val mdns = executor.submit<List<DiscoveredHost>> { discoverMdns(context) }
                val scans = executor.invokeAll(targets.map { address -> Callable {
                    val name = probeNetBiosName(address)
                    if (probeTcp(address) || name != null) DiscoveredHost(address, name) else null
                } }, 8, TimeUnit.SECONDS)
                val scanned = scans.mapNotNull { if (it.isCancelled) null else runCatching { it.get() }.getOrNull() }
                val discovered = runCatching { mdns.get(1, TimeUnit.SECONDS) }.getOrDefault(emptyList())
                val hosts = (scanned + discovered).groupBy { it.address }.values.map { hosts ->
                    hosts.lastOrNull { it.name != null } ?: hosts.first()
                }.sortedBy { host ->
                    host.address.split('.').fold(0L) { value, part -> value * 256 + part.toInt() }
                }
                val candidates = hosts.take(if (lowMemory) 8 else 24)
                val counted = executor.invokeAll(candidates.map { host -> Callable {
                    val count = runCatching {
                        Session(directory(host.address), null, discovery = true).use { session ->
                            session.file.listFiles().count { share -> share.use { !it.name.trimEnd('/').endsWith('$') } }
                        }
                    }.getOrNull()
                    host.copy(shareCount = count)
                } }, 1800, TimeUnit.MILLISECONDS)
                return hosts.mapIndexed { index, host ->
                    val result = counted.getOrNull(index)
                    if (result == null || result.isCancelled) host else runCatching { result.get() }.getOrDefault(host)
                }
            } finally {
                executor.shutdownNow()
            }
        }

        private fun subnetHosts(address: Inet4Address, prefix: Int): Sequence<String> {
            val ip = address.address.fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 0xff) }
            val hostMask = (1L shl (32 - prefix)) - 1
            val network = ip and hostMask.inv()
            val first = network + if (prefix == 31) 0 else 1
            val last = (network or hostMask) - if (prefix == 31) 0 else 1
            // 大网段优先检查本机附近的地址，由调用方限制每张网卡的扫描数量。
            return sequence {
                for (distance in 1L..maxOf(ip - first, last - ip)) {
                    if (ip - distance >= first) yield(ip - distance)
                    if (ip + distance <= last) yield(ip + distance)
                }
            }.map { value ->
                "${value ushr 24 and 0xff}.${value ushr 16 and 0xff}.${value ushr 8 and 0xff}.${value and 0xff}"
            }
        }

        private fun probeTcp(address: String): Boolean = try {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(address, 445), 220)
            } finally {
                runCatching { socket.close() }
            }
            true
        } catch (_: IOException) { false } catch (_: SecurityException) { false }

        private fun probeNetBiosName(address: String): String? = try {
            val query = byteArrayOf(0x12, 0x34, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0) +
                byteArrayOf(0x20) + encodeNetBiosName() + byteArrayOf(0, 0, 0x21, 0, 1)
            val socket = DatagramSocket()
            try {
                socket.soTimeout = 220
                socket.connect(InetSocketAddress(address, 137))
                socket.send(DatagramPacket(query, query.size))
                val response = ByteArray(512)
                val packet = DatagramPacket(response, response.size)
                socket.receive(packet)
                parseNetBiosName(response, packet.length)
            } finally {
                runCatching { socket.close() }
            }
        } catch (_: IOException) { null } catch (_: SecurityException) { null }

        private fun parseNetBiosName(bytes: ByteArray, length: Int): String? {
            fun u8(at: Int) = bytes[at].toInt() and 0xff
            fun u16(at: Int) = (u8(at) shl 8) or u8(at + 1)
            if (length < 12 || u16(0) != 0x1234 || u16(2) and 0x800f != 0x8000) return null
            var cursor = 12
            fun skipName(): Boolean {
                while (cursor < length) {
                    val size = u8(cursor++)
                    if (size == 0) return true
                    if (size and 0xc0 == 0xc0) return cursor++ < length
                    if (size > 63 || size > length - cursor) return false
                    cursor += size
                }
                return false
            }
            repeat(u16(4)) {
                if (!skipName() || length - cursor < 4) return null
                cursor += 4
            }
            repeat(u16(6)) {
                if (!skipName() || length - cursor < 10) return null
                val type = u16(cursor)
                val recordLength = u16(cursor + 8)
                val start = cursor + 10
                cursor = start + recordLength
                if (cursor > length) return null
                if (type != 0x21 || recordLength < 1) return@repeat
                val count = u8(start)
                if (count > (recordLength - 1) / 18) return null
                var workstation: String? = null
                for (index in 0 until count) {
                    val at = start + 1 + index * 18
                    if (u16(at + 16) and 0x8000 != 0) continue
                    val name = String(bytes, at, 15, Charsets.US_ASCII).trim()
                    if (name.isBlank() || name == "*" || name.any { it !in ' '..'~' }) continue
                    when (u8(at + 15)) {
                        0x20 -> return name
                        0 -> if (workstation == null) workstation = name
                    }
                }
                if (workstation != null) return workstation
            }
            return null
        }

        private fun encodeNetBiosName(): ByteArray {
            val name = ByteArray(16) { 0x20 }
            name[0] = 0x2a
            val encoded = ByteArray(32)
            for (index in name.indices) {
                val value = name[index].toInt() and 0xff
                encoded[index * 2] = (0x41 + (value ushr 4)).toByte()
                encoded[index * 2 + 1] = (0x41 + (value and 0x0f)).toByte()
            }
            return encoded
        }

        private fun discoverMdns(context: Context): List<DiscoveredHost> {
            val manager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return emptyList()
            val found = java.util.Collections.synchronizedMap(linkedMapOf<String, DiscoveredHost>())
            val done = java.util.concurrent.CountDownLatch(1)
            lateinit var listener: NsdManager.DiscoveryListener
            listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit
                override fun onServiceFound(service: NsdServiceInfo) {
                    runCatching { manager.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            val host = serviceInfo.host as? Inet4Address ?: return
                            if (host.isLoopbackAddress || host.isLinkLocalAddress || host.isAnyLocalAddress) return
                            val address = host.hostAddress ?: return
                            found[address] = DiscoveredHost(address, serviceInfo.serviceName?.takeIf(String::isNotBlank))
                        }
                    }) }
                }
                override fun onServiceLost(service: NsdServiceInfo) = Unit
                override fun onDiscoveryStopped(serviceType: String) { done.countDown() }
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { done.countDown() }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { done.countDown() }
            }
            return try {
                manager.discoverServices("_smb._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
                done.await(900, TimeUnit.MILLISECONDS)
                synchronized(found) { found.values.toList() }
            } catch (_: Exception) {
                emptyList()
            } finally {
                runCatching { manager.stopServiceDiscovery(listener) }
            }
        }

        fun directory(address: String): Uri {
            val raw = address.trim()
            val normalized = (if ("://" in raw) raw else "smb://$raw").trimEnd('/') + "/"
            val uri = Uri.parse(normalized)
            val authority = uri.encodedAuthority.orEmpty()
            if (uri.scheme != "smb" || !authority.matches(Regex("[a-zA-Z0-9._-]+(:[0-9]+)?")) ||
                (':' in authority && uri.port !in 1..65535) || uri.query != null || uri.fragment != null ||
                uri.pathSegments.any { !validName(it) }) {
                throw ServerError("请输入 SMB 地址，例如 192.168.1.10 或 192.168.1.10/Movies")
            }
            return uri
        }

        private fun validName(name: String) = name != "." && name != ".." &&
            name.isNotBlank() && name.none { it in "/\\?*:\u0000" }
    }

    private val credentials: NtlmPasswordAuthenticator? = if (user.isEmpty()) null else
        NtlmPasswordAuthenticator(user.substringBefore('\\', ""), user.substringAfter('\\'), password)

    private class Session(uri: Uri, credentials: NtlmPasswordAuthenticator?, discovery: Boolean = false,
                          playback: Boolean = false) : Closeable {
        private val context = BaseContext(PropertyConfiguration(Properties().apply {
            setProperty("jcifs.smb.client.minVersion", "SMB202")
            setProperty("jcifs.smb.client.maxVersion", "SMB311")
            setProperty("jcifs.smb.client.useSMB2Negotiation", "true")
            setProperty("jcifs.smb.client.ipcSigningEnforced", "false")
            setProperty("jcifs.smb.client.disablePlainTextPasswords", "false")
            setProperty("jcifs.smb.useRawNTLM", "true")
            setProperty("jcifs.smb.client.dfs.disabled", "true")
            if (discovery) {
                setProperty("jcifs.smb.client.connTimeout", "500")
                setProperty("jcifs.smb.client.responseTimeout", "700")
                setProperty("jcifs.smb.client.soTimeout", "700")
            } else if (playback) {
                setProperty("jcifs.smb.client.connTimeout", "5000")
                setProperty("jcifs.smb.client.responseTimeout", "8000")
            }
        }))
        // jcifs 使用原始文件名，Android Uri 在保存和传给 Media3 时保留转义。
        val file = try {
            val authContext = if (credentials != null) context.withCredentials(credentials)
                else context.withGuestCrendentials()
            SmbFile("smb://${uri.encodedAuthority}${uri.path}", authContext)
        } catch (error: Exception) {
            context.close()
            throw error
        }

        override fun close() {
            try { file.close() } finally { context.close() }
        }
    }

    fun list(folder: LocalMedia.Entry, acceptFile: (String) -> Boolean = ::isVideoFile): List<LocalMedia.Entry> = try {
        val isShareRoot = folder.uri.pathSegments.isEmpty()
        Session(folder.uri, credentials).use { session ->
            session.file.listFiles().mapNotNull { child ->
                child.use {
                    val name = it.name.trimEnd('/')
                    if (isShareRoot && name.endsWith('$')) return@mapNotNull null
                    val directory = isShareRoot || it.isDirectory
                    if (!validName(name) || !directory && !acceptFile(name)) return@mapNotNull null
                    val uri = folder.uri.buildUpon().appendPath(name).build()
                    LocalMedia.Entry(if (directory) Uri.parse("$uri/") else uri, name, directory, folder.source)
                }
            }.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
        }
    } catch (_: SmbAuthException) {
        throw ServerError("SMB 登录失败，请检查域、账号和共享权限")
    } catch (_: IOException) {
        throw ServerError("无法读取 SMB 共享，请检查地址、共享权限和 SMB2/3 支持")
    }

    fun listSubtitles(folderUri: Uri, source: String): List<LocalMedia.Entry> = try {
        Session(folderUri, credentials).use { session ->
            session.file.listFiles().mapNotNull { child ->
                child.use {
                    val name = it.name.trimEnd('/')
                    if (!validName(name) || it.isDirectory || !isSidecarFile(name)) return@mapNotNull null
                    val uri = folderUri.buildUpon().appendPath(name).build()
                    LocalMedia.Entry(uri, name, false, source)
                }
            }.sortedBy { it.name.lowercase() }
        }
    } catch (_: IOException) {
        emptyList()
    }

    fun openSubtitleBytes(uri: Uri): ByteArray = Session(uri, credentials).use { session ->
        session.file.openRandomAccess("r").use { reader ->
            val size = reader.length()
            if (size <= 0L) throw ServerError("字幕内容为空")
            if (size > MAX_SUBTITLE_BYTES) throw ServerError("字幕文件过大")
            val bytes = ByteArray(size.toInt())
            var offset = 0
            while (offset < bytes.size) {
                val read = reader.read(bytes, offset, bytes.size - offset)
                if (read < 0) break
                offset += read
            }
            if (offset == bytes.size) bytes else bytes.copyOf(offset)
        }
    }

    fun isoReader(uri: Uri): RemoteIsoReader {
        val size = Session(uri, credentials).use { it.file.length() }
        return RemoteIsoReader(size) { position, buffer, length ->
            val source = Source()
            try {
                source.open(DataSpec.Builder().setUri(uri).setPosition(position).setLength(length.toLong()).build())
                var offset = 0
                while (offset < length) {
                    val count = source.read(buffer, offset, length - offset)
                    if (count <= 0) throw EOFException()
                    offset += count
                }
            } finally {
                source.close()
            }
        }
    }

    inner class Source : BaseDataSource(true) {
        private val io = Any()
        private var reading: Thread? = null
        private var cancelled = false
        private var session: Session? = null
        private var file: SmbFileInputStream? = null
        @Volatile private var current: Uri? = null
        private var remaining = 0L
        private var readAhead = ByteArray(256 * 1024)
        private var buffered = 0
        private var bufferOffset = 0

        override fun getUri() = current

        private inline fun <T> readRemote(action: () -> T): T {
            val owner = Thread.currentThread()
            synchronized(io) {
                if (cancelled) throw InterruptedIOException("SMB 读取已取消")
                check(reading == null) { "SMB 数据源正在读取" }
                reading = owner
            }
            try {
                return action()
            } finally {
                val close = synchronized(io) {
                    reading = null
                    cancelled
                }
                if (close) {
                    Thread.interrupted()
                    runCatching { close() }
                    throw InterruptedIOException("SMB 读取已取消")
                }
            }
        }

        override fun open(dataSpec: DataSpec): Long = readRemote {
            transferInitializing(dataSpec)
            try {
                val connection = Session(dataSpec.uri, credentials, playback = true)
                session = connection
                remaining = connection.file.length() - dataSpec.position
                if (remaining < 0) throw EOFException()
                if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining, dataSpec.length)
                // jcifs 的随机访问文件会请求 OPEN_IF，只读共享可能拒绝。输入流的 skip 直接调整远端读取偏移。
                val reader = connection.file.openInputStream().also { file = it }
                if (reader.skip(dataSpec.position) != dataSpec.position) throw EOFException()
                current = dataSpec.uri
                transferStarted(dataSpec)
                remaining
            } catch (error: Exception) {
                if (!synchronized(io) { cancelled }) runCatching { close() }
                throw IOException("无法打开 SMB 视频", error)
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = readRemote {
            if (length == 0) return@readRemote 0
            if (remaining == 0L) return@readRemote C.RESULT_END_OF_INPUT
            val wanted = minOf(remaining, length.toLong()).toInt()
            var copied = 0
            while (copied < wanted) {
                if (bufferOffset == buffered) {
                    val fetch = minOf(remaining - copied, readAhead.size.toLong()).toInt()
                    buffered = (file ?: throw IOException("SMB 视频未打开")).read(readAhead, 0, fetch)
                    if (buffered < 0) throw EOFException()
                    bufferOffset = 0
                    if (buffered == 0) break
                }
                val count = minOf(wanted - copied, buffered - bufferOffset)
                readAhead.copyInto(buffer, offset + copied, bufferOffset, bufferOffset + count)
                bufferOffset += count
                copied += count
            }
            if (copied == 0) return@readRemote C.RESULT_END_OF_INPUT
            remaining -= copied
            bytesTransferred(copied)
            copied
        }

        internal fun cancelRead() {
            synchronized(io) {
                cancelled = true
                reading?.interrupt()
            }
        }

        override fun close() {
            val (connection, reader, wasOpened) = synchronized(io) {
                val owner = reading
                if (owner != null && owner !== Thread.currentThread()) {
                    cancelled = true
                    owner.interrupt()
                    return
                }
                val state = Triple(session, file, current != null)
                file = null
                session = null
                current = null
                remaining = 0
                buffered = 0
                bufferOffset = 0
                state
            }
            try {
                connection.use { reader?.close() }
            } finally {
                if (wasOpened) transferEnded()
            }
        }
    }
}
