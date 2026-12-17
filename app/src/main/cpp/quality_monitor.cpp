#include "quality_monitor.h"

#include <jni.h>
#include <time.h>
#include <algorithm>
#include <array>
#include <cstdint>
#include <mutex>
#include <string>
#include <string_view>
#include <vector>

namespace {
struct Media {
    unsigned connection = 0;
    std::string format, video, audio, audioState;
    int width = 0, height = 0, rate = 0, channels = 0, underruns = -1;
    double sourceFps = 0;
    int64_t decoded = 0, posted = 0, errors = 0, gaps = 0, stalls = 0;
    double gapSum = 0, gapMax = 0;
};
struct Event { int64_t sequence = 0, elapsedMs = 0, wallMs = 0; const char* name = ""; int detail = 0; };
std::mutex lock;
Media media;
std::array<Event, 512> events;
int64_t sequence = 0;

void addEvent(const char* name, int detail) {
    timespec elapsed{}, wall{};
    clock_gettime(CLOCK_BOOTTIME, &elapsed);
    clock_gettime(CLOCK_REALTIME, &wall);
    const auto id = ++sequence;
    events[(id - 1) % events.size()] = {id, elapsed.tv_sec * 1000LL + elapsed.tv_nsec / 1000000,
        wall.tv_sec * 1000LL + wall.tv_nsec / 1000000, name, detail};
}

template <typename Values> jobjectArray strings(JNIEnv* env, const Values& values) {
    auto type = env->FindClass("java/lang/String");
    if (!type) return nullptr;
    auto array = env->NewObjectArray(values.size(), type, nullptr);
    if (!array) return nullptr;
    for (std::size_t i = 0; i < values.size(); ++i) {
        auto str = env->NewStringUTF(values[i].c_str());
        if (!str) return nullptr;
        env->SetObjectArrayElement(array, i, str);
        env->DeleteLocalRef(str);
    }
    return array;
}
}

void quality::event(const char* name, int detail) {
    std::lock_guard<std::mutex> guard(lock);
    addEvent(name, detail);
}
void quality::begin(unsigned connection) {
    std::lock_guard<std::mutex> guard(lock);
    media = {};
    media.connection = connection;
}
void quality::format(unsigned connection, const char* name) {
    std::lock_guard<std::mutex> guard(lock);
    if (media.connection == connection) media.format = name;
}
void quality::video(unsigned connection, const char* codec, int width, int height, double sourceFps) {
    std::lock_guard<std::mutex> guard(lock);
    if (media.connection != connection) return;
    media.video = codec;
    media.width = width;
    media.height = height;
    media.sourceFps = sourceFps;
}
void quality::audio(unsigned connection, const char* codec, int rate, int channels) {
    std::lock_guard<std::mutex> guard(lock);
    if (media.connection != connection) return;
    media.audio = codec;
    media.rate = rate;
    media.channels = channels;
}
void quality::audioState(unsigned connection, const char* state, int underruns) {
    std::lock_guard<std::mutex> guard(lock);
    if (media.connection != connection) return;
    if (media.audioState != state) {
        if (media.audioState == "playing") addEvent("audio_stopped", connection);
        if (std::string_view(state) == "playing") addEvent("audio_started", connection);
        media.audioState = state;
    }
    if (underruns >= 0) media.underruns = underruns;
}
void quality::decoded(unsigned connection, int width, int height) {
    std::lock_guard<std::mutex> guard(lock);
    if (media.connection != connection) return;
    ++media.decoded;
    media.width = width;
    media.height = height;
}
void quality::decodeError(unsigned connection, int code) {
    std::lock_guard<std::mutex> guard(lock);
    if (media.connection != connection) return;
    ++media.errors;
    addEvent("decode_error", code);
}
void quality::posted(unsigned connection, double gapMs) {
    std::lock_guard<std::mutex> guard(lock);
    if (media.connection != connection) return;
    ++media.posted;
    if (gapMs <= 0) return;
    ++media.gaps;
    media.gapSum += gapMs;
    media.gapMax = std::max(media.gapMax, gapMs);
    if (gapMs >= 100) ++media.stalls;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_example_videoanalyzer_NativeQuality_media(JNIEnv* env, jobject) {
    Media copy;
    {
        std::lock_guard<std::mutex> guard(lock);
        copy = media;
        media.gaps = media.stalls = 0;
        media.gapSum = media.gapMax = 0;
    }
    const std::array<std::string, 17> fields = {
        std::to_string(copy.connection), copy.format, copy.video, std::to_string(copy.width),
        std::to_string(copy.height), std::to_string(copy.sourceFps), copy.audio,
        std::to_string(copy.rate), std::to_string(copy.channels), copy.audioState,
        std::to_string(copy.underruns), std::to_string(copy.decoded), std::to_string(copy.errors),
        std::to_string(copy.posted), copy.gaps ? std::to_string(copy.gapSum / copy.gaps) : "",
        copy.gaps ? std::to_string(copy.gapMax) : "", std::to_string(copy.stalls)};
    return strings(env, fields);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_example_videoanalyzer_NativeQuality_events(JNIEnv* env, jobject, jlong after) {
    std::array<Event, 513> copy;
    std::size_t count = 0;
    {
        std::lock_guard<std::mutex> guard(lock);
        auto first = std::max<int64_t>(1, sequence - static_cast<int64_t>(events.size()) + 1);
        if (after + 1 < first) {
            const auto& oldest = events[(first - 1) % events.size()];
            copy[count++] = {first - 1, oldest.elapsedMs, oldest.wallMs, "event_overflow",
                static_cast<int>(first - after - 1)};
        }
        for (auto id = std::max<int64_t>(first, after + 1); id <= sequence; ++id)
            copy[count++] = events[(id - 1) % events.size()];
    }
    std::vector<std::string> fields;
    fields.reserve(count);
    for (std::size_t i = 0; i < count; ++i) {
        const auto& item = copy[i];
        fields.push_back(std::to_string(item.sequence) + "|" + std::to_string(item.elapsedMs) + "|" +
                         std::to_string(item.wallMs) + "|" + item.name + "|" + std::to_string(item.detail));
    }
    return strings(env, fields);
}
