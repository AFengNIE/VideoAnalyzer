#include "relay_engine.h"

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <psapi.h>
#else
#include <arpa/inet.h>
#include <sys/resource.h>
#include <unistd.h>
#endif
#include "srt.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <ctime>
#include <exception>
#include <fstream>
#include <filesystem>
#include <future>
#include <iostream>
#include <iterator>
#include <memory>
#include <random>
#include <stdexcept>
#include <string>
#include <thread>
#include <utility>
#include <vector>

namespace {
using videoanalyzer::RelayEngine;
using Clock = std::chrono::steady_clock;
using namespace std::chrono_literals;

constexpr int kPayload = 1316;
constexpr int kTimeoutMs = 5000;
constexpr std::size_t kDefaultRate = 256 * 1024;

void require(bool truth, const std::string& message) {
    if (!truth) throw std::runtime_error(message);
}

void srtCheck(int result, const char* operation) {
    if (result == SRT_ERROR) throw std::runtime_error(std::string(operation) + ": " + srt_getlasterror_str());
}

class SrtRuntime {
public:
    SrtRuntime() { srtCheck(srt_startup(), "srt_startup"); }
    ~SrtRuntime() { srt_cleanup(); }
};

class Socket {
public:
    Socket() : Socket(srt_create_socket()) {}
    explicit Socket(SRTSOCKET value) : value_(value) { srtCheck(value, "SRT socket"); }
    Socket(Socket&& other) noexcept : value_(std::exchange(other.value_, SRT_INVALID_SOCK)) {}
    Socket(const Socket&) = delete;
    ~Socket() { close(); }
    SRTSOCKET get() const { return value_; }

    void close() {
        if (value_ != SRT_INVALID_SOCK) srt_close(std::exchange(value_, SRT_INVALID_SOCK));
    }

