package com.coveplayer.client;

import android.content.Context;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.text.Cue;
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegSubtitleDecoder;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.List;

// 集中适配 Nextlib 0.19 的 JVM 接口。升级时对照 AssFileExtractor 和 NativeRenderer。
final class NativeAss implements AssTrack {
    private final FfmpegSubtitleDecoder decoder;

    NativeAss(Context context, byte[] script) {
        Format format = new Format.Builder().setSampleMimeType(MimeTypes.TEXT_SSA).build();
        ByteBuffer data = ByteBuffer.allocateDirect(script.length);
        data.put(script);
        ((Buffer) data).flip();
        decoder = new FfmpegSubtitleDecoder(context, format, null);
        try {
            // 外挂文件是时间原点为零的单个样本，台词时间由脚本自身提供。
            if (!decoder.decode(data, 0L, 0L)) {
                throw new IllegalArgumentException("无法解析 ASS 脚本");
            }
        } catch (RuntimeException | LinkageError failure) {
            decoder.close();
            throw failure;
        }
    }

    @Override public List<Cue> render(long positionMs, int width, int height) {
        return decoder.render(positionMs * 1000L, width, height);
    }

    @Override public void reset() {
        decoder.invalidateOutput();
    }

    @Override public void close() {
        decoder.close();
    }
}
