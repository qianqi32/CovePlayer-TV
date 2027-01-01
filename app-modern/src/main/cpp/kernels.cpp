#include <jni.h>
#include <client.h>
#include <mdk/Player.h>
#include <clocale>
#include <cstdio>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>
#include <atomic>
#include <sstream>

namespace {
// 一个实例只由对应的播放线程访问，Surface 在解码器完全退出后释放。
struct Session {
    jobject surface = nullptr;
    mpv_handle* mpv = nullptr;
    std::unique_ptr<mdk::Player> mdk;
    std::atomic<int64_t> decoded{0};
    bool loaded = false;
    bool passthroughRequested = false;
    int height = 0;
    int terminal = 0;
    int mpvError = 0;
    int64_t duration = 0;
    int activeAudio = 0;
    std::vector<int> audioIds, subtitleIds;

    void close(JNIEnv* env) {
        if (mpv) mpv_terminate_destroy(mpv);
        if (mdk) {
            mdk->set(mdk::State::Stopped);
            mdk->waitFor(mdk::State::Stopped, 3000);
            mdk->updateNativeSurface(nullptr);
            mdk.reset();
        }
        env->DeleteGlobalRef(surface);
    }

    int integer(const std::string& key) const {
        int64_t value = 0;
        mpv_get_property(mpv, key.c_str(), MPV_FORMAT_INT64, &value);
        return static_cast<int>(value);
    }

    double number(const char* key) const {
        double value = 0;
        mpv_get_property(mpv, key, MPV_FORMAT_DOUBLE, &value);
        return value;
    }

    std::string text(const std::string& key) const {
        char* value = mpv_get_property_string(mpv, key.c_str());
        if (!value) return {};
        std::string result(value);
        mpv_free(value);
        return result;
    }

    bool openMpv(const char* url, int width, int height, bool software, bool zeroCopy, long long position, bool play, int cacheMiB,
                 const char* configDir, const char* cacheDir, const char* passthrough, const char* shaders, const char* customOptions) {
        const auto cache = std::to_string(cacheMiB) + "MiB";
        mpv = mpv_create();
        if (!mpv) return false;
        int64_t wid = static_cast<int64_t>(reinterpret_cast<uintptr_t>(surface));
        if (mpv_set_option(mpv, "wid", MPV_FORMAT_INT64, &wid) < 0) return false;
        const auto size = std::to_string(width) + "x" + std::to_string(height);
        const auto start = std::to_string(position / 1000.0);
        const std::pair<const char*, const char*> options[] = {
            {"vo", "gpu"}, {"gpu-context", "android"}, {"android-surface-size", size.c_str()},
            {"ao", "audiotrack,opensles"}, {"hwdec", software ? "no" : (zeroCopy ? "mediacodec,mediacodec-copy" : "mediacodec-copy")},
            {"pause", play ? "no" : "yes"}, {"start", start.c_str()}, {"idle", "yes"},
            {"sub-auto", "no"}, {"audio-file-auto", "no"}, {"load-scripts", "no"},
            {"demuxer-max-bytes", cache.c_str()}, {"demuxer-max-back-bytes", "8MiB"}
        };
        for (const auto& option : options) {
            if (mpv_set_option_string(mpv, option.first, option.second) < 0) return false;
        }
        const std::pair<const char*, const char*> optional[] = {
            {"hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1"},
            {"profile", "fast"},
            {"opengl-es", "yes"},
            {"audio-set-media-role", "yes"}
        };
        for (const auto& option : optional) {
            mpv_set_option_string(mpv, option.first, option.second);
        }
        if (configDir && configDir[0] != '\0') {
            mpv_set_option_string(mpv, "config-dir", configDir);
        }
        if (cacheDir && cacheDir[0] != '\0') {
            mpv_set_option_string(mpv, "gpu-shader-cache-dir", cacheDir);
            mpv_set_option_string(mpv, "icc-cache-dir", cacheDir);
        }
        if (*shaders && mpv_set_option_string(mpv, "glsl-shaders", shaders) < 0) return false;
        std::istringstream input(customOptions);
        std::string option;
        while (std::getline(input, option, ';')) {
            auto delimiter = option.find('=');
            if (delimiter == std::string::npos || mpv_set_option_string(mpv, option.substr(0, delimiter).c_str(),
                    option.substr(delimiter + 1).c_str()) < 0) return false;
        }
        if (mpv_initialize(mpv) < 0) return false;
        // 随包 libmpv 在正常视频输出时按帧发送 TICK，默认未订阅。
        if (mpv_request_event(mpv, MPV_EVENT_TICK, 1) < 0) return false;
        passthroughRequested = passthrough && passthrough[0] != '\0' &&
            mpv_set_property_string(mpv, "audio-spdif", passthrough) >= 0;
        const char* cmd[] = {"loadfile", url, nullptr};
        return mpv_command_async(mpv, 0, cmd) >= 0;
    }

