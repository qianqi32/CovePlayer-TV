package com.coveplayer.client

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.media3.common.text.Cue
import androidx.media3.ui.SubtitleView
import com.coveplayer.core.ServerError
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.concurrent.Executors

// 所有字幕入口共用同一上限，避免服务器外挂、同目录字幕和手机上传行为不一致。
internal const val MAX_SUBTITLE_BYTES = 8 * 1024 * 1024
private const val MAX_SUBTITLE_CUES = 20_000

internal fun readSubtitleBytes(input: InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (out.size() + count > MAX_SUBTITLE_BYTES) throw ServerError("字幕文件过大")
        out.write(buffer, 0, count)
    }
    return out.toByteArray()
}

private fun ByteArray.startsWithBytes(vararg prefix: Int): Boolean {
    if (size < prefix.size) return false
    for (i in prefix.indices) if ((this[i].toInt() and 0xFF) != prefix[i]) return false
    return true
}

private fun decodeStrict(bytes: ByteArray, charset: Charset, offset: Int = 0): String? = try {
    charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset))
        .toString()
} catch (_: CharacterCodingException) {
    null
}

// 兼容 API 17：识别 BOM，否则按常用中文/日韩/西欧编码严格解码，避免老字幕乱码。
internal fun decodeSubtitleBytes(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    when {
        bytes.startsWithBytes(0xEF, 0xBB, 0xBF) -> return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        bytes.startsWithBytes(0x00, 0x00, 0xFE, 0xFF) && Charset.isSupported("UTF-32BE") ->
            return String(bytes, 4, bytes.size - 4, Charset.forName("UTF-32BE"))
        bytes.startsWithBytes(0xFF, 0xFE, 0x00, 0x00) && Charset.isSupported("UTF-32LE") ->
            return String(bytes, 4, bytes.size - 4, Charset.forName("UTF-32LE"))
        bytes.startsWithBytes(0xFE, 0xFF) -> return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        bytes.startsWithBytes(0xFF, 0xFE) -> return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
    }
    val candidates = listOf("UTF-8", "GB18030", "GBK", "Big5", "Shift_JIS", "EUC-KR", "windows-1252")
    for (name in candidates) {
        if (!Charset.isSupported(name)) continue
        val decoded = decodeStrict(bytes, Charset.forName(name))
        if (decoded != null) return decoded
    }
    return String(bytes, Charsets.UTF_8)
}

private class Caption(val start: Long, val end: Long, val text: String)
internal interface AssTrack {
    // null 表示画面未变，空列表表示清除上一帧。
    fun render(positionMs: Long, width: Int, height: Int): List<Cue>?
    fun reset()
    fun close()
}
private val clockPattern = Regex("""(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{1,3})""")
private val tags = Regex("""<[^>]+>|\{\\[^}]*\}""")
private val assProcess = UUID.randomUUID().toString()
private val assGuardLock = Any()

private fun timestamp(value: String): Long? {
    val parts = clockPattern.matchEntire(value.trim())?.groupValues ?: return null
    val hours = parts[1].ifEmpty { "0" }.toIntOrNull() ?: return null
    val minutes = parts[2].toInt()
    val seconds = parts[3].toInt()
    if (seconds >= 60 || (parts[1].isNotEmpty() && minutes >= 60)) return null
    return ((hours * 60L + minutes) * 60 + seconds) * 1000 + parts[4].padEnd(3, '0').toInt()
}

internal fun validAssScript(script: String): Boolean {
    var events = false
    var dialogue = false
    for (raw in script.lineSequence()) {
        if (raw.length > 64 * 1024 || '\u0000' in raw) return false
        val line = raw.trim()
        if (line.startsWith('[')) events = line.equals("[Events]", true)
        if (!line.startsWith("Dialogue:", true)) continue
        if (!events) return false
        val fields = line.substringAfter(':').split(',', limit = 10)
        if (fields.size != 10) return false
        val start = timestamp(fields[1]) ?: return false
        val end = timestamp(fields[2]) ?: return false
        if (end <= start) return false
        dialogue = true
    }
    return dialogue
}

private class AssGuard(private val prefs: SharedPreferences, private val key: String) {
    private val pending = "$key-in-flight"
    private val failureCount = "$key-failures"
    private val token = "$assProcess/${UUID.randomUUID()}"

    fun begin(retry: Boolean): Boolean = synchronized(assGuardLock) {
        val previous = prefs.getString(pending, null)
        val interrupted = previous != null && !previous.startsWith("$assProcess/")
        val count = if (retry) 0 else (prefs.getInt(failureCount, 0) + if (interrupted) 1 else 0).coerceAtMost(2)
        val editor = prefs.edit().remove(key).putInt(failureCount, count)
        if (count >= 2) {
            editor.remove(pending).commit()
            return false
        }
        // 先写入磁盘，进程在 native 调用期间退出后，下次仍能识别同一份字幕。
        if (supportsSoftwareAudio) editor.putString(pending, token)
        editor.commit()
    }

