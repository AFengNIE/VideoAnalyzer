#include "relay_bridge.h"
#include "relay_engine.h"

#include <jni.h>
#include <atomic>
#include <cmath>
#include <optional>
#include <string>
#include <vector>

namespace {
videoanalyzer::RelayEngine relay;
std::atomic<bool> relayMode{false}, previewEnabled{false}, audioEnabled{true};

std::string javaString(JNIEnv* env, jstring input) {
    if (!input) return {};
    const char* raw = env->GetStringUTFChars(input, nullptr);
    if (!raw) return {};
    std::string result(raw);
    env->ReleaseStringUTFChars(input, raw);
    return result;
}

jobjectArray strings(JNIEnv* env, const std::vector<std::string>& values) {
    const auto type = env->FindClass("java/lang/String");
    if (!type) return nullptr;
    const auto result = env->NewObjectArray(values.size(), type, nullptr);
    if (!result) return nullptr;
    for (std::size_t i = 0; i < values.size(); ++i) {
        const auto value = env->NewStringUTF(values[i].c_str());
        if (!value) return nullptr;
        env->SetObjectArrayElement(result, i, value);
        env->DeleteLocalRef(value);
    }
    return result;
}

template <typename T>
std::string metric(const std::optional<T>& value) {
    return value && std::isfinite(static_cast<double>(*value)) && *value >= 0
        ? std::to_string(*value) : "N/A";
}
}

bool videoanalyzer::relayActive() { return relayMode.load(); }
bool videoanalyzer::relayPreviewAllowed() { return !relayMode.load() || previewEnabled.load(); }
bool videoanalyzer::relayAudioAllowed() { return !relayMode.load() || audioEnabled.load(); }
void videoanalyzer::relayPublish(const char* data, std::size_t size) { relay.publish(data, size); }

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_videoanalyzer_NativeRelay_start(JNIEnv* env, jobject, jstring address, jint port, jlong network,
                                                jstring capture, jstring peer) {
    const auto ipv4 = javaString(env, address);
    const auto error = relay.start(ipv4.c_str(), port, static_cast<uint64_t>(network),
                                   javaString(env, capture), javaString(env, peer));
    if (!error.empty()) return env->NewStringUTF(error.c_str());
    relayMode.store(true);
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_videoanalyzer_NativeRelay_stop(JNIEnv*, jobject) {
    relay.stop();
    relayMode.store(false);
    previewEnabled.store(false);
    audioEnabled.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_videoanalyzer_NativeRelay_setPreview(JNIEnv*, jobject, jboolean enabled) {
    previewEnabled.store(enabled == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_videoanalyzer_NativeRelay_setAudioEnabled(JNIEnv*, jobject, jboolean enabled) {
    audioEnabled.store(enabled == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_videoanalyzer_NativeRelay_disconnect(JNIEnv*, jobject, jlong id) {
    relay.disconnect(id);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_example_videoanalyzer_NativeRelay_snapshot(JNIEnv* env, jobject) {
    const auto s = relay.snapshot();
    std::vector<std::string> rows;
    rows.push_back(std::to_string(s.running) + "|" + std::to_string(s.elapsedMs) + "|" +
        std::to_string(previewEnabled.load()) + "|" + std::to_string(s.sentBytes) + "|" +
        std::to_string(s.queuedBytes) + "|" + std::to_string(s.acceptedClients) + "|" +
        std::to_string(s.droppedClients));
    for (const auto& c : s.clients) {
        rows.push_back(std::to_string(c.id) + "|" + c.ip + "|" + std::to_string(c.connectedMs) + "|" +
            std::to_string(c.sentBytes) + "|" + std::to_string(c.queuedBytes) + "|" + metric(c.rttMs) +
            "|" + metric(c.sendLoss) + "|" + metric(c.sendRetrans) + "|" + metric(c.sendDrop));
    }
    return strings(env, rows);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_example_videoanalyzer_NativeRelay_events(JNIEnv* env, jobject, jlong after) {
    std::vector<std::string> rows;
    for (const auto& event : relay.events(after)) {
        rows.push_back(std::to_string(event.sequence) + "|" + std::to_string(event.elapsedMs) + "|" +
            std::to_string(event.wallMs) + "|" + event.kind + "|" + event.detail);
    }
    return strings(env, rows);
}