    template <typename T> void option(SRT_SOCKOPT key, const T& value) const {
        srtCheck(srt_setsockflag(value_, key, &value, sizeof(value)), "srt_setsockflag");
    }

private:
    SRTSOCKET value_;
};

sockaddr_in endpoint(const char* ipv4, int port) {
    require(port > 0 && port <= 65535, "port must be 1..65535");
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_port = htons(static_cast<uint16_t>(port));
    require(inet_pton(AF_INET, ipv4, &address.sin_addr) == 1, "expected numeric IPv4");
    return address;
}

void configure(const Socket& socket) {
    socket.option(SRTO_TRANSTYPE, SRTT_LIVE);
    socket.option(SRTO_RCVTIMEO, kTimeoutMs);
    socket.option(SRTO_SNDTIMEO, kTimeoutMs);
    socket.option(SRTO_CONNTIMEO, kTimeoutMs);
    socket.option(SRTO_LATENCY, 120);
    socket.option(SRTO_LINGER, linger{});
}

Socket connectPeer(const char* ipv4, int port, bool slow = false) {
    Socket socket;
    configure(socket);
    if (slow) {
        socket.option(SRTO_FC, 32);
        socket.option(SRTO_RCVBUF, 32 * 1500);
        socket.option(SRTO_TLPKTDROP, false);
    }
    const auto address = endpoint(ipv4, port);
    srtCheck(srt_connect(socket.get(), reinterpret_cast<const sockaddr*>(&address), sizeof(address)), "srt_connect");
    return socket;
}

Socket listenAt(int port) {
    Socket listener;
    configure(listener);
    listener.option(SRTO_REUSEADDR, true);
    const auto address = endpoint("127.0.0.1", port);
    srtCheck(srt_bind(listener.get(), reinterpret_cast<const sockaddr*>(&address), sizeof(address)), "srt_bind");
    srtCheck(srt_listen(listener.get(), 4), "srt_listen");
    return listener;
}

Socket acceptPeer(const Socket& listener) {
    sockaddr_in address{};
    int size = sizeof(address);
    return Socket(srt_accept(listener.get(), reinterpret_cast<sockaddr*>(&address), &size));
}

std::vector<char> readFile(const char* name) {
    std::ifstream input(name, std::ios::binary);
    require(input.good(), std::string("cannot open ") + name);
    std::vector<char> bytes(std::istreambuf_iterator<char>(input), {});
    require(!bytes.empty(), "MPEG-TS fixture is empty");
    return bytes;
}

void sendBytes(const Socket& sender, const std::vector<char>& fixture, std::size_t rate, std::size_t count,
               std::size_t startOffset = 0) {
    require(rate > 0, "send rate must be greater than zero");
    constexpr int chunks[] = {kPayload, 911, 701, 1177};
    const auto start = Clock::now();
    for (std::size_t sent = 0, message = 0; sent < count; ++message) {
        const std::size_t offset = (startOffset + sent) % fixture.size();
        const auto len = static_cast<int>(std::min({
            static_cast<std::size_t>(chunks[message % std::size(chunks)]),
            fixture.size() - offset, count - sent
        }));
        srtCheck(srt_sendmsg(sender.get(), fixture.data() + offset, len, -1, 1), "srt_sendmsg");
        sent += len;
        const auto due = std::chrono::duration<double>(static_cast<double>(sent) / static_cast<double>(rate));
        std::this_thread::sleep_until(start + std::chrono::duration_cast<Clock::duration>(due));
    }
}

template <typename Consumer> void receiveExact(const Socket& socket, std::size_t count, Consumer consume) {
    std::array<char, 64 * 1024> buffer{};
    std::size_t received = 0;
    while (received < count) {
        const auto len = srt_recvmsg(socket.get(), buffer.data(), static_cast<int>(buffer.size()));
        srtCheck(len, "srt_recvmsg");
        require(len > 0 && static_cast<std::size_t>(len) <= count - received, "unexpected received byte count");
        consume(buffer.data(), static_cast<std::size_t>(len), received);
        received += static_cast<std::size_t>(len);
    }
}

template <typename Condition> bool waitUntil(Condition condition, Clock::duration timeout = 5s) {
    const auto deadline = Clock::now() + timeout;
    do {
        if (condition()) return true;
        std::this_thread::sleep_for(5ms);
    } while (Clock::now() < deadline);
    return condition();
}

struct ProcessMemory {
    uint64_t current = 0;
    uint64_t peak = 0;
};

ProcessMemory processMemory() {
#ifdef _WIN32
    PROCESS_MEMORY_COUNTERS value{};
    if (GetProcessMemoryInfo(GetCurrentProcess(), &value, sizeof(value))) {
        return {value.WorkingSetSize, value.PeakWorkingSetSize};
    }
#elif defined(__linux__)
    rusage value{};
    if (getrusage(RUSAGE_SELF, &value) == 0) {
        std::ifstream status("/proc/self/statm");
        uint64_t virtualPages = 0, residentPages = 0;
        status >> virtualPages >> residentPages;
        const auto pageSize = sysconf(_SC_PAGESIZE);
        return {pageSize > 0 ? residentPages * static_cast<uint64_t>(pageSize) : 0,
                static_cast<uint64_t>(value.ru_maxrss) * 1024};
    }
#endif
    return {};
}

double processCpuSeconds() {
#ifdef _WIN32
    FILETIME created{}, exited{}, kernel{}, user{};
    if (GetProcessTimes(GetCurrentProcess(), &created, &exited, &kernel, &user)) {
        const uint64_t ns100 = (static_cast<uint64_t>(kernel.dwHighDateTime) << 32) + kernel.dwLowDateTime
                            + (static_cast<uint64_t>(user.dwHighDateTime) << 32) + user.dwLowDateTime;
        return ns100 / 10000000.0;
    }
#else
    return static_cast<double>(std::clock()) / CLOCKS_PER_SEC;
#endif
    return 0.0;
}

class RelayFixture {
public:
    RelayFixture(int upstreamPort, int downstreamPort)
        : downstreamPort_(downstreamPort), listener_(listenAt(upstreamPort)),
          upstream_(connectPeer("127.0.0.1", upstreamPort)), input_(acceptPeer(listener_)) {
        const auto error = relay.start("127.0.0.1", downstreamPort);
        require(error.empty(), error);
    }