    fun end(failed: Boolean, completed: Boolean) = synchronized(assGuardLock) {
        if (supportsSoftwareAudio && prefs.getString(pending, null) != token) return@synchronized
        val editor = prefs.edit().remove(pending)
        if (failed) editor.putInt(failureCount, (prefs.getInt(failureCount, 0) + 1).coerceAtMost(2))
        else if (completed) editor.remove(failureCount)
        editor.apply()
    }
}

private class Captions(val lines: List<Caption>, val script: ByteArray?)

internal fun chineseConverter(context: android.content.Context, mode: String?): (String) -> String {
    val dictionary = when (mode) {
        "转简体" -> "trad_to_simp"
        "转繁体" -> "simp_to_trad"
        else -> null
    }?.let { file ->
        context.assets.open("chinese/$file.txt").bufferedReader().useLines { rows ->
            rows.associate { it.codePointAt(0) to it.substring(Character.charCount(it.codePointAt(0))) }
        }
    }
    fun convert(text: String): String {
        if (dictionary == null) return text
        return buildString {
            var index = 0
            var close: Char? = null
            while (index < text.length) {
                val point = text.codePointAt(index)
                if (point == 123) close = '}' else if (point == 60) close = '>'
                val mapped = if (close == null) dictionary[point] else null
                if (mapped == null) appendCodePoint(point) else append(mapped)
                if (point == close?.code) close = null
                index += Character.charCount(point)
            }
        }
    }
    return ::convert
}

private fun parseCaptions(input: InputStream, context: android.content.Context, mode: String?): Captions {
    val convert = chineseConverter(context, mode)
    val lines = mutableListOf<Caption>()
    var script: StringBuilder? = null
    val decoded = decodeSubtitleBytes(readSubtitleBytes(input))
        .replace("\r\n", "\n")
        .replace("\r", "\n")
    val reader = decoded.split('\n').iterator()
    fun next(): String? {
        if (!reader.hasNext()) return null
        val value = reader.next().removePrefix("\uFEFF")
        if (value.trim().equals("[Script Info]", true) && script == null) script = StringBuilder()
        val display = if (script != null && value.trimStart().startsWith("Dialogue:", true)) {
            val fields = value.split(',', limit = 10)
            if (fields.size == 10) fields.take(9).joinToString(",") + "," + convert(fields.last()) else value
        } else if (script == null) convert(value) else value
        script?.appendLine(display)
        return display.trim()
    }
    while (true) {
        val line = next() ?: break
        val start: Long
        val end: Long
        val text: String
        if (line.startsWith("Dialogue:", true)) {
            val fields = line.substringAfter(':').split(',', limit = 10)
            if (fields.size < 10) continue
            start = timestamp(fields[1]) ?: continue
            end = timestamp(fields[2]) ?: continue
            text = fields[9].replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
        } else {
            if ("-->" !in line) continue
            start = timestamp(line.substringBefore("-->")) ?: continue
            end = timestamp(line.substringAfter("-->").trim().substringBefore(' ')) ?: continue
            text = generateSequence { next()?.takeIf { it.isNotEmpty() } }.joinToString("\n")
        }
        val clean = tags.replace(text, "").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").trim()
        if (end > start && clean.isNotEmpty()) {
            if (lines.size >= MAX_SUBTITLE_CUES) throw ServerError("字幕条目过多")
            lines.add(Caption(start, end, clean))
        }
    }
    if (lines.isEmpty()) throw ServerError("未找到字幕，支持 SRT、VTT、ASS 或 SSA 文件")
    return Captions(lines.sortedBy { it.start }, script?.toString()?.toByteArray(Charsets.UTF_8))
}

