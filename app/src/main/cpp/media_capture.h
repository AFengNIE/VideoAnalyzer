#pragma once

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <memory>
#include <string>

namespace videoanalyzer {

inline std::string capturePath(const std::string& directory, const char* name) {
    return directory.empty() ? std::string{} : directory + "/" + name;
}

// Explicit opt-in diagnostic tap. Copies raw bytes and stops writing at the cap.
class MediaCapture {
public:
    void open(const std::string& path) {
        close();
        if (!path.empty()) {
            file_.reset(std::fopen(path.c_str(), "wb"));
            if (file_) clock_.reset(std::fopen((path + ".times").c_str(), "w"));
        }
    }
    void append(const void* bytes, std::size_t count) {
        if (!file_) return;
        count = std::min(count, remaining_);
        if (clock_) {
            const auto micros = std::chrono::duration_cast<std::chrono::microseconds>(
                std::chrono::steady_clock::now().time_since_epoch()).count();
            std::fprintf(clock_.get(), "%zu %lld\n", kLimit - remaining_, static_cast<long long>(micros));
        }
        if (std::fwrite(bytes, 1, count, file_.get()) != count || (remaining_ -= count) == 0) close();
    }
    void close() {
        file_.reset();
        clock_.reset();
        remaining_ = kLimit;
    }

private:
    static constexpr std::size_t kLimit = 16 * 1024 * 1024;
    std::unique_ptr<std::FILE, decltype(&std::fclose)> file_{nullptr, std::fclose};
    std::unique_ptr<std::FILE, decltype(&std::fclose)> clock_{nullptr, std::fclose};
    std::size_t remaining_ = kLimit;
};

}
