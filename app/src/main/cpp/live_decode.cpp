#include "live_decode.h"
#include "relay_bridge.h"
#include "video_preview.h"
#include "quality_monitor.h"
#ifdef VIDEOANALYZER_AUDIO
#include "audio_playback.h"
#endif

#include "diagnostic_log.h"
#include <algorithm>
#include <chrono>
#include <cinttypes>
#include <cmath>
#include <cstring>
#include <memory>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/mem.h>
#include <libavutil/pixdesc.h>
}

namespace {

constexpr char kTag[] = "VideoAnalyzerDecode";
constexpr std::size_t kQueueBytes = 4 * 1024 * 1024;
constexpr int kAvioBytes = 32 * 1024;
using Clock = std::chrono::steady_clock;
constexpr auto kStartupTimeout = std::chrono::seconds(12);

struct Pipeline {
    AVFormatContext* format = avformat_alloc_context();
    AVIOContext* io = nullptr;
    AVCodecContext* decoder = nullptr;
    AVPacket* packet = av_packet_alloc();
    AVFrame* frame = av_frame_alloc();

    ~Pipeline() {
        av_frame_free(&frame);
        av_packet_free(&packet);
        avcodec_free_context(&decoder);
        avformat_close_input(&format);
        if (io) {
            av_freep(&io->buffer);
            avio_context_free(&io);
        }
    }
};

bool isSoftware(AVPixelFormat format) {
    const auto* descriptor = av_pix_fmt_desc_get(format);
    return descriptor && !(descriptor->flags & AV_PIX_FMT_FLAG_HWACCEL);
}

AVPixelFormat selectSoftware(AVCodecContext*, const AVPixelFormat* formats) {
    for (; *formats != AV_PIX_FMT_NONE; ++formats) {
        if (isSoftware(*formats)) return *formats;
    }
    return AV_PIX_FMT_NONE;
}

}  // namespace

LiveDecodeSession::LiveDecodeSession(unsigned int id, const char* peer, std::string capture)
    : id_(id), peer_(peer), buffer_(kQueueBytes), capturePath_(std::move(capture)), worker_([this] {
        capture_.open(capturePath_);
        run();
        capture_.close();
        completed_.store(true);
    }) {}

LiveDecodeSession::~LiveDecodeSession() {
    requestStop();
    if (worker_.joinable()) worker_.join();
}

void LiveDecodeSession::requestStop() {
    {
        std::lock_guard<std::mutex> guard(mutex_);
        canceled_ = true;
    }
    readable_.notify_all();
}

void LiveDecodeSession::append(const char* bytes, std::size_t count) {
    {
        std::lock_guard<std::mutex> guard(mutex_);
        if (done_ || canceled_) return;
        if (firstInput_ && count) {
            firstInput_ = false;
            startupDeadline_ = Clock::now() + kStartupTimeout;
        }
        if (count > buffer_.size() - available_) {
            quality::event("decode_input_overflow", id_);
            __android_log_print(ANDROID_LOG_ERROR, kTag,
                                "session=%u byte queue overflow; aborting decode for this Caller", id_);
            overflow_ = true;
            canceled_ = true;
        } else {
            const std::size_t tail = (offset_ + available_) % buffer_.size();
            const std::size_t first = std::min(count, buffer_.size() - tail);
            std::memcpy(buffer_.data() + tail, bytes, first);
            std::memcpy(buffer_.data(), bytes + first, count - first);
            available_ += count;
        }
    }
    readable_.notify_one();
}

void LiveDecodeSession::finish() {
    {
        std::lock_guard<std::mutex> guard(mutex_);
        eof_ = true;
    }
    readable_.notify_all();
    if (worker_.joinable()) worker_.join();
}

