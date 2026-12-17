#include "video_preview.h"
#include "quality_monitor.h"
#include "audio_playback.h"

#include "diagnostic_log.h"
#include <android/native_window_jni.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cinttypes>
#include <memory>
#include <utility>

extern "C" {
#include <libavutil/frame.h>
#include <libswscale/swscale.h>
}

namespace {

using Clock = std::chrono::steady_clock;
constexpr char kTag[] = "VideoAnalyzerPreview";

struct Window {
    Window(ANativeWindow* native, int w, int h) : native(native), width(w), height(h) {}
    ~Window() { ANativeWindow_release(native); }

    ANativeWindow* const native;
    const int width;
    const int height;
    std::atomic<bool> revoked{false};
};

struct Stats {
    unsigned session = 0;
    int mediaStage = 0;
    int width = 0;
    int height = 0;
    int64_t decoded = 0;
    int64_t posted = 0;
    int64_t dropped = 0;
    std::string error;
    std::string decodeError;
};

std::mutex stateMutex;
std::shared_ptr<Window> target;
jlong targetOwner = 0;
Stats stats;

std::shared_ptr<Window> currentWindow() {
    std::lock_guard<std::mutex> lock(stateMutex);
    return target;
}

void freeFrame(AVFrame* frame) { av_frame_free(&frame); }

double milliseconds(Clock::duration time) {
    return std::chrono::duration<double, std::milli>(time).count();
}

int colorMatrix(AVColorSpace space, int height) {
    switch (space) {
        case AVCOL_SPC_BT709: return SWS_CS_ITU709;
        case AVCOL_SPC_BT2020_NCL:
        case AVCOL_SPC_BT2020_CL: return SWS_CS_BT2020;
        case AVCOL_SPC_SMPTE170M:
        case AVCOL_SPC_BT470BG: return SWS_CS_ITU601;
        case AVCOL_SPC_SMPTE240M: return SWS_CS_SMPTE240M;
        default: return height >= 720 ? SWS_CS_ITU709 : SWS_CS_ITU601;
    }
}

// Fit in the actual destination buffer. Window stride is in pixels, FFmpeg stride in bytes.
bool draw(SwsContext*& scaler, const AVFrame& frame, double pixelAspect,
          const ANativeWindow_Buffer& buffer) {
    if (!buffer.bits || buffer.format != WINDOW_FORMAT_RGBA_8888 || buffer.width < 1 ||
        buffer.height < 1 || buffer.stride < buffer.width) return false;
    const double ratio = frame.width * pixelAspect / frame.height;
    const int width = std::max(1, static_cast<int>(std::lround(
        std::min(static_cast<double>(buffer.width), buffer.height * ratio))));
    const int height = std::max(1, static_cast<int>(std::lround(
        std::min(static_cast<double>(buffer.height), buffer.width / ratio))));
    const int x = (buffer.width - width) / 2;
    const int y = (buffer.height - height) / 2;
    scaler = sws_getCachedContext(scaler, frame.width, frame.height,
        static_cast<AVPixelFormat>(frame.format), width, height, AV_PIX_FMT_RGBA,
        SWS_FAST_BILINEAR, nullptr, nullptr, nullptr);
    if (!scaler) return false;
    const int* matrix = sws_getCoefficients(colorMatrix(frame.colorspace, frame.height));
    if (sws_setColorspaceDetails(scaler, matrix, frame.color_range == AVCOL_RANGE_JPEG,
                                matrix, 1, 0, 1 << 16, 1 << 16) < 0) return false;

    auto* pixels = static_cast<uint32_t*>(buffer.bits);
    uint8_t* rows[4] = {reinterpret_cast<uint8_t*>(pixels + y * buffer.stride + x)};
    int strides[4] = {buffer.stride * 4};
    if (sws_scale(scaler, frame.data, frame.linesize, 0, frame.height, rows, strides) != height) {
        return false;
    }
    constexpr uint32_t black = 0xff000000;
    for (int row = 0; row < buffer.height; ++row) {
        uint32_t* line = pixels + row * buffer.stride;
        if (row < y || row >= y + height) {
            std::fill_n(line, buffer.width, black);
        } else {
            std::fill_n(line, x, black);
            std::fill_n(line + x + width, buffer.width - x - width, black);
        }
    }
    return true;
}

}  // namespace

void resetVideoPreview() {
    std::lock_guard<std::mutex> lock(stateMutex);
    stats = {};
}

void mediaInputStarted(unsigned session) {
    std::lock_guard<std::mutex> lock(stateMutex);
    if (stats.session == session && stats.mediaStage == 0) stats.mediaStage = 1;
}

VideoPreview::VideoPreview(unsigned session, std::shared_ptr<AudioClock> audioClock)
    : session_(session), audioClock_(std::move(audioClock)) {
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        stats = {};
        stats.session = session_;
    }
    worker_ = std::thread(&VideoPreview::render, this);
}

