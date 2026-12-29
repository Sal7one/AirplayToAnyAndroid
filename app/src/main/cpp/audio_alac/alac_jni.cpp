// SPDX-License-Identifier: Apache-2.0
#include "bounded_alac.h"
#include "../jni/jni_support.h"
#include "../jni/native_handles.h"

#include <vector>

namespace {

namespace bridge = fossmirror::jni;
using fossmirror::alac::Decoder;

// NativeHandles serializes access per session. Keep the bounded packet and
// output scratch here so concurrent streams never share or pin Java buffers.
struct Session {
    Decoder decoder;
    const size_t maxOutputBytes;
    std::vector<uint8_t> input;
    std::vector<uint8_t> output;

    Session(int rate, int channels, int frames)
        : decoder(rate, channels, frames), maxOutputBytes(static_cast<size_t>(frames) * 4) {}

    bool decode(JNIEnv* env, jbyteArray frame) {
        const auto size = bridge::arraySize(env, frame, 1, Decoder::kMaxPacketBytes);
        input.resize(static_cast<size_t>(size));
        if (!bridge::readBytes(env, frame, size, input.data())) return false;
        decoder.decodeInto(input.data(), input.size(), output);
        return true;
    }
};

auto& decoders() {
    static bridge::NativeHandles<Session, 0x41> registry;
    return registry;
}

jlong create(JNIEnv* env, jobject, jint rate, jint channels, jint frames) noexcept {
    return bridge::boundary<jlong>(env, 0, [&] { return decoders().create(rate, channels, frames); });
}

jbyteArray decode(JNIEnv* env, jobject, jlong handle, jbyteArray frame) noexcept {
    return bridge::boundary<jbyteArray>(env, nullptr, [&] {
        return decoders().with(handle, [&](Session& session) -> jbyteArray {
            if (!session.decode(env, frame)) return nullptr;
            return bridge::writeBytes(env, session.output.data(), session.output.size());
        });
    });
}

jint decodeInto(JNIEnv* env, jobject, jlong handle, jbyteArray frame, jbyteArray output) noexcept {
    return bridge::boundary<jint>(env, 0, [&] {
        return decoders().with(handle, [&](Session& session) -> jint {
            bridge::arraySize(env, output, session.maxOutputBytes, session.maxOutputBytes);
            if (!session.decode(env, frame)) return 0;
            const auto size = static_cast<jsize>(session.output.size());
            env->SetByteArrayRegion(output, 0, size, reinterpret_cast<const jbyte*>(session.output.data()));
            return env->ExceptionCheck() ? 0 : size;
        });
    });
}

void flush(JNIEnv* env, jobject, jlong handle) noexcept {
    bridge::boundary(env, [&] { decoders().with(handle, [](Session& session) { session.decoder.flush(); }); });
}

void close(JNIEnv* env, jobject, jlong handle) noexcept {
    bridge::boundary(env, [&] { decoders().close(handle); });
}

const JNINativeMethod methods[] = {
    {"nativeCreate", "(III)J", reinterpret_cast<void*>(create)},
    {"nativeDecode", "(J[B)[B", reinterpret_cast<void*>(decode)},
    {"nativeDecodeInto", "(J[B[B)I", reinterpret_cast<void*>(decodeInto)},
    {"nativeFlush", "(J)V", reinterpret_cast<void*>(flush)},
    {"nativeClose", "(J)V", reinterpret_cast<void*>(close)},
};

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    return bridge::registerMethods(vm, "com/sal7one/tvtestproject/receiver/media/NativeAlacDecoder", methods);
}
