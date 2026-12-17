#ifndef VIDEOANALYZER_VIDEO_PREVIEW_H
#define VIDEOANALYZER_VIDEO_PREVIEW_H

#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

struct AVFrame;
class AudioClock;

class VideoPreview {
public:
    explicit VideoPreview(unsigned session, std::shared_ptr<AudioClock> audioClock = {});
    ~VideoPreview();
    void submit(const AVFrame& frame, double mediaTime, double pixelAspect);
    void failDecode(std::string error);
    void setMediaStage(int stage);

private:
    void fail(const std::string& error);
    void render();

    struct PendingFrame {
        AVFrame* frame;
        double mediaTime;
        double pixelAspect;
        std::chrono::steady_clock::time_point queuedAt;
    };

    const unsigned session_;
    const std::shared_ptr<AudioClock> audioClock_;
    std::mutex mutex_;
    std::condition_variable ready_;
    std::deque<PendingFrame> pending_;
    bool stopping_ = false;
    std::thread worker_;
};

void resetVideoPreview();
void mediaInputStarted(unsigned session);

#endif
