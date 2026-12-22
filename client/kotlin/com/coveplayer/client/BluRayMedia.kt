package com.coveplayer.client

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import com.coveplayer.core.Chapter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer

internal data class BluRaySegment(val uri: Uri, val startUs: Long = 0, val endUs: Long? = null,
                                 val firstPacket: Long = 0, val endPacket: Long? = null,
                                 val access: BluRayAccessWindow? = null,
                                 val subtitleLanguages: Map<Int, String> = emptyMap())

internal class BluRayAccessWindow(
    private val entries: LongArray, private val start: Int, private val end: Int,
    val originUs: Long, private val firstPacket: Long
) {
    fun points(timeUs: Long, offsetUs: Long): SeekMap.SeekPoints? {
        // CPI 舍弃了 8 位低位时间戳，用其上界避免跳到目标之后的关键帧。
        fun time(index: Int) = ((entries[index] ushr 32) + 255) * 1_000_000L / 45_000L + offsetUs
        fun point(index: Int) = SeekPoint(time(index), ((entries[index] and 0xffffffffL) - firstPacket) * 188L)
        if (timeUs < time(start)) return null
        var low = start
        var high = end
        while (low < high) {
            val mid = (low + high) ushr 1
            if (time(mid) <= timeUs) low = mid + 1 else high = mid
        }
        val before = point(low - 1)
        val after = if (low < end) point(low) else before
        // 离开索引有效区间时交还给 PCR 搜索，避免从过远的关键帧开始读。
        return if (timeUs - before.timeUs > 10_000_000L) null else SeekMap.SeekPoints(before, after)
    }
}

internal data class BluRayTitle(val segments: List<BluRaySegment>, val chapters: List<Chapter> = emptyList(),
                               val dataSource: DataSource.Factory? = null,
                               val angle: Int = 0, val angleCount: Int = 1) {
    val durationUs get() = segments.sumOf { (it.endUs ?: it.startUs).minus(it.startUs).coerceAtLeast(0L) }
}

internal class BluRayFile(val name: String, val uri: Uri, val size: Long, val open: () -> InputStream) {
    constructor(file: File) : this(file.name, Uri.fromFile(file), file.length(), { file.inputStream() })

    val stem get() = name.substringBeforeLast('.')
}

internal object BluRayMedia {
    private data class AngleClip(val id: String, val stc: Int)
    private data class PlayItem(val clips: List<AngleClip>, val start: Long, val end: Long,
                                val offset: Long)
    /** CLPI 中一个 STC 时间段。时间戳单位为 45 kHz。 */
    private data class Sequence(val id: Int, val firstPacket: Long,
                                val start: Long, val end: Long)
    private data class ClipInfo(val sequences: List<Sequence>, val access: List<BluRayAccessWindow?>,
                                val subtitleLanguages: Map<Int, String>)
    private data class Program(val videoPid: Int?, val subtitleLanguages: Map<Int, String>)

    private val clipId = Regex("[0-9]{5}")
    private const val maxMetadata = 4 * 1024 * 1024

    fun angle(uri: Uri): Int = uri.getQueryParameter("cove-angle")?.toIntOrNull()?.coerceAtLeast(0)
        ?: uri.fragment?.substringAfter("cove-angle=", "")?.substringBefore(';')?.toIntOrNull()?.coerceAtLeast(0)
        ?: 0

    fun playlist(uri: Uri): String? = uri.getQueryParameter("cove-playlist")
        ?: uri.fragment?.substringAfter("cove-playlist=", "")?.substringBefore(';')
            ?.takeIf { it.isNotBlank() }

    /** 片段使用 URI fragment 保存客户端选择，不改变本机或远端实际读取地址。 */
    fun withAngle(uri: Uri, angle: Int, playlist: String? = null): Uri {
        if (angle <= 0 && playlist.isNullOrBlank()) return uri
        val existing = uri.fragment.orEmpty().split(';').filter { token ->
            token.isNotBlank() && !token.startsWith("cove-angle=") && !token.startsWith("cove-playlist=")
        }.toMutableList()
        if (angle > 0) existing += "cove-angle=$angle"
        playlist?.takeIf { it.isNotBlank() }?.let { existing += "cove-playlist=$it" }
        return uri.buildUpon().fragment(existing.joinToString(";")).build()
    }