VideoPreview::~VideoPreview() {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        stopping_ = true;
        for (auto& item : pending_) av_frame_free(&item.frame);
        pending_.clear();
    }
    ready_.notify_one();
    worker_.join();
}

void VideoPreview::submit(const AVFrame& frame, double mediaTime, double pixelAspect) {
    const bool visible = static_cast<bool>(currentWindow());
    AVFrame* copy = visible ? av_frame_clone(&frame) : nullptr;
    if (visible && !copy) fail("Could not reference a decoded frame");
    bool replaced = false;
    if (copy) {
        std::lock_guard<std::mutex> lock(mutex_);
        // Retain a bounded window for MPEG-TS audio packet bursts and the AudioTrack buffer.
        const auto frameBytes = static_cast<std::size_t>(frame.width) * frame.height * 3 / 2;
        const std::size_t limit = audioClock_ ?
            std::clamp<std::size_t>((96 * 1024 * 1024) / frameBytes, 2, 42) : 1;
        replaced = pending_.size() >= limit;
        if (replaced) {
            av_frame_free(&pending_.front().frame);
            pending_.pop_front();
        }
        pending_.push_back({copy, mediaTime, pixelAspect, Clock::now()});
    }
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        stats.width = frame.width;
        stats.height = frame.height;
        ++stats.decoded;
        if (replaced) ++stats.dropped;
    }
    if (copy) ready_.notify_one();
}

void VideoPreview::fail(const std::string& error) {
    std::lock_guard<std::mutex> lock(stateMutex);
    if (stats.error == error) return;
    stats.error = error;
    __android_log_print(ANDROID_LOG_ERROR, kTag, "session=%u %s", session_, error.c_str());
}

void VideoPreview::failDecode(std::string error) {
    std::lock_guard<std::mutex> lock(stateMutex);
    stats.decodeError = std::move(error);
}

void VideoPreview::setMediaStage(int stage) {
    std::lock_guard<std::mutex> lock(stateMutex);
    if (stats.session == session_) stats.mediaStage = stage;
}