int LiveDecodeSession::readPacket(void* opaque, uint8_t* output, int size) {
    auto& session = *static_cast<LiveDecodeSession*>(opaque);
    std::unique_lock<std::mutex> lock(session.mutex_);
    while (!session.available_ && !session.eof_ && !session.canceled_) {
        if (session.startupDeadline_ == Clock::time_point::max()) session.readable_.wait(lock);
        else if (session.readable_.wait_until(lock, session.startupDeadline_) == std::cv_status::timeout) {
            return AVERROR(ETIMEDOUT);
        }
    }
    if (session.canceled_) return AVERROR_EXIT;
    if (Clock::now() >= session.startupDeadline_) return AVERROR(ETIMEDOUT);
    if (!session.available_) return AVERROR_EOF;
    const auto count = std::min(session.available_, static_cast<std::size_t>(size));
    const auto first = std::min(count, session.buffer_.size() - session.offset_);
    std::memcpy(output, session.buffer_.data() + session.offset_, first);
    std::memcpy(output + first, session.buffer_.data(), count - first);
    session.offset_ = (session.offset_ + count) % session.buffer_.size();
    session.available_ -= count;
    lock.unlock();
    session.capture_.append(output, count);
    if (session.firstDelivery_) {
        session.firstDelivery_ = false;
        mediaInputStarted(session.id_);
    }
    return static_cast<int>(count);
}

int LiveDecodeSession::interrupted(void* opaque) {
    auto& session = *static_cast<LiveDecodeSession*>(opaque);
    std::lock_guard<std::mutex> guard(session.mutex_);
    return session.canceled_ || Clock::now() >= session.startupDeadline_;
}

