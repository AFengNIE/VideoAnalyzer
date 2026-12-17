#ifndef VIDEOANALYZER_AUDIO_PLAYBACK_H
#define VIDEOANALYZER_AUDIO_PLAYBACK_H

#include <algorithm>
#include <chrono>
#include <cmath>
#include <mutex>

class AudioClock {
public:
    using Clock = std::chrono::steady_clock;

    void publish(double played, double written, bool advancing) {
        std::lock_guard<std::mutex> lock(mutex_);
        played_ = played;
        written_ = written;
        if (advancing) lastMovement_ = Clock::now();
    }

    void reset() {
        std::lock_guard<std::mutex> lock(mutex_);
        played_ = written_ = NAN;
        lastMovement_ = {};
    }

    double time() const {
        std::lock_guard<std::mutex> lock(mutex_);
        const auto elapsed = Clock::now() - lastMovement_;
        if (elapsed > std::chrono::milliseconds(120)) return NAN;
        const double extrapolated = std::min(0.012, std::chrono::duration<double>(elapsed).count());
        return std::min(played_ + extrapolated, written_);
    }

private:
    mutable std::mutex mutex_;
    Clock::time_point lastMovement_;
    double played_ = NAN;
    double written_ = NAN;
};

#ifdef VIDEOANALYZER_AUDIO
#include <memory>
struct AVPacket;
struct AVStream;

class SessionAudio {
public:
    SessionAudio(unsigned session, std::shared_ptr<AudioClock> clock, AVStream* stream);
    ~SessionAudio();
    void decode(const AVPacket& packet);

private:
    struct State;
    std::unique_ptr<State> state_;
};

void resetAudioStatus();
#endif

#endif