void VideoPreview::render() {
    SwsContext* scaler = nullptr;
    std::weak_ptr<Window> configured;
    auto lastReport = Clock::now();
    Clock::time_point lastPost, mediaOrigin;
    int64_t lastDecoded = 0, lastPosted = 0;
    double maxAge = 0, maxGap = 0, mediaStart = 0, previousMedia = 0;
    double maxSkew = 0;
    unsigned syncSamples = 0;
    bool firstPosted = true;
    auto lastWait = lastReport;
    while (true) {
        PendingFrame item{};
        std::size_t discarded = 0;
        bool late = false;
        {
            std::unique_lock<std::mutex> lock(mutex_);
            ready_.wait(lock, [&] { return !pending_.empty() || stopping_; });
            if (stopping_) break;
            const double audio = audioClock_ ? audioClock_->time() : NAN;
            const double delta = pending_.front().mediaTime - audio;
            if (std::isfinite(delta)) {
                if (delta > 0.008) {
                    const auto now = Clock::now();
                    if (delta > 0.30 && now - lastWait >= std::chrono::seconds(1)) {
                        VA_LOG_INFO(kTag,
                            "session=%u waiting_on_audio_ms=%.1f queued_video=%zu",
                            session_, delta * 1000, pending_.size());
                        lastWait = now;
                    }
                    ready_.wait_for(lock, std::chrono::milliseconds(5), [&] { return stopping_; });
                    continue;
                }
                late = delta < -0.080;
            } else {
                while (pending_.size() > 1) {
                    av_frame_free(&pending_.front().frame);
                    pending_.pop_front();
                    ++discarded;
                }
            }
            item = pending_.front();
            pending_.pop_front();
        }
        if (discarded || late) {
            std::lock_guard<std::mutex> lock(stateMutex);
            stats.dropped += discarded + late;
        }
        AVFrame* frame = item.frame;
        std::unique_ptr<AVFrame, decltype(&freeFrame)> owned(frame, freeFrame);
        if (late) continue;
        const double mediaTime = item.mediaTime;
        auto window = currentWindow();
        if (!window || window->revoked.load()) continue;
        if (configured.lock() != window) {
            if (ANativeWindow_setBuffersGeometry(window->native, window->width, window->height,
                                                WINDOW_FORMAT_RGBA_8888) < 0) {
                if (!window->revoked.load()) fail("Could not configure the Surface buffer");
                continue;
            }
            configured = window;
            lastPost = {};
            mediaOrigin = {};
            VA_LOG_INFO(kTag, "session=%u surface=%dx%d", session_,
                                window->width, window->height);
        }

        ANativeWindow_Buffer buffer{};
        if (window->revoked.load()) continue;
        if (ANativeWindow_lock(window->native, &buffer, nullptr) < 0) {
            if (!window->revoked.load()) fail("Could not lock the Surface buffer");
            continue;
        }
        // A buffer already locked during Surface destruction must still be unlocked.
        const bool drawn = !window->revoked.load() && draw(scaler, *frame, item.pixelAspect, buffer);
        const int post = ANativeWindow_unlockAndPost(window->native);
        if (window->revoked.load()) continue;
        if (!drawn || post < 0) {
            fail(drawn ? "Could not post the Surface buffer" : "Could not convert the video frame");
            continue;
        }

        const auto now = Clock::now();
        maxAge = std::max(maxAge, milliseconds(now - item.queuedAt));
        const double frameGap = lastPost != Clock::time_point{} ? milliseconds(now - lastPost) : 0;
        maxGap = std::max(maxGap, frameGap);
        quality::posted(session_, frameGap);
        if (firstPosted) {
            firstPosted = false;
            quality::event("media_first_frame_posted", session_);
        }
        lastPost = now;
        if (std::isfinite(mediaTime) && (mediaOrigin == Clock::time_point{} ||
            mediaTime < previousMedia || mediaTime - previousMedia > 2.0)) {
            mediaOrigin = now;
            mediaStart = mediaTime;
        }
        previousMedia = mediaTime;
        const double drift = std::isfinite(mediaTime) ?
            milliseconds(now - mediaOrigin) - (mediaTime - mediaStart) * 1000.0 : NAN;
        const double audio = audioClock_ ? audioClock_->time() : NAN;
        const double skew = (mediaTime - audio) * 1000.0;
        if (std::isfinite(skew)) {
            maxSkew = std::max(maxSkew, std::abs(skew));
            ++syncSamples;
        }

        Stats snapshot;
        {
            std::lock_guard<std::mutex> lock(stateMutex);
            ++stats.posted;
            stats.error.clear();
            snapshot = stats;
        }
        const double seconds = std::chrono::duration<double>(now - lastReport).count();
        if (snapshot.posted == 1 || seconds >= 1.0) {
            VA_LOG_INFO(kTag,
                "session=%u decoded=%" PRId64 " posted=%" PRId64 " dropped=%" PRId64
                " size=%dx%d decode_fps=%.2f render_fps=%.2f max_frame_age_ms=%.1f"
                " max_post_gap_ms=%.1f pts_drift_ms=%.1f av_skew_ms=%.1f max_abs_av_ms=%.1f av_samples=%u",
                session_, snapshot.decoded, snapshot.posted, snapshot.dropped, frame->width,
                frame->height, (snapshot.decoded - lastDecoded) / seconds,
                (snapshot.posted - lastPosted) / seconds, maxAge, maxGap, drift, skew, maxSkew, syncSamples);
            lastDecoded = snapshot.decoded;
            lastPosted = snapshot.posted;
            lastReport = now;
            maxAge = maxGap = 0;
            maxSkew = 0;
            syncSamples = 0;
        }
    }
    sws_freeContext(scaler);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_videoanalyzer_NativePreview_setSurface(JNIEnv* env, jobject, jlong owner,
                                                        jobject surface, jint width, jint height) {
    std::shared_ptr<Window> replacement;
    if (surface && width > 0 && height > 0) {
        if (auto* native = ANativeWindow_fromSurface(env, surface)) {
            replacement = std::make_shared<Window>(native, width, height);
        }
    }
    std::shared_ptr<Window> previous;
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        if (!surface && targetOwner != owner) return;
        if (!surface && !target) return;
        if (target && replacement && target->native == replacement->native &&
            target->width == width && target->height == height && targetOwner == owner) return;
        previous = std::exchange(target, std::move(replacement));
        targetOwner = owner;
        if (previous) previous->revoked.store(true);
    }
    quality::event(!surface ? "surface_destroyed" : previous ? "surface_changed" : "surface_created", width);
    VA_LOG_INFO(kTag, "surface_%s size=%dx%d",
                        surface ? "attached" : "detached", width, height);
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_example_videoanalyzer_NativePreview_snapshot(JNIEnv* env, jobject) {
    Stats current;
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        current = stats;
    }
    jclass type = env->FindClass("com/example/videoanalyzer/PreviewStats");
    if (!type) return nullptr;
    jmethodID constructor = env->GetMethodID(type, "<init>", "(IIIIJJJLjava/lang/String;)V");
    if (!constructor) return nullptr;
    jstring error = env->NewStringUTF((current.decodeError.empty() ? current.error : current.decodeError).c_str());
    if (!error) return nullptr;
    return env->NewObject(type, constructor, static_cast<jint>(current.session), current.mediaStage, current.width,
                          current.height, static_cast<jlong>(current.decoded),
                          static_cast<jlong>(current.posted), static_cast<jlong>(current.dropped),
                          error);
}
