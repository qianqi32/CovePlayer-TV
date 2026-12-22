#include <jni.h>
#include <algorithm>
#include <cerrno>
#include <climits>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>
#include <sys/stat.h>
#include <unistd.h>

#include "blockinput.h"
#include "udfread.h"

namespace {
struct ImageInput : udfread_block_input {
    int fd = -1;
    uint32_t blocks = 0;
    JavaVM* vm = nullptr;
    jobject remote = nullptr;
    jmethodID readAt = nullptr;
    jbyteArray bytes = nullptr;

    JNIEnv* env() const {
        JNIEnv* result = nullptr;
        if (vm) vm->GetEnv(reinterpret_cast<void**>(&result), JNI_VERSION_1_6);
        return result;
    }

    ~ImageInput() {
        if (fd >= 0) ::close(fd);
        if (auto* jni = env()) {
            jni->DeleteGlobalRef(bytes);
            jni->DeleteGlobalRef(remote);
        }
    }
};

constexpr int readBufferSize = 64 * 1024;

int readBlocks(udfread_block_input* input, uint32_t first, void* buffer, uint32_t count, int) {
    const auto& image = *static_cast<ImageInput*>(input);
    if (first >= image.blocks) return 0;
    count = std::min(count, image.blocks - first);
    if (count > INT_MAX / UDF_BLOCK_SIZE) return -1;
    const auto size = static_cast<size_t>(count) * UDF_BLOCK_SIZE;
    const auto start = static_cast<off64_t>(first) * UDF_BLOCK_SIZE;
    size_t done = 0;
    if (image.remote) {
        // libudfread 同步调用读取回调，当前线程已从 JVM 进入 JNI。
        auto* env = image.env();
        if (!env) return -1;
        while (done < size) {
            const auto amount = static_cast<jint>(std::min(size - done, static_cast<size_t>(readBufferSize)));
            const auto offset = static_cast<jlong>(start) + static_cast<jlong>(done);
            const auto read = env->CallIntMethod(image.remote, image.readAt, offset, image.bytes, amount);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                return -1;
            }
            if (read != amount) return -1;
            env->GetByteArrayRegion(image.bytes, 0, read, static_cast<jbyte*>(buffer) + done);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                return -1;
            }
            done += read;
        }
        return static_cast<int>(count);
    }
    while (done < size) {
        const auto n = pread64(image.fd, static_cast<char*>(buffer) + done, size - done, start + done);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return -1;
        if (n == 0) break;
        done += n;
    }
    return static_cast<int>(done / UDF_BLOCK_SIZE);
}

jlong openVolume(std::unique_ptr<ImageInput> image, int64_t length) {
    const auto blocks = length / UDF_BLOCK_SIZE;
    if (blocks <= 0 || static_cast<uint64_t>(blocks) > UINT32_MAX) return 0;
    image->blocks = static_cast<uint32_t>(blocks);
    image->size = [](udfread_block_input* input) { return static_cast<ImageInput*>(input)->blocks; };
    image->read = readBlocks;
    image->close = [](udfread_block_input* input) {
        delete static_cast<ImageInput*>(input);
        return 0;
    };
    std::unique_ptr<udfread, decltype(&udfread_close)> volume(udfread_init(), udfread_close);
    if (!volume || udfread_open_input(volume.get(), image.get()) != 0) return 0;
    image.release();
    return reinterpret_cast<jlong>(volume.release());
}

