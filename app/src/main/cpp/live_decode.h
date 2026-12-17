#ifndef VIDEOANALYZER_LIVE_DECODE_H
#define VIDEOANALYZER_LIVE_DECODE_H

#include "media_capture.h"

#include <condition_variable>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

// One ordered byte stream per accepted Caller. SRT message lengths are not FFmpeg packet lengths.
class LiveDecodeSession {
public:
    LiveDecodeSession(unsigned int id, const char* peer, std::string capture = {});
    ~LiveDecodeSession();
    void append(const char* bytes, std::size_t count);
    void finish();
    void requestStop();
    bool finished() const { return completed_.load(); }

private:
    static int readPacket(void* opaque, uint8_t* output, int size);
    static int interrupted(void* opaque);
    void run();

    const unsigned int id_;
    const std::string peer_;
    std::mutex mutex_;
    std::condition_variable readable_;
    std::vector<uint8_t> buffer_;
    std::size_t offset_ = 0;
    std::size_t available_ = 0;
    bool eof_ = false;
    bool canceled_ = false;
    bool overflow_ = false;
    bool done_ = false;
    std::chrono::steady_clock::time_point startupDeadline_ = std::chrono::steady_clock::time_point::max();
    bool firstInput_ = true;
    bool firstDelivery_ = true;
    std::atomic<bool> completed_{false};
    const std::string capturePath_;
    videoanalyzer::MediaCapture capture_;
    std::thread worker_;
};

#endif
