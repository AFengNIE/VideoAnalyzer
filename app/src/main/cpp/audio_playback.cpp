#include "audio_playback.h"
#include "quality_monitor.h"

#include "diagnostic_log.h"
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <string>
#include <thread>
#include <utility>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libswresample/swresample.h>
}

namespace {

constexpr char kTag[] = "VideoAnalyzerAudio";
constexpr int kRate = 48000;
constexpr int kFrameBytes = 4;
constexpr int kMaxChunkFrames = 8192;
constexpr int kMaxQueuedFrames = kRate / 2;
constexpr int kPrerollFrames = kRate / 20;

JavaVM* vm;
jclass trackClass;
jmethodID ctor, writePcm, startTrack, flushTrack, closeTrack, headFrames, trackVolume, underruns;
std::atomic<int> requestedVolume{100};
std::mutex statusMutex;
std::string status = "waiting";

void setStatus(const std::string& value) {
    std::lock_guard<std::mutex> lock(statusMutex);
    status = value;
}

struct Pcm {
    std::vector<uint8_t> data;
    double pts = NAN;
    int frames() const { return static_cast<int>(data.size()) / kFrameBytes; }
};

}  // namespace

struct SessionAudio::State {
    State(unsigned id, std::shared_ptr<AudioClock> clock) : id(id), clock(std::move(clock)) {}
    ~State() {
        {
            std::lock_guard<std::mutex> lock(mutex);
            stopping = true;
        }
        ready.notify_one();
        if (worker.joinable()) worker.join();
        avcodec_free_context(&decoder);
        av_frame_free(&frame);
        swr_free(&resampler);
        av_channel_layout_uninit(&inputLayout);
    }

    const unsigned id;
    const std::shared_ptr<AudioClock> clock;
    std::string codecName;
    AVCodecContext* decoder = nullptr;
    AVFrame* frame = nullptr;
    AVRational timeBase{};
    SwrContext* resampler = nullptr;
    AVChannelLayout inputLayout{};
    int inputRate = 0;
    int inputFormat = -1;

    std::mutex mutex;
    std::condition_variable ready;
    std::deque<Pcm> queue;
    int queuedFrames = 0;
    unsigned generation = 0;
    unsigned queueResets = 0;
    bool stopping = false;
    bool outputFailed = false;
    std::atomic<int> peakPcm{0};
    std::thread worker;

    void fail(const char* reason) {
        setStatus("error:" + std::string(reason));
        quality::audioState(id, "error");
        __android_log_print(ANDROID_LOG_ERROR, kTag, "session=%u %s", id, reason);
    }

    void enqueue(Pcm&& pcm) {
        {
            std::lock_guard<std::mutex> lock(mutex);
            if (outputFailed) return;
            if (queuedFrames + pcm.frames() > kMaxQueuedFrames) {
                queue.clear();
                queuedFrames = 0;
                ++generation;
                ++queueResets;
            }
            queuedFrames += pcm.frames();
            queue.push_back(std::move(pcm));
        }
        ready.notify_one();
    }

    int prepareResampler(const AVFrame& source) {
        if (resampler && source.sample_rate == inputRate && source.format == inputFormat &&
            av_channel_layout_compare(&source.ch_layout, &inputLayout) == 0) return 0;
        if (source.ch_layout.nb_channels <= 0 || source.sample_rate <= 0) return AVERROR_INVALIDDATA;
        swr_free(&resampler);
        av_channel_layout_uninit(&inputLayout);
        int rc = av_channel_layout_copy(&inputLayout, &source.ch_layout);
        if (rc < 0) return rc;
        if (inputLayout.order == AV_CHANNEL_ORDER_UNSPEC) {
            const int channels = inputLayout.nb_channels;
            av_channel_layout_uninit(&inputLayout);
            av_channel_layout_default(&inputLayout, channels);
        }
        const AVChannelLayout stereo = AV_CHANNEL_LAYOUT_STEREO;
        rc = swr_alloc_set_opts2(&resampler, &stereo, AV_SAMPLE_FMT_S16, kRate,
            &inputLayout, static_cast<AVSampleFormat>(source.format), source.sample_rate, 0, nullptr);
        if (rc < 0) return rc;
        rc = swr_init(resampler);
        if (rc < 0) {
            swr_free(&resampler);
            return rc;
        }
        inputRate = source.sample_rate;
        inputFormat = source.format;
        quality::audio(id, codecName.c_str(), inputRate, inputLayout.nb_channels);
        VA_LOG_INFO(kTag,
            "session=%u resample=%d Hz/%d ch -> 48000 Hz/stereo/s16", id, inputRate,
            inputLayout.nb_channels);
        return 0;
    }

