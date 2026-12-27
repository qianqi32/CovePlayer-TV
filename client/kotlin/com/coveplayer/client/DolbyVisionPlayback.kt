package com.coveplayer.client

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.view.Display
import android.view.Display.HdrCapabilities
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.TrackOutput
import com.coveplayer.core.DolbyVisionBaseLayer
import com.coveplayer.core.DolbyVisionInfo
import java.io.EOFException
import java.io.IOException

internal class DolbyVisionPolicy(display: Display?, private val mode: String?) {
    private val hdr = if (Build.VERSION.SDK_INT >= 24) {
        display?.hdrCapabilities?.supportedHdrTypes?.toSet().orEmpty()
    } else emptySet()

    fun preserve(info: DolbyVisionInfo): Boolean {
        if (mode in setOf("忽略增强层", "强制 HDR10") || HdrCapabilities.HDR_TYPE_DOLBY_VISION !in hdr) return false
        val profile = when (info.profile) {
            5 -> CodecProfileLevel.DolbyVisionProfileDvheStn
            7 -> CodecProfileLevel.DolbyVisionProfileDvheDtb
            8 -> CodecProfileLevel.DolbyVisionProfileDvheSt
            else -> return false
        }
        return profile in dvProfiles
    }

    fun baseLayer(info: DolbyVisionInfo): DolbyVisionBaseLayer? {
        if (!hevcMain10) return null
        return when (val layer = info.compatibleLayer()) {
            DolbyVisionBaseLayer.HDR10, DolbyVisionBaseLayer.HDR10_PLUS -> when {
                layer == DolbyVisionBaseLayer.HDR10_PLUS && mode != "强制 HDR10" &&
                    HdrCapabilities.HDR_TYPE_HDR10_PLUS in hdr -> layer
                HdrCapabilities.HDR_TYPE_HDR10 in hdr -> DolbyVisionBaseLayer.HDR10
                else -> null
            }
            DolbyVisionBaseLayer.HLG -> layer.takeIf { mode != "强制 HDR10" && HdrCapabilities.HDR_TYPE_HLG in hdr }
            DolbyVisionBaseLayer.SDR -> layer.takeIf { mode != "强制 HDR10" }
            null -> null
        }
    }

    companion object {
        private fun profiles(mime: String): Set<Int> {
            if (Build.VERSION.SDK_INT < 21) return emptySet()
            return MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.asSequence()
                .filter { !it.isEncoder && it.supportedTypes.any { type -> type.equals(mime, true) } }
                .flatMap { codec ->
                    runCatching { codec.getCapabilitiesForType(mime).profileLevels.asSequence().map { it.profile } }
                        .getOrDefault(emptySequence())
                }.toSet()
        }

        private val dvProfiles by lazy { profiles(MimeTypes.VIDEO_DOLBY_VISION) }
        private val hevcMain10 by lazy {
            profiles(MimeTypes.VIDEO_H265).any {
                it == CodecProfileLevel.HEVCProfileMain10 || it == CodecProfileLevel.HEVCProfileMain10HDR10 ||
                    it == CodecProfileLevel.HEVCProfileMain10HDR10Plus
            }
        }
    }
}

internal fun baseLayerExtractors(delegate: ExtractorsFactory, layer: DolbyVisionBaseLayer?): ExtractorsFactory {
    if (layer == null) return delegate
    return object : ExtractorsFactory by delegate {
        override fun createExtractors(): Array<Extractor> =
            delegate.createExtractors().map { BaseLayerExtractor(it, layer) }.toTypedArray()

        override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
            delegate.createExtractors(uri, responseHeaders).map { BaseLayerExtractor(it, layer) }.toTypedArray()
    }
}

private class BaseLayerExtractor(
    private val upstream: Extractor, private val layer: DolbyVisionBaseLayer
) : Extractor by upstream {
    private val tracks = mutableMapOf<Int, BaseLayerTrack>()

    override fun init(output: ExtractorOutput) {
        upstream.init(object : ExtractorOutput by output {
            override fun track(id: Int, type: Int): TrackOutput {
                val track = output.track(id, type)
                return if (type == C.TRACK_TYPE_VIDEO)
                    tracks.getOrPut(id) { BaseLayerTrack(track, layer) } else track
            }
        })
    }

    override fun seek(position: Long, timeUs: Long) {
        tracks.values.forEach { it.reset() }
        upstream.seek(position, timeUs)
    }
}

