# Cast 通过清单中的类名实例化配置提供器。
-keep class com.coveplayer.client.CoveCastOptions { public <init>(); }

# Nextlib 从 JNI 回调解码器，并按完整签名查找输出缓冲区。
-keep class io.github.anilbeesetti.nextlib.media3ext.ffdecoder.Ffmpeg* { *; }
-keepnames class androidx.media3.decoder.SimpleDecoderOutputBuffer