void LiveDecodeSession::run() {
    VA_LOG_INFO(kTag, "session=%u peer=%s probing",
                        id_, peer_.c_str());
    Pipeline pipeline;
    std::shared_ptr<AudioClock> audioClock;
    std::unique_ptr<VideoPreview> preview;
    try {
#ifdef VIDEOANALYZER_AUDIO
        audioClock = std::make_shared<AudioClock>();
#endif
        preview = std::make_unique<VideoPreview>(id_, audioClock);
    } catch (const std::exception& error) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "session=%u preview worker: %s", id_, error.what());
    }
    int64_t frames = 0;
    int64_t invalid = 0;
    const char* operation = "allocate AVIO";
    const auto decode = [&]() -> int {
        if (!pipeline.format || !pipeline.packet || !pipeline.frame) return AVERROR(ENOMEM);
        auto* buffer = static_cast<uint8_t*>(av_malloc(kAvioBytes));
        if (!buffer) return AVERROR(ENOMEM);
        pipeline.io = avio_alloc_context(buffer, kAvioBytes, 0, this, readPacket, nullptr, nullptr);
        if (!pipeline.io) {
            av_free(buffer);
            return AVERROR(ENOMEM);
        }
        pipeline.format->pb = pipeline.io;
        pipeline.format->flags |= AVFMT_FLAG_CUSTOM_IO;
        pipeline.format->interrupt_callback = {interrupted, this};
        pipeline.format->format_probesize = 1024 * 1024;
        pipeline.format->probesize = 1024 * 1024;
        pipeline.format->max_analyze_duration = 2 * AV_TIME_BASE;
#ifdef VIDEOANALYZER_AUDIO
        // Limit stream-info lookahead independently of container probing. The UI measures FPS.
        pipeline.format->probesize = 96 * 1024;
        pipeline.format->fps_probe_size = 0;
#endif

        operation = "probe SRT payload";
        int result = avformat_open_input(&pipeline.format, nullptr, nullptr, nullptr);
        VA_LOG_INFO(kTag, "session=%u open_input=%d", id_, result);
        if (result < 0) return result;
        quality::format(id_, pipeline.format->iformat->name);
        VA_LOG_INFO(kTag, "session=%u format=%s probe_score=%d", id_,
                            pipeline.format->iformat->name, pipeline.format->probe_score);
        operation = "identify media streams";
        result = avformat_find_stream_info(pipeline.format, nullptr);
        int videoIndex = av_find_best_stream(pipeline.format, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
        VA_LOG_INFO(kTag,
            "session=%u stream_info=%d best_video=%d streams=%u probesize=%" PRId64 " analyzeduration=%" PRId64,
            id_, result, videoIndex, pipeline.format->nb_streams, pipeline.format->probesize,
            pipeline.format->max_analyze_duration);
        for (unsigned index = 0; index < pipeline.format->nb_streams; ++index) {
            const auto* p = pipeline.format->streams[index]->codecpar;
            VA_LOG_INFO(kTag, "session=%u stream=%u type=%d codec=%s",
                                id_, index, static_cast<int>(p->codec_type), avcodec_get_name(p->codec_id));
        }
        if (result < 0 && (result != AVERROR_INVALIDDATA ||
            (pipeline.io->error < 0 && pipeline.io->error != AVERROR_EOF))) return result;
        bool havePacket = false;
        if (videoIndex < 0) {
            quality::event("media_video_pending", id_);
            // The live demuxer can discover new streams after the initial probe budget.
            // Keep the same AVIO and demuxer so TS tables, timestamps and unread bytes stay intact.
            while ((result = av_read_frame(pipeline.format, pipeline.packet)) >= 0) {
                if (interrupted(this)) return AVERROR_EXIT;
                videoIndex = av_find_best_stream(pipeline.format, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
                if (videoIndex >= 0) {
                    havePacket = true;
                    quality::event("media_video_discovered_after_probe", id_);
                    break;
                }
                av_packet_unref(pipeline.packet);
            }
            if (!havePacket) return result;
        }
        quality::event("media_video_identified", id_);
        if (preview) preview->setMediaStage(2);
        AVStream* stream = pipeline.format->streams[videoIndex];
        const AVCodecID codecId = stream->codecpar->codec_id;
        const AVRational sourceRate = stream->avg_frame_rate.num > 0 ? stream->avg_frame_rate :
            av_guess_frame_rate(pipeline.format, stream, nullptr);
        quality::video(id_, avcodec_get_name(codecId), stream->codecpar->width, stream->codecpar->height,
            sourceRate.num > 0 && sourceRate.den > 0 ? av_q2d(sourceRate) : 0.0);
        VA_LOG_INFO(kTag, "session=%u video_codec=%s", id_,
                            avcodec_get_name(codecId));
        operation = "open H.264 software decoder";
        if (codecId != AV_CODEC_ID_H264) return AVERROR_DECODER_NOT_FOUND;
        const AVCodec* software = avcodec_find_decoder_by_name("h264");
        if (!software) return AVERROR_DECODER_NOT_FOUND;
        pipeline.decoder = avcodec_alloc_context3(software);
        if (!pipeline.decoder) return AVERROR(ENOMEM);
        result = avcodec_parameters_to_context(pipeline.decoder, stream->codecpar);
        if (result < 0) return result;
        pipeline.decoder->get_format = selectSoftware;
        pipeline.decoder->thread_count = 4;
        result = avcodec_open2(pipeline.decoder, software, nullptr);
        if (result < 0) return result;
        const AVRational nominal = av_guess_frame_rate(
            pipeline.format, pipeline.format->streams[videoIndex], nullptr);
        VA_LOG_INFO(kTag,
                            "session=%u decoder=%s path=cpu nominal_fps=%d/%d",
                            id_, software->name, nominal.num, nominal.den);

        auto lastReport = Clock::now();
        int64_t lastCount = 0;
#ifdef VIDEOANALYZER_AUDIO
        int audioIndex = av_find_best_stream(pipeline.format, AVMEDIA_TYPE_AUDIO, -1, videoIndex, nullptr, 0);
        if (audioIndex < 0) {
            for (unsigned index = 0; index < pipeline.format->nb_streams; ++index) {
                if (pipeline.format->streams[index]->codecpar->codec_type == AVMEDIA_TYPE_AUDIO) {
                    audioIndex = static_cast<int>(index);
                    break;
                }
            }
        }
        std::unique_ptr<SessionAudio> audio;
        const auto openAudio = [&] {
            if (!audioClock) return;
            try {
                audio = std::make_unique<SessionAudio>(id_, audioClock,
                    audioIndex >= 0 ? pipeline.format->streams[audioIndex] : nullptr);
            } catch (const std::exception& error) {
                __android_log_print(ANDROID_LOG_ERROR, kTag, "session=%u audio: %s", id_, error.what());
            }
        };
        auto audioEnabled = videoanalyzer::relayAudioAllowed();
        if (audioEnabled) openAudio();
        else quality::audioState(id_, "disabled");
#endif
        const auto drain = [&]() -> int {
            int code;
            while ((code = avcodec_receive_frame(pipeline.decoder, pipeline.frame)) == 0) {
                AVFrame* frame = pipeline.frame;
                if (!isSoftware(static_cast<AVPixelFormat>(frame->format)) || frame->hw_frames_ctx) {
                    return AVERROR(ENOSYS);
                }
                if (!frame->data[0] || frame->width <= 0 || frame->height <= 0 ||
                    frame->decode_error_flags || (frame->flags & AV_FRAME_FLAG_CORRUPT)) {
                    ++invalid;
                    quality::decodeError(id_, AVERROR_INVALIDDATA);
                } else {
                    ++frames;
                    if (frames == 1) {
                        {
                            std::lock_guard<std::mutex> guard(mutex_);
                            startupDeadline_ = Clock::time_point::max();
                        }
                        quality::event("media_first_frame_decoded", id_);
                    }
                    quality::decoded(id_, frame->width, frame->height);
                    const int64_t timestamp = frame->best_effort_timestamp;
                    const AVRational aspect = av_guess_sample_aspect_ratio(pipeline.format, stream, frame);
                    if (preview) preview->submit(*frame,
                        timestamp == AV_NOPTS_VALUE ? NAN : timestamp * av_q2d(stream->time_base),
                        aspect.num > 0 && aspect.den > 0 ? av_q2d(aspect) : 1.0);
                    const auto now = Clock::now();
                    const double seconds = std::chrono::duration<double>(now - lastReport).count();
                    if (frames == 1 || seconds >= 1.0) {
                        VA_LOG_INFO(kTag,
                            "session=%u frames=%" PRId64 " invalid=%" PRId64
                            " size=%dx%d pix_fmt=%s output_fps=%.2f",
                            id_, frames, invalid, frame->width, frame->height,
                            av_get_pix_fmt_name(static_cast<AVPixelFormat>(frame->format)),
                            frames == 1 ? 0.0 : (frames - lastCount) / seconds);
                        lastReport = now;
                        lastCount = frames;
                    }
                }
                av_frame_unref(pipeline.frame);
            }
            return code;
        };

        operation = "demux and decode";
        while (havePacket || (result = av_read_frame(pipeline.format, pipeline.packet)) >= 0) {
            havePacket = false;
            if (interrupted(this)) return AVERROR_EXIT;
#ifdef VIDEOANALYZER_AUDIO
            const bool enableAudio = videoanalyzer::relayAudioAllowed();
            if (audioEnabled != enableAudio) {
                audioEnabled = enableAudio;
                if (audioEnabled) openAudio();
                else {
                    audio.reset();
                    quality::audioState(id_, "disabled");
                }
            }
            if (audioIndex < 0 && pipeline.format->streams[pipeline.packet->stream_index]->codecpar->codec_type
                    == AVMEDIA_TYPE_AUDIO) {
                audioIndex = pipeline.packet->stream_index;
                if (audioEnabled) openAudio();
            }
            if (pipeline.packet->stream_index == audioIndex && audio) audio->decode(*pipeline.packet);
#endif
            if (pipeline.packet->stream_index == videoIndex) {
                int code = avcodec_send_packet(pipeline.decoder, pipeline.packet);
                if (code == AVERROR_INVALIDDATA) {
                    ++invalid;
                    quality::decodeError(id_, code);
                } else {
                    if (code < 0) return code;
                    code = drain();
                    if (code == AVERROR_INVALIDDATA) {
                        ++invalid;
                        quality::decodeError(id_, code);
                    }
                    else if (code != AVERROR(EAGAIN)) return code;
                }
            }
            av_packet_unref(pipeline.packet);
        }
        if (result != AVERROR_EOF) return result;
        operation = "flush decoder";
        result = avcodec_send_packet(pipeline.decoder, nullptr);
        if (result < 0) return result;
        result = drain();
        return result == AVERROR_EOF ? 0 : result;
    };

    int result = decode();
    {
        std::lock_guard<std::mutex> guard(mutex_);
        done_ = true;
        if (overflow_ && preview) preview->failDecode("接收缓冲区溢出，视频初始化或播放中止");
        if (result < 0 && !canceled_) {
            if (Clock::now() >= startupDeadline_) result = AVERROR(ETIMEDOUT);
            if (std::strcmp(operation, "demux and decode") == 0 ||
                std::strcmp(operation, "open H.264 software decoder") == 0 ||
                std::strcmp(operation, "flush decoder") == 0) quality::decodeError(id_, result);
            else quality::event("media_probe_error", result);
            char error[AV_ERROR_MAX_STRING_SIZE]{};
            av_strerror(result, error, sizeof(error));
            __android_log_print(ANDROID_LOG_ERROR, kTag, "session=%u %s: %s", id_, operation, error);
            if (preview) preview->failDecode(result == AVERROR(ETIMEDOUT)
                ? "媒体初始化超时" : std::string(operation) + ": " + error);
        }
    }
    VA_LOG_INFO(kTag, "session=%u finished frames=%" PRId64
                        " invalid=%" PRId64, id_, frames, invalid);
}