    void addViewers(unsigned count, std::vector<Socket>& viewers) {
        const std::size_t expected = relay.snapshot().clients.size() + count;
        std::vector<std::future<std::unique_ptr<Socket>>> connecting;
        for (unsigned index = 0; index < count; ++index) {
            connecting.push_back(std::async(std::launch::async, [&] {
                return std::make_unique<Socket>(connectPeer("127.0.0.1", downstreamPort_));
            }));
        }
        for (auto& future : connecting) viewers.push_back(std::move(*future.get()));
        require(waitUntil([&] { return relay.snapshot().clients.size() == expected; }), "not all viewers were accepted");
    }

    Socket addSlowViewer() {
        const auto expected = relay.snapshot().clients.size() + 1;
        auto viewer = connectPeer("127.0.0.1", downstreamPort_, true);
        require(waitUntil([&] { return relay.snapshot().clients.size() == expected; }), "slow viewer was not accepted");
        return viewer;
    }

    void forward(const std::vector<char>& fixture, const std::vector<Socket>& viewers, std::size_t rate,
                 std::size_t count, const char* description, std::size_t startOffset = 0,
                 std::ostream* joinedCapture = nullptr) {
        require(!viewers.empty(), "at least one checking viewer is required");
        std::atomic<bool> complete{false};
        struct QueueMetrics { std::size_t peakClient = 0, peakTotal = 0; };
        auto monitor = std::async(std::launch::async, [&] {
            QueueMetrics metrics;
            while (!complete.load()) {
                const auto info = relay.snapshot();
                metrics.peakTotal = std::max(metrics.peakTotal, info.queuedBytes);
                for (const auto& client : info.clients) metrics.peakClient = std::max(metrics.peakClient, client.queuedBytes);
                std::this_thread::sleep_for(5ms);
            }
            return metrics;
        });
        const auto before = relay.snapshot().sentBytes;
        const auto started = Clock::now();
        const auto cpu = processCpuSeconds();
        const auto memoryBefore = processMemory();
        std::vector<std::future<void>> checks;
        std::exception_ptr failed;
        try {
            for (const auto& viewer : viewers) {
                const auto* socket = &viewer;
                auto* capture = socket == &viewers.back() ? joinedCapture : nullptr;
                checks.push_back(std::async(std::launch::async, [&, socket, capture] {
                    receiveExact(*socket, count, [&](const char* data, std::size_t length, std::size_t offset) {
                        for (std::size_t i = 0; i < length; ++i) {
                            if (data[i] != fixture[(startOffset + offset + i) % fixture.size()]) {
                                throw std::runtime_error("byte/order mismatch at offset " + std::to_string(offset + i));
                            }
                        }
                        if (capture) {
                            capture->write(data, static_cast<std::streamsize>(length));
                            require(capture->good(), "late-join output write failed");
                        }
                    });
                }));
            }
            auto input = std::async(std::launch::async, [&] {
                receiveExact(input_, count, [&](const char* data, std::size_t length, std::size_t) {
                    relay.publish(data, length);
                });
            });
            sendBytes(upstream_, fixture, rate, count, startOffset);
            input.get();
            for (auto& check : checks) check.get();
        } catch (...) {
            failed = std::current_exception();
        }
        complete.store(true);
        const auto queue = monitor.get();
        if (failed) {
            for (const auto& event : relay.events(0)) {
                std::cerr << description << ' ' << event.kind << ' ' << event.detail << '\n';
            }
            std::rethrow_exception(failed);
        }
        const auto elapsed = std::chrono::duration<double>(Clock::now() - started).count();
        const auto cpuSeconds = processCpuSeconds() - cpu;
        const auto memory = processMemory();
        const auto totals = relay.snapshot();
        const auto sent = totals.sentBytes - before;
        require(queue.peakTotal <= RelayEngine::kTotalQueueBytes, "global queue exceeded its limit");
        require(queue.peakClient <= RelayEngine::kClientQueueBytes, "client queue exceeded its limit");
        require(sent >= count * viewers.size(), "engine byte counters are below delivered bytes");
        std::cout << description << " checkedViewers=" << viewers.size() << " inputBytes=" << count
                  << " outputBytes=" << sent << " durationSec=" << elapsed
                  << " inputMbps=" << (count * 8.0 / elapsed / 1000000)
                  << " outputMbps=" << (sent * 8.0 / elapsed / 1000000)
                  << " processCpuPercent=" << (cpuSeconds * 100 / elapsed)
                  << " workingSetBeforeBytes=" << memoryBefore.current
                  << " workingSetAfterBytes=" << memory.current << " peakWorkingSetBytes=" << memory.peak
                  << " peakQueueBytes=" << queue.peakTotal << " peakClientQueueBytes=" << queue.peakClient
                  << " byteIntegrity=PASS" << std::endl;
    }