    int mpvState() {
        while (auto* event = mpv_wait_event(mpv, 0)) {
            if (event->event_id == MPV_EVENT_NONE) break;
            if (event->event_id == MPV_EVENT_PLAYBACK_RESTART) loaded = true;
            if (event->event_id == MPV_EVENT_TICK) ++decoded;
            if (event->event_id == MPV_EVENT_COMMAND_REPLY && event->error < 0 && terminal >= 0) {
                mpvError = event->error;
                terminal = -1;
            }
            if (event->event_id == MPV_EVENT_END_FILE) {
                auto* end = static_cast<mpv_event_end_file*>(event->data);
                // 优先保留文件自身的错误，避免后续停止事件或命令回执覆盖。
                if (end->reason == MPV_END_FILE_REASON_REDIRECT) continue;
                if (terminal < 0 && end->reason != MPV_END_FILE_REASON_ERROR) continue;
                mpvError = end->error;
                if (end->reason == MPV_END_FILE_REASON_EOF) terminal = 2;
                else if (end->error == MPV_ERROR_VO_INIT_FAILED) terminal = -2;
                // 部分构建在创建 EGL 上下文失败时只返回通用错误，限首次起播阶段重试。
                else if (!loaded && end->error == MPV_ERROR_GENERIC) terminal = -3;
                else terminal = -1;
                if (end->reason == MPV_END_FILE_REASON_ERROR) return terminal;
            }
        }
        if (terminal) return terminal;
        if (!loaded || text("paused-for-cache") == "yes" || text("seeking") == "yes") return 0;
        if (!text("current-vo").empty()) return 1;
        // EGL 初始化失败后 MPV 可能只保留音频输出。封面图不属于待播放的视频轨。
        const int count = integer("track-list/count");
        bool audio = false;
        for (int i = 0; i < count; ++i) {
            const auto path = "track-list/" + std::to_string(i) + "/";
            const auto type = text(path + "type");
            if (type == "video" && text(path + "albumart") != "yes") return -2;
            if (type == "audio") audio = true;
        }
        return audio ? 1 : -1;
    }

    int mdkState() {
        const auto status = mdk->mediaStatus();
        if (status & mdk::MediaStatus::Invalid) return -1;
        if (mdk->state() == mdk::State::Stopped) {
            if (status & mdk::MediaStatus::End) return 2;
            return loaded ? -1 : 0;
        }
        if (!(status & mdk::MediaStatus::Prepared) || (status & mdk::MediaStatus::Buffering)
            || (status & mdk::MediaStatus::Seeking)) return 0;
        if (!loaded) {
            const auto& info = mdk->mediaInfo();
            if (info.video.empty()) return -1;
            duration = info.duration;
            loaded = true;
        }
        return 1;
    }
};

Session* session(jlong handle) { return reinterpret_cast<Session*>(handle); }
}

