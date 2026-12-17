#pragma once

#include "srt.h"
#include <cstdint>
#include <string>

#ifdef __ANDROID__
#include <android/multinetwork.h>
#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace videoanalyzer {

inline std::string bindSrtUdp(SRTSOCKET socket, const sockaddr_in& endpoint, uint64_t network) {
#ifdef __ANDROID__
    if (network != 0) {
        const int fd = ::socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, IPPROTO_UDP);
        if (fd < 0) return std::string("UDP socket: ") + std::strerror(errno);
        if (android_setsocknetwork(network, fd) < 0 ||
            ::bind(fd, reinterpret_cast<const sockaddr*>(&endpoint), sizeof(endpoint)) < 0) {
            const auto error = std::string("Wi-Fi UDP bind: ") + std::strerror(errno);
            ::close(fd);
            return error;
        }
        const int acquired = ::fcntl(fd, F_DUPFD_CLOEXEC, 0);
        if (acquired < 0) {
            const auto error = std::string("Duplicate UDP descriptor: ") + std::strerror(errno);
            ::close(fd);
            return error;
        }
        std::string error;
        if (srt_bind_acquire(socket, acquired) != 0) {
            error = srt_getlasterror_str();
            // LibSRT can close the duplicate after a failed channel setup.
            struct stat original{}, candidate{};
            if (::fstat(fd, &original) == 0 && ::fstat(acquired, &candidate) == 0 &&
                original.st_dev == candidate.st_dev && original.st_ino == candidate.st_ino) ::close(acquired);
        }
        ::close(fd);
        return error;
    }
#else
    (void)network;
#endif
    if (srt_bind(socket, reinterpret_cast<const sockaddr*>(&endpoint), sizeof(endpoint)) == 0) return {};
    return srt_getlasterror_str();
}

}