private class BaseLayerTrack(
    private val output: TrackOutput, private val layer: DolbyVisionBaseLayer
) : TrackOutput {
    private var pending = ByteArray(0)
    private var length = 0
    private var filter = false

    fun reset() { length = 0 }

    override fun format(format: Format) {
        val mime = format.sampleMimeType
        filter = mime == MimeTypes.VIDEO_DOLBY_VISION || mime == MimeTypes.VIDEO_H265
        if (!filter) {
            output.format(format)
            return
        }
        val dvCodec = format.codecs?.takeIf { it.startsWith("dvhe.", true) || it.startsWith("dvh1.", true) }
        val profile = dvCodec?.split('.')?.getOrNull(1)?.toIntOrNull()
        if (format.drmInitData != null || (profile != null && profile !in 7..8)) {
            throw IOException("此 Dolby Vision 轨道没有可用的明文 HEVC 基础层")
        }
        val transfer = when (layer) {
            DolbyVisionBaseLayer.HDR10, DolbyVisionBaseLayer.HDR10_PLUS -> C.COLOR_TRANSFER_ST2084
            DolbyVisionBaseLayer.HLG -> C.COLOR_TRANSFER_HLG
            DolbyVisionBaseLayer.SDR -> C.COLOR_TRANSFER_SDR
        }
        val color = (format.colorInfo?.buildUpon() ?: ColorInfo.Builder()).setColorTransfer(transfer)
        if (layer != DolbyVisionBaseLayer.SDR) color.setColorSpace(C.COLOR_SPACE_BT2020)
        output.format(format.buildUpon()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs(format.codecs?.takeUnless { mime == MimeTypes.VIDEO_DOLBY_VISION || dvCodec != null })
            .setColorInfo(color.build())
            .setInitializationData(format.initializationData.map { data ->
                val copy = data.copyOf()
                copy.copyOf(stripDolbyVision(copy, copy.size))
            })
            .build())
    }

    private fun reserve(bytes: Int) {
        if (bytes < 0 || bytes > MAX_SAMPLE - length) throw IOException("Dolby Vision 视频帧过大")
        if (length + bytes > pending.size) {
            pending = pending.copyOf((length + bytes).coerceAtLeast(pending.size * 2).coerceAtMost(MAX_SAMPLE))
        }
    }

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        if (!filter) return output.sampleData(input, length, allowEndOfInput, sampleDataPart)
        if (sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) throw IOException("不支持此 Dolby Vision 视频帧格式")
        reserve(length)
        val read = input.read(pending, this.length, length)
        if (read == C.RESULT_END_OF_INPUT && !allowEndOfInput) throw EOFException()
        if (read > 0) this.length += read
        return read
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (!filter) {
            output.sampleData(data, length, sampleDataPart)
            return
        }
        if (sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) throw IOException("不支持此 Dolby Vision 视频帧格式")
        reserve(length)
        data.readBytes(pending, this.length, length)
        this.length += length
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        if (!filter) {
            output.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            return
        }
        if (cryptoData != null || size < 0 || offset < 0 || offset > length || size != length - offset) {
            throw IOException("无法读取 Dolby Vision 视频帧")
        }
        val filtered = stripDolbyVision(pending, size)
        if (filtered > 0) {
            output.sampleData(ParsableByteArray(pending, filtered), filtered)
            output.sampleMetadata(timeUs, flags, filtered, 0, null)
        }
        pending.copyInto(pending, 0, size, length)
        length = offset
    }

    // MP4/MKV 解复用输出 Annex B。保留基础层和原有 HDR SEI，移除 DV RPU 和增强层。
    private fun stripDolbyVision(data: ByteArray, size: Int): Int {
        if (size == 0) return 0
        var start = findStart(data, 0, size)
        if (start != 0) throw IOException("Dolby Vision 视频帧缺少 HEVC 起始码")
        var written = 0
        while (start < size) {
            val header = start + if (data[start + 2] == 1.toByte()) 3 else 4
            if (header + 1 >= size) throw IOException("HEVC 视频帧不完整")
            val next = findStart(data, header + 2, size)
            val first = data[header].toInt() and 0xff
            val second = data[header + 1].toInt() and 0xff
            val type = (first shr 1) and 63
            val layerId = ((first and 1) shl 5) or (second shr 3)
            if (layerId == 0 && type !in 62..63) {
                if (start != written) data.copyInto(data, written, start, next)
                written += next - start
            }
            start = next
        }
        return written
    }

    private fun findStart(data: ByteArray, from: Int, end: Int): Int {
        for (index in from until end - 2) {
            if (data[index] != 0.toByte() || data[index + 1] != 0.toByte()) continue
            if (data[index + 2] == 1.toByte() ||
                (index + 3 < end && data[index + 2] == 0.toByte() && data[index + 3] == 1.toByte())) return index
        }
        return end
    }

    companion object {
        private const val MAX_SAMPLE = 16 * 1024 * 1024
    }
}