    fun directory(root: File): File? =
        if (root.name.equals("BDMV", true)) root.takeIf(File::isDirectory)
        else child(root, "BDMV")?.takeIf(File::isDirectory)

    fun titles(bdmv: File): List<Pair<BluRayFile, BluRayTitle>> =
        titles(namedFiles(child(bdmv, "PLAYLIST"), "mpls"), clips(bdmv), namedFiles(child(bdmv, "CLIPINF"), "clpi"))

    fun titles(playlists: List<BluRayFile>, clips: List<BluRayFile>, info: List<BluRayFile>): List<Pair<BluRayFile, BluRayTitle>> {
        val byClip = clips.associateBy { it.stem }
        val byInfo = info.associateBy { it.stem }
        val sequences = mutableMapOf<String, ClipInfo>()
        return playlists.sortedBy { it.name }.flatMap { file ->
            val primary = parse(file, byClip, byInfo, sequences) ?: return@flatMap emptyList()
            (0 until primary.angleCount.coerceIn(1, 9)).mapNotNull { angle ->
                val title = if (angle == 0) primary else parse(file, byClip, byInfo, sequences, angle = angle)
                title?.let { file to it }
            }
        }.sortedByDescending { it.second.durationUs }.toList()
    }

    /** 服务器只暴露一个 MPLS 地址时，按播放列表中的片段编号延迟构造同盘文件。 */
    fun title(playlist: BluRayFile, clip: (String) -> BluRayFile?, info: (String) -> BluRayFile?,
              angle: Int = 0): BluRayTitle? =
        parse(playlist, emptyMap(), emptyMap(), mutableMapOf(), clip, info, angle = angle)

    fun clips(bdmv: File) = namedFiles(child(bdmv, "STREAM"), "m2ts")

    fun isPlaylist(file: File) = file.isFile && file.extension.equals("mpls", true) &&
        file.parentFile?.name.equals("PLAYLIST", true) && file.parentFile?.parentFile?.name.equals("BDMV", true)

    fun reopen(file: File, angle: Int = 0): BluRayTitle? {
        val bdmv = file.parentFile?.parentFile ?: return null
        if (!isPlaylist(file)) return null
        return parse(BluRayFile(file), clips(bdmv).associateBy { it.stem },
            namedFiles(child(bdmv, "CLIPINF"), "clpi").associateBy { it.stem }, mutableMapOf(), angle = angle)
    }

    fun standalone(file: File): BluRayTitle? {
        if (!file.extension.equals("m2ts", true)) return null
        return standalone(BluRayFile(file))
    }

    fun standalone(file: BluRayFile): BluRayTitle? =
        if (hasM2tsPackets(file)) BluRayTitle(listOf(BluRaySegment(file.uri))) else null

    private fun child(directory: File, name: String) =
        directory.listFiles()?.firstOrNull { it.name.equals(name, true) }

    private fun namedFiles(directory: File?, extension: String) = directory?.listFiles().orEmpty()
        .filter { it.isFile && it.canRead() && it.length() > 0 && it.extension.equals(extension, true) }
        .map(::BluRayFile)

    private fun hasM2tsPackets(file: BluRayFile): Boolean = runCatching {
        java.io.DataInputStream(file.open().buffered()).use { input ->
            val header = ByteArray(197)
            // 网络输入一次 read 可能只交付部分字节。
            input.readFully(header)
            val is188 = header[0] == 0x47.toByte() && header[188] == 0x47.toByte()
            val is192 = header[4] == 0x47.toByte() && header[196] == 0x47.toByte()
            require(is188 || is192)
            true
        }
        true
    }.getOrDefault(false)