    RelayEngine relay;

private:
    int downstreamPort_;
    Socket listener_;
    Socket upstream_;
    Socket input_;
};

void testSuite(const std::vector<char>& fixture, int upstreamPort, int downstreamPort, int soakSeconds,
               const char* joinPath) {
    constexpr int countCases[] = {1, 3, 5};
    const auto shortWindow = std::min<std::size_t>(fixture.size(), 3 * kDefaultRate);
    for (const int count : countCases) {
        RelayFixture setup(upstreamPort, downstreamPort);
        std::vector<Socket> viewers;
        setup.addViewers(count, viewers);
        setup.forward(fixture, viewers, kDefaultRate, shortWindow, "fan_out");
        if (count == 3) {
            viewers.back().close();
            viewers.pop_back();
            require(waitUntil([&] { return setup.relay.snapshot().clients.size() == 2; }), "Caller close was not observed");
            setup.forward(fixture, viewers, kDefaultRate, shortWindow, "peer_close");
            setup.addViewers(1, viewers);
            setup.forward(fixture, viewers, kDefaultRate, shortWindow, "peer_reconnect");
            // The second setup has exactly one new Caller at this point, so its ID is newest.
            setup.relay.disconnect(setup.relay.snapshot().clients.back().id);
            require(waitUntil([&] { return setup.relay.snapshot().clients.size() == 2; }), "manual disconnect was not applied");
            viewers.pop_back();
            setup.forward(fixture, viewers, kDefaultRate, shortWindow, "operator_disconnect");
        }
        setup.relay.stop();
        require(!setup.relay.snapshot().running, "relay did not stop");
        require(setup.relay.start("127.0.0.1", downstreamPort).empty(), "relay could not restart on same port");
        setup.relay.stop();
    }

    if (joinPath) {
        RelayFixture setup(upstreamPort, downstreamPort);
        std::vector<Socket> viewers;
        setup.addViewers(1, viewers);
        // Stay connected to the upstream and join at an arbitrary position in the original stream.
        const auto split = fixture.size() / 3;
        setup.forward(fixture, viewers, kDefaultRate, split, "begin_live_stream");
        setup.addViewers(1, viewers);
        std::ofstream capture(joinPath, std::ios::binary | std::ios::trunc);
        require(capture.good(), "cannot open late-join capture");
        setup.forward(fixture, viewers, kDefaultRate, fixture.size() - split, "late_join",
                      split, &capture);
    }

    {
        RelayFixture setup(upstreamPort, downstreamPort);
        std::vector<Socket> fast;
        setup.addViewers(2, fast);
        auto slow = setup.addSlowViewer();
        const auto connected = setup.relay.snapshot().clients.size();
        require(connected == 3, "slow-client test needs all three connected clients");
        setup.forward(fixture, fast, 512 * 1024, 7 * 1024 * 1024, "slow_peer");
        const auto events = setup.relay.events(0);
        bool isolated = false;
        for (const auto& event : events) {
            if (event.kind == "downstream_disconnected") {
                std::cout << event.kind << " " << event.detail << std::endl;
                if (event.detail.find("slow") != std::string::npos ||
                    event.detail.find("queue") != std::string::npos ||
                    event.detail.find("backlog") != std::string::npos) isolated = true;
            }
        }
        require(isolated, "slow viewer did not exercise the engine isolation path");
    }

    if (soakSeconds > 0) {
        RelayFixture setup(upstreamPort, downstreamPort);
        std::vector<Socket> viewers;
        setup.addViewers(3, viewers);
        setup.forward(fixture, viewers, kDefaultRate, static_cast<std::size_t>(soakSeconds) * kDefaultRate, "soak");
    }
    std::cout << "host_socket_suite=PASS" << std::endl;
}

void randomJoins(const std::vector<char>& fixture, int upstreamPort, int downstreamPort,
                 const std::filesystem::path& output) {
    std::filesystem::create_directories(output);
    RelayFixture setup(upstreamPort, downstreamPort);
    std::vector<Socket> viewers;
    setup.addViewers(2, viewers);
    std::mt19937 rng(20261217);
    std::uniform_int_distribution<std::size_t> intervals(1024, 96 * 1024);
    std::size_t cursor = 0;
    constexpr std::size_t rate = 512 * 1024;
    const auto captureSize = std::min(fixture.size(), std::size_t(600 * 1024));
    for (int attempt = 1; attempt <= 30; ++attempt) {
        const auto skip = intervals(rng);
        setup.forward(fixture, viewers, rate, skip, "incumbents", cursor);
        cursor += skip;
        const auto started = Clock::now();
        setup.addViewers(1, viewers);
        const auto handshakeMs = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - started);
        std::ofstream capture(output / ("join-" + std::to_string(attempt) + ".ts"), std::ios::binary);
        require(capture.good(), "cannot open random join capture");
        setup.forward(fixture, viewers, rate, captureSize, "random_join", cursor, &capture);
        std::cout << "attempt=" << attempt << " offset=" << cursor % fixture.size()
                  << " connectMs=" << handshakeMs.count() << std::endl;
        cursor += captureSize;
        viewers.pop_back();
        require(waitUntil([&] { return setup.relay.snapshot().clients.size() == 2; }),
                "closed random join still present");
    }
    std::cout << "random_join_suite=PASS" << std::endl;
}
} // namespace

