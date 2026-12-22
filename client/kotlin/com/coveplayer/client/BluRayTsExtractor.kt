package com.coveplayer.client

import androidx.media3.common.C
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import kotlin.math.abs

internal class BluRayTsExtractor(
    private val access: BluRayAccessWindow,
    private val clock: TimestampAdjuster,
    private val ts: Extractor
) : Extractor by ts {
    @Volatile private var offsetUs = C.TIME_UNSET
    @Volatile private var inputLength = C.LENGTH_UNSET.toLong()
    private var hasPcrSeek = false
    private var publishSeekMap: (() -> Unit)? = null
    private var bytesBeforeCalibration = 0L

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        inputLength = input.length
        val start = input.position
        val result = ts.read(input, seekPosition)
        if (publishSeekMap != null) {
            bytesBeforeCalibration += input.position - start
            if (bytesBeforeCalibration >= 2 * 1024 * 1024L || result == Extractor.RESULT_END_OF_INPUT) {
                finishCalibration()
            }
        }
        return result
    }

    private fun finishCalibration() {
        val publish = publishSeekMap ?: return
        publishSeekMap = null
        publish()
    }

    override fun init(output: ExtractorOutput) {
        ts.init(object : ExtractorOutput by output {
            override fun track(id: Int, type: Int): TrackOutput {
                val track = output.track(id, type)
                if (type != C.TRACK_TYPE_VIDEO) return track
                return object : TrackOutput by track {
                    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int,
                                                cryptoData: TrackOutput.CryptoData?) {
                        // 读到视频样本才说明提取器已完成节目表初始化或上一轮 PCR 搜索。
                        hasPcrSeek = false
                        val clockOffset = clock.timestampOffsetUs
                        offsetUs = if (clock.firstSampleTimestampUs == 0L && clockOffset != C.TIME_UNSET &&
                            abs(clockOffset + access.originUs) <= 2_000_000L) {
                            clockOffset
                        } else {
                            C.TIME_UNSET
                        }
                        track.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                        finishCalibration()
                    }
                }
            }

            override fun seekMap(seekMap: SeekMap) {
                if (!seekMap.isSeekable) {
                    output.seekMap(seekMap)
                    return
                }
                val indexed = object : SeekMap by seekMap {
                    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints =
                        indexedPoints(timeUs) ?: seekMap.getSeekPoints(timeUs)
                }
                // 先等片段开头的样本校准时钟，初次续播也能使用索引。等待量有上限。
                publishSeekMap = { output.seekMap(indexed) }
            }
        })
    }

    override fun seek(position: Long, timeUs: Long) {
        val point = indexedPoints(timeUs)?.first
        if (!hasPcrSeek && position > 0 && point?.position == position) {
            // 两版 Media3 在 timeUs 为 0 时只清理 TS 读状态，保留已校准的时间基准。
            ts.seek(position, 0)
        } else {
            offsetUs = C.TIME_UNSET
            hasPcrSeek = hasPcrSeek || timeUs != 0L
            ts.seek(position, timeUs)
        }
    }

    private fun indexedPoints(timeUs: Long): SeekMap.SeekPoints? {
        val offset = offsetUs
        val length = inputLength
        if (timeUs <= 0 || offset == C.TIME_UNSET || length <= 0) return null
        val points = access.points(timeUs, offset) ?: return null
        if (points.first.position >= length) return null
        return if (points.second.position >= length) SeekMap.SeekPoints(points.first) else points
    }
}