    private fun metadata(file: BluRayFile, signature: String): ByteBuffer {
        val bytes = file.open().use { input ->
            if (file.size >= 0) {
                require(file.size in 16L..maxMetadata.toLong())
                ByteArray(file.size.toInt()).also { java.io.DataInputStream(input).readFully(it) }
            } else {
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(bytes.size() + count <= maxMetadata)
                    bytes.write(buffer, 0, count)
                }
                bytes.toByteArray()
            }
        }
        require(bytes.size >= 16)
        require(String(bytes, 0, 4, Charsets.US_ASCII) == signature)
        return ByteBuffer.wrap(bytes)
    }

    private fun ByteBuffer.u8(at: Int) = get(at).toInt() and 0xff
    private fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 0xffff
    private fun ByteBuffer.u32(at: Int) = getInt(at).toLong() and 0xffffffffL
    private fun Long.toUs() = this * 1_000_000L / 45_000L

    private fun ByteBuffer.sectionEnd(start: Int, header: Int): Int {
        require(start in 16..limit() - header)
        val length = u32(start)
        require(length in (header - 4).toLong()..(limit() - start - 4).toLong())
        return start + 4 + length.toInt()
    }

    private fun parseClipInfo(file: BluRayFile, clip: BluRayFile): ClipInfo {
        val data = metadata(file, "HDMV")
        val sequences = parseSequence(data)
        val program = runCatching { parseProgram(data) }.getOrNull()
        val entries = program?.videoPid?.let { pid ->
            runCatching { parseAccessPoints(data, clip.size, pid) }.getOrNull()
        }
        val access = sequences.mapIndexed { index, sequence ->
            accessWindow(entries, sequence, sequences.getOrNull(index + 1)?.firstPacket)
        }
        return ClipInfo(sequences, access, program?.subtitleLanguages.orEmpty())
    }

    private fun parseSequence(data: ByteBuffer): List<Sequence> {
        val start = data.getInt(8)
        val end = data.sectionEnd(start, 6)
        // length 后是保留字节和 ATC 数量。保留每个 ATC 下的 STC，
        // 播放列表再按 stc_id 选择对应时间段，避免把多 STC 片段误判成坏片段。
        val atcCount = data.u8(start + 5)
        require(atcCount in 1..16)
        var cursor = start + 6
        return buildList {
            repeat(atcCount) {
                require(cursor + 6 <= end)
                val atcPacket = data.u32(cursor)
                val stcCount = data.u8(cursor + 4)
                val offset = data.u8(cursor + 5)
                require(stcCount in 1..32)
                cursor += 6
                repeat(stcCount) { stcIndex ->
                    require(cursor + 14 <= end)
                    // CLPI_STC_SEQ 的顺序是 PCR PID、STC 起始包号、演示起始时间、演示结束时间。
                    // STC 编号从当前 ATC 的 offset_stc_id 逐条递增，不能跨 ATC 累加。
                    val pcrPid = data.u16(cursor)
                    require(pcrPid != 0xffff)
                    val stcPacket = data.u32(cursor + 2)
                    require(stcPacket >= atcPacket)
                    // ATC 的第一段从 ATC 起点读取，保留首个 PCR 前的节目表。
                    add(Sequence(offset + stcIndex, if (stcIndex == 0) atcPacket else stcPacket,
                        data.u32(cursor + 6), data.u32(cursor + 10)))
                    cursor += 14
                }
            }
            require(cursor <= end)
        }.also { sequences -> require(sequences.zipWithNext().all { (a, b) -> a.firstPacket < b.firstPacket }) }
    }

    private fun parseProgram(data: ByteBuffer): Program? {
        val start = data.getInt(12)
        val end = data.sectionEnd(start, 6)
        // 一个 CPI 表用于单一节目中的主视频。节目变化时保留原有寻址。
        if (data.u8(start + 5) != 1) return null
        val program = start + 6
        require(end - program >= 8)
        var cursor = program + 8
        var videoPid: Int? = null
        val subtitles = mutableMapOf<Int, String>()
        repeat(data.u8(program + 6)) {
            require(end - cursor >= 4)
            val length = data.u8(cursor + 2)
            require(length in 1..end - cursor - 3)
            val pid = data.u16(cursor)
            when (data.u8(cursor + 3)) {
                0x01, 0x02, 0x1b, 0x24, 0xea -> if (videoPid == null) videoPid = pid
                0x90 -> if (length >= 4) {
                    val language = String(data.array(), cursor + 4, 3, Charsets.US_ASCII)
                    if (language.all { it in 'a'..'z' }) subtitles[pid] = language
                }
            }
            cursor += 3 + length
        }
        return Program(videoPid, subtitles)
    }

    private fun parseAccessPoints(data: ByteBuffer, clipSize: Long, pid: Int): LongArray? {
        val start = data.getInt(16)
        if (start == 0) return null
        val end = data.sectionEnd(start, 8)
        if (data.u8(start + 5) and 0x0f != 1) return null
        val base = start + 6
        val count = data.u8(base + 1)
        val streamsEnd = base + 2 + count * 12
        require(streamsEnd <= end)
        val stream = (base + 2 until streamsEnd step 12).firstOrNull { data.u16(it) == pid } ?: return null
        val packed = data.u32(stream + 4)
        val coarseCount = ((data.u8(stream + 3) and 3) shl 14) or (packed.toInt() ushr 18)
        val fineCount = (packed and 0x3ffff).toInt()
        require(coarseCount in 1..fineCount)
        val table = base + data.u32(stream + 8)
        require(table in streamsEnd.toLong()..(end - 4L - coarseCount * 8))
        val coarse = table.toInt() + 4
        val fine = table + data.u32(table.toInt())
        require(fine in (coarse + coarseCount * 8).toLong()..(end - fineCount * 4L))
        val entries = LongArray(fineCount)
        val maxPacket = if (clipSize > 0) clipSize / 188 else 0x100000000L
        var first = 0
        var lastPacket = -1L
        repeat(coarseCount) { index ->
            val row = coarse + index * 8
            val header = data.getInt(row)
            require(header ushr 14 == first)
            val next = if (index + 1 == coarseCount) fineCount else data.getInt(row + 8) ushr 14
            require(next in first + 1..fineCount)
            val ptsHigh = (header and 0x3ffe).toLong() shl 18
            val packetHigh = data.u32(row + 4) and 0xfffe0000L
            for (entry in first until next) {
                val value = data.getInt(fine.toInt() + entry * 4)
                val pts = ptsHigh + ((value ushr 17 and 0x7ff).toLong() shl 8)
                val packet = packetHigh + (value and 0x1ffff)
                require(packet >= lastPacket && packet < maxPacket)
                entries[entry] = (pts shl 32) or packet
                lastPacket = packet
            }
            first = next
        }
        return entries
    }

    private fun accessWindow(entries: LongArray?, sequence: Sequence, endPacket: Long?): BluRayAccessWindow? {
        entries ?: return null
        if (sequence.end - sequence.start >= (1L shl 31)) return null
        fun packet(index: Int) = entries[index] and 0xffffffffL
        fun lowerBound(target: Long): Int {
            var low = 0
            var high = entries.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (packet(mid) < target) low = mid + 1 else high = mid
            }
            return low
        }
        val start = lowerBound(sequence.firstPacket)
        val end = endPacket?.let(::lowerBound) ?: entries.size
        if (end - start < 2) return null
        var previous = (sequence.start - 255).coerceAtLeast(0)
        for (index in start until end) {
            val pts = entries[index] ushr 32
            if (pts < previous || pts > sequence.end) return null
            previous = pts
        }
        return BluRayAccessWindow(entries, start, end, sequence.start.toUs(), sequence.firstPacket)
    }

    private fun parse(file: BluRayFile, clips: Map<String, BluRayFile>, info: Map<String, BluRayFile>,
                      sequences: MutableMap<String, ClipInfo>,
                      resolveClip: ((String) -> BluRayFile?)? = null,
                      resolveInfo: ((String) -> BluRayFile?)? = null,
                      angle: Int = 0): BluRayTitle? = runCatching {
        val data = metadata(file, "MPLS")
        val start = data.getInt(8)
        val end = data.sectionEnd(start, 10)
        val count = data.u16(start + 6)
        require(count in 1..512)
        var cursor = start + 10
        var elapsed = 0L
        val items = List(count) {
            require(cursor + 2 <= end)
            val length = data.u16(cursor)
            val item = cursor + 2
            require(length >= 32 && item + length <= end)
            val clip = String(data.array(), item, 5, Charsets.US_ASCII)
            require(clipId.matches(clip) && String(data.array(), item + 5, 4, Charsets.US_ASCII) == "M2TS")
            val from = data.u32(item + 12)
            val to = data.u32(item + 16)
            require(to > from)
            val flags = data.u8(item + 10)
            val primary = AngleClip(clip, data.u8(item + 11))
            val angleClips = if (flags and 0x10 == 0) listOf(primary) else {
                require(length >= 34)
                val count = data.u8(item + 32)
                require(count in 1..9 && item + 34 + (count - 1) * 10 <= item + length)
                buildList {
                    add(primary)
                    for (angleIndex in 1 until count) {
                        val offset = item + 34 + (angleIndex - 1) * 10
                        val alternate = String(data.array(), offset, 5, Charsets.US_ASCII)
                        require(clipId.matches(alternate) &&
                            String(data.array(), offset + 5, 4, Charsets.US_ASCII) == "M2TS")
                        add(AngleClip(alternate, data.u8(offset + 9)))
                    }
                }
            }
            PlayItem(angleClips, from, to, elapsed).also {
                elapsed += to - from
                cursor = item + length
            }
        }
        val selectedAngle = angle.coerceIn(0, (items.maxOfOrNull { it.clips.size } ?: 1) - 1)
        val segments = items.flatMap { item ->
            val angleClip = item.clips.getOrElse(selectedAngle) { item.clips.first() }
            val clipId = angleClip.id
            val clip = clips[clipId] ?: resolveClip?.invoke(clipId)
                ?: throw IllegalArgumentException("缺少蓝光片段 $clipId")
            val clipInfo = sequences[clipId] ?: requireNotNull(
                (info[clipId] ?: resolveInfo?.invoke(clipId))
                    ?.takeIf { hasM2tsPackets(clip) }?.let { parseClipInfo(it, clip) }
            ).also { sequences[clipId] = it }
            val sequenceList = clipInfo.sequences
            val windows = sequenceList.filter { it.id == angleClip.stc &&
                it.end > item.start && it.start < item.end }.sortedBy { it.start }
            require(windows.isNotEmpty() && windows.first().start <= item.start &&
                windows.last().end >= item.end)
            var cursor = item.start
            windows.mapNotNull { sequence ->
                if (cursor >= item.end || sequence.end <= cursor) return@mapNotNull null
                require(sequence.start <= cursor)
                val fromStamp = maxOf(cursor, sequence.start)
                require(fromStamp <= sequence.end)
                val toStamp = minOf(item.end, sequence.end)
                require(toStamp > fromStamp)
                cursor = toStamp
                val from = (fromStamp - sequence.start).toUs()
                val index = sequenceList.indexOf(sequence)
                val endPacket = sequenceList.getOrNull(index + 1)?.firstPacket
                BluRaySegment(clip.uri, from, from + (toStamp - fromStamp).toUs(), sequence.firstPacket,
                    endPacket, clipInfo.access[index], clipInfo.subtitleLanguages)
            }.also { require(cursor == item.end) }
        }
        BluRayTitle(segments, chapters(data, items), angle = selectedAngle,
            angleCount = items.maxOfOrNull { it.clips.size } ?: 1)
    }.getOrNull()

    private fun chapters(data: ByteBuffer, items: List<PlayItem>): List<Chapter> = runCatching {
        val start = data.getInt(12)
        val end = data.sectionEnd(start, 6)
        // 长度字段后紧接标记数量，每个标记占 14 字节。
        val count = data.u16(start + 4)
        require(count <= (end - start - 6) / 14)
        (0 until count).mapNotNull { index ->
            val mark = start + 6 + index * 14
            val item = items.getOrNull(data.u16(mark + 2)) ?: return@mapNotNull null
            val time = data.u32(mark + 4)
            if (data.u8(mark + 1) != 1 || time < item.start || time >= item.end) return@mapNotNull null
            (item.offset + time - item.start).toUs() / 1000
        }.distinct().sorted().mapIndexed { index, time -> Chapter("章节 ${index + 1}", time, "蓝光标记") }
    }.getOrDefault(emptyList())
}