int main(int argc, char** argv) {
    try {
        require(argc >= 2, "usage: suite SAMPLE IN_PORT OUT_PORT [SOAK_SEC [JOIN_TS]] | send IP PORT SAMPLE BPS | receive IP PORT OUT BYTES");
        const std::string command = argv[1];
        SrtRuntime runtime;
        if (command == "suite") {
            require(argc >= 5 && argc <= 7, "suite requires SAMPLE IN_PORT OUT_PORT [SOAK_SEC [JOIN_TS]]");
            require(std::stoi(argv[3]) != std::stoi(argv[4]), "ports must differ");
            const auto fixture = readFile(argv[2]);
            testSuite(fixture, std::stoi(argv[3]), std::stoi(argv[4]), argc >= 6 ? std::stoi(argv[5]) : 60,
                      argc == 7 ? argv[6] : nullptr);
        } else if (command == "random-join") {
            require(argc == 6, "random-join requires SAMPLE IN_PORT OUT_PORT DIRECTORY");
            randomJoins(readFile(argv[2]), std::stoi(argv[3]), std::stoi(argv[4]), argv[5]);
        } else if (command == "send") {
            require(argc == 6, "send requires IP PORT SAMPLE BPS");
            const auto fixture = readFile(argv[4]);
            auto sender = connectPeer(argv[2], std::stoi(argv[3]));
            sendBytes(sender, fixture, std::stoull(argv[5]), fixture.size());
            std::this_thread::sleep_for(750ms); // Let TSBPD deliver the tail before closing.
            std::cout << "sent=" << fixture.size() << std::endl;
        } else if (command == "receive") {
            require(argc == 6, "receive requires IP PORT OUT BYTES");
            auto receiver = connectPeer(argv[2], std::stoi(argv[3]));
            std::ofstream output(argv[4], std::ios::binary | std::ios::trunc);
            require(output.good(), "cannot open output");
            std::cout << "connected" << std::endl;
            const auto count = std::stoull(argv[5]);
            receiveExact(receiver, count, [&](const char* data, std::size_t length, std::size_t) {
                output.write(data, static_cast<std::streamsize>(length));
                require(output.good(), "could not write output");
            });
            std::cout << "received=" << count << std::endl;
        } else {
            throw std::runtime_error("unknown command: " + command);
        }
        return 0;
    } catch (const std::exception& error) {
        std::cerr << "relay benchmark: " << error.what() << std::endl;
        return 1;
    }
}
