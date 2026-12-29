#include "serial_port.h"
#include <jni.h>
#include <limits>
#include <stdexcept>
#include <unordered_map>
#include <vector>

namespace {
constexpr size_t kStackBufferBytes = 1024;
std::mutex registry_mutex;
std::unordered_map<jlong, std::shared_ptr<artisan::SerialPort>> ports;
jlong next_handle = 1;

void report(JNIEnv* env, const std::exception& error) {
    if (!env->ExceptionCheck()) {
        jclass type = env->FindClass("java/io/IOException");
        if (type) env->ThrowNew(type, error.what());
    }
}

std::shared_ptr<artisan::SerialPort> lookup(jlong handle) {
    std::lock_guard<std::mutex> lock(registry_mutex);
    const auto entry = ports.find(handle);
    if (entry == ports.end()) throw std::runtime_error("Serial port is closed");
    return entry->second;
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_snapmaker_reloaded_serial_SerialPort_nativeOpen(JNIEnv* env, jclass, jstring path, jint baud) {
    const char* chars = env->GetStringUTFChars(path, nullptr);
    if (!chars) return 0;
    try {
        std::string device(chars);
        env->ReleaseStringUTFChars(path, chars);
        chars = nullptr;
        auto port = artisan::SerialPort::open(device, baud);
        std::lock_guard<std::mutex> lock(registry_mutex);
        if (next_handle == std::numeric_limits<jlong>::max()) throw std::runtime_error("Serial handle limit reached");
        const jlong handle = next_handle++;
        ports.emplace(handle, std::move(port));
        return handle;
    } catch (const std::exception& error) {
        if (chars) env->ReleaseStringUTFChars(path, chars);
        report(env, error);
        return 0;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_snapmaker_reloaded_serial_SerialPort_nativeRead(JNIEnv* env, jobject, jlong handle, jbyteArray buffer, jint timeout_ms) {
    try {
        const auto port = lookup(handle);
        const auto size = static_cast<size_t>(env->GetArrayLength(buffer));
        uint8_t stack[kStackBufferBytes];
        std::vector<uint8_t> heap;
        uint8_t* dst = stack;
        if (size > kStackBufferBytes) {
            heap.resize(size);
            dst = heap.data();
        }
        const int count = port->read(dst, size, timeout_ms);
        if (count > 0) env->SetByteArrayRegion(buffer, 0, count, reinterpret_cast<const jbyte*>(dst));
        return count;
    } catch (const std::exception& error) {
        report(env, error);
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_snapmaker_reloaded_serial_SerialPort_nativeWrite(JNIEnv* env, jobject, jlong handle, jbyteArray frame) {
    try {
        const auto port = lookup(handle);
        const auto size = static_cast<size_t>(env->GetArrayLength(frame));
        uint8_t stack[kStackBufferBytes];
        std::vector<uint8_t> heap;
        uint8_t* src = stack;
        if (size > kStackBufferBytes) {
            heap.resize(size);
            src = heap.data();
        }
        env->GetByteArrayRegion(frame, 0, static_cast<jsize>(size), reinterpret_cast<jbyte*>(src));
        if (!env->ExceptionCheck()) port->write(src, size);
    } catch (const std::exception& error) {
        report(env, error);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_snapmaker_reloaded_serial_SerialPort_nativeClose(JNIEnv*, jobject, jlong handle) {
    std::shared_ptr<artisan::SerialPort> port;
    {
        std::lock_guard<std::mutex> lock(registry_mutex);
        const auto entry = ports.find(handle);
        if (entry == ports.end()) return;
        port = entry->second;
        ports.erase(entry);
    }
    port->close();
}