#define JNI(name) Java_com_coveplayer_client_NativeBridge_##name
extern "C" {
int mpv_lavc_set_java_vm(JavaVM* vm);

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    std::setlocale(LC_NUMERIC, "C");
    return mpv_lavc_set_java_vm(vm) < 0 ? JNI_ERR : JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL JNI(open)(JNIEnv* env, jobject, jboolean useMpv, jobject surface,
        jint width, jint height, jstring source, jlong position, jboolean play, jboolean software, jboolean zeroCopy, jint buffer,
        jstring configDir, jstring cacheDir, jstring passthroughCodecs, jstring shaderPaths, jstring options) {
    auto s = std::make_unique<Session>();
    s->surface = env->NewGlobalRef(surface);
    if (!s->surface) return 0;
    s->height = height;
    const char* url = env->GetStringUTFChars(source, nullptr);
    const char* cfg = configDir ? env->GetStringUTFChars(configDir, nullptr) : nullptr;
    const char* cache = cacheDir ? env->GetStringUTFChars(cacheDir, nullptr) : nullptr;
    const char* passthrough = env->GetStringUTFChars(passthroughCodecs, nullptr);
    bool ok = true;
    if (useMpv) {
        const char* shaders = env->GetStringUTFChars(shaderPaths, nullptr);
        const char* extra = env->GetStringUTFChars(options, nullptr);
        ok = extra && shaders && s->openMpv(url, width, height, software, zeroCopy, position, play, buffer, cfg, cache, passthrough, shaders, extra);
        if (extra) env->ReleaseStringUTFChars(options, extra);
        if (shaders) env->ReleaseStringUTFChars(shaderPaths, shaders);
    } else {
        s->mdk = std::make_unique<mdk::Player>();
        auto& player = *s->mdk;
        player.onFrame<mdk::VideoFrame>([state = s.get()](mdk::VideoFrame&, int) {
            ++state->decoded;
            return 0;
        });
        player.updateNativeSurface(s->surface, width, height);
        if (software) player.setDecoders(mdk::MediaType::Video, {"FFmpeg"});
        else player.setDecoders(mdk::MediaType::Video, {"MediaCodec", "FFmpeg"});
        player.setBufferRange(1000, buffer);
        player.setMedia(url);
        player.prepare(position);
        if (play) player.set(mdk::State::Playing);
    }
    if (cacheDir && cache) env->ReleaseStringUTFChars(cacheDir, cache);
    if (passthrough) env->ReleaseStringUTFChars(passthroughCodecs, passthrough);
    if (configDir && cfg) env->ReleaseStringUTFChars(configDir, cfg);
    env->ReleaseStringUTFChars(source, url);
    if (!ok) {
        s->close(env);
        return 0;
    }
    return reinterpret_cast<jlong>(s.release());
}

JNIEXPORT void JNICALL JNI(close)(JNIEnv* env, jobject, jlong handle) {
    std::unique_ptr<Session> s(session(handle));
    s->close(env);
}

JNIEXPORT void JNICALL JNI(poll)(JNIEnv* env, jobject, jlong handle, jlongArray result) {
    auto& s = *session(handle);
    jlong values[5] = {};
    values[0] = s.mpv ? s.mpvState() : s.mdkState();
    if (values[0] < 0) values[1] = s.mpvError;
    if (values[0] == 1) {
        if (s.mpv) {
            values[1] = static_cast<jlong>(s.number("time-pos") * 1000);
            values[2] = static_cast<jlong>(s.number("duration") * 1000);
            // 暂停或无视频时也可能收到 TICK。用 VO 当前帧属性是否可读确认出画，
            // 逐行视频的 interlaced 值为 false 同样有效。计数从 1 开始，0 表示尚未出帧。
            int interlaced = 0;
            if (mpv_get_property(s.mpv, "video-frame-info/interlaced", MPV_FORMAT_FLAG, &interlaced) >= 0)
                values[4] = s.decoded.load() + 1;
            values[3] = static_cast<jlong>(s.number("demuxer-cache-duration") * 1000);
        } else {
            values[1] = s.mdk->position();
            values[2] = s.duration;
            values[4] = s.decoded.load();
            values[3] = s.mdk->buffered();
        }
    }
    env->SetLongArrayRegion(result, 0, 5, values);
}

JNIEXPORT void JNICALL JNI(play)(JNIEnv*, jobject, jlong handle, jboolean play) {
    auto& s = *session(handle);
    if (s.mpv) mpv_set_property_string(s.mpv, "pause", play ? "no" : "yes");
    else s.mdk->set(play ? mdk::State::Playing : mdk::State::Paused);
}

JNIEXPORT jboolean JNICALL JNI(stepFrame)(JNIEnv*, jobject, jlong handle, jboolean backward) {
    auto& s = *session(handle);
    if (!s.mpv) return JNI_FALSE;
    const char* args[] = {backward ? "frame-back-step" : "frame-step", nullptr};
    return mpv_command(s.mpv, args) >= 0;
}

JNIEXPORT jboolean JNICALL JNI(seek)(JNIEnv*, jobject, jlong handle, jlong position) {
    auto& s = *session(handle);
    if (s.mdk) return s.mdk->seek(position, mdk::SeekFlag::FromStart);
    auto seconds = std::to_string(position / 1000.0);
    const char* args[] = {"seek", seconds.c_str(), "absolute+exact", nullptr};
    return mpv_command(s.mpv, args) >= 0;
}

JNIEXPORT void JNICALL JNI(configure)(JNIEnv*, jobject, jlong handle, jfloat speed, jint aspect,
                                       jfloat scale, jint margin, jint color) {
    auto& s = *session(handle);
    if (s.mpv) {
        mpv_set_property_string(s.mpv, "speed", std::to_string(s.passthroughRequested ? 1.0f : speed).c_str());
        mpv_set_property_string(s.mpv, "keepaspect", aspect == 1 ? "no" : "yes");
        mpv_set_property_string(s.mpv, "panscan", aspect == 2 ? "1" : "0");
        mpv_set_property_string(s.mpv, "sub-scale", std::to_string(scale).c_str());
        mpv_set_property_string(s.mpv, "sub-pos", std::to_string(100 - margin).c_str());
        mpv_set_property_string(s.mpv, "sub-color", color == 1 ? "#FFFF00" : color == 2 ? "#00FFFF" : "#FFFFFF");
    } else {
        s.mdk->setPlaybackRate(speed);
        const float ratio = aspect == 1 ? mdk::IgnoreAspectRatio : aspect == 2 ? mdk::KeepAspectRatioCrop : mdk::KeepAspectRatio;
        s.mdk->setAspectRatio(ratio, s.surface);
        s.mdk->setProperty("subtitle.scale", scale);
        s.mdk->setProperty("subtitle.margin.y", s.height * margin / 100);
        s.mdk->setProperty("subtitle.color", color == 1 ? "0xffff00ff" : color == 2 ? "0x00ffffff" : "0xffffffff");
    }
}

JNIEXPORT jboolean JNICALL JNI(processing)(JNIEnv*, jobject, jlong handle, jint mode) {
    auto& s = *session(handle);
    const char* filter = "";
    if (mode == 1) filter = "lavfi=[equalizer=f=1800:t=q:w=0.85:g=4,acompressor=threshold=0.2:ratio=2:attack=8:release=150,alimiter=limit=0.96]";
    if (mode == 2) filter = "lavfi=[acompressor=threshold=0.063:ratio=5:attack=5:release=220:makeup=2.2,alimiter=limit=0.93]";
    return s.mpv && mpv_set_property_string(s.mpv, "af", filter) >= 0;
}

JNIEXPORT jstring JNICALL JNI(videoInfo)(JNIEnv* env, jobject, jlong handle) {
    auto& s = *session(handle);
    std::string codec;
    int height = 0;
    double fps = 0;
    int64_t bitrate = 0;
    if (s.mpv) {
        codec = s.text("video-format");
        height = s.integer("height");
        fps = s.number("container-fps");
        bitrate = s.integer("video-bitrate");
    } else {
        const auto& info = s.mdk->mediaInfo();
        if (!info.video.empty()) {
            const auto& video = info.video.front().codec;
            if (video.codec) codec = video.codec;
            height = video.height;
            fps = video.frame_rate;
            bitrate = video.bit_rate;
        }
    }
    if (height > 0) codec += "|" + std::to_string(height) + "P";
    if (fps > 0) {
        char rate[32];
        std::snprintf(rate, sizeof(rate), "%.3f FPS", fps);
        codec += std::string("|") + rate;
    }
    if (bitrate >= 1000) codec += "|" + std::to_string(bitrate / 1000) + " kbps";
    return env->NewStringUTF(codec.c_str());
}

JNIEXPORT jobjectArray JNICALL JNI(tracks)(JNIEnv* env, jobject, jlong handle, jboolean audio) {
    auto& s = *session(handle);
    std::vector<std::string> labels;
    auto audioDetails = [&](int channels, int rate, int64_t bitrate) {
        if (channels > 0) labels.back() += " · " + std::to_string(channels) + " 声道";
        if (rate > 0) labels.back() += " · " + std::to_string(rate) + " Hz";
        if (bitrate >= 1000) labels.back() += " · " + std::to_string(bitrate / 1000) + " kbps";
    };
    if (s.mpv) {
        auto& ids = audio ? s.audioIds : s.subtitleIds;
        ids.clear();
        const int count = s.integer("track-list/count");
        for (int i = 0; i < count; ++i) {
            auto path = "track-list/" + std::to_string(i) + "/";
            if (s.text(path + "type") != (audio ? "audio" : "sub")) continue;
            ids.push_back(s.integer(path + "id"));
            labels.push_back(s.text(path + "lang"));
            labels.push_back(s.text(path + "title"));
            labels.push_back(s.text(path + "codec"));
            if (audio) audioDetails(s.integer(path + "demux-channel-count"), s.integer(path + "demux-samplerate"),
                                    s.integer(path + "demux-bitrate"));
        }
    } else {
        auto collect = [&](const auto& track) {
            auto lang = track.metadata.find("language");
            auto title = track.metadata.find("title");
            labels.push_back(lang == track.metadata.end() ? "" : lang->second);
            labels.push_back(title == track.metadata.end() ? "" : title->second);
            labels.push_back(track.codec.codec ? track.codec.codec : "");
        };
        const auto& info = s.mdk->mediaInfo();
        if (audio) {
            for (const auto& track : info.audio) {
                collect(track);
                audioDetails(track.codec.channels, track.codec.sample_rate, track.codec.bit_rate);
            }
        } else {
            for (const auto& track : info.subtitle) collect(track);
        }
    }
    auto result = env->NewObjectArray(labels.size(), env->FindClass("java/lang/String"), nullptr);
    for (size_t i = 0; i < labels.size(); ++i) {
        auto value = env->NewStringUTF(labels[i].c_str());
        env->SetObjectArrayElement(result, i, value);
        env->DeleteLocalRef(value);
    }
    return result;
}

JNIEXPORT jstring JNICALL JNI(details)(JNIEnv* env, jobject, jlong handle) {
    auto& s = *session(handle);
    std::string out;
    auto addLine = [&](const std::string& line) {
        if (!line.empty()) out += line + "\n";
    };
    auto formatFps = [](double fps) {
        char buf[32];
        snprintf(buf, sizeof(buf), "%.2f fps", fps);
        return std::string(buf);
    };
    auto formatMbps = [](int64_t bps) {
        char buf[32];
        snprintf(buf, sizeof(buf), "%.2f Mbps", bps / 1000000.0);
        return std::string(buf);
    };
    if (s.mpv) {
        std::string vline = "视频   ";
        auto codec = s.text("video-format");
        if (codec.empty()) codec = s.text("video-codec");
        if (!codec.empty()) vline += codec;
        const int w = s.integer("width");
        const int h = s.integer("height");
        if (w > 0 && h > 0) vline += "   " + std::to_string(w) + " × " + std::to_string(h);
        double fps = s.number("estimated-vf-fps");
        if (fps <= 0) fps = s.number("container-fps");
        if (fps > 0) vline += "   " + formatFps(fps);
        const int64_t vbps = s.integer("video-bitrate");
        if (vbps >= 1000) vline += "   " + formatMbps(vbps);
        if (vline.size() > 7) addLine(vline);
        auto hwdec = s.text("hwdec-current");
        if (!hwdec.empty()) addLine("视频解码器   " + (hwdec == "no" ? "软件解码" : hwdec));
        auto primaries = s.text("video-params/primaries");
        auto gamma = s.text("video-params/gamma");
        if (!primaries.empty() || !gamma.empty()) {
            addLine("解码后色彩   " + primaries + (!primaries.empty() && !gamma.empty() ? " / " : "") + gamma);
        }
        const auto outputPrimaries = s.text("video-out-params/primaries");
        const auto outputGamma = s.text("video-out-params/gamma");
        if (!outputPrimaries.empty() || !outputGamma.empty()) {
            addLine("MPV 滤镜后色彩   " + outputPrimaries +
                (!outputPrimaries.empty() && !outputGamma.empty() ? " / " : "") + outputGamma);
        }
        const auto vo = s.text("current-vo");
        if (!vo.empty()) addLine("MPV 视频输出模块   " + vo);
        const int drops = s.integer("frame-drop-count");
        if (drops >= 0) addLine("丢帧   " + std::to_string(drops));
        auto acodec = s.text("audio-codec-name");
        const auto output = s.text("audio-out-params/format");
        if (output.rfind("spdif-", 0) == 0) addLine("音频直通   " + output.substr(6));
        else if (!output.empty()) addLine("音频直通   关闭 · PCM " + output);
        const int ach = s.integer("audio-params/channel-count");
        const int arate = s.integer("audio-params/samplerate");
        if (!acodec.empty() || ach > 0 || arate > 0) {
            std::string aline = "音频   " + acodec;
            if (ach > 0) aline += "   " + std::to_string(ach) + " 声道";
            if (arate > 0) aline += "   " + std::to_string(arate) + " Hz";
            addLine(aline);
        }
    } else {
        const auto& info = s.mdk->mediaInfo();
        if (!info.video.empty()) {
            const auto& v = info.video.front().codec;
            std::string vline = "视频   ";
            if (v.codec) vline += v.codec;
            if (v.width > 0 && v.height > 0) vline += "   " + std::to_string(v.width) + " × " + std::to_string(v.height);
            if (v.frame_rate > 0) vline += "   " + formatFps(v.frame_rate);
            if (v.bit_rate >= 1000) vline += "   " + formatMbps(v.bit_rate);
            if (v.format_name) vline += std::string("   ") + v.format_name;
            if (v.dovi_profile > 0) vline += "   Dolby Vision Profile " + std::to_string(v.dovi_profile);
            if (vline.size() > 7) addLine(vline);
        }
        if (!info.audio.empty()) {
            const size_t idx = (s.activeAudio >= 0 && static_cast<size_t>(s.activeAudio) < info.audio.size())
                ? static_cast<size_t>(s.activeAudio) : 0;
            const auto& a = info.audio[idx].codec;
            std::string aline = "音频   ";
            if (a.codec) aline += a.codec;
            if (a.channels > 0) aline += "   " + std::to_string(a.channels) + " 声道";
            if (a.sample_rate > 0) aline += "   " + std::to_string(a.sample_rate) + " Hz";
            if (a.bit_rate >= 1000) aline += "   " + std::to_string(a.bit_rate / 1000) + " kbps";
            if (aline.size() > 7) addLine(aline);
        }
    }
    return env->NewStringUTF(out.c_str());
}

JNIEXPORT void JNICALL JNI(setDelay)(JNIEnv*, jobject, jlong handle, jboolean audio, jlong delayMs) {
    auto& s = *session(handle);
    if (!s.mpv) return;
    mpv_set_property_string(s.mpv, audio ? "audio-delay" : "sub-delay", std::to_string(delayMs / 1000.0).c_str());
}

JNIEXPORT void JNICALL JNI(resize)(JNIEnv*, jobject, jlong handle, jint width, jint height) {
    auto& s = *session(handle);
    s.height = height;
    if (s.mpv) {
        const auto size = std::to_string(width) + "x" + std::to_string(height);
        mpv_set_property_string(s.mpv, "android-surface-size", size.c_str());
    } else if (s.mdk) {
        s.mdk->updateNativeSurface(s.surface, width, height);
    }
}

JNIEXPORT jbyteArray JNICALL JNI(secondaryText)(JNIEnv* env, jobject, jlong handle) {
    const auto text = session(handle)->text("secondary-sub-text");
    auto bytes = env->NewByteArray(text.size());
    if (bytes && !text.empty()) env->SetByteArrayRegion(bytes, 0, text.size(), reinterpret_cast<const jbyte*>(text.data()));
    return bytes;
}

JNIEXPORT jboolean JNICALL JNI(subtitleOption)(JNIEnv* env, jobject, jlong handle, jint index, jstring mode) {
    auto& s = *session(handle);
    if (!s.mpv) return false;
    if (env->GetStringLength(mode)) {
        const char* value = env->GetStringUTFChars(mode, nullptr);
        if (!value) return false;
        bool ok = mpv_set_property_string(s.mpv, "sub-ass-override", value) >= 0;
        env->ReleaseStringUTFChars(mode, value);
        return ok;
    }
    if (index >= static_cast<int>(s.subtitleIds.size())) return false;
    auto value = index < 0 ? "no" : std::to_string(s.subtitleIds[index]);
    if (mpv_set_property_string(s.mpv, "secondary-sid", value.c_str()) < 0) return false;
    // 当前 libmpv 不支持单独缩放次字幕。文本由顶部字幕层绘制，位图字幕保留原生渲染。
    std::string codec;
    const auto count = s.integer("track-list/count");
    for (int i = 0; index >= 0 && i < count; ++i) {
        const auto path = "track-list/" + std::to_string(i) + "/";
        if (s.text(path + "type") == "sub" && s.integer(path + "id") == s.subtitleIds[index]) {
            codec = s.text(path + "codec");
            break;
        }
    }
    const bool bitmap = codec == "hdmv_pgs_subtitle" || codec == "dvd_subtitle" || codec == "dvb_subtitle";
    return mpv_set_property_string(s.mpv, "secondary-sub-visibility", bitmap ? "yes" : "no") >= 0;
}

JNIEXPORT jboolean JNICALL JNI(select)(JNIEnv*, jobject, jlong handle, jboolean audio, jint index) {
    auto& s = *session(handle);
    if (s.mpv) {
        const auto& ids = audio ? s.audioIds : s.subtitleIds;
        if (index >= static_cast<int>(ids.size())) return false;
        auto value = index < 0 ? "no" : std::to_string(ids[index]);
        return mpv_set_property_string(s.mpv, audio ? "aid" : "sid", value.c_str()) >= 0;
    }
    if (audio && index >= 0) s.activeAudio = index;
    std::set<int> tracks;
    if (index >= 0) tracks.insert(index);
    s.mdk->setActiveTracks(audio ? mdk::MediaType::Audio : mdk::MediaType::Subtitle, tracks);
    return true;
}
}