    int convert(const AVFrame& source) {
        const int configured = prepareResampler(source);
        if (configured < 0) return configured;
        const int capacity = swr_get_out_samples(resampler, source.nb_samples);
        if (capacity < 0 || capacity > kMaxChunkFrames) return AVERROR_INVALIDDATA;
        const double delay = swr_get_delay(resampler, inputRate) / static_cast<double>(inputRate);
        Pcm pcm;
        pcm.data.resize(capacity * kFrameBytes);
        uint8_t* out[] = {pcm.data.data()};
        const int samples = swr_convert(resampler, out, capacity,
            const_cast<const uint8_t**>(source.extended_data), source.nb_samples);
        if (samples < 0) return samples;
        if (samples == 0) return 0;
        pcm.data.resize(samples * kFrameBytes);
        int peak = 0;
        for (std::size_t offset = 0; offset < pcm.data.size(); offset += sizeof(int16_t)) {
            int16_t sample;
            std::memcpy(&sample, pcm.data.data() + offset, sizeof(sample));
            peak = std::max(peak, std::abs(static_cast<int>(sample)));
        }
        int previous = peakPcm.load();
        while (previous < peak && !peakPcm.compare_exchange_weak(previous, peak)) {}
        if (source.best_effort_timestamp != AV_NOPTS_VALUE) {
            pcm.pts = source.best_effort_timestamp * av_q2d(timeBase) - delay;
        }
        enqueue(std::move(pcm));
        return 0;
    }

    void run();
};

