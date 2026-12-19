#include <jni.h>
#include <client.h>
#include <mdk/Player.h>
#include <memory>
#include <string>
#include <vector>

namespace {
// 一个实例只由对应的播放线程访问，Surface 在解码器完全退出后释放。
struct Session {
    jobject surface = nullptr;
    mpv_handle* mpv = nullptr;
    std::unique_ptr<mdk::Player> mdk;
    bool loaded = false;
    int height = 0;
    int terminal = 0;
    int64_t duration = 0;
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

    bool openMpv(const char* url, int width, int height, bool software, long long position, bool play, int cacheMiB) {
        const auto cache = std::to_string(cacheMiB) + "MiB";
        mpv = mpv_create();
        if (!mpv) return false;
        int64_t wid = reinterpret_cast<intptr_t>(surface);
        if (mpv_set_option(mpv, "wid", MPV_FORMAT_INT64, &wid) < 0) return false;
        const auto size = std::to_string(width) + "x" + std::to_string(height);
        const auto start = std::to_string(position / 1000.0);
        const std::pair<const char*, const char*> options[] = {
            {"vo", "gpu"}, {"gpu-context", "android"}, {"android-surface-size", size.c_str()},
            {"ao", "audiotrack,opensles"}, {"hwdec", software ? "no" : "mediacodec-copy"},
            {"pause", play ? "no" : "yes"}, {"start", start.c_str()}, {"idle", "yes"},
            {"sub-auto", "no"}, {"audio-file-auto", "no"}, {"load-scripts", "no"},
            {"demuxer-max-bytes", cache.c_str()}, {"demuxer-max-back-bytes", "8MiB"}
        };
        for (const auto& option : options) {
            if (mpv_set_option_string(mpv, option.first, option.second) < 0) return false;
        }
        if (mpv_initialize(mpv) < 0) return false;
        const char* cmd[] = {"loadfile", url, nullptr};
        return mpv_command_async(mpv, 0, cmd) >= 0;
    }

    int mpvState() {
        while (auto* event = mpv_wait_event(mpv, 0)) {
            if (event->event_id == MPV_EVENT_NONE) break;
            if (event->event_id == MPV_EVENT_PLAYBACK_RESTART) loaded = true;
            if (event->event_id == MPV_EVENT_COMMAND_REPLY && event->error < 0) terminal = -1;
            if (event->event_id == MPV_EVENT_END_FILE) {
                auto* end = static_cast<mpv_event_end_file*>(event->data);
                terminal = end->reason == MPV_END_FILE_REASON_EOF ? 2 : -1;
            }
        }
        if (terminal) return terminal;
        if (!loaded || text("paused-for-cache") == "yes" || text("seeking") == "yes") return 0;
        return text("current-vo").empty() ? -1 : 1;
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
    return mpv_lavc_set_java_vm(vm) < 0 ? JNI_ERR : JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL JNI(open)(JNIEnv* env, jobject, jboolean useMpv, jobject surface,
        jint width, jint height, jstring source, jlong position, jboolean play, jboolean software, jint buffer) {
    auto s = std::make_unique<Session>();
    s->surface = env->NewGlobalRef(surface);
    s->height = height;
    const char* url = env->GetStringUTFChars(source, nullptr);
    bool ok = true;
    if (useMpv) {
        ok = s->openMpv(url, width, height, software, position, play, buffer);
    } else {
        s->mdk = std::make_unique<mdk::Player>();
        auto& player = *s->mdk;
        player.updateNativeSurface(s->surface, width, height);
        if (software) player.setDecoders(mdk::MediaType::Video, {"FFmpeg"});
        else player.setDecoders(mdk::MediaType::Video, {"MediaCodec", "FFmpeg"});
        player.setBufferRange(1000, buffer);
        player.setMedia(url);
        player.prepare(position);
        if (play) player.set(mdk::State::Playing);
    }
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
    jlong values[4] = {};
    values[0] = s.mpv ? s.mpvState() : s.mdkState();
    if (values[0] == 1) {
        if (s.mpv) {
            values[1] = static_cast<jlong>(s.number("time-pos") * 1000);
            values[2] = static_cast<jlong>(s.number("duration") * 1000);
            values[3] = static_cast<jlong>(s.number("demuxer-cache-duration") * 1000);
        } else {
            values[1] = s.mdk->position();
            values[2] = s.duration;
            values[3] = s.mdk->buffered();
        }
    }
    env->SetLongArrayRegion(result, 0, 4, values);
}

JNIEXPORT void JNICALL JNI(play)(JNIEnv*, jobject, jlong handle, jboolean play) {
    auto& s = *session(handle);
    if (s.mpv) mpv_set_property_string(s.mpv, "pause", play ? "no" : "yes");
    else s.mdk->set(play ? mdk::State::Playing : mdk::State::Paused);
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
        mpv_set_property_string(s.mpv, "speed", std::to_string(speed).c_str());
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
    if (fps > 0) codec += "|" + std::to_string(int(fps + 0.5)) + " FPS";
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
            labels.push_back(s.text(path + "codec"));
            if (audio) audioDetails(s.integer(path + "demux-channel-count"), s.integer(path + "demux-samplerate"),
                                    s.integer(path + "demux-bitrate"));
        }
    } else {
        auto collect = [&](const auto& track) {
            auto lang = track.metadata.find("language");
            labels.push_back(lang == track.metadata.end() ? "" : lang->second);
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

JNIEXPORT jboolean JNICALL JNI(select)(JNIEnv*, jobject, jlong handle, jboolean audio, jint index) {
    auto& s = *session(handle);
    if (s.mpv) {
        const auto& ids = audio ? s.audioIds : s.subtitleIds;
        if (index >= static_cast<int>(ids.size())) return false;
        auto value = index < 0 ? "no" : std::to_string(ids[index]);
        return mpv_set_property_string(s.mpv, audio ? "aid" : "sid", value.c_str()) >= 0;
    }
    std::set<int> tracks;
    if (index >= 0) tracks.insert(index);
    s.mdk->setActiveTracks(audio ? mdk::MediaType::Audio : mdk::MediaType::Subtitle, tracks);
    return true;
}
}
