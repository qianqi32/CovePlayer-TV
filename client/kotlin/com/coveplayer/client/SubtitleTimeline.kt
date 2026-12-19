package com.coveplayer.client

import android.os.Handler
import android.os.Looper
import androidx.media3.common.text.Cue
import androidx.media3.ui.SubtitleView
import com.coveplayer.core.ServerError
import java.io.InputStream
import java.util.concurrent.Executors

private class Caption(val start: Long, val end: Long, val text: String)
internal interface AssTrack {
    // null 表示画面未变，空列表表示清除上一帧。
    fun render(positionMs: Long, width: Int, height: Int): List<Cue>?
    fun reset()
    fun close()
}
private val clockPattern = Regex("""(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{1,3})""")
private val tags = Regex("""<[^>]+>|\{\\[^}]*\}""")

private fun timestamp(value: String): Long? {
    val parts = clockPattern.matchEntire(value.trim())?.groupValues ?: return null
    val hours = parts[1].ifEmpty { "0" }.toIntOrNull() ?: return null
    return ((hours * 60L + parts[2].toInt()) * 60 + parts[3].toInt()) * 1000 + parts[4].padEnd(3, '0').toInt()
}

private class Captions(val lines: List<Caption>, val script: ByteArray?)

private fun parseCaptions(input: InputStream): Captions {
    val lines = mutableListOf<Caption>()
    var script: StringBuilder? = null
    val reader = input.bufferedReader()
    var length = 0
    fun next(): String? {
        val line = reader.readLine() ?: return null
        length += line.length + 1
        if (length > 4_000_000) throw ServerError("字幕文件过大")
        val value = line.removePrefix("\uFEFF")
        if (value.trim().equals("[Script Info]", true) && script == null) script = StringBuilder()
        script?.appendLine(value)
        return value.trim()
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
        if (end > start && clean.isNotEmpty()) lines.add(Caption(start, end, clean))
    }
    if (lines.isEmpty()) throw ServerError("未找到字幕，请选择 UTF-8 格式的 SRT、VTT、ASS 或 SSA 文件")
    return Captions(lines.sortedBy { it.start }, script?.toString()?.toByteArray())
}

internal class SubtitleTimeline(
    private val player: KernelSession,
    val overlay: SubtitleView,
    private val choices: (String, List<Pair<String, () -> Unit>>) -> Unit,
    private val search: (String, (String) -> Unit) -> Unit,
    private val information: (String, String) -> Unit
) : Runnable {
    private val handler = Handler(Looper.getMainLooper())
    private var lines = emptyList<Caption>()
    private val frames = Executors.newSingleThreadExecutor()
    private val frameInterval = if (overlay.context.reducedMemory()) 100L else 34L
    private var track: AssTrack? = null
    private var generation = 0
    private var styled = false
    private var lastEnd = LongArray(0)
    private var delay = 0L
    private var current = ""
    private var reader: Thread? = null

    fun load(open: () -> InputStream) {
        reader?.interrupt()
        val context = overlay.context.applicationContext
        val worker = Thread {
            val owner = Thread.currentThread()
            try {
                val result = open().use(::parseCaptions)
                if (owner.isInterrupted) return@Thread
                val parsed = try {
                    result.script?.let { context.parseAss(it) }
                } catch (error: InterruptedException) {
                    return@Thread
                } catch (error: Exception) {
                    null
                } catch (error: LinkageError) {
                    null
                }
                handler.post {
                    if (reader !== owner) {
                        parsed?.close()
                        return@post
                    }
                    if (lines.isEmpty()) player.externalSubtitle(true)
                    lines = result.lines
                    generation++
                    track?.let { old -> frames.execute { old.close() } }
                    track = parsed
                    styled = track != null
                    current = ""
                    overlay.setCues(emptyList())
                    if (result.script != null && !styled) information("外挂字幕", "无法解析原始样式，已使用文字模式")
                    delay = 0L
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
            if (line.end > at) active.add(line.text)
        }
        val text = active.asReversed().joinToString("\n")
        if (text != current) {
            current = text
            overlay.setCues(if (text.isEmpty()) emptyList() else listOf(Cue.Builder().setText(text).build()))
        }
        handler.postDelayed(this, 100)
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
        reader?.interrupt()
        reader = null
        handler.removeCallbacks(this)
        if (lines.isEmpty()) return
        lines = emptyList()
        generation++
        track?.let { old -> frames.execute { old.close() } }
        track = null
        styled = false
        lastEnd = LongArray(0)
        current = ""
        overlay.setCues(emptyList())
        player.externalSubtitle(false)
    }

    fun actions(): List<Pair<String, () -> Unit>> {
        if (lines.isEmpty()) return emptyList()
        val modes = mutableListOf<Pair<String, () -> Unit>>()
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
                delay += step
                adjust()
            }
        }
        choices("外挂字幕偏移 · $delay ms", steps + listOf("归零" to { delay = 0L }, "完成" to {}))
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