void SessionAudio::State::run() {
    JNIEnv* env = nullptr;
    if (!vm || vm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
        fail("could not start AudioTrack thread");
        return;
    }
    jobject track = env->NewObject(trackClass, ctor);
    const bool trackError = env->ExceptionCheck();
    if (trackError) env->ExceptionClear();
    jbyteArray bytes = track ? env->NewByteArray(kMaxChunkFrames * kFrameBytes) : nullptr;
    bool failed = trackError || !track || !bytes || env->ExceptionCheck();
    if (env->ExceptionCheck()) env->ExceptionClear();

    Pcm current;
    int offset = 0;
    int volume = -1;
    unsigned epoch = 0;
    unsigned resets = 0;
    bool started = false;
    bool reportedPlaying = false;
    uint64_t written = 0, played = 0, totalWritten = 0, totalPlayed = 0;
    double anchor = NAN;
    auto reportAt = AudioClock::Clock::now() + std::chrono::seconds(1);
    while (!failed) {
        bool reset = false;
        bool next = false;
        int buffered = 0;
        {
            std::unique_lock<std::mutex> lock(mutex);
            if (offset == current.frames() && queue.empty() && !stopping) {
                ready.wait_for(lock, std::chrono::milliseconds(5));
            }
            if (stopping) break;
            if (generation != epoch) {
                epoch = generation;
                offset = current.frames();
                reset = true;
            }
            resets = queueResets;
            if (offset == current.frames() && !queue.empty()) {
                current = std::move(queue.front());
                queue.pop_front();
                queuedFrames -= current.frames();
                offset = 0;
                next = true;
            }
            buffered = queuedFrames;
        }
        // A sender timestamp jump or a saturated queue starts a fresh playback epoch.
        if (next && std::isfinite(current.pts) && std::isfinite(anchor) &&
            std::abs(current.pts - (anchor + written / static_cast<double>(kRate))) > 0.10) reset = true;
        if (reset) {
            env->CallVoidMethod(track, flushTrack);
            started = false;
            anchor = NAN;
            written = played = 0;
            clock->reset();
        }
        const int wantedVolume = requestedVolume.load();
        if (wantedVolume != volume && !env->ExceptionCheck()) {
            env->CallVoidMethod(track, trackVolume, wantedVolume / 100.0f);
            volume = wantedVolume;
        }
        if (next && !env->ExceptionCheck()) {
            if (!std::isfinite(anchor) && std::isfinite(current.pts)) {
                anchor = current.pts - written / static_cast<double>(kRate);
            }
            env->SetByteArrayRegion(bytes, 0, current.data.size(),
                                   reinterpret_cast<const jbyte*>(current.data.data()));
        }
        int output = 0;
        if (offset < current.frames() && !env->ExceptionCheck()) {
            output = env->CallIntMethod(track, writePcm, bytes, offset * kFrameBytes,
                                       (current.frames() - offset) * kFrameBytes);
            if (output > 0 && output % kFrameBytes == 0) {
                offset += output / kFrameBytes;
                written += output / kFrameBytes;
                totalWritten += output / kFrameBytes;
            } else if (output != 0) {
                failed = true;
            }
        }
        if (!started && written >= kPrerollFrames && !env->ExceptionCheck()) {
            env->CallVoidMethod(track, startTrack);
            started = true;
        }
        if (started && !env->ExceptionCheck()) {
            const auto low = static_cast<uint32_t>(env->CallIntMethod(track, headFrames));
            const auto step = static_cast<uint32_t>(low - static_cast<uint32_t>(played));
            const uint64_t movement = std::min<uint64_t>(step, written - played);
            played += movement;
            totalPlayed += movement;
            if (std::isfinite(anchor)) {
                clock->publish(anchor + played / static_cast<double>(kRate),
                               anchor + written / static_cast<double>(kRate), movement != 0);
            }
            if (movement && !reportedPlaying) {
                reportedPlaying = true;
                setStatus("playing:" + codecName);
                quality::audioState(id, "playing", env->CallIntMethod(track, underruns));
                VA_LOG_INFO(kTag,
                    "session=%u AudioTrack playing codec=%s rate=48000 channels=2 pcm=s16", id, codecName.c_str());
            }
        }
        const auto now = AudioClock::Clock::now();
        if (now >= reportAt && !env->ExceptionCheck()) {
            const auto underrunCount = env->CallIntMethod(track, underruns);
            quality::audioState(id, reportedPlaying ? "playing" : "buffering", underrunCount);
            VA_LOG_INFO(kTag,
                "session=%u pcm_written=%llu pcm_played=%llu underruns=%d queue_ms=%d resets=%u audio_pts=%.3f peak_pcm=%d",
                id, static_cast<unsigned long long>(totalWritten), static_cast<unsigned long long>(totalPlayed),
                underrunCount, buffered * 1000 / kRate, resets, clock->time(), peakPcm.exchange(0));
            reportAt = now + std::chrono::seconds(1);
        }
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            failed = true;
        }
        if (output == 0 && offset < current.frames()) std::this_thread::sleep_for(std::chrono::milliseconds(4));
    }
    clock->reset();
    if (track) env->CallVoidMethod(track, closeTrack);
    if (env->ExceptionCheck()) env->ExceptionClear();
    vm->DetachCurrentThread();
    if (failed) {
        std::lock_guard<std::mutex> lock(mutex);
        outputFailed = true;
        queue.clear();
        queuedFrames = 0;
        fail("AudioTrack initialization or write failed");
    } else {
        setStatus("waiting");
        quality::audioState(id, "stopped");
    }
    VA_LOG_INFO(kTag, "session=%u AudioTrack released", id);
}

