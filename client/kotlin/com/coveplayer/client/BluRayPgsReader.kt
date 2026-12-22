package com.coveplayer.client

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsPayloadReader
import java.io.ByteArrayOutputStream

internal class BluRayPayloadReaders(
    private val subtitleLanguages: Map<Int, String>,
    private val defaults: DefaultTsPayloadReaderFactory = DefaultTsPayloadReaderFactory(
        DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
) : TsPayloadReader.Factory by defaults {
    override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? =
        if (streamType == 0x90) PesReader(BluRayPgsReader(esInfo.language, subtitleLanguages))
        else defaults.createPayloadReader(streamType, esInfo)
}

private class BluRayPgsReader(private val language: String?, private val subtitleLanguages: Map<Int, String>) :
    ElementaryStreamReader {
    private lateinit var output: TrackOutput
    // 一个图形显示组可能包含多条 PES，选择 Presentation Composition 的时间作为整组 PTS。
    private var display = ByteArrayOutputStream()
    private val header = ByteArray(3)
    private val payload = ByteArray(0xffff)
    private var headerSize = 0
    private var payloadSize = 0
    private var segmentTimeUs = C.TIME_UNSET
    private var timeUs = C.TIME_UNSET
    private var displayTimeUs = C.TIME_UNSET

    override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
        idGenerator.generateNewId()
        output = extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_TEXT)
        val pid = idGenerator.trackId and 0x1fff
        output.format(Format.Builder().setId(idGenerator.formatId)
            .setLabel("PGS · PID $pid")
            .setLanguage(language ?: subtitleLanguages[pid])
            .setSampleMimeType(MimeTypes.APPLICATION_PGS).setContainerMimeType(MimeTypes.VIDEO_MP2T)
            .setSubsampleOffsetUs(Format.OFFSET_SAMPLE_RELATIVE).build())
    }

    override fun seek() {
        headerSize = 0
        payloadSize = 0
        timeUs = C.TIME_UNSET
        clearDisplay()
    }

    override fun packetStarted(pesTimeUs: Long, flags: Int) {
        timeUs = pesTimeUs
    }

    override fun packetFinished() = Unit

    override fun consume(data: ParsableByteArray) {
        while (data.bytesLeft() > 0) {
            if (headerSize < header.size) {
                if (headerSize == 0) segmentTimeUs = timeUs
                val count = minOf(header.size - headerSize, data.bytesLeft())
                data.readBytes(header, headerSize, count)
                headerSize += count
                if (headerSize < header.size) return
                val type = header[0].unsigned()
                // 跳播可能落在某个显示组中间，等下一条 PCS 再开始收集。
                if (type !in 0x14..0x17 && type != 0x80) {
                    seek()
                    data.skipBytes(data.bytesLeft())
                    return
                }
            }
            val length = (header[1].unsigned() shl 8) or header[2].unsigned()
            val count = minOf(length - payloadSize, data.bytesLeft())
            data.readBytes(payload, payloadSize, count)
            payloadSize += count
            if (payloadSize == length) {
                appendSegment(header[0].unsigned(), length)
                headerSize = 0
                payloadSize = 0
            }
        }
    }

    private fun Byte.unsigned() = toInt() and 0xff

    private fun u16(offset: Int) = (payload[offset].unsigned() shl 8) or payload[offset + 1].unsigned()

    private fun appendSegment(type: Int, length: Int) {
        if (type == 0x16) {
            clearDisplay()
            displayTimeUs = segmentTimeUs.takeIf { length >= 11 } ?: C.TIME_UNSET
        }
        if (displayTimeUs == C.TIME_UNSET) return
        val invalidObject = type == 0x15 && (length < 4 ||
            (payload[3].unsigned() and 0x80 != 0 &&
                (length < 11 || u16(7) !in 1..3840 || u16(9) !in 1..2160 ||
                    (payload[4].unsigned() shl 16 or u16(5)) > 4 * 1024 * 1024)))
        if (invalidObject || display.size() + header.size + length > 4 * 1024 * 1024) {
            clearDisplay()
            return
        }
        display.write(header)
        display.write(payload, 0, length)
        if (type == 0x80) {
            val bytes = display.toByteArray()
            output.sampleData(ParsableByteArray(bytes), bytes.size)
            output.sampleMetadata(displayTimeUs, C.BUFFER_FLAG_KEY_FRAME, bytes.size, 0, null)
            clearDisplay()
        }
    }

    private fun clearDisplay() {
        if (display.size() > 256 * 1024) display = ByteArrayOutputStream() else display.reset()
        displayTimeUs = C.TIME_UNSET
    }
}