internal class SubtitleTimeline(
    private val player: KernelSession,
    val overlay: SubtitleView,
    private val choices: (String, List<Pair<String, () -> Unit>>) -> Unit,
    private val search: (String, (String) -> Unit) -> Unit,
    private val information: (String, String) -> Unit,
    private val secondary: Boolean = false
) : Runnable {
    private val handler = Handler(Looper.getMainLooper())
    private var lines = emptyList<Caption>()
    private var translation: TranslationJob? = null
    private val translated = mutableMapOf<Int, String>()
    private var bilingual = true
    private var translationStatus = ""
    var translationProgress: (String) -> Unit = {}

    private fun stopTranslation() {
        translation?.cancel()
        translation = null
        translated.clear()
        translationStatus = ""
        translationProgress("")
        current = ""
        overlay.setCues(emptyList())
    }

    private fun translate() {
        val profiles = TranslationProfile.all(overlay.context)
        if (profiles.isEmpty()) return information("AI 字幕翻译", "请在设置的字幕翻译档案中扫码添加接口")
        choices("选择翻译档案 · 将发送字幕到所选服务", profiles.map { profile ->
            "${profile.name} · ${profile.target} · ${if (profile.bilingual) "双语" else "仅译文"}" to {
                stopTranslation()
                styled = false
                generation++
                handler.removeCallbacks(this)
                run()
                bilingual = profile.bilingual
                val start = lines.indexOfLast { it.start <= player.currentPosition - delay }.coerceAtLeast(0)
                translationStatus = "0 / ${lines.size}"
                translation = TranslationJob(overlay.context.applicationContext, profile, lines.map { it.text }, start) { batch, done, error ->
                    translated.putAll(batch)
                    translationStatus = "$done / ${lines.size}"
                    translationProgress(if (error == null && done < lines.size) translationStatus else "")
                    if (error != null || done == lines.size) {
                        translation = null
                        android.widget.Toast.makeText(overlay.context, error ?: "字幕翻译完成", android.widget.Toast.LENGTH_LONG).show()
                    }
                }.also { it.start() }
            }
        })
    }
    private val frames = Executors.newSingleThreadExecutor()
    private val frameInterval = if (overlay.context.reducedMemory()) 100L else 34L
    private var track: AssTrack? = null
    private var generation = 0
    private var styled = false
    private var lastEnd = LongArray(0)
    lateinit var delays: OutputDelays
    private val delay get() = delays.current.text
    private var current = ""
    private var reader: Thread? = null
    private var retryStyle: (() -> Unit)? = null
    var activeTag: String? = null
        private set

    fun load(tag: String? = null, retry: Boolean = false, open: () -> InputStream) {
        reader?.interrupt()
        val context = overlay.context.applicationContext
        val worker = Thread {
            val owner = Thread.currentThread()
            try {
                val captions = open().use { parseCaptions(it, context, player.subtitleConversion) }
                val result = if (secondary) Captions(captions.lines, null) else captions
                if (owner.isInterrupted) return@Thread
                val guard = result.script?.let {
                    AssGuard(context.getSharedPreferences("ass-render-guard", android.content.Context.MODE_PRIVATE),
                        "${it.size}-${it.contentHashCode()}")
                }
                val blocked = guard?.begin(retry) == false
                val parsed = try {
                    result.script?.takeUnless { blocked }?.let { script ->
                        val native = context.parseAss(script)
                        object : AssTrack by native {
                            private var failed = false
                            private var rendered = false
                            override fun render(positionMs: Long, width: Int, height: Int): List<Cue>? = try {
                                native.render(positionMs, width, height).also { rendered = true }
                            } catch (error: Throwable) {
                                failed = true
                                throw error
                            }
                            override fun close() {
                                try {
                                    native.close()
                                } finally {
                                    guard?.end(failed, completed = rendered)
                                }
                            }
                        }
                    }
                } catch (error: InterruptedException) {
                    guard?.end(failed = false, completed = false)
                    return@Thread
                } catch (error: Exception) {
                    guard?.end(failed = true, completed = false)
                    null
                } catch (error: LinkageError) {
                    guard?.end(failed = true, completed = false)
                    null
                }
                handler.post {
                    if (reader !== owner) {
                        parsed?.close()
                        return@post
                    }
                    if (secondary) player.active.secondary(-1) else if (lines.isEmpty()) player.externalSubtitle(true)
                    stopTranslation()
                    activeTag = tag
                    retryStyle = if (result.script != null) ({ load(tag, true, open) }) else null
                    lines = result.lines
                    generation++
                    track?.let { old -> frames.execute { old.close() } }
                    track = parsed
                    styled = track != null
                    current = ""
                    overlay.setCues(emptyList())
                    if (result.script != null && !styled) information("外挂字幕", if (blocked) "ASS 连续失败，已使用文字模式，可手动重新启用" else "无法解析原始样式，已使用文字模式")
                    var latest = 0L
                    lastEnd = LongArray(lines.size) { i ->
                        latest = maxOf(latest, lines[i].end)
                        latest
                    }
                    handler.removeCallbacks(this)
                    run()
                }
            } catch (error: Exception) {
                handler.post {
                    if (reader === owner) information("外挂字幕", if (error is ServerError) failureMessage(error) else "无法读取字幕文件，请检查文件和访问权限")
                }
            }
        }
        reader = worker
        worker.start()
    }

    override fun run() {
        val at = player.currentPosition - delay
        val activeTrack = track
        if (styled && activeTrack != null) {
            val width = overlay.width
            val height = overlay.height
            if (width == 0 || height == 0) {
                handler.postDelayed(this, frameInterval)
                return
            }
            val request = generation
            // 每次只绘制一帧，切换字幕、模式或退出后丢弃尚未交付的旧画面。
            frames.execute {
                val cues = try {
                    activeTrack.render(at, width, height)
                } catch (error: Exception) {
                    handler.post { renderFailure(request) }
                    return@execute
                } catch (error: LinkageError) {
                    handler.post { renderFailure(request) }
                    return@execute
                }
                handler.post {
                    if (request != generation) return@post
                    if (cues != null) overlay.setCues(cues)
                    handler.postDelayed(this, frameInterval)
                }
            }
            return
        }
        var index = lines.binarySearch { if (it.start <= at) -1 else 1 }.inv() - 1
        val active = mutableListOf<String>()
        while (index >= 0 && lastEnd[index] > at) {
            val line = lines[index--]
            if (line.end > at) {
                val result = translated[index + 1]
                active.add(if (result == null) line.text else if (bilingual) "${line.text}\n$result" else result)
            }
        }
        showText(active.asReversed().joinToString("\n"))
        handler.postDelayed(this, 100)
    }

    fun showText(text: String) {
        if (text != current) {
            current = text
            overlay.setCues(if (text.isEmpty()) emptyList() else listOf(Cue.Builder().setText(text).apply {
                if (secondary) setLine(0.07f, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START)
            }.build()))
        }
    }

    private fun renderFailure(request: Int) {
        if (request != generation) return
        track?.let { old -> frames.execute { old.close() } }
        track = null
        styled = false
        overlay.setCues(emptyList())
        information("外挂字幕", "样式绘制失败，已使用文字模式")
        run()
    }

    fun release() {
        clear()
        frames.shutdown()
    }

    fun clear() {
        stopTranslation()
        reader?.interrupt()
        reader = null
        handler.removeCallbacks(this)
        if (lines.isEmpty()) return
        activeTag = null
        retryStyle = null
        lines = emptyList()
        generation++
        track?.let { old -> frames.execute { old.close() } }
        track = null
        styled = false
        lastEnd = LongArray(0)
        current = ""
        overlay.setCues(emptyList())
        if (!secondary) player.externalSubtitle(false)
    }

    fun actions(): List<Pair<String, () -> Unit>> {
        if (lines.isEmpty()) return emptyList()
        val modes = mutableListOf<Pair<String, () -> Unit>>()
        if (translation == null) modes.add("AI 字幕翻译 $translationStatus" to ::translate)
        if (translation != null || translated.isNotEmpty()) modes.add("关闭翻译 · $translationStatus" to ::stopTranslation)
        val activeTrack = track
        if (activeTrack != null) {
            modes.add((if (styled) "切换为纯文字字幕" else "使用 ASS 字幕样式") to toggle@{
                if (track !== activeTrack) return@toggle
                styled = !styled
                current = ""
                generation++
                if (styled) frames.execute { activeTrack.reset() }
                overlay.setCues(emptyList())
                handler.removeCallbacks(this)
                run()
            })
        } else {
            retryStyle?.let { retry -> modes.add("重新启用 ASS 字幕样式" to retry) }
        }
        return modes + listOf("外挂字幕偏移 · $delay ms" to ::adjust,
            "字幕时间轴" to {
                val index = lines.indexOfLast { it.start <= player.currentPosition - delay }
                timeline(lines, index.coerceAtLeast(0) / 25 * 25)
            },
            "搜索字幕" to { search("搜索字幕") { query -> timeline(lines.filter { it.text.contains(query, true) }, 0) } },
            "卸载外挂字幕" to ::clear)
    }

    private fun adjust() {
        val steps = listOf(-1000, -100, 100, 1000).map { step ->
            val title = if (step > 0) "延后 $step ms" else "提前 ${-step} ms"
            title to {
                delays.change(text = delay + step)
                adjust()
            }
        }
        choices("${delays.output.label} · 外挂字幕偏移 · $delay ms", steps + listOf("归零" to { delays.change(text = 0) }, "重置当前设备延迟" to delays::reset, "完成" to {}))
    }

    private fun timeline(results: List<Caption>, offset: Int) {
        if (results.isEmpty()) return information("搜索字幕", "没有匹配的台词")
        val options = results.drop(offset).take(25).map { line ->
            val at = (line.start + delay).coerceAtLeast(0L)
            val time = "%02d:%02d:%02d".format(at / 3600000, at / 60000 % 60, at / 1000 % 60)
            "$time   ${line.text}" to { player.seekTo(at) }
        }.toMutableList()
        if (offset > 0) options.add("上一页" to { timeline(results, offset - 25) })
        if (offset + 25 < results.size) options.add("下一页" to { timeline(results, offset + 25) })
        choices("字幕时间轴 · 共 ${results.size} 条", options)
    }
}