SessionAudio::SessionAudio(unsigned id, std::shared_ptr<AudioClock> clock, AVStream* stream) {
    if (!stream) {
        setStatus("absent");
        quality::audioState(id, "absent");
        VA_LOG_INFO(kTag, "session=%u no audio track detected", id);
        return;
    }
    const auto* parameters = stream->codecpar;
    const char* codec = avcodec_get_name(parameters->codec_id);
    const auto* decoder = avcodec_find_decoder(parameters->codec_id);
    quality::audio(id, codec, parameters->sample_rate, parameters->ch_layout.nb_channels);
    VA_LOG_INFO(kTag,
        "session=%u input_audio_codec=%s rate=%d channels=%d index=%d", id, codec,
        parameters->sample_rate, parameters->ch_layout.nb_channels, stream->index);
    if (!decoder) {
        setStatus("unsupported:" + std::string(codec));
        quality::audioState(id, "unsupported");
        return;
    }
    state_ = std::make_unique<State>(id, std::move(clock));
    state_->codecName = codec;
    state_->timeBase = stream->time_base;
    state_->frame = av_frame_alloc();
    state_->decoder = avcodec_alloc_context3(decoder);
    if (!state_->frame || !state_->decoder ||
        avcodec_parameters_to_context(state_->decoder, parameters) < 0 ||
        avcodec_open2(state_->decoder, decoder, nullptr) < 0) {
        state_->fail("could not open the audio decoder");
        state_.reset();
        return;
    }
    state_->decoder->pkt_timebase = stream->time_base;
    setStatus("buffering:" + state_->codecName);
    quality::audioState(id, "buffering");
    state_->worker = std::thread(&State::run, state_.get());
}

SessionAudio::~SessionAudio() = default;

void SessionAudio::decode(const AVPacket& packet) {
    if (!state_) return;
    auto& s = *state_;
    int result = avcodec_send_packet(s.decoder, &packet);
    if (result < 0) {
        if (result != AVERROR_INVALIDDATA) s.fail("audio packet could not be decoded");
        return;
    }
    while ((result = avcodec_receive_frame(s.decoder, s.frame)) == 0) {
        if (s.convert(*s.frame) < 0) s.fail("audio PCM conversion failed");
        av_frame_unref(s.frame);
    }
    if (result != AVERROR(EAGAIN) && result != AVERROR_EOF && result != AVERROR_INVALIDDATA) {
        s.fail("audio decoder did not return a frame");
    }
}

void resetAudioStatus() { setStatus("waiting"); }

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* javaVm, void*) {
    JNIEnv* env = nullptr;
    if (javaVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass type = env->FindClass("com/example/videoanalyzer/PcmAudioTrack");
    if (!type) return JNI_ERR;
    trackClass = static_cast<jclass>(env->NewGlobalRef(type));
    if (!trackClass) return JNI_ERR;
    ctor = env->GetMethodID(trackClass, "<init>", "()V");
    writePcm = env->GetMethodID(trackClass, "writePcm", "([BII)I");
    startTrack = env->GetMethodID(trackClass, "start", "()V");
    flushTrack = env->GetMethodID(trackClass, "flush", "()V");
    closeTrack = env->GetMethodID(trackClass, "close", "()V");
    headFrames = env->GetMethodID(trackClass, "head", "()I");
    trackVolume = env->GetMethodID(trackClass, "volume", "(F)V");
    underruns = env->GetMethodID(trackClass, "underruns", "()I");
    if (env->ExceptionCheck()) return JNI_ERR;
    vm = javaVm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_videoanalyzer_NativeAudio_setVolume(JNIEnv*, jobject, jint volume) {
    requestedVolume.store(std::clamp(static_cast<int>(volume), 0, 100));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_videoanalyzer_NativeAudio_status(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lock(statusMutex);
    return env->NewStringUTF(status.c_str());
}