template<class T> T* pointer(jlong handle) {
    return reinterpret_cast<T*>(handle);
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_coveplayer_client_IsoNative_openVolume(JNIEnv*, jobject, jint fd) {
    auto image = std::make_unique<ImageInput>();
    struct stat64 status{};
    image->fd = dup(fd);
    if (image->fd < 0 || fstat64(image->fd, &status) != 0 || !S_ISREG(status.st_mode)) return 0;
    return openVolume(std::move(image), status.st_size);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_coveplayer_client_IsoNative_openRemoteVolume(JNIEnv* env, jobject, jobject reader, jlong length) {
    auto image = std::make_unique<ImageInput>();
    if (env->GetJavaVM(&image->vm) != JNI_OK) return 0;
    const auto type = env->GetObjectClass(reader);
    image->readAt = env->GetMethodID(type, "readAt", "(J[BI)I");
    if (!image->readAt) return 0;
    image->remote = env->NewGlobalRef(reader);
    if (!image->remote) return 0;
    const auto bytes = env->NewByteArray(readBufferSize);
    if (!bytes) return 0;
    image->bytes = static_cast<jbyteArray>(env->NewGlobalRef(bytes));
    if (!image->bytes) return 0;
    return openVolume(std::move(image), length);
}

extern "C" JNIEXPORT void JNICALL
Java_com_coveplayer_client_IsoNative_closeVolume(JNIEnv*, jobject, jlong volume) {
    udfread_close(pointer<udfread>(volume));
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_coveplayer_client_IsoNative_list(JNIEnv* env, jobject, jlong volume, jstring path, jboolean directories) {
    const auto* name = env->GetStringUTFChars(path, nullptr);
    if (!name) return nullptr;
    std::unique_ptr<UDFDIR, decltype(&udfread_closedir)> dir(
            udfread_opendir(pointer<udfread>(volume), name), udfread_closedir);
    env->ReleaseStringUTFChars(path, name);
    if (!dir) return nullptr;
    const unsigned int type = directories ? UDF_DT_DIR : UDF_DT_REG;
    std::vector<std::string> names;
    udfread_dirent entry{};
    while (udfread_readdir(dir.get(), &entry)) {
        if (entry.d_type != type) continue;
        std::string filename(entry.d_name);
        if (filename.size() > 16 || filename.empty() ||
            filename.find_first_not_of("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789.") !=
                std::string::npos || filename == "." || filename == "..") continue;
        if (names.size() == 10000) return nullptr;
        names.push_back(std::move(filename));
    }
    const auto stringClass = env->FindClass("java/lang/String");
    if (!stringClass) return nullptr;
    const auto result = env->NewObjectArray(static_cast<jsize>(names.size()), stringClass, nullptr);
    if (!result) return nullptr;
    for (size_t index = 0; index < names.size(); ++index) {
        const auto value = env->NewStringUTF(names[index].c_str());
        if (!value) return nullptr;
        env->SetObjectArrayElement(result, static_cast<jsize>(index), value);
        env->DeleteLocalRef(value);
        if (env->ExceptionCheck()) return nullptr;
    }
    return result;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_coveplayer_client_IsoNative_openFile(JNIEnv* env, jobject, jlong volume, jstring path) {
    const auto* name = env->GetStringUTFChars(path, nullptr);
    if (!name) return 0;
    const auto file = udfread_file_open(pointer<udfread>(volume), name);
    env->ReleaseStringUTFChars(path, name);
    return reinterpret_cast<jlong>(file);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_coveplayer_client_IsoNative_size(JNIEnv*, jobject, jlong file) {
    return udfread_file_size(pointer<UDFFILE>(file));
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_coveplayer_client_IsoNative_seek(JNIEnv*, jobject, jlong file, jlong position) {
    return udfread_file_seek(pointer<UDFFILE>(file), position, SEEK_SET);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_coveplayer_client_IsoNative_read(JNIEnv* env, jobject, jlong file, jbyteArray target,
                                          jint offset, jint length) {
    if (offset < 0 || length < 0 || offset > env->GetArrayLength(target) - length) return -1;
    jbyte buffer[UDF_BLOCK_SIZE * 24];
    const auto count = udfread_file_read(pointer<UDFFILE>(file), buffer,
                                        std::min(static_cast<size_t>(length), sizeof(buffer)));
    if (count > 0) env->SetByteArrayRegion(target, offset, static_cast<jsize>(count), buffer);
    return static_cast<jint>(count);
}

extern "C" JNIEXPORT void JNICALL
Java_com_coveplayer_client_IsoNative_closeFile(JNIEnv*, jobject, jlong file) {
    udfread_file_close(pointer<UDFFILE>(file));
}
